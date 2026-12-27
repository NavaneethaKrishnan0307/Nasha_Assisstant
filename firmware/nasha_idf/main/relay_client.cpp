#include "relay_client.h"
#include "audio_output.h"
#include "nasha_config.h"
#include "protocol.h"
#include "cJSON.h"
#include "esp_crt_bundle.h"
#include "esp_http_client.h"
#include "esp_log.h"
#include "esp_websocket_client.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "nvs.h"
#include <cstdlib>
#include <cstring>
#include <string>

namespace nasha::relay {

static const char* TAG = "nasha_relay";
static esp_websocket_client_handle_t s_ws = nullptr;
static Callbacks s_callbacks;
static volatile bool s_connected = false;
static std::string s_authHeader;
static uint8_t s_binReasmBuf[16384];
static size_t s_binReasmLen = 0;
static char s_txtReasmBuf[16384];
static size_t s_txtReasmLen = 0;
static uint8_t s_lastOpCode = 0;

// Async TX queue so neither onWsEvent callbacks nor heartbeatTask EVER block or re-enter
// esp_websocket_client's internal lock (eliminates 5000 ms lock timeouts & mid-voice disconnects!).
static QueueHandle_t s_txQueue = nullptr;
static TaskHandle_t s_txTask = nullptr;

static void wsTxTask(void*) {
    char* msg = nullptr;
    while (true) {
        if (xQueueReceive(s_txQueue, &msg, pdMS_TO_TICKS(100)) == pdTRUE && msg) {
            bool isTelemetry = (std::strstr(msg, "\"type\":\"device_status\"") != nullptr);
            if (isTelemetry && (nasha::audio_out::isStreaming() || nasha::audio_out::isPlaying())) {
                // Never contend for ws-client lock with active 24 kHz audio streaming!
                std::free(msg);
                msg = nullptr;
                continue;
            }
            if (s_connected && s_ws && esp_websocket_client_is_connected(s_ws)) {
                size_t len = std::strlen(msg);
                int sent = -1;
                for (int attempt = 0; attempt < 3 && sent < 0; ++attempt) {
                    if (!s_connected || !s_ws || !esp_websocket_client_is_connected(s_ws)) break;
                    sent = esp_websocket_client_send_text(
                        s_ws, msg, static_cast<int>(len), pdMS_TO_TICKS(400)
                    );
                    if (sent < 0 && attempt < 2) {
                        vTaskDelay(pdMS_TO_TICKS(150));
                    }
                }
                if (sent < 0 && !isTelemetry) {
                    ESP_LOGW(TAG, "Async control send timed out/failed (%u B)", static_cast<unsigned>(len));
                }
            }
            std::free(msg);
            msg = nullptr;
        }
    }
}

static bool readNvsString(nvs_handle_t h, const char* key, std::string& out) {
    size_t len = 0;
    if (nvs_get_str(h, key, nullptr, &len) != ESP_OK || len <= 1) return false;
    out.resize(len);
    if (nvs_get_str(h, key, out.data(), &len) != ESP_OK) return false;
    out.resize(len - 1);
    return !out.empty();
}

bool loadCredentialsFromNvs(std::string& outDeviceId, std::string& outDeviceToken) {
    nvs_handle_t h;
    if (nvs_open(NASHA_NVS_NAMESPACE, NVS_READONLY, &h) != ESP_OK) return false;
    bool okId = readNvsString(h, "device_id", outDeviceId);
    bool okTok = readNvsString(h, "device_tok", outDeviceToken);
    nvs_close(h);
    return okId && okTok;
}

bool saveCredentialsToNvs(const std::string& deviceId, const std::string& deviceToken) {
    nvs_handle_t h;
    if (nvs_open(NASHA_NVS_NAMESPACE, NVS_READWRITE, &h) != ESP_OK) return false;
    esp_err_t e1 = nvs_set_str(h, "device_id", deviceId.c_str());
    esp_err_t e2 = nvs_set_str(h, "device_tok", deviceToken.c_str());
    esp_err_t e3 = nvs_commit(h);
    nvs_close(h);
    return e1 == ESP_OK && e2 == ESP_OK && e3 == ESP_OK;
}

struct HttpRespCtx {
    std::string body;
};

static esp_err_t onHttpEvent(esp_http_client_event_t* evt) {
    if (evt->event_id == HTTP_EVENT_ON_DATA && evt->user_data && evt->data && evt->data_len > 0) {
        auto* ctx = static_cast<HttpRespCtx*>(evt->user_data);
        if (ctx->body.size() + evt->data_len < 4096) {
            ctx->body.append(static_cast<const char*>(evt->data), evt->data_len);
        }
    }
    return ESP_OK;
}

PairingResult startPairing(const std::string& relayHost, const std::string& deviceId, const std::string& deviceName) {
    PairingResult res;
    std::string url = "https://" + relayHost + "/v1/pair/start";

    cJSON* reqObj = cJSON_CreateObject();
    cJSON_AddStringToObject(reqObj, "deviceId", deviceId.c_str());
    cJSON_AddStringToObject(reqObj, "deviceName", deviceName.c_str());
    char* reqBody = cJSON_PrintUnformatted(reqObj);
    cJSON_Delete(reqObj);
    if (!reqBody) return res;

    HttpRespCtx respCtx;
    esp_http_client_config_t cfg = {};
    cfg.url = url.c_str();
    cfg.method = HTTP_METHOD_POST;
    cfg.timeout_ms = 12000;
    cfg.crt_bundle_attach = esp_crt_bundle_attach;
    cfg.event_handler = onHttpEvent;
    cfg.user_data = &respCtx;

    esp_http_client_handle_t cli = esp_http_client_init(&cfg);
    esp_http_client_set_header(cli, "Content-Type", "application/json");
    esp_http_client_set_post_field(cli, reqBody, static_cast<int>(std::strlen(reqBody)));

    esp_err_t err = esp_http_client_perform(cli);
    int status = esp_http_client_get_status_code(cli);
    esp_http_client_cleanup(cli);
    cJSON_free(reqBody);

    if (err != ESP_OK || status != 200) {
        ESP_LOGE(TAG, "Pairing start failed (err=%s, http=%d)", esp_err_to_name(err), status);
        return res;
    }

    cJSON* json = cJSON_Parse(respCtx.body.c_str());
    if (!json) return res;

    const cJSON* jCode = cJSON_GetObjectItem(json, "pairingCode");
    const cJSON* jTok  = cJSON_GetObjectItem(json, "deviceToken");
    const cJSON* jId   = cJSON_GetObjectItem(json, "deviceId");
    const cJSON* jExp  = cJSON_GetObjectItem(json, "expiresAt");

    if (cJSON_IsString(jCode) && cJSON_IsString(jTok) && cJSON_IsString(jId)) {
        res.ok = true;
        res.deviceId = jId->valuestring;
        res.pairingCode = jCode->valuestring;
        res.expiresAt = cJSON_IsNumber(jExp) ? static_cast<int64_t>(jExp->valuedouble) : 0;
        saveCredentialsToNvs(res.deviceId, jTok->valuestring);
        ESP_LOGI(TAG, "Pairing started! deviceId=%s code=%s (token saved securely to NVS, never logged)",
                 res.deviceId.c_str(), res.pairingCode.c_str());
    }
    cJSON_Delete(json);
    return res;
}

static void onWsEvent(void*, esp_event_base_t, int32_t eventId, void* eventData) {
    auto* data = static_cast<esp_websocket_event_data_t*>(eventData);
    switch (eventId) {
        case WEBSOCKET_EVENT_CONNECTED:
            s_connected = true;
            ESP_LOGI(TAG, "WSS connected to nasha-relay!");
            if (s_callbacks.onConnectionChanged) s_callbacks.onConnectionChanged(true);
            sendControlJson(nasha::protocol::buildControlJson("hello"));
            break;

        case WEBSOCKET_EVENT_DISCONNECTED:
            s_connected = false;
            ESP_LOGW(TAG, "WSS disconnected — client will auto-reconnect");
            if (s_callbacks.onConnectionChanged) s_callbacks.onConnectionChanged(false);
            break;

        case WEBSOCKET_EVENT_DATA:
            if (!data || !data->data_ptr || data->data_len <= 0) break;
            if (data->op_code == 0x01 || (data->op_code == 0x00 && s_lastOpCode == 0x01 && s_txtReasmLen > 0)) {
                s_lastOpCode = 0x01;
                size_t total = static_cast<size_t>(data->payload_len);
                size_t off   = static_cast<size_t>(data->payload_offset);
                size_t chunk = static_cast<size_t>(data->data_len);
                if (total > 0 && total < sizeof(s_txtReasmBuf) && off + chunk <= total) {
                    if (off == 0) s_txtReasmLen = 0;
                    std::memcpy(s_txtReasmBuf + off, data->data_ptr, chunk);
                    if (off + chunk > s_txtReasmLen) s_txtReasmLen = off + chunk;
                    if (s_txtReasmLen >= total) {
                        s_txtReasmBuf[total] = '\0';
                        if (s_callbacks.onControlMessage) {
                            s_callbacks.onControlMessage(s_txtReasmBuf, total);
                        }
                        s_txtReasmLen = 0;
                    }
                } else if (s_callbacks.onControlMessage) {
                    s_callbacks.onControlMessage(data->data_ptr, chunk);
                }
            } else if (data->op_code == 0x02 || (data->op_code == 0x00 && s_lastOpCode == 0x02 && s_binReasmLen > 0)) {
                s_lastOpCode = 0x02;
                // Reassemble fragmented binary NSHR frames (e.g. 9624-byte 200ms Kokoro chunks)
                size_t total = static_cast<size_t>(data->payload_len);
                size_t off   = static_cast<size_t>(data->payload_offset);
                size_t chunk = static_cast<size_t>(data->data_len);
                if (total > 0 && total <= sizeof(s_binReasmBuf) && off + chunk <= total) {
                    if (off == 0) s_binReasmLen = 0;
                    std::memcpy(s_binReasmBuf + off, data->data_ptr, chunk);
                    if (off + chunk > s_binReasmLen) s_binReasmLen = off + chunk;
                    if (s_binReasmLen >= total && s_callbacks.onBinaryFrame) {
                        s_callbacks.onBinaryFrame(s_binReasmBuf, total);
                        s_binReasmLen = 0;
                    }
                } else if (s_callbacks.onBinaryFrame) {
                    s_callbacks.onBinaryFrame(reinterpret_cast<const uint8_t*>(data->data_ptr), chunk);
                }
            }
            break;

        case WEBSOCKET_EVENT_ERROR:
            ESP_LOGE(TAG, "WSS transport error");
            break;

        default:
            break;
    }
}

bool startWebSocket(
    const std::string& relayHost,
    const std::string& deviceId,
    const std::string& deviceToken,
    const Callbacks& callbacks
) {
    stopWebSocket();
    s_callbacks = callbacks;

    std::string uri = "wss://" + relayHost + "/v1/device/" + deviceId + "/ws";
    s_authHeader = "Authorization: Bearer " + deviceToken + "\r\n";

    esp_websocket_client_config_t wsCfg = {};
    wsCfg.uri = uri.c_str();
    wsCfg.headers = s_authHeader.c_str();
    wsCfg.crt_bundle_attach = esp_crt_bundle_attach;
    wsCfg.buffer_size = 8192; // Cuts fragmentation of 9624-byte TTS packets (smoother voice!)
    wsCfg.task_stack = 8192;  // Generous stack for TLS 1.3 + cJSON + callbacks
    wsCfg.reconnect_timeout_ms = NASHA_RECONNECT_BASE_MS;
    wsCfg.network_timeout_ms = 20000;
    wsCfg.ping_interval_sec = 20; // Safe built-in WS ping handled inside WS task (no lock contention)
    wsCfg.keep_alive_enable = true;
    wsCfg.keep_alive_idle = 25;
    wsCfg.keep_alive_interval = 10;
    wsCfg.keep_alive_count = 4;

    if (!s_txQueue) {
        s_txQueue = xQueueCreate(16, sizeof(char*));
    }
    if (!s_txTask && s_txQueue) {
        xTaskCreatePinnedToCore(wsTxTask, "nasha_wstx", 4096, nullptr, 2, &s_txTask, 0);
    }

    s_ws = esp_websocket_client_init(&wsCfg);
    if (!s_ws) return false;

    esp_websocket_register_events(s_ws, WEBSOCKET_EVENT_ANY, onWsEvent, nullptr);
    ESP_LOGI(TAG, "Connecting WSS to %s", uri.c_str());
    return esp_websocket_client_start(s_ws) == ESP_OK;
}

void stopWebSocket() {
    if (s_ws) {
        esp_websocket_client_stop(s_ws);
        esp_websocket_client_destroy(s_ws);
        s_ws = nullptr;
    }
    s_connected = false;
}

bool isConnected() {
    return s_connected && s_ws && esp_websocket_client_is_connected(s_ws);
}

bool sendControlJson(const std::string& json) {
    if (!isConnected() || json.empty()) return false;
    if (!s_txQueue) {
        int sent = esp_websocket_client_send_text(s_ws, json.c_str(), static_cast<int>(json.size()), pdMS_TO_TICKS(1500));
        return sent >= 0;
    }
    char* copy = static_cast<char*>(std::malloc(json.size() + 1));
    if (!copy) return false;
    std::memcpy(copy, json.c_str(), json.size() + 1);
    if (xQueueSend(s_txQueue, &copy, 0) != pdTRUE) {
        std::free(copy);
        ESP_LOGW(TAG, "Control TX queue full — dropped frame");
        return false;
    }
    return true;
}

bool sendBinaryFrame(const uint8_t* data, size_t len) {
    if (!isConnected() || !data || len == 0) return false;
    int sent = esp_websocket_client_send_bin(s_ws, reinterpret_cast<const char*>(data), static_cast<int>(len), pdMS_TO_TICKS(3000));
    return sent >= 0;
}

}  // namespace nasha::relay
