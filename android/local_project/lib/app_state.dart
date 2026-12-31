// 依宇远程 · 账号 / 服务器 / 本地配置状态
import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:ui' show Offset, Rect, Size;

import 'package:flutter/foundation.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'agreement.dart';
import 'app_theme.dart';

/// 内置 Go API 基址（域名根路径，最终定稿）。
/// API：https://remote.example.com/api/v1/auth/...；信令：wss://remote.example.com/signal/ws
/// 界面上不展示、不提供修改入口；仅保留编译期 override：
///   flutter build apk --dart-define=YANYU_API_BASE=https://host
const String kDefaultApiBase = 'https://remote.example.com';
const String kApiBaseOverride = String.fromEnvironment('YANYU_API_BASE', defaultValue: kDefaultApiBase);

/// 信令 / 保活所在站点（与 API 同源，如 https://remote.example.com）。
const String kLegacySignalBase = 'https://remote.example.com';

/// 画质档位标签：「720P 30」「1080P 30」「1080P 60」「1440P 60」「4K 120」。
/// 用于顶部状态标签与画质弹层；收到 quality_state 后按被控端实际生效值重新计算。
String qualityTierLabel(int width, int height, int fps) {
  if (width <= 0 || height <= 0 || fps <= 0) return '--';
  final longSide = width >= height ? width : height;
  final shortSide = width >= height ? height : width;
  if (longSide >= 3840 && shortSide >= 2160) return '4K $fps';
  if (longSide >= 2560 && shortSide >= 1440) return '1440P $fps';
  if (longSide >= 1920 && shortSide >= 1080) return '1080P $fps';
  if (longSide >= 1280 && shortSide >= 720) return '720P $fps';
  return '${width}x$height $fps';
}

/// 该画质档位在被控端当前模式下是否可用：
/// 保活/RDP：最高 1920×1080 @ 60fps；正常控制台：最高 3840×2160 @ 120fps。
/// 手机端据此动态显示画质选项，并在模式切换后判断是否需要回退。
bool qualityOptionAllowed(int width, int height, int fps, bool rdpMode) {
  if (width <= 0 || height <= 0 || fps <= 0) return false;
  final longSide = width >= height ? width : height;
  final shortSide = width >= height ? height : width;
  final maxLong = rdpMode ? 1920 : 3840;
  final maxShort = rdpMode ? 1080 : 2160;
  final maxFps = rdpMode ? 60 : 120;
  return longSide <= maxLong && shortSide <= maxShort && fps <= maxFps;
}

/// 画质档位（手机端可选的全部档位）。
class QualityTier {
  const QualityTier(this.width, this.height, this.fps);

  final int width;
  final int height;
  final int fps;

  String get label => qualityTierLabel(width, height, fps);
}

/// 档位全集（顺序：分辨率升序、同分辨率 fps 升序）：
/// 720P30 / 1080P30 / 1080P60 / 1080P120 / 1440P60 / 1440P120 / 4K120。
const List<QualityTier> kQualityTiers = <QualityTier>[
  QualityTier(1280, 720, 30),
  QualityTier(1920, 1080, 30),
  QualityTier(1920, 1080, 60),
  QualityTier(1280, 720, 120),
  QualityTier(1920, 1080, 120),
  QualityTier(2560, 1440, 60),
  QualityTier(2560, 1440, 120),
  QualityTier(3840, 2160, 120),
];

/// 高吞吐路由：局域网 LAN / 直连 P2P 才放开到被控端能力上限；
/// TURN 中继（或路由尚未确定）上限 1080P/60。
bool isHighThroughputRoute(String transport) {
  final t = transport.toUpperCase();
  return transport.contains('局域网') || t.contains('LAN') || transport.contains('直连') || t.contains('P2P');
}

/// 依据被控端 quality_state 能力字段（screenW/screenH/maxW/maxH/maxFps）+ 模式 remote + 路由 transport，
/// 返回当前应显示的画质档位：
///  · 未收到 quality_state 或缺少能力字段 → 保守显示 720P30 / 1080P30 / 1080P60；
///  · 仅保留 width ≤ min(screenW, maxW)、height ≤ min(screenH, maxH)、fps ≤ maxFps 的档位；
///  · remote=true（保活/RDP）或 TURN 中继 / 路由未知 → 只保留 ≤1080P 且 fps ≤ 60 的档位；
///  · 正常控制台 + 局域网 LAN / 直连 P2P → 放开到主机能力上限（含 1440P60 / 1440P120 / 4K120）。
List<QualityTier> availableQualityTiers({
  required bool? remoteMode,
  required int screenW,
  required int screenH,
  required int maxW,
  required int maxH,
  required int maxFps,
  required String transport,
}) {
  final capsKnown = screenW > 0 && screenH > 0 && maxW > 0 && maxH > 0 && maxFps > 0;
  if (remoteMode == null || !capsKnown) {
    return kQualityTiers.where((t) => t.width <= 1920 && t.height <= 1080 && t.fps <= 60).toList();
  }
  final capW = screenW < maxW ? screenW : maxW;
  final capH = screenH < maxH ? screenH : maxH;
  final lowCap = remoteMode == true || !isHighThroughputRoute(transport);
  return kQualityTiers.where((t) {
    if (t.width > capW || t.height > capH || t.fps > maxFps) return false;
    // 1.5.82：低吞吐路由（TURN/remote/未知）除 ≤1080p60 外，额外允许 720p120（小分辨率高帧率需求）
    if (lowCap) return (t.width <= 1920 && t.height <= 1080 && t.fps <= 60) || (t.width <= 1280 && t.height <= 720 && t.fps <= 120);
    return true;
  }).toList();
}

/// 实际生效的分辨率/fps 是否落在当前约束内（quality_state 回退判断用；约束口径与 [availableQualityTiers] 一致）。
bool qualityWithinConstraints({
  required int width,
  required int height,
  required int fps,
  required bool? remoteMode,
  required int screenW,
  required int screenH,
  required int maxW,
  required int maxH,
  required int maxFps,
  required String transport,
}) {
  if (width <= 0 || height <= 0 || fps <= 0) return false;
  final capsKnown = screenW > 0 && screenH > 0 && maxW > 0 && maxH > 0 && maxFps > 0;
  if (remoteMode == null || !capsKnown) return width <= 1920 && height <= 1080 && fps <= 60;
  final capW = screenW < maxW ? screenW : maxW;
  final capH = screenH < maxH ? screenH : maxH;
  if (width > capW || height > capH || fps > maxFps) return false;
  if (remoteMode == true || !isHighThroughputRoute(transport)) {
    // 1.5.82：低吞吐路由除 ≤1080p60 外，额外允许 720p120
    return (width <= 1920 && height <= 1080 && fps <= 60) || (width <= 1280 && height <= 720 && fps <= 120);
  }
  return true;
}

