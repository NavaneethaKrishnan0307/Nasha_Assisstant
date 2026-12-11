package com.lovebot.connect.assistant.voice

import org.json.JSONObject

enum class PiperArchiveType {
    TAR_BZ2,
    ONNX_PAIR
}

data class PiperSpeakerOption(
    val id: Int,
    val label: String
)

data class PiperVoiceSpec(
    val id: String,
    val legacyIds: Set<String> = emptySet(),
    val displayName: String,
    val gender: String,
    val language: String,
    val languageTag: String,
    val archiveType: PiperArchiveType,
    val modelUrl: String,
    val configUrl: String? = null,
    val estimatedSizeMb: Int,
    val defaultSampleRateHz: Int = 22050,
    val defaultNoiseScale: Float = 0.667f,
    val defaultLengthScale: Float = 1.0f,
    val defaultNoiseScaleW: Float = 0.8f,
    val defaultEspeakVoice: String = "en-us",
    val defaultNumSpeakers: Int = 1,
    val defaultSpeakerId: Int = 0,
    val speakers: List<PiperSpeakerOption> = emptyList(),
    val allowSpeakerSelection: Boolean = false
)

data class PiperOnnxMetadata(
    val sampleRateHz: Int,
    val numSpeakers: Int,
    val espeakVoice: String,
    val noiseScale: Float,
    val lengthScale: Float,
    val noiseScaleW: Float
)

/**
 * Catalog and configuration utilities for individually downloadable on-device Piper VITS voices
 * (Option 2), including Tactical Announcer and the 9 Neural Piper voices.
 */
object PiperVoiceCatalog {

    const val ESPEAK_NG_DATA_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/espeak-ng-data.tar.bz2"

    val REMOVED_VOICE_IDS: Set<String> = setOf(
        "sample_itsrealfortune_english_en_multi_high_sp0",
        "sample_16speakers_english_en_medium_sp0",
        "piper_itsrealfortune_en",
        "piper_16speakers_en",
        "qwen_lovebot_men"
    )

    val REMOVED_VOICE_NAMES_LOWER: Set<String> = setOf(
        "fortune",
        "studio ensemble",
        "itsrealfortune (multi)",
        "16 speakers (multi)"
    )

