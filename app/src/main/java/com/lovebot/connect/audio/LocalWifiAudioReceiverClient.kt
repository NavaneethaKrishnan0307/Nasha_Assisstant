package com.lovebot.connect.audio

import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class LocalWifiReceiverState(
    val localIpAddresses: List<String> = emptyList(),
    val primaryEndpoint: String = "",
    val httpPort: Int = LocalWifiAudioReceiverClient.DEFAULT_HTTP_PORT,
    val udpPort: Int = LocalWifiAudioReceiverClient.DEFAULT_UDP_PORT,
    val isListening: Boolean = false,
    val receivingAudio: Boolean = false,
    val playingAudio: Boolean = false,
    val sampleRateHz: Int = AudioStreamProtocol.DEFAULT_STREAM_SAMPLE_RATE,
    val bufferFillPct: Int = 0,
    val packetsRx: Long = 0L,
    val packetsSilent: Long = 0L,
    val inputSilent: Boolean = false,
    val packetsDropped: Long = 0L,
    val underruns: Long = 0L,
    val status: ReceiverStatus = ReceiverStatus.IDLE,
    val statusMessage: String = "Connect both phones to the same Wi-Fi (or Mobile 1 to Mobile 2's hotspot), then tap Start Listening.",
    val errorMessage: String? = null
)

/**
 * Local Wi-Fi Direct (HTTP control + UDP LBAU PCM) Phone Receiver for Mobile 2 testing.
 * Mirrors the ESP32-S3 receiver protocol on non-privileged port 8889 (HTTP) + 8888 (UDP)
 * so Mobile 1 can stream directly to Mobile 2 on the same Wi-Fi or Hotspot without Cloudflare.
 */
