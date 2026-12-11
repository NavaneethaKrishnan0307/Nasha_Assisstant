package com.lovebot.connect.audio

/**
 * ESP32-S3 audio receiver firmwares for MAX98357A I2S Amplifier + 8-ohm 1W speaker:
 *  - [CLOUDFLARE_RELAY_INO]: Cross-network Cloudflare Worker WSS + PSRAM jitter buffer (primary)
 *  - [ARDUINO_INO]: Optional Local Wi-Fi UDP (LBAU) receiver
 * Keep synchronized with firmware/.
 */
object Esp32AudioReceiverFirmware {

    val CLOUDFLARE_RELAY_INO: String = """
// =====================================================================
// LoveBot Connect - Cloudflare Internet Audio Receiver for ESP32-S3 N16R8
// Hardware:
//   - ESP32-S3 N16R8 (16MB Flash, 8MB OPI PSRAM)
//   - MAX98357A I2S Amplifier (BCLK=15, LRC=16, DOUT=7) + 8-Ohm 1W Speaker
//   - 3.5-inch ST7789 TFT (CS=10, DC=4, RST=5, MOSI=11, SCLK=12, BL=6)
// Transport:
//   - Any Internet Wi-Fi STA -> HTTPS + WSS (TLS verified with ISRG Root X1)
//   - Cloudflare Worker + Durable Object Relay -> Binary LBRA 48kHz PCM16 Mono
//   - Pure Internet Wi-Fi Transport (Zero same-LAN requirement)
// =====================================================================

#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <Preferences.h>
#include <WebSocketsClient.h>
#include <driver/i2s.h>
#include <esp_system.h>
#include <esp_mac.h>

#define ENABLE_ST7789_TFT 1
#if ENABLE_ST7789_TFT
#include <SPI.h>
#include <Adafruit_GFX.h>
#include <Adafruit_ST7789.h>
#endif

const char* WIFI_SSID     = "YOUR_WIFI_SSID";
const char* WIFI_PASSWORD = "YOUR_WIFI_PASSWORD";
const char* RELAY_HOST    = "nasha-ai.navaneethakrishnan0307.workers.dev";
const uint16_t RELAY_PORT = 443;
const char* DEVICE_NAME   = "LoveBot ESP32-S3";

#define TFT_CS_PIN      10
#define TFT_DC_PIN      4
#define TFT_RST_PIN     5
#define TFT_MOSI_PIN    11
#define TFT_SCLK_PIN    12
#define TFT_BL_PIN      6

#define I2S_PORT        I2S_NUM_0
#define I2S_BCLK_PIN    15
#define I2S_LRC_PIN     16
#define I2S_DOUT_PIN    7

#define LBRA_HEADER_SIZE   24
#define LBRA_TYPE_AUDIO    1
#define LBRA_TYPE_SILENCE  2
#define LBRA_TYPE_SYNC     3
#define LBRA_TYPE_STOP     4

// 96 KB PSRAM jitter buffer (~1000 ms) with 350 ms pre-buffer @ 48kHz 16-bit mono
#define RING_BUF_CAPACITY  98304
#define PREBUFFER_BYTES    33600
#define STREAM_STALL_MS    4500

static const char* CLOUDFLARE_ROOT_CA =
"-----BEGIN CERTIFICATE-----\n"
"MIIFazCCA1OgAwIBAgIRAIIQz7DSQONZRGPgu2OCiwAwDQYJKoZIhvcNAQELBQAw\n"
"TzELMAkGA1UEBhMCVVMxKTAnBgNVBAoTIEludGVybmV0IFNlY3VyaXR5IFJlc2Vh\n"
"cmNoIEdyb3VwMRUwEwYDVQQDEwxJU1JHIFJvb3QgWDEwHhcNMTUwNjA0MTEwNDM4\n"
"WhcNMzUwNjA0MTEwNDM4WjBPMQswCQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJu\n"
"ZXQgU2VjdXJpdHkgUmVzZWFyY2ggR3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBY\n"
"MTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAK3oJHP0FDfzm54rVygc\n"
"h77ct984kIxuPOZXoHj3dcKi/vVqbvYATyjb3miGbESTtrFj/RQSa78f0uoxmyF+\n"
"0TM8ukj13Xnfs7j/EvEhmkvBioZxaUpmZmyPfjxwv60pIgbz5MDmgK7iS4+3mX6U\n"
"A5/TR5d8mUgjU+g4rk8Kb4Mu0UlXjIB0ttov0DiNewNwIRt18jA8+o+u3dpjq+sW\n"
"T8KOEUt+zwvo/7V3LvSye0rgTBIlDHCNAymg4VMk7BPZ7hm/ELNKjD+Jo2FR3qyH\n"
"B5T0Y3HsLuJvW5iB4YlcNHlsdu87kGJ55tukmi8mxdAQ4Q7e2RCOFvu396j3x+UC\n"
"B5iPNgiV5+I3lg02dZ77DnKxHZu8A/lJBdiB3QW0KtZB6awBdpUKD9jf1b0SHzUv\n"
"KBds0pjBqAlkd25HN7rOrFleaJ1/ctaJxQZBKT5ZPt0m9STJEadao0xAH0ahmbWn\n"
"OlFuhjuefXKnEgV4We0+UXgVCwOPjdAvBbI+e0ocS3MFEvzG6uBQE3xDk3SzynTn\n"
"jh8BCNAw1FtxNrQHusEwMFxIt4I7mKZ9YIqioymCzLq9gwQbooMDQaHWBfEbwrbw\n"
"qHyGO0aoSCqI3Haadr8faqU9GY/rOPNk3sgrDQoo//fb4hVC1CLQJ13hef4Y53CI\n"
"rU7m2Ys6xt0nUW7/vGT1M0NPAgMBAAGjQjBAMA4GA1UdDwEB/wQEAwIBBjAPBgNV\n"
"HRMBAf8EBTADAQH/MB0GA1UdDgQWBBR5tFnme7bl5AFzgAiIyBpY9umbbjANBgkq\n"
"hkiG9w0BAQsFAAOCAgEAVR9YqbyyqFDQDLHYGmkgJykIrGF1XIpu+ILlaS/V9lZL\n"
"ubhzEFnTIZd+50xx+7LSYK05qAvqFyFWhfFQDlnrzuBZ6brJFe+GnY+EgPbk6ZGQ\n"
"3BebYhtF8GaV0nxvwuo77x/Py9auJ/GpsMiu/X1+mvoiBOv/2X/qkSsisRcOj/KK\n"
"NFtY2PwByVS5uCbMiogziUwthDyC3+6WVwW6LLv3xLfHTjuCvjHIInNzktHCgKQ5\n"
"ORAzI4JMPJ+GslWYHb4phowim57iaztXOoJwTdwJx4nLCgdNbOhdjsnvzqvHu7Ur\n"
"TkXWStAmzOVyyghqpZXjFaH3pO3JLF+l+/+sKAIuvtd7u+Nxe5AW0wdeRlN8NwdC\n"
"jNPElpzVmbUq4JUagEiuTDkHzsxHpFKVK7q4+63SM1N95R1NbdWhscdCb+ZAJzVc\n"
"oyi3B43njTOQ5yOf+1CceWxG1bQVs5ZufpsMljq4Ui0/1lvh+wjChP4kqKOJ2qxq\n"
"4RgqsahDYVvTH9w7jXbyLeiNdd8XM2w9U/t7y0Ff/9yi0GE44Za4rF2LN9d11TPA\n"
"mRGunUHBcnWEvgJBQl9nJEiU0Zsnvgc/ubhPgXRR4Xq37Z0j4r7g1SgEEzwxA57d\n"
"emyPxgcYxn/eR44/KJ4EBs+lVDR3veyJm+kXQ99b21/+jh5Xos1AnX5iItreGCc=\n"
"-----END CERTIFICATE-----\n";

// See firmware/LoveBot_Cloudflare_Audio_Receiver/LoveBot_Cloudflare_Audio_Receiver.ino for full sketch
Preferences prefs;
WebSocketsClient webSocket;

#if ENABLE_ST7789_TFT
SPIClass tftSpi(HSPI);
Adafruit_ST7789 tft = Adafruit_ST7789(&tftSpi, TFT_CS_PIN, TFT_DC_PIN, TFT_RST_PIN);
#endif

static String deviceId = "";
static String deviceToken = "";
static String pairingCode = "------";
static bool isDevicePaired = false;
static String activeSessionId = "";
static String activeWsTicket = "";
static bool wsConnected = false;

static uint8_t* ringBuf = nullptr;
static volatile uint32_t ringHead = 0, ringTail = 0, ringCount = 0;
static portMUX_TYPE ringMux = portMUX_INITIALIZER_UNLOCKED;

static volatile bool i2sInstalled = false, streamActive = false, isReceiving = false, isPlaying = false, prebuffering = true;
static volatile uint32_t currentSampleRate = 48000, lastSeq = 0, packetsRx = 0, packetsDropped = 0, underrunCount = 0, lastPacketMs = 0;
static volatile uint8_t currentChannels = 1;
static volatile bool hasLastSeq = false;
static String lastError = "", statusLine = "Booting...";
static unsigned long lastSessionPollMs = 0, lastTelemetryMs = 0, lastTftRefreshMs = 0, lastWifiRetryMs = 0;
static bool timeSynced = false;

static String generateRandomHex(size_t numBytes) {
    String out; out.reserve(numBytes * 2);
    for (size_t i = 0; i < numBytes; i++) { char b[3]; snprintf(b, sizeof(b), "%02x", (uint8_t)(esp_random() & 0xFF)); out += b; }
    return out;
}

static void loadOrCreateDeviceCredentials() {
    uint8_t mac[6] = {0}; esp_efuse_mac_get_default(mac);
    char macStr[13]; snprintf(macStr, sizeof(macStr), "%02x%02x%02x%02x%02x%02x", mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);
    prefs.begin("lovebot_relay", false);
    deviceId = prefs.getString("device_id", "");
    if (deviceId.length() < 8) { deviceId = String("lovebot-s3-") + macStr; prefs.putString("device_id", deviceId); }
    deviceToken = prefs.getString("device_token", "");
    if (deviceToken.length() < 24) { deviceToken = generateRandomHex(24); prefs.putString("device_token", deviceToken); }
    prefs.end();
}

static void clearRingBuffer() {
    portENTER_CRITICAL(&ringMux); ringHead = 0; ringTail = 0; ringCount = 0; prebuffering = true; portEXIT_CRITICAL(&ringMux);
}

static void pushRingBytes(const uint8_t* src, size_t len) {
    portENTER_CRITICAL(&ringMux);
    size_t freeSpace = RING_BUF_CAPACITY - ringCount;
    if (len > freeSpace) { size_t ov = min((size_t)(len - freeSpace), (size_t)ringCount); ringTail = (ringTail + ov) % RING_BUF_CAPACITY; ringCount -= ov; packetsDropped++; }
    size_t toWrite = min(len, (size_t)(RING_BUF_CAPACITY - ringCount));
    for (size_t i = 0; i < toWrite; i++) { ringBuf[ringHead] = src[i]; ringHead = (ringHead + 1) % RING_BUF_CAPACITY; }
    ringCount += toWrite;
    portEXIT_CRITICAL(&ringMux);
}

static size_t popRingBytes(uint8_t* dst, size_t len) {
    portENTER_CRITICAL(&ringMux);
    if (ringCount == 0) { portEXIT_CRITICAL(&ringMux); return 0; }
    size_t toRead = min(len, (size_t)ringCount);
    for (size_t i = 0; i < toRead; i++) { dst[i] = ringBuf[ringTail]; ringTail = (ringTail + 1) % RING_BUF_CAPACITY; }
    ringCount -= toRead;
    portEXIT_CRITICAL(&ringMux);
    return toRead;
}

static bool initOrReconfigureI2s(uint32_t sampleRateHz) {
    if (sampleRateHz < 8000 || sampleRateHz > 48000) sampleRateHz = 48000;
    if (i2sInstalled) {
        i2s_zero_dma_buffer(I2S_PORT);
        if (currentSampleRate != sampleRateHz) { i2s_set_sample_rates(I2S_PORT, sampleRateHz); currentSampleRate = sampleRateHz; }
        return true;
    }
    i2s_config_t cfg = { .mode = (i2s_mode_t)(I2S_MODE_MASTER | I2S_MODE_TX), .sample_rate = sampleRateHz, .bits_per_sample = I2S_BITS_PER_SAMPLE_16BIT, .channel_format = I2S_CHANNEL_FMT_RIGHT_LEFT, .communication_format = I2S_COMM_FORMAT_STAND_I2S, .intr_alloc_flags = ESP_INTR_FLAG_LEVEL1, .dma_buf_count = 10, .dma_buf_len = 256, .use_apll = false, .tx_desc_auto_clear = true, .fixed_mclk = 0 };
    i2s_pin_config_t pins = { .bck_io_num = I2S_BCLK_PIN, .ws_io_num = I2S_LRC_PIN, .data_out_num = I2S_DOUT_PIN, .data_in_num = I2S_PIN_NO_CHANGE };
    if (i2s_driver_install(I2S_PORT, &cfg, 0, NULL) != ESP_OK) return false;
    if (i2s_set_pin(I2S_PORT, &pins) != ESP_OK) { i2s_driver_uninstall(I2S_PORT); return false; }
    i2s_zero_dma_buffer(I2S_PORT); currentSampleRate = sampleRateHz; i2sInstalled = true; return true;
}

static void stopAudioPlayback() { streamActive = false; isReceiving = false; isPlaying = false; hasLastSeq = false; clearRingBuffer(); if (i2sInstalled) i2s_zero_dma_buffer(I2S_PORT); }

void audioPlaybackTask(void* param) {
    uint8_t chunk[960];
    int16_t stereoOut[512];
    while (true) {
        if (!streamActive || !i2sInstalled) { isPlaying = false; vTaskDelay(pdMS_TO_TICKS(10)); continue; }
        if (isReceiving && (millis() - lastPacketMs > STREAM_STALL_MS)) { isReceiving = false; isPlaying = false; clearRingBuffer(); i2s_zero_dma_buffer(I2S_PORT); vTaskDelay(pdMS_TO_TICKS(10)); continue; }
        portENTER_CRITICAL(&ringMux);
        if (prebuffering && ringCount >= PREBUFFER_BYTES) prebuffering = false;
        bool isPre = prebuffering;
        portEXIT_CRITICAL(&ringMux);
        if (isPre) { isPlaying = false; vTaskDelay(pdMS_TO_TICKS(5)); continue; }
        size_t readLen = popRingBytes(chunk, sizeof(chunk));
        if (readLen >= 2) {
            isPlaying = true;
            const int16_t* src = (const int16_t*)chunk;
            size_t samples = readLen / 2, idx = 0;
            while (idx < samples) {
                size_t b = min((size_t)256, samples - idx);
                for (size_t i = 0; i < b; i++) { stereoOut[i * 2] = src[idx + i]; stereoOut[i * 2 + 1] = src[idx + i]; }
                size_t wr = 0; i2s_write(I2S_PORT, stereoOut, b * 4, &wr, pdMS_TO_TICKS(50)); idx += b;
            }
        } else {
            if (isPlaying) underrunCount++;
            isPlaying = false; i2s_zero_dma_buffer(I2S_PORT);
            portENTER_CRITICAL(&ringMux); prebuffering = true; portEXIT_CRITICAL(&ringMux);
            vTaskDelay(pdMS_TO_TICKS(5));
        }
    }
}

static String jsonGetString(const String& j, const char* k) { String p = String("\"") + k + "\":\""; int i = j.indexOf(p); if (i < 0) return ""; i += p.length(); int e = j.indexOf('"', i); return e < 0 ? "" : j.substring(i, e); }
static bool jsonGetBool(const String& j, const char* k, bool fb = false) { String p = String("\"") + k + "\":"; int i = j.indexOf(p); if (i < 0) return fb; i += p.length(); while (i < (int)j.length() && j[i] == ' ') i++; return j.startsWith("true", i) ? true : (j.startsWith("false", i) ? false : fb); }
static uint32_t jsonGetUint(const String& j, const char* k, uint32_t fb = 0) { String p = String("\"") + k + "\":"; int i = j.indexOf(p); if (i < 0) return fb; i += p.length(); long v = j.substring(i).toInt(); return v > 0 ? (uint32_t)v : fb; }

static bool registerForPairingCode() {
    if (WiFi.status() != WL_CONNECTED) return false;
    WiFiClientSecure client; client.setCACert(CLOUDFLARE_ROOT_CA);
    HTTPClient https; if (!https.begin(client, String("https://") + RELAY_HOST + "/audio/pair")) return false;
    https.addHeader("Content-Type", "application/json"); https.addHeader("Authorization", String("Bearer ") + deviceToken);
    int code = https.POST(String("{\"deviceId\":\"") + deviceId + "\",\"deviceName\":\"" + DEVICE_NAME + "\"}");
    String resp = code > 0 ? https.getString() : ""; https.end();
    if (code == 200 && jsonGetBool(resp, "ok", false)) { String pc = jsonGetString(resp, "pairingCode"); if (pc.length() == 6) pairingCode = pc; isDevicePaired = jsonGetBool(resp, "paired", false); Serial.printf("[LoveBot] Pair Code: %s\n", pairingCode.c_str()); return true; }
    return false;
}

static void onWebSocketEvent(WStype_t type, uint8_t* payload, size_t length) {
    if (type == WStype_DISCONNECTED) { wsConnected = false; stopAudioPlayback(); }
    else if (type == WStype_CONNECTED) { wsConnected = true; lastError = ""; }
    else if (type == WStype_TEXT) { String msg((const char*)payload, length); String mt = jsonGetString(msg, "type"); if (mt == "format_negotiation") { initOrReconfigureI2s(jsonGetUint(msg, "sampleRate", 48000)); streamActive = true; } else if (mt == "stop" || mt == "quota_exceeded") { stopAudioPlayback(); } }
    else if (type == WStype_BIN && length >= LBRA_HEADER_SIZE && memcmp(payload, "LBRA", 4) == 0) {
        uint8_t pt = payload[5]; uint32_t seq = 0, sr = 0; uint16_t plen = 0;
        memcpy(&seq, payload + 8, 4); memcpy(&sr, payload + 12, 4); memcpy(&plen, payload + 20, 2);
        if (payload[4] == 1 && (size_t)(LBRA_HEADER_SIZE + plen) <= length) {
            if (pt == LBRA_TYPE_STOP) { stopAudioPlayback(); return; }
            if (pt == LBRA_TYPE_SYNC) { clearRingBuffer(); hasLastSeq = false; }
            if (hasLastSeq && seq < lastSeq && (lastSeq - seq) < 500) { packetsDropped++; return; }
            if (hasLastSeq && seq > lastSeq + 1) packetsDropped += (seq - lastSeq - 1);
            lastSeq = seq; hasLastSeq = true;
            if (sr != currentSampleRate) initOrReconfigureI2s(sr);
            streamActive = true; isReceiving = true; lastPacketMs = millis(); packetsRx++;
            if (plen > 0) pushRingBytes(payload + LBRA_HEADER_SIZE, plen);
        }
    }
}

static void pollJoinSession() {
    if (WiFi.status() != WL_CONNECTED || wsConnected) return;
    WiFiClientSecure client; client.setCACert(CLOUDFLARE_ROOT_CA);
    HTTPClient https; if (!https.begin(client, String("https://") + RELAY_HOST + "/audio/session/join")) return;
    https.addHeader("Content-Type", "application/json"); https.addHeader("Authorization", String("Bearer ") + deviceToken);
    int code = https.POST(String("{\"deviceId\":\"") + deviceId + "\"}");
    String resp = code > 0 ? https.getString() : ""; https.end();
    if (code == 200 && jsonGetBool(resp, "hasActiveSession", false)) {
        activeSessionId = jsonGetString(resp, "sessionId"); activeWsTicket = jsonGetString(resp, "wsTicket");
        if (activeSessionId.length() > 0 && activeWsTicket.length() > 0) {
            initOrReconfigureI2s(jsonGetUint(resp, "sampleRate", 48000));
            String headers = String("Authorization: Bearer ") + activeWsTicket + "\r\nX-Audio-Session-Id: " + activeSessionId;
            webSocket.setExtraHeaders(headers.c_str());
            webSocket.beginSslWithCA(RELAY_HOST, RELAY_PORT, "/audio/connect", CLOUDFLARE_ROOT_CA, "");
            webSocket.onEvent(onWebSocketEvent); webSocket.setReconnectInterval(3000);
        }
    }
}

void setup() {
    Serial.begin(115200); loadOrCreateDeviceCredentials();
    ringBuf = psramFound() ? (uint8_t*)ps_malloc(RING_BUF_CAPACITY) : (uint8_t*)malloc(RING_BUF_CAPACITY);
    initOrReconfigureI2s(48000);
    WiFi.mode(WIFI_STA); WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
    xTaskCreatePinnedToCore(audioPlaybackTask, "LoveBotCloudI2S", 4096, NULL, 3, NULL, 1);
}

void loop() {
    if (WiFi.status() == WL_CONNECTED && !timeSynced) { configTime(0, 0, "pool.ntp.org", "time.cloudflare.com"); timeSynced = true; registerForPairingCode(); }
    if (wsConnected || activeWsTicket.length() > 0) webSocket.loop();
    if (!wsConnected && WiFi.status() == WL_CONNECTED && millis() - lastSessionPollMs >= 3000) { lastSessionPollMs = millis(); if (pairingCode == "------") registerForPairingCode(); else pollJoinSession(); }
    if (wsConnected && millis() - lastTelemetryMs >= 1200) {
        lastTelemetryMs = millis();
        uint32_t pct = (ringCount * 100UL) / RING_BUF_CAPACITY;
        String j = String("{\"type\":\"receiver_telemetry\",\"receiving\":") + (isReceiving ? "true" : "false") + ",\"playing\":" + (isPlaying ? "true" : "false") + ",\"bufferFillPct\":" + pct + ",\"underruns\":" + underrunCount + ",\"packetsRx\":" + packetsRx + ",\"packetsDropped\":" + packetsDropped + ",\"sampleRate\":" + currentSampleRate + "}";
        webSocket.sendTXT(j);
    }
}
""".trimIndent()

