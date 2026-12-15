#pragma once

#include "gemma3_engine.hpp"

#include <cstdint>
#include <functional>
#include <string>
#include <unordered_map>
#include <vector>

namespace whyllm {

struct Qwen3Config {
    int vocab_size = 151936;
    int d_model = 2048;
    int n_layers = 28;
    int n_heads = 16;
    int n_kv_heads = 8;
    int head_dim = 128;
    int d_ff = 6144;
    int max_seq = 1024;
    float rope_theta = 1000000.0f;
};

struct Qwen3Layer {
    const uint16_t* input_ln = nullptr;
    const uint16_t* post_attn_ln = nullptr;
    const uint16_t* q_norm = nullptr;
    const uint16_t* k_norm = nullptr;

    Q4Tensor q_proj;
    Q4Tensor k_proj;
    Q4Tensor v_proj;
    Q4Tensor o_proj;
    Q4Tensor gate_proj;
    Q4Tensor up_proj;
    Q4Tensor down_proj;
};

class Qwen3Engine {
public:
    static constexpr int EOS_ID = 151643;
    static constexpr int IM_START_ID = 151644;
    static constexpr int IM_END_ID = 151645;
    static constexpr int THINK_START_ID = 151667;
    static constexpr int THINK_END_ID = 151668;

    Qwen3Engine() = default;
    ~Qwen3Engine();

    bool load(const std::string& safetensors_path, const std::string& vocab_bin_path, std::string& err_out);
    void unload();
    bool is_loaded() const { return mapped_ptr_ != nullptr && !id_to_bytes_.empty(); }
    const Qwen3Config& config() const { return cfg_; }

    std::vector<int> encode_text(const std::string& text) const;
    std::string decode_tokens(const std::vector<int>& ids) const;

    // 支援即時串流回呼 on_delta(目前完整文字或狀態)，並自動快取 System Prompt KV Cache
    std::string chat_multi_turn(const std::string& system_prompt,
                                const std::vector<std::string>& roles,
                                const std::vector<std::string>& contents,
                                const GenParams& params,
                                const std::function<void(const std::string&)>& on_progress = nullptr);

private:
    void* mapped_ptr_ = nullptr;
    size_t mapped_size_ = 0;
    int fd_ = -1;

    Qwen3Config cfg_;
    Q4Tensor embed_tokens_;
    Q4Tensor lm_head_;
    bool has_separate_lm_head_ = false;
    const uint16_t* final_norm_ = nullptr;
    std::vector<Qwen3Layer> layers_;

    std::vector<float> rope_cos_, rope_sin_;

    // 可重複使用的工作緩衝區（零 forward 內 malloc）
    std::vector<float> buf_x_, buf_xn_, buf_proj_, buf_q_, buf_k_, buf_v_, buf_attn_, buf_gate_, buf_up_, buf_scores_;

    // System Prompt KV Cache 快取（換系統提示詞才重算，平常 0ms 直接沿用！）
    std::string cached_sys_prompt_;
    int cached_sys_len_ = 0;
    std::vector<float> sys_k_cache_, sys_v_cache_;
    std::vector<float> run_k_cache_, run_v_cache_;

    std::vector<std::string> id_to_bytes_;
    std::unordered_map<std::string, int> bytes_to_id_;
    int single_byte_id_[256];
    int max_tok_bytes_ = 24;

    SimpleThreadPool pool_{6};

    void matvec_q4(const Q4Tensor& t, const float* x, float* out);
    void forward_token(int token_id, int pos,
                       std::vector<float>& k_cache, std::vector<float>& v_cache,
                       std::vector<float>& logits_out, bool compute_logits);
};

} // namespace whyllm
