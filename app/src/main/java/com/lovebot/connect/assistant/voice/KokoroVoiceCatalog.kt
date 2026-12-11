package com.lovebot.connect.assistant.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Pure-Kotlin Kokoro speaker-ID catalog & PCM/WAV post-processing helpers for sherpa-onnx.
 * Matches the official `kokoro-multi-lang-v1_0` / `kokoro-int8-multi-lang-v1_0` speaker table.
 */
object KokoroVoiceCatalog {

    const val DEFAULT_SPEAKER_ID = 3 // af_heart

    val SUPPORTED_KOKORO_LANGS: Set<String> = setOf(
        "en-us", "en-gb", "es", "fr-fr", "hi", "it", "ja", "pt-br", "zh"
    )

    val SPEAKER_IDS: Map<String, Int> = mapOf(
        "af_alloy" to 0,
        "af_aoede" to 1,
        "af_bella" to 2,
        "af_heart" to 3,
        "af_jessica" to 4,
        "af_kore" to 5,
        "af_nicole" to 6,
        "af_nova" to 7,
        "af_river" to 8,
        "af_sarah" to 9,
        "af_sky" to 10,
        "am_adam" to 11,
        "am_echo" to 12,
        "am_eric" to 13,
        "am_fenrir" to 14,
        "am_liam" to 15,
        "am_michael" to 16,
        "am_onyx" to 17,
        "am_puck" to 18,
        "am_santa" to 19,
        "bf_alice" to 20,
        "bf_emma" to 21,
        "bf_isabella" to 22,
        "bf_lily" to 23,
        "bm_daniel" to 24,
        "bm_fable" to 25,
        "bm_george" to 26,
        "bm_lewis" to 27,
        "ef_dora" to 28,
        "em_alex" to 29,
        "ff_siwis" to 30,
        "hf_alpha" to 31,
        "hf_beta" to 32,
        "hm_omega" to 33,
        "hm_psi" to 34,
        "if_sara" to 35,
        "im_nicola" to 36,
        "jf_alpha" to 37,
        "jf_gongitsune" to 38,
        "jf_nezumi" to 39,
        "jf_tebukuro" to 40,
        "jm_kumo" to 41,
        "pf_dora" to 42,
        "pm_alex" to 43,
        "pm_santa" to 44,
        "zf_xiaobei" to 45,
        "zf_xiaoni" to 46,
        "zf_xiaoxiao" to 47,
        "zf_xiaoyi" to 48,
        "zm_yunjian" to 49,
        "zm_yunxi" to 50,
        "zm_yunxia" to 51,
        "zm_yunyang" to 52
    )

    private val EXTRA_ALIASES: Map<String, String> = mapOf(
        "kokoro_bm_george_jarvis" to "bm_george",
        "jarvis" to "bm_george",
        "sample_jarvis" to "bm_george",
        "nasha_female_heart" to "af_heart"
    )

    fun extractSpeakerKey(voiceIdOrPreset: String?): String? {
        val raw = voiceIdOrPreset?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        EXTRA_ALIASES[raw]?.let { return it }
        if (SPEAKER_IDS.containsKey(raw)) return raw
        val withoutPrefix = raw.removePrefix("kokoro_")
        if (SPEAKER_IDS.containsKey(withoutPrefix)) return withoutPrefix
        return SPEAKER_IDS.keys.firstOrNull { withoutPrefix.startsWith("${it}_") }
    }

    fun isKokoroVoice(voiceId: String?, engine: String? = null): Boolean {
        if (engine.equals("kokoro", ignoreCase = true)) return true
        return extractSpeakerKey(voiceId) != null
    }

    fun resolveSpeakerId(voiceIdOrPreset: String?): Int {
        val key = extractSpeakerKey(voiceIdOrPreset) ?: return DEFAULT_SPEAKER_ID
        return SPEAKER_IDS[key] ?: DEFAULT_SPEAKER_ID
    }

