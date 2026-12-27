package com.lovebot.connect.assistant.memory

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class UserPromptHistoryEntry(
    val id: String,
    val prompt: String,
    val timestampMillis: Long,
    val reply: String = "",
    val source: String = "phone",
    val updatedAtMillis: Long = timestampMillis,
    val deleted: Boolean = false
)

interface PromptHistoryStorage {
    fun readRaw(): String?
    fun writeRaw(raw: String)
}

class InMemoryPromptHistoryStorage(
    initialRaw: String? = null
) : PromptHistoryStorage {
    @Volatile
    private var payload: String? = initialRaw

    override fun readRaw(): String? = payload

    override fun writeRaw(raw: String) {
        payload = raw
    }
}

class SharedPreferencesPromptHistoryStorage(
    private val prefs: SharedPreferences
) : PromptHistoryStorage {
    override fun readRaw(): String? = prefs.getString(KEY_USER_PROMPTS_JSON, null)

    override fun writeRaw(raw: String) {
        prefs.edit().putString(KEY_USER_PROMPTS_JSON, raw).apply()
    }

    companion object {
        const val KEY_USER_PROMPTS_JSON = "user_prompts_json"
    }
}

class ChatPromptHistoryStore(
    private val storage: PromptHistoryStorage = InMemoryPromptHistoryStorage(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val allEntries = loadFromStorage().toMutableList()
    private val _prompts = MutableStateFlow(visibleEntries(allEntries))
    val prompts: StateFlow<List<UserPromptHistoryEntry>> = _prompts.asStateFlow()

    @Volatile
    var onLocalChange: ((action: String, entry: UserPromptHistoryEntry?) -> Unit)? = null

    @Synchronized
    fun getPrompts(): List<UserPromptHistoryEntry> = _prompts.value

    @Synchronized
    fun getAllForSync(limit: Int = 50): List<UserPromptHistoryEntry> =
        allEntries.take(limit).toList()

    @Synchronized
    fun savePrompt(rawPrompt: String): UserPromptHistoryEntry? =
        saveTurn(rawPrompt = rawPrompt, rawReply = "", source = "phone")

    @Synchronized
    fun saveTurn(
        rawPrompt: String,
        rawReply: String,
        source: String = "phone",
        id: String = UUID.randomUUID().toString(),
        timestampMillis: Long = nowMillis(),
        notifyRemote: Boolean = true
    ): UserPromptHistoryEntry? {
        val exactPrompt = rawPrompt.trim()
        if (exactPrompt.isEmpty()) return null
        val cleanReply = rawReply.trim().take(1000)
        val ts = if (timestampMillis > 0L) timestampMillis else nowMillis()

        val entry = UserPromptHistoryEntry(
            id = id.ifBlank { UUID.randomUUID().toString() },
            prompt = exactPrompt,
            timestampMillis = ts,
            reply = cleanReply,
            source = source.ifBlank { "phone" },
            updatedAtMillis = ts,
            deleted = false
        )
        // Prepend newest entry first and deduplicate by same id or identical active prompt
        val filtered = allEntries.filterNot {
            it.id == entry.id || (!it.deleted && it.prompt == exactPrompt && it.reply == cleanReply)
        }
        allEntries.clear()
        allEntries.add(entry)
        allEntries.addAll(filtered.take(MAX_ENTRIES - 1))
        persist(allEntries)
        _prompts.value = visibleEntries(allEntries)
        if (notifyRemote) {
            onLocalChange?.invoke("append", entry)
        }
        return entry
    }

    @Synchronized
    fun attachReplyToLatestPrompt(rawPrompt: String, rawReply: String) {
        val prompt = rawPrompt.trim()
        val reply = rawReply.trim().take(1000)
        if (prompt.isEmpty() || reply.isEmpty()) return
        val idx = allEntries.indexOfFirst { !it.deleted && it.prompt == prompt }
        if (idx >= 0) {
            val updated = allEntries[idx].copy(
                reply = reply,
                updatedAtMillis = nowMillis()
            )
            allEntries[idx] = updated
            persist(allEntries)
            _prompts.value = visibleEntries(allEntries)
            onLocalChange?.invoke("append", updated)
        }
    }

    @Synchronized
    fun deletePrompt(id: String, notifyRemote: Boolean = true) {
        val idx = allEntries.indexOfFirst { it.id == id }
        val tombstone = if (idx >= 0) {
            val next = allEntries[idx].copy(deleted = true, updatedAtMillis = nowMillis())
            allEntries[idx] = next
            next
        } else {
            null
        }
        persist(allEntries)
        _prompts.value = visibleEntries(allEntries)
        if (notifyRemote && tombstone != null) {
            onLocalChange?.invoke("delete", tombstone)
        }
    }

    @Synchronized
    fun clearAll(notifyRemote: Boolean = true) {
        allEntries.clear()
        persist(allEntries)
        _prompts.value = emptyList()
        if (notifyRemote) {
            onLocalChange?.invoke("clear", null)
        }
    }

    @Synchronized
    fun mergeRemoteEntries(remoteEntries: List<UserPromptHistoryEntry>): Int {
        if (remoteEntries.isEmpty()) return 0
        val byId = allEntries.associateBy { it.id }.toMutableMap()
        var applied = 0
        for (remote in remoteEntries) {
            val existing = byId[remote.id]
            if (existing == null || remote.updatedAtMillis >= existing.updatedAtMillis) {
                byId[remote.id] = remote
                applied++
            }
        }
        if (applied > 0) {
            allEntries.clear()
            allEntries.addAll(
                byId.values
                    .sortedByDescending { it.timestampMillis }
                    .take(MAX_ENTRIES)
            )
            persist(allEntries)
            _prompts.value = visibleEntries(allEntries)
        }
        return applied
    }

    private fun visibleEntries(entries: List<UserPromptHistoryEntry>): List<UserPromptHistoryEntry> =
        entries.filterNot { it.deleted }.sortedByDescending { it.timestampMillis }

    private fun loadFromStorage(): List<UserPromptHistoryEntry> {
        val raw = storage.readRaw()
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            val seenIds = HashSet<String>()
            val parsed = ArrayList<UserPromptHistoryEntry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val deleted = obj.optBoolean("deleted", false)
                val prompt = obj.optString("prompt", "").trim()
                if (prompt.isEmpty() && !deleted) continue
                val id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
                if (!seenIds.add(id)) continue
                val ts = obj.optLong("timestampMillis", 0L)
                parsed.add(
                    UserPromptHistoryEntry(
                        id = id,
                        prompt = prompt,
                        timestampMillis = ts,
                        reply = obj.optString("reply", "").trim(),
                        source = obj.optString("source", "phone").ifBlank { "phone" },
                        updatedAtMillis = obj.optLong("updatedAtMillis", ts),
                        deleted = deleted
                    )
                )
            }
            parsed.sortedByDescending { it.timestampMillis }.take(MAX_ENTRIES)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun persist(entries: List<UserPromptHistoryEntry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            val obj = JSONObject()
            obj.put("id", entry.id)
            obj.put("prompt", entry.prompt)
            obj.put("timestampMillis", entry.timestampMillis)
            if (entry.reply.isNotEmpty()) obj.put("reply", entry.reply)
            obj.put("source", entry.source)
            obj.put("updatedAtMillis", entry.updatedAtMillis)
            if (entry.deleted) obj.put("deleted", true)
            array.put(obj)
        }
        storage.writeRaw(array.toString())
    }

    companion object {
        const val PREFS_NAME = "lovebot_chat_prompt_history"
        const val MAX_ENTRIES = 500

        @Volatile
        private var instance: ChatPromptHistoryStore? = null

        fun getInstance(context: Context): ChatPromptHistoryStore {
            return instance ?: synchronized(this) {
                instance ?: ChatPromptHistoryStore(
                    storage = SharedPreferencesPromptHistoryStorage(
                        context.applicationContext.getSharedPreferences(
                            PREFS_NAME,
                            Context.MODE_PRIVATE
                        )
                    )
                ).also { instance = it }
            }
        }

        fun formatPromptTimestamp(
            timestampMillis: Long,
            locale: Locale = Locale.getDefault()
        ): String {
            if (timestampMillis <= 0L) return ""
            val formatter = SimpleDateFormat("MMM d, yyyy · h:mm a", locale)
            return formatter.format(Date(timestampMillis))
        }
    }
}
