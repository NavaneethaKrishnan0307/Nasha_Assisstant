package com.lovebot.connect.studio.engine

import android.bluetooth.*
import android.content.Context
import com.lovebot.connect.studio.model.AnimationProject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32

object TransferProtocol {

    // Magic headers for packet validation
    val MAGIC_START = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte()) // LBST
    val MAGIC_CHUNK = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'D'.code.toByte(), 'T'.code.toByte()) // LBDT
    val MAGIC_END   = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'E'.code.toByte(), 'D'.code.toByte()) // LBED

    const val CHUNK_PAYLOAD_SIZE = 512 // 512 bytes payload per packet for reliable Wi-Fi/TCP/BLE

    data class TransferState(
        val isTransferring: Boolean = false,
        val progress: Float = 0f,
        val statusMessage: String = "",
        val isSuccess: Boolean = false,
        val errorMessage: String? = null
    )

    /**
     * Builds packetized byte stream for an animation.
     */
    fun buildPacketStream(project: AnimationProject): List<ByteArray> {
        val width = project.config.width
        val height = project.config.height
        val fps = project.config.fps
        val frameCount = project.frames.size
        val totalBytes = width * height * 2L * frameCount

        // Concatenate all RGB565 frames
        val allFrameBytes = ArrayList<Byte>((totalBytes).toInt())
        for (f in project.frames) {
            val fBytes = Rgb565Engine.pixelsToRgb565ByteArray(f.pixels, width, height)
            for (b in fBytes) allFrameBytes.add(b)
        }

        val totalRawArray = allFrameBytes.toByteArray()
        val overallCrc = CRC32()
        overallCrc.update(totalRawArray)
        val crcVal = overallCrc.value

        val chunks = totalRawArray.asList().chunked(CHUNK_PAYLOAD_SIZE)
        val totalChunks = chunks.size
        val packets = mutableListOf<ByteArray>()

        // 1. START PACKET (24 bytes)
        val startBuf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        startBuf.put(MAGIC_START)
        startBuf.putShort(width.toShort())
        startBuf.putShort(height.toShort())
        startBuf.put(fps.toByte())
        startBuf.putShort(frameCount.toShort())
        startBuf.putInt(totalBytes.toInt())
        startBuf.putInt(crcVal.toInt())
        startBuf.putShort(totalChunks.toShort())
        startBuf.put(byteArrayOf(0, 0, 0)) // padding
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
     * Sends animation packets to ESP32-S3 over local Wi-Fi (HTTP / TCP Socket).
     */
    suspend fun transferOverWifi(
        espIp: String,
        port: Int = 80,
        project: AnimationProject,
        onProgress: (Float, String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            onProgress(0.05f, "Connecting to LoveBot at $espIp...")
            val packets = buildPacketStream(project)
            val totalPackets = packets.size

            // Try standard HTTP POST /upload endpoint
            val cleanIp = espIp.trim().removePrefix("http://").removeSuffix("/")
            val url = URL("http://$cleanIp:$port/upload")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 10000
                setRequestProperty("Content-Type", "application/octet-stream")
                setFixedLengthStreamingMode(packets.sumOf { it.size })
            }

            conn.outputStream.use { os ->
                for ((idx, pkt) in packets.withIndex()) {
                    var retryCount = 0
                    var packetSent = false
                    while (!packetSent && retryCount < 3) {
                        try {
                            os.write(pkt)
                            os.flush()
                            packetSent = true
                        } catch (e: Exception) {
                            retryCount++
                            if (retryCount >= 3) throw e
                            delay(50)
                        }
                    }
                    val progress = (idx + 1).toFloat() / totalPackets
                    withContext(Dispatchers.Main) {
                        onProgress(progress, "Streaming packet ${idx + 1} / $totalPackets...")
                    }
                }
            }

            val responseCode = conn.responseCode
            if (responseCode in 200..299) {
                withContext(Dispatchers.Main) {
                    onProgress(1f, "Transfer Complete! LoveBot is rendering...")
                }
                true
            } else {
                throw Exception("ESP32 HTTP response: $responseCode")
            }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                onProgress(0f, "Wi-Fi Transfer Failed: ${e.message}")
            }
            false
        }
    }

    /**
     * BLE Packet Sender.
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
                try {
                    characteristic.value = pkt
                    bluetoothGatt.writeCharacteristic(characteristic)
                } catch (se: SecurityException) {
                    throw Exception("Bluetooth permission denied: ${se.message}")
                }
                delay(15) // throttle for BLE buffer

                val progress = (idx + 1).toFloat() / total
                withContext(Dispatchers.Main) {
                    onProgress(progress, "Transmitting BLE packet ${idx + 1} / $total...")
                }
            }

            withContext(Dispatchers.Main) {
                onProgress(1f, "BLE Transfer Successful! 🎉")
            }
            true
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                onProgress(0f, "BLE Error: ${e.message}")
            }
            false
        }
    }
}
