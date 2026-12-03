package com.lovebot.connect.assistant.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

interface SpeechCallbacks {
    fun onReadyForSpeech()
    fun onPartialResult(text: String)
    fun onFinalResult(text: String)
    fun onError(message: String, isRecoverableNoSpeech: Boolean)
}

interface SpeechClient {
    fun isRecognitionAvailable(): Boolean
    fun startListening(languageTag: String, callbacks: SpeechCallbacks)
    fun cancelListening()
    fun destroy()
}

class AndroidSpeechRecognitionManager(
    context: Context
) : SpeechClient {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var activeSessionId: Long = 0L

    override fun isRecognitionAvailable(): Boolean {
        return try {
            SpeechRecognizer.isRecognitionAvailable(appContext)
        } catch (_: Exception) {
            false
        }
    }

    override fun startListening(languageTag: String, callbacks: SpeechCallbacks) {
        runOnMain {
            if (!isRecognitionAvailable()) {
                callbacks.onError(
                    "Speech recognition is not available on this device. Install or enable Google Speech Services.",
                    isRecoverableNoSpeech = false
                )
                return@runOnMain
            }

            val sessionId = ++activeSessionId
            destroyRecognizerInternal()

            val recognizer = try {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            } catch (_: Exception) {
                callbacks.onError(
                    "Unable to start microphone speech recognition on this device.",
                    isRecoverableNoSpeech = false
                )
                return@runOnMain
            }

            speechRecognizer = recognizer
            var deliveredTerminal = false

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (sessionId == activeSessionId && !deliveredTerminal) {
                        callbacks.onReadyForSpeech()
                    }
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    if (sessionId != activeSessionId || deliveredTerminal) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotEmpty()) {
                        callbacks.onPartialResult(partial)
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (sessionId != activeSessionId || deliveredTerminal) return
                    deliveredTerminal = true
                    val recognized = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (recognized.isEmpty()) {
                        callbacks.onError(
                            "I didn't hear anything. Tap the mic and try again.",
                            isRecoverableNoSpeech = true
                        )
                    } else {
                        callbacks.onFinalResult(recognized)
                    }
                }

                override fun onError(error: Int) {
                    if (sessionId != activeSessionId || deliveredTerminal) return
                    deliveredTerminal = true
                    val (message, isNoSpeech) = mapSpeechError(error)
                    callbacks.onError(message, isNoSpeech)
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                if (languageTag.isNotBlank()) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                }
            }

            try {
                recognizer.startListening(intent)
            } catch (_: Exception) {
                deliveredTerminal = true
                destroyRecognizerInternal()
                callbacks.onError(
                    "Could not start listening. Please check microphone permissions.",
                    isRecoverableNoSpeech = false
                )
            }
        }
    }

    override fun cancelListening() {
        runOnMain {
            activeSessionId++
            try {
                speechRecognizer?.cancel()
            } catch (_: Exception) {
            }
            destroyRecognizerInternal()
        }
    }

    override fun destroy() {
        runOnMain {
            activeSessionId++
            destroyRecognizerInternal()
        }
    }

    private fun destroyRecognizerInternal() {
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        } finally {
            speechRecognizer = null
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun mapSpeechError(errorCode: Int): Pair<String, Boolean> = when (errorCode) {
        SpeechRecognizer.ERROR_NO_MATCH ->
            "I didn't catch that. Tap the mic and try speaking clearly." to true
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
            "Listening timed out before speech was detected. Tap the mic to try again." to true
        SpeechRecognizer.ERROR_AUDIO ->
            "Microphone audio error. Make sure no other app is using the mic." to false
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Microphone permission is required to listen." to false
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Speech recognition needs a network connection or offline language pack." to false
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            "Speech recognizer is busy right now. Please wait a moment and tap again." to false
        SpeechRecognizer.ERROR_SERVER ->
            "Speech recognition service encountered an error. Please try again." to false
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "Selected language is not available for speech recognition on this phone." to false
        SpeechRecognizer.ERROR_CLIENT ->
            "Listening stopped." to true
        else ->
            "Speech recognition error ($errorCode). Please try again." to false
    }
}
