package com.lovebot.connect

import com.lovebot.connect.audio.AudioStreamProtocol
import com.lovebot.connect.audio.AudioStreamingState
import com.lovebot.connect.audio.AudioTransportMode
import com.lovebot.connect.audio.CloudflareAudioReceiverClient
import com.lovebot.connect.audio.CloudflareAudioRelayClient
import com.lovebot.connect.audio.Esp32AudioReceiverFirmware
import com.lovebot.connect.audio.PhoneReceiverState
import com.lovebot.connect.audio.ReceiverPcmSink
import com.lovebot.connect.audio.ReceiverStatus
import com.lovebot.connect.audio.RelayApiResult
import com.lovebot.connect.audio.RelayTelemetry
import com.lovebot.connect.audio.StreamerTelemetry
import com.lovebot.connect.audio.WifiAudioStreamer
import com.lovebot.connect.audio.WifiConnectionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import com.lovebot.connect.audio.LocalWifiAudioReceiverClient
import com.lovebot.connect.audio.LocalWifiReceiverState
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class UniversalAudioStreamTest {

    @Test
    fun audioPacket_buildAndParse_validatesCrcSequenceAndMetadata() {
        val pcm = ByteArray(960) { idx -> (idx and 0xFF).toByte() }
        val packet = AudioStreamProtocol.buildAudioPacket(
            sequenceNumber = 42L,
            timestampMs = 1234L,
            sampleRateHz = 24000,
            channels = 1,
            pcmPayload = pcm,
            isSilent = false,
            isSyncMarker = true
        )

        assertEquals(AudioStreamProtocol.HEADER_SIZE + pcm.size, packet.size)
        val parsed = AudioStreamProtocol.parseAndValidateAudioPacket(packet)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.version)
        assertEquals(1, parsed.channels)
        assertEquals(24000, parsed.sampleRateHz)
        assertEquals(42L, parsed.sequenceNumber)
        assertEquals(1234L, parsed.timestampMs)
        assertTrue(parsed.isNonSilent)
        assertTrue(parsed.isSyncMarker)
        assertArrayEquals(pcm, parsed.payload)

        // Corrupt a payload byte -> CRC validation must reject packet
        val corrupted = packet.copyOf()
        corrupted[AudioStreamProtocol.HEADER_SIZE + 5] = (corrupted[AudioStreamProtocol.HEADER_SIZE + 5].toInt() xor 0xFF).toByte()
        assertNull(AudioStreamProtocol.parseAndValidateAudioPacket(corrupted))

        // Corrupt magic -> must reject packet
        val badMagic = packet.copyOf()
        badMagic[0] = 'X'.code.toByte()
        assertNull(AudioStreamProtocol.parseAndValidateAudioPacket(badMagic))
    }

    @Test
    fun resamplePcm16ToMono_convertsStereo48kHzToMono24kHz() {
        // 20ms at 48kHz stereo = 960 frames = 1920 shorts = 3840 bytes
        val frames48k = 960
        val inBuf = ByteBuffer.allocate(frames48k * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames48k) {
            val sample = (12000.0 * sin(2.0 * PI * 440.0 * i / 48000.0)).roundToInt().toShort()
            inBuf.putShort(sample) // L
            inBuf.putShort(sample) // R
        }

        val out24k = AudioStreamProtocol.resamplePcm16ToMono(
            inputBytes = inBuf.array(),
            inputSampleRateHz = 48000,
            inputChannels = 2,
            targetSampleRateHz = 24000
        )

        // 20ms at 24kHz mono = 480 samples = 960 bytes
        assertEquals(960, out24k.size)
        val stats = AudioStreamProtocol.analyzePcm16(out24k)
        assertFalse("Resampled 440Hz tone must not be silent", stats.isSilent)
        assertTrue("Normalized RMS level should be clearly audible", stats.normalizedLevel > 0.5f)
    }

    @Test
    fun analyzePcm16_detectsSilenceForOptOutOrDrmApps() {
        val silent = ByteArray(960) // all zeros
        val stats = AudioStreamProtocol.analyzePcm16(silent)
        assertTrue("All-zero PCM must be flagged silent", stats.isSilent)
        assertEquals(0f, stats.normalizedLevel, 0.001f)
    }

    @Test
    fun applyFadeInPcm16_rampsFromZeroToFullAmplitude() {
        val sampleCount = 960 // 20 ms @ 48 kHz mono
        val inBuf = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(sampleCount) { inBuf.putShort(10000) }
        val faded = AudioStreamProtocol.applyFadeInPcm16(inBuf.array(), sampleRateHz = 48000, channels = 1, fadeMs = 8)
        val outBuf = ByteBuffer.wrap(faded).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, outBuf.getShort(0).toInt())
        assertTrue("Mid-ramp sample should be attenuated", outBuf.getShort(192 * 2) in 4500..5500)
        assertEquals(10000, outBuf.getShort(500 * 2).toInt())
    }

    @Test
    fun bufferedAudioQueue_dropsOldestOnOverflowAndClearsOnStop() {
        val queue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = 3)
        for (i in 0 until 5) {
            queue.offer(
                AudioStreamProtocol.PcmChunk(
                    pcmBytes = byteArrayOf(i.toByte(), 0),
                    sampleRateHz = 24000,
                    channels = 1,
                    timestampMs = i.toLong() * 20L,
                    isSilent = false
                )
            )
        }

        assertEquals(3, queue.size())
        assertEquals(2L, queue.droppedCount())
        assertEquals(100, queue.fillPercent())

        // Oldest remaining chunk should be index 2 (0 and 1 dropped)
        assertEquals(2.toByte(), queue.poll(10L)!!.pcmBytes[0])
        assertEquals(2, queue.size())

        queue.clear()
        assertEquals(0, queue.size())
        assertEquals(0, queue.fillPercent())
    }

    @Test
    fun wifiAudioStreamer_streamsUdpChunksMonitorsStatusAndStopsCleanly() {
        val udpReceiver = DatagramSocket(0)
        udpReceiver.soTimeout = 3000
        val udpPort = udpReceiver.localPort
        val receivedPackets = CopyOnWriteArrayList<AudioStreamProtocol.ParsedAudioPacket>()
        val packetsLatch = CountDownLatch(3)

        val udpThread = thread(isDaemon = true) {
            val buf = ByteArray(2048)
            while (!udpReceiver.isClosed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    udpReceiver.receive(pkt)
                    val parsed = AudioStreamProtocol.parseAndValidateAudioPacket(pkt.data, pkt.length)
                    if (parsed != null) {
                        receivedPackets.add(parsed)
                        packetsLatch.countDown()
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }

        val startHits = AtomicInteger(0)
        val stopLatch = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/audio/stream/start" -> {
                        startHits.incrementAndGet()
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"ok":true,"udpPort":$udpPort,"sampleRate":24000}""")
                    }
                    "/audio/stream/status" -> {
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"connected":true,"receiving":true,"playing":true,"bufferFillPct":55,"underruns":0,"packetsRx":3,"packetsDropped":0,"sampleRate":24000}""")
                    }
                    "/audio/stream/stop" -> {
                        stopLatch.countDown()
                        MockResponse().setResponseCode(200).setBody("""{"stopped":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val streamer = WifiAudioStreamer()
        val queue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = 12)
        val telemetryList = CopyOnWriteArrayList<StreamerTelemetry>()

        try {
            streamer.start(
                scope = scope,
                host = server.hostName,
                httpPort = server.port,
                udpPort = udpPort,
                sampleRateHz = 24000,
                channels = 1,
                bitsPerSample = 16,
                queue = queue,
                onTelemetry = { telemetryList.add(it) }
            )

            // Push 3 PCM chunks into stream queue
            val pcm = ByteArray(960) { (it % 100).toByte() }
            repeat(3) { idx ->
                queue.offer(
                    AudioStreamProtocol.PcmChunk(
                        pcmBytes = pcm,
                        sampleRateHz = 24000,
                        channels = 1,
                        timestampMs = System.currentTimeMillis() + idx * 20L,
                        isSilent = false
                    )
                )
            }

            assertTrue("ESP32 UDP receiver must get all 3 validated LBAU packets", packetsLatch.await(3, TimeUnit.SECONDS))
            assertEquals(1, startHits.get())
            assertEquals(listOf(0L, 1L, 2L), receivedPackets.map { it.sequenceNumber }.take(3))
            assertTrue("First packet should carry sync marker", receivedPackets.first().isSyncMarker)

            // Stop streaming and verify ESP32 stop endpoint + buffer clear
            streamer.stop(queue)
            assertTrue("Stop streaming must call /audio/stream/stop", stopLatch.await(3, TimeUnit.SECONDS))
            assertEquals(0, queue.size())

            // Restart streaming on the same streamer instance and confirm second session succeeds
            val restartLatch = CountDownLatch(1)
            val restartReceived = CountDownLatch(1)
            val prevDispatcher = server.dispatcher
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/audio/stream/start") restartLatch.countDown()
                    return prevDispatcher.dispatch(request)
                }
            }
            val restartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                streamer.start(
                    scope = restartScope,
                    host = server.hostName,
                    httpPort = server.port,
                    udpPort = udpPort,
                    sampleRateHz = 24000,
                    channels = 1,
                    bitsPerSample = 16,
                    queue = queue,
                    onTelemetry = { telemetryList.add(it) }
                )
                assertTrue("Restarting stream must re-negotiate /audio/stream/start", restartLatch.await(3, TimeUnit.SECONDS))
                queue.offer(
                    AudioStreamProtocol.PcmChunk(
                        pcmBytes = pcm,
                        sampleRateHz = 24000,
                        channels = 1,
                        timestampMs = System.currentTimeMillis(),
                        isSilent = false
                    )
                )
                // Drain/check that sequence reset to 0 on restart
                val deadline = System.currentTimeMillis() + 2000L
                while (receivedPackets.size < 4 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                }
                if (receivedPackets.size >= 4) restartReceived.countDown()
                assertTrue("Restarted session must transmit new packets", restartReceived.await(1, TimeUnit.SECONDS))
                assertEquals(0L, receivedPackets.last().sequenceNumber)
            } finally {
                streamer.stop(queue)
                restartScope.cancel()
            }

            assertTrue(
                "Telemetry must reflect CONNECTED Wi-Fi state",
                telemetryList.any { it.wifiStatus == WifiConnectionStatus.CONNECTED }
            )
        } finally {
            scope.cancel()
            try { udpReceiver.close() } catch (_: Exception) {}
            udpThread.interrupt()
            try { server.shutdown() } catch (_: Exception) {}
        }
    }

    @Test
    fun wifiAudioStreamer_fansOutUdpToMultipleTargets() {
        fun startUdpReceiver(): Triple<DatagramSocket, CountDownLatch, CopyOnWriteArrayList<Long>> {
            val socket = DatagramSocket(0)
            socket.soTimeout = 3000
            val latch = CountDownLatch(2)
            val seqs = CopyOnWriteArrayList<Long>()
            thread(isDaemon = true) {
                val buf = ByteArray(2048)
                while (!socket.isClosed) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        socket.receive(pkt)
                        val parsed = AudioStreamProtocol.parseAndValidateAudioPacket(pkt.data, pkt.length)
                        if (parsed != null) {
                            seqs.add(parsed.sequenceNumber)
                            latch.countDown()
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }
            return Triple(socket, latch, seqs)
        }

        fun mockReceiverServer(udpPort: Int, stopLatch: CountDownLatch): MockWebServer {
            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.path) {
                        "/audio/stream/start" -> MockResponse().setResponseCode(200)
                            .setBody("""{"ok":true,"udpPort":$udpPort,"sampleRate":24000}""")
                        "/audio/stream/status" -> MockResponse().setResponseCode(200)
                            .setBody("""{"connected":true,"receiving":true,"playing":true,"bufferFillPct":40,"underruns":0,"packetsRx":2,"packetsDropped":0,"sampleRate":24000}""")
                        "/audio/stream/stop" -> {
                            stopLatch.countDown()
                            MockResponse().setResponseCode(200).setBody("""{"stopped":true}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            return server
        }

        val (udp1, latch1, seqs1) = startUdpReceiver()
        val (udp2, latch2, seqs2) = startUdpReceiver()
        val stopLatch1 = CountDownLatch(1)
        val stopLatch2 = CountDownLatch(1)
        val server1 = mockReceiverServer(udp1.localPort, stopLatch1)
        val server2 = mockReceiverServer(udp2.localPort, stopLatch2)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val streamer = WifiAudioStreamer()
        val queue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = 12)

        try {
            streamer.start(
                scope = scope,
                host = "127.0.0.1:${server1.port},127.0.0.1:${server2.port}",
                sampleRateHz = 24000,
                channels = 1,
                bitsPerSample = 16,
                queue = queue,
                onTelemetry = {}
            )
            val pcm = ByteArray(960) { idx -> (idx % 100).toByte() }
            repeat(2) { idx ->
                queue.offer(
                    AudioStreamProtocol.PcmChunk(
                        pcmBytes = pcm,
                        sampleRateHz = 24000,
                        channels = 1,
                        timestampMs = System.currentTimeMillis() + idx * 20L,
                        isSilent = false
                    )
                )
            }
            assertTrue("Receiver 1 must get both packets", latch1.await(4, TimeUnit.SECONDS))
            assertTrue("Receiver 2 must get both packets", latch2.await(4, TimeUnit.SECONDS))
            assertEquals(listOf(0L, 1L), seqs1.toList())
            assertEquals(listOf(0L, 1L), seqs2.toList())

            streamer.stop(queue)
            assertTrue("Stop must reach receiver 1", stopLatch1.await(4, TimeUnit.SECONDS))
            assertTrue("Stop must reach receiver 2", stopLatch2.await(4, TimeUnit.SECONDS))
        } finally {
            scope.cancel()
            try { udp1.close() } catch (_: Exception) {}
            try { udp2.close() } catch (_: Exception) {}
            try { server1.shutdown() } catch (_: Exception) {}
            try { server2.shutdown() } catch (_: Exception) {}
        }
    }

    @Test
    fun wifiAudioStreamer_autoReconnectsWhenEsp32StartsOfflineAndComesOnline() {
        val server = MockWebServer()
        val statusHits = AtomicInteger(0)
        val recoveredLatch = CountDownLatch(1)
        val startCount = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/audio/stream/start" -> {
                        val attempt = startCount.incrementAndGet()
                        if (attempt == 1) {
                            MockResponse().setResponseCode(503) // Simulate initial Wi-Fi/ESP unavailability
                        } else {
                            recoveredLatch.countDown()
                            MockResponse().setResponseCode(200).setBody("""{"ok":true,"udpPort":8888,"sampleRate":24000}""")
                        }
                    }
                    "/audio/stream/status" -> {
                        statusHits.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody("""{"connected":true,"receiving":true,"playing":true,"bufferFillPct":40}""")
                    }
                    "/audio/stream/stop" -> MockResponse().setResponseCode(200).setBody("""{"stopped":true}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val streamer = WifiAudioStreamer()
        val queue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = 8)
        val statuses = CopyOnWriteArrayList<WifiConnectionStatus>()
        val connectedTelemetryLatch = CountDownLatch(1)

        try {
            streamer.start(
                scope = scope,
                host = server.hostName,
                httpPort = server.port,
                udpPort = 8888,
                queue = queue,
                onTelemetry = {
                    statuses.add(it.wifiStatus)
                    if (it.wifiStatus == WifiConnectionStatus.CONNECTED) {
                        connectedTelemetryLatch.countDown()
                    }
                }
            )

            assertTrue("Streamer must automatically reconnect after failure", recoveredLatch.await(4, TimeUnit.SECONDS))
            assertTrue("Telemetry must report CONNECTED after recovery", connectedTelemetryLatch.await(2, TimeUnit.SECONDS))
            assertTrue("Telemetry must report RECONNECTING before recovery", statuses.contains(WifiConnectionStatus.RECONNECTING))
        } finally {
            streamer.stop(queue)
            scope.cancel()
            try { server.shutdown() } catch (_: Exception) {}
        }
    }

    @Test
    fun esp32Firmware_implementsI2sMax98357AAndZeroBluetoothAudio() {
        val ino = Esp32AudioReceiverFirmware.ARDUINO_INO
        assertTrue(ino.contains("<driver/i2s.h>"))
        assertTrue(ino.contains("I2S_NUM_0"))
        assertTrue(ino.contains("i2s_write"))
        assertTrue(ino.contains("i2s_zero_dma_buffer"))
        assertTrue(ino.contains("/audio/stream/start"))
        assertTrue(ino.contains("/audio/stream/stop"))
        assertTrue(ino.contains("/audio/stream/status"))
        assertTrue(ino.contains("LBAU"))
        assertTrue(ino.contains("underrunCount"))
        assertFalse("Firmware must not use Bluetooth or A2DP", ino.contains("Bluetooth", ignoreCase = true))
        assertFalse("Firmware must not use A2DP", ino.contains("A2DP", ignoreCase = true))
    }

    @Test
    fun relayPacket_buildAndParse_validatesLbra48kHzMono100msAndRejectsTampering() {
        // 100ms @ 48kHz 16-bit mono = 4800 samples = 9600 bytes
        val pcm100ms = ByteArray(9600) { idx -> (idx % 127).toByte() }
        val packet = AudioStreamProtocol.buildRelayPacket(
            sequenceNumber = 19L,
            timestampMs = 1900L,
            sampleRateHz = AudioStreamProtocol.DEFAULT_RELAY_SAMPLE_RATE,
            channels = AudioStreamProtocol.DEFAULT_RELAY_CHANNELS,
            bitDepth = AudioStreamProtocol.DEFAULT_RELAY_BITS_PER_SAMPLE,
            pcmPayload = pcm100ms,
            packetType = AudioStreamProtocol.RELAY_TYPE_AUDIO_PCM,
            isSilent = false,
            isSyncMarker = false
        )

        assertEquals(AudioStreamProtocol.RELAY_HEADER_SIZE + 9600, packet.size)
        val parsed = AudioStreamProtocol.parseAndValidateRelayPacket(packet)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.version)
        assertEquals(AudioStreamProtocol.RELAY_TYPE_AUDIO_PCM, parsed.packetType)
        assertEquals(1, parsed.channels)
        assertEquals(16, parsed.bitDepth)
        assertEquals(48000, parsed.sampleRateHz)
        assertEquals(19L, parsed.sequenceNumber)
        assertEquals(1900L, parsed.timestampMs)
        assertEquals(AudioStreamProtocol.RELAY_CODEC_PCM_S16LE, parsed.codec)
        assertTrue(parsed.isNonSilent)
        assertFalse(parsed.isSync)
        assertArrayEquals(pcm100ms, parsed.payload)

        val badMagic = packet.copyOf()
        badMagic[0] = 'Z'.code.toByte()
        assertNull(AudioStreamProtocol.parseAndValidateRelayPacket(badMagic))

        // Truncated packet must fail validation
        assertNull(AudioStreamProtocol.parseAndValidateRelayPacket(packet, packet.size - 10))
    }

    @Test
    fun resamplePcm16ToMono_nonClippingStereoToMonoAnd48kHzFastPath() {
        // Stereo max amplitude must average without 16-bit overflow/wraparound
        val stereoMax = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(Short.MAX_VALUE).putShort(Short.MAX_VALUE)
            .putShort(Short.MIN_VALUE).putShort(Short.MIN_VALUE)
            .array()
        val downmixed = AudioStreamProtocol.resamplePcm16ToMono(
            inputBytes = stereoMax,
            inputSampleRateHz = 48000,
            inputChannels = 2,
            targetSampleRateHz = 48000
        )
        assertEquals(4, downmixed.size)
        val outBuf = ByteBuffer.wrap(downmixed).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(Short.MAX_VALUE, outBuf.getShort(0))
        assertEquals(Short.MIN_VALUE, outBuf.getShort(2))

        // Mono 48kHz -> Mono 48kHz fast path preserves exact samples
        val monoFast = AudioStreamProtocol.resamplePcm16ToMono(
            inputBytes = downmixed,
            inputSampleRateHz = 48000,
            inputChannels = 1,
            targetSampleRateHz = 48000
        )
        assertArrayEquals(downmixed, monoFast)
    }

    @Test
    fun cloudflareRelayClient_pairSessionWssBinaryForwardingTelemetryAndStop() {
        val server = MockWebServer()
        val serverControlMessages = CopyOnWriteArrayList<String>()
        val serverBinaryPackets = CopyOnWriteArrayList<ByteString>()
        val binaryLatch = CountDownLatch(2)
        val stopApiLatch = CountDownLatch(1)
        val wsAuthHeaders = CopyOnWriteArrayList<String>()
        val wsPaths = CopyOnWriteArrayList<String>()
        val createSessionBodies = CopyOnWriteArrayList<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/audio/pair" -> {
                        if (request.method == "POST") {
                            assertFalse("Credentials must never be in URL", request.requestUrl.toString().contains("secret", ignoreCase = true))
                            assertEquals("prof-1", request.getHeader("X-LoveBot-Profile-Id"))
                            assertEquals("secret-token-1234567890", request.getHeader("X-LoveBot-Device-Secret"))
                            MockResponse().setResponseCode(200).setBody(
                                """{"ok":true,"device":{"deviceId":"lovebot-s3-01","deviceName":"Living Room LoveBot","pairedAt":1000,"lastSeenAt":1000,"receiverOnline":true}}"""
                            )
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"ok":true,"devices":[{"deviceId":"lovebot-s3-01","deviceName":"Living Room LoveBot","receiverOnline":true}]}"""
                            )
                        }
                    }
                    "/audio/session/create" -> {
                        createSessionBodies.add(request.body?.readUtf8() ?: "")
                        MockResponse().setResponseCode(200).setBody(
                            """{"ok":true,"sessionId":"sess-abc","deviceId":"lovebot-s3-01","deviceName":"Living Room LoveBot","wsPath":"/audio/connect","wsTicket":"short-ticket-xyz","ticketExpiresAt":${System.currentTimeMillis() + 120000},"expiresAt":${System.currentTimeMillis() + 1800000},"maxDurationSec":1800,"dailyRemainingSec":14400,"receiverOnline":true,"audioFormat":{"sampleRate":48000,"channels":1,"bitsPerSample":16,"packetMs":100}}"""
                        )
                    }
                    "/audio/connect" -> {
                        wsPaths.add(request.requestUrl.toString())
                        wsAuthHeaders.add(request.getHeader("Authorization") ?: "")
                        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send("""{"type":"peer_status","receiverConnected":true}""")
                            }

                            override fun onMessage(webSocket: WebSocket, text: String) {
                                serverControlMessages.add(text)
                                val json = JSONObject(text)
                                if (json.optString("type") == "format_negotiation") {
                                    webSocket.send("""{"type":"receiver_telemetry","receiving":true,"playing":true,"bufferFillPct":62,"underruns":0,"packetsRx":2,"packetsDropped":0,"sampleRate":48000}""")
                                }
                            }

                            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                                serverBinaryPackets.add(bytes)
                                binaryLatch.countDown()
                            }
                        })
                    }
                    "/audio/session/join" -> {
                        stopApiLatch.countDown()
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"stopped":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val client = CloudflareAudioRelayClient(baseUrl = server.url("/").toString().trimEnd('/'))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val queue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = 8)
        val telemetryUpdates = CopyOnWriteArrayList<RelayTelemetry>()
        val playingLatch = CountDownLatch(1)

        try {
            val pairResult = client.pairWithCode("prof-1", "secret-token-1234567890", "AB23CD")
            assertTrue(pairResult is RelayApiResult.Success)
            assertEquals("lovebot-s3-01", (pairResult as RelayApiResult.Success).data.deviceId)

            client.startStreaming(
                scope = scope,
                profileId = "prof-1",
                deviceSecret = "secret-token-1234567890",
                deviceId = "lovebot-s3-01",
                deviceIds = listOf("lovebot-s3-01", "lovebot-s3-02"),
                sampleRateHz = 48000,
                packetMs = 100,
                queue = queue,
                onTelemetry = { t ->
                    telemetryUpdates.add(t)
                    if (t.outputStatus.playing) playingLatch.countDown()
                }
            )

            val pcm = ByteArray(9600) { (it % 50).toByte() }
            repeat(2) { idx ->
                queue.offer(
                    AudioStreamProtocol.PcmChunk(
                        pcmBytes = pcm,
                        sampleRateHz = 48000,
                        channels = 1,
                        timestampMs = System.currentTimeMillis() + idx * 100L,
                        isSilent = false
                    )
                )
            }

            assertTrue("Relay server must receive 2 binary LBRA packets", binaryLatch.await(4, TimeUnit.SECONDS))
            assertTrue(
                "Session create must carry the full group deviceIds list",
                createSessionBodies.any { it.contains("lovebot-s3-01") && it.contains("lovebot-s3-02") }
            )
            assertTrue("Telemetry must observe LoveBot speaker playing", playingLatch.await(4, TimeUnit.SECONDS))

            // Verify short-lived ticket sent ONLY in Authorization header, never in URL query params
            assertEquals("Bearer short-ticket-xyz", wsAuthHeaders.first())
            assertFalse("WS URL must not carry ticket or token query params", wsPaths.first().contains("ticket", ignoreCase = true))

            // Verify binary LBRA frames arrived intact
            assertEquals(2, serverBinaryPackets.size)
            val parsed0 = AudioStreamProtocol.parseAndValidateRelayPacket(serverBinaryPackets[0].toByteArray())
            val parsed1 = AudioStreamProtocol.parseAndValidateRelayPacket(serverBinaryPackets[1].toByteArray())
            assertNotNull(parsed0)
            assertNotNull(parsed1)
            assertEquals(0L, parsed0!!.sequenceNumber)
            assertEquals(1L, parsed1!!.sequenceNumber)
            assertEquals(48000, parsed0.sampleRateHz)
            assertTrue(parsed0.isSync)

            assertTrue(
                "format_negotiation control JSON must be sent",
                serverControlMessages.any { it.contains("format_negotiation") && it.contains("48000") }
            )

            // Sustained silence (~300 ms = 3 packets) must emit the out-of-band
            // source_silence control frame so the receiver can flush promptly,
            // while brief quiet moments must not.
            repeat(3) {
                queue.offer(
                    AudioStreamProtocol.PcmChunk(
                        pcmBytes = ByteArray(9600),
                        sampleRateHz = 48000,
                        channels = 1,
                        timestampMs = System.currentTimeMillis(),
                        isSilent = true
                    )
                )
            }
            val silenceDeadline = System.currentTimeMillis() + 5000L
            var sawSourceSilence = false
            while (System.currentTimeMillis() < silenceDeadline && !sawSourceSilence) {
                sawSourceSilence = serverControlMessages.any { it.contains("source_silence") }
                if (!sawSourceSilence) Thread.sleep(25L)
            }
            assertTrue("source_silence control frame must be sent on audio->silence transition", sawSourceSilence)

            client.stopStreaming(queue)
            assertTrue("Stop streaming must invoke remote session stop", stopApiLatch.await(3, TimeUnit.SECONDS))
            assertEquals(0, queue.size())
        } finally {
            client.stopStreaming(queue)
            scope.cancel()
            try { server.shutdown() } catch (_: Exception) {}
        }
    }

    @Test
    fun cloudflareRelayClient_surfacesQuotaExceededErrorCleanly() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(429)
                    .setBody("""{"ok":false,"error":"QUOTA_EXCEEDED","message":"Daily Free-plan relay limit reached."}""")
            }
        }
        server.start()

        val client = CloudflareAudioRelayClient(baseUrl = server.url("/").toString().trimEnd('/'))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val queue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = 4)
        val quotaLatch = CountDownLatch(1)
        val captured = CopyOnWriteArrayList<RelayTelemetry>()

        try {
            client.startStreaming(
                scope = scope,
                profileId = "prof-1",
                deviceSecret = "secret-token-1234567890",
                deviceId = "lovebot-s3-01",
                queue = queue,
                onTelemetry = { t ->
                    captured.add(t)
                    if (t.quotaExceeded) quotaLatch.countDown()
                }
            )
            assertTrue("Quota error must be surfaced to UI telemetry", quotaLatch.await(3, TimeUnit.SECONDS))
            assertTrue(captured.any { it.errorMessage?.contains("Daily Free-plan") == true })
        } finally {
            client.stopStreaming(queue)
            scope.cancel()
            try { server.shutdown() } catch (_: Exception) {}
        }
    }

    @Test
    fun cloudflareRelayClient_sessionExpiryAutoRenewsWithNewSession() {
        val server = MockWebServer()
        val createCount = AtomicInteger(0)
        val wsConnections = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/audio/session/create" -> {
                        val n = createCount.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"ok":true,"sessionId":"sess-$n","deviceId":"lovebot-s3-01","deviceName":"LoveBot","wsPath":"/audio/connect","wsTicket":"ticket-$n","ticketExpiresAt":${System.currentTimeMillis() + 120000},"expiresAt":${System.currentTimeMillis() + 1800000},"maxDurationSec":1800,"dailyRemainingSec":14000,"receiverOnline":true,"audioFormat":{"sampleRate":48000,"channels":1,"bitsPerSample":16,"packetMs":100}}"""
                        )
                    }
                    "/audio/connect" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            val conn = wsConnections.incrementAndGet()
                            webSocket.send("""{"type":"peer_status","receiverConnected":true}""")
                            wsConnections.set(conn)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val json = JSONObject(text)
                            if (json.optString("type") == "format_negotiation") {
                                if (wsConnections.get() <= 1) {
                                    // Simulate the Worker's 30-minute session alarm.
                                    webSocket.send("""{"type":"quota_exceeded","error":"SESSION_EXPIRED","message":"Relay session expired after maximum duration limit."}""")
                                    webSocket.close(1008, "Session expired")
                                } else {
                                    webSocket.send("""{"type":"receiver_telemetry","receiving":true,"playing":true,"bufferFillPct":50,"underruns":0,"packetsRx":1,"packetsDropped":0,"sampleRate":48000}""")
                                }
                            }
                        }
                    })
                    "/audio/session/join" -> MockResponse().setResponseCode(200).setBody("""{"ok":true,"stopped":true}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val client = CloudflareAudioRelayClient(baseUrl = server.url("/").toString().trimEnd('/'))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val queue = AudioStreamProtocol.BufferedAudioQueue(capacityChunks = 8)
        val telemetryUpdates = CopyOnWriteArrayList<RelayTelemetry>()
        val playingLatch = CountDownLatch(1)

        try {
            client.startStreaming(
                scope = scope,
                profileId = "prof-1",
                deviceSecret = "secret-token-1234567890",
                deviceId = "lovebot-s3-01",
                sampleRateHz = 48000,
                packetMs = 100,
                queue = queue,
                onTelemetry = { t ->
                    telemetryUpdates.add(t)
                    if (t.outputStatus.playing && !t.quotaExceeded) playingLatch.countDown()
                }
            )
            assertTrue(
                "Client must create a fresh session after SESSION_EXPIRED",
                playingLatch.await(10, TimeUnit.SECONDS)
            )
            assertTrue("At least two sessions must have been created", createCount.get() >= 2)
            assertTrue(
                "Session expiry must not be reported as daily quota exhaustion",
                telemetryUpdates.none { it.quotaExceeded }
            )
        } finally {
            client.stopStreaming(queue)
            scope.cancel()
            try { server.shutdown() } catch (_: Exception) {}
        }
    }

    @Test
    fun cloudflareReceiverClient_registersJoinsReceivesLbraAudioAndSendsTelemetry() {
        val server = MockWebServer()
        val wsAuthHeaders = CopyOnWriteArrayList<String>()
        val wsSessionHeaders = CopyOnWriteArrayList<String>()
        val wsUrls = CopyOnWriteArrayList<String>()
        val serverRxTelemetry = CopyOnWriteArrayList<JSONObject>()
        val telemetryLatch = CountDownLatch(1)

        val pcmChunk0 = ByteArray(9600) { idx -> ((idx * 3) % 120).toByte() }
        val pcmChunk1 = ByteArray(9600) { idx -> ((idx * 5) % 120).toByte() }
        val pkt0 = AudioStreamProtocol.buildRelayPacket(
            sequenceNumber = 0L,
            timestampMs = 1000L,
            sampleRateHz = 48000,
            channels = 1,
            bitDepth = 16,
            pcmPayload = pcmChunk0,
            isSilent = false,
            isSyncMarker = true
        )
        val pkt1 = AudioStreamProtocol.buildRelayPacket(
            sequenceNumber = 1L,
            timestampMs = 1100L,
            sampleRateHz = 48000,
            channels = 1,
            bitDepth = 16,
            pcmPayload = pcmChunk1,
            isSilent = false,
            isSyncMarker = false
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/audio/pair" -> {
                        assertEquals("Bearer rx-secret-token-1234567890123456", request.getHeader("Authorization"))
                        MockResponse().setResponseCode(200).setBody(
                            """{"ok":true,"deviceId":"lovebot-phone-01","pairingCode":"K9M4PQ","pairingExpiresAt":${System.currentTimeMillis() + 600000},"paired":true}"""
                        )
                    }
                    "/audio/session/join" -> {
                        assertEquals("Bearer rx-secret-token-1234567890123456", request.getHeader("Authorization"))
                        MockResponse().setResponseCode(200).setBody(
                            """{"ok":true,"hasActiveSession":true,"sessionId":"sess-rx-1","deviceId":"lovebot-phone-01","wsPath":"/audio/connect","wsTicket":"rx-ticket-abc","ticketExpiresAt":${System.currentTimeMillis() + 120000},"expiresAt":${System.currentTimeMillis() + 1800000},"audioFormat":{"sampleRate":48000,"channels":1,"bitsPerSample":16,"packetMs":100}}"""
                        )
                    }
                    "/audio/connect" -> {
                        wsUrls.add(request.requestUrl.toString())
                        wsAuthHeaders.add(request.getHeader("Authorization") ?: "")
                        wsSessionHeaders.add(request.getHeader("X-Audio-Session-Id") ?: "")
                        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send("""{"type":"format_negotiation","sampleRate":48000,"channels":1,"bitsPerSample":16,"packetMs":100}""")
                                webSocket.send(ByteString.of(*pkt0))
                                webSocket.send(ByteString.of(*pkt1))
                            }

                            override fun onMessage(webSocket: WebSocket, text: String) {
                                val json = JSONObject(text)
                                if (json.optString("type") == "receiver_telemetry") {
                                    serverRxTelemetry.add(json)
                                    if (json.optLong("packetsRx", 0L) >= 2L) {
                                        telemetryLatch.countDown()
                                    }
                                }
                            }
                        })
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val configuredFormats = CopyOnWriteArrayList<Pair<Int, Int>>()
        val writtenChunks = CopyOnWriteArrayList<ByteArray>()
        val sinkWriteLatch = CountDownLatch(2)
        val releasedLatch = CountDownLatch(1)

        val fakeSink = object : ReceiverPcmSink {
            override fun configure(sampleRateHz: Int, channels: Int) {
                configuredFormats.add(sampleRateHz to channels)
            }

            override fun writePcm(pcmBytes: ByteArray) {
                writtenChunks.add(pcmBytes.copyOf())
                sinkWriteLatch.countDown()
            }

            override fun flushSilence() {}

            override fun release() {
                releasedLatch.countDown()
            }
        }

        val client = CloudflareAudioReceiverClient(
            baseUrl = server.url("/").toString().trimEnd('/'),
            sinkFactory = { fakeSink }
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val states = CopyOnWriteArrayList<PhoneReceiverState>()
        val playingStateLatch = CountDownLatch(1)

        try {
            val regResult = client.registerForPairingCode(
                deviceId = "lovebot-phone-01",
                deviceToken = "rx-secret-token-1234567890123456"
            )
            assertTrue(regResult is RelayApiResult.Success)
            assertEquals("K9M4PQ", (regResult as RelayApiResult.Success).data.pairingCode)

            client.startListening(
                scope = scope,
                deviceId = "lovebot-phone-01",
                deviceToken = "rx-secret-token-1234567890123456",
                prebufferChunks = 2
            ) { st ->
                states.add(st)
                if (st.status == ReceiverStatus.PLAYING) {
                    playingStateLatch.countDown()
                }
            }

            assertTrue("Receiver sink must play both LBRA PCM chunks", sinkWriteLatch.await(4, TimeUnit.SECONDS))
            assertTrue("Receiver UI state must reach PLAYING", playingStateLatch.await(4, TimeUnit.SECONDS))
            assertTrue("Receiver must send receiver_telemetry JSON back over WSS", telemetryLatch.await(4, TimeUnit.SECONDS))

            assertEquals("Bearer rx-ticket-abc", wsAuthHeaders.first())
            assertEquals("sess-rx-1", wsSessionHeaders.first())
            assertFalse("WS URL must not leak ticket or token", wsUrls.first().contains("ticket", ignoreCase = true))

            assertTrue(configuredFormats.any { it.first == 48000 && it.second == 1 })
            assertEquals(2, writtenChunks.size)
            assertArrayEquals(pcmChunk0, writtenChunks[0])
            assertArrayEquals(pcmChunk1, writtenChunks[1])
            assertTrue(serverRxTelemetry.any { it.optLong("packetsRx") >= 2L })

            client.stopListening()
            assertTrue("Stopping listener must release AudioTrack sink", releasedLatch.await(3, TimeUnit.SECONDS))
        } finally {
            client.stopListening()
            scope.cancel()
            try { server.shutdown() } catch (_: Exception) {}
        }
    }

    @Test
    fun cloudflareReceiver_flushesBufferedAudioOnSourceSilence() {
        val server = MockWebServer()
        val flushLatch = CountDownLatch(1)
        val flushCount = AtomicInteger(0)
        val writtenChunks = AtomicInteger(0)

        fun relayPacket(seq: Long, silent: Boolean): ByteArray {
            val payload = if (silent) ByteArray(9600) else ByteArray(9600) { idx -> (idx % 90).toByte() }
            return AudioStreamProtocol.buildRelayPacket(
                sequenceNumber = seq,
                timestampMs = seq * 100L,
                sampleRateHz = 48000,
                channels = 1,
                bitDepth = 16,
                pcmPayload = payload,
                packetType = if (silent) AudioStreamProtocol.RELAY_TYPE_SILENCE_FRAME else AudioStreamProtocol.RELAY_TYPE_AUDIO_PCM,
                isSilent = silent,
                isSyncMarker = seq == 0L
            )
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/audio/pair" -> MockResponse().setResponseCode(200).setBody(
                        """{"ok":true,"deviceId":"lovebot-phone-01","pairingCode":"K9M4PQ","pairingExpiresAt":${System.currentTimeMillis() + 600000},"paired":true}"""
                    )
                    "/audio/session/join" -> MockResponse().setResponseCode(200).setBody(
                        """{"ok":true,"hasActiveSession":true,"sessionId":"sess-rx-1","deviceId":"lovebot-phone-01","wsPath":"/audio/connect","wsTicket":"rx-ticket-abc","ticketExpiresAt":${System.currentTimeMillis() + 120000},"expiresAt":${System.currentTimeMillis() + 1800000},"audioFormat":{"sampleRate":48000,"channels":1,"bitsPerSample":16,"packetMs":100}}"""
                    )
                    "/audio/connect" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"type":"format_negotiation","sampleRate":48000,"channels":1,"bitsPerSample":16,"packetMs":100}""")
                            webSocket.send(ByteString.of(*relayPacket(0L, silent = false)))
                            webSocket.send(ByteString.of(*relayPacket(1L, silent = false)))
                            webSocket.send(ByteString.of(*relayPacket(2L, silent = true)))
                            webSocket.send(ByteString.of(*relayPacket(3L, silent = true)))
                            webSocket.send(ByteString.of(*relayPacket(4L, silent = true)))
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val fakeSink = object : ReceiverPcmSink {
            override fun configure(sampleRateHz: Int, channels: Int) {}
            override fun writePcm(pcmBytes: ByteArray) { writtenChunks.incrementAndGet() }
            override fun flushSilence() {
                flushCount.incrementAndGet()
                flushLatch.countDown()
            }
            override fun release() {}
        }

        val client = CloudflareAudioReceiverClient(
            baseUrl = server.url("/").toString().trimEnd('/'),
            sinkFactory = { fakeSink }
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val states = CopyOnWriteArrayList<PhoneReceiverState>()

        try {
            val reg = client.registerForPairingCode(deviceId = "lovebot-phone-01", deviceToken = "rx-secret-token-1234567890123456")
            assertTrue(reg is RelayApiResult.Success)
            client.startListening(
                scope = scope,
                deviceId = "lovebot-phone-01",
                deviceToken = "rx-secret-token-1234567890123456",
                prebufferChunks = 2
            ) { states.add(it) }

            assertTrue("Receiver must flush buffered audio when source goes silent", flushLatch.await(8, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 5000L
            var silentState: PhoneReceiverState? = null
            while (System.currentTimeMillis() < deadline) {
                silentState = states.lastOrNull { it.statusMessage.contains("Source silent") }
                if (silentState != null) break
                Thread.sleep(25L)
            }
            assertNotNull("Receiver must report source-silent state", silentState)
            assertFalse("Receiver must not claim playing after source stop", silentState!!.playingAudio)
            assertTrue("Non-silent packets before the stop must have been written", writtenChunks.get() >= 2)
        } finally {
            client.stopListening()
            scope.cancel()
            try { server.shutdown() } catch (_: Exception) {}
        }
    }

    @Test
    fun esp32CloudflareFirmware_usesTlsVerificationPsramMax98357AAndNoBluetooth() {
        val ino = Esp32AudioReceiverFirmware.CLOUDFLARE_RELAY_INO
        assertTrue(ino.contains("setCACert(CLOUDFLARE_ROOT_CA)"))
        assertTrue(ino.contains("beginSslWithCA"))
        assertFalse("Firmware must never disable TLS verification", ino.contains("setInsecure"))
        assertTrue(ino.contains("ps_malloc"))
        assertTrue(ino.contains("#define I2S_BCLK_PIN    15"))
        assertTrue(ino.contains("#define I2S_LRC_PIN     16"))
        assertTrue(ino.contains("#define I2S_DOUT_PIN    7"))
        assertTrue(ino.contains("#define TFT_CS_PIN      10"))
        assertTrue(ino.contains("/audio/pair"))
        assertTrue(ino.contains("/audio/session/join"))
        assertTrue(ino.contains("/audio/connect"))
        assertTrue(ino.contains("LBRA"))
        assertTrue(ino.contains("receiver_telemetry"))
        assertFalse("Firmware must not use Bluetooth", ino.contains("Bluetooth", ignoreCase = true))
        assertFalse("Firmware must not use A2DP", ino.contains("A2DP", ignoreCase = true))
    }

    @Test
    fun audioStreaming_defaultsToSameNetworkLocalWifi() {
        // Same-network LAN streaming is the default/testing path; the
        // Cloudflare relay remains an explicit opt-in for different networks.
        assertEquals(AudioTransportMode.LOCAL_WIFI_UDP, AudioStreamingState().transportMode)
        assertEquals(AudioTransportMode.LOCAL_WIFI_UDP, AudioTransportMode.entries.first())
        assertEquals(
            listOf(AudioTransportMode.LOCAL_WIFI_UDP, AudioTransportMode.CLOUDFLARE_RELAY),
            AudioTransportMode.entries.toList()
        )
    }

    @Test
    fun relayEndpoint_ignoresLocalTtsGatewayUrls() {
        val worker = CloudflareAudioRelayClient.DEFAULT_BASE_URL
        // Local VoiceBox gateway URLs (emulator / LAN / localhost) must never
        // be used for Cloudflare relay calls — they caused 10s connect
        // timeouts to 10.0.2.2:17860 during pairing.
        assertEquals(worker, CloudflareAudioRelayClient.resolveRelayEndpoint("http://10.0.2.2:17860"))
        assertEquals(worker, CloudflareAudioRelayClient.resolveRelayEndpoint("http://192.168.1.10:17860"))
        assertEquals(worker, CloudflareAudioRelayClient.resolveRelayEndpoint("http://127.0.0.1:17860"))
        assertEquals(worker, CloudflareAudioRelayClient.resolveRelayEndpoint(null))
        assertEquals(worker, CloudflareAudioRelayClient.resolveRelayEndpoint("   "))
        // HTTPS Worker URLs are honoured (trailing slash trimmed).
        assertEquals(worker, CloudflareAudioRelayClient.resolveRelayEndpoint("$worker/"))
        assertEquals(
            "https://custom.example.com",
            CloudflareAudioRelayClient.resolveRelayEndpoint("https://custom.example.com/")
        )
    }

    @Test
    fun localWifiReceiver_reportsSilentInputInsteadOfFalselyPlayingSilence() {
        fun freePort(): Int = ServerSocket(0).use { it.localPort }
        val httpPort = freePort()
        val udpPort = freePort()

        val writtenChunks = AtomicInteger(0)
        val fakeSink = object : ReceiverPcmSink {
            override fun configure(sampleRateHz: Int, channels: Int) {}
            override fun writePcm(pcmBytes: ByteArray) { writtenChunks.incrementAndGet() }
            override fun flushSilence() {}
            override fun release() {}
        }

        val client = LocalWifiAudioReceiverClient(sinkFactory = { fakeSink })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val states = CopyOnWriteArrayList<LocalWifiReceiverState>()
        val sendSocket = DatagramSocket()

        fun sendPacket(seq: Long, silent: Boolean, sync: Boolean = false) {
            val payload = if (silent) ByteArray(1920) else ByteArray(1920) { idx -> (idx % 97).toByte() }
            val bytes = AudioStreamProtocol.buildAudioPacket(
                sequenceNumber = seq,
                timestampMs = seq * 20L,
                sampleRateHz = 48000,
                channels = 1,
                pcmPayload = payload,
                isSilent = silent,
                isSyncMarker = sync
            )
            sendSocket.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName("127.0.0.1"), udpPort))
        }

        fun awaitState(description: String, timeoutMs: Long = 8000L, condition: (LocalWifiReceiverState) -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val last = states.lastOrNull()
                if (last != null && condition(last)) return
                Thread.sleep(25L)
            }
            fail("Timed out waiting for $description; last state=${states.lastOrNull()}")
        }

        try {
            client.startListening(
                scope = scope,
                httpPort = httpPort,
                udpPort = udpPort,
                prebufferChunks = 1
            ) { states.add(it) }

            // HTTP start handshake (same control plane WifiAudioStreamer uses)
            val conn = (URL("http://127.0.0.1:$httpPort/audio/stream/start").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write("""{"sampleRate":48000,"channels":1}""".toByteArray()) }
            assertEquals(200, conn.responseCode)
            conn.disconnect()

            // Sustained silent PCM (e.g. Spotify blocking AudioPlaybackCapture):
            // must be reported as silent input, NOT as playing audio.
            repeat(120) { idx ->
                sendPacket(seq = idx.toLong(), silent = true, sync = idx == 0)
                Thread.sleep(5L)
            }
            awaitState("silent input detection") { it.inputSilent && it.packetsSilent >= 50L }
            val silentState = states.last()
            assertFalse("Silent PCM must not be reported as playing", silentState.playingAudio)
            assertTrue("Silent PCM still fed to sink to keep timing", writtenChunks.get() > 0)

            // Non-silent PCM afterwards clears the silent report and plays.
            repeat(10) { idx ->
                sendPacket(seq = 120L + idx, silent = false)
                Thread.sleep(5L)
            }
            awaitState("non-silent playback resumes") { !it.inputSilent && it.playingAudio }
        } finally {
            client.stopListening()
            scope.cancel()
            try { sendSocket.close() } catch (_: Exception) {}
        }
    }
}
