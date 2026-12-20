package com.whypuss.whyllm;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 自動上下文壓縮（Auto-Compaction）＋ 任務斷點持久化（Checkpoint Auto-Resume）：
 *   1. 在 ReAct 多輪工具迴圈中，當訊息數或估算 token 過高時，自動把舊輪工具輸出與歷史壓縮成結構化狀態摘要
 *      （保留 system prompt + 初始目標 + 最新完整工具配對，絕不破壞 OpenAI assistant(tool_calls)↔tool 成對規則）。
 *   2. 每一步自動持久化 active_task_checkpoint.json，若滿 30 步、中途斷網或 App 被系統回收，重開即可一鍵從斷點續跑。
 */
public class TaskCompactionManager {

    private static final String CHECKPOINT_FILE = "active_task_checkpoint.json";
    private static final long CHECKPOINT_TTL_MS = 24L * 60L * 60L * 1000L;

    public static class Checkpoint {
        public String taskId;
        public String userTask;
        public String modelName;
        public int lastStep;
        public String stateSummary;
        public List<String> completedSteps = new ArrayList<>();
        public String primaryPkg;
        public String status; // "running" | "interrupted" | "max_steps" | "stopped"
        public long updatedAtMs;

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("taskId", taskId != null ? taskId : "");
            o.put("userTask", userTask != null ? userTask : "");
            o.put("modelName", modelName != null ? modelName : "");
            o.put("lastStep", lastStep);
            o.put("stateSummary", stateSummary != null ? stateSummary : "");
            o.put("primaryPkg", primaryPkg != null ? primaryPkg : "");
            o.put("status", status != null ? status : "running");
            o.put("updatedAtMs", updatedAtMs);
            JSONArray arr = new JSONArray();
            for (String s : completedSteps) arr.put(s);
            o.put("completedSteps", arr);
            return o;
        }

