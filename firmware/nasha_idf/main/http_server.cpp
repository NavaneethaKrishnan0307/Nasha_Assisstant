#include "http_server.h"
#include "anim_player.h"
#include "audio_output.h"
#include "display_ili9341.h"
#include "lovebot_ui.h"
#include "sd_store.h"
#include "sync_store.h"
#include "tone_store.h"
#include "udp_audio_receiver.h"
#include "wifi_manager.h"
#include "cJSON.h"
#include "esp_heap_caps.h"
#include "esp_http_server.h"
#include "esp_jpeg_common.h"
#include "esp_jpeg_dec.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include <cstdlib>
#include <cstring>
#include <string>

namespace nasha::http {

static const char* TAG = "nasha_http";
static httpd_handle_t s_server = nullptr;

// Fixed, reusable live JPEG video frame buffers (zero PSRAM growth for 23-min or 3-hr videos!)
static constexpr size_t kMaxVideoJpegBytes = 96U * 1024U;
static SemaphoreHandle_t s_vidMtx = nullptr;
static uint8_t* s_vidInBuf = nullptr;
static uint8_t* s_vidOutBuf = nullptr;
static size_t s_vidOutCap = 0;
static bool s_vidActive = false;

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

static esp_timer_handle_t s_deferredWifiTimer = nullptr;
static std::string s_pendingWifiSsid;
static std::string s_pendingWifiPass;

static void onDeferredWifiConnect(void*) {
    if (!s_pendingWifiSsid.empty()) {
        std::string ssid = s_pendingWifiSsid;
        std::string pass = s_pendingWifiPass;
        s_pendingWifiSsid.clear();
        s_pendingWifiPass.clear();
        ESP_LOGI(TAG, "Applying provisioned Wi-Fi SSID='%s' (deferred after HTTP 200)", ssid.c_str());
        nasha::wifi::provisionAndConnect(ssid, pass);
    }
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

    ESP_LOGI(TAG, "POST /wifi/provision received: ssid='%s' passLen=%u",
             ssid.c_str(), static_cast<unsigned>(pass.size()));
    nasha::wifi::saveCredentials(ssid, pass);

    // Reply HTTP 200 FIRST so APSTA radio channel hop never drops the client's response!
    s_pendingWifiSsid = ssid;
    s_pendingWifiPass = pass;
    if (!s_deferredWifiTimer) {
        esp_timer_create_args_t ta = {};
        ta.callback = &onDeferredWifiConnect;
        ta.name = "nasha_wifi_apply";
        esp_timer_create(&ta, &s_deferredWifiTimer);
    }
    if (s_deferredWifiTimer) {
        esp_timer_stop(s_deferredWifiTimer);
        esp_timer_start_once(s_deferredWifiTimer, 350000ULL);
    }
    cJSON* resp = cJSON_CreateObject();
    cJSON_AddBoolToObject(resp, "ok", true);
    cJSON_AddBoolToObject(resp, "connected", false);
    cJSON_AddStringToObject(resp, "mode", nasha::wifi::isSoftApActive() ? "apsta" : "sta");
    cJSON_AddStringToObject(resp, "ssid", ssid.c_str());
    cJSON_AddStringToObject(resp, "ip", nasha::wifi::getIpAddress().c_str());
    char* printed = cJSON_PrintUnformatted(resp);
    esp_err_t err = sendJsonClose(req, printed ? printed : "{\"ok\":true}");
    if (printed) cJSON_free(printed);
    cJSON_Delete(resp);
    return err;
}

static esp_err_t handleWifiReset(httpd_req_t* req) {
    nasha::wifi::clearCredentials();
    nasha::wifi::startSoftAp();
    nasha::display::showWifiSetup("Nasha_Setup_AP", "192.168.4.1");
    return sendJsonClose(req, "{\"ok\":true,\"mode\":\"ap\"}");
}

static esp_err_t handleStudioStatus(httpd_req_t* req) {
    auto u = nasha::udp_audio::getStats();
    auto a = nasha::anim::getStatus();
    cJSON* root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "device", "Nasha ESP32-S3");
    cJSON_AddStringToObject(root, "display", "ILI9341");
    cJSON_AddNumberToObject(root, "width", 320);
    cJSON_AddNumberToObject(root, "height", 240);
    cJSON_AddBoolToObject(root, "psram", a.freePsramBytes > 0);
    cJSON_AddNumberToObject(root, "freePsramBytes", static_cast<double>(a.freePsramBytes));
    cJSON_AddNumberToObject(root, "maxAllocBytes", static_cast<double>(a.maxAllocBytes));
    cJSON_AddBoolToObject(root, "animReady", a.ready);
    cJSON_AddBoolToObject(root, "animPlaying", a.playing);
    cJSON_AddBoolToObject(root, "videoStream", true);
    cJSON_AddBoolToObject(root, "videoActive", s_vidActive);
    cJSON_AddNumberToObject(root, "frameCount", a.frameCount);
    cJSON_AddStringToObject(root, "status", a.playing ? "playing" : (a.ready ? "paused" : "ready"));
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

static esp_err_t sendTuningJson(httpd_req_t* req) {
    auto t = nasha::audio_out::getTuning();
    auto u = nasha::udp_audio::getStats();
    cJSON* root = cJSON_CreateObject();
    cJSON_AddBoolToObject(root, "ok", true);
    cJSON_AddNumberToObject(root, "musicLanPrebufMs", t.musicLanPrebufMs);
    cJSON_AddNumberToObject(root, "musicLanWarmResumeMs", t.musicLanWarmResumeMs);
    cJSON_AddNumberToObject(root, "underrunGraceMs", t.underrunGraceMs);
    cJSON_AddNumberToObject(root, "silentUdpFlushMs", t.silentUdpFlushMs);
    cJSON_AddNumberToObject(root, "musicWssPrebufMs", t.musicWssPrebufMs);
    cJSON_AddNumberToObject(root, "silentWssFlushMs", t.silentWssFlushMs);
    cJSON_AddNumberToObject(root, "udpRcvBufKb", t.udpRcvBufKb);
    cJSON_AddNumberToObject(root, "streamIdleTimeoutMs", t.streamIdleTimeoutMs);
    cJSON_AddNumberToObject(root, "volumePct", t.volumePct);
    cJSON_AddNumberToObject(root, "underruns", static_cast<double>(u.underruns));
    cJSON_AddNumberToObject(root, "packetsDropped", static_cast<double>(u.packetsDropped));
    cJSON_AddNumberToObject(root, "bufferFillPct", static_cast<double>(u.bufferFillPct));
    char* printed = cJSON_PrintUnformatted(root);
    esp_err_t err = sendJsonClose(req, printed ? printed : "{\"ok\":true}");
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return err;
}

static esp_err_t handleAudioTuningGet(httpd_req_t* req) {
    return sendTuningJson(req);
}

static esp_err_t handleAudioTuningPost(httpd_req_t* req) {
    std::string body = readBody(req, 1024);
    auto t = nasha::audio_out::getTuning();
    if (!body.empty()) {
        cJSON* doc = cJSON_Parse(body.c_str());
        if (!doc) {
            httpd_resp_set_status(req, "400 Bad Request");
            return sendJsonClose(req, "{\"ok\":false,\"error\":\"Invalid JSON\"}");
        }
        auto readNum = [&](const char* key, uint32_t& out) {
            if (const cJSON* j = cJSON_GetObjectItem(doc, key); cJSON_IsNumber(j) && j->valuedouble >= 0.0) {
                out = static_cast<uint32_t>(j->valuedouble + 0.5);
            }
        };
        readNum("musicLanPrebufMs", t.musicLanPrebufMs);
        readNum("musicLanWarmResumeMs", t.musicLanWarmResumeMs);
        readNum("underrunGraceMs", t.underrunGraceMs);
        readNum("silentUdpFlushMs", t.silentUdpFlushMs);
        readNum("musicWssPrebufMs", t.musicWssPrebufMs);
        readNum("silentWssFlushMs", t.silentWssFlushMs);
        readNum("udpRcvBufKb", t.udpRcvBufKb);
        readNum("streamIdleTimeoutMs", t.streamIdleTimeoutMs);
        readNum("volumePct", t.volumePct);
        cJSON_Delete(doc);
    }
    nasha::audio_out::setTuning(t, /*persistNvs=*/true);
    auto applied = nasha::audio_out::getTuning();
    nasha::udp_audio::applyTuning(applied.udpRcvBufKb, applied.streamIdleTimeoutMs);
    return sendTuningJson(req);
}

static esp_err_t handleAudioControl(httpd_req_t* req) {
    std::string body = readBody(req, 1024);
    cJSON* doc = cJSON_Parse(body.c_str());
    if (doc) {
        if (const cJSON* jv = cJSON_GetObjectItem(doc, "volume"); cJSON_IsNumber(jv)) {
            int pct = static_cast<int>(jv->valuedouble + 0.5);
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
            nasha::audio_out::setVolume(static_cast<float>(pct) / 100.0f);
        }
        if (const cJSON* jt = cJSON_GetObjectItem(doc, "toneVolume"); cJSON_IsNumber(jt)) {
            nasha::sync::setToneVolumePct(static_cast<int>(jt->valuedouble + 0.5));
        }
        if (const cJSON* jm = cJSON_GetObjectItem(doc, "muted"); cJSON_IsBool(jm)) {
            nasha::audio_out::setMuted(cJSON_IsTrue(jm));
        }
        if (const cJSON* ja = cJSON_GetObjectItem(doc, "action"); cJSON_IsString(ja)) {
            if (std::strcmp(ja->valuestring, "stop") == 0 || std::strcmp(ja->valuestring, "clear") == 0) {
                nasha::tone_store::stopPlayback();
                nasha::udp_audio::clearBuffer();
            }
        }
        cJSON_Delete(doc);
    }
    return sendJsonClose(req, "{\"ok\":true}");
}

static esp_err_t handleAnimUpload(httpd_req_t* req) {
    // Switching back from live video to looped PSRAM animation
    s_vidActive = false;
    nasha::display::setVideoActive(false);
    size_t remaining = req->content_len;
    if (remaining < 24) {
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"verified\":false,\"message\":\"Empty animation stream\"}");
    }
    nasha::anim::resetHttpStaging();
    char q[128] = {0};
    char exprName[48] = "expression";
    if (httpd_req_get_url_query_str(req, q, sizeof(q)) == ESP_OK) {
        httpd_query_key_value(q, "name", exprName, sizeof(exprName));
    }
    nasha::anim::setPendingName(exprName);
    uint8_t buf[2048];
    size_t totalRead = 0;
    while (remaining > 0) {
        size_t toRead = remaining > sizeof(buf) ? sizeof(buf) : remaining;
        int r = httpd_req_recv(req, reinterpret_cast<char*>(buf), toRead);
        if (r <= 0) {
            if (r == HTTPD_SOCK_ERR_TIMEOUT) continue;
            nasha::anim::abortRx(/*notifyRelay=*/false);
            httpd_resp_set_status(req, "500 Internal Server Error");
            return sendJsonClose(req, "{\"ok\":false,\"verified\":false,\"message\":\"Upload interrupted\"}");
        }
        nasha::anim::feedBytes(buf, static_cast<size_t>(r));
        totalRead += static_cast<size_t>(r);
        remaining -= static_cast<size_t>(r);
    }

