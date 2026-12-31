package com.lovebot.connect.assistant.control

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.lovebot.connect.notifications.InAppNotificationCenter
import com.lovebot.connect.service.NashaRelayService

/**
 * Detects incoming calls that end without being answered (RINGING -> IDLE)
 * and forwards them to the ESP32-S3 Alerts screen if allowed by Control Manager.
 */
class EspCallStateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER).orEmpty()

        val prefs = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
        val lastState = prefs.getString(KEY_LAST_STATE, TelephonyManager.EXTRA_STATE_IDLE)
        val savedNumber = prefs.getString(KEY_SAVED_NUMBER, "").orEmpty()

        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                val bestNum = number.ifBlank { savedNumber }
                prefs.edit()
                    .putString(KEY_LAST_STATE, state)
                    .putString(KEY_SAVED_NUMBER, bestNum)
                    .apply()
            }

            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                // Call answered (or outgoing) — clear pending incoming ring.
                prefs.edit()
                    .putString(KEY_LAST_STATE, state)
                    .putString(KEY_SAVED_NUMBER, "")
                    .apply()
            }

            TelephonyManager.EXTRA_STATE_IDLE -> {
                val wasRinging = (lastState == TelephonyManager.EXTRA_STATE_RINGING)
                val callerNumber = number.ifBlank { savedNumber }
                prefs.edit()
                    .putString(KEY_LAST_STATE, state)
                    .putString(KEY_SAVED_NUMBER, "")
                    .apply()

                if (wasRinging) {
                    val callerName = lookupDisplayName(context, callerNumber)
                    dispatchMissedCall(context, callerName, callerNumber)
                }
            }
        }
    }

    private fun lookupDisplayName(context: Context, phoneNumber: String): String {
        if (phoneNumber.isBlank()) return ""
        val hasPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return ""

        return runCatching {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber)
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() else ""
            }.orEmpty()
        }.getOrDefault("")
    }

    companion object {
        private const val TAG = "EspCallStateReceiver"
        private const val STATE_PREFS = "esp_call_state_tracker"
        private const val KEY_LAST_STATE = "last_state"
        private const val KEY_SAVED_NUMBER = "saved_number"

        fun dispatchMissedCall(context: Context, callerName: String?, callerNumber: String?) {
            val repo = ControlManagerRepository.getInstance(context)
            val settings = repo.getSettings()
            val decision = EspNotificationFilter.evaluate(
                settings = settings,
                category = EspAlertCategory.MISSED_CALL,
                senderName = callerName,
                phoneNumber = callerNumber
            )
            val displayWho = callerName?.takeIf { it.isNotBlank() }
                ?: callerNumber?.takeIf { it.isNotBlank() }
                ?: decision.matchedContact?.name
                ?: "Unknown"

            if (!decision.allowed) {
                Log.i(TAG, "Missed call denied: ${decision.reason}")
                EspNotificationFilter.recordOutcome(decision, EspAlertCategory.MISSED_CALL, displayWho)
                return
            }

            if (EspNotificationFilter.isDuplicate(EspAlertCategory.MISSED_CALL, displayWho, callerNumber)) {
                return
            }

            val title = "Missed Call: $displayWho"
            val body = callerNumber?.takeIf { it.isNotBlank() && it != displayWho }
                ?: "Unattended incoming call"
            EspNotificationFilter.recordOutcome(decision, EspAlertCategory.MISSED_CALL, displayWho)
            InAppNotificationCenter.post(
                context = context,
                title = title,
                message = body,
                source = "Calls",
                alsoSystemNotification = false,
                urgent = true
            )
            NashaRelayService.sendNotificationAlert(
                title = title,
                body = body,
                urgent = true,
                category = EspAlertCategory.MISSED_CALL.wireValue
            )
            Log.i(TAG, "Forwarded missed call alert to ESP32: $title")
        }
    }
}
