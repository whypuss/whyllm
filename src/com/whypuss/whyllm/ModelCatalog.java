package com.whypuss.whyllm;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 內建精選模型商店目錄 ＋ 支援斷點續傳與跨網域重定向的直載引擎（免瀏覽器、零重複佔用空間）。
 */
public class ModelCatalog {

    public static class Entry {
        public final String id;
        public final String title;
        public final String subtitle;
        public final String[] badges;
        public final String repo;
        public final String fileName;
        public final long sizeBytes;
        public final String companionFileName; // 可選：GGUF 對應視覺 mmproj 檔
        public final long companionSizeBytes;
        public final boolean isUncensored;

        public Entry(String id, String title, String subtitle, String[] badges,
                     String repo, String fileName, long sizeBytes,
                     String companionFileName, long companionSizeBytes, boolean isUncensored) {
            this.id = id;
            this.title = title;
            this.subtitle = subtitle;
            this.badges = badges;
            this.repo = repo;
            this.fileName = fileName;
            this.sizeBytes = sizeBytes;
            this.companionFileName = companionFileName;
            this.companionSizeBytes = companionSizeBytes;
            this.isUncensored = isUncensored;
        }

        public long totalBytes() {
            return sizeBytes + companionSizeBytes;
        }

        public String buildUrl(String hostBase, String targetFile) {
            return hostBase + "/" + repo + "/resolve/main/" + targetFile;
        }
    }

    public interface DownloadListener {
        void onProgress(long downloadedBytes, long totalBytes, double speedBytesPerSec, String stageLabel);
        void onSuccess(File primaryFile);
        void onCancelled();
        void onError(String message);
    }

    public static final String HOST_HF_OFFICIAL = "https://huggingface.co";
    public static final String HOST_HF_MIRROR   = "https://hf-mirror.com";

    public static final List<Entry> BUILTIN_MODELS = Arrays.asList(
        new Entry(
            "gemma4_e2b_official",
            "Gemma 4 E2B 官方全能版",
            "支援看圖操作 App＋極速連刷總結，ML Drift GPU + Speculative 最高 50~90 tok/s",
            new String[]{"LiteRT-LM", "視覺", "GPU極速"},
            "litert-community/gemma-4-E2B-it-litert-lm",
            "gemma-4-E2B-it.litertlm",
            2482241536L,
            null, 0L, false
        ),
        new Entry(
            "gemma4_e2b_uncensored",
            "Gemma 4 E2B 破甲版 (Uncensored-MAX)",
            "社群微調無審查版（32K 上下文），直跑 LiteRT GPU/CPU，無限制對話＋200 條連刷總結",
            new String[]{"LiteRT-LM", "破甲版", "32K"},
            "PeppX/gemma-4-e2b-uncensored-litertlm",
            "gemma-4-E2B-it-Uncensored-MAX.litertlm",
            2550041824L,
            null, 0L, true
        ),
        new Entry(
            "gemma4_e2b_npu",
            "Gemma 4 E2B 天璣 NPU 實驗版",
            "實驗性機上編譯 NPU（看圖視覺會退回 CPU 較慢；日常看圖建議改載上方「官方全能版 GPU」）",
            new String[]{"LiteRT-LM", "NPU實驗"},
            "litert-community/gemma-4-E2B-it-litert-lm",
            "gemma-4-E2B-it_NPU_Uncompiled.litertlm",
            2614099968L,
            null, 0L, false
        ),
        new Entry(
            "qwen35_4b_abliterated_vl",
            "Qwen3.5-4B 視覺破甲版 (Huihui Abliterated)",
            "中文最強破甲多模態！自動連同 mmproj 視覺檔一起下載，支援看圖操控 App＋Vulkan GPU",
            new String[]{"GGUF", "破甲版", "視覺"},
            "mradermacher/Huihui-Qwen3.5-4B-abliterated-GGUF",
            "Huihui-Qwen3.5-4B-abliterated.Q4_K_M.gguf",
            2707514688L,
            "Huihui-Qwen3.5-4B-abliterated.mmproj-Q8_0.gguf",
            366894720L,
            true
        ),
        new Entry(
            "qwen35_2b_vl_litert",
            "Qwen3.5-2B-VL 官方中文視覺版",
            "LiteRT-LM 原生中文多模態，支援看圖點擊 App 與社群刷屏總結",
            new String[]{"LiteRT-LM", "視覺", "中文強"},
            "litert-community/Qwen3.5-2B",
            "Qwen3.5-2B-VL_int8.litertlm",
            3152019456L,
            null, 0L, false
        ),
        new Entry(
            "qwen35_4b_gpu_litert",
            "Qwen3.5-4B LiteRT GPU 總結王",
            "專為 LiteRT-LM 0.20 GPU 最佳化，中文理解極強，適合 200 條 Threads/小紅書極速總結",
            new String[]{"LiteRT-LM", "GPU極速", "中文強"},
            "litert-community/Qwen3.5-4B",
            "Qwen3.5-4B_mixed_int4_gpu_composite_v0200.litertlm",
            2697986048L,
            null, 0L, false
        ),
        new Entry(
            "gemma4_e4b_official",
            "Gemma 4 E4B 官方旗艦視覺版",
            "4B 旗艦多模態智商更高，適合 12GB+ RAM 旗艦機跑看圖代理與深度問答",
            new String[]{"LiteRT-LM", "視覺", "旗艦4B"},
            "litert-community/gemma-4-E4B-it-litert-lm",
            "gemma-4-E4B-it.litertlm",
            3486515200L,
            null, 0L, false
        )
    );

