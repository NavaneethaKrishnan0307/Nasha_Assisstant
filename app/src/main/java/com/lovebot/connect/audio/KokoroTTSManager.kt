package com.lovebot.connect.audio

import android.content.Context
import com.lovebot.connect.assistant.voice.DecodedWavAudio
import com.lovebot.connect.assistant.voice.KokoroModelManager
import com.lovebot.connect.assistant.voice.KokoroModelState
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import com.lovebot.connect.assistant.voice.SherpaOnnxKokoroEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Wraps the existing local on-device SherpaOnnxKokoroEngine + KokoroModelManager.
 * - Automatically downloads Kokoro-82M into app-private storage (filesDir/kokoro_tts).
 * - Splits only on natural sentence boundaries (no 44-char mid-sentence chopping) and synthesizes
 *   sequentially so ONNX threads never thrash or introduce mid-sentence breaks.
 * - Zero external TTS API required.
 */
class KokoroTTSManager(context: Context) {
    private val appContext = context.applicationContext
    private val modelManager = KokoroModelManager.getInstance(appContext)
    private val engine = SherpaOnnxKokoroEngine.getInstance(modelManager)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val settingsProvider = SharedPrefsVoiceSettingsProvider(prefs)

    val modelState: StateFlow<KokoroModelState> = modelManager.state

    fun isReady(): Boolean = modelManager.currentModelPaths() != null

    fun ensureModelDownloadStarted() {
        if (modelManager.currentModelPaths() == null) {
            modelManager.startDownload()
        }
    }

    /**
     * Synthesizes `text` sequentially by full natural sentences into 24 kHz mono signed 16-bit LE PCM.
     * Avoids mid-sentence splits and unbounded concurrent ONNX calls for gapless sample-video quality.
     */
    suspend fun synthesizeStreaming(
        text: String,
        onChunkReady: suspend (pcm24kLe: ByteArray, chunkIndex: Int, isLast: Boolean) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (modelManager.currentModelPaths() == null) {
            throw IllegalStateException("Kokoro-82M model is still downloading into app-private storage.")
        }
        val settings = settingsProvider.getVoiceSettings()
        val sentences = splitIntoNaturalSentences(text)
        if (sentences.isEmpty()) return@withContext

        for ((idx, sentence) in sentences.withIndex()) {
            val res = engine.synthesize(sentence, settings)
            if (res.isFailure) {
                if (idx == 0) {
                    throw res.exceptionOrNull() ?: IllegalStateException("Kokoro synthesis failed")
                }
                continue
            }
            val audio = res.getOrThrow()
            val pcm24k = resampleTo24kMono(audio)
            if (pcm24k.isNotEmpty()) {
                onChunkReady(pcm24k, idx, idx == sentences.lastIndex)
            }
        }
    }

    private fun splitIntoNaturalSentences(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        val rawParts = trimmed
            .split(Regex("(?<=[.!?。！？।؟])\\s+|\\n+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val result = mutableListOf<String>()
        for (part in rawParts) {
            var remaining = part
            while (remaining.length > MAX_SENTENCE_CHARS) {
                val window = remaining.substring(0, MAX_SENTENCE_CHARS)
                val splitAt = listOf(
                    window.lastIndexOf("; "),
                    window.lastIndexOf(", "),
                    window.lastIndexOf(" ")
                ).firstOrNull { it > MAX_SENTENCE_CHARS / 3 } ?: MAX_SENTENCE_CHARS
                val head = remaining.substring(0, splitAt).trim()
                if (head.isNotEmpty()) result.add(head)
                remaining = remaining.substring(splitAt).trim().trimStart(',', ';')
            }
            if (remaining.isNotEmpty()) result.add(remaining)
        }
        return result.ifEmpty { listOf(trimmed) }
    }

    private fun resampleTo24kMono(audio: DecodedWavAudio): ByteArray {
        val raw = audio.pcmBytes
        val srcRate = audio.sampleRateHz.coerceAtLeast(8000)
        val ch = audio.channels.coerceAtLeast(1)
        if (srcRate == TARGET_SAMPLE_RATE_HZ && ch == 1) {
            return raw
        }
        val frameCount = raw.size / (2 * ch)
        if (frameCount <= 0) return ByteArray(0)

        val monoSrc = ShortArray(frameCount)
        for (i in 0 until frameCount) {
            val byteIdx = i * 2 * ch
            val lo = raw[byteIdx].toInt() and 0xFF
            val hi = raw[byteIdx + 1].toInt()
            monoSrc[i] = ((hi shl 8) or lo).toShort()
        }

        val outShorts = if (srcRate == TARGET_SAMPLE_RATE_HZ) {
            monoSrc
        } else {
            val ratio = TARGET_SAMPLE_RATE_HZ.toDouble() / srcRate.toDouble()
            val dstLen = (monoSrc.size * ratio).roundToInt().coerceAtLeast(1)
            val dst = ShortArray(dstLen)
            for (i in 0 until dstLen) {
                val pos = i / ratio
                val lo = pos.toInt().coerceIn(0, monoSrc.lastIndex)
                val hi = (lo + 1).coerceIn(0, monoSrc.lastIndex)
                val frac = pos - lo
                dst[i] = (monoSrc[lo] * (1.0 - frac) + monoSrc[hi] * frac)
                    .roundToInt()
                    .coerceIn(-32768, 32767)
                    .toShort()
            }
            dst
        }

        val out = ByteArray(outShorts.size * 2)
        for (i in outShorts.indices) {
            val v = outShorts[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    companion object {
        private const val PREFS_NAME = "lovebot_preferences"
        private const val TARGET_SAMPLE_RATE_HZ = 24000
        private const val MAX_SENTENCE_CHARS = 220
    }
}
