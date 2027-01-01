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
import android.view.HapticFeedbackConstants;
import android.view.WindowManager;
import android.widget.Toast;


import com.jj.museagent.VirtualDisplayManager;

/**
 * 操控动态标记（JJ 2027-01-01）：直接使用 JJ 提供的
 * assets/control-marker.html（八卦浑天仪动态图标，原文件不转格式）
 * 在悬浮窗 WebView 中运行。
 * - 默认右上、状态栏下，拖动跟手、松手贴边；单击不触发防误触；
 * - 运行中双击真暂停（后续操控动作在 begin 闸门等待，不执行），
 *   单击/长按不触发；动画同步停/转，不自动恢复；
 * - 暂停中单击恢复继续；暂停中长按终止：震动+显示“已终止”，
 *   拦截 60 秒、打断线程、释放虚拟屏；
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
    private static volatile boolean paused;
    private static final java.util.Set<Thread> waiters =
            java.util.Collections.synchronizedSet(new java.util.HashSet<Thread>());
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
        // 真暂停闸门：暂停期间新操控动作在此等待，不执行；恢复后继续，
        // 长按终止则抛异常拒绝。已在执行的单个动作不强行冻结。
        if (paused) {
            Thread self = Thread.currentThread();
            waiters.add(self);
            try {
                while (paused && System.currentTimeMillis() >= blockUntil) {
                    try { Thread.sleep(80); }
                    catch (InterruptedException e) { /* 终止时靠 blockUntil 判定 */ }
                }
            } finally { waiters.remove(self); }
        }
        long now = System.currentTimeMillis();
        if (now < blockUntil) {
            throw new RuntimeException("用户已长按标记终止操作，"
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
                    if (refCount == 0 && !interruptedFlash && !paused) hide();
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

    /** 长按终止：拦截 60 秒、打断执行/等待线程、释放虚拟屏、显示已终止后消失。 */
    private static void interrupt() {
        blockUntil = System.currentTimeMillis() + BLOCK_MS;
        synchronized (ControlMarker.class) { refCount = 0; }
        interruptedFlash = true;
        paused = false;
        Thread t = execThread;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
        synchronized (waiters) {
            for (Thread w : waiters) {
                try { w.interrupt(); } catch (Throwable ignored) {}
            }
        }
        final Context ctx = app;
        new Thread(new Runnable() {
            public void run() {
                try { if (ctx != null) VirtualDisplayManager.release(ctx); }
                catch (Throwable ignored) {}
            }
        }, "marker-interrupt").start();
        Log.i(TAG, "用户长按标记终止，拦截新任务 60 秒");
        if (view != null) view.refreshState();
        if (ctx != null) {
            Toast.makeText(ctx, "已终止", Toast.LENGTH_SHORT).show();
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
        if (paused) return true;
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
                params.gravity = Gravity.TOP | Gravity.START;
                int sw = app.getResources().getDisplayMetrics().widthPixels;
                params.x = Math.max(dp(8), sw - dp(56) - dp(8));
                params.y = dp(36);
                view.setContentDescription("智能体正在操控，双击暂停，暂停时单击恢复、长按终止");
                wm.addView(view, params);
            }
            view.setVisibility(View.VISIBLE);
            view.refreshState();
            startAnim();
        } catch (Throwable e) {
            Log.i(TAG, "标记显示失败 " + e);
        }
    }

    private static void hide() {
        try {
            if (paused) return;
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
        private boolean longPressed;
        private final Runnable longPressRun = new Runnable() {
            public void run() {
                if (dragged || !paused) return;
                longPressed = true;
                lastTapAt = 0;
                try { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); }
                catch (Throwable ignored) {}
                interrupt();
                refreshState();
            }
        };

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
            boolean shouldRun = live && !paused
                    && getVisibility() == View.VISIBLE;
            if (shouldRun && !webRunning) {
                web.onResume();
                webRunning = true;
            } else if (!shouldRun && webRunning) {
                web.onPause();
                webRunning = false;
            }
            pauseLabel.setText(interruptedFlash ? "已终止" : "暂停");
            pauseLabel.setVisibility((paused || interruptedFlash)
                    ? View.VISIBLE : View.GONE);
            setAlpha(interruptedFlash ? 0.35f : (live ? 1f : 0.45f));
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            return true;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int sw = getResources().getDisplayMetrics().widthPixels;
            int sh = getResources().getDisplayMetrics().heightPixels;
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX(); downY = e.getRawY();
                    startX = params.x; startY = params.y;
                    downAt = System.currentTimeMillis();
                    dragged = false;
                    longPressed = false;
                    MAIN.removeCallbacks(longPressRun);
                    MAIN.postDelayed(longPressRun, 600);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downX;
                    float dy = e.getRawY() - downY;
                    if (Math.abs(dx) > dp(4) || Math.abs(dy) > dp(4)) {
                        if (!dragged) MAIN.removeCallbacks(longPressRun);
                        dragged = true;
                    }
                    if (dragged) {
                        // 跟手：每次移动都更新，钳制在屏幕内，不跳
                        params.x = Math.max(0, Math.min(sw - dp(56),
                                startX + Math.round(dx)));
                        params.y = Math.max(0, Math.min(sh - dp(56),
                                startY + Math.round(dy)));
                        try { wm.updateViewLayout(this, params); }
                        catch (Throwable ignored) {}
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    MAIN.removeCallbacks(longPressRun);
                    long now = System.currentTimeMillis();
                    if (dragged) {
                        // 松手贴边：贴最近的左右边，y 不动
                        int center = params.x + dp(28);
                        params.x = center < sw / 2 ? dp(8) : sw - dp(56) - dp(8);
                        try { wm.updateViewLayout(this, params); }
                        catch (Throwable ignored) {}
                        lastTapAt = 0;
                    } else if (!longPressed
                            && e.getAction() == MotionEvent.ACTION_UP
                            && now - downAt < 500) {
                        if (paused) {
                            // 暂停中单击恢复继续
                            lastTapAt = 0;
                            paused = false;
                            Log.i(TAG, "暂停中单击恢复");
                            refreshState();
                            MAIN.postDelayed(new Runnable() {
                                public void run() {
                                    synchronized (ControlMarker.class) {
                                        if (refCount == 0 && !paused
                                                && !interruptedFlash) hide();
                                    }
                                }
                            }, 1200);
                        } else if (now - lastTapAt < 350) {
                            // 运行中双击真暂停；单击不触发
                            lastTapAt = 0;
                            paused = true;
                            Log.i(TAG, "双击暂停");
                            refreshState();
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
