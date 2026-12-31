#pragma once

#include <stdint.h>

namespace nasha::arcade {

enum class GameId : uint8_t {
    NONE = 0,
    SNAKE,
    TETRIS,
    FLAPPY,
    GAME_2048,
    BREAKER,
    INVADERS,
    MEMORY,
    TICTACTOE,
    RUNNER,
    RHYTHM,
    SIMON,
    RACING,
    CHESS,
    SUDOKU
};

enum class Input : uint8_t {
    UP,
    DOWN,
    LEFT,
    RIGHT,
    ACTION,
    BACK
};

void init();
bool isActive();
GameId getActiveGame();
const char* getGameName(GameId g);
uint32_t getHighScore(GameId g);

void launch(GameId g);
void exitGame();
void handleInput(Input in);
void handleTap(int x, int y);
void tickAndRender(uint16_t* fb, uint16_t w, uint16_t h, uint32_t nowMs);

}  // namespace nasha::arcade
