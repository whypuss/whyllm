#include "qwen3_engine.hpp"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <fcntl.h>
#include <fstream>
#include <random>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace whyllm {

namespace {

inline float bf16_to_f32_q(uint16_t b) {
    uint32_t u = static_cast<uint32_t>(b) << 16;
    float f;
    std::memcpy(&f, &u, sizeof(float));
    return f;
}

struct Q3TensorInfo {
    size_t start = 0;
    size_t end = 0;
    std::vector<int> shape;
};

std::unordered_map<std::string, Q3TensorInfo> parse_q3_header(const char* json, size_t len) {
    std::unordered_map<std::string, Q3TensorInfo> map;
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
            Q3TensorInfo info{};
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

inline void rms_norm_qwen3(const float* x, const uint16_t* w_bf16, float* out, int n) {
    float ss = 0.0f;
    for (int i = 0; i < n; i++) ss += x[i] * x[i];
    float inv = 1.0f / std::sqrt(ss / static_cast<float>(n) + 1e-6f);
    for (int i = 0; i < n; i++) {
        out[i] = x[i] * inv * bf16_to_f32_q(w_bf16[i]);
    }
}

// 純暫存器 ARM64 NEON 4-bit 解包＋FMA 內積（零堆疊讀寫，一次處理 16 個 4-bit 權重）
inline float q4_dot_row_q3(const uint32_t* w_row, const uint16_t* s_row, const uint16_t* b_row,
                           const float* x, const float* sum_x, int n_groups) {
    float total = 0.0f;
#if defined(__ARM_NEON) || defined(__aarch64__)
    const uint32x4_t mask_f = vdupq_n_u32(0xFu);
    const int32x4_t shift_lo = {0, -4, -8, -12};
    const int32x4_t shift_hi = {-16, -20, -24, -28};
#endif
    for (int g = 0; g < n_groups; g++) {
        float sc = bf16_to_f32_q(s_row[g]);
        float bi = bf16_to_f32_q(b_row[g]);
        const uint32_t* wp = w_row + g * 8;
        const float* xp = x + g * 64;

#if defined(__ARM_NEON) || defined(__aarch64__)
        float32x4_t acc0 = vdupq_n_f32(0.0f);
        float32x4_t acc1 = vdupq_n_f32(0.0f);
        float32x4_t acc2 = vdupq_n_f32(0.0f);
        float32x4_t acc3 = vdupq_n_f32(0.0f);
        for (int u = 0; u < 8; u += 2) {
            uint32x4_t p0 = vdupq_n_u32(wp[u]);
            uint32x4_t p1 = vdupq_n_u32(wp[u + 1]);
            float32x4_t q0 = vcvtq_f32_u32(vandq_u32(vshlq_u32(p0, shift_lo), mask_f));
            float32x4_t q1 = vcvtq_f32_u32(vandq_u32(vshlq_u32(p0, shift_hi), mask_f));
            float32x4_t q2 = vcvtq_f32_u32(vandq_u32(vshlq_u32(p1, shift_lo), mask_f));
            float32x4_t q3 = vcvtq_f32_u32(vandq_u32(vshlq_u32(p1, shift_hi), mask_f));
            const float* xu = xp + u * 8;
            acc0 = vfmaq_f32(acc0, q0, vld1q_f32(xu));
            acc1 = vfmaq_f32(acc1, q1, vld1q_f32(xu + 4));
            acc2 = vfmaq_f32(acc2, q2, vld1q_f32(xu + 8));
            acc3 = vfmaq_f32(acc3, q3, vld1q_f32(xu + 12));
        }
        float dot = vaddvq_f32(vaddq_f32(vaddq_f32(acc0, acc1), vaddq_f32(acc2, acc3)));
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

void apply_rope_q3(float* vec, int n_heads, int head_dim, const float* cos_p, const float* sin_p) {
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

Qwen3Engine::~Qwen3Engine() {
    unload();
}

void Qwen3Engine::unload() {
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
    id_to_bytes_.clear();
    bytes_to_id_.clear();
    cached_sys_prompt_.clear();
    cached_sys_len_ = 0;
    sys_k_cache_.clear();
    sys_v_cache_.clear();
    run_k_cache_.clear();
    run_v_cache_.clear();
}

void Qwen3Engine::matvec_q4(const Q4Tensor& t, const float* x, float* out) {
    int n_groups = t.cols / 64;
    int stride_w = t.cols / 8;
    float sum_x[256];
    for (int g = 0; g < n_groups; g++) {
        float s = 0.0f;
        const float* xp = x + g * 64;
        for (int i = 0; i < 64; i++) s += xp[i];
        sum_x[g] = s;
    }
    pool_.parallel_for(t.rows, [&](int r0, int r1) {
        for (int r = r0; r < r1; r++) {
            out[r] = q4_dot_row_q3(t.weight + static_cast<size_t>(r) * stride_w,
                                   t.scales + static_cast<size_t>(r) * n_groups,
                                   t.biases + static_cast<size_t>(r) * n_groups,
                                   x, sum_x, n_groups);
        }
    });
}

bool Qwen3Engine::load(const std::string& safetensors_path, const std::string& vocab_bin_path, std::string& err_out) {
    unload();

    {
        std::ifstream vf(vocab_bin_path, std::ios::binary);
        if (!vf) {
            err_out = "無法開啟 Qwen3 詞表: " + vocab_bin_path;
            return false;
        }
        uint32_t n_vocab = 0;
        vf.read(reinterpret_cast<char*>(&n_vocab), 4);
        if (n_vocab == 0 || n_vocab > 200000) {
            err_out = "無效 Qwen3 詞表大小";
            return false;
        }
        id_to_bytes_.resize(n_vocab);
        bytes_to_id_.reserve(n_vocab * 2);
        std::fill(std::begin(single_byte_id_), std::end(single_byte_id_), 0);
        for (uint32_t i = 0; i < n_vocab; i++) {
            uint16_t slen = 0;
            vf.read(reinterpret_cast<char*>(&slen), 2);
            std::string s(slen, '\0');
            if (slen > 0) vf.read(&s[0], slen);
            id_to_bytes_[i] = s;
            if (!s.empty() && bytes_to_id_.find(s) == bytes_to_id_.end()) {
                bytes_to_id_[s] = static_cast<int>(i);
            }
            if (slen == 1) {
                single_byte_id_[static_cast<unsigned char>(s[0])] = static_cast<int>(i);
            }
        }
    }

    fd_ = open(safetensors_path.c_str(), O_RDONLY);
    if (fd_ < 0) {
        err_out = "無法開啟 .safetensors 檔案";
        return false;
    }
    struct stat st{};
    if (fstat(fd_, &st) != 0 || st.st_size < 16) {
        err_out = "無效檔案大小";
        unload();
        return false;
    }
    mapped_size_ = static_cast<size_t>(st.st_size);
    mapped_ptr_ = mmap(nullptr, mapped_size_, PROT_READ, MAP_PRIVATE, fd_, 0);
    if (mapped_ptr_ == MAP_FAILED) {
        mapped_ptr_ = nullptr;
        err_out = "mmap 權重失敗";
        unload();
        return false;
    }

    const uint8_t* base = static_cast<const uint8_t*>(mapped_ptr_);
    uint64_t header_len = 0;
    std::memcpy(&header_len, base, 8);
    if (header_len == 0 || 8 + header_len >= mapped_size_) {
        err_out = "無效標頭長度";
        unload();
        return false;
    }

    auto spans = parse_q3_header(reinterpret_cast<const char*>(base + 8), static_cast<size_t>(header_len));
    const uint8_t* data_base = base + 8 + header_len;

    auto it_emb = spans.find("model.embed_tokens.weight");
    auto it_qn = spans.find("model.layers.0.self_attn.q_norm.weight");
    auto it_qp = spans.find("model.layers.0.self_attn.q_proj.weight");
    auto it_kp = spans.find("model.layers.0.self_attn.k_proj.weight");
    auto it_gp = spans.find("model.layers.0.mlp.gate_proj.weight");
    if (it_emb == spans.end() || it_qn == spans.end() || it_qp == spans.end() ||
        it_kp == spans.end() || it_gp == spans.end()) {
        err_out = "非 Qwen3 4-bit .safetensors 結構";
        unload();
        return false;
    }

    cfg_.vocab_size = it_emb->second.shape[0];
    cfg_.d_model = it_emb->second.shape[1] * 8;
    cfg_.head_dim = it_qn->second.shape[0];
    cfg_.n_heads = it_qp->second.shape[0] / cfg_.head_dim;
    cfg_.n_kv_heads = it_kp->second.shape[0] / cfg_.head_dim;
    cfg_.d_ff = it_gp->second.shape[0];
    cfg_.max_seq = 1024;
    cfg_.rope_theta = 1000000.0f;

    int n_layers = 0;
    while (spans.find("model.layers." + std::to_string(n_layers) + ".input_layernorm.weight") != spans.end()) {
        n_layers++;
    }
    if (n_layers <= 0) { unload(); return false; }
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
    has_separate_lm_head_ = (spans.find("lm_head.weight") != spans.end());
    if (has_separate_lm_head_) {
        if (!req_q4("lm_head", cfg_.vocab_size, cfg_.d_model, lm_head_)) { unload(); return false; }
    }
    final_norm_ = req_u16("model.norm.weight");
    if (!final_norm_) { unload(); return false; }

    layers_.resize(cfg_.n_layers);
    for (int l = 0; l < cfg_.n_layers; l++) {
        std::string p = "model.layers." + std::to_string(l) + ".";
        Qwen3Layer& L = layers_[l];
        L.input_ln = req_u16(p + "input_layernorm.weight");
        L.post_attn_ln = req_u16(p + "post_attention_layernorm.weight");
        L.q_norm = req_u16(p + "self_attn.q_norm.weight");
        L.k_norm = req_u16(p + "self_attn.k_norm.weight");
        if (!L.input_ln || !L.post_attn_ln || !L.q_norm || !L.k_norm) { unload(); return false; }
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
    rope_cos_.resize(cfg_.max_seq * half);
    rope_sin_.resize(cfg_.max_seq * half);
    for (int pos = 0; pos < cfg_.max_seq; pos++) {
        for (int i = 0; i < half; i++) {
            double inv = 1.0 / std::pow(static_cast<double>(cfg_.rope_theta), (2.0 * i) / cfg_.head_dim);
            rope_cos_[pos * half + i] = static_cast<float>(std::cos(pos * inv));
            rope_sin_[pos * half + i] = static_cast<float>(std::sin(pos * inv));
        }
    }

    // 預先配置所有緩衝區（推論期間零 malloc）
    const int kv_dim = cfg_.n_kv_heads * cfg_.head_dim;
    buf_x_.resize(cfg_.d_model);
    buf_xn_.resize(cfg_.d_model);
    buf_proj_.resize(cfg_.d_model);
    buf_q_.resize(cfg_.n_heads * cfg_.head_dim);
    buf_k_.resize(kv_dim);
    buf_v_.resize(kv_dim);
    buf_attn_.resize(cfg_.n_heads * cfg_.head_dim);
    buf_gate_.resize(cfg_.d_ff);
    buf_up_.resize(cfg_.d_ff);
    buf_scores_.resize(cfg_.max_seq);

    size_t cache_elems = static_cast<size_t>(cfg_.n_layers) * cfg_.max_seq * kv_dim;
    run_k_cache_.assign(cache_elems, 0.0f);
    run_v_cache_.assign(cache_elems, 0.0f);
    return true;
}

std::vector<int> Qwen3Engine::encode_text(const std::string& text) const {
    std::vector<int> ids;
    size_t i = 0;
    size_t n = text.size();
    while (i < n) {
        int hit = -1;
        size_t max_l = std::min(static_cast<size_t>(max_tok_bytes_), n - i);
        for (size_t L = max_l; L >= 1; L--) {
            auto it = bytes_to_id_.find(text.substr(i, L));
            if (it != bytes_to_id_.end()) {
                hit = it->second;
                i += L;
                break;
            }
        }
        if (hit >= 0) {
            ids.push_back(hit);
        } else {
            ids.push_back(single_byte_id_[static_cast<unsigned char>(text[i])]);
            i++;
        }
    }
    return ids;
}

std::string Qwen3Engine::decode_tokens(const std::vector<int>& ids) const {
    std::string out;
    for (int id : ids) {
        if (id < 0 || id >= static_cast<int>(id_to_bytes_.size())) continue;
        if (id == EOS_ID || id == IM_START_ID || id == IM_END_ID || id == THINK_START_ID || id == THINK_END_ID) continue;
        out.append(id_to_bytes_[id]);
    }
    return out;
}

void Qwen3Engine::forward_token(int token_id, int pos,
                                std::vector<float>& k_cache, std::vector<float>& v_cache,
                                std::vector<float>& logits_out, bool compute_logits) {
    const int D = cfg_.d_model;
    const int H = cfg_.n_heads;
    const int KVH = cfg_.n_kv_heads;
    const int HD = cfg_.head_dim;
    const int DFF = cfg_.d_ff;
    const int kv_dim = KVH * HD;
    const int heads_per_kv = H / KVH;

    const int n_groups = D / 64;
    const int stride_w = D / 8;
    const uint32_t* ew = embed_tokens_.weight + static_cast<size_t>(token_id) * stride_w;
    const uint16_t* es = embed_tokens_.scales + static_cast<size_t>(token_id) * n_groups;
    const uint16_t* eb = embed_tokens_.biases + static_cast<size_t>(token_id) * n_groups;
    for (int g = 0; g < n_groups; g++) {
        float sc = bf16_to_f32_q(es[g]);
        float bi = bf16_to_f32_q(eb[g]);
        for (int u = 0; u < 8; u++) {
            uint32_t p = ew[g * 8 + u];
            for (int kk = 0; kk < 8; kk++) {
                float qv = static_cast<float>((p >> (4 * kk)) & 0xFu);
                buf_x_[g * 64 + u * 8 + kk] = qv * sc + bi;
            }
        }
    }

    const float attn_scale = 1.0f / std::sqrt(static_cast<float>(HD));
    const int half = HD / 2;
    const float* cos_p = rope_cos_.data() + pos * half;
    const float* sin_p = rope_sin_.data() + pos * half;

    for (int l = 0; l < cfg_.n_layers; l++) {
        const Qwen3Layer& L = layers_[l];
        rms_norm_qwen3(buf_x_.data(), L.input_ln, buf_xn_.data(), D);

        matvec_q4(L.q_proj, buf_xn_.data(), buf_q_.data());
        matvec_q4(L.k_proj, buf_xn_.data(), buf_k_.data());
        matvec_q4(L.v_proj, buf_xn_.data(), buf_v_.data());

        for (int h = 0; h < H; h++) {
            rms_norm_qwen3(buf_q_.data() + h * HD, L.q_norm, buf_q_.data() + h * HD, HD);
        }
        for (int kh = 0; kh < KVH; kh++) {
            rms_norm_qwen3(buf_k_.data() + kh * HD, L.k_norm, buf_k_.data() + kh * HD, HD);
        }

        apply_rope_q3(buf_q_.data(), H, HD, cos_p, sin_p);
        apply_rope_q3(buf_k_.data(), KVH, HD, cos_p, sin_p);

        size_t layer_base = static_cast<size_t>(l) * cfg_.max_seq * kv_dim;
        std::memcpy(k_cache.data() + layer_base + static_cast<size_t>(pos) * kv_dim, buf_k_.data(), kv_dim * sizeof(float));
        std::memcpy(v_cache.data() + layer_base + static_cast<size_t>(pos) * kv_dim, buf_v_.data(), kv_dim * sizeof(float));

        for (int h = 0; h < H; h++) {
            int kv_h = h / heads_per_kv;
            const float* qh = buf_q_.data() + h * HD;
            float max_sc = -1e30f;
            for (int t = 0; t <= pos; t++) {
                const float* kt = k_cache.data() + layer_base + static_cast<size_t>(t) * kv_dim + kv_h * HD;
                float dot = 0.0f;
                for (int d = 0; d < HD; d++) dot += qh[d] * kt[d];
                float sc = dot * attn_scale;
                buf_scores_[t] = sc;
                if (sc > max_sc) max_sc = sc;
            }
            float sum_e = 0.0f;
            for (int t = 0; t <= pos; t++) {
                float e = std::exp(buf_scores_[t] - max_sc);
                buf_scores_[t] = e;
                sum_e += e;
            }
            float inv_e = 1.0f / sum_e;
            float* oh = buf_attn_.data() + h * HD;
            std::memset(oh, 0, HD * sizeof(float));
            for (int t = 0; t <= pos; t++) {
                float w = buf_scores_[t] * inv_e;
                const float* vt = v_cache.data() + layer_base + static_cast<size_t>(t) * kv_dim + kv_h * HD;
                for (int d = 0; d < HD; d++) oh[d] += w * vt[d];
            }
        }

        matvec_q4(L.o_proj, buf_attn_.data(), buf_proj_.data());
        for (int i = 0; i < D; i++) buf_x_[i] += buf_proj_[i];

        rms_norm_qwen3(buf_x_.data(), L.post_attn_ln, buf_xn_.data(), D);
        matvec_q4(L.gate_proj, buf_xn_.data(), buf_gate_.data());
        matvec_q4(L.up_proj, buf_xn_.data(), buf_up_.data());
        for (int i = 0; i < DFF; i++) {
            float g = buf_gate_[i];
            buf_gate_[i] = (g / (1.0f + std::exp(-g))) * buf_up_[i];
        }
        matvec_q4(L.down_proj, buf_gate_.data(), buf_proj_.data());
        for (int i = 0; i < D; i++) buf_x_[i] += buf_proj_[i];
    }

    if (!compute_logits) return;

    rms_norm_qwen3(buf_x_.data(), final_norm_, buf_xn_.data(), D);
    logits_out.resize(cfg_.vocab_size);
    matvec_q4(has_separate_lm_head_ ? lm_head_ : embed_tokens_, buf_xn_.data(), logits_out.data());
}

std::string Qwen3Engine::chat_multi_turn(const std::string& system_prompt,
                                         const std::vector<std::string>& roles,
                                         const std::vector<std::string>& contents,
                                         const GenParams& params,
                                         const std::function<void(const std::string&)>& on_progress) {
    if (!is_loaded() || roles.empty()) return "";

    auto append_str = [&](std::vector<int>& dst, const std::string& s) {
        auto v = encode_text(s);
        dst.insert(dst.end(), v.begin(), v.end());
    };

    const int kv_dim = cfg_.n_kv_heads * cfg_.head_dim;
    std::vector<float> logits;

    // 1. System Prompt KV Cache 永久快取（只需算一次，之後每次對話直接零延遲複製！）
    if (system_prompt != cached_sys_prompt_) {
        std::vector<int> sys_ids;
        if (!system_prompt.empty()) {
            sys_ids.push_back(IM_START_ID);
            append_str(sys_ids, "system\n" + system_prompt);
            sys_ids.push_back(IM_END_ID);
            append_str(sys_ids, "\n");
        }
        cached_sys_len_ = static_cast<int>(sys_ids.size());
        sys_k_cache_.assign(static_cast<size_t>(cfg_.n_layers) * std::max(1, cached_sys_len_) * kv_dim, 0.0f);
        sys_v_cache_.assign(static_cast<size_t>(cfg_.n_layers) * std::max(1, cached_sys_len_) * kv_dim, 0.0f);

        for (int i = 0; i < cached_sys_len_; i++) {
            if (on_progress && (i % 8 == 0 || i + 1 == cached_sys_len_)) {
                on_progress("首次初始化提示詞 (" + std::to_string(i + 1) + "/" + std::to_string(cached_sys_len_) + ")…");
            }
            forward_token(sys_ids[i], i, run_k_cache_, run_v_cache_, logits, false);
        }
        // 備份每個層前 cached_sys_len_ 個 KV
        for (int l = 0; l < cfg_.n_layers; l++) {
            size_t src_off = static_cast<size_t>(l) * cfg_.max_seq * kv_dim;
            size_t dst_off = static_cast<size_t>(l) * cached_sys_len_ * kv_dim;
            std::memcpy(sys_k_cache_.data() + dst_off, run_k_cache_.data() + src_off,
                        static_cast<size_t>(cached_sys_len_) * kv_dim * sizeof(float));
            std::memcpy(sys_v_cache_.data() + dst_off, run_v_cache_.data() + src_off,
                        static_cast<size_t>(cached_sys_len_) * kv_dim * sizeof(float));
        }
        cached_sys_prompt_ = system_prompt;
    } else if (cached_sys_len_ > 0) {
        // 從快取瞬間還原 System Prompt KV（< 1 ms！）
        for (int l = 0; l < cfg_.n_layers; l++) {
            size_t src_off = static_cast<size_t>(l) * cached_sys_len_ * kv_dim;
            size_t dst_off = static_cast<size_t>(l) * cfg_.max_seq * kv_dim;
            std::memcpy(run_k_cache_.data() + dst_off, sys_k_cache_.data() + src_off,
                        static_cast<size_t>(cached_sys_len_) * kv_dim * sizeof(float));
            std::memcpy(run_v_cache_.data() + dst_off, sys_v_cache_.data() + src_off,
                        static_cast<size_t>(cached_sys_len_) * kv_dim * sizeof(float));
        }
    }

    // 2. 僅編碼對話輪次（最多最近 4 輪）
    std::vector<int> turn_ids;
    size_t start_turn = (roles.size() > 4) ? (roles.size() - 4) : 0;
    for (size_t i = start_turn; i < roles.size(); i++) {
        std::string rname = (roles[i] == "user") ? "user" : "assistant";
        turn_ids.push_back(IM_START_ID);
        append_str(turn_ids, rname + "\n" + contents[i]);
        turn_ids.push_back(IM_END_ID);
        append_str(turn_ids, "\n");
    }
    turn_ids.push_back(IM_START_ID);
    append_str(turn_ids, "assistant\n");
    turn_ids.push_back(THINK_START_ID);
    append_str(turn_ids, "\n\n");
    turn_ids.push_back(THINK_END_ID);
    append_str(turn_ids, "\n\n");

    int pos = cached_sys_len_;
    int avail = cfg_.max_seq - pos - 16;
    if (static_cast<int>(turn_ids.size()) > avail) {
        turn_ids.resize(std::max(1, avail));
    }

    for (size_t i = 0; i < turn_ids.size(); i++) {
        forward_token(turn_ids[i], pos, run_k_cache_, run_v_cache_, logits, i + 1 == turn_ids.size());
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

        if (next_id == EOS_ID || next_id == IM_END_ID) break;
        gen_ids.push_back(next_id);
        if (on_progress) {
            on_progress(decode_tokens(gen_ids));
        }
        forward_token(next_id, pos, run_k_cache_, run_v_cache_, logits, true);
        pos++;
    }

    return decode_tokens(gen_ids);
}

} // namespace whyllm
