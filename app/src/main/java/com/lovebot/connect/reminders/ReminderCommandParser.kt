package com.lovebot.connect.reminders

import java.util.Calendar
import java.util.Locale

sealed interface ParsedReminderIntent {
    data class Create(
        val title: String,
        val date: String,
        val time: String,
        val triggerAtEpochMs: Long
    ) : ParsedReminderIntent

    data object ListOrCount : ParsedReminderIntent
}

/**
 * Parses typed or spoken reminder commands directly on-device so that reminders
 * are always saved into [ReminderRepository] (and shown in Reminders with the
 * updated count), even offline or when the AI backend doesn't emit a tool call.
 */
object ReminderCommandParser {

    private val NEGATIVE_GUARD = Regex(
        "\\b(?:what\\s+is\\s+a\\s+reminder|what\\s+are\\s+reminders|how\\s+(?:do|does|to)\\s+(?:a\\s+)?reminders?\\s+work|why\\s+(?:do\\s+i|should\\s+i)\\s+(?:need|use)|explain\\s+reminders?|meaning\\s+of\\s+reminder|definition\\s+of\\s+reminder|tutorial|documentation)\\b",
        RegexOption.IGNORE_CASE
    )

    private val LIST_OR_COUNT_PATTERN = Regex(
        "^(?:please\\s+|can\\s+you\\s+|could\\s+you\\s+|hey\\s+(?:lovebot|nasha)[,\\s]+)?(?:" +
            "how\\s+many\\s+reminders?(?:\\s+do\\s+i\\s+have|\\s+are\\s+(?:there|set|active))?" +
            "|(?:show|list|view|get|check|read|tell\\s+me|what(?:'s|\\s+are))\\s+(?:all\\s+)?(?:my\\s+|the\\s+)?(?:active\\s+|upcoming\\s+|today'?s?\\s+|pending\\s+)?reminders?" +
            "|do\\s+i\\s+have\\s+any\\s+reminders?" +
            "|reminder\\s+count" +
            "|count\\s+(?:my\\s+|the\\s+)?reminders?" +
            ")[?!.]*$",
        RegexOption.IGNORE_CASE
    )

    private val PREFIX_STRIP = Regex(
        "^(?:(?:okay|ok|um|uh|yo|hi|hey|actually|so|please|can\\s+you|could\\s+you|would\\s+you|will\\s+you)[,\\s]+|(?:hey\\s+)?(?:lovebot|nasha)[,\\s]+)+",
        RegexOption.IGNORE_CASE
    )

    private val REMIND_ME_PATTERN = Regex(
        "^remind\\s+(?:(?:me|us)\\b[\\s,:-]*|(?:to|about|for)\\s+)(.+)$",
        RegexOption.IGNORE_CASE
    )

    private val REMEMBER_TO_PATTERN = Regex(
        "^(?:remember\\s+to|don'?t\\s+let\\s+me\\s+forget(?:\\s+to)?)\\b[\\s,:-]*(.+)$",
        RegexOption.IGNORE_CASE
    )

    private val TIME_FIRST_REMIND_PATTERN = Regex(
        "^((?:in|after|at|on|tomorrow|tonight|today)\\b.+?)\\s+remind\\s+(?:(?:me|us)\\b[\\s,:-]*|(?:to|about|for)\\s+)(.+)$",
        RegexOption.IGNORE_CASE
    )

    private val SET_REMINDER_PATTERN = Regex(
        "^(?:set|add|create|schedule|save|make|new)\\s+(?:(?:the|a|an|me\\s+a|my|new)\\s+)*(?:reminder|remainder)\\b[\\s,:-]*(.+)$",
        RegexOption.IGNORE_CASE
    )

    private val COLON_REMINDER_PATTERN = Regex(
        "^(?:reminder|remainder)\\s*[:\\-]\\s*(.+)$",
        RegexOption.IGNORE_CASE
    )

    private val RELATIVE_DURATION_PATTERN = Regex(
        "\\b(?:in|after)\\s+(?:(half\\s+an?\\s+hour|an?\\s+hour|a\\s+minute)|(?:(\\d+)\\s*(?:h|hr|hrs|hours?)\\s*(?:and\\s+)?(?:(\\d+)\\s*(?:m|min|mins|minutes?))?)|(\\d+)\\s*(sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days))\\b",
        RegexOption.IGNORE_CASE
    )

