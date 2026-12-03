package com.lovebot.connect.studio.ui

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.DisplayTech
import com.lovebot.connect.OledPhosphorColor
import com.lovebot.connect.OledPixelSimulator
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.DisplayConfig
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

    // Playback loop
    LaunchedEffect(isPlaying, frames.size, config.fps, speedMultiplier, config.loop) {
        if (isPlaying && frames.size > 1) {
            var curr = currentFrameIdx.coerceIn(0, frames.size - 1)
            var lastEmitted = curr
            while (isActive) {
                // If user scrubbed or tapped a different frame, synchronize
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

    // Convert pixels to RGB565 preview bitmap for TFT mode
    val previewBitmap = remember(currentFrame, config.width, config.height) {
        if (currentFrame != null && config.width > 0 && config.height > 0) {
            val qPixels = Rgb565Engine.quantizePixelsToRgb565(
                currentFrame.pixels,
                dither = false,
                width = config.width,
                height = config.height
            )
            Rgb565Engine.pixelsToBitmap(qPixels, config.width, config.height)
        } else null
    }

    // Convert pixels to BooleanArray for authentic OLED Phosphor Glow simulation
    val currentOledPixels = remember(currentFrame, config.width, config.height) {
        if (currentFrame != null && config.width > 0 && config.height > 0) {
            val total = config.width * config.height
            val px = currentFrame.pixels
            BooleanArray(total) { idx ->
                if (idx < px.size) {
                    val p = px[idx]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    (0.299f * r + 0.587f * g + 0.114f * b) >= 64f
                } else false
            }
        } else BooleanArray(0)
    }

    val primaryPurple = Color(0xFF6745A5)
    val cardBg = if (isDarkMode) Color(0xFF1B1526) else Color(0xFF282038)

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.5.dp, primaryPurple.copy(alpha = 0.8f))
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
                        .shadow(4.dp, CircleShape)
                        .background(
                            if (config.tech == DisplayTech.OLED_MONO) config.phosphorColor.onColor else Color(0xFF4EFA9D),
                            CircleShape
                        )
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (config.tech == DisplayTech.OLED_MONO)
                            "SSD1306 OLED (${config.phosphorColor.title} Glow)"
                        else
                            "ST7789 TFT Hardware Preview (RGB565)",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${config.width} × ${config.height} · ${config.fps} FPS",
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
                        color = if (config.tech == DisplayTech.TFT_COLOR) primaryPurple else Color(0xFF2C223D),
                        border = BorderStroke(1.dp, if (config.tech == DisplayTech.TFT_COLOR) primaryPurple else Color(0xFF483A5D)),
                        modifier = Modifier.clickable {
                            onConfigChange?.invoke(config.copy(tech = DisplayTech.TFT_COLOR, driver = "ST7789"))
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
                        color = if (config.tech == DisplayTech.OLED_MONO) primaryPurple else Color(0xFF2C223D),
                        border = BorderStroke(1.dp, if (config.tech == DisplayTech.OLED_MONO) config.phosphorColor.onColor else Color(0xFF483A5D)),
                        modifier = Modifier.clickable {
                            onConfigChange?.invoke(config.copy(tech = DisplayTech.OLED_MONO, driver = "SSD1306"))
                        }
                    ) {
                        Text(
                            "📟 OLED",
                            fontSize = 10.sp,
                            color = if (config.tech == DisplayTech.OLED_MONO) config.phosphorColor.onColor else Color.White,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Realistic Hardware Mockup Screen Bezel
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(230.dp)
                    .background(Color(0xFF0C0914), RoundedCornerShape(20.dp))
                    .border(2.dp, Color(0xFF2E2442), RoundedCornerShape(20.dp))
                    .padding(8.dp),
                contentAlignment = Alignment.Center
            ) {
                if (config.tech == DisplayTech.OLED_MONO) {
                    // Authentic OLED Phosphor Glow Simulator
                    OledPixelSimulator(
                        pixels = currentOledPixels,
                        width = config.width,
                        height = config.height,
                        phosphorColor = config.phosphorColor,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    // Screen Glass area with exact aspect ratio
                    Box(
                        modifier = Modifier
                            .fillMaxHeight(0.95f)
                            .aspectRatio(config.width.toFloat() / config.height.toFloat().coerceAtLeast(1f))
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

            // OLED Phosphor Glow Theme Selector Chips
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
                    modifier = Modifier.fillMaxWidth(),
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
                                .weight(1f)
                                .clickable {
                                    onConfigChange?.invoke(
                                        config.copy(
                                            tech = DisplayTech.OLED_MONO,
                                            phosphorColor = phosphor,
                                            driver = "SSD1306"
                                        )
                                    )
                                }
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(vertical = 5.dp, horizontal = 2.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .shadow(if (isSelected) 4.dp else 0.dp, CircleShape)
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
                // Play / Pause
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

                // Restart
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

                // Frame Scrubber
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
                            text = "${(activeFrameIndex * config.totalFrameTimeMs)}ms",
                            color = Color(0xFFA78BFA),
                            fontSize = 11.sp
                        )
                    }
                    Slider(
                        value = activeFrameIndex.toFloat(),
                        onValueChange = {
                            isPlaying = false
                            onFrameChange(it.toInt().coerceIn(0, frames.size - 1))
                        },
                        valueRange = 0f..(frames.size - 1).toFloat().coerceAtLeast(1f),
                        colors = SliderDefaults.colors(
                            thumbColor = if (config.tech == DisplayTech.OLED_MONO) config.phosphorColor.onColor else Color(0xFF4EFA9D),
                            activeTrackColor = if (config.tech == DisplayTech.OLED_MONO) config.phosphorColor.onColor else Color(0xFF4EFA9D),
                            inactiveTrackColor = Color.White.copy(alpha = 0.2f)
                        )
                    )
                }

                Spacer(Modifier.width(10.dp))

                // Speed Multiplier (0.5x, 1x, 2x)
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

