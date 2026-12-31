#include "arcade_games.h"
#include "face_studio.h"
#include "esp_log.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "nvs.h"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace nasha::arcade {

static const char* TAG = "nasha_arc";
static const char* kNvsNs = "nasha_arc";

static inline uint16_t rgb565(uint8_t r, uint8_t g, uint8_t b) {
    return static_cast<uint16_t>(((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3));
}
static inline uint16_t be565(uint16_t c) { return static_cast<uint16_t>((c >> 8) | (c << 8)); }

static const uint16_t kBg     = rgb565(16, 10, 32);
static const uint16_t kCard   = rgb565(34, 24, 62);
static const uint16_t kLav    = rgb565(183, 156, 237);
static const uint16_t kPearl  = rgb565(244, 242, 248);
static const uint16_t kCyan   = rgb565(91, 231, 255);
static const uint16_t kViolet = rgb565(167, 112, 255);
static const uint16_t kRose   = rgb565(242, 155, 212);
static const uint16_t kMint   = rgb565(93, 242, 194);
static const uint16_t kAmber  = rgb565(255, 196, 86);
static const uint16_t kRed    = rgb565(255, 92, 112);

static const uint8_t kFont[64][5] = {
    {0x00,0x00,0x00,0x00,0x00}, {0x00,0x00,0x5F,0x00,0x00}, {0x00,0x07,0x00,0x07,0x00}, {0x14,0x7F,0x14,0x7F,0x14},
    {0x24,0x2A,0x7F,0x2A,0x12}, {0x23,0x13,0x08,0x64,0x62}, {0x36,0x49,0x55,0x22,0x50}, {0x00,0x05,0x03,0x00,0x00},
    {0x00,0x1C,0x22,0x41,0x00}, {0x00,0x41,0x22,0x1C,0x00}, {0x14,0x08,0x3E,0x08,0x14}, {0x08,0x08,0x3E,0x08,0x08},
    {0x00,0x50,0x30,0x00,0x00}, {0x08,0x08,0x08,0x08,0x08}, {0x00,0x60,0x60,0x00,0x00}, {0x20,0x10,0x08,0x04,0x02},
    {0x3E,0x51,0x49,0x45,0x3E}, {0x00,0x42,0x7F,0x40,0x00}, {0x42,0x61,0x51,0x49,0x46}, {0x21,0x41,0x45,0x4B,0x31},
    {0x18,0x14,0x12,0x7F,0x10}, {0x27,0x45,0x45,0x45,0x39}, {0x3C,0x4A,0x49,0x49,0x30}, {0x01,0x71,0x09,0x05,0x03},
    {0x36,0x49,0x49,0x49,0x36}, {0x06,0x49,0x49,0x29,0x1E}, {0x00,0x36,0x36,0x00,0x00}, {0x00,0x56,0x36,0x00,0x00},
    {0x08,0x14,0x22,0x41,0x00}, {0x14,0x14,0x14,0x14,0x14}, {0x00,0x41,0x22,0x14,0x08}, {0x02,0x01,0x51,0x09,0x06},
    {0x32,0x49,0x79,0x41,0x3E}, {0x7E,0x11,0x11,0x11,0x7E}, {0x7F,0x49,0x49,0x49,0x36}, {0x3E,0x41,0x41,0x41,0x22},
    {0x7F,0x41,0x41,0x22,0x1C}, {0x7F,0x49,0x49,0x49,0x41}, {0x7F,0x09,0x09,0x09,0x01}, {0x3E,0x41,0x49,0x49,0x7A},
    {0x7F,0x08,0x08,0x08,0x7F}, {0x00,0x41,0x7F,0x41,0x00}, {0x20,0x40,0x41,0x3F,0x01}, {0x7F,0x08,0x14,0x22,0x41},
    {0x7F,0x40,0x40,0x40,0x40}, {0x7F,0x02,0x0C,0x02,0x7F}, {0x7F,0x04,0x08,0x10,0x7F}, {0x3E,0x41,0x41,0x41,0x3E},
    {0x7F,0x09,0x09,0x09,0x06}, {0x3E,0x41,0x51,0x21,0x5E}, {0x7F,0x09,0x19,0x29,0x46}, {0x46,0x49,0x49,0x49,0x31},
    {0x01,0x01,0x7F,0x01,0x01}, {0x3F,0x40,0x40,0x40,0x3F}, {0x1F,0x20,0x40,0x20,0x1F}, {0x3F,0x40,0x38,0x40,0x3F},
    {0x63,0x14,0x08,0x14,0x63}, {0x07,0x08,0x70,0x08,0x07}, {0x61,0x51,0x49,0x45,0x43}, {0x00,0x7F,0x41,0x41,0x00},
    {0x02,0x04,0x08,0x10,0x20}, {0x00,0x41,0x41,0x7F,0x00}, {0x04,0x02,0x01,0x02,0x04}, {0x40,0x40,0x40,0x40,0x40}
};

struct Cv {
    uint16_t* fb; int w; int h;
    void clear(uint16_t c) const {
        uint16_t be = be565(c);
        for (int i = 0; i < w * h; ++i) fb[i] = be;
    }
    void rect(int x, int y, int rw, int rh, uint16_t c) const {
        if (x < 0) { rw += x; x = 0; }
        if (y < 0) { rh += y; y = 0; }
        if (x + rw > w) rw = w - x;
        if (y + rh > h) rh = h - y;
        if (rw <= 0 || rh <= 0) return;
        uint16_t be = be565(c);
        for (int yy = y; yy < y + rh; ++yy) {
            uint16_t* row = fb + yy * w + x;
            for (int xx = 0; xx < rw; ++xx) row[xx] = be;
        }
    }
    void box(int x, int y, int rw, int rh, uint16_t c) const {
        rect(x, y, rw, 1, c); rect(x, y + rh - 1, rw, 1, c);
        rect(x, y, 1, rh, c); rect(x + rw - 1, y, 1, rh, c);
    }
    void ch(int x, int y, char c, uint16_t col, int sc) const {
        if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 32);
        if (c < 32 || c > 95) c = '?';
        const uint8_t* p = kFont[c - 32];
        for (int cx = 0; cx < 5; ++cx)
            for (int cy = 0; cy < 7; ++cy)
                if (p[cx] & (1U << cy)) rect(x + cx * sc, y + cy * sc, sc, sc, col);
    }
    void txt(int x, int y, const char* s, uint16_t col, int sc = 1) const {
        for (int i = 0; s && s[i]; ++i) ch(x + i * 6 * sc, y, s[i], col, sc);
    }
    void txtC(int cx, int y, const char* s, uint16_t col, int sc = 1) const {
        int n = s ? static_cast<int>(std::strlen(s)) : 0;
        txt(cx - (n * 6 * sc) / 2, y, s, col, sc);
    }
};

