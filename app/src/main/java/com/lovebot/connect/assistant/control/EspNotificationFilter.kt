package com.lovebot.connect.assistant.control

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class EspFilterDecision(
    val allowed: Boolean,
    val reason: String,
    val matchedContact: AuthorizedContact? = null
)

data class EspFilterStats(
    val allowedCount: Int = 0,
    val deniedCount: Int = 0,
    val lastEvent: String = ""
)

/**
 * Pure, unit-testable filter for forwarding missed calls and WhatsApp notifications
 * to the ESP32-S3 Alerts screen. All filtering runs strictly on-device.
 */
object EspNotificationFilter {

    private const val DEDUP_WINDOW_MS = 10_000L
    private val dedupLock = Any()
    private val recentKeys = LinkedHashMap<String, Long>()

    private val _stats = MutableStateFlow(EspFilterStats())
    val stats: StateFlow<EspFilterStats> = _stats.asStateFlow()

    fun evaluate(
        settings: ControlManagerSettings,
        category: EspAlertCategory,
        senderName: String?,
        phoneNumber: String?
    ): EspFilterDecision {
        if (!settings.espAlertsEnabled) {
            return EspFilterDecision(false, "ESP32 alerts turned off")
        }
        if (category == EspAlertCategory.MISSED_CALL && !settings.espMissedCallAlertsEnabled) {
            return EspFilterDecision(false, "Missed call alerts disabled")
        }
        if (category == EspAlertCategory.WHATSAPP && !settings.espWhatsappAlertsEnabled) {
            return EspFilterDecision(false, "WhatsApp alerts disabled")
        }

        val enabledContacts = settings.authorizedContacts.filter { it.enabled }
        if (enabledContacts.isEmpty()) {
            return EspFilterDecision(false, "Denied (no enabled contacts)")
        }

        val cleanPhone = phoneNumber?.trim().orEmpty()
        val cleanName = cleanSenderTitle(senderName)

        // 1. Match by normalized phone number (handles +91, spaces, dashes, leading 0).
        if (cleanPhone.isNotEmpty()) {
            val byPhone = enabledContacts.firstOrNull { contact ->
                ControlManagerRepository.phoneNumbersMatch(contact.normalizedNumber, cleanPhone) ||
                    ControlManagerRepository.phoneNumbersMatch(contact.phoneNumber, cleanPhone)
            }
            if (byPhone != null) {
                return EspFilterDecision(true, "Allowed contact: ${byPhone.name}", byPhone)
            }
        }

        // 2. WhatsApp sometimes displays a raw phone number in the notification title.
        if (cleanName.any { it.isDigit() } && cleanName.count { it.isDigit() } >= 7) {
            val byTitlePhone = enabledContacts.firstOrNull { contact ->
                ControlManagerRepository.phoneNumbersMatch(contact.normalizedNumber, cleanName) ||
                    ControlManagerRepository.phoneNumbersMatch(contact.phoneNumber, cleanName)
            }
            if (byTitlePhone != null) {
                return EspFilterDecision(true, "Allowed contact: ${byTitlePhone.name}", byTitlePhone)
            }
        }

        // 3. Match by contact display name (exact or leading name match, e.g. "Krishna" / "Krishna (2 messages)").
        if (cleanName.isNotEmpty()) {
            val normIncoming = ControlManagerRepository.normalizeName(cleanName)
            val byName = enabledContacts.firstOrNull { contact ->
                val normContact = ControlManagerRepository.normalizeName(contact.name)
                normContact.isNotEmpty() && (
                    normIncoming == normContact ||
                        normIncoming.startsWith("$normContact:") ||
                        normIncoming.startsWith("$normContact ")
                    )
            }
            if (byName != null) {
                return EspFilterDecision(true, "Allowed contact: ${byName.name}", byName)
            }
        }

        val who = cleanName.ifBlank { cleanPhone.ifBlank { "Unknown" } }
        return EspFilterDecision(false, "Denied: $who is not in allowed contacts")
    }

    fun cleanSenderTitle(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.trim()
            // Strip WhatsApp unread suffix like "(2 messages)" or "(3 new messages)"
            .replace(Regex("\\s*\\(\\d+\\s+(?:new\\s+)?messages?\\)\\s*$", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    fun isDuplicate(
        category: EspAlertCategory,
        senderName: String?,
        phoneNumber: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val normPhone = phoneNumber.orEmpty().filter { it.isDigit() }.takeLast(10)
        val normName = cleanSenderTitle(senderName).lowercase(Locale.US)
        val key = "${category.wireValue}|$normPhone|$normName"
        synchronized(dedupLock) {
            val iter = recentKeys.entries.iterator()
            while (iter.hasNext()) {
                if (nowMs - iter.next().value > DEDUP_WINDOW_MS) {
                    iter.remove()
                }
            }
            val prev = recentKeys[key]
            if (prev != null && nowMs - prev <= DEDUP_WINDOW_MS) {
                return true
            }
            recentKeys[key] = nowMs
            return false
        }
    }

    fun recordOutcome(decision: EspFilterDecision, category: EspAlertCategory, who: String) {
        val cur = _stats.value
        val label = if (decision.allowed) "ALLOWED" else "DENIED"
        val cleanWho = who.ifBlank { "Unknown" }.take(28)
        _stats.value = cur.copy(
            allowedCount = cur.allowedCount + if (decision.allowed) 1 else 0,
            deniedCount = cur.deniedCount + if (decision.allowed) 0 else 1,
            lastEvent = "$label ${category.label}: $cleanWho"
        )
    }

    fun resetForTest() {
        synchronized(dedupLock) { recentKeys.clear() }
        _stats.value = EspFilterStats()
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        return runCatching {
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
        }.getOrDefault(false)
    }
}
