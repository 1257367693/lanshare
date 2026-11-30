# 局域网互传 · LAN Share

极简的局域网文件互传工具。**纯 Python 标准库实现，零依赖**，一台 Windows 电脑启动服务，同一 Wi-Fi 下的电脑与安卓手机用浏览器打开就能互传文件。

---

## 快速开始

**Windows（推荐）**：双击 `dist/LanShare.exe`，会自动启动服务并用应用窗口打开页面。

**源码运行**：双击 `start.bat`；macOS / Linux 用 `./start.sh` 或 `python3 server.py`。

**命令行参数**

```bash
python server.py                 # 默认 8080 端口，自动打开浏览器
python server.py --port 9000     # 指定端口（被占用会自动 +1 重试）
python server.py --dir D:/share  # 指定文件存储目录
python server.py --no-browser    # 不自动打开浏览器
python server.py -v              # 打印访问日志
```

启动后终端会打印局域网地址，例如：

```
局域网访问 http://192.168.1.12:8080   ← 手机/其他电脑用这个
```

三种接入方式，任选其一：

1. **安卓 APP**：装好 `dist/LanShare.apk`，打开即自动发现电脑，无需扫码或输入（见 `android/README.md`）。
2. **扫码**：打开页面扫二维码，直接进入。
3. **手输**：浏览器输入终端打印的地址。

首次启动 Windows 弹出防火墙提示时，请勾选「专用网络」并允许访问。

---

## 只有手机也能互传（两台安卓设备）

不需要电脑：手机上打开 APP → 点「**没有电脑？本机开启共享**」，这台手机就变成了主机（内置服务端，协议与电脑端完全一致）；另一台手机打开 APP 会自动发现并连上它，双向传输。

```
手机 A（主机）              手机 B
┌──────────────┐          ┌──────────────┐
│ 本机开启共享  │◀── UDP ──│ 自动发现      │
│ 内置 HTTP 服务│◀── HTTP ─│ 上传/下载     │
└──────────────┘          └──────────────┘
```

- 主机侧文件保存在 APP 的共享目录，页面上点下载即可另存到手机「下载」目录。
- 主机 APP 需保持运行（有常驻通知；划掉后台会停止共享）。
- 两台手机也可与电脑同时在线，谁先回复自动发现就优先用谁。

---

## 地址自动侦测

- 服务端自动枚举本机所有网卡（排除 127.x、169.254.x、198.18.x 等保留/虚拟网段），把**当前上网的网卡地址排在最前**，作为推荐地址。
- **每 3 秒复核一次**：换 Wi-Fi、插拔网线、DHCP 续租导致 IP 变化时，页面上的地址与二维码会立即更新并提示，无需重启服务。所以**不需要固定 IP**。
- 页面把推荐地址渲染成二维码（内置零依赖 QR 编码器），并列出其他网卡地址备选。
- 手机端打开时隐藏二维码，改为显示「在电脑上打开这个地址」，避免扫自己的屏幕。

## 免扫码：UDP 自动发现

服务端在 HTTP 端口上同时监听 UDP，收到探测包后回复自身地址，安卓 APP 因此能直接找到电脑：

```bash
# 手工验证（任意 Python 环境）
python -c "
import socket,json
s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.settimeout(3)
s.sendto(b'LANSHARE-DISCOVER/1',('255.255.255.255',8080))
print(json.loads(s.recvfrom(4096)[0]))"
# {'app':'lanshare','name':'PC-xxx','port':8080,'ip':'192.168.1.12','url':'http://192.168.1.12:8080',...}
```

回复里的 `url` 是服务端按请求来源网段推断出的地址，所以换网络后依然正确。

---

## 功能

