#include "wifi_manager.h"
#include "cJSON.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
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
static constexpr EventBits_t kConnectedBit = BIT0;
static bool s_initialized = false;
static bool s_connected = false;
static bool s_softAp = false;
static int s_retryCount = 0;
static constexpr int kMaxRetriesBeforeAp = 8;
static char s_ipStr[16] = "0.0.0.0";
static char s_activeSsid[33] = {0};
static std::string s_lastError;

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
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
        esp_wifi_connect();
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        s_connected = false;
        xEventGroupClearBits(s_wifiEvents, kConnectedBit);
        s_retryCount++;
        auto* disc = static_cast<wifi_event_sta_disconnected_t*>(data);
        char errBuf[48];
        snprintf(errBuf, sizeof(errBuf), "disconnected (reason=%d)", disc ? disc->reason : -1);
        s_lastError = errBuf;
        ESP_LOGW(TAG, "Wi-Fi %s (attempt %d/%d)", errBuf, s_retryCount, kMaxRetriesBeforeAp);
        if (s_retryCount <= kMaxRetriesBeforeAp || s_softAp) {
            esp_wifi_connect();
        } else {
            ESP_LOGW(TAG, "Starting SoftAP fallback: %s (192.168.4.1)", kSoftApSsid);
            startSoftAp();
        }
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        auto* evt = static_cast<ip_event_got_ip_t*>(data);
        snprintf(s_ipStr, sizeof(s_ipStr), IPSTR, IP2STR(&evt->ip_info.ip));
        s_connected = true;
        s_retryCount = 0;
        s_lastError.clear();
        xEventGroupSetBits(s_wifiEvents, kConnectedBit);
        ESP_LOGI(TAG, "Connected! IP=%s SSID=%s", s_ipStr, s_activeSsid);
    }
}

static void ensureInit() {
    if (s_initialized) return;
    s_wifiEvents = xEventGroupCreate();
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
    saveCredentials(ssid, password);

    s_retryCount = 0;
    s_lastError.clear();
    std::strncpy(s_activeSsid, ssid.c_str(), sizeof(s_activeSsid) - 1);
    s_activeSsid[sizeof(s_activeSsid) - 1] = '\0';

    wifi_config_t wifiCfg = {};
    std::strncpy(reinterpret_cast<char*>(wifiCfg.sta.ssid), ssid.c_str(), sizeof(wifiCfg.sta.ssid) - 1);
    std::strncpy(reinterpret_cast<char*>(wifiCfg.sta.password), password.c_str(), sizeof(wifiCfg.sta.password) - 1);
    wifiCfg.sta.threshold.authmode = password.empty() ? WIFI_AUTH_OPEN : WIFI_AUTH_WPA2_PSK;
    wifiCfg.sta.pmf_cfg.capable = true;
    wifiCfg.sta.pmf_cfg.required = false;

    esp_wifi_set_mode(s_softAp ? WIFI_MODE_APSTA : WIFI_MODE_STA);
    ESP_ERROR_CHECK(esp_wifi_set_config(WIFI_IF_STA, &wifiCfg));
    ESP_ERROR_CHECK(esp_wifi_set_ps(WIFI_PS_NONE));
    esp_wifi_start();
    esp_wifi_disconnect();
    esp_wifi_connect();
    ESP_LOGI(TAG, "Connecting STA to '%s'...", ssid.c_str());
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
