package com.lovebot.connect.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import kotlin.concurrent.withLock
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Binary PCM Wi-Fi packet format and pure-Kotlin DSP/buffering utilities for
 * universal Android audio streaming to the LoveBot ESP32-S3 over Wi-Fi UDP.
 *
 * Packet layout (Little-Endian, 28-byte header + PCM payload):
 *  0..3   : Magic "LBAU"
 *  4      : Protocol version (1)
 *  5      : Flags (bit 0 = non-silent audio, bit 1 = sync/reset marker)
 *  6      : Codec (0 = PCM signed 16-bit LE)
 *  7      : Channels (1 = mono, 2 = stereo)
 *  8..11  : Sample rate Hz (uint32)
 *  12..15 : Sequence number (uint32)
 *  16..19 : Capture timestamp ms (uint32)
 *  20..21 : Payload size in bytes (uint16)
 *  22..23 : Reserved (0)
 *  24..27 : CRC32 over bytes [0..23] + payload
 *  28..   : PCM payload bytes
 */
object AudioStreamProtocol {

    val MAGIC = byteArrayOf(
        'L'.code.toByte(),
        'B'.code.toByte(),
        'A'.code.toByte(),
        'U'.code.toByte()
    )

    const val VERSION: Byte = 1
    const val CODEC_PCM_S16LE: Byte = 0
    const val HEADER_SIZE = 28

    const val FLAG_NON_SILENT: Int = 0x01
    const val FLAG_SYNC_MARKER: Int = 0x02

    const val DEFAULT_HTTP_PORT = 80
    const val DEFAULT_UDP_PORT = 8888
    const val DEFAULT_STREAM_SAMPLE_RATE = 48000
    const val DEFAULT_STREAM_CHANNELS = 1
    const val DEFAULT_BITS_PER_SAMPLE = 16
    const val DEFAULT_CHUNK_MS = 20

    // Cloudflare Internet Audio Relay ("LBRA") constants — 48 kHz 16-bit mono PCM, 100–200 ms packets
    val RELAY_MAGIC = byteArrayOf(
        'L'.code.toByte(),
        'B'.code.toByte(),
        'R'.code.toByte(),
        'A'.code.toByte()
    )
    const val RELAY_VERSION: Int = 1
    const val RELAY_HEADER_SIZE: Int = 24
    const val RELAY_CODEC_PCM_S16LE: Int = 0
    const val RELAY_CODEC_IMA_ADPCM: Int = 1
    const val RELAY_FLAG_NON_SILENT: Int = 0x01
    const val RELAY_FLAG_SYNC: Int = 0x02

    const val RELAY_TYPE_AUDIO_PCM: Int = 1
    const val RELAY_TYPE_SILENCE_FRAME: Int = 2
    const val RELAY_TYPE_STREAM_SYNC: Int = 3
    const val RELAY_TYPE_STREAM_STOP: Int = 4

    // 16 kHz mono 16-bit PCM + 4:1 IMA-ADPCM = ~64 kbps on the wire (headroom even on 85 kbps mobile hotspots!)
    // Upsampled cleanly 16 kHz -> 24 kHz on ESP32-S3 MAX98357A speaker; allowed by Worker (16000..48000 Hz).
    const val DEFAULT_RELAY_SAMPLE_RATE = 16000
    const val DEFAULT_RELAY_CHANNELS = 1
    const val DEFAULT_RELAY_BITS_PER_SAMPLE = 16
    const val DEFAULT_RELAY_PACKET_MS = 200
    const val MIN_RELAY_PACKET_MS = 100
    const val MAX_RELAY_PACKET_MS = 200
    const val MAX_RELAY_PACKET_BYTES = 32768

    const val SILENCE_THRESHOLD_DBFS = -78.0

