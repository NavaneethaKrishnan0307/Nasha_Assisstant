package com.lovebot.connect.assistant.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.lovebot.connect.RobotExpression
import com.lovebot.connect.assistant.device.AndroidDeviceActionExecutor
import com.lovebot.connect.assistant.device.DeviceActionExecutionResult
import com.lovebot.connect.assistant.device.DeviceActionExecutor
import com.lovebot.connect.assistant.device.NoOpDeviceActionExecutor
import com.lovebot.connect.assistant.memory.InMemoryUserMemoryStore
import com.lovebot.connect.assistant.memory.SharedPreferencesUserMemoryStore
import com.lovebot.connect.assistant.memory.UserMemoryStore
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.AssistantPhase
import com.lovebot.connect.assistant.model.AssistedBookingState
import com.lovebot.connect.assistant.model.CommandVerificationGate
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
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.repository.hasActiveInternetConnection
import com.lovebot.connect.assistant.hardware.HttpEsp32AudioTransmitter
import com.lovebot.connect.assistant.voice.AndroidSpeechRecognitionManager
import com.lovebot.connect.assistant.voice.DynamicVoiceTtsClient
import com.lovebot.connect.assistant.voice.KokoroModelManager
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.assistant.voice.SherpaOnnxKokoroEngine
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceSettingsProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
    private val profileId: String = ""
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        VoiceAssistantUiState(
            speechRecognitionAvailable = speechClient.isRecognitionAvailable(),
            voiceSettings = voiceSettingsProvider.getVoiceSettings()
        )
    )
    val uiState: StateFlow<VoiceAssistantUiState> = _uiState.asStateFlow()

    private var activeRequestJob: Job? = null
    private var happyResetJob: Job? = null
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
                // Request in flight; wait for response or allow user to keep viewing progress.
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
        ttsClient.stop()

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
                    onTranscriptRecognized(text, turnId)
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
        happyResetJob?.cancel()
        ttsClient.stop()
        _uiState.update { state ->
            if (state.phase == AssistantPhase.SPEAKING) {
                state.copy(
                    phase = AssistantPhase.IDLE,
                    robotExpression = RobotExpression.IDLE
                )
            } else {
                state
            }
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
        ttsClient.stop()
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
        ttsClient.stop()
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
        ttsClient.stop()
        _uiState.update { state ->
            state.copy(
                phase = AssistantPhase.IDLE,
                robotExpression = RobotExpression.IDLE,
                partialTranscript = "",
                isSendingRequest = false,
                pendingContactsPermissionAction = null
            )
        }
    }

    internal fun onTranscriptRecognized(rawText: String, turnId: Long = activeTurnId) {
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
                errorMessage = null,
                ttsWarning = null,
                isSendingRequest = true
            )
        }

        val localVoiceReply = tryHandleLocalVoiceCommand(text, previousMessages)
        if (localVoiceReply != null) {
            handleAiReplySuccess(
                reply = localVoiceReply.text,
                turnId = turnId,
                oneShotSpeedFactor = localVoiceReply.oneShotSpeedFactor
            )
            return
        }

        userMemoryStore.ingestUserMessage(text)
        val memorySummary = userMemoryStore.getMemorySummary()

        // Future extension point: commandVerificationGate check before restricted hardware/account commands.
        commandVerificationGate.canExecuteRestrictedAction(
            trustLevel = SpeakerTrustLevel.UNVERIFIED,
            actionName = "general_voice_chat"
        )

        activeRequestJob?.cancel()
        activeRequestJob = viewModelScope.launch {
            val result = repository.sendMessage(
                message = text,
                sessionHistory = historySnapshot,
                memoryContext = memorySummary,
                profileId = profileId
            )
            if (turnId != activeTurnId) return@launch

            when (result) {
                is NashaAiResult.Success -> handleRepositorySuccess(result, turnId)
                is NashaAiResult.Error -> {
                    _uiState.update { state ->
                        state.copy(
                            phase = AssistantPhase.ERROR,
                            robotExpression = RobotExpression.IDLE,
                            isSendingRequest = false,
                            errorMessage = result.userMessage
                        )
                    }
                }
            }
        }
    }

    private fun handleRepositorySuccess(result: NashaAiResult.Success, turnId: Long) {
        val action = result.deviceAction
        if (action == null) {
            handleAiReplySuccess(result.reply, turnId, richPayload = result.richPayload)
            return
        }

        when (val execution = deviceActionExecutor.execute(action)) {
            is DeviceActionExecutionResult.Executed -> {
                val replyText = execution.spokenFeedback?.takeIf { it.isNotBlank() } ?: result.reply
                handleAiReplySuccess(replyText, turnId, richPayload = result.richPayload)
            }
            is DeviceActionExecutionResult.NeedsContactsPermission -> {
                _uiState.update { it.copy(pendingContactsPermissionAction = execution.action) }
                handleAiReplySuccess(
                    "Please grant Contacts permission so I can look up that contact.",
                    turnId
                )
            }
            is DeviceActionExecutionResult.Failed -> {
                handleAiReplySuccess(execution.reason, turnId)
            }
        }
    }

    fun onContactsPermissionResult(granted: Boolean) {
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

    private data class LocalVoiceResult(
        val text: String,
        val oneShotSpeedFactor: Float = 1.0f
    )

    private fun tryHandleLocalVoiceCommand(
        text: String,
        previousMessages: List<AssistantMessage>
    ): LocalVoiceResult? {
        val lower = text.lowercase().trim()

        // 1. Speech speed adjustments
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

        // 2. Repeat last reply or last sentence (optionally slowly)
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
                    .split(Regex("(?<=[.!?])\\s+"))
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

        return null
    }

    private fun handleAiReplySuccess(
        reply: String,
        turnId: Long,
        oneShotSpeedFactor: Float = 1.0f,
        richPayload: RichAssistantPayload? = null
    ) {
        val baseSettings = voiceSettingsProvider.getVoiceSettings()
        val effectiveSettings = baseSettings.copy(
            speed = (baseSettings.speed * sessionSpeedMultiplier * oneShotSpeedFactor).coerceIn(0.5f, 2.0f)
        )
        val assistantMessage = AssistantMessage(
            id = UUID.randomUUID().toString(),
            role = MessageRole.ASSISTANT,
            text = reply,
            richPayload = richPayload
        )

        _uiState.update { state ->
            state.copy(
                // Keep THINKING while TTS prepares audio; switch to SPEAKING only in onStart so mouth syncs with real sound.
                phase = AssistantPhase.THINKING,
                robotExpression = RobotExpression.THINKING,
                lastAssistantReply = reply,
                messages = state.messages + assistantMessage,
                voiceSettings = baseSettings.copy(
                    speed = (baseSettings.speed * sessionSpeedMultiplier).coerceIn(0.5f, 2.0f)
                ),
                isSendingRequest = false,
                errorMessage = null,
                activeBookingState = richPayload?.bookingState ?: state.activeBookingState
            )
        }

        ttsClient.speak(
            text = reply,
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

    override fun onCleared() {
        activeTurnId++
        activeRequestJob?.cancel()
        happyResetJob?.cancel()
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
                    val localKokoroEngine = SherpaOnnxKokoroEngine(kokoroModelManager)
                    val ttsManager = DynamicVoiceTtsClient(
                        context = appContext,
                        audioTransmitter = esp32Transmitter,
                        profileId = profileId,
                        deviceSecret = deviceSecret,
                        localEngine = localKokoroEngine
                    )
                    val deviceActionExecutor = AndroidDeviceActionExecutor(appContext)
                    return VoiceAssistantViewModel(
                        repository = repository,
                        voiceSettingsProvider = settingsProvider,
                        speechClient = speechManager,
                        ttsClient = ttsManager,
                        userMemoryStore = userMemoryStore,
                        deviceActionExecutor = deviceActionExecutor,
                        profileId = profileId
                    ) as T
                }
            }
        }
    }
}
