# wgc_mft_capture.exe — 零拷贝硬件编码 helper 接口文档

`WgcMftCapture.cs`（csc + WinMD 编译，和 `WgcCapture.cs` 同一套 WinRT 投影引用）实现：

```
WGC(主显示器 BGRA 纹理) → 自有 BGRA 纹理(GPU CopyResource)
  → ID3D11VideoDevice/ID3D11VideoContext VideoProcessor（BGRA → NV12，GPU 缩放）
  → 双缓冲 NV12 纹理 (D3D11_BIND_RENDER_TARGET)
  → IMFMediaType(NV12 输入 / MFVideoFormat_H264 输出) + IMFDXGIDeviceManager
  → MFCreateDXGISurfaceBuffer(IID_ID3D11Texture2D, nv12Tex) → MFCreateSample → IMFTransform::ProcessInput
  → ProcessOutput 输出 H.264 Annex-B access unit
```

全程不经过 CPU 回读：CPU 只接触 MFT 输出的已压缩字节（写文件或拷进共享内存槽）。本机实测选中的是
`NVIDIA H.264 Encoder MFT`（MFTEnumEx：HARDWARE + SORTANDFILTER，按 `MFT_FRIENDLY_NAME_Attribute`
优先匹配 NVIDIA，其次 Intel）。

## 1. 命令行

```
wgc_mft_capture.exe [--name <shm>] [--out <file.h264>] [--seconds <n>]
                    [--fps 60] [--width 1280] [--height 720] [--bitrate 6000000]
                    [--slots 8] [--slot-size 2097152] [--gop <frames>] [--rc 0]
                    [--adapter auto|nvidia|intel|<idx>] [--mft <friendly-name 子串>]
                    [--parent-pid <pid>] [--max-frames <n>] [--debug]
```

| 参数 | 说明 |
|---|---|
| `--name` | 共享内存环名称（如 `Local\XKRemoteZero_<pid>_<hex>`）；不给则只写文件/仅统计 |
| `--out` | 原始 Annex-B 输出文件（独立验证用） |
| `--seconds` | 运行秒数（从 READY 之后起算）；0 表示一直跑（需配 `--parent-pid` 或 `--max-frames`） |
| `--fps` | 目标帧率（1..240）；helper 按此节拍把帧送进编码器，静态桌面时重复最后一帧纹理 |
| `--width/--height` | 输出尺寸（必须是偶数，helper 会向下取偶）；0/缺省 = 显示器原生尺寸 |
| `--bitrate` | CBR 平均码率 bps（同时写入 `MF_MT_AVG_BITRATE` 与 `CODECAPI_AVEncCommonMeanBitRate/MaxBitRate`） |
| `--slots` | 环槽数（默认 8） |
| `--slot-size` | 单槽 payload 容量字节（默认 2 MiB，按 64 对齐） |
| `--gop` | 强制 IDR 间隔帧数（缺省 2×fps；通过 `CODECAPI_AVEncVideoForceKeyFrame=1` 施加） |
| `--rc` | `CODECAPI_AVEncCommonRateControlMode`：0=CBR（默认），1=PeakConstrainedVBR，2=UnconstrainedVBR |
| `--adapter` | 默认 `auto`：优先 NVIDIA，其次 Intel，再次第一块适配器；WGC/VP/MFT 共用同一块适配器的 D3D11 设备 |
| `--mft` | 指定 MFT FriendlyName 子串（如 `NVIDIA`、`Intel`） |
| `--parent-pid` | 父进程退出后 helper 自行退出（Java 传自己的 pid） |
| `--max-frames` | 编码输出 N 个 AU 后停止（drain 后退出） |

stdout（UTF-8）关键行：

```
MFT selected "NVIDIA H.264 Encoder MFT" ptr=0x...
...
READY <mapName|-> <width> <height> <slotCount> <slotPayload>
STATS fps_in=.. fps_out=.. in=.. out=.. key=.. repeat=.. skip=.. vp_ms=.. in_ms=.. out_ms=.. bytes=.. bitrate=..
DONE mft="..." inputs=.. outputs=.. keyframes=.. repeats=.. skipped=.. bytes=.. seconds=.. avg_fps_out=.. avg_vp_ms=.. avg_in_ms=.. avg_out_ms=.. in_errors=.. out_errors=..
```