    auto st = nasha::anim::getStatus();
    const bool ok = st.ready && st.lastError[0] == '\0';
    if (!ok) {
        bool isOom = (std::strstr(st.lastError, "PSRAM") != nullptr ||
                      std::strstr(st.lastError, "Too large") != nullptr ||
                      std::strstr(st.lastError, "oom") != nullptr);
        httpd_resp_set_status(req, isOom ? "507 Insufficient Storage" : "400 Bad Request");
    }

    cJSON* root = cJSON_CreateObject();
    cJSON_AddBoolToObject(root, "ok", ok);
    cJSON_AddBoolToObject(root, "verified", ok);
    cJSON_AddStringToObject(root, "storage", "PSRAM");
    cJSON_AddNumberToObject(root, "crc32", static_cast<double>(st.crc32));
    cJSON_AddNumberToObject(root, "bytes", static_cast<double>(totalRead));
    cJSON_AddNumberToObject(root, "frameCount", st.frameCount);
    cJSON_AddNumberToObject(root, "freePsramBytes", static_cast<double>(st.freePsramBytes));
    cJSON_AddNumberToObject(root, "maxAllocBytes", static_cast<double>(st.maxAllocBytes));
    if (!ok) {
        cJSON_AddStringToObject(root, "message", st.lastError[0] ? st.lastError : "Verification failed");
    } else {
        cJSON_AddStringToObject(root, "message", "Verified in PSRAM and playing");
    }
    char* printed = cJSON_PrintUnformatted(root);
    esp_err_t err = sendJsonClose(req, printed ? printed : "{}");
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return err;
}

