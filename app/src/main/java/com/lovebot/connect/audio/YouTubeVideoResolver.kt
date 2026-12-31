package com.lovebot.connect.audio

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Resolves the top matching YouTube video (ID, real title, channel/artist, thumbnail URL)
 * directly from YouTube search HTML (no API key required) so LoveBot auto-plays the real song
 * and displays the real title + album artwork on the ESP32-S3 TFT.
 */
object YouTubeVideoResolver {
    private const val TAG = "YouTubeResolver"

    data class VideoInfo(
        val videoId: String,
        val title: String,
        val artist: String,
        val thumbnailUrl: String
    )

    private val VIDEO_RENDERER_REGEX = Regex(""""videoRenderer"\s*:\s*\{\s*"videoId"\s*:\s*"([A-Za-z0-9_-]{11})"""")
    private val FALLBACK_VIDEO_ID_REGEX = Regex(""""videoId"\s*:\s*"([A-Za-z0-9_-]{11})"""")
    private val TITLE_RUN_REGEX = Regex(""""title"\s*:\s*\{\s*"runs"\s*:\s*\[\s*\{\s*"text"\s*:\s*"([^"]+)"""")
    private val OWNER_TEXT_REGEX = Regex(""""ownerText"\s*:\s*\{\s*"runs"\s*:\s*\[\s*\{\s*"text"\s*:\s*"([^"]+)"""")

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun resolveVideoInfo(query: String): VideoInfo? = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext null
        try {
            val encoded = URLEncoder.encode(clean, "UTF-8")
            val url = "https://www.youtube.com/results?search_query=$encoded"
            val req = Request.Builder()
                .url(url)
                // Desktop UA is required: mobile YouTube HTML omits videoRenderer entries!
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                )
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cookie", "CONSENT=YES+1")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "YouTube search HTTP ${resp.code} for '$clean'")
                    return@withContext null
                }
                val html = resp.body?.string().orEmpty()
                val match = VIDEO_RENDERER_REGEX.find(html)
                val videoId = match?.groupValues?.getOrNull(1)
                    ?: FALLBACK_VIDEO_ID_REGEX.find(html)?.groupValues?.getOrNull(1)
                    ?: return@withContext null

                // Slice a window right after the matched videoRenderer to grab its exact title & channel
                val slice = if (match != null) {
                    val start = match.range.first
                    html.substring(start, (start + 4000).coerceAtMost(html.length))
                } else {
                    html.take(6000)
                }
                val rawTitle = TITLE_RUN_REGEX.find(slice)?.groupValues?.getOrNull(1)
                    ?.let(::unescapeJson)
                    ?.trim()
                    .orEmpty()
                val rawArtist = OWNER_TEXT_REGEX.find(slice)?.groupValues?.getOrNull(1)
                    ?.let(::unescapeJson)
                    ?.trim()
                    .orEmpty()

                val title = rawTitle.ifBlank { clean }
                val artist = rawArtist.ifBlank { "YouTube" }
                val thumb = "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
                Log.i(TAG, "Resolved '$clean' -> id=$videoId title='$title' artist='$artist'")
                VideoInfo(videoId, title, artist, thumb)
            }
        } catch (e: Exception) {
            Log.w(TAG, "YouTube resolve failed for '$clean': ${e.message}")
            null
        }
    }

    suspend fun resolveFirstVideoId(query: String): String? = resolveVideoInfo(query)?.videoId

    fun buildPlayUrl(query: String, videoId: String?): String =
        if (!videoId.isNullOrBlank()) {
            "https://www.youtube.com/watch?v=$videoId&autoplay=1"
        } else {
            "https://www.youtube.com/results?search_query=${URLEncoder.encode(query.trim(), "UTF-8")}"
        }

    private fun unescapeJson(s: String): String =
        s.replace("\\u0026", "&")
            .replace("\\u0027", "'")
            .replace("\\\"", "\"")
            .replace("\\/", "/")
}
