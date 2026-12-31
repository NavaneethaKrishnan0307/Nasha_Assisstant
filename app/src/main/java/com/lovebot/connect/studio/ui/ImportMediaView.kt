package com.lovebot.connect.studio.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.service.NashaRelayService
import com.lovebot.connect.studio.engine.GifDecoder
import com.lovebot.connect.studio.engine.GifFrame
import com.lovebot.connect.studio.engine.ImportMatrixStyle
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.engine.ScaleFitMode
import com.lovebot.connect.studio.engine.TransferProtocol
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.DisplayConfig
import com.lovebot.connect.studio.model.StudioPixelFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

enum class DetectedMediaType {
    NONE, IMAGE, GIF, VIDEO
}

private const val ESP32_SAFE_PSRAM_BYTES = 5L * 1024L * 1024L

private fun formatDurationMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val hrs = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hrs > 0L) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", mins, secs)
    }
}

private fun formatDurationWithTenths(ms: Long): String {
    val clamped = ms.coerceAtLeast(0L)
    val tenths = (clamped % 1000L) / 100L
    return "${formatDurationMs(clamped)}.$tenths"
}

/**
 * Opens MediaMetadataRetriever directly against the content URI (zero-copy — instant even on
 * 20+ minute videos). Falls back to a single temporary file only if the provider blocks FD access.
 */
private fun openRetrieverZeroCopy(context: Context, uri: Uri): Pair<MediaMetadataRetriever, File?> {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(context, uri)
        retriever to null
    } catch (_: Exception) {
        val temp = File.createTempFile("lb_vid_", ".mp4", context.cacheDir)
        context.contentResolver.openInputStream(uri)?.use { inp ->
            temp.outputStream().use { out -> inp.copyTo(out) }
        } ?: throw IllegalStateException("Could not open video stream")
        retriever.setDataSource(temp.absolutePath)
        retriever to temp
    }
}

private fun extractScaledFrame(
    retriever: MediaMetadataRetriever,
    timeUs: Long,
    option: Int,
    targetW: Int,
    targetH: Int
): Bitmap? {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
        // Ask Android decoder for ~2x target size to stay crisp while avoiding 1080p/4K allocations.
        val decodeW = (targetW * 2).coerceIn(64, 640)
        val decodeH = (targetH * 2).coerceIn(64, 480)
        try {
            retriever.getScaledFrameAtTime(timeUs, option, decodeW, decodeH)
        } catch (_: Exception) {
            retriever.getFrameAtTime(timeUs, option)
        }
    } else {
        retriever.getFrameAtTime(timeUs, option)
    }
}

