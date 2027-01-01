package com.jj.museagent.next;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.PowerManager;
import android.util.Log;

import com.jj.museagent.TaskExecutor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Muse 助手 0.6.5 MCP 层（classes2.dex，包 com.jj.museagent.next）。
 *
 * 由 LocalServer.handleMcp 的 smali 补丁委托调用，鉴权/档位判定仍在原
 * LocalServer.handle 中完成，本类只负责 MCP 协议本身：
 *
 *  - MCP 2026-07-28 无状态：请求 params._meta 携带
 *    io.modelcontextprotocol/protocolVersion 与
 *    io.modelcontextprotocol/clientCapabilities；支持 server/discover；
 *    版本不支持时返回 -32022 并在 error.data 列出支持版本。
 *  - 兼容旧版 initialize 握手协商（2025-11-25 / 2025-06-18 /
 *    2025-03-26 / 2024-11-05），小爱等旧客户端可继续使用。
 *  - tools/list 共 48 个工具：原 24 个（补全真实 inputSchema）+
 *    虚拟屏 vd_* 9 个 + 高级工具 15 个（控件树/通知/剪贴板/文件/
 *    脚本/浏览器）。
 *  - tools/call 路由：有对应 dispatch action 的工具走
 *    TaskExecutor.execute；无对应 action 的新工具（vd_screenshot、
 *    screen_tree、click_text、notification_*、clipboard_*、file_*、
 *    script_*、browser_*）走同包 NextFeatures.call(Context,String,JSONObject)。
 *  - readonly 档只放行 READONLY_TOOLS 集合内的工具。
 *
 * 只依赖 android.jar + org.json + com.jj.museagent.TaskExecutor +
 * 同包 NextFeatures。Java 8 语法。
 */
public final class NextMcp {

    private static final String TAG = "NextMcp";

    /** 支持的协议版本，新到旧。 */
    private static final String[] SUPPORTED_VERSIONS = {
            "2026-07-28", "2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"
    };
    /** initialize 协商不到客户端版本时的回退版本。 */
    private static final String FALLBACK_VERSION = "2025-11-25";

    private static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    private static final String META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";
    private static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";

    private static final int ROUTE_EXECUTOR = 0;
    private static final int ROUTE_FEATURES = 1;

    private static final AtomicLong JOB_SEQ = new AtomicLong();

    private NextMcp() {
    }

    // ------------------------------------------------------------------
    // 工具定义
    // ------------------------------------------------------------------

    private static final class Tool {
        final String name;
        final String description;
        final JSONObject inputSchema;
        final JSONObject annotations;
        final int route;

        Tool(String name, String description, JSONObject inputSchema,
             JSONObject annotations, int route) {
            this.name = name;
            this.description = description;
            this.inputSchema = inputSchema;
            this.annotations = annotations;
            this.route = route;
        }
    }

    /**
     * readonly 档放行集合。刻意保守：原 6 个只读工具 + vd_status /
     * script_list / browser_status 三个纯状态查询。screen_tree、
     * vd_dump、vd_screenshot、notification_list、clipboard_get、
     * file_list、file_download 虽是只读语义，但会暴露屏幕/通知/
     * 剪贴板/文件内容，不对 readonly（公网默认档）放行。
     */
    private static final Set<String> READONLY_TOOLS = new HashSet<String>();
    static {
        READONLY_TOOLS.add("status");
        READONLY_TOOLS.add("apps");
        READONLY_TOOLS.add("foreground");
        READONLY_TOOLS.add("amap_status");
        READONLY_TOOLS.add("commands");
        READONLY_TOOLS.add("plugin_list");
        READONLY_TOOLS.add("vd_status");
        READONLY_TOOLS.add("script_list");
        READONLY_TOOLS.add("browser_status");
    }

    private static List<Tool> toolsCache;
    private static JSONArray toolsJsonCache;

    private static synchronized List<Tool> tools() {
        if (toolsCache == null) {
            toolsCache = buildTools();
        }
        return toolsCache;
    }

    private static Tool findTool(String name) {
        for (Tool t : tools()) {
            if (t.name.equals(name)) {
                return t;
            }
        }
        return null;
    }

    // ---- schema 构造助手 ----

    private static JSONObject prop(String type, String description) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", type);
            o.put("description", description);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject pStr(String d) { return prop("string", d); }
    private static JSONObject pInt(String d) { return prop("integer", d); }
    private static JSONObject pNum(String d) { return prop("number", d); }
    private static JSONObject pBool(String d) { return prop("boolean", d); }
    private static JSONObject pObj(String d) { return prop("object", d); }

    private static JSONObject pEnum(String d, String... values) {
        JSONObject o = prop("string", d);
        try {
            JSONArray a = new JSONArray();
            for (String v : values) {
                a.put(v);
            }
            o.put("enum", a);
        } catch (Exception ignored) {
        }
        return o;
    }

