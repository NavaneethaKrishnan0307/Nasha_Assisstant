package com.lovebot.connect.accounts.model

import org.json.JSONArray
import org.json.JSONObject

enum class AccountConnectionStatus(val raw: String, val displayLabel: String) {
    NOT_CONNECTED("NOT_CONNECTED", "NOT_CONNECTED"),
    LOGIN_IN_PROGRESS("LOGIN_IN_PROGRESS", "LOGIN_IN_PROGRESS"),
    LOGIN_COMPLETED("LOGIN_COMPLETED", "LOGIN_COMPLETED"),
    SESSION_EXPIRED("SESSION_EXPIRED", "SESSION_EXPIRED"),
    CONNECTION_ERROR("CONNECTION_ERROR", "CONNECTION_ERROR");

    companion object {
        fun fromRaw(raw: String?): AccountConnectionStatus = when (raw?.trim()?.uppercase()) {
            "LOGIN_IN_PROGRESS" -> LOGIN_IN_PROGRESS
            "LOGIN_COMPLETED" -> LOGIN_COMPLETED
            "SESSION_EXPIRED" -> SESSION_EXPIRED
            "CONNECTION_ERROR" -> CONNECTION_ERROR
            else -> NOT_CONNECTED
        }
    }
}

enum class AccountAuthorizationStatus(val raw: String, val displayLabel: String) {
    AUTHORIZATION_SUPPORTED("AUTHORIZATION_SUPPORTED", "AUTHORIZATION_SUPPORTED"),
    AUTHORIZATION_NOT_SUPPORTED("AUTHORIZATION_NOT_SUPPORTED", "AUTHORIZATION_NOT_SUPPORTED");

    companion object {
        fun fromRaw(raw: String?): AccountAuthorizationStatus = when (raw?.trim()?.uppercase()) {
            "AUTHORIZATION_SUPPORTED" -> AUTHORIZATION_SUPPORTED
            else -> AUTHORIZATION_NOT_SUPPORTED
        }
    }
}

enum class AccountDataAccessStatus(val raw: String, val displayLabel: String) {
    API_ACCESS_AVAILABLE("API_ACCESS_AVAILABLE", "API_ACCESS_AVAILABLE"),
    API_ACCESS_NOT_AVAILABLE("API_ACCESS_NOT_AVAILABLE", "API_ACCESS_NOT_AVAILABLE");

    companion object {
        fun fromRaw(raw: String?): AccountDataAccessStatus = when (raw?.trim()?.uppercase()) {
            "API_ACCESS_AVAILABLE" -> API_ACCESS_AVAILABLE
            else -> API_ACCESS_NOT_AVAILABLE
        }
    }
}

enum class ProviderCategory(val raw: String, val title: String) {
    SHOPPING("SHOPPING", "Shopping"),
    QUICK_COMMERCE("QUICK_COMMERCE", "Quick Commerce"),
    MOVIE_TICKETS("MOVIE_TICKETS", "Movie Tickets"),
    TRAIN("TRAIN", "Train"),
    BUS("BUS", "Bus");

    companion object {
        fun fromRaw(raw: String?): ProviderCategory = when (raw?.trim()?.uppercase()) {
            "QUICK_COMMERCE" -> QUICK_COMMERCE
            "MOVIE_TICKETS" -> MOVIE_TICKETS
            "TRAIN" -> TRAIN
            "BUS" -> BUS
            else -> SHOPPING
        }
    }
}

enum class ProviderLoginMethod(val raw: String, val label: String) {
    OAUTH2_PKCE("OAUTH2_PKCE", "Official OAuth 2.0 + PKCE"),
    CUSTOM_TAB("CUSTOM_TAB", "Chrome Custom Tab"),
    EMBEDDED_WEBVIEW("EMBEDDED_WEBVIEW", "Permitted Embedded WebView"),
    EXTERNAL_APP("EXTERNAL_APP", "Official App");

    companion object {
        fun fromRaw(raw: String?): ProviderLoginMethod = when (raw?.trim()?.uppercase()) {
            "OAUTH2_PKCE" -> OAUTH2_PKCE
            "EMBEDDED_WEBVIEW" -> EMBEDDED_WEBVIEW
            "EXTERNAL_APP" -> EXTERNAL_APP
            else -> CUSTOM_TAB
        }
    }
}

