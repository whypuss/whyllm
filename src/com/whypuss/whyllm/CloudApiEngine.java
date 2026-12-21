package com.whypuss.whyllm;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenAI 通用相容 HTTP / HTTPS API 雲端大腦引擎
 * 支援 OpenAI / Magpie / Gemini / Claude 代理 / DeepSeek / OpenRouter / 矽基流動 / Sub2API / Ollama / vLLM：
 *   - 完整支援純 HTTP (http://) 與 HTTPS (https://)，自動補全區網 IP / host:port 的 http:// 前綴
 *   - 自動處理 301/302/303/307/308 轉址（含 http→https）
 *   - 瞬斷與閘道不穩自動退避重試（429/500/502/503/504/520/522/524、逾時、EOF/連線重置自動改用 Connection: close）
 *   - SSE 即時串流＋智慧 JSON 回應自動偵測（閘道忽略 stream=true 或中途斷線時自動無縫降級非串流）
 *   - 偵測 HTTP 200 內嵌 SSE {"error":...} 錯誤幀，避免靜默回傳空字串
 *   - 分離 content 與 reasoning_content，避免推理模型思考文字與最終回答混雜
 *   - 支援多模態看圖（image_url Base64 JPEG），遇純文字模型回 400/422 自動降級純文字重試
 *   - 支援按停止鍵 <50ms 立即斷開底層 HTTP 連線
 */
public class CloudApiEngine {

    private static final String PREFS = "whyllm_prefs";
    private static final String K_ENABLED = "cloud_api_enabled";
    private static final String K_BASE_URL = "cloud_api_base_url";
    private static final String K_API_KEY = "cloud_api_key";
    private static final String K_MODEL = "cloud_api_model";
    private static final String K_VISION = "cloud_api_vision";
    private static final String K_STREAM = "cloud_api_stream";

    private static final int MAX_TRANSIENT_RETRIES = 2;
    private static final int MAX_REDIRECTS = 3;
    private static final String USER_AGENT = "whyllm-android/8.4.0";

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
        public boolean streamEnabled;

        public Config(boolean enabled, String baseUrl, String apiKey, String model, boolean visionEnabled) {
            this(enabled, baseUrl, apiKey, model, visionEnabled, true);
        }

        public Config(boolean enabled, String baseUrl, String apiKey, String model, boolean visionEnabled, boolean streamEnabled) {
            this.enabled = enabled;
            this.baseUrl = baseUrl != null ? baseUrl.trim() : "";
            this.apiKey = apiKey != null ? apiKey.trim() : "";
            this.model = model != null ? model.trim() : "";
            this.visionEnabled = visionEnabled;
            this.streamEnabled = streamEnabled;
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
            sp.getBoolean(K_VISION, true),
            sp.getBoolean(K_STREAM, true)
        );
    }

    public static void saveConfig(Context ctx, Config cfg) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ENABLED, cfg.enabled)
            .putString(K_BASE_URL, cfg.baseUrl)
            .putString(K_API_KEY, cfg.apiKey)
            .putString(K_MODEL, cfg.model)
            .putBoolean(K_VISION, cfg.visionEnabled)
            .putBoolean(K_STREAM, cfg.streamEnabled)
            .apply();
    }

    public static String getLastError() {
        return lastError;
    }

    /** 上游以 content_filter／refusal／safety 結束時，即使已吐出部分文字也視為拒答而重試。 */
    public static boolean isContentFiltered() {
        String fr = lastFinishReason == null ? "" : lastFinishReason.trim();
        return "content_filter".equalsIgnoreCase(fr)
            || "refusal".equalsIgnoreCase(fr)
            || "safety".equalsIgnoreCase(fr);
    }

    public static String getLastUsageSummary() {
        return lastUsageSummary;
    }

    public static void cancelActive() {
        cancelFlag.set(true);
        HttpURLConnection c = activeConn;
        if (c != null) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    /** 自動補全缺少的協定前綴（區網 IP / localhost / host:port 預設補 http://，其餘域名補 https://）。 */
    public static String normalizeScheme(String rawBase) {
        String u = rawBase == null ? "" : rawBase.trim();
        if (u.isEmpty()) return "";
        if (u.startsWith("http://") || u.startsWith("https://")) return u;
        String low = u.toLowerCase(Locale.US);
        String hostPart = low.split("[/?#]", 2)[0];
        boolean isLocalLike = hostPart.startsWith("localhost")
            || hostPart.startsWith("127.")
            || hostPart.startsWith("10.")
            || hostPart.startsWith("192.168.")
            || hostPart.startsWith("0.0.0.0")
            || hostPart.matches("^172\\.(1[6-9]|2[0-9]|3[0-1])\\..*")
            || hostPart.endsWith(".local")
            || hostPart.matches("^[^/:]+\\.local:\\d+$")
            || hostPart.matches("^\\d+\\.\\d+\\.\\d+\\.\\d+(:\\d+)?$")
            || hostPart.matches("^[^/:]+:\\d+$");
        return (isLocalLike ? "http://" : "https://") + u;
    }

    /** 自動正規化使用者輸入的 Base URL（支援 http://、https://、保留 query 參數、帶或不帶 /v1 或 /chat/completions）。 */
    public static String resolveCompletionsUrl(String rawBase) {
        String u = normalizeScheme(rawBase);
        if (u.isEmpty()) return "";
        String query = "";
        int qIdx = u.indexOf('?');
        if (qIdx >= 0) {
            query = u.substring(qIdx);
            u = u.substring(0, qIdx);
        }
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.endsWith("/chat/completions")) return u + query;
        if (u.endsWith("/v1")
            || u.endsWith("/openai")
            || u.endsWith("/v1beta/openai")
            || u.endsWith("/compatible-mode/v1")
            || u.endsWith("/api/v1")) {
            return u + "/chat/completions" + query;
        }
        if (u.matches("https?://[^/]+")) {
            return u + "/v1/chat/completions" + query;
        }
        return u + "/chat/completions" + query;
    }

    public static String resolveModelsUrl(String rawBase) {
        String comp = resolveCompletionsUrl(rawBase);
        if (comp.isEmpty()) return "";
        String query = "";
        int qIdx = comp.indexOf('?');
        if (qIdx >= 0) {
            query = comp.substring(qIdx);
            comp = comp.substring(0, qIdx);
        }
        if (comp.endsWith("/chat/completions")) {
            return comp.substring(0, comp.length() - "/chat/completions".length()) + "/models" + query;
        }
        return comp + query;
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

    /** 測試 HTTP/HTTPS API 連線並嘗試拉取 /models 清單（相容 {"data":[...]} 與純陣列 [...]，最多 200 個模型）。 */
    public static List<String> testAndFetchModels(Config cfg) throws Exception {
        String modelsUrl = resolveModelsUrl(cfg.baseUrl);
        if (modelsUrl.isEmpty()) {
            throw new IllegalArgumentException("Base URL 不可為空");
        }
        HttpURLConnection conn = null;
        try {
            conn = openWithRedirects(modelsUrl, "GET", null, cfg.apiKey, 12000, 20000, false, true);
            int code = conn.getResponseCode();
            String body = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code == 404 || code == 405) {
                throw new IllegalStateException("端點未提供 /models（HTTP " + code + "），請直接手動填寫 Model ID 測試對話");
            }
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("HTTP " + code + "：" + trimErr(body));
            }
            List<String> out = new ArrayList<>();
            String trimmed = body.trim();
            JSONArray data = null;
            if (trimmed.startsWith("[")) {
                data = new JSONArray(trimmed);
            } else if (trimmed.startsWith("{")) {
                JSONObject root = new JSONObject(trimmed);
                if (root.has("error") && !root.isNull("error")) {
                    throw new IllegalStateException("遠端回傳錯誤：" + trimErr(root.opt("error").toString()));
                }
                data = root.optJSONArray("data");
                if (data == null) data = root.optJSONArray("models");
            }
            if (data != null) {
                for (int i = 0; i < data.length() && out.size() < 200; i++) {
                    Object raw = data.opt(i);
                    if (raw instanceof JSONObject) {
                        JSONObject item = (JSONObject) raw;
                        String id = item.optString("id", item.optString("name", "")).trim();
                        if (!id.isEmpty() && !out.contains(id)) out.add(id);
                    } else if (raw instanceof String) {
                        String id = ((String) raw).trim();
                        if (!id.isEmpty() && !out.contains(id)) out.add(id);
                    }
                }
            }
            return out;
        } catch (Throwable t) {
            throw new IllegalStateException(formatNetError(modelsUrl, t));
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    /** 原生 OpenAI tools Function Calling 單輪結構化回覆結果。 */
    public static class ChatTurnResult {
        public final String content;
        public final String reasoning;
        public final JSONArray toolCalls;
        public final String finishReason;
        public final boolean toolsUnsupported;

        public ChatTurnResult(String content, String reasoning, JSONArray toolCalls, String finishReason, boolean toolsUnsupported) {
            this.content = content != null ? content : "";
            this.reasoning = reasoning != null ? reasoning : "";
            this.toolCalls = toolCalls;
            this.finishReason = finishReason != null ? finishReason : "";
            this.toolsUnsupported = toolsUnsupported;
        }

        public boolean hasToolCalls() {
            return toolCalls != null && toolCalls.length() > 0;
        }

        public boolean isEmpty() {
            return content.isEmpty() && !hasToolCalls();
        }

        public boolean isContentFiltered() {
            String fr = finishReason == null ? "" : finishReason.trim();
            return "content_filter".equalsIgnoreCase(fr)
                || "refusal".equalsIgnoreCase(fr)
                || "safety".equalsIgnoreCase(fr);
        }
    }

    /** 原生 OpenAI tools JSON Schema Function Calling（遇不支援 tools 的代理回 400/422 時自動標記 toolsUnsupported 讓呼叫端無縫降級 XML）。 */
    public static ChatTurnResult chatWithTools(
        Config cfg,
        JSONArray messages,
        JSONArray tools,
        int maxTokens,
        float temperature
    ) {
        cancelFlag.set(false);
        lastError = "";
        lastUsageSummary = "";
        if (cfg == null || !cfg.isReady()) {
            lastError = "雲端 API 尚未設定完成（請填入 Base URL 與模型名稱）";
            return new ChatTurnResult("", "", null, "", false);
        }

        ChatTurnResult res = callToolsWithRetries(cfg, messages, tools, maxTokens, temperature);
        if (res.isEmpty() && !cancelFlag.get() && !res.toolsUnsupported
            && (lastError.contains("HTTP 400") || lastError.contains("HTTP 422"))
            && containsImagePart(messages)) {
            JSONArray stripped = stripImageParts(messages);
            lastError = "";
            res = callToolsWithRetries(cfg, stripped, tools, maxTokens, temperature);
        }
        return res;
    }

    private static ChatTurnResult callToolsWithRetries(
        Config cfg,
        JSONArray messages,
        JSONArray tools,
        int maxTokens,
        float temperature
    ) {
        ChatTurnResult out = new ChatTurnResult("", "", null, "", false);
        for (int attempt = 0; attempt <= MAX_TRANSIENT_RETRIES && !cancelFlag.get(); attempt++) {
            boolean forceClose = (attempt > 0);
            long t0 = System.nanoTime();
            HttpURLConnection conn = null;
            String endpoint = resolveCompletionsUrl(cfg.baseUrl);
            boolean retryable = false;
            long retryAfterMs = 0L;
            try {
                JSONObject payload = new JSONObject();
                payload.put("model", cfg.model);
                payload.put("messages", messages);
                payload.put("temperature", Math.max(0f, Math.min(2f, temperature)));
                if (maxTokens > 0) payload.put("max_tokens", maxTokens);
                payload.put("stream", false);
                if (tools != null && tools.length() > 0) {
                    payload.put("tools", tools);
                    payload.put("tool_choice", "auto");
                }

                byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                conn = openWithRedirects(endpoint, "POST", bytes, cfg.apiKey, 20000, 120000, false, forceClose);
                activeConn = conn;
                if (cancelFlag.get()) return new ChatTurnResult("", "", null, "", false);

                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    String errBody = readAll(conn.getErrorStream());
                    lastError = "HTTP " + code + "：" + trimErr(errBody);
                    String lowErr = errBody.toLowerCase(Locale.US);
                    if ((code == 400 || code == 422 || code == 501)
                        && (lowErr.contains("tool") || lowErr.contains("function")
                            || lowErr.contains("unknown") || lowErr.contains("unrecognized")
                            || lowErr.contains("unsupported") || lowErr.contains("extra_forbidden"))) {
                        return new ChatTurnResult("", "", null, "", true);
                    }
                    retryable = isRetryableHttpCode(code);
                    retryAfterMs = parseRetryAfterMs(conn.getHeaderField("Retry-After"));
                } else {
                    String body = readAll(conn.getInputStream());
                    out = parseToolsResponseJson(body, t0);
                    if (!out.isEmpty() || cancelFlag.get()) {
                        return out;
                    }
                    retryable = lastError.isEmpty();
                }
            } catch (Throwable t) {
                if (cancelFlag.get()) return new ChatTurnResult("", "", null, "", false);
                lastError = formatNetError(endpoint, t);
                retryable = (t instanceof SocketTimeoutException
                    || t instanceof EOFException
                    || t instanceof SocketException
                    || t instanceof ProtocolException);
            } finally {
                activeConn = null;
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
            if (!retryable || attempt == MAX_TRANSIENT_RETRIES || cancelFlag.get()) break;
            sleepCancelable(retryAfterMs > 0 ? retryAfterMs : (attempt == 0 ? 800L : 1800L));
            lastError = "";
        }
        return out;
    }

    private static ChatTurnResult parseToolsResponseJson(String body, long t0) {
        if (body == null || body.trim().isEmpty()) {
            lastError = "遠端回傳空白回應";
            return new ChatTurnResult("", "", null, "", false);
        }
        try {
            JSONObject root = new JSONObject(body.trim());
            if (root.has("error") && !root.isNull("error")) {
                String errTxt = root.opt("error").toString();
                lastError = "遠端錯誤：" + trimErr(errTxt);
                String low = errTxt.toLowerCase(Locale.US);
                boolean unsup = low.contains("tool") || low.contains("function");
                return new ChatTurnResult("", "", null, "", unsup);
            }
            JSONArray choices = root.optJSONArray("choices");
            String content = "";
            String reasoning = "";
            JSONArray toolCalls = null;
            String finishReason = "";
            if (choices != null && choices.length() > 0) {
                JSONObject c0 = choices.optJSONObject(0);
                if (c0 != null) {
                    finishReason = c0.optString("finish_reason", "");
                    JSONObject msg = c0.optJSONObject("message");
                    if (msg != null) {
                        String rawContent = msg.optString("content", "");
                        if (rawContent != null && !"null".equals(rawContent)) content = rawContent;
                        String rc = msg.optString("reasoning_content", "");
                        if (rc.isEmpty() || "null".equals(rc)) rc = msg.optString("reasoning", "");
                        if (rc != null && !"null".equals(rc)) reasoning = rc;
                        JSONArray tc = msg.optJSONArray("tool_calls");
                        if (tc != null && tc.length() > 0) {
                            toolCalls = tc;
                        }
                    }
                }
            }
            JSONObject usage = root.optJSONObject("usage");
            double sec = (System.nanoTime() - t0) / 1e9;
            if (usage != null) {
                int pt = usage.optInt("prompt_tokens", 0);
                int ct = usage.optInt("completion_tokens", 0);
                lastUsageSummary = String.format(Locale.US, "☁️ %.1fs · %d→%d tok", sec, pt, ct);
            } else {
                lastUsageSummary = String.format(Locale.US, "☁️ %.1fs", sec);
            }
            return new ChatTurnResult(content, reasoning, toolCalls, finishReason, false);
        } catch (Throwable e) {
            lastError = "JSON 解析失敗：" + trimErr(body);
            return new ChatTurnResult("", "", null, "", false);
        }
    }

    /** 多輪聊天／推理呼叫（支援 HTTP/HTTPS、瞬斷重試、SSE/JSON 自動辨識與降級、純文字降級）。 */
    public static String chat(
        Config cfg,
        JSONArray messages,
        int maxTokens,
        float temperature,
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

        boolean wantStream = stream && cfg.streamEnabled;
        String res = callWithRetries(cfg, messages, maxTokens, temperature, wantStream, cb);

        // 若帶圖片遇到純文字模型回 400 / 422（不支援 image_url），自動剝離圖片重試純文字一次
        if (res.isEmpty() && !cancelFlag.get()
            && (lastError.contains("HTTP 400") || lastError.contains("HTTP 422"))
            && containsImagePart(messages)) {
            JSONArray stripped = stripImageParts(messages);
            lastError = "";
            res = callWithRetries(cfg, stripped, maxTokens, temperature, wantStream, cb);
        }

        // 若 SSE 串流完全沒拿到任何字就失敗，自動降級非串流 HTTP JSON 重試一次（解決代理/Magpie SSE 不穩）
        if (res.isEmpty() && wantStream && !cancelFlag.get() && !isAuthOrBadRequest(lastError)) {
            String streamErr = lastError;
            lastError = "";
            res = executeChatRequest(cfg, messages, maxTokens, temperature, false, true, cb);
            if (res.isEmpty() && lastError.isEmpty()) {
                lastError = streamErr;
            }
        }

        // 若因 max_tokens 長度上限中斷（finish_reason=length），自動在獨立副本無縫續寫（最多 2 次）
        if (!res.isEmpty() && !cancelFlag.get() && "length".equals(lastFinishReason)) {
            StringBuilder combined = new StringBuilder(res);
            JSONArray working;
            try { working = new JSONArray(messages.toString()); } catch (Throwable ignored) { working = null; }
            for (int cont = 0; cont < 2 && working != null && !cancelFlag.get() && "length".equals(lastFinishReason); cont++) {
                try {
                    JSONObject aMsg = new JSONObject();
                    aMsg.put("role", "assistant");
                    aMsg.put("content", combined.length() > 6000 ? combined.substring(combined.length() - 6000) : combined.toString());
                    working.put(aMsg);
                    JSONObject uMsg = new JSONObject();
                    uMsg.put("role", "user");
                    uMsg.put("content", "你剛才的回覆因長度上限被截斷，請直接從中斷處無縫接續寫完，不要重複前面的內容。");
                    working.put(uMsg);
                } catch (Throwable ignored) { break; }
                final String prefix = combined.toString();
                Qwen3NativeEngine.StreamCallback contCb = (cb == null) ? null : (partial -> {
                    if (partial != null && !partial.isEmpty()) cb.onUpdate(prefix + partial);
                });
                String nextChunk = callWithRetries(cfg, working, maxTokens, temperature, wantStream, contCb);
                if (nextChunk.isEmpty()) break;
                combined.append(nextChunk);
            }
            if (cb != null) cb.onUpdate(combined.toString());
            return combined.toString();
        }
        return res;
    }

    private static boolean isAuthOrBadRequest(String err) {
        if (err == null) return false;
        return err.contains("HTTP 400")
            || err.contains("HTTP 401")
            || err.contains("HTTP 403")
            || err.contains("HTTP 404")
            || err.contains("HTTP 422");
    }

    private static String callWithRetries(
        Config cfg,
        JSONArray messages,
        int maxTokens,
        float temperature,
        boolean stream,
        Qwen3NativeEngine.StreamCallback cb
    ) {
        String res = "";
        for (int attempt = 0; attempt <= MAX_TRANSIENT_RETRIES && !cancelFlag.get(); attempt++) {
            boolean forceClose = (attempt > 0);
            AttemptOutcome out = executeChatAttempt(cfg, messages, maxTokens, temperature, stream, forceClose, cb);
            res = out.text;
            if (!res.isEmpty() || cancelFlag.get() || !out.retryable || attempt == MAX_TRANSIENT_RETRIES) {
                break;
            }
            long waitMs = out.retryAfterMs > 0 ? out.retryAfterMs : (attempt == 0 ? 800L : 1800L);
            sleepCancelable(waitMs);
            lastError = "";
        }
        return res;
    }

    private static String executeChatRequest(
        Config cfg,
        JSONArray messages,
        int maxTokens,
        float temperature,
        boolean stream,
        boolean forceClose,
        Qwen3NativeEngine.StreamCallback cb
    ) {
        return executeChatAttempt(cfg, messages, maxTokens, temperature, stream, forceClose, cb).text;
    }

    private static class AttemptOutcome {
        final String text;
        final boolean retryable;
        final long retryAfterMs;

        AttemptOutcome(String text, boolean retryable, long retryAfterMs) {
            this.text = text != null ? text : "";
            this.retryable = retryable;
            this.retryAfterMs = retryAfterMs;
        }
    }

    private static AttemptOutcome executeChatAttempt(
        Config cfg,
        JSONArray messages,
        int maxTokens,
        float temperature,
        boolean stream,
        boolean forceClose,
        Qwen3NativeEngine.StreamCallback cb
    ) {
        long t0 = System.nanoTime();
        HttpURLConnection conn = null;
        String endpoint = resolveCompletionsUrl(cfg.baseUrl);
        boolean emittedAny = false;
        try {
            JSONObject payload = new JSONObject();
            payload.put("model", cfg.model);
            payload.put("messages", messages);
            payload.put("temperature", Math.max(0f, Math.min(2f, temperature)));
            if (maxTokens > 0) {
                payload.put("max_tokens", maxTokens);
            }
            payload.put("stream", stream);

            byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            conn = openWithRedirects(endpoint, "POST", bytes, cfg.apiKey, 20000, 120000, stream, forceClose);
            activeConn = conn;

            if (cancelFlag.get()) return new AttemptOutcome("", false, 0L);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String errBody = readAll(conn.getErrorStream());
                long raMs = parseRetryAfterMs(conn.getHeaderField("Retry-After"));
                lastError = "HTTP " + code + "：" + trimErr(errBody);
                boolean retryable = isRetryableHttpCode(code);
                return new AttemptOutcome("", retryable, raMs);
            }

            String contentType = conn.getContentType();
            boolean looksJson = contentType != null && contentType.toLowerCase(Locale.US).contains("application/json");

            if (stream && !looksJson) {
                StringBuilder contentAcc = new StringBuilder();
                StringBuilder reasoningAcc = new StringBuilder();
                StringBuilder rawFallback = new StringBuilder();
                boolean sawSseMarker = false;
                long lastUiMs = 0L;

                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (cancelFlag.get()) break;
                        String tr = line.trim();
                        if (tr.isEmpty()) continue;

                        if (tr.startsWith("data:")) {
                            sawSseMarker = true;
                            String data = tr.substring(5).trim();
                            if (data.isEmpty() || "[DONE]".equals(data)) break;
                            try {
                                JSONObject obj = new JSONObject(data);
                                if (obj.has("error") && !obj.isNull("error")) {
                                    lastError = "遠端串流錯誤：" + trimErr(obj.opt("error").toString());
                                    if (contentAcc.length() == 0 && reasoningAcc.length() == 0) {
                                        return new AttemptOutcome("", true, 0L);
                                    }
                                    break;
                                }
                                JSONArray choices = obj.optJSONArray("choices");
                                if (choices != null && choices.length() > 0) {
                                    JSONObject c0 = choices.optJSONObject(0);
                                    if (c0 != null) {
                                        String fr = c0.optString("finish_reason", "");
                                        if (!fr.isEmpty() && !"null".equals(fr)) lastFinishReason = fr;
                                    }
                                    JSONObject delta = c0 != null ? c0.optJSONObject("delta") : null;
                                    if (delta != null) {
                                        String piece = delta.optString("content", "");
                                        if (!piece.isEmpty() && !"null".equals(piece)) {
                                            contentAcc.append(piece);
                                            emittedAny = true;
                                            long now = System.currentTimeMillis();
                                            if (cb != null && (now - lastUiMs >= 65 || contentAcc.length() <= 8)) {
                                                lastUiMs = now;
                                                cb.onUpdate(contentAcc.toString());
                                            }
                                        }
                                        String rc = delta.optString("reasoning_content", "");
                                        if (rc.isEmpty() || "null".equals(rc)) rc = delta.optString("reasoning", "");
                                        if (!rc.isEmpty() && !"null".equals(rc)) {
                                            reasoningAcc.append(rc);
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {}
                        } else if (tr.startsWith("event:") || tr.startsWith(":") || tr.startsWith("id:") || tr.startsWith("retry:")) {
                            sawSseMarker = true;
                        } else if (!sawSseMarker) {
                            // 某些 HTTP 代理忽略 stream=true 直接回傳純 JSON，收集後統一解析
                            if (rawFallback.length() > 0) rawFallback.append("\n");
                            rawFallback.append(line);
                            if (rawFallback.length() > 250_000) break;
                        }
                    }
                }

                if (!sawSseMarker && rawFallback.length() > 0) {
                    String parsed = parseNonStreamJson(rawFallback.toString(), t0);
                    if (cb != null && !parsed.isEmpty()) cb.onUpdate(parsed);
                    return new AttemptOutcome(parsed, parsed.isEmpty() && !cancelFlag.get(), 0L);
                }

                String finalOut = contentAcc.length() > 0 ? contentAcc.toString() : reasoningAcc.toString();
                if (cb != null && !finalOut.isEmpty()) {
                    cb.onUpdate(finalOut);
                }
                double sec = (System.nanoTime() - t0) / 1e9;
                lastUsageSummary = String.format(Locale.US, "☁️ %.1fs", sec);
                if (finalOut.isEmpty() && !cancelFlag.get()) {
                    lastError = "串流連線已結束但未收到任何文字（可能遭閘道中斷或模型無回應）";
                    return new AttemptOutcome("", true, 0L);
                }
                return new AttemptOutcome(finalOut, false, 0L);
            } else {
                String body = readAll(conn.getInputStream());
                String content = parseNonStreamJson(body, t0);
                if (cb != null && !content.isEmpty()) cb.onUpdate(content);
                if (content.isEmpty() && !cancelFlag.get() && lastError.isEmpty()) {
                    lastError = "遠端回傳空內容：" + trimErr(body);
                    return new AttemptOutcome("", true, 0L);
                }
                return new AttemptOutcome(content, false, 0L);
            }
        } catch (Throwable t) {
            if (cancelFlag.get()) return new AttemptOutcome("", false, 0L);
            lastError = formatNetError(endpoint, t);
            boolean retryable = !emittedAny && (
                t instanceof SocketTimeoutException
                    || t instanceof EOFException
                    || t instanceof SocketException
                    || t instanceof ProtocolException
            );
            return new AttemptOutcome("", retryable, 0L);
        } finally {
            activeConn = null;
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String parseNonStreamJson(String body, long t0) {
        if (body == null || body.trim().isEmpty()) {
            lastError = "遠端回傳空白回應";
            return "";
        }
        try {
            JSONObject root = new JSONObject(body.trim());
            if (root.has("error") && !root.isNull("error")) {
                lastError = "遠端錯誤：" + trimErr(root.opt("error").toString());
                return "";
            }
            JSONArray choices = root.optJSONArray("choices");
            String content = "";
            if (choices != null && choices.length() > 0) {
                JSONObject c0 = choices.optJSONObject(0);
                if (c0 != null) {
                    String fr = c0.optString("finish_reason", "");
                    if (!fr.isEmpty() && !"null".equals(fr)) lastFinishReason = fr;
                }
                JSONObject msg = c0 != null ? c0.optJSONObject("message") : null;
                if (msg != null) {
                    content = msg.optString("content", "");
                    if (content == null || content.isEmpty() || "null".equals(content)) {
                        String rc = msg.optString("reasoning_content", "");
                        if (rc.isEmpty() || "null".equals(rc)) rc = msg.optString("reasoning", "");
                        if (!rc.isEmpty() && !"null".equals(rc)) content = rc;
                    }
                } else if (c0 != null) {
                    content = c0.optString("text", "");
                }
            }
            JSONObject usage = root.optJSONObject("usage");
            double sec = (System.nanoTime() - t0) / 1e9;
            if (usage != null) {
                int pt = usage.optInt("prompt_tokens", 0);
                int ct = usage.optInt("completion_tokens", 0);
                lastUsageSummary = String.format(Locale.US, "☁️ %.1fs · %d→%d tok", sec, pt, ct);
            } else {
                lastUsageSummary = String.format(Locale.US, "☁️ %.1fs", sec);
            }
            return content != null && !"null".equals(content) ? content : "";
        } catch (Throwable e) {
            lastError = "JSON 解析失敗：" + trimErr(body);
            return "";
        }
    }

    /** 支援 HTTP/HTTPS 轉址（含 307/308 保留 POST body 與 http→https 升級），並視情況強制 Connection: close 避開 Android 舊連線池問題。 */
    private static HttpURLConnection openWithRedirects(
        String initialUrl,
        String method,
        byte[] bodyBytes,
        String apiKey,
        int connTimeout,
        int readTimeout,
        boolean isStream,
        boolean forceClose
    ) throws Exception {
        String curUrl = initialUrl;
        String curMethod = method;
        byte[] curBody = bodyBytes;
        String originHost = new URL(initialUrl).getHost();

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URL urlObj = new URL(curUrl);
            HttpURLConnection conn = (HttpURLConnection) urlObj.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestMethod(curMethod);
            conn.setConnectTimeout(connTimeout);
            conn.setReadTimeout(readTimeout);
            conn.setRequestProperty("Accept", isStream ? "text/event-stream, application/json" : "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            if (isStream) {
                conn.setRequestProperty("Accept-Encoding", "identity");
            }
            if (forceClose) {
                conn.setRequestProperty("Connection", "close");
            }
            if (apiKey != null && !apiKey.isEmpty() && urlObj.getHost().equalsIgnoreCase(originHost)) {
                conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            }
            if ("POST".equals(curMethod) && curBody != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(curBody.length);
                activeConn = conn;
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(curBody);
                    os.flush();
                }
            } else {
                activeConn = conn;
            }

            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.trim().isEmpty() || hop == MAX_REDIRECTS) {
                    throw new ProtocolException("HTTP " + code + " 轉址無效或超過上限");
                }
                curUrl = new URL(urlObj, loc.trim()).toString();
                if (code == 301 || code == 302 || code == 303) {
                    curMethod = "GET";
                    curBody = null;
                }
                continue;
            }
            return conn;
        }
        throw new ProtocolException("轉址次數過多");
    }

    private static boolean isRetryableHttpCode(int code) {
        return code == 429 || code == 500 || code == 502 || code == 503 || code == 504
            || code == 520 || code == 522 || code == 524;
    }

    private static long parseRetryAfterMs(String header) {
        if (header == null || header.trim().isEmpty()) return 0L;
        try {
            long sec = Long.parseLong(header.trim());
            return Math.min(5000L, Math.max(300L, sec * 1000L));
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static void sleepCancelable(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (!cancelFlag.get() && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(Math.min(100L, Math.max(10L, end - System.currentTimeMillis())));
            } catch (InterruptedException ignored) {
                break;
            }
        }
    }

    private static String formatNetError(String url, Throwable t) {
        String msg = t != null && t.getMessage() != null ? t.getMessage() : String.valueOf(t);
        String low = msg.toLowerCase(Locale.US);
        if (low.contains("cleartext")) {
            return "明文 HTTP 被系統阻擋（" + url + "）：請確認已更新至 v8.2.4+";
        }
        if (low.contains("econnrefused") || low.contains("connection refused")) {
            return "連線被拒（" + url + "）：請確認服務已啟動、埠號正確且手機與電腦同區網";
        }
        if (low.contains("unable to resolve host")) {
            return "無法解析網址（" + url + "）：請檢查網址拼寫與網路";
        }
        if (t instanceof SocketTimeoutException) {
            return "連線或回應逾時（" + url + "）：建議可切換非串流模式或稍後重試";
        }
        return "連線失敗（" + url + "）：" + msg;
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
                if (sb.length() > 250_000) break;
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
