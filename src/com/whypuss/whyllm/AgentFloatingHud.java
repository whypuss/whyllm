package com.whypuss.whyllm;

import android.content.Context;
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
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 類豆包手機懸浮監控浮窗（使用 TYPE_ACCESSIBILITY_OVERLAY，無需額外懸浮窗權限！）：
 *   1. 目標 App 維持 100% 全螢幕（座標精準不偏移），whyllm 以可拖曳半透明膠囊浮於最上層。
 *   2. 即時跳秒顯示目前步驟與思考耗時（例如「● 步驟 2/10 · 思考中 7s」），徹底消除「不知道有沒有在跑」的焦慮。
 *   3. 即時顯示模型每一句 [思考] 與 [動作]，支援一鍵「收合／展開」與「停止」緊急中斷任務。
 *   4. 執行 tap / long_press 時在螢幕精確目標點閃現紅色光環標記，親眼看見 AI 手指點在哪裡。
 *   5. 截圖前自動瞬間隱藏 60ms，確保視覺模型看到的畫面完全純淨不被浮窗遮擋。
 */
public class AgentFloatingHud {

    private final Context ctx;
    private final WindowManager wm;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private LinearLayout rootCard;
    private WindowManager.LayoutParams cardParams;
    private View statusDot;
    private TextView headerTv;
    private TextView toggleBtn;
    private TextView stopBtn;
    private TextView detailTv;

    private View touchMarkerView;
    private WindowManager.LayoutParams markerParams;

    private boolean attached = false;
    private boolean expanded = true;
    private volatile Runnable onStopCallback = null;

