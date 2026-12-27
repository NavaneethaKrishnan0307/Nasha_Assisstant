#pragma once

#include <stddef.h>
#include <stdint.h>
#include <string>

namespace nasha::protocol {

constexpr uint8_t  kProtocolVersion      = 1;
constexpr size_t   kBinaryHeaderSize     = 24;
constexpr uint8_t  kStreamMicUplink16k   = 1;
constexpr uint8_t  kStreamTtsDownlink24k = 2;
constexpr uint8_t  kStreamSync           = 3;
constexpr uint8_t  kStreamStop           = 4;
constexpr uint8_t  kStreamMusicDownlink24k = 5;
constexpr uint16_t kFlagNonSilent        = 0x0001;
constexpr uint16_t kFlagEndOfUtterance   = 0x0002;

struct BinaryHeader {
    uint8_t  version;
    uint8_t  streamType;
    uint8_t  channels;
    uint8_t  bitsPerSample;
    uint32_t sequenceNumber;
    uint32_t sampleRateHz;
    uint32_t sessionHash;
    uint16_t payloadBytes;
    uint16_t flags;
};

uint32_t fnv1a32(const char* input);

bool encodeBinaryHeader(
    uint8_t* outBuf,
    size_t outCapacity,
    uint8_t streamType,
    uint32_t sequenceNumber,
    uint32_t sampleRateHz,
    const char* sessionId,
    uint16_t payloadBytes,
    uint16_t flags
);

bool decodeBinaryHeader(const uint8_t* data, size_t len, BinaryHeader& out);

std::string buildControlJson(const char* type, const char* sessionId = nullptr, const char* extraField = nullptr, const char* extraValue = nullptr);

}  // namespace nasha::protocol
