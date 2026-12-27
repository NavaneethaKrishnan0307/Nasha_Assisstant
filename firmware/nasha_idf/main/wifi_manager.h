#pragma once

#include "esp_err.h"
#include <stdint.h>
#include <string>

namespace nasha::wifi {

esp_err_t start(const std::string& fallbackSsid, const std::string& fallbackPassword);
bool loadSavedCredentials(std::string& outSsid, std::string& outPassword);
bool saveCredentials(const std::string& ssid, const std::string& password);
bool clearCredentials();
bool provisionAndConnect(const std::string& ssid, const std::string& password);
void startSoftAp();

bool isConnected();
bool isSoftApActive();
bool waitForConnection(uint32_t timeoutMs);
std::string getIpAddress();
std::string getSsid();
int getRssi();
std::string scanNetworksJson();
std::string getStatusJson();

}  // namespace nasha::wifi