        public static Checkpoint fromJson(JSONObject o) {
            if (o == null) return null;
            Checkpoint cp = new Checkpoint();
            cp.taskId = o.optString("taskId", "");
            cp.userTask = o.optString("userTask", "");
            cp.modelName = o.optString("modelName", "");
            cp.lastStep = o.optInt("lastStep", 0);
            cp.stateSummary = o.optString("stateSummary", "");
            cp.primaryPkg = o.optString("primaryPkg", "");
            cp.status = o.optString("status", "interrupted");
            cp.updatedAtMs = o.optLong("updatedAtMs", 0L);
            JSONArray arr = o.optJSONArray("completedSteps");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String s = arr.optString(i, "").trim();
                    if (!s.isEmpty()) cp.completedSteps.add(s);
                }
            }
            return cp.userTask.isEmpty() ? null : cp;
        }
    }

    // ==================== 斷點持久化 ====================

    public static synchronized void saveCheckpoint(
        Context ctx,
        String taskId,
        String userTask,
        String modelName,
        int lastStep,
        String stateSummary,
        List<String> completedSteps,
        String primaryPkg,
        String status
    ) {
        if (ctx == null || userTask == null || userTask.trim().isEmpty()) return;
        try {
            Checkpoint cp = new Checkpoint();
            cp.taskId = taskId;
            cp.userTask = userTask.trim();
            cp.modelName = modelName;
            cp.lastStep = lastStep;
            cp.stateSummary = stateSummary != null ? stateSummary : "";
            if (completedSteps != null) {
                int start = Math.max(0, completedSteps.size() - 25);
                for (int i = start; i < completedSteps.size(); i++) {
                    cp.completedSteps.add(completedSteps.get(i));
                }
            }
            cp.primaryPkg = primaryPkg != null ? primaryPkg : "";
            cp.status = status != null ? status : "running";
            cp.updatedAtMs = System.currentTimeMillis();

            File f = new File(ctx.getFilesDir(), CHECKPOINT_FILE);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(cp.toJson().toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    public static synchronized Checkpoint loadPendingCheckpoint(Context ctx) {
        if (ctx == null) return null;
        File f = new File(ctx.getFilesDir(), CHECKPOINT_FILE);
        if (!f.exists() || f.length() < 10) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 200_000)];
            int n = fis.read(buf);
            if (n <= 0) return null;
            Checkpoint cp = Checkpoint.fromJson(new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8)));
            if (cp == null) return null;
            if (System.currentTimeMillis() - cp.updatedAtMs > CHECKPOINT_TTL_MS) {
                clearCheckpoint(ctx);
                return null;
            }
            return cp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static synchronized void clearCheckpoint(Context ctx) {
        if (ctx == null) return;
        try {
            File f = new File(ctx.getFilesDir(), CHECKPOINT_FILE);
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {}
    }

    /** 組合給 Agent 續跑用的斷點恢復提示。 */
    public static String buildResumePrompt(Checkpoint cp) {
        if (cp == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("【斷點續跑恢復】你正在接續先前未完成的任務，請勿重複已經成功做過的步驟，直接從斷點繼續直到完成！\n");
        sb.append("• 原始任務：").append(cp.userTask).append("\n");
        sb.append("• 上次進度：已執行 ").append(cp.lastStep).append(" 步（中斷狀態：").append(cp.status).append("）\n");
        if (!cp.completedSteps.isEmpty()) {
            sb.append("• 已完成步驟紀錄：\n");
            for (String s : cp.completedSteps) {
                sb.append("  ").append(s).append("\n");
            }
        }
        if (!cp.stateSummary.isEmpty()) {
            sb.append("• 上次任務狀態摘要：\n").append(cp.stateSummary).append("\n");
        }
        sb.append("\n請先確認目前狀態（必要時 list_dir / observe_screen），再接著完成剩餘工作。");
        return sb.toString();
    }

    // ==================== 自動上下文壓縮（Auto-Compaction） ====================

    /** 粗估 messages 陣列的文字 token 數（中日韓約 1.5 字/tok，ASCII 約 4 字/tok，略過 base64 圖片）。 */
    public static int estimateMessagesTokens(JSONArray messages) {
        if (messages == null) return 0;
        int totalChars = 0;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            Object c = m.opt("content");
            if (c instanceof String) {
                totalChars += ((String) c).length();
            } else if (c instanceof JSONArray) {
                JSONArray parts = (JSONArray) c;
                for (int j = 0; j < parts.length(); j++) {
                    JSONObject p = parts.optJSONObject(j);
                    if (p != null && "text".equals(p.optString("type"))) {
                        totalChars += p.optString("text", "").length();
                    } else {
                        totalChars += 400; // 圖片佔位估算
                    }
                }
            }
            JSONArray tc = m.optJSONArray("tool_calls");
            if (tc != null) totalChars += tc.toString().length();
        }
        return Math.max(1, totalChars / 2);
    }

    /**
     * 安全壓縮 ReAct messages（回傳 null 表示尚未達到壓縮門檻）：
     *   - 觸發門檻：訊息數 >= 16 或估算 token >= 18,000
     *   - 嚴格保留 messages[0] (system)、messages[1] (初始任務)，以及尾端最近 6 則訊息
     *   - 確保切點不會把 assistant(tool_calls) 與後續 role="tool" 拆開（避免 OpenAI API 報 400！）
     */
    public static class CompactionResult {
        public final JSONArray compactedMessages;
        public final String summaryText;
        public final int beforeTokens;
        public final int afterTokens;

        public CompactionResult(JSONArray compactedMessages, String summaryText, int beforeTokens, int afterTokens) {
            this.compactedMessages = compactedMessages;
            this.summaryText = summaryText;
            this.beforeTokens = beforeTokens;
            this.afterTokens = afterTokens;
        }
    }

    public static CompactionResult compactReActMessagesIfNeeded(
        CloudApiEngine.Config cloudCfg,
        JSONArray messages,
        List<String> recipeSteps
    ) {
        if (messages == null || messages.length() < 12) return null;

        // 先修剪較舊的超大 tool 輸出（距離尾端 > 4 則且 > 1600 字）
        for (int i = 2; i < messages.length() - 4; i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            if ("tool".equals(m.optString("role"))) {
                String c = m.optString("content", "");
                if (c.length() > 1600) {
                    try {
                        m.put("content", c.substring(0, 900) + "\n…[已精簡舊工具輸出，原長 " + c.length() + " 字]…\n"
                            + c.substring(c.length() - 400));
                    } catch (Throwable ignored) {}
                }
            }
        }

        int estTok = estimateMessagesTokens(messages);
        if (messages.length() < 16 && estTok < 18000) {
            return null;
        }

        // 找安全保留尾端切點（保留最後約 6 則，絕不在 role="tool" 處切開！）
        int keepStart = Math.max(2, messages.length() - 6);
        while (keepStart < messages.length() - 1) {
            JSONObject m = messages.optJSONObject(keepStart);
            if (m != null && "tool".equals(m.optString("role"))) {
                keepStart++;
            } else {
                break;
            }
        }
        if (keepStart <= 3) return null;

        // 整理舊段文字供摘要
        StringBuilder oldDigest = new StringBuilder();
        for (int i = 2; i < keepStart; i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role", "");
            String txt = extractPlainText(m);
            if (txt.length() > 500) txt = txt.substring(0, 500) + "…";
            if (!txt.isEmpty()) {
                oldDigest.append("[").append(role).append("] ").append(txt).append("\n");
            }
            if (oldDigest.length() > 6000) break;
        }

        String summary = buildDeterministicSummary(recipeSteps, oldDigest.toString());
        // 若雲端 API 可用，用 1 次輕量呼叫做高保真語意壓縮（失敗則無縫使用確定性摘要）
        if (cloudCfg != null && cloudCfg.isReady()) {
            try {
                JSONArray sumMsgs = new JSONArray();
                JSONObject s0 = new JSONObject();
                s0.put("role", "system");
                s0.put("content", "你是任務上下文壓縮器。請將以下 Agent 執行歷史壓縮成精煉繁體中文狀態筆記（限 350 字內），必須保留：1) 已完成的關鍵步驟與產出檔案/URL；2) 遇過的報錯與已排除的坑；3) 尚未完成的剩餘事項。");
                sumMsgs.put(s0);
                JSONObject u0 = new JSONObject();
                u0.put("role", "user");
                u0.put("content", oldDigest.toString());
                sumMsgs.put(u0);
                String aiSum = CloudApiEngine.chat(cloudCfg, sumMsgs, 512, 0.1f, false, null).trim();
                if (!aiSum.isEmpty() && aiSum.length() >= 20) {
                    summary = aiSum;
                }
            } catch (Throwable ignored) {}
        }

        JSONArray next = new JSONArray();
        try {
            next.put(messages.get(0)); // system
            next.put(messages.get(1)); // initial user task
            JSONObject compNote = new JSONObject();
            compNote.put("role", "user");
            compNote.put("content", "【自動上下文壓縮摘要（已精簡前 " + (keepStart - 2) + " 則歷史紀錄）】\n" + summary);
            next.put(compNote);
            for (int i = keepStart; i < messages.length(); i++) {
                next.put(messages.get(i));
            }
        } catch (Throwable ignored) {
            return null;
        }

        int afterTok = estimateMessagesTokens(next);
        return new CompactionResult(next, summary, estTok, afterTok);
    }

    private static String extractPlainText(JSONObject m) {
        StringBuilder sb = new StringBuilder();
        Object c = m.opt("content");
        if (c instanceof String && !"null".equals(c)) {
            sb.append(((String) c).trim());
        } else if (c instanceof JSONArray) {
            JSONArray parts = (JSONArray) c;
            for (int j = 0; j < parts.length(); j++) {
                JSONObject p = parts.optJSONObject(j);
                if (p != null && "text".equals(p.optString("type"))) {
                    if (sb.length() > 0) sb.append(" ");
                    sb.append(p.optString("text", "").trim());
                }
            }
        }
        JSONArray tc = m.optJSONArray("tool_calls");
        if (tc != null && tc.length() > 0) {
            if (sb.length() > 0) sb.append(" ");
            for (int j = 0; j < tc.length(); j++) {
                JSONObject item = tc.optJSONObject(j);
                JSONObject fn = item != null ? item.optJSONObject("function") : null;
                if (fn != null) {
                    sb.append("call:").append(fn.optString("name", "")).append(" ");
                }
            }
        }
        return sb.toString().replaceAll("\\s+", " ").trim();
    }

    private static String buildDeterministicSummary(List<String> recipeSteps, String digest) {
        StringBuilder sb = new StringBuilder();
        if (recipeSteps != null && !recipeSteps.isEmpty()) {
            sb.append("已完成步驟：\n");
            int start = Math.max(0, recipeSteps.size() - 12);
            for (int i = start; i < recipeSteps.size(); i++) {
                sb.append("• ").append(recipeSteps.get(i)).append("\n");
            }
        }
        if (digest != null && !digest.isEmpty()) {
            String tail = digest.length() > 600 ? digest.substring(digest.length() - 600) : digest;
            sb.append("近期觀察摘錄：\n").append(tail.trim());
        }
        return sb.toString().trim();
    }
}
