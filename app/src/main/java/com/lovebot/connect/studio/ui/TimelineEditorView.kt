package com.lovebot.connect.studio.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.DisplayConfig
import java.util.UUID

@Composable
fun TimelineEditorView(
    frames: List<AnimationFrame>,
    config: DisplayConfig,
    activeFrameIndex: Int,
    onFrameSelect: (Int) -> Unit,
    onAddFrame: () -> Unit,
    onDuplicateFrame: (Int) -> Unit,
    onDeleteFrame: (Int) -> Unit,
    onMoveFrame: (fromIndex: Int, toIndex: Int) -> Unit,
    onUpdateDuration: (frameIndex: Int, durationMs: Int) -> Unit,
    modifier: Modifier = Modifier,
    isDarkMode: Boolean = true
) {
    val primaryPurple = Color(0xFF6745A5)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()

    // Smooth auto-scroll timeline as animation plays frame by frame
    LaunchedEffect(activeFrameIndex) {
        if (activeFrameIndex in frames.indices) {
            listState.animateScrollToItem(activeFrameIndex)
        }
    }

    var showDurationDialog by remember { mutableStateOf(false) }
    var selectedFrameDurationInput by remember { mutableStateOf("100") }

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
            // Header with action buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Filled.ViewCarousel,
                    contentDescription = null,
                    tint = primaryPurple,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "Timeline (${frames.size} Frames · ${frames.sumOf { it.durationMs }}ms)",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    color = primaryPurple
                )
                Spacer(Modifier.weight(1f))

                // Move Left
                IconButton(
                    onClick = {
                        if (activeFrameIndex > 0) {
                            onMoveFrame(activeFrameIndex, activeFrameIndex - 1)
                        }
                    },
                    enabled = activeFrameIndex > 0,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.ArrowBack,
                        contentDescription = "Move Left",
                        tint = if (activeFrameIndex > 0) primaryPurple else Color.Gray,
                        modifier = Modifier.size(18.dp)
                    )
                }

                // Move Right
                IconButton(
                    onClick = {
                        if (activeFrameIndex < frames.size - 1) {
                            onMoveFrame(activeFrameIndex, activeFrameIndex + 1)
                        }
                    },
                    enabled = activeFrameIndex < frames.size - 1,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.ArrowForward,
                        contentDescription = "Move Right",
                        tint = if (activeFrameIndex < frames.size - 1) primaryPurple else Color.Gray,
                        modifier = Modifier.size(18.dp)
                    )
                }

                // Duplicate
                IconButton(
                    onClick = { onDuplicateFrame(activeFrameIndex) },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.ContentCopy,
                        contentDescription = "Duplicate Frame",
                        tint = primaryPurple,
                        modifier = Modifier.size(18.dp)
                    )
                }

                // Delete Frame
                IconButton(
                    onClick = {
                        if (frames.size > 1) {
                            onDeleteFrame(activeFrameIndex)
                        }
                    },
                    enabled = frames.size > 1,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "Delete Frame",
                        tint = if (frames.size > 1) Color(0xFFFF5252) else Color.Gray,
                        modifier = Modifier.size(18.dp)
                    )
                }

                // Add Frame
                Button(
                    onClick = onAddFrame,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Add", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }

            Spacer(Modifier.height(12.dp))

            // Horizontal Scrollable Thumbnail Strip
            LazyRow(
                state = listState,
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(horizontal = 4.dp)
            ) {
                itemsIndexed(frames) { idx, frame ->
                    val isSelected = idx == activeFrameIndex
                    val frameBitmap = remember(frame.pixels, config.width, config.height) {
                        Rgb565Engine.pixelsToBitmap(frame.pixels, config.width, config.height)
                    }

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .width(64.dp)
                            .clickable { onFrameSelect(idx) }
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.Black)
                                .border(
                                    width = if (isSelected) 2.5.dp else 1.dp,
                                    color = if (isSelected) primaryPurple else borderColor,
                                    shape = RoundedCornerShape(12.dp)
                                )
                                .padding(4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                bitmap = frameBitmap.asImageBitmap(),
                                contentDescription = "Frame $idx",
                                modifier = Modifier.fillMaxSize()
                            )

                            // Frame Index Badge
                            Surface(
                                color = if (isSelected) primaryPurple else Color.Black.copy(alpha = 0.7f),
                                shape = CircleShape,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .size(18.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "${idx + 1}",
                                        color = Color.White,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(4.dp))

                        // Duration Badge
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (isSelected) primaryPurple.copy(alpha = 0.2f) else Color.Transparent,
                            modifier = Modifier.clickable {
                                selectedFrameDurationInput = frame.durationMs.toString()
                                showDurationDialog = true
                            }
                        ) {
                            Text(
                                text = "${frame.durationMs}ms",
                                fontSize = 10.sp,
                                color = if (isSelected) primaryPurple else textColor.copy(alpha = 0.7f),
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (showDurationDialog) {
        AlertDialog(
            onDismissRequest = { showDurationDialog = false },
            title = { Text("Set Frame Duration (ms)", fontWeight = FontWeight.Bold, fontSize = 16.sp) },
            text = {
                OutlinedTextField(
                    value = selectedFrameDurationInput,
                    onValueChange = { selectedFrameDurationInput = it.filter { c -> c.isDigit() }.take(5) },
                    label = { Text("Duration in milliseconds") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val dur = selectedFrameDurationInput.toIntOrNull() ?: 100
                        onUpdateDuration(activeFrameIndex, dur)
                        showDurationDialog = false
                    }
                ) {
                    Text("Save", fontWeight = FontWeight.Bold, color = primaryPurple)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDurationDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}