static GameId s_game = GameId::NONE;
static uint32_t s_high[16] = {0};
static uint32_t s_score = 0;
static bool s_over = false;
static uint32_t s_lastStep = 0;

static void loadScores() {
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READONLY, &h) != ESP_OK) return;
    for (int i = 1; i <= 14; ++i) {
        char k[8]; snprintf(k, sizeof(k), "hi%d", i);
        nvs_get_u32(h, k, &s_high[i]);
    }
    nvs_close(h);
}

static void saveScore(GameId g, uint32_t sc) {
    int idx = static_cast<int>(g);
    if (idx < 1 || idx > 14 || sc <= s_high[idx]) return;
    s_high[idx] = sc;
    nvs_handle_t h;
    if (nvs_open(kNvsNs, NVS_READWRITE, &h) != ESP_OK) return;
    char k[8]; snprintf(k, sizeof(k), "hi%d", idx);
    nvs_set_u32(h, k, sc);
    nvs_commit(h);
    nvs_close(h);
}

static void drawHud(const Cv& c) {
    c.rect(0, 0, 320, 22, kCard);
    c.txt(6, 7, "<", kCyan, 1);
    c.txt(20, 7, getGameName(s_game), kPearl, 1);
    char b[36];
    snprintf(b, sizeof(b), "S:%lu HI:%lu", static_cast<unsigned long>(s_score), static_cast<unsigned long>(s_high[static_cast<int>(s_game)]));
    c.txt(170, 7, b, kMint, 1);
}

static void drawGameOver(const Cv& c, const char* msg = "GAME OVER") {
    c.rect(50, 82, 220, 74, kCard);
    c.box(50, 82, 220, 74, kCyan);
    c.txtC(160, 96, msg, kAmber, 2);
    char b[32]; snprintf(b, sizeof(b), "SCORE: %lu", static_cast<unsigned long>(s_score));
    c.txtC(160, 122, b, kPearl, 1);
    c.txtC(160, 138, "TAP / OK TO RESTART", kCyan, 1);
}

// ============================================================
// Per-game compact state structs
// ============================================================
// 1. Snake
static int snX[120], snY[120], snLen, snDx, snDy, snFx, snFy;
// 2. Tetris (10x16)
static uint8_t ttGrid[16][10];
static int ttPx, ttPy, ttShape, ttRot;
static const uint16_t kTet[7][4] = {
    {0x0F00,0x2222,0x00F0,0x4444}, // I
    {0x0660,0x0660,0x0660,0x0660}, // O
    {0x0E40,0x4C40,0x4E00,0x4640}, // T
    {0x06C0,0x4620,0x06C0,0x4620}, // S
    {0x0C60,0x2640,0x0C60,0x2640}, // Z
    {0x0E20,0x44C0,0x8E00,0x6440}, // J
    {0x0E80,0xC440,0x2E00,0x4460}  // L
};
// 3. Flappy
static float flY, flV; static int flPx[2], flGap[2];
// 4. 2048
static int g2048[4][4];
// 5. Breaker
static int brPadX; static float brBx, brBy, brVx, brVy; static uint8_t brWall[4][8];
// 6. Invaders
static int ivX, ivBx, ivBy; static bool ivShot; static uint8_t ivAliens[3][8]; static int ivOx, ivOy, ivDir;
// 7. Memory Match (4x4)
static uint8_t mmVal[16], mmState[16]; static int mmFirst, mmSecond, mmLockUntil, mmCur;
// 8. Tic-Tac-Toe
static uint8_t ttt[9]; static int tttCur; static bool tttWin; static uint8_t tttWinner;
// 9. Runner
static float rnY, rnVy; static int rnObsX, rnObsH;
// 10. Rhythm (4 lanes)
struct RyNote { bool on; int lane; int y; };
static RyNote ryNotes[12]; static int ryCombo;
// 11. Simon Says
static uint8_t smSeq[24]; static int smLen, smPos, smShowIdx; static bool smShowing; static uint32_t smTimer; static int smFlash;
// 12. Mini Racing (3 lanes)
static int rcLane, rcObsX[3], rcObsY[3];
// 13. Chess (8x8: 0 empty, + white, - black: 1P 2N 3B 4R 5Q 6K)
static int8_t chBoard[8][8]; static int chSelR, chSelC, chCurR, chCurC; static bool chWhiteTurn;
// 14. Sudoku (9x9)
static uint8_t skFix[9][9], skVal[9][9]; static int skR, skC;
static const uint8_t kSkBase[9][9] = {
    {5,3,0,0,7,0,0,0,0},{6,0,0,1,9,5,0,0,0},{0,9,8,0,0,0,0,6,0},
    {8,0,0,0,6,0,0,0,3},{4,0,0,8,0,3,0,0,1},{7,0,0,0,2,0,0,0,6},
    {0,6,0,0,0,0,2,8,0},{0,0,0,4,1,9,0,0,5},{0,0,0,0,8,0,0,7,9}
};

