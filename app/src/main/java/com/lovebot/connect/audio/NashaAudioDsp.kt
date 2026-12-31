package com.lovebot.connect.audio

import android.content.SharedPreferences
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Alexa-inspired pure-Kotlin 24 kHz PCM16 audio DSP pipeline.
 * Runs once per reply on Android (zero ESP32 CPU cost, zero extra dependencies):
 *   100 Hz Butterworth HPF -> 7-band parametric peaking EQ -> RMS loudness normalizer
 *   -> Master volume -> Soft-knee limiter -> 64-sample fade-in/fade-out
 */
enum class AudioDspPreset(
    val id: String,
    val label: String,
    val bandGainsDb: FloatArray
) {
    BALANCED_ALEXA(
        id = "balanced_alexa",
        label = "Balanced Alexa",
        // 100 Hz, 200 Hz, 500 Hz, 1 kHz, 2 kHz, 4 kHz, 8 kHz
        bandGainsDb = floatArrayOf(-2f, 1f, 0f, 0f, 1f, 2f, 1f)
    ),
    WARM(
        id = "warm",
        label = "Warm",
        bandGainsDb = floatArrayOf(-1f, 2.5f, 1f, 0f, 0f, 1f, -0.5f)
    ),
    CLEAR_SPEECH(
        id = "clear_speech",
        label = "Clear Speech",
        bandGainsDb = floatArrayOf(-3f, -1f, 0f, 1f, 2.5f, 3f, 1.5f)
    ),
    FLAT(
        id = "flat",
        label = "Flat",
        bandGainsDb = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f)
    );

    companion object {
        val BAND_FREQS_HZ = doubleArrayOf(100.0, 200.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0)
        fun fromId(id: String?): AudioDspPreset =
            entries.firstOrNull { it.id == id } ?: BALANCED_ALEXA
    }
}

data class AudioDspSettings(
    val enabled: Boolean = true,
    val preset: AudioDspPreset = AudioDspPreset.BALANCED_ALEXA,
    val bassDb: Float = 0f,          // -6..+6 trim on 100/200 Hz
    val clarityDb: Float = 0f,       // -6..+6 trim on 2/4 kHz
    val trebleDb: Float = 0f,        // -6..+6 trim on 4/8 kHz
    val masterVolumePct: Int = 100,  // 10..100
    val normalizeEnabled: Boolean = true
) {
    fun effectiveBandGainsDb(): FloatArray {
        val base = preset.bandGainsDb.copyOf()
        base[0] = (base[0] + bassDb).coerceIn(-9f, 6f)
        base[1] = (base[1] + bassDb * 0.8f).coerceIn(-9f, 6f)
        base[4] = (base[4] + clarityDb * 0.7f).coerceIn(-9f, 6f)
        base[5] = (base[5] + clarityDb + trebleDb * 0.5f).coerceIn(-9f, 6f)
        base[6] = (base[6] + trebleDb).coerceIn(-9f, 6f)
        return base
    }
}

object AudioDspSettingsStore {
    private const val KEY_ENABLED = "nasha_dsp_enabled"
    private const val KEY_PRESET = "nasha_dsp_preset"
    private const val KEY_BASS = "nasha_dsp_bass_db"
    private const val KEY_CLARITY = "nasha_dsp_clarity_db"
    private const val KEY_TREBLE = "nasha_dsp_treble_db"
    private const val KEY_MASTER_VOL = "nasha_dsp_master_vol"
    private const val KEY_NORMALIZE = "nasha_dsp_normalize"

    fun load(prefs: SharedPreferences): AudioDspSettings = AudioDspSettings(
        enabled = prefs.getBoolean(KEY_ENABLED, true),
        preset = AudioDspPreset.fromId(prefs.getString(KEY_PRESET, AudioDspPreset.BALANCED_ALEXA.id)),
        bassDb = prefs.getFloat(KEY_BASS, 0f).coerceIn(-6f, 6f),
        clarityDb = prefs.getFloat(KEY_CLARITY, 0f).coerceIn(-6f, 6f),
        trebleDb = prefs.getFloat(KEY_TREBLE, 0f).coerceIn(-6f, 6f),
        masterVolumePct = prefs.getInt(KEY_MASTER_VOL, 100).coerceIn(10, 100),
        normalizeEnabled = prefs.getBoolean(KEY_NORMALIZE, true)
    )

    fun save(prefs: SharedPreferences, settings: AudioDspSettings) {
        prefs.edit()
            .putBoolean(KEY_ENABLED, settings.enabled)
            .putString(KEY_PRESET, settings.preset.id)
            .putFloat(KEY_BASS, settings.bassDb.coerceIn(-6f, 6f))
            .putFloat(KEY_CLARITY, settings.clarityDb.coerceIn(-6f, 6f))
            .putFloat(KEY_TREBLE, settings.trebleDb.coerceIn(-6f, 6f))
            .putInt(KEY_MASTER_VOL, settings.masterVolumePct.coerceIn(10, 100))
            .putBoolean(KEY_NORMALIZE, settings.normalizeEnabled)
            .apply()
    }
}

