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

        val selectedVoiceId = preferences.getString(KEY_SELECTED_VOICE_ID, DEFAULT_VOICE_ID)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_VOICE_ID
        val selectedVoiceName = preferences.getString(KEY_SELECTED_VOICE_NAME, DEFAULT_VOICE_NAME)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_VOICE_NAME
        val selectedVoiceEngine = preferences.getString(KEY_SELECTED_VOICE_ENGINE, DEFAULT_VOICE_ENGINE)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_VOICE_ENGINE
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
            voiceEffect = voiceEffect,
            ttsServerUrl = ttsServerUrl,
            esp32AudioSyncEnabled = esp32AudioSyncEnabled,
            esp32Host = esp32Host
        )
    }

    fun saveVoiceEffect(effect: String) {
        val clean = effect.trim().ifBlank { DEFAULT_VOICE_EFFECT }
        preferences.edit().putString(KEY_VOICE_EFFECT, clean).apply()
    }

    fun saveSelectedVoice(entry: VoiceEntry) {
        val personaLabel = entry.genderDisplay.takeIf { it == "Female" || it == "Male" }
            ?: preferences.getString(KEY_VOICE_PERSONA, DEFAULT_PERSONA)
            ?: DEFAULT_PERSONA
        preferences.edit()
            .putString(KEY_SELECTED_VOICE_ID, entry.id)
            .putString(KEY_SELECTED_VOICE_NAME, entry.name)
            .putString(KEY_SELECTED_VOICE_ENGINE, entry.engine)
            .putString(KEY_VOICE_PERSONA, personaLabel)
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

    companion object {
        const val PREFS_NAME = "lovebot_preferences"
        const val KEY_VOICE_PITCH = "voice_pitch"
        const val KEY_VOICE_SPEED = "voice_speed"
        const val KEY_VOICE_LANGUAGE = "voice_language"
        const val KEY_VOICE_PERSONA = "voice_persona"
        const val KEY_BOT_NAME = "bot_name"
        const val KEY_USER_NICKNAME = "user_nickname"
        const val KEY_MIC_PERMISSION_REQUESTED = "mic_permission_requested"
        const val KEY_PROFILE_ID = "lifestyle_profile_id"
        const val KEY_DEVICE_SECRET = "lovebot_device_secret"

        const val KEY_SELECTED_VOICE_ID = "selected_voice_id"
        const val KEY_SELECTED_VOICE_NAME = "selected_voice_name"
        const val KEY_SELECTED_VOICE_ENGINE = "selected_voice_engine"
        const val KEY_VOICE_EFFECT = "voice_effect"
        const val KEY_TTS_SERVER_URL = "tts_server_url"
        const val KEY_ESP32_AUDIO_SYNC = "esp32_audio_sync_enabled"
        const val KEY_ESP32_HOST = "esp32_host"

        const val DEFAULT_LANGUAGE = "English (US)"
        const val DEFAULT_PERSONA = "Female"
        const val DEFAULT_BOT_NAME = "LoveBot"
        const val DEFAULT_NICKNAME = "Darling"
        const val DEFAULT_VOICE_ID = "kokoro_af_heart"
        const val DEFAULT_VOICE_NAME = "Nasha Female (Heart)"
        const val DEFAULT_VOICE_ENGINE = "kokoro"
        const val DEFAULT_VOICE_EFFECT = "natural"
        const val DEFAULT_TTS_SERVER_URL = "https://nasha-ai.navaneethakrishnan0307.workers.dev"
        const val DEFAULT_ESP32_HOST = "192.168.4.1"

        fun resolveLocale(languageName: String): Locale = when (languageName) {
            "English (US)" -> Locale.US
            "English (UK)" -> Locale.UK
            "Spanish" -> Locale.forLanguageTag("es-ES")
            "French" -> Locale.FRENCH
            "German" -> Locale.GERMAN
            "Japanese" -> Locale.JAPANESE
            "Korean" -> Locale.KOREAN
            "Hindi" -> Locale.forLanguageTag("hi-IN")
            "Tamil" -> Locale.forLanguageTag("ta-IN")
            "Telugu" -> Locale.forLanguageTag("te-IN")
            "Italian" -> Locale.ITALIAN
            "Portuguese" -> Locale.forLanguageTag("pt-BR")
            "Polish" -> Locale.forLanguageTag("pl-PL")
            "Russian" -> Locale.forLanguageTag("ru-RU")
            "Arabic" -> Locale.forLanguageTag("ar-SA")
            "Chinese" -> Locale.SIMPLIFIED_CHINESE
            else -> Locale.US
        }
    }
}
