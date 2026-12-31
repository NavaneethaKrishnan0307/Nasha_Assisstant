#pragma once

#include <stddef.h>
#include <stdint.h>
#include <functional>
#include <string>

namespace nasha::relay {

struct Callbacks {
    std::function<void(bool connected)> onConnectionChanged;
    std::function<void(const char* json, size_t len)> onControlMessage;
    std::function<void(const uint8_t* data, size_t len)> onBinaryFrame;
};

struct PairingResult {
    bool ok = false;
    std::string deviceId;
    std::string pairingCode;
    int64_t expiresAt = 0;
};

bool loadCredentialsFromNvs(std::string& outDeviceId, std::string& outDeviceToken);
bool saveCredentialsToNvs(const std::string& deviceId, const std::string& deviceToken);

PairingResult startPairing(const std::string& relayHost, const std::string& deviceId, const std::string& deviceName);

bool startWebSocket(
    const std::string& relayHost,
    const std::string& deviceId,
    const std::string& deviceToken,
    const Callbacks& callbacks
);

void stopWebSocket();
void onWifiStateChanged(bool up);
bool isConnected();
bool isTtsDownloading();
bool sendControlJson(const std::string& json);
bool sendBinaryFrame(const uint8_t* data, size_t len);
bool downloadTtsClip(const std::string& url, const std::string& sessionId, const std::string& codec = "");

}  // namespace nasha::relay
