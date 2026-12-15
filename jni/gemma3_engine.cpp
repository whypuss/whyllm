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
#include <unistd.h>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace whyllm {

SimpleThreadPool::SimpleThreadPool(int n_threads) {
    int count = std::max(1, n_threads);
    for (int tid = 0; tid < count; tid++) {
        workers_.emplace_back([this, tid, count]() {
            uint64_t seen_gen = 0;
            while (true) {
                std::function<void(int, int)> fn;
                int total = 0;
                {
                    std::unique_lock<std::mutex> lk(mu_);
                    cv_work_.wait(lk, [&]() { return stop_ || generation_ != seen_gen; });
                    if (stop_) return;
                    seen_gen = generation_;
                    fn = task_;
                    total = total_items_;
                }
                int chunk = (total + count - 1) / count;
                int r0 = tid * chunk;
                int r1 = std::min(total, r0 + chunk);
                if (r0 < r1) fn(r0, r1);
                {
                    std::lock_guard<std::mutex> lk(mu_);
                    if (--active_workers_ == 0) cv_done_.notify_one();
                }
            }
        });
    }
}

SimpleThreadPool::~SimpleThreadPool() {
    {
        std::lock_guard<std::mutex> lk(mu_);
        stop_ = true;
    }
    cv_work_.notify_all();
    for (auto& w : workers_) {
        if (w.joinable()) w.join();
    }
}

void SimpleThreadPool::parallel_for(int n_items, const std::function<void(int, int)>& fn) {
    if (n_items < 256 || workers_.size() <= 1) {
        fn(0, n_items);
        return;
    }
    {
        std::lock_guard<std::mutex> lk(mu_);
        task_ = fn;
        total_items_ = n_items;
        active_workers_ = static_cast<int>(workers_.size());
        generation_++;
    }
    cv_work_.notify_all();
    {
        std::unique_lock<std::mutex> lk(mu_);
        cv_done_.wait(lk, [&]() { return active_workers_ == 0; });
    }
}

namespace {

inline float bf16_to_f32(uint16_t b) {
    uint32_t u = static_cast<uint32_t>(b) << 16;
    float f;
    std::memcpy(&f, &u, sizeof(float));
    return f;
}

struct TensorInfo {
    size_t start = 0;
    size_t end = 0;
    std::vector<int> shape;
};

std::unordered_map<std::string, TensorInfo> parse_safetensors_header(const char* json, size_t len) {
    std::unordered_map<std::string, TensorInfo> map;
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
            if (json[i] == '\\' && i + 1 < len) i++;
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
                        if (--depth == 0) break;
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
            i++;
            TensorInfo info{};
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
                    info.start = std::strtoull(json + i, nullptr, 10);
                    while (i < len && json[i] != ',' && json[i] != ']') i++;
                    if (i < len && json[i] == ',') i++;
                    skip_ws();
                    info.end = std::strtoull(json + i, nullptr, 10);
                    while (i < len && json[i] != ']') i++;
                    if (i < len && json[i] == ']') i++;
                } else if (fkey == "shape" && i < len && json[i] == '[') {
                    i++;
                    while (i < len) {
                        skip_ws();
                        if (i >= len || json[i] == ']') { i++; break; }
                        int dim = static_cast<int>(std::strtol(json + i, nullptr, 10));
                        info.shape.push_back(dim);
                        while (i < len && json[i] != ',' && json[i] != ']') i++;
                        if (i < len && json[i] == ',') i++;
                    }
                } else {
                    skip_value();
                }
                skip_ws();
                if (i < len && json[i] == ',') i++;
            }
            map[key] = std::move(info);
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
        float dot = vaddvq_f32(vaddq_f32(acc0, acc1));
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
    layers_.clear();
    id_to_tok_.clear();
    tok_to_id_.clear();
}

