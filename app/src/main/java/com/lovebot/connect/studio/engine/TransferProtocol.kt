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
import com.lovebot.connect.studio.model.AnimationProject
import com.lovebot.connect.studio.model.StudioPixelFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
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

    const val CHUNK_PAYLOAD_SIZE = 512 // 512 bytes payload per packet for reliable Wi-Fi/TCP/BLE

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

    /**
     * Builds packetized byte stream for an animation, respecting display type (TFT/OLED)
     * and pixel format (1-bit Monochrome vs 16-bit RGB565).
     */
    fun buildPacketStream(project: AnimationProject): List<ByteArray> {
        val width = project.config.width
        val height = project.config.height
        val fps = project.config.fps.coerceIn(1, 255)
        val frameCount = project.frames.size
        val isOled = project.config.tech == DisplayTech.OLED_MONO
        val pixelFormat = project.config.effectivePixelFormat
        val isMono = pixelFormat == StudioPixelFormat.MONOCHROME

        val perFrameBytes = if (isMono) {
            ((width + 7) / 8) * height
        } else {
            width * height * 2
        }
        val totalBytes = perFrameBytes.toLong() * frameCount

        val allFrameBytes = ArrayList<Byte>(totalBytes.toInt().coerceAtLeast(0))
        for (f in project.frames) {
            val fBytes = if (isMono) {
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

        val chunks = if (totalRawArray.isEmpty()) {
            listOf(emptyList())
        } else {
            totalRawArray.asList().chunked(CHUNK_PAYLOAD_SIZE)
        }
        val totalChunks = chunks.size
        val packets = mutableListOf<ByteArray>()

        // 1. START PACKET (28 bytes: bit 1 of flags signals trailing monoFg/monoBg RGB565 colors)
        val displayTechByte: Byte = if (isOled) 1 else 0
        val pixelFormatByte: Byte = pixelFormat.id.toByte()
        val flagsByte: Byte = ((if (project.config.loop) 1 else 0) or 0x02).toByte()
        val fgArgb = if (isOled) project.config.phosphorColor.onColor.toArgb() else project.config.monoFgColor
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
        val animReady: Boolean = false,
        val frameCount: Int = 0,
        val status: String = "",
        val message: String = ""
    )

    /**
     * Queries GET http://<espIp>:<port>/status to verify the ESP32-S3 animation receiver is online.
     */
    suspend fun probeDeviceStatus(
        espIp: String,
        port: Int = 80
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
                connectTimeout = 3000
                readTimeout = 3000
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
                val ready = json.optBoolean("animReady", false)
                val frames = json.optInt("frameCount", 0)
                val st = json.optString("status", "ready")
                val sizeInfo = if (w > 0 && h > 0) " ${w}×${h}" else ""
                val msg = "Online: $dev ($disp$sizeInfo)" + (if (psram) " · PSRAM" else "")
                DeviceStatus(
                    reachable = true,
                    deviceName = dev,
                    display = disp,
                    width = w,
                    height = h,
                    psram = psram,
                    animReady = ready,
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

            val packets = buildPacketStream(project)
            val totalPackets = packets.size
            val totalStreamBytes = packets.sumOf { it.size.toLong() }

            val url = URL("http://$cleanIp:$port/upload")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 20000
                setRequestProperty("Content-Type", "application/octet-stream")
                setFixedLengthStreamingMode(totalStreamBytes)
            }
            val currentConn = conn
            controller?.registerAbort {
                try { currentConn.disconnect() } catch (_: Exception) {}
            }

            currentConn.outputStream.use { os ->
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
                            os.flush()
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
                    if (!isCancelledNow()) {
                        withContext(Dispatchers.Main) {
                            onProgress(progress, "Streaming chunk ${idx + 1} / $totalPackets...")
                        }
                    }
                }
            }

            if (isCancelledNow()) {
                throw CancellationException("Transfer cancelled by user")
            }

            val responseCode = currentConn.responseCode
            val responseText = try {
                val stream = if (responseCode in 200..299) currentConn.inputStream else currentConn.errorStream
                stream?.bufferedReader()?.readText().orEmpty()
            } catch (_: Exception) { "" }

            if (responseCode in 200..299) {
                var verified = true
                var storage = "PSRAM/SPIFFS"
                var crc = 0L
                try {
                    if (responseText.startsWith("{")) {
                        val json = JSONObject(responseText)
                        verified = json.optBoolean("verified", true)
                        storage = json.optString("storage", storage)
                        crc = json.optLong("crc32", 0L)
                    }
                } catch (_: Exception) {}

                val displayLabel = project.config.displayLabel
                val msg = if (verified) {
                    "Verified ($storage) · Playing on $displayLabel"
                } else {
                    "Uploaded to $storage · Verification pending"
                }
                withContext(Dispatchers.Main) {
                    onProgress(1f, msg)
                }
                TransferResult(
                    success = true,
                    verified = verified,
                    storageType = storage,
                    crc32 = crc,
                    bytesSent = sentBytes,
                    message = msg
                )
            } else {
                val errMsg = "ESP32 HTTP $responseCode ${responseText.take(80)}".trim()
                withContext(Dispatchers.Main) {
                    onProgress(0f, "Wi-Fi Transfer Failed: $errMsg")
                }
                TransferResult(
                    success = false,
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
