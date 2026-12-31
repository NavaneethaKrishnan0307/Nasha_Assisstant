#include "relay_client.h"
#include "audio_output.h"
#include "ima_adpcm.h"
#include "nasha_config.h"
#include "protocol.h"
#include "cJSON.h"
#include "esp_crt_bundle.h"
#include "esp_heap_caps.h"
#include "esp_http_client.h"
#include "esp_log.h"
#include "esp_timer.h"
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
static std::string s_deviceToken;
static int64_t s_lastBinRxMs = 0;
static uint32_t s_binFrameCount = 0;
static size_t s_binTotalBytes = 0;
static TaskHandle_t s_ttsDlTask = nullptr;
static constexpr size_t kBinReasmCap = 24576;
static uint8_t* s_binReasmBuf = nullptr;
static size_t s_binReasmLen = 0;
static size_t s_binExpectedTotal = 0;
static constexpr size_t kTxtReasmCap = 16384;
static char* s_txtReasmBuf = nullptr;
static size_t s_txtReasmLen = 0;
static size_t s_txtExpectedTotal = 0;
static uint8_t s_lastOpCode = 0;

// Async TX queue so neither onWsEvent callbacks nor heartbeatTask EVER block or re-enter
// esp_websocket_client's internal lock (eliminates 5000 ms lock timeouts & mid-voice disconnects!).
static QueueHandle_t s_txQueue = nullptr;
static TaskHandle_t s_txTask = nullptr;
static volatile bool s_wifiUp = true;
static volatile bool s_wsPaused = false;

