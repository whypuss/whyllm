#include <jni.h>
#include <mutex>
#include <string>

#include "gemma3_engine.hpp"

namespace {
std::mutex g_mutex;
whyllm::Gemma3Engine g_engine;
std::string g_last_err;
} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_whypuss_whyllm_Gemma3NativeEngine_nativeLoad(
    JNIEnv* env, jclass, jstring jSafetensorsPath, jstring jVocabPath) {
    const char* sPath = env->GetStringUTFChars(jSafetensorsPath, nullptr);
    const char* vPath = env->GetStringUTFChars(jVocabPath, nullptr);
    std::string sp(sPath ? sPath : "");
    std::string vp(vPath ? vPath : "");
    if (sPath) env->ReleaseStringUTFChars(jSafetensorsPath, sPath);
    if (vPath) env->ReleaseStringUTFChars(jVocabPath, vPath);

    std::lock_guard<std::mutex> lk(g_mutex);
    g_last_err.clear();
    bool ok = g_engine.load(sp, vp, g_last_err);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_whypuss_whyllm_Gemma3NativeEngine_nativeUnload(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lk(g_mutex);
    g_engine.unload();
}

JNIEXPORT jstring JNICALL
Java_com_whypuss_whyllm_Gemma3NativeEngine_nativeLastError(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lk(g_mutex);
    return env->NewStringUTF(g_last_err.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_whypuss_whyllm_Gemma3NativeEngine_nativeChat(
    JNIEnv* env, jclass, jstring jSys, jstring jUser,
    jint maxTokens, jfloat temperature, jint topK, jfloat topP,
    jfloat minP, jint penaltyLastN, jfloat penaltyRepeat, jint seed) {

    const char* sysC = env->GetStringUTFChars(jSys, nullptr);
    const char* usrC = env->GetStringUTFChars(jUser, nullptr);
    std::string sysStr(sysC ? sysC : "");
    std::string usrStr(usrC ? usrC : "");
    if (sysC) env->ReleaseStringUTFChars(jSys, sysC);
    if (usrC) env->ReleaseStringUTFChars(jUser, usrC);

    whyllm::GenParams p;
    p.max_tokens = maxTokens;
    p.temperature = temperature;
    p.top_k = topK;
    p.top_p = topP;
    p.min_p = minP;
    p.penalty_last_n = penaltyLastN;
    p.penalty_repeat = penaltyRepeat;
    p.seed = seed;

    std::string out;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        out = g_engine.chat(sysStr, usrStr, p);
    }
    return env->NewStringUTF(out.c_str());
}

} // extern "C"
