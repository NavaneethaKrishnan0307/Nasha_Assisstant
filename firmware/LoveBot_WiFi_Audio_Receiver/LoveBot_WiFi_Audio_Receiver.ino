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

    server.begin();

    xTaskCreatePinnedToCore(audioPlaybackTask, "LoveBotAudioI2S", 4096, NULL, 3, NULL, 1);
}

void loop() {
    server.handleClient();
    pollUdpPackets();
}
