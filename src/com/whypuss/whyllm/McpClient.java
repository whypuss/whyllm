package com.whypuss.whyllm;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 原生 Android MCP (Model Context Protocol) Streamable HTTP / JSON-RPC 2.0 客戶端。
 * 支援連線任意遠端 MCP Server（initialize → tools/list → tools/call），支援 JSON 與 SSE 回應格式。
 */
public class McpClient {

    private static final String FILE_NAME = "mcp_servers.json";
    private static final AtomicInteger RPC_ID = new AtomicInteger(1);

    public static class RemoteTool {
        public String name;
        public String description;
        public String serverName;
        public String serverUrl;
        public String bearerToken;

        public RemoteTool(String name, String description, String serverName, String serverUrl, String bearerToken) {
            this.name = name;
            this.description = description != null ? description : "";
            this.serverName = serverName;
            this.serverUrl = serverUrl;
            this.bearerToken = bearerToken != null ? bearerToken : "";
        }
    }

    public static class ServerConfig {
        public String name;
        public String url;
        public String bearerToken;
        public boolean enabled;
        public List<RemoteTool> tools = new ArrayList<>();

        public ServerConfig(String name, String url, String bearerToken, boolean enabled) {
            this.name = name;
            this.url = url;
            this.bearerToken = bearerToken != null ? bearerToken : "";
            this.enabled = enabled;
        }
    }