    val SPECS: List<PiperVoiceSpec> = listOf(
        PiperVoiceSpec(
            id = "piper_alba_en_gb_medium",
            legacyIds = setOf("sample_alba_english_gb_medium"),
            displayName = "Alba",
            gender = "female",
            language = "English (UK)",
            languageTag = "en-GB",
            archiveType = PiperArchiveType.TAR_BZ2,
            modelUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_GB-alba-medium.tar.bz2",
            estimatedSizeMb = 64,
            defaultSampleRateHz = 22050,
            defaultEspeakVoice = "en-gb"
        ),
        PiperVoiceSpec(
            id = "piper_cori_en_gb_high",
            legacyIds = setOf("sample_cori_english_gb_high"),
            displayName = "Cori",
            gender = "female",
            language = "English (UK)",
            languageTag = "en-GB",
            archiveType = PiperArchiveType.TAR_BZ2,
            modelUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_GB-cori-high.tar.bz2",
            estimatedSizeMb = 110,
            defaultSampleRateHz = 22050,
            defaultEspeakVoice = "en-gb"
        ),
        PiperVoiceSpec(
            id = "piper_elisa_en_us_medium",
            legacyIds = setOf("sample_elisa_english_us_medium"),
            displayName = "Elisa",
            gender = "female",
            language = "English (US)",
            languageTag = "en-US",
            archiveType = PiperArchiveType.ONNX_PAIR,
            modelUrl = "https://huggingface.co/redromnon/piper-tts-elise/resolve/main/en_US-elisa-medium.onnx",
            configUrl = "https://huggingface.co/redromnon/piper-tts-elise/resolve/main/en_US-elisa-medium.onnx.json",
            estimatedSizeMb = 61,
            defaultSampleRateHz = 22050,
            defaultEspeakVoice = "en-us"
        ),
        PiperVoiceSpec(
            id = "piper_clara_en_us_medium",
            legacyIds = setOf("sample_hfc_female_english_us_medium"),
            displayName = "Clara",
            gender = "female",
            language = "English (US)",
            languageTag = "en-US",
            archiveType = PiperArchiveType.TAR_BZ2,
            modelUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_US-hfc_female-medium.tar.bz2",
            estimatedSizeMb = 64,
            defaultSampleRateHz = 22050,
            defaultEspeakVoice = "en-us"
        ),
        PiperVoiceSpec(
            id = "piper_evelyn_en_us_high",
            legacyIds = setOf("sample_ljspeech_english_us_high"),
            displayName = "Evelyn",
            gender = "female",
            language = "English (US)",
            languageTag = "en-US",
            archiveType = PiperArchiveType.TAR_BZ2,
            modelUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_US-ljspeech-high.tar.bz2",
            estimatedSizeMb = 110,
            defaultSampleRateHz = 22050,
            defaultEspeakVoice = "en-us"
        ),
        PiperVoiceSpec(
            id = "piper_mei_en_us_high",
            legacyIds = setOf("sample_mei_english_us_high"),
            displayName = "Mei",
            gender = "female",
            language = "English (US)",
            languageTag = "en-US",
            archiveType = PiperArchiveType.ONNX_PAIR,
            modelUrl = "https://huggingface.co/VINUK/piper-gpl-revamped-voices/resolve/main/en/en_US/mei/high_extened/en_US-mei-high.onnx",
            configUrl = "https://huggingface.co/VINUK/piper-gpl-revamped-voices/resolve/main/en/en_US/mei/high_extened/en_US-mei-high.onnx.json",
            estimatedSizeMb = 123,
            defaultSampleRateHz = 32000,
            defaultNoiseScale = 1.0f,
            defaultLengthScale = 1.0f,
            defaultNoiseScaleW = 0.5f,
            defaultEspeakVoice = "en-us"
        ),
        PiperVoiceSpec(
            id = "piper_yua_en_us_medium",
            legacyIds = setOf("sample_yua_english_us_medium"),
            displayName = "Yua",
            gender = "female",
            language = "English (US)",
            languageTag = "en-US",
            archiveType = PiperArchiveType.ONNX_PAIR,
            modelUrl = "https://huggingface.co/fox3000foxy/piper-voices-collection/resolve/main/Os-9--piper-tts-demo-ita/models_en_US-yua-medium.onnx.onnx",
            configUrl = "https://huggingface.co/fox3000foxy/piper-voices-collection/resolve/main/Os-9--piper-tts-demo-ita/models_en_US-yua-medium.onnx.onnx.json",
            estimatedSizeMb = 61,
            defaultSampleRateHz = 22050,
            defaultEspeakVoice = "en-us"
        ),
        PiperVoiceSpec(
            id = "piper_librivox_en_au_medium",
            legacyIds = setOf("sample_librivox_au_english_au_medium_10_voice_sp0"),
            displayName = "LibriVox AU",
            gender = "multi",
            language = "English (AU)",
            languageTag = "en-AU",
            archiveType = PiperArchiveType.ONNX_PAIR,
            modelUrl = "https://huggingface.co/DataCraftsmanAustralia/piper-en_AU-librivox-medium/resolve/main/en_AU-librivox-medium.onnx",
            configUrl = "https://huggingface.co/DataCraftsmanAustralia/piper-en_AU-librivox-medium/resolve/main/en_AU-librivox-medium.onnx.json",
            estimatedSizeMb = 74,
            defaultSampleRateHz = 22050,
            defaultEspeakVoice = "en-gb-x-rp",
            defaultNumSpeakers = 10,
            defaultSpeakerId = 0,
            allowSpeakerSelection = true,
            speakers = listOf(
                PiperSpeakerOption(0, "Son of the Exiles"),
                PiperSpeakerOption(1, "Jenno"),
                PiperSpeakerOption(2, "Lucy Burgoyne"),
                PiperSpeakerOption(3, "Magdalena"),
                PiperSpeakerOption(4, "Algy Pug"),
                PiperSpeakerOption(5, "Timothy Ferguson"),
                PiperSpeakerOption(6, "Howard Skyman"),
                PiperSpeakerOption(7, "Ophelia Darcy"),
                PiperSpeakerOption(8, "Kirsty Leishman"),
                PiperSpeakerOption(9, "Jane Bennett")
            )
        ),
        PiperVoiceSpec(
            id = "piper_sydney_custom_en_au_medium",
            legacyIds = setOf("sample_oe_custom_english_au_medium"),
            displayName = "Sydney Custom",
            gender = "female",
            language = "English (AU)",
            languageTag = "en-AU",
            archiveType = PiperArchiveType.ONNX_PAIR,
            modelUrl = "https://huggingface.co/openensemble/piper-voices/resolve/main/en/en_AU/OE_custom/medium/en_AU-OE_custom-medium.onnx",
            configUrl = "https://huggingface.co/openensemble/piper-voices/resolve/main/en/en_AU/OE_custom/medium/en_AU-OE_custom-medium.onnx.json",
            estimatedSizeMb = 61,
            defaultSampleRateHz = 22050,
            defaultEspeakVoice = "en-gb-x-rp"
        ),
        PiperVoiceSpec(
            id = "piper_tactical_announcer_en",
            legacyIds = setOf("sample_annonceur_counter_strike_source_english_en"),
            displayName = "Tactical Announcer",
            gender = "male",
            language = "English",
            languageTag = "en",
            archiveType = PiperArchiveType.ONNX_PAIR,
            modelUrl = "https://huggingface.co/RoxasYTB/piper-checkpoints-css-announcer-en/resolve/main/css-announcer-en.onnx",
            configUrl = "https://huggingface.co/RoxasYTB/piper-checkpoints-css-announcer-en/resolve/main/css-announcer-en.onnx.json",
            estimatedSizeMb = 61,
            defaultSampleRateHz = 22050,
            defaultEspeakVoice = "en",
            defaultNumSpeakers = 7,
            defaultSpeakerId = 0,
            speakers = listOf(PiperSpeakerOption(0, "Normal")),
            allowSpeakerSelection = false
        )
    )

