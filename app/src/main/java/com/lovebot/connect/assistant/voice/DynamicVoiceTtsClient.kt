package com.lovebot.connect.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import com.lovebot.connect.assistant.hardware.LoveBotAudioTransmitter
import com.lovebot.connect.assistant.hardware.NoOpLoveBotAudioTransmitter
import com.lovebot.connect.assistant.model.VoiceSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Dynamic neural TTS client backed by on-device Kokoro-82M (sherpa-onnx) or a remote TTS gateway.
 * Generates live WAV/PCM speech in the selected custom voice, pipelines multi-sentence replies so
 * playback begins rapidly in sync with the LoveBot avatar, and plays via MediaPlayer (USAGE_MEDIA)
 * so saved/AIbot speech matches Preview quality without metallic AudioTrack resampling artifacts.
 *
 * Strictly never falls back silently to Android's default TextToSpeech when a custom voice fails.
 */
class DynamicVoiceTtsClient(
    private val httpClient: OkHttpClient = defaultTtsHttpClient(),
    private val audioTransmitter: LoveBotAudioTransmitter = NoOpLoveBotAudioTransmitter,
    private val profileId: String = "",
    private val deviceSecret: String = "",
    private val localEngine: LocalNeuralTtsEngine? = null,
    context: Context? = null
) : TtsClient {

    private data class WavSynthesisResult(
        val audio: DecodedWavAudio,
        val synthesizedLocally: Boolean
    )

    private val playbackCacheDir: File? = context?.applicationContext?.let {
        File(it.cacheDir, "tts_playback")
    }

    private val mainHandler: Handler by lazy(LazyThreadSafetyMode.NONE) {
        Handler(Looper.getMainLooper())
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requestCounter = AtomicLong(0L)

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

    @Volatile
    private var activeMediaPlayer: MediaPlayer? = null

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var lastEsp32Host: String = ""

    override fun initialize(onReady: (Boolean) -> Unit) {
        mainHandler.post { onReady(true) }
    }

    override fun speak(
        text: String,
        settings: VoiceSettings,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        val cleaned = cleanBotSpeechText(text)
        if (cleaned.isEmpty()) {
            mainHandler.post { onDone() }
            return
        }

        if (settings.selectedVoiceId.isBlank()) {
            mainHandler.post {
                onError("No custom voice selected. Choose a voice in LoveBot Voice Settings.")
            }
            return
        }

        stop()

        val generationToken = requestCounter.incrementAndGet()
        lastEsp32Host = if (settings.esp32AudioSyncEnabled) settings.esp32Host else ""

        val usePipelinedLocal = KokoroVoiceCatalog.isKokoroVoice(
            voiceId = settings.selectedVoiceId,
            engine = settings.selectedVoiceEngine
        ) && localEngine?.isReady() == true
        val sentences = if (usePipelinedLocal) {
            splitIntoSpeechSentences(cleaned)
        } else {
            listOf(cleaned)
        }

        activeJob = scope.launch {
            try {
                var currentDeferred = async { synthesizeWithSource(sentences[0], settings) }
                var startedNotified = false

                for (idx in sentences.indices) {
                    val synthResult = currentDeferred.await()
                    if (generationToken != requestCounter.get() || !isActive) return@launch

                    val resultPayload = synthResult.getOrElse { err ->
                        mainHandler.post {
                            if (generationToken == requestCounter.get()) {
                                onError(err.message ?: "Dynamic voice synthesis failed.")
                            }
                        }
                        return@launch
                    }

                    // Pre-synthesize the next sentence on IO while the current sentence plays
                    val nextDeferred = if (idx + 1 < sentences.size) {
                        async { synthesizeWithSource(sentences[idx + 1], settings) }
                    } else {
                        null
                    }

                    val wavAudio = resultPayload.audio
                    if (settings.esp32AudioSyncEnabled && settings.esp32Host.isNotBlank()) {
                        audioTransmitter.sendSpeechAudio(
                            wavAudio = wavAudio,
                            host = settings.esp32Host
                        )
                    }

                    if (generationToken != requestCounter.get() || !isActive) {
                        nextDeferred?.cancel()
                        return@launch
                    }

                    // Local Kokoro already bakes speaking speed directly into neural synthesis.
                    val playbackSpeed = if (resultPayload.synthesizedLocally) {
                        1.0f
                    } else {
                        settings.speed.coerceIn(0.5f, 2.0f)
                    }

                    playDecodedWavOnAndroid(
                        wavAudio = wavAudio,
                        pitch = settings.pitch.coerceIn(0.5f, 2.0f),
                        speed = playbackSpeed,
                        generationToken = generationToken,
                        sentenceIndex = idx,
                        onStart = {
                            if (!startedNotified) {
                                startedNotified = true
                                mainHandler.post {
                                    if (generationToken == requestCounter.get()) onStart()
                                }
                            }
                        }
                    )

                    if (nextDeferred == null) break
                    currentDeferred = nextDeferred
                }

                if (generationToken == requestCounter.get() && isActive) {
                    mainHandler.post {
                        if (generationToken == requestCounter.get()) onDone()
                    }
                }
            } catch (_: CancellationException) {
                // Stopped intentionally by user or new utterance
            } catch (e: Exception) {
                mainHandler.post {
                    if (generationToken == requestCounter.get()) {
                        onError("Audio playback failed: ${e.message ?: "unknown error"}")
                    }
                }
            }
        }
    }

    /**
     * Synthesizes WAV/PCM audio via on-device Kokoro-82M when ready, or calls
     * POST {ttsServerUrl}/tts for remote gateways. Publicly testable on JVM without Android playback.
     */
    suspend fun synthesizeWavBytes(
        cleanedText: String,
        settings: VoiceSettings
    ): Result<DecodedWavAudio> = synthesizeWithSource(cleanedText, settings).map { it.audio }

    private suspend fun synthesizeWithSource(
        cleanedText: String,
        settings: VoiceSettings
    ): Result<WavSynthesisResult> = withContext(Dispatchers.IO) {
        val isKokoro = KokoroVoiceCatalog.isKokoroVoice(
            voiceId = settings.selectedVoiceId,
            engine = settings.selectedVoiceEngine
        )

        if (isKokoro && localEngine?.isReady() == true) {
            return@withContext localEngine.synthesize(cleanedText, settings)
                .map { audio -> WavSynthesisResult(audio = audio, synthesizedLocally = true) }
        }

        val baseUrl = VoiceRegistryRepository.normalizeBaseUrl(settings.ttsServerUrl)
        val isDefaultUnconfiguredCloud = baseUrl.isEmpty() ||
            baseUrl == SharedPrefsVoiceSettingsProvider.DEFAULT_TTS_SERVER_URL

        if (isKokoro && localEngine != null && !localEngine.isReady() && isDefaultUnconfiguredCloud) {
            return@withContext Result.failure(
                IllegalStateException(
                    "Offline Kokoro-82M voice pack is not downloaded yet. Open Voice Settings and tap 'Download Offline Kokoro Pack' (~132 MB once) for free on-device speech."
                )
            )
        }

        if (baseUrl.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("TTS server URL is empty. Set it in Voice Settings or download the Offline Kokoro Pack.")
            )
        }

        val payload = JSONObject().apply {
            put("text", cleanedText)
            put("voiceId", settings.selectedVoiceId)
            put("voiceEffect", settings.voiceEffect)
            put("pitch", settings.pitch.toDouble())
            put("speed", settings.speed.toDouble())
            put("language", settings.languageTag)
            put("format", "wav")
            put("normalize", true)
        }

        val requestBuilder = Request.Builder()
            .url("$baseUrl/tts")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        VoiceRegistryRepository.applyAuthHeaders(requestBuilder, profileId, deviceSecret)
        val request = requestBuilder.build()

        val call = httpClient.newCall(request)
        activeCall = call

        try {
            call.execute().use { response ->
                val rawBytes = response.body?.bytes() ?: ByteArray(0)
                if (!response.isSuccessful) {
                    val detail = parseErrorDetail(rawBytes, response.code)
                    return@withContext Result.failure(IllegalStateException(detail))
                }
                val parsed = WavAudioDecoder.parseWav(rawBytes)
                if (parsed.pcmBytes.isEmpty()) {
                    return@withContext Result.failure(
                        IllegalStateException("TTS engine returned empty audio.")
                    )
                }
                Result.success(WavSynthesisResult(audio = parsed, synthesizedLocally = false))
            }
        } catch (e: Exception) {
            if (call.isCanceled()) {
                Result.failure(CancellationException("TTS synthesis cancelled"))
            } else {
                Result.failure(
                    IllegalStateException(
                        "Voice server unreachable at $baseUrl (${e.message ?: "connection failed"}). Check your internet or TTS server URL in Voice Settings."
                    )
                )
            }
        } finally {
            if (activeCall === call) {
                activeCall = null
            }
        }
    }

    private suspend fun playDecodedWavOnAndroid(
        wavAudio: DecodedWavAudio,
        pitch: Float,
        speed: Float,
        generationToken: Long,
        sentenceIndex: Int,
        onStart: () -> Unit
    ) {
        val dir = playbackCacheDir
        if (dir != null) {
            playWithMediaPlayer(
                dir = dir,
                wavAudio = wavAudio,
                pitch = pitch,
                speed = speed,
                generationToken = generationToken,
                sentenceIndex = sentenceIndex,
                onStart = onStart
            )
            return
        }

        playWithAudioTrackFallback(
            wavAudio = wavAudio,
            pitch = pitch,
            speed = speed,
            generationToken = generationToken,
            onStart = onStart
        )
    }

    private suspend fun playWithMediaPlayer(
        dir: File,
        wavAudio: DecodedWavAudio,
        pitch: Float,
        speed: Float,
        generationToken: Long,
        sentenceIndex: Int,
        onStart: () -> Unit
    ) {
        dir.mkdirs()
        val tempWav = File(dir, "tts_${generationToken}_${sentenceIndex}.wav")
        tempWav.writeBytes(WavAudioDecoder.wrapPcmAsWav(wavAudio))

        try {
            suspendCancellableCoroutine<Unit> { cont ->
                if (generationToken != requestCounter.get()) {
                    cont.cancel()
                    return@suspendCancellableCoroutine
                }

                val mp = MediaPlayer()
                activeMediaPlayer = mp
                var finished = false

                fun cleanupPlayer() {
                    if (activeMediaPlayer === mp) {
                        activeMediaPlayer = null
                    }
                    try {
                        mp.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        mp.release()
                    } catch (_: Exception) {
                    }
                }

                cont.invokeOnCancellation {
                    cleanupPlayer()
                }

                try {
                    mp.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    mp.setDataSource(tempWav.absolutePath)
                    mp.setOnCompletionListener {
                        if (!finished) {
                            finished = true
                            cleanupPlayer()
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                    mp.setOnErrorListener { _, what, extra ->
                        if (!finished) {
                            finished = true
                            cleanupPlayer()
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    IllegalStateException("MediaPlayer error ($what/$extra)")
                                )
                            }
                        }
                        true
                    }
                    mp.prepare()

                    // Never invoke PlaybackParams unless user explicitly changed pitch or remote speed,
                    // keeping natural voice playback 100% identical to VoiceSamplePlayer preview audio.
                    if (kotlin.math.abs(pitch - 1.0f) > 0.02f || kotlin.math.abs(speed - 1.0f) > 0.02f) {
                        try {
                            mp.playbackParams = PlaybackParams().apply {
                                setPitch(pitch.coerceIn(0.5f, 2.0f))
                                setSpeed(speed.coerceIn(0.5f, 2.0f))
                            }
                        } catch (_: Exception) {
                        }
                    }

                    if (generationToken != requestCounter.get()) {
                        cleanupPlayer()
                        cont.cancel()
                        return@suspendCancellableCoroutine
                    }

                    mp.start()
                    onStart()
                } catch (e: Exception) {
                    if (!finished) {
                        finished = true
                        cleanupPlayer()
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                }
            }
        } finally {
            tempWav.delete()
        }
    }

    private suspend fun playWithAudioTrackFallback(
        wavAudio: DecodedWavAudio,
        pitch: Float,
        speed: Float,
        generationToken: Long,
        onStart: () -> Unit
    ) {
        val channelConfig = if (wavAudio.channels <= 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(wavAudio.sampleRateHz, channelConfig, encoding)
            .coerceAtLeast(4096)
        val bufferSize = (minBuf * 2).coerceAtLeast(8192)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(wavAudio.sampleRateHz)
                    .setChannelMask(channelConfig)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeTrack = track
        try {
            if (kotlin.math.abs(pitch - 1.0f) > 0.02f || kotlin.math.abs(speed - 1.0f) > 0.02f) {
                try {
                    track.playbackParams = PlaybackParams().apply {
                        setPitch(pitch.coerceIn(0.5f, 2.0f))
                        setSpeed(speed.coerceIn(0.5f, 2.0f))
                    }
                } catch (_: Exception) {
                }
            }

            track.play()
            onStart()

            val pcm = wavAudio.pcmBytes
            var offset = 0
            val chunkSize = 4096
            while (offset < pcm.size && generationToken == requestCounter.get()) {
                val toWrite = minOf(chunkSize, pcm.size - offset)
                val written = track.write(pcm, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }

            if (generationToken == requestCounter.get()) {
                val bytesPerFrame = wavAudio.channels.coerceAtLeast(1) * 2
                val totalFrames = pcm.size / bytesPerFrame
                val effectiveSpeed = speed.coerceIn(0.5f, 2.0f)
                val expectedMs = ((totalFrames * 1000L) / wavAudio.sampleRateHz / effectiveSpeed).toLong()
                var waited = 0L
                val maxDrainWait = (expectedMs + 500L).coerceAtMost(2500L)
                while (generationToken == requestCounter.get() && waited < maxDrainWait) {
                    val head = try {
                        track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    } catch (_: Exception) {
                        totalFrames.toLong()
                    }
                    if (head >= totalFrames) break
                    delay(40L)
                    waited += 40L
                }
            }
        } finally {
            if (activeTrack === track) {
                activeTrack = null
            }
            try {
                track.pause()
                track.flush()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun parseErrorDetail(rawBytes: ByteArray, code: Int): String {
        val text = rawBytes.toString(Charsets.UTF_8).trim()
        if (text.isNotEmpty()) {
            try {
                val json = JSONObject(text)
                val detail = json.optString("detail", "")
                if (detail.isNotBlank()) return detail
            } catch (_: Exception) {
            }
        }
        return when (code) {
            404 -> "Selected voice was not found on the TTS server."
            422 -> "Selected voice is an audio sample only without a compatible TTS model."
            503 -> "Voice synthesis engine is offline or waking up."
            else -> "TTS synthesis server returned HTTP $code."
        }
    }

    override fun stop() {
        requestCounter.incrementAndGet()
        try {
            activeCall?.cancel()
        } catch (_: Exception) {
        }
        activeCall = null

        activeJob?.cancel()
        activeJob = null

        val mp = activeMediaPlayer
        activeMediaPlayer = null
        if (mp != null) {
            try {
                mp.stop()
            } catch (_: Exception) {
            }
            try {
                mp.release()
            } catch (_: Exception) {
            }
        }

        val track = activeTrack
        activeTrack = null
        if (track != null) {
            try {
                track.pause()
                track.flush()
                track.release()
            } catch (_: Exception) {
            }
        }

        val host = lastEsp32Host
        if (host.isNotBlank()) {
            lastEsp32Host = ""
            scope.launch {
                audioTransmitter.sendStopSignal(host)
            }
        }
    }

    override fun shutdown() {
        stop()
        localEngine?.release()
        scope.cancel()
    }

    companion object {
        fun defaultTtsHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()

        /**
         * Splits paragraph replies into natural sentences so sentence 1 starts speaking rapidly
         * while later sentences are synthesized in the background.
         */
        fun splitIntoSpeechSentences(text: String): List<String> {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return emptyList()

            val rawParts = trimmed
                .split(Regex("(?<=[.!?])\\s+|\\n+"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            if (rawParts.size <= 1) {
                return splitOversizedClause(trimmed)
            }

            // Merge tiny fragments (e.g. "1." or "Hi!") with adjacent sentences for natural flow,
            // while keeping the first sentence short enough to synthesize in < 1 second.
            val merged = mutableListOf<String>()
            for (part in rawParts) {
                for (piece in splitOversizedClause(part)) {
                    if (merged.isNotEmpty() && piece.length < 18 && merged.last().length < 140) {
                        merged[merged.lastIndex] = "${merged.last()} $piece"
                    } else {
                        merged.add(piece)
                    }
                }
            }
            return merged.ifEmpty { listOf(trimmed) }
        }

        private fun splitOversizedClause(clause: String, maxChars: Int = 220): List<String> {
            if (clause.length <= maxChars) return listOf(clause)
            val result = mutableListOf<String>()
            var remaining = clause
            while (remaining.length > maxChars) {
                val window = remaining.substring(0, maxChars)
                val splitAt = listOf(
                    window.lastIndexOf("; "),
                    window.lastIndexOf(", "),
                    window.lastIndexOf(" ")
                ).firstOrNull { it > maxChars / 3 } ?: maxChars
                val head = remaining.substring(0, splitAt).trim()
                if (head.isNotEmpty()) result.add(head)
                remaining = remaining.substring(splitAt).trim().trimStart(',', ';')
            }
            if (remaining.isNotEmpty()) result.add(remaining)
            return result
        }
    }
}
