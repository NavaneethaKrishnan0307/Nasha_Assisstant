package com.lovebot.connect.assistant.voice

import android.content.SharedPreferences
import com.lovebot.connect.assistant.model.VoiceSettings
import java.util.Locale
import java.util.UUID

interface VoiceSettingsProvider {
    fun getVoiceSettings(): VoiceSettings
    fun getOrCreateProfileId(): String = ""
    fun getOrCreateDeviceSecret(): String = ""
}

class SharedPrefsVoiceSettingsProvider(
    private val preferences: SharedPreferences
) : VoiceSettingsProvider {

    override fun getOrCreateProfileId(): String {
        val existing = preferences.getString(KEY_PROFILE_ID, null)?.trim()
        if (!existing.isNullOrEmpty()) return existing
        val generated = UUID.randomUUID().toString()
        preferences.edit().putString(KEY_PROFILE_ID, generated).apply()
        return generated
    }

    override fun getOrCreateDeviceSecret(): String {
        val existing = preferences.getString(KEY_DEVICE_SECRET, null)?.trim()
        if (!existing.isNullOrEmpty() && existing.length >= 16) return existing
        val generated = "${UUID.randomUUID()}-${UUID.randomUUID().toString().take(8)}"
        preferences.edit().putString(KEY_DEVICE_SECRET, generated).apply()
        return generated
    }

    override fun getVoiceSettings(): VoiceSettings {
        val pitch = preferences.getFloat(KEY_VOICE_PITCH, 1.0f).coerceIn(0.5f, 2.0f)
        val speed = preferences.getFloat(KEY_VOICE_SPEED, 1.0f).coerceIn(0.5f, 2.0f)
        val languageName = preferences.getString(KEY_VOICE_LANGUAGE, DEFAULT_LANGUAGE)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_LANGUAGE
        val persona = preferences.getString(KEY_VOICE_PERSONA, DEFAULT_PERSONA)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_PERSONA
        val botName = preferences.getString(KEY_BOT_NAME, DEFAULT_BOT_NAME)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_BOT_NAME
        val userNickname = preferences.getString(KEY_USER_NICKNAME, DEFAULT_NICKNAME)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_NICKNAME
        val personality = preferences.getString(KEY_PERSONALITY, DEFAULT_PERSONALITY)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_PERSONALITY

        val rawVoiceId = preferences.getString(KEY_SELECTED_VOICE_ID, DEFAULT_VOICE_ID)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_VOICE_ID
        val rawVoiceName = preferences.getString(KEY_SELECTED_VOICE_NAME, DEFAULT_VOICE_NAME)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_VOICE_NAME
        val rawVoiceEngine = preferences.getString(KEY_SELECTED_VOICE_ENGINE, DEFAULT_VOICE_ENGINE)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_VOICE_ENGINE

        val isRemovedVoice = PiperVoiceCatalog.isRemovedVoice(
            voiceId = rawVoiceId,
            voiceName = rawVoiceName,
            engine = rawVoiceEngine
        )
        val piperSpec = if (isRemovedVoice) null else PiperVoiceCatalog.findSpec(rawVoiceId)

        val selectedVoiceId = when {
            isRemovedVoice -> DEFAULT_VOICE_ID
            piperSpec != null -> piperSpec.id
            else -> rawVoiceId
        }
        val selectedVoiceName = when {
            isRemovedVoice -> DEFAULT_VOICE_NAME
            piperSpec != null -> piperSpec.displayName
            else -> rawVoiceName
        }
        val selectedVoiceEngine = when {
            isRemovedVoice -> DEFAULT_VOICE_ENGINE
            piperSpec != null -> ENGINE_PIPER
            else -> rawVoiceEngine
        }

        val rawModelPath = preferences.getString(KEY_SELECTED_VOICE_MODEL_PATH, "") ?: ""
        val selectedVoiceModelPath = if (isRemovedVoice) "" else rawModelPath

        val rawSpeakerId = preferences.getInt(KEY_SELECTED_SPEAKER_ID, Int.MIN_VALUE)
        val selectedSpeakerId = when {
            isRemovedVoice -> KokoroVoiceCatalog.resolveSpeakerId(DEFAULT_VOICE_ID)
            piperSpec != null -> {
                val candidate = if (rawSpeakerId == Int.MIN_VALUE) piperSpec.defaultSpeakerId else rawSpeakerId
                PiperVoiceCatalog.resolveSpeakerId(piperSpec.id, candidate)
            }
            rawSpeakerId != Int.MIN_VALUE -> rawSpeakerId
            else -> KokoroVoiceCatalog.resolveSpeakerId(selectedVoiceId)
        }

        val voiceEffect = preferences.getString(KEY_VOICE_EFFECT, DEFAULT_VOICE_EFFECT)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_VOICE_EFFECT
        val ttsServerUrl = preferences.getString(KEY_TTS_SERVER_URL, DEFAULT_TTS_SERVER_URL)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_TTS_SERVER_URL
        val esp32AudioSyncEnabled = preferences.getBoolean(KEY_ESP32_AUDIO_SYNC, false)
        val esp32Host = preferences.getString(KEY_ESP32_HOST, DEFAULT_ESP32_HOST)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_ESP32_HOST

        return VoiceSettings(
            pitch = pitch,
            speed = speed,
            languageName = languageName,
            languageTag = resolveLocale(languageName).toLanguageTag(),
            persona = persona,
            botName = botName,
            userNickname = userNickname,
            selectedVoiceId = selectedVoiceId,
            selectedVoiceName = selectedVoiceName,
            selectedVoiceEngine = selectedVoiceEngine,
            selectedVoiceModelPath = selectedVoiceModelPath,
            selectedSpeakerId = selectedSpeakerId,
            voiceEffect = voiceEffect,
            ttsServerUrl = ttsServerUrl,
            esp32AudioSyncEnabled = esp32AudioSyncEnabled,
            esp32Host = esp32Host,
            personality = personality
        )
    }

    fun saveVoiceEffect(effect: String) {
        val clean = effect.trim().ifBlank { DEFAULT_VOICE_EFFECT }
        preferences.edit().putString(KEY_VOICE_EFFECT, clean).apply()
    }

    fun saveSelectedVoice(
        entry: VoiceEntry,
        modelPath: String = "",
        speakerId: Int? = null
    ) {
        if (PiperVoiceCatalog.isRemovedVoice(entry.id, entry.name, entry.engine)) {
            return
        }
        val piperSpec = PiperVoiceCatalog.findSpec(entry.id)
        val canonicalId = piperSpec?.id ?: entry.id
        val canonicalName = piperSpec?.displayName ?: entry.name
        val canonicalEngine = if (piperSpec != null) ENGINE_PIPER else entry.engine
        val resolvedSpeakerId = when {
            piperSpec != null -> {
                val base = speakerId ?: piperSpec.defaultSpeakerId
                PiperVoiceCatalog.resolveSpeakerId(piperSpec.id, base)
            }
            speakerId != null -> speakerId
            else -> KokoroVoiceCatalog.resolveSpeakerId(canonicalId)
        }
        val personaLabel = entry.genderDisplay.takeIf { it == "Female" || it == "Male" }
            ?: preferences.getString(KEY_VOICE_PERSONA, DEFAULT_PERSONA)
            ?: DEFAULT_PERSONA
        preferences.edit()
            .putString(KEY_SELECTED_VOICE_ID, canonicalId)
            .putString(KEY_SELECTED_VOICE_NAME, canonicalName)
            .putString(KEY_SELECTED_VOICE_ENGINE, canonicalEngine)
            .putString(KEY_SELECTED_VOICE_MODEL_PATH, modelPath)
            .putInt(KEY_SELECTED_SPEAKER_ID, resolvedSpeakerId)
            .putString(KEY_VOICE_PERSONA, personaLabel)
            .apply()
    }

    fun saveSelectedSpeakerId(voiceId: String, speakerId: Int) {
        val resolved = if (PiperVoiceCatalog.isPiperVoice(voiceId)) {
            PiperVoiceCatalog.resolveSpeakerId(voiceId, speakerId)
        } else {
            speakerId.coerceAtLeast(0)
        }
        preferences.edit()
            .putInt(KEY_SELECTED_SPEAKER_ID, resolved)
            .apply()
    }

    fun updateSelectedVoiceModelPath(modelPath: String) {
        preferences.edit()
            .putString(KEY_SELECTED_VOICE_MODEL_PATH, modelPath)
            .apply()
    }

    /**
     * Synchronizes a Personality selection with LoveBot's active neural voice so selecting a
     * character (e.g. Father, Mother, JARVIS/Professional, Girlfriend, Child) immediately
     * switches the active voice profile across Voice Studio, Bot Identity, Home, and Voice Chat.
     */
    fun savePersonalitySelection(
        personalityName: String,
        greeting: String
    ): PersonalityVoicePreset {
        val preset = personalityVoicePresetFor(personalityName)
        val speakerId = KokoroVoiceCatalog.resolveSpeakerId(preset.voiceId)
        preferences.edit()
            .putString(KEY_PERSONALITY, personalityName)
            .putString(KEY_BOT_GREETING, greeting)
            .putString(KEY_VOICE_PERSONA, preset.personaLabel)
            .putString(KEY_SELECTED_VOICE_ID, preset.voiceId)
            .putString(KEY_SELECTED_VOICE_NAME, preset.voiceName)
            .putString(KEY_SELECTED_VOICE_ENGINE, preset.voiceEngine)
            .putString(KEY_SELECTED_VOICE_MODEL_PATH, "")
            .putInt(KEY_SELECTED_SPEAKER_ID, speakerId)
            .putFloat(KEY_VOICE_PITCH, 1.0f)
            .putString(KEY_VOICE_EFFECT, DEFAULT_VOICE_EFFECT)
            .apply()
        return preset
    }

    /**
     * Persists Bot Identity fields without clobbering the user's selected Voice Studio /
     * Personality voice, pitch, speed, or language preferences.
     */
    fun saveIdentitySettings(
        botName: String,
        userNickname: String,
        botGreeting: String
    ) {
        val cleanBotName = botName.trim().ifBlank { DEFAULT_BOT_NAME }
        val cleanNickname = userNickname.trim().ifBlank { DEFAULT_NICKNAME }
        preferences.edit()
            .putString(KEY_BOT_NAME, cleanBotName)
            .putString(KEY_USER_NICKNAME, cleanNickname)
            .putString(KEY_BOT_GREETING, botGreeting)
            .apply()
    }

    fun saveTtsServerUrl(url: String) {
        val normalized = VoiceRegistryRepository.normalizeBaseUrl(url).ifBlank { DEFAULT_TTS_SERVER_URL }
        preferences.edit().putString(KEY_TTS_SERVER_URL, normalized).apply()
    }

    fun saveEsp32SyncSettings(enabled: Boolean, host: String) {
        preferences.edit()
            .putBoolean(KEY_ESP32_AUDIO_SYNC, enabled)
            .putString(KEY_ESP32_HOST, host.trim().ifBlank { DEFAULT_ESP32_HOST })
            .apply()
    }

    data class PersonalityVoicePreset(
        val voiceId: String,
        val voiceName: String,
        val voiceEngine: String,
        val personaLabel: String
    )

    companion object {
        const val PREFS_NAME = "lovebot_preferences"
        const val KEY_VOICE_PITCH = "voice_pitch"
        const val KEY_VOICE_SPEED = "voice_speed"
        const val KEY_VOICE_LANGUAGE = "voice_language"
        const val KEY_VOICE_PERSONA = "voice_persona"
        const val KEY_PERSONALITY = "personality"
        const val KEY_BOT_NAME = "bot_name"
        const val KEY_USER_NICKNAME = "user_nickname"
        const val KEY_BOT_GREETING = "bot_greeting"
        const val KEY_MIC_PERMISSION_REQUESTED = "mic_permission_requested"
        const val KEY_PROFILE_ID = "lifestyle_profile_id"
        const val KEY_DEVICE_SECRET = "lovebot_device_secret"

        const val KEY_SELECTED_VOICE_ID = "selected_voice_id"
        const val KEY_SELECTED_VOICE_NAME = "selected_voice_name"
        const val KEY_SELECTED_VOICE_ENGINE = "selected_voice_engine"
        const val KEY_SELECTED_VOICE_MODEL_PATH = "selected_voice_model_path"
        const val KEY_SELECTED_SPEAKER_ID = "selected_speaker_id"
        const val KEY_VOICE_EFFECT = "voice_effect"
        const val KEY_TTS_SERVER_URL = "tts_server_url"
        const val KEY_ESP32_AUDIO_SYNC = "esp32_audio_sync_enabled"
        const val KEY_ESP32_HOST = "esp32_host"

        const val ENGINE_KOKORO = "kokoro"
        const val ENGINE_PIPER = "piper"

        const val DEFAULT_LANGUAGE = "English (US)"
        const val DEFAULT_PERSONA = "Female"
        const val DEFAULT_PERSONALITY = "Mother"
        const val DEFAULT_BOT_NAME = "LoveBot"
        const val DEFAULT_NICKNAME = "Darling"
        const val DEFAULT_VOICE_ID = "kokoro_af_heart"
        const val DEFAULT_VOICE_NAME = "Nasha Heart"
        const val DEFAULT_VOICE_ENGINE = ENGINE_KOKORO
        const val DEFAULT_VOICE_EFFECT = "natural"
        const val DEFAULT_TTS_SERVER_URL = "https://nasha-ai.navaneethakrishnan0307.workers.dev"
        const val DEFAULT_ESP32_HOST = "192.168.4.1"

        fun personalityVoicePresetFor(personalityName: String): PersonalityVoicePreset {
            return when (personalityName.trim().lowercase()) {
                "father" -> PersonalityVoicePreset("kokoro_am_michael", "Michael", "kokoro", "Male")
                "grandfather" -> PersonalityVoicePreset("kokoro_am_adam", "Adam", "kokoro", "Male")
                "boy" -> PersonalityVoicePreset("kokoro_am_liam", "Liam", "kokoro", "Male")
                "funny" -> PersonalityVoicePreset("kokoro_am_puck", "Puck", "kokoro", "Male")
                "playful" -> PersonalityVoicePreset("kokoro_am_eric", "Eric", "kokoro", "Male")
                "professional" -> PersonalityVoicePreset("kokoro_bm_george_jarvis", "JARVIS AI", "kokoro", "Male")
                "girlfriend" -> PersonalityVoicePreset("kokoro_af_bella", "Bella", "kokoro", "Female")
                "lady" -> PersonalityVoicePreset("kokoro_bf_emma", "Emma", "kokoro", "Female")
                "grandmother" -> PersonalityVoicePreset("kokoro_bf_isabella", "Isabella", "kokoro", "Female")
                "child", "small baby" -> PersonalityVoicePreset("kokoro_af_sky", "Sky", "kokoro", "Female")
                "girl" -> PersonalityVoicePreset("kokoro_af_nova", "Nova", "kokoro", "Female")
                "friendly" -> PersonalityVoicePreset("kokoro_af_sarah", "Sarah", "kokoro", "Female")
                "romantic" -> PersonalityVoicePreset("kokoro_bf_lily", "Lily", "kokoro", "Female")
                "calm" -> PersonalityVoicePreset("kokoro_af_nicole", "Nicole", "kokoro", "Female")
                else -> PersonalityVoicePreset(DEFAULT_VOICE_ID, DEFAULT_VOICE_NAME, DEFAULT_VOICE_ENGINE, "Female")
            }
        }

        fun resolveLocale(languageName: String): Locale = when (languageName) {
            "English (US)" -> Locale.US
            "English (UK)" -> Locale.UK
            "Spanish" -> Locale.forLanguageTag("es-ES")
            "French" -> Locale.FRANCE
            "German" -> Locale.GERMANY
            "Japanese" -> Locale.JAPAN
            "Korean" -> Locale.KOREA
            "Hindi" -> Locale.forLanguageTag("hi-IN")
            "Tamil" -> Locale.forLanguageTag("ta-IN")
            "Telugu" -> Locale.forLanguageTag("te-IN")
            "Italian" -> Locale.ITALY
            "Portuguese" -> Locale.forLanguageTag("pt-BR")
            "Polish" -> Locale.forLanguageTag("pl-PL")
            "Russian" -> Locale.forLanguageTag("ru-RU")
            "Arabic" -> Locale.forLanguageTag("ar-SA")
            "Chinese" -> Locale.SIMPLIFIED_CHINESE
            else -> Locale.US
        }
    }
}
