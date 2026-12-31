package com.lovebot.connect.assistant.control

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface ControlStorageBackend {
    fun readPayload(): String?
    fun writePayload(payload: String)
    fun clear()
}

class InMemoryControlStorage(
    initialPayload: String? = null
) : ControlStorageBackend {
    private var payload: String? = initialPayload

    override fun readPayload(): String? = payload

    override fun writePayload(payload: String) {
        this.payload = payload
    }

    override fun clear() {
        payload = null
    }
}

/**
 * Encrypts sensitive Control Manager recipient records (contact names, phone numbers,
 * authorized WhatsApp group names, and optional Business API credentials) at rest using
 * a 256-bit AES-GCM key stored in AndroidKeyStore.
 */
class AndroidKeystoreControlStorage(
    context: Context
) : ControlStorageBackend {

    private val appContext = context.applicationContext
    private val securePrefs: SharedPreferences = appContext.getSharedPreferences(
        SECURE_PREFS_NAME,
        Context.MODE_PRIVATE
    )

    @Synchronized
    override fun readPayload(): String? {
        val stored = securePrefs.getString(KEY_ENCRYPTED_PAYLOAD, null)?.trim().orEmpty()
        if (stored.isEmpty()) return null
        if (stored.startsWith(ENVELOPE_PREFIX)) {
            return decryptEnvelope(stored)
        }
        return null
    }

    @Synchronized
    override fun writePayload(payload: String) {
        val encrypted = encryptEnvelope(payload)
        if (encrypted != null) {
            securePrefs.edit()
                .putString(KEY_ENCRYPTED_PAYLOAD, encrypted)
                .apply()
        }
    }

    @Synchronized
    override fun clear() {
        securePrefs.edit().remove(KEY_ENCRYPTED_PAYLOAD).apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encryptEnvelope(plainText: String): String? {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val dataB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
            "$ENVELOPE_PREFIX$ivB64:$dataB64"
        } catch (_: Exception) {
            null
        }
    }

    private fun decryptEnvelope(envelope: String): String? {
        return try {
            val body = envelope.removePrefix(ENVELOPE_PREFIX)
            val separator = body.indexOf(':')
            if (separator <= 0) return null
            val iv = Base64.decode(body.substring(0, separator), Base64.NO_WRAP)
            val cipherBytes = Base64.decode(body.substring(separator + 1), Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_BITS, iv)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), spec)
            val plainBytes = cipher.doFinal(cipherBytes)
            String(plainBytes, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val SECURE_PREFS_NAME = "lovebot_control_manager_secure"
        private const val KEY_ENCRYPTED_PAYLOAD = "control_settings_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "lovebot_control_manager_aes_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val ENVELOPE_PREFIX = "v1:"
        private const val GCM_TAG_BITS = 128
    }
}

