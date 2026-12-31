package com.lovebot.connect.audio

import com.lovebot.connect.assistant.network.NashaAiApiService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class PairedLoveBotDevice(
    val deviceId: String,
    val deviceName: String,
    val pairedAtMs: Long = 0L,
    val lastSeenAtMs: Long = 0L,
    val receiverOnline: Boolean = false,
    val activeSessionId: String? = null
)

data class RelaySessionInfo(
    val sessionId: String,
    val deviceId: String,
    val deviceIds: List<String> = emptyList(),
    val deviceName: String,
    val wsPath: String,
    val wsTicket: String,
    val ticketExpiresAtMs: Long,
    val expiresAtMs: Long,
    val maxDurationSec: Int,
    val dailyRemainingSec: Int,
    val receiverOnline: Boolean,
    val sampleRateHz: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val packetMs: Int
)

sealed interface RelayApiResult<out T> {
    data class Success<T>(val data: T) : RelayApiResult<T>
    data class Error(
        val code: String,
        val message: String,
        val httpStatus: Int = 0
    ) : RelayApiResult<Nothing>
}

data class RelayTelemetry(
    val wifiStatus: WifiConnectionStatus = WifiConnectionStatus.DISCONNECTED,
    val relayConnected: Boolean = false,
    val receiverConnected: Boolean = false,
    val packetsSent: Long = 0L,
    val packetsDropped: Long = 0L,
    val queueFillPct: Int = 0,
    val outputStatus: LoveBotAudioOutputStatus = LoveBotAudioOutputStatus(),
    val sessionId: String? = null,
    val sessionElapsedSec: Long = 0L,
    val maxDurationSec: Int = 1800,
    val dailyRemainingSec: Int = 14400,
    val reconnectAttempt: Int = 0,
    val quotaExceeded: Boolean = false,
    val statusDetail: String = "",
    val errorMessage: String? = null
)

/**
 * Cloudflare Worker + Durable Object internet audio relay client for LoveBot Connect.
 *
 * - Authenticates HTTP API calls with per-install device identity headers
 *   (`X-LoveBot-Profile-Id` + `X-LoveBot-Device-Secret`), never embedding secrets in source or URLs.
 * - Connects over WSS (`Authorization: Bearer <shortLivedWsTicket>`) with standard TLS verification.
 * - Streams raw binary `LBRA` 48 kHz 16-bit mono PCM packets (100–200 ms) with backpressure,
 *   receiver telemetry, Free-plan quota protection, and automatic reconnection.
 */
class CloudflareAudioRelayClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val httpClient: OkHttpClient = defaultOkHttpClient()
) {
    private val active = AtomicBoolean(false)
    private val wsOpen = AtomicBoolean(false)
    private val receiverReady = AtomicBoolean(false)
    private val sequence = AtomicLong(0L)
    private val packetsSent = AtomicLong(0L)
    private val localDropped = AtomicLong(0L)
    private val activeSocketRef = AtomicReference<WebSocket?>(null)
    private val currentSessionRef = AtomicReference<RelaySessionInfo?>(null)

    @Volatile
    private var streamJob: Job? = null

    @Volatile
    private var currentCredentials: Triple<String, String, String>? = null // baseUrl, profileId, deviceSecret

    fun normalizeHttpBase(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        return if (trimmed.isBlank()) DEFAULT_BASE_URL else trimmed
    }

    fun buildWebSocketUrl(httpBaseUrl: String, wsPath: String): String {
        val normalized = normalizeHttpBase(httpBaseUrl)
        val wsBase = when {
            normalized.startsWith("https://", ignoreCase = true) ->
                "wss://" + normalized.substring("https://".length)
            normalized.startsWith("http://", ignoreCase = true) ->
                "ws://" + normalized.substring("http://".length)
            else -> "wss://$normalized"
        }
        val cleanPath = if (wsPath.startsWith("/")) wsPath else "/$wsPath"
        return "$wsBase$cleanPath"
    }

    fun pairWithCode(
        profileId: String,
        deviceSecret: String,
        pairingCode: String,
        deviceName: String? = null
    ): RelayApiResult<PairedLoveBotDevice> {
        val cleanCode = pairingCode.uppercase().replace(Regex("[^A-Z0-9]"), "").trim()
        if (cleanCode.length != 6) {
            return RelayApiResult.Error("INVALID_PAIRING_CODE", "Enter the 6-character pairing code from LoveBot.")
        }
        val bodyJson = JSONObject().apply {
            put("pairingCode", cleanCode)
            if (!deviceName.isNullOrBlank()) put("deviceName", deviceName.trim())
        }
        return executePostJson("/audio/pair", profileId, deviceSecret, bodyJson) { json ->
            val dev = json.optJSONObject("device") ?: JSONObject()
            PairedLoveBotDevice(
                deviceId = dev.optString("deviceId"),
                deviceName = dev.optString("deviceName", "LoveBot ESP32-S3"),
                pairedAtMs = dev.optLong("pairedAt", 0L),
                lastSeenAtMs = dev.optLong("lastSeenAt", 0L),
                receiverOnline = dev.optBoolean("receiverOnline", false),
                activeSessionId = dev.optString("activeSessionId", "").takeIf { it.isNotBlank() }
            )
        }
    }

    fun listPairedDevices(
        profileId: String,
        deviceSecret: String
    ): RelayApiResult<List<PairedLoveBotDevice>> {
        val url = "${normalizeHttpBase(baseUrl)}/audio/pair"
        val req = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .header("X-LoveBot-Profile-Id", profileId)
            .header("X-LoveBot-Device-Secret", deviceSecret)
            .build()
        return executeRequest(req) { json ->
            val arr = json.optJSONArray("devices")
            buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val id = item.optString("deviceId")
                        if (id.isBlank()) continue
                        add(
                            PairedLoveBotDevice(
                                deviceId = id,
                                deviceName = item.optString("deviceName", "LoveBot ESP32-S3"),
                                pairedAtMs = item.optLong("pairedAt", 0L),
                                lastSeenAtMs = item.optLong("lastSeenAt", 0L),
                                receiverOnline = item.optBoolean("receiverOnline", false),
                                activeSessionId = item.optString("activeSessionId", "").takeIf { it.isNotBlank() }
                            )
                        )
                    }
                }
            }
        }
    }

    fun unpairDevice(
        profileId: String,
        deviceSecret: String,
        deviceId: String
    ): RelayApiResult<Boolean> {
        val bodyJson = JSONObject().apply {
            put("action", "unpair")
            put("deviceId", deviceId)
        }
        return executePostJson("/audio/pair", profileId, deviceSecret, bodyJson) {
            it.optBoolean("unpaired", true)
        }
    }

    fun createSession(
        profileId: String,
        deviceSecret: String,
        deviceId: String,
        sampleRateHz: Int = AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE,
        packetMs: Int = AudioStreamProtocol.DEFAULT_RELAY_PACKET_MS,
        deviceIds: List<String> = listOf(deviceId)
    ): RelayApiResult<RelaySessionInfo> {
        val clampedPacketMs = packetMs.coerceIn(
            AudioStreamProtocol.MIN_RELAY_PACKET_MS,
            AudioStreamProtocol.MAX_RELAY_PACKET_MS
        )
        val targetDeviceIds = deviceIds.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            .ifEmpty { listOf(deviceId) }
        val bodyJson = JSONObject().apply {
            put("deviceId", targetDeviceIds.first())
            put("deviceIds", JSONArray(targetDeviceIds))
            put("sampleRate", sampleRateHz)
            put("channels", AudioStreamProtocol.DEFAULT_RELAY_CHANNELS)
            put("bitsPerSample", AudioStreamProtocol.DEFAULT_RELAY_BITS_PER_SAMPLE)
            put("packetMs", clampedPacketMs)
        }
        return executePostJson("/audio/session/create", profileId, deviceSecret, bodyJson) { json ->
            val info = parseSessionInfo(json, deviceId, sampleRateHz, clampedPacketMs)
            android.util.Log.i(
                "CloudflareAudioRelay",
                "createSession OK: sid=${info.sessionId.take(8)} targets=$targetDeviceIds rxOnline=${info.receiverOnline} rate=${info.sampleRateHz} pktMs=${info.packetMs}"
            )
            info
        }
    }

    fun refreshSessionTicket(
        profileId: String,
        deviceSecret: String,
        sessionId: String,
        fallbackDeviceId: String = ""
    ): RelayApiResult<RelaySessionInfo> {
        val bodyJson = JSONObject().apply {
            put("sessionId", sessionId)
        }
        return executePostJson("/audio/session/join", profileId, deviceSecret, bodyJson) { json ->
            parseSessionInfo(
                json = json,
                fallbackDeviceId = json.optString("deviceId", fallbackDeviceId),
                fallbackRate = AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE,
                fallbackPacketMs = AudioStreamProtocol.DEFAULT_RELAY_PACKET_MS
            )
        }
    }

    fun stopSessionRemote(
        profileId: String,
        deviceSecret: String,
        sessionId: String,
        reason: String = "Stopped by user"
    ): RelayApiResult<Boolean> {
        val bodyJson = JSONObject().apply {
            put("action", "stop")
            put("sessionId", sessionId)
            put("reason", reason)
        }
        return executePostJson("/audio/session/join", profileId, deviceSecret, bodyJson) {
            it.optBoolean("stopped", true)
        }
    }

    fun startStreaming(
        scope: CoroutineScope,
        profileId: String,
        deviceSecret: String,
        deviceId: String,
        deviceIds: List<String> = listOf(deviceId),
        sampleRateHz: Int = AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE,
        packetMs: Int = AudioStreamProtocol.DEFAULT_RELAY_PACKET_MS,
        queue: AudioStreamProtocol.BufferedAudioQueue,
        onTelemetry: (RelayTelemetry) -> Unit
    ) {
        stopStreamingInternal(sendRemoteStop = false, queue = queue)

        val cleanBase = normalizeHttpBase(baseUrl)
        currentCredentials = Triple(cleanBase, profileId, deviceSecret)
        sequence.set(0L)
        packetsSent.set(0L)
        localDropped.set(0L)
        receiverReady.set(false)
        wsOpen.set(false)
        active.set(true)

        val clampedPacketMs = packetMs.coerceIn(
            AudioStreamProtocol.MIN_RELAY_PACKET_MS,
            AudioStreamProtocol.MAX_RELAY_PACKET_MS
        )

        var latestOutput = LoveBotAudioOutputStatus(sampleRateHz = sampleRateHz)
        var latestWifiStatus = WifiConnectionStatus.CONNECTING
        var sessionStartMs = System.currentTimeMillis()
        var currentMaxDurationSec = 1800
        var currentDailyRemainingSec = 14400
        var latestReconnectAttempt = 0
        var latestQuotaExceeded = false
        var latestError: String? = null

        fun emit(detail: String) {
            val elapsed = ((System.currentTimeMillis() - sessionStartMs) / 1000L).coerceAtLeast(0L)
            onTelemetry(
                RelayTelemetry(
                    wifiStatus = latestWifiStatus,
                    relayConnected = wsOpen.get(),
                    receiverConnected = receiverReady.get(),
                    packetsSent = packetsSent.get(),
                    packetsDropped = localDropped.get() + queue.droppedCount(),
                    queueFillPct = queue.fillPercent(),
                    outputStatus = latestOutput,
                    sessionId = currentSessionRef.get()?.sessionId,
                    sessionElapsedSec = elapsed,
                    maxDurationSec = currentMaxDurationSec,
                    dailyRemainingSec = currentDailyRemainingSec,
                    reconnectAttempt = latestReconnectAttempt,
                    quotaExceeded = latestQuotaExceeded,
                    statusDetail = detail,
                    errorMessage = latestError
                )
            )
        }

        emit("Creating Cloudflare Audio Relay session...")

        streamJob = scope.launch(Dispatchers.IO) {
            var session: RelaySessionInfo? = null
            var backoffMs = 1000L
            var needSyncMarker = true
            var lastPingAt = 0L
            var consecutiveSilentPackets = 0
            var sourceSilenceControlSent = false

            try {
                while (isActive && active.get()) {
                    // 1. Obtain or refresh session + short-lived WS ticket if needed
                    if (session == null) {
                        when (val created = createSession(profileId, deviceSecret, deviceId, sampleRateHz, clampedPacketMs, deviceIds)) {
                            is RelayApiResult.Success -> {
                                session = created.data
                                currentSessionRef.set(session)
                                sessionStartMs = System.currentTimeMillis()
                                currentMaxDurationSec = session.maxDurationSec
                                currentDailyRemainingSec = session.dailyRemainingSec
                                receiverReady.set(session.receiverOnline)
                                latestError = null
                                latestQuotaExceeded = false
                            }
                            is RelayApiResult.Error -> {
                                val isQuota = created.code == "QUOTA_EXCEEDED" || created.httpStatus == 429
                                latestQuotaExceeded = isQuota
                                latestError = created.message
                                latestWifiStatus = if (isQuota) WifiConnectionStatus.ERROR else WifiConnectionStatus.RECONNECTING
                                emit(created.message)
                                if (isQuota || created.code == "DEVICE_NOT_PAIRED" || created.httpStatus == 403) {
                                    active.set(false)
                                    break
                                }
                                latestReconnectAttempt++
                                delay(backoffMs)
                                backoffMs = (backoffMs * 2).coerceAtMost(8000L)
                                continue
                            }
                        }
                    } else if (System.currentTimeMillis() >= session.ticketExpiresAtMs - 10_000L) {
                        when (val refreshed = refreshSessionTicket(profileId, deviceSecret, session.sessionId, deviceId)) {
                            is RelayApiResult.Success -> {
                                session = refreshed.data
                                currentSessionRef.set(session)
                            }
                            is RelayApiResult.Error -> {
                                // Session expired or closed remotely; create a fresh session
                                session = null
                                currentSessionRef.set(null)
                                continue
                            }
                        }
                    }

                    // 2. Open WebSocket with short-lived Bearer ticket in Authorization header (no URL secrets)
                    val activeSession = session
                    val wsUrl = buildWebSocketUrl(cleanBase, activeSession.wsPath)
                    val wsClosedOrFailed = AtomicBoolean(false)
                    val openSignal = AtomicBoolean(false)

                    val wsRequest = Request.Builder()
                        .url(wsUrl)
                        .header("Authorization", "Bearer ${activeSession.wsTicket}")
                        .header("X-Audio-Session-Id", activeSession.sessionId)
                        .build()

                    val listener = object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            wsOpen.set(true)
                            openSignal.set(true)
                            latestWifiStatus = WifiConnectionStatus.CONNECTED
                            latestReconnectAttempt = 0
                            latestError = null
                            needSyncMarker = true
                            backoffMs = 1000L

                            val negJson = JSONObject().apply {
                                put("type", "format_negotiation")
                                put("sampleRate", sampleRateHz)
                                put("channels", AudioStreamProtocol.DEFAULT_RELAY_CHANNELS)
                                put("bitsPerSample", AudioStreamProtocol.DEFAULT_RELAY_BITS_PER_SAMPLE)
                                put("packetMs", clampedPacketMs)
                            }.toString()
                            webSocket.send(negJson)

                            emit(
                                if (receiverReady.get()) {
                                    "Streaming via Cloudflare Relay → ${activeSession.deviceName}"
                                } else {
                                    "Relay connected. Waiting for ${activeSession.deviceName} receiver..."
                                }
                            )
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val msg = try { JSONObject(text) } catch (_: Exception) { null } ?: return
                            when (msg.optString("type")) {
                                "peer_status" -> {
                                    val rxOnline = msg.optBoolean("receiverConnected", false)
                                    receiverReady.set(rxOnline)
                                    android.util.Log.i("CloudflareAudioRelay", "peer_status: rxOnline=$rxOnline waiting=${msg.optBoolean("waiting", false)}")
                                    latestOutput = latestOutput.copy(
                                        connected = rxOnline,
                                        receiving = if (!rxOnline) false else latestOutput.receiving,
                                        playing = if (!rxOnline) false else latestOutput.playing
                                    )
                                    emit(
                                        if (rxOnline) "LoveBot ESP32-S3 connected on Cloudflare Relay"
                                        else "Waiting for LoveBot ESP32-S3 receiver to join..."
                                    )
                                }
                                "receiver_telemetry" -> {
                                    receiverReady.set(true)
                                    // org.json optString returns the literal string
                                    // "null" for a JSON null value — never surface it.
                                    val err = msg.optString("error", "").takeIf { it.isNotBlank() && it != "null" }
                                    latestOutput = LoveBotAudioOutputStatus(
                                        connected = true,
                                        receiving = msg.optBoolean("receiving", false),
                                        playing = msg.optBoolean("playing", false),
                                        bufferFillPct = msg.optInt("bufferFillPct", 0).coerceIn(0, 100),
                                        underruns = msg.optLong("underruns", 0L),
                                        packetsReceived = msg.optLong("packetsRx", 0L),
                                        packetsDropped = msg.optLong("packetsDropped", 0L),
                                        sampleRateHz = msg.optInt("sampleRate", sampleRateHz),
                                        errorMessage = err
                                    )
                                    emit(
                                        if (latestOutput.playing) {
                                            "Playing on LoveBot (${latestOutput.bufferFillPct}% buffer)"
                                        } else if (latestOutput.receiving) {
                                            "LoveBot buffering audio (${latestOutput.bufferFillPct}%)"
                                        } else {
                                            "LoveBot connected via Cloudflare Relay"
                                        }
                                    )
                                }
                                "quota_exceeded" -> {
                                    if (msg.optString("error") == "SESSION_EXPIRED") {
                                        // 30-minute per-session limit reached (not the
                                        // daily quota): drop this socket and let the
                                        // loop create a fresh session automatically.
                                        // The daily QUOTA_EXCEEDED (429 on create)
                                        // still stops streaming below.
                                        session = null
                                        latestError = null
                                        latestWifiStatus = WifiConnectionStatus.RECONNECTING
                                        wsClosedOrFailed.set(true)
                                        emit("Relay session expired — starting a new session...")
                                    } else {
                                        latestQuotaExceeded = true
                                        latestError = msg.optString("message", "Relay quota limit reached.")
                                        latestWifiStatus = WifiConnectionStatus.ERROR
                                        active.set(false)
                                        wsClosedOrFailed.set(true)
                                        emit(latestError ?: "Quota limit reached")
                                    }
                                }
                                "stop", "stopped" -> {
                                    wsClosedOrFailed.set(true)
                                }
                                "error" -> {
                                    val errMsg = msg.optString("message", "Relay error")
                                    latestError = errMsg
                                    emit(errMsg)
                                }
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            wsOpen.set(false)
                            wsClosedOrFailed.set(true)
                            webSocket.close(1000, null)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            wsOpen.set(false)
                            wsClosedOrFailed.set(true)
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            wsOpen.set(false)
                            wsClosedOrFailed.set(true)
                            val code = response?.code ?: 0
                            latestError = if (code == 401 || code == 403 || code == 410) {
                                "Relay ticket expired or rejected (HTTP $code)"
                            } else {
                                t.message ?: "WebSocket connection interrupted"
                            }
                            if (code == 401 || code == 410) {
                                // Force ticket/session refresh on next loop
                                session = null
                            }
                        }
                    }

                    val socket = httpClient.newWebSocket(wsRequest, listener)
                    activeSocketRef.set(socket)

                    // Wait briefly for initial open or failure before entering send loop
                    val connectDeadline = System.currentTimeMillis() + 5000L
                    while (isActive && active.get() && !openSignal.get() && !wsClosedOrFailed.get() &&
                        System.currentTimeMillis() < connectDeadline
                    ) {
                        delay(40L)
                    }

                    // 3. Binary packet send loop while socket stays open
                    var lastTxLogAt = System.currentTimeMillis()
                    var lastTxSent = packetsSent.get()
                    var lastTxBytes = 0L
                    while (isActive && active.get() && !wsClosedOrFailed.get()) {
                        val now = System.currentTimeMillis()
                        if (now - lastPingAt >= 12_000L && wsOpen.get()) {
                            lastPingAt = now
                            socket.send(JSONObject().apply {
                                put("type", "ping")
                                put("ts", now)
                            }.toString())
                        }
                        if (now - lastTxLogAt >= 5_000L) {
                            val curSent = packetsSent.get()
                            val dSent = curSent - lastTxSent
                            val elapsed = (now - lastTxLogAt).coerceAtLeast(1L)
                            val kbps = (lastTxBytes * 8L) / elapsed
                            android.util.Log.i(
                                "CloudflareAudioRelay",
                                "TX stats: sent=$curSent (+$dSent in ${elapsed}ms, ${kbps} kbps) drop=${localDropped.get()} qDrop=${queue.droppedCount()} qFill=${queue.size()}/${queue.capacityChunks} wsQ=${socket.queueSize()} B"
                            )
                            lastTxLogAt = now
                            lastTxSent = curSent
                            lastTxBytes = 0L
                        }

                        val chunk = queue.poll(timeoutMs = 50L) ?: continue
                        if (!wsOpen.get()) continue

                        // Out-of-band stop signal only after ~1.0 s of SUSTAINED silence
                        // (10 packets at 100 ms) so quiet song intros/bridges never cut playback.
                        if (chunk.isSilent) {
                            consecutiveSilentPackets++
                            if (consecutiveSilentPackets >= 10 && !sourceSilenceControlSent) {
                                sourceSilenceControlSent = true
                                socket.send(JSONObject().apply {
                                    put("type", "source_silence")
                                }.toString())
                            }
                        } else {
                            consecutiveSilentPackets = 0
                            sourceSilenceControlSent = false
                        }

                        val seq = sequence.getAndIncrement()
                        // Backpressure guard: prevent OkHttp WebSocket send queue from bloating
                        if (socket.queueSize() > MAX_WS_QUEUE_BYTES) {
                            localDropped.incrementAndGet()
                            android.util.Log.w("CloudflareAudioRelay", "TX backpressure drop seq=$seq wsQ=${socket.queueSize()} B")
                            continue
                        }

                        val relTs = (chunk.timestampMs - sessionStartMs).coerceAtLeast(0L)
                        val packetType = when {
                            needSyncMarker || chunk.isSyncMarker -> AudioStreamProtocol.RELAY_TYPE_STREAM_SYNC
                            chunk.isSilent -> AudioStreamProtocol.RELAY_TYPE_SILENCE_FRAME
                            else -> AudioStreamProtocol.RELAY_TYPE_AUDIO_PCM
                        }
                        val useAdpcm = !chunk.isSilent && chunk.pcmBytes.size >= 4
                        val encodedPayload = when {
                            useAdpcm -> AudioStreamProtocol.encodeImaAdpcm(chunk.pcmBytes)
                            chunk.isSilent -> ByteArray(2) // Tiny silence frame instead of 6,400 zero bytes (256 kbps -> ~1 kbps!)
                            else -> chunk.pcmBytes
                        }
                        val packetCodec = if (useAdpcm) {
                            AudioStreamProtocol.RELAY_CODEC_IMA_ADPCM
                        } else {
                            AudioStreamProtocol.RELAY_CODEC_PCM_S16LE
                        }
                        val packetBytes = AudioStreamProtocol.buildRelayPacket(
                            sequenceNumber = seq,
                            timestampMs = relTs,
                            sampleRateHz = chunk.sampleRateHz,
                            channels = chunk.channels,
                            bitDepth = AudioStreamProtocol.DEFAULT_RELAY_BITS_PER_SAMPLE,
                            pcmPayload = encodedPayload,
                            packetType = packetType,
                            codec = packetCodec,
                            isSilent = chunk.isSilent,
                            isSyncMarker = needSyncMarker || chunk.isSyncMarker
                        )
                        needSyncMarker = false

                        val sentOk = socket.send(ByteString.of(*packetBytes))
                        if (sentOk) {
                            packetsSent.incrementAndGet()
                            lastTxBytes += packetBytes.size
                        } else {
                            localDropped.incrementAndGet()
                            android.util.Log.w("CloudflareAudioRelay", "TX socket.send returned false seq=$seq")
                        }
                    }

                    try {
                        socket.close(1000, "Reconnecting or stopping")
                    } catch (_: Exception) {}
                    if (activeSocketRef.get() === socket) {
                        activeSocketRef.set(null)
                    }
                    wsOpen.set(false)

                    if (!isActive || !active.get()) break

                    latestWifiStatus = WifiConnectionStatus.RECONNECTING
                    latestReconnectAttempt++
                    queue.clear()
                    emit("Relay connection interrupted. Reconnecting (#$latestReconnectAttempt)...")
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(8000L)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                // Never escape the coroutine with an uncaught exception:
                // that crashes the whole app. Surface it as telemetry instead.
                if (active.get()) {
                    latestError = e.message ?: "Relay streaming failed"
                    latestWifiStatus = WifiConnectionStatus.RECONNECTING
                    try {
                        emit(latestError ?: "Relay streaming failed")
                    } catch (_: Exception) {
                    }
                }
            } finally {
                wsOpen.set(false)
                activeSocketRef.getAndSet(null)?.let { sock ->
                    try { sock.close(1000, "Stopped") } catch (_: Exception) {}
                }
            }
        }
    }

    fun stopStreaming(queue: AudioStreamProtocol.BufferedAudioQueue) {
        stopStreamingInternal(sendRemoteStop = true, queue = queue)
    }

    /**
     * Out-of-band prompt-stop signal, callable from the capture thread the
     * moment silence is detected (20-40 ms slices) instead of waiting for
     * the send loop to reach the silent packet in the queue.
     */
    fun sendSourceSilenceControl() {
        val socket = activeSocketRef.get() ?: return
        try {
            socket.send(JSONObject().apply {
                put("type", "source_silence")
            }.toString())
        } catch (_: Exception) {
        }
    }

    private fun stopStreamingInternal(
        sendRemoteStop: Boolean,
        queue: AudioStreamProtocol.BufferedAudioQueue
    ) {
        active.set(false)
        wsOpen.set(false)
        receiverReady.set(false)

        val socket = activeSocketRef.getAndSet(null)
        if (sendRemoteStop && socket != null) {
            try {
                socket.send(JSONObject().apply {
                    put("type", "stop")
                    put("reason", "Stopped by user")
                }.toString())
            } catch (_: Exception) {}
        }
        try {
            socket?.close(1000, "Streaming stopped")
        } catch (_: Exception) {}

        streamJob?.cancel()
        streamJob = null
        queue.clear()

        val session = currentSessionRef.getAndSet(null)
        val creds = currentCredentials
        if (sendRemoteStop && session != null && creds != null) {
            CoroutineScope(Dispatchers.IO).launch {
                stopSessionRemote(
                    profileId = creds.second,
                    deviceSecret = creds.third,
                    sessionId = session.sessionId
                )
            }
        }
    }

    private fun parseSessionInfo(
        json: JSONObject,
        fallbackDeviceId: String,
        fallbackRate: Int,
        fallbackPacketMs: Int
    ): RelaySessionInfo {
        val fmt = json.optJSONObject("audioFormat")
        val parsedDeviceIds = buildList {
            val arr = json.optJSONArray("deviceIds")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i).trim()
                    if (id.isNotBlank() && id != "null") add(id)
                }
            }
        }
        return RelaySessionInfo(
            sessionId = json.optString("sessionId"),
            deviceId = json.optString("deviceId", fallbackDeviceId),
            deviceIds = parsedDeviceIds.ifEmpty { listOf(json.optString("deviceId", fallbackDeviceId)) },
            deviceName = json.optString("deviceName", "LoveBot ESP32-S3"),
            wsPath = json.optString("wsPath", "/audio/connect"),
            wsTicket = json.optString("wsTicket"),
            ticketExpiresAtMs = json.optLong("ticketExpiresAt", System.currentTimeMillis() + 120_000L),
            expiresAtMs = json.optLong("expiresAt", System.currentTimeMillis() + 1_800_000L),
            maxDurationSec = json.optInt("maxDurationSec", 1800),
            dailyRemainingSec = json.optInt("dailyRemainingSec", 14400),
            receiverOnline = json.optBoolean("receiverOnline", false),
            sampleRateHz = fmt?.optInt("sampleRate", fallbackRate) ?: fallbackRate,
            channels = fmt?.optInt("channels", AudioStreamProtocol.DEFAULT_RELAY_CHANNELS)
                ?: AudioStreamProtocol.DEFAULT_RELAY_CHANNELS,
            bitsPerSample = fmt?.optInt("bitsPerSample", AudioStreamProtocol.DEFAULT_RELAY_BITS_PER_SAMPLE)
                ?: AudioStreamProtocol.DEFAULT_RELAY_BITS_PER_SAMPLE,
            packetMs = fmt?.optInt("packetMs", fallbackPacketMs) ?: fallbackPacketMs
        )
    }

    private fun <T> executePostJson(
        path: String,
        profileId: String,
        deviceSecret: String,
        body: JSONObject,
        mapper: (JSONObject) -> T
    ): RelayApiResult<T> {
        val url = "${normalizeHttpBase(baseUrl)}$path"
        val req = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .header("X-LoveBot-Profile-Id", profileId)
            .header("X-LoveBot-Device-Secret", deviceSecret)
            .build()
        return executeRequest(req, mapper)
    }

    private fun <T> executeRequest(
        request: Request,
        mapper: (JSONObject) -> T
    ): RelayApiResult<T> {
        return try {
            httpClient.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = try {
                    if (raw.startsWith("{")) JSONObject(raw) else JSONObject()
                } catch (_: Exception) {
                    JSONObject()
                }
                if (!resp.isSuccessful || !json.optBoolean("ok", resp.isSuccessful)) {
                    val code = json.optString("error", "HTTP_${resp.code}")
                    val msg = json.optString("message", "")
                        .takeIf { it.isNotBlank() && it != "null" }
                        ?: resp.message.takeIf { it.isNotBlank() && it != "null" }
                        ?: "Request failed (${resp.code})"
                    RelayApiResult.Error(code = code, message = msg, httpStatus = resp.code)
                } else {
                    RelayApiResult.Success(mapper(json))
                }
            }
        } catch (e: Exception) {
            RelayApiResult.Error(
                code = "NETWORK_ERROR",
                message = e.message ?: "Unable to reach Cloudflare Audio Relay"
            )
        }
    }

    companion object {
        val DEFAULT_BASE_URL: String = NashaAiApiService.DEFAULT_ENDPOINT_URL.trimEnd('/')

        /**
         * Resolve the relay base URL from the shared TTS-server preference.
         *
         * The relay is always the Cloudflare Worker (HTTPS). The TTS preference
         * may legitimately point at a local VoiceBox gateway for emulator/LAN
         * testing (http://10.0.2.2:17860, http://192.168.x.x:17860, localhost) —
         * relay calls to such an address can never succeed, so only an HTTPS
         * configured URL is honoured; everything else falls back to the
         * deployed Worker relay.
         */
        fun resolveRelayEndpoint(configured: String?): String {
            val trimmed = configured?.trim()?.trimEnd('/')
            return if (!trimmed.isNullOrBlank() && trimmed.startsWith("https://")) {
                trimmed
            } else {
                DEFAULT_BASE_URL
            }
        }
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_WS_QUEUE_BYTES = 256 * 1024L

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
