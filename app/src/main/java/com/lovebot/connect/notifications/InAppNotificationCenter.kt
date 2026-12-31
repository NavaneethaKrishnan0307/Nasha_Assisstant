package com.lovebot.connect.notifications

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class InAppNotificationItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val message: String,
    val source: String = "Nasha",
    val timestampMs: Long = System.currentTimeMillis(),
    val read: Boolean = false
) {
    fun formattedTime(): String =
        SimpleDateFormat("dd MMM, h:mm a", Locale.US).format(Date(timestampMs))

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("message", message)
        .put("source", source)
        .put("timestampMs", timestampMs)
        .put("read", read)

    companion object {
        fun fromJson(j: JSONObject): InAppNotificationItem? {
            val title = j.optString("title").trim()
            if (title.isEmpty()) return null
            return InAppNotificationItem(
                id = j.optString("id", UUID.randomUUID().toString()),
                title = title,
                message = j.optString("message", ""),
                source = j.optString("source", "Nasha"),
                timestampMs = j.optLong("timestampMs", System.currentTimeMillis()),
                read = j.optBoolean("read", false)
            )
        }
    }
}

/**
 * In-app notification inbox shown when tapping the bell icon at the top of the app
 * (next to the dark/light mode toggle).
 */
object InAppNotificationCenter {
    private const val PREFS_NAME = "lovebot_inapp_notifications_v1"
    private const val KEY_ITEMS = "items_json"
    private const val MAX_ITEMS = 50

    private val lock = Any()
    private val _items = MutableStateFlow<List<InAppNotificationItem>>(emptyList())
    val items: StateFlow<List<InAppNotificationItem>> = _items.asStateFlow()

    private val _unreadCount = MutableStateFlow(0)
    val unreadCount: StateFlow<Int> = _unreadCount.asStateFlow()

    @Volatile
    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val raw = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ITEMS, null)
            val list = if (!raw.isNullOrBlank()) {
                runCatching {
                    val arr = JSONArray(raw)
                    buildList {
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { InAppNotificationItem.fromJson(it)?.let(::add) }
                        }
                    }
                }.getOrDefault(emptyList())
            } else emptyList()
            _items.value = list
            _unreadCount.value = list.count { !it.read }
            loaded = true
        }
    }

    fun post(
        context: Context,
        title: String,
        message: String,
        source: String = "LoveBot",
        alsoSystemNotification: Boolean = true,
        urgent: Boolean = false
    ) {
        ensureLoaded(context)
        val item = InAppNotificationItem(
            title = title.trim(),
            message = message.trim(),
            source = source
        )
        synchronized(lock) {
            val next = (listOf(item) + _items.value).take(MAX_ITEMS)
            persist(context, next)
        }
        if (alsoSystemNotification) {
            LoveBotNotificationManager.showNotification(
                context = context.applicationContext,
                title = title,
                body = message,
                category = NotificationCategory.GENERAL,
                urgent = urgent
            )
        }
    }

    fun markAllRead(context: Context) {
        ensureLoaded(context)
        synchronized(lock) {
            val next = _items.value.map { if (it.read) it else it.copy(read = true) }
            persist(context, next)
        }
    }

    fun clearAll(context: Context) {
        ensureLoaded(context)
        synchronized(lock) {
            persist(context, emptyList())
        }
    }

    private fun persist(context: Context, list: List<InAppNotificationItem>) {
        _items.value = list
        _unreadCount.value = list.count { !it.read }
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, arr.toString())
            .apply()
    }
}
