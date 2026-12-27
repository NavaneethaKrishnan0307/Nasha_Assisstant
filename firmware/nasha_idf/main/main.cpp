#include "audio_input.h"
#include "audio_output.h"
#include "wake_word.h"
#include "nasha_config.h"
#include "cJSON.h"
#include "driver/gpio.h"
#include "protocol.h"
#include "relay_client.h"
#include "wifi_manager.h"
#include "sync_store.h"
#include "http_server.h"
#include "display_ili9341.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_system.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs_flash.h"
#include "sdkconfig.h"
#include <cstdio>
#include <cstring>
#include <string>

static const char* TAG = "nasha_main";

static std::string deriveDefaultDeviceId() {
    uint8_t mac[6] = {0};
    esp_read_mac(mac, ESP_MAC_WIFI_STA);
    char buf[40];
    snprintf(buf, sizeof(buf), "nasha-esp32-%02x%02x%02x%02x", mac[2], mac[3], mac[4], mac[5]);
    return std::string(buf);
}

static void audioPipelineTask(void*) {
    int16_t frame[320];
    while (true) {
        size_t got = 0;
        nasha::audio_in::FrameStats stats;
        if (nasha::audio_in::readFrame(frame, 320, got, stats) == ESP_OK && got > 0) {
            nasha::wake::processMicFrame(frame, got, stats);
        } else {
            vTaskDelay(pdMS_TO_TICKS(5));
        }
    }
}

static void touchInputTask(void*) {
    const gpio_num_t pins[3] = {NASHA_TOUCH_HAPPY, NASHA_TOUCH_ANGRY, NASHA_TOUCH_LOOK};
    for (int i = 0; i < 3; ++i) {
        gpio_config_t io = {};
        io.pin_bit_mask = (1ULL << pins[i]);
        io.mode = GPIO_MODE_INPUT;
        io.pull_down_en = GPIO_PULLDOWN_ENABLE;
        gpio_config(&io);
    }
    bool prev[3] = {false, false, false};
    while (true) {
        for (int i = 0; i < 3; ++i) {
            bool hi = gpio_get_level(pins[i]) == 1;
            if (hi && !prev[i]) {
                ESP_LOGI(TAG, "Touch pad GPIO %d triggered", pins[i]);
                if (i == 0) {
                    nasha::wake::triggerWake("touch_happy");
                } else if (i == 1) {
                    nasha::wake::cancelActiveSession("touch_angry");
                } else if (i == 2) {
                    auto pairRes = nasha::relay::startPairing(
                        CONFIG_NASHA_RELAY_HOST,
                        deriveDefaultDeviceId(),
                        CONFIG_NASHA_DEVICE_NAME
                    );
                    if (pairRes.ok) {
                        ESP_LOGI(TAG, ">>> NEW PAIRING CODE (TOUCH_LOOK): %s <<<", pairRes.pairingCode.c_str());
                    }
                }
            }
            prev[i] = hi;
        }
        vTaskDelay(pdMS_TO_TICKS(40));
    }
}

static std::string s_activeDeviceId;
static volatile bool s_peerOnline = false;

static void heartbeatTask(void*) {
    while (true) {
        if (nasha::relay::isConnected()) {
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("ping"));
            // Only send telemetry when Android app is online (prevents PEER_OFFLINE spam)
            if (s_peerOnline) {
                nasha::relay::sendControlJson(
                    nasha::sync::buildDeviceStatusJson(
                        s_activeDeviceId,
                        nasha::audio_out::isPlaying() ? "speaking" : "idle"
                    )
                );
            }
        }
        vTaskDelay(pdMS_TO_TICKS(15000));
    }
}

static void reminderTickTask(void*) {
    while (true) {
        std::string id, title, timeStr;
        if (nasha::sync::checkDueReminders(id, title, timeStr)) {
            ESP_LOGI(TAG, ">>> REMINDER DUE: %s (%s) <<<", title.c_str(), timeStr.c_str());
            nasha::display::showReminder(title.c_str(), timeStr.c_str());
            if (nasha::relay::isConnected() && s_peerOnline) {
                cJSON* root = cJSON_CreateObject();
                cJSON_AddStringToObject(root, "type", "reminder_fired");
                cJSON_AddStringToObject(root, "id", id.c_str());
                cJSON_AddStringToObject(root, "title", title.c_str());
                cJSON_AddStringToObject(root, "time", timeStr.c_str());
                char* printed = cJSON_PrintUnformatted(root);
                if (printed) {
                    nasha::relay::sendControlJson(printed);
                    cJSON_free(printed);
                }
                cJSON_Delete(root);
            }
        }
        vTaskDelay(pdMS_TO_TICKS(1000));
    }
}

