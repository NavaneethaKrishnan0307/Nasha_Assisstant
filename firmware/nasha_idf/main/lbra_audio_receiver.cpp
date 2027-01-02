#include "lbra_audio_receiver.h"
#include "audio_output.h"
#include "display_ili9341.h"
#include "ima_adpcm.h"
#include "relay_client.h"
#include "udp_audio_receiver.h"
#include "wake_word.h"
#include "cJSON.h"
#include "esp_crt_bundle.h"
#include "esp_heap_caps.h"
#include "esp_http_client.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "esp_websocket_client.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs.h"
#include <cstdio>
#include <cstring>
#include <string>

namespace nasha::lbra_audio {

static const char* TAG = "nasha_lbra";
static const char* kNvsNs = "nasha_lbra";

// Exact LBRA binary protocol matching Android AudioStreamProtocol.kt & CloudflareAudioReceiverClient.kt
static constexpr size_t   kHeaderSize       = 24;
static constexpr uint8_t  kVersion          = 1;
static constexpr uint8_t  kTypeAudioPcm     = 1;
static constexpr uint8_t  kTypeSilence      = 2;
static constexpr uint8_t  kTypeSync         = 3;
static constexpr uint8_t  kTypeStop         = 4;
static constexpr uint8_t  kCodecPcmS16Le    = 0;
static constexpr uint8_t  kCodecImaAdpcm    = 1;
static constexpr uint8_t  kFlagNonSilent    = 0x01;
static constexpr uint8_t  kFlagSync         = 0x02;
static constexpr uint32_t kTargetRateHz     = 24000;
static constexpr size_t   kMaxBinFrameBytes = 24576; // Supports 48 kHz 200 ms (19224 B)
static constexpr size_t   kMaxOutSamples    = 6144;  // Supports 48->24 kHz 200 ms (4800 samples)
static constexpr int64_t  kStreamTimeoutMs  = 20000; // Tolerate 5-15 s cellular stalls without cutting playback
static constexpr int64_t  kTelemetryMs      = 3000;  // Gentler telemetry TX to reduce TLS contention on slow hotspots
static constexpr uint32_t kJoinPollMs       = 3500;  // Slightly gentler poll interval to reduce TLS churn

static std::string s_baseHost = "nasha-ai.navaneethakrishnan0307.workers.dev";
static std::string s_deviceId;
static std::string s_deviceToken;
static std::string s_pairingCode = "------";
static std::string s_authHeader;
static std::string s_sessionId;

static TaskHandle_t s_task = nullptr;
static esp_websocket_client_handle_t s_ws = nullptr;
static volatile bool s_running = false;
static volatile bool s_paired = false;
static volatile bool s_wsOpen = false;
static volatile bool s_wsClosed = false;
static volatile bool s_receiving = false;
static volatile bool s_hasLastSeq = false;
static volatile uint32_t s_lastSeq = 0;
static volatile uint32_t s_sampleRateHz = 48000;
static volatile uint32_t s_packetsRx = 0;
static volatile uint32_t s_packetsDropped = 0;
static volatile uint32_t s_nonSilentRx = 0;
static volatile uint32_t s_silentRx = 0;
static volatile uint32_t s_statsWireBytes = 0;
static volatile uint32_t s_statsPcmBytes = 0;
static volatile uint32_t s_statsPrevRx = 0;
static volatile uint8_t  s_lastCodec = 0;
static volatile int64_t s_lastStatsLogMs = 0;
static volatile int64_t s_lastPacketMs = 0;
static volatile bool s_forcePairFlag = false;
static volatile bool s_wifiUp = true;
// Paused at boot to avoid 5s blocking TLS handshake watchdog & 403 churn; run serial 'audiopair' to link.
static volatile bool s_authDisabled = true;

static uint8_t* s_binReasmBuf = nullptr;
static size_t s_binReasmLen = 0;
static constexpr size_t kTxtReasmCap = 2048;
static char* s_txtReasmBuf = nullptr;
static size_t s_txtReasmLen = 0;
static uint8_t s_lastOpCode = 0;
static int16_t* s_outBuf = nullptr;
static int16_t* s_resampleBuf = nullptr;

static inline uint16_t readU16Le(const uint8_t* p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

static inline uint32_t readU32Le(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

static void rotateCredentials() {
    uint8_t idRnd[4];
    esp_fill_random(idRnd, sizeof(idRnd));
    char idBuf[40];
    snprintf(idBuf, sizeof(idBuf), "lovebot-esp32-%02x%02x%02x%02x",
             idRnd[0], idRnd[1], idRnd[2], idRnd[3]);
    s_deviceId = idBuf;

    uint8_t tokRnd[24];
    esp_fill_random(tokRnd, sizeof(tokRnd));
    char hex[49];
    for (size_t i = 0; i < sizeof(tokRnd); ++i) {
        snprintf(hex + i * 2, 3, "%02x", tokRnd[i]);
    }
    hex[48] = '\0';
    s_deviceToken = hex;

    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_str(h, "dev_id", s_deviceId.c_str());
        nvs_set_str(h, "dev_tok", s_deviceToken.c_str());
        nvs_set_u8(h, "paired", 0);
        nvs_commit(h);
        nvs_close(h);
    }
    s_paired = false;
    s_pairingCode = "------";
    ESP_LOGI(TAG, "Generated fresh Mobile-2-style LBRA credentials: deviceId=%s", s_deviceId.c_str());
}

static void loadOrCreateCredentials() {
    nvs_handle_t h;
    bool gotId = false, gotTok = false;
    if (nvs_open(kNvsNs, NVS_READONLY, &h) == ESP_OK) {
        size_t len = 0;
        if (nvs_get_str(h, "dev_id", nullptr, &len) == ESP_OK && len > 8) {
            s_deviceId.resize(len);
            if (nvs_get_str(h, "dev_id", s_deviceId.data(), &len) == ESP_OK) {
                s_deviceId.resize(len - 1);
                gotId = true;
            }
        }
        len = 0;
        if (nvs_get_str(h, "dev_tok", nullptr, &len) == ESP_OK && len > 24) {
            s_deviceToken.resize(len);
            if (nvs_get_str(h, "dev_tok", s_deviceToken.data(), &len) == ESP_OK) {
                s_deviceToken.resize(len - 1);
                gotTok = true;
            }
        }
        uint8_t pairedFlag = 0;
        if (nvs_get_u8(h, "paired", &pairedFlag) == ESP_OK && pairedFlag != 0) {
            s_paired = true;
            s_authDisabled = false;
        }
        nvs_close(h);
    }

    if (!gotId || !gotTok) {
        // Match Mobile 2 (CloudflareAudioReceiverClient.kt): generate a random deviceId
        // together with its random token so NVS erases never collide with an old server hash.
        rotateCredentials();
    }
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

static int httpPostJson(const std::string& path, const std::string& body, std::string& outResp) {
    std::string url = "https://" + s_baseHost + path;
    std::string auth = "Bearer " + s_deviceToken;
    HttpRespCtx ctx;

    esp_http_client_config_t cfg = {};
    cfg.url = url.c_str();
    cfg.method = HTTP_METHOD_POST;
    cfg.timeout_ms = 10000;
    cfg.crt_bundle_attach = esp_crt_bundle_attach;
    cfg.event_handler = onHttpEvent;
    cfg.user_data = &ctx;

    esp_http_client_handle_t cli = esp_http_client_init(&cfg);
    if (!cli) return -1;
    esp_http_client_set_header(cli, "Content-Type", "application/json");
    esp_http_client_set_header(cli, "Accept", "application/json");
    esp_http_client_set_header(cli, "Authorization", auth.c_str());
    esp_http_client_set_post_field(cli, body.c_str(), static_cast<int>(body.size()));

    esp_err_t err = esp_http_client_perform(cli);
    int status = esp_http_client_get_status_code(cli);
    esp_http_client_cleanup(cli);
    if (err != ESP_OK) return -1;
    outResp = std::move(ctx.body);
    return status;
}

static bool doPairRequest(bool refreshCode, int* outHttpStatus = nullptr) {
    if (outHttpStatus) *outHttpStatus = -1;
    cJSON* req = cJSON_CreateObject();
    cJSON_AddStringToObject(req, "deviceId", s_deviceId.c_str());
    cJSON_AddStringToObject(req, "deviceName", "Nasha ESP32-S3");
    cJSON_AddBoolToObject(req, "refreshCode", refreshCode);
    char* body = cJSON_PrintUnformatted(req);
    cJSON_Delete(req);
    if (!body) return false;

    std::string resp;
    int status = httpPostJson("/audio/pair", body, resp);
    cJSON_free(body);
    if (outHttpStatus) *outHttpStatus = status;
    if (status == 403) {
        ESP_LOGW(TAG, "POST /audio/pair HTTP 403 for '%s' (stale server token) — rotating to fresh Mobile-2-style deviceId+token",
                 s_deviceId.c_str());
        rotateCredentials();
        cJSON* retryReq = cJSON_CreateObject();
        cJSON_AddStringToObject(retryReq, "deviceId", s_deviceId.c_str());
        cJSON_AddStringToObject(retryReq, "deviceName", "Nasha ESP32-S3");
        cJSON_AddBoolToObject(retryReq, "refreshCode", true);
        char* retryBody = cJSON_PrintUnformatted(retryReq);
        cJSON_Delete(retryReq);
        if (retryBody) {
            resp.clear();
            status = httpPostJson("/audio/pair", retryBody, resp);
            cJSON_free(retryBody);
            if (outHttpStatus) *outHttpStatus = status;
        }
        refreshCode = true; // Ensure the fresh 6-char code is displayed on TFT
    }
    if (status != 200) {
        if (status == 403) {
            ESP_LOGW(TAG, "POST /audio/pair HTTP 403 (DEVICE_AUTH_FAILED) after rotation — disabling auto-retry until 'audiopair'");
        } else {
            ESP_LOGW(TAG, "POST /audio/pair failed (http=%d)", status);
        }
        return false;
    }

    cJSON* json = cJSON_Parse(resp.c_str());
    if (!json) return false;
    bool ok = cJSON_IsTrue(cJSON_GetObjectItem(json, "ok"));
    if (ok) {
        const cJSON* jCode = cJSON_GetObjectItem(json, "pairingCode");
        const cJSON* jPaired = cJSON_GetObjectItem(json, "paired");
        if (cJSON_IsString(jCode)) s_pairingCode = jCode->valuestring;
        s_paired = cJSON_IsTrue(jPaired);
        nvs_handle_t ph;
        if (nvs_open(kNvsNs, NVS_READWRITE, &ph) == ESP_OK) {
            nvs_set_u8(ph, "paired", s_paired ? 1 : 0);
            nvs_commit(ph);
            nvs_close(ph);
        }
        if (s_paired) {
            s_authDisabled = false;
            ESP_LOGI(TAG, "LBRA audio receiver PAIRED (deviceId=%s, waiting for Cloudflare group/single stream)", s_deviceId.c_str());
        } else {
            ESP_LOGI(TAG, ">>> ENTER THIS 6-CHAR CODE IN APP (Audio Streaming -> Cloudflare Relay): %s <<<", s_pairingCode.c_str());
            if (refreshCode) {
                nasha::display::showPairingCode(s_pairingCode.c_str(), "CLOUD AUDIO");
            }
        }
    }
    cJSON_Delete(json);
    return ok;
}

struct SessionJoin {
    bool hasSession = false;
    bool notRegistered = false;
    std::string sessionId;
    std::string wsPath;
    std::string wsTicket;
    uint32_t sampleRate = 48000;
};

static SessionJoin doSessionJoin() {
    SessionJoin out;
    cJSON* req = cJSON_CreateObject();
    cJSON_AddStringToObject(req, "deviceId", s_deviceId.c_str());
    char* body = cJSON_PrintUnformatted(req);
    cJSON_Delete(req);
    if (!body) return out;

    std::string resp;
    int status = httpPostJson("/audio/session/join", body, resp);
    cJSON_free(body);
    if (status == 404) {
        out.notRegistered = true;
        ESP_LOGW(TAG, "POST /audio/session/join HTTP 404 (not registered) — re-pairing");
        return out;
    }
    if (status != 200) {
        ESP_LOGW(TAG, "POST /audio/session/join failed (http=%d body=%.100s)", status, resp.c_str());
        return out;
    }

    cJSON* json = cJSON_Parse(resp.c_str());
    if (!json) {
        ESP_LOGW(TAG, "POST /audio/session/join invalid JSON: %.100s", resp.c_str());
        return out;
    }
    if (cJSON_IsTrue(cJSON_GetObjectItem(json, "hasActiveSession"))) {
        const cJSON* jSid = cJSON_GetObjectItem(json, "sessionId");
        const cJSON* jPath = cJSON_GetObjectItem(json, "wsPath");
        const cJSON* jTicket = cJSON_GetObjectItem(json, "wsTicket");
        const cJSON* jFmt = cJSON_GetObjectItem(json, "audioFormat");
        if (cJSON_IsString(jTicket) && jTicket->valuestring[0] != '\0') {
            out.hasSession = true;
            out.sessionId = cJSON_IsString(jSid) ? jSid->valuestring : "";
            out.wsPath = cJSON_IsString(jPath) ? jPath->valuestring : "/audio/connect";
            out.wsTicket = jTicket->valuestring;
            if (jFmt) {
                const cJSON* jSr = cJSON_GetObjectItem(jFmt, "sampleRate");
                if (cJSON_IsNumber(jSr)) out.sampleRate = static_cast<uint32_t>(jSr->valueint);
            }
            s_paired = true;
        }
    } else {
        static int64_t s_lastNoSessLogMs = 0;
        int64_t nowMs = esp_timer_get_time() / 1000LL;
        if (nowMs - s_lastNoSessLogMs >= 15000) {
            s_lastNoSessLogMs = nowMs;
            ESP_LOGI(TAG, "Polling /audio/session/join (id=%s): no active session yet", s_deviceId.c_str());
        }
    }
    cJSON_Delete(json);
    return out;
}

static size_t convertTo24kMono(
    const uint8_t* payload,
    uint16_t payloadLen,
    uint32_t srcRateHz,
    uint8_t channels,
    int16_t* outSamples,
    size_t maxOut
) {
    if (channels < 1 || channels > 2 || srcRateHz < 8000 || srcRateHz > 96000) return 0;
    const size_t frameBytes = static_cast<size_t>(channels) * 2U;
    const size_t inFrames = payloadLen / frameBytes;
    if (inFrames == 0) return 0;

    auto readMono = [&](size_t idx) -> int32_t {
        const uint8_t* p = payload + idx * frameBytes;
        int16_t l = static_cast<int16_t>(readU16Le(p));
        if (channels == 1) return l;
        int16_t r = static_cast<int16_t>(readU16Le(p + 2));
        return (static_cast<int32_t>(l) + static_cast<int32_t>(r)) / 2;
    };

    if (srcRateHz == kTargetRateHz) {
        size_t n = (inFrames < maxOut) ? inFrames : maxOut;
        for (size_t i = 0; i < n; ++i) outSamples[i] = static_cast<int16_t>(readMono(i));
        return n;
    }
    // Exact fast 2:1 anti-aliased path for 48 kHz -> 24 kHz
    if (srcRateHz == 48000) {
        size_t n = (inFrames / 2 < maxOut) ? (inFrames / 2) : maxOut;
        for (size_t i = 0; i < n; ++i) {
            outSamples[i] = static_cast<int16_t>((readMono(i * 2) + readMono(i * 2 + 1)) / 2);
        }
        return n;
    }
    double ratio = static_cast<double>(srcRateHz) / static_cast<double>(kTargetRateHz);
    size_t outCount = static_cast<size_t>(static_cast<double>(inFrames) / ratio);
    if (outCount > maxOut) outCount = maxOut;
    for (size_t i = 0; i < outCount; ++i) {
        double pos = static_cast<double>(i) * ratio;
        size_t i0 = static_cast<size_t>(pos);
        if (i0 >= inFrames) i0 = inFrames - 1;
        size_t i1 = (i0 + 1 < inFrames) ? (i0 + 1) : i0;
        double f = pos - static_cast<double>(i0);
        int32_t v = static_cast<int32_t>(readMono(i0) + (readMono(i1) - readMono(i0)) * f);
        if (v > 32767) v = 32767;
        else if (v < -32768) v = -32768;
        outSamples[i] = static_cast<int16_t>(v);
    }
    return outCount;
}

static void handleLbraBinary(const uint8_t* data, size_t len) {
    if (len < kHeaderSize || std::memcmp(data, "LBRA", 4) != 0) {
        s_packetsDropped = s_packetsDropped + 1;
        return;
    }
    uint8_t ver        = data[4];
    uint8_t pktType    = data[5];
    uint8_t ch         = data[6];
    uint32_t seq       = readU32Le(data + 8);
    uint32_t rate      = readU32Le(data + 12);
    uint16_t pLen      = readU16Le(data + 20);
    uint8_t codec      = data[22];
    uint8_t flags      = data[23];
    if (ver != kVersion || kHeaderSize + pLen > len) {
        s_packetsDropped = s_packetsDropped + 1;
        return;
    }

    if (pktType == kTypeStop) {
        s_receiving = false;
        s_hasLastSeq = false;
        nasha::audio_out::endMusicStream();
        ESP_LOGI(TAG, "LBRA STOP received -> waiting for next stream");
        return;
    }
    bool isSync = ((flags & kFlagSync) != 0) || pktType == kTypeSync;
    bool isNonSilent = (pktType == kTypeAudioPcm) && ((flags & kFlagNonSilent) != 0);

    if (isSync) {
        s_hasLastSeq = false;
        nasha::audio_out::startMusicStream(/*isLanUdp=*/false);
    }
    if (s_hasLastSeq && seq < s_lastSeq && (s_lastSeq - seq) < 500U) {
        s_packetsDropped = s_packetsDropped + 1;
        return;
    }
    if (s_hasLastSeq && seq > s_lastSeq + 1U) {
        s_packetsDropped = s_packetsDropped + (seq - s_lastSeq - 1U);
    }
    s_lastSeq = seq;
    s_hasLastSeq = true;
    s_sampleRateHz = rate;
    s_lastCodec = codec;
    int64_t nowRxMs = esp_timer_get_time() / 1000LL;
    if (s_lastPacketMs > 0) {
        int64_t gapMs = nowRxMs - s_lastPacketMs;
        if (gapMs > 1500) {
            ESP_LOGW(TAG, "LBRA RX gap=%lldms (after rx=%lu seq=%lu ring=%lu%% intFree=%u B)",
                     static_cast<long long>(gapMs),
                     static_cast<unsigned long>(s_packetsRx),
                     static_cast<unsigned long>(seq),
                     static_cast<unsigned long>(nasha::audio_out::getBufferFillPct()),
                     static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT)));
        }
    }
    s_lastPacketMs = nowRxMs;
    if (!s_receiving) {
        s_receiving = true;
        ESP_LOGI(TAG, "Cloudflare LBRA audio ACTIVE (%lu Hz, %u ch, codec=%s)",
                 static_cast<unsigned long>(rate), ch,
                 (codec == kCodecImaAdpcm) ? "IMA-ADPCM 4:1" : "PCM16");
    }
    s_packetsRx = s_packetsRx + 1;
    s_statsWireBytes = s_statsWireBytes + static_cast<uint32_t>(len);
    if (isNonSilent) {
        s_nonSilentRx = s_nonSilentRx + 1;
    } else {
        s_silentRx = s_silentRx + 1;
    }

    if (pLen > 0 && s_outBuf) {
        if (!isNonSilent) {
            // Exact Mobile-2 receiver: never queue silence, flush promptly after sustained silent frames!
            nasha::audio_out::pushMusicPcm24k(data + kHeaderSize, 2, /*isNonSilent=*/false, /*isLanUdp=*/false);
        } else {
            size_t outSamples = 0;
            if (codec == kCodecImaAdpcm) {
                outSamples = nasha::ima_adpcm::decode(data + kHeaderSize, pLen, s_outBuf, kMaxOutSamples);
                if (outSamples > 0 && rate != kTargetRateHz && rate >= 8000) {
                    if (rate == 48000) {
                        size_t n = outSamples / 2;
                        for (size_t i = 0; i < n; ++i) {
                            s_outBuf[i] = static_cast<int16_t>((static_cast<int32_t>(s_outBuf[i * 2]) + s_outBuf[i * 2 + 1]) / 2);
                        }
                        outSamples = n;
                    } else if (rate == 16000 && s_resampleBuf) {
                        // Clean linear 2:3 upsample (16 kHz -> 24 kHz native I2S) into separate PSRAM buffer (zero overlap!)
                        size_t outN = (outSamples * 3U) / 2U;
                        if (outN > kMaxOutSamples) outN = kMaxOutSamples;
                        for (size_t k = 0; k < outN; ++k) {
                            size_t pair = k / 3U;
                            size_t rem = k % 3U;
                            size_t i0 = pair * 2U;
                            if (i0 >= outSamples) i0 = outSamples - 1;
                            size_t i1 = (i0 + 1 < outSamples) ? (i0 + 1) : i0;
                            size_t i2 = (i0 + 2 < outSamples) ? (i0 + 2) : i1;
                            if (rem == 0) {
                                s_resampleBuf[k] = s_outBuf[i0];
                            } else if (rem == 1) {
                                s_resampleBuf[k] = static_cast<int16_t>((static_cast<int32_t>(s_outBuf[i0]) + 2 * static_cast<int32_t>(s_outBuf[i1])) / 3);
                            } else {
                                s_resampleBuf[k] = static_cast<int16_t>((2 * static_cast<int32_t>(s_outBuf[i1]) + static_cast<int32_t>(s_outBuf[i2])) / 3);
                            }
                        }
                        std::memcpy(s_outBuf, s_resampleBuf, outN * sizeof(int16_t));
                        outSamples = outN;
                    }
                }
            } else {
                outSamples = convertTo24kMono(data + kHeaderSize, pLen, rate, ch, s_outBuf, kMaxOutSamples);
            }
            if (outSamples > 0) {
                size_t outBytes = outSamples * sizeof(int16_t);
                s_statsPcmBytes = s_statsPcmBytes + static_cast<uint32_t>(outBytes);
                nasha::audio_out::pushMusicPcm24k(
                    reinterpret_cast<const uint8_t*>(s_outBuf),
                    outBytes,
                    /*isNonSilent=*/true,
                    /*isLanUdp=*/false
                );
            }
        }
    }

    int64_t nowLogMs = s_lastPacketMs;
    int64_t elapsedMs = nowLogMs - s_lastStatsLogMs;
    if (elapsedMs >= 10000) {
        uint32_t dRx = s_packetsRx - s_statsPrevRx;
        uint32_t wireKbps = static_cast<uint32_t>((static_cast<uint64_t>(s_statsWireBytes) * 8ULL) / static_cast<uint64_t>(elapsedMs));
        uint32_t pcmKbps = static_cast<uint32_t>((static_cast<uint64_t>(s_statsPcmBytes) * 8ULL) / static_cast<uint64_t>(elapsedMs));
        s_lastStatsLogMs = nowLogMs;
        s_statsPrevRx = s_packetsRx;
        s_statsWireBytes = 0;
        s_statsPcmBytes = 0;
        ESP_LOGI(TAG, "LBRA stats: rx=%lu (+%lu = %lu kbps wire, %lu kbps pcm, %s) drop=%lu ring=%lu%% ur=%lu",
                 static_cast<unsigned long>(s_packetsRx),
                 static_cast<unsigned long>(dRx),
                 static_cast<unsigned long>(wireKbps),
                 static_cast<unsigned long>(pcmKbps),
                 (s_lastCodec == kCodecImaAdpcm) ? "ADPCM" : "PCM",
                 static_cast<unsigned long>(s_packetsDropped),
                 static_cast<unsigned long>(nasha::audio_out::getBufferFillPct()),
                 static_cast<unsigned long>(nasha::audio_out::getUnderrunCount()));
    }
}

static void handleLbraText(const char* text, size_t len) {
    cJSON* json = cJSON_ParseWithLength(text, len);
    if (!json) return;
    const cJSON* jType = cJSON_GetObjectItem(json, "type");
    if (cJSON_IsString(jType)) {
        const char* t = jType->valuestring;
        if (std::strcmp(t, "format_negotiation") == 0) {
            const cJSON* jSr = cJSON_GetObjectItem(json, "sampleRate");
            if (cJSON_IsNumber(jSr)) s_sampleRateHz = static_cast<uint32_t>(jSr->valueint);
        } else if (std::strcmp(t, "source_silence") == 0) {
            // Exact Mobile-2 out-of-band pause: flush immediately with warm resume!
            nasha::audio_out::pauseMusicStream();
        } else if (std::strcmp(t, "stop") == 0) {
            s_receiving = false;
            nasha::audio_out::endMusicStream();
            s_wsClosed = true;
            ESP_LOGI(TAG, "LBRA control 'stop' -> closing session");
        } else if (std::strcmp(t, "quota_exceeded") == 0) {
            ESP_LOGW(TAG, "LBRA relay quota exceeded");
            s_wsClosed = true;
        }
    }
    cJSON_Delete(json);
}

static void onWsEvent(void*, esp_event_base_t, int32_t eventId, void* eventData) {
    auto* data = static_cast<esp_websocket_event_data_t*>(eventData);
    switch (eventId) {
        case WEBSOCKET_EVENT_CONNECTED:
            s_wsOpen = true;
            s_hasLastSeq = false;
            s_lastPacketMs = 0;
            s_packetsRx = 0;
            s_packetsDropped = 0;
            s_nonSilentRx = 0;
            s_silentRx = 0;
            s_statsWireBytes = 0;
            s_statsPcmBytes = 0;
            s_statsPrevRx = 0;
            s_lastStatsLogMs = esp_timer_get_time() / 1000LL;
            ESP_LOGI(TAG, "LBRA WSS connected to nasha-ai (/audio/connect)! (DMA free=%u B, int=%u B)",
                     static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL)),
                     static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT)));
            break;
        case WEBSOCKET_EVENT_DISCONNECTED:
            s_wsOpen = false;
            s_wsClosed = true;
            s_receiving = false;
            nasha::audio_out::endMusicStream();
            ESP_LOGW(TAG, "LBRA WSS disconnected -> returning to session polling");
            break;
        case WEBSOCKET_EVENT_DATA:
            if (!data || !data->data_ptr || data->data_len <= 0) break;
            if (data->op_code == 0x01 || (data->op_code == 0x00 && s_lastOpCode == 0x01 && s_txtReasmLen > 0)) {
                s_lastOpCode = 0x01;
                size_t total = static_cast<size_t>(data->payload_len);
                size_t off   = static_cast<size_t>(data->payload_offset);
                size_t chunk = static_cast<size_t>(data->data_len);
                if (s_txtReasmBuf && total > 0 && total < kTxtReasmCap && off + chunk <= total) {
                    if (off == 0) s_txtReasmLen = 0;
                    std::memcpy(s_txtReasmBuf + off, data->data_ptr, chunk);
                    if (off + chunk > s_txtReasmLen) s_txtReasmLen = off + chunk;
                    if (s_txtReasmLen >= total) {
                        s_txtReasmBuf[total] = '\0';
                        handleLbraText(s_txtReasmBuf, total);
                        s_txtReasmLen = 0;
                    }
                } else {
                    handleLbraText(data->data_ptr, chunk);
                }
            } else if (data->op_code == 0x02 || (data->op_code == 0x00 && s_lastOpCode == 0x02 && s_binReasmLen > 0)) {
                s_lastOpCode = 0x02;
                size_t total = static_cast<size_t>(data->payload_len);
                size_t off   = static_cast<size_t>(data->payload_offset);
                size_t chunk = static_cast<size_t>(data->data_len);
                if (s_binReasmBuf && total > 0 && total <= kMaxBinFrameBytes && off + chunk <= total) {
                    if (off == 0) s_binReasmLen = 0;
                    std::memcpy(s_binReasmBuf + off, data->data_ptr, chunk);
                    if (off + chunk > s_binReasmLen) s_binReasmLen = off + chunk;
                    if (s_binReasmLen >= total) {
                        handleLbraBinary(s_binReasmBuf, total);
                        s_binReasmLen = 0;
                    }
                } else {
                    handleLbraBinary(reinterpret_cast<const uint8_t*>(data->data_ptr), chunk);
                }
            }
            break;
        case WEBSOCKET_EVENT_ERROR:
            ESP_LOGE(TAG, "LBRA WSS transport error");
            break;
        default:
            break;
    }
}

