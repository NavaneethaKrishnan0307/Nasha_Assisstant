#include "http_server.h"
#include "audio_output.h"
#include "display_ili9341.h"
#include "sync_store.h"
#include "udp_audio_receiver.h"
#include "wifi_manager.h"
#include "cJSON.h"
#include "esp_heap_caps.h"
#include "esp_http_server.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include <cstring>
#include <string>

namespace nasha::http {

static const char* TAG = "nasha_http";
static httpd_handle_t s_server = nullptr;

// PSRAM-backed Animation Studio player state (exact LBST/LBDT/LBED protocol)
struct AnimCfg {
    uint16_t width = 0;
    uint16_t height = 0;
    uint8_t fps = 10;
    uint16_t frameCount = 0;
    uint32_t totalBytes = 0;
    uint32_t expectedCrc = 0;
    uint16_t totalChunks = 0;
    uint8_t pixelFormat = 1;
    bool loop = true;
    uint16_t fgColor = 0x07FF;
    uint16_t bgColor = 0x0000;
};

static AnimCfg s_animCfg;
static uint8_t* s_animBuf = nullptr;
static volatile bool s_animReady = false;
static volatile bool s_animPlaying = false;
static volatile bool s_animCleared = false;
static TaskHandle_t s_animTask = nullptr;
static uint8_t s_pktStage[2048];
static size_t s_pktStageLen = 0;
static bool s_rxActive = false;
static uint32_t s_rxBytes = 0;
static uint16_t s_rxExpectedChunk = 0;

static uint32_t animCrc32(const uint8_t* data, size_t len, uint32_t seed = 0) {
    uint32_t crc = ~seed;
    for (size_t i = 0; i < len; ++i) {
        crc ^= data[i];
        for (int b = 0; b < 8; ++b) {
            crc = (crc & 1) ? ((crc >> 1) ^ 0xEDB88320U) : (crc >> 1);
        }
    }
    return ~crc;
}

static void animResetRx() {
    s_rxActive = false;
    s_rxBytes = 0;
    s_rxExpectedChunk = 0;
    s_animReady = false;
    s_animPlaying = false;
    nasha::display::setAnimationActive(false);
    if (s_animBuf) {
        free(s_animBuf);
        s_animBuf = nullptr;
    }
}

static void animProcessPacket(const uint8_t* pkt, size_t len) {
    if (len >= 24 && std::memcmp(pkt, "LBST", 4) == 0) {
        animResetRx();
        std::memcpy(&s_animCfg.width, pkt + 4, 2);
        std::memcpy(&s_animCfg.height, pkt + 6, 2);
        s_animCfg.fps = pkt[8] ? pkt[8] : 10;
        std::memcpy(&s_animCfg.frameCount, pkt + 9, 2);
        std::memcpy(&s_animCfg.totalBytes, pkt + 11, 4);
        std::memcpy(&s_animCfg.expectedCrc, pkt + 15, 4);
        std::memcpy(&s_animCfg.totalChunks, pkt + 19, 2);
        s_animCfg.pixelFormat = pkt[22];
        s_animCfg.loop = (pkt[23] & 0x01) != 0;
        if (len >= 28 && (pkt[23] & 0x02) != 0) {
            std::memcpy(&s_animCfg.fgColor, pkt + 24, 2);
            std::memcpy(&s_animCfg.bgColor, pkt + 26, 2);
        } else {
            s_animCfg.fgColor = 0x07FF;
            s_animCfg.bgColor = 0x0000;
        }
        if (s_animCfg.totalBytes > 0 && s_animCfg.totalBytes <= 6U * 1024U * 1024U) {
            s_animBuf = static_cast<uint8_t*>(heap_caps_malloc(s_animCfg.totalBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
            if (s_animBuf) {
                s_rxActive = true;
                ESP_LOGI(TAG, "Anim RX start: %ux%u %ufps %u frames (%lu bytes, fmt=%u)",
                         s_animCfg.width, s_animCfg.height, s_animCfg.fps,
                         s_animCfg.frameCount, static_cast<unsigned long>(s_animCfg.totalBytes),
                         s_animCfg.pixelFormat);
            }
        }
    } else if (s_rxActive && len >= 16 && std::memcmp(pkt, "LBDT", 4) == 0) {
        uint16_t idx = 0, plen = 0;
        std::memcpy(&idx, pkt + 4, 2);
        std::memcpy(&plen, pkt + 8, 2);
        if (len < static_cast<size_t>(12 + plen + 4) || idx != s_rxExpectedChunk) {
            animResetRx();
            return;
        }
        const uint8_t* payload = pkt + 12;
        uint32_t crc = 0;
        std::memcpy(&crc, pkt + 12 + plen, 4);
        if (animCrc32(payload, plen) != crc || !s_animBuf || s_rxBytes + plen > s_animCfg.totalBytes) {
            animResetRx();
            return;
        }
        std::memcpy(s_animBuf + s_rxBytes, payload, plen);
        s_rxBytes += plen;
        s_rxExpectedChunk++;
    } else if (s_rxActive && len >= 12 && std::memcmp(pkt, "LBED", 4) == 0) {
        uint32_t actualCrc = s_animBuf ? animCrc32(s_animBuf, s_rxBytes) : 0;
        if (actualCrc == s_animCfg.expectedCrc && s_rxBytes == s_animCfg.totalBytes) {
            s_rxActive = false;
            s_animReady = true;
            s_animPlaying = true;
            s_animCleared = false;
            ESP_LOGI(TAG, "Anim VERIFIED (%lu bytes) -> playing full-screen!", static_cast<unsigned long>(s_rxBytes));
        } else {
            ESP_LOGW(TAG, "Anim CRC mismatch (got 0x%08lX exp 0x%08lX)",
                     static_cast<unsigned long>(actualCrc), static_cast<unsigned long>(s_animCfg.expectedCrc));
            animResetRx();
        }
    }
}

static void animFeedBytes(const uint8_t* data, size_t len) {
    size_t pos = 0;
    while (pos < len) {
        size_t take = len - pos;
        size_t space = sizeof(s_pktStage) - s_pktStageLen;
        if (take > space) take = space;
        std::memcpy(s_pktStage + s_pktStageLen, data + pos, take);
        s_pktStageLen += take;
        pos += take;

        while (s_pktStageLen >= 4) {
            size_t pktLen = 0;
            if (std::memcmp(s_pktStage, "LBST", 4) == 0) {
                if (s_pktStageLen < 24) break;
                bool hasColors = (s_pktStage[23] & 0x02) != 0;
                pktLen = hasColors ? 28 : 24;
            } else if (std::memcmp(s_pktStage, "LBDT", 4) == 0) {
                if (s_pktStageLen < 12) break;
                uint16_t plen = 0;
                std::memcpy(&plen, s_pktStage + 8, 2);
                pktLen = static_cast<size_t>(12 + plen + 4);
            } else if (std::memcmp(s_pktStage, "LBED", 4) == 0) {
                pktLen = 12;
            } else {
                std::memmove(s_pktStage, s_pktStage + 1, s_pktStageLen - 1);
                s_pktStageLen--;
                continue;
            }
            if (s_pktStageLen < pktLen) break;
            animProcessPacket(s_pktStage, pktLen);
            size_t rem = s_pktStageLen - pktLen;
            if (rem > 0) std::memmove(s_pktStage, s_pktStage + pktLen, rem);
            s_pktStageLen = rem;
        }
    }
}

static void animPlayTask(void*) {
    uint16_t curFrame = 0;
    while (true) {
        if (s_animPlaying && s_animReady && s_animBuf && !nasha::audio_out::isPlaying()) {
            nasha::display::setAnimationActive(true);
            if (!s_animCleared) {
                nasha::display::clearFullScreen();
                s_animCleared = true;
                curFrame = 0;
            }
            uint32_t frameBytes = (s_animCfg.pixelFormat == 0)
                ? static_cast<uint32_t>(((s_animCfg.width + 7) / 8) * s_animCfg.height)
                : static_cast<uint32_t>(s_animCfg.width) * s_animCfg.height * 2U;
            if (s_animCfg.frameCount > 0 && static_cast<uint32_t>(curFrame) * frameBytes + frameBytes <= s_animCfg.totalBytes) {
                nasha::display::renderAnimationFrame(
                    s_animBuf + curFrame * frameBytes,
                    s_animCfg.width,
                    s_animCfg.height,
                    s_animCfg.pixelFormat,
                    s_animCfg.fgColor,
                    s_animCfg.bgColor
                );
                if (curFrame + 1 < s_animCfg.frameCount) curFrame++;
                else if (s_animCfg.loop) curFrame = 0;
            }
            uint32_t delayMs = (s_animCfg.fps > 0) ? (1000U / s_animCfg.fps) : 100U;
            if (delayMs < 20U) delayMs = 20U;
            vTaskDelay(pdMS_TO_TICKS(delayMs));
        } else {
            nasha::display::setAnimationActive(false);
            vTaskDelay(pdMS_TO_TICKS(50));
        }
    }
}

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

static esp_err_t sendJsonClose(httpd_req_t* req, const char* json, ssize_t len = HTTPD_RESP_USE_STRLEN) {
    httpd_resp_set_type(req, "application/json");
    httpd_resp_set_hdr(req, "Connection", "close");
    return httpd_resp_send(req, json, len);
}

static esp_err_t handleWifiStatus(httpd_req_t* req) {
    std::string json = nasha::wifi::getStatusJson();
    return sendJsonClose(req, json.c_str(), static_cast<ssize_t>(json.size()));
}

static esp_err_t handleWifiScan(httpd_req_t* req) {
    std::string json = nasha::wifi::scanNetworksJson();
    return sendJsonClose(req, json.c_str(), static_cast<ssize_t>(json.size()));
}

static esp_err_t handleWifiProvision(httpd_req_t* req) {
    std::string body = readBody(req, 1024);
    cJSON* doc = cJSON_Parse(body.c_str());
    if (!doc) {
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"message\":\"Invalid JSON\"}");
    }
    const cJSON* jSsid = cJSON_GetObjectItem(doc, "ssid");
    const cJSON* jPass = cJSON_GetObjectItem(doc, "password");
    if (!cJSON_IsString(jSsid) || std::strlen(jSsid->valuestring) == 0) {
        cJSON_Delete(doc);
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"message\":\"SSID required\"}");
    }
    std::string ssid = jSsid->valuestring;
    std::string pass = cJSON_IsString(jPass) ? jPass->valuestring : "";
    cJSON_Delete(doc);

    nasha::wifi::provisionAndConnect(ssid, pass);
    std::string status = nasha::wifi::getStatusJson();
    return sendJsonClose(req, status.c_str(), static_cast<ssize_t>(status.size()));
}

static esp_err_t handleWifiReset(httpd_req_t* req) {
    nasha::wifi::clearCredentials();
    nasha::wifi::startSoftAp();
    nasha::display::showWifiSetup("Nasha_Setup_AP", "192.168.4.1");
    return sendJsonClose(req, "{\"ok\":true,\"mode\":\"ap\"}");
}

static esp_err_t handleStudioStatus(httpd_req_t* req) {
    auto u = nasha::udp_audio::getStats();
    cJSON* root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "device", "Nasha ESP32-S3");
    cJSON_AddStringToObject(root, "display", "ILI9341");
    cJSON_AddNumberToObject(root, "width", 320);
    cJSON_AddNumberToObject(root, "height", 240);
    cJSON_AddBoolToObject(root, "psram", heap_caps_get_free_size(MALLOC_CAP_SPIRAM) > 0);
    cJSON_AddBoolToObject(root, "animReady", s_animReady);
    cJSON_AddNumberToObject(root, "frameCount", s_animCfg.frameCount);
    cJSON_AddStringToObject(root, "status", s_animPlaying ? "playing" : "ready");
    cJSON_AddStringToObject(root, "ip", nasha::wifi::getIpAddress().c_str());
    // Exact LocalWifiAudioStreamer / phone-receiver telemetry fields
    cJSON_AddNumberToObject(root, "udpPort", 8888);
    cJSON_AddBoolToObject(root, "receiving", u.receiving);
    cJSON_AddBoolToObject(root, "playing", u.playing);
    cJSON_AddNumberToObject(root, "sampleRate", static_cast<double>(u.sampleRateHz));
    cJSON_AddNumberToObject(root, "bufferFillPct", static_cast<double>(u.bufferFillPct));
    cJSON_AddNumberToObject(root, "packetsRx", static_cast<double>(u.packetsRx));
    cJSON_AddNumberToObject(root, "packetsDropped", static_cast<double>(u.packetsDropped));
    cJSON_AddNumberToObject(root, "underruns", static_cast<double>(u.underruns));
    char* printed = cJSON_PrintUnformatted(root);
    esp_err_t err = sendJsonClose(req, printed ? printed : "{}");
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return err;
}

