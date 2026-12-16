package com.whypuss.whyllm;

import java.io.File;

/**
 * 100% 手機本地視覺語言模型引擎（基於 Android NDK 編譯的 llama.cpp + libmtmd，支援 Qwen3-VL-4B / Qwen2.5-VL-3B）
 */
public class VlmNativeEngine {

    public static final String VISUAL_AGENT_SYSTEM_PROMPT =
        "你是 whyllm 通用本地視覺手機代理，可操作任意 Android App。\n"
            + "原則：1)列表頁先 tap 進詳情頁；2)詳情頁找目標按鈕，看不到時試 long_press 大圖或點右上角/底部「更多/分享」圖示；3)遇彈窗先選目標或關閉；4)畫面無變化(<3.5%)或重複2次禁重複，立刻換座標/按鈕/手勢或 back()。\n"
            + "格式（思考限15字內以提速）：\n"
            + "<thought>15字內判斷</thought>\n"
            + "<action>單一動作</action>\n"
            + "動作(0~1000)：tap(x,y) | long_press(x,y) | input_text(x,y,\"字\") | scroll(\"down\"|\"up\"|\"left\"|\"right\") | open_app(\"App\") | collect(\"重點\") | back() | home() | done(\"總結\")";

    public static final String SKILL_REFLECTION_SYSTEM_PROMPT =
        "你是 whyllm 的自我反思與技能撰寫模組。請根據剛剛在手機執行的完整軌跡（無論成功或失敗），為該 App 撰寫或修訂一份可複用的操作技能（SKILL.md）。\n"
            + "要求：精準、極簡、不寫廢話；若任務失敗，重點寫清楚「哪裡卡住、下次該怎麼避坑與改用什麼步驟」。\n"
            + "請嚴格只輸出以下 XML 標籤：\n"
            + "<skill_name>4~12字簡短技能名稱</skill_name>\n"
            + "<triggers>3~5個逗號分隔觸發關鍵詞</triggers>\n"
            + "<steps>1. 第一步\n2. 第二步\n3. 第三步</steps>\n"
            + "<pitfall>一句話避坑教訓（若無填：無）</pitfall>\n"
            + "<remember>若發現使用者長期偏好記一句（若無填：無）</remember>";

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
        int threads = Math.min(8, Math.max(4, Runtime.getRuntime().availableProcessors()));
        boolean ok = nativeLoad(ggufModel.getAbsolutePath(), mmPath, threads);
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
        int maxTok = Math.max(48, Math.min(cfg.nPredict, 512));
        byte[] rgb = (frame != null) ? frame.rgb : null;
        int w = (frame != null) ? frame.width : 0;
        int h = (frame != null) ? frame.height : 0;
        return nativeInfer(systemPrompt, userPrompt, rgb, w, h, maxTok, cfg.temperature, cb);
    }
}
