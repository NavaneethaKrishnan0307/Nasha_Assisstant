package com.lovebot.connect.assistant.voice

import org.json.JSONArray
import org.json.JSONObject

enum class VoiceEntryKind {
    TTS_MODEL_VOICE,
    AUDIO_SAMPLE_ONLY;

    companion object {
        fun fromWire(value: String?): VoiceEntryKind = when (value?.lowercase()) {
            "tts_model_voice" -> TTS_MODEL_VOICE
            else -> AUDIO_SAMPLE_ONLY
        }
    }
}

data class VoiceEntry(
    val id: String,
    val name: String,
    val gender: String,
    val language: String,
    val languageTag: String,
    val format: String,
    val kind: VoiceEntryKind,
    val engine: String,
    val canSynthesize: Boolean,
    val fileLocation: String,
    val sampleFileLocation: String? = null,
    val previewAssetPath: String? = null,
    val sampleRateHz: Int = 24000,
    val channels: Int = 1,
    val bitsPerSample: Int = 16,
    val durationSeconds: Double = 0.0,
    val fileSizeBytes: Long = 0L,
    val voiceboxProfileId: String? = null,
    val presetVoiceId: String? = null,
    val modelSize: String? = null,
    val description: String = "",
    val notes: String = "",
    val isDuplicate: Boolean = false,
    val pairedModelVoiceId: String? = null
) {
    val hasPreview: Boolean
        get() = !previewAssetPath.isNullOrBlank() || !sampleFileLocation.isNullOrBlank() || canSynthesize

    val engineDisplayName: String
        get() = when (engine) {
            "kokoro" -> "Kokoro-82M"
            "piper" -> "Piper Neural"
            "sample_only" -> "Reference Sample"
            else -> engine.uppercase()
        }

    val genderDisplay: String
        get() = when (gender.lowercase()) {
            "female" -> "Female"
            "male" -> "Male"
            "multi" -> "Multi-Speaker"
            else -> "Neutral"
        }
}

data class DetectedTtsModel(
    val id: String,
    val name: String,
    val engine: String,
    val format: String,
    val location: String,
    val ready: Boolean
)

data class VoiceRegistrySnapshot(
    val generatedAt: String,
    val scannedDirectories: List<String>,
    val detectedModels: List<DetectedTtsModel>,
    val voices: List<VoiceEntry>
) {
    val synthesizableVoices: List<VoiceEntry>
        get() = voices.filter { it.canSynthesize }

    val audioSamplesOnly: List<VoiceEntry>
        get() = voices.filter { !it.canSynthesize }

    fun findById(voiceId: String?): VoiceEntry? {
        if (voiceId.isNullOrBlank()) return null
        return voices.firstOrNull { it.id == voiceId }
    }
}

data class TtsServerHealth(
    val gatewayReachable: Boolean,
    val voiceboxConnected: Boolean,
    val downloadedModels: List<String> = emptyList(),
    val synthesizableCount: Int = 0,
    val sampleOnlyCount: Int = 0,
    val errorMessage: String? = null,
    val cloudConfigured: Boolean = false,
    val wakingUp: Boolean = false
)

object VoiceRegistryParser {

