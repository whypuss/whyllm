package com.whypuss.whyllm;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.Shizuku;

/**
 * 官方 Shizuku 13.1.5 橋接器（免 Root 取得 ADB Shell uid=2000 操控權限）：
 *   - 監聽 Shizuku Binder 上線／斷線與授權回調
 *   - 透過官方 IShizukuService.newProcess() 執行 Shell 指令並即時讀回 stdout / stderr
 *   - 內建高風險破壞性指令防護（禁止 rm -rf /、mkfs、wipe 等）
 *   - 提供高權限點擊／輸入／啟動 App／系統資訊查詢工具
 */
public class ShizukuBridge {

    public static final int REQ_CODE_SHIZUKU = 7901;
    private static volatile boolean binderAlive = false;
    private static volatile boolean initialized = false;

    public interface StatusCallback {
        void onStatusChanged(String statusLabel, boolean ready);
    }

    private static volatile StatusCallback statusCb = null;

    public static class ExecResult {
        public final boolean ok;
        public final int exitCode;
        public final String stdout;
        public final String stderr;
        public final long elapsedMs;
        public final String error;

        public ExecResult(boolean ok, int exitCode, String stdout, String stderr, long elapsedMs, String error) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.stdout = stdout != null ? stdout : "";
            this.stderr = stderr != null ? stderr : "";
            this.elapsedMs = elapsedMs;
            this.error = error != null ? error : "";
        }

