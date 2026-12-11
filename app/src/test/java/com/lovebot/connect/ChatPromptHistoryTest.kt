package com.lovebot.connect

import com.lovebot.connect.assistant.memory.ChatPromptHistoryStore
import com.lovebot.connect.assistant.memory.InMemoryPromptHistoryStorage
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.assistant.network.NashaAiApiService
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.repository.NashaAiStreamResult
import com.lovebot.connect.assistant.viewmodel.VoiceAssistantViewModel
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceSettingsProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class ChatPromptHistoryTest {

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
    fun typedAndVoicePrompts_saveImmediatelyNewestFirstWithoutAiResponses() = runTest {
        val aiResponseGate = CompletableDeferred<Unit>()
        var fakeTime = 1_775_000_000_000L
        val storage = InMemoryPromptHistoryStorage()
        val historyStore = ChatPromptHistoryStore(storage = storage, nowMillis = {
            fakeTime += 60_000L
            fakeTime
        })
        val fakeSpeech = FakeSpeechClient()
        val fakeTts = FakeTtsClient()

        val streamingRepo = object : AssistantRepository {
            override suspend fun sendMessage(
                message: String,
                sessionHistory: List<AssistantMessage>
            ): NashaAiResult = NashaAiResult.Success("Unused reply")

            override fun sendMessageStreaming(
                message: String,
                sessionHistory: List<AssistantMessage>,
                memoryContext: String,
                profileId: String,
                languageName: String,
                languageTag: String
            ): Flow<NashaAiStreamResult> = flow {
                emit(NashaAiStreamResult.Delta("Partial AI delta should never be saved. "))
                aiResponseGate.await()
                emit(NashaAiStreamResult.Completed("Full AI response should never be saved."))
            }
        }

        val viewModel = VoiceAssistantViewModel(
            repository = streamingRepo,
            voiceSettingsProvider = FakeVoiceSettingsProvider(),
            speechClient = fakeSpeech,
            ttsClient = fakeTts,
            happyResetDelayMs = 0L,
            chatPromptHistoryStore = historyStore
        )

        // 1. Typed prompt must be saved IMMEDIATELY before AI responds
        viewModel.submitUserPrompt("What is the weather today?")
        assertEquals(listOf("What is the weather today?"), historyStore.getPrompts().map { it.prompt })

        // Let partial AI delta emit while full AI response is still suspended
        testScheduler.runCurrent()
        assertEquals(1, historyStore.getPrompts().size)
        assertFalse(historyStore.getPrompts().any { it.prompt.contains("Partial AI delta") })

        // Finish AI stream and verify AI response is never added to Chat History
        aiResponseGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("What is the weather today?"), historyStore.getPrompts().map { it.prompt })

        // 2. Voice-transcribed prompt is also saved immediately, newest first
        viewModel.onPermissionResult(granted = true, shouldShowRationale = false)
        fakeSpeech.emitFinal("Play my favourite song.")
        advanceUntilIdle()

        val stored = historyStore.getPrompts()
        assertEquals(
            listOf("Play my favourite song.", "What is the weather today?"),
            stored.map { it.prompt }
        )
        assertTrue(stored[0].timestampMillis > stored[1].timestampMillis)

        // Each entry has a formatted date and time
        val formatted = ChatPromptHistoryStore.formatPromptTimestamp(stored[0].timestampMillis, Locale.US)
        assertTrue(formatted.isNotBlank())
        assertTrue(formatted.contains(":"))
    }

    @Test
    fun errorsAndClearSessionConversation_neverLeakOrErasePersistentPromptHistory() = runTest {
        val storage = InMemoryPromptHistoryStorage()
        val historyStore = ChatPromptHistoryStore(storage = storage)
        val failingRepo = object : AssistantRepository {
            override suspend fun sendMessage(
                message: String,
                sessionHistory: List<AssistantMessage>
            ): NashaAiResult = NashaAiResult.Error("No internet connection.", NashaAiApiService.ApiError.NoInternet)
        }

        val viewModel = VoiceAssistantViewModel(
            repository = failingRepo,
            voiceSettingsProvider = FakeVoiceSettingsProvider(),
            speechClient = FakeSpeechClient(),
            ttsClient = FakeTtsClient(),
            happyResetDelayMs = 0L,
            chatPromptHistoryStore = historyStore
        )

        viewModel.submitUserPrompt("Remind me about tomorrow's meeting.")
        advanceUntilIdle()

        // Prompt saved even on AI failure; error text never saved
        assertEquals(listOf("Remind me about tomorrow's meeting."), historyStore.getPrompts().map { it.prompt })

        // Clearing active chat session must preserve persistent Chat History
        viewModel.clearConversation()
        assertTrue(viewModel.uiState.value.messages.isEmpty())
        assertEquals(listOf("Remind me about tomorrow's meeting."), historyStore.getPrompts().map { it.prompt })
    }

    @Test
    fun persistenceAndDuplicatePrevention_surviveAppRestart() {
        var clock = 1_775_100_000_000L
        val storage = InMemoryPromptHistoryStorage()
        val store1 = ChatPromptHistoryStore(storage = storage, nowMillis = {
            clock += 10_000L
            clock
        })

        store1.savePrompt("What is the weather today?")
        store1.savePrompt("Play my favourite song.")
        // Blank / whitespace-only ignored
        store1.savePrompt("   ")
        // Duplicate prompt must not create a second entry; moves latest timestamp to top
        store1.savePrompt("What is the weather today?")
        store1.savePrompt("What time is it?")

        assertEquals(
            listOf(
                "What time is it?",
                "What is the weather today?",
                "Play my favourite song."
            ),
            store1.getPrompts().map { it.prompt }
        )

        // Simulate app restart with a fresh store instance backed by the same storage
        val storeAfterRestart = ChatPromptHistoryStore(storage = storage)
        assertEquals(
            listOf(
                "What time is it?",
                "What is the weather today?",
                "Play my favourite song."
            ),
            storeAfterRestart.getPrompts().map { it.prompt }
        )

        // Delete persists across restart too
        val toDelete = storeAfterRestart.getPrompts()[1]
        storeAfterRestart.deletePrompt(toDelete.id)

        val storeAfterSecondRestart = ChatPromptHistoryStore(storage = storage)
        assertEquals(
            listOf("What time is it?", "Play my favourite song."),
            storeAfterSecondRestart.getPrompts().map { it.prompt }
        )
    }

    private class FakeVoiceSettingsProvider : VoiceSettingsProvider {
        override fun getVoiceSettings(): VoiceSettings = VoiceSettings()
    }

    private class FakeSpeechClient : SpeechClient {
        private var callbacks: SpeechCallbacks? = null
        override fun isRecognitionAvailable(): Boolean = true
        override fun startListening(languageTag: String, callbacks: SpeechCallbacks) {
            this.callbacks = callbacks
            callbacks.onReadyForSpeech()
        }
        override fun cancelListening() {
            callbacks = null
        }
        override fun destroy() {
            callbacks = null
        }
        fun emitFinal(text: String) {
            callbacks?.onFinalResult(text)
        }
    }

    private class FakeTtsClient : TtsClient {
        override fun initialize(onReady: (Boolean) -> Unit) = onReady(true)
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
