package com.lovebot.connect.assistant.control

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

interface DeviceContactLookup {
    fun hasContactsPermission(): Boolean
    fun findContactsByName(query: String): List<DeviceContactMatch>
    fun readContactFromPickedUri(uri: Uri): DeviceContactMatch?
}

object EmptyDeviceContactLookup : DeviceContactLookup {
    override fun hasContactsPermission(): Boolean = true
    override fun findContactsByName(query: String): List<DeviceContactMatch> = emptyList()
    override fun readContactFromPickedUri(uri: Uri): DeviceContactMatch? = null
}

class AndroidDeviceContactLookup(
    private val context: Context
) : DeviceContactLookup {

    override fun hasContactsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
    }

    override fun findContactsByName(query: String): List<DeviceContactMatch> {
        if (!hasContactsPermission()) return emptyList()
        val cleanQuery = ControlManagerRepository.normalizeName(query)
        if (cleanQuery.isEmpty()) return emptyList()
        val queryTokens = ControlManagerRepository.tokenizeName(cleanQuery)

        val candidates = mutableListOf<DeviceContactMatch>()
        val seenKeys = mutableSetOf<String>()

        try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
            val selectionArgs = arrayOf("%${query.trim()}%")
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val displayName = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim().orEmpty() else ""
                    val rawNumber = if (numberIdx >= 0) cursor.getString(numberIdx)?.trim().orEmpty() else ""
                    val normalized = ControlManagerRepository.normalizePhoneNumber(rawNumber)
                    if (displayName.isEmpty() || normalized.count { it.isDigit() } < 3) continue

                    val normName = ControlManagerRepository.normalizeName(displayName)
                    val contactTokens = ControlManagerRepository.tokenizeName(normName)
                    val matchesExactOrToken = normName == cleanQuery ||
                        (queryTokens.isNotEmpty() && queryTokens.all { qt -> contactTokens.any { ct -> ct == qt } })
                    if (!matchesExactOrToken) continue

                    val dedupKey = "$normName|$normalized"
                    if (seenKeys.add(dedupKey)) {
                        candidates.add(
                            DeviceContactMatch(
                                name = displayName,
                                phoneNumber = rawNumber,
                                normalizedNumber = normalized
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }

        // Put exact name matches first
        return candidates.sortedByDescending {
            ControlManagerRepository.normalizeName(it.name) == cleanQuery
        }
    }

    override fun readContactFromPickedUri(uri: Uri): DeviceContactMatch? {
        try {
            // Works directly for CommonDataKinds.Phone pick URI
            context.contentResolver.query(
                uri,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim().orEmpty() else ""
                    val number = if (numIdx >= 0) cursor.getString(numIdx)?.trim().orEmpty() else ""
                    val normalized = ControlManagerRepository.normalizePhoneNumber(number)
                    if (name.isNotEmpty() && normalized.count { it.isDigit() } >= 3) {
                        return DeviceContactMatch(
                            name = name,
                            phoneNumber = number,
                            normalizedNumber = normalized
                        )
                    }
                }
            }

            // Fallback when URI points to ContactsContract.Contacts
            if (!hasContactsPermission()) return null
            context.contentResolver.query(
                uri,
                arrayOf(
                    ContactsContract.Contacts._ID,
                    ContactsContract.Contacts.DISPLAY_NAME
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idIdx = cursor.getColumnIndex(ContactsContract.Contacts._ID)
                    val nameIdx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                    val contactId = if (idIdx >= 0) cursor.getString(idIdx) else null
                    val displayName = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim().orEmpty() else ""
                    if (!contactId.isNullOrEmpty()) {
                        context.contentResolver.query(
                            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                            arrayOf(contactId),
                            null
                        )?.use { phoneCursor ->
                            if (phoneCursor.moveToFirst()) {
                                val pIdx = phoneCursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                                val number = if (pIdx >= 0) phoneCursor.getString(pIdx)?.trim().orEmpty() else ""
                                val normalized = ControlManagerRepository.normalizePhoneNumber(number)
                                if (normalized.count { it.isDigit() } >= 3) {
                                    return DeviceContactMatch(
                                        name = displayName.ifEmpty { number },
                                        phoneNumber = number,
                                        normalizedNumber = normalized
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return null
        }
        return null
    }
}

sealed interface WhatsAppSendResult {
    val userMessage: String

    /**
     * Standard Android WhatsApp integration: WhatsApp was opened with a prefilled message.
     * The user must tap Send inside WhatsApp to complete delivery.
     */
    data class OpenedInWhatsApp(
        val recipientLabel: String,
        val isGroup: Boolean,
        val messageText: String
    ) : WhatsAppSendResult {
        override val userMessage: String
            get() = if (isGroup) {
                "I opened WhatsApp with your message for the $recipientLabel group: \"$messageText\". Please select $recipientLabel and tap Send in WhatsApp."
            } else {
                "I opened WhatsApp with your message for $recipientLabel: \"$messageText\". Please tap Send in WhatsApp to finish sending."
            }
    }

    /**
     * Genuine automated sending via official WhatsApp Business Cloud API with verified message ID.
     */
    data class SentAutomatically(
        val recipientLabel: String,
        val messageId: String,
        val messageText: String
    ) : WhatsAppSendResult {
        override val userMessage: String
            get() = "Your WhatsApp message to $recipientLabel has been sent: \"$messageText\"."
    }

    data class Failed(
        val reason: String
    ) : WhatsAppSendResult {
        override val userMessage: String get() = reason
    }
}

interface WhatsAppMessageSender {
    fun sendToContact(
        contact: AuthorizedContact,
        messageText: String,
        settings: ControlManagerSettings
    ): WhatsAppSendResult

    fun sendToGroup(
        group: AuthorizedGroup,
        messageText: String,
        settings: ControlManagerSettings
    ): WhatsAppSendResult
}

object NoOpWhatsAppMessageSender : WhatsAppMessageSender {
    override fun sendToContact(
        contact: AuthorizedContact,
        messageText: String,
        settings: ControlManagerSettings
    ): WhatsAppSendResult = WhatsAppSendResult.OpenedInWhatsApp(
        recipientLabel = contact.name,
        isGroup = false,
        messageText = messageText
    )

    override fun sendToGroup(
        group: AuthorizedGroup,
        messageText: String,
        settings: ControlManagerSettings
    ): WhatsAppSendResult = WhatsAppSendResult.OpenedInWhatsApp(
        recipientLabel = group.name,
        isGroup = true,
        messageText = messageText
    )
}

class AndroidWhatsAppMessageSender(
    private val context: Context,
    private val cloudApiClient: WhatsAppCloudApiClient = WhatsAppCloudApiClient()
) : WhatsAppMessageSender {

    override fun sendToContact(
        contact: AuthorizedContact,
        messageText: String,
        settings: ControlManagerSettings
    ): WhatsAppSendResult {
        if (!settings.whatsappMessagingEnabled || !contact.enabled) {
            return WhatsAppSendResult.Failed(
                "${contact.name} is not permitted to receive WhatsApp messages right now."
            )
        }
        val digits = contact.normalizedNumber.filter { it.isDigit() }
        if (digits.isEmpty()) {
            return WhatsAppSendResult.Failed(
                "No valid phone number is saved for ${contact.name}."
            )
        }

        if (settings.activeIntegrationUsesCloudApi) {
            return cloudApiClient.sendTextMessage(
                recipientName = contact.name,
                recipientDigits = digits,
                messageText = messageText,
                config = settings.businessApiConfig
            )
        }

        return openWhatsAppChatIntent(
            contactName = contact.name,
            digits = digits,
            messageText = messageText
        )
    }

    override fun sendToGroup(
        group: AuthorizedGroup,
        messageText: String,
        settings: ControlManagerSettings
    ): WhatsAppSendResult {
        if (!settings.whatsappMessagingEnabled || !group.enabled) {
            return WhatsAppSendResult.Failed(
                "${group.name} group is not permitted to receive WhatsApp messages right now."
            )
        }

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, messageText)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        for (pkg in WHATSAPP_PACKAGES) {
            val pkgIntent = Intent(shareIntent).setPackage(pkg)
            if (pkgIntent.resolveActivity(context.packageManager) != null) {
                return try {
                    context.startActivity(pkgIntent)
                    WhatsAppSendResult.OpenedInWhatsApp(
                        recipientLabel = group.name,
                        isGroup = true,
                        messageText = messageText
                    )
                } catch (_: ActivityNotFoundException) {
                    WhatsAppSendResult.Failed("WhatsApp is not installed on this device.")
                } catch (e: Exception) {
                    WhatsAppSendResult.Failed(
                        e.message ?: "Unable to open WhatsApp for the ${group.name} group."
                    )
                }
            }
        }

        return WhatsAppSendResult.Failed("WhatsApp is not installed on this device.")
    }

    private fun openWhatsAppChatIntent(
        contactName: String,
        digits: String,
        messageText: String
    ): WhatsAppSendResult {
        val encodedText = Uri.encode(messageText)
        val waUrl = "https://api.whatsapp.com/send?phone=$digits" +
            if (messageText.isNotEmpty()) "&text=$encodedText" else ""

        for (pkg in WHATSAPP_PACKAGES) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(waUrl)).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (intent.resolveActivity(context.packageManager) != null) {
                return try {
                    context.startActivity(intent)
                    WhatsAppSendResult.OpenedInWhatsApp(
                        recipientLabel = contactName,
                        isGroup = false,
                        messageText = messageText
                    )
                } catch (_: ActivityNotFoundException) {
                    WhatsAppSendResult.Failed("WhatsApp is not installed on this device.")
                } catch (e: Exception) {
                    WhatsAppSendResult.Failed(e.message ?: "Unable to open WhatsApp.")
                }
            }
        }

        return WhatsAppSendResult.Failed("WhatsApp is not installed on this device.")
    }

    companion object {
        private val WHATSAPP_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")
    }
}

class WhatsAppCloudApiClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val graphApiBaseUrl: String = DEFAULT_GRAPH_API_BASE_URL
) {
    fun sendTextMessage(
        recipientName: String,
        recipientDigits: String,
        messageText: String,
        config: WhatsAppBusinessApiConfig
    ): WhatsAppSendResult {
        val phoneNumberId = config.phoneNumberId.trim()
        val token = config.accessToken.trim()
        if (!config.enabled || phoneNumberId.isEmpty() || token.isEmpty()) {
            return WhatsAppSendResult.Failed(
                "WhatsApp Business Cloud API credentials are incomplete in Control Manager."
            )
        }

        val url = "${graphApiBaseUrl.trimEnd('/')}/$phoneNumberId/messages"
        val payload = JSONObject()
            .put("messaging_product", "whatsapp")
            .put("recipient_type", "individual")
            .put("to", recipientDigits)
            .put("type", "text")
            .put(
                "text",
                JSONObject()
                    .put("preview_url", false)
                    .put("body", messageText)
            )

        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = parseGraphApiError(rawBody)
                        ?: "WhatsApp Business API rejected the message (HTTP ${response.code})."
                    return WhatsAppSendResult.Failed(apiError)
                }
                val json = JSONObject(rawBody)
                val messages = json.optJSONArray("messages")
                val messageId = messages?.optJSONObject(0)?.optString("id", "")?.trim().orEmpty()
                if (messageId.isEmpty()) {
                    WhatsAppSendResult.Failed(
                        "WhatsApp Business API did not confirm delivery with a message ID."
                    )
                } else {
                    WhatsAppSendResult.SentAutomatically(
                        recipientLabel = recipientName,
                        messageId = messageId,
                        messageText = messageText
                    )
                }
            }
        } catch (e: Exception) {
            WhatsAppSendResult.Failed(
                "Unable to reach WhatsApp Business API: ${e.message ?: "network error"}."
            )
        }
    }

    private fun parseGraphApiError(rawBody: String): String? {
        if (rawBody.isBlank()) return null
        return try {
            val root = JSONObject(rawBody)
            root.optJSONObject("error")?.optString("message", "")?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val DEFAULT_GRAPH_API_BASE_URL = "https://graph.facebook.com/v21.0"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
