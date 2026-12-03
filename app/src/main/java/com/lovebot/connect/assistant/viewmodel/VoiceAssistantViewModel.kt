package com.lovebot.connect.assistant.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.lovebot.connect.RobotExpression
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.AssistantPhase
import com.lovebot.connect.assistant.model.CommandVerificationGate
import com.lovebot.connect.assistant.model.MessageRole
import com.lovebot.connect.assistant.model.MicPermissionState
import com.lovebot.connect.assistant.model.OpenConversationVerificationGate
import com.lovebot.connect.assistant.model.SpeakerTrustLevel
import com.lovebot.connect.assistant.model.VoiceAssistantUiState
import com.lovebot.connect.assistant.network.NashaAiApiService
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiRepository
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.repository.hasActiveInternetConnection
import com.lovebot.connect.assistant.voice.AndroidSpeechRecognitionManager
import com.lovebot.connect.assistant.voice.AndroidTextToSpeechManager
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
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
    private val happyResetDelayMs: Long = 2000L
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
                isSendingRequest = false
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
                isSendingRequest = false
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

        val historySnapshot = _uiState.value.messages + userMessage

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

        // Future extension point: commandVerificationGate check before restricted hardware/account commands.
        commandVerificationGate.canExecuteRestrictedAction(
            trustLevel = SpeakerTrustLevel.UNVERIFIED,
            actionName = "general_voice_chat"
        )

        activeRequestJob?.cancel()
        activeRequestJob = viewModelScope.launch {
            val result = repository.sendMessage(
                message = text,
                sessionHistory = historySnapshot
            )
            if (turnId != activeTurnId) return@launch

            when (result) {
                is NashaAiResult.Success -> handleAiReplySuccess(result.reply, turnId)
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

    private fun handleAiReplySuccess(reply: String, turnId: Long) {
        val latestSettings = voiceSettingsProvider.getVoiceSettings()
        val assistantMessage = AssistantMessage(
            id = UUID.randomUUID().toString(),
            role = MessageRole.ASSISTANT,
            text = reply
        )

        _uiState.update { state ->
            state.copy(
                phase = AssistantPhase.SPEAKING,
                robotExpression = RobotExpression.SPEAKING,
                lastAssistantReply = reply,
                messages = state.messages + assistantMessage,
                voiceSettings = latestSettings,
                isSendingRequest = false,
                errorMessage = null
            )
        }

        ttsClient.speak(
            text = reply,
            settings = latestSettings,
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
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val apiService = NashaAiApiService()
                    val repository = NashaAiRepository(
                        apiService = apiService,
                        isNetworkAvailable = { appContext.hasActiveInternetConnection() }
                    )
                    val settingsProvider = SharedPrefsVoiceSettingsProvider(prefs)
                    val speechManager = AndroidSpeechRecognitionManager(appContext)
                    val ttsManager = AndroidTextToSpeechManager(appContext)
                    return VoiceAssistantViewModel(
                        repository = repository,
                        voiceSettingsProvider = settingsProvider,
                        speechClient = speechManager,
                        ttsClient = ttsManager
                    ) as T
                }
            }
        }
    }
}
