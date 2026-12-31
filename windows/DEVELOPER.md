# 妍宇远程（YanYu Remote）Windows 端 · 开发文档

> **基于 WebRTC 深度定制**：视频入口（自研采集 + 硬件 H.264/MF MFT 编码，经 RTCEncodedVideoFrameInjector 注入）、控制面（自建信令与配对、DataChannel 应用协议）、网络面（自建 STUN/TURN、反向隧道与反代）、画质控制（档位/自适应/保活/PLI→IDR）、系统能力（Windows 服务与安全桌面、SendInput 注入、RDP 保活）均为深度定制，WebRTC 作为标准传输底座。

本仓库为 Windows 端源码（Java 17 主程序 + C# 辅助进程），同时包含被控端（HostEngine）与控制端引擎（ControllerEngine），以及系统服务、采集编码 helper、安装器源码。不含编译产物，不含移动端与后端源码。

## 1. 功能列表

- **远程桌面画面**：被控端采集桌面，经 WebRTC 视频轨道发送，控制端 `SessionView` 显示；同一连接上有可靠有序数据通道 `xk` 承载控制消息。
- **画质档位与自适应**：控制端通过 `quality` 消息选择分辨率/帧率，被控端按模式上限裁剪并回 `quality_state`；出站网络统计可触发自适应降档，静止画面自动降为静态保活帧率与码率，保活/RDP 会话按 60fps/1080p 封顶。
- **采集与编码**：默认 WGC 抓屏 → D3D11 转 NV12 → Media Foundation H.264 硬件编码（`wgc_mft_capture.exe`，共享内存环形缓冲零拷贝读取）→ 编码帧注入 WebRTC；不可用时回退 DXGI / GDI / Robot 采集，编码可走 native H.264 或 ffmpeg 软件注入器（`encoderMode`）。
- **键鼠输入**：数据通道 `move/down/up/wheel/key/text` 由被控端 `InputInjector`（Win32 SendInput，附带 Robot 回退）注入；鼠标坐标 0..1 归一化，支持区域/窗口内归一化（`relTo:"region"`）。
- **安全桌面（锁屏 / UAC）**：`YanYuRemoteSvc`（LocalSystem 服务）检测 Winlogon 安全桌面，启动 `yy_secure_helper.exe`（GDI 抓屏 + MF H.264 编码、SendInput）并通过命名管道 `\\.\pipe\yanyu_secure_ipc` 与主程序交互；进入安全桌面时视频改由 helper 提供、输入全部改走助手，退出后恢复。
- **音频回环**：`AudioKeeper` 调用 Python 脚本（WASAPI 回环采集）把系统播放音频作为 WebRTC 音频轨道发送，`audio_play.py` 为播放辅助。
- **文件共享 / 文件传输**：被控端通过 `fileShareRoot` 暴露目录（空 = 整台电脑）；控制端用 `fs_*` 消息浏览、下载、上传、取消；二进制块经同一数据通道传输；支持下载到本机、内存预览、临时缓存与在线播放（本机回环 HTTP 供系统播放器读取，见 §2.4）。
- **端口映射 / 反向隧道 / 转发**：`TunnelManager` 用 OpenSSH `-R` 为账号的隧道端口建立反向转发（本机 RDP 3389 与管理映射的目标端口）；端口由后端 `/api/v1/account/tunnel` 分配，HTTP/WS 公网入口由后端反代与网关负责（见 §2.5）。
- **窗口切换与区域采集**：`win_get/win_list/win_select/win_state` 选择整屏或某个窗口采集，`region` 设置局部区域；`cursor` 推送光标位置。
- **剪贴板/文本**：文本输入走 `text`（模拟键入）；纯文本剪贴板内容与普通文本输入共用该通道。
- **会话管理**：配对码 `pairCode` 校验、接受/拒绝、多会话（普通会话 + 文件专用会话 `fileOnly`）、`bye` 结束、退出释放采集与轨道。
- **账号 / 设备 / 更新**：`ApiClient` 负责登录注册、设备列表、端口映射管理、更新检查；`AutoStart` 开机自启，`Elevation` 负责 UAC 提权。
- **系统服务与锁屏/UAC 辅助**：`YanYuRemoteSvc.exe` + `yy_secure_helper.exe` + 主程序 `SecureDesktopBridge`（详见 `svc/PROTOCOL.md`）。

