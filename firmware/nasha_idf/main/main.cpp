#include "audio_input.h"
#include "audio_output.h"
#include "wake_word.h"
#include "nasha_config.h"
#include "cJSON.h"
#include "driver/gpio.h"
#include "driver/usb_serial_jtag.h"
#include "protocol.h"
#include "relay_client.h"
#include "wifi_manager.h"
#include "sync_store.h"
#include "http_server.h"
#include "udp_audio_receiver.h"
#include "lbra_audio_receiver.h"
#include "display_ili9341.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs_flash.h"
#include "sdkconfig.h"
#include <cctype>
#include <cmath>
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

static void handleSerialLine(const std::string& rawLine) {
    size_t start = rawLine.find_first_not_of(" \t\r\n");
    if (start == std::string::npos) return;
    size_t end = rawLine.find_last_not_of(" \t\r\n");
    std::string line = rawLine.substr(start, end - start + 1);
    std::string lower = line;
    for (char& ch : lower) ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));

    ESP_LOGI(TAG, "[CLI] > %s", line.c_str());

    if (lower == "help" || lower == "?") {
        ESP_LOGI(TAG, "=== Nasha Serial Test Commands ===");
        ESP_LOGI(TAG, "  <any sentence>  -> Send text turn to Android app (AI + tools + Spotify + Kokoro TTS)");
        ESP_LOGI(TAG, "  status          -> Wi-Fi, Relay, Peer, Heap, PSRAM, Volume, Reminders, Chats");
        ESP_LOGI(TAG, "  pair            -> Issue a fresh 6-char pairing code on TFT (Nasha Relay)");
        ESP_LOGI(TAG, "  audiopair       -> Issue a fresh 6-char code for Cloudflare Audio Relay (LBRA)");
        ESP_LOGI(TAG, "  sync            -> Request reminders + chat history sync from phone");
        ESP_LOGI(TAG, "  chime           -> Play speaker test chime on MAX98357A");
        ESP_LOGI(TAG, "  vol+ / vol-     -> Adjust volume +/-10%% (or + / -)");
        ESP_LOGI(TAG, "  mute / unmute   -> Toggle speaker mute");
        ESP_LOGI(TAG, "  stop / cancel   -> Cancel active reply / return to IDLE");
        ESP_LOGI(TAG, "  mic             -> Show mic noise floor & wake diagnostics");
        ESP_LOGI(TAG, "  disp idle|listen|think|speak|clear -> Preview TFT modes");
        return;
    }

    if (lower == "status") {
        auto u = nasha::udp_audio::getStats();
        ESP_LOGI(TAG, "Wi-Fi=%s IP=%s | Relay=%s Peer=%s | Vol=%.0f%% Mute=%d | Rem=%d Chats=%d | Heap=%u B PSRAM=%u B",
                 nasha::wifi::isConnected() ? "OK" : "DOWN",
                 nasha::wifi::getIpAddress().c_str(),
                 nasha::relay::isConnected() ? "OK" : "DOWN",
                 s_peerOnline ? "ONLINE" : "OFFLINE",
                 nasha::audio_out::getVolume() * 100.0f,
                 nasha::audio_out::isMuted() ? 1 : 0,
                 nasha::sync::getActiveReminderCount(),
                 nasha::sync::getChatCount(),
                 static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT)),
                 static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)));
        ESP_LOGI(TAG, "UDP:8888 running=%d rx_active=%d playing=%d rate=%lu rx=%lu drop=%lu underrun=%lu fill=%lu%%",
                 u.running ? 1 : 0, u.receiving ? 1 : 0, u.playing ? 1 : 0,
                 static_cast<unsigned long>(u.sampleRateHz),
                 static_cast<unsigned long>(u.packetsRx),
                 static_cast<unsigned long>(u.packetsDropped),
                 static_cast<unsigned long>(u.underruns),
                 static_cast<unsigned long>(u.bufferFillPct));
        auto l = nasha::lbra_audio::getStats();
        ESP_LOGI(TAG, "LBRA:Cloud id=%s code=%s paired=%d ws=%d rx_active=%d playing=%d rate=%lu rx=%lu drop=%lu underrun=%lu fill=%lu%%",
                 l.deviceId, l.pairingCode, l.paired ? 1 : 0, l.wsConnected ? 1 : 0,
                 l.receiving ? 1 : 0, l.playing ? 1 : 0,
                 static_cast<unsigned long>(l.sampleRateHz),
                 static_cast<unsigned long>(l.packetsRx),
                 static_cast<unsigned long>(l.packetsDropped),
                 static_cast<unsigned long>(l.underruns),
                 static_cast<unsigned long>(l.bufferFillPct));
        return;
    }

    if (lower == "audiopair") {
        nasha::lbra_audio::requestPairingCode(true);
        ESP_LOGI(TAG, "Requested fresh 6-char code from nasha-ai Cloudflare Audio Relay");
        return;
    }

    if (lower == "pair") {
        auto pairRes = nasha::relay::startPairing(CONFIG_NASHA_RELAY_HOST, deriveDefaultDeviceId(), CONFIG_NASHA_DEVICE_NAME);
        if (pairRes.ok) {
            ESP_LOGI(TAG, ">>> NEW PAIRING CODE: %s <<<", pairRes.pairingCode.c_str());
            nasha::display::showPairingCode(pairRes.pairingCode.c_str(), nasha::wifi::getIpAddress().c_str());
        } else {
            ESP_LOGW(TAG, "Pairing request failed");
        }
        return;
    }

    if (lower == "sync") {
        if (nasha::relay::isConnected()) {
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("reminders_request"));
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("chat_history_request"));
            ESP_LOGI(TAG, "Requested reminders + chat history sync");
        } else {
            ESP_LOGW(TAG, "Relay not connected");
        }
        return;
    }

    if (lower == "chime") {
        nasha::audio_out::playChime("LoveBot Chime");
        ESP_LOGI(TAG, "Played test chime");
        return;
    }

    if (lower == "vol+" || lower == "+") {
        float v = std::fmin(1.0f, nasha::audio_out::getVolume() + 0.1f);
        nasha::audio_out::setVolume(v);
        ESP_LOGI(TAG, "Volume -> %.0f%%", v * 100.0f);
        return;
    }

    if (lower == "vol-" || lower == "-") {
        float v = std::fmax(0.1f, nasha::audio_out::getVolume() - 0.1f);
        nasha::audio_out::setVolume(v);
        ESP_LOGI(TAG, "Volume -> %.0f%%", v * 100.0f);
        return;
    }

    if (lower == "mute") {
        nasha::audio_out::setMuted(true);
        ESP_LOGI(TAG, "Speaker MUTED");
        return;
    }

    if (lower == "unmute") {
        nasha::audio_out::setMuted(false);
        ESP_LOGI(TAG, "Speaker UNMUTED");
        return;
    }

    if (lower == "stop" || lower == "cancel") {
        nasha::wake::cancelActiveSession("serial_stop");
        nasha::audio_out::cancelAndClear();
        nasha::display::showMode(nasha::display::Mode::IDLE);
        if (nasha::relay::isConnected()) {
            nasha::relay::sendControlJson(nasha::protocol::buildControlJson("cancel"));
        }
        ESP_LOGI(TAG, "Stopped active session -> IDLE");
        return;
    }

    if (lower == "mic") {
        auto d = nasha::wake::getDiagnostics();
        auto c = nasha::wake::getConfig();
        ESP_LOGI(TAG, "Mic diag: noiseFloor=%.0f lastSpeech=%.0f lastRef=%.0f triggers=%lu echoSupp=%lu autoVad=%d",
                 d.noiseFloorRms, d.lastSpeechRms, d.lastRefRms,
                 static_cast<unsigned long>(d.triggerCount),
                 static_cast<unsigned long>(d.echoSuppressedCount),
                 c.autoTriggerOnVad ? 1 : 0);
        return;
    }

    if (lower.rfind("disp ", 0) == 0) {
        std::string m = lower.substr(5);
        if (m == "idle") nasha::display::showMode(nasha::display::Mode::IDLE);
        else if (m == "listen") nasha::display::showMode(nasha::display::Mode::LISTENING);
        else if (m == "think") nasha::display::showMode(nasha::display::Mode::THINKING);
        else if (m == "speak") nasha::display::showMode(nasha::display::Mode::SPEAKING);
        else if (m == "clear") nasha::display::clearFullScreen();
        else ESP_LOGW(TAG, "Unknown disp mode: %s", m.c_str());
        return;
    }

    // Any other non-empty text -> send directly as a transcript turn to the Android app over relay!
    if (!nasha::relay::isConnected()) {
        ESP_LOGW(TAG, "Relay not connected — cannot send text turn");
        return;
    }
    if (!s_peerOnline) {
        ESP_LOGW(TAG, "Android app is OFFLINE — open app -> Nasha v1 Remote Relay first");
        return;
    }
    char sid[32];
    snprintf(sid, sizeof(sid), "cli-%lld", static_cast<long long>(esp_timer_get_time() / 1000LL));
    cJSON* root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "type", "transcript");
    cJSON_AddStringToObject(root, "sessionId", sid);
    cJSON_AddStringToObject(root, "text", line.c_str());
    char* printed = cJSON_PrintUnformatted(root);
    if (printed) {
        bool ok = nasha::relay::sendControlJson(printed);
        cJSON_free(printed);
        if (ok) {
            nasha::display::showMode(nasha::display::Mode::THINKING);
            ESP_LOGI(TAG, "Sent text turn (%s) -> waiting for Android reply + Kokoro TTS", sid);
        } else {
            ESP_LOGW(TAG, "Failed to send text turn over relay");
        }
    }
    cJSON_Delete(root);
}

