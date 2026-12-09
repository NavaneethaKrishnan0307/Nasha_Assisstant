package com.lovebot.connect.accounts.network

import com.lovebot.connect.accounts.model.AccountConnectionsSnapshot
import com.lovebot.connect.accounts.model.ConnectedAccountProvider
import com.lovebot.connect.accounts.model.parseAccountConnectionsSnapshot
import com.lovebot.connect.accounts.model.parseConnectedAccountProvider
import com.lovebot.connect.assistant.network.NashaAiApiService
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.coroutines.resume

sealed interface AccountApiOutcome<out T> {
    data class Success<T>(val data: T) : AccountApiOutcome<T>
    data class Failure(val message: String, val code: Int? = null) : AccountApiOutcome<Nothing>
}

interface AccountConnectionsGateway {
    suspend fun fetchAccounts(profileId: String, deviceSecret: String): AccountApiOutcome<AccountConnectionsSnapshot>
    suspend fun startConnect(
        profileId: String,
        deviceSecret: String,
        provider: String,
        state: String
    ): AccountApiOutcome<ConnectedAccountProvider>
    suspend fun completeConnect(
        profileId: String,
        deviceSecret: String,
        provider: String,
        state: String,
        verifiedLogin: Boolean = true,
        errorMessage: String? = null
    ): AccountApiOutcome<ConnectedAccountProvider>
    suspend fun disconnectAccount(
        profileId: String,
        deviceSecret: String,
        provider: String
    ): AccountApiOutcome<ConnectedAccountProvider>
}

class AccountConnectionsApiService(
    baseEndpointUrl: String = NashaAiApiService.DEFAULT_ENDPOINT_URL,
    private val httpClient: OkHttpClient = NashaAiApiService.defaultOkHttpClient()
) : AccountConnectionsGateway {

    private val baseUrl: String = baseEndpointUrl.trimEnd('/')

    override suspend fun fetchAccounts(
        profileId: String,
        deviceSecret: String
    ): AccountApiOutcome<AccountConnectionsSnapshot> {
        val request = Request.Builder()
            .url("$baseUrl/accounts")
            .get()
            .header("Accept", "application/json")
            .header("X-LoveBot-Profile-Id", profileId.trim())
            .header("X-LoveBot-Device-Secret", deviceSecret.trim())
            .build()

        return executeJsonCall(request) { json ->
            parseAccountConnectionsSnapshot(json)
        }
    }

    override suspend fun startConnect(
        profileId: String,
        deviceSecret: String,
        provider: String,
        state: String
    ): AccountApiOutcome<ConnectedAccountProvider> {
        val body = JSONObject()
            .put("provider", provider)
            .put("phase", "start")
            .put("state", state)
            .toString()
            .toRequestBody(JSON_MEDIA_TYPE)

        val request = Request.Builder()
            .url("$baseUrl/accounts/connect")
            .post(body)
            .header("Accept", "application/json")
            .header("X-LoveBot-Profile-Id", profileId.trim())
            .header("X-LoveBot-Device-Secret", deviceSecret.trim())
            .build()

        return executeJsonCall(request) { json ->
            val acctObj = json.optJSONObject("account")
                ?: throw JSONException("Missing account object")
            parseConnectedAccountProvider(acctObj)
                ?: throw JSONException("Invalid account payload")
        }
    }

    override suspend fun completeConnect(
        profileId: String,
        deviceSecret: String,
        provider: String,
        state: String,
        verifiedLogin: Boolean,
        errorMessage: String?
    ): AccountApiOutcome<ConnectedAccountProvider> {
        val jsonBody = JSONObject()
            .put("provider", provider)
            .put("phase", "complete")
            .put("state", state)
            .put("verifiedLogin", verifiedLogin)
        if (!errorMessage.isNullOrBlank()) {
            jsonBody.put("errorMessage", errorMessage)
        }

        val request = Request.Builder()
            .url("$baseUrl/accounts/connect")
            .post(jsonBody.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .header("X-LoveBot-Profile-Id", profileId.trim())
            .header("X-LoveBot-Device-Secret", deviceSecret.trim())
            .build()

        return executeJsonCall(request) { json ->
            val acctObj = json.optJSONObject("account")
                ?: throw JSONException("Missing account object")
            parseConnectedAccountProvider(acctObj)
                ?: throw JSONException("Invalid account payload")
        }
    }

    override suspend fun disconnectAccount(
        profileId: String,
        deviceSecret: String,
        provider: String
    ): AccountApiOutcome<ConnectedAccountProvider> {
        val body = JSONObject()
            .put("provider", provider)
            .toString()
            .toRequestBody(JSON_MEDIA_TYPE)

        val request = Request.Builder()
            .url("$baseUrl/accounts/disconnect")
            .post(body)
            .header("Accept", "application/json")
            .header("X-LoveBot-Profile-Id", profileId.trim())
            .header("X-LoveBot-Device-Secret", deviceSecret.trim())
            .build()

        return executeJsonCall(request) { json ->
            val acctObj = json.optJSONObject("account")
                ?: throw JSONException("Missing account object")
            parseConnectedAccountProvider(acctObj)
                ?: throw JSONException("Invalid account payload")
        }
    }

    private suspend fun <T> executeJsonCall(
        request: Request,
        parser: (JSONObject) -> T
    ): AccountApiOutcome<T> {
        val call = httpClient.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isCancelled) return
                    val msg = when (e) {
                        is SocketTimeoutException -> "Connection check timed out. Please try again."
                        is UnknownHostException, is ConnectException ->
                            "Could not reach LoveBot server. Check your internet connection."
                        else -> e.message ?: "Network error"
                    }
                    continuation.resume(AccountApiOutcome.Failure(msg))
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isCancelled) {
                        response.close()
                        return
                    }
                    val outcome = response.use { res ->
                        val raw = res.body?.string().orEmpty()
                        if (!res.isSuccessful) {
                            val errMsg = parseErrorMessage(raw)
                                ?: res.message.ifBlank { "HTTP ${res.code}" }
                            AccountApiOutcome.Failure(errMsg, res.code)
                        } else {
                            try {
                                val json = JSONObject(raw)
                                if (json.has("ok") && !json.optBoolean("ok", true)) {
                                    val msg = json.optString("message", "").ifBlank {
                                        json.optString("error", "Request failed")
                                    }
                                    AccountApiOutcome.Failure(msg, res.code)
                                } else {
                                    AccountApiOutcome.Success(parser(json))
                                }
                            } catch (_: JSONException) {
                                AccountApiOutcome.Failure("Unexpected server response format.", res.code)
                            }
                        }
                    }
                    continuation.resume(outcome)
                }
            })
        }
    }

    private fun parseErrorMessage(raw: String): String? {
        if (raw.isBlank()) return null
        return try {
            val json = JSONObject(raw)
            json.optString("message", "").trim().takeIf { it.isNotEmpty() }
                ?: json.optString("error", "").trim().takeIf { it.isNotEmpty() }
        } catch (_: JSONException) {
            null
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
