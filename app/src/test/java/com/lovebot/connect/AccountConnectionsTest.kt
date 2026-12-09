package com.lovebot.connect

import com.lovebot.connect.accounts.model.AccountAuthorizationStatus
import com.lovebot.connect.accounts.model.AccountConnectionStatus
import com.lovebot.connect.accounts.model.AccountConnectionsSnapshot
import com.lovebot.connect.accounts.model.AccountConnectionsSummary
import com.lovebot.connect.accounts.model.AccountDataAccessStatus
import com.lovebot.connect.accounts.model.ConnectedAccountProvider
import com.lovebot.connect.accounts.model.ProviderCategory
import com.lovebot.connect.accounts.model.ProviderLoginMethod
import com.lovebot.connect.accounts.model.defaultFallbackProviders
import com.lovebot.connect.accounts.model.parseAccountConnectionsSnapshot
import com.lovebot.connect.accounts.network.AccountApiOutcome
import com.lovebot.connect.accounts.network.AccountConnectionsApiService
import com.lovebot.connect.accounts.network.AccountConnectionsGateway
import com.lovebot.connect.accounts.ui.AccountConnectionsViewModel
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
class AccountConnectionsTest {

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
    fun parseAccountConnectionsSnapshot_neverEquatesLoginCompletedWithApiAccessAvailable() {
        val raw = """
            {
              "ok": true,
              "profileId": "profile-123",
              "checkedAt": "2026-12-08T01:30:00Z",
              "summary": { "totalProviders": 2, "connectedCount": 1, "apiAvailableCount": 0 },
              "providers": [
                {
                  "provider": "irctc",
                  "name": "IRCTC",
                  "category": "TRAIN",
                  "categoryLabel": "Train",
                  "officialUrl": "https://www.irctc.co.in/nget/train-search",
                  "officialLoginUrl": "https://www.irctc.co.in/nget/train-search",
                  "loginMethod": "CUSTOM_TAB",
                  "connectionStatus": "LOGIN_COMPLETED",
                  "authorizationStatus": "AUTHORIZATION_NOT_SUPPORTED",
                  "dataAccessStatus": "API_ACCESS_AVAILABLE",
                  "capabilities": {
                    "loginSupported": true,
                    "oauthSupported": false,
                    "embeddedWebViewPermitted": false,
                    "officialApiSupported": false
                  }
                },
                {
                  "provider": "amazon",
                  "name": "Amazon India",
                  "category": "SHOPPING",
                  "officialUrl": "https://www.amazon.in/",
                  "officialLoginUrl": "https://www.amazon.in/ap/signin",
                  "loginMethod": "CUSTOM_TAB",
                  "connectionStatus": "NOT_CONNECTED",
                  "authorizationStatus": "AUTHORIZATION_NOT_SUPPORTED",
                  "dataAccessStatus": "API_ACCESS_NOT_AVAILABLE",
                  "capabilities": {
                    "loginSupported": true,
                    "oauthSupported": false,
                    "embeddedWebViewPermitted": false,
                    "officialApiSupported": false
                  }
                }
              ]
            }
        """.trimIndent()

        val snapshot = parseAccountConnectionsSnapshot(JSONObject(raw))
        assertEquals(2, snapshot.providers.size)

        val irctc = snapshot.providers[0]
        assertEquals(AccountConnectionStatus.LOGIN_COMPLETED, irctc.connectionStatus)
        assertEquals(AccountAuthorizationStatus.AUTHORIZATION_NOT_SUPPORTED, irctc.authorizationStatus)
        // Guard prevents API_ACCESS_AVAILABLE when officialApiSupported == false
        assertEquals(AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE, irctc.dataAccessStatus)
        assertEquals(ProviderCategory.TRAIN, irctc.category)
        assertEquals(ProviderLoginMethod.CUSTOM_TAB, irctc.loginMethod)
        assertTrue(irctc.canDisconnect)
    }

    @Test
    fun defaultFallbackProviders_includesAllEightPlatforms() {
        val defaults = defaultFallbackProviders()
        val ids = defaults.map { it.provider }.toSet()
        assertEquals(
            setOf("amazon", "flipkart", "blinkit", "zepto", "swiggy_instamart", "bookmyshow", "irctc", "redbus"),
            ids
        )
        assertTrue(defaults.all { it.connectionStatus == AccountConnectionStatus.NOT_CONNECTED })
        assertTrue(defaults.all { it.dataAccessStatus == AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE })
    }