/// 当前选档在新 caps/路由下不可用时，从可用档位中挑「接近的较低档」：
/// 取 宽 ≤ 当前选档宽 且 fps ≤ 当前选档 fps 的可用档位中最大者；若没有则取可用档位中最小的。
QualityTier? pickFallbackQualityTier(List<QualityTier> allowed, {required int currentWidth, required int currentFps}) {
  if (allowed.isEmpty) return null;
  int cmp(QualityTier a, QualityTier b) {
    final w = a.width.compareTo(b.width);
    if (w != 0) return w;
    final f = a.fps.compareTo(b.fps);
    if (f != 0) return f;
    return a.height.compareTo(b.height);
  }

  var candidates = allowed.where((t) => t.width <= currentWidth && t.fps <= currentFps).toList();
  if (candidates.isEmpty) {
    candidates = List<QualityTier>.from(allowed)..sort(cmp);
    return candidates.first;
  }
  candidates.sort(cmp);
  return candidates.last;
}

/// 在可用档位里找与期望（分辨率宽 / fps）最接近的合法组合（分组 chips 的非法组合自动回退）：
/// · keepWidth=true（用户点了分辨率 chip）：优先保持该分辨率，把帧率调到最接近的合法值；
/// · keepWidth=false（用户点了帧率 chip）：优先保持目标帧率，把分辨率调到最接近的合法值；
/// · 仍无候选时按“分辨率差 + 帧率差×10”取最近。
QualityTier? nearestAllowedQualityTier(List<QualityTier> allowed, {required int desiredWidth, required int desiredFps, required bool keepWidth}) {
  if (allowed.isEmpty) return null;
  for (final t in allowed) {
    if (t.width == desiredWidth && t.fps == desiredFps) return t;
  }
  QualityTier pickMin(List<QualityTier> list, int Function(QualityTier) dist) {
    var best = list.first;
    var bestD = dist(best);
    for (final t in list.skip(1)) {
      final d = dist(t);
      if (d < bestD) {
        best = t;
        bestD = d;
      }
    }
    return best;
  }

  final byWidth = allowed.where((t) => t.width == desiredWidth).toList();
  final byFps = allowed.where((t) => t.fps == desiredFps).toList();
  if (keepWidth) {
    if (byWidth.isNotEmpty) return pickMin(byWidth, (t) => (t.fps - desiredFps).abs());
    if (byFps.isNotEmpty) return pickMin(byFps, (t) => (t.width - desiredWidth).abs());
  } else {
    if (byFps.isNotEmpty) return pickMin(byFps, (t) => (t.width - desiredWidth).abs());
    if (byWidth.isNotEmpty) return pickMin(byWidth, (t) => (t.fps - desiredFps).abs());
  }
  return pickMin(allowed, (t) => (t.width - desiredWidth).abs() + (t.fps - desiredFps).abs() * 10);
}

/// “自动（推荐）”档位规则（与桌面端约定一致）：
/// · 未收到 quality_state / 能力未知：保守 1080P 30；
/// · 保活/RDP（remote=true）或 TURN 中继 / 路由未知：推荐 1080P 60（不可用时 1080P 30 → 720P 30 → 可用最高档）；
/// · 正常控制台 + 局域网 LAN / 直连 P2P：主机屏幕与能力达到 1440P 时推荐 1440P 60，否则推荐 1080P 60
///   （推荐值不可用时按 1080P 60 → 1080P 30 → 720P 30 → 可用最高档 回退）。
QualityTier? recommendedQualityTier({
  required bool? remoteMode,
  required int screenW,
  required int screenH,
  required int maxW,
  required int maxH,
  required int maxFps,
  required String transport,
}) {
  final allowed = availableQualityTiers(
    remoteMode: remoteMode,
    screenW: screenW,
    screenH: screenH,
    maxW: maxW,
    maxH: maxH,
    maxFps: maxFps,
    transport: transport,
  );
  if (allowed.isEmpty) return null;
  QualityTier? pick(int w, int h, int fps) {
    for (final t in allowed) {
      if (t.width == w && t.height == h && t.fps == fps) return t;
    }
    return null;
  }

  final capsKnown = screenW > 0 && screenH > 0 && maxW > 0 && maxH > 0 && maxFps > 0;
  if (remoteMode == null || !capsKnown) return pick(1920, 1080, 30) ?? allowed.last;
  final highRoute = isHighThroughputRoute(transport);
  final capW = screenW < maxW ? screenW : maxW;
  final capH = screenH < maxH ? screenH : maxH;
  if (remoteMode == true || !highRoute) {
    return pick(1920, 1080, 60) ?? pick(1920, 1080, 30) ?? pick(1280, 720, 30) ?? allowed.last;
  }
  if (capW >= 2560 && capH >= 1440) {
    final t = pick(2560, 1440, 60);
    if (t != null) return t;
  }
  return pick(1920, 1080, 60) ?? pick(1920, 1080, 30) ?? pick(1280, 720, 30) ?? allowed.last;
}

/// 档位副标题（画质弹层用）。
String qualityTierSubtitle(QualityTier t) {
  final res = '${t.width}×${t.height} @ ${t.fps}fps';
  if (t.width == 1280 && t.height == 720 && t.fps == 30) return '省流量 · $res';
  if (t.width == 1920 && t.height == 1080 && t.fps == 30) return '高清 · 默认 · $res';
  if (t.width == 1920 && t.height == 1080 && t.fps == 60) return '高帧 · $res';
  if (t.width == 1920 && t.height == 1080 && t.fps == 120) return '高刷 · $res';
  if (t.width == 2560 && t.height == 1440 && t.fps == 60) return '2K · $res';
  if (t.width == 2560 && t.height == 1440 && t.fps == 120) return '2K 高刷 · $res';
  if (t.width == 3840 && t.height == 2160 && t.fps == 120) return '超清 · $res';
  return res;
}

/// 会话页顶部工具条下方浮层 / 面板的锚定 top：
/// `pad.top + 6`（工具条上边距）+ 工具条高度 + `8`（间距）；收起态固定 32，
/// 展开态用顶部工具条实测高度（`_topBarKey`），未测到（<=0）时回退 77。
double sessionOverlayTop({required double padTop, required bool collapsed, required double expandedBarHeight}) {
  final h = collapsed ? 32.0 : (expandedBarHeight > 0 ? expandedBarHeight : 77.0);
  return padTop + 6 + h + 8;
}