    fun parseRegistryJson(rawJson: String): VoiceRegistrySnapshot {
        val root = JSONObject(rawJson)
        val generatedAt = root.optString("generatedAt", "")

        val scannedDirs = mutableListOf<String>()
        val dirsArr = root.optJSONArray("scannedDirectories") ?: JSONArray()
        for (i in 0 until dirsArr.length()) {
            val d = dirsArr.optString(i)
            if (d.isNotBlank()) scannedDirs.add(d)
        }

        val models = mutableListOf<DetectedTtsModel>()
        val modelsArr = root.optJSONArray("detectedModels") ?: JSONArray()
        for (i in 0 until modelsArr.length()) {
            val m = modelsArr.optJSONObject(i) ?: continue
            val engine = m.optString("engine", "")
            if (engine.equals("qwen_custom_voice", ignoreCase = true)) continue
            models.add(
                DetectedTtsModel(
                    id = m.optString("id", ""),
                    name = m.optString("name", ""),
                    engine = engine,
                    format = m.optString("format", ""),
                    location = m.optString("location", ""),
                    ready = m.optBoolean("ready", false)
                )
            )
        }

        val voices = mutableListOf<VoiceEntry>()
        val voicesArr = root.optJSONArray("voices") ?: JSONArray()
        for (i in 0 until voicesArr.length()) {
            val v = voicesArr.optJSONObject(i) ?: continue
            val rawId = v.optString("id", "")
            val rawName = v.optString("name", "")
            val rawEngine = v.optString("engine", "sample_only")
            val isDuplicate = v.optBoolean("isDuplicate", false)
            if (isDuplicate || PiperVoiceCatalog.isRemovedVoice(rawId, rawName, rawEngine)) continue

            val piperSpec = PiperVoiceCatalog.findSpec(rawId)
            val normalizedId = piperSpec?.id ?: rawId
            val normalizedName = piperSpec?.displayName ?: rawName
            val normalizedEngine = if (piperSpec != null) "piper" else rawEngine
            val normalizedKind = if (piperSpec != null) VoiceEntryKind.TTS_MODEL_VOICE else VoiceEntryKind.fromWire(v.optString("kind"))
            val normalizedCanSynth = if (piperSpec != null) true else v.optBoolean("canSynthesize", false)
            val normalizedFormat = if (piperSpec != null) "Piper VITS Neural" else v.optString("format", "")

            voices.add(
                VoiceEntry(
                    id = normalizedId,
                    name = normalizedName,
                    gender = piperSpec?.gender ?: v.optString("gender", "unknown"),
                    language = piperSpec?.language ?: v.optString("language", "English (US)"),
                    languageTag = piperSpec?.languageTag ?: v.optString("languageTag", "en-US"),
                    format = normalizedFormat,
                    kind = normalizedKind,
                    engine = normalizedEngine,
                    canSynthesize = normalizedCanSynth,
                    fileLocation = v.optString("fileLocation", ""),
                    sampleFileLocation = v.optNullableString("sampleFileLocation"),
                    previewAssetPath = v.optNullableString("previewAssetPath"),
                    sampleRateHz = piperSpec?.defaultSampleRateHz ?: v.optInt("sampleRateHz", 24000),
                    channels = v.optInt("channels", 1),
                    bitsPerSample = v.optInt("bitsPerSample", 16),
                    durationSeconds = v.optDouble("durationSeconds", 0.0),
                    fileSizeBytes = v.optLong("fileSizeBytes", 0L),
                    voiceboxProfileId = v.optNullableString("voiceboxProfileId"),
                    presetVoiceId = v.optNullableString("presetVoiceId"),
                    modelSize = v.optNullableString("modelSize"),
                    description = v.optString("description", ""),
                    notes = v.optString("notes", ""),
                    isDuplicate = false,
                    pairedModelVoiceId = v.optNullableString("pairedModelVoiceId")
                )
            )
        }

        return VoiceRegistrySnapshot(
            generatedAt = generatedAt,
            scannedDirectories = scannedDirs,
            detectedModels = models,
            voices = voices
        )
    }

    fun parseHealthJson(rawJson: String): TtsServerHealth {
        val root = JSONObject(rawJson)
        val models = mutableListOf<String>()
        val arr = root.optJSONArray("downloadedModels") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val m = arr.optString(i)
            if (m.isNotBlank()) models.add(m)
        }
        val summary = root.optJSONObject("summary")
        return TtsServerHealth(
            gatewayReachable = root.optBoolean("ok", false),
            voiceboxConnected = root.optBoolean("voiceboxConnected", false),
            downloadedModels = models,
            synthesizableCount = summary?.optInt("synthesizableVoices", 0) ?: 0,
            sampleOnlyCount = summary?.optInt("audioSamplesOnly", 0) ?: 0,
            errorMessage = root.optNullableString("voiceboxError"),
            cloudConfigured = root.optBoolean("cloudConfigured", false),
            wakingUp = root.optBoolean("wakingUp", false)
        )
    }

    private fun JSONObject.optNullableString(key: String): String? {
        if (isNull(key)) return null
        val value = optString(key, "")
        return value.takeIf { it.isNotBlank() && it != "null" }
    }
}
