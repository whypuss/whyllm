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
 * whyllm 四層 Agent 記憶與自寫技能系統（100% 本地離線、零寫死特定 App）：
 *
 *   Layer 1 · Working Memory（短期工作記憶 / 任務黑板，存在記憶體）
 *     - 滑動視窗保留最近 4 步軌跡、失敗無效動作黑名單、已蒐集筆記
 *
 *   Layer 2 · Episodic Memory（情節記憶，agent_memory/episodes.jsonl）
 *     - 記錄每次任務的成功／失敗回放摘要與關鍵轉折，供跨次復盤
 *
 *   Layer 3 · Semantic / User Memory（長期個人記憶，agent_memory/USER_MEMORY.md）
 *     - 記錄使用者長期偏好與跨 App 常識（模型可自主 <remember>，使用者也可檢視／編輯）
 *
 *   Layer 4 · Procedural Skill Library（自寫技能庫，agent_memory/skills/*.md）
 *     - 模型每次執行任務（無論成功或失敗）後自動復盤，撰寫或迭代 Markdown 格式的 SKILL.md
 *       （含 name / app / triggers / success_count / fail_count / 操作步驟 / 避坑教訓）
 *     - 執行新任務時按 App 包名 + 關鍵詞自動檢索最高命中率技能注入上下文
 */
public class AgentMemoryManager {

    private static final String ROOT_DIR = "agent_memory";
    private static final String SKILLS_DIR = "skills";
    private static final String USER_MEM_FILE = "USER_MEMORY.md";
    private static final String EPISODES_FILE = "episodes.jsonl";
    private static final int MAX_EPISODES = 60;

    // ==================== Layer 1: 短期工作記憶（任務黑板） ====================

    public static class WorkingMemory {
        public final String goal;
        public String activePackage = "unknown";
        public final List<String> stepRecords = new ArrayList<>();
        public final List<String> failedMoves = new ArrayList<>();
        public final List<String> executedActions = new ArrayList<>();
        public final StringBuilder collectedNotes = new StringBuilder();
        public final List<String> capturedFeedTexts = new ArrayList<>();
        public byte[] prevThumb = null;
        public String prevActionKey = "";
        public int repeatCount = 0;
        public int stagnantCount = 0;
        public int scrollCount = 0;
        public String matchedSkillId = null;

        public WorkingMemory(String goal) {
            this.goal = goal;
        }

        public int addScreenSnippets(List<String> snippets) {
            if (snippets == null || snippets.isEmpty()) return 0;
            int added = 0;
            for (String s : snippets) {
                if (s == null || s.length() < 8) continue;
                if (capturedFeedTexts.size() >= 320) break;
                if (!capturedFeedTexts.contains(s)) {
                    capturedFeedTexts.add(s);
                    added++;
                }
            }
            return added;
        }

        public String renderCapturedFeedForSummary(int maxChars) {
            return renderCapturedFeedSlice(0, capturedFeedTexts.size(), maxChars);
        }

        public String renderCapturedFeedSlice(int startIdx, int endIdx, int maxChars) {
            StringBuilder sb = new StringBuilder();
            int end = Math.min(endIdx, capturedFeedTexts.size());
            for (int i = Math.max(0, startIdx); i < end; i++) {
                String line = (i + 1) + ". " + capturedFeedTexts.get(i) + "\n";
                if (sb.length() + line.length() > maxChars) break;
                sb.append(line);
            }
            return sb.toString().trim();
        }

        public void recordStep(int step, String thought, String action, String summary, double diffPct) {
            executedActions.add(action);
            String line = step + ". " + action + " → " + summary
                + (thought != null && !thought.isEmpty() ? (" [" + thought + "]") : "");
            stepRecords.add(line);
            if (step > 1 && diffPct < 3.5) {
                String bad = "第" + (step - 1) + "步動作無效（畫面變化僅 " + String.format(Locale.US, "%.1f%%", diffPct) + "）";
                if (failedMoves.size() < 6) failedMoves.add(bad);
            }
        }