// Helpers
static bool tetFit(int sh, int rot, int nx, int ny) {
    uint16_t m = kTet[sh][rot & 3];
    for (int r = 0; r < 4; ++r)
        for (int c = 0; c < 4; ++c)
            if (m & (0x8000U >> (r * 4 + c))) {
                int gx = nx + c, gy = ny + r;
                if (gx < 0 || gx >= 10 || gy >= 16) return false;
                if (gy >= 0 && ttGrid[gy][gx]) return false;
            }
    return true;
}

static void g2048Spawn() {
    int empty[16][2], n = 0;
    for (int r = 0; r < 4; ++r) for (int c = 0; c < 4; ++c) if (!g2048[r][c]) { empty[n][0] = r; empty[n][1] = c; ++n; }
    if (!n) return;
    int pick = esp_random() % n;
    g2048[empty[pick][0]][empty[pick][1]] = ((esp_random() % 5) == 0) ? 4 : 2;
}

static bool g2048Move(int dir) { // 0=L,1=R,2=U,3=D
    bool moved = false;
    for (int i = 0; i < 4; ++i) {
        int line[4] = {0}, p = 0;
        for (int j = 0; j < 4; ++j) {
            int r = (dir < 2) ? i : (dir == 2 ? j : 3 - j);
            int c = (dir < 2) ? (dir == 0 ? j : 3 - j) : i;
            if (g2048[r][c]) line[p++] = g2048[r][c];
        }
        int out[4] = {0}, op = 0;
        for (int j = 0; j < p; ++j) {
            if (j + 1 < p && line[j] == line[j + 1]) {
                out[op++] = line[j] * 2;
                s_score += static_cast<uint32_t>(line[j] * 2);
                ++j;
            } else out[op++] = line[j];
        }
        for (int j = 0; j < 4; ++j) {
            int r = (dir < 2) ? i : (dir == 2 ? j : 3 - j);
            int c = (dir < 2) ? (dir == 0 ? j : 3 - j) : i;
            if (g2048[r][c] != out[j]) moved = true;
            g2048[r][c] = out[j];
        }
    }
    if (moved) g2048Spawn();
    saveScore(GameId::GAME_2048, s_score);
    return moved;
}

static int tttCheck() {
    static const int kW[8][3] = {{0,1,2},{3,4,5},{6,7,8},{0,3,6},{1,4,7},{2,5,8},{0,4,8},{2,4,6}};
    for (auto& w : kW) if (ttt[w[0]] && ttt[w[0]] == ttt[w[1]] && ttt[w[1]] == ttt[w[2]]) return ttt[w[0]];
    for (int i = 0; i < 9; ++i) if (!ttt[i]) return 0;
    return 3; // draw
}

static void initChess() {
    static const int8_t back[8] = {4,2,3,5,6,3,2,4};
    std::memset(chBoard, 0, sizeof(chBoard));
    for (int c = 0; c < 8; ++c) {
        chBoard[0][c] = -back[c]; chBoard[1][c] = -1;
        chBoard[6][c] = 1; chBoard[7][c] = back[c];
    }
    chSelR = -1; chSelC = -1; chCurR = 6; chCurC = 4; chWhiteTurn = true;
}

static bool chessTryMove(int sr, int sc, int dr, int dc) {
    int8_t p = chBoard[sr][sc];
    if (!p || (sr == dr && sc == dc)) return false;
    int8_t t = chBoard[dr][dc];
    if ((p > 0 && t > 0) || (p < 0 && t < 0)) return false;
    int adr = std::abs(dr - sr), adc = std::abs(dc - sc);
    int ap = std::abs(p);
    bool ok = false;
    if (ap == 1) {
        int dir = (p > 0) ? -1 : 1;
        if (dc == sc && !t && dr - sr == dir) ok = true;
        else if (dc == sc && !t && ((p > 0 && sr == 6) || (p < 0 && sr == 1)) && dr - sr == 2 * dir && !chBoard[sr + dir][sc]) ok = true;
        else if (adc == 1 && dr - sr == dir && t) ok = true;
    } else if (ap == 2) ok = (adr * adc == 2);
    else if (ap == 3) ok = (adr == adc);
    else if (ap == 4) ok = (adr == 0 || adc == 0);
    else if (ap == 5) ok = (adr == adc || adr == 0 || adc == 0);
    else if (ap == 6) ok = (adr <= 1 && adc <= 1);
    if (!ok) return false;
    // Path clear check for sliding pieces
    if (ap == 3 || ap == 4 || ap == 5) {
        int stR = (dr > sr) ? 1 : (dr < sr ? -1 : 0);
        int stC = (dc > sc) ? 1 : (dc < sc ? -1 : 0);
        int cr = sr + stR, cc = sc + stC;
        while (cr != dr || cc != dc) {
            if (chBoard[cr][cc]) return false;
            cr += stR; cc += stC;
        }
    }
    if (std::abs(t) == 6) { s_over = true; s_score += 100; }
    else if (t) s_score += static_cast<uint32_t>(std::abs(t) * 10);
    chBoard[dr][dc] = p;
    chBoard[sr][sc] = 0;
    return true;
}

