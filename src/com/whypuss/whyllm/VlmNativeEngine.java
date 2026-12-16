package com.whypuss.whyllm;

import java.io.File;

/**
 * 100% 手機本地視覺語言模型引擎（基於 Android NDK 編譯的 llama.cpp + libmtmd，支援 Qwen3-VL-4B / Qwen2.5-VL-3B）
 */
public class VlmNativeEngine {

    public static final String VISUAL_AGENT_SYSTEM_PROMPT =
        "你是 whyllm 本地視覺手機代理，負責看懂手機截圖並逐步操作小紅書與其他 App。\n"
            + "【小紅書保存圖片標準步驟】\n"
            + "1. 在雙欄瀑布流首頁：若看到符合條件的貼文封面，用 tap(x, y) 點進貼文；若沒有才 scroll(\"down\")。\n"
            + "2. 進入貼文詳情頁後（上方是大圖、下方是標題/留言）：千萬不要滑動留言區！請直接用 long_press(x, y) 長按大圖中央（約 500, 350）呼出保存選單。\n"
            + "3. 看到底部彈出選單出現「保存圖片 / 保存图片 / 保存」按鈕時，用 tap(x, y) 點擊它；點完後下一步輸出 done(\"已保存圖片到相冊\")。\n\n"
            + "請只輸出一個精確動作（座標範圍 0~1000）：\n"
            + "- <action>tap(x, y)</action>：點擊指定座標\n"
            + "- <action>long_press(x, y)</action>：長按圖片呼出保存選單\n"
            + "- <action>input_text(x, y, \"文字\")</action>：點擊輸入框並輸入文字\n"
            + "- <action>scroll(\"down\"|\"up\")</action>：滑動瀏覽更多內容\n"
            + "- <action>collect(title=\"標題\", summary=\"重點\")</action>：擷取當前貼文重點存檔\n"
            + "- <action>back()</action>：返回上一頁\n"
            + "- <action>done(\"完成總結\")</action>：任務完成回報";

    private static boolean libLoaded = false;

    static {
        try {
            System.loadLibrary("ggml-base");
            System.loadLibrary("ggml-cpu");
            System.loadLibrary("ggml");
            System.loadLibrary("llama");
            System.loadLibrary("mtmd");
            System.loadLibrary("whyllm_vlm");
            libLoaded = true;
        } catch (Throwable ignored) {
            libLoaded = false;
        }
    }

    public static boolean isAvailable() {
        return libLoaded;
    }

    private static native boolean nativeLoad(String modelPath, String mmprojPath, int nThreads);
    private static native void nativeUnload();
    private static native boolean nativeHasVision();
    private static native String nativeLastError();
    private static native String nativeInfer(
        String systemPrompt, String userPrompt,
        byte[] rgbBytes, int imgW, int imgH,
        int maxTokens, float temperature,
        Qwen3NativeEngine.StreamCallback callback
    );

    public static boolean load(File ggufModel, File mmprojFile) throws Exception {
        if (!libLoaded) {
            throw new IllegalStateException("未載入視覺引擎 libwhyllm_vlm.so");
        }
        String mmPath = (mmprojFile != null && mmprojFile.exists()) ? mmprojFile.getAbsolutePath() : "";
        boolean ok = nativeLoad(ggufModel.getAbsolutePath(), mmPath, 6);
        if (!ok) {
            throw new IllegalStateException(nativeLastError());
        }
        return nativeHasVision();
    }

    public static void unload() {
        if (libLoaded) nativeUnload();
    }

    public static boolean hasVision() {
        return libLoaded && nativeHasVision();
    }

    public static String getLastError() {
        return libLoaded ? nativeLastError() : "未載入 libwhyllm_vlm.so";
    }

    public static String infer(String systemPrompt, String userPrompt,
                               WhyLLMAccessibilityService.ScreenFrame frame,
                               GenerationConfig cfg,
                               Qwen3NativeEngine.StreamCallback cb) {
        if (!libLoaded) return "";
        if (cfg == null) cfg = GenerationConfig.defaults();
        int maxTok = Math.max(64, Math.min(cfg.nPredict, 256));
        byte[] rgb = (frame != null) ? frame.rgb : null;
        int w = (frame != null) ? frame.width : 0;
        int h = (frame != null) ? frame.height : 0;
        return nativeInfer(systemPrompt, userPrompt, rgb, w, h, maxTok, cfg.temperature, cb);
    }
}
