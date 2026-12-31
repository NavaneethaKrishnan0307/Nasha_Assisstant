package com.lovebot.connect.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import com.lovebot.connect.assistant.hardware.LoveBotAudioTransmitter
import com.lovebot.connect.assistant.hardware.NoOpLoveBotAudioTransmitter
import com.lovebot.connect.assistant.model.VoiceSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Abstraction for continuous PCM streaming playback so DynamicVoiceTtsClient can be tested
 * deterministically on JVM without Android AudioTrack.
 */
interface StreamingAudioSink {
    fun open(sampleRateHz: Int, channels: Int, pitch: Float, speed: Float)
    fun write(pcmBytes: ByteArray, offset: Int, length: Int, isCancelled: () -> Boolean): Int
    fun drainAndClose(
        totalWrittenFrames: Long,
        sampleRateHz: Int,
        speed: Float,
        isCancelled: () -> Boolean
    )
    fun stopAndRelease()
}

private class AndroidAudioTrackStreamingSink : StreamingAudioSink {
    @Volatile
    private var track: AudioTrack? = null

    override fun open(sampleRateHz: Int, channels: Int, pitch: Float, speed: Float) {
        stopAndRelease()
        // Exclusive ESP32-S3 speaker output: keep Android phone speaker silent when bridge is active.
        if (com.lovebot.connect.audio.NashaRelayBridgeService.isExclusiveEsp32RoutingActive()) {
            return
        }
        val channelConfig = if (channels <= 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(sampleRateHz, channelConfig, encoding)
            .coerceAtLeast(4096)
        val bufferSize = (minBuf * 4).coerceAtLeast(16384)

        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(channelConfig)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        // Never invoke PlaybackParams unless user actually shifted pitch/speed away from 1.0x,
        // eliminating metallic WSOLA resampling artifacts on neural voices.
        if (abs(pitch - 1.0f) > 0.02f || abs(speed - 1.0f) > 0.02f) {
            try {
                created.playbackParams = PlaybackParams().apply {
                    setPitch(pitch.coerceIn(0.5f, 2.0f))
                    setSpeed(speed.coerceIn(0.5f, 2.0f))
                }
            } catch (_: Exception) {
            }
        }

        created.play()
        track = created
    }

    override fun write(
        pcmBytes: ByteArray,
        offset: Int,
        length: Int,
        isCancelled: () -> Boolean
    ): Int {
        if (com.lovebot.connect.audio.NashaRelayBridgeService.isExclusiveEsp32RoutingActive()) {
            return length
        }
        val t = track ?: return -1
        var writtenTotal = 0
        var pos = offset
        val end = offset + length
        while (pos < end && !isCancelled()) {
            val slice = minOf(4096, end - pos)
            val written = t.write(pcmBytes, pos, slice, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            writtenTotal += written
            pos += written
        }
        return writtenTotal
    }

    override fun drainAndClose(
        totalWrittenFrames: Long,
        sampleRateHz: Int,
        speed: Float,
        isCancelled: () -> Boolean
    ) {
        val t = track ?: return
        try {
            if (!isCancelled() && totalWrittenFrames > 0L && sampleRateHz > 0) {
                val effectiveSpeed = speed.coerceIn(0.5f, 2.0f)
                val maxWaitMs = ((totalWrittenFrames * 1000L) / sampleRateHz / effectiveSpeed)
                    .toLong()
                    .coerceIn(200L, 6000L)
                val deadline = System.currentTimeMillis() + maxWaitMs
                while (!isCancelled() && System.currentTimeMillis() < deadline) {
                    val head = try {
                        t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    } catch (_: Exception) {
                        totalWrittenFrames
                    }
                    if (head >= totalWrittenFrames) break
                    try {
                        Thread.sleep(25L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } finally {
            stopAndRelease()
        }
    }

    override fun stopAndRelease() {
        val t = track
        track = null
        if (t != null) {
            try {
                t.pause()
                t.flush()
            } catch (_: Exception) {
            }
            try {
                t.release()
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * Dynamic neural + multilingual TTS client:
 * - Supports real-time streaming synthesis (`startStreamingSession`): plays chunk 0 immediately
 *   over a single continuous `AudioTrack` (MODE_STREAM) while synthesizing upcoming chunks concurrently.
 * - Routes the 9 Kokoro languages (en-US, en-GB, es, fr, hi, it, ja, pt-BR, zh) through on-device
 *   Kokoro-82M (or configured TTS server) with DC-offset removal + cosine edge ramps and zero WSOLA
 *   artifacts at default speed/pitch.
 * - Routes non-Kokoro languages (Tamil, Telugu, Korean, German, Polish, Russian, Arabic) explicitly
 *   through Android System TTS using their exact Locale without ever silently falling back to English.
 */
class DynamicVoiceTtsClient(
    private val httpClient: OkHttpClient = defaultTtsHttpClient(),
    private val audioTransmitter: LoveBotAudioTransmitter = NoOpLoveBotAudioTransmitter,
    private val profileId: String = "",
    private val deviceSecret: String = "",
    private val localEngine: LocalNeuralTtsEngine? = null,
    context: Context? = null,
    private val fallbackTtsClient: TtsClient? = null,
    private val audioSinkFactory: () -> StreamingAudioSink = { AndroidAudioTrackStreamingSink() },
    private val releaseLocalEngineOnShutdown: Boolean = false,
    private val warmUpSettingsProvider: (() -> VoiceSettings)? = null
) : TtsClient {

    private data class WavSynthesisResult(
        val audio: DecodedWavAudio,
        val synthesizedLocally: Boolean
    )

    private class SynthesisFailureException(message: String) : IllegalStateException(message)

    private val appContext: Context? = context?.applicationContext
    private val ownedFallbackTts: TtsClient? by lazy {
        fallbackTtsClient ?: appContext?.let { AndroidTextToSpeechManager(it) }
    }

    private val mainHandler: Handler? by lazy {
        try {
            Looper.getMainLooper()?.let { Handler(it) }
        } catch (_: Throwable) {
            null
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requestCounter = AtomicLong(0L)

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var activeSink: StreamingAudioSink? = null

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeFallbackSession: StreamingTtsSession? = null

    @Volatile
    private var lastEsp32Host: String = ""

    override fun initialize(onReady: (Boolean) -> Unit) {
        if (localEngine != null) {
            scope.launch {
                val activeSettings = warmUpSettingsProvider?.invoke()
                if (localEngine is CompositeLocalNeuralTtsEngine && activeSettings != null) {
                    if (localEngine.isReadyFor(activeSettings)) {
                        localEngine.warmUpFor(activeSettings)
                    }
                } else if (localEngine.isReady()) {
                    localEngine.warmUp()
                }
            }
        }
        postToMain { onReady(true) }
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
            postToMain { onDone() }
            return
        }

        val session = startStreamingSession(settings, onStart, onDone, onError)
        SpeechChunker.chunkAll(cleaned).forEach { chunk ->
            session.enqueueChunk(chunk)
        }
        session.finishInput()
    }

    override fun startStreamingSession(
        settings: VoiceSettings,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ): StreamingTtsSession {
        stop()

        if (settings.selectedVoiceId.isBlank()) {
            val cancelled = AtomicBoolean(false)
            return object : StreamingTtsSession {
                override fun enqueueChunk(chunkText: String) = Unit
                override fun finishInput() {
                    if (!cancelled.get()) {
                        postToMain {
                            onError("No custom voice selected. Choose a voice in LoveBot Voice Settings.")
                        }
                    }
                }
                override fun cancel() {
                    cancelled.set(true)
                }
            }
        }

        val isPiperVoice = PiperVoiceCatalog.isPiperVoice(
            voiceId = settings.selectedVoiceId,
            engine = settings.selectedVoiceEngine
        )
        val isKokoroVoice = !isPiperVoice && KokoroVoiceCatalog.isKokoroVoice(
            voiceId = settings.selectedVoiceId,
            engine = settings.selectedVoiceEngine
        )
        val supportsEngineLang = if (isPiperVoice) {
            PiperVoiceCatalog.supportsLanguageTag(settings.languageTag)
        } else {
            KokoroVoiceCatalog.supportsLanguageTag(settings.languageTag)
        }
        val baseUrl = VoiceRegistryRepository.normalizeBaseUrl(settings.ttsServerUrl)
        val isDefaultUnconfiguredCloud = baseUrl.isEmpty() ||
            baseUrl == SharedPrefsVoiceSettingsProvider.DEFAULT_TTS_SERVER_URL

        // Languages unsupported by the active local neural model route cleanly through
        // Android System TTS with their exact Locale rather than falling back to English.
        if (!supportsEngineLang && (isPiperVoice || isKokoroVoice || isDefaultUnconfiguredCloud)) {
            val fallback = ownedFallbackTts
            if (fallback != null) {
                val delegated = fallback.startStreamingSession(settings, onStart, onDone, onError)
                activeFallbackSession = delegated
                return object : StreamingTtsSession {
                    override fun enqueueChunk(chunkText: String) {
                        delegated.enqueueChunk(chunkText)
                    }

                    override fun finishInput() {
                        delegated.finishInput()
                    }

                    override fun cancel() {
                        if (activeFallbackSession === delegated) {
                            activeFallbackSession = null
                        }
                        delegated.cancel()
                    }
                }
            } else {
                val cancelled = AtomicBoolean(false)
                return object : StreamingTtsSession {
                    override fun enqueueChunk(chunkText: String) = Unit
                    override fun finishInput() {
                        if (!cancelled.get()) {
                            val engineLabel = if (isPiperVoice) "this Piper voice" else "on-device Kokoro"
                            postToMain {
                                onError(
                                    "$engineLabel speaks English; ${settings.languageName} requires Android system TTS, which is unavailable."
                                )
                            }
                        }
                    }
                    override fun cancel() {
                        cancelled.set(true)
                    }
                }
            }
        }

        val generationToken = requestCounter.incrementAndGet()
        lastEsp32Host = if (settings.esp32AudioSyncEnabled) settings.esp32Host else ""

        val sessionStartMs = System.currentTimeMillis()
        val firstChunkEnqueuedMs = AtomicLong(-1L)
        val firstSynthDoneMs = AtomicLong(-1L)

        val textChannel = Channel<String>(Channel.UNLIMITED)
        val audioChannel = Channel<WavSynthesisResult>(capacity = 10)
        val esp32Channel = if (settings.esp32AudioSyncEnabled && settings.esp32Host.isNotBlank()) {
            Channel<DecodedWavAudio>(Channel.UNLIMITED)
        } else {
            null
        }
        val sessionCancelled = AtomicBoolean(false)

        fun isSessionStillActive(): Boolean =
            !sessionCancelled.get() && generationToken == requestCounter.get()

        activeJob = scope.launch {
            val esp32Job = esp32Channel?.let { ch ->
                launch {
                    try {
                        for (wav in ch) {
                            if (!isSessionStillActive()) break
                            audioTransmitter.sendSpeechAudio(
                                wavAudio = wav,
                                host = settings.esp32Host
                            )
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            val synthJob = launch {
                try {
                    // Synthesize up to 3 chunks concurrently but emit to the
                    // playback channel strictly in order. Single-threaded
                    // synthesis measured slower than realtime on-device
                    // (RTF>1): each chunk finished after the previous audio
                    // ended, producing repeating silence gaps. Concurrent
                    // generation uses multiple cores while playback continues.
                    coroutineScope {
                        // Ordered emission chain: each chunk synthesizes
                        // concurrently, but only sends to playback after the
                        // previous chunk's emission completed. Chunk 0 still
                        // plays as soon as its own synthesis finishes (no
                        // waiting for later chunks), while chunks 1..N
                        // synthesize in parallel behind it.
                        var nextIndex = 0
                        var lastEmission: Deferred<Unit>? = null
                        // Bound concurrent synthesis: each Kokoro/Piper call
                        // already uses multiple native threads internally, so
                        // unbounded fan-out thrashes cores and slows even the
                        // first chunk. Three in flight keeps throughput high
                        // while the first chunk gets a full share of CPU.
                        val synthPermits = Semaphore(3)

                        for (rawChunk in textChannel) {
                            if (!isSessionStillActive()) break
                            val cleaned = cleanBotSpeechText(rawChunk)
                            if (cleaned.isEmpty()) continue

                            val chunkIndex = nextIndex++
                            val synthStart = System.currentTimeMillis()
                            val previousEmission = lastEmission
                            val synthDeferred = async {
                                synthPermits.withPermit {
                                    synthesizeWithSource(cleaned, settings).getOrElse { err ->
                                        throw SynthesisFailureException(
                                            err.message ?: "Dynamic voice synthesis failed."
                                        )
                                    }
                                }
                            }
                            lastEmission = async {
                                val payload = synthDeferred.await()
                                previousEmission?.await()
                                if (!isSessionStillActive()) return@async
                                val now = System.currentTimeMillis()
                                if (chunkIndex == 0) firstSynthDoneMs.compareAndSet(-1L, now)
                                safeTimingLog(
                                    "chunk${chunkIndex}_synth_done synthMs=${now - synthStart} " +
                                        "sinceSessionMs=${now - sessionStartMs} chars=${cleaned.length} voice=${settings.selectedVoiceId} local=${payload.synthesizedLocally}"
                                )
                                audioChannel.send(payload)
                            }
                        }
                        lastEmission?.await()
                    }
                    audioChannel.close()
                } catch (e: SynthesisFailureException) {
                    audioChannel.close(e)
                } catch (e: CancellationException) {
                    audioChannel.close(e)
                    throw e
                } catch (e: Exception) {
                    audioChannel.close(
                        SynthesisFailureException(e.message ?: "Dynamic voice synthesis failed.")
                    )
                }
            }

            var sink: StreamingAudioSink? = null
            var sinkSampleRate = 0
            var sinkChannels = 0
            var totalFramesWritten = 0L
            var activeSpeed = 1.0f
            var startedNotified = false

            try {
                while (isActive && isSessionStillActive()) {
                    val item = try {
                        audioChannel.receive()
                    } catch (_: ClosedReceiveChannelException) {
                        break
                    }
                    if (!isSessionStillActive()) break

                    val wavAudio = item.audio
                    if (wavAudio.pcmBytes.isEmpty()) continue

                    esp32Channel?.trySend(wavAudio)

                    // Both local Kokoro and remote /tts already bake speaking speed into synthesis;
                    // keeping playback speed at 1.0f prevents double-speed and WSOLA distortion.
                    val playbackSpeed = 1.0f
                    val playbackPitch = settings.pitch.coerceIn(0.5f, 2.0f)
                    activeSpeed = playbackSpeed

                    if (sink == null ||
                        sinkSampleRate != wavAudio.sampleRateHz ||
                        sinkChannels != wavAudio.channels
                    ) {
                        sink?.drainAndClose(
                            totalWrittenFrames = totalFramesWritten,
                            sampleRateHz = sinkSampleRate,
                            speed = activeSpeed,
                            isCancelled = { !isSessionStillActive() }
                        )
                        val newSink = audioSinkFactory()
                        activeSink = newSink
                        newSink.open(
                            sampleRateHz = wavAudio.sampleRateHz,
                            channels = wavAudio.channels,
                            pitch = playbackPitch,
                            speed = playbackSpeed
                        )
                        sink = newSink
                        sinkSampleRate = wavAudio.sampleRateHz
                        sinkChannels = wavAudio.channels
                        totalFramesWritten = 0L
                    }

                    if (!startedNotified) {
                        startedNotified = true
                        val playMs = System.currentTimeMillis()
                        val enqMs = firstChunkEnqueuedMs.get()
                        val enqueueToAudio = if (enqMs > 0L) playMs - enqMs else -1L
                        safeTimingLog(
                            "first_audio_play enqueueToAudioMs=$enqueueToAudio " +
                                "sinceSessionMs=${playMs - sessionStartMs} pcmBytes=${wavAudio.pcmBytes.size}"
                        )
                        postToMain {
                            if (isSessionStillActive()) onStart()
                        }
                    }

                    val written = sink.write(
                        pcmBytes = wavAudio.pcmBytes,
                        offset = 0,
                        length = wavAudio.pcmBytes.size,
                        isCancelled = { !isSessionStillActive() }
                    )
                    val bytesPerFrame = wavAudio.channels.coerceAtLeast(1) * 2
                    if (written > 0 && bytesPerFrame > 0) {
                        totalFramesWritten += (written / bytesPerFrame).toLong()
                    }
                }

                if (isSessionStillActive()) {
                    sink?.drainAndClose(
                        totalWrittenFrames = totalFramesWritten,
                        sampleRateHz = sinkSampleRate,
                        speed = activeSpeed,
                        isCancelled = { !isSessionStillActive() }
                    )
                    if (activeSink === sink) activeSink = null
                    sink = null
                    esp32Channel?.close()
                    if (isSessionStillActive()) {
                        postToMain {
                            if (isSessionStillActive()) onDone()
                        }
                    }
                } else {
                    sink?.stopAndRelease()
                    if (activeSink === sink) activeSink = null
                }
            } catch (_: CancellationException) {
                sink?.stopAndRelease()
                if (activeSink === sink) activeSink = null
            } catch (e: SynthesisFailureException) {
                sink?.stopAndRelease()
                if (activeSink === sink) activeSink = null
                synthJob.cancel()
                esp32Channel?.close()
                if (isSessionStillActive()) {
                    postToMain {
                        if (isSessionStillActive()) {
                            onError(e.message ?: "Dynamic voice synthesis failed.")
                        }
                    }
                }
            } catch (e: Exception) {
                sink?.stopAndRelease()
                if (activeSink === sink) activeSink = null
                synthJob.cancel()
                esp32Channel?.close()
                if (isSessionStillActive()) {
                    postToMain {
                        if (isSessionStillActive()) {
                            onError("Audio playback failed: ${e.message ?: "unknown error"}")
                        }
                    }
                }
            } finally {
                esp32Channel?.close()
                if (!isSessionStillActive()) {
                    synthJob.cancel()
                    esp32Job?.cancel()
                    sink?.stopAndRelease()
                    if (activeSink === sink) activeSink = null
                }
            }
        }

        return object : StreamingTtsSession {
            override fun enqueueChunk(chunkText: String) {
                if (!isSessionStillActive()) return
                val trimmed = chunkText.trim()
                if (trimmed.isNotEmpty()) {
                    firstChunkEnqueuedMs.compareAndSet(-1L, System.currentTimeMillis())
                    textChannel.trySend(trimmed)
                }
            }

            override fun finishInput() {
                textChannel.close()
            }

            override fun cancel() {
                sessionCancelled.set(true)
                textChannel.close()
                audioChannel.close()
                esp32Channel?.close()
                if (generationToken == requestCounter.get()) {
                    stop()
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
        val isPiper = PiperVoiceCatalog.isPiperVoice(
            voiceId = settings.selectedVoiceId,
            engine = settings.selectedVoiceEngine
        )
        val isKokoro = !isPiper && KokoroVoiceCatalog.isKokoroVoice(
            voiceId = settings.selectedVoiceId,
            engine = settings.selectedVoiceEngine
        )

        if (isPiper && PiperVoiceCatalog.supportsLanguageTag(settings.languageTag)) {
            val engine = localEngine
            val piperReady = when (engine) {
                is CompositeLocalNeuralTtsEngine -> engine.isReadyFor(settings)
                is SherpaOnnxPiperEngine -> engine.isReadyFor(settings.selectedVoiceId)
                else -> engine?.isReady() == true
            }
            if (engine != null && piperReady) {
                return@withContext engine.synthesize(cleanedText, settings)
                    .map { audio -> WavSynthesisResult(audio = audio, synthesizedLocally = true) }
            }
            if (engine != null) {
                val displayName = PiperVoiceCatalog.findSpec(settings.selectedVoiceId)?.displayName
                    ?: settings.selectedVoiceName
                return@withContext Result.failure(
                    IllegalStateException(
                        "$displayName voice model is not downloaded yet. Open Voice Settings and tap $displayName to download it once (~60-120 MB) for offline speech."
                    )
                )
            }
        }

        val supportsKokoroLang = KokoroVoiceCatalog.supportsLanguageTag(settings.languageTag)

        if (isKokoro && supportsKokoroLang && localEngine?.isReady() == true) {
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
                IllegalStateException("TTS server URL is empty. Set it in Voice Settings or download an offline voice.")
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
        activeFallbackSession?.cancel()
        activeFallbackSession = null
        fallbackTtsClient?.stop()
        if (appContext != null) {
            try {
                ownedFallbackTts?.stop()
            } catch (_: Exception) {
            }
        }

        try {
            activeCall?.cancel()
        } catch (_: Exception) {
        }
        activeCall = null

        activeJob?.cancel()
        activeJob = null

        activeSink?.stopAndRelease()
        activeSink = null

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
        if (releaseLocalEngineOnShutdown) {
            localEngine?.release()
        }
        fallbackTtsClient?.shutdown()
        if (appContext != null) {
            try {
                ownedFallbackTts?.shutdown()
            } catch (_: Exception) {
            }
        }
        scope.cancel()
    }

    private fun postToMain(block: () -> Unit) {
        val handler = mainHandler
        if (handler != null) {
            handler.post(block)
        } else {
            block()
        }
    }

    private fun safeTimingLog(message: String) {
        try {
            android.util.Log.d("LoveBotTtsTiming", message)
        } catch (_: Throwable) {
        }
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
                .split(Regex("(?<=[.!?。！？।؟])\\s+|\\n+"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            if (rawParts.size <= 1) {
                return splitOversizedClause(trimmed)
            }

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
