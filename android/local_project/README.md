# 妍宇远程 · Android 控制端（Flutter WebRTC 远程控制客户端）

> **基于 WebRTC 深度定制**：视频入口（自研采集 + 硬件 H.264/MF MFT 编码，经 RTCEncodedVideoFrameInjector 注入）、控制面（自建信令与配对、DataChannel 应用协议）、网络面（自建 STUN/TURN、反向隧道与反代）、画质控制（档位/自适应/保活/PLI→IDR）、系统能力（Windows 服务与安全桌面、SendInput 注入、RDP 保活）均为深度定制，WebRTC 作为标准传输底座。

基于 Flutter 开发的远程桌面控制客户端：通过 WebRTC 建立点对点音视频与数据通道，连接并控制 Windows 主机（画面查看、鼠标/键盘/触控映射、文件互传、虚拟按键、画质选择等）。

## 功能概述

- 账号登录 / 设备配对（对接自建信令与设备服务）
- WebRTC 实时远程画面（`flutter_webrtc`：`RTCPeerConnection` / `RTCVideoView`）
- 鼠标、键盘、触控手势与缩放映射；游戏模式虚拟按键
- 远程文件浏览、上传/下载、图片与文档预览
- 画质档位选择（分辨率 / 帧率）与自动画质
- 本地/远程媒体播放器：支持 Lanczos-2 + CAS 超分（标准 / 强）与 RIFE 插帧（ncnn，Vulkan/CPU）
- 前台保活（锁屏降级为保活界面）、应用内更新

## 目录结构

```
lib/                  Flutter 业务代码（入口 main.dart、状态 app_state.dart、文件/会话页面等）
android/app/src/main/ Android 原生代码
  kotlin/.../         MainActivity（通道）、PlayActivity（播放器）、
                      PlayerUpscaleGl / PlayerInterp / UpscaleShaders（播放器超分/插帧）等
  cpp/                player_interp.cpp、rife/warp.cpp（RIFE 插帧 JNI + 自定义层）
  assets/rife-v4.6/   RIFE 插帧模型（flownet.param / flownet.bin）
  res/                播放器与界面资源
assets/               字体、品牌图片等
pubspec.yaml          依赖清单
```

## 构建

环境：Flutter 3.x（Dart 3.14+）、Android SDK、NDK（CMake 3.22.1）、JDK 17。

```bash
flutter pub get
flutter build apk --release
```

原生模块（`cpp/`）随 Gradle/CMake 自动编译（arm64-v8a）。播放器超分/插帧在播放界面右上角「画质」弹层中选择，可直接使用。

## 说明

- 本仓库为控制端（Android）源码，主端服务与信令服务不在本仓库内。
- 播放器的超分（Lanczos-2 + CAS）与插帧（RIFE，ncnn Vulkan/CPU，整帧推理较慢时会在界面显示耗时）为本地播放功能，与网络传输方式无关。