## 2. 接口清单

### 2.1 数据通道 `xk` 文本消息（JSON，`t` 字段）

方向：C = 控制端 → 被控端；H = 被控端 → 控制端。

| `t` | 方向 | 主要字段 | 说明 |
|---|---|---|---|
| `ping` | C→H | `ts`（可选） | 心跳/测 RTT；被控端回 `pong` |
| `pong` | H→C | `ts`（回显） | 对 `ping` 的应答 |
| `hello` | 双向 | — | 兼容占位（被控端忽略） |
| `quality` | C→H | `fps`, `width`, `height` | 请求画质档位 |
| `quality_state` | H→C | `fps`, `width`, `height` | 实际生效档位 |
| `screen` | C→H | `off`（bool） | 屏幕开关请求（本版本已移除该功能，恒回 `ok:false`） |
| `screen_state` | H→C | `off`, `ok`, `err` | `screen` 应答 |
| `region` | C→H | 区域矩形 `x,y,w,h` 等 | 设置区域采集 |
| `region_state` | H→C | `x`,`y`,`w`,`h`,`active`,`err?` | 区域状态 |
| `move` | C→H | `x`, `y`；可选 `relTo:"region"` | 鼠标移动（0..1；区域/窗口内归一化） |
| `down` / `up` | C→H | `b`（0 左/1 右/2 中） | 鼠标按键按下/抬起 |
| `wheel` | C→H | `d` | 滚轮 |
| `key` | C→H | `vk` | 键盘虚拟键码 |
| `text` | C→H | `s` | 文本输入 / 剪贴板文本 |
| `win_get` | C→H | — | 请求立即推送窗口列表 |
| `win_select` | C→H | `id`（窗口句柄；0=整屏） | 选择窗口或整屏采集 |
| `win_list` | H→C | `wins:[{id,idHex,title,app,x,y,w,h,min}]`, `ts` | 窗口列表（约 1.5s 定时/按需） |
| `win_state` | H→C | 当前窗口采集状态 | 窗口切换/状态 |
| `cursor` | H→C | 光标位置/形状 | 光标同步 |
| `no_screen` | H→C | 原因/提示字段 | 无法采集（锁屏/UAC/无屏幕） |
| `secure` | H→C | `active`（bool） | 进入/退出安全桌面 |
| `stats` | H→C | `fps`, `kbps`, `src`, `frames`, `bytes`, `secure`（bool） | 周期统计；安全桌面期间 `src:"helper"` |
| `keyframe` | H/内部 | — | 安全桌面下向助手请求关键帧（经本地管道，不走数据通道） |
| `fs_info` | C→H / H→C | 请求 `{t}`；应答 `name/size/...` | 文件信息 |
| `fs_list` | C→H / H→C | 请求 `id`, `path`；应答 `id`, `path`, `parent?`, `entries`（`name,dir,size,mtime`） | 列目录（`path` 空=根） |
| `fs_dl` | C→H | `id`, `path`, `offset`（可选，默认 0） | 开始下载（可带起始偏移用于在线播放） |
| `fs_dl_begin` | H→C | `id`, `name`, `size`, `offset` | 下载开始 |
| `fs_dl_cancel` | C→H | `id` | 取消下载 |
| `fs_dl_end` | H→C | `id`, `ok`（`err` 失败时） | 下载结束 |
| `fs_ul_begin` | C→H | `id`, `name`, `size` | 开始上传 |
| `fs_ul_ready` | H→C | `id` | 可开始上传（否则 `fs_err`） |
| `fs_ul_end` | C→H | `id` | 上传数据发送完毕 |
| `fs_ul_cancel` | C→H | `id` | 取消上传 |
| `fs_ul_done` | H→C | `id`, `ok` | 上传结果 |
| `fs_err` | H→C | `id`, `err` | 文件错误（权限/越界/不存在/超限） |

