package com.lovebot.connect.studio.ui

import android.graphics.Paint
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.DEFAULT_STUDIO_PALETTE
import com.lovebot.connect.studio.model.DisplayConfig
import com.lovebot.connect.studio.model.ToolType
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
fun DrawingEditorView(
    activeFrame: AnimationFrame,
    config: DisplayConfig,
    onFrameUpdate: (AnimationFrame) -> Unit,
    modifier: Modifier = Modifier,
    isDarkMode: Boolean = true
) {
    val primaryPurple = Color(0xFF6745A5)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)

    var currentTool by remember { mutableStateOf(ToolType.PENCIL) }
    var selectedColor by remember { mutableIntStateOf(0xFFFF0055.toInt()) }
    var brushSize by remember { mutableIntStateOf(1) } // 1, 2, 3, 4
    var zoomLevel by remember { mutableFloatStateOf(1.0f) } // 1.0f .. 8.0f
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    // Undo / Redo history stack
    val undoStack = remember { ArrayDeque<IntArray>(30) }
    val redoStack = remember { ArrayDeque<IntArray>(30) }

    // Drag start coordinates for geometric tools (Line, Rect, Circle)
    var dragStartPoint by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var dragCurrentPoint by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    // Text tool dialog
    var showTextDialog by remember { mutableStateOf(false) }
    var textInput by remember { mutableStateOf("LoveBot") }
    var showColorPickerDialog by remember { mutableStateOf(false) }

    fun pushUndo() {
        if (undoStack.size >= 30) undoStack.removeFirst()
        undoStack.addLast(activeFrame.pixels.clone())
        redoStack.clear()
    }

    fun handleUndo() {
        if (undoStack.isNotEmpty()) {
            redoStack.addLast(activeFrame.pixels.clone())
            val prev = undoStack.removeLast()
            onFrameUpdate(activeFrame.copy(pixels = prev))
        }
    }

    fun handleRedo() {
        if (redoStack.isNotEmpty()) {
            undoStack.addLast(activeFrame.pixels.clone())
            val next = redoStack.removeLast()
            onFrameUpdate(activeFrame.copy(pixels = next))
        }
    }

    // Flood fill algorithm
    fun floodFill(startX: Int, startY: Int, targetColor: Int, fillColor: Int) {
        if (targetColor == fillColor) return
        val w = config.width
        val h = config.height
        val px = activeFrame.pixels.clone()
        val queue = ArrayDeque<Pair<Int, Int>>()
        queue.add(Pair(startX, startY))

        while (queue.isNotEmpty()) {
            val (x, y) = queue.removeFirst()
            if (x !in 0 until w || y !in 0 until h) continue
            val idx = y * w + x
            if (px[idx] == targetColor) {
                px[idx] = fillColor
                queue.add(Pair(x + 1, y))
                queue.add(Pair(x - 1, y))
                queue.add(Pair(x, y + 1))
                queue.add(Pair(x, y - 1))
            }
        }
        onFrameUpdate(activeFrame.copy(pixels = px))
    }

    // Draw single pixel with brush size
    fun setPixelWithBrush(px: IntArray, cx: Int, cy: Int, color: Int, size: Int) {
        val w = config.width
        val h = config.height
        val radius = (size - 1) / 2
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                val nx = cx + dx
                val ny = cy + dy
                if (nx in 0 until w && ny in 0 until h) {
                    px[ny * w + nx] = color
                }
            }
        }
    }

    // Bresenham line
    fun drawLine(px: IntArray, x0: Int, y0: Int, x1: Int, y1: Int, color: Int, size: Int) {
        var cx0 = x0
        var cy0 = y0
        val dx = abs(x1 - cx0)
        val dy = abs(y1 - cy0)
        val sx = if (cx0 < x1) 1 else -1
        val sy = if (cy0 < y1) 1 else -1
        var err = dx - dy

        while (true) {
            setPixelWithBrush(px, cx0, cy0, color, size)
            if (cx0 == x1 && cy0 == y1) break
            val e2 = 2 * err
            if (e2 > -dy) {
                err -= dy
                cx0 += sx
            }
            if (e2 < dx) {
                err += dx
                cy0 += sy
            }
        }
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
                .padding(14.dp)
        ) {
            // Toolbar row 1: Undo, Redo, Zoom, Clear
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { handleUndo() },
                    enabled = undoStack.isNotEmpty(),
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.Undo,
                        contentDescription = "Undo",
                        tint = if (undoStack.isNotEmpty()) primaryPurple else Color.Gray,
                        modifier = Modifier.size(18.dp)
                    )
                }

                IconButton(
                    onClick = { handleRedo() },
                    enabled = redoStack.isNotEmpty(),
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.Redo,
                        contentDescription = "Redo",
                        tint = if (redoStack.isNotEmpty()) primaryPurple else Color.Gray,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Spacer(Modifier.width(8.dp))

                // Brush Size selector
                Text("Size:", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = textColor)
                Spacer(Modifier.width(4.dp))
                listOf(1, 2, 3, 4).forEach { sz ->
                    val isSel = brushSize == sz
                    Surface(
                        shape = CircleShape,
                        color = if (isSel) primaryPurple else Color.Transparent,
                        border = BorderStroke(1.dp, if (isSel) primaryPurple else borderColor),
                        modifier = Modifier
                            .padding(horizontal = 2.dp)
                            .size(24.dp)
                            .clickable { brushSize = sz }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "$sz",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (isSel) Color.White else textColor
                            )
                        }
                    }
                }

                Spacer(Modifier.weight(1f))

                // Zoom controls
                IconButton(
                    onClick = { zoomLevel = (zoomLevel / 1.5f).coerceAtLeast(1f) },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(Icons.Filled.ZoomOut, contentDescription = "Zoom Out", tint = primaryPurple, modifier = Modifier.size(18.dp))
                }
                Text(
                    text = "${(zoomLevel * 100).toInt()}%",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )
                IconButton(
                    onClick = { zoomLevel = (zoomLevel * 1.5f).coerceAtMost(8f) },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(Icons.Filled.ZoomIn, contentDescription = "Zoom In", tint = primaryPurple, modifier = Modifier.size(18.dp))
                }

                // Clear
                IconButton(
                    onClick = {
                        pushUndo()
                        onFrameUpdate(activeFrame.copy(pixels = IntArray(config.width * config.height) { 0xFF000000.toInt() }))
                    },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(Icons.Filled.DeleteSweep, contentDescription = "Clear Canvas", tint = Color(0xFFFF5252), modifier = Modifier.size(18.dp))
                }
            }

            Spacer(Modifier.height(10.dp))

            // Toolbar row 2: Tool selection chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ToolType.entries.forEach { tool ->
                    val isSel = currentTool == tool
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                        border = if (isSel) null else BorderStroke(1.dp, borderColor),
                        modifier = Modifier.clickable { currentTool = tool }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val icon = when (tool) {
                                ToolType.PENCIL -> Icons.Filled.Edit
                                ToolType.ERASER -> Icons.Filled.AutoFixHigh
                                ToolType.BUCKET -> Icons.Filled.FormatColorFill
                                ToolType.PICKER -> Icons.Filled.Colorize
                                ToolType.LINE -> Icons.Filled.Timeline
                                ToolType.RECTANGLE -> Icons.Filled.CropSquare
                                ToolType.RECTANGLE_FILLED -> Icons.Filled.Square
                                ToolType.CIRCLE -> Icons.Filled.RadioButtonUnchecked
                                ToolType.CIRCLE_FILLED -> Icons.Filled.Circle
                                ToolType.TEXT -> Icons.Filled.TextFields
                                ToolType.MOVE -> Icons.Filled.OpenWith
                                ToolType.SELECT -> Icons.Filled.SelectAll
                            }
                            Icon(
                                icon,
                                contentDescription = tool.title,
                                tint = if (isSel) Color.White else textColor,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = tool.title,
                                fontSize = 11.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                color = if (isSel) Color.White else textColor
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Palette row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Color picker launcher button
                Surface(
                    shape = CircleShape,
                    color = Color(selectedColor),
                    border = BorderStroke(2.dp, Color.White),
                    modifier = Modifier
                        .size(28.dp)
                        .clickable { showColorPickerDialog = true }
                ) {}

                DEFAULT_STUDIO_PALETTE.forEach { colorInt ->
                    val isSelected = selectedColor == colorInt
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(Color(colorInt))
                            .border(
                                width = if (isSelected) 2.5.dp else 1.dp,
                                color = if (isSelected) primaryPurple else Color.Gray.copy(alpha = 0.5f),
                                shape = CircleShape
                            )
                            .clickable { selectedColor = colorInt }
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            // Main Interactive Pixel Canvas
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(280.dp)
                    .background(Color(0xFF0F0B18), RoundedCornerShape(16.dp))
                    .border(1.5.dp, primaryPurple.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                    .clip(RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(currentTool, selectedColor, brushSize, zoomLevel, panOffset) {
                            detectTapGestures { offset ->
                                val w = config.width
                                val h = config.height
                                val canvasW = size.width.toFloat()
                                val canvasH = size.height.toFloat()

                                val scale = min(canvasW / w, canvasH / h) * zoomLevel
                                val ox = (canvasW - w * scale) / 2f + panOffset.x
                                val oy = (canvasH - h * scale) / 2f + panOffset.y

                                val pxX = ((offset.x - ox) / scale).toInt()
                                val pxY = ((offset.y - oy) / scale).toInt()

                                if (pxX in 0 until w && pxY in 0 until h) {
                                    pushUndo()
                                    when (currentTool) {
                                        ToolType.PENCIL -> {
                                            val px = activeFrame.pixels.clone()
                                            setPixelWithBrush(px, pxX, pxY, selectedColor, brushSize)
                                            onFrameUpdate(activeFrame.copy(pixels = px))
                                        }
                                        ToolType.ERASER -> {
                                            val px = activeFrame.pixels.clone()
                                            setPixelWithBrush(px, pxX, pxY, 0xFF000000.toInt(), brushSize)
                                            onFrameUpdate(activeFrame.copy(pixels = px))
                                        }
                                        ToolType.BUCKET -> {
                                            val targetCol = activeFrame.pixels[pxY * w + pxX]
                                            floodFill(pxX, pxY, targetCol, selectedColor)
                                        }
                                        ToolType.PICKER -> {
                                            selectedColor = activeFrame.pixels[pxY * w + pxX]
                                        }
                                        ToolType.TEXT -> {
                                            showTextDialog = true
                                        }
                                        else -> {}
                                    }
                                }
                            }
                        }
                        .pointerInput(currentTool, selectedColor, brushSize, zoomLevel, panOffset) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    val w = config.width
                                    val h = config.height
                                    val canvasW = size.width.toFloat()
                                    val canvasH = size.height.toFloat()

                                    val scale = min(canvasW / w, canvasH / h) * zoomLevel
                                    val ox = (canvasW - w * scale) / 2f + panOffset.x
                                    val oy = (canvasH - h * scale) / 2f + panOffset.y

                                    val pxX = ((offset.x - ox) / scale).toInt()
                                    val pxY = ((offset.y - oy) / scale).toInt()

                                    if (currentTool == ToolType.MOVE) {
                                        // pan
                                    } else {
                                        pushUndo()
                                        dragStartPoint = Pair(pxX, pxY)
                                        dragCurrentPoint = Pair(pxX, pxY)

                                        if (currentTool == ToolType.PENCIL || currentTool == ToolType.ERASER) {
                                            val px = activeFrame.pixels.clone()
                                            val c = if (currentTool == ToolType.PENCIL) selectedColor else 0xFF000000.toInt()
                                            setPixelWithBrush(px, pxX, pxY, c, brushSize)
                                            onFrameUpdate(activeFrame.copy(pixels = px))
                                        }
                                    }
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    if (currentTool == ToolType.MOVE) {
                                        panOffset = Offset(panOffset.x + dragAmount.x, panOffset.y + dragAmount.y)
                                    } else {
                                        val w = config.width
                                        val h = config.height
                                        val canvasW = size.width.toFloat()
                                        val canvasH = size.height.toFloat()

                                        val scale = min(canvasW / w, canvasH / h) * zoomLevel
                                        val ox = (canvasW - w * scale) / 2f + panOffset.x
                                        val oy = (canvasH - h * scale) / 2f + panOffset.y

                                        val pxX = ((change.position.x - ox) / scale).toInt()
                                        val pxY = ((change.position.y - oy) / scale).toInt()

                                        dragCurrentPoint = Pair(pxX, pxY)

                                        if (currentTool == ToolType.PENCIL || currentTool == ToolType.ERASER) {
                                            val start = dragStartPoint ?: Pair(pxX, pxY)
                                            val px = activeFrame.pixels.clone()
                                            val c = if (currentTool == ToolType.PENCIL) selectedColor else 0xFF000000.toInt()
                                            drawLine(px, start.first, start.second, pxX, pxY, c, brushSize)
                                            dragStartPoint = Pair(pxX, pxY)
                                            onFrameUpdate(activeFrame.copy(pixels = px))
                                        }
                                    }
                                },
                                onDragEnd = {
                                    val start = dragStartPoint
                                    val end = dragCurrentPoint
                                    if (start != null && end != null) {
                                        val px = activeFrame.pixels.clone()
                                        val w = config.width
                                        val h = config.height

                                        when (currentTool) {
                                            ToolType.LINE -> {
                                                drawLine(px, start.first, start.second, end.first, end.second, selectedColor, brushSize)
                                                onFrameUpdate(activeFrame.copy(pixels = px))
                                            }
                                            ToolType.RECTANGLE -> {
                                                val x1 = min(start.first, end.first)
                                                val x2 = max(start.first, end.first)
                                                val y1 = min(start.second, end.second)
                                                val y2 = max(start.second, end.second)
                                                drawLine(px, x1, y1, x2, y1, selectedColor, brushSize)
                                                drawLine(px, x2, y1, x2, y2, selectedColor, brushSize)
                                                drawLine(px, x2, y2, x1, y2, selectedColor, brushSize)
                                                drawLine(px, x1, y2, x1, y1, selectedColor, brushSize)
                                                onFrameUpdate(activeFrame.copy(pixels = px))
                                            }
                                            ToolType.RECTANGLE_FILLED -> {
                                                val x1 = min(start.first, end.first).coerceIn(0, w - 1)
                                                val x2 = max(start.first, end.first).coerceIn(0, w - 1)
                                                val y1 = min(start.second, end.second).coerceIn(0, h - 1)
                                                val y2 = max(start.second, end.second).coerceIn(0, h - 1)
                                                for (y in y1..y2) {
                                                    for (x in x1..x2) {
                                                        px[y * w + x] = selectedColor
                                                    }
                                                }
                                                onFrameUpdate(activeFrame.copy(pixels = px))
                                            }
                                            ToolType.CIRCLE, ToolType.CIRCLE_FILLED -> {
                                                val cx = (start.first + end.first) / 2
                                                val cy = (start.second + end.second) / 2
                                                val rx = abs(end.first - start.first) / 2
                                                val ry = abs(end.second - start.second) / 2
                                                val r = max(rx, ry)
                                                for (y in (cy - r)..(cy + r)) {
                                                    for (x in (cx - r)..(cx + r)) {
                                                        if (x in 0 until w && y in 0 until h) {
                                                            val distSq = (x - cx) * (x - cx) + (y - cy) * (y - cy)
                                                            if (currentTool == ToolType.CIRCLE_FILLED) {
                                                                if (distSq <= r * r) px[y * w + x] = selectedColor
                                                            } else {
                                                                if (abs(distSq - r * r) <= r * 2) px[y * w + x] = selectedColor
                                                            }
                                                        }
                                                    }
                                                }
                                                onFrameUpdate(activeFrame.copy(pixels = px))
                                            }
                                            else -> {}
                                        }
                                    }
                                    dragStartPoint = null
                                    dragCurrentPoint = null
                                }
                            )
                        }
                ) {
                    val w = config.width
                    val h = config.height
                    val canvasW = size.width
                    val canvasH = size.height

                    val scale = min(canvasW / w, canvasH / h) * zoomLevel
                    val ox = (canvasW - w * scale) / 2f + panOffset.x
                    val oy = (canvasH - h * scale) / 2f + panOffset.y

                    // Draw canvas background rect
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(ox, oy),
                        size = Size(w * scale, h * scale)
                    )

                    // Draw individual pixels
                    val pW = scale
                    val pH = scale
                    val pixels = activeFrame.pixels

                    for (y in 0 until h) {
                        for (x in 0 until w) {
                            val colorInt = pixels[y * w + x]
                            if (colorInt != 0xFF000000.toInt()) {
                                drawRect(
                                    color = Color(colorInt),
                                    topLeft = Offset(ox + x * pW, oy + y * pH),
                                    size = Size(pW, pH)
                                )
                            }
                        }
                    }

                    // Draw pixel grid when zoomed in (>= 4x)
                    if (zoomLevel >= 3.5f && pW >= 6f) {
                        val gridColor = Color(0x33, 0xFF, 0xFF, 0xFF)
                        for (x in 0..w) {
                            drawLine(
                                color = gridColor,
                                start = Offset(ox + x * pW, oy),
                                end = Offset(ox + x * pW, oy + h * pH),
                                strokeWidth = 0.8f
                            )
                        }
                        for (y in 0..h) {
                            drawLine(
                                color = gridColor,
                                start = Offset(ox, oy + y * pH),
                                end = Offset(ox + w * pW, oy + y * pH),
                                strokeWidth = 0.8f
                            )
                        }
                    }
                }
            }
        }
    }

    // Text rendering dialog
    if (showTextDialog) {
        AlertDialog(
            onDismissRequest = { showTextDialog = false },
            title = { Text("Stamp Text on Canvas", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = textInput,
                    onValueChange = { textInput = it },
                    label = { Text("Text content") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pushUndo()
                        val bmp = android.graphics.Bitmap.createBitmap(config.width, config.height, android.graphics.Bitmap.Config.ARGB_8888)
                        val canvas = android.graphics.Canvas(bmp)
                        val paint = Paint().apply {
                            color = selectedColor
                            textSize = (config.height * 0.18f)
                            isAntiAlias = false
                            textAlign = Paint.Align.CENTER
                        }
                        canvas.drawText(textInput, config.width / 2f, config.height / 2f + paint.textSize / 3f, paint)

                        val textPixels = IntArray(config.width * config.height)
                        bmp.getPixels(textPixels, 0, config.width, 0, 0, config.width, config.height)
                        val px = activeFrame.pixels.clone()
                        for (i in px.indices) {
                            if ((textPixels[i] shr 24 and 0xFF) > 100) {
                                px[i] = selectedColor
                            }
                        }
                        onFrameUpdate(activeFrame.copy(pixels = px))
                        showTextDialog = false
                    }
                ) {
                    Text("Stamp Text", color = primaryPurple, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showTextDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    // Custom Color Picker Dialog
    if (showColorPickerDialog) {
        AlertDialog(
            onDismissRequest = { showColorPickerDialog = false },
            title = { Text("Custom Color Selection", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text("Choose from vibrant spectrum:", fontSize = 12.sp, color = textColor)
                    Spacer(Modifier.height(8.dp))
                    listOf(
                        0xFFFF0055.toInt(), 0xFFFF5500.toInt(), 0xFFFFCC00.toInt(),
                        0xFF33FF00.toInt(), 0xFF00FFCC.toInt(), 0xFF0099FF.toInt(),
                        0xFF7700FF.toInt(), 0xFFFF00CC.toInt(), 0xFFFFFFFF.toInt()
                    ).chunked(3).forEach { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            row.forEach { c ->
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(36.dp)
                                        .background(Color(c), RoundedCornerShape(8.dp))
                                        .clickable {
                                            selectedColor = c
                                            showColorPickerDialog = false
                                        }
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showColorPickerDialog = false }) {
                    Text("Close", color = primaryPurple)
                }
            }
        )
    }
}