class ControlManagerRepository(
    private val storage: ControlStorageBackend
) {
    private val lock = Any()
    private val _settings = MutableStateFlow(loadFromStorage())
    val settings: StateFlow<ControlManagerSettings> = _settings.asStateFlow()

    fun getSettings(): ControlManagerSettings = _settings.value

    fun reloadFromStorage(): ControlManagerSettings {
        synchronized(lock) {
            val loaded = loadFromStorage()
            _settings.value = loaded
            return loaded
        }
    }

    fun setWhatsappMessagingEnabled(enabled: Boolean): ControlManagerSettings = updateAndPersist {
        it.copy(whatsappMessagingEnabled = enabled)
    }

    fun setRequireConfirmationBeforeSending(required: Boolean): ControlManagerSettings =
        updateAndPersist {
            it.copy(requireConfirmationBeforeSending = required)
        }

    fun setSendingMode(mode: WhatsAppSendingMode): ControlManagerSettings = updateAndPersist {
        it.copy(sendingMode = mode)
    }

    fun setEspAlertsEnabled(enabled: Boolean): ControlManagerSettings = updateAndPersist {
        it.copy(espAlertsEnabled = enabled)
    }

    fun setEspNotificationFilterMode(mode: EspNotificationFilterMode): ControlManagerSettings =
        updateAndPersist {
            it.copy(espNotificationFilterMode = mode)
        }

    fun setEspMissedCallAlertsEnabled(enabled: Boolean): ControlManagerSettings = updateAndPersist {
        it.copy(espMissedCallAlertsEnabled = enabled)
    }

    fun setEspWhatsappAlertsEnabled(enabled: Boolean): ControlManagerSettings = updateAndPersist {
        it.copy(espWhatsappAlertsEnabled = enabled)
    }

    fun updateBusinessApiConfig(config: WhatsAppBusinessApiConfig): ControlManagerSettings =
        updateAndPersist {
            val clean = config.copy(
                phoneNumberId = config.phoneNumberId.trim(),
                accessToken = config.accessToken.trim()
            )
            val nextMode = if (clean.isConfigured) {
                WhatsAppSendingMode.WHATSAPP_BUSINESS_CLOUD_API
            } else {
                WhatsAppSendingMode.ANDROID_WHATSAPP_HANDOFF
            }
            it.copy(
                businessApiConfig = clean,
                sendingMode = nextMode
            )
        }

    fun addAuthorizedContact(
        name: String,
        phoneNumber: String,
        enabled: Boolean = true
    ): AuthorizedContact {
        val cleanName = name.trim().ifBlank { phoneNumber.trim() }
        val cleanDisplayNumber = phoneNumber.trim()
        val normalized = normalizePhoneNumber(cleanDisplayNumber)
        var resultContact: AuthorizedContact? = null

        updateAndPersist { current ->
            val existing = current.authorizedContacts.firstOrNull { existing ->
                phoneNumbersMatch(existing.normalizedNumber, normalized)
            }
            if (existing != null) {
                val updated = existing.copy(
                    name = cleanName,
                    phoneNumber = cleanDisplayNumber,
                    normalizedNumber = normalized,
                    enabled = enabled
                )
                resultContact = updated
                current.copy(
                    authorizedContacts = current.authorizedContacts.map {
                        if (it.id == existing.id) updated else it
                    }
                )
            } else {
                val created = AuthorizedContact(
                    id = UUID.randomUUID().toString(),
                    name = cleanName,
                    phoneNumber = cleanDisplayNumber,
                    normalizedNumber = normalized,
                    enabled = enabled
                )
                resultContact = created
                current.copy(
                    authorizedContacts = current.authorizedContacts + created
                )
            }
        }
        return resultContact!!
    }

    fun setContactEnabled(contactId: String, enabled: Boolean): ControlManagerSettings =
        updateAndPersist { current ->
            current.copy(
                authorizedContacts = current.authorizedContacts.map { contact ->
                    if (contact.id == contactId) contact.copy(enabled = enabled) else contact
                }
            )
        }

    fun removeAuthorizedContact(contactId: String): ControlManagerSettings =
        updateAndPersist { current ->
            current.copy(
                authorizedContacts = current.authorizedContacts.filterNot { it.id == contactId }
            )
        }

    fun addAuthorizedGroup(
        name: String,
        enabled: Boolean = true
    ): AuthorizedGroup {
        val cleanName = normalizeGroupQuery(name).ifBlank { name.trim() }
        var resultGroup: AuthorizedGroup? = null

        updateAndPersist { current ->
            val existing = current.authorizedGroups.firstOrNull {
                normalizeName(it.name) == normalizeName(cleanName)
            }
            if (existing != null) {
                val updated = existing.copy(name = cleanName, enabled = enabled)
                resultGroup = updated
                current.copy(
                    authorizedGroups = current.authorizedGroups.map {
                        if (it.id == existing.id) updated else it
                    }
                )
            } else {
                val created = AuthorizedGroup(
                    id = UUID.randomUUID().toString(),
                    name = cleanName,
                    enabled = enabled
                )
                resultGroup = created
                current.copy(
                    authorizedGroups = current.authorizedGroups + created
                )
            }
        }
        return resultGroup!!
    }

    fun setGroupEnabled(groupId: String, enabled: Boolean): ControlManagerSettings =
        updateAndPersist { current ->
            current.copy(
                authorizedGroups = current.authorizedGroups.map { group ->
                    if (group.id == groupId) group.copy(enabled = enabled) else group
                }
            )
        }

    fun removeAuthorizedGroup(groupId: String): ControlManagerSettings =
        updateAndPersist { current ->
            current.copy(
                authorizedGroups = current.authorizedGroups.filterNot { it.id == groupId }
            )
        }

    fun evaluateRecipientPermission(
        recipientName: String?,
        phoneNumber: String?,
        isGroup: Boolean
    ): RecipientPermissionDecision {
        val current = _settings.value
        if (!current.whatsappMessagingEnabled) {
            return RecipientPermissionDecision.DisabledGlobally
        }

        val normalizedPhone = normalizePhoneNumber(phoneNumber.orEmpty())
        if (normalizedPhone.count { it.isDigit() } >= 5) {
            val numberMatches = current.authorizedContacts.filter {
                phoneNumbersMatch(it.normalizedNumber, normalizedPhone)
            }
            return when {
                numberMatches.isEmpty() -> RecipientPermissionDecision.Unauthorized(
                    recipientName = recipientName?.trim().takeUnless { it.isNullOrEmpty() }
                        ?: phoneNumber.orEmpty().trim(),
                    isGroup = false
                )
                numberMatches.size > 1 -> RecipientPermissionDecision.AmbiguousContacts(
                    query = recipientName?.trim().orEmpty().ifEmpty { phoneNumber.orEmpty() },
                    matches = numberMatches
                )
                !numberMatches.first().enabled ->
                    RecipientPermissionDecision.ContactDisabled(numberMatches.first())
                else -> RecipientPermissionDecision.AllowedContact(numberMatches.first())
            }
        }

        val rawName = recipientName?.trim().orEmpty()
        if (rawName.isEmpty()) {
            return RecipientPermissionDecision.MissingRecipient
        }

        if (isGroup) {
            return evaluateGroupByName(current, rawName)
        }

        val contactDecision = evaluateContactByName(current, rawName)
        if (contactDecision !is RecipientPermissionDecision.Unauthorized) {
            return contactDecision
        }

        // If user omitted the word "group" (e.g. "Send Good morning to Friends"), check authorized groups.
        val groupDecision = evaluateGroupByName(current, rawName)
        if (groupDecision !is RecipientPermissionDecision.Unauthorized) {
            return groupDecision
        }

        return RecipientPermissionDecision.Unauthorized(
            recipientName = rawName,
            isGroup = false
        )
    }

    private fun evaluateContactByName(
        current: ControlManagerSettings,
        rawName: String
    ): RecipientPermissionDecision {
        val queryNorm = normalizeName(rawName)
        if (queryNorm.isEmpty()) return RecipientPermissionDecision.MissingRecipient

        val exactMatches = current.authorizedContacts.filter {
            normalizeName(it.name) == queryNorm
        }
        val matches = if (exactMatches.isNotEmpty()) {
            exactMatches
        } else {
            val queryTokens = tokenizeName(queryNorm)
            if (queryTokens.isEmpty()) {
                emptyList()
            } else {
                current.authorizedContacts.filter { contact ->
                    val contactTokens = tokenizeName(normalizeName(contact.name))
                    queryTokens.all { qTok ->
                        contactTokens.any { cTok -> cTok == qTok }
                    }
                }
            }
        }

        return when {
            matches.isEmpty() -> RecipientPermissionDecision.Unauthorized(
                recipientName = rawName,
                isGroup = false
            )
            matches.size > 1 -> RecipientPermissionDecision.AmbiguousContacts(
                query = rawName,
                matches = matches
            )
            !matches.first().enabled ->
                RecipientPermissionDecision.ContactDisabled(matches.first())
            else -> RecipientPermissionDecision.AllowedContact(matches.first())
        }
    }

    private fun evaluateGroupByName(
        current: ControlManagerSettings,
        rawName: String
    ): RecipientPermissionDecision {
        val cleaned = normalizeGroupQuery(rawName)
        val queryNorm = normalizeName(cleaned)
        if (queryNorm.isEmpty()) return RecipientPermissionDecision.MissingRecipient

        val exactMatches = current.authorizedGroups.filter {
            normalizeName(normalizeGroupQuery(it.name)) == queryNorm ||
                normalizeName(it.name) == normalizeName(rawName)
        }
        val matches = if (exactMatches.isNotEmpty()) {
            exactMatches
        } else {
            val queryTokens = tokenizeName(queryNorm)
            if (queryTokens.isEmpty()) {
                emptyList()
            } else {
                current.authorizedGroups.filter { group ->
                    val groupTokens = tokenizeName(normalizeName(normalizeGroupQuery(group.name)))
                    queryTokens.all { qTok ->
                        groupTokens.any { gTok -> gTok == qTok }
                    }
                }
            }
        }

        return when {
            matches.isEmpty() -> RecipientPermissionDecision.Unauthorized(
                recipientName = cleaned.ifBlank { rawName },
                isGroup = true
            )
            matches.size > 1 -> RecipientPermissionDecision.AmbiguousGroups(
                query = cleaned.ifBlank { rawName },
                matches = matches
            )
            !matches.first().enabled ->
                RecipientPermissionDecision.GroupDisabled(matches.first())
            else -> RecipientPermissionDecision.AllowedGroup(matches.first())
        }
    }

    private fun updateAndPersist(
        transform: (ControlManagerSettings) -> ControlManagerSettings
    ): ControlManagerSettings {
        synchronized(lock) {
            val next = transform(_settings.value)
            _settings.value = next
            storage.writePayload(serializeToJson(next))
            runCatching { com.lovebot.connect.service.NashaRelayService.syncPlannerNow() }
            return next
        }
    }

    private fun loadFromStorage(): ControlManagerSettings {
        val raw = storage.readPayload()?.trim().orEmpty()
        if (raw.isEmpty()) return ControlManagerSettings()
        return parseFromJson(raw)
    }

    companion object {
        @Volatile
        private var instance: ControlManagerRepository? = null

        fun getInstance(context: Context): ControlManagerRepository {
            return instance ?: synchronized(this) {
                instance ?: ControlManagerRepository(
                    AndroidKeystoreControlStorage(context.applicationContext)
                ).also { instance = it }
            }
        }

        fun normalizePhoneNumber(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val hasPlus = trimmed.startsWith("+")
            val digits = trimmed.filter { it.isDigit() }
            if (digits.isEmpty()) return ""
            return if (hasPlus) "+$digits" else digits
        }

        fun phoneNumbersMatch(a: String, b: String): Boolean {
            val digitsA = a.filter { it.isDigit() }
            val digitsB = b.filter { it.isDigit() }
            if (digitsA.isEmpty() || digitsB.isEmpty()) return false
            if (digitsA == digitsB) return true
            if (digitsA.length >= 10 && digitsB.length >= 10) {
                return digitsA.takeLast(10) == digitsB.takeLast(10)
            }
            return false
        }

        fun normalizeName(name: String): String = name
            .trim()
            .lowercase(Locale.US)
            .replace(Regex("\\s+"), " ")

        fun normalizeGroupQuery(raw: String): String {
            var s = raw.trim()
            s = s.replace(Regex("^(?:our|the|my)\\s+", RegexOption.IGNORE_CASE), "")
            s = s.replace(
                Regex("\\s+(?:whatsapp\\s+group|group)$", RegexOption.IGNORE_CASE),
                ""
            )
            return s.trim()
        }

        fun tokenizeName(normalized: String): List<String> = normalized
            .split(Regex("[\\s._-]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        internal fun serializeToJson(settings: ControlManagerSettings): String {
            val contactsArr = JSONArray().apply {
                settings.authorizedContacts.forEach { c ->
                    put(
                        JSONObject()
                            .put("id", c.id)
                            .put("name", c.name)
                            .put("phoneNumber", c.phoneNumber)
                            .put("normalizedNumber", c.normalizedNumber)
                            .put("enabled", c.enabled)
                            .put("addedAtMillis", c.addedAtMillis)
                    )
                }
            }
            val groupsArr = JSONArray().apply {
                settings.authorizedGroups.forEach { g ->
                    put(
                        JSONObject()
                            .put("id", g.id)
                            .put("name", g.name)
                            .put("enabled", g.enabled)
                            .put("addedAtMillis", g.addedAtMillis)
                    )
                }
            }
            val apiObj = JSONObject()
                .put("enabled", settings.businessApiConfig.enabled)
                .put("phoneNumberId", settings.businessApiConfig.phoneNumberId)
                .put("accessToken", settings.businessApiConfig.accessToken)

            return JSONObject()
                .put("version", 2)
                .put("whatsappMessagingEnabled", settings.whatsappMessagingEnabled)
                .put("requireConfirmationBeforeSending", settings.requireConfirmationBeforeSending)
                .put("sendingMode", settings.sendingMode.raw)
                .put("businessApiConfig", apiObj)
                .put("authorizedContacts", contactsArr)
                .put("authorizedGroups", groupsArr)
                .put("espAlertsEnabled", settings.espAlertsEnabled)
                .put("espNotificationFilterMode", settings.espNotificationFilterMode.raw)
                .put("espMissedCallAlertsEnabled", settings.espMissedCallAlertsEnabled)
                .put("espWhatsappAlertsEnabled", settings.espWhatsappAlertsEnabled)
                .toString()
        }

        internal fun parseFromJson(raw: String): ControlManagerSettings {
            return try {
                val obj = JSONObject(raw)
                val contacts = buildList {
                    val arr = obj.optJSONArray("authorizedContacts")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val id = item.optString("id", "").trim()
                            val name = item.optString("name", "").trim()
                            val phone = item.optString("phoneNumber", "").trim()
                            if (id.isEmpty() || name.isEmpty() || phone.isEmpty()) continue
                            val norm = item.optString("normalizedNumber", "").trim()
                                .ifEmpty { normalizePhoneNumber(phone) }
                            add(
                                AuthorizedContact(
                                    id = id,
                                    name = name,
                                    phoneNumber = phone,
                                    normalizedNumber = norm,
                                    enabled = item.optBoolean("enabled", true),
                                    addedAtMillis = item.optLong("addedAtMillis", 0L)
                                )
                            )
                        }
                    }
                }
                val groups = buildList {
                    val arr = obj.optJSONArray("authorizedGroups")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val id = item.optString("id", "").trim()
                            val name = item.optString("name", "").trim()
                            if (id.isEmpty() || name.isEmpty()) continue
                            add(
                                AuthorizedGroup(
                                    id = id,
                                    name = name,
                                    enabled = item.optBoolean("enabled", true),
                                    addedAtMillis = item.optLong("addedAtMillis", 0L)
                                )
                            )
                        }
                    }
                }
                val apiObj = obj.optJSONObject("businessApiConfig")
                val apiConfig = if (apiObj != null) {
                    WhatsAppBusinessApiConfig(
                        enabled = apiObj.optBoolean("enabled", false),
                        phoneNumberId = apiObj.optString("phoneNumberId", "").trim(),
                        accessToken = apiObj.optString("accessToken", "").trim()
                    )
                } else {
                    WhatsAppBusinessApiConfig()
                }
                ControlManagerSettings(
                    whatsappMessagingEnabled = obj.optBoolean("whatsappMessagingEnabled", false),
                    requireConfirmationBeforeSending = obj.optBoolean(
                        "requireConfirmationBeforeSending",
                        false
                    ),
                    authorizedContacts = contacts,
                    authorizedGroups = groups,
                    sendingMode = WhatsAppSendingMode.fromRaw(obj.optString("sendingMode", "")),
                    businessApiConfig = apiConfig,
                    espAlertsEnabled = obj.optBoolean("espAlertsEnabled", true),
                    espNotificationFilterMode = EspNotificationFilterMode.fromRaw(
                        obj.optString("espNotificationFilterMode", "")
                    ),
                    espMissedCallAlertsEnabled = obj.optBoolean("espMissedCallAlertsEnabled", true),
                    espWhatsappAlertsEnabled = obj.optBoolean("espWhatsappAlertsEnabled", true)
                )
            } catch (_: Exception) {
                ControlManagerSettings()
            }
        }
    }
}
