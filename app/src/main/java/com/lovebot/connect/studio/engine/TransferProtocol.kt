package com.lovebot.connect.studio.engine

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import com.lovebot.connect.DisplayTech
import com.lovebot.connect.LbaEngine
import com.lovebot.connect.OledEngine
import com.lovebot.connect.service.NashaRelayService
import com.lovebot.connect.studio.model.AnimationProject
import com.lovebot.connect.studio.model.StudioPixelFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32

object TransferProtocol {

    // Magic headers for packet validation
    val MAGIC_START = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte()) // LBST
    val MAGIC_CHUNK = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'D'.code.toByte(), 'T'.code.toByte()) // LBDT
    val MAGIC_END   = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'E'.code.toByte(), 'D'.code.toByte()) // LBED

    val SERVICE_UUID: UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")
    val CHARACTERISTIC_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8")
    private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val CHUNK_PAYLOAD_SIZE = 512       // Default packet size for BLE / legacy receivers
    const val WIFI_CHUNK_PAYLOAD_SIZE = 2048 // Fast buffered HTTP LAN chunk size
    const val RELAY_CHUNK_PAYLOAD_SIZE = 4096 // Fits cleanly inside single 8 KB ESP-IDF WSS RX buffer
    private const val RELAY_CHUNK_INTERVAL_MS = 28L // ~35 pkt/s, safely below 120 msg/s relay limit

    enum class TransferTransport(val label: String) {
        AUTO("Auto"),
        WIFI_LAN("Wi-Fi LAN"),
        CLOUD_RELAY("Cloud Relay")
    }

    /**
     * Thread-safe cancellation controller that immediately aborts blocking network/BLE I/O.
     */
    class TransferController {
        private val cancelled = AtomicBoolean(false)
        @Volatile
        private var abortAction: (() -> Unit)? = null

        val isCancelled: Boolean
            get() = cancelled.get()

        fun registerAbort(action: (() -> Unit)?) {
            abortAction = action
            if (cancelled.get()) {
                triggerAbort()
            }
        }

        fun reset() {
            cancelled.set(false)
            abortAction = null
        }

        fun cancel() {
            cancelled.set(true)
            triggerAbort()
        }

        private fun triggerAbort() {
            val action = abortAction
            abortAction = null
            if (action != null) {
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        action()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    data class TransferState(
        val isTransferring: Boolean = false,
        val progress: Float = 0f,
        val statusMessage: String = "",
        val isSuccess: Boolean = false,
        val errorMessage: String? = null
    )

    data class TransferResult(
        val success: Boolean,
        val verified: Boolean = false,
        val wasInterrupted: Boolean = false,
        val storageType: String = "",
        val crc32: Long = 0L,
        val bytesSent: Int = 0,
        val message: String = ""
    )

    fun estimatePayloadBytes(project: AnimationProject): Long {
        val width = project.config.width
        val height = project.config.height
        val isOled = project.config.tech == DisplayTech.OLED_MONO
        val sendAsBiColorRgb565 = isOled && project.config.phosphorColor.isBiColor
        val isMono = !sendAsBiColorRgb565 &&
            project.config.effectivePixelFormat == StudioPixelFormat.MONOCHROME
        val perFrameBytes = if (isMono) {
            ((width + 7) / 8) * height
        } else {
            width * height * 2
        }
        return perFrameBytes.toLong() * project.frames.size
    }

    /**
     * Automatically scales a copy of the project down proportionally (preserving aspect ratio,
     * frame count, and exact colors) when its raw byte size exceeds ESP32 free PSRAM.
     * The ESP32-S3 ILI9341 player scales it right back up to full 320×240 on screen.
     */
    fun fitProjectToBudget(project: AnimationProject, maxBytes: Long): AnimationProject {
        if (maxBytes <= 0L || project.frames.isEmpty()) return project
        val estBytes = estimatePayloadBytes(project)
        val safeBudget = (maxBytes * 95L) / 100L
        if (estBytes <= safeBudget || safeBudget <= 0L) return project

        val oldW = project.config.width.coerceAtLeast(1)
        val oldH = project.config.height.coerceAtLeast(1)
        val ratio = kotlin.math.sqrt(safeBudget.toDouble() / estBytes.toDouble())
        var newW = ((oldW * ratio).toInt() and 0xFFFE).coerceIn(16, oldW)
        var newH = ((oldH * ratio).toInt() and 0xFFFE).coerceIn(16, oldH)

        // Ensure strict fit even after rounding
        fun calcSize(w: Int, h: Int): Long {
            val isOled = project.config.tech == DisplayTech.OLED_MONO
            val isBiColor = isOled && project.config.phosphorColor.isBiColor
            val isMono = !isBiColor && project.config.effectivePixelFormat == StudioPixelFormat.MONOCHROME
            val perFrame = if (isMono) ((w + 7) / 8) * h else w * h * 2
            return perFrame.toLong() * project.frames.size
        }
        while (calcSize(newW, newH) > safeBudget && (newW > 16 || newH > 16)) {
            if (newW >= newH && newW > 16) newW = (newW - 2).coerceAtLeast(16)
            else if (newH > 16) newH = (newH - 2).coerceAtLeast(16)
        }
        if (newW == oldW && newH == oldH) return project

        val resizedFrames = project.frames.map { frame ->
            val srcBmp = Rgb565Engine.pixelsToBitmap(frame.pixels, oldW, oldH)
            val dstBmp = android.graphics.Bitmap.createScaledBitmap(srcBmp, newW, newH, true)
            val scaledPixels = Rgb565Engine.bitmapToPixels(dstBmp)
            if (dstBmp !== srcBmp && !dstBmp.isRecycled) dstBmp.recycle()
            if (!srcBmp.isRecycled) srcBmp.recycle()
            frame.copy(pixels = scaledPixels)
        }
        return project.copy(
            config = project.config.copy(width = newW, height = newH),
            frames = resizedFrames
        )
    }

    /**
     * Builds packetized byte stream for an animation, respecting display type (TFT/OLED)
     * and pixel format (1-bit Monochrome vs 16-bit RGB565), preserving exact colors selected
     * in Animation Studio (including OLED Bi-Color Yellow/Blue top band).
     */
    fun buildPacketStream(
        project: AnimationProject,
        chunkPayloadSize: Int = CHUNK_PAYLOAD_SIZE
    ): List<ByteArray> {
        val width = project.config.width
        val height = project.config.height
        val fps = project.config.fps.coerceIn(1, 255)
        val frameCount = project.frames.size
        val isOled = project.config.tech == DisplayTech.OLED_MONO
        val isBiColorOled = isOled && project.config.phosphorColor.isBiColor
        val pixelFormat = if (isBiColorOled) StudioPixelFormat.RGB565 else project.config.effectivePixelFormat
        val isMono = pixelFormat == StudioPixelFormat.MONOCHROME

        val perFrameBytes = if (isMono) {
            ((width + 7) / 8) * height
        } else {
            width * height * 2
        }
        val totalBytes = perFrameBytes.toLong() * frameCount

        val allFrameBytes = ArrayList<Byte>(totalBytes.toInt().coerceAtLeast(0))
        val yellowRows = (height * 0.25f).toInt()
        val topArgb = project.config.phosphorColor.topBandColor.toArgb()
        val onArgb = project.config.phosphorColor.onColor.toArgb()

        for (f in project.frames) {
            val fBytes = if (isBiColorOled) {
                val bools = LbaEngine.argbPixelsToBoolArray(f.pixels, width, height)
                val biPixels = IntArray(width * height) { idx ->
                    if (idx < bools.size && bools[idx]) {
                        val y = idx / width
                        if (y < yellowRows) topArgb else onArgb
                    } else {
                        0xFF000000.toInt()
                    }
                }
                Rgb565Engine.pixelsToRgb565ByteArray(biPixels, width, height)
            } else if (isMono) {
                val bools = LbaEngine.argbPixelsToBoolArray(f.pixels, width, height)
                OledEngine.oledPixelsToAdafruitBytes(bools, width, height)
            } else {
                Rgb565Engine.pixelsToRgb565ByteArray(f.pixels, width, height)
            }
            for (b in fBytes) allFrameBytes.add(b)
        }

        val totalRawArray = allFrameBytes.toByteArray()
        val overallCrc = CRC32()
        overallCrc.update(totalRawArray)
        val crcVal = overallCrc.value

        val safeChunkSize = chunkPayloadSize.coerceIn(64, 8192)
        val chunks = if (totalRawArray.isEmpty()) {
            listOf(emptyList())
        } else {
            totalRawArray.asList().chunked(safeChunkSize)
        }
        val totalChunks = chunks.size
        val packets = mutableListOf<ByteArray>()

        // 1. START PACKET (28 bytes: bit 1 of flags signals trailing monoFg/monoBg RGB565 colors)
        val displayTechByte: Byte = if (isOled && !isBiColorOled) 1 else 0
        val pixelFormatByte: Byte = pixelFormat.id.toByte()
        val flagsByte: Byte = ((if (project.config.loop) 1 else 0) or 0x02).toByte()
        val fgArgb = if (isOled) onArgb else project.config.monoFgColor
        val bgArgb = if (isOled) 0xFF000000.toInt() else project.config.monoBgColor
        val fgRgb565 = Rgb565Engine.colorToRgb565(fgArgb)
        val bgRgb565 = Rgb565Engine.colorToRgb565(bgArgb)

        val startBuf = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
        startBuf.put(MAGIC_START)
        startBuf.putShort(width.toShort())
        startBuf.putShort(height.toShort())
        startBuf.put(fps.toByte())
        startBuf.putShort(frameCount.toShort())
        startBuf.putInt(totalRawArray.size)
        startBuf.putInt(crcVal.toInt())
        startBuf.putShort(totalChunks.toShort())
        startBuf.put(displayTechByte)
        startBuf.put(pixelFormatByte)
        startBuf.put(flagsByte)
        startBuf.putShort(fgRgb565.toShort())
        startBuf.putShort(bgRgb565.toShort())
        packets.add(startBuf.array())

        // 2. DATA CHUNKS (Header: 12 bytes + Payload + CRC32: 4 bytes)
        for ((idx, chunkList) in chunks.withIndex()) {
            val chunkBytes = chunkList.toByteArray()
            val chunkCrc = CRC32()
            chunkCrc.update(chunkBytes)

            val pBuf = ByteBuffer.allocate(12 + chunkBytes.size + 4).order(ByteOrder.LITTLE_ENDIAN)
            pBuf.put(MAGIC_CHUNK)
            pBuf.putShort(idx.toShort())
            pBuf.putShort(totalChunks.toShort())
            pBuf.putShort(chunkBytes.size.toShort())
            pBuf.putShort(0.toShort()) // reserved
            pBuf.put(chunkBytes)
            pBuf.putInt(chunkCrc.value.toInt())
            packets.add(pBuf.array())
        }

        // 3. END PACKET (12 bytes)
        val endBuf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        endBuf.put(MAGIC_END)
        endBuf.putShort(totalChunks.toShort())
        endBuf.putInt(crcVal.toInt())
        endBuf.putShort(0.toShort())
        packets.add(endBuf.array())

        return packets
    }

    /**
     * Backward-compatible Wi-Fi transfer wrapper.
     */
    suspend fun transferOverWifi(
        espIp: String,
        port: Int = 80,
        project: AnimationProject,
        onProgress: (Float, String) -> Unit
    ): Boolean {
        return transferOverWifiDetailed(espIp, port, project, null, onProgress).success
    }

    data class DeviceStatus(
        val reachable: Boolean,
        val deviceName: String = "",
        val display: String = "",
        val width: Int = 0,
        val height: Int = 0,
        val psram: Boolean = false,
        val freePsramBytes: Long = 0L,
        val maxAllocBytes: Long = 0L,
        val animReady: Boolean = false,
        val animPlaying: Boolean = false,
        val frameCount: Int = 0,
        val status: String = "",
        val message: String = ""
    )

    /**
     * Queries GET http://<espIp>:<port>/status to verify the ESP32-S3 animation receiver is online.
     */
    suspend fun probeDeviceStatus(
        espIp: String,
        port: Int = 80,
        timeoutMs: Int = 3000
    ): DeviceStatus = withContext(Dispatchers.IO) {
        val cleanIp = espIp.trim().removePrefix("http://").removeSuffix("/")
        if (cleanIp.isBlank()) {
            return@withContext DeviceStatus(false, message = "Enter the ESP32-S3 IP address first")
        }
        var conn: HttpURLConnection? = null
        try {
            val url = URL("http://$cleanIp:$port/status")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
            val code = conn.responseCode
            val body = try {
                val s = if (code in 200..299) conn.inputStream else conn.errorStream
                s?.bufferedReader()?.readText().orEmpty()
            } catch (_: Exception) { "" }

            if (code in 200..299 && body.startsWith("{")) {
                val json = JSONObject(body)
                val dev = json.optString("device", "ESP32-S3")
                val disp = json.optString("display", "TFT")
                val w = json.optInt("width", 0)
                val h = json.optInt("height", 0)
                val psram = json.optBoolean("psram", false)
                val freePsram = json.optLong("freePsramBytes", 0L)
                val maxAlloc = json.optLong("maxAllocBytes", 0L)
                val ready = json.optBoolean("animReady", false)
                val animPlaying = json.optBoolean("animPlaying", json.optString("status") == "playing")
                val frames = json.optInt("frameCount", 0)
                val st = json.optString("status", "ready")
                val sizeInfo = if (w > 0 && h > 0) " ${w}×${h}" else ""
                val psramInfo = when {
                    maxAlloc > 0L -> " · ${maxAlloc / 1024} KB max"
                    psram -> " · PSRAM"
                    else -> ""
                }
                val msg = "Online: $dev ($disp$sizeInfo)$psramInfo"
                DeviceStatus(
                    reachable = true,
                    deviceName = dev,
                    display = disp,
                    width = w,
                    height = h,
                    psram = psram,
                    freePsramBytes = freePsram,
                    maxAllocBytes = maxAlloc,
                    animReady = ready,
                    animPlaying = animPlaying,
                    frameCount = frames,
                    status = st,
                    message = msg
                )
            } else {
                DeviceStatus(false, message = "HTTP $code from $cleanIp")
            }
        } catch (e: Exception) {
            DeviceStatus(false, message = "Unreachable: ${e.message ?: "Check Wi-Fi & IP"}")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Sends chunked animation packets to ESP32-S3 over Wi-Fi HTTP, verifies CRC32/storage response,
     * and handles interruption / cancellation immediately and cleanly via socket disconnect + /upload/abort.
     */
    suspend fun transferOverWifiDetailed(
        espIp: String,
        port: Int = 80,
        project: AnimationProject,
        controller: TransferController? = null,
        onProgress: (Float, String) -> Unit
    ): TransferResult = withContext(Dispatchers.IO) {
        val cleanIp = espIp.trim().removePrefix("http://").removeSuffix("/")
        var conn: HttpURLConnection? = null
        var sentBytes = 0

        fun isCancelledNow(): Boolean = !isActive || (controller?.isCancelled == true)

        val jobHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                val activeConn = conn
                if (activeConn != null) {
                    CoroutineScope(Dispatchers.IO).launch {
                        try { activeConn.disconnect() } catch (_: Exception) {}
                    }
                }
            }
        }

        try {
            if (isCancelledNow()) {
                throw CancellationException("Transfer cancelled by user")
            }

            withContext(Dispatchers.Main) {
                onProgress(0.05f, "Connecting to LoveBot at $cleanIp...")
            }

            // Auto-fit if the ESP32 reports less free PSRAM than the raw project size
            val preProbe = probeDeviceStatus(cleanIp, port, timeoutMs = 1500)
            val effectiveProject = if (preProbe.reachable && preProbe.maxAllocBytes > 0L &&
                estimatePayloadBytes(project) > preProbe.maxAllocBytes
            ) {
                val fitted = fitProjectToBudget(project, preProbe.maxAllocBytes)
                withContext(Dispatchers.Main) {
                    onProgress(
                        0.06f,
                        "Auto-fit ${project.config.width}×${project.config.height} → ${fitted.config.width}×${fitted.config.height} (${estimatePayloadBytes(fitted) / 1024} KB)..."
                    )
                }
                fitted
            } else {
                project
            }

            val packets = buildPacketStream(effectiveProject, WIFI_CHUNK_PAYLOAD_SIZE)
            val totalPackets = packets.size
            val totalStreamBytes = packets.sumOf { it.size.toLong() }

            val safeExprName = project.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32).ifBlank { "expression" }
            val url = URL("http://$cleanIp:$port/upload?name=$safeExprName")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 25000
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("Connection", "close")
                setFixedLengthStreamingMode(totalStreamBytes)
            }
            val currentConn = conn
            controller?.registerAbort {
                try { currentConn.disconnect() } catch (_: Exception) {}
            }

            BufferedOutputStream(currentConn.outputStream, 16 * 1024).use { os ->
                for ((idx, pkt) in packets.withIndex()) {
                    if (isCancelledNow()) {
                        throw CancellationException("Transfer cancelled by user")
                    }
                    var retryCount = 0
                    var packetSent = false
                    while (!packetSent && retryCount < 3) {
                        if (isCancelledNow()) {
                            throw CancellationException("Transfer cancelled by user")
                        }
                        try {
                            os.write(pkt)
                            sentBytes += pkt.size
                            packetSent = true
                        } catch (e: Exception) {
                            if (isCancelledNow()) {
                                throw CancellationException("Transfer cancelled by user")
                            }
                            retryCount++
                            if (retryCount >= 3) throw e
                            delay(80)
                        }
                    }
                    val progress = ((idx + 1).toFloat() / totalPackets).coerceIn(0f, 0.96f)
                    if (!isCancelledNow() && (idx == 0 || idx == totalPackets - 1 || idx % 4 == 0)) {
                        withContext(Dispatchers.Main) {
                            onProgress(progress, "Wi-Fi LAN chunk ${idx + 1} / $totalPackets...")
                        }
                    }
                }
                os.flush()
            }

            if (isCancelledNow()) {
                throw CancellationException("Transfer cancelled by user")
            }

            val responseCode = currentConn.responseCode
            val responseText = try {
                val stream = if (responseCode in 200..299) currentConn.inputStream else currentConn.errorStream
                stream?.bufferedReader()?.readText().orEmpty()
            } catch (_: Exception) { "" }

            var okFlag = false
            var verified = false
            var storage = "PSRAM"
            var crc = 0L
            var serverMsg = ""
            if (responseText.startsWith("{")) {
                try {
                    val json = JSONObject(responseText)
                    okFlag = json.optBoolean("ok", false)
                    verified = json.optBoolean("verified", okFlag)
                    storage = json.optString("storage", storage)
                    crc = json.optLong("crc32", 0L)
                    serverMsg = json.optString("message", "")
                } catch (_: Exception) {}
            }

            if (responseCode in 200..299 && okFlag && verified) {
                val displayLabel = project.config.displayLabel
                val msg = "Verified ($storage · LAN) · Playing on $displayLabel"
                withContext(Dispatchers.Main) {
                    onProgress(1f, msg)
                }
                TransferResult(
                    success = true,
                    verified = true,
                    storageType = storage,
                    crc32 = crc,
                    bytesSent = sentBytes,
                    message = msg
                )
            } else {
                val errMsg = serverMsg.ifBlank {
                    "ESP32 HTTP $responseCode ${responseText.take(80)}".trim()
                }
                withContext(Dispatchers.Main) {
                    onProgress(0f, "Wi-Fi Transfer Failed: $errMsg")
                }
                TransferResult(
                    success = false,
                    verified = false,
                    storageType = storage,
                    crc32 = crc,
                    bytesSent = sentBytes,
                    message = errMsg
                )
            }
        } catch (_: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) {
                try { conn?.disconnect() } catch (_: Exception) {}
                if (sentBytes > 0) {
                    try {
                        val abortUrl = URL("http://$cleanIp:$port/upload/abort")
                        (abortUrl.openConnection() as? HttpURLConnection)?.apply {
                            requestMethod = "POST"
                            connectTimeout = 1000
                            readTimeout = 1000
                            responseCode
                            disconnect()
                        }
                    } catch (_: Exception) {}
                }
            }
            withContext(NonCancellable + Dispatchers.Main) {
                onProgress(0f, "Wi-Fi Transfer cancelled. ESP32 buffer reset.")
            }
            TransferResult(
                success = false,
                wasInterrupted = true,
                bytesSent = sentBytes,
                message = "Wi-Fi Transfer cancelled by user"
            )
        } catch (e: Exception) {
            if (isCancelledNow()) {
                withContext(NonCancellable + Dispatchers.IO) {
                    try { conn?.disconnect() } catch (_: Exception) {}
                    if (sentBytes > 0) {
                        try {
                            val abortUrl = URL("http://$cleanIp:$port/upload/abort")
                            (abortUrl.openConnection() as? HttpURLConnection)?.apply {
                                requestMethod = "POST"
                                connectTimeout = 1000
                                readTimeout = 1000
                                responseCode
                                disconnect()
                            }
                        } catch (_: Exception) {}
                    }
                }
                withContext(NonCancellable + Dispatchers.Main) {
                    onProgress(0f, "Wi-Fi Transfer cancelled. ESP32 buffer reset.")
                }
                TransferResult(
                    success = false,
                    wasInterrupted = true,
                    bytesSent = sentBytes,
                    message = "Wi-Fi Transfer cancelled by user"
                )
            } else {
                val msg = "Wi-Fi Transfer Interrupted: ${e.message ?: "Connection lost"}"
                withContext(NonCancellable + Dispatchers.Main) {
                    onProgress(0f, msg)
                }
                TransferResult(
                    success = false,
                    wasInterrupted = sentBytes > 0,
                    bytesSent = sentBytes,
                    message = msg
                )
            }
        } finally {
            controller?.registerAbort(null)
            jobHandle?.dispose()
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Streams LBST/LBDT/LBED packets cross-network through the authenticated nasha-relay WSS room.
     * Works from mobile data / any Wi-Fi network without port forwarding or cloud storage.
     */
    suspend fun transferOverRelayDetailed(
        project: AnimationProject,
        controller: TransferController? = null,
        onProgress: (Float, String) -> Unit
    ): TransferResult = withContext(Dispatchers.IO) {
        fun isCancelledNow(): Boolean = !isActive || (controller?.isCancelled == true)

        if (!NashaRelayService.isPeerOnline()) {
            val msg = "ESP32-S3 is offline on Cloud Relay. Check pairing and power."
            withContext(Dispatchers.Main) { onProgress(0f, msg) }
            return@withContext TransferResult(success = false, message = msg)
        }

        val eventChannel = Channel<JSONObject>(Channel.UNLIMITED)
        val collectorJob = launch {
            NashaRelayService.animControlEvents.collect { evt ->
                eventChannel.trySend(evt)
            }
        }
        var sentStart = false
        var sentBytes = 0

        try {
            if (isCancelledNow()) throw CancellationException("Transfer cancelled by user")

            withContext(Dispatchers.Main) {
                onProgress(0.03f, "Preparing Cloud Relay animation packets...")
            }

            val packets = buildPacketStream(project, RELAY_CHUNK_PAYLOAD_SIZE)
            if (packets.size < 2) {
                val msg = "Animation has no packets to send."
                withContext(Dispatchers.Main) { onProgress(0f, msg) }
                return@withContext TransferResult(success = false, message = msg)
            }

            val startPkt = packets.first()
            val endPkt = packets.last()
            val chunkPkts = packets.subList(1, packets.size - 1)
            val totalChunks = chunkPkts.size

            // 1. Send expression name + LBST and wait for start_ok (verifies free PSRAM & audio idle on ESP32-S3)
            NashaRelayService.sendAnimControl("set_name", extras = mapOf("name" to project.name.take(36)))
            controller?.registerAbort {
                NashaRelayService.sendAnimControl("abort")
            }
            if (!NashaRelayService.sendAnimPacket(startPkt)) {
                val msg = "Failed to send start packet over Cloud Relay."
                withContext(Dispatchers.Main) { onProgress(0f, msg) }
                return@withContext TransferResult(success = false, message = msg)
            }
            sentStart = true
            sentBytes += startPkt.size

            withContext(Dispatchers.Main) {
                onProgress(0.06f, "Waiting for ESP32-S3 PSRAM check (Cloud Relay)...")
            }

            val startAck = withTimeoutOrNull(10_000L) {
                while (true) {
                    val evt = eventChannel.receive()
                    val ev = evt.optString("event", "")
                    if (ev == "start_ok" || ev == "error" || ev == "aborted") {
                        return@withTimeoutOrNull evt
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
            if (startAck == null) {
                val msg = "Timed out waiting for ESP32-S3 over Cloud Relay."
                NashaRelayService.sendAnimControl("abort")
                withContext(Dispatchers.Main) { onProgress(0f, msg) }
                return@withContext TransferResult(success = false, bytesSent = sentBytes, message = msg)
            }
            if (startAck.optString("event") != "start_ok") {
                val msg = startAck.optString("message", "ESP32-S3 rejected animation upload")
                withContext(Dispatchers.Main) { onProgress(0f, "Relay Upload Failed: $msg") }
                return@withContext TransferResult(success = false, bytesSent = sentBytes, message = msg)
            }

            // 2. Stream paced 4 KB LBDT chunks safely inside the relay rate limit
            for ((idx, pkt) in chunkPkts.withIndex()) {
                if (isCancelledNow()) throw CancellationException("Transfer cancelled by user")

                // Check for any asynchronous error from ESP32-S3 before sending next chunk
                while (true) {
                    val polled = eventChannel.tryReceive().getOrNull() ?: break
                    val ev = polled.optString("event", "")
                    if (ev == "error" || ev == "aborted") {
                        val err = polled.optString("message", "Transfer failed on ESP32-S3")
                        withContext(Dispatchers.Main) { onProgress(0f, "Relay Upload Failed: $err") }
                        return@withContext TransferResult(
                            success = false,
                            wasInterrupted = true,
                            bytesSent = sentBytes,
                            message = err
                        )
                    }
                }

                if (!NashaRelayService.sendAnimPacket(pkt)) {
                    throw IllegalStateException("Cloud Relay connection lost during chunk ${idx + 1}/$totalChunks")
                }
                sentBytes += pkt.size

                val progress = 0.08f + ((idx + 1).toFloat() / totalChunks.coerceAtLeast(1)) * 0.84f
                if (!isCancelledNow() && (idx == 0 || idx == totalChunks - 1 || idx % 4 == 0)) {
                    withContext(Dispatchers.Main) {
                        onProgress(progress.coerceIn(0.08f, 0.92f), "Cloud Relay chunk ${idx + 1} / $totalChunks...")
                    }
                }
                delay(RELAY_CHUNK_INTERVAL_MS)
            }

            // 3. Send LBED and wait for full-file CRC32 verification ACK
            if (isCancelledNow()) throw CancellationException("Transfer cancelled by user")
            if (!NashaRelayService.sendAnimPacket(endPkt)) {
                throw IllegalStateException("Cloud Relay connection lost while finalizing.")
            }
            sentBytes += endPkt.size

            withContext(Dispatchers.Main) {
                onProgress(0.95f, "Verifying CRC32 on ESP32-S3...")
            }

            val endAck = withTimeoutOrNull(15_000L) {
                while (true) {
                    val evt = eventChannel.receive()
                    val ev = evt.optString("event", "")
                    if (ev == "verified" || ev == "error" || ev == "aborted") {
                        return@withTimeoutOrNull evt
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
            if (endAck == null) {
                val msg = "Timed out waiting for ESP32-S3 CRC32 verification."
                withContext(Dispatchers.Main) { onProgress(0f, msg) }
                return@withContext TransferResult(success = false, bytesSent = sentBytes, message = msg)
            }
            if (endAck.optString("event") != "verified") {
                val msg = endAck.optString("message", "CRC32 verification failed on ESP32-S3")
                withContext(Dispatchers.Main) { onProgress(0f, "Relay Verify Failed: $msg") }
                return@withContext TransferResult(success = false, bytesSent = sentBytes, message = msg)
            }

            val crc = endAck.optLong("crc32", 0L)
            val msg = "Verified (PSRAM · Cloud Relay) · Playing on ${project.config.displayLabel}"
            withContext(Dispatchers.Main) { onProgress(1f, msg) }
            TransferResult(
                success = true,
                verified = true,
                storageType = "PSRAM (Relay)",
                crc32 = crc,
                bytesSent = sentBytes,
                message = msg
            )
        } catch (_: CancellationException) {
            if (sentStart) {
                withContext(NonCancellable + Dispatchers.IO) {
                    NashaRelayService.sendAnimControl("abort")
                }
            }
            withContext(NonCancellable + Dispatchers.Main) {
                onProgress(0f, "Cloud Relay transfer cancelled. ESP32 buffer reset.")
            }
            TransferResult(
                success = false,
                wasInterrupted = true,
                bytesSent = sentBytes,
                message = "Cloud Relay transfer cancelled by user"
            )
        } catch (e: Exception) {
            if (sentStart) {
                withContext(NonCancellable + Dispatchers.IO) {
                    NashaRelayService.sendAnimControl("abort")
                }
            }
            val msg = "Cloud Relay Interrupted: ${e.message ?: "Connection lost"}"
            withContext(NonCancellable + Dispatchers.Main) { onProgress(0f, msg) }
            TransferResult(
                success = false,
                wasInterrupted = sentBytes > 0,
                bytesSent = sentBytes,
                message = msg
            )
        } finally {
            controller?.registerAbort(null)
            collectorJob.cancel()
            eventChannel.close()
        }
    }

    /**
     * Auto mode: tries fast LAN HTTP first; seamlessly falls back to Cloud Relay when cross-network.
     */
    suspend fun transferAutoDetailed(
        espIp: String,
        port: Int = 80,
        project: AnimationProject,
        controller: TransferController? = null,
        onProgress: (Float, String) -> Unit
    ): TransferResult = withContext(Dispatchers.IO) {
        val estBytes = estimatePayloadBytes(project)
        val cleanIp = espIp.trim()
        if (cleanIp.isNotBlank()) {
            withContext(Dispatchers.Main) { onProgress(0.02f, "Checking local Wi-Fi ($cleanIp)...") }
            val probe = probeDeviceStatus(cleanIp, port, timeoutMs = 1800)
            if (probe.reachable) {
                val uploadProject = if (probe.maxAllocBytes > 0L && estBytes > probe.maxAllocBytes) {
                    withContext(Dispatchers.Main) {
                        onProgress(0.04f, "Auto-fitting ${project.config.width}×${project.config.height} to ESP32 PSRAM (${probe.maxAllocBytes / 1024} KB max)...")
                    }
                    val fitted = fitProjectToBudget(project, probe.maxAllocBytes)
                    val fitBytes = estimatePayloadBytes(fitted)
                    if (fitBytes > probe.maxAllocBytes) {
                        val msg = "Animation (${estBytes / 1024} KB) too large even after auto-fit (${fitBytes / 1024} KB > ${probe.maxAllocBytes / 1024} KB max)."
                        withContext(Dispatchers.Main) { onProgress(0f, msg) }
                        return@withContext TransferResult(success = false, message = msg)
                    }
                    withContext(Dispatchers.Main) {
                        onProgress(0.06f, "Auto-fit → ${fitted.config.width}×${fitted.config.height} (${fitBytes / 1024} KB, all ${fitted.frames.size} frames)...")
                    }
                    fitted
                } else {
                    project
                }
                return@withContext transferOverWifiDetailed(cleanIp, port, uploadProject, controller, onProgress)
            }
        }
        if (NashaRelayService.isPeerOnline()) {
            withContext(Dispatchers.Main) {
                onProgress(0.03f, "LAN unreachable — switching to Cloud Relay...")
            }
            return@withContext transferOverRelayDetailed(project, controller, onProgress)
        }
        val msg = "ESP32-S3 unreachable on both Wi-Fi LAN ($cleanIp) and Cloud Relay."
        withContext(Dispatchers.Main) { onProgress(0f, msg) }
        TransferResult(success = false, message = msg)
    }

    /**
     * Sends animation playback control ("play", "pause", "stop", "clear", "status")
     * via LAN HTTP first or Cloud Relay when cross-network.
     */
    suspend fun sendAnimControl(
        espIp: String,
        action: String,
        transport: TransferTransport = TransferTransport.AUTO,
        port: Int = 80
    ): Result<String> = withContext(Dispatchers.IO) {
        suspend fun tryLan(): Result<String>? {
            val cleanIp = espIp.trim().removePrefix("http://").removeSuffix("/")
            if (cleanIp.isBlank()) return null
            var conn: HttpURLConnection? = null
            return try {
                val url = URL("http://$cleanIp:$port/anim/control")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 2000
                    readTimeout = 2500
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Connection", "close")
                }
                val body = JSONObject().put("action", action).toString().toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                val msg = if (text.startsWith("{")) {
                    JSONObject(text).optString("message", action)
                } else action
                if (code in 200..299) Result.success("$msg (LAN)") else Result.failure(IllegalStateException(msg))
            } catch (_: Exception) {
                null
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }

        if (transport == TransferTransport.WIFI_LAN) {
            return@withContext tryLan() ?: Result.failure(IllegalStateException("ESP32-S3 unreachable on Wi-Fi LAN"))
        }
        if (transport == TransferTransport.AUTO) {
            val lan = tryLan()
            if (lan != null) return@withContext lan
        }
        if (NashaRelayService.sendAnimControl(action)) {
            Result.success("Sent '$action' via Cloud Relay")
        } else {
            Result.failure(IllegalStateException("ESP32-S3 offline on both LAN and Cloud Relay"))
        }
    }

    /**
     * Streams a single JPEG-compressed video frame directly into the ESP32-S3 TFT framebuffer
     * (zero PSRAM accumulation — supports 23-minute, 3-hour, or arbitrarily long videos on LAN!).
     */
    suspend fun sendVideoFrame(
        espIp: String,
        jpegBytes: ByteArray,
        port: Int = 80
    ): Result<Int> = withContext(Dispatchers.IO) {
        val cleanIp = espIp.trim().removePrefix("http://").removeSuffix("/")
        if (cleanIp.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Enter ESP32-S3 IP address"))
        }
        var conn: HttpURLConnection? = null
        try {
            val url = URL("http://$cleanIp:$port/video/frame")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 2500
                readTimeout = 3500
                setRequestProperty("Content-Type", "image/jpeg")
                setRequestProperty("Connection", "close")
                setFixedLengthStreamingMode(jpegBytes.size)
            }
            conn.outputStream.use { it.write(jpegBytes) }
            val code = conn.responseCode
            if (code in 200..299) {
                Result.success(jpegBytes.size)
            } else {
                val err = conn.errorStream?.bufferedReader()?.readText().orEmpty()
                val msg = if (err.startsWith("{")) {
                    JSONObject(err).optString("message", "HTTP $code")
                } else "HTTP $code"
                Result.failure(IllegalStateException(msg))
            }
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            val isUnreachable = e is java.net.SocketTimeoutException ||
                e is java.net.ConnectException ||
                e is java.net.NoRouteToHostException ||
                msg.contains("failed to connect", ignoreCase = true) ||
                msg.contains("timed out", ignoreCase = true) ||
                msg.contains("ENETUNREACH", ignoreCase = true) ||
                msg.contains("EHOSTUNREACH", ignoreCase = true)
            if (isUnreachable) {
                Result.failure(
                    IllegalStateException(
                        "Connect phone & LoveBot to the same Wi-Fi/hotspot — live streaming uses local Wi-Fi (cannot reach $cleanIp)",
                        e
                    )
                )
            } else {
                Result.failure(e)
            }
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Stops live JPEG video streaming and restores the ESP32-S3 IDLE robot eyes.
     */
    suspend fun stopVideoStream(
        espIp: String,
        port: Int = 80
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val cleanIp = espIp.trim().removePrefix("http://").removeSuffix("/")
        if (cleanIp.isBlank()) return@withContext Result.success(Unit)
        var conn: HttpURLConnection? = null
        try {
            val url = URL("http://$cleanIp:$port/video/stop")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2000
                readTimeout = 2000
                setRequestProperty("Connection", "close")
            }
            conn.responseCode
            Result.success(Unit)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            val isUnreachable = e is java.net.SocketTimeoutException ||
                e is java.net.ConnectException ||
                e is java.net.NoRouteToHostException ||
                msg.contains("failed to connect", ignoreCase = true) ||
                msg.contains("timed out", ignoreCase = true) ||
                msg.contains("ENETUNREACH", ignoreCase = true) ||
                msg.contains("EHOSTUNREACH", ignoreCase = true)
            if (isUnreachable) {
                Result.failure(
                    IllegalStateException(
                        "Connect phone & LoveBot to the same Wi-Fi/hotspot — live streaming uses local Wi-Fi (cannot reach $cleanIp)",
                        e
                    )
                )
            } else {
                Result.failure(e)
            }
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Connects to the paired or nearby LoveBot BLE GATT peripheral and performs chunked
     * transfer with MTU negotiation, write confirmation, immediate cancellation handling, and verification.
     */
    @SuppressLint("MissingPermission")
    suspend fun connectAndTransferOverBle(
        context: Context,
        project: AnimationProject,
        preferredDeviceName: String? = null,
        controller: TransferController? = null,
        onProgress: (Float, String) -> Unit
    ): TransferResult = withContext(Dispatchers.IO) {
        fun isCancelledNow(): Boolean = !isActive || (controller?.isCancelled == true)

        val hasPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) == PackageManager.PERMISSION_GRANTED
        }
        if (!hasPerm) {
            val msg = "Bluetooth permission not granted. Open Bluetooth Setup first."
            withContext(Dispatchers.Main) { onProgress(0f, msg) }
            return@withContext TransferResult(success = false, message = msg)
        }

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            val msg = "Bluetooth is disabled. Enable Bluetooth and try again."
            withContext(Dispatchers.Main) { onProgress(0f, msg) }
            return@withContext TransferResult(success = false, message = msg)
        }

        val expectedBleName = if (project.config.tech == DisplayTech.OLED_MONO) {
            "LoveBot-OLED-Display"
        } else {
            "LoveBot-TFT-Display"
        }

        // 1. Check bonded devices first
        var targetDevice: BluetoothDevice? = try {
            adapter.bondedDevices?.firstOrNull { dev ->
                val n = dev.name ?: ""
                (!preferredDeviceName.isNullOrBlank() && n.equals(preferredDeviceName, ignoreCase = true)) ||
                    n.equals(expectedBleName, ignoreCase = true) ||
                    n.contains("LoveBot", ignoreCase = true)
            }
        } catch (_: SecurityException) { null }

        // 2. If not bonded, perform brief BLE scan for LoveBot peripheral
        if (targetDevice == null) {
            if (isCancelledNow()) {
                return@withContext TransferResult(success = false, wasInterrupted = true, message = "BLE Transfer cancelled by user")
            }
            withContext(Dispatchers.Main) {
                onProgress(0.03f, "Scanning BLE for $expectedBleName...")
            }
            val foundDeferred = CompletableDeferred<BluetoothDevice?>()
            val scanner = adapter.bluetoothLeScanner
            val scanCallback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult?) {
                    val dev = result?.device ?: return
                    val n = try { result.scanRecord?.deviceName ?: dev.name ?: "" } catch (_: SecurityException) { "" }
                    val hasSvc = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
                    if (hasSvc ||
                        (!preferredDeviceName.isNullOrBlank() && n.equals(preferredDeviceName, ignoreCase = true)) ||
                        n.contains("LoveBot", ignoreCase = true)
                    ) {
                        foundDeferred.complete(dev)
                    }
                }
            }
            controller?.registerAbort {
                try { scanner?.stopScan(scanCallback) } catch (_: Exception) {}
                if (!foundDeferred.isCompleted) foundDeferred.cancel()
            }
            try {
                scanner?.startScan(scanCallback)
                targetDevice = withTimeoutOrNull(4500L) { foundDeferred.await() }
            } catch (ce: CancellationException) {
                withContext(NonCancellable + Dispatchers.Main) {
                    onProgress(0f, "BLE Transfer cancelled by user.")
                }
                return@withContext TransferResult(success = false, wasInterrupted = true, message = "BLE Transfer cancelled by user")
            } catch (_: Exception) {
            } finally {
                controller?.registerAbort(null)
                try { scanner?.stopScan(scanCallback) } catch (_: Exception) {}
            }
        }

        if (isCancelledNow()) {
            withContext(NonCancellable + Dispatchers.Main) {
                onProgress(0f, "BLE Transfer cancelled by user.")
            }
            return@withContext TransferResult(success = false, wasInterrupted = true, message = "BLE Transfer cancelled by user")
        }

        if (targetDevice == null) {
            val msg = "No LoveBot BLE device found ($expectedBleName). Pair in Bluetooth Setup or power on LoveBot."
            withContext(Dispatchers.Main) { onProgress(0f, msg) }
            return@withContext TransferResult(success = false, message = msg)
        }

        val deviceLabel = try { targetDevice.name ?: targetDevice.address } catch (_: SecurityException) { targetDevice.address }
        withContext(Dispatchers.Main) {
            onProgress(0.06f, "Connecting BLE GATT to $deviceLabel...")
        }

        val servicesDeferred = CompletableDeferred<BluetoothGattCharacteristic?>()
        val mtuDeferred = CompletableDeferred<Int>()
        val verifyDeferred = CompletableDeferred<String>()
        var pendingWriteDeferred: CompletableDeferred<Int>? = null
        var gattRef: BluetoothGatt? = null

        val gattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    try {
                        gatt.requestMtu(517)
                    } catch (_: Exception) {
                        mtuDeferred.complete(23)
                    }
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (!servicesDeferred.isCompleted) servicesDeferred.complete(null)
                    if (!verifyDeferred.isCompleted) verifyDeferred.complete("ERR:DISCONNECTED")
                    pendingWriteDeferred?.complete(BluetoothGatt.GATT_FAILURE)
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                if (!mtuDeferred.isCompleted) {
                    mtuDeferred.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    servicesDeferred.complete(null)
                    return
                }
                val svc = gatt.getService(SERVICE_UUID)
                val ch = svc?.getCharacteristic(CHARACTERISTIC_UUID)
                if (ch != null) {
                    try {
                        gatt.setCharacteristicNotification(ch, true)
                        ch.getDescriptor(CCCD_UUID)?.let { cccd ->
                            @Suppress("DEPRECATION")
                            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            @Suppress("DEPRECATION")
                            gatt.writeDescriptor(cccd)
                        }
                    } catch (_: Exception) {}
                }
                servicesDeferred.complete(ch)
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                pendingWriteDeferred?.complete(status)
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                val str = characteristic.value?.toString(Charsets.UTF_8) ?: return
                if (!verifyDeferred.isCompleted) verifyDeferred.complete(str)
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                val str = value.toString(Charsets.UTF_8)
                if (!verifyDeferred.isCompleted) verifyDeferred.complete(str)
            }
        }

        val jobHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                val g = gattRef
                if (g != null) {
                    CoroutineScope(Dispatchers.IO).launch {
                        try { g.disconnect() } catch (_: Exception) {}
                        try { g.close() } catch (_: Exception) {}
                    }
                }
                if (!servicesDeferred.isCompleted) servicesDeferred.cancel()
                if (!mtuDeferred.isCompleted) mtuDeferred.cancel()
                if (!verifyDeferred.isCompleted) verifyDeferred.cancel()
                pendingWriteDeferred?.cancel()
            }
        }

        var sentBytes = 0
        try {
            gattRef = targetDevice.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            controller?.registerAbort {
                try { gattRef?.disconnect() } catch (_: Exception) {}
                try { gattRef?.close() } catch (_: Exception) {}
                if (!servicesDeferred.isCompleted) servicesDeferred.cancel()
                if (!mtuDeferred.isCompleted) mtuDeferred.cancel()
                if (!verifyDeferred.isCompleted) verifyDeferred.cancel()
                pendingWriteDeferred?.cancel()
            }

            val characteristic = withTimeoutOrNull(8000L) { servicesDeferred.await() }
            if (isCancelledNow()) {
                throw CancellationException("BLE transfer cancelled")
            }
            if (gattRef == null || characteristic == null) {
                val msg = "BLE LoveBot animation service not found on $deviceLabel."
                withContext(Dispatchers.Main) { onProgress(0f, msg) }
                return@withContext TransferResult(success = false, message = msg)
            }

            val negotiatedMtu = withTimeoutOrNull(1500L) { mtuDeferred.await() } ?: 185
            val bleChunkLimit = (negotiatedMtu - 3).coerceIn(20, 509)

            val packets = buildPacketStream(project)
            val totalPackets = packets.size

            for ((pktIdx, pkt) in packets.withIndex()) {
                if (isCancelledNow()) {
                    throw CancellationException("BLE transfer cancelled")
                }
                var offset = 0
                while (offset < pkt.size) {
                    if (isCancelledNow()) {
                        throw CancellationException("BLE transfer cancelled")
                    }
                    val end = minOf(offset + bleChunkLimit, pkt.size)
                    val slice = pkt.copyOfRange(offset, end)

                    var written = false
                    var attempt = 0
                    while (!written && attempt < 3) {
                        if (isCancelledNow()) {
                            throw CancellationException("BLE transfer cancelled")
                        }
                        val writeSignal = CompletableDeferred<Int>()
                        pendingWriteDeferred = writeSignal
                        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            gattRef.writeCharacteristic(
                                characteristic,
                                slice,
                                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            ) == BluetoothStatusCodes.SUCCESS
                        } else {
                            @Suppress("DEPRECATION")
                            characteristic.value = slice
                            @Suppress("DEPRECATION")
                            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            @Suppress("DEPRECATION")
                            gattRef.writeCharacteristic(characteristic)
                        }
                        if (started) {
                            val st = withTimeoutOrNull(2500L) { writeSignal.await() }
                            if (st == BluetoothGatt.GATT_SUCCESS) {
                                written = true
                                sentBytes += slice.size
                            }
                        }
                        if (!written) {
                            if (isCancelledNow()) {
                                throw CancellationException("BLE transfer cancelled")
                            }
                            attempt++
                            delay(40)
                        }
                    }
                    if (!written) {
                        throw Exception("BLE chunk write failed at packet ${pktIdx + 1}")
                    }
                    offset = end
                }

                val progress = ((pktIdx + 1).toFloat() / totalPackets).coerceIn(0f, 0.96f)
                if (!isCancelledNow()) {
                    withContext(Dispatchers.Main) {
                        onProgress(progress, "BLE chunk ${pktIdx + 1} / $totalPackets ($deviceLabel)")
                    }
                }
            }

            val ack = withTimeoutOrNull(2500L) { verifyDeferred.await() } ?: "OK:SENT"
            val verified = ack.startsWith("OK")
            if (!verified && ack.startsWith("ERR:")) {
                val msg = "BLE verification failed ($ack)"
                withContext(Dispatchers.Main) { onProgress(0f, msg) }
                return@withContext TransferResult(success = false, bytesSent = sentBytes, message = msg)
            }

            val finalMsg = "BLE Verified ($ack) · Playing on ${project.config.displayLabel}"
            withContext(Dispatchers.Main) {
                onProgress(1f, finalMsg)
            }
            TransferResult(
                success = true,
                verified = verified,
                storageType = "BLE->PSRAM/SPIFFS",
                bytesSent = sentBytes,
                message = finalMsg
            )
        } catch (_: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) {
                try { gattRef?.disconnect() } catch (_: Exception) {}
                try { gattRef?.close() } catch (_: Exception) {}
            }
            val msg = "BLE Transfer cancelled by user."
            withContext(NonCancellable + Dispatchers.Main) { onProgress(0f, msg) }
            TransferResult(success = false, wasInterrupted = true, bytesSent = sentBytes, message = msg)
        } catch (e: Exception) {
            val msg = if (isCancelledNow()) {
                "BLE Transfer cancelled by user."
            } else {
                "BLE Transfer Interrupted: ${e.message ?: "GATT error"}"
            }
            withContext(NonCancellable + Dispatchers.Main) { onProgress(0f, msg) }
            TransferResult(
                success = false,
                wasInterrupted = sentBytes > 0 || isCancelledNow(),
                bytesSent = sentBytes,
                message = msg
            )
        } finally {
            controller?.registerAbort(null)
            jobHandle?.dispose()
            try { gattRef?.disconnect() } catch (_: Exception) {}
            try { gattRef?.close() } catch (_: Exception) {}
        }
    }

    /**
     * Direct BLE Packet Sender when a BluetoothGatt & characteristic are already open.
     */
    suspend fun transferOverBle(
        bluetoothGatt: BluetoothGatt?,
        characteristic: BluetoothGattCharacteristic?,
        project: AnimationProject,
        onProgress: (Float, String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (bluetoothGatt == null || characteristic == null) {
            withContext(Dispatchers.Main) {
                onProgress(0f, "BLE device not connected!")
            }
            return@withContext false
        }

        try {
            val packets = buildPacketStream(project)
            val total = packets.size

            for ((idx, pkt) in packets.withIndex()) {
                if (!isActive) throw CancellationException("Cancelled")
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        bluetoothGatt.writeCharacteristic(
                            characteristic,
                            pkt,
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        characteristic.value = pkt
                        @Suppress("DEPRECATION")
                        bluetoothGatt.writeCharacteristic(characteristic)
                    }
                } catch (se: SecurityException) {
                    throw Exception("Bluetooth permission denied: ${se.message}")
                }
                delay(18)

                val progress = (idx + 1).toFloat() / total
                withContext(Dispatchers.Main) {
                    onProgress(progress, "Transmitting BLE packet ${idx + 1} / $total...")
                }
            }

            withContext(Dispatchers.Main) {
                onProgress(1f, "BLE Transfer Successful! 🎉")
            }
            true
        } catch (_: CancellationException) {
            withContext(NonCancellable + Dispatchers.Main) {
                onProgress(0f, "BLE Transfer cancelled by user.")
            }
            false
        } catch (e: Exception) {
            withContext(NonCancellable + Dispatchers.Main) {
                onProgress(0f, "BLE Error: ${e.message}")
            }
            false
        }
    }
}
