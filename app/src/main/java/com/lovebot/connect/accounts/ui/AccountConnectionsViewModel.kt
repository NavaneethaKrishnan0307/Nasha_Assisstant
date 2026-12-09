package com.lovebot.connect.accounts.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.lovebot.connect.accounts.model.AccountConnectionsSummary
import com.lovebot.connect.accounts.model.AccountDataAccessStatus
import com.lovebot.connect.accounts.model.AccountConnectionStatus
import com.lovebot.connect.accounts.model.ConnectedAccountProvider
import com.lovebot.connect.accounts.model.defaultFallbackProviders
import com.lovebot.connect.accounts.network.AccountApiOutcome
import com.lovebot.connect.accounts.network.AccountConnectionsApiService
import com.lovebot.connect.accounts.network.AccountConnectionsGateway
import com.lovebot.connect.assistant.repository.hasActiveInternetConnection
import com.lovebot.connect.assistant.voice.SharedPrefsVoiceSettingsProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class AccountConnectionsUiState(
    val isLoading: Boolean = false,
    val busyProviderId: String? = null,
    val providers: List<ConnectedAccountProvider> = defaultFallbackProviders(),
    val summary: AccountConnectionsSummary = AccountConnectionsSummary(
        totalProviders = 8,
        connectedCount = 0,
        apiAvailableCount = 0
    ),
    val lastSyncedAt: String? = null,
    val pendingLoginProvider: ConnectedAccountProvider? = null,
    val awaitingReturnConfirmation: Boolean = false,
    val expandedInfoProviderId: String? = null,
    val statusBanner: String? = null,
    val errorMessage: String? = null
)

