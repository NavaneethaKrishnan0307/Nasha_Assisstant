package com.lovebot.connect

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class ChatHistoryItem(
    val id: Int,
    val title: String,
    val subtitle: String,
    val date: String,
    val sampleMessages: List<Pair<String, String>> = emptyList()
)

@Composable
fun ChatHistoryScreen(
    isDarkMode: Boolean,
    onBack: () -> Unit,
    onChatClick: (ChatHistoryItem) -> Unit = {}
) {
    BackHandler {
        onBack()
    }

    val chats = remember {
        mutableStateListOf(
            ChatHistoryItem(
                id = 1,
                title = "Hello LoveBot",
                subtitle = "Previous conversation",
                date = "Today",
                sampleMessages = listOf(
                    "You" to "Hello LoveBot!",
                    "LoveBot" to "Hello! I am so happy to see you today  How can I help you?"
                )
            ),
            ChatHistoryItem(
                id = 2,
                title = "Tell me a joke",
                subtitle = "Previous conversation",
                date = "Today",
                sampleMessages = listOf(
                    "You" to "Tell me a joke!",
                    "LoveBot" to "Why did the robot go to school? To improve its algorithm! 🤖😄"
                )
            ),
            ChatHistoryItem(
                id = 3,
                title = "Good morning",
                subtitle = "Previous conversation",
                date = "Today",
                sampleMessages = listOf(
                    "You" to "Good morning LoveBot",
                    "LoveBot" to "Good morning! Wishing you a day full of joy, productivity, and love! ☀️"
                )
            ),
            ChatHistoryItem(
                id = 4,
                title = "Let's talk about music",
                subtitle = "Previous conversation",
                date = "Yesterday",
                sampleMessages = listOf(
                    "You" to "What is your favorite kind of music?",
                    "LoveBot" to "I love electronic synth and acoustic melodies that touch the heart! 🎵"
                )
            )
        )
    }

    var searchText by remember { mutableStateOf("") }
    var showSearch by remember { mutableStateOf(false) }
    var deletingChat by remember { mutableStateOf<ChatHistoryItem?>(null) }
    var viewingChat by remember { mutableStateOf<ChatHistoryItem?>(null) }

    // Dynamic Theme Colors
    val backgroundColor = if (isDarkMode) Color(0xFF171221) else Color(0xFFF4EEFF)
    val cardBackgroundColor = if (isDarkMode) Color(0xFF281F36) else Color.White
    val titleColor = if (isDarkMode) Color(0xFFF5EEFF) else Color(0xFF49336F)
    val subtitleColor = if (isDarkMode) Color(0xFFB5A6CC) else Color(0xFF9589A7)
    val headerPurple = if (isDarkMode) Color(0xFFD4B9FF) else Color(0xFF6745A5)
    val iconTint = if (isDarkMode) Color(0xFFB99AEF) else Color(0xFF9270C6)
    val sectionHeaderColor = if (isDarkMode) Color(0xFF9E8DB8) else Color(0xFF806D9D)
    val dividerColor = if (isDarkMode) Color(0xFF35294A) else Color(0xFFE2D6F3)

    val todayChats = chats.filter {
        it.date == "Today" && it.title.contains(searchText, ignoreCase = true)
    }

    val yesterdayChats = chats.filter {
        it.date == "Yesterday" && it.title.contains(searchText, ignoreCase = true)
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = backgroundColor
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(14.dp))

            // ------------------------------------------
            // HEADER
            // ------------------------------------------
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

                Text(
                    text = "Chat History",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = titleColor,
                    modifier = Modifier.weight(1f)
                )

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

            Spacer(modifier = Modifier.height(6.dp))

            // ------------------------------------------
            // SEARCH FIELD (COLLAPSIBLE)
            // ------------------------------------------
            if (showSearch) {
                OutlinedTextField(
                    value = searchText,
                    onValueChange = { searchText = it },
                    placeholder = {
                        Text(
                            text = "Search conversations...",
                            color = subtitleColor
                        )
                    },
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

            // ------------------------------------------
            // CONVERSATIONS LIST
            // ------------------------------------------
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (todayChats.isNotEmpty()) {
                    item {
                        Text(
                            text = "TODAY",
                            color = sectionHeaderColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp)
                        )
                    }

                    items(todayChats, key = { it.id }) { chat ->
                        ChatHistoryCard(
                            chat = chat,
                            cardBackground = cardBackgroundColor,
                            titleColor = titleColor,
                            subtitleColor = subtitleColor,
                            iconTint = iconTint,
                            onClick = {
                                viewingChat = chat
                                onChatClick(chat)
                            },
                            onDelete = {
                                deletingChat = chat
                            }
                        )
                    }
                }

                if (yesterdayChats.isNotEmpty()) {
                    item {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "YESTERDAY",
                            color = sectionHeaderColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp)
                        )
                    }

                    items(yesterdayChats, key = { it.id }) { chat ->
                        ChatHistoryCard(
                            chat = chat,
                            cardBackground = cardBackgroundColor,
                            titleColor = titleColor,
                            subtitleColor = subtitleColor,
                            iconTint = iconTint,
                            onClick = {
                                viewingChat = chat
                                onChatClick(chat)
                            },
                            onDelete = {
                                deletingChat = chat
                            }
                        )
                    }
                }

                if (todayChats.isEmpty() && yesterdayChats.isEmpty()) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 40.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "No conversations found",
                                color = subtitleColor,
                                fontSize = 14.sp
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = dividerColor)

            // ------------------------------------------
            // FOOTER
            // ------------------------------------------
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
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

    // ------------------------------------------
    // VIEW CONVERSATION DIALOG
    // ------------------------------------------
    viewingChat?.let { chat ->
        AlertDialog(
            onDismissRequest = { viewingChat = null },
            title = {
                Text(
                    text = chat.title,
                    fontWeight = FontWeight.Bold,
                    color = titleColor
                )
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (chat.sampleMessages.isEmpty()) {
                        Text("No messages in this chat.", color = subtitleColor)
                    } else {
                        chat.sampleMessages.forEach { (sender, message) ->
                            Column {
                                Text(
                                    text = sender,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (sender == "LoveBot") headerPurple else sectionHeaderColor
                                )
                                Text(
                                    text = message,
                                    fontSize = 14.sp,
                                    color = titleColor
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewingChat = null }) {
                    Text("Close", color = headerPurple, fontWeight = FontWeight.SemiBold)
                }
            },
            containerColor = cardBackgroundColor,
            shape = RoundedCornerShape(20.dp)
        )
    }

    // ------------------------------------------
    // DELETE CONFIRMATION DIALOG
    // ------------------------------------------
    deletingChat?.let { chat ->
        AlertDialog(
            onDismissRequest = { deletingChat = null },
            title = {
                Text("Delete conversation?", fontWeight = FontWeight.Bold, color = titleColor)
            },
            text = {
                Text(
                    "Are you sure you want to delete \"${chat.title}\"?",
                    color = subtitleColor
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        chats.removeAll { it.id == chat.id }
                        deletingChat = null
                    }
                ) {
                    Text(
                        "Delete",
                        color = Color(0xFFE57373),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingChat = null }) {
                    Text("Cancel", color = headerPurple)
                }
            },
            containerColor = cardBackgroundColor,
            shape = RoundedCornerShape(20.dp)
        )
    }
}

@Composable
fun ChatHistoryCard(
    chat: ChatHistoryItem,
    cardBackground: Color,
    titleColor: Color,
    subtitleColor: Color,
    iconTint: Color,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = cardBackground
        ),
        elevation = CardDefaults.cardElevation(
            defaultElevation = 2.dp
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.ChatBubbleOutline,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(24.dp)
            )

            Spacer(modifier = Modifier.width(14.dp))

            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = chat.title,
                    color = titleColor,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )

                Spacer(modifier = Modifier.height(2.dp))

                Text(
                    text = chat.subtitle,
                    color = subtitleColor,
                    fontSize = 12.sp
                )
            }

            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Default.DeleteOutline,
                    contentDescription = "Delete conversation",
                    tint = Color(0xFFA46A83),
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}
