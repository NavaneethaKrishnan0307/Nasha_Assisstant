package com.lovebot.connect.assistant.memory

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

interface UserMemoryStore {
    fun ingestUserMessage(text: String)
    fun getMemorySummary(): String
    fun clearAll()
}

open class InMemoryUserMemoryStore : UserMemoryStore {
    private val facts = linkedMapOf<String, String>()
    private val likes = linkedSetOf<String>()
    private val notes = linkedSetOf<String>()

    @Synchronized
    override fun ingestUserMessage(text: String) {
        val normalized = text.trim().replace(Regex("\\s+"), " ")
        if (normalized.isEmpty()) return

        val lower = normalized.lowercase()
        if (Regex("\\b(?:forget|clear|erase|delete)\\s+(?:everything|all)\\s+(?:about\\s+me|my\\s+(?:memory|details|info))\\b").containsMatchIn(lower)) {
            clearAll()
            return
        }

        // Skip pure recall questions so we don't overwrite stored values with question fragments.
        val isPureQuestion = normalized.endsWith("?") &&
            !Regex("\\b(?:remember|my name is|i live in|my birthday is|favourite colou?r|favorite colou?r|change my|update my|i like|i enjoy)\\b").containsMatchIn(lower)
        if (isPureQuestion) return

        var extractedStructured = false

        // Name: "My name is Alex."
        Regex("\\bmy\\s+name\\s+is\\s+([a-zA-Z][a-zA-Z .'-]{0,35}?)(?=[.,;!?]|\\s+(?:and|i\\s+live|my\\s+)|$)", RegexOption.IGNORE_CASE)
            .find(normalized)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                facts["Name"] = it
                extractedStructured = true
            }