    private val BY_ID_OR_LEGACY: Map<String, PiperVoiceSpec> = buildMap {
        for (spec in SPECS) {
            put(spec.id.lowercase(), spec)
            for (legacy in spec.legacyIds) {
                put(legacy.lowercase(), spec)
            }
        }
    }

    fun findSpec(voiceId: String?): PiperVoiceSpec? {
        val key = voiceId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return BY_ID_OR_LEGACY[key]
    }

    fun canonicalVoiceId(voiceId: String?): String? = findSpec(voiceId)?.id

    fun isPiperVoice(voiceId: String?, engine: String? = null): Boolean {
        if (engine.equals("piper", ignoreCase = true)) return true
        return findSpec(voiceId) != null
    }

    fun isRemovedVoice(voiceId: String?, voiceName: String? = null, engine: String? = null): Boolean {
        if (engine.equals("qwen_custom_voice", ignoreCase = true)) return true
        val normId = voiceId?.trim()?.lowercase().orEmpty()
        if (normId.startsWith("qwen_") || normId in REMOVED_VOICE_IDS) return true
        val normName = voiceName?.trim()?.lowercase().orEmpty()
        if (normName in REMOVED_VOICE_NAMES_LOWER) return true
        return false
    }

    fun supportsLanguageTag(languageTag: String?): Boolean {
        val norm = languageTag?.trim()?.lowercase()?.replace('_', '-') ?: return true
        return norm == "en" || norm.startsWith("en-")
    }

