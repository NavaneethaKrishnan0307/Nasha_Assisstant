package com.lovebot.connect.assistant.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.cleanTextForSpeech
import java.util.Locale
import java.util.UUID

interface TtsClient {
    fun initialize(onReady: (Boolean) -> Unit)
    fun speak(
        text: String,
        settings: VoiceSettings,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    )
    fun stop()
    fun shutdown()
}

class AndroidTextToSpeechManager(
    context: Context
) : TtsClient {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var isReady: Boolean = false
    private var activeUtteranceId: String? = null
    private var activeOnStart: (() -> Unit)? = null
    private var activeOnDone: (() -> Unit)? = null
    private var activeOnError: ((String) -> Unit)? = null

    override fun initialize(onReady: (Boolean) -> Unit) {
        if (tts != null) {
            mainHandler.post { onReady(isReady) }
            return
        }

        var instance: TextToSpeech? = null
        instance = TextToSpeech(appContext) { status ->
            val success = status == TextToSpeech.SUCCESS
            isReady = success
            if (success) {
                instance?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        mainHandler.post {
                            if (utteranceId == activeUtteranceId) {
                                activeOnStart?.invoke()
                            }
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post {
                            if (utteranceId == activeUtteranceId) {
                                val done = activeOnDone
                                clearCallbacks()
                                done?.invoke()
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post {
                            if (utteranceId == activeUtteranceId) {
                                val err = activeOnError
                                clearCallbacks()
                                err?.invoke("Could not play voice audio on this device.")
                            }
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        mainHandler.post {
                            if (utteranceId == activeUtteranceId) {
                                val err = activeOnError
                                clearCallbacks()
                                err?.invoke("Voice playback error ($errorCode).")
                            }
                        }
                    }
                })
            }
            mainHandler.post { onReady(success) }
        }
        tts = instance
    }

    override fun speak(
        text: String,
        settings: VoiceSettings,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        val engine = tts
        if (engine == null || !isReady) {
            onError("Voice synthesizer is still initializing or unavailable on this device.")
            return
        }

        val cleaned = cleanTextForSpeech(text).ifBlank { text.trim() }
        if (cleaned.isEmpty()) {
            onDone()
            return
        }

        try {
            engine.stop()

            val targetLocale = Locale.forLanguageTag(settings.languageTag)
            val langResult = engine.setLanguage(targetLocale)
            if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                langResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                engine.setLanguage(Locale.US)
            }

            applyPreferredVoicePack(engine, targetLocale, settings.isMalePersona)
            engine.setPitch(settings.effectivePitch)
            engine.setSpeechRate(settings.effectiveSpeed)

            val utteranceId = "lovebot_reply_${UUID.randomUUID()}"
            activeUtteranceId = utteranceId
            activeOnStart = onStart
            activeOnDone = onDone
            activeOnError = onError

            val speakStatus = engine.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (speakStatus == TextToSpeech.ERROR) {
                clearCallbacks()
                onError("Unable to speak the response using device Text-to-Speech.")
            }
        } catch (_: Exception) {
            clearCallbacks()
            onError("Text-to-Speech failed to play audio.")
        }
    }

    override fun stop() {
        clearCallbacks()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    override fun shutdown() {
        clearCallbacks()
        isReady = false
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        } finally {
            tts = null
        }
    }

    private fun applyPreferredVoicePack(
        engine: TextToSpeech,
        selectedLocale: Locale,
        isMalePersona: Boolean
    ) {
        try {
            val allVoices = engine.voices ?: return
            val langVoices = allVoices.filter {
                it.locale.language.equals(selectedLocale.language, ignoreCase = true)
            }
            if (langVoices.isEmpty()) return

            val matchedVoice = if (isMalePersona) {
                langVoices.find { v ->
                    val n = v.name.lowercase()
                    (n.contains("male") || n.contains("-m-") || n.contains("-tac-")) &&
                        !n.contains("female")
                }
            } else {
                langVoices.find { v ->
                    val n = v.name.lowercase()
                    n.contains("female") || n.contains("-f-") || n.contains("-tag-")
                }
            }
            if (matchedVoice != null) {
                engine.voice = matchedVoice
            }
        } catch (_: Exception) {
        }
    }

    private fun clearCallbacks() {
        activeUtteranceId = null
        activeOnStart = null
        activeOnDone = null
        activeOnError = null
    }
}