    /** 交替传 name, schema, name, schema... */
    private static JSONObject props(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) {
                o.put((String) kv[i], kv[i + 1]);
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    /**
     * inputSchema。additionalProperties=true 用于 TaskExecutor 工具：
     * arguments 会透传给 dispatch，允许清单外的别名/扩展参数；
     * NextFeatures 工具用 false，参数以 schema 为准。
     */
    private static JSONObject schema(boolean additional, JSONObject properties, String... required) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "object");
            o.put("properties", properties == null ? new JSONObject() : properties);
            if (required != null && required.length > 0) {
                JSONArray a = new JSONArray();
                for (String r : required) {
                    a.put(r);
                }
                o.put("required", a);
            }
            o.put("additionalProperties", additional);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject ann(boolean readOnly, boolean destructive,
                                  boolean idempotent, boolean openWorld) {
        JSONObject o = new JSONObject();
        try {
            o.put("readOnlyHint", readOnly);
            o.put("destructiveHint", destructive);
            o.put("idempotentHint", idempotent);
            o.put("openWorldHint", openWorld);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static final JSONObject ANN_READ = ann(true, false, true, false);
    private static final JSONObject ANN_READ_OPEN = ann(true, false, true, true);
    private static final JSONObject ANN_WRITE = ann(false, false, false, false);
    private static final JSONObject ANN_WRITE_IDEM = ann(false, false, true, false);
    private static final JSONObject ANN_WRITE_OPEN = ann(false, false, false, true);
    private static final JSONObject ANN_DESTRUCTIVE = ann(false, true, false, false);
    private static final JSONObject ANN_DESTRUCTIVE_IDEM = ann(false, true, true, false);
    private static final JSONObject ANN_DESTRUCTIVE_OPEN = ann(false, true, false, true);

    private static JSONObject idemProp() {
        return pStr("可选幂等键（≤128 字符）：24 小时内同键同参数返回缓存结果，避免重复执行写操作");
    }

    private static List<Tool> buildTools() {
        List<Tool> list = new ArrayList<Tool>();

        // ================= 原 24 工具（补全真实 schema） =================

        list.add(new Tool("shell",
                "在设备上执行 shell 命令（系统级 uid=2000 通道优先，未就绪降级普通 shell 并标注）。返回通道、exit 码与合并输出，超时 120 秒。",
                schema(true, props(
                        "cmd", pStr("要执行的 shell 命令（必填；也可用别名 command）"),
                        "command", pStr("cmd 的别名"),
                        "idempotencyKey", idemProp()), "cmd"),
                ANN_DESTRUCTIVE_OPEN, ROUTE_FEATURES));

        list.add(new Tool("status",
                "设备状态：权限、系统级通道、Tailnet 组网、离线队列与能力说明（只读）。",
                schema(true, props()),
                ANN_READ, ROUTE_EXECUTOR));

        list.add(new Tool("install",
                "静默安装 APK：给 https 直链 url（必须同时给 sha256 校验）或设备本地 .apk 路径 path。系统级 pm 静默安装，未就绪时弹系统确认界面。",
                schema(true, props(
                        "url", pStr("APK 的 https 下载直链（与 path 二选一）"),
                        "path", pStr("设备本地 .apk 文件路径（与 url 二选一）"),
                        "cmd", pStr("本地 .apk 路径的兜底写法"),
                        "sha256", pStr("APK 文件的 sha256（64 位 hex；用 url 时必填）"),
                        "idempotencyKey", idemProp())),
                ANN_WRITE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("uninstall",
                "静默卸载应用（系统级 pm uninstall；未就绪时弹系统卸载确认）。",
                schema(true, props(
                        "package", pStr("要卸载的应用包名（必填；别名 pkg/cmd）"),
                        "pkg", pStr("package 的别名"),
                        "cmd", pStr("包名的兜底写法"),
                        "idempotencyKey", idemProp()), "package"),
                ANN_DESTRUCTIVE_IDEM, ROUTE_EXECUTOR));

        list.add(new Tool("settings",
                "改系统设置：namespace（global/system/secure）+ key + value；也可用 cmd 写成 \"global adb_enabled 1\"。查设置请用 shell 执行 settings get。",
                schema(true, props(
                        "namespace", pEnum("设置命名空间", "global", "system", "secure"),
                        "key", pStr("设置键名，如 adb_enabled"),
                        "value", pStr("要写入的值"),
                        "cmd", pStr("兜底写法：\"<namespace> <key> <value>\" 或完整 settings 命令"),
                        "idempotencyKey", idemProp())),
                ANN_WRITE_IDEM, ROUTE_EXECUTOR));

        list.add(new Tool("apps",
                "列已装应用：user/system 计数 + 全部包名列表（只读）。",
                schema(true, props()),
                ANN_READ, ROUTE_EXECUTOR));

        list.add(new Tool("launch",
                "启动应用：给包名 package 或组件 component。可指定用户 user、目标显示屏 displayId，或 virtual=true 在虚拟屏后台启动不占主屏。",
                schema(true, props(
                        "package", pStr("应用包名（与 component 二选一；别名 pkg/cmd）"),
                        "pkg", pStr("package 的别名"),
                        "cmd", pStr("包名的兜底写法"),
                        "component", pStr("组件名，如 com.example/.MainActivity"),
                        "user", pInt("Android 用户 id（默认当前用户）"),
                        "displayId", pInt("目标显示屏 id（0=主屏）"),
                        "virtual", pBool("true=在虚拟屏后台启动，不占主屏"),
                        "idempotencyKey", idemProp())),
                ANN_WRITE, ROUTE_EXECUTOR));

        list.add(new Tool("stop",
                "强制停止应用（am force-stop）。",
                schema(true, props(
                        "package", pStr("应用包名（必填；别名 pkg/cmd）"),
                        "pkg", pStr("package 的别名"),
                        "cmd", pStr("包名的兜底写法"),
                        "idempotencyKey", idemProp()), "package"),
                ANN_WRITE_IDEM, ROUTE_EXECUTOR));

        list.add(new Tool("foreground",
                "当前前台应用（ResumedActivity，只读）。",
                schema(true, props()),
                ANN_READ, ROUTE_EXECUTOR));

        JSONObject intentProps = props(
                "uri", pStr("目标 URI/深链，如 amapuri://...（别名 url/data）"),
                "url", pStr("uri 的别名"),
                "data", pStr("uri 的别名"),
                "intentAction", pStr("Intent action，如 android.intent.action.VIEW（别名 intent_action；无 uri 时默认 VIEW）"),
                "component", pStr("组件名，如 com.example/.MainActivity"),
                "package", pStr("限定包名（别名 pkg）"),
                "user", pInt("Android 用户 id"),
                "extras", pObj("附加参数对象：每项 {type: string|int|double|boolean|float|long, value: 值}"),
                "displayId", pInt("目标显示屏 id（0=主屏）"),
                "virtual", pBool("true=在虚拟屏打开，不占主屏"),
                "idempotencyKey", idemProp());

        list.add(new Tool("broadcast",
                "发送广播（am broadcast），支持 typed extras。参数同 intent。",
                schema(true, intentProps),
                ANN_WRITE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("intent",
                "发送 Intent 打开页面/深链（am start），支持 typed extras。uri、intentAction、component 至少给一个。",
                schema(true, intentProps),
                ANN_WRITE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("command",
                "常用指令库：name 指定指令（home/back/volume_up/volume_down/mute/media_play/settings_wifi/settings_bluetooth/settings_display/launch/stop/amap_open/qqmusic_open 及高德系列），其余参数按指令透传。指令全表见 commands 工具。",
                schema(true, props(
                        "name", pStr("指令名（必填；也可用 cmd 兜底）"),
                        "cmd", pStr("指令名的兜底写法"),
                        "package", pStr("launch/stop 指令的包名"),
                        "keywords", pStr("高德搜索关键字"),
                        "lat", pNum("纬度"),
                        "lon", pNum("经度"),
                        "dname", pStr("目的地名称"),
                        "displayId", pInt("目标显示屏 id（0=主屏）"),
                        "virtual", pBool("true=在虚拟屏执行"),
                        "idempotencyKey", idemProp()), "name"),
                ANN_WRITE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("commands",
                "指令库列表：command 工具可用的全部指令名与说明（只读）。",
                schema(true, props()),
                ANN_READ, ROUTE_EXECUTOR));

        list.add(new Tool("amap_navi",
                "高德车机版导航换目的地：lat/lon/dname 一条链完成解锁→导航→回读验收。",
                schema(true, props(
                        "lat", pNum("目的地纬度（必填）"),
                        "lon", pNum("目的地经度（必填）"),
                        "dname", pStr("目的地名称（别名 dest/name2）"),
                        "idempotencyKey", idemProp()), "lat", "lon"),
                ANN_WRITE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("amap_end",
                "高德车机版结束当前导航。",
                schema(true, props("idempotencyKey", idemProp())),
                ANN_WRITE_IDEM, ROUTE_EXECUTOR));

        list.add(new Tool("amap_plan",
                "高德车机版路线规划：dlat/dlon/dname，选路页约 15 秒后自动开始导航。",
                schema(true, props(
                        "dlat", pNum("目的地纬度（必填）"),
                        "dlon", pNum("目的地经度（必填）"),
                        "dname", pStr("目的地名称"),
                        "m", pInt("规划模式（可选）"),
                        "idempotencyKey", idemProp()), "dlat", "dlon"),
                ANN_WRITE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("amap_search",
                "高德车机版关键字搜索：跳到结果列表，不自动导航。",
                schema(true, props(
                        "keywords", pStr("搜索关键字（必填；别名 keyword/query）"),
                        "idempotencyKey", idemProp()), "keywords"),
                ANN_WRITE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("amap_nearby",
                "高德车机版周边搜索：以 lat/lon 为中心搜 keywords。",
                schema(true, props(
                        "keywords", pStr("搜索关键字（必填）"),
                        "lat", pNum("中心纬度（必填）"),
                        "lon", pNum("中心经度（必填）"),
                        "idempotencyKey", idemProp()), "keywords", "lat", "lon"),
                ANN_WRITE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("amap_status",
                "高德车机版状态回读：终点、剩余距离/时间、路况、定位（只读）。",
                schema(true, props()),
                ANN_READ_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("plugin_install",
                "安装/更新插件：给 https zip 直链 url、本地 path，或内联 script 脚本。版本不降级，sha256 填了必校验。",
                schema(true, props(
                        "url", pStr("插件 zip 的 https 直链"),
                        "path", pStr("设备本地插件 zip 路径"),
                        "name", pStr("内联安装时的插件名（字母数字_-）"),
                        "title", pStr("插件标题"),
                        "version", pStr("版本号 x.y.z"),
                        "type", pEnum("插件类型", "script", "dex"),
                        "entry", pStr("dex 型入口类全名"),
                        "updateUrl", pStr("自动更新地址（必须 https）"),
                        "description", pStr("插件说明"),
                        "commands", pObj("命令映射对象 {命令名: 映射值}"),
                        "script", pStr("内联 script 型插件的脚本全文"),
                        "dexUrl", pStr("dex 型插件 jar 的 https 直链"),
                        "dexSha256", pStr("dex jar 的 sha256"),
                        "sha256", pStr("插件包 sha256（64 位 hex）"),
                        "idempotencyKey", idemProp())),
                ANN_WRITE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("plugin_list",
                "插件列表：名称/版本/类型/启停/标题/可更新/commands（只读）。",
                schema(true, props()),
                ANN_READ, ROUTE_EXECUTOR));

        list.add(new Tool("plugin_run",
                "运行插件：name 指定插件，command 指定插件命令，args/env 传参，cmd 追加原始参数串。",
                schema(true, props(
                        "name", pStr("插件名（必填；也可用 cmd 首词）"),
                        "command", pStr("插件命令名"),
                        "cmd", pStr("追加到插件命令后的原始参数串"),
                        "args", pObj("参数对象，每键转为 PLUGIN_ARG_<大写键> 环境变量"),
                        "env", pObj("自定义环境变量对象"),
                        "idempotencyKey", idemProp()), "name"),
                ANN_DESTRUCTIVE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("plugin_update",
                "插件自动更新检查：给 name 查单个，不给则异步检查全部。",
                schema(true, props(
                        "name", pStr("插件名（可选，空=全部）"),
                        "idempotencyKey", idemProp())),
                ANN_WRITE_OPEN, ROUTE_EXECUTOR));

        list.add(new Tool("plugin_remove",
                "删除插件（注册表 + 文件）。",
                schema(true, props(
                        "name", pStr("插件名（必填；别名 cmd）"),
                        "cmd", pStr("插件名的兜底写法"),
                        "idempotencyKey", idemProp()), "name"),
                ANN_DESTRUCTIVE_IDEM, ROUTE_EXECUTOR));

        // ================= 虚拟屏 vd_*（9 个） =================
        // 除 vd_screenshot 外均有对应 dispatch action，走 TaskExecutor；
        // vd_screenshot 无对应 action，走 NextFeatures。

        list.add(new Tool("vd_create",
                "创建虚拟屏（后台显示屏，不占主屏）。width/height/dpi 传 0 或不传用默认值；已有虚拟屏时返回现有 displayId。",
                schema(true, props(
                        "width", pInt("虚拟屏宽度 px（0=默认 1080）"),
                        "height", pInt("虚拟屏高度 px（0=默认 2400）"),
                        "dpi", pInt("虚拟屏密度 dpi（0=默认 420）"),
                        "idempotencyKey", idemProp())),
                ANN_WRITE_IDEM, ROUTE_EXECUTOR));

        list.add(new Tool("vd_status",
                "虚拟屏状态：是否已创建、displayId、尺寸等（只读）。",
                schema(true, props()),
                ANN_READ, ROUTE_EXECUTOR));

        list.add(new Tool("vd_release",
                "释放虚拟屏。虚拟屏不会自动释放，任务完成后应主动调用本工具释放。",
                schema(true, props("idempotencyKey", idemProp())),
                ANN_WRITE_IDEM, ROUTE_EXECUTOR));

        list.add(new Tool("vd_launch",
                "在虚拟屏后台启动组件（默认 Muse 主界面），不占主屏。先 vd_create 或由本工具自动建屏。",
                schema(true, props(
                        "component", pStr("组件名，如 com.example/.MainActivity（默认 Muse 主界面）"),
                        "user", pInt("Android 用户 id（默认 0）"),
                        "idempotencyKey", idemProp())),
                ANN_WRITE, ROUTE_FEATURES));

        list.add(new Tool("vd_tap",
                "在虚拟屏坐标 (x,y) 点按。",
                schema(true, props(
                        "x", pInt("横坐标 px（必填）"),
                        "y", pInt("纵坐标 px（必填）"),
                        "displayId", pInt("指定显示屏 id（不传=当前虚拟屏）"),
                        "idempotencyKey", idemProp()), "x", "y"),
                ANN_WRITE, ROUTE_EXECUTOR));

        list.add(new Tool("vd_click",
                "在虚拟屏上按文字点击控件（无障碍按文本/描述包含匹配，点可点击父节点）。优先于坐标点按。",
                schema(true, props(
                        "text", pStr("要点击的控件文字（必填；别名 cmd）"),
                        "cmd", pStr("text 的兜底写法"),
                        "displayId", pInt("指定显示屏 id（不传=当前虚拟屏）"),
                        "idempotencyKey", idemProp()), "text"),
                ANN_WRITE, ROUTE_EXECUTOR));

        list.add(new Tool("vd_text",
                "在虚拟屏当前输入框填入文字（无障碍 setText，失败降级 input text）。",
                schema(true, props(
                        "text", pStr("要填入的文字（必填；别名 cmd）"),
                        "cmd", pStr("text 的兜底写法"),
                        "idempotencyKey", idemProp()), "text"),
                ANN_WRITE, ROUTE_EXECUTOR));

        list.add(new Tool("vd_dump",
                "导出虚拟屏无障碍控件树文本（窗口包名 + 节点文字/描述/坐标/可点/可编辑），读屏优先用它，少用截图。",
                schema(true, props()),
                ANN_READ, ROUTE_EXECUTOR));

        list.add(new Tool("vd_move_task",
                "把已有 task 搬到虚拟屏（shell move-stack，不依赖 UserService 绑定），搬后回读验证落屏。",
                schema(false, props(
                        "taskId", pInt("root task id（必填）"),
                        "displayId", pInt("目标 display id（不传=当前虚拟屏）")), "taskId"),
                ANN_WRITE, ROUTE_FEATURES));

        list.add(new Tool("vd_screenshot",
                "虚拟屏截图，返回 base64 图片数据。控件树读不懂时再用截图。",
                schema(false, props(
                        "format", pEnum("图片格式（默认 jpeg）", "jpeg", "png"),
                        "quality", pInt("jpeg 质量 1-100（默认 80）"),
                        "maxWidth", pInt("最大宽度 px，等比缩放（0=原尺寸）"))),
                ANN_READ, ROUTE_FEATURES));

        // ================= 高级工具（NextFeatures，15 个） =================

        list.add(new Tool("screen_tree",
                "读取屏幕无障碍控件树（主屏或虚拟屏）：节点文字/描述/坐标/可点/可编辑。操作前先读控件树，按文字定位，读不懂再截图。",
                schema(false, props(
                        "virtual", pBool("true=读虚拟屏，false/不传=读主屏"),
                        "displayId", pInt("指定显示屏 id（给了以它为准，0=主屏）"),
                        "package", pStr("只保留该包名的窗口（可选）"),
                        "maxDepth", pInt("控件树最大深度（默认 40）"),
                        "maxNodes", pInt("最多返回节点数（默认 800）"))),
                ANN_READ, ROUTE_FEATURES));

        list.add(new Tool("click_text",
                "按文字找控件并点击其中心坐标（主屏或虚拟屏）。exact=true 精确匹配，index 指定第几个匹配。虚拟屏文字定位失败时可只给 x/y+displayId 坐标点（与 text 二选一）。",
                schema(false, props(
                        "text", pStr("要点击的控件文字/描述（与 x/y 坐标二选一）"),
                        "virtual", pBool("true=在虚拟屏点击，false/不传=主屏"),
                        "displayId", pInt("指定显示屏 id（给了以它为准，0=主屏）"),
                        "exact", pBool("true=文字完全相等才算匹配（默认包含匹配）"),
                        "index", pInt("第几个匹配（0 起，默认 0）"),
                        "x", pInt("坐标兜底横坐标 px（虚拟屏给了 x/y 直接坐标点，不找文字）"),
                        "y", pInt("坐标兜底纵坐标 px（与 x 一起给）"),
                        "timeoutMs", pInt("等待控件出现的超时毫秒（默认 3000）"))),
                ANN_WRITE, ROUTE_FEATURES));

        list.add(new Tool("notification_list",
                "列出当前通知：id（key）、包名、标题、正文、可用按钮（actionIndex/标题）、是否可回复。",
                schema(false, props(
                        "limit", pInt("最多返回条数（默认 50）"),
                        "package", pStr("只列该包名的通知（可选）"))),
                ANN_READ, ROUTE_FEATURES));

        list.add(new Tool("notification_action",
                "点击通知上的按钮：id 为 notification_list 返回的通知 id，actionIndex 或 actionTitle 指定按钮。",
                schema(false, props(
                        "id", pStr("通知 id/key（必填，来自 notification_list）"),
                        "actionIndex", pInt("按钮序号（0 起，与 actionTitle 二选一）"),
                        "actionTitle", pStr("按钮标题（与 actionIndex 二选一）")), "id"),
                ANN_WRITE_OPEN, ROUTE_FEATURES));

        list.add(new Tool("notification_reply",
                "回复可回复的通知（RemoteInput 内联回复）：id 为通知 id，text 为回复内容。",
                schema(false, props(
                        "id", pStr("通知 id/key（必填，来自 notification_list）"),
                        "text", pStr("回复文字（必填）"),
                        "actionIndex", pInt("回复按钮序号（可选，不传自动找可回复按钮）")), "id", "text"),
                ANN_WRITE_OPEN, ROUTE_FEATURES));

        list.add(new Tool("clipboard_get",
                "读取设备剪贴板文本。",
                schema(false, props()),
                ANN_READ, ROUTE_FEATURES));

        list.add(new Tool("clipboard_set",
                "把文字写入设备剪贴板。",
                schema(false, props(
                        "text", pStr("要写入剪贴板的文字（必填）")), "text"),
                ANN_DESTRUCTIVE_IDEM, ROUTE_FEATURES));

        list.add(new Tool("file_upload",
                "把文件内容写入设备：path 为目标路径，contentBase64 为文件内容的 base64。大文件请分块 append 追加。",
                schema(false, props(
                        "path", pStr("设备上的目标文件路径（必填）"),
                        "contentBase64", pStr("文件内容的 base64（必填）"),
                        "append", pBool("true=追加写入，false/不传=覆盖"),
                        "sha256", pStr("写入后校验的 sha256（64 位 hex，可选）")), "path", "contentBase64"),
                ANN_DESTRUCTIVE, ROUTE_FEATURES));

        list.add(new Tool("file_download",
                "读取设备文件，返回 base64 内容。大文件用 offset/maxBytes 分块读。",
                schema(false, props(
                        "path", pStr("设备上的文件路径（必填）"),
                        "offset", pInt("起始字节偏移（默认 0）"),
                        "maxBytes", pInt("最多读取字节数（默认 1048576）")), "path"),
                ANN_READ, ROUTE_FEATURES));

        list.add(new Tool("file_list",
                "列目录：文件名、大小、修改时间、是否目录。",
                schema(false, props(
                        "path", pStr("目录路径（默认 /sdcard）"),
                        "recursive", pBool("true=递归列子目录"),
                        "limit", pInt("最多返回条数（默认 500）"))),
                ANN_READ, ROUTE_FEATURES));

        list.add(new Tool("script_run",
                "运行已保存脚本（name）或内联脚本（script）。脚本先经预检（危险命令拦截/提示），系统级 shell 执行。",
                schema(false, props(
                        "name", pStr("已保存脚本名（与 script 二选一）"),
                        "script", pStr("内联脚本全文（与 name 二选一）"),
                        "args", pObj("参数对象，脚本内以环境变量读取"),
                        "timeoutMs", pInt("执行超时毫秒（默认 120000）"))),
                ANN_DESTRUCTIVE_OPEN, ROUTE_FEATURES));

        list.add(new Tool("script_save",
                "保存脚本供 script_run 调用。保存前经预检，危险脚本需批准后才落盘。",
                schema(false, props(
                        "name", pStr("脚本名（必填，字母数字_-）"),
                        "script", pStr("脚本全文（必填）"),
                        "description", pStr("脚本说明"),
                        "overwrite", pBool("true=允许覆盖同名脚本")), "name", "script"),
                ANN_DESTRUCTIVE_IDEM, ROUTE_FEATURES));

        list.add(new Tool("script_list",
                "列已保存脚本：名称、说明、更新时间（只读）。",
                schema(false, props()),
                ANN_READ, ROUTE_FEATURES));

        list.add(new Tool("browser_open",
                "用助手内置完整 Chromium 内核打开网页（后台虚拟屏，不占主屏）。",
                schema(false, props(
                        "url", pStr("要打开的网址（必填）"),
                        "virtual", pBool("true=在虚拟屏打开（默认 true）")), "url"),
                ANN_WRITE_OPEN, ROUTE_FEATURES));

        list.add(new Tool("browser_status",
                "内置浏览器状态：是否运行、当前页面标题/网址（只读）。",
                schema(false, props()),
                ANN_READ, ROUTE_FEATURES));

        list.add(new Tool("script_approve",
                "批准或拒绝待批准脚本（script_save 在 approve 策略下产生）。",
                schema(false, props(
                        "name", pStr("脚本名（必填）"),
                        "approve", pBool("true=批准落盘，false=拒绝删除（必填）")), "name", "approve"),
                ANN_WRITE, ROUTE_FEATURES));

        list.add(new Tool("script_policy",
                "查询或设置脚本保存策略：free 直接保存 / approve 需批准 / deny 拒绝保存。不传 policy 只查询。",
                schema(false, props(
                        "policy", pStr("free|approve|deny，可选"))),
                ANN_WRITE, ROUTE_FEATURES));

        list.add(new Tool("next_status",
                "0.6.5 新功能总状态：通知监听、无障碍、浏览器引擎、脚本策略（只读）。",
                schema(false, props()),
                ANN_READ, ROUTE_FEATURES));

        return list;
    }

    private static synchronized JSONArray toolsJson() {
        if (toolsJsonCache == null) {
            JSONArray arr = new JSONArray();
            try {
                for (Tool t : tools()) {
                    JSONObject o = new JSONObject();
                    o.put("name", t.name);
                    o.put("description", t.description);
                    o.put("inputSchema", t.inputSchema);
                    o.put("annotations", t.annotations);
                    arr.put(o);
                }
            } catch (Exception ignored) {
            }
            toolsJsonCache = arr;
        }
        return toolsJsonCache;
    }

    // ------------------------------------------------------------------
    // 入口：LocalServer.handleMcp 委托到这里
    // ------------------------------------------------------------------

    /**
     * 处理一个 MCP HTTP 请求并自己写 socket 响应（格式照 LocalServer.respond）。
     *
     * @param context   应用 Context
     * @param socket    客户端 socket
     * @param method    HTTP 方法（GET/POST/...）
     * @param body      请求体（POST 的 JSON-RPC 文本）
     * @param peer      调用方标识（日志用）
     * @param tier      档位（"readonly" 或全权，鉴权已在 LocalServer 完成）
     * @param keepAlive 是否 keep-alive
     * @return true 表示已处理并写完响应
     */
    public static boolean handle(Context context, Socket socket, String method, String body,
                                 String peer, String tier, boolean keepAlive) throws Exception {
        if (!"POST".equals(method)) {
            JSONObject info = new JSONObject();
            info.put("ok", true);
            info.put("mcp", true);
            info.put("transport", "streamable-http-jsonrpc");
            info.put("supportedVersions", versionsArray());
            info.put("serverInfo", serverInfo(context));
            respond(socket, 200, info.toString(), keepAlive);
            return true;
        }

        PowerManager.WakeLock wakeLock = acquireWakeLock(context);
        try {
            String text = body == null ? "" : body.trim();
            if (text.startsWith("[")) {
                // JSON-RPC batch（2024-11-05 兼容；新版客户端不用）
                JSONArray batch;
                try {
                    batch = new JSONArray(text);
                } catch (Exception e) {
                    respond(socket, 400, parseErrorJson(), keepAlive);
                    return true;
                }
                JSONArray out = new JSONArray();
                for (int i = 0; i < batch.length(); i++) {
                    JSONObject item = batch.optJSONObject(i);
                    if (item == null) {
                        out.put(errorResponse(JSONObject.NULL, -32600, "invalid request"));
                        continue;
                    }
                    JSONObject resp = processOne(context, item, peer, tier);
                    if (resp != null) {
                        out.put(resp);
                    }
                }
                if (out.length() == 0) {
                    respond(socket, 202, "{}", keepAlive);
                } else {
                    respond(socket, 200, out.toString(), keepAlive);
                }
                return true;
            }

            JSONObject request;
            try {
                request = new JSONObject(text);
            } catch (Exception e) {
                respond(socket, 400, parseErrorJson(), keepAlive);
                return true;
            }
            JSONObject resp = processOne(context, request, peer, tier);
            if (resp == null) {
                // notifications/*：202 无响应体
                respond(socket, 202, "{}", keepAlive);
            } else {
                respond(socket, 200, resp.toString(), keepAlive);
            }
            return true;
        } finally {
            releaseWakeLock(wakeLock);
        }
    }

    /**
     * 处理一条 JSON-RPC 消息。返回响应对象；通知类返回 null（上层回 202）。
     */
    private static JSONObject processOne(Context context, JSONObject request,
                                         String peer, String tier) {
        Object id = request.has("id") ? request.opt("id") : JSONObject.NULL;
        if (id == null) {
            id = JSONObject.NULL;
        }
        String method = request.optString("method", "");
        JSONObject params = request.optJSONObject("params");
        if (params == null) {
            params = new JSONObject();
        }
        Log.i(TAG, "MCP " + method + " peer=" + peer + " tier=" + tier);

        if (method.length() == 0) {
            return errorResponse(id, -32600, "invalid request: missing method");
        }
        if (method.startsWith("notifications/")) {
            return null;
        }

        // 2026-07-28 无状态：_meta 里带协议版本，不支持则 -32022。
        // initialize 是旧版握手，版本在 params.protocolVersion 里协商，不走这里。
        if (!"initialize".equals(method)) {
            JSONObject meta = params.optJSONObject("_meta");
            if (meta != null) {
                String requested = meta.optString(META_PROTOCOL_VERSION, "");
                if (requested.length() > 0 && !isSupported(requested)) {
                    JSONObject err = errorResponse(id, -32022,
                            "unsupported protocol version: " + requested);
                    try {
                        JSONObject data = new JSONObject();
                        data.put("supported", versionsArray());
                        data.put("requested", requested);
                        err.getJSONObject("error").put("data", data);
                    } catch (Exception ignored) {
                    }
                    return err;
                }
                Object caps = meta.opt(META_CLIENT_CAPABILITIES);
                if (caps != null && !(caps instanceof JSONObject)) {
                    return errorResponse(id, -32602,
                            "invalid params: " + META_CLIENT_CAPABILITIES + " must be an object");
                }
                // clientInfo 仅记录，不影响处理
                JSONObject clientInfo = meta.optJSONObject(META_CLIENT_INFO);
                if (clientInfo != null) {
                    Log.i(TAG, "MCP client " + clientInfo.optString("name", "")
                            + " " + clientInfo.optString("version", ""));
                }
            }
        }

        try {
            if ("server/discover".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("supportedVersions", versionsArray());
                result.put("capabilities", capabilities());
                result.put("serverInfo", serverInfo(context));
                result.put("instructions",
                        "Muse 助手：可执行 shell、装卸应用、虚拟屏后台操作、高德导航、插件、"
                                + "控件树读屏、通知回复、剪贴板、文件传输、脚本与内置浏览器。"
                                + "操作屏幕前先用 screen_tree/vd_dump 读控件树并按文字点击，读不懂再截图；"
                                + "虚拟屏任务完成后调用 vd_release 释放。");
                return resultResponse(id, result);
            }
            if ("initialize".equals(method)) {
                String requested = params.optString("protocolVersion", "");
                String negotiated = isSupported(requested) ? requested : FALLBACK_VERSION;
                JSONObject result = new JSONObject();
                result.put("protocolVersion", negotiated);
                result.put("capabilities", capabilities());
                result.put("serverInfo", serverInfo(context));
                return resultResponse(id, result);
            }
            if ("ping".equals(method)) {
                return resultResponse(id, new JSONObject());
            }
            if ("tools/list".equals(method)) {
                // params.cursor 接受但不分页：一次返回全部工具，无 nextCursor
                JSONObject result = new JSONObject();
                result.put("tools", toolsJson());
                return resultResponse(id, result);
            }
            if ("tools/call".equals(method)) {
                return callTool(context, id, params, tier);
            }
            return errorResponse(id, -32601, "method not found: " + method);
        } catch (Exception e) {
            Log.w(TAG, "MCP " + method + " failed", e);
            return errorResponse(id, -32603, "internal error: " + e);
        }
    }

    private static JSONObject callTool(Context context, Object id,
                                       JSONObject params, String tier) throws Exception {
        String name = params.optString("name", "").trim().toLowerCase(Locale.US);
        if (name.length() == 0) {
            return errorResponse(id, -32602, "invalid params: missing tool name");
        }
        Tool tool = findTool(name);
        if (tool == null) {
            return errorResponse(id, -32602, "unknown tool: " + name);
        }
        JSONObject arguments = params.optJSONObject("arguments");
        if (arguments == null) {
            arguments = new JSONObject();
        }

        if ("readonly".equals(tier) && !READONLY_TOOLS.contains(name)) {
            return resultResponse(id, toolResult(true,
                    "只读权限已拦截写工具 " + name
                            + "（readonly 令牌或公网只读档）；换全权令牌或在应用里改全权档位后重试"));
        }

        boolean ok;
        String text;
        if (tool.route == ROUTE_FEATURES) {
            // 新工具：NextFeatures.call 返回结果文本；抛异常视为执行失败。
            // 若返回 JSON 且含 ok=false，按失败处理（structuredContent 仍透传）。
            try {
                // 操控动态标记：只读工具不显示（ControlMarker 内部判定）
                ControlMarker.begin(context, "{\"action\":\"" + name + "\"}");
                String r;
                try {
                    r = NextFeatures.call(context, name, copyArgs(arguments));
                } finally {
                    ControlMarker.end();
                }
                if (r == null) {
                    ok = false;
                    text = "工具 " + name + " 无返回结果";
                } else {
                    text = r;
                    ok = true;
                    JSONObject asJson = tryParseObject(r);
                    if (asJson != null && asJson.has("ok") && !asJson.optBoolean("ok", true)) {
                        ok = false;
                    }
                }
            } catch (Throwable th) {
                Log.w(TAG, "NextFeatures " + name + " failed", th);
                ok = false;
                text = "工具 " + name + " 执行失败: " + th;
            }
        } else {
            JSONObject job = new JSONObject();
            job.put("action", name);
            Iterator<String> keys = arguments.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (!"action".equals(k) && !"tasks".equals(k)) {
                    job.put(k, arguments.opt(k));
                }
            }
            job.put("action", name);
            String jobId = "mcp-" + System.currentTimeMillis() + "-" + JOB_SEQ.incrementAndGet();
            TaskExecutor.Outcome outcome = TaskExecutor.execute(context, jobId, job.toString());
            ok = outcome.ok;
            text = outcome.result == null ? "" : outcome.result;
            if (outcome.degraded && ok) {
                // degraded 标注已在 result 文本里说明通道，这里不改文本
                Log.i(TAG, "tool " + name + " degraded");
            }
        }
        return resultResponse(id, toolResult(!ok, text));
    }

    /** tools/call 结果：content text + 结果为 JSON 时附 structuredContent。 */
    private static JSONObject toolResult(boolean isError, String text) throws Exception {
        JSONObject result = new JSONObject();
        result.put("isError", isError);
        JSONArray content = new JSONArray();
        JSONObject item = new JSONObject();
        item.put("type", "text");
        item.put("text", text == null ? "" : text);
        content.put(item);
        result.put("content", content);
        JSONObject structured = tryParseObject(text);
        if (structured != null) {
            result.put("structuredContent", structured);
        } else {
            JSONArray asArray = tryParseArray(text);
            if (asArray != null) {
                JSONObject wrap = new JSONObject();
                wrap.put("items", asArray);
                result.put("structuredContent", wrap);
            }
        }
        return result;
    }

    private static JSONObject copyArgs(JSONObject arguments) throws Exception {
        JSONObject copy = new JSONObject();
        Iterator<String> keys = arguments.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (!"action".equals(k) && !"tasks".equals(k)) {
                copy.put(k, arguments.opt(k));
            }
        }
        return copy;
    }

    private static JSONObject tryParseObject(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        if (!t.startsWith("{") || !t.endsWith("}")) {
            return null;
        }
        try {
            return new JSONObject(t);
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray tryParseArray(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        if (!t.startsWith("[") || !t.endsWith("]")) {
            return null;
        }
        try {
            return new JSONArray(t);
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 协议小件
    // ------------------------------------------------------------------

    private static boolean isSupported(String version) {
        for (String v : SUPPORTED_VERSIONS) {
            if (v.equals(version)) {
                return true;
            }
        }
        return false;
    }

    private static JSONArray versionsArray() {
        JSONArray a = new JSONArray();
        for (String v : SUPPORTED_VERSIONS) {
            a.put(v);
        }
        return a;
    }

    private static JSONObject capabilities() throws Exception {
        JSONObject tools = new JSONObject();
        tools.put("listChanged", false);
        JSONObject caps = new JSONObject();
        caps.put("tools", tools);
        return caps;
    }

    private static JSONObject serverInfo(Context context) throws Exception {
        JSONObject info = new JSONObject();
        info.put("name", "muse-agent");
        info.put("version", appVersion(context));
        return info;
    }

    private static String appVersion(Context context) {
        try {
            PackageInfo pi = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            if (pi.versionName != null && pi.versionName.length() > 0) {
                return pi.versionName;
            }
        } catch (Exception ignored) {
        }
        return "unknown";
    }

    private static JSONObject resultResponse(Object id, JSONObject result) throws Exception {
        JSONObject o = new JSONObject();
        o.put("jsonrpc", "2.0");
        o.put("id", id);
        o.put("result", result);
        return o;
    }

    private static JSONObject errorResponse(Object id, int code, String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("jsonrpc", "2.0");
            o.put("id", id == null ? JSONObject.NULL : id);
            JSONObject err = new JSONObject();
            err.put("code", code);
            err.put("message", message);
            o.put("error", err);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static String parseErrorJson() {
        return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"parse error\"}}";
    }

    // ------------------------------------------------------------------
    // HTTP 响应（照 LocalServer.respond 格式）与 WakeLock
    // ------------------------------------------------------------------

    private static String reasonPhrase(int code) {
        switch (code) {
            case 200: return "OK";
            case 202: return "Accepted";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 413: return "Payload Too Large";
            case 431: return "Request Header Fields Too Large";
            case 500: return "Internal Server Error";
            case 503: return "Service Unavailable";
            default: return "Status";
        }
    }

    private static void respond(Socket socket, int code, String body,
                                boolean keepAlive) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        OutputStream out = socket.getOutputStream();
        StringBuilder sb = new StringBuilder("HTTP/1.1 ").append(code).append(' ')
                .append(reasonPhrase(code))
                .append("\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ")
                .append(bytes.length).append("\r\n");
        if (keepAlive) {
            sb.append("Connection: keep-alive\r\nKeep-Alive: timeout=15\r\n");
        } else {
            sb.append("Connection: close\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    /**
     * 原 handleMcp 会持任务 WakeLock；委托后在本类内自持（只用 android.jar），
     * 超时 180 秒覆盖 shell 120 秒上限。拿不到不阻塞执行。
     * 注：原 handleMcp 的 AgentService.triggerHandshake/wakeLoop 副作用
     * 不在本类依赖范围内，整合时如需保留请在 smali 委托前调用。
     */
    private static PowerManager.WakeLock acquireWakeLock(Context context) {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm == null) {
                return null;
            }
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "MuseAgent:next-mcp");
            wl.setReferenceCounted(false);
            wl.acquire(180000L);
            return wl;
        } catch (Exception e) {
            return null;
        }
    }

    private static void releaseWakeLock(PowerManager.WakeLock wl) {
        try {
            if (wl != null && wl.isHeld()) {
                wl.release();
            }
        } catch (Exception ignored) {
        }
    }
}