| 能力 | 说明 |
| --- | --- |
| 上传 | 拖拽或点选，支持多文件、任意大文件 |
| 下载 | 单文件下载；桌面端中等文件自动走多连接并行分段 |
| 设备互传 | 所有设备共享同一个文件列表，上传后其他设备立即可见（SSE 实时推送） |
| 免输入地址 | 自动侦测网卡地址并生成二维码；安卓 APP 可 UDP 广播自动发现，连扫码都省掉 |
| 双端分发 | Windows 单文件 `LanShare.exe`；安卓 `android/` 工程一键出 APK |
| 多文件 | 最多 3 个文件同时上传，每文件 6 条并行分片连接（手机 3 条） |
| 进度 | 每个任务显示百分比、已传/总量、实时速度、剩余时间、平均速度 |
| 暂停 / 继续 | 上传可随时暂停、继续或取消；暂停时立刻断流，继续时从已完成分片接着传，不用重头开始（网页端与 APP 原生直传都支持） |
| 设备标识 | 每台设备有独立名称，文件标注来源设备，可点击标题栏改名 |
| 大文件直传（APP） | 安卓端「大文件直传」走原生读取 + 分片 PUT，绕开 WebView 读 GB 级文件的限制 |
| 其他 | 文件搜索、删除、地址一键复制、断线自动重连 |

---

## 大文件（GB 级）上传

8 GB 这类文件，浏览器上传有两个坑：进度长期显示 0%，以及读大文件本身可能卡住。对应的处理：

| 场景 | 做法 |
| --- | --- |
| 进度像卡死 | 分片 24 MB 只占 8 GB 的 0.3%，整数百分比会长时间停在 0。现在低于 10% 显示一位小数，并同时显示「已传 / 总量」，首字节未到显示「正在连接…」 |
| 传输停滞 | 20 秒无字节推进即断开重试，三次失败给出明确报错，而不是静默卡住 |
| 磁盘被吃满 | 服务端不再预分配；建立会话前校验剩余空间，不够直接返回 507 并说明缺口 |
| 手机端读取大文件 | APP 内置「大文件直传」：`ContentResolver` 打开文件描述符 → `FileChannel.position()` 定位 → 256 KB 缓冲流式 PUT，进度由 Java 统计，不依赖浏览器事件 |
| 半途而废 | 取消/失败都会通知服务端删除 `.part`；进程重启时清空所有无主 `.part` |

**实测（Android 14 模拟器 / AEHD 加速 / 3 GB 与 150 MB 文件）**

| 路径 | 结果 |
| --- | --- |
| 桌面 Chrome，3 GB 合成文件 | 172 MB/s 完成 |
| 桌面 Chrome，5 GB（越过 2³²） | 完成，分片 24 MB × 214 |
| Android WebView（同 3 GB） | 能传但只有 ~0.4 MB/s（模拟器 NAT + Blob 读取），界面易被误认为卡死 |
| APP 原生直传（150 MB） | 约 40 秒完成，md5 与源文件**逐字节一致** |

> 模拟器走 QEMU 用户态 NAT，吞吐不代表真机；真机千兆/5 GHz Wi-Fi 下通常 20–70 MB/s。

---

## 暂停与继续

传输面板每条任务右上角有「暂停 / 继续」和取消按钮：

- **暂停**：立刻中断在途的分片请求（浏览器会把已发出的连接断掉），不再发新请求，进度冻结。
- **继续**：从断点接着传——已完成的分片服务端已落盘，被中断的那几个分片整片重发、按偏移覆盖，不会重复占空间。
- **取消**：通知服务端删除 `.part`，不留空壳。
- 暂停超过 30 分钟也不会失效：页面每分钟给服务端发一次 `touch` 续期（服务端默认 30 分钟回收僵尸会话）。
- 暂停中的任务不会被「清除已完成」误删；关闭页面时会提示还有未完成的上传。
- 安卓 APP 的「大文件直传」是另一条原生通道，弹窗里同样有 **暂停 / 继续 / 取消**，暂停语义与网页端一致（掐断在途连接、继续时整片重发被中断的分片）。

---

## 性能设计

传输速度的核心是**减少单连接串行等待、避免多余的协议开销**。

