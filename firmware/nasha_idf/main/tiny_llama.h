#pragma once

#include <stddef.h>
#include <stdint.h>
#include <string>

namespace nasha::tiny_llama {

// Initializes /llm SPIFFS mount (lazy-loads weights into PSRAM on first story request
// so boot time stays instant and idle RAM stays low).
bool init();
bool isModelAvailable();
bool isGenerating();
void stop();

// Callback invoked for each generated token (and periodically yields CPU so audio/display stay smooth).
using TokenCallback = void(*)(const char* piece, const char* fullSoFar, void* userCtx);

// Runs Karpathy llama2.c (stories260K.bin + tok512.bin) 100% locally in PSRAM.
// Returns the generated story text and sets outTokPerSec if non-null.
std::string generate(
    const char* prompt = "Once upon a time",
    int maxTokens = 96,
    float temperature = 0.85f,
    float topp = 0.9f,
    TokenCallback cb = nullptr,
    void* userCtx = nullptr,
    float* outTokPerSec = nullptr
);

}  // namespace nasha::tiny_llama