data class ProviderCapabilities(
    val loginSupported: Boolean = true,
    val oauthSupported: Boolean = false,
    val embeddedWebViewPermitted: Boolean = false,
    val officialApiSupported: Boolean = false,
    val livePriceSupported: Boolean = false,
    val stockCheckSupported: Boolean = false,
    val seatMapSupported: Boolean = false,
    val assistedBookingSupported: Boolean = true,
    val partnerApprovalRequired: Boolean = true
)

data class ConnectedAccountProvider(
    val provider: String,
    val name: String,
    val category: ProviderCategory,
    val categoryLabel: String,
    val officialUrl: String,
    val officialLoginUrl: String,
    val loginMethod: ProviderLoginMethod,
    val connectionStatus: AccountConnectionStatus,
    val authorizationStatus: AccountAuthorizationStatus,
    val dataAccessStatus: AccountDataAccessStatus,
    val capabilities: ProviderCapabilities = ProviderCapabilities(),
    val honestyNote: String = "",
    val connectedAt: String? = null,
    val lastCheckedAt: String? = null,
    val expiresAt: String? = null,
    val lastError: String? = null
) {
    val canDisconnect: Boolean
        get() = connectionStatus != AccountConnectionStatus.NOT_CONNECTED
}

data class AccountConnectionsSummary(
    val totalProviders: Int = 0,
    val connectedCount: Int = 0,
    val apiAvailableCount: Int = 0
)

data class AccountConnectionsSnapshot(
    val profileId: String = "",
    val checkedAt: String? = null,
    val summary: AccountConnectionsSummary = AccountConnectionsSummary(),
    val providers: List<ConnectedAccountProvider> = emptyList()
)

private fun JSONObject.optStringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val v = optString(key, "").trim()
    return if (v.isEmpty() || v.equals("null", ignoreCase = true)) null else v
}

fun parseConnectedAccountProvider(obj: JSONObject): ConnectedAccountProvider? {
    val providerId = obj.optStringOrNull("provider") ?: return null
    val name = obj.optStringOrNull("name") ?: providerId
    val category = ProviderCategory.fromRaw(obj.optStringOrNull("category"))
    val capObj = obj.optJSONObject("capabilities")
    val capabilities = if (capObj != null) {
        ProviderCapabilities(
            loginSupported = capObj.optBoolean("loginSupported", true),
            oauthSupported = capObj.optBoolean("oauthSupported", false),
            embeddedWebViewPermitted = capObj.optBoolean("embeddedWebViewPermitted", false),
            officialApiSupported = capObj.optBoolean("officialApiSupported", false),
            livePriceSupported = capObj.optBoolean("livePriceSupported", false),
            stockCheckSupported = capObj.optBoolean("stockCheckSupported", false),
            seatMapSupported = capObj.optBoolean("seatMapSupported", false),
            assistedBookingSupported = capObj.optBoolean("assistedBookingSupported", true),
            partnerApprovalRequired = capObj.optBoolean("partnerApprovalRequired", true)
        )
    } else {
        ProviderCapabilities()
    }

    val rawConnectionStatus = AccountConnectionStatus.fromRaw(obj.optStringOrNull("connectionStatus"))
    // Safety guard: never equate LOGIN_COMPLETED with API_ACCESS_AVAILABLE unless officialApiSupported is true
    val rawDataAccess = AccountDataAccessStatus.fromRaw(obj.optStringOrNull("dataAccessStatus"))
    val safeDataAccess = if (capabilities.officialApiSupported && rawDataAccess == AccountDataAccessStatus.API_ACCESS_AVAILABLE) {
        AccountDataAccessStatus.API_ACCESS_AVAILABLE
    } else {
        AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE
    }

    return ConnectedAccountProvider(
        provider = providerId,
        name = name,
        category = category,
        categoryLabel = obj.optStringOrNull("categoryLabel") ?: category.title,
        officialUrl = obj.optStringOrNull("officialUrl") ?: "https://www.google.com/",
        officialLoginUrl = obj.optStringOrNull("officialLoginUrl")
            ?: obj.optStringOrNull("officialUrl")
            ?: "https://www.google.com/",
        loginMethod = ProviderLoginMethod.fromRaw(obj.optStringOrNull("loginMethod")),
        connectionStatus = rawConnectionStatus,
        authorizationStatus = AccountAuthorizationStatus.fromRaw(obj.optStringOrNull("authorizationStatus")),
        dataAccessStatus = safeDataAccess,
        capabilities = capabilities,
        honestyNote = obj.optStringOrNull("honestyNote").orEmpty(),
        connectedAt = obj.optStringOrNull("connectedAt"),
        lastCheckedAt = obj.optStringOrNull("lastCheckedAt"),
        expiresAt = obj.optStringOrNull("expiresAt"),
        lastError = obj.optStringOrNull("lastError")
    )
}

