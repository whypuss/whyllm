#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

namespace whyllm {

struct GenParams {
    int max_tokens = 128;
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

// 動態從 safetensors 標頭自動偵測 Gemma-3-270M / Gemma-3-1B 規格
struct Gemma3Config {
    int vocab_size = 262144;
    int d_model = 640;
    int n_layers = 18;
    int n_heads = 4;
    int n_kv_heads = 1;
    int head_dim = 256;
    int d_ff = 2048;
    int max_seq = 1024;
    int sliding_window = 512;
};

// 輕量常駐執行緒池（消除每次 matvec 重建 std::thread 的開銷）
class SimpleThreadPool {
public:
    explicit SimpleThreadPool(int n_threads = 4);
    ~SimpleThreadPool();
    void parallel_for(int n_items, const std::function<void(int, int)>& fn);

private:
    std::vector<std::thread> workers_;
    std::mutex mu_;
    std::condition_variable cv_work_;
    std::condition_variable cv_done_;
    std::function<void(int, int)> task_;
    int total_items_ = 0;
    int active_workers_ = 0;
    uint64_t generation_ = 0;
    bool stop_ = false;
};

class Gemma3Engine {
public:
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
    const Gemma3Config& config() const { return cfg_; }

    std::vector<int> encode_text(const std::string& text) const;
    std::string decode_tokens(const std::vector<int>& ids) const;

    // 支援多輪對話（roles 與 contents 成對傳入："user" / "model"）
    std::string chat_multi_turn(const std::string& system_prompt,
                                const std::vector<std::string>& roles,
                                const std::vector<std::string>& contents,
                                const GenParams& params);

private:
    void* mapped_ptr_ = nullptr;
    size_t mapped_size_ = 0;
    int fd_ = -1;

    Gemma3Config cfg_;
    Q4Tensor embed_tokens_;
    const uint16_t* final_norm_ = nullptr;
    std::vector<Gemma3Layer> layers_;

    std::vector<float> rope_cos_local_, rope_sin_local_;
    std::vector<float> rope_cos_global_, rope_sin_global_;

    std::vector<std::string> id_to_tok_;
    std::unordered_map<std::string, int> tok_to_id_;
    int max_tok_bytes_ = 24;

    SimpleThreadPool pool_{4};

    void matvec_q4(const Q4Tensor& t, const float* x, float* out);
    void forward_token(int token_id, int pos,
                       std::vector<float>& k_cache, std::vector<float>& v_cache,
                       std::vector<float>& logits_out, bool compute_logits);
};

} // namespace whyllm
