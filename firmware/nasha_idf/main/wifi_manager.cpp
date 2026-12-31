#include "wifi_manager.h"
#include "lbra_audio_receiver.h"
#include "relay_client.h"
#include "cJSON.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"
#include "nvs.h"
#include <cstdio>
#include <cstring>

namespace nasha::wifi {

static const char* TAG = "nasha_wifi";
static const char* kWifiNvsNs = "nasha_wifi";
static const char* kSoftApSsid = "Nasha_Setup_AP";
static EventGroupHandle_t s_wifiEvents = nullptr;
static esp_timer_handle_t s_reconnectTimer = nullptr;
static constexpr EventBits_t kConnectedBit = BIT0;
static bool s_initialized = false;
static bool s_started = false;
static bool s_suppressAutoConnect = false;
static bool s_connected = false;
static bool s_softAp = false;
static bool s_useWpa2Compat = true; // Start in WPA2-PSK compat (most reliable on Android hotspots like Vivo/MediaTek)
static int s_retryCount = 0;
static int s_authFailCount = 0;
static int s_authThresholdFailCount = 0;
static int s_lastAuthToggleAt = 0;
static int s_apClientCount = 0;
static constexpr int kMaxRetriesBeforeAp = 12;
static constexpr int kMaxAuthMismatchBeforeAp = 3;
static char s_ipStr[16] = "0.0.0.0";
static char s_activeSsid[33] = {0};
static char s_activePass[65] = {0};
static std::string s_lastError;

static void applyStaConfigLocked(const char* ssid, const char* password, bool wpa2Compat) {
    wifi_config_t wifiCfg = {};
    std::strncpy(reinterpret_cast<char*>(wifiCfg.sta.ssid), ssid, sizeof(wifiCfg.sta.ssid) - 1);
    std::strncpy(reinterpret_cast<char*>(wifiCfg.sta.password), password, sizeof(wifiCfg.sta.password) - 1);
    bool isOpen = (password[0] == '\0');
    if (isOpen) {
        wifiCfg.sta.threshold.authmode = WIFI_AUTH_OPEN;
        wifiCfg.sta.pmf_cfg.capable = false;
        wifiCfg.sta.pmf_cfg.required = false;
    } else if (wpa2Compat) {
        // Accept WPA, WPA2, and mixed WPA/WPA2 hotspots (more compatible than strict WPA2 threshold)
        wifiCfg.sta.threshold.authmode = WIFI_AUTH_WPA_PSK;
        wifiCfg.sta.pmf_cfg.capable = false;
        wifiCfg.sta.pmf_cfg.required = false;
        wifiCfg.sta.sae_pwe_h2e = WPA3_SAE_PWE_UNSPECIFIED;
    } else {
        wifiCfg.sta.threshold.authmode = WIFI_AUTH_WPA2_PSK;
        wifiCfg.sta.pmf_cfg.capable = true;
        wifiCfg.sta.pmf_cfg.required = false;
        wifiCfg.sta.sae_pwe_h2e = WPA3_SAE_PWE_BOTH;
    }
    wifiCfg.sta.failure_retry_cnt = 2;
    ESP_ERROR_CHECK(esp_wifi_set_config(WIFI_IF_STA, &wifiCfg));
}

static void scheduleReconnect(uint32_t delayMs);

static void onReconnectTimer(void*) {
    if (s_connected || s_activeSsid[0] == '\0') return;
    // Keep SoftAP radio steady on its channel while a phone is connected to provision Wi-Fi!
    if (s_softAp && s_apClientCount > 0) {
        ESP_LOGI(TAG, "SoftAP client connected (%d) — deferring STA retry so provisioning isn't interrupted", s_apClientCount);
        scheduleReconnect(4000);
        return;
    }
    if (s_authFailCount >= 1 && s_authFailCount != s_lastAuthToggleAt) {
        s_lastAuthToggleAt = s_authFailCount;
        s_useWpa2Compat = !s_useWpa2Compat;
        ESP_LOGW(TAG, "Auth/handshake retry %d: toggling Wi-Fi mode -> %s",
                 s_authFailCount, s_useWpa2Compat ? "WPA2-PSK compat" : "WPA2/WPA3-SAE BOTH");
        applyStaConfigLocked(s_activeSsid, s_activePass, s_useWpa2Compat);
    }
    esp_err_t err = esp_wifi_connect();
    if (err != ESP_OK && err != ESP_ERR_WIFI_STATE && err != ESP_ERR_WIFI_CONN) {
        ESP_LOGW(TAG, "esp_wifi_connect() returned %s", esp_err_to_name(err));
    }
}

static void scheduleReconnect(uint32_t delayMs) {
    if (!s_reconnectTimer) return;
    esp_timer_stop(s_reconnectTimer);
    esp_timer_start_once(s_reconnectTimer, static_cast<uint64_t>(delayMs) * 1000ULL);
}

bool loadSavedCredentials(std::string& outSsid, std::string& outPassword) {
    nvs_handle_t h;
    if (nvs_open(kWifiNvsNs, NVS_READONLY, &h) != ESP_OK) return false;
    size_t len = 0;
    bool ok = false;
    if (nvs_get_str(h, "ssid", nullptr, &len) == ESP_OK && len > 1) {
        outSsid.resize(len);
        if (nvs_get_str(h, "ssid", outSsid.data(), &len) == ESP_OK) {
            outSsid.resize(len - 1);
            ok = !outSsid.empty();
        }
    }
    len = 0;
    outPassword.clear();
    if (nvs_get_str(h, "pass", nullptr, &len) == ESP_OK && len > 0) {
        outPassword.resize(len);
        if (nvs_get_str(h, "pass", outPassword.data(), &len) == ESP_OK && len > 0) {
            outPassword.resize(len - 1);
        }
    }
    nvs_close(h);
    return ok;
}

bool saveCredentials(const std::string& ssid, const std::string& password) {
    nvs_handle_t h;
    if (nvs_open(kWifiNvsNs, NVS_READWRITE, &h) != ESP_OK) return false;
    esp_err_t e1 = nvs_set_str(h, "ssid", ssid.c_str());
    esp_err_t e2 = nvs_set_str(h, "pass", password.c_str());
    esp_err_t e3 = nvs_commit(h);
    nvs_close(h);
    return e1 == ESP_OK && e2 == ESP_OK && e3 == ESP_OK;
}

bool clearCredentials() {
    nvs_handle_t h;
    if (nvs_open(kWifiNvsNs, NVS_READWRITE, &h) != ESP_OK) return false;
    nvs_erase_all(h);
    esp_err_t e = nvs_commit(h);
    nvs_close(h);
    return e == ESP_OK;
}

static void onWifiEvent(void*, esp_event_base_t base, int32_t id, void* data) {
    if (base == WIFI_EVENT && id == WIFI_EVENT_AP_STACONNECTED) {
        s_apClientCount++;
        ESP_LOGI(TAG, "SoftAP client joined (active=%d) — pausing STA channel hopping", s_apClientCount);
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_AP_STADISCONNECTED) {
        if (s_apClientCount > 0) s_apClientCount--;
        ESP_LOGI(TAG, "SoftAP client left (active=%d)", s_apClientCount);
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
        if (!s_suppressAutoConnect && s_activeSsid[0] != '\0') {
            esp_wifi_connect();
        }
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        s_connected = false;
        xEventGroupClearBits(s_wifiEvents, kConnectedBit);
        nasha::relay::onWifiStateChanged(false);
        nasha::lbra_audio::onWifiStateChanged(false);
        if (s_suppressAutoConnect) return;
        s_retryCount++;
        auto* disc = static_cast<wifi_event_sta_disconnected_t*>(data);
        int reason = disc ? disc->reason : -1;
        // Include reason=15 (4WAY_HANDSHAKE_TIMEOUT), reason=2 (AUTH_EXPIRE), reason=16 (GROUP_KEY_UPDATE_TIMEOUT)
        // so PMF/WPA3-incompatible mobile hotspots (e.g. Vivo/MediaTek) quickly toggle into WPA2-PSK compat!
        if (reason == WIFI_REASON_AUTH_FAIL || reason == WIFI_REASON_AUTH_EXPIRE ||
            reason == WIFI_REASON_4WAY_HANDSHAKE_TIMEOUT || reason == WIFI_REASON_GROUP_KEY_UPDATE_TIMEOUT ||
            reason == 202 || reason == 203 || reason == 205) {
            s_authFailCount++;
        }
        char errBuf[192];
        if (reason == WIFI_REASON_NO_AP_FOUND_IN_AUTHMODE_THRESHOLD) {
            s_authThresholdFailCount++;
            if (s_activePass[0] != '\0') {
                snprintf(errBuf, sizeof(errBuf),
                         "Security mismatch for '%s' (reason=210): AP may be OPEN (no password) — clear password or set hotspot to WPA2-Personal",
                         s_activeSsid);
            } else {
                snprintf(errBuf, sizeof(errBuf),
                         "Security mismatch for '%s' (reason=210): AP requires password or unsupported mode",
                         s_activeSsid);
            }
        } else {
            s_authThresholdFailCount = 0;
            snprintf(errBuf, sizeof(errBuf), "disconnected (reason=%d)", reason);
        }
        s_lastError = errBuf;
        ESP_LOGW(TAG, "Wi-Fi %s (attempt %d/%d, mode=%s)",
                 errBuf, s_retryCount, kMaxRetriesBeforeAp,
                 s_activePass[0] == '\0' ? "OPEN" : (s_useWpa2Compat ? "WPA/WPA2" : "WPA2/3"));
        uint32_t backoffMs = (s_retryCount <= 2) ? 1000 : ((s_retryCount <= 5) ? 2000 : 3000);
        bool openSoftApNow = (s_retryCount > kMaxRetriesBeforeAp) ||
                             (s_authThresholdFailCount >= kMaxAuthMismatchBeforeAp);
        if (openSoftApNow && !s_softAp) {
            ESP_LOGW(TAG, "Starting SoftAP fallback: %s (192.168.4.1) — keeping STA retries active", kSoftApSsid);
            startSoftAp();
            backoffMs = 8000;
        } else if (s_softAp) {
            backoffMs = 8000;
        }
        scheduleReconnect(backoffMs);
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        auto* evt = static_cast<ip_event_got_ip_t*>(data);
        if (s_reconnectTimer) esp_timer_stop(s_reconnectTimer);
        snprintf(s_ipStr, sizeof(s_ipStr), IPSTR, IP2STR(&evt->ip_info.ip));
        s_connected = true;
        s_retryCount = 0;
        s_authFailCount = 0;
        s_authThresholdFailCount = 0;
        s_lastAuthToggleAt = 0;
        s_lastError.clear();
        xEventGroupSetBits(s_wifiEvents, kConnectedBit);
        if (s_softAp) {
            // Turn off SoftAP once STA has an IP so radio stops APSTA channel switching
            s_softAp = false;
            esp_wifi_set_mode(WIFI_MODE_STA);
            ESP_LOGI(TAG, "SoftAP stopped after STA connected (pure STA mode)");
        }
        nasha::relay::onWifiStateChanged(true);
        nasha::lbra_audio::onWifiStateChanged(true);
        ESP_LOGI(TAG, "Connected! IP=%s SSID=%s", s_ipStr, s_activeSsid);
    }
}

static void ensureInit() {
    if (s_initialized) return;
    s_wifiEvents = xEventGroupCreate();
    esp_timer_create_args_t timerArgs = {};
    timerArgs.callback = &onReconnectTimer;
    timerArgs.name = "nasha_wifi_retry";
    ESP_ERROR_CHECK(esp_timer_create(&timerArgs, &s_reconnectTimer));
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    esp_netif_create_default_wifi_sta();
    esp_netif_create_default_wifi_ap();

    wifi_init_config_t cfg = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&cfg));
    ESP_ERROR_CHECK(esp_event_handler_instance_register(WIFI_EVENT, ESP_EVENT_ANY_ID, &onWifiEvent, nullptr, nullptr));
    ESP_ERROR_CHECK(esp_event_handler_instance_register(IP_EVENT, IP_EVENT_STA_GOT_IP, &onWifiEvent, nullptr, nullptr));
    s_initialized = true;
}