        // Location: "I live in Chennai." / "I am from Chennai."
        Regex("\\b(?:i\\s+live\\s+in|i(?:'m|\\s+am)\\s+from|i\\s+stay\\s+in)\\s+([a-zA-Z][a-zA-Z .'-]{1,40}?)(?=[.,;!?]|\\s+(?:and|my\\s+)|$)", RegexOption.IGNORE_CASE)
            .find(normalized)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                facts["Location"] = it
                extractedStructured = true
            }

        // Favourite colour update: "Change my favourite colour from blue to black."
        val colorUpdate = Regex(
            "\\b(?:change|update|switch|set)\\s+my\\s+favou?rite\\s+colou?r\\s+(?:from\\s+[a-zA-Z-]+\\s+)?to\\s+([a-zA-Z][a-zA-Z -]{1,25}?)(?=[.,;!?]|\\s+what\\b|$)",
            RegexOption.IGNORE_CASE
        ).find(normalized)?.groupValues?.getOrNull(1)?.trim()

        if (!colorUpdate.isNullOrEmpty()) {
            facts["Favourite colour"] = colorUpdate
            extractedStructured = true
        } else {
            Regex(
                "\\bmy\\s+favou?rite\\s+colou?r\\s+is\\s+([a-zA-Z][a-zA-Z -]{1,25}?)(?=[.,;!?]|\\s+(?:and|my\\s+)|$)",
                RegexOption.IGNORE_CASE
            ).find(normalized)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                facts["Favourite colour"] = it
                extractedStructured = true
            }
        }

        // User birthday: "My birthday is January 15."
        Regex(
            "\\bmy\\s+birthday\\s+is\\s+(?:on\\s+)?([a-zA-Z0-9 ,/-]{3,35}?)(?=[.,;!?]|\\s+(?:remember|and\\s+)|$)",
            RegexOption.IGNORE_CASE
        ).find(normalized)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            facts["Birthday"] = it
            extractedStructured = true
        }

        // Partner / friend birthday: "My girlfriend's birthday is December 15."
        Regex(
            "\\bmy\\s+(girlfriend|boyfriend|wife|husband|partner|best\\s+friend|friend)(?:'s|s')?\\s+birthday\\s+is\\s+(?:on\\s+)?([a-zA-Z0-9 ,/-]{3,35}?)(?=[.,;!?]|\\s+(?:remember|and\\s+)|$)",
            RegexOption.IGNORE_CASE
        ).find(normalized)?.let { match ->
            val relation = match.groupValues[1].trim().replaceFirstChar { it.uppercase() }
            val dateVal = match.groupValues[2].trim()
            if (dateVal.isNotEmpty()) {
                facts["$relation's birthday"] = dateVal
                extractedStructured = true
            }
        }

        // Likes / interests: "I like cricket, Java programming and listening to music."
        Regex(
            "\\b(?:i\\s+like|i\\s+enjoy|my\\s+hobbies\\s+(?:are|include))\\s+([^.!?]+?)(?=[.!?]|\\s+which\\s+|\\s+what\\s+|$)",
            RegexOption.IGNORE_CASE
        ).find(normalized)?.groupValues?.getOrNull(1)?.trim()?.let { rawList ->
            val items = rawList
                .split(Regex("\\s*,\\s*|\\s+and\\s+", RegexOption.IGNORE_CASE))
                .map { it.trim() }
                .filter { it.length in 2..50 }
            if (items.isNotEmpty()) {
                likes.addAll(items)
                extractedStructured = true
            }
        }

        // Explicit fallback "Remember that ..." note when no structured slot captured it
        if (!extractedStructured) {
            Regex("\\bremember\\s+(?:that\\s+)?([^.!?]{4,120})", RegexOption.IGNORE_CASE)
                .find(normalized)?.groupValues?.getOrNull(1)?.trim()?.let { note ->
                    if (!note.equals("these details", ignoreCase = true) &&
                        !note.equals("that", ignoreCase = true)
                    ) {
                        notes.add(note)
                    }
                }
        }

        onMutated()
    }

    @Synchronized
    override fun getMemorySummary(): String {
        val parts = mutableListOf<String>()
        facts.forEach { (k, v) -> parts.add("$k: $v") }
        if (likes.isNotEmpty()) {
            parts.add("Likes: ${likes.joinToString(", ")}")
        }
        if (notes.isNotEmpty()) {
            parts.add("Notes: ${notes.toList().takeLast(5).joinToString("; ")}")
        }
        return parts.joinToString("; ")
    }

    @Synchronized
    override fun clearAll() {
        facts.clear()
        likes.clear()
        notes.clear()
        onMutated()
    }

    protected open fun onMutated() = Unit

    @Synchronized
    protected fun exportJson(): String {
        val root = JSONObject()
        val factsJson = JSONObject()
        facts.forEach { (k, v) -> factsJson.put(k, v) }
        root.put("facts", factsJson)
        root.put("likes", JSONArray(likes.toList()))
        root.put("notes", JSONArray(notes.toList()))
        return root.toString()
    }

    @Synchronized
    protected fun importJson(raw: String?) {
        if (raw.isNullOrBlank()) return
        try {
            val root = JSONObject(raw)
            facts.clear()
            likes.clear()
            notes.clear()

            root.optJSONObject("facts")?.let { factsObj ->
                val keys = factsObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = factsObj.optString(key, "").trim()
                    if (value.isNotEmpty()) facts[key] = value
                }
            }
            root.optJSONArray("likes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i, "").trim()
                    if (item.isNotEmpty()) likes.add(item)
                }
            }
            root.optJSONArray("notes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i, "").trim()
                    if (item.isNotEmpty()) notes.add(item)
                }
            }
        } catch (_: Exception) {
            // Ignore corrupted stored state
        }
    }
}

class SharedPreferencesUserMemoryStore(
    private val prefs: SharedPreferences
) : InMemoryUserMemoryStore() {

    init {
        importJson(prefs.getString(KEY_USER_MEMORY_JSON, null))
    }

    override fun onMutated() {
        prefs.edit().putString(KEY_USER_MEMORY_JSON, exportJson()).apply()
    }

    companion object {
        const val PREFS_NAME = "lovebot_long_term_memory"
        private const val KEY_USER_MEMORY_JSON = "user_memory_json"
    }
}
