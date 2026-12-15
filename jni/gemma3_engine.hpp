#pragma once

#include <cstdint>
#include <string>
#include <unordered_map>
#include <vector>

namespace whyllm {

struct GenParams {
    int max_tokens = 96;
    float temperature = 0.0f;
    int top_k = 40;
    float top_p = 0.95f;
    float min_p = 0.05f;
    int penalty_last_n = 64;
    float penalty_repeat = 1.0f;
    int seed = -1;
};

struct Q4Tensor {
    const uint32_t* weight = nullptr;  // [rows, cols / 8]
    const uint16_t* scales = nullptr;  // BF16 [rows, cols / 64]
    const uint16_t* biases = nullptr;  // BF16 [rows, cols / 64]
    int rows = 0;
    int cols = 0;
};

struct Gemma3Layer {
    const uint16_t* input_ln = nullptr;
    const uint16_t* post_attn_ln = nullptr;
    const uint16_t* pre_ff_ln = nullptr;
    const uint16_t* post_ff_ln = nullptr;
    const uint16_t* q_norm = nullptr;
    const uint16_t* k_norm = nullptr;

    Q4Tensor q_proj;
    Q4Tensor k_proj;
    Q4Tensor v_proj;
    Q4Tensor o_proj;
    Q4Tensor gate_proj;
    Q4Tensor up_proj;
    Q4Tensor down_proj;
    bool is_global = false;
};

class Gemma3Engine {
public:
    static constexpr int VOCAB_SIZE = 262144;
    static constexpr int D = 640;
    static constexpr int N_LAYERS = 18;
    static constexpr int N_HEADS = 4;
    static constexpr int N_KV_HEADS = 1;
    static constexpr int HEAD_DIM = 256;
    static constexpr int D_FF = 2048;
    static constexpr int GROUP_SIZE = 64;
    static constexpr int MAX_SEQ = 512;
    static constexpr int BOS_ID = 2;
    static constexpr int EOS_ID = 1;
    static constexpr int START_TURN_ID = 105;
    static constexpr int END_TURN_ID = 106;
    static constexpr int NL_ID = 107;

    Gemma3Engine() = default;
    ~Gemma3Engine();

    bool load(const std::string& safetensors_path, const std::string& vocab_bin_path, std::string& err_out);
    void unload();
    bool is_loaded() const { return mapped_ptr_ != nullptr && !id_to_tok_.empty(); }

    std::vector<int> encode_text(const std::string& text) const;
    std::string decode_tokens(const std::vector<int>& ids) const;

    std::string chat(const std::string& system_prompt, const std::string& user_prompt, const GenParams& params);

private:
    void* mapped_ptr_ = nullptr;
    size_t mapped_size_ = 0;
    int fd_ = -1;

    Q4Tensor embed_tokens_;
    const uint16_t* final_norm_ = nullptr;
    Gemma3Layer layers_[N_LAYERS];

    // Precomputed RoPE tables [MAX_SEQ * (HEAD_DIM/2)]
    std::vector<float> rope_cos_local_, rope_sin_local_;
    std::vector<float> rope_cos_global_, rope_sin_global_;

    // Tokenizer
    std::vector<std::string> id_to_tok_;
    std::unordered_map<std::string, int> tok_to_id_;
    int max_tok_bytes_ = 24;

    void forward_token(int token_id, int pos,
                       std::vector<float>& k_cache, std::vector<float>& v_cache,
                       std::vector<float>& logits_out, bool compute_logits);
};

} // namespace whyllm