void startSoftAp() {
    ensureInit();
    wifi_config_t apCfg = {};
    std::strncpy(reinterpret_cast<char*>(apCfg.ap.ssid), kSoftApSsid, sizeof(apCfg.ap.ssid) - 1);
    apCfg.ap.ssid_len = std::strlen(kSoftApSsid);
    apCfg.ap.channel = 1;
    apCfg.ap.max_connection = 4;
    apCfg.ap.authmode = WIFI_AUTH_OPEN;
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_APSTA));
    ESP_ERROR_CHECK(esp_wifi_set_config(WIFI_IF_AP, &apCfg));
    if (!s_softAp) {
        s_softAp = true;
        esp_wifi_start();
    }
    ESP_LOGI(TAG, "SoftAP active: join '%s' and open http://192.168.4.1", kSoftApSsid);
}

esp_err_t start(const std::string& fallbackSsid, const std::string& fallbackPassword) {
    ensureInit();
    std::string ssid, password;
    if (!loadSavedCredentials(ssid, password)) {
        ssid = fallbackSsid;
        password = fallbackPassword;
    }

    if (ssid.empty()) {
        ESP_LOGW(TAG, "No Wi-Fi SSID in NVS or menuconfig -> starting SoftAP '%s'", kSoftApSsid);
        startSoftAp();
        return ESP_OK;
    }

    return provisionAndConnect(ssid, password) ? ESP_OK : ESP_FAIL;
}

