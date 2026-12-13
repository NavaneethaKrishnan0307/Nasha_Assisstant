package com.lovebot.connect.assistant.voice

import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.lovebot.connect.assistant.model.VoiceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Abstraction for an on-device neural TTS engine so DynamicVoiceTtsClient remains testable on JVM.
 */
interface LocalNeuralTtsEngine {
    fun isReady(): Boolean
    suspend fun warmUp(): Result<Unit> = Result.success(Unit)
    suspend fun synthesize(text: String, settings: VoiceSettings): Result<DecodedWavAudio>
    fun release()
}

/**
 * Runs Kokoro-82M locally on Android using sherpa-onnx (zero server, zero daily quota, offline).
 *
 * Key optimizations & fixes:
 * 1. Shared singleton via [getInstance] so Voice Settings and Voice Assistant reuse one warm
 *    ONNX session without repeated ~114 MB model reloads across screens.
 * 2. Initializes `OfflineTts` once per model directory and passes the per-utterance phonemizer
 *    language via `GenerationConfig.extra["lang"]` (mapping `"en-gb"` -> `"en"`, `"fr-fr"` -> `"fr"`,
 *    `"zh"` -> `"cmn"` to match `espeak-ng-data/lang/` voice identifiers). This eliminates both the
 *    British UK empty-audio failure and costly model reloads when switching US/UK/other voices.
 */