        /** 壓縮工作記憶為最近 4 步滑動視窗，避免 4B 模型上下文過長變慢。 */
        public String renderRecentWindow() {
            if (stepRecords.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            int start = Math.max(0, stepRecords.size() - 4);
            if (start > 0) {
                sb.append("（先前已完成 ").append(start).append(" 步）\n");
            }
            for (int i = start; i < stepRecords.size(); i++) {
                sb.append(stepRecords.get(i)).append("\n");
            }
            return sb.toString().trim();
        }

        public String renderFullTrajectory() {
            StringBuilder sb = new StringBuilder();
            for (String r : stepRecords) sb.append(r).append("\n");
            return sb.toString().trim();
        }
    }

    // ==================== Layer 4: Skill 資料結構 ====================

    public static class SkillDoc {
        public String id;          // 檔名（不含 .md）
        public String name;        // 技能標題
        public String appPackage;  // 適用 Android 包名（或 "any"）
        public String triggers;    // 逗號分隔觸發詞
        public int successCount;
        public int failCount;
        public String updatedAt;
        public String steps;       // 驗證過的操作步驟
        public String pitfalls;    // 失敗避坑紀錄

        public String toMarkdown() {
            StringBuilder sb = new StringBuilder();
            sb.append("---\n");
            sb.append("id: ").append(safeLine(id)).append("\n");
            sb.append("name: ").append(safeLine(name)).append("\n");
            sb.append("app: ").append(safeLine(appPackage)).append("\n");
            sb.append("triggers: ").append(safeLine(triggers)).append("\n");
            sb.append("success: ").append(successCount).append("\n");
            sb.append("fail: ").append(failCount).append("\n");
            sb.append("updated: ").append(safeLine(updatedAt)).append("\n");
            sb.append("---\n\n");
            sb.append("## 操作步驟\n");
            sb.append(steps != null && !steps.trim().isEmpty() ? steps.trim() : "（待補充）").append("\n\n");
            sb.append("## 避坑教訓\n");
            sb.append(pitfalls != null && !pitfalls.trim().isEmpty() ? pitfalls.trim() : "（暫無）").append("\n");
            return sb.toString();
        }

        public String toCompactPrompt() {
            StringBuilder sb = new StringBuilder();
            sb.append("技能[").append(name).append("] (✓").append(successCount)
              .append("/✗").append(failCount).append(")\n");
            // 僅注入已驗證成功的步驟；若從未成功過（successCount==0），只注入避坑教訓以免誤導
            if (successCount > 0 && steps != null && !steps.trim().isEmpty()) {
                sb.append("步驟：").append(truncate(steps.trim().replace("\n", " ; "), 150)).append("\n");
            }
            if (pitfalls != null && !pitfalls.trim().isEmpty() && !pitfalls.contains("暫無")) {
                sb.append("避坑：").append(truncate(pitfalls.trim().replace("\n", " ; "), 130)).append("\n");
            }
            return sb.toString().trim();
        }
    }

    // ==================== 目錄與檔案工具 ====================