    data class ParsedRelayPacket(
        val version: Int,
        val packetType: Int,
        val channels: Int,
        val bitDepth: Int,
        val sequenceNumber: Long,
        val sampleRateHz: Int,
        val timestampMs: Long,
        val codec: Int,
        val flags: Int,
        val payload: ByteArray
    ) {
        val isNonSilent: Boolean get() = (flags and RELAY_FLAG_NON_SILENT) != 0
        val isSync: Boolean get() = (flags and RELAY_FLAG_SYNC) != 0 || packetType == RELAY_TYPE_STREAM_SYNC

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ParsedRelayPacket) return false
            return version == other.version &&
                packetType == other.packetType &&
                channels == other.channels &&
                bitDepth == other.bitDepth &&
                sequenceNumber == other.sequenceNumber &&
                sampleRateHz == other.sampleRateHz &&
                timestampMs == other.timestampMs &&
                codec == other.codec &&
                flags == other.flags &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = version
            result = 31 * result + packetType
            result = 31 * result + channels
            result = 31 * result + bitDepth
            result = 31 * result + sequenceNumber.hashCode()
            result = 31 * result + sampleRateHz
            result = 31 * result + timestampMs.hashCode()
            result = 31 * result + codec
            result = 31 * result + flags
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    data class ParsedAudioPacket(
        val version: Int,
        val flags: Int,
        val codec: Int,
        val channels: Int,
        val sampleRateHz: Int,
        val sequenceNumber: Long,
        val timestampMs: Long,
        val payload: ByteArray,
        val crc32: Long
    ) {
        val isNonSilent: Boolean get() = (flags and FLAG_NON_SILENT) != 0
        val isSyncMarker: Boolean get() = (flags and FLAG_SYNC_MARKER) != 0

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ParsedAudioPacket) return false
            return version == other.version &&
                flags == other.flags &&
                codec == other.codec &&
                channels == other.channels &&
                sampleRateHz == other.sampleRateHz &&
                sequenceNumber == other.sequenceNumber &&
                timestampMs == other.timestampMs &&
                crc32 == other.crc32 &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = version
            result = 31 * result + flags
            result = 31 * result + codec
            result = 31 * result + channels
            result = 31 * result + sampleRateHz
            result = 31 * result + sequenceNumber.hashCode()
            result = 31 * result + timestampMs.hashCode()
            result = 31 * result + payload.contentHashCode()
            result = 31 * result + crc32.hashCode()
            return result
        }
    }

    data class PcmChunk(
        val pcmBytes: ByteArray,
        val sampleRateHz: Int,
        val channels: Int,
        val timestampMs: Long,
        val isSilent: Boolean,
        val isSyncMarker: Boolean = false
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PcmChunk) return false
            return sampleRateHz == other.sampleRateHz &&
                channels == other.channels &&
                timestampMs == other.timestampMs &&
                isSilent == other.isSilent &&
                isSyncMarker == other.isSyncMarker &&
                pcmBytes.contentEquals(other.pcmBytes)
        }

        override fun hashCode(): Int {
            var result = pcmBytes.contentHashCode()
            result = 31 * result + sampleRateHz
            result = 31 * result + channels
            result = 31 * result + timestampMs.hashCode()
            result = 31 * result + isSilent.hashCode()
            result = 31 * result + isSyncMarker.hashCode()
            return result
        }
    }

    /**
     * Thread-safe bounded ring queue for low-latency PCM buffering.
     * Drops the oldest stale packet on overflow so real-time audio stays synchronized.
     */
    class BufferedAudioQueue(
        val capacityChunks: Int = 16
    ) {
        private val lock = ReentrantLock()
        private val notEmpty = lock.newCondition()
        private val queue = ArrayDeque<PcmChunk>(capacityChunks)
        private var totalDropped: Long = 0L

        fun offer(chunk: PcmChunk) {
            lock.withLock {
                if (queue.size >= capacityChunks) {
                    queue.removeFirstOrNull()
                    totalDropped++
                }
                queue.addLast(chunk)
                notEmpty.signalAll()
            }
        }

        fun poll(timeoutMs: Long = 50L): PcmChunk? {
            lock.withLock {
                if (queue.isEmpty() && timeoutMs > 0L) {
                    try {
                        notEmpty.await(timeoutMs, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
                return queue.removeFirstOrNull()
            }
        }

        fun clear() {
            lock.withLock {
                queue.clear()
                notEmpty.signalAll()
            }
        }

        fun size(): Int = lock.withLock { queue.size }

        fun droppedCount(): Long = lock.withLock { totalDropped }

        fun fillPercent(): Int = lock.withLock {
            if (capacityChunks <= 0) 0 else ((queue.size * 100) / capacityChunks).coerceIn(0, 100)
        }
    }

    fun buildAudioPacket(
        sequenceNumber: Long,
        timestampMs: Long,
        sampleRateHz: Int,
        channels: Int,
        pcmPayload: ByteArray,
        isSilent: Boolean,
        isSyncMarker: Boolean = false
    ): ByteArray {
        val payloadLen = pcmPayload.size.coerceAtMost(65535)
        var flags = 0
        if (!isSilent) flags = flags or FLAG_NON_SILENT
        if (isSyncMarker) flags = flags or FLAG_SYNC_MARKER

        val packet = ByteArray(HEADER_SIZE + payloadLen)
        val buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(MAGIC)
        buf.put(VERSION)
        buf.put(flags.toByte())
        buf.put(CODEC_PCM_S16LE)
        buf.put(channels.coerceIn(1, 2).toByte())
        buf.putInt(sampleRateHz)
        buf.putInt(sequenceNumber.toInt())
        buf.putInt(timestampMs.toInt())
        buf.putShort(payloadLen.toShort())
        buf.putShort(0.toShort())
        buf.putInt(0) // CRC placeholder at 24..27
        if (payloadLen > 0) {
            buf.put(pcmPayload, 0, payloadLen)
        }

        val crc = CRC32().apply {
            update(packet, 0, 24)
            if (payloadLen > 0) {
                update(packet, HEADER_SIZE, payloadLen)
            }
        }.value
        buf.putInt(24, crc.toInt())
        return packet
    }

    fun parseAndValidateAudioPacket(packet: ByteArray, length: Int = packet.size): ParsedAudioPacket? {
        if (length < HEADER_SIZE || length > packet.size) return null
        if (packet[0] != MAGIC[0] || packet[1] != MAGIC[1] || packet[2] != MAGIC[2] || packet[3] != MAGIC[3]) {
            return null
        }
        val buf = ByteBuffer.wrap(packet, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(4)
        val version = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF
        val codec = buf.get().toInt() and 0xFF
        val channels = buf.get().toInt() and 0xFF
        val sampleRateHz = buf.int
        val seq = buf.int.toLong() and 0xFFFFFFFFL
        val ts = buf.int.toLong() and 0xFFFFFFFFL
        val payloadLen = buf.short.toInt() and 0xFFFF
        buf.short // reserved
        val expectedCrc = buf.int.toLong() and 0xFFFFFFFFL

        if (HEADER_SIZE + payloadLen > length) return null

        val actualCrc = CRC32().apply {
            update(packet, 0, 24)
            if (payloadLen > 0) {
                update(packet, HEADER_SIZE, payloadLen)
            }
        }.value
        if (actualCrc != expectedCrc) return null

        val payload = packet.copyOfRange(HEADER_SIZE, HEADER_SIZE + payloadLen)
        return ParsedAudioPacket(
            version = version,
            flags = flags,
            codec = codec,
            channels = channels,
            sampleRateHz = sampleRateHz,
            sequenceNumber = seq,
            timestampMs = ts,
            payload = payload,
            crc32 = expectedCrc
        )
    }

    /**
     * Cloudflare Internet Relay binary packet format ("LBRA", 24-byte LE header + PCM payload):
     *  0..3   : Magic "LBRA"
     *  4      : version (1)
     *  5      : packetType (1=AUDIO_PCM, 2=SILENCE_FRAME, 3=STREAM_SYNC, 4=STREAM_STOP)
     *  6      : channels (1=mono)
     *  7      : bitDepth (16)
     *  8..11  : sequenceNumber (uint32 LE)
     *  12..15 : sampleRate (uint32 LE)
     *  16..19 : timestampMs (uint32 LE)
     *  20..21 : payloadLength (uint16 LE)
     *  22     : codec (0 = uncompressed PCM_S16LE)
     *  23     : flags (bit 0 = non-silent, bit 1 = sync marker)
     *  24..   : raw PCM payload bytes
     */
    fun buildRelayPacket(
        sequenceNumber: Long,
        timestampMs: Long,
        sampleRateHz: Int = DEFAULT_RELAY_SAMPLE_RATE,
        channels: Int = DEFAULT_RELAY_CHANNELS,
        bitDepth: Int = DEFAULT_RELAY_BITS_PER_SAMPLE,
        pcmPayload: ByteArray,
        packetType: Int = RELAY_TYPE_AUDIO_PCM,
        codec: Int = RELAY_CODEC_PCM_S16LE,
        isSilent: Boolean = false,
        isSyncMarker: Boolean = false
    ): ByteArray {
        val maxPayload = MAX_RELAY_PACKET_BYTES - RELAY_HEADER_SIZE
        val payloadLen = pcmPayload.size.coerceAtMost(maxPayload)
        var flags = 0
        if (!isSilent) flags = flags or RELAY_FLAG_NON_SILENT
        if (isSyncMarker || packetType == RELAY_TYPE_STREAM_SYNC) flags = flags or RELAY_FLAG_SYNC

        val packet = ByteArray(RELAY_HEADER_SIZE + payloadLen)
        val buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(RELAY_MAGIC)
        buf.put(RELAY_VERSION.toByte())
        buf.put(packetType.toByte())
        buf.put(channels.coerceIn(1, 2).toByte())
        buf.put(bitDepth.toByte())
        buf.putInt(sequenceNumber.toInt())
        buf.putInt(sampleRateHz)
        buf.putInt(timestampMs.toInt())
        buf.putShort(payloadLen.toShort())
        buf.put(codec.toByte())
        buf.put(flags.toByte())
        if (payloadLen > 0) {
            buf.put(pcmPayload, 0, payloadLen)
        }
        return packet
    }

    fun parseAndValidateRelayPacket(packet: ByteArray, length: Int = packet.size): ParsedRelayPacket? {
        if (length < RELAY_HEADER_SIZE || length > packet.size || length > MAX_RELAY_PACKET_BYTES) {
            return null
        }
        if (packet[0] != RELAY_MAGIC[0] ||
            packet[1] != RELAY_MAGIC[1] ||
            packet[2] != RELAY_MAGIC[2] ||
            packet[3] != RELAY_MAGIC[3]
        ) {
            return null
        }
        val buf = ByteBuffer.wrap(packet, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(4)
        val version = buf.get().toInt() and 0xFF
        val packetType = buf.get().toInt() and 0xFF
        val channels = buf.get().toInt() and 0xFF
        val bitDepth = buf.get().toInt() and 0xFF
        val seq = buf.int.toLong() and 0xFFFFFFFFL
        val sampleRateHz = buf.int
        val ts = buf.int.toLong() and 0xFFFFFFFFL
        val payloadLen = buf.short.toInt() and 0xFFFF
        val codec = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF

        if (version != RELAY_VERSION || RELAY_HEADER_SIZE + payloadLen > length) {
            return null
        }

        val payload = packet.copyOfRange(RELAY_HEADER_SIZE, RELAY_HEADER_SIZE + payloadLen)
        return ParsedRelayPacket(
            version = version,
            packetType = packetType,
            channels = channels,
            bitDepth = bitDepth,
            sequenceNumber = seq,
            sampleRateHz = sampleRateHz,
            timestampMs = ts,
            codec = codec,
            flags = flags,
            payload = payload
        )
    }

    /**
     * Downmixes 16-bit LE stereo/mono PCM (non-clipping) and resamples cleanly to targetSampleRateHz Mono PCM16.
     */
    fun resamplePcm16ToMono(
        inputBytes: ByteArray,
        inputByteCount: Int = inputBytes.size,
        inputSampleRateHz: Int,
        inputChannels: Int,
        targetSampleRateHz: Int
    ): ByteArray {
        val validBytes = inputByteCount.coerceAtMost(inputBytes.size)
        val chCount = inputChannels.coerceAtLeast(1)
        val bytesPerFrame = chCount * 2
        val inFrameCount = validBytes / bytesPerFrame
        if (inFrameCount <= 0) return ByteArray(0)

        // Zero-resample fast path when capture is already mono at the target sample rate
        if (chCount == 1 && (targetSampleRateHz <= 0 || targetSampleRateHz == inputSampleRateHz)) {
            return inputBytes.copyOfRange(0, inFrameCount * 2)
        }

        val inBuf = ByteBuffer.wrap(inputBytes, 0, inFrameCount * bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)
        val monoIn = ShortArray(inFrameCount)
        if (chCount == 1) {
            for (i in 0 until inFrameCount) {
                monoIn[i] = inBuf.getShort(i * 2)
            }
        } else {
            for (i in 0 until inFrameCount) {
                var sum = 0
                val base = i * chCount
                for (c in 0 until chCount) {
                    sum += inBuf.getShort((base + c) * 2).toInt()
                }
                monoIn[i] = (sum / chCount)
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
        }

        val outSamples = if (targetSampleRateHz > 0 && inputSampleRateHz > 0 && targetSampleRateHz != inputSampleRateHz && inFrameCount > 1) {
            // Fast exact integer decimation for 48 kHz -> 16 kHz (3:1) and 48 kHz -> 24 kHz (2:1)
            // — zero floating-point math, zero drop-outs inside AudioRecord capture loop!
            if (inputSampleRateHz == 48000 && targetSampleRateHz == 16000) {
                val outLen = inFrameCount / 3
                ShortArray(outLen) { idx ->
                    val b = idx * 3
                    ((monoIn[b].toInt() + monoIn[b + 1].toInt() + monoIn[b + 2].toInt()) / 3).toShort()
                }
            } else if (inputSampleRateHz == 48000 && targetSampleRateHz == 24000) {
                val outLen = inFrameCount / 2
                ShortArray(outLen) { idx ->
                    val b = idx * 2
                    ((monoIn[b].toInt() + monoIn[b + 1].toInt()) / 2).toShort()
                }
            } else {
                val outLen = ((inFrameCount.toDouble() * targetSampleRateHz) / inputSampleRateHz)
                    .roundToInt()
                    .coerceAtLeast(1)
                ShortArray(outLen) { idx ->
                    val srcPos = if (outLen == 1) 0.0 else (idx.toDouble() * (inFrameCount - 1)) / (outLen - 1)
                    val i0 = srcPos.toInt().coerceIn(0, inFrameCount - 1)
                    val i1 = (i0 + 1).coerceIn(0, inFrameCount - 1)
                    val frac = srcPos - i0
                    val interpolated = monoIn[i0] + (monoIn[i1] - monoIn[i0]) * frac
                    interpolated.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
            }
        } else {
            monoIn
        }

        val outBuf = ByteBuffer.allocate(outSamples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in outSamples) {
            outBuf.putShort(s)
        }
        return outBuf.array()
    }

    private val IMA_INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    private val IMA_STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    /**
     * Self-contained 4:1 IMA-ADPCM encoder matching ESP32-S3 firmware (`ima_adpcm.h`):
     *   [0..1] predictor (int16 LE, exact first sample)
     *   [2]    stepIndex (uint8, 0..88)
     *   [3]    flags (bit 0 = 1 if trailing high nibble is padding)
     *   [4..]  packed 4-bit nibbles (low nibble first)
     * Cuts 24 kHz mono PCM from 384 kbps down to ~96 kbps with zero drift across dropped packets.
     */
    fun encodeImaAdpcm(pcmBytes: ByteArray, initialStepIndex: Int = 0): ByteArray {
        val sampleCount = pcmBytes.size / 2
        if (sampleCount <= 0) return ByteArray(0)
        val inBuf = ByteBuffer.wrap(pcmBytes, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        var predictor = inBuf.getShort(0).toInt()
        var stepIndex = initialStepIndex.coerceIn(0, 88)
        val remaining = sampleCount - 1
        val hasPad = (remaining and 1) != 0
        val dataBytes = (remaining + 1) / 2
        val out = ByteArray(4 + dataBytes)
        out[0] = (predictor and 0xFF).toByte()
        out[1] = ((predictor shr 8) and 0xFF).toByte()
        out[2] = stepIndex.toByte()
        out[3] = if (hasPad) 1 else 0

        for (i in 0 until remaining) {
            val sample = inBuf.getShort((i + 1) * 2).toInt()
            val step = IMA_STEP_TABLE[stepIndex]
            var diff = sample - predictor
            var nibble = 0
            if (diff < 0) {
                nibble = 8
                diff = -diff
            }
            var vpdiff = step shr 3
            if (diff >= step) {
                nibble = nibble or 4
                diff -= step
                vpdiff += step
            }
            val stepHalf = step shr 1
            if (diff >= stepHalf) {
                nibble = nibble or 2
                diff -= stepHalf
                vpdiff += stepHalf
            }
            val stepQuarter = step shr 2
            if (diff >= stepQuarter) {
                nibble = nibble or 1
                vpdiff += stepQuarter
            }
            if ((nibble and 8) != 0) predictor -= vpdiff else predictor += vpdiff
            if (predictor > 32767) predictor = 32767
            else if (predictor < -32768) predictor = -32768
            stepIndex += IMA_INDEX_TABLE[nibble]
            if (stepIndex < 0) stepIndex = 0
            else if (stepIndex > 88) stepIndex = 88

            val byteIdx = 4 + (i shr 1)
            if ((i and 1) == 0) {
                out[byteIdx] = (nibble and 0x0F).toByte()
            } else {
                out[byteIdx] = ((out[byteIdx].toInt() and 0x0F) or ((nibble and 0x0F) shl 4)).toByte()
            }
        }
        return out
    }

    /**
     * Self-contained 4:1 IMA-ADPCM decoder producing 16-bit LE mono PCM bytes.
     */
    fun decodeImaAdpcm(adpcmBytes: ByteArray): ByteArray {
        if (adpcmBytes.size < 4) return ByteArray(0)
        var predictor = ((adpcmBytes[0].toInt() and 0xFF) or (adpcmBytes[1].toInt() shl 8)).toShort().toInt()
        var stepIndex = (adpcmBytes[2].toInt() and 0xFF).coerceAtMost(88)
        val hasPad = (adpcmBytes[3].toInt() and 0x01) != 0
        val dataBytes = adpcmBytes.size - 4
        var totalNibbles = dataBytes * 2
        if (hasPad && totalNibbles > 0) totalNibbles -= 1
        val outBuf = ByteBuffer.allocate((1 + totalNibbles) * 2).order(ByteOrder.LITTLE_ENDIAN)
        outBuf.putShort(predictor.toShort())
        for (i in 0 until totalNibbles) {
            val b = adpcmBytes[4 + (i shr 1)].toInt() and 0xFF
            val nibble = if ((i and 1) != 0) (b ushr 4) and 0x0F else b and 0x0F
            val step = IMA_STEP_TABLE[stepIndex]
            var vpdiff = step shr 3
            if ((nibble and 4) != 0) vpdiff += step
            if ((nibble and 2) != 0) vpdiff += step shr 1
            if ((nibble and 1) != 0) vpdiff += step shr 2
            if ((nibble and 8) != 0) predictor -= vpdiff else predictor += vpdiff
            if (predictor > 32767) predictor = 32767
            else if (predictor < -32768) predictor = -32768
            stepIndex += IMA_INDEX_TABLE[nibble]
            if (stepIndex < 0) stepIndex = 0
            else if (stepIndex > 88) stepIndex = 88
            outBuf.putShort(predictor.toShort())
        }
        return outBuf.array()
    }

    /**
     * Computes RMS level in dBFS, normalized level [0..1], and silence detection.
     */
    data class AudioSignalStats(
        val rmsDbfs: Double,
        val normalizedLevel: Float,
        val isSilent: Boolean
    )

    fun analyzePcm16(
        pcmBytes: ByteArray,
        byteCount: Int = pcmBytes.size,
        silenceThresholdDbfs: Double = SILENCE_THRESHOLD_DBFS
    ): AudioSignalStats {
        val sampleCount = (byteCount.coerceAtMost(pcmBytes.size)) / 2
        if (sampleCount <= 0) return AudioSignalStats(-120.0, 0f, true)

        val buf = ByteBuffer.wrap(pcmBytes, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        for (i in 0 until sampleCount) {
            val s = buf.getShort(i * 2).toDouble() / 32768.0
            sumSq += s * s
        }
        val rms = sqrt(sumSq / sampleCount)
        val db = if (rms <= 1e-6) -120.0 else 20.0 * log10(rms)
        val norm = ((db + 60.0) / 60.0).toFloat().coerceIn(0f, 1f)
        return AudioSignalStats(
            rmsDbfs = db,
            normalizedLevel = norm,
            isSilent = db <= silenceThresholdDbfs
        )
    }
}