    /**
     * Maps an app BCP-47 language tag (e.g. "ja-JP", "hi-IN", "en-GB", "ta-IN") to a Kokoro
     * phonemizer language code, or `null` when Kokoro v1.0 does not support that language.
     */
    fun resolveKokoroLangCodeForTag(languageTag: String?): String? {
        val norm = languageTag?.trim()?.lowercase()?.replace('_', '-')?.takeIf { it.isNotEmpty() }
            ?: return null
        return when {
            norm == "en-gb" -> "en-gb"
            norm == "en" || norm.startsWith("en-") -> "en-us"
            norm == "es" || norm.startsWith("es-") -> "es"
            norm == "fr" || norm.startsWith("fr-") -> "fr-fr"
            norm == "hi" || norm.startsWith("hi-") -> "hi"
            norm == "it" || norm.startsWith("it-") -> "it"
            norm == "ja" || norm.startsWith("ja-") -> "ja"
            norm == "pt" || norm.startsWith("pt-") -> "pt-br"
            norm == "zh" || norm.startsWith("zh-") -> "zh"
            else -> null
        }
    }

    fun supportsLanguageTag(languageTag: String?): Boolean =
        resolveKokoroLangCodeForTag(languageTag) != null

    /**
     * Maps canonical Kokoro language codes (used across app & server APIs) to exact
     * `espeak-ng-data/lang/` voice identifiers bundled inside `kokoro-int8-multi-lang-v1_0`.
     *
     * Note: `espeak_ng_SetVoiceByName` matches voice filenames/identifiers (`en` for British
     * English `gmw/en`, `fr` for `roa/fr`, `cmn` for `sit/cmn`), NOT `"en-gb"` or `"fr-fr"`.
     */
    fun resolveEspeakVoiceId(kokoroLang: String?): String = when (kokoroLang?.trim()?.lowercase()) {
        "en-gb" -> "en"
        "fr-fr" -> "fr"
        "zh" -> "cmn"
        "en-us" -> "en-us"
        "es" -> "es"
        "hi" -> "hi"
        "it" -> "it"
        "ja" -> "ja"
        "pt-br" -> "pt-br"
        else -> "en-us"
    }

    /**
     * Resolves the Kokoro espeak-ng language code for synthesis.
     * Non-English Kokoro speaking languages (e.g. Japanese, Hindi, Spanish, French, Italian,
     * Portuguese, Chinese) always win over an English voice preset so the bot speaks in that language.
     */
    fun resolveKokoroLangCode(voiceIdOrPreset: String?, fallbackLanguageTag: String = "en-US"): String {
        val targetLang = resolveKokoroLangCodeForTag(fallbackLanguageTag)
        if (targetLang != null && targetLang != "en-us") {
            return targetLang
        }

        val key = extractSpeakerKey(voiceIdOrPreset)
        if (key != null) {
            return speakerLangCode(key)
        }
        return targetLang ?: "en-us"
    }

    /**
     * Picks the speaker ID matching [languageTag] while preserving the user's selected speaker
     * (when it already speaks that language, or for English variants) and gender preference.
     */
    fun resolveSpeakerForLanguage(
        voiceIdOrPreset: String?,
        isMalePersona: Boolean = false,
        languageTag: String = "en-US"
    ): Int {
        val requestedKey = extractSpeakerKey(voiceIdOrPreset)
        val targetLang = resolveKokoroLangCodeForTag(languageTag) ?: return resolveSpeakerId(voiceIdOrPreset)

        if (requestedKey != null) {
            val speakerLang = speakerLangCode(requestedKey)
            if (speakerLang == targetLang || (speakerLang.startsWith("en") && targetLang.startsWith("en"))) {
                return SPEAKER_IDS[requestedKey] ?: DEFAULT_SPEAKER_ID
            }
        }

        val preferMale = requestedKey?.let { it.length >= 2 && it[1] == 'm' } ?: isMalePersona
        val fallbackKey = when (targetLang) {
            "en-gb" -> if (preferMale) "bm_george" else "bf_emma"
            "en-us" -> if (preferMale) "am_michael" else "af_heart"
            "es" -> if (preferMale) "em_alex" else "ef_dora"
            "fr-fr" -> "ff_siwis"
            "hi" -> if (preferMale) "hm_omega" else "hf_alpha"
            "it" -> if (preferMale) "im_nicola" else "if_sara"
            "ja" -> if (preferMale) "jm_kumo" else "jf_alpha"
            "pt-br" -> if (preferMale) "pm_alex" else "pf_dora"
            "zh" -> if (preferMale) "zm_yunxi" else "zf_xiaoxiao"
            else -> if (preferMale) "am_michael" else "af_heart"
        }
        return SPEAKER_IDS[fallbackKey] ?: DEFAULT_SPEAKER_ID
    }

