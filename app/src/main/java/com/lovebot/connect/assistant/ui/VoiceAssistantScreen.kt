package com.lovebot.connect.assistant.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.ManageAccounts
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lovebot.connect.LoveBot
import com.lovebot.connect.accounts.ui.openOfficialCustomTab
import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.AssistantPhase
import com.lovebot.connect.assistant.model.MessageRole
import com.lovebot.connect.assistant.model.MicPermissionState
import com.lovebot.connect.assistant.model.ProviderActionLink
import com.lovebot.connect.assistant.model.VoiceAssistantUiState
import com.lovebot.connect.assistant.viewmodel.VoiceAssistantViewModel
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider

@Composable
fun VoiceAssistantScreen(
    isDarkMode: Boolean,
    onBackClick: () -> Unit,
    onOpenAccountsClick: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = context as? Activity

    val preferences = remember {
        context.getSharedPreferences(
            SharedPrefsVoiceSettingsProvider.PREFS_NAME,
            Context.MODE_PRIVATE
        )
    }

    val viewModel: VoiceAssistantViewModel = viewModel(
        factory = remember(context) { VoiceAssistantViewModel.provideFactory(context) }
    )
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    fun syncMicPermissionFromSystem() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val shouldShowRationale = activity?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(
                it,
                Manifest.permission.RECORD_AUDIO
            )
        } ?: false
        val hasRequestedBefore = preferences.getBoolean(
            SharedPrefsVoiceSettingsProvider.KEY_MIC_PERMISSION_REQUESTED,
            false
        )
        viewModel.syncPermissionState(
            granted = granted,
            shouldShowRationale = shouldShowRationale,
            hasRequestedBefore = hasRequestedBefore
        )
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        preferences.edit()
            .putBoolean(SharedPrefsVoiceSettingsProvider.KEY_MIC_PERMISSION_REQUESTED, true)
            .apply()
        val shouldShowRationale = activity?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(
                it,
                Manifest.permission.RECORD_AUDIO
            )
        } ?: false
        viewModel.onPermissionResult(
            granted = granted,
            shouldShowRationale = shouldShowRationale
        )
    }

    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onContactsPermissionResult(granted)
    }

    LaunchedEffect(uiState.pendingContactsPermissionAction, uiState.pendingWhatsAppContactsPermission) {
        if (uiState.pendingContactsPermissionAction != null || uiState.pendingWhatsAppContactsPermission) {
            contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.refreshCapabilitiesAndSettings()
        syncMicPermissionFromSystem()
    }

    val autoOpenedMessageIds = remember { mutableStateSetOf<String>() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.refreshCapabilitiesAndSettings()
                    syncMicPermissionFromSystem()
                    viewModel.onReturnedFromProviderApp()
                }
                Lifecycle.Event.ON_STOP -> {
                    viewModel.onScreenExit()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onScreenExit()
        }
    }

    val openProviderAction: (ProviderActionLink) -> Unit = { action ->
        val openedInApp = action.packageName?.let { openProviderInApp(context, action.url, it) } ?: false
        if (openedInApp || openProviderUrl(context, action.url)) {
            viewModel.markProviderOpened(action)
        }
    }

    val latestMessage = uiState.messages.lastOrNull()
    LaunchedEffect(latestMessage?.id) {
        val msg = latestMessage ?: return@LaunchedEffect
        val action = msg.richPayload?.providerAction ?: return@LaunchedEffect
        if (action.autoOpen && autoOpenedMessageIds.add(msg.id)) {
            openProviderAction(action)
        }
    }

    BackHandler {
        viewModel.onScreenExit()
        onBackClick()
    }

    val handleMicTap = {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            syncMicPermissionFromSystem()
            viewModel.onMicButtonClicked()
        } else if (uiState.micPermissionState == MicPermissionState.PERMANENTLY_DENIED) {
            openAppSettings(context)
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    VoiceAssistantContent(
        uiState = uiState,
        isDarkMode = isDarkMode,
        onBackClick = {
            viewModel.onScreenExit()
            onBackClick()
        },
        onMicClick = handleMicTap,
        onCancelListening = { viewModel.cancelListening() },
        onStopSpeaking = { viewModel.stopSpeaking() },
        onDismissError = { viewModel.dismissError() },
        onClearConversation = { viewModel.clearConversation() },
        onRequestPermission = {
            if (uiState.micPermissionState == MicPermissionState.PERMANENTLY_DENIED) {
                openAppSettings(context)
            } else {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        onSendPrompt = { prompt -> viewModel.submitUserPrompt(prompt) },
        onOpenProviderUrl = openProviderAction,
        onConfirmProviderBooking = { completed -> viewModel.confirmOrDismissProviderReturn(completed) },
        onOpenAccountsClick = onOpenAccountsClick
    )
}

@Composable
private fun VoiceAssistantContent(
    uiState: VoiceAssistantUiState,
    isDarkMode: Boolean,
    onBackClick: () -> Unit,
    onMicClick: () -> Unit,
    onCancelListening: () -> Unit,
    onStopSpeaking: () -> Unit,
    onDismissError: () -> Unit,
    onClearConversation: () -> Unit,
    onRequestPermission: () -> Unit,
    onSendPrompt: (String) -> Unit,
    onOpenProviderUrl: (ProviderActionLink) -> Unit,
    onConfirmProviderBooking: (Boolean) -> Unit,
    onOpenAccountsClick: (() -> Unit)? = null
) {
    val backgroundColor = if (isDarkMode) Color(0xFF171321) else Color(0xFFF5F0FF)
    val surfaceColor = if (isDarkMode) Color(0xFF292337) else Color.White
    val robotCardColor = if (isDarkMode) Color(0xFF352A48) else Color(0xFFE9DDFF)
    val primaryColor = MaterialTheme.colorScheme.primary
    val textColor = MaterialTheme.colorScheme.onBackground
    val secondaryTextColor = textColor.copy(alpha = 0.72f)
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)

    val listState = rememberLazyListState()
    LaunchedEffect(uiState.messages.size, uiState.messages.lastOrNull()?.text?.length) {
        if (uiState.messages.isNotEmpty()) {
            listState.animateScrollToItem(uiState.messages.lastIndex)
        }
    }

    var typedMessage by rememberSaveable { mutableStateOf("") }
    val keyboardController = LocalSoftwareKeyboardController.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // Top Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBackClick) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = textColor
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                Column {
                    Text(
                        text = "${uiState.voiceSettings.botName} Voice",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                    val voiceLabel = uiState.voiceSettings.selectedVoiceName
                        .ifBlank { uiState.voiceSettings.persona }
                    Text(
                        text = "${uiState.voiceSettings.languageName} · $voiceLabel",
                        fontSize = 12.sp,
                        color = primaryColor
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onOpenAccountsClick != null) {
                    IconButton(onClick = onOpenAccountsClick) {
                        Icon(
                            imageVector = Icons.Filled.ManageAccounts,
                            contentDescription = "Account Connections",
                            tint = primaryColor
                        )
                    }
                }
                if (uiState.messages.isNotEmpty()) {
                    IconButton(onClick = onClearConversation) {
                        Icon(
                            imageVector = Icons.Filled.DeleteSweep,
                            contentDescription = "Clear session chat",
                            tint = primaryColor
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Robot Presence Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = robotCardColor)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LoveBot(
                    expression = uiState.robotExpression,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(148.dp)
                )

                Text(
                    text = statusLabelFor(uiState),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = textColor
                )

                val liveCaption = when {
                    uiState.phase == AssistantPhase.LISTENING && uiState.partialTranscript.isNotBlank() ->
                        "\"${uiState.partialTranscript}\""
                    uiState.phase == AssistantPhase.THINKING && uiState.lastUserTranscript.isNotBlank() ->
                        "You said: \"${uiState.lastUserTranscript}\""
                    else -> null
                }

                if (liveCaption != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = surfaceColor.copy(alpha = 0.85f)
                    ) {
                        Text(
                            text = liveCaption,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            fontSize = 13.sp,
                            fontStyle = FontStyle.Italic,
                            color = textColor,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }

        // Permission Prompt Banner (if missing)
        AnimatedVisibility(
            visible = uiState.micPermissionState == MicPermissionState.DENIED ||
                uiState.micPermissionState == MicPermissionState.PERMANENTLY_DENIED
        ) {
            Spacer(modifier = Modifier.height(10.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = surfaceColor),
                border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.MicOff,
                        contentDescription = null,
                        tint = primaryColor
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (uiState.micPermissionState == MicPermissionState.PERMANENTLY_DENIED) {
                                "Microphone access is turned off in Settings."
                            } else {
                                "Microphone permission is required for voice chat."
                            },
                            fontSize = 13.sp,
                            color = textColor
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = onRequestPermission) {
                        Text(
                            text = if (uiState.micPermissionState == MicPermissionState.PERMANENTLY_DENIED) {
                                "Settings"
                            } else {
                                "Allow"
                            }
                        )
                    }
                }
            }
        }

        // Error or TTS Warning Banner
        val activeAlert = uiState.errorMessage ?: uiState.ttsWarning
        AnimatedVisibility(visible = activeAlert != null) {
            if (activeAlert != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isDarkMode) Color(0xFF3E2335) else Color(0xFFFFEFF4)
                    ),
                    border = BorderStroke(
                        1.dp,
                        if (isDarkMode) Color(0xFF8C4A6E) else Color(0xFFE5A5BD)
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Filled.WarningAmber,
                            contentDescription = null,
                            tint = if (isDarkMode) Color(0xFFFFB4CC) else Color(0xFFB3265A),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = activeAlert,
                            modifier = Modifier.weight(1f),
                            fontSize = 12.sp,
                            color = if (isDarkMode) Color(0xFFFFDCE7) else Color(0xFF6B1535)
                        )
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Dismiss",
                                tint = if (isDarkMode) Color(0xFFFFB4CC) else Color(0xFFB3265A),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Session Conversation History
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (uiState.messages.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Filled.GraphicEq,
                        contentDescription = null,
                        tint = primaryColor.copy(alpha = 0.7f),
                        modifier = Modifier.size(36.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Tap the mic or type below to chat with ${uiState.voiceSettings.botName}",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = textColor,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Speak or type your request below. ${uiState.voiceSettings.botName} responds on screen and speaks replies using your Voice & Speech settings.",
                        fontSize = 12.sp,
                        color = secondaryTextColor,
                        textAlign = TextAlign.Center,
                        lineHeight = 17.sp
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    items(
                        items = uiState.messages,
                        key = { it.id }
                    ) { message ->
                        ConversationBubble(
                            message = message,
                            botName = uiState.voiceSettings.botName,
                            isDarkMode = isDarkMode,
                            surfaceColor = surfaceColor,
                            primaryColor = primaryColor,
                            textColor = textColor,
                            borderColor = borderColor,
                            isSendingRequest = uiState.isSendingRequest,
                            onSendPrompt = onSendPrompt,
                            onOpenProviderUrl = onOpenProviderUrl
                        )
                    }
                }
            }
        }

        uiState.pendingProviderReturnVerification?.let { pendingProvider ->
            Spacer(modifier = Modifier.height(8.dp))
            ProviderReturnConfirmationBanner(
                providerAction = pendingProvider,
                activeBookingState = uiState.activeBookingState,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                primaryColor = primaryColor,
                textColor = textColor,
                borderColor = borderColor,
                onConfirmCompleted = { onConfirmProviderBooking(true) },
                onDismissNotCompleted = { onConfirmProviderBooking(false) }
            )
        }

        if (uiState.whatsappQuickActions.isNotEmpty() && !uiState.isSendingRequest) {
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                uiState.whatsappQuickActions.forEach { action ->
                    if (action.isPrimary) {
                        Button(
                            onClick = { onSendPrompt(action.promptText) },
                            shape = RoundedCornerShape(18.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = primaryColor,
                                contentColor = if (isDarkMode) Color(0xFF241934) else Color.White
                            )
                        ) {
                            Text(
                                text = action.label,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = { onSendPrompt(action.promptText) },
                            shape = RoundedCornerShape(18.dp),
                            border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.55f)),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = action.label,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = primaryColor
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Chat Typing Input Bar
        ChatInputBar(
            value = typedMessage,
            onValueChange = { typedMessage = it },
            botName = uiState.voiceSettings.botName,
            isSendingRequest = uiState.isSendingRequest,
            isDarkMode = isDarkMode,
            surfaceColor = surfaceColor,
            primaryColor = primaryColor,
            textColor = textColor,
            borderColor = borderColor,
            onSend = {
                val trimmed = typedMessage.trim()
                if (trimmed.isNotEmpty() && !uiState.isSendingRequest) {
                    typedMessage = ""
                    keyboardController?.hide()
                    onSendPrompt(trimmed)
                }
            }
        )

        Spacer(modifier = Modifier.height(8.dp))

        // Voice Control Dock
        VoiceControlDock(
            uiState = uiState,
            isDarkMode = isDarkMode,
            primaryColor = primaryColor,
            textColor = textColor,
            onMicClick = onMicClick,
            onCancelListening = onCancelListening,
            onStopSpeaking = onStopSpeaking
        )
    }
}

@Composable
private fun ChatInputBar(
    value: String,
    onValueChange: (String) -> Unit,
    botName: String,
    isSendingRequest: Boolean,
    isDarkMode: Boolean,
    surfaceColor: Color,
    primaryColor: Color,
    textColor: Color,
    borderColor: Color,
    onSend: () -> Unit
) {
    val canSend = value.trim().isNotEmpty() && !isSendingRequest
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f),
            placeholder = {
                Text(
                    text = "Type a message to $botName...",
                    fontSize = 14.sp,
                    color = textColor.copy(alpha = 0.55f)
                )
            },
            singleLine = false,
            maxLines = 3,
            shape = RoundedCornerShape(24.dp),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = ImeAction.Send
            ),
            keyboardActions = KeyboardActions(
                onSend = {
                    if (canSend) {
                        onSend()
                    }
                }
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = surfaceColor,
                unfocusedContainerColor = surfaceColor,
                focusedBorderColor = primaryColor,
                unfocusedBorderColor = borderColor,
                focusedTextColor = textColor,
                unfocusedTextColor = textColor,
                cursorColor = primaryColor
            )
        )

        IconButton(
            onClick = onSend,
            enabled = canSend,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(
                    if (canSend) primaryColor else primaryColor.copy(alpha = 0.25f)
                )
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Send,
                contentDescription = "Send message",
                tint = if (canSend) {
                    if (isDarkMode) Color(0xFF241934) else Color.White
                } else {
                    textColor.copy(alpha = 0.45f)
                },
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun ConversationBubble(
    message: AssistantMessage,
    botName: String,
    isDarkMode: Boolean,
    surfaceColor: Color,
    primaryColor: Color,
    textColor: Color,
    borderColor: Color,
    isSendingRequest: Boolean,
    onSendPrompt: (String) -> Unit,
    onOpenProviderUrl: (ProviderActionLink) -> Unit
) {
    val isUser = message.role == MessageRole.USER
    Column(
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
        ) {
            Surface(
                modifier = Modifier.widthIn(max = 300.dp),
                shape = RoundedCornerShape(
                    topStart = 18.dp,
                    topEnd = 18.dp,
                    bottomStart = if (isUser) 18.dp else 4.dp,
                    bottomEnd = if (isUser) 4.dp else 18.dp
                ),
                color = if (isUser) {
                    primaryColor
                } else {
                    surfaceColor
                },
                border = if (isUser) null else BorderStroke(1.dp, borderColor),
                tonalElevation = 1.dp
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = if (isUser) "You" else botName,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isUser) {
                            if (isDarkMode) Color(0xFF241934) else Color.White.copy(alpha = 0.9f)
                        } else {
                            primaryColor
                        }
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = message.text,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        color = if (isUser) {
                            if (isDarkMode) Color(0xFF241934) else Color.White
                        } else {
                            textColor
                        }
                    )
                }
            }
        }

        if (!isUser && message.richPayload != null && message.richPayload.hasAnyVisualContent) {
            AssistantRichPayloadView(
                payload = message.richPayload,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                primaryColor = primaryColor,
                textColor = textColor,
                borderColor = borderColor,
                isSendingRequest = isSendingRequest,
                onSendPrompt = onSendPrompt,
                onOpenProviderUrl = onOpenProviderUrl
            )
        }
    }
}