static bool isVoiceTurnActive() {
    return nasha::relay::isTtsDownloading() ||
           nasha::audio_out::isTtsBusy() ||
           nasha::wake::getState() != nasha::wake::State::LOCAL_LISTENING;
}

static void lbraTask(void*) {
    loadOrCreateCredentials();
    s_binReasmBuf = static_cast<uint8_t*>(heap_caps_malloc(kMaxBinFrameBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    s_txtReasmBuf = static_cast<char*>(heap_caps_malloc(kTxtReasmCap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    s_outBuf = static_cast<int16_t*>(heap_caps_malloc(kMaxOutSamples * sizeof(int16_t), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    s_resampleBuf = static_cast<int16_t*>(heap_caps_malloc(kMaxOutSamples * sizeof(int16_t), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (!s_binReasmBuf || !s_txtReasmBuf || !s_outBuf || !s_resampleBuf) {
        ESP_LOGE(TAG, "Failed to allocate PSRAM buffers for LBRA receiver");
        s_running = false;
        s_task = nullptr;
        vTaskDelete(nullptr);
        return;
    }

    ESP_LOGI(TAG, "LBRA Cloudflare receiver ready (paired=%d, authPaused=%d; type 'audiopair' to link/refresh)",
             s_paired ? 1 : 0, s_authDisabled ? 1 : 0);

    bool registered = false;
    while (s_running) {
        if (s_forcePairFlag) {
            s_forcePairFlag = false;
            s_authDisabled = false;
            registered = doPairRequest(true);
        }
        if (s_authDisabled || !s_wifiUp) {
            vTaskDelay(pdMS_TO_TICKS(s_wifiUp ? 5000 : 1500));
            continue;
        }
        if (!registered) {
            if ((nasha::udp_audio::getStats().receiving || isVoiceTurnActive()) && !s_forcePairFlag) {
                vTaskDelay(pdMS_TO_TICKS(kJoinPollMs));
                continue;
            }
            int httpStatus = -1;
            registered = doPairRequest(false, &httpStatus);
            if (!registered) {
                if (httpStatus == 403) {
                    s_authDisabled = true;
                    continue;
                }
                vTaskDelay(pdMS_TO_TICKS(15000U));
                continue;
            }
        }

        // Poll POST /audio/session/join every 2.5 s (exact Mobile-2 behavior)
        // Pause TLS polling while a direct LAN UDP stream or voice/TTS turn is active to avoid jitter & TX bursts.
        SessionJoin join;
        while (s_running && s_wifiUp && !join.hasSession) {
            if ((nasha::udp_audio::getStats().receiving || isVoiceTurnActive()) && !s_forcePairFlag) {
                vTaskDelay(pdMS_TO_TICKS(kJoinPollMs));
                continue;
            }
            if (s_forcePairFlag) {
                s_forcePairFlag = false;
                doPairRequest(true);
            }
            join = doSessionJoin();
            if (join.notRegistered) {
                registered = false;
                break;
            }
            if (!join.hasSession) {
                vTaskDelay(pdMS_TO_TICKS(kJoinPollMs));
            }
        }
        if (!s_running || !join.hasSession) continue;

        s_sessionId = join.sessionId;
        s_sampleRateHz = join.sampleRate;
        s_wsOpen = false;
        s_wsClosed = false;
        s_receiving = false;
        s_lastPacketMs = 0;
        s_binReasmLen = 0;
        s_txtReasmLen = 0;

        std::string uri = "wss://" + s_baseHost + join.wsPath;
        s_authHeader = "Authorization: Bearer " + join.wsTicket + "\r\nX-Audio-Session-Id: " + join.sessionId + "\r\n";

        esp_websocket_client_config_t wsCfg = {};
        wsCfg.uri = uri.c_str();
        wsCfg.headers = s_authHeader.c_str();
        wsCfg.crt_bundle_attach = esp_crt_bundle_attach;
        wsCfg.buffer_size = 8192;
        wsCfg.task_stack = 5120;
        wsCfg.task_prio = 4;
        wsCfg.task_core_id_set = true;
        wsCfg.task_core_id = 0;
        wsCfg.network_timeout_ms = 30000; // Prevents errno=11 EAGAIN read timeout from killing live WSS!
        wsCfg.ping_interval_sec = 20;
        wsCfg.keep_alive_enable = true;
        wsCfg.keep_alive_idle = 30;
        wsCfg.keep_alive_interval = 10;
        wsCfg.keep_alive_count = 4;
        wsCfg.disable_auto_reconnect = true; // Session join loop fetches fresh wsTicket cleanly

        size_t intFree = heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
        size_t intLargest = heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
        if (intFree < 16384U || intLargest < 12288U) {
            ESP_LOGW(TAG, "Delaying LBRA WSS to keep nasha-relay healthy (intFree=%u B largest=%u B)",
                     static_cast<unsigned>(intFree), static_cast<unsigned>(intLargest));
            vTaskDelay(pdMS_TO_TICKS(8000));
            continue;
        }
        ESP_LOGI(TAG, "Starting LBRA WSS (intFree=%u B largest=%u B dmaFree=%u B)",
                 static_cast<unsigned>(intFree),
                 static_cast<unsigned>(intLargest),
                 static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL)));
        s_ws = esp_websocket_client_init(&wsCfg);
        if (!s_ws) {
            vTaskDelay(pdMS_TO_TICKS(5000));
            continue;
        }
        esp_websocket_register_events(s_ws, WEBSOCKET_EVENT_ANY, onWsEvent, nullptr);
        if (esp_websocket_client_start(s_ws) != ESP_OK) {
            ESP_LOGW(TAG, "LBRA WSS start failed (intFree=%u B largest=%u B) — retrying in 10s",
                     static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT)),
                     static_cast<unsigned>(heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT)));
            esp_websocket_client_destroy(s_ws);
            s_ws = nullptr;
            vTaskDelay(pdMS_TO_TICKS(10000));
            continue;
        }

        int64_t lastTelemetry = 0;
        while (s_running && !s_wsClosed) {
            const auto udpSt = nasha::udp_audio::getStats();
            if (udpSt.playing || (udpSt.receiving && !s_receiving)) {
                ESP_LOGI(TAG, "Active LAN UDP music detected -> yielding LBRA WSS to LAN");
                s_wsClosed = true;
                break;
            }
            int64_t nowMs = esp_timer_get_time() / 1000LL;
            if (s_receiving && s_lastPacketMs > 0 && (nowMs - s_lastPacketMs > kStreamTimeoutMs)) {
                s_receiving = false;
                nasha::audio_out::endMusicStream();
                ESP_LOGI(TAG, "LBRA stream idle/stalled -> waiting for Mobile 1 packets");
            }
            if (s_wsOpen && !isVoiceTurnActive() && s_lastPacketMs > 0 && (nowMs - s_lastPacketMs > 30000)) {
                ESP_LOGW(TAG, "LBRA WSS stalled >30s (rx=%lu nonSilent=%lu ring=%lu%% intFree=%u B) -> reconnecting",
                         static_cast<unsigned long>(s_packetsRx),
                         static_cast<unsigned long>(s_nonSilentRx),
                         static_cast<unsigned long>(nasha::audio_out::getBufferFillPct()),
                         static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT)));
                s_wsClosed = true;
                break;
            }
            // Pause Cloudflare music receiver telemetry TX during active voice/TTS turns
            if (s_wsOpen && !isVoiceTurnActive() && (nowMs - lastTelemetry >= kTelemetryMs)) {
                lastTelemetry = nowMs;
                bool playingNow = s_receiving && nasha::audio_out::isPlaying() && !nasha::audio_out::isMusicPaused();
                char tel[256];
                snprintf(
                    tel, sizeof(tel),
                    "{\"type\":\"receiver_telemetry\",\"receiving\":%s,\"playing\":%s,"
                    "\"bufferFillPct\":%lu,\"underruns\":%lu,\"packetsRx\":%lu,"
                    "\"packetsDropped\":%lu,\"sampleRate\":%lu}",
                    s_receiving ? "true" : "false",
                    playingNow ? "true" : "false",
                    static_cast<unsigned long>(nasha::audio_out::getBufferFillPct()),
                    static_cast<unsigned long>(nasha::audio_out::getUnderrunCount()),
                    static_cast<unsigned long>(s_packetsRx),
                    static_cast<unsigned long>(s_packetsDropped),
                    static_cast<unsigned long>(s_sampleRateHz)
                );
                esp_websocket_client_send_text(s_ws, tel, static_cast<int>(std::strlen(tel)), pdMS_TO_TICKS(500));
            }
            vTaskDelay(pdMS_TO_TICKS(200));
        }

        esp_websocket_client_stop(s_ws);
        esp_websocket_client_destroy(s_ws);
        s_ws = nullptr;
        s_wsOpen = false;
        s_receiving = false;
        if (!nasha::udp_audio::getStats().receiving) {
            nasha::audio_out::endMusicStream();
        }
        if (s_running) {
            vTaskDelay(pdMS_TO_TICKS(1500));
        }
    }

    s_task = nullptr;
    vTaskDelete(nullptr);
}

esp_err_t start(const char* baseHost) {
    if (s_running) return ESP_OK;
    if (baseHost && baseHost[0] != '\0') s_baseHost = baseHost;
    s_running = true;
    // Run on CPU 0 so TLS handshakes never trigger IDLE1 task_wdt against MultiNet6 on CPU 1
    BaseType_t ok = xTaskCreatePinnedToCore(lbraTask, "nasha_lbra", 6144, nullptr, 2, &s_task, 0);
    if (ok != pdPASS) {
        s_running = false;
        return ESP_ERR_NO_MEM;
    }
    return ESP_OK;
}

void stop() {
    s_running = false;
    s_wsClosed = true;
}

bool requestPairingCode(bool forceRefresh) {
    if (!s_running) return false;
    if (forceRefresh) s_forcePairFlag = true;
    return true;
}

void wakePolling() {
    if (!s_running) return;
    if (s_authDisabled) {
        s_authDisabled = false;
        ESP_LOGI(TAG, "LBRA polling woken on demand (media_control play)");
    }
}

void onWifiStateChanged(bool up) {
    s_wifiUp = up;
    if (!up) {
        s_wsClosed = true;
    }
}

Stats getStats() {
    Stats st;
    st.running = s_running;
    st.paired = s_paired;
    st.wsConnected = s_wsOpen;
    st.receiving = s_receiving;
    st.playing = s_receiving && nasha::audio_out::isPlaying() && !nasha::audio_out::isMusicPaused();
    st.sampleRateHz = s_sampleRateHz;
    st.bufferFillPct = nasha::audio_out::getBufferFillPct();
    st.packetsRx = s_packetsRx;
    st.packetsDropped = s_packetsDropped;
    st.underruns = nasha::audio_out::getUnderrunCount();
    snprintf(st.deviceId, sizeof(st.deviceId), "%s", s_deviceId.c_str());
    snprintf(st.pairingCode, sizeof(st.pairingCode), "%s", s_pairingCode.c_str());
    return st;
}

}  // namespace nasha::lbra_audio