/// 传输方式判定：
///  · 本地候选类型为 relay → 「中继 (TURN)」；
///  · 否则配对阶段服务端已判定局域网（lan）→ 「局域网 (LAN)」（本地候选可能是 srflx/prflx，不要求 host）；
///  · 否则 → 「直连 (P2P)」；
///  · candidateType 为空（还拿不到 candidate-pair 统计）→ 返回空串（保持当前显示）。
String transportLabel({required String? candidateType, required bool lanDetected}) {
  if (candidateType == null || candidateType.isEmpty) return '';
  if (candidateType == 'relay') return '中继 (TURN)';
  if (lanDetected) return '局域网 (LAN)';
  return '直连 (P2P)';
}

/// 会话顶部规格行文本：明确同时显示「目标 <目标fps> · 实际 <实际fps>」；
/// 实际帧率长期低于目标 70%（见 [LowFpsTracker]）时追加「实际仅 Xfps · 受采集/编码/带宽限制」。
String sessionSpecText({
  required int videoWidth,
  required int videoHeight,
  required int targetFps,
  required String actualFpsText,
  double? jitterMs,
  double? lossPct,
  bool fpsLowHint = false,
  String codec = 'H.264',
}) {
  final actual = actualFpsText.isEmpty ? '--' : actualFpsText;
  final parts = <String>[
    codec.isEmpty ? 'H.264' : codec,
    videoWidth > 0 && videoHeight > 0 ? '${videoWidth}x$videoHeight' : '--',
    '目标 $targetFps · 实际 $actual',
    if (jitterMs != null) '抖动 ${jitterMs.round()}ms',
    if (lossPct != null) '丢包 ${lossPct.toStringAsFixed(1)}%',
    if (fpsLowHint) '实际仅 $actual · 受采集/编码/带宽限制',
  ];
  return parts.join(' · ');
}

/// 实际 FPS 持续低于目标 70% 的跟踪器（统计轮询每次调用一次）：
/// 连续低于目标 70% 达到阈值（默认 5 秒）→ [hint] = true；
/// 恢复、取不到实际 fps、目标帧率变化或 [reset] 时复位。
class LowFpsTracker {
  /// 低帧判定比例：实际 < 目标 × 0.7。
  static const double ratio = 0.7;

  int? _sinceMs;
  int _targetFps = 0;
  bool hint = false;

  /// 返回当前是否应显示低帧率提示。
  bool update({required int targetFps, required double? actualFps, required int nowMs, int thresholdMs = 5000}) {
    if (_targetFps != targetFps) {
      _targetFps = targetFps;
      _sinceMs = null;
      hint = false;
    }
    if (actualFps == null || targetFps <= 0) {
      _sinceMs = null;
      hint = false;
      return false;
    }
    if (actualFps < targetFps * ratio) {
      _sinceMs ??= nowMs;
      hint = (nowMs - _sinceMs!) >= thresholdMs;
    } else {
      _sinceMs = null;
      hint = false;
    }
    return hint;
  }

  /// 断开 / 会话结束 / 重新进入会话时复位。
  void reset() {
    _sinceMs = null;
    _targetFps = 0;
    hint = false;
  }
}

/// 设备列表「文件」发起的仅文件连接请求：信令 connect 带 fileOnly:true，
/// 主机只建 DataChannel + 文件共享（不建视频轨），手机端不进远程会话 UI。
class FileConnectRequest {
  const FileConnectRequest({required this.deviceId, required this.code, required this.deviceName});

  final String deviceId;
  final String code;
  final String deviceName;
}

/// 信令 connect 消息（普通远程连接与仅文件连接共用同一 JSON；fileOnly=true 时追加 "fileOnly":true）。
Map<String, dynamic> buildConnectMessage({
  required String code,
  required String from,
  required String name,
  required List<String> lanIps,
  bool fileOnly = false,
}) {
  return {
    'kind': 'connect',
    'code': code,
    'from': from,
    'name': name,
    'proto': 'xkrdp-video/1',
    'lan': lanIps,
    if (fileOnly) 'fileOnly': true,
  };
}

/// 远程会话 UI（远程画面 / 工具条）是否显示：仅文件连接（fileOnly）永不计入（不进入远程会话页）。
bool remoteSessionUiVisible({
  required bool fileOnly,
  required bool hasPeer,
  required bool connecting,
  required bool connected,
}) {
  if (fileOnly) return false;
  return hasPeer || connecting || connected;
}

/// 仅文件连接（fileOnly）生命周期门（会话页使用，纯逻辑便于单测）：
/// · DataChannel open → 直接打开文件页（返回 true；不进入远程会话 UI）；一次连接只打开一次；
/// · 关闭文件页 → 断开该 peer（返回 true，回到设备列表）；
/// · 连接失败 / 断开 / 主动断开时 reset。
class FileOnlyGate {
  bool _pageOpen = false;

  bool get pageOpen => _pageOpen;

  bool onDcOpen(bool fileOnly) {
    if (!fileOnly || _pageOpen) return false;
    _pageOpen = true;
    return true;
  }

  bool onPageClosed() {
    if (!_pageOpen) return false;
    _pageOpen = false;
    return true;
  }

  void reset() {
    _pageOpen = false;
  }
}

/// 首帧看门狗时长（ms）：被控端 encoder=zero（零拷贝）冷启动首帧可能 4~12s → 15000；
/// 其余（injector / native）保持 2500。
int firstFrameTimeoutMs(String encoder) => encoder == 'zero' ? 15000 : 2500;

/// 首帧看门狗还需等待的毫秒数（0 = 现在走现有「无首帧」流程）：
///  · encoder == 'zero' → 按 15000 总时长；
///  · 已收到 quality_state 且 encoder 非 zero（injector/native/旧被控端缺字段）→ 按 2500 总时长；
///  · 尚未收到 quality_state（encoder 未知）→ 最多等到 15000 总时长，避免在得知 zero 之前被 2.5s 误杀；
///    quality_state 到达后会按实际 encoder 立即重排定时器。
int firstFrameWatchdogRemainingMs({required String encoder, required bool qualityStateSeen, required int elapsedMs}) {
  final timeout = encoder == 'zero' ? 15000 : (qualityStateSeen ? 2500 : 15000);
  if (elapsedMs >= timeout) return 0;
  return timeout - elapsedMs;
}

/// 画面显示变换：`Transform.translate(pan)` + `Transform.scale(zoom, alignment: center)`。
/// 屏幕坐标 → 未缩放画面坐标（逆变换），用于缩放/平移后把单指点击/拖动准确映射到远端。
Offset inverseViewTransform(Offset local, Size viewSize, double zoom, Offset pan) {
  if (zoom <= 1.0 && pan == Offset.zero) return local;
  final c = Offset(viewSize.width / 2, viewSize.height / 2);
  return c + (local - c - pan) / zoom;
}