- 二进制帧（仅文件传输）：`[4 字节 ASCII 标签 "FSDL"（下载）或 "FSUL"（上传）][4 字节大端 id][≤16 KB 负载]`；单帧最大 16KB，文件最大 4GB，缓冲积压上限 256KB（见 `FileShareCodec`）。
- 进度：没有单独的进度消息 `t`；控制端按已收字节数 / `size` 本地计算并展示。
- `fileOnly` 会话只放行 `ping` 与 `fs_*`，其余消息被忽略。
### 2.2 信令 WebSocket（`wss://…/signal/ws`）

客户端 → 服务端：

| `type` | 字段 | 说明 |
|---|---|---|
| `hello` | `id`, `secret`, `name` | 设备上线注册 |
| `relay` | `to`, `data{}` | 中继给指定设备 ID |
| `who` | `id` | 查询设备在线状态 |

服务端 → 客户端：`welcome`；`relay`（`from`, `data{}`）；`relay_error`（`code`）；`error`（`code`：`replaced`/`id_taken` 等，`msg`）。

`relay.data.kind`：`connect`（字段 `code` 配对码；`fileOnly:true` 为仅文件会话）、`accept`、`reject`（带原因）、`signal`（`msg` 为 SDP `offer/answer` 或 `candidate`/`end-of-candidates`）、`bye`。

### 2.3 REST（`apiBase`，默认 `https://remote.example.com`，需 `Authorization: Bearer <token>`）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/auth/register` | 注册 |
| POST | `/api/v1/auth/login` | 登录（返回 token） |
| POST | `/api/v1/auth/logout` | 退出 |
| GET | `/api/v1/auth/me` | 当前账号 |
| POST | `/api/v1/auth/change-password` | 修改密码 |
| GET / POST | `/api/v1/devices` | 设备列表 / 新增 |
| GET / DELETE | `/api/v1/devices/{id}` | 设备详情 / 删除 |
| GET | `/api/v1/account/tunnel` | **隧道端口分配**（见 §2.5） |
| GET / POST | `/api/v1/mappings` | 映射列表 / 新建（`alias`, `targetHost`(默认 127.0.0.1), `targetPort`, `protocol`（`http`/`ws`…）, `note`） |
| PATCH / DELETE | `/api/v1/mappings/{id}` | 启停（`enabled`）/ 删除映射 |
| GET | `/api/v1/update/latest?platform=windows&version=<当前版本>` | 更新清单（无需鉴权） |

### 2.4 文件共享 / 文件传输

- **模型**：被控端会话持有 `FileShareHost`（根目录 = `Config.effectiveFileShareRoot()`）。`fileShareRoot` 为空 → **整台电脑模式**（`fileShareRestricted()` 返回 false，可浏览所有盘符）；非空 → 仅暴露该目录（`fileShareRestricted()` 返回 true，路径越界拒绝）。系统属性 `-Dxk.fileshare.root` 可覆盖。
- **通道**：所有 `fs_*` 文本消息与 `FSDL`/`FSUL` 二进制块都走 WebRTC 数据通道 `xk`（同一连接），不经过后端，也不走公网 HTTP。
- **消息**：见 §2.1 表中 `fs_info / fs_list / fs_dl / fs_dl_begin / fs_dl_cancel / fs_dl_end / fs_ul_begin / fs_ul_ready / fs_ul_end / fs_ul_cancel / fs_ul_done / fs_err`。
- **下载（控制端发起）**：
  - 普通下载：保存到 `-Dxk.fileshare.downloads` 指定目录，默认 `%USERPROFILE%\Downloads\妍宇远程`，先写 `.part` 临时文件、完成后改名；取消/失败/会话结束清理 `.part`。
  - 内存预览：文本/小文件读入内存（有最大字节数，超出可截断并取消下载）。
  - 临时缓存预览：媒体文件写入 `-Dxk.fileshare.previewdir` 临时缓存后交给系统播放器，关闭后由 `deletePreviewCache` 清理。
  - **在线播放（本机 HTTP 回环）**：控制端在本机起一个临时 HTTP 服务 `http://127.0.0.1:<随机端口>/v/<token>/<文件名>`，系统播放器按 `Range` 请求播放；控制端把所需数据通过 `fs_dl`（带 `offset`）从被控端取回并写回 HTTP 响应，不落盘。该 HTTP 仅在控制端本机回环可达，只用于播放器消费。
