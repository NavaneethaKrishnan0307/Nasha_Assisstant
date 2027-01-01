#pragma once

#include <stdint.h>
#include <stddef.h>
#include <cstring>
#include <algorithm>

namespace nasha::gif {

// Lightweight GIF87a/GIF89a decoder reading from an in-memory buffer (e.g. PSRAM)
// and rendering directly into a caller-provided native RGB565 canvas (width * height).
// Zero heap allocations per frame.
class GifPlayer {
public:
    static constexpr size_t kMaxCodes = 4096;

    bool init(const uint8_t* data, size_t len, uint16_t* canvas, int maxW, int maxH) {
        reset();
        if (!data || len < 14 || !canvas) return false;
        if (std::memcmp(data, "GIF87a", 6) != 0 && std::memcmp(data, "GIF89a", 6) != 0) return false;

        m_data = data;
        m_len = len;
        m_canvas = canvas;
        m_width = static_cast<int>(data[6]) | (static_cast<int>(data[7]) << 8);
        m_height = static_cast<int>(data[8]) | (static_cast<int>(data[9]) << 8);
        if (m_width <= 0 || m_height <= 0 || m_width > maxW || m_height > maxH) return false;

        uint8_t packed = data[10];
        m_bgIndex = data[11];
        size_t pos = 13;

        m_hasGct = (packed & 0x80) != 0;
        if (m_hasGct) {
            int gctCount = 1 << ((packed & 0x07) + 1);
            if (pos + static_cast<size_t>(gctCount) * 3 > m_len) return false;
            m_gctCount = std::min(gctCount, 256);
            for (int i = 0; i < m_gctCount; ++i) {
                uint8_t r = data[pos + i * 3 + 0];
                uint8_t g = data[pos + i * 3 + 1];
                uint8_t b = data[pos + i * 3 + 2];
                m_gct[i] = rgb565(r, g, b);
            }
            pos += static_cast<size_t>(gctCount) * 3;
        }

        m_firstFramePos = pos;
        m_pos = pos;
        m_valid = true;
        m_frameIdx = 0;
        m_lastDelayMs = 100;
        m_hasPrevDispose = false;
        std::memset(m_canvas, 0, static_cast<size_t>(m_width * m_height) * sizeof(uint16_t));
        return true;
    }

    void reset() {
        m_data = nullptr;
        m_len = 0;
        m_canvas = nullptr;
        m_width = 0;
        m_height = 0;
        m_pos = 0;
        m_firstFramePos = 0;
        m_valid = false;
        m_frameIdx = 0;
        m_lastDelayMs = 100;
        m_hasPrevDispose = false;
        m_hasGct = false;
        m_gctCount = 0;
    }

    bool isValid() const { return m_valid; }
    int width() const { return m_width; }
    int height() const { return m_height; }
    uint32_t lastDelayMs() const { return m_lastDelayMs; }
    uint32_t frameIndex() const { return m_frameIdx; }

