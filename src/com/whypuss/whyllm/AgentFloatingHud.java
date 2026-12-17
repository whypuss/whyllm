package com.whypuss.whyllm;

import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Muse 風格活體藍貓陪伴浮窗 ＋ OpenAI Skydive 風格人機協作控制：
 *   1. 使用透明去背藍貓吉祥物（assets/mascot_cat.png），依任務狀態呈現「呼吸歪頭思考／興奮跳躍點擊／好奇讓位／警戒搖頭確認／學筆記晃動／開心慶祝」動態！
 *   2. 支援 Skydive 三大互動機制（全免額外懸浮窗權限，走 TYPE_ACCESSIBILITY_OVERLAY）：
 *      - 「💬 插話」：中途不中斷直接插話糾偏（支援快捷晶片與自由輸入）
 *      - 「⏸ 接管 / ▶ 繼續」：暫停讓真人接管示範操作，無障礙服務同步記錄你的動作教給模型寫進 SKILL.md
 *      - 「🛡️ 高風險確認閘門」：遇到發送／刪除／付款／下單前自動亮橘燈彈出 [允許] / [拒絕]
 *   3. 截圖瞬間自動隱身 70ms，不干擾視覺模型；點擊貓咪本身可收合／展開對話氣泡，整隻可自由拖曳。
 */
public class AgentFloatingHud {

    public enum Mood {
        THINKING,
        ACTING,
        PAUSED_TAKEOVER,
        APPROVAL,
        LEARNING,
        DONE
    }

    public interface HudListener {
        void onStopRequested();
        void onSteerMessage(String msg);
        void onTogglePause(boolean paused);
        default void onFinishBurstNow() {}
    }

    private final Context ctx;
    private final WindowManager wm;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private LinearLayout rootWrap;
    private ImageView catView;
    private LinearLayout bubbleCard;
    private GradientDrawable bubbleBg;
    private View statusDot;
    private TextView headerTv;
    private TextView detailTv;
    private LinearLayout controlRow;
    private TextView steerBtn;
    private TextView pauseBtn;
    private TextView finishBurstBtn;
    private TextView stopBtn;

    // 高風險確認列（動態顯示）
    private LinearLayout approvalRow;
    private TextView approveBtn;
    private TextView rejectBtn;

    // 插話輸入彈窗（需要鍵盤焦點，獨立短暫疊層）
    private LinearLayout steerOverlay;

    private WindowManager.LayoutParams cardParams;
    private View touchMarkerView;
    private Bitmap mascotBmp;

    private ObjectAnimator bobAnim;
    private ObjectAnimator tiltAnim;

    private boolean attached = false;
    private boolean bubbleVisible = false; // 預設僅顯示迷你小藍貓，點一下小藍貓才展開狀態／控制氣泡！
    private boolean paused = false;
    private volatile HudListener listener = null;

    private volatile CountDownLatch approvalLatch = null;
    private volatile boolean approvalResult = false;