class SherpaOnnxKokoroEngine(
    private val modelManager: KokoroModelManager
) : LocalNeuralTtsEngine {

    // Serializes OfflineTts initialization only. Generation itself runs
    // outside the lock: sherpa-onnx creates a fresh synthesis stream per
    // generate() call, so concurrent chunk generation uses multiple cores
    // instead of queueing every chunk behind one slow single-core generate.
    private val initMutex = Mutex()

    @Volatile
    private var offlineTts: OfflineTts? = null

    @Volatile
    private var loadedRootPath: String = ""

    override fun isReady(): Boolean = modelManager.currentModelPaths() != null

    override suspend fun warmUp(): Result<Unit> = withContext(Dispatchers.IO) {
        val paths = modelManager.currentModelPaths()
            ?: return@withContext Result.failure(
                IllegalStateException("Offline Kokoro-82M pack is not downloaded yet.")
            )
        initMutex.withLock {
            try {
                ensureInitializedLocked(paths)
                Result.success(Unit)
            } catch (e: UnsatisfiedLinkError) {
                Result.failure(
                    IllegalStateException(
                        "On-device Kokoro native runtime is unavailable on this ABI (${e.message ?: "UnsatisfiedLinkError"})."
                    )
                )
            } catch (e: Exception) {
                Result.failure(
                    IllegalStateException("On-device Kokoro warmup failed: ${e.message ?: "unknown error"}")
                )
            }
        }
    }

    override suspend fun synthesize(
        text: String,
        settings: VoiceSettings
    ): Result<DecodedWavAudio> = withContext(Dispatchers.IO) {
        val cleanText = sanitizeForKokoro(text)
        if (cleanText.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Text is empty."))
        }

        val paths = modelManager.currentModelPaths()
            ?: return@withContext Result.failure(
                IllegalStateException(
                    "Offline Kokoro-82M pack is not downloaded yet. Open Voice Settings to download it once."
                )
            )

        try {
            val kokoroLang = KokoroVoiceCatalog.resolveKokoroLangCode(
                voiceIdOrPreset = settings.selectedVoiceId,
                fallbackLanguageTag = settings.languageTag
            )
            val espeakVoice = KokoroVoiceCatalog.resolveEspeakVoiceId(kokoroLang)
            val speakerId = KokoroVoiceCatalog.resolveSpeakerForLanguage(
                voiceIdOrPreset = settings.selectedVoiceId,
                isMalePersona = settings.isMalePersona,
                languageTag = settings.languageTag
            )

            val tts = initMutex.withLock { ensureInitializedLocked(paths) }
            val speed = settings.speed.coerceIn(0.5f, 2.0f)

            val genConfig = GenerationConfig(
                sid = speakerId,
                speed = speed,
                extra = mapOf("lang" to espeakVoice)
            )
            // Outside initMutex: concurrent calls on different cores/chunks.
            val generated = tts.generateWithConfig(
                text = cleanText,
                config = genConfig
            )

            val decoded = KokoroVoiceCatalog.floatSamplesToDecodedWav(
                samples = generated.samples,
                sampleRateHz = generated.sampleRate,
                voiceEffect = settings.voiceEffect
            )
            if (decoded.pcmBytes.isEmpty()) {
                return@withContext Result.failure(
                    IllegalStateException(
                        "On-device Kokoro returned empty audio for speaker $speakerId ($espeakVoice)."
                    )
                )
            }
            Result.success(decoded)
        } catch (e: UnsatisfiedLinkError) {
            Result.failure(
                IllegalStateException(
                    "On-device Kokoro native runtime is unavailable on this ABI (${e.message ?: "UnsatisfiedLinkError"})."
                )
            )
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException("On-device Kokoro synthesis failed: ${e.message ?: "unknown error"}")
            )
        }
    }

    private fun ensureInitializedLocked(paths: KokoroModelPaths): OfflineTts {
        val desiredRoot = paths.rootDir.absolutePath
        val existing = offlineTts
        if (existing != null && loadedRootPath == desiredRoot) {
            return existing
        }

        try {
            existing?.free()
        } catch (_: Exception) {
        }
        offlineTts = null
        loadedRootPath = ""

        // Kokoro-82M generation is the latency bottleneck for streaming speech:
        // measured synth ran slower than realtime with only 2-4 threads, so
        // every chunk finished after the previous one stopped playing (audible
        // gaps). Allow up to 8 intra-op threads on modern 8-core chipsets.
        val cpuThreads = Runtime.getRuntime().availableProcessors()
            .coerceIn(4, 8)

        val initLexicon = resolveInitLexicon(paths)

        val kokoroConfig = OfflineTtsKokoroModelConfig(
            model = paths.modelFile.absolutePath,
            voices = paths.voicesFile.absolutePath,
            tokens = paths.tokensFile.absolutePath,
            dataDir = paths.dataDir.absolutePath,
            lexicon = initLexicon,
            lang = "en-us",
            lengthScale = 1.0f
        )

        val ttsConfig = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = kokoroConfig,
                numThreads = cpuThreads,
                debug = false,
                provider = "cpu"
            ),
            maxNumSentences = 1
        )

        val created = OfflineTts(assetManager = null, config = ttsConfig)
        try {
            android.util.Log.d(
                "LoveBotTtsTiming",
                "kokoro_init threads=$cpuThreads detectedProcessors=${Runtime.getRuntime().availableProcessors()}"
            )
        } catch (_: Exception) {
        }
        offlineTts = created
        loadedRootPath = desiredRoot
        return created
    }

    private fun resolveInitLexicon(paths: KokoroModelPaths): String {
        val zhLexicon = File(paths.rootDir, "lexicon-zh.txt")
        return if (zhLexicon.isFile && zhLexicon.length() > 0L) {
            zhLexicon.absolutePath
        } else {
            ""
        }
    }

    private fun sanitizeForKokoro(raw: String): String {
        return raw
            .replace("—", ", ")
            .replace("–", ", ")
            .replace("…", "...")
            .replace("“", "")
            .replace("”", "")
            .replace("\"", "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    override fun release() {
        try {
            offlineTts?.free()
        } catch (_: Exception) {
        }
        offlineTts = null
        loadedRootPath = ""
    }

    companion object {
        @Volatile
        private var instance: SherpaOnnxKokoroEngine? = null

        fun getInstance(modelManager: KokoroModelManager): SherpaOnnxKokoroEngine {
            return instance ?: synchronized(this) {
                instance ?: SherpaOnnxKokoroEngine(modelManager).also { instance = it }
            }
        }
    }
}
