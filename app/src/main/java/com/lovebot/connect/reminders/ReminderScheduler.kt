package com.lovebot.connect.reminders

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.lovebot.connect.notifications.LoveBotNotificationManager
import com.lovebot.connect.notifications.NotificationCategory
import com.lovebot.connect.service.NashaRelayService

object ReminderScheduler {
    const val ACTION_FIRE_REMINDER = "com.lovebot.connect.action.FIRE_REMINDER"
    const val EXTRA_REMINDER_ID = "reminder_id"
    const val EXTRA_REMINDER_TITLE = "reminder_title"
    const val EXTRA_REMINDER_TIME = "reminder_time"

    fun schedule(context: Context, item: ReminderItem) {
        if (item.deleted || item.completed) {
            cancel(context, item.id)
            return
        }
        val now = System.currentTimeMillis()
        if (item.triggerAtEpochMs <= now + 1000L) return

        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = buildPendingIntent(context, item.id, item.title, item.time)
        try {
            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.canScheduleExactAlarms()
            } else {
                true
            }
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerAtEpochMs, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerAtEpochMs, pi)
            }
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerAtEpochMs, pi)
        }
    }

    fun cancel(context: Context, reminderId: String) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = buildPendingIntent(context, reminderId, "", "")
        am.cancel(pi)
    }

    fun rescheduleAll(context: Context) {
        val repo = ReminderRepository.getInstance(context)
        repo.getAllVisible().forEach { schedule(context, it) }
    }

    private fun buildPendingIntent(
        context: Context,
        id: String,
        title: String,
        time: String
    ): PendingIntent {
        val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
            action = ACTION_FIRE_REMINDER
            putExtra(EXTRA_REMINDER_ID, id)
            putExtra(EXTRA_REMINDER_TITLE, title)
            putExtra(EXTRA_REMINDER_TIME, time)
        }
        return PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
}

class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                ReminderScheduler.rescheduleAll(context)
            }
            ReminderScheduler.ACTION_FIRE_REMINDER -> {
                val id = intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_ID).orEmpty()
                val title = intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_TITLE).orEmpty()
                    .ifBlank { "Reminder" }
                val time = intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_TIME).orEmpty()

                val body = if (time.isNotBlank()) "$title ($time)" else title
                LoveBotNotificationManager.showNotification(
                    context = context,
                    title = "LoveBot Reminder",
                    body = body,
                    category = NotificationCategory.REMINDER,
                    notificationId = id.hashCode().let { if (it == 0) 5100 else it },
                    urgent = true,
                    forwardToBot = false
                )
                if (id.isNotBlank()) {
                    ReminderRepository.getInstance(context).setCompleted(id, true)
                    NashaRelayService.announceReminderFired(context, id, title, time)
                }
            }
        }
    }
}