static esp_err_t handleAudioStreamStart(httpd_req_t* req) {
    std::string body = readBody(req, 1024);
    int sampleRate = 48000;
    if (!body.empty()) {
        cJSON* doc = cJSON_Parse(body.c_str());
        if (doc) {
            if (const cJSON* jsr = cJSON_GetObjectItem(doc, "sampleRate"); cJSON_IsNumber(jsr)) {
                sampleRate = jsr->valueint;
            }
            cJSON_Delete(doc);
        }
    }
    nasha::udp_audio::clearBuffer();
    nasha::audio_out::startMusicStream(/*isLanUdp=*/true);
    char resp[128];
    snprintf(resp, sizeof(resp), "{\"ok\":true,\"udpPort\":8888,\"sampleRate\":%d}", sampleRate);
    return sendJsonClose(req, resp);
}

static esp_err_t handleAudioStreamStop(httpd_req_t* req) {
    nasha::udp_audio::clearBuffer();
    return sendJsonClose(req, "{\"stopped\":true}");
}

static esp_err_t handleAudioStreamStatus(httpd_req_t* req) {
    auto u = nasha::udp_audio::getStats();
    cJSON* root = cJSON_CreateObject();
    cJSON_AddBoolToObject(root, "connected", true);
    cJSON_AddBoolToObject(root, "receiving", u.receiving);
    cJSON_AddBoolToObject(root, "playing", u.playing);
    cJSON_AddNumberToObject(root, "bufferFillPct", static_cast<double>(u.bufferFillPct));
    cJSON_AddNumberToObject(root, "underruns", static_cast<double>(u.underruns));
    cJSON_AddNumberToObject(root, "packetsRx", static_cast<double>(u.packetsRx));
    cJSON_AddNumberToObject(root, "packetsDropped", static_cast<double>(u.packetsDropped));
    cJSON_AddNumberToObject(root, "sampleRate", static_cast<double>(u.sampleRateHz));
    char* printed = cJSON_PrintUnformatted(root);
    esp_err_t err = sendJsonClose(req, printed ? printed : "{}");
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return err;
}

