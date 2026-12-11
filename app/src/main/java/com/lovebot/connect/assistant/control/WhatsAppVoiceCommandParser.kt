package com.lovebot.connect.assistant.control

import java.util.Locale

object WhatsAppVoiceCommandParser {

    private val EXCLUDED_CHANNEL_OR_QUESTION_GUARD = Regex(
        "\\b(?:via\\s+sms|by\\s+sms|on\\s+sms|send\\s+(?:an?\\s+)?sms|text\\s+message|e-?mail|gmail|outlook|telegram|instagram|slack|discord|whatsapp\\s+(?:status|feature|meaning|is|was|works|app\\s+store)|what\\s+is|how\\s+(?:do|does|to|can)|why\\s+(?:is|does)|explain|define)\\b",
        RegexOption.IGNORE_CASE
    )

    private val LEADING_POLITENESS_PREFIX = Regex(
        "^(?:(?:hey|hi|ok|okay)\\s+(?:lovebot|nasha)[,\\s]+)?(?:please\\s+|can\\s+you\\s+|could\\s+you\\s+|would\\s+you\\s+|i\\s+want\\s+to\\s+)+",
        RegexOption.IGNORE_CASE
    )

    private val TRAILING_WHATSAPP_CHANNEL = Regex(
        "(?:\\s+(?:on|via|using|through|in)\\s+whatsapp)\\s*[.!?]*$",
        RegexOption.IGNORE_CASE
    )

    private val PATTERN_TO_RECIPIENT_SAYING = Regex(
        "^(?:send\\s+(?:a\\s+|an\\s+)?)?(?:whatsapp\\s+(?:message\\s+)?|message\\s+)?to\\s+(.+?)\\s+(?:saying|that|:)\\s+(.+)$",
        RegexOption.IGNORE_CASE
    )

    private val PATTERN_SEND_MESSAGE_TO_RECIPIENT = Regex(
        "^(?:send|message|whatsapp)\\s+(.+)\\s+to\\s+(.+?)$",
        RegexOption.IGNORE_CASE
    )

    private val PATTERN_WHATSAPP_DIRECT_SAYING = Regex(
        "^(?:whatsapp|message)\\s+(.+?)\\s+(?:saying|that|:)\\s+(.+)$",
        RegexOption.IGNORE_CASE
    )

    private val IGNORED_RECIPIENTS = setOf(
        "me", "us", "you", "yourself", "lovebot", "nasha",
        "email", "mail", "sms", "support", "feedback",
        "server", "backend", "cloud", "home", "work"
    )

    fun parse(rawInput: String): WhatsAppParsedCommand? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        if (EXCLUDED_CHANNEL_OR_QUESTION_GUARD.containsMatchIn(trimmed)) return null

        var explicitWhatsApp = Regex("\\bwhatsapp\\b", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
        var body = trimmed.replace(LEADING_POLITENESS_PREFIX, "").trim()
        if (TRAILING_WHATSAPP_CHANNEL.containsMatchIn(body)) {
            explicitWhatsApp = true
            body = body.replace(TRAILING_WHATSAPP_CHANNEL, "").trim()
        } else {
            body = body.trimEnd('.', '!', '?').trim()
        }
        if (body.isEmpty()) return null

        // Pattern 1: "Send a WhatsApp message to Rahul saying Hi" / "Message to Priya saying I am busy"
        PATTERN_TO_RECIPIENT_SAYING.matchEntire(body)?.let { match ->
            val rawRecipient = stripInlineChannel(match.groupValues[1])
            val message = cleanMessageText(match.groupValues[2])
            return buildCommand(
                rawRecipient = rawRecipient,
                message = message,
                explicitWhatsApp = explicitWhatsApp
            )
        }

        // Pattern 2: "WhatsApp Rahul saying Hi" / "Message Priya on WhatsApp saying I'm busy"
        PATTERN_WHATSAPP_DIRECT_SAYING.matchEntire(body)?.let { match ->
            val rawRecipient = stripInlineChannel(match.groupValues[1])
            val message = cleanMessageText(match.groupValues[2])
            return buildCommand(
                rawRecipient = rawRecipient,
                message = message,
                explicitWhatsApp = explicitWhatsApp
            )
        }

        // Pattern 3: "Send Hi to Rahul [on WhatsApp]" / "Send Good morning to our Friends group"
        PATTERN_SEND_MESSAGE_TO_RECIPIENT.matchEntire(body)?.let { match ->
            val message = cleanMessageText(match.groupValues[1])
            val rawRecipient = stripInlineChannel(match.groupValues[2])
            // Guard against generic questions like "Send a letter to Santa" if clearly non-messaging?
            // Keep messaging intact unless recipient is excluded or message is empty.
            return buildCommand(
                rawRecipient = rawRecipient,
                message = message,
                explicitWhatsApp = explicitWhatsApp
            )
        }

        return null
    }

