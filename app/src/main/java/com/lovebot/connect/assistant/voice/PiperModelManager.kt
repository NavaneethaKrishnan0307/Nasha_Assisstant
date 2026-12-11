package com.lovebot.connect.assistant.voice

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class PiperModelPaths(
    val voiceId: String,
    val rootDir: File,
    val modelFile: File,
    val tokensFile: File,
    val dataDir: File,
    val noiseScale: Float,
    val lengthScale: Float,
    val noiseScaleW: Float,
    val sampleRateHz: Int,
    val numSpeakers: Int
)

sealed interface PiperVoiceDownloadState {
    data object NotDownloaded : PiperVoiceDownloadState
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : PiperVoiceDownloadState {
        val progressFraction: Float
            get() = if (totalBytes > 0L) {
                (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
    }
    data class Preparing(val message: String) : PiperVoiceDownloadState
    data class Ready(val paths: PiperModelPaths) : PiperVoiceDownloadState
    data class Error(val message: String) : PiperVoiceDownloadState
}

/**
 * Manages per-voice on-demand downloads, extraction, metadata preparation, and offline reuse
 * for Piper VITS voices (including Tactical Announcer).
 *
 * Strictly downloads ONLY the requested voice when selected, stores it locally under
 * `filesDir/piper_tts/<voiceId>`, reuses already-downloaded local files offline without
 * re-downloading, and maintains a single shared `espeak-ng-data` directory across HF voices.
 */
class PiperModelManager internal constructor(
    private val filesRootDir: File,
    private val cacheRootDir: File,
    private val kokoroBaseDir: File,
    private val httpClient: OkHttpClient = defaultDownloadClient(),
    private val espeakArchiveUrl: String = PiperVoiceCatalog.ESPEAK_NG_DATA_ARCHIVE_URL,
    private val onDownloadSuccessCallback: (() -> Unit)? = null
) {
    private val baseDir = File(filesRootDir, BASE_FOLDER_NAME)
    private val sharedEspeakDir = File(baseDir, ESPEAK_DATA_FOLDER_NAME)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val espeakMutex = Mutex()

    private val _states = MutableStateFlow<Map<String, PiperVoiceDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, PiperVoiceDownloadState>> = _states.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()

    init {
        refreshAllStates()
    }

    fun currentModelPaths(voiceId: String?): PiperModelPaths? {
        val spec = PiperVoiceCatalog.findSpec(voiceId) ?: return null
        val voiceDir = File(baseDir, spec.id)
        return resolveVoiceModelPaths(
            voiceDir = voiceDir,
            spec = spec,
            fallbackEspeakDirs = candidateSharedEspeakDirs()
        )
    }

    fun getVoiceState(voiceId: String?): PiperVoiceDownloadState {
        val spec = PiperVoiceCatalog.findSpec(voiceId) ?: return PiperVoiceDownloadState.NotDownloaded
        return _states.value[spec.id]
            ?: currentModelPaths(spec.id)?.let { PiperVoiceDownloadState.Ready(it) }
            ?: PiperVoiceDownloadState.NotDownloaded
    }

    fun refreshAllStates() {
        val updated = LinkedHashMap<String, PiperVoiceDownloadState>(PiperVoiceCatalog.SPECS.size)
        val currentMap = _states.value
        for (spec in PiperVoiceCatalog.SPECS) {
            val resolved = currentModelPaths(spec.id)
            if (resolved != null) {
                updated[spec.id] = PiperVoiceDownloadState.Ready(resolved)
            } else {
                val existing = currentMap[spec.id]
                updated[spec.id] = if (existing is PiperVoiceDownloadState.Downloading ||
                    existing is PiperVoiceDownloadState.Preparing
                ) {
                    existing
                } else {
                    PiperVoiceDownloadState.NotDownloaded
                }
            }
        }
        _states.value = updated
    }

    fun startDownload(
        voiceId: String,
        onComplete: ((PiperModelPaths) -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        val spec = PiperVoiceCatalog.findSpec(voiceId)
        if (spec == null) {
            onError?.invoke("Voice '$voiceId' is not a downloadable Piper voice.")
            return
        }

        currentModelPaths(spec.id)?.let { existing ->
            updateVoiceState(spec.id, PiperVoiceDownloadState.Ready(existing))
            onComplete?.invoke(existing)
            return
        }

        if (activeJobs[spec.id]?.isActive == true) {
            return
        }

        val job = scope.launch {
            val stagingDir = File(baseDir, ".staging_${spec.id}")
            val cacheArchive = File(cacheRootDir, "piper_${spec.id}.tar.bz2")
            try {
                baseDir.mkdirs()
                cacheRootDir.mkdirs()
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                if (cacheArchive.exists()) cacheArchive.delete()
                stagingDir.mkdirs()

                updateVoiceState(
                    spec.id,
                    PiperVoiceDownloadState.Downloading(0L, spec.estimatedSizeMb * 1024L * 1024L)
                )

                val finalPaths: PiperModelPaths = when (spec.archiveType) {
                    PiperArchiveType.TAR_BZ2 -> {
                        downloadFileWithProgress(
                            url = spec.modelUrl,
                            targetFile = cacheArchive,
                            voiceId = spec.id,
                            baseDownloadedBytes = 0L,
                            expectedTotalHint = spec.estimatedSizeMb * 1024L * 1024L
                        )
                        if (!isActive) throw CancellationException("Download cancelled")

                        updateVoiceState(spec.id, PiperVoiceDownloadState.Preparing("Extracting voice model..."))
                        extractTarBz2(cacheArchive, stagingDir) { entries ->
                            if (entries % 25 == 0) {
                                updateVoiceState(
                                    spec.id,
                                    PiperVoiceDownloadState.Preparing("Preparing files ($entries)...")
                                )
                            }
                        }

                        val extractedDir = locateExtractedRoot(stagingDir)
                            ?: throw IllegalStateException("Extracted ${spec.displayName} archive is incomplete.")

                        val onnxFile = findLargestOnnx(extractedDir)
                            ?: throw IllegalStateException("Missing ONNX model inside ${spec.displayName} archive.")
                        val tokensFile = File(extractedDir, "tokens.txt")
                        if (!tokensFile.isFile || tokensFile.length() == 0L) {
                            throw IllegalStateException("Missing tokens.txt inside ${spec.displayName} archive.")
                        }

                        val meta = PiperOnnxMetadata(
                            sampleRateHz = spec.defaultSampleRateHz,
                            numSpeakers = spec.defaultNumSpeakers,
                            espeakVoice = spec.defaultEspeakVoice,
                            noiseScale = spec.defaultNoiseScale,
                            lengthScale = spec.defaultLengthScale,
                            noiseScaleW = spec.defaultNoiseScaleW
                        )
                        OnnxMetadataPatcher.ensurePiperMetadata(
                            onnxFile = onnxFile,
                            metadata = meta,
                            languageDisplay = "English"
                        )
                        writeMetaFile(File(extractedDir, META_FILE_NAME), meta)

                        // Cache shared espeak-ng-data from official archive if we don't have one yet
                        val bundledEspeak = File(extractedDir, ESPEAK_DATA_FOLDER_NAME)
                        if (isValidEspeakDataDir(bundledEspeak) && !isValidEspeakDataDir(sharedEspeakDir)) {
                            espeakMutex.withLock {
                                if (!isValidEspeakDataDir(sharedEspeakDir)) {
                                    bundledEspeak.copyRecursively(sharedEspeakDir, overwrite = true)
                                }
                            }
                        } else if (!isValidEspeakDataDir(bundledEspeak)) {
                            ensureSharedEspeakData(spec.id)
                        }

                        promoteStagingToFinal(extractedDir, File(baseDir, spec.id))
                        resolveVoiceModelPaths(
                            voiceDir = File(baseDir, spec.id),
                            spec = spec,
                            fallbackEspeakDirs = candidateSharedEspeakDirs()
                        ) ?: throw IllegalStateException("Failed to verify ${spec.displayName} model directory.")
                    }

                    PiperArchiveType.ONNX_PAIR -> {
                        val configUrl = spec.configUrl
                            ?: throw IllegalStateException("Missing config URL for ${spec.displayName}.")

                        val espeakNeeded = findFirstValidEspeakDir(candidateSharedEspeakDirs()) == null
                        val espeakExtraBytes = if (espeakNeeded) 7_252_012L else 0L

                        val configFile = File(stagingDir, "model.onnx.json")
                        downloadFileSimple(configUrl, configFile)
                        val configJson = configFile.readText(Charsets.UTF_8)
                        val meta = PiperVoiceCatalog.extractConfigMetadata(configJson, spec)

                        updateVoiceState(spec.id, PiperVoiceDownloadState.Preparing("Generating phoneme tokens..."))
                        val tokensTxt = PiperVoiceCatalog.buildTokensTxtFromOnnxJson(configJson)
                        File(stagingDir, "tokens.txt").writeText(tokensTxt, Charsets.UTF_8)
                        writeMetaFile(File(stagingDir, META_FILE_NAME), meta)

                        val onnxTarget = File(stagingDir, "model.onnx")
                        downloadFileWithProgress(
                            url = spec.modelUrl,
                            targetFile = onnxTarget,
                            voiceId = spec.id,
                            baseDownloadedBytes = 0L,
                            expectedTotalHint = (spec.estimatedSizeMb * 1024L * 1024L) + espeakExtraBytes
                        )
                        if (!isActive) throw CancellationException("Download cancelled")

                        updateVoiceState(spec.id, PiperVoiceDownloadState.Preparing("Verifying ONNX metadata..."))
                        OnnxMetadataPatcher.ensurePiperMetadata(
                            onnxFile = onnxTarget,
                            metadata = meta,
                            languageDisplay = "English"
                        )

                        if (findFirstValidEspeakDir(candidateSharedEspeakDirs()) == null) {
                            ensureSharedEspeakData(spec.id)
                        }

                        promoteStagingToFinal(stagingDir, File(baseDir, spec.id))
                        resolveVoiceModelPaths(
                            voiceDir = File(baseDir, spec.id),
                            spec = spec,
                            fallbackEspeakDirs = candidateSharedEspeakDirs()
                        ) ?: throw IllegalStateException("Failed to verify ${spec.displayName} model directory.")
                    }
                }

                if (stagingDir.exists()) stagingDir.deleteRecursively()
                if (cacheArchive.exists()) cacheArchive.delete()

                updateVoiceState(spec.id, PiperVoiceDownloadState.Ready(finalPaths))
                onDownloadSuccessCallback?.invoke()
                onComplete?.invoke(finalPaths)
            } catch (_: CancellationException) {
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                if (cacheArchive.exists()) cacheArchive.delete()
                val restored = currentModelPaths(spec.id)
                updateVoiceState(
                    spec.id,
                    restored?.let { PiperVoiceDownloadState.Ready(it) }
                        ?: PiperVoiceDownloadState.NotDownloaded
                )
            } catch (e: Exception) {
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                if (cacheArchive.exists()) cacheArchive.delete()
                val msg = e.message ?: "Failed to download ${spec.displayName}."
                updateVoiceState(spec.id, PiperVoiceDownloadState.Error(msg))
                onError?.invoke(msg)
            } finally {
                activeCalls.remove(spec.id)
                activeJobs.remove(spec.id)
            }
        }

        activeJobs[spec.id] = job
    }

    fun cancelDownload(voiceId: String) {
        val canonical = PiperVoiceCatalog.canonicalVoiceId(voiceId) ?: voiceId
        try {
            activeCalls.remove(canonical)?.cancel()
        } catch (_: Exception) {
        }
        activeJobs.remove(canonical)?.cancel()
        val restored = currentModelPaths(canonical)
        updateVoiceState(
            canonical,
            restored?.let { PiperVoiceDownloadState.Ready(it) }
                ?: PiperVoiceDownloadState.NotDownloaded
        )
    }

    fun deleteVoice(voiceId: String) {
        val canonical = PiperVoiceCatalog.canonicalVoiceId(voiceId) ?: return
        cancelDownload(canonical)
        val dir = File(baseDir, canonical)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        updateVoiceState(canonical, PiperVoiceDownloadState.NotDownloaded)
    }

    fun installedSizeMegabytes(voiceId: String): Double {
        val paths = currentModelPaths(voiceId) ?: return 0.0
        val bytes = paths.rootDir.walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }
        return bytes / (1024.0 * 1024.0)
    }

    private fun updateVoiceState(voiceId: String, newState: PiperVoiceDownloadState) {
        _states.update { current ->
            current.toMutableMap().apply {
                put(voiceId, newState)
            }
        }
    }

    private fun candidateSharedEspeakDirs(): List<File> {
        val list = mutableListOf<File>()
        list.add(sharedEspeakDir)
        list.add(File(kokoroBaseDir, "${KokoroModelManager.MODEL_FOLDER_NAME}/$ESPEAK_DATA_FOLDER_NAME"))
        baseDir.listFiles()?.forEach { child ->
            if (child.isDirectory && !child.name.startsWith(".")) {
                list.add(File(child, ESPEAK_DATA_FOLDER_NAME))
            }
        }
        return list
    }

    private suspend fun ensureSharedEspeakData(forVoiceId: String) {
        espeakMutex.withLock {
            if (findFirstValidEspeakDir(candidateSharedEspeakDirs()) != null) {
                return
            }
            val tmpArchive = File(cacheRootDir, "piper_espeak_ng_data.tar.bz2")
            val tmpExtract = File(baseDir, ".staging_espeak")
            try {
                if (tmpArchive.exists()) tmpArchive.delete()
                if (tmpExtract.exists()) tmpExtract.deleteRecursively()
                tmpExtract.mkdirs()

                updateVoiceState(
                    forVoiceId,
                    PiperVoiceDownloadState.Preparing("Downloading shared phoneme data (~7 MB)...")
                )
                downloadFileWithProgress(
                    url = espeakArchiveUrl,
                    targetFile = tmpArchive,
                    voiceId = forVoiceId,
                    baseDownloadedBytes = 0L,
                    expectedTotalHint = 7_252_012L
                )
                updateVoiceState(
                    forVoiceId,
                    PiperVoiceDownloadState.Preparing("Extracting phoneme data...")
                )
                extractTarBz2(tmpArchive, tmpExtract) { }

                val extracted = if (isValidEspeakDataDir(File(tmpExtract, ESPEAK_DATA_FOLDER_NAME))) {
                    File(tmpExtract, ESPEAK_DATA_FOLDER_NAME)
                } else {
                    tmpExtract.walkTopDown()
                        .firstOrNull { it.isDirectory && it.name == ESPEAK_DATA_FOLDER_NAME && isValidEspeakDataDir(it) }
                        ?: throw IllegalStateException("Downloaded espeak-ng-data archive is invalid.")
                }

                if (sharedEspeakDir.exists()) sharedEspeakDir.deleteRecursively()
                if (!extracted.renameTo(sharedEspeakDir)) {
                    extracted.copyRecursively(sharedEspeakDir, overwrite = true)
                }
                if (!isValidEspeakDataDir(sharedEspeakDir)) {
                    throw IllegalStateException("Failed to verify shared espeak-ng-data.")
                }
            } finally {
                if (tmpArchive.exists()) tmpArchive.delete()
                if (tmpExtract.exists()) tmpExtract.deleteRecursively()
            }
        }
    }

    private fun downloadFileSimple(url: String, targetFile: File) {
        val request = Request.Builder().url(url).get().build()
        httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Config download failed with HTTP ${resp.code}.")
            }
            val body = resp.body ?: throw IllegalStateException("Empty config download response.")
            body.byteStream().use { input ->
                FileOutputStream(targetFile).use { output ->
                    input.copyTo(output)
                }
            }
        }
    }

