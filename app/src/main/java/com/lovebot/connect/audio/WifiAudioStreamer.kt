package com.lovebot.connect.audio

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
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class WifiConnectionStatus(val label: String) {
    DISCONNECTED("Disconnected"),
    CONNECTING("Connecting..."),
    CONNECTED("Connected"),
    RECONNECTING("Reconnecting..."),
    ERROR("Connection Error")
}

data class LoveBotAudioOutputStatus(
    val connected: Boolean = false,
    val receiving: Boolean = false,
    val playing: Boolean = false,
    val bufferFillPct: Int = 0,
    val underruns: Long = 0L,
    val packetsReceived: Long = 0L,
    val packetsDropped: Long = 0L,
    val sampleRateHz: Int = AudioStreamProtocol.DEFAULT_STREAM_SAMPLE_RATE,
    val errorMessage: String? = null
)

data class StreamerTelemetry(
    val wifiStatus: WifiConnectionStatus = WifiConnectionStatus.DISCONNECTED,
    val packetsSent: Long = 0L,
    val packetsDropped: Long = 0L,
    val outputStatus: LoveBotAudioOutputStatus = LoveBotAudioOutputStatus(),
    val statusDetail: String = ""
)

/**
 * Low-latency Wi-Fi PCM audio streamer (UDP PCM packets + HTTP control/status plane).
 * Handles sequence numbers, CRC32 packet validation, buffer management, connection monitoring,
 * and automatic reconnection without Bluetooth or A2DP.
 */