static void serialConsoleTask(void*) {
    std::string buf;
    buf.reserve(192);

    usb_serial_jtag_driver_config_t usbCfg = USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
    usbCfg.rx_buffer_size = 512;
    usbCfg.tx_buffer_size = 256;
    bool useUsbJtag = (usb_serial_jtag_driver_install(&usbCfg) == ESP_OK);

    ESP_LOGI(TAG, "Serial test console ready (%s)! Click inside idf_monitor, type 'help' or any sentence, and press Enter.",
             useUsbJtag ? "USB-Serial-JTAG" : "UART stdin");
    uint8_t ch = 0;
    while (true) {
        int got = 0;
        if (useUsbJtag) {
            got = usb_serial_jtag_read_bytes(&ch, 1, pdMS_TO_TICKS(50));
        } else {
            int c = std::getchar();
            if (c != EOF) {
                ch = static_cast<uint8_t>(c);
                got = 1;
            } else {
                vTaskDelay(pdMS_TO_TICKS(25));
            }
        }
        if (got <= 0) continue;

        if (ch == '\n' || ch == '\r') {
            if (!buf.empty()) {
                handleSerialLine(buf);
                buf.clear();
            }
        } else if (ch == 0x08 || ch == 0x7F) { // backspace / delete
            if (!buf.empty()) buf.pop_back();
        } else if (buf.size() < 240 && ch >= 32 && ch < 127) {
            buf.push_back(static_cast<char>(ch));
        }
    }
}

