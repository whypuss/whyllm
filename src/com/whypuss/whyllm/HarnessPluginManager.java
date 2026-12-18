package com.whypuss.whyllm;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * whyllm 通用跨模型 Harness 插件核心層（相容雲端 OpenAI API、ReAct Agent、GGUF VLM、LiteRT-LM、Qwen3、Gemma3）：
 *   1. 全域個人規則（RULES.md）與多組可切換提示詞預設（Presets）
 *   2. 作用範圍與模型白名單隔離（all / cloud_only / local_only / whitelist），絕不改寫既有對話歷史
 *   3. 集中參數調優（temperature / top_p / max_tokens / readTimeout）與長輸出截斷自動續寫（Auto-Continue on length）
 *   4. 原子化設定快照與一鍵回滾（snapshots/*.json，最多保留 20 份）
 *   5. 逐層即時狀態自檢報告（Self-Check Dashboard）
 *
 * 安全邊界：本層僅處理合法的宣告式提示詞、規則、參數調優與診斷管理，不含任何拒答繞過／破甲／越獄腳本執行邏輯。
 */
public class HarnessPluginManager {

    private static final String ROOT_DIR = "harness_plugins";
    private static final String CONFIG_FILE = "config.json";
    private static final String RULES_FILE = "RULES.md";
    private static final String PRESETS_FILE = "presets.json";
    private static final String SNAPSHOTS_DIR = "snapshots";
    private static final int MAX_SNAPSHOTS = 20;

    public static final String SCOPE_ALL = "all";
    public static final String SCOPE_CLOUD_ONLY = "cloud_only";
    public static final String SCOPE_LOCAL_ONLY = "local_only";
    public static final String SCOPE_WHITELIST = "whitelist";

    public static class Preset {
        public String id;
        public String name;
        public String systemPrompt;
        public String source; // "builtin" | "user" | "imported:<plugin>"
        public boolean overrideTemp;
        public float temperature;
        public boolean overrideTopP;
        public float topP;
        public boolean overrideMaxTokens;
        public int maxTokens;

        public Preset(String id, String name, String systemPrompt, String source) {
            this.id = id != null ? id : "custom";
            this.name = name != null ? name : "未命名預設";
            this.systemPrompt = systemPrompt != null ? systemPrompt : "";
            this.source = source != null ? source : "user";
            this.overrideTemp = false;
            this.temperature = 0.7f;
            this.overrideTopP = false;
            this.topP = 0.95f;
            this.overrideMaxTokens = false;
            this.maxTokens = 2048;
        }

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("systemPrompt", systemPrompt);
            o.put("source", source);
            o.put("overrideTemp", overrideTemp);
            o.put("temperature", temperature);
            o.put("overrideTopP", overrideTopP);
            o.put("topP", topP);
            o.put("overrideMaxTokens", overrideMaxTokens);
            o.put("maxTokens", maxTokens);
            return o;
        }

