package com.lovebot.connect.audio

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lovebot.connect.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service hosting Android AudioPlaybackCapture (MediaProjection + AudioRecord)
 * and real-time audio streaming to LoveBot ESP32-S3 via Local Wi-Fi Direct UDP (default,
 * same network) or Cloudflare Internet Audio Relay (WSS, optional cross-network).
 */
class UniversalAudioCaptureService : Service() {

    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, throwable ->
            // A failed relay/Wi-Fi streaming job must surface as a UI error,
            // never as an uncaught exception that closes the app.
            try {
                stopAllAndFinish(
                    finalStatus = StreamingStatus.ERROR,
                    statusMessage = "Audio streaming failed: ${throwable.message ?: "unknown error"}",
                    errorMessage = throwable.message
                )
            } catch (_: Exception) {
            }
        }
    )
    private val wifiStreamer = WifiAudioStreamer()
    private val audioQueue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = 16)
    private val isCapturing = AtomicBoolean(false)

    private var relayClient: CloudflareAudioRelayClient? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null
    private var audioManager: AudioManager? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null

    @Volatile
    private var activePlaybackConfigDetected = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAllAndFinish(
                    finalStatus = StreamingStatus.STOPPED,
                    statusMessage = "Streaming stopped. Source app continues running.",
                    errorMessage = null
                )
                return START_NOT_STICKY
            }

            ACTION_START -> {
                // Enter foreground FIRST, with type MEDIA_PROJECTION: this
                // satisfies the ~5s startForegroundService watchdog, and on
                // Android 14+ getMediaProjection() (in startCaptureSession)
                // requires a running media-projection foreground service —
                // calling it from the Activity before this service starts
                // throws SecurityException (confirmed on Android 16 logcat).
                // The user's consent result is already stored by the manager.
                if (!startForegroundCompat()) {
                    stopAllAndFinish(
                        finalStatus = StreamingStatus.ERROR,
                        statusMessage = "Could not start the audio capture foreground service.",
                        errorMessage = "startForeground(MEDIA_PROJECTION) failed"
                    )
                    return START_NOT_STICKY
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    stopAllAndFinish(
                        finalStatus = StreamingStatus.ERROR,
                        statusMessage = "AudioPlaybackCapture requires Android 10 (API 29) or newer.",
                        errorMessage = "Unsupported Android OS version (< Android 10)"
                    )
                    return START_NOT_STICKY
                }
                val modeName = intent.getStringExtra(EXTRA_TRANSPORT_MODE)
                val transportMode = AudioTransportMode.entries.firstOrNull { it.name == modeName }
                    ?: AudioTransportMode.LOCAL_WIFI_UDP

                val targetSampleRate = intent.getIntExtra(
                    EXTRA_SAMPLE_RATE,
                    AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE
                )
                val packetMs = intent.getIntExtra(
                    EXTRA_PACKET_MS,
                    AudioStreamProtocol.DEFAULT_RELAY_PACKET_MS
                ).coerceIn(AudioStreamProtocol.MIN_RELAY_PACKET_MS, AudioStreamProtocol.MAX_RELAY_PACKET_MS)

                val primaryDeviceId = intent.getStringExtra(EXTRA_DEVICE_ID) ?: ""
                val targetDeviceIds = intent.getStringArrayListExtra(EXTRA_DEVICE_IDS)
                    ?.filter { it.isNotBlank() }
                    ?.ifEmpty { listOf(primaryDeviceId) }
                    ?: listOf(primaryDeviceId)
                try {
                    startCaptureSession(
                        transportMode = transportMode,
                        relayUrl = intent.getStringExtra(EXTRA_RELAY_URL) ?: CloudflareAudioRelayClient.DEFAULT_BASE_URL,
                        profileId = intent.getStringExtra(EXTRA_PROFILE_ID) ?: "",
                        deviceSecret = intent.getStringExtra(EXTRA_DEVICE_SECRET) ?: "",
                        deviceId = primaryDeviceId,
                        deviceIds = targetDeviceIds,
                        localHost = intent.getStringExtra(EXTRA_HOST) ?: UniversalAudioCaptureManager.state.value.espHost,
                        targetSampleRateHz = targetSampleRate,
                        packetMs = packetMs
                    )
                } catch (e: Exception) {
                    // Any startup failure must become a UI error, not a crash.
                    stopAllAndFinish(
                        finalStatus = StreamingStatus.ERROR,
                        statusMessage = "Audio capture failed to start.",
                        errorMessage = e.message
                    )
                }
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(): Boolean {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "LoveBot Audio Stream",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Streams compatible Android playback audio to LoveBot over Internet/Wi-Fi"
        }
        manager.createNotificationChannel(channel)

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, UniversalAudioCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LoveBot Audio Streaming")
            .setContentText("Capturing compatible Android audio → LoveBot")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop Streaming", stopPendingIntent)
            .build()

        // Never crash the process here: a failed startForeground must surface
        // as a streaming error in the UI, not an app close.
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e("UniversalAudioCaptureSvc", "startForeground(MEDIA_PROJECTION) failed", e)
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startCaptureSession(
        transportMode: AudioTransportMode,
        relayUrl: String,
        profileId: String,
        deviceSecret: String,
        deviceId: String,
        deviceIds: List<String> = listOf(deviceId),
        localHost: String,
        targetSampleRateHz: Int,
        packetMs: Int
    ) {
        stopCaptureResourcesOnly()

        val projectionPair = UniversalAudioCaptureManager.consumePendingProjection()
        if (projectionPair == null) {
            stopAllAndFinish(
                finalStatus = StreamingStatus.ERROR,
                statusMessage = "Audio capture consent was not granted.",
                errorMessage = "Missing MediaProjection consent"
            )
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopAllAndFinish(
                finalStatus = StreamingStatus.ERROR,
                statusMessage = "Audio capture permission (RECORD_AUDIO) is required.",
                errorMessage = "RECORD_AUDIO permission denied"
            )
            return
        }

        // Foreground service of type MEDIA_PROJECTION is already running
        // (entered in onStartCommand), so token creation is now legal.
        val projectionMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val projection = try {
            projectionMgr?.getMediaProjection(projectionPair.first, projectionPair.second)
        } catch (e: Exception) {
            Log.e("UniversalAudioCaptureSvc", "getMediaProjection failed", e)
            null
        }
        if (projection == null) {
            stopAllAndFinish(
                finalStatus = StreamingStatus.ERROR,
                statusMessage = "Unable to start MediaProjection audio capture.",
                errorMessage = "MediaProjection initialization failed"
            )
            return
        }
        mediaProjection = projection
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                stopAllAndFinish(
                    finalStatus = StreamingStatus.STOPPED,
                    statusMessage = "System audio capture ended.",
                    errorMessage = null
                )
            }
        }
        projectionCallback = cb
        try {
            projection.registerCallback(cb, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            stopAllAndFinish(
                finalStatus = StreamingStatus.ERROR,
                statusMessage = "MediaProjection registration failed.",
                errorMessage = e.message
            )
            return
        }

        registerPlaybackObserver()

        val initialized = createPlaybackAudioRecord(projection)
        if (initialized == null) {
            stopAllAndFinish(
                finalStatus = StreamingStatus.ERROR,
                statusMessage = "Device refused AudioPlaybackCapture initialization.",
                errorMessage = "AudioRecord failed to initialize for AudioPlaybackCapture"
            )
            return
        }

        val (record, captureRateHz, captureChannels) = initialized
        audioRecord = record
        audioQueue.clear()
        isCapturing.set(true)

        val effectiveChunkMs = if (transportMode == AudioTransportMode.CLOUDFLARE_RELAY) {
            packetMs
        } else {
            AudioStreamProtocol.DEFAULT_CHUNK_MS
        }

        // In CLOUDFLARE_RELAY mode, if Nasha v1 Relay is online with the ESP32-S3,
        // stream 24 kHz music SOLELY over nasha-relay (cuts cellular upload by 67%:
        // 1,152 kbps -> 384 kbps, zero drops, instant live UI tracking!).
        // Only run CloudflareAudioRelayClient if a non-Nasha receiver (e.g. Mobile 2) is ACTUALLY online.
        val hasOnlineExternalRelayTarget = UniversalAudioCaptureManager.state.value.selectedDevices.any { dev ->
            dev.receiverOnline && !dev.deviceId.startsWith("nasha-esp32-", ignoreCase = true)
        }
        val nashaRelayPeerOnline = com.lovebot.connect.service.NashaRelayService.uiState.value.peerOnline
        val useOnlyNashaRelay = transportMode == AudioTransportMode.CLOUDFLARE_RELAY &&
            nashaRelayPeerOnline && !hasOnlineExternalRelayTarget

        if (transportMode == AudioTransportMode.CLOUDFLARE_RELAY) {
            if (useOnlyNashaRelay) {
                UniversalAudioCaptureManager.updateState { current ->
                    current.copy(
                        wifiStatus = WifiConnectionStatus.CONNECTED,
                        streamingStatus = StreamingStatus.STREAMING,
                        relayConnected = true,
                        receiverConnected = true,
                        errorMessage = null,
                        statusMessage = "Streaming via Nasha Relay (cross-network 24 kHz · 100 ms)"
                    )
                }
            } else {
                val client = CloudflareAudioRelayClient(baseUrl = relayUrl).also { relayClient = it }
                client.startStreaming(
                scope = serviceScope,
                profileId = profileId,
                deviceSecret = deviceSecret,
                deviceId = deviceId,
                deviceIds = deviceIds,
                sampleRateHz = targetSampleRateHz,
                packetMs = packetMs,
                queue = audioQueue,
                onTelemetry = { telemetry ->
                    if (telemetry.quotaExceeded) {
                        stopAllAndFinish(
                            finalStatus = StreamingStatus.ERROR,
                            statusMessage = telemetry.statusDetail,
                            errorMessage = telemetry.errorMessage ?: telemetry.statusDetail
                        )
                        return@startStreaming
                    }
                    UniversalAudioCaptureManager.updateState { current ->
                        val nextStatus = when {
                            !isCapturing.get() -> current.streamingStatus
                            telemetry.wifiStatus == WifiConnectionStatus.RECONNECTING -> StreamingStatus.RECONNECTING
                            current.unsupportedWarning != null -> StreamingStatus.UNSUPPORTED_APP
                            telemetry.wifiStatus == WifiConnectionStatus.CONNECTED -> StreamingStatus.STREAMING
                            else -> current.streamingStatus
                        }
                        current.copy(
                            wifiStatus = telemetry.wifiStatus,
                            streamingStatus = nextStatus,
                            relayConnected = telemetry.relayConnected,
                            receiverConnected = telemetry.receiverConnected,
                            activeSessionId = telemetry.sessionId,
                            loveBotReceiving = telemetry.outputStatus.receiving,
                            loveBotPlaying = telemetry.outputStatus.playing,
                            bufferFillPct = telemetry.outputStatus.bufferFillPct,
                            packetsSent = telemetry.packetsSent,
                            packetsDropped = telemetry.packetsDropped + telemetry.outputStatus.packetsDropped,
                            espUnderruns = telemetry.outputStatus.underruns,
                            sessionElapsedSec = telemetry.sessionElapsedSec,
                            maxDurationSec = telemetry.maxDurationSec,
                            dailyRemainingSec = telemetry.dailyRemainingSec,
                            reconnectAttempt = telemetry.reconnectAttempt,
                            quotaExceeded = telemetry.quotaExceeded,
                            errorMessage = telemetry.outputStatus.errorMessage ?: telemetry.errorMessage,
                            statusMessage = if (current.unsupportedWarning != null) {
                                current.unsupportedWarning
                            } else {
                                telemetry.statusDetail.ifBlank { current.statusMessage }
                            }
                        )
                    }
                }
            )
            }
        } else {
            wifiStreamer.start(
                scope = serviceScope,
                host = localHost,
                httpPort = AudioStreamProtocol.DEFAULT_HTTP_PORT,
                udpPort = AudioStreamProtocol.DEFAULT_UDP_PORT,
                sampleRateHz = targetSampleRateHz,
                channels = AudioStreamProtocol.DEFAULT_STREAM_CHANNELS,
                bitsPerSample = AudioStreamProtocol.DEFAULT_BITS_PER_SAMPLE,
                queue = audioQueue,
                onTelemetry = { telemetry ->
                    UniversalAudioCaptureManager.updateState { current ->
                        val nextStatus = when {
                            !isCapturing.get() -> current.streamingStatus
                            telemetry.wifiStatus == WifiConnectionStatus.RECONNECTING -> StreamingStatus.RECONNECTING
                            current.unsupportedWarning != null -> StreamingStatus.UNSUPPORTED_APP
                            telemetry.wifiStatus == WifiConnectionStatus.CONNECTED -> StreamingStatus.STREAMING
                            else -> current.streamingStatus
                        }
                        current.copy(
                            wifiStatus = telemetry.wifiStatus,
                            streamingStatus = nextStatus,
                            loveBotReceiving = telemetry.outputStatus.receiving,
                            loveBotPlaying = telemetry.outputStatus.playing,
                            bufferFillPct = telemetry.outputStatus.bufferFillPct,
                            packetsSent = telemetry.packetsSent,
                            packetsDropped = telemetry.packetsDropped + telemetry.outputStatus.packetsDropped,
                            espUnderruns = telemetry.outputStatus.underruns,
                            errorMessage = telemetry.outputStatus.errorMessage,
                            statusMessage = if (current.unsupportedWarning != null) {
                                current.unsupportedWarning
                            } else {
                                telemetry.statusDetail.ifBlank { current.statusMessage }
                            }
                        )
                    }
                }
            )
        }

        captureJob = serviceScope.launch(Dispatchers.IO) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            } catch (_: Throwable) {
                // Priority is an optimisation only; some devices throw
                // SecurityException here. Never let it crash capture start.
            }
            val readSliceMs = 20
            val chunkSamplesIn = (captureRateHz * readSliceMs) / 1000
            val readBufferSize = chunkSamplesIn * captureChannels * 2
            val readBuf = ByteArray(readBufferSize)

            // Target mono PCM byte count per outbound packet (e.g. 9600 bytes = 100ms @ 48kHz 16-bit mono)
            val targetPacketBytes = ((targetSampleRateHz * effectiveChunkMs) / 1000) * 2
            val accumulator = ByteArrayOutputStream(targetPacketBytes * 2)
            val nashaMusicPacketBytes = 4800 // 100 ms @ 24 kHz mono s16le (10 pkt/s, matches mobile receiver cadence)
            val nashaMusicBuf = ByteArrayOutputStream(nashaMusicPacketBytes * 2)
            var nashaMusicSeq = 1L
            var nashaMusicSynced = false
            var nashaMusicActive = false
            var nashaSilentStreak = 0
            var nashaLastTrack = ""
            val nashaMusicSessionId = "music-${System.currentTimeMillis()}"
            val silentThresholdChunks = (2500 / effectiveChunkMs).coerceAtLeast(10)
            var silentChunksDuringPlayback = 0

            try {
                record.startRecording()
                UniversalAudioCaptureManager.updateState {
                    it.copy(
                        streamingStatus = StreamingStatus.STREAMING,
                        statusMessage = "Capturing Android playback audio (${targetSampleRateHz / 1000} kHz Mono PCM)..."
                    )
                }

                while (isActive && isCapturing.get()) {
                    val bytesRead = record.read(readBuf, 0, readBuf.size, AudioRecord.READ_BLOCKING)
                    if (bytesRead < 0) {
                        val errLabel = when (bytesRead) {
                            AudioRecord.ERROR_INVALID_OPERATION -> "AudioRecord invalid operation"
                            AudioRecord.ERROR_BAD_VALUE -> "AudioRecord bad parameter"
                            AudioRecord.ERROR_DEAD_OBJECT -> "Audio capture object closed by Android"
                            else -> "Audio capture read error ($bytesRead)"
                        }
                        UniversalAudioCaptureManager.updateState {
                            it.copy(
                                streamingStatus = StreamingStatus.ERROR,
                                errorMessage = errLabel,
                                statusMessage = errLabel
                            )
                        }
                        break
                    }
                    if (bytesRead == 0) continue

                    val txCallMode = try {
                        audioManager?.mode ?: AudioManager.MODE_NORMAL
                    } catch (_: Exception) {
                        AudioManager.MODE_NORMAL
                    }
                    if (ReceiverCallStateTracker.isCallAudioMode(txCallMode)) {
                        accumulator.reset()
                        silentChunksDuringPlayback = 0
                        audioQueue.offer(
                            AudioStreamProtocol.PcmChunk(
                                pcmBytes = ByteArray(targetPacketBytes),
                                sampleRateHz = targetSampleRateHz,
                                channels = AudioStreamProtocol.DEFAULT_RELAY_CHANNELS,
                                timestampMs = System.currentTimeMillis(),
                                isSilent = true
                            )
                        )
                        UniversalAudioCaptureManager.updateState { cur ->
                            cur.copy(
                                audioLevelNorm = 0f,
                                unsupportedWarning = null,
                                statusMessage = "Paused — call active on transmitter (call audio is never sent to receivers)."
                            )
                        }
                        continue
                    }

                    val monoPcm = AudioStreamProtocol.resamplePcm16ToMono(
                        inputBytes = readBuf,
                        inputByteCount = bytesRead,
                        inputSampleRateHz = captureRateHz,
                        inputChannels = captureChannels,
                        targetSampleRateHz = targetSampleRateHz
                    )
                    if (monoPcm.isEmpty()) continue

                    accumulator.write(monoPcm)
                    if (accumulator.size() < targetPacketBytes) {
                        continue
                    }

                    val allBytes = accumulator.toByteArray()
                    val packetPcm = allBytes.copyOfRange(0, targetPacketBytes)
                    accumulator.reset()
                    if (allBytes.size > targetPacketBytes) {
                        accumulator.write(allBytes, targetPacketBytes, allBytes.size - targetPacketBytes)
                    }

                    val stats = AudioStreamProtocol.analyzePcm16(packetPcm)
                    val playbackRunning = activePlaybackConfigDetected || (audioManager?.isMusicActive == true)

                    if (playbackRunning && stats.isSilent) {
                        silentChunksDuringPlayback++
                    } else if (!stats.isSilent) {
                        silentChunksDuringPlayback = 0
                    }

                    val sourceLabel = resolveActiveSourceLabel(playbackRunning)
                    val showUnsupported = playbackRunning && silentChunksDuringPlayback >= silentThresholdChunks
                    val warningText = if (showUnsupported) {
                        "Audio playback detected on Android, but captured stream is silent. This app may opt out of AudioPlaybackCapture or play DRM-protected content."
                    } else null

                    UniversalAudioCaptureManager.updateState { cur ->
                        val status = when {
                            cur.wifiStatus == WifiConnectionStatus.RECONNECTING -> StreamingStatus.RECONNECTING
                            showUnsupported -> StreamingStatus.UNSUPPORTED_APP
                            else -> StreamingStatus.STREAMING
                        }
                        cur.copy(
                            activeSourceApp = sourceLabel,
                            isExternalPlaybackActive = playbackRunning,
                            audioLevelNorm = stats.normalizedLevel,
                            streamingStatus = status,
                            unsupportedWarning = warningText,
                            statusMessage = warningText ?: if (cur.wifiStatus == WifiConnectionStatus.CONNECTED) {
                                if (useOnlyNashaRelay) {
                                    "Streaming $sourceLabel → LoveBot (Nasha Relay · 24 kHz)"
                                } else {
                                    val modeTag = if (transportMode == AudioTransportMode.CLOUDFLARE_RELAY) "Cloudflare WSS" else "Local Wi-Fi"
                                    "Streaming $sourceLabel → LoveBot ($modeTag · ${targetSampleRateHz / 1000} kHz)"
                                }
                            } else {
                                cur.statusMessage
                            }
                        )
                    }

                    if (!useOnlyNashaRelay) {
                        audioQueue.offer(
                            AudioStreamProtocol.PcmChunk(
                                pcmBytes = packetPcm,
                                sampleRateHz = targetSampleRateHz,
                                channels = AudioStreamProtocol.DEFAULT_RELAY_CHANNELS,
                                timestampMs = System.currentTimeMillis(),
                                isSilent = stats.isSilent
                            )
                        )
                    }

                    // Same Wi-Fi (LOCAL_WIFI) sends DIRECT low-latency UDP (LBAU port 8888) — identical to phone receiver!
                    // In CLOUDFLARE_RELAY mode, mirror Mobile-2 receiver behavior:
                    //   - 100 ms @ 24 kHz mono PCM packets (10 pkt/s)
                    //   - Instant pause/stop flush after ~300 ms silence (STREAM_STOP + media_control "pause")
                    //   - Instant warm resume on sound return (STREAM_SYNC + media_control "play")
                    //   - Live track/artist display sync to ESP32 TFT
                    val relayState = com.lovebot.connect.service.NashaRelayService.uiState.value
                    val relayReadyForMusic = transportMode == AudioTransportMode.CLOUDFLARE_RELAY &&
                        relayState.peerOnline &&
                        relayState.phase != com.lovebot.connect.service.NashaRelayUiState.Phase.SPEAKING
                    if (relayReadyForMusic) {
                        val spPrefs = getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
                        val curTrack = spPrefs.getString("spotify_current_track", "")
                            ?.takeIf { it.isNotBlank() && it != "No track playing" }.orEmpty()
                        val curArtist = spPrefs.getString("spotify_current_artist", "")
                            ?.takeIf { it.isNotBlank() && it != "Open Spotify to play music" }.orEmpty()

                        if (stats.isSilent || !playbackRunning) {
                            nashaSilentStreak++
                            if (nashaMusicActive && nashaSilentStreak >= 3) {
                                // ~300 ms silence / stopped -> flush ESP32 speaker IMMEDIATELY!
                                nashaMusicActive = false
                                nashaMusicSynced = false
                                nashaMusicBuf.reset()
                                com.lovebot.connect.service.NashaRelayService.sendMusicFrame(
                                    com.lovebot.connect.network.NashaRelayProtocol.encodeBinaryFrame(
                                        streamType = com.lovebot.connect.network.NashaRelayProtocol.STREAM_STOP,
                                        sequenceNumber = nashaMusicSeq++,
                                        sampleRateHz = com.lovebot.connect.network.NashaRelayProtocol.TTS_SAMPLE_RATE_HZ,
                                        sessionId = nashaMusicSessionId,
                                        payload = ByteArray(0),
                                        flags = 0
                                    )
                                )
                                com.lovebot.connect.service.NashaRelayService.sendMediaControl(
                                    action = "pause",
                                    track = curTrack,
                                    artist = curArtist
                                )
                                if (useOnlyNashaRelay) {
                                    UniversalAudioCaptureManager.updateState { cur ->
                                        cur.copy(
                                            loveBotPlaying = false,
                                            statusMessage = "Paused — waiting for playback to resume..."
                                        )
                                    }
                                }
                            }
                        } else {
                            nashaSilentStreak = 0
                            val pcm24k = AudioStreamProtocol.resamplePcm16ToMono(
                                inputBytes = packetPcm,
                                inputByteCount = packetPcm.size,
                                inputSampleRateHz = targetSampleRateHz,
                                inputChannels = 1,
                                targetSampleRateHz = com.lovebot.connect.network.NashaRelayProtocol.TTS_SAMPLE_RATE_HZ
                            )
                            val alignedLen = pcm24k.size and 1.inv()
                            if (alignedLen > 0) {
                                if (!nashaMusicSynced || !nashaMusicActive) {
                                    nashaMusicSynced = true
                                    nashaMusicActive = true
                                    nashaLastTrack = curTrack
                                    com.lovebot.connect.service.NashaRelayService.sendMusicFrame(
                                        com.lovebot.connect.network.NashaRelayProtocol.encodeBinaryFrame(
                                            streamType = com.lovebot.connect.network.NashaRelayProtocol.STREAM_SYNC,
                                            sequenceNumber = 0L,
                                            sampleRateHz = com.lovebot.connect.network.NashaRelayProtocol.TTS_SAMPLE_RATE_HZ,
                                            sessionId = nashaMusicSessionId,
                                            payload = ByteArray(0),
                                            flags = 0
                                        )
                                    )
                                    com.lovebot.connect.service.NashaRelayService.sendMediaControl(
                                        action = "play",
                                        track = curTrack,
                                        artist = curArtist
                                    )
                                } else if (curTrack.isNotBlank() && curTrack != nashaLastTrack) {
                                    nashaLastTrack = curTrack
                                    com.lovebot.connect.service.NashaRelayService.sendMediaControl(
                                        action = "play",
                                        track = curTrack,
                                        artist = curArtist
                                    )
                                }
                                nashaMusicBuf.write(pcm24k, 0, alignedLen)
                                while (nashaMusicBuf.size() >= nashaMusicPacketBytes) {
                                    val bufBytes = nashaMusicBuf.toByteArray()
                                    val slice = bufBytes.copyOfRange(0, nashaMusicPacketBytes)
                                    nashaMusicBuf.reset()
                                    if (bufBytes.size > nashaMusicPacketBytes) {
                                        nashaMusicBuf.write(bufBytes, nashaMusicPacketBytes, bufBytes.size - nashaMusicPacketBytes)
                                    }
                                    val frame = com.lovebot.connect.network.NashaRelayProtocol.encodeBinaryFrame(
                                        streamType = com.lovebot.connect.network.NashaRelayProtocol.STREAM_MUSIC_DOWNLINK_24K,
                                        sequenceNumber = nashaMusicSeq++,
                                        sampleRateHz = com.lovebot.connect.network.NashaRelayProtocol.TTS_SAMPLE_RATE_HZ,
                                        sessionId = nashaMusicSessionId,
                                        payload = slice,
                                        flags = com.lovebot.connect.network.NashaRelayProtocol.FLAG_NON_SILENT
                                    )
                                    val sent = com.lovebot.connect.service.NashaRelayService.sendMusicFrame(frame)
                                    if (useOnlyNashaRelay && sent) {
                                        UniversalAudioCaptureManager.updateState { cur ->
                                            cur.copy(
                                                packetsSent = cur.packetsSent + 1,
                                                loveBotReceiving = true,
                                                loveBotPlaying = true,
                                                receiverConnected = true
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else if (nashaMusicSynced && relayState.phase == com.lovebot.connect.service.NashaRelayUiState.Phase.SPEAKING) {
                        nashaMusicBuf.reset()
                        nashaMusicSynced = false
                        nashaMusicActive = false
                        nashaSilentStreak = 0
                    }
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                if (isCapturing.get()) {
                    UniversalAudioCaptureManager.updateState {
                        it.copy(
                            streamingStatus = StreamingStatus.ERROR,
                            errorMessage = e.message ?: "Capture failure",
                            statusMessage = "Audio capture failed: ${e.message ?: "Unknown error"}"
                        )
                    }
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun createPlaybackAudioRecord(projection: MediaProjection): Triple<AudioRecord, Int, Int>? {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(Process.myUid())
            .build()

        // Prefer 48 kHz first to match default 48 kHz relay pipeline without unnecessary resampling
        val candidates = listOf(
            48000 to AudioFormat.CHANNEL_IN_STEREO,
            48000 to AudioFormat.CHANNEL_IN_MONO,
            44100 to AudioFormat.CHANNEL_IN_STEREO,
            44100 to AudioFormat.CHANNEL_IN_MONO
        )

        for ((rate, chMask) in candidates) {
            val chCount = if (chMask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            val minBuf = AudioRecord.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue

            val chunkBytes = ((rate * 20) / 1000) * chCount * 2
            val bufferSize = maxOf(minBuf * 2, chunkBytes * 4)

            try {
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(chMask)
                    .build()

                val record = AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()

                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    return Triple(record, rate, chCount)
                } else {
                    record.release()
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun registerPlaybackObserver() {
        val mgr = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        // Keep the manager for the isMusicActive fallback even if observer
        // registration is denied below.
        audioManager = mgr
        try {
            activePlaybackConfigDetected = mgr.activePlaybackConfigurations.any { cfg ->
                val u = cfg.audioAttributes.usage
                u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME || u == AudioAttributes.USAGE_UNKNOWN
            }
            val cb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                    activePlaybackConfigDetected = configs.any { cfg ->
                        val u = cfg.audioAttributes.usage
                        u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME || u == AudioAttributes.USAGE_UNKNOWN
                    }
                }
            }
            playbackCallback = cb
            mgr.registerAudioPlaybackCallback(cb, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
            // Observer is optional (source-activity detection only). Accessing
            // activePlaybackConfigurations / registering the callback requires
            // MODIFY_AUDIO_SETTINGS on some Android versions/OEMs and throws
            // SecurityException there — that must never crash streaming.
            playbackCallback = null
            activePlaybackConfigDetected = false
        }
    }

    private fun resolveActiveSourceLabel(playbackRunning: Boolean): String {
        if (!playbackRunning) {
            return "Waiting for audio playback in any app"
        }
        val prefs = getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
        val spotifyPlaying = prefs.getBoolean("spotify_is_playing", false)
        val spotifyTrack = prefs.getString("spotify_current_track", null)
        val spotifyArtist = prefs.getString("spotify_current_artist", null)
        return if (spotifyPlaying && !spotifyTrack.isNullOrBlank() && spotifyTrack != "No track playing") {
            if (!spotifyArtist.isNullOrBlank() && spotifyArtist != "Open Spotify to play music") {
                "Spotify · $spotifyTrack — $spotifyArtist"
            } else {
                "Spotify · $spotifyTrack"
            }
        } else {
            "Android Media Playback (Active)"
        }
    }

    private fun stopCaptureResourcesOnly() {
        isCapturing.set(false)
        captureJob?.cancel()
        captureJob = null

        try {
            playbackCallback?.let { audioManager?.unregisterAudioPlaybackCallback(it) }
        } catch (_: Exception) {}
        playbackCallback = null
        activePlaybackConfigDetected = false

        try {
            audioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
                rec.release()
            }
        } catch (_: Exception) {}
        audioRecord = null

        try {
            projectionCallback?.let { mediaProjection?.unregisterCallback(it) }
        } catch (_: Exception) {}
        projectionCallback = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null

        try {
            if (com.lovebot.connect.service.NashaRelayService.uiState.value.peerOnline) {
                com.lovebot.connect.service.NashaRelayService.sendMusicFrame(
                    com.lovebot.connect.network.NashaRelayProtocol.encodeBinaryFrame(
                        streamType = com.lovebot.connect.network.NashaRelayProtocol.STREAM_STOP,
                        sequenceNumber = 0L,
                        sampleRateHz = com.lovebot.connect.network.NashaRelayProtocol.TTS_SAMPLE_RATE_HZ,
                        sessionId = "music-stop",
                        payload = ByteArray(0),
                        flags = 0
                    )
                )
                com.lovebot.connect.service.NashaRelayService.sendMediaControl("stop")
            }
        } catch (_: Exception) {
        }
        try {
            relayClient?.stopStreaming(audioQueue)
        } catch (_: Exception) {
        }
        relayClient = null
        try {
            wifiStreamer.stop(audioQueue)
        } catch (_: Exception) {
        }
        audioQueue.clear()
    }

    private fun stopAllAndFinish(
        finalStatus: StreamingStatus,
        statusMessage: String,
        errorMessage: String?
    ) {
        stopCaptureResourcesOnly()
        UniversalAudioCaptureManager.updateState {
            it.copy(
                projectionConsentGranted = false,
                streamingStatus = finalStatus,
                wifiStatus = WifiConnectionStatus.DISCONNECTED,
                relayConnected = false,
                activeSessionId = null,
                loveBotReceiving = false,
                loveBotPlaying = false,
                bufferFillPct = 0,
                audioLevelNorm = 0f,
                unsupportedWarning = null,
                statusMessage = statusMessage,
                errorMessage = errorMessage
            )
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        stopCaptureResourcesOnly()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.lovebot.connect.audio.ACTION_START"
        const val ACTION_STOP = "com.lovebot.connect.audio.ACTION_STOP"
        const val EXTRA_TRANSPORT_MODE = "extra_transport_mode"
        const val EXTRA_RELAY_URL = "extra_relay_url"
        const val EXTRA_PROFILE_ID = "extra_profile_id"
        const val EXTRA_DEVICE_SECRET = "extra_device_secret"
        const val EXTRA_DEVICE_ID = "extra_device_id"
        const val EXTRA_DEVICE_IDS = "extra_device_ids"
        const val EXTRA_PACKET_MS = "extra_packet_ms"
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_SAMPLE_RATE = "extra_sample_rate"

        private const val CHANNEL_ID = "lovebot_audio_stream_channel"
        private const val NOTIFICATION_ID = 4102
    }
}
