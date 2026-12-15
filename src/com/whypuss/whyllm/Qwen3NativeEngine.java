package com.whypuss.whyllm;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.List;

/**
 * Qwen3 (0.6B / 1.7B / 4B) MLX 4-bit .safetensors 原生 C++17 ARM64 NEON 推論引擎（含 KV Cache 快取與串流打字機）
 */
public class Qwen3NativeEngine {

    public interface StreamCallback {
        void onUpdate(String text);
    }

    // 與訓練時 100% 一致的系統提示（首次算完即永久 KV Cache，後續每輪 < 1 ms 直接複用！）
    public static final String PHONE_AGENT_SYSTEM_PROMPT =
        "你是 whyllm 手機智慧管家。你可以正常與使用者聊天，也能透過工具控制手機與操作螢幕。\n"
            + "可用工具：\n"
            + "- <tool>open_app(\"App名稱\")</tool>：打開任意已安裝 App\n"
            + "- <tool>flashlight(\"on\"|\"off\")</tool>：開關手電筒\n"
            + "- <tool>set_alarm(時, 分, \"標籤\")</tool>：設鬧鐘\n"
            + "- <tool>set_timer(秒數, \"標籤\")</tool>：設倒數計時\n"
            + "- <tool>get_battery()</tool>：查詢電量\n"
            + "- <tool>set_volume(\"up\"|\"down\"|\"mute\")</tool>：調整音量\n"
            + "- <tool>open_settings(\"wifi\"|\"bluetooth\"|\"display\"|\"sound\"|\"battery\"|\"main\")</tool>：開系統設定\n"
            + "- <tool>web_search(\"關鍵字\")</tool>：網頁搜尋\n"
            + "- <tool>dial(\"電話號碼\")</tool>：打開撥號盤\n"
            + "- <tool>tap(編號)</tool>：點擊螢幕元素\n"
            + "- <tool>input_text(編號, \"文字\")</tool>：在輸入框填入文字\n"
            + "- <tool>scroll(\"down\"|\"up\"|\"left\"|\"right\")</tool>：滑動螢幕\n"
            + "- <tool>back()</tool> / <tool>home()</tool>：返回或回桌面\n"
            + "- <tool>done(\"結果說明\")</tool>：完成任務回報\n"
            + "規則：需要操作手機時只輸出對應的 <tool>...</tool>；一般聊天或資訊不足時直接用自然語言回覆。";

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
        int topK, float topP, float minP, int penaltyLastN, float penaltyRepeat, int seed,
        StreamCallback callback
    );

    public static String load(Context ctx, File safetensorsFile) throws Exception {
        if (!libLoaded) {
            throw new IllegalStateException("未載入原生 ARM64 NEON 引擎 libwhyllm_gemma3.so");
        }
        File vocabFile = ensureVocabExtracted(ctx);
        boolean ok = nativeLoad(safetensorsFile.getAbsolutePath(), vocabFile.getAbsolutePath());
        if (!ok) {
            throw new IllegalStateException("Qwen3 載入失敗：" + nativeLastError());
        }
        return nativeModelInfo();
    }

    public static void unload() {
        if (libLoaded) nativeUnload();
    }

    public static String chatMultiTurn(String systemPrompt, List<String> roles, List<String> contents,
                                       GenerationConfig cfg, StreamCallback callback) {
        if (!libLoaded) return "";
        if (cfg == null) cfg = GenerationConfig.defaults();
        int maxTok = Math.max(48, Math.min(cfg.nPredict, 256));
        return nativeChatMultiTurn(
            systemPrompt != null ? systemPrompt : PHONE_AGENT_SYSTEM_PROMPT,
            roles.toArray(new String[0]),
            contents.toArray(new String[0]),
            maxTok, cfg.temperature, cfg.topK, cfg.topP, cfg.minP,
            cfg.penaltyLastN, cfg.penaltyRepeat, cfg.seed,
            callback
        );
    }

    private static File ensureVocabExtracted(Context ctx) throws Exception {
        File out = new File(ctx.getFilesDir(), "qwen3_vocab.bin");
        if (out.exists() && out.length() > 500_000) return out;
        try (InputStream is = ctx.getAssets().open("qwen3_vocab.bin");
             FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
        }
        return out;
    }
}
