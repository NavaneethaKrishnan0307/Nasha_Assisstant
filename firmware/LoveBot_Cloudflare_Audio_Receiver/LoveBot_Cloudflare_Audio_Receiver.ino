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
//
// Required Arduino Libraries:
//   1. WebSockets by Markus Sattler (Links2004/arduinoWebSockets >= 2.4.1)
//   2. Adafruit GFX + Adafruit ST7789 (or set ENABLE_ST7789_TFT 0 for Serial-only)
// =====================================================================

#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <Preferences.h>
#include <WebSocketsClient.h>
#include <ArduinoJson.h>  // >= 7.0 (Library Manager) — display protocol parsing
#include <driver/i2s.h>
#include <math.h>
#include <esp_system.h>
#include <esp_mac.h>

#define ENABLE_ST7789_TFT 1
#if ENABLE_ST7789_TFT
#include <SPI.h>
#include <Adafruit_GFX.h>
#include <Adafruit_ST7789.h>
#endif

// -------- Wi-Fi STA Credentials (Any Internet Wi-Fi) --------
const char* WIFI_SSID     = "YOUR_WIFI_SSID";
const char* WIFI_PASSWORD = "YOUR_WIFI_PASSWORD";

// -------- Cloudflare Worker Relay Endpoint --------
const char* RELAY_HOST    = "nasha-ai.navaneethakrishnan0307.workers.dev";
const uint16_t RELAY_PORT = 443;
const char* DEVICE_NAME   = "LoveBot ESP32-S3";

// -------- Verified Hardware Pinout (ESP32-S3 N16R8) --------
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

// -------- TTP223 Capacitive Touch Pagination (optional) --------
// NOT wired on the bench unit yet: pins below are provisional defaults —
// change TOUCH_PREV_PIN / TOUCH_NEXT_PIN to match your wiring before
// connecting modules (VCC 3V3, GND, OUT -> pin; TTP223 OUT is HIGH on
// touch, LOW idle). Set ENABLE_TTP223_TOUCH to 0 to compile it out.
#define ENABLE_TTP223_TOUCH 1
#if ENABLE_TTP223_TOUCH
#define TOUCH_PREV_PIN      13
#define TOUCH_NEXT_PIN      14
#define TOUCH_DEBOUNCE_MS   220
#endif

// -------- LBRA Binary Packet Layout (24-byte LE Header) --------
#define LBRA_HEADER_SIZE   24
#define LBRA_TYPE_AUDIO    1
#define LBRA_TYPE_SILENCE  2
#define LBRA_TYPE_SYNC     3
#define LBRA_TYPE_STOP     4

// -------- PSRAM Jitter Buffer (300-500 ms configurable pre-buffer) --------
// @ 48,000 Hz, 16-bit mono = 96,000 bytes/sec
// 96 KB capacity (~1000 ms), 33,600 bytes pre-buffer (~350 ms)
#define RING_BUF_CAPACITY  98304
#define PREBUFFER_BYTES    33600
#define STREAM_STALL_MS    4500

// ISRG Root X1 CA for Cloudflare *.workers.dev TLS verification (never use setInsecure)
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
static volatile uint32_t ringHead = 0;
static volatile uint32_t ringTail = 0;
static volatile uint32_t ringCount = 0;
static portMUX_TYPE ringMux = portMUX_INITIALIZER_UNLOCKED;

static volatile bool i2sInstalled = false;
static volatile bool streamActive = false;
static volatile bool isReceiving = false;
static volatile bool isPlaying = false;
static volatile bool prebuffering = true;

static volatile uint32_t currentSampleRate = 48000;
static volatile uint8_t  currentChannels = 1;
static volatile uint32_t lastSeq = 0;
static volatile bool     hasLastSeq = false;
static volatile uint32_t packetsRx = 0;
static volatile uint32_t packetsDropped = 0;
static volatile uint32_t underrunCount = 0;
static volatile uint32_t lastPacketMs = 0;
static String lastError = "";
static String statusLine = "Booting...";

static unsigned long lastSessionPollMs = 0;
static unsigned long lastTelemetryMs = 0;
static unsigned long lastTftRefreshMs = 0;
static unsigned long lastWifiRetryMs = 0;
static bool timeSynced = false;