    @Test
    fun apiService_completeConnectAndDisconnectFlowSendsAuthHeaders() = runTest {
        val server = MockWebServer()
        val listResponse = """
            {
              "ok": true,
              "profileId": "user-uuid-1",
              "checkedAt": "2026-12-08T01:40:00Z",
              "summary": { "totalProviders": 1, "connectedCount": 0, "apiAvailableCount": 0 },
              "providers": [
                {
                  "provider": "bookmyshow",
                  "name": "BookMyShow",
                  "category": "MOVIE_TICKETS",
                  "categoryLabel": "Movie Tickets",
                  "officialUrl": "https://in.bookmyshow.com/",
                  "officialLoginUrl": "https://in.bookmyshow.com/",
                  "loginMethod": "CUSTOM_TAB",
                  "connectionStatus": "NOT_CONNECTED",
                  "authorizationStatus": "AUTHORIZATION_NOT_SUPPORTED",
                  "dataAccessStatus": "API_ACCESS_NOT_AVAILABLE",
                  "capabilities": { "loginSupported": true, "oauthSupported": false, "embeddedWebViewPermitted": false, "officialApiSupported": false }
                }
              ]
            }
        """.trimIndent()
        val startResponse = """
            {
              "ok": true,
              "state": "abc",
              "account": {
                "provider": "bookmyshow",
                "name": "BookMyShow",
                "category": "MOVIE_TICKETS",
                "officialUrl": "https://in.bookmyshow.com/",
                "officialLoginUrl": "https://in.bookmyshow.com/",
                "loginMethod": "CUSTOM_TAB",
                "connectionStatus": "LOGIN_IN_PROGRESS",
                "authorizationStatus": "AUTHORIZATION_NOT_SUPPORTED",
                "dataAccessStatus": "API_ACCESS_NOT_AVAILABLE",
                "lastCheckedAt": "2026-12-08T01:40:10Z"
              }
            }
        """.trimIndent()
        val completeResponse = """
            {
              "ok": true,
              "account": {
                "provider": "bookmyshow",
                "name": "BookMyShow",
                "category": "MOVIE_TICKETS",
                "officialUrl": "https://in.bookmyshow.com/",
                "officialLoginUrl": "https://in.bookmyshow.com/",
                "loginMethod": "CUSTOM_TAB",
                "connectionStatus": "LOGIN_COMPLETED",
                "authorizationStatus": "AUTHORIZATION_NOT_SUPPORTED",
                "dataAccessStatus": "API_ACCESS_NOT_AVAILABLE",
                "lastCheckedAt": "2026-12-08T01:40:20Z"
              }
            }
        """.trimIndent()
        val disconnectResponse = """
            {
              "ok": true,
              "account": {
                "provider": "bookmyshow",
                "name": "BookMyShow",
                "category": "MOVIE_TICKETS",
                "officialUrl": "https://in.bookmyshow.com/",
                "officialLoginUrl": "https://in.bookmyshow.com/",
                "loginMethod": "CUSTOM_TAB",
                "connectionStatus": "NOT_CONNECTED",
                "authorizationStatus": "AUTHORIZATION_NOT_SUPPORTED",
                "dataAccessStatus": "API_ACCESS_NOT_AVAILABLE",
                "lastCheckedAt": "2026-12-08T01:40:30Z"
              }
            }
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(listResponse))
        server.enqueue(MockResponse().setResponseCode(200).setBody(startResponse))
        server.enqueue(MockResponse().setResponseCode(200).setBody(completeResponse))
        server.enqueue(MockResponse().setResponseCode(200).setBody(disconnectResponse))
        server.start()

        try {
            val api = AccountConnectionsApiService(baseEndpointUrl = server.url("/").toString())

            val fetched = api.fetchAccounts("user-uuid-1", "device-secret-1234567890")
            assertTrue(fetched is AccountApiOutcome.Success)
            assertEquals(1, (fetched as AccountApiOutcome.Success).data.providers.size)

            val getReq = server.takeRequest()
            assertEquals("GET", getReq.method)
            assertEquals("/accounts", getReq.path)
            assertEquals("user-uuid-1", getReq.getHeader("X-LoveBot-Profile-Id"))
            assertEquals("device-secret-1234567890", getReq.getHeader("X-LoveBot-Device-Secret"))

            val started = api.startConnect("user-uuid-1", "device-secret-1234567890", "bookmyshow", "st-1")
            assertTrue(started is AccountApiOutcome.Success)
            assertEquals(AccountConnectionStatus.LOGIN_IN_PROGRESS, (started as AccountApiOutcome.Success).data.connectionStatus)
            assertEquals("/accounts/connect", server.takeRequest().path)

            val completed = api.completeConnect("user-uuid-1", "device-secret-1234567890", "bookmyshow", "st-1", true)
            assertTrue(completed is AccountApiOutcome.Success)
            val acct = (completed as AccountApiOutcome.Success).data
            assertEquals(AccountConnectionStatus.LOGIN_COMPLETED, acct.connectionStatus)
            assertEquals(AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE, acct.dataAccessStatus)
            assertEquals("/accounts/connect", server.takeRequest().path)

            val disconnected = api.disconnectAccount("user-uuid-1", "device-secret-1234567890", "bookmyshow")
            assertTrue(disconnected is AccountApiOutcome.Success)
            assertEquals(AccountConnectionStatus.NOT_CONNECTED, (disconnected as AccountApiOutcome.Success).data.connectionStatus)
            assertEquals("/accounts/disconnect", server.takeRequest().path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun viewModel_transitionsThroughCustomTabConnectConfirmAndDisconnect() = runTest {
        val fakeGateway = FakeAccountConnectionsGateway()
        val vm = AccountConnectionsViewModel(
            gateway = fakeGateway,
            profileId = "user-uuid-1",
            deviceSecret = "device-secret-1234567890"
        )

        vm.loadAccounts()
        advanceUntilIdle()
        assertEquals(8, vm.uiState.value.providers.size)
        assertEquals(0, vm.uiState.value.summary.connectedCount)

        val bms = vm.uiState.value.providers.first { it.provider == "bookmyshow" }
        var launchedUrl: String? = null
        vm.startProviderLogin(bms) { url ->
            launchedUrl = url
            true
        }
        advanceUntilIdle()

        assertEquals("https://in.bookmyshow.com/", launchedUrl)
        assertNotNull(vm.uiState.value.pendingLoginProvider)
        assertEquals(
            AccountConnectionStatus.LOGIN_IN_PROGRESS,
            vm.uiState.value.providers.first { it.provider == "bookmyshow" }.connectionStatus
        )

        vm.onReturnedFromCustomTab()
        assertTrue(vm.uiState.value.awaitingReturnConfirmation)

        vm.confirmLoginResult(completed = true)
        advanceUntilIdle()

        assertNull(vm.uiState.value.pendingLoginProvider)
        assertFalse(vm.uiState.value.awaitingReturnConfirmation)
        val bmsAfterLogin = vm.uiState.value.providers.first { it.provider == "bookmyshow" }
        assertEquals(AccountConnectionStatus.LOGIN_COMPLETED, bmsAfterLogin.connectionStatus)
        assertEquals(AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE, bmsAfterLogin.dataAccessStatus)
        assertEquals(1, vm.uiState.value.summary.connectedCount)
        assertEquals(0, vm.uiState.value.summary.apiAvailableCount)

        vm.disconnect(bmsAfterLogin)
        advanceUntilIdle()

        assertEquals(
            AccountConnectionStatus.NOT_CONNECTED,
            vm.uiState.value.providers.first { it.provider == "bookmyshow" }.connectionStatus
        )
        assertEquals(0, vm.uiState.value.summary.connectedCount)
    }

    private class FakeAccountConnectionsGateway : AccountConnectionsGateway {
        private val items = defaultFallbackProviders().associateBy { it.provider }.toMutableMap()

        override suspend fun fetchAccounts(
            profileId: String,
            deviceSecret: String
        ): AccountApiOutcome<AccountConnectionsSnapshot> {
            val list = items.values.toList()
            return AccountApiOutcome.Success(
                AccountConnectionsSnapshot(
                    profileId = profileId,
                    checkedAt = "2026-12-08T01:40:00Z",
                    summary = AccountConnectionsSummary(
                        totalProviders = list.size,
                        connectedCount = list.count { it.connectionStatus == AccountConnectionStatus.LOGIN_COMPLETED },
                        apiAvailableCount = 0
                    ),
                    providers = list
                )
            )
        }

        override suspend fun startConnect(
            profileId: String,
            deviceSecret: String,
            provider: String,
            state: String
        ): AccountApiOutcome<ConnectedAccountProvider> {
            val updated = items.getValue(provider).copy(
                connectionStatus = AccountConnectionStatus.LOGIN_IN_PROGRESS,
                lastCheckedAt = "2026-12-08T01:40:10Z"
            )
            items[provider] = updated
            return AccountApiOutcome.Success(updated)
        }

        override suspend fun completeConnect(
            profileId: String,
            deviceSecret: String,
            provider: String,
            state: String,
            verifiedLogin: Boolean,
            errorMessage: String?
        ): AccountApiOutcome<ConnectedAccountProvider> {
            val updated = items.getValue(provider).copy(
                connectionStatus = if (verifiedLogin) {
                    AccountConnectionStatus.LOGIN_COMPLETED
                } else {
                    AccountConnectionStatus.CONNECTION_ERROR
                },
                dataAccessStatus = AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE,
                lastCheckedAt = "2026-12-08T01:40:20Z"
            )
            items[provider] = updated
            return AccountApiOutcome.Success(updated)
        }

        override suspend fun disconnectAccount(
            profileId: String,
            deviceSecret: String,
            provider: String
        ): AccountApiOutcome<ConnectedAccountProvider> {
            val updated = items.getValue(provider).copy(
                connectionStatus = AccountConnectionStatus.NOT_CONNECTED,
                lastCheckedAt = "2026-12-08T01:40:30Z"
            )
            items[provider] = updated
            return AccountApiOutcome.Success(updated)
        }
    }

    @Test
    fun apiService_surfacesUnauthorizedErrorsCleanly() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"ok":false,"error":"UNAUTHORIZED_PROFILE","message":"Forbidden profile"}""")
        )
        server.start()
        try {
            val api = AccountConnectionsApiService(baseEndpointUrl = server.url("/").toString())
            val res = api.fetchAccounts("user-1", "wrong-secret-00000000")
            assertTrue(res is AccountApiOutcome.Failure)
            val fail = res as AccountApiOutcome.Failure
            assertEquals(403, fail.code)
            assertEquals("Forbidden profile", fail.message)
        } finally {
            server.shutdown()
        }
    }
}
