#pragma once

#include <stddef.h>
#include <stdint.h>

namespace nasha::ima_adpcm {

static constexpr int8_t kIndexTable[16] = {
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8
};

static constexpr uint16_t kStepTable[89] = {
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
    19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
    50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
    130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
    337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
    876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
    2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
    5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
};

// Header format (4 bytes):
//   [0..1] predictor (int16 LE, exact first sample)
//   [2]    stepIndex (uint8, 0..88)
//   [3]    flags (bit 0 = 1 if trailing high nibble is padding)
static constexpr size_t kHeaderSize = 4;

inline size_t decodedSampleCount(const uint8_t* data, size_t len) {
    if (!data || len < kHeaderSize) return 0;
    size_t dataBytes = len - kHeaderSize;
    bool hasPad = (data[3] & 0x01) != 0;
    size_t nibbles = dataBytes * 2;
    if (hasPad && nibbles > 0) nibbles -= 1;
    return 1 + nibbles;
}

inline size_t decode(const uint8_t* data, size_t len, int16_t* outSamples, size_t maxOut) {
    if (!data || !outSamples || len < kHeaderSize || maxOut == 0) return 0;
    int32_t predictor = static_cast<int16_t>(
        static_cast<uint16_t>(data[0]) | (static_cast<uint16_t>(data[1]) << 8)
    );
    int stepIndex = static_cast<int>(data[2]);
    if (stepIndex > 88) stepIndex = 88;
    bool hasPad = (data[3] & 0x01) != 0;

    size_t dataBytes = len - kHeaderSize;
    size_t totalNibbles = dataBytes * 2;
    if (hasPad && totalNibbles > 0) totalNibbles -= 1;

    size_t outIdx = 0;
    outSamples[outIdx++] = static_cast<int16_t>(predictor);

    for (size_t i = 0; i < totalNibbles && outIdx < maxOut; ++i) {
        uint8_t byte = data[kHeaderSize + (i >> 1)];
        uint8_t nibble = (i & 1) ? ((byte >> 4) & 0x0F) : (byte & 0x0F);
        int32_t step = static_cast<int32_t>(kStepTable[stepIndex]);
        int32_t vpdiff = step >> 3;
        if (nibble & 4) vpdiff += step;
        if (nibble & 2) vpdiff += (step >> 1);
        if (nibble & 1) vpdiff += (step >> 2);
        if (nibble & 8) predictor -= vpdiff;
        else            predictor += vpdiff;
        if (predictor > 32767) predictor = 32767;
        else if (predictor < -32768) predictor = -32768;
        stepIndex += kIndexTable[nibble];
        if (stepIndex < 0) stepIndex = 0;
        else if (stepIndex > 88) stepIndex = 88;
        outSamples[outIdx++] = static_cast<int16_t>(predictor);
    }
    return outIdx;
}

}  // namespace nasha::ima_adpcm