        public String combinedOutput() {
            StringBuilder sb = new StringBuilder();
            if (!stdout.trim().isEmpty()) sb.append(stdout.trim());
            if (!stderr.trim().isEmpty()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append("[stderr]\n").append(stderr.trim());
            }
            if (sb.length() == 0 && !error.isEmpty()) sb.append(error);
            return sb.toString().trim();
        }
    }

    private static final Shizuku.OnBinderReceivedListener BINDER_RECEIVED = () -> {
        binderAlive = true;
        notifyCb();
    };

    private static final Shizuku.OnBinderDeadListener BINDER_DEAD = () -> {
        binderAlive = false;
        notifyCb();
    };

    private static final Shizuku.OnRequestPermissionResultListener PERM_RESULT = (requestCode, grantResult) -> {
        notifyCb();
    };

    public static synchronized void init(StatusCallback cb) {
        statusCb = cb;
        if (initialized) {
            binderAlive = pingSafe();
            notifyCb();
            return;
        }
        initialized = true;
        try {
            Shizuku.addBinderReceivedListenerSticky(BINDER_RECEIVED);
            Shizuku.addBinderDeadListener(BINDER_DEAD);
            Shizuku.addRequestPermissionResultListener(PERM_RESULT);
            binderAlive = pingSafe();
        } catch (Throwable ignored) {
            binderAlive = false;
        }
    }

    private static void notifyCb() {
        StatusCallback cb = statusCb;
        if (cb != null) {
            try {
                cb.onStatusChanged(getStatusLabel(), isReady());
            } catch (Throwable ignored) {}
        }
    }

    public static boolean pingSafe() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isServiceRunning() {
        binderAlive = pingSafe();
        return binderAlive;
    }

    public static boolean hasPermission() {
        if (!isServiceRunning()) return false;
        try {
            if (Shizuku.isPreV11()) return false;
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isReady() {
        return isServiceRunning() && hasPermission();
    }

    public static String getStatusLabel() {
        if (!isServiceRunning()) return "未連線（請先在 Shizuku App 啟動服務）";
        if (!hasPermission()) return "已偵測服務 · 點擊授權";
        try {
            int uid = Shizuku.getUid();
            String role = (uid == 0) ? "Root" : ((uid == 2000) ? "ADB Shell" : ("uid=" + uid));
            return "已授權（" + role + "）";
        } catch (Throwable ignored) {
            return "已授權";
        }
    }

    /** 請求授權；若 Shizuku 服務未啟動，直接幫打開 Shizuku App。回傳提示訊息。 */
    public static String requestPermissionOrOpenApp(Context ctx) {
        if (!isServiceRunning()) {
            try {
                Intent li = ctx.getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
                if (li != null) {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(li);
                    return "已打開 Shizuku，請先點「啟動」（無線偵錯配對），成功後再切回 whyllm 點一下 Shizuku 授權！";
                }
            } catch (Throwable ignored) {}
            return "尚未啟動 Shizuku 服務（請先安裝並啟動 Shizuku App，再回到 whyllm 點擊授權）";
        }
        if (hasPermission()) {
            return "Shizuku 已連線授權：" + getStatusLabel();
        }
        try {
            Shizuku.requestPermission(REQ_CODE_SHIZUKU);
            return "已向 Shizuku 送出授權視窗，請點「始終允許」";
        } catch (Throwable t) {
            return "請求 Shizuku 授權失敗：" + t.getMessage();
        }
    }

    /** 高風險破壞性指令黑名單（防止模型誤下危險指令）。 */
    public static boolean isDangerousCommand(String cmd) {
        if (cmd == null) return true;
        String low = cmd.toLowerCase(Locale.US).replaceAll("\\s+", " ");
        return low.contains("rm -rf /")
            || low.contains("rm -rf /*")
            || low.contains("mkfs")
            || low.contains("dd if=")
            || low.contains("reboot bootloader")
            || low.contains("reboot recovery")
            || low.contains("fastboot")
            || low.contains("wipe data")
            || low.contains("pm uninstall com.android")
            || low.contains("pm uninstall com.vivo")
            || low.contains("format /");
    }

    /** 透過官方 Shizuku AIDL (IShizukuService.newProcess) 以 ADB Shell 權限執行指令並回傳結果。 */
    public static ExecResult execShell(String cmd, long timeoutMs) {
        long t0 = System.nanoTime();
        if (cmd == null || cmd.trim().isEmpty()) {
            return new ExecResult(false, -1, "", "", 0, "指令為空");
        }
        if (isDangerousCommand(cmd)) {
            return new ExecResult(false, -1, "", "", 0, "已攔截高風險破壞性指令：" + cmd);
        }
        if (!isServiceRunning()) {
            return new ExecResult(false, -1, "", "", 0, "Shizuku 服務未啟動，請先打開 Shizuku App 啟動服務");
        }
        if (!hasPermission()) {
            return new ExecResult(false, -1, "", "", 0, "尚未授權 Shizuku，請點右上角 ⋮ →「Shizuku 高權限連線」完成授權");
        }

        IRemoteProcess proc = null;
        try {
            IBinder binder = Shizuku.getBinder();
            if (binder == null) {
                return new ExecResult(false, -1, "", "", 0, "無法取得 Shizuku Binder");
            }
            IShizukuService svc = IShizukuService.Stub.asInterface(binder);
            proc = svc.newProcess(new String[]{"sh", "-c", cmd}, null, null);
            if (proc == null) {
                return new ExecResult(false, -1, "", "", 0, "Shizuku 建立行程失敗");
            }

            final StringBuilder outBuf = new StringBuilder();
            final StringBuilder errBuf = new StringBuilder();
            final ParcelFileDescriptor pfdOut = proc.getInputStream();
            final ParcelFileDescriptor pfdErr = proc.getErrorStream();

            Thread tOut = new Thread(() -> readStreamCapped(pfdOut, outBuf, 14000));
            Thread tErr = new Thread(() -> readStreamCapped(pfdErr, errBuf, 4000));
            tOut.start();
            tErr.start();

            long waitMs = Math.max(1500L, Math.min(timeoutMs, 30000L));
            boolean finished = proc.waitForTimeout(waitMs, "MILLISECONDS");
            int exitCode = -1;
            if (finished) {
                exitCode = proc.exitValue();
            } else {
                try { proc.destroy(); } catch (Throwable ignored) {}
                errBuf.append("\n（指令執行逾時 ").append(waitMs / 1000).append(" 秒已中止）");
            }
            try { tOut.join(1200); } catch (InterruptedException ignored) {}
            try { tErr.join(800); } catch (InterruptedException ignored) {}

            long elapsed = (System.nanoTime() - t0) / 1_000_000L;
            return new ExecResult(finished && exitCode == 0, exitCode, outBuf.toString(), errBuf.toString(), elapsed, "");
        } catch (Throwable t) {
            long elapsed = (System.nanoTime() - t0) / 1_000_000L;
            return new ExecResult(false, -1, "", "", elapsed, "Shizuku 執行異常：" + t.getMessage());
        } finally {
            if (proc != null) {
                try {
                    if (proc.alive()) proc.destroy();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static void readStreamCapped(ParcelFileDescriptor pfd, StringBuilder dst, int maxChars) {
        if (pfd == null) return;
        try (ParcelFileDescriptor.AutoCloseInputStream is = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (dst.length() + line.length() + 1 > maxChars) {
                    dst.append("\n…（輸出過長已截斷）");
                    break;
                }
                if (dst.length() > 0) dst.append("\n");
                dst.append(line);
            }
        } catch (Throwable ignored) {
        }
    }
}