/// 双指捏合/拖动：根据手势开始时的缩放/平移与初始焦点、初始两指距离，
/// 结合当前焦点与当前两指距离，计算新的 (zoom, pan)。
/// 初始焦点下的画面内容始终跟随当前焦点（同时实现捏合缩放与双指平移）。
(double, Offset) computeTwoFingerTransform({
  required double zoomBase,
  required Offset panBase,
  required Offset focal0,
  required Offset focal,
  required double distance,
  required double distanceBase,
  required Size viewSize,
  double maxZoom = 5.0,
}) {
  final c = Offset(viewSize.width / 2, viewSize.height / 2);
  final newZoom = (zoomBase * (distance / distanceBase)).clamp(1.0, maxZoom).toDouble();
  final baseFocal = c + ((focal0 - c - panBase) / zoomBase);
  var newPan = focal - c - (baseFocal - c) * newZoom;
  if (newZoom <= 1.0) newPan = Offset.zero;
  return (newZoom, newPan);
}

/// 信令连接状态（首页状态标签使用）：连接中 / 在线 / 离线（自动重连中）。
enum SignalStatus { connecting, online, offline }

/// RTT 滑动平均（EWMA）：首次直接采用，之后 0.7*旧值 + 0.3*新值。
double smoothRtt(double? prev, num rttMs) => prev == null ? rttMs.toDouble() : prev * 0.7 + rttMs * 0.3;

/// 会话页延迟显示文本：未测到显示「延迟 --」。
String latencyText(double? rttMs) => rttMs == null ? '延迟 --' : '延迟 ${rttMs.round()} ms';

/// 从 WebRTC inbound-rtp 统计估算帧延迟（ms）：
/// jitterBufferDelay / jitterBufferEmittedCount + totalDecodeTime / totalDecodedFrames。
/// 任一字段缺失/为 0 时只使用可用的部分；都不可用时返回 null（界面显示 --）。
double? estimateFrameDelayMs(dynamic jitterBufferDelay, dynamic jitterBufferEmittedCount, dynamic totalDecodeTime, dynamic totalDecodedFrames) {
  double? ms;
  if (jitterBufferDelay is num && jitterBufferEmittedCount is num && jitterBufferEmittedCount > 0) {
    ms = jitterBufferDelay / jitterBufferEmittedCount * 1000.0;
  }
  if (totalDecodeTime is num && totalDecodedFrames is num && totalDecodedFrames > 0) {
    ms = (ms ?? 0) + totalDecodeTime / totalDecodedFrames * 1000.0;
  }
  return ms;
}

/// 由 inbound-rtp.bytesReceived 两次采样差估算带宽（Mbps）；数据不足/异常返回 null。
double? estimateMbps({required double? bytesNow, required int? prevBytes, required int? prevMs, required int nowMs}) {
  if (bytesNow == null || prevBytes == null || prevMs == null || nowMs <= prevMs) return null;
  final delta = bytesNow - prevBytes;
  if (delta < 0) return null;
  return delta * 8 / ((nowMs - prevMs) / 1000.0) / 1000000.0;
}

/// 顶部画质 chip / 弹层的显示文本：自动降档时带「自动 · 」前缀（如「自动 · 720P 30」）。
String qualityDisplayLabel(String tier, bool auto) => auto ? '自动 · $tier' : tier;

/// 视频在画面区中的显示矩形（与 VideoView contain 一致）：
/// 视频等比缩放、完整放下、居中，剩余区域留黑边；永不裁切视频内容。
/// 画面区尺寸或视频分辨率（如 1536×864 → 1920×1080、画质切换）变化时重新计算。
Rect videoContainRect(Size viewSize, Size videoSize) {
  final vw = videoSize.width, vh = videoSize.height;
  if (vw <= 0 || vh <= 0 || viewSize.width <= 0 || viewSize.height <= 0) return Rect.zero;
  if (!vw.isFinite || !vh.isFinite || !viewSize.width.isFinite || !viewSize.height.isFinite) return Rect.zero;
  final sw = viewSize.width / vw, sh = viewSize.height / vh;
  final s = sw < sh ? sw : sh;
  if (!s.isFinite || s <= 0) return Rect.zero;
  final dw = vw * s, dh = vh * s;
  if (!dw.isFinite || !dh.isFinite || dw <= 0 || dh <= 0) return Rect.zero;
  return Rect.fromLTWH((viewSize.width - dw) / 2, (viewSize.height - dh) / 2, dw, dh);
}

/// 对端鼠标指针的屏幕位置：把 nx=x/sw, ny=y/sh 映射到视频 contain 矩形，
/// 再叠加当前缩放/平移（与 Transform.translate(pan) + Transform.scale(zoom, center) 一致）。
Offset cursorScreenPosition({
  required double nx,
  required double ny,
  required Size viewSize,
  required Size videoSize,
  required double zoom,
  required Offset pan,
}) {
  final vw = videoSize.width, vh = videoSize.height;
  if (vw <= 0 || vh <= 0 || viewSize.width <= 0 || viewSize.height <= 0) return Offset.zero;
  final r = videoContainRect(viewSize, videoSize);
  final x = nx < 0 ? 0.0 : (nx > 1 ? 1.0 : nx);
  final y = ny < 0 ? 0.0 : (ny > 1 ? 1.0 : ny);
  final inVideo = Offset(r.left + x * r.width, r.top + y * r.height);
  final center = Offset(viewSize.width / 2, viewSize.height / 2);
  return center + pan + (inVideo - center) * zoom;
}

/// 屏幕触摸点 → 远端归一化坐标（0..1）。先按当前缩放/平移逆变换回未变换的画面区，
/// 再映射到当前分辨率的 contain 矩形；点在黑边/视频外返回 null。
/// 与 [videoContainRect] 同一套公式，保证分辨率/旋转/缩放变化后依然点得准。
Offset? normalizedFromScreen({
  required Offset screen,
  required Size viewSize,
  required Size videoSize,
  required double zoom,
  required Offset pan,
}) {
  final r = videoContainRect(viewSize, videoSize);
  if (r.width <= 0 || r.height <= 0) return null;
  final p = inverseViewTransform(screen, viewSize, zoom, pan);
  final nx = (p.dx - r.left) / r.width;
  final ny = (p.dy - r.top) / r.height;
  if (nx < 0 || nx > 1 || ny < 0 || ny > 1) return null;
  return Offset(nx, ny);
}