void Gemma3Engine::matvec_q4(const Q4Tensor& t, const float* x, float* out) {
    int n_groups = t.cols / 64;
    int stride_w = t.cols / 8;
    float sum_x[256]; // 支援最大 cols = 16384
    for (int g = 0; g < n_groups; g++) {
        float s = 0.0f;
        const float* xp = x + g * 64;
        for (int i = 0; i < 64; i++) s += xp[i];
        sum_x[g] = s;
    }
    pool_.parallel_for(t.rows, [&](int r0, int r1) {
        for (int r = r0; r < r1; r++) {
            out[r] = q4_dot_row(t.weight + static_cast<size_t>(r) * stride_w,
                                t.scales + static_cast<size_t>(r) * n_groups,
                                t.biases + static_cast<size_t>(r) * n_groups,
                                x, sum_x, n_groups);
        }
    });
}

bool Gemma3Engine::load(const std::string& safetensors_path, const std::string& vocab_bin_path, std::string& err_out) {
    unload();

    // 1. 載入 262K 詞表
    {
        std::ifstream vf(vocab_bin_path, std::ios::binary);
        if (!vf) {
            err_out = "無法開啟詞表檔案: " + vocab_bin_path;
            return false;
        }
        uint32_t n_vocab = 0;
        vf.read(reinterpret_cast<char*>(&n_vocab), 4);
        if (n_vocab == 0 || n_vocab > 300000) {
            err_out = "詞表大小無效: " + std::to_string(n_vocab);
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

    // 3. 動態從張量形狀自動偵測 Gemma-3-270M / Gemma-3-1B 規格
    auto it_emb = spans.find("model.embed_tokens.weight");
    auto it_qn = spans.find("model.layers.0.self_attn.q_norm.weight");
    auto it_qp = spans.find("model.layers.0.self_attn.q_proj.weight");
    auto it_kp = spans.find("model.layers.0.self_attn.k_proj.weight");
    auto it_gp = spans.find("model.layers.0.mlp.gate_proj.weight");
    if (it_emb == spans.end() || it_qn == spans.end() || it_qp == spans.end() ||
        it_kp == spans.end() || it_gp == spans.end() ||
        it_emb->second.shape.size() != 2 || it_qn->second.shape.size() != 1) {
        err_out = "非 Gemma-3 4-bit .safetensors 結構";
        unload();
        return false;
    }

    cfg_.vocab_size = it_emb->second.shape[0];
    cfg_.d_model = it_emb->second.shape[1] * 8; // U32 packs 8 x 4-bit
    cfg_.head_dim = it_qn->second.shape[0];
    cfg_.n_heads = it_qp->second.shape[0] / cfg_.head_dim;
    cfg_.n_kv_heads = it_kp->second.shape[0] / cfg_.head_dim;
    cfg_.d_ff = it_gp->second.shape[0];
    cfg_.max_seq = 1024;
    cfg_.sliding_window = 512;

    int n_layers = 0;
    while (spans.find("model.layers." + std::to_string(n_layers) + ".input_layernorm.weight") != spans.end()) {
        n_layers++;
    }
    if (n_layers <= 0) {
        err_out = "偵測不到 Transformer 層";
        unload();
        return false;
    }
    cfg_.n_layers = n_layers;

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
            err_out = "缺少 4-bit 張量: " + prefix;
            return false;
        }
        out.weight = reinterpret_cast<const uint32_t*>(data_base + iw->second.start);
        out.scales = reinterpret_cast<const uint16_t*>(data_base + is->second.start);
        out.biases = reinterpret_cast<const uint16_t*>(data_base + ib->second.start);
        out.rows = rows;
        out.cols = cols;
        return true;
    };

    if (!req_q4("model.embed_tokens", cfg_.vocab_size, cfg_.d_model, embed_tokens_)) { unload(); return false; }
    final_norm_ = req_u16("model.norm.weight");
    if (!final_norm_) { unload(); return false; }

    layers_.resize(cfg_.n_layers);
    for (int l = 0; l < cfg_.n_layers; l++) {
        std::string p = "model.layers." + std::to_string(l) + ".";
        Gemma3Layer& L = layers_[l];
        L.is_global = ((l + 1) % 6 == 0);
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
        if (!req_q4(p + "self_attn.q_proj", cfg_.n_heads * cfg_.head_dim, cfg_.d_model, L.q_proj) ||
            !req_q4(p + "self_attn.k_proj", cfg_.n_kv_heads * cfg_.head_dim, cfg_.d_model, L.k_proj) ||
            !req_q4(p + "self_attn.v_proj", cfg_.n_kv_heads * cfg_.head_dim, cfg_.d_model, L.v_proj) ||
            !req_q4(p + "self_attn.o_proj", cfg_.d_model, cfg_.n_heads * cfg_.head_dim, L.o_proj) ||
            !req_q4(p + "mlp.gate_proj", cfg_.d_ff, cfg_.d_model, L.gate_proj) ||
            !req_q4(p + "mlp.up_proj", cfg_.d_ff, cfg_.d_model, L.up_proj) ||
            !req_q4(p + "mlp.down_proj", cfg_.d_model, cfg_.d_ff, L.down_proj)) {
            unload();
            return false;
        }
    }

    int half = cfg_.head_dim / 2;
    rope_cos_local_.resize(cfg_.max_seq * half);
    rope_sin_local_.resize(cfg_.max_seq * half);
    rope_cos_global_.resize(cfg_.max_seq * half);
    rope_sin_global_.resize(cfg_.max_seq * half);
    for (int pos = 0; pos < cfg_.max_seq; pos++) {
        for (int i = 0; i < half; i++) {
            double inv_l = 1.0 / std::pow(10000.0, (2.0 * i) / cfg_.head_dim);
            double inv_g = 1.0 / std::pow(1000000.0, (2.0 * i) / cfg_.head_dim);
            rope_cos_local_[pos * half + i] = static_cast<float>(std::cos(pos * inv_l));
            rope_sin_local_[pos * half + i] = static_cast<float>(std::sin(pos * inv_l));
            rope_cos_global_[pos * half + i] = static_cast<float>(std::cos(pos * inv_g));
            rope_sin_global_[pos * half + i] = static_cast<float>(std::sin(pos * inv_g));
        }
    }
    return true;
}