    private fun stripInlineChannel(raw: String): String {
        return raw
            .replace(Regex("\\s+(?:on|via|using|through|in)\\s+whatsapp\\b", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun cleanMessageText(raw: String): String {
        var cleaned = raw.trim().trimEnd('.', '!', '?')
        if ((cleaned.startsWith("\"") && cleaned.endsWith("\"")) ||
            (cleaned.startsWith("'") && cleaned.endsWith("'"))
        ) {
            if (cleaned.length >= 2) {
                cleaned = cleaned.substring(1, cleaned.length - 1).trim()
            }
        }
        // Restore terminal punctuation only if it wasn't stripped inside quotes; keep clean phrase
        return cleaned.trim()
    }

    private fun buildCommand(
        rawRecipient: String,
        message: String,
        explicitWhatsApp: Boolean
    ): WhatsAppParsedCommand? {
        if (message.isEmpty()) return null
        val cleanedRecipientRaw = rawRecipient
            .replace(Regex("^(?:my|our|the)\\s+", RegexOption.IGNORE_CASE), "")
            .trim()
            .trimEnd('.', '!', '?')
            .trim()
        if (cleanedRecipientRaw.isEmpty()) return null

        val lowerRecipient = cleanedRecipientRaw.lowercase(Locale.US)
        if (lowerRecipient in IGNORED_RECIPIENTS) return null
        if (lowerRecipient.contains("http://") || lowerRecipient.contains("https://")) return null

        val isGroup = Regex("\\bgroup\\b$", RegexOption.IGNORE_CASE).containsMatchIn(cleanedRecipientRaw)
        val recipientName = if (isGroup) {
            ControlManagerRepository.normalizeGroupQuery(cleanedRecipientRaw)
        } else {
            cleanedRecipientRaw
        }.trim()
        if (recipientName.isEmpty()) return null

        val phoneCandidate = recipientName.filter { it.isDigit() || it == '+' }
        val isPhone = phoneCandidate.count { it.isDigit() } >= 5 &&
            !recipientName.any { it.isLetter() }

        return WhatsAppParsedCommand(
            messageText = message,
            recipientName = if (isPhone) null else recipientName,
            phoneNumber = if (isPhone) phoneCandidate else null,
            isGroup = isGroup,
            explicitWhatsApp = explicitWhatsApp
        )
    }

    fun isAffirmativeConfirmation(text: String): Boolean {
        val norm = text.trim().lowercase(Locale.US).trimEnd('.', '!', '?')
        return norm in setOf(
            "yes", "yeah", "yep", "yup", "sure", "ok", "okay", "confirm", "confirmed",
            "authorize", "authorise", "allow", "go ahead", "send", "send it", "proceed",
            "do it", "please do", "yes please", "yes authorize", "yes send", "yes confirm"
        ) || Regex(
            "^(?:yes|yeah|ok|okay)[,\\s]+(?:authorize|authorise|allow|confirm|send|go\\s+ahead)\\b",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(norm)
    }

    fun isNegativeCancellation(text: String): Boolean {
        val norm = text.trim().lowercase(Locale.US).trimEnd('.', '!', '?')
        return norm in setOf(
            "no", "nope", "nah", "cancel", "stop", "don't", "do not", "never mind",
            "nevermind", "abort", "no thanks", "not now"
        ) || Regex(
            "^(?:no|cancel|don't|do\\s+not)\\b",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(norm)
    }
}
