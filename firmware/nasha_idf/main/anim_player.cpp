#include "anim_player.h"
#include "audio_output.h"
#include "display_ili9341.h"
#include "sd_store.h"
#include "cJSON.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include <cstdio>
#include <cstring>

namespace nasha::anim {

static const char* TAG = "nasha_anim";
static constexpr size_t kPsramHeadroomBytes = 512U * 1024U;          // Keep free for TLS, audio & framebuffer
static constexpr size_t kMaxAnimHardCap     = 5U * 1024U * 1024U;    // Safe cap on 8 MB Octal PSRAM
static constexpr size_t kMaxPacketBytes     = 12U + 8192U + 4U;      // Up to 8 KB LBDT payload + framing
static constexpr uint16_t kProgressEvery    = 16U;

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

static SemaphoreHandle_t s_mtx = nullptr;
static TaskHandle_t s_task = nullptr;
static EventCallback s_relayCb = nullptr;

static AnimCfg s_cfg;
static uint8_t* s_buf = nullptr;
static bool s_ready = false;
static bool s_playing = false;
static bool s_resetFrame = false;
static bool s_rxActive = false;
static bool s_rxFromRelay = false;
static uint32_t s_rxBytes = 0;
static uint16_t s_rxExpectedChunk = 0;
static uint16_t s_curFrame = 0;
static char s_lastError[64] = "";
static char s_pendingName[48] = "expression";

static uint8_t s_pktStage[kMaxPacketBytes + 64];
static size_t s_pktStageLen = 0;

static uint32_t crc32Update(const uint8_t* data, size_t len, uint32_t seed = 0) {
    uint32_t crc = ~seed;
    for (size_t i = 0; i < len; ++i) {
        crc ^= data[i];
        for (int b = 0; b < 8; ++b) {
            crc = (crc & 1U) ? ((crc >> 1) ^ 0xEDB88320U) : (crc >> 1);
        }
    }
    return ~crc;
}

static uint32_t computeMaxAllocBytes() {
    size_t freePsram = heap_caps_get_free_size(MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (freePsram <= kPsramHeadroomBytes) return 0;
    size_t avail = freePsram - kPsramHeadroomBytes;
    if (avail > kMaxAnimHardCap) avail = kMaxAnimHardCap;
    return static_cast<uint32_t>(avail);
}

static void setErrorLocked(const char* err) {
    if (!err) {
        s_lastError[0] = '\0';
        return;
    }
    std::strncpy(s_lastError, err, sizeof(s_lastError) - 1);
    s_lastError[sizeof(s_lastError) - 1] = '\0';
}

static void emitRelayEvent(const char* json) {
    if (s_relayCb && json && json[0] != '\0') {
        s_relayCb(std::string(json));
    }
}

static std::string makeEventJson(
    const char* eventName,
    const char* message = nullptr,
    uint32_t chunkIdx = 0,
    uint32_t totalChunks = 0,
    uint32_t bytes = 0,
    uint32_t crc32 = 0,
    uint32_t frameCount = 0,
    bool ready = false,
    bool playing = false
) {
    cJSON* root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "type", "anim_control");
    if (eventName) cJSON_AddStringToObject(root, "event", eventName);
    if (message && message[0] != '\0') cJSON_AddStringToObject(root, "message", message);
    if (totalChunks > 0) {
        cJSON_AddNumberToObject(root, "chunk", static_cast<double>(chunkIdx));
        cJSON_AddNumberToObject(root, "totalChunks", static_cast<double>(totalChunks));
    }
    if (bytes > 0) cJSON_AddNumberToObject(root, "bytes", static_cast<double>(bytes));
    if (crc32 > 0) cJSON_AddNumberToObject(root, "crc32", static_cast<double>(crc32));
    if (frameCount > 0) cJSON_AddNumberToObject(root, "frameCount", static_cast<double>(frameCount));
    cJSON_AddBoolToObject(root, "animReady", ready);
    cJSON_AddBoolToObject(root, "playing", playing);
    cJSON_AddNumberToObject(root, "freePsramBytes",
                            static_cast<double>(heap_caps_get_free_size(MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)));
    cJSON_AddNumberToObject(root, "maxAllocBytes", static_cast<double>(computeMaxAllocBytes()));
    char* printed = cJSON_PrintUnformatted(root);
    std::string out = printed ? printed : "{}";
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return out;
}

static void resetLocked(bool clearError) {
    s_rxActive = false;
    s_rxFromRelay = false;
    s_rxBytes = 0;
    s_rxExpectedChunk = 0;
    s_ready = false;
    s_playing = false;
    s_resetFrame = true;
    s_curFrame = 0;
    if (clearError) s_lastError[0] = '\0';
    nasha::display::setAnimationActive(false);
    if (s_buf) {
        heap_caps_free(s_buf);
        s_buf = nullptr;
    }
}

static void animPlayTask(void*) {
    bool wasActive = false;
    while (true) {
        uint32_t delayMs = 50U;
        bool drew = false;

        if (s_mtx && xSemaphoreTake(s_mtx, pdMS_TO_TICKS(100)) == pdTRUE) {
            if (s_playing && s_ready && s_buf && !nasha::audio_out::isPlaying()) {
                nasha::display::setAnimationActive(true);
                wasActive = true;
                if (s_resetFrame) {
                    s_curFrame = 0;
                    s_resetFrame = false;
                }
                const uint32_t frameBytes = (s_cfg.pixelFormat == 0)
                    ? static_cast<uint32_t>(((s_cfg.width + 7) / 8) * s_cfg.height)
                    : static_cast<uint32_t>(s_cfg.width) * s_cfg.height * 2U;
                if (s_cfg.frameCount > 0 &&
                    frameBytes > 0 &&
                    static_cast<uint64_t>(s_curFrame) * frameBytes + frameBytes <= s_cfg.totalBytes) {
                    nasha::display::renderAnimationFrame(
                        s_buf + static_cast<size_t>(s_curFrame) * frameBytes,
                        s_cfg.width,
                        s_cfg.height,
                        s_cfg.pixelFormat,
                        s_cfg.fgColor,
                        s_cfg.bgColor
                    );
                    if (s_curFrame + 1 < s_cfg.frameCount) {
                        s_curFrame++;
                    } else if (s_cfg.loop) {
                        s_curFrame = 0;
                    }
                    drew = true;
                }
                delayMs = (s_cfg.fps > 0) ? (1000U / s_cfg.fps) : 100U;
                if (delayMs < 20U) delayMs = 20U;
            } else if (wasActive) {
                wasActive = false;
                nasha::display::setAnimationActive(false);
            }
            xSemaphoreGive(s_mtx);
        }

        vTaskDelay(pdMS_TO_TICKS(drew ? delayMs : 50U));
    }
}

void init() {
    if (!s_mtx) {
        s_mtx = xSemaphoreCreateMutex();
    }
    if (!s_task) {
        xTaskCreatePinnedToCore(animPlayTask, "nasha_anim", 4096, nullptr, 1, &s_task, 0);
    }
}

void setRelayEventCallback(EventCallback cb) {
    s_relayCb = cb;
}

bool isAnimPacket(const uint8_t* data, size_t len) {
    if (!data || len < 4) return false;
    return std::memcmp(data, "LBST", 4) == 0 ||
           std::memcmp(data, "LBDT", 4) == 0 ||
           std::memcmp(data, "LBED", 4) == 0;
}

void resetHttpStaging() {
    s_pktStageLen = 0;
}

void setPendingName(const char* name) {
    if (!name || !name[0]) {
        std::strncpy(s_pendingName, "expression", sizeof(s_pendingName) - 1);
        return;
    }
    std::strncpy(s_pendingName, name, sizeof(s_pendingName) - 1);
    s_pendingName[sizeof(s_pendingName) - 1] = '\0';
}

bool handlePacket(const uint8_t* pkt, size_t len, bool fromRelay) {
    if (!pkt || len < 12) return false;
    if (!s_mtx) init();

    std::string pendingEvent;
    bool ok = false;

    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(2000)) != pdTRUE) {
        if (fromRelay) {
            emitRelayEvent(makeEventJson("error", "Animation player busy, try again").c_str());
        }
        return false;
    }

    if (len >= 24 && std::memcmp(pkt, "LBST", 4) == 0) {
        if (fromRelay && nasha::audio_out::isStreaming()) {
            setErrorLocked("audio_busy");
            pendingEvent = makeEventJson("error", "Audio stream active — pause voice/music first");
            xSemaphoreGive(s_mtx);
            emitRelayEvent(pendingEvent.c_str());
            return false;
        }

        // Release any previous animation BEFORE checking available PSRAM.
        resetLocked(/*clearError=*/true);

        std::memcpy(&s_cfg.width, pkt + 4, 2);
        std::memcpy(&s_cfg.height, pkt + 6, 2);
        s_cfg.fps = pkt[8] ? pkt[8] : 10;
        std::memcpy(&s_cfg.frameCount, pkt + 9, 2);
        std::memcpy(&s_cfg.totalBytes, pkt + 11, 4);
        std::memcpy(&s_cfg.expectedCrc, pkt + 15, 4);
        std::memcpy(&s_cfg.totalChunks, pkt + 19, 2);
        s_cfg.pixelFormat = pkt[22];
        s_cfg.loop = (pkt[23] & 0x01) != 0;
        if (len >= 28 && (pkt[23] & 0x02) != 0) {
            std::memcpy(&s_cfg.fgColor, pkt + 24, 2);
            std::memcpy(&s_cfg.bgColor, pkt + 26, 2);
        } else {
            s_cfg.fgColor = 0x07FF;
            s_cfg.bgColor = 0x0000;
        }

        const uint32_t maxAlloc = computeMaxAllocBytes();
        if (s_cfg.width == 0 || s_cfg.height == 0 || s_cfg.width > 640 || s_cfg.height > 640) {
            setErrorLocked("invalid_dimensions");
            pendingEvent = makeEventJson("error", "Invalid animation dimensions");
        } else if (s_cfg.totalBytes == 0) {
            setErrorLocked("empty_stream");
            pendingEvent = makeEventJson("error", "Animation has 0 bytes");
        } else if (s_cfg.totalBytes > maxAlloc) {
            char msg[96];
            std::snprintf(msg, sizeof(msg), "Too large (%lu B) for free PSRAM (%lu B max)",
                          static_cast<unsigned long>(s_cfg.totalBytes),
                          static_cast<unsigned long>(maxAlloc));
            setErrorLocked(msg);
            ESP_LOGW(TAG, "%s", msg);
            pendingEvent = makeEventJson("error", msg, 0, s_cfg.totalChunks, s_cfg.totalBytes);
        } else {
            s_buf = static_cast<uint8_t*>(
                heap_caps_malloc(s_cfg.totalBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)
            );
            if (!s_buf) {
                setErrorLocked("psram_oom");
                pendingEvent = makeEventJson("error", "PSRAM allocation failed", 0, s_cfg.totalChunks, s_cfg.totalBytes);
            } else {
                s_rxActive = true;
                s_rxFromRelay = fromRelay;
                ok = true;
                ESP_LOGI(TAG, "Anim RX (%s) start: %ux%u %ufps %u frames (%lu B, %u chunks, fmt=%u fg=0x%04X bg=0x%04X)",
                         fromRelay ? "relay" : "http",
                         s_cfg.width, s_cfg.height, s_cfg.fps, s_cfg.frameCount,
                         static_cast<unsigned long>(s_cfg.totalBytes),
                         s_cfg.totalChunks, s_cfg.pixelFormat,
                         s_cfg.fgColor, s_cfg.bgColor);
                if (fromRelay) {
                    pendingEvent = makeEventJson("start_ok", "Ready to receive chunks",
                                                 0, s_cfg.totalChunks, s_cfg.totalBytes);
                }
            }
        }
    } else if (std::memcmp(pkt, "LBDT", 4) == 0) {
        if (!s_rxActive || !s_buf) {
            if (fromRelay) {
                pendingEvent = makeEventJson("error", "No active animation upload");
            }
        } else if (len < 16) {
            setErrorLocked("chunk_short");
            resetLocked(/*clearError=*/false);
            if (fromRelay) pendingEvent = makeEventJson("error", "Truncated chunk packet");
        } else {
            uint16_t idx = 0, plen = 0;
            std::memcpy(&idx, pkt + 4, 2);
            std::memcpy(&plen, pkt + 8, 2);
            if (len < static_cast<size_t>(12 + plen + 4) || idx != s_rxExpectedChunk) {
                char msg[64];
                std::snprintf(msg, sizeof(msg), "Chunk sequence error (got %u exp %u)", idx, s_rxExpectedChunk);
                setErrorLocked(msg);
                ESP_LOGW(TAG, "%s", msg);
                resetLocked(/*clearError=*/false);
                if (fromRelay) pendingEvent = makeEventJson("error", msg);
            } else if (static_cast<uint64_t>(s_rxBytes) + plen > s_cfg.totalBytes) {
                setErrorLocked("overflow");
                resetLocked(/*clearError=*/false);
                if (fromRelay) pendingEvent = makeEventJson("error", "Animation buffer overflow");
            } else {
                const uint8_t* payload = pkt + 12;
                uint32_t expectedChunkCrc = 0;
                std::memcpy(&expectedChunkCrc, pkt + 12 + plen, 4);
                if (crc32Update(payload, plen) != expectedChunkCrc) {
                    char msg[64];
                    std::snprintf(msg, sizeof(msg), "Chunk %u CRC mismatch", idx);
                    setErrorLocked(msg);
                    ESP_LOGW(TAG, "%s", msg);
                    resetLocked(/*clearError=*/false);
                    if (fromRelay) pendingEvent = makeEventJson("error", msg);
                } else {
                    std::memcpy(s_buf + s_rxBytes, payload, plen);
                    s_rxBytes += plen;
                    s_rxExpectedChunk++;
                    ok = true;
                    if (s_rxFromRelay && fromRelay &&
                        (s_rxExpectedChunk == s_cfg.totalChunks ||
                         (s_rxExpectedChunk % kProgressEvery) == 0)) {
                        pendingEvent = makeEventJson("progress", nullptr,
                                                     s_rxExpectedChunk, s_cfg.totalChunks, s_rxBytes);
                    }
                }
            }
        }
    } else if (std::memcmp(pkt, "LBED", 4) == 0) {
        if (!s_rxActive || !s_buf) {
            if (fromRelay) {
                pendingEvent = makeEventJson("error", "No active animation upload to finalize");
            }
        } else {
            uint32_t actualCrc = crc32Update(s_buf, s_rxBytes);
            if (actualCrc == s_cfg.expectedCrc && s_rxBytes == s_cfg.totalBytes) {
                s_rxActive = false;
                s_rxFromRelay = false;
                s_ready = true;
                s_playing = true;
                s_resetFrame = true;
                setErrorLocked("");
                ok = true;
                ESP_LOGI(TAG, "Anim VERIFIED (%lu B, %u frames, crc=0x%08lX) -> playing!",
                         static_cast<unsigned long>(s_rxBytes),
                         s_cfg.frameCount,
                         static_cast<unsigned long>(actualCrc));
                std::string savedGif;
                if (nasha::sd::isMounted()) {
                    nasha::sd::saveAnimGif(
                        s_pendingName,
                        s_cfg.width, s_cfg.height, s_cfg.fps, s_cfg.frameCount,
                        s_cfg.pixelFormat, s_cfg.fgColor, s_cfg.bgColor,
                        s_buf, s_rxBytes, savedGif
                    );
                }
                if (fromRelay) {
                    const char* vMsg = savedGif.empty()
                        ? "Verified in PSRAM and playing"
                        : "Verified & saved to /sdcard/gifs/";
                    pendingEvent = makeEventJson("verified", vMsg,
                                                 s_cfg.totalChunks, s_cfg.totalChunks,
                                                 s_rxBytes, actualCrc, s_cfg.frameCount,
                                                 /*ready=*/true, /*playing=*/true);
                }
            } else {
                char msg[80];
                std::snprintf(msg, sizeof(msg), "CRC mismatch (got 0x%08lX exp 0x%08lX)",
                              static_cast<unsigned long>(actualCrc),
                              static_cast<unsigned long>(s_cfg.expectedCrc));
                setErrorLocked(msg);
                ESP_LOGW(TAG, "%s", msg);
                resetLocked(/*clearError=*/false);
                if (fromRelay) pendingEvent = makeEventJson("error", msg);
            }
        }
    }

    xSemaphoreGive(s_mtx);
    if (!pendingEvent.empty()) {
        emitRelayEvent(pendingEvent.c_str());
    }
    return ok;
}

