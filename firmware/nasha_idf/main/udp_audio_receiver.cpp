#include "udp_audio_receiver.h"
#include "audio_output.h"
#include "esp_log.h"
#include "esp_rom_crc.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "lwip/sockets.h"
#include <arpa/inet.h>
#include <cerrno>
#include <cstring>

namespace nasha::udp_audio {

static const char* TAG = "nasha_udp";

// Exact LBAU protocol matching Android AudioStreamProtocol.kt
static constexpr size_t   kHeaderSize       = 28;
static constexpr uint8_t  kProtocolVersion  = 1;
static constexpr uint8_t  kCodecPcmS16Le    = 0;
static constexpr uint8_t  kFlagNonSilent    = 0x01;
static constexpr uint8_t  kFlagSyncMarker   = 0x02;
static constexpr uint32_t kTargetRateHz     = 24000;
static volatile int64_t   s_streamTimeoutMs = 4000; // Runtime-adjustable (2000..8000 ms)
static volatile uint32_t  s_rcvBufBytes     = 65536; // Runtime-adjustable (32..96 KB)
static constexpr size_t   kMaxUdpPacket     = 4096;
static constexpr size_t   kMaxOutSamples    = 2048;

static int s_sock = -1;
static TaskHandle_t s_task = nullptr;
static volatile bool s_running = false;
static volatile bool s_receiving = false;
static volatile uint32_t s_sampleRateHz = kTargetRateHz;
static volatile uint32_t s_packetsRx = 0;
static volatile uint32_t s_packetsDropped = 0;
static volatile uint32_t s_packetsSilent = 0;
static volatile int64_t s_lastPacketMs = 0;

static uint8_t s_rxBuf[kMaxUdpPacket];
static int16_t s_outBuf[kMaxOutSamples];

static inline uint16_t readU16Le(const uint8_t* p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

static inline uint32_t readU32Le(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

// Fast IEEE 802.3 CRC32 over header [0..23] + payload (matches java.util.zip.CRC32 bit-for-bit)
static uint32_t computeLbauCrc(const uint8_t* pkt, uint16_t payloadLen) {
    uint32_t crc = esp_rom_crc32_le(0, pkt, 24);
    if (payloadLen > 0) {
        crc = esp_rom_crc32_le(crc, pkt + kHeaderSize, payloadLen);
    }
    return crc;
}

// Downmixes mono/stereo s16le and linearly resamples to 24 kHz mono s16le with zero heap allocations.
static double s_resamplePhase = 0.0;
static int32_t s_resamplePrevSample = 0;
static bool s_resampleHasPrev = false;
static uint32_t s_resampleLastRate = 0;

static void resetResamplerState() {
    s_resamplePhase = 0.0;
    s_resamplePrevSample = 0;
    s_resampleHasPrev = false;
    s_resampleLastRate = 0;
}

static size_t convertTo24kMono(
    const uint8_t* payload,
    uint16_t payloadLen,
    uint32_t srcRateHz,
    uint8_t channels,
    int16_t* outSamples,
    size_t maxOut
) {
    if (channels < 1 || channels > 2 || srcRateHz < 8000 || srcRateHz > 96000) return 0;
    const size_t frameBytes = static_cast<size_t>(channels) * 2U;
    const size_t inFrames = payloadLen / frameBytes;
    if (inFrames == 0) return 0;

    auto readMono = [&](size_t idx) -> int32_t {
        const uint8_t* p = payload + idx * frameBytes;
        int16_t l = static_cast<int16_t>(readU16Le(p));
        if (channels == 1) return l;
        int16_t r = static_cast<int16_t>(readU16Le(p + 2));
        return (static_cast<int32_t>(l) + static_cast<int32_t>(r)) / 2;
    };

    if (srcRateHz == kTargetRateHz) {
        size_t n = (inFrames < maxOut) ? inFrames : maxOut;
        for (size_t i = 0; i < n; ++i) outSamples[i] = static_cast<int16_t>(readMono(i));
        return n;
    }

    // Fast exact 2:1 path for 48 kHz -> 24 kHz (average adjacent pairs = natural anti-aliasing!)
    if (srcRateHz == 48000) {
        size_t n = (inFrames / 2 < maxOut) ? (inFrames / 2) : maxOut;
        for (size_t i = 0; i < n; ++i) {
            int32_t a = readMono(i * 2);
            int32_t b = readMono(i * 2 + 1);
            outSamples[i] = static_cast<int16_t>((a + b) / 2);
        }
        return n;
    }

    // Continuous phase-accumulator linear resampler for 44.1 kHz / arbitrary rates:
    // preserves fractional sample phase across packets so ZERO samples are ever dropped!
    if (srcRateHz != s_resampleLastRate) {
        s_resamplePhase = 0.0;
        s_resampleHasPrev = false;
        s_resampleLastRate = srcRateHz;
    }
    const double ratio = static_cast<double>(srcRateHz) / static_cast<double>(kTargetRateHz);
    double pos = s_resamplePhase;
    size_t outCount = 0;
    while (pos < static_cast<double>(inFrames) && outCount < maxOut) {
        int32_t idx0 = (pos < 0.0) ? -1 : static_cast<int32_t>(pos);
        int32_t idx1 = idx0 + 1;
        double frac = pos - static_cast<double>(idx0);
        int32_t s0 = (idx0 < 0)
            ? (s_resampleHasPrev ? s_resamplePrevSample : readMono(0))
            : readMono(static_cast<size_t>((idx0 < static_cast<int32_t>(inFrames)) ? idx0 : (static_cast<int32_t>(inFrames) - 1)));
        int32_t s1 = (idx1 < static_cast<int32_t>(inFrames))
            ? readMono(static_cast<size_t>((idx1 > 0) ? idx1 : 0))
            : readMono(inFrames - 1);
        int32_t v = static_cast<int32_t>(s0 + (s1 - s0) * frac);
        if (v > 32767) v = 32767;
        else if (v < -32768) v = -32768;
        outSamples[outCount++] = static_cast<int16_t>(v);
        pos += ratio;
    }
    s_resamplePhase = pos - static_cast<double>(inFrames);
    s_resamplePrevSample = readMono(inFrames - 1);
    s_resampleHasPrev = true;
    return outCount;
}

static void udpReceiverTask(void* param) {
    uint16_t port = static_cast<uint16_t>(reinterpret_cast<uintptr_t>(param));
    int sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (sock < 0) {
        ESP_LOGE(TAG, "Failed to create UDP socket (errno=%d)", errno);
        s_running = false;
        s_task = nullptr;
        vTaskDelete(nullptr);
        return;
    }

    int reuse = 1;
    setsockopt(sock, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));
    auto initTune = nasha::audio_out::getTuning();
    s_rcvBufBytes = initTune.udpRcvBufKb * 1024U;
    s_streamTimeoutMs = static_cast<int64_t>(initTune.streamIdleTimeoutMs);
    int rcvBuf = static_cast<int>(s_rcvBufBytes);
    setsockopt(sock, SOL_SOCKET, SO_RCVBUF, &rcvBuf, sizeof(rcvBuf));

    struct timeval tv = {};
    tv.tv_sec = 0;
    tv.tv_usec = 400000; // 400 ms poll for clean timeout & shutdown
    setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    struct sockaddr_in addr = {};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    addr.sin_port = htons(port);

    if (bind(sock, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) < 0) {
        ESP_LOGE(TAG, "Failed to bind UDP port %u (errno=%d)", port, errno);
        close(sock);
        s_running = false;
        s_task = nullptr;
        vTaskDelete(nullptr);
        return;
    }

    s_sock = sock;
    ESP_LOGI(TAG, "Listening on UDP port %u (LBAU local Wi-Fi receiver, zero-break mode)", port);

    bool hasLastSeq = false;
    uint32_t lastSeq = 0;

    while (s_running) {
        struct sockaddr_in srcAddr = {};
        socklen_t srcLen = sizeof(srcAddr);
        int n = recvfrom(sock, s_rxBuf, sizeof(s_rxBuf), 0,
                         reinterpret_cast<struct sockaddr*>(&srcAddr), &srcLen);
        int64_t nowMs = esp_timer_get_time() / 1000LL;

        if (n <= 0) {
            if (s_receiving && s_lastPacketMs > 0 && (nowMs - s_lastPacketMs > s_streamTimeoutMs)) {
                s_receiving = false;
                hasLastSeq = false;
                resetResamplerState();
                nasha::audio_out::endMusicStream();
                ESP_LOGI(TAG, "UDP stream idle/timed out -> WAITING_FOR_STREAM");
            }
            continue;
        }

        if (n < static_cast<int>(kHeaderSize)) {
            s_packetsDropped = s_packetsDropped + 1;
            continue;
        }
        if (std::memcmp(s_rxBuf, "LBAU", 4) != 0) {
            s_packetsDropped = s_packetsDropped + 1;
            continue;
        }

        uint8_t version = s_rxBuf[4];
        uint8_t flags   = s_rxBuf[5];
        uint8_t codec   = s_rxBuf[6];
        uint8_t ch      = s_rxBuf[7];
        uint32_t rate   = readU32Le(s_rxBuf + 8);
        uint32_t seq    = readU32Le(s_rxBuf + 12);
        uint16_t pLen   = readU16Le(s_rxBuf + 20);
        uint32_t expCrc = readU32Le(s_rxBuf + 24);

        if (version != kProtocolVersion || codec != kCodecPcmS16Le ||
            static_cast<int>(kHeaderSize + pLen) > n ||
            computeLbauCrc(s_rxBuf, pLen) != expCrc) {
            if (s_packetsDropped == 0) {
                ESP_LOGW(TAG, "Dropped LBAU pkt: n=%d ver=%u codec=%u pLen=%u rate=%lu ch=%u crcExp=0x%08lX crcGot=0x%08lX",
                         n, version, codec, pLen, static_cast<unsigned long>(rate), ch,
                         static_cast<unsigned long>(expCrc),
                         static_cast<unsigned long>(computeLbauCrc(s_rxBuf, pLen)));
            }
            s_packetsDropped = s_packetsDropped + 1;
            continue;
        }

        bool isSync = (flags & kFlagSyncMarker) != 0;
        bool isNonSilent = (flags & kFlagNonSilent) != 0;

        if (isSync) {
            hasLastSeq = false;
            resetResamplerState();
            nasha::audio_out::startMusicStream(/*isLanUdp=*/true);
        }
        if (hasLastSeq && seq < lastSeq && (lastSeq - seq) < 1000U) {
            // Late/out-of-order UDP packet -> drop silently (exact phone receiver behavior, zero stall!)
            s_packetsDropped = s_packetsDropped + 1;
            continue;
        }
        if (hasLastSeq && seq > lastSeq + 1U) {
            s_packetsDropped = s_packetsDropped + (seq - lastSeq - 1U);
        }

        lastSeq = seq;
        hasLastSeq = true;
        s_sampleRateHz = rate;
        s_lastPacketMs = nowMs;
        if (!s_receiving) {
            s_receiving = true;
            nasha::audio_out::startMusicStream(/*isLanUdp=*/true);
            ESP_LOGI(TAG, "Local Wi-Fi UDP stream ACTIVE (%lu Hz, %u ch, LBAU)",
                     static_cast<unsigned long>(rate), ch);
        }
        s_packetsRx = s_packetsRx + 1;
        if (!isNonSilent) {
            s_packetsSilent = s_packetsSilent + 1;
        }

        if (pLen > 0) {
            size_t outSamples = convertTo24kMono(s_rxBuf + kHeaderSize, pLen, rate, ch, s_outBuf, kMaxOutSamples);
            if (outSamples > 0) {
                nasha::audio_out::pushMusicPcm24k(
                    reinterpret_cast<const uint8_t*>(s_outBuf),
                    outSamples * sizeof(int16_t),
                    isNonSilent,
                    /*isLanUdp=*/true
                );
            }
        }
    }

    close(sock);
    s_sock = -1;
    s_receiving = false;
    s_task = nullptr;
    vTaskDelete(nullptr);
}

esp_err_t start(uint16_t port) {
    if (s_running) return ESP_OK;
    s_running = true;
    BaseType_t ok = xTaskCreatePinnedToCore(
        udpReceiverTask,
        "nasha_udp",
        6144,
        reinterpret_cast<void*>(static_cast<uintptr_t>(port)),
        5,
        &s_task,
        1
    );
    if (ok != pdPASS) {
        s_running = false;
        return ESP_ERR_NO_MEM;
    }
    return ESP_OK;
}

void stop() {
    s_running = false;
    if (s_sock >= 0) {
        close(s_sock);
        s_sock = -1;
    }
}

Stats getStats() {
    Stats st;
    st.running = s_running;
    st.receiving = s_receiving;
    st.playing = s_receiving && nasha::audio_out::isPlaying() && !nasha::audio_out::isMusicPaused();
    st.sampleRateHz = s_sampleRateHz;
    st.packetsRx = s_packetsRx;
    st.packetsDropped = s_packetsDropped;
    st.packetsSilent = s_packetsSilent;
    st.underruns = nasha::audio_out::getUnderrunCount();
    st.bufferFillPct = nasha::audio_out::getBufferFillPct();
    st.lastPacketMs = s_lastPacketMs;
    return st;
}

void clearBuffer() {
    s_receiving = false;
    nasha::audio_out::endMusicStream();
    nasha::audio_out::cancelAndClear();
}

void applyTuning(uint32_t rcvBufKb, uint32_t streamTimeoutMs) {
    if (rcvBufKb < 32U) rcvBufKb = 32U;
    if (rcvBufKb > 96U) rcvBufKb = 96U;
    if (streamTimeoutMs < 2000U) streamTimeoutMs = 2000U;
    if (streamTimeoutMs > 8000U) streamTimeoutMs = 8000U;
    s_rcvBufBytes = rcvBufKb * 1024U;
    s_streamTimeoutMs = static_cast<int64_t>(streamTimeoutMs);
    int sock = s_sock;
    if (sock >= 0) {
        int rcvBuf = static_cast<int>(s_rcvBufBytes);
        setsockopt(sock, SOL_SOCKET, SO_RCVBUF, &rcvBuf, sizeof(rcvBuf));
    }
    ESP_LOGI(TAG, "UDP tuning updated live: rcvBuf=%lu KB, idleTimeout=%lu ms",
             static_cast<unsigned long>(rcvBufKb),
             static_cast<unsigned long>(streamTimeoutMs));
}

}  // namespace nasha::udp_audio
