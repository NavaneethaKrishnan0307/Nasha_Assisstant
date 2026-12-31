package com.lovebot.connect

import com.lovebot.connect.assistant.control.AuthorizedContact
import com.lovebot.connect.assistant.control.ControlManagerSettings
import com.lovebot.connect.assistant.control.EspAlertCategory
import com.lovebot.connect.assistant.control.EspNotificationFilter
import com.lovebot.connect.assistant.control.EspNotificationFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EspNotificationFilterTest {

    private val krishna = AuthorizedContact(
        id = "c1",
        name = "Krishna",
        phoneNumber = "8948290102",
        normalizedNumber = "8948290102",
        enabled = true
    )

    @Before
    fun setUp() {
        EspNotificationFilter.resetForTest()
    }

    @Test
    fun allUsersAllowsAnyMissedCallAndWhatsApp() {
        val settings = ControlManagerSettings(
            espAlertsEnabled = true,
            espNotificationFilterMode = EspNotificationFilterMode.ALL_USERS,
            espMissedCallAlertsEnabled = true,
            espWhatsappAlertsEnabled = true,
            authorizedContacts = listOf(krishna)
        )
        // Alerts are enforced as selected/enabled contacts-only regardless of legacy filter mode.
        assertTrue(EspNotificationFilter.evaluate(settings, EspAlertCategory.MISSED_CALL, "Krishna", "8948290102").allowed)
        assertTrue(EspNotificationFilter.evaluate(settings, EspAlertCategory.WHATSAPP, "Krishna", null).allowed)
        assertFalse(EspNotificationFilter.evaluate(settings, EspAlertCategory.MISSED_CALL, "Stranger", "9999911111").allowed)
        assertFalse(EspNotificationFilter.evaluate(settings, EspAlertCategory.WHATSAPP, "Random Sender", null).allowed)
    }

    @Test
    fun selectedContactsOnlyAllowsKrishnaByNumberWithCountryCode() {
        val settings = ControlManagerSettings(
            espAlertsEnabled = true,
            espNotificationFilterMode = EspNotificationFilterMode.SELECTED_CONTACTS_ONLY,
            authorizedContacts = listOf(krishna)
        )
        val allowCall = EspNotificationFilter.evaluate(settings, EspAlertCategory.MISSED_CALL, null, "+91 89482 90102")
        assertTrue(allowCall.allowed)
        assertEquals("Krishna", allowCall.matchedContact?.name)

        val denyCall = EspNotificationFilter.evaluate(settings, EspAlertCategory.MISSED_CALL, "Rahul", "9876543210")
        assertFalse(denyCall.allowed)
    }

    @Test
    fun selectedContactsOnlyAllowsKrishnaWhatsAppAndStripsUnreadSuffix() {
        val settings = ControlManagerSettings(
            espAlertsEnabled = true,
            espNotificationFilterMode = EspNotificationFilterMode.SELECTED_CONTACTS_ONLY,
            authorizedContacts = listOf(krishna)
        )
        assertTrue(EspNotificationFilter.evaluate(settings, EspAlertCategory.WHATSAPP, "Krishna (3 messages)", null).allowed)
        assertTrue(EspNotificationFilter.evaluate(settings, EspAlertCategory.WHATSAPP, "+91 89482 90102", null).allowed)
        assertFalse(EspNotificationFilter.evaluate(settings, EspAlertCategory.WHATSAPP, "Arjun", null).allowed)
    }

    @Test
    fun disabledContactOrTogglesDenyAlerts() {
        val disabledKrishna = krishna.copy(enabled = false)
        val s1 = ControlManagerSettings(
            espAlertsEnabled = true,
            espNotificationFilterMode = EspNotificationFilterMode.SELECTED_CONTACTS_ONLY,
            authorizedContacts = listOf(disabledKrishna)
        )
        assertFalse(EspNotificationFilter.evaluate(s1, EspAlertCategory.MISSED_CALL, "Krishna", "8948290102").allowed)

        val s2 = ControlManagerSettings(
            espAlertsEnabled = true,
            espNotificationFilterMode = EspNotificationFilterMode.ALL_USERS,
            espMissedCallAlertsEnabled = false,
            espWhatsappAlertsEnabled = true,
            authorizedContacts = listOf(krishna)
        )
        assertFalse(EspNotificationFilter.evaluate(s2, EspAlertCategory.MISSED_CALL, "Krishna", "8948290102").allowed)
        assertTrue(EspNotificationFilter.evaluate(s2, EspAlertCategory.WHATSAPP, "Krishna", null).allowed)

        val s3 = s2.copy(espAlertsEnabled = false)
        assertFalse(EspNotificationFilter.evaluate(s3, EspAlertCategory.WHATSAPP, "Krishna", null).allowed)
    }

    @Test
    fun duplicateAlertsWithinWindowAreSuppressed() {
        assertFalse(EspNotificationFilter.isDuplicate(EspAlertCategory.MISSED_CALL, "Krishna", "+91 8948290102", nowMs = 1_000L))
        assertTrue(EspNotificationFilter.isDuplicate(EspAlertCategory.MISSED_CALL, "Krishna", "8948290102", nowMs = 5_000L))
        assertFalse(EspNotificationFilter.isDuplicate(EspAlertCategory.MISSED_CALL, "Krishna", "8948290102", nowMs = 12_000L))
    }
}
