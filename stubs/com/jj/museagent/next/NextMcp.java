package com.jj.museagent.next;

import android.content.Context;

import com.jj.museagent.AgentService;
import com.jj.museagent.DeviceInfo;
import com.jj.museagent.TaskExecutor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Locale;

/**
 * 【占位 STUB，待替换】MCP 入口，LocalServer.handleMcp 经 smali 补丁委托到这里。
 * 签名与真实现一致（smali 委托 invoke 后 move-result 丢弃返回值）：
 *   boolean handle(Context, Socket, String method, String body, String peer,
 *          String tier, boolean keepAlive) throws Exception
 * 鉴权/档位判定已由调用方 LocalServer.handle 完成，tier 为 "readonly" 或全权；
 * 本类不得绕过 tier。真实现需补：MCP 2026-07-28 无状态 + server/discover、
 * initialize 协商 2025-11-25/2025-06-18/2025-03-26/2024-11-05、完整 inputSchema、
 * 高级工具（控件树/剪贴板/文件/通知回复等）。
 * 本 stub 保持旧行为子集：initialize(2024-11-05)/ping/tools/list(24 工具名)/
 * tools/call(只读拦截 + TaskExecutor.execute)，保证管线包不比 0.6.4 退化太多。
 */
public final class NextMcp {
    private NextMcp() {}

    private static final String[][] TOOLS = {
        {"shell", "执行系统级 shell 命令"}, {"status", "设备状态"},
        {"install", "静默安装 APK"}, {"uninstall", "静默卸载应用"},
        {"settings", "改/查系统设置"}, {"apps", "列已装应用"},
        {"launch", "启动应用"}, {"stop", "停止应用"},
        {"foreground", "前台应用"}, {"broadcast", "发送广播(typed extras)"},
        {"intent", "发送Intent"}, {"command", "常用指令库"},
        {"commands", "指令库列表"},
        {"amap_navi", "高德导航换目的地 lat/lon/dname 一条链回读验收"},
        {"amap_end", "高德结束导航"}, {"amap_plan", "高德路线规划 dlat/dlon/dname"},
        {"amap_search", "高德关键字搜索 keywords"},
        {"amap_nearby", "高德周边搜索 keywords/lat/lon"},
        {"amap_status", "高德回读终点剩余路况定位"},
        {"plugin_install", "远程下发插件 url zip或内联script"},
        {"plugin_list", "插件列表版本"},
        {"plugin_run", "打开运行插件 name/command/args"},
        {"plugin_update", "插件自动更新检查 name"},
        {"plugin_remove", "删除插件 name"},
    };

    private static boolean isReadOnlyTool(String name) {
        return "status".equals(name) || "apps".equals(name)
                || "foreground".equals(name) || "amap_status".equals(name)
                || "commands".equals(name) || "plugin_list".equals(name);
    }

    public static boolean handle(Context context, Socket socket, String method, String body,
                              String peer, String tier, boolean keepAlive) throws Exception {
        try { AgentService.triggerHandshake(context, "mcp"); } catch (Throwable ignored) {}
        try { AgentService.wakeLoop(); } catch (Throwable ignored) {}
        try { AgentService.holdWakeLockBriefly(context, 30000L); } catch (Throwable ignored) {}
        if (!"POST".equals(method)) {
            respond(socket, 200,
                    "{\"ok\":true,\"mcp\":true,\"transport\":\"streamable-http-jsonrpc\"}",
                    keepAlive);
            return true;
        }
        try {
            JSONObject req = new JSONObject(body);
            Object id = req.opt("id");
            if (id == null) id = JSONObject.NULL;
            String m = req.optString("method", "");
            JSONObject resp = new JSONObject().put("jsonrpc", "2.0").put("id", id);
            if ("initialize".equals(m)) {
                resp.put("result", new JSONObject()
                        .put("protocolVersion", "2024-11-05")
                        .put("capabilities", new JSONObject().put("tools", new JSONObject()))
                        .put("serverInfo", new JSONObject().put("name", "muse-agent")
                                .put("version", DeviceInfo.appVersion(context))));
            } else if ("tools/list".equals(m)) {
                JSONArray arr = new JSONArray();
                for (String[] t : TOOLS) {
                    arr.put(new JSONObject().put("name", t[0]).put("description", t[1])
                            .put("inputSchema", new JSONObject().put("type", "object")
                                    .put("properties", new JSONObject()
                                            .put("cmd", new JSONObject().put("type", "string"))
                                            .put("package", new JSONObject().put("type", "string")))));
                }
                resp.put("result", new JSONObject().put("tools", arr));
            } else if ("tools/call".equals(m)) {
                JSONObject params = req.optJSONObject("params");
                String name = params == null ? ""
                        : params.optString("name", "").trim().toLowerCase(Locale.US);
                JSONObject args = params == null ? null : params.optJSONObject("arguments");
                if ("readonly".equals(tier) && !isReadOnlyTool(name)) {
                    resp.put("result", toolResult(true,
                            "只读权限已拦截写工具 " + name
                            + "（readonly 令牌或公网只读档）；换全权令牌或在应用里改全权档位后重试"));
                    respond(socket, 200, resp.toString(), keepAlive);
                    return true;
                }
                JSONObject task = new JSONObject().put("action", name);
                if (args != null) {
                    Iterator<String> keys = args.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        if (!"action".equals(k) && !"tasks".equals(k)) task.put(k, args.opt(k));
                    }
                }
                task.put("action", name);
                TaskExecutor.Outcome outcome;
                try { AgentService.acquireTaskWakeLock(context); } catch (Throwable ignored) {}
                try {
                    outcome = TaskExecutor.execute(context,
                            "mcp-" + System.currentTimeMillis(), task.toString());
                } finally {
                    try { AgentService.releaseTaskWakeLock(); } catch (Throwable ignored) {}
                }
                resp.put("result", toolResult(!outcome.ok, outcome.result));
            } else if ("ping".equals(m)) {
                resp.put("result", new JSONObject());
            } else if (m.startsWith("notifications/")) {
                respond(socket, 202, "{}", keepAlive);
                return true;
            } else {
                resp.put("error", new JSONObject().put("code", -32601)
                        .put("message", "method not found: " + m));
            }
            respond(socket, 200, resp.toString(), keepAlive);
        } catch (Exception e) {
            respond(socket, 400,
                    "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,"
                    + "\"message\":\"parse error\"}}", keepAlive);
        }
        return true;
    }

    private static JSONObject toolResult(boolean isError, String text) throws Exception {
        return new JSONObject().put("isError", isError)
                .put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text").put("text", text == null ? "" : text)));
    }

    private static void respond(Socket socket, int code, String body, boolean keepAlive)
            throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        OutputStream out = socket.getOutputStream();
        String head = "HTTP/1.1 " + code + " " + reason(code)
                + "\r\nContent-Type: application/json; charset=utf-8"
                + "\r\nContent-Length: " + bytes.length
                + (keepAlive ? "\r\nConnection: keep-alive\r\nKeep-Alive: timeout=15"
                             : "\r\nConnection: close")
                + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    private static String reason(int code) {
        if (code == 200) return "OK";
        if (code == 202) return "Accepted";
        if (code == 400) return "Bad Request";
        return "Status";
    }
}
