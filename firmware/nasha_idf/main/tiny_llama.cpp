#include "tiny_llama.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_partition.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

namespace nasha::tiny_llama {

static const char* TAG = "nasha_llm";

struct __attribute__((packed)) PackHeader {
    char magic[4];
    uint32_t modelOffset;
    uint32_t modelSize;
    uint32_t tokOffset;
    uint32_t tokSize;
};

struct Config {
    int dim;
    int hidden_dim;
    int n_layers;
    int n_heads;
    int n_kv_heads;
    int vocab_size;
    int seq_len;
};

struct TransformerWeights {
    const float* token_embedding_table;
    const float* rms_att_weight;
    const float* rms_ffn_weight;
    const float* wq;
    const float* wk;
    const float* wv;
    const float* wo;
    const float* w1;
    const float* w2;
    const float* w3;
    const float* rms_final_weight;
    const float* wcls;
};

struct RunState {
    float* x;
    float* xb;
    float* xb2;
    float* hb;
    float* hb2;
    float* q;
    float* k;
    float* v;
    float* att;
    float* logits;
    float* key_cache;
    float* value_cache;
};

struct ProbIndex {
    float prob;
    int index;
};

static bool s_mapped = false;
static bool s_loaded = false;
static volatile bool s_generating = false;
static volatile bool s_stopFlag = false;

static const esp_partition_t* s_part = nullptr;
static esp_partition_mmap_handle_t s_mmapHandle = 0;
static const uint8_t* s_mmapBase = nullptr;
static PackHeader s_hdr = {};

static Config s_cfg = {};
static TransformerWeights s_w = {};
static RunState s_st = {};
static ProbIndex* s_probIdx = nullptr;

static char** s_vocab = nullptr;
static float* s_vocabScores = nullptr;
static int s_maxTokLen = 0;
static unsigned char s_bytePieces[512];
static uint64_t s_rngState = 0x123456789ABCDEF0ULL;

static inline float* psAllocF(size_t n) {
    return static_cast<float*>(heap_caps_calloc(n, sizeof(float), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
}

static bool mapPartitionOnce() {
    if (s_mapped) return true;
    s_part = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_ANY, "llm");
    if (!s_part) {
        ESP_LOGW(TAG, "Partition 'llm' not found");
        return false;
    }
    const void* rawPtr = nullptr;
    esp_err_t err = esp_partition_mmap(s_part, 0, s_part->size, ESP_PARTITION_MMAP_DATA, &rawPtr, &s_mmapHandle);
    if (err != ESP_OK || !rawPtr) {
        ESP_LOGE(TAG, "esp_partition_mmap(llm) failed: %s", esp_err_to_name(err));
        return false;
    }
    s_mmapBase = static_cast<const uint8_t*>(rawPtr);
    std::memcpy(&s_hdr, s_mmapBase, sizeof(s_hdr));
    if (std::memcmp(s_hdr.magic, "NLLM", 4) != 0 ||
        s_hdr.modelOffset + s_hdr.modelSize > s_part->size ||
        s_hdr.tokOffset + s_hdr.tokSize > s_part->size ||
        s_hdr.modelSize <= sizeof(Config) || s_hdr.tokSize <= 4) {
        ESP_LOGW(TAG, "Invalid NLLM header in 'llm' partition");
        esp_partition_munmap(s_mmapHandle);
        s_mmapBase = nullptr;
        return false;
    }
    s_mapped = true;
    ESP_LOGI(TAG, "llm XIP mapped: model=%u B tok=%u B (0 B PSRAM for weights)",
             static_cast<unsigned>(s_hdr.modelSize), static_cast<unsigned>(s_hdr.tokSize));
    return true;
}

static bool loadModelAndTokenizer() {
    if (s_loaded) return true;
    if (!mapPartitionOnce()) return false;

    const uint8_t* modelBytes = s_mmapBase + s_hdr.modelOffset;
    std::memcpy(&s_cfg, modelBytes, sizeof(Config));
    bool sharedWeights = s_cfg.vocab_size > 0;
    if (s_cfg.vocab_size < 0) s_cfg.vocab_size = -s_cfg.vocab_size;

    // Keep runtime KV cache compact (192 tokens = ~240 KB PSRAM) so audio/display stay happy
    if (s_cfg.seq_len > 192) s_cfg.seq_len = 192;

    int headSize = s_cfg.dim / s_cfg.n_heads;
    int kvDim = (s_cfg.dim * s_cfg.n_kv_heads) / s_cfg.n_heads;
    uint64_t nLayers = static_cast<uint64_t>(s_cfg.n_layers);
    const float* ptr = reinterpret_cast<const float*>(modelBytes + sizeof(Config));
    s_w.token_embedding_table = ptr; ptr += static_cast<size_t>(s_cfg.vocab_size) * s_cfg.dim;
    s_w.rms_att_weight = ptr;        ptr += nLayers * s_cfg.dim;
    s_w.wq = ptr;                    ptr += nLayers * s_cfg.dim * (s_cfg.n_heads * headSize);
    s_w.wk = ptr;                    ptr += nLayers * s_cfg.dim * (s_cfg.n_kv_heads * headSize);
    s_w.wv = ptr;                    ptr += nLayers * s_cfg.dim * (s_cfg.n_kv_heads * headSize);
    s_w.wo = ptr;                    ptr += nLayers * (s_cfg.n_heads * headSize) * s_cfg.dim;
    s_w.rms_ffn_weight = ptr;        ptr += nLayers * s_cfg.dim;
    s_w.w1 = ptr;                    ptr += nLayers * s_cfg.dim * s_cfg.hidden_dim;
    s_w.w2 = ptr;                    ptr += nLayers * s_cfg.hidden_dim * s_cfg.dim;
    s_w.w3 = ptr;                    ptr += nLayers * s_cfg.dim * s_cfg.hidden_dim;
    s_w.rms_final_weight = ptr;      ptr += s_cfg.dim;
    s_w.wcls = sharedWeights ? s_w.token_embedding_table : ptr;

    s_st.x = psAllocF(s_cfg.dim);
    s_st.xb = psAllocF(s_cfg.dim);
    s_st.xb2 = psAllocF(s_cfg.dim);
    s_st.hb = psAllocF(s_cfg.hidden_dim);
    s_st.hb2 = psAllocF(s_cfg.hidden_dim);
    s_st.q = psAllocF(s_cfg.dim);
    s_st.k = psAllocF(kvDim);
    s_st.v = psAllocF(kvDim);
    s_st.att = psAllocF(static_cast<size_t>(s_cfg.n_heads) * s_cfg.seq_len);
    s_st.logits = psAllocF(s_cfg.vocab_size);
    s_st.key_cache = psAllocF(static_cast<size_t>(s_cfg.n_layers) * s_cfg.seq_len * kvDim);
    s_st.value_cache = psAllocF(static_cast<size_t>(s_cfg.n_layers) * s_cfg.seq_len * kvDim);
    s_probIdx = static_cast<ProbIndex*>(heap_caps_malloc(static_cast<size_t>(s_cfg.vocab_size) * sizeof(ProbIndex), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));

    if (!s_st.x || !s_st.xb || !s_st.xb2 || !s_st.hb || !s_st.hb2 ||
        !s_st.q || !s_st.k || !s_st.v || !s_st.att || !s_st.logits ||
        !s_st.key_cache || !s_st.value_cache || !s_probIdx) {
        ESP_LOGE(TAG, "PSRAM OOM allocating RunState (free=%u B)",
                 static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_SPIRAM)));
        return false;
    }

