package com.jj.museagent.next;

/*
 * Muse 助手 0.6.5 功能层（classes2.dex，包 com.jj.museagent.next）。
 *
 * 入口：public static String call(Context, String name, JSONObject args)
 * 返回 JSON 字符串，形如 {"ok":true,...} / {"ok":false,"error":"..."}。
 * 供整合者挂到 MCP tools/call 与 /task action 分发（本文件不改现有类）。
 *
 * 工具清单：
 *   next_status        功能层总状态（无障碍/通知授权/脚本策略/浏览器是否就绪）
 *   screen_tree        控件树（无障碍，max_nodes 默认200，display 可选）
 *   click_text         按 text/desc 点击（主屏控件树；虚拟屏无障碍窗口→vd_click→
 *                      uiautomator dump --display→坐标 tap，x/y 可直接坐标点）
 *   notification_list  通知列表（含 action 标题/是否有 RemoteInput）
 *   notification_action 按 key+action_index/action_title 触发通知按钮
 *   notification_reply  RemoteInput 内联回复
 *   clipboard_get/set  远程剪贴板
 *   file_list/file_download/file_upload  文件传输（base64+分片，路径白名单）
 *   script_run/script_save/script_list/script_approve/script_policy
 *                      shell 脚本：预检(sh -n+危险命令警告不拦截)、保存批准策略
 *   browser_open/browser_status  反射调用 NextBrowser（另一子任务，未就绪返回未实现）
 *
 * 【整合者注意：Manifest 需新增 NextNotifyService 声明，见 NextNotifyService.java 文件头】
 * 依赖：android.jar + org.json + 现有类 AgentAccessibilityService / TaskExecutor /
 *       VirtualDisplayManager（均在 classes.dex，运行时同进程可见）。
 * Java 8 语法；minSdk 24 兼容（不用 API26+ 的 Process.waitFor(timeout) 等）。
 */
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.StatusBarNotification;
import android.util.Base64;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.jj.museagent.AgentAccessibilityService;
import com.jj.museagent.TaskExecutor;
import com.jj.museagent.VirtualDisplayManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public final class NextFeatures {

    private NextFeatures() {
    }

    // ------------------------------------------------------------------ 入口

    public static String call(Context ctx, String name, JSONObject args) throws Exception {
        if (ctx == null) return err("context 为空");
        if (name == null) return err("工具名为空");
        JSONObject a = args == null ? new JSONObject() : args;
        String n = name.trim().toLowerCase();
        normalizeArgs(n, a);
        try {
            if ("next_status".equals(n)) return nextStatus(ctx);
            if ("screen_tree".equals(n)) return screenTree(ctx, a);
            if ("click_text".equals(n)) return clickText(ctx, a);
            if ("notification_list".equals(n)) return notificationList(ctx, a);
            if ("notification_action".equals(n)) return notificationAction(ctx, a, false);
            if ("notification_reply".equals(n)) return notificationAction(ctx, a, true);
            if ("clipboard_get".equals(n)) return clipboardGet(ctx);
            if ("clipboard_set".equals(n)) return clipboardSet(ctx, a);
            if ("file_list".equals(n)) return fileList(ctx, a);
            if ("file_download".equals(n)) return fileDownload(ctx, a);
            if ("file_upload".equals(n)) return fileUpload(ctx, a);
            if ("script_run".equals(n)) return scriptRun(ctx, a);
            if ("script_save".equals(n)) return scriptSave(ctx, a);
            if ("script_list".equals(n)) return scriptList(ctx);
            if ("script_approve".equals(n)) return scriptApprove(ctx, a);
            if ("script_policy".equals(n)) return scriptPolicy(ctx, a);
            if ("browser_open".equals(n)) return browserCall(ctx, a, true);
            if ("shell".equals(n)) return shellTool(ctx, a);
            if ("vd_launch".equals(n)) return vdLaunch(ctx, a);
            if ("vd_screenshot".equals(n)) return vdScreenshot(ctx, a);
            if ("vd_move_task".equals(n)) return vdMoveTask(ctx, a);
            if ("browser_status".equals(n)) return browserCall(ctx, a, false);
            return err("未知工具: " + name);
        } catch (Exception e) {
            return err(name + " 执行异常: " + e);
        }
    }

    /** 参数别名兼容：NextMcp schema 用 camelCase，本层内部用 snake_case，两边都收。 */
    private static void normalizeArgs(String tool, JSONObject a) {
        try {
            alias(a, "displayId", "display");
            alias(a, "maxNodes", "max_nodes");
            alias(a, "maxDepth", "max_depth");
            alias(a, "timeoutMs", "timeout_ms");
            alias(a, "actionIndex", "action_index");
            alias(a, "actionTitle", "action_title");
            alias(a, "contentBase64", "data_base64");
            if (a.has("maxBytes") && !a.has("max_bytes")) {
                a.put("max_bytes", a.opt("maxBytes"));
                a.put("_max_bytes_explicit", true);
            }
            if (tool.startsWith("notification_")) alias(a, "id", "key");
            if (a.optBoolean("virtual", false) && !a.has("display")) {
                a.put("display", "virtual");
            }
        } catch (Exception ignored) {
        }
    }

    private static void alias(JSONObject a, String from, String to) throws Exception {
        if (a.has(from) && !a.has(to)) a.put(to, a.opt(from));
    }


    // ---- 0.6.9 Root 通道：有 su 先走 su（虚拟机无 Shizuku 时不再降级应用身份）----
    static String rootShell(String cmd, long timeoutMs) {
        String[] tries = {"/system/bin/su", "su"};
        for (String su : tries) {
            try {
                Process pr = Runtime.getRuntime().exec(new String[]{su, "-c", cmd});
                String out = readProc(pr, timeoutMs);
                if (out != null) return out;
            } catch (Exception ignored) {}
        }
        try {
            Process pr = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
            String out = readProc(pr, timeoutMs);
            return out == null ? "" : out;
        } catch (Exception e) { return "ERR:" + e; }
    }
    private static String readProc(Process pr, long timeoutMs) throws Exception {
        final ByteArrayOutputStream bos = new ByteArrayOutputStream();
        Thread t = new Thread(new Runnable(){ public void run(){
            try { InputStream in = pr.getInputStream(); byte[] b=new byte[8192]; int n;
                while((n=in.read(b))>0) bos.write(b,0,n); } catch(Exception ignored){}
        }});
        t.setDaemon(true); t.start();
        long end = System.currentTimeMillis()+timeoutMs;
        while (System.currentTimeMillis()<end) {
            try { pr.exitValue(); break; } catch (IllegalThreadStateException e){ Thread.sleep(50); }
        }
        try { pr.exitValue(); } catch (IllegalThreadStateException e){ pr.destroy(); return null; }
        t.join(2000);
        return bos.toString("UTF-8");
    }
    private static boolean hasRoot() {
        return rootShell("id", 8000).contains("uid=0");
    }
    private static String shellTool(Context ctx, JSONObject a) throws Exception {
        String cmd = a.optString("cmd", a.optString("command", ""));
        if (cmd.isEmpty()) return err("需要 cmd");
        boolean root = hasRoot();
        String out = rootShell(cmd, 120000);
        JSONObject o = new JSONObject();
        o.put("channel", root ? "Root su uid=0" : "普通shell(降级)");
        o.put("output", out);
        o.put("result", out);
        return ok(o);
    }
    private static String vdLaunch(Context ctx, JSONObject a) throws Exception {
        int did = VirtualDisplayManager.displayId();
        if (!VirtualDisplayManager.active() || did <= 0) {
            // 经旧执行器建屏
            try { Class.forName("com.jj.museagent.VirtualDisplayManager")
                .getMethod("create", Context.class, int.class, int.class, int.class)
                .invoke(null, ctx, 1080, 2400, 420); } catch(Exception ignored){}
            did = VirtualDisplayManager.displayId();
        }
        if (did <= 0) return err("虚拟屏创建失败");
        String comp = a.optString("component", "");
        if (comp.isEmpty()) comp = ctx.getPackageName() + "/com.jj.museagent.next.NextHomeActivity";
        int user = a.has("user") ? a.optInt("user", 0) : 0;
        String out = rootShell("am start --display " + did + " --user " + user
            + " -f 0x10008000 -n " + comp + " 2>&1", 30000);
        Thread.sleep(800);
        String dump = rootShell("dumpsys activity activities | grep -E 'Display #|topResumedActivity' | head -20", 30000);
        JSONObject o = new JSONObject();
        o.put("displayId", did); o.put("component", comp); o.put("user", user);
        o.put("am_output", out); o.put("verify", dump);
        o.put("launched", out.contains("Starting") || dump.contains(comp.split("/")[0]));
        return ok(o);
    }
    /** 把已有 task 搬到指定 display：shell cmd activity display move-stack
     *  （uid2000），不依赖 Shizuku UserService 绑定；搬后 stack list 回读验证。 */
    private static String vdMoveTask(Context ctx, JSONObject a) throws Exception {
        int taskId = a.optInt("taskId", a.optInt("task_id", -1));
        int display = a.has("displayId") ? a.optInt("displayId", -1)
                : a.optInt("display", VirtualDisplayManager.displayId());
        if (taskId <= 0) return err("vd_move_task 需要 taskId");
        if (display < 0) return err("vd_move_task 需要 displayId（虚拟屏未创建）");
        String script = "cmd activity display move-stack " + taskId + " " + display
                + " 2>&1; echo ---VERIFY---; cmd activity stack list 2>/dev/null"
                + " | grep -E '^RootTask id=" + taskId + " |taskId=" + taskId + ":'";
        JSONObject r = runScriptSystem(ctx, script,
                new ArrayList<String>(), new LinkedHashMap<String, String>(), 20000);
        String out = r.optString("stdout", "");
        boolean okMove = out.contains("RootTask id=" + taskId)
                && out.contains("displayId=" + display);
        JSONObject o = new JSONObject();
        o.put("taskId", taskId);
        o.put("displayId", display);
        o.put("moved", okMove);
        o.put("output", clip(out, 2000));
        if (!okMove) {
            o.put("ok", false);
            o.put("error", "move-stack 后回读 task 未落 display=" + display);
            return o.toString();
        }
        return ok(o);
    }

    private static String vdScreenshot(Context ctx, JSONObject a) throws Exception {
        int did = a.optInt("displayId", VirtualDisplayManager.displayId());
        if (did <= 0) return err("无虚拟屏，先 vd_create");
        String path = "/sdcard/muse-vd-shot.png";
        String out = rootShell("screencap -d " + did + " -p " + path + " 2>&1; ls -l " + path, 30000);
        File f = new File(path);
        if (!f.isFile() || f.length()==0) {
            // screencap -d 在虚拟机不认 displayId：用虚拟屏帧缓存兜底
            try {
                java.lang.reflect.Field fld = Class.forName("com.jj.museagent.VirtualDisplayManager")
                    .getDeclaredField("latestFrame"); fld.setAccessible(true);
                android.graphics.Bitmap bmp = (android.graphics.Bitmap) fld.get(null);
                if (bmp != null) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 55, bos);
                    JSONObject o = new JSONObject();
                    o.put("displayId", did); o.put("format", "jpeg");
                    o.put("bytes", bos.size()); o.put("source", "frame_cache");
                    try { FileOutputStream fos = new FileOutputStream("/sdcard/muse-vd-shot.jpg"); fos.write(bos.toByteArray()); fos.close(); o.put("path", "/sdcard/muse-vd-shot.jpg"); } catch (Exception ignored2) {}
                    o.put("image_base64", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP));
                    return ok(o);
                }
            } catch (Exception ignored) {}
            return err("截图失败: " + out);
        }
        byte[] data = new byte[(int)Math.min(f.length(), 8*1024*1024)];
        FileInputStream in = new FileInputStream(f); int off=0,n;
        while(off<data.length && (n=in.read(data,off,data.length-off))>0) off+=n;
        in.close();
        JSONObject o = new JSONObject();
        o.put("displayId", did); o.put("format", "png"); o.put("bytes", off);
        o.put("image_base64", Base64.encodeToString(data, 0, off, Base64.NO_WRAP));
        return ok(o);
    }

    private static String ok(JSONObject o) throws Exception {
        o.put("ok", true);
        return o.toString();
    }

    private static String err(String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", msg == null ? "未知错误" : msg);
            return o.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"internal\"}";
        }
    }

    private static String nextStatus(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        o.put("accessibility_running", AgentAccessibilityService.instance() != null);
        o.put("notification_authorized", NextNotifyService.isAuthorized(ctx));
        o.put("notification_connected", NextNotifyService.isConnected());
        o.put("notification_cached", NextNotifyService.cacheSize());
        o.put("virtual_display_active", VirtualDisplayManager.active());
        o.put("virtual_display_id", VirtualDisplayManager.displayId());
        o.put("script_policy", scriptPolicyValue(ctx));
        boolean browser = false;
        try {
            Class.forName("com.jj.museagent.next.NextBrowser");
            browser = true;
        } catch (Throwable ignored) {
        }
        o.put("browser_ready", browser);
        return ok(o);
    }

    // ------------------------------------------------------- 控件树 / 点击

    /** display 参数解析：缺省/0=主屏，>0=指定屏，"virtual"=当前虚拟屏。返回 -2 表示虚拟屏不存在。 */
    private static int resolveDisplay(JSONObject a) {
        Object v = a.opt("display");
        if (v == null) v = a.opt("display_id");
        if (v == null) return 0;
        if (v instanceof Number) return ((Number) v).intValue();
        String s = String.valueOf(v).trim().toLowerCase();
        if (s.length() == 0 || "main".equals(s) || "0".equals(s)) return 0;
        if ("virtual".equals(s) || "vd".equals(s)) {
            return VirtualDisplayManager.active() ? VirtualDisplayManager.displayId() : -2;
        }
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private static AccessibilityService requireA11y() {
        return AgentAccessibilityService.instance();
    }

    private static final String A11Y_OFF =
            "无障碍未开启：AgentAccessibilityService 未运行，请在系统设置>无障碍里开启「Muse助手无障碍」后再用控件树/按文字点击（截图通道不受影响）";

    /** 指定 display 的无障碍窗口。getWindows() 只返回默认屏，虚拟屏必须用
     *  getWindowsOnAllDisplays()（API 30+），否则永远读不到虚拟屏。 */
    private static List<AccessibilityWindowInfo> windowsForDisplay(
            AccessibilityService svc, int display) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                android.util.SparseArray<List<AccessibilityWindowInfo>> all =
                        svc.getWindowsOnAllDisplays();
                if (all != null) {
                    List<AccessibilityWindowInfo> wins = all.get(display);
                    if (wins != null) return wins;
                }
                return new ArrayList<AccessibilityWindowInfo>();
            }
        } catch (Exception ignored) {
        }
        List<AccessibilityWindowInfo> wins = svc.getWindows();
        List<AccessibilityWindowInfo> out = new ArrayList<AccessibilityWindowInfo>();
        if (wins != null) {
            for (int i = 0; i < wins.size(); i++) {
                if (wins.get(i).getDisplayId() == display) out.add(wins.get(i));
            }
        }
        return out;
    }

    private static String screenTree(Context ctx, JSONObject a) throws Exception {
        AccessibilityService svc = requireA11y();
        if (svc == null) return err(A11Y_OFF);
        int maxNodes = a.optInt("max_nodes", 200);
        if (maxNodes <= 0) maxNodes = 200;
        if (maxNodes > 2000) maxNodes = 2000;
        int maxDepth = a.optInt("max_depth", 40);
        if (maxDepth <= 0 || maxDepth > 60) maxDepth = 40;
        String pkgFilter = a.optString("package", "").trim();
        int display = resolveDisplay(a);
        if (display == -2) return err("虚拟屏未创建（VirtualDisplayManager 未激活），先创建虚拟屏再读其控件树");

        JSONArray nodes = new JSONArray();
        int[] counter = new int[]{0};
        String pkg = "";
        if (display == 0) {
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root == null) {
                return err("无障碍已开但当前窗口根节点为空（锁屏/桌面过渡/安全窗口），稍后再试或改用截图");
            }
            pkg = str(root.getPackageName());
            if (pkgFilter.length() > 0 && !pkgFilter.equals(pkg)) {
                root.recycle();
                return err("主屏当前包名 " + pkg + " 与 package 过滤 " + pkgFilter + " 不符");
            }
            walkTree(root, 0, maxNodes, maxDepth, nodes, counter);
            root.recycle();
        } else {
            boolean found = false;
            List<AccessibilityWindowInfo> wins = windowsForDisplay(svc, display);
            if (wins != null) {
                for (int i = 0; i < wins.size(); i++) {
                    AccessibilityWindowInfo w = wins.get(i);
                    if (w.getDisplayId() != display) continue;
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root == null) continue;
                    if (pkgFilter.length() > 0 && !pkgFilter.equals(str(root.getPackageName()))) {
                        root.recycle();
                        continue;
                    }
                    found = true;
                    if (pkg.length() == 0) pkg = str(root.getPackageName());
                    walkTree(root, 0, maxNodes, maxDepth, nodes, counter);
                    root.recycle();
                    if (counter[0] >= maxNodes) break;
                }
            }
            if (!found) {
                // 无障碍 getWindows 不覆盖虚拟屏（实测）时，改用系统 shell
                // uiautomator dump --display <id> 读该屏控件树，不退回主屏树冒充。
                JSONObject fb = uiautomatorTree(ctx, display, maxNodes, pkgFilter);
                if (fb != null && fb.optInt("node_count", 0) > 0) return ok(fb);
                return err("display=" + display + " 上没有无障碍窗口，且 uiautomator dump --display "
                        + display + " 也未读到控件（虚拟屏无应用/系统不支持该参数），改用 vd_screenshot 截图");
            }
        }
        JSONObject o = new JSONObject();
        o.put("display", display);
        o.put("package", pkg);
        o.put("node_count", nodes.length());
        o.put("truncated", counter[0] >= maxNodes);
        o.put("nodes", nodes);
        o.put("hint", "控件树优先：能按 text/desc 定位就用 click_text；树为空/读不懂再截图");
        return ok(o);
    }

    private static void walkTree(AccessibilityNodeInfo node, int depth, int maxNodes,
                                 int maxDepth, JSONArray out, int[] counter) throws Exception {
        if (node == null || depth > maxDepth || counter[0] >= maxNodes) return;
        counter[0]++;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        JSONObject o = new JSONObject();
        o.put("depth", depth);
        o.put("text", clip(str(node.getText()), 200));
        o.put("desc", clip(str(node.getContentDescription()), 200));
        o.put("class", str(node.getClassName()));
        JSONObject b = new JSONObject();
        b.put("left", r.left);
        b.put("top", r.top);
        b.put("right", r.right);
        b.put("bottom", r.bottom);
        b.put("center_x", r.centerX());
        b.put("center_y", r.centerY());
        o.put("bounds", b);
        o.put("clickable", node.isClickable());
        o.put("editable", node.isEditable());
        o.put("enabled", node.isEnabled());
        out.put(o);
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount; i++) {
            if (counter[0] >= maxNodes) break;
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                walkTree(child, depth + 1, maxNodes, maxDepth, out, counter);
                child.recycle();
            }
        }
    }

    private static String clickText(Context ctx, JSONObject a) throws Exception {
        String text = a.optString("text", a.optString("query", "")).trim();
        int display = resolveDisplay(a);
        if (display == -2) return err("虚拟屏未创建，无法在虚拟屏点击");
        // 坐标兜底入口：给了 x/y 直接点该屏坐标（虚拟屏文字定位全失败时用）
        if (display > 0 && a.has("x") && a.has("y")) {
            int x = a.optInt("x", -1), y = a.optInt("y", -1);
            if (x < 0 || y < 0) return err("click_text 坐标 x/y 必须 >=0");
            String via = tapDisplay(ctx, display, x, y);
            if (via == null) return err("虚拟屏 display=" + display + " 坐标点击 (" + x + "," + y
                    + ") 失败：vd_tap 与 input -d 均未成功");
            JSONObject o = new JSONObject();
            o.put("display", display);
            o.put("via", via);
            o.put("x", x);
            o.put("y", y);
            return ok(o);
        }
        if (text.length() == 0) return err("click_text 需要 text 参数（或虚拟屏给 x/y 坐标）");

        if (display > 0) return clickTextVirtual(ctx, a, text, display);

        AccessibilityService svc = requireA11y();
        if (svc == null) return err(A11Y_OFF);
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return err("当前窗口根节点为空（锁屏/安全窗口），无法按文字点击");
        boolean exact = a.optBoolean("exact", false);
        AccessibilityNodeInfo[] hit = new AccessibilityNodeInfo[1];
        findNode(root, text, exact, Math.max(0, a.optInt("index", 0)), hit);
        if (hit[0] == null && !exact) {
            // 精确未命中时 findNode 已做包含匹配；这里只作兜底说明
        }
        if (hit[0] == null) {
            root.recycle();
            long waitMs = a.optLong("timeout_ms", 0L);
            if (waitMs > 300) {
                Thread.sleep(300);
                a.put("timeout_ms", waitMs - 300);
                return clickText(ctx, a);
            }
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "主屏未找到文字「" + text + "」（text/desc 均无匹配）");
            o.put("tree_summary", treeSummary(0));
            o.put("hint", "先看 tree_summary 里的实际文字改词重试；树里没有再截图确认");
            return o.toString();
        }
        AccessibilityNodeInfo node = hit[0];
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        String matchedText = str(node.getText());
        String matchedDesc = str(node.getContentDescription());
        // 1) 优先无障碍 CLICK：本节点或最近的可点击祖先
        String via = null;
        AccessibilityNodeInfo cur = node;
        int up = 0;
        while (cur != null && up < 12) {
            if (cur.isClickable() && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                via = up == 0 ? "accessibility_click" : "accessibility_click_parent";
                break;
            }
            AccessibilityNodeInfo parent = cur.getParent();
            if (cur != node) cur.recycle();
            cur = parent;
            up++;
        }
        if (cur != null && cur != node) cur.recycle();
        // 2) 兜底：bounds 中心坐标无障碍手势点击（主屏）
        if (via == null) {
            if (r.width() <= 0 || r.height() <= 0) {
                node.recycle();
                root.recycle();
                return err("找到「" + text + "」但节点 bounds 为空且不可点击，无法点击；改用截图坐标");
            }
            boolean gestured = dispatchTap(svc, r.centerX(), r.centerY());
            via = gestured ? "gesture_center" : null;
            if (!gestured) {
                node.recycle();
                root.recycle();
                return err("找到「" + text + "」但 CLICK 与手势点击都失败（无障碍手势权限可能未授予）");
            }
        }
        node.recycle();
        root.recycle();
        JSONObject o = new JSONObject();
        o.put("display", 0);
        o.put("via", via);
        o.put("matched_text", matchedText);
        o.put("matched_desc", matchedDesc);
        JSONObject b = new JSONObject();
        b.put("left", r.left);
        b.put("top", r.top);
        b.put("right", r.right);
        b.put("bottom", r.bottom);
        b.put("center_x", r.centerX());
        b.put("center_y", r.centerY());
        o.put("bounds", b);
        return ok(o);
    }

    /** 找节点：精确匹配优先（整段遍历先找 exact），exact=false 时再包含匹配；index 取第几个匹配。 */
    private static void findNode(AccessibilityNodeInfo root, String text, boolean exactOnly,
                                 int index, AccessibilityNodeInfo[] hit) {
        if (root == null) return;
        List<AccessibilityNodeInfo> matches = new ArrayList<AccessibilityNodeInfo>();
        findNodeInner(root, text, true, matches, 0);
        if (matches.isEmpty() && !exactOnly) {
            findNodeInner(root, text, false, matches, 0);
        }
        if (!matches.isEmpty()) {
            int pick = Math.min(index, matches.size() - 1);
            hit[0] = matches.get(pick);
            for (int i = 0; i < matches.size(); i++) {
                if (i != pick) matches.get(i).recycle();
            }
        }
    }

    private static void findNodeInner(AccessibilityNodeInfo node, String text, boolean exact,
                                      List<AccessibilityNodeInfo> matches, int depth) {
        if (node == null || depth > 40 || matches.size() >= 100) return;
        String t = str(node.getText()).trim();
        String d = str(node.getContentDescription()).trim();
        boolean match = exact
                ? (t.equals(text) || d.equals(text))
                : (t.contains(text) || d.contains(text));
        if (match && (t.length() > 0 || d.length() > 0)) {
            matches.add(AccessibilityNodeInfo.obtain(node));
        }
        int n = node.getChildCount();
        for (int i = 0; i < n; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                findNodeInner(child, text, exact, matches, depth + 1);
                child.recycle();
            }
        }
    }

    private static boolean dispatchTap(AccessibilityService svc, int x, int y) {
        try {
            Path path = new Path();
            path.moveTo(x, y);
            GestureDescription gesture = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, 60))
                    .build();
            final CountDownLatch latch = new CountDownLatch(1);
            final boolean[] done = new boolean[]{false};
            boolean sent = svc.dispatchGesture(gesture,
                    new AccessibilityService.GestureResultCallback() {
                        @Override
                        public void onCompleted(GestureDescription g) {
                            done[0] = true;
                            latch.countDown();
                        }

                        @Override
                        public void onCancelled(GestureDescription g) {
                            latch.countDown();
                        }
                    }, null);
            if (!sent) return false;
            latch.await(2, TimeUnit.SECONDS);
            return done[0];
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 虚拟屏按文字点击（display>0）。无障碍 getWindows 常不覆盖虚拟屏
     * （实测 click_text 虚拟屏未测通），故四级链，任一级成功即返回：
     * 1) 无障碍该屏窗口找节点：ACTION_CLICK 祖先，失败用 bounds 中心坐标点；
     * 2) TaskExecutor vd_click，透传 displayId/display/exact/index；
     * 3) uiautomator dump --display <id>（系统 shell）解析 bounds 中心；
     * 4) 坐标点：vd_tap（透传 displayId）→ shell input -d <id> tap。
     * timeout_ms>0 时 1/2 级在期限内重试，3/4 级只在最后做一次（dump 慢）。
     */
    private static String clickTextVirtual(Context ctx, JSONObject a, String text, int display)
            throws Exception {
        boolean exact = a.optBoolean("exact", false);
        int index = Math.max(0, a.optInt("index", 0));
        long deadline = System.currentTimeMillis()
                + Math.max(0L, Math.min(30000L, a.optLong("timeout_ms", 0L)));
        String vdResult = null;
        while (true) {
            // 1) 无障碍窗口（该 display）
            AccessibilityService svc = requireA11y();
            if (svc != null) {
                List<AccessibilityWindowInfo> wins = windowsForDisplay(svc, display);
                if (wins != null) {
                    for (int i = 0; i < wins.size(); i++) {
                        if (wins.get(i).getDisplayId() != display) continue;
                        AccessibilityNodeInfo root = wins.get(i).getRoot();
                        if (root == null) continue;
                        AccessibilityNodeInfo[] hit = new AccessibilityNodeInfo[1];
                        findNode(root, text, exact, index, hit);
                        root.recycle();
                        if (hit[0] == null) continue;
                        AccessibilityNodeInfo node = hit[0];
                        Rect r = new Rect();
                        node.getBoundsInScreen(r);
                        String matched = str(node.getText());
                        String matchedDesc = str(node.getContentDescription());
                        String via = null;
                        AccessibilityNodeInfo cur = node;
                        int up = 0;
                        while (cur != null && up < 12) {
                            if (cur.isClickable() && cur.performAction(
                                    AccessibilityNodeInfo.ACTION_CLICK)) {
                                via = up == 0 ? "a11y_click" : "a11y_click_parent";
                                break;
                            }
                            AccessibilityNodeInfo parent = cur.getParent();
                            if (cur != node) cur.recycle();
                            cur = parent;
                            up++;
                        }
                        if (cur != null && cur != node) cur.recycle();
                        node.recycle();
                        if (via == null && r.width() > 0 && r.height() > 0) {
                            via = tapDisplay(ctx, display, r.centerX(), r.centerY());
                            if (via != null) via = "a11y_bounds+" + via;
                        }
                        if (via != null) {
                            JSONObject o = new JSONObject();
                            o.put("display", display);
                            o.put("via", via);
                            o.put("matched_text", matched);
                            o.put("matched_desc", matchedDesc);
                            o.put("center_x", r.centerX());
                            o.put("center_y", r.centerY());
                            return ok(o);
                        }
                    }
                }
            }
            // 2) vd_click（透传 displayId 等，旧版只传 text）
            try {
                JSONObject job = new JSONObject();
                job.put("action", "vd_click");
                job.put("text", text);
                job.put("displayId", display);
                job.put("display", display);
                job.put("exact", exact);
                job.put("index", index);
                TaskExecutor.Outcome out = TaskExecutor.execute(ctx,
                        "next-click-" + System.currentTimeMillis(), job.toString());
                vdResult = out.result;
                if (out.ok) {
                    JSONObject o = new JSONObject();
                    o.put("display", display);
                    o.put("via", "vd_click");
                    o.put("result", out.result);
                    return ok(o);
                }
            } catch (Exception e) {
                vdResult = String.valueOf(e);
            }
            if (System.currentTimeMillis() >= deadline) break;
            Thread.sleep(400);
        }
        // 3+4) uiautomator dump --display 解析中心坐标再点
        JSONObject tree = uiautomatorTree(ctx, display, 2000, "");
        if (tree != null) {
            JSONArray nodes = tree.optJSONArray("nodes");
            JSONObject hitNode = pickNode(nodes, text, exact, index);
            if (hitNode != null) {
                JSONObject b = hitNode.optJSONObject("bounds");
                int cx = b == null ? -1 : b.optInt("center_x", -1);
                int cy = b == null ? -1 : b.optInt("center_y", -1);
                if (cx >= 0 && cy >= 0) {
                    String via = tapDisplay(ctx, display, cx, cy);
                    if (via != null) {
                        JSONObject o = new JSONObject();
                        o.put("display", display);
                        o.put("via", "uiautomator_bounds+" + via);
                        o.put("matched_text", hitNode.optString("text", ""));
                        o.put("matched_desc", hitNode.optString("desc", ""));
                        o.put("center_x", cx);
                        o.put("center_y", cy);
                        return ok(o);
                    }
                }
            }
        }
        JSONObject o = new JSONObject();
        o.put("ok", false);
        o.put("display", display);
        o.put("error", "虚拟屏 display=" + display + " 未找到/点不到文字「" + text
                + "」（无障碍窗口、vd_click、uiautomator dump --display 均未命中）");
        if (vdResult != null) o.put("vd_click_result", clip(vdResult, 500));
        o.put("tree_summary", treeSummary(display));
        if (tree != null) o.put("uiautomator_node_count", tree.optInt("node_count", 0));
        o.put("hint", "先 vd_screenshot 看虚拟屏实际画面，再用 click_text 带 x/y+displayId 坐标点，或 vd_tap");
        return o.toString();
    }

    /** 在解析出的节点数组里按 text/desc 选节点：精确优先，exact=false 再包含匹配。 */
    private static JSONObject pickNode(JSONArray nodes, String text, boolean exact, int index) {
        if (nodes == null) return null;
        for (int pass = 0; pass < 2; pass++) {
            if (pass == 1 && exact) break;
            int seen = 0;
            for (int i = 0; i < nodes.length(); i++) {
                JSONObject n = nodes.optJSONObject(i);
                if (n == null) continue;
                String t = n.optString("text", "").trim();
                String d = n.optString("desc", "").trim();
                boolean m = pass == 0
                        ? (t.equals(text) || d.equals(text))
                        : (t.contains(text) || d.contains(text));
                if (m && (t.length() > 0 || d.length() > 0)) {
                    if (seen == index) return n;
                    seen++;
                }
            }
            if (seen > 0) break;
        }
        return null;
    }

    /** 指定 display 坐标点：vd_tap（透传 displayId）失败再 shell input -d。成功返回 via。 */
    private static String tapDisplay(Context ctx, int display, int x, int y) {
        try {
            JSONObject job = new JSONObject();
            job.put("action", "vd_tap");
            job.put("x", x);
            job.put("y", y);
            job.put("displayId", display);
            job.put("display", display);
            TaskExecutor.Outcome out = TaskExecutor.execute(ctx,
                    "next-tap-" + System.currentTimeMillis(), job.toString());
            if (out.ok) return "vd_tap";
        } catch (Exception ignored) {
        }
        try {
            JSONObject r = runScriptSystem(ctx,
                    "input -d " + display + " tap " + x + " " + y,
                    new ArrayList<String>(), new LinkedHashMap<String, String>(), 10000);
            if (r.optInt("exit", -1) == 0) return "input_display_tap";
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * uiautomator dump --display <id> 读指定屏控件树（系统 shell 通道 uid=2000）。
     * 只用 --display 形式：无参 dump 读的是主屏，拿来点虚拟屏会点错屏，绝不降级。
     * 失败/无节点返回 null。节点字段与 screenTree 的 walkTree 对齐。
     */
    private static JSONObject uiautomatorTree(Context ctx, int display, int maxNodes,
                                              String pkgFilter) {
        try {
            String file = "/data/local/tmp/muse-ui-" + display + ".xml";
            String script = "uiautomator dump --display " + display + " " + file
                    + " >/dev/null 2>&1; cat " + file + " 2>/dev/null; rm -f " + file;
            JSONObject r = runScriptSystem(ctx, script,
                    new ArrayList<String>(), new LinkedHashMap<String, String>(), 20000);
            String xml = r.optString("stdout", "");
            if (xml.indexOf("<node") < 0) return null;
            // 实测 uiautomator dump --display 在小米 Android17 忽略 display 返回主屏树；
            // 根节点尺寸超过虚拟屏即判定主屏树，绝不拿来点虚拟屏（会误点主屏）。
            if (display > 0) {
                java.util.regex.Matcher rm = Pattern.compile(
                        "bounds=\"\\[0,0\\]\\[(\\d+),(\\d+)\\]\"").matcher(xml);
                if (rm.find()) {
                    int rw = Integer.parseInt(rm.group(1));
                    int rh = Integer.parseInt(rm.group(2));
                    if (rw > VirtualDisplayManager.width()
                            || rh > VirtualDisplayManager.height()) return null;
                }
            }
            JSONArray nodes = new JSONArray();
            String pkg = "";
            java.util.regex.Matcher m = Pattern.compile("<node\\s+([^>]*?)/?>").matcher(xml);
            while (m.find() && nodes.length() < maxNodes) {
                String attrs = m.group(1);
                String nodePkg = xmlAttr(attrs, "package");
                if (pkgFilter != null && pkgFilter.length() > 0
                        && !pkgFilter.equals(nodePkg)) continue;
                if (pkg.length() == 0) pkg = nodePkg;
                JSONObject o = new JSONObject();
                o.put("text", clip(xmlAttr(attrs, "text"), 200));
                o.put("desc", clip(xmlAttr(attrs, "content-desc"), 200));
                o.put("class", xmlAttr(attrs, "class"));
                o.put("package", nodePkg);
                o.put("clickable", "true".equals(xmlAttr(attrs, "clickable")));
                o.put("editable", "true".equals(xmlAttr(attrs, "focused"))
                        || xmlAttr(attrs, "class").contains("EditText"));
                o.put("enabled", !"false".equals(xmlAttr(attrs, "enabled")));
                JSONObject b = new JSONObject();
                java.util.regex.Matcher bm = Pattern.compile(
                        "\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]")
                        .matcher(xmlAttr(attrs, "bounds"));
                if (bm.find()) {
                    int l = Integer.parseInt(bm.group(1)), t = Integer.parseInt(bm.group(2));
                    int rr = Integer.parseInt(bm.group(3)), bb = Integer.parseInt(bm.group(4));
                    b.put("left", l);
                    b.put("top", t);
                    b.put("right", rr);
                    b.put("bottom", bb);
                    b.put("center_x", (l + rr) / 2);
                    b.put("center_y", (t + bb) / 2);
                }
                o.put("bounds", b);
                nodes.put(o);
            }
            if (nodes.length() == 0) return null;
            JSONObject o = new JSONObject();
            o.put("display", display);
            o.put("package", pkg);
            o.put("node_count", nodes.length());
            o.put("truncated", nodes.length() >= maxNodes);
            o.put("nodes", nodes);
            o.put("source", "uiautomator_dump_display");
            o.put("hint", "无障碍未覆盖该屏，此树来自 uiautomator dump --display " + display
                    + "；click_text 同 display 可直接按文字点");
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    private static String xmlAttr(String attrs, String name) {
        java.util.regex.Matcher m = Pattern.compile(
                "(?:^|\\s)" + Pattern.quote(name) + "=\"([^\"]*)\"").matcher(attrs);
        if (!m.find()) return "";
        return m.group(1).replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }

    /** 当前树文字摘要（找不到时附带，作为改词/决定是否截图的依据）。 */
    private static JSONArray treeSummary(int display) {
        JSONArray arr = new JSONArray();
        try {
            AccessibilityService svc = requireA11y();
            if (svc == null) {
                arr.put("(无障碍未开启，无树摘要)");
                return arr;
            }
            List<AccessibilityNodeInfo> roots = new ArrayList<AccessibilityNodeInfo>();
            if (display == 0) {
                AccessibilityNodeInfo root = svc.getRootInActiveWindow();
                if (root != null) roots.add(root);
            } else {
                List<AccessibilityWindowInfo> wins = windowsForDisplay(svc, display);
                if (wins != null) {
                    for (int i = 0; i < wins.size(); i++) {
                        if (wins.get(i).getDisplayId() == display) {
                            AccessibilityNodeInfo root = wins.get(i).getRoot();
                            if (root != null) roots.add(root);
                        }
                    }
                }
            }
            for (int i = 0; i < roots.size(); i++) {
                collectTexts(roots.get(i), arr, 0);
                roots.get(i).recycle();
                if (arr.length() >= 50) break;
            }
            if (arr.length() == 0) arr.put("(树里没有任何 text/desc，建议截图)");
        } catch (Exception e) {
            try {
                arr.put("(树摘要失败: " + e + ")");
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    private static void collectTexts(AccessibilityNodeInfo node, JSONArray arr, int depth)
            throws Exception {
        if (node == null || depth > 40 || arr.length() >= 50) return;
        String t = str(node.getText()).trim();
        String d = str(node.getContentDescription()).trim();
        if (t.length() > 0) arr.put(clip(t, 80));
        else if (d.length() > 0) arr.put(clip(d, 80));
        int n = node.getChildCount();
        for (int i = 0; i < n; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectTexts(child, arr, depth + 1);
                child.recycle();
                if (arr.length() >= 50) return;
            }
        }
    }

    // ---------------------------------------------------------------- 通知

    private static final String NOTIFY_UNAUTHORIZED =
            "通知监听未授权：NextNotifyService 还没拿到通知使用权。请在系统设置>通知>通知使用权（或搜索「通知访问权限」）里给「Muse助手通知操作」授权；系统允许多个监听器并存，现有 AgentNotificationListener 不受影响。授权后新通知才会进入缓存";

    private static String notificationList(Context ctx, JSONObject a) throws Exception {
        if (!NextNotifyService.isAuthorized(ctx)) return err(NOTIFY_UNAUTHORIZED);
        String pkgFilter = a.optString("package", "").trim();
        int limit = a.optInt("limit", 50);
        if (limit <= 0) limit = 50;
        if (limit > 200) limit = 200;
        List<StatusBarNotification> list = NextNotifyService.snapshot();
        Collections.sort(list, new Comparator<StatusBarNotification>() {
            @Override
            public int compare(StatusBarNotification x, StatusBarNotification y) {
                long d = y.getPostTime() - x.getPostTime();
                return d > 0 ? 1 : (d < 0 ? -1 : 0);
            }
        });
        JSONArray arr = new JSONArray();
        for (int i = 0; i < list.size() && arr.length() < limit; i++) {
            StatusBarNotification sbn = list.get(i);
            if (pkgFilter.length() > 0 && !pkgFilter.equals(sbn.getPackageName())) continue;
            arr.put(notificationJson(sbn));
        }
        JSONObject o = new JSONObject();
        o.put("connected", NextNotifyService.isConnected());
        o.put("count", arr.length());
        o.put("notifications", arr);
        if (!NextNotifyService.isConnected()) {
            o.put("warning", "监听器已授权但当前未连接，列表为最后缓存，可能过期");
        }
        return ok(o);
    }

    private static JSONObject notificationJson(StatusBarNotification sbn) throws Exception {
        JSONObject o = new JSONObject();
        o.put("key", sbn.getKey());
        o.put("id", sbn.getKey());
        o.put("package", sbn.getPackageName());
        o.put("id", sbn.getId());
        o.put("tag", sbn.getTag() == null ? "" : sbn.getTag());
        o.put("post_time", sbn.getPostTime());
        o.put("ongoing", sbn.isOngoing());
        o.put("clearable", sbn.isClearable());
        Notification n = sbn.getNotification();
        Bundle ex = n == null ? null : n.extras;
        o.put("title", ex == null ? "" : str(ex.getCharSequence(Notification.EXTRA_TITLE)));
        String text = ex == null ? "" : str(ex.getCharSequence(Notification.EXTRA_TEXT));
        String big = ex == null ? "" : str(ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
        o.put("text", clip(text, 500));
        if (big.length() > 0 && !big.equals(text)) o.put("big_text", clip(big, 1000));
        JSONArray actions = new JSONArray();
        if (n != null && n.actions != null) {
            for (int i = 0; i < n.actions.length; i++) {
                Notification.Action act = n.actions[i];
                JSONObject ao = new JSONObject();
                ao.put("index", i);
                ao.put("title", str(act.title));
                RemoteInput[] ris = act.getRemoteInputs();
                ao.put("has_remote_input", ris != null && ris.length > 0);
                if (ris != null && ris.length > 0) {
                    JSONArray keys = new JSONArray();
                    for (int j = 0; j < ris.length; j++) keys.put(ris[j].getResultKey());
                    ao.put("remote_input_keys", keys);
                    ao.put("remote_input_label", str(ris[0].getLabel()));
                }
                actions.put(ao);
            }
        }
        o.put("actions", actions);
        boolean canReply = false;
        if (n != null && n.actions != null) {
            for (int i = 0; i < n.actions.length; i++) {
                RemoteInput[] ris = n.actions[i].getRemoteInputs();
                if (ris != null && ris.length > 0) { canReply = true; break; }
            }
        }
        o.put("can_reply", canReply);
        return o;
    }

    private static String notificationAction(Context ctx, JSONObject a, boolean reply)
            throws Exception {
        if (!NextNotifyService.isAuthorized(ctx)) return err(NOTIFY_UNAUTHORIZED);
        String key = a.optString("key", "").trim();
        if (key.length() == 0) return err("需要 key 参数（先 notification_list 拿）");
        StatusBarNotification sbn = NextNotifyService.get(key);
        if (sbn == null) {
            return err("通知不存在或已被移除/过期: key=" + key + "，请重新 notification_list");
        }
        Notification n = sbn.getNotification();
        if (n == null || n.actions == null || n.actions.length == 0) {
            return err("该通知没有 action 按钮（package=" + sbn.getPackageName() + "）");
        }
        String replyText = a.optString("text", a.optString("reply", ""));
        if (reply && replyText.length() == 0) return err("notification_reply 需要 text 参数");

        // 选 action：action_index 优先，其次 action_title，reply 时默认第一个带 RemoteInput 的
        Notification.Action chosen = null;
        int chosenIndex = -1;
        if (a.has("action_index")) {
            chosenIndex = a.optInt("action_index", -1);
            if (chosenIndex < 0 || chosenIndex >= n.actions.length) {
                return err("action_index 越界: " + chosenIndex + "，共 " + n.actions.length + " 个");
            }
            chosen = n.actions[chosenIndex];
        } else if (a.optString("action_title", "").length() > 0) {
            String want = a.optString("action_title", "").trim();
            for (int i = 0; i < n.actions.length; i++) {
                if (want.equals(str(n.actions[i].title).trim())) {
                    chosen = n.actions[i];
                    chosenIndex = i;
                    break;
                }
            }
            if (chosen == null) return err("没有标题为「" + want + "」的 action，先 notification_list 看 actions");
        } else if (reply) {
            for (int i = 0; i < n.actions.length; i++) {
                RemoteInput[] ris = n.actions[i].getRemoteInputs();
                if (ris != null && ris.length > 0) {
                    chosen = n.actions[i];
                    chosenIndex = i;
                    break;
                }
            }
            if (chosen == null) return err("该通知没有 RemoteInput 回复入口，不能内联回复");
        } else {
            return err("notification_action 需要 action_index 或 action_title");
        }

        if (chosen.actionIntent == null) {
            return err("action「" + str(chosen.title) + "」没有 PendingIntent，无法触发");
        }
        try {
            if (reply) {
                RemoteInput[] ris = chosen.getRemoteInputs();
                if (ris == null || ris.length == 0) {
                    return err("action「" + str(chosen.title) + "」不支持 RemoteInput 回复");
                }
                Intent fillIn = new Intent();
                Bundle results = new Bundle();
                for (int i = 0; i < ris.length; i++) {
                    results.putCharSequence(ris[i].getResultKey(), replyText);
                }
                RemoteInput.addResultsToIntent(ris, fillIn, results);
                chosen.actionIntent.send(ctx, 0, fillIn);
            } else {
                chosen.actionIntent.send();
            }
        } catch (PendingIntent.CanceledException e) {
            return err("通知 action 的 PendingIntent 已失效（通知可能已被处理）: " + e.getMessage());
        }
        JSONObject o = new JSONObject();
        o.put("key", key);
        o.put("package", sbn.getPackageName());
        o.put("action_index", chosenIndex);
        o.put("action_title", str(chosen.title));
        if (reply) o.put("replied_text", replyText);
        return ok(o);
    }

    // -------------------------------------------------------------- 剪贴板

    private static String clipboardGet(final Context ctx) throws Exception {
        final String[] holder = new String[]{null};
        final boolean[] has = new boolean[]{false};
        boolean done = runOnMain(new Runnable() {
            @Override
            public void run() {
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) return;
                ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence cs = clip.getItemAt(0).coerceToText(ctx);
                    holder[0] = cs == null ? "" : cs.toString();
                    has[0] = true;
                }
            }
        }, 3000);
        if (!done) return err("剪贴板读取超时（主线程无响应）");
        JSONObject o = new JSONObject();
        o.put("has_clip", has[0]);
        o.put("text", holder[0] == null ? "" : holder[0]);
        if (!has[0]) {
            o.put("note", "剪贴板为空或后台读取被系统限制（Android 10+ 后台读剪贴板受限，无障碍/前台时更可靠）");
        }
        return ok(o);
    }

    private static String clipboardSet(final Context ctx, JSONObject a) throws Exception {
        final String text = a.optString("text", "");
        final String label = a.optString("label", "muse");
        boolean done = runOnMain(new Runnable() {
            @Override
            public void run() {
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(label, text));
            }
        }, 3000);
        if (!done) return err("剪贴板写入超时（主线程无响应）");
        JSONObject o = new JSONObject();
        o.put("length", text.length());
        return ok(o);
    }

    private static boolean runOnMain(final Runnable r, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
            return true;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    r.run();
                } catch (Exception ignored) {
                }
                latch.countDown();
            }
        });
        try {
            return latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 文件

    /**
     * 路径白名单：/sdcard（外部存储）与本应用目录（files/cache/外部 files）。
     * canonical path 校验防 ../ 穿越与软链逃逸；其它路径（/data/data 其它应用、
     * /system 等）一律拒绝。相对路径按 /sdcard 下解析。
     */
    private static File resolveAllowed(Context ctx, String path) throws Exception {
        if (path == null || path.trim().length() == 0) throw new Exception("path 为空");
        String p = path.trim();
        File ext = Environment.getExternalStorageDirectory();
        if (p.equals("/sdcard") || p.startsWith("/sdcard/")) {
            p = ext.getAbsolutePath() + p.substring("/sdcard".length());
        } else if (!p.startsWith("/")) {
            p = new File(ext, p).getAbsolutePath();
        }
        File target = new File(p).getCanonicalFile();
        List<File> roots = new ArrayList<File>();
        roots.add(ext.getCanonicalFile());
        roots.add(ctx.getFilesDir().getCanonicalFile());
        roots.add(ctx.getCacheDir().getCanonicalFile());
        File extFiles = ctx.getExternalFilesDir(null);
        if (extFiles != null) roots.add(extFiles.getCanonicalFile());
        String tp = target.getAbsolutePath();
        for (int i = 0; i < roots.size(); i++) {
            String rp = roots.get(i).getAbsolutePath();
            if (tp.equals(rp) || tp.startsWith(rp + File.separator)) return target;
        }
        throw new Exception("路径不在允许范围（只允许 /sdcard 与本应用目录，拒绝系统/其它应用路径）: " + path);
    }

    private static String fileList(Context ctx, JSONObject a) throws Exception {
        String path = a.optString("path", "/sdcard");
        File dir = resolveAllowed(ctx, path);
        if (!dir.exists()) return err("目录不存在: " + dir.getAbsolutePath());
        if (!dir.isDirectory()) return err("不是目录: " + dir.getAbsolutePath());
        int limit = a.optInt("limit", 500);
        if (limit <= 0) limit = 500;
        if (limit > 2000) limit = 2000;
        boolean recursive = a.optBoolean("recursive", false);
        List<File> collected = new ArrayList<File>();
        collectFiles(dir, recursive, collected, 0);
        File[] files = collected.toArray(new File[collected.size()]);
        JSONArray arr = new JSONArray();
        int total = files == null ? 0 : files.length;
        if (files != null) {
            java.util.Arrays.sort(files, new Comparator<File>() {
                @Override
                public int compare(File x, File y) {
                    if (x.isDirectory() != y.isDirectory()) return x.isDirectory() ? -1 : 1;
                    return x.getName().compareToIgnoreCase(y.getName());
                }
            });
            for (int i = 0; i < files.length && arr.length() < limit; i++) {
                JSONObject o = new JSONObject();
                o.put("name", files[i].getName());
                o.put("path", files[i].getAbsolutePath());
                o.put("is_dir", files[i].isDirectory());
                o.put("size", files[i].isDirectory() ? 0 : files[i].length());
                o.put("modified", files[i].lastModified());
                arr.put(o);
            }
        }
        JSONObject o = new JSONObject();
        o.put("path", dir.getAbsolutePath());
        o.put("total", total);
        o.put("truncated", total > arr.length());
        o.put("entries", arr);
        return ok(o);
    }

    private static void collectFiles(File dir, boolean recursive, List<File> out, int depth) {
        if (depth > 10 || out.size() >= 5000) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (int i = 0; i < files.length; i++) {
            out.add(files[i]);
            if (recursive && files[i].isDirectory()) {
                collectFiles(files[i], true, out, depth + 1);
            }
        }
    }

    private static String fileDownload(Context ctx, JSONObject a) throws Exception {
        File f = resolveAllowed(ctx, a.optString("path", ""));
        if (!f.exists()) return err("文件不存在: " + f.getAbsolutePath());
        if (f.isDirectory()) return err("是目录不能下载，用 file_list: " + f.getAbsolutePath());
        long size = f.length();
        long offset = a.optLong("offset", 0L);
        if (offset < 0) offset = 0;
        if (offset > size) return err("offset 超过文件大小: offset=" + offset + " size=" + size);
        long maxBytes = a.optLong("max_bytes", 5L * 1024 * 1024);
        if (maxBytes <= 0) maxBytes = 5L * 1024 * 1024;
        if (maxBytes > 20L * 1024 * 1024) maxBytes = 20L * 1024 * 1024;
        long remaining = size - offset;
        long length;
        if (a.has("length")) {
            length = a.optLong("length", 0L);
            if (length <= 0) return err("length 必须 > 0");
            if (length > maxBytes) {
                return err("单片 length=" + length + " 超过 max_bytes=" + maxBytes
                        + "，请分片：多次调用并递增 offset（文件大小 " + size + "）");
            }
            if (length > remaining) length = remaining;
        } else if (a.optBoolean("_max_bytes_explicit", false)) {
            length = Math.min(remaining, maxBytes);
        } else {
            if (remaining > maxBytes) {
                return err("文件剩余 " + remaining + " 字节超过单次上限 max_bytes=" + maxBytes
                        + "，请分片下载：传 offset/length 多次调用（文件大小 " + size + "）");
            }
            length = remaining;
        }
        byte[] buf = new byte[(int) length];
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            raf.seek(offset);
            int read = 0;
            while (read < buf.length) {
                int r = raf.read(buf, read, buf.length - read);
                if (r < 0) break;
                read += r;
            }
            if (read < buf.length) {
                byte[] trimmed = new byte[read];
                System.arraycopy(buf, 0, trimmed, 0, read);
                buf = trimmed;
            }
        } finally {
            raf.close();
        }
        JSONObject o = new JSONObject();
        o.put("path", f.getAbsolutePath());
        o.put("size", size);
        o.put("offset", offset);
        o.put("bytes", buf.length);
        o.put("next_offset", offset + buf.length);
        o.put("eof", offset + buf.length >= size);
        o.put("sha256", sha256Hex(buf));
        o.put("data_base64", Base64.encodeToString(buf, Base64.NO_WRAP));
        return ok(o);
    }

    private static String fileUpload(Context ctx, JSONObject a) throws Exception {
        File f = resolveAllowed(ctx, a.optString("path", ""));
        String b64 = a.optString("data_base64", a.optString("base64", a.optString("data", "")));
        if (b64.length() == 0 && !a.optBoolean("allow_empty", false)) {
            return err("file_upload 需要 data_base64 参数");
        }
        byte[] data;
        try {
            data = Base64.decode(b64, Base64.DEFAULT);
        } catch (Exception e) {
            return err("data_base64 解码失败: " + e.getMessage());
        }
        if (data.length > 10 * 1024 * 1024) {
            return err("单片 " + data.length + " 字节超过 10MB 上限，请分片上传（offset 递增）");
        }
        long offset = a.has("offset") ? a.optLong("offset", 0L)
                : (a.optBoolean("append", false) && f.exists() ? f.length() : 0L);
        if (offset < 0) return err("offset 不能为负");
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) {
            // 父目录也必须在白名单内（resolveAllowed 已校验目标，父目录是其前缀，安全）
            if (!parent.mkdirs()) return err("无法创建父目录: " + parent.getAbsolutePath());
        }
        if (f.isDirectory()) return err("目标是目录: " + f.getAbsolutePath());
        if (offset == 0) {
            FileOutputStream fos = new FileOutputStream(f, false);
            try {
                fos.write(data);
            } finally {
                fos.close();
            }
        } else {
            if (!f.exists()) return err("offset>0 但文件不存在，先以 offset=0 上传第一片");
            if (offset > f.length()) {
                return err("offset=" + offset + " 超过当前文件大小 " + f.length() + "，分片顺序错误");
            }
            RandomAccessFile raf = new RandomAccessFile(f, "rw");
            try {
                raf.seek(offset);
                raf.write(data);
                raf.setLength(offset + data.length);
            } finally {
                raf.close();
            }
        }
        String wantSha = a.optString("sha256", "").trim().toLowerCase();
        if (wantSha.length() == 64) {
            String actual = sha256File(f);
            if (!wantSha.equals(actual)) {
                return err("写入后 sha256 校验不符: 期望 " + wantSha + " 实际 " + actual
                        + "（文件已写入 " + f.getAbsolutePath() + "，请检查分片）");
            }
        }
        JSONObject o = new JSONObject();
        o.put("path", f.getAbsolutePath());
        o.put("written", data.length);
        o.put("offset", offset);
        o.put("size", f.length());
        return ok(o);
    }

    // ---------------------------------------------------------------- 脚本

    private static final String PREFS = "next_features";
    private static final Pattern SCRIPT_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /** 危险命令清单：只警告不拦截（预检结果 warnings 里提示）。 */
    private static final String[][] DANGEROUS = new String[][]{
            {"rm\\s+(-[a-zA-Z]*r[a-zA-Z]*f|-[a-zA-Z]*f[a-zA-Z]*r)\\s+/(\\s|$|\\*)", "rm -rf / 类递归删除根目录"},
            {"\\bmkfs\\b", "mkfs 格式化文件系统"},
            {"\\bdd\\b[^\\n]*\\bof=/dev/", "dd 写块设备"},
            {">\\s*/dev/block/", "重定向写块设备"},
            {"\\b(reboot|shutdown|poweroff|halt)\\b", "重启/关机"},
            {"\\bsetenforce\\s+0\\b", "关闭 SELinux 强制模式"},
            {"\\bpm\\s+(uninstall|clear)\\b", "卸载应用/清应用数据"},
            {"\\bchmod\\s+(-R\\s+)?777\\s+/", "chmod 777 根路径"},
            {"\\b(curl|wget)\\b[^\\n|]*\\|\\s*(sh|bash)\\b", "下载后直接管道执行 shell"},
            {":\\(\\)\\s*\\{", "fork 炸弹特征"},
            {"\\bkillall\\b|\\bkill\\s+-9\\s+-1\\b", "批量杀进程"},
            {"\\bsvc\\s+(data|wifi)\\s+disable\\b", "关闭移动数据/WiFi（可能断远程连接）"},
            {"\\bsettings\\s+put\\s+global\\s+airplane_mode_on\\s+1", "开启飞行模式（会断远程连接）"},
            {"\\bwipe\\b|\\bfactory[_ ]?reset\\b", "恢复出厂相关"},
    };

    private static File scriptsDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "scripts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static File pendingDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "scripts-pending");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String normalizeScriptName(String name) throws Exception {
        String n = name == null ? "" : name.trim();
        if (n.endsWith(".sh")) n = n.substring(0, n.length() - 3);
        if (!SCRIPT_NAME.matcher(n).matches() || n.contains("..")) {
            throw new Exception("脚本名不合法（只允许字母数字 . _ -，1-64 字符）: " + name);
        }
        return n;
    }

    private static String scriptPolicyValue(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String p = sp.getString("script_policy", "approve");
        if (!"free".equals(p) && !"approve".equals(p) && !"deny".equals(p)) p = "approve";
        return p;
    }

    private static String scriptPolicy(Context ctx, JSONObject a) throws Exception {
        String want = a.optString("policy", "").trim().toLowerCase();
        if (want.length() > 0) {
            if (!"free".equals(want) && !"approve".equals(want) && !"deny".equals(want)) {
                return err("policy 只能是 free/approve/deny");
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString("script_policy", want).apply();
        }
        JSONObject o = new JSONObject();
        o.put("policy", scriptPolicyValue(ctx));
        o.put("meaning", "free=直接保存 approve=保存需批准(默认) deny=拒绝保存；内联 script_run 不受保存策略限制");
        return ok(o);
    }

    /** 预检：sh -n 语法检查 + 危险命令警告（不拦截）。返回 {syntax_ok, syntax_error, warnings[]}。 */
    private static JSONObject precheck(Context ctx, String script) throws Exception {
        JSONObject o = new JSONObject();
        JSONArray warnings = new JSONArray();
        for (int i = 0; i < DANGEROUS.length; i++) {
            if (Pattern.compile(DANGEROUS[i][0]).matcher(script).find()) {
                warnings.put(DANGEROUS[i][1]);
            }
        }
        o.put("warnings", warnings);
        File tmp = new File(ctx.getCacheDir(), "next-precheck-" + System.nanoTime() + ".sh");
        try {
            writeFile(tmp, script);
            ProcResult r = runProcess(new String[]{"/system/bin/sh", "-n", tmp.getAbsolutePath()},
                    10000);
            o.put("syntax_ok", r.exit == 0 && !r.timedOut);
            if (r.exit != 0) o.put("syntax_error", clip(r.stderr + r.stdout, 1000));
        } catch (Exception e) {
            o.put("syntax_ok", false);
            o.put("syntax_error", "预检执行失败: " + e);
        } finally {
            tmp.delete();
        }
        return o;
    }

    private static String scriptSave(Context ctx, JSONObject a) throws Exception {
        String name = normalizeScriptName(a.optString("name", ""));
        String script = a.optString("script", a.optString("content", ""));
        if (script.length() == 0) return err("script_save 需要 script 内容");
        if (script.length() > 1024 * 1024) return err("脚本超过 1MB 上限");
        JSONObject check = precheck(ctx, script);
        if (!check.optBoolean("syntax_ok", false)) {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "脚本语法检查未通过，未保存");
            o.put("precheck", check);
            return o.toString();
        }
        if (a.has("overwrite") && !a.optBoolean("overwrite", true)
                && new File(scriptsDir(ctx), name + ".sh").exists()) {
            return err("脚本已存在且 overwrite=false: " + name);
        }
        String description = a.optString("description", "");
        String policy = scriptPolicyValue(ctx);
        if ("deny".equals(policy)) {
            return err("当前保存策略为 deny，拒绝保存脚本（script_policy 改策略后重试）");
        }
        if ("approve".equals(policy)) {
            File pending = new File(pendingDir(ctx), name + ".sh");
            writeFile(pending, script);
            if (description.length() > 0) {
                writeFile(new File(pendingDir(ctx), name + ".desc"), description);
            }
            notifyScriptPending(ctx, name, check.optJSONArray("warnings"));
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("pending", true);
            o.put("policy", policy);
            o.put("precheck", check);
            o.put("hint", "已存待批准区并发出通知；界面批准或调用 script_approve{name:" + name
                    + "} 后才正式保存（批准前 script_run 按名找不到它）");
            return ok(o);
        }
        File target = new File(scriptsDir(ctx), name + ".sh");
        writeFile(target, script);
        if (description.length() > 0) {
            writeFile(new File(scriptsDir(ctx), name + ".desc"), description);
        }
        JSONObject o = new JSONObject();
        o.put("name", name);
        o.put("pending", false);
        o.put("policy", policy);
        o.put("path", target.getAbsolutePath());
        o.put("precheck", check);
        return ok(o);
    }

    private static String scriptApprove(Context ctx, JSONObject a) throws Exception {
        String name = normalizeScriptName(a.optString("name", ""));
        boolean approve = a.optBoolean("approve", true);
        File pending = new File(pendingDir(ctx), name + ".sh");
        if (!pending.exists()) return err("没有待批准脚本: " + name);
        JSONObject o = new JSONObject();
        o.put("name", name);
        if (!approve) {
            pending.delete();
            new File(pendingDir(ctx), name + ".desc").delete();
            o.put("approved", false);
            o.put("note", "已拒绝并删除待批准脚本");
            return ok(o);
        }
        String script = readFile(pending);
        File target = new File(scriptsDir(ctx), name + ".sh");
        writeFile(target, script);
        pending.delete();
        File pendingDesc = new File(pendingDir(ctx), name + ".desc");
        if (pendingDesc.exists()) {
            writeFile(new File(scriptsDir(ctx), name + ".desc"), readFile(pendingDesc));
            pendingDesc.delete();
        }
        o.put("approved", true);
        o.put("path", target.getAbsolutePath());
        return ok(o);
    }

    private static String scriptList(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        o.put("policy", scriptPolicyValue(ctx));
        o.put("scripts", listScriptDir(scriptsDir(ctx)));
        o.put("pending", listScriptDir(pendingDir(ctx)));
        return ok(o);
    }

    private static JSONArray listScriptDir(File dir) throws Exception {
        JSONArray arr = new JSONArray();
        File[] files = dir.listFiles();
        if (files == null) return arr;
        java.util.Arrays.sort(files);
        for (int i = 0; i < files.length; i++) {
            if (!files[i].isFile() || files[i].getName().endsWith(".desc")) continue;
            JSONObject o = new JSONObject();
            String n = files[i].getName();
            o.put("name", n.endsWith(".sh") ? n.substring(0, n.length() - 3) : n);
            o.put("size", files[i].length());
            o.put("modified", files[i].lastModified());
            File desc = new File(dir, o.optString("name") + ".desc");
            if (desc.exists()) o.put("description", clip(readFile(desc), 200));
            arr.put(o);
        }
        return arr;
    }

    private static void notifyScriptPending(Context ctx, String name, JSONArray warnings) {
        try {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            String channelId = "next_scripts";
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(channelId,
                        "脚本保存批准", NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(ch);
            }
            String warn = warnings != null && warnings.length() > 0
                    ? "（含危险命令警告 " + warnings.length() + " 条）" : "";
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, channelId)
                    : new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle("脚本待批准: " + name)
                    .setContentText("新脚本已存待批准区" + warn + "，批准后才能按名运行")
                    .setAutoCancel(true);
            nm.notify(("script-" + name).hashCode(), b.build());
        } catch (Exception ignored) {
            // 通知权限未授予等情况不影响保存流程，script_list 仍可见 pending
        }
    }

    private static String scriptRun(Context ctx, JSONObject a) throws Exception {
        String script;
        String source;
        if (a.optString("script", "").length() > 0) {
            script = a.optString("script", "");
            source = "inline";
        } else if (a.optString("name", "").length() > 0) {
            String name = normalizeScriptName(a.optString("name", ""));
            File f = new File(scriptsDir(ctx), name + ".sh");
            if (!f.exists()) {
                File p = new File(pendingDir(ctx), name + ".sh");
                if (p.exists()) {
                    return err("脚本「" + name + "」还在待批准区，先 script_approve 批准再运行");
                }
                return err("脚本不存在: " + name + "（script_list 看已保存脚本）");
            }
            script = readFile(f);
            source = "saved:" + name;
        } else {
            return err("script_run 需要 name（已保存脚本）或 script（内联）");
        }
        if (script.length() > 1024 * 1024) return err("脚本超过 1MB 上限");
        JSONObject check = precheck(ctx, script);
        if (!check.optBoolean("syntax_ok", false)) {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "脚本语法检查未通过，未运行");
            o.put("precheck", check);
            return o.toString();
        }
        long timeoutMs = a.has("timeout_ms") ? a.optLong("timeout_ms", 30000L)
                : a.optLong("timeout_sec", 30L) * 1000L;
        if (timeoutMs <= 0) timeoutMs = 30000L;
        if (timeoutMs > 120000L) timeoutMs = 120000L;
        List<String> scriptArgs = new ArrayList<String>();
        Map<String, String> scriptEnv = new LinkedHashMap<String, String>();
        JSONArray ja = a.optJSONArray("args");
        if (ja != null) {
            for (int i = 0; i < ja.length(); i++) scriptArgs.add(String.valueOf(ja.opt(i)));
        }
        JSONObject jo = a.optJSONObject("args");
        if (jo != null) {
            java.util.Iterator<String> keys = jo.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (k.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                    scriptEnv.put(k, String.valueOf(jo.opt(k)));
                }
            }
        }
        boolean system = a.optBoolean("system", true);
        JSONObject o = system
                ? runScriptSystem(ctx, script, scriptArgs, scriptEnv, timeoutMs)
                : runScriptApp(ctx, script, scriptArgs, scriptEnv, timeoutMs);
        o.put("source", source);
        o.put("precheck", check);
        return ok(o);
    }

    /**
     * 系统级运行（默认）：经 TaskExecutor shell 通道（AdbWireless/Shizuku uid=2000，
     * 与现有插件体系一致）。脚本 base64 落 /data/local/tmp，stdout/stderr 分开
     * 重定向后 base64 回传解析；toybox timeout 控超时。
     */
    private static JSONObject runScriptSystem(Context ctx, String script,
                                              List<String> scriptArgs,
                                              Map<String, String> scriptEnv, long timeoutMs)
            throws Exception {
        String b64 = Base64.encodeToString(script.getBytes("UTF-8"), Base64.NO_WRAP);
        String tag = "muse-next-" + System.currentTimeMillis() + "-"
                + new Random().nextInt(100000);
        StringBuilder argStr = new StringBuilder();
        for (int i = 0; i < scriptArgs.size(); i++) {
            argStr.append(' ').append(shellQuote(scriptArgs.get(i)));
        }
        long timeoutSec = Math.max(1L, timeoutMs / 1000L);
        StringBuilder envStr = new StringBuilder();
        for (Map.Entry<String, String> e : scriptEnv.entrySet()) {
            envStr.append("export ").append(e.getKey()).append('=')
                    .append(shellQuote(e.getValue())).append("; ");
        }
        String inner = envStr + "f=/data/local/tmp/" + tag + ".sh; o=$f.out; e=$f.err; "
                + "printf %s " + shellQuote(b64) + " | base64 -d > $f; "
                + "timeout -s KILL " + timeoutSec + " /system/bin/sh $f" + argStr
                + " >$o 2>$e; ec=$?; "
                + "echo __NEXT_EXIT__$ec; echo __NEXT_STDOUT_B64__; "
                + "head -c 16384 $o 2>/dev/null | base64; "
                + "echo __NEXT_STDERR_B64__; head -c 16384 $e 2>/dev/null | base64; "
                + "rm -f $f $o $e";
        JSONObject job = new JSONObject();
        job.put("action", "shell");
        job.put("cmd", inner);
        TaskExecutor.Outcome out = TaskExecutor.execute(ctx, tag, job.toString());
        String result = out.result == null ? "" : out.result;
        JSONObject o = new JSONObject();
        o.put("channel", "system");
        o.put("degraded", out.degraded);
        int exitIdx = result.indexOf("__NEXT_EXIT__");
        if (exitIdx < 0) {
            // 通道异常（如 shell 不可用）：原样返回，exit 未知
            o.put("exit", -1);
            o.put("stdout", "");
            o.put("stderr", clip(result, 4000));
            o.put("timed_out", false);
            return o;
        }
        String tail = result.substring(exitIdx + "__NEXT_EXIT__".length());
        int nl = tail.indexOf('\n');
        int exit = -1;
        try {
            exit = Integer.parseInt(tail.substring(0, nl < 0 ? tail.length() : nl).trim());
        } catch (Exception ignored) {
        }
        o.put("exit", exit);
        o.put("timed_out", exit == 137 || exit == 124);
        o.put("stdout", decodeSection(tail, "__NEXT_STDOUT_B64__", "__NEXT_STDERR_B64__"));
        o.put("stderr", decodeSection(tail, "__NEXT_STDERR_B64__", null));
        if (exit == 127 && o.optString("stderr").contains("timeout")) {
            o.put("note", "设备 toybox 无 timeout 命令，脚本可能未运行；可传 system=false 走应用进程运行");
        }
        return o;
    }

    private static String decodeSection(String tail, String startMark, String endMark) {
        try {
            int s = tail.indexOf(startMark);
            if (s < 0) return "";
            s += startMark.length();
            int e = endMark == null ? tail.length() : tail.indexOf(endMark, s);
            if (e < 0) e = tail.length();
            String b64 = tail.substring(s, e).replaceAll("\\s", "");
            if (b64.length() == 0) return "";
            return new String(Base64.decode(b64, Base64.DEFAULT), "UTF-8");
        } catch (Exception ex) {
            return "";
        }
    }

    /** 应用进程运行（system=false）：ProcessBuilder，stdout/stderr 天然分离。 */
    private static JSONObject runScriptApp(Context ctx, String script,
                                           List<String> scriptArgs,
                                           Map<String, String> scriptEnv, long timeoutMs)
            throws Exception {
        File tmp = new File(ctx.getCacheDir(), "next-run-" + System.nanoTime() + ".sh");
        try {
            writeFile(tmp, script);
            List<String> cmd = new ArrayList<String>();
            cmd.add("/system/bin/sh");
            cmd.add(tmp.getAbsolutePath());
            cmd.addAll(scriptArgs);
            ProcResult r = runProcess(cmd.toArray(new String[cmd.size()]), timeoutMs, scriptEnv);
            JSONObject o = new JSONObject();
            o.put("channel", "app");
            o.put("exit", r.exit);
            o.put("timed_out", r.timedOut);
            o.put("stdout", clip(r.stdout, 24000));
            o.put("stderr", clip(r.stderr, 24000));
            return o;
        } finally {
            tmp.delete();
        }
    }

    private static final class ProcResult {
        int exit = -1;
        boolean timedOut = false;
        String stdout = "";
        String stderr = "";
    }

    private static ProcResult runProcess(String[] cmd, final long timeoutMs) throws Exception {
        return runProcess(cmd, timeoutMs, null);
    }

    private static ProcResult runProcess(String[] cmd, final long timeoutMs,
                                         Map<String, String> env) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (env != null && !env.isEmpty()) pb.environment().putAll(env);
        Process p = pb.start();
        final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread tOut = pump(p.getInputStream(), outBuf);
        Thread tErr = pump(p.getErrorStream(), errBuf);
        long deadline = System.currentTimeMillis() + timeoutMs;
        ProcResult r = new ProcResult();
        while (true) {
            try {
                r.exit = p.exitValue();
                break;
            } catch (IllegalThreadStateException e) {
                if (System.currentTimeMillis() >= deadline) {
                    r.timedOut = true;
                    p.destroy();
                    long killDeadline = System.currentTimeMillis() + 2000;
                    while (System.currentTimeMillis() < killDeadline) {
                        try {
                            r.exit = p.exitValue();
                            break;
                        } catch (IllegalThreadStateException e2) {
                            Thread.sleep(50);
                        }
                    }
                    break;
                }
                Thread.sleep(50);
            }
        }
        tOut.join(2000);
        tErr.join(2000);
        r.stdout = outBuf.toString("UTF-8");
        r.stderr = errBuf.toString("UTF-8");
        return r;
    }

    private static Thread pump(final InputStream in, final ByteArrayOutputStream buf) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        synchronized (buf) {
                            if (buf.size() < 262144) buf.write(b, 0, n);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    // -------------------------------------------------------------- 浏览器

    /**
     * 反射调用 NextBrowser（另一子任务评估完整 Chromium 内核）。
     * 约定：public static String open(Context, JSONObject) / status(Context)，
     * 返回 JSON 字符串。类不存在时返回明确未实现，不产生编译依赖。
     */
    private static String browserCall(Context ctx, JSONObject a, boolean open) throws Exception {
        Class<?> cls;
        try {
            cls = Class.forName("com.jj.museagent.next.NextBrowser");
        } catch (ClassNotFoundException e) {
            return err("浏览器未实现：NextBrowser 类不存在（完整 Chromium 内核评估/集成中），"
                    + (open ? "browser_open" : "browser_status") + " 暂不可用");
        }
        try {
            Method m = open
                    ? cls.getMethod("open", Context.class, JSONObject.class)
                    : cls.getMethod("status", Context.class);
            Object ret = open ? m.invoke(null, ctx, a) : m.invoke(null, ctx);
            String s = ret == null ? "" : String.valueOf(ret);
            try {
                JSONObject parsed = new JSONObject(s);
                if (!parsed.has("ok")) parsed.put("ok", true);
                return parsed.toString();
            } catch (Exception notJson) {
                JSONObject o = new JSONObject();
                o.put("result", s);
                return ok(o);
            }
        } catch (NoSuchMethodException e) {
            return err("NextBrowser 存在但缺少约定方法 "
                    + (open ? "open(Context,JSONObject)" : "status(Context)") + ": " + e.getMessage());
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            return err("NextBrowser 调用失败: " + cause);
        }
    }

    // ---------------------------------------------------------------- 工具

    private static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static void writeFile(File f, String content) throws Exception {
        FileOutputStream fos = new FileOutputStream(f, false);
        try {
            fos.write(content.getBytes("UTF-8"));
        } finally {
            fos.close();
        }
    }

    private static String readFile(File f) throws Exception {
        FileInputStream fis = new FileInputStream(f);
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = fis.read(b)) > 0) buf.write(b, 0, n);
            return buf.toString("UTF-8");
        } finally {
            fis.close();
        }
    }

    private static String sha256File(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            FileInputStream fis = new FileInputStream(f);
            try {
                byte[] b = new byte[8192];
                int n;
                while ((n = fis.read(b)) > 0) md.update(b, 0, n);
            } finally {
                fis.close();
            }
            StringBuilder sb = new StringBuilder();
            byte[] digest = md.digest();
            for (int i = 0; i < digest.length; i++) {
                sb.append(String.format("%02x", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < digest.length; i++) {
                sb.append(String.format("%02x", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