    private val ISO_DATE_PATTERN = Regex("\\b(\\d{4})-(\\d{1,2})-(\\d{1,2})\\b")
    private val DMY_DATE_PATTERN = Regex("\\b(\\d{1,2})/(\\d{1,2})/(\\d{4})\\b")

    private val DAY_AFTER_TOMORROW_PATTERN = Regex("\\bday\\s+after\\s+tomorrow\\b", RegexOption.IGNORE_CASE)
    private val TOMORROW_PATTERN = Regex("\\b(?:tomorrow|tmrw|tmr)\\b", RegexOption.IGNORE_CASE)
    private val TONIGHT_PATTERN = Regex("\\btonight\\b", RegexOption.IGNORE_CASE)
    private val TODAY_PATTERN = Regex("\\btoday\\b", RegexOption.IGNORE_CASE)
    private val THIS_MORNING_PATTERN = Regex("\\bthis\\s+morning\\b", RegexOption.IGNORE_CASE)
    private val THIS_AFTERNOON_PATTERN = Regex("\\bthis\\s+afternoon\\b", RegexOption.IGNORE_CASE)
    private val THIS_EVENING_PATTERN = Regex("\\bthis\\s+evening\\b", RegexOption.IGNORE_CASE)

    private val WEEKDAY_PATTERN = Regex(
        "\\b(?:on\\s+|next\\s+|this\\s+)?(sunday|monday|tuesday|wednesday|thursday|friday|saturday)\\b",
        RegexOption.IGNORE_CASE
    )

    // Matches: "at 5pm", "at 5:30 pm", "at 17:30", "at 9", "5:30pm", "7 am", "14:45"
    private val TIME_PATTERN = Regex(
        "(?:\\bat\\s+)?(?:(\\d{1,2}):(\\d{2})\\s*(am|pm)?\\b|(\\d{1,2})\\s*(am|pm)\\b)|\\bat\\s+(\\d{1,2})\\b(?!\\s*(?:sec|secs|second|seconds|min|mins|minute|minutes|hr|hrs|hour|hours|day|days))",
        RegexOption.IGNORE_CASE
    )

    private val WEEKDAY_MAP = mapOf(
        "sunday" to Calendar.SUNDAY,
        "monday" to Calendar.MONDAY,
        "tuesday" to Calendar.TUESDAY,
        "wednesday" to Calendar.WEDNESDAY,
        "thursday" to Calendar.THURSDAY,
        "friday" to Calendar.FRIDAY,
        "saturday" to Calendar.SATURDAY
    )

    private val NUMBER_WORDS = mapOf(
        "one" to "1",
        "two" to "2",
        "three" to "3",
        "four" to "4",
        "five" to "5",
        "six" to "6",
        "seven" to "7",
        "eight" to "8",
        "nine" to "9",
        "ten" to "10",
        "eleven" to "11",
        "twelve" to "12",
        "fifteen" to "15",
        "twenty" to "20",
        "thirty" to "30",
        "forty-five" to "45",
        "forty five" to "45",
        "forty" to "40",
        "fifty" to "50"
    )

    private val NUMBER_WORD_CONTEXT_PATTERN = Regex(
        "\\b(in|after|at)\\s+(forty[- ]five|fifteen|twenty|thirty|forty|fifty|eleven|twelve|three|seven|eight|four|five|nine|one|two|six|ten)\\b",
        RegexOption.IGNORE_CASE
    )

    private val PERIOD_AM_PM_PATTERN = Regex("\\b([ap])\\s*\\.\\s*m\\s*\\.", RegexOption.IGNORE_CASE)
    private val DOT_AM_PM_PATTERN = Regex("\\b(\\d{1,2})\\s*\\.\\s*(am|pm)\\b", RegexOption.IGNORE_CASE)
    private val DOT_TIME_PATTERN = Regex("\\b(\\d{1,2})\\.(\\d{2})(\\s*(?:am|pm))?\\b", RegexOption.IGNORE_CASE)
    private val OCLOCK_PATTERN = Regex(
        "\\b(\\d{1,2})\\s*o'?\\s*clock(?:\\s+(?:in\\s+the\\s+)?(morning|afternoon|evening|night))?\\b",
        RegexOption.IGNORE_CASE
    )
    private val DAYPART_AFTER_TIME_PATTERN = Regex(
        "(\\bat\\s+\\d{1,2}(?::\\d{2})?)\\s+(in\\s+the\\s+morning|in\\s+the\\s+afternoon|in\\s+the\\s+evening|at\\s+night)\\b",
        RegexOption.IGNORE_CASE
    )