/// 用户协议版本比较：stored 为空/缺失或低于 requiredVersion 时返回 false（需要重新同意）。
/// 版本号按 '.' 分段数字比较（如 '1.0' < '1.1' < '2.0'）。
bool isAgreementVersionAccepted(String? stored, String requiredVersion) {
  if (stored == null || stored.trim().isEmpty) return false;
  final a = stored.trim().split('.');
  final b = requiredVersion.trim().split('.');
  final n = a.length > b.length ? a.length : b.length;
  for (var i = 0; i < n; i++) {
    final x = i < a.length ? (int.tryParse(a[i]) ?? 0) : 0;
    final y = i < b.length ? (int.tryParse(b[i]) ?? 0) : 0;
    if (x != y) return x > y;
  }
  return true;
}

/// 版本号比较（按 '.' 分段数字）：返回 -1 / 0 / 1。
/// 忽略前缀 'v'、构建号 '+7' 与预发布后缀 '-beta' 等。
int compareVersions(String a, String b) {
  List<int> parse(String s) {
    var t = s.trim();
    if (t.startsWith('v') || t.startsWith('V')) t = t.substring(1);
    final cut = t.indexOf(RegExp(r'[-+]'));
    if (cut >= 0) t = t.substring(0, cut);
    return t.split('.').map((p) => int.tryParse(p.replaceAll(RegExp(r'[^0-9]'), '')) ?? 0).toList();
  }

  final x = parse(a);
  final y = parse(b);
  final n = x.length > y.length ? x.length : y.length;
  for (var i = 0; i < n; i++) {
    final vx = i < x.length ? x[i] : 0;
    final vy = i < y.length ? y[i] : 0;
    if (vx != vy) return vx > vy ? 1 : -1;
  }
  return 0;
}

/// remote 版本是否比 current 新。
bool isNewerVersion(String remote, String current) => compareVersions(remote, current) > 0;

/// `GET /api/v1/update/latest?platform=android&version=...` 的返回。
class UpdateInfo {
  const UpdateInfo({
    required this.hasUpdate,
    required this.version,
    this.notes = '',
    this.downloadUrl = '',
    this.sha256 = '',
    this.size = 0,
    this.publishedAt = '',
    this.mandatory = false,
  });

  final bool hasUpdate;
  final String version;
  final String notes;
  final String downloadUrl;
  final String sha256;
  final int size;
  final String publishedAt;

  /// 强制更新：必须更新后才能继续使用（不可「稍后」，阻塞界面）。
  final bool mandatory;

  /// 解析后端响应：以版本号比较为准（version 含数字时），缺 version 时退回 hasUpdate 字段。
  factory UpdateInfo.fromJson(Map<String, dynamic> m, {required String currentVersion}) {
    final v = (m['version'] ?? '').toString().trim();
    final parsed = RegExp(r'\d').hasMatch(v);
    final flag = m['hasUpdate'] == true;
    final dynamic rawSize = m['size'];
    int sz = 0;
    if (rawSize is num) {
      sz = rawSize.toInt();
    } else if (rawSize != null) {
      sz = int.tryParse(rawSize.toString()) ?? 0;
    }
    return UpdateInfo(
      hasUpdate: parsed ? isNewerVersion(v, currentVersion) : flag,
      version: v,
      notes: (m['notes'] ?? '').toString(),
      downloadUrl: (m['downloadUrl'] ?? '').toString(),
      sha256: (m['sha256'] ?? '').toString(),
      size: sz,
      publishedAt: (m['publishedAt'] ?? '').toString(),
      mandatory: m['mandatory'] == true,
    );
  }

  /// 安装包大小文本（如 29.7 MB）；无大小时返回空串。
  String get sizeText {
    if (size <= 0) return '';
    if (size >= 1024 * 1024) return '${(size / 1024 / 1024).toStringAsFixed(1)} MB';
    if (size >= 1024) return '${(size / 1024).toStringAsFixed(0)} KB';
    return '$size B';
  }
}


/// 被控端锁屏拒绝（no_screen）时是否满足自动“锁屏降级进入”的条件：
/// 开关已打开，且 Windows 用户名/密码都已填写。
bool canAutoEnterOnLockScreen({required bool enabled, required String user, required String password}) {
  return enabled && user.trim().isNotEmpty && password.isNotEmpty;
}

/// 锁屏/无画面时的处理决策：
/// · fallback    满足条件且本次连接未尝试过 → 自动“锁屏降级进入”；
/// · alreadyTried 本次连接已尝试过一次 → 只提示，不再循环；
/// · guidance    未开启/凭据不全 → 给出开启指引。
enum NoScreenAction { fallback, alreadyTried, guidance }

NoScreenAction decideNoScreenAction({required bool canFallback, required bool alreadyTried}) {
  if (alreadyTried) return NoScreenAction.alreadyTried;
  if (canFallback) return NoScreenAction.fallback;
  return NoScreenAction.guidance;
}

/// GET /signal/keepalive/status 返回的 state 解释结果。
enum KeepAlivePollState { pending, running, failed, stopped }

KeepAlivePollState interpretKeepAliveState(String state) {
  switch (state) {
    case 'running':
      return KeepAlivePollState.running;
    case 'failed':
      return KeepAlivePollState.failed;
    case 'stopped':
      return KeepAlivePollState.stopped;
    default:
      return KeepAlivePollState.pending; // starting / pending / '' 等
  }
}

/// 信令断线重连退避：1s → 2s → 5s（之后保持 5s）。
Duration signalReconnectDelay(int attempt) {
  const schedule = <Duration>[
    Duration(seconds: 1),
    Duration(seconds: 2),
    Duration(seconds: 5),
  ];
  final i = attempt < 0 ? 0 : (attempt >= schedule.length ? schedule.length - 1 : attempt);
  return schedule[i];
}

class ApiException implements Exception {
  ApiException(this.status, this.code, this.message);

  final int status;
  final String code;
  final String message;

  bool get isAuthError => status == 401 || status == 403;

  @override
  String toString() => message;
}

class DeviceInfo {
  DeviceInfo({required this.id, required this.name, required this.online, this.lastSeen = ''});

  final String id;
  final String name;
  final bool online;
  final String lastSeen;

  factory DeviceInfo.fromJson(Map<String, dynamic> m) {
    return DeviceInfo(
      id: (m['id'] ?? '').toString(),
      name: (m['name'] ?? '').toString(),
      online: m['online'] == true,
      lastSeen: (m['lastSeen'] ?? '').toString(),
    );
  }
}

class RecentConnection {
  RecentConnection({
    required this.deviceId,
    this.code = '',
    this.name = '',
    this.lastAt = 0,
    this.transport = '',
  });

