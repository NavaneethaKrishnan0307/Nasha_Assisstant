package com.lovebot.connect.studio.facedesigner

import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.lovebot.connect.studio.engine.GifDecoder
import com.lovebot.connect.studio.engine.GifEncoder
import com.lovebot.connect.studio.engine.ImportMatrixStyle
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.engine.ScaleFitMode
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.AnimationProject
import com.lovebot.connect.studio.model.DisplayConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.*

enum class FaceDesignerTool(val title: String, val icon: String) {
    PENCIL("Pixel", "✏️"),
    ERASER("Eraser", "🧹"),
    BUCKET("Fill", "🪣"),
    LINE("Line", "📏"),
    RECT("Rect", "◻️"),
    RECT_FILLED("Filled Rect", "◼️"),
    CIRCLE("Circle", "⚪"),
    CIRCLE_FILLED("Filled Circle", "⚫"),
    POLYGON("Polygon", "📐")
}

@Composable
fun PixelMatrixFaceDesigner(
    modifier: Modifier = Modifier,
    isDarkMode: Boolean = true,
    onPushToStudio: (AnimationProject) -> Unit
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current

    val primaryPurple = Color(0xFF6745A5)
    val lightPurpleAccent = Color(0xFFA78BFA)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)

    // Canvas Dimensions (Default 120x60, 2:1 aspect ratio)
    var canvasWidth by remember { mutableIntStateOf(PixelMatrixFaceData.DEFAULT_CANVAS_WIDTH) }
    var canvasHeight by remember { mutableIntStateOf(PixelMatrixFaceData.DEFAULT_CANVAS_HEIGHT) }
    var widthInput by remember { mutableStateOf("120") }
    var heightInput by remember { mutableStateOf("60") }
    var showDimensionDialog by remember { mutableStateOf(false) }

    // Active Face Theme (Default: Cyber Cyan on Black matching reference image)
    var faceTheme by remember { mutableStateOf(FaceTheme.CYAN_ON_BLACK) }
    var mediaImportStyle by remember { mutableStateOf(ImportMatrixStyle.CYBER_CYAN) }
    var mediaInvertColors by remember { mutableStateOf(false) }

    // Multi-frame animation list
    var frames by remember {
        mutableStateOf(
            listOf(
                AnimationFrame(
                    pixels = PixelMatrixFaceData.renderReferenceFace(
                        PixelMatrixFaceData.DEFAULT_CANVAS_WIDTH,
                        PixelMatrixFaceData.DEFAULT_CANVAS_HEIGHT,
                        theme = FaceTheme.CYAN_ON_BLACK
                    ),
                    durationMs = 200
                )
            )
        )
    }

    var activeFrameIdx by remember { mutableIntStateOf(0) }
    val currentFrame = remember(frames, activeFrameIdx) {
        if (frames.isNotEmpty() && activeFrameIdx in frames.indices) {
            frames[activeFrameIdx]
        } else {
            val bg = if (faceTheme == FaceTheme.CYAN_ON_BLACK) PixelMatrixFaceData.COLOR_ROBOT_BLACK else PixelMatrixFaceData.COLOR_TURQUOISE
            AnimationFrame(pixels = PixelMatrixFaceData.createBlankCanvas(canvasWidth, canvasHeight, bg))
        }
    }

    // Drawing Tools & State
    var currentTool by remember { mutableStateOf(FaceDesignerTool.PENCIL) }
    var selectedColor by remember { mutableIntStateOf(PixelMatrixFaceData.COLOR_CYAN_PUPIL) }
    var showGrid by remember { mutableStateOf(true) }
    var zoomScale by remember { mutableFloatStateOf(4.0f) } // 1.0f to 10.0f
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    // Shape Drag Coordinates
    var shapeStartPoint by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var shapeCurrentPoint by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    // Polygon Vertex Points
    val polygonVertices = remember { mutableStateListOf<MatrixPoint>() }

    // Undo / Redo Stacks
    val undoStack = remember { ArrayDeque<IntArray>(30) }
    val redoStack = remember { ArrayDeque<IntArray>(30) }

    fun pushUndo() {
        if (undoStack.size >= 30) undoStack.removeFirst()
        undoStack.addLast(currentFrame.pixels.clone())
        redoStack.clear()
    }

    fun handleUndo() {
        if (undoStack.isNotEmpty()) {
            redoStack.addLast(currentFrame.pixels.clone())
            val prevPixels = undoStack.removeLast()
            val updated = frames.toMutableList()
            updated[activeFrameIdx] = currentFrame.copy(pixels = prevPixels)
            frames = updated
        }
    }

    fun handleRedo() {
        if (redoStack.isNotEmpty()) {
            undoStack.addLast(currentFrame.pixels.clone())
            val nextPixels = redoStack.removeLast()
            val updated = frames.toMutableList()
            updated[activeFrameIdx] = currentFrame.copy(pixels = nextPixels)
            frames = updated
        }
    }

    fun updateCurrentPixels(newPixels: IntArray) {
        val updated = frames.toMutableList()
        updated[activeFrameIdx] = currentFrame.copy(pixels = newPixels)
        frames = updated
    }

    // Live Playback for Realistic TFT Preview & Canvas
    var isPlaying by remember { mutableStateOf(true) }
    var previewFrameIdx by remember { mutableIntStateOf(0) }
    var targetFps by remember { mutableIntStateOf(10) }
    var isLooping by remember { mutableStateOf(true) }
    var showFullscreenPreview by remember { mutableStateOf(false) }

    val coroutineScope = rememberCoroutineScope()
    var isImportingMedia by remember { mutableStateOf(false) }
    var importStatusText by remember { mutableStateOf("") }

    val timelineListState = androidx.compose.foundation.lazy.rememberLazyListState()

    // Smooth auto-scroll timeline as animation plays frame by frame
    LaunchedEffect(activeFrameIdx) {
        if (activeFrameIdx in frames.indices) {
            timelineListState.animateScrollToItem(activeFrameIdx)
        }
    }

    // Media picker launcher for GIF / Video conversion into Pixel Matrix
    val faceMediaPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            isImportingMedia = true
            importStatusText = "Reading media file..."
            coroutineScope.launch(Dispatchers.IO) {
                try {
                    val mime = context.contentResolver.getType(uri)?.lowercase(Locale.ROOT) ?: ""
                    var displayName = "media"
                    try {
                        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                            val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (idx != -1 && cursor.moveToFirst()) displayName = cursor.getString(idx)
                        }
                    } catch (_: Exception) {}
                    val nameLow = displayName.lowercase(Locale.ROOT)

                    val isVid = mime.startsWith("video/") || nameLow.endsWith(".mp4") ||
                            nameLow.endsWith(".webm") || nameLow.endsWith(".mov") ||
                            nameLow.endsWith(".mkv") || nameLow.endsWith(".3gp")

                    val isGif = mime == "image/gif" || nameLow.endsWith(".gif")

                    val extractedFrames = mutableListOf<AnimationFrame>()

                    if (isVid) {
                        withContext(Dispatchers.Main) {
                            importStatusText = "Extracting video frames..."
                        }
                        val temp = File.createTempFile("lb_face_vid_", ".mp4", context.cacheDir)
                        try {
                            context.contentResolver.openInputStream(uri)?.use { inp ->
                                temp.outputStream().use { out -> inp.copyTo(out) }
                            }
                            val retriever = MediaMetadataRetriever()
                            retriever.setDataSource(temp.absolutePath)
                            val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            val durMs = durStr?.toLongOrNull() ?: 2000L
                            val totalF = 24
                            val intervalUs = (durMs * 1000L) / totalF

                            for (i in 0 until totalF) {
                                val timeUs = i * intervalUs
                                val bmp = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                                    ?: retriever.getFrameAtTime(timeUs)
                                if (bmp != null) {
                                    val adjusted = Rgb565Engine.processBitmapFrame(
                                        source = bmp,
                                        targetWidth = canvasWidth,
                                        targetHeight = canvasHeight,
                                        fitMode = ScaleFitMode.FIT_CENTER
                                    )
                                    val rawPixels = Rgb565Engine.bitmapToPixels(adjusted)
                                    val styledPixels = Rgb565Engine.applyMatrixPalette(
                                        pixels = rawPixels,
                                        width = canvasWidth,
                                        height = canvasHeight,
                                        style = mediaImportStyle,
                                        threshold = 128,
                                        invert = mediaInvertColors,
                                        dither = true
                                    )
                                    val quantized = Rgb565Engine.quantizePixelsToRgb565(styledPixels, false, canvasWidth, canvasHeight)
                                    val frameDuration = (durMs / totalF).toInt().coerceIn(30, 200)
                                    extractedFrames.add(AnimationFrame(pixels = quantized, durationMs = frameDuration))
                                }
                            }
                            retriever.release()
                        } finally {
                            temp.delete()
                        }
                    } else if (isGif) {
                        withContext(Dispatchers.Main) {
                            importStatusText = "Decoding GIF frames..."
                        }
                        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                        val decodedFrames = GifDecoder.decode(bytes)
                        if (decodedFrames.isNotEmpty()) {
                            val maxAllowed = 48
                            val toProcess = if (decodedFrames.size <= maxAllowed) {
                                decodedFrames
                            } else {
                                val step = decodedFrames.size.toFloat() / maxAllowed
                                (0 until maxAllowed).map { i ->
                                    val idx = (i * step).toInt().coerceIn(0, decodedFrames.size - 1)
                                    decodedFrames[idx]
                                }
                            }
                            for ((bmp, durationMs) in toProcess) {
                                val adjusted = Rgb565Engine.processBitmapFrame(
                                    source = bmp,
                                    targetWidth = canvasWidth,
                                    targetHeight = canvasHeight,
                                    fitMode = ScaleFitMode.FIT_CENTER
                                )
                                val rawPixels = Rgb565Engine.bitmapToPixels(adjusted)
                                val styledPixels = Rgb565Engine.applyMatrixPalette(
                                    pixels = rawPixels,
                                    width = canvasWidth,
                                    height = canvasHeight,
                                    style = mediaImportStyle,
                                    threshold = 128,
                                    invert = mediaInvertColors,
                                    dither = true
                                )
                                val quantized = Rgb565Engine.quantizePixelsToRgb565(styledPixels, false, canvasWidth, canvasHeight)
                                extractedFrames.add(AnimationFrame(pixels = quantized, durationMs = durationMs.coerceIn(20, 1000)))
                            }
                        } else {
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) {
                                val adjusted = Rgb565Engine.processBitmapFrame(bmp, canvasWidth, canvasHeight, ScaleFitMode.FIT_CENTER)
                                val rawPixels = Rgb565Engine.bitmapToPixels(adjusted)
                                val styledPixels = Rgb565Engine.applyMatrixPalette(
                                    pixels = rawPixels,
                                    width = canvasWidth,
                                    height = canvasHeight,
                                    style = mediaImportStyle,
                                    threshold = 128,
                                    invert = mediaInvertColors,
                                    dither = true
                                )
                                val quantized = Rgb565Engine.quantizePixelsToRgb565(styledPixels, false, canvasWidth, canvasHeight)
                                extractedFrames.add(AnimationFrame(pixels = quantized, durationMs = 150))
                            }
                        }
                    } else {
                        context.contentResolver.openInputStream(uri)?.use { str ->
                            val bmp = BitmapFactory.decodeStream(str)
                            if (bmp != null) {
                                val adjusted = Rgb565Engine.processBitmapFrame(bmp, canvasWidth, canvasHeight, ScaleFitMode.FIT_CENTER)
                                val rawPixels = Rgb565Engine.bitmapToPixels(adjusted)
                                val styledPixels = Rgb565Engine.applyMatrixPalette(
                                    pixels = rawPixels,
                                    width = canvasWidth,
                                    height = canvasHeight,
                                    style = mediaImportStyle,
                                    threshold = 128,
                                    invert = mediaInvertColors,
                                    dither = true
                                )
                                val quantized = Rgb565Engine.quantizePixelsToRgb565(styledPixels, false, canvasWidth, canvasHeight)
                                extractedFrames.add(AnimationFrame(pixels = quantized, durationMs = 150))
                            }
                        }
                    }

                    withContext(Dispatchers.Main) {
                        isImportingMedia = false
                        if (extractedFrames.isNotEmpty()) {
                            pushUndo()
                            frames = extractedFrames
                            activeFrameIdx = 0
                            previewFrameIdx = 0
                            isPlaying = true
                            Toast.makeText(context, "Imported ${extractedFrames.size} frames into Pixel Matrix! 🎞️", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "Could not extract frames from selected media", Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        isImportingMedia = false
                        Toast.makeText(context, "Import failed: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    // Timer for playback animation - sequentially advances frames one by one
    LaunchedEffect(isPlaying, frames.size, targetFps, isLooping) {
        if (isPlaying && frames.size > 1) {
            var curr = activeFrameIdx.coerceIn(0, frames.size - 1)
            var lastEmitted = curr
            while (isActive) {
                if (activeFrameIdx != lastEmitted) {
                    curr = activeFrameIdx.coerceIn(0, frames.size - 1)
                }

                val frameDur = frames.getOrNull(curr)?.durationMs ?: (if (targetFps > 0) 1000 / targetFps else 100)
                val delayMs = frameDur.toLong().coerceIn(16L, 2000L)
                delay(delayMs)
                if (frames.isEmpty()) break

                val nextIdx = curr + 1
                if (nextIdx >= frames.size) {
                    if (isLooping) {
                        curr = 0
                        lastEmitted = 0
                        activeFrameIdx = 0
                        previewFrameIdx = 0
                    } else {
                        isPlaying = false
                        break
                    }
                } else {
                    curr = nextIdx
                    lastEmitted = nextIdx
                    activeFrameIdx = nextIdx
                    previewFrameIdx = nextIdx
                }
            }
        }
    }

    // Export Code View Dialog
    var showExportCodeDialog by remember { mutableStateOf(false) }
    var exportedCodeText by remember { mutableStateOf("") }
    var exportTitle by remember { mutableStateOf("") }

    // Live Preview centered onto 240x240 TFT
    val previewBitmap = remember(frames, previewFrameIdx, canvasWidth, canvasHeight) {
        if (frames.isNotEmpty()) {
            val fIdx = previewFrameIdx.coerceIn(0, frames.size - 1)
            val centered = PixelMatrixFaceData.renderFaceToTft240(frames[fIdx].pixels, canvasWidth, canvasHeight, 240)
            val quantized = Rgb565Engine.quantizePixelsToRgb565(centered, dither = false, 240, 240)
            Rgb565Engine.pixelsToBitmap(quantized, 240, 240)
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
            // ----------------------------------------------------
            // 1. HEADER & DIMENSIONS
            // ----------------------------------------------------
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = primaryPurple.copy(alpha = 0.2f),
                    modifier = Modifier.size(38.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("🤖", fontSize = 20.sp)
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Pixel Matrix Face Designer",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Text(
                        text = "${canvasWidth}×${canvasHeight} Turquoise Matrix · 2:1 Aspect Ratio",
                        fontSize = 11.sp,
                        color = textColor.copy(alpha = 0.7f)
                    )
                }

                // Canvas Dimension Settings Pill
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isDarkMode) Color(0xFF322646) else Color(0xFFEDE3FD),
                    border = BorderStroke(1.dp, borderColor),
                    modifier = Modifier.clickable { showDimensionDialog = true }
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Filled.AspectRatio, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("${canvasWidth}×${canvasHeight}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // ----------------------------------------------------
            // 2. QUICK EXPRESSION & REFERENCE FACE PRESETS
            // ----------------------------------------------------
            Text("Robot Face Presets & Expression Generators:", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = textColor)
            Spacer(Modifier.height(6.dp))
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                item {
                    // Reference Cyber Cyan Face (matching user image)
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color.Black,
                        border = BorderStroke(1.5.dp, Color(0xFF00E5FF)),
                        modifier = Modifier.clickable {
                            pushUndo()
                            faceTheme = FaceTheme.CYAN_ON_BLACK
                            selectedColor = PixelMatrixFaceData.COLOR_CYAN_PUPIL
                            frames = listOf(
                                AnimationFrame(
                                    pixels = PixelMatrixFaceData.renderReferenceFace(canvasWidth, canvasHeight, theme = FaceTheme.CYAN_ON_BLACK),
                                    durationMs = 250
                                )
                            )
                            activeFrameIdx = 0
                            Toast.makeText(context, "Loaded Cyber Cyan Reference Face! 🤖", Toast.LENGTH_SHORT).show()
                        }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text("★ Cyber Cyan Face", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF))
                        }
                    }
                }

                item {
                    // Classic Turquoise Theme
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xFF00E5D0),
                        border = BorderStroke(1.5.dp, Color(0xFF006D68)),
                        modifier = Modifier.clickable {
                            pushUndo()
                            faceTheme = FaceTheme.TURQUOISE_CLASSIC
                            selectedColor = PixelMatrixFaceData.COLOR_ROBOT_BLACK
                            frames = listOf(
                                AnimationFrame(
                                    pixels = PixelMatrixFaceData.renderReferenceFace(canvasWidth, canvasHeight, theme = FaceTheme.TURQUOISE_CLASSIC),
                                    durationMs = 250
                                )
                            )
                            activeFrameIdx = 0
                            Toast.makeText(context, "Loaded Classic Turquoise Face!", Toast.LENGTH_SHORT).show()
                        }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text("Turquoise Theme", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                        }
                    }
                }

                // Import GIF or Video directly into pixel matrix
                item {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = primaryPurple,
                        border = BorderStroke(1.5.dp, lightPurpleAccent),
                        modifier = Modifier.clickable { faceMediaPicker.launch("*/*") }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Filled.CloudUpload, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("📥 Upload GIF / Video", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        }
                    }
                }

                // Invert GIF color toggle
                item {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (mediaInvertColors) Color(0xFF332746) else Color.Transparent,
                        border = BorderStroke(1.dp, if (mediaInvertColors) Color(0xFF00E5FF) else borderColor),
                        modifier = Modifier.clickable {
                            mediaInvertColors = !mediaInvertColors
                            Toast.makeText(context, "GIF Invert: ${if (mediaInvertColors) "ON (Inverts dark/light)" else "OFF"}", Toast.LENGTH_SHORT).show()
                        }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Filled.InvertColors, contentDescription = null, tint = if (mediaInvertColors) Color(0xFF00E5FF) else textColor, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Invert: ${if (mediaInvertColors) "ON" else "OFF"}", fontSize = 10.sp, color = if (mediaInvertColors) Color(0xFF00E5FF) else textColor)
                        }
                    }
                }

                // Expression Animation Generators
                item {
                    ExpressionPresetChip("👁️ Blink", primaryPurple, textColor, isDarkMode) {
                        pushUndo()
                        frames = PixelMatrixFaceData.generateBlinkAnimation(canvasWidth, canvasHeight, theme = faceTheme)
                        activeFrameIdx = 0
                        Toast.makeText(context, "Generated 5-Frame Eye Blink Cycle!", Toast.LENGTH_SHORT).show()
                    }
                }
                item {
                    ExpressionPresetChip("👀 Look L/R", primaryPurple, textColor, isDarkMode) {
                        pushUndo()
                        frames = PixelMatrixFaceData.generateLookAroundAnimation(canvasWidth, canvasHeight, theme = faceTheme)
                        activeFrameIdx = 0
                        Toast.makeText(context, "Generated 7-Frame Look Around Animation!", Toast.LENGTH_SHORT).show()
                    }
                }
                item {
                    ExpressionPresetChip("↕️ Look Up/Down", primaryPurple, textColor, isDarkMode) {
                        pushUndo()
                        frames = PixelMatrixFaceData.generateUpDownAnimation(canvasWidth, canvasHeight, theme = faceTheme)
                        activeFrameIdx = 0
                        Toast.makeText(context, "Generated 5-Frame Look Up/Down Animation!", Toast.LENGTH_SHORT).show()
                    }
                }
                item {
                    ExpressionPresetChip("😄 Happy", primaryPurple, textColor, isDarkMode) {
                        pushUndo()
                        frames = PixelMatrixFaceData.generateHappyAnimation(canvasWidth, canvasHeight, theme = faceTheme)
                        activeFrameIdx = 0
                        Toast.makeText(context, "Generated Happy Face Expression!", Toast.LENGTH_SHORT).show()
                    }
                }
                item {
                    ExpressionPresetChip("😢 Sad", primaryPurple, textColor, isDarkMode) {
                        pushUndo()
                        frames = PixelMatrixFaceData.generateSadAnimation(canvasWidth, canvasHeight, theme = faceTheme)
                        activeFrameIdx = 0
                        Toast.makeText(context, "Generated Sad Face Expression!", Toast.LENGTH_SHORT).show()
                    }
                }
                item {
                    ExpressionPresetChip("😡 Angry", primaryPurple, textColor, isDarkMode) {
                        pushUndo()
                        frames = PixelMatrixFaceData.generateAngryAnimation(canvasWidth, canvasHeight, theme = faceTheme)
                        activeFrameIdx = 0
                        Toast.makeText(context, "Generated Angry Face Expression!", Toast.LENGTH_SHORT).show()
                    }
                }
                item {
                    ExpressionPresetChip("😴 Sleeping", primaryPurple, textColor, isDarkMode) {
                        pushUndo()
                        frames = PixelMatrixFaceData.generateSleepingAnimation(canvasWidth, canvasHeight, theme = faceTheme)
                        activeFrameIdx = 0
                        Toast.makeText(context, "Generated Sleeping Face Expression!", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            if (isImportingMedia) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                    color = primaryPurple
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = importStatusText.ifBlank { "Processing media..." },
                    fontSize = 11.sp,
                    color = primaryPurple,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(Modifier.height(14.dp))

            // ----------------------------------------------------
            // 3. DRAWING TOOLS & PALETTE TOOLBAR
            // ----------------------------------------------------
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(FaceDesignerTool.entries.size) { idx ->
                    val tool = FaceDesignerTool.entries[idx]
                    val isSel = currentTool == tool
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                        border = BorderStroke(1.dp, if (isSel) primaryPurple else borderColor),
                        modifier = Modifier.clickable { currentTool = tool }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(tool.icon, fontSize = 12.sp)
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = tool.title,
                                fontSize = 11.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSel) Color.White else textColor
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // Palette Chips & Undo/Redo/Grid Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Color swatches
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PixelMatrixFaceData.MATRIX_PALETTE.forEach { colorInt ->
                        val isSel = selectedColor == colorInt
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(Color(colorInt))
                                .border(
                                    width = if (isSel) 2.5.dp else 1.dp,
                                    color = if (isSel) primaryPurple else Color.Gray,
                                    shape = CircleShape
                                )
                                .clickable { selectedColor = colorInt }
                        )
                    }
                }

                // Grid toggle
                IconButton(
                    onClick = { showGrid = !showGrid },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = if (showGrid) Icons.Filled.GridOn else Icons.Filled.GridOff,
                        contentDescription = "Toggle Grid",
                        tint = if (showGrid) primaryPurple else Color.Gray,
                        modifier = Modifier.size(18.dp)
                    )
                }

                // Undo
                IconButton(
                    onClick = { handleUndo() },
                    enabled = undoStack.isNotEmpty(),
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo", tint = if (undoStack.isNotEmpty()) primaryPurple else Color.Gray, modifier = Modifier.size(18.dp))
                }

                // Redo
                IconButton(
                    onClick = { handleRedo() },
                    enabled = redoStack.isNotEmpty(),
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "Redo", tint = if (redoStack.isNotEmpty()) primaryPurple else Color.Gray, modifier = Modifier.size(18.dp))
                }
            }

            // Polygon completion bar if in Polygon mode
            if (currentTool == FaceDesignerTool.POLYGON) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF332746), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Polygon Points: ${polygonVertices.size} (tap canvas to add)",
                        fontSize = 11.sp,
                        color = Color.White
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = {
                                if (polygonVertices.size >= 3) {
                                    pushUndo()
                                    val px = currentFrame.pixels.clone()
                                    PixelMatrixFaceData.drawFilledPolygon(px, canvasWidth, canvasHeight, polygonVertices.toList(), selectedColor)
                                    updateCurrentPixels(px)
                                    polygonVertices.clear()
                                } else {
                                    Toast.makeText(context, "Need at least 3 points for a polygon", Toast.LENGTH_SHORT).show()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(6.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                        ) {
                            Text("Fill Polygon", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = { polygonVertices.clear() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.5f))
                        ) {
                            Text("Reset", fontSize = 11.sp, color = Color.White)
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // ----------------------------------------------------
            // 4. INTERACTIVE PIXEL MATRIX CANVAS
            // ----------------------------------------------------
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF0F0B18))
                    .border(1.dp, borderColor, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(currentFrame, currentTool, selectedColor, zoomScale, panOffset) {
                            detectTapGestures { offset ->
                                val (pxX, pxY) = screenOffsetToPixel(offset, size.width.toFloat(), size.height.toFloat(), canvasWidth, canvasHeight, zoomScale, panOffset)
                                if (pxX in 0 until canvasWidth && pxY in 0 until canvasHeight) {
                                    val bgErase = if (faceTheme == FaceTheme.CYAN_ON_BLACK) PixelMatrixFaceData.COLOR_ROBOT_BLACK else PixelMatrixFaceData.COLOR_TURQUOISE
                                    when (currentTool) {
                                        FaceDesignerTool.PENCIL -> {
                                            pushUndo()
                                            val px = currentFrame.pixels.clone()
                                            PixelMatrixFaceData.setPixel(px, canvasWidth, canvasHeight, pxX, pxY, selectedColor)
                                            updateCurrentPixels(px)
                                        }
                                        FaceDesignerTool.ERASER -> {
                                            pushUndo()
                                            val px = currentFrame.pixels.clone()
                                            PixelMatrixFaceData.setPixel(px, canvasWidth, canvasHeight, pxX, pxY, bgErase)
                                            updateCurrentPixels(px)
                                        }
                                        FaceDesignerTool.BUCKET -> {
                                            pushUndo()
                                            val px = currentFrame.pixels.clone()
                                            PixelMatrixFaceData.floodFill(px, canvasWidth, canvasHeight, pxX, pxY, selectedColor)
                                            updateCurrentPixels(px)
                                        }
                                        FaceDesignerTool.POLYGON -> {
                                            polygonVertices.add(MatrixPoint(pxX, pxY))
                                        }
                                        else -> {}
                                    }
                                }
                            }
                        }
                        .pointerInput(currentFrame, currentTool, selectedColor, zoomScale, panOffset) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    val (pxX, pxY) = screenOffsetToPixel(offset, size.width.toFloat(), size.height.toFloat(), canvasWidth, canvasHeight, zoomScale, panOffset)
                                    shapeStartPoint = Pair(pxX, pxY)
                                    shapeCurrentPoint = Pair(pxX, pxY)
                                    if (currentTool == FaceDesignerTool.PENCIL || currentTool == FaceDesignerTool.ERASER) {
                                        pushUndo()
                                    }
                                },
                                onDrag = { change, _ ->
                                    change.consume()
                                    val (pxX, pxY) = screenOffsetToPixel(change.position, size.width.toFloat(), size.height.toFloat(), canvasWidth, canvasHeight, zoomScale, panOffset)
                                    shapeCurrentPoint = Pair(pxX, pxY)
                                    val bgErase = if (faceTheme == FaceTheme.CYAN_ON_BLACK) PixelMatrixFaceData.COLOR_ROBOT_BLACK else PixelMatrixFaceData.COLOR_TURQUOISE

                                    if (currentTool == FaceDesignerTool.PENCIL) {
                                        val px = currentFrame.pixels.clone()
                                        PixelMatrixFaceData.setPixel(px, canvasWidth, canvasHeight, pxX, pxY, selectedColor)
                                        updateCurrentPixels(px)
                                    } else if (currentTool == FaceDesignerTool.ERASER) {
                                        val px = currentFrame.pixels.clone()
                                        PixelMatrixFaceData.setPixel(px, canvasWidth, canvasHeight, pxX, pxY, bgErase)
                                        updateCurrentPixels(px)
                                    }
                                },
                                onDragEnd = {
                                    val start = shapeStartPoint
                                    val end = shapeCurrentPoint
                                    if (start != null && end != null) {
                                        when (currentTool) {
                                            FaceDesignerTool.LINE -> {
                                                pushUndo()
                                                val px = currentFrame.pixels.clone()
                                                PixelMatrixFaceData.drawLine(px, canvasWidth, canvasHeight, start.first, start.second, end.first, end.second, selectedColor, 1)
                                                updateCurrentPixels(px)
                                            }
                                            FaceDesignerTool.RECT -> {
                                                pushUndo()
                                                val px = currentFrame.pixels.clone()
                                                PixelMatrixFaceData.drawRect(px, canvasWidth, canvasHeight, start.first, start.second, end.first - start.first, end.second - start.second, selectedColor, filled = false)
                                                updateCurrentPixels(px)
                                            }
                                            FaceDesignerTool.RECT_FILLED -> {
                                                pushUndo()
                                                val px = currentFrame.pixels.clone()
                                                PixelMatrixFaceData.drawRect(px, canvasWidth, canvasHeight, start.first, start.second, end.first - start.first, end.second - start.second, selectedColor, filled = true)
                                                updateCurrentPixels(px)
                                            }
                                            FaceDesignerTool.CIRCLE -> {
                                                pushUndo()
                                                val px = currentFrame.pixels.clone()
                                                val r = hypot((end.first - start.first).toFloat(), (end.second - start.second).toFloat()).roundToInt()
                                                PixelMatrixFaceData.drawCircle(px, canvasWidth, canvasHeight, start.first, start.second, r, selectedColor, filled = false)
                                                updateCurrentPixels(px)
                                            }
                                            FaceDesignerTool.CIRCLE_FILLED -> {
                                                pushUndo()
                                                val px = currentFrame.pixels.clone()
                                                val r = hypot((end.first - start.first).toFloat(), (end.second - start.second).toFloat()).roundToInt()
                                                PixelMatrixFaceData.drawCircle(px, canvasWidth, canvasHeight, start.first, start.second, r, selectedColor, filled = true)
                                                updateCurrentPixels(px)
                                            }
                                            else -> {}
                                        }
                                    }
                                    shapeStartPoint = null
                                    shapeCurrentPoint = null
                                }
                            )
                        }
                ) {
                    val boxW = size.width
                    val boxH = size.height

                    val baseCellW = boxW / canvasWidth
                    val baseCellH = boxH / canvasHeight
                    val baseCell = min(baseCellW, baseCellH)
                    val cellSize = baseCell * zoomScale

                    val totalRenderW = canvasWidth * cellSize
                    val totalRenderH = canvasHeight * cellSize
                    val startX = (boxW - totalRenderW) / 2f + panOffset.x
                    val startY = (boxH - totalRenderH) / 2f + panOffset.y

                    // 1. Draw matrix pixels as LED dots (rounded squares with gap = pixel-matrix look)
                    val pxArray = currentFrame.pixels
                    // Gap fraction: 15% of cellSize is gap, 85% is the lit dot
                    val gapFraction = if (cellSize >= 4f) 0.15f else 0.08f
                    val dotSize = cellSize * (1f - gapFraction)
                    val halfGap = cellSize * gapFraction / 2f
                    val cornerRadius = (dotSize * 0.25f).coerceAtLeast(1f)

                    for (y in 0 until canvasHeight) {
                        for (x in 0 until canvasWidth) {
                            val colorInt = pxArray[y * canvasWidth + x]
                            val dotLeft = startX + x * cellSize + halfGap
                            val dotTop  = startY + y * cellSize + halfGap
                            drawRoundRect(
                                color = Color(colorInt),
                                topLeft = Offset(dotLeft, dotTop),
                                size = Size(dotSize, dotSize),
                                cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius)
                            )
                        }
                    }

                    // 2. Dark matrix background gaps (the lines between dots are the background)
                    // No explicit grid lines needed — the gaps between rounded rects provide the matrix look.
                    // But keep optional fine grid overlay for editing precision:
                    if (showGrid && cellSize >= 6f) {
                        val gridColor = Color(PixelMatrixFaceData.COLOR_DARK_TEAL).copy(alpha = 0.30f)
                        for (x in 0..canvasWidth) {
                            val gx = startX + x * cellSize
                            drawLine(gridColor, Offset(gx, startY), Offset(gx, startY + totalRenderH), strokeWidth = 0.6f)
                        }
                        for (y in 0..canvasHeight) {
                            val gy = startY + y * cellSize
                            drawLine(gridColor, Offset(startX, gy), Offset(startX + totalRenderW, gy), strokeWidth = 0.6f)
                        }
                    }

                    // 3. Draw polygon vertices connecting lines
                    if (polygonVertices.isNotEmpty()) {
                        val polyColor = Color(PixelMatrixFaceData.COLOR_CYAN_PUPIL)
                        for (i in polygonVertices.indices) {
                            val p1 = polygonVertices[i]
                            val p2 = polygonVertices[(i + 1) % polygonVertices.size]
                            val x1 = startX + (p1.x + 0.5f) * cellSize
                            val y1 = startY + (p1.y + 0.5f) * cellSize
                            val x2 = startX + (p2.x + 0.5f) * cellSize
                            val y2 = startY + (p2.y + 0.5f) * cellSize
                            drawLine(polyColor, Offset(x1, y1), Offset(x2, y2), strokeWidth = 2f)
                            drawCircle(Color.White, radius = 4f, center = Offset(x1, y1))
                        }
                    }
                }
            }

            // Zoom and Pan Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Zoom: ${String.format(Locale.ROOT, "%.1f", zoomScale)}x", fontSize = 11.sp, color = textColor)
                    Spacer(Modifier.width(8.dp))
                    IconButton(onClick = { zoomScale = (zoomScale - 0.5f).coerceAtLeast(1.0f) }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.ZoomOut, contentDescription = "Zoom Out", tint = primaryPurple, modifier = Modifier.size(16.dp))
                    }
                    IconButton(onClick = { zoomScale = (zoomScale + 0.5f).coerceAtMost(10.0f) }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.ZoomIn, contentDescription = "Zoom In", tint = primaryPurple, modifier = Modifier.size(16.dp))
                    }
                    TextButton(onClick = { zoomScale = 4.0f; panOffset = Offset.Zero }) {
                        Text("Reset", fontSize = 11.sp, color = primaryPurple)
                    }
                }

                TextButton(
                    onClick = {
                        pushUndo()
                        val bgClear = if (faceTheme == FaceTheme.CYAN_ON_BLACK) PixelMatrixFaceData.COLOR_ROBOT_BLACK else PixelMatrixFaceData.COLOR_TURQUOISE
                        updateCurrentPixels(PixelMatrixFaceData.createBlankCanvas(canvasWidth, canvasHeight, bgClear))
                    }
                ) {
                    Icon(Icons.Filled.Clear, contentDescription = null, tint = Color.Red.copy(alpha = 0.7f), modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Clear Frame", fontSize = 11.sp, color = Color.Red.copy(alpha = 0.7f))
                }
            }

            Spacer(Modifier.height(14.dp))

            // ----------------------------------------------------
            // 5. FRAME-BY-FRAME TIMELINE EDITOR
            // ----------------------------------------------------
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Frame Timeline (${frames.size} frames):", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = textColor)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(
                        onClick = {
                            val newF = currentFrame.copy(id = java.util.UUID.randomUUID().toString())
                            val updated = frames.toMutableList()
                            updated.add(activeFrameIdx + 1, newF)
                            frames = updated
                            activeFrameIdx++
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        shape = RoundedCornerShape(6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                    ) {
                        Text("+ Dup", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = {
                            val bgAdd = if (faceTheme == FaceTheme.CYAN_ON_BLACK) PixelMatrixFaceData.COLOR_ROBOT_BLACK else PixelMatrixFaceData.COLOR_TURQUOISE
                            val blank = AnimationFrame(pixels = PixelMatrixFaceData.createBlankCanvas(canvasWidth, canvasHeight, bgAdd))
                            val updated = frames.toMutableList()
                            updated.add(activeFrameIdx + 1, blank)
                            frames = updated
                            activeFrameIdx++
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        shape = RoundedCornerShape(6.dp),
                        border = BorderStroke(1.dp, borderColor)
                    ) {
                        Text("+ Add", fontSize = 10.sp, color = primaryPurple)
                    }
                    if (frames.size > 1) {
                        OutlinedButton(
                            onClick = {
                                val updated = frames.toMutableList()
                                updated.removeAt(activeFrameIdx)
                                frames = updated
                                activeFrameIdx = activeFrameIdx.coerceIn(0, frames.size - 1)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(1.dp, Color.Red.copy(alpha = 0.6f))
                        ) {
                            Text("Del", fontSize = 10.sp, color = Color.Red)
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            // Horizontal Frame Thumbnails
            LazyRow(
                state = timelineListState,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                itemsIndexed(frames) { idx, frame ->
                    val isSelected = idx == activeFrameIdx
                    val frameBmp = remember(frame.pixels, canvasWidth, canvasHeight) {
                        Rgb565Engine.pixelsToBitmap(frame.pixels, canvasWidth, canvasHeight)
                    }

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.clickable { activeFrameIdx = idx }
                    ) {
                        Box(
                            modifier = Modifier
                                .width(64.dp)
                                .height(32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .border(
                                    width = if (isSelected) 2.dp else 1.dp,
                                    color = if (isSelected) primaryPurple else borderColor,
                                    shape = RoundedCornerShape(6.dp)
                                )
                        ) {
                            Image(
                                bitmap = frameBmp.asImageBitmap(),
                                contentDescription = "Frame $idx",
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "#${idx + 1}",
                            fontSize = 10.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSelected) primaryPurple else textColor.copy(alpha = 0.6f)
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // ----------------------------------------------------
            // 6. REALISTIC ST7789 TFT DISPLAY PREVIEW (240×240)
            // ----------------------------------------------------
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text("Realistic ST7789 TFT Mockup (240×240):", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
                    Text("Preserves 2:1 ratio · Centered vertically at 240×120", fontSize = 10.sp, color = textColor.copy(alpha = 0.7f))
                }
                TextButton(onClick = { showFullscreenPreview = true }) {
                    Icon(Icons.Filled.Fullscreen, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Full Screen", fontSize = 11.sp, color = primaryPurple)
                }
            }

            Spacer(Modifier.height(8.dp))

            // Bezel Preview Box
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(230.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = Color(0xFF15181E),
                    border = BorderStroke(2.dp, Color(0xFF2E3440)),
                    shadowElevation = 8.dp,
                    modifier = Modifier.size(210.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        // Display Screen (240x240 aspect inside bezel)
                        Box(
                            modifier = Modifier
                                .size(175.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF001513))
                        ) {
                            if (previewBitmap != null) {
                                Image(
                                    bitmap = previewBitmap.asImageBitmap(),
                                    contentDescription = "TFT 240x240 Centered Face",
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }

                        // Hardware logo & LED indicator
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (isPlaying) Color(0xFF00E5D0) else Color.Gray)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("LoveBot ST7789 TFT", fontSize = 8.sp, color = Color(0xFF8892B0), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // Playback Controls (Play/Pause, FPS slider, Loop)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        if (!isPlaying && frames.isNotEmpty()) {
                            if (activeFrameIdx >= frames.size - 1) {
                                activeFrameIdx = 0
                                previewFrameIdx = 0
                            }
                        }
                        isPlaying = !isPlaying
                    },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.PauseCircle else Icons.Filled.PlayCircle,
                        contentDescription = "Play/Pause",
                        tint = primaryPurple,
                        modifier = Modifier.size(28.dp)
                    )
                }

                Text("$targetFps FPS", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = textColor)
                Spacer(Modifier.width(6.dp))
                Slider(
                    value = targetFps.toFloat(),
                    onValueChange = { targetFps = it.toInt().coerceIn(1, 60) },
                    valueRange = 1f..60f,
                    modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(thumbColor = primaryPurple, activeTrackColor = primaryPurple)
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Loop", fontSize = 11.sp, color = textColor)
                    Spacer(Modifier.width(4.dp))
                    Switch(
                        checked = isLooping,
                        onCheckedChange = { isLooping = it },
                        modifier = Modifier.scale(0.8f)
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            // ----------------------------------------------------
            // 7. EXPORT & ARDUINO CODE GENERATOR
            // ----------------------------------------------------
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        val arduinoCode = PixelMatrixFaceData.generateArduinoFirmware(
                            frames = frames,
                            faceWidth = canvasWidth,
                            faceHeight = canvasHeight,
                            targetWidth = 240,
                            targetHeight = 240,
                            fps = targetFps,
                            loop = isLooping
                        )
                        exportedCodeText = arduinoCode
                        exportTitle = "ESP32-S3 + ST7789 Arduino Firmware (.ino)"
                        showExportCodeDialog = true
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Icon(Icons.Filled.Code, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Arduino C++", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }

                Button(
                    onClick = {
                        try {
                            val gifBytes = GifEncoder.encodeAnimationFrames(
                                frames = frames,
                                width = canvasWidth,
                                height = canvasHeight,
                                loop = isLooping
                            )
                            val cacheFile = File(context.cacheDir, "lovebot_pixel_face.gif")
                            cacheFile.writeBytes(gifBytes)
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", cacheFile)
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "image/gif"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(sendIntent, "Share Face Animated GIF"))
                        } catch (e: Exception) {
                            Toast.makeText(context, "Export GIF error: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF))
                ) {
                    Icon(Icons.Filled.Gif, contentDescription = null, tint = Color.Black, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Export GIF", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                }

                Button(
                    onClick = {
                        // Push animation into active project in LoveBot Studio
                        val proj = AnimationProject(
                            name = "LoveBot_Pixel_Face",
                            config = DisplayConfig(width = 240, height = 240, fps = targetFps, loop = isLooping),
                            frames = frames.map { f ->
                                val centered240 = PixelMatrixFaceData.renderFaceToTft240(f.pixels, canvasWidth, canvasHeight, 240)
                                AnimationFrame(pixels = centered240, durationMs = f.durationMs)
                            }
                        )
                        onPushToStudio(proj)
                        Toast.makeText(context, "Transferred ${frames.size} Face Frames to Studio! 🎉", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00B4D8))
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Push to Studio", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // FULL-SCREEN TFT PREVIEW DIALOG
    // -----------------------------------------------------------------
    if (showFullscreenPreview) {
        Dialog(
            onDismissRequest = { showFullscreenPreview = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                if (previewBitmap != null) {
                    Image(
                        bitmap = previewBitmap.asImageBitmap(),
                        contentDescription = "Fullscreen Face Preview",
                        modifier = Modifier
                            .fillMaxWidth(0.95f)
                            .aspectRatio(1.0f)
                            .clip(RoundedCornerShape(12.dp))
                    )
                }

                IconButton(
                    onClick = { showFullscreenPreview = false },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(16.dp)
                        .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // EXPORT CODE VIEWER DIALOG
    // -----------------------------------------------------------------
    if (showExportCodeDialog) {
        AlertDialog(
            onDismissRequest = { showExportCodeDialog = false },
            title = {
                Text(exportTitle, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = exportedCodeText,
                        onValueChange = {},
                        readOnly = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(280.dp),
                        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = primaryPurple,
                            unfocusedBorderColor = borderColor
                        )
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        clipboardManager.setText(AnnotatedString(exportedCodeText))
                        Toast.makeText(context, "Code copied to clipboard! 📋", Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Copy Code")
                }
            },
            dismissButton = {
                TextButton(onClick = { showExportCodeDialog = false }) {
                    Text("Close", color = textColor)
                }
            }
        )
    }

    // -----------------------------------------------------------------
    // CUSTOM CANVAS DIMENSIONS DIALOG
    // -----------------------------------------------------------------
    if (showDimensionDialog) {
        AlertDialog(
            onDismissRequest = { showDimensionDialog = false },
            title = {
                Text("Canvas Dimensions", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = primaryPurple)
            },
            text = {
                Column {
                    Text("Reference resolution is 120×60 (2:1 aspect ratio).", fontSize = 11.sp, color = textColor)
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(Pair(120, 60), Pair(240, 120), Pair(60, 30), Pair(80, 40)).forEach { (pw, ph) ->
                            OutlinedButton(
                                onClick = {
                                    canvasWidth = pw
                                    canvasHeight = ph
                                    widthInput = pw.toString()
                                    heightInput = ph.toString()
                                    frames = listOf(AnimationFrame(pixels = PixelMatrixFaceData.renderReferenceFace(pw, ph)))
                                    activeFrameIdx = 0
                                    showDimensionDialog = false
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("${pw}×${ph}", fontSize = 10.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = widthInput,
                            onValueChange = { widthInput = it },
                            label = { Text("Width") },
                            modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        OutlinedTextField(
                            value = heightInput,
                            onValueChange = { heightInput = it },
                            label = { Text("Height") },
                            modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val nw = widthInput.toIntOrNull() ?: 120
                        val nh = heightInput.toIntOrNull() ?: 60
                        if (nw in 16..480 && nh in 16..480) {
                            canvasWidth = nw
                            canvasHeight = nh
                            frames = listOf(AnimationFrame(pixels = PixelMatrixFaceData.renderReferenceFace(nw, nh)))
                            activeFrameIdx = 0
                            showDimensionDialog = false
                        } else {
                            Toast.makeText(context, "Dimensions must be between 16 and 480", Toast.LENGTH_SHORT).show()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Text("Apply")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDimensionDialog = false }) {
                    Text("Cancel", color = textColor)
                }
            }
        )
    }
}

@Composable
private fun ExpressionPresetChip(
    label: String,
    primaryColor: Color,
    textColor: Color,
    isDarkMode: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD),
        border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.5f)),
        modifier = Modifier.clickable { onClick() }
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = textColor,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

private fun screenOffsetToPixel(
    screenOffset: Offset,
    boxWidth: Float,
    boxHeight: Float,
    canvasWidth: Int,
    canvasHeight: Int,
    zoomScale: Float,
    panOffset: Offset
): Pair<Int, Int> {
    val baseCellW = boxWidth / canvasWidth
    val baseCellH = boxHeight / canvasHeight
    val baseCell = min(baseCellW, baseCellH)
    val cellSize = baseCell * zoomScale

    val totalRenderW = canvasWidth * cellSize
    val totalRenderH = canvasHeight * cellSize
    val startX = (boxWidth - totalRenderW) / 2f + panOffset.x
    val startY = (boxHeight - totalRenderH) / 2f + panOffset.y

    val px = ((screenOffset.x - startX) / cellSize).toInt()
    val py = ((screenOffset.y - startY) / cellSize).toInt()
    return Pair(px, py)
}

private fun Modifier.scale(scale: Float): Modifier = this.then(
    Modifier.graphicsLayer(scaleX = scale, scaleY = scale)
)
