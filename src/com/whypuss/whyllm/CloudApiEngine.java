package com.whypuss.whyllm;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenAI 通用相容 API 雲端大腦引擎（支援 OpenAI / Gemini / Claude 代理 / DeepSeek / OpenRouter / 矽基流動 / Sub2API / Ollama）：
 *   - 支援真實多輪 messages 上下文
 *   - 支援 SSE 即時串流回覆（stream=true）
 *   - 支援多模態看圖（OpenAI image_url Base64 JPEG），遇純文字模型自動無縫降級純文字不崩潰
 *   - 支援按停止鍵 <50ms 立即斷開底層 HTTP 連線
 *   - 支援一鍵測試連線並拉取遠端 /v1/models 可用模型清單
 */
public class CloudApiEngine {

    private static final String PREFS = "whyllm_prefs";
    private static final String K_ENABLED = "cloud_api_enabled";
    private static final String K_BASE_URL = "cloud_api_base_url";
    private static final String K_API_KEY = "cloud_api_key";
    private static final String K_MODEL = "cloud_api_model";
    private static final String K_VISION = "cloud_api_vision";

    private static final AtomicBoolean cancelFlag = new AtomicBoolean(false);
    private static volatile HttpURLConnection activeConn = null;
    private static volatile String lastError = "";
    private static volatile String lastUsageSummary = "";
    private static volatile String lastFinishReason = "";

    public static class Config {
        public boolean enabled;
        public String baseUrl;
        public String apiKey;
        public String model;
        public boolean visionEnabled;

        public Config(boolean enabled, String baseUrl, String apiKey, String model, boolean visionEnabled) {
            this.enabled = enabled;
            this.baseUrl = baseUrl != null ? baseUrl.trim() : "";
            this.apiKey = apiKey != null ? apiKey.trim() : "";
            this.model = model != null ? model.trim() : "";
            this.visionEnabled = visionEnabled;
        }

        public boolean isReady() {
            return enabled && !baseUrl.isEmpty() && !model.isEmpty();
        }
    }

    public static Config loadConfig(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return new Config(
            sp.getBoolean(K_ENABLED, false),
            sp.getString(K_BASE_URL, "https://api.openai.com/v1"),
            sp.getString(K_API_KEY, ""),
            sp.getString(K_MODEL, "gpt-4o-mini"),
            sp.getBoolean(K_VISION, true)
        );
    }

