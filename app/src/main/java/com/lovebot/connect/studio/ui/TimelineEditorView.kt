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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.model.AnimationFrame
import com.lovebot.connect.studio.model.DisplayConfig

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
    isDarkMode: Boolean = true,
    selectedFrameIds: Set<String> = frames.map { it.id }.toSet(),
    onToggleFrameSelection: ((String) -> Unit)? = null,
    onSelectAllFrames: (() -> Unit)? = null,
    onDeselectAllFrames: (() -> Unit)? = null
) {
    val primaryPurple = Color(0xFF6745A5)
    val selectedGlow = Color(0xFF00E5D0)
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

    val selectedCount = frames.count { it.id in selectedFrameIds }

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

            // Selection Toolbar: Selected count + Select All / Deselect All
            if (onToggleFrameSelection != null || onSelectAllFrames != null || onDeselectAllFrames != null) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (isDarkMode) Color(0xFF191324) else Color(0xFFF3ECFE),
                            RoundedCornerShape(10.dp)
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (selectedCount == 0)
                            "⚠ 0 / ${frames.size} selected (pick ≥1)"
                        else
                            "✓ $selectedCount / ${frames.size} frames selected for code",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (selectedCount == 0) Color(0xFFFF8A80) else selectedGlow
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = primaryPurple.copy(alpha = 0.25f),
                            border = BorderStroke(1.dp, primaryPurple),
                            modifier = Modifier.clickable { onSelectAllFrames?.invoke() }
                        ) {
                            Text(
                                text = "Select All",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (isDarkMode) Color.White else primaryPurple,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color.Transparent,
                            border = BorderStroke(1.dp, borderColor),
                            modifier = Modifier.clickable { onDeselectAllFrames?.invoke() }
                        ) {
                            Text(
                                text = "Deselect All",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textColor.copy(alpha = 0.85f),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Horizontal Scrollable Thumbnail Strip
            LazyRow(
                state = listState,
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(horizontal = 4.dp)
            ) {
                itemsIndexed(frames, key = { idx, f -> "${f.id}_$idx" }) { idx, frame ->
                    val isActive = idx == activeFrameIndex
                    val isChecked = frame.id in selectedFrameIds
                    val frameBitmap = remember(frame.pixels, config.width, config.height) {
                        Rgb565Engine.pixelsToBitmap(frame.pixels, config.width, config.height)
                    }

                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isChecked) {
                            if (isDarkMode) Color(0xFF2D2140) else Color(0xFFF3EBFF)
                        } else Color.Transparent,
                        border = BorderStroke(
                            width = if (isChecked) 1.5.dp else 1.dp,
                            color = when {
                                isChecked && isActive -> selectedGlow
                                isChecked -> primaryPurple
                                else -> borderColor.copy(alpha = 0.45f)
                            }
                        ),
                        modifier = Modifier
                            .width(74.dp)
                            .alpha(if (isChecked) 1f else 0.55f)
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(4.dp)
                        ) {
                            // Top Checkbox / Selection Control Row above every frame thumbnail
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        onToggleFrameSelection?.invoke(frame.id)
                                    }
                                    .padding(horizontal = 2.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(if (isChecked) selectedGlow else Color.Transparent)
                                        .border(
                                            width = 1.5.dp,
                                            color = if (isChecked) selectedGlow else Color.Gray,
                                            shape = RoundedCornerShape(4.dp)
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (isChecked) {
                                        Icon(
                                            imageVector = Icons.Filled.Check,
                                            contentDescription = "Selected Frame ${idx + 1}",
                                            tint = Color(0xFF0A1214),
                                            modifier = Modifier.size(12.dp)
                                        )
                                    }
                                }

                                Text(
                                    text = "#${idx + 1}",
                                    color = if (isChecked) textColor else Color.Gray,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }

                            Spacer(Modifier.height(4.dp))

                            // Frame Thumbnail (tap to preview/edit frame)
                            Box(
                                modifier = Modifier
                                    .size(62.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color.Black)
                                    .border(
                                        width = if (isActive) 2.dp else 1.dp,
                                        color = if (isActive) selectedGlow else borderColor,
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .clickable { onFrameSelect(idx) }
                                    .padding(3.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    bitmap = frameBitmap.asImageBitmap(),
                                    contentDescription = "Frame ${idx + 1}",
                                    modifier = Modifier.fillMaxSize()
                                )

                                if (isActive) {
                                    Surface(
                                        color = primaryPurple,
                                        shape = CircleShape,
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .size(14.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Filled.PlayArrow,
                                                contentDescription = null,
                                                tint = Color.White,
                                                modifier = Modifier.size(10.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(Modifier.height(4.dp))

                            // Duration Badge
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (isActive) primaryPurple.copy(alpha = 0.25f) else Color.Transparent,
                                modifier = Modifier.clickable {
                                    onFrameSelect(idx)
                                    selectedFrameDurationInput = frame.durationMs.toString()
                                    showDurationDialog = true
                                }
                            ) {
                                Text(
                                    text = "${frame.durationMs}ms",
                                    fontSize = 10.sp,
                                    color = if (isActive) primaryPurple else textColor.copy(alpha = 0.75f),
                                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                )
                            }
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