- **上传（控制端发起）**：`fs_ul_begin{id,name,size}` → 被控端回 `fs_ul_ready` → 二进制 `FSUL` 块 → 控制端 `fs_ul_end` → 被控端写 `<文件名>.<id>.part`，校验大小后改名为最终文件并回 `fs_ul_done{ok}`；取消/失败/会话结束会中止并清理 `.part`。
- **实现位置**：协议/限制 `FileShareCodec.java`；被控端 `FileShareHost.java`；控制端 `FileShareController.java`；控制端 UI `FileSharePanel.java`。
- **本机临时文件清理**：下载 `.part`（控制端）、上传 `.part`（被控端）、临时缓存目录（`deletePreviewCache`）、内存预览缓冲（取消/完成后释放）。

### 2.5 端口映射 / 反向隧道 / 转发

- **配置**：`Config.tunnelEnabled`、`tunnelSshUser`（默认 `root`）、`tunnelSshHost`（空=取 `apiBase` 的主机名）、`tunnelSshPort`（默认 22）、`tunnelSshKey`（默认 `<数据目录>\tunnel_key`）、`tunnelKnownHosts`。
- **端口分配（后端）**：`GET /api/v1/account/tunnel` 返回账号的端口区间/SSH 信息、本设备的 `rdpPort` 以及每个映射的 `{ id, alias, tunnelPort, targetPort, protocol, enabled }`。`rdpPort` 分配给“本机 RDP 3389”，`tunnelPort` 分配给对应映射的 `targetPort`。
- **客户端行为**：`TunnelManager` 登录后每 15s 轮询该接口（映射变更时也立即刷新），把 `tunnelEnabled=true` 的条目合并为一条 OpenSSH 命令：`ssh -N -T -i <key> -p <port> -R 127.0.0.1:<tunnelPort>:127.0.0.1:<targetPort> [重复] -o BatchMode=yes -o ExitOnForwardFailure=yes -o ServerAliveInterval=30 -o ServerAliveCountMax=3 -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile=<known_hosts> <user>@<host>`。即隧道监听在 **SSH 服务器（后端主机）的 127.0.0.1:<tunnelPort>**，转发回本机 `127.0.0.1:<targetPort>`（RDP 为 3389）。
- **客户端 UI**：`MappingsPage` 调 `/api/v1/mappings`（GET/POST/PATCH/DELETE）创建/启停/删除映射并展示各设备 RDP 隧道端口与当前隧道状态；旧版遗留端口 `13489/18899/18900/18080` 不会被接管或关闭。
- **后端/网关（不属于本仓库）**：`yanyud` 等后端服务把公网入口反代到 `127.0.0.1:<tunnelPort>`（ReverseProxy 语义），HTTPS/WS 域名与证书由网关（如 Caddy/入口代理）负责；客户端只做“建立 SSH 反向转发 + 展示状态 + 管理映射”。后端接口与反代细节见后端仓库 `server/DEVELOPER.md`。
## 3. 配置与参数

### 3.1 `Config` 字段（`<数据目录>\config.json`，主要字段）

