package com.jj.museagent.next;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Outline;
import android.view.ViewOutlineProvider;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;


import com.jj.museagent.VirtualDisplayManager;

/**
 * 操控动态标记（JJ 2027-01-01）：直接使用 JJ 提供的
 * assets/control-marker.html（八卦浑天仪动态图标，原文件不转格式）
 * 在悬浮窗 WebView 中运行。
 * - 默认右上、状态栏下，可任意拖动；单击不触发防误触；
 * - 双击出现“暂停”并冻结动画，再点击终止（拦截 60 秒、打断线程、
 *   释放虚拟屏）；3 秒不点自动恢复动画；
 * - 卡住/掉线/超 190 秒冻结变暗；只读查询不显示、不拦截。
 */
public final class ControlMarker {
    private ControlMarker() {}

    private static final String TAG = "ControlMarker";
    private static final long BLOCK_MS = 60000L;
    private static final long STUCK_MS = 190000L;
    private static final String[] READONLY = {
            "\"status\"", "\"apps\"", "\"foreground\"", "\"commands\"",
            "\"vd_status\"", "\"plugin_list\"", "\"script_list\"",
            "\"amap_status\"", "\"screen_tree\"", "\"vd_dump\"",
            "\"vd_screenshot\"", "\"screenshot\"", "\"notification_list\""
    };

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Context app;
    private static WindowManager wm;
    private static MarkerView view;
    private static volatile boolean pauseShown;
    private static WindowManager.LayoutParams params;
    private static int refCount;
    private static final ThreadLocal<Integer> LOCAL_COUNT = new ThreadLocal<Integer>();
    private static volatile long blockUntil;
    private static volatile long activeSince;
    private static volatile long lastBeat;
    private static volatile Thread execThread;
    private static volatile boolean relayWasConnected;
    private static volatile boolean interruptedFlash;
    private static boolean animRunning;

    /** 任务开始（执行线程调用）。用户刚中断过则抛异常拒绝新操控任务。 */
    public static void begin(Context ctx, String prompt) {
        if (isReadonly(prompt)) return;
        long now = System.currentTimeMillis();
        if (now < blockUntil) {
            throw new RuntimeException("用户已点标记中断操作，"
                    + Math.max(1, (blockUntil - now) / 1000) + " 秒内拒绝新操控任务");
        }
        synchronized (ControlMarker.class) {
            if (app == null && ctx != null) app = ctx.getApplicationContext();
            if (refCount == 0) {
                activeSince = now;
                relayWasConnected = RelayWs.connected;
            }
            refCount++;
            Integer lc = LOCAL_COUNT.get();
            LOCAL_COUNT.set(lc == null ? 1 : lc + 1);
            execThread = Thread.currentThread();
            lastBeat = now;
            interruptedFlash = false;
        }
        MAIN.post(new Runnable() { public void run() { show(); } });
    }

    /** 任务结束。最后一个任务结束后延迟 1.2 秒隐藏（连续调用不闪烁）。 */
    public static void end() {
        synchronized (ControlMarker.class) {
            Integer lc = LOCAL_COUNT.get();
            if (lc != null && lc > 0) {
                LOCAL_COUNT.set(lc - 1);
                if (refCount > 0) refCount--;
            }
            lastBeat = System.currentTimeMillis();
        }
        MAIN.postDelayed(new Runnable() {
            public void run() {
                synchronized (ControlMarker.class) {
                    if (refCount == 0 && !interruptedFlash) hide();
                }
            }
        }, 1200);
    }

    /** 进度心跳：长任务有进展时调用，刷新活跃时间。 */
    public static void beat() {
        lastBeat = System.currentTimeMillis();
    }

    public static boolean isBlocked() {
        return System.currentTimeMillis() < blockUntil;
    }

    private static boolean isReadonly(String prompt) {
        if (prompt == null) return false;
        String p = prompt.replace(" ", "");
        for (String r : READONLY) {
            if (p.contains("\"action\":" + r) || p.contains("\"name\":" + r)) return true;
        }
        return false;
    }

    /** 用户点标记中断：拦截 60 秒、打断线程、释放虚拟屏、红闪后消失。 */
    private static void interrupt() {
        blockUntil = System.currentTimeMillis() + BLOCK_MS;
        synchronized (ControlMarker.class) { refCount = 0; }
        interruptedFlash = true;
        pauseShown = false;
        Thread t = execThread;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
        final Context ctx = app;
        new Thread(new Runnable() {
            public void run() {
                try { if (ctx != null) VirtualDisplayManager.release(ctx); }
                catch (Throwable ignored) {}
            }
        }, "marker-interrupt").start();
        Log.i(TAG, "用户点标记中断，拦截新任务 60 秒");
        if (view != null) view.refreshState();
        if (ctx != null) {
            Toast.makeText(ctx, "已中断智能体操作", Toast.LENGTH_SHORT).show();
        }
        MAIN.postDelayed(new Runnable() {
            public void run() {
                interruptedFlash = false;
                synchronized (ControlMarker.class) {
                    if (refCount == 0) hide();
                }
            }
        }, 900);
    }

