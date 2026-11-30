# 局域网互传 · 安卓 APP

一个轻量 WebView 壳：**打开即自动发现同一 Wi-Fi 内的服务端**，直接进入传输页面，不用扫码、不用输网址。

- 有电脑时：连电脑上的 `LanShare.exe`，界面由电脑端提供，APP 只有 60 KB，电脑端更新后 APP 自动是最新版。
- **没有电脑时**：点「本机开启共享」，手机自己变成主机（内置服务端 + 打包进 APK 的页面），另一台手机连上来即可互传。

## 自动发现怎么实现的

1. 电脑端在 HTTP 端口上同时监听 UDP，收到 `LANSHARE-DISCOVER/1` 广播后回复 JSON，其中 `url` 是**它根据请求来源网段推断出的、对手机可达的地址**。
2. APP 启动时向 `255.255.255.255` 与各网卡的广播地址、端口 `8080–8090` 连发探测包，收到第一个回复即加载。
3. 启动时先试上次成功的地址（1.2 秒超时），失败再广播；页面加载出错（换网络、电脑端换 IP）会自动重新发现。
4. 都失败时提供手动输入框兜底。

因此**电脑换网络、IP 变了也不用重启任何东西**，APP 重新打开或下拉等待即可重新找到。

## 构建 APK

**方式一：命令行（不需要 Android Studio / Gradle）**

```bash
python build_apk.py                     # 自动在 _tools/ 或 ANDROID_SDK_ROOT 找 SDK
python build_apk.py --sdk D:/Android/Sdk
```

脚本依次调用 `aapt2 → javac → d8 → zipalign → apksigner`，产物 `dist/LanShare.apk`，
自带 debug 签名，可直接安装。需要 JDK 17 与 Android SDK（`platforms;android-34`、`build-tools;34.0.0`）。

**方式二：Android Studio**

1. `File → Open` 选择本目录，等待 Gradle Sync。
2. `Build → Build Bundle(s) / APK(s) → Build APK(s)`，产物在 `app/build/outputs/apk/debug/`。
3. 正式签名包：`Build → Generate Signed Bundle / APK`。

两种方式源码完全一致，产物等价。

## 使用

**有电脑**：电脑运行 `LanShare.exe` → 手机连同一 Wi-Fi → 打开 APP 自动进入页面。

**只有手机（两台安卓互传）**：

1. 手机 A 打开 APP，点「本机开启共享」，页面随即打开（地址是 `127.0.0.1:8080`，仅在 A 上可见）。
2. 手机 B 打开 APP，自动发现并连上 A —— 与连电脑完全一样的界面。
3. B 上传的文件出现在 A 的文件列表里；A 点下载即可存进自己手机的「下载」目录。
4. A 的通知栏会一直显示共享地址，直到退出 APP（或从最近任务划掉）。

上传：点「选择文件」走系统文件选择器（支持多选），点「照片 / 视频」直接进相册。
下载：交给系统下载器，通知栏可看进度，文件落在手机的 `Download` 目录。

**大文件直传（GB 级）**：页面上「大文件直传」走 Java 原生读取 + 分片 PUT，绕开 WebView 的 Blob 限制。
弹窗里有进度、速度，以及**暂停 / 继续 / 取消**：暂停会立刻断掉在途连接，继续从断点续传（中断的分片整片重发、服务端按偏移覆盖），取消会清掉服务端的 `.part`。

## 已处理的安卓适配点

| 问题 | 处理 |
| --- | --- |
| 网页里点上传只弹拍照 | `onShowFileChooser` 用 `ACTION_GET_CONTENT` + `EXTRA_ALLOW_MULTIPLE`，走完整文件选择器；网页端也改用原生 `<label for>` 触发 |
| WebView 不认 `blob:` 下载 | 页面检测到 APP 环境（`window.LanShareAndroid`）后，下载一律走带 `?dl=1` 的直链，由 `DownloadListener` 交给系统下载器 |
| `confirm()/prompt()` 无反应 | 重写 `onJsConfirm` / `onJsPrompt` / `onJsAlert`，用系统对话框 |
| HTTP 明文被拦截 | `usesCleartextTraffic` + `network_security_config.xml` 放行局域网明文 |
| 换网络后页面白屏 | `onReceivedError` 触发重新发现 |
| 手机当主机时后台被冻结 | 前台服务 + 常驻通知 + Wi-Fi 高性能锁 |
| Android 14 前台服务类型校验 | 清单声明 `foregroundServiceType="dataSync"` |
| 系统下载器不认识 `filename*` | 下载链接附带 `?n=文件名`，由 `DownloadListener` 读取 |

## 目录

```
android/
├─ build_apk.py                 # 免 Gradle 的 APK 构建脚本
├─ test_server.py               # 内置服务端端到端测试（对桌面 JVM 跑）
├─ settings.gradle / build.gradle / gradle.properties
├─ dist/LanShare.apk            # 构建产物
├─ test/com/lanshare/app/Harness.java   # 用真实 JDK 跑内置服务端的联调入口
├─ test/com/lanshare/app/NativePauseTest.java  # 原生直传暂停/续传/取消的端到端测试
└─ app/
   ├─ build.gradle
   └─ src/main/
      ├─ AndroidManifest.xml
      ├─ assets/web/            # 打包进 APK 的页面（构建时从 ../web 同步）
      ├─ java/com/lanshare/app/
      │  ├─ MainActivity.java   # 自动发现、连接、文件选择、下载、JS 对话框
      │  ├─ HostService.java    # 本机作为主机的常驻前台服务
      │  ├─ LanServer.java      # 内置服务端（与 server.py 同协议，纯 Java 可单测）
      │  ├─ ChunkPusher.java    # 原生分片上传调度（纯 Java，支持暂停/续传/取消）
      │  ├─ NativeUpload.java   # ContentResolver 读文件 → 交给 ChunkPusher
      │  ├─ Qr.java             # 二维码编码器（与 qr.py 逐位一致）
      │  ├─ Discovery.java      # UDP 广播自动发现
      │  └─ Json.java           # 极简 JSON 读写
      └─ res/  layout / strings / themes / icon / network_security_config
```
