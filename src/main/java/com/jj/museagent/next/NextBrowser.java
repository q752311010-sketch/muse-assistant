package com.jj.museagent.next;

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
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.ValueCallback;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class NextBrowser {
    private NextBrowser() {}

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

    // -------------------------------------------------------------- 入口

    public static String status(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("engine", "cefrium");
            o.put("sdk_int", Build.VERSION.SDK_INT);
            o.put("min_sdk_for_engine", 29);
            Class<?> c = loadCefrium();
            o.put("engine_present", c != null || BrowserModule.moduleInstalled(ctx));
            o.put("module_installed", BrowserModule.moduleInstalled(ctx));
            if (c == null && BrowserModule.moduleInstalled(ctx)) {
                String r = moduleCall(ctx, 1, "{}", 15000);
                if (r != null) return r;
            }
            if (c == null) {
                o.put("ok", true);
                o.put("initialized", false);
                o.put("auto_download_on_use", true);
                o.put("module_downloading", BrowserModule.isDownloading());
                o.put("module_progress_pct", BrowserModule.downloadProgress());
                o.put("module_state", BrowserModule.downloadState());
                o.put("error", BrowserModule.moduleInstalled(ctx)
                        ? "browser_module_unreachable: 模块已装但 IPC 无回"
                        : "engine_missing: 浏览器模块未装，browser_open 时"
                        + "助手自动下载校验并静默覆盖安装（不是 WebView 回退）");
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
                                lastUrl = u == null ? "" : String.valueOf(u);
                                lastTitle = t == null ? "" : String.valueOf(t);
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
                // 模块化（JJ 2027-01-01）：浏览器核心独立模块包，
                // 已装就 IPC 合并调用；没装后台下载核心模块静默安装。
                if (BrowserModule.moduleInstalled(ctx)) {
                    String r = moduleCall(ctx, 2, args.toString(),
                            timeoutMs + 30000);
                    if (r != null) return r;
                    throw new IllegalStateException(
                            "browser_module_ipc_failed: 核心模块已装但调用无回");
                }
                String ensure = BrowserModule.ensureForUse(ctx);
                throw new IllegalStateException("engine_missing_auto_install: "
                        + ensure);
            }
            final Context app = ctx.getApplicationContext();
            final String fUrl = url;
            final int fW = width, fH = height;

            // 初始化 + 建浏览器 + 加载，全部主线程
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
                        } else {
                            invoke(browser, "setSize", new Class<?>[]{int.class, int.class},
                                    fW, fH);
                        }
                        invoke(browser, "loadUrl", new Class<?>[]{String.class}, fUrl);
                    } catch (Throwable t) {
                        throw new RuntimeException(unwrap(t));
                    }
                }
            }, timeoutMs);

            // 等待加载完成：progress=100 且 url 已跳离 about:blank，或超时带现状返回
            long deadline = System.currentTimeMillis() + timeoutMs;
            int progress = 0;
            String curUrl = "";
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(250);
                // 单次主线程读超时不中止整个 open：用上次值继续轮询到 deadline
                Object p = callOnMainOr("getProgress", 3000, Integer.valueOf(progress));
                progress = p instanceof Number ? ((Number) p).intValue() : progress;
                Object u = callOnMainOr("getUrl", 3000, curUrl);
                curUrl = u == null ? curUrl : String.valueOf(u);
                lastProgress = progress;
                lastUrl = curUrl;
                if (progress >= 100 && !curUrl.isEmpty()
                        && !"about:blank".equals(curUrl)) break;
            }
            if ("about:blank".equals(curUrl) || curUrl.isEmpty()) {
                // 虚拟机首开常停 about:blank：重发 loadUrl 再等一轮
                final String retryUrl = url;
                try { runOnMain(new Runnable(){ public void run(){
                    try { invoke(browser, "loadUrl", new Class<?>[]{String.class}, retryUrl); }
                    catch (Throwable ignored) {}
                }}, 5000); } catch (Throwable ignored) {}
                long dl2 = System.currentTimeMillis() + Math.min(timeoutMs, 20000);
                while (System.currentTimeMillis() < dl2) {
                    Thread.sleep(300);
                    Object u2 = callOnMainOr("getUrl", 3000, curUrl);
                    curUrl = u2 == null ? curUrl : String.valueOf(u2);
                    Object p2 = callOnMainOr("getProgress", 3000, Integer.valueOf(progress));
                    progress = p2 instanceof Number ? ((Number)p2).intValue() : progress;
                    if (progress >= 100 && !curUrl.isEmpty() && !"about:blank".equals(curUrl)) break;
                }
            }
            Thread.sleep(600); // 给首屏 JS/DOM 一点时间

            o.put("url", curUrl);
            Object title = callOnMainOr("getTitle", 5000, lastTitle);
            lastTitle = title == null ? "" : String.valueOf(title);
            o.put("title", lastTitle);
            o.put("progress", progress);
            o.put("loaded", progress >= 100);

            if (textLimit > 0) {
                String js = "(function(){try{return JSON.stringify({title:document.title,"
                        + "url:location.href,text:(document.body?document.body.innerText:'')"
                        + ".slice(0," + textLimit + ")});}catch(e){return 'ERR:'+e;}})()";
                String raw = evalJs(js, Math.min(timeoutMs, 15000));
                String text = raw;
                try {
                    JSONObject page = new JSONObject(raw);
                    text = page.optString("text", raw);
                    if (page.has("title")) o.put("title", page.optString("title"));
                    if (page.has("url")) o.put("url", page.optString("url"));
                } catch (Exception notJson) { /* raw 即文本 */ }
                o.put("text", text == null ? "" : text);
            }

            if (wantShot) {
                String b64 = capturePngBase64(Math.min(timeoutMs, 15000));
                if (b64 != null) o.put("screenshot_png_base64", b64);
                else o.put("screenshot_error", "captureBitmap 超时或返回空");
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

    // -------------------------------------------------------------- 内部

    /** 调独立浏览器核心模块 com.jj.musebrowser（Binder IPC）。 */
    private static String moduleCall(Context ctx, final int what,
                                     final String argsJson, long waitMs) {
        final CountDownLatch bound = new CountDownLatch(1);
        final AtomicReference<IBinder> remote = new AtomicReference<IBinder>();
        ServiceConnection conn = new ServiceConnection() {
            public void onServiceConnected(ComponentName n, IBinder b) {
                remote.set(b); bound.countDown();
            }
            public void onServiceDisconnected(ComponentName n) {}
        };
        Intent i = new Intent("com.jj.musebrowser.BIND");
        i.setPackage("com.jj.musebrowser");
        // 冷启动拉不起的真因是小米自启未放行，已在安装后授 appops
        // （BrowserModule.silentInstall）；bind 标志勿加，真机实测
        // FLAG_INCLUDE_STOPPED_PACKAGES/BIND_IMPORTANT 反而 bind 无回。
        boolean ok = false;
        try {
            ok = ctx.getApplicationContext().bindService(
                    i, conn, Context.BIND_AUTO_CREATE);
            if (!ok || !bound.await(10, TimeUnit.SECONDS)
                    || remote.get() == null) return null;
            final CountDownLatch done = new CountDownLatch(1);
            final AtomicReference<String> result = new AtomicReference<String>();
            Binder callback = new Binder() {
                @Override protected boolean onTransact(int code, Parcel data,
                                                       Parcel reply, int flags) {
                    if (code == 1) {
                        result.set(data.readString());
                        done.countDown();
                        return true;
                    }
                    return false;
                }
            };
            Parcel p = Parcel.obtain();
            try {
                p.writeString(argsJson);
                p.writeStrongBinder(callback);
                remote.get().transact(what, p, null, IBinder.FLAG_ONEWAY);
            } finally { p.recycle(); }
            if (!done.await(waitMs, TimeUnit.MILLISECONDS)) return null;
            return result.get();
        } catch (Throwable e) {
            lastError = String.valueOf(e);
            return null;
        } finally {
            if (ok) {
                try { ctx.getApplicationContext().unbindService(conn); }
                catch (Throwable ignored) {}
            }
        }
    }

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

    /** captureBitmap(BitmapCallback) -> PNG base64（宽>720 等比缩小）。 */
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
                    invoke(browser, "captureBitmap", new Class<?>[]{cbCls}, fCb);
                } catch (Throwable t) {
                    latch.countDown();
                    throw new RuntimeException(unwrap(t));
                }
            }
        }, 10000);
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null;
        Bitmap bmp = ref.get();
        if (bmp == null) return null;
        if (bmp.getWidth() > 720) {
            int h = Math.max(1, bmp.getHeight() * 720 / bmp.getWidth());
            bmp = Bitmap.createScaledBitmap(bmp, 720, h, true);
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 90, bos);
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
