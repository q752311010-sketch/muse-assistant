package com.jj.musebrowser;

/*
 * Muse 助手 0.6.5 后台浏览器：完整 Chromium 内核（Cefrium 0.23.0 / Chromium
 * 158.0.8127.18），不是系统 WebView。离屏渲染（CefriumBrowser(w,h) 无
 * Activity/Surface），不占主屏、不占虚拟屏。
 *
 * 入口（NextFeatures.browserCall 反射约定）：
 *   public static String open(Context, JSONObject args)
 *     args: url(必填), timeout_ms(默认30000), width(默认1080), height(默认1920),
 *           screenshot(bool,默认false), text_limit(默认20000), close_after(bool,默认false)
 *     返回 {"ok":true,"engine":"cefrium","chromium":"158...","url":..,"title":..,
 *           "text":..,"progress":100[,"screenshot_png_base64":..]}
 *   public static String status(Context)
 *     返回 {"ok":true,"engine_present":bool,"initialized":bool,...}
 *
 * 为什么反射调用 Cefrium 而不是直接 import：
 *   Cefrium 类文件 major version 69（JDK 25），本机 JDK17 javac 无法引用
 *   （实测 bad class file: version 69.0, should be 61.0）；且引擎 dex 未合并
 *   进 APK 时，本类仍可随普通 classes2.dex 发布并明确返回 engine_missing，
 *   不会因 NoClassDefFoundError 拖垮功能层。反射调用的 API 与 Cefrium
 *   0.23.0 classes.jar 实测签名一致（javap 核对，见 cefrium-eval 报告）：
 *     Cefrium.initialize(Context):boolean / isInitialized() / VERSION /
 *       CHROMIUM_VERSION / diagnostics(Context)
 *     CefriumBrowser(int,int) / loadUrl(String) / getUrl() / getTitle() /
 *       getProgress() / evaluateJavaScript(String, ValueCallback<String>) /
 *       captureBitmap(BitmapCallback) / close() / liveBrowserCount()
 *
 * 前提（缺一不可，见评估报告整合清单）：
 *   1. 引擎 dex（Cefrium+Chromium+androidx 依赖+R 类）已合并进 APK；
 *   2. lib/arm64-v8a/libcef.so + assets/*.pak/icudtl.dat + 合并后
 *      resources.arsc/res 已进 APK；
 *   3. Manifest 已合并 Cefrium 组件（45 service/1 activity/2 provider/
 *      meta-data/appComponentFactory/zygotePreloadName）；
 *   4. 设备 API >= 29（低于 29 Cefrium 只回退系统 WebView，本类直接报错，
 *      不冒充完整 Chromium）。车机 Android 9(API28) 因此无此浏览器。
 *
 * 线程：open() 会阻塞等待加载，必须在工作线程调用（MCP/task 线程即可）；
 *   所有 Cefrium 调用切到主线程执行（Chromium UI 线程）。
 * 登录态：默认 profile 持久化（Cefrium 默认数据目录），多次 open 共享
 *   同一浏览器实例与 cookie；close_after=true 才关。
 */
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.widget.FrameLayout;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.ValueCallback;
import android.widget.Toast;
import java.io.File;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class Engine {
    private Engine() {}

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Object browser; // com.cefrium.CefriumBrowser
    private static Class<?> browserCls;
    private static Class<?> cefriumCls;
    private static volatile String lastError;
    // 主线程读到的最近快照：status 主线程超时/繁忙时兜底返回，避免在工作线程
    // 直调 getUrl/getTitle（Cefrium 要求 UI 线程，旧版 status 就是这么崩的）。
    private static volatile String lastUrl = "";
    private static volatile String lastTitle = "";
    private static volatile int lastProgress = 0;
    private static volatile Object fgBrowser; // 前台界面浏览器（与后台离屏实例分开，共享 profile/登录态）
    // 离屏帧缓存：Cefrium OSR 只有注册 RenderHandler 后才产帧回调
    // onPaint；没注册时 captureBitmap 的 mPendingCapture 永远等不到帧
    // （2027-01-01 真机截图超时主因）。注册后缓存最近帧，截图直接用。
    private static volatile Bitmap lastFrame;
    private static volatile long lastFrameAt;
    private static volatile long frameCount;
    private static volatile boolean renderHandlerSet;

    private static void ensureRenderHandler() {
        if (renderHandlerSet || browser == null) return;
        try {
            final Class<?> rhCls = Class.forName("com.cefrium.CefriumRenderHandler");
            Object rh = Proxy.newProxyInstance(rhCls.getClassLoader(),
                    new Class<?>[]{rhCls}, new InvocationHandler() {
                        @Override public Object invoke(Object proxy, Method m, Object[] a) {
                            if ("onPaint".equals(m.getName()) && a != null && a.length == 3) {
                                try {
                                    int w = ((Number) a[0]).intValue();
                                    int h = ((Number) a[1]).intValue();
                                    java.nio.ByteBuffer buf = (java.nio.ByteBuffer) a[2];
                                    if (w > 0 && h > 0 && buf != null
                                            && buf.capacity() >= w * h * 4) {
                                        Bitmap bmp = Bitmap.createBitmap(w, h,
                                                Bitmap.Config.ARGB_8888);
                                        buf.rewind();
                                        bmp.copyPixelsFromBuffer(buf);
                                        lastFrame = bmp;
                                        lastFrameAt = System.currentTimeMillis();
                                        frameCount++;
                                    }
                                } catch (Throwable ignored) {}
                            }
                            Class<?> rt = m.getReturnType();
                            if (rt == boolean.class) return Boolean.FALSE;
                            if (rt == int.class) return Integer.valueOf(0);
                            if (rt == long.class) return Long.valueOf(0);
                            if (rt == float.class) return Float.valueOf(0);
                            if (rt == double.class) return Double.valueOf(0);
                            return null;
                        }
                    });
            invoke(browser, "setRenderHandler", new Class<?>[]{rhCls}, rh);
            renderHandlerSet = true;
        } catch (Throwable t) {
            lastError = "setRenderHandler failed: " + unwrap(t);
        }
    }
    // 前台模式：默认手机版（手机 UA+正常缩放，登录框不变形）；
    // 电脑版=桌面 UA+缩小缩放适配手机宽，扫码登录等桌面站功能靠它。
    private static final String UA_MOBILE =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
        + "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final String UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
        + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static volatile boolean fgDesktop = false;

    // -------------------------------------------------------------- 入口

    public static String status(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("engine", "cefrium");
            o.put("sdk_int", Build.VERSION.SDK_INT);
            o.put("min_sdk_for_engine", 29);
            Class<?> c = loadCefrium();
            o.put("engine_present", c != null);
            if (c == null) {
                o.put("ok", true);
                o.put("initialized", false);
                o.put("error", "engine_missing: 浏览器核心模块内引擎缺失");
                return o.toString();
            }
            o.put("cefrium_version", String.valueOf(c.getField("VERSION").get(null)));
            o.put("chromium_version", String.valueOf(c.getField("CHROMIUM_VERSION").get(null)));
            // isInitialized/liveBrowserCount/getUrl/getTitle/getProgress 全部
            // 切主线程一次读完（旧版在 MCP 工作线程直调 getUrl/getTitle 会抛
            // CalledFromWrongThread 类异常，browser_status 因此不可用）。
            // 主线程 5 秒无响应则返回最近快照 + stale 标记，不阻塞、不崩。
            final JSONObject snap = new JSONObject();
            boolean onMain = false;
            try {
                runOnMain(new Runnable() {
                    @Override public void run() {
                        try {
                            snap.put("initialized", Boolean.TRUE.equals(
                                    cefriumCls.getMethod("isInitialized").invoke(null)));
                            if (browserCls != null) {
                                snap.put("live_browsers", browserCls
                                        .getMethod("liveBrowserCount").invoke(null));
                            }
                            Object b = browser;
                            if (b != null) {
                                Object u = invoke(b, "getUrl");
                                Object t = invoke(b, "getTitle");
                                Object p = invoke(b, "getProgress");
                                // 实测 Cefrium getUrl/getTitle 恒空，以 open/eval
                                // 的 JS location/title 缓存为准，不被空值覆盖。
                                if (u != null && !String.valueOf(u).isEmpty())
                                    lastUrl = String.valueOf(u);
                                if (t != null && !String.valueOf(t).isEmpty())
                                    lastTitle = String.valueOf(t);
                                lastProgress = p instanceof Number
                                        ? ((Number) p).intValue() : 0;
                                snap.put("url", lastUrl);
                                snap.put("title", lastTitle);
                                snap.put("progress", lastProgress);
                            }
                        } catch (Throwable t) {
                            throw new RuntimeException(unwrap(t));
                        }
                    }
                }, 5000);
                onMain = true;
            } catch (Throwable t) {
                o.put("status_warning", "主线程读取超时/失败，返回最近快照: " + unwrap(t));
            }
            if (onMain) {
                java.util.Iterator<String> keys = snap.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    o.put(k, snap.opt(k));
                }
                if (!o.has("initialized")) o.put("initialized", false);
            } else {
                o.put("initialized", browser != null);
                o.put("stale", true);
                if (browser != null) {
                    o.put("url", lastUrl);
                    o.put("title", lastTitle);
                    o.put("progress", lastProgress);
                }
            }
            if (lastError != null) o.put("last_error", lastError);
            o.put("frames", frameCount);
            o.put("ok", true);
        } catch (Throwable t) {
            putErr(o, t);
        }
        return o.toString();
    }

    public static synchronized String open(Context ctx, JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                throw new IllegalStateException("browser_open 必须在工作线程调用（会阻塞等待加载）");
            }
            if (Build.VERSION.SDK_INT < 29) {
                throw new IllegalStateException("完整 Chromium 引擎需 API>=29，当前 API="
                        + Build.VERSION.SDK_INT + "（不回退 WebView 冒充）");
            }
            String url = args == null ? "" : args.optString("url", "").trim();
            if (url.isEmpty()) throw new IllegalArgumentException("缺少 url");
            if (!url.contains("://")) url = "https://" + url;
            long timeoutMs = clamp(args.optLong("timeout_ms", 30000), 3000, 120000);
            int width = (int) clamp(args.optInt("width", 1080), 320, 2560);
            int height = (int) clamp(args.optInt("height", 1920), 320, 4096);
            int textLimit = (int) clamp(args.optInt("text_limit", 20000), 0, 200000);
            boolean wantShot = args.optBoolean("screenshot", false);
            boolean closeAfter = args.optBoolean("close_after", false);

            Class<?> cef = loadCefrium();
            if (cef == null) {
                throw new IllegalStateException("engine_missing: 浏览器核心模块内引擎缺失");
            }
            final Context app = ctx.getApplicationContext();
            final String fUrl = url;
            final int fW = width, fH = height;

            // 初始化 + 建浏览器 + 加载，全部主线程。总时长以 timeoutMs 为界，
            // 不再叠加多轮等待（旧版 getUrl 恒空 -> 等满两轮+eval，远超
            // 助手 IPC 等待，报调用无回；2027-01-01 真机实测）。
            long deadline = System.currentTimeMillis() + timeoutMs;
            runOnMain(new Runnable() {
                @Override public void run() {
                    try {
                        Boolean inited = (Boolean) cefriumCls
                                .getMethod("initialize", Context.class).invoke(null, app);
                        if (!Boolean.TRUE.equals(inited)
                                && !Boolean.TRUE.equals(cefriumCls
                                        .getMethod("isInitialized").invoke(null))) {
                            throw new IllegalStateException("Cefrium.initialize 返回 false");
                        }
                        if (browser == null
                                || Boolean.TRUE.equals(invoke(browser, "isClosed"))) {
                            browser = browserCls.getConstructor(int.class, int.class)
                                    .newInstance(fW, fH);
                            renderHandlerSet = false;
                            lastFrame = null;
                        } else {
                            invoke(browser, "setSize", new Class<?>[]{int.class, int.class},
                                    fW, fH);
                        }
                        // 离屏实例默认页面不可见：Chromium 节流渲染/rAF，
                        // 抖音等 SPA 不水合（innerText 空）、不产帧，
                        // captureBitmap 等 onPaint 永远等不到（2027-01-01
                        // 真机截图超时根因之一）。设可见+静音再加载。
                        try { invoke(browser, "setPageVisible",
                                new Class<?>[]{boolean.class}, true); }
                        catch (Throwable ignored) {}
                        try { invoke(browser, "setAudioMuted",
                                new Class<?>[]{boolean.class}, true); }
                        catch (Throwable ignored) {}
                        ensureRenderHandler();
                        invoke(browser, "loadUrl", new Class<?>[]{String.class}, fUrl);
                    } catch (Throwable t) {
                        throw new RuntimeException(unwrap(t));
                    }
                }
            }, Math.max(5000, deadline - System.currentTimeMillis()));

            int progress = 0;
            String curUrl = "";
            String curTitle = "";
            boolean retried = false;
            long loadStart = System.currentTimeMillis();
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(400);
                Object p = callOnMainOr("getProgress", 2000, Integer.valueOf(progress));
                progress = p instanceof Number ? ((Number) p).intValue() : progress;
                lastProgress = progress;
                // 以 JS location.href 为准（getUrl 实测恒空）
                try {
                    String raw = evalJs("(function(){return JSON.stringify("
                            + "{url:location.href,title:document.title});})()", 3000);
                    JSONObject pg = new JSONObject(raw);
                    curUrl = pg.optString("url", curUrl);
                    curTitle = pg.optString("title", curTitle);
                } catch (Throwable ignored) {}
                if (!curUrl.isEmpty() && !"about:blank".equals(curUrl)
                        && progress >= 100) break;
                if (!retried && "about:blank".equals(curUrl)
                        && System.currentTimeMillis() - loadStart > 8000
                        && deadline - System.currentTimeMillis() > 8000) {
                    retried = true;
                    final String retryUrl = url;
                    try { runOnMain(new Runnable(){ public void run(){
                        try { invoke(browser, "loadUrl",
                                new Class<?>[]{String.class}, retryUrl); }
                        catch (Throwable ignored) {}
                    }}, 3000); } catch (Throwable ignored) {}
                }
            }
            boolean loaded = !curUrl.isEmpty()
                    && !"about:blank".equals(curUrl) && progress >= 100;
            // SPA 水合等待：progress=100 时抖音等页面正文可能还没渲染
            // （innerText 空）。要截图/正文时最多再等 6 秒轮询正文长度，
            // 期间 eval 活动也防小米冻结渲染子进程。
            if (loaded && (wantShot || textLimit > 0)) {
                long renderDeadline = System.currentTimeMillis() + 6000;
                while (System.currentTimeMillis() < renderDeadline) {
                    try {
                        String raw = evalJs("(function(){return JSON.stringify("
                                + "{n:(document.body?document.body.innerText:'').length,"
                                + "c:document.body?document.body.childElementCount:0,"
                                + "v:document.visibilityState});})()", 3000);
                        JSONObject pg = new JSONObject(raw);
                        if (pg.optInt("n", 0) > 0 || pg.optInt("c", 0) > 3) break;
                    } catch (Throwable ignored) { break; }
                    Thread.sleep(600);
                }
            }
            if (!curUrl.isEmpty()) lastUrl = curUrl;
            if (!curTitle.isEmpty()) lastTitle = curTitle;
            o.put("url", curUrl);
            o.put("title", curTitle);
            o.put("progress", progress);
            o.put("loaded", loaded);

            if (textLimit > 0 && loaded) {
                String js = "(function(){try{return JSON.stringify({title:document.title,"
                        + "url:location.href,text:(document.body?document.body.innerText:'')"
                        + ".slice(0," + textLimit + ")});}catch(e){return 'ERR:'+e;}})()";
                try {
                    String raw = evalJs(js, 6000);
                    String text = raw;
                    try {
                        JSONObject page = new JSONObject(raw);
                        text = page.optString("text", raw);
                        if (page.has("title")) {
                            o.put("title", page.optString("title"));
                            lastTitle = page.optString("title");
                        }
                        if (page.has("url")) {
                            o.put("url", page.optString("url"));
                            lastUrl = page.optString("url");
                        }
                    } catch (Exception notJson) { /* raw 即文本 */ }
                    o.put("text", text == null ? "" : text);
                } catch (Throwable e) {
                    o.put("text_error", String.valueOf(unwrap(e)));
                }
            }

            if (wantShot) {
                String b64 = capturePngBase64(Math.min(timeoutMs, 15000));
                if (b64 != null) o.put("screenshot_png_base64", b64);
                else o.put("screenshot_error", "captureBitmap 超时或返回空 frames="
                        + frameCount + " last_frame_age_ms="
                        + (lastFrameAt == 0 ? -1
                           : System.currentTimeMillis() - lastFrameAt));
                o.put("frames", frameCount);
            }

            if (closeAfter) {
                runOnMain(new Runnable() {
                    @Override public void run() {
                        try { if (browser != null) invoke(browser, "close"); }
                        catch (Throwable ignored) {}
                        browser = null;
                    }
                }, 5000);
            }

            o.put("engine", "cefrium");
            o.put("chromium_version",
                    String.valueOf(cef.getField("CHROMIUM_VERSION").get(null)));
            o.put("ok", true);
            lastError = null;
        } catch (Throwable t) {
            lastError = String.valueOf(unwrap(t));
            putErr(o, t);
        }
        return o.toString();
    }

    /** 在当前页面执行 JS（抖音代管 com.jj.douyinagent 经 IPC 调用）。
     *  args: js(必填), timeout_ms(默认15000)。返回 {ok,result}。
     *  页面没打开时报错，不自动开新页（防重复开关浏览器）。 */
    public static synchronized String eval(Context ctx, JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            if (browser == null) throw new IllegalStateException("no_page: 先 open 打开页面");
            String js = args == null ? "" : args.optString("js", "");
            if (js.isEmpty()) throw new IllegalArgumentException("缺少 js");
            long timeoutMs = clamp(args.optLong("timeout_ms", 15000), 3000, 60000);
            String r = evalJs(js, timeoutMs);
            o.put("ok", true);
            o.put("result", r == null ? "" : r);
            Object u = callOnMainOr("getUrl", 3000, lastUrl);
            o.put("url", u == null ? lastUrl : String.valueOf(u));
        } catch (Throwable t) {
            putErr(o, t);
        }
        return o.toString();
    }


    // -------------------------------------------------------------- 前台界面

    public static String lastUrl() { return lastUrl; }
    public static String lastTitle() { return lastTitle; }

    /** 前台打开：主线程调用，返回可加入 Activity 的容器。url 为空用上次页面。 */
    public static FrameLayout openForeground(Activity act, String url) throws Exception {
        Class<?> cef = loadCefrium();
        if (cef == null) throw new IllegalStateException("engine_missing");
        Boolean inited = (Boolean) cef.getMethod("initialize", Context.class)
                .invoke(null, act.getApplicationContext());
        if (!Boolean.TRUE.equals(inited)
                && !Boolean.TRUE.equals(cef.getMethod("isInitialized").invoke(null))) {
            throw new IllegalStateException("Cefrium.initialize 返回 false");
        }
        if (fgBrowser == null || Boolean.TRUE.equals(invoke(fgBrowser, "isClosed"))) {
            fgBrowser = browserCls.getMethod("createWithSurface", Activity.class)
                    .invoke(null, act);
        }
        FrameLayout container = (FrameLayout) invoke(fgBrowser, "getSurfaceContainer");
        if (container == null) throw new IllegalStateException("getSurfaceContainer 返回空");
        String target = url == null ? "" : url.trim();
        if ("null".equals(target)) target = "";
        if (target.isEmpty()) target = lastUrl;
        if (target.isEmpty() || "null".equals(target)) target = "https://www.bing.com";
        if (!target.contains("://")) target = "https://" + target;
        fgDesktop = prefs(act).getBoolean("desktop", false);
        applyFgMode();
        hookFgHistory(act);
        hookFgDownload(act);
        invoke(fgBrowser, "setPageVisible", new Class<?>[]{boolean.class}, true);
        // 前台必须有声：后台实例为防打扰设了静音，前台打开时明确解除，
        // 否则网页视频播放无声（JJ 2027-01-01 实测）。
        try { invoke(fgBrowser, "setAudioMuted", new Class<?>[]{boolean.class}, false); }
        catch (Throwable ignored) {}
        if (!target.equals(lastUrl)) {
            invoke(fgBrowser, "loadUrl", new Class<?>[]{String.class}, target);
            lastUrl = target;
        }
        recordHistory(act, target, "");
        return container;
    }

    private static volatile Context fgCtx;
    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences("browser_fg", Context.MODE_PRIVATE);
    }
    private static void applyFgMode() {
        if (fgBrowser == null) return;
        try {
            invoke(fgBrowser, "setUserAgentOverride", new Class<?>[]{String.class},
                    fgDesktop ? UA_DESKTOP : UA_MOBILE);
            // 电脑版缩小到手机宽内完整显示（登录框不裁切）；手机版正常大小
            invoke(fgBrowser, "setZoomLevel", new Class<?>[]{double.class},
                    fgDesktop ? -4.0 : 0.0);
            invoke(fgBrowser, "setPinchToZoomEnabled", new Class<?>[]{boolean.class}, true);
        } catch (Throwable ignored) {}
    }
    public static boolean fgIsDesktop() { return fgDesktop; }
    /** 切换电脑版/手机版：换 UA+缩放后重载当前页 1 次。 */
    public static void fgSetDesktop(Context ctx, boolean desktop) {
        fgDesktop = desktop;
        prefs(ctx).edit().putBoolean("desktop", desktop).apply();
        applyFgMode();
        fgCall("reload");
    }
    /** 前台页面执行 JS（扫码登录点「登录/扫码登录」用，用户主动触发）。 */
    public static void fgEval(String js) {
        if (fgBrowser == null || js == null) return;
        try { invoke(fgBrowser, "evaluateJavaScript", new Class<?>[]{String.class}, js); }
        catch (Throwable ignored) {}
    }
    /** 前台页面执行 JS 并回调结果（Cookie 读取/密码抓取填充用）。主线程调用。 */
    public static void fgEval(String js, final ValueCallback<String> cb) {
        if (fgBrowser == null || js == null) {
            if (cb != null) cb.onReceiveValue("");
            return;
        }
        try {
            ValueCallback<String> wrap = new ValueCallback<String>() {
                public void onReceiveValue(String v) {
                    String out = v == null ? "" : v;
                    if (out.length() >= 2 && out.charAt(0) == '"') {
                        try {
                            out = new JSONObject("{\"v\":" + out + "}")
                                    .optString("v", out);
                        } catch (Throwable ignored) {}
                    }
                    if (cb != null) cb.onReceiveValue(out);
                }
            };
            invoke(fgBrowser, "evaluateJavaScript",
                    new Class<?>[]{String.class, ValueCallback.class}, js, wrap);
        } catch (Throwable t) {
            if (cb != null) cb.onReceiveValue("");
        }
    }
    /** 完整读取 Cookie（含 HttpOnly，Cefrium getCookies）。回调 header 字符串。 */
    public static void fgGetCookies(final String url,
            final ValueCallback<String> cb) {
        final Object b = fgBrowser != null ? fgBrowser : browser;
        if (b == null) { if (cb != null) cb.onReceiveValue(""); return; }
        try {
            Class<?> cc = Class.forName(
                    "com.cefrium.CefriumBrowser$CookieCallback");
            Object proxy = Proxy.newProxyInstance(cc.getClassLoader(),
                    new Class<?>[]{cc}, new InvocationHandler() {
                        public Object invoke(Object px, Method m, Object[] a) {
                            if ("onCookies".equals(m.getName()) && a != null
                                    && a.length > 0) {
                                StringBuilder sb = new StringBuilder();
                                try {
                                    java.util.List<?> list =
                                            (java.util.List<?>) a[0];
                                    if (list != null) for (Object c : list) {
                                        if (sb.length() > 0) sb.append("; ");
                                        sb.append(c.getClass().getField("name").get(c))
                                          .append('=')
                                          .append(c.getClass().getField("value").get(c));
                                    }
                                } catch (Throwable ignored) {}
                                if (cb != null) cb.onReceiveValue(sb.toString());
                            }
                            return null;
                        }
                    });
            invoke(b, "getCookies", new Class<?>[]{String.class, cc},
                    url == null || url.isEmpty() ? lastUrl : url, proxy);
        } catch (Throwable t) {
            if (cb != null) cb.onReceiveValue("");
        }
    }

    /** IPC Cookie 自由调用：action=get/set/delete，url 默认当前页。
     *  get 返回完整 Cookie（含 HttpOnly）header + 明细；set 传 cookie 串或 name/value。 */
    public static synchronized String cookies(Context ctx, JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            final Object b = fgBrowser != null ? fgBrowser : browser;
            if (b == null) throw new IllegalStateException("no_browser: 先 open 打开页面");
            String action = args == null ? "get" : args.optString("action", "get");
            String url = args == null ? "" : args.optString("url", "");
            if (url.isEmpty()) url = lastUrl;
            o.put("url", url);
            if ("set".equals(action)) {
                String cookie = args.optString("cookie", "");
                int n = 0;
                if (!cookie.isEmpty()) {
                    for (String pair : cookie.split(";")) {
                        int eq = pair.indexOf('=');
                        if (eq <= 0) continue;
                        String name = pair.substring(0, eq).trim();
                        String value = pair.substring(eq + 1).trim();
                        if (name.isEmpty()) continue;
                        invoke(b, "setCookie",
                                new Class<?>[]{String.class, String.class, String.class},
                                url, name, value);
                        n++;
                    }
                } else if (!args.optString("name", "").isEmpty()) {
                    invoke(b, "setCookie",
                            new Class<?>[]{String.class, String.class, String.class},
                            url, args.optString("name"), args.optString("value", ""));
                    n = 1;
                }
                invoke(b, "flushCookies");
                o.put("ok", true); o.put("set", n);
            } else if ("delete".equals(action)) {
                invoke(b, "deleteCookies",
                        new Class<?>[]{String.class, String.class},
                        url, args.optString("name", ""));
                invoke(b, "flushCookies");
                o.put("ok", true);
            } else {
                final CountDownLatch latch = new CountDownLatch(1);
                final AtomicReference<String> header = new AtomicReference<>("");
                final AtomicReference<JSONArray> detail =
                        new AtomicReference<>(new JSONArray());
                final Class<?> cc = Class.forName(
                        "com.cefrium.CefriumBrowser$CookieCallback");
                final Object proxy = Proxy.newProxyInstance(cc.getClassLoader(),
                        new Class<?>[]{cc}, new InvocationHandler() {
                            public Object invoke(Object px, Method m, Object[] a) {
                                if ("onCookies".equals(m.getName()) && a != null
                                        && a.length > 0) {
                                    StringBuilder sb = new StringBuilder();
                                    JSONArray arr = new JSONArray();
                                    try {
                                        java.util.List<?> list =
                                                (java.util.List<?>) a[0];
                                        if (list != null) for (Object c : list) {
                                            String name = String.valueOf(
                                                    c.getClass().getField("name").get(c));
                                            String value = String.valueOf(
                                                    c.getClass().getField("value").get(c));
                                            if (sb.length() > 0) sb.append("; ");
                                            sb.append(name).append('=').append(value);
                                            JSONObject one = new JSONObject();
                                            one.put("name", name);
                                            one.put("value", value);
                                            one.put("domain", String.valueOf(
                                                    c.getClass().getField("domain").get(c)));
                                            one.put("path", String.valueOf(
                                                    c.getClass().getField("path").get(c)));
                                            one.put("secure", c.getClass()
                                                    .getField("secure").getBoolean(c));
                                            one.put("httpOnly", c.getClass()
                                                    .getField("httpOnly").getBoolean(c));
                                            arr.put(one);
                                        }
                                    } catch (Throwable ignored) {}
                                    header.set(sb.toString());
                                    detail.set(arr);
                                    latch.countDown();
                                }
                                return null;
                            }
                        });
                final String fUrl = url;
                MAIN.post(new Runnable() { public void run() {
                    try { invoke(b, "getCookies",
                            new Class<?>[]{String.class, cc}, fUrl, proxy); }
                    catch (Throwable t) { latch.countDown(); }
                }});
                latch.await(10, TimeUnit.SECONDS);
                o.put("ok", true);
                o.put("cookie", header.get());
                o.put("cookies", detail.get());
            }
        } catch (Throwable t) {
            putErr(o, t);
        }
        return o.toString();
    }

    /** 导入 Cookie 到当前站（Cefrium setCookie，含 HttpOnly 位置写入）。 */
    public static void fgSetCookie(String url, String name, String value) {
        if (fgBrowser == null) return;
        try {
            invoke(fgBrowser, "setCookie",
                    new Class<?>[]{String.class, String.class, String.class},
                    url, name, value);
            invoke(fgBrowser, "flushCookies");
        } catch (Throwable ignored) {}
    }
    public static void fgFlushCookies() {
        if (fgBrowser == null) return;
        try { invoke(fgBrowser, "flushCookies"); } catch (Throwable ignored) {}
    }
    private static void hookFgHistory(final Context ctx) {
        fgCtx = ctx.getApplicationContext();
        try {
            Class<?> urlL = Class.forName(
                    "com.cefrium.CefriumBrowser$OnUrlChangedListener");
            Object proxy = Proxy.newProxyInstance(urlL.getClassLoader(),
                    new Class<?>[]{urlL}, new InvocationHandler() {
                        public Object invoke(Object p, Method m, Object[] a) {
                            if ("onUrlChanged".equals(m.getName()) && a != null
                                    && a.length > 0 && a[0] != null) {
                                String u = String.valueOf(a[0]);
                                if (u.startsWith("http")) {
                                    lastUrl = u;
                                    recordHistory(ctx, u, lastTitle);
                                }
                            }
                            return null;
                        }
                    });
            invoke(fgBrowser, "setOnUrlChangedListener", new Class<?>[]{urlL}, proxy);
            Class<?> titleL = Class.forName(
                    "com.cefrium.CefriumBrowser$OnTitleChangedListener");
            Object tproxy = Proxy.newProxyInstance(titleL.getClassLoader(),
                    new Class<?>[]{titleL}, new InvocationHandler() {
                        public Object invoke(Object p, Method m, Object[] a) {
                            if ("onTitleChanged".equals(m.getName()) && a != null
                                    && a.length > 0 && a[0] != null) {
                                lastTitle = String.valueOf(a[0]);
                                if (lastUrl.startsWith("http"))
                                    recordHistory(ctx, lastUrl, lastTitle);
                            }
                            return null;
                        }
                    });
            invoke(fgBrowser, "setOnTitleChangedListener", new Class<?>[]{titleL}, tproxy);
        } catch (Throwable ignored) {}
    }
    /** 历史记录：最近 100 条，url\ttitle 每行一条，新的在前，同 url 去重。 */
    public static synchronized void recordHistory(Context ctx, String url, String title) {
        if (ctx == null || url == null || !url.startsWith("http")) return;
        try {
            java.util.List<String> lines = historyLines(ctx);
            String t = title == null ? "" : title.replace('\t', ' ').replace('\n', ' ');
            java.util.Iterator<String> it = lines.iterator();
            while (it.hasNext()) {
                String[] parts = it.next().split("\t", 2);
                if (parts[0].equals(url)) {
                    if (t.isEmpty() && parts.length > 1) t = parts[1];
                    it.remove();
                }
            }
            lines.add(0, url + "\t" + t);
            while (lines.size() > 100) lines.remove(lines.size() - 1);
            StringBuilder sb = new StringBuilder();
            for (String l : lines) sb.append(l).append('\n');
            prefs(ctx).edit().putString("history", sb.toString()).apply();
        } catch (Throwable ignored) {}
    }
    public static java.util.List<String> historyLines(Context ctx) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        String raw = prefs(ctx).getString("history", "");
        if (raw != null) for (String l : raw.split("\n"))
            if (!l.trim().isEmpty()) out.add(l);
        return out;
    }
    public static void fgClearHistory(Context ctx) {
        prefs(ctx).edit().remove("history").apply();
    }

    public static void fgLoad(String url) {
        if (fgBrowser == null || url == null) return;
        String target = url.trim();
        if (target.isEmpty()) return;
        if (!target.contains("://")) target = "https://" + target;
        try {
            invoke(fgBrowser, "loadUrl", new Class<?>[]{String.class}, target);
            lastUrl = target;
            if (fgCtx != null) recordHistory(fgCtx, target, "");
        } catch (Throwable ignored) {}
    }

    /** 嗅探媒体下载：走 Cefrium startDownload，handler 决定保存路径。 */
    public static void fgStartDownload(String url) {
        if (fgBrowser == null || url == null || url.isEmpty()) return;
        try { invoke(fgBrowser, "startDownload", new Class<?>[]{String.class}, url); }
        catch (Throwable ignored) {}
    }
    private static void hookFgDownload(final Context ctx) {
        try {
            Class<?> hCls = Class.forName(
                    "com.cefrium.CefriumBrowser$CefriumDownloadHandler");
            Object proxy = Proxy.newProxyInstance(hCls.getClassLoader(),
                    new Class<?>[]{hCls}, new InvocationHandler() {
                        public Object invoke(Object px, Method m, Object[] a) {
                            try {
                                if ("onBeforeDownload".equals(m.getName())
                                        && a != null && a.length >= 2) {
                                    String name = String.valueOf(
                                            a[0].getClass().getMethod("getSuggestedName")
                                                    .invoke(a[0]));
                                    if (name == null || name.isEmpty()
                                            || "null".equals(name)) {
                                        name = "download-" + System.currentTimeMillis();
                                    }
                                    name = name.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
                                    File dir = new File(ctx.getExternalFilesDir(null),
                                            "Downloads");
                                    dir.mkdirs();
                                    File out = new File(dir, name);
                                    if (out.exists()) {
                                        int dot = name.lastIndexOf('.');
                                        String base = dot > 0 ? name.substring(0, dot) : name;
                                        String ext = dot > 0 ? name.substring(dot) : "";
                                        out = new File(dir, base + "-"
                                                + System.currentTimeMillis() + ext);
                                    }
                                    a[1].getClass().getMethod("allow", String.class)
                                            .invoke(a[1], out.getAbsolutePath());
                                } else if ("onDownloadUpdated".equals(m.getName())
                                        && a != null && a.length >= 1) {
                                    boolean done = Boolean.TRUE.equals(
                                            a[0].getClass().getMethod("isComplete")
                                                    .invoke(a[0]));
                                    if (done) {
                                        final String path = String.valueOf(
                                                a[0].getClass().getMethod("getFullPath")
                                                        .invoke(a[0]));
                                        MAIN.post(new Runnable() { public void run() {
                                            Toast.makeText(ctx.getApplicationContext(),
                                                    "下载完成：" + new File(path).getName(),
                                                    Toast.LENGTH_LONG).show();
                                        }});
                                    }
                                }
                            } catch (Throwable ignored) {}
                            return null;
                        }
                    });
            invoke(fgBrowser, "setDownloadHandler", new Class<?>[]{hCls}, proxy);
        } catch (Throwable ignored) {}
    }
    /** holder 高度变化（全屏/留空切换）后通知 Surface 按新尺寸重绘，避免拉伸。 */
    public static void fgInvalidate() { fgCall("invalidate"); }
    public static void fgBack() { fgCall("goBack"); }
    public static void fgForward() { fgCall("goForward"); }
    public static void fgReload() { fgCall("reload"); }
    public static void fgSetVisible(boolean v) {
        if (fgBrowser == null) return;
        try { invoke(fgBrowser, "setPageVisible", new Class<?>[]{boolean.class}, v); }
        catch (Throwable ignored) {}
        // 回到前台解除静音；退到后台静音防打扰
        try { invoke(fgBrowser, "setAudioMuted", new Class<?>[]{boolean.class}, !v); }
        catch (Throwable ignored) {}
    }
    public static int fgProgress() {
        if (fgBrowser == null) return 0;
        try {
            Object p = invoke(fgBrowser, "getProgress");
            return p instanceof Number ? ((Number) p).intValue() : 0;
        } catch (Throwable t) { return 0; }
    }
    private static void fgCall(String name) {
        if (fgBrowser == null) return;
        try { invoke(fgBrowser, name); } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------- 内部

    private static Class<?> loadCefrium() {
        if (cefriumCls != null) return cefriumCls;
        try {
            cefriumCls = Class.forName("com.cefrium.Cefrium");
            browserCls = Class.forName("com.cefrium.CefriumBrowser");
            return cefriumCls;
        } catch (Throwable t) {
            cefriumCls = null;
            browserCls = null;
            return null;
        }
    }

    private static Object invoke(Object target, String name) throws Exception {
        return target.getClass().getMethod(name).invoke(target);
    }

    private static Object invoke(Object target, String name, Class<?>[] sig, Object... a)
            throws Exception {
        return target.getClass().getMethod(name, sig).invoke(target, a);
    }

    /** 主线程读浏览器属性；超时/失败返回 fallback，不抛（轮询与 status 兜底用）。 */
    private static Object callOnMainOr(final String method, long timeoutMs, Object fallback) {
        final AtomicReference<Object> ref = new AtomicReference<Object>(fallback);
        try {
            runOnMain(new Runnable() {
                @Override public void run() {
                    try {
                        if (browser != null) ref.set(invoke(browser, method));
                    } catch (Throwable t) { throw new RuntimeException(unwrap(t)); }
                }
            }, timeoutMs);
        } catch (Throwable ignored) {
            return fallback;
        }
        return ref.get();
    }

    private static void runOnMain(final Runnable r, long timeoutMs) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) { r.run(); return; }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
        Runnable wrapper = new Runnable() {
            @Override public void run() {
                try { r.run(); } catch (Throwable t) { err.set(t); }
                latch.countDown();
            }
        };
        MAIN.post(wrapper);
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            // 撤掉还没执行的任务，防止超时后 loadUrl/close 等迟到执行打乱状态
            MAIN.removeCallbacks(wrapper);
            throw new IllegalStateException("主线程执行超时 " + timeoutMs + "ms");
        }
        if (err.get() != null) throw new Exception(unwrap(err.get()));
    }

    /** evaluateJavaScript(String, ValueCallback<String>)，同步等待回调。 */
    private static String evalJs(final String js, long timeoutMs) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> ref = new AtomicReference<String>();
        runOnMain(new Runnable() {
            @Override public void run() {
                try {
                    ValueCallback<String> cb = new ValueCallback<String>() {
                        @Override public void onReceiveValue(String v) {
                            ref.set(v);
                            latch.countDown();
                        }
                    };
                    invoke(browser, "evaluateJavaScript",
                            new Class<?>[]{String.class, ValueCallback.class}, js, cb);
                } catch (Throwable t) {
                    latch.countDown();
                    throw new RuntimeException(unwrap(t));
                }
            }
        }, 10000);
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw new IllegalStateException("evaluateJavaScript 超时");
        }
        String v = ref.get();
        if (v == null) return "";
        // CEF 回调通常是 JSON 编码的字符串字面量，解一层
        if (v.length() >= 2 && v.charAt(0) == '"') {
            try { return new JSONObject("{\"v\":" + v + "}").optString("v", v); }
            catch (Exception ignored) { return v; }
        }
        return v;
    }

    /** captureBitmap(BitmapCallback) -> PNG base64（宽>540 等比缩小）。
     *  离屏 captureBitmap 靠下一帧 onPaint 兑现（Cefrium 实现：存
     *  mPendingCapture + invalidate）。页面不可见/静止时没帧就永远
     *  不回调；等待期小米还会冻结渲染子进程（真机 cgroup.freeze=1
     *  实测）。所以：设可见、等待期每 700ms invalidate+JS rAF 唤醒帧
     *  并保持活动；仍无帧则 CDP Page.captureScreenshot 兜底强制抓
     *  合成器画面。结果限大小防 Binder TransactionTooLarge 被吞。 */
    private static String capturePngBase64(long timeoutMs) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Bitmap> ref = new AtomicReference<Bitmap>();
        final Class<?> cbCls = Class.forName(
                "com.cefrium.CefriumBrowser$BitmapCallback");
        Object cb = Proxy.newProxyInstance(cbCls.getClassLoader(),
                new Class<?>[]{cbCls}, new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method m, Object[] a) {
                        if ("onBitmap".equals(m.getName()) && a != null && a.length == 1) {
                            ref.set((Bitmap) a[0]);
                            latch.countDown();
                        }
                        return null;
                    }
                });
        final Object fCb = cb;
        runOnMain(new Runnable() {
            @Override public void run() {
                try {
                    try { invoke(browser, "setPageVisible",
                            new Class<?>[]{boolean.class}, true); }
                    catch (Throwable ignored) {}
                    invoke(browser, "captureBitmap", new Class<?>[]{cbCls}, fCb);
                } catch (Throwable t) {
                    latch.countDown();
                    throw new RuntimeException(unwrap(t));
                }
            }
        }, 10000);
        // 已有新鲜帧直接用（RenderHandler 缓存）
        if (lastFrame != null
                && System.currentTimeMillis() - lastFrameAt < 5000) {
            return encodeBitmapCapped(lastFrame);
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (latch.await(700, TimeUnit.MILLISECONDS)) break;
            if (lastFrame != null
                    && System.currentTimeMillis() - lastFrameAt < 5000) {
                return encodeBitmapCapped(lastFrame);
            }
            // 唤醒帧 + 保持活动防冻结
            try { runOnMain(new Runnable() {
                @Override public void run() {
                    try { invoke(browser, "invalidate"); }
                    catch (Throwable ignored) {}
                }
            }, 2000); } catch (Throwable ignored) {}
            try { evalJs("(function(){requestAnimationFrame(function(){});"
                    + "return document.visibilityState;})()", 2000); }
            catch (Throwable ignored) {}
        }
        Bitmap bmp = ref.get();
        if (bmp == null) bmp = captureViaDevTools(6000);
        if (bmp == null) return null;
        return encodeBitmapCapped(bmp);
    }

    /** CDP Page.captureScreenshot 兜底：不依赖 onPaint 新帧。 */
    private static Bitmap captureViaDevTools(long timeoutMs) {
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<String> ref = new AtomicReference<String>();
            final Class<?> cbCls = Class.forName(
                    "com.cefrium.CefriumBrowser$DevToolsCallback");
            Object cb = Proxy.newProxyInstance(cbCls.getClassLoader(),
                    new Class<?>[]{cbCls}, new InvocationHandler() {
                        @Override public Object invoke(Object proxy, Method m, Object[] a) {
                            if ("onDevToolsResult".equals(m.getName())
                                    && a != null && a.length == 2) {
                                if (Boolean.TRUE.equals(a[0]) && a[1] != null)
                                    ref.set(String.valueOf(a[1]));
                                latch.countDown();
                            }
                            return null;
                        }
                    });
            final Object fCb = cb;
            runOnMain(new Runnable() {
                @Override public void run() {
                    try {
                        invoke(browser, "executeDevToolsMethod",
                                new Class<?>[]{String.class, String.class, cbCls},
                                "Page.captureScreenshot",
                                "{\"format\":\"png\",\"fromSurface\":true}", fCb);
                    } catch (Throwable t) {
                        latch.countDown();
                        throw new RuntimeException(unwrap(t));
                    }
                }
            }, 10000);
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null;
            String raw = ref.get();
            if (raw == null || raw.isEmpty()) return null;
            String data = new JSONObject(raw).optString("data", "");
            if (data.isEmpty()) return null;
            byte[] png = Base64.decode(data, Base64.DEFAULT);
            return android.graphics.BitmapFactory.decodeByteArray(png, 0, png.length);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 缩到宽<=540，PNG 过大改 JPEG，保证 base64 < 约 700KB（Binder 上限）。 */
    private static String encodeBitmapCapped(Bitmap bmp) {
        if (bmp.getWidth() > 540) {
            int h = Math.max(1, bmp.getHeight() * 540 / bmp.getWidth());
            bmp = Bitmap.createScaledBitmap(bmp, 540, h, true);
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 90, bos);
        if (bos.size() > 520000) {
            bos.reset();
            bmp.compress(Bitmap.CompressFormat.JPEG, 78, bos);
        }
        if (bos.size() > 520000 && bmp.getWidth() > 360) {
            int h = Math.max(1, bmp.getHeight() * 360 / bmp.getWidth());
            Bitmap small = Bitmap.createScaledBitmap(bmp, 360, h, true);
            bos.reset();
            small.compress(Bitmap.CompressFormat.JPEG, 72, bos);
        }
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
    }

    private static long clamp(long v, long lo, long hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static Throwable unwrap(Throwable t) {
        while (t != null && t.getCause() != null
                && (t instanceof java.lang.reflect.InvocationTargetException
                    || t instanceof RuntimeException)) {
            t = t.getCause();
        }
        return t == null ? new Exception("unknown") : t;
    }

    private static void putErr(JSONObject o, Throwable t) {
        try {
            o.put("ok", false);
            o.put("error", String.valueOf(unwrap(t)));
        } catch (Exception ignored) {}
    }
}
