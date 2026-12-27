#include "protocol.h"
#include "cJSON.h"
#include <cstring>

namespace nasha::protocol {

static inline void writeU16LE(uint8_t* p, uint16_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
}

static inline void writeU32LE(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
    p[2] = static_cast<uint8_t>((v >> 16) & 0xFF);
    p[3] = static_cast<uint8_t>((v >> 24) & 0xFF);
}

static inline uint16_t readU16LE(const uint8_t* p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

static inline uint32_t readU32LE(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

uint32_t fnv1a32(const char* input) {
    uint32_t hash = 0x811C9DC5U;
    if (!input) return hash;
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(input); *p != '\0'; ++p) {
        hash ^= *p;
        hash *= 0x01000193U;
    }
    return hash;
}

bool encodeBinaryHeader(
    uint8_t* outBuf,
    size_t outCapacity,
    uint8_t streamType,
    uint32_t sequenceNumber,
    uint32_t sampleRateHz,
    const char* sessionId,
    uint16_t payloadBytes,
    uint16_t flags
) {
    if (!outBuf || outCapacity < kBinaryHeaderSize) return false;
    outBuf[0] = 'N';
    outBuf[1] = 'S';
    outBuf[2] = 'H';
    outBuf[3] = 'R';
    outBuf[4] = kProtocolVersion;
    outBuf[5] = streamType;
    outBuf[6] = 1;   // mono
    outBuf[7] = 16;  // signed 16-bit LE
    writeU32LE(outBuf + 8, sequenceNumber);
    writeU32LE(outBuf + 12, sampleRateHz);
    writeU32LE(outBuf + 16, fnv1a32(sessionId ? sessionId : ""));
    writeU16LE(outBuf + 20, payloadBytes);
    writeU16LE(outBuf + 22, flags);
    return true;
}

bool decodeBinaryHeader(const uint8_t* data, size_t len, BinaryHeader& out) {
    if (!data || len < kBinaryHeaderSize) return false;
    if (std::memcmp(data, "NSHR", 4) != 0) return false;
    out.version        = data[4];
    out.streamType     = data[5];
    out.channels       = data[6];
    out.bitsPerSample  = data[7];
    out.sequenceNumber = readU32LE(data + 8);
    out.sampleRateHz   = readU32LE(data + 12);
    out.sessionHash    = readU32LE(data + 16);
    out.payloadBytes   = readU16LE(data + 20);
    out.flags          = readU16LE(data + 22);

    if (out.version != kProtocolVersion) return false;
    if (out.channels != 1 || out.bitsPerSample != 16) return false;
    if (kBinaryHeaderSize + out.payloadBytes != len) return false;
    return true;
}

std::string buildControlJson(const char* type, const char* sessionId, const char* extraField, const char* extraValue) {
    cJSON* root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "type", type ? type : "ping");
    if (sessionId && sessionId[0] != '\0') {
        cJSON_AddStringToObject(root, "sessionId", sessionId);
    }
    if (extraField && extraValue) {
        cJSON_AddStringToObject(root, extraField, extraValue);
    }
    char* printed = cJSON_PrintUnformatted(root);
    std::string out = printed ? printed : "{}";
    if (printed) cJSON_free(printed);
    cJSON_Delete(root);
    return out;
}

}  // namespace nasha::protocol