// ---------------- NVS Device Identity ----------------
static String generateRandomHex(size_t numBytes) {
    String out;
    out.reserve(numBytes * 2);
    for (size_t i = 0; i < numBytes; i++) {
        uint8_t b = (uint8_t)(esp_random() & 0xFF);
        char buf[3];
        snprintf(buf, sizeof(buf), "%02x", b);
        out += buf;
    }
    return out;
}

static void loadOrCreateDeviceCredentials() {
    uint8_t mac[6] = {0};
    esp_efuse_mac_get_default(mac);
    char macStr[13];
    snprintf(macStr, sizeof(macStr), "%02x%02x%02x%02x%02x%02x",
             mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);

    prefs.begin("lovebot_relay", false);
    deviceId = prefs.getString("device_id", "");
    if (deviceId.length() < 8) {
        deviceId = String("lovebot-s3-") + macStr;
        prefs.putString("device_id", deviceId);
    }
    deviceToken = prefs.getString("device_token", "");
    if (deviceToken.length() < 24) {
        deviceToken = generateRandomHex(24); // 48-char random per-device token
        prefs.putString("device_token", deviceToken);
    }
    prefs.end();
}

// ---------------- TFT Status Display ----------------
static void initTft() {
#if ENABLE_TTP223_TOUCH
    pinMode(TOUCH_PREV_PIN, INPUT_PULLUP);
    pinMode(TOUCH_NEXT_PIN, INPUT_PULLUP);
#endif
#if ENABLE_ST7789_TFT
    pinMode(TFT_BL_PIN, OUTPUT);
    digitalWrite(TFT_BL_PIN, HIGH);
    tftSpi.begin(TFT_SCLK_PIN, -1, TFT_MOSI_PIN, TFT_CS_PIN);
    tft.init(320, 480);
    tft.setRotation(1);
    tft.fillScreen(ST77XX_BLACK);
    tft.setTextWrap(true);
#endif
}

static void renderTftStatus(bool force = false) {
#if ENABLE_ST7789_TFT
    if (!force && millis() - lastTftRefreshMs < 800) return;
    lastTftRefreshMs = millis();

    tft.fillScreen(ST77XX_BLACK);
    tft.setCursor(16, 16);
    tft.setTextSize(3);
    tft.setTextColor(0x07FF); // Turquoise cyan
    tft.println("LOVEBOT AUDIO");

    tft.setCursor(16, 58);
    tft.setTextSize(2);
    tft.setTextColor(ST77XX_WHITE);
    tft.printf("WiFi: %s\n", WiFi.status() == WL_CONNECTED ? WiFi.SSID().c_str() : "Connecting...");

    tft.setCursor(16, 86);
    tft.setTextColor(isDevicePaired ? 0x07E0 : 0xFFE0);
    tft.printf("Pair Code: %s (%s)\n", pairingCode.c_str(), isDevicePaired ? "Paired" : "Unpaired");

    tft.setCursor(16, 118);
    tft.setTextColor(wsConnected ? 0x07E0 : 0xFD20);
    tft.printf("Cloudflare WSS: %s\n", wsConnected ? "CONNECTED" : "STANDBY");

    uint32_t pct = (ringCount * 100UL) / RING_BUF_CAPACITY;
    tft.setCursor(16, 150);
    tft.setTextColor(ST77XX_WHITE);
    tft.printf("Speaker: %s  Buf: %lu%%\n", isPlaying ? "PLAYING" : (isReceiving ? "BUFFERING" : "IDLE"), (unsigned long)pct);

    tft.setCursor(16, 182);
    tft.setTextColor(0xAD55);
    tft.printf("RX: %lu  Drop: %lu  UR: %lu\n",
               (unsigned long)packetsRx, (unsigned long)packetsDropped, (unsigned long)underrunCount);

    tft.setCursor(16, 220);
    tft.setTextColor(lastError.length() > 0 ? 0xF800 : 0x07FF);
    tft.println(lastError.length() > 0 ? lastError : statusLine);
#endif
}

