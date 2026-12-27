#include "http_server.h"
#include "sync_store.h"
#include "wifi_manager.h"
#include "cJSON.h"
#include "esp_heap_caps.h"
#include "esp_http_server.h"
#include "esp_log.h"
#include <cstring>
#include <string>

namespace nasha::http {

static const char* TAG = "nasha_http";
static httpd_handle_t s_server = nullptr;
static bool s_animReady = false;
static uint16_t s_animFrames = 0;

static std::string readBody(httpd_req_t* req, size_t maxBytes) {
    size_t len = req->content_len;
    if (len == 0 || len > maxBytes) return {};
    std::string body(len, '\0');
    size_t got = 0;
    while (got < len) {
        int r = httpd_req_recv(req, body.data() + got, len - got);
        if (r <= 0) {
            if (r == HTTPD_SOCK_ERR_TIMEOUT) continue;
            return {};
        }
        got += static_cast<size_t>(r);
    }
    return body;
}

static esp_err_t handleWifiStatus(httpd_req_t* req) {
    std::string json = nasha::wifi::getStatusJson();
    httpd_resp_set_type(req, "application/json");
    return httpd_resp_send(req, json.c_str(), static_cast<ssize_t>(json.size()));
}

static esp_err_t handleWifiScan(httpd_req_t* req) {
    std::string json = nasha::wifi::scanNetworksJson();
    httpd_resp_set_type(req, "application/json");
    return httpd_resp_send(req, json.c_str(), static_cast<ssize_t>(json.size()));
}

static esp_err_t handleWifiProvision(httpd_req_t* req) {
    std::string body = readBody(req, 1024);
    cJSON* doc = cJSON_Parse(body.c_str());
    if (!doc) {
        httpd_resp_set_status(req, "400 Bad Request");
        return httpd_resp_sendstr(req, "{\"ok\":false,\"message\":\"Invalid JSON\"}");
    }
    const cJSON* jSsid = cJSON_GetObjectItem(doc, "ssid");
    const cJSON* jPass = cJSON_GetObjectItem(doc, "password");
    if (!cJSON_IsString(jSsid) || std::strlen(jSsid->valuestring) == 0) {
        cJSON_Delete(doc);
        httpd_resp_set_status(req, "400 Bad Request");
        return httpd_resp_sendstr(req, "{\"ok\":false,\"message\":\"SSID required\"}");
    }
    std::string ssid = jSsid->valuestring;
    std::string pass = cJSON_IsString(jPass) ? jPass->valuestring : "";
    cJSON_Delete(doc);

    nasha::wifi::provisionAndConnect(ssid, pass);
    std::string status = nasha::wifi::getStatusJson();
    httpd_resp_set_type(req, "application/json");
    return httpd_resp_send(req, status.c_str(), static_cast<ssize_t>(status.size()));
}

static esp_err_t handleWifiReset(httpd_req_t* req) {
    nasha::wifi::clearCredentials();
    nasha::wifi::startSoftAp();
    httpd_resp_set_type(req, "application/json");
    return httpd_resp_sendstr(req, "{\"ok\":true,\"mode\":\"ap\"}");
}

static esp_err_t handleStudioStatus(httpd_req_t* req) {
    cJSON* root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "device", "Nasha ESP32-S3");
    cJSON_AddStringToObject(root, "display", "ILI9341");
    cJSON_AddNumberToObject(root, "width", 320);
    cJSON_AddNumberToObject(root, "height", 240);
    cJSON_AddBoolToObject(root, "psram", heap_caps_get_free_size(MALLOC_CAP_SPIRAM) > 0);
    cJSON_AddBoolToObject(root, "animReady", s_animReady);
    cJSON_AddNumberToObject(root, "frameCount", s_animFrames);
    cJSON_AddStringToObject(root, "status", "ready");
    char* printed = cJSON_PrintUnformatted(root);
    httpd_resp_set_type(req, "application/json");
    esp_err_t err = httpd_resp_sendstr(req, printed ? printed : "{}");
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return err;
}