static void chessAiMove() {
    for (int sr = 0; sr < 8; ++sr) for (int sc = 0; sc < 8; ++sc) {
        if (chBoard[sr][sc] >= 0) continue;
        for (int dr = 0; dr < 8; ++dr) for (int dc = 0; dc < 8; ++dc) {
            if (chBoard[dr][dc] > 0 && chessTryMove(sr, sc, dr, dc)) return;
        }
    }
    for (int tries = 0; tries < 200; ++tries) {
        int sr = esp_random() % 8, sc = esp_random() % 8;
        if (chBoard[sr][sc] >= 0) continue;
        int dr = esp_random() % 8, dc = esp_random() % 8;
        if (chessTryMove(sr, sc, dr, dc)) return;
    }
}

void init() { loadScores(); }
bool isActive() { return s_game != GameId::NONE; }
GameId getActiveGame() { return s_game; }
uint32_t getHighScore(GameId g) { int i = static_cast<int>(g); return (i >= 1 && i <= 14) ? s_high[i] : 0; }

const char* getGameName(GameId g) {
    static const char* kN[15] = {
        "", "SNAKE", "TETRIS", "FLAPPY BIRD", "2048", "BRICK BREAKER", "INVADERS",
        "MEMORY MATCH", "TIC-TAC-TOE", "RUNNER", "RHYTHM", "SIMON SAYS",
        "MINI RACING", "CHESS", "SUDOKU"
    };
    int i = static_cast<int>(g);
    return (i >= 0 && i <= 14) ? kN[i] : "";
}

void launch(GameId g) {
    if (g == GameId::NONE) { exitGame(); return; }
    s_game = g; s_score = 0; s_over = false;
    s_lastStep = static_cast<uint32_t>(esp_timer_get_time() / 1000LL);
    nasha::face_studio::recordGamePlayed();

    switch (g) {
        case GameId::SNAKE:
            snLen = 4; snDx = 1; snDy = 0;
            for (int i = 0; i < 4; ++i) { snX[i] = 10 - i; snY[i] = 8; }
            snFx = 18; snFy = 8;
            break;
        case GameId::TETRIS:
            std::memset(ttGrid, 0, sizeof(ttGrid));
            ttShape = esp_random() % 7; ttRot = 0; ttPx = 3; ttPy = 0;
            break;
        case GameId::FLAPPY:
            flY = 120; flV = 0;
            flPx[0] = 240; flGap[0] = 110; flPx[1] = 400; flGap[1] = 140;
            break;
        case GameId::GAME_2048:
            std::memset(g2048, 0, sizeof(g2048)); g2048Spawn(); g2048Spawn();
            break;
        case GameId::BREAKER:
            brPadX = 130; brBx = 160; brBy = 180; brVx = 2.6f; brVy = -2.8f;
            std::memset(brWall, 1, sizeof(brWall));
            break;
        case GameId::INVADERS:
            ivX = 150; ivShot = false; ivOx = 28; ivOy = 38; ivDir = 1;
            std::memset(ivAliens, 1, sizeof(ivAliens));
            break;
        case GameId::MEMORY: {
            for (int i = 0; i < 8; ++i) { mmVal[i * 2] = i; mmVal[i * 2 + 1] = i; }
            for (int i = 15; i > 0; --i) { int j = esp_random() % (i + 1); std::swap(mmVal[i], mmVal[j]); }
            std::memset(mmState, 0, sizeof(mmState));
            mmFirst = -1; mmSecond = -1; mmLockUntil = 0; mmCur = 0;
            break;
        }
        case GameId::TICTACTOE:
            std::memset(ttt, 0, sizeof(ttt)); tttCur = 4; tttWin = false; tttWinner = 0;
            break;
        case GameId::RUNNER:
            rnY = 180; rnVy = 0; rnObsX = 300; rnObsH = 26;
            break;
        case GameId::RHYTHM:
            std::memset(ryNotes, 0, sizeof(ryNotes)); ryCombo = 0;
            break;
        case GameId::SIMON:
            smSeq[0] = esp_random() % 4; smLen = 1; smPos = 0; smShowIdx = 0;
            smShowing = true; smTimer = s_lastStep; smFlash = -1;
            break;
        case GameId::RACING:
            rcLane = 1;
            for (int i = 0; i < 3; ++i) { rcObsX[i] = esp_random() % 3; rcObsY[i] = -i * 90; }
            break;
        case GameId::CHESS:
            initChess();
            break;
        case GameId::SUDOKU:
            std::memcpy(skFix, kSkBase, sizeof(skFix));
            std::memcpy(skVal, kSkBase, sizeof(skVal));
            skR = 0; skC = 2;
            break;
        default: break;
    }
    ESP_LOGI(TAG, "Launched %s", getGameName(g));
}

void exitGame() {
    if (s_game != GameId::NONE) saveScore(s_game, s_score);
    s_game = GameId::NONE;
}