fun parseAccountConnectionsSnapshot(json: JSONObject): AccountConnectionsSnapshot {
    val arr: JSONArray? = json.optJSONArray("providers")
    val providers = if (arr != null) {
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parseConnectedAccountProvider(obj)?.let(::add)
            }
        }
    } else emptyList()

    val summaryObj = json.optJSONObject("summary")
    val summary = if (summaryObj != null) {
        AccountConnectionsSummary(
            totalProviders = summaryObj.optInt("totalProviders", providers.size),
            connectedCount = summaryObj.optInt(
                "connectedCount",
                providers.count { it.connectionStatus == AccountConnectionStatus.LOGIN_COMPLETED }
            ),
            apiAvailableCount = summaryObj.optInt(
                "apiAvailableCount",
                providers.count { it.dataAccessStatus == AccountDataAccessStatus.API_ACCESS_AVAILABLE }
            )
        )
    } else {
        AccountConnectionsSummary(
            totalProviders = providers.size,
            connectedCount = providers.count { it.connectionStatus == AccountConnectionStatus.LOGIN_COMPLETED },
            apiAvailableCount = providers.count { it.dataAccessStatus == AccountDataAccessStatus.API_ACCESS_AVAILABLE }
        )
    }

    return AccountConnectionsSnapshot(
        profileId = json.optStringOrNull("profileId").orEmpty(),
        checkedAt = json.optStringOrNull("checkedAt"),
        summary = summary,
        providers = providers
    )
}