bool provisionAndConnect(const std::string& ssid, const std::string& password) {
    if (ssid.empty()) return false;
    ensureInit();

    // Ignore duplicate wifi_provision requests for the already-connected network
    // so we never tear down an active WSS voice turn.
    if (s_connected && ssid == s_activeSsid && password == s_activePass) {
        ESP_LOGI(TAG, "Already connected to '%s' — ignoring duplicate provision", ssid.c_str());
        return true;
    }

    saveCredentials(ssid, password);

    if (s_reconnectTimer) esp_timer_stop(s_reconnectTimer);
    s_retryCount = 0;
    s_authFailCount = 0;
    s_authThresholdFailCount = 0;
    s_lastAuthToggleAt = 0;
    s_useWpa2Compat = true; // Try WPA2-PSK compat first for Android hotspots; auto-toggles to WPA2/3 on retry 1
    s_lastError.clear();
    std::strncpy(s_activeSsid, ssid.c_str(), sizeof(s_activeSsid) - 1);
    s_activeSsid[sizeof(s_activeSsid) - 1] = '\0';
    std::strncpy(s_activePass, password.c_str(), sizeof(s_activePass) - 1);
    s_activePass[sizeof(s_activePass) - 1] = '\0';

    s_suppressAutoConnect = true;
    if (s_started) {
        esp_wifi_disconnect();
        vTaskDelay(pdMS_TO_TICKS(120)); // Let queued reason=8 event drain while suppressed
    }
    // Use pure STA mode during provisioning connect attempt to avoid APSTA channel-hop reason=15 timeouts;
    // SoftAP automatically comes back up after kMaxRetriesBeforeAp if connection fails.
    s_softAp = false;
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_STA));
    applyStaConfigLocked(s_activeSsid, s_activePass, s_useWpa2Compat);
    ESP_ERROR_CHECK(esp_wifi_set_ps(WIFI_PS_NONE));
    if (!s_started) {
        ESP_ERROR_CHECK(esp_wifi_start());
        s_started = true;
    }
    // HT20 + 11b/g/n + no modem sleep + 60s inactive timeout keeps Android mobile hotspots rock-solid!
    esp_wifi_set_protocol(WIFI_IF_STA, WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N);
    esp_wifi_set_bandwidth(WIFI_IF_STA, WIFI_BW_HT20);
    esp_wifi_set_inactive_time(WIFI_IF_STA, 60);
    ESP_ERROR_CHECK(esp_wifi_set_ps(WIFI_PS_NONE));
    s_suppressAutoConnect = false;
    ESP_LOGI(TAG, "Connecting STA to '%s'...", ssid.c_str());
    esp_err_t cerr = esp_wifi_connect();
    if (cerr != ESP_OK && cerr != ESP_ERR_WIFI_CONN && cerr != ESP_ERR_WIFI_STATE) {
        ESP_LOGW(TAG, "esp_wifi_connect() returned %s", esp_err_to_name(cerr));
    }
    return true;
}