void feedBytes(const uint8_t* data, size_t len) {
    if (!data || len == 0) return;
    size_t pos = 0;
    while (pos < len) {
        size_t space = sizeof(s_pktStage) - s_pktStageLen;
        if (space == 0) {
            s_pktStageLen = 0;
            space = sizeof(s_pktStage);
        }
        size_t take = len - pos;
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
                if (pktLen > sizeof(s_pktStage)) {
                    std::memmove(s_pktStage, s_pktStage + 1, s_pktStageLen - 1);
                    s_pktStageLen--;
                    continue;
                }
            } else if (std::memcmp(s_pktStage, "LBED", 4) == 0) {
                pktLen = 12;
            } else {
                std::memmove(s_pktStage, s_pktStage + 1, s_pktStageLen - 1);
                s_pktStageLen--;
                continue;
            }
            if (s_pktStageLen < pktLen) break;
            handlePacket(s_pktStage, pktLen, /*fromRelay=*/false);
            size_t rem = s_pktStageLen - pktLen;
            if (rem > 0) std::memmove(s_pktStage, s_pktStage + pktLen, rem);
            s_pktStageLen = rem;
        }
    }
}

void abortRx(bool notifyRelay) {
    if (!s_mtx) init();
    std::string evt;
    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(1000)) == pdTRUE) {
        s_pktStageLen = 0;
        resetLocked(/*clearError=*/true);
        setErrorLocked("aborted");
        if (notifyRelay) {
            evt = makeEventJson("aborted", "Animation transfer aborted");
        }
        xSemaphoreGive(s_mtx);
    }
    if (!evt.empty()) emitRelayEvent(evt.c_str());
}