void handleInput(Input in) {
    if (in == Input::BACK) { exitGame(); return; }
    if (s_over && in == Input::ACTION) { launch(s_game); return; }
    switch (s_game) {
        case GameId::SNAKE:
            if (in == Input::UP && snDy == 0) { snDx = 0; snDy = -1; }
            else if (in == Input::DOWN && snDy == 0) { snDx = 0; snDy = 1; }
            else if (in == Input::LEFT && snDx == 0) { snDx = -1; snDy = 0; }
            else if (in == Input::RIGHT && snDx == 0) { snDx = 1; snDy = 0; }
            break;
        case GameId::TETRIS:
            if (in == Input::LEFT && tetFit(ttShape, ttRot, ttPx - 1, ttPy)) ttPx--;
            else if (in == Input::RIGHT && tetFit(ttShape, ttRot, ttPx + 1, ttPy)) ttPx++;
            else if (in == Input::UP || in == Input::ACTION) { if (tetFit(ttShape, ttRot + 1, ttPx, ttPy)) ttRot = (ttRot + 1) & 3; }
            else if (in == Input::DOWN) { while (tetFit(ttShape, ttRot, ttPx, ttPy + 1)) ttPy++; }
            break;
        case GameId::FLAPPY:
            if (in == Input::UP || in == Input::ACTION) flV = -4.6f;
            break;
        case GameId::GAME_2048:
            if (in == Input::LEFT) g2048Move(0);
            else if (in == Input::RIGHT) g2048Move(1);
            else if (in == Input::UP) g2048Move(2);
            else if (in == Input::DOWN) g2048Move(3);
            break;
        case GameId::BREAKER:
            if (in == Input::LEFT) brPadX = std::max(8, brPadX - 24);
            else if (in == Input::RIGHT) brPadX = std::min(252, brPadX + 24);
            break;
        case GameId::INVADERS:
            if (in == Input::LEFT) ivX = std::max(12, ivX - 18);
            else if (in == Input::RIGHT) ivX = std::min(292, ivX + 18);
            else if ((in == Input::ACTION || in == Input::UP) && !ivShot) { ivShot = true; ivBx = ivX + 8; ivBy = 204; }
            break;
        case GameId::MEMORY:
            if (in == Input::LEFT) mmCur = (mmCur + 15) % 16;
            else if (in == Input::RIGHT) mmCur = (mmCur + 1) % 16;
            else if (in == Input::UP) mmCur = (mmCur + 12) % 16;
            else if (in == Input::DOWN) mmCur = (mmCur + 4) % 16;
            else if (in == Input::ACTION && mmLockUntil == 0 && mmState[mmCur] == 0) {
                mmState[mmCur] = 1;
                if (mmFirst < 0) mmFirst = mmCur;
                else if (mmCur != mmFirst) {
                    mmSecond = mmCur;
                    if (mmVal[mmFirst] == mmVal[mmSecond]) {
                        mmState[mmFirst] = mmState[mmSecond] = 2; s_score += 20; mmFirst = mmSecond = -1;
                        saveScore(GameId::MEMORY, s_score);
                    } else {
                        mmLockUntil = static_cast<int>(esp_timer_get_time() / 1000LL) + 550;
                    }
                }
            }
            break;
        case GameId::TICTACTOE:
            if (in == Input::LEFT) tttCur = (tttCur + 8) % 9;
            else if (in == Input::RIGHT) tttCur = (tttCur + 1) % 9;
            else if (in == Input::UP) tttCur = (tttCur + 6) % 9;
            else if (in == Input::DOWN) tttCur = (tttCur + 3) % 9;
            else if (in == Input::ACTION && !ttt[tttCur] && !tttWin) {
                ttt[tttCur] = 1;
                int w = tttCheck();
                if (!w) {
                    for (int i = 0; i < 9; ++i) if (!ttt[i]) { ttt[i] = 2; break; }
                    w = tttCheck();
                }
                if (w) { tttWin = true; tttWinner = w; s_over = true; if (w == 1) s_score += 50; saveScore(GameId::TICTACTOE, s_score); }
            }
            break;
        case GameId::RUNNER:
            if ((in == Input::UP || in == Input::ACTION) && rnY >= 179.0f) rnVy = -8.5f;
            break;
        case GameId::RHYTHM: {
            int lane = (in == Input::LEFT) ? 0 : (in == Input::UP ? 1 : (in == Input::DOWN ? 2 : (in == Input::RIGHT ? 3 : -1)));
            if (lane >= 0) {
                for (auto& n : ryNotes) {
                    if (n.on && n.lane == lane && n.y >= 175 && n.y <= 220) {
                        n.on = false; ryCombo++; s_score += 10 + ryCombo; saveScore(GameId::RHYTHM, s_score); break;
                    }
                }
            }
            break;
        }
        case GameId::SIMON: {
            if (smShowing) break;
            int btn = (in == Input::LEFT) ? 0 : (in == Input::UP ? 1 : (in == Input::RIGHT ? 2 : (in == Input::DOWN ? 3 : -1)));
            if (btn >= 0) {
                smFlash = btn; smTimer = static_cast<uint32_t>(esp_timer_get_time() / 1000LL);
                if (btn == smSeq[smPos]) {
                    smPos++;
                    if (smPos >= smLen) {
                        s_score += 10; saveScore(GameId::SIMON, s_score);
                        if (smLen < 24) smSeq[smLen++] = esp_random() % 4;
                        smPos = 0; smShowIdx = 0; smShowing = true;
                    }
                } else s_over = true;
            }
            break;
        }
        case GameId::RACING:
            if (in == Input::LEFT) rcLane = std::max(0, rcLane - 1);
            else if (in == Input::RIGHT) rcLane = std::min(2, rcLane + 1);
            break;
        case GameId::CHESS:
            if (in == Input::UP) chCurR = (chCurR + 7) % 8;
            else if (in == Input::DOWN) chCurR = (chCurR + 1) % 8;
            else if (in == Input::LEFT) chCurC = (chCurC + 7) % 8;
            else if (in == Input::RIGHT) chCurC = (chCurC + 1) % 8;
            else if (in == Input::ACTION) {
                if (chSelR < 0) { if (chBoard[chCurR][chCurC] > 0) { chSelR = chCurR; chSelC = chCurC; } }
                else {
                    if (chessTryMove(chSelR, chSelC, chCurR, chCurC) && !s_over) chessAiMove();
                    chSelR = chSelC = -1;
                    saveScore(GameId::CHESS, s_score);
                }
            }
            break;
        case GameId::SUDOKU:
            if (in == Input::UP) skR = (skR + 8) % 9;
            else if (in == Input::DOWN) skR = (skR + 1) % 9;
            else if (in == Input::LEFT) skC = (skC + 8) % 9;
            else if (in == Input::RIGHT) skC = (skC + 1) % 9;
            else if (in == Input::ACTION && !skFix[skR][skC]) {
                skVal[skR][skC] = (skVal[skR][skC] + 1) % 10;
                s_score++;
            }
            break;
        default: break;
    }
}

