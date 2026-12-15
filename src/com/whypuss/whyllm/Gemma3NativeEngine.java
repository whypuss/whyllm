package com.whypuss.whyllm;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Gemma-3-270M MLX 4-bit .safetensors 原生 C++17 ARM64 NEON 推論引擎（透過 JNI + mmap，零 Java 堆積壓力）
 */
public class Gemma3NativeEngine {

    public static final String SYSTEM_PROMPT =
        "你是 whyllm 離線助手。遇到數學計算或應用題時，請直接輸出精確的可執行算式 "
            + "<calc>算式</calc> 交給內建計算引擎求解；一般日常對話請直接用自然語言簡潔回答。";

    private static boolean libLoaded = false;

    static {
        try {
            System.loadLibrary("whyllm_gemma3");
            libLoaded = true;
        } catch (Throwable ignored) {
            libLoaded = false;
        }
    }

    public static boolean isNativeAvailable() {
        return libLoaded;
    }

    private static native boolean nativeLoad(String safetensorsPath, String vocabPath);
    private static native void nativeUnload();
    private static native String nativeLastError();
    private static native String nativeChat(
        String sys, String user, int maxTokens, float temperature,
        int topK, float topP, float minP, int penaltyLastN, float penaltyRepeat, int seed
    );

    public static boolean load(Context ctx, File safetensorsFile) throws Exception {
        if (!libLoaded) {
            throw new IllegalStateException("未載入原生 ARM64 NEON 引擎 libwhyllm_gemma3.so");
        }
        File vocabFile = ensureVocabExtracted(ctx);
        boolean ok = nativeLoad(safetensorsFile.getAbsolutePath(), vocabFile.getAbsolutePath());
        if (!ok) {
            throw new IllegalStateException("Gemma-3 載入失敗：" + nativeLastError());
        }
        return true;
    }

    public static void unload() {
        if (libLoaded) nativeUnload();
    }

    public static String chat(String userPrompt, GenerationConfig cfg) {
        if (!libLoaded) return "";
        if (cfg == null) cfg = GenerationConfig.defaults();
        int maxTok = Math.max(32, Math.min(cfg.nPredict, 192));
        return nativeChat(
            SYSTEM_PROMPT, userPrompt, maxTok, cfg.temperature,
            cfg.topK, cfg.topP, cfg.minP, cfg.penaltyLastN, cfg.penaltyRepeat, cfg.seed
        );
    }

    private static File ensureVocabExtracted(Context ctx) throws Exception {
        File out = new File(ctx.getFilesDir(), "gemma3_vocab.bin");
        if (out.exists() && out.length() > 1_000_000) return out;
        try (InputStream is = ctx.getAssets().open("gemma3_vocab.bin");
             FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
        }
        return out;
    }
}
