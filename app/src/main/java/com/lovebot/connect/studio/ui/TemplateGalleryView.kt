package com.lovebot.connect.studio.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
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
import com.lovebot.connect.studio.model.AnimationProject
import com.lovebot.connect.studio.model.DisplayConfig
import com.lovebot.connect.studio.templates.StudioTemplate
import com.lovebot.connect.studio.templates.TemplateGalleryData

@Composable
fun TemplateGalleryView(
    config: DisplayConfig,
    customProjects: List<AnimationProject>,
    onSelectProject: (AnimationProject) -> Unit,
    modifier: Modifier = Modifier,
    isDarkMode: Boolean = true
) {
    val primaryPurple = Color(0xFF6745A5)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)

    val context = androidx.compose.ui.platform.LocalContext.current
    val allTemplates = remember { TemplateGalleryData.getTemplates(context) }

    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf("All Templates") }

    val filteredTemplates = remember(searchQuery, selectedCategory, customProjects, allTemplates) {
        val builtInMatches = allTemplates.filter { t ->
            val matchCat = t.matchesCategory(selectedCategory)
            val matchQuery = searchQuery.isBlank() || t.name.contains(searchQuery, ignoreCase = true) || t.description.contains(searchQuery, ignoreCase = true)
            matchCat && matchQuery
        }
        builtInMatches
    }

    val filteredCustom = remember(searchQuery, selectedCategory, customProjects) {
        if (selectedCategory == "All Templates" || selectedCategory == "Custom Templates") {
            customProjects.filter { p ->
                searchQuery.isBlank() || p.name.contains(searchQuery, ignoreCase = true)
            }
        } else emptyList()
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
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .background(primaryPurple.copy(alpha = 0.15f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text("🎨", fontSize = 16.sp)
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        text = "Animation Template Gallery",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Text(
                        text = "${allTemplates.size} Templates (${allTemplates.count { it.isOled }} OLED) · 1-Click Open, Edit & Code Gen",
                        fontSize = 11.sp,
                        color = textColor.copy(alpha = 0.7f)
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // Search Bar
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Search templates (e.g., eyes, heart, loader)...", fontSize = 12.sp) },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = primaryPurple) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Filled.Close, contentDescription = "Clear", tint = Color.Gray)
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp),
                singleLine = true
            )

            Spacer(Modifier.height(12.dp))

            // Category Filter Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TemplateGalleryData.CATEGORIES.forEach { cat ->
                    val isSel = selectedCategory == cat
                    val icon = when (cat) {
                        "UI" -> "📱"
                        "Web" -> "🌐"
                        "Social" -> "💬"
                        "Media" -> "🎵"
                        "Weather" -> "⛅"
                        "Shop" -> "🛍️"
                        "Loaders" -> "⏳"
                        "Emoji" -> "😀"
                        "Gestures" -> "👋"
                        "Food" -> "☕"
                        "Sports" -> "⚽"
                        "Robot Faces" -> "🤖"
                        "Eyes" -> "👀"
                        "Expressions" -> "😍"
                        "Characters" -> "🧑"
                        "Loading Animations" -> "🔄"
                        "Hearts" -> "💓"
                        "Icons" -> "⭐"
                        "Games" -> "🎮"
                        "Text Animations" -> "🔤"
                        "Effects" -> "🌀"
                        "Festivals & Culture" -> "🪔"
                        "Custom Templates" -> "💾"
                        else -> "✨"
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isSel) primaryPurple else (if (isDarkMode) Color(0xFF332746) else Color(0xFFEDE3FD)),
                        border = if (isSel) null else BorderStroke(1.dp, borderColor),
                        modifier = Modifier.clickable { selectedCategory = cat }
                    ) {
                        Text(
                            text = "$icon $cat",
                            fontSize = 11.sp,
                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                            color = if (isSel) Color.White else textColor,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // Templates Grid (Height capped for scrollable container)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
            ) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    // Built-in Templates
                    items(filteredTemplates) { template ->
                        TemplateCard(
                            template = template,
                            targetWidth = config.width,
                            targetHeight = config.height,
                            onOpen = {
                                val proj = when {
                                    template.isOled -> template.toProject(128, 64, config)
                                    template.useNativeDimensions -> template.toProject(template.nativeWidth, template.nativeHeight, config)
                                    else -> template.toProject(config.width, config.height, config)
                                }
                                onSelectProject(proj)
                            },
                            primaryPurple = primaryPurple,
                            isDarkMode = isDarkMode
                        )
                    }

                    // Custom Saved Templates
                    items(filteredCustom) { customProj ->
                        CustomProjectCard(
                            project = customProj,
                            onOpen = { onSelectProject(customProj) },
                            primaryPurple = primaryPurple,
                            isDarkMode = isDarkMode
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun TemplateCard(
    template: StudioTemplate,
    targetWidth: Int,
    targetHeight: Int,
    onOpen: () -> Unit,
    primaryPurple: Color,
    isDarkMode: Boolean
) {
    val thumbW = when {
        template.isOled -> 128
        template.useNativeDimensions -> template.nativeWidth
        else -> targetWidth
    }
    val thumbH = when {
        template.isOled -> 64
        template.useNativeDimensions -> template.nativeHeight
        else -> targetHeight
    }
    val thumbBitmap = remember(template.id, thumbW, thumbH) {
        val pixels = template.frameGenerator(0, thumbW, thumbH)
        Rgb565Engine.pixelsToBitmap(pixels, thumbW, thumbH)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isDarkMode) Color(0xFF1B1526) else Color(0xFFF9F7FD),
        border = BorderStroke(1.dp, primaryPurple.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen() }
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(80.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black)
                    .border(1.dp, Color(0xFF332746), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = thumbBitmap.asImageBitmap(),
                    contentDescription = template.name,
                    modifier = Modifier.fillMaxSize()
                )

                if (template.isOled) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = Color(0xCC000000),
                        border = BorderStroke(0.5.dp, Color(0xFF00E5FF).copy(alpha = 0.5f)),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(3.dp)
                    ) {
                        Text(
                            text = "OLED",
                            fontSize = 7.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF00E5FF),
                            modifier = Modifier.padding(horizontal = 3.dp, vertical = 1.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            Text(
                text = "${template.icon} ${template.name}",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = if (isDarkMode) Color.White else Color(0xFF302342),
                maxLines = 1
            )
            Text(
                text = "${template.frameCount} Fr · ${if (template.isOled) "128×64" else template.category}",
                fontSize = 10.sp,
                color = primaryPurple,
                maxLines = 1
            )
        }
    }
}

@Composable
fun CustomProjectCard(
    project: AnimationProject,
    onOpen: () -> Unit,
    primaryPurple: Color,
    isDarkMode: Boolean
) {
    val thumbBitmap = remember(project.id) {
        val f = project.frames.firstOrNull()
        if (f != null) {
            Rgb565Engine.pixelsToBitmap(f.pixels, project.config.width, project.config.height)
        } else null
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isDarkMode) Color(0xFF1B1526) else Color(0xFFF9F7FD),
        border = BorderStroke(1.dp, Color(0xFF4EFA9D).copy(alpha = 0.5f)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen() }
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(80.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black)
                    .border(1.dp, Color(0xFF332746), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                if (thumbBitmap != null) {
                    Image(
                        bitmap = thumbBitmap.asImageBitmap(),
                        contentDescription = project.name,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text("🤖", fontSize = 24.sp)
                }
            }

            Spacer(Modifier.height(8.dp))

            Text(
                text = "📁 ${project.name}",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = if (isDarkMode) Color.White else Color(0xFF302342),
                maxLines = 1
            )
            Text(
                text = "${project.frames.size} Frames · Custom",
                fontSize = 10.sp,
                color = Color(0xFF4EFA9D),
                maxLines = 1
            )
        }
    }
}