class WifiAudioStreamer(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    private val active = AtomicBoolean(false)
    private val sequence = AtomicLong(0L)
    private val packetsSent = AtomicLong(0L)

    @Volatile
    private var udpSocket: DatagramSocket? = null

    @Volatile
    private var sendJob: Job? = null

    @Volatile
    private var monitorJob: Job? = null

    private var currentHost: String = ""
    private var currentHttpPort: Int = AudioStreamProtocol.DEFAULT_HTTP_PORT
    private var currentUdpPort: Int = AudioStreamProtocol.DEFAULT_UDP_PORT

    /** Per-receiver session state for multi-target (comma-separated) streaming. */
    private class TargetSession(val host: String, val httpPort: Int) {
        var address: InetAddress? = null
        var udpPort: Int = AudioStreamProtocol.DEFAULT_UDP_PORT
        var connected: Boolean = false
        var needSync: Boolean = true
    }

    private val activeTargets = mutableListOf<TargetSession>()

    fun parseHostAndPort(
        host: String,
        defaultHttpPort: Int = AudioStreamProtocol.DEFAULT_HTTP_PORT
    ): Pair<String, Int> {
        val cleaned = host.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore('/')
            .trim()
        val colonIdx = cleaned.lastIndexOf(':')
        if (colonIdx > 0 && colonIdx < cleaned.length - 1) {
            val portCandidate = cleaned.substring(colonIdx + 1).toIntOrNull()
            if (portCandidate != null && portCandidate in 1..65535) {
                return cleaned.substring(0, colonIdx).trim() to portCandidate
            }
        }
        return cleaned to defaultHttpPort
    }

    fun cleanHost(host: String): String = parseHostAndPort(host).first

    /**
     * Parse a comma-separated target list ("192.168.1.50, 192.168.1.51:8889")
     * into (host, httpPort) pairs. A single host works exactly as before.
     */
    fun parseTargets(
        host: String,
        defaultHttpPort: Int = AudioStreamProtocol.DEFAULT_HTTP_PORT
    ): List<Pair<String, Int>> = host.split(",")
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .map { parseHostAndPort(it, defaultHttpPort) }
        .filter { it.first.isNotBlank() }

    fun start(
        scope: CoroutineScope,
        host: String,
        httpPort: Int = AudioStreamProtocol.DEFAULT_HTTP_PORT,
        udpPort: Int = AudioStreamProtocol.DEFAULT_UDP_PORT,
        sampleRateHz: Int = AudioStreamProtocol.DEFAULT_STREAM_SAMPLE_RATE,
        channels: Int = AudioStreamProtocol.DEFAULT_STREAM_CHANNELS,
        bitsPerSample: Int = AudioStreamProtocol.DEFAULT_BITS_PER_SAMPLE,
        queue: AudioStreamProtocol.BufferedAudioQueue,
        onTelemetry: (StreamerTelemetry) -> Unit
    ) {
        stopInternal(sendStopHttp = false, queue = queue)

        val targets = parseTargets(host, httpPort)
            .map { (h, p) -> TargetSession(h, p) }
        activeTargets.clear()
        activeTargets.addAll(targets)
        val cleanedHost = targets.firstOrNull()?.host ?: ""
        val effectiveHttpPort = targets.firstOrNull()?.httpPort ?: httpPort
        val targetsSummary = targets.joinToString(", ") { "${it.host}:${it.httpPort}" }
        currentHost = cleanedHost
        currentHttpPort = effectiveHttpPort
        currentUdpPort = udpPort
        sequence.set(0L)
        packetsSent.set(0L)
        active.set(true)

        if (targets.isEmpty()) {
            active.set(false)
            onTelemetry(
                StreamerTelemetry(
                    wifiStatus = WifiConnectionStatus.ERROR,
                    outputStatus = LoveBotAudioOutputStatus(errorMessage = "ESP32-S3 IP address is blank"),
                    statusDetail = "Enter a valid LoveBot ESP32-S3 IP address"
                )
            )
            return
        }

        onTelemetry(
            StreamerTelemetry(
                wifiStatus = WifiConnectionStatus.CONNECTING,
                statusDetail = "Negotiating Wi-Fi PCM stream with $targetsSummary..."
            )
        )

        var latestWifiStatus = WifiConnectionStatus.CONNECTING
        var latestOutput = LoveBotAudioOutputStatus()

        fun emit(detail: String) {
            onTelemetry(
                StreamerTelemetry(
                    wifiStatus = latestWifiStatus,
                    packetsSent = packetsSent.get(),
                    packetsDropped = queue.droppedCount(),
                    outputStatus = latestOutput,
                    statusDetail = detail
                )
            )
        }

        sendJob = scope.launch(Dispatchers.IO) {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            } catch (_: Throwable) {}
            var socket: DatagramSocket? = null
            var connected = false
            var consecutiveSendErrors = 0
            var streamStartTimeMs = System.currentTimeMillis()

            suspend fun connectSession(): Boolean {
                var anyConnected = false
                for (target in targets) {
                    if (target.connected) {
                        anyConnected = true
                        continue
                    }
                    val ok = sendStartControl(
                        host = target.host,
                        httpPort = target.httpPort,
                        udpPort = udpPort,
                        sampleRateHz = sampleRateHz,
                        channels = channels,
                        bitsPerSample = bitsPerSample
                    )
                    if (ok.first) {
                        try {
                            target.address = InetAddress.getByName(target.host)
                            if (socket == null || socket?.isClosed == true) {
                                socket = DatagramSocket().also { udpSocket = it }
                            }
                            target.udpPort = ok.second
                            target.needSync = true
                            target.connected = true
                            anyConnected = true
                            if (target === targets.firstOrNull()) {
                                currentUdpPort = ok.second
                            }
                        } catch (e: Exception) {
                            target.connected = false
                            latestOutput = latestOutput.copy(
                                connected = false,
                                errorMessage = e.message ?: "Host lookup failed"
                            )
                        }
                    } else {
                        target.connected = false
                        latestOutput = latestOutput.copy(
                            connected = false,
                            errorMessage = "Receiver unreachable on ${target.host}:${target.httpPort}"
                        )
                    }
                }
                return anyConnected
            }

            try {
                // Initial handshake with automatic retry
                var backoffMs = 800L
                while (isActive && active.get() && !connected) {
                    if (connectSession()) {
                        connected = true
                        latestWifiStatus = WifiConnectionStatus.CONNECTED
                        latestOutput = latestOutput.copy(connected = true, errorMessage = null)
                        streamStartTimeMs = System.currentTimeMillis()
                        emit("Streaming PCM (${sampleRateHz}Hz) to $targetsSummary")
                    } else {
                        latestWifiStatus = WifiConnectionStatus.RECONNECTING
                        queue.clear()
                        emit("LoveBot Wi-Fi unreachable ($targetsSummary). Reconnecting...")
                        delay(backoffMs)
                        backoffMs = (backoffMs + 600L).coerceAtMost(3000L)
                    }
                }

                // Real-time UDP PCM packet transmission loop
                while (isActive && active.get()) {
                    if (!connected) {
                        latestWifiStatus = WifiConnectionStatus.RECONNECTING
                        emit("Reconnecting Wi-Fi stream to $targetsSummary...")
                        if (connectSession()) {
                            connected = true
                            consecutiveSendErrors = 0
                            latestWifiStatus = WifiConnectionStatus.CONNECTED
                            latestOutput = latestOutput.copy(connected = true, errorMessage = null)
                            emit("Wi-Fi audio stream reconnected")
                        } else {
                            queue.clear()
                            delay(1500L)
                            continue
                        }
                    }

                    val chunk = queue.poll(timeoutMs = 10L) ?: continue
                    val sock = socket ?: continue
                    val connectedTargets = targets.filter { it.connected && it.address != null }
                    if (connectedTargets.isEmpty()) continue

                    // Split payloads >1280 B so UDP packets never fragment or exceed ESP32's 4096 B buffer
                    // (critical when hot-swapping mid-song from 200 ms Cloudflare Relay to Local Wi-Fi UDP).
                    val lanCfg = AudioTuningStore.current().lan
                    val frameAlign = (chunk.channels * 2).coerceAtLeast(2)
                    val maxSubBytes = (lanCfg.maxUdpPayloadBytes.coerceIn(512, 1400) / frameAlign) * frameAlign
                    val totalBytes = chunk.pcmBytes.size
                    val baseRelTs = (chunk.timestampMs - streamStartTimeMs).coerceAtLeast(0L)
                    var offset = 0
                    var subIdx = 0
                    var delivered = false
                    var lastError: Exception? = null
                    while (offset < totalBytes || (totalBytes == 0 && subIdx == 0)) {
                        val end = if (totalBytes == 0) 0 else minOf(offset + maxSubBytes, totalBytes)
                        val subPayload = if (offset == 0 && end == totalBytes) {
                            chunk.pcmBytes
                        } else {
                            chunk.pcmBytes.copyOfRange(offset, end)
                        }
                        val subTs = baseRelTs + (if (chunk.sampleRateHz > 0) (offset.toLong() * 1000L) / (chunk.sampleRateHz * frameAlign) else 0L)
                        val seq = sequence.getAndIncrement()
                        val multiTarget = connectedTargets.size >= 2
                        for ((tIdx, target) in connectedTargets.withIndex()) {
                            if (!target.connected || target.address == null) continue
                            val packetBytes = AudioStreamProtocol.buildAudioPacket(
                                sequenceNumber = seq,
                                timestampMs = subTs,
                                sampleRateHz = chunk.sampleRateHz,
                                channels = chunk.channels,
                                pcmPayload = subPayload,
                                isSilent = chunk.isSilent,
                                isSyncMarker = target.needSync || (chunk.isSyncMarker && subIdx == 0)
                            )
                            target.needSync = false
                            try {
                                val dgram = DatagramPacket(
                                    packetBytes, packetBytes.size,
                                    target.address, target.udpPort
                                )
                                sock.send(dgram)
                                packetsSent.incrementAndGet()
                                delivered = true
                            } catch (e: Exception) {
                                lastError = e
                                target.connected = false
                                target.needSync = true
                            }
                            if (multiTarget && tIdx < connectedTargets.lastIndex) {
                                val paceMs = lanCfg.interTargetPacingMs.coerceIn(0, 5).toLong()
                                if (paceMs > 0L) {
                                    try { Thread.sleep(paceMs) } catch (_: InterruptedException) {}
                                }
                            }
                        }
                        if (totalBytes == 0) break
                        offset = end
                        subIdx++
                    }
                    if (delivered) {
                        consecutiveSendErrors = 0
                        if (latestWifiStatus != WifiConnectionStatus.CONNECTED) {
                            latestWifiStatus = WifiConnectionStatus.CONNECTED
                            emit("Streaming audio over Wi-Fi")
                        }
                    } else {
                        consecutiveSendErrors++
                        if (consecutiveSendErrors >= lanCfg.reconnectErrorThreshold.coerceIn(3, 20)) {
                            connected = false
                            targets.forEach { it.connected = false; it.needSync = true }
                            latestWifiStatus = WifiConnectionStatus.RECONNECTING
                            latestOutput = latestOutput.copy(
                                connected = false,
                                receiving = false,
                                playing = false,
                                errorMessage = "Wi-Fi interrupted: ${lastError?.message ?: "Network error"}"
                            )
                            queue.clear()
                            emit("Wi-Fi interrupted. Attempting automatic reconnection...")
                            delay(500L)
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Normal stop
            } catch (e: Exception) {
                // Never escape with an uncaught exception (app crash):
                // surface the failure via telemetry/state instead.
                latestWifiStatus = WifiConnectionStatus.ERROR
                latestOutput = latestOutput.copy(
                    connected = false,
                    receiving = false,
                    playing = false,
                    errorMessage = e.message ?: "Wi-Fi streaming failed"
                )
                emit(latestOutput.errorMessage ?: "Wi-Fi streaming failed")
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {}
                if (udpSocket === socket) {
                    udpSocket = null
                }
            }
        }

        monitorJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && active.get()) {
                    delay(AudioTuningStore.current().lan.statusPollIntervalMs.coerceIn(500, 3000).toLong())
                    if (!active.get()) break
                    var status: LoveBotAudioOutputStatus? = null
                    for (target in targets) {
                        status = fetchOutputStatus(target.host, target.httpPort)
                        if (status != null) break
                    }
                    if (status != null) {
                        latestOutput = status
                        if (latestWifiStatus == WifiConnectionStatus.RECONNECTING && status.connected) {
                            latestWifiStatus = WifiConnectionStatus.CONNECTED
                        }
                        emit(
                            if (status.playing) "LoveBot playing Wi-Fi audio (${status.bufferFillPct}% buffer)"
                            else if (status.receiving) "LoveBot receiving PCM stream"
                            else "Connected to LoveBot ESP32-S3"
                        )
                    } else {
                        latestOutput = latestOutput.copy(
                            connected = false,
                            receiving = false,
                            playing = false,
                            errorMessage = "No status response from $targetsSummary"
                        )
                        if (latestWifiStatus == WifiConnectionStatus.CONNECTED) {
                            latestWifiStatus = WifiConnectionStatus.RECONNECTING
                        }
                        emit("Waiting for LoveBot heartbeat ($targetsSummary)...")
                    }
                }
            } catch (_: CancellationException) {
            }
        }
    }

    fun sendStartControl(
        host: String,
        httpPort: Int = AudioStreamProtocol.DEFAULT_HTTP_PORT,
        udpPort: Int = AudioStreamProtocol.DEFAULT_UDP_PORT,
        sampleRateHz: Int = AudioStreamProtocol.DEFAULT_STREAM_SAMPLE_RATE,
        channels: Int = AudioStreamProtocol.DEFAULT_STREAM_CHANNELS,
        bitsPerSample: Int = AudioStreamProtocol.DEFAULT_BITS_PER_SAMPLE
    ): Pair<Boolean, Int> {
        val (cleaned, effectivePort) = parseHostAndPort(host, httpPort)
        if (cleaned.isBlank()) return false to udpPort
        return try {
            val payload = JSONObject().apply {
                put("sampleRate", sampleRateHz)
                put("channels", channels)
                put("bitsPerSample", bitsPerSample)
                put("udpPort", udpPort)
                put("chunkMs", AudioStreamProtocol.DEFAULT_CHUNK_MS)
            }.toString()

            val req = Request.Builder()
                .url("http://$cleaned:$effectivePort/audio/stream/start")
                .header("Connection", "close")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false to udpPort
                val body = resp.body?.string().orEmpty()
                val negotiatedPort = try {
                    if (body.startsWith("{")) JSONObject(body).optInt("udpPort", udpPort) else udpPort
                } catch (_: Exception) {
                    udpPort
                }
                true to negotiatedPort
            }
        } catch (_: Exception) {
            false to udpPort
        }
    }

    fun fetchOutputStatus(
        host: String,
        httpPort: Int = AudioStreamProtocol.DEFAULT_HTTP_PORT
    ): LoveBotAudioOutputStatus? {
        val (cleaned, effectivePort) = parseHostAndPort(host, httpPort)
        if (cleaned.isBlank()) return null
        return try {
            val req = Request.Builder()
                .url("http://$cleaned:$effectivePort/audio/stream/status")
                .header("Connection", "close")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                if (!body.startsWith("{")) {
                    return LoveBotAudioOutputStatus(connected = true)
                }
                val json = JSONObject(body)
                LoveBotAudioOutputStatus(
                    connected = json.optBoolean("connected", true),
                    receiving = json.optBoolean("receiving", false),
                    playing = json.optBoolean("playing", false),
                    bufferFillPct = json.optInt("bufferFillPct", 0).coerceIn(0, 100),
                    underruns = json.optLong("underruns", 0L),
                    packetsReceived = json.optLong("packetsRx", 0L),
                    packetsDropped = json.optLong("packetsDropped", 0L),
                    sampleRateHz = json.optInt("sampleRate", AudioStreamProtocol.DEFAULT_STREAM_SAMPLE_RATE),
                    errorMessage = json.optString("error", "").takeIf { it.isNotBlank() }
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun sendStopControlSync(
        host: String = currentHost,
        httpPort: Int = currentHttpPort
    ): Boolean {
        val targets = parseTargets(host, httpPort)
        if (targets.isEmpty()) return false
        return targets.any { (cleaned, effectivePort) ->
            try {
                val req = Request.Builder()
                    .url("http://$cleaned:$effectivePort/audio/stream/stop")
                    .header("Connection", "close")
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
                httpClient.newCall(req).execute().use { it.isSuccessful }
            } catch (_: Exception) {
                false
            }
        }
    }

    fun stop(queue: AudioStreamProtocol.BufferedAudioQueue) {
        stopInternal(sendStopHttp = true, queue = queue)
    }

    private fun stopInternal(
        sendStopHttp: Boolean,
        queue: AudioStreamProtocol.BufferedAudioQueue
    ) {
        active.set(false)
        sendJob?.cancel()
        sendJob = null
        monitorJob?.cancel()
        monitorJob = null
        queue.clear()
        try {
            udpSocket?.close()
        } catch (_: Exception) {}
        udpSocket = null

        if (sendStopHttp && activeTargets.isNotEmpty()) {
            val targetsCopy = activeTargets.toList()
            CoroutineScope(Dispatchers.IO).launch {
                for (target in targetsCopy) {
                    sendStopControlSync(target.host, target.httpPort)
                }
            }
        } else if (sendStopHttp && currentHost.isNotBlank()) {
            val hostCopy = currentHost
            val portCopy = currentHttpPort
            CoroutineScope(Dispatchers.IO).launch {
                sendStopControlSync(hostCopy, portCopy)
            }
        }
    }

    companion object {
        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .writeTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .build()
    }
}
