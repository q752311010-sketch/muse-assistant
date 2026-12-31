# 构建管线

脚本：`build/next-build.py`（副本 `~/workspace/apps/next-build.py`，改一处同步另一处）。
基包默认 `~/workspace/apps/muse-agent-0.6.4.apk`，输出 `~/workspace/apps/muse-agent-0.6.6.apk`。
只产包，不安装。

## 步骤

1. **编译 classes2.dex**：工程 `src/main/java/**` + `~/workspace/apps/next-src/**`
   （同名取 mtime 新者）+ MirrorUpdater 模板副本（`__PKG__`→com.jj.museagent）；
   必需类（Next/NextMcp/NextNotifyService/ScriptPolicy）缺失时用 `stubs/` 占位并明示。
   javac 8（`-encoding UTF-8` 必带，本机 locale 非 UTF-8）classpath =
   android.jar + `stubs-compile/`（旧类签名 stub）；d8 --min-api 24。
   断言：新类齐全、旧类 stub 未误入 dex。
2. **smali 补丁 classes.dex**：apktool jar 内置 baksmali 全量反汇编（1563 类）→
   `LocalServer.handleMcp` 方法体（1144 行）替换为委托
   `NextMcp.handle(...)Z` + move-result + return-void（保留 Throws 注解）→
   smali 回编 api 28（dex039）→ magic 版本号写回 035（内容无 035 后特性；
   未补丁往返实测与原 dex 仅差版本号 1 字节）。类数断言不变。
   工具封装：`build/tools/DexTool.java`（apktool 内置库无 CLI main）。
3. **Manifest 二进制补丁**：复用 `mirror-update/build.py` 的 Axml 类；
   versionName 0.6.6 / versionCode 固定 40（0.6.5 已用 39）；LAUNCHER 移到 NextHomeActivity（唯一界面），MainActivity.onCreate smali 改跳转壳；新增 NextHomeActivity
   （exported、label=Muse助手新界面、action=com.jj.museagent.next.HOME，
   不加 LAUNCHER 避免双图标）、NextNotifyService（label=Muse助手通知操作、
   BIND_NOTIFICATION_LISTENER_SERVICE + NotificationListenerService filter）；
   断言 application name=MirrorUpdater、原 provider/activity 保留、新组件未重复。
4. **重打包**：保留各条目压缩方式（resources.arsc 仍 stored），去旧签名文件，
   替换 Manifest/classes.dex/classes2.dex → zipalign -p 4 → apksigner 同签名。
5. **验证**：apksigner 指纹与基包逐字一致、aapt badging（0.6.6/40，launchable=NextHomeActivity）、
   xmltree 含新组件、zipalign -c。任一断言失败即停，不产坏包。

## 工具与路径（环境变量可覆盖）

| 工具 | 默认路径 | 覆盖变量 |
|---|---|---|
| build-tools 14（d8/zipalign/apksigner/aapt） | ~/workspace/gh-accel/tools/android-14 | ANDROID_TOOLS |
| JDK 17 | ~/workspace/gh-accel/tools/jdk-17.0.21.1+2 | JDK_HOME |
| android.jar（API 34） | ~/workspace/gh-accel/tools/android-34/android.jar | ANDROID_JAR |
| apktool 2.12.1 jar | ~/workspace/apps/tools/apktool_2.12.1.jar | APKTOOL_JAR |
| 签名 | ~/workspace/apps/signing/（signing.properties） | SIGN_DIR |

apktool jar 来源：GitHub iBotPeaches/Apktool v2.12.1，经 gh-proxy 镜像下载，
sha256=66cf4524a4a45a7f56567d08b2c9b6ec237bcdd78cee69fd4a59c8a0243aeafa。
缺失时脚本报错并给出下载命令；`--no-smali` 可跳过补丁（MCP 保持旧实现）。

## 已知卡点 / 注意

- 全量 smali 往返约 30 秒；回编 dex 与原 dex 布局一致性已实测，
  但**真机验证未做**：覆盖安装后须回读插件 14 个、虚拟屏、中转 presence、
  Shizuku uid=2000、MCP tools/list 与一次 tools/call。
- dex 版本写回 035 是为保 API 24-27 设备兼容；若未来新代码用到 035 后
  dex 特性（如默认方法 desugar 变化），需重新评估。
- 并行开发源码在 `~/workspace/apps/next-src/` 时构建会一并编译；
  定稿后应归入工程 `src/main/java/` 并删除 next-src 副本，避免双份漂移。
- Chromium 内核（Cefrium 约 168MiB）未进本管线：需 resources 合并与
  native lib 注入，另行评估，不要直接塞进 classes2。
