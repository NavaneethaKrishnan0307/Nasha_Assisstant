package com.lovebot.connect

import android.net.Uri
import com.lovebot.connect.assistant.control.AuthorizedContact
import com.lovebot.connect.assistant.control.AuthorizedGroup
import com.lovebot.connect.assistant.control.ControlManagerRepository
import com.lovebot.connect.assistant.control.ControlManagerSettings
import com.lovebot.connect.assistant.control.DeviceContactLookup
import com.lovebot.connect.assistant.control.DeviceContactMatch
import com.lovebot.connect.assistant.control.InMemoryControlStorage
import com.lovebot.connect.assistant.control.RecipientPermissionDecision
import com.lovebot.connect.assistant.control.WhatsAppBusinessApiConfig
import com.lovebot.connect.assistant.control.WhatsAppCloudApiClient
import com.lovebot.connect.assistant.control.WhatsAppMessageSender
import com.lovebot.connect.assistant.control.WhatsAppSendResult
import com.lovebot.connect.assistant.control.WhatsAppSendingMode
import com.lovebot.connect.assistant.control.WhatsAppVoiceCommandParser
import com.lovebot.connect.assistant.model.DeviceActionCommand
import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.viewmodel.VoiceAssistantViewModel
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceSettingsProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ControlManagerAndWhatsAppTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun parser_extractsAllRequiredWhatsAppVoiceCommandsAndGuardsNonWhatsApp() {
        val c1 = WhatsAppVoiceCommandParser.parse("Send Hi to Rahul on WhatsApp.")
        assertNotNull(c1)
        assertEquals("Hi", c1?.messageText)
        assertEquals("Rahul", c1?.recipientName)
        assertFalse(c1?.isGroup == true)
        assertTrue(c1?.explicitWhatsApp == true)

        val c2 = WhatsAppVoiceCommandParser.parse("Send I will reach in 10 minutes to Amma.")
        assertNotNull(c2)
        assertEquals("I will reach in 10 minutes", c2?.messageText)
        assertEquals("Amma", c2?.recipientName)
        assertFalse(c2?.isGroup == true)

        val c3 = WhatsAppVoiceCommandParser.parse("Send Good morning to our Friends group.")
        assertNotNull(c3)
        assertEquals("Good morning", c3?.messageText)
        assertEquals("Friends", c3?.recipientName)
        assertTrue(c3?.isGroup == true)

        val c4 = WhatsAppVoiceCommandParser.parse("Send I am busy right now to Priya on WhatsApp.")
        assertNotNull(c4)
        assertEquals("I am busy right now", c4?.messageText)
        assertEquals("Priya", c4?.recipientName)
        assertFalse(c4?.isGroup == true)

        // Message containing "to" splits on the recipient preposition cleanly
        val c5 = WhatsAppVoiceCommandParser.parse("Send I want to go home to Amma.")
        assertNotNull(c5)
        assertEquals("I want to go home", c5?.messageText)
        assertEquals("Amma", c5?.recipientName)

        // Non-WhatsApp / excluded channels must NOT match
        assertNull(WhatsAppVoiceCommandParser.parse("Send an SMS to Rahul saying Hi"))
        assertNull(WhatsAppVoiceCommandParser.parse("Send an email to Priya saying Hello"))
        assertNull(WhatsAppVoiceCommandParser.parse("Explain how WhatsApp works"))
        assertNull(WhatsAppVoiceCommandParser.parse("Share this document with me"))
        assertNull(WhatsAppVoiceCommandParser.parse("Send a joke to me"))
    }

    @Test
    fun controlManager_persistsSettingsContactsGroupsAndTogglesAcrossRestarts() {
        val storage = InMemoryControlStorage()
        val repo1 = ControlManagerRepository(storage)

        // Safe default: WhatsApp messaging disabled
        assertFalse(repo1.getSettings().whatsappMessagingEnabled)

        repo1.setWhatsappMessagingEnabled(true)
        repo1.setRequireConfirmationBeforeSending(true)
        val rahul = repo1.addAuthorizedContact("Rahul", "+91 98765 43210")
        val friends = repo1.addAuthorizedGroup("Friends")
        repo1.setContactEnabled(rahul.id, false)

        // Simulate app restart by reconstructing repository with same persisted storage
        val repo2 = ControlManagerRepository(storage)
        val restored = repo2.getSettings()
        assertTrue(restored.whatsappMessagingEnabled)
        assertTrue(restored.requireConfirmationBeforeSending)
        assertEquals(1, restored.authorizedContacts.size)
        assertEquals("Rahul", restored.authorizedContacts.first().name)
        assertEquals("+919876543210", restored.authorizedContacts.first().normalizedNumber)
        assertFalse(restored.authorizedContacts.first().enabled)
        assertEquals(1, restored.authorizedGroups.size)
        assertEquals("Friends", restored.authorizedGroups.first().name)
        assertTrue(restored.authorizedGroups.first().enabled)

        // Revoking removes authorization cleanly
        repo2.removeAuthorizedContact(rahul.id)
        repo2.removeAuthorizedGroup(friends.id)
        val repo3 = ControlManagerRepository(storage)
        assertTrue(repo3.getSettings().authorizedContacts.isEmpty())
        assertTrue(repo3.getSettings().authorizedGroups.isEmpty())
    }

    @Test
    fun controlManager_enforcesGlobalAndIndividualPermissionsStrictly() {
        val storage = InMemoryControlStorage()
        val repo = ControlManagerRepository(storage)
        val rahul = repo.addAuthorizedContact("Rahul", "+919876543210", enabled = true)
        val friends = repo.addAuthorizedGroup("Friends", enabled = true)

        // Global OFF blocks everyone
        assertEquals(
            RecipientPermissionDecision.DisabledGlobally,
            repo.evaluateRecipientPermission("Rahul", null, isGroup = false)
        )
        assertEquals(
            RecipientPermissionDecision.DisabledGlobally,
            repo.evaluateRecipientPermission("Friends", null, isGroup = true)
        )

        // Global ON allows authorized & enabled contact and group
        repo.setWhatsappMessagingEnabled(true)
        assertTrue(
            repo.evaluateRecipientPermission("Rahul", null, isGroup = false)
                is RecipientPermissionDecision.AllowedContact
        )
        assertTrue(
            repo.evaluateRecipientPermission("Friends", null, isGroup = true)
                is RecipientPermissionDecision.AllowedGroup
        )

        // Unauthorized contact & group are blocked
        assertTrue(
            repo.evaluateRecipientPermission("Priya", null, isGroup = false)
                is RecipientPermissionDecision.Unauthorized
        )
        assertTrue(
            repo.evaluateRecipientPermission("Office", null, isGroup = true)
                is RecipientPermissionDecision.Unauthorized
        )

        // Individual contact OFF blocks Rahul
        repo.setContactEnabled(rahul.id, false)
        assertTrue(
            repo.evaluateRecipientPermission("Rahul", null, isGroup = false)
                is RecipientPermissionDecision.ContactDisabled
        )

        // Individual group OFF blocks Friends
        repo.setGroupEnabled(friends.id, false)
        assertTrue(
            repo.evaluateRecipientPermission("Friends", null, isGroup = true)
                is RecipientPermissionDecision.GroupDisabled
        )
    }

    @Test
    fun viewModel_globalDisabledBlocksAllWhatsAppCommands() = runTest {
        val storage = InMemoryControlStorage()
        val controlManager = ControlManagerRepository(storage)
        controlManager.addAuthorizedContact("Rahul", "+919876543210", enabled = true)
        controlManager.setWhatsappMessagingEnabled(false)

        val sender = RecordingWhatsAppSender()
        val tts = TestTtsClient()
        val vm = buildViewModel(controlManager, TestContactLookup(), sender, tts)

        vm.submitUserPrompt("Send Hi to Rahul on WhatsApp.")
        advanceUntilIdle()

        assertTrue(sender.contactCalls.isEmpty())
        assertTrue(sender.groupCalls.isEmpty())
        assertEquals(
            "WhatsApp messaging is currently disabled in Control Manager.",
            tts.lastSpokenText
        )
    }

    @Test
    fun viewModel_authorizedContactAndGroupOpenWhatsAppWithHonestFeedback() = runTest {
        val storage = InMemoryControlStorage()
        val controlManager = ControlManagerRepository(storage)
        controlManager.setWhatsappMessagingEnabled(true)
        controlManager.addAuthorizedContact("Amma", "+919876500001", enabled = true)
        controlManager.addAuthorizedGroup("Friends", enabled = true)

        val sender = RecordingWhatsAppSender()
        val tts = TestTtsClient()
        val vm = buildViewModel(controlManager, TestContactLookup(), sender, tts)

        vm.submitUserPrompt("Send I will reach in 10 minutes to Amma.")
        advanceUntilIdle()
        assertEquals(1, sender.contactCalls.size)
        assertEquals("Amma", sender.contactCalls[0].first.name)
        assertEquals("I will reach in 10 minutes", sender.contactCalls[0].second)
        // Must NOT falsely say message was already sent when WhatsApp handoff merely opened chat
        assertTrue(tts.lastSpokenText!!.contains("Please tap Send in WhatsApp"))
        tts.finishSpeaking()

        vm.submitUserPrompt("Send Good morning to our Friends group.")
        advanceUntilIdle()
        assertEquals(1, sender.groupCalls.size)
        assertEquals("Friends", sender.groupCalls[0].first.name)
        assertEquals("Good morning", sender.groupCalls[0].second)
        assertTrue(tts.lastSpokenText!!.contains("Please select Friends and tap Send in WhatsApp"))
    }

    @Test
    fun viewModel_unauthorizedContactBlocksUntilExplicitConfirmation() = runTest {
        val storage = InMemoryControlStorage()
        val controlManager = ControlManagerRepository(storage)
        controlManager.setWhatsappMessagingEnabled(true)

        val lookup = TestContactLookup(
            contacts = listOf(
                DeviceContactMatch("Rahul", "+91 98765 43210", "+919876543210")
            )
        )
        val sender = RecordingWhatsAppSender()
        val tts = TestTtsClient()
        val vm = buildViewModel(controlManager, lookup, sender, tts)

        // Step 1: Ask to message unauthorized contact -> blocked, asks to authorize
        vm.submitUserPrompt("Send Hi to Rahul on WhatsApp.")
        advanceUntilIdle()
        assertTrue(sender.contactCalls.isEmpty())
        assertTrue(controlManager.getSettings().authorizedContacts.isEmpty())
        assertTrue(tts.lastSpokenText!!.contains("not authorized in Control Manager"))
        assertTrue(tts.lastSpokenText!!.contains("Would you like to authorize"))
        tts.finishSpeaking()

        // Step 2: User declines -> still unauthorized and not sent
        vm.submitUserPrompt("No, cancel")
        advanceUntilIdle()
        assertTrue(sender.contactCalls.isEmpty())
        assertTrue(controlManager.getSettings().authorizedContacts.isEmpty())
        tts.finishSpeaking()

        // Step 3: Ask again and explicitly confirm authorization -> authorizes & opens WhatsApp
        vm.submitUserPrompt("Send Hi to Rahul on WhatsApp.")
        advanceUntilIdle()
        tts.finishSpeaking()

        vm.submitUserPrompt("Yes, authorize")
        advanceUntilIdle()
        assertEquals(1, controlManager.getSettings().authorizedContacts.size)
        assertEquals(1, sender.contactCalls.size)
        assertEquals("Rahul", sender.contactCalls[0].first.name)
        assertEquals("Hi", sender.contactCalls[0].second)
    }

    @Test
    fun viewModel_duplicateAuthorizedContactsRequiresDisambiguation() = runTest {
        val storage = InMemoryControlStorage()
        val controlManager = ControlManagerRepository(storage)
        controlManager.setWhatsappMessagingEnabled(true)
        controlManager.addAuthorizedContact("Rahul Sharma", "+919876500001", enabled = true)
        controlManager.addAuthorizedContact("Rahul Verma", "+919876500002", enabled = true)

        val sender = RecordingWhatsAppSender()
        val tts = TestTtsClient()
        val vm = buildViewModel(controlManager, TestContactLookup(), sender, tts)

        vm.submitUserPrompt("Send Hi to Rahul on WhatsApp.")
        advanceUntilIdle()

        // Must NOT send to first match blindly
        assertTrue(sender.contactCalls.isEmpty())
        assertTrue(tts.lastSpokenText!!.contains("multiple contacts matching Rahul"))
        assertTrue(vm.uiState.value.whatsappQuickActions.any { it.label.contains("Rahul Sharma") })
        assertTrue(vm.uiState.value.whatsappQuickActions.any { it.label.contains("Rahul Verma") })
        tts.finishSpeaking()

        // User chooses the second Rahul
        vm.submitUserPrompt("Rahul Verma")
        advanceUntilIdle()
        assertEquals(1, sender.contactCalls.size)
        assertEquals("Rahul Verma", sender.contactCalls[0].first.name)
        assertEquals("+919876500002", sender.contactCalls[0].first.normalizedNumber)
    }

    @Test
    fun viewModel_optionalSendConfirmationBlocksUntilConfirmed() = runTest {
        val storage = InMemoryControlStorage()
        val controlManager = ControlManagerRepository(storage)
        controlManager.setWhatsappMessagingEnabled(true)
        controlManager.setRequireConfirmationBeforeSending(true)
        controlManager.addAuthorizedContact("Priya", "+919876500003", enabled = true)

        val sender = RecordingWhatsAppSender()
        val tts = TestTtsClient()
        val vm = buildViewModel(controlManager, TestContactLookup(), sender, tts)

        vm.submitUserPrompt("Send I am busy right now to Priya on WhatsApp.")
        advanceUntilIdle()
        assertTrue(sender.contactCalls.isEmpty())
        assertTrue(tts.lastSpokenText!!.contains("Do you want me to"))
        tts.finishSpeaking()

        vm.submitUserPrompt("Confirm")
        advanceUntilIdle()
        assertEquals(1, sender.contactCalls.size)
        assertEquals("Priya", sender.contactCalls[0].first.name)
        assertEquals("I am busy right now", sender.contactCalls[0].second)
    }

    @Test
    fun viewModel_backendDeviceActionCannotBypassControlManager() = runTest {
        val storage = InMemoryControlStorage()
        val controlManager = ControlManagerRepository(storage)
        controlManager.setWhatsappMessagingEnabled(true)
        // Priya is NOT authorized in Control Manager

        val sender = RecordingWhatsAppSender()
        val tts = TestTtsClient()
        val vm = VoiceAssistantViewModel(
            repository = object : AssistantRepository {
                override suspend fun sendMessage(
                    message: String,
                    sessionHistory: List<com.lovebot.connect.assistant.model.AssistantMessage>
                ) = NashaAiResult.Success(
                    reply = "Sent!",
                    deviceAction = DeviceActionCommand(
                        type = "send_whatsapp",
                        contactName = "Priya",
                        messageText = "Secret"
                    )
                )
            },
            voiceSettingsProvider = TestSettingsProvider(),
            speechClient = TestSpeechClient(),
            ttsClient = tts,
            happyResetDelayMs = 0L,
            controlManager = controlManager,
            deviceContactLookup = TestContactLookup(),
            whatsAppSender = sender,
            ioDispatcher = testDispatcher
        )

        // Phrase avoids local regex so it exercises backend DeviceActionCommand path
        vm.submitUserPrompt("Please notify Priya via WhatsApp saying Secret")
        advanceUntilIdle()

        assertTrue(sender.contactCalls.isEmpty())
        assertTrue(tts.lastSpokenText!!.contains("not authorized in Control Manager"))
    }

    @Test
    fun businessCloudApi_reportsAutomaticDeliveryOnlyOnVerifiedMessageId() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"messaging_product":"whatsapp","messages":[{"id":"wamid.HBgMOTE5ODc2NQ=="}]}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":{"message":"Invalid OAuth access token."}}""")
        )
        server.start()

        try {
            val client = WhatsAppCloudApiClient(
                graphApiBaseUrl = server.url("/").toString()
            )
            val config = WhatsAppBusinessApiConfig(
                enabled = true,
                phoneNumberId = "1234567890",
                accessToken = "test-token"
            )
            val ok = client.sendTextMessage(
                recipientName = "Rahul",
                recipientDigits = "919876543210",
                messageText = "Hi",
                config = config
            )
            assertTrue(ok is WhatsAppSendResult.SentAutomatically)
            val sent = ok as WhatsAppSendResult.SentAutomatically
            assertEquals("wamid.HBgMOTE5ODc2NQ==", sent.messageId)
            assertTrue(sent.userMessage.contains("has been sent"))

            val req = server.takeRequest()
            assertEquals("Bearer test-token", req.getHeader("Authorization"))
            val bodyJson = JSONObject(req.body.readUtf8())
            assertEquals("whatsapp", bodyJson.getString("messaging_product"))
            assertEquals("919876543210", bodyJson.getString("to"))
            assertEquals("Hi", bodyJson.getJSONObject("text").getString("body"))

            val err = client.sendTextMessage(
                recipientName = "Rahul",
                recipientDigits = "919876543210",
                messageText = "Hi",
                config = config
            )
            assertTrue(err is WhatsAppSendResult.Failed)
            assertEquals("Invalid OAuth access token.", (err as WhatsAppSendResult.Failed).reason)
        } finally {
            server.shutdown()
        }
    }

    private fun buildViewModel(
        controlManager: ControlManagerRepository,
        lookup: DeviceContactLookup,
        sender: WhatsAppMessageSender,
        tts: TtsClient
    ): VoiceAssistantViewModel {
        return VoiceAssistantViewModel(
            repository = object : AssistantRepository {
                override suspend fun sendMessage(
                    message: String,
                    sessionHistory: List<com.lovebot.connect.assistant.model.AssistantMessage>
                ) = NashaAiResult.Success("Backend fallback")
            },
            voiceSettingsProvider = TestSettingsProvider(),
            speechClient = TestSpeechClient(),
            ttsClient = tts,
            happyResetDelayMs = 0L,
            controlManager = controlManager,
            deviceContactLookup = lookup,
            whatsAppSender = sender,
            ioDispatcher = testDispatcher
        )
    }

    private class RecordingWhatsAppSender : WhatsAppMessageSender {
        val contactCalls = mutableListOf<Pair<AuthorizedContact, String>>()
        val groupCalls = mutableListOf<Pair<AuthorizedGroup, String>>()

        override fun sendToContact(
            contact: AuthorizedContact,
            messageText: String,
            settings: ControlManagerSettings
        ): WhatsAppSendResult {
            contactCalls.add(contact to messageText)
            return if (settings.sendingMode == WhatsAppSendingMode.WHATSAPP_BUSINESS_CLOUD_API) {
                WhatsAppSendResult.SentAutomatically(contact.name, "wamid.test", messageText)
            } else {
                WhatsAppSendResult.OpenedInWhatsApp(contact.name, false, messageText)
            }
        }

        override fun sendToGroup(
            group: AuthorizedGroup,
            messageText: String,
            settings: ControlManagerSettings
        ): WhatsAppSendResult {
            groupCalls.add(group to messageText)
            return WhatsAppSendResult.OpenedInWhatsApp(group.name, true, messageText)
        }
    }

    private class TestContactLookup(
        private val contacts: List<DeviceContactMatch> = emptyList(),
        private val granted: Boolean = true
    ) : DeviceContactLookup {
        override fun hasContactsPermission(): Boolean = granted

        override fun findContactsByName(query: String): List<DeviceContactMatch> {
            val norm = ControlManagerRepository.normalizeName(query)
            val tokens = ControlManagerRepository.tokenizeName(norm)
            return contacts.filter { c ->
                val cNorm = ControlManagerRepository.normalizeName(c.name)
                val cTokens = ControlManagerRepository.tokenizeName(cNorm)
                cNorm == norm || (tokens.isNotEmpty() && tokens.all { qt -> cTokens.any { it == qt } })
            }
        }

        override fun readContactFromPickedUri(uri: Uri): DeviceContactMatch? = null
    }

    private class TestSettingsProvider : VoiceSettingsProvider {
        override fun getVoiceSettings(): VoiceSettings = VoiceSettings()
    }

    private class TestSpeechClient : SpeechClient {
        override fun isRecognitionAvailable(): Boolean = true
        override fun startListening(languageTag: String, callbacks: SpeechCallbacks) = Unit
        override fun cancelListening() = Unit
        override fun destroy() = Unit
    }

    private class TestTtsClient : TtsClient {
        var lastSpokenText: String? = null
        private var pendingDone: (() -> Unit)? = null

        override fun initialize(onReady: (Boolean) -> Unit) = onReady(true)

        override fun speak(
            text: String,
            settings: VoiceSettings,
            onStart: () -> Unit,
            onDone: () -> Unit,
            onError: (String) -> Unit
        ) {
            lastSpokenText = text
            pendingDone = onDone
            onStart()
        }

        override fun stop() {
            pendingDone = null
        }

        override fun shutdown() {
            pendingDone = null
        }

        fun finishSpeaking() {
            val cb = pendingDone
            pendingDone = null
            cb?.invoke()
        }
    }
}
