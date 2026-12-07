package com.lovebot.connect.assistant.voice

import android.content.SharedPreferences
import com.lovebot.connect.assistant.model.VoiceSettings
import java.util.Locale
import java.util.UUID

interface VoiceSettingsProvider {
    fun getVoiceSettings(): VoiceSettings
    fun getOrCreateProfileId(): String = ""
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

        return VoiceSettings(
            pitch = pitch,
            speed = speed,
            languageName = languageName,
            languageTag = resolveLocale(languageName).toLanguageTag(),
            persona = persona,
            botName = botName,
            userNickname = userNickname
        )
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

        const val DEFAULT_LANGUAGE = "English (US)"
        const val DEFAULT_PERSONA = "Female"
        const val DEFAULT_BOT_NAME = "LoveBot"
        const val DEFAULT_NICKNAME = "Darling"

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
