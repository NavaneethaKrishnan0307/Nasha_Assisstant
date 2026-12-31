package com.lovebot.connect.studio.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.DisplayTech
import com.lovebot.connect.LbaEngine
import com.lovebot.connect.OledPhosphorColor
import com.lovebot.connect.OledPixelSimulator
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.DisplayConfig
import com.lovebot.connect.studio.model.StudioPixelFormat
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
fun TftDisplayMockup(
    frames: List<AnimationFrame>,
    config: DisplayConfig,
    activeFrameIndex: Int,
    onFrameChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    isDarkMode: Boolean = true,
    onConfigChange: ((DisplayConfig) -> Unit)? = null
) {
    var isPlaying by remember { mutableStateOf(true) }
    var speedMultiplier by remember { mutableFloatStateOf(1.0f) }
    val currentFrameIdx by rememberUpdatedState(activeFrameIndex)

    // Playback loop preserving per-frame timings
    LaunchedEffect(isPlaying, frames.size, config.fps, speedMultiplier, config.loop) {
        if (isPlaying && frames.size > 1) {
            var curr = currentFrameIdx.coerceIn(0, frames.size - 1)
            var lastEmitted = curr
            while (isActive) {
                if (currentFrameIdx != lastEmitted) {
                    curr = currentFrameIdx.coerceIn(0, frames.size - 1)
                }

                val frameDur = frames.getOrNull(curr)?.durationMs
                    ?: (if (config.fps > 0) (1000 / config.fps) else 100)
                val actualDelay = (frameDur / speedMultiplier).toLong().coerceIn(16L, 5000L)
                delay(actualDelay)

                val nextIdx = curr + 1
                if (nextIdx >= frames.size) {
                    if (config.loop) {
                        curr = 0
                        lastEmitted = 0
                        onFrameChange(0)
                    } else {
                        isPlaying = false
                        break
                    }
                } else {
                    curr = nextIdx
                    lastEmitted = nextIdx
                    onFrameChange(nextIdx)
                }
            }
        }
    }

    val currentFrame = remember(frames, activeFrameIndex) {
        if (frames.isNotEmpty()) frames[activeFrameIndex.coerceIn(0, frames.size - 1)] else null
    }

    // Non-destructive preview bitmap for TFT (supports both RGB565 and 1-bit Monochrome with configurable FG/BG)
    val previewBitmap = remember(
        currentFrame,
        config.width,
        config.height,
        config.effectivePixelFormat,
        config.monoFgColor,
        config.monoBgColor
    ) {
        if (currentFrame != null && config.width > 0 && config.height > 0) {
            if (config.effectivePixelFormat == StudioPixelFormat.MONOCHROME) {
                val bools = LbaEngine.argbPixelsToBoolArray(currentFrame.pixels, config.width, config.height)
                val monoPixels = IntArray(bools.size) { idx ->
                    if (bools[idx]) config.monoFgColor else config.monoBgColor
                }
                Rgb565Engine.pixelsToBitmap(monoPixels, config.width, config.height)
            } else {
                val qPixels = Rgb565Engine.quantizePixelsToRgb565(
                    currentFrame.pixels,
                    dither = false,
                    width = config.width,
                    height = config.height
                )
                Rgb565Engine.pixelsToBitmap(qPixels, config.width, config.height)
            }
        } else null
    }

    // Non-destructive BooleanArray conversion for OLED Phosphor Glow simulator
    val currentOledPixels = remember(currentFrame, config.width, config.height) {
        if (currentFrame != null && config.width > 0 && config.height > 0) {
            LbaEngine.argbPixelsToBoolArray(currentFrame.pixels, config.width, config.height)
        } else BooleanArray(0)
    }

    val primaryPurple = Color(0xFF6745A5)
    val isOled = config.tech == DisplayTech.OLED_MONO
    val accentGlow = if (isOled) config.phosphorColor.onColor else Color(0xFF4EFA9D)
    val cardBg = if (isDarkMode) Color(0xFF1B1526) else Color(0xFF282038)

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(
            width = 1.5.dp,
            color = if (isOled) config.phosphorColor.onColor.copy(alpha = 0.75f) else primaryPurple.copy(alpha = 0.8f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Header Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .shadow(if (isOled) 8.dp else 4.dp, CircleShape, ambientColor = accentGlow, spotColor = accentGlow)
                        .background(accentGlow, CircleShape)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isOled)
                            "SSD1306 OLED (${config.phosphorColor.title})"
                        else
                            "ST7789 TFT Hardware Preview (${config.effectivePixelFormat.label})",
                        color = if (isOled) config.phosphorColor.onColor else Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${config.width} × ${config.height} · ${config.fps} FPS · ${config.effectivePixelFormat.label}",
                        color = Color(0xFFD4BBFF),
                        fontSize = 10.sp
                    )
                }

                // Tech Mode Switcher Pills (TFT vs OLED)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (!isOled) primaryPurple else Color(0xFF2C223D),
                        border = BorderStroke(1.dp, if (!isOled) primaryPurple else Color(0xFF483A5D)),
                        modifier = Modifier.clickable {
                            onConfigChange?.invoke(
                                config.copy(
                                    tech = DisplayTech.TFT_COLOR,
                                    driver = "ST7789",
                                    displayType = "TFT IPS",
                                    colorMode = config.pixelFormat.label,
                                    monoFgColor = if (isOled) config.phosphorColor.onColor.toArgb() else config.monoFgColor,
                                    monoBgColor = if (isOled) 0xFF000000.toInt() else config.monoBgColor
                                )
                            )
                        }
                    ) {
                        Text(
                            "🌈 TFT",
                            fontSize = 10.sp,
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (isOled) primaryPurple else Color(0xFF2C223D),
                        border = BorderStroke(1.dp, if (isOled) config.phosphorColor.onColor else Color(0xFF483A5D)),
                        modifier = Modifier.clickable {
                            onConfigChange?.invoke(
                                config.copy(
                                    tech = DisplayTech.OLED_MONO,
                                    driver = "SSD1306",
                                    displayType = "OLED SSD1306",
                                    pixelFormat = StudioPixelFormat.MONOCHROME,
                                    colorMode = "Monochrome"
                                )
                            )
                        }
                    ) {
                        Text(
                            "📟 OLED",
                            fontSize = 10.sp,
                            color = if (isOled) config.phosphorColor.onColor else Color.White,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Realistic Hardware Mockup Screen Bezel (resizes cleanly between TFT and OLED Glow proportions)
            if (isOled) {
                OledPixelSimulator(
                    pixels = currentOledPixels,
                    width = config.width,
                    height = config.height,
                    phosphorColor = config.phosphorColor,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(230.dp)
                        .background(Color(0xFF0C0914), RoundedCornerShape(20.dp))
                        .border(
                            width = 2.dp,
                            color = Color(0xFF2E2442),
                            shape = RoundedCornerShape(20.dp)
                        )
                        .padding(8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val safeW = config.width.coerceAtLeast(1).toFloat()
                    val safeH = config.height.coerceAtLeast(1).toFloat()
                    val aspect = safeW / safeH
                    val availW = maxWidth * 0.96f
                    val availH = maxHeight * 0.95f
                    val (targetW, targetH) = if (availW / availH > aspect) {
                        (availH * aspect) to availH
                    } else {
                        availW to (availW / aspect)
                    }

                    Box(
                        modifier = Modifier
                            .size(targetW, targetH)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF000000))
                            .border(1.dp, Color(0xFF483A5D), RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (previewBitmap != null) {
                            Image(
                                bitmap = previewBitmap.asImageBitmap(),
                                contentDescription = "TFT Screen Live View",
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Text(
                                text = "No frame data",
                                color = Color.Gray,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Pixel Format Selector (RGB565 vs Monochrome) for TFT, or locked 1-bit indicator for OLED
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF140F1E), RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Pixel Format:",
                        color = Color(0xFFD4BBFF),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    if (isOled) {
                        Text(
                            text = "1-Bit Monochrome (SSD1306)",
                            color = config.phosphorColor.onColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            StudioPixelFormat.entries.forEach { fmt ->
                                val isSel = config.effectivePixelFormat == fmt
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isSel) primaryPurple else Color(0xFF261E33),
                                    border = BorderStroke(1.dp, if (isSel) Color(0xFF4EFA9D) else Color(0xFF483A5D)),
                                    modifier = Modifier.clickable {
                                        onConfigChange?.invoke(
                                            config.copy(
                                                pixelFormat = fmt,
                                                colorMode = fmt.label
                                            )
                                        )
                                    }
                                ) {
                                    Text(
                                        text = fmt.label,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Configurable FG / BG colors for TFT Monochrome
                if (!isOled && config.effectivePixelFormat == StudioPixelFormat.MONOCHROME) {
                    Spacer(Modifier.height(8.dp))
                    val fgOptions = listOf(
                        0xFF00E5FF.toInt(),
                        0xFF00E5D0.toInt(),
                        0xFFFFFFFF.toInt(),
                        0xFF00FF66.toInt(),
                        0xFFFFCC00.toInt(),
                        0xFFFF4D94.toInt()
                    )
                    val bgOptions = listOf(
                        0xFF000000.toInt(),
                        0xFF001513.toInt(),
                        0xFF0B1026.toInt(),
                        0xFF1A092B.toInt()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text("FG:", color = Color(0xFFD4BBFF), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            fgOptions.forEach { c ->
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(Color(c))
                                        .border(
                                            width = if (config.monoFgColor == c) 2.dp else 1.dp,
                                            color = if (config.monoFgColor == c) Color.White else Color.Gray,
                                            shape = CircleShape
                                        )
                                        .clickable {
                                            onConfigChange?.invoke(config.copy(monoFgColor = c))
                                        }
                                )
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text("BG:", color = Color(0xFFD4BBFF), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            bgOptions.forEach { c ->
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(Color(c))
                                        .border(
                                            width = if (config.monoBgColor == c) 2.dp else 1.dp,
                                            color = if (config.monoBgColor == c) Color.White else Color.Gray,
                                            shape = CircleShape
                                        )
                                        .clickable {
                                            onConfigChange?.invoke(config.copy(monoBgColor = c))
                                        }
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // OLED Phosphor Glow Theme Selector Chips (horizontally scrollable for all 6 themes incl. Turquoise Glow)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF140F1E), RoundedCornerShape(12.dp))
                    .border(
                        width = if (isOled) 1.dp else 0.dp,
                        color = if (isOled) config.phosphorColor.onColor.copy(alpha = 0.35f) else Color.Transparent,
                        shape = RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "OLED Phosphor Glow Theme:",
                        color = Color(0xFFD4BBFF),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = config.phosphorColor.title,
                        color = config.phosphorColor.onColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(Modifier.height(6.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OledPhosphorColor.entries.forEach { phosphor ->
                        val isSelected = config.phosphorColor == phosphor
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (isSelected) primaryPurple else Color(0xFF261E33),
                            border = BorderStroke(
                                width = if (isSelected) 1.5.dp else 1.dp,
                                color = if (isSelected) phosphor.onColor else Color(0xFF483A5D)
                            ),
                            modifier = Modifier
                                .widthIn(min = 56.dp)
                                .clickable {
                                    onConfigChange?.invoke(
                                        config.copy(
                                            tech = DisplayTech.OLED_MONO,
                                            phosphorColor = phosphor,
                                            driver = "SSD1306",
                                            displayType = "OLED SSD1306",
                                            pixelFormat = StudioPixelFormat.MONOCHROME,
                                            colorMode = "Monochrome",
                                            monoFgColor = phosphor.onColor.toArgb(),
                                            monoBgColor = 0xFF000000.toInt()
                                        )
                                    )
                                }
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(vertical = 5.dp, horizontal = 8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .shadow(if (isSelected) 6.dp else 0.dp, CircleShape, ambientColor = phosphor.onColor, spotColor = phosphor.onColor)
                                        .background(phosphor.onColor, CircleShape)
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = phosphor.title.split(" ").first(),
                                    fontSize = 9.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    color = if (isSelected) Color.White else Color(0xFFD4BBFF),
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Playback Scrubber and Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        if (!isPlaying && frames.isNotEmpty()) {
                            if (activeFrameIndex >= frames.size - 1) {
                                onFrameChange(0)
                            }
                        }
                        isPlaying = !isPlaying
                    },
                    modifier = Modifier
                        .size(38.dp)
                        .background(primaryPurple, CircleShape)
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = "Play/Pause",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(Modifier.width(8.dp))

                IconButton(
                    onClick = {
                        onFrameChange(0)
                        isPlaying = true
                    },
                    modifier = Modifier
                        .size(34.dp)
                        .background(Color.White.copy(alpha = 0.15f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Replay,
                        contentDescription = "Restart",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Spacer(Modifier.width(10.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Frame ${activeFrameIndex + 1} / ${frames.size}",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "${currentFrame?.durationMs ?: config.totalFrameTimeMs}ms",
                            color = Color(0xFFA78BFA),
                            fontSize = 11.sp
                        )
                    }
                    Slider(
                        value = activeFrameIndex.toFloat(),
                        onValueChange = {
                            isPlaying = false
                            onFrameChange(it.toInt().coerceIn(0, (frames.size - 1).coerceAtLeast(0)))
                        },
                        valueRange = 0f..(frames.size - 1).toFloat().coerceAtLeast(1f),
                        colors = SliderDefaults.colors(
                            thumbColor = accentGlow,
                            activeTrackColor = accentGlow,
                            inactiveTrackColor = Color.White.copy(alpha = 0.2f)
                        )
                    )
                }

                Spacer(Modifier.width(10.dp))

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = primaryPurple.copy(alpha = 0.3f),
                    modifier = Modifier.padding(start = 4.dp)
                ) {
                    TextButton(
                        onClick = {
                            speedMultiplier = when (speedMultiplier) {
                                1.0f -> 2.0f
                                2.0f -> 0.5f
                                else -> 1.0f
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "${speedMultiplier}x",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
