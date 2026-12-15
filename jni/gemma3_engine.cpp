#include "gemma3_engine.hpp"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <fcntl.h>
#include <fstream>
#include <numeric>
#include <random>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace whyllm {

namespace {

inline float bf16_to_f32(uint16_t b) {
    uint32_t u = static_cast<uint32_t>(b) << 16;
    float f;
    std::memcpy(&f, &u, sizeof(float));
    return f;
}

// 輕量 safetensors JSON 標頭解析器（只取每個張量的 data_offsets[0]）
struct TensorSpan {
    size_t start = 0;
    size_t end = 0;
};

std::unordered_map<std::string, TensorSpan> parse_safetensors_header(const char* json, size_t len) {
    std::unordered_map<std::string, TensorSpan> map;
    size_t i = 0;
    auto skip_ws = [&]() {
        while (i < len && (json[i] == ' ' || json[i] == '\n' || json[i] == '\r' || json[i] == '\t')) i++;
    };
    auto read_str = [&]() -> std::string {
        skip_ws();
        if (i >= len || json[i] != '"') return "";
        i++;
        std::string out;
        while (i < len && json[i] != '"') {
            if (json[i] == '\\' && i + 1 < len) {
                i++;
            }
            out.push_back(json[i++]);
        }
        if (i < len && json[i] == '"') i++;
        return out;
    };
    auto skip_value = [&]() {
        skip_ws();
        if (i >= len) return;
        if (json[i] == '"') {
            read_str();
        } else if (json[i] == '{' || json[i] == '[') {
            int depth = 0;
            bool in_str = false;
            while (i < len) {
                char c = json[i++];
                if (c == '"' && (i < 2 || json[i - 2] != '\\')) in_str = !in_str;
                else if (!in_str) {
                    if (c == '{' || c == '[') depth++;
                    else if (c == '}' || c == ']') {
                        depth--;
                        if (depth == 0) break;
                    }
                }
            }
        } else {
            while (i < len && json[i] != ',' && json[i] != '}' && json[i] != ']') i++;
        }
    };

    skip_ws();
    if (i >= len || json[i] != '{') return map;
    i++;
    while (i < len) {
        skip_ws();
        if (i >= len || json[i] == '}') break;
        std::string key = read_str();
        skip_ws();
        if (i < len && json[i] == ':') i++;
        skip_ws();
        if (key == "__metadata__" || i >= len || json[i] != '{') {
            skip_value();
        } else {
            i++; // '{'
            TensorSpan span{};
            while (i < len) {
                skip_ws();
                if (i >= len || json[i] == '}') { i++; break; }
                std::string fkey = read_str();
                skip_ws();
                if (i < len && json[i] == ':') i++;
                skip_ws();
                if (fkey == "data_offsets" && i < len && json[i] == '[') {
                    i++;
                    skip_ws();
                    span.start = std::strtoull(json + i, nullptr, 10);
                    while (i < len && json[i] != ',' && json[i] != ']') i++;
                    if (i < len && json[i] == ',') i++;
                    skip_ws();
                    span.end = std::strtoull(json + i, nullptr, 10);
                    while (i < len && json[i] != ']') i++;
                    if (i < len && json[i] == ']') i++;
                } else {
                    skip_value();
                }
                skip_ws();
                if (i < len && json[i] == ',') i++;
            }
            map[key] = span;
        }
        skip_ws();
        if (i < len && json[i] == ',') i++;
    }
    return map;
}

inline void rms_norm_gemma3(const float* x, const uint16_t* w_bf16, float* out, int n) {
    float ss = 0.0f;
    for (int i = 0; i < n; i++) ss += x[i] * x[i];
    float inv = 1.0f / std::sqrt(ss / static_cast<float>(n) + 1e-6f);
    for (int i = 0; i < n; i++) {
        out[i] = x[i] * inv * (1.0f + bf16_to_f32(w_bf16[i]));
    }
}

inline float gelu_tanh(float x) {
    constexpr float kSqrt2OverPi = 0.7978845608028654f;
    float c = kSqrt2OverPi * (x + 0.044715f * x * x * x);
    return 0.5f * x * (1.0f + std::tanh(c));
}

// 4-bit MLX Quantized MatVec（單列內積，已針對 group_size=64 預先算好 sum_x[g]）
inline float q4_dot_row(const uint32_t* w_row, const uint16_t* s_row, const uint16_t* b_row,
                        const float* x, const float* sum_x, int n_groups) {
    float total = 0.0f;
    for (int g = 0; g < n_groups; g++) {
        float sc = bf16_to_f32(s_row[g]);
        float bi = bf16_to_f32(b_row[g]);
        const uint32_t* wp = w_row + g * 8;
        const float* xp = x + g * 64;

#if defined(__ARM_NEON) || defined(__aarch64__)
        float32x4_t acc0 = vdupq_n_f32(0.0f);
        float32x4_t acc1 = vdupq_n_f32(0.0f);
        for (int u = 0; u < 8; u++) {
            uint32_t packed = wp[u];
            float q0[4] = {
                static_cast<float>(packed & 0xFu),
                static_cast<float>((packed >> 4) & 0xFu),
                static_cast<float>((packed >> 8) & 0xFu),
                static_cast<float>((packed >> 12) & 0xFu),
            };
            float q1[4] = {
                static_cast<float>((packed >> 16) & 0xFu),
                static_cast<float>((packed >> 20) & 0xFu),
                static_cast<float>((packed >> 24) & 0xFu),
                static_cast<float>((packed >> 28) & 0xFu),
            };
            acc0 = vmlaq_f32(acc0, vld1q_f32(q0), vld1q_f32(xp + u * 8));
            acc1 = vmlaq_f32(acc1, vld1q_f32(q1), vld1q_f32(xp + u * 8 + 4));
        }
        float32x4_t s4 = vaddq_f32(acc0, acc1);
        float dot = vaddvq_f32(s4);
#else
        float dot = 0.0f;
        for (int u = 0; u < 8; u++) {
            uint32_t packed = wp[u];
            const float* xu = xp + u * 8;
            dot += (packed & 0xFu) * xu[0]
                 + ((packed >> 4) & 0xFu) * xu[1]
                 + ((packed >> 8) & 0xFu) * xu[2]
                 + ((packed >> 12) & 0xFu) * xu[3]
                 + ((packed >> 16) & 0xFu) * xu[4]
                 + ((packed >> 20) & 0xFu) * xu[5]
                 + ((packed >> 24) & 0xFu) * xu[6]
                 + ((packed >> 28) & 0xFu) * xu[7];
        }
#endif
        total += sc * dot + bi * sum_x[g];
    }
    return total;
}

void matvec_q4(const Q4Tensor& t, const float* x, float* out, int n_threads = 4) {
    int n_groups = t.cols / 64;
    int stride_w = t.cols / 8;
    float sum_x[64]; // max cols = 2048 -> 32 groups
    for (int g = 0; g < n_groups; g++) {
        float s = 0.0f;
        const float* xp = x + g * 64;
        for (int i = 0; i < 64; i++) s += xp[i];
        sum_x[g] = s;
    }

    if (n_threads <= 1 || t.rows < 512) {
        for (int r = 0; r < t.rows; r++) {
            out[r] = q4_dot_row(t.weight + static_cast<size_t>(r) * stride_w,
                                t.scales + static_cast<size_t>(r) * n_groups,
                                t.biases + static_cast<size_t>(r) * n_groups,
                                x, sum_x, n_groups);
        }
        return;
    }

    std::vector<std::thread> workers;
    workers.reserve(n_threads);
    int chunk = (t.rows + n_threads - 1) / n_threads;
    for (int th = 0; th < n_threads; th++) {
        int r0 = th * chunk;
        int r1 = std::min(t.rows, r0 + chunk);
        if (r0 >= r1) break;
        workers.emplace_back([&, r0, r1]() {
            for (int r = r0; r < r1; r++) {
                out[r] = q4_dot_row(t.weight + static_cast<size_t>(r) * stride_w,
                                    t.scales + static_cast<size_t>(r) * n_groups,
                                    t.biases + static_cast<size_t>(r) * n_groups,
                                    x, sum_x, n_groups);
            }
        });
    }
    for (auto& w : workers) w.join();
}

void apply_rope(float* vec, int n_heads, int head_dim, const float* cos_p, const float* sin_p) {
    int half = head_dim / 2;
    for (int h = 0; h < n_heads; h++) {
        float* vh = vec + h * head_dim;
        for (int i = 0; i < half; i++) {
            float x1 = vh[i];
            float x2 = vh[i + half];
            float c = cos_p[i];
            float s = sin_p[i];
            vh[i] = x1 * c - x2 * s;
            vh[i + half] = x1 * s + x2 * c;
        }
    }
}

} // namespace

