package com.lovebot.connect.sync

import com.lovebot.connect.assistant.memory.ChatPromptHistoryStore
import com.lovebot.connect.assistant.memory.InMemoryPromptHistoryStorage
import com.lovebot.connect.assistant.memory.UserPromptHistoryEntry
import com.lovebot.connect.network.Esp32DeviceTelemetry
import com.lovebot.connect.network.NashaRelayProtocol
import com.lovebot.connect.reminders.InMemoryReminderStorage
import com.lovebot.connect.reminders.ReminderItem
import com.lovebot.connect.reminders.ReminderRepository
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncFeaturesTest {

    @Test
    fun reminderRepository_persistsAndMergesLastWriteWins() {
        val storage = InMemoryReminderStorage()
        var clock = 1000L
        val events = mutableListOf<Pair<String, String>>()
        val repo = ReminderRepository(storage = storage, nowMillis = { clock++ })
        repo.onLocalChange = { action, item -> events.add(action to item.id) }

        val created = repo.addReminder("Drink water", "27/12/2026", "06:00 PM")
        assertEquals(1, repo.getAllVisible().size)
        assertEquals("upsert", events.last().first)

        // Newer remote completion wins
        val remoteCompleted = created.copy(completed = true, updatedAtMs = clock + 5000L, source = "esp32")
        val applied = repo.mergeRemoteReminders(listOf(remoteCompleted))
        assertEquals(1, applied)
        assertTrue(repo.getById(created.id)!!.completed)
        assertTrue(repo.getById(created.id)!!.syncedToBot)

        // Stale remote update is ignored
        val stale = created.copy(completed = false, updatedAtMs = 1L)
        assertEquals(0, repo.mergeRemoteReminders(listOf(stale)))
        assertTrue(repo.getById(created.id)!!.completed)

        // Delete creates tombstone and hides from visible list
        repo.deleteReminder(created.id)
        assertEquals(0, repo.getAllVisible().size)
        assertEquals("delete", events.last().first)

        // Reload from storage preserves tombstone
        val reloaded = ReminderRepository(storage = storage)
        assertEquals(0, reloaded.getAllVisible().size)
    }

    @Test
    fun chatHistoryStore_savesRepliesSourcesAndMergesRemote() {
        val storage = InMemoryPromptHistoryStorage()
        val store = ChatPromptHistoryStore(storage = storage, nowMillis = { 2000L })

        val phoneEntry = store.saveTurn("Hi Nasha", "Hello!", source = "phone")
        assertNotNull(phoneEntry)
        assertEquals("Hello!", store.getPrompts().first().reply)
        assertEquals("phone", store.getPrompts().first().source)

        val espEntry = UserPromptHistoryEntry(
            id = "esp-turn-1",
            prompt = "Play music",
            timestampMillis = 3000L,
            reply = "Opening Spotify",
            source = "esp32",
            updatedAtMillis = 3000L
        )
        assertEquals(1, store.mergeRemoteEntries(listOf(espEntry)))
        assertEquals(2, store.getPrompts().size)
        assertEquals("esp-turn-1", store.getPrompts().first().id)

        // Attach reply to phone prompt
        store.attachReplyToLatestPrompt("Hi Nasha", "Updated reply")
        assertEquals("Updated reply", store.getPrompts().first { it.prompt == "Hi Nasha" }.reply)
    }

    @Test
    fun protocol_containsAllSyncTypesAndMusicStream() {
        assertEquals(37, NashaRelayProtocol.ALLOWED_CONTROL_TYPES.size)
        assertTrue(NashaRelayProtocol.ALLOWED_CONTROL_TYPES.contains("anim_control"))
        assertTrue(NashaRelayProtocol.ALLOWED_CONTROL_TYPES.contains("reminders_sync"))
        assertTrue(NashaRelayProtocol.ALLOWED_CONTROL_TYPES.contains("chat_history_sync"))
        assertTrue(NashaRelayProtocol.ALLOWED_CONTROL_TYPES.contains("device_status"))
        assertTrue(NashaRelayProtocol.ALLOWED_CONTROL_TYPES.contains("identity_sync"))
        assertTrue(NashaRelayProtocol.ALLOWED_CONTROL_TYPES.contains("notification_prefs_sync"))
        assertTrue(NashaRelayProtocol.ALLOWED_CONTROL_TYPES.contains("wifi_provision"))
        assertTrue(NashaRelayProtocol.ALLOWED_CONTROL_TYPES.contains("media_control"))

        val frame = NashaRelayProtocol.encodeBinaryFrame(
            streamType = NashaRelayProtocol.STREAM_MUSIC_DOWNLINK_24K,
            sequenceNumber = 9L,
            sampleRateHz = 24000,
            sessionId = "spotify",
            payload = ByteArray(16)
        )
        val decoded = NashaRelayProtocol.decodeBinaryFrame(frame)
        assertNotNull(decoded)
        assertEquals(NashaRelayProtocol.STREAM_MUSIC_DOWNLINK_24K, decoded!!.header.streamType)
    }

    @Test
    fun telemetry_parsesDeviceStatusJson() {
        val json = JSONObject()
            .put("deviceId", "nasha-esp32-1234")
            .put("deviceName", "Nasha")
            .put("ip", "192.168.1.42")
            .put("wifiSsid", "Home24")
            .put("rssiDbm", -58)
            .put("freeHeapBytes", 180000L)
            .put("freePsramBytes", 7000000L)
            .put("uptimeSec", 125L)
            .put("volume", 75)
            .put("brightness", 90)
            .put("reminderCount", 3)
            .put("chatCount", 12)
            .put("timeSynced", true)

        val t = Esp32DeviceTelemetry.fromJson(json, nowMs = 9999L)
        assertTrue(t.online)
        assertEquals("192.168.1.42", t.ip)
        assertEquals(-58, t.rssiDbm)
        assertEquals(75, t.volume)
        assertEquals(90, t.brightness)
        assertEquals(3, t.reminderCount)
        assertTrue(t.timeSynced)
    }
}