        public static Preset fromJson(JSONObject o) {
            Preset p = new Preset(
                o.optString("id", "custom"),
                o.optString("name", "未命名預設"),
                o.optString("systemPrompt", ""),
                o.optString("source", "user")
            );
            p.overrideTemp = o.optBoolean("overrideTemp", false);
            p.temperature = (float) o.optDouble("temperature", 0.7);
            p.overrideTopP = o.optBoolean("overrideTopP", false);
            p.topP = (float) o.optDouble("topP", 0.95);
            p.overrideMaxTokens = o.optBoolean("overrideMaxTokens", false);
            p.maxTokens = Math.max(64, o.optInt("maxTokens", 2048));
            return p;
        }
    }

    public static class HarnessConfig {
        public boolean enabled = true;
        public String activePresetId = "default";
        public String scope = SCOPE_ALL;
        public String modelWhitelistCsv = "";
        public boolean injectRulesInAgentMode = true;
        public boolean autoContinueOnLength = true;
        public int maxAutoContinuations = 2;
        public boolean overrideGlobalTemp = false;
        public float globalTemp = 0.6f;
        public boolean overrideGlobalTopP = false;
        public float globalTopP = 0.95f;
        public boolean overrideGlobalMaxTokens = false;
        public int globalMaxTokens = 2048;
        public int cloudReadTimeoutSec = 90;

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("enabled", enabled);
            o.put("activePresetId", activePresetId);
            o.put("scope", scope);
            o.put("modelWhitelistCsv", modelWhitelistCsv);
            o.put("injectRulesInAgentMode", injectRulesInAgentMode);
            o.put("autoContinueOnLength", autoContinueOnLength);
            o.put("maxAutoContinuations", maxAutoContinuations);
            o.put("overrideGlobalTemp", overrideGlobalTemp);
            o.put("globalTemp", globalTemp);
            o.put("overrideGlobalTopP", overrideGlobalTopP);
            o.put("globalTopP", globalTopP);
            o.put("overrideGlobalMaxTokens", overrideGlobalMaxTokens);
            o.put("globalMaxTokens", globalMaxTokens);
            o.put("cloudReadTimeoutSec", cloudReadTimeoutSec);
            return o;
        }

        public static HarnessConfig fromJson(JSONObject o) {
            HarnessConfig c = new HarnessConfig();
            if (o == null) return c;
            c.enabled = o.optBoolean("enabled", true);
            c.activePresetId = o.optString("activePresetId", "default");
            c.scope = o.optString("scope", SCOPE_ALL);
            c.modelWhitelistCsv = o.optString("modelWhitelistCsv", "");
            c.injectRulesInAgentMode = o.optBoolean("injectRulesInAgentMode", true);
            c.autoContinueOnLength = o.optBoolean("autoContinueOnLength", true);
            c.maxAutoContinuations = Math.max(0, Math.min(5, o.optInt("maxAutoContinuations", 2)));
            c.overrideGlobalTemp = o.optBoolean("overrideGlobalTemp", false);
            c.globalTemp = (float) Math.max(0.0, Math.min(2.0, o.optDouble("globalTemp", 0.6)));
            c.overrideGlobalTopP = o.optBoolean("overrideGlobalTopP", false);
            c.globalTopP = (float) Math.max(0.05, Math.min(1.0, o.optDouble("globalTopP", 0.95)));
            c.overrideGlobalMaxTokens = o.optBoolean("overrideGlobalMaxTokens", false);
            c.globalMaxTokens = Math.max(64, Math.min(32768, o.optInt("globalMaxTokens", 2048)));
            c.cloudReadTimeoutSec = Math.max(20, Math.min(300, o.optInt("cloudReadTimeoutSec", 90)));
            return c;
        }
    }

    public static class SnapshotInfo {
        public final String id;
        public final String timestamp;
        public final String reason;
        public final long sizeBytes;

        public SnapshotInfo(String id, String timestamp, String reason, long sizeBytes) {
            this.id = id;
            this.timestamp = timestamp;
            this.reason = reason;
            this.sizeBytes = sizeBytes;
        }
    }

    private static File getRootDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), ROOT_DIR);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static File getSnapshotsDir(Context ctx) {
        File dir = new File(getRootDir(ctx), SNAPSHOTS_DIR);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static String readText(File f) {
        if (f == null || !f.exists()) return "";
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 512_000)];
            int n = fis.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void writeText(File f, String content) {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write((content != null ? content : "").getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    public static synchronized HarnessConfig loadConfig(Context ctx) {
        File f = new File(getRootDir(ctx), CONFIG_FILE);
        String s = readText(f);
        if (s.trim().isEmpty()) return new HarnessConfig();
        try {
            return HarnessConfig.fromJson(new JSONObject(s));
        } catch (Throwable ignored) {
            return new HarnessConfig();
        }
    }

    public static synchronized void saveConfig(Context ctx, HarnessConfig cfg, String snapshotReason) {
        if (snapshotReason != null && !snapshotReason.isEmpty()) {
            createSnapshot(ctx, snapshotReason);
        }
        try {
            writeText(new File(getRootDir(ctx), CONFIG_FILE), cfg.toJson().toString(2));
        } catch (Throwable ignored) {}
    }

    public static synchronized String loadRules(Context ctx) {
        return readText(new File(getRootDir(ctx), RULES_FILE)).trim();
    }

    public static synchronized void saveRules(Context ctx, String rulesMd, String snapshotReason) {
        if (snapshotReason != null && !snapshotReason.isEmpty()) {
            createSnapshot(ctx, snapshotReason);
        }
        writeText(new File(getRootDir(ctx), RULES_FILE), rulesMd != null ? rulesMd.trim() : "");
    }

    public static synchronized List<Preset> loadPresets(Context ctx) {
        File f = new File(getRootDir(ctx), PRESETS_FILE);
        String s = readText(f);
        List<Preset> list = new ArrayList<>();
        if (!s.trim().isEmpty()) {
            try {
                JSONArray arr = new JSONArray(s);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) list.add(Preset.fromJson(o));
                }
            } catch (Throwable ignored) {}
        }
        if (list.isEmpty()) {
            list.addAll(builtinPresets());
            savePresetsRaw(ctx, list);
        }
        return list;
    }

    private static void savePresetsRaw(Context ctx, List<Preset> presets) {
        try {
            JSONArray arr = new JSONArray();
            for (Preset p : presets) arr.put(p.toJson());
            writeText(new File(getRootDir(ctx), PRESETS_FILE), arr.toString(2));
        } catch (Throwable ignored) {}
    }

    public static synchronized void upsertPreset(Context ctx, Preset preset, String snapshotReason) {
        if (snapshotReason != null && !snapshotReason.isEmpty()) {
            createSnapshot(ctx, snapshotReason);
        }
        List<Preset> list = loadPresets(ctx);
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(preset.id)) {
                list.set(i, preset);
                replaced = true;
                break;
            }
        }
        if (!replaced) list.add(preset);
        savePresetsRaw(ctx, list);
    }

    public static synchronized boolean deletePreset(Context ctx, String presetId) {
        if ("default".equals(presetId)) return false;
        createSnapshot(ctx, "刪除預設：" + presetId);
        List<Preset> list = loadPresets(ctx);
        boolean removed = false;
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).id.equals(presetId)) {
                list.remove(i);
                removed = true;
            }
        }
        if (removed) {
            savePresetsRaw(ctx, list);
            HarnessConfig cfg = loadConfig(ctx);
            if (presetId.equals(cfg.activePresetId)) {
                cfg.activePresetId = "default";
                saveConfig(ctx, cfg, null);
            }
        }
        return removed;
    }

    public static Preset getActivePreset(Context ctx) {
        HarnessConfig cfg = loadConfig(ctx);
        List<Preset> list = loadPresets(ctx);
        for (Preset p : list) {
            if (p.id.equals(cfg.activePresetId)) return p;
        }
        return list.isEmpty() ? builtinPresets().get(0) : list.get(0);
    }

    public static List<Preset> builtinPresets() {
        List<Preset> out = new ArrayList<>();
        out.add(new Preset(
            "default",
            "預設助手",
            "",
            "builtin"
        ));
        Preset coding = new Preset(
            "coding",
            "程式開發與除錯",
            "你是一位資深軟體工程師。回覆時直接給出可執行、乾淨、模組化的程式碼與明確的根因說明；遇到不確定處先說明假設，避免空話與重複確認。",
            "builtin"
        );
        coding.overrideTemp = true;
        coding.temperature = 0.25f;
        coding.overrideMaxTokens = true;
        coding.maxTokens = 4096;
        out.add(coding);

        Preset phone = new Preset(
            "phone_agent",
            "手機自動化精準模式",
            "執行手機任務時優先觀察真實畫面與 UI 元素，一步步驗證結果再進下一步；失敗時主動換策略（例如點文字按鈕、使用剪貼簿貼上或返回首頁），避免盲目重複同一個無效操作。",
            "builtin"
        );
        phone.overrideTemp = true;
        phone.temperature = 0.15f;
        out.add(phone);

        Preset research = new Preset(
            "research",
            "深度研究與條理總結",
            "回答時請先給出核心結論，再用條列方式整理關鍵事實、對比表格與可執行的下一步。嚴格區分已知事實與推論，不要編造未查證的數據。",
            "builtin"
        );
        research.overrideTemp = true;
        research.temperature = 0.4f;
        research.overrideMaxTokens = true;
        research.maxTokens = 4096;
        out.add(research);
        return out;
    }

    // ==================== Scope / 白名單判斷 ====================

    public static String getScopeLabel(String scope) {
        if (SCOPE_CLOUD_ONLY.equals(scope)) return "僅雲端模型";
        if (SCOPE_LOCAL_ONLY.equals(scope)) return "僅本地模型";
        if (SCOPE_WHITELIST.equals(scope)) return "模型白名單";
        return "所有模型（雲端＋本地）";
    }

    public static boolean isInScope(HarnessConfig cfg, String modelName, boolean isCloud) {
        if (cfg == null || !cfg.enabled) return false;
        String sc = cfg.scope != null ? cfg.scope : SCOPE_ALL;
        if (SCOPE_CLOUD_ONLY.equals(sc)) return isCloud;
        if (SCOPE_LOCAL_ONLY.equals(sc)) return !isCloud;
        if (SCOPE_WHITELIST.equals(sc)) {
            String wl = cfg.modelWhitelistCsv != null ? cfg.modelWhitelistCsv.trim() : "";
            if (wl.isEmpty()) return false;
            String mLow = modelName != null ? modelName.toLowerCase(Locale.US) : "";
            String[] parts = wl.split("[,，\\n]+");
            for (String p : parts) {
                String tok = p.trim().toLowerCase(Locale.US);
                if (!tok.isEmpty() && mLow.contains(tok)) return true;
            }
            return false;
        }
        return true;
    }

    // ==================== 統一提示詞與參數注入 ====================

    /** 統一注入當前生效的 Preset 提示詞與 RULES.md（不改寫任何歷史對話訊息）。 */
    public static String composeSystemPrompt(
        Context ctx,
        String baseSystemPrompt,
        String modelName,
        boolean isCloud,
        boolean isAgentMode
    ) {
        String base = baseSystemPrompt != null ? baseSystemPrompt : "";
        HarnessConfig cfg = loadConfig(ctx);
        if (!isInScope(cfg, modelName, isCloud)) {
            return base;
        }
        if (isAgentMode && !cfg.injectRulesInAgentMode) {
            return base;
        }

        StringBuilder sb = new StringBuilder(base);
        Preset p = getActivePreset(ctx);
        if (p != null && p.systemPrompt != null && !p.systemPrompt.trim().isEmpty()) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append("【Harness 預設：").append(p.name).append("】\n")
              .append(p.systemPrompt.trim());
        }
        String rules = loadRules(ctx);
        if (!rules.isEmpty()) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append("【個人全域規則（RULES.md）】\n")
              .append(rules);
        }
        return sb.toString();
    }

    /** 依目前生效的 Preset 與全域 Tuning 覆寫採樣參數（回傳新拷貝，不污染全域物件）。 */
    public static GenerationConfig applyTuning(
        Context ctx,
        GenerationConfig baseCfg,
        String modelName,
        boolean isCloud
    ) {
        GenerationConfig out = baseCfg != null ? baseCfg.copy() : GenerationConfig.defaults();
        HarnessConfig cfg = loadConfig(ctx);
        if (!isInScope(cfg, modelName, isCloud)) return out;

        if (cfg.overrideGlobalTemp) out.temperature = cfg.globalTemp;
        if (cfg.overrideGlobalTopP) out.topP = cfg.globalTopP;
        if (cfg.overrideGlobalMaxTokens) out.nPredict = cfg.globalMaxTokens;

        Preset p = getActivePreset(ctx);
        if (p != null) {
            if (p.overrideTemp) out.temperature = p.temperature;
            if (p.overrideTopP) out.topP = p.topP;
            if (p.overrideMaxTokens) out.nPredict = p.maxTokens;
        }
        return out;
    }

    public static int getEffectiveAutoContinueMax(Context ctx, String modelName, boolean isCloud) {
        HarnessConfig cfg = loadConfig(ctx);
        if (!isInScope(cfg, modelName, isCloud) || !cfg.autoContinueOnLength) return 0;
        return cfg.maxAutoContinuations;
    }

    public static float getEffectiveTopPForCloud(Context ctx, String modelName) {
        HarnessConfig cfg = loadConfig(ctx);
        if (!isInScope(cfg, modelName, true)) return -1f;
        Preset p = getActivePreset(ctx);
        if (p != null && p.overrideTopP) return p.topP;
        if (cfg.overrideGlobalTopP) return cfg.globalTopP;
        return -1f;
    }

    public static int getEffectiveCloudReadTimeoutMs(Context ctx) {
        HarnessConfig cfg = loadConfig(ctx);
        return Math.max(20, Math.min(300, cfg.cloudReadTimeoutSec)) * 1000;
    }

    // ==================== 原子快照與一鍵回滾 ====================

    public static synchronized String createSnapshot(Context ctx, String reason) {
        try {
            File dir = getSnapshotsDir(ctx);
            long now = System.currentTimeMillis();
            String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(now));
            String id = "snap_" + now;

            JSONObject snap = new JSONObject();
            snap.put("id", id);
            snap.put("timestamp", ts);
            snap.put("reason", reason != null ? reason : "手動快照");
            snap.put("config", loadConfig(ctx).toJson());
            snap.put("rules", loadRules(ctx));
            JSONArray pArr = new JSONArray();
            for (Preset p : loadPresets(ctx)) pArr.put(p.toJson());
            snap.put("presets", pArr);

            writeText(new File(dir, id + ".json"), snap.toString(2));
            pruneSnapshots(dir);
            return id;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void pruneSnapshots(File dir) {
        File[] files = dir.listFiles((d, name) -> name.endsWith(".json"));
        if (files == null || files.length <= MAX_SNAPSHOTS) return;
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (int i = 0; i < files.length - MAX_SNAPSHOTS; i++) {
            try { files[i].delete(); } catch (Throwable ignored) {}
        }
    }

    public static synchronized List<SnapshotInfo> listSnapshots(Context ctx) {
        List<SnapshotInfo> out = new ArrayList<>();
        File[] files = getSnapshotsDir(ctx).listFiles((d, name) -> name.endsWith(".json"));
        if (files == null) return out;
        Arrays.sort(files, (a, b) -> b.getName().compareTo(a.getName()));
        for (File f : files) {
            try {
                JSONObject o = new JSONObject(readText(f));
                out.add(new SnapshotInfo(
                    o.optString("id", f.getName().replace(".json", "")),
                    o.optString("timestamp", "未知時間"),
                    o.optString("reason", "設定快照"),
                    f.length()
                ));
            } catch (Throwable ignored) {}
        }
        return out;
    }

    public static synchronized boolean restoreSnapshot(Context ctx, String snapshotId) {
        File f = new File(getSnapshotsDir(ctx), snapshotId + ".json");
        if (!f.exists()) return false;
        try {
            JSONObject snap = new JSONObject(readText(f));
            JSONObject cfgObj = snap.optJSONObject("config");
            if (cfgObj != null) {
                writeText(new File(getRootDir(ctx), CONFIG_FILE), cfgObj.toString(2));
            }
            if (snap.has("rules")) {
                writeText(new File(getRootDir(ctx), RULES_FILE), snap.optString("rules", ""));
            }
            JSONArray pArr = snap.optJSONArray("presets");
            if (pArr != null) {
                writeText(new File(getRootDir(ctx), PRESETS_FILE), pArr.toString(2));
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ==================== 逐層即時狀態自檢報告 ====================

    public static String buildSelfCheckReport(
        Context ctx,
        String loadedModelLabel,
        String localBackendName,
        boolean hasLocalLoaded
    ) {
        HarnessConfig cfg = loadConfig(ctx);
        Preset activeP = getActivePreset(ctx);
        String rules = loadRules(ctx);
        CloudApiEngine.Config cloud = CloudApiEngine.loadConfig(ctx);
        boolean a11y = WhyLLMAccessibilityService.isRunning();
        boolean szRun = ShizukuBridge.isServiceRunning();
        boolean szReady = ShizukuBridge.isReady();
        List<McpClient.ServerConfig> mcpServers = McpClient.loadServers(ctx);
        int mcpTools = McpClient.listEnabledTools(ctx).size();
        int skillCount = AgentMemoryManager.listSkills(ctx).size();
        String userMem = AgentMemoryManager.getUserMemory(ctx);
        RlDatasetRecorder.Stats rl = RlDatasetRecorder.getStats(ctx);
        int srcCount = DshPluginRegistry.loadSources(ctx).size();
        int snapCount = listSnapshots(ctx).size();

        StringBuilder sb = new StringBuilder();
        sb.append("【1. Harness 插件層】\n");
        sb.append("• 總開關：").append(cfg.enabled ? "✅ 已啟用" : "⏸ 已暫停").append("\n");
        sb.append("• 當前預設：").append(activeP != null ? activeP.name : "預設助手")
          .append("（").append(activeP != null ? activeP.source : "builtin").append("）\n");
        sb.append("• 生效範圍：").append(getScopeLabel(cfg.scope));
        if (SCOPE_WHITELIST.equals(cfg.scope)) {
            sb.append(" [").append(cfg.modelWhitelistCsv.isEmpty() ? "未填" : cfg.modelWhitelistCsv).append("]");
        }
        sb.append("\n");
        sb.append("• 個人規則（RULES.md）：").append(rules.isEmpty() ? "空白" : (rules.length() + " 字")).append("\n");
        sb.append("• 截斷自動續寫：").append(cfg.autoContinueOnLength ? ("✅ 開啟（最多 " + cfg.maxAutoContinuations + " 次）") : "關閉").append("\n");
        sb.append("• 參數覆寫：Temp=").append(cfg.overrideGlobalTemp ? cfg.globalTemp : "跟隨預設/模型")
          .append(" · TopP=").append(cfg.overrideGlobalTopP ? cfg.globalTopP : "跟隨預設/模型")
          .append(" · MaxTok=").append(cfg.overrideGlobalMaxTokens ? cfg.globalMaxTokens : "跟隨預設/模型").append("\n");
        sb.append("• 已存快照：").append(snapCount).append(" 份\n\n");

        sb.append("【2. 雲端大腦 API】\n");
        sb.append("• 狀態：").append(cloud.isReady() ? "✅ 已就緒" : (cloud.enabled ? "⚠️ 欄位未齊全" : "⏸ 未啟用")).append("\n");
        sb.append("• 模型：").append(cloud.model.isEmpty() ? "未設定" : cloud.model)
          .append(" · 看圖=").append(cloud.visionEnabled ? "開" : "關").append("\n");
        sb.append("• 端點：").append(cloud.baseUrl.isEmpty() ? "未設定" : cloud.baseUrl).append("\n");
        String lastUse = CloudApiEngine.getLastUsageSummary();
        String lastErr = CloudApiEngine.getLastError();
        if (!lastUse.isEmpty()) sb.append("• 最近呼叫：").append(lastUse).append("\n");
        if (!lastErr.isEmpty()) sb.append("• 最近錯誤：").append(lastErr).append("\n");
        sb.append("\n");

        sb.append("【3. 本地推論引擎】\n");
        sb.append("• 狀態：").append(hasLocalLoaded ? "✅ 已載入" : "⏸ 未載入").append("\n");
        sb.append("• 模型：").append(hasLocalLoaded && loadedModelLabel != null ? loadedModelLabel : "無").append("\n");
        sb.append("• 後端：").append(localBackendName != null && !localBackendName.isEmpty() ? localBackendName : "N/A").append("\n\n");

        sb.append("【4. 系統控制權限】\n");
        sb.append("• 無障礙服務：").append(a11y ? "✅ 運行中" : "❌ 未開啟").append("\n");
        sb.append("• Shizuku ADB Shell：").append(szReady ? "✅ 已授權 (uid=2000)" : (szRun ? "⚠️ 運行中待授權" : "⏸ 未啟動")).append("\n");
        boolean termuxInstalled = false;
        try {
            ctx.getPackageManager().getPackageInfo(TermuxController.PKG_TERMUX, 0);
            termuxInstalled = true;
        } catch (Throwable ignored) {}
        sb.append("• Termux：").append(termuxInstalled ? "✅ 已安裝" : "⏸ 未安裝").append("\n\n");

        sb.append("【5. 記憶、技能與 MCP】\n");
        sb.append("• 已訂閱插件源（format:1）：").append(srcCount).append(" 個\n");
        sb.append("• MCP 伺服器：").append(mcpServers.size()).append(" 個（啟用工具 ").append(mcpTools).append(" 個）\n");
        sb.append("• 長期記憶（USER_MEMORY.md）：").append(userMem.trim().isEmpty() ? "空白" : (userMem.trim().length() + " 字")).append("\n");
        sb.append("• 自寫技能庫（SKILL.md）：").append(skillCount).append(" 個\n");
        sb.append("• 離線 RL 訓練資料：").append(rl.sftCount).append(" 筆 SFT · ").append(rl.dpoCount).append(" 筆 DPO · ").append(rl.imageCount).append(" 張圖");
        return sb.toString();
    }
}