  final String deviceId;
  final String code;
  final String name;
  final int lastAt;
  final String transport;

  Map<String, dynamic> toJson() => {
        'id': deviceId,
        'code': code,
        'name': name,
        'at': lastAt,
        'transport': transport,
      };

  factory RecentConnection.fromJson(Map<String, dynamic> m) {
    return RecentConnection(
      deviceId: (m['id'] ?? '').toString(),
      code: (m['code'] ?? '').toString(),
      name: (m['name'] ?? '').toString(),
      lastAt: m['at'] is num ? (m['at'] as num).toInt() : int.tryParse('${m['at']}') ?? 0,
      transport: (m['transport'] ?? '').toString(),
    );
  }

  RecentConnection copyWith({String? name, String? transport, String? code, int? lastAt}) {
    return RecentConnection(
      deviceId: deviceId,
      code: code ?? this.code,
      name: name ?? this.name,
      lastAt: lastAt ?? this.lastAt,
      transport: transport ?? this.transport,
    );
  }

  /// 局域网 / 中继 / 直连 标签。
  String get tag {
    final t = transport;
    if (t.isEmpty) return '';
    if (t.contains('局域网') || t.toUpperCase().contains('LAN')) return '局域网';
    if (t.contains('中继') || t.toUpperCase().contains('TURN')) return '中继';
    if (t.contains('直连') || t.toUpperCase().contains('P2P')) return '直连';
    return t;
  }

  /// 相对时间：刚刚 / N 分钟前 / N 小时前 / 昨天 HH:mm / M月d日。
  String get timeText {
    if (lastAt <= 0) return '';
    final t = DateTime.fromMillisecondsSinceEpoch(lastAt);
    final now = DateTime.now();
    final diff = now.difference(t);
    if (diff.isNegative || diff.inSeconds < 60) return '刚刚';
    if (diff.inMinutes < 60) return '${diff.inMinutes} 分钟前';
    final y = DateTime(now.year, now.month, now.day);
    final d = DateTime(t.year, t.month, t.day);
    final dayDiff = y.difference(d).inDays;
    final hh = t.hour.toString().padLeft(2, '0');
    final mm = t.minute.toString().padLeft(2, '0');
    if (dayDiff == 0) return '${diff.inHours} 小时前';
    if (dayDiff == 1) return '昨天 $hh:$mm';
    if (t.year == now.year) return '${t.month}月${t.day}日';
    return '${t.year}年${t.month}月${t.day}日';
  }
}

class AppState extends ChangeNotifier {
  /// 可选参数仅用于本地自测注入假服务器；正式运行使用内置常量。
  AppState([this._apiBaseOverride]);

  final String? _apiBaseOverride;
  SharedPreferences? _prefs;
  bool _initialized = false;

  String apiBase = kDefaultApiBase;
  String token = '';
  String username = '';
  String email = '';
  String savedAccount = '';
  bool rememberAccount = true;
  bool autoSave = true;
  bool guest = false;

  /// 已同意的用户协议版本（shared_preferences: yy_agreement_version）；空 = 从未同意。
  String agreementVersion = '';

  /// 启动时是否静默检查更新（shared_preferences: yy_auto_check_update，默认开启）。
  bool autoCheckUpdate = true;

  /// 静默/手动检查到的新版本（非空时设置页显示「新版本」角标与启动提示）。
  UpdateInfo? pendingUpdate;

  /// 是否已同意当前版本的用户协议（首次启动 / 协议版本升级时为 false，需先同意才能使用）。
  bool get agreementAccepted => isAgreementVersionAccepted(agreementVersion, kAgreementVersion);

  List<RecentConnection> recents = [];
  final Map<String, String> deviceNames = {};

  /// 设备在线状态：来自 GET /api/v1/devices 的 online（后端与信令状态联动）。
  final Map<String, bool> deviceOnline = {};

  /// 手机端自身信令连接的展示状态（由 RemoteHomePage 更新）。
  final ValueNotifier<SignalStatus> signalStatus = ValueNotifier<SignalStatus>(SignalStatus.connecting);

  @override
  void dispose() {
    signalStatus.dispose();
    super.dispose();
  }

  bool get initialized => _initialized;
  bool get loggedIn => token.isNotEmpty;
  SharedPreferences? get prefs => _prefs;

  /// 可进入主界面：已登录，或主动“跳过登录”。
  bool get canUseApp => loggedIn || guest;

  String get apiHost {
    final uri = Uri.tryParse(apiBase);
    return uri?.host ?? apiBase;
  }

  /// 信令 / 保活 / 诊断用的 HTTP 基址：API 基址的源站（去掉 /yanyu 等路径）。
  String get signalBase {
    final uri = Uri.tryParse(apiBase);
    if (uri == null || uri.host.isEmpty) return kLegacySignalBase;
    return uri.hasPort ? '${uri.scheme}://${uri.host}:${uri.port}' : '${uri.scheme}://${uri.host}';
  }

  String get signalWsUrl {
    final b = signalBase.replaceFirst(RegExp(r'^http'), 'ws');
    return '$b/signal/ws';
  }

  static String normalizeBase(String raw) {
    var v = raw.trim();
    if (v.isEmpty) return kDefaultApiBase;
    if (!RegExp(r'^[a-zA-Z][a-zA-Z0-9+.\-]*://').hasMatch(v)) v = 'https://$v';
    final uri = Uri.tryParse(v);
    if (uri == null || uri.host.isEmpty) {
      throw const FormatException('服务器地址格式不正确');
    }
    final scheme = uri.scheme.toLowerCase();
    if (scheme != 'http' && scheme != 'https') {
      throw const FormatException('服务器地址需以 http:// 或 https:// 开头');
    }
    var path = uri.path;
    while (path.endsWith('/')) {
      path = path.substring(0, path.length - 1);
    }
    final port = uri.hasPort ? ':${uri.port}' : '';
    return '$scheme://${uri.host}$port$path';
  }

  // 1.5.5：视频通道/超分开关全局共享（设置页写入 → 会话页监听立即生效；不再依赖 initState 一次性读取的陈旧副本）

  /// 会话状态辅助方法。

  /// 设置「超分增强」开关：更新通知 + 写 prefs（会话中改 → 原生 uvSetUpscale 立即生效：gl↔direct）。