// =====================================================================
// ESP32 Display Protocol (standard JSON via relay text frames — see
// docs/ESP32_DISPLAY_PROTOCOL.md). {"type":"display","status":...,
// "title":...,"results":[{name,price,platform,availability,detail}],
// "speech":...,"expression":"happy"} — display fields only, never HTML
// or credentials. While a display message is active (60 s), it takes
// precedence over the status screen below.
// =====================================================================
#define DISP_MAX_RESULTS 12
#define DISP_PAGE_SIZE 4
static String dispType = "general";
static String dispStatus = "success";
static String dispTitle = "LoveBot";
static String dispSpeech = "";
static String dispExpression = "idle";
static String dispRequestId = "";
static String dispNames[DISP_MAX_RESULTS];
static String dispPrices[DISP_MAX_RESULTS];
static String dispMeta[DISP_MAX_RESULTS];
static int dispResultCount = 0;
static int dispPage = 0;
static int dispTotalPages = 1;
static volatile bool displayDirty = false;
static unsigned long displayUntilMs = 0;
static unsigned long lastDispAnimMs = 0;

static String sanitizeDisplayText(const String& in) {
    String s = in;
    s.replace("\xE2\x82\xB9", "Rs");  // ₹
    s.replace("\xE2\x80\xA6", "..."); // …
    s.replace("\xE2\x80\xA2", "-");   // •
    s.replace("\xE2\x98\x85", "*");   // ★
    s.replace("\xE2\x86\x92", "->");  // →
    s.replace("\xE2\x80\x94", "-");   // —
    return s;
}

static String truncDisp(const String& s, int maxChars) {
    if ((int)s.length() <= maxChars) return s;
    return s.substring(0, maxChars) + "...";
}

static bool handleDisplayJson(const String& body) {
    if (body.length() == 0 || body.length() > 16000) return false;
    JsonDocument doc;
    if (deserializeJson(doc, body)) return false;
    const char* t = doc["type"].as<const char*>();
    dispType = t ? sanitizeDisplayText(String(t)) : "general";
    const char* st = doc["status"].as<const char*>();
    dispStatus = st ? String(st) : "success";
    const char* ti = doc["title"].as<const char*>();
    dispTitle = ti ? sanitizeDisplayText(String(ti)) : "LoveBot";
    const char* sp = doc["speech"].as<const char*>();
    dispSpeech = sp ? sanitizeDisplayText(String(sp)) : "";
    const char* ex = doc["expression"].as<const char*>();
    dispExpression = ex ? String(ex) : "idle";
    const char* rq = doc["requestId"].as<const char*>();
    dispRequestId = rq ? String(rq) : "";
    dispResultCount = 0;
    JsonArray arr = doc["results"].as<JsonArray>();
    if (!arr.isNull()) {
        for (JsonObject item : arr) {
            if (dispResultCount >= DISP_MAX_RESULTS) break;
            const char* nm = item["name"].as<const char*>();
            if (!nm) continue;
            int i = dispResultCount;
            dispNames[i] = sanitizeDisplayText(String(nm));
            String price;
            JsonVariant pv = item["price"];
            if (pv.is<const char*>()) price = String(pv.as<const char*>());
            else if (pv.is<int>()) price = String("Rs") + String(pv.as<int>());
            else if (pv.is<double>()) price = String("Rs") + String((long)(pv.as<double>() + 0.5));
            dispPrices[i] = sanitizeDisplayText(price);
            String meta;
            const char* pf = item["platform"].as<const char*>();
            const char* av = item["availability"].as<const char*>();
            const char* de = item["detail"].as<const char*>();
            if (pf && *pf) meta += String(pf);
            if (av && *av) { if (meta.length()) meta += " | "; meta += String(av); }
            if (de && *de) { if (meta.length()) meta += " | "; meta += String(de); }
            dispMeta[i] = sanitizeDisplayText(meta);
            dispResultCount++;
        }
    }
    dispTotalPages = dispResultCount > 0 ? (dispResultCount + DISP_PAGE_SIZE - 1) / DISP_PAGE_SIZE : 1;
    dispPage = 0;
    JsonObject pg = doc["pagination"].as<JsonObject>();
    if (!pg.isNull()) {
        int p = pg["page"].as<int>();
        if (p >= 0 && p < dispTotalPages) dispPage = p;
    }
    displayUntilMs = millis() + 60000UL;
    displayDirty = true;
    return true;
}