Java 侧（`ZeroMftSource.java`）只解析/转记 `READY`、`MFT selected`、`WARN`、`ERROR`、`CTRL`、`DONE` 等行，不依赖其格式做控制。

## 2. 共享内存环格式（v1，新格式，与 WGC 的 I420 `XKDX` 环无关）

- 事件名：`<name>_evt`（auto-reset，写入新 AU 后 SetEvent；可选使用，Java 侧用 1 ms 轮询 seq 也足够）。
- 控制块 256 字节，随后是 `slotCount` 个槽，槽间距 `slotStride = 32 + slotPayload`。
- 总大小：`256 + slotCount * (32 + slotPayload)`（默认 256 + 8×2097184 = 16,777,728 字节）。
- 多字节整数均为小端。

### 2.1 控制块（偏移 0..255）

| 偏移 | 类型 | 方向 | 含义 |
|---|---|---|---|
| 0 | u32 | helper | Magic `0x31414B58`（字节 "XKA1"）。**最后写入**：Java 等到 magic 正确再读其它字段 |
| 4 | u32 | helper | 版本 = 1 |
| 8 | u32 | helper | 编码宽（偶数） |
| 12 | u32 | helper | 编码高（偶数） |
| 16 | u32 | helper | fps |
| 20 | u32 | helper | slotCount |
| 24 | i64 | helper | seq：每发布一个 AU +1（单调） |
| 32 | i32 | helper | latestSlot：最近一次发布的槽号（-1 = 还没有） |
| 36 | i32 | helper | auCount：累计发布 AU 数 |
| 40 | i32 | **Java→helper** | 目标码率 bps（helper 每帧检查，变化时写 `AVEncCommonMeanBitRate/MaxBitRate`） |
| 44 | i32 | **Java→helper** | forceIDR：Java 写 1 请求下一帧 IDR；helper 读到后清零并发 `AVEncVideoForceKeyFrame=1` |
| 48 | i64 | helper | 累计 AU 字节数 |
| 56 | u32 | helper | codec：1 = H.264 |
| 60 | u32 | helper | flags：bit0 helper alive（helper 退出清理置 0）、bit1 最近一个 AU 是关键帧、bit2 已有过关键帧、bit3 最近关键帧含 SPS/PPS |
| 64 | i64 | helper | 最近关键帧 ptsMs |
| 72 | i32 | helper | 最近关键帧 seq（低 31 位） |
| 76 | u32 | helper | slotPayload（payload 容量） |
| 80 | i32 | helper | helper pid |
| 84..255 | — | — | 保留 0 |

### 2.2 槽（i = 0..slotCount-1）

槽起始：`slotBase = 256 + i * (32 + slotPayload)`；槽内偏移：

| 槽内偏移 | 类型 | 含义 |
|---|---|---|
| 0 | u32 | len：payload 字节数（≤ slotPayload） |
| 4 | u32 | flags：bit0 = 关键帧（IDR/CleanPoint），bit1 = 含 SPS/PPS，bit2 = 含 IDR NAL(type 5) |
| 8 | u32 | width |
| 12 | u32 | height |
| 16 | i64 | ptsMs：输出样本的 MF sample time / 10000（从 0 起） |
| 24 | i64 | seq：与控制块 seq 相同的序号 |
| 32 | bytes | payload：H.264 Annex-B access unit（`00 00 00 01` / `00 00 01` 起始码；可含 AUD、SEI、SPS/PPS、slice） |

### 2.3 发布顺序（单写者 helper）

1. 写 payload（`WriteArray`）到槽内偏移 32；
2. 写槽头 len/flags/w/h/ptsMs；
3. 写槽头 seq；
4. `MemoryBarrier` → 写 `latestSlot` → 写 `seq` → 写 `auCount`/`bytesTotal`/关键帧字段（flags 在关键帧时一并更新）；
5. `SetEvent(<name>_evt)`。

槽采用轮转（`nextSlot = (nextSlot+1) % slotCount`），不检查读者是否读完；读者落后超过 `slotCount` 个 AU 时会跳过被覆盖的槽（Java 读者以 `seq` 是否连续判断丢失，并直接追最新 `seq`）。

### 2.4 读者算法（Java `ZeroMftSource` 实现）

