#pragma once

#include "esp_err.h"
#include <stddef.h>
#include <stdint.h>
#include <string>
#include <vector>

namespace nasha::sd {

struct MediaEntry {
    std::string name;      // e.g. "sakura.jpg" or "hearts.rgb565"
    uint32_t sizeBytes = 0;
    bool isGif = false;
    bool favourite = false;
};

struct PredefinedReply {
    std::string key;       // e.g. "good_morning"
    std::string trigger;   // e.g. "good morning"
    std::string text;      // rendered with live nickname, e.g. "Good morning, Krishna!"
};

struct SpaceInfo {
    bool mounted = false;
    uint64_t totalBytes = 0;
    uint64_t usedBytes = 0;
};

struct FolderStats {
    uint32_t fileCount = 0;
    uint64_t totalBytes = 0;
};

// Mounts microSD card on dedicated SPI3_HOST (CS=15, SCK=21, MOSI=47, MISO=2).
// Gracefully returns ESP_ERR_NOT_FOUND when no card is inserted (no crash).
esp_err_t init();
esp_err_t retryMount();
bool isMounted();
SpaceInfo getSpaceInfo();
FolderStats getFolderStats(const char* subFolder);

std::vector<MediaEntry> listMedia(bool isGif);
std::string getMediaPath(bool isGif, const std::string& name);
bool toggleFavourite(bool isGif, const std::string& name);
bool deleteMedia(bool isGif, const std::string& name);

// Saves a received Animation Studio expression into /sdcard/gifs/<name>.lbg (LBG2 format)
bool saveAnimGif(
    const std::string& rawName,
    uint16_t width,
    uint16_t height,
    uint8_t fps,
    uint16_t frameCount,
    uint8_t pixelFormat,
    uint16_t fgColor,
    uint16_t bgColor,
    const uint8_t* rawData,
    size_t rawLen,
    std::string& outSavedName
);

// Loads a 320x240 RGB565 (153600 B) or JPEG photo into destination BE RGB565 framebuffer (PSRAM).
bool loadPhotoToRgb565(const std::string& name, uint16_t* dstBe, uint16_t w, uint16_t h);
// Streams a raw RGB565, LBG1 (320x240 BE), or LBG2 (scaled native expression) animation frame from /sdcard/gifs/<name>.
bool loadGifFrameToRgb565(const std::string& name, uint32_t frameIdx, uint16_t* dstBe, uint16_t w, uint16_t h, uint16_t& outFrameCount);

// Predefined replies stored in /sdcard/replies/ with dynamic {name} nickname substitution.
bool syncPredefinedReplies(const std::string& nickname);
std::vector<PredefinedReply> listPredefinedReplies(const std::string& nickname);
bool matchPredefinedReply(const std::string& prompt, const std::string& nickname, std::string& outReply);
std::string buildRepliesJson(const std::string& nickname);

std::string buildListJson(bool isGif);
const char* getRootPath();

}  // namespace nasha::sd