    public static boolean isDownloaded(File modelsDir, Entry entry) {
        File primary = new File(modelsDir, entry.fileName);
        if (!primary.exists() || primary.length() < 1024 * 1024) return false;
        if (entry.companionFileName != null) {
            File comp = new File(modelsDir, entry.companionFileName);
            if (!comp.exists() || comp.length() < 1024 * 1024) return false;
        }
        return true;
    }

    public static long getPartialBytes(File modelsDir, Entry entry) {
        long sum = 0;
        File p1 = new File(modelsDir, entry.fileName);
        File part1 = new File(modelsDir, entry.fileName + ".part");
        if (p1.exists()) sum += p1.length();
        else if (part1.exists()) sum += part1.length();

        if (entry.companionFileName != null) {
            File p2 = new File(modelsDir, entry.companionFileName);
            File part2 = new File(modelsDir, entry.companionFileName + ".part");
            if (p2.exists()) sum += p2.length();
            else if (part2.exists()) sum += part2.length();
        }
        return sum;
    }

    public static void downloadEntry(
        File modelsDir,
        Entry entry,
        boolean useMirror,
        AtomicBoolean cancelFlag,
        DownloadListener listener
    ) {
        String host = useMirror ? HOST_HF_MIRROR : HOST_HF_OFFICIAL;
        long totalExpected = entry.totalBytes();
        File primaryDst = new File(modelsDir, entry.fileName);

        try {
            // 1. 下載主模型（若已存在則直接跳過）
            if (!primaryDst.exists() || primaryDst.length() < 1024 * 1024) {
                String url = entry.buildUrl(host, entry.fileName);
                boolean ok = downloadSingleFile(
                    url, primaryDst, 0L, totalExpected,
                    entry.companionFileName != null ? "主模型 1/2" : "下載中",
                    cancelFlag, listener
                );
                if (!ok) return;
            }

            // 2. 若有配對視覺檔（mmproj），自動接著下載
            if (entry.companionFileName != null) {
                File compDst = new File(modelsDir, entry.companionFileName);
                if (!compDst.exists() || compDst.length() < 1024 * 1024) {
                    long baseOffset = primaryDst.length();
                    String url = entry.buildUrl(host, entry.companionFileName);
                    boolean ok = downloadSingleFile(
                        url, compDst, baseOffset, Math.max(totalExpected, baseOffset + entry.companionSizeBytes),
                        "視覺模組 2/2",
                        cancelFlag, listener
                    );
                    if (!ok) return;
                }
            }

            if (cancelFlag.get()) {
                listener.onCancelled();
            } else {
                listener.onSuccess(primaryDst);
            }
        } catch (Throwable t) {
            if (cancelFlag.get()) {
                listener.onCancelled();
            } else {
                String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                listener.onError(msg);
            }
        }
    }

