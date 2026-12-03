package com.lovebot.connect.studio.ui

import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.studio.engine.ProjectRepository
import com.lovebot.connect.studio.engine.Rgb565Engine
import com.lovebot.connect.studio.model.AnimationProject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ProjectsManagerView(
    currentProject: AnimationProject,
    onOpenProject: (AnimationProject) -> Unit,
    onNewProject: () -> Unit,
    modifier: Modifier = Modifier,
    isDarkMode: Boolean = true
) {
    val context = LocalContext.current
    val primaryPurple = Color(0xFF6745A5)
    val cardBg = if (isDarkMode) Color(0xFF261E33) else Color.White
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDarkMode) Color.White else Color(0xFF302342)

    var projectsList by remember { mutableStateOf(ProjectRepository.listProjects(context)) }
    var projectToRename by remember { mutableStateOf<AnimationProject?>(null) }
    var renameInput by remember { mutableStateOf("") }

    fun refreshProjects() {
        projectsList = ProjectRepository.listProjects(context)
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .background(primaryPurple.copy(alpha = 0.15f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text("📁", fontSize = 16.sp)
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Projects Manager",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryPurple
                    )
                    Text(
                        text = "${projectsList.size} Saved Projects locally in sandbox",
                        fontSize = 11.sp,
                        color = textColor.copy(alpha = 0.7f)
                    )
                }

                // New Project button
                Button(
                    onClick = onNewProject,
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("New", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }

            Spacer(Modifier.height(14.dp))

            // Save Active Project Button
            Button(
                onClick = {
                    val ok = ProjectRepository.saveProject(context, currentProject)
                    if (ok) {
                        Toast.makeText(context, "Saved \"${currentProject.name}\" successfully! 💾", Toast.LENGTH_SHORT).show()
                        refreshProjects()
                    } else {
                        Toast.makeText(context, "Failed to save project", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = primaryPurple.copy(alpha = 0.2f)),
                border = BorderStroke(1.5.dp, primaryPurple)
            ) {
                Icon(Icons.Filled.Save, contentDescription = null, tint = primaryPurple, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Save Current Project (\"${currentProject.name}\")",
                    color = primaryPurple,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }

            Spacer(Modifier.height(14.dp))

            // Projects List
            if (projectsList.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null, tint = Color.Gray, modifier = Modifier.size(40.dp))
                        Spacer(Modifier.height(8.dp))
                        Text("No saved projects yet", color = Color.Gray, fontSize = 13.sp)
                        Text("Save the active project to see it here!", color = Color.Gray, fontSize = 11.sp)
                    }
                }
            } else {
                Box(modifier = Modifier.height(280.dp)) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(projectsList) { proj ->
                            val thumb = remember(proj.id) {
                                val first = proj.frames.firstOrNull()
                                if (first != null) {
                                    Rgb565Engine.pixelsToBitmap(first.pixels, proj.config.width, proj.config.height)
                                } else null
                            }
                            val dateStr = SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault()).format(Date(proj.updatedAt))

                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (isDarkMode) Color(0xFF1B1526) else Color(0xFFF9F7FD),
                                border = BorderStroke(1.dp, borderColor),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(54.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(Color.Black)
                                            .border(1.dp, Color(0xFF332746), RoundedCornerShape(8.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (thumb != null) {
                                            Image(
                                                bitmap = thumb.asImageBitmap(),
                                                contentDescription = null,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                        } else {
                                            Text("🤖", fontSize = 20.sp)
                                        }
                                    }

                                    Spacer(Modifier.width(12.dp))

                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = proj.name,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp,
                                            color = textColor,
                                            maxLines = 1
                                        )
                                        Text(
                                            text = "${proj.config.width}x${proj.config.height} · ${proj.frames.size} Frames · ${proj.config.fps} FPS",
                                            fontSize = 11.sp,
                                            color = primaryPurple
                                        )
                                        Text(
                                            text = dateStr,
                                            fontSize = 9.sp,
                                            color = textColor.copy(alpha = 0.5f)
                                        )
                                    }

                                    // Open
                                    IconButton(
                                        onClick = { onOpenProject(proj) },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(Icons.Filled.Launch, contentDescription = "Open", tint = primaryPurple, modifier = Modifier.size(18.dp))
                                    }

                                    // Rename
                                    IconButton(
                                        onClick = {
                                            projectToRename = proj
                                            renameInput = proj.name
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(Icons.Filled.Edit, contentDescription = "Rename", tint = textColor, modifier = Modifier.size(16.dp))
                                    }

                                    // Duplicate
                                    IconButton(
                                        onClick = {
                                            ProjectRepository.duplicateProject(context, proj)
                                            refreshProjects()
                                            Toast.makeText(context, "Duplicated \"${proj.name}\"", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(Icons.Filled.ContentCopy, contentDescription = "Duplicate", tint = textColor, modifier = Modifier.size(16.dp))
                                    }

                                    // Delete
                                    IconButton(
                                        onClick = {
                                            ProjectRepository.deleteProject(context, proj.id)
                                            refreshProjects()
                                            Toast.makeText(context, "Deleted \"${proj.name}\"", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = Color(0xFFFF5252), modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Rename dialog
    if (projectToRename != null) {
        AlertDialog(
            onDismissRequest = { projectToRename = null },
            title = { Text("Rename Project", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = { Text("Project Name") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = projectToRename!!
                        val renamed = target.copy(name = renameInput.ifBlank { "Untitled" }, updatedAt = System.currentTimeMillis())
                        ProjectRepository.saveProject(context, renamed)
                        refreshProjects()
                        projectToRename = null
                    }
                ) {
                    Text("Rename", color = primaryPurple, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { projectToRename = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}
