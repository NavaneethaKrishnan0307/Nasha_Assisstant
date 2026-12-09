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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class KokoroModelPaths(
    val rootDir: File,
    val modelFile: File,
    val voicesFile: File,
    val tokensFile: File,
    val dataDir: File,
    val lexiconArg: String
)

sealed interface KokoroModelState {
    data object NotDownloaded : KokoroModelState
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : KokoroModelState {
        val progressFraction: Float
            get() = if (totalBytes > 0L) {
                (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
    }
    data class Extracting(val extractedEntries: Int) : KokoroModelState
    data class Ready(val paths: KokoroModelPaths) : KokoroModelState
    data class Error(val message: String) : KokoroModelState
}

/**
 * Downloads, extracts, and verifies the offline quantized Kokoro-82M ONNX pack
 * (`kokoro-int8-multi-lang-v1_0`) into app-private storage (`filesDir/kokoro_tts`).
 */
class KokoroModelManager private constructor(
    context: Context,
    private val httpClient: OkHttpClient = defaultDownloadClient()
) {
    private val appContext = context.applicationContext
    private val baseDir = File(appContext.filesDir, BASE_FOLDER_NAME)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<KokoroModelState>(KokoroModelState.NotDownloaded)
    val state: StateFlow<KokoroModelState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeCall: Call? = null

    init {
        refreshState()
    }

    fun currentModelPaths(): KokoroModelPaths? {
        return resolveModelPaths(baseDir)
    }

    fun refreshState() {
        val paths = resolveModelPaths(baseDir)
        if (paths != null) {
            _state.value = KokoroModelState.Ready(paths)
        } else if (_state.value !is KokoroModelState.Downloading &&
            _state.value !is KokoroModelState.Extracting
        ) {
            _state.value = KokoroModelState.NotDownloaded
        }
    }

    fun startDownload(
        modelArchiveUrl: String = DEFAULT_KOKORO_ARCHIVE_URL,
        onComplete: (() -> Unit)? = null
    ) {
        if (activeJob?.isActive == true) return
        resolveModelPaths(baseDir)?.let { existing ->
            _state.value = KokoroModelState.Ready(existing)
            onComplete?.invoke()
            return
        }

        activeJob = scope.launch {
            val archiveFile = File(appContext.cacheDir, "kokoro-tts-download.tar.bz2")
            val stagingDir = File(baseDir, ".staging_kokoro")
            try {
                baseDir.mkdirs()
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                if (archiveFile.exists()) archiveFile.delete()

                _state.value = KokoroModelState.Downloading(0L, 0L)

                val request = Request.Builder()
                    .url(modelArchiveUrl)
                    .get()
                    .build()
                val call = httpClient.newCall(request)
                activeCall = call

                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Download failed with HTTP ${resp.code}.")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty download response.")
                    val totalBytes = body.contentLength()
                    body.byteStream().use { input ->
                        FileOutputStream(archiveFile).use { output ->
                            val buffer = ByteArray(16 * 1024)
                            var downloaded = 0L
                            var lastEmitted = 0L
                            while (isActive) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                if (downloaded - lastEmitted >= 192 * 1024 || downloaded == totalBytes) {
                                    lastEmitted = downloaded
                                    _state.value = KokoroModelState.Downloading(downloaded, totalBytes)
                                }
                            }
                        }
                    }
                }

                if (!isActive) throw CancellationException("Download cancelled")

                _state.value = KokoroModelState.Extracting(0)
                stagingDir.mkdirs()
                val stagingCanonical = stagingDir.canonicalPath
                var count = 0

                BufferedInputStream(FileInputStream(archiveFile), 32 * 1024).use { rawIn ->
                    BZip2CompressorInputStream(rawIn).use { bzIn ->
                        TarArchiveInputStream(bzIn).use { tarIn ->
                            val buf = ByteArray(16 * 1024)
                            while (isActive) {
                                val entry = tarIn.nextEntry ?: break
                                val outFile = File(stagingDir, entry.name)
                                val outCanonical = outFile.canonicalPath
                                if (!outCanonical.startsWith(stagingCanonical + File.separator) &&
                                    outCanonical != stagingCanonical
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
                                if (count % 25 == 0) {
                                    _state.value = KokoroModelState.Extracting(count)
                                }
                            }
                        }
                    }
                }

                if (!isActive) throw CancellationException("Extraction cancelled")

                val verified = resolveModelPaths(stagingDir)
                    ?: throw IllegalStateException("Extracted archive is missing required Kokoro ONNX files.")

                val finalDir = File(baseDir, MODEL_FOLDER_NAME)
                if (finalDir.exists()) finalDir.deleteRecursively()
                if (!verified.rootDir.renameTo(finalDir)) {
                    verified.rootDir.copyRecursively(finalDir, overwrite = true)
                    verified.rootDir.deleteRecursively()
                }
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                if (archiveFile.exists()) archiveFile.delete()

                val finalPaths = resolveModelPaths(baseDir)
                    ?: throw IllegalStateException("Could not verify final Kokoro installation directory.")

                _state.value = KokoroModelState.Ready(finalPaths)
                onComplete?.invoke()
            } catch (_: CancellationException) {
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                if (archiveFile.exists()) archiveFile.delete()
                refreshState()
            } catch (e: Exception) {
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                if (archiveFile.exists()) archiveFile.delete()
                _state.value = KokoroModelState.Error(
                    e.message ?: "Failed to download offline Kokoro voice pack."
                )
            } finally {
                activeCall = null
            }
        }
    }

