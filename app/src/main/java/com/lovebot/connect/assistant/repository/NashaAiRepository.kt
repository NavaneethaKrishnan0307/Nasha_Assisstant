package com.lovebot.connect.assistant.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.DeviceActionCommand
import com.lovebot.connect.assistant.model.MessageRole
import com.lovebot.connect.assistant.model.RichAssistantPayload
import com.lovebot.connect.assistant.network.NashaAiApiService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

sealed interface NashaAiResult {
    data class Success(
        val reply: String,
        val deviceAction: DeviceActionCommand? = null,
        val richPayload: RichAssistantPayload? = null
    ) : NashaAiResult
    data class Error(
        val userMessage: String,
        val cause: NashaAiApiService.ApiError
    ) : NashaAiResult
}

sealed interface NashaAiStreamResult {
    data class Delta(val text: String) : NashaAiStreamResult
    data class Completed(
        val reply: String,
        val deviceAction: DeviceActionCommand? = null,
        val richPayload: RichAssistantPayload? = null
    ) : NashaAiStreamResult
    data class Error(
        val userMessage: String,
        val cause: NashaAiApiService.ApiError
    ) : NashaAiStreamResult
}

interface AssistantRepository {
    /**
     * Sends the latest spoken message along with recent [sessionHistory] to the AI backend
     * so multi-turn memory and follow-ups work seamlessly.
     */
    suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage> = emptyList()
    ): NashaAiResult

    /**
     * Sends the latest spoken message with both [sessionHistory] and persistent [memoryContext]
     * from earlier conversations.
     */
    suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage>,
        memoryContext: String
    ): NashaAiResult = sendMessage(message, sessionHistory)

    /**
     * Sends the latest spoken message with [sessionHistory], [memoryContext], and optional [profileId]
     * for per-user lifestyle preferences and food-location state on the Worker.
     */
    suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage>,
        memoryContext: String,
        profileId: String
    ): NashaAiResult = sendMessage(message, sessionHistory, memoryContext)

    /**
     * Sends the latest spoken message with explicit [languageName] and [languageTag].
     */
    suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage>,
        memoryContext: String,
        profileId: String,
        languageName: String,
        languageTag: String
    ): NashaAiResult = sendMessage(message, sessionHistory, memoryContext, profileId)

    /**
     * Sends the message with the selected [personality], [botName], and [userNickname]
     * so the backend can style the reply tone. Defaults keep older callers/fakes intact.
     */
    suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage>,
        memoryContext: String,
        profileId: String,
        languageName: String,
        languageTag: String,
        personality: String = "",
        botName: String = "",
        userNickname: String = ""
    ): NashaAiResult = sendMessage(message, sessionHistory, memoryContext, profileId, languageName, languageTag)

    /**
     * Streams AI response deltas incrementally so TTS synthesis can start on the very first
     * sentence without waiting for the entire response.
     */
    fun sendMessageStreaming(
        message: String,
        sessionHistory: List<AssistantMessage> = emptyList(),
        memoryContext: String = "",
        profileId: String = "",
        languageName: String = "",
        languageTag: String = "",
        personality: String = "",
        botName: String = "",
        userNickname: String = ""
    ): Flow<NashaAiStreamResult> = sendMessageStreaming(
        message = message,
        sessionHistory = sessionHistory,
        memoryContext = memoryContext,
        profileId = profileId,
        languageName = languageName,
        languageTag = languageTag
    )

    fun sendMessageStreaming(
        message: String,
        sessionHistory: List<AssistantMessage> = emptyList(),
        memoryContext: String = "",
        profileId: String = "",
        languageName: String = "",
        languageTag: String = ""
    ): Flow<NashaAiStreamResult> = flow {
        when (val result = sendMessage(message, sessionHistory, memoryContext, profileId, languageName, languageTag)) {
            is NashaAiResult.Success -> emit(
                NashaAiStreamResult.Completed(
                    reply = result.reply,
                    deviceAction = result.deviceAction,
                    richPayload = result.richPayload
                )
            )
            is NashaAiResult.Error -> emit(
                NashaAiStreamResult.Error(
                    userMessage = result.userMessage,
                    cause = result.cause
                )
            )
        }
    }
}

