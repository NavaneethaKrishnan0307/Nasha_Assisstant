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

        val (cleanedHost, effectiveHttpPort) = parseHostAndPort(host, httpPort)
        currentHost = cleanedHost
        currentHttpPort = effectiveHttpPort
        currentUdpPort = udpPort
        sequence.set(0L)
        packetsSent.set(0L)
        active.set(true)

        if (cleanedHost.isBlank()) {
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
                statusDetail = "Negotiating Wi-Fi PCM stream with $cleanedHost..."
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
            var targetAddress: InetAddress? = null
            var socket: DatagramSocket? = null
            var connected = false
            var consecutiveSendErrors = 0
            var streamStartTimeMs = System.currentTimeMillis()
            var needSyncMarker = true

            suspend fun connectSession(): Boolean {
                val ok = sendStartControl(
                    host = cleanedHost,
                    httpPort = effectiveHttpPort,
                    udpPort = udpPort,
                    sampleRateHz = sampleRateHz,
                    channels = channels,
                    bitsPerSample = bitsPerSample
                )
                return if (ok.first) {
                    try {
                        targetAddress = InetAddress.getByName(cleanedHost)
                        if (socket == null || socket?.isClosed == true) {
                            socket = DatagramSocket().also { udpSocket = it }
                        }
                        currentUdpPort = ok.second
                        needSyncMarker = true
                        true
                    } catch (e: Exception) {
                        latestOutput = latestOutput.copy(
                            connected = false,
                            errorMessage = e.message ?: "Host lookup failed"
                        )
                        false
                    }
                } else {
                    latestOutput = latestOutput.copy(
                        connected = false,
                        errorMessage = "ESP32-S3 unreachable on $cleanedHost:$effectiveHttpPort"
                    )
                    false
                }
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
                        emit("Streaming PCM (${sampleRateHz}Hz) to $cleanedHost:$currentUdpPort")
                    } else {
                        latestWifiStatus = WifiConnectionStatus.RECONNECTING
                        queue.clear()
                        emit("LoveBot Wi-Fi unreachable ($cleanedHost). Reconnecting...")
                        delay(backoffMs)
                        backoffMs = (backoffMs + 600L).coerceAtMost(3000L)
                    }
                }

                // Real-time UDP PCM packet transmission loop
                while (isActive && active.get()) {
                    if (!connected) {
                        latestWifiStatus = WifiConnectionStatus.RECONNECTING
                        emit("Reconnecting Wi-Fi stream to $cleanedHost...")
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

                    val chunk = queue.poll(timeoutMs = 30L) ?: continue
                    val addr = targetAddress ?: continue
                    val sock = socket ?: continue

                    val seq = sequence.getAndIncrement()
                    val relTs = (chunk.timestampMs - streamStartTimeMs).coerceAtLeast(0L)
                    val packetBytes = AudioStreamProtocol.buildAudioPacket(
                        sequenceNumber = seq,
                        timestampMs = relTs,
                        sampleRateHz = chunk.sampleRateHz,
                        channels = chunk.channels,
                        pcmPayload = chunk.pcmBytes,
                        isSilent = chunk.isSilent,
                        isSyncMarker = needSyncMarker || chunk.isSyncMarker
                    )
                    needSyncMarker = false

                    try {
                        val dgram = DatagramPacket(packetBytes, packetBytes.size, addr, currentUdpPort)
                        sock.send(dgram)
                        packetsSent.incrementAndGet()
                        consecutiveSendErrors = 0
                        if (latestWifiStatus != WifiConnectionStatus.CONNECTED) {
                            latestWifiStatus = WifiConnectionStatus.CONNECTED
                            emit("Streaming audio over Wi-Fi")
                        }
                    } catch (e: Exception) {
                        consecutiveSendErrors++
                        if (consecutiveSendErrors >= 10) {
                            connected = false
                            latestWifiStatus = WifiConnectionStatus.RECONNECTING
                            latestOutput = latestOutput.copy(
                                connected = false,
                                receiving = false,
                                playing = false,
                                errorMessage = "Wi-Fi interrupted: ${e.message ?: "Network error"}"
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
                    delay(1200L)
                    if (!active.get()) break
                    val status = fetchOutputStatus(cleanedHost, effectiveHttpPort)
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
                            errorMessage = "No status response from $cleanedHost:$effectiveHttpPort"
                        )
                        if (latestWifiStatus == WifiConnectionStatus.CONNECTED) {
                            latestWifiStatus = WifiConnectionStatus.RECONNECTING
                        }
                        emit("Waiting for LoveBot heartbeat ($cleanedHost)...")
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
        val (cleaned, effectivePort) = parseHostAndPort(host, httpPort)
        if (cleaned.isBlank()) return false
        return try {
            val req = Request.Builder()
                .url("http://$cleaned:$effectivePort/audio/stream/stop")
                .post(ByteArray(0).toRequestBody(null))
                .build()
            httpClient.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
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

        if (sendStopHttp && currentHost.isNotBlank()) {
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
