# 0.6.5 新代码契约

各子任务并行开发时对齐的接口。改契约先改本页并同步调用方。

## Next（总初始化）

```java
package com.jj.museagent.next;
public final class Next { public static void init(Context ctx) {} }
```
MirrorUpdater.onCreate 反射调用；不得阻塞主线程、不得抛异常。
当前为 stubs/ 占位，待真实现（拉起各子模块）。

## NextMcp（MCP 层）

```java
public static boolean handle(Context context, Socket socket, String method,
    String body, String peer, String tier, boolean keepAlive) throws Exception
```
- LocalServer.handleMcp smali 委托调用，返回值被丢弃（true=已写响应）。
- 鉴权/档位已由 LocalServer.handle 判定，tier="readonly" 或全权，不得绕过。
- 自己写 socket 响应（格式照 LocalServer.respond）。

## NextFeatures（功能层）

```java
public static String call(Context ctx, String name, JSONObject args) throws Exception
// 返回 JSON 字符串 {"ok":true,...} / {"ok":false,"error":"..."}
```
工具：next_status / screen_tree / click_text / notification_list/action/reply /
clipboard_get/set / file_list/download/upload /
script_run/save/list/approve/policy / browser_open/status。

## NextNotifyService（通知监听）

- Manifest：exported、permission=BIND_NOTIFICATION_LISTENER_SERVICE、
  intent-filter NotificationListenerService、label=Muse助手通知操作。
- 与原 AgentNotificationListener 并存，用户需单独授权。
- 静态缓存 StatusBarNotification 供 NextFeatures 通知工具使用。

## NextBrowser（浏览器）

```java
public static String open(Context ctx, JSONObject args)
public static String status(Context ctx)
```
反射调用 Cefrium，未就绪返回未实现（不崩）。

## 脚本保存策略（NextFeatures 为准，界面对齐）

- 存储：SharedPreferences `next_features`，键 `script_policy`。
- 三档：`approve`=保存需批准（默认，界面「每次询问」）/
  `free`=直接保存（界面「自动保存」）/ `deny`=拒绝保存（界面「禁止保存」）。
- 待批准区：`files/scripts-pending/<name>.sh`（+可选 `.desc`）；
  批准走 `NextFeatures.call(ctx,"script_approve",{name,approve:true})`
  移入 `files/scripts/`，拒绝 approve=false 删除。
- 界面 NextHomeActivity 读写同一 prefs 与待批准区；
  ScriptPolicy/ScriptStore 为回退队列（files/next/script-pending.json），
  真 ScriptPolicy 若落地须与上述语义一致。

## 界面（NextHomeActivity）

- 底栏三 tab：首页（状态卡+大开关+策略三档）/ 活动（events.jsonl 最近 100 条，
  展示脱敏）/ 设置（原版界面入口、通知监听/无障碍授权、释放虚拟屏、
  脚本待批准批准/拒绝）。
- 远程控制开关 = Prefs.serviceEnabled + AgentService.start/stop；
  公网 MCP 开关 = Prefs.publicEnabled + 自动重启服务（stop→700ms→start，
  照原 MainActivity.restartServiceForPublicSwitch）；
  档位 = Prefs.publicTier readonly/full。
- 打开方式：`am start -n com.jj.museagen2/com.jj.museagent.next.NextHomeActivity`
  或 action `com.jj.museagent.next.HOME`（无 LAUNCHER 图标，原图标仍进原版界面；
  是否把新界面设为默认入口待 JJ 定）。