  Future<void> init() async {
    try {
      _prefs = await SharedPreferences.getInstance();
      // 旧版本可能存过自定义服务器地址，这里忽略它，始终使用程序内置基址。
      apiBase = normalizeBase(_apiBaseOverride ?? kApiBaseOverride);
      token = _prefs!.getString('yy_token') ?? '';
      username = _prefs!.getString('yy_username') ?? '';
      email = _prefs!.getString('yy_email') ?? '';
      savedAccount = _prefs!.getString('yy_saved_account') ?? '';
      rememberAccount = _prefs!.getBool('yy_remember_account') ?? true;
      autoSave = _prefs!.getBool('yy_auto_save') ?? true;
      agreementVersion = _prefs!.getString('yy_agreement_version') ?? '';
      autoCheckUpdate = _prefs!.getBool('yy_auto_check_update') ?? true;
      _loadRecents();
    } catch (e) {
      debugPrint('YY prefs init error: $e');
    }
    _initialized = true;
    notifyListeners();
    if (token.isNotEmpty) unawaited(refreshMe());
  }

  void _loadRecents() {
    try {
      final raw = _prefs?.getString('yy_recents');
      if (raw == null || raw.isEmpty) return;
      final list = jsonDecode(raw);
      if (list is List) {
        recents = list
            .whereType<Map>()
            .map((e) => RecentConnection.fromJson(Map<String, dynamic>.from(e)))
            .where((e) => e.deviceId.isNotEmpty)
            .toList();
      }
    } catch (e) {
      debugPrint('YY recents parse error: $e');
      recents = [];
    }
  }

  Future<void> _saveRecents() async {
    try {
      await _prefs?.setString('yy_recents', jsonEncode(recents.map((e) => e.toJson()).toList()));
    } catch (e) {
      debugPrint('YY recents save error: $e');
    }
  }

  Future<void> addRecent({required String deviceId, required String code, String transport = ''}) async {
    if (deviceId.isEmpty) return;
    final existing = recents.where((e) => e.deviceId == deviceId).toList();
    final name = deviceNames[deviceId]?.isNotEmpty == true
        ? deviceNames[deviceId]!
        : (existing.isNotEmpty && existing.first.name.isNotEmpty ? existing.first.name : '设备 $deviceId');
    recents.removeWhere((e) => e.deviceId == deviceId);
    recents.insert(
      0,
      RecentConnection(deviceId: deviceId, code: code, name: name, lastAt: DateTime.now().millisecondsSinceEpoch, transport: transport),
    );
    if (recents.length > 20) recents = recents.sublist(0, 20);
    await _saveRecents();
    notifyListeners();
  }

  Future<void> updateRecentTransport(String deviceId, String transport) async {
    if (deviceId.isEmpty || transport.isEmpty) return;
    final i = recents.indexWhere((e) => e.deviceId == deviceId);
    if (i < 0 || recents[i].transport == transport) return;
    recents[i] = recents[i].copyWith(transport: transport);
    await _saveRecents();
    notifyListeners();
  }

  Future<void> removeRecent(String deviceId) async {
    recents.removeWhere((e) => e.deviceId == deviceId);
    await _saveRecents();
    notifyListeners();
  }

  Future<void> clearRecents() async {
    recents = [];
    await _saveRecents();
    notifyListeners();
  }

  // ---------------- 账号 ----------------
  Future<void> _persistAuth() async {
    final sp = _prefs;
    if (sp == null) return;
    await sp.setString('yy_token', token);
    await sp.setString('yy_username', username);
    await sp.setString('yy_email', email);
  }

  Future<void> setRememberAccount(bool v) async {
    rememberAccount = v;
    await _prefs?.setBool('yy_remember_account', v);
    if (!v) {
      savedAccount = '';
      await _prefs?.remove('yy_saved_account');
    }
    notifyListeners();
  }

  Future<void> saveAccountName(String account) async {
    savedAccount = rememberAccount ? account.trim() : '';
    if (rememberAccount) {
      await _prefs?.setString('yy_saved_account', savedAccount);
    }
    notifyListeners();
  }

  Future<void> setAutoSave(bool v) async {
    autoSave = v;
    await _prefs?.setBool('yy_auto_save', v);
    notifyListeners();
  }

  /// 同意当前版本的用户协议：写入 shared_preferences `yy_agreement_version` 并通知界面放行。
  Future<void> acceptAgreement() async {
    agreementVersion = kAgreementVersion;
    await _prefs?.setString('yy_agreement_version', kAgreementVersion);
    notifyListeners();
  }

  // ---------------- 应用更新 ----------------
  /// 开关：启动后静默检查更新（默认开启）。
  Future<void> setAutoCheckUpdate(bool v) async {
    autoCheckUpdate = v;
    await _prefs?.setBool('yy_auto_check_update', v);
    if (!v) pendingUpdate = null;
    notifyListeners();
  }

  /// 检查更新：`GET <apiBase>/api/v1/update/latest?platform=android&version=<当前版本>`（登录时带 Bearer）。
  /// 返回后端响应；有更新时记录到 pendingUpdate 供界面显示角标。
  Future<UpdateInfo> checkUpdate() async {
    final version = Uri.encodeQueryComponent(kAppVersion);
    final res = await _request('GET', '/api/v1/update/latest?platform=android&version=$version', auth: true);
    final info = UpdateInfo.fromJson(res, currentVersion: kAppVersion);
    if (info.hasUpdate) {
      pendingUpdate = info;
    } else if (pendingUpdate != null && pendingUpdate!.version == info.version) {
      pendingUpdate = null;
    }
    notifyListeners();
    return info;
  }

  /// 当前是否有强制更新待处理（有 → 必须更新，阻塞正常界面）。
  bool get hasMandatoryUpdate => pendingUpdate != null && pendingUpdate!.hasUpdate && pendingUpdate!.mandatory;

  /// 启动后静默检查：失败不打扰用户；发现新版本只记录到 pendingUpdate（界面用非阻塞提示/角标）。
  /// 强制更新不受「自动检查更新」开关影响（必须被发现）；非强制更新在开关关闭时不提示、不留角标。
  Future<UpdateInfo?> silentCheckUpdate() async {
    try {
      final info = await checkUpdate();
      if (info.hasUpdate && !info.mandatory && !autoCheckUpdate) {
        pendingUpdate = null;
        notifyListeners();
      }
      return info;
    } catch (_) {
      return null;
    }
  }

  void clearPendingUpdate() {
    if (pendingUpdate == null) return;
    pendingUpdate = null;
    notifyListeners();
  }

  void _applyAuthResult(Map<String, dynamic> res) {
    final user = res['user'];
    token = (res['token'] ?? '').toString();
    if (user is Map) {
      username = (user['username'] ?? '').toString();
      email = (user['email'] ?? '').toString();
    }
    guest = false;
  }