| 字段 | 默认 | 说明 |
|---|---|---|
| `id` / `secret` / `pairCode` / `name` | 自动生成 | 设备 ID、信令密钥、配对口令、设备名 |
| `signalUrl` | `wss://remote.example.com/signal/ws` | 信令 WebSocket |
| `apiBase` | `https://remote.example.com` | REST 基址 |
| `iceServers` | 默认 STUN/TURN 列表（`Config.defaultIce()`） | WebRTC ICE 服务器（`urls`, `username`, `password`） |
| `token` / `username` / `email` / `role` / `rememberAccount` / `savedAccount` | — | 登录态与账号记忆 |
| `encoderMode` | `auto` | 视频编码模式：`auto` / `zero` / `injector` / `bridge` / `native` |
| `defaultQuality` / `qualitySchema` | 0 / 1 | 默认画质档位与档位版本 |
| `autoStart` / `minimizeTray` / `autoElevate` | false / false / true | 开机自启、最小化托盘、UAC 提权 |
| `autoCheckUpdate` / `lastUpdatePromptAt` | true / 0 | 自动更新检查（24h 节流） |
| `agreementVersion` | "" | 已同意协议版本 |
| `audioLoopback` / `wgcEnabled` / `gameModeForce` | true / true / false | 音频回环、WGC 采集、游戏模式（≥10 Mbps 下限） |
| `staticKeepFpsCap` / `staticGraceSeconds` | 0 / 120 | 静态保活帧率上限（0=跟随目标 fps）、静止宽限秒数 |
| `autoScreenOff` | false | 预留（屏幕关闭功能已移除） |
| `fileShareRoot` | "" | 文件共享根目录（空=整机） |
| `tunnelEnabled` / `tunnelSshUser` / `tunnelSshHost` / `tunnelSshPort` / `tunnelSshKey` / `tunnelKnownHosts` | true / `root` / "" / 22 / `<数据目录>\tunnel_key` / "" | 反向隧道参数 |
| `keepUser` / `keepPass` / `keepaliveEnabled` | `xk` / "" / false | 保活/RDP 会话 |
| `knownServices` / `recent` | — | 本机已知服务、最近设备 |

数据目录解析顺序：`-Dxk.config.dir` > 环境变量 `XKREMOTE_DATA_DIR` > `YOUR_DATA_DIR`（Windows 且 D 盘存在）> `%APPDATA%\XKRemote`。`config.json`、`app.log` 等均位于该目录。

### 3.2 命令行与系统属性（常用）

- 命令行：`--selftest`（无头集成自测 `SelfTest`）、`--auto-connect <ID> <CODE>`（启动后自动连接）、`--ui-smoke <DIR>`（以 DIR 为配置目录跑 UI/逻辑自检）。
- 系统属性：`-Dxk.config.dir=<目录>`；`-Dxk.encoder.mode=auto|zero|injector|bridge|native`；`-Dxk.forceRelay=true`（仅 TURN）；`-Dxk.fileshare.root=…`/`-Dxk.fileshare.downloads=…`/`-Dxk.fileshare.previewdir=…`；`-Dxk.audio.loopback=true|false`；`-Dxk.wgc.enabled=true|false`；`-Dxk.zero.helper=<exe 路径>`；`-Dxk.ffmpeg=<ffmpeg 路径>`；`-Dxk.signal.reconnect.first.ms=…`；`-Dxk.injector.test=1`（注入器测试源）。其余以源码中 `System.getProperty("xk.…")` 为准。

## 4. 构建与运行

### 4.1 依赖

- Windows 10/11 x64；**JDK 17**（`javac`/`java`/`jar`/`jpackage`；脚本默认 `YOUR_JDK_PATH\bin`）。
- **.NET Framework 4 `csc.exe`**（`C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe`）与 Windows SDK WinMD（`C:\Windows\System32\WinMetadata`）用于 C# 辅助进程（WGC 编码 helper 需 WinRT 组件）。
- `desktop/lib/` 下 Java 依赖：`gson-2.11.0.jar`、`jna-5.14.0.jar`、`webrtc-java-1.0.2.jar`、`webrtc-java-1.0.2-windows-x86_64.jar`、`webrtc-java-swing-1.0.2.jar`（源码副本未附带，需自备）。
- Python 3（音频回环脚本）、OpenSSH 客户端 `ssh.exe`（反向隧道）、`ffmpeg.exe`（仅软件注入器/编码桥需要，可选）。