    private fun normalizeSpokenTimeText(input: String): String {
        var s = PERIOD_AM_PM_PATTERN.replace(input) { m ->
            "${m.groupValues[1].lowercase(Locale.US)}m"
        }
        s = DOT_AM_PM_PATTERN.replace(s) { m ->
            "${m.groupValues[1]} ${m.groupValues[2].lowercase(Locale.US)}"
        }
        s = DOT_TIME_PATTERN.replace(s) { m ->
            val min = m.groupValues[2].toIntOrNull()
            if (min != null && min in 0..59) {
                "${m.groupValues[1]}:${m.groupValues[2]}${m.groupValues[3]}"
            } else {
                m.value
            }
        }
        s = NUMBER_WORD_CONTEXT_PATTERN.replace(s) { m ->
            val key = m.groupValues[2].lowercase(Locale.US)
            val digit = NUMBER_WORDS[key] ?: m.groupValues[2]
            "${m.groupValues[1]} $digit"
        }
        s = OCLOCK_PATTERN.replace(s) { m ->
            val hour = m.groupValues[1]
            when (m.groupValues[2].lowercase(Locale.US)) {
                "morning" -> "$hour am"
                "afternoon", "evening", "night" -> "$hour pm"
                else -> "$hour:00"
            }
        }
        s = DAYPART_AFTER_TIME_PATTERN.replace(s) { m ->
            val suffix = if (m.groupValues[2].lowercase(Locale.US).contains("morning")) "am" else "pm"
            "${m.groupValues[1]} $suffix"
        }
        return s
    }

    fun parse(rawText: String, nowMs: Long = System.currentTimeMillis()): ParsedReminderIntent? {
        val trimmed = rawText.trim().replace(Regex("\\s+"), " ")
        if (trimmed.isEmpty()) return null

        if (NEGATIVE_GUARD.containsMatchIn(trimmed)) return null

        if (LIST_OR_COUNT_PATTERN.containsMatchIn(trimmed)) {
            return ParsedReminderIntent.ListOrCount
        }

        val withoutPrefix = trimmed.replace(PREFIX_STRIP, "").trim()
        val timeFirst = TIME_FIRST_REMIND_PATTERN.find(withoutPrefix)
        val body = if (timeFirst != null) {
            "${timeFirst.groupValues[2].trim()} ${timeFirst.groupValues[1].trim()}"
        } else {
            REMIND_ME_PATTERN.find(withoutPrefix)?.groupValues?.getOrNull(1)
                ?: SET_REMINDER_PATTERN.find(withoutPrefix)?.groupValues?.getOrNull(1)
                ?: COLON_REMINDER_PATTERN.find(withoutPrefix)?.groupValues?.getOrNull(1)
                ?: REMEMBER_TO_PATTERN.find(withoutPrefix)?.groupValues?.getOrNull(1)
                ?: return null
        }

        val cleanBody = normalizeSpokenTimeText(body.trim())
        if (cleanBody.isEmpty()) return null

        return parseCreateBody(cleanBody, nowMs)
    }