bool isConnected() { return s_connected; }
bool isSoftApActive() { return s_softAp; }

bool waitForConnection(uint32_t timeoutMs) {
    if (!s_wifiEvents) return false;
    EventBits_t bits = xEventGroupWaitBits(s_wifiEvents, kConnectedBit, pdFALSE, pdTRUE, pdMS_TO_TICKS(timeoutMs));
    return (bits & kConnectedBit) != 0;
}

std::string getIpAddress() { return std::string(s_ipStr); }
std::string getSsid() { return std::string(s_activeSsid); }

int getRssi() {
    if (!s_connected) return 0;
    wifi_ap_record_t ap = {};
    return (esp_wifi_sta_get_ap_info(&ap) == ESP_OK) ? ap.rssi : 0;
}

std::string scanNetworksJson() {
    wifi_scan_config_t scanCfg = {};
    scanCfg.show_hidden = false;
    if (esp_wifi_scan_start(&scanCfg, true) != ESP_OK) {
        return "{\"networks\":[]}";
    }
    uint16_t count = 16;
    wifi_ap_record_t recs[16] = {};
    esp_wifi_scan_get_ap_records(&count, recs);

    cJSON* root = cJSON_CreateObject();
    cJSON* arr = cJSON_CreateArray();
    for (uint16_t i = 0; i < count; ++i) {
        const char* ssid = reinterpret_cast<const char*>(recs[i].ssid);
        if (!ssid || ssid[0] == '\0') continue;
        cJSON* item = cJSON_CreateObject();
        cJSON_AddStringToObject(item, "ssid", ssid);
        cJSON_AddNumberToObject(item, "rssi", recs[i].rssi);
        cJSON_AddBoolToObject(item, "secured", recs[i].authmode != WIFI_AUTH_OPEN);
        cJSON_AddNumberToObject(item, "channel", recs[i].primary);
        cJSON_AddItemToArray(arr, item);
    }
    cJSON_AddItemToObject(root, "networks", arr);
    char* printed = cJSON_PrintUnformatted(root);
    std::string out = printed ? printed : "{\"networks\":[]}";
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return out;
}

std::string getStatusJson() {
    cJSON* root = cJSON_CreateObject();
    cJSON_AddBoolToObject(root, "connected", s_connected);
    cJSON_AddStringToObject(root, "mode", s_softAp ? (s_connected ? "apsta" : "ap") : "sta");
    cJSON_AddStringToObject(root, "ssid", s_activeSsid);
    cJSON_AddStringToObject(root, "ip", s_ipStr);
    cJSON_AddNumberToObject(root, "rssi", getRssi());
    if (!s_lastError.empty()) {
        cJSON_AddStringToObject(root, "error", s_lastError.c_str());
    }
    char* printed = cJSON_PrintUnformatted(root);
    std::string out = printed ? printed : "{}";
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return out;
}

}  // namespace nasha::wifi