    private String baseStatusText = "準備中…";
    private long phaseStartMs = 0L;
    private boolean timerRunning = false;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!attached || !timerRunning) return;
            long sec = Math.max(0, (System.currentTimeMillis() - phaseStartMs) / 1000L);
            if (headerTv != null) {
                headerTv.setText(baseStatusText + " (" + sec + "s)");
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

    public void show(String initialStatus, Runnable onStop) {
        this.onStopCallback = onStop;
        mainHandler.post(() -> {
            if (wm == null) return;
            if (!attached) {
                buildCard();
                try {
                    wm.addView(rootCard, cardParams);
                    attached = true;
                } catch (Throwable ignored) {
                    attached = false;
                    return;
                }
            }
            rootCard.setVisibility(View.VISIBLE);
            setPhaseLocked(initialStatus, "正在啟動本地視覺代理…", true);
        });
    }

    public void updatePhase(String statusTitle, String detail, boolean tickSeconds) {
        mainHandler.post(() -> {
            if (!attached || rootCard == null) return;
            rootCard.setVisibility(View.VISIBLE);
            setPhaseLocked(statusTitle, detail, tickSeconds);
        });
    }

    private void setPhaseLocked(String statusTitle, String detail, boolean tickSeconds) {
        baseStatusText = statusTitle != null ? statusTitle : "運行中";
        phaseStartMs = System.currentTimeMillis();
        timerRunning = tickSeconds;
        mainHandler.removeCallbacks(ticker);
        if (headerTv != null) {
            headerTv.setText(tickSeconds ? (baseStatusText + " (0s)") : baseStatusText);
        }
        if (detailTv != null && detail != null) {
            detailTv.setText(detail);
        }
        if (statusDot != null) statusDot.setAlpha(1.0f);
        if (tickSeconds) {
            mainHandler.postDelayed(ticker, 1000);
        }
    }

    /** 截圖前瞬間隱藏浮窗，避免浮窗遮擋截圖或誤導模型。 */
    public void setTemporarilyHidden(boolean hidden) {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                if (attached && rootCard != null) {
                    rootCard.setVisibility(hidden ? View.INVISIBLE : View.VISIBLE);
                }
                if (hidden && touchMarkerView != null && wm != null) {
                    try { wm.removeViewImmediate(touchMarkerView); } catch (Throwable ignored) {}
                    touchMarkerView = null;
                }
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(200, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
    }

    /** 在螢幕精確目標座標閃現紅／藍光環標記，讓使用者清楚看到 AI 點擊或長按的位置。 */
    public void flashTouchMarker(float screenX, float screenY, boolean isLongPress) {
        mainHandler.post(() -> {
            if (wm == null) return;
            try {
                if (touchMarkerView != null) {
                    try { wm.removeViewImmediate(touchMarkerView); } catch (Throwable ignored) {}
                    touchMarkerView = null;
                }
                final int size = dp(48);
                final int ringColor = isLongPress ? Color.parseColor("#EF4444") : Color.parseColor("#2563EB");
                View ring = new View(ctx) {
                    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
                    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
                    {
                        pStroke.setStyle(Paint.Style.STROKE);
                        pStroke.setStrokeWidth(dp(3));
                        pStroke.setColor(ringColor);
                        pFill.setStyle(Paint.Style.FILL);
                        pFill.setColor(Color.argb(65, Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor)));
                    }

                    @Override
                    protected void onDraw(Canvas canvas) {
                        float r = Math.min(getWidth(), getHeight()) * 0.42f;
                        float cx = getWidth() * 0.5f;
                        float cy = getHeight() * 0.5f;
                        canvas.drawCircle(cx, cy, r, pFill);
                        canvas.drawCircle(cx, cy, r, pStroke);
                        canvas.drawCircle(cx, cy, dp(4), pStroke);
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
                markerParams = lp;

                long hideDelay = isLongPress ? 1200L : 550L;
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
        mainHandler.post(() -> {
            timerRunning = false;
            mainHandler.removeCallbacks(ticker);
            if (touchMarkerView != null && wm != null) {
                try { wm.removeViewImmediate(touchMarkerView); } catch (Throwable ignored) {}
                touchMarkerView = null;
            }
            if (attached && rootCard != null && wm != null) {
                try { wm.removeViewImmediate(rootCard); } catch (Throwable ignored) {}
            }
            attached = false;
            rootCard = null;
        });
    }

    private void buildCard() {
        rootCard = new LinearLayout(ctx);
        rootCard.setOrientation(LinearLayout.VERTICAL);
        rootCard.setPadding(dp(12), dp(9), dp(12), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#E6111827"));
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), Color.parseColor("#33FFFFFF"));
        rootCard.setBackground(bg);

        // 第一列：綠點 + 狀態與跳秒 + 收合 + 停止
        LinearLayout topRow = new LinearLayout(ctx);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        statusDot = new View(ctx);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(Color.parseColor("#10B981"));
        statusDot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(9), dp(9));
        dotLp.rightMargin = dp(8);
        topRow.addView(statusDot, dotLp);

        headerTv = new TextView(ctx);
        headerTv.setTextColor(Color.WHITE);
        headerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        headerTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        headerTv.setSingleLine(true);
        headerTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topRow.addView(headerTv);

        toggleBtn = new TextView(ctx);
        toggleBtn.setText("收合");
        toggleBtn.setTextColor(Color.parseColor("#D1D5DB"));
        toggleBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        toggleBtn.setPadding(dp(8), dp(3), dp(8), dp(3));
        toggleBtn.setOnClickListener(v -> {
            expanded = !expanded;
            toggleBtn.setText(expanded ? "收合" : "展開");
            if (detailTv != null) detailTv.setVisibility(expanded ? View.VISIBLE : View.GONE);
        });
        topRow.addView(toggleBtn);

        stopBtn = new TextView(ctx);
        stopBtn.setText("停止");
        stopBtn.setTextColor(Color.WHITE);
        stopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        stopBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        stopBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable stopBg = new GradientDrawable();
        stopBg.setColor(Color.parseColor("#DC2626"));
        stopBg.setCornerRadius(dp(12));
        stopBtn.setBackground(stopBg);
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stopLp.leftMargin = dp(4);
        stopBtn.setOnClickListener(v -> {
            timerRunning = false;
            headerTv.setText("正在停止任務…");
            Runnable cb = onStopCallback;
            if (cb != null) cb.run();
        });
        topRow.addView(stopBtn, stopLp);
        rootCard.addView(topRow);

        // 第二列：即時顯示模型 [思考] 與 [動作]
        detailTv = new TextView(ctx);
        detailTv.setTextColor(Color.parseColor("#E5E7EB"));
        detailTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        detailTv.setMaxLines(3);
        detailTv.setPadding(0, dp(5), 0, 0);
        detailTv.setVisibility(expanded ? View.VISIBLE : View.GONE);
        rootCard.addView(detailTv);

        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        int cardW = Math.min(dp(320), Math.round(screenW * 0.86f));
        cardParams = new WindowManager.LayoutParams(
            cardW,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            getOverlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        );
        cardParams.gravity = Gravity.TOP | Gravity.START;
        cardParams.x = (screenW - cardW) / 2;
        cardParams.y = dp(42);

        // 支援自由拖曳浮窗位置（不擋按鈕）
        rootCard.setOnTouchListener(new View.OnTouchListener() {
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
                        return false;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - touchX;
                        float dy = event.getRawY() - touchY;
                        if (Math.abs(dx) > 8 || Math.abs(dy) > 8) dragging = true;
                        if (dragging && wm != null && attached) {
                            cardParams.x = Math.round(startX + dx);
                            cardParams.y = Math.round(startY + dy);
                            try { wm.updateViewLayout(rootCard, cardParams); } catch (Throwable ignored) {}
                            return true;
                        }
                        return false;
                    default:
                        return dragging;
                }
            }
        });
    }
}