  Future<void> login(String account, String password) async {
    final res = await _request('POST', '/api/v1/auth/login', body: {
      'username': account.trim(),
      'password': password,
    });
    _applyAuthResult(res);
    if (rememberAccount) {
      savedAccount = account.trim();
      await _prefs?.setString('yy_saved_account', savedAccount);
    }
    await _persistAuth();
    notifyListeners();
  }

  Future<void> register(String account, String mail, String password) async {
    final res = await _request('POST', '/api/v1/auth/register', body: {
      'username': account.trim(),
      'email': mail.trim(),
      'password': password,
    });
    _applyAuthResult(res);
    if (rememberAccount) {
      savedAccount = account.trim();
      await _prefs?.setString('yy_saved_account', savedAccount);
    }
    await _persistAuth();
    notifyListeners();
  }

  /// 校验本地 token（/api/v1/auth/me）。401 时清理会话；网络错误保持现状。
  Future<void> refreshMe() async {
    if (token.isEmpty) return;
    final t = token;
    try {
      final res = await _request('GET', '/api/v1/auth/me', auth: true);
      if (token != t) return;
      final user = res['user'];
      if (user is Map) {
        username = (user['username'] ?? username).toString();
        email = (user['email'] ?? email).toString();
        await _persistAuth();
        notifyListeners();
      }
    } on ApiException catch (e) {
      if (token == t && e.isAuthError) {
        await _clearSession(keepGuest: false);
      }
    } catch (_) {
      // 离线 / 网络异常：保留本地登录态。
    }
  }

  /// 修改密码：POST /api/v1/auth/change-password（Bearer，body {oldPassword, newPassword}）。
  /// 失败时抛出带后端中文 message 的 ApiException（如“原密码不正确”）。
  Future<void> changePassword(String oldPassword, String newPassword) async {
    if (!loggedIn) throw ApiException(401, 'unauthorized', '请先登录账号');
    await _request('POST', '/api/v1/auth/change-password', auth: true, body: {
      'oldPassword': oldPassword,
      'newPassword': newPassword,
    });
  }

  Future<void> logout() async {
    final t = token;
    if (t.isNotEmpty) {
      try {
        await _request('POST', '/api/v1/auth/logout', auth: true);
      } catch (_) {
        // 退出登录以本地清理为准，服务器不可达也照常退出。
      }
    }
    await _clearSession(keepGuest: false);
  }

  Future<void> _clearSession({required bool keepGuest}) async {
    token = '';
    username = '';
    email = '';
    deviceOnline.clear();
    if (!keepGuest) guest = false;
    await _persistAuth();
    if (_prefs != null) await _prefs!.remove('yy_token');
    notifyListeners();
  }

  /// 跳过登录，以访客身份直接连接设备。
  void skipLogin() {
    guest = true;
    notifyListeners();
  }

  /// 访客 → 回到登录页。
  void leaveGuest() {
    guest = false;
    notifyListeners();
  }

  // ---------------- 设备 ----------------
  Future<List<DeviceInfo>> fetchDevices() async {
    if (!loggedIn) throw ApiException(401, 'unauthorized', '请先登录账号');
    final res = await _request('GET', '/api/v1/devices', auth: true);
    final raw = res['devices'];
    final out = <DeviceInfo>[];
    if (raw is List) {
      for (final e in raw) {
        if (e is Map) {
          final d = DeviceInfo.fromJson(Map<String, dynamic>.from(e));
          if (d.id.isNotEmpty) {
            out.add(d);
            if (d.name.isNotEmpty) deviceNames[d.id] = d.name;
          }
        }
      }
    }
    // 在线/离线只认后端 /api/v1/devices 的 online 字段（后端已与信令状态联动），
    // 更新后通知首页最近连接、设备页刷新标签。
    deviceOnline
      ..clear()
      ..addAll({for (final d in out) d.id: d.online});
    notifyListeners();
    return out;
  }

  /// 静默刷新设备在线状态（失败不抛错、不打扰界面）。
  Future<void> refreshDevicesQuietly() async {
    if (!loggedIn) return;
    try {
      await fetchDevices();
    } catch (_) {
      // 网络失败保留上次在线状态，等下次刷新。
    }
  }

  // ---------------- HTTP ----------------
  /// 通用 JSON 请求：中文错误、超时保护、不卡死。
  static Future<Map<String, dynamic>> httpJson(
    String base,
    String method,
    String path, {
    Map<String, dynamic>? body,
    String? token,
  }) async {
    final client = HttpClient()..connectionTimeout = const Duration(seconds: 10);
    try {
      final uri = Uri.parse('$base$path');
      final req = await client.openUrl(method, uri).timeout(const Duration(seconds: 12));
      req.headers.contentType = ContentType.json;
      req.headers.set(HttpHeaders.acceptHeader, 'application/json');
      if (token != null && token.isNotEmpty) {
        req.headers.set(HttpHeaders.authorizationHeader, 'Bearer $token');
      }
      if (body != null) req.write(jsonEncode(body));
      final resp = await req.close().timeout(const Duration(seconds: 12));
      final text = await utf8.decodeStream(resp).timeout(const Duration(seconds: 15));
      Map<String, dynamic> map = <String, dynamic>{};
      if (text.isNotEmpty) {
        try {
          final decoded = jsonDecode(text);
          if (decoded is Map) map = Map<String, dynamic>.from(decoded);
        } catch (_) {
          // 非 JSON 响应（如网关错误页）按 HTTP 状态处理。
        }
      }
      if (resp.statusCode >= 400) {
        final message = (map['message'] ?? map['error'] ?? '').toString();
        throw ApiException(
          resp.statusCode,
          (map['error'] ?? '').toString(),
          message.isNotEmpty ? message : '服务器返回错误（HTTP ${resp.statusCode}）',
        );
      }
      return map;
    } on ApiException {
      rethrow;
    } on TimeoutException {
      throw ApiException(0, 'timeout', '连接服务器超时，请检查网络或服务器地址');
    } on SocketException {
      throw ApiException(0, 'network', '无法连接服务器，请检查网络或服务器地址');
    } on HandshakeException {
      throw ApiException(0, 'tls', '安全连接失败，请检查服务器地址或证书');
    } on HttpException catch (e) {
      throw ApiException(0, 'http', '网络请求失败：${e.message}');
    } on FormatException {
      throw ApiException(0, 'format', '服务器地址不正确');
    } catch (e) {
      throw ApiException(0, 'unknown', '网络请求失败：$e');
    } finally {
      client.close(force: true);
    }
  }

  Future<Map<String, dynamic>> _request(String method, String path, {Map<String, dynamic>? body, bool auth = false}) async {
    return httpJson(apiBase, method, path, body: body, token: auth ? token : null);
  }
}
