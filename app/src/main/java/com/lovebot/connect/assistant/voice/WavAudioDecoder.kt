package com.lovebot.connect.assistant.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

data class DecodedWavAudio(
    val sampleRateHz: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val pcmBytes: ByteArray
) {
    val durationMillis: Long
        get() {
            val bytesPerSec = sampleRateHz * channels * (bitsPerSample / 8)
            return if (bytesPerSec > 0) (pcmBytes.size * 1000L) / bytesPerSec else 0L
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedWavAudio) return false
        return sampleRateHz == other.sampleRateHz &&
            channels == other.channels &&
            bitsPerSample == other.bitsPerSample &&
            pcmBytes.contentEquals(other.pcmBytes)
    }

    override fun hashCode(): Int {
        var result = sampleRateHz
        result = 31 * result + channels
        result = 31 * result + bitsPerSample
        result = 31 * result + pcmBytes.contentHashCode()
        return result
    }
}

object WavAudioDecoder {

    /**
     * Parses a RIFF/WAVE PCM byte array and extracts audio parameters + raw PCM payload.
     */
    fun parseWav(bytes: ByteArray): DecodedWavAudio {
        require(bytes.size >= 44) { "Invalid WAV data: shorter than 44-byte RIFF header." }
        val riff = String(bytes, 0, 4, Charsets.US_ASCII)
        val wave = String(bytes, 8, 4, Charsets.US_ASCII)
        require(riff == "RIFF" && wave == "WAVE") { "Unsupported audio container: expected RIFF/WAVE." }

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = 24000
        var channels = 1
        var bitsPerSample = 16
        var audioFormat = 1
        var foundFmt = false
        var pcmData: ByteArray? = null

        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(offset + 4)
            val payloadStart = offset + 8
            if (chunkSize < 0 || payloadStart + chunkSize > bytes.size) {
                if (chunkId == "data" && payloadStart < bytes.size) {
                    pcmData = bytes.copyOfRange(payloadStart, bytes.size)
                }
                break
            }
            when (chunkId) {
                "fmt " -> {
                    require(chunkSize >= 16) { "Malformed WAV fmt chunk." }
                    audioFormat = buf.getShort(payloadStart).toInt() and 0xFFFF
                    channels = buf.getShort(payloadStart + 2).toInt() and 0xFFFF
                    sampleRate = buf.getInt(payloadStart + 4)
                    bitsPerSample = buf.getShort(payloadStart + 14).toInt() and 0xFFFF
                    foundFmt = true
                }
                "data" -> {
                    pcmData = bytes.copyOfRange(payloadStart, payloadStart + chunkSize)
                }
            }
            // RIFF chunks are word-aligned (padded to even byte count)
            val paddedSize = chunkSize + (chunkSize and 1)
            offset = payloadStart + paddedSize
        }

        require(foundFmt) { "WAV missing fmt chunk." }
        require(audioFormat == 1) { "Unsupported WAV encoding ($audioFormat): expected uncompressed PCM." }
        val data = requireNotNull(pcmData) { "WAV missing data chunk." }
        return DecodedWavAudio(
            sampleRateHz = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            pcmBytes = data
        )
    }

    /**
     * Converts any 16-bit mono/stereo PCM into 16-bit mono PCM at targetSampleRateHz (for ESP32-S3).
     */
    fun toMono16BitPcm(audio: DecodedWavAudio, targetSampleRateHz: Int = 16000): DecodedWavAudio {
        require(audio.bitsPerSample == 16) { "Only 16-bit PCM resampling is supported." }
        val inBuf = ByteBuffer.wrap(audio.pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val totalSamples = audio.pcmBytes.size / 2
        val frameCount = totalSamples / audio.channels.coerceAtLeast(1)
        if (frameCount == 0) {
            return DecodedWavAudio(targetSampleRateHz, 1, 16, ByteArray(0))
        }

        val monoSamples = ShortArray(frameCount)
        if (audio.channels <= 1) {
            for (i in 0 until frameCount) {
                monoSamples[i] = inBuf.getShort(i * 2)
            }
        } else {
            for (i in 0 until frameCount) {
                var sum = 0
                for (ch in 0 until audio.channels) {
                    sum += inBuf.getShort((i * audio.channels + ch) * 2).toInt()
                }
                monoSamples[i] = (sum / audio.channels).toShort()
            }
        }

        val finalSamples = if (targetSampleRateHz > 0 && targetSampleRateHz != audio.sampleRateHz && monoSamples.size > 1) {
            val outLen = ((monoSamples.size.toDouble() * targetSampleRateHz) / audio.sampleRateHz).roundToInt().coerceAtLeast(1)
            ShortArray(outLen) { idx ->
                val srcPos = (idx.toDouble() * (monoSamples.size - 1)) / (outLen - 1).coerceAtLeast(1)
                val i0 = srcPos.toInt().coerceIn(0, monoSamples.size - 1)
                val i1 = (i0 + 1).coerceIn(0, monoSamples.size - 1)
                val frac = srcPos - i0
                val sample = monoSamples[i0] + (monoSamples[i1] - monoSamples[i0]) * frac
                sample.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        } else {
            monoSamples
        }

        val outBuf = ByteBuffer.allocate(finalSamples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in finalSamples) outBuf.putShort(s)

        return DecodedWavAudio(
            sampleRateHz = if (targetSampleRateHz > 0) targetSampleRateHz else audio.sampleRateHz,
            channels = 1,
            bitsPerSample = 16,
            pcmBytes = outBuf.array()
        )
    }

    /**
     * Wraps raw PCM bytes into a standard 44-byte RIFF/WAVE header.
     */
    fun wrapPcmAsWav(audio: DecodedWavAudio): ByteArray {
        val dataSize = audio.pcmBytes.size
        val byteRate = audio.sampleRateHz * audio.channels * (audio.bitsPerSample / 8)
        val blockAlign = audio.channels * (audio.bitsPerSample / 8)
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1.toShort()) // PCM format
        buf.putShort(audio.channels.toShort())
        buf.putInt(audio.sampleRateHz)
        buf.putInt(byteRate)
        buf.putShort(blockAlign.toShort())
        buf.putShort(audio.bitsPerSample.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        buf.put(audio.pcmBytes)
        return buf.array()
    }
}