class LocalWifiAudioReceiverClient(
    private val sinkFactory: () -> ReceiverPcmSink = { AndroidAudioTrackSink(bufferMs = 480) },
    private val isPausedForCallProvider: () -> Boolean = { ReceiverCallFocusManager.currentIsPaused() }
) {
    private val active = AtomicBoolean(false)
    private val receiving = AtomicBoolean(false)
    private val playing = AtomicBoolean(false)
    private val packetsRx = AtomicLong(0L)
    private val packetsSilent = AtomicLong(0L)
    private val packetsDropped = AtomicLong(0L)
    private val underruns = AtomicLong(0L)
    private val actualHttpPort = AtomicInteger(0)
    private val actualUdpPort = AtomicInteger(0)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    @Volatile
    private var httpJob: Job? = null

    @Volatile
    private var udpJob: Job? = null

    @Volatile
    private var playbackJob: Job? = null

    @Volatile
    private var telemetryJob: Job? = null

    @Volatile
    private var lastSeq: Long = -1L

    @Volatile
    private var lastPacketMs: Long = 0L

    @Volatile
    private var currentSampleRateHz: Int = AudioStreamProtocol.DEFAULT_STREAM_SAMPLE_RATE

    @Volatile
    private var currentChannels: Int = AudioStreamProtocol.DEFAULT_STREAM_CHANNELS

    @Volatile
    private var lastChunkSilent: Boolean = false

    @Volatile
    private var activeSink: ReceiverPcmSink? = null

    @Volatile
    private var cfgPrebufferChunks: Int = 8

    @Volatile
    private var cfgPollTimeoutMs: Long = 200L

    @Volatile
    private var cfgSilentFlushChunks: Int = SILENT_CHUNKS_TO_REPORT

    @Volatile
    private var cfgIdleTimeoutMs: Long = 4000L

    @Volatile
    private var cfgCacheLocalIp: Boolean = true

    fun applyLiveTuning(
        phone: PhoneReceiverProfile,
        lan: LanStreamProfile
    ) {
        cfgPrebufferChunks = phone.prebufferChunks.coerceIn(2, 120)
        cfgPollTimeoutMs = phone.pollTimeoutMs.toLong().coerceIn(80L, 500L)
        cfgSilentFlushChunks = ((phone.silentFlushMs + 10) / 20).coerceIn(10, 120)
        cfgIdleTimeoutMs = lan.streamIdleTimeoutMs.toLong().coerceIn(2000L, 8000L)
        cfgCacheLocalIp = phone.cacheLocalIp
        (activeSink as? AndroidAudioTrackSink)?.updateBufferMs(phone.bufferMs)
        try {
            udpSocket?.receiveBufferSize = lan.phoneSocketRcvBufKb.coerceIn(64, 512) * 1024
        } catch (_: Exception) {}
    }

    fun startListening(
        scope: CoroutineScope,
        httpPort: Int = DEFAULT_HTTP_PORT,
        udpPort: Int = DEFAULT_UDP_PORT,
        prebufferChunks: Int = AudioTuningStore.activeLanPhoneProfile().prebufferChunks,
        onStateUpdate: (LocalWifiReceiverState) -> Unit
    ) {
        stopListening()

        val phoneCfg = AudioTuningStore.activeLanPhoneProfile()
        val lanCfg = AudioTuningStore.current().lan
        cfgPrebufferChunks = prebufferChunks.coerceIn(2, 120)
        cfgPollTimeoutMs = phoneCfg.pollTimeoutMs.toLong().coerceIn(80L, 500L)
        cfgSilentFlushChunks = ((phoneCfg.silentFlushMs + 10) / 20).coerceIn(10, 120)
        cfgIdleTimeoutMs = lanCfg.streamIdleTimeoutMs.toLong().coerceIn(2000L, 8000L)
        cfgCacheLocalIp = phoneCfg.cacheLocalIp

        // Generous internal headroom (>=240 chunks = 4.8 s @ 24 kHz) ensures Anti-Stall mode
        // (up to 120 pcs prebuffer) + 2 s hotspot bursts NEVER overflow or drop live music!
        val queueCap = maxOf(phoneCfg.capacityChunks.coerceIn(12, 200), cfgPrebufferChunks + 120, 240)
        val jitterQueue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = queueCap)
        val trimTargetChunks = maxOf(phoneCfg.capacityChunks.coerceIn(24, 200), cfgPrebufferChunks + 40)
        val sink = sinkFactory()
        (sink as? AndroidAudioTrackSink)?.updateBufferMs(phoneCfg.bufferMs)
        activeSink = sink
        val prebuffering = AtomicBoolean(true)
        val initialPrebufferPending = AtomicBoolean(true)

        active.set(true)
        receiving.set(false)
        playing.set(false)
        packetsRx.set(0L)
        packetsSilent.set(0L)
        packetsDropped.set(0L)
        underruns.set(0L)
        lastSeq = -1L
        lastPacketMs = 0L
        lastChunkSilent = false
        currentSampleRateHz = AudioStreamProtocol.DEFAULT_STREAM_SAMPLE_RATE
        currentChannels = AudioStreamProtocol.DEFAULT_STREAM_CHANNELS

        val ips = detectLocalIpv4Addresses()
        var latestStatus = ReceiverStatus.WAITING_FOR_STREAM
        var latestMessage = if (ips.isNotEmpty()) {
            "Listening on ${ips.first()}:$httpPort (UDP $udpPort). Waiting for Mobile 1..."
        } else {
            "Listening on port $httpPort (UDP $udpPort). Connect to Wi-Fi or enable Hotspot."
        }
        var latestError: String? = null

        val boundHttp = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(httpPort))
            }.also { serverSocket = it }
        } catch (e: Exception) {
            active.set(false)
            sink.release()
            onStateUpdate(
                LocalWifiReceiverState(
                    localIpAddresses = ips,
                    primaryEndpoint = ips.firstOrNull()?.let { "$it:$httpPort" }.orEmpty(),
                    httpPort = httpPort,
                    udpPort = udpPort,
                    isListening = false,
                    status = ReceiverStatus.ERROR,
                    statusMessage = "Failed to bind local HTTP port $httpPort: ${e.message}",
                    errorMessage = e.message ?: "Port $httpPort bind failed"
                )
            )
            return
        }

        val boundUdp = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = lanCfg.phoneSocketRcvBufKb.coerceIn(64, 512) * 1024 // Runtime-tuned kernel cushion
                bind(InetSocketAddress(udpPort))
                soTimeout = 1000
            }.also { udpSocket = it }
        } catch (e: Exception) {
            try { boundHttp.close() } catch (_: Exception) {}
            serverSocket = null
            active.set(false)
            sink.release()
            onStateUpdate(
                LocalWifiReceiverState(
                    localIpAddresses = ips,
                    primaryEndpoint = ips.firstOrNull()?.let { "$it:$httpPort" }.orEmpty(),
                    httpPort = boundHttp.localPort,
                    udpPort = udpPort,
                    isListening = false,
                    status = ReceiverStatus.ERROR,
                    statusMessage = "Failed to bind local UDP port $udpPort: ${e.message}",
                    errorMessage = e.message ?: "Port $udpPort bind failed"
                )
            )
            return
        }

        actualHttpPort.set(boundHttp.localPort)
        actualUdpPort.set(boundUdp.localPort)

        fun emitState() {
            val hPort = actualHttpPort.get()
            val uPort = actualUdpPort.get()
            val currentIps = if (cfgCacheLocalIp) ips else detectLocalIpv4Addresses().ifEmpty { ips }
            onStateUpdate(
                LocalWifiReceiverState(
                    localIpAddresses = currentIps,
                    primaryEndpoint = currentIps.firstOrNull()?.let { "$it:$hPort" }.orEmpty(),
                    httpPort = hPort,
                    udpPort = uPort,
                    isListening = active.get(),
                    receivingAudio = receiving.get(),
                    playingAudio = playing.get(),
                    sampleRateHz = currentSampleRateHz,
                    bufferFillPct = jitterQueue.fillPercent(),
                    packetsRx = packetsRx.get(),
                    packetsSilent = packetsSilent.get(),
                    inputSilent = receiving.get() && lastChunkSilent,
                    packetsDropped = packetsDropped.get() + jitterQueue.droppedCount(),
                    underruns = underruns.get(),
                    status = latestStatus,
                    statusMessage = latestMessage,
                    errorMessage = latestError
                )
            )
        }

        emitState()

        // HTTP control plane (/audio/stream/start, /audio/stream/stop, /audio/stream/status)
        httpJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && active.get() && !boundHttp.isClosed) {
                    val client = try {
                        boundHttp.accept()
                    } catch (_: Exception) {
                        break
                    }
                    launch(Dispatchers.IO) {
                        handleHttpRequest(
                            socket = client,
                            udpPort = actualUdpPort.get(),
                            jitterQueue = jitterQueue,
                            sink = sink,
                            prebuffering = prebuffering,
                            onStatusUpdate = { status, msg ->
                                latestStatus = status
                                latestMessage = msg
                                latestError = null
                                emitState()
                            }
                        )
                    }
                }
            } catch (_: CancellationException) {
            }
        }

        // UDP LBAU PCM receiver loop
        udpJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            try {
                while (isActive && active.get() && !boundUdp.isClosed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        boundUdp.receive(pkt)
                    } catch (_: java.net.SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }

                    val parsed = AudioStreamProtocol.parseAndValidateAudioPacket(pkt.data, pkt.length)
                    if (parsed == null) {
                        packetsDropped.incrementAndGet()
                        continue
                    }

                    if (parsed.isSyncMarker) {
                        jitterQueue.clear()
                        prebuffering.set(true)
                        lastSeq = -1L
                    }
                    if (lastSeq >= 0L && parsed.sequenceNumber < lastSeq && (lastSeq - parsed.sequenceNumber) < 1000L) {
                        packetsDropped.incrementAndGet()
                        continue
                    }
                    if (lastSeq >= 0L && parsed.sequenceNumber > lastSeq + 1L) {
                        packetsDropped.addAndGet(parsed.sequenceNumber - lastSeq - 1L)
                    }

                    lastSeq = parsed.sequenceNumber
                    currentSampleRateHz = parsed.sampleRateHz
                    currentChannels = parsed.channels
                    receiving.set(true)
                    lastPacketMs = System.currentTimeMillis()
                    packetsRx.incrementAndGet()
                    if (!parsed.isNonSilent) packetsSilent.incrementAndGet()

                    if (parsed.payload.isNotEmpty()) {
                        // Gentle clock-drift protection: only trim silent packets when well above
                        // the user's anti-stall cushion so we never shrink the stall buffer.
                        if (!parsed.isNonSilent && jitterQueue.size() >= trimTargetChunks) {
                            continue
                        }
                        jitterQueue.offer(
                            AudioStreamProtocol.PcmChunk(
                                pcmBytes = parsed.payload,
                                sampleRateHz = parsed.sampleRateHz,
                                channels = parsed.channels,
                                timestampMs = parsed.timestampMs,
                                isSilent = !parsed.isNonSilent,
                                isSyncMarker = parsed.isSyncMarker
                            )
                        )
                    }
                }
            } catch (_: CancellationException) {
            }
        }

        // Speaker AudioTrack playback loop
        playbackJob = scope.launch(Dispatchers.IO) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            } catch (_: Throwable) {}

            var consecutiveSilentChunks = 0
            var wasPausedForCall = false
            try {
                while (isActive && active.get()) {
                    ReceiverCallFocusManager.pollModeIfNeeded()
                    val pausedForCall = isPausedForCallProvider()
                    if (pausedForCall) {
                        if (!wasPausedForCall) {
                            wasPausedForCall = true
                            playing.set(false)
                            consecutiveSilentChunks = 0
                            prebuffering.set(true)
                            jitterQueue.clear()
                            sink.flushSilence()
                            latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                            latestMessage = "Paused for call — will resume live song automatically when call ends."
                            emitState()
                        } else {
                            // Discard stale packets while on a call so resume jumps straight to live audio.
                            jitterQueue.clear()
                        }
                        delay(60L)
                        continue
                    } else if (wasPausedForCall) {
                        wasPausedForCall = false
                        jitterQueue.clear()
                        sink.flushSilence()
                        prebuffering.set(true)
                        latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                        latestMessage = "Call ended — resuming live song..."
                        emitState()
                    }

                    if (receiving.get() && lastPacketMs > 0L && (System.currentTimeMillis() - lastPacketMs > cfgIdleTimeoutMs)) {
                        receiving.set(false)
                        playing.set(false)
                        lastChunkSilent = false
                        consecutiveSilentChunks = 0
                        prebuffering.set(true)
                        initialPrebufferPending.set(true)
                        jitterQueue.clear()
                        sink.flushSilence()
                        latestStatus = ReceiverStatus.WAITING_FOR_STREAM
                        latestMessage = "Stream paused/timed out. Waiting for Mobile 1 UDP packets..."
                        emitState()
                        delay(40L)
                        continue
                    }

                    if (!receiving.get()) {
                        playing.set(false)
                        delay(10L)
                        continue
                    }

                    if (prebuffering.get()) {
                        // Use full Start Wait (e.g. 110 pcs = 2.2s Anti-Stall) ONLY on initial start;
                        // after any mid-song stall, warm-resume fast (<=8 pcs = 160 ms) so there is never
                        // a multi-second silence gap!
                        val target = if (initialPrebufferPending.get()) {
                            cfgPrebufferChunks.coerceAtLeast(1)
                        } else {
                            minOf(cfgPrebufferChunks, 8).coerceAtLeast(1)
                        }
                        if (jitterQueue.size() >= target) {
                            prebuffering.set(false)
                            initialPrebufferPending.set(false)
                        } else {
                            playing.set(false)
                            delay(5L)
                            continue
                        }
                    }

                    val chunk = jitterQueue.poll(timeoutMs = cfgPollTimeoutMs)
                    if (chunk != null) {
                        if (chunk.pcmBytes.isNotEmpty()) {
                            lastChunkSilent = chunk.isSilent
                            sink.configure(chunk.sampleRateHz, chunk.channels)
                            // Batch up to 3 consecutive non-silent chunks into one AudioTrack.write()
                            // to reduce JNI/lock overhead on MediaTek Android 8.1 and drain bursts smoothly.
                            var writeBytes = chunk.pcmBytes
                            var sawTrailingSilent = false
                            if (!chunk.isSilent) {
                                val extras = mutableListOf<ByteArray>()
                                var totalLen = chunk.pcmBytes.size
                                while (extras.size < 2) {
                                    val next = jitterQueue.poll(timeoutMs = 0L) ?: break
                                    if (next.isSilent) {
                                        sawTrailingSilent = true
                                        break
                                    }
                                    if (next.sampleRateHz != chunk.sampleRateHz ||
                                        next.channels != chunk.channels ||
                                        next.pcmBytes.isEmpty()
                                    ) {
                                        if (extras.isNotEmpty()) {
                                            val merged = ByteArray(totalLen)
                                            System.arraycopy(chunk.pcmBytes, 0, merged, 0, chunk.pcmBytes.size)
                                            var off = chunk.pcmBytes.size
                                            for (e in extras) {
                                                System.arraycopy(e, 0, merged, off, e.size)
                                                off += e.size
                                            }
                                            sink.writePcm(merged)
                                        } else {
                                            sink.writePcm(writeBytes)
                                        }
                                        extras.clear()
                                        writeBytes = ByteArray(0)
                                        if (next.pcmBytes.isNotEmpty()) {
                                            sink.configure(next.sampleRateHz, next.channels)
                                            sink.writePcm(next.pcmBytes)
                                        }
                                        break
                                    }
                                    extras.add(next.pcmBytes)
                                    totalLen += next.pcmBytes.size
                                }
                                if (extras.isNotEmpty() && writeBytes.isNotEmpty()) {
                                    val merged = ByteArray(totalLen)
                                    System.arraycopy(chunk.pcmBytes, 0, merged, 0, chunk.pcmBytes.size)
                                    var off = chunk.pcmBytes.size
                                    for (e in extras) {
                                        System.arraycopy(e, 0, merged, off, e.size)
                                        off += e.size
                                    }
                                    writeBytes = merged
                                }
                            }
                            if (writeBytes.isNotEmpty()) {
                                sink.writePcm(writeBytes)
                            }
                            if (sawTrailingSilent) {
                                consecutiveSilentChunks++
                            }
                            if (chunk.isSilent) {
                                // Keep feeding the speaker (timing), but do not claim
                                // audible playback: the source app is likely blocking
                                // AudioPlaybackCapture and Mobile 1 is sending silence.
                                playing.set(false)
                                consecutiveSilentChunks++
                                val flushLimit = cfgSilentFlushChunks
                                if (consecutiveSilentChunks >= flushLimit && latestStatus != ReceiverStatus.CONNECTED_BUFFERING) {
                                    // Keep AudioTrack & jitter queue intact (no pause/flush/rebuffer gap!)
                                    // so quiet parts or brief pauses resume instantaneously with zero break.
                                    latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                                    latestMessage = "Receiving silent PCM from Mobile 1 — the source app (e.g. Spotify) may block audio capture. Try a local/downloaded song in a capturable player."
                                    emitState()
                                }
                            } else {
                                if (!sawTrailingSilent) consecutiveSilentChunks = 0
                                playing.set(true)
                                if (latestStatus != ReceiverStatus.PLAYING) {
                                    latestStatus = ReceiverStatus.PLAYING
                                    latestMessage = "Playing Local Wi-Fi audio from Mobile 1 (${chunk.sampleRateHz / 1000} kHz PCM)"
                                    emitState()
                                }
                            }
                        }
                    } else if (receiving.get()) {
                        if (playing.get()) {
                            underruns.incrementAndGet()
                            android.util.Log.w(
                                "LocalWifiAudioRx",
                                "Underrun #${underruns.get()} (rx=${packetsRx.get()} drop=${packetsDropped.get() + jitterQueue.droppedCount()} poll=${cfgPollTimeoutMs}ms prebuf=$cfgPrebufferChunks)"
                            )
                        }
                        playing.set(false)
                        prebuffering.set(true)
                        latestStatus = ReceiverStatus.CONNECTED_BUFFERING
                        emitState()
                    }
                }
            } catch (_: CancellationException) {
            } finally {
                playing.set(false)
                sink.release()
            }
        }

        // Periodic UI state refresh while receiving
        telemetryJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && active.get()) {
                    delay(1000L)
                    if (active.get()) {
                        emitState()
                    }
                }
            } catch (_: CancellationException) {
            }
        }
    }

    private fun handleHttpRequest(
        socket: Socket,
        udpPort: Int,
        jitterQueue: AudioStreamProtocol.BufferedAudioQueue,
        sink: ReceiverPcmSink,
        prebuffering: AtomicBoolean,
        onStatusUpdate: (ReceiverStatus, String) -> Unit
    ) {
        try {
            socket.soTimeout = 3000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLineAscii(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            var contentLength = 0
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    if (key == "content-length") {
                        contentLength = value.toIntOrNull()?.coerceIn(0, 16384) ?: 0
                    }
                }
            }

            val bodyBytes = ByteArray(contentLength)
            var totalRead = 0
            while (totalRead < contentLength) {
                val read = input.read(bodyBytes, totalRead, contentLength - totalRead)
                if (read <= 0) break
                totalRead += read
            }
            val bodyStr = String(bodyBytes, 0, totalRead, StandardCharsets.UTF_8)

            val (statusCode, statusText, jsonResp) = when {
                method == "POST" && path == "/audio/stream/start" -> {
                    val reqJson = try {
                        if (bodyStr.startsWith("{")) JSONObject(bodyStr) else JSONObject()
                    } catch (_: Exception) {
                        JSONObject()
                    }
                    val sr = reqJson.optInt("sampleRate", AudioStreamProtocol.DEFAULT_STREAM_SAMPLE_RATE)
                        .coerceIn(8000, 48000)
                    val ch = if (reqJson.optInt("channels", 1) == 2) 2 else 1
                    currentSampleRateHz = sr
                    currentChannels = ch
                    receiving.set(false)
                    playing.set(false)
                    prebuffering.set(true)
                    jitterQueue.clear()
                    packetsRx.set(0L)
                    packetsSilent.set(0L)
                    packetsDropped.set(0L)
                    underruns.set(0L)
                    lastSeq = -1L
                    lastChunkSilent = false
                    lastPacketMs = System.currentTimeMillis()
                    sink.configure(sr, ch)
                    onStatusUpdate(
                        ReceiverStatus.CONNECTED_BUFFERING,
                        "Mobile 1 connected over Local Wi-Fi! Buffering ${sr / 1000} kHz PCM..."
                    )
                    Triple(
                        200,
                        "OK",
                        """{"ok":true,"udpPort":$udpPort,"sampleRate":$sr}"""
                    )
                }

                method == "POST" && path == "/audio/stream/stop" -> {
                    receiving.set(false)
                    playing.set(false)
                    prebuffering.set(true)
                    jitterQueue.clear()
                    sink.flushSilence()
                    onStatusUpdate(
                        ReceiverStatus.WAITING_FOR_STREAM,
                        "Mobile 1 stopped Local Wi-Fi stream. Listening for next stream..."
                    )
                    Triple(200, "OK", """{"stopped":true}""")
                }

                method == "GET" && path == "/audio/stream/status" -> {
                    val json = JSONObject().apply {
                        put("connected", true)
                        put("receiving", receiving.get())
                        put("playing", playing.get())
                        put("bufferFillPct", jitterQueue.fillPercent())
                        put("underruns", underruns.get())
                        put("packetsRx", packetsRx.get())
                        put("packetsDropped", packetsDropped.get() + jitterQueue.droppedCount())
                        put("sampleRate", currentSampleRateHz)
                    }.toString()
                    Triple(200, "OK", json)
                }

                else -> Triple(404, "Not Found", """{"error":"NOT_FOUND"}""")
            }

            val payloadBytes = jsonResp.toByteArray(StandardCharsets.UTF_8)
            val header = buildString {
                append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
                append("Content-Type: application/json\r\n")
                append("Content-Length: ").append(payloadBytes.size).append("\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.US_ASCII)

            socket.getOutputStream().apply {
                write(header)
                write(payloadBytes)
                flush()
            }
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun readLineAscii(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sawAny) sb.toString() else null
            }
            sawAny = true
            if (b == '\n'.code) {
                val len = sb.length
                if (len > 0 && sb[len - 1] == '\r') {
                    sb.setLength(len - 1)
                }
                return sb.toString()
            }
            if (sb.length < 4096) {
                sb.append(b.toChar())
            }
        }
    }

    fun stopListening() {
        active.set(false)
        receiving.set(false)
        playing.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null
        httpJob?.cancel()
        httpJob = null
        udpJob?.cancel()
        udpJob = null
        playbackJob?.cancel()
        playbackJob = null
        telemetryJob?.cancel()
        telemetryJob = null
    }

    companion object {
        const val DEFAULT_HTTP_PORT = 8889
        const val DEFAULT_UDP_PORT = AudioStreamProtocol.DEFAULT_UDP_PORT

        // ~700 ms of consecutive silent 20 ms chunks while receiving means the
        // source app paused/stopped (without falsely cutting quiet vocal pauses/bridges).
        const val SILENT_CHUNKS_TO_REPORT = 35

        fun detectLocalIpv4Addresses(): List<String> {
            val results = mutableListOf<String>()
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses ?: continue
                    for (addr in addrs) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                                results.add(0, ip)
                            } else {
                                results.add(ip)
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
            return results.distinct()
        }
    }
}

