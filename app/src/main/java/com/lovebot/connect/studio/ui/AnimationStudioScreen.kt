package com.lovebot.connect.studio.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.DisplayTech
import com.lovebot.connect.studio.engine.ProjectRepository
import com.lovebot.connect.studio.model.*
import com.lovebot.connect.studio.templates.TemplateGalleryData
import java.util.UUID

enum class StudioTab(val title: String, val icon: String) {
    TEMPLATES("Templates", "🎨"),
    DRAW("Draw", "✏️"),
    ANIMATE("Animate", "🎬"),
    IMPORT("Import", "📥"),
    PROJECTS("Projects", "📁"),
    EXPORT("Export", "⚡")
}

@Composable
fun AnimationStudioScreen(
    isDarkMode: Boolean,
    onBackClick: () -> Unit
) {
    BackHandler { onBackClick() }

    val context = LocalContext.current
    val primaryPurple = Color(0xFF6745A5)
    val lightPurpleBackArrow = Color(0xFFA78BFA)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)

    var currentTab by remember { mutableStateOf(StudioTab.ANIMATE) }

    var activeProject by remember {
        mutableStateOf(
            AnimationProject(
                name = "LoveBot Bot Face",
                config = DisplayConfig(width = 240, height = 240, fps = 10),
                frames = listOf(AnimationFrame(pixels = IntArray(240 * 240) { 0xFF000000.toInt() }))
            )
        )
    }

    // Track individually selected frame IDs (defaults to all frames selected)
    var selectedFrameIds by remember {
        mutableStateOf(activeProject.frames.map { it.id }.toSet())
    }

    // Registry of processed animations automatically shared with Export & Transfer Studio
    val processedAnimations = remember { mutableStateListOf(activeProject) }
    var selectedExportProjectId by remember { mutableStateOf(activeProject.id) }

    fun syncProcessedAnimation(project: AnimationProject, selectForExport: Boolean = true) {
        val updated = project.copy(updatedAt = System.currentTimeMillis())
        val existingIdx = processedAnimations.indexOfFirst { it.id == updated.id }
        if (existingIdx >= 0) {
            processedAnimations[existingIdx] = updated
        } else {
            processedAnimations.add(0, updated)
            if (processedAnimations.size > 20) {
                processedAnimations.removeAt(processedAnimations.lastIndex)
            }
        }
        if (selectForExport) {
            selectedExportProjectId = updated.id
        }
    }

    var activeFrameIndex by remember { mutableIntStateOf(0) }
    var showConfigSection by remember { mutableStateOf(false) }

    // Editable Config Inputs
    var widthInput by remember { mutableStateOf(activeProject.config.width.toString()) }
    var heightInput by remember { mutableStateOf(activeProject.config.height.toString()) }
    var fpsInput by remember { mutableStateOf(activeProject.config.fps.toString()) }

    // Ensure activeFrameIndex remains valid
    LaunchedEffect(activeProject.frames.size) {
        if (activeFrameIndex >= activeProject.frames.size) {
            activeFrameIndex = (activeProject.frames.size - 1).coerceAtLeast(0)
        }
    }

    // Keep active project (filtered to selected frames) synced into Export & Transfer Studio
    LaunchedEffect(
        activeProject.id,
        activeProject.name,
        activeProject.config,
        activeProject.frames,
        selectedFrameIds
    ) {
        syncProcessedAnimation(activeProject.withSelectedFrames(selectedFrameIds), selectForExport = true)
    }

    // Saved projects list for gallery & Export Studio selector
    var savedProjectsList by remember { mutableStateOf(ProjectRepository.listProjects(context)) }
    LaunchedEffect(currentTab) {
        if (currentTab == StudioTab.PROJECTS || currentTab == StudioTab.EXPORT || currentTab == StudioTab.TEMPLATES) {
            savedProjectsList = ProjectRepository.listProjects(context)
        }
    }

    fun updateActiveProject(
        updated: AnimationProject,
        syncInputs: Boolean = false,
        resetSelectionToAll: Boolean = false
    ) {
        activeProject = updated
        if (resetSelectionToAll) {
            selectedFrameIds = updated.frames.map { it.id }.toSet()
        }
        if (syncInputs) {
            widthInput = updated.config.width.toString()
            heightInput = updated.config.height.toString()
            fpsInput = updated.config.fps.toString()
        }
    }

    fun toggleFrameSelection(frameId: String) {
        selectedFrameIds = if (frameId in selectedFrameIds) {
            selectedFrameIds - frameId
        } else {
            selectedFrameIds + frameId
        }
    }

    fun selectAllFrames() {
        selectedFrameIds = activeProject.frames.map { it.id }.toSet()
    }

    fun deselectAllFrames() {
        selectedFrameIds = emptySet()
    }

    fun resizeProjectDimensions(newW: Int, newH: Int) {
        if (newW <= 0 || newH <= 0 || (newW == activeProject.config.width && newH == activeProject.config.height)) return
        val oldW = activeProject.config.width
        val oldH = activeProject.config.height

        // Aspect-fit nearest-neighbor scaling centered inside the new canvas (never pins to top-left corner)
        val scale = minOf(newW.toFloat() / oldW.toFloat(), newH.toFloat() / oldH.toFloat())
        val drawW = (oldW * scale).toInt().coerceIn(1, newW)
        val drawH = (oldH * scale).toInt().coerceIn(1, newH)
        val offX = (newW - drawW) / 2
        val offY = (newH - drawH) / 2
        val bg = if (activeProject.config.tech == DisplayTech.OLED_MONO) 0xFF000000.toInt() else activeProject.config.monoBgColor

        val resizedFrames = activeProject.frames.map { oldFrame ->
            val newPixels = IntArray(newW * newH) { bg }
            for (dy in 0 until drawH) {
                val sy = ((dy * oldH) / drawH).coerceIn(0, oldH - 1)
                val dstRow = (offY + dy) * newW + offX
                val srcRow = sy * oldW
                for (dx in 0 until drawW) {
                    val sx = ((dx * oldW) / drawW).coerceIn(0, oldW - 1)
                    newPixels[dstRow + dx] = oldFrame.pixels[srcRow + sx]
                }
            }
            oldFrame.copy(pixels = newPixels)
        }
        updateActiveProject(
            activeProject.copy(
                config = activeProject.config.copy(width = newW, height = newH),
                frames = resizedFrames
            )
        )
    }

    val isOled = activeProject.config.tech == DisplayTech.OLED_MONO

    Scaffold(
        containerColor = if (isDarkMode) Color(0xFF171321) else Color(0xFFF5F0FF)
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            // ----------------------------------------------------
            // 1. TOP APP BAR
            // ----------------------------------------------------
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onBackClick,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = lightPurpleBackArrow,
                        modifier = Modifier.size(24.dp)
                    )
                }

                Spacer(Modifier.width(8.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "LoveBot Animation Studio",
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                    Text(
                        text = if (isOled)
                            "SSD1306 OLED (${activeProject.config.phosphorColor.title}) · 1-Bit Monochrome"
                        else
                            "TFT ST7789 (${activeProject.config.effectivePixelFormat.label}) · Multi-Tab Maker & Beam",
                        fontSize = 11.sp,
                        color = if (isOled) activeProject.config.phosphorColor.onColor else textColor.copy(alpha = 0.7f)
                    )
                }

                // Config toggle badge
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (showConfigSection) primaryPurple else (if (isDarkMode) Color(0xFF2C223D) else Color(0xFFEDE3FD)),
                    border = BorderStroke(
                        1.dp,
                        if (isOled) activeProject.config.phosphorColor.onColor.copy(alpha = 0.6f) else primaryPurple.copy(alpha = 0.5f)
                    ),
                    modifier = Modifier.clickable { showConfigSection = !showConfigSection }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Tune,
                            contentDescription = "Config",
                            tint = if (showConfigSection) Color.White else primaryPurple,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "${activeProject.config.width}x${activeProject.config.height}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (showConfigSection) Color.White else textColor
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // ----------------------------------------------------
            // 2. COLLAPSIBLE DISPLAY CONFIGURATION SECTION
            // (ONLY: TFT Resolution Presets, Width, Height, FPS, Loop Animation)
            // ----------------------------------------------------
            if (showConfigSection) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = BorderStroke(1.dp, primaryPurple)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp)
                    ) {
                        Text(
                            text = "TFT Resolution Presets:",
                            fontSize = 11.sp,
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
                            TFT_STUDIO_RESOLUTIONS.forEach { res ->
                                val isSel = activeProject.config.width == res.width && activeProject.config.height == res.height
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                                    border = if (isSel) null else BorderStroke(1.dp, borderColor),
                                    modifier = Modifier.clickable {
                                        widthInput = res.width.toString()
                                        heightInput = res.height.toString()
                                        resizeProjectDimensions(res.width, res.height)
                                    }
                                ) {
                                    Text(
                                        text = res.name,
                                        fontSize = 11.sp,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isSel) Color.White else textColor,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        // Width, Height, FPS Inputs
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = widthInput,
                                onValueChange = {
                                    widthInput = it.filter { c -> c.isDigit() }.take(4)
                                    val w = widthInput.toIntOrNull()
                                    if (w != null && w in 16..640) {
                                        resizeProjectDimensions(w, activeProject.config.height)
                                    }
                                },
                                label = { Text("Width") },
                                modifier = Modifier.weight(1f),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = heightInput,
                                onValueChange = {
                                    heightInput = it.filter { c -> c.isDigit() }.take(4)
                                    val h = heightInput.toIntOrNull()
                                    if (h != null && h in 16..640) {
                                        resizeProjectDimensions(activeProject.config.width, h)
                                    }
                                },
                                label = { Text("Height") },
                                modifier = Modifier.weight(1f),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = fpsInput,
                                onValueChange = {
                                    fpsInput = it.filter { c -> c.isDigit() }.take(2)
                                    val f = fpsInput.toIntOrNull()
                                    if (f != null && f in 1..60) {
                                        updateActiveProject(
                                            activeProject.copy(config = activeProject.config.copy(fps = f))
                                        )
                                    }
                                },
                                label = { Text("FPS (1-60)") },
                                modifier = Modifier.weight(1f),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true
                            )
                        }

                        Spacer(Modifier.height(8.dp))

                        // Loop Animation Toggle
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = activeProject.config.loop,
                                    onCheckedChange = {
                                        updateActiveProject(
                                            activeProject.copy(config = activeProject.config.copy(loop = it))
                                        )
                                    }
                                )
                                Text("Loop Animation", fontSize = 12.sp, color = textColor)
                            }

                            Spacer(Modifier.weight(1f))

                            Text(
                                text = "Total: ${activeProject.totalDurationMs}ms (${activeProject.frames.size} frames)",
                                fontSize = 11.sp,
                                color = primaryPurple,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
            }

            // ----------------------------------------------------
            // 3. MAIN DASHBOARD STUDIO TABS
            // ----------------------------------------------------
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StudioTab.entries.forEach { tab ->
                    val isSel = currentTab == tab
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF261E33) else Color(0xFFEDE3FD)),
                        border = if (isSel) null else BorderStroke(1.dp, borderColor),
                        modifier = Modifier.clickable { currentTab = tab }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(tab.icon, fontSize = 14.sp)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = tab.title,
                                fontSize = 12.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                color = if (isSel) Color.White else textColor
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // ----------------------------------------------------
            // 4. TAB CONTENT ROUTING
            // ----------------------------------------------------
            when (currentTab) {
                StudioTab.TEMPLATES -> {
                    TemplateGalleryView(
                        config = activeProject.config,
                        customProjects = savedProjectsList,
                        onSelectProject = { loaded ->
                            updateActiveProject(loaded, syncInputs = true, resetSelectionToAll = true)
                            activeFrameIndex = 0
                            syncProcessedAnimation(loaded, selectForExport = true)
                            currentTab = StudioTab.ANIMATE
                            Toast.makeText(context, "Loaded \"${loaded.name}\"! 🎨", Toast.LENGTH_SHORT).show()
                        },
                        isDarkMode = isDarkMode
                    )
                }

                StudioTab.DRAW -> {
                    val curFrame = if (activeProject.frames.isNotEmpty()) {
                        activeProject.frames[activeFrameIndex.coerceIn(0, activeProject.frames.size - 1)]
                    } else AnimationFrame()

                    DrawingEditorView(
                        activeFrame = curFrame,
                        config = activeProject.config,
                        onFrameUpdate = { updatedFrame ->
                            val newFrames = activeProject.frames.toMutableList()
                            val idx = activeFrameIndex.coerceIn(0, newFrames.size - 1)
                            newFrames[idx] = updatedFrame
                            updateActiveProject(activeProject.copy(frames = newFrames))
                        },
                        isDarkMode = isDarkMode
                    )

                    Spacer(Modifier.height(14.dp))

                    TimelineEditorView(
                        frames = activeProject.frames,
                        config = activeProject.config,
                        activeFrameIndex = activeFrameIndex,
                        onFrameSelect = { activeFrameIndex = it },
                        onAddFrame = {
                            val newFrame = AnimationFrame(pixels = IntArray(activeProject.config.width * activeProject.config.height) { 0xFF000000.toInt() })
                            val newFrames = activeProject.frames.toMutableList()
                            newFrames.add(newFrame)
                            selectedFrameIds = selectedFrameIds + newFrame.id
                            updateActiveProject(activeProject.copy(frames = newFrames))
                            activeFrameIndex = newFrames.size - 1
                        },
                        onDuplicateFrame = { idx ->
                            val newFrames = activeProject.frames.toMutableList()
                            val cloned = newFrames[idx].clone(UUID.randomUUID().toString())
                            newFrames.add(idx + 1, cloned)
                            selectedFrameIds = selectedFrameIds + cloned.id
                            updateActiveProject(activeProject.copy(frames = newFrames))
                            activeFrameIndex = idx + 1
                        },
                        onDeleteFrame = { idx ->
                            if (activeProject.frames.size > 1) {
                                val newFrames = activeProject.frames.toMutableList()
                                val removed = newFrames.removeAt(idx)
                                selectedFrameIds = selectedFrameIds - removed.id
                                updateActiveProject(activeProject.copy(frames = newFrames))
                                activeFrameIndex = activeFrameIndex.coerceIn(0, newFrames.size - 1)
                            }
                        },
                        onMoveFrame = { from, to ->
                            val newFrames = activeProject.frames.toMutableList()
                            val item = newFrames.removeAt(from)
                            newFrames.add(to, item)
                            updateActiveProject(activeProject.copy(frames = newFrames))
                            activeFrameIndex = to
                        },
                        onUpdateDuration = { idx, dur ->
                            val newFrames = activeProject.frames.toMutableList()
                            newFrames[idx] = newFrames[idx].copy(durationMs = dur)
                            updateActiveProject(activeProject.copy(frames = newFrames))
                        },
                        selectedFrameIds = selectedFrameIds,
                        onToggleFrameSelection = ::toggleFrameSelection,
                        onSelectAllFrames = ::selectAllFrames,
                        onDeselectAllFrames = ::deselectAllFrames,
                        isDarkMode = isDarkMode
                    )
                }

                StudioTab.ANIMATE -> {
                    // Compact Top Settings Bar at top of Animate (ONLY: TFT resolution presets, Width, Height, FPS, Loop Animation)
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = cardBg),
                        border = BorderStroke(1.dp, borderColor)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp)
                        ) {
                            Text(
                                text = "TFT Resolution Presets:",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryPurple
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                TFT_STUDIO_RESOLUTIONS.forEach { res ->
                                    val isSel = activeProject.config.width == res.width && activeProject.config.height == res.height
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                                        border = if (isSel) null else BorderStroke(1.dp, borderColor),
                                        modifier = Modifier.clickable {
                                            widthInput = res.width.toString()
                                            heightInput = res.height.toString()
                                            resizeProjectDimensions(res.width, res.height)
                                        }
                                    ) {
                                        Text(
                                            text = res.name,
                                            fontSize = 10.sp,
                                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                            color = if (isSel) Color.White else textColor,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.height(8.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = widthInput,
                                    onValueChange = {
                                        widthInput = it.filter { c -> c.isDigit() }.take(4)
                                        val w = widthInput.toIntOrNull()
                                        if (w != null && w in 16..640) {
                                            resizeProjectDimensions(w, activeProject.config.height)
                                        }
                                    },
                                    label = { Text("Width", fontSize = 10.sp) },
                                    modifier = Modifier.weight(1f),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true
                                )
                                OutlinedTextField(
                                    value = heightInput,
                                    onValueChange = {
                                        heightInput = it.filter { c -> c.isDigit() }.take(4)
                                        val h = heightInput.toIntOrNull()
                                        if (h != null && h in 16..640) {
                                            resizeProjectDimensions(activeProject.config.width, h)
                                        }
                                    },
                                    label = { Text("Height", fontSize = 10.sp) },
                                    modifier = Modifier.weight(1f),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true
                                )
                                OutlinedTextField(
                                    value = fpsInput,
                                    onValueChange = {
                                        fpsInput = it.filter { c -> c.isDigit() }.take(2)
                                        val f = fpsInput.toIntOrNull()
                                        if (f != null && f in 1..60) {
                                            updateActiveProject(
                                                activeProject.copy(config = activeProject.config.copy(fps = f))
                                            )
                                        }
                                    },
                                    label = { Text("FPS", fontSize = 10.sp) },
                                    modifier = Modifier.weight(0.9f),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true
                                )
                            }

                            Spacer(Modifier.height(4.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.clickable {
                                        updateActiveProject(
                                            activeProject.copy(config = activeProject.config.copy(loop = !activeProject.config.loop))
                                        )
                                    }
                                ) {
                                    Checkbox(
                                        checked = activeProject.config.loop,
                                        onCheckedChange = {
                                            updateActiveProject(
                                                activeProject.copy(config = activeProject.config.copy(loop = it))
                                            )
                                        }
                                    )
                                    Text("Loop Animation", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = textColor)
                                }

                                Text(
                                    text = "${activeProject.config.width}×${activeProject.config.height} · ${activeProject.config.fps} FPS",
                                    fontSize = 11.sp,
                                    color = primaryPurple,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    TftDisplayMockup(
                        frames = activeProject.frames,
                        config = activeProject.config,
                        activeFrameIndex = activeFrameIndex,
                        onFrameChange = { activeFrameIndex = it },
                        onConfigChange = { newConfig ->
                            updateActiveProject(activeProject.copy(config = newConfig), syncInputs = true)
                        },
                        isDarkMode = isDarkMode
                    )

                    Spacer(Modifier.height(12.dp))

                    // Migrated Face Expression Templates Quick Picker (all 9 expressions)
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = cardBg),
                        border = BorderStroke(1.dp, borderColor)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "🤖 LoveBot Face Expressions (9 Templates)",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryPurple
                                )
                                Text(
                                    text = activeProject.name,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isOled) activeProject.config.phosphorColor.onColor else Color(0xFF4EFA9D)
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                TemplateGalleryData.FACE_EXPRESSION_TEMPLATES.forEach { tmpl ->
                                    val isSelected = activeProject.name == tmpl.name
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (isSelected) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                                        border = BorderStroke(
                                            1.dp,
                                            if (isSelected) (if (isOled) activeProject.config.phosphorColor.onColor else Color(0xFF4EFA9D)) else borderColor
                                        ),
                                        modifier = Modifier.clickable {
                                            val proj = tmpl.toProject(
                                                targetWidth = tmpl.nativeWidth,
                                                targetHeight = tmpl.nativeHeight,
                                                preferredConfig = activeProject.config
                                            )
                                            updateActiveProject(proj, syncInputs = true, resetSelectionToAll = true)
                                            activeFrameIndex = 0
                                            syncProcessedAnimation(proj, selectForExport = true)
                                        }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(tmpl.icon, fontSize = 13.sp)
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                text = tmpl.name,
                                                fontSize = 11.sp,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                color = if (isSelected) Color.White else textColor
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    TimelineEditorView(
                        frames = activeProject.frames,
                        config = activeProject.config,
                        activeFrameIndex = activeFrameIndex,
                        onFrameSelect = { activeFrameIndex = it },
                        onAddFrame = {
                            val newFrame = AnimationFrame(pixels = IntArray(activeProject.config.width * activeProject.config.height) { 0xFF000000.toInt() })
                            val newFrames = activeProject.frames.toMutableList()
                            newFrames.add(newFrame)
                            selectedFrameIds = selectedFrameIds + newFrame.id
                            updateActiveProject(activeProject.copy(frames = newFrames))
                            activeFrameIndex = newFrames.size - 1
                        },
                        onDuplicateFrame = { idx ->
                            val newFrames = activeProject.frames.toMutableList()
                            val cloned = newFrames[idx].clone(UUID.randomUUID().toString())
                            newFrames.add(idx + 1, cloned)
                            selectedFrameIds = selectedFrameIds + cloned.id
                            updateActiveProject(activeProject.copy(frames = newFrames))
                            activeFrameIndex = idx + 1
                        },
                        onDeleteFrame = { idx ->
                            if (activeProject.frames.size > 1) {
                                val newFrames = activeProject.frames.toMutableList()
                                val removed = newFrames.removeAt(idx)
                                selectedFrameIds = selectedFrameIds - removed.id
                                updateActiveProject(activeProject.copy(frames = newFrames))
                                activeFrameIndex = activeFrameIndex.coerceIn(0, newFrames.size - 1)
                            }
                        },
                        onMoveFrame = { from, to ->
                            val newFrames = activeProject.frames.toMutableList()
                            val item = newFrames.removeAt(from)
                            newFrames.add(to, item)
                            updateActiveProject(activeProject.copy(frames = newFrames))
                            activeFrameIndex = to
                        },
                        onUpdateDuration = { idx, dur ->
                            val newFrames = activeProject.frames.toMutableList()
                            newFrames[idx] = newFrames[idx].copy(durationMs = dur)
                            updateActiveProject(activeProject.copy(frames = newFrames))
                        },
                        selectedFrameIds = selectedFrameIds,
                        onToggleFrameSelection = ::toggleFrameSelection,
                        onSelectAllFrames = ::selectAllFrames,
                        onDeselectAllFrames = ::deselectAllFrames,
                        isDarkMode = isDarkMode
                    )

                    Spacer(Modifier.height(12.dp))

                    val selectedCount = activeProject.frames.count { it.id in selectedFrameIds }
                    Button(
                        onClick = {
                            val selectedProject = activeProject.withSelectedFrames(selectedFrameIds)
                            if (selectedProject.frames.isEmpty()) {
                                Toast.makeText(
                                    context,
                                    "Select at least one frame before generating firmware code!",
                                    Toast.LENGTH_LONG
                                ).show()
                                return@Button
                            }
                            syncProcessedAnimation(selectedProject, selectForExport = true)
                            currentTab = StudioTab.EXPORT
                            Toast.makeText(
                                context,
                                "Generated ${activeProject.config.displayLabel} code for $selectedCount selected frame(s) ⚡",
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (selectedCount > 0) primaryPurple else Color(0xFF5A4C70)
                        )
                    ) {
                        Text("⚡", fontSize = 16.sp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (selectedCount > 0)
                                "Generate ${activeProject.config.displayLabel} Code ($selectedCount/${activeProject.frames.size} Frames) & Open Export"
                            else
                                "Select ≥1 Frame to Generate Firmware Code",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }

                StudioTab.IMPORT -> {
                    ImportMediaView(
                        config = activeProject.config,
                        onImportComplete = { importedFrames ->
                            val updated = activeProject.copy(
                                frames = importedFrames,
                                updatedAt = System.currentTimeMillis()
                            )
                            updateActiveProject(updated, resetSelectionToAll = true)
                            activeFrameIndex = 0
                            syncProcessedAnimation(updated, selectForExport = true)
                            currentTab = StudioTab.ANIMATE
                        },
                        onImportNamed = { importedTitle, importedFrames ->
                            val updated = activeProject.copy(
                                id = UUID.randomUUID().toString(),
                                name = importedTitle,
                                frames = importedFrames,
                                updatedAt = System.currentTimeMillis(),
                                category = "Imported Media"
                            )
                            updateActiveProject(updated, resetSelectionToAll = true)
                            activeFrameIndex = 0
                            syncProcessedAnimation(updated, selectForExport = true)
                            currentTab = StudioTab.ANIMATE
                        },
                        onImportNamedWithSize = { importedTitle, importedFrames, newW, newH ->
                            val updated = activeProject.copy(
                                id = UUID.randomUUID().toString(),
                                name = importedTitle,
                                config = activeProject.config.copy(width = newW, height = newH),
                                frames = importedFrames,
                                updatedAt = System.currentTimeMillis(),
                                category = "Imported Media"
                            )
                            updateActiveProject(updated, syncInputs = true, resetSelectionToAll = true)
                            activeFrameIndex = 0
                            syncProcessedAnimation(updated, selectForExport = true)
                            currentTab = StudioTab.ANIMATE
                        },
                        isDarkMode = isDarkMode
                    )
                }

                StudioTab.PROJECTS -> {
                    ProjectsManagerView(
                        currentProject = activeProject,
                        onOpenProject = { loaded ->
                            updateActiveProject(loaded, syncInputs = true, resetSelectionToAll = true)
                            activeFrameIndex = 0
                            syncProcessedAnimation(loaded, selectForExport = true)
                            currentTab = StudioTab.ANIMATE
                            Toast.makeText(context, "Opened \"${loaded.name}\"", Toast.LENGTH_SHORT).show()
                        },
                        onNewProject = {
                            val fresh = AnimationProject(
                                name = "New Animation",
                                config = activeProject.config,
                                frames = listOf(AnimationFrame(pixels = IntArray(activeProject.config.width * activeProject.config.height) { 0xFF000000.toInt() }))
                            )
                            updateActiveProject(fresh, syncInputs = true, resetSelectionToAll = true)
                            activeFrameIndex = 0
                            currentTab = StudioTab.DRAW
                            Toast.makeText(context, "New project initialized!", Toast.LENGTH_SHORT).show()
                        },
                        isDarkMode = isDarkMode
                    )
                }

                StudioTab.EXPORT -> {
                    val availableForExport = remember(processedAnimations.toList(), savedProjectsList) {
                        (processedAnimations + savedProjectsList).distinctBy { it.id }
                    }
                    val exportTarget = availableForExport.firstOrNull { it.id == selectedExportProjectId }
                        ?: activeProject.withSelectedFrames(selectedFrameIds)

                    ExportTransferView(
                        project = exportTarget,
                        isDarkMode = isDarkMode,
                        availableAnimations = availableForExport,
                        onSelectAnimation = { selected ->
                            selectedExportProjectId = selected.id
                            updateActiveProject(selected, syncInputs = true, resetSelectionToAll = true)
                            activeFrameIndex = 0
                        },
                        onBackToAnimate = {
                            currentTab = StudioTab.ANIMATE
                        }
                    )
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}
