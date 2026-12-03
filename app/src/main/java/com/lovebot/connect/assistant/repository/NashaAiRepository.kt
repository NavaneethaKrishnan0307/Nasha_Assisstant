package com.lovebot.connect.assistant.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.network.NashaAiApiService

sealed interface NashaAiResult {
    data class Success(val reply: String) : NashaAiResult
    data class Error(
        val userMessage: String,
        val cause: NashaAiApiService.ApiError
    ) : NashaAiResult
}

interface AssistantRepository {
    /**
     * Sends the latest spoken message to the AI backend.
     * Note: The current Cloudflare Worker only processes the latest `message` field and
     * does not retain cross-request memory. [sessionHistory] is kept on the repository
     * boundary so future multi-turn Worker upgrades require no ViewModel/UI rewrite.
     */
    suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage> = emptyList()
    ): NashaAiResult
}

class NashaAiRepository(
    private val apiService: NashaAiApiService,
    private val isNetworkAvailable: () -> Boolean
) : AssistantRepository {

    override suspend fun sendMessage(
        message: String,
        sessionHistory: List<AssistantMessage>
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

        return when (val outcome = apiService.sendMessage(trimmed)) {
            is NashaAiApiService.ApiOutcome.Success -> NashaAiResult.Success(outcome.reply)
            is NashaAiApiService.ApiOutcome.Failure -> NashaAiResult.Error(
                userMessage = mapErrorMessage(outcome.error),
                cause = outcome.error
            )
        }
    }

    private fun mapErrorMessage(error: NashaAiApiService.ApiError): String = when (error) {
        NashaAiApiService.ApiError.NoInternet ->
            "No internet connection. Check your Wi-Fi or mobile data and try again."
        NashaAiApiService.ApiError.Timeout ->
            "LoveBot AI took too long to respond. Please try again."
        is NashaAiApiService.ApiError.HttpError -> when (error.code) {
            in 500..599 -> "LoveBot AI service is temporarily unavailable (${error.code}). Please try again."
            429 -> "Too many requests right now. Please wait a moment and try again."
            else -> "AI request failed (HTTP ${error.code}). Please try again."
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