@Composable
private fun VoiceControlDock(
    uiState: VoiceAssistantUiState,
    isDarkMode: Boolean,
    primaryColor: Color,
    textColor: Color,
    onMicClick: () -> Unit,
    onCancelListening: () -> Unit,
    onStopSpeaking: () -> Unit
) {
    val pulseTransition = rememberInfiniteTransition(label = "micPulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 650),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    val isListening = uiState.phase == AssistantPhase.LISTENING
    val isThinking = uiState.phase == AssistantPhase.THINKING
    val isSpeaking = uiState.phase == AssistantPhase.SPEAKING

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isListening) {
            OutlinedButton(
                onClick = onCancelListening,
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(1.dp, primaryColor)
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Cancel listening",
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Cancel")
            }
            Spacer(modifier = Modifier.width(16.dp))
        }

        Box(
            contentAlignment = Alignment.Center
        ) {
            if (isListening) {
                Box(
                    modifier = Modifier
                        .size(82.dp)
                        .scale(pulseScale)
                        .clip(CircleShape)
                        .background(primaryColor.copy(alpha = 0.24f))
                )
            }

            Button(
                onClick = onMicClick,
                enabled = !isThinking,
                modifier = Modifier.size(68.dp),
                shape = CircleShape,
                contentPadding = PaddingValues(0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = when {
                        isListening -> Color(0xFFD84B7A)
                        else -> primaryColor
                    },
                    contentColor = if (isDarkMode && !isListening) Color(0xFF241934) else Color.White
                )
            ) {
                when {
                    isThinking -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(26.dp),
                            strokeWidth = 3.dp,
                            color = if (isDarkMode) Color(0xFF241934) else Color.White
                        )
                    }
                    isListening -> {
                        Icon(
                            imageVector = Icons.Filled.Stop,
                            contentDescription = "Stop listening",
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    else -> {
                        Icon(
                            imageVector = Icons.Filled.Mic,
                            contentDescription = "Start talking",
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }
            }
        }

        if (isSpeaking) {
            Spacer(modifier = Modifier.width(16.dp))
            OutlinedButton(
                onClick = onStopSpeaking,
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(1.dp, primaryColor)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.VolumeOff,
                    contentDescription = "Stop speaking",
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Stop")
            }
        }
    }

    Text(
        text = when {
            isListening -> "Listening... tap Cancel or Stop when done"
            isThinking -> "${uiState.voiceSettings.botName} is working on your response, please wait..."
            isSpeaking -> "Speaking reply · tap Mic to interrupt or Stop"
            uiState.micPermissionState == MicPermissionState.PERMANENTLY_DENIED ->
                "Tap Mic to open App Settings and enable Microphone"
            else -> "Tap Mic to speak or type above"
        },
        modifier = Modifier.fillMaxWidth(),
        textAlign = TextAlign.Center,
        fontSize = 11.sp,
        color = textColor.copy(alpha = 0.65f)
    )
}

private fun statusLabelFor(state: VoiceAssistantUiState): String = when (state.phase) {
    AssistantPhase.IDLE -> "Ready to chat, ${state.voiceSettings.userNickname}"
    AssistantPhase.LISTENING -> "Listening to you..."
    AssistantPhase.THINKING -> "Finding live results, please wait..."
    AssistantPhase.SPEAKING -> "${state.voiceSettings.botName} is speaking..."
    AssistantPhase.HAPPY -> "Happy to chat!"
    AssistantPhase.ERROR -> "Couldn't complete that turn"
}

private fun openAppSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(intent)
    } catch (_: Exception) {
    }
}

private fun openProviderUrl(context: Context, rawUrl: String): Boolean {
    return openOfficialCustomTab(context, rawUrl)
}

/**
 * Opens [rawUrl] inside a specific provider app (e.g. Zepto product search for
 * "buy 500ml milk on Zepto") so checkout/payment stays in that app — the
 * platform shows its own payment QR there. Returns false when the app is not
 * installed or cannot handle the link, letting callers fall back gracefully.
 */
private fun openProviderInApp(context: Context, rawUrl: String, packageName: String): Boolean {
    val uri = try {
        Uri.parse(rawUrl.trim())
    } catch (_: Exception) {
        return false
    }
    val scheme = uri.scheme?.lowercase()
    if (scheme != "https" && scheme != "http") return false
    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
        setPackage(packageName)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }
}