Gemma3Engine::~Gemma3Engine() {
    unload();
}

void Gemma3Engine::unload() {
    if (mapped_ptr_ != nullptr) {
        munmap(mapped_ptr_, mapped_size_);
        mapped_ptr_ = nullptr;
        mapped_size_ = 0;
    }
    if (fd_ >= 0) {
        close(fd_);
        fd_ = -1;
    }
    id_to_tok_.clear();
    tok_to_id_.clear();
}

bool Gemma3Engine::load(const std::string& safetensors_path, const std::string& vocab_bin_path, std::string& err_out) {
    unload();

    // 1. 載入精簡 262K 詞表 gemma3_vocab.bin
    {
        std::ifstream vf(vocab_bin_path, std::ios::binary);
        if (!vf) {
            err_out = "無法開啟詞表檔案: " + vocab_bin_path;
            return false;
        }
        uint32_t n_vocab = 0;
        vf.read(reinterpret_cast<char*>(&n_vocab), 4);
        if (n_vocab != VOCAB_SIZE) {
            err_out = "詞表大小不符: " + std::to_string(n_vocab);
            return false;
        }
        id_to_tok_.resize(n_vocab);
        tok_to_id_.reserve(n_vocab * 2);
        for (uint32_t i = 0; i < n_vocab; i++) {
            uint16_t slen = 0;
            vf.read(reinterpret_cast<char*>(&slen), 2);
            std::string s(slen, '\0');
            if (slen > 0) vf.read(&s[0], slen);
            id_to_tok_[i] = s;
            if (!s.empty() && tok_to_id_.find(s) == tok_to_id_.end()) {
                tok_to_id_[s] = static_cast<int>(i);
            }
        }
    }

    // 2. mmap safetensors
    fd_ = open(safetensors_path.c_str(), O_RDONLY);
    if (fd_ < 0) {
        err_out = "無法開啟 .safetensors 檔案";
        return false;
    }
    struct stat st{};
    if (fstat(fd_, &st) != 0 || st.st_size < 16) {
        err_out = "無效的 .safetensors 檔案大小";
        unload();
        return false;
    }
    mapped_size_ = static_cast<size_t>(st.st_size);
    mapped_ptr_ = mmap(nullptr, mapped_size_, PROT_READ, MAP_PRIVATE, fd_, 0);
    if (mapped_ptr_ == MAP_FAILED) {
        mapped_ptr_ = nullptr;
        err_out = "mmap 權重檔失敗";
        unload();
        return false;
    }

    const uint8_t* base = static_cast<const uint8_t*>(mapped_ptr_);
    uint64_t header_len = 0;
    std::memcpy(&header_len, base, 8);
    if (header_len == 0 || 8 + header_len >= mapped_size_) {
        err_out = "無效的 .safetensors 標頭長度";
        unload();
        return false;
    }

    auto spans = parse_safetensors_header(reinterpret_cast<const char*>(base + 8), static_cast<size_t>(header_len));
    const uint8_t* data_base = base + 8 + header_len;

    auto req_u16 = [&](const std::string& k) -> const uint16_t* {
        auto it = spans.find(k);
        if (it == spans.end()) { err_out = "缺少張量: " + k; return nullptr; }
        return reinterpret_cast<const uint16_t*>(data_base + it->second.start);
    };
    auto req_q4 = [&](const std::string& prefix, int rows, int cols, Q4Tensor& out) -> bool {
        auto iw = spans.find(prefix + ".weight");
        auto is = spans.find(prefix + ".scales");
        auto ib = spans.find(prefix + ".biases");
        if (iw == spans.end() || is == spans.end() || ib == spans.end()) {
            err_out = "缺少 4-bit 量化張量: " + prefix;
            return false;
        }
        out.weight = reinterpret_cast<const uint32_t*>(data_base + iw->second.start);
        out.scales = reinterpret_cast<const uint16_t*>(data_base + is->second.start);
        out.biases = reinterpret_cast<const uint16_t*>(data_base + ib->second.start);
        out.rows = rows;
        out.cols = cols;
        return true;
    };

    if (!req_q4("model.embed_tokens", VOCAB_SIZE, D, embed_tokens_)) { unload(); return false; }
    final_norm_ = req_u16("model.norm.weight");
    if (!final_norm_) { unload(); return false; }

    for (int l = 0; l < N_LAYERS; l++) {
        std::string p = "model.layers." + std::to_string(l) + ".";
        Gemma3Layer& L = layers_[l];
        L.is_global = ((l + 1) % 6 == 0); // layers 5, 11, 17
        L.input_ln = req_u16(p + "input_layernorm.weight");
        L.post_attn_ln = req_u16(p + "post_attention_layernorm.weight");
        L.pre_ff_ln = req_u16(p + "pre_feedforward_layernorm.weight");
        L.post_ff_ln = req_u16(p + "post_feedforward_layernorm.weight");
        L.q_norm = req_u16(p + "self_attn.q_norm.weight");
        L.k_norm = req_u16(p + "self_attn.k_norm.weight");
        if (!L.input_ln || !L.post_attn_ln || !L.pre_ff_ln || !L.post_ff_ln || !L.q_norm || !L.k_norm) {
            unload();
            return false;
        }
        if (!req_q4(p + "self_attn.q_proj", N_HEADS * HEAD_DIM, D, L.q_proj) ||
            !req_q4(p + "self_attn.k_proj", N_KV_HEADS * HEAD_DIM, D, L.k_proj) ||
            !req_q4(p + "self_attn.v_proj", N_KV_HEADS * HEAD_DIM, D, L.v_proj) ||
            !req_q4(p + "self_attn.o_proj", D, N_HEADS * HEAD_DIM, L.o_proj) ||
            !req_q4(p + "mlp.gate_proj", D_FF, D, L.gate_proj) ||
            !req_q4(p + "mlp.up_proj", D_FF, D, L.up_proj) ||
            !req_q4(p + "mlp.down_proj", D, D_FF, L.down_proj)) {
            unload();
            return false;
        }
    }

    // 3. 預計算 RoPE 表（local=10000, global=1000000）
    int half = HEAD_DIM / 2;
    rope_cos_local_.resize(MAX_SEQ * half);
    rope_sin_local_.resize(MAX_SEQ * half);
    rope_cos_global_.resize(MAX_SEQ * half);
    rope_sin_global_.resize(MAX_SEQ * half);
    for (int pos = 0; pos < MAX_SEQ; pos++) {
        for (int i = 0; i < half; i++) {
            double inv_l = 1.0 / std::pow(10000.0, (2.0 * i) / HEAD_DIM);
            double inv_g = 1.0 / std::pow(1000000.0, (2.0 * i) / HEAD_DIM);
            rope_cos_local_[pos * half + i] = static_cast<float>(std::cos(pos * inv_l));
            rope_sin_local_[pos * half + i] = static_cast<float>(std::sin(pos * inv_l));
            rope_cos_global_[pos * half + i] = static_cast<float>(std::cos(pos * inv_g));
            rope_sin_global_[pos * half + i] = static_cast<float>(std::sin(pos * inv_g));
        }
    }
    return true;
}

