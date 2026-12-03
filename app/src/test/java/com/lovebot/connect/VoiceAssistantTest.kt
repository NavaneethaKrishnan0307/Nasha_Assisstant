package com.lovebot.connect

import android.content.SharedPreferences
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.AssistantPhase
import com.lovebot.connect.assistant.model.MessageRole
import com.lovebot.connect.assistant.model.MicPermissionState
import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.assistant.network.NashaAiApiService
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiRepository
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.viewmodel.VoiceAssistantViewModel
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceSettingsProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceAssistantTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ------------------------------------------------------------
    // 1. NashaAiApiService + MockWebServer tests
    // ------------------------------------------------------------

    @Test
    fun apiService_postsExactMessageJsonAndParsesReply() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"reply":"Hello! How can I help you?"}""")
        )
        server.start()

        try {
            val api = NashaAiApiService(endpointUrl = server.url("/").toString())
            val outcome = api.sendMessage("Hello LoveBot")

            assertTrue(outcome is NashaAiApiService.ApiOutcome.Success)
            assertEquals(
                "Hello! How can I help you?",
                (outcome as NashaAiApiService.ApiOutcome.Success).reply
            )

            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/", recorded.path)
            assertTrue(recorded.getHeader("Content-Type")?.contains("application/json") == true)
            val sentJson = JSONObject(recorded.body.readUtf8())
            assertEquals("Hello LoveBot", sentJson.getString("message"))
            assertEquals(1, sentJson.length())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun apiService_handlesHttpError() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(502).setBody("Bad Gateway"))
        server.start()

        try {
            val api = NashaAiApiService(endpointUrl = server.url("/").toString())
            val outcome = api.sendMessage("Hi")

            assertTrue(outcome is NashaAiApiService.ApiOutcome.Failure)
            val error = (outcome as NashaAiApiService.ApiOutcome.Failure).error
            assertTrue(error is NashaAiApiService.ApiError.HttpError)
            assertEquals(502, (error as NashaAiApiService.ApiError.HttpError).code)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun apiService_handlesInvalidJson() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("not-json-response"))
        server.start()

        try {
            val api = NashaAiApiService(endpointUrl = server.url("/").toString())
            val outcome = api.sendMessage("Hi")

            assertEquals(
                NashaAiApiService.ApiOutcome.Failure(NashaAiApiService.ApiError.InvalidJson),
                outcome
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun apiService_handlesEmptyOrMissingReply() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"reply":"   "}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))
        server.start()

        try {
            val api = NashaAiApiService(endpointUrl = server.url("/").toString())

            val blankOutcome = api.sendMessage("Hi")
            assertEquals(
                NashaAiApiService.ApiOutcome.Failure(NashaAiApiService.ApiError.EmptyReply),
                blankOutcome
            )

            val missingOutcome = api.sendMessage("Hello again")
            assertEquals(
                NashaAiApiService.ApiOutcome.Failure(NashaAiApiService.ApiError.EmptyReply),
                missingOutcome
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun apiService_handlesTimeout() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        )
        server.start()

        try {
            val fastClient = OkHttpClient.Builder()
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(200, TimeUnit.MILLISECONDS)
                .callTimeout(500, TimeUnit.MILLISECONDS)
                .build()
            val api = NashaAiApiService(
                endpointUrl = server.url("/").toString(),
                httpClient = fastClient
            )
            val outcome = api.sendMessage("Ping")

            assertTrue(outcome is NashaAiApiService.ApiOutcome.Failure)
            val error = (outcome as NashaAiApiService.ApiOutcome.Failure).error
            assertTrue(
                error is NashaAiApiService.ApiError.Timeout ||
                    error is NashaAiApiService.ApiError.NetworkFailure
            )
        } finally {
            server.shutdown()
        }
    }

    // ------------------------------------------------------------
    // 2. NashaAiRepository tests
    // ------------------------------------------------------------

    @Test
    fun repository_returnsNoInternetErrorWhenOffline() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val repo = NashaAiRepository(
                apiService = NashaAiApiService(endpointUrl = server.url("/").toString()),
                isNetworkAvailable = { false }
            )

            val result = repo.sendMessage("Hello LoveBot")

            assertTrue(result is NashaAiResult.Error)
            assertEquals(NashaAiApiService.ApiError.NoInternet, (result as NashaAiResult.Error).cause)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // ------------------------------------------------------------
    // 3. VoiceSettingsProvider tests
    // ------------------------------------------------------------

    @Test
    fun voiceSettingsProvider_readsPreferencesAndComputesPersonaOffsets() {
        val prefs = InMemorySharedPreferences(
            mutableMapOf(
                SharedPrefsVoiceSettingsProvider.KEY_VOICE_PITCH to 1.2f,
                SharedPrefsVoiceSettingsProvider.KEY_VOICE_SPEED to 1.1f,
                SharedPrefsVoiceSettingsProvider.KEY_VOICE_LANGUAGE to "Tamil",
                SharedPrefsVoiceSettingsProvider.KEY_VOICE_PERSONA to "Male",
                SharedPrefsVoiceSettingsProvider.KEY_BOT_NAME to "Nasha",
                SharedPrefsVoiceSettingsProvider.KEY_USER_NICKNAME to "Buddy"
            )
        )
        val provider = SharedPrefsVoiceSettingsProvider(prefs)
        val settings = provider.getVoiceSettings()

        assertEquals("Tamil", settings.languageName)
        assertEquals("ta-IN", settings.languageTag)
        assertEquals("Male", settings.persona)
        assertTrue(settings.isMalePersona)
        assertEquals("Nasha", settings.botName)
        assertEquals("Buddy", settings.userNickname)
        assertEquals(1.2f * 0.65f, settings.effectivePitch, 0.001f)
        assertEquals(1.1f * 0.95f, settings.effectiveSpeed, 0.001f)
    }

    // ------------------------------------------------------------
    // 4. VoiceAssistantViewModel state machine tests
    // ------------------------------------------------------------

    @Test
    fun viewModel_fullVoiceTurnTransitionsExpressionsAndSpeaksReply() = runTest {
        val fakeSpeech = FakeSpeechClient()
        val fakeTts = FakeTtsClient()
        val fakeRepo = FakeAssistantRepository { _, _ ->
            NashaAiResult.Success("Hello! How can I help you?")
        }
        val viewModel = VoiceAssistantViewModel(
            repository = fakeRepo,
            voiceSettingsProvider = FakeVoiceSettingsProvider(VoiceSettings(languageName = "English (US)", languageTag = "en-US")),
            speechClient = fakeSpeech,
            ttsClient = fakeTts,
            happyResetDelayMs = 1500L
        )

        viewModel.syncPermissionState(granted = true, shouldShowRationale = false, hasRequestedBefore = true)
        assertEquals(AssistantPhase.IDLE, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.IDLE, viewModel.uiState.value.robotExpression)
        assertTrue(viewModel.uiState.value.ttsReady)

        // Tap mic -> Listening
        viewModel.onMicButtonClicked()
        assertEquals(AssistantPhase.LISTENING, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.LISTENING, viewModel.uiState.value.robotExpression)
        assertEquals("en-US", fakeSpeech.lastLanguageTag)

        // Partial transcript
        fakeSpeech.emitPartial("Hello")
        assertEquals("Hello", viewModel.uiState.value.partialTranscript)

        // Final transcript -> Thinking -> Speaking
        fakeSpeech.emitFinal("Hello LoveBot")
        advanceUntilIdle()

        assertEquals(AssistantPhase.SPEAKING, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.SPEAKING, viewModel.uiState.value.robotExpression)
        assertEquals("Hello LoveBot", viewModel.uiState.value.lastUserTranscript)
        assertEquals("Hello! How can I help you?", viewModel.uiState.value.lastAssistantReply)
        assertEquals(2, viewModel.uiState.value.messages.size)
        assertEquals(MessageRole.USER, viewModel.uiState.value.messages[0].role)
        assertEquals(MessageRole.ASSISTANT, viewModel.uiState.value.messages[1].role)
        assertEquals("Hello! How can I help you?", fakeTts.lastSpokenText)

        // TTS finishes -> Happy -> Idle after delay
        fakeTts.finishSpeaking()
        assertEquals(AssistantPhase.HAPPY, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.HAPPY, viewModel.uiState.value.robotExpression)

        advanceTimeBy(1500L)
        advanceUntilIdle()
        assertEquals(AssistantPhase.IDLE, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.IDLE, viewModel.uiState.value.robotExpression)
    }

    @Test
    fun viewModel_cancelListeningAndStopSpeakingReturnToIdle() = runTest {
        val fakeSpeech = FakeSpeechClient()
        val fakeTts = FakeTtsClient()
        val fakeRepo = FakeAssistantRepository { _, _ -> NashaAiResult.Success("Sure thing!") }
        val viewModel = VoiceAssistantViewModel(
            repository = fakeRepo,
            voiceSettingsProvider = FakeVoiceSettingsProvider(VoiceSettings()),
            speechClient = fakeSpeech,
            ttsClient = fakeTts
        )
        viewModel.syncPermissionState(granted = true, shouldShowRationale = false, hasRequestedBefore = true)

        // Cancel listening
        viewModel.onMicButtonClicked()
        fakeSpeech.emitPartial("Tell me")
        viewModel.cancelListening()

        assertTrue(fakeSpeech.cancelled)
        assertEquals(AssistantPhase.IDLE, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.IDLE, viewModel.uiState.value.robotExpression)
        assertEquals("", viewModel.uiState.value.partialTranscript)

        // Start another turn and stop TTS mid-speech
        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("Hey")
        advanceUntilIdle()
        assertEquals(AssistantPhase.SPEAKING, viewModel.uiState.value.phase)

        viewModel.stopSpeaking()
        assertTrue(fakeTts.stopped)
        assertEquals(AssistantPhase.IDLE, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.IDLE, viewModel.uiState.value.robotExpression)
    }

    @Test
    fun viewModel_handlesPermissionDeniedAndBackendErrorGracefully() = runTest {
        val fakeSpeech = FakeSpeechClient()
        val fakeTts = FakeTtsClient()
        val fakeRepo = FakeAssistantRepository { _, _ ->
            NashaAiResult.Error(
                userMessage = "No internet connection. Check your Wi-Fi or mobile data and try again.",
                cause = NashaAiApiService.ApiError.NoInternet
            )
        }
        val viewModel = VoiceAssistantViewModel(
            repository = fakeRepo,
            voiceSettingsProvider = FakeVoiceSettingsProvider(VoiceSettings()),
            speechClient = fakeSpeech,
            ttsClient = fakeTts
        )

        // Permission permanently denied
        viewModel.onPermissionResult(granted = false, shouldShowRationale = false)
        assertEquals(MicPermissionState.PERMANENTLY_DENIED, viewModel.uiState.value.micPermissionState)
        viewModel.onMicButtonClicked()
        assertNotNull(viewModel.uiState.value.errorMessage)
        assertEquals(0, fakeSpeech.startCount)

        // Grant permission via result -> starts listening automatically
        viewModel.onPermissionResult(granted = true, shouldShowRationale = false)
        assertEquals(MicPermissionState.GRANTED, viewModel.uiState.value.micPermissionState)
        assertEquals(AssistantPhase.LISTENING, viewModel.uiState.value.phase)

        // Backend error
        fakeSpeech.emitFinal("Check status")
        advanceUntilIdle()

        assertEquals(AssistantPhase.ERROR, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.IDLE, viewModel.uiState.value.robotExpression)
        assertTrue(viewModel.uiState.value.errorMessage?.contains("No internet") == true)

        viewModel.dismissError()
        assertNull(viewModel.uiState.value.errorMessage)
        assertEquals(AssistantPhase.IDLE, viewModel.uiState.value.phase)
    }

    @Test
    fun viewModel_onScreenExitCancelsSpeechAndStopsTts() = runTest {
        val fakeSpeech = FakeSpeechClient()
        val fakeTts = FakeTtsClient()
        val viewModel = VoiceAssistantViewModel(
            repository = FakeAssistantRepository { _, _ -> NashaAiResult.Success("Hi") },
            voiceSettingsProvider = FakeVoiceSettingsProvider(VoiceSettings()),
            speechClient = fakeSpeech,
            ttsClient = fakeTts
        )
        viewModel.syncPermissionState(granted = true, shouldShowRationale = false, hasRequestedBefore = true)
        viewModel.onMicButtonClicked()
        viewModel.onScreenExit()

        assertTrue(fakeSpeech.cancelled)
        assertTrue(fakeTts.stopped)
        assertEquals(AssistantPhase.IDLE, viewModel.uiState.value.phase)
    }

    // ------------------------------------------------------------
    // Test fakes
    // ------------------------------------------------------------

    private class FakeVoiceSettingsProvider(
        private val settings: VoiceSettings
    ) : VoiceSettingsProvider {
        override fun getVoiceSettings(): VoiceSettings = settings
    }

    private class FakeAssistantRepository(
        private val handler: suspend (String, List<AssistantMessage>) -> NashaAiResult
    ) : AssistantRepository {
        override suspend fun sendMessage(
            message: String,
            sessionHistory: List<AssistantMessage>
        ): NashaAiResult = handler(message, sessionHistory)
    }

    private class FakeSpeechClient(
        private val available: Boolean = true
    ) : SpeechClient {
        var startCount = 0
        var lastLanguageTag: String? = null
        var cancelled = false
        var destroyed = false
        private var activeCallbacks: SpeechCallbacks? = null

        override fun isRecognitionAvailable(): Boolean = available

        override fun startListening(languageTag: String, callbacks: SpeechCallbacks) {
            startCount++
            lastLanguageTag = languageTag
            cancelled = false
            activeCallbacks = callbacks
            callbacks.onReadyForSpeech()
        }

        override fun cancelListening() {
            cancelled = true
            activeCallbacks = null
        }

        override fun destroy() {
            destroyed = true
            activeCallbacks = null
        }

        fun emitPartial(text: String) {
            activeCallbacks?.onPartialResult(text)
        }

        fun emitFinal(text: String) {
            activeCallbacks?.onFinalResult(text)
        }
    }

    private class FakeTtsClient : TtsClient {
        var lastSpokenText: String? = null
        var stopped = false
        var shutdownCalled = false
        private var pendingOnDone: (() -> Unit)? = null

        override fun initialize(onReady: (Boolean) -> Unit) {
            onReady(true)
        }

        override fun speak(
            text: String,
            settings: VoiceSettings,
            onStart: () -> Unit,
            onDone: () -> Unit,
            onError: (String) -> Unit
        ) {
            stopped = false
            lastSpokenText = text
            pendingOnDone = onDone
            onStart()
        }

        override fun stop() {
            stopped = true
            pendingOnDone = null
        }

        override fun shutdown() {
            shutdownCalled = true
            pendingOnDone = null
        }

        fun finishSpeaking() {
            val callback = pendingOnDone
            pendingOnDone = null
            callback?.invoke()
        }
    }

    private class InMemorySharedPreferences(
        private val values: MutableMap<String, Any?> = mutableMapOf()
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (values[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            defValues
        override fun getInt(key: String?, defValue: Int): Int = (values[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (values[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (values[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (values[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) values.clear()
                values.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