    public static void downloadDirectUrl(
        File modelsDir,
        String rawUrl,
        String fileName,
        AtomicBoolean cancelFlag,
        DownloadListener listener
    ) {
        try {
            File dst = new File(modelsDir, fileName);
            boolean ok = downloadSingleFile(rawUrl, dst, 0L, 0L, "自訂連結下載", cancelFlag, listener);
            if (!ok) return;
            if (cancelFlag.get()) {
                listener.onCancelled();
            } else {
                listener.onSuccess(dst);
            }
        } catch (Throwable t) {
            if (cancelFlag.get()) {
                listener.onCancelled();
            } else {
                String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                listener.onError(msg);
            }
        }
    }

    private static boolean downloadSingleFile(
        String startUrl,
        File finalFile,
        long progressBaseOffset,
        long overallTotalHint,
        String stageLabel,
        AtomicBoolean cancelFlag,
        DownloadListener listener
    ) throws Exception {
        File partFile = new File(finalFile.getParentFile(), finalFile.getName() + ".part");
        long existing = partFile.exists() ? partFile.length() : 0L;

        HttpURLConnection conn = openWithRedirects(startUrl, existing);
        try {
            int code = conn.getResponseCode();
            if (code == 416) {
                // Range 超出，刪掉舊 .part 重抓
                conn.disconnect();
                partFile.delete();
                existing = 0L;
                conn = openWithRedirects(startUrl, 0L);
                code = conn.getResponseCode();
            }
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw new IllegalStateException("HTTP " + code + "（可嘗試切換上方「國內鏡像 / HF 直連」）");
            }

            boolean append = (code == HttpURLConnection.HTTP_PARTIAL && existing > 0);
            if (!append) existing = 0L;

            long contentLen = conn.getContentLengthLong();
            long fileTotal = (contentLen > 0) ? (existing + contentLen) : 0L;
            long displayTotal = overallTotalHint > 0 ? Math.max(overallTotalHint, progressBaseOffset + fileTotal)
                : (progressBaseOffset + fileTotal);

            long downloaded = existing;
            long lastReportNs = System.nanoTime();
            long lastReportBytes = downloaded;

            byte[] buf = new byte[128 * 1024];
            try (InputStream in = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(partFile, append)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (cancelFlag.get()) {
                        listener.onCancelled();
                        return false;
                    }
                    fos.write(buf, 0, n);
                    downloaded += n;

                    long now = System.nanoTime();
                    if (now - lastReportNs >= 350_000_000L) {
                        double dt = (now - lastReportNs) / 1e9;
                        double speed = dt > 0 ? (downloaded - lastReportBytes) / dt : 0;
                        listener.onProgress(progressBaseOffset + downloaded, displayTotal, speed, stageLabel);
                        lastReportNs = now;
                        lastReportBytes = downloaded;
                    }
                }
                fos.flush();
            }

            if (cancelFlag.get()) {
                listener.onCancelled();
                return false;
            }
            if (fileTotal > 0 && downloaded < fileTotal) {
                throw new IllegalStateException("連線提早中斷（已保留斷點，可再點繼續下載）");
            }
            if (partFile.length() < 4096) {
                partFile.delete();
                throw new IllegalStateException("下載檔案過小，可能被網路阻擋");
            }

            if (finalFile.exists()) finalFile.delete();
            if (!partFile.renameTo(finalFile)) {
                throw new IllegalStateException("無法重新命名完成檔案：" + finalFile.getName());
            }
            listener.onProgress(progressBaseOffset + downloaded, Math.max(displayTotal, progressBaseOffset + downloaded), 0, stageLabel);
            return true;
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openWithRedirects(String urlStr, long rangeStart) throws Exception {
        String current = urlStr;
        for (int hops = 0; hops < 8; hops++) {
            URL url = new URL(current);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(20_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("User-Agent", "whyllm/7.1.0 (Android)");
            if (rangeStart > 0) {
                conn.setRequestProperty("Range", "bytes=" + rangeStart + "-");
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IllegalStateException("重定向缺少 Location");
                }
                current = new URL(url, loc).toString();
                continue;
            }
            return conn;
        }
        throw new IllegalStateException("重定向次數過多");
    }
}