#if ENABLE_ST7789_TFT
static void drawFace(int cx, int cy) {
    tft.fillCircle(cx, cy, 27, 0x18E3);
    tft.drawCircle(cx, cy, 27, 0x07FF);
    int eyeR = (dispExpression == "listening") ? 5 : 4;
    int eyeY = cy - 6 + (dispExpression == "thinking" ? -2 : 0);
    tft.fillCircle(cx - 10, eyeY, eyeR, ST77XX_WHITE);
    tft.fillCircle(cx + 10, eyeY, eyeR, ST77XX_WHITE);
    if (dispExpression == "happy") {
        for (double a = 0.35; a < 2.8; a += 0.15) {
            int x = cx + (int)(cos(a) * 12);
            int y = cy + 2 + (int)(sin(a) * 7);
            tft.fillRect(x, y, 3, 3, ST77XX_WHITE);
        }
    } else if (dispExpression == "speaking") {
        int h = 6 + (int)((millis() / 300) % 3) * 4;
        tft.fillRect(cx - 8, cy + 6, 16, h, ST77XX_WHITE);
    } else if (dispExpression == "listening") {
        tft.drawCircle(cx, cy + 11, 5, ST77XX_WHITE);
    } else if (dispExpression == "sad") {
        for (double a = 0.35; a < 2.8; a += 0.15) {
            int x = cx + (int)(cos(a) * 12);
            int y = cy + 16 - (int)(sin(a) * 7);
            tft.fillRect(x, y, 3, 3, ST77XX_WHITE);
        }
        tft.drawLine(cx - 16, cy - 16, cx - 4, cy - 11, ST77XX_WHITE);
        tft.drawLine(cx + 16, cy - 16, cx + 4, cy - 11, ST77XX_WHITE);
    } else if (dispExpression == "thinking") {
        tft.drawLine(cx - 8, cy + 11, cx + 8, cy + 11, ST77XX_WHITE);
        tft.fillCircle(cx, cy - 16, 2, 0x07FF);
        tft.fillCircle(cx + 9, cy - 18, 2, 0x07FF);
    } else {
        tft.drawLine(cx - 7, cy + 10, cx + 7, cy + 10, 0xAD55);
    }
}

static void renderDisplayPage() {
    tft.fillScreen(ST77XX_BLACK);
    tft.setTextWrap(false);
    tft.setCursor(12, 10);
    tft.setTextSize(2);
    tft.setTextColor(dispStatus == "error" ? 0xF800 : 0x07FF);
    tft.print(truncDisp(dispTitle, 34));
    drawFace(438, 36);
    if (dispStatus == "loading" || dispExpression == "thinking") {
        int cx = 240, cy = 170;
        int a0 = (int)((millis() / 80) % 360);
        for (int k = 0; k < 10; k++) {
            double a = (a0 + k * 24) * 0.0174533;
            int x = cx + (int)(cos(a) * 34);
            int y = cy + (int)(sin(a) * 34);
            tft.fillCircle(x, y, 4, 0x07FF);
        }
        tft.setCursor(170, 230);
        tft.setTextSize(2);
        tft.setTextColor(ST77XX_WHITE);
        tft.print("Thinking...");
    } else if (dispResultCount > 0) {
        int start = dispPage * DISP_PAGE_SIZE;
        int end = min(dispResultCount, start + DISP_PAGE_SIZE);
        int y = 66;
        tft.setTextSize(2);
        for (int i = start; i < end; i++) {
            tft.setCursor(12, y);
            tft.setTextColor(ST77XX_WHITE);
            tft.print(truncDisp(dispNames[i], 38));
            y += 22;
            String meta = dispPrices[i];
            if (dispMeta[i].length()) {
                if (meta.length()) meta += "  ";
                meta += dispMeta[i];
            }
            if (meta.length()) {
                tft.setCursor(12, y);
                tft.setTextColor(0xFFE0);
                tft.print(truncDisp(meta, 44));
                y += 20;
            }
            y += 14;
        }
        if (dispSpeech.length()) {
            tft.setCursor(12, 268);
            tft.setTextSize(1);
            tft.setTextColor(0xAD55);
            tft.print(truncDisp(dispSpeech, 76));
        }
    } else {
        tft.setTextSize(2);
        tft.setTextColor(dispStatus == "error" ? 0xF800 : ST77XX_WHITE);
        if (dispStatus == "empty") {
            tft.setCursor(12, 66);
            tft.print("No results found");
        }
        String rest = dispSpeech;
        int y = dispStatus == "empty" ? 100 : 66;
        while (rest.length() && y < 264) {
            if ((int)rest.length() <= 38) {
                tft.setCursor(12, y);
                tft.print(rest);
                break;
            }
            int cut = rest.lastIndexOf(' ', 38);
            if (cut <= 0) cut = 38;
            tft.setCursor(12, y);
            tft.print(rest.substring(0, cut));
            rest = rest.substring(cut + 1);
            y += 24;
        }
    }
    tft.setCursor(12, 296);
    tft.setTextSize(2);
    tft.setTextColor(0xAD55);
    tft.print("Page " + String(dispPage + 1) + "/" + String(dispTotalPages));
    tft.setCursor(340, 296);
    tft.print(truncDisp(dispExpression, 10));
    tft.setTextWrap(true);
}
#endif

