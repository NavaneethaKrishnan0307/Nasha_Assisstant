package com.lovebot.connect.reminders

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.util.UUID

interface ReminderStorageBackend {
    fun readRaw(): String?
    fun writeRaw(raw: String)
}

class InMemoryReminderStorage(initial: String? = null) : ReminderStorageBackend {
    @Volatile
    private var raw: String? = initial
    override fun readRaw(): String? = raw
    override fun writeRaw(raw: String) { this.raw = raw }
}

class SharedPrefsReminderStorage(
    private val prefs: SharedPreferences
) : ReminderStorageBackend {
    override fun readRaw(): String? = prefs.getString(KEY_REMINDERS_JSON, null)
    override fun writeRaw(raw: String) {
        prefs.edit().putString(KEY_REMINDERS_JSON, raw).apply()
    }
    companion object {
        const val KEY_REMINDERS_JSON = "reminders_json_v1"
    }
}

/**
 * Persistent, conflict-safe reminder store shared between:
 *  - ReminderAlarmScreen UI
 *  - DeviceActionExecutor (voice-created reminders)
 *  - ReminderScheduler / AlarmManager
 *  - NashaRelayService (bidirectional ESP32-S3 sync)
 */
class ReminderRepository(
    private val storage: ReminderStorageBackend = InMemoryReminderStorage(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val onScheduleChanged: ((ReminderItem, Boolean) -> Unit)? = null
) {
    private val lock = Any()
    private val allItems = loadAll().toMutableList()
    private val _reminders = MutableStateFlow(visibleSnapshot(allItems))
    val reminders: StateFlow<List<ReminderItem>> = _reminders.asStateFlow()

    init {
        markOverdueCompleted()
    }

    @Volatile
    var onLocalChange: ((action: String, item: ReminderItem) -> Unit)? = null

    fun getAllVisible(): List<ReminderItem> = _reminders.value

    fun getAllForSync(): List<ReminderItem> = synchronized(lock) {
        allItems.toList()
    }

    fun getById(id: String): ReminderItem? = synchronized(lock) {
        allItems.firstOrNull { it.id == id && !it.deleted }
    }

    fun addReminder(
        title: String,
        date: String,
        time: String,
        repeatRule: String = "none",
        source: String = "phone",
        triggerAtEpochMs: Long = computeTriggerAtEpochMs(date, time)
    ): ReminderItem {
        val item = ReminderItem(
            id = UUID.randomUUID().toString(),
            title = title.trim(),
            date = date.trim().ifBlank { formatTodayDate(nowMillis()) },
            time = time.trim().ifBlank { "09:00 AM" },
            triggerAtEpochMs = triggerAtEpochMs,
            completed = false,
            repeatRule = repeatRule,
            updatedAtMs = nowMillis(),
            deleted = false,
            source = source,
            syncedToBot = false
        )
        upsertInternal(item, notifyRemote = true, action = "upsert")
        return item
    }

    fun markOverdueCompleted(nowMs: Long = nowMillis()): Int {
        val expired = synchronized(lock) {
            val changedList = mutableListOf<ReminderItem>()
            for (i in allItems.indices) {
                val item = allItems[i]
                if (!item.deleted && !item.completed && item.triggerAtEpochMs > 0L && nowMs >= item.triggerAtEpochMs) {
                    val next = item.copy(
                        completed = true,
                        updatedAtMs = nowMs,
                        syncedToBot = false
                    )
                    allItems[i] = next
                    changedList.add(next)
                }
            }
            if (changedList.isNotEmpty()) {
                persistAndEmit()
            }
            changedList
        }
        expired.forEach { updated ->
            onScheduleChanged?.invoke(updated, false)
            onLocalChange?.invoke("complete", updated)
        }
        return expired.size
    }

    fun setCompleted(id: String, completed: Boolean): ReminderItem? {
        val updated = synchronized(lock) {
            val idx = allItems.indexOfFirst { it.id == id && !it.deleted }
            if (idx < 0) return null
            val next = allItems[idx].copy(
                completed = completed,
                updatedAtMs = nowMillis(),
                syncedToBot = false
            )
            allItems[idx] = next
            persistAndEmit()
            next
        }
        onScheduleChanged?.invoke(updated, !updated.completed)
        onLocalChange?.invoke("complete", updated)
        return updated
    }

    fun snoozeReminder(id: String, minutes: Int = 5): ReminderItem? {
        val updated = synchronized(lock) {
            val idx = allItems.indexOfFirst { it.id == id && !it.deleted }
            if (idx < 0) return null
            val nextTrigger = nowMillis() + minutes * 60_000L
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = nextTrigger }
            val next = allItems[idx].copy(
                triggerAtEpochMs = nextTrigger,
                date = formatTodayDate(nextTrigger),
                time = formatDisplayTime(cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE)),
                completed = false,
                updatedAtMs = nowMillis(),
                syncedToBot = false
            )
            allItems[idx] = next
            persistAndEmit()
            next
        }
        onScheduleChanged?.invoke(updated, true)
        onLocalChange?.invoke("upsert", updated)
        return updated
    }

    fun deleteReminder(id: String): ReminderItem? {
        val tombstone = synchronized(lock) {
            val idx = allItems.indexOfFirst { it.id == id }
            if (idx < 0) return null
            val next = allItems[idx].copy(
                deleted = true,
                updatedAtMs = nowMillis(),
                syncedToBot = false
            )
            allItems[idx] = next
            persistAndEmit()
            next
        }
        onScheduleChanged?.invoke(tombstone, false)
        onLocalChange?.invoke("delete", tombstone)
        return tombstone
    }

    /**
     * Last-write-wins merge for reminders coming from ESP32-S3 sync or incremental messages.
     */
    fun mergeRemoteReminders(remoteList: List<ReminderItem>): Int {
        var applied = 0
        val toSchedule = mutableListOf<Pair<ReminderItem, Boolean>>()
        synchronized(lock) {
            val byId = allItems.associateBy { it.id }.toMutableMap()
            for (remote in remoteList) {
                val existing = byId[remote.id]
                if (existing == null || remote.updatedAtMs >= existing.updatedAtMs) {
                    val merged = remote.copy(syncedToBot = true)
                    byId[remote.id] = merged
                    toSchedule.add(merged to (!merged.deleted && !merged.completed))
                    applied++
                }
            }
            if (applied > 0) {
                allItems.clear()
                allItems.addAll(pruneOldTombstones(byId.values.toList(), nowMillis()))
                persistAndEmit()
            }
        }
        toSchedule.forEach { (item, active) -> onScheduleChanged?.invoke(item, active) }
        return applied
    }

    fun markSynced(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val idSet = ids.toSet()
        synchronized(lock) {
            var changed = false
            for (i in allItems.indices) {
                if (allItems[i].id in idSet && !allItems[i].syncedToBot) {
                    allItems[i] = allItems[i].copy(syncedToBot = true)
                    changed = true
                }
            }
            if (changed) persistAndEmit()
        }
    }

    private fun upsertInternal(item: ReminderItem, notifyRemote: Boolean, action: String) {
        synchronized(lock) {
            val idx = allItems.indexOfFirst { it.id == item.id }
            if (idx >= 0) allItems[idx] = item else allItems.add(item)
            persistAndEmit()
        }
        onScheduleChanged?.invoke(item, !item.deleted && !item.completed)
        if (notifyRemote) {
            onLocalChange?.invoke(action, item)
        }
    }

    private fun persistAndEmit() {
        val arr = JSONArray()
        allItems.take(MAX_STORED).forEach { arr.put(it.toJson()) }
        storage.writeRaw(arr.toString())
        _reminders.value = visibleSnapshot(allItems)
    }

    private fun loadAll(): List<ReminderItem> {
        val raw = storage.readRaw() ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    ReminderItem.fromJson(obj)?.let(::add)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun visibleSnapshot(list: List<ReminderItem>): List<ReminderItem> =
        list.filterNot { it.deleted }
            .sortedWith(compareBy<ReminderItem>({ it.completed }, { it.triggerAtEpochMs }))

    private fun pruneOldTombstones(list: List<ReminderItem>, now: Long): List<ReminderItem> {
        val cutoff = now - TOMBSTONE_TTL_MS
        return list.filterNot { it.deleted && it.updatedAtMs < cutoff }.take(MAX_STORED)
    }

    companion object {
        private const val PREFS_NAME = "lovebot_reminders_v1"
        private const val MAX_STORED = 100
        private const val TOMBSTONE_TTL_MS = 7L * 24L * 60L * 60L * 1000L

        @Volatile
        private var instance: ReminderRepository? = null

        fun getInstance(context: Context): ReminderRepository {
            return instance ?: synchronized(this) {
                val appCtx = context.applicationContext
                instance ?: ReminderRepository(
                    storage = SharedPrefsReminderStorage(
                        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    ),
                    onScheduleChanged = { item, active ->
                        if (active) {
                            ReminderScheduler.schedule(appCtx, item)
                        } else {
                            ReminderScheduler.cancel(appCtx, item.id)
                        }
                    }
                ).also { instance = it }
            }
        }
    }
}
