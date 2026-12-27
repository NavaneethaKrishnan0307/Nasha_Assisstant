package com.lovebot.connect

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lovebot.connect.assistant.memory.ChatPromptHistoryStore
import com.lovebot.connect.assistant.memory.UserPromptHistoryEntry
import com.lovebot.connect.service.NashaRelayService

@Composable
fun ChatHistoryScreen(
    isDarkMode: Boolean,
    onBack: () -> Unit,
    historyStore: ChatPromptHistoryStore? = null
) {
    BackHandler { onBack() }

    val context = LocalContext.current
    val store = remember(context, historyStore) {
        historyStore ?: ChatPromptHistoryStore.getInstance(context)
    }
    val prompts by store.prompts.collectAsStateWithLifecycle()
    val relayState by NashaRelayService.uiState.collectAsStateWithLifecycle()

    var searchText by remember { mutableStateOf("") }
    var showSearch by remember { mutableStateOf(false) }
    var deletingPrompt by remember { mutableStateOf<UserPromptHistoryEntry?>(null) }
    var confirmClearAll by remember { mutableStateOf(false) }

    val backgroundColor = if (isDarkMode) Color(0xFF171221) else Color(0xFFF4EEFF)
    val cardBackgroundColor = if (isDarkMode) Color(0xFF281F36) else Color.White
    val titleColor = if (isDarkMode) Color(0xFFF5EEFF) else Color(0xFF49336F)
    val subtitleColor = if (isDarkMode) Color(0xFFB5A6CC) else Color(0xFF9589A7)
    val headerPurple = if (isDarkMode) Color(0xFFD4B9FF) else Color(0xFF6745A5)
    val iconTint = if (isDarkMode) Color(0xFFB99AEF) else Color(0xFF9270C6)
    val sectionHeaderColor = if (isDarkMode) Color(0xFF9E8DB8) else Color(0xFF806D9D)
    val dividerColor = if (isDarkMode) Color(0xFF35294A) else Color(0xFFE2D6F3)

    val filteredPrompts = remember(prompts, searchText) {
        if (searchText.isBlank()) {
            prompts
        } else {
            prompts.filter {
                it.prompt.contains(searchText, ignoreCase = true) ||
                    it.reply.contains(searchText, ignoreCase = true)
            }
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = backgroundColor) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(14.dp))

            // HEADER
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = Color(0xFFA78BFA),
                        modifier = Modifier.size(26.dp)
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Chat History",
                        fontSize = 23.sp,
                        fontWeight = FontWeight.Bold,
                        color = titleColor
                    )
                    Text(
                        text = if (relayState.peerOnline) {
                            "${prompts.size} turns · synced with ESP32-S3"
                        } else {
                            "${prompts.size} turns · bot offline"
                        },
                        fontSize = 11.sp,
                        color = if (relayState.peerOnline) Color(0xFF10B981) else subtitleColor
                    )
                }

                IconButton(
                    onClick = {
                        val sent = NashaRelayService.syncChatHistoryNow()
                        Toast.makeText(
                            context,
                            if (sent) "Chat history synced with ESP32-S3!" else "Start Nasha v1 Relay to sync.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.Sync,
                        contentDescription = "Sync with ESP32-S3",
                        tint = if (relayState.peerOnline) Color(0xFF10B981) else headerPurple
                    )
                }

                if (prompts.isNotEmpty()) {
                    IconButton(onClick = { confirmClearAll = true }) {
                        Icon(
                            imageVector = Icons.Default.DeleteSweep,
                            contentDescription = "Clear all",
                            tint = Color(0xFFE57373)
                        )
                    }
                }

                IconButton(
                    onClick = {
                        showSearch = !showSearch
                        if (!showSearch) searchText = ""
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = "Search",
                        tint = headerPurple
                    )
                }
            }

            if (showSearch) {
                OutlinedTextField(
                    value = searchText,
                    onValueChange = { searchText = it },
                    placeholder = { Text("Search prompts or replies...", color = subtitleColor) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = headerPurple,
                        unfocusedBorderColor = dividerColor,
                        focusedContainerColor = cardBackgroundColor,
                        unfocusedContainerColor = cardBackgroundColor,
                        focusedTextColor = titleColor,
                        unfocusedTextColor = titleColor
                    )
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 12.dp)
            ) {
                if (filteredPrompts.isNotEmpty()) {
                    items(filteredPrompts, key = { it.id }) { entry ->
                        ChatHistoryPromptCard(
                            entry = entry,
                            cardBackground = cardBackgroundColor,
                            titleColor = titleColor,
                            subtitleColor = subtitleColor,
                            accentColor = headerPurple,
                            iconTint = iconTint,
                            onDelete = { deletingPrompt = entry }
                        )
                    }
                } else {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp, horizontal = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChatBubbleOutline,
                                contentDescription = null,
                                tint = iconTint.copy(alpha = 0.65f),
                                modifier = Modifier.size(34.dp)
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = if (prompts.isEmpty()) "No conversations yet" else "No matching entries found",
                                color = titleColor,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center
                            )
                            if (prompts.isEmpty()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Conversations from your phone and ESP32-S3 bot will appear here.",
                                    color = subtitleColor,
                                    fontSize = 13.sp,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = dividerColor)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "LoveBot 💜",
                    color = sectionHeaderColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }

    deletingPrompt?.let { entry ->
        AlertDialog(
            onDismissRequest = { deletingPrompt = null },
            title = { Text("Delete entry?", fontWeight = FontWeight.Bold, color = titleColor) },
            text = { Text("Remove \"${entry.prompt}\" from both phone and ESP32-S3?", color = subtitleColor) },
            confirmButton = {
                TextButton(
                    onClick = {
                        store.deletePrompt(entry.id)
                        deletingPrompt = null
                    }
                ) {
                    Text("Delete", color = Color(0xFFE57373), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingPrompt = null }) { Text("Cancel", color = headerPurple) }
            },
            containerColor = cardBackgroundColor,
            shape = RoundedCornerShape(20.dp)
        )
    }

    if (confirmClearAll) {
        AlertDialog(
            onDismissRequest = { confirmClearAll = false },
            title = { Text("Clear all chat history?", fontWeight = FontWeight.Bold, color = titleColor) },
            text = { Text("This clears history on both your phone and synced ESP32-S3 bot.", color = subtitleColor) },
            confirmButton = {
                TextButton(
                    onClick = {
                        store.clearAll()
                        confirmClearAll = false
                    }
                ) {
                    Text("Clear All", color = Color(0xFFE57373), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearAll = false }) { Text("Cancel", color = headerPurple) }
            },
            containerColor = cardBackgroundColor,
            shape = RoundedCornerShape(20.dp)
        )
    }
}

