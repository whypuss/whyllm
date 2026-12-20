package com.whypuss.whyllm;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;

import com.google.ai.edge.litertlm.OpenApiTool;
import com.google.ai.edge.litertlm.ToolKt;
import com.google.ai.edge.litertlm.ToolProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 本地 LiteRT-LM 原生精簡 Tool Calling 工具集（實作官方 OpenApiTool）：
 *   - 僅掛載 7 個高頻原子工具，極簡英文 Schema 總量壓在 ~350 tokens 以內（避免拖慢 2B/4B Prefill）
 *   - 每個工具回傳強制截斷 <= 1200 字元，保護本地 4K/8K KV Cache 不爆
 *   - 每次原生觸發皆透過 ToolListener 即時回報，讓使用者在氣泡看到真實工具執行軌跡
 */
public class LiteRtLocalTools {

    public interface ToolListener {
        void onToolCalled(String toolName, String argSummary, String resultPreview);
    }

    private static volatile ToolListener activeListener = null;

    public static void setActiveListener(ToolListener listener) {
        activeListener = listener;
    }

    public static List<ToolProvider> buildCompactToolProviders(Context ctx) {
        final Context appCtx = ctx.getApplicationContext();
        List<ToolProvider> list = new ArrayList<>();

        // 1. list_dir
        list.add(ToolKt.tool(new OpenApiTool() {
            @Override
            public String getToolDescriptionJsonString() {
                return "{\"name\":\"list_dir\",\"description\":\"List files in local web workspace (Download/whyllm).\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\",\"description\":\"Relative subdir, empty for root\"}}}}";
            }

            @Override
            public String execute(String argsJson) {
                String rel = optStr(argsJson, "path", "");
                String res;
                try {
                    File root = getWorkspaceRoot(appCtx);
                    File target = resolveSafe(root, rel);
                    if (!target.exists() || !target.isDirectory()) {
                        res = "Directory not found: " + rel;
                    } else {
                        File[] files = target.listFiles();
                        if (files == null || files.length == 0) {
                            res = "Empty dir: " + (rel.isEmpty() ? "/" : rel);
                        } else {
                            Arrays.sort(files, Comparator.comparing(File::getName));
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < files.length && i < 40; i++) {
                                File f = files[i];
                                sb.append(f.isDirectory() ? "[DIR] " : "[FILE] ")
                                  .append(f.getName())
                                  .append(f.isDirectory() ? "/" : (" (" + f.length() + "B)"))
                                  .append("\n");
                            }
                            res = sb.toString().trim();
                        }
                    }
                } catch (Throwable t) {
                    res = "Error: " + t.getMessage();
                }
                return finish("list_dir", rel.isEmpty() ? "/" : rel, res);
            }
        }));

        // 2. read_file
        list.add(ToolKt.tool(new OpenApiTool() {
            @Override
            public String getToolDescriptionJsonString() {
                return "{\"name\":\"read_file\",\"description\":\"Read text file in web workspace.\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\",\"description\":\"Relative path e.g. index.html\"}},\"required\":[\"path\"]}}";
            }

            @Override
            public String execute(String argsJson) {
                String rel = optStr(argsJson, "path", "index.html");
                String res;
                try {
                    File target = resolveSafe(getWorkspaceRoot(appCtx), rel);
                    if (!target.exists() || !target.isFile()) {
                        res = "File not found: " + rel;
                    } else {
                        String text = new String(java.nio.file.Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8);
                        if (text.length() > 1100) {
                            res = text.substring(0, 1100) + "\n...[truncated, total " + text.length() + " chars]";
                        } else {
                            res = text;
                        }
                    }
                } catch (Throwable t) {
                    res = "Error: " + t.getMessage();
                }
                return finish("read_file", rel, res);
            }
        }));

        // 3. edit_file
        list.add(ToolKt.tool(new OpenApiTool() {
            @Override
            public String getToolDescriptionJsonString() {
                return "{\"name\":\"edit_file\",\"description\":\"Replace exact text in workspace file and refresh preview server.\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\",\"description\":\"File path e.g. index.html\"},\"target\":{\"type\":\"string\",\"description\":\"Exact old text\"},\"replacement\":{\"type\":\"string\",\"description\":\"New text\"}},\"required\":[\"path\",\"target\",\"replacement\"]}}";
            }

            @Override
            public String execute(String argsJson) {
                String rel = optStr(argsJson, "path", "index.html");
                String target = optStr(argsJson, "target", "");
                String repl = optStr(argsJson, "replacement", "");
                String res;
                try {
                    if (target.isEmpty()) {
                        res = "Error: target cannot be empty";
                    } else {
                        File f = resolveSafe(getWorkspaceRoot(appCtx), rel);
                        if (!f.exists() || !f.isFile()) {
                            res = "File not found: " + rel;
                        } else {
                            String old = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                            if (!old.contains(target)) {
                                res = "Target text not found in " + rel + ". Call read_file first.";
                            } else {
                                String updated = old.replace(target, repl);
                                String url = UniversalReActAgent.publishLocalPreviewSite(appCtx, rel, updated);
                                res = "Updated " + rel + " (" + updated.length() + " chars). Preview: " + url + "?v=" + (System.currentTimeMillis() / 1000L);
                            }
                        }
                    }
                } catch (Throwable t) {
                    res = "Error: " + t.getMessage();
                }
                return finish("edit_file", rel, res);
            }
        }));