std::vector<int> Gemma3Engine::encode_text(const std::string& text) const {
    // 將 ASCII 空格轉為 SentencePiece ▁ (\xE2\x96\x81)
    std::string sp;
    sp.reserve(text.size() * 2);
    for (unsigned char c : text) {
        if (c == ' ') sp.append("\xE2\x96\x81");
        else sp.push_back(static_cast<char>(c));
    }

    std::vector<int> ids;
    size_t i = 0;
    size_t n = sp.size();
    while (i < n) {
        int hit = -1;
        size_t max_l = std::min(static_cast<size_t>(max_tok_bytes_), n - i);
        for (size_t L = max_l; L >= 1; L--) {
            auto it = tok_to_id_.find(sp.substr(i, L));
            if (it != tok_to_id_.end()) {
                hit = it->second;
                i += L;
                break;
            }
        }
        if (hit >= 0) {
            ids.push_back(hit);
        } else {
            // Byte fallback (<0x00>..<0xFF> -> 238..493)
            ids.push_back(238 + static_cast<unsigned char>(sp[i]));
            i++;
        }
    }
    return ids;
}

std::string Gemma3Engine::decode_tokens(const std::vector<int>& ids) const {
    std::string raw;
    for (int id : ids) {
        if (id < 0 || id >= VOCAB_SIZE) continue;
        if (id == BOS_ID || id == EOS_ID || id == START_TURN_ID || id == END_TURN_ID) continue;
        if (id >= 238 && id <= 493) {
            raw.push_back(static_cast<char>(id - 238));
        } else {
            const std::string& t = id_to_tok_[id];
            // 將 ▁ 轉回空白
            for (size_t p = 0; p < t.size(); ) {
                if (p + 2 < t.size() &&
                    static_cast<unsigned char>(t[p]) == 0xE2 &&
                    static_cast<unsigned char>(t[p + 1]) == 0x96 &&
                    static_cast<unsigned char>(t[p + 2]) == 0x81) {
                    raw.push_back(' ');
                    p += 3;
                } else {
                    raw.push_back(t[p++]);
                }
            }
        }
    }
    return raw;
}

