package com.lovebot.connect.assistant.control

import androidx.compose.runtime.Immutable

@Immutable
data class AuthorizedContact(
    val id: String,
    val name: String,
    val phoneNumber: String,
    val normalizedNumber: String,
    val enabled: Boolean = true,
    val addedAtMillis: Long = System.currentTimeMillis()
)

@Immutable
data class AuthorizedGroup(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val addedAtMillis: Long = System.currentTimeMillis()
)

enum class WhatsAppSendingMode(val raw: String, val label: String) {
    ANDROID_WHATSAPP_HANDOFF(
        raw = "android_whatsapp_handoff",
        label = "Android WhatsApp App (Tap Send)"
    ),
    WHATSAPP_BUSINESS_CLOUD_API(
        raw = "whatsapp_business_cloud_api",
        label = "WhatsApp Business Cloud API (Automated)"
    );

    companion object {
        fun fromRaw(raw: String?): WhatsAppSendingMode = when (raw?.trim()?.lowercase()) {
            WHATSAPP_BUSINESS_CLOUD_API.raw -> WHATSAPP_BUSINESS_CLOUD_API
            else -> ANDROID_WHATSAPP_HANDOFF
        }
    }
}

@Immutable
data class WhatsAppBusinessApiConfig(
    val enabled: Boolean = false,
    val phoneNumberId: String = "",
    val accessToken: String = ""
) {
    val isConfigured: Boolean
        get() = enabled && phoneNumberId.isNotBlank() && accessToken.isNotBlank()
}

enum class EspNotificationFilterMode(val raw: String, val label: String) {
    ALL_USERS(
        raw = "all_users",
        label = "All Users"
    ),
    SELECTED_CONTACTS_ONLY(
        raw = "selected_contacts_only",
        label = "Selected Contacts Only"
    );

    companion object {
        fun fromRaw(raw: String?): EspNotificationFilterMode = SELECTED_CONTACTS_ONLY
    }
}

enum class EspAlertCategory(val wireValue: String, val label: String) {
    MISSED_CALL("missed_call", "Missed Call"),
    WHATSAPP("whatsapp", "WhatsApp")
}

@Immutable
data class ControlManagerSettings(
    val whatsappMessagingEnabled: Boolean = false,
    val requireConfirmationBeforeSending: Boolean = false,
    val authorizedContacts: List<AuthorizedContact> = emptyList(),
    val authorizedGroups: List<AuthorizedGroup> = emptyList(),
    val sendingMode: WhatsAppSendingMode = WhatsAppSendingMode.ANDROID_WHATSAPP_HANDOFF,
    val businessApiConfig: WhatsAppBusinessApiConfig = WhatsAppBusinessApiConfig(),
    val espAlertsEnabled: Boolean = true,
    val espNotificationFilterMode: EspNotificationFilterMode = EspNotificationFilterMode.SELECTED_CONTACTS_ONLY,
    val espMissedCallAlertsEnabled: Boolean = true,
    val espWhatsappAlertsEnabled: Boolean = true
) {
    val activeIntegrationUsesCloudApi: Boolean
        get() = sendingMode == WhatsAppSendingMode.WHATSAPP_BUSINESS_CLOUD_API &&
            businessApiConfig.isConfigured
}

data class DeviceContactMatch(
    val name: String,
    val phoneNumber: String,
    val normalizedNumber: String
)

data class WhatsAppParsedCommand(
    val messageText: String,
    val recipientName: String?,
    val phoneNumber: String? = null,
    val isGroup: Boolean = false,
    val explicitWhatsApp: Boolean = false
)

sealed interface RecipientPermissionDecision {
    data class AllowedContact(val contact: AuthorizedContact) : RecipientPermissionDecision
    data class AllowedGroup(val group: AuthorizedGroup) : RecipientPermissionDecision
    data object DisabledGlobally : RecipientPermissionDecision
    data class ContactDisabled(val contact: AuthorizedContact) : RecipientPermissionDecision
    data class GroupDisabled(val group: AuthorizedGroup) : RecipientPermissionDecision
    data class Unauthorized(val recipientName: String, val isGroup: Boolean) : RecipientPermissionDecision
    data class AmbiguousContacts(
        val query: String,
        val matches: List<AuthorizedContact>
    ) : RecipientPermissionDecision
    data class AmbiguousGroups(
        val query: String,
        val matches: List<AuthorizedGroup>
    ) : RecipientPermissionDecision
    data object MissingRecipient : RecipientPermissionDecision
}

data class WhatsAppQuickAction(
    val label: String,
    val promptText: String,
    val isPrimary: Boolean = false
)