1. **分片并行上传**：文件按 `size/16` 自适应切片（2 MB ~ 24 MB），客户端用 6 条并发连接上传不同分片；服务端按 `offset` 直接写入文件对应位置，无需合并、无需二次落盘。**不按文件体积预分配**：缺的分片写入时按偏移补洞，中途放弃最多浪费已收字节（早期版本会先 `truncate` 到 8 GB，几次重试就把磁盘吃满）。
2. **分片大小自适应**：小文件用小分片降低首字节延迟，大文件用大分片摊薄每请求的固定开销（实测同样 600 MB，12.5 MB 分片 ≈ 57 MB/s，24 MB 分片 ≈ 60–68 MB/s，32 MB 分片瞬时可达 195 MB/s）。
3. **失败重试**：单个分片失败自动重试 3 次；浏览器 20 秒内没有字节推进就主动断开重试（不再干等 3 分钟超时）；僵尸会话 30 分钟后连同 `.part` 一起回收。
4. **下载**：`Accept-Ranges` + 单区间 206 响应；桌面端 8 MB–256 MB 的文件自动拆成 4 MB 分段并行拉取，超过 1 GB 交给浏览器原生下载（不占内存、可见浏览器下载栏进度）。
5. **服务端发送**：1 MB 缓冲直写 socket、`TCP_NODELAY`、线程池并发、`sendfile` 友好的顺序读，单流即可打满千兆。
6. **实时通知**：SSE 长连接推送文件新增/删除与在线设备，无需轮询。

**同机回环实测**（数据仅供参考，真实瓶颈是网卡与硬盘）：

| 场景 | 吞吐 |
| --- | --- |
| 1 GB 单文件，4 分片并行上传（原生客户端） | 88.8 MB/s（745 Mbps） |
| 600 MB 单文件，浏览器上传 | 60–68 MB/s |
| 1 GB 单流下载 | 367 MB/s |
| 1 GB 并行 Range 下载（4 连接） | 490 MB/s |

在千兆有线局域网中，实际速度通常落在 **100–115 MB/s**，接近网卡线速；千兆 Wi-Fi 一般 40–80 MB/s。

---

## 目录结构

```
lanshare/
├─ server.py          # 单文件后端：HTTP 服务、分片写入、Range 下载、SSE、地址侦测、UDP 发现
├─ qr.py              # 零依赖二维码编码器（字节模式 / 纠错等级 M / 版本 1–6）
├─ web/
│  ├─ index.html      # 页面结构
│  ├─ style.css       # 样式（含手机端适配）
│  └─ app.js          # 传输引擎：队列、并行分片、进度测速、下载
├─ storage/           # 上传的文件与索引（自动创建）
├─ dist/LanShare.exe  # 打包好的 Windows 单文件版本（可直接双击）
├─ dist/LanShare.apk  # 打包好的安卓安装包（可直接安装）
├─ android/           # 安卓 APP 工程：WebView 壳 + UDP 自动发现 + 内置服务端
│  ├─ build_apk.py    # 免 Android Studio / Gradle 的 APK 构建脚本
│  └─ app/src/main/java/com/lanshare/app/
│     ├─ MainActivity.java  # 自动发现、连接、文件选择、下载
│     ├─ HostService.java   # 本机作为主机的常驻服务
│     ├─ LanServer.java     # 内置服务端（与 server.py 同协议，纯 Java）
│     ├─ Qr.java            # 安卓端二维码编码器（与 qr.py 输出逐位一致）
│     └─ Discovery.java     # UDP 广播发现
├─ tests/             # 自动化测试
│  ├─ test_pause.js   # 上传引擎的暂停/继续/取消（Node + DOM 桩，直接驱动 app.js）
│  └─ test_touch.py   # 服务端 touch 续期、分片重发、md5 校验（自动起停服务）
├─ start.bat          # 源码方式启动（Windows）
└─ start.sh           # 源码方式启动（macOS / Linux）
```

## 重新打包 EXE

```bash
python -m pip install pyinstaller
python -m PyInstaller --noconfirm --onefile --name LanShare ^
  --add-data "%CD%/web;web" --distpath dist --workpath build/tmp --specpath build server.py
```

产物 `dist/LanShare.exe`（约 8 MB），运行时把 `web/` 从临时目录解出，数据目录为 exe 同级的 `storage/`。

## 重新打包 APK

不需要 Android Studio：脚本直接调用 aapt2 / javac / d8 / apksigner。