extern "C" void app_main(void) {
    ESP_LOGI(TAG, "=== Nasha Remote Robot (ESP-IDF 5.x, Phase 4 WSS Client) ===");

    esp_err_t nvsErr = nvs_flash_init();
    if (nvsErr == ESP_ERR_NVS_NO_FREE_PAGES || nvsErr == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        nvsErr = nvs_flash_init();
    }
    ESP_ERROR_CHECK(nvsErr);

    ESP_ERROR_CHECK(nasha::audio_in::init());
    ESP_ERROR_CHECK(nasha::audio_out::init());
    ESP_ERROR_CHECK(nasha::wake::init());
    nasha::sync::init();
    nasha::display::init();
    nasha::display::setBotName(nasha::sync::getIdentity().botName.c_str());

    const std::string ssid      = CONFIG_NASHA_WIFI_SSID;
    const std::string password  = CONFIG_NASHA_WIFI_PASSWORD;
    const std::string relayHost = CONFIG_NASHA_RELAY_HOST;
    const std::string devName   = CONFIG_NASHA_DEVICE_NAME;

    if (nasha::wifi::start(ssid, password) != ESP_OK) {
        ESP_LOGW(TAG, "Starting SoftAP provisioning fallback...");
        nasha::wifi::startSoftAp();
        nasha::display::showWifiSetup("Nasha_Setup_AP", "192.168.4.1");
    }
    // Always start local HTTP provisioning & Animation Studio server (192.168.4.1 or LAN IP)
    nasha::http::startServer();

    if (!nasha::wifi::waitForConnection(25000)) {
        nasha::display::showWifiSetup("Nasha_Setup_AP", "192.168.4.1");
        ESP_LOGW(TAG, "Waiting for Wi-Fi connection (join Nasha_Setup_AP -> 192.168.4.1 to provision)...");
        while (!nasha::wifi::isConnected()) {
            vTaskDelay(pdMS_TO_TICKS(1000));
        }
    }
    nasha::sync::startSntp();
    nasha::display::setStatusInfo(true, false, false, nasha::wifi::getIpAddress().c_str());

    std::string deviceId = deriveDefaultDeviceId();
    s_activeDeviceId = deviceId;
    std::string deviceToken;
    // Always issue a fresh 6-char pairing code on boot (valid 5 min) so you can pair anytime
    // without needing to touch GPIO 3. Saves the device token securely to NVS.
    auto pairRes = nasha::relay::startPairing(relayHost, deviceId, devName);
    if (pairRes.ok) {
        ESP_LOGI(TAG, ">>> ENTER THIS 6-CHAR CODE IN APP (Nasha v1 Remote Relay): %s <<<", pairRes.pairingCode.c_str());
        nasha::display::showPairingCode(pairRes.pairingCode.c_str(), nasha::wifi::getIpAddress().c_str());
    }
    if (!nasha::relay::loadCredentialsFromNvs(deviceId, deviceToken)) {
        ESP_LOGE(TAG, "Could not load device credentials from NVS");
        return;
    }

    nasha::relay::Callbacks cbs;
    cbs.onConnectionChanged = [](bool connected) {
        if (!connected) s_peerOnline = false;
        nasha::display::setStatusInfo(nasha::wifi::isConnected(), connected, s_peerOnline, nasha::wifi::getIpAddress().c_str());
        ESP_LOGI(TAG, "Relay state -> %s", connected ? "CONNECTED" : "DISCONNECTED");
    };
    cbs.onControlMessage = [](const char* json, size_t len) {
        ESP_LOGI(TAG, "[RX CTRL] %.*s", static_cast<int>(len), json);
        cJSON* doc = cJSON_ParseWithLength(json, len);
        if (!doc) return;
        const cJSON* jType = cJSON_GetObjectItem(doc, "type");
        if (cJSON_IsString(jType)) {
            const char* t = jType->valuestring;
            if (std::strcmp(t, "ready") == 0) {
                bool po = cJSON_IsTrue(cJSON_GetObjectItem(doc, "peerOnline"));
                s_peerOnline = po;
                nasha::display::setStatusInfo(nasha::wifi::isConnected(), true, po, nasha::wifi::getIpAddress().c_str());
                if (po) {
                    nasha::display::showMode(nasha::display::Mode::IDLE);
                }
            } else if (std::strcmp(t, "disconnect") == 0) {
                const cJSON* jRole = cJSON_GetObjectItem(doc, "role");
                if (cJSON_IsString(jRole) && std::strcmp(jRole->valuestring, "app") == 0) {
                    s_peerOnline = false;
                    nasha::display::setStatusInfo(nasha::wifi::isConnected(), true, false, nasha::wifi::getIpAddress().c_str());
                }
            } else if (std::strcmp(t, "thinking") == 0) {
                nasha::display::showMode(nasha::display::Mode::THINKING);
            } else if (std::strcmp(t, "tts_start") == 0) {
                nasha::audio_out::startUtterance();
                nasha::display::showMode(nasha::display::Mode::SPEAKING);
            } else if (std::strcmp(t, "tts_end") == 0) {
                nasha::audio_out::endUtterance();
                nasha::display::showMode(nasha::display::Mode::IDLE);
            } else if (std::strcmp(t, "cancel") == 0) {
                const cJSON* jSid = cJSON_GetObjectItem(doc, "sessionId");
                const char* activeSid = nasha::wake::getActiveSessionId();
                // Ignore stale cancels from an older session so a new "Nasha" wake isn't killed!
                if (!cJSON_IsString(jSid) || activeSid[0] == '\0' || std::strcmp(jSid->valuestring, activeSid) == 0) {
                    nasha::wake::cancelActiveSession("cloud_cancel");
                    nasha::display::showMode(nasha::display::Mode::IDLE);
                } else {
                    ESP_LOGI(TAG, "Ignoring stale cancel for session=%s (active=%s)", jSid->valuestring, activeSid);
                }
            } else {
                std::string followUp;
                if (nasha::sync::handleControlMessage(t, doc, followUp)) {
                    if (std::strcmp(t, "identity_sync") == 0) {
                        nasha::display::setBotName(nasha::sync::getIdentity().botName.c_str());
                    } else if (std::strcmp(t, "notification_alert") == 0) {
                        const cJSON* jt = cJSON_GetObjectItem(doc, "title");
                        const cJSON* jb = cJSON_GetObjectItem(doc, "body");
                        nasha::display::showNotification(
                            cJSON_IsString(jt) ? jt->valuestring : "ALERT",
                            cJSON_IsString(jb) ? jb->valuestring : ""
                        );
                    } else if (std::strcmp(t, "media_control") == 0) {
                        const cJSON* jTrack = cJSON_GetObjectItem(doc, "track");
                        const cJSON* jArtist = cJSON_GetObjectItem(doc, "artist");
                        if (cJSON_IsString(jTrack) && jTrack->valuestring[0] != '\0') {
                            nasha::display::showNowPlaying(
                                jTrack->valuestring,
                                cJSON_IsString(jArtist) ? jArtist->valuestring : ""
                            );
                        }
                    }
                    if (followUp == "send_status") {
                        nasha::relay::sendControlJson(
                            nasha::sync::buildDeviceStatusJson(s_activeDeviceId, nasha::audio_out::isPlaying() ? "speaking" : "idle")
                        );
                    } else if (followUp == "wifi_status") {
                        std::string raw = nasha::wifi::getStatusJson();
                        cJSON* ws = cJSON_Parse(raw.c_str());
                        if (ws) {
                            cJSON_AddStringToObject(ws, "type", "wifi_status");
                            char* out = cJSON_PrintUnformatted(ws);
                            if (out) {
                                nasha::relay::sendControlJson(out);
                                cJSON_free(out);
                            }
                            cJSON_Delete(ws);
                        }
                    } else if (followUp == "reboot") {
                        vTaskDelay(pdMS_TO_TICKS(300));
                        esp_restart();
                    }
                }
            }
        }
        cJSON_Delete(doc);
    };
    cbs.onBinaryFrame = [](const uint8_t* data, size_t len) {
        nasha::audio_out::handleBinaryFrame(data, len);
    };

    nasha::relay::startWebSocket(relayHost, deviceId, deviceToken, cbs);
    xTaskCreatePinnedToCore(audioPipelineTask, "nasha_aud", 6144, nullptr, 4, nullptr, 1);
    xTaskCreatePinnedToCore(touchInputTask, "nasha_tch", 4096, nullptr, 2, nullptr, 0);
    xTaskCreatePinnedToCore(heartbeatTask, "nasha_hb", 4096, nullptr, 1, nullptr, 0);
    xTaskCreatePinnedToCore(reminderTickTask, "nasha_rem", 4096, nullptr, 2, nullptr, 0);
}
