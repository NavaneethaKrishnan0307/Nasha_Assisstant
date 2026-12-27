package com.lovebot.connect.audio

import com.lovebot.connect.network.NashaRelayProtocol
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages bounded audio buffers for:
 *  - Incoming 16 kHz mono signed 16-bit LE mic uplink frames from ESP32-S3 -> RIFF/WAV
 *  - Outgoing 24 kHz mono signed 16-bit LE Kokoro PCM downlink frames -> NSHR packets
 */
class AudioStreamManager {
    private val uplinkLock = Any()
    private val uplinkBuf = ByteArrayOutputStream(32768)
    private var activeUplinkSessionId: String = ""
    private val downlinkSeq = AtomicLong(1L)

    fun startUplinkSession(sessionId: String) {
        synchronized(uplinkLock) {
            activeUplinkSessionId = sessionId
            uplinkBuf.reset()
        }
    }

    fun appendUplinkFrame(frame: NashaRelayProtocol.DecodedAudioFrame) {
        if (frame.header.streamType != NashaRelayProtocol.STREAM_MIC_UPLINK_16K) return
        synchronized(uplinkLock) {
            if (uplinkBuf.size() + frame.pcmPayload.size <= MAX_UPLINK_BYTES) {
                uplinkBuf.write(frame.pcmPayload)
            }
        }
    }

    fun finishUplinkToWav(): Pair<String, ByteArray> {
        val sessionId: String
        val pcm: ByteArray
        synchronized(uplinkLock) {
            sessionId = activeUplinkSessionId
            pcm = uplinkBuf.toByteArray()
            uplinkBuf.reset()
            activeUplinkSessionId = ""
        }
        return sessionId to wrapPcmAsWav(pcm, NashaRelayProtocol.MIC_SAMPLE_RATE_HZ)
    }

    fun clearUplink() {
        synchronized(uplinkLock) {
            uplinkBuf.reset()
            activeUplinkSessionId = ""
        }
    }

    /**
     * Streams a 24 kHz mono s16le PCM buffer in 160 ms (7680-byte) single-frame NSHR packets.
     * 7680 + 24 = 7704 bytes fits inside a single 8192-byte WebSocket/TLS frame (ZERO fragmentation).
     * 45 ms pacing = ~22 pkt/s (3.5x real-time) -> ZERO relay rate-limit drops!
     */
    suspend fun streamDownlinkPcm24k(
        sessionId: String,
        pcm24kLe: ByteArray,
        isLastChunkOfUtterance: Boolean,
        sendBinary: (ByteArray) -> Boolean
    ) {
        val packetBytes = 7680 // 160 ms @ 24 kHz mono s16le (even, single WS/TLS frame)
        var offset = 0
        val totalBytes = pcm24kLe.size and 1.inv()
        while (offset < totalBytes) {
            val end = minOf(offset + packetBytes, totalBytes) and 1.inv()
            if (end <= offset) break
            val slice = pcm24kLe.copyOfRange(offset, end)
            val isVeryLast = isLastChunkOfUtterance && (end >= totalBytes)
            val flags = NashaRelayProtocol.FLAG_NON_SILENT or
                (if (isVeryLast) NashaRelayProtocol.FLAG_END_OF_UTTERANCE else 0)
            val frame = NashaRelayProtocol.encodeBinaryFrame(
                streamType = NashaRelayProtocol.STREAM_TTS_DOWNLINK_24K,
                sequenceNumber = downlinkSeq.getAndIncrement(),
                sampleRateHz = NashaRelayProtocol.TTS_SAMPLE_RATE_HZ,
                sessionId = sessionId,
                payload = slice,
                flags = flags
            )
            sendBinary(frame)
            offset = end
            if (offset < totalBytes) delay(45L)
        }
    }

    private fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        val byteRate = sampleRate * 2
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(1) // mono
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(2) // block align
        header.putShort(16) // bits per sample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)
        val out = ByteArray(44 + pcm.size)
        System.arraycopy(header.array(), 0, out, 0, 44)
        System.arraycopy(pcm, 0, out, 44, pcm.size)
        return out
    }

    companion object {
        // Bounded 8-second cap @ 16 kHz mono s16le (256 KB)
        private const val MAX_UPLINK_BYTES = 16000 * 2 * 8
    }
}