static esp_err_t handleAnimAbort(httpd_req_t* req) {
    nasha::anim::abortRx(/*notifyRelay=*/false);
    return sendJsonClose(req, "{\"ok\":true,\"aborted\":true}");
}

static esp_err_t handleAnimControl(httpd_req_t* req) {
    std::string body = readBody(req, 512);
    cJSON* doc = cJSON_Parse(body.c_str());
    const char* action = "status";
    if (doc) {
        if (const cJSON* ja = cJSON_GetObjectItem(doc, "action"); cJSON_IsString(ja) && ja->valuestring[0]) {
            action = ja->valuestring;
        }
    }
    std::string msg;
    if (std::strcmp(action, "play") == 0 || std::strcmp(action, "resume") == 0 ||
        std::strcmp(action, "stop") == 0 || std::strcmp(action, "clear") == 0) {
        s_vidActive = false;
        nasha::display::setVideoActive(false);
    }
    bool ok = nasha::anim::control(action, msg);
    if (doc) cJSON_Delete(doc);

    auto st = nasha::anim::getStatus();
    if (!ok) httpd_resp_set_status(req, "400 Bad Request");
    cJSON* root = cJSON_CreateObject();
    cJSON_AddBoolToObject(root, "ok", ok);
    cJSON_AddBoolToObject(root, "animReady", st.ready);
    cJSON_AddBoolToObject(root, "animPlaying", st.playing);
    cJSON_AddNumberToObject(root, "frameCount", st.frameCount);
    cJSON_AddNumberToObject(root, "freePsramBytes", static_cast<double>(st.freePsramBytes));
    cJSON_AddNumberToObject(root, "maxAllocBytes", static_cast<double>(st.maxAllocBytes));
    cJSON_AddStringToObject(root, "message", msg.c_str());
    char* printed = cJSON_PrintUnformatted(root);
    esp_err_t err = sendJsonClose(req, printed ? printed : "{}");
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return err;
}