class NashaAiRepository(
    private val apiService: NashaAiApiService,
    private val isNetworkAvailable: () -> Boolean
) : AssistantRepository {

    override suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage>
    ): NashaAiResult = sendMessage(message, sessionHistory, "", "", "", "")

    override suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage>,
        memoryContext: String
    ): NashaAiResult = sendMessage(message, sessionHistory, memoryContext, "", "", "")

    override suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage>,
        memoryContext: String,
        profileId: String
    ): NashaAiResult = sendMessage(message, sessionHistory, memoryContext, profileId, "", "")

    override suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage>,
        memoryContext: String,
        profileId: String,
        languageName: String,
        languageTag: String
    ): NashaAiResult = sendMessage(
        message = message,
        sessionHistory = sessionHistory,
        memoryContext = memoryContext,
        profileId = profileId,
        languageName = languageName,
        languageTag = languageTag,
        personality = "",
        botName = "",
        userNickname = ""
    )

    override suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage>,
        memoryContext: String,
        profileId: String,
        languageName: String,
        languageTag: String,
        personality: String,
        botName: String,
        userNickname: String
    ): NashaAiResult {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) {
            return NashaAiResult.Error(
                userMessage = "I didn't catch any words. Please try speaking again.",
                cause = NashaAiApiService.ApiError.EmptyReply
            )
        }

        if (!isNetworkAvailable()) {
            return NashaAiResult.Error(
                userMessage = "No internet connection. Check your Wi-Fi or mobile data and try again.",
                cause = NashaAiApiService.ApiError.NoInternet
            )
        }

        val historyTurns = buildHistoryTurns(sessionHistory, trimmed)
        return when (
            val outcome = apiService.sendMessage(
                message = trimmed,
                history = historyTurns,
                memory = memoryContext,
                profileId = profileId,
                language = languageName,
                languageTag = languageTag,
                personality = personality,
                botName = botName,
                userNickname = userNickname
            )
        ) {
            is NashaAiApiService.ApiOutcome.Success -> NashaAiResult.Success(
                reply = outcome.reply,
                deviceAction = outcome.deviceAction,
                richPayload = outcome.richPayload
            )
            is NashaAiApiService.ApiOutcome.Failure -> NashaAiResult.Error(
                userMessage = mapErrorMessage(outcome.error),
                cause = outcome.error
            )
        }
    }

    override fun sendMessageStreaming(
        message: String,
        sessionHistory: List<AssistantMessage>,
        memoryContext: String,
        profileId: String,
        languageName: String,
        languageTag: String
    ): Flow<NashaAiStreamResult> = sendMessageStreaming(
        message = message,
        sessionHistory = sessionHistory,
        memoryContext = memoryContext,
        profileId = profileId,
        languageName = languageName,
        languageTag = languageTag,
        personality = "",
        botName = "",
        userNickname = ""
    )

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
        val trimmed = message.trim()
        if (trimmed.isEmpty()) {
            return flow {
                emit(
                    NashaAiStreamResult.Error(
                        userMessage = "I didn't catch any words. Please try speaking again.",
                        cause = NashaAiApiService.ApiError.EmptyReply
                    )
                )
            }
        }
        if (!isNetworkAvailable()) {
            return flow {
                emit(
                    NashaAiStreamResult.Error(
                        userMessage = "No internet connection. Check your Wi-Fi or mobile data and try again.",
                        cause = NashaAiApiService.ApiError.NoInternet
                    )
                )
            }
        }

        val historyTurns = buildHistoryTurns(sessionHistory, trimmed)
        return apiService.sendMessageStreaming(
            message = trimmed,
            history = historyTurns,
            memory = memoryContext,
            profileId = profileId,
            language = languageName,
            languageTag = languageTag,
            personality = personality,
            botName = botName,
            userNickname = userNickname
        ).map { event ->
            when (event) {
                is NashaAiApiService.StreamEvent.Delta -> NashaAiStreamResult.Delta(event.text)
                is NashaAiApiService.StreamEvent.Completed -> NashaAiStreamResult.Completed(
                    reply = event.reply,
                    deviceAction = event.deviceAction,
                    richPayload = event.richPayload
                )
                is NashaAiApiService.StreamEvent.Error -> NashaAiStreamResult.Error(
                    userMessage = mapErrorMessage(event.error),
                    cause = event.error
                )
            }
        }
    }

    private fun buildHistoryTurns(
        sessionHistory: List<AssistantMessage>,
        trimmedPrompt: String
    ): List<NashaAiApiService.ChatTurn> {
        val priorMessages = if (
            sessionHistory.lastOrNull()?.role == MessageRole.USER &&
            sessionHistory.lastOrNull()?.text?.trim() == trimmedPrompt
        ) {
            sessionHistory.dropLast(1)
        } else {
            sessionHistory
        }

        return priorMessages
            .takeLast(MAX_HISTORY_TURNS)
            .map { msg ->
                NashaAiApiService.ChatTurn(
                    role = if (msg.role == MessageRole.ASSISTANT) "assistant" else "user",
                    content = msg.text
                )
            }
    }

    companion object {
        private const val MAX_HISTORY_TURNS = 12
    }

    private fun mapErrorMessage(error: NashaAiApiService.ApiError): String = when (error) {
        NashaAiApiService.ApiError.NoInternet ->
            "No internet connection. Check your Wi-Fi or mobile data and try again."
        NashaAiApiService.ApiError.Timeout ->
            "Still couldn't finish fetching live results after waiting. Please try again."
        is NashaAiApiService.ApiError.HttpError -> {
            val lowerMsg = error.message.lowercase()
            if (lowerMsg.contains("4006") || lowerMsg.contains("10,000 neurons") || lowerMsg.contains("daily free allocation")) {
                "Daily Cloudflare AI free quota (10,000 neurons) is reached. It resets at 5:30 AM IST, or upgrade to Cloudflare Workers Paid."
            } else {
                when (error.code) {
                    in 500..599 -> "LoveBot AI service is temporarily unavailable (${error.code}). Please try again."
                    429 -> "Too many requests right now. Please wait a moment and try again."
                    else -> "AI request failed (HTTP ${error.code}). Please try again."
                }
            }
        }
        NashaAiApiService.ApiError.InvalidJson ->
            "Received an unexpected response from LoveBot AI. Please try again."
        NashaAiApiService.ApiError.EmptyReply ->
            "LoveBot AI returned an empty reply. Please try asking again."
        is NashaAiApiService.ApiError.NetworkFailure ->
            "Could not reach LoveBot AI. Check your internet connection and try again."
    }
}

fun Context.hasActiveInternetConnection(): Boolean {
    val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return false
    val activeNetwork = connectivityManager.activeNetwork ?: return false
    val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
}