std::vector<int> Gemma3Engine::encode_text(const std::string& text) const {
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
            ids.push_back(238 + static_cast<unsigned char>(sp[i]));
            i++;
        }
    }
    return ids;
}

std::string Gemma3Engine::decode_tokens(const std::vector<int>& ids) const {
    std::string raw;
    for (int id : ids) {
        if (id < 0 || id >= static_cast<int>(id_to_tok_.size())) continue;
        if (id == BOS_ID || id == EOS_ID || id == START_TURN_ID || id == END_TURN_ID) continue;
        if (id >= 238 && id <= 493) {
            raw.push_back(static_cast<char>(id - 238));
        } else {
            const std::string& t = id_to_tok_[id];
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
    const int D = cfg_.d_model;
    const int H = cfg_.n_heads;
    const int KVH = cfg_.n_kv_heads;
    const int HD = cfg_.head_dim;
    const int DFF = cfg_.d_ff;
    const int kv_dim = KVH * HD;
    const int heads_per_kv = H / KVH;

    std::vector<float> x(D), xn(D), proj(D);
    std::vector<float> q(H * HD), k(kv_dim), v(kv_dim), attn_out(H * HD);
    std::vector<float> gate(DFF), up(DFF);
    std::vector<float> scores(pos + 1);

    const int n_groups = D / 64;
    const int stride_w = D / 8;
    const uint32_t* ew = embed_tokens_.weight + static_cast<size_t>(token_id) * stride_w;
    const uint16_t* es = embed_tokens_.scales + static_cast<size_t>(token_id) * n_groups;
    const uint16_t* eb = embed_tokens_.biases + static_cast<size_t>(token_id) * n_groups;
    const float emb_scale = std::sqrt(static_cast<float>(D));
    for (int g = 0; g < n_groups; g++) {
        float sc = bf16_to_f32(es[g]);
        float bi = bf16_to_f32(eb[g]);
        for (int u = 0; u < 8; u++) {
            uint32_t p = ew[g * 8 + u];
            for (int kk = 0; kk < 8; kk++) {
                float qv = static_cast<float>((p >> (4 * kk)) & 0xFu);
                x[g * 64 + u * 8 + kk] = (qv * sc + bi) * emb_scale;
            }
        }
    }

    const float attn_scale = 1.0f / std::sqrt(static_cast<float>(HD));
    const int half = HD / 2;

    for (int l = 0; l < cfg_.n_layers; l++) {
        const Gemma3Layer& L = layers_[l];
        rms_norm_gemma3(x.data(), L.input_ln, xn.data(), D);

        matvec_q4(L.q_proj, xn.data(), q.data());
        matvec_q4(L.k_proj, xn.data(), k.data());
        matvec_q4(L.v_proj, xn.data(), v.data());

        for (int h = 0; h < H; h++) {
            rms_norm_gemma3(q.data() + h * HD, L.q_norm, q.data() + h * HD, HD);
        }
        for (int kh = 0; kh < KVH; kh++) {
            rms_norm_gemma3(k.data() + kh * HD, L.k_norm, k.data() + kh * HD, HD);
        }

        const float* cos_p = L.is_global ? (rope_cos_global_.data() + pos * half)
                                         : (rope_cos_local_.data() + pos * half);
        const float* sin_p = L.is_global ? (rope_sin_global_.data() + pos * half)
                                         : (rope_sin_local_.data() + pos * half);
        apply_rope(q.data(), H, HD, cos_p, sin_p);
        apply_rope(k.data(), KVH, HD, cos_p, sin_p);

        size_t layer_base = static_cast<size_t>(l) * cfg_.max_seq * kv_dim;
        std::memcpy(k_cache.data() + layer_base + static_cast<size_t>(pos) * kv_dim, k.data(), kv_dim * sizeof(float));
        std::memcpy(v_cache.data() + layer_base + static_cast<size_t>(pos) * kv_dim, v.data(), kv_dim * sizeof(float));

        int start_t = L.is_global ? 0 : std::max(0, pos - (cfg_.sliding_window - 1));
        for (int h = 0; h < H; h++) {
            int kv_h = h / heads_per_kv;
            const float* qh = q.data() + h * HD;
            float max_sc = -1e30f;
            for (int t = start_t; t <= pos; t++) {
                const float* kt = k_cache.data() + layer_base + static_cast<size_t>(t) * kv_dim + kv_h * HD;
                float dot = 0.0f;
                for (int d = 0; d < HD; d++) dot += qh[d] * kt[d];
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
            float* oh = attn_out.data() + h * HD;
            std::memset(oh, 0, HD * sizeof(float));
            for (int t = start_t; t <= pos; t++) {
                float w = scores[t] * inv_e;
                const float* vt = v_cache.data() + layer_base + static_cast<size_t>(t) * kv_dim + kv_h * HD;
                for (int d = 0; d < HD; d++) oh[d] += w * vt[d];
            }
        }

        matvec_q4(L.o_proj, attn_out.data(), proj.data());
        rms_norm_gemma3(proj.data(), L.post_attn_ln, proj.data(), D);
        for (int i = 0; i < D; i++) x[i] += proj[i];

        rms_norm_gemma3(x.data(), L.pre_ff_ln, xn.data(), D);
        matvec_q4(L.gate_proj, xn.data(), gate.data());
        matvec_q4(L.up_proj, xn.data(), up.data());
        for (int i = 0; i < DFF; i++) gate[i] = gelu_tanh(gate[i]) * up[i];
        matvec_q4(L.down_proj, gate.data(), proj.data());
        rms_norm_gemma3(proj.data(), L.post_ff_ln, proj.data(), D);
        for (int i = 0; i < D; i++) x[i] += proj[i];
    }

    if (!compute_logits) return;

    rms_norm_gemma3(x.data(), final_norm_, xn.data(), D);
    logits_out.resize(cfg_.vocab_size);
    matvec_q4(embed_tokens_, xn.data(), logits_out.data());
}

std::string Gemma3Engine::chat_multi_turn(const std::string& system_prompt,
                                          const std::vector<std::string>& roles,
                                          const std::vector<std::string>& contents,
                                          const GenParams& params) {
    if (!is_loaded() || roles.empty()) return "";

    std::vector<int> prompt_ids;
    prompt_ids.push_back(BOS_ID);

    // 保留最近最多 6 輪對話，避免超出 MAX_SEQ
    size_t start_turn = (roles.size() > 6) ? (roles.size() - 6) : 0;
    bool injected_sys = false;

    for (size_t i = start_turn; i < roles.size(); i++) {
        bool is_user = (roles[i] == "user");
        prompt_ids.push_back(START_TURN_ID);
        prompt_ids.push_back(is_user ? 2364 : 4368); // "user" / "model"
        prompt_ids.push_back(NL_ID);

        std::string body = contents[i];
        if (is_user && !injected_sys && !system_prompt.empty()) {
            body = system_prompt + "\n\n" + body;
            injected_sys = true;
        }
        auto ids = encode_text(body);
        prompt_ids.insert(prompt_ids.end(), ids.begin(), ids.end());
        prompt_ids.push_back(END_TURN_ID);
        prompt_ids.push_back(NL_ID);
    }

    prompt_ids.push_back(START_TURN_ID);
    prompt_ids.push_back(4368); // "model"
    prompt_ids.push_back(NL_ID);

    if (static_cast<int>(prompt_ids.size()) >= cfg_.max_seq - 16) {
        prompt_ids.resize(cfg_.max_seq - 16);
    }

    const int kv_dim = cfg_.n_kv_heads * cfg_.head_dim;
    std::vector<float> k_cache(static_cast<size_t>(cfg_.n_layers) * cfg_.max_seq * kv_dim, 0.0f);
    std::vector<float> v_cache(static_cast<size_t>(cfg_.n_layers) * cfg_.max_seq * kv_dim, 0.0f);
    std::vector<float> logits;

    int pos = 0;
    for (size_t i = 0; i < prompt_ids.size(); i++) {
        forward_token(prompt_ids[i], pos, k_cache, v_cache, logits, i + 1 == prompt_ids.size());
        pos++;
    }

    std::mt19937 rng(params.seed >= 0 ? static_cast<uint32_t>(params.seed) : std::random_device{}());
    std::vector<int> gen_ids;
    int max_new = std::max(8, std::min(params.max_tokens, cfg_.max_seq - pos));

    for (int step = 0; step < max_new && pos < cfg_.max_seq; step++) {
        if (params.penalty_last_n > 0 && params.penalty_repeat > 1.0001f && !gen_ids.empty()) {
            int start = std::max(0, static_cast<int>(gen_ids.size()) - params.penalty_last_n);
            for (int i = start; i < static_cast<int>(gen_ids.size()); i++) {
                int tid = gen_ids[i];
                if (tid >= 0 && tid < cfg_.vocab_size) {
                    logits[tid] = (logits[tid] > 0.0f) ? (logits[tid] / params.penalty_repeat)
                                                       : (logits[tid] * params.penalty_repeat);
                }
            }
        }

        int next_id = 0;
        if (params.temperature <= 0.001f) {
            next_id = static_cast<int>(std::max_element(logits.begin(), logits.end()) - logits.begin());
        } else {
            int k = std::max(1, std::min(params.top_k, 256));
            std::vector<int> top_idx(k);
            std::vector<float> top_val(k, -1e30f);
            for (int i = 0; i < cfg_.vocab_size; i++) {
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
