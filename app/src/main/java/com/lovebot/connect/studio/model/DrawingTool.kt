package com.lovebot.connect.studio.model

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector

enum class ToolType(
    val title: String,
    val iconName: String
) {
    PENCIL("Pencil", "Edit"),
    ERASER("Eraser", "AutoFixHigh"),
    BUCKET("Fill Bucket", "FormatColorFill"),
    PICKER("Color Picker", "Colorize"),
    LINE("Line", "Timeline"),
    RECTANGLE("Rectangle", "CropSquare"),
    RECTANGLE_FILLED("Filled Rect", "Square"),
    CIRCLE("Circle", "RadioButtonUnchecked"),
    CIRCLE_FILLED("Filled Circle", "Circle"),
    TEXT("Text", "TextFields"),
    MOVE("Move Canvas", "OpenWith"),
    SELECT("Select Area", "SelectAll")
}

data class SelectionBox(
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val copiedPixels: IntArray? = null,
    val width: Int = 0,
    val height: Int = 0
) {
    val minX: Int get() = minOf(x1, x2)
    val maxX: Int get() = maxOf(x1, x2)
    val minY: Int get() = minOf(y1, y2)
    val maxY: Int get() = maxOf(y1, y2)
    val boxWidth: Int get() = maxX - minX + 1
    val boxHeight: Int get() = maxY - minY + 1
}

val DEFAULT_STUDIO_PALETTE = listOf(
    0xFF000000.toInt(), // Black
    0xFFFFFFFF.toInt(), // White
    0xFFFF0055.toInt(), // LoveBot Neon Pink
    0xFF9D00FF.toInt(), // Deep Purple
    0xFF00E5FF.toInt(), // Cyber Cyan
    0xFF00FF66.toInt(), // Emerald Green
    0xFFFFD700.toInt(), // Bright Gold
    0xFFFF6600.toInt(), // Vivid Orange
    0xFF0055FF.toInt(), // Royal Blue
    0xFFFF3366.toInt(), // Coral
    0xFF333333.toInt(), // Dark Gray
    0xFF888888.toInt(), // Light Gray
    0xFF4A154B.toInt(), // Aubergine
    0xFF00FFFF.toInt(), // Aqua
    0xFFFF0000.toInt(), // Red
    0xFF8B4513.toInt()  // Brown
)
