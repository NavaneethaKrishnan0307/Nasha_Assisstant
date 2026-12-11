package com.lovebot.connect.studio.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.studio.engine.GifDecoder
import com.lovebot.connect.studio.engine.GifFrame
import com.lovebot.connect.studio.engine.ImportMatrixStyle
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.engine.ScaleFitMode
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.DisplayConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class DetectedMediaType {
    NONE, IMAGE, GIF, VIDEO
}

@Composable
fun ImportMediaView(
    config: DisplayConfig,
    onImportComplete: (List<AnimationFrame>) -> Unit,
    modifier: Modifier = Modifier,
    isDarkMode: Boolean = true,
    onImportNamed: ((String, List<AnimationFrame>) -> Unit)? = null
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

    // Multi-frame GIF state
    var loadedGifFrames by remember { mutableStateOf<List<GifFrame>>(emptyList()) }
    var currentFrameIndex by remember { mutableIntStateOf(0) }
    var isPreviewPlaying by remember { mutableStateOf(false) }

    // Video metadata
    var videoDurationMs by remember { mutableLongStateOf(0L) }

    // Conversion adjustments & Matrix Style
    var matrixStyle by remember { mutableStateOf(ImportMatrixStyle.CYBER_CYAN) }
    var invertColors by remember { mutableStateOf(false) }
    var matrixThreshold by remember { mutableFloatStateOf(128f) }
    var brightness by remember { mutableFloatStateOf(0f) }      // -100 to 100
    var contrast by remember { mutableFloatStateOf(1.0f) }       // 0.5 to 2.0
    var saturation by remember { mutableFloatStateOf(1.0f) }     // 0.0 to 2.0
    var enableDithering by remember { mutableStateOf(true) }
    var fitMode by remember { mutableStateOf(ScaleFitMode.FIT_CENTER) }
    var maxFrames by remember { mutableIntStateOf(24) }
    var targetFps by remember { mutableIntStateOf(config.fps) }

    // Progress
    var isProcessing by remember { mutableStateOf(false) }
    var progressVal by remember { mutableFloatStateOf(0f) }
    var progressStatus by remember { mutableStateOf("") }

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
            selectedUri = uri
            isPreviewPlaying = false
            loadedGifFrames = emptyList()
            currentFrameIndex = 0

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
                        mediaType = DetectedMediaType.VIDEO
                        val temp = File.createTempFile("lb_vid_", ".mp4", context.cacheDir)
                        context.contentResolver.openInputStream(uri)?.use { inp ->
                            temp.outputStream().use { out -> inp.copyTo(out) }
                        }
                        val retriever = MediaMetadataRetriever()
                        retriever.setDataSource(temp.absolutePath)
                        val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        val dur = durStr?.toLongOrNull() ?: 2000L
                        val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST)
                            ?: retriever.getFrameAtTime(0)
                        retriever.release()
                        temp.delete()

                        withContext(Dispatchers.Main) {
                            videoDurationMs = dur
                            rawSourceBitmap = frame
                            maxFrames = 24
                        }
                    } else if (isGif) {
                        // Decode all frames from GIF
                        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                        val decodedFrames = GifDecoder.decode(bytes)

                        withContext(Dispatchers.Main) {
                            if (decodedFrames.isNotEmpty()) {
                                mediaType = DetectedMediaType.GIF
                                loadedGifFrames = decodedFrames
                                currentFrameIndex = 0
                                rawSourceBitmap = decodedFrames[0].bitmap
                                maxFrames = decodedFrames.size.coerceIn(1, 48)
                                isPreviewPlaying = true
                            } else {
                                // Fallback to single static image if GIF decoding failed
                                mediaType = DetectedMediaType.IMAGE
                                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                rawSourceBitmap = bmp
                            }
                        }
                    } else {
                        // Static image (PNG, JPG, BMP, WebP)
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

    // Processed Live Preview Bitmap (with Cyber Cyan Matrix style simulation)
    val processedPreviewBitmap = remember(
        rawSourceBitmap, brightness, contrast, saturation, fitMode,
        enableDithering, matrixStyle, invertColors, matrixThreshold,
        config.width, config.height
    ) {
        if (rawSourceBitmap != null && config.width > 0 && config.height > 0) {
            val adjusted = Rgb565Engine.processBitmapFrame(
                source = rawSourceBitmap!!,
                targetWidth = config.width,
                targetHeight = config.height,
                fitMode = fitMode,
                brightness = brightness,
                contrast = contrast,
                saturation = saturation
            )
            val pixels = Rgb565Engine.bitmapToPixels(adjusted)
            val styledPixels = Rgb565Engine.applyMatrixPalette(
                pixels = pixels,
                width = config.width,
                height = config.height,
                style = matrixStyle,
                threshold = matrixThreshold.toInt(),
                invert = invertColors,
                dither = enableDithering
            )
            val quantized = Rgb565Engine.quantizePixelsToRgb565(styledPixels, enableDithering && matrixStyle == ImportMatrixStyle.FULL_COLOR, config.width, config.height)
            Rgb565Engine.pixelsToBitmap(quantized, config.width, config.height)
        } else null
    }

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
                        text = "GIF, MP4, WebM, MOV, PNG, JPG → ST7789 RGB565 Frames",
                        fontSize = 11.sp,
                        color = textColor.copy(alpha = 0.7f)
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // Choose file button
            OutlinedButton(
                onClick = { filePicker.launch("*/*") },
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
                        DetectedMediaType.GIF -> "🎞 Animated GIF: ${loadedGifFrames.size} frames decoded"
                        DetectedMediaType.VIDEO -> "📹 Video Clip: ${String.format(Locale.ROOT, "%.1f", videoDurationMs / 1000f)}s duration"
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
                        modifier = Modifier.fillMaxHeight(0.9f)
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

            // Palette Style Selector (Cyber Cyan Matrix, Full RGB, OLED, Amber, Green)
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
                        border = if (style == ImportMatrixStyle.CYBER_CYAN) BorderStroke(1.dp, Color(0xFF00E5FF)) else null,
                        modifier = Modifier
                            .clickable { matrixStyle = style }
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(vertical = 6.dp, horizontal = 8.dp)
                        ) {
                            Text(
                                text = when (style) {
                                    ImportMatrixStyle.CYBER_CYAN -> "★ Cyber Cyan"
                                    ImportMatrixStyle.FULL_COLOR -> "Full RGB"
                                    ImportMatrixStyle.MONOCHROME_OLED -> "White OLED"
                                    ImportMatrixStyle.AMBER_OLED -> "Amber OLED"
                                    ImportMatrixStyle.HACKER_GREEN -> "Green Matrix"
                                },
                                fontSize = 10.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSel) Color.White else textColor,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            // Invert colors & threshold slider (visible when a matrix style is selected)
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
                Text("Cyan Matrix Sensitivity (${matrixThreshold.toInt()}):", fontSize = 11.sp, color = textColor)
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
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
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

            // Adjustments Sliders: Brightness, Contrast, Saturation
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (mediaType == DetectedMediaType.VIDEO) "Extract Frames:" else "Limit Frames:",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                    Spacer(Modifier.width(10.dp))
                    listOf(8, 16, 24, 32, 48).forEach { cnt ->
                        val isSel = maxFrames == cnt
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (isSel) primaryPurple else Color.Transparent,
                            border = BorderStroke(1.dp, if (isSel) primaryPurple else borderColor),
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .clickable { maxFrames = cnt }
                        ) {
                            Text(
                                text = "$cnt",
                                fontSize = 11.sp,
                                color = if (isSel) Color.White else textColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // Processing Indicator
            if (isProcessing) {
                LinearProgressIndicator(
                    progress = { progressVal },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                    color = primaryPurple
                )
                Spacer(Modifier.height(6.dp))
                Text(progressStatus, fontSize = 11.sp, color = primaryPurple, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(10.dp))
            }

            // Convert and Insert button
            Button(
                onClick = {
                    if (selectedUri == null) {
                        Toast.makeText(context, "Please select a GIF, video, or image first", Toast.LENGTH_SHORT).show()
                        return@Button
                    }

                    isProcessing = true
                    progressVal = 0.05f
                    progressStatus = "Starting frame-by-frame conversion..."

                    coroutineScope.launch(Dispatchers.IO) {
                        try {
                            val framesList = mutableListOf<AnimationFrame>()
                            val w = config.width
                            val h = config.height
                            val uri = selectedUri!!

                            when (mediaType) {
                                DetectedMediaType.GIF -> {
                                    // Use decoded GIF frames
                                    val sourceFrames = loadedGifFrames.ifEmpty {
                                        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                                        GifDecoder.decode(bytes)
                                    }

                                    if (sourceFrames.isEmpty()) {
                                        // Fallback to static bitmap if decode was empty
                                        if (rawSourceBitmap != null) {
                                            val adjusted = Rgb565Engine.processBitmapFrame(rawSourceBitmap!!, w, h, fitMode, brightness, contrast, saturation)
                                            val rawPixels = Rgb565Engine.bitmapToPixels(adjusted)
                                            val styledPixels = Rgb565Engine.applyMatrixPalette(rawPixels, w, h, matrixStyle, matrixThreshold.toInt(), invertColors, enableDithering)
                                            val quantized = Rgb565Engine.quantizePixelsToRgb565(styledPixels, enableDithering && matrixStyle == ImportMatrixStyle.FULL_COLOR, w, h)
                                            framesList.add(AnimationFrame(pixels = quantized, durationMs = 100))
                                        }
                                    } else {
                                        // Subsample if source exceeds maxFrames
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
                                            val adjusted = Rgb565Engine.processBitmapFrame(
                                                source = gf.bitmap,
                                                targetWidth = w,
                                                targetHeight = h,
                                                fitMode = fitMode,
                                                brightness = brightness,
                                                contrast = contrast,
                                                saturation = saturation
                                            )
                                            val rawPixels = Rgb565Engine.bitmapToPixels(adjusted)
                                            val styledPixels = Rgb565Engine.applyMatrixPalette(rawPixels, w, h, matrixStyle, matrixThreshold.toInt(), invertColors, enableDithering)
                                            val quantized = Rgb565Engine.quantizePixelsToRgb565(styledPixels, enableDithering && matrixStyle == ImportMatrixStyle.FULL_COLOR, w, h)
                                            val frameDur = gf.durationMs.coerceIn(20, 1000)
                                            framesList.add(AnimationFrame(pixels = quantized, durationMs = frameDur))

                                            withContext(Dispatchers.Main) {
                                                progressVal = (idx + 1).toFloat() / totalCount
                                                progressStatus = "Converting GIF frame ${idx + 1} of $totalCount..."
                                            }
                                        }
                                    }
                                }

                                DetectedMediaType.VIDEO -> {
                                    val temp = File.createTempFile("lb_extract_", ".mp4", context.cacheDir)
                                    context.contentResolver.openInputStream(uri)?.use { inp ->
                                        temp.outputStream().use { out -> inp.copyTo(out) }
                                    }
                                    val retriever = MediaMetadataRetriever()
                                    retriever.setDataSource(temp.absolutePath)
                                    val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                    val durMs = durStr?.toLongOrNull() ?: 2000L
                                    val totalF = maxFrames.coerceIn(2, 60)
                                    val intervalUs = (durMs * 1000L) / totalF

                                    for (i in 0 until totalF) {
                                        val timeUs = i * intervalUs
                                        // Use OPTION_CLOSEST for true frame-by-frame extraction (never OPTION_CLOSEST_SYNC)
                                        val bmp = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                                            ?: retriever.getFrameAtTime(timeUs)
                                            ?: rawSourceBitmap

                                        if (bmp != null) {
                                            val adjusted = Rgb565Engine.processBitmapFrame(bmp, w, h, fitMode, brightness, contrast, saturation)
                                            val rawPixels = Rgb565Engine.bitmapToPixels(adjusted)
                                            val styledPixels = Rgb565Engine.applyMatrixPalette(rawPixels, w, h, matrixStyle, matrixThreshold.toInt(), invertColors, enableDithering)
                                            val quantized = Rgb565Engine.quantizePixelsToRgb565(styledPixels, enableDithering && matrixStyle == ImportMatrixStyle.FULL_COLOR, w, h)
                                            val frameDur = (1000 / targetFps).coerceIn(16, 500)
                                            framesList.add(AnimationFrame(pixels = quantized, durationMs = frameDur))
                                        }

                                        withContext(Dispatchers.Main) {
                                            progressVal = (i + 1).toFloat() / totalF
                                            progressStatus = "Extracting video frame ${i + 1} of $totalF..."
                                        }
                                    }
                                    retriever.release()
                                    temp.delete()
                                }

                                else -> {
                                    // Static Image
                                    if (rawSourceBitmap != null) {
                                        val adjusted = Rgb565Engine.processBitmapFrame(rawSourceBitmap!!, w, h, fitMode, brightness, contrast, saturation)
                                        val rawPixels = Rgb565Engine.bitmapToPixels(adjusted)
                                        val styledPixels = Rgb565Engine.applyMatrixPalette(rawPixels, w, h, matrixStyle, matrixThreshold.toInt(), invertColors, enableDithering)
                                        val quantized = Rgb565Engine.quantizePixelsToRgb565(styledPixels, enableDithering && matrixStyle == ImportMatrixStyle.FULL_COLOR, w, h)
                                        framesList.add(AnimationFrame(pixels = quantized, durationMs = 100))
                                    }
                                }
                            }

                            withContext(Dispatchers.Main) {
                                isProcessing = false
                                progressVal = 1.0f
                                if (framesList.isNotEmpty()) {
                                    val cleanTitle = selectedName.substringBeforeLast('.').ifBlank { "Imported Animation" }
                                    onImportNamed?.invoke(cleanTitle, framesList) ?: onImportComplete(framesList)
                                    Toast.makeText(context, "Successfully imported ${framesList.size} frames into Studio! 🎉", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, "No frames could be extracted from this media", Toast.LENGTH_LONG).show()
                                }
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) {
                                isProcessing = false
                                Toast.makeText(context, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
                shape = RoundedCornerShape(23.dp),
                colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
            ) {
                Icon(Icons.Filled.MovieCreation, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Process & Convert to RGB565 Timeline", fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
        }
    }
}
