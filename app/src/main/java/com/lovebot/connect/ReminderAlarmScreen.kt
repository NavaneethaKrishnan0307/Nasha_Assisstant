package com.lovebot.connect

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Snooze
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lovebot.connect.reminders.ReminderItem
import com.lovebot.connect.reminders.ReminderRepository
import com.lovebot.connect.reminders.formatDisplayTime
import com.lovebot.connect.reminders.formatTodayDate
import com.lovebot.connect.reminders.normalizeReminderDate
import com.lovebot.connect.service.NashaRelayService
import java.util.Calendar

private val LovePurple = Color(0xFF8055B8)

@Composable
fun ReminderAlarmScreen(
    onBackClick: () -> Unit,
    onNotificationClick: () -> Unit = {}
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val repo = remember(context) { ReminderRepository.getInstance(context) }
    val reminders by repo.reminders.collectAsStateWithLifecycle()
    val relayState by NashaRelayService.uiState.collectAsStateWithLifecycle()

    var reminderTitle by remember { mutableStateOf("") }
    var selectedDate by remember { mutableStateOf(formatTodayDate()) }
    var selectedTime by remember { mutableStateOf("09:00 AM") }

    var todayStr by remember { mutableStateOf(formatTodayDate()) }
    LaunchedEffect(Unit) {
        while (true) {
            repo.markOverdueCompleted()
            todayStr = formatTodayDate()
            kotlinx.coroutines.delay(15_000L)
        }
    }
    val todayReminders = reminders.filter { normalizeReminderDate(it.date) == todayStr && !it.completed }
    val upcomingReminders = reminders.filter { normalizeReminderDate(it.date) != todayStr && !it.completed }
    val completedReminders = reminders.filter { it.completed }
    val activeCount = todayReminders.size + upcomingReminders.size

    val submitReminder: () -> Unit = {
        val title = reminderTitle.trim()
        if (title.isEmpty()) {
            Toast.makeText(context, "Enter a reminder title", Toast.LENGTH_SHORT).show()
        } else {
            repo.addReminder(
                title = title,
                date = selectedDate,
                time = selectedTime,
                source = "phone"
            )
            reminderTitle = ""
            Toast.makeText(
                context,
                if (relayState.peerOnline) "Reminder saved & sent to LoveBot!" else "Reminder saved & scheduled!",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(18.dp)
    ) {
        // HEADER
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBackClick) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Go back to Home",
                    tint = Color(0xFFA78BFA),
                    modifier = Modifier.size(26.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Reminders",
                        fontSize = 23.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onBackground
                    )
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = LovePurple.copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = "$activeCount active",
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                            color = LovePurple,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Text(
                    text = if (relayState.peerOnline) {
                        "Synced with ESP32-S3 bot"
                    } else {
                        "Saved locally · syncs when bot connects"
                    },
                    fontSize = 12.sp,
                    color = if (relayState.peerOnline) Color(0xFF10B981) else colors.onSurfaceVariant
                )
            }

            IconButton(
                onClick = {
                    val sent = NashaRelayService.syncRemindersNow()
                    Toast.makeText(
                        context,
                        if (sent) "Reminders synced with ESP32-S3!" else "Start Nasha v1 Relay to sync with bot.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            ) {
                Icon(
                    imageVector = Icons.Default.Sync,
                    contentDescription = "Sync reminders with ESP32-S3",
                    tint = if (relayState.peerOnline) Color(0xFF10B981) else LovePurple
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // ESP32 SYNC STATUS PILL
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = if (relayState.peerOnline) Color(0xFF10B981).copy(alpha = 0.12f) else colors.surfaceVariant.copy(alpha = 0.55f),
            border = BorderStroke(
                1.dp,
                if (relayState.peerOnline) Color(0xFF10B981).copy(alpha = 0.45f) else colors.outline.copy(alpha = 0.3f)
            )
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (relayState.peerOnline) Icons.Default.CloudDone else Icons.Default.CloudOff,
                    contentDescription = null,
                    tint = if (relayState.peerOnline) Color(0xFF10B981) else colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = if (relayState.peerOnline) {
                        "ESP32-S3 online · Phone: $activeCount · Bot: ${relayState.telemetry.reminderCount}"
                    } else {
                        "ESP32-S3 offline · $activeCount active reminder(s) on phone"
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // REMIND ME CARD
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = colors.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Remind me",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface
                )

                OutlinedTextField(
                    value = reminderTitle,
                    onValueChange = { reminderTitle = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text("What should I remind you about?", color = colors.onSurfaceVariant)
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { submitReminder() }
                    ),
                    textStyle = TextStyle(color = colors.onSurface, fontSize = 15.sp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = colors.onSurface,
                        unfocusedTextColor = colors.onSurface,
                        cursorColor = LovePurple,
                        focusedBorderColor = LovePurple,
                        unfocusedBorderColor = colors.outline,
                        focusedContainerColor = colors.surface,
                        unfocusedContainerColor = colors.surface
                    )
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val cal = Calendar.getInstance()
                            DatePickerDialog(
                                context,
                                { _, year, month, day ->
                                    selectedDate = "%02d/%02d/%04d".format(day, month + 1, year)
                                },
                                cal.get(Calendar.YEAR),
                                cal.get(Calendar.MONTH),
                                cal.get(Calendar.DAY_OF_MONTH)
                            ).show()
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.CalendarMonth, contentDescription = null, tint = LovePurple)
                        Spacer(Modifier.width(6.dp))
                        Text(selectedDate, fontSize = 12.sp, color = colors.onSurface)
                    }

                    OutlinedButton(
                        onClick = {
                            val cal = Calendar.getInstance()
                            TimePickerDialog(
                                context,
                                { _, hour, minute ->
                                    selectedTime = formatDisplayTime(hour, minute)
                                },
                                cal.get(Calendar.HOUR_OF_DAY),
                                cal.get(Calendar.MINUTE),
                                false
                            ).show()
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Schedule, contentDescription = null, tint = LovePurple)
                        Spacer(Modifier.width(6.dp))
                        Text(selectedTime, fontSize = 12.sp, color = colors.onSurface)
                    }
                }

                Button(
                    onClick = submitReminder,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = LovePurple)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Add Reminder")
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // TODAY SECTION
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Today", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
            Surface(shape = RoundedCornerShape(20.dp), color = colors.secondaryContainer) {
                Text(
                    text = "${todayReminders.size} today",
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    color = colors.onSecondaryContainer,
                    fontSize = 11.sp
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        if (todayReminders.isEmpty()) {
            EmptyReminderCard("No upcoming reminders today.")
        } else {
            todayReminders.forEach { reminder ->
                ReminderCard(
                    reminder = reminder,
                    onToggleComplete = { repo.setCompleted(reminder.id, !reminder.completed) },
                    onSnooze = {
                        repo.snoozeReminder(reminder.id, minutes = 5)
                        Toast.makeText(context, "Snoozed 5 min", Toast.LENGTH_SHORT).show()
                    },
                    onDelete = { repo.deleteReminder(reminder.id) }
                )
            }
        }

        if (upcomingReminders.isNotEmpty()) {
            Spacer(modifier = Modifier.height(20.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Upcoming", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
                Surface(shape = RoundedCornerShape(20.dp), color = colors.secondaryContainer) {
                    Text(
                        text = "${upcomingReminders.size} upcoming",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        color = colors.onSecondaryContainer,
                        fontSize = 11.sp
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            upcomingReminders.forEach { reminder ->
                ReminderCard(
                    reminder = reminder,
                    onToggleComplete = { repo.setCompleted(reminder.id, !reminder.completed) },
                    onSnooze = {
                        repo.snoozeReminder(reminder.id, minutes = 5)
                        Toast.makeText(context, "Snoozed 5 min", Toast.LENGTH_SHORT).show()
                    },
                    onDelete = { repo.deleteReminder(reminder.id) }
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // COMPLETED SECTION
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Completed", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
            Surface(shape = RoundedCornerShape(20.dp), color = colors.secondaryContainer) {
                Text(
                    text = "${completedReminders.size} completed",
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    color = colors.onSecondaryContainer,
                    fontSize = 11.sp
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        if (completedReminders.isEmpty()) {
            EmptyReminderCard("Your completed reminders will appear here.")
        } else {
            completedReminders.forEach { reminder ->
                ReminderCard(
                    reminder = reminder,
                    onToggleComplete = { repo.setCompleted(reminder.id, false) },
                    onSnooze = {},
                    onDelete = { repo.deleteReminder(reminder.id) }
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "♥  LoveBot is ready to remind you!",
                color = LovePurple,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun ReminderCard(
    reminder: ReminderItem,
    onToggleComplete: () -> Unit,
    onSnooze: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = colors.surface)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onToggleComplete) {
                Icon(
                    imageVector = if (reminder.completed) Icons.Default.CheckCircle else Icons.Default.Circle,
                    contentDescription = "Toggle completed",
                    tint = if (reminder.completed) Color(0xFF399B72) else LovePurple
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = reminder.title,
                    color = if (reminder.completed) colors.onSurfaceVariant else colors.onSurface,
                    fontWeight = FontWeight.Medium,
                    textDecoration = if (reminder.completed) TextDecoration.LineThrough else TextDecoration.None
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${reminder.date} • ${reminder.time}",
                        color = colors.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                    if (reminder.source == "esp32" || reminder.source == "voice") {
                        Text(
                            text = if (reminder.source == "esp32") "• ESP32" else "• Voice",
                            color = LovePurple,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    if (reminder.syncedToBot) {
                        Text("• Synced", color = Color(0xFF10B981), fontSize = 10.sp)
                    }
                }
            }

            if (!reminder.completed) {
                IconButton(onClick = onSnooze) {
                    Icon(
                        imageVector = Icons.Default.Snooze,
                        contentDescription = "Snooze 5 min",
                        tint = LovePurple,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = "Delete reminder",
                    tint = colors.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun EmptyReminderCard(message: String) {
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = colors.surface.copy(alpha = 0.72f))
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            color = colors.onSurfaceVariant,
            fontSize = 13.sp
        )
    }
}
