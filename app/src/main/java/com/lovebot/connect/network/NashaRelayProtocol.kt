package com.lovebot.connect.network

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Shared Nasha Remote Relay Protocol (v1) — Kotlin implementation.
 * Matches nasha-relay/src/protocol.ts and firmware/nasha_idf/main/protocol.cpp bit-for-bit.
 *
 * Binary Audio Frame Header (24 bytes, Little-Endian):
 *   0..3   : Magic "NSHR"
 *   4      : Version (1)
 *   5      : StreamType (1=MIC_UPLINK_16K, 2=TTS_DOWNLINK_24K, 3=SYNC, 4=STOP, 5=MUSIC_DOWNLINK_24K)
 *   6      : Channels (1=mono)
 *   7      : BitsPerSample (16=s16le)
 *   8..11  : SequenceNumber (uint32 LE)
 *   12..15 : SampleRateHz (uint32 LE, 16000 or 24000)
 *   16..19 : SessionHash (uint32 LE, FNV-1a 32-bit hash of sessionId)
 *   20..21 : PayloadBytes (uint16 LE)
 *   22..23 : Flags (uint16 LE, bit 0=non-silent, bit 1=end-of-utterance)
 *   24..   : Raw signed 16-bit LE PCM payload
 */
object NashaRelayProtocol {
    const val DEFAULT_RELAY_BASE_URL = "https://nasha-relay.navaneethakrishnan0307.workers.dev"
    const val DEFAULT_RELAY_HOST = "nasha-relay.navaneethakrishnan0307.workers.dev"

    const val PROTOCOL_VERSION = 1
    const val BINARY_HEADER_SIZE = 24
    private val MAGIC = byteArrayOf('N'.code.toByte(), 'S'.code.toByte(), 'H'.code.toByte(), 'R'.code.toByte())

    const val STREAM_MIC_UPLINK_16K = 1
    const val STREAM_TTS_DOWNLINK_24K = 2
    const val STREAM_SYNC = 3
    const val STREAM_STOP = 4
    const val STREAM_MUSIC_DOWNLINK_24K = 5

    const val FLAG_NON_SILENT = 0x0001
    const val FLAG_END_OF_UTTERANCE = 0x0002

    const val MIC_SAMPLE_RATE_HZ = 16000
    const val TTS_SAMPLE_RATE_HZ = 24000

    val ALLOWED_CONTROL_TYPES = setOf(
        "hello", "ready", "wake_detected", "audio_start", "audio_end",
        "thinking", "transcript", "tts_start", "tts_ready", "tts_end", "cancel",
        "ping", "pong", "error", "disconnect",
        "reminders_request", "reminders_sync", "reminder_upsert",
        "reminder_delete", "reminder_complete", "reminder_fired",
        "chat_history_request", "chat_history_sync", "chat_history_append",
        "chat_history_delete", "chat_history_clear",
        "device_status_request", "device_status", "device_command",
        "identity_sync", "notification_prefs_sync", "notification_alert",
        "wifi_provision", "wifi_status",
        "media_control", "display", "anim_control"
    )

    data class BinaryHeader(
        val version: Int,
        val streamType: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val sequenceNumber: Long,
        val sampleRateHz: Int,
        val sessionHash: Long,
        val payloadBytes: Int,
        val flags: Int
    )

    data class DecodedAudioFrame(
        val header: BinaryHeader,
        val pcmPayload: ByteArray
    )

    fun fnv1a32(input: String): Long {
        var hash = 0x811C9DC5L
        for (ch in input) {
            hash = hash xor (ch.code.toLong() and 0xFFL)
            hash = (hash * 0x01000193L) and 0xFFFFFFFFL
        }
        return hash
    }

    fun encodeBinaryFrame(
        streamType: Int,
        sequenceNumber: Long,
        sampleRateHz: Int,
        sessionId: String,
        payload: ByteArray,
        flags: Int = FLAG_NON_SILENT
    ): ByteArray {
        val buf = ByteBuffer.allocate(BINARY_HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(MAGIC)
        buf.put(PROTOCOL_VERSION.toByte())
        buf.put(streamType.toByte())
        buf.put(1.toByte())   // mono
        buf.put(16.toByte())  // signed 16-bit LE
        buf.putInt((sequenceNumber and 0xFFFFFFFFL).toInt())
        buf.putInt(sampleRateHz)
        buf.putInt((fnv1a32(sessionId) and 0xFFFFFFFFL).toInt())
        buf.putShort(payload.size.toShort())
        buf.putShort(flags.toShort())
        buf.put(payload)
        return buf.array()
    }

    fun decodeBinaryFrame(data: ByteArray): DecodedAudioFrame? {
        if (data.size < BINARY_HEADER_SIZE) return null
        if (data[0] != MAGIC[0] || data[1] != MAGIC[1] || data[2] != MAGIC[2] || data[3] != MAGIC[3]) {
            return null
        }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(4)
        val version = buf.get().toInt() and 0xFF
        val streamType = buf.get().toInt() and 0xFF
        val channels = buf.get().toInt() and 0xFF
        val bitsPerSample = buf.get().toInt() and 0xFF
        val seq = buf.int.toLong() and 0xFFFFFFFFL
        val sampleRate = buf.int
        val sessionHash = buf.int.toLong() and 0xFFFFFFFFL
        val payloadBytes = buf.short.toInt() and 0xFFFF
        val flags = buf.short.toInt() and 0xFFFF

        if (version != PROTOCOL_VERSION || channels != 1 || bitsPerSample != 16) return null
        if (BINARY_HEADER_SIZE + payloadBytes != data.size) return null

        val pcm = data.copyOfRange(BINARY_HEADER_SIZE, data.size)
        return DecodedAudioFrame(
            header = BinaryHeader(
                version = version,
                streamType = streamType,
                channels = channels,
                bitsPerSample = bitsPerSample,
                sequenceNumber = seq,
                sampleRateHz = sampleRate,
                sessionHash = sessionHash,
                payloadBytes = payloadBytes,
                flags = flags
            ),
            pcmPayload = pcm
        )
    }

    private fun toJsonValue(value: Any): Any = when (value) {
        is Map<*, *> -> JSONObject().apply {
            for ((mk, mv) in value) {
                if (mk != null && mv != null) put(mk.toString(), toJsonValue(mv))
            }
        }
        is Collection<*> -> org.json.JSONArray().apply {
            for (item in value) {
                if (item != null) put(toJsonValue(item))
            }
        }
        else -> value
    }

    fun buildControlJson(
        type: String,
        sessionId: String? = null,
        extras: Map<String, Any?> = emptyMap()
    ): String {
        val obj = JSONObject()
        obj.put("type", type)
        obj.put("ts", System.currentTimeMillis())
        if (!sessionId.isNullOrBlank()) {
            obj.put("sessionId", sessionId)
        }
        for ((k, v) in extras) {
            if (v != null) obj.put(k, toJsonValue(v))
        }
        return obj.toString()
    }
}