    private static boolean alive() {
        if (refCount <= 0) return false;
        Thread t = execThread;
        if (t != null && !t.isAlive()) return false;
        if (relayWasConnected && !RelayWs.connected) return false;
        return System.currentTimeMillis() - activeSince < STUCK_MS;
    }

    private static int dp(float v) {
        float d = app == null ? 2f
                : app.getResources().getDisplayMetrics().density;
        return Math.round(v * d);
    }

    private static void show() {
        if (app == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(app)) {
                Log.i(TAG, "无悬浮窗权限，标记不显示（体检页可开启）");
                return;
            }
            if (view == null) {
                wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
                view = new MarkerView(app);
                int type = Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                params = new WindowManager.LayoutParams(
                        dp(56), dp(56), type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                        android.graphics.PixelFormat.TRANSLUCENT);
                params.gravity = Gravity.TOP | Gravity.END;
                params.x = dp(8);
                params.y = dp(36);
                view.setContentDescription("智能体正在操控，双击暂停，再点击终止");
                wm.addView(view, params);
            }
            view.setVisibility(View.VISIBLE);
            pauseShown = false;
            view.refreshState();
            startAnim();
        } catch (Throwable e) {
            Log.i(TAG, "标记显示失败 " + e);
        }
    }

    private static void hide() {
        try {
            pauseShown = false;
            if (view != null) {
                view.setVisibility(View.GONE);
                view.web.onPause();
                view.webRunning = false;
            }
        } catch (Throwable ignored) {}
    }

    private static void startAnim() {
        if (animRunning) return;
        animRunning = true;
        MAIN.post(new Runnable() {
            public void run() {
                if (view == null || view.getVisibility() != View.VISIBLE) {
                    animRunning = false;
                    return;
                }
                view.refreshState();
                MAIN.postDelayed(this, 250);
            }
        });
    }

    private static final class MarkerView extends FrameLayout {
        final WebView web;
        private final TextView pauseLabel;
        private float downX, downY;
        private int startX, startY;
        private long downAt;
        private long lastTapAt;
        private boolean dragged;
        private boolean webRunning;

        MarkerView(Context ctx) {
            super(ctx);
            setBackgroundColor(Color.BLACK);
            setClipToOutline(true);
            setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View v, Outline o) {
                    o.setOval(0, 0, v.getWidth(), v.getHeight());
                }
            });
            web = new WebView(ctx);
            web.setBackgroundColor(Color.BLACK);
            web.setHorizontalScrollBarEnabled(false);
            web.setVerticalScrollBarEnabled(false);
            web.setOverScrollMode(View.OVER_SCROLL_NEVER);
            WebSettings ws = web.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setSupportZoom(false);
            ws.setBuiltInZoomControls(false);
            ws.setDisplayZoomControls(false);
            ws.setLoadWithOverviewMode(true);
            ws.setUseWideViewPort(true);
            // 原 HTML 直接加载，不转格式、不改内容
            web.loadUrl("file:///android_asset/control-marker.html");
            addView(web, new LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            pauseLabel = new TextView(ctx);
            pauseLabel.setText("暂停");
            pauseLabel.setTextColor(Color.WHITE);
            pauseLabel.setTextSize(13);
            pauseLabel.setGravity(Gravity.CENTER);
            pauseLabel.setBackgroundColor(0x99000000);
            pauseLabel.setVisibility(View.GONE);
            addView(pauseLabel, new LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        }

        void refreshState() {
            boolean live = alive() && !interruptedFlash;
            boolean shouldRun = live && !pauseShown
                    && getVisibility() == View.VISIBLE;
            if (shouldRun && !webRunning) {
                web.onResume();
                webRunning = true;
            } else if (!shouldRun && webRunning) {
                web.onPause();
                webRunning = false;
            }
            pauseLabel.setVisibility(pauseShown ? View.VISIBLE : View.GONE);
            setAlpha(interruptedFlash ? 0.35f : (live ? 1f : 0.45f));
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            return true;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX(); downY = e.getRawY();
                    startX = params.x; startY = params.y;
                    downAt = System.currentTimeMillis();
                    dragged = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downX;
                    float dy = e.getRawY() - downY;
                    if (Math.abs(dx) > dp(10) || Math.abs(dy) > dp(10)) {
                        dragged = true;
                        params.x = Math.max(0, startX - Math.round(dx));
                        params.y = Math.max(0, startY + Math.round(dy));
                        try { wm.updateViewLayout(this, params); }
                        catch (Throwable ignored) {}
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    long now = System.currentTimeMillis();
                    if (!dragged && now - downAt < 500) {
                        if (pauseShown) {
                            interrupt();
                        } else if (now - lastTapAt < 350) {
                            lastTapAt = 0;
                            pauseShown = true;
                            refreshState();
                            MAIN.postDelayed(new Runnable() {
                                public void run() {
                                    if (pauseShown && !interruptedFlash) {
                                        pauseShown = false;
                                        refreshState();
                                    }
                                }
                            }, 3000);
                        } else {
                            lastTapAt = now;
                        }
                    }
                    return true;
                }
                default:
                    return super.onTouchEvent(e);
            }
        }
    }
}
