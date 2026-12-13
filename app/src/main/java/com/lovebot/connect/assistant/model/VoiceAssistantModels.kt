package com.lovebot.connect.assistant.model

import com.lovebot.connect.RobotExpression
import com.lovebot.connect.assistant.control.WhatsAppQuickAction

enum class AssistantPhase {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    HAPPY,
    ERROR
}

enum class MessageRole {
    USER,
    ASSISTANT
}

data class AssistantMessage(
    val id: String,
    val role: MessageRole,
    val text: String,
    val timestampMillis: Long = System.currentTimeMillis(),
    val richPayload: RichAssistantPayload? = null
)

enum class MicPermissionState {
    UNKNOWN,
    GRANTED,
    DENIED,
    PERMANENTLY_DENIED
}

/**
 * Future extension point for speaker verification / owner-only commands.
 * Currently unused for general voice conversation so anyone can talk to LoveBot.
 */
enum class SpeakerTrustLevel {
    UNVERIFIED,
    TRUSTED_OWNER
}

interface CommandVerificationGate {
    fun canExecuteRestrictedAction(trustLevel: SpeakerTrustLevel, actionName: String): Boolean
}

object OpenConversationVerificationGate : CommandVerificationGate {
    override fun canExecuteRestrictedAction(
        trustLevel: SpeakerTrustLevel,
        actionName: String
    ): Boolean = true
}

data class VoiceSettings(
    val pitch: Float = 1.0f,
    val speed: Float = 1.0f,
    val languageName: String = "English (US)",
    val languageTag: String = "en-US",
    val persona: String = "Female",
    val botName: String = "LoveBot",
    val userNickname: String = "Darling",
    val selectedVoiceId: String = "kokoro_af_heart",
    val selectedVoiceName: String = "Nasha Female (Heart)",
    val selectedVoiceEngine: String = "kokoro",
    val selectedVoiceModelPath: String = "",
    val selectedSpeakerId: Int = 0,
    val voiceEffect: String = "natural",
    val ttsServerUrl: String = "https://nasha-ai.navaneethakrishnan0307.workers.dev",
    val esp32AudioSyncEnabled: Boolean = false,
    val esp32Host: String = "192.168.4.1",
    // Selected character (Mother, Girlfriend, Funny, ...). Sent to the Worker
    // so the reply tone matches the chosen personality, not just the voice.
    val personality: String = "Mother"
) {
    val isMalePersona: Boolean
        get() = persona in listOf("Male", "Boy")

    val effectivePitch: Float
        get() {
            val personaOffset = when (persona) {
                "Male" -> 0.65f
                "Boy" -> 1.22f
                "Female" -> 1.05f
                "Lady" -> 0.92f
                "Child" -> 1.55f
                "Small Baby" -> 1.85f
                "Cute Robot" -> 1.35f
                "Soft Whisper" -> 0.88f
                else -> 1.0f
            }
            return (pitch * personaOffset).coerceIn(0.5f, 2.0f)
        }

    val effectiveSpeed: Float
        get() {
            val personaOffset = when (persona) {
                "Small Baby" -> 1.18f
                "Child" -> 1.12f
                "Boy" -> 1.10f
                "Male" -> 0.95f
                "Lady" -> 0.96f
                "Soft Whisper" -> 0.85f
                else -> 1.0f
            }
            return (speed * personaOffset).coerceIn(0.5f, 2.0f)
        }
}

data class DeviceActionCommand(
    val type: String,
    val hour: Int? = null,
    val minute: Int? = null,
    val durationSeconds: Int? = null,
    val label: String? = null,
    val phoneNumber: String? = null,
    val contactName: String? = null,
    val messageText: String? = null,
    val date: String? = null,
    val time: String? = null,
    val appName: String? = null,
    val enabled: Boolean? = null,
    val isGroup: Boolean? = null
)

data class VoiceAssistantUiState(
    val phase: AssistantPhase = AssistantPhase.IDLE,
    val robotExpression: RobotExpression = RobotExpression.IDLE,
    val partialTranscript: String = "",
    val lastUserTranscript: String = "",
    val lastAssistantReply: String = "",
    val messages: List<AssistantMessage> = emptyList(),
    val errorMessage: String? = null,
    val ttsWarning: String? = null,
    val micPermissionState: MicPermissionState = MicPermissionState.UNKNOWN,
    val speechRecognitionAvailable: Boolean = true,
    val ttsReady: Boolean = false,
    val voiceSettings: VoiceSettings = VoiceSettings(),
    val isSendingRequest: Boolean = false,
    val pendingContactsPermissionAction: DeviceActionCommand? = null,
    val pendingWhatsAppContactsPermission: Boolean = false,
    val whatsappQuickActions: List<WhatsAppQuickAction> = emptyList(),
    val activeBookingState: AssistedBookingState? = null,
    val pendingProviderReturnVerification: ProviderActionLink? = null
)