    public static void saveConfig(Context ctx, Config cfg) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ENABLED, cfg.enabled)
            .putString(K_BASE_URL, cfg.baseUrl)
            .putString(K_API_KEY, cfg.apiKey)
            .putString(K_MODEL, cfg.model)
            .putBoolean(K_VISION, cfg.visionEnabled)
            .apply();
    }

    public static String getLastError() {
        return lastError;
    }

    public static String getLastUsageSummary() {
        return lastUsageSummary;
    }

    public static String getLastFinishReason() {
        return lastFinishReason;
    }

    public static void cancelActive() {
        cancelFlag.set(true);
        HttpURLConnection c = activeConn;
        if (c != null) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    /** 自動正規化使用者輸入的 Base URL（無論是否帶 /v1 或 /chat/completions 都能正確拼接）。 */
    public static String resolveCompletionsUrl(String rawBase) {
        String u = rawBase == null ? "" : rawBase.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.endsWith("/chat/completions")) return u;
        if (u.endsWith("/v1") || u.endsWith("/openai") || u.endsWith("/v1beta/openai") || u.endsWith("/compatible-mode/v1")) {
            return u + "/chat/completions";
        }
        if (u.matches("https?://[^/]+")) {
            return u + "/v1/chat/completions";
        }
        return u + "/chat/completions";
    }

    public static String resolveModelsUrl(String rawBase) {
        String comp = resolveCompletionsUrl(rawBase);
        if (comp.endsWith("/chat/completions")) {
            return comp.substring(0, comp.length() - "/chat/completions".length()) + "/models";
        }
        return comp;
    }

    /** 將純記憶體 RGB ScreenFrame 轉成高壓縮比 Base64 JPEG（約 20~45KB，上傳僅需 ~0.1 秒）。 */
    public static String encodeFrameToJpegDataUrl(WhyLLMAccessibilityService.ScreenFrame frame) {
        if (frame == null || frame.rgb == null || frame.width <= 0 || frame.height <= 0) return null;
        try {
            int n = frame.width * frame.height;
            int[] px = new int[n];
            for (int i = 0; i < n && (i * 3 + 2) < frame.rgb.length; i++) {
                int r = frame.rgb[i * 3] & 0xFF;
                int g = frame.rgb[i * 3 + 1] & 0xFF;
                int b = frame.rgb[i * 3 + 2] & 0xFF;
                px[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
            Bitmap bmp = Bitmap.createBitmap(px, frame.width, frame.height, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 72, baos);
            bmp.recycle();
            String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            return "data:image/jpeg;base64," + b64;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 建構使用者訊息 JSON（自動相容純文字與 OpenAI 多模態 image_url 陣列）。 */
    public static JSONObject makeUserMessage(String text, WhyLLMAccessibilityService.ScreenFrame frame, boolean allowVision) throws Exception {
        JSONObject msg = new JSONObject();
        msg.put("role", "user");
        String imgDataUrl = allowVision ? encodeFrameToJpegDataUrl(frame) : null;
        if (imgDataUrl != null) {
            JSONArray parts = new JSONArray();
            JSONObject tp = new JSONObject();
            tp.put("type", "text");
            tp.put("text", text != null ? text : "");
            parts.put(tp);

            JSONObject ip = new JSONObject();
            ip.put("type", "image_url");
            JSONObject urlObj = new JSONObject();
            urlObj.put("url", imgDataUrl);
            urlObj.put("detail", "low");
            ip.put("image_url", urlObj);
            parts.put(ip);

            msg.put("content", parts);
        } else {
            msg.put("content", text != null ? text : "");
        }
        return msg;
    }

    /** 測試 API 連線並嘗試拉取 /models 清單（最多回傳前 40 個模型 ID）。 */
    public static List<String> testAndFetchModels(Config cfg) throws Exception {
        String modelsUrl = resolveModelsUrl(cfg.baseUrl);
        HttpURLConnection conn = openPostOrGet(modelsUrl, "GET", cfg.apiKey, 12000, 15000);
        try {
            int code = conn.getResponseCode();
            String body = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("HTTP " + code + "：" + trimErr(body));
            }
            List<String> out = new ArrayList<>();
            JSONObject root = new JSONObject(body);
            JSONArray data = root.optJSONArray("data");
            if (data != null) {
                for (int i = 0; i < data.length() && out.size() < 40; i++) {
                    JSONObject item = data.optJSONObject(i);
                    if (item != null) {
                        String id = item.optString("id", "").trim();
                        if (!id.isEmpty()) out.add(id);
                    }
                }
            }
            return out;
        } finally {
            conn.disconnect();
        }
    }

    /** 多輪聊天／推理呼叫（支援 SSE 串流與自動純文字降級）。 */
    public static String chat(
        Config cfg,
        JSONArray messages,
        int maxTokens,
        float temperature,
        boolean stream,
        Qwen3NativeEngine.StreamCallback cb
    ) {
        return chatWithOptions(cfg, messages, maxTokens, temperature, -1f, 90000, 0, stream, cb);
    }

    /** 進階多輪呼叫：支援 Harness 注入的 top_p、讀取超時、與 finish_reason=length 截斷自動續寫（不改寫傳入的 messages）。 */
    public static String chatWithOptions(
        Config cfg,
        JSONArray messages,
        int maxTokens,
        float temperature,
        float topP,
        int readTimeoutMs,
        int maxAutoContinuations,
        boolean stream,
        Qwen3NativeEngine.StreamCallback cb
    ) {
        cancelFlag.set(false);
        lastError = "";
        lastUsageSummary = "";
        lastFinishReason = "";
        if (cfg == null || !cfg.isReady()) {
            lastError = "雲端 API 尚未設定完成（請填入 Base URL 與模型名稱）";
            return "";
        }

        String res = executeChatRequest(cfg, messages, maxTokens, temperature, topP, readTimeoutMs, stream, cb);
        // 若帶圖片時遇到純文字模型回 400（不支援 image_url），自動剝離圖片重試純文字一次！
        if (res.isEmpty() && !cancelFlag.get() && lastError.contains("HTTP 400") && containsImagePart(messages)) {
            JSONArray stripped = stripImageParts(messages);
            lastError = "";
            res = executeChatRequest(cfg, stripped, maxTokens, temperature, topP, readTimeoutMs, stream, cb);
        }

        // 長輸出因 max_tokens / length 截斷時，自動在獨立副本中無縫續寫（絕不改寫原始歷史）
        int contLimit = Math.max(0, Math.min(5, maxAutoContinuations));
        if (contLimit > 0 && !res.isEmpty() && !cancelFlag.get() && "length".equals(lastFinishReason)) {
            StringBuilder combined = new StringBuilder(res);
            JSONArray working = cloneMessages(messages);
            for (int c = 0; c < contLimit && !cancelFlag.get() && "length".equals(lastFinishReason); c++) {
                try {
                    JSONObject asst = new JSONObject();
                    asst.put("role", "assistant");
                    asst.put("content", combined.length() > 8000 ? combined.substring(combined.length() - 8000) : combined.toString());
                    working.put(asst);
                    JSONObject contUser = new JSONObject();
                    contUser.put("role", "user");
                    contUser.put("content", "你剛才的輸出因長度上限而中斷，請直接從中斷處繼續輸出，不要重複前面已經寫過的內容。");
                    working.put(contUser);
                } catch (Throwable ignored) {
                    break;
                }
                final String prefix = combined.toString();
                Qwen3NativeEngine.StreamCallback contCb = (cb == null) ? null : (partial -> {
                    if (partial != null && !partial.isEmpty()) {
                        cb.onUpdate(prefix + partial);
                    }
                });
                String nextChunk = executeChatRequest(cfg, working, maxTokens, temperature, topP, readTimeoutMs, stream, contCb);
                if (nextChunk.isEmpty()) break;
                combined.append(nextChunk);
            }
            if (cb != null) cb.onUpdate(combined.toString());
            return combined.toString();
        }
        return res;
    }

    private static JSONArray cloneMessages(JSONArray src) {
        try {
            return new JSONArray(src.toString());
        } catch (Throwable ignored) {
            return new JSONArray();
        }
    }

    private static String executeChatRequest(
        Config cfg,
        JSONArray messages,
        int maxTokens,
        float temperature,
        float topP,
        int readTimeoutMs,
        boolean stream,
        Qwen3NativeEngine.StreamCallback cb
    ) {
        long t0 = System.nanoTime();
        HttpURLConnection conn = null;
        lastFinishReason = "";
        try {
            String endpoint = resolveCompletionsUrl(cfg.baseUrl);
            JSONObject payload = new JSONObject();
            payload.put("model", cfg.model);
            payload.put("messages", messages);
            payload.put("temperature", Math.max(0f, Math.min(2f, temperature)));
            if (topP > 0f && topP <= 1f) {
                payload.put("top_p", topP);
            }
            if (maxTokens > 0) {
                payload.put("max_tokens", maxTokens);
            }
            payload.put("stream", stream);

            int rt = Math.max(20000, Math.min(300000, readTimeoutMs));
            conn = openPostOrGet(endpoint, "POST", cfg.apiKey, 20000, rt);
            activeConn = conn;
            byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }

            if (cancelFlag.get()) return "";
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String errBody = readAll(conn.getErrorStream());
                lastError = "HTTP " + code + "：" + trimErr(errBody);
                return "";
            }

            if (stream) {
                StringBuilder acc = new StringBuilder();
                long lastUiMs = 0L;
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (cancelFlag.get()) break;
                        String tr = line.trim();
                        if (!tr.startsWith("data:")) continue;
                        String data = tr.substring(5).trim();
                        if (data.isEmpty() || "[DONE]".equals(data)) break;
                        try {
                            JSONObject obj = new JSONObject(data);
                            JSONArray choices = obj.optJSONArray("choices");
                            if (choices != null && choices.length() > 0) {
                                JSONObject c0 = choices.optJSONObject(0);
                                if (c0 != null) {
                                    String fr = c0.optString("finish_reason", "");
                                    if (!fr.isEmpty() && !"null".equals(fr)) {
                                        lastFinishReason = fr;
                                    }
                                }
                                JSONObject delta = c0 != null ? c0.optJSONObject("delta") : null;
                                if (delta != null) {
                                    String piece = delta.optString("content", "");
                                    if (!piece.isEmpty() && !"null".equals(piece)) {
                                        acc.append(piece);
                                        long now = System.currentTimeMillis();
                                        if (cb != null && (now - lastUiMs >= 65 || acc.length() <= 8)) {
                                            lastUiMs = now;
                                            cb.onUpdate(acc.toString());
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                if (cb != null && acc.length() > 0) {
                    cb.onUpdate(acc.toString());
                }
                double sec = (System.nanoTime() - t0) / 1e9;
                lastUsageSummary = String.format("☁️ %.1fs", sec);
                return acc.toString();
            } else {
                String body = readAll(conn.getInputStream());
                JSONObject root = new JSONObject(body);
                JSONArray choices = root.optJSONArray("choices");
                String content = "";
                if (choices != null && choices.length() > 0) {
                    JSONObject c0 = choices.optJSONObject(0);
                    String fr = c0.optString("finish_reason", "");
                    if (!fr.isEmpty() && !"null".equals(fr)) {
                        lastFinishReason = fr;
                    }
                    JSONObject msg = c0.optJSONObject("message");
                    if (msg != null) {
                        content = msg.optString("content", "");
                    }
                }
                JSONObject usage = root.optJSONObject("usage");
                double sec = (System.nanoTime() - t0) / 1e9;
                if (usage != null) {
                    int pt = usage.optInt("prompt_tokens", 0);
                    int ct = usage.optInt("completion_tokens", 0);
                    lastUsageSummary = String.format("☁️ %.1fs · %d→%d tok", sec, pt, ct);
                } else {
                    lastUsageSummary = String.format("☁️ %.1fs", sec);
                }
                if (cb != null && !content.isEmpty()) cb.onUpdate(content);
                return content;
            }
        } catch (Throwable t) {
            if (!cancelFlag.get()) {
                lastError = "連線失敗：" + t.getMessage();
            }
            return "";
        } finally {
            activeConn = null;
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static HttpURLConnection openPostOrGet(String urlStr, String method, String apiKey, int connTimeout, int readTimeout) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(connTimeout);
        conn.setReadTimeout(readTimeout);
        conn.setRequestProperty("Accept", "application/json, text/event-stream");
        conn.setRequestProperty("User-Agent", "whyllm-android/8.0");
        if (apiKey != null && !apiKey.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        }
        if ("POST".equals(method)) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        }
        return conn;
    }

    private static boolean containsImagePart(JSONArray msgs) {
        if (msgs == null) return false;
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m != null && m.opt("content") instanceof JSONArray) return true;
        }
        return false;
    }

    private static JSONArray stripImageParts(JSONArray msgs) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            try {
                JSONObject copy = new JSONObject();
                copy.put("role", m.optString("role", "user"));
                Object c = m.opt("content");
                if (c instanceof JSONArray) {
                    JSONArray arr = (JSONArray) c;
                    StringBuilder sb = new StringBuilder();
                    for (int j = 0; j < arr.length(); j++) {
                        JSONObject p = arr.optJSONObject(j);
                        if (p != null && "text".equals(p.optString("type"))) {
                            if (sb.length() > 0) sb.append("\n");
                            sb.append(p.optString("text", ""));
                        }
                    }
                    copy.put("content", sb.toString());
                } else {
                    copy.put("content", c != null ? c.toString() : "");
                }
                out.put(copy);
            } catch (Throwable ignored) {}
        }
        return out;
    }

    private static String readAll(InputStream is) {
        if (is == null) return "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(line);
                if (sb.length() > 200_000) break;
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String trimErr(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 260 ? t.substring(0, 260) + "…" : t;
    }
}