    private fun speakerLangCode(key: String): String = when {
        key.startsWith("af_") || key.startsWith("am_") -> "en-us"
        key.startsWith("bf_") || key.startsWith("bm_") -> "en-gb"
        key.startsWith("ef_") || key.startsWith("em_") -> "es"
        key.startsWith("ff_") -> "fr-fr"
        key.startsWith("hf_") || key.startsWith("hm_") -> "hi"
        key.startsWith("if_") || key.startsWith("im_") -> "it"
        key.startsWith("jf_") || key.startsWith("jm_") -> "ja"
        key.startsWith("pf_") || key.startsWith("pm_") -> "pt-br"
        key.startsWith("zf_") || key.startsWith("zm_") -> "zh"
        else -> "en-us"
    }

    /**
     * Converts normalized [-1.0, 1.0] float audio samples from sherpa-onnx into 16-bit mono PCM:
     * - Removes DC offset to eliminate boundary steps between streamed chunks
     * - Applies optional lightweight voice effects (neutral/natural bypasses shaping completely)
     * - Applies a smooth ~4ms raised-cosine fade-in/fade-out at chunk boundaries so streamed chunks
     *   concatenate without clicks or pops
     */
    fun floatSamplesToDecodedWav(
        samples: FloatArray,
        sampleRateHz: Int,
        voiceEffect: String = "natural"
    ): DecodedWavAudio {
        if (samples.isEmpty() || sampleRateHz <= 0) {
            return DecodedWavAudio(
                sampleRateHz = sampleRateHz.coerceAtLeast(16000),
                channels = 1,
                bitsPerSample = 16,
                pcmBytes = ByteArray(0)
            )
        }

        // Compute DC offset across finite samples
        var dcSum = 0.0
        var finiteCount = 0
        for (raw in samples) {
            if (raw.isFinite()) {
                dcSum += raw.coerceIn(-1.0f, 1.0f)
                finiteCount++
            }
        }
        val dcOffset = if (finiteCount > 0) (dcSum / finiteCount).toFloat() else 0f

        val effect = voiceEffect.trim().lowercase()
        val processed = FloatArray(samples.size)
        var peak = 0.001f

        var prevLp = 0f
        for (i in samples.indices) {
            val raw = samples[i]
            val clean = if (raw.isFinite()) {
                (raw.coerceIn(-1.0f, 1.0f) - dcOffset).coerceIn(-1.0f, 1.0f)
            } else {
                0f
            }
            val shaped = when (effect) {
                "cute_robot" -> {
                    val t = i.toDouble() / sampleRateHz.toDouble()
                    val ring = sin(2.0 * PI * 42.0 * t).toFloat()
                    (clean * (0.78f + 0.22f * ring))
                }
                "warm_radio" -> {
                    prevLp = prevLp * 0.35f + clean * 0.65f
                    tanh((prevLp * 1.35f).toDouble()).toFloat() * 0.88f
                }
                "soft_whisper" -> {
                    prevLp = prevLp * 0.22f + clean * 0.78f
                    prevLp * 0.72f
                }
                "deep" -> {
                    prevLp = prevLp * 0.50f + clean * 0.50f
                    prevLp * 1.08f
                }
                else -> clean
            }
            processed[i] = shaped
            val absVal = kotlin.math.abs(shaped)
            if (absVal > peak) peak = absVal
        }

        // Smooth ~4ms raised-cosine edge ramp to prevent inter-chunk clicks when streaming
        val fadeSamples = minOf((sampleRateHz * 4) / 1000, processed.size / 4)
        if (fadeSamples > 1) {
            for (i in 0 until fadeSamples) {
                val fadeIn = (0.5 * (1.0 - cos(PI * i / fadeSamples))).toFloat()
                processed[i] *= fadeIn
                val tailIdx = processed.size - 1 - i
                processed[tailIdx] *= fadeIn
            }
        }

        val gain = if (peak > 0.96f) 0.95f / peak else 1.0f
        val outBuf = ByteBuffer.allocate(processed.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in processed) {
            val scaled = (s * gain).coerceIn(-1.0f, 1.0f)
            val pcmShort = (scaled * 32767.0f).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            outBuf.putShort(pcmShort)
        }

        return DecodedWavAudio(
            sampleRateHz = sampleRateHz,
            channels = 1,
            bitsPerSample = 16,
            pcmBytes = outBuf.array()
        )
    }
}
