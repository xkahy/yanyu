# 1.7.21 安全桌面服务栈协议（YanYuRemoteSvc / yy_secure_helper / SecureDesktopBridge）

## 命名管道 `\\.\pipe\yanyu_secure_ipc`
服务端：`YanYuRemoteSvc.exe`（LocalSystem），ACL 允许 SYSTEM/Administrators 完全控制、Authenticated Users 读写。
长度前缀字节流（Little-Endian）：

### 主程序 -> 服务
`[u32 len][UTF-8 JSON]`（len ≤ 1MB）
- `{"t":"hello"}` — 连接后立即发送；服务回当前 state JSON
- `{"t":"input","ev":{...}}` — ev 与控制器经 DataChannel 发来的输入 JSON 同构：
  `{"t":"move","x":0..1,"y":0..1}` / `{"t":"down","b":1|2|3}` / `{"t":"up","b":..}` / `{"t":"wheel","d":int}` /
  `{"t":"key","vk":int,"down":bool,"mods":int}` / `{"t":"text","s":"..."}`；服务原样转发给助手 stdin（`ev` 序列化为 JSON）
- `{"t":"keyframe"}` — 请求助手强制下一个 IDR（带 SPS/PPS）

### 服务 -> 主程序
`[u8 kind][u32 len][payload]`
- kind=0：UTF-8 JSON
  - `{"t":"state","secure":true|false,"w":1280,"h":720,"helper":true|false,"desktop":"Winlogon|Default|...","session":N}`（连接/状态变化时广播）
  - `{"t":"bye"}`
- kind=1：AU 帧，payload 为助手 stdout 帧格式（**原样**）：
  `[ptsMs u64 LE][key u8][w u16 LE][h u16 LE][len u32 LE][au bytes]`（H.264 Annex-B；key=1 时带 SPS(7)+PPS(8)+IDR）

## 服务 <-> 助手（yy_secure_helper.exe）
- 启动：服务以 SYSTEM 令牌 `DuplicateTokenEx` + `SetTokenInformation(TokenSessionId = WTSGetActiveConsoleSessionId())` +
  `CreateProcessAsUserW(lpDesktop="Winlogon", CREATE_NO_WINDOW|CREATE_UNICODE_ENVIRONMENT)`，stdin/stdout 为继承管道。
- 助手 stdout：AU 帧 `[ptsMs u64 LE][key u8][w u16 LE][h u16 LE][len u32 LE][au bytes]`（与 kind=1 payload 相同）。
- 助手 stdin：`[u32 len][UTF-8 JSON]` — 直接是输入事件 JSON（`{"t":"move",...}` 等）或 `{"t":"keyframe"}`。
- 助手日志：`YOUR_DATA_DIR\secure_helper.log`；服务日志：`YOUR_DATA_DIR\svc.log`。
- 助手抓屏：GDI `BitBlt(GetDC(NULL))` → `StretchBlt`(HALFTONE) ≤1280×720 → BGRA→NV12 → MF 软件 H.264 MFT（"Microsoft H264 Video Encoder MFT"）→ Annex-B，8 fps，1.5 Mbps；GOP=16 帧（≈2s）+ 强制关键帧。

## 主程序集成（HostEngine + SecureDesktopBridge）
- 启动即连接管道（2s 重连）；日志 `[secure] ...`。
- 服务 state secure=true 且 helper 运行时进入 secure 模式：
  - 停掉 WGC zeroMftSource 助手（避免在 Winlogon 上注入第二路 H.264）；
  - 服务 AU → `s.videoInjector.injectFrame(ByteBuffer.wrap(au), rtpTs, key, w, h, now)`（与正常注入路径同接口）；
  - 控制器输入 JSON 在 secure 模式改走管道 `{"t":"input","ev":..}`（助手在 Winlogon 桌面 SendInput），否则仍走本会话 InputInjector。
- 安全桌面下收到配对：不因 `CaptureAvailability.unavailableReason()` 拒绝，直接接受并建立会话（捕获验证/无画面丢弃逻辑在 secure 模式跳过）。
- 解锁（secure=false）：停发 secure AU；`startZeroSource` 重建 WGC 助手并请求关键帧。
- 服务未安装/管道不存在：保持原行为；`no_screen` 拒绝时附加 `"msg":"电脑处于锁屏/UAC，需安装系统服务才能远程"`（旧手机忽略该字段）。
