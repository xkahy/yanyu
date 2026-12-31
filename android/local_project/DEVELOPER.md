# 依宇远程 Android 控制端 · 开发文档

> **基于 WebRTC 深度定制**：视频入口（自研采集 + 硬件 H.264/MF MFT 编码，经 RTCEncodedVideoFrameInjector 注入）、控制面（自建信令与配对、DataChannel 应用协议）、网络面（自建 STUN/TURN、反向隧道与反代）、画质控制（档位/自适应/保活/PLI→IDR）、系统能力（Windows 服务与安全桌面、SendInput 注入、RDP 保活）均为深度定制，WebRTC 作为标准传输底座。

本仓库是「依宇远程」的 Android 控制端（Flutter），用于连接并远程控制 Windows 主机。视频与数据通过 WebRTC 传输，信令与账号服务由自建后端提供（后端与主机端不在本仓库内）。本文档只介绍**功能**与**接口（API / 协议）**，不涉及内部实现细节。

---

## 1. 功能列表

- **账号与登录**：注册、登录、Token 校验（`/auth/me`）、修改密码、退出登录；Token 持久化在本地，401 时自动清除会话。
- **设备与配对**：设备列表展示在线/离线状态；通过设备 ID / 配对码发起连接；记录最近连接的设备与传输方式。
- **WebRTC 远程画面**：点对点音视频连接（STUN/TURN），显示主机画面（contain 等比、支持双指缩放/平移），实时显示连接状态、传输路由（局域网 / 直连 / TURN 转发）、延迟、帧率、码率、丢包等统计。
- **触控与键鼠映射**：单指点击/拖动=左键、长按=右键、双指缩放/平移、滚轮；虚拟键盘/文本输入、功能键与组合键；远端鼠标指针叠加显示。
- **游戏模式**：会话内可切换游戏模式，提供虚拟摇杆与可自定义按键（位置、大小、键值）；支持多套布局预设、布局编辑与持久化。
- **区域选区**：可框选主机屏幕的局部区域进行查看与操作，可一键回全屏。
- **窗口选择**：可让主机列出当前窗口并选择指定窗口画面进行查看/操作。
- **文件浏览与传输**：浏览主机文件目录、上传/下载/分享文件；文件进度展示；文本/文档/图片预览；视频/音频支持本机流式播放或调用系统应用打开。
- **画质档位与自动画质**：可选分辨率/帧率档位（720P30/1080P30/1080P60/720P120/1080P120/1440P60/1440P120/4K120，最终受主机能力与路由限制）；支持自动推荐档位、主机回报实际档位、能力/路由变化时自动回退。
- **保活与锁屏降级**：会话可保持前台保活（切后台不断连）；主机进入安全桌面/保活模式时，控制端显示主机下发的真实画面统计，并限制高档位；支持保存保活账号。
- **应用更新**：检查最新版本（含版本号、大小、更新说明、校验信息）、下载并调用系统安装。
- **播放器（本地/远程媒体）**：独立的媒体播放界面，支持进度、音量、倍速/旋转等常用操作，并内置两项画质增强：
  - **超分**：Lanczos-2 + CAS 锐化，分「关 / 标准 / 强」三档，可在播放中实时切换。
  - **插帧（RIFE v4.6）**：基于 ncnn 的帧间插值（2× 输出），支持 Vulkan 优先、失败回退 CPU；因整帧推理较慢，界面会显示推理耗时，过慢或失败时自动回退直出；与超分互斥（开插帧自动关超分，开超分自动关插帧）。
- **主题与界面**：浅色紫蓝主题、首页/设备/我的三 Tab、设置页（视频/画质/游戏/更新/关于等）、版本与用户协议。
- **其他**：日志与崩溃记录、参数诊断上报、Edge-to-Edge 全屏适配。

---

## 2. 接口清单

### 2.1 后端 HTTP API

基址默认 `https://remote.example.com`（`AppState` 可配置）；登录后请求带 `Authorization: Bearer <token>`。

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/auth/login` | 登录，返回 Token 与用户信息 |
| POST | `/api/v1/auth/register` | 注册 |
| GET | `/api/v1/auth/me` | 校验本地 Token（401 清会话） |
| POST | `/api/v1/auth/change-password` | 修改密码（`oldPassword`,`newPassword`） |
| POST | `/api/v1/auth/logout` | 退出登录 |
| GET | `/api/v1/devices` | 设备列表（字段 `online` 表示在线状态） |
| GET | `/api/v1/update/latest?platform=android&version=<当前版本>` | 检查更新（返回最新版本信息、下载地址、大小、哈希、更新说明等） |
| POST | `/signal/keepalive/start` | 开始保活会话（`owner` 等） |
| POST | `/signal/keepalive/stop` | 结束保活会话（`owner`） |
| GET | `/signal/keepalive/status?owner=<id>` | 查询保活状态 |
| POST | `/signal/diag` | 客户端诊断日志上报（`{src,id,msg}`） |

### 2.2 信令 WebSocket

- 地址：`wss://<signalBase>/signal/ws`（默认与 API 同域）。
- 传输：WebSocket 文本帧（JSON）；连接层每 15s 发 WebSocket ping 帧并处理重连。

| 方向 | 消息 | 说明 |
|---|---|---|
| 客户端 → 服务端 | 注册/身份 | 携带设备标识建立信令会话 |
| 客户端 ↔ 服务端 ↔ 主机 | 配对/呼叫 | 通过设备 ID / 配对码寻址对端并建立会话 |
| 客户端 ↔ 主机（经信令转发） | SDP offer / answer | 交换会话描述 |
| 客户端 ↔ 主机（经信令转发） | ICE candidate | 交换候选（trickle ICE） |
| 双向 | 心跳/保活 | 链路存活检测 |

