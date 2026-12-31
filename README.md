# 妍宇远程（YanYu Remote）— WebRTC 版源码

一套远程桌面软件：Windows 被控端/控制端 + Android 控制端，基于标准 WebRTC 传输视频、音频和数据通道；包含配套服务端（Go 后端、Node 信令、管理后台、官网、TURN、访问网关）。

## 界面预览

**Windows 端**

| 远程会话 | 设备管理 |
|---|---|
| ![Windows 远程会话](docs/images/desktop-session.png) | ![Windows 设备管理](docs/images/desktop-devices.png) |

| 文件传输 | 设置 |
|---|---|
| ![Windows 文件传输](docs/images/desktop-files.png) | ![Windows 设置](docs/images/desktop-settings.png) |

| 安装程序 | 更新提示 |
|---|---|
| ![Windows 安装程序](docs/images/desktop-installer.png) | ![Windows 更新提示](docs/images/desktop-update-ready.png) |

**Android 端**

| 远程会话 | 设备列表 |
|---|---|
| ![Android 远程会话](docs/images/mobile-session.png) | ![Android 设备列表](docs/images/mobile-devices.png) |

| 文件浏览 | 播放器 |
|---|---|
| ![Android 文件浏览](docs/images/mobile-files.png) | ![Android 播放器](docs/images/mobile-player.png) |

| 播放器画质入口 | 画质与插帧设置 |
|---|---|
| ![播放器画质入口](docs/images/player-quality-01.png) | ![画质与插帧设置](docs/images/player-quality-02.png) |

**官网**

![官网](docs/images/website-home.png)

## 目录

```
windows/           Windows 端（Java 主程序 + C# WGC 采集/硬件编码 helper + C# 系统服务与安全桌面辅助）
android/local_project/   Android 控制端（Flutter + 原生播放器/解码器/GL 渲染）
server/            服务端：Go 后端 yanyud、Node 信令 xk-signal、用户后台 admin-web、超管后台 superadmin-web、
                   官网 site、IP 白名单网关 xk-gateway、coturn 配置示例（turn/）
```

各部分的详细说明见：

- `server/DEVELOPER.md`（服务端组件、接口、端口、配置与部署）
- `windows/README.md`
- `android/local_project/README.md`

## 功能概览

- 远程桌面画面：WebRTC（`PeerConnection` + 编码帧注入），画质档位（分辨率 / 帧率 / 码率上限）可选
- 桌面采集与编码：WGC → D3D11 VideoProcessor → NV12 → Media Foundation H.264 硬件编码（MFT）→ 共享内存
- 输入：键鼠注入（普通桌面 / 安全桌面）、触控手势映射、游戏模式虚拟按键
- 音频回环、文件传输、窗口列表/切换、端口映射、自动更新
- 锁屏 / UAC 安全桌面：SYSTEM 权限辅助服务采集与输入
- Android 播放器：本地/远程媒体播放，支持画面锐化增强（Lanczos-2 + CAS）与 RIFE 插帧（ncnn Vulkan/CPU）
- 服务端：账号与设备绑定、IP 白名单、端口映射与反向代理（HTTP/WebSocket）、信令（xk-signal）、RDP 保活、STUN/TURN（coturn）、安装包发布与更新检查、IP 白名单访问网关（xk-gateway）

## 构建环境

**Windows**：Windows 10/11 x64、JDK 17、.NET Framework 4.x 自带 `csc.exe`、`desktop/lib/` 下的依赖 jar（gson、JNA、webrtc-java 等）。
构建步骤见 `windows/README.md`。

**Android**：Flutter 3.x、Android SDK、NDK（CMake 3.22.1）、JDK 17。

```bash
flutter pub get
flutter build apk --release
```

**服务端**：Go 1.24+（yanyud，无第三方依赖）、Node.js（xk-signal 需 `ws`；xk-gateway 无依赖）、coturn、guacd 或 xfreerdp（RDP 保活）。部署命令见 `server/DEVELOPER.md`。

## 配置

服务端地址、信令地址、STUN / TURN 服务器与凭据在源码中配置（Android 见 `lib/app_state.dart`、`lib/main.dart`；Windows 见 `Config.java` 的 `defaultIce()` / `TURN_*` 常量）。部署自己的服务时请替换为对应的地址与账号；服务端源码中的域名/IP/账号/令牌均已替换为占位符（见 `server/DEVELOPER.md` 第 8 节）。

## 说明

- 本仓库只包含源码与构建脚本，不包含编译产物。
- 开源前请按自己的部署环境替换服务器地址与 TURN 凭据，并清理开发机路径。

## 基于 WebRTC 深度定制

本项目**基于 WebRTC 深度定制**，不是直接套用 WebRTC 默认的采集/编码/信令链路：

- **视频入口定制**：不使用 WebRTC 自带采集与编码。Windows 端自研采集（WGC → D3D11 VideoProcessor → NV12）与 Media Foundation H.264 硬件编码，编码后的帧经 RTCEncodedVideoFrameInjector 注入 WebRTC 发送管线；Android 端使用 MediaCodec 硬解并自绘显示。
- **控制面定制**：自建信令服务（WebSocket：注册/配对/offer-answer/ICE/心跳）与账号、设备、配对码体系，替代标准 WebRTC 信令；DataChannel 上运行自定义应用协议（quality/quality_state 画质协商、input 键鼠、win_*/region* 窗口与区域、`fs_*` 文件传输、stats 等）。
- **网络面定制**：自建 coturn（STUN/TURN）、局域网直连优先与自动 TURN 中继；反向 SSH 隧道端口池 + 后端 ReverseProxy（HTTP/WebSocket）+ IP 白名单网关。
- **画质控制定制**：分辨率/帧率/码率档位（含 1080P120、720P120）、自适应码率、静态画面保活、关键帧请求（PLI→强制 IDR）。
- **系统能力定制**：Windows LocalSystem 服务 + 安全桌面（锁屏/UAC）SYSTEM helper、键鼠 SendInput 注入、RDP 保活（guacd/xfreerdp）。

## 自建服务器与配置

- 服务端搭建步骤、客户端（Windows / Android）服务器地址与 TURN 在哪改、安装目录/应用名/包名/服务名在哪改：见 `自建服务器配置指南.md`（完整包在 `docs/` 下，服务端包在根目录）。
- 后端组件、环境变量、systemd/Caddy/coturn 示例、接口清单：见 `server/DEVELOPER.md`。
