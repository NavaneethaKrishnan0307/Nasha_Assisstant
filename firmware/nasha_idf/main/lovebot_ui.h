#pragma once

#include <stdint.h>
#include <string>

namespace nasha::ui {

enum class Screen : uint8_t {
    HOME = 0,
    MAIN_MENU,
    MEDIA_CENTRE,
    PHOTO_GALLERY,
    GIF_GALLERY,
    WALLPAPERS,
    SPOTIFY,
    TRANSFER,
    FACE_STUDIO,
    ARCADE,
    PLANNER,
    DEVICE_CENTRE,
    ENVIRONMENT,
    SETTINGS,
    ALERTS
};

enum class Wallpaper : uint8_t {
    DEFAULT_LOVEBOT = 0,
    GALAXY,
    STARS,
    HEARTS,
    OCEAN,
    RAIN,
    FLOWERS,
    SNOW,
    WINTER,
    SUMMER,
    SPRING,
    SUNSET,
    AUTUMN,
    AURORA,
    FIREFLIES,
    CYBER,
    SAKURA,
    NEBULA,
    SD_PHOTO,
    SD_GIF,
    LIVE_SKY,
    AUTO_SEASON,
    LANTERNS,
    BUBBLES,
    STARWARP
};

enum class Season : uint8_t {
    AUTO = 0,
    SPRING = 1,
    SUMMER = 2,
    MONSOON = 3,
    AUTUMN = 4,
    PRE_WINTER = 5,
    WINTER = 6
};

enum class FaceExpr : uint8_t {
    IDLE = 0,
    HAPPY,
    SLEEPY,
    LISTENING,
    THINKING,
    SPEAKING,
    BLUSH,
    EXCITED,
    ANGRY,
    CRY,
    SLEEPING,
    SURPRISED,
    LOVE,
    WINK
};

struct Config {
    Wallpaper wallpaper = Wallpaper::RAIN;
    char sdWallpaperName[68] = "";
    Wallpaper prevWallpaper = Wallpaper::RAIN;
    char prevSdWallpaperName[68] = "";
    uint8_t speedPct = 100;       // 50..200
    uint8_t brightnessPct = 90;   // 25..100
    bool loopAnim = true;
    bool visorHalo = true;
};

struct RuntimeStatus {
    const char* botName = "LoveBot";
    bool wifiConnected = false;
    bool relayConnected = false;
    bool appOnline = false;
    const char* ipStr = "0.0.0.0";
    bool micMuted = false;
    int volumePct = 80;
    const char* caption = "STANDBY";
    FaceExpr expr = FaceExpr::IDLE;
    int driftX = 0;
    int blink = 0;
    uint32_t tick = 0;
    // Spotify Now Playing (NO visualizer)
    const char* track = "";
    const char* artist = "";
    const char* album = "";
    bool musicPaused = false;
    bool musicEnded = false;
    uint32_t posSec = 0;
    uint32_t durSec = 0;
};

void init();

Screen getScreen();
uint8_t getPage();
void setScreen(Screen s, uint8_t page = 0);
void goHome();
void goBack();
void nextPage();
void prevPage();

// Navigation shortcuts (swipes + 4x TTP223 + serial CLI)
void onSwipeUp();
void onSwipeLeft();
void onSwipeDown();
void onSwipeRight();
bool handleTap(int x, int y);

// Wireless transfer progress hook (for Screen 9)
void setTransferProgress(const char* fileName, uint32_t bytesDone, uint32_t totalBytes, bool active, bool ok = false);
void setAlbumArtRgb565(const uint16_t* pixels118Be);
bool setAlbumArtJpegBase64(const char* b64);
void queueAlbumArtJpegBase64(const char* b64);
bool processPendingAlbumArt();
bool hasAlbumArt();
void clearAlbumArt();
void setMusicPausedLocal(bool paused);
bool isMusicPausedLocal();
void setMusicEndedLocal(bool ended);
bool isMusicEndedLocal();

// Wallpaper & customization (live hot-swap, no reboot)
const Config& getConfig();
void setWallpaper(Wallpaper wp);
bool setWallpaperByName(const char* name);
void setSdWallpaper(bool isGif, const std::string& name);
const char* getWallpaperName(Wallpaper wp);
const char* getScreenName(Screen s);
void setSpeedPct(uint8_t pct);
void setBrightnessPct(uint8_t pct);
void setLoopAnim(bool en);
void setVisorHalo(bool en);
void restoreDefaultWallpaper();
void setSkyTimeOverride(int hour0to23OrNeg1);
void setSeasonOverride(Season s);
Season getSeasonOverride();
const char* getSeasonName(Season s);
void setGardenStageOverride(int stage0to3OrNeg1);
void openGardenScreen();

// Interactive reactions, petting, and safe runtime TTP223 touch-pad toggle (persisted in NVS).
void triggerReaction(FaceExpr expr, uint32_t durationMs = 5000, const char* caption = nullptr, bool showXpBadge = false);
void clearReaction();
bool hasActiveReaction();
FaceExpr getActiveReaction();
const char* getReactionCaption();
bool areTouchPadsEnabled();
void setTouchPadsEnabled(bool en);
std::string getStatusJson();

// Renders the active screen (or running Arcade game) into native 320x240 BE RGB565 PSRAM framebuffer.
void renderScreen(uint16_t* fb, uint16_t w, uint16_t h, const RuntimeStatus& st);
void renderWallpaper(uint16_t* fb, uint16_t w, uint16_t h, Wallpaper wp, uint32_t animTick, bool loop);

}  // namespace nasha::ui