static esp_err_t handleVideoFrame(httpd_req_t* req) {
    const size_t len = req->content_len;
    if (len < 16 || len > kMaxVideoJpegBytes) {
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"message\":\"Invalid JPEG frame size\"}");
    }
    if (!s_vidMtx) s_vidMtx = xSemaphoreCreateMutex();
    if (xSemaphoreTake(s_vidMtx, pdMS_TO_TICKS(500)) != pdTRUE) {
        httpd_resp_set_status(req, "503 Service Unavailable");
        return sendJsonClose(req, "{\"ok\":false,\"message\":\"Video decoder busy\"}");
    }

    if (!s_vidInBuf) {
        s_vidInBuf = static_cast<uint8_t*>(
            heap_caps_malloc(kMaxVideoJpegBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)
        );
    }
    if (!s_vidInBuf) {
        xSemaphoreGive(s_vidMtx);
        httpd_resp_set_status(req, "507 Insufficient Storage");
        return sendJsonClose(req, "{\"ok\":false,\"message\":\"No PSRAM for JPEG input\"}");
    }

    size_t got = 0;
    while (got < len) {
        int r = httpd_req_recv(req, reinterpret_cast<char*>(s_vidInBuf + got), len - got);
        if (r <= 0) {
            if (r == HTTPD_SOCK_ERR_TIMEOUT) continue;
            xSemaphoreGive(s_vidMtx);
            httpd_resp_set_status(req, "400 Bad Request");
            return sendJsonClose(req, "{\"ok\":false,\"message\":\"Frame receive interrupted\"}");
        }
        got += static_cast<size_t>(r);
    }

    // Pause any looped PSRAM animation & lock out STANDBY eyes while live video is active.
    if (!s_vidActive) {
        std::string ignoreMsg;
        nasha::anim::control("pause", ignoreMsg);
        s_vidActive = true;
    }
    nasha::display::setVideoActive(true);

    jpeg_dec_config_t decCfg = DEFAULT_JPEG_DEC_CONFIG();
    decCfg.output_type = JPEG_PIXEL_FORMAT_RGB565_BE;
    jpeg_dec_handle_t dec = nullptr;
    jpeg_error_t jerr = jpeg_dec_open(&decCfg, &dec);
    if (jerr != JPEG_ERR_OK || !dec) {
        xSemaphoreGive(s_vidMtx);
        httpd_resp_set_status(req, "500 Internal Server Error");
        return sendJsonClose(req, "{\"ok\":false,\"message\":\"JPEG decoder open failed\"}");
    }

    jpeg_dec_io_t io = {};
    io.inbuf = s_vidInBuf;
    io.inbuf_len = static_cast<int>(len);
    jpeg_dec_header_info_t info = {};
    jerr = jpeg_dec_parse_header(dec, &io, &info);
    int outLen = 0;
    if (jerr == JPEG_ERR_OK) {
        jerr = jpeg_dec_get_outbuf_len(dec, &outLen);
    }
    if (jerr != JPEG_ERR_OK || outLen <= 0 || outLen > 320 * 240 * 2 + 4096) {
        jpeg_dec_close(dec);
        xSemaphoreGive(s_vidMtx);
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"message\":\"Unsupported JPEG frame header\"}");
    }

    if (!s_vidOutBuf || s_vidOutCap < static_cast<size_t>(outLen)) {
        if (s_vidOutBuf) {
            jpeg_free_align(s_vidOutBuf);
            s_vidOutBuf = nullptr;
            s_vidOutCap = 0;
        }
        s_vidOutBuf = static_cast<uint8_t*>(jpeg_calloc_align(static_cast<size_t>(outLen), 16));
        if (s_vidOutBuf) s_vidOutCap = static_cast<size_t>(outLen);
    }
    if (!s_vidOutBuf) {
        jpeg_dec_close(dec);
        xSemaphoreGive(s_vidMtx);
        httpd_resp_set_status(req, "507 Insufficient Storage");
        return sendJsonClose(req, "{\"ok\":false,\"message\":\"No RAM for JPEG output\"}");
    }

    io.outbuf = s_vidOutBuf;
    io.out_size = outLen;
    jerr = jpeg_dec_process(dec, &io);
    jpeg_dec_close(dec);

    if (jerr != JPEG_ERR_OK) {
        xSemaphoreGive(s_vidMtx);
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"message\":\"JPEG decode failed\"}");
    }

    nasha::display::setVideoActive(true);
    nasha::display::renderAnimationFrame(
        s_vidOutBuf,
        info.width,
        info.height,
        /*pixelFormat=*/1, // RGB565_BE matches s_fb byte-for-byte
        0,
        0
    );
    xSemaphoreGive(s_vidMtx);

    char resp[96];
    snprintf(resp, sizeof(resp), "{\"ok\":true,\"w\":%u,\"h\":%u,\"bytes\":%u}",
             info.width, info.height, static_cast<unsigned>(len));
    return sendJsonClose(req, resp);
}

static esp_err_t handleVideoStop(httpd_req_t* req) {
    if (s_vidMtx && xSemaphoreTake(s_vidMtx, pdMS_TO_TICKS(300)) == pdTRUE) {
        s_vidActive = false;
        xSemaphoreGive(s_vidMtx);
    } else {
        s_vidActive = false;
    }
    nasha::display::setVideoActive(false);
    nasha::display::setAnimationActive(false);
    nasha::display::showMode(nasha::display::Mode::IDLE);
    return sendJsonClose(req, "{\"ok\":true,\"stopped\":true}");
}

