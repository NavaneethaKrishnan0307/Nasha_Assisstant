package com.lovebot.connect.assistant.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.lovebot.connect.RobotExpression
import com.lovebot.connect.assistant.device.AndroidDeviceActionExecutor
import com.lovebot.connect.assistant.device.DeviceActionExecutionResult
import com.lovebot.connect.assistant.device.DeviceActionExecutor
import com.lovebot.connect.assistant.display.Esp32DisplayClient
import com.lovebot.connect.assistant.display.Esp32DisplayProtocol
import com.lovebot.connect.assistant.device.NoOpDeviceActionExecutor
import com.lovebot.connect.assistant.hardware.HttpEsp32AudioTransmitter
import com.lovebot.connect.assistant.memory.ChatPromptHistoryStore
import com.lovebot.connect.assistant.memory.InMemoryUserMemoryStore
import com.lovebot.connect.assistant.memory.SharedPreferencesUserMemoryStore
import com.lovebot.connect.assistant.memory.UserMemoryStore
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.AssistantPhase
import com.lovebot.connect.assistant.model.AssistedBookingState
import com.lovebot.connect.assistant.model.CommandVerificationGate
import com.lovebot.connect.assistant.model.DeviceActionCommand
import com.lovebot.connect.assistant.model.MessageRole
import com.lovebot.connect.assistant.model.MicPermissionState
import com.lovebot.connect.assistant.model.OpenConversationVerificationGate
import com.lovebot.connect.assistant.model.ProviderActionLink
import com.lovebot.connect.assistant.model.RichAssistantPayload
import com.lovebot.connect.assistant.model.SpeakerTrustLevel
import com.lovebot.connect.assistant.model.VoiceAssistantUiState
import com.lovebot.connect.assistant.network.NashaAiApiService
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiRepository
import com.lovebot.connect.assistant.repository.NashaAiStreamResult
import com.lovebot.connect.assistant.repository.hasActiveInternetConnection
import com.lovebot.connect.assistant.voice.AndroidSpeechRecognitionManager
import com.lovebot.connect.assistant.voice.CompositeLocalNeuralTtsEngine
import com.lovebot.connect.assistant.voice.DynamicVoiceTtsClient
import com.lovebot.connect.assistant.voice.KokoroModelManager
import com.lovebot.connect.assistant.voice.PiperModelManager
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.assistant.voice.SherpaOnnxKokoroEngine
import com.lovebot.connect.assistant.voice.SherpaOnnxPiperEngine
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechChunker
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.StreamingTtsSession
import com.lovebot.connect.assistant.control.AndroidDeviceContactLookup
import com.lovebot.connect.assistant.control.AndroidWhatsAppMessageSender
import com.lovebot.connect.assistant.control.ControlManagerRepository
import com.lovebot.connect.assistant.control.DeviceContactLookup
import com.lovebot.connect.assistant.control.EmptyDeviceContactLookup
import com.lovebot.connect.assistant.control.InMemoryControlStorage
import com.lovebot.connect.assistant.control.NoOpWhatsAppMessageSender
import com.lovebot.connect.assistant.control.WhatsAppMessageSender
import com.lovebot.connect.assistant.control.WhatsAppQuickAction
import com.lovebot.connect.assistant.control.WhatsAppTurnOutcome
import com.lovebot.connect.assistant.control.WhatsAppVoiceCoordinator
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceSettingsProvider
import com.lovebot.connect.reminders.ParsedReminderIntent
import com.lovebot.connect.reminders.ReminderCommandParser
import com.lovebot.connect.reminders.ReminderRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class VoiceAssistantViewModel(
    private val repository: AssistantRepository,
    private val voiceSettingsProvider: VoiceSettingsProvider,
    private val speechClient: SpeechClient,
    private val ttsClient: TtsClient,
    @Suppress("unused")
    private val commandVerificationGate: CommandVerificationGate = OpenConversationVerificationGate,
    private val happyResetDelayMs: Long = 2000L,
    private val userMemoryStore: UserMemoryStore = InMemoryUserMemoryStore(),
    private val deviceActionExecutor: DeviceActionExecutor = NoOpDeviceActionExecutor,
    private val profileId: String = "",
    private val controlManager: ControlManagerRepository = ControlManagerRepository(InMemoryControlStorage()),
    deviceContactLookup: DeviceContactLookup = EmptyDeviceContactLookup,
    private val whatsAppSender: WhatsAppMessageSender = NoOpWhatsAppMessageSender,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val chatPromptHistoryStore: ChatPromptHistoryStore = ChatPromptHistoryStore(),
    private val esp32DisplayClient: Esp32DisplayClient? = null,
    private val reminderRepository: ReminderRepository = ReminderRepository()
) : ViewModel() {

    /**
     * Fire-and-forget display update to the physical ESP32-S3 LoveBot.
     * Failures are silent (robot may be off / on another network) and never
     * block or break the conversation. Payload is display-only JSON.
     */
    private fun sendDisplayToRobot(
        payload: RichAssistantPayload?,
        speech: String,
        expression: RobotExpression
    ) {
        val client = esp32DisplayClient ?: return
        val requestId = UUID.randomUUID().toString().take(12)
        val json = Esp32DisplayProtocol.build(payload, speech, expression, requestId)
        viewModelScope.launch(ioDispatcher) {
            runCatching { client.send(json) }
        }
    }

    private val whatsAppCoordinator = WhatsAppVoiceCoordinator(
        controlManager = controlManager,
        deviceContactLookup = deviceContactLookup
    )

    private val _uiState = MutableStateFlow(
        VoiceAssistantUiState(
            speechRecognitionAvailable = speechClient.isRecognitionAvailable(),
            voiceSettings = voiceSettingsProvider.getVoiceSettings()
        )
    )
    val uiState: StateFlow<VoiceAssistantUiState> = _uiState.asStateFlow()

    private var activeRequestJob: Job? = null
    private var happyResetJob: Job? = null
    private var activeTtsSession: StreamingTtsSession? = null
    private var activeTurnId: Long = 0L
    private var sessionSpeedMultiplier: Float = 1.0f

    init {
        ttsClient.initialize { ready ->
            _uiState.update { state ->
                state.copy(ttsReady = ready)
            }
        }
    }

    fun refreshCapabilitiesAndSettings() {
        _uiState.update { state ->
            state.copy(
                speechRecognitionAvailable = speechClient.isRecognitionAvailable(),
                voiceSettings = voiceSettingsProvider.getVoiceSettings()
            )
        }
    }

    fun syncPermissionState(
        granted: Boolean,
        shouldShowRationale: Boolean,
        hasRequestedBefore: Boolean
    ) {
        val nextPermission = when {
            granted -> MicPermissionState.GRANTED
            hasRequestedBefore && !shouldShowRationale -> MicPermissionState.PERMANENTLY_DENIED
            hasRequestedBefore -> MicPermissionState.DENIED
            else -> MicPermissionState.UNKNOWN
        }
        _uiState.update { it.copy(micPermissionState = nextPermission) }
    }

    fun onPermissionResult(granted: Boolean, shouldShowRationale: Boolean) {
        val nextPermission = when {
            granted -> MicPermissionState.GRANTED
            shouldShowRationale -> MicPermissionState.DENIED
            else -> MicPermissionState.PERMANENTLY_DENIED
        }
        _uiState.update { state ->
            state.copy(
                micPermissionState = nextPermission,
                errorMessage = if (granted) null else state.errorMessage
            )
        }
        if (granted) {
            startListeningInternal()
        }
    }

    fun onMicButtonClicked() {
        val current = _uiState.value
        when (current.phase) {
            AssistantPhase.LISTENING -> {
                cancelListening()
                return
            }
            AssistantPhase.THINKING -> {
                return
            }
            AssistantPhase.SPEAKING -> {
                stopSpeaking()
                startListeningInternal()
                return
            }
            AssistantPhase.IDLE,
            AssistantPhase.HAPPY,
            AssistantPhase.ERROR -> {
                startListeningInternal()
            }
        }
    }

    private fun startListeningInternal() {
        refreshCapabilitiesAndSettings()
        val current = _uiState.value

        if (current.micPermissionState != MicPermissionState.GRANTED) {
            _uiState.update {
                it.copy(
                    phase = AssistantPhase.IDLE,
                    robotExpression = RobotExpression.IDLE,
                    errorMessage = "Microphone permission is needed so LoveBot can hear you."
                )
            }
            return
        }

        if (!current.speechRecognitionAvailable) {
            _uiState.update {
                it.copy(
                    phase = AssistantPhase.ERROR,
                    robotExpression = RobotExpression.IDLE,
                    errorMessage = "Speech recognition is unavailable on this device. Please install or enable Google Speech Services."
                )
            }
            return
        }

        happyResetJob?.cancel()
        cancelActiveTts()

        val turnId = ++activeTurnId
        val settings = current.voiceSettings

        _uiState.update {
            it.copy(
                phase = AssistantPhase.LISTENING,
                robotExpression = RobotExpression.LISTENING,
                partialTranscript = "",
                errorMessage = null,
                ttsWarning = null
            )
        }

        speechClient.startListening(
            languageTag = settings.languageTag,
            callbacks = object : SpeechCallbacks {
                override fun onReadyForSpeech() {
                    if (turnId != activeTurnId) return
                    _uiState.update {
                        it.copy(
                            phase = AssistantPhase.LISTENING,
                            robotExpression = RobotExpression.LISTENING
                        )
                    }
                }

                override fun onPartialResult(text: String) {
                    if (turnId != activeTurnId) return
                    _uiState.update {
                        it.copy(partialTranscript = text)
                    }
                }

                override fun onFinalResult(text: String) {
                    if (turnId != activeTurnId) return
                    onTranscriptRecognized(text, turnId, fromVoice = true)
                }

                override fun onError(message: String, isRecoverableNoSpeech: Boolean) {
                    if (turnId != activeTurnId) return
                    _uiState.update {
                        it.copy(
                            phase = if (isRecoverableNoSpeech) AssistantPhase.IDLE else AssistantPhase.ERROR,
                            robotExpression = RobotExpression.IDLE,
                            partialTranscript = "",
                            errorMessage = message
                        )
                    }
                }
            }
        )
    }

    fun cancelListening() {
        activeTurnId++
        happyResetJob?.cancel()
        speechClient.cancelListening()
        _uiState.update {
            it.copy(
                phase = AssistantPhase.IDLE,
                robotExpression = RobotExpression.IDLE,
                partialTranscript = ""
            )
        }
    }

    fun stopSpeaking() {
        activeTurnId++
        activeRequestJob?.cancel()
        happyResetJob?.cancel()
        cancelActiveTts()
        _uiState.update { state ->
            state.copy(
                phase = AssistantPhase.IDLE,
                robotExpression = RobotExpression.IDLE,
                isSendingRequest = false
            )
        }
    }

    fun dismissError() {
        _uiState.update { state ->
            state.copy(
                errorMessage = null,
                ttsWarning = null,
                phase = if (state.phase == AssistantPhase.ERROR) AssistantPhase.IDLE else state.phase
            )
        }
    }

    fun clearConversation() {
        activeTurnId++
        sessionSpeedMultiplier = 1.0f
        activeRequestJob?.cancel()
        happyResetJob?.cancel()
        speechClient.cancelListening()
        cancelActiveTts()
        whatsAppCoordinator.clearPending()
        _uiState.update { state ->
            state.copy(
                phase = AssistantPhase.IDLE,
                robotExpression = RobotExpression.IDLE,
                partialTranscript = "",
                lastUserTranscript = "",
                lastAssistantReply = "",
                messages = emptyList(),
                errorMessage = null,
                ttsWarning = null,
                isSendingRequest = false,
                pendingContactsPermissionAction = null,
                pendingWhatsAppContactsPermission = false,
                whatsappQuickActions = emptyList(),
                activeBookingState = null,
                pendingProviderReturnVerification = null
            )
        }
    }

    fun submitUserPrompt(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || _uiState.value.isSendingRequest) return
        happyResetJob?.cancel()
        speechClient.cancelListening()
        cancelActiveTts()
        sendDisplayToRobot(null, "", RobotExpression.THINKING)
        onTranscriptRecognized(trimmed, ++activeTurnId)
    }

    fun markProviderOpened(action: ProviderActionLink) {
        _uiState.update { state ->
            state.copy(
                activeBookingState = AssistedBookingState.USER_COMPLETING_CHECKOUT,
                pendingProviderReturnVerification = action
            )
        }
    }

    fun onReturnedFromProviderApp() {
        _uiState.update { state ->
            if (state.pendingProviderReturnVerification != null &&
                state.activeBookingState == AssistedBookingState.USER_COMPLETING_CHECKOUT
            ) {
                state.copy(activeBookingState = AssistedBookingState.BOOKING_NOT_VERIFIED)
            } else {
                state
            }
        }
    }

    fun confirmOrDismissProviderReturn(completed: Boolean) {
        _uiState.update { state ->
            state.copy(
                activeBookingState = if (completed) {
                    AssistedBookingState.BOOKING_CONFIRMED
                } else {
                    AssistedBookingState.AWAITING_USER_CONFIRMATION
                },
                pendingProviderReturnVerification = null
            )
        }
    }

    fun onScreenExit() {
        activeTurnId++
        activeRequestJob?.cancel()
        happyResetJob?.cancel()
        speechClient.cancelListening()
        cancelActiveTts()
        whatsAppCoordinator.clearPending()
        _uiState.update { state ->
            state.copy(
                phase = AssistantPhase.IDLE,
                robotExpression = RobotExpression.IDLE,
                partialTranscript = "",
                isSendingRequest = false,
                pendingContactsPermissionAction = null,
                pendingWhatsAppContactsPermission = false,
                whatsappQuickActions = emptyList()
            )
        }
    }

    private fun cancelActiveTts() {
        val session = activeTtsSession
        activeTtsSession = null
        try {
            session?.cancel()
        } catch (_: Exception) {
        }
        ttsClient.stop()
    }

    internal fun onTranscriptRecognized(
        rawText: String,
        turnId: Long = activeTurnId,
        fromVoice: Boolean = false
    ) {
        val text = rawText.trim()
        if (text.isEmpty()) {
            _uiState.update {
                it.copy(
                    phase = AssistantPhase.IDLE,
                    robotExpression = RobotExpression.IDLE,
                    partialTranscript = "",
                    errorMessage = "I didn't hear any speech. Please tap the mic and try again."
                )
            }
            return
        }

        chatPromptHistoryStore.savePrompt(text)

        val freshSettings = voiceSettingsProvider.getVoiceSettings()
        val userMessage = AssistantMessage(
            id = UUID.randomUUID().toString(),
            role = MessageRole.USER,
            text = text
        )

        val previousMessages = _uiState.value.messages
        val historySnapshot = previousMessages + userMessage

        _uiState.update { state ->
            state.copy(
                phase = AssistantPhase.THINKING,
                robotExpression = RobotExpression.THINKING,
                partialTranscript = "",
                lastUserTranscript = text,
                messages = historySnapshot,
                voiceSettings = freshSettings.copy(
                    speed = (freshSettings.speed * sessionSpeedMultiplier).coerceIn(0.5f, 2.0f)
                ),
                errorMessage = null,
                ttsWarning = null,
                isSendingRequest = true,
                whatsappQuickActions = emptyList()
            )
        }

        val localVoiceReply = tryHandleLocalVoiceCommand(text, previousMessages, fromVoice)
        if (localVoiceReply != null) {
            chatPromptHistoryStore.attachReplyToLatestPrompt(text, localVoiceReply.text)
            handleAiReplySuccess(
                reply = localVoiceReply.text,
                turnId = turnId,
                oneShotSpeedFactor = localVoiceReply.oneShotSpeedFactor
            )
            return
        }

        when (val waOutcome = whatsAppCoordinator.handleUserUtterance(text)) {
            WhatsAppTurnOutcome.NotHandled -> Unit
            is WhatsAppTurnOutcome.Respond,
            is WhatsAppTurnOutcome.RequestContactsPermission,
            is WhatsAppTurnOutcome.ReadyToSend -> {
                handleWhatsAppOutcome(waOutcome, turnId)
                return
            }
        }

        userMemoryStore.ingestUserMessage(text)
        val memorySummary = userMemoryStore.getMemorySummary()

        commandVerificationGate.canExecuteRestrictedAction(
            trustLevel = SpeakerTrustLevel.UNVERIFIED,
            actionName = "general_voice_chat"
        )

        val effectiveSettings = freshSettings.copy(
            speed = (freshSettings.speed * sessionSpeedMultiplier).coerceIn(0.5f, 2.0f)
        )

        activeRequestJob?.cancel()
        activeRequestJob = viewModelScope.launch {
            cancelActiveTts()

            val assistantMsgId = UUID.randomUUID().toString()
            var bubbleInserted = false
            val accumulated = StringBuilder()
            var streamedAnyDelta = false
            var terminalHandled = false
            val chunker = SpeechChunker()
            val requestStartMs = System.currentTimeMillis()
            var firstDeltaMs = -1L
            var firstChunkQueuedMs = -1L
            var firstAudioStartMs = -1L

            val ttsSession = ttsClient.startStreamingSession(
                settings = effectiveSettings,
                onStart = {
                    if (turnId != activeTurnId) return@startStreamingSession
                    if (firstAudioStartMs < 0L) {
                        firstAudioStartMs = System.currentTimeMillis()
                        val reqToAudio = firstAudioStartMs - requestStartMs
                        val deltaToAudio = if (firstDeltaMs > 0L) firstAudioStartMs - firstDeltaMs else -1L
                        safeVoiceLog(
                            "turn_audio_started requestToAudioMs=$reqToAudio " +
                                "firstDeltaToAudioMs=$deltaToAudio voice=${effectiveSettings.selectedVoiceId} " +
                                "lang=${effectiveSettings.languageTag}"
                        )
                    }
                    _uiState.update {
                        it.copy(
                            phase = AssistantPhase.SPEAKING,
                            robotExpression = RobotExpression.SPEAKING
                        )
                    }
                },
                onDone = {
                    if (turnId != activeTurnId) return@startStreamingSession
                    activeTtsSession = null
                    transitionToHappyThenIdle(turnId)
                },
                onError = { warning ->
                    if (turnId != activeTurnId) return@startStreamingSession
                    activeTtsSession = null
                    _uiState.update { it.copy(ttsWarning = warning) }
                    transitionToHappyThenIdle(turnId)
                }
            )
            activeTtsSession = ttsSession

            fun upsertAssistantBubble(
                bubbleText: String,
                richPayload: RichAssistantPayload? = null,
                finishRequest: Boolean = false
            ) {
                _uiState.update { state ->
                    val updatedMessages = if (!bubbleInserted) {
                        bubbleInserted = true
                        state.messages + AssistantMessage(
                            id = assistantMsgId,
                            role = MessageRole.ASSISTANT,
                            text = bubbleText,
                            richPayload = richPayload
                        )
                    } else {
                        state.messages.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(text = bubbleText, richPayload = richPayload ?: msg.richPayload)
                            } else {
                                msg
                            }
                        }
                    }
                    state.copy(
                        lastAssistantReply = bubbleText,
                        messages = updatedMessages,
                        isSendingRequest = if (finishRequest) false else state.isSendingRequest,
                        errorMessage = null,
                        activeBookingState = richPayload?.bookingState ?: state.activeBookingState
                    )
                }
            }

            try {
                repository.sendMessageStreaming(
                    message = text,
                    sessionHistory = historySnapshot,
                    memoryContext = memorySummary,
                    profileId = profileId,
                    languageName = freshSettings.languageName,
                    languageTag = freshSettings.languageTag
                ).collect { event ->
                    if (turnId != activeTurnId) return@collect

                    when (event) {
                        is NashaAiStreamResult.Delta -> {
                            val deltaText = event.text
                            if (deltaText.isNotEmpty()) {
                                if (firstDeltaMs < 0L) {
                                    firstDeltaMs = System.currentTimeMillis()
                                    safeVoiceLog("first_ai_delta requestToDeltaMs=${firstDeltaMs - requestStartMs}")
                                }
                                streamedAnyDelta = true
                                accumulated.append(deltaText)
                                upsertAssistantBubble(accumulated.toString())
                                val readyChunks = chunker.append(deltaText)
                                if (readyChunks.isNotEmpty() && firstChunkQueuedMs < 0L) {
                                    firstChunkQueuedMs = System.currentTimeMillis()
                                    safeVoiceLog("first_chunk_queued deltaToChunkMs=${firstChunkQueuedMs - firstDeltaMs}")
                                }
                                readyChunks.forEach { chunk ->
                                    ttsSession.enqueueChunk(chunk)
                                }
                            }
                        }

                        is NashaAiStreamResult.Completed -> {
                            terminalHandled = true
                            val doneMs = System.currentTimeMillis()
                            safeVoiceLog(
                                "ai_stream_completed totalAiMs=${doneMs - requestStartMs} streamedDeltas=$streamedAnyDelta"
                            )
                            val finalReply = event.reply.ifBlank { accumulated.toString() }.trim()
                            if (finalReply.isNotEmpty()) {
                                chatPromptHistoryStore.attachReplyToLatestPrompt(text, finalReply)
                            }
                            val action = event.deviceAction

                            if (action != null) {
                                handleCompletedWithDeviceAction(
                                    action = action,
                                    backendReply = finalReply,
                                    richPayload = event.richPayload,
                                    turnId = turnId,
                                    ttsSession = ttsSession,
                                    streamedAnyDelta = streamedAnyDelta,
                                    chunker = chunker,
                                    upsertBubble = { txt, payload -> upsertAssistantBubble(txt, payload, finishRequest = true) }
                                )
                            } else {
                                if (!streamedAnyDelta) {
                                    SpeechChunker.chunkAll(finalReply).forEach { chunk ->
                                        ttsSession.enqueueChunk(chunk)
                                    }
                                } else {
                                    chunker.flush().forEach { chunk ->
                                        ttsSession.enqueueChunk(chunk)
                                    }
                                }
                                upsertAssistantBubble(finalReply, event.richPayload, finishRequest = true)
                                ttsSession.finishInput()
                            }
                        }

                        is NashaAiStreamResult.Error -> {
                            terminalHandled = true
                            ttsSession.cancel()
                            if (activeTtsSession === ttsSession) activeTtsSession = null
                            _uiState.update { state ->
                                state.copy(
                                    phase = AssistantPhase.ERROR,
                                    robotExpression = RobotExpression.IDLE,
                                    isSendingRequest = false,
                                    errorMessage = event.userMessage
                                )
                            }
                        }
                    }
                }

                if (!terminalHandled && turnId == activeTurnId) {
                    val fallbackText = accumulated.toString().trim()
                    if (fallbackText.isNotEmpty()) {
                        chunker.flush().forEach { chunk -> ttsSession.enqueueChunk(chunk) }
                        upsertAssistantBubble(fallbackText, null, finishRequest = true)
                        ttsSession.finishInput()
                    } else {
                        ttsSession.cancel()
                        if (activeTtsSession === ttsSession) activeTtsSession = null
                        _uiState.update { state ->
                            state.copy(
                                phase = AssistantPhase.IDLE,
                                robotExpression = RobotExpression.IDLE,
                                isSendingRequest = false
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                ttsSession.cancel()
                if (activeTtsSession === ttsSession) activeTtsSession = null
                throw e
            }
        }
    }

    private fun handleCompletedWithDeviceAction(
        action: DeviceActionCommand,
        backendReply: String,
        richPayload: RichAssistantPayload?,
        turnId: Long,
        ttsSession: StreamingTtsSession,
        streamedAnyDelta: Boolean,
        chunker: SpeechChunker,
        upsertBubble: (String, RichAssistantPayload?) -> Unit
    ) {
        if (action.type.equals("send_whatsapp", ignoreCase = true)) {
            ttsSession.cancel()
            if (activeTtsSession === ttsSession) activeTtsSession = null
            when (val waOutcome = whatsAppCoordinator.handleBackendDeviceAction(action)) {
                WhatsAppTurnOutcome.NotHandled -> {
                    upsertBubble(backendReply, richPayload)
                    speakTextWithFreshSession(backendReply, turnId)
                }
                is WhatsAppTurnOutcome.Respond -> {
                    upsertBubble(waOutcome.replyText, null)
                    _uiState.update { it.copy(whatsappQuickActions = waOutcome.quickActions) }
                    speakTextWithFreshSession(waOutcome.replyText, turnId)
                }
                is WhatsAppTurnOutcome.RequestContactsPermission -> {
                    _uiState.update {
                        it.copy(
                            pendingWhatsAppContactsPermission = true,
                            whatsappQuickActions = emptyList()
                        )
                    }
                    upsertBubble(waOutcome.promptMessage, null)
                    speakTextWithFreshSession(waOutcome.promptMessage, turnId)
                }
                is WhatsAppTurnOutcome.ReadyToSend -> {
                    executeWhatsAppSend(waOutcome, turnId) { resultText ->
                        upsertBubble(resultText, null)
                        speakTextWithFreshSession(resultText, turnId)
                    }
                }
            }
            return
        }

        when (val execution = deviceActionExecutor.execute(action)) {
            is DeviceActionExecutionResult.Executed -> {
                val replyText = execution.spokenFeedback?.takeIf { it.isNotBlank() } ?: backendReply
                if (!streamedAnyDelta) {
                    SpeechChunker.chunkAll(replyText).forEach { chunk ->
                        ttsSession.enqueueChunk(chunk)
                    }
                    upsertBubble(replyText, richPayload)
                    ttsSession.finishInput()
                } else if (execution.spokenFeedback?.isNotBlank() == true && execution.spokenFeedback != backendReply) {
                    ttsSession.cancel()
                    if (activeTtsSession === ttsSession) activeTtsSession = null
                    upsertBubble(replyText, richPayload)
                    speakTextWithFreshSession(replyText, turnId)
                } else {
                    chunker.flush().forEach { chunk -> ttsSession.enqueueChunk(chunk) }
                    upsertBubble(replyText, richPayload)
                    ttsSession.finishInput()
                }
            }
            is DeviceActionExecutionResult.NeedsContactsPermission -> {
                ttsSession.cancel()
                if (activeTtsSession === ttsSession) activeTtsSession = null
                _uiState.update { it.copy(pendingContactsPermissionAction = execution.action) }
                val promptMsg = "Please grant Contacts permission so I can look up that contact."
                upsertBubble(promptMsg, null)
                speakTextWithFreshSession(promptMsg, turnId)
            }
            is DeviceActionExecutionResult.Failed -> {
                ttsSession.cancel()
                if (activeTtsSession === ttsSession) activeTtsSession = null
                upsertBubble(execution.reason, null)
                speakTextWithFreshSession(execution.reason, turnId)
            }
        }
    }

    private fun speakTextWithFreshSession(
        text: String,
        turnId: Long,
        oneShotSpeedFactor: Float = 1.0f
    ) {
        val baseSettings = voiceSettingsProvider.getVoiceSettings()
        val effectiveSettings = baseSettings.copy(
            speed = (baseSettings.speed * sessionSpeedMultiplier * oneShotSpeedFactor).coerceIn(0.5f, 2.0f)
        )
        ttsClient.speak(
            text = text,
            settings = effectiveSettings,
            onStart = {
                if (turnId != activeTurnId) return@speak
                _uiState.update {
                    it.copy(
                        phase = AssistantPhase.SPEAKING,
                        robotExpression = RobotExpression.SPEAKING
                    )
                }
            },
            onDone = {
                if (turnId != activeTurnId) return@speak
                transitionToHappyThenIdle(turnId)
            },
            onError = { warning ->
                if (turnId != activeTurnId) return@speak
                _uiState.update {
                    it.copy(ttsWarning = warning)
                }
                transitionToHappyThenIdle(turnId)
            }
        )
    }

    fun onContactsPermissionResult(granted: Boolean) {
        if (_uiState.value.pendingWhatsAppContactsPermission) {
            _uiState.update { it.copy(pendingWhatsAppContactsPermission = false) }
            val outcome = whatsAppCoordinator.onContactsPermissionResult(granted) ?: return
            handleWhatsAppOutcome(outcome, ++activeTurnId)
            return
        }

        val pendingAction = _uiState.value.pendingContactsPermissionAction ?: return
        _uiState.update { it.copy(pendingContactsPermissionAction = null) }

        val turnId = ++activeTurnId
        if (!granted) {
            handleAiReplySuccess(
                "Contacts permission was denied, so I couldn't look up that contact. You can tell me the phone number instead.",
                turnId
            )
            return
        }

        when (val execution = deviceActionExecutor.execute(pendingAction)) {
            is DeviceActionExecutionResult.Executed -> {
                val feedback = execution.spokenFeedback?.takeIf { it.isNotBlank() } ?: "Done."
                handleAiReplySuccess(feedback, turnId)
            }
            is DeviceActionExecutionResult.NeedsContactsPermission -> {
                handleAiReplySuccess(
                    "Contacts permission is still required to look up that contact.",
                    turnId
                )
            }
            is DeviceActionExecutionResult.Failed -> {
                handleAiReplySuccess(execution.reason, turnId)
            }
        }
    }

    private fun handleWhatsAppOutcome(
        outcome: WhatsAppTurnOutcome,
        turnId: Long
    ) {
        when (outcome) {
            WhatsAppTurnOutcome.NotHandled -> Unit
            is WhatsAppTurnOutcome.Respond -> {
                handleAiReplySuccess(
                    reply = outcome.replyText,
                    turnId = turnId,
                    whatsappQuickActions = outcome.quickActions
                )
            }
            is WhatsAppTurnOutcome.RequestContactsPermission -> {
                _uiState.update {
                    it.copy(
                        pendingWhatsAppContactsPermission = true,
                        whatsappQuickActions = emptyList()
                    )
                }
                handleAiReplySuccess(
                    reply = outcome.promptMessage,
                    turnId = turnId
                )
            }
            is WhatsAppTurnOutcome.ReadyToSend -> {
                executeWhatsAppSend(outcome, turnId) { resultText ->
                    handleAiReplySuccess(
                        reply = resultText,
                        turnId = turnId
                    )
                }
            }
        }
    }

    private fun executeWhatsAppSend(
        ready: WhatsAppTurnOutcome.ReadyToSend,
        turnId: Long,
        onCompleted: (String) -> Unit
    ) {
        val currentSettings = controlManager.getSettings()
        if (!currentSettings.whatsappMessagingEnabled) {
            onCompleted("WhatsApp messaging is currently disabled in Control Manager.")
            return
        }
        viewModelScope.launch {
            val sendResult = withContext(ioDispatcher) {
                when {
                    ready.contact != null -> whatsAppSender.sendToContact(
                        contact = ready.contact,
                        messageText = ready.messageText,
                        settings = currentSettings
                    )
                    ready.group != null -> whatsAppSender.sendToGroup(
                        group = ready.group,
                        messageText = ready.messageText,
                        settings = currentSettings
                    )
                    else -> null
                }
            }
            if (turnId != activeTurnId) return@launch
            onCompleted(sendResult?.userMessage ?: "No authorized WhatsApp recipient was selected.")
        }
    }

    private data class LocalVoiceResult(
        val text: String,
        val oneShotSpeedFactor: Float = 1.0f
    )

    private fun tryHandleLocalVoiceCommand(
        text: String,
        previousMessages: List<AssistantMessage>,
        fromVoice: Boolean = false
    ): LocalVoiceResult? {
        val lower = text.lowercase().trim()

        if (Regex("\\b(?:speak|talk)\\s+(?:a\\s+bit\\s+|much\\s+)?faster\\b|\\bspeed\\s+up\\b").containsMatchIn(lower)) {
            sessionSpeedMultiplier = (sessionSpeedMultiplier * 1.25f).coerceIn(0.6f, 1.8f)
            return LocalVoiceResult("Sure, I'll speak faster from now on.")
        }
        if (Regex("\\b(?:speak|talk)\\s+(?:a\\s+bit\\s+|much\\s+)?(?:slower|more\\s+slowly)\\b|\\bslow\\s+down\\b").containsMatchIn(lower)) {
            sessionSpeedMultiplier = (sessionSpeedMultiplier * 0.78f).coerceIn(0.55f, 1.8f)
            return LocalVoiceResult("Got it, I'll speak more slowly from now on.")
        }
        if (Regex("\\b(?:reset|normal)\\s+(?:speech|voice)\\s+speed\\b").containsMatchIn(lower)) {
            sessionSpeedMultiplier = 1.0f
            return LocalVoiceResult("I have reset my voice speed to normal.")
        }

        val isRepeatRequest =
            Regex("\\brepeat\\b.*\\b(?:last|that|again|sentence|slowly|slower)\\b").containsMatchIn(lower) ||
                Regex("\\bsay\\s+that\\s+again\\b|^repeat[.!?]?$").containsMatchIn(lower)
        if (isRepeatRequest) {
            val ignoredVoiceControlReplies = setOf(
                "Sure, I'll speak faster from now on.",
                "Got it, I'll speak more slowly from now on.",
                "I have reset my voice speed to normal."
            )
            val lastReply = previousMessages
                .lastOrNull {
                    it.role == MessageRole.ASSISTANT && it.text.trim() !in ignoredVoiceControlReplies
                }
                ?.text
                ?.trim()
                .orEmpty()
                .ifEmpty {
                    _uiState.value.lastAssistantReply.trim()
                        .takeUnless { it in ignoredVoiceControlReplies }
                        .orEmpty()
                }

            if (lastReply.isEmpty()) {
                return LocalVoiceResult("I haven't said anything yet in this conversation.")
            }

            val wantsLastSentence = lower.contains("sentence")
            val textToRepeat = if (wantsLastSentence) {
                lastReply
                    .split(Regex("(?<=[.!?。！？।؟])\\s+"))
                    .lastOrNull { it.isNotBlank() }
                    ?.trim()
                    ?: lastReply
            } else {
                lastReply
            }

            val wantsSlowly = lower.contains("slow")
            return LocalVoiceResult(
                text = textToRepeat,
                oneShotSpeedFactor = if (wantsSlowly) 0.72f else 1.0f
            )
        }

        when (val reminderIntent = ReminderCommandParser.parse(text)) {
            is ParsedReminderIntent.Create -> {
                val saved = reminderRepository.addReminder(
                    title = reminderIntent.title,
                    date = reminderIntent.date,
                    time = reminderIntent.time,
                    source = if (fromVoice) "voice" else "phone",
                    triggerAtEpochMs = reminderIntent.triggerAtEpochMs
                )
                val activeCount = reminderRepository.getAllVisible().count { !it.completed }
                return LocalVoiceResult(
                    "Reminder saved (${activeCount} active): \"${saved.title}\" for ${saved.date} at ${saved.time}. It's now in your Reminders section."
                )
            }
            ParsedReminderIntent.ListOrCount -> {
                val active = reminderRepository.getAllVisible().filterNot { it.completed }
                return if (active.isEmpty()) {
                    LocalVoiceResult("You have 0 active reminders right now.")
                } else {
                    val preview = active.take(5).joinToString("; ") { "${it.title} (${it.date} at ${it.time})" }
                    val suffix = if (active.size > 5) ", and ${active.size - 5} more." else "."
                    LocalVoiceResult(
                        "You have ${active.size} active ${if (active.size == 1) "reminder" else "reminders"}: $preview$suffix"
                    )
                }
            }
            null -> Unit
        }

        return null
    }

    private fun handleAiReplySuccess(
        reply: String,
        turnId: Long,
        oneShotSpeedFactor: Float = 1.0f,
        richPayload: RichAssistantPayload? = null,
        whatsappQuickActions: List<WhatsAppQuickAction> = emptyList()
    ) {
        val baseSettings = voiceSettingsProvider.getVoiceSettings()
        val assistantMessage = AssistantMessage(
            id = UUID.randomUUID().toString(),
            role = MessageRole.ASSISTANT,
            text = reply,
            richPayload = richPayload
        )

        _uiState.update { state ->
            state.copy(
                phase = AssistantPhase.THINKING,
                robotExpression = RobotExpression.THINKING,
                lastAssistantReply = reply,
                messages = state.messages + assistantMessage,
                voiceSettings = baseSettings.copy(
                    speed = (baseSettings.speed * sessionSpeedMultiplier).coerceIn(0.5f, 2.0f)
                ),
                isSendingRequest = false,
                errorMessage = null,
                whatsappQuickActions = whatsappQuickActions,
                activeBookingState = richPayload?.bookingState ?: state.activeBookingState
            )
        }

        sendDisplayToRobot(richPayload, reply, RobotExpression.SPEAKING)
        speakTextWithFreshSession(
            text = reply,
            turnId = turnId,
            oneShotSpeedFactor = oneShotSpeedFactor
        )
    }

    private fun transitionToHappyThenIdle(turnId: Long) {
        happyResetJob?.cancel()
        _uiState.update {
            it.copy(
                phase = AssistantPhase.HAPPY,
                robotExpression = RobotExpression.HAPPY
            )
        }
        if (happyResetDelayMs <= 0L) {
            _uiState.update {
                it.copy(
                    phase = AssistantPhase.IDLE,
                    robotExpression = RobotExpression.IDLE
                )
            }
            return
        }
        happyResetJob = viewModelScope.launch {
            delay(happyResetDelayMs)
            if (turnId == activeTurnId && _uiState.value.phase == AssistantPhase.HAPPY) {
                _uiState.update {
                    it.copy(
                        phase = AssistantPhase.IDLE,
                        robotExpression = RobotExpression.IDLE
                    )
                }
            }
        }
    }

    private fun safeVoiceLog(message: String) {
        try {
            android.util.Log.d("LoveBotVoiceTiming", message)
        } catch (_: Throwable) {
        }
    }

    override fun onCleared() {
        activeTurnId++
        activeRequestJob?.cancel()
        happyResetJob?.cancel()
        cancelActiveTts()
        speechClient.destroy()
        ttsClient.shutdown()
    }

    companion object {
        fun provideFactory(context: Context): ViewModelProvider.Factory {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(
                SharedPrefsVoiceSettingsProvider.PREFS_NAME,
                Context.MODE_PRIVATE
            )
            val memoryPrefs = appContext.getSharedPreferences(
                SharedPreferencesUserMemoryStore.PREFS_NAME,
                Context.MODE_PRIVATE
            )
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val apiService = NashaAiApiService()
                    val repository = NashaAiRepository(
                        apiService = apiService,
                        isNetworkAvailable = { appContext.hasActiveInternetConnection() }
                    )
                    val settingsProvider = SharedPrefsVoiceSettingsProvider(prefs)
                    val userMemoryStore = SharedPreferencesUserMemoryStore(memoryPrefs)
                    val speechManager = AndroidSpeechRecognitionManager(appContext)
                    val esp32Transmitter = HttpEsp32AudioTransmitter()
                    val profileId = settingsProvider.getOrCreateProfileId()
                    val deviceSecret = settingsProvider.getOrCreateDeviceSecret()
                    val kokoroModelManager = KokoroModelManager.getInstance(appContext)
                    val piperModelManager = PiperModelManager.getInstance(appContext)
                    val localKokoroEngine = SherpaOnnxKokoroEngine.getInstance(kokoroModelManager)
                    val localPiperEngine = SherpaOnnxPiperEngine.getInstance(piperModelManager)
                    val compositeEngine = CompositeLocalNeuralTtsEngine(
                        kokoroEngine = localKokoroEngine,
                        piperEngine = localPiperEngine
                    )
                    val ttsManager = DynamicVoiceTtsClient(
                        context = appContext,
                        audioTransmitter = esp32Transmitter,
                        profileId = profileId,
                        deviceSecret = deviceSecret,
                        localEngine = compositeEngine,
                        warmUpSettingsProvider = { settingsProvider.getVoiceSettings() }
                    )
                    val controlManager = ControlManagerRepository.getInstance(appContext)
                    val contactLookup = AndroidDeviceContactLookup(appContext)
                    val whatsAppSender = AndroidWhatsAppMessageSender(appContext)
                    val chatPromptHistoryStore = ChatPromptHistoryStore.getInstance(appContext)
                    val reminderRepository = ReminderRepository.getInstance(appContext)
                    val deviceActionExecutor = AndroidDeviceActionExecutor(
                        context = appContext,
                        controlManager = controlManager,
                        whatsAppSender = whatsAppSender
                    )
                    val esp32DisplayClient = Esp32DisplayClient(
                        hostProvider = {
                            prefs.getString(
                                Esp32DisplayClient.PREF_HOST,
                                Esp32DisplayClient.DEFAULT_HOST
                            ) ?: Esp32DisplayClient.DEFAULT_HOST
                        },
                        enabledProvider = {
                            prefs.getBoolean(Esp32DisplayClient.PREF_ENABLED, true)
                        }
                    )
                    return VoiceAssistantViewModel(
                        repository = repository,
                        voiceSettingsProvider = settingsProvider,
                        speechClient = speechManager,
                        ttsClient = ttsManager,
                        userMemoryStore = userMemoryStore,
                        deviceActionExecutor = deviceActionExecutor,
                        profileId = profileId,
                        controlManager = controlManager,
                        deviceContactLookup = contactLookup,
                        whatsAppSender = whatsAppSender,
                        chatPromptHistoryStore = chatPromptHistoryStore,
                        esp32DisplayClient = esp32DisplayClient,
                        reminderRepository = reminderRepository
                    ) as T
                }
            }
        }
    }
}
