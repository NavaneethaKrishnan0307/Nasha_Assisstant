package com.lovebot.connect.assistant.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lovebot.connect.assistant.control.AndroidDeviceContactLookup
import com.lovebot.connect.assistant.control.AuthorizedContact
import com.lovebot.connect.assistant.control.ControlManagerRepository
import com.lovebot.connect.assistant.control.DeviceContactMatch
import com.lovebot.connect.assistant.control.EspNotificationFilter

@Composable
fun ControlManagerSettingsSection(
    isDark: Boolean
) {
    val context = LocalContext.current
    val controlManager = remember(context) { ControlManagerRepository.getInstance(context) }
    val contactLookup = remember(context) { AndroidDeviceContactLookup(context) }
    val settings by controlManager.settings.collectAsStateWithLifecycle()

    val primaryPurple = Color(0xFF6745A5)
    val accentLavender = if (isDark) Color(0xFFB79CED) else Color(0xFF6745A5)
    val cardBg = if (isDark) Color(0xFF261E33) else Color.White
    val subCardBg = if (isDark) Color(0xFF332746) else Color(0xFFF7F2FE)
    val borderColor = if (isDark) Color(0xFF483A5D) else Color(0xFFE2D6F5)
    val textColor = if (isDark) Color.White else Color(0xFF302342)
    val secondaryText = textColor.copy(alpha = 0.72f)
    val enabledBg = if (isDark) Color(0xFF1F3B2E) else Color(0xFFE7F6EE)
    val enabledFg = if (isDark) Color(0xFF7DE2AD) else Color(0xFF1C7C4D)
    val disabledBg = if (isDark) Color(0xFF3B2430) else Color(0xFFFCEEEF)
    val disabledFg = if (isDark) Color(0xFFF49FB2) else Color(0xFFA62847)

    var pendingPickedContact by remember { mutableStateOf<DeviceContactMatch?>(null) }
    var contactPendingRemoval by remember { mutableStateOf<AuthorizedContact?>(null) }
    var showAddManualContactDialog by remember { mutableStateOf(false) }
    var manualNameDraft by remember { mutableStateOf("") }
    var manualPhoneDraft by remember { mutableStateOf("") }

    val contactPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@rememberLauncherForActivityResult
        val picked = contactLookup.readContactFromPickedUri(uri)
        if (picked != null) {
            pendingPickedContact = picked
        } else {
            Toast.makeText(
                context,
                "Selected contact does not have a valid phone number.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun launchAndroidContactPicker() {
        val phonePickIntent = Intent(
            Intent.ACTION_PICK,
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        )
        val fallbackIntent = Intent(
            Intent.ACTION_PICK,
            ContactsContract.Contacts.CONTENT_URI
        )
        val targetIntent = if (phonePickIntent.resolveActivity(context.packageManager) != null) {
            phonePickIntent
        } else {
            fallbackIntent
        }
        try {
            contactPickerLauncher.launch(targetIntent)
        } catch (_: Exception) {
            Toast.makeText(
                context,
                "Unable to open Contacts picker on this device.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchAndroidContactPicker()
        } else {
            Toast.makeText(
                context,
                "Contacts permission is required to pick contacts.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val callPermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allOk = results.values.all { it }
        Toast.makeText(
            context,
            if (allOk) "Call alert permissions enabled!" else "Grant Phone & Call Log permissions to detect missed calls.",
            Toast.LENGTH_SHORT
        ).show()
    }

    fun onPickContactClicked() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            launchAndroidContactPicker()
        } else {
            contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
        }
    }

    val hasNotifListener = EspNotificationFilter.isNotificationListenerEnabled(context)
    val hasPhoneStatePerm = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.READ_PHONE_STATE
    ) == PackageManager.PERMISSION_GRANTED
    val hasCallLogPerm = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.READ_CALL_LOG
    ) == PackageManager.PERMISSION_GRANTED
    val hasCallDetectPerms = hasPhoneStatePerm && hasCallLogPerm
    val enabledContactCount = settings.authorizedContacts.count { it.enabled }

    Spacer(Modifier.height(6.dp))

    // Single clean ESP32 Call & WhatsApp Alerts card
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(
            width = if (settings.espAlertsEnabled) 1.5.dp else 1.dp,
            color = if (settings.espAlertsEnabled) primaryPurple else borderColor
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header + Master Toggle
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .background(subCardBg, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Shield,
                        contentDescription = null,
                        tint = accentLavender,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "ESP32 Call & WhatsApp Alerts",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                    Text(
                        text = if (!settings.espAlertsEnabled) {
                            "Alerts turned off"
                        } else {
                            "$enabledContactCount allowed contact${if (enabledContactCount == 1) "" else "s"}"
                        },
                        fontSize = 12.sp,
                        color = secondaryText
                    )
                }
                Switch(
                    checked = settings.espAlertsEnabled,
                    onCheckedChange = { controlManager.setEspAlertsEnabled(it) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = primaryPurple
                    )
                )
            }

            if (settings.espAlertsEnabled) {
                HorizontalDivider(color = borderColor.copy(alpha = 0.6f))

                // Alert Type Toggles
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = subCardBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Call,
                                contentDescription = null,
                                tint = accentLavender,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = "Missed Call Alerts",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = textColor,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = settings.espMissedCallAlertsEnabled,
                                onCheckedChange = { controlManager.setEspMissedCallAlertsEnabled(it) },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = primaryPurple
                                )
                            )
                        }
                        HorizontalDivider(color = borderColor.copy(alpha = 0.45f))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Chat,
                                contentDescription = null,
                                tint = accentLavender,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = "WhatsApp Message Alerts",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = textColor,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = settings.espWhatsappAlertsEnabled,
                                onCheckedChange = { controlManager.setEspWhatsappAlertsEnabled(it) },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = primaryPurple
                                )
                            )
                        }
                    }
                }

                // Required access indicators (compact, shown with action only if missing)
                if (!hasNotifListener || !hasCallDetectPerms) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!hasNotifListener) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Notification Access (WhatsApp)",
                                    fontSize = 12.sp,
                                    color = textColor,
                                    modifier = Modifier.weight(1f)
                                )
                                Surface(shape = RoundedCornerShape(8.dp), color = disabledBg) {
                                    Text(
                                        text = "Needed",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = disabledFg,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text("Enable", fontSize = 12.sp, color = accentLavender, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        if (!hasCallDetectPerms) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Phone & Call Log (Missed Calls)",
                                    fontSize = 12.sp,
                                    color = textColor,
                                    modifier = Modifier.weight(1f)
                                )
                                Surface(shape = RoundedCornerShape(8.dp), color = disabledBg) {
                                    Text(
                                        text = "Needed",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = disabledFg,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        callPermissionsLauncher.launch(
                                            arrayOf(
                                                Manifest.permission.READ_PHONE_STATE,
                                                Manifest.permission.READ_CALL_LOG
                                            )
                                        )
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text("Allow", fontSize = 12.sp, color = accentLavender, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                // Add Contact & Pick Contact buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            manualNameDraft = ""
                            manualPhoneDraft = ""
                            showAddManualContactDialog = true
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Add Contact", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = { onPickContactClicked() },
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, primaryPurple)
                    ) {
                        Icon(
                            Icons.Filled.Person,
                            contentDescription = null,
                            tint = accentLavender,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Pick Contact",
                            fontSize = 13.sp,
                            color = accentLavender,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                HorizontalDivider(color = borderColor.copy(alpha = 0.6f))

                // Added Contacts List directly below
                Text(
                    text = "Allowed Contacts (${settings.authorizedContacts.size})",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = accentLavender
                )

                if (settings.authorizedContacts.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = subCardBg,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "No contacts added yet. Only contacts listed here will send Missed Call & WhatsApp alerts to your ESP32.",
                            fontSize = 12.sp,
                            color = secondaryText,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        settings.authorizedContacts.forEach { contact ->
                            AllowedContactRow(
                                contact = contact,
                                subCardBg = subCardBg,
                                borderColor = borderColor,
                                textColor = textColor,
                                secondaryText = secondaryText,
                                primaryPurple = primaryPurple,
                                enabledBg = enabledBg,
                                enabledFg = enabledFg,
                                disabledBg = disabledBg,
                                disabledFg = disabledFg,
                                onToggle = { enabled ->
                                    controlManager.setContactEnabled(contact.id, enabled)
                                },
                                onDelete = {
                                    contactPendingRemoval = contact
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    // Dialog: Manual Add Contact
    if (showAddManualContactDialog) {
        AlertDialog(
            onDismissRequest = { showAddManualContactDialog = false },
            containerColor = cardBg,
            titleContentColor = textColor,
            textContentColor = textColor,
            title = { Text("Add Allowed Contact", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Missed calls and WhatsApp messages from this contact will notify your ESP32.",
                        fontSize = 12.sp,
                        color = secondaryText
                    )
                    OutlinedTextField(
                        value = manualNameDraft,
                        onValueChange = { manualNameDraft = it },
                        label = { Text("Contact Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = manualPhoneDraft,
                        onValueChange = { manualPhoneDraft = it },
                        label = { Text("Phone Number") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val n = manualNameDraft.trim()
                        val p = manualPhoneDraft.trim()
                        if (n.isEmpty() || p.filter { it.isDigit() }.length < 7) {
                            Toast.makeText(context, "Enter a name and valid phone number.", Toast.LENGTH_SHORT).show()
                        } else {
                            controlManager.addAuthorizedContact(n, p, enabled = true)
                            showAddManualContactDialog = false
                            Toast.makeText(context, "Added $n to allowed contacts.", Toast.LENGTH_SHORT).show()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Text("Save", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddManualContactDialog = false }) {
                    Text("Cancel", color = accentLavender)
                }
            }
        )
    }

    // Dialog: Confirm Picked Contact
    pendingPickedContact?.let { picked ->
        AlertDialog(
            onDismissRequest = { pendingPickedContact = null },
            containerColor = cardBg,
            titleContentColor = textColor,
            textContentColor = textColor,
            title = { Text("Add Contact for Alerts?", fontWeight = FontWeight.Bold) },
            text = {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = subCardBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(picked.name, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = textColor)
                        Text(picked.phoneNumber, fontSize = 12.sp, color = secondaryText)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        controlManager.addAuthorizedContact(
                            name = picked.name,
                            phoneNumber = picked.phoneNumber,
                            enabled = true
                        )
                        pendingPickedContact = null
                        Toast.makeText(context, "Added ${picked.name} for ESP32 alerts.", Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Text("Add Contact", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingPickedContact = null }) {
                    Text("Cancel", color = accentLavender)
                }
            }
        )
    }

    // Dialog: Delete Contact
    contactPendingRemoval?.let { contact ->
        AlertDialog(
            onDismissRequest = { contactPendingRemoval = null },
            containerColor = cardBg,
            titleContentColor = textColor,
            textContentColor = textColor,
            title = { Text("Delete Contact?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Remove ${contact.name} (${contact.phoneNumber})? They will no longer trigger Missed Call or WhatsApp alerts on your ESP32.",
                    fontSize = 13.sp,
                    color = secondaryText
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        controlManager.removeAuthorizedContact(contact.id)
                        contactPendingRemoval = null
                        Toast.makeText(context, "Removed ${contact.name}.", Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = disabledFg)
                ) {
                    Text("Delete", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { contactPendingRemoval = null }) {
                    Text("Cancel", color = accentLavender)
                }
            }
        )
    }
}

@Composable
private fun AllowedContactRow(
    contact: AuthorizedContact,
    subCardBg: Color,
    borderColor: Color,
    textColor: Color,
    secondaryText: Color,
    primaryPurple: Color,
    enabledBg: Color,
    enabledFg: Color,
    disabledBg: Color,
    disabledFg: Color,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = subCardBg,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(primaryPurple.copy(alpha = 0.16f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = contact.name.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryPurple
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = contact.name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )
                Text(
                    text = contact.phoneNumber,
                    fontSize = 12.sp,
                    color = secondaryText
                )
                Spacer(Modifier.height(3.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (contact.enabled) enabledBg else disabledBg
                ) {
                    Text(
                        text = if (contact.enabled) "Notify ON" else "Muted",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (contact.enabled) enabledFg else disabledFg,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Switch(
                checked = contact.enabled,
                onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = primaryPurple
                )
            )
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.DeleteOutline,
                    contentDescription = "Delete ${contact.name}",
                    tint = disabledFg,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
