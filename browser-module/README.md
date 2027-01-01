# Muse 浏览器核心模块

独立模块包 `com.jj.musebrowser`，与助手本体分开：

- 浏览器核心直接引用上游 Cefrium 0.23.0（Chromium 158，LGPL-3.0）：
  `implementation 'com.cefrium:cefrium-sdk-core:0.23.0'` +
  `com.cefrium:cefrium-native-codecs-arm64-v8a:0.23.0`，
  仓库 https://maven.cefrium.com ，上游 https://cefrium.com/ ，
  源码 https://codeberg.org/cefrium/cef-android 。
  上游只提供 AAR 核心（classes.jar + res + libcef.so），没有可直接
  安装的完整核心 APK；AAR 必须在构建期合并 Manifest（45 个子进程
  service、appComponentFactory、zygotePreload）与资源后才能运行，
  运行时下载 AAR 导入助手进程不可行（隔离渲染进程只能访问 APK 内
  dex/so，下载的 .class 也不是 dex）。所以核心在本模块构建期引用
  上游，助手只下载本模块包，不下载助手+核心完整包。
- 助手内点「下载安装浏览器模块」或 browser_open 需要时，后台下载
  本模块、校验、静默安装，随后经 Binder IPC 合并调用
  （browser_open / browser_status），无多余操作。
- IPC 只接受助手包 com.jj.museagen2 调用。
- API < 29（如车机 Android 9）无完整 Chromium，不回退 WebView。

构建：JDK 25 + Gradle，`./gradlew :app:assembleRelease` 后用发布签名签。
