# 妍宇远程（YanYu Remote）Windows 端源码

> **基于 WebRTC 深度定制**：视频入口（自研采集 + 硬件 H.264/MF MFT 编码，经 RTCEncodedVideoFrameInjector 注入）、控制面（自建信令与配对、DataChannel 应用协议）、网络面（自建 STUN/TURN、反向隧道与反代）、画质控制（档位/自适应/保活/PLI→IDR）、系统能力（Windows 服务与安全桌面、SendInput 注入、RDP 保活）均为深度定制，WebRTC 作为标准传输底座。

Windows 被控端 / 控制端程序，Java 实现主程序（界面、会话、采集与注入），并附带两个原生辅助组件：
WGC 桌面采集 + 硬件编码 helper（C#），以及安全桌面（锁屏 / UAC）辅助服务（C#）。

## 功能

- 远程桌面视频：标准 WebRTC 通道（`PeerConnection` + 编码帧注入），支持画质档位（分辨率 / 帧率 / 码率上限）
- 桌面采集：Windows Graphics Capture（WGC）→ D3D11 VideoProcessor 转 NV12 → Media Foundation H.264 硬件编码 MFT → 共享内存环形缓冲
- 输入：键鼠注入（普通桌面 / 安全桌面）、剪贴板文本、多屏与单窗口采集、局部区域采集
- 音频：系统回环播放（音频脚本在 `resources/audio`）
- 文件传输、窗口列表/切换、会话管理、自动更新、反向隧道管理
- 系统服务：`YanYuRemoteSvc`（会话安全桌面检测、锁屏 / UAC 下由 SYSTEM 权限的 `yy_secure_helper` 采集画面与注入输入）
- 视频/信令传输使用标准 WebRTC（STUN / TURN 服务器在 `Config.defaultIce()` 配置）

## 目录结构

```
windows/
  README.md
  build_installer.ps1              安装器（Setup exe）构建脚本
  installer/                       安装器源码（C#）
  svc/                             系统服务与安全桌面辅助源码（C#）
    YanYuRemoteSvc.cs              服务主程序
    SecureHelper.cs                Winlogon 安全桌面辅助（GDI 采集 + MF H.264 编码 + SendInput）
    SecurePipeTest.cs / BlackFrameTest.cs   辅助测试
    build_svc.ps1                  服务编译脚本
    PROTOCOL.md                    服务 <-> 主程序管道协议
  desktop/
    build_desktop.ps1              编译 Java 主程序 + helper + 服务，生成 XKRemote.jar
    build_appimage.ps1             jpackage 生成 Windows 应用镜像与 zip
    src/main/java/com/xk/remote/   主程序源码（UI、会话引擎、采集/注入、文件传输等）
    src/main/resources/            资源（协议文本、音频脚本、图标/字体说明）
    wgc/                           WGC 采集 + MF 硬件编码 helper 源码（C#）与编译脚本
      WgcMftCapture.cs             主 helper：WGC → D3D11 → NV12 → H.264 MFT → 共享内存
      WgcCapture.cs / WgcProbe.cs  采集实验/探针
      build_wgc_mft.ps1            编译 helper（需 Windows 自带 csc.exe）
      ZERO_COPY_MFT_SHM.md         共享内存环形缓冲协议说明
```

## 构建环境

- Windows 10/11 x64
- JDK 17（`desktop/build_desktop.ps1` 中默认路径 `YOUR_JDK_PATH\bin`，可按本机路径修改）
- .NET Framework 4.x 自带 `csc.exe`（编译 C# helper 与系统服务）
- Java 依赖 jar：`desktop/lib/`（gson、JNA、webrtc-java 等，源码目录未随附二进制）

## 构建步骤

1. 编译 WGC 编码 helper：`powershell -File desktop\wgc\build_wgc_mft.ps1`
   （输出 `build_ui\wgc\wgc_mft_capture.exe`，并复制到 `src\main\resources\dxgi\`）
2. 编译服务与安全桌面辅助：`powershell -File svc\build_svc.ps1`
3. 编译 Java 主程序并打包 jar：`powershell -File desktop\build_desktop.ps1`
   （等价于对 `desktop\src\main\java` 下全部 `.java` 执行 `javac`）
4. 生成应用镜像与 zip：`powershell -File desktop\build_appimage.ps1`
5. 生成安装器：`powershell -File build_installer.ps1`

也可以直接对 Java 源码做编译校验：

```
javac -encoding UTF-8 -cp "desktop\lib\*" -d classes (Get-ChildItem desktop\src\main\java -Recurse -Filter *.java).FullName
```

## 说明

- 本目录只包含源码与构建脚本，不含编译产物（jar / exe / zip）。
- 视频与信令通道为 WebRTC；采集与编码在本机完成，编码后的 H.264 帧经 WebRTC 发送。