    private fun parseCreateBody(body: String, nowMs: Long): ParsedReminderIntent.Create {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        var working = body
        var hasExplicitDate = false
        var hasExplicitTime = false
        var usedRelativeDuration = false
        var isTonight = false

        // 1. Relative duration ("in 10 minutes", "in 1 hour 30 min", "in half an hour", "in 2 days")
        val relMatch = RELATIVE_DURATION_PATTERN.find(working)
        if (relMatch != null) {
            usedRelativeDuration = true
            val phrase = relMatch.groupValues[1].lowercase(Locale.US)
            val comboHours = relMatch.groupValues[2].toIntOrNull()
            val comboMins = relMatch.groupValues[3].toIntOrNull()
            val amount = relMatch.groupValues[4].toIntOrNull()
            val unit = relMatch.groupValues[5].lowercase(Locale.US)

            val targetMs = when {
                phrase.contains("half") -> nowMs + 30 * 60_000L
                phrase.contains("hour") -> nowMs + 60 * 60_000L
                phrase.contains("minute") -> nowMs + 60_000L
                comboHours != null -> nowMs + (comboHours * 60L + (comboMins?.toLong() ?: 0L)) * 60_000L
                amount != null && unit.startsWith("sec") -> nowMs + amount * 1_000L
                amount != null && unit.startsWith("m") -> nowMs + amount * 60_000L
                amount != null && unit.startsWith("h") -> nowMs + amount * 3_600_000L
                amount != null && unit.startsWith("d") -> nowMs + amount * 86_400_000L
                else -> nowMs + 15 * 60_000L
            }
            cal.timeInMillis = targetMs
            if (!unit.startsWith("sec")) {
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
            }
            hasExplicitDate = true
            hasExplicitTime = true
            working = working.removeRange(relMatch.range)
        }

        // 2. Explicit numeric date (YYYY-MM-DD or DD/MM/YYYY)
        if (!usedRelativeDuration) {
            val isoMatch = ISO_DATE_PATTERN.find(working)
            val dmyMatch = if (isoMatch == null) DMY_DATE_PATTERN.find(working) else null
            if (isoMatch != null) {
                val y = isoMatch.groupValues[1].toIntOrNull()
                val m = isoMatch.groupValues[2].toIntOrNull()
                val d = isoMatch.groupValues[3].toIntOrNull()
                if (y != null && m != null && d != null) {
                    cal.set(Calendar.YEAR, y)
                    cal.set(Calendar.MONTH, (m - 1).coerceIn(0, 11))
                    cal.set(Calendar.DAY_OF_MONTH, d.coerceIn(1, 31))
                    hasExplicitDate = true
                    working = working.removeRange(isoMatch.range)
                }
            } else if (dmyMatch != null) {
                val d = dmyMatch.groupValues[1].toIntOrNull()
                val m = dmyMatch.groupValues[2].toIntOrNull()
                val y = dmyMatch.groupValues[3].toIntOrNull()
                if (y != null && m != null && d != null) {
                    cal.set(Calendar.YEAR, y)
                    cal.set(Calendar.MONTH, (m - 1).coerceIn(0, 11))
                    cal.set(Calendar.DAY_OF_MONTH, d.coerceIn(1, 31))
                    hasExplicitDate = true
                    working = working.removeRange(dmyMatch.range)
                }
            }
        }

        // 3. Relative day keywords
        if (!hasExplicitDate) {
            when {
                DAY_AFTER_TOMORROW_PATTERN.containsMatchIn(working) -> {
                    cal.add(Calendar.DAY_OF_YEAR, 2)
                    hasExplicitDate = true
                    working = working.replace(DAY_AFTER_TOMORROW_PATTERN, " ")
                }
                TOMORROW_PATTERN.containsMatchIn(working) -> {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                    hasExplicitDate = true
                    working = working.replace(TOMORROW_PATTERN, " ")
                }
                TONIGHT_PATTERN.containsMatchIn(working) -> {
                    hasExplicitDate = true
                    isTonight = true
                    cal.set(Calendar.HOUR_OF_DAY, 20)
                    cal.set(Calendar.MINUTE, 0)
                    working = working.replace(TONIGHT_PATTERN, " ")
                }
                TODAY_PATTERN.containsMatchIn(working) -> {
                    hasExplicitDate = true
                    working = working.replace(TODAY_PATTERN, " ")
                }
                else -> {
                    val wdMatch = WEEKDAY_PATTERN.find(working)
                    if (wdMatch != null) {
                        val targetDow = WEEKDAY_MAP[wdMatch.groupValues[1].lowercase(Locale.US)]
                        if (targetDow != null) {
                            val currentDow = cal.get(Calendar.DAY_OF_WEEK)
                            var delta = (targetDow - currentDow + 7) % 7
                            if (delta == 0) delta = 7
                            cal.add(Calendar.DAY_OF_YEAR, delta)
                            hasExplicitDate = true
                            working = working.removeRange(wdMatch.range)
                        }
                    }
                }
            }
        }

        // 4. Time-of-day phrases when no numeric time overrides them
        var defaultHour: Int? = null
        when {
            THIS_MORNING_PATTERN.containsMatchIn(working) -> {
                defaultHour = 9
                working = working.replace(THIS_MORNING_PATTERN, " ")
            }
            THIS_AFTERNOON_PATTERN.containsMatchIn(working) -> {
                defaultHour = 14
                working = working.replace(THIS_AFTERNOON_PATTERN, " ")
            }
            THIS_EVENING_PATTERN.containsMatchIn(working) -> {
                defaultHour = 18
                working = working.replace(THIS_EVENING_PATTERN, " ")
            }
        }

        // 5. Explicit time ("at 5pm", "7:30 pm", "19:00", "at 8")
        if (!usedRelativeDuration) {
            val timeMatch = TIME_PATTERN.find(working)
            if (timeMatch != null) {
                val colonHour = timeMatch.groupValues[1].toIntOrNull()
                val colonMin = timeMatch.groupValues[2].toIntOrNull()
                val colonAmPm = timeMatch.groupValues[3].lowercase(Locale.US)
                val simpleHour = timeMatch.groupValues[4].toIntOrNull()
                val simpleAmPm = timeMatch.groupValues[5].lowercase(Locale.US)
                val atHour = timeMatch.groupValues[6].toIntOrNull()

                val rawHour = colonHour ?: simpleHour ?: atHour
                val minute = (colonMin ?: 0).coerceIn(0, 59)
                val amPm = if (colonHour != null) colonAmPm else simpleAmPm

                if (rawHour != null && rawHour in 0..23) {
                    val hour24 = when {
                        amPm == "pm" && rawHour in 1..11 -> rawHour + 12
                        amPm == "am" && rawHour == 12 -> 0
                        else -> rawHour
                    }.coerceIn(0, 23)
                    cal.set(Calendar.HOUR_OF_DAY, hour24)
                    cal.set(Calendar.MINUTE, minute)
                    hasExplicitTime = true
                    working = working.removeRange(timeMatch.range)
                }
            } else if (defaultHour != null) {
                cal.set(Calendar.HOUR_OF_DAY, defaultHour)
                cal.set(Calendar.MINUTE, 0)
                hasExplicitTime = true
            }
        }

        // Apply sensible defaults
        if (!usedRelativeDuration) {
            if (hasExplicitTime && !hasExplicitDate && cal.timeInMillis <= nowMs) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            } else if (!hasExplicitTime && hasExplicitDate) {
                if (!isTonight) {
                    cal.set(Calendar.HOUR_OF_DAY, 9)
                    cal.set(Calendar.MINUTE, 0)
                }
            } else if (!hasExplicitTime && !hasExplicitDate) {
                cal.timeInMillis = nowMs + 15 * 60_000L
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
            }
        }