    fun resolveSpeakerId(voiceId: String?, requestedSpeakerId: Int): Int {
        val spec = findSpec(voiceId) ?: return 0
        if (!spec.allowSpeakerSelection) return spec.defaultSpeakerId
        val maxId = (spec.defaultNumSpeakers - 1).coerceAtLeast(0)
        return requestedSpeakerId.coerceIn(0, maxId)
    }

    fun extractConfigMetadata(
        rawJson: String,
        fallbackSpec: PiperVoiceSpec
    ): PiperOnnxMetadata {
        val root = JSONObject(rawJson)
        val audioObj = root.optJSONObject("audio")
        val rawSampleRate = audioObj?.optInt("sample_rate", fallbackSpec.defaultSampleRateHz)
            ?: fallbackSpec.defaultSampleRateHz
        val normalizedSampleRate = if (rawSampleRate == 22500) 22050 else rawSampleRate

        val espeakObj = root.optJSONObject("espeak")
        val espeakVoice = espeakObj?.optString("voice", "")
            ?.takeIf { it.isNotBlank() }
            ?: fallbackSpec.defaultEspeakVoice

        val numSpeakers = root.optInt("num_speakers", fallbackSpec.defaultNumSpeakers)
            .coerceAtLeast(1)

        val infObj = root.optJSONObject("inference")
        val noiseScale = infObj?.optDouble("noise_scale", fallbackSpec.defaultNoiseScale.toDouble())
            ?.toFloat() ?: fallbackSpec.defaultNoiseScale
        val lengthScale = infObj?.optDouble("length_scale", fallbackSpec.defaultLengthScale.toDouble())
            ?.toFloat() ?: fallbackSpec.defaultLengthScale
        val noiseScaleW = infObj?.optDouble("noise_w", fallbackSpec.defaultNoiseScaleW.toDouble())
            ?.toFloat() ?: fallbackSpec.defaultNoiseScaleW

        return PiperOnnxMetadata(
            sampleRateHz = normalizedSampleRate,
            numSpeakers = numSpeakers,
            espeakVoice = espeakVoice,
            noiseScale = noiseScale,
            lengthScale = lengthScale,
            noiseScaleW = noiseScaleW
        )
    }

    /**
     * Generates a `sherpa-onnx` compatible `tokens.txt` from a Piper `.onnx.json` config,
     * matching `scripts/piper/add_meta_data.py` by filtering out newlines and multi-codepoint
     * phoneme entries (such as diphthongs `aɪ`, `aʊ`, `ɔɪ`, `eɪ`, `oʊ`).
     */
    fun buildTokensTxtFromOnnxJson(rawJson: String): String {
        val root = JSONObject(rawJson)
        val phonemeIdMap = root.optJSONObject("phoneme_id_map")
            ?: throw IllegalStateException("Piper config JSON is missing phoneme_id_map.")

        val entries = mutableListOf<Pair<String, Int>>()
        val keys = phonemeIdMap.keys()
        while (keys.hasNext()) {
            val symbol = keys.next()
            if (symbol == "\n" || symbol == "\r") continue
            if (symbol.codePointCount(0, symbol.length) != 1) continue

            val arr = phonemeIdMap.optJSONArray(symbol)
            val id = if (arr != null && arr.length() > 0) {
                arr.optInt(0, -1)
            } else {
                phonemeIdMap.optInt(symbol, -1)
            }
            if (id >= 0) {
                entries.add(symbol to id)
            }
        }

        if (entries.isEmpty()) {
            throw IllegalStateException("Piper phoneme_id_map produced no valid single-codepoint tokens.")
        }

        entries.sortBy { it.second }
        return buildString(entries.size * 6) {
            for ((symbol, id) in entries) {
                append(symbol).append(' ').append(id).append('\n')
            }
        }
    }
}