    private String baseStatusText = "準備中…";
    private long phaseStartMs = 0L;
    private boolean timerRunning = false;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!attached || !timerRunning) return;
            long sec = Math.max(0, (System.currentTimeMillis() - phaseStartMs) / 1000L);
            if (headerTv != null) {
                headerTv.setText(baseStatusText + " · " + sec + "s");
            }
            if (statusDot != null) {
                statusDot.setAlpha((sec % 2 == 0) ? 1.0f : 0.35f);
            }
            mainHandler.postDelayed(this, 1000);
        }
    };

    public AgentFloatingHud(Context serviceCtx) {
        this.ctx = serviceCtx;
        this.wm = (WindowManager) serviceCtx.getSystemService(Context.WINDOW_SERVICE);
        loadMascotBitmap();
    }

    private void loadMascotBitmap() {
        try (InputStream is = ctx.getAssets().open("mascot_cat.png")) {
            mascotBmp = BitmapFactory.decodeStream(is);
        } catch (Throwable ignored) {
            mascotBmp = null;
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    private int getOverlayWindowType() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            return WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
        }
        @SuppressWarnings("deprecation")
        int fallback = WindowManager.LayoutParams.TYPE_PHONE;
        return fallback;
    }

    public void show(String initialStatus, HudListener hudListener) {
        this.listener = hudListener;
        this.paused = false;
        this.bubbleVisible = false;
        mainHandler.post(() -> {
            if (wm == null) return;
            if (!attached) {
                buildCompanionView();
                try {
                    wm.addView(rootWrap, cardParams);
                    attached = true;
                } catch (Throwable ignored) {
                    attached = false;
                    return;
                }
            }
            if (bubbleCard != null) {
                bubbleCard.setVisibility(View.GONE);
            }
            rootWrap.setVisibility(View.VISIBLE);
            setPhaseLocked(initialStatus, "小藍貓上工啦！正在觀察螢幕…", Mood.THINKING, true);
        });
    }

    public void updatePhase(String statusTitle, String detail, Mood mood, boolean tickSeconds) {
        mainHandler.post(() -> {
            if (!attached || rootWrap == null) return;
            rootWrap.setVisibility(View.VISIBLE);
            setPhaseLocked(statusTitle, detail, mood, tickSeconds);
        });
    }

    public void updatePhase(String statusTitle, String detail, boolean tickSeconds) {
        updatePhase(statusTitle, detail, tickSeconds ? Mood.THINKING : Mood.ACTING, tickSeconds);
    }

    public void setBurstFinishVisible(boolean visible) {
        mainHandler.post(() -> {
            if (finishBurstBtn != null) {
                finishBurstBtn.setVisibility(visible ? View.VISIBLE : View.GONE);
            }
            if (steerBtn != null) {
                steerBtn.setVisibility(visible ? View.GONE : View.VISIBLE);
            }
        });
    }

    /** Skydive 高風險動作確認閘門：亮橘燈暫停等待使用者點 [允許] 或 [拒絕]。 */
    public boolean requestApproval(String actionDesc) {
        approvalResult = false;
        CountDownLatch latch = new CountDownLatch(1);
        approvalLatch = latch;
        mainHandler.post(() -> {
            if (!attached || rootWrap == null) {
                latch.countDown();
                return;
            }
            bubbleVisible = true;
            if (bubbleCard != null) bubbleCard.setVisibility(View.VISIBLE);
            setPhaseLocked("🛡️ 請確認高風險動作", actionDesc, Mood.APPROVAL, false);
            if (approvalRow != null) approvalRow.setVisibility(View.VISIBLE);
            if (controlRow != null) controlRow.setVisibility(View.GONE);
        });
        try {
            latch.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        approvalLatch = null;
        mainHandler.post(() -> {
            if (approvalRow != null) approvalRow.setVisibility(View.GONE);
            if (controlRow != null) controlRow.setVisibility(View.VISIBLE);
        });
        return approvalResult;
    }

    private void setPhaseLocked(String statusTitle, String detail, Mood mood, boolean tickSeconds) {
        baseStatusText = statusTitle != null ? statusTitle : "運行中";
        phaseStartMs = System.currentTimeMillis();
        timerRunning = tickSeconds;
        mainHandler.removeCallbacks(ticker);
        if (headerTv != null) {
            headerTv.setText(tickSeconds ? (baseStatusText + " · 0s") : baseStatusText);
        }
        if (detailTv != null && detail != null) {
            detailTv.setText(detail);
        }
        applyMoodVisuals(mood);
        if (tickSeconds) {
            mainHandler.postDelayed(ticker, 1000);
        }
    }

    private void applyMoodVisuals(Mood mood) {
        stopCatIdleAnim();
        int dotColor = Color.parseColor("#3B82F6");
        int borderColor = Color.parseColor("#BFDBFE");
        int cardFill = Color.parseColor("#F5FFFFFF");

        switch (mood) {
            case THINKING:
                dotColor = Color.parseColor("#3B82F6");
                borderColor = Color.parseColor("#93C5FD");
                startCatIdleAnim(-dp(5), 4.5f, 1100);
                break;
            case ACTING:
                dotColor = Color.parseColor("#10B981");
                borderColor = Color.parseColor("#6EE7B7");
                playCatHop();
                break;
            case PAUSED_TAKEOVER:
                dotColor = Color.parseColor("#8B5CF6");
                borderColor = Color.parseColor("#C4B5FD");
                cardFill = Color.parseColor("#F7F5F3FF");
                if (catView != null) {
                    catView.setRotation(6f);
                    catView.setAlpha(0.92f);
                }
                break;
            case APPROVAL:
                dotColor = Color.parseColor("#F59E0B");
                borderColor = Color.parseColor("#F59E0B");
                cardFill = Color.parseColor("#FAFFFBEB");
                startCatIdleAnim(-dp(3), 7f, 450);
                break;
            case LEARNING:
                dotColor = Color.parseColor("#6366F1");
                borderColor = Color.parseColor("#A5B4FC");
                startCatIdleAnim(-dp(4), 6f, 650);
                break;
            case DONE:
                dotColor = Color.parseColor("#10B981");
                borderColor = Color.parseColor("#34D399");
                cardFill = Color.parseColor("#F7ECFDF5");
                playCatDoubleHop();
                break;
        }
        if (catView != null && mood != Mood.PAUSED_TAKEOVER) catView.setAlpha(1.0f);
        if (statusDot != null) {
            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(dotColor);
            statusDot.setBackground(d);
            statusDot.setAlpha(1.0f);
        }
        if (bubbleBg != null) {
            bubbleBg.setColor(cardFill);
            bubbleBg.setStroke(dp(1), borderColor);
        }
    }

    private void startCatIdleAnim(float dyPx, float deg, long durMs) {
        if (catView == null) return;
        bobAnim = ObjectAnimator.ofFloat(catView, "translationY", 0f, dyPx);
        bobAnim.setDuration(durMs);
        bobAnim.setRepeatMode(ValueAnimator.REVERSE);
        bobAnim.setRepeatCount(ValueAnimator.INFINITE);
        bobAnim.setInterpolator(new AccelerateDecelerateInterpolator());
        bobAnim.start();

        tiltAnim = ObjectAnimator.ofFloat(catView, "rotation", -deg, deg);
        tiltAnim.setDuration(Math.round(durMs * 1.4));
        tiltAnim.setRepeatMode(ValueAnimator.REVERSE);
        tiltAnim.setRepeatCount(ValueAnimator.INFINITE);
        tiltAnim.setInterpolator(new AccelerateDecelerateInterpolator());
        tiltAnim.start();
    }

    private void stopCatIdleAnim() {
        if (bobAnim != null) { bobAnim.cancel(); bobAnim = null; }
        if (tiltAnim != null) { tiltAnim.cancel(); tiltAnim = null; }
        if (catView != null) {
            catView.setTranslationY(0f);
            catView.setRotation(0f);
            catView.setScaleX(1f);
            catView.setScaleY(1f);
        }
    }

    private void playCatHop() {
        if (catView == null) return;
        ObjectAnimator y = ObjectAnimator.ofFloat(catView, "translationY", 0f, -dp(12), 0f);
        ObjectAnimator sx = ObjectAnimator.ofFloat(catView, "scaleX", 1f, 1.09f, 1f);
        ObjectAnimator sy = ObjectAnimator.ofFloat(catView, "scaleY", 1f, 1.09f, 1f);
        AnimatorSet set = new AnimatorSet();
        set.playTogether(y, sx, sy);
        set.setDuration(360);
        set.setInterpolator(new AccelerateDecelerateInterpolator());
        set.start();
    }

    private void playCatDoubleHop() {
        if (catView == null) return;
        ObjectAnimator y = ObjectAnimator.ofFloat(catView, "translationY", 0f, -dp(14), 0f, -dp(9), 0f);
        y.setDuration(680);
        y.setInterpolator(new AccelerateDecelerateInterpolator());
        y.start();
    }

    /**
     * 執行自動化點擊／長按／滑動手勢期間瞬間開啟浮窗點擊穿透（FLAG_NOT_TOUCHABLE），
     * 畫面零閃爍，同時 100% 避免點擊頂部搜尋框時被自家小藍貓浮窗吃掉點擊事件！
     */
    public void setTouchPassthrough(boolean passthrough) {
        if (!attached || rootWrap == null || cardParams == null || wm == null) return;
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                if (attached && rootWrap != null && cardParams != null && wm != null) {
                    if (passthrough) {
                        cardParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                    } else {
                        cardParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                    }
                    wm.updateViewLayout(rootWrap, cardParams);
                }
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(150, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
    }

    /** 截圖前瞬間隱藏藍貓與氣泡，確保視覺模型看到的畫面 100% 純淨無遮擋。 */
    public void setTemporarilyHidden(boolean hidden) {
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                if (attached && rootWrap != null) {
                    rootWrap.setVisibility(hidden ? View.INVISIBLE : View.VISIBLE);
                }
                if (hidden && touchMarkerView != null && wm != null) {
                    try { wm.removeViewImmediate(touchMarkerView); } catch (Throwable ignored) {}
                    touchMarkerView = null;
                }
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(200, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
    }

    /** 在螢幕精確目標座標閃現藍／紅光環標記，親眼看見藍貓點在哪裡。 */
    public void flashTouchMarker(float screenX, float screenY, boolean isLongPress) {
        mainHandler.post(() -> {
            if (wm == null) return;
            playCatHop();
            try {
                if (touchMarkerView != null) {
                    try { wm.removeViewImmediate(touchMarkerView); } catch (Throwable ignored) {}
                    touchMarkerView = null;
                }
                final int size = dp(52);
                final int ringColor = isLongPress ? Color.parseColor("#EF4444") : Color.parseColor("#3B82F6");
                View ring = new View(ctx) {
                    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
                    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
                    {
                        pStroke.setStyle(Paint.Style.STROKE);
                        pStroke.setStrokeWidth(dp(3));
                        pStroke.setColor(ringColor);
                        pFill.setStyle(Paint.Style.FILL);
                        pFill.setColor(Color.argb(72, Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor)));
                    }

                    @Override
                    protected void onDraw(Canvas canvas) {
                        float r = Math.min(getWidth(), getHeight()) * 0.42f;
                        float cx = getWidth() * 0.5f;
                        float cy = getHeight() * 0.5f;
                        canvas.drawCircle(cx, cy, r, pFill);
                        canvas.drawCircle(cx, cy, r, pStroke);
                        canvas.drawCircle(cx, cy, dp(5), pStroke);
                    }
                };
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    size, size,
                    getOverlayWindowType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                );
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.x = Math.round(screenX - size * 0.5f);
                lp.y = Math.round(screenY - size * 0.5f);
                wm.addView(ring, lp);
                touchMarkerView = ring;

                long hideDelay = isLongPress ? 1250L : 580L;
                mainHandler.postDelayed(() -> {
                    if (touchMarkerView == ring) {
                        try { wm.removeViewImmediate(ring); } catch (Throwable ignored) {}
                        touchMarkerView = null;
                    }
                }, hideDelay);
            } catch (Throwable ignored) {
            }
        });
    }

    public void dismiss() {
        CountDownLatch al = approvalLatch;
        if (al != null) {
            approvalResult = false;
            al.countDown();
        }
        mainHandler.post(() -> {
            timerRunning = false;
            mainHandler.removeCallbacks(ticker);
            stopCatIdleAnim();
            closeSteerOverlayLocked();
            if (touchMarkerView != null && wm != null) {
                try { wm.removeViewImmediate(touchMarkerView); } catch (Throwable ignored) {}
                touchMarkerView = null;
            }
            if (attached && rootWrap != null && wm != null) {
                try { wm.removeViewImmediate(rootWrap); } catch (Throwable ignored) {}
            }
            attached = false;
            rootWrap = null;
        });
    }

    // ==================== Skydive 中途插話輸入疊層 ====================

    private void openSteerOverlayLocked() {
        if (wm == null || steerOverlay != null) return;

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#FCFFFFFF"));
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), Color.parseColor("#93C5FD"));
        box.setBackground(bg);

        TextView title = new TextView(ctx);
        title.setText("💬 插話指揮小藍貓（下一步立即轉向）");
        title.setTextColor(Color.parseColor("#1E3A8A"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(0, 0, 0, dp(8));
        box.addView(title);

        // 4 個單擊快捷指令晶片
        LinearLayout chips = new LinearLayout(ctx);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(0, 0, 0, dp(8));
        String[] quickHints = {"往下滑", "選靜態圖", "長按保存", "點返回"};
        for (int i = 0; i < quickHints.length; i++) {
            final String q = quickHints[i];
            TextView chip = new TextView(ctx);
            chip.setText(q);
            chip.setTextColor(Color.parseColor("#1D4ED8"));
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            chip.setPadding(dp(9), dp(5), dp(9), dp(5));
            GradientDrawable cbg = new GradientDrawable();
            cbg.setColor(Color.parseColor("#EFF6FF"));
            cbg.setCornerRadius(dp(12));
            chip.setBackground(cbg);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) clp.leftMargin = dp(6);
            chip.setOnClickListener(v -> submitSteerLocked(q));
            chips.addView(chip, clp);
        }
        box.addView(chips);

        LinearLayout inputRow = new LinearLayout(ctx);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);

        EditText et = new EditText(ctx);
        et.setHint("輸入糾偏指令，例如：點左邊第二張");
        et.setTextColor(Color.parseColor("#111827"));
        et.setHintTextColor(Color.parseColor("#9CA3AF"));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        et.setSingleLine(true);
        et.setPadding(dp(10), dp(7), dp(10), dp(7));
        GradientDrawable ebg = new GradientDrawable();
        ebg.setColor(Color.parseColor("#F3F4F6"));
        ebg.setCornerRadius(dp(10));
        et.setBackground(ebg);
        et.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        inputRow.addView(et);

        TextView sendBtn = makeMiniPill("送出", "#2563EB", "#FFFFFF");
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(6);
        sendBtn.setOnClickListener(v -> {
            String t = et.getText().toString().trim();
            if (!t.isEmpty()) submitSteerLocked(t);
            else closeSteerOverlayLocked();
        });
        inputRow.addView(sendBtn, slp);

        TextView cancelBtn = makeMiniPill("✕", "#E5E7EB", "#374151");
        LinearLayout.LayoutParams clp2 = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp2.leftMargin = dp(4);
        cancelBtn.setOnClickListener(v -> closeSteerOverlayLocked());
        inputRow.addView(cancelBtn, clp2);

        box.addView(inputRow);

        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            Math.min(dp(336), Math.round(screenW * 0.90f)),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            getOverlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        );
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.y = dp(138);
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE;

        try {
            wm.addView(box, lp);
            steerOverlay = box;
            et.requestFocus();
            mainHandler.postDelayed(() -> {
                try {
                    InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT);
                } catch (Throwable ignored) {}
            }, 120);
        } catch (Throwable ignored) {
            steerOverlay = null;
        }
    }

    private void submitSteerLocked(String msg) {
        closeSteerOverlayLocked();
        HudListener l = listener;
        if (l != null) l.onSteerMessage(msg);
        setPhaseLocked("💬 收到插話指揮", "「" + msg + "」→ 下一步立刻執行！", Mood.ACTING, false);
    }

    private void closeSteerOverlayLocked() {
        if (steerOverlay != null && wm != null) {
            try { wm.removeViewImmediate(steerOverlay); } catch (Throwable ignored) {}
            steerOverlay = null;
        }
    }

    // ==================== 建構 Muse 風格藍貓 ＋ 對話氣泡視圖 ====================

    private void buildCompanionView() {
        rootWrap = new LinearLayout(ctx);
        rootWrap.setOrientation(LinearLayout.HORIZONTAL);
        rootWrap.setGravity(Gravity.CENTER_VERTICAL);
        rootWrap.setClipChildren(false);
        rootWrap.setClipToPadding(false);
        rootWrap.setPadding(dp(2), dp(6), dp(2), dp(4));

        // 1. 左側：精巧去背藍貓吉祥物（46×52dp，點擊收合／展開氣泡，拖曳可任意移動）
        catView = new ImageView(ctx);
        if (mascotBmp != null) {
            catView.setImageBitmap(mascotBmp);
        } else {
            catView.setImageResource(ctx.getApplicationInfo().icon);
        }
        catView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams catLp = new LinearLayout.LayoutParams(dp(46), dp(52));
        catLp.rightMargin = dp(3);
        rootWrap.addView(catView, catLp);

        // 2. 右側：迷你清爽半透明圓角對話氣泡（面積縮小逾半，不遮擋目標 App 畫面）
        bubbleCard = new LinearLayout(ctx);
        bubbleCard.setOrientation(LinearLayout.VERTICAL);
        bubbleCard.setPadding(dp(8), dp(6), dp(8), dp(6));
        bubbleBg = new GradientDrawable();
        bubbleBg.setColor(Color.parseColor("#F0FFFFFF"));
        bubbleBg.setCornerRadius(dp(13));
        bubbleBg.setStroke(dp(1), Color.parseColor("#93C5FD"));
        bubbleCard.setBackground(bubbleBg);
        bubbleCard.setElevation(dp(4));

        // 狀態列（脈動藍點 ＋ 步驟與跳秒）
        LinearLayout topRow = new LinearLayout(ctx);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        statusDot = new View(ctx);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(Color.parseColor("#3B82F6"));
        statusDot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(6), dp(6));
        dotLp.rightMargin = dp(4);
        topRow.addView(statusDot, dotLp);

        headerTv = new TextView(ctx);
        headerTv.setTextColor(Color.parseColor("#1E3A8A"));
        headerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        headerTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        headerTv.setSingleLine(true);
        headerTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        topRow.addView(headerTv);
        bubbleCard.addView(topRow);

        // 藍貓即時說話內容（精簡 2 行內）
        detailTv = new TextView(ctx);
        detailTv.setTextColor(Color.parseColor("#1F2937"));
        detailTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        detailTv.setMaxLines(2);
        detailTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        detailTv.setPadding(0, dp(2), 0, dp(5));
        bubbleCard.addView(detailTv);

        // Skydive 迷你按鈕列：插話 | 接管 | 停止
        controlRow = new LinearLayout(ctx);
        controlRow.setOrientation(LinearLayout.HORIZONTAL);
        controlRow.setGravity(Gravity.CENTER_VERTICAL);

        steerBtn = makeMiniPill("插話", "#EFF6FF", "#1D4ED8");
        steerBtn.setOnClickListener(v -> openSteerOverlayLocked());
        controlRow.addView(steerBtn);

        finishBurstBtn = makeMiniPill("總結", "#DBEAFE", "#1D4ED8");
        finishBurstBtn.setVisibility(View.GONE);
        finishBurstBtn.setOnClickListener(v -> {
            finishBurstBtn.setVisibility(View.GONE);
            HudListener l = listener;
            if (l != null) l.onFinishBurstNow();
        });
        controlRow.addView(finishBurstBtn);

        pauseBtn = makeMiniPill("接管", "#F3E8FF", "#6D28D9");
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.leftMargin = dp(4);
        pauseBtn.setOnClickListener(v -> {
            paused = !paused;
            pauseBtn.setText(paused ? "繼續" : "接管");
            GradientDrawable pbg = new GradientDrawable();
            pbg.setCornerRadius(dp(10));
            pbg.setColor(Color.parseColor(paused ? "#10B981" : "#F3E8FF"));
            pauseBtn.setBackground(pbg);
            pauseBtn.setTextColor(Color.parseColor(paused ? "#FFFFFF" : "#6D28D9"));
            HudListener l = listener;
            if (l != null) l.onTogglePause(paused);
        });
        controlRow.addView(pauseBtn, plp);

        stopBtn = makeMiniPill("停止", "#FEE2E2", "#DC2626");
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.leftMargin = dp(4);
        stopBtn.setOnClickListener(v -> {
            timerRunning = false;
            if (headerTv != null) headerTv.setText("正在收工…");
            CountDownLatch al = approvalLatch;
            if (al != null) { approvalResult = false; al.countDown(); }
            HudListener l = listener;
            if (l != null) l.onStopRequested();
        });
        controlRow.addView(stopBtn, stlp);
        bubbleCard.addView(controlRow);

        // Skydive 高風險確認列（平常隱藏，觸發時替換按鈕列）
        approvalRow = new LinearLayout(ctx);
        approvalRow.setOrientation(LinearLayout.HORIZONTAL);
        approvalRow.setVisibility(View.GONE);

        approveBtn = makeMiniPill("✓ 允許", "#059669", "#FFFFFF");
        approveBtn.setOnClickListener(v -> {
            approvalResult = true;
            CountDownLatch al = approvalLatch;
            if (al != null) al.countDown();
        });
        approvalRow.addView(approveBtn);

        rejectBtn = makeMiniPill("✕ 拒絕", "#DC2626", "#FFFFFF");
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = dp(6);
        rejectBtn.setOnClickListener(v -> {
            approvalResult = false;
            CountDownLatch al = approvalLatch;
            if (al != null) al.countDown();
        });
        approvalRow.addView(rejectBtn, rlp);
        bubbleCard.addView(approvalRow);

        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        int bubbleW = Math.min(dp(172), Math.round(screenW * 0.48f));
        bubbleCard.setVisibility(bubbleVisible ? View.VISIBLE : View.GONE);
        rootWrap.addView(bubbleCard, new LinearLayout.LayoutParams(bubbleW, ViewGroup.LayoutParams.WRAP_CONTENT));

        cardParams = new WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            getOverlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        );
        cardParams.gravity = Gravity.TOP | Gravity.START;
        cardParams.x = dp(8);
        // 預設停靠在螢幕中下方（底部導覽列上方），絕不擋住淘寶／拼多多／Chrome 的頂部搜尋框！
        int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
        cardParams.y = Math.max(dp(180), screenH - dp(165));

        // 點貓咪收合／展開對話氣泡，長按／滑動自由拖曳整隻藍貓到螢幕任意角落
        View.OnTouchListener dragListener = new View.OnTouchListener() {
            private int startX, startY;
            private float touchX, touchY;
            private boolean dragging = false;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = cardParams.x;
                        startY = cardParams.y;
                        touchX = event.getRawX();
                        touchY = event.getRawY();
                        dragging = false;
                        return v == catView;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - touchX;
                        float dy = event.getRawY() - touchY;
                        if (Math.abs(dx) > 8 || Math.abs(dy) > 8) dragging = true;
                        if (dragging && wm != null && attached) {
                            cardParams.x = Math.round(startX + dx);
                            cardParams.y = Math.round(startY + dy);
                            try { wm.updateViewLayout(rootWrap, cardParams); } catch (Throwable ignored) {}
                            return true;
                        }
                        return v == catView;
                    case MotionEvent.ACTION_UP:
                        if (!dragging && v == catView) {
                            bubbleVisible = !bubbleVisible;
                            if (bubbleCard != null) {
                                bubbleCard.setVisibility(bubbleVisible ? View.VISIBLE : View.GONE);
                            }
                            playCatHop();
                            return true;
                        }
                        return dragging;
                    default:
                        return dragging;
                }
            }
        };
        catView.setOnTouchListener(dragListener);
        rootWrap.setOnTouchListener(dragListener);
    }

    private TextView makeMiniPill(String label, String bgHex, String textHex) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(Color.parseColor(textHex));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setPadding(dp(7), dp(3), dp(7), dp(3));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(bgHex));
        bg.setCornerRadius(dp(9));
        tv.setBackground(bg);
        return tv;
    }
}
