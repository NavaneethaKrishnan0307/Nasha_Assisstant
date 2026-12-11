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
    val timestampMillis: Long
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
    private val _prompts = MutableStateFlow(loadFromStorage())
    val prompts: StateFlow<List<UserPromptHistoryEntry>> = _prompts.asStateFlow()

    @Synchronized
    fun getPrompts(): List<UserPromptHistoryEntry> = _prompts.value

    @Synchronized
    fun savePrompt(rawPrompt: String): UserPromptHistoryEntry? {
        val exactPrompt = rawPrompt.trim()
        if (exactPrompt.isEmpty()) return null

        val entry = UserPromptHistoryEntry(
            id = UUID.randomUUID().toString(),
            prompt = exactPrompt,
            timestampMillis = nowMillis()
        )
        // Prepend newest prompt first and remove any duplicate prompt entries
        val updated = (listOf(entry) + _prompts.value.filterNot { it.prompt == exactPrompt })
            .take(MAX_ENTRIES)
        persist(updated)
        _prompts.value = updated
        return entry
    }

    @Synchronized
    fun deletePrompt(id: String) {
        val updated = _prompts.value.filterNot { it.id == id }
        persist(updated)
        _prompts.value = updated
    }

    @Synchronized
    fun clearAll() {
        persist(emptyList())
        _prompts.value = emptyList()
    }

    private fun loadFromStorage(): List<UserPromptHistoryEntry> {
        val raw = storage.readRaw()
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            val seenPrompts = HashSet<String>()
            val parsed = ArrayList<UserPromptHistoryEntry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val prompt = obj.optString("prompt", "").trim()
                if (prompt.isEmpty() || !seenPrompts.add(prompt)) continue
                val id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
                val ts = obj.optLong("timestampMillis", 0L)
                parsed.add(
                    UserPromptHistoryEntry(
                        id = id,
                        prompt = prompt,
                        timestampMillis = ts
                    )
                )
            }
            parsed.take(MAX_ENTRIES)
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
