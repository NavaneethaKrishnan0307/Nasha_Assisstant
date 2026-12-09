package com.lovebot.connect.assistant.voice

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.lovebot.connect.assistant.model.VoiceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Abstraction for an on-device neural TTS engine so DynamicVoiceTtsClient remains testable on JVM.
 */
interface LocalNeuralTtsEngine {
    fun isReady(): Boolean
    suspend fun synthesize(text: String, settings: VoiceSettings): Result<DecodedWavAudio>
    fun release()
}

/**
 * Runs Kokoro-82M locally on Android using sherpa-onnx (zero server, zero daily quota, offline).
 * Thread-safe via Mutex because espeak-ng phonemization is not thread-safe.
 */
class SherpaOnnxKokoroEngine(
    private val modelManager: KokoroModelManager
) : LocalNeuralTtsEngine {

    private val mutex = Mutex()

    @Volatile
    private var offlineTts: OfflineTts? = null

    @Volatile
    private var loadedRootPath: String = ""

    override fun isReady(): Boolean = modelManager.currentModelPaths() != null

    override suspend fun synthesize(
        text: String,
        settings: VoiceSettings
    ): Result<DecodedWavAudio> = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Text is empty."))
        }

        val paths = modelManager.currentModelPaths()
            ?: return@withContext Result.failure(
                IllegalStateException(
                    "Offline Kokoro-82M pack is not downloaded yet. Open Voice Settings to download it once."
                )
            )

        mutex.withLock {
            try {
                val tts = ensureInitializedLocked(paths)
                val speakerId = KokoroVoiceCatalog.resolveSpeakerId(settings.selectedVoiceId)
                val speed = settings.speed.coerceIn(0.5f, 2.0f)

                val generated = tts.generate(
                    text = cleanText,
                    sid = speakerId,
                    speed = speed
                )

                val decoded = KokoroVoiceCatalog.floatSamplesToDecodedWav(
                    samples = generated.samples,
                    sampleRateHz = generated.sampleRate,
                    voiceEffect = settings.voiceEffect
                )
                if (decoded.pcmBytes.isEmpty()) {
                    return@withContext Result.failure(
                        IllegalStateException("On-device Kokoro returned empty audio.")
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
    }

    private fun ensureInitializedLocked(paths: KokoroModelPaths): OfflineTts {
        val currentPath = paths.rootDir.absolutePath
        val existing = offlineTts
        if (existing != null && loadedRootPath == currentPath) {
            return existing
        }

        try {
            existing?.free()
        } catch (_: Exception) {
        }
        offlineTts = null

        val cpuThreads = Runtime.getRuntime().availableProcessors()
            .coerceIn(2, 4)

        val kokoroConfig = OfflineTtsKokoroModelConfig(
            model = paths.modelFile.absolutePath,
            voices = paths.voicesFile.absolutePath,
            tokens = paths.tokensFile.absolutePath,
            dataDir = paths.dataDir.absolutePath,
            lexicon = paths.lexiconArg,
            lang = "",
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
        offlineTts = created
        loadedRootPath = currentPath
        return created
    }

    override fun release() {
        try {
            offlineTts?.free()
        } catch (_: Exception) {
        }
        offlineTts = null
        loadedRootPath = ""
    }
}
