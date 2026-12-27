package com.lovebot.connect.assistant.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Security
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
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lovebot.connect.assistant.control.AndroidDeviceContactLookup
import com.lovebot.connect.assistant.control.AuthorizedContact
import com.lovebot.connect.assistant.control.AuthorizedGroup
import com.lovebot.connect.assistant.control.ControlManagerRepository
import com.lovebot.connect.assistant.control.DeviceContactMatch
import com.lovebot.connect.assistant.control.WhatsAppBusinessApiConfig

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
    var showAddGroupInputDialog by remember { mutableStateOf(false) }
    var groupNameDraft by remember { mutableStateOf("") }
    var pendingConfirmGroupName by remember { mutableStateOf<String?>(null) }
    var contactPendingRemoval by remember { mutableStateOf<AuthorizedContact?>(null) }
    var groupPendingRemoval by remember { mutableStateOf<AuthorizedGroup?>(null) }

    var showBusinessApiConfig by remember { mutableStateOf(false) }
    var apiEnabledDraft by remember(settings.businessApiConfig.enabled) {
        mutableStateOf(settings.businessApiConfig.enabled)
    }
    var phoneNumberIdDraft by remember(settings.businessApiConfig.phoneNumberId) {
        mutableStateOf(settings.businessApiConfig.phoneNumberId)
    }
    var accessTokenDraft by remember(settings.businessApiConfig.accessToken) {
        mutableStateOf(settings.businessApiConfig.accessToken)
    }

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
                "Contacts permission is required to select and authorize contacts.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun onAddContactClicked() {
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

    fun openWhatsAppApp() {
        val pm = context.packageManager
        val launch = pm.getLaunchIntentForPackage("com.whatsapp")
            ?: pm.getLaunchIntentForPackage("com.whatsapp.w4b")
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(launch)
            } catch (_: Exception) {
                Toast.makeText(context, "Unable to open WhatsApp.", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(context, "WhatsApp is not installed on this device.", Toast.LENGTH_SHORT).show()
        }
    }

    Spacer(Modifier.height(6.dp))

    // ---------------------------------------------------------
    // 0. DEVICE PERMISSIONS & VOICE CONTROL STATUS
    // ---------------------------------------------------------
    val hasContactsPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    val hasNotifPerm = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val hasOverlayPerm = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M ||
        android.provider.Settings.canDrawOverlays(context)
    val hasLocationPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = accentLavender, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Bot & Phone Permissions", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = textColor)
            }
            @Composable
            fun permRow(label: String, granted: Boolean, onFix: () -> Unit) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, fontSize = 13.sp, color = textColor, modifier = Modifier.weight(1f))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (granted) enabledBg else disabledBg
                    ) {
                        Text(
                            text = if (granted) "Ready" else "Needed",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (granted) enabledFg else disabledFg,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    if (!granted) {
                        TextButton(onClick = onFix, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("Fix", fontSize = 12.sp, color = accentLavender, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            permRow("Contacts (WhatsApp / Calls)", hasContactsPerm) {
                contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
            }
            permRow("Notifications (Reminders / Alerts)", hasNotifPerm) {
                runCatching {
                    context.startActivity(
                        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                        }
                    )
                }
            }
            permRow("Background Launch (Voice Spotify)", hasOverlayPerm) {
                runCatching {
                    context.startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:${context.packageName}")
                        )
                    )
                }
            }
            permRow("Location (Wi-Fi Scanning)", hasLocationPerm) {
                runCatching {
                    context.startActivity(
                        Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:${context.packageName}")
                        )
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // ---------------------------------------------------------
    // 1. WHATSAPP MESSAGING MASTER CARD
    // ---------------------------------------------------------
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(
            width = if (settings.whatsappMessagingEnabled) 1.5.dp else 1.dp,
            color = if (settings.whatsappMessagingEnabled) primaryPurple else borderColor
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(subCardBg, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Shield,
                        contentDescription = null,
                        tint = accentLavender,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "WhatsApp Messaging",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                    Spacer(Modifier.height(2.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (settings.whatsappMessagingEnabled) enabledBg else disabledBg
                    ) {
                        Text(
                            text = if (settings.whatsappMessagingEnabled) "Status: Enabled" else "Status: Disabled",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (settings.whatsappMessagingEnabled) enabledFg else disabledFg,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }

                Switch(
                    checked = settings.whatsappMessagingEnabled,
                    onCheckedChange = { enabled ->
                        controlManager.setWhatsappMessagingEnabled(enabled)
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = primaryPurple
                    )
                )
            }

            Spacer(Modifier.height(10.dp))

            Text(
                text = "Allow LoveBot to send WhatsApp messages using voice commands.",
                fontSize = 13.sp,
                color = secondaryText,
                lineHeight = 18.sp
            )

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = borderColor.copy(alpha = 0.7f))
            Spacer(Modifier.height(10.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Confirm Before Sending",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = textColor
                    )
                    Text(
                        text = "Require explicit confirmation before preparing or sending a WhatsApp message",
                        fontSize = 11.sp,
                        color = secondaryText,
                        lineHeight = 15.sp
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = settings.requireConfirmationBeforeSending,
                    onCheckedChange = { required ->
                        controlManager.setRequireConfirmationBeforeSending(required)
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = primaryPurple
                    )
                )
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    // ---------------------------------------------------------
    // 2. AUTHORIZED CONTACTS CARD
    // ---------------------------------------------------------
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Filled.Person,
                    contentDescription = null,
                    tint = accentLavender,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Authorized Contacts (${settings.authorizedContacts.size})",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = accentLavender
                    )
                    Text(
                        text = "Only explicitly authorized contacts can receive messages",
                        fontSize = 11.sp,
                        color = secondaryText
                    )
                }

                Button(
                    onClick = { onAddContactClicked() },
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "Add Contact",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            if (settings.authorizedContacts.isEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = subCardBg,
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Text(
                        text = "No authorized contacts yet. Tap Add Contact to pick a contact from your phone and confirm authorization.",
                        fontSize = 12.sp,
                        color = secondaryText,
                        lineHeight = 17.sp,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    settings.authorizedContacts.forEach { contact ->
                        AuthorizedContactRow(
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
                            onRemove = {
                                contactPendingRemoval = contact
                            }
                        )
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    // ---------------------------------------------------------
    // 3. AUTHORIZED GROUPS CARD
    // ---------------------------------------------------------
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Filled.Group,
                    contentDescription = null,
                    tint = accentLavender,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Authorized Groups (${settings.authorizedGroups.size})",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = accentLavender
                    )
                    Text(
                        text = "Only explicitly authorized WhatsApp groups can receive messages",
                        fontSize = 11.sp,
                        color = secondaryText
                    )
                }

                Button(
                    onClick = {
                        groupNameDraft = ""
                        showAddGroupInputDialog = true
                    },
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "Add Group",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            if (settings.authorizedGroups.isEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = subCardBg,
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Text(
                        text = "No authorized groups yet. Tap Add Group to authorize a WhatsApp group by exact name.",
                        fontSize = 12.sp,
                        color = secondaryText,
                        lineHeight = 17.sp,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    settings.authorizedGroups.forEach { group ->
                        AuthorizedGroupRow(
                            group = group,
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
                                controlManager.setGroupEnabled(group.id, enabled)
                            },
                            onRemove = {
                                groupPendingRemoval = group
                            }
                        )
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    // ---------------------------------------------------------
    // 4. DEFAULT MESSAGE PERMISSION & INTEGRATION CARD
    // ---------------------------------------------------------
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = null,
                    tint = accentLavender,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Default Message Permission",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = accentLavender
                )
            }

            Spacer(Modifier.height(10.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = subCardBg,
                border = BorderStroke(1.dp, borderColor)
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PermissionPolicyLine(
                        text = "Allow sending only to authorized contacts and groups",
                        textColor = textColor,
                        accentColor = accentLavender
                    )
                    PermissionPolicyLine(
                        text = "Block all other recipients automatically",
                        textColor = textColor,
                        accentColor = accentLavender
                    )
                    PermissionPolicyLine(
                        text = "Never automatically authorize newly discovered contacts or groups",
                        textColor = textColor,
                        accentColor = accentLavender
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            Text(
                text = "Active Sending Integration",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = textColor
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (settings.activeIntegrationUsesCloudApi) {
                    "WhatsApp Business Cloud API is active for contacts (automated delivery). Consumer WhatsApp groups open in WhatsApp where you tap Send."
                } else {
                    "Standard Android WhatsApp App: LoveBot opens WhatsApp with your prefilled message for authorized contacts and groups, and you tap Send in WhatsApp."
                },
                fontSize = 12.sp,
                color = secondaryText,
                lineHeight = 17.sp
            )

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showBusinessApiConfig = !showBusinessApiConfig }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Filled.Security,
                    contentDescription = null,
                    tint = accentLavender,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "WhatsApp Business Cloud API (Optional)",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = accentLavender,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (showBusinessApiConfig) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null,
                    tint = accentLavender
                )
            }

            AnimatedVisibility(visible = showBusinessApiConfig) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "For genuine automated delivery without tapping Send, connect an official Meta WhatsApp Business Platform Phone Number ID and access token (recipients must opt in). Credentials are encrypted in Android Keystore.",
                        fontSize = 11.sp,
                        color = secondaryText,
                        lineHeight = 15.sp
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Use Business Cloud API",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = textColor,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = apiEnabledDraft,
                            onCheckedChange = { apiEnabledDraft = it },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.White,
                                checkedTrackColor = primaryPurple
                            )
                        )
                    }

                    OutlinedTextField(
                        value = phoneNumberIdDraft,
                        onValueChange = { phoneNumberIdDraft = it },
                        label = { Text("Phone Number ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = primaryPurple,
                            unfocusedBorderColor = borderColor,
                            focusedTextColor = textColor,
                            unfocusedTextColor = textColor
                        )
                    )

                    OutlinedTextField(
                        value = accessTokenDraft,
                        onValueChange = { accessTokenDraft = it },
                        label = { Text("Access Token (Bearer)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = primaryPurple,
                            unfocusedBorderColor = borderColor,
                            focusedTextColor = textColor,
                            unfocusedTextColor = textColor
                        )
                    )

                    Button(
                        onClick = {
                            if (apiEnabledDraft &&
                                (phoneNumberIdDraft.isBlank() || accessTokenDraft.isBlank())
                            ) {
                                Toast.makeText(
                                    context,
                                    "Enter both Phone Number ID and Access Token to enable Business Cloud API.",
                                    Toast.LENGTH_SHORT
                                ).show()
                                return@Button
                            }
                            controlManager.updateBusinessApiConfig(
                                WhatsAppBusinessApiConfig(
                                    enabled = apiEnabledDraft,
                                    phoneNumberId = phoneNumberIdDraft.trim(),
                                    accessToken = accessTokenDraft.trim()
                                )
                            )
                            Toast.makeText(
                                context,
                                "WhatsApp integration settings saved.",
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                    ) {
                        Text("Save Integration Config", color = Color.White)
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    // ---------------------------------------------------------
    // DIALOGS: CONFIRM PICKED CONTACT AUTHORIZATION
    // ---------------------------------------------------------
    pendingPickedContact?.let { picked ->
        AlertDialog(
            onDismissRequest = { pendingPickedContact = null },
            containerColor = cardBg,
            titleContentColor = textColor,
            textContentColor = textColor,
            title = {
                Text(
                    text = "Confirm Contact Authorization",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Allow LoveBot voice commands to message this contact on WhatsApp?",
                        fontSize = 13.sp,
                        color = secondaryText
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = subCardBg,
                        border = BorderStroke(1.dp, borderColor)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = picked.name,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = textColor
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = picked.phoneNumber,
                                fontSize = 13.sp,
                                color = accentLavender
                            )
                        }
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
                        Toast.makeText(
                            context,
                            "${picked.name} authorized for WhatsApp.",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Text("Authorize Contact", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingPickedContact = null }) {
                    Text("Cancel", color = accentLavender)
                }
            }
        )
    }

    // ---------------------------------------------------------
    // DIALOG: ADD WHATSAPP GROUP (MANUAL WORKFLOW)
    // ---------------------------------------------------------
    if (showAddGroupInputDialog) {
        AlertDialog(
            onDismissRequest = { showAddGroupInputDialog = false },
            containerColor = cardBg,
            titleContentColor = textColor,
            textContentColor = textColor,
            title = {
                Text(
                    text = "Add WhatsApp Group",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Android's contact picker does not expose WhatsApp group memberships. Enter the exact WhatsApp group name as shown in WhatsApp.",
                        fontSize = 12.sp,
                        color = secondaryText,
                        lineHeight = 17.sp
                    )
                    OutlinedTextField(
                        value = groupNameDraft,
                        onValueChange = { groupNameDraft = it },
                        label = { Text("WhatsApp Group Name") },
                        placeholder = { Text("e.g. Friends") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = primaryPurple,
                            unfocusedBorderColor = borderColor,
                            focusedTextColor = textColor,
                            unfocusedTextColor = textColor
                        )
                    )
                    OutlinedButton(
                        onClick = { openWhatsAppApp() },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, borderColor)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = null,
                            tint = accentLavender,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Open WhatsApp to Verify Name",
                            fontSize = 12.sp,
                            color = accentLavender
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val cleaned = ControlManagerRepository.normalizeGroupQuery(groupNameDraft)
                            .ifBlank { groupNameDraft.trim() }
                        if (cleaned.isEmpty()) {
                            Toast.makeText(
                                context,
                                "Please enter a WhatsApp group name.",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            showAddGroupInputDialog = false
                            pendingConfirmGroupName = cleaned
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Text("Continue", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddGroupInputDialog = false }) {
                    Text("Cancel", color = accentLavender)
                }
            }
        )
    }

    // ---------------------------------------------------------
    // DIALOG: CONFIRM GROUP AUTHORIZATION
    // ---------------------------------------------------------
    pendingConfirmGroupName?.let { groupName ->
        AlertDialog(
            onDismissRequest = { pendingConfirmGroupName = null },
            containerColor = cardBg,
            titleContentColor = textColor,
            textContentColor = textColor,
            title = {
                Text(
                    text = "Confirm Group Authorization",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Authorize LoveBot voice commands to prepare WhatsApp messages for this group?",
                        fontSize = 13.sp,
                        color = secondaryText
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = subCardBg,
                        border = BorderStroke(1.dp, borderColor)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = groupName,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = textColor
                            )
                            Text(
                                text = "WhatsApp Group",
                                fontSize = 12.sp,
                                color = accentLavender
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        controlManager.addAuthorizedGroup(groupName, enabled = true)
                        pendingConfirmGroupName = null
                        Toast.makeText(
                            context,
                            "$groupName group authorized.",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = primaryPurple)
                ) {
                    Text("Authorize Group", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirmGroupName = null }) {
                    Text("Cancel", color = accentLavender)
                }
            }
        )
    }

    // ---------------------------------------------------------
    // DIALOGS: REVOKE AUTHORIZATION
    // ---------------------------------------------------------
    contactPendingRemoval?.let { contact ->
        AlertDialog(
            onDismissRequest = { contactPendingRemoval = null },
            containerColor = cardBg,
            titleContentColor = textColor,
            textContentColor = textColor,
            title = { Text("Remove Authorization?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Remove ${contact.name} (${contact.phoneNumber}) from Authorized Contacts? LoveBot will block messages to this contact until authorized again.",
                    fontSize = 13.sp,
                    color = secondaryText
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        controlManager.removeAuthorizedContact(contact.id)
                        contactPendingRemoval = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = disabledFg)
                ) {
                    Text("Remove", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { contactPendingRemoval = null }) {
                    Text("Cancel", color = accentLavender)
                }
            }
        )
    }

    groupPendingRemoval?.let { group ->
        AlertDialog(
            onDismissRequest = { groupPendingRemoval = null },
            containerColor = cardBg,
            titleContentColor = textColor,
            textContentColor = textColor,
            title = { Text("Revoke Group Authorization?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Remove ${group.name} from Authorized Groups? LoveBot will block messages to this group until authorized again.",
                    fontSize = 13.sp,
                    color = secondaryText
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        controlManager.removeAuthorizedGroup(group.id)
                        groupPendingRemoval = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = disabledFg)
                ) {
                    Text("Revoke", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { groupPendingRemoval = null }) {
                    Text("Cancel", color = accentLavender)
                }
            }
        )
    }
}

@Composable
private fun AuthorizedContactRow(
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
    onRemove: () -> Unit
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
                Spacer(Modifier.height(4.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (contact.enabled) enabledBg else disabledBg
                ) {
                    Text(
                        text = if (contact.enabled) "Allowed" else "Blocked",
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
                onClick = onRemove,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.DeleteOutline,
                    contentDescription = "Remove ${contact.name}",
                    tint = disabledFg,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun AuthorizedGroupRow(
    group: AuthorizedGroup,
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
    onRemove: () -> Unit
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
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = group.name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )
                Text(
                    text = "WhatsApp Group",
                    fontSize = 12.sp,
                    color = secondaryText
                )
                Spacer(Modifier.height(4.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (group.enabled) enabledBg else disabledBg
                ) {
                    Text(
                        text = if (group.enabled) "Allowed" else "Blocked",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (group.enabled) enabledFg else disabledFg,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            Switch(
                checked = group.enabled,
                onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = primaryPurple
                )
            )

            IconButton(
                onClick = onRemove,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.DeleteOutline,
                    contentDescription = "Revoke ${group.name}",
                    tint = disabledFg,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun PermissionPolicyLine(
    text: String,
    textColor: Color,
    accentColor: Color
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = Icons.Filled.CheckCircle,
            contentDescription = null,
            tint = accentColor,
            modifier = Modifier.size(15.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            fontSize = 12.sp,
            color = textColor,
            lineHeight = 16.sp
        )
    }
}