static std::string urlDecode(const char* src) {
    std::string out;
    if (!src) return out;
    for (size_t i = 0; src[i] != '\0'; ++i) {
        if (src[i] == '+') {
            out.push_back(' ');
        } else if (src[i] == '%' && src[i + 1] != '\0' && src[i + 2] != '\0') {
            char hex[3] = {src[i + 1], src[i + 2], '\0'};
            char* endp = nullptr;
            long val = std::strtol(hex, &endp, 16);
            if (endp == hex + 2) {
                out.push_back(static_cast<char>(val));
                i += 2;
            } else {
                out.push_back(src[i]);
            }
        } else {
            out.push_back(src[i]);
        }
    }
    return out;
}

static esp_err_t handleTonesList(httpd_req_t* req) {
    std::string json = nasha::tone_store::listTonesJson();
    return sendJsonClose(req, json.c_str());
}

static esp_err_t handleTonesUpload(httpd_req_t* req) {
    char query[256] = {0};
    char rawId[64] = {0};
    char rawName[128] = {0};
    if (httpd_req_get_url_query_str(req, query, sizeof(query)) == ESP_OK) {
        httpd_query_key_value(query, "id", rawId, sizeof(rawId));
        httpd_query_key_value(query, "name", rawName, sizeof(rawName));
    }
    std::string id = urlDecode(rawId);
    std::string name = urlDecode(rawName);
    if (id.empty()) {
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"error\":\"Missing id query parameter\"}");
    }
    if (name.empty()) name = id;

    size_t contentLen = req->content_len;
    if (contentLen < 2 || contentLen > nasha::tone_store::kMaxToneBytes) {
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"error\":\"Tone size must be 2..480000 bytes (max 10s @ 24kHz mono)\"}");
    }

    std::string safeId, err;
    if (!nasha::tone_store::beginSave(id, name, safeId, err)) {
        httpd_resp_set_status(req, "500 Internal Server Error");
        cJSON* r = cJSON_CreateObject();
        cJSON_AddBoolToObject(r, "ok", false);
        cJSON_AddStringToObject(r, "error", err.c_str());
        char* out = cJSON_PrintUnformatted(r);
        cJSON_Delete(r);
        esp_err_t res = sendJsonClose(req, out ? out : "{\"ok\":false}");
        if (out) cJSON_free(out);
        return res;
    }

    uint8_t chunk[2048];
    size_t remaining = contentLen;
    while (remaining > 0) {
        size_t want = (remaining < sizeof(chunk)) ? remaining : sizeof(chunk);
        int got = httpd_req_recv(req, reinterpret_cast<char*>(chunk), want);
        if (got == HTTPD_SOCK_ERR_TIMEOUT) continue;
        if (got <= 0) {
            nasha::tone_store::abortSave();
            httpd_resp_set_status(req, "400 Bad Request");
            return sendJsonClose(req, "{\"ok\":false,\"error\":\"Upload interrupted\"}");
        }
        if (!nasha::tone_store::writeSaveChunk(chunk, static_cast<size_t>(got), err)) {
            nasha::tone_store::abortSave();
            httpd_resp_set_status(req, "500 Internal Server Error");
            return sendJsonClose(req, "{\"ok\":false,\"error\":\"SD write failed\"}");
        }
        remaining -= static_cast<size_t>(got);
    }

    auto saved = nasha::tone_store::finishSave();
    cJSON* r = cJSON_CreateObject();
    cJSON_AddBoolToObject(r, "ok", saved.ok);
    if (saved.ok) {
        cJSON_AddStringToObject(r, "id", saved.id.c_str());
        cJSON_AddStringToObject(r, "name", saved.name.c_str());
        cJSON_AddNumberToObject(r, "sizeBytes", static_cast<double>(saved.sizeBytes));
        cJSON_AddNumberToObject(r, "durationMs", static_cast<double>(saved.durationMs));
    } else {
        httpd_resp_set_status(req, "500 Internal Server Error");
        cJSON_AddStringToObject(r, "error", saved.error.c_str());
    }
    char* out = cJSON_PrintUnformatted(r);
    cJSON_Delete(r);
    esp_err_t res = sendJsonClose(req, out ? out : "{\"ok\":false}");
    if (out) cJSON_free(out);
    return res;
}

static esp_err_t handleTonesDelete(httpd_req_t* req) {
    std::string body = readBody(req, 512);
    cJSON* doc = cJSON_Parse(body.c_str());
    const cJSON* jId = doc ? cJSON_GetObjectItem(doc, "id") : nullptr;
    if (!cJSON_IsString(jId) || jId->valuestring[0] == '\0') {
        if (doc) cJSON_Delete(doc);
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"error\":\"Missing id\"}");
    }
    std::string id = jId->valuestring;
    cJSON_Delete(doc);

    std::string err;
    bool ok = nasha::tone_store::deleteTone(id, err);
    if (ok) nasha::sync::onCustomToneDeleted(id);

    std::string listJson = nasha::tone_store::listTonesJson();
    return sendJsonClose(req, listJson.c_str());
}

