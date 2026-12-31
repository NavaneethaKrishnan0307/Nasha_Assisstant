package com.lovebot.connect.notifications

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

data class BotToneMeta(
    val id: String,
    val name: String,
    val sizeBytes: Int,
    val durationMs: Int
)

data class BotToneListResult(
    val reachable: Boolean = false,
    val mounted: Boolean = false,
    val totalBytes: Long = 0L,
    val freeBytes: Long = 0L,
    val tones: List<BotToneMeta> = emptyList(),
    val error: String? = null
)

/**
 * Converts Android ringtone / audio URIs into 24 kHz mono signed 16-bit LE PCM
 * (max 10 s = 480,000 bytes) and manages custom notification tones stored on the
 * ESP32-S3 microSD card over LAN Wi-Fi (`http://<bot-ip>/tones*`).
 */
object CustomToneManager {
    const val SAMPLE_RATE_HZ = 24_000
    const val MAX_DURATION_SEC = 10
    const val MAX_BYTES = SAMPLE_RATE_HZ * MAX_DURATION_SEC * 2 // 480,000 bytes

    fun resolveBotIp(context: Context): String {
        val relayIp = com.lovebot.connect.service.NashaRelayService.uiState.value.telemetry.ip
        if (relayIp.isNotBlank() && relayIp != "0.0.0.0") return relayIp.trim()
        val saved = context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE)
            .getString("esp_ip_address", "")
            .orEmpty()
            .trim()
        return if (saved != "0.0.0.0") saved else ""
    }

    fun generateToneId(title: String): String {
        val base = title.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(22)
            .ifBlank { "tone" }
        val suffix = ((System.currentTimeMillis() / 100L) % 99999L).toString(36)
        return "${base}_${suffix}".take(32)
    }

    private fun cacheDir(context: Context): File =
        File(context.filesDir, "custom_tones").apply { mkdirs() }

    fun saveCachedPcm(context: Context, id: String, pcmBytes: ByteArray) {
        runCatching { File(cacheDir(context), "$id.pcm").writeBytes(pcmBytes) }
    }

    fun loadCachedPcm(context: Context, id: String): ByteArray? {
        if (id.isBlank()) return null
        val f = File(cacheDir(context), "$id.pcm")
        return if (f.exists() && f.length() >= 2L) runCatching { f.readBytes() }.getOrNull() else null
    }

    fun deleteCachedPcm(context: Context, id: String) {
        if (id.isBlank()) return
        runCatching { File(cacheDir(context), "$id.pcm").delete() }
    }

    suspend fun decodeUriToPcm24kMono(context: Context, uri: Uri): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(context, uri, null)
                var trackIdx = -1
                var trackFormat: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/")) {
                        trackIdx = i
                        trackFormat = fmt
                        break
                    }
                }
                if (trackIdx < 0 || trackFormat == null) {
                    return@withContext Result.failure(IllegalArgumentException("No audio track found in selected tone."))
                }

                extractor.selectTrack(trackIdx)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
                val srcRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                } else {
                    44100
                }
                val srcChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                } else {
                    1
                }

                codec = MediaCodec.createDecoderByType(mime)
                codec.configure(trackFormat, null, null, 0)
                codec.start()

                val monoSrcSamples = ShortArray(srcRate * MAX_DURATION_SEC + 4096)
                var srcSampleCount = 0
                val info = MediaCodec.BufferInfo()
                var sawInputEos = false
                var sawOutputEos = false
                val startWallMs = System.currentTimeMillis()
                var activeRate = srcRate
                var activeCh = srcChannels

                while (!sawOutputEos && srcSampleCount < monoSrcSamples.size && System.currentTimeMillis() - startWallMs < 15_000L) {
                    if (!sawInputEos) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)
                            val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInputEos = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = codec.outputFormat
                            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                activeRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                            }
                            if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                activeCh = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val sb = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                val totalShorts = sb.remaining()
                                val frames = totalShorts / activeCh
                                for (f in 0 until frames) {
                                    if (srcSampleCount >= monoSrcSamples.size) break
                                    var sum = 0
                                    for (c in 0 until activeCh) {
                                        sum += sb.get(f * activeCh + c).toInt()
                                    }
                                    monoSrcSamples[srcSampleCount++] = (sum / activeCh).toShort()
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                sawOutputEos = true
                            }
                            if (srcSampleCount >= activeRate * MAX_DURATION_SEC) {
                                break
                            }
                        }
                    }
                }

                if (srcSampleCount < 64) {
                    return@withContext Result.failure(IllegalStateException("Decoded tone was empty."))
                }

                val cappedSrc = minOf(srcSampleCount, activeRate * MAX_DURATION_SEC)
                val outBytes = resampleMonoTo24kLe(monoSrcSamples, cappedSrc, activeRate)
                android.util.Log.i("CustomToneManager", "Decoded uri=$uri -> ${outBytes.size} B (${outBytes.size * 1000L / (SAMPLE_RATE_HZ * 2L)} ms)")
                Result.success(outBytes)
            } catch (e: Exception) {
                android.util.Log.w("CustomToneManager", "Decode failed for uri=$uri: ${e.message}", e)
                Result.failure(e)
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { extractor.release() }
            }
        }

    private fun resampleMonoTo24kLe(src: ShortArray, srcCount: Int, srcRate: Int): ByteArray {
        val ratio = srcRate.toDouble() / SAMPLE_RATE_HZ.toDouble()
        val rawOutCount = (srcCount.toDouble() / ratio).toInt()
        val outCount = rawOutCount.coerceIn(1, MAX_BYTES / 2)
        val fadeOutSamples = minOf(outCount, (SAMPLE_RATE_HZ * 25) / 1000) // 25 ms click-free fade-out
        val fadeStart = outCount - fadeOutSamples

        val baos = ByteArrayOutputStream(outCount * 2)
        val pair = ByteArray(2)
        for (i in 0 until outCount) {
            val sampleVal = if (srcRate == SAMPLE_RATE_HZ) {
                src[minOf(i, srcCount - 1)].toFloat()
            } else {
                val pos = i * ratio
                val idx0 = pos.toInt().coerceIn(0, srcCount - 1)
                val idx1 = minOf(idx0 + 1, srcCount - 1)
                val frac = (pos - idx0).toFloat()
                src[idx0] + (src[idx1] - src[idx0]) * frac
            }
            val env = if (i >= fadeStart && fadeOutSamples > 0) {
                (outCount - i).toFloat() / fadeOutSamples.toFloat()
            } else {
                1f
            }
            val v = (sampleVal * env).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pair[0] = (v and 0xFF).toByte()
            pair[1] = ((v ushr 8) and 0xFF).toByte()
            baos.write(pair)
        }
        return baos.toByteArray()
    }

    private fun friendlyLanError(ip: String, e: Exception): String {
        val msg = e.message.orEmpty()
        val isUnreachable = e is java.net.SocketTimeoutException ||
            e is java.net.ConnectException ||
            e is java.net.NoRouteToHostException ||
            msg.contains("failed to connect", ignoreCase = true) ||
            msg.contains("timed out", ignoreCase = true) ||
            msg.contains("ENETUNREACH", ignoreCase = true) ||
            msg.contains("EHOSTUNREACH", ignoreCase = true)
        return if (isUnreachable) {
            "Connect phone & LoveBot to the same Wi-Fi/hotspot (cannot reach $ip on cellular)"
        } else {
            msg.ifBlank { "Bot unreachable over LAN Wi-Fi" }
        }
    }

    suspend fun listBotTones(ip: String): BotToneListResult = withContext(Dispatchers.IO) {
        if (ip.isBlank() || ip == "0.0.0.0") {
            return@withContext BotToneListResult(error = "Bot IP unknown — connect to Wi-Fi / Relay first")
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("http://$ip/tones").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 4000
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (code !in 200..299) {
                return@withContext BotToneListResult(error = "HTTP $code")
            }
            parseToneList(text)
        } catch (e: Exception) {
            BotToneListResult(error = friendlyLanError(ip, e))
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun uploadToneToBot(
        ip: String,
        id: String,
        name: String,
        pcmBytes: ByteArray
    ): Result<BotToneMeta> = withContext(Dispatchers.IO) {
        if (ip.isBlank() || ip == "0.0.0.0") {
            return@withContext Result.failure(IllegalStateException("Bot IP unknown — connect to Wi-Fi first"))
        }
        if (pcmBytes.size < 2 || pcmBytes.size > MAX_BYTES) {
            return@withContext Result.failure(IllegalArgumentException("Tone must be 0..10 s (max 480 KB)"))
        }
        val encId = URLEncoder.encode(id, "UTF-8")
        val encName = URLEncoder.encode(name, "UTF-8")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("http://$ip/tones/upload?id=$encId&name=$encName").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 20_000
                doOutput = true
                setFixedLengthStreamingMode(pcmBytes.size)
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("Connection", "close")
            }
            conn.outputStream.use { out ->
                var offset = 0
                while (offset < pcmBytes.size) {
                    val len = minOf(4096, pcmBytes.size - offset)
                    out.write(pcmBytes, offset, len)
                    offset += len
                }
                out.flush()
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            val json = JSONObject(text.ifBlank { "{}" })
            if (code !in 200..299 || !json.optBoolean("ok", false)) {
                val err = json.optString("error", "Upload failed (HTTP $code)")
                android.util.Log.w("CustomToneManager", "Upload failed ip=$ip id=$id: $err")
                return@withContext Result.failure(IllegalStateException(err))
            }
            android.util.Log.i("CustomToneManager", "Uploaded custom tone id=$id name=$name (${pcmBytes.size} B) to $ip")
            Result.success(
                BotToneMeta(
                    id = json.optString("id", id),
                    name = json.optString("name", name),
                    sizeBytes = json.optInt("sizeBytes", pcmBytes.size),
                    durationMs = json.optInt("durationMs", (pcmBytes.size * 1000L / (SAMPLE_RATE_HZ * 2L)).toInt())
                )
            )
        } catch (e: Exception) {
            Result.failure(IllegalStateException(friendlyLanError(ip, e), e))
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun deleteToneOnBot(ip: String, id: String): Result<BotToneListResult> = withContext(Dispatchers.IO) {
        if (ip.isBlank() || ip == "0.0.0.0") {
            return@withContext Result.failure(IllegalStateException("Bot IP unknown"))
        }
        val payload = JSONObject().put("id", id).toString()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("http://$ip/tones/delete").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3000
                readTimeout = 6000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Connection", "close")
            }
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (code !in 200..299) {
                return@withContext Result.failure(IllegalStateException("Delete failed (HTTP $code)"))
            }
            Result.success(parseToneList(text))
        } catch (e: Exception) {
            Result.failure(IllegalStateException(friendlyLanError(ip, e), e))
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun previewToneOnBot(
        ip: String,
        tonePreset: String,
        customToneId: String,
        volumePct: Int
    ): Boolean = withContext(Dispatchers.IO) {
        if (ip.isBlank() || ip == "0.0.0.0") return@withContext false
        val payload = JSONObject()
            .put("tonePreset", tonePreset)
            .put("customToneId", customToneId)
            .put("volume", volumePct.coerceIn(0, 100))
            .toString()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("http://$ip/tones/preview").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 1500
                readTimeout = 2000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Connection", "close")
            }
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseToneList(rawJson: String): BotToneListResult {
        val json = JSONObject(rawJson.ifBlank { "{}" })
        val arr = json.optJSONArray("tones")
        val tones = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "").trim()
                    if (id.isEmpty()) continue
                    add(
                        BotToneMeta(
                            id = id,
                            name = o.optString("name", id),
                            sizeBytes = o.optInt("sizeBytes", 0),
                            durationMs = o.optInt("durationMs", 0)
                        )
                    )
                }
            }
        }
        return BotToneListResult(
            reachable = true,
            mounted = json.optBoolean("mounted", false),
            totalBytes = json.optLong("totalBytes", 0L),
            freeBytes = json.optLong("freeBytes", 0L),
            tones = tones
        )
    }
}