```
等 magic == 0x31414B58（helper 启动时最后写 magic）
slots = u32@20; payloadCap = u32@76
写 bitrate = 目标码率 → i32@40
lastSeq = i64@24
循环:
  seq = i64@24; if seq == lastSeq: sleep(1ms); continue
  slot = i32@32
  len = u32@slotBase+0; flags = u32@+4; aw = u32@+8; ah = u32@+12; ptsMs = i64@+16; sseq = i64@+24
  if len<=0 || len>payloadCap || sseq != seq: lastSeq = seq; continue   // 正好被写者覆盖/撕裂，丢这一个
  au = copy bytes[slotBase+32, len)
  lastSeq = seq
  if injector == null: continue                  // attach 之前不注入
  if !synced: if !(flags&1) continue; synced = true   // attach 后从第一个关键帧开始注入
  injector.injectFrame(ByteBuffer.wrap(au), (auIndex*90000L/fps)&0xFFFFFFFFL, key, aw, ah, System.currentTimeMillis())
  auIndex++
```

- `attachInjector()` 时写 `forceIDR=1`，helper 下一帧强制 IDR（IDR AU 已由 helper 前置 SPS/PPS，若样本里没有 SPS 则用缓存的 sequence header 补齐），保证注入器从关键帧开始。
- WebRTC observer：
  - `onKeyFrameRequest()` → `requestKeyFrame()` → `i32@44 = 1`
  - `onBitrateChange(allocated, available)` → `setBitrate(allocated)` → `i32@40 = allocated`
- 没有用 `_evt` 事件，轮询 seq 间隔 1 ms；60/120 fps 下增加 ≤1 ms 延迟。
- 槽 payload 2 MiB：720p/1080p 的 IDR（≤12 Mbps）实测最大约 190 KB；超过 2 MiB 的 AU 会被 helper 丢弃并在 stdout 打 `WARN au_too_large ... -> dropped from ring`（文件模式不受影响）。

## 3. 生命周期与退出

- helper 启动参数含 `--parent-pid <java pid>`：每轮循环检查父进程是否存在，不在则 `PARENT_GONE` 后退出（drain 后正常退出）。
- `ZeroMftSource.close()`：`proc.destroy()`（800 ms 后 `destroyForcibly()`），然后 Unmap/CloseHandle。
- helper 清理时把控制块 `flags`（偏移 60）写成 0（alive 位清零），但不清 magic；Java 用 `proc.isAlive()` 判断 helper 存活，读到 `flags&1==0` 或 `1s` 没有新 seq 时可判定异常。
- 只允许同时运行一个 helper（单实例；不要并发多个 WGC/编码进程）。

## 4. 关键实现点 / 踩坑记录