static void serviceDisplay() {
#if ENABLE_ST7789_TFT
    if (displayDirty) {
        renderDisplayPage();
        displayDirty = false;
        lastDispAnimMs = millis();
    } else if ((dispExpression == "speaking" || dispExpression == "thinking" || dispStatus == "loading") &&
               millis() - lastDispAnimMs > 280) {
        lastDispAnimMs = millis();
        renderDisplayPage();
    }
#endif
}

#if ENABLE_TTP223_TOUCH
// Tap PREV/NEXT to page through multi-page display results. A tap only
// registers on a LOW->HIGH edge after the pin was seen LOW, so an
// unwired/floating pin (constant HIGH under INPUT_PULLUP) can never flip
// pages. One tap = one page; release required before the next tap.
static bool touchPrevArmed = false;
static bool touchNextArmed = false;
static unsigned long touchLastMs = 0;

static void serviceTtp223Touch() {
    if (dispTotalPages <= 1) return;
    if (digitalRead(TOUCH_PREV_PIN) == LOW) touchPrevArmed = true;
    if (digitalRead(TOUCH_NEXT_PIN) == LOW) touchNextArmed = true;
    const unsigned long now = millis();
    if (now - touchLastMs < TOUCH_DEBOUNCE_MS) return;
    if (touchPrevArmed && digitalRead(TOUCH_PREV_PIN) == HIGH && dispPage > 0) {
        touchPrevArmed = false;
        touchLastMs = now;
        dispPage--;
    } else if (touchNextArmed && digitalRead(TOUCH_NEXT_PIN) == HIGH &&
               dispPage < dispTotalPages - 1) {
        touchNextArmed = false;
        touchLastMs = now;
        dispPage++;
    } else {
        return;
    }
    displayDirty = true;
    displayUntilMs = millis() + 60000UL;
}
#endif

// ---------------- PSRAM Jitter Ring Buffer ----------------
static void clearRingBuffer() {
    portENTER_CRITICAL(&ringMux);
    ringHead = 0;
    ringTail = 0;
    ringCount = 0;
    prebuffering = true;
    portEXIT_CRITICAL(&ringMux);
}

