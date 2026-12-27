#pragma once

#include "cJSON.h"
#include <stdint.h>
#include <string>

namespace nasha::sync {

struct Identity {
    std::string botName = "Nasha";
    std::string userNickname = "Darling";
    std::string greeting = "Hello! I'm always here for you.";
    int tzOffsetMin = 330; // IST default (+5:30)
};

struct NotificationPrefs {
    bool enabled = true;
    std::string tonePreset = "LoveBot Chime";
    int volumePct = 85;
    bool reminderAlerts = true;
    bool quietHoursEnabled = false;
    int quietStartHour = 22;
    int quietEndHour = 7;
};

void init();
void startSntp();
bool isTimeSynced();

// Control message handlers
bool handleControlMessage(const char* type, const cJSON* doc, std::string& outReplyAction);

// Reminder tick (call every ~1s): returns true if a reminder just fired
bool checkDueReminders(std::string& outId, std::string& outTitle, std::string& outTime);

// Snapshot getters
const Identity& getIdentity();
const NotificationPrefs& getNotificationPrefs();
int getActiveReminderCount();
int getChatCount();
uint8_t getBrightness();
void setBrightness(uint8_t pct);

// Build telemetry payload for LoveDashboardScreen
std::string buildDeviceStatusJson(const std::string& deviceId, const std::string& stateName);

}  // namespace nasha::sync