- **IMFDXGIDeviceManager 的 vtable 顺序不是头文件里“看起来”的顺序**：`CloseDeviceHandle(3) GetVideoService(4) LockDevice(5) OpenDeviceHandle(6) ResetDevice(7) TestDevice(8) UnlockDevice(9)`。按常见记忆用 slot 3 调 `ResetDevice` 会把 `CloseDeviceHandle` 当 `ResetDevice` 调，返回 `0x80070006 (E_HANDLE)`；slot 7 才是 `ResetDevice`。`ResetDevice` 的 `pUnkDevice` 传 `ID3D11Device*`（manager 内部 QI 成 IDXGIDevice）。
- **硬件 MFT 是异步 MFT**：`IMFAttributes::SetUINT32(MF_TRANSFORM_ASYNC_UNLOCK, 1)` 解锁；QI `IMFMediaEventGenerator`（IID `2cd0bd52-bcd5-4b89-b62c-eadc0c031e7d`）；`METransformNeedInput=601`、`METransformHaveOutput=602`、`METransformDrainComplete=603`。`ProcessInput` 返回 `0xC00D36B5 (MF_E_NOTACCEPTING)` 时先 Pump 事件并 `ProcessOutput`，再重试。早期用“每帧 ProcessInput+盲轮询 ProcessOutput 直到 NEED_MORE_INPUT”在 NVIDIA MFT 上每帧产生一次 `0x8000FFFF (E_UNEXPECTED)`（无功能影响但刷屏且拖慢节拍），改为事件驱动后为 0 次。
- 类型协商：第一次 `GetInputAvailableType` 返回 `0xC00D6D60 (MF_E_TRANSFORM_TYPE_NOT_SET)` → 先 `SetOutputType(profile=100 High)` 成功 → 再枚举到 NV12 输入类型并 `SetInputType` 成功；`SetOutputType` 依次尝试 profile 100/77/66/保持原样。
- NV12 纹理用 `MFCreateDXGISurfaceBuffer(IID_ID3D11Texture2D, tex, 0, FALSE, …)` → `IMFSample::AddBuffer` → `SetSampleTime/SetSampleDuration` 直接进 `ProcessInput`。
- 码率/低延迟参数（`AVEncCommonMeanBitRate`、`AVEncCommonRateControlMode`、`AVEncCommonMaxBitRate`、`AVEncH264CABACEnable`、`AVLowLatencyMode`、`AVEncMPVGOPSize`）在 `SetOutputType` **之前**设置；`AVEncMPVDefaultBPictureCount` 在该 MFT 上返回 `0x80070057 (E_INVALIDARG)`，忽略。
- 关键帧：首帧 + 每 `gop` 帧 + 控制块请求时写 `CODECAPI_AVEncVideoForceKeyFrame=1`；关键帧 AU 若样本内没有 SPS NAL 就用 `MF_MT_MPEG_SEQUENCE_HEADER`/已缓存的 SPS+PPS 前置。
- WGC 在静态桌面会停止送帧：helper 到点后直接重复送最后一张 NV12 纹理（不重新 VP blt、不拷贝），保证编码器持续出帧（文件/环里表现为重复画面，`repeat=N`）。
- 输出节拍：每 `1/fps` 周期最多喂一帧，优先用新 WGC 帧（15% 抖动容差），避免“WGC 帧 + 静态重复”叠加导致 70fps 超速。
- WGC 跑在编码器同一块适配器上（默认 NVIDIA），延迟最低；`--adapter intel` 可用于对比（此时 NVIDIA MFT 不接受 Intel 设备上的纹理，请配 `--mft Intel` 或让 MFT 选择逻辑匹配）。

## 控制块扩展：局部区域（region，1.5.21 起）

偏移（控制块仍是 256B，全部小端 i32；写入方=Java，helper 读；ack 由 helper 写回）：

| 偏移 | 字段 | 说明 |
|---|---|---|
| 112 | regionX | 源矩形左上角 x（相对 captured 帧左上角，单位像素） |
| 116 | regionY | 源矩形左上角 y |
| 120 | regionW | 源矩形宽（0 = 全屏模式；≤0 或覆盖整屏都按全屏处理） |
| 124 | regionH | 源矩形高 |
| 128 | regionGen | 请求代号（Java 每次 setRegion 自增；先写 x/y/w/h，最后写 gen） |
| 132 | regionAck | helper 生效后写回 = regionGen（Java 可用它等生效） |

语义：
- `region` = 在全屏 captured 画面（helper 的 srcW×srcH = 主显示器分辨率）里**只编码该源矩形**：VP 的 stream source rect = (x, y, x+w, y+h) → NV12 输出尺寸 **= regionW×regionH（1:1 裁剪，不缩放）**；MFT/ring 槽头 w/h = 区域尺寸；Java 注入的 RTP 宽高用槽头 w/h（即区域尺寸）。
- 全屏模式：regionW==0（或 setRegion(0,0,0,0)、或给整屏 0,0,srcW,srcH）→ 与旧行为相同：源整屏 → 输出 = geometry 的 w×h（可缩放）。
- 归一化（helper 内）：x/y/w/h 偶数对齐；x、y 夹到 [0, src-2]；w=min(w, srcW-x)、h 同理；w/h<2 → 全屏。
- 生效方式：region 变化 → 丢弃切换前的 WGC 旧帧 → 重建 VP 输出纹理 + 硬件 MFT（同一 D3D11 设备，不重启进程，实测 126–192ms，ack 往返约 190–250ms）→ 首帧强制 IDR；日志 `CTRL region x,y,w,h -> out WxH gen=G` / `CTRL region applied ... in Xms`。
- 与 geometry（fps + 分辨率档位，偏移 88..104）的关系：**fps 永远取 geometry**；region 模式下输出尺寸以 region 为准（geometry 的 w/h 仅作为"全屏时的输出尺寸"保存）。geometry 请求到达时：若 region 仍能放进请求的 w×h（regionW≤reqW && regionH≤reqH）→ region 保持（输出仍是 region 尺寸，fps 按请求更新）；否则 region 被清零回全屏（日志 `CTRL region cleared by geometry ...`），输出 = geometry 请求的 w×h。全屏模式下 setGeometry 的档位限制表现与旧版一致。
- 无 region 请求时行为与 1.5.20 及以前完全一致（默认全屏、缩放）。