static void wsTxTask(void*) {
    char* msg = nullptr;
    while (true) {
        // Pause/resume WSS cleanly off the Wi-Fi event loop so DNS never spams while offline
        if (s_ws) {
            if (!s_wifiUp && !s_wsPaused) {
                s_wsPaused = true;
                s_connected = false;
                esp_websocket_client_stop(s_ws);
                ESP_LOGI(TAG, "WSS paused while Wi-Fi reconnects");
            } else if (s_wifiUp && s_wsPaused) {
                s_wsPaused = false;
                esp_websocket_client_start(s_ws);
                ESP_LOGI(TAG, "Wi-Fi restored — resuming WSS relay");
            }
        }
        if (xQueueReceive(s_txQueue, &msg, pdMS_TO_TICKS(100)) == pdTRUE && msg) {
            bool isTelemetry = (std::strstr(msg, "\"type\":\"device_status\"") != nullptr);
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
            s_lastBinRxMs = 0;
            s_binFrameCount = 0;
            s_binTotalBytes = 0;
            ESP_LOGI(TAG, "WSS connected to nasha-relay!");
            if (s_callbacks.onConnectionChanged) s_callbacks.onConnectionChanged(true);
            sendControlJson(nasha::protocol::buildControlJson("hello"));
            break;

        case WEBSOCKET_EVENT_DISCONNECTED:
            s_connected = false;
            if (data) {
                ESP_LOGW(TAG, "WSS disconnected (close=%d errType=%d errno=%d tlsErr=0x%x) — auto-reconnecting",
                         data->close_status_code,
                         static_cast<int>(data->error_handle.error_type),
                         data->error_handle.esp_transport_sock_errno,
                         static_cast<unsigned>(data->error_handle.esp_tls_last_esp_err));
            } else {
                ESP_LOGW(TAG, "WSS disconnected — client will auto-reconnect");
            }
            if (s_callbacks.onConnectionChanged) s_callbacks.onConnectionChanged(false);
            break;

        case WEBSOCKET_EVENT_DATA:
            if (!data || !data->data_ptr || data->data_len <= 0) break;
            if (data->op_code == 0x01 || (data->op_code == 0x00 && s_lastOpCode == 0x01 && s_txtExpectedTotal > 0)) {
                s_lastOpCode = 0x01;
                size_t total = static_cast<size_t>(data->payload_len);
                size_t off   = static_cast<size_t>(data->payload_offset);
                size_t chunk = static_cast<size_t>(data->data_len);
                if (!s_txtReasmBuf) {
                    s_txtReasmBuf = static_cast<char*>(
                        heap_caps_malloc(kTxtReasmCap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)
                    );
                }
                if (off == 0) {
                    s_txtReasmLen = 0;
                    s_txtExpectedTotal = (s_txtReasmBuf && total > 0 && total < kTxtReasmCap) ? total : 0;
                }
                if (s_txtReasmBuf && s_txtExpectedTotal > 0 && off + chunk <= s_txtExpectedTotal) {
                    std::memcpy(s_txtReasmBuf + off, data->data_ptr, chunk);
                    if (off + chunk > s_txtReasmLen) s_txtReasmLen = off + chunk;
                    if (s_txtReasmLen >= s_txtExpectedTotal) {
                        s_txtReasmBuf[s_txtExpectedTotal] = '\0';
                        if (s_callbacks.onControlMessage) {
                            s_callbacks.onControlMessage(s_txtReasmBuf, s_txtExpectedTotal);
                        }
                        s_txtReasmLen = 0;
                        s_txtExpectedTotal = 0;
                    }
                } else {
                    if (s_txtExpectedTotal > 0 || total >= kTxtReasmCap) {
                        ESP_LOGW(TAG, "Dropped oversized/misaligned text frame (off=%u chunk=%u total=%u)",
                                 static_cast<unsigned>(off), static_cast<unsigned>(chunk), static_cast<unsigned>(total));
                    }
                    s_txtReasmLen = 0;
                    s_txtExpectedTotal = 0;
                }
            } else if (data->op_code == 0x02 || (data->op_code == 0x00 && s_lastOpCode == 0x02 && s_binExpectedTotal > 0)) {
                s_lastOpCode = 0x02;
                // Reassemble fragmented binary NSHR frames cleanly; never forward partial corrupted chunks!
                size_t total = static_cast<size_t>(data->payload_len);
                size_t off   = static_cast<size_t>(data->payload_offset);
                size_t chunk = static_cast<size_t>(data->data_len);
                if (!s_binReasmBuf) {
                    s_binReasmBuf = static_cast<uint8_t*>(
                        heap_caps_malloc(kBinReasmCap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)
                    );
                }
                if (off == 0) {
                    s_binReasmLen = 0;
                    s_binExpectedTotal = (total > 0 && total <= kBinReasmCap) ? total : 0;
                }
                if (s_binReasmBuf && s_binExpectedTotal > 0 && off + chunk <= s_binExpectedTotal) {
                    std::memcpy(s_binReasmBuf + off, data->data_ptr, chunk);
                    if (off + chunk > s_binReasmLen) s_binReasmLen = off + chunk;
                    if (s_binReasmLen >= s_binExpectedTotal) {
                        int64_t nowMs = esp_timer_get_time() / 1000LL;
                        if (s_lastBinRxMs > 0) {
                            int64_t gapMs = nowMs - s_lastBinRxMs;
                            if (gapMs > 1500) {
                                ESP_LOGW(TAG, "WSS binary stall: gap=%lldms after %lu frames (%u B)",
                                         static_cast<long long>(gapMs),
                                         static_cast<unsigned long>(s_binFrameCount),
                                         static_cast<unsigned>(s_binTotalBytes));
                            }
                        }
                        s_lastBinRxMs = nowMs;
                        s_binFrameCount++;
                        s_binTotalBytes += s_binExpectedTotal;
                        if (s_callbacks.onBinaryFrame) {
                            s_callbacks.onBinaryFrame(s_binReasmBuf, s_binExpectedTotal);
                        }
                        s_binReasmLen = 0;
                        s_binExpectedTotal = 0;
                    }
                } else {
                    ESP_LOGW(TAG, "Dropped oversized/misaligned binary frame (off=%u chunk=%u total=%u)",
                             static_cast<unsigned>(off), static_cast<unsigned>(chunk), static_cast<unsigned>(total));
                    s_binReasmLen = 0;
                    s_binExpectedTotal = 0;
                }
            }
            break;

        case WEBSOCKET_EVENT_ERROR:
            if (data) {
                ESP_LOGE(TAG, "WSS transport error (type=%d http=%d errno=%d tlsErr=0x%x stack=0x%x)",
                         static_cast<int>(data->error_handle.error_type),
                         data->error_handle.esp_ws_handshake_status_code,
                         data->error_handle.esp_transport_sock_errno,
                         static_cast<unsigned>(data->error_handle.esp_tls_last_esp_err),
                         static_cast<unsigned>(data->error_handle.esp_tls_stack_err));
            } else {
                ESP_LOGE(TAG, "WSS transport error");
            }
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
    s_deviceToken = deviceToken;
    s_authHeader = "Authorization: Bearer " + deviceToken + "\r\n";

    esp_websocket_client_config_t wsCfg = {};
    wsCfg.uri = uri.c_str();
    wsCfg.headers = s_authHeader.c_str();
    wsCfg.crt_bundle_attach = esp_crt_bundle_attach;
    wsCfg.task_core_id_set = true;
    wsCfg.task_core_id = 0;    // Keep WSS/TLS off CPU 1 (reserved for MultiNet6 + audio)
    wsCfg.buffer_size = 16384; // Larger RX buffer for smooth multi-frame TLS audio delivery
    wsCfg.task_stack = 6144;   // Safe stack (buffers live in PSRAM) — leaves extra internal RAM for LBRA WSS
    wsCfg.task_prio = 4;       // Below audio playback (5), above wake/UI/CLI (3/1)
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
        xTaskCreatePinnedToCore(wsTxTask, "nasha_wstx", 3072, nullptr, 2, &s_txTask, 0);
    }

    if (!s_binReasmBuf) {
        s_binReasmBuf = static_cast<uint8_t*>(
            heap_caps_malloc(kBinReasmCap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)
        );
    }
    if (!s_txtReasmBuf) {
        s_txtReasmBuf = static_cast<char*>(
            heap_caps_malloc(kTxtReasmCap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)
        );
    }
    s_binReasmLen = 0;
    s_binExpectedTotal = 0;
    s_txtReasmLen = 0;
    s_txtExpectedTotal = 0;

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
    s_wsPaused = false;
}

void onWifiStateChanged(bool up) {
    s_wifiUp = up;
    if (!up) s_connected = false;
}

bool isConnected() {
    return s_connected && s_ws && esp_websocket_client_is_connected(s_ws);
}

bool isTtsDownloading() {
    return s_ttsDlTask != nullptr;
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

struct TtsDlArgs {
    std::string url;
    std::string sessionId;
    std::string codec;
};

static void notifyTtsFallback(const std::string& sessionId, const char* reason) {
    cJSON* root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "type", "error");
    cJSON_AddStringToObject(root, "code", "TTS_DOWNLOAD_FAILED");
    if (!sessionId.empty()) cJSON_AddStringToObject(root, "sessionId", sessionId.c_str());
    cJSON_AddStringToObject(root, "message", reason ? reason : "https_tts_failed");
    char* printed = cJSON_PrintUnformatted(root);
    if (printed) {
        sendControlJson(printed);
        cJSON_free(printed);
    }
    cJSON_Delete(root);
    ESP_LOGW(TAG, "Requested WSS binary TTS fallback for sid=%s (%s)",
             sessionId.c_str(), reason ? reason : "err");
}

static void ttsDownloadTask(void* param) {
    auto* args = static_cast<TtsDlArgs*>(param);
    int64_t t0 = esp_timer_get_time() / 1000LL;
    constexpr int64_t kMaxDlTimeMs = 18000;
    constexpr size_t kMaxClipBytes = 768 * 1024;
    const bool isAdpcm = (args->codec == "ima_adpcm");
    size_t totalBytes = 0;
    int64_t contentLen = -1;
    int status = -1;
    bool delivered = false;
    bool truncated = false;
    bool timedOut = false;

    ESP_LOGI(TAG, "HTTPS TTS download task started: sid=%s codec=%s",
             args->sessionId.c_str(), isAdpcm ? "ima_adpcm" : "pcm16");
    esp_http_client_config_t cfg = {};
    cfg.url = args->url.c_str();
    cfg.method = HTTP_METHOD_GET;
    cfg.timeout_ms = 6000;
    cfg.buffer_size = 4096;
    cfg.keep_alive_enable = false;
    cfg.crt_bundle_attach = esp_crt_bundle_attach;

    esp_http_client_handle_t cli = esp_http_client_init(&cfg);
    if (cli) {
        if (!s_deviceToken.empty()) {
            std::string auth = "Bearer " + s_deviceToken;
            esp_http_client_set_header(cli, "Authorization", auth.c_str());
        }
        esp_err_t err = esp_http_client_open(cli, 0);
        if (err == ESP_OK) {
            contentLen = esp_http_client_fetch_headers(cli);
            status = esp_http_client_get_status_code(cli);
            if (status == 200) {
                if (isAdpcm && contentLen > static_cast<int64_t>(nasha::ima_adpcm::kHeaderSize) &&
                    contentLen <= static_cast<int64_t>(kMaxClipBytes)) {
                    // Download the full compact 4:1 ADPCM clip into PSRAM first, then decode cleanly!
                    size_t cap = static_cast<size_t>(contentLen);
                    uint8_t* raw = static_cast<uint8_t*>(
                        heap_caps_malloc(cap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)
                    );
                    if (raw) {
                        int zeroRetries = 0;
                        while (totalBytes < cap) {
                            if ((esp_timer_get_time() / 1000LL) - t0 > kMaxDlTimeMs) {
                                timedOut = true;
                                break;
                            }
                            int n = esp_http_client_read(
                                cli,
                                reinterpret_cast<char*>(raw + totalBytes),
                                static_cast<int>(cap - totalBytes)
                            );
                            if (n > 0) {
                                totalBytes += static_cast<size_t>(n);
                                zeroRetries = 0;
                            } else if (n == 0) {
                                if (esp_http_client_is_complete_data_received(cli)) break;
                                if (++zeroRetries > 2) break;
                                vTaskDelay(pdMS_TO_TICKS(50));
                            } else {
                                break;
                            }
                        }
                        if (totalBytes >= cap) {
                            size_t estSamples = nasha::ima_adpcm::decodedSampleCount(raw, totalBytes);
                            size_t pcmBytes = estSamples * sizeof(int16_t);
                            int16_t* pcm = static_cast<int16_t*>(
                                heap_caps_malloc(pcmBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)
                            );
                            if (pcm) {
                                size_t decoded = nasha::ima_adpcm::decode(raw, totalBytes, pcm, estSamples);
                                if (decoded > 0) {
                                    size_t outBytes = decoded * sizeof(int16_t);
                                    nasha::audio_out::startRemoteTts(outBytes);
                                    nasha::audio_out::pushTtsPcm24k(reinterpret_cast<const uint8_t*>(pcm), outBytes);
                                    nasha::audio_out::endLanTts();
                                    delivered = true;
                                    ESP_LOGI(TAG, "HTTPS TTS (ADPCM) fetched: sid=%s %u B -> %u B PCM in %lld ms",
                                             args->sessionId.c_str(),
                                             static_cast<unsigned>(totalBytes),
                                             static_cast<unsigned>(outBytes),
                                             static_cast<long long>((esp_timer_get_time() / 1000LL) - t0));
                                }
                                std::free(pcm);
                            }
                        } else {
                            truncated = true;
                            ESP_LOGW(TAG, "HTTPS TTS (ADPCM) incomplete: sid=%s %u/%lld B (timeout=%d) in %lld ms",
                                     args->sessionId.c_str(),
                                     static_cast<unsigned>(totalBytes),
                                     static_cast<long long>(contentLen),
                                     timedOut ? 1 : 0,
                                     static_cast<long long>((esp_timer_get_time() / 1000LL) - t0));
                        }
                        std::free(raw);
                    }
                } else {
                    size_t expectedPcm = (contentLen > 0) ? static_cast<size_t>(contentLen) : 0;
                    nasha::audio_out::startRemoteTts(expectedPcm);
                    size_t cap = 4096;
                    uint8_t* buf = static_cast<uint8_t*>(
                        heap_caps_malloc(cap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)
                    );
                    if (!buf) {
                        cap = 2048;
                        buf = static_cast<uint8_t*>(std::malloc(cap));
                    }
                    uint8_t oddByte = 0;
                    bool hasOdd = false;
                    int zeroRetries = 0;
                    if (buf) {
                        while (true) {
                            if ((esp_timer_get_time() / 1000LL) - t0 > kMaxDlTimeMs) {
                                timedOut = true;
                                break;
                            }
                            int n = esp_http_client_read(cli, reinterpret_cast<char*>(buf), static_cast<int>(cap));
                            if (n > 0) {
                                zeroRetries = 0;
                                totalBytes += static_cast<size_t>(n);
                                size_t off = 0;
                                if (hasOdd) {
                                    uint8_t pair[2] = {oddByte, buf[0]};
                                    nasha::audio_out::pushTtsPcm24k(pair, 2);
                                    hasOdd = false;
                                    off = 1;
                                }
                                size_t rem = static_cast<size_t>(n) - off;
                                size_t even = rem & ~static_cast<size_t>(1);
                                if (even > 0) {
                                    nasha::audio_out::pushTtsPcm24k(buf + off, even);
                                }
                                if (rem > even) {
                                    oddByte = buf[off + even];
                                    hasOdd = true;
                                }
                                if (contentLen > 0 && static_cast<int64_t>(totalBytes) >= contentLen) break;
                            } else if (n == 0) {
                                if (esp_http_client_is_complete_data_received(cli)) break;
                                if (++zeroRetries > 2) break;
                                vTaskDelay(pdMS_TO_TICKS(50));
                            } else {
                                break;
                            }
                        }
                        std::free(buf);
                    }
                    if (contentLen > 0 && static_cast<int64_t>(totalBytes) < contentLen) {
                        truncated = true;
                        ESP_LOGW(TAG, "HTTPS TTS truncated: sid=%s %u/%lld B (timeout=%d) in %lld ms",
                                 args->sessionId.c_str(),
                                 static_cast<unsigned>(totalBytes),
                                 static_cast<long long>(contentLen),
                                 timedOut ? 1 : 0,
                                 static_cast<long long>((esp_timer_get_time() / 1000LL) - t0));
                        // If playback hasn't started yet, discard the partial clip and fall back cleanly to WSS!
                        if (!nasha::audio_out::isPlaying()) {
                            nasha::audio_out::cancelAndClear();
                            delivered = false;
                        } else {
                            nasha::audio_out::endLanTts();
                            delivered = true;
                        }
                    } else {
                        nasha::audio_out::endLanTts();
                        delivered = (totalBytes > 0);
                        ESP_LOGI(TAG, "HTTPS TTS fetched: sid=%s %u B in %lld ms",
                                 args->sessionId.c_str(),
                                 static_cast<unsigned>(totalBytes),
                                 static_cast<long long>((esp_timer_get_time() / 1000LL) - t0));
                    }
                }
            } else {
                ESP_LOGW(TAG, "HTTPS TTS HTTP %d for sid=%s", status, args->sessionId.c_str());
            }
        } else {
            ESP_LOGW(TAG, "HTTPS TTS open failed (%s) for sid=%s", esp_err_to_name(err), args->sessionId.c_str());
        }
        esp_http_client_close(cli);
        esp_http_client_cleanup(cli);
    }

    if (!delivered) {
        const char* reason = timedOut ? "http_timeout" : (truncated ? "http_truncated" : ((status > 0) ? "http_status" : "http_connect_failed"));
        notifyTtsFallback(args->sessionId, reason);
    }

    delete args;
    s_ttsDlTask = nullptr;
    vTaskDelete(nullptr);
}

bool downloadTtsClip(const std::string& url, const std::string& sessionId, const std::string& codec) {
    if (url.empty() || url.rfind("https://", 0) != 0) {
        ESP_LOGW(TAG, "HTTPS TTS skipped: invalid url='%s'", url.c_str());
        return false;
    }
    if (s_ttsDlTask) {
        ESP_LOGW(TAG, "HTTPS TTS download already running — skipping duplicate %s", sessionId.c_str());
        return false;
    }
    ESP_LOGI(TAG, "Spawning HTTPS TTS download: sid=%s codec=%s freeInt=%u B freePsram=%u B",
             sessionId.c_str(),
             codec.empty() ? "pcm16" : codec.c_str(),
             static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_INTERNAL)),
             static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_SPIRAM)));
    auto* args = new TtsDlArgs{url, sessionId, codec};
    BaseType_t ok = xTaskCreatePinnedToCore(ttsDownloadTask, "nasha_tts_dl", 6144, args, 3, &s_ttsDlTask, 0);
    if (ok != pdPASS) {
        ESP_LOGE(TAG, "FAILED to create nasha_tts_dl task (freeInt=%u B)!",
                 static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_INTERNAL)));
        delete args;
        s_ttsDlTask = nullptr;
        return false;
    }
    return true;
}

}  // namespace nasha::relay