/**
 * UI-facing coordinator for Local Wi-Fi Direct Phone Receiver Test Mode (Mobile 2).
 */
object LocalWifiPhoneReceiverManager {

    private val _state = MutableStateFlow(LocalWifiReceiverState())
    val state: StateFlow<LocalWifiReceiverState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeClient: LocalWifiAudioReceiverClient? = null

    fun refreshLocalIp() {
        val ips = LocalWifiAudioReceiverClient.detectLocalIpv4Addresses()
        val port = _state.value.httpPort
        _state.update {
            it.copy(
                localIpAddresses = ips,
                primaryEndpoint = ips.firstOrNull()?.let { ip -> "$ip:$port" }.orEmpty()
            )
        }
    }

    fun startListening(context: android.content.Context? = null) {
        if (context != null) {
            AudioTuningStore.ensureLoaded(context)
        }
        activeClient?.stopListening()
        val client = LocalWifiAudioReceiverClient().also { activeClient = it }
        client.startListening(scope = scope) { nextState ->
            _state.value = nextState
        }
    }

    fun applyLiveTuning(context: android.content.Context) {
        AudioTuningStore.ensureLoaded(context)
        activeClient?.applyLiveTuning(
            phone = AudioTuningStore.activeLanPhoneProfile(),
            lan = AudioTuningStore.current().lan
        )
    }

    fun stopListening() {
        activeClient?.stopListening()
        activeClient = null
        val ips = LocalWifiAudioReceiverClient.detectLocalIpv4Addresses()
        val port = _state.value.httpPort
        _state.update {
            it.copy(
                localIpAddresses = ips,
                primaryEndpoint = ips.firstOrNull()?.let { ip -> "$ip:$port" }.orEmpty(),
                isListening = false,
                receivingAudio = false,
                playingAudio = false,
                inputSilent = false,
                bufferFillPct = 0,
                status = ReceiverStatus.STOPPED,
                statusMessage = "Local Wi-Fi receiver stopped and phone speaker silenced."
            )
        }
    }
}