### Java 接口（ZeroMftSource，供 HostEngine 调用）

```java
// 只编码源矩形 (x,y,w,h)（主显示器像素坐标）；w/h<=0 或整屏 = 全屏模式（清除 region）。
// 返回 true=已写入环（false=环尚未映射，将由 readLoop 在 ring ready 时补写）。
boolean setRegion(int x, int y, int w, int h);
// 典型用法（用 captured 源尺寸）：zeroSource.setRegion(rx, ry, rw, rh); 清除：zeroSource.setRegion(0, 0, 0, 0);
int regionX(); int regionY(); int regionW(); int regionH(); String regionText();   // "full" / "x,y,w x h"
```
- `setRegion` 的 gen 自增写 @128 并记录日志 `[zero] region requested ... gen=G`；轮询/不轮询 ack 都可（helper 侧生效后写 @132）。
- `setGeometry(w,h,fps)` 不变（给 fps / 全屏档位用）；两者独立：HostEngine 后续可以先 setGeometry(fps, 全屏档位) 再 setRegion(...)（推荐顺序：先 geometry 后 region），或 region 持续存在时只改 fps（setGeometry 的 w/h 传 region 能放下的值即可保持 region）。
- 当前版本的 Java 侧没有暴露 ack 查询方法（只记录），如 HostEngine 需要确认生效可读 132 与 128 相等（可用 reflection/新增 API，后续按需加）。

### helper 测试钩子（仅本地验证）

`--region-seq "ms:x,y,w,h;ms:x,y,w,h;..."`：启动后按毫秒偏移依次 ApplyRegion（不需要 Java/环）。

实测（1920x1080 屏，helper-only，1080p60）：
- region (0,0,1280,720) → ffprobe 1280x720，SSIM 0.9955（对全屏同矩形裁剪）；(960,540,640,360) → ffprobe 640x360，SSIM 0.9971；错位裁剪 SSIM 0.52–0.57（确认非黑/不错位）。
- 切换 full→(0,0,1280,720)→(960,540,640,360)→full：生效 191.7/191.2/160.9ms，ffmpeg 解码 0 错误，帧数正常。
## 1.6.2 扩展：内容驱动的调度反馈字段（控制块 136..147，只读由 helper 写）

Geometry 的 fps（@96）自 1.6.2 起语义 = **允许的最高 fps（cap）**；helper 内部按内容实际帧率自适应输出（effFps = clamp(round(内容fps), 12 保活, cap)）：

| 偏移 | 类型 | 方向 | 含义 |
|---|---|---|---|
| 136 | i32 | helper | effFps：当前实际输出/编码 fps（1..240；静止保活 12，内容 30/60/120/144 跟随内容估计） |
| 140 | i32 | helper | contentFps × 10：滚动 0.8 s 新帧到达率估计（0..2400；静止≈0..<80） |
| 144 | i32 | helper | changePermille：最近两帧采样像素变化比例 0..1000（8 行采样，用于内容码率与场景切换提示） |

helper 每 150 ms 评估一次并写入（附 MemoryBarrier）；Java ZeroMftSource 每 100 ms 轮询，派生：内容活跃 = contentFps×10 ≥ 80；零拷贝码率目标 = 内容/帧率公式（静止 1–2M；活动 1080p 基准 100 kbit/帧 × 分辨率/fps 档/变化系数 × effFps，受 HostEngine 上限约束，100+ fps 上限 30M）；WebRTC setBitrate(min) 只在活动时抬高（静止 1M）。大变化（changePermille≥300）或静止后恢复（≥250ms 无新帧）时 helper 对该帧强制 IDR（streamSpsSent=false，该 IDR 带 SPS/PPS）。其余控制块字段不变。