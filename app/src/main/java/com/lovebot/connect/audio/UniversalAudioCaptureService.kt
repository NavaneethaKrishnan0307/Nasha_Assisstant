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
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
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
    @Volatile
    private var audioQueue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = 40) // Runtime-tuned capacity
    private val isCapturing = AtomicBoolean(false)

    private var relayClient: CloudflareAudioRelayClient? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null
    private var audioManager: AudioManager? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var connectivityManager: android.net.ConnectivityManager? = null
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private val networkCheckHandler = Handler(Looper.getMainLooper())
    private var pendingNetworkCheck: Runnable? = null
    private var txWakeLock: PowerManager.WakeLock? = null
    private var txWifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var activeTransportMode: AudioTransportMode = AudioTransportMode.CLOUDFLARE_RELAY
    private var activeRelayUrl: String = CloudflareAudioRelayClient.DEFAULT_BASE_URL
    private var activeProfileId: String = ""
    private var activeDeviceSecret: String = ""
    private var activeDeviceId: String = ""
    private var activeDeviceIds: List<String> = emptyList()
    private var activeLocalHost: String = ""
    private var activeSampleRateHz: Int = AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE
    private var activePacketMs: Int = AudioStreamProtocol.DEFAULT_RELAY_PACKET_MS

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

            ACTION_SWITCH_TRANSPORT -> {
                if (!isCapturing.get()) return START_NOT_STICKY
                val modeName = intent.getStringExtra(EXTRA_TRANSPORT_MODE)
                val targetMode = AudioTransportMode.entries.firstOrNull { it.name == modeName }
                    ?: return START_NOT_STICKY
                val hostOverride = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
                switchTransport(targetMode, hostOverride)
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
        stopCaptureResourcesOnly(notifyRelayStop = false)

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
                Log.w("UniversalAudioCaptureSvc", "MediaProjection.Callback.onStop() fired by OS")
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
            Log.e("UniversalAudioCaptureSvc", "createPlaybackAudioRecord returned null")
            stopAllAndFinish(
                finalStatus = StreamingStatus.ERROR,
                statusMessage = "Device refused AudioPlaybackCapture initialization.",
                errorMessage = "AudioRecord failed to initialize for AudioPlaybackCapture"
            )
            return
        }

        AudioTuningStore.ensureLoaded(this)
        val lanTune = AudioTuningStore.current().lan
        val cloudTune = AudioTuningStore.current().cloudRelay
        audioQueue = AudioStreamProtocol.BufferedAudioQueue(
            capacityChunks = lanTune.txQueueCapacityChunks.coerceIn(20, 80)
        )
        val (record, captureRateHz, captureChannels) = initialized
        audioRecord = record
        audioQueue.clear()
        isCapturing.set(true)

        activeTransportMode = transportMode
        activeRelayUrl = relayUrl
        activeProfileId = profileId
        activeDeviceSecret = deviceSecret
        activeDeviceId = deviceId
        activeDeviceIds = deviceIds
        activeLocalHost = localHost
        activeSampleRateHz = targetSampleRateHz
        activePacketMs = if (transportMode == AudioTransportMode.CLOUDFLARE_RELAY) {
            cloudTune.packetDurationMs
        } else {
            packetMs
        }

        Log.i(
            "UniversalAudioCaptureSvc",
            "Capture session starting: mode=${transportMode.name} rate=$targetSampleRateHz pktMs=$activePacketMs cap=${captureRateHz}x$captureChannels dev=$deviceId host=$localHost"
        )
        acquireTxLocks()
        startTransportSender(transportMode)
        registerNetworkAutoSwitchCallback()

        val effectiveChunkMs = if (transportMode == AudioTransportMode.CLOUDFLARE_RELAY) {
            cloudTune.packetDurationMs
        } else {
            lanTune.chunkDurationMs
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
            var lastUiEmitMs = 0L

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

                    val curChunkMs = if (activeTransportMode == AudioTransportMode.CLOUDFLARE_RELAY) {
                        AudioTuningStore.current().cloudRelay.packetDurationMs
                            .coerceIn(AudioStreamProtocol.MIN_RELAY_PACKET_MS, AudioStreamProtocol.MAX_RELAY_PACKET_MS)
                    } else {
                        AudioTuningStore.current().lan.chunkDurationMs.coerceIn(10, 40)
                    }
                    val curPacketBytes = ((targetSampleRateHz * curChunkMs) / 1000) * 2
                    accumulator.write(monoPcm)
                    if (accumulator.size() < curPacketBytes) {
                        continue
                    }

                    val allBytes = accumulator.toByteArray()
                    val packetPcm = allBytes.copyOfRange(0, curPacketBytes)
                    accumulator.reset()
                    if (allBytes.size > curPacketBytes) {
                        accumulator.write(allBytes, curPacketBytes, allBytes.size - curPacketBytes)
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

                    val nowUiMs = System.currentTimeMillis()
                    if (nowUiMs - lastUiEmitMs >= 100L || showUnsupported) {
                        lastUiEmitMs = nowUiMs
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
                                    val modeTag = if (activeTransportMode == AudioTransportMode.CLOUDFLARE_RELAY) "Cloudflare WSS" else "Local Wi-Fi"
                                    "Streaming $sourceLabel → LoveBot ($modeTag · ${targetSampleRateHz / 1000} kHz)"
                                } else {
                                    cur.statusMessage
                                }
                            )
                        }
                    }

                    audioQueue.offer(
                        AudioStreamProtocol.PcmChunk(
                            pcmBytes = packetPcm,
                            sampleRateHz = targetSampleRateHz,
                            channels = AudioStreamProtocol.DEFAULT_RELAY_CHANNELS,
                            timestampMs = System.currentTimeMillis(),
                            isSilent = stats.isSilent
                        )
                    )

                    // Both Same Wi-Fi (LBAU:8888) and Cloudflare Relay (nasha-ai LBRA WSS)
                    // now connect directly to the ESP32-S3 with exact Mobile-2 receiver parity.
                    // Keep nasha-relay 100% dedicated to voice, reminders, chat history & Kokoro TTS!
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
            val bufferSize = maxOf(minBuf * 2, chunkBytes * 12) // 240 ms AudioRecord cushion prevents GC/scheduler frame drops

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
        return if (playbackRunning) {
            "Android Media Playback (Active)"
        } else {
            "Waiting for audio playback in any app"
        }
    }

    private fun startTransportSender(mode: AudioTransportMode) {
        if (mode == AudioTransportMode.CLOUDFLARE_RELAY) {
            // Wake ESP32-S3 LBRA Cloud Audio WebSocket on demand (manual streaming may start before any track metadata)
            runCatching {
                com.lovebot.connect.service.NashaRelayService.sendMediaControlFull(
                    action = "wake_lbra",
                    track = "",
                    artist = "",
                    album = "",
                    positionSec = 0L,
                    durationSec = 0L
                )
            }
            val client = CloudflareAudioRelayClient(baseUrl = activeRelayUrl).also { relayClient = it }
            client.startStreaming(
                scope = serviceScope,
                profileId = activeProfileId,
                deviceSecret = activeDeviceSecret,
                deviceId = activeDeviceId,
                deviceIds = activeDeviceIds,
                sampleRateHz = activeSampleRateHz,
                packetMs = activePacketMs,
                queue = audioQueue,
                onTelemetry = { telemetry ->
                    if (activeTransportMode != AudioTransportMode.CLOUDFLARE_RELAY) return@startStreaming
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
        } else {
            wifiStreamer.start(
                scope = serviceScope,
                host = activeLocalHost,
                httpPort = AudioStreamProtocol.DEFAULT_HTTP_PORT,
                udpPort = AudioStreamProtocol.DEFAULT_UDP_PORT,
                sampleRateHz = activeSampleRateHz,
                channels = AudioStreamProtocol.DEFAULT_STREAM_CHANNELS,
                bitsPerSample = AudioStreamProtocol.DEFAULT_BITS_PER_SAMPLE,
                queue = audioQueue,
                onTelemetry = { telemetry ->
                    if (activeTransportMode != AudioTransportMode.LOCAL_WIFI_UDP) return@start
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
    }

    private fun switchTransport(newMode: AudioTransportMode, hostOverride: String) {
        val hostChanged = newMode == AudioTransportMode.LOCAL_WIFI_UDP &&
            hostOverride.isNotBlank() && hostOverride != activeLocalHost
        if (newMode == activeTransportMode && !hostChanged) return
        Log.i("UniversalAudioCaptureSvc", "Hot-switching transport ${activeTransportMode.name} -> ${newMode.name} (host=$hostOverride)")
        try { relayClient?.stopStreaming(audioQueue) } catch (_: Exception) {}
        relayClient = null
        try { wifiStreamer.stop(audioQueue) } catch (_: Exception) {}
        audioQueue.clear()
        if (hostOverride.isNotBlank()) activeLocalHost = hostOverride
        activeTransportMode = newMode
        UniversalAudioCaptureManager.updateState { cur ->
            cur.copy(
                transportMode = newMode,
                espHost = activeLocalHost,
                relayConnected = false,
                wifiStatus = WifiConnectionStatus.CONNECTING,
                errorMessage = null,
                statusMessage = if (newMode == AudioTransportMode.LOCAL_WIFI_UDP) {
                    "Auto-switched to Local Wi-Fi (LAN) → $activeLocalHost"
                } else {
                    "Auto-switched to Cloudflare Relay..."
                }
            )
        }
        startTransportSender(newMode)
    }

    private fun registerNetworkAutoSwitchCallback() {
        unregisterNetworkAutoSwitchCallback()
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return
            connectivityManager = cm
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                private fun scheduleProbe() {
                    pendingNetworkCheck?.let { networkCheckHandler.removeCallbacks(it) }
                    val r = Runnable {
                        pendingNetworkCheck = null
                        if (isCapturing.get()) {
                            UniversalAudioCaptureManager.autoSwitchTransportIfNeeded(
                                applicationContext,
                                activeLocalHost,
                                force = true
                            )
                        }
                    }
                    pendingNetworkCheck = r
                    networkCheckHandler.postDelayed(r, 1500L)
                }

                override fun onAvailable(network: android.net.Network) = scheduleProbe()
                override fun onLost(network: android.net.Network) = scheduleProbe()
                override fun onCapabilitiesChanged(
                    network: android.net.Network,
                    networkCapabilities: android.net.NetworkCapabilities
                ) {
                    if (networkCapabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
                        scheduleProbe()
                    }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w("UniversalAudioCaptureSvc", "Network callback unavailable: ${e.message}")
        }
    }

    private fun unregisterNetworkAutoSwitchCallback() {
        pendingNetworkCheck?.let { networkCheckHandler.removeCallbacks(it) }
        pendingNetworkCheck = null
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        networkCallback = null
    }

    private fun stopCaptureResourcesOnly(notifyRelayStop: Boolean = true) {
        unregisterNetworkAutoSwitchCallback()
        val hadActiveSession = isCapturing.getAndSet(false) ||
            captureJob != null ||
            audioRecord != null ||
            mediaProjection != null ||
            relayClient != null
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

        if (notifyRelayStop && hadActiveSession) {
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
        releaseTxLocks()
    }

    private fun acquireTxLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && txWakeLock == null) {
                txWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LoveBotConnect:AudioTx").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {}
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null && txWifiLock == null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                txWifiLock = wm.createWifiLock(mode, "LoveBotConnect:AudioTxWifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {}
    }

    private fun releaseTxLocks() {
        try { txWakeLock?.release() } catch (_: Exception) {}
        txWakeLock = null
        try { txWifiLock?.release() } catch (_: Exception) {}
        txWifiLock = null
    }

    private fun stopAllAndFinish(
        finalStatus: StreamingStatus,
        statusMessage: String,
        errorMessage: String?
    ) {
        Log.w("UniversalAudioCaptureSvc", "stopAllAndFinish: status=$finalStatus msg=$statusMessage err=$errorMessage")
        stopCaptureResourcesOnly(notifyRelayStop = true)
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
        const val ACTION_SWITCH_TRANSPORT = "com.lovebot.connect.audio.ACTION_SWITCH_TRANSPORT"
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