### 4.2 构建步骤（按顺序）

```powershell
# 1) 采集/编码 helper（输出 wgc_mft_capture.exe，并复制到 desktop\src\main\resources\dxgi\）
powershell -ExecutionPolicy Bypass -File desktop\wgc\build_wgc_mft.ps1

# 2) 系统服务与安全桌面 helper（输出 YanYuRemoteSvc.exe / yy_secure_helper.exe / SecurePipeTest.exe）
powershell -ExecutionPolicy Bypass -File svc\build_svc.ps1

# 3) 编译 Java 主程序并打 XKRemote.jar（可选 -RunSelfTest / -SkipSmoke）
powershell -ExecutionPolicy Bypass -File desktop\build_desktop.ps1

# 4) jpackage 生成 app-image 与 zip（可选 -SkipBuild / -SkipAppSmoke）
powershell -ExecutionPolicy Bypass -File desktop\build_appimage.ps1

# 5) 生成安装器 exe（版本取 Theme.VERSION；可选 -SkipBuild / -SkipAppSmoke）
powershell -NoProfile -ExecutionPolicy Bypass -File build_installer.ps1
```

仅做 Java 源码编译校验：

```powershell
javac -encoding UTF-8 -cp "desktop\lib\*" -d build\classes (Get-ChildItem desktop\src\main\java -Recurse -Filter *.java).FullName
```

### 4.3 运行

```powershell
java -Dfile.encoding=UTF-8 -Dsun.java2d.uiScale=1.0 -Dxk.config.dir="YOUR_DATA_DIR" `
     -cp "desktop\lib\*;XKRemote.jar" com.xk.remote.Main
```

- 首次启动：同意协议 → 注册/登录 → 设备自动获得 `id/secret/pairCode` → 控制端输入配对码连接。
- 自测：`Main --selftest`（构建脚本 `-RunSelfTest` 自动跑）；`Main --ui-smoke <目录>`（需要可用的本地/模拟配置目录，自动点击与断言后退出）。
- 服务安装：安装器（`build_installer.ps1` 产物）以管理员安装；手动调试可用 `YanYuRemoteSvc.exe`/`SecurePipeTest.exe`（见 `svc/build_svc.ps1` 输出目录）。

## 5. 配置占位符与开源前注意

- 必须替换的部署占位：`Config.signalUrl`、`Config.apiBase`/`DEFAULT_API_BASE`、`Config.TURN_HOST`/`TURN_USER`/`TURN_PASS`（默认 TURN 凭据）、`Config.tunnelSshKey` 的默认本机路径、`Config.tunnelSshHost` 相关默认。构建脚本中的 JDK 路径（`YOUR_JDK_PATH\bin`）、默认数据目录 `YOUR_DATA_DIR`、安装器中的服务名/管道名（`YanYuRemoteSvc`、`\\.\pipe\yanyu_secure_ipc`）也按部署修改。
- 品牌资源：`desktop/src/main/resources/brand/*`（logo/字体/授权说明）与 `agreement/AGREEMENT.txt`。
- 本仓库仅含 Windows 端源码：不含 `desktop/lib/*.jar`、`webrtc-java` 原生库、预编译 exe、`jre17`、`dist` 产物；不含 Android 客户端、信令/账号服务端与更新服务。
- 安全桌面（锁屏/UAC）依赖 `YanYuRemoteSvc`（LocalSystem）与 `yy_secure_helper.exe`；未安装服务时锁屏/UAC 下会被判定不可采集并回 `no_screen`。
- 视频编码依赖 WGC + D3D11 VideoProcessor + Media Foundation H.264 硬件编码 MFT；无硬件 MFT 或旧显卡会回退到 DXGI/GDI/Robot 采集与软件编码，帧率/画质受限。
- `desktop/src/test/java` 下两条自测依赖外部测试依赖，未随本副本附带；`UiSmoke`/`SelfTest` 位于主源码包内。