static esp_err_t handleTonesPreview(httpd_req_t* req) {
    std::string body = readBody(req, 512);
    cJSON* doc = cJSON_Parse(body.c_str());
    const char* preset = nullptr;
    const char* customId = nullptr;
    int vol = -1;
    if (doc) {
        if (const cJSON* j = cJSON_GetObjectItem(doc, "tonePreset"); cJSON_IsString(j)) preset = j->valuestring;
        if (const cJSON* j = cJSON_GetObjectItem(doc, "customToneId"); cJSON_IsString(j)) customId = j->valuestring;
        if (const cJSON* j = cJSON_GetObjectItem(doc, "volume"); cJSON_IsNumber(j)) vol = static_cast<int>(j->valuedouble + 0.5);
    }
    nasha::sync::playActiveNotificationTone(preset, customId, vol);
    if (doc) cJSON_Delete(doc);
    return sendJsonClose(req, "{\"ok\":true}");
}

static esp_err_t handleAudioTts(httpd_req_t* req) {
    const int contentLen = req->content_len;
    if (contentLen <= 0 || contentLen > 6 * 1024 * 1024) {
        ESP_LOGW(TAG, "POST /audio/tts rejected: invalid content_len=%d", contentLen);
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"error\":\"invalid_content_length\"}");
    }
    ESP_LOGI(TAG, "POST /audio/tts receiving %d B (%.2fs)", contentLen, static_cast<double>(contentLen) / 48000.0);

    uint8_t buf[2048];
    int remaining = contentLen;
    size_t totalPushed = 0;
    bool headerChecked = false;
    uint8_t hdrAccum[44];
    size_t hdrLen = 0;

    nasha::audio_out::startLanTts();
    // Don't permanently clobber the Spotify Now Playing screen during short TTS announcements!
    if (!nasha::display::hasActiveMusic()) {
        nasha::display::showMode(nasha::display::Mode::SPEAKING);
    }

    while (remaining > 0) {
        int want = (remaining < static_cast<int>(sizeof(buf))) ? remaining : static_cast<int>(sizeof(buf));
        int got = httpd_req_recv(req, reinterpret_cast<char*>(buf), want);
        if (got == HTTPD_SOCK_ERR_TIMEOUT) {
            continue;
        }
        if (got <= 0) {
            nasha::audio_out::cancelAndClear();
            return ESP_FAIL;
        }
        remaining -= got;

        const uint8_t* ptr = buf;
        size_t len = static_cast<size_t>(got);

        if (!headerChecked) {
            // Auto-skip 44-byte RIFF/WAVE header if caller sent WAV instead of raw PCM24k
            size_t need = 44 - hdrLen;
            size_t take = (len < need) ? len : need;
            std::memcpy(hdrAccum + hdrLen, ptr, take);
            hdrLen += take;
            ptr += take;
            len -= take;
            if (hdrLen < 44) continue;
            headerChecked = true;
            if (std::memcmp(hdrAccum, "RIFF", 4) != 0 || std::memcmp(hdrAccum + 8, "WAVE", 4) != 0) {
                nasha::audio_out::pushTtsPcm24k(hdrAccum, 44);
                totalPushed += 44;
            }
        }
        if (len > 0) {
            nasha::audio_out::pushTtsPcm24k(ptr, len);
            totalPushed += len;
        }
    }

    nasha::audio_out::endLanTts();
    char resp[96];
    snprintf(resp, sizeof(resp), "{\"ok\":true,\"bytes\":%u}", static_cast<unsigned>(totalPushed));
    return sendJsonClose(req, resp);
}

static esp_err_t handleDisplayPost(httpd_req_t* req) {
    std::string body = readBody(req, 16384);
    if (body.empty()) {
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false}");
    }
    return sendJsonClose(req, "{\"ok\":true}");
}

static esp_err_t handleUiState(httpd_req_t* req) {
    std::string st = nasha::ui::getStatusJson();
    return sendJsonClose(req, st.c_str(), static_cast<ssize_t>(st.size()));
}

static esp_err_t handleUiWallpaper(httpd_req_t* req) {
    std::string body = readBody(req, 512);
    cJSON* d = cJSON_Parse(body.c_str());
    if (d) {
        const cJSON* jw = cJSON_GetObjectItem(d, "wallpaper");
        if (cJSON_IsString(jw)) nasha::ui::setWallpaperByName(jw->valuestring);
        const cJSON* js = cJSON_GetObjectItem(d, "speedPct");
        if (cJSON_IsNumber(js)) nasha::ui::setSpeedPct(static_cast<uint8_t>(js->valueint));
        const cJSON* jb = cJSON_GetObjectItem(d, "brightnessPct");
        if (cJSON_IsNumber(jb)) nasha::ui::setBrightnessPct(static_cast<uint8_t>(jb->valueint));
        const cJSON* jl = cJSON_GetObjectItem(d, "loop");
        if (cJSON_IsBool(jl)) nasha::ui::setLoopAnim(cJSON_IsTrue(jl));
        const cJSON* jh = cJSON_GetObjectItem(d, "visorHalo");
        if (cJSON_IsBool(jh)) nasha::ui::setVisorHalo(cJSON_IsTrue(jh));
        cJSON_Delete(d);
    }
    nasha::display::requestRedraw();
    std::string st = nasha::ui::getStatusJson();
    return sendJsonClose(req, st.c_str(), static_cast<ssize_t>(st.size()));
}