static void heartbeatTask(void*) {
    while (true) {
        // Built-in WS ping_interval_sec=20 handles keepalive safely inside the WS task.
        // Only push device_status telemetry when idle so we never contend for ws-client lock during TTS!
        if (nasha::relay::isConnected() && s_peerOnline &&
            !nasha::audio_out::isStreaming() && !nasha::audio_out::isPlaying()) {
            nasha::relay::sendControlJson(
                nasha::sync::buildDeviceStatusJson(s_activeDeviceId, "idle")
            );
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
    nasha::udp_audio::start(8888);
    nasha::lbra_audio::start();
    nasha::display::setStatusInfo(true, false, false, nasha::wifi::getIpAddress().c_str());

    std::string deviceId = deriveDefaultDeviceId();
    s_activeDeviceId = deviceId;
    std::string deviceToken;
    // Fast reconnect: reuse saved NVS credentials immediately (~3 s boot).
    // Only request a new pairing code on boot if no credentials exist yet
    // (press GPIO 3 or type 'pair' in serial monitor anytime to re-pair).
    if (!nasha::relay::loadCredentialsFromNvs(deviceId, deviceToken)) {
        auto pairRes = nasha::relay::startPairing(relayHost, deviceId, devName);
        if (pairRes.ok) {
            ESP_LOGI(TAG, ">>> ENTER THIS 6-CHAR CODE IN APP (Nasha v1 Remote Relay): %s <<<", pairRes.pairingCode.c_str());
            nasha::display::showPairingCode(pairRes.pairingCode.c_str(), nasha::wifi::getIpAddress().c_str());
        }
        if (!nasha::relay::loadCredentialsFromNvs(deviceId, deviceToken)) {
            ESP_LOGE(TAG, "Could not load device credentials from NVS");
            return;
        }
    } else {
        ESP_LOGI(TAG, "Loaded saved relay credentials from NVS (fast WSS reconnect; type 'pair' to re-pair)");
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
                        const cJSON* ja = cJSON_GetObjectItem(doc, "action");
                        const char* act = cJSON_IsString(ja) ? ja->valuestring : "";
                        const cJSON* jTrack = cJSON_GetObjectItem(doc, "track");
                        const cJSON* jArtist = cJSON_GetObjectItem(doc, "artist");
                        const char* trackStr = cJSON_IsString(jTrack) ? jTrack->valuestring : "";
                        const char* artistStr = cJSON_IsString(jArtist) ? jArtist->valuestring : "";
                        if (std::strcmp(act, "stop") == 0) {
                            nasha::display::showMode(nasha::display::Mode::IDLE);
                        } else if (std::strcmp(act, "pause") == 0) {
                            if (trackStr[0] != '\0') {
                                nasha::display::showNowPlaying(trackStr, "PAUSED");
                            } else {
                                nasha::display::showMode(nasha::display::Mode::IDLE);
                            }
                        } else if (std::strcmp(act, "duck") != 0 && trackStr[0] != '\0') {
                            nasha::display::showNowPlaying(trackStr, artistStr);
                        }
                    }
                    if (followUp == "send_status") {
                        if (!nasha::audio_out::isStreaming() && !nasha::audio_out::isPlaying()) {
                            nasha::relay::sendControlJson(
                                nasha::sync::buildDeviceStatusJson(s_activeDeviceId, "idle")
                            );
                        }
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
    xTaskCreatePinnedToCore(serialConsoleTask, "nasha_cli", 4096, nullptr, 1, nullptr, 0);
}