bool control(const char* action, std::string& outMessage) {
    if (!action || !action[0]) return false;
    if (!s_mtx) init();
    outMessage.clear();

    bool ok = true;
    std::string evt;

    if (xSemaphoreTake(s_mtx, pdMS_TO_TICKS(1000)) != pdTRUE) {
        outMessage = "Player busy";
        return false;
    }

    if (std::strcmp(action, "play") == 0 || std::strcmp(action, "resume") == 0) {
        if (s_ready && s_buf) {
            s_playing = true;
            s_resetFrame = true;
            outMessage = "Playing animation";
        } else {
            ok = false;
            outMessage = "No animation loaded";
        }
    } else if (std::strcmp(action, "pause") == 0) {
        s_playing = false;
        nasha::display::setAnimationActive(false);
        outMessage = "Animation paused";
    } else if (std::strcmp(action, "stop") == 0) {
        s_playing = false;
        s_resetFrame = true;
        nasha::display::setAnimationActive(false);
        nasha::display::showMode(nasha::display::Mode::IDLE);
        outMessage = "Animation stopped";
    } else if (std::strcmp(action, "clear") == 0) {
        s_pktStageLen = 0;
        resetLocked(/*clearError=*/true);
        nasha::display::showMode(nasha::display::Mode::IDLE);
        outMessage = "Animation cleared from PSRAM";
    } else if (std::strcmp(action, "abort") == 0) {
        s_pktStageLen = 0;
        resetLocked(/*clearError=*/true);
        setErrorLocked("aborted");
        nasha::display::showMode(nasha::display::Mode::IDLE);
        outMessage = "Animation transfer aborted";
    } else if (std::strcmp(action, "status") == 0) {
        outMessage = s_playing ? "playing" : (s_ready ? "paused" : "ready");
    } else {
        ok = false;
        outMessage = "Unknown animation action";
    }

    evt = makeEventJson(
        std::strcmp(action, "abort") == 0 ? "aborted" : "status",
        outMessage.c_str(),
        s_rxExpectedChunk,
        s_cfg.totalChunks,
        s_ready ? s_cfg.totalBytes : s_rxBytes,
        s_ready ? s_cfg.expectedCrc : 0,
        s_cfg.frameCount,
        s_ready,
        s_playing
    );
    xSemaphoreGive(s_mtx);

    if (s_relayCb && !evt.empty()) {
        emitRelayEvent(evt.c_str());
    }
    return ok;
}

