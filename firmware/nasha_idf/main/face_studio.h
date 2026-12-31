#pragma once

#include <stdint.h>
#include <string>

namespace nasha::face_studio {

struct State {
    uint32_t xp = 0;
    uint8_t level = 1;
    uint8_t gardenStage = 0;      // 0=Seed, 1=Sprout, 2=Bud, 3=Bloom, 4=Crystal Lotus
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
};

void init();
const State& getState();
const char* getLevelTitle(uint8_t level);
const char* getGardenName(uint8_t stage);
int getUnlockedBadgeCount();

// Real interaction triggers (persisted to NVS)
void addXp(uint32_t amount);
void recordChat();
void recordGamePlayed();
void recordReminderDone();
void petRobot();
bool dailyCheckIn();
bool waterGarden();

std::string getStatusJson();

}  // namespace nasha::face_studio