    private static File getRootDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), ROOT_DIR);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static File getSkillsDir(Context ctx) {
        File d = new File(getRootDir(ctx), SKILLS_DIR);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String nowStr() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());
    }

    private static String safeLine(String s) {
        return s == null ? "" : s.replace("\n", " ").replace("\r", "").trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String readUtf8(File f) {
        if (f == null || !f.exists()) return "";
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 1024 * 1024)];
            int got = 0;
            while (got < buf.length) {
                int r = fis.read(buf, got, buf.length - got);
                if (r < 0) break;
                got += r;
            }
            return new String(buf, 0, got, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static void writeUtf8(File f, String content) {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    // ==================== Layer 3: Semantic / User Memory ====================

    public static synchronized String getUserMemory(Context ctx) {
        File f = new File(getRootDir(ctx), USER_MEM_FILE);
        return readUtf8(f).trim();
    }

    public static synchronized String getUserMemoryCompact(Context ctx) {
        String raw = getUserMemory(ctx);
        if (raw.isEmpty()) return "";
        String[] lines = raw.split("\n");
        StringBuilder sb = new StringBuilder();
        int added = 0;
        for (int i = lines.length - 1; i >= 0 && added < 6; i--) {
            String l = lines[i].trim();
            if (l.isEmpty() || l.startsWith("#")) continue;
            sb.insert(0, l + "\n");
            added++;
        }
        return truncate(sb.toString().trim(), 220);
    }

    public static synchronized void appendUserMemory(Context ctx, String fact) {
        if (fact == null) return;
        String clean = safeLine(fact);
        if (clean.length() < 3) return;
        File f = new File(getRootDir(ctx), USER_MEM_FILE);
        String cur = readUtf8(f);
        if (cur.contains(clean)) return;
        if (cur.trim().isEmpty()) {
            cur = "# USER_MEMORY（長期個人偏好與常識）\n";
        }
        if (!cur.endsWith("\n")) cur += "\n";
        cur += "- [" + nowStr() + "] " + truncate(clean, 120) + "\n";
        writeUtf8(f, cur);
    }

    public static synchronized void clearUserMemory(Context ctx) {
        File f = new File(getRootDir(ctx), USER_MEM_FILE);
        if (f.exists()) f.delete();
    }

    // ==================== Layer 2: Episodic Memory ====================

    public static synchronized void recordEpisode(
        Context ctx, String appPkg, String goal, boolean success, int steps, String summary, String lesson) {
        try {
            File f = new File(getRootDir(ctx), EPISODES_FILE);
            List<String> lines = new ArrayList<>();
            String existing = readUtf8(f);
            if (!existing.trim().isEmpty()) {
                for (String l : existing.split("\n")) {
                    if (!l.trim().isEmpty()) lines.add(l.trim());
                }
            }
            JSONObject obj = new JSONObject();
            obj.put("time", nowStr());
            obj.put("app", appPkg != null ? appPkg : "unknown");
            obj.put("goal", truncate(safeLine(goal), 60));
            obj.put("ok", success);
            obj.put("steps", steps);
            obj.put("summary", truncate(safeLine(summary), 100));
            obj.put("lesson", truncate(safeLine(lesson), 120));
            lines.add(obj.toString());

            while (lines.size() > MAX_EPISODES) lines.remove(0);
            StringBuilder out = new StringBuilder();
            for (String l : lines) out.append(l).append("\n");
            writeUtf8(f, out.toString());
        } catch (Exception ignored) {
        }
    }

    /** 取出最近在相同 App 發生過的 2 條情節紀錄（含失敗教訓），供執行前參考。 */
    public static synchronized String getRecentEpisodesForApp(Context ctx, String appPkg, int limit) {
        if (appPkg == null || appPkg.isEmpty() || "unknown".equals(appPkg)) return "";
        File f = new File(getRootDir(ctx), EPISODES_FILE);
        String raw = readUtf8(f);
        if (raw.trim().isEmpty()) return "";
        String[] lines = raw.split("\n");
        List<String> hits = new ArrayList<>();
        for (int i = lines.length - 1; i >= 0 && hits.size() < limit; i--) {
            try {
                JSONObject o = new JSONObject(lines[i]);
                if (appPkg.equals(o.optString("app"))) {
                    String status = o.optBoolean("ok") ? "成功" : "失敗";
                    String lesson = o.optString("lesson", "");
                    String entry = "[" + status + "] " + o.optString("goal")
                        + (lesson.isEmpty() ? "" : (" → " + lesson));
                    hits.add(entry);
                }
            } catch (Exception ignored) {
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String h : hits) sb.append("- ").append(h).append("\n");
        return sb.toString().trim();
    }

    public static synchronized String getEpisodesReadable(Context ctx) {
        File f = new File(getRootDir(ctx), EPISODES_FILE);
        String raw = readUtf8(f);
        if (raw.trim().isEmpty()) {
            return "尚無任務情節紀錄。\n每次視覺代理執行任務（無論成功或失敗）都會自動復盤記錄於此。";
        }
        String[] lines = raw.split("\n");
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (int i = lines.length - 1; i >= 0 && shown < 20; i--) {
            try {
                JSONObject o = new JSONObject(lines[i]);
                String icon = o.optBoolean("ok") ? "✓ 成功" : "✗ 未完成";
                sb.append(o.optString("time")).append(" · ").append(icon)
                  .append("（").append(o.optInt("steps")).append("步）\n");
                sb.append("  App：").append(o.optString("app")).append("\n");
                sb.append("  任務：").append(o.optString("goal")).append("\n");
                String lesson = o.optString("lesson", "");
                if (!lesson.isEmpty()) sb.append("  復盤：").append(lesson).append("\n");
                sb.append("\n");
                shown++;
            } catch (Exception ignored) {
            }
        }
        return sb.toString().trim();
    }

    public static synchronized void clearEpisodes(Context ctx) {
        File f = new File(getRootDir(ctx), EPISODES_FILE);
        if (f.exists()) f.delete();
    }

    // ==================== Layer 4: Procedural Skills (*.md) ====================

    public static synchronized List<SkillDoc> listSkills(Context ctx) {
        List<SkillDoc> out = new ArrayList<>();
        File[] files = getSkillsDir(ctx).listFiles(f -> f.isFile() && f.getName().endsWith(".md"));
        if (files == null) return out;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for (File f : files) {
            SkillDoc doc = parseSkillMarkdown(f.getName().replaceAll("\\.md$", ""), readUtf8(f));
            if (doc != null) out.add(doc);
        }
        return out;
    }

    public static SkillDoc parseSkillMarkdown(String fallbackId, String md) {
        if (md == null || md.trim().isEmpty()) return null;
        SkillDoc doc = new SkillDoc();
        doc.id = fallbackId;
        doc.name = fallbackId;
        doc.appPackage = "any";
        doc.triggers = "";
        doc.updatedAt = "";
        doc.steps = "";
        doc.pitfalls = "";

        String body = md;
        if (md.startsWith("---")) {
            int end = md.indexOf("\n---", 3);
            if (end > 0) {
                String fm = md.substring(3, end);
                body = md.substring(end + 4);
                for (String line : fm.split("\n")) {
                    int col = line.indexOf(':');
                    if (col <= 0) continue;
                    String k = line.substring(0, col).trim().toLowerCase(Locale.US);
                    String v = line.substring(col + 1).trim();
                    switch (k) {
                        case "id": if (!v.isEmpty()) doc.id = v; break;
                        case "name": if (!v.isEmpty()) doc.name = v; break;
                        case "app": if (!v.isEmpty()) doc.appPackage = v; break;
                        case "triggers": doc.triggers = v; break;
                        case "success": try { doc.successCount = Integer.parseInt(v); } catch (Exception ignored) {} break;
                        case "fail": try { doc.failCount = Integer.parseInt(v); } catch (Exception ignored) {} break;
                        case "updated": doc.updatedAt = v; break;
                    }
                }
            }
        }

        int sIdx = body.indexOf("## 操作步驟");
        int pIdx = body.indexOf("## 避坑教訓");
        if (sIdx >= 0) {
            int sStart = body.indexOf('\n', sIdx);
            int sEnd = (pIdx > sIdx) ? pIdx : body.length();
            if (sStart > 0 && sStart < sEnd) doc.steps = body.substring(sStart + 1, sEnd).trim();
        }
        if (pIdx >= 0) {
            int pStart = body.indexOf('\n', pIdx);
            if (pStart > 0 && pStart < body.length()) doc.pitfalls = body.substring(pStart + 1).trim();
        }
        return doc;
    }

    /** 依目前前景 App 包名與任務關鍵字檢索最相關的 1~2 個自寫 Skill。 */
    public static synchronized List<SkillDoc> retrieveSkills(Context ctx, String appPkg, String taskText, int maxK) {
        List<SkillDoc> all = listSkills(ctx);
        if (all.isEmpty()) return Collections.emptyList();
        String taskLow = taskText == null ? "" : taskText.toLowerCase(Locale.US);
        String pkgLow = appPkg == null ? "" : appPkg.toLowerCase(Locale.US);

        class Scored {
            final SkillDoc doc;
            final double score;
            Scored(SkillDoc d, double s) { doc = d; score = s; }
        }
        List<Scored> scored = new ArrayList<>();
        for (SkillDoc d : all) {
            double sc = 0;
            String dPkg = d.appPackage == null ? "" : d.appPackage.toLowerCase(Locale.US);
            if (!pkgLow.isEmpty() && !"unknown".equals(pkgLow) && dPkg.equals(pkgLow)) {
                sc += 10.0;
            } else if ("any".equals(dPkg)) {
                sc += 1.0;
            } else if (!pkgLow.isEmpty() && !"unknown".equals(pkgLow)) {
                // 不同 App 的專用技能不混用
                continue;
            }
            if (d.triggers != null && !d.triggers.isEmpty()) {
                for (String kw : d.triggers.split("[,，、\\s]+")) {
                    String k = kw.trim().toLowerCase(Locale.US);
                    if (k.length() >= 2 && taskLow.contains(k)) sc += 4.0;
                }
            }
            if (d.name != null && taskLow.contains(d.name.toLowerCase(Locale.US))) sc += 3.0;
            // 加權成功率（已驗證成功的技能排前面，但失敗教訓型技能也能被檢索到避免重蹈覆轍）
            sc += Math.min(3.0, d.successCount * 0.6);
            if (sc >= 4.0) scored.add(new Scored(d, sc));
        }
        Collections.sort(scored, (a, b) -> Double.compare(b.score, a.score));
        List<SkillDoc> res = new ArrayList<>();
        for (int i = 0; i < Math.min(maxK, scored.size()); i++) res.add(scored.get(i).doc);
        return res;
    }

    /**
     * 新增或迭代更新一個模型自寫的 SKILL.md 檔案：
     *   - 若任務成功：更新／精煉操作步驟、累加 successCount、合併避坑教訓
     *   - 若任務失敗：絕不覆蓋原本成功的步驟！只累加 failCount 並把新的失敗教訓追加進「避坑教訓」
     */
    public static boolean isSystemPackage(String pkg) {
        if (pkg == null || pkg.isEmpty() || "unknown".equals(pkg)) return true;
        String low = pkg.toLowerCase(Locale.US);
        return low.contains("systemui") || low.contains("launcher") || low.contains("keyguard")
            || low.contains("permissioncontroller") || low.equals("android");
    }

    public static synchronized SkillDoc upsertSkill(
        Context ctx, String appPkg, String skillName, String triggers,
        String newSteps, String newPitfall, boolean succeeded) {

        if (isSystemPackage(appPkg) || appPkg.equals(ctx.getPackageName())) {
            appPkg = "any";
        }
        String cleanName = safeLine(skillName);
        if (cleanName.isEmpty()) cleanName = "通用操作技能";
        if (cleanName.length() > 36) cleanName = cleanName.substring(0, 36);

        // 檔名 ID：由包名尾段 + 技能名雜湊組成，確保跨次能合併更新同一個 Skill
        String pkgShort = appPkg.contains(".") ? appPkg.substring(appPkg.lastIndexOf('.') + 1) : appPkg;
        pkgShort = pkgShort.replaceAll("[^a-zA-Z0-9_]", "");
        if (pkgShort.isEmpty()) pkgShort = "app";

        // 先試著找同 App + 同名或高度重疊觸發詞的既有 Skill
        SkillDoc existing = findMatchingSkill(ctx, appPkg, cleanName, triggers);
        SkillDoc doc = (existing != null) ? existing : new SkillDoc();
        if (existing == null) {
            String slug = Integer.toHexString(Math.abs((appPkg + ":" + cleanName).hashCode()));
            doc.id = pkgShort + "_" + slug;
            doc.name = cleanName;
            doc.appPackage = appPkg;
            doc.triggers = safeLine(triggers);
            doc.steps = "";
            doc.pitfalls = "";
        } else {
            // 合併新觸發詞
            doc.triggers = mergeTriggers(doc.triggers, triggers);
        }

        if (succeeded) {
            doc.successCount++;
            if (newSteps != null && !newSteps.trim().isEmpty()) {
                doc.steps = newSteps.trim();
            }
        } else {
            doc.failCount++;
            // 只有在原本還沒有成功過的步驟時，才允許寫入待驗證步驟
            if (doc.successCount == 0 && (doc.steps == null || doc.steps.isEmpty())
                && newSteps != null && !newSteps.trim().isEmpty()) {
                doc.steps = "（待驗證）\n" + newSteps.trim();
            }
        }

        if (newPitfall != null && !newPitfall.trim().isEmpty()) {
            String pf = safeLine(newPitfall);
            if (!pf.equals("無") && !pf.equals("暫無") && !pf.equals("（暫無）")) {
                if (doc.pitfalls == null || doc.pitfalls.trim().isEmpty() || doc.pitfalls.contains("暫無")) {
                    doc.pitfalls = "- " + pf;
                } else if (!doc.pitfalls.contains(pf)) {
                    String[] pLines = doc.pitfalls.split("\n");
                    StringBuilder pb = new StringBuilder();
                    int keep = Math.min(pLines.length, 4);
                    for (int i = pLines.length - keep; i < pLines.length; i++) {
                        pb.append(pLines[i]).append("\n");
                    }
                    pb.append("- ").append(pf);
                    doc.pitfalls = pb.toString().trim();
                }
            }
        }

        doc.updatedAt = nowStr();
        File outFile = new File(getSkillsDir(ctx), doc.id + ".md");
        writeUtf8(outFile, doc.toMarkdown());
        return doc;
    }

    private static SkillDoc findMatchingSkill(Context ctx, String appPkg, String name, String triggers) {
        List<SkillDoc> all = listSkills(ctx);
        for (SkillDoc d : all) {
            if (!appPkg.equalsIgnoreCase(d.appPackage)) continue;
            if (name.equalsIgnoreCase(d.name)) return d;
            // 若同 App 且共享 2 個以上觸發詞，視為同一技能迭代
            if (triggers != null && d.triggers != null) {
                int overlap = 0;
                for (String kw : triggers.split("[,，、\\s]+")) {
                    String k = kw.trim();
                    if (k.length() >= 2 && d.triggers.contains(k)) overlap++;
                }
                if (overlap >= 2) return d;
            }
        }
        return null;
    }

    private static String mergeTriggers(String oldT, String newT) {
        List<String> list = new ArrayList<>();
        if (oldT != null) {
            for (String s : oldT.split("[,，、\\s]+")) {
                String t = s.trim();
                if (!t.isEmpty() && !list.contains(t)) list.add(t);
            }
        }
        if (newT != null) {
            for (String s : newT.split("[,，、\\s]+")) {
                String t = s.trim();
                if (!t.isEmpty() && !list.contains(t) && list.size() < 8) list.add(t);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    public static synchronized boolean deleteSkill(Context ctx, String skillId) {
        File f = new File(getSkillsDir(ctx), skillId + ".md");
        return f.exists() && f.delete();
    }

    public static synchronized void clearAllSkills(Context ctx) {
        File[] files = getSkillsDir(ctx).listFiles();
        if (files != null) {
            for (File f : files) f.delete();
        }
    }

    public static synchronized void clearEverything(Context ctx) {
        clearAllSkills(ctx);
        clearUserMemory(ctx);
        clearEpisodes(ctx);
    }

    // ==================== 遷移舊版 agent_skills.json（若有） ====================

    public static synchronized void migrateLegacyIfNeeded(Context ctx) {
        // 順便清理先前因鎖屏誤記的 systemui_*.md 技能檔
        File[] existing = getSkillsDir(ctx).listFiles();
        if (existing != null) {
            for (File f : existing) {
                if (f.getName().toLowerCase(Locale.US).startsWith("systemui_")) f.delete();
            }
        }
        File old = new File(ctx.getFilesDir(), "agent_skills.json");
        if (!old.exists()) return;
        try {
            JSONObject root = new JSONObject(readUtf8(old));
            java.util.Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String pkg = keys.next();
                JSONArray arr = root.optJSONArray(pkg);
                if (arr != null && arr.length() > 0) {
                    StringBuilder steps = new StringBuilder();
                    for (int i = 0; i < arr.length(); i++) {
                        steps.append(i + 1).append(". ").append(arr.optString(i)).append("\n");
                    }
                    upsertSkill(ctx, pkg, "歷史自學技能", "下載, 保存, 搜尋, 瀏覽", steps.toString(), "", true);
                }
            }
        } catch (Exception ignored) {
        }
        old.delete();
    }
}
