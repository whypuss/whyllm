package com.whypuss.whyllm;

import android.content.Context;
import android.graphics.Bitmap;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 離線強化學習（RFT / DPO LoRA）真實軌跡資料集錄製器與一鍵 ZIP 匯出器。
 * 每次手機代理任務自動記錄：
 * 1. sft_trajectories.jsonl：成功步驟 ＋ 主人親手接管示範（供 RFT 拒絕採樣微調）
 * 2. dpo_pairs.jsonl       ：偏好配對 (image, prompt, chosen=正確動作, rejected=無效/停滯/錯誤動作)
 * 3. images/*.jpg          ：對應當下螢幕截圖（自動循環上限 180 MB 防佔滿手機空間）
 */
public class RlDatasetRecorder {

    private static final String DIR_NAME = "rl_dataset";
    private static final String IMG_DIR  = "images";
    private static final String SFT_FILE = "sft_trajectories.jsonl";
    private static final String DPO_FILE = "dpo_pairs.jsonl";
    private static final long MAX_DATASET_BYTES = 180L * 1024L * 1024L;

    public static class StepSample {
        public final int step;
        public final String imageRelPath; // e.g. images/ep_20261217_165900_s1.jpg
        public final String prompt;
        public final String rawResponse;
        public final String action;
        public final double diffPct;
        public final boolean stagnantOrRepeated;
        public final boolean fromHumanDemo;

        public StepSample(int step, String imageRelPath, String prompt, String rawResponse,
                          String action, double diffPct, boolean stagnantOrRepeated, boolean fromHumanDemo) {
            this.step = step;
            this.imageRelPath = imageRelPath != null ? imageRelPath : "";
            this.prompt = prompt != null ? prompt : "";
            this.rawResponse = rawResponse != null ? rawResponse : "";
            this.action = action != null ? action : "";
            this.diffPct = diffPct;
            this.stagnantOrRepeated = stagnantOrRepeated;
            this.fromHumanDemo = fromHumanDemo;
        }
    }

    public static class Stats {
        public final int sftCount;
        public final int dpoCount;
        public final int imageCount;
        public final long totalBytes;

        public Stats(int sftCount, int dpoCount, int imageCount, long totalBytes) {
            this.sftCount = sftCount;
            this.dpoCount = dpoCount;
            this.imageCount = imageCount;
            this.totalBytes = totalBytes;
        }
    }

