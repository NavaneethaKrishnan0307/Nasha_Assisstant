package com.lovebot.connect.reminders

import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.viewmodel.VoiceAssistantViewModel
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.StreamingTtsSession
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceSettingsProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar

@OptIn(ExperimentalCoroutinesApi::class)
class ReminderCommandParserTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun fixedNow(year: Int, month1Based: Int, day: Int, hour24: Int, minute: Int): Long {
        return Calendar.getInstance().apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month1Based - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour24)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun parse_remindMeWithExplicitTimeToday() {
        val now = fixedNow(2026, 12, 28, 10, 0)
        val result = ReminderCommandParser.parse("remind me to drink water at 5:30 pm", now)
        assertTrue(result is ParsedReminderIntent.Create)
        val create = result as ParsedReminderIntent.Create
        assertEquals("Drink water", create.title)
        assertEquals("28/12/2026", create.date)
        assertEquals("05:30 PM", create.time)
    }

    @Test
    fun parse_remindMeWithPastTimeRollsToTomorrow() {
        val now = fixedNow(2026, 12, 28, 20, 0)
        val result = ReminderCommandParser.parse("remind me to call mom at 7pm", now)
        assertTrue(result is ParsedReminderIntent.Create)
        val create = result as ParsedReminderIntent.Create
        assertEquals("Call mom", create.title)
        assertEquals("29/12/2026", create.date)
        assertEquals("07:00 PM", create.time)
    }

    @Test
    fun parse_remindMeInRelativeMinutes() {
        val now = fixedNow(2026, 12, 28, 14, 10)
        val result = ReminderCommandParser.parse("remind me in 15 minutes to take medicine", now)
        assertTrue(result is ParsedReminderIntent.Create)
        val create = result as ParsedReminderIntent.Create
        assertEquals("Take medicine", create.title)
        assertEquals("28/12/2026", create.date)
        assertEquals("02:25 PM", create.time)
        assertEquals(now + 15 * 60_000L, create.triggerAtEpochMs)
    }

    @Test
    fun parse_setReminderTomorrowAndIsoDate() {
        val now = fixedNow(2026, 12, 28, 20, 30)
        val tmrw = ReminderCommandParser.parse("set a reminder for meeting tomorrow", now)
        assertTrue(tmrw is ParsedReminderIntent.Create)
        assertEquals("Meeting", (tmrw as ParsedReminderIntent.Create).title)
        assertEquals("29/12/2026", tmrw.date)
        assertEquals("09:00 AM", tmrw.time)

        val iso = ReminderCommandParser.parse("set reminder pay rent on 2026-12-31 at 11:00", now)
        assertTrue(iso is ParsedReminderIntent.Create)
        assertEquals("Pay rent", (iso as ParsedReminderIntent.Create).title)
        assertEquals("31/12/2026", iso.date)
        assertEquals("11:00 AM", iso.time)
    }

    @Test
    fun parse_preservesNumbersInTitle() {
        val now = fixedNow(2026, 12, 28, 10, 0)
        val result = ReminderCommandParser.parse("remind me to buy 2 apples tonight", now)
        assertTrue(result is ParsedReminderIntent.Create)
        val create = result as ParsedReminderIntent.Create
        assertEquals("Buy 2 apples", create.title)
        assertEquals("28/12/2026", create.date)
        assertEquals("08:00 PM", create.time)
    }

    @Test
    fun parse_listOrCountAndNegativeGuard() {
        assertEquals(ParsedReminderIntent.ListOrCount, ReminderCommandParser.parse("how many reminders do I have?"))
        assertEquals(ParsedReminderIntent.ListOrCount, ReminderCommandParser.parse("show my reminders"))
        assertEquals(ParsedReminderIntent.ListOrCount, ReminderCommandParser.parse("count my reminders"))
        assertNull(ReminderCommandParser.parse("what is a reminder?"))
        assertNull(ReminderCommandParser.parse("how do reminders work?"))
        assertNull(ReminderCommandParser.parse("play a song on Spotify"))
    }

    @Test
    fun helpers_normalizeDateAndParseTime() {
        assertEquals("28/12/2026", normalizeReminderDate("2026-12-28"))
        assertEquals("05/01/2026", normalizeReminderDate("5/1/2026"))
        assertEquals(21 to 30, parseTimeToHourMinute("09:30 PM"))
        assertEquals(0 to 15, parseTimeToHourMinute("12:15 am"))
        assertEquals(17 to 45, parseTimeToHourMinute("17:45"))
        assertEquals(7 to 0, parseTimeToHourMinute("7am"))
        assertNull(parseTimeToHourMinute("invalid"))
    }

    @Test
    fun parse_spokenSttFormats() {
        val now = fixedNow(2026, 12, 28, 10, 0)

        val dottedPm = ReminderCommandParser.parse("remind me to drink water at 5:30 p.m.", now)
        assertTrue(dottedPm is ParsedReminderIntent.Create)
        assertEquals("Drink water", (dottedPm as ParsedReminderIntent.Create).title)
        assertEquals("05:30 PM", dottedPm.time)

        val wordMins = ReminderCommandParser.parse("remind me in five minutes to stretch", now)
        assertTrue(wordMins is ParsedReminderIntent.Create)
        assertEquals("Stretch", (wordMins as ParsedReminderIntent.Create).title)
        assertEquals("10:05 AM", wordMins.time)

        val wordHour = ReminderCommandParser.parse("set a reminder at seven in the evening to call dad", now)
        assertTrue(wordHour is ParsedReminderIntent.Create)
        assertEquals("Call dad", (wordHour as ParsedReminderIntent.Create).title)
        assertEquals("07:00 PM", wordHour.time)

        val oclock = ReminderCommandParser.parse("remind me at 6 o'clock in the morning to jog", now)
        assertTrue(oclock is ParsedReminderIntent.Create)
        assertEquals("Jog", (oclock as ParsedReminderIntent.Create).title)
        assertEquals("29/12/2026", oclock.date)
        assertEquals("06:00 AM", oclock.time)
    }

    @Test
    fun viewModel_typedReminderSavesToRepositoryAndReportsCount() = runTest {
        val repo = ReminderRepository(storage = InMemoryReminderStorage())
        var backendCalls = 0
        var capturedCallbacks: SpeechCallbacks? = null
        val fakeRepo = object : AssistantRepository {
            override suspend fun sendMessage(
                message: String,
                sessionHistory: List<com.lovebot.connect.assistant.model.AssistantMessage>
            ): NashaAiResult {
                backendCalls++
                return NashaAiResult.Success("Backend reply")
            }
        }
        val vm = VoiceAssistantViewModel(
            repository = fakeRepo,
            voiceSettingsProvider = object : VoiceSettingsProvider {
                override fun getVoiceSettings() = VoiceSettings()
            },
            speechClient = object : SpeechClient {
                override fun isRecognitionAvailable() = true
                override fun startListening(languageTag: String, callbacks: SpeechCallbacks) {
                    capturedCallbacks = callbacks
                }
                override fun cancelListening() {}
                override fun destroy() {}
            },
            ttsClient = object : TtsClient {
                override fun initialize(onReady: (Boolean) -> Unit) = onReady(true)
                override fun speak(
                    text: String,
                    settings: VoiceSettings,
                    onStart: () -> Unit,
                    onDone: () -> Unit,
                    onError: (String) -> Unit
                ) = onDone()
                override fun startStreamingSession(
                    settings: VoiceSettings,
                    onStart: () -> Unit,
                    onDone: () -> Unit,
                    onError: (String) -> Unit
                ) = object : StreamingTtsSession {
                    override fun enqueueChunk(chunkText: String) {}
                    override fun finishInput() = onDone()
                    override fun cancel() {}
                }
                override fun stop() {}
                override fun shutdown() {}
            },
            happyResetDelayMs = 0L,
            reminderRepository = repo
        )

        vm.submitUserPrompt("remind me to drink water at 6pm")
        advanceUntilIdle()
        assertEquals(0, backendCalls)
        assertEquals(1, repo.getAllVisible().size)
        assertEquals("Drink water", repo.getAllVisible().first().title)
        assertEquals("phone", repo.getAllVisible().first().source)
        assertTrue(vm.uiState.value.lastAssistantReply.contains("1 active"))

        vm.submitUserPrompt("set a reminder for gym tomorrow at 7am")
        advanceUntilIdle()
        assertEquals(2, repo.getAllVisible().size)
        assertTrue(vm.uiState.value.lastAssistantReply.contains("2 active"))

        // Spoken reminder via SpeechCallbacks saves with source="voice"
        vm.onPermissionResult(granted = true, shouldShowRationale = false)
        capturedCallbacks!!.onFinalResult("remind me in five minutes to take pills")
        advanceUntilIdle()
        val spoken = repo.getAllVisible().firstOrNull { it.title == "Take pills" }
        assertNotNull(spoken)
        assertEquals("voice", spoken!!.source)
        assertEquals(3, repo.getAllVisible().size)

        vm.submitUserPrompt("how many reminders do I have?")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.lastAssistantReply.contains("3 active reminders"))
        assertNotNull(repo.getAllVisible().firstOrNull { it.title == "Gym" })
    }

    @Test
    fun parse_setTheReminderWithDotAmAndDate() {
        val now = fixedNow(2026, 12, 29, 10, 0)
        val result = ReminderCommandParser.parse("set the reminder for 4.am on 22/1/2027 for dinner", now)
        assertTrue(result is ParsedReminderIntent.Create)
        val create = result as ParsedReminderIntent.Create
        assertEquals("Dinner", create.title)
        assertEquals("22/01/2027", create.date)
        assertEquals("04:00 AM", create.time)
    }

    @Test
    fun parse_setReminderWithDotMinutes() {
        val now = fixedNow(2026, 12, 29, 10, 0)
        val result = ReminderCommandParser.parse("set a reminder 4.30pm meeting", now)
        assertTrue(result is ParsedReminderIntent.Create)
        val create = result as ParsedReminderIntent.Create
        assertEquals("Meeting", create.title)
        assertEquals("29/12/2026", create.date)
        assertEquals("04:30 PM", create.time)
    }

    @Test
    fun parse_remindToWithoutMe() {
        val now = fixedNow(2026, 12, 29, 10, 0)
        val result = ReminderCommandParser.parse("remind to drink", now)
        assertTrue(result is ParsedReminderIntent.Create)
        val create = result as ParsedReminderIntent.Create
        assertEquals("Drink", create.title)
    }
}
