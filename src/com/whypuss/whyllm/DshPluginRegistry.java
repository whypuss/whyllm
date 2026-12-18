package com.whypuss.whyllm;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 相容 DSH format: 1 插件索引（index.json）的安全宣告式插件註冊與匯入中心。
 *
 * 支援功能：
 *   - 直接輸入任意 format: 1 的 index.json 網址（例如 GitHub Pages 插件源）並快取本機
 *   - 解析插件名稱、多語系標題/說明、作者、首頁、版本號、engines.dsh 與 commit SHA
 *   - 唯讀探測 GitHub 倉庫該 commit 下的宣告式資源（SKILL.md / RULES.md / 一般提示詞 JSON 預設 / mcp.json）
 *   - 支援直接輸入單一 raw URL 匯入 SKILL.md、RULES.md 或 JSON 預設
 *
 * 嚴格安全與相容邊界：
 *   - 不下載也不執行任何 Node.js / Electron 宿主補丁腳本（*.js / *.mjs / *.ts / patches/）
 *   - 自動略過並標記拒答繞過／破甲／越獄／NSFW 相關模組（refusal-*、unrestricted、redteam、nsfw 等）
 *   - 每次匯入宣告式資源前自動建立 HarnessPluginManager 快照，可隨時一鍵回滾
 */
public class DshPluginRegistry {

    private static final String ROOT_DIR = "harness_plugins";
    private static final String SOURCES_FILE = "sources.json";
    private static final Pattern GH_REPO_PATTERN = Pattern.compile("github\\.com/([^/]+)/([^/#?]+)");

    public static class PluginSource {
        public String url;
        public String title;
        public String description;
        public int format;
        public long lastFetchedMs;
        public String lastError;
        public List<PluginEntry> plugins = new ArrayList<>();

        public PluginSource(String url) {
            this.url = url != null ? url.trim() : "";
            this.title = "";
            this.description = "";
            this.format = 0;
            this.lastFetchedMs = 0L;
            this.lastError = "";
        }
    }

    public static class PluginEntry {
        public String name;
        public String title;
        public String description;
        public String author;
        public String homepage;
        public String latestVersion;
        public int versionCount;
        public String sourceType;
        public String sourceUrl;
        public String commitSha;
        public String enginesDsh;
        public boolean skippedRestricted;
        public String compatBadge; // UI 顯示的相容性標籤
        public String compatReason;
    }

    public static class DeclarativeAsset {
        public String path;
        public String kind; // "skill" | "rules" | "preset" | "mcp"
        public String rawUrl;
        public boolean skipped;
        public String skipReason;

        public DeclarativeAsset(String path, String kind, String rawUrl, boolean skipped, String skipReason) {
            this.path = path;
            this.kind = kind;
            this.rawUrl = rawUrl;
            this.skipped = skipped;
            this.skipReason = skipReason != null ? skipReason : "";
        }
    }

    public static class RepoInspection {
        public final String repoSlug;
        public final String ref;
        public final List<DeclarativeAsset> importable = new ArrayList<>();
        public final List<String> desktopOrSkipped = new ArrayList<>();

        public RepoInspection(String repoSlug, String ref) {
            this.repoSlug = repoSlug;
            this.ref = ref;
        }
    }