@Composable
fun ImportMediaView(
    config: DisplayConfig,
    onImportComplete: (List<AnimationFrame>) -> Unit,
    modifier: Modifier = Modifier,
    isDarkMode: Boolean = true,
    onImportNamed: ((String, List<AnimationFrame>) -> Unit)? = null,
    onImportNamedWithSize: ((String, List<AnimationFrame>, Int, Int) -> Unit)? = null
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val primaryPurple = Color(0xFF6745A5)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)

    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var selectedName by remember { mutableStateOf("") }
    var mediaType by remember { mutableStateOf(DetectedMediaType.NONE) }
    var rawSourceBitmap by remember { mutableStateOf<Bitmap?>(null) }

    // Target output resolution (user can enlarge directly to 320×240 without leaving Import)
    var outWidth by remember(config.width) { mutableIntStateOf(config.width) }
    var outHeight by remember(config.height) { mutableIntStateOf(config.height) }

    // Multi-frame GIF state
    var loadedGifFrames by remember { mutableStateOf<List<GifFrame>>(emptyList()) }
    var currentFrameIndex by remember { mutableIntStateOf(0) }
    var isPreviewPlaying by remember { mutableStateOf(false) }

    // Video metadata & long-video controls
    var videoDurationMs by remember { mutableLongStateOf(0L) }
    var useClipRange by remember { mutableStateOf(true) }
    var clipStartMs by remember { mutableLongStateOf(0L) }
    var clipEndMs by remember { mutableLongStateOf(10_000L) }
    var fastKeyframeSeek by remember { mutableStateOf(true) }

    // Conversion adjustments & Matrix Style
    var matrixStyle by remember { mutableStateOf(ImportMatrixStyle.CYBER_CYAN) }
    var invertColors by remember { mutableStateOf(false) }
    var matrixThreshold by remember { mutableFloatStateOf(128f) }
    var brightness by remember { mutableFloatStateOf(0f) }      // -100 to 100
    var contrast by remember { mutableFloatStateOf(1.0f) }       // 0.5 to 2.0
    var saturation by remember { mutableFloatStateOf(1.0f) }     // 0.0 to 2.0
    var mediaZoom by remember { mutableFloatStateOf(1.0f) }      // 0.5 to 3.0 (enlarge GIF/media!)
    var enableDithering by remember { mutableStateOf(true) }
    var fitMode by remember { mutableStateOf(ScaleFitMode.FIT_CENTER) }
    var maxFrames by remember { mutableIntStateOf(24) }
    var targetFps by remember { mutableIntStateOf(config.fps) }

    // Progress & cancellation
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var isProcessing by remember { mutableStateOf(false) }
    var progressVal by remember { mutableFloatStateOf(0f) }
    var progressStatus by remember { mutableStateOf("") }

    // Live Video Streamer state (streams ANY 23-min or 3-hr MP4 frame-by-frame — zero ESP32 PSRAM limit!)
    val prefs = remember { context.getSharedPreferences("lovebot_prefs", Context.MODE_PRIVATE) }
    val relayState by NashaRelayService.uiState.collectAsState()
    val defaultStreamIp = relayState.telemetry.ip.takeIf { it.isNotBlank() && it != "0.0.0.0" }
        ?: prefs.getString("esp_ip_address", "192.168.4.1")
        ?: "192.168.4.1"
    var streamEspIp by remember { mutableStateOf(defaultStreamIp) }
    var userEditedStreamIp by remember { mutableStateOf(false) }
    LaunchedEffect(relayState.telemetry.ip) {
        val live = relayState.telemetry.ip.takeIf { it.isNotBlank() && it != "0.0.0.0" }
        if (!userEditedStreamIp && !live.isNullOrBlank()) streamEspIp = live
    }
    var isLiveStreaming by remember { mutableStateOf(false) }
    var isLivePaused by remember { mutableStateOf(false) }
    var liveStreamFps by remember { mutableIntStateOf(8) }
    var liveJpegQuality by remember { mutableIntStateOf(65) }
    var livePosMs by remember { mutableLongStateOf(0L) }
    var liveStatusText by remember { mutableStateOf("") }
    var liveStreamJob by remember { mutableStateOf<Job?>(null) }
    val latestLivePosMs by rememberUpdatedState(livePosMs)
    val latestLivePaused by rememberUpdatedState(isLivePaused)
    val latestLiveFps by rememberUpdatedState(liveStreamFps)
    val latestLiveQuality by rememberUpdatedState(liveJpegQuality)

    fun stopLiveVideoStream() {
        val ipSnap = streamEspIp
        liveStreamJob?.cancel(CancellationException("User stopped stream"))
        liveStreamJob = null
        isLiveStreaming = false
        isLivePaused = false
        liveStatusText = "Stream stopped"
        coroutineScope.launch(Dispatchers.IO) {
            TransferProtocol.stopVideoStream(ipSnap)
        }
    }

    fun startLiveVideoStream() {
        val uri = selectedUri ?: return
        val ipSnap = streamEspIp.trim()
        if (ipSnap.isBlank()) {
            Toast.makeText(context, "Enter ESP32-S3 IP address first", Toast.LENGTH_SHORT).show()
            return
        }
        liveStreamJob?.cancel()
        isLiveStreaming = true
        isLivePaused = false
        liveStatusText = "Opening video stream..."
        val startFrom = if (livePosMs >= videoDurationMs - 500L) 0L else livePosMs
        livePosMs = startFrom
        val wSnap = outWidth
        val hSnap = outHeight
        val zoomSnap = mediaZoom
        val fitSnap = fitMode
        val briSnap = brightness
        val conSnap = contrast
        val satSnap = saturation
        val styleSnap = matrixStyle
        val thrSnap = matrixThreshold.toInt()
        val invSnap = invertColors
        val dithSnap = enableDithering

        liveStreamJob = coroutineScope.launch(Dispatchers.IO) {
            var retriever: MediaMetadataRetriever? = null
            var tempFile: File? = null
            val baos = ByteArrayOutputStream(24 * 1024)
            try {
                val opened = openRetrieverZeroCopy(context, uri)
                retriever = opened.first
                tempFile = opened.second
                val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                val fullDurMs = (durStr?.toLongOrNull() ?: videoDurationMs).coerceAtLeast(1000L)
                var curMs = startFrom
                var sentCount = 0L

                while (curMs < fullDurMs) {
                    ensureActive()
                    if (latestLivePaused) {
                        delay(80L)
                        curMs = latestLivePosMs
                        continue
                    }
                    // Allow user seek bar jumps cleanly
                    if (kotlin.math.abs(latestLivePosMs - curMs) > 1500L) {
                        curMs = latestLivePosMs.coerceIn(0L, fullDurMs - 100L)
                    }

                    val tickStart = System.currentTimeMillis()
                    val bmp = extractScaledFrame(
                        retriever = retriever,
                        timeUs = curMs * 1000L,
                        option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        targetW = wSnap,
                        targetH = hSnap
                    )
                    if (bmp != null) {
                        val adjusted = Rgb565Engine.processBitmapFrame(
                            source = bmp,
                            targetWidth = wSnap,
                            targetHeight = hSnap,
                            fitMode = fitSnap,
                            brightness = briSnap,
                            contrast = conSnap,
                            saturation = satSnap,
                            zoomScale = zoomSnap
                        )
                        if (bmp !== rawSourceBitmap && !bmp.isRecycled) bmp.recycle()

                        val finalBmp = if (styleSnap == ImportMatrixStyle.FULL_COLOR && !dithSnap) {
                            adjusted
                        } else {
                            val rawPx = Rgb565Engine.bitmapToPixels(adjusted)
                            if (!adjusted.isRecycled) adjusted.recycle()
                            val styled = Rgb565Engine.applyMatrixPalette(
                                rawPx, wSnap, hSnap, styleSnap, thrSnap, invSnap, dithSnap
                            )
                            Rgb565Engine.pixelsToBitmap(styled, wSnap, hSnap)
                        }

                        baos.reset()
                        finalBmp.compress(Bitmap.CompressFormat.JPEG, latestLiveQuality.coerceIn(35, 90), baos)
                        val jpegBytes = baos.toByteArray()
                        if (!finalBmp.isRecycled) finalBmp.recycle()

                        val sendRes = TransferProtocol.sendVideoFrame(ipSnap, jpegBytes)
                        if (sendRes.isFailure) {
                            val err = sendRes.exceptionOrNull()?.message ?: "ESP32 unreachable"
                            withContext(Dispatchers.Main) {
                                liveStatusText = "Stream error: $err"
                                isLiveStreaming = false
                            }
                            break
                        }
                        sentCount++
                        val elapsed = (System.currentTimeMillis() - tickStart).coerceAtLeast(1L)
                        val fpsShown = String.format(Locale.ROOT, "%.1f", 1000f / elapsed.toFloat())
                        val kbShown = jpegBytes.size / 1024
                        val posSnap = curMs
                        withContext(Dispatchers.Main) {
                            livePosMs = posSnap
                            liveStatusText = "Live ${formatDurationMs(posSnap)} / ${formatDurationMs(fullDurMs)} · ${fpsShown} FPS · ${kbShown} KB/frame"
                        }
                    }

                    val targetStepMs = (1000L / latestLiveFps.coerceIn(1, 15))
                    val spent = System.currentTimeMillis() - tickStart
                    val waitMs = (targetStepMs - spent).coerceAtLeast(0L)
                    if (waitMs > 0L) delay(waitMs)
                    curMs += targetStepMs
                }
                withContext(Dispatchers.Main) {
                    if (isLiveStreaming) {
                        isLiveStreaming = false
                        liveStatusText = "Finished streaming (${formatDurationMs(fullDurMs)})"
                    }
                }
            } catch (_: CancellationException) {
                // Clean exit handled by stopLiveVideoStream
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isLiveStreaming = false
                    liveStatusText = "Stream failed: ${e.message}"
                }
            } finally {
                try { retriever?.release() } catch (_: Exception) {}
                try { tempFile?.delete() } catch (_: Exception) {}
                TransferProtocol.stopVideoStream(ipSnap)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeJob?.cancel(CancellationException("Left import tab"))
            if (isLiveStreaming) {
                val ipSnap = streamEspIp
                liveStreamJob?.cancel(CancellationException("Left import tab"))
                coroutineScope.launch(Dispatchers.IO) { TransferProtocol.stopVideoStream(ipSnap) }
            }
        }
    }

    // Animate preview when GIF is playing
    LaunchedEffect(isPreviewPlaying, loadedGifFrames) {
        if (isPreviewPlaying && loadedGifFrames.size > 1) {
            while (true) {
                val currentFrame = loadedGifFrames[currentFrameIndex % loadedGifFrames.size]
                val delayTime = currentFrame.durationMs.coerceIn(20, 1000).toLong()
                delay(delayTime)
                currentFrameIndex = (currentFrameIndex + 1) % loadedGifFrames.size
                rawSourceBitmap = loadedGifFrames[currentFrameIndex].bitmap
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            activeJob?.cancel()
            selectedUri = uri
            isPreviewPlaying = false
            loadedGifFrames = emptyList()
            currentFrameIndex = 0
            mediaZoom = 1.0f

            var displayName = "imported_media"
            try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx != -1 && cursor.moveToFirst()) displayName = cursor.getString(idx)
                }
            } catch (_: Exception) {}
            selectedName = displayName

            val mime = context.contentResolver.getType(uri)?.lowercase(Locale.ROOT) ?: ""
            val nameLow = displayName.lowercase(Locale.ROOT)

            val isVid = mime.startsWith("video/") || nameLow.endsWith(".mp4") ||
                nameLow.endsWith(".webm") || nameLow.endsWith(".mov") ||
                nameLow.endsWith(".mkv") || nameLow.endsWith(".3gp")
            val isGif = mime == "image/gif" || nameLow.endsWith(".gif")

            coroutineScope.launch(Dispatchers.IO) {
                try {
                    if (isVid) {
                        var retriever: MediaMetadataRetriever? = null
                        var tempFile: File? = null
                        try {
                            val opened = openRetrieverZeroCopy(context, uri)
                            retriever = opened.first
                            tempFile = opened.second
                            val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            val dur = (durStr?.toLongOrNull() ?: 2000L).coerceAtLeast(500L)
                            val frame = extractScaledFrame(
                                retriever = retriever,
                                timeUs = 0L,
                                option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                targetW = outWidth,
                                targetH = outHeight
                            )
                            withContext(Dispatchers.Main) {
                                mediaType = DetectedMediaType.VIDEO
                                videoDurationMs = dur
                                rawSourceBitmap = frame
                                maxFrames = 24
                                // Default to first 10s clip on longer videos so extracted frames are smooth motion
                                useClipRange = dur > 30_000L
                                clipStartMs = 0L
                                clipEndMs = minOf(dur, 10_000L)
                                fastKeyframeSeek = dur > 60_000L
                            }
                        } finally {
                            try { retriever?.release() } catch (_: Exception) {}
                            try { tempFile?.delete() } catch (_: Exception) {}
                        }
                    } else if (isGif) {
                        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                        val decodedFrames = GifDecoder.decode(bytes)

                        withContext(Dispatchers.Main) {
                            if (decodedFrames.isNotEmpty()) {
                                mediaType = DetectedMediaType.GIF
                                loadedGifFrames = decodedFrames
                                currentFrameIndex = 0
                                rawSourceBitmap = decodedFrames[0].bitmap
                                maxFrames = decodedFrames.size.coerceIn(1, 120)
                                isPreviewPlaying = true
                            } else {
                                mediaType = DetectedMediaType.IMAGE
                                rawSourceBitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            }
                        }
                    } else {
                        context.contentResolver.openInputStream(uri)?.use { str ->
                            val bmp = BitmapFactory.decodeStream(str)
                            withContext(Dispatchers.Main) {
                                mediaType = DetectedMediaType.IMAGE
                                rawSourceBitmap = bmp
                                loadedGifFrames = emptyList()
                            }
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, "Failed to load media: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    // Processed Live Preview Bitmap
    val processedPreviewBitmap = remember(
        rawSourceBitmap, brightness, contrast, saturation, fitMode,
        enableDithering, matrixStyle, invertColors, matrixThreshold,
        mediaZoom, outWidth, outHeight
    ) {
        val src = rawSourceBitmap
        if (src != null && !src.isRecycled && outWidth > 0 && outHeight > 0) {
            val adjusted = Rgb565Engine.processBitmapFrame(
                source = src,
                targetWidth = outWidth,
                targetHeight = outHeight,
                fitMode = fitMode,
                brightness = brightness,
                contrast = contrast,
                saturation = saturation,
                zoomScale = mediaZoom
            )
            val pixels = Rgb565Engine.bitmapToPixels(adjusted)
            if (!adjusted.isRecycled) adjusted.recycle()
            val styledPixels = Rgb565Engine.applyMatrixPalette(
                pixels = pixels,
                width = outWidth,
                height = outHeight,
                style = matrixStyle,
                threshold = matrixThreshold.toInt(),
                invert = invertColors,
                dither = enableDithering
            )
            val quantized = Rgb565Engine.quantizePixelsToRgb565(
                styledPixels,
                enableDithering && matrixStyle == ImportMatrixStyle.FULL_COLOR,
                outWidth,
                outHeight
            )
            Rgb565Engine.pixelsToBitmap(quantized, outWidth, outHeight)
        } else null
    }

    // Estimated ESP32 PSRAM footprint for the selected frame count + output size
    val isMonoTarget = config.effectivePixelFormat == StudioPixelFormat.MONOCHROME
    val estFrameBytes = if (isMonoTarget) {
        ((outWidth + 7) / 8) * outHeight
    } else {
        outWidth * outHeight * 2
    }
    val estFrameCount = when (mediaType) {
        DetectedMediaType.GIF -> loadedGifFrames.size.coerceAtMost(maxFrames).coerceAtLeast(1)
        DetectedMediaType.VIDEO -> maxFrames.coerceIn(2, 120)
        else -> 1
    }
    val estTotalBytes = estFrameBytes.toLong() * estFrameCount
    val exceedsPsramCap = estTotalBytes > ESP32_SAFE_PSRAM_BYTES

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            // Header
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CloudUpload, contentDescription = null, tint = primaryPurple)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(
                        text = "Media Import & Frame Extractor",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Text(
                        text = "GIF, MP4, WebM, MOV, PNG, JPG → ${outWidth}×${outHeight} Frames",
                        fontSize = 11.sp,
                        color = textColor.copy(alpha = 0.7f)
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // Choose file button
            OutlinedButton(
                onClick = { filePicker.launch("*/*") },
                enabled = !isProcessing,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, primaryPurple)
            ) {
                Icon(Icons.Filled.FolderOpen, contentDescription = null, tint = primaryPurple)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (selectedName.isNotBlank()) "Loaded: $selectedName" else "Choose Media File (GIF / Video / Image)",
                    fontWeight = FontWeight.Bold,
                    color = primaryPurple,
                    maxLines = 1
                )
            }

            // Media Info Tag
            if (mediaType != DetectedMediaType.NONE) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (isDarkMode) Color(0xFF322547) else Color(0xFFEDE3FD),
                            RoundedCornerShape(8.dp)
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val infoText = when (mediaType) {
                        DetectedMediaType.GIF -> "🎞 GIF: ${loadedGifFrames.size} frames decoded"
                        DetectedMediaType.VIDEO -> "📹 Video: ${formatDurationMs(videoDurationMs)} (zero-copy)"
                        DetectedMediaType.IMAGE -> "🖼 Static Image: 1 frame"
                        else -> ""
                    }
                    Text(infoText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = primaryPurple)

                    if (mediaType == DetectedMediaType.GIF && loadedGifFrames.size > 1) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { isPreviewPlaying = !isPreviewPlaying },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = if (isPreviewPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                    contentDescription = null,
                                    tint = primaryPurple,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Text(
                                "${currentFrameIndex + 1}/${loadedGifFrames.size}",
                                fontSize = 11.sp,
                                color = textColor
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Preview Box
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp)
                    .background(Color(0xFF0F0B18), RoundedCornerShape(14.dp))
                    .border(1.dp, borderColor, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) {
                if (processedPreviewBitmap != null) {
                    Image(
                        bitmap = processedPreviewBitmap.asImageBitmap(),
                        contentDescription = "Import Preview",
                        modifier = Modifier.fillMaxHeight(0.92f)
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Filled.ImageSearch, contentDescription = null, tint = Color.Gray, modifier = Modifier.size(36.dp))
                        Spacer(Modifier.height(4.dp))
                        Text("No media loaded", fontSize = 12.sp, color = Color.Gray)
                    }
                }
            }

            // Scrub slider for multi-frame GIF preview
            if (mediaType == DetectedMediaType.GIF && loadedGifFrames.size > 1) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Frame:", fontSize = 11.sp, color = textColor)
                    Spacer(Modifier.width(8.dp))
                    Slider(
                        value = currentFrameIndex.toFloat(),
                        onValueChange = {
                            isPreviewPlaying = false
                            currentFrameIndex = it.toInt().coerceIn(0, loadedGifFrames.size - 1)
                            rawSourceBitmap = loadedGifFrames[currentFrameIndex].bitmap
                        },
                        valueRange = 0f..(loadedGifFrames.size - 1).toFloat(),
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(thumbColor = primaryPurple, activeTrackColor = primaryPurple)
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // Output Resolution Presets (so users can enlarge GIF/video directly to 320×240)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Output Size:", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = textColor)
                Text(
                    text = "${outWidth}×${outHeight}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryPurple
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val resPresets = listOf(120 to 60, 160 to 128, 240 to 240, 320 to 240)
                resPresets.forEach { (pw, ph) ->
                    val isSel = outWidth == pw && outHeight == ph
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                        border = if (isSel) null else BorderStroke(1.dp, borderColor),
                        modifier = Modifier.clickable(enabled = !isProcessing) {
                            outWidth = pw
                            outHeight = ph
                        }
                    ) {
                        Text(
                            text = "${pw}×${ph}",
                            fontSize = 11.sp,
                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSel) Color.White else textColor,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Media / GIF Zoom (Scale) Slider: 50% -> 300%
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Media / GIF Scale (${(mediaZoom * 100).toInt()}%)",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )
                if (mediaZoom != 1.0f) {
                    Text(
                        text = "Reset 100%",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = primaryPurple,
                        modifier = Modifier.clickable { mediaZoom = 1.0f }
                    )
                }
            }
            Slider(
                value = mediaZoom,
                onValueChange = { mediaZoom = it },
                valueRange = 0.5f..3.0f,
                colors = SliderDefaults.colors(thumbColor = primaryPurple, activeTrackColor = primaryPurple)
            )

            // Video Trim & Fast Seek Controls (handles 2–3 min and 23+ min videos cleanly)
            if (mediaType == DetectedMediaType.VIDEO && videoDurationMs > 0L) {
                Spacer(Modifier.height(6.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (isDarkMode) Color(0xFF1A1326) else Color(0xFFF3ECFF),
                            RoundedCornerShape(12.dp)
                        )
                        .border(1.dp, borderColor, RoundedCornerShape(12.dp))
                        .padding(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Video Clip Range",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = primaryPurple
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(true to "Selected Clip", false to "Full Video").forEach { (clipMode, lbl) ->
                                val isSel = useClipRange == clipMode
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = if (isSel) primaryPurple else Color.Transparent,
                                    border = BorderStroke(1.dp, if (isSel) primaryPurple else borderColor),
                                    modifier = Modifier.clickable { useClipRange = clipMode }
                                ) {
                                    Text(
                                        text = lbl,
                                        fontSize = 10.sp,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isSel) Color.White else textColor,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    if (useClipRange) {
                        Spacer(Modifier.height(6.dp))
                        val safeEnd = clipEndMs.coerceIn(clipStartMs + 500L, videoDurationMs)
                        Text(
                            text = "${formatDurationMs(clipStartMs)} → ${formatDurationMs(safeEnd)}  (${String.format(Locale.ROOT, "%.1f", (safeEnd - clipStartMs) / 1000f)}s)",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor
                        )
                        RangeSlider(
                            value = clipStartMs.toFloat()..safeEnd.toFloat(),
                            onValueChange = { range ->
                                val s = range.start.toLong().coerceIn(0L, (videoDurationMs - 500L).coerceAtLeast(0L))
                                val e = range.endInclusive.toLong().coerceIn(s + 500L, videoDurationMs)
                                clipStartMs = s
                                clipEndMs = e
                            },
                            valueRange = 0f..videoDurationMs.toFloat().coerceAtLeast(1000f),
                            colors = SliderDefaults.colors(
                                thumbColor = primaryPurple,
                                activeTrackColor = primaryPurple
                            )
                        )
                    } else {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Full duration: 00:00 → ${formatDurationMs(videoDurationMs)}",
                            fontSize = 11.sp,
                            color = textColor.copy(alpha = 0.8f)
                        )
                    }

                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Fast Keyframe Seek",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textColor
                            )
                            Text(
                                text = if (fastKeyframeSeek) "10–30× faster (recommended for long videos)" else "Exact frame timestamps (slower on long videos)",
                                fontSize = 10.sp,
                                color = textColor.copy(alpha = 0.65f)
                            )
                        }
                        Switch(
                            checked = fastKeyframeSeek,
                            onCheckedChange = { fastKeyframeSeek = it }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            // Palette Style Selector
            Text("Palette Style / OLED Phosphor Theme:", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = textColor)
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ImportMatrixStyle.entries.forEach { style ->
                    val isSel = matrixStyle == style
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                        border = when (style) {
                            ImportMatrixStyle.CYBER_CYAN -> BorderStroke(1.dp, Color(0xFF00E5FF))
                            ImportMatrixStyle.TURQUOISE_MATRIX -> BorderStroke(1.dp, Color(0xFF00E5D0))
                            else -> null
                        },
                        modifier = Modifier.clickable { matrixStyle = style }
                    ) {
                        Text(
                            text = when (style) {
                                ImportMatrixStyle.CYBER_CYAN -> "★ Cyber Cyan"
                                ImportMatrixStyle.TURQUOISE_MATRIX -> "Turquoise"
                                ImportMatrixStyle.FULL_COLOR -> "Full RGB"
                                ImportMatrixStyle.MONOCHROME_OLED -> "White OLED"
                                ImportMatrixStyle.AMBER_OLED -> "Amber OLED"
                                ImportMatrixStyle.HACKER_GREEN -> "Green Matrix"
                            },
                            fontSize = 10.sp,
                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSel) Color.White else textColor,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.padding(vertical = 6.dp, horizontal = 8.dp)
                        )
                    }
                }
            }

            // Invert colors & threshold slider
            if (matrixStyle != ImportMatrixStyle.FULL_COLOR) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Invert Luminance (Light / Dark):", fontSize = 11.sp, color = textColor)
                    Switch(
                        checked = invertColors,
                        onCheckedChange = { invertColors = it }
                    )
                }

                Spacer(Modifier.height(4.dp))
                Text("Matrix Sensitivity (${matrixThreshold.toInt()}):", fontSize = 11.sp, color = textColor)
                Slider(
                    value = matrixThreshold,
                    onValueChange = { matrixThreshold = it },
                    valueRange = 20f..240f,
                    colors = SliderDefaults.colors(thumbColor = Color(0xFF00E5FF), activeTrackColor = Color(0xFF00E5FF))
                )
            }

            Spacer(Modifier.height(10.dp))

            // Scaling Fit Mode Tabs
            Text("Fit Mode:", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = textColor)
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ScaleFitMode.entries.forEach { mode ->
                    val isSel = fitMode == mode
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                        modifier = Modifier
                            .weight(1f)
                            .clickable { fitMode = mode }
                    ) {
                        Text(
                            text = mode.label.split(" ").first(),
                            fontSize = 11.sp,
                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSel) Color.White else textColor,
                            modifier = Modifier.padding(vertical = 6.dp, horizontal = 4.dp),
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Floyd-Steinberg Dithering Switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Floyd-Steinberg Dithering", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = textColor)
                    Text("Smooths gradients on 16-bit TFT", fontSize = 10.sp, color = textColor.copy(alpha = 0.6f))
                }
                Switch(
                    checked = enableDithering,
                    onCheckedChange = { enableDithering = it }
                )
            }

            Spacer(Modifier.height(10.dp))

            // Adjustments Sliders
            Text("Brightness (${brightness.toInt()})", fontSize = 11.sp, color = textColor)
            Slider(
                value = brightness,
                onValueChange = { brightness = it },
                valueRange = -100f..100f,
                colors = SliderDefaults.colors(thumbColor = primaryPurple, activeTrackColor = primaryPurple)
            )

            Text("Contrast (${String.format(Locale.ROOT, "%.1f", contrast)})", fontSize = 11.sp, color = textColor)
            Slider(
                value = contrast,
                onValueChange = { contrast = it },
                valueRange = 0.5f..2.0f,
                colors = SliderDefaults.colors(thumbColor = primaryPurple, activeTrackColor = primaryPurple)
            )

            Text("Saturation (${String.format(Locale.ROOT, "%.1f", saturation)})", fontSize = 11.sp, color = textColor)
            Slider(
                value = saturation,
                onValueChange = { saturation = it },
                valueRange = 0.0f..2.0f,
                colors = SliderDefaults.colors(thumbColor = primaryPurple, activeTrackColor = primaryPurple)
            )

            // Multi-frame configuration (Video or GIF)
            if (mediaType == DetectedMediaType.VIDEO || (mediaType == DetectedMediaType.GIF && loadedGifFrames.size > 1)) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (mediaType == DetectedMediaType.VIDEO) "Extract Frames:" else "Limit Frames:",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(8, 16, 24, 32, 48, 60, 96, 120).forEach { cnt ->
                        val isSel = maxFrames == cnt
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (isSel) primaryPurple else Color.Transparent,
                            border = BorderStroke(1.dp, if (isSel) primaryPurple else borderColor),
                            modifier = Modifier.clickable(enabled = !isProcessing) { maxFrames = cnt }
                        ) {
                            Text(
                                text = "$cnt",
                                fontSize = 11.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSel) Color.White else textColor,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                val mbText = String.format(Locale.ROOT, "%.2f MB", estTotalBytes / (1024f * 1024f))
                Text(
                    text = if (exceedsPsramCap) {
                        "⚠ Est. ESP32 size: $mbText ($estFrameCount frames) — exceeds ~5 MB PSRAM cap. Lower frames, size, or switch to Mono."
                    } else {
                        "Est. ESP32 size: $mbText ($estFrameCount frames · ${if (isMonoTarget) "1-bit Mono" else "RGB565"})"
                    },
                    fontSize = 10.sp,
                    fontWeight = if (exceedsPsramCap) FontWeight.Bold else FontWeight.Normal,
                    color = if (exceedsPsramCap) Color(0xFFFFB300) else Color(0xFF4EFA9D)
                )
            }

            Spacer(Modifier.height(14.dp))

            // Live Video Streamer Card (plays ANY 23-min or 3-hr MP4 live — ZERO PSRAM limit, ZERO Wrangler deploy!)
            if (mediaType == DetectedMediaType.VIDEO && videoDurationMs > 0L) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (isDarkMode) Color(0xFF172721) else Color(0xFFE9FAF3),
                            RoundedCornerShape(14.dp)
                        )
                        .border(1.dp, Color(0xFF4EFA9D).copy(alpha = 0.6f), RoundedCornerShape(14.dp))
                        .padding(12.dp)
                ) {
                    Text(
                        text = "📺 Stream Live to ESP32-S3 (Any Video Length)",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF4EFA9D)
                    )
                    Text(
                        text = "Streams JPEG frames directly to the TFT (no PSRAM limit — works for 23-min or 3-hr videos on Wi-Fi LAN).",
                        fontSize = 10.sp,
                        color = textColor.copy(alpha = 0.75f)
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = streamEspIp,
                        onValueChange = {
                            userEditedStreamIp = true
                            streamEspIp = it
                            prefs.edit().putString("esp_ip_address", it.trim()).apply()
                        },
                        label = { Text("ESP32-S3 IP (Wi-Fi LAN)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("FPS:", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = textColor)
                        listOf(4, 6, 8, 10, 12).forEach { f ->
                            val isSel = liveStreamFps == f
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (isSel) primaryPurple else Color.Transparent,
                                border = BorderStroke(1.dp, if (isSel) primaryPurple else borderColor),
                                modifier = Modifier.clickable { liveStreamFps = f }
                            ) {
                                Text(
                                    "$f",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isSel) Color.White else textColor,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Text("Q:", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = textColor)
                        listOf(50 to "L", 65 to "M", 80 to "H").forEach { (q, lbl) ->
                            val isSel = liveJpegQuality == q
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (isSel) primaryPurple else Color.Transparent,
                                border = BorderStroke(1.dp, if (isSel) primaryPurple else borderColor),
                                modifier = Modifier.clickable { liveJpegQuality = q }
                            ) {
                                Text(
                                    lbl,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isSel) Color.White else textColor,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "${formatDurationMs(livePosMs)} / ${formatDurationMs(videoDurationMs)}",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = textColor
                    )
                    Slider(
                        value = livePosMs.toFloat().coerceIn(0f, videoDurationMs.toFloat().coerceAtLeast(1f)),
                        onValueChange = { livePosMs = it.toLong() },
                        valueRange = 0f..videoDurationMs.toFloat().coerceAtLeast(1000f),
                        colors = SliderDefaults.colors(
                            thumbColor = Color(0xFF4EFA9D),
                            activeTrackColor = Color(0xFF4EFA9D)
                        )
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!isLiveStreaming) {
                            Button(
                                onClick = { startLiveVideoStream() },
                                modifier = Modifier.weight(1f).height(40.dp),
                                shape = RoundedCornerShape(20.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E8E63))
                            ) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Stream Live", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                            }
                        } else {
                            Button(
                                onClick = { isLivePaused = !isLivePaused },
                                modifier = Modifier.weight(1f).height(40.dp),
                                shape = RoundedCornerShape(20.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                            ) {
                                Icon(
                                    if (isLivePaused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (isLivePaused) "Resume" else "Pause", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            OutlinedButton(
                                onClick = { stopLiveVideoStream() },
                                modifier = Modifier.weight(0.8f).height(40.dp),
                                shape = RoundedCornerShape(20.dp),
                                border = BorderStroke(1.dp, Color(0xFFFF6B6B))
                            ) {
                                Text("Stop", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFF6B6B))
                            }
                        }
                    }
                    if (liveStatusText.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = liveStatusText,
                            fontSize = 10.sp,
                            color = if (liveStatusText.startsWith("Stream error") || liveStatusText.startsWith("Stream failed")) {
                                Color(0xFFFF8A80)
                            } else Color(0xFF4EFA9D)
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            // Processing Indicator + Cancel
            if (isProcessing) {
                LinearProgressIndicator(
                    progress = { progressVal },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                    color = primaryPurple
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = progressStatus,
                        fontSize = 11.sp,
                        color = primaryPurple,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            activeJob?.cancel(CancellationException("Cancelled by user"))
                            activeJob = null
                            isProcessing = false
                            progressStatus = "Cancelled"
                        }
                    ) {
                        Text("Cancel", color = Color(0xFFFF6B6B), fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            // Convert and Insert button
            Button(
                onClick = {
                    val uri = selectedUri
                    if (uri == null) {
                        Toast.makeText(context, "Please select a GIF, video, or image first", Toast.LENGTH_SHORT).show()
                        return@Button
                    }

                    activeJob?.cancel()
                    isProcessing = true
                    progressVal = 0.03f
                    progressStatus = "Starting frame-by-frame conversion..."

                    val w = outWidth
                    val h = outHeight
                    val zoomSnap = mediaZoom
                    val clipEnabledSnap = useClipRange
                    val clipStartSnap = clipStartMs
                    val clipEndSnap = clipEndMs
                    val seekMode = if (fastKeyframeSeek) {
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    } else {
                        MediaMetadataRetriever.OPTION_CLOSEST
                    }

                    activeJob = coroutineScope.launch(Dispatchers.IO) {
                        try {
                            val framesList = mutableListOf<AnimationFrame>()

                            fun convertBitmap(src: Bitmap, durationMs: Int): AnimationFrame {
                                val adjusted = Rgb565Engine.processBitmapFrame(
                                    source = src,
                                    targetWidth = w,
                                    targetHeight = h,
                                    fitMode = fitMode,
                                    brightness = brightness,
                                    contrast = contrast,
                                    saturation = saturation,
                                    zoomScale = zoomSnap
                                )
                                val rawPixels = Rgb565Engine.bitmapToPixels(adjusted)
                                if (!adjusted.isRecycled) adjusted.recycle()
                                val styledPixels = Rgb565Engine.applyMatrixPalette(
                                    pixels = rawPixels,
                                    width = w,
                                    height = h,
                                    style = matrixStyle,
                                    threshold = matrixThreshold.toInt(),
                                    invert = invertColors,
                                    dither = enableDithering
                                )
                                val quantized = Rgb565Engine.quantizePixelsToRgb565(
                                    styledPixels,
                                    enableDithering && matrixStyle == ImportMatrixStyle.FULL_COLOR,
                                    w,
                                    h
                                )
                                return AnimationFrame(pixels = quantized, durationMs = durationMs)
                            }

                            when (mediaType) {
                                DetectedMediaType.GIF -> {
                                    val sourceFrames = loadedGifFrames.ifEmpty {
                                        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                                        GifDecoder.decode(bytes)
                                    }

                                    if (sourceFrames.isEmpty()) {
                                        rawSourceBitmap?.let { bmp ->
                                            framesList.add(convertBitmap(bmp, 100))
                                        }
                                    } else {
                                        val framesToProcess = if (sourceFrames.size <= maxFrames) {
                                            sourceFrames
                                        } else {
                                            val step = sourceFrames.size.toFloat() / maxFrames
                                            (0 until maxFrames).map { i ->
                                                val idx = (i * step).toInt().coerceIn(0, sourceFrames.size - 1)
                                                sourceFrames[idx]
                                            }
                                        }

                                        val totalCount = framesToProcess.size
                                        for ((idx, gf) in framesToProcess.withIndex()) {
                                            ensureActive()
                                            val frameDur = gf.durationMs.coerceIn(20, 1000)
                                            framesList.add(convertBitmap(gf.bitmap, frameDur))

                                            withContext(Dispatchers.Main) {
                                                progressVal = (idx + 1).toFloat() / totalCount
                                                progressStatus = "Converting GIF frame ${idx + 1} / $totalCount..."
                                            }
                                        }
                                    }
                                }

                                DetectedMediaType.VIDEO -> {
                                    var retriever: MediaMetadataRetriever? = null
                                    var tempFile: File? = null
                                    try {
                                        val opened = openRetrieverZeroCopy(context, uri)
                                        retriever = opened.first
                                        tempFile = opened.second
                                        val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                        val fullDurMs = (durStr?.toLongOrNull() ?: videoDurationMs).coerceAtLeast(500L)
                                        val startMs = if (clipEnabledSnap) clipStartSnap.coerceIn(0L, (fullDurMs - 500L).coerceAtLeast(0L)) else 0L
                                        val endMs = if (clipEnabledSnap) clipEndSnap.coerceIn(startMs + 500L, fullDurMs) else fullDurMs
                                        val spanMs = (endMs - startMs).coerceAtLeast(500L)
                                        val totalF = maxFrames.coerceIn(2, 120)
                                        val frameDur = (1000 / targetFps.coerceAtLeast(1)).coerceIn(16, 500)

                                        for (i in 0 until totalF) {
                                            ensureActive()
                                            val relMs = (spanMs * i) / totalF
                                            val absMs = startMs + relMs
                                            val timeUs = absMs * 1000L

                                            val bmp = extractScaledFrame(
                                                retriever = retriever,
                                                timeUs = timeUs,
                                                option = seekMode,
                                                targetW = w,
                                                targetH = h
                                            ) ?: (if (seekMode != MediaMetadataRetriever.OPTION_CLOSEST_SYNC) {
                                                extractScaledFrame(retriever, timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
                                            } else null)

                                            if (bmp != null) {
                                                framesList.add(convertBitmap(bmp, frameDur))
                                                if (bmp !== rawSourceBitmap && !bmp.isRecycled) {
                                                    bmp.recycle()
                                                }
                                            }

                                            withContext(Dispatchers.Main) {
                                                progressVal = (i + 1).toFloat() / totalF
                                                progressStatus = "Extracting ${i + 1} / $totalF @ ${formatDurationWithTenths(absMs)}"
                                            }
                                        }
                                    } finally {
                                        try { retriever?.release() } catch (_: Exception) {}
                                        try { tempFile?.delete() } catch (_: Exception) {}
                                    }
                                }

                                else -> {
                                    rawSourceBitmap?.let { bmp ->
                                        framesList.add(convertBitmap(bmp, 100))
                                    }
                                }
                            }

                            withContext(Dispatchers.Main) {
                                isProcessing = false
                                activeJob = null
                                progressVal = 1.0f
                                if (framesList.isNotEmpty()) {
                                    val cleanTitle = selectedName.substringBeforeLast('.').ifBlank { "Imported Animation" }
                                    when {
                                        onImportNamedWithSize != null -> onImportNamedWithSize(cleanTitle, framesList, w, h)
                                        onImportNamed != null -> onImportNamed(cleanTitle, framesList)
                                        else -> onImportComplete(framesList)
                                    }
                                    Toast.makeText(
                                        context,
                                        "Imported ${framesList.size} frames (${w}×${h}) into Studio!",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    Toast.makeText(context, "No frames could be extracted from this media", Toast.LENGTH_LONG).show()
                                }
                            }
                        } catch (_: CancellationException) {
                            withContext(Dispatchers.Main) {
                                isProcessing = false
                                activeJob = null
                                progressStatus = "Cancelled"
                                Toast.makeText(context, "Import cancelled", Toast.LENGTH_SHORT).show()
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) {
                                isProcessing = false
                                activeJob = null
                                Toast.makeText(context, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                },
                enabled = !isProcessing,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
                shape = RoundedCornerShape(23.dp),
                colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
            ) {
                Icon(Icons.Filled.MovieCreation, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Process & Convert (${outWidth}×${outHeight})", fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
        }
    }
}