        // 4. write_file
        list.add(ToolKt.tool(new OpenApiTool() {
            @Override
            public String getToolDescriptionJsonString() {
                return "{\"name\":\"write_file\",\"description\":\"Create or overwrite file in web workspace and start local HTTP preview.\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\",\"description\":\"File path e.g. index.html\"},\"content\":{\"type\":\"string\",\"description\":\"Full file content\"}},\"required\":[\"path\",\"content\"]}}";
            }

            @Override
            public String execute(String argsJson) {
                String rel = optStr(argsJson, "path", "index.html");
                String content = optStr(argsJson, "content", "");
                String res;
                try {
                    String url = UniversalReActAgent.publishLocalPreviewSite(appCtx, rel, content);
                    res = "Saved " + rel + " (" + content.length() + " chars). Preview: " + url + "?v=" + (System.currentTimeMillis() / 1000L);
                } catch (Throwable t) {
                    res = "Error: " + t.getMessage();
                }
                return finish("write_file", rel, res);
            }
        }));

        // 5. open_app
        list.add(ToolKt.tool(new OpenApiTool() {
            @Override
            public String getToolDescriptionJsonString() {
                return "{\"name\":\"open_app\",\"description\":\"Open an installed Android app by name or package.\",\"parameters\":{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\",\"description\":\"App name e.g. Chrome, Taobao, Settings\"}},\"required\":[\"name\"]}}";
            }

            @Override
            public String execute(String argsJson) {
                String name = optStr(argsJson, "name", "");
                String res;
                try {
                    PhoneTools.ToolResult tr = PhoneTools.executeToolCall(appCtx, "open_app(\"" + name.replace("\"", "") + "\")");
                    res = tr != null ? tr.reply : ("Tried opening " + name);
                } catch (Throwable t) {
                    res = "Error: " + t.getMessage();
                }
                return finish("open_app", name, res);
            }
        }));

        // 6. open_url
        list.add(ToolKt.tool(new OpenApiTool() {
            @Override
            public String getToolDescriptionJsonString() {
                return "{\"name\":\"open_url\",\"description\":\"Open a URL in phone browser.\",\"parameters\":{\"type\":\"object\",\"properties\":{\"url\":{\"type\":\"string\",\"description\":\"http:// or https:// URL\"}},\"required\":[\"url\"]}}";
            }

            @Override
            public String execute(String argsJson) {
                String url = optStr(argsJson, "url", "");
                String res;
                try {
                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                        url = "http://" + url;
                    }
                    Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    appCtx.startActivity(it);
                    res = "Opened URL in browser: " + url;
                } catch (Throwable t) {
                    res = "Error: " + t.getMessage();
                }
                return finish("open_url", url, res);
            }
        }));

        // 7. web_search
        list.add(ToolKt.tool(new OpenApiTool() {
            @Override
            public String getToolDescriptionJsonString() {
                return "{\"name\":\"web_search\",\"description\":\"Search the web for live info, news, or facts.\",\"parameters\":{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\",\"description\":\"Search query\"}},\"required\":[\"query\"]}}";
            }

            @Override
            public String execute(String argsJson) {
                String q = optStr(argsJson, "query", "");
                String res;
                try {
                    WebSearchEngine.SearchResult sr = WebSearchEngine.searchLive(q);
                    String raw = (sr != null && sr.contextText != null) ? sr.contextText : "";
                    if (raw == null || raw.trim().isEmpty()) {
                        res = "No results for: " + q;
                    } else if (raw.length() > 900) {
                        res = raw.substring(0, 900) + "...";
                    } else {
                        res = raw;
                    }
                } catch (Throwable t) {
                    res = "Error: " + t.getMessage();
                }
                return finish("web_search", q, res);
            }
        }));

        return list;
    }

    private static String finish(String toolName, String argSummary, String rawResult) {
        String out = rawResult == null ? "" : rawResult.trim();
        if (out.length() > 1200) out = out.substring(0, 1200) + "...";
        ToolListener l = activeListener;
        if (l != null) {
            try {
                String preview = out.replaceAll("\\s+", " ");
                if (preview.length() > 100) preview = preview.substring(0, 100) + "…";
                l.onToolCalled(toolName, argSummary, preview);
            } catch (Throwable ignored) {}
        }
        return out;
    }

    private static String optStr(String json, String key, String def) {
        if (json == null || json.trim().isEmpty()) return def;
        try {
            JSONObject o = new JSONObject(json);
            String v = o.optString(key, def);
            return v != null ? v.trim() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static File getWorkspaceRoot(Context ctx) {
        try {
            File base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File dir = new File(base, "whyllm");
            if (dir.exists() || dir.mkdirs()) return dir;
        } catch (Throwable ignored) {}
        File fb = new File(ctx.getExternalFilesDir(null), "www");
        if (!fb.exists()) fb.mkdirs();
        return fb;
    }

    private static File resolveSafe(File root, String rel) throws Exception {
        String clean = (rel == null ? "" : rel.trim()).replace('\\', '/');
        while (clean.startsWith("/")) clean = clean.substring(1);
        File target = clean.isEmpty() ? root : new File(root, clean);
        String rc = root.getCanonicalPath();
        String tc = target.getCanonicalPath();
        if (!tc.equals(rc) && !tc.startsWith(rc + File.separator)) {
            throw new SecurityException("Blocked path outside workspace: " + rel);
        }
        return target;
    }
}
