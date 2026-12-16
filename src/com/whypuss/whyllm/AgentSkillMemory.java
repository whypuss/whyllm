package com.whypuss.whyllm;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

/**
 * 跨 App 自動經驗記憶庫（完全零寫死、開箱為空）：
 * 當視覺代理在任意 App 靠自己探索成功完成任務後，自動將經驗按 Android 包名存入 agent_skills.json；
 * 下次進入同一個 App 時自動注入提示，讓模型越用越熟、完全不需要人類幫每個 App 寫規則。
 */
public class AgentSkillMemory {

    private static final String FILE_NAME = "agent_skills.json";
    private static final int MAX_LESSONS_PER_APP = 5;

    private static File getFile(Context ctx) {
        return new File(ctx.getFilesDir(), FILE_NAME);
    }

    private static synchronized JSONObject loadAll(Context ctx) {
        File f = getFile(ctx);
        if (!f.exists()) return new JSONObject();
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 512 * 1024)];
            int got = 0;
            while (got < buf.length) {
                int r = fis.read(buf, got, buf.length - got);
                if (r < 0) break;
                got += r;
            }
            return new JSONObject(new String(buf, 0, got, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static synchronized void saveAll(Context ctx, JSONObject root) {
        try (FileOutputStream fos = new FileOutputStream(getFile(ctx))) {
            fos.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /** 讀取指定 App（包名）過去自學到的經驗，格式化為精簡提示文字。 */
    public static String getHintsForPackage(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty() || "unknown".equals(pkg) || pkg.equals(ctx.getPackageName())) {
            return "";
        }
        JSONObject root = loadAll(ctx);
        JSONArray arr = root.optJSONArray(pkg);
        if (arr == null || arr.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            String item = arr.optString(i, "").trim();
            if (!item.isEmpty()) {
                sb.append("- ").append(item).append("\n");
            }
        }
        return sb.toString().trim();
    }

    /** 為指定 App 記錄一條新的成功操作經驗（自動去重並限制條數）。 */
    public static void addLesson(Context ctx, String pkg, String lesson) {
        if (pkg == null || pkg.isEmpty() || "unknown".equals(pkg) || pkg.equals(ctx.getPackageName())) {
            return;
        }
        if (lesson == null) return;
        String clean = lesson.replace("\n", " ").trim();
        if (clean.length() < 4) return;
        if (clean.length() > 140) clean = clean.substring(0, 140);

        JSONObject root = loadAll(ctx);
        JSONArray oldArr = root.optJSONArray(pkg);
        JSONArray newArr = new JSONArray();
        newArr.put(clean);
        if (oldArr != null) {
            for (int i = 0; i < oldArr.length() && newArr.length() < MAX_LESSONS_PER_APP; i++) {
                String existing = oldArr.optString(i, "").trim();
                if (!existing.isEmpty() && !existing.equalsIgnoreCase(clean)) {
                    newArr.put(existing);
                }
            }
        }
        try {
            root.put(pkg, newArr);
            saveAll(ctx, root);
        } catch (Exception ignored) {
        }
    }

    /** 取得全部已自學經驗的可讀摘要，供使用者在選單檢視。 */
    public static String getAllSummary(Context ctx) {
        JSONObject root = loadAll(ctx);
        if (root.length() == 0) {
            return "目前尚無自學經驗。\n\n當本地視覺代理在任意 App 自行完成任務後，會自動記住有效操作路徑，下次進入同一個 App 就能更快完成。";
        }
        StringBuilder sb = new StringBuilder();
        Iterator<String> keys = root.keys();
        while (keys.hasNext()) {
            String pkg = keys.next();
            JSONArray arr = root.optJSONArray(pkg);
            if (arr == null || arr.length() == 0) continue;
            sb.append("【").append(pkg).append("】\n");
            for (int i = 0; i < arr.length(); i++) {
                sb.append("  • ").append(arr.optString(i)).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    public static void clearAll(Context ctx) {
        File f = getFile(ctx);
        if (f.exists()) f.delete();
    }
}
