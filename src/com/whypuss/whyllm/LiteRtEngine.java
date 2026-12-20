package com.whypuss.whyllm;

import android.content.Context;
import android.graphics.Bitmap;

import com.google.ai.edge.litertlm.Backend;
import com.google.ai.edge.litertlm.BackendType;
import com.google.ai.edge.litertlm.BenchmarkInfo;
import com.google.ai.edge.litertlm.Content;
import com.google.ai.edge.litertlm.Contents;
import com.google.ai.edge.litertlm.Conversation;
import com.google.ai.edge.litertlm.ConversationConfig;
import com.google.ai.edge.litertlm.Engine;
import com.google.ai.edge.litertlm.EngineConfig;
import com.google.ai.edge.litertlm.ExperimentalFlags;
import com.google.ai.edge.litertlm.LogSeverity;
import com.google.ai.edge.litertlm.Message;
import com.google.ai.edge.litertlm.MessageCallback;
import com.google.ai.edge.litertlm.Modality;
import com.google.ai.edge.litertlm.ModelInfo;
import com.google.ai.edge.litertlm.NpuBrand;
import com.google.ai.edge.litertlm.SamplerConfig;
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig;
import com.google.ai.edge.litertlm.SpeculativeDecodingMode;
import com.google.ai.edge.litertlm.SupportedModalities;
import com.google.ai.edge.litertlm.ThinkingConfig;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Google LiteRT-LM 本地引擎（支援 MediaTek Dimensity NPU 890 / OpenCL GPU / XNNPACK CPU）。
 * - 自動檢查模型能力（ModelInfo：視覺支援、NPU/GPU/CPU 支援清單、上下文上限、Speculative Decoding）
 * - 自動降級保護：NPU 初始化失敗（如 OEM libneuron 版本不合）時自動無縫退回 GPU → CPU
 * - 零磁碟截圖傳輸：直接把 ScreenFrame RGB 記憶體轉 JPEG bytes 餵給 Content.ImageBytes
 */
public class LiteRtEngine {

    public static final int BACKEND_AUTO = 0; // 優先 NPU → GPU → CPU
    public static final int BACKEND_GPU  = 1; // 強制 GPU → CPU
    public static final int BACKEND_CPU  = 2; // 強制純 CPU (XNNPACK)

    private static final Object LOCK = new Object();
    private static Engine engine = null;
    private static volatile Conversation activeConversation = null;
    private static volatile boolean cancelRequested = false;
    private static boolean visionEnabled = false;
    private static boolean supportsThinking = false;
    private static boolean speculativeEnabled = false;
    private static int maxContextTokens = 4096;
    private static String activeBackendName = "LiteRT";
    private static String lastError = "";
    private static String lastFallbackNote = "";
    private static String lastBenchmarkSummary = "";

    public static boolean isLoaded() {
        synchronized (LOCK) {
            return engine != null && engine.isInitialized();
        }
    }

    public static boolean hasVision() {
        synchronized (LOCK) {
            return engine != null && engine.isInitialized() && visionEnabled;
        }
    }

    public static String getBackendName() {
        return activeBackendName;
    }

    public static String getLastError() {
        return lastError;
    }

    public static String getLastFallbackNote() {
        return lastFallbackNote;
    }

    public static String getLastBenchmarkSummary() {
        return lastBenchmarkSummary;
    }

    public static int getMaxContextTokens() {
        return maxContextTokens;
    }

    public static String getPreferredBackendLabel(int pref) {
        if (pref == BACKEND_GPU) return "LiteRT GPU（ML Drift）";
        if (pref == BACKEND_CPU) return "LiteRT CPU（XNNPACK）";
        return "自動優先（NPU → GPU → CPU）";
    }

    public static void cancelActive() {
        cancelRequested = true;
        Conversation c = activeConversation;
        if (c != null) {
            try {
                c.cancelProcess();
            } catch (Throwable ignored) {}
        }
    }

    public static void unload() {
        synchronized (LOCK) {
            if (engine != null) {
                try {
                    engine.close();
                } catch (Throwable ignored) {
                }
                engine = null;
            }
            visionEnabled = false;
            supportsThinking = false;
            speculativeEnabled = false;
            activeBackendName = "LiteRT";
        }
    }

