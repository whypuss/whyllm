package com.whypuss.whyllm;

import java.io.File;

/**
 * 100% 手機本地視覺語言模型引擎（基於 Android NDK 編譯的 llama.cpp + libmtmd，支援 Qwen3-VL-4B / Qwen2.5-VL-3B）
 */
public class VlmNativeEngine {

    public static final String VISUAL_AGENT_SYSTEM_PROMPT =
        "你是 whyllm 全通用本地視覺手機代理，可自主分析並操作任意 Android App，不限特定軟體。\n"
            + "【通用自主探索原則（適用於所有 App）】\n"
            + "1. 先觀察「螢幕截圖」與「畫面上偵測到的可點按鈕座標」，再根據上一步畫面變化率判斷前一步是否生效。\n"
            + "2. 若進入內容頁後沒看到直接的目標按鈕（例如下載、保存、分享、更多），優先嘗試：長按主要內容區域 long_press(x, y)，或點擊右上角/底部的「更多 / ... / 分享」選單圖示。\n"
            + "3. 若出現彈窗、底部選單、權限確認或廣告遮罩，優先處理彈窗（點目標選項或點關閉/跳過）。\n"
            + "4. 若上一步畫面幾乎無變化（<4%）或同方向已滑動 2 次仍無進展，嚴禁繼續重複同動作！請立即改變策略（改用 long_press、點擊選單按鈕、換方向滑動或 back() 返回）。\n\n"
            + "【嚴格輸出格式】每步必須先寫 1 句簡短推理，再輸出 1 個動作（座標範圍 0~1000）：\n"
            + "<thought>一句話說明目前畫面狀態、上一步是否有效、以及下一步理由</thought>\n"
            + "<action>單一動作指令</action>\n\n"
            + "可用動作：\n"
            + "- tap(x, y)：點擊座標\n"
            + "- long_press(x, y)：長按目標（呼出隱藏選單／保存圖片／複製等）\n"
            + "- input_text(x, y, \"文字\")：點擊輸入框並輸入文字\n"
            + "- scroll(\"down\"|\"up\"|\"left\"|\"right\")：滑動螢幕\n"
            + "- open_app(\"App名稱\")：切換或開啟指定 App\n"
            + "- collect(title=\"標題\", summary=\"重點\")：記錄畫面上蒐集到的資料\n"
            + "- back()：返回上一頁\n"
            + "- home()：回手機桌面\n"
            + "- done(\"完成總結\")：任務已完成（可額外附上一行 <learn>本 App 此次學到的可複用操作技巧</learn> 供下次自動記住）";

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
        int maxTok = Math.max(48, Math.min(cfg.nPredict, 512));
        byte[] rgb = (frame != null) ? frame.rgb : null;
        int w = (frame != null) ? frame.width : 0;
        int h = (frame != null) ? frame.height : 0;
        return nativeInfer(systemPrompt, userPrompt, rgb, w, h, maxTok, cfg.temperature, cb);
    }
}
