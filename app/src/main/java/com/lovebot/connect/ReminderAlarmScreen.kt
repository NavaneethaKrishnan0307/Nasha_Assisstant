
package com.lovebot.connect

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import java.util.Calendar

private val LovePurple = Color(0xFF8055B8)

private data class ReminderItem(
    val title: String,
    val date: String,
    val time: String,
    val completed: Boolean = false
)

@Composable
fun ReminderAlarmScreen(
    onBackClick: () -> Unit,
    onNotificationClick: () -> Unit = {}
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme

    var reminderTitle by remember { mutableStateOf("") }
    var selectedDate by remember { mutableStateOf(getTodayDate()) }
    var selectedTime by remember { mutableStateOf("09:00 AM") }

    val reminders = remember {
        mutableStateListOf<ReminderItem>()
    }

    val todayReminders = reminders.filter {
        it.date == getTodayDate() && !it.completed
    }

    val completedReminders = reminders.filter {
        it.date == getTodayDate() && it.completed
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

            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = "Reminders",
                    fontSize = 23.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.onBackground
                )

                Text(
                    text = "Stay on top of your day",
                    fontSize = 13.sp,
                    color = colors.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // REMIND ME CARD
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(
                containerColor = colors.surface
            )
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

                // REMINDER TITLE
                OutlinedTextField(
                    value = reminderTitle,
                    onValueChange = { reminderTitle = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(
                            text = "What should I remind you about?",
                            color = colors.onSurfaceVariant
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    textStyle = TextStyle(
                        color = colors.onSurface,
                        fontSize = 15.sp
                    ),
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

                // DATE AND TIME
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val calendar = Calendar.getInstance()

                            DatePickerDialog(
                                context,
                                { _, year, month, day ->
                                    selectedDate =
                                        "%02d/%02d/%04d".format(
                                            day,
                                            month + 1,
                                            year
                                        )
                                },
                                calendar.get(Calendar.YEAR),
                                calendar.get(Calendar.MONTH),
                                calendar.get(Calendar.DAY_OF_MONTH)
                            ).show()
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            Icons.Default.CalendarMonth,
                            contentDescription = null,
                            tint = LovePurple
                        )

                        Spacer(Modifier.width(6.dp))

                        Text(
                            text = selectedDate,
                            fontSize = 12.sp,
                            color = colors.onSurface
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            val calendar = Calendar.getInstance()

                            TimePickerDialog(
                                context,
                                { _, hour, minute ->
                                    val amPm =
                                        if (hour >= 12) "PM" else "AM"

                                    val displayHour = when (hour % 12) {
                                        0 -> 12
                                        else -> hour % 12
                                    }

                                    selectedTime =
                                        "%02d:%02d %s".format(
                                            displayHour,
                                            minute,
                                            amPm
                                        )
                                },
                                calendar.get(Calendar.HOUR_OF_DAY),
                                calendar.get(Calendar.MINUTE),
                                false
                            ).show()
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            Icons.Default.Schedule,
                            contentDescription = null,
                            tint = LovePurple
                        )

                        Spacer(Modifier.width(6.dp))

                        Text(
                            text = selectedTime,
                            fontSize = 12.sp,
                            color = colors.onSurface
                        )
                    }
                }

                // ADD REMINDER BUTTON
                Button(
                    onClick = {
                        if (reminderTitle.isNotBlank()) {
                            reminders.add(
                                ReminderItem(
                                    title = reminderTitle.trim(),
                                    date = selectedDate,
                                    time = selectedTime
                                )
                            )

                            reminderTitle = ""
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LovePurple
                    )
                ) {
                    Icon(
                        Icons.Default.Add,
                        contentDescription = null
                    )

                    Spacer(Modifier.width(6.dp))

                    Text("Add Reminder")
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // TODAY SECTION
        Text(
            text = "Today",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = colors.onBackground
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (todayReminders.isEmpty()) {
            EmptyReminderCard("No upcoming reminders today.")
        } else {
            todayReminders.forEach { reminder ->
                ReminderCard(
                    reminder = reminder,
                    onComplete = {
                        val index = reminders.indexOf(reminder)

                        if (index >= 0) {
                            reminders[index] =
                                reminder.copy(completed = true)
                        }
                    },
                    onDelete = {
                        reminders.remove(reminder)
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // COMPLETED SECTION
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Today completed",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = colors.onBackground
            )

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = colors.secondaryContainer
            ) {
                Text(
                    text = "${completedReminders.size} completed",
                    modifier = Modifier.padding(
                        horizontal = 10.dp,
                        vertical = 5.dp
                    ),
                    color = colors.onSecondaryContainer,
                    fontSize = 11.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (completedReminders.isEmpty()) {
            EmptyReminderCard(
                "Your completed reminders will appear here."
            )
        } else {
            completedReminders.forEach { reminder ->
                ReminderCard(
                    reminder = reminder,
                    onComplete = {},
                    onDelete = {
                        reminders.remove(reminder)
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // LOVE BOT FOOTER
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

// REMINDER CARD
@Composable
private fun ReminderCard(
    reminder: ReminderItem,
    onComplete: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = colors.surface
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onComplete) {
                Icon(
                    imageVector = if (reminder.completed) {
                        Icons.Default.CheckCircle
                    } else {
                        Icons.Default.Circle
                    },
                    contentDescription = "Mark completed",
                    tint = if (reminder.completed) {
                        Color(0xFF399B72)
                    } else {
                        LovePurple
                    }
                )
            }

            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = reminder.title,
                    color = if (reminder.completed) {
                        colors.onSurfaceVariant
                    } else {
                        colors.onSurface
                    },
                    fontWeight = FontWeight.Medium,
                    textDecoration = if (reminder.completed) {
                        TextDecoration.LineThrough
                    } else {
                        TextDecoration.None
                    }
                )

                Text(
                    text = "${reminder.date}  •  ${reminder.time}",
                    color = colors.onSurfaceVariant,
                    fontSize = 11.sp
                )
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

// EMPTY REMINDER CARD
@Composable
private fun EmptyReminderCard(message: String) {
    val colors = MaterialTheme.colorScheme

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = colors.surface
        )
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            color = colors.onSurfaceVariant,
            fontSize = 13.sp
        )
    }
}

// TODAY'S DATE
private fun getTodayDate(): String {
    val calendar = Calendar.getInstance()

    return "%02d/%02d/%04d".format(
        calendar.get(Calendar.DAY_OF_MONTH),
        calendar.get(Calendar.MONTH) + 1,
        calendar.get(Calendar.YEAR)
    )
}