static esp_err_t handleMediaList(httpd_req_t* req) {
    char q[64] = {0};
    char kind[16] = "photo";
    if (httpd_req_get_url_query_str(req, q, sizeof(q)) == ESP_OK) {
        httpd_query_key_value(q, "kind", kind, sizeof(kind));
    }
    bool isGif = (std::strcmp(kind, "gif") == 0);
    std::string js = nasha::sd::buildListJson(isGif);
    return sendJsonClose(req, js.c_str(), static_cast<ssize_t>(js.size()));
}

static esp_err_t handleMediaUpload(httpd_req_t* req) {
    if (!nasha::sd::isMounted()) {
        httpd_resp_set_status(req, "507 Insufficient Storage");
        return sendJsonClose(req, "{\"ok\":false,\"error\":\"No microSD card\"}");
    }
    char q[160] = {0};
    char kind[16] = "photo";
    char name[68] = "upload.rgb565";
    if (httpd_req_get_url_query_str(req, q, sizeof(q)) == ESP_OK) {
        httpd_query_key_value(q, "kind", kind, sizeof(kind));
        httpd_query_key_value(q, "name", name, sizeof(name));
    }
    bool isGif = (std::strcmp(kind, "gif") == 0);
    std::string path = nasha::sd::getMediaPath(isGif, name);
    if (path.empty() || req->content_len <= 0 || req->content_len > 8 * 1024 * 1024) {
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"error\":\"Invalid name or size\"}");
    }
    FILE* f = std::fopen(path.c_str(), "wb");
    if (!f) {
        httpd_resp_set_status(req, "500 Internal Server Error");
        return sendJsonClose(req, "{\"ok\":false,\"error\":\"Cannot open SD file\"}");
    }
    nasha::ui::setScreen(nasha::ui::Screen::TRANSFER);
    nasha::ui::setTransferProgress(name, 0, static_cast<uint32_t>(req->content_len), true, false);
    nasha::display::requestRedraw();

    uint8_t buf[4096];
    int rem = req->content_len;
    uint32_t done = 0;
    while (rem > 0) {
        int want = (rem < static_cast<int>(sizeof(buf))) ? rem : static_cast<int>(sizeof(buf));
        int got = httpd_req_recv(req, reinterpret_cast<char*>(buf), want);
        if (got == HTTPD_SOCK_ERR_TIMEOUT) continue;
        if (got <= 0) {
            std::fclose(f);
            nasha::ui::setTransferProgress(name, done, static_cast<uint32_t>(req->content_len), false, false);
            return ESP_FAIL;
        }
        std::fwrite(buf, 1, static_cast<size_t>(got), f);
        rem -= got;
        done += static_cast<uint32_t>(got);
        nasha::ui::setTransferProgress(name, done, static_cast<uint32_t>(req->content_len), true, false);
    }
    std::fclose(f);
    nasha::ui::setTransferProgress(name, done, done, false, true);
    nasha::display::requestRedraw();
    return sendJsonClose(req, "{\"ok\":true}");
}

static esp_err_t handleMediaDelete(httpd_req_t* req) {
    std::string body = readBody(req, 512);
    cJSON* d = cJSON_Parse(body.c_str());
    const cJSON* jk = d ? cJSON_GetObjectItem(d, "kind") : nullptr;
    const cJSON* jn = d ? cJSON_GetObjectItem(d, "name") : nullptr;
    bool ok = jn && cJSON_IsString(jn) && nasha::sd::deleteMedia(jk && cJSON_IsString(jk) && std::strcmp(jk->valuestring, "gif") == 0, jn->valuestring);
    if (d) cJSON_Delete(d);
    return sendJsonClose(req, ok ? "{\"ok\":true}" : "{\"ok\":false}");
}

static esp_err_t handleMediaFav(httpd_req_t* req) {
    std::string body = readBody(req, 512);
    cJSON* d = cJSON_Parse(body.c_str());
    const cJSON* jk = d ? cJSON_GetObjectItem(d, "kind") : nullptr;
    const cJSON* jn = d ? cJSON_GetObjectItem(d, "name") : nullptr;
    bool fav = jn && cJSON_IsString(jn) && nasha::sd::toggleFavourite(jk && cJSON_IsString(jk) && std::strcmp(jk->valuestring, "gif") == 0, jn->valuestring);
    if (d) cJSON_Delete(d);
    return sendJsonClose(req, fav ? "{\"ok\":true,\"fav\":true}" : "{\"ok\":true,\"fav\":false}");
}

static esp_err_t handleRepliesList(httpd_req_t* req) {
    std::string js = nasha::sd::buildRepliesJson(nasha::sync::getIdentity().userNickname);
    return sendJsonClose(req, js.c_str(), static_cast<ssize_t>(js.size()));
}

