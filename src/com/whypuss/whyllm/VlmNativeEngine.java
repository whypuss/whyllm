package com.whypuss.whyllm;

import java.io.File;

/**
 * 100% 手機本地視覺語言模型引擎（基於 Android NDK 編譯的 llama.cpp + libmtmd，支援 Qwen3-VL-4B / Qwen2.5-VL-3B）
 */
public class VlmNativeEngine {

    public static final String VISUAL_AGENT_SYSTEM_PROMPT =
        "你是 whyllm 通用本地視覺手機代理，可操作任意 Android App。\n"
            + "【兩類任務通用原則】\n"
            + "A. 瀏覽／總結／蒐集類任務（如總結熱門話題、刷貼文整理重點）：系統會自動讀取每頁真實貼文文字！你只需用 scroll(\"down\") 連續往下滑動瀏覽 3~4 頁（切勿亂點退出 App），累積足夠貼文後直接輸出 done(\"已瀏覽完畢，準備總結\")。\n"
            + "B. 操作／下載類任務：1)列表頁先 tap 進詳情頁；2)詳情頁找不到按鈕時試 long_press 大圖或點「更多/分享」；3)一旦【剛剛系統提示】出現已保存／成功字樣，立刻輸出 done(\"已完成\")！\n"
            + "C. 畫面無變化(<3.5%)或非滑動動作重複2次時禁重複，立刻換策略。\n"
            + "【格式（思考限15字內）】\n"
            + "<thought>15字內判斷</thought>\n"
            + "<action>單一動作</action>\n"
            + "動作(0~1000)：tap(x,y) | long_press(x,y) | input_text(x,y,\"字\") | scroll(\"down\"|\"up\"|\"left\"|\"right\", 次數) | open_app(\"App\") | back() | home() | done(\"總結\")";

    public static final String SUMMARY_SYNTHESIS_SYSTEM_PROMPT =
        "你是 whyllm 深度資訊整理專家。以下文字是剛才從使用者手機 App 畫面逐頁真實抓取到的貼文片段。\n"
            + "請嚴格依據這些真實內容（嚴禁編造畫面沒出現的資訊），用清晰、條列式繁體中文完成深度總結：\n"
            + "1. 歸納出最熱門的 6～10 個核心話題／趨勢（依出現熱度排序，合併同主題並標註大致熱度或相關貼文重點）；\n"
            + "2. 每點 1～3 句精準呈現具體事件、數據或爭議觀點，去除純介面雜訊。";

    public static final String REDUCE_MERGE_SYSTEM_PROMPT =
        "你是 whyllm 總編輯。下方是多批貼文（共數百條）的分段重點摘要。\n"
            + "請合併去重，整合成一份完整、有層次的【全場深度熱門話題總報告】（繁體中文）：\n"
            + "1. 挑出最具代表性的 8～12 個熱門話題（同話題合併並提高排名）；\n"
            + "2. 每個話題附上簡潔標題與 1～2 句核心事實／輿論重點；\n"
            + "3. 最後補一句「今日整體風向觀察」。";

    public static final String BATCH_COLLAGE_ANALYSIS_SYSTEM_PROMPT =
        "你是 whyllm 批次視覺分析專家。這張拼接圖把剛剛極速連刷的 2～4 頁手機畫面拼在一起，左上角依序標記 #1、#2、#3、#4。\n"
            + "請同時結合圖片內容與附帶的畫面文字片段，用精煉繁體中文回答使用者要求（嚴禁憑空編造）：\n"
            + "- 歸納每一頁看到的重點／圖片風格／熱門話題；\n"
            + "- 整理成清晰的條列式總結。";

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
            try { System.loadLibrary("ggml-vulkan"); } catch (Throwable ignored) {}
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

    private static native boolean nativeLoad(String modelPath, String mmprojPath, int nThreads, boolean useGpu);
    private static native void nativeUnload();
    private static native void nativeCancel();
    private static native boolean nativeHasVision();
    private static native String nativeLastError();
    private static native String nativeBackendName();
    private static native String nativeLastBenchmark();
    private static native String nativeInfer(
        String systemPrompt, String userPrompt,
        byte[] rgbBytes, int imgW, int imgH,
        int maxTokens, float temperature,
        Qwen3NativeEngine.StreamCallback callback
    );

    public static boolean load(File ggufModel, File mmprojFile, boolean useGpu) throws Exception {
        if (!libLoaded) {
            throw new IllegalStateException("未載入視覺引擎 libwhyllm_vlm.so");
        }
        String mmPath = (mmprojFile != null && mmprojFile.exists()) ? mmprojFile.getAbsolutePath() : "";
        int threads = Math.min(8, Math.max(4, Runtime.getRuntime().availableProcessors()));
        boolean ok = nativeLoad(ggufModel.getAbsolutePath(), mmPath, threads, useGpu);
        if (!ok) {
            throw new IllegalStateException(nativeLastError());
        }
        return nativeHasVision();
    }

    public static String getBackendName() {
        return libLoaded ? nativeBackendName() : "N/A";
    }

    public static String getLastBenchmarkSummary() {
        return libLoaded ? nativeLastBenchmark() : "";
    }

    public static void cancel() {
        if (libLoaded) nativeCancel();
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
        int maxTok = Math.max(48, Math.min(cfg.nPredict, 768));
        byte[] rgb = (frame != null) ? frame.rgb : null;
        int w = (frame != null) ? frame.width : 0;
        int h = (frame != null) ? frame.height : 0;
        return nativeInfer(systemPrompt, userPrompt, rgb, w, h, maxTok, cfg.temperature, cb);
    }
}