class AccountConnectionsViewModel(
    private val gateway: AccountConnectionsGateway,
    private val profileId: String,
    private val deviceSecret: String,
    private val isNetworkAvailable: () -> Boolean = { true }
) : ViewModel() {

    private val _uiState = MutableStateFlow(AccountConnectionsUiState())
    val uiState: StateFlow<AccountConnectionsUiState> = _uiState.asStateFlow()

    private var activeLoginStateToken: String? = null

    fun loadAccounts() {
        if (!isNetworkAvailable()) {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    errorMessage = "No internet connection. Showing offline provider capabilities."
                )
            }
            return
        }

        _uiState.update { it.copy(isLoading = true, errorMessage = null) }
        viewModelScope.launch {
            when (val res = gateway.fetchAccounts(profileId, deviceSecret)) {
                is AccountApiOutcome.Success -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            providers = res.data.providers.ifEmpty { defaultFallbackProviders() },
                            summary = res.data.summary,
                            lastSyncedAt = res.data.checkedAt,
                            errorMessage = null
                        )
                    }
                }
                is AccountApiOutcome.Failure -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = res.message
                        )
                    }
                }
            }
        }
    }

    fun startProviderLogin(
        provider: ConnectedAccountProvider,
        onLaunchBrowser: (String) -> Boolean
    ) {
        if (!isNetworkAvailable()) {
            _uiState.update {
                it.copy(errorMessage = "Internet connection is required to connect ${provider.name}.")
            }
            return
        }

        val stateToken = UUID.randomUUID().toString()
        activeLoginStateToken = stateToken
        _uiState.update {
            it.copy(
                busyProviderId = provider.provider,
                errorMessage = null,
                statusBanner = null
            )
        }

        viewModelScope.launch {
            when (val res = gateway.startConnect(profileId, deviceSecret, provider.provider, stateToken)) {
                is AccountApiOutcome.Success -> {
                    val updated = res.data
                    replaceProvider(updated)
                    val launched = onLaunchBrowser(updated.officialLoginUrl)
                    if (launched) {
                        _uiState.update {
                            it.copy(
                                busyProviderId = null,
                                pendingLoginProvider = updated,
                                awaitingReturnConfirmation = false,
                                statusBanner = "Opened ${updated.name} official sign-in in Chrome Custom Tabs."
                            )
                        }
                    } else {
                        activeLoginStateToken = null
                        _uiState.update {
                            it.copy(
                                busyProviderId = null,
                                pendingLoginProvider = null,
                                awaitingReturnConfirmation = false,
                                errorMessage = "No browser or Chrome Custom Tab handler was found on this device."
                            )
                        }
                    }
                }
                is AccountApiOutcome.Failure -> {
                    activeLoginStateToken = null
                    _uiState.update {
                        it.copy(
                            busyProviderId = null,
                            errorMessage = res.message
                        )
                    }
                }
            }
        }
    }

    fun onReturnedFromCustomTab() {
        _uiState.update { state ->
            if (state.pendingLoginProvider != null) {
                state.copy(awaitingReturnConfirmation = true)
            } else {
                state
            }
        }
    }

    fun confirmLoginResult(completed: Boolean) {
        val pending = _uiState.value.pendingLoginProvider ?: return
        val stateToken = activeLoginStateToken.orEmpty()
        activeLoginStateToken = null

        _uiState.update {
            it.copy(
                busyProviderId = pending.provider,
                awaitingReturnConfirmation = false,
                pendingLoginProvider = null,
                errorMessage = null
            )
        }

        viewModelScope.launch {
            val res = if (completed) {
                gateway.completeConnect(
                    profileId = profileId,
                    deviceSecret = deviceSecret,
                    provider = pending.provider,
                    state = stateToken,
                    verifiedLogin = true
                )
            } else {
                gateway.disconnectAccount(
                    profileId = profileId,
                    deviceSecret = deviceSecret,
                    provider = pending.provider
                )
            }

            when (res) {
                is AccountApiOutcome.Success -> {
                    replaceProvider(res.data)
                    val msg = if (completed) {
                        "${res.data.name} sign-in recorded (${res.data.connectionStatus.displayLabel}). Data access remains ${res.data.dataAccessStatus.displayLabel}."
                    } else {
                        "Cancelled sign-in for ${res.data.name}."
                    }
                    _uiState.update {
                        it.copy(
                            busyProviderId = null,
                            statusBanner = msg
                        )
                    }
                }
                is AccountApiOutcome.Failure -> {
                    _uiState.update {
                        it.copy(
                            busyProviderId = null,
                            errorMessage = res.message
                        )
                    }
                }
            }
        }
    }

    fun disconnect(provider: ConnectedAccountProvider) {
        if (!isNetworkAvailable()) {
            _uiState.update {
                it.copy(errorMessage = "Internet connection is required to disconnect ${provider.name}.")
            }
            return
        }

        _uiState.update {
            it.copy(
                busyProviderId = provider.provider,
                errorMessage = null,
                statusBanner = null
            )
        }

        viewModelScope.launch {
            when (val res = gateway.disconnectAccount(profileId, deviceSecret, provider.provider)) {
                is AccountApiOutcome.Success -> {
                    replaceProvider(res.data)
                    _uiState.update {
                        it.copy(
                            busyProviderId = null,
                            statusBanner = "Disconnected ${res.data.name}."
                        )
                    }
                }
                is AccountApiOutcome.Failure -> {
                    _uiState.update {
                        it.copy(
                            busyProviderId = null,
                            errorMessage = res.message
                        )
                    }
                }
            }
        }
    }

    fun toggleInfoExpanded(providerId: String) {
        _uiState.update { state ->
            state.copy(
                expandedInfoProviderId = if (state.expandedInfoProviderId == providerId) null else providerId
            )
        }
    }

    fun dismissMessages() {
        _uiState.update { it.copy(errorMessage = null, statusBanner = null) }
    }

    private fun replaceProvider(updated: ConnectedAccountProvider) {
        _uiState.update { state ->
            val nextList = state.providers.map {
                if (it.provider == updated.provider) updated else it
            }
            val nextSummary = AccountConnectionsSummary(
                totalProviders = nextList.size,
                connectedCount = nextList.count { it.connectionStatus == AccountConnectionStatus.LOGIN_COMPLETED },
                apiAvailableCount = nextList.count { it.dataAccessStatus == AccountDataAccessStatus.API_ACCESS_AVAILABLE }
            )
            state.copy(providers = nextList, summary = nextSummary)
        }
    }

    companion object {
        fun provideFactory(context: Context): ViewModelProvider.Factory {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(
                SharedPrefsVoiceSettingsProvider.PREFS_NAME,
                Context.MODE_PRIVATE
            )
            val settingsProvider = SharedPrefsVoiceSettingsProvider(prefs)
            val profileId = settingsProvider.getOrCreateProfileId()
            val deviceSecret = settingsProvider.getOrCreateDeviceSecret()
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return AccountConnectionsViewModel(
                        gateway = AccountConnectionsApiService(),
                        profileId = profileId,
                        deviceSecret = deviceSecret,
                        isNetworkAvailable = { appContext.hasActiveInternetConnection() }
                    ) as T
                }
            }
        }
    }
}
