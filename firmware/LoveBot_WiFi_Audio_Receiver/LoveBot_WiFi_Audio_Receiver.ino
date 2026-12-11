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
#include <ArduinoJson.h>  // >= 7.0 (Library Manager) — display protocol parsing
#include <math.h>

// -------- ST7789 TFT Display (same pins/driver as Cloudflare receiver) --------
// Set to 0 only on speaker-only boards without a wired TFT.
#define ENABLE_ST7789_TFT 1
#if ENABLE_ST7789_TFT
#include <SPI.h>
#include <Adafruit_GFX.h>
#include <Adafruit_ST7789.h>
#define TFT_CS_PIN      10
#define TFT_DC_PIN      4
#define TFT_RST_PIN     5
#define TFT_MOSI_PIN    11
#define TFT_SCLK_PIN    12
#define TFT_BL_PIN      6
SPIClass tftSpi(HSPI);
Adafruit_ST7789 tft(&tftSpi, TFT_CS_PIN, TFT_DC_PIN, TFT_RST_PIN);
#endif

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

// =====================================================================
// ESP32 Display Protocol (standard JSON from Android/Worker — see
// docs/ESP32_DISPLAY_PROTOCOL.md). POST /display {type,status,title,
// requestId,results[{name,price,platform,availability,detail}],
// pagination,speech,expression}. Only display fields; never credentials.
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
static volatile bool displayDirty = true;
static bool displayIdleDone = false;
static unsigned long displayUntilMs = 0;
static unsigned long lastAnimMs = 0;

static String sanitizeDisplayText(const String& in) {
    // Adafruit default font has no ₹/•/★/→ glyphs — transliterate.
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
    displayIdleDone = false;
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
        // General / empty / error: wrap speech as plain lines (size 2, ~38 chars).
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
    // Footer: pagination (firmware-local, /display/next|prev) + expression.
    tft.setCursor(12, 296);
    tft.setTextSize(2);
    tft.setTextColor(0xAD55);
    String foot = "Page " + String(dispPage + 1) + "/" + String(dispTotalPages);
    tft.print(foot);
    tft.setCursor(340, 296);
    tft.print(truncDisp(dispExpression, 10));
    tft.setTextWrap(true);
}

static void renderIdleScreen() {
    tft.fillScreen(ST77XX_BLACK);
    tft.setTextWrap(true);
    tft.setCursor(16, 24);
    tft.setTextSize(3);
    tft.setTextColor(0x07FF);
    tft.println("LOVEBOT");
    tft.setTextSize(2);
    tft.setTextColor(ST77XX_WHITE);
    tft.setCursor(16, 80);
    if (WiFi.status() == WL_CONNECTED) {
        tft.printf("WiFi: %s\n", WiFi.SSID().c_str());
        tft.printf("IP: %s\n", WiFi.localIP().toString().c_str());
    } else {
        tft.printf("AP: %s\n", AP_SSID);
        tft.printf("IP: %s\n", WiFi.softAPIP().toString().c_str());
    }
    tft.setCursor(16, 150);
    tft.setTextColor(0xAD55);
    tft.println("Waiting for LoveBot app...");
    drawFace(438, 36);
}
#endif

static void serviceDisplay() {
#if ENABLE_ST7789_TFT
    if (displayDirty) {
        renderDisplayPage();
        displayDirty = false;
        displayIdleDone = false;
        lastAnimMs = millis();
    } else if ((long)(millis() - displayUntilMs) < 0) {
        if ((dispExpression == "speaking" || dispExpression == "thinking" || dispStatus == "loading") &&
            millis() - lastAnimMs > 280) {
            lastAnimMs = millis();
            renderDisplayPage();
        }
    } else if (!displayIdleDone) {
        renderIdleScreen();
        displayIdleDone = true;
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
    initTft();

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

    // Compatibility with LoveBot Voice Assistant WAV TTS (/audio/play & /audio/stop)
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

    // Standard ESP32 display protocol (see docs/ESP32_DISPLAY_PROTOCOL.md)
    server.on("/display", HTTP_POST, []() {
        bool ok = handleDisplayJson(server.arg("plain"));
        String resp = String("{\"ok\":") + (ok ? "true" : "false") +
                      ",\"requestId\":\"" + dispRequestId + "\"}";
        server.send(ok ? 200 : 400, "application/json", resp);
    });

    server.on("/display/status", HTTP_GET, []() {
        String json = "{";
        json += "\"ok\":true,";
        json += "\"type\":\"" + dispType + "\",";
        json += "\"status\":\"" + dispStatus + "\",";
        json += "\"expression\":\"" + dispExpression + "\",";
        json += "\"page\":" + String(dispPage) + ",";
        json += "\"totalPages\":" + String(dispTotalPages) + ",";
        json += "\"results\":" + String(dispResultCount) + ",";
        json += "\"requestId\":\"" + dispRequestId + "\"";
        json += "}";
        server.send(200, "application/json", json);
    });

    server.on("/display/next", HTTP_GET, []() {
        if (dispPage < dispTotalPages - 1) dispPage++;
        displayDirty = true;
        displayUntilMs = millis() + 60000UL;
        server.send(200, "application/json", "{\"ok\":true,\"page\":" + String(dispPage) + "}");
    });

    server.on("/display/prev", HTTP_GET, []() {
        if (dispPage > 0) dispPage--;
        displayDirty = true;
        displayUntilMs = millis() + 60000UL;
        server.send(200, "application/json", "{\"ok\":true,\"page\":" + String(dispPage) + "}");
    });

    server.begin();

    xTaskCreatePinnedToCore(audioPlaybackTask, "LoveBotAudioI2S", 4096, NULL, 3, NULL, 1);
}

void loop() {
    server.handleClient();
    pollUdpPackets();
#if ENABLE_TTP223_TOUCH
    serviceTtp223Touch();
#endif
    serviceDisplay();  // renders in main loop; I2S playback stays on its own task
}
