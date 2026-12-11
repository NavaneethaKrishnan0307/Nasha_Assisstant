package com.lovebot.connect.assistant.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.cleanTextForSpeech
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

interface StreamingTtsSession {
    fun enqueueChunk(chunkText: String)
    fun finishInput()
    fun cancel()
}

interface TtsClient {
    fun initialize(onReady: (Boolean) -> Unit)
    fun speak(
        text: String,
        settings: VoiceSettings,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    )

    fun startStreamingSession(
        settings: VoiceSettings,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ): StreamingTtsSession {
        val buffer = StringBuilder()
        val cancelled = AtomicBoolean(false)
        return object : StreamingTtsSession {
            override fun enqueueChunk(chunkText: String) {
                if (cancelled.get() || chunkText.isBlank()) return
                synchronized(buffer) {
                    if (buffer.isNotEmpty()) buffer.append(' ')
                    buffer.append(chunkText.trim())
                }
            }

            override fun finishInput() {
                if (cancelled.get()) return
                val full = synchronized(buffer) { buffer.toString().trim() }
                if (full.isEmpty()) {
                    onDone()
                } else {
                    speak(full, settings, onStart, onDone, onError)
                }
            }

            override fun cancel() {
                cancelled.set(true)
                stop()
            }
        }
    }

    fun stop()
    fun shutdown()
}

/**
 * Sanitizes assistant text for Text-to-Speech so the bot does not speak
 * slashes (/), stars (*), operators, markdown syntax, URLs, or emojis,
 * while preserving all Unicode letters, combining vowel signs/diacritics, digits,
 * and multilingual punctuation (English, Japanese, Tamil, Hindi, Telugu, Korean,
 * Arabic, Russian, Chinese, European accents, etc.).
 */
fun cleanBotSpeechText(text: String): String {
    return cleanTextForSpeech(text)
        // Keep link label, drop URL
        .replace(Regex("\\[([^]]+)]\\((?:https?://|www\\.)[^)]+\\)", RegexOption.IGNORE_CASE), "$1")
        // Strip bare URLs so TTS does not read slashes or protocols
        .replace(Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE), "")
        // Strip markdown code fences and backticks
        .replace(Regex("```[A-Za-z0-9_-]*"), " ")
        .replace("`", "")
        // Convert rupee and percent symbols next to digits into spoken words
        .replace(Regex("₹\\s*(?=\\d)"), "rupees ")
        .replace(Regex("(\\d)\\s*%"), "$1 percent")
        // Strip stars/asterisks without gluing numbers together
        .replace(Regex("(?<=\\d)\\s*\\*+\\s*(?=\\d)"), " ")
        .replace(Regex("\\*+"), "")
        // Convert underscores between words to spaces and drop formatting underscores
        .replace(Regex("(?<=[\\p{L}\\p{N}])_+(?=[\\p{L}\\p{N}])"), " ")
        .replace(Regex("_+"), "")
        // Replace slashes and backslashes with spaces (e.g., AC/Non-AC -> AC Non AC)
        .replace(Regex("[/\\\\]+"), " ")
        // Keep colons only inside numeric times like 10:30
        .replace(Regex("(?<!\\d):(?=[ \\t])"), "")
        .replace(Regex("(?<!\\d):|:(?!\\d)"), " ")
        // Replace operators and special formatting symbols with spaces
        .replace(Regex("[+\\-=<>|~^@#$%&;()\\[\\]{}\"`•·★☆→←↓↑✓✔✕✖™®©–—]"), " ")
        // Collapse ellipsis / repeated dots and remove stray non-sentence dots
        .replace(Regex("\\.{2,}"), ".")
        .replace(Regex("(?<![\\p{L}\\p{N}])\\.|\\.(?!\\s|$|[?!,。！？।؟]|\\d)"), " ")
        // Keep apostrophes only for contractions/possessives inside words
        .replace(Regex("(?<![\\p{L}])['’]|(?<![\\p{L}]s)['’](?![\\p{L}])"), " ")
        // Preserve all Unicode letters (\p{L}), combining marks (\p{M}), digits (\p{N}),
        // and standard + multilingual sentence/clause punctuation while dropping stray symbols/emojis
        .replace(Regex("[^\\p{L}\\p{M}\\p{N}.,?!':;。！？、，।؟،؛・ー\\s]"), "")
        // Normalize spacing and remove stray punctuation left after symbol removal
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex(" +([.,?!。！？、，।؟،؛])"), "$1")
        .replace(Regex("(?m)^[.,?!:。！？、，।؟،؛\\s]+"), "")
        .replace(Regex("[ \\t]+(\\r?\\n)[ \\t]*"), "$1")
        .replace(Regex("(\\r?\\n){3,}"), "\n\n")
        .trim()
}