static esp_err_t handleDisplayArt(httpd_req_t* req) {
    const size_t wantBytes = 118U * 118U * 2U;
    if (req->content_len != static_cast<int>(wantBytes)) {
        httpd_resp_set_status(req, "400 Bad Request");
        return sendJsonClose(req, "{\"ok\":false,\"error\":\"Expected 118x118 RGB565BE (27848 bytes)\"}");
    }
    uint8_t* buf = static_cast<uint8_t*>(heap_caps_malloc(wantBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (!buf) {
        httpd_resp_set_status(req, "500 Internal Server Error");
        return sendJsonClose(req, "{\"ok\":false,\"error\":\"OOM\"}");
    }
    int rem = req->content_len;
    size_t off = 0;
    while (rem > 0) {
        int got = httpd_req_recv(req, reinterpret_cast<char*>(buf + off), rem);
        if (got == HTTPD_SOCK_ERR_TIMEOUT) continue;
        if (got <= 0) { heap_caps_free(buf); return ESP_FAIL; }
        off += static_cast<size_t>(got);
        rem -= got;
    }
    nasha::ui::setAlbumArtRgb565(reinterpret_cast<const uint16_t*>(buf));
    heap_caps_free(buf);
    nasha::display::requestRedraw();
    return sendJsonClose(req, "{\"ok\":true}");
}

esp_err_t startServer() {
    if (s_server) return ESP_OK;
    nasha::anim::init();

    httpd_config_t cfg = HTTPD_DEFAULT_CONFIG();
    cfg.max_uri_handlers = 44;
    cfg.max_open_sockets = 5;      // Leave plenty of lwIP sockets free for WSS relay + UDP 8888
    cfg.lru_purge_enable = true;   // Auto-evict oldest idle socket to prevent errno 23 (ENFILE)
    cfg.recv_wait_timeout = 8;     // Generous timeout for large RGB565 LAN uploads
    cfg.send_wait_timeout = 5;
    cfg.stack_size = 8192;         // Extra stack for esp_new_jpeg decoder on /video/frame
    if (httpd_start(&s_server, &cfg) != ESP_OK) {
        ESP_LOGE(TAG, "Failed to start HTTP provisioning/studio server");
        return ESP_FAIL;
    }

    const httpd_uri_t routes[] = {
        {"/wifi/status",         HTTP_GET,  handleWifiStatus,        nullptr},
        {"/wifi/scan",           HTTP_GET,  handleWifiScan,          nullptr},
        {"/wifi/provision",      HTTP_POST, handleWifiProvision,     nullptr},
        {"/wifi/reset",          HTTP_POST, handleWifiReset,         nullptr},
        {"/status",              HTTP_GET,  handleStudioStatus,      nullptr},
        {"/control",             HTTP_POST, handleAudioControl,      nullptr},
        {"/audio/stream/start",  HTTP_POST, handleAudioStreamStart,  nullptr},
        {"/audio/stream/stop",   HTTP_POST, handleAudioStreamStop,   nullptr},
        {"/audio/stream/status", HTTP_GET,  handleAudioStreamStatus, nullptr},
        {"/audio/tuning",        HTTP_GET,  handleAudioTuningGet,    nullptr},
        {"/audio/tuning",        HTTP_POST, handleAudioTuningPost,   nullptr},
        {"/audio/tts",           HTTP_POST, handleAudioTts,          nullptr},
        {"/upload",              HTTP_POST, handleAnimUpload,        nullptr},
        {"/upload/abort",        HTTP_POST, handleAnimAbort,         nullptr},
        {"/anim/control",        HTTP_POST, handleAnimControl,       nullptr},
        {"/video/frame",         HTTP_POST, handleVideoFrame,        nullptr},
        {"/video/stop",          HTTP_POST, handleVideoStop,         nullptr},
        {"/display",             HTTP_POST, handleDisplayPost,       nullptr},
        {"/tones",               HTTP_GET,  handleTonesList,         nullptr},
        {"/tones/upload",        HTTP_POST, handleTonesUpload,       nullptr},
        {"/tones/delete",        HTTP_POST, handleTonesDelete,       nullptr},
        {"/tones/preview",       HTTP_POST, handleTonesPreview,      nullptr},
        {"/ui/state",            HTTP_GET,  handleUiState,           nullptr},
        {"/ui/wallpaper",        HTTP_POST, handleUiWallpaper,       nullptr},
        {"/media/list",          HTTP_GET,  handleMediaList,         nullptr},
        {"/media/upload",        HTTP_POST, handleMediaUpload,       nullptr},
        {"/media/delete",        HTTP_POST, handleMediaDelete,       nullptr},
        {"/media/fav",           HTTP_POST, handleMediaFav,          nullptr},
        {"/replies",             HTTP_GET,  handleRepliesList,       nullptr},
        {"/display/art",         HTTP_POST, handleDisplayArt,        nullptr},
    };
    for (const auto& r : routes) {
        httpd_register_uri_handler(s_server, &r);
    }
    ESP_LOGI(TAG, "HTTP server ready: /wifi/*, /audio/stream/*, /status, /upload, /anim/control, /video/frame, /display");
    return ESP_OK;
}

void stopServer() {
    if (s_server) {
        httpd_stop(s_server);
        s_server = nullptr;
    }
}

}  // namespace nasha::http