object NashaAudioDsp {
    const val SAMPLE_RATE_HZ = 24000
    private const val HPF_HZ = 100.0
    private const val HPF_Q = 0.7071
    private const val EQ_Q = 1.41
    private const val TARGET_RMS = 4120.0       // ~ -18 dBFS (clean headroom on 5V MAX98357A speaker)
    private const val SILENCE_RMS = 150.0       // Skip normalization on near-silence
    private const val MIN_NORM_GAIN = 0.45
    private const val MAX_NORM_GAIN = 2.0
    private const val LIMITER_KNEE = 22000.0
    private const val LIMITER_MAX = 27500.0
    private const val FADE_SAMPLES = 96         // 4 ms @ 24 kHz

    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        companion object {
            fun highPass(freqHz: Double, q: Double, sampleRateHz: Double): Biquad {
                val w0 = 2.0 * PI * freqHz / sampleRateHz
                val cosW0 = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                return Biquad(
                    b0 = ((1.0 + cosW0) * 0.5) / a0,
                    b1 = (-(1.0 + cosW0)) / a0,
                    b2 = ((1.0 + cosW0) * 0.5) / a0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha) / a0
                )
            }

            fun peakingEq(freqHz: Double, gainDb: Double, q: Double, sampleRateHz: Double): Biquad {
                val a = 10.0.pow(gainDb / 40.0)
                val w0 = 2.0 * PI * freqHz / sampleRateHz
                val cosW0 = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha / a
                return Biquad(
                    b0 = (1.0 + alpha * a) / a0,
                    b1 = (-2.0 * cosW0) / a0,
                    b2 = (1.0 - alpha * a) / a0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha / a) / a0
                )
            }
        }
    }

    /**
     * Processes mono 24 kHz signed 16-bit LE PCM bytes through the configured DSP chain.
     * Always returns an even-length ByteArray free of clipping, NaN, and start/end clicks.
     */
    fun processPcm24k(pcmLe: ByteArray, settings: AudioDspSettings): ByteArray {
        val sampleCount = pcmLe.size / 2
        if (sampleCount == 0) return ByteArray(0)
        val masterGain = (settings.masterVolumePct.coerceIn(10, 100) / 100.0)

        val buf = DoubleArray(sampleCount)
        for (i in 0 until sampleCount) {
            val lo = pcmLe[i * 2].toInt() and 0xFF
            val hi = pcmLe[i * 2 + 1].toInt()
            buf[i] = ((hi shl 8) or lo).toShort().toDouble()
        }

        if (settings.enabled) {
            val sr = SAMPLE_RATE_HZ.toDouble()
            val filters = buildList {
                add(Biquad.highPass(HPF_HZ, HPF_Q, sr))
                val gains = settings.effectiveBandGainsDb()
                for (band in AudioDspPreset.BAND_FREQS_HZ.indices) {
                    val g = gains[band].toDouble()
                    if (abs(g) > 0.05) {
                        add(Biquad.peakingEq(AudioDspPreset.BAND_FREQS_HZ[band], g, EQ_Q, sr))
                    }
                }
            }
            for (i in 0 until sampleCount) {
                var x = buf[i]
                for (f in filters) x = f.process(x)
                buf[i] = if (x.isFinite()) x else 0.0
            }

            if (settings.normalizeEnabled) {
                var sumSq = 0.0
                for (x in buf) sumSq += x * x
                val rms = sqrt(sumSq / sampleCount)
                if (rms >= SILENCE_RMS) {
                    val gain = (TARGET_RMS / rms).coerceIn(MIN_NORM_GAIN, MAX_NORM_GAIN)
                    for (i in 0 until sampleCount) buf[i] *= gain
                }
            }
        }

        val fade = min(FADE_SAMPLES, sampleCount / 2)
        val out = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            var env = masterGain
            if (fade > 0) {
                if (i < fade) env *= i.toDouble() / fade.toDouble()
                else if (i >= sampleCount - fade) env *= (sampleCount - 1 - i).toDouble() / fade.toDouble()
            }
            val limited = softLimit(buf[i] * env)
            val s = limited.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    /**
     * Generates a pleasant 3-note Alexa-style harmonic chime @ 24 kHz mono s16le for speaker testing.
     */
    fun generateTestChimePcm24k(): ByteArray {
        val notes = doubleArrayOf(523.25, 659.25, 783.99) // C5, E5, G5
        val samplesPerNote = (SAMPLE_RATE_HZ * 0.16).toInt()
        val total = samplesPerNote * notes.size
        val out = ByteArray(total * 2)
        var idx = 0
        for (freq in notes) {
            for (i in 0 until samplesPerNote) {
                val t = i.toDouble() / SAMPLE_RATE_HZ
                val attack = min(1.0, i / 120.0)
                val decay = 1.0 - (i.toDouble() / samplesPerNote)
                val env = attack * decay * decay
                val wave = 0.8 * sin(2.0 * PI * freq * t) + 0.2 * sin(2.0 * PI * freq * 2.0 * t)
                val s = (wave * env * 18000.0).toInt().coerceIn(-32768, 32767)
                out[idx * 2] = (s and 0xFF).toByte()
                out[idx * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                idx++
            }
        }
        return out
    }

    private fun softLimit(x: Double): Double {
        if (!x.isFinite()) return 0.0
        val ax = abs(x)
        if (ax <= LIMITER_KNEE) return x
        val excess = (ax - LIMITER_KNEE) / (LIMITER_MAX - LIMITER_KNEE)
        val compressed = (LIMITER_KNEE + (LIMITER_MAX - LIMITER_KNEE) * (excess / (1.0 + excess)))
            .coerceAtMost(LIMITER_MAX)
        return if (x < 0.0) -compressed else compressed
    }
}