    public static File getRootDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), DIR_NAME);
        if (!dir.exists()) dir.mkdirs();
        File imgs = new File(dir, IMG_DIR);
        if (!imgs.exists()) imgs.mkdirs();
        return dir;
    }

    public static String newEpisodeId() {
        return "ep_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    /** 將記憶體 ScreenFrame RGB 存成輕量 JPEG（約 15~30 KB），回傳相對路徑供 JSONL 引用。 */
    public static synchronized String saveStepImage(Context ctx, String episodeId, int step,
                                                    WhyLLMAccessibilityService.ScreenFrame frame) {
        if (frame == null || frame.rgb == null || frame.width <= 0 || frame.height <= 0) return "";
        try {
            File root = getRootDir(ctx);
            File imgDir = new File(root, IMG_DIR);
            enforceDiskBudget(imgDir);

            String fileName = episodeId + "_s" + step + ".jpg";
            File dst = new File(imgDir, fileName);

            int w = frame.width, h = frame.height;
            int[] pixels = new int[w * h];
            for (int i = 0; i < pixels.length; i++) {
                int r = frame.rgb[i * 3] & 0xFF;
                int g = frame.rgb[i * 3 + 1] & 0xFF;
                int b = frame.rgb[i * 3 + 2] & 0xFF;
                pixels[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
            Bitmap bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
            try (FileOutputStream fos = new FileOutputStream(dst)) {
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, fos);
            } finally {
                bmp.recycle();
            }
            return IMG_DIR + "/" + fileName;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * 任務結束後整理寫入 SFT（正樣本軌跡）與 DPO（chosen vs rejected 偏好對）。
     * 回傳本次新增的 {sftAdded, dpoAdded}。
     */
    public static synchronized int[] commitEpisode(
        Context ctx,
        String episodeId,
        String appPkg,
        String task,
        String modelName,
        boolean succeeded,
        List<StepSample> samples
    ) {
        if (samples == null || samples.isEmpty()) return new int[]{0, 0};
        File root = getRootDir(ctx);
        String ts = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date());
        int sftAdded = 0;
        int dpoAdded = 0;

        StringBuilder sftLines = new StringBuilder();
        StringBuilder dpoLines = new StringBuilder();

        try {
            // 1. RFT / SFT 正樣本：收集「主人親手示範」以及「成功任務中的有效步驟」
            for (StepSample s : samples) {
                if (s.rawResponse.isEmpty() && s.action.isEmpty()) continue;
                boolean isPositive = s.fromHumanDemo || (succeeded && !s.stagnantOrRepeated);
                if (isPositive) {
                    JSONObject row = new JSONObject();
                    row.put("episode_id", episodeId);
                    row.put("app", appPkg != null ? appPkg : "unknown");
                    row.put("task", task != null ? task : "");
                    row.put("model", modelName != null ? modelName : "");
                    row.put("step", s.step);
                    row.put("source", s.fromHumanDemo ? "human_demo" : "model_success");
                    row.put("image", s.imageRelPath);
                    row.put("prompt", s.prompt);
                    row.put("response", !s.rawResponse.isEmpty() ? s.rawResponse : ("<thought>執行正確操作</thought>\n<action>" + s.action + "</action>"));
                    row.put("reward", s.fromHumanDemo ? 1.0 : 0.9);
                    row.put("ts", ts);
                    sftLines.append(row.toString()).append("\n");
                    sftAdded++;
                }
            }

            // 2. DPO 偏好配對（chosen vs rejected）：
            //    情況 A：模型先做了無效/停滯動作(rejected)，接著主人接管示範了正確動作(chosen)
            //    情況 B：模型在同任務中先踩雷停滯(rejected)，後來靠自我恢復做出有效變化(chosen)
            StepSample lastBad = null;
            for (StepSample s : samples) {
                boolean isBad = !s.fromHumanDemo && (s.stagnantOrRepeated || (!succeeded && s.diffPct < 3.5));
                if (isBad) {
                    lastBad = s;
                    continue;
                }
                boolean isGoodCorrection = s.fromHumanDemo || (succeeded && !s.stagnantOrRepeated && s.diffPct >= 5.0);
                if (lastBad != null && isGoodCorrection && !s.action.equals(lastBad.action)) {
                    JSONObject pair = new JSONObject();
                    pair.put("episode_id", episodeId);
                    pair.put("app", appPkg != null ? appPkg : "unknown");
                    pair.put("task", task != null ? task : "");
                    pair.put("image", !lastBad.imageRelPath.isEmpty() ? lastBad.imageRelPath : s.imageRelPath);
                    pair.put("prompt", !lastBad.prompt.isEmpty() ? lastBad.prompt : s.prompt);
                    pair.put("chosen", !s.rawResponse.isEmpty() ? s.rawResponse : ("<thought>正確操作</thought>\n<action>" + s.action + "</action>"));
                    pair.put("rejected", !lastBad.rawResponse.isEmpty() ? lastBad.rawResponse : ("<thought>無效操作</thought>\n<action>" + lastBad.action + "</action>"));
                    pair.put("reason", s.fromHumanDemo ? "human_takeover" : "recovery_after_stagnation");
                    pair.put("ts", ts);
                    dpoLines.append(pair.toString()).append("\n");
                    dpoAdded++;
                    lastBad = null;
                }
            }

            if (sftLines.length() > 0) {
                appendUtf8(new File(root, SFT_FILE), sftLines.toString());
            }
            if (dpoLines.length() > 0) {
                appendUtf8(new File(root, DPO_FILE), dpoLines.toString());
            }
        } catch (Throwable ignored) {}

        return new int[]{sftAdded, dpoAdded};
    }

    public static synchronized Stats getStats(Context ctx) {
        File root = getRootDir(ctx);
        int sft = countLines(new File(root, SFT_FILE));
        int dpo = countLines(new File(root, DPO_FILE));
        File imgDir = new File(root, IMG_DIR);
        File[] imgs = imgDir.listFiles();
        int imgCnt = imgs != null ? imgs.length : 0;
        long bytes = fileLen(new File(root, SFT_FILE)) + fileLen(new File(root, DPO_FILE));
        if (imgs != null) {
            for (File f : imgs) bytes += f.length();
        }
        return new Stats(sft, dpo, imgCnt, bytes);
    }

    /** 打包整個 rl_dataset（sft_trajectories.jsonl + dpo_pairs.jsonl + images/*.jpg + README.txt）成 ZIP。 */
    public static synchronized void exportZip(Context ctx, OutputStream out) throws Exception {
        File root = getRootDir(ctx);
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            addFileToZip(zos, new File(root, SFT_FILE), SFT_FILE);
            addFileToZip(zos, new File(root, DPO_FILE), DPO_FILE);

            File imgDir = new File(root, IMG_DIR);
            File[] imgs = imgDir.listFiles();
            if (imgs != null) {
                Arrays.sort(imgs, Comparator.comparing(File::getName));
                for (File img : imgs) {
                    if (img.isFile() && img.length() > 0) {
                        addFileToZip(zos, img, IMG_DIR + "/" + img.getName());
                    }
                }
            }

            String readme = "whyllm Offline RL Dataset Export\n"
                + "================================\n"
                + "- sft_trajectories.jsonl : Verified successful steps & human takeover demos (RFT/SFT)\n"
                + "- dpo_pairs.jsonl        : Preference pairs (image, prompt, chosen vs rejected) for DPO LoRA\n"
                + "- images/*.jpg           : Screen snapshots referenced by relative path\n\n"
                + "Cloud Training Command (minicom-llmlab):\n"
                + "  python tracks/02-base-model-posttrain/scripts/train_gui_dpo_lora.py \\\n"
                + "    --dataset whyllm_rl_dataset.zip \\\n"
                + "    --base-model ByteDance-Seed/UI-TARS-2B-SFT \\\n"
                + "    --mode dpo --output-dir ./out_lora\n";
            zos.putNextEntry(new ZipEntry("README.txt"));
            zos.write(readme.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.flush();
        }
    }

    public static synchronized void clearAll(Context ctx) {
        File root = getRootDir(ctx);
        new File(root, SFT_FILE).delete();
        new File(root, DPO_FILE).delete();
        File imgDir = new File(root, IMG_DIR);
        File[] imgs = imgDir.listFiles();
        if (imgs != null) {
            for (File f : imgs) f.delete();
        }
    }

    private static void enforceDiskBudget(File imgDir) {
        File[] imgs = imgDir.listFiles();
        if (imgs == null || imgs.length < 50) return;
        long total = 0;
        for (File f : imgs) total += f.length();
        if (total <= MAX_DATASET_BYTES) return;
        Arrays.sort(imgs, Comparator.comparingLong(File::lastModified));
        for (File f : imgs) {
            if (total <= MAX_DATASET_BYTES * 3 / 4) break;
            long len = f.length();
            if (f.delete()) total -= len;
        }
    }

    private static void addFileToZip(ZipOutputStream zos, File f, String entryName) throws Exception {
        if (!f.exists() || f.length() == 0) return;
        zos.putNextEntry(new ZipEntry(entryName));
        byte[] buf = new byte[32 * 1024];
        try (FileInputStream fis = new FileInputStream(f)) {
            int n;
            while ((n = fis.read(buf)) != -1) zos.write(buf, 0, n);
        }
        zos.closeEntry();
    }

    private static void appendUtf8(File f, String content) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f, true)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static int countLines(File f) {
        if (!f.exists()) return 0;
        int c = 0;
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            while (br.readLine() != null) c++;
        } catch (Throwable ignored) {}
        return c;
    }

    private static long fileLen(File f) {
        return f.exists() ? f.length() : 0L;
    }
}
