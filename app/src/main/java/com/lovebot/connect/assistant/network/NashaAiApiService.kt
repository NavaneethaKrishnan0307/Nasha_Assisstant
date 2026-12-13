package com.lovebot.connect.assistant.network

import com.lovebot.connect.assistant.model.DeviceActionCommand
import com.lovebot.connect.assistant.model.RichAssistantPayload
import com.lovebot.connect.assistant.model.parseRichAssistantPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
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

    sealed interface StreamEvent {
        data class Delta(val text: String) : StreamEvent
        data class Completed(
            val reply: String,
            val deviceAction: DeviceActionCommand? = null,
            val richPayload: RichAssistantPayload? = null
        ) : StreamEvent
        data class Error(val error: ApiError) : StreamEvent
    }

    suspend fun sendMessage(
        message: String,
        history: List<ChatTurn> = emptyList(),
        memory: String = "",
        profileId: String = "",
        deviceSecret: String = "",
        language: String = "",
        languageTag: String = "",
        personality: String = "",
        botName: String = "",
        userNickname: String = ""
    ): ApiOutcome {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) {
            return ApiOutcome.Failure(ApiError.EmptyReply)
        }

        val request = buildChatRequest(
            message = trimmed,
            history = history,
            memory = memory,
            profileId = profileId,
            deviceSecret = deviceSecret,
            language = language,
            languageTag = languageTag,
            personality = personality,
            botName = botName,
            userNickname = userNickname,
            stream = false
        )

        val call = httpClient.newCall(request)

        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isCancelled) return
                    continuation.resume(ApiOutcome.Failure(mapIoException(e)))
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

    fun sendMessageStreaming(
        message: String,
        history: List<ChatTurn> = emptyList(),
        memory: String = "",
        profileId: String = "",
        deviceSecret: String = "",
        language: String = "",
        languageTag: String = "",
        personality: String = "",
        botName: String = "",
        userNickname: String = ""
    ): Flow<StreamEvent> = callbackFlow {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) {
            trySend(StreamEvent.Error(ApiError.EmptyReply))
            close()
            return@callbackFlow
        }

        val request = buildChatRequest(
            message = trimmed,
            history = history,
            memory = memory,
            profileId = profileId,
            deviceSecret = deviceSecret,
            language = language,
            languageTag = languageTag,
            personality = personality,
            botName = botName,
            userNickname = userNickname,
            stream = true
        )

        val call = httpClient.newCall(request)

        try {
            call.execute().use { res ->
                if (!res.isSuccessful) {
                    val rawErr = res.body?.string().orEmpty()
                    val serverError = parseErrorBody(rawErr)
                    trySend(
                        StreamEvent.Error(
                            ApiError.HttpError(
                                code = res.code,
                                message = serverError ?: res.message.ifBlank { "HTTP ${res.code}" }
                            )
                        )
                    )
                    close()
                    return@callbackFlow
                }

                val contentType = res.header("Content-Type")?.lowercase().orEmpty()
                if (!contentType.contains("text/event-stream")) {
                    val rawBody = res.body?.string().orEmpty()
                    when (val parsed = parseSuccessBody(rawBody)) {
                        is ApiOutcome.Success -> trySend(
                            StreamEvent.Completed(
                                reply = parsed.reply,
                                deviceAction = parsed.deviceAction,
                                richPayload = parsed.richPayload
                            )
                        )
                        is ApiOutcome.Failure -> trySend(StreamEvent.Error(parsed.error))
                    }
                    close()
                    return@callbackFlow
                }

                val body = res.body
                if (body == null) {
                    trySend(StreamEvent.Error(ApiError.EmptyReply))
                    close()
                    return@callbackFlow
                }

                val accumulated = StringBuilder()
                var currentEvent = ""
                val dataBuffer = StringBuilder()
                var terminalSent = false

                fun dispatchSseBlock() {
                    if (dataBuffer.isEmpty()) {
                        currentEvent = ""
                        return
                    }
                    // Keep the untrimmed block: SSE deltas are word fragments
                    // and the spaces between them are meaningful. Trimming
                    // each delta glued words together ("Captain,I am...").
                    val rawBlock = dataBuffer.toString()
                    val rawData = rawBlock.trim()
                    val ev = currentEvent.ifBlank { "message" }.lowercase()
                    dataBuffer.setLength(0)
                    currentEvent = ""

                    if (rawData.isEmpty() || rawData == "[DONE]") return

                    when (ev) {
                        "delta" -> {
                            val deltaText = cleanReplyTextKeepSpacing(try {
                                val j = JSONObject(rawBlock)
                                j.optString("delta", "").ifEmpty { j.optString("text", "") }
                            } catch (_: JSONException) {
                                rawBlock
                            })
                            if (deltaText.isNotEmpty()) {
                                accumulated.append(deltaText)
                                trySend(StreamEvent.Delta(deltaText))
                            }
                        }
                        "done" -> {
                            terminalSent = true
                            try {
                                val json = JSONObject(rawData)
                                val reply = cleanReplyText(json.optString("reply", "")
                                    .ifBlank { accumulated.toString() }
                                    .trim())
                                if (reply.isEmpty()) {
                                    trySend(StreamEvent.Error(ApiError.EmptyReply))
                                } else {
                                    val deviceAction = json.optJSONObject("deviceAction")?.let(::parseDeviceAction)
                                    val richPayload = parseRichAssistantPayload(json.optJSONObject("richPayload"))
                                    trySend(
                                        StreamEvent.Completed(
                                            reply = reply,
                                            deviceAction = deviceAction,
                                            richPayload = richPayload
                                        )
                                    )
                                }
                            } catch (_: JSONException) {
                                val fallback = accumulated.toString().trim()
                                if (fallback.isNotEmpty()) {
                                    trySend(StreamEvent.Completed(reply = fallback))
                                } else {
                                    trySend(StreamEvent.Error(ApiError.InvalidJson))
                                }
                            }
                        }
                        "error" -> {
                            terminalSent = true
                            val messageText = try {
                                val j = JSONObject(rawData)
                                j.optString("error", "").ifBlank { j.optString("message", "") }
                            } catch (_: JSONException) {
                                rawData
                            }.ifBlank { "Streaming AI error." }
                            trySend(
                                StreamEvent.Error(
                                    ApiError.HttpError(code = 502, message = messageText)
                                )
                            )
                        }
                        else -> {
                            // Fallback if a default SSE block carries {"delta": ...}, {"text": ...}, or {"reply": ...}
                            try {
                                val j = JSONObject(rawData)
                                val delta = cleanReplyText(j.optString("delta", "").ifEmpty { j.optString("text", "") })
                                if (delta.isNotEmpty()) {
                                    accumulated.append(delta)
                                    trySend(StreamEvent.Delta(delta))
                                } else if (j.has("reply")) {
                                    terminalSent = true
                                    val reply = cleanReplyText(j.optString("reply", "").trim())
                                    if (reply.isNotEmpty()) {
                                        trySend(
                                            StreamEvent.Completed(
                                                reply = reply,
                                                deviceAction = j.optJSONObject("deviceAction")?.let(::parseDeviceAction),
                                                richPayload = parseRichAssistantPayload(j.optJSONObject("richPayload"))
                                            )
                                        )
                                    }
                                }
                            } catch (_: JSONException) {
                            }
                        }
                    }
                }

                body.charStream().buffered().use { reader ->
                    while (!call.isCanceled()) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) {
                            dispatchSseBlock()
                            if (terminalSent) break
                        } else if (line.startsWith(":")) {
                            // SSE comment/keepalive
                        } else if (line.startsWith("event:")) {
                            currentEvent = line.substring(6).trim()
                        } else if (line.startsWith("data:")) {
                            val payloadPart = line.substring(5).trimStart()
                            if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                            dataBuffer.append(payloadPart)
                        }
                    }
                }

                if (!terminalSent) {
                    dispatchSseBlock()
                }
                if (!terminalSent) {
                    val remaining = accumulated.toString().trim()
                    if (remaining.isNotEmpty()) {
                        trySend(StreamEvent.Completed(reply = remaining))
                    } else if (!call.isCanceled()) {
                        trySend(StreamEvent.Error(ApiError.EmptyReply))
                    }
                }
            }
        } catch (e: IOException) {
            if (!call.isCanceled()) {
                trySend(StreamEvent.Error(mapIoException(e)))
            }
        } catch (e: Exception) {
            if (!call.isCanceled()) {
                trySend(StreamEvent.Error(ApiError.NetworkFailure(e.message ?: "Stream error")))
            }
        } finally {
            close()
        }

        awaitClose {
            call.cancel()
        }
    }.flowOn(Dispatchers.IO)

    private fun buildChatRequest(
        message: String,
        history: List<ChatTurn>,
        memory: String,
        profileId: String,
        deviceSecret: String,
        language: String,
        languageTag: String,
        personality: String = "",
        botName: String = "",
        userNickname: String = "",
        stream: Boolean
    ): Request {
        val jsonPayload = JSONObject().put("message", message)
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
        val trimmedLang = language.trim()
        if (trimmedLang.isNotEmpty()) {
            jsonPayload.put("language", trimmedLang)
        }
        val trimmedLangTag = languageTag.trim()
        if (trimmedLangTag.isNotEmpty()) {
            jsonPayload.put("languageTag", trimmedLangTag)
        }
        // Persona fields let the Worker style the reply (tone, bot name,
        // sparing use of the user's nickname) instead of answering generically.
        val trimmedPersonality = personality.trim()
        if (trimmedPersonality.isNotEmpty()) {
            jsonPayload.put("personality", trimmedPersonality)
        }
        val trimmedBotName = botName.trim()
        if (trimmedBotName.isNotEmpty()) {
            jsonPayload.put("botName", trimmedBotName)
        }
        val trimmedUserNickname = userNickname.trim()
        if (trimmedUserNickname.isNotEmpty()) {
            jsonPayload.put("userNickname", trimmedUserNickname)
        }
        if (stream) {
            jsonPayload.put("stream", true)
        }

        val requestBody = jsonPayload.toString().toRequestBody(JSON_MEDIA_TYPE)
        val requestBuilder = Request.Builder()
            .url(endpointUrl)
            .post(requestBody)
            .header(
                "Accept",
                if (stream) "text/event-stream, application/json" else "application/json"
            )
        if (trimmedProfileId.isNotEmpty()) {
            requestBuilder.header("X-LoveBot-Profile-Id", trimmedProfileId)
        }
        val trimmedSecret = deviceSecret.trim()
        if (trimmedSecret.isNotEmpty()) {
            requestBuilder.header("X-LoveBot-Device-Secret", trimmedSecret)
        }
        return requestBuilder.build()
    }

    private fun mapIoException(e: IOException): ApiError = when {
        e is SocketTimeoutException ||
            (e is InterruptedIOException &&
                e.message?.contains("timeout", ignoreCase = true) == true) ->
            ApiError.Timeout
        e is UnknownHostException || e is ConnectException -> ApiError.NetworkFailure(
            e.message ?: "Unable to reach server"
        )
        else -> ApiError.NetworkFailure(e.message ?: "Network error")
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

    /**
     * Strip internal model tokens (`<|channel|>thought`, `<channel|>`) and raw
     * HTML (`<br>`, tags) from user-facing replies. Mirrors the Worker's
     * cleanReplyText so neither UI nor speech ever shows them.
     */
    internal fun cleanReplyText(text: String): String {
        return text
            .replace(Regex("<\\|channel\\|>\\s*thought", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<\\|[^|]*\\|?>"), " ")
            .replace(Regex("</?channel[^>]*>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<[^>]+>"), " ")
            .replace(Regex("[ \\t]+"), " ")
            .trim()
    }

    /**
     * Cleans one streamed delta while preserving a single boundary space.
     * SSE fragments are word-sized ("Hey Captain, " + "I am ..."), so trimming
     * each fragment produced "Captain,I" and fed glued text to the TTS
     * chunker. The completed reply still goes through cleanReplyText().
     */
    internal fun cleanReplyTextKeepSpacing(text: String): String {
        if (text.isEmpty()) return ""
        val leadingSpace = text.first().isWhitespace()
        val trailingSpace = text.last().isWhitespace()
        val core = cleanReplyText(text)
        if (core.isEmpty()) return ""
        return buildString {
            if (leadingSpace) append(' ')
            append(core)
            if (trailingSpace) append(' ')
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
                val reply = cleanReplyText(json.optString("reply", "").trim())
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
            enabled = if (obj.has("enabled") && !obj.isNull("enabled")) obj.optBoolean("enabled") else null,
            isGroup = if (obj.has("isGroup") && !obj.isNull("isGroup")) obj.optBoolean("isGroup") else null
        )
    }

    companion object {
        const val DEFAULT_ENDPOINT_URL = "https://nasha-ai.navaneethakrishnan0307.workers.dev/"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            // Live Feed-B browser chains (search + reviews/seatmap) can take
            // 1-3 minutes; allow for them instead of failing slow queries.
            .readTimeout(360, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(370, TimeUnit.SECONDS)
            .build()
    }
}