    fun cancelDownload() {
        try {
            activeCall?.cancel()
        } catch (_: Exception) {
        }
        activeCall = null
        activeJob?.cancel()
        activeJob = null
        refreshState()
    }

    fun deleteModel() {
        cancelDownload()
        if (baseDir.exists()) {
            baseDir.deleteRecursively()
        }
        _state.value = KokoroModelState.NotDownloaded
    }

    fun installedSizeMegabytes(): Double {
        val paths = currentModelPaths() ?: return 0.0
        val bytes = paths.rootDir.walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }
        return bytes / (1024.0 * 1024.0)
    }

    companion object {
        const val BASE_FOLDER_NAME = "kokoro_tts"
        const val MODEL_FOLDER_NAME = "kokoro-int8-multi-lang-v1_0"
        const val DEFAULT_KOKORO_ARCHIVE_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-multi-lang-v1_0.tar.bz2"

        @Volatile
        private var instance: KokoroModelManager? = null

        fun getInstance(context: Context): KokoroModelManager {
            return instance ?: synchronized(this) {
                instance ?: KokoroModelManager(context.applicationContext).also { instance = it }
            }
        }

        internal fun resolveModelPaths(searchRoot: File): KokoroModelPaths? {
            if (!searchRoot.exists() || !searchRoot.isDirectory) return null
            val candidates = buildList {
                add(searchRoot)
                add(File(searchRoot, MODEL_FOLDER_NAME))
                searchRoot.listFiles()
                    ?.filter { it.isDirectory && !it.name.startsWith(".") }
                    ?.forEach { add(it) }
            }
            for (dir in candidates) {
                if (!dir.exists() || !dir.isDirectory) continue
                val modelFile = listOf("model.int8.onnx", "model.onnx")
                    .map { File(dir, it) }
                    .firstOrNull { it.isFile && it.length() > 1024 * 1024L }
                    ?: continue
                val voicesFile = File(dir, "voices.bin").takeIf { it.isFile && it.length() > 1024L }
                    ?: continue
                val tokensFile = File(dir, "tokens.txt").takeIf { it.isFile && it.length() > 0L }
                    ?: continue
                val dataDir = File(dir, "espeak-ng-data").takeIf { it.isDirectory }
                    ?: continue

                val lexicons = listOf("lexicon-us-en.txt", "lexicon-gb-en.txt", "lexicon-zh.txt")
                    .map { File(dir, it) }
                    .filter { it.isFile && it.length() > 0L }
                    .joinToString(",") { it.absolutePath }

                return KokoroModelPaths(
                    rootDir = dir,
                    modelFile = modelFile,
                    voicesFile = voicesFile,
                    tokensFile = tokensFile,
                    dataDir = dataDir,
                    lexiconArg = lexicons
                )
            }
            return null
        }

        private fun defaultDownloadClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
