#include <atomic>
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
    g_backend = "CPU KleidiAI";

    llama_backend_init();

    // 預留 2 顆核心給 Android UI / SurfaceFlinger，避免跑視覺分析時整台手機卡頓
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
        cparams.n_batch = 512;
        cparams.n_ubatch = 512;
        cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
        cparams.type_k = GGML_TYPE_Q8_0;
        cparams.type_v = GGML_TYPE_Q8_0;
        cparams.n_threads = decode_threads;
        cparams.n_threads_batch = batch_threads;

        g_ctx = llama_init_from_model(g_model, cparams);
        if (!g_ctx) {
            if (gpu_now) continue;
            g_err = "無法建立 llama_context";
            vlm_unload_locked();
            return JNI_FALSE;
        }

        if (!mmproj_path.empty()) {
            mtmd_context_params vparams = mtmd_context_params_default();
            vparams.use_gpu = gpu_now;
            vparams.n_threads = vision_threads;
            vparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
            vparams.image_max_tokens = 256; // 限制動態解析度視覺 token 上限，大幅降低視覺編碼耗時與卡頓
            vparams.print_timings = false;
            vparams.warmup = false;
            g_mtmd = mtmd_init_from_file(mmproj_path.c_str(), g_model, vparams);
            if (!g_mtmd && gpu_now) {
                // 視覺編碼器若 GPU 不相容，自動退回 CPU 編碼器但保留 LLM 跑 Vulkan GPU！
                vparams.use_gpu = false;
                g_mtmd = mtmd_init_from_file(mmproj_path.c_str(), g_model, vparams);
            }
            if (!g_mtmd) {
                if (gpu_now) continue;
                g_err = "無法載入視覺投影檔 mmproj：" + mmproj_path;
                vlm_unload_locked();
                return JNI_FALSE;
            }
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
    if (!g_model || !g_ctx) {
        return env->NewStringUTF("");
    }

    // 每次推理清空 KV Cache 確保乾淨單步視覺決策
    llama_memory_clear(llama_get_memory(g_ctx), true);
    const llama_vocab* vocab = llama_model_get_vocab(g_model);

    bool use_img = (!rgb.empty() && g_mtmd != nullptr && mtmd_support_vision(g_mtmd));
    std::string marker = use_img ? std::string(mtmd_default_marker()) : "";

    // ChatML 格式（相容 Qwen2.5-VL / Qwen3-VL）
    std::string full_prompt = "<|im_start|>system\n" + sys + "<|im_end|>\n"
        + "<|im_start|>user\n" + (use_img ? (marker + "\n") : "") + usr + "<|im_end|>\n"
        + "<|im_start|>assistant\n";

    llama_pos n_past = 0;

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

        int32_t eval_rc = mtmd_helper_eval_chunks(g_mtmd, g_ctx, chunks, 0, 0, 512, true, &n_past);
        mtmd_input_chunks_free(chunks);
        if (eval_rc != 0) {
            g_err = "mtmd_helper_eval_chunks 失敗 (" + std::to_string(eval_rc) + ")";
            return env->NewStringUTF("");
        }
    } else {
        std::vector<llama_token> toks(full_prompt.size() + 32);
        int n_tok = llama_tokenize(vocab, full_prompt.c_str(), static_cast<int>(full_prompt.size()),
                                   toks.data(), static_cast<int>(toks.size()), true, true);
        if (n_tok <= 0) {
            g_err = "llama_tokenize 失敗";
            return env->NewStringUTF("");
        }
        // 防超長純文字（如 200 條貼文分批總結／復盤）超出 8192 n_ctx，保留輸出空間
        const int max_prompt_toks = 7300;
        if (n_tok > max_prompt_toks) {
            n_tok = max_prompt_toks;
        }
        toks.resize(n_tok);
        // 分批送入 llama_decode（每批 <= 512 tokens），徹底解決 >512 token 復盤／總結靜默失敗！
        const int chunk_sz = 512;
        llama_batch pbatch = llama_batch_init(chunk_sz, 0, 1);
        for (int offset = 0; offset < n_tok; offset += chunk_sz) {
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
    for (int step = 0; step < limit; step++) {
        if (g_cancel.load()) break;
        llama_token tok = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_vocab_is_eog(vocab, tok)) break;
        out += token_to_piece(vocab, tok);

        if (jCallback != nullptr && onUpdateMid != nullptr) {
            jstring jp = env->NewStringUTF(out.c_str());
            if (jp) {
                env->CallVoidMethod(jCallback, onUpdateMid, jp);
                env->DeleteLocalRef(jp);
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

    llama_batch_free(next_b);
    llama_sampler_free(smpl);
    return env->NewStringUTF(out.c_str());
}

} // extern "C"