static esp_err_t handleAudioControl(httpd_req_t* req) {
    std::string body = readBody(req, 1024);
    cJSON* doc = cJSON_Parse(body.c_str());
    if (doc) {
        if (const cJSON* jv = cJSON_GetObjectItem(doc, "volume"); cJSON_IsNumber(jv)) {
            int pct = jv->valueint;
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
            nasha::audio_out::setVolume(static_cast<float>(pct) / 100.0f);
        }
        if (const cJSON* jm = cJSON_GetObjectItem(doc, "muted"); cJSON_IsBool(jm)) {
            nasha::audio_out::setMuted(cJSON_IsTrue(jm));
        }
        if (const cJSON* ja = cJSON_GetObjectItem(doc, "action"); cJSON_IsString(ja)) {
            if (std::strcmp(ja->valuestring, "stop") == 0 || std::strcmp(ja->valuestring, "clear") == 0) {
                nasha::udp_audio::clearBuffer();
            }
        }
        cJSON_Delete(doc);
    }
    return sendJsonClose(req, "{\"ok\":true}");
}

static esp_err_t handleAnimUpload(httpd_req_t* req) {
    size_t remaining = req->content_len;
    if (remaining < 24) {
        httpd_resp_set_status(req, "400 Bad Request");
        return httpd_resp_sendstr(req, "{\"ok\":false,\"message\":\"Empty animation stream\"}");
    }
    s_pktStageLen = 0;
    uint8_t buf[1024];
    size_t totalRead = 0;
    while (remaining > 0) {
        size_t toRead = remaining > sizeof(buf) ? sizeof(buf) : remaining;
        int r = httpd_req_recv(req, reinterpret_cast<char*>(buf), toRead);
        if (r <= 0) {
            if (r == HTTPD_SOCK_ERR_TIMEOUT) continue;
            animResetRx();
            httpd_resp_set_status(req, "500 Internal Server Error");
            return httpd_resp_sendstr(req, "{\"ok\":false,\"message\":\"Upload interrupted\"}");
        }
        animFeedBytes(buf, static_cast<size_t>(r));
        totalRead += static_cast<size_t>(r);
        remaining -= static_cast<size_t>(r);
    }

    cJSON* root = cJSON_CreateObject();
    cJSON_AddBoolToObject(root, "ok", s_animReady);
    cJSON_AddBoolToObject(root, "verified", s_animReady);
    cJSON_AddStringToObject(root, "storage", "PSRAM");
    cJSON_AddNumberToObject(root, "crc32", static_cast<double>(s_animCfg.expectedCrc));
    cJSON_AddNumberToObject(root, "bytes", static_cast<double>(totalRead));
    char* printed = cJSON_PrintUnformatted(root);
    httpd_resp_set_type(req, "application/json");
    esp_err_t err = httpd_resp_sendstr(req, printed ? printed : "{}");
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return err;
}