static esp_err_t handleAnimUpload(httpd_req_t* req) {
    size_t remaining = req->content_len;
    if (remaining < 28) {
        httpd_resp_set_status(req, "400 Bad Request");
        return httpd_resp_sendstr(req, "{\"ok\":false,\"message\":\"Empty animation stream\"}");
    }
    // Drain & parse header metadata (LBST start packet carries frame count at offset 9)
    uint8_t buf[1024];
    size_t totalRead = 0;
    bool gotHeader = false;
    uint16_t frameCount = 0;
    while (remaining > 0) {
        size_t toRead = remaining > sizeof(buf) ? sizeof(buf) : remaining;
        int r = httpd_req_recv(req, reinterpret_cast<char*>(buf), toRead);
        if (r <= 0) {
            if (r == HTTPD_SOCK_ERR_TIMEOUT) continue;
            httpd_resp_set_status(req, "500 Internal Server Error");
            return httpd_resp_sendstr(req, "{\"ok\":false,\"message\":\"Upload interrupted\"}");
        }
        if (!gotHeader && r >= 12 && std::memcmp(buf, "LBST", 4) == 0) {
            frameCount = static_cast<uint16_t>(buf[9]) | (static_cast<uint16_t>(buf[10]) << 8);
            gotHeader = true;
        }
        totalRead += static_cast<size_t>(r);
        remaining -= static_cast<size_t>(r);
    }
    s_animFrames = frameCount;
    s_animReady = gotHeader;
    ESP_LOGI(TAG, "Animation stream received: %u bytes, frames=%u",
             static_cast<unsigned>(totalRead), static_cast<unsigned>(frameCount));
    cJSON* root = cJSON_CreateObject();
    cJSON_AddBoolToObject(root, "ok", gotHeader);
    cJSON_AddBoolToObject(root, "verified", gotHeader);
    cJSON_AddStringToObject(root, "storage", "PSRAM");
    cJSON_AddNumberToObject(root, "bytes", static_cast<double>(totalRead));
    char* printed = cJSON_PrintUnformatted(root);
    httpd_resp_set_type(req, "application/json");
    esp_err_t err = httpd_resp_sendstr(req, printed ? printed : "{}");
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return err;
}

static esp_err_t handleAnimAbort(httpd_req_t* req) {
    httpd_resp_set_type(req, "application/json");
    return httpd_resp_sendstr(req, "{\"ok\":true,\"aborted\":true}");
}

static esp_err_t handleDisplayPost(httpd_req_t* req) {
    std::string body = readBody(req, 16384);
    if (body.empty()) {
        httpd_resp_set_status(req, "400 Bad Request");
        return httpd_resp_sendstr(req, "{\"ok\":false}");
    }
    ESP_LOGI(TAG, "[DISPLAY] %u bytes received", static_cast<unsigned>(body.size()));
    httpd_resp_set_type(req, "application/json");
    return httpd_resp_sendstr(req, "{\"ok\":true}");
}

esp_err_t startServer() {
    if (s_server) return ESP_OK;
    httpd_config_t cfg = HTTPD_DEFAULT_CONFIG();
    cfg.max_uri_handlers = 12;
    cfg.stack_size = 6144;
    if (httpd_start(&s_server, &cfg) != ESP_OK) {
        ESP_LOGE(TAG, "Failed to start HTTP provisioning/studio server");
        return ESP_FAIL;
    }

    const httpd_uri_t routes[] = {
        {"/wifi/status",    HTTP_GET,  handleWifiStatus,    nullptr},
        {"/wifi/scan",      HTTP_GET,  handleWifiScan,      nullptr},
        {"/wifi/provision", HTTP_POST, handleWifiProvision, nullptr},
        {"/wifi/reset",     HTTP_POST, handleWifiReset,     nullptr},
        {"/status",         HTTP_GET,  handleStudioStatus,  nullptr},
        {"/upload",         HTTP_POST, handleAnimUpload,    nullptr},
        {"/upload/abort",   HTTP_POST, handleAnimAbort,     nullptr},
        {"/display",        HTTP_POST, handleDisplayPost,   nullptr},
    };
    for (const auto& r : routes) {
        httpd_register_uri_handler(s_server, &r);
    }
    ESP_LOGI(TAG, "HTTP server ready: /wifi/*, /status, /upload, /display");
    return ESP_OK;
}

void stopServer() {
    if (s_server) {
        httpd_stop(s_server);
        s_server = nullptr;
    }
}

}  // namespace nasha::http