void handleTap(int x, int y) {
    if (y < 24 && x < 42) { exitGame(); return; }
    if (s_over) { launch(s_game); return; }
    if (s_game == GameId::FLAPPY || s_game == GameId::RUNNER) { handleInput(Input::ACTION); return; }
    if (s_game == GameId::BREAKER) { brPadX = std::max(8, std::min(252, x - 30)); return; }
    if (s_game == GameId::RACING) { handleInput(x < 110 ? Input::LEFT : (x > 210 ? Input::RIGHT : Input::ACTION)); return; }
    if (s_game == GameId::TICTACTOE && x >= 70 && x <= 250 && y >= 38 && y <= 218) {
        tttCur = ((y - 38) / 60) * 3 + ((x - 70) / 60); handleInput(Input::ACTION); return;
    }
    if (s_game == GameId::MEMORY && x >= 56 && x <= 264 && y >= 32 && y <= 228) {
        mmCur = ((y - 32) / 49) * 4 + ((x - 56) / 52); handleInput(Input::ACTION); return;
    }
    if (s_game == GameId::SIMON) {
        handleInput((y < 130) ? (x < 160 ? Input::LEFT : Input::UP) : (x < 160 ? Input::DOWN : Input::RIGHT));
        return;
    }
    if (s_game == GameId::RHYTHM) {
        int lane = x / 80;
        handleInput(lane == 0 ? Input::LEFT : (lane == 1 ? Input::UP : (lane == 2 ? Input::DOWN : Input::RIGHT)));
        return;
    }
    if (s_game == GameId::CHESS && x >= 64 && x < 256 && y >= 28 && y < 220) {
        chCurR = (y - 28) / 24; chCurC = (x - 64) / 24; handleInput(Input::ACTION); return;
    }
    if (s_game == GameId::SUDOKU && x >= 64 && x < 256 && y >= 28 && y < 220) {
        skR = (y - 28) / 21; skC = (x - 64) / 21; handleInput(Input::ACTION); return;
    }
    // Generic directional tap zones for Snake/Tetris/2048/Invaders
    int dx = x - 160, dy = y - 130;
    if (std::abs(dx) < 35 && std::abs(dy) < 35) handleInput(Input::ACTION);
    else if (std::abs(dx) > std::abs(dy)) handleInput(dx < 0 ? Input::LEFT : Input::RIGHT);
    else handleInput(dy < 0 ? Input::UP : Input::DOWN);
}

