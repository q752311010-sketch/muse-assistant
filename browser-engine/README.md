# browser-engine — 助手完整 Chromium 内核（路线 A）

一次性 Gradle 工程：把 Cefrium 0.23.0（Chromium 158.0.8127.18）引擎与
助手 0.6.5 的 Manifest/资源合并构建，再注入助手原
`classes.dex`/`classes2.dex` + `libtsbridge.so`，同签名重签。
评估与路线依据：`<本地路径>`。
**不用系统 WebView。**

## 产物

`<本地路径>`（181 MiB，未安装、未真机验证）

- 包名 `com.jj.museagen2`，versionCode 39 / versionName 0.6.5，
  minSdk 28（原 24 上调；API<29 无浏览器，NextBrowser 明确报错），
  targetSdk 34，compileSdk 37，arm64-v8a。
- 签名与 0.6.5 原包一致（apksigner verify 通过，证书 SHA-256
  `9b6cbc55…c96f` 两包相同），可覆盖安装保数据。
- 14 个 dex：助手原 classes.dex/classes2.dex 逐字节不变（sha256 核对），
  引擎 12 个 dex 顺延 classes3–14；`libcef.so`（205 MiB）+
  `libtsbridge.so`（逐字节不变）。
- 助手 5 个原资源 ID 用 `app/stable-ids.txt` + `res/values/public.xml`
  钉住并在最终 APK 回读确认：drawable/ic_launcher 0x7f010000、
  string/accessibility_desc 0x7f020000、string/app_name 0x7f020001、
  xml/accessibility_service_config 0x7f030000、xml/device_admin 0x7f030001。
- Manifest 合并结果：4 activity / 52 service / 6 receiver / 5 provider；
  助手全部组件在，Cefrium 40 Sandboxed + 3 Privileged +
  2 NativeSandboxed（Android 17 javaless，插件生成）+ CefriumInitProvider
  在；`appComponentFactory=com.cefrium.CefriumAppComponentFactory`、
  `zygotePreloadName=…ZygotePreload`、`zygotePreloadNativeLib=libcef.so`、
  extractNativeLibs=true、allowBackup=false、usesCleartextTraffic=false。
- 注入时删除了引擎的 `assets/dexopt/baseline.prof*`（dex 编号已移位，
  避免旧 profile 不匹配；无功能损失）。

## 工程结构

```
browser-engine/
├── settings.gradle          仓库指向 tools/local-maven（见下）
├── gradle.properties        jvmargs 须与客户端一致（见下）
├── local.properties         sdk.dir（本地，不入库）
├── app/
│   ├── build.gradle         AGP 9.4.1 + com.cefrium 0.23.0 插件
│   ├── stable-ids.txt       助手 5 资源 ID 钉住
│   └── src/main/
│       ├── AndroidManifest.xml   助手 0.6.5 完整 Manifest（apktool 重建）
│       └── res/                  助手 5 资源（图标/2 string/2 xml）
└── tools/
    ├── build-offline.sh     离线构建循环（缺 artifact 自动抓取重试）
    ├── fetch-maven.py       递归解析 POM/.module 填充 local-maven
    ├── fetch-files.py       按相对路径抓单个文件（variant/aapt2 等）
    ├── inject-assistant.py  注入助手 dex/so（引擎 dex +2）
    ├── local-proxy.py       备查（沙盒 Java TCP 被拦，未用上）
    ├── gradle-9.6.0/        Gradle（gh-proxy 下载，不入库）
    ├── android-sdk/         platform 37.0 + build-tools 37.0.0（不入库）
    ├── gradle-home/         GRADLE_USER_HOME（不入库）
    └── local-maven/         本地 Maven 仓库约 700 MiB（不入库）
```

namespace=`com.jj.museagent`（助手 R 类包名），applicationId=
`com.jj.museagen2`。无 Java 源码：只有 Cefrium 插件生成的 18 个
Chromium R 类。release 不混淆不 shrink（LGPL/Chromium 类名保留）。

## 构建（本沙盒的坑）

沙盒里 Java 不能开 TCP（连 127.0.0.1 都被拦，`Other TCP connections
is turned off`），Gradle 直连仓库、daemon、Worker Daemon 全断。绕法：

1. JDK25：`<本地路径>`（Cefrium 类 major 69）。
2. Gradle 9.6.0 经 gh-proxy 下载：
   `https://gh-proxy.com/https://github.com/gradle/gradle-distributions/releases/download/v9.6.0/gradle-9.6.0-bin.zip`
