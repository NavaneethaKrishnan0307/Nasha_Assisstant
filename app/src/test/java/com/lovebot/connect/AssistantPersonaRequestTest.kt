package com.lovebot.connect

import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.assistant.network.NashaAiApiService
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiRepository
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.repository.NashaAiStreamResult
import com.lovebot.connect.assistant.viewmodel.VoiceAssistantViewModel
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceSettingsProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Contract tests proving the selected personality, bot name, and user nickname
 * travel Android -> repository -> API payload, for both the plain and the
 * streaming chat requests. Mirrors docs/REQUEST_RESPONSE_CONTRACT.md.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantPersonaRequestTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun apiService_sendsPersonalityBotNameAndNickname() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"reply":"Haha, great one!"}""")
        )
        server.start()

        try {
            val api = NashaAiApiService(endpointUrl = server.url("/").toString())
            val outcome = api.sendMessage(
                message = "Tell me a joke",
                personality = "Funny",
                botName = "LoveBot",
                userNickname = "Darling"
            )

            assertTrue(outcome is NashaAiApiService.ApiOutcome.Success)
            assertEquals("Haha, great one!", (outcome as NashaAiApiService.ApiOutcome.Success).reply)

            val sentJson = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("Tell me a joke", sentJson.getString("message"))
            assertEquals("Funny", sentJson.getString("personality"))
            assertEquals("LoveBot", sentJson.getString("botName"))
            assertEquals("Darling", sentJson.getString("userNickname"))
            assertFalse(sentJson.has("stream"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun apiService_omitsPersonaFieldsWhenBlank() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"reply":"Hello!"}""")
        )
        server.start()

        try {
            val api = NashaAiApiService(endpointUrl = server.url("/").toString())
            api.sendMessage("Hello")

            val sentJson = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(1, sentJson.length())
            assertFalse(sentJson.has("personality"))
            assertFalse(sentJson.has("botName"))
            assertFalse(sentJson.has("userNickname"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun apiService_streamingSendsPersonaFieldsAndStreamFlag() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "event: delta\ndata: {\"delta\":\"Hi \"}\n\n" +
                        "event: delta\ndata: {\"delta\":\"there.\"}\n\n" +
                        "event: done\ndata: {\"reply\":\"Hi there.\"}\n\n"
                )
        )
        server.start()

        try {
            val api = NashaAiApiService(endpointUrl = server.url("/").toString())
            val events = api.sendMessageStreaming(
                message = "Hello",
                personality = "Mother",
                botName = "LoveBot",
                userNickname = "Darling"
            ).toList()

            val completed = events.last() as NashaAiApiService.StreamEvent.Completed
            assertEquals("Hi there.", completed.reply)

            val sentJson = JSONObject(server.takeRequest().body.readUtf8())
            assertTrue(sentJson.getBoolean("stream"))
            assertEquals("Mother", sentJson.getString("personality"))
            assertEquals("LoveBot", sentJson.getString("botName"))
            assertEquals("Darling", sentJson.getString("userNickname"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun repository_threadsPersonaFieldsToApiPayload() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"reply":"It is sunny today."}""")
        )
        server.start()

        try {
            val repository = NashaAiRepository(
                apiService = NashaAiApiService(endpointUrl = server.url("/").toString()),
                isNetworkAvailable = { true }
            )
            val result = repository.sendMessage(
                message = "Weather today?",
                sessionHistory = emptyList(),
                memoryContext = "",
                profileId = "profile-1",
                languageName = "English (US)",
                languageTag = "en-US",
                personality = "Professional",
                botName = "Jarvis",
                userNickname = "Boss"
            )

            assertTrue(result is NashaAiResult.Success)
            val recorded = server.takeRequest()
            assertEquals("profile-1", recorded.getHeader("X-LoveBot-Profile-Id"))
            val sentJson = JSONObject(recorded.body.readUtf8())
            assertEquals("Professional", sentJson.getString("personality"))
            assertEquals("Jarvis", sentJson.getString("botName"))
            assertEquals("Boss", sentJson.getString("userNickname"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun viewModel_passesFreshPersonaSettingsToRepository() = runTest {
        val repository = CapturingRepository()
        val viewModel = VoiceAssistantViewModel(
            repository = repository,
            voiceSettingsProvider = FakeSettingsProvider(
                VoiceSettings(
                    languageName = "English (US)",
                    languageTag = "en-US",
                    botName = "LoveBot",
                    userNickname = "Darling",
                    personality = "Girlfriend"
                )
            ),
            speechClient = FakeSpeechClient(),
            ttsClient = FakeTtsClient()
        )

        viewModel.submitUserPrompt("Hello LoveBot")
        advanceUntilIdle()

        assertEquals("Hello LoveBot", repository.capturedMessage)
        assertEquals("Girlfriend", repository.capturedPersonality)
        assertEquals("LoveBot", repository.capturedBotName)
        assertEquals("Darling", repository.capturedUserNickname)
        assertEquals("Persona reply ready.", viewModel.uiState.value.lastAssistantReply)
    }

    // ------------------------------------------------------------
    // Fakes (minimal copies of the patterns in VoiceAssistantTest)
    // ------------------------------------------------------------

    private class FakeSettingsProvider(
        private val settings: VoiceSettings
    ) : VoiceSettingsProvider {
        override fun getVoiceSettings(): VoiceSettings = settings
    }

    private class CapturingRepository : AssistantRepository {
        var capturedMessage: String? = null
        var capturedPersonality: String? = null
        var capturedBotName: String? = null
        var capturedUserNickname: String? = null

        override suspend fun sendMessage(
            message: String,
            sessionHistory: List<AssistantMessage>
        ): NashaAiResult = NashaAiResult.Success("Persona reply ready.")

        override fun sendMessageStreaming(
            message: String,
            sessionHistory: List<AssistantMessage>,
            memoryContext: String,
            profileId: String,
            languageName: String,
            languageTag: String,
            personality: String,
            botName: String,
            userNickname: String
        ): Flow<NashaAiStreamResult> {
            capturedMessage = message
            capturedPersonality = personality
            capturedBotName = botName
            capturedUserNickname = userNickname
            return flowOf(NashaAiStreamResult.Completed(reply = "Persona reply ready."))
        }
    }

    private class FakeSpeechClient : SpeechClient {
        override fun isRecognitionAvailable(): Boolean = true

        override fun startListening(languageTag: String, callbacks: SpeechCallbacks) {
            callbacks.onReadyForSpeech()
        }

        override fun cancelListening() = Unit

        override fun destroy() = Unit
    }

    private class FakeTtsClient : TtsClient {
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
            onStart()
            onDone()
        }

        override fun stop() = Unit

        override fun shutdown() = Unit
    }
}