@Composable
private fun ChatHistoryPromptCard(
    entry: UserPromptHistoryEntry,
    cardBackground: Color,
    titleColor: Color,
    subtitleColor: Color,
    accentColor: Color,
    iconTint: Color,
    onDelete: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val formattedTimestamp = remember(entry.timestampMillis) {
        ChatPromptHistoryStore.formatPromptTimestamp(entry.timestampMillis)
    }
    val isEsp32 = entry.source.equals("esp32", ignoreCase = true)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = entry.reply.isNotBlank()) { expanded = !expanded },
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = cardBackground),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.ChatBubbleOutline,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.prompt,
                        color = titleColor,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        lineHeight = 20.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (formattedTimestamp.isNotEmpty()) {
                            Text(text = formattedTimestamp, color = subtitleColor, fontSize = 11.sp)
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = (if (isEsp32) Color(0xFF10B981) else accentColor).copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = if (isEsp32) "ESP32" else "Phone",
                                color = if (isEsp32) Color(0xFF10B981) else accentColor,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = "Delete entry",
                        tint = Color(0xFFA46A83),
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            if (entry.reply.isNotBlank()) {
                AnimatedVisibility(visible = expanded || entry.reply.length <= 120) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = accentColor.copy(alpha = 0.08f)
                    ) {
                        Text(
                            text = "Bot: ${entry.reply}",
                            color = titleColor.copy(alpha = 0.9f),
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }
    }
}