    public static synchronized List<ServerConfig> loadServers(Context ctx) {
        List<ServerConfig> list = new ArrayList<>();
        File f = new File(ctx.getFilesDir(), FILE_NAME);
        if (!f.exists()) return list;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 1_000_000)];
            int n = fis.read(buf);
            if (n <= 0) return list;
            JSONArray arr = new JSONArray(new String(buf, 0, n, StandardCharsets.UTF_8));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                ServerConfig sc = new ServerConfig(
                    o.optString("name", "MCP"),
                    o.optString("url", ""),
                    o.optString("token", ""),
                    o.optBoolean("enabled", true)
                );
                JSONArray tArr = o.optJSONArray("tools");
                if (tArr != null) {
                    for (int j = 0; j < tArr.length(); j++) {
                        JSONObject to = tArr.getJSONObject(j);
                        sc.tools.add(new RemoteTool(
                            to.optString("name", ""),
                            to.optString("description", ""),
                            sc.name, sc.url, sc.bearerToken
                        ));
                    }
                }
                if (!sc.url.isEmpty()) list.add(sc);
            }
        } catch (Throwable ignored) {}
        return list;
    }

    public static synchronized void saveServers(Context ctx, List<ServerConfig> servers) {
        try {
            JSONArray arr = new JSONArray();
            for (ServerConfig sc : servers) {
                JSONObject o = new JSONObject();
                o.put("name", sc.name);
                o.put("url", sc.url);
                o.put("token", sc.bearerToken);
                o.put("enabled", sc.enabled);
                JSONArray tArr = new JSONArray();
                for (RemoteTool t : sc.tools) {
                    JSONObject to = new JSONObject();
                    to.put("name", t.name);
                    to.put("description", t.description);
                    tArr.put(to);
                }
                o.put("tools", tArr);
                arr.put(o);
            }
            File f = new File(ctx.getFilesDir(), FILE_NAME);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(arr.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    public static List<RemoteTool> listEnabledTools(Context ctx) {
        List<RemoteTool> out = new ArrayList<>();
        for (ServerConfig sc : loadServers(ctx)) {
            if (!sc.enabled) continue;
            out.addAll(sc.tools);
        }
        return out;
    }

    /** 連線 MCP Server：執行 initialize + tools/list 並更新工具清單。 */
    public static List<RemoteTool> discoverTools(ServerConfig sc) throws Exception {
        String[] sessionBox = new String[]{null};

        JSONObject initParams = new JSONObject();
        initParams.put("protocolVersion", "2024-11-05");
        initParams.put("capabilities", new JSONObject());
        JSONObject clientInfo = new JSONObject();
        clientInfo.put("name", "whyllm-android");
        clientInfo.put("version", "7.4.0");
        initParams.put("clientInfo", clientInfo);

        // 1. initialize（某些輕量 MCP 伺服器可免 initialize 直接 list，容錯處理）
        try {
            postJsonRpc(sc.url, sc.bearerToken, sessionBox, "initialize", initParams);
        } catch (Throwable ignored) {}

        // 2. tools/list
        JSONObject resp = postJsonRpc(sc.url, sc.bearerToken, sessionBox, "tools/list", new JSONObject());
        if (resp == null) throw new IllegalStateException("MCP 伺服器未回傳有效 JSON-RPC 回應");
        if (resp.has("error")) {
            throw new IllegalStateException("MCP 錯誤：" + resp.get("error").toString());
        }
        JSONObject result = resp.optJSONObject("result");
        JSONArray toolsArr = result != null ? result.optJSONArray("tools") : null;
        List<RemoteTool> found = new ArrayList<>();
        if (toolsArr != null) {
            for (int i = 0; i < toolsArr.length(); i++) {
                JSONObject t = toolsArr.getJSONObject(i);
                String tName = t.optString("name", "").trim();
                String tDesc = t.optString("description", "").trim();
                if (tDesc.length() > 80) tDesc = tDesc.substring(0, 80) + "…";
                if (!tName.isEmpty()) {
                    found.add(new RemoteTool(tName, tDesc, sc.name, sc.url, sc.bearerToken));
                }
            }
        }
        sc.tools = found;
        return found;
    }

    /** 呼叫遠端 MCP 工具並回傳純文字結果。 */
    public static String callTool(Context ctx, String toolName, JSONObject arguments) throws Exception {
        RemoteTool target = null;
        for (RemoteTool t : listEnabledTools(ctx)) {
            if (t.name.equals(toolName)) {
                target = t;
                break;
            }
        }
        if (target == null) return null;

        String[] sessionBox = new String[]{null};
        try {
            JSONObject initParams = new JSONObject();
            initParams.put("protocolVersion", "2024-11-05");
            initParams.put("capabilities", new JSONObject());
            JSONObject ci = new JSONObject();
            ci.put("name", "whyllm-android");
            ci.put("version", "7.4.0");
            initParams.put("clientInfo", ci);
            postJsonRpc(target.serverUrl, target.bearerToken, sessionBox, "initialize", initParams);
        } catch (Throwable ignored) {}

        JSONObject params = new JSONObject();
        params.put("name", target.name);
        params.put("arguments", arguments != null ? arguments : new JSONObject());

        JSONObject resp = postJsonRpc(target.serverUrl, target.bearerToken, sessionBox, "tools/call", params);
        if (resp == null) return "MCP 無回應";
        if (resp.has("error")) return "MCP 錯誤：" + resp.get("error").toString();

        JSONObject result = resp.optJSONObject("result");
        if (result == null) return resp.toString();
        JSONArray content = result.optJSONArray("content");
        if (content != null && content.length() > 0) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < content.length(); i++) {
                JSONObject item = content.optJSONObject(i);
                if (item == null) continue;
                String txt = item.optString("text", "");
                if (!txt.isEmpty()) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(txt);
                }
            }
            if (sb.length() > 0) {
                String out = sb.toString();
                return out.length() > 2000 ? out.substring(0, 2000) + "…" : out;
            }
        }
        String fallback = result.toString();
        return fallback.length() > 1500 ? fallback.substring(0, 1500) + "…" : fallback;
    }

    /** 產生簡潔的系統提示詞片段，讓本地模型知道目前已掛載哪些 MCP 遠端工具。 */
    public static String buildMcpPromptSnippet(Context ctx) {
        List<RemoteTool> tools = listEnabledTools(ctx);
        if (tools.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n【已掛載外部 MCP 工具（如需呼叫請單獨輸出 <mcp_tool>{\"name\":\"工具名\",\"args\":{...}}</mcp_tool>）】\n");
        for (int i = 0; i < Math.min(12, tools.size()); i++) {
            RemoteTool t = tools.get(i);
            sb.append("- ").append(t.name);
            if (!t.description.isEmpty()) sb.append("：").append(t.description);
            sb.append("\n");
        }
        return sb.toString();
    }

    private static JSONObject postJsonRpc(
        String endpoint, String bearerToken, String[] sessionBox, String method, JSONObject params
    ) throws Exception {
        JSONObject reqBody = new JSONObject();
        reqBody.put("jsonrpc", "2.0");
        reqBody.put("id", RPC_ID.getAndIncrement());
        reqBody.put("method", method);
        if (params != null) reqBody.put("params", params);

        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(20_000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json, text/event-stream");
            conn.setRequestProperty("User-Agent", "whyllm-mcp/7.4.0");
            if (bearerToken != null && !bearerToken.trim().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + bearerToken.trim());
            }
            if (sessionBox != null && sessionBox[0] != null && !sessionBox[0].isEmpty()) {
                conn.setRequestProperty("Mcp-Session-Id", sessionBox[0]);
            }

            byte[] payload = reqBody.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }

            int code = conn.getResponseCode();
            String sid = conn.getHeaderField("Mcp-Session-Id");
            if (sid != null && !sid.isEmpty() && sessionBox != null) {
                sessionBox[0] = sid;
            }

            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            if (is == null) throw new IllegalStateException("HTTP " + code);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append("\n");
                    if (sb.length() > 250_000) break;
                }
            }
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("HTTP " + code + ": " + sb.toString().trim());
            }

            String raw = sb.toString().trim();
            // 相容 Streamable HTTP 的 text/event-stream（SSE）格式：抓最後一段 data: {...}
            if (raw.contains("data:")) {
                String lastJson = null;
                for (String line : raw.split("\n")) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("data:")) {
                        String candidate = trimmed.substring(5).trim();
                        if (candidate.startsWith("{")) lastJson = candidate;
                    }
                }
                if (lastJson != null) return new JSONObject(lastJson);
            }
            if (raw.startsWith("{")) {
                return new JSONObject(raw);
            }
            return null;
        } finally {
            conn.disconnect();
        }
    }
}