> 信令具体消息字段由后端与主机端定义，本仓库仅按现有客户端实现收发；对接自有信令服务时请按其协议字段调整客户端收发处。

### 2.3 DataChannel 消息（`t` 类型）

应用层数据走 WebRTC DataChannel，文本帧为 JSON，以字段 `t` 区分类型：

| t | 方向 | 主要字段 | 说明 |
|---|---|---|---|
| `quality` | 手机 → 主机 | `fps`, `width`, `height` | 请求/切换画质档位 |
| `quality_state` | 主机 → 手机 | `width/height/fps`（实际生效）、`screenW/screenH/maxW/maxH/maxFps`（主机能力） | 回报画质与能力，用于自动回退/推荐 |
| `ping` / `pong` | 双向 | `ts` | 链路 RTT 测量与保活 |
| `input` | 手机 → 主机 | 归一化坐标 `x`,`y` 等 | 鼠标/触摸移动 |
| `down` / `up` | 手机 → 主机 | `b`（按键号） | 鼠标/触摸按键按下/抬起 |
| `wheel` | 手机 → 主机 | `d`（滚动量） | 滚轮 |
| `text` | 手机 → 主机 | `s` | 文本输入 |
| `key` | 手机 → 主机 | 键值/按下或抬起 | 键盘/虚拟按键事件 |
| `cursor` | 主机 → 手机 | 坐标等 | 主机侧鼠标指针位置 |
| `no_screen` | 主机 → 手机 | — | 主机无画面/锁屏提示 |
| `stats` | 主机 → 手机 | 帧率/码率/丢包等 | 主机侧真实统计（安全桌面/保活期间代替本地统计） |
| `region` | 手机 → 主机 | `x`,`y`,`w`,`h` / 全屏标志 | 设置或取消区域选区 |
| `region_state` | 主机 → 手机 | `active` 等 | 区域状态回报 |
| `win_list` | 主机 → 手机 | 窗口列表 | 供窗口选择面板展示 |
| `win_state` | 主机 → 手机 | 当前窗口状态 | 窗口切换结果 |

> 文件传输、剪贴板、音频等能力由对应页面/模块按其协议收发；新增消息类型时在消息发送与分发处同步注册即可。

### 2.4 本地持久化（SharedPreferences `FlutterSharedPreferences`）

Dart 侧键不带前缀；Kotlin 侧键带 `flutter.` 前缀。

| 键 | 类型 | 说明 |
|---|---|---|
| `yy_player_upscale_level` | int | 播放器超分档位：0 关 / 1 标准 / 2 强 |
| `yy_player_interp` | bool | 播放器插帧开关 |
| `yy_interp_vulkan_crash` | bool | 插帧 Vulkan 崩溃标记（用于下次自动回退 CPU） |
| `yy_game_mode` | bool | 游戏模式开关 |
| `yy_game_buttons` / `yy_game_wasd_size` / `yy_game_wasd_pos` / `yy_game_presets` / `yy_game_preset_current` | json / double / string | 虚拟按键与布局预设 |
| `yy_preload_wifi_only` | bool | 仅 Wi-Fi 预加载视频 |
| 登录/连接类键（`xk_peer`、`xk_code`、`xk_keep_user`、`xk_keep_pass`、Token、服务器地址等） | string | 由 `AppState` 读写 |

---

## 3. 配置项与开源前占位替换

| 配置 | 位置 | 默认值 / 说明 |
|---|---|---|
| API / 信令基址 | `lib/app_state.dart`、`lib/main.dart` | 默认 `https://remote.example.com`（另有 `_kFallbackSignalBase` 作为信令/诊断回退）——**请替换为你自己的服务地址** |
| TURN / STUN | `lib/main.dart` | `_kTurnHost`（默认 `203.0.113.10`）、`_kTurnUser`、`_kTurnPass`——**开源前必须替换或清空** |
| 应用版本 | `lib/app_theme.dart` `kAppVersion` | 与 `pubspec.yaml` 的 `version` 保持一致；更新检查与关于页显示用 |
| 包名 / 标识 | `android/app/build.gradle.kts`、`AndroidManifest.xml`、`pubspec.yaml` | 当前为 `com.yanyu.remote` / `xkremote_android` / 日志标签 `YanYuRemote`，可按需更名 |
| RIFE 模型 | `android/app/src/main/assets/rife-v4.6/` | 随包打包，运行时使用 |

---

## 4. 构建与运行

环境：Flutter 3.50+（Dart 3.14+）、Android SDK、NDK 28.x、CMake 3.22.1、JDK 17。仅构建 `arm64-v8a`。

```bash
# 1) 获取依赖
flutter pub get

# 2) 调试运行（连接 Android 设备）
flutter run

# 3) 构建发布 APK
flutter build apk --release
# 产物：build/app/outputs/flutter-apk/app-release.apk

# 4) 安装到设备
adb install -r build/app/outputs/flutter-apk/app-release.apk
```

说明：
- 原生插帧库由 `android/app/src/main/cpp/CMakeLists.txt` 随 Gradle 自动编译，无需单独构建。
- 本项目需搭配自建后端（账号/设备/更新/保活/信令）与主机端使用；仅安装 APK 无法完成远程连接。
- 发布前请完成上一节的占位替换（服务器地址、TURN 凭据等）。