fun defaultFallbackProviders(): List<ConnectedAccountProvider> = listOf(
    ConnectedAccountProvider(
        provider = "amazon",
        name = "Amazon India",
        category = ProviderCategory.SHOPPING,
        categoryLabel = "Shopping",
        officialUrl = "https://www.amazon.in/",
        officialLoginUrl = "https://www.amazon.in/ap/signin",
        loginMethod = ProviderLoginMethod.CUSTOM_TAB,
        connectionStatus = AccountConnectionStatus.NOT_CONNECTED,
        authorizationStatus = AccountAuthorizationStatus.AUTHORIZATION_NOT_SUPPORTED,
        dataAccessStatus = AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE,
        honestyNote = "Amazon India uses Chrome Custom Tabs for sign-in; live API lookup requires Amazon Creators API partner credentials."
    ),
    ConnectedAccountProvider(
        provider = "flipkart",
        name = "Flipkart",
        category = ProviderCategory.SHOPPING,
        categoryLabel = "Shopping",
        officialUrl = "https://www.flipkart.com/",
        officialLoginUrl = "https://www.flipkart.com/account/login",
        loginMethod = ProviderLoginMethod.CUSTOM_TAB,
        connectionStatus = AccountConnectionStatus.NOT_CONNECTED,
        authorizationStatus = AccountAuthorizationStatus.AUTHORIZATION_NOT_SUPPORTED,
        dataAccessStatus = AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE,
        honestyNote = "Flipkart uses Chrome Custom Tabs for sign-in; live API lookup requires Flipkart Affiliate API credentials."
    ),
    ConnectedAccountProvider(
        provider = "blinkit",
        name = "Blinkit",
        category = ProviderCategory.QUICK_COMMERCE,
        categoryLabel = "Quick Commerce",
        officialUrl = "https://blinkit.com/",
        officialLoginUrl = "https://blinkit.com/",
        loginMethod = ProviderLoginMethod.CUSTOM_TAB,
        connectionStatus = AccountConnectionStatus.NOT_CONNECTED,
        authorizationStatus = AccountAuthorizationStatus.AUTHORIZATION_NOT_SUPPORTED,
        dataAccessStatus = AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE,
        honestyNote = "Blinkit does not offer public consumer OAuth; connecting opens Blinkit in Chrome Custom Tabs."
    ),
    ConnectedAccountProvider(
        provider = "zepto",
        name = "Zepto",
        category = ProviderCategory.QUICK_COMMERCE,
        categoryLabel = "Quick Commerce",
        officialUrl = "https://www.zeptonow.com/",
        officialLoginUrl = "https://www.zeptonow.com/",
        loginMethod = ProviderLoginMethod.CUSTOM_TAB,
        connectionStatus = AccountConnectionStatus.NOT_CONNECTED,
        authorizationStatus = AccountAuthorizationStatus.AUTHORIZATION_NOT_SUPPORTED,
        dataAccessStatus = AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE,
        honestyNote = "Zepto does not offer public consumer OAuth; connecting opens Zepto in Chrome Custom Tabs."
    ),
    ConnectedAccountProvider(
        provider = "swiggy_instamart",
        name = "Swiggy Instamart",
        category = ProviderCategory.QUICK_COMMERCE,
        categoryLabel = "Quick Commerce",
        officialUrl = "https://www.swiggy.com/instamart",
        officialLoginUrl = "https://www.swiggy.com/instamart",
        loginMethod = ProviderLoginMethod.CUSTOM_TAB,
        connectionStatus = AccountConnectionStatus.NOT_CONNECTED,
        authorizationStatus = AccountAuthorizationStatus.AUTHORIZATION_NOT_SUPPORTED,
        dataAccessStatus = AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE,
        honestyNote = "Swiggy Instamart uses Chrome Custom Tabs; backend inventory APIs require a partner feed."
    ),
    ConnectedAccountProvider(
        provider = "bookmyshow",
        name = "BookMyShow",
        category = ProviderCategory.MOVIE_TICKETS,
        categoryLabel = "Movie Tickets",
        officialUrl = "https://in.bookmyshow.com/",
        officialLoginUrl = "https://in.bookmyshow.com/",
        loginMethod = ProviderLoginMethod.CUSTOM_TAB,
        connectionStatus = AccountConnectionStatus.NOT_CONNECTED,
        authorizationStatus = AccountAuthorizationStatus.AUTHORIZATION_NOT_SUPPORTED,
        dataAccessStatus = AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE,
        honestyNote = "BookMyShow blocks embedded WebViews and does not expose public OAuth. Uses Chrome Custom Tabs."
    ),
    ConnectedAccountProvider(
        provider = "irctc",
        name = "IRCTC",
        category = ProviderCategory.TRAIN,
        categoryLabel = "Train",
        officialUrl = "https://www.irctc.co.in/nget/train-search",
        officialLoginUrl = "https://www.irctc.co.in/nget/train-search",
        loginMethod = ProviderLoginMethod.CUSTOM_TAB,
        connectionStatus = AccountConnectionStatus.NOT_CONNECTED,
        authorizationStatus = AccountAuthorizationStatus.AUTHORIZATION_NOT_SUPPORTED,
        dataAccessStatus = AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE,
        honestyNote = "IRCTC requires CAPTCHA/OTP inside its official website or app and restricts rail APIs to approved partners."
    ),
    ConnectedAccountProvider(
        provider = "redbus",
        name = "redBus",
        category = ProviderCategory.BUS,
        categoryLabel = "Bus",
        officialUrl = "https://www.redbus.in/",
        officialLoginUrl = "https://www.redbus.in/",
        loginMethod = ProviderLoginMethod.CUSTOM_TAB,
        connectionStatus = AccountConnectionStatus.NOT_CONNECTED,
        authorizationStatus = AccountAuthorizationStatus.AUTHORIZATION_NOT_SUPPORTED,
        dataAccessStatus = AccountDataAccessStatus.API_ACCESS_NOT_AVAILABLE,
        honestyNote = "redBus uses Chrome Custom Tabs for user login and SeatSeller partner credentials for live seat APIs."
    )
)
