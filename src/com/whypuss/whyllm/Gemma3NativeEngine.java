package com.whypuss.whyllm;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.List;

/**
 * Gemma-3 (270M / 1B) MLX 4-bit .safetensors 原生 C++17 ARM64 NEON 推論引擎（多輪記憶 + 常駐執行緒池）
 */
public class Gemma3NativeEngine {

    public static final String[] MODE_NAMES = {
        "全能助理（數學 + 手機工具）",
        "純聊天模式",
        "中英互譯模式",
        "程式開發模式"
    };

    public static final String[] MODE_PROMPTS = {
        "你是 whyllm 離線助手。遇到數學計算或應用題時，請直接輸出精確的可執行算式 "
            + "<calc>算式</calc> 交給內建計算引擎求解；需要控制手機時可輸出 "
            + "<tool>flashlight(on)</tool>、<tool>set_timer(60, 計時)</tool>、<tool>set_alarm(7, 30, 起床)</tool>、"
            + "<tool>get_battery()</tool>、<tool>open_settings(wifi)</tool> 或 <tool>open_app(名稱)</tool>；"
            + "一般日常對話請直接用自然語言簡潔回答。",
        "你是 whyllm 離線助手，請用自然、親切、簡潔的繁體中文或英文與使用者對話。",
        "你是專業的中英互譯助手。若使用者輸入中文請翻譯成自然道地的英文；若輸入英文請翻譯成流暢的繁體中文，只輸出翻譯結果。",
        "你是精簡的程式設計助手，請直接給出乾淨可執行的程式碼與重點說明。"
    };

    private static boolean libLoaded = false;

    static {
        try {
            System.loadLibrary("whyllm_gemma3");
            libLoaded = true;
        } catch (Throwable ignored) {
            libLoaded = false;
        }
    }

    private static native boolean nativeLoad(String safetensorsPath, String vocabPath);
    private static native void nativeUnload();
    private static native String nativeLastError();
    private static native String nativeModelInfo();
    private static native String nativeChatMultiTurn(
        String sys, String[] roles, String[] contents, int maxTokens, float temperature,
        int topK, float topP, float minP, int penaltyLastN, float penaltyRepeat, int seed
    );

    public static String load(Context ctx, File safetensorsFile) throws Exception {
        if (!libLoaded) {
            throw new IllegalStateException("未載入原生 ARM64 NEON 引擎 libwhyllm_gemma3.so");
        }
        File vocabFile = ensureVocabExtracted(ctx);
        boolean ok = nativeLoad(safetensorsFile.getAbsolutePath(), vocabFile.getAbsolutePath());
        if (!ok) {
            throw new IllegalStateException("Gemma-3 載入失敗：" + nativeLastError());
        }
        return nativeModelInfo();
    }

    public static void unload() {
        if (libLoaded) nativeUnload();
    }

    public static String chatMultiTurn(String systemPrompt, List<String> roles, List<String> contents, GenerationConfig cfg) {
        if (!libLoaded) return "";
        if (cfg == null) cfg = GenerationConfig.defaults();
        int maxTok = Math.max(32, Math.min(cfg.nPredict, 256));
        return nativeChatMultiTurn(
            systemPrompt != null ? systemPrompt : MODE_PROMPTS[0],
            roles.toArray(new String[0]),
            contents.toArray(new String[0]),
            maxTok, cfg.temperature, cfg.topK, cfg.topP, cfg.minP,
            cfg.penaltyLastN, cfg.penaltyRepeat, cfg.seed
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
