package com.lovebot.connect.notifications

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/**
 * Generates 24 kHz mono signed 16-bit LE PCM notification chimes whose exact
 * note recipes match `firmware/nasha_idf/main/audio_output.cpp` (`playChime`).
 *
 * This guarantees the phone and the ESP32-S3 MAX98357A speaker play the exact
 * same chime for every built-in LoveBot sound theme.
 */
object NotificationToneSynth {
    const val SAMPLE_RATE_HZ = 24_000

    data class Note(
        val freqHz: Float,
        val durationMs: Int,
        val gapAfterMs: Int,
        val amplitude: Float
    )

    val BUILT_IN_PRESETS: Set<String> = setOf(
        "LoveBot Chime",
        "Sweet Bells",
        "Cyber Bubble",
        "Heartbeat Ping",
        "Gentle Whistle",
        "Cosmic Pulse"
    )

    fun recipeFor(presetName: String?): List<Note> = when (presetName?.trim()) {
        "Silent" -> emptyList()
        "Sweet Bells" -> listOf(
            Note(783.99f, 150, 35, 0.85f),
            Note(1046.50f, 150, 35, 0.90f),
            Note(1318.51f, 280, 0, 0.85f)
        )
        "Cyber Bubble" -> listOf(
            Note(523.25f, 90, 25, 0.80f),
            Note(783.99f, 90, 25, 0.85f),
            Note(1318.51f, 130, 0, 0.90f)
        )
        "Heartbeat Ping" -> listOf(
            Note(440.0f, 110, 90, 0.90f),
            Note(440.0f, 140, 220, 0.70f),
            Note(440.0f, 110, 90, 0.90f),
            Note(440.0f, 140, 0, 0.70f)
        )
        "Gentle Whistle" -> listOf(
            Note(987.77f, 160, 45, 0.75f),
            Note(1174.66f, 220, 50, 0.80f),
            Note(1318.51f, 280, 0, 0.75f)
        )
        "Cosmic Pulse" -> listOf(
            Note(392.0f, 180, 40, 0.80f),
            Note(587.33f, 180, 40, 0.85f),
            Note(880.0f, 220, 40, 0.85f),
            Note(1174.66f, 300, 0, 0.80f)
        )
        // "LoveBot Chime", "Phone Default Tone", custom URI fallback, or unknown
        else -> listOf(
            Note(587.33f, 140, 40, 0.85f),
            Note(880.0f, 180, 40, 0.90f),
            Note(1174.66f, 260, 0, 0.85f)
        )
    }

    /**
     * Synthesizes a 24 kHz mono s16le PCM byte array for [presetName] scaled by [volume01].
     * Returns an empty array for `"Silent"` or zero volume.
     */
    fun synthesizePcm24kLe(
        presetName: String?,
        volume01: Float = 1.0f,
        sampleRateHz: Int = SAMPLE_RATE_HZ
    ): ByteArray {
        val vol = volume01.coerceIn(0f, 1f)
        if (vol <= 0.01f) return ByteArray(0)
        val notes = recipeFor(presetName)
        if (notes.isEmpty()) return ByteArray(0)

        val totalSamples = notes.sumOf {
            (sampleRateHz.toLong() * (it.durationMs + it.gapAfterMs) / 1000L).toInt()
        }
        val out = ByteArray(totalSamples * 2)
        val attackSamples = (sampleRateHz * 8 / 1000).coerceAtLeast(1)
        val peakScale = 22_000.0f * vol

        var cursor = 0
        for (note in notes) {
            val noteSamples = (sampleRateHz.toLong() * note.durationMs / 1000L).toInt()
            val gapSamples = (sampleRateHz.toLong() * note.gapAfterMs / 1000L).toInt()
            val omega = (2.0 * PI * note.freqHz / sampleRateHz).toFloat()

            for (i in 0 until noteSamples) {
                val attack = if (i < attackSamples) i.toFloat() / attackSamples else 1f
                val progress = i.toFloat() / noteSamples.coerceAtLeast(1)
                val decay = (1f - progress).coerceAtLeast(0f).toDouble().pow(1.5).toFloat()
                val env = attack * decay
                val phase = omega * i
                val wave = 0.82f * sin(phase) + 0.18f * sin(phase * 2f)
                val sample = (wave * env * note.amplitude * peakScale)
                    .toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                val byteIdx = cursor * 2
                out[byteIdx] = (sample and 0xFF).toByte()
                out[byteIdx + 1] = ((sample ushr 8) and 0xFF).toByte()
                cursor++
            }
            // Gap bytes are already 0 (silence)
            cursor += gapSamples
        }
        return out
    }

    /**
     * Plays a PCM 24 kHz s16le buffer on Android's notification audio stream.
     * Caller should invoke from a background thread or let [playAsync] handle it.
     */
    fun createNotificationAudioTrack(pcmLengthBytes: Int): AudioTrack? {
        if (pcmLengthBytes <= 0) return null
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(pcmLengthBytes)

        return try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        } catch (_: Exception) {
            null
        }
    }
}