    val ARDUINO_INO: String = """
// =====================================================================
// LoveBot Connect - Universal Wi-Fi Audio Receiver for ESP32-S3
// Hardware: ESP32-S3 + MAX98357A I2S Class-D Amplifier + 8-Ohm 1W Speaker
// Transport: Wi-Fi UDP (LBAU PCM Packets) + HTTP Control (/audio/stream/*)
// Also supports Voice Assistant TTS playback (/audio/play, /audio/stop)
// =====================================================================

#include <WiFi.h>
#include <WiFiUdp.h>
#include <WebServer.h>
#include <driver/i2s.h>

// -------- Wi-Fi Configuration --------
// Leave STA_SSID empty to run in SoftAP mode (192.168.4.1)
const char* STA_SSID     = "";
const char* STA_PASSWORD = "";
const char* AP_SSID      = "LoveBot_Studio_AP";
const char* AP_PASSWORD  = "lovebot123";

// -------- MAX98357A I2S Pinout (ESP32-S3) --------
// Chosen to avoid conflicts with ST7789 SPI (4..6, 10..12) and SSD1306 I2C (8, 9)
#define I2S_PORT        I2S_NUM_0
#define I2S_BCLK_PIN    15
#define I2S_LRC_PIN     16
#define I2S_DOUT_PIN    7
#define AUDIO_UDP_PORT  8888

// -------- Protocol Constants --------
#define LBAU_HEADER_SIZE   28
#define LBAU_FLAG_SILENT   0x00
#define LBAU_FLAG_AUDIO    0x01
#define LBAU_FLAG_SYNC     0x02

// Jitter Ring Buffer (~24 KB -> ~500 ms @ 24 kHz 16-bit mono)
#define RING_BUF_CAPACITY  24576
#define PREBUFFER_BYTES    2880   // ~60 ms pre-buffer @ 24 kHz 16-bit mono
#define STREAM_TIMEOUT_MS  4000

WebServer server(80);
WiFiUDP audioUdp;

static uint8_t* ringBuf = nullptr;
static volatile uint32_t ringHead = 0;
static volatile uint32_t ringTail = 0;
static volatile uint32_t ringCount = 0;
static portMUX_TYPE ringMux = portMUX_INITIALIZER_UNLOCKED;

static volatile bool i2sInstalled = false;
static volatile bool streamSessionActive = false;
static volatile bool isReceiving = false;
static volatile bool isPlaying = false;
static volatile bool prebuffering = true;

static volatile uint32_t currentSampleRate = 24000;
static volatile uint8_t  currentChannels = 1;
static volatile uint32_t lastSeq = 0;
static volatile bool     hasLastSeq = false;
static volatile uint32_t packetsRx = 0;
static volatile uint32_t packetsDropped = 0;
static volatile uint32_t underrunCount = 0;
static volatile uint32_t lastPacketMs = 0;
static String lastError = "";

// Standard IEEE CRC32 over header[0..23] + payload[0..payloadLen-1]
static uint32_t calcPacketCrc32(const uint8_t* pkt, uint16_t payloadLen) {
    uint32_t crc = 0xFFFFFFFFUL;
    for (size_t i = 0; i < 24; i++) {
        crc ^= pkt[i];
        for (int b = 0; b < 8; b++) {
            crc = (crc >> 1) ^ (0xEDB88320UL & (-(int32_t)(crc & 1)));
        }
    }
    for (uint16_t i = 0; i < payloadLen; i++) {
        crc ^= pkt[LBAU_HEADER_SIZE + i];
        for (int b = 0; b < 8; b++) {
            crc = (crc >> 1) ^ (0xEDB88320UL & (-(int32_t)(crc & 1)));
        }
    }
    return ~crc;
}

static void clearRingBuffer() {
    portENTER_CRITICAL(&ringMux);
    ringHead = 0;
    ringTail = 0;
    ringCount = 0;
    prebuffering = true;
    portEXIT_CRITICAL(&ringMux);
}

static size_t pushRingBytes(const uint8_t* src, size_t len) {
    portENTER_CRITICAL(&ringMux);
    size_t freeSpace = RING_BUF_CAPACITY - ringCount;
    if (len > freeSpace) {
        // Drop oldest frames to stay real-time instead of accumulating latency
        size_t overflow = len - freeSpace;
        if (overflow > ringCount) overflow = ringCount;
        ringTail = (ringTail + overflow) % RING_BUF_CAPACITY;
        ringCount -= overflow;
        packetsDropped++;
    }
    size_t toWrite = min(len, (size_t)(RING_BUF_CAPACITY - ringCount));
    for (size_t i = 0; i < toWrite; i++) {
        ringBuf[ringHead] = src[i];
        ringHead = (ringHead + 1) % RING_BUF_CAPACITY;
    }
    ringCount += toWrite;
    portEXIT_CRITICAL(&ringMux);
    return toWrite;
}

static size_t popRingBytes(uint8_t* dst, size_t len) {
    portENTER_CRITICAL(&ringMux);
    if (ringCount == 0) {
        portEXIT_CRITICAL(&ringMux);
        return 0;
    }
    size_t toRead = min(len, (size_t)ringCount);
    for (size_t i = 0; i < toRead; i++) {
        dst[i] = ringBuf[ringTail];
        ringTail = (ringTail + 1) % RING_BUF_CAPACITY;
    }
    ringCount -= toRead;
    portEXIT_CRITICAL(&ringMux);
    return toRead;
}

static bool initOrReconfigureI2s(uint32_t sampleRateHz) {
    if (sampleRateHz < 8000 || sampleRateHz > 48000) {
        sampleRateHz = 24000;
    }
    if (i2sInstalled) {
        i2s_zero_dma_buffer(I2S_PORT);
        if (currentSampleRate != sampleRateHz) {
            i2s_set_sample_rates(I2S_PORT, sampleRateHz);
            currentSampleRate = sampleRateHz;
        }
        return true;
    }

    i2s_config_t cfg = {
        .mode = (i2s_mode_t)(I2S_MODE_MASTER | I2S_MODE_TX),
        .sample_rate = sampleRateHz,
        .bits_per_sample = I2S_BITS_PER_SAMPLE_16BIT,
        .channel_format = I2S_CHANNEL_FMT_RIGHT_LEFT,
        .communication_format = I2S_COMM_FORMAT_STAND_I2S,
        .intr_alloc_flags = ESP_INTR_FLAG_LEVEL1,
        .dma_buf_count = 8,
        .dma_buf_len = 256,
        .use_apll = false,
        .tx_desc_auto_clear = true,
        .fixed_mclk = 0
    };

    i2s_pin_config_t pins = {
        .bck_io_num = I2S_BCLK_PIN,
        .ws_io_num = I2S_LRC_PIN,
        .data_out_num = I2S_DOUT_PIN,
        .data_in_num = I2S_PIN_NO_CHANGE
    };

    if (i2s_driver_install(I2S_PORT, &cfg, 0, NULL) != ESP_OK) {
        lastError = "i2s_driver_install failed";
        return false;
    }
    if (i2s_set_pin(I2S_PORT, &pins) != ESP_OK) {
        i2s_driver_uninstall(I2S_PORT);
        lastError = "i2s_set_pin failed";
        return false;
    }
    i2s_zero_dma_buffer(I2S_PORT);
    currentSampleRate = sampleRateHz;
    i2sInstalled = true;
    lastError = "";
    return true;
}

static void stopAudioPlayback() {
    streamSessionActive = false;
    isReceiving = false;
    isPlaying = false;
    hasLastSeq = false;
    clearRingBuffer();
    if (i2sInstalled) {
        i2s_zero_dma_buffer(I2S_PORT);
    }
}

// Converts 16-bit mono PCM bytes to stereo L+R frames for MAX98357A I2S DAC
static void writePcmToMax98357A(const uint8_t* pcmBytes, size_t byteLen, uint8_t channels) {
    if (!i2sInstalled || byteLen < 2) return;
    static int16_t stereoOut[512]; // 256 stereo frames max per write
    const int16_t* src = (const int16_t*)pcmBytes;

    if (channels == 2) {
        size_t written = 0;
        i2s_write(I2S_PORT, pcmBytes, byteLen, &written, pdMS_TO_TICKS(50));
        return;
    }

    size_t monoSamples = byteLen / 2;
    size_t idx = 0;
    while (idx < monoSamples) {
        size_t batch = min((size_t)256, monoSamples - idx);
        for (size_t i = 0; i < batch; i++) {
            int16_t s = src[idx + i];
            stereoOut[i * 2] = s;
            stereoOut[i * 2 + 1] = s;
        }
        size_t written = 0;
        i2s_write(I2S_PORT, stereoOut, batch * 4, &written, pdMS_TO_TICKS(50));
        idx += batch;
    }
}

// Dedicated FreeRTOS I2S playback & underrun recovery task on Core 1
void audioPlaybackTask(void* param) {
    uint8_t chunk[480]; // 10ms @ 24kHz mono
    while (true) {
        if (!streamSessionActive || !i2sInstalled) {
            isPlaying = false;
            vTaskDelay(pdMS_TO_TICKS(10));
            continue;
        }

        if (millis() - lastPacketMs > STREAM_TIMEOUT_MS && isReceiving) {
            // Connection dropped or paused: silence speaker cleanly
            isReceiving = false;
            isPlaying = false;
            clearRingBuffer();
            i2s_zero_dma_buffer(I2S_PORT);
            vTaskDelay(pdMS_TO_TICKS(10));
            continue;
        }

        uint32_t avail;
        portENTER_CRITICAL(&ringMux);
        avail = ringCount;
        bool isPrebuf = prebuffering;
        if (isPrebuf && avail >= PREBUFFER_BYTES) {
            prebuffering = false;
            isPrebuf = false;
        }
        portEXIT_CRITICAL(&ringMux);

        if (isPrebuf) {
            isPlaying = false;
            vTaskDelay(pdMS_TO_TICKS(5));
            continue;
        }

        size_t readLen = popRingBytes(chunk, sizeof(chunk));
        if (readLen >= 2) {
            isPlaying = true;
            writePcmToMax98357A(chunk, readLen, currentChannels);
        } else {
            // Buffer underrun recovery: zero DMA & re-prime pre-buffer
            if (isPlaying) {
                underrunCount++;
            }
            isPlaying = false;
            i2s_zero_dma_buffer(I2S_PORT);
            portENTER_CRITICAL(&ringMux);
            prebuffering = true;
            portEXIT_CRITICAL(&ringMux);
            vTaskDelay(pdMS_TO_TICKS(5));
        }
    }
}

static void pollUdpPackets() {
    static uint8_t pktBuf[1500];
    int pktSize = audioUdp.parsePacket();
    while (pktSize > 0) {
        int len = audioUdp.read(pktBuf, sizeof(pktBuf));
        if (len >= LBAU_HEADER_SIZE && memcmp(pktBuf, "LBAU", 4) == 0) {
            uint8_t version = pktBuf[4];
            uint8_t flags = pktBuf[5];
            uint8_t channels = pktBuf[7];
            uint32_t sampleRate = 0, seq = 0, expectedCrc = 0;
            uint16_t payloadLen = 0;
            memcpy(&sampleRate, pktBuf + 8, 4);
            memcpy(&seq, pktBuf + 12, 4);
            memcpy(&payloadLen, pktBuf + 20, 2);
            memcpy(&expectedCrc, pktBuf + 24, 4);

            if (version == 1 && (size_t)(LBAU_HEADER_SIZE + payloadLen) <= (size_t)len) {
                uint32_t actualCrc = calcPacketCrc32(pktBuf, payloadLen);

                if (actualCrc == expectedCrc) {
                    if ((flags & LBAU_FLAG_SYNC) != 0) {
                        clearRingBuffer();
                        hasLastSeq = false;
                    }
                    if (hasLastSeq && seq < lastSeq && (lastSeq - seq) < 1000) {
                        // Drop late out-of-order packet
                        packetsDropped++;
                    } else {
                        if (hasLastSeq && seq > lastSeq + 1) {
                            packetsDropped += (seq - lastSeq - 1);
                        }
                        lastSeq = seq;
                        hasLastSeq = true;
                        currentChannels = (channels == 2) ? 2 : 1;
                        if (sampleRate != currentSampleRate) {
                            initOrReconfigureI2s(sampleRate);
                        }
                        if (!streamSessionActive) {
                            streamSessionActive = true;
                        }
                        isReceiving = true;
                        lastPacketMs = millis();
                        packetsRx++;
                        pushRingBytes(pktBuf + LBAU_HEADER_SIZE, payloadLen);
                    }
                } else {
                    packetsDropped++;
                }
            }
        }
        pktSize = audioUdp.parsePacket();
    }
}

static uint32_t extractJsonUint(const String& body, const char* key, uint32_t fallback) {
    String pat = String("\"") + key + "\":";
    int idx = body.indexOf(pat);
    if (idx < 0) return fallback;
    idx += pat.length();
    while (idx < (int)body.length() && body[idx] == ' ') idx++;
    uint32_t val = (uint32_t)body.substring(idx).toInt();
    return val > 0 ? val : fallback;
}

void setup() {
    Serial.begin(115200);

    if (psramFound()) {
        ringBuf = (uint8_t*)ps_malloc(RING_BUF_CAPACITY);
    }
    if (!ringBuf) {
        ringBuf = (uint8_t*)malloc(RING_BUF_CAPACITY);
    }

    initOrReconfigureI2s(24000);

    if (strlen(STA_SSID) > 0) {
        WiFi.mode(WIFI_STA);
        WiFi.begin(STA_SSID, STA_PASSWORD);
        unsigned long t0 = millis();
        while (WiFi.status() != WL_CONNECTED && millis() - t0 < 8000) {
            delay(200);
        }
    }
    if (WiFi.status() != WL_CONNECTED) {
        WiFi.mode(WIFI_AP);
        WiFi.softAP(AP_SSID, AP_PASSWORD);
        Serial.printf("LoveBot Wi-Fi AP IP: %s\n", WiFi.softAPIP().toString().c_str());
    } else {
        Serial.printf("LoveBot Wi-Fi STA IP: %s\n", WiFi.localIP().toString().c_str());
    }

    audioUdp.begin(AUDIO_UDP_PORT);

    server.on("/audio/stream/start", HTTP_POST, []() {
        String body = server.arg("plain");
        uint32_t sr = extractJsonUint(body, "sampleRate", 24000);
        uint32_t ch = extractJsonUint(body, "channels", 1);
        stopAudioPlayback();
        currentChannels = (ch == 2) ? 2 : 1;
        bool ok = initOrReconfigureI2s(sr);
        streamSessionActive = ok;
        packetsRx = 0;
        packetsDropped = 0;
        underrunCount = 0;
        lastPacketMs = millis();
        String resp = String("{\"ok\":") + (ok ? "true" : "false") +
                      ",\"udpPort\":" + String(AUDIO_UDP_PORT) +
                      ",\"sampleRate\":" + String(currentSampleRate) + "}";
        server.send(ok ? 200 : 500, "application/json", resp);
    });

    server.on("/audio/stream/stop", HTTP_POST, []() {
        stopAudioPlayback();
        server.send(200, "application/json", "{\"stopped\":true}");
    });

    server.on("/audio/stream/status", HTTP_GET, []() {
        uint32_t pct = (ringCount * 100UL) / RING_BUF_CAPACITY;
        String json = "{";
        json += "\"connected\":true,";
        json += "\"receiving\":" + String(isReceiving ? "true" : "false") + ",";
        json += "\"playing\":" + String(isPlaying ? "true" : "false") + ",";
        json += "\"bufferFillPct\":" + String(pct) + ",";
        json += "\"underruns\":" + String(underrunCount) + ",";
        json += "\"packetsRx\":" + String(packetsRx) + ",";
        json += "\"packetsDropped\":" + String(packetsDropped) + ",";
        json += "\"sampleRate\":" + String(currentSampleRate) + ",";
        json += "\"i2sReady\":" + String(i2sInstalled ? "true" : "false") + ",";
        json += "\"error\":\"" + lastError + "\"";
        json += "}";
        server.send(200, "application/json", json);
    });

    // Optional compatibility with LoveBot Voice Assistant WAV TTS (/audio/play & /audio/stop)
    server.on("/audio/play", HTTP_POST, []() {
        String raw = server.arg("plain");
        const uint8_t* data = (const uint8_t*)raw.c_str();
        size_t len = raw.length();
        if (len > 44 && memcmp(data, "RIFF", 4) == 0) {
            uint32_t sr = 16000;
            memcpy(&sr, data + 24, 4);
            stopAudioPlayback();
            initOrReconfigureI2s(sr);
            writePcmToMax98357A(data + 44, len - 44, 1);
            i2s_zero_dma_buffer(I2S_PORT);
        }
        server.send(200, "text/plain", "OK");
    });

    server.on("/audio/stop", HTTP_POST, []() {
        stopAudioPlayback();
        server.send(200, "text/plain", "STOPPED");
    });

    server.begin();

    xTaskCreatePinnedToCore(audioPlaybackTask, "LoveBotAudioI2S", 4096, NULL, 3, NULL, 1);
}

void loop() {
    server.handleClient();
    pollUdpPackets();
}
""".trimIndent()
}
