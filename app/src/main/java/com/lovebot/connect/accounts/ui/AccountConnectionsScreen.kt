package com.lovebot.connect.accounts.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ConfirmationNumber
import androidx.compose.material.icons.filled.DirectionsBus
import androidx.compose.material.icons.filled.DirectionsTransit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.LocalGroceryStore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.ShoppingBasket
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lovebot.connect.accounts.model.AccountAuthorizationStatus
import com.lovebot.connect.accounts.model.AccountConnectionStatus
import com.lovebot.connect.accounts.model.AccountDataAccessStatus
import com.lovebot.connect.accounts.model.ConnectedAccountProvider
import com.lovebot.connect.accounts.model.ProviderCategory

@Composable
fun AccountConnectionsScreen(
    isDarkMode: Boolean,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val viewModel: AccountConnectionsViewModel = viewModel(
        factory = androidx.compose.runtime.remember(context) {
            AccountConnectionsViewModel.provideFactory(context)
        }
    )
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.loadAccounts()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onReturnedFromCustomTab()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    BackHandler {
        onBackClick()
    }

    val backgroundColor = if (isDarkMode) Color(0xFF171321) else Color(0xFFF5F0FF)
    val surfaceColor = if (isDarkMode) Color(0xFF292337) else Color.White
    val accentBg = if (isDarkMode) Color(0xFF352A48) else Color(0xFFE9DDFF)
    val primaryColor = MaterialTheme.colorScheme.primary
    val textColor = MaterialTheme.colorScheme.onBackground
    val mutedText = textColor.copy(alpha = 0.70f)
    val borderColor = if (isDarkMode) Color(0xFF483A5D) else Color(0xFFE2D6F5)

    val grouped = androidx.compose.runtime.remember(uiState.providers) {
        ProviderCategory.entries.mapNotNull { cat ->
            val items = uiState.providers.filter { it.category == cat }
            if (items.isEmpty()) null else cat to items
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // Header matching VoiceAssistantScreen / LoveBotConnect theme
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
                        text = "Account Connections",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                    Text(
                        text = "Official browser sign-in & API access status",
                        fontSize = 12.sp,
                        color = primaryColor
                    )
                }
            }

            IconButton(
                onClick = { viewModel.loadAccounts() },
                enabled = !uiState.isLoading
            ) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = "Refresh accounts",
                    tint = primaryColor
                )
            }
        }

        if (uiState.isLoading) {
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp)),
                color = primaryColor
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Summary + Honesty Overview Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = accentBg),
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.VerifiedUser,
                            contentDescription = null,
                            tint = primaryColor,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "${uiState.summary.connectedCount} / ${uiState.summary.totalProviders} Signed In",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = surfaceColor
                    ) {
                        Text(
                            text = "API Access: ${uiState.summary.apiAvailableCount} / ${uiState.summary.totalProviders}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = primaryColor,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                Text(
                    text = "Sign-in opens the provider's official login page in Chrome Custom Tabs. Completing browser login never fakes backend API access—live prices and seat maps require official partner credentials.",
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = mutedText
                )
            }
        }

        // Pending Chrome Custom Tab confirmation banner
        val pending = uiState.pendingLoginProvider
        AnimatedVisibility(visible = pending != null && uiState.awaitingReturnConfirmation) {
            if (pending != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = surfaceColor),
                    border = BorderStroke(1.dp, primaryColor)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Finished signing in to ${pending.name}?",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )
                        Text(
                            text = "Confirm only if you completed login in Chrome Custom Tabs. LoveBotConnect stores your signed-in status without reading your password or cookies.",
                            fontSize = 12.sp,
                            color = mutedText
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.confirmLoginResult(completed = false) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, borderColor)
                            ) {
                                Text("Not Yet", fontSize = 12.sp)
                            }
                            Button(
                                onClick = { viewModel.confirmLoginResult(completed = true) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = primaryColor)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Yes, Signed In", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        // Error or Status Banner
        val bannerMessage = uiState.errorMessage ?: uiState.statusBanner
        val isErrorBanner = uiState.errorMessage != null
        AnimatedVisibility(visible = bannerMessage != null) {
            if (bannerMessage != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isErrorBanner) {
                            if (isDarkMode) Color(0xFF3E2335) else Color(0xFFFFEFF4)
                        } else {
                            surfaceColor
                        }
                    ),
                    border = BorderStroke(
                        1.dp,
                        if (isErrorBanner) {
                            if (isDarkMode) Color(0xFF8C4A6E) else Color(0xFFE5A5BD)
                        } else {
                            borderColor
                        }
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (isErrorBanner) Icons.Filled.WarningAmber else Icons.Filled.Info,
                            contentDescription = null,
                            tint = if (isErrorBanner) {
                                if (isDarkMode) Color(0xFFFFB4CC) else Color(0xFFB3265A)
                            } else {
                                primaryColor
                            },
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = bannerMessage,
                            modifier = Modifier.weight(1f),
                            fontSize = 12.sp,
                            color = textColor
                        )
                        IconButton(
                            onClick = { viewModel.dismissMessages() },
                            modifier = Modifier.size(26.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Dismiss",
                                tint = mutedText,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 16.dp)
        ) {
            grouped.forEach { (category, categoryProviders) ->
                item(key = "header_${category.raw}") {
                    Text(
                        text = category.title.uppercase(),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryColor,
                        letterSpacing = 0.8.sp,
                        modifier = Modifier.padding(top = 4.dp, start = 4.dp)
                    )
                }

                items(
                    items = categoryProviders,
                    key = { it.provider }
                ) { provider ->
                    AccountProviderCard(
                        provider = provider,
                        isBusy = uiState.busyProviderId == provider.provider,
                        isInfoExpanded = uiState.expandedInfoProviderId == provider.provider,
                        isDarkMode = isDarkMode,
                        surfaceColor = surfaceColor,
                        primaryColor = primaryColor,
                        textColor = textColor,
                        mutedText = mutedText,
                        borderColor = borderColor,
                        onToggleInfo = { viewModel.toggleInfoExpanded(provider.provider) },
                        onConnect = {
                            viewModel.startProviderLogin(provider) { loginUrl ->
                                openOfficialCustomTab(context, loginUrl)
                            }
                        },
                        onDisconnect = { viewModel.disconnect(provider) },
                        onOpenWebsite = {
                            openOfficialCustomTab(context, provider.officialUrl)
                        }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountProviderCard(
    provider: ConnectedAccountProvider,
    isBusy: Boolean,
    isInfoExpanded: Boolean,
    isDarkMode: Boolean,
    surfaceColor: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    onToggleInfo: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onOpenWebsite: () -> Unit
) {
    val (brandIcon, brandBg, brandTint) = providerVisualSpec(provider.provider, isDarkMode)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, borderColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Top Row: Platform Logo + Name + Info toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(brandBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = brandIcon,
                        contentDescription = provider.name,
                        tint = brandTint,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = provider.name,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${provider.categoryLabel} · ${provider.loginMethod.label}",
                        fontSize = 11.sp,
                        color = mutedText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = onToggleInfo,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Info,
                        contentDescription = "Provider capability details",
                        tint = primaryColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // Explicit Honest Status Pills (Login, Authorization, Data Access)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StatusBadge(
                    label = "Login: ${provider.connectionStatus.raw}",
                    colors = loginStatusColors(provider.connectionStatus, isDarkMode)
                )
                StatusBadge(
                    label = provider.authorizationStatus.raw,
                    colors = if (provider.authorizationStatus == AccountAuthorizationStatus.AUTHORIZATION_SUPPORTED) {
                        badgeColors(isDarkMode, positive = true)
                    } else {
                        badgeColors(isDarkMode, neutral = true)
                    }
                )
                StatusBadge(
                    label = provider.dataAccessStatus.raw,
                    colors = if (provider.dataAccessStatus == AccountDataAccessStatus.API_ACCESS_AVAILABLE) {
                        badgeColors(isDarkMode, positive = true)
                    } else {
                        badgeColors(isDarkMode, warning = true)
                    }
                )
            }

            // Last connection check timestamp + error if any
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Filled.Schedule,
                    contentDescription = null,
                    tint = mutedText,
                    modifier = Modifier.size(13.dp)
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = provider.lastCheckedAt?.let { "Last check: ${formatShortTimestamp(it)}" }
                        ?: "Last check: Not checked yet",
                    fontSize = 11.sp,
                    color = mutedText
                )
            }

            if (!provider.lastError.isNullOrBlank()) {
                Text(
                    text = provider.lastError,
                    fontSize = 11.sp,
                    color = if (isDarkMode) Color(0xFFFFB4CC) else Color(0xFFB3265A)
                )
            }

            AnimatedVisibility(visible = isInfoExpanded && provider.honestyNote.isNotBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HorizontalDivider(color = borderColor)
                    Text(
                        text = provider.honestyNote,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = mutedText
                    )
                }
            }

            // Action Buttons: Connect / Reconnect, Disconnect, Open Official Website
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val connectLabel = when (provider.connectionStatus) {
                    AccountConnectionStatus.LOGIN_COMPLETED -> "Reconnect"
                    AccountConnectionStatus.LOGIN_IN_PROGRESS -> "Resume Login"
                    AccountConnectionStatus.SESSION_EXPIRED -> "Re-sign In"
                    else -> "Connect Account"
                }

                Button(
                    onClick = onConnect,
                    enabled = !isBusy,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryColor)
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = if (isDarkMode) Color(0xFF241934) else Color.White
                        )
                    } else {
                        Text(
                            text = connectLabel,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }

                if (provider.canDisconnect) {
                    OutlinedButton(
                        onClick = onDisconnect,
                        enabled = !isBusy,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        border = BorderStroke(1.dp, borderColor)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.LinkOff,
                            contentDescription = "Disconnect Account",
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Disconnect", fontSize = 11.sp)
                    }
                }
            }

            TextButton(
                onClick = onOpenWebsite,
                modifier = Modifier.align(Alignment.End),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = primaryColor,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "Open Official Website",
                    fontSize = 12.sp,
                    color = primaryColor,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun StatusBadge(
    label: String,
    colors: Pair<Color, Color>
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = colors.first
    ) {
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.second,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

private fun loginStatusColors(
    status: AccountConnectionStatus,
    isDarkMode: Boolean
): Pair<Color, Color> = when (status) {
    AccountConnectionStatus.LOGIN_COMPLETED -> badgeColors(isDarkMode, positive = true)
    AccountConnectionStatus.LOGIN_IN_PROGRESS -> badgeColors(isDarkMode, accent = true)
    AccountConnectionStatus.SESSION_EXPIRED -> badgeColors(isDarkMode, warning = true)
    AccountConnectionStatus.CONNECTION_ERROR -> badgeColors(isDarkMode, error = true)
    AccountConnectionStatus.NOT_CONNECTED -> badgeColors(isDarkMode, neutral = true)
}

private fun badgeColors(
    isDarkMode: Boolean,
    positive: Boolean = false,
    accent: Boolean = false,
    warning: Boolean = false,
    error: Boolean = false,
    neutral: Boolean = false
): Pair<Color, Color> = when {
    positive -> if (isDarkMode) Color(0xFF1F3D2F) to Color(0xFF9DF0C1) else Color(0xFFE3F7EC) to Color(0xFF13683B)
    accent -> if (isDarkMode) Color(0xFF352A48) to Color(0xFFD8C2FF) else Color(0xFFE9DDFF) to Color(0xFF53338D)
    warning -> if (isDarkMode) Color(0xFF3E301D) to Color(0xFFFFD89A) else Color(0xFFFFF4E0) to Color(0xFF8A5300)
    error -> if (isDarkMode) Color(0xFF3E2335) to Color(0xFFFFB4CC) else Color(0xFFFFEFF4) to Color(0xFF8B1E47)
    neutral -> if (isDarkMode) Color(0xFF332D42) to Color(0xFFD5CCE6) else Color(0xFFF0ECF7) to Color(0xFF574B6E)
    else -> if (isDarkMode) Color(0xFF332D42) to Color(0xFFD5CCE6) else Color(0xFFF0ECF7) to Color(0xFF574B6E)
}

private data class ProviderVisualSpec(
    val icon: ImageVector,
    val bg: Color,
    val tint: Color
)

private fun providerVisualSpec(providerId: String, isDarkMode: Boolean): ProviderVisualSpec =
    when (providerId) {
        "amazon" -> ProviderVisualSpec(
            Icons.Filled.ShoppingBag,
            if (isDarkMode) Color(0xFF3E301D) else Color(0xFFFFF3E0),
            if (isDarkMode) Color(0xFFFFB74D) else Color(0xFFE65100)
        )
        "flipkart" -> ProviderVisualSpec(
            Icons.Filled.Storefront,
            if (isDarkMode) Color(0xFF1E324A) else Color(0xFFE3F2FD),
            if (isDarkMode) Color(0xFF90CAF9) else Color(0xFF1565C0)
        )
        "blinkit" -> ProviderVisualSpec(
            Icons.Filled.Bolt,
            if (isDarkMode) Color(0xFF3A341A) else Color(0xFFFFFDE7),
            if (isDarkMode) Color(0xFFFFEE58) else Color(0xFFF9A825)
        )
        "zepto" -> ProviderVisualSpec(
            Icons.Filled.LocalGroceryStore,
            if (isDarkMode) Color(0xFF35244A) else Color(0xFFF3E5F5),
            if (isDarkMode) Color(0xFFCE93D8) else Color(0xFF7B1FA2)
        )
        "swiggy_instamart" -> ProviderVisualSpec(
            Icons.Filled.ShoppingBasket,
            if (isDarkMode) Color(0xFF42291E) else Color(0xFFFBE9E7),
            if (isDarkMode) Color(0xFFFFAB91) else Color(0xFFD84315)
        )
        "bookmyshow" -> ProviderVisualSpec(
            Icons.Filled.ConfirmationNumber,
            if (isDarkMode) Color(0xFF43212C) else Color(0xFFFFEBEE),
            if (isDarkMode) Color(0xFFEF9A9A) else Color(0xFFC62828)
        )
        "irctc" -> ProviderVisualSpec(
            Icons.Filled.DirectionsTransit,
            if (isDarkMode) Color(0xFF1C3645) else Color(0xFFE1F5FE),
            if (isDarkMode) Color(0xFF81D4FA) else Color(0xFF0277BD)
        )
        else -> ProviderVisualSpec(
            Icons.Filled.DirectionsBus,
            if (isDarkMode) Color(0xFF422127) else Color(0xFFFFEBEE),
            if (isDarkMode) Color(0xFFE57373) else Color(0xFFB71C1C)
        )
    }

private fun formatShortTimestamp(iso: String): String {
    return iso.replace("T", " ").substringBefore(".").let {
        if (it.length > 16) it.substring(0, 16) + " UTC" else "$it UTC"
    }
}

/**
 * Opens official provider URLs via Chrome Custom Tabs (falling back cleanly to browser).
 * Uses standard Custom Tabs Intent extras with no extra Gradle dependency or cookie interception.
 */
fun openOfficialCustomTab(context: Context, rawUrl: String): Boolean {
    val uri = try {
        Uri.parse(rawUrl.trim())
    } catch (_: Exception) {
        return false
    }
    val scheme = uri.scheme?.lowercase()
    if (scheme != "https" && scheme != "http") return false

    val customTabExtras = Bundle().apply {
        putBinder("android.support.customtabs.extra.SESSION", null)
        putInt("android.support.customtabs.extra.TOOLBAR_COLOR", 0xFF9870D8.toInt())
    }
    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
        putExtras(customTabExtras)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }
}