class AndroidTextToSpeechManager(
    context: Context
) : TtsClient {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var tts: TextToSpeech? = null

    @Volatile
    private var isReady: Boolean = false

    @Volatile
    private var isInitializing: Boolean = false
    private val pendingReadyCallbacks = mutableListOf<(Boolean) -> Unit>()

    private var activeSessionId: String? = null
    private val queuedUtteranceIds = ArrayDeque<String>()
    private var inputFinished: Boolean = true
    private var startedNotified: Boolean = false
    private var activeOnStart: (() -> Unit)? = null
    private var activeOnDone: (() -> Unit)? = null
    private var activeOnError: ((String) -> Unit)? = null

    override fun initialize(onReady: (Boolean) -> Unit) {
        synchronized(lock) {
            if (tts != null && isReady) {
                mainHandler.post { onReady(true) }
                return
            }
            pendingReadyCallbacks.add(onReady)
            if (isInitializing) return
            isInitializing = true
        }

        var instance: TextToSpeech? = null
        instance = TextToSpeech(appContext) { status ->
            val success = status == TextToSpeech.SUCCESS
            if (success) {
                instance?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        val callback: (() -> Unit)? = synchronized(lock) {
                            if (utteranceId != null && queuedUtteranceIds.contains(utteranceId) && !startedNotified) {
                                startedNotified = true
                                activeOnStart
                            } else {
                                null
                            }
                        }
                        if (callback != null) {
                            mainHandler.post { callback() }
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        val doneCallback: (() -> Unit)? = synchronized(lock) {
                            if (utteranceId == null || !queuedUtteranceIds.remove(utteranceId)) {
                                null
                            } else if (inputFinished && queuedUtteranceIds.isEmpty()) {
                                val done = activeOnDone
                                clearCallbacksLocked()
                                done
                            } else {
                                null
                            }
                        }
                        if (doneCallback != null) {
                            mainHandler.post { doneCallback() }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        handleUtteranceError(utteranceId, "Could not play voice audio on this device.")
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        handleUtteranceError(utteranceId, "Voice playback error ($errorCode).")
                    }
                })
            }

            val callbacksToNotify: List<(Boolean) -> Unit> = synchronized(lock) {
                isReady = success
                isInitializing = false
                if (!success) {
                    try {
                        instance?.shutdown()
                    } catch (_: Exception) {
                    }
                    tts = null
                }
                pendingReadyCallbacks.toList().also { pendingReadyCallbacks.clear() }
            }
            mainHandler.post {
                callbacksToNotify.forEach { it(success) }
            }
        }
        synchronized(lock) {
            if (tts == null) {
                tts = instance
            }
        }
    }

    private fun handleUtteranceError(utteranceId: String?, message: String) {
        val errCallback: ((String) -> Unit)? = synchronized(lock) {
            if (utteranceId != null && queuedUtteranceIds.contains(utteranceId)) {
                val err = activeOnError
                clearCallbacksLocked()
                err
            } else {
                null
            }
        }
        if (errCallback != null) {
            mainHandler.post { errCallback(message) }
        }
    }

    override fun speak(
        text: String,
        settings: VoiceSettings,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        val session = startStreamingSession(settings, onStart, onDone, onError)
        SpeechChunker.chunkAll(text).forEach { chunk ->
            session.enqueueChunk(chunk)
        }
        session.finishInput()
    }

    override fun startStreamingSession(
        settings: VoiceSettings,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ): StreamingTtsSession {
        stop()

        val sessionToken = UUID.randomUUID().toString()
        synchronized(lock) {
            activeSessionId = sessionToken
            queuedUtteranceIds.clear()
            inputFinished = false
            startedNotified = false
            activeOnStart = onStart
            activeOnDone = onDone
            activeOnError = onError
        }

        val sessionLock = Any()
        val bufferedBeforeReady = mutableListOf<String>()
        var cancelled = false
        var engineConfigured = false
        var hasSpokenAnyChunk = false
        var failed = false
        var readyReceived = isReady && tts != null

        fun configureAndSpeakChunk(chunk: String): Boolean {
            val engine = tts ?: return false
            if (!engineConfigured) {
                val targetLocale = Locale.forLanguageTag(settings.languageTag)
                val langError = configureEngineLanguage(engine, targetLocale, settings.languageName)
                if (langError != null) {
                    val errCb = synchronized(lock) {
                        val cb = activeOnError
                        clearCallbacksLocked()
                        cb
                    }
                    failed = true
                    mainHandler.post { errCb?.invoke(langError) }
                    return false
                }
                applyPreferredVoicePack(engine, targetLocale, settings.isMalePersona)
                // Avoid legacy 0.65x robotic Male distortion; only apply novelty pitch/speed when
                // user isn't using a Voice Studio voice and explicitly selected a novelty persona.
                val useNoveltyPersona = settings.selectedVoiceId.isBlank() &&
                    settings.persona in NOVELTY_PERSONAS
                val pitchToApply = if (useNoveltyPersona) settings.effectivePitch else settings.pitch
                val speedToApply = if (useNoveltyPersona) settings.effectiveSpeed else settings.speed
                engine.setPitch(pitchToApply.coerceIn(0.5f, 2.0f))
                engine.setSpeechRate(speedToApply.coerceIn(0.5f, 2.0f))
                engineConfigured = true
            }

            val utteranceId = "lovebot_chunk_${UUID.randomUUID()}"
            val queueMode = if (!hasSpokenAnyChunk) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            synchronized(lock) {
                if (activeSessionId != sessionToken) return false
                queuedUtteranceIds.addLast(utteranceId)
            }
            val speakStatus = engine.speak(chunk, queueMode, null, utteranceId)
            if (speakStatus == TextToSpeech.ERROR) {
                val errCb = synchronized(lock) {
                    queuedUtteranceIds.remove(utteranceId)
                    val cb = activeOnError
                    clearCallbacksLocked()
                    cb
                }
                failed = true
                mainHandler.post {
                    errCb?.invoke("Unable to speak ${settings.languageName} using device Text-to-Speech.")
                }
                return false
            }
            hasSpokenAnyChunk = true
            return true
        }

        fun checkCompletionIfFinished() {
            val doneCb: (() -> Unit)? = synchronized(lock) {
                if (activeSessionId == sessionToken && inputFinished && queuedUtteranceIds.isEmpty()) {
                    val done = activeOnDone
                    clearCallbacksLocked()
                    done
                } else {
                    null
                }
            }
            if (doneCb != null) {
                mainHandler.post { doneCb() }
            }
        }

        if (!readyReceived) {
            initialize { ready ->
                synchronized(sessionLock) {
                    if (cancelled || activeSessionId != sessionToken) return@initialize
                    if (!ready) {
                        failed = true
                        val errCb = synchronized(lock) {
                            val cb = activeOnError
                            clearCallbacksLocked()
                            cb
                        }
                        mainHandler.post {
                            errCb?.invoke("System Text-to-Speech is unavailable on this device.")
                        }
                        return@initialize
                    }
                    readyReceived = true
                    val copy = bufferedBeforeReady.toList()
                    bufferedBeforeReady.clear()
                    for (chunk in copy) {
                        if (!configureAndSpeakChunk(chunk)) return@initialize
                    }
                    if (inputFinished) {
                        checkCompletionIfFinished()
                    }
                }
            }
        }

        return object : StreamingTtsSession {
            override fun enqueueChunk(chunkText: String) {
                val cleaned = cleanBotSpeechText(chunkText)
                if (cleaned.isEmpty()) return
                synchronized(sessionLock) {
                    if (cancelled || failed || activeSessionId != sessionToken) return
                    if (!readyReceived) {
                        bufferedBeforeReady.add(cleaned)
                    } else {
                        configureAndSpeakChunk(cleaned)
                    }
                }
            }

            override fun finishInput() {
                synchronized(sessionLock) {
                    if (cancelled || failed || activeSessionId != sessionToken) return
                    synchronized(lock) {
                        inputFinished = true
                    }
                    if (readyReceived) {
                        checkCompletionIfFinished()
                    }
                }
            }

            override fun cancel() {
                synchronized(sessionLock) {
                    cancelled = true
                    bufferedBeforeReady.clear()
                }
                stopIfActive(sessionToken)
            }
        }
    }

    private fun configureEngineLanguage(
        engine: TextToSpeech,
        targetLocale: Locale,
        languageName: String
    ): String? {
        var langResult = engine.setLanguage(targetLocale)
        if (langResult == TextToSpeech.LANG_MISSING_DATA ||
            langResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            val languageOnlyLocale = Locale.forLanguageTag(targetLocale.language)
            langResult = engine.setLanguage(languageOnlyLocale)
        }
        if (langResult == TextToSpeech.LANG_MISSING_DATA ||
            langResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            return "Voice data for $languageName (${targetLocale.toLanguageTag()}) is not installed on this phone. Install $languageName in Android Text-to-Speech Settings."
        }
        return null
    }

    private fun stopIfActive(sessionToken: String) {
        val shouldStop = synchronized(lock) {
            if (activeSessionId == sessionToken) {
                clearCallbacksLocked()
                true
            } else {
                false
            }
        }
        if (shouldStop) {
            try {
                tts?.stop()
            } catch (_: Exception) {
            }
        }
    }

    override fun stop() {
        synchronized(lock) {
            clearCallbacksLocked()
        }
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    override fun shutdown() {
        synchronized(lock) {
            clearCallbacksLocked()
            isReady = false
            isInitializing = false
            pendingReadyCallbacks.clear()
        }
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

            val countryVoices = if (selectedLocale.country.isNotBlank()) {
                langVoices.filter {
                    it.locale.country.equals(selectedLocale.country, ignoreCase = true)
                }.ifEmpty { langVoices }
            } else {
                langVoices
            }

            val nonNetworkFirst = countryVoices.sortedBy { it.isNetworkConnectionRequired }

            val matchedVoice = if (isMalePersona) {
                nonNetworkFirst.find { v ->
                    val n = v.name.lowercase()
                    (n.contains("male") || n.contains("-m-") || n.contains("-tac-") || n.contains("#male")) &&
                        !n.contains("female")
                }
            } else {
                nonNetworkFirst.find { v ->
                    val n = v.name.lowercase()
                    n.contains("female") || n.contains("-f-") || n.contains("-tag-") || n.contains("#female")
                }
            } ?: nonNetworkFirst.firstOrNull()

            if (matchedVoice != null) {
                engine.voice = matchedVoice
            }
        } catch (_: Exception) {
        }
    }

    private fun clearCallbacksLocked() {
        activeSessionId = null
        queuedUtteranceIds.clear()
        inputFinished = true
        startedNotified = false
        activeOnStart = null
        activeOnDone = null
        activeOnError = null
    }

    companion object {
        private val NOVELTY_PERSONAS = setOf("Child", "Small Baby", "Cute Robot", "Soft Whisper")
    }
}