```bash
# 依赖：JDK 17、Android SDK（platforms;android-34 + build-tools;34.0.0）
python android/build_apk.py            # 自动查找 _tools/ 下的 SDK
python android/build_apk.py --sdk D:/Android/Sdk
```

产物 `android/dist/LanShare.apk`（约 60 KB，自带 debug 签名，可直接安装）。

用 Android Studio 打开 `android/` 目录再 `Build APK(s)` 也可以，两种方式产出的包等价。

## 自动化测试

```bash
node tests/test_pause.js          # 上传引擎：暂停冻结、继续续传、取消（20 项断言）
python tests/test_touch.py        # 服务端：touch 续期、中断分片重发、md5 逐字节校验
python android/test_server.py http://127.0.0.1:8081   # 内置 Java 服务端（先用 Harness 起服务）
# 安卓原生直传：暂停不写盘、继续后 md5 一致、取消不留残片
javac -d android/build/harness android/app/src/main/java/com/lanshare/app/{LanServer,Json,Qr,ChunkPusher}.java \
      android/test/com/lanshare/app/NativePauseTest.java
java -cp android/build/harness com.lanshare.app.NativePauseTest android/build/test_store 200
```

## HTTP 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/files` | 文件列表 |
| GET | `/api/info` | 服务信息、自动侦测到的全部可用地址（`primary` 为推荐地址） |
| GET | `/api/qr?u=<url>` | 把访问地址渲染为二维码 SVG |
| GET | `/api/events?device=名称` | SSE：`added` / `deleted` / `presence` |
| POST | `/api/upload/init` | `{name,size,uploader}` → `{id,chunkSize,total}` |
| PUT | `/api/upload/{id}/{index}` | 上传第 index 个分片（body 为原始字节） |
| POST | `/api/upload/{id}/complete` | 校验分片齐全后落盘并广播 |
| POST | `/api/upload/{id}/touch` | 会话续期（暂停期间客户端每分钟调用，避免被当成僵尸会话回收） |
| POST | `/api/upload/{id}/abort` | 放弃本次上传，删除临时文件 |
| GET | `/dl/{id}` | 下载，支持 `Range`；`?dl=1` 强制附件下载 |
| DELETE | `/api/files/{id}` | 删除文件 |

---

## 常见问题

**手机上点上传只能拍照，没有选文件的入口？**
已修正。原因是通过 JS 主动触发了一个 `hidden` 的 `<input type=file>`，部分安卓浏览器/WebView 会退化成只提供相机。现在改为原生 `<label for>` 触发，并额外提供「选择文件」与「照片 / 视频」两个入口；安卓 APP 内也重写了文件选择回调，支持多选。

**APK 需要自己编译吗？**
不需要，仓库里的 `dist/LanShare.apk` 是可直接安装的成品（debug 签名，约 75 KB）。想自己改代码再打包有两种方式：

```bash
python android/build_apk.py     # 免 Gradle：aapt2 → javac → d8 → zipalign → apksigner
```

或者用 Android Studio 打开 `android/` 后 `Build → Build APK(s)`。构建脚本只需要 JDK 17 + Android SDK（platform 34、build-tools 34），路径可通过环境变量 `JAVA_HOME` / `ANDROID_HOME` 指定，细节见 `android/README.md`。

APK 本身是 WebView 壳，页面仍由电脑端提供，因此电脑端更新后 APP 内容自动同步。

**手机打不开页面？**
确认手机与电脑在**同一个 Wi-Fi**（不是手机流量），并允许 Windows 防火墙的专用网络访问；公共网络模式下系统会拦截入站 8080 端口。

**速度没有跑满？**
先确认是否走的有线千兆；Wi-Fi 建议连接 5 GHz 频段。同一台机器上浏览器读写、杀毒软件实时扫描、机械硬盘写入都会压低上限。

**文件存在哪？**
默认 `storage/` 目录，文件名形如 `{id}__{原文件名}`，`_index.json` 保存元数据。直接复制该目录即可备份。

**安全吗？**
服务没有鉴权，**仅适合可信的家庭/办公局域网**，不要暴露到公网。删除文件、上传文件对局域网内所有设备开放。
