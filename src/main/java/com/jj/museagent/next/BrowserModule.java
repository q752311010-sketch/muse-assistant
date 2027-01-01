package com.jj.museagent.next;

/*
 * 浏览器模块安装入口（0.7.6 双包，0.7.7 增强下载）。
 *
 * 为什么模块是「带浏览器完整包」覆盖安装，而不是下载 zip 动态加载：
 * Cefrium/Chromium 渲染进程是 Manifest 声明的 isolatedProcess 服务，
 * 隔离进程只能访问 APK 内 dex/so，下载到数据目录的 dex/so 加载不了。
 * 所以模块包 = 核心 + Cefrium 引擎整包，同签名覆盖安装，数据保留；
 * 核心包首页入口负责下载/校验/调安装器。
 *
 * 0.7.7：分片下载断点续传（Range）+ 失败自动重试退避 + 进度百分比；
 * 「复制链接外部下载」复制直链到剪贴板（updates.json 优先，单文件
 * 直链优先 single_url，没有则复制分片链接）；「导入本地文件」选外部
 * 下载好的完整包，校验 MD5 后调安装器。
 *
 * 下载地址/MD5：优先读 updates.json 的 muse-agent-browser 条目
 * （jsDelivr，地址过期可远程换），读不到用构建时写死的兜底值。
 */
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class BrowserModule {
    private BrowserModule() {}

    // 构建时注入（模块包先构建算 MD5/上传拿地址，再构建核心包）
    static final String FALLBACK_URL = "__MODULE_URL__";
    static final String FALLBACK_MD5 = "__MODULE_MD5__";
    static final long FALLBACK_SIZE = __MODULE_SIZE__L;
    private static final String MANIFEST_CDN =
            "https://cdn.jsdelivr.net/gh/q752311010-sketch/dianyingjuhe@master/public/updates.json";
    private static final String MANIFEST_RAW =
            "https://raw.githubusercontent.com/q752311010-sketch/dianyingjuhe/master/public/updates.json";
    private static final String MIRRORS_CDN =
            "https://cdn.jsdelivr.net/gh/q752311010-sketch/dianyingjuhe@master/public/mirrors.json";
    // 内置镜像池种子（与 MirrorUpdater 一致，远程 mirrors.json 刷新补充）
    private static final String[] MIRROR_SEED = {
        "github.cnxiaobai.com","edgeone.gh-proxy.org","axisnow.gh-proxy.org","v4.gh-proxy.org",
        "gh.monlor.com","v6.gh-proxy.org","gh-proxy.com","hk.gh-proxy.org","cdn.gh-proxy.org",
        "github.boringhex.top","gh.acmsz.top","gh-proxy.org","g.blfrp.cn","gh.sixyin.com",
        "gh.dpik.top","github.tbap.top","ghproxy.felicity.land","cdn.gh-proxy.com","ghproxy.net"
    };
    private static final int MAX_RETRY = 5;
    private static volatile Context appCtx;
    private static volatile List<String> mirrorPool;

    /** 下载通道与软件更新共用：mirror 镜像加速 / direct 直连。 */
    public static boolean useMirror(Context ctx) {
        return !"direct".equals(ctx.getSharedPreferences("mirror_update",
                Context.MODE_PRIVATE).getString("channel", "mirror"));
    }
    public static void setChannel(Context ctx, String ch) {
        ctx.getSharedPreferences("mirror_update", Context.MODE_PRIVATE).edit()
                .putString("channel", "direct".equals(ch) ? "direct" : "mirror").apply();
    }
    public static String channelLabel(Context ctx) {
        return useMirror(ctx) ? "镜像加速" : "GitHub 直连";
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    static volatile boolean downloading = false;
    static volatile int progressPct = -1;
    static volatile String stateText = "";

    /** 引擎是否可用：本包内引擎，或独立浏览器核心模块已装。 */
    public static boolean enginePresent() {
        try {
            Class.forName("com.cefrium.Cefrium");
            return true;
        } catch (Throwable t) {
            return appCtx != null && moduleInstalled(appCtx);
        }
    }

    /** 独立浏览器核心模块 com.jj.musebrowser 是否已装。 */
    public static boolean moduleInstalled(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo("com.jj.musebrowser", 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** UI 渲染前必须先 init，否则 appCtx 为空会误报未安装（2027-01-01 真机）。 */
    public static void init(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
    }

    public static String statusLine(Context ctx) { init(ctx); return statusLine(); }
    public static String buttonLabel(Context ctx) { init(ctx); return buttonLabel(); }

    public static String statusLine() {
        if (enginePresent()) return "已安装（完整 Chromium 内核，点下面打开前台浏览器）";
        if (downloading) {
            return progressPct >= 0
                    ? "下载中 " + progressPct + "%（断线自动续传重试）"
                    : "下载中…";
        }
        if (stateText.length() > 0) return stateText;
        long mb = FALLBACK_SIZE > 0 ? FALLBACK_SIZE / 1024 / 1024 : 181;
        return "未安装（约 " + mb + "M，分片经" + (appCtx != null && !useMirror(appCtx)
                        ? "直连" : "镜像") + "通道下载，或复制链接外部下载后导入）";
    }

    public static String buttonLabel() {
        if (enginePresent()) return "打开浏览器（前台）";
        if (downloading) return "浏览器模块下载中…";
        return "下载安装浏览器模块";
    }

    /** 首页按钮点按：已安装不动作；下载中不重复；否则确认后下载。 */
    public static void onButtonClick(final Activity act, final Runnable refresh) {
        appCtx = act.getApplicationContext();
        if (enginePresent()) {
            // 已安装：打开模块前台浏览器界面（JJ 2027-01-01 要能看）
            try {
                Intent i = new Intent();
                i.setClassName("com.jj.musebrowser", "com.jj.musebrowser.MainActivity");
                act.startActivity(i);
            } catch (Throwable e) {
                Toast.makeText(act, "打开浏览器失败：" + e.getMessage(),
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (downloading) {
            Toast.makeText(act, "正在下载，别重复点", Toast.LENGTH_SHORT).show();
            return;
        }
        // 直接下载使用，不再弹确认（JJ 2027-01-01）
        Toast.makeText(act, "开始下载浏览器模块，装好自动可用", Toast.LENGTH_SHORT).show();
        startDownload(act, refresh);
    }

    /**
     * 助手需要浏览器时直接下载使用（JJ 2027-01-01）：引擎不在就后台自动
     * 下载分片、校验、系统级静默覆盖安装，不用用户点按钮/确认。
     * 返回状态说明；装完进程重启后引擎即在，调用方稍后重试 browser_open。
     */
    public static String ensureForUse(Context ctx) {
        appCtx = ctx.getApplicationContext();
        if (enginePresent()) return "engine_present";
        if (Build.VERSION.SDK_INT < 29) {
            return "unsupported_sdk_" + Build.VERSION.SDK_INT
                    + "（完整 Chromium 需 API>=29，不回退 WebView）";
        }
        if (downloading) {
            return "downloading " + Math.max(0, progressPct) + "% " + stateText;
        }
        startDownload(null, null);
        return "auto_download_started（浏览器核心模块后台下载中，校验后静默安装，"
                + "装好重试 browser_open 即合并调用；进度看 browser_status）";
    }

    public static boolean isDownloading() { return downloading; }
    public static int downloadProgress() { return progressPct; }
    public static String downloadState() { return stateText; }

    /** 复制下载直链到剪贴板，粘贴到外部下载器下载。updates.json 优先。 */
    public static void copyDownloadLink(final Activity act) {
        appCtx = act.getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                String[] info = resolveInfo();
                final String url = info[0];
                MAIN.post(new Runnable() {
                    public void run() {
                        if (url == null || !url.startsWith("http")) {
                            Toast.makeText(act, "下载地址未配置", Toast.LENGTH_LONG).show();
                            return;
                        }
                        String[] parts = url.split(",");
                        StringBuilder sb = new StringBuilder();
                        for (String p : parts) {
                            if (sb.length() > 0) sb.append("\n");
                            sb.append(p.trim());
                        }
                        ClipboardManager cm = (ClipboardManager)
                                act.getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText(
                                    "browser-module-url", sb.toString()));
                        }
                        Toast.makeText(act, parts.length > 1
                                        ? "已复制 " + parts.length
                                                + " 个分片链接，外部下载后拼成一个 apk 再导入"
                                        : "下载直链已复制，粘贴到下载器即可",
                                Toast.LENGTH_LONG).show();
                    }
                });
            }
        }, "browser-copy-link").start();
    }

    /** 导入外部下载好的完整包文件：复制进私有目录、校验 MD5、调安装器。 */
    public static void importLocalFile(final Activity act, final Uri uri,
                                       final Runnable refresh) {
        if (downloading) {
            Toast.makeText(act, "正在下载，等下载完再导入", Toast.LENGTH_SHORT).show();
            return;
        }
        downloading = true;
        progressPct = -1;
        stateText = "导入校验中…";
        postRefresh(refresh);
        final Context app = act.getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                try {
                    String md5 = resolveInfo()[1];
                    File dir = new File(app.getExternalFilesDir(null), "browser-module");
                    if (!dir.exists()) dir.mkdirs();
                    final File apk = new File(dir, "muse-agent-browser.apk");
                    InputStream in = app.getContentResolver().openInputStream(uri);
                    if (in == null) throw new Exception("读不到所选文件");
                    FileOutputStream fos = new FileOutputStream(apk);
                    byte[] buf = new byte[65536];
                    long done = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        done += n;
                        if (FALLBACK_SIZE > 0) {
                            progressPct = (int) Math.min(99, done * 100 / FALLBACK_SIZE);
                        }
                    }
                    fos.close();
                    in.close();
                    if (apk.length() == 0) throw new Exception("所选文件为空");
                    if (md5 != null && md5.length() == 32) {
                        String got = md5Of(apk);
                        if (!md5.equalsIgnoreCase(got)) {
                            throw new Exception("MD5 校验失败，不是完整浏览器包或文件损坏");
                        }
                    }
                    downloading = false;
                    progressPct = 100;
                    stateText = "导入校验通过，正在调安装器";
                    postRefresh(refresh);
                    MAIN.post(new Runnable() {
                        public void run() { promptInstall(act, apk); }
                    });
                } catch (final Throwable e) {
                    downloading = false;
                    progressPct = -1;
                    stateText = "导入失败：" + e.getMessage();
                    postRefresh(refresh);
                    MAIN.post(new Runnable() {
                        public void run() {
                            Toast.makeText(act, "导入失败：" + e.getMessage(),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }, "browser-import").start();
    }

    /** 返回 {url, md5}：updates.json 优先（single_url 单文件直链优先），兜底写死。 */
    private static String[] resolveInfo() {
        String url = FALLBACK_URL;
        String md5 = FALLBACK_MD5;
        try {
            JSONObject info = fetchManifest();
            if (info != null) {
                String single = info.optString("single_url", "");
                String u = info.optString("url", "");
                String m = info.optString("md5", "");
                if (single.startsWith("http")) url = single;
                else if (u.startsWith("http")) url = u;
                if (m.length() == 32) md5 = m.toLowerCase(Locale.US);
            }
        } catch (Throwable ignored) {}
        return new String[]{url, md5};
    }

    private static void startDownload(final Activity act, final Runnable refresh) {
        downloading = true;
        progressPct = -1;
        stateText = "";
        if (refresh != null) refresh.run();
        final Context app = act != null ? act.getApplicationContext() : appCtx;
        new Thread(new Runnable() {
            public void run() {
                try {
                    String[] info = resolveInfo();
                    String url = info[0];
                    String md5 = info[1];
                    if (url == null || !url.startsWith("http")) {
                        throw new Exception("下载地址未配置");
                    }
                    File dir = new File(app.getExternalFilesDir(null), "browser-module");
                    if (!dir.exists()) dir.mkdirs();
                    final File apk = new File(dir, "muse-agent-browser.apk");
                    boolean haveGood = apk.isFile() && md5 != null
                            && md5.length() == 32 && md5.equalsIgnoreCase(md5Of(apk));
                    if (!haveGood) download(url, dir, apk, refresh);
                    stateText = "校验中…";
                    postRefresh(refresh);
                    if (md5 != null && md5.length() == 32) {
                        String got = md5Of(apk);
                        if (!md5.equalsIgnoreCase(got)) {
                            apk.delete();
                            deleteParts(dir);
                            throw new Exception("MD5 校验失败，已删除，点按钮重下");
                        }
                    }
                    progressPct = 100;
                    stateText = "已下载校验通过，正在静默覆盖安装";
                    postRefresh(refresh);
                    String silent = silentInstall(app, apk);
                    downloading = false;
                    if (silent != null && silent.contains("Success")) {
                        stateText = "浏览器核心模块已静默安装，助手可直接调用";
                        postRefresh(refresh);
                        return;
                    }
                    stateText = "静默安装未成（" + silent + "），"
                            + (act != null ? "改调系统安装器" : "打开助手设置页点浏览器模块安装");
                    postRefresh(refresh);
                    if (act != null) {
                        MAIN.post(new Runnable() {
                            public void run() { promptInstall(act, apk); }
                        });
                    }
                } catch (final Throwable e) {
                    downloading = false;
                    progressPct = -1;
                    stateText = "下载失败：" + e.getMessage() + "（点按钮续传重试）";
                    postRefresh(refresh);
                    if (act != null) MAIN.post(new Runnable() {
                        public void run() {
                            Toast.makeText(act, "浏览器模块下载失败：" + e.getMessage(),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }, "browser-module-dl").start();
    }

    private static void deleteParts(File dir) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.getName().startsWith("part-")) f.delete();
        }
    }

    private static void postRefresh(final Runnable refresh) {
        if (refresh == null) return;
        MAIN.post(new Runnable() { public void run() { refresh.run(); } });
    }

    private static JSONObject fetchManifest() throws Exception {
        String manifestUrl = (appCtx != null && !useMirror(appCtx))
                ? MANIFEST_RAW : MANIFEST_CDN;
        HttpURLConnection c = (HttpURLConnection) new URL(manifestUrl).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(10000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0");
        BufferedReader br = new BufferedReader(
                new InputStreamReader(c.getInputStream(), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        c.disconnect();
        JSONObject root = new JSONObject(sb.toString());
        JSONObject m = root.optJSONObject("muse-browser-module");
        return m != null ? m : root.optJSONObject("muse-agent-browser");
    }

    /** 镜像池：种子 + 远程 mirrors.json 补充（只取前 8 个试，失败换下一个）。 */
    private static List<String> mirrors() {
        List<String> pool = mirrorPool;
        if (pool != null) return pool;
        pool = new ArrayList<String>();
        for (String m : MIRROR_SEED) pool.add(m);
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(MIRRORS_CDN).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder(); String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close(); c.disconnect();
            JSONArray arr = new JSONObject(sb.toString()).optJSONArray("mirrors");
            if (arr != null && arr.length() > 0) {
                List<String> remote = new ArrayList<String>();
                for (int i = 0; i < arr.length(); i++) {
                    String m = arr.optString(i, "");
                    if (m.contains(".")) remote.add(m);
                }
                if (!remote.isEmpty()) pool = remote;
            }
        } catch (Throwable ignored) {}
        mirrorPool = pool;
        return pool;
    }

    /** 单片候选路线：镜像通道=镜像逐个+直连兜底；直连通道=只有直连。 */
    private static List<String> routesFor(String url) {
        List<String> routes = new ArrayList<String>();
        boolean mirror = appCtx == null || useMirror(appCtx);
        if (mirror && (url.contains("github.com")
                || url.contains("githubusercontent.com"))) {
            List<String> pool = mirrors();
            for (int i = 0; i < Math.min(8, pool.size()); i++) {
                routes.add("https://" + pool.get(i) + "/" + url);
            }
        }
        routes.add(url);
        return routes;
    }

    /**
     * 分片下载：每片独立文件 part-N.bin，断点续传（Range），失败自动
     * 重试退避（2/4/8/16/30 秒），全部分片齐后拼接成 apk。
     * url 可为逗号分隔的分片地址，或单文件直链。
     */
    private static void download(String url, File dir, File out,
                                 final Runnable refresh) throws Exception {
        String[] parts = url.split(",");
        long[] partDone = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            File pf = new File(dir, "part-" + i + ".bin");
            partDone[i] = pf.isFile() ? pf.length() : 0;
        }
        for (int i = 0; i < parts.length; i++) {
            File pf = new File(dir, "part-" + i + ".bin");
            Exception last = null;
            List<String> routes = routesFor(parts[i].trim());
            int maxAttempt = Math.max(MAX_RETRY, routes.size() + 1);
            for (int attempt = 0; attempt <= maxAttempt; attempt++) {
                try {
                    downloadPart(routes.get(attempt % routes.size()), pf, partDone, i, refresh);
                    last = null;
                    break;
                } catch (Exception e) {
                    last = e;
                    partDone[i] = pf.isFile() ? pf.length() : 0;
                    if (attempt < maxAttempt) {
                        stateText = "下载中断，换通道重试 " + (attempt + 1)
                                + "/" + maxAttempt + "…";
                        postRefresh(refresh);
                        Thread.sleep(1000);
                    }
                }
            }
            if (last != null) throw last;
        }
        // 拼接
        FileOutputStream fos = new FileOutputStream(out);
        byte[] buf = new byte[65536];
        for (int i = 0; i < parts.length; i++) {
            File pf = new File(dir, "part-" + i + ".bin");
            InputStream in = new FileInputStream(pf);
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            in.close();
        }
        fos.close();
        if (out.length() == 0) throw new Exception("下载文件为空");
        deleteParts(dir);
    }

    private static void downloadPart(String url, File pf, long[] partDone,
                                     int idx, final Runnable refresh)
            throws Exception {
        long have = pf.isFile() ? pf.length() : 0;
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0");
        c.setInstanceFollowRedirects(true);
        if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
        int code = c.getResponseCode();
        boolean append;
        if (code == 206) {
            append = true; // 服务器支持续传
        } else if (code == 200) {
            append = false; // 不支持 Range，从头下这一片
            have = 0;
        } else if (code == 416 && have > 0) {
            c.disconnect();
            return; // 这一片已下完
        } else {
            c.disconnect();
            throw new Exception("HTTP " + code);
        }
        InputStream in = c.getInputStream();
        FileOutputStream fos = new FileOutputStream(pf, append);
        byte[] buf = new byte[65536];
        long done = have;
        int lastPct = -1;
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
                done += n;
                partDone[idx] = done;
                if (FALLBACK_SIZE > 0) {
                    long total = 0;
                    for (long v : partDone) total += v;
                    int pct = (int) Math.min(99, total * 100 / FALLBACK_SIZE);
                    if (pct != lastPct) {
                        lastPct = pct;
                        progressPct = pct;
                        postRefresh(refresh);
                    }
                }
            }
        } finally {
            fos.close();
            in.close();
            c.disconnect();
        }
        partDone[idx] = pf.length();
    }

    private static String md5Of(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        InputStream in = new FileInputStream(f);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        in.close();
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    /** 系统级 shell（uid=2000）静默覆盖安装；失败返回原因供回退安装器。 */
    private static String silentInstall(Context app, File apk) {
        try {
            String path = apk.getCanonicalFile().getAbsolutePath();
            JSONObject job = new JSONObject();
            job.put("action", "shell");
            job.put("cmd", "cp '" + path + "' /data/local/tmp/muse-browser.apk"
                    + " && pm install -r -i com.android.shell"
                    + " /data/local/tmp/muse-browser.apk"
                    // 小米自启/后台拉起放行，否则助手 bind 拉不起模块进程
                    + "; cmd appops set com.jj.musebrowser 10008 allow"
                    + "; cmd appops set com.jj.musebrowser 10022 allow"
                    + "; cmd appops set com.jj.musebrowser 10053 allow"
                    + "; dumpsys deviceidle whitelist +com.jj.musebrowser"
                    + "; echo EXIT:$?");
            Object out = com.jj.museagent.TaskExecutor.execute(
                    app, "browser-auto-install-" + System.currentTimeMillis(),
                    job.toString());
            java.lang.reflect.Field f = out.getClass().getField("result");
            Object r = f.get(out);
            return r == null ? "" : String.valueOf(r);
        } catch (Throwable e) {
            return "silent_install_error:" + e.getMessage();
        }
    }

    private static boolean canInstall(Activity act) {
        if (Build.VERSION.SDK_INT < 26) return true;
        try { return act.getPackageManager().canRequestPackageInstalls(); }
        catch (Exception e) { return false; }
    }

    private static void promptInstall(final Activity act, final File apk) {
        if (!canInstall(act)) {
            new AlertDialog.Builder(act)
                    .setTitle("需要安装权限")
                    .setMessage("浏览器模块已下载校验完成。请允许本应用安装未知应用，"
                            + "返回首页再点一次「下载安装浏览器模块」会直接安装已下载的包。")
                    .setPositiveButton("去授权", new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface d, int w) {
                            try {
                                Intent i = new Intent(
                                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + act.getPackageName()));
                                act.startActivity(i);
                            } catch (Exception e) {
                                Toast.makeText(act, "" + e, Toast.LENGTH_LONG).show();
                            }
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        try {
            Uri.Builder b = new Uri.Builder().scheme("content")
                    .authority("com.jj.museagent.apkprovide2").appendPath("apk");
            for (String s : apk.getCanonicalFile().getAbsolutePath().split("/")) {
                if (s.length() > 0) b.appendPath(s);
            }
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(b.build(), "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Exception e) {
            Toast.makeText(act, "调安装器失败：" + e, Toast.LENGTH_LONG).show();
        }
    }
}
