package com.lovebot.connect.reminders

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

data class ReminderItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val date: String,
    val time: String,
    val triggerAtEpochMs: Long = computeTriggerAtEpochMs(date, time),
    val completed: Boolean = false,
    val repeatRule: String = "none",
    val updatedAtMs: Long = System.currentTimeMillis(),
    val deleted: Boolean = false,
    val source: String = "phone",
    val syncedToBot: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title.take(120))
        put("date", date)
        put("time", time)
        put("triggerAtEpochMs", triggerAtEpochMs)
        put("completed", completed)
        put("repeatRule", repeatRule)
        put("updatedAtMs", updatedAtMs)
        put("deleted", deleted)
        put("source", source)
        put("syncedToBot", syncedToBot)
    }

    /**
     * Compact JSON representation sent to the ESP32-S3 (smaller field names save RAM/bandwidth).
     */
    fun toEsp32Json(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title.take(80))
        put("date", date)
        put("time", time)
        put("triggerAtSec", (triggerAtEpochMs / 1000L).coerceAtLeast(0L))
        put("completed", completed)
        put("repeat", repeatRule)
        put("updatedAtMs", updatedAtMs)
        put("deleted", deleted)
        put("source", source)
    }

    companion object {
        fun fromJson(obj: JSONObject): ReminderItem? {
            val title = obj.optString("title", "").trim()
            val id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
            val deleted = obj.optBoolean("deleted", false)
            if (title.isEmpty() && !deleted) return null

            val date = obj.optString("date", formatTodayDate()).ifBlank { formatTodayDate() }
            val time = obj.optString("time", "09:00 AM").ifBlank { "09:00 AM" }
            val triggerMs = when {
                obj.has("triggerAtEpochMs") -> obj.optLong("triggerAtEpochMs", 0L)
                obj.has("triggerAtSec") -> obj.optLong("triggerAtSec", 0L) * 1000L
                else -> computeTriggerAtEpochMs(date, time)
            }.takeIf { it > 0L } ?: computeTriggerAtEpochMs(date, time)

            return ReminderItem(
                id = id,
                title = title,
                date = date,
                time = time,
                triggerAtEpochMs = triggerMs,
                completed = obj.optBoolean("completed", false),
                repeatRule = obj.optString("repeatRule", obj.optString("repeat", "none")).ifBlank { "none" },
                updatedAtMs = obj.optLong("updatedAtMs", System.currentTimeMillis()),
                deleted = deleted,
                source = obj.optString("source", "phone").ifBlank { "phone" },
                syncedToBot = obj.optBoolean("syncedToBot", false)
            )
        }
    }
}

fun formatTodayDate(nowMs: Long = System.currentTimeMillis()): String =
    SimpleDateFormat("dd/MM/yyyy", Locale.US).format(Date(nowMs))

fun formatDisplayTime(hour24: Int, minute: Int): String {
    val amPm = if (hour24 >= 12) "PM" else "AM"
    val h12 = when (hour24 % 12) {
        0 -> 12
        else -> hour24 % 12
    }
    return "%02d:%02d %s".format(Locale.US, h12, minute, amPm)
}

/**
 * Normalizes `dd/MM/yyyy` or `yyyy-MM-dd` strings to canonical `dd/MM/yyyy`.
 */
fun normalizeReminderDate(dateStr: String): String {
    val trimmed = dateStr.trim()
    val dParts = trimmed.split("/")
    if (dParts.size == 3) {
        val day = dParts[0].toIntOrNull()
        val month = dParts[1].toIntOrNull()
        val year = dParts[2].toIntOrNull()
        if (day != null && month != null && year != null) {
            return "%02d/%02d/%04d".format(Locale.US, day.coerceIn(1, 31), month.coerceIn(1, 12), year)
        }
    }
    val iso = trimmed.split("-")
    if (iso.size == 3) {
        val year = iso[0].toIntOrNull()
        val month = iso[1].toIntOrNull()
        val day = iso[2].toIntOrNull()
        if (day != null && month != null && year != null) {
            return "%02d/%02d/%04d".format(Locale.US, day.coerceIn(1, 31), month.coerceIn(1, 12), year)
        }
    }
    return trimmed
}

/**
 * Parses `HH:mm`, `h:mm AM/PM`, or `h AM/PM` into `(hour24, minute)`.
 */
fun parseTimeToHourMinute(timeStr: String): Pair<Int, Int>? {
    val clean = timeStr.trim().uppercase(Locale.US)
    val match = Regex("^(\\d{1,2})(?::(\\d{2}))?\\s*(AM|PM)?$").find(clean) ?: return null
    val rawHour = match.groupValues[1].toIntOrNull() ?: return null
    val minute = (match.groupValues[2].toIntOrNull() ?: 0).coerceIn(0, 59)
    val amPm = match.groupValues[3]
    val hour24 = when {
        amPm == "PM" && rawHour in 1..11 -> rawHour + 12
        amPm == "AM" && rawHour == 12 -> 0
        rawHour in 0..23 -> rawHour
        else -> return null
    }
    return hour24 to minute
}

fun computeTriggerAtEpochMs(dateStr: String, timeStr: String): Long {
    val cal = Calendar.getInstance()
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)

    val dParts = dateStr.trim().split("/")
    if (dParts.size == 3) {
        val day = dParts[0].toIntOrNull()
        val month = dParts[1].toIntOrNull()
        val year = dParts[2].toIntOrNull()
        if (day != null && month != null && year != null) {
            cal.set(Calendar.YEAR, year)
            cal.set(Calendar.MONTH, (month - 1).coerceIn(0, 11))
            cal.set(Calendar.DAY_OF_MONTH, day.coerceIn(1, 31))
        }
    } else if (dateStr.contains("-")) {
        val iso = dateStr.trim().split("-")
        if (iso.size == 3) {
            val year = iso[0].toIntOrNull()
            val month = iso[1].toIntOrNull()
            val day = iso[2].toIntOrNull()
            if (day != null && month != null && year != null) {
                cal.set(Calendar.YEAR, year)
                cal.set(Calendar.MONTH, (month - 1).coerceIn(0, 11))
                cal.set(Calendar.DAY_OF_MONTH, day.coerceIn(1, 31))
            }
        }
    }

    val cleanTime = timeStr.trim().uppercase(Locale.US)
    val isPm = cleanTime.endsWith("PM")
    val isAm = cleanTime.endsWith("AM")
    val hm = cleanTime.removeSuffix("AM").removeSuffix("PM").trim().split(":")
    if (hm.size >= 2) {
        var hour = hm[0].trim().toIntOrNull() ?: 9
        val minute = hm[1].trim().toIntOrNull() ?: 0
        if (isAm || isPm) {
            hour = when {
                isPm && hour < 12 -> hour + 12
                isAm && hour == 12 -> 0
                else -> hour
            }
        }
        cal.set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
        cal.set(Calendar.MINUTE, minute.coerceIn(0, 59))
    }

    return cal.timeInMillis
}
