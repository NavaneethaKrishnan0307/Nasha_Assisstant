package com.lovebot.connect.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.lovebot.connect.MainActivity
import com.lovebot.connect.assistant.network.NashaAiApiService
import com.lovebot.connect.assistant.voice.DecodedWavAudio
import com.lovebot.connect.assistant.voice.KokoroModelManager
import com.lovebot.connect.assistant.voice.KokoroModelState
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.assistant.voice.SherpaOnnxKokoroEngine
import com.lovebot.connect.assistant.voice.SpeechChunker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

data class NashaBridgeStatus(
    val running: Boolean = false,
    val connected: Boolean = false,
    val esp32Online: Boolean = false,
    val kokoroReady: Boolean = false,
    val statusText: String = "Stopped",
    val activeVoiceId: String = "",
    val activeVoiceName: String = "",
    val targetDeviceId: String = "",
    val lastError: String? = null
)

/**
 * Remote Kokoro-82M TTS Bridge Service (Android phone -> Cloudflare Durable Object -> ESP32-S3).
 *
 * - Runs Kokoro-82M locally on-device using existing SherpaOnnxKokoroEngine (no Termux/Docker/Python).
 * - Automatically downloads the Kokoro model pack on first launch into app-private storage.
 * - Connects over secure WSS to Cloudflare AudioRelay DO using short-lived HMAC tickets
 *   so Android (e.g. mobile data) and ESP32-S3 (e.g. home Wi-Fi) work across different networks.
 * - Receives `tts_request` frames from ESP32-S3, synthesizes 24 kHz 16-bit mono PCM using the
 *   user's currently selected voice, and streams `LBRA` chunks EXCLUSIVELY to the ESP32-S3 speaker.
 * - Zero modifications to existing Spotify LAN/Cloudflare streaming screens or services.
 */
class NashaRelayBridgeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private lateinit var modelManager: KokoroModelManager
    private lateinit var kokoroEngine: SherpaOnnxKokoroEngine
    private lateinit var settingsProvider: SharedPrefsVoiceSettingsProvider
    private lateinit var relayApi: CloudflareAudioRelayClient

    private val wsOpen = AtomicBoolean(false)
    private val sequence = AtomicLong(1L)
    private var activeSocket: WebSocket? = null
    private var connectLoopJob: Job? = null
    private var synthesisJob: Job? = null
    private var activeRequestId: String = ""

    override fun onCreate() {
        super.onCreate()
        instance = this
        modelManager = KokoroModelManager.getInstance(applicationContext)
        kokoroEngine = SherpaOnnxKokoroEngine.getInstance(modelManager)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        settingsProvider = SharedPrefsVoiceSettingsProvider(prefs)
        relayApi = CloudflareAudioRelayClient(baseUrl = WORKER_BASE_URL)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridge()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SYNC_VOICE -> {
                sendVoiceSync()
                return START_STICKY
            }
        }

        val notif = buildNotification("Starting Nasha Kokoro bridge…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }

        startBridgeIfNeeded()
        return START_STICKY
    }

    override fun onDestroy() {
        stopBridge()
        scope.cancel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startBridgeIfNeeded() {
        if (connectLoopJob?.isActive == true) return

        val voice = settingsProvider.getVoiceSettings()
        updateStatus {
            it.copy(
                running = true,
                statusText = "Initializing Kokoro-82M…",
                activeVoiceId = voice.selectedVoiceId,
                activeVoiceName = voice.selectedVoiceName,
                lastError = null
            )
        }

        // Warm/download Kokoro-82M in parallel so WSS connects to ESP32 IMMEDIATELY (< 1s)!
        scope.launch {
            ensureKokoroModelReady()
        }

        connectLoopJob = scope.launch {
            var backoffMs = 2000L

            while (isActive) {
                try {
                    val profileId = settingsProvider.getOrCreateProfileId()
                    val deviceSecret = settingsProvider.getOrCreateDeviceSecret()
                    Log.i(TAG, "Looking up paired ESP32 for profileId=$profileId")
                    val targetDevice = resolveTargetDeviceId(profileId, deviceSecret)
                    Log.i(TAG, "Resolved targetDevice='$targetDevice'")
                    if (targetDevice.isEmpty()) {
                        updateStatus {
                            it.copy(
                                connected = false,
                                esp32Online = false,
                                statusText = "Waiting for paired ESP32-S3…"
                            )
                        }
                        delay(6000L)
                        continue
                    }

                    val sessionResult = relayApi.createSession(
                        profileId = profileId,
                        deviceSecret = deviceSecret,
                        deviceId = targetDevice,
                        sampleRateHz = TARGET_SAMPLE_RATE_HZ,
                        packetMs = PACKET_DURATION_MS
                    )

                    if (sessionResult !is RelayApiResult.Success) {
                        val msg = (sessionResult as RelayApiResult.Error).message
                        Log.w(TAG, "createSession failed: $msg")
                        updateStatus {
                            it.copy(
                                connected = false,
                                statusText = "Relay retrying…",
                                lastError = msg
                            )
                        }
                        delay(backoffMs)
                        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                        continue
                    }

                    val session = sessionResult.data
                    updateStatus {
                        it.copy(
                            targetDeviceId = session.deviceId,
                            esp32Online = session.receiverOnline,
                            statusText = "Connecting to Cloudflare relay…",
                            lastError = null
                        )
                    }

                    backoffMs = 2000L
                    connectWebSocketAndWait(session)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.w(TAG, "Bridge loop error: ${e.message}")
                    updateStatus {
                        it.copy(
                            connected = false,
                            statusText = "Reconnecting…",
                            lastError = e.message
                        )
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                }
            }
        }
    }

    private suspend fun ensureKokoroModelReady() {
        modelManager.refreshState()
        if (modelManager.currentModelPaths() == null) {
            updateStatus { it.copy(kokoroReady = false, statusText = "Downloading Kokoro-82M model…") }
            updateNotification("Downloading Kokoro-82M model (one-time)…")
            modelManager.startDownload()
            while (modelManager.state.value !is KokoroModelState.Ready) {
                val st = modelManager.state.value
                if (st is KokoroModelState.Error) {
                    updateStatus {
                        it.copy(
                            kokoroReady = false,
                            statusText = "Kokoro download failed",
                            lastError = st.message
                        )
                    }
                    return
                }
                delay(500L)
            }
        }
        val warm = kokoroEngine.warmUp()
        val ready = warm.isSuccess
        updateStatus {
            it.copy(
                kokoroReady = ready,
                statusText = if (ready) "Kokoro-82M ready" else "Kokoro init error",
                lastError = warm.exceptionOrNull()?.message
            )
        }
    }

    private fun resolveTargetDeviceId(profileId: String, deviceSecret: String): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_BRIDGE_DEVICE_ID, "")?.trim().orEmpty()
        if (saved.isNotEmpty()) {
            Log.i(TAG, "Using saved paired deviceId=$saved")
            return saved
        }
        val listed = relayApi.listPairedDevices(profileId, deviceSecret)
        if (listed is RelayApiResult.Success) {
            Log.i(TAG, "listPairedDevices count=${listed.data.size}")
            if (listed.data.isNotEmpty()) {
                val match = listed.data.firstOrNull { it.receiverOnline }
                    ?: listed.data.first()
                prefs.edit().putString(KEY_BRIDGE_DEVICE_ID, match.deviceId).apply()
                return match.deviceId
            }
        } else if (listed is RelayApiResult.Error) {
            Log.w(TAG, "listPairedDevices failed: ${listed.code} ${listed.message}")
        }
        return saved
    }

    private suspend fun connectWebSocketAndWait(session: RelaySessionInfo) {
        val wsUrl = WORKER_BASE_URL
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") + session.wsPath

        val req = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer ${session.wsTicket}")
            .build()

        val closedFlag = AtomicBoolean(false)

        val ws = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                activeSocket = webSocket
                wsOpen.set(true)
                Log.i(TAG, "WSS connected to AudioRelay session=${session.sessionId}")
                updateStatus {
                    it.copy(
                        connected = true,
                        statusText = "Bridge online (ESP32 speaker only)",
                        lastError = null
                    )
                }
                updateNotification("Nasha Kokoro bridge online • ${settingsProvider.getVoiceSettings().selectedVoiceName}")
                sendVoiceSync()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleIncomingControl(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WSS failure: ${t.message}")
                wsOpen.set(false)
                closedFlag.set(true)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "WSS closed ($code): $reason")
                wsOpen.set(false)
                closedFlag.set(true)
            }
        })

        activeSocket = ws
        while (!closedFlag.get() && scope.isActive) {
            delay(500L)
        }
        wsOpen.set(false)
        try { ws.close(1000, "reconnecting") } catch (_: Exception) {}
        activeSocket = null
        updateStatus { it.copy(connected = false, statusText = "Reconnecting…") }
    }

    private fun handleIncomingControl(raw: String) {
        val json = try { JSONObject(raw) } catch (_: Exception) { return }
        when (json.optString("type")) {
            "tts_request" -> {
                val requestId = json.optString("requestId", "")
                val text = json.optString("text", "").trim()
                if (text.isNotEmpty()) {
                    handleTtsRequest(requestId, text)
                }
            }
            "tts_cancel" -> {
                cancelActiveSynthesis(sendStopFrame = true)
            }
            "receiver_telemetry" -> {
                updateStatus { it.copy(esp32Online = true) }
            }
        }
    }

    private fun handleTtsRequest(requestId: String, text: String) {
        cancelActiveSynthesis(sendStopFrame = false)
        activeRequestId = requestId

        synthesisJob = scope.launch {
            val settings = settingsProvider.getVoiceSettings()
            updateStatus {
                it.copy(
                    statusText = "Synthesizing (${settings.selectedVoiceName})…",
                    activeVoiceId = settings.selectedVoiceId,
                    activeVoiceName = settings.selectedVoiceName
                )
            }

            sendJson(JSONObject().apply {
                put("type", "tts_start")
                put("requestId", requestId)
                put("voiceId", settings.selectedVoiceId)
                put("sampleRate", TARGET_SAMPLE_RATE_HZ)
            })

            // Split reply into short clauses via existing SpeechChunker and synthesize concurrently
            // so chunk 1 streams to ESP32 immediately (~0.3-0.5s) while chunk 2+ synthesize in parallel!
            val chunker = SpeechChunker()
            val chunks = (chunker.append(text) + chunker.flush()).ifEmpty { listOf(text) }
            Log.i(TAG, "Pipelined TTS: ${chunks.size} chunk(s) for '${text.take(40)}'")

            val deferreds = chunks.map { piece ->
                async(Dispatchers.IO) { kokoroEngine.synthesize(piece, settings) }
            }

            val ws = activeSocket
            if (ws == null) {
                deferreds.forEach { it.cancel() }
                return@launch
            }

            var sentSync = false
            for ((idx, def) in deferreds.withIndex()) {
                val synthResult = def.await()
                if (synthResult.isFailure) {
                    val err = synthResult.exceptionOrNull()?.message ?: "Kokoro synthesis failed"
                    Log.w(TAG, "Kokoro chunk $idx error: $err")
                    if (idx == 0) {
                        sendJson(JSONObject().apply {
                            put("type", "tts_error")
                            put("requestId", requestId)
                            put("error", err)
                        })
                        updateStatus { it.copy(statusText = "Synthesis error", lastError = err) }
                        deferreds.forEach { it.cancel() }
                        return@launch
                    }
                    continue
                }
                val wav = synthResult.getOrThrow()
                if (!sentSync) {
                    val syncPkt = AudioStreamProtocol.buildRelayPacket(
                        sequenceNumber = sequence.getAndIncrement(),
                        timestampMs = System.currentTimeMillis() and 0xFFFFFFFFL,
                        sampleRateHz = TARGET_SAMPLE_RATE_HZ,
                        channels = 1,
                        bitDepth = 16,
                        pcmPayload = ByteArray(0),
                        packetType = AudioStreamProtocol.RELAY_TYPE_STREAM_SYNC,
                        isSyncMarker = true
                    )
                    ws.send(syncPkt.toByteString())
                    sentSync = true
                }
                streamChunkAsLbra(ws, wav)
            }

            sendJson(JSONObject().apply {
                put("type", "tts_end")
                put("requestId", requestId)
                put("voiceId", settings.selectedVoiceId)
                put("sampleRate", TARGET_SAMPLE_RATE_HZ)
            })
            updateStatus { it.copy(statusText = "Bridge online (ESP32 speaker only)") }
        }
    }

    private suspend fun streamChunkAsLbra(ws: WebSocket, audio: DecodedWavAudio) {
        val pcm24k = resampleTo24kMono(audio)
        val chunkBytes = (TARGET_SAMPLE_RATE_HZ * 2 * PACKET_DURATION_MS) / 1000 // 9600 bytes (200 ms)

        var offset = 0
        while (offset < pcm24k.size && scope.isActive && wsOpen.get()) {
            val end = (offset + chunkBytes).coerceAtMost(pcm24k.size)
            val slice = pcm24k.copyOfRange(offset, end)
            val pkt = AudioStreamProtocol.buildRelayPacket(
                sequenceNumber = sequence.getAndIncrement(),
                timestampMs = System.currentTimeMillis() and 0xFFFFFFFFL,
                sampleRateHz = TARGET_SAMPLE_RATE_HZ,
                channels = 1,
                bitDepth = 16,
                pcmPayload = slice,
                packetType = AudioStreamProtocol.RELAY_TYPE_AUDIO_PCM
            )
            ws.send(pkt.toByteString())
            offset = end
            delay(5L) // Fast smooth burst (well under Cloudflare DO 35 pkt/sec limit)
        }
    }

    private fun resampleTo24kMono(audio: DecodedWavAudio): ByteArray {
        val raw = audio.pcmBytes
        val srcRate = audio.sampleRateHz.coerceAtLeast(8000)
        if (srcRate == TARGET_SAMPLE_RATE_HZ && audio.channels == 1) {
            return raw
        }
        val frameCount = raw.size / (2 * audio.channels.coerceAtLeast(1))
        val monoSrc = ShortArray(frameCount)
        for (i in 0 until frameCount) {
            val byteIdx = i * 2 * audio.channels.coerceAtLeast(1)
            val lo = raw[byteIdx].toInt() and 0xFF
            val hi = raw[byteIdx + 1].toInt()
            monoSrc[i] = ((hi shl 8) or lo).toShort()
        }
        if (srcRate == TARGET_SAMPLE_RATE_HZ) {
            return shortsToLittleEndianBytes(monoSrc)
        }
        val ratio = TARGET_SAMPLE_RATE_HZ.toDouble() / srcRate.toDouble()
        val dstLen = (monoSrc.size * ratio).roundToInt().coerceAtLeast(1)
        val dst = ShortArray(dstLen)
        for (i in 0 until dstLen) {
            val pos = i / ratio
            val idx0 = pos.toInt().coerceIn(0, monoSrc.size - 1)
            val idx1 = (idx0 + 1).coerceIn(0, monoSrc.size - 1)
            val frac = pos - idx0
            val v = monoSrc[idx0] * (1.0 - frac) + monoSrc[idx1] * frac
            dst[i] = v.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return shortsToLittleEndianBytes(dst)
    }

    private fun shortsToLittleEndianBytes(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun cancelActiveSynthesis(sendStopFrame: Boolean) {
        synthesisJob?.cancel()
        synthesisJob = null
        if (sendStopFrame && wsOpen.get()) {
            val stopPkt = AudioStreamProtocol.buildRelayPacket(
                sequenceNumber = sequence.getAndIncrement(),
                timestampMs = System.currentTimeMillis() and 0xFFFFFFFFL,
                sampleRateHz = TARGET_SAMPLE_RATE_HZ,
                channels = 1,
                bitDepth = 16,
                pcmPayload = ByteArray(0),
                packetType = AudioStreamProtocol.RELAY_TYPE_STREAM_STOP
            )
            activeSocket?.send(stopPkt.toByteString())
        }
        activeRequestId = ""
    }

    private fun sendVoiceSync() {
        val voice = settingsProvider.getVoiceSettings()
        updateStatus {
            it.copy(
                activeVoiceId = voice.selectedVoiceId,
                activeVoiceName = voice.selectedVoiceName
            )
        }
        sendJson(JSONObject().apply {
            put("type", "voice_sync")
            put("voiceId", voice.selectedVoiceId)
            put("voiceName", voice.selectedVoiceName)
            put("languageTag", voice.languageTag)
            put("speed", voice.speed.toDouble())
            put("pitch", voice.pitch.toDouble())
        })
    }

    private fun sendJson(obj: JSONObject) {
        if (wsOpen.get()) {
            activeSocket?.send(obj.toString())
        }
    }

    private fun stopBridge() {
        cancelActiveSynthesis(sendStopFrame = true)
        connectLoopJob?.cancel()
        connectLoopJob = null
        try { activeSocket?.close(1000, "service stopped") } catch (_: Exception) {}
        activeSocket = null
        wsOpen.set(false)
        updateStatus { it.copy(running = false, connected = false, statusText = "Stopped") }
    }

    private fun updateStatus(transform: (NashaBridgeStatus) -> NashaBridgeStatus) {
        _status.value = transform(_status.value)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Nasha Remote Voice Bridge",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, NashaRelayBridgeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Nasha Kokoro-82M Bridge")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val TAG = "NashaRelayBridge"
        private const val CHANNEL_ID = "nasha_kokoro_bridge"
        private const val NOTIFICATION_ID = 4401
        private const val PREFS_NAME = "lovebot_preferences"
        private const val KEY_BRIDGE_DEVICE_ID = "nasha_bridge_esp32_device_id"
        private val WORKER_BASE_URL = NashaAiApiService.DEFAULT_ENDPOINT_URL.trimEnd('/')
        private const val TARGET_SAMPLE_RATE_HZ = 24000
        private const val PACKET_DURATION_MS = 200

        const val ACTION_START = "com.lovebot.connect.action.START_NASHA_BRIDGE"
        const val ACTION_STOP = "com.lovebot.connect.action.STOP_NASHA_BRIDGE"
        const val ACTION_SYNC_VOICE = "com.lovebot.connect.action.SYNC_NASHA_VOICE"

        private val _status = MutableStateFlow(NashaBridgeStatus())
        val status: StateFlow<NashaBridgeStatus> = _status.asStateFlow()

        @Volatile
        private var instance: NashaRelayBridgeService? = null

        fun start(context: Context) {
            val intent = Intent(context, NashaRelayBridgeService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, NashaRelayBridgeService::class.java).setAction(ACTION_STOP)
            )
        }

        fun syncVoicePreference(context: Context) {
            if (instance != null) {
                instance?.sendVoiceSync()
            } else {
                context.startService(
                    Intent(context, NashaRelayBridgeService::class.java).setAction(ACTION_SYNC_VOICE)
                )
            }
        }

        /**
         * Exclusive ESP32-S3 speaker routing helper:
         * Returns true when the bridge is active and connected so Android callers
         * can suppress local phone speaker playback for AI replies.
         */
        fun isExclusiveEsp32RoutingActive(): Boolean {
            return _status.value.running && _status.value.connected
        }
    }
}