static void pushRingBytes(const uint8_t* src, size_t len) {
    portENTER_CRITICAL(&ringMux);
    size_t freeSpace = RING_BUF_CAPACITY - ringCount;
    if (len > freeSpace) {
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

// ---------------- MAX98357A I2S Driver ----------------
static bool initOrReconfigureI2s(uint32_t sampleRateHz) {
    if (sampleRateHz < 8000 || sampleRateHz > 48000) sampleRateHz = 48000;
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
        .dma_buf_count = 10,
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
        lastError = "I2S driver install failed";
        return false;
    }
    if (i2s_set_pin(I2S_PORT, &pins) != ESP_OK) {
        i2s_driver_uninstall(I2S_PORT);
        lastError = "I2S pin config failed";
        return false;
    }
    i2s_zero_dma_buffer(I2S_PORT);
    currentSampleRate = sampleRateHz;
    i2sInstalled = true;
    return true;
}

static void stopAudioPlayback() {
    streamActive = false;
    isReceiving = false;
    isPlaying = false;
    hasLastSeq = false;
    clearRingBuffer();
    if (i2sInstalled) {
        i2s_zero_dma_buffer(I2S_PORT);
    }
}

static void writeMonoPcmToMax98357A(const uint8_t* pcmBytes, size_t byteLen, uint8_t channels) {
    if (!i2sInstalled || byteLen < 2) return;
    if (channels == 2) {
        size_t written = 0;
        i2s_write(I2S_PORT, pcmBytes, byteLen, &written, pdMS_TO_TICKS(50));
        return;
    }
    static int16_t stereoOut[512];
    const int16_t* src = (const int16_t*)pcmBytes;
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

// Core 1 FreeRTOS non-blocking audio playback & underrun recovery task
void audioPlaybackTask(void* param) {
    uint8_t chunk[960]; // 10 ms @ 48 kHz 16-bit mono
    while (true) {
        if (!streamActive || !i2sInstalled) {
            isPlaying = false;
            vTaskDelay(pdMS_TO_TICKS(10));
            continue;
        }

        if (isReceiving && (millis() - lastPacketMs > STREAM_STALL_MS)) {
            isReceiving = false;
            isPlaying = false;
            clearRingBuffer();
            i2s_zero_dma_buffer(I2S_PORT);
            vTaskDelay(pdMS_TO_TICKS(10));
            continue;
        }

        uint32_t avail;
        bool isPrebuf;
        portENTER_CRITICAL(&ringMux);
        avail = ringCount;
        isPrebuf = prebuffering;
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
            writeMonoPcmToMax98357A(chunk, readLen, currentChannels);
        } else {
            if (isPlaying) underrunCount++;
            isPlaying = false;
            i2s_zero_dma_buffer(I2S_PORT);
            portENTER_CRITICAL(&ringMux);
            prebuffering = true;
            portEXIT_CRITICAL(&ringMux);
            vTaskDelay(pdMS_TO_TICKS(5));
        }
    }
}

// ---------------- Lightweight JSON Extractors ----------------
static String jsonGetString(const String& json, const char* key) {
    String pat = String("\"") + key + "\":\"";
    int idx = json.indexOf(pat);
    if (idx < 0) return "";
    idx += pat.length();
    int end = json.indexOf('"', idx);
    if (end < 0) return "";
    return json.substring(idx, end);
}

static bool jsonGetBool(const String& json, const char* key, bool fallback = false) {
    String pat = String("\"") + key + "\":";
    int idx = json.indexOf(pat);
    if (idx < 0) return fallback;
    idx += pat.length();
    while (idx < (int)json.length() && json[idx] == ' ') idx++;
    if (json.startsWith("true", idx)) return true;
    if (json.startsWith("false", idx)) return false;
    return fallback;
}

static uint32_t jsonGetUint(const String& json, const char* key, uint32_t fallback = 0) {
    String pat = String("\"") + key + "\":";
    int idx = json.indexOf(pat);
    if (idx < 0) return fallback;
    idx += pat.length();
    while (idx < (int)json.length() && json[idx] == ' ') idx++;
    long v = json.substring(idx).toInt();
    return v > 0 ? (uint32_t)v : fallback;
}

// ---------------- HTTPS Cloudflare API Calls ----------------
static bool registerForPairingCode() {
    if (WiFi.status() != WL_CONNECTED) return false;
    WiFiClientSecure client;
    client.setCACert(CLOUDFLARE_ROOT_CA);

    HTTPClient https;
    String url = String("https://") + RELAY_HOST + "/audio/pair";
    if (!https.begin(client, url)) return false;
    https.addHeader("Content-Type", "application/json");
    https.addHeader("Authorization", String("Bearer ") + deviceToken);

    String payload = String("{\"deviceId\":\"") + deviceId +
                     "\",\"deviceName\":\"" + DEVICE_NAME + "\"}";
    int code = https.POST(payload);
    String resp = code > 0 ? https.getString() : "";
    https.end();

    if (code == 200 && jsonGetBool(resp, "ok", false)) {
        String pCode = jsonGetString(resp, "pairingCode");
        if (pCode.length() == 6) pairingCode = pCode;
        isDevicePaired = jsonGetBool(resp, "paired", false);
        lastError = "";
        statusLine = isDevicePaired ? "Paired! Waiting for Mobile stream" : ("Pair Code: " + pairingCode);
        Serial.printf("[LoveBot] Device ID: %s | Pairing Code: %s | Paired: %s\n",
                      deviceId.c_str(), pairingCode.c_str(), isDevicePaired ? "YES" : "NO");
        renderTftStatus(true);
        return true;
    }
    lastError = String("Pair API HTTP ") + code;
    Serial.printf("[LoveBot] Pair error (%d): %s\n", code, resp.c_str());
    return false;
}

static void handleIncomingLbraBinary(const uint8_t* data, size_t len) {
    if (len < LBRA_HEADER_SIZE || memcmp(data, "LBRA", 4) != 0) {
        packetsDropped++;
        return;
    }
    uint8_t version = data[4];
    uint8_t packetType = data[5];
    uint8_t channels = data[6];
    uint32_t seq = 0, sampleRate = 0;
    uint16_t payloadLen = 0;
    memcpy(&seq, data + 8, 4);
    memcpy(&sampleRate, data + 12, 4);
    memcpy(&payloadLen, data + 20, 2);

    if (version != 1 || (size_t)(LBRA_HEADER_SIZE + payloadLen) > len) {
        packetsDropped++;
        return;
    }

    if (packetType == LBRA_TYPE_STOP) {
        stopAudioPlayback();
        statusLine = "Stream stopped by transmitter";
        return;
    }
    if (packetType == LBRA_TYPE_SYNC) {
        clearRingBuffer();
        hasLastSeq = false;
    }

    if (hasLastSeq && seq < lastSeq && (lastSeq - seq) < 500) {
        packetsDropped++;
        return;
    }
    if (hasLastSeq && seq > lastSeq + 1) {
        packetsDropped += (seq - lastSeq - 1);
    }
    lastSeq = seq;
    hasLastSeq = true;

    currentChannels = (channels == 2) ? 2 : 1;
    if (sampleRate != currentSampleRate && sampleRate >= 8000 && sampleRate <= 48000) {
        initOrReconfigureI2s(sampleRate);
    }

    streamActive = true;
    isReceiving = true;
    lastPacketMs = millis();
    packetsRx++;

    if (payloadLen > 0) {
        pushRingBytes(data + LBRA_HEADER_SIZE, payloadLen);
    }
}

static void onWebSocketEvent(WStype_t type, uint8_t* payload, size_t length) {
    switch (type) {
        case WStype_DISCONNECTED:
            wsConnected = false;
            stopAudioPlayback();
            statusLine = "Relay disconnected";
            Serial.println("[LoveBot] WSS disconnected");
            renderTftStatus(true);
            break;

        case WStype_CONNECTED:
            wsConnected = true;
            lastError = "";
            statusLine = "Connected to Cloudflare Relay";
            Serial.println("[LoveBot] WSS connected to /audio/connect");
            renderTftStatus(true);
            break;

        case WStype_TEXT: {
            String msg((const char*)payload, length);
            String msgType = jsonGetString(msg, "type");
            if (msgType == "format_negotiation") {
                uint32_t sr = jsonGetUint(msg, "sampleRate", 48000);
                initOrReconfigureI2s(sr);
                streamActive = true;
            } else if (msgType == "stop") {
                stopAudioPlayback();
                statusLine = "Stream stopped";
            } else if (msgType == "display") {
                // Standard display protocol forwarded by the relay DO.
                if (handleDisplayJson(msg)) {
                    statusLine = "Display updated";
                }
            } else if (msgType == "quota_exceeded") {
                stopAudioPlayback();
                lastError = "Daily relay quota reached";
                webSocket.disconnect();
            }
            break;
        }

        case WStype_BIN:
            handleIncomingLbraBinary(payload, length);
            break;

        default:
            break;
    }
}

static void pollJoinSession() {
    if (WiFi.status() != WL_CONNECTED || wsConnected) return;

    WiFiClientSecure client;
    client.setCACert(CLOUDFLARE_ROOT_CA);

    HTTPClient https;
    String url = String("https://") + RELAY_HOST + "/audio/session/join";
    if (!https.begin(client, url)) return;
    https.addHeader("Content-Type", "application/json");
    https.addHeader("Authorization", String("Bearer ") + deviceToken);

    String payload = String("{\"deviceId\":\"") + deviceId + "\"}";
    int code = https.POST(payload);
    String resp = code > 0 ? https.getString() : "";
    https.end();

    if (code != 200) {
        if (code == 404) {
            registerForPairingCode();
        }
        return;
    }

    if (!jsonGetBool(resp, "hasActiveSession", false)) {
        isDevicePaired = true;
        statusLine = "Ready (Waiting for Mobile 1)";
        return;
    }

    activeSessionId = jsonGetString(resp, "sessionId");
    activeWsTicket = jsonGetString(resp, "wsTicket");
    uint32_t sr = jsonGetUint(resp, "sampleRate", 48000);

    if (activeSessionId.length() > 0 && activeWsTicket.length() > 0) {
        isDevicePaired = true;
        packetsRx = 0;
        packetsDropped = 0;
        underrunCount = 0;
        initOrReconfigureI2s(sr);

        // Pass short-lived ticket ONLY in HTTP Upgrade headers (never URL query params)
        String headers = String("Authorization: Bearer ") + activeWsTicket +
                         "\r\nX-Audio-Session-Id: " + activeSessionId;
        webSocket.setExtraHeaders(headers.c_str());
        webSocket.beginSslWithCA(RELAY_HOST, RELAY_PORT, "/audio/connect", CLOUDFLARE_ROOT_CA, "");
        webSocket.onEvent(onWebSocketEvent);
        webSocket.setReconnectInterval(3000);
        statusLine = "Joining Cloudflare WSS stream...";
        renderTftStatus(true);
    }
}

static void sendTelemetryIfConnected() {
    if (!wsConnected || millis() - lastTelemetryMs < 1200) return;
    lastTelemetryMs = millis();

    uint32_t pct = (ringCount * 100UL) / RING_BUF_CAPACITY;
    String json = "{";
    json += "\"type\":\"receiver_telemetry\",";
    json += "\"receiving\":" + String(isReceiving ? "true" : "false") + ",";
    json += "\"playing\":" + String(isPlaying ? "true" : "false") + ",";
    json += "\"bufferFillPct\":" + String(pct) + ",";
    json += "\"underruns\":" + String(underrunCount) + ",";
    json += "\"packetsRx\":" + String(packetsRx) + ",";
    json += "\"packetsDropped\":" + String(packetsDropped) + ",";
    json += "\"sampleRate\":" + String(currentSampleRate);
    json += "}";
    webSocket.sendTXT(json);
}

static void ensureWifiAndTime() {
    if (WiFi.status() == WL_CONNECTED) {
        if (!timeSynced) {
            configTime(0, 0, "pool.ntp.org", "time.cloudflare.com");
            time_t nowSec = time(nullptr);
            unsigned long t0 = millis();
            while (nowSec < 1700000000L && millis() - t0 < 5000) {
                delay(200);
                nowSec = time(nullptr);
            }
            timeSynced = (nowSec >= 1700000000L);
            registerForPairingCode();
        }
        return;
    }

    wsConnected = false;
    stopAudioPlayback();
    if (millis() - lastWifiRetryMs < 6000) return;
    lastWifiRetryMs = millis();

    WiFi.mode(WIFI_STA);
    WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
    statusLine = "Connecting Wi-Fi...";
    renderTftStatus(true);
}

void setup() {
    Serial.begin(115200);
    loadOrCreateDeviceCredentials();
    initTft();

    if (psramFound()) {
        ringBuf = (uint8_t*)ps_malloc(RING_BUF_CAPACITY);
    }
    if (!ringBuf) {
        ringBuf = (uint8_t*)malloc(RING_BUF_CAPACITY);
    }

    initOrReconfigureI2s(48000);

    WiFi.mode(WIFI_STA);
    WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
    unsigned long t0 = millis();
    while (WiFi.status() != WL_CONNECTED && millis() - t0 < 10000) {
        delay(250);
    }
    ensureWifiAndTime();

    // Pin deterministic I2S DMA playback loop to Core 1 while Core 0 services Wi-Fi/WSS
    xTaskCreatePinnedToCore(audioPlaybackTask, "LoveBotCloudI2S", 4096, NULL, 3, NULL, 1);
}

void loop() {
    ensureWifiAndTime();

    if (wsConnected || activeWsTicket.length() > 0) {
        webSocket.loop();
    }

    if (!wsConnected && WiFi.status() == WL_CONNECTED && millis() - lastSessionPollMs >= 3000) {
        lastSessionPollMs = millis();
        if (pairingCode == "------") {
            registerForPairingCode();
        } else {
            pollJoinSession();
        }
    }

    sendTelemetryIfConnected();
#if ENABLE_TTP223_TOUCH
    serviceTtp223Touch();
#endif
    // Display message takes precedence for 60 s; then the status screen resumes.
    if ((long)(millis() - displayUntilMs) < 0) {
        serviceDisplay();
    } else {
        renderTftStatus(false);
    }
}