        val cleanedTitle = cleanTitle(working)
        val dateStr = formatTodayDate(cal.timeInMillis)
        val timeStr = formatDisplayTime(
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE)
        )

        return ParsedReminderIntent.Create(
            title = cleanedTitle,
            date = dateStr,
            time = timeStr,
            triggerAtEpochMs = cal.timeInMillis
        )
    }

    private fun cleanTitle(raw: String): String {
        var s = raw
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.', ',', ';', ':', '!', '?', '-', '"', '\'')

        // Remove leading connector phrases like "to ", "for ", "about ", "that "
        val leading = Regex("^(?:to|for|about|that|on|at|by)\\s+", RegexOption.IGNORE_CASE)
        while (leading.containsMatchIn(s)) {
            s = s.replace(leading, "").trim()
        }

        // Remove dangling trailing prepositions left behind after removing time/date
        val trailing = Regex("\\s+(?:at|on|by|for|to|in|from|about|the|next|this)$", RegexOption.IGNORE_CASE)
        while (trailing.containsMatchIn(s)) {
            s = s.replace(trailing, "").trim()
        }

        s = s.trim('.', ',', ';', ':', '!', '?', '-', '"', '\'').trim()
        if (s.isEmpty()) return "Reminder"
        return s.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString()
        }
    }
}