void Gemma3Engine::forward_token(int token_id, int pos,
                                 std::vector<float>& k_cache, std::vector<float>& v_cache,
                                 std::vector<float>& logits_out, bool compute_logits) {
    float x[D];
    // 1. Dequantize embedding row + scale by sqrt(D)
    const int n_groups = D / 64; // 10
    const int stride_w = D / 8;  // 80
    const uint32_t* ew = embed_tokens_.weight + static_cast<size_t>(token_id) * stride_w;
    const uint16_t* es = embed_tokens_.scales + static_cast<size_t>(token_id) * n_groups;
    const uint16_t* eb = embed_tokens_.biases + static_cast<size_t>(token_id) * n_groups;
    const float emb_scale = std::sqrt(static_cast<float>(D));
    for (int g = 0; g < n_groups; g++) {
        float sc = bf16_to_f32(es[g]);
        float bi = bf16_to_f32(eb[g]);
        for (int u = 0; u < 8; u++) {
            uint32_t p = ew[g * 8 + u];
            for (int k = 0; k < 8; k++) {
                float q = static_cast<float>((p >> (4 * k)) & 0xFu);
                x[g * 64 + u * 8 + k] = (q * sc + bi) * emb_scale;
            }
        }
    }

    float xn[D];
    float q[N_HEADS * HEAD_DIM];
    float k[HEAD_DIM];
    float v[HEAD_DIM];
    float attn_out[N_HEADS * HEAD_DIM];
    float proj[D];
    float gate[D_FF];
    float up[D_FF];
    float scores[MAX_SEQ];

    const float attn_scale = 1.0f / std::sqrt(static_cast<float>(HEAD_DIM)); // 1/16
    const int half = HEAD_DIM / 2;

    for (int l = 0; l < N_LAYERS; l++) {
        const Gemma3Layer& L = layers_[l];
        rms_norm_gemma3(x, L.input_ln, xn, D);

        matvec_q4(L.q_proj, xn, q, 2);
        matvec_q4(L.k_proj, xn, k, 1);
        matvec_q4(L.v_proj, xn, v, 1);

        for (int h = 0; h < N_HEADS; h++) {
            rms_norm_gemma3(q + h * HEAD_DIM, L.q_norm, q + h * HEAD_DIM, HEAD_DIM);
        }
        rms_norm_gemma3(k, L.k_norm, k, HEAD_DIM);

        const float* cos_p = L.is_global ? (rope_cos_global_.data() + pos * half)
                                         : (rope_cos_local_.data() + pos * half);
        const float* sin_p = L.is_global ? (rope_sin_global_.data() + pos * half)
                                         : (rope_sin_local_.data() + pos * half);
        apply_rope(q, N_HEADS, HEAD_DIM, cos_p, sin_p);
        apply_rope(k, 1, HEAD_DIM, cos_p, sin_p);

        size_t layer_base = static_cast<size_t>(l) * MAX_SEQ * HEAD_DIM;
        std::memcpy(k_cache.data() + layer_base + static_cast<size_t>(pos) * HEAD_DIM, k, HEAD_DIM * sizeof(float));
        std::memcpy(v_cache.data() + layer_base + static_cast<size_t>(pos) * HEAD_DIM, v, HEAD_DIM * sizeof(float));

        int start_t = L.is_global ? 0 : std::max(0, pos - 511);
        for (int h = 0; h < N_HEADS; h++) {
            const float* qh = q + h * HEAD_DIM;
            float max_sc = -1e30f;
            for (int t = start_t; t <= pos; t++) {
                const float* kt = k_cache.data() + layer_base + static_cast<size_t>(t) * HEAD_DIM;
                float dot = 0.0f;
                for (int d = 0; d < HEAD_DIM; d++) dot += qh[d] * kt[d];
                float sc = dot * attn_scale;
                scores[t] = sc;
                if (sc > max_sc) max_sc = sc;
            }
            float sum_e = 0.0f;
            for (int t = start_t; t <= pos; t++) {
                float e = std::exp(scores[t] - max_sc);
                scores[t] = e;
                sum_e += e;
            }
            float inv_e = 1.0f / sum_e;
            float* oh = attn_out + h * HEAD_DIM;
            std::memset(oh, 0, HEAD_DIM * sizeof(float));
            for (int t = start_t; t <= pos; t++) {
                float w = scores[t] * inv_e;
                const float* vt = v_cache.data() + layer_base + static_cast<size_t>(t) * HEAD_DIM;
                for (int d = 0; d < HEAD_DIM; d++) oh[d] += w * vt[d];
            }
        }

        matvec_q4(L.o_proj, attn_out, proj, 2);
        rms_norm_gemma3(proj, L.post_attn_ln, proj, D);
        for (int i = 0; i < D; i++) x[i] += proj[i];

        rms_norm_gemma3(x, L.pre_ff_ln, xn, D);
        matvec_q4(L.gate_proj, xn, gate, 4);
        matvec_q4(L.up_proj, xn, up, 4);
        for (int i = 0; i < D_FF; i++) gate[i] = gelu_tanh(gate[i]) * up[i];
        matvec_q4(L.down_proj, gate, proj, 2);
        rms_norm_gemma3(proj, L.post_ff_ln, proj, D);
        for (int i = 0; i < D; i++) x[i] += proj[i];
    }

    if (!compute_logits) return;

    rms_norm_gemma3(x, final_norm_, xn, D);
    logits_out.resize(VOCAB_SIZE);
    matvec_q4(embed_tokens_, xn, logits_out.data(), 4);
}

