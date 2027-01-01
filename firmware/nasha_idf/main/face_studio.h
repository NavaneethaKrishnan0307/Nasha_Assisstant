#pragma once

#include <stdint.h>
#include <string>

namespace nasha::face_studio {

enum class EyeStyle : uint8_t {
    ROUND = 0,
    ANIME = 1,
    PIXEL = 2,
    VISOR = 3
};

enum class EyeColor : uint8_t {
    CYAN = 0,
    MINT = 1,
    AMBER = 2,
    ROSE = 3,
    VIOLET = 4
};

struct State {
    uint32_t xp = 0;
    uint8_t level = 1;
    uint8_t gardenStage = 0;      // 0=Sprouts, 1=Meadow, 2=Pond, 3=Crystal Grove
    uint8_t gardenWaterDays = 0;
    int32_t lastWaterDayKey = 0;  // YYYYMMDD
    uint16_t careStreak = 0;
    int32_t lastCareDayKey = 0;
    uint8_t moodPct = 75;         // 0..100
    uint32_t petCount = 0;
    uint32_t chatsCount = 0;
    uint32_t gamesCount = 0;
    uint32_t remindersDone = 0;
    uint16_t badgeMask = 0;       // Bitmask of 8 achievements

    // Extended progression, check-in rewards & Face Style customization
    uint8_t seeds = 0;
    uint8_t eyeStyle = 0;         // EyeStyle enum (0..3)
    uint8_t eyeColor = 0;         // EyeColor enum (0..4)
    bool blushOn = true;
    uint8_t eyeMask = 0x01;       // Bitmask of unlocked EyeStyles (ROUND always on)
    uint8_t colorMask = 0x01;     // Bitmask of unlocked EyeColors (CYAN always on)

    // Daily rotating tasks (reset each IST day)
    int32_t taskDayKey = 0;
    uint8_t dailyWater = 0;
    uint8_t dailyChats = 0;
    uint8_t dailyGames = 0;
    uint8_t dailyTaskClaimedMask = 0;

    // Interactive 4-plot Garden Beds (0=empty, 1=sprout, 2=bud, 3=bloom ready to harvest)
    uint8_t plotState[4] = {1, 0, 0, 0};
    uint8_t plotCrop[4] = {0, 1, 2, 3}; // 0=Rose, 1=Sunflower, 2=Tulip, 3=Lotus
    uint32_t harvestCount = 0;

    // One-shot celebration popup state (not persisted)
    bool hasPendingCelebration = false;
    char pendingUnlockText[48] = "";
    uint8_t pendingEquipEye = 0xFF;
    uint8_t pendingEquipColor = 0xFF;
};

void init();
const State& getState();
const char* getLevelTitle(uint8_t level);
const char* getGardenName(uint8_t stage);
const char* getNextUnlockHint();
const char* getEyeStyleName(uint8_t style);
const char* getEyeColorName(uint8_t color);
const char* getEyeUnlockHint(uint8_t style);
const char* getColorUnlockHint(uint8_t color);
int getUnlockedBadgeCount();
void getBadgeProgress(int idx, uint32_t& cur, uint32_t& goal);

// Unlock & customization API (persisted to NVS)
bool isEyeUnlocked(uint8_t style);
bool isColorUnlocked(uint8_t color);
bool setEyeStyle(uint8_t style);
bool setEyeColor(uint8_t color);
void setBlushOn(bool on);

// Check-in & task helpers
bool canCheckInToday();
bool canWaterToday();
int getNextCheckInDay(); // 1..7 on streak ladder
const char* getCheckInRewardLabel(int day1to7);
bool hasPendingActionDot();
void dismissCelebration(bool equipReward);
void unlockAllForDemo();

// Real interaction triggers (persisted to NVS)
void addXp(uint32_t amount);
void recordChat();
void recordGamePlayed();
void recordReminderDone();
void petRobot();
bool dailyCheckIn();
bool waterGarden();
int interactGardenPlot(int slot0to3); // 0=no seeds, 1=planted, 2=growing, 3=harvested!
bool recordGardenSceneryTap();        // +2 XP up to 5 times per IST day
bool hasPlotReadyToHarvest();
bool hasAnyGrowingPlot();
void setGardenStageForDemo(uint8_t stage0to3);

std::string getStatusJson();

}  // namespace nasha::face_studio