void tickAndRender(uint16_t* fb, uint16_t w, uint16_t h, uint32_t nowMs) {
    if (!fb || s_game == GameId::NONE) return;
    const Cv c{fb, w, h};
    c.clear(kBg);
    drawHud(c);

    switch (s_game) {
        case GameId::SNAKE: {
            if (!s_over && (nowMs - s_lastStep) >= 130) {
                s_lastStep = nowMs;
                int nx = snX[0] + snDx, ny = snY[0] + snDy;
                if (nx < 0 || nx >= 26 || ny < 0 || ny >= 17) s_over = true;
                for (int i = 0; i < snLen; ++i) if (snX[i] == nx && snY[i] == ny) s_over = true;
                if (!s_over) {
                    bool eat = (nx == snFx && ny == snFy);
                    if (eat && snLen < 120) { snLen++; s_score += 10; saveScore(GameId::SNAKE, s_score); snFx = esp_random() % 26; snFy = esp_random() % 17; }
                    for (int i = snLen - 1; i > 0; --i) { snX[i] = snX[i - 1]; snY[i] = snY[i - 1]; }
                    snX[0] = nx; snY[0] = ny;
                }
            }
            c.box(2, 26, 314, 206, kLav);
            for (int i = 0; i < snLen; ++i) c.rect(4 + snX[i] * 12, 28 + snY[i] * 12, 10, 10, i == 0 ? kCyan : kMint);
            c.rect(4 + snFx * 12, 28 + snFy * 12, 10, 10, kRose);
            break;
        }
        case GameId::TETRIS: {
            if (!s_over && (nowMs - s_lastStep) >= 420) {
                s_lastStep = nowMs;
                if (tetFit(ttShape, ttRot, ttPx, ttPy + 1)) ttPy++;
                else {
                    uint16_t m = kTet[ttShape][ttRot & 3];
                    for (int r = 0; r < 4; ++r) for (int cl = 0; cl < 4; ++cl)
                        if (m & (0x8000U >> (r * 4 + cl))) { int gx = ttPx + cl, gy = ttPy + r; if (gy >= 0 && gy < 16 && gx >= 0 && gx < 10) ttGrid[gy][gx] = ttShape + 1; }
                    for (int r = 15; r >= 0; --r) {
                        bool full = true; for (int cl = 0; cl < 10; ++cl) if (!ttGrid[r][cl]) full = false;
                        if (full) {
                            for (int rr = r; rr > 0; --rr) std::memcpy(ttGrid[rr], ttGrid[rr - 1], 10);
                            std::memset(ttGrid[0], 0, 10); s_score += 100; saveScore(GameId::TETRIS, s_score); r++;
                        }
                    }
                    ttShape = esp_random() % 7; ttRot = 0; ttPx = 3; ttPy = 0;
                    if (!tetFit(ttShape, ttRot, ttPx, ttPy)) s_over = true;
                }
            }
            const uint16_t kTCol[8] = {0,kCyan,kAmber,kViolet,kMint,kRed,kLav,kRose};
            c.box(94, 26, 132, 210, kLav);
            for (int r = 0; r < 16; ++r) for (int cl = 0; cl < 10; ++cl)
                if (ttGrid[r][cl]) c.rect(96 + cl * 13, 28 + r * 13, 12, 12, kTCol[ttGrid[r][cl]]);
            uint16_t m = kTet[ttShape][ttRot & 3];
            for (int r = 0; r < 4; ++r) for (int cl = 0; cl < 4; ++cl)
                if (m & (0x8000U >> (r * 4 + cl))) c.rect(96 + (ttPx + cl) * 13, 28 + (ttPy + r) * 13, 12, 12, kTCol[ttShape + 1]);
            break;
        }
        case GameId::FLAPPY: {
            if (!s_over) {
                flV += 0.35f; flY += flV;
                if (flY < 26 || flY > 226) s_over = true;
                for (int i = 0; i < 2; ++i) {
                    flPx[i] -= 3;
                    if (flPx[i] < -26) { flPx[i] = 320; flGap[i] = 75 + (esp_random() % 100); s_score++; saveScore(GameId::FLAPPY, s_score); }
                    if (flPx[i] < 86 && flPx[i] + 24 > 66 && (flY < flGap[i] - 32 || flY + 12 > flGap[i] + 32)) s_over = true;
                }
            }
            for (int i = 0; i < 2; ++i) {
                c.rect(flPx[i], 24, 24, flGap[i] - 56, kMint);
                c.rect(flPx[i], flGap[i] + 32, 24, 208 - flGap[i] - 32, kMint);
            }
            c.rect(66, static_cast<int>(flY), 18, 14, kAmber);
            break;
        }
        case GameId::GAME_2048: {
            for (int r = 0; r < 4; ++r) for (int cl = 0; cl < 4; ++cl) {
                int v = g2048[r][cl];
                uint16_t bg = (v == 0) ? kCard : (v <= 4 ? kViolet : (v <= 32 ? kCyan : kAmber));
                c.rect(64 + cl * 48, 34 + r * 48, 44, 44, bg);
                if (v) { char b[8]; snprintf(b, sizeof(b), "%d", v); c.txtC(86 + cl * 48, 52 + r * 48, b, v <= 4 ? kPearl : kBg, 1); }
            }
            break;
        }
        case GameId::BREAKER: {
            if (!s_over) {
                brBx += brVx; brBy += brVy;
                if (brBx < 4 || brBx > 312) brVx = -brVx;
                if (brBy < 28) brVy = -brVy;
                if (brBy > 206 && brBy < 218 && brBx >= brPadX && brBx <= brPadX + 60) brVy = -std::abs(brVy);
                if (brBy > 232) s_over = true;
                for (int r = 0; r < 4; ++r) for (int cl = 0; cl < 8; ++cl) {
                    if (!brWall[r][cl]) continue;
                    int bx = 12 + cl * 38, by = 36 + r * 18;
                    if (brBx >= bx && brBx <= bx + 34 && brBy >= by && brBy <= by + 14) {
                        brWall[r][cl] = 0; brVy = -brVy; s_score += 10; saveScore(GameId::BREAKER, s_score);
                    }
                }
            }
            static const uint16_t kRowC[4] = {kRose, kAmber, kCyan, kMint};
            for (int r = 0; r < 4; ++r) for (int cl = 0; cl < 8; ++cl) if (brWall[r][cl]) c.rect(12 + cl * 38, 36 + r * 18, 34, 14, kRowC[r]);
            c.rect(brPadX, 212, 60, 8, kPearl);
            c.rect(static_cast<int>(brBx), static_cast<int>(brBy), 6, 6, kCyan);
            break;
        }
        case GameId::INVADERS: {
            if (!s_over && (nowMs - s_lastStep) >= 180) {
                s_lastStep = nowMs;
                ivOx += ivDir * 8;
                if (ivOx < 8 || ivOx > 64) { ivDir = -ivDir; ivOy += 8; }
                if (ivOy > 150) s_over = true;
            }
            if (ivShot) {
                ivBy -= 9;
                if (ivBy < 26) ivShot = false;
                for (int r = 0; r < 3; ++r) for (int cl = 0; cl < 8; ++cl) {
                    if (!ivAliens[r][cl]) continue;
                    int ax = ivOx + cl * 30, ay = ivOy + r * 20;
                    if (ivShot && ivBx >= ax && ivBx <= ax + 18 && ivBy >= ay && ivBy <= ay + 12) {
                        ivAliens[r][cl] = 0; ivShot = false; s_score += 20; saveScore(GameId::INVADERS, s_score);
                    }
                }
            }
            for (int r = 0; r < 3; ++r) for (int cl = 0; cl < 8; ++cl) if (ivAliens[r][cl]) c.rect(ivOx + cl * 30, ivOy + r * 20, 18, 12, kRose);
            c.rect(ivX, 212, 20, 10, kCyan);
            if (ivShot) c.rect(ivBx, ivBy, 3, 8, kAmber);
            break;
        }
        case GameId::MEMORY: {
            if (mmLockUntil && static_cast<int>(nowMs) >= mmLockUntil) {
                mmState[mmFirst] = mmState[mmSecond] = 0; mmFirst = mmSecond = -1; mmLockUntil = 0;
            }
            for (int i = 0; i < 16; ++i) {
                int x = 56 + (i % 4) * 52, y = 32 + (i / 4) * 49;
                uint16_t bg = (mmState[i] == 2) ? kMint : (mmState[i] == 1 ? kViolet : kCard);
                c.rect(x, y, 46, 43, bg);
                if (i == mmCur) c.box(x, y, 46, 43, kCyan);
                if (mmState[i]) { char b[4]; snprintf(b, sizeof(b), "%d", mmVal[i] + 1); c.txtC(x + 23, y + 16, b, kPearl, 2); }
            }
            break;
        }
        case GameId::TICTACTOE: {
            for (int i = 0; i < 9; ++i) {
                int x = 70 + (i % 3) * 60, y = 38 + (i / 3) * 60;
                c.rect(x + 2, y + 2, 56, 56, kCard);
                if (i == tttCur) c.box(x + 2, y + 2, 56, 56, kCyan);
                if (ttt[i] == 1) c.txtC(x + 30, y + 20, "X", kCyan, 3);
                else if (ttt[i] == 2) c.txtC(x + 30, y + 20, "O", kRose, 3);
            }
            break;
        }
        case GameId::RUNNER: {
            if (!s_over) {
                rnVy += 0.65f; rnY += rnVy;
                if (rnY > 180) { rnY = 180; rnVy = 0; }
                rnObsX -= 5;
                if (rnObsX < -20) { rnObsX = 320; rnObsH = 18 + (esp_random() % 20); s_score++; saveScore(GameId::RUNNER, s_score); }
                if (rnObsX < 74 && rnObsX + 16 > 56 && rnY + 22 > 202 - rnObsH) s_over = true;
            }
            c.rect(0, 202, 320, 4, kLav);
            c.rect(56, static_cast<int>(rnY), 18, 22, kCyan);
            c.rect(rnObsX, 202 - rnObsH, 16, rnObsH, kRose);
            break;
        }
        case GameId::RHYTHM: {
            if (!s_over && (nowMs - s_lastStep) >= 650) {
                s_lastStep = nowMs;
                for (auto& n : ryNotes) if (!n.on) { n.on = true; n.lane = esp_random() % 4; n.y = 26; break; }
            }
            static const uint16_t kLC[4] = {kCyan, kViolet, kRose, kMint};
            for (int l = 0; l < 4; ++l) { c.box(l * 80 + 4, 182, 72, 24, kLC[l]); }
            for (auto& n : ryNotes) {
                if (!n.on) continue;
                n.y += 4;
                if (n.y > 224) { n.on = false; ryCombo = 0; }
                c.rect(n.lane * 80 + 16, n.y, 48, 12, kLC[n.lane]);
            }
            break;
        }
        case GameId::SIMON: {
            if (smShowing && (nowMs - smTimer) >= 500) {
                smTimer = nowMs;
                if (smShowIdx < smLen) { smFlash = smSeq[smShowIdx++]; }
                else { smFlash = -1; smShowing = false; }
            } else if (!smShowing && smFlash >= 0 && (nowMs - smTimer) >= 220) smFlash = -1;
            const uint16_t kSC[4] = {kCyan, kAmber, kRose, kMint};
            const int px[4] = {36, 170, 170, 36}, py[4] = {44, 44, 134, 134};
            for (int i = 0; i < 4; ++i) {
                c.rect(px[i], py[i], 114, 78, smFlash == i ? kPearl : kSC[i]);
                c.box(px[i], py[i], 114, 78, kBg);
            }
            break;
        }
        case GameId::RACING: {
            if (!s_over) {
                for (int i = 0; i < 3; ++i) {
                    rcObsY[i] += 5;
                    if (rcObsY[i] > 236) { rcObsY[i] = -30; rcObsX[i] = esp_random() % 3; s_score++; saveScore(GameId::RACING, s_score); }
                    if (rcObsX[i] == rcLane && rcObsY[i] > 168 && rcObsY[i] < 216) s_over = true;
                }
            }
            c.rect(70, 22, 180, 218, kCard);
            c.rect(130, 22, 2, 218, kLav); c.rect(190, 22, 2, 218, kLav);
            for (int i = 0; i < 3; ++i) c.rect(86 + rcObsX[i] * 60, rcObsY[i], 28, 36, kRose);
            c.rect(86 + rcLane * 60, 182, 28, 36, kCyan);
            break;
        }
        case GameId::CHESS: {
            static const char* kSym = ".PNBRQK";
            for (int r = 0; r < 8; ++r) for (int cl = 0; cl < 8; ++cl) {
                int x = 64 + cl * 24, y = 28 + r * 24;
                uint16_t sq = ((r + cl) % 2 == 0) ? rgb565(68, 52, 108) : rgb565(34, 24, 62);
                c.rect(x, y, 24, 24, sq);
                if (r == chSelR && cl == chSelC) c.box(x, y, 24, 24, kAmber);
                if (r == chCurR && cl == chCurC) c.box(x + 1, y + 1, 22, 22, kCyan);
                int8_t p = chBoard[r][cl];
                if (p) {
                    char s[2] = {kSym[std::abs(p)], '\0'};
                    c.txtC(x + 12, y + 8, s, p > 0 ? kPearl : kRose, 1);
                }
            }
            break;
        }
        case GameId::SUDOKU: {
            for (int r = 0; r < 9; ++r) for (int cl = 0; cl < 9; ++cl) {
                int x = 64 + cl * 21, y = 28 + r * 21;
                c.rect(x, y, 20, 20, skFix[r][cl] ? rgb565(46, 36, 82) : kCard);
                if (r == skR && cl == skC) c.box(x, y, 20, 20, kCyan);
                if (skVal[r][cl]) {
                    char s[2] = {static_cast<char>('0' + skVal[r][cl]), '\0'};
                    c.txtC(x + 10, y + 6, s, skFix[r][cl] ? kPearl : kMint, 1);
                }
            }
            break;
        }
        default: break;
    }
    if (s_over) drawGameOver(c, s_game == GameId::TICTACTOE ? (tttWinner == 1 ? "YOU WIN!" : (tttWinner == 2 ? "BOT WINS" : "DRAW")) : "GAME OVER");
}

}  // namespace nasha::arcade