Status getStatus() {
    Status st;
    st.freePsramBytes = static_cast<uint32_t>(heap_caps_get_free_size(MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    st.maxAllocBytes = computeMaxAllocBytes();
    if (s_mtx && xSemaphoreTake(s_mtx, pdMS_TO_TICKS(100)) == pdTRUE) {
        st.ready = s_ready;
        st.playing = s_playing;
        st.rxActive = s_rxActive;
        st.width = s_cfg.width;
        st.height = s_cfg.height;
        st.fps = s_cfg.fps;
        st.frameCount = s_cfg.frameCount;
        st.totalBytes = s_cfg.totalBytes;
        st.rxBytes = s_rxBytes;
        st.crc32 = s_cfg.expectedCrc;
        std::memcpy(st.lastError, s_lastError, sizeof(st.lastError));
        xSemaphoreGive(s_mtx);
    }
    return st;
}

std::string buildStatusJson(const char* eventName) {
    Status st = getStatus();
    return makeEventJson(
        eventName ? eventName : "status",
        st.lastError[0] ? st.lastError : (st.playing ? "playing" : (st.ready ? "paused" : "ready")),
        0,
        0,
        st.ready ? st.totalBytes : st.rxBytes,
        st.ready ? st.crc32 : 0,
        st.frameCount,
        st.ready,
        st.playing
    );
}

}  // namespace nasha::anim
