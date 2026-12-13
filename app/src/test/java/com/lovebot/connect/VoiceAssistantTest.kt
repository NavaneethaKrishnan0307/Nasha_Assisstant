package com.lovebot.connect

import android.content.SharedPreferences
import com.lovebot.connect.assistant.device.DeviceActionExecutionResult
import com.lovebot.connect.assistant.device.DeviceActionExecutor
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.AssistantPhase
import com.lovebot.connect.assistant.model.DeviceActionCommand
import com.lovebot.connect.assistant.model.MessageRole
import com.lovebot.connect.assistant.model.MicPermissionState
import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.assistant.network.NashaAiApiService
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiRepository
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.repository.NashaAiStreamResult
import com.lovebot.connect.assistant.viewmodel.VoiceAssistantViewModel
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechChunker
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.StreamingTtsSession
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceSettingsProvider
import com.lovebot.connect.assistant.voice.cleanBotSpeechText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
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
import org.junit.Assert.assertFalse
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

    @Test
    fun repository_forwardsSessionHistoryWhenPresent() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"reply":"Your favourite colour is blue."}""")
        )
        server.start()

        try {
            val repo = NashaAiRepository(
                apiService = NashaAiApiService(endpointUrl = server.url("/").toString()),
                isNetworkAvailable = { true }
            )
            val history = listOf(
                AssistantMessage(id = "1", role = MessageRole.USER, text = "My favourite colour is blue."),
                AssistantMessage(id = "2", role = MessageRole.ASSISTANT, text = "Got it, blue."),
                AssistantMessage(id = "3", role = MessageRole.USER, text = "What is my favourite colour?")
            )

            val result = repo.sendMessage("What is my favourite colour?", history)
            assertTrue(result is NashaAiResult.Success)

            val recorded = server.takeRequest()
            val sentJson = JSONObject(recorded.body.readUtf8())
            assertEquals("What is my favourite colour?", sentJson.getString("message"))
            val sentHistory = sentJson.getJSONArray("history")
            assertEquals(2, sentHistory.length())
            assertEquals("user", sentHistory.getJSONObject(0).getString("role"))
            assertEquals("My favourite colour is blue.", sentHistory.getJSONObject(0).getString("content"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun viewModel_handlesVoiceSpeedAndRepeatLastSentenceSlowlyLocally() = runTest {
        val fakeSpeech = FakeSpeechClient()
        val fakeTts = FakeTtsClient()
        var backendCalls = 0
        val viewModel = VoiceAssistantViewModel(
            repository = FakeAssistantRepository { _, _ ->
                backendCalls++
                NashaAiResult.Success("First sentence here. Second sentence to repeat.")
            },
            voiceSettingsProvider = FakeVoiceSettingsProvider(VoiceSettings(speed = 1.0f)),
            speechClient = fakeSpeech,
            ttsClient = fakeTts,
            happyResetDelayMs = 0L
        )
        viewModel.syncPermissionState(granted = true, shouldShowRationale = false, hasRequestedBefore = true)

        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("Tell me two sentences")
        advanceUntilIdle()
        fakeTts.finishSpeaking()
        assertEquals(1, backendCalls)

        // Speed up locally
        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("Can you speak faster?")
        advanceUntilIdle()
        assertEquals(1, backendCalls)
        assertTrue((fakeTts.lastSettings?.speed ?: 1.0f) > 1.1f)
        fakeTts.finishSpeaking()

        // Repeat last sentence slowly locally
        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("Repeat the last sentence slowly.")
        advanceUntilIdle()
        assertEquals(1, backendCalls)
        assertEquals("Second sentence to repeat.", fakeTts.lastSpokenText)
        assertTrue((fakeTts.lastSettings?.speed ?: 1.0f) < (viewModel.uiState.value.voiceSettings.speed))
    }

    @Test
    fun viewModel_persistsLongTermMemoryAcrossNewConversationAndUpdatesColour() = runTest {
        val fakeSpeech = FakeSpeechClient()
        val fakeTts = FakeTtsClient()
        var lastCapturedMemory = ""
        val viewModel = VoiceAssistantViewModel(
            repository = object : AssistantRepository {
                override suspend fun sendMessage(
                    message: String,
                    sessionHistory: List<AssistantMessage>
                ): NashaAiResult = NashaAiResult.Success("ok")

                override suspend fun sendMessage(
                    message: String,
                    sessionHistory: List<AssistantMessage>,
                    memoryContext: String
                ): NashaAiResult {
                    lastCapturedMemory = memoryContext
                    return NashaAiResult.Success("Remembered: $memoryContext")
                }
            },
            voiceSettingsProvider = FakeVoiceSettingsProvider(VoiceSettings()),
            speechClient = fakeSpeech,
            ttsClient = fakeTts,
            happyResetDelayMs = 0L
        )
        viewModel.syncPermissionState(granted = true, shouldShowRationale = false, hasRequestedBefore = true)

        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("My name is Alex. I live in Chennai. My favourite colour is blue. My birthday is January 15. Remember these details.")
        advanceUntilIdle()
        fakeTts.finishSpeaking()

        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("Change my favourite colour from blue to black.")
        advanceUntilIdle()
        fakeTts.finishSpeaking()

        // Start a brand-new conversation (clears messages, keeps long-term memory)
        viewModel.clearConversation()
        assertTrue(viewModel.uiState.value.messages.isEmpty())

        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("Tell me what personal details I previously shared with you.")
        advanceUntilIdle()

        assertTrue(lastCapturedMemory.contains("Alex"))
        assertTrue(lastCapturedMemory.contains("Chennai"))
        assertTrue(lastCapturedMemory.contains("black"))
        assertTrue(!lastCapturedMemory.contains("blue"))
        assertTrue(lastCapturedMemory.contains("January 15"))
    }

    @Test
    fun apiService_parsesOptionalDeviceActionPayload() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "reply": "Alarm set for 6:30 AM.",
                      "deviceAction": {
                        "type": "set_alarm",
                        "hour": 6,
                        "minute": 30,
                        "label": "Gym"
                      }
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "reply": "Flashlight turned on.",
                      "deviceAction": {
                        "type": "toggle_flashlight",
                        "enabled": true
                      }
                    }
                    """.trimIndent()
                )
        )
        server.start()

        try {
            val api = NashaAiApiService(endpointUrl = server.url("/").toString())

            val alarmOutcome = api.sendMessage("Set an alarm for 6:30 AM labeled Gym")
            assertTrue(alarmOutcome is NashaAiApiService.ApiOutcome.Success)
            val alarmSuccess = alarmOutcome as NashaAiApiService.ApiOutcome.Success
            assertEquals("Alarm set for 6:30 AM.", alarmSuccess.reply)
            assertEquals("set_alarm", alarmSuccess.deviceAction?.type)
            assertEquals(6, alarmSuccess.deviceAction?.hour)
            assertEquals(30, alarmSuccess.deviceAction?.minute)
            assertEquals("Gym", alarmSuccess.deviceAction?.label)

            val torchOutcome = api.sendMessage("Turn on the flashlight")
            assertTrue(torchOutcome is NashaAiApiService.ApiOutcome.Success)
            val torchSuccess = torchOutcome as NashaAiApiService.ApiOutcome.Success
            assertEquals("toggle_flashlight", torchSuccess.deviceAction?.type)
            assertEquals(true, torchSuccess.deviceAction?.enabled)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun viewModel_executesDeviceActionAndHandlesFailureOrContactsPermission() = runTest {
        val fakeSpeech = FakeSpeechClient()
        val fakeTts = FakeTtsClient()
        val executedActions = mutableListOf<DeviceActionCommand>()
        var nextActionResult: DeviceActionExecutionResult = DeviceActionExecutionResult.Executed()
        var nextRepoAction = DeviceActionCommand(type = "set_alarm", hour = 6, minute = 30, label = "Gym")
        var nextRepoReply = "Alarm set for 6:30 AM."

        val fakeExecutor = DeviceActionExecutor { action ->
            executedActions.add(action)
            nextActionResult
        }

        val viewModel = VoiceAssistantViewModel(
            repository = FakeAssistantRepository { _, _ ->
                NashaAiResult.Success(reply = nextRepoReply, deviceAction = nextRepoAction)
            },
            voiceSettingsProvider = FakeVoiceSettingsProvider(VoiceSettings()),
            speechClient = fakeSpeech,
            ttsClient = fakeTts,
            happyResetDelayMs = 0L,
            deviceActionExecutor = fakeExecutor
        )
        viewModel.syncPermissionState(granted = true, shouldShowRationale = false, hasRequestedBefore = true)

        // 1. Successful execution speaks backend confirmation
        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("Set an alarm for 6:30 AM labeled Gym")
        advanceUntilIdle()
        assertEquals(1, executedActions.size)
        assertEquals("set_alarm", executedActions[0].type)
        assertEquals("Alarm set for 6:30 AM.", fakeTts.lastSpokenText)
        fakeTts.finishSpeaking()

        // 2. Failed execution speaks error reason instead of falsely confirming
        nextRepoAction = DeviceActionCommand(type = "open_app", appName = "UnknownApp")
        nextRepoReply = "Opening UnknownApp."
        nextActionResult = DeviceActionExecutionResult.Failed("I couldn't find UnknownApp installed on this device.")
        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("Open UnknownApp")
        advanceUntilIdle()
        assertEquals("I couldn't find UnknownApp installed on this device.", fakeTts.lastSpokenText)
        fakeTts.finishSpeaking()

        // 3. NeedsContactsPermission sets pending action, then retries when granted
        val callAction = DeviceActionCommand(type = "make_call", contactName = "Mom")
        nextRepoAction = callAction
        nextRepoReply = "Calling Mom."
        nextActionResult = DeviceActionExecutionResult.NeedsContactsPermission(callAction)
        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("Call Mom")
        advanceUntilIdle()
        assertEquals(callAction, viewModel.uiState.value.pendingContactsPermissionAction)
        assertTrue(fakeTts.lastSpokenText?.contains("Contacts permission") == true)
        fakeTts.finishSpeaking()

        nextActionResult = DeviceActionExecutionResult.Executed("Calling Mom now.")
        viewModel.onContactsPermissionResult(granted = true)
        assertNull(viewModel.uiState.value.pendingContactsPermissionAction)
        assertEquals(4, executedActions.size)
        assertEquals("Calling Mom now.", fakeTts.lastSpokenText)
        fakeTts.finishSpeaking()

        // 4. Denied contacts permission clears pending action and informs user
        nextActionResult = DeviceActionExecutionResult.NeedsContactsPermission(callAction)
        viewModel.onMicButtonClicked()
        fakeSpeech.emitFinal("Call Mom")
        advanceUntilIdle()
        fakeTts.finishSpeaking()
        viewModel.onContactsPermissionResult(granted = false)
        assertNull(viewModel.uiState.value.pendingContactsPermissionAction)
        assertTrue(fakeTts.lastSpokenText?.contains("denied") == true)
    }

    @Test
    fun voiceSettingsProvider_generatesAndPersistsStableProfileId() {
        val prefs = InMemorySharedPreferences()
        val provider = SharedPrefsVoiceSettingsProvider(prefs)

        val first = provider.getOrCreateProfileId()
        val second = provider.getOrCreateProfileId()

        assertTrue(first.isNotBlank())
        assertEquals(first, second)
    }

    @Test
    fun repository_forwardsOptionalProfileIdWithoutBreakingDefaultPayload() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"reply":"Please tell me your state or city so I can suggest food popular in your region."}""")
        )
        server.start()

        try {
            val repo = NashaAiRepository(
                apiService = NashaAiApiService(endpointUrl = server.url("/").toString()),
                isNetworkAvailable = { true }
            )

            val result = repo.sendMessage(
                message = "What should I eat for breakfast?",
                sessionHistory = emptyList(),
                memoryContext = "",
                profileId = "user-profile-123"
            )
            assertTrue(result is NashaAiResult.Success)
            val recorded = server.takeRequest()
            val sentJson = JSONObject(recorded.body.readUtf8())
            assertEquals("What should I eat for breakfast?", sentJson.getString("message"))
            assertEquals("user-profile-123", sentJson.getString("profileId"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun repository_surfacesCloudflareNeuronQuotaErrorClearly() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(502)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"Workers AI binding failed: 4006: you have used up your daily free allocation of 10,000 neurons."}""")
        )
        server.start()

        try {
            val repo = NashaAiRepository(
                apiService = NashaAiApiService(endpointUrl = server.url("/").toString()),
                isNetworkAvailable = { true }
            )
            val result = repo.sendMessage("Hello")
            assertTrue(result is NashaAiResult.Error)
            val err = result as NashaAiResult.Error
            assertTrue(err.userMessage.contains("10,000 neurons"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun cleanBotSpeechText_stripsSymbolsAndUrlsWhilePreservingMultilingualScripts() {
        val raw = "**Amazon India**: ₹1,299 (20% off) | [Buy](https://www.amazon.in/dp/B0123) - AC/Non-AC 2*3+4=10 <tag> #deal @home வணக்கம் नमस्ते こんにちは 안녕하세요 你好 مرحبا Привет 🤖"
        val cleaned = cleanBotSpeechText(raw)

        assertTrue(cleaned.contains("Amazon India"))
        assertTrue(cleaned.contains("rupees 1,299"))
        assertTrue(cleaned.contains("20 percent off"))
        assertTrue(cleaned.contains("AC Non AC"))
        assertTrue(cleaned.contains("2 3 4 10"))
        assertFalse(cleaned.contains("/"))
        assertFalse(cleaned.contains("*"))
        assertFalse(cleaned.contains("+"))
        assertFalse(cleaned.contains("="))
        assertFalse(cleaned.contains("<"))
        assertFalse(cleaned.contains(">"))
        assertFalse(cleaned.contains("|"))
        assertFalse(cleaned.contains("#"))
        assertFalse(cleaned.contains("@"))
        assertFalse(cleaned.contains("https"))
        assertFalse(cleaned.contains("🤖"))
        assertTrue("Tamil script must be preserved", cleaned.contains("வணக்கம்"))
        assertTrue("Hindi script must be preserved", cleaned.contains("नमस्ते"))
        assertTrue("Japanese script must be preserved", cleaned.contains("こんにちは"))
        assertTrue("Korean script must be preserved", cleaned.contains("안녕하세요"))
        assertTrue("Chinese script must be preserved", cleaned.contains("你好"))
        assertTrue("Arabic script must be preserved", cleaned.contains("مرحبا"))
        assertTrue("Russian script must be preserved", cleaned.contains("Привет"))
    }

    @Test
    fun cleanBotSpeechText_returnsEmptyWhenOnlySymbolsOrEmojis() {
        assertEquals("", cleanBotSpeechText("/ * + = - < > | ~ ^ _ # @ & % 🤖"))
    }

    @Test
    fun speechChunker_emitsFirstSentenceImmediatelyAndHandlesMultilingualScripts() {
        val chunker = SpeechChunker()
        assertTrue(chunker.append("Hello friend").isEmpty())
        val first = chunker.append("! How ").toList()
        assertEquals(listOf("Hello friend!"), first)
        assertTrue(chunker.append("is pi 3.14 ").isEmpty())
        // Subsequent sentences are buffered until >=40 chars so chunks stay
        // small enough for concurrent synthesis; short tails wait for flush.
        assertTrue(chunker.append("today? Great.").isEmpty())
        val tail = chunker.flush()
        assertEquals(listOf("How is pi 3.14 today? Great."), tail)

        // Japanese & Tamil CJK/Indic chunking
        val jaChunks = SpeechChunker.chunkAll("こんにちは！今日の天気はとてもいいですね。明日も晴れます。")
        assertTrue("Expected multiple Japanese chunks, got $jaChunks", jaChunks.size >= 2)
        assertTrue(jaChunks[0].contains("こんにちは！"))

        val taChunks = SpeechChunker.chunkAll("வணக்கம்! இன்று வானிலை நன்றாக உள்ளது. நாளை மழை பெய்யலாம்.")
        assertTrue("Expected multiple Tamil chunks, got $taChunks", taChunks.size >= 2)
        assertTrue(taChunks[0].contains("வணக்கம்!"))
    }

    @Test
    fun speechChunker_buffersSubsequentSentencesUntilMinChunkLength() {
        val chunker = SpeechChunker()

        // First chunk still emits immediately for fast voice start.
        assertEquals(listOf("Hello friend!"), chunker.append("Hello friend! "))

        // Short follow-up sentences are buffered, not emitted one-by-one:
        // each tiny chunk would finish playing before the next synthesizes.
        assertTrue(chunker.append("How are you today? ").isEmpty())

        // Crossing 40 accumulated chars emits one grouped chunk.
        val grouped = chunker.append("I am doing great thanks. ")
        assertEquals(listOf("How are you today? I am doing great thanks."), grouped)

        // A short tail stays buffered until flush at end of reply.
        assertTrue(chunker.append("What can I do for you today? ").isEmpty())
        assertTrue(chunker.append("Great.").isEmpty())
        assertEquals(listOf("What can I do for you today? Great."), chunker.flush())
    }

    @Test
    fun speechChunker_capsLongFirstSentenceForFastFirstAudio() {
        val longSentence = "I went to the market yesterday morning to buy fresh vegetables for dinner tonight."
        val chunker = SpeechChunker()
        val first = chunker.append(longSentence)
        assertTrue("first chunk must emit immediately, got $first", first.isNotEmpty())
        assertTrue(
            "first chunk must be capped at 48 chars for fast synth, got ${first[0].length}: ${first[0]}",
            first[0].length <= 48
        )
        assertTrue(first[0].startsWith("I went to the market"))

        val all = (first + chunker.flush()).joinToString(" ")
        assertEquals(longSentence, all)
    }

    @Test
    fun speechChunker_streamingFirstChunkIsNotATinyFragment() {
        // Deltas arriving word-by-word must not emit a ~4-word first chunk at
        // the first comma: it plays out in ~1.5s while chunk 1 is still
        // synthesizing, which the user hears as a gap right after the opening.
        val chunker = SpeechChunker()
        assertTrue(chunker.append("Hello there friend, ").isEmpty())
        assertTrue(chunker.append("welcome back ").isEmpty())

        val first = chunker.append("to the show today!")
        assertTrue("first chunk must emit once enough text arrived, got $first", first.isNotEmpty())
        assertTrue(
            "first chunk must be a full opening phrase, got ${first[0].length} chars: ${first[0]}",
            first[0].length >= 36
        )
        assertTrue(first[0].startsWith("Hello there friend"))
    }

    @Test
    fun speechChunker_capsAllChunksForParallelSynthesis() {
        val paragraph = "The weather in Chennai today will be warm and humid with a chance of rain in the evening hours. " +
            "People should carry an umbrella and drink plenty of water throughout the day. " +
            "Temperatures will reach thirty-two degrees by afternoon before cooling down at night."
        val chunks = SpeechChunker.chunkAll(paragraph)

        assertTrue("expected multiple chunks, got $chunks", chunks.size >= 4)
        assertTrue(
            "no chunk may be a long single-core synthesis call, longest=${chunks.maxOf { it.length }}: $chunks",
            chunks.all { it.length <= 64 }
        )
        // No text lost or duplicated across capped pieces.
        assertEquals(
            paragraph.replace(" ", "").length,
            chunks.joinToString(" ").replace(" ", "").length
        )
    }

    @Test
    fun apiService_sendMessageStreamingParsesSseDeltasAndDoneWithLanguageParams() = runTest {
        val server = MockWebServer()
        val sseBody = buildString {
            append("event: delta\n")
            append("""data: {"text":"こんにちは！"}""").append("\n\n")
            append("event: delta\n")
            append("""data: {"text":"元気ですか？"}""").append("\n\n")
            append("event: done\n")
            append("""data: {"reply":"こんにちは！元気ですか？","languageTag":"ja-JP"}""").append("\n\n")
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseBody)
        )
        server.start()

        try {
            val api = NashaAiApiService(endpointUrl = server.url("/").toString())
            val events = api.sendMessageStreaming(
                message = "Hello",
                language = "Japanese",
                languageTag = "ja-JP"
            ).toList()

            assertEquals(3, events.size)
            assertEquals("こんにちは！", (events[0] as NashaAiApiService.StreamEvent.Delta).text)
            assertEquals("元気ですか？", (events[1] as NashaAiApiService.StreamEvent.Delta).text)
            assertEquals("こんにちは！元気ですか？", (events[2] as NashaAiApiService.StreamEvent.Completed).reply)

            val recorded = server.takeRequest()
            assertTrue(recorded.getHeader("Accept")?.contains("text/event-stream") == true)
            val sentJson = JSONObject(recorded.body.readUtf8())
            assertTrue(sentJson.getBoolean("stream"))
            assertEquals("Japanese", sentJson.getString("language"))
            assertEquals("ja-JP", sentJson.getString("languageTag"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun apiService_sendMessageStreamingParsesWorkerDeltaPayloadKeyAndFeedsSpeechChunker() = runTest {
        val server = MockWebServer()
        val sseBody = buildString {
            append("event: delta\n")
            append("""data: {"delta":"Hey Captain, "}""").append("\n\n")
            append("event: delta\n")
            append("""data: {"delta":"I am right here with you! "}""").append("\n\n")
            append("event: delta\n")
            append("""data: {"delta":"What shall we do next?"}""").append("\n\n")
            append("event: done\n")
            append("""data: {"reply":"Hey Captain, I am right here with you! What shall we do next?","model":"gemini"}""").append("\n\n")
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseBody)
        )
        server.start()

        try {
            val api = NashaAiApiService(endpointUrl = server.url("/").toString())
            val chunker = SpeechChunker()
            val emittedChunksBeforeDone = mutableListOf<String>()
            var completedReply = ""

            api.sendMessageStreaming(
                message = "Hi",
                language = "English (US)",
                languageTag = "en-US"
            ).collect { event ->
                when (event) {
                    is NashaAiApiService.StreamEvent.Delta -> {
                        emittedChunksBeforeDone.addAll(chunker.append(event.text))
                    }
                    is NashaAiApiService.StreamEvent.Completed -> {
                        completedReply = event.reply
                    }
                    is NashaAiApiService.StreamEvent.Error -> {
                        throw AssertionError("Unexpected error: ${event.error}")
                    }
                }
            }

            assertTrue(
                "Expected opening phrase to reach TTS chunker before done event, got $emittedChunksBeforeDone",
                emittedChunksBeforeDone.isNotEmpty()
            )
            assertEquals("Hey Captain, I am right here with you!", emittedChunksBeforeDone.first())
            val remaining = chunker.flush()
            assertEquals(listOf("What shall we do next?"), remaining)
            assertEquals("Hey Captain, I am right here with you! What shall we do next?", completedReply)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun viewModel_streamsFirstSentenceToTtsBeforeAiResponseCompletesAndSupportsInterrupt() = runTest {
        val releaseSecondPart = CompletableDeferred<Unit>()
        var capturedLangName = ""
        var capturedLangTag = ""
        val streamingRepo = object : AssistantRepository {
            override suspend fun sendMessage(
                message: String,
                sessionHistory: List<AssistantMessage>
            ): NashaAiResult = NashaAiResult.Success("unused")

            override fun sendMessageStreaming(
                message: String,
                sessionHistory: List<AssistantMessage>,
                memoryContext: String,
                profileId: String,
                languageName: String,
                languageTag: String
            ): Flow<NashaAiStreamResult> = flow {
                capturedLangName = languageName
                capturedLangTag = languageTag
                emit(NashaAiStreamResult.Delta("First sentence arrives immediately! "))
                releaseSecondPart.await()
                emit(NashaAiStreamResult.Delta("Second sentence arrives later."))
                emit(NashaAiStreamResult.Completed("First sentence arrives immediately! Second sentence arrives later."))
            }
        }

        val streamedChunks = mutableListOf<String>()
        var sessionCancelled = false
        var finishCalled = false

        val streamingTts = object : TtsClient {
            override fun initialize(onReady: (Boolean) -> Unit) = onReady(true)
            override fun speak(
                text: String,
                settings: VoiceSettings,
                onStart: () -> Unit,
                onDone: () -> Unit,
                onError: (String) -> Unit
            ) = Unit

            override fun startStreamingSession(
                settings: VoiceSettings,
                onStart: () -> Unit,
                onDone: () -> Unit,
                onError: (String) -> Unit
            ): StreamingTtsSession {
                return object : StreamingTtsSession {
                    override fun enqueueChunk(chunkText: String) {
                        streamedChunks.add(chunkText)
                        if (streamedChunks.size == 1) {
                            onStart()
                        }
                    }

                    override fun finishInput() {
                        finishCalled = true
                    }

                    override fun cancel() {
                        sessionCancelled = true
                    }
                }
            }

            override fun stop() = Unit
            override fun shutdown() = Unit
        }

        val viewModel = VoiceAssistantViewModel(
            repository = streamingRepo,
            voiceSettingsProvider = FakeVoiceSettingsProvider(
                VoiceSettings(languageName = "Japanese", languageTag = "ja-JP")
            ),
            speechClient = FakeSpeechClient(),
            ttsClient = streamingTts,
            happyResetDelayMs = 0L
        )

        viewModel.submitUserPrompt("Tell me a story")
        testScheduler.runCurrent()

        // First chunk MUST already be in TTS and speaking while LLM stream is still awaiting second part!
        assertEquals("Japanese", capturedLangName)
        assertEquals("ja-JP", capturedLangTag)
        assertEquals(listOf("First sentence arrives immediately!"), streamedChunks)
        assertFalse(finishCalled)
        assertEquals(AssistantPhase.SPEAKING, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.SPEAKING, viewModel.uiState.value.robotExpression)

        // Interrupt mid-stream -> cancels TTS session & stops cleanly
        viewModel.stopSpeaking()
        assertTrue(sessionCancelled)
        assertEquals(AssistantPhase.IDLE, viewModel.uiState.value.phase)

        releaseSecondPart.complete(Unit)
        advanceUntilIdle()
        // Interruption must prevent remaining chunks from being enqueued
        assertEquals(1, streamedChunks.size)
    }

    @Test
    fun apiService_defaultOkHttpClientWaitsForSlowResponses() {
        val client = NashaAiApiService.defaultOkHttpClient()
        assertTrue(client.readTimeoutMillis >= 120_000)
        assertTrue(client.callTimeoutMillis >= 130_000)
    }

    @Test
    fun viewModel_submitUserPromptAllowsTypingChatMessages() = runTest {
        val fakeSpeech = FakeSpeechClient()
        val fakeTts = FakeTtsClient()
        val fakeRepo = FakeAssistantRepository { prompt, _ ->
            NashaAiResult.Success("Typed reply for: $prompt")
        }
        val viewModel = VoiceAssistantViewModel(
            repository = fakeRepo,
            voiceSettingsProvider = FakeVoiceSettingsProvider(VoiceSettings()),
            speechClient = fakeSpeech,
            ttsClient = fakeTts,
            happyResetDelayMs = 0L
        )

        viewModel.submitUserPrompt("   ")
        assertTrue(viewModel.uiState.value.messages.isEmpty())

        viewModel.submitUserPrompt("Find cheapest milk nearby")
        advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.messages.size)
        assertEquals(MessageRole.USER, viewModel.uiState.value.messages[0].role)
        assertEquals("Find cheapest milk nearby", viewModel.uiState.value.messages[0].text)
        assertEquals(MessageRole.ASSISTANT, viewModel.uiState.value.messages[1].role)
        assertEquals("Typed reply for: Find cheapest milk nearby", fakeTts.lastSpokenText)
    }

    @Test
    fun viewModel_keepsThinkingExpressionUntilTtsAudioActuallyStarts() = runTest {
        val fakeSpeech = FakeSpeechClient()
        var pendingOnStart: (() -> Unit)? = null
        var pendingOnDone: (() -> Unit)? = null
        val delayedTts = object : TtsClient {
            override fun initialize(onReady: (Boolean) -> Unit) = onReady(true)
            override fun speak(
                text: String,
                settings: VoiceSettings,
                onStart: () -> Unit,
                onDone: () -> Unit,
                onError: (String) -> Unit
            ) {
                pendingOnStart = onStart
                pendingOnDone = onDone
            }
            override fun stop() = Unit
            override fun shutdown() = Unit
        }
        val fakeRepo = FakeAssistantRepository { _, _ ->
            NashaAiResult.Success("Here is a detailed paragraph response for your question.")
        }
        val viewModel = VoiceAssistantViewModel(
            repository = fakeRepo,
            voiceSettingsProvider = FakeVoiceSettingsProvider(VoiceSettings()),
            speechClient = fakeSpeech,
            ttsClient = delayedTts,
            happyResetDelayMs = 0L
        )

        viewModel.submitUserPrompt("Tell me a paragraph")
        advanceUntilIdle()

        // Reply text is shown, but audio is still synthesizing -> mouth must stay in THINKING, not SPEAKING
        assertEquals("Here is a detailed paragraph response for your question.", viewModel.uiState.value.lastAssistantReply)
        assertEquals(AssistantPhase.THINKING, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.THINKING, viewModel.uiState.value.robotExpression)

        // Once TTS audio begins playing -> SPEAKING triggers in sync with real sound
        pendingOnStart?.invoke()
        assertEquals(AssistantPhase.SPEAKING, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.SPEAKING, viewModel.uiState.value.robotExpression)

        pendingOnDone?.invoke()
        assertEquals(AssistantPhase.IDLE, viewModel.uiState.value.phase)
        assertEquals(RobotExpression.IDLE, viewModel.uiState.value.robotExpression)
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
        var lastSettings: VoiceSettings? = null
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
            lastSettings = settings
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
