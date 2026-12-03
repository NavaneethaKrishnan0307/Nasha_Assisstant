package com.lovebot.connect.assistant.network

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
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class NashaAiApiService(
    private val endpointUrl: String = DEFAULT_ENDPOINT_URL,
    private val httpClient: OkHttpClient = defaultOkHttpClient()
) {

    sealed interface ApiError {
        data object NoInternet : ApiError
        data object Timeout : ApiError
        data class HttpError(val code: Int, val message: String) : ApiError
        data object InvalidJson : ApiError
        data object EmptyReply : ApiError
        data class NetworkFailure(val reason: String) : ApiError
    }

    sealed interface ApiOutcome {
        data class Success(val reply: String) : ApiOutcome
        data class Failure(val error: ApiError) : ApiOutcome
    }

    suspend fun sendMessage(message: String): ApiOutcome {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) {
            return ApiOutcome.Failure(ApiError.EmptyReply)
        }

        val payload = JSONObject().put("message", trimmed).toString()
        val requestBody = payload.toRequestBody(JSON_MEDIA_TYPE)

        val request = Request.Builder()
            .url(endpointUrl)
            .post(requestBody)
            .header("Accept", "application/json")
            .build()

        val call = httpClient.newCall(request)

        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isCancelled) return
                    val mapped = when (e) {
                        is SocketTimeoutException -> ApiError.Timeout
                        is UnknownHostException, is ConnectException -> ApiError.NetworkFailure(
                            e.message ?: "Unable to reach server"
                        )
                        else -> ApiError.NetworkFailure(e.message ?: "Network error")
                    }
                    continuation.resume(ApiOutcome.Failure(mapped))
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isCancelled) {
                        response.close()
                        return
                    }

                    val outcome = response.use { res ->
                        if (!res.isSuccessful) {
                            ApiOutcome.Failure(
                                ApiError.HttpError(
                                    code = res.code,
                                    message = res.message.ifBlank { "HTTP ${res.code}" }
                                )
                            )
                        } else {
                            val rawBody = res.body?.string().orEmpty()
                            parseSuccessBody(rawBody)
                        }
                    }

                    continuation.resume(outcome)
                }
            })
        }
    }

    internal fun parseSuccessBody(rawBody: String): ApiOutcome {
        if (rawBody.isBlank()) {
            return ApiOutcome.Failure(ApiError.InvalidJson)
        }
        return try {
            val json = JSONObject(rawBody)
            if (!json.has("reply") || json.isNull("reply")) {
                ApiOutcome.Failure(ApiError.EmptyReply)
            } else {
                val reply = json.optString("reply", "").trim()
                if (reply.isEmpty()) {
                    ApiOutcome.Failure(ApiError.EmptyReply)
                } else {
                    ApiOutcome.Success(reply)
                }
            }
        } catch (_: JSONException) {
            ApiOutcome.Failure(ApiError.InvalidJson)
        }
    }

    companion object {
        const val DEFAULT_ENDPOINT_URL = "https://nasha-ai.navaneethakrishnan0307.workers.dev/"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .build()
    }
}
