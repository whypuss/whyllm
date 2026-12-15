#include <jni.h>
#include <mutex>
#include <string>
#include <vector>

#include "qwen3_engine.hpp"

namespace {
std::mutex g_q3_mutex;
whyllm::Qwen3Engine g_q3_engine;
std::string g_q3_last_err;
} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_whypuss_whyllm_Qwen3NativeEngine_nativeLoad(
    JNIEnv* env, jclass, jstring jSafetensorsPath, jstring jVocabPath) {
    const char* sPath = env->GetStringUTFChars(jSafetensorsPath, nullptr);
    const char* vPath = env->GetStringUTFChars(jVocabPath, nullptr);
    std::string sp(sPath ? sPath : "");
    std::string vp(vPath ? vPath : "");
    if (sPath) env->ReleaseStringUTFChars(jSafetensorsPath, sPath);
    if (vPath) env->ReleaseStringUTFChars(jVocabPath, vPath);

    std::lock_guard<std::mutex> lk(g_q3_mutex);
    g_q3_last_err.clear();
    return g_q3_engine.load(sp, vp, g_q3_last_err) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_whypuss_whyllm_Qwen3NativeEngine_nativeUnload(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lk(g_q3_mutex);
    g_q3_engine.unload();
}

JNIEXPORT jstring JNICALL
Java_com_whypuss_whyllm_Qwen3NativeEngine_nativeLastError(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lk(g_q3_mutex);
    return env->NewStringUTF(g_q3_last_err.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_whypuss_whyllm_Qwen3NativeEngine_nativeModelInfo(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lk(g_q3_mutex);
    if (!g_q3_engine.is_loaded()) return env->NewStringUTF("");
    const auto& c = g_q3_engine.config();
    std::string info = "Qwen3 " + std::to_string(c.n_layers) + "L·d" + std::to_string(c.d_model);
    return env->NewStringUTF(info.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_whypuss_whyllm_Qwen3NativeEngine_nativeChatMultiTurn(
    JNIEnv* env, jclass, jstring jSys, jobjectArray jRoles, jobjectArray jContents,
    jint maxTokens, jfloat temperature, jint topK, jfloat topP,
    jfloat minP, jint penaltyLastN, jfloat penaltyRepeat, jint seed,
    jobject jCallback) {

    const char* sysC = env->GetStringUTFChars(jSys, nullptr);
    std::string sysStr(sysC ? sysC : "");
    if (sysC) env->ReleaseStringUTFChars(jSys, sysC);

    jsize n = env->GetArrayLength(jRoles);
    std::vector<std::string> roles, contents;
    roles.reserve(n);
    contents.reserve(n);
    for (jsize i = 0; i < n; i++) {
        jstring jr = static_cast<jstring>(env->GetObjectArrayElement(jRoles, i));
        jstring jc = static_cast<jstring>(env->GetObjectArrayElement(jContents, i));
        const char* rc = env->GetStringUTFChars(jr, nullptr);
        const char* cc = env->GetStringUTFChars(jc, nullptr);
        roles.emplace_back(rc ? rc : "user");
        contents.emplace_back(cc ? cc : "");
        if (rc) env->ReleaseStringUTFChars(jr, rc);
        if (cc) env->ReleaseStringUTFChars(jc, cc);
        env->DeleteLocalRef(jr);
        env->DeleteLocalRef(jc);
    }

    whyllm::GenParams p;
    p.max_tokens = maxTokens;
    p.temperature = temperature;
    p.top_k = topK;
    p.top_p = topP;
    p.min_p = minP;
    p.penalty_last_n = penaltyLastN;
    p.penalty_repeat = penaltyRepeat;
    p.seed = seed;

    jmethodID onTokenMid = nullptr;
    if (jCallback != nullptr) {
        jclass cbCls = env->GetObjectClass(jCallback);
        if (cbCls != nullptr) {
            onTokenMid = env->GetMethodID(cbCls, "onUpdate", "(Ljava/lang/String;)V");
            env->DeleteLocalRef(cbCls);
        }
    }

    auto progress_cb = [&](const std::string& partial) {
        if (jCallback != nullptr && onTokenMid != nullptr) {
            jstring jp = env->NewStringUTF(partial.c_str());
            if (jp != nullptr) {
                env->CallVoidMethod(jCallback, onTokenMid, jp);
                env->DeleteLocalRef(jp);
            }
        }
    };

    std::function<void(const std::string&)> cb_fn;
    if (onTokenMid != nullptr) cb_fn = progress_cb;

    std::string out;
    {
        std::lock_guard<std::mutex> lk(g_q3_mutex);
        out = g_q3_engine.chat_multi_turn(sysStr, roles, contents, p, cb_fn);
    }
    return env->NewStringUTF(out.c_str());
}

} // extern "C"
