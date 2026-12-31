# 架构摘要

详版解析：`~/workspace/apps/muse-assistant-full-analysis.md`（2026-12-30）。
本页只记构建/整合需要的骨架。

## 本体（0.6.4，classes.dex + libtsbridge.so）

- 包名 `com.jj.museagen2`，minSdk 24 / targetSdk 34，arm64 only。
- 入口：`MainActivity`（一键部署/权限面板，LAUNCHER）、`MirrorUpdater`
  （Application，classes2.dex，GitHub 镜像池自动更新）。
- 服务层：`AgentService` 前台服务拉起三件套——`LocalServer`（回环 18766
  HTTP+MCP）、`TailnetBridge`（libtsbridge.so = tsnet 子进程，内置组网节点，
  不占 VPN 槽）、中转轮询（chat.7523.dpdns.org/agent/*，20s）。
- 执行层：`TaskExecutor.execute()`（130 action）→ shell（AdbWireless →
  Shizuku/Stellar uid=2000 → 普通 shell 降级）/ `PluginManager`（14 插件）/
  `VirtualDisplayManager`（虚拟屏，不自动释放）。
- 感知层：`AgentAccessibilityService`、`AgentNotificationListener`、
  `EventReceiver` → `EventStore`（files/events.jsonl，上限 500）。
- 数据层：`Prefs`（SharedPreferences `muse_agent`：service_enabled /
  public_enabled / public_tier / conn_ok 等）、`TokenStore`、`LogStore`
  （files/agent.log，脱敏）。

## 0.6.5 新增（classes2.dex，com.jj.museagent.next）

- `NextHomeActivity` 新界面：首页状态卡 / 常用大开关 / 活动记录 / 设置。
- `NextMcp` MCP 层：LocalServer.handleMcp smali 委托；协议升级+schema+高级工具。
- `NextFeatures` 功能层：控件树/通知回复/剪贴板/文件/脚本预检与批准。
- `NextNotifyService` 新通知监听（与原监听并存，需单独授权）。
- `NextBrowser` 浏览器（反射 Cefrium，未就绪时降级）。
- `Next.init(Context)` 总初始化，MirrorUpdater.onCreate 反射调用（缺失不拖垮原服务）。

## 边界

- 原 classes.dex 只动 handleMcp 一个方法体，其余字节级保持（smali 往返验证）。
- 鉴权/档位判定留在 LocalServer.handle，NextMcp 不得绕过 tier。
- 覆盖安装保数据的前提：同包名 + 同签名 + versionCode 递增。
