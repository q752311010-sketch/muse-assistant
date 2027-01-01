package com.jj.museagent.next;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.RectF;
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

import java.util.Random;

import com.jj.museagent.VirtualDisplayManager;

/**
 * 操控动态标记（JJ 2027-01-01）：智能体操控手机时屏幕角落显示小标记。
 * - 明显但小（44dp）、不挡视线，可拖动到任意位置；
 * - 动态：七彩流动魔法球+周边七彩光晕，色相/转速/脉冲随机变化，表示正在操控；
 * - 卡住/掉线就不动：执行线程死亡、中转由连变断、或单任务超 190 秒，
 *   动画冻结变灰，用户一眼看出异常；
 * - 点标记随时中断：拦截当前后续任务 60 秒、打断执行线程、释放虚拟屏，
 *   标记变红方块后消失。只读查询（status 等）不显示、不拦截。
 * 入口：TaskExecutor.execute 的 smali 注入 begin/end（覆盖中转/局域网/MCP
 * 全部通道）+ NextMcp 的 NextFeatures 工具 begin/end。引用计数支持嵌套。
 */
public final class ControlMarker {
    private ControlMarker() {}

    private static final String TAG = "ControlMarker";
    private static final int PURPLE = 0xFF5546D8;
    private static final int GREY = 0xFF9A9AA3;
    private static final int RED = 0xFFE53935;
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
    private static WindowManager.LayoutParams params;
    private static int refCount;
    private static final ThreadLocal<Integer> LOCAL_COUNT = new ThreadLocal<Integer>();
    private static volatile long blockUntil;
    private static volatile long activeSince;
    private static volatile long lastBeat;
    private static volatile Thread execThread;
    private static volatile boolean relayWasConnected;
    private static volatile boolean interruptedFlash;
    private static float phase;
    private static boolean animRunning;
    private static final Random RAND = new Random();
    private static float hueShift = RAND.nextFloat() * 360f;
    private static float speed = 12f;
    private static float targetSpeed = 12f;
    private static float pulseAmp = 0.3f;
    private static long nextRandomAt;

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
        if (view != null) view.invalidate();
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
                        dp(44), dp(44), type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                        android.graphics.PixelFormat.TRANSLUCENT);
                params.gravity = Gravity.TOP | Gravity.END;
                params.x = dp(8);
                params.y = dp(40);
                view.setContentDescription("智能体正在操控，点按中断");
                wm.addView(view, params);
            }
            view.setVisibility(View.VISIBLE);
            startAnim();
        } catch (Throwable e) {
            Log.i(TAG, "标记显示失败 " + e);
        }
    }

    private static void hide() {
        try {
            if (view != null) view.setVisibility(View.GONE);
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
                if (alive() && !interruptedFlash) {
                    long now = System.currentTimeMillis();
                    if (now >= nextRandomAt) {
                        // 随机动态：转速（含偶尔反向）、色相漂移、脉冲幅度随机换
                        targetSpeed = 6f + RAND.nextFloat() * 24f;
                        if (RAND.nextInt(6) == 0) targetSpeed = -targetSpeed;
                        pulseAmp = 0.15f + RAND.nextFloat() * 0.4f;
                        nextRandomAt = now + 400 + RAND.nextInt(900);
                    }
                    speed += (targetSpeed - speed) * 0.12f;
                    phase = (phase + speed + 360f) % 360f;
                    hueShift = (hueShift + Math.abs(speed) * 0.55f
                            + RAND.nextFloat() * 2f) % 360f;
                }
                view.invalidate();
                MAIN.postDelayed(this, 50);
            }
        });
    }

    private static final class MarkerView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float downX, downY;
        private int startX, startY;
        private long downAt;
        private boolean dragged;

        MarkerView(Context ctx) { super(ctx); }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(cx, cy) - dp(3);
            // 白底圆 + 阴影感描边，小但明显
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xF2FFFFFF);
            c.drawCircle(cx, cy, r, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(0x22000000);
            c.drawCircle(cx, cy, r, paint);

            if (interruptedFlash) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(RED);
                float s = dp(7);
                c.drawRect(cx - s, cy - s, cx + s, cy + s, paint);
                return;
            }
            boolean live = alive();
            if (!live) {
                // 卡住/掉线：冻结变灰（phase 不再推进）
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(3.5f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setColor(GREY);
                RectF arc = new RectF(cx - r + dp(4), cy - r + dp(4),
                        cx + r - dp(4), cy + r - dp(4));
                c.drawArc(arc, phase, 250f, false, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawCircle(cx, cy, dp(3.6f), paint);
                return;
            }
            // 七彩流动魔法球：彩虹色相环随 hueShift 随机漂移，整体随 phase 旋转
            int[] colors = new int[13];
            for (int i = 0; i < 13; i++) {
                float hue = (hueShift + i * 30f) % 360f;
                colors[i] = Color.HSVToColor(new float[]{hue, 0.85f, 1f});
            }
            // 周边七彩光晕：多层彩虹弧段绕球流动，越外越淡，半径随脉冲呼吸
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            for (int layer = 0; layer < 3; layer++) {
                float hr = r - dp(1.5f) - layer * dp(2.2f);
                paint.setStrokeWidth(dp(3.2f - layer * 0.7f));
                for (int i = 0; i < 12; i++) {
                    float hue = (hueShift + i * 30f + layer * 18f) % 360f;
                    int col = Color.HSVToColor(new float[]{hue, 0.9f, 1f});
                    paint.setColor((col & 0x00FFFFFF)
                            | ((150 - layer * 45) << 24));
                    RectF halo = new RectF(cx - hr, cy - hr, cx + hr, cy + hr);
                    float start = phase * (layer % 2 == 0 ? 1f : -0.7f)
                            + i * 30f + layer * 12f;
                    c.drawArc(halo, start, 24f, false, paint);
                }
            }
            SweepGradient grad = new SweepGradient(cx, cy, colors, null);
            Matrix m = new Matrix();
            m.setRotate(phase, cx, cy);
            grad.setLocalMatrix(m);
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(grad);
            float breathe = 1f - pulseAmp * 0.18f
                    + pulseAmp * 0.18f * (float) Math.sin(Math.toRadians(phase * 2f));
            c.drawCircle(cx, cy, (r - dp(7)) * breathe, paint);
            paint.setShader(null);
            // 高光点随旋转漂移，魔法球质感
            double ha = Math.toRadians(phase * 1.7f);
            paint.setColor(0xCCFFFFFF);
            c.drawCircle(cx + (float) Math.cos(ha) * r * 0.42f,
                    cy + (float) Math.sin(ha) * r * 0.42f, dp(2.6f), paint);
            // 中心白点脉冲
            double pulse = 0.75 + pulseAmp
                    * Math.sin(Math.toRadians(phase * 2f + hueShift));
            paint.setColor(0xF2FFFFFF);
            c.drawCircle(cx, cy, (float) (dp(4f) * pulse), paint);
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
                        // gravity=TOP|END：x 向左为正
                        params.x = Math.max(0, startX - Math.round(dx));
                        params.y = Math.max(0, startY + Math.round(dy));
                        try { wm.updateViewLayout(this, params); }
                        catch (Throwable ignored) {}
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (!dragged
                            && System.currentTimeMillis() - downAt < 500) {
                        interrupt();
                    }
                    return true;
                default:
                    return super.onTouchEvent(e);
            }
        }
    }
}
