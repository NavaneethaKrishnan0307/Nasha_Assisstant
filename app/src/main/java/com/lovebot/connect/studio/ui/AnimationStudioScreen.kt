package com.lovebot.connect.studio.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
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
import com.lovebot.connect.OledPhosphorColor
import com.lovebot.connect.studio.engine.ProjectRepository
import com.lovebot.connect.studio.facedesigner.PixelMatrixFaceDesigner
import com.lovebot.connect.studio.model.*
import java.util.UUID

enum class StudioTab(val title: String, val icon: String) {
    FACE_DESIGNER("Face Designer", "🤖"),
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

    // Active project state
    var activeProject by remember {
        mutableStateOf(
            AnimationProject(
                name = "LoveBot Bot Face",
                config = DisplayConfig(width = 240, height = 240, fps = 10),
                frames = listOf(AnimationFrame(pixels = IntArray(240 * 240) { 0xFF000000.toInt() }))
            )
        )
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

    // Saved projects list for gallery
    var savedProjectsList by remember { mutableStateOf(ProjectRepository.listProjects(context)) }

    fun resizeProjectDimensions(newW: Int, newH: Int) {
        if (newW <= 0 || newH <= 0 || (newW == activeProject.config.width && newH == activeProject.config.height)) return
        val oldW = activeProject.config.width
        val oldH = activeProject.config.height

        val resizedFrames = activeProject.frames.map { oldFrame ->
            val newPixels = IntArray(newW * newH) { 0xFF000000.toInt() }
            val copyW = minOf(oldW, newW)
            val copyH = minOf(oldH, newH)
            for (y in 0 until copyH) {
                for (x in 0 until copyW) {
                    newPixels[y * newW + x] = oldFrame.pixels[y * oldW + x]
                }
            }
            oldFrame.copy(pixels = newPixels)
        }
        activeProject = activeProject.copy(
            config = activeProject.config.copy(width = newW, height = newH),
            frames = resizedFrames
        )
    }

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
                        text = if (activeProject.config.tech == DisplayTech.OLED_MONO)
                            "SSD1306 OLED (${activeProject.config.phosphorColor.title} Glow) · Monochrome Maker"
                        else
                            "TFT ST7789 (RGB565) · Multi-Tab Maker & Wi-Fi Beam",
                        fontSize = 11.sp,
                        color = textColor.copy(alpha = 0.7f)
                    )
                }

                // Config toggle badge
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (showConfigSection) primaryPurple else (if (isDarkMode) Color(0xFF2C223D) else Color(0xFFEDE3FD)),
                    border = BorderStroke(1.dp, primaryPurple.copy(alpha = 0.5f)),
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
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("⚙️ Display & Hardware Configuration", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = primaryPurple)
                            Spacer(Modifier.weight(1f))
                            Surface(
                                color = if (activeProject.config.tech == DisplayTech.OLED_MONO)
                                    activeProject.config.phosphorColor.onColor.copy(alpha = 0.15f)
                                else
                                    Color(0xFF4EFA9D).copy(alpha = 0.15f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = if (activeProject.config.tech == DisplayTech.OLED_MONO)
                                        "Driver: SSD1306 (I2C @ 0x3C)"
                                    else
                                        "Driver: ST7789 (SPI DMA)",
                                    color = if (activeProject.config.tech == DisplayTech.OLED_MONO)
                                        activeProject.config.phosphorColor.onColor
                                    else
                                        Color(0xFF1B8A50),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        // Display Technology Switcher (TFT vs OLED)
                        Text("Display Technology:", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = textColor)
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val isTft = activeProject.config.tech == DisplayTech.TFT_COLOR
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isTft) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                                border = BorderStroke(1.dp, if (isTft) primaryPurple else borderColor),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        activeProject = activeProject.copy(
                                            config = activeProject.config.copy(
                                                tech = DisplayTech.TFT_COLOR,
                                                driver = "ST7789"
                                            )
                                        )
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("🌈", fontSize = 14.sp)
                                    Spacer(Modifier.width(6.dp))
                                    Column {
                                        Text("TFT / IPS Color", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = if (isTft) Color.White else textColor)
                                        Text("ST7789 / GC9A01 · RGB565", fontSize = 9.sp, color = if (isTft) Color.White.copy(alpha = 0.8f) else textColor.copy(alpha = 0.6f))
                                    }
                                }
                            }

                            val isOled = activeProject.config.tech == DisplayTech.OLED_MONO
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isOled) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                                border = BorderStroke(1.dp, if (isOled) activeProject.config.phosphorColor.onColor else borderColor),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        activeProject = activeProject.copy(
                                            config = activeProject.config.copy(
                                                tech = DisplayTech.OLED_MONO,
                                                driver = "SSD1306"
                                            )
                                        )
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("📟", fontSize = 14.sp)
                                    Spacer(Modifier.width(6.dp))
                                    Column {
                                        Text("OLED Monochrome", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = if (isOled) Color.White else textColor)
                                        Text("SSD1306 / SH1106 · Phosphor Glow", fontSize = 9.sp, color = if (isOled) Color.White.copy(alpha = 0.8f) else textColor.copy(alpha = 0.6f))
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        // OLED Phosphor Glow Theme Selector (visible when OLED mode is active)
                        if (activeProject.config.tech == DisplayTech.OLED_MONO) {
                            Text("OLED Phosphor Glow Theme:", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = textColor)
                            Spacer(Modifier.height(4.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                OledPhosphorColor.entries.forEach { phosphor ->
                                    val isSel = activeProject.config.phosphorColor == phosphor
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                                        border = BorderStroke(
                                            width = if (isSel) 1.5.dp else 1.dp,
                                            color = if (isSel) phosphor.onColor else borderColor
                                        ),
                                        modifier = Modifier.clickable {
                                            activeProject = activeProject.copy(
                                                config = activeProject.config.copy(phosphorColor = phosphor)
                                            )
                                        }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(10.dp)
                                                    .background(phosphor.onColor, CircleShape)
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = phosphor.title,
                                                fontSize = 11.sp,
                                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                                color = if (isSel) Color.White else textColor
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                        }

                        // Resolution Presets
                        val presetsToShow = if (activeProject.config.tech == DisplayTech.OLED_MONO) OLED_STUDIO_RESOLUTIONS else TFT_STUDIO_RESOLUTIONS
                        Text(
                            text = if (activeProject.config.tech == DisplayTech.OLED_MONO) "OLED Resolution Presets:" else "TFT Resolution Presets:",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            presetsToShow.forEach { res ->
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

                        // Custom Dimensions Input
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
                                        activeProject = activeProject.copy(config = activeProject.config.copy(fps = f))
                                    }
                                },
                                label = { Text("FPS (1-60)") },
                                modifier = Modifier.weight(1f),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true
                            )
                        }

                        Spacer(Modifier.height(8.dp))

                        // Loop & Direction
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = activeProject.config.loop,
                                    onCheckedChange = {
                                        activeProject = activeProject.copy(config = activeProject.config.copy(loop = it))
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
                StudioTab.FACE_DESIGNER -> {
                    PixelMatrixFaceDesigner(
                        isDarkMode = isDarkMode,
                        onPushToStudio = { faceProject ->
                            activeProject = faceProject
                            activeFrameIndex = 0
                            widthInput = faceProject.config.width.toString()
                            heightInput = faceProject.config.height.toString()
                            fpsInput = faceProject.config.fps.toString()
                            currentTab = StudioTab.ANIMATE
                        }
                    )
                }

                StudioTab.TEMPLATES -> {
                    TemplateGalleryView(
                        config = activeProject.config,
                        customProjects = savedProjectsList,
                        onSelectProject = { loaded ->
                            activeProject = loaded
                            activeFrameIndex = 0
                            widthInput = loaded.config.width.toString()
                            heightInput = loaded.config.height.toString()
                            fpsInput = loaded.config.fps.toString()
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
                            activeProject = activeProject.copy(frames = newFrames)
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
                            val newFrames = activeProject.frames.toMutableList()
                            newFrames.add(AnimationFrame(pixels = IntArray(activeProject.config.width * activeProject.config.height) { 0xFF000000.toInt() }))
                            activeProject = activeProject.copy(frames = newFrames)
                            activeFrameIndex = newFrames.size - 1
                        },
                        onDuplicateFrame = { idx ->
                            val newFrames = activeProject.frames.toMutableList()
                            val cloned = newFrames[idx].clone(UUID.randomUUID().toString())
                            newFrames.add(idx + 1, cloned)
                            activeProject = activeProject.copy(frames = newFrames)
                            activeFrameIndex = idx + 1
                        },
                        onDeleteFrame = { idx ->
                            if (activeProject.frames.size > 1) {
                                val newFrames = activeProject.frames.toMutableList()
                                newFrames.removeAt(idx)
                                activeProject = activeProject.copy(frames = newFrames)
                                activeFrameIndex = activeFrameIndex.coerceIn(0, newFrames.size - 1)
                            }
                        },
                        onMoveFrame = { from, to ->
                            val newFrames = activeProject.frames.toMutableList()
                            val item = newFrames.removeAt(from)
                            newFrames.add(to, item)
                            activeProject = activeProject.copy(frames = newFrames)
                            activeFrameIndex = to
                        },
                        onUpdateDuration = { idx, dur ->
                            val newFrames = activeProject.frames.toMutableList()
                            newFrames[idx] = newFrames[idx].copy(durationMs = dur)
                            activeProject = activeProject.copy(frames = newFrames)
                        },
                        isDarkMode = isDarkMode
                    )
                }

                StudioTab.ANIMATE -> {
                    TftDisplayMockup(
                        frames = activeProject.frames,
                        config = activeProject.config,
                        activeFrameIndex = activeFrameIndex,
                        onFrameChange = { activeFrameIndex = it },
                        onConfigChange = { activeProject = activeProject.copy(config = it) },
                        isDarkMode = isDarkMode
                    )

                    Spacer(Modifier.height(14.dp))

                    TimelineEditorView(
                        frames = activeProject.frames,
                        config = activeProject.config,
                        activeFrameIndex = activeFrameIndex,
                        onFrameSelect = { activeFrameIndex = it },
                        onAddFrame = {
                            val newFrames = activeProject.frames.toMutableList()
                            newFrames.add(AnimationFrame(pixels = IntArray(activeProject.config.width * activeProject.config.height) { 0xFF000000.toInt() }))
                            activeProject = activeProject.copy(frames = newFrames)
                            activeFrameIndex = newFrames.size - 1
                        },
                        onDuplicateFrame = { idx ->
                            val newFrames = activeProject.frames.toMutableList()
                            val cloned = newFrames[idx].clone(UUID.randomUUID().toString())
                            newFrames.add(idx + 1, cloned)
                            activeProject = activeProject.copy(frames = newFrames)
                            activeFrameIndex = idx + 1
                        },
                        onDeleteFrame = { idx ->
                            if (activeProject.frames.size > 1) {
                                val newFrames = activeProject.frames.toMutableList()
                                newFrames.removeAt(idx)
                                activeProject = activeProject.copy(frames = newFrames)
                                activeFrameIndex = activeFrameIndex.coerceIn(0, newFrames.size - 1)
                            }
                        },
                        onMoveFrame = { from, to ->
                            val newFrames = activeProject.frames.toMutableList()
                            val item = newFrames.removeAt(from)
                            newFrames.add(to, item)
                            activeProject = activeProject.copy(frames = newFrames)
                            activeFrameIndex = to
                        },
                        onUpdateDuration = { idx, dur ->
                            val newFrames = activeProject.frames.toMutableList()
                            newFrames[idx] = newFrames[idx].copy(durationMs = dur)
                            activeProject = activeProject.copy(frames = newFrames)
                        },
                        isDarkMode = isDarkMode
                    )
                }

                StudioTab.IMPORT -> {
                    ImportMediaView(
                        config = activeProject.config,
                        onImportComplete = { importedFrames ->
                            activeProject = activeProject.copy(frames = importedFrames)
                            activeFrameIndex = 0
                            currentTab = StudioTab.ANIMATE
                        },
                        isDarkMode = isDarkMode
                    )
                }

                StudioTab.PROJECTS -> {
                    ProjectsManagerView(
                        currentProject = activeProject,
                        onOpenProject = { loaded ->
                            activeProject = loaded
                            activeFrameIndex = 0
                            widthInput = loaded.config.width.toString()
                            heightInput = loaded.config.height.toString()
                            fpsInput = loaded.config.fps.toString()
                            currentTab = StudioTab.ANIMATE
                            Toast.makeText(context, "Opened \"${loaded.name}\"", Toast.LENGTH_SHORT).show()
                        },
                        onNewProject = {
                            activeProject = AnimationProject(
                                name = "New Animation",
                                config = activeProject.config,
                                frames = listOf(AnimationFrame(pixels = IntArray(activeProject.config.width * activeProject.config.height) { 0xFF000000.toInt() }))
                            )
                            activeFrameIndex = 0
                            currentTab = StudioTab.DRAW
                            Toast.makeText(context, "New project initialized!", Toast.LENGTH_SHORT).show()
                        },
                        isDarkMode = isDarkMode
                    )
                }

                StudioTab.EXPORT -> {
                    ExportTransferView(
                        project = activeProject,
                        isDarkMode = isDarkMode
                    )
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}
