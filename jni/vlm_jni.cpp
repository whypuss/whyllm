#include <atomic>
#include <chrono>
#include <cstdio>
#include <jni.h>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

namespace {

std::mutex g_vlm_mu;
llama_model* g_model = nullptr;
llama_context* g_ctx = nullptr;
mtmd_context* g_mtmd = nullptr;
std::string g_err;
std::string g_backend = "CPU";
std::string g_last_bench;
std::atomic<bool> g_cancel{false};

void vlm_unload_locked() {
    if (g_mtmd) { mtmd_free(g_mtmd); g_mtmd = nullptr; }
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
}

std::string token_to_piece(const llama_vocab* vocab, llama_token tok) {
    char buf[256];
    int n = llama_token_to_piece(vocab, tok, buf, sizeof(buf), 0, true);
    if (n < 0) {
        std::vector<char> big(-n + 1);
        n = llama_token_to_piece(vocab, tok, big.data(), static_cast<int>(big.size()), 0, true);
        return (n > 0) ? std::string(big.data(), n) : "";
    }
    return (n > 0) ? std::string(buf, n) : "";
}

// 確保送往 JNI NewStringUTF 的字串停在完整 UTF-8 字元邊界，避免中文字／Emoji 拆半導致 CheckJNI 卡頓或亂碼
size_t valid_utf8_prefix_len(const std::string& s) {
    size_t n = s.size();
    if (n == 0) return 0;
    size_t i = n;
    while (i > 0 && i > n - 4) {
        unsigned char c = static_cast<unsigned char>(s[i - 1]);
        if ((c & 0x80) == 0) return n;
        if ((c & 0xC0) != 0x80) {
            size_t expected = 1;
            if ((c & 0xE0) == 0xC0) expected = 2;
            else if ((c & 0xF0) == 0xE0) expected = 3;
            else if ((c & 0xF8) == 0xF0) expected = 4;
            size_t have = n - (i - 1);
            return (have >= expected) ? n : (i - 1);
        }
        i--;
    }
    return n;
}

bool mtmd_abort_cb(struct ggml_tensor* /*t*/, bool ask, void* /*user_data*/) {
    if (ask) return true;
    return !g_cancel.load();
}

bool llama_abort_cb(void* /*user_data*/) {
    return g_cancel.load();
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_whypuss_whyllm_VlmNativeEngine_nativeLoad(
    JNIEnv* env, jclass, jstring jModelPath, jstring jMmprojPath, jint nThreads, jboolean useGpu) {
    const char* mp = env->GetStringUTFChars(jModelPath, nullptr);
    const char* mm = jMmprojPath ? env->GetStringUTFChars(jMmprojPath, nullptr) : nullptr;
    std::string model_path(mp ? mp : "");
    std::string mmproj_path(mm ? mm : "");
    if (mp) env->ReleaseStringUTFChars(jModelPath, mp);
    if (mm) env->ReleaseStringUTFChars(jMmprojPath, mm);

    std::lock_guard<std::mutex> lk(g_vlm_mu);
    vlm_unload_locked();
    g_err.clear();
    g_last_bench.clear();
    g_backend = "CPU KleidiAI";

    llama_backend_init();

    // 預留 2 顆核心給 Android UI / SurfaceFlinger，避免推論與系統搶核心
    int total_cores = nThreads > 0 ? nThreads : 8;
    int batch_threads = std::min(5, std::max(3, total_cores - 2));
    int decode_threads = std::min(4, batch_threads);
    int vision_threads = std::min(4, batch_threads);

    bool try_gpu = (useGpu == JNI_TRUE);
    for (int pass = 0; pass < (try_gpu ? 2 : 1); pass++) {
        bool gpu_now = try_gpu && (pass == 0);
        vlm_unload_locked();

        llama_model_params mparams = llama_model_default_params();
        mparams.n_gpu_layers = gpu_now ? 99 : 0;

        g_model = llama_model_load_from_file(model_path.c_str(), mparams);
        if (!g_model) {
            if (gpu_now) continue; // GPU 載入失敗自動無縫降級純 CPU
            g_err = "無法載入 GGUF 模型：" + model_path;
            return JNI_FALSE;
        }

        llama_context_params cparams = llama_context_default_params();
        cparams.n_ctx = 4096;
        // 關鍵效能修復（天璣 9400 Immortalis-G925 Vulkan）：
        // 1. n_ubatch=256 對齊 image_max_tokens=192，讓整張截圖單次通過 Vulkan 不拆碎；
        // 2. flash_attn 用 AUTO ＋ KV 用原生硬體 FP16（2B 僅 ~70MB），徹底避開 Mali 強制 FA+Q8_0 觸發 30 秒慢速標量退路！
        cparams.n_batch = 512;
        cparams.n_ubatch = 256;
        cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
        cparams.type_k = GGML_TYPE_F16;
        cparams.type_v = GGML_TYPE_F16;
        cparams.n_threads = decode_threads;
        cparams.n_threads_batch = batch_threads;
        cparams.abort_callback = llama_abort_cb;
        cparams.abort_callback_data = nullptr;

        g_ctx = llama_init_from_model(g_model, cparams);
        if (!g_ctx) {
            if (gpu_now) continue;
            g_err = "無法建立 llama_context";
            vlm_unload_locked();
            return JNI_FALSE;
        }

        if (!mmproj_path.empty()) {
            mtmd_context_params vparams = mtmd_context_params_default();
            // 視覺編碼器（mmproj ViT）走 Vulkan GPU（~1.5~2.5s，比純 CPU 的 15~20s 快 8 倍！），
            // 搭配 n_ubatch=128 切片與標準優先權保持系統流暢；若 GPU 不相容自動退回 CPU。
            vparams.use_gpu = gpu_now;
            vparams.n_threads = vision_threads;
            // 視覺編碼器切回 AUTO，避免在 ARM Mali/Immortalis Vulkan 強制開啟 FA 導致編譯/執行卡死 30 秒！
            vparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
            vparams.image_max_tokens = 192;
            vparams.cb_eval = mtmd_abort_cb;
            vparams.cb_eval_user_data = nullptr;
            vparams.print_timings = false;
            vparams.warmup = false;
            g_mtmd = mtmd_init_from_file(mmproj_path.c_str(), g_model, vparams);
            bool vis_on_gpu = gpu_now && (g_mtmd != nullptr);
            if (!g_mtmd && gpu_now) {
                vparams.use_gpu = false;
                g_mtmd = mtmd_init_from_file(mmproj_path.c_str(), g_model, vparams);
                vis_on_gpu = false;
            }
            if (!g_mtmd) {
                if (gpu_now) continue;
                g_err = "無法載入視覺投影檔 mmproj：" + mmproj_path;
                vlm_unload_locked();
                return JNI_FALSE;
            }
            g_backend = gpu_now ? (vis_on_gpu ? "Vulkan GPU" : "Vulkan GPU+視CPU") : "CPU KleidiAI";
            return JNI_TRUE;
        }
        g_backend = gpu_now ? "Vulkan GPU" : "CPU KleidiAI";
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_whypuss_whyllm_VlmNativeEngine_nativeBackendName(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lk(g_vlm_mu);
    return env->NewStringUTF(g_backend.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_whypuss_whyllm_VlmNativeEngine_nativeLastBenchmark(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lk(g_vlm_mu);
    return env->NewStringUTF(g_last_bench.c_str());
}

JNIEXPORT void JNICALL
Java_com_whypuss_whyllm_VlmNativeEngine_nativeUnload(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lk(g_vlm_mu);
    vlm_unload_locked();
}

JNIEXPORT jboolean JNICALL
Java_com_whypuss_whyllm_VlmNativeEngine_nativeHasVision(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lk(g_vlm_mu);
    return (g_mtmd != nullptr && mtmd_support_vision(g_mtmd)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_whypuss_whyllm_VlmNativeEngine_nativeLastError(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lk(g_vlm_mu);
    return env->NewStringUTF(g_err.c_str());
}

JNIEXPORT void JNICALL
Java_com_whypuss_whyllm_VlmNativeEngine_nativeCancel(JNIEnv*, jclass) {
    g_cancel.store(true);
}

JNIEXPORT jstring JNICALL
Java_com_whypuss_whyllm_VlmNativeEngine_nativeInfer(
    JNIEnv* env, jclass, jstring jSystem, jstring jUser,
    jbyteArray jRgb, jint imgW, jint imgH,
    jint maxTokens, jfloat temperature, jobject jCallback) {

    const char* sc = env->GetStringUTFChars(jSystem, nullptr);
    const char* uc = env->GetStringUTFChars(jUser, nullptr);
    std::string sys(sc ? sc : "");
    std::string usr(uc ? uc : "");
    if (sc) env->ReleaseStringUTFChars(jSystem, sc);
    if (uc) env->ReleaseStringUTFChars(jUser, uc);

    std::vector<unsigned char> rgb;
    if (jRgb != nullptr && imgW > 0 && imgH > 0) {
        jsize len = env->GetArrayLength(jRgb);
        rgb.resize(static_cast<size_t>(len));
        env->GetByteArrayRegion(jRgb, 0, len, reinterpret_cast<jbyte*>(rgb.data()));
    }

    jmethodID onUpdateMid = nullptr;
    if (jCallback != nullptr) {
        jclass cls = env->GetObjectClass(jCallback);
        if (cls) {
            onUpdateMid = env->GetMethodID(cls, "onUpdate", "(Ljava/lang/String;)V");
            env->DeleteLocalRef(cls);
        }
    }

    std::lock_guard<std::mutex> lk(g_vlm_mu);
    g_cancel.store(false);
    g_last_bench.clear();
    if (!g_model || !g_ctx) {
        return env->NewStringUTF("");
    }

    using Clock = std::chrono::steady_clock;
    auto t_start = Clock::now();

    // O(1) 清空 KV 索引表（data=false 避免每次推論強制同步清零整塊 GPU 顯存造成額外延遲）
    llama_memory_clear(llama_get_memory(g_ctx), false);
    const llama_vocab* vocab = llama_model_get_vocab(g_model);

    bool use_img = (!rgb.empty() && g_mtmd != nullptr && mtmd_support_vision(g_mtmd));
    std::string marker = use_img ? std::string(mtmd_default_marker()) : "";

    // ChatML 格式（相容 Qwen2.5-VL / Qwen3-VL / MAI-UI / UI-TARS）
    std::string full_prompt = "<|im_start|>system\n" + sys + "<|im_end|>\n"
        + "<|im_start|>user\n" + (use_img ? (marker + "\n") : "") + usr + "<|im_end|>\n"
        + "<|im_start|>assistant\n";

    llama_pos n_past = 0;
    int prompt_tok_count = 0;

    if (use_img) {
        mtmd_bitmap* bmp = mtmd_bitmap_init(static_cast<uint32_t>(imgW), static_cast<uint32_t>(imgH), rgb.data());
        const mtmd_bitmap* bmps[1] = { bmp };

        mtmd_input_text inp{};
        inp.text = full_prompt.c_str();
        inp.text_len = full_prompt.size();
        inp.add_special = true;
        inp.parse_special = true;

        mtmd_input_chunks* chunks = mtmd_input_chunks_init();
        int32_t tok_rc = mtmd_tokenize(g_mtmd, chunks, &inp, bmps, 1);
        mtmd_bitmap_free(bmp);
        if (tok_rc != 0) {
            mtmd_input_chunks_free(chunks);
            g_err = "mtmd_tokenize 失敗 (" + std::to_string(tok_rc) + ")";
            return env->NewStringUTF("");
        }

        // 對齊 n_ubatch=256，讓單張 224px 截圖（<=192 visual tokens）一次送進 Vulkan 評估，避免拆批卡頓
        int32_t eval_rc = mtmd_helper_eval_chunks(g_mtmd, g_ctx, chunks, 0, 0, 256, true, &n_past);
        mtmd_input_chunks_free(chunks);
        if (eval_rc != 0) {
            g_err = "mtmd_helper_eval_chunks 失敗 (" + std::to_string(eval_rc) + ")";
            return env->NewStringUTF("");
        }
        prompt_tok_count = static_cast<int>(n_past);
    } else {
        std::vector<llama_token> toks(full_prompt.size() + 32);
        int n_tok = llama_tokenize(vocab, full_prompt.c_str(), static_cast<int>(full_prompt.size()),
                                   toks.data(), static_cast<int>(toks.size()), true, true);
        if (n_tok <= 0) {
            g_err = "llama_tokenize 失敗";
            return env->NewStringUTF("");
        }
        // 嚴格對齊 n_ctx=4096（保留 512 token 給輸出，修復舊版 7300 > 4096 爆 KV 的 Bug！）
        const int max_prompt_toks = 3584;
        if (n_tok > max_prompt_toks) {
            n_tok = max_prompt_toks;
        }
        toks.resize(n_tok);
        prompt_tok_count = n_tok;

        // 分批送入 llama_decode（每批 128 tokens，且每批檢查 g_cancel 確保按停止鍵 <50ms 中斷）
        const int chunk_sz = 128;
        llama_batch pbatch = llama_batch_init(chunk_sz, 0, 1);
        for (int offset = 0; offset < n_tok; offset += chunk_sz) {
            if (g_cancel.load()) {
                llama_batch_free(pbatch);
                return env->NewStringUTF("");
            }
            int cur_n = std::min(chunk_sz, n_tok - offset);
            pbatch.n_tokens = cur_n;
            for (int i = 0; i < cur_n; i++) {
                pbatch.token[i] = toks[offset + i];
                pbatch.pos[i] = offset + i;
                pbatch.n_seq_id[i] = 1;
                pbatch.seq_id[i][0] = 0;
                pbatch.logits[i] = (offset + i == n_tok - 1) ? 1 : 0;
            }
            if (llama_decode(g_ctx, pbatch) != 0) {
                llama_batch_free(pbatch);
                g_err = "llama_decode (prompt chunk) 失敗";
                return env->NewStringUTF("");
            }
        }
        llama_batch_free(pbatch);
        n_past = n_tok;
    }

    auto t_prefill_done = Clock::now();
    double prefill_sec = std::chrono::duration<double>(t_prefill_done - t_start).count();

    if (g_cancel.load()) {
        return env->NewStringUTF("");
    }

    auto sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    if (temperature <= 0.001f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.95f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    llama_batch next_b = llama_batch_init(1, 0, 1);
    std::string out;
    int limit = maxTokens > 0 ? maxTokens : 128;
    int decoded_toks = 0;
    auto last_cb_time = Clock::now();
    size_t last_cb_len = 0;

    for (int step = 0; step < limit; step++) {
        if (g_cancel.load()) break;
        if (n_past >= 4094) break;
        llama_token tok = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_vocab_is_eog(vocab, tok)) break;
        out += token_to_piece(vocab, tok);
        decoded_toks++;

        // 關鍵防卡：串流 UI 更新節流至 80ms（最高 ~12fps），徹底消除每 token 60~80 次重排 ScrollView 導致的卡頓！
        if (jCallback != nullptr && onUpdateMid != nullptr) {
            auto now = Clock::now();
            auto elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(now - last_cb_time).count();
            if (elapsed_ms >= 80 || step == 0) {
                size_t safe_len = valid_utf8_prefix_len(out);
                if (safe_len > last_cb_len) {
                    std::string chunk = out.substr(0, safe_len);
                    jstring jp = env->NewStringUTF(chunk.c_str());
                    if (jp) {
                        env->CallVoidMethod(jCallback, onUpdateMid, jp);
                        env->DeleteLocalRef(jp);
                    }
                    last_cb_len = safe_len;
                    last_cb_time = now;
                }
            }
        }

        next_b.n_tokens = 1;
        next_b.token[0] = tok;
        next_b.pos[0] = n_past;
        next_b.n_seq_id[0] = 1;
        next_b.seq_id[0][0] = 0;
        next_b.logits[0] = 1;
        if (llama_decode(g_ctx, next_b) != 0) break;
        n_past++;
    }

    // 結束前補發最後一段未送出的串流文字
    if (jCallback != nullptr && onUpdateMid != nullptr) {
        size_t safe_len = valid_utf8_prefix_len(out);
        if (safe_len > last_cb_len) {
            std::string chunk = out.substr(0, safe_len);
            jstring jp = env->NewStringUTF(chunk.c_str());
            if (jp) {
                env->CallVoidMethod(jCallback, onUpdateMid, jp);
                env->DeleteLocalRef(jp);
            }
        }
    }

    auto t_end = Clock::now();
    double decode_sec = std::chrono::duration<double>(t_end - t_prefill_done).count();
    char bbuf[160];
    double dec_tps = (decode_sec > 0.005) ? (decoded_toks / decode_sec) : 0.0;
    if (use_img) {
        std::snprintf(bbuf, sizeof(bbuf), "視+Prefill %.2fs (%d tok) · Decode %.1f tok/s (%d tok)",
            prefill_sec, prompt_tok_count, dec_tps, decoded_toks);
    } else {
        double pre_tps = (prefill_sec > 0.005) ? (prompt_tok_count / prefill_sec) : 0.0;
        std::snprintf(bbuf, sizeof(bbuf), "Prefill %.0f tok/s (%d tok) · Decode %.1f tok/s (%d tok)",
            pre_tps, prompt_tok_count, dec_tps, decoded_toks);
    }
    g_last_bench = bbuf;

    llama_batch_free(next_b);
    llama_sampler_free(smpl);
    size_t final_len = valid_utf8_prefix_len(out);
    std::string safe_out = (final_len == out.size()) ? out : out.substr(0, final_len);
    return env->NewStringUTF(safe_out.c_str());
}

} // extern "C"