std::string Gemma3Engine::chat(const std::string& system_prompt, const std::string& user_prompt, const GenParams& params) {
    if (!is_loaded()) return "";

    // Gemma-3 Chat Template:
    // <bos><start_of_turn>user\n{system}\n\n{user}<end_of_turn>\n<start_of_turn>model\n
    std::vector<int> prompt_ids;
    prompt_ids.push_back(BOS_ID);
    prompt_ids.push_back(START_TURN_ID);
    prompt_ids.push_back(2364); // "user"
    prompt_ids.push_back(NL_ID);
    std::string combined = system_prompt.empty() ? user_prompt : (system_prompt + "\n\n" + user_prompt);
    auto body_ids = encode_text(combined);
    prompt_ids.insert(prompt_ids.end(), body_ids.begin(), body_ids.end());
    prompt_ids.push_back(END_TURN_ID);
    prompt_ids.push_back(NL_ID);
    prompt_ids.push_back(START_TURN_ID);
    prompt_ids.push_back(4368); // "model"
    prompt_ids.push_back(NL_ID);

    std::vector<float> k_cache(static_cast<size_t>(N_LAYERS) * MAX_SEQ * HEAD_DIM, 0.0f);
    std::vector<float> v_cache(static_cast<size_t>(N_LAYERS) * MAX_SEQ * HEAD_DIM, 0.0f);
    std::vector<float> logits;

    int pos = 0;
    for (size_t i = 0; i < prompt_ids.size() && pos < MAX_SEQ - 1; i++) {
        forward_token(prompt_ids[i], pos, k_cache, v_cache, logits, i + 1 == prompt_ids.size());
        pos++;
    }

    std::mt19937 rng(params.seed >= 0 ? static_cast<uint32_t>(params.seed) : std::random_device{}());
    std::vector<int> gen_ids;
    int max_new = std::max(8, std::min(params.max_tokens, MAX_SEQ - pos));

    for (int step = 0; step < max_new && pos < MAX_SEQ; step++) {
        // Repeat penalty
        if (params.penalty_last_n > 0 && params.penalty_repeat > 1.0001f && !gen_ids.empty()) {
            int start = std::max(0, static_cast<int>(gen_ids.size()) - params.penalty_last_n);
            for (int i = start; i < static_cast<int>(gen_ids.size()); i++) {
                int tid = gen_ids[i];
                if (tid >= 0 && tid < VOCAB_SIZE) {
                    logits[tid] = (logits[tid] > 0.0f) ? (logits[tid] / params.penalty_repeat)
                                                       : (logits[tid] * params.penalty_repeat);
                }
            }
        }

        int next_id = 0;
        if (params.temperature <= 0.001f) {
            next_id = static_cast<int>(std::max_element(logits.begin(), logits.end()) - logits.begin());
        } else {
            // Top-K partial sort for speed on 262K vocab
            int k = std::max(1, std::min(params.top_k, 256));
            std::vector<int> top_idx(k);
            std::vector<float> top_val(k, -1e30f);
            for (int i = 0; i < VOCAB_SIZE; i++) {
                float v = logits[i];
                if (v > top_val[k - 1]) {
                    int j = k - 1;
                    while (j > 0 && v > top_val[j - 1]) {
                        top_val[j] = top_val[j - 1];
                        top_idx[j] = top_idx[j - 1];
                        j--;
                    }
                    top_val[j] = v;
                    top_idx[j] = i;
                }
            }
            float inv_t = 1.0f / params.temperature;
            float max_l = top_val[0] * inv_t;
            float sum = 0.0f;
            for (int i = 0; i < k; i++) {
                top_val[i] = std::exp(top_val[i] * inv_t - max_l);
                sum += top_val[i];
            }
            float min_th = params.min_p * (top_val[0] / sum);
            float cum = 0.0f;
            int keep = 0;
            for (int i = 0; i < k; i++) {
                float p = top_val[i] / sum;
                if (i > 0 && p < min_th) break;
                cum += p;
                keep++;
                if (cum >= params.top_p) break;
            }
            std::uniform_real_distribution<float> dist(0.0f, cum);
            float r = dist(rng), acc = 0.0f;
            next_id = top_idx[std::max(0, keep - 1)];
            for (int i = 0; i < keep; i++) {
                acc += top_val[i] / sum;
                if (acc >= r) { next_id = top_idx[i]; break; }
            }
        }

        if (next_id == EOS_ID || next_id == END_TURN_ID) break;
        gen_ids.push_back(next_id);
        forward_token(next_id, pos, k_cache, v_cache, logits, true);
        pos++;
    }

    return decode_tokens(gen_ids);
}

} // namespace whyllm