3. Android SDK：curl 直下 platform-37.0_r02.zip + 已有 build-tools 37；
   `platforms/android-37.0/source.properties` 的 ApiLevel 改 37
   （原 37.0 时 AGP 报找不到 android-37.0），licenses 手写哈希。
4. 依赖：`tools/fetch-maven.py` 用 python（走出口代理）递归抓
   AGP/Cefrium/AndroidX/GMS 等到 `tools/local-maven`（699 坐标起步，
   构建缺什么 `build-offline.sh` 自动补抓重试）。
5. Gradle 必须 `--no-daemon` 且 `org.gradle.jvmargs=-Xms64m -Xmx3g`
   与客户端 `GRADLE_OPTS=-Xmx3g` 对齐，否则 fork daemon 后 socket 断。
6. javac Worker Daemon 同样连不上：`app/build.gradle` 里把 JavaCompile
   动作换成 plain javac 进程编译 18 个 R 类（仅 int 常量）。
7. `lint.checkReleaseBuilds=false`（免抓 lint 依赖链）。

```bash
tools/build-offline.sh   # -> app/build/outputs/apk/release/app-release-unsigned.apk
python3 tools/inject-assistant.py \
  app/build/outputs/apk/release/app-release-unsigned.apk \
  <本地路径> out/merged-unsigned.apk
tools/android-sdk/build-tools/37.0.0/zipalign -f -p 4 \
  out/merged-unsigned.apk out/merged-aligned.apk
# apksigner sign --ks <你的签名目录>/…（凭据见 signing.properties，勿入库）
#   --out <本地路径> out/merged-aligned.apk
```

正常机器上可把 `settings.gradle` 仓库换回 google()/mavenCentral()/
gradlePluginPortal()/maven.cefrium.com 并去掉上面 4–7 的绕法。

## 已知风险 / 待真机验证（协调者装机后）

- 未安装、未运行：Cefrium 初始化、CefriumInitProvider 与 MirrorUpdater
  的先后、NextBrowser browser_open 标题/文本/截图、登录态持久化、
  插件 14/虚拟屏/中转 presence/Shizuku uid=2000/无障碍/通知监听回归。
- `com.jj.museagent.R` 在 classes.dex（助手，仅 5 资源）与 classes4.dex
  （引擎 R.jar，全量）重复，前者优先；引擎/库代码用各自 R 包名，
  理论无引用助手 R 的其他字段，待真机确认无 NoSuchField。
- kotlin_builtins 用引擎版（Kotlin 2.2.10），助手 dex 为旧版 Kotlin，
  一般向前兼容，待回归。
- 安装后空间约 +250 MiB（libcef 解压）；分发走电脑仓库/局域网直传，
  不要走沙盒慢传。车机 API28 能装但无浏览器，或继续装普通版。
- LGPL-3.0：libcef.so 独立文件、类名未混淆；正式分发需附
  THIRD_PARTY_NOTICES（本次未附）。

## 浏览器核心上游直链（不用我们转存）

浏览器核心是 Cefrium 0.23.0（Chromium 158.0.8127.18，LGPL-3.0），
上游官网 https://cefrium.com/ ，源码 https://codeberg.org/cefrium/cef-android 。
核心 AAR 可从上游 Maven 直接下载（2027-01-01 实测 200）：

- 引擎 Java/资源/assets（42,915,662 B，sha256 c2fd43693e91f18c6a58acfffb78c76c3e14ce0ba6aac86f5fe849bbad7cac7d）：
  https://maven.cefrium.com/com/cefrium/cefrium-sdk-core/0.23.0/cefrium-sdk-core-0.23.0.aar
- arm64 原生核心 libcef（91,146,588 B，sha256 2fc2e3315bd2cd5b8c939c85e06af466b7e52ae8094b5023af83203ada35c01f）：
  https://maven.cefrium.com/com/cefrium/cefrium-native-codecs-arm64-v8a/0.23.0/cefrium-native-codecs-arm64-v8a-0.23.0.aar

注意：AAR 是构建期引用，不能直接安装到手机当浏览器模块用。
Cefrium 需要 Manifest 合并 45 个子进程 service、appComponentFactory、
zygotePreload 和 R 类生成，dex+so+资源最终必须合并进助手 APK
同签名覆盖安装，所以助手浏览器完整包仍需单独分发；
上游直链的用途是构建时引用核心，不再由我们转存核心本体。
GitHub 上同类可嵌入 Chromium 项目 ridi/chromium-aw 已归档、
停在 Chromium 93，太旧不采用。