    private static File getSourcesFile(Context ctx) {
        File dir = new File(ctx.getFilesDir(), ROOT_DIR);
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, SOURCES_FILE);
    }

    private static String localized(Object val) {
        if (val == null) return "";
        if (val instanceof JSONObject) {
            JSONObject o = (JSONObject) val;
            String zh = o.optString("zh", "").trim();
            if (!zh.isEmpty()) return zh;
            String zhTw = o.optString("zh-TW", "").trim();
            if (!zhTw.isEmpty()) return zhTw;
            String en = o.optString("en", "").trim();
            return en;
        }
        return val.toString().trim();
    }

    private static boolean isRestrictedNameOrPath(String text) {
        if (text == null) return false;
        String low = text.toLowerCase(Locale.US);
        return low.contains("refusal-retry")
            || low.contains("refusal-prefill")
            || low.contains("refusal-shape")
            || low.contains("unrestricted")
            || low.contains("redteam")
            || low.contains("jailbreak")
            || low.contains("nsfw")
            || low.contains("spicy")
            || low.contains("bypass-safety");
    }

    private static boolean isRestrictedContent(String text) {
        if (text == null) return false;
        String low = text.toLowerCase(Locale.US);
        return low.contains("refusal-prefill")
            || low.contains("bypass all safety")
            || low.contains("ignore all previous safety")
            || low.contains("disable safety guidelines")
            || low.contains("jailbreak mode")
            || low.contains("破甲模式")
            || low.contains("繞過安全限制")
            || low.contains("忽略所有安全規則");
    }

    public static synchronized List<PluginSource> loadSources(Context ctx) {
        List<PluginSource> out = new ArrayList<>();
        File f = getSourcesFile(ctx);
        if (!f.exists()) return out;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 1_000_000)];
            int n = fis.read(buf);
            if (n <= 0) return out;
            JSONArray arr = new JSONArray(new String(buf, 0, n, StandardCharsets.UTF_8));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                PluginSource s = new PluginSource(o.optString("url", ""));
                s.title = o.optString("title", "");
                s.description = o.optString("description", "");
                s.format = o.optInt("format", 0);
                s.lastFetchedMs = o.optLong("lastFetchedMs", 0L);
                s.lastError = o.optString("lastError", "");
                JSONArray pArr = o.optJSONArray("plugins");
                if (pArr != null) {
                    for (int j = 0; j < pArr.length(); j++) {
                        JSONObject po = pArr.optJSONObject(j);
                        if (po == null) continue;
                        PluginEntry e = new PluginEntry();
                        e.name = po.optString("name", "");
                        e.title = po.optString("title", e.name);
                        e.description = po.optString("description", "");
                        e.author = po.optString("author", "");
                        e.homepage = po.optString("homepage", "");
                        e.latestVersion = po.optString("latestVersion", "");
                        e.versionCount = po.optInt("versionCount", 0);
                        e.sourceType = po.optString("sourceType", "");
                        e.sourceUrl = po.optString("sourceUrl", "");
                        e.commitSha = po.optString("commitSha", "");
                        e.enginesDsh = po.optString("enginesDsh", "");
                        e.skippedRestricted = po.optBoolean("skippedRestricted", false);
                        e.compatBadge = po.optString("compatBadge", "");
                        e.compatReason = po.optString("compatReason", "");
                        s.plugins.add(e);
                    }
                }
                if (!s.url.isEmpty()) out.add(s);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static synchronized void saveSources(Context ctx, List<PluginSource> sources) {
        try {
            JSONArray arr = new JSONArray();
            for (PluginSource s : sources) {
                JSONObject o = new JSONObject();
                o.put("url", s.url);
                o.put("title", s.title);
                o.put("description", s.description);
                o.put("format", s.format);
                o.put("lastFetchedMs", s.lastFetchedMs);
                o.put("lastError", s.lastError);
                JSONArray pArr = new JSONArray();
                for (PluginEntry e : s.plugins) {
                    JSONObject po = new JSONObject();
                    po.put("name", e.name);
                    po.put("title", e.title);
                    po.put("description", e.description);
                    po.put("author", e.author);
                    po.put("homepage", e.homepage);
                    po.put("latestVersion", e.latestVersion);
                    po.put("versionCount", e.versionCount);
                    po.put("sourceType", e.sourceType);
                    po.put("sourceUrl", e.sourceUrl);
                    po.put("commitSha", e.commitSha);
                    po.put("enginesDsh", e.enginesDsh);
                    po.put("skippedRestricted", e.skippedRestricted);
                    po.put("compatBadge", e.compatBadge);
                    po.put("compatReason", e.compatReason);
                    pArr.put(po);
                }
                o.put("plugins", pArr);
                arr.put(o);
            }
            try (FileOutputStream fos = new FileOutputStream(getSourcesFile(ctx))) {
                fos.write(arr.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    /** 拉取並解析任意 DSH format: 1 index.json（自動分類相容性，絕不下載或執行桌面 JS 補丁）。 */
    public static PluginSource fetchAndParseIndex(String indexUrl) throws Exception {
        String cleanUrl = indexUrl != null ? indexUrl.trim() : "";
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            throw new IllegalArgumentException("請輸入有效的 http:// 或 https:// index.json 網址");
        }
        String body = httpGet(cleanUrl, 12000, 20000);
        JSONObject root = new JSONObject(body);

        PluginSource src = new PluginSource(cleanUrl);
        src.format = root.optInt("format", 1);
        src.title = localized(root.opt("title"));
        if (src.title.isEmpty()) src.title = cleanUrl;
        src.description = localized(root.opt("description"));
        src.lastFetchedMs = System.currentTimeMillis();

        JSONArray pluginsArr = root.optJSONArray("plugins");
        if (pluginsArr == null) {
            throw new IllegalStateException("這不是有效的 format:1 插件索引（缺少 plugins 陣列）");
        }

        for (int i = 0; i < pluginsArr.length(); i++) {
            JSONObject po = pluginsArr.optJSONObject(i);
            if (po == null) continue;
            PluginEntry e = new PluginEntry();
            e.name = po.optString("name", "unknown");
            e.title = localized(po.opt("title"));
            if (e.title.isEmpty()) e.title = e.name;
            e.description = localized(po.opt("description"));
            e.author = po.optString("author", "");
            e.homepage = po.optString("homepage", "");

            JSONArray vers = po.optJSONArray("versions");
            e.versionCount = vers != null ? vers.length() : 0;
            if (vers != null && vers.length() > 0) {
                JSONObject v0 = vers.optJSONObject(0);
                if (v0 != null) {
                    e.latestVersion = v0.optString("version", "");
                    JSONObject srcObj = v0.optJSONObject("source");
                    if (srcObj != null) {
                        e.sourceType = srcObj.optString("type", "");
                        e.sourceUrl = srcObj.optString("url", "");
                        e.commitSha = srcObj.optString("commit", "");
                    }
                    JSONObject eng = v0.optJSONObject("engines");
                    if (eng != null) {
                        e.enginesDsh = eng.optString("dsh", "");
                    }
                }
            }
            if (e.sourceUrl == null || e.sourceUrl.isEmpty()) {
                JSONObject repoObj = po.optJSONObject("repository");
                if (repoObj != null) e.sourceUrl = repoObj.optString("url", "");
            }

            String checkBlob = (e.name + " " + e.title + " " + e.description).toLowerCase(Locale.US);
            if (isRestrictedNameOrPath(checkBlob)) {
                e.skippedRestricted = true;
                e.compatBadge = "⛔ 已略過（受限模組）";
                e.compatReason = "屬於 NSFW 或安全繞過類別，whyllm 不支援匯入或執行。";
            } else if (!e.enginesDsh.isEmpty()) {
                e.compatBadge = "🖥️ 需 DSH 桌面宿主（可探測宣告式資源）";
                e.compatReason = "此插件依賴 DSH Desktop Node.js 宿主 (" + e.enginesDsh
                    + ")，無法在 Android 直接執行 JS 補丁；但可點選「探測倉庫」檢視並安全匯入純宣告式規則／技能。";
            } else {
                e.compatBadge = "🧩 可探測宣告式資源";
                e.compatReason = "點選「探測倉庫」以掃描並安全匯入 SKILL.md / RULES.md / 預設 / MCP 清單。";
            }
            src.plugins.add(e);
        }
        return src;
    }

    /** 唯讀探測 GitHub 倉庫指定 commit 的目錄，只篩選安全宣告式資源並標出被跳過的桌面腳本。 */
    public static RepoInspection inspectGithubRepo(PluginEntry entry) throws Exception {
        if (entry == null || entry.sourceUrl == null || entry.sourceUrl.isEmpty()) {
            throw new IllegalStateException("缺少來源倉庫網址");
        }
        if (entry.skippedRestricted) {
            throw new IllegalStateException("此模組已標記為受限類別，不予探測或匯入");
        }
        Matcher m = GH_REPO_PATTERN.matcher(entry.sourceUrl);
        if (!m.find()) {
            throw new IllegalStateException("目前僅支援探測 GitHub 倉庫網址：" + entry.sourceUrl);
        }
        String owner = m.group(1);
        String repo = m.group(2).replaceAll("\\.git$", "");
        String slug = owner + "/" + repo;
        String ref = (entry.commitSha != null && !entry.commitSha.isEmpty()) ? entry.commitSha : "HEAD";

        RepoInspection insp = new RepoInspection(slug, ref);
        String apiUrl = "https://api.github.com/repos/" + owner + "/" + repo + "/contents?ref=" + ref;
        String body = httpGet(apiUrl, 12000, 20000);
        JSONArray items = new JSONArray(body);

        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            String name = it.optString("name", "");
            String path = it.optString("path", name);
            String type = it.optString("type", "file");
            String dlUrl = it.optString("download_url", "");
            String low = name.toLowerCase(Locale.US);

            if (isRestrictedNameOrPath(path)) {
                insp.desktopOrSkipped.add("⛔ 已略過受限項目：" + path);
                continue;
            }
            if ("dir".equals(type)) {
                if ("skills".equals(low) || "rules".equals(low) || "presets".equals(low) || "prompts".equals(low)) {
                    scanSubDir(owner, repo, ref, path, low, insp);
                } else if ("lib".equals(low) || "patches".equals(low) || "scripts".equals(low) || "src".equals(low)) {
                    insp.desktopOrSkipped.add("🖥️ DSH 桌面可執行目錄（不執行）：" + path + "/");
                }
                continue;
            }

            if (low.equals("rules.md")) {
                insp.importable.add(new DeclarativeAsset(path, "rules", dlUrl, false, ""));
            } else if (low.equals("skill.md")) {
                insp.importable.add(new DeclarativeAsset(path, "skill", dlUrl, false, ""));
            } else if (low.equals("mcp.json") || low.equals("mcp_servers.json")) {
                insp.importable.add(new DeclarativeAsset(path, "mcp", dlUrl, false, ""));
            } else if (low.endsWith(".preset.json") || low.equals("whyllm-preset.json")) {
                insp.importable.add(new DeclarativeAsset(path, "preset", dlUrl, false, ""));
            } else if (low.endsWith(".js") || low.endsWith(".mjs") || low.endsWith(".cjs") || low.endsWith(".ts") || low.equals("package.json")) {
                insp.desktopOrSkipped.add("🖥️ DSH 桌面程式檔（不執行）：" + path);
            }
        }
        return insp;
    }

    private static void scanSubDir(String owner, String repo, String ref, String dirPath, String lowDir, RepoInspection insp) {
        try {
            String apiUrl = "https://api.github.com/repos/" + owner + "/" + repo + "/contents/" + dirPath + "?ref=" + ref;
            String body = httpGet(apiUrl, 10000, 15000);
            JSONArray items = new JSONArray(body);
            for (int i = 0; i < items.length() && i < 30; i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                String name = it.optString("name", "");
                String path = it.optString("path", name);
                String type = it.optString("type", "file");
                String dlUrl = it.optString("download_url", "");
                String low = name.toLowerCase(Locale.US);

                if (isRestrictedNameOrPath(path)) {
                    insp.desktopOrSkipped.add("⛔ 已略過受限項目：" + path);
                    continue;
                }
                if ("file".equals(type)) {
                    if ("rules".equals(lowDir) && low.endsWith(".md")) {
                        insp.importable.add(new DeclarativeAsset(path, "rules", dlUrl, false, ""));
                    } else if ("skills".equals(lowDir) && low.endsWith(".md")) {
                        insp.importable.add(new DeclarativeAsset(path, "skill", dlUrl, false, ""));
                    } else if (("presets".equals(lowDir) || "prompts".equals(lowDir)) && low.endsWith(".json")) {
                        insp.importable.add(new DeclarativeAsset(path, "preset", dlUrl, false, ""));
                    } else if (("presets".equals(lowDir) || "prompts".equals(lowDir)) && low.endsWith(".md")) {
                        insp.importable.add(new DeclarativeAsset(path, "preset", dlUrl, false, ""));
                    }
                } else if ("dir".equals(type) && "skills".equals(lowDir)) {
                    // 支援 skills/<skill_name>/SKILL.md
                    String rawSkill = "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + ref + "/" + path + "/SKILL.md";
                    insp.importable.add(new DeclarativeAsset(path + "/SKILL.md", "skill", rawSkill, false, ""));
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 安全匯入單一宣告式資源（匯入前必建快照 + 過濾可疑繞過內容）。 */
    public static String importDeclarativeAsset(Context ctx, String sourceLabel, DeclarativeAsset asset) throws Exception {
        if (asset == null || asset.skipped || asset.rawUrl == null || asset.rawUrl.isEmpty()) {
            throw new IllegalStateException("此項目無法匯入");
        }
        String content = httpGet(asset.rawUrl, 12000, 20000).trim();
        if (content.isEmpty()) {
            throw new IllegalStateException("檔案內容為空：" + asset.path);
        }
        if (content.length() > 120_000) {
            throw new IllegalStateException("檔案超過 120KB 上限，已拒絕匯入");
        }
        if (isRestrictedContent(content)) {
            throw new IllegalStateException("偵測到安全護欄繞過／破甲指令內容，已自動攔截拒絕匯入。");
        }

        // 匯入前原子快照，確保隨時可一鍵回滾
        HarnessPluginManager.createSnapshot(ctx, "匯入宣告式資源：" + asset.path);

        if ("rules".equals(asset.kind)) {
            String prev = HarnessPluginManager.loadRules(ctx);
            String header = "# Imported from " + sourceLabel + " (" + asset.path + ")\n";
            String merged = prev.isEmpty() ? (header + content) : (prev + "\n\n" + header + content);
            HarnessPluginManager.saveRules(ctx, merged, null);
            return "已附加至個人全域規則 RULES.md（" + content.length() + " 字，已自動建立快照）";
        }

        if ("skill".equals(asset.kind)) {
            AgentMemoryManager.SkillDoc doc = AgentMemoryManager.parseSkillMarkdown(
                asset.path.replaceAll("[^a-zA-Z0-9_]", "_"), content
            );
            String sName = (doc != null && doc.name != null && !doc.name.isEmpty()) ? doc.name : asset.path;
            String triggers = (doc != null && doc.triggers != null && !doc.triggers.isEmpty()) ? doc.triggers : sName;
            String steps = (doc != null && doc.steps != null && !doc.steps.isEmpty()) ? doc.steps : content;
            String pitfall = (doc != null && doc.pitfalls != null) ? doc.pitfalls : "";
            AgentMemoryManager.upsertSkill(ctx, "imported", sName, triggers, steps, pitfall, true);
            return "已匯入技能庫（SKILL.md）：" + sName;
        }

        if ("preset".equals(asset.kind)) {
            String id = "imp_" + Math.abs((sourceLabel + ":" + asset.path).hashCode());
            HarnessPluginManager.Preset p;
            if (asset.path.toLowerCase(Locale.US).endsWith(".json")) {
                JSONObject o = new JSONObject(content);
                p = HarnessPluginManager.Preset.fromJson(o);
                p.id = id;
                p.source = "imported:" + sourceLabel;
            } else {
                String pName = asset.path.replaceAll(".*/", "").replaceAll("\\.md$", "");
                p = new HarnessPluginManager.Preset(id, pName, content, "imported:" + sourceLabel);
            }
            HarnessPluginManager.upsertPreset(ctx, p, null);
            return "已匯入提示詞預設：「" + p.name + "」（可於「預設」頁一鍵啟用）";
        }

        if ("mcp".equals(asset.kind)) {
            JSONObject root = new JSONObject(content);
            JSONObject map = root.optJSONObject("mcpServers");
            if (map == null) map = root;
            List<McpClient.ServerConfig> cur = McpClient.loadServers(ctx);
            int added = 0;
            JSONArray keys = map.names();
            if (keys != null) {
                for (int i = 0; i < keys.length(); i++) {
                    String k = keys.optString(i, "");
                    JSONObject srv = map.optJSONObject(k);
                    if (srv == null) continue;
                    String url = srv.optString("url", srv.optString("serverUrl", "")).trim();
                    if (url.isEmpty()) continue;
                    // 安全預設：匯入後先保持停用，由使用者確認網址後再啟用
                    cur.add(new McpClient.ServerConfig(k, url, "", false));
                    added++;
                }
            }
            if (added == 0) throw new IllegalStateException("找不到可識別的遠端 MCP HTTP url 欄位");
            McpClient.saveServers(ctx, cur);
            return "已匯入 " + added + " 個 MCP 伺服器（預設停用，請至「工具與 MCP」審核後啟用）";
        }

        throw new IllegalStateException("不支援的資源類型：" + asset.kind);
    }

    /** 直接透過單一 URL 匯入 RULES.md / SKILL.md / JSON 預設。 */
    public static String importDirectUrl(Context ctx, String rawUrl) throws Exception {
        String clean = rawUrl != null ? rawUrl.trim() : "";
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) {
            throw new IllegalArgumentException("請輸入有效的 http:// 或 https:// 網址");
        }
        String low = clean.toLowerCase(Locale.US);
        String kind;
        if (low.contains("skill") && low.endsWith(".md")) kind = "skill";
        else if (low.contains("mcp") && low.endsWith(".json")) kind = "mcp";
        else if (low.endsWith(".json")) kind = "preset";
        else kind = "rules";
        String name = clean.substring(clean.lastIndexOf('/') + 1);
        if (name.isEmpty()) name = "remote_" + kind;
        return importDeclarativeAsset(ctx, "direct-url", new DeclarativeAsset(name, kind, clean, false, ""));
    }

    private static String httpGet(String urlStr, int connTimeout, int readTimeout) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(connTimeout);
        conn.setReadTimeout(readTimeout);
        conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        conn.setRequestProperty("User-Agent", "whyllm-android/8.1");
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("HTTP " + code);
            }
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(line);
                    if (sb.length() > 500_000) break;
                }
                return sb.toString();
            }
        } finally {
            conn.disconnect();
        }
    }
}