    // Parse tokenizer directly from XIP flash buffer
    for (int i = 0; i < 256; ++i) {
        s_bytePieces[i * 2] = static_cast<unsigned char>(i);
        s_bytePieces[i * 2 + 1] = '\0';
    }
    const uint8_t* tp = s_mmapBase + s_hdr.tokOffset;
    const uint8_t* tEnd = tp + s_hdr.tokSize;
    std::memcpy(&s_maxTokLen, tp, sizeof(int));
    tp += sizeof(int);

    s_vocab = static_cast<char**>(heap_caps_malloc(static_cast<size_t>(s_cfg.vocab_size) * sizeof(char*), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    s_vocabScores = psAllocF(s_cfg.vocab_size);
    if (!s_vocab || !s_vocabScores) return false;

    for (int i = 0; i < s_cfg.vocab_size; ++i) {
        if (tp + sizeof(float) + sizeof(int) > tEnd) return false;
        std::memcpy(&s_vocabScores[i], tp, sizeof(float));
        tp += sizeof(float);
        int len = 0;
        std::memcpy(&len, tp, sizeof(int));
        tp += sizeof(int);
        if (len < 0 || len > 128 || tp + len > tEnd) return false;
        s_vocab[i] = static_cast<char*>(heap_caps_malloc(static_cast<size_t>(len) + 1, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
        if (!s_vocab[i]) return false;
        if (len > 0) std::memcpy(s_vocab[i], tp, static_cast<size_t>(len));
        s_vocab[i][len] = '\0';
        tp += len;
    }
    s_loaded = true;
    ESP_LOGI(TAG, "llama2.c XIP READY: dim=%d h=%d layers=%d heads=%d kv=%d vocab=%d seq=%d (PSRAM free=%u B)",
             s_cfg.dim, s_cfg.hidden_dim, s_cfg.n_layers, s_cfg.n_heads, s_cfg.n_kv_heads,
             s_cfg.vocab_size, s_cfg.seq_len, static_cast<unsigned>(heap_caps_get_free_size(MALLOC_CAP_SPIRAM)));
    return true;
}

static void rmsnorm(float* o, const float* x, const float* w, int size) {
    float ss = 0.0f;
    for (int j = 0; j < size; ++j) ss += x[j] * x[j];
    ss = 1.0f / std::sqrt(ss / static_cast<float>(size) + 1e-5f);
    for (int j = 0; j < size; ++j) o[j] = w[j] * (ss * x[j]);
}

static void softmax(float* x, int size) {
    float maxv = x[0];
    for (int i = 1; i < size; ++i) if (x[i] > maxv) maxv = x[i];
    float sum = 0.0f;
    for (int i = 0; i < size; ++i) {
        x[i] = std::exp(x[i] - maxv);
        sum += x[i];
    }
    for (int i = 0; i < size; ++i) x[i] /= sum;
}

static void matmul(float* xout, const float* x, const float* w, int n, int d) {
    for (int i = 0; i < d; ++i) {
        float val = 0.0f;
        const float* row = w + static_cast<size_t>(i) * n;
        for (int j = 0; j < n; ++j) val += row[j] * x[j];
        xout[i] = val;
    }
}

static float* forward(int token, int pos) {
    const int dim = s_cfg.dim;
    const int kvDim = (dim * s_cfg.n_kv_heads) / s_cfg.n_heads;
    const int kvMul = s_cfg.n_heads / s_cfg.n_kv_heads;
    const int hidden = s_cfg.hidden_dim;
    const int headSize = dim / s_cfg.n_heads;

    std::memcpy(s_st.x, s_w.token_embedding_table + static_cast<size_t>(token) * dim, static_cast<size_t>(dim) * sizeof(float));

    for (int l = 0; l < s_cfg.n_layers; ++l) {
        rmsnorm(s_st.xb, s_st.x, s_w.rms_att_weight + l * dim, dim);

        int loff = l * s_cfg.seq_len * kvDim;
        s_st.k = s_st.key_cache + loff + pos * kvDim;
        s_st.v = s_st.value_cache + loff + pos * kvDim;

        matmul(s_st.q, s_st.xb, s_w.wq + static_cast<size_t>(l) * dim * dim, dim, dim);
        matmul(s_st.k, s_st.xb, s_w.wk + static_cast<size_t>(l) * dim * kvDim, dim, kvDim);
        matmul(s_st.v, s_st.xb, s_w.wv + static_cast<size_t>(l) * dim * kvDim, dim, kvDim);

        // RoPE relative positional encoding
        for (int i = 0; i < dim; i += 2) {
            int headDim = i % headSize;
            float freq = 1.0f / std::pow(10000.0f, static_cast<float>(headDim) / static_cast<float>(headSize));
            float val = static_cast<float>(pos) * freq;
            float fcr = std::cos(val);
            float fci = std::sin(val);
            int rotn = (i < kvDim) ? 2 : 1;
            for (int v = 0; v < rotn; ++v) {
                float* vec = (v == 0) ? s_st.q : s_st.k;
                float v0 = vec[i], v1 = vec[i + 1];
                vec[i]     = v0 * fcr - v1 * fci;
                vec[i + 1] = v0 * fci + v1 * fcr;
            }
        }

        // Multihead attention
        float invSqrtH = 1.0f / std::sqrt(static_cast<float>(headSize));
        for (int h = 0; h < s_cfg.n_heads; ++h) {
            float* q = s_st.q + h * headSize;
            float* att = s_st.att + h * s_cfg.seq_len;
            for (int t = 0; t <= pos; ++t) {
                float* k = s_st.key_cache + loff + t * kvDim + (h / kvMul) * headSize;
                float score = 0.0f;
                for (int i = 0; i < headSize; ++i) score += q[i] * k[i];
                att[t] = score * invSqrtH;
            }
            softmax(att, pos + 1);
            float* xb = s_st.xb + h * headSize;
            std::memset(xb, 0, static_cast<size_t>(headSize) * sizeof(float));
            for (int t = 0; t <= pos; ++t) {
                float* v = s_st.value_cache + loff + t * kvDim + (h / kvMul) * headSize;
                float a = att[t];
                for (int i = 0; i < headSize; ++i) xb[i] += a * v[i];
            }
        }

        matmul(s_st.xb2, s_st.xb, s_w.wo + static_cast<size_t>(l) * dim * dim, dim, dim);
        for (int i = 0; i < dim; ++i) s_st.x[i] += s_st.xb2[i];

        rmsnorm(s_st.xb, s_st.x, s_w.rms_ffn_weight + l * dim, dim);
        matmul(s_st.hb, s_st.xb, s_w.w1 + static_cast<size_t>(l) * dim * hidden, dim, hidden);
        matmul(s_st.hb2, s_st.xb, s_w.w3 + static_cast<size_t>(l) * dim * hidden, dim, hidden);
        for (int i = 0; i < hidden; ++i) {
            float val = s_st.hb[i];
            val *= (1.0f / (1.0f + std::exp(-val)));
            s_st.hb[i] = val * s_st.hb2[i];
        }
        matmul(s_st.xb, s_st.hb, s_w.w2 + static_cast<size_t>(l) * dim * hidden, hidden, dim);
        for (int i = 0; i < dim; ++i) s_st.x[i] += s_st.xb[i];
    }

    rmsnorm(s_st.x, s_st.x, s_w.rms_final_weight, dim);
    matmul(s_st.logits, s_st.x, s_w.wcls, dim, s_cfg.vocab_size);
    return s_st.logits;
}

static int findToken(const char* str) {
    for (int i = 0; i < s_cfg.vocab_size; ++i) {
        if (std::strcmp(str, s_vocab[i]) == 0) return i;
    }
    return -1;
}

static int encode(const char* text, int* outToks, int maxOut) {
    if (!text || maxOut <= 0) return 0;
    int n = 0;
    outToks[n++] = 1; // BOS
    char buf[160];
    for (const char* p = text; *p && n < maxOut; ++p) {
        int id = findToken(std::string(1, *p).c_str());
        if (id != -1) outToks[n++] = id;
        else outToks[n++] = static_cast<unsigned char>(*p) + 3;
    }
    // Greedy BPE merge passes
    while (n >= 2) {
        float bestScore = -1e10f;
        int bestId = -1, bestIdx = -1;
        for (int i = 0; i < n - 1; ++i) {
            snprintf(buf, sizeof(buf), "%s%s", s_vocab[outToks[i]], s_vocab[outToks[i + 1]]);
            int id = findToken(buf);
            if (id != -1 && s_vocabScores[id] > bestScore) {
                bestScore = s_vocabScores[id];
                bestId = id;
                bestIdx = i;
            }
        }
        if (bestIdx == -1) break;
        outToks[bestIdx] = bestId;
        for (int i = bestIdx + 1; i < n - 1; ++i) outToks[i] = outToks[i + 1];
        --n;
    }
    return n;
}

static const char* decodeTok(int prevTok, int tok) {
    const char* piece = s_vocab[tok];
    if (prevTok == 1 && piece[0] == ' ') piece++;
    unsigned char byteVal = 0;
    if (std::sscanf(piece, "<0x%02hhX>", &byteVal) == 1) {
        return reinterpret_cast<const char*>(s_bytePieces + byteVal * 2);
    }
    return piece;
}

static float randF32() {
    s_rngState ^= s_rngState >> 12;
    s_rngState ^= s_rngState << 25;
    s_rngState ^= s_rngState >> 27;
    uint32_t r = static_cast<uint32_t>((s_rngState * 0x2545F4914F6CDD1DULL) >> 32);
    return static_cast<float>(r >> 8) / 16777216.0f;
}

static int sampleTopP(float* logits, float temp, float topp) {
    int n = s_cfg.vocab_size;
    if (temp <= 0.01f) {
        int best = 0;
        for (int i = 1; i < n; ++i) if (logits[i] > logits[best]) best = i;
        return best;
    }
    for (int i = 0; i < n; ++i) logits[i] /= temp;
    softmax(logits, n);
    float cutoff = (1.0f - topp) / static_cast<float>(n - 1);
    int n0 = 0;
    for (int i = 0; i < n; ++i) {
        if (logits[i] >= cutoff) s_probIdx[n0++] = {logits[i], i};
    }
    std::sort(s_probIdx, s_probIdx + n0, [](const ProbIndex& a, const ProbIndex& b) {
        return a.prob > b.prob;
    });
    float cum = 0.0f;
    int last = n0 - 1;
    for (int i = 0; i < n0; ++i) {
        cum += s_probIdx[i].prob;
        if (cum > topp) { last = i; break; }
    }
    float r = randF32() * cum;
    float cdf = 0.0f;
    for (int i = 0; i <= last; ++i) {
        cdf += s_probIdx[i].prob;
        if (r < cdf) return s_probIdx[i].index;
    }
    return s_probIdx[last].index;
}

bool init() {
    s_rngState = static_cast<uint64_t>(esp_timer_get_time()) ^ 0xA5A55A5A33221100ULL;
    return mapPartitionOnce();
}

bool isModelAvailable() {
    return mapPartitionOnce();
}

bool isGenerating() { return s_generating; }
void stop() { s_stopFlag = true; }

std::string generate(
    const char* prompt,
    int maxTokens,
    float temperature,
    float topp,
    TokenCallback cb,
    void* userCtx,
    float* outTokPerSec
) {
    if (s_generating) return "";
    if (!loadModelAndTokenizer()) return "LLM model missing in /llm";

    s_generating = true;
    s_stopFlag = false;
    s_rngState ^= static_cast<uint64_t>(esp_timer_get_time());

    const int steps = std::min(std::max(maxTokens, 16), s_cfg.seq_len - 1);
    int promptToks[64];
    int nPrompt = encode((prompt && prompt[0]) ? prompt : "Once upon a time", promptToks, 64);
    if (nPrompt < 1) { promptToks[0] = 1; nPrompt = 1; }

    std::string out = (prompt && prompt[0]) ? prompt : "Once upon a time";
    int token = promptToks[0];
    int genCount = 0;
    int64_t t0Us = esp_timer_get_time();

    for (int pos = 0; pos < steps && !s_stopFlag; ++pos) {
        float* logits = forward(token, pos);
        int next = (pos < nPrompt - 1) ? promptToks[pos + 1] : sampleTopP(logits, temperature, topp);
        if (next == 1 && pos >= nPrompt - 1) break; // BOS/EOS boundary
        if (pos >= nPrompt - 1) {
            const char* piece = decodeTok(token, next);
            if (piece && piece[0]) {
                out += piece;
                ++genCount;
                if (cb) cb(piece, out.c_str(), userCtx);
            }
        }
        token = next;
        // Yield every token so MAX98357A audio, display, and touch stay buttery responsive
        vTaskDelay(1);
    }

    int64_t elapsedUs = esp_timer_get_time() - t0Us;
    float tps = (elapsedUs > 0 && genCount > 0)
        ? (static_cast<float>(genCount) * 1000000.0f / static_cast<float>(elapsedUs))
        : 0.0f;
    if (outTokPerSec) *outTokPerSec = tps;
    s_generating = false;
    ESP_LOGI(TAG, "Story done: %d tokens in %.2fs (%.1f tok/s)", genCount, elapsedUs / 1e6, tps);
    return out;
}

}  // namespace nasha::tiny_llama
