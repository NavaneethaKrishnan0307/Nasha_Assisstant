package com.lovebot.connect.assistant.network

import com.lovebot.connect.assistant.model.DeviceActionCommand
import com.lovebot.connect.assistant.model.RichAssistantPayload
import com.lovebot.connect.assistant.model.parseRichAssistantPayload
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class NashaAiApiService(
    private val endpointUrl: String = DEFAULT_ENDPOINT_URL,
    private val httpClient: OkHttpClient = defaultOkHttpClient()
) {

    data class ChatTurn(
        val role: String,
        val content: String
    )

    sealed interface ApiError {
        data object NoInternet : ApiError
        data object Timeout : ApiError
        data class HttpError(val code: Int, val message: String) : ApiError
        data object InvalidJson : ApiError
        data object EmptyReply : ApiError
        data class NetworkFailure(val reason: String) : ApiError
    }

    sealed interface ApiOutcome {
        data class Success(
            val reply: String,
            val deviceAction: DeviceActionCommand? = null,
            val richPayload: RichAssistantPayload? = null
        ) : ApiOutcome
        data class Failure(val error: ApiError) : ApiOutcome
    }

    suspend fun sendMessage(
        message: String,
        history: List<ChatTurn> = emptyList(),
        memory: String = "",
        profileId: String = "",
        deviceSecret: String = ""
    ): ApiOutcome {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) {
            return ApiOutcome.Failure(ApiError.EmptyReply)
        }

        val jsonPayload = JSONObject().put("message", trimmed)
        if (history.isNotEmpty()) {
            val historyArray = JSONArray()
            history.forEach { turn ->
                val turnContent = turn.content.trim()
                if (turnContent.isNotEmpty()) {
                    historyArray.put(
                        JSONObject()
                            .put("role", turn.role)
                            .put("content", turnContent)
                    )
                }
            }
            if (historyArray.length() > 0) {
                jsonPayload.put("history", historyArray)
            }
        }
        val trimmedMemory = memory.trim()
        if (trimmedMemory.isNotEmpty()) {
            jsonPayload.put("memory", trimmedMemory)
        }
        val trimmedProfileId = profileId.trim()
        if (trimmedProfileId.isNotEmpty()) {
            jsonPayload.put("profileId", trimmedProfileId)
        }
        val payload = jsonPayload.toString()
        val requestBody = payload.toRequestBody(JSON_MEDIA_TYPE)

        val requestBuilder = Request.Builder()
            .url(endpointUrl)
            .post(requestBody)
            .header("Accept", "application/json")
        if (trimmedProfileId.isNotEmpty()) {
            requestBuilder.header("X-LoveBot-Profile-Id", trimmedProfileId)
        }
        val trimmedSecret = deviceSecret.trim()
        if (trimmedSecret.isNotEmpty()) {
            requestBuilder.header("X-LoveBot-Device-Secret", trimmedSecret)
        }
        val request = requestBuilder.build()

        val call = httpClient.newCall(request)

        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isCancelled) return
                    val mapped = when {
                        e is SocketTimeoutException ||
                            (e is InterruptedIOException &&
                                e.message?.contains("timeout", ignoreCase = true) == true) ->
                            ApiError.Timeout
                        e is UnknownHostException || e is ConnectException -> ApiError.NetworkFailure(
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
                        val rawBody = res.body?.string().orEmpty()
                        if (!res.isSuccessful) {
                            val serverError = parseErrorBody(rawBody)
                            ApiOutcome.Failure(
                                ApiError.HttpError(
                                    code = res.code,
                                    message = serverError ?: res.message.ifBlank { "HTTP ${res.code}" }
                                )
                            )
                        } else {
                            parseSuccessBody(rawBody)
                        }
                    }

                    continuation.resume(outcome)
                }
            })
        }
    }

    private fun parseErrorBody(rawBody: String): String? {
        if (rawBody.isBlank()) return null
        return try {
            val json = JSONObject(rawBody)
            json.optString("error", "").trim().takeIf { it.isNotEmpty() }
                ?: json.optString("details", "").trim().takeIf { it.isNotEmpty() }
        } catch (_: JSONException) {
            null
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
                    val actionObj = json.optJSONObject("deviceAction")
                    val deviceAction = actionObj?.let(::parseDeviceAction)
                    val richPayload = parseRichAssistantPayload(json.optJSONObject("richPayload"))
                    ApiOutcome.Success(
                        reply = reply,
                        deviceAction = deviceAction,
                        richPayload = richPayload
                    )
                }
            }
        } catch (_: JSONException) {
            ApiOutcome.Failure(ApiError.InvalidJson)
        }
    }

    private fun parseDeviceAction(obj: JSONObject): DeviceActionCommand? {
        val type = obj.optString("type", "").trim()
        if (type.isEmpty()) return null
        fun optText(key: String): String? =
            if (obj.isNull(key)) null else obj.optString(key, "").trim().takeIf { it.isNotEmpty() }

        return DeviceActionCommand(
            type = type,
            hour = if (obj.has("hour") && !obj.isNull("hour")) obj.optInt("hour") else null,
            minute = if (obj.has("minute") && !obj.isNull("minute")) obj.optInt("minute") else null,
            durationSeconds = if (obj.has("durationSeconds") && !obj.isNull("durationSeconds")) {
                obj.optInt("durationSeconds")
            } else {
                null
            },
            label = optText("label"),
            phoneNumber = optText("phoneNumber"),
            contactName = optText("contactName"),
            messageText = optText("messageText"),
            date = optText("date"),
            time = optText("time"),
            appName = optText("appName"),
            enabled = if (obj.has("enabled") && !obj.isNull("enabled")) obj.optBoolean("enabled") else null
        )
    }

    companion object {
        const val DEFAULT_ENDPOINT_URL = "https://nasha-ai.navaneethakrishnan0307.workers.dev/"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(130, TimeUnit.SECONDS)
            .build()
    }
}