static esp_err_t handleAnimAbort(httpd_req_t* req) {
    animResetRx();
    httpd_resp_set_type(req, "application/json");
    return httpd_resp_sendstr(req, "{\"ok\":true,\"aborted\":true}");
}

static esp_err_t handleDisplayPost(httpd_req_t* req) {
    std::string body = readBody(req, 16384);
    if (body.empty()) {
        httpd_resp_set_status(req, "400 Bad Request");
        return httpd_resp_sendstr(req, "{\"ok\":false}");
    }
    httpd_resp_set_type(req, "application/json");
    return httpd_resp_sendstr(req, "{\"ok\":true}");
}

esp_err_t startServer() {
    if (s_server) return ESP_OK;
    httpd_config_t cfg = HTTPD_DEFAULT_CONFIG();
    cfg.max_uri_handlers = 16;
    cfg.max_open_sockets = 5;      // Leave plenty of lwIP sockets free for WSS relay + UDP 8888
    cfg.lru_purge_enable = true;   // Auto-evict oldest idle socket to prevent errno 23 (ENFILE)
    cfg.recv_wait_timeout = 3;
    cfg.send_wait_timeout = 3;
    cfg.stack_size = 6144;
    if (httpd_start(&s_server, &cfg) != ESP_OK) {
        ESP_LOGE(TAG, "Failed to start HTTP provisioning/studio server");
        return ESP_FAIL;
    }

    const httpd_uri_t routes[] = {
        {"/wifi/status",        HTTP_GET,  handleWifiStatus,        nullptr},
        {"/wifi/scan",          HTTP_GET,  handleWifiScan,          nullptr},
        {"/wifi/provision",     HTTP_POST, handleWifiProvision,     nullptr},
        {"/wifi/reset",         HTTP_POST, handleWifiReset,         nullptr},
        {"/status",             HTTP_GET,  handleStudioStatus,      nullptr},
        {"/control",            HTTP_POST, handleAudioControl,      nullptr},
        {"/audio/stream/start", HTTP_POST, handleAudioStreamStart,  nullptr},
        {"/audio/stream/stop",  HTTP_POST, handleAudioStreamStop,   nullptr},
        {"/audio/stream/status",HTTP_GET,  handleAudioStreamStatus, nullptr},
        {"/upload",             HTTP_POST, handleAnimUpload,        nullptr},
        {"/upload/abort",       HTTP_POST, handleAnimAbort,         nullptr},
        {"/display",            HTTP_POST, handleDisplayPost,       nullptr},
    };
    for (const auto& r : routes) {
        httpd_register_uri_handler(s_server, &r);
    }
    if (!s_animTask) {
        xTaskCreatePinnedToCore(animPlayTask, "nasha_anim", 4096, nullptr, 1, &s_animTask, 0);
    }
    ESP_LOGI(TAG, "HTTP server ready: /wifi/*, /audio/stream/*, /status, /upload (PSRAM anim player), /display");
    return ESP_OK;
}

void stopServer() {
    if (s_server) {
        httpd_stop(s_server);
        s_server = nullptr;
    }
}

}  // namespace nasha::http