    private fun downloadFileWithProgress(
        url: String,
        targetFile: File,
        voiceId: String,
        baseDownloadedBytes: Long,
        expectedTotalHint: Long
    ) {
        val request = Request.Builder().url(url).get().build()
        val call = httpClient.newCall(request)
        activeCalls[voiceId] = call
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Download failed with HTTP ${resp.code}.")
                }
                val body = resp.body ?: throw IllegalStateException("Empty download response.")
                val contentLength = body.contentLength()
                val totalBytes = if (contentLength > 0L) {
                    baseDownloadedBytes + contentLength
                } else {
                    expectedTotalHint
                }
                body.byteStream().use { input ->
                    FileOutputStream(targetFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var downloaded = baseDownloadedBytes
                        var lastEmitted = 0L
                        while (true) {
                            if (call.isCanceled()) throw CancellationException("Cancelled")
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastEmitted >= 160 * 1024 ||
                                (contentLength > 0L && downloaded >= totalBytes)
                            ) {
                                lastEmitted = downloaded
                                updateVoiceState(
                                    voiceId,
                                    PiperVoiceDownloadState.Downloading(downloaded, totalBytes)
                                )
                            }
                        }
                        output.flush()
                    }
                }
            }
        } finally {
            activeCalls.remove(voiceId, call)
        }
    }

    private fun extractTarBz2(
        archiveFile: File,
        targetDir: File,
        onProgress: (Int) -> Unit
    ) {
        val canonicalRoot = targetDir.canonicalPath
        var count = 0
        BufferedInputStream(FileInputStream(archiveFile), 32 * 1024).use { rawIn ->
            BZip2CompressorInputStream(rawIn).use { bzIn ->
                TarArchiveInputStream(bzIn).use { tarIn ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val entry = tarIn.nextEntry ?: break
                        val outFile = File(targetDir, entry.name)
                        val outCanonical = outFile.canonicalPath
                        if (!outCanonical.startsWith(canonicalRoot + File.separator) &&
                            outCanonical != canonicalRoot
                        ) {
                            throw SecurityException("Blocked unsafe tar entry: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { out ->
                                while (true) {
                                    val n = tarIn.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                        count++
                        onProgress(count)
                    }
                }
            }
        }
    }

    private fun locateExtractedRoot(stagingDir: File): File? {
        if (findLargestOnnx(stagingDir) != null) return stagingDir
        return stagingDir.listFiles()
            ?.firstOrNull { it.isDirectory && findLargestOnnx(it) != null }
    }

    private fun promoteStagingToFinal(sourceDir: File, finalDir: File) {
        if (finalDir.exists()) finalDir.deleteRecursively()
        finalDir.parentFile?.mkdirs()
        if (!sourceDir.renameTo(finalDir)) {
            sourceDir.copyRecursively(finalDir, overwrite = true)
            sourceDir.deleteRecursively()
        }
    }

    private fun writeMetaFile(metaFile: File, meta: PiperOnnxMetadata) {
        val json = JSONObject().apply {
            put("sample_rate", meta.sampleRateHz)
            put("n_speakers", meta.numSpeakers)
            put("espeak_voice", meta.espeakVoice)
            put("noise_scale", meta.noiseScale.toDouble())
            put("length_scale", meta.lengthScale.toDouble())
            put("noise_w", meta.noiseScaleW.toDouble())
        }
        metaFile.writeText(json.toString(), Charsets.UTF_8)
    }

    companion object {
        const val BASE_FOLDER_NAME = "piper_tts"
        const val ESPEAK_DATA_FOLDER_NAME = "espeak-ng-data"
        const val META_FILE_NAME = "piper_meta.json"

        @Volatile
        private var instance: PiperModelManager? = null

        fun getInstance(context: Context): PiperModelManager {
            return instance ?: synchronized(this) {
                val appContext = context.applicationContext
                instance ?: PiperModelManager(
                    filesRootDir = appContext.filesDir,
                    cacheRootDir = appContext.cacheDir,
                    kokoroBaseDir = File(appContext.filesDir, KokoroModelManager.BASE_FOLDER_NAME)
                ).also { instance = it }
            }
        }

        internal fun findLargestOnnx(dir: File): File? {
            if (!dir.exists() || !dir.isDirectory) return null
            return dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) && it.length() > 1024 * 1024L }
                ?.maxByOrNull { it.length() }
        }

        internal fun isValidEspeakDataDir(dir: File?): Boolean {
            if (dir == null || !dir.exists() || !dir.isDirectory) return false
            return File(dir, "phontab").isFile &&
                File(dir, "phonindex").isFile &&
                File(dir, "phondata").isFile &&
                File(dir, "intonations").isFile &&
                File(dir, "lang/gmw/en-GB-x-rp").isFile
        }

        internal fun findFirstValidEspeakDir(candidates: List<File>): File? {
            return candidates.firstOrNull { isValidEspeakDataDir(it) }
        }

        internal fun resolveVoiceModelPaths(
            voiceDir: File,
            spec: PiperVoiceSpec,
            fallbackEspeakDirs: List<File>
        ): PiperModelPaths? {
            if (!voiceDir.exists() || !voiceDir.isDirectory) return null
            val modelFile = findLargestOnnx(voiceDir) ?: return null
            val tokensFile = File(voiceDir, "tokens.txt").takeIf { it.isFile && it.length() > 0L }
                ?: return null
            val localEspeak = File(voiceDir, ESPEAK_DATA_FOLDER_NAME).takeIf { isValidEspeakDataDir(it) }
            val dataDir = localEspeak ?: findFirstValidEspeakDir(fallbackEspeakDirs) ?: return null

            val metaFile = File(voiceDir, META_FILE_NAME)
            var noiseScale = spec.defaultNoiseScale
            var lengthScale = spec.defaultLengthScale
            var noiseScaleW = spec.defaultNoiseScaleW
            var sampleRateHz = spec.defaultSampleRateHz
            var numSpeakers = spec.defaultNumSpeakers

            if (metaFile.isFile) {
                try {
                    val json = JSONObject(metaFile.readText(Charsets.UTF_8))
                    noiseScale = json.optDouble("noise_scale", noiseScale.toDouble()).toFloat()
                    lengthScale = json.optDouble("length_scale", lengthScale.toDouble()).toFloat()
                    noiseScaleW = json.optDouble("noise_w", noiseScaleW.toDouble()).toFloat()
                    sampleRateHz = json.optInt("sample_rate", sampleRateHz)
                    numSpeakers = json.optInt("n_speakers", numSpeakers)
                } catch (_: Exception) {
                }
            }

            return PiperModelPaths(
                voiceId = spec.id,
                rootDir = voiceDir,
                modelFile = modelFile,
                tokensFile = tokensFile,
                dataDir = dataDir,
                noiseScale = noiseScale,
                lengthScale = lengthScale,
                noiseScaleW = noiseScaleW,
                sampleRateHz = sampleRateHz,
                numSpeakers = numSpeakers
            )
        }

        private fun defaultDownloadClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