    public static void clearCache(Context ctx) {
        if (ctx == null) return;
        deleteRecursive(new File(ctx.getCacheDir(), "litert_cache"));
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        try { f.delete(); } catch (Throwable ignored) {}
    }

    /**
     * 載入 .litertlm / .task 模型並依序嘗試最佳硬體後端。
     * @return 是否具備視覺（多模態圖片輸入）能力
     */
    public static boolean load(Context ctx, File modelFile, int preferredBackend) throws Exception {
        if (modelFile == null || !modelFile.exists()) {
            throw new IllegalArgumentException("模型檔案不存在");
        }

        synchronized (LOCK) {
            unload();
            lastError = "";
            lastFallbackNote = "";
            lastBenchmarkSummary = "";

            try {
                Engine.Companion.setNativeMinLogSeverity(LogSeverity.WARNING);
            } catch (Throwable ignored) {}
            try {
                ExperimentalFlags.INSTANCE.setEnableBenchmark(true);
                ExperimentalFlags.INSTANCE.setEnableNeonForNpuGreedySampling(Boolean.TRUE);
                ExperimentalFlags.INSTANCE.setFilterChannelContentFromKvCache(Boolean.TRUE);
            } catch (Throwable ignored) {}

            String modelPath = modelFile.getAbsolutePath();
            String nativeLibDir = ctx.getApplicationInfo().nativeLibraryDir;
            File cacheDir = new File(ctx.getCacheDir(), "litert_cache");
            if (!cacheDir.exists()) cacheDir.mkdirs();

            // 1. 讀取模型中繼資訊（ModelInfo）以決定實際支援的後端、視覺能力與上下文長度
            boolean modelHasVision = false;
            boolean modelSupportsSpec = false;
            boolean modelSupportsThink = false;
            int modelMaxCtx = 4096;
            int chosenVisualBudget = 140;
            List<BackendType> textBackends = new ArrayList<>();
            List<BackendType> visionBackends = new ArrayList<>();
            NpuBrand npuBrand = NpuBrand.UNKNOWN;

            try (ModelInfo info = ModelInfo.from(modelPath)) {
                SupportedModalities mods = info.inputModalities();
                if (mods != null) {
                    modelHasVision = mods.getVision();
                }
                try {
                    int[] visSigs = info.visionSignatureSelection();
                    if (visSigs != null && visSigs.length > 0) {
                        // 挑 140 或最接近 140 的低預算簽章（如 70/140），看圖速度比預設 560+ 快 3~4 倍
                        int bestSig = visSigs[0];
                        for (int s : visSigs) {
                            if (s >= 70 && s <= 140) { bestSig = s; break; }
                            if (s > 0 && s < bestSig) bestSig = s;
                        }
                        if (bestSig > 0) chosenVisualBudget = bestSig;
                    }
                } catch (Throwable ignored) {}
                int mc = info.maxContextTokens();
                if (mc > 0) {
                    modelMaxCtx = Math.min(8192, mc);
                }
                List<BackendType> tb = info.supportedBackends(Modality.TEXT);
                if (tb != null) textBackends.addAll(tb);
                if (modelHasVision) {
                    List<BackendType> vb = info.supportedBackends(Modality.VISION);
                    if (vb != null) visionBackends.addAll(vb);
                }
                try {
                    npuBrand = info.npuBrand(Modality.TEXT);
                } catch (Throwable ignored) {}

                if (info instanceof ModelInfo.Llm) {
                    ModelInfo.Llm llmInfo = (ModelInfo.Llm) info;
                    try { modelSupportsSpec = llmInfo.hasSpeculativeDecodingSupport(); } catch (Throwable ignored) {}
                    try { modelSupportsThink = llmInfo.supportsThinking(); } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {
                // 舊版 .task 或無法讀 ModelInfo 時仍繼續嘗試常規後端清單
            }

            if (modelHasVision) {
                try {
                    ExperimentalFlags.INSTANCE.setVisualTokenBudget(Integer.valueOf(chosenVisualBudget));
                } catch (Throwable ignored) {}
            }

            // 2. 組合後端嘗試順序（確保 NPU 模型無論偏好設定如何都有 NPU 退路）
            List<BackendType> candidates = new ArrayList<>();
            boolean lowerNpuHint = modelFile.getName().toLowerCase().contains("npu")
                || modelFile.getName().toLowerCase().contains("mt6991")
                || modelFile.getName().toLowerCase().contains("mediatek");
            boolean canTryNpu = textBackends.contains(BackendType.NPU) || lowerNpuHint;

            if (preferredBackend == BACKEND_CPU) {
                candidates.add(BackendType.CPU);
            } else if (preferredBackend == BACKEND_GPU) {
                candidates.add(BackendType.GPU);
                if (canTryNpu) candidates.add(BackendType.NPU);
                candidates.add(BackendType.CPU);
            } else {
                // BACKEND_AUTO：只要模型支援 NPU（或檔名帶 NPU/mt6991）就優先嘗試 MediaTek NPU！
                if (canTryNpu) candidates.add(BackendType.NPU);
                if (textBackends.isEmpty() || textBackends.contains(BackendType.GPU)) {
                    candidates.add(BackendType.GPU);
                }
                if (textBackends.isEmpty() || textBackends.contains(BackendType.CPU)) {
                    candidates.add(BackendType.CPU);
                }
                if (candidates.isEmpty()) {
                    candidates.add(BackendType.GPU);
                    candidates.add(BackendType.CPU);
                }
            }
            // 防呆：確保最後至少還有未加入的 NPU / GPU / CPU 可當 fallback
            if (canTryNpu && !candidates.contains(BackendType.NPU) && preferredBackend != BACKEND_CPU) {
                candidates.add(BackendType.NPU);
            }

            int cpuThreads = Math.min(6, Math.max(4, Runtime.getRuntime().availableProcessors() / 2));
            StringBuilder failLog = new StringBuilder();
            boolean clearedCacheOnce = false;

            for (BackendType bt : candidates) {
                Backend mainBe = buildBackend(bt, nativeLibDir, cpuThreads);
                SpeculativeDecodingConfig specCfg = null;
                if (modelSupportsSpec && bt != BackendType.NPU) {
                    specCfg = new SpeculativeDecodingConfig(SpeculativeDecodingMode.ADAPTIVE);
                }

                // 針對視覺子模型建立多組候選後端（先試 GPU → 再試 CPU → 再試 NPU → 最後純文字保底），
                // 並在 load() 內直接以 createConversation() 實測，避開 LiteRT-LM 延遲初始化 vision executor 才爆錯的坑！
                List<BackendType> visTries = new ArrayList<>();
                if (modelHasVision) {
                    if (bt == BackendType.NPU) {
                        // 混合管線：文字跑 NPU 890，視覺優先 GPU → CPU → NPU，再不行降純文字保住 NPU！
                        if (visionBackends.isEmpty() || visionBackends.contains(BackendType.GPU)) visTries.add(BackendType.GPU);
                        if (visionBackends.isEmpty() || visionBackends.contains(BackendType.CPU)) visTries.add(BackendType.CPU);
                        if (visionBackends.contains(BackendType.NPU)) visTries.add(BackendType.NPU);
                    } else if (bt == BackendType.GPU) {
                        visTries.add(BackendType.GPU);
                        visTries.add(BackendType.CPU);
                    } else {
                        visTries.add(BackendType.CPU);
                    }
                }
                visTries.add(null); // 最後保底：純文字模式（保留 NPU/GPU 高速文字推論）

                for (BackendType visBt : visTries) {
                    boolean tryVis = (visBt != null);
                    Backend visBe = tryVis ? buildBackend(visBt, nativeLibDir, cpuThreads) : null;
                    Engine candidateEngine = null;
                    try {
                        EngineConfig cfg = new EngineConfig(
                            modelPath,
                            mainBe,
                            visBe,
                            null, // audioBackend 關閉省 RAM
                            Integer.valueOf(modelMaxCtx),
                            tryVis ? Integer.valueOf(2) : null,
                            cacheDir.getAbsolutePath(),
                            null,
                            specCfg
                        );
                        candidateEngine = new Engine(cfg);
                        candidateEngine.initialize();

                        // 關鍵探針：立刻觸發一次空 Conversation 建立，確保延遲載入的 vision_litert_compiled_model_executor 也能正常編譯！
                        try (Conversation probe = candidateEngine.createConversation(new ConversationConfig())) {
                            // probe ok
                        }

                        engine = candidateEngine;
                        visionEnabled = tryVis;
                        supportsThinking = modelSupportsThink;
                        speculativeEnabled = (specCfg != null);
                        maxContextTokens = modelMaxCtx;

                        String tag;
                        if (bt == BackendType.NPU) {
                            tag = "LiteRT NPU" + (npuBrand == NpuBrand.MEDIATEK ? " (MTK)" : "");
                        } else if (bt == BackendType.GPU) {
                            tag = "LiteRT GPU";
                        } else {
                            tag = "LiteRT CPU";
                        }
                        if (tryVis && visBt != bt) {
                            tag += "+視" + visBt.name();
                        }
                        if (speculativeEnabled) tag += "+Spec";
                        activeBackendName = tag;

                        if (failLog.length() > 0) {
                            lastFallbackNote = failLog.toString().trim();
                        }
                        return visionEnabled;
                    } catch (Throwable t) {
                        if (candidateEngine != null) {
                            try { candidateEngine.close(); } catch (Throwable ignored) {}
                        }
                        // 某些機型/模型開啟 Speculative Decoding 時 initialize 會失敗，自動關閉重試一次
                        if (specCfg != null) {
                            if (candidateEngine != null) {
                                try { candidateEngine.close(); } catch (Throwable ignored) {}
                                candidateEngine = null;
                            }
                            try {
                                Backend retryMainBe = buildBackend(bt, nativeLibDir, cpuThreads);
                                Backend retryVisBe = tryVis ? buildBackend(visBt, nativeLibDir, cpuThreads) : null;
                                EngineConfig noSpecCfg = new EngineConfig(
                                    modelPath,
                                    retryMainBe,
                                    retryVisBe,
                                    null,
                                    Integer.valueOf(modelMaxCtx),
                                    tryVis ? Integer.valueOf(2) : null,
                                    cacheDir.getAbsolutePath(),
                                    null,
                                    null
                                );
                                candidateEngine = new Engine(noSpecCfg);
                                candidateEngine.initialize();
                                try (Conversation probe = candidateEngine.createConversation(new ConversationConfig())) {
                                    // probe ok
                                }
                                engine = candidateEngine;
                                visionEnabled = tryVis;
                                supportsThinking = modelSupportsThink;
                                speculativeEnabled = false;
                                maxContextTokens = modelMaxCtx;
                                String tag = (bt == BackendType.GPU) ? "LiteRT GPU" : "LiteRT CPU";
                                if (tryVis && visBt != bt) tag += "+視" + visBt.name();
                                activeBackendName = tag;
                                if (failLog.length() > 0) lastFallbackNote = failLog.toString().trim();
                                return visionEnabled;
                            } catch (Throwable tNoSpec) {
                                if (candidateEngine != null) {
                                    try { candidateEngine.close(); } catch (Throwable ignored) {}
                                    candidateEngine = null;
                                }
                                t = tNoSpec;
                            }
                        }
                        if (!clearedCacheOnce && cacheDir.exists()) {
                            clearedCacheOnce = true;
                            try {
                                clearCache(ctx);
                                cacheDir.mkdirs();
                                Backend freshMainBe = buildBackend(bt, nativeLibDir, cpuThreads);
                                Backend freshVisBe = tryVis ? buildBackend(visBt, nativeLibDir, cpuThreads) : null;
                                EngineConfig freshCfg = new EngineConfig(
                                    modelPath,
                                    freshMainBe,
                                    freshVisBe,
                                    null,
                                    Integer.valueOf(modelMaxCtx),
                                    tryVis ? Integer.valueOf(2) : null,
                                    cacheDir.getAbsolutePath(),
                                    null,
                                    null
                                );
                                candidateEngine = new Engine(freshCfg);
                                candidateEngine.initialize();
                                try (Conversation probe = candidateEngine.createConversation(new ConversationConfig())) {
                                    // probe ok
                                }
                                engine = candidateEngine;
                                visionEnabled = tryVis;
                                supportsThinking = modelSupportsThink;
                                speculativeEnabled = false;
                                maxContextTokens = modelMaxCtx;
                                String tag;
                                if (bt == BackendType.NPU) {
                                    tag = "LiteRT NPU" + (npuBrand == NpuBrand.MEDIATEK ? " (MTK)" : "");
                                } else if (bt == BackendType.GPU) {
                                    tag = "LiteRT GPU";
                                } else {
                                    tag = "LiteRT CPU";
                                }
                                if (tryVis && visBt != bt) tag += "+視" + visBt.name();
                                activeBackendName = tag + " (已清快取)";
                                if (failLog.length() > 0) lastFallbackNote = failLog.toString().trim();
                                return visionEnabled;
                            } catch (Throwable tFresh) {
                                if (candidateEngine != null) {
                                    try { candidateEngine.close(); } catch (Throwable ignored) {}
                                    candidateEngine = null;
                                }
                                t = tFresh;
                            }
                        }
                        String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                        if (msg.length() > 260) msg = msg.substring(0, 260) + "…";
                        failLog.append(bt.name())
                            .append(tryVis ? ("+視" + visBt.name()) : "(純字)")
                            .append("失敗:").append(msg).append("\n");
                    }
                }
            }

            lastError = "LiteRT-LM 所有後端均載入失敗\n"
                + "[偏好=" + getPreferredBackendLabel(preferredBackend)
                + " | 模型文字後端=" + textBackends
                + " | 視覺=" + visionBackends
                + " | NPU廠牌=" + npuBrand + "]\n\n"
                + failLog.toString().trim();
            throw new IllegalStateException(lastError);
        }
    }

    private static Backend buildBackend(BackendType bt, String nativeLibDir, int cpuThreads) {
        if (bt == BackendType.NPU) {
            return new Backend.NPU(nativeLibDir);
        } else if (bt == BackendType.GPU) {
            return new Backend.GPU();
        } else {
            return new Backend.CPU(Integer.valueOf(cpuThreads), null);
        }
    }

    private static Backend pickVisionBackend(
        BackendType mainType, List<BackendType> visionBackends, String nativeLibDir, int cpuThreads
    ) {
        // 混合管線：若主後端是 NPU，視覺優先匹配模型支援清單（Gemma 4 常見為文字 NPU + 視覺 GPU/CPU）
        if (visionBackends != null && !visionBackends.isEmpty()) {
            if (mainType == BackendType.NPU && visionBackends.contains(BackendType.NPU)) {
                return new Backend.NPU(nativeLibDir);
            }
            if (visionBackends.contains(BackendType.GPU)) {
                return new Backend.GPU();
            }
            if (visionBackends.contains(BackendType.CPU)) {
                return new Backend.CPU(Integer.valueOf(cpuThreads), null);
            }
        }
        return (mainType == BackendType.CPU)
            ? new Backend.CPU(Integer.valueOf(cpuThreads), null)
            : new Backend.GPU();
    }

    /**
     * 執行單次推論（支援純文字與多模態截圖串流），介面與 VlmNativeEngine.infer 完全對齊。
     */
    public static String infer(
        String systemPrompt,
        String userPrompt,
        WhyLLMAccessibilityService.ScreenFrame frame,
        GenerationConfig cfg,
        Qwen3NativeEngine.StreamCallback cb
    ) {
        return inferWithHistory(systemPrompt, null, userPrompt, frame, cfg, cb);
    }

    /**
     * 執行單次或帶多輪歷史上下文的推論（history 每項為 {role("user"|"model"), content}）。
     */
    public static String inferWithHistory(
        String systemPrompt,
        List<String[]> history,
        String userPrompt,
        WhyLLMAccessibilityService.ScreenFrame frame,
        GenerationConfig cfg,
        Qwen3NativeEngine.StreamCallback cb
    ) {
        Engine eng;
        boolean hasVis;
        boolean canThink;
        synchronized (LOCK) {
            eng = engine;
            hasVis = visionEnabled;
            canThink = supportsThinking;
        }
        if (eng == null || !eng.isInitialized()) {
            lastError = "LiteRT-LM 模型尚未載入";
            return "";
        }
        if (cfg == null) cfg = GenerationConfig.defaults();

        int maxTok = Math.max(48, Math.min(cfg.nPredict, 1024));
        int topK = Math.max(1, cfg.topK);
        double topP = Math.max(0.05, Math.min(1.0, cfg.topP));
        double temp = Math.max(0.0, Math.min(2.0, cfg.temperature));

        Contents sysContents = (systemPrompt != null && !systemPrompt.trim().isEmpty())
            ? Contents.Companion.of(systemPrompt)
            : null;
        List<Message> initialMsgs = new ArrayList<>();
        if (history != null && !history.isEmpty()) {
            for (String[] turn : history) {
                if (turn == null || turn.length < 2 || turn[1] == null || turn[1].trim().isEmpty()) continue;
                if ("user".equals(turn[0])) {
                    initialMsgs.add(Message.Companion.user(turn[1]));
                } else {
                    initialMsgs.add(Message.Companion.model(turn[1]));
                }
            }
        }
        SamplerConfig sampler = new SamplerConfig(topK, topP, temp, 0);
        ThinkingConfig thinkCfg = canThink ? new ThinkingConfig(false) : null;

        ConversationConfig convCfg = new ConversationConfig(
            sysContents,
            initialMsgs,
            Collections.emptyList(),
            sampler,
            false,
            Collections.emptyList(),
            Collections.emptyMap(),
            null,
            false,
            Integer.valueOf(maxTok),
            thinkCfg,
            false,
            null,
            null,
            null
        );

        Conversation conv = null;
        cancelRequested = false;
        try {
            conv = eng.createConversation(convCfg);
            activeConversation = conv;
            if (cancelRequested) return "";

            List<Content> parts = new ArrayList<>();
            if (frame != null && frame.rgb != null && hasVis) {
                byte[] jpeg = encodeRgbToJpeg(frame.rgb, frame.width, frame.height, 85);
                if (jpeg != null && jpeg.length > 0) {
                    parts.add(new Content.ImageBytes(jpeg));
                }
            }
            parts.add(new Content.Text(userPrompt != null ? userPrompt : ""));
            Contents inputContents = Contents.Companion.of(parts);

            StringBuilder full = new StringBuilder();
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<Throwable> errRef = new AtomicReference<>(null);
            final Conversation activeConv = conv;

            conv.sendMessageAsync(
                inputContents,
                new MessageCallback() {
                    @Override
                    public void onMessage(Message message) {
                        if (message == null) return;
                        if (cancelRequested) {
                            try { activeConv.cancelProcess(); } catch (Throwable ignored) {}
                            return;
                        }
                        String piece = extractText(message);
                        if (piece.isEmpty()) return;
                        full.append(piece);
                        if (cb != null) {
                            cb.onUpdate(full.toString());
                        }
                    }

                    @Override
                    public void onDone() {
                        latch.countDown();
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        errRef.set(throwable);
                        latch.countDown();
                    }
                },
                Collections.emptyMap(),
                null,
                null,
                null,
                Integer.valueOf(maxTok),
                thinkCfg
            );

            boolean finished = latch.await(180, TimeUnit.SECONDS);
            if (!finished) {
                try { conv.cancelProcess(); } catch (Throwable ignored) {}
                lastError = "LiteRT-LM 推論超時 (180s)";
            }

            try {
                BenchmarkInfo bi = conv.getBenchmarkInfo();
                if (bi != null) {
                    lastBenchmarkSummary = String.format(
                        java.util.Locale.US,
                        "Prefill %.0f tok/s (%d tok) · Decode %.1f tok/s (%d tok) · TTFT %.2fs",
                        bi.getLastPrefillTokensPerSecond(),
                        bi.getLastPrefillTokenCount(),
                        bi.getLastDecodeTokensPerSecond(),
                        bi.getLastDecodeTokenCount(),
                        bi.getTimeToFirstTokenInSecond()
                    );
                }
            } catch (Throwable ignored) {}

            Throwable err = errRef.get();
            if (err != null && full.length() == 0) {
                lastError = err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName();
                return "";
            }
            return full.toString();
        } catch (Throwable t) {
            lastError = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            return "";
        } finally {
            activeConversation = null;
            if (conv != null) {
                try { conv.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String extractText(Message msg) {
        if (msg == null) return "";
        Contents contents = msg.getContents();
        if (contents == null) return "";
        List<Content> list = contents.getContents();
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Content c : list) {
            if (c instanceof Content.Text) {
                String t = ((Content.Text) c).getText();
                if (t != null) sb.append(t);
            }
        }
        return sb.toString();
    }

    private static byte[] encodeRgbToJpeg(byte[] rgb, int w, int h, int quality) {
        if (rgb == null || w <= 0 || h <= 0 || rgb.length < w * h * 3) return null;
        int[] pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) {
            int r = rgb[i * 3] & 0xFF;
            int g = rgb[i * 3 + 1] & 0xFF;
            int b = rgb[i * 3 + 2] & 0xFF;
            pixels[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        Bitmap bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(24 * 1024);
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos);
            return baos.toByteArray();
        } finally {
            bmp.recycle();
        }
    }
}