    // Decodes the next frame onto m_canvas, looping seamlessly at EOF.
    // Returns true if a frame was rendered.
    bool decodeNextFrame() {
        if (!m_valid || !m_data || !m_canvas) return false;

        // If previous frame asked to clear its sub-rect to background (disposal=2)
        if (m_hasPrevDispose && m_prevDisposal == 2) {
            uint16_t bgCol = (m_hasGct && m_bgIndex < m_gctCount) ? m_gct[m_bgIndex] : 0;
            for (int y = m_prevY; y < m_prevY + m_prevH && y < m_height; ++y) {
                if (y < 0) continue;
                uint16_t* row = m_canvas + y * m_width;
                for (int x = m_prevX; x < m_prevX + m_prevW && x < m_width; ++x) {
                    if (x >= 0) row[x] = bgCol;
                }
            }
        }
        m_hasPrevDispose = false;

        uint8_t disposal = 0;
        bool hasTrans = false;
        uint8_t transIdx = 0;
        uint32_t delayMs = 100;

        for (int safety = 0; safety < 64; ++safety) {
            if (m_pos >= m_len) {
                m_pos = m_firstFramePos;
                m_frameIdx = 0;
            }
            uint8_t block = m_data[m_pos++];
            if (block == 0x3B) {
                // Trailer: loop smoothly from first frame
                m_pos = m_firstFramePos;
                m_frameIdx = 0;
                continue;
            }
            if (block == 0x21) {
                // Extension block
                if (m_pos >= m_len) return false;
                uint8_t label = m_data[m_pos++];
                if (label == 0xF9 && m_pos + 6 <= m_len && m_data[m_pos] == 4) {
                    uint8_t gcePacked = m_data[m_pos + 1];
                    disposal = (gcePacked >> 2) & 0x07;
                    hasTrans = (gcePacked & 0x01) != 0;
                    uint16_t dCs = static_cast<uint16_t>(m_data[m_pos + 2]) |
                                   (static_cast<uint16_t>(m_data[m_pos + 3]) << 8);
                    delayMs = (dCs < 2) ? 60U : (static_cast<uint32_t>(dCs) * 10U);
                    transIdx = m_data[m_pos + 4];
                    m_pos += 6; // block size(1) + 4 payload + terminator(1)
                } else {
                    skipSubBlocks();
                }
                continue;
            }
            if (block == 0x2C) {
                // Image descriptor
                if (m_pos + 9 > m_len) return false;
                int fx = static_cast<int>(m_data[m_pos + 0]) | (static_cast<int>(m_data[m_pos + 1]) << 8);
                int fy = static_cast<int>(m_data[m_pos + 2]) | (static_cast<int>(m_data[m_pos + 3]) << 8);
                int fw = static_cast<int>(m_data[m_pos + 4]) | (static_cast<int>(m_data[m_pos + 5]) << 8);
                int fh = static_cast<int>(m_data[m_pos + 6]) | (static_cast<int>(m_data[m_pos + 7]) << 8);
                uint8_t ipacked = m_data[m_pos + 8];
                m_pos += 9;

                const uint16_t* pal = m_gct;
                int palCount = m_gctCount;
                bool hasLct = (ipacked & 0x80) != 0;
                bool interlaced = (ipacked & 0x40) != 0;
                if (hasLct) {
                    int lctCount = 1 << ((ipacked & 0x07) + 1);
                    if (m_pos + static_cast<size_t>(lctCount) * 3 > m_len) return false;
                    palCount = std::min(lctCount, 256);
                    for (int i = 0; i < palCount; ++i) {
                        m_lct[i] = rgb565(m_data[m_pos + i * 3], m_data[m_pos + i * 3 + 1], m_data[m_pos + i * 3 + 2]);
                    }
                    m_pos += static_cast<size_t>(lctCount) * 3;
                    pal = m_lct;
                }

                bool ok = decodeImageLzw(fx, fy, fw, fh, interlaced, pal, palCount, hasTrans, transIdx);
                m_lastDelayMs = delayMs;
                m_prevDisposal = disposal;
                m_prevX = fx; m_prevY = fy; m_prevW = fw; m_prevH = fh;
                m_hasPrevDispose = (disposal == 2);
                m_frameIdx++;
                return ok;
            }
            // Unknown byte: try to recover to trailer/start
            return false;
        }
        return false;
    }

private:
    static inline uint16_t rgb565(uint8_t r, uint8_t g, uint8_t b) {
        uint16_t c = static_cast<uint16_t>(((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3));
        return static_cast<uint16_t>((c >> 8) | (c << 8)); // Framebuffer is big-endian RGB565
    }

    void skipSubBlocks() {
        while (m_pos < m_len) {
            uint8_t sz = m_data[m_pos++];
            if (sz == 0) break;
            if (m_pos + sz > m_len) { m_pos = m_len; break; }
            m_pos += sz;
        }
    }

    bool decodeImageLzw(int fx, int fy, int fw, int fh, bool interlaced,
                        const uint16_t* pal, int palCount, bool hasTrans, uint8_t transIdx) {
        if (m_pos >= m_len || fw <= 0 || fh <= 0) return false;
        uint8_t minCodeSize = m_data[m_pos++];
        if (minCodeSize < 2 || minCodeSize > 8) { skipSubBlocks(); return false; }

        const uint16_t clearCode = 1U << minCodeSize;
        const uint16_t eofCode = clearCode + 1U;
        uint16_t codeSize = minCodeSize + 1U;
        uint16_t nextCode = clearCode + 2U;
        uint16_t maxCode = 1U << codeSize;

        // Bit reader over GIF sub-blocks
        uint32_t bitBuf = 0;
        int bitCount = 0;
        uint8_t blockLeft = 0;
        bool streamDone = false;

        auto readCode = [&]() -> int {
            while (bitCount < codeSize) {
                if (blockLeft == 0) {
                    if (m_pos >= m_len) { streamDone = true; return -1; }
                    blockLeft = m_data[m_pos++];
                    if (blockLeft == 0) { streamDone = true; return -1; }
                }
                if (m_pos >= m_len) { streamDone = true; return -1; }
                bitBuf |= (static_cast<uint32_t>(m_data[m_pos++]) << bitCount);
                bitCount += 8;
                blockLeft--;
            }
            int code = static_cast<int>(bitBuf & ((1U << codeSize) - 1U));
            bitBuf >>= codeSize;
            bitCount -= codeSize;
            return code;
        };

        int pxOut = 0;
        const int totalPx = fw * fh;

        auto emitPixel = [&](uint8_t idx) {
            if (pxOut >= totalPx) return;
            int lx = pxOut % fw;
            int ly = pxOut / fw;
            pxOut++;
            if (interlaced) {
                int p0 = (fh + 7) / 8;
                int p1 = (fh + 3) / 8;
                int p2 = (fh + 1) / 4;
                if (ly < p0) ly = ly * 8;
                else if (ly < p0 + p1) ly = (ly - p0) * 8 + 4;
                else if (ly < p0 + p1 + p2) ly = (ly - p0 - p1) * 4 + 2;
                else ly = (ly - p0 - p1 - p2) * 2 + 1;
            }
            int dx = fx + lx;
            int dy = fy + ly;
            if (dx >= 0 && dx < m_width && dy >= 0 && dy < m_height) {
                if (!(hasTrans && idx == transIdx) && idx < palCount) {
                    m_canvas[dy * m_width + dx] = pal[idx];
                }
            }
        };

        for (uint16_t i = 0; i < clearCode; ++i) {
            m_prefix[i] = 0;
            m_suffix[i] = static_cast<uint8_t>(i);
        }

        int prevCode = -1;
        uint8_t firstChar = 0;

        while (!streamDone) {
            int code = readCode();
            if (code < 0 || code == eofCode) break;
            if (code == clearCode) {
                codeSize = minCodeSize + 1U;
                nextCode = clearCode + 2U;
                maxCode = 1U << codeSize;
                prevCode = -1;
                continue;
            }
            int curCode = code;
            int sp = 0;
            if (code >= nextCode) {
                if (prevCode < 0) break;
                m_stack[sp++] = firstChar;
                curCode = prevCode;
            }
            while (curCode >= clearCode && sp < static_cast<int>(kMaxCodes)) {
                m_stack[sp++] = m_suffix[curCode];
                curCode = m_prefix[curCode];
            }
            if (curCode >= clearCode) break;
            firstChar = static_cast<uint8_t>(curCode);
            m_stack[sp++] = firstChar;

            while (sp > 0) {
                emitPixel(m_stack[--sp]);
            }

            if (prevCode >= 0 && nextCode < kMaxCodes) {
                m_prefix[nextCode] = static_cast<uint16_t>(prevCode);
                m_suffix[nextCode] = firstChar;
                nextCode++;
                if (nextCode >= maxCode && codeSize < 12U) {
                    codeSize++;
                    maxCode = 1U << codeSize;
                }
            }
            prevCode = code;
        }

        // Advance past remaining sub-blocks up to terminating 0 byte
        if (!streamDone) {
            while (blockLeft > 0 && m_pos < m_len) { m_pos++; blockLeft--; }
            skipSubBlocks();
        }
        return (pxOut > 0);
    }

    const uint8_t* m_data = nullptr;
    size_t m_len = 0;
    uint16_t* m_canvas = nullptr;
    int m_width = 0;
    int m_height = 0;
    size_t m_pos = 0;
    size_t m_firstFramePos = 0;
    bool m_valid = false;
    bool m_hasGct = false;
    int m_gctCount = 0;
    uint8_t m_bgIndex = 0;
    uint32_t m_frameIdx = 0;
    uint32_t m_lastDelayMs = 100;
    bool m_hasPrevDispose = false;
    uint8_t m_prevDisposal = 0;
    int m_prevX = 0, m_prevY = 0, m_prevW = 0, m_prevH = 0;

    uint16_t m_gct[256] = {};
    uint16_t m_lct[256] = {};
    uint16_t m_prefix[kMaxCodes] = {};
    uint8_t  m_suffix[kMaxCodes] = {};
    uint8_t  m_stack[kMaxCodes]  = {};
};

} // namespace nasha::gif
