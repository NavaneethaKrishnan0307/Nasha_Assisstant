#pragma once

#include "cJSON.h"
#include <stdint.h>
#include <string>
#include <vector>

namespace nasha::hub {

struct PhoneInfo {
    bool valid = false;
    int batteryPct = -1;
    bool charging = false;
    bool btConnected = false;
    std::string btName;
    std::string network;
    int64_t updatedMs = 0;
};

struct EnvInfo {
    bool valid = false;
    float tempC = 0.0f;
    int humidityPct = -1;
    float uvIndex = -1.0f;
    int aqi = -1;
    std::string sunrise;
    std::string sunset;
    std::string moonPhase;
    std::string city;
    int64_t updatedMs = 0;
};

struct PlannerItem {
    std::string title;
    std::string sub;
    bool done = false;
};

void init();

// Real ESP32-S3 internal silicon temperature sensor (no external hardware needed).
bool getChipTempC(float& outTempC);

// Live getters
const PhoneInfo& getPhoneInfo();
const EnvInfo& getEnvInfo();
std::vector<PlannerItem> getAlerts();
std::vector<PlannerItem> getMissedCalls();
std::vector<PlannerItem> getBirthdays();
std::vector<PlannerItem> getAnniversaries();
std::vector<PlannerItem> getNotes();
std::vector<PlannerItem> getTodos();
void clearAlerts();
void dismissAlertAt(size_t idx);
void clearMissedCalls();

// Relay control message handler for "phone_status", "env_sync", "planner_sync"
bool handleControlMessage(const char* type, const cJSON* doc);

}  // namespace nasha::hub
