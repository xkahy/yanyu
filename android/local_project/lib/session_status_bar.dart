// 1.5.50 会话页顶部状态栏重设计（设计稿 ui/session_statusbar_redesign.png）：
//   · 主栏：品牌标 → 状态胶囊 → 路由标签 → 延迟 → 主画质胶囊 → 通道标签 → 工具托盘（旋转/键盘·文本/区域/[游戏]/窗口）
//           + 更多 ⋯ + 独立红色断开；
//   · 第二行遥测 ribbon：H.264 / 目标 / 实际 / 抖动 / 丢包 / 码率 chips + 「详情 ⌄」折叠（默认折叠）；
//   · 窄屏（<600dp）：隐藏品牌标、主栏折成两行、遥测 ribbon 横向滚动。
// 本文件承载纯函数 view-model（可单测）+ 新状态栏 Widget；main.dart 的 SessionTopBar 负责旧字段映射与兼容调用。
import 'dart:ui' show FontFeature;

import 'package:flutter/material.dart';

/// 设计 token（与 ui/build_session_statusbar.py 的 C 表一致）。
class SessionStatusTokens {
  SessionStatusTokens._();

  // 背景渐变 / 玻璃栏 / 描边 / 文字
  static const Color bgTop = Color(0xFF05070F);
  static const Color bgBottom = Color(0xFF0A0F1E);
  static const Color glass = Color(0xA8121832); // #121832 约 66%
  static const Color glassBorder = Color(0x33B8C2FF); // rgba(184,194,255,.20)
  static const Color text = Color(0xFFF4F7FF);
  static const Color sub = Color(0xFFAAB6D2);
  static const Color muted = Color(0xFF7E8BA8);
  static const Color disabled = Color(0xFF68738E);

  // 状态 / 通道 / 主色
  static const Color connected = Color(0xFF3EE6AD);
  static const Color connectedHi = Color(0xFF7CF4CE);
  static const Color connecting = Color(0xFFFFB454);
  static const Color fallbackHi = Color(0xFFFFD49A);
  static const Color purple = Color(0xFF5B4BD7);
  static const Color purpleHi = Color(0xFF7C6CFF);
  static const Color blue = Color(0xFF2F66D9);
  static const Color blueHi = Color(0xFF568CFF);
  static const Color cyan = Color(0xFF55D6FF);
  static const Color danger = Color(0xFFFF6B7A);
  static const Color dangerHi = Color(0xFFFFC0C7);
  static const Color routeText = Color(0xFFDCD7FF);
  static const Color chipText = Color(0xFFE0E8F8);
  static const Color chipLabel = Color(0xFF8996B4);
  static const Color singleChipText = Color(0xFFCAD5EA);
  static const Color detailText = Color(0xFFDDD8FF);

  // 圆角：34 / 32 / 24 / 18
  static const double radiusOuter = 34;
  static const double radiusCard = 32;
  static const double radiusBar = 24;
  static const double radiusPill = 18;

  /// 状态栏设计断点：< 600dp 走窄屏紧凑布局。
  static const double narrowBreakpoint = 600;

  /// 遥测 ribbon 里未测值的统一占位。
  static const String unmeasured = '—';

  /// 连接中 / 回退时遥测首项。
  static const String fallbackNotice = '连接回退';

  /// 数字使用等宽数字（tabular figures）。
  static const List<FontFeature> tabular = [FontFeature.tabularFigures()];
}

/// 遥测 chip 类型：单值 / label:value / 警示 / 详情折叠按钮。
enum SessionChipKind { single, kv, warn, detail }

/// 一个遥测 chip 的纯数据（文案 + 颜色，可单测）。
class SessionStatusChip {
  const SessionStatusChip({
    required this.kind,
    this.label = '',
    this.value = '',
    this.color = SessionStatusTokens.chipText,
    this.icon = '',
    this.id = '',
  });

  final SessionChipKind kind;
  final String label;
  final String value;
  final Color color;

  /// 'warn' / 'detail' 的前置图标语义（'warning' / 'chevron'）。
  final String icon;

  /// 稳定标识（测试/Key 用）：h264 / target / actual / jitter / loss / bitrate / detail / fallback / spec。
  final String id;

  /// 完整展示文案（kv 为「label value」）。
  String get text => kind == SessionChipKind.kv ? '$label $value' : value;
}

/// 详情展开后的次要数据项。
class SessionDetailItem {
  const SessionDetailItem(this.label, this.value);
  final String label;
  final String value;
}

/// 结构化遥测输入（由 main.dart 的现有字段映射而来）。
class SessionTelemetry {
  const SessionTelemetry({
    this.codec = 'H.264',
    this.targetFps = 0,
    this.actualFpsText = '',
    this.jitterMs,
    this.lossPct,
    this.mbps,
    this.fpsLowHint = false,
    this.resolution = '',
    this.qualityChip = '',
    this.qualityFull = '',
    this.spec = '',
  });

  final String codec;
  final int targetFps;
  final String actualFpsText;
  final double? jitterMs;
  final double? lossPct;
  final double? mbps;
  final bool fpsLowHint;
  final String resolution;
  final String qualityChip;
  final String qualityFull;
  final String spec;
}

/// 状态栏输入（现有字段的全部映射）。
class SessionStatusInput {
  const SessionStatusInput({
    required this.connected,
    this.noFrameWarning = false,
    this.status = '',
    this.transport = '-',
    this.latencyText = '',
    this.latencyHigh = false,
    this.fallback = false,
    this.qualityLabel = '',
    this.videoChannelChip = '',
    this.spec = '',
    this.telemetry,
    this.gameActive = false,
    this.width = 800,
  });

  final bool connected;
  final bool noFrameWarning;
  final String status;
  final String transport;
  final String latencyText;
  final bool latencyHigh;

  /// 连接回退状态。
  final bool fallback;

  /// 画质档位（如「自动 · 1080P 60」「1080P 60」）。
  final String qualityLabel;

  /// 1.5.8 视频通道独立 chip 文案。
  final String videoChannelChip;

  /// 旧规格行全文（legacy 调用 / 详情兜底）。
  final String spec;

  /// 非空 → 新设计结构化遥测；为空 → legacy 调用方（旧测试 / 旧构造），仍用旧规格行兜底。
  final SessionTelemetry? telemetry;
  final bool gameActive;

  /// 状态栏可用宽度（dp）；<600 → 窄屏布局。
  final double width;
}

/// 状态栏 view-model（纯数据，无 BuildContext）。
class SessionStatusView {
  const SessionStatusView({
    required this.connected,
    required this.fallback,
    required this.narrow,
    required this.statusText,
    required this.statusColor,
    required this.statusTextColor,
    required this.routeText,
    required this.routeRelay,
    required this.routeLan,
    required this.routeColor,
    required this.latencyText,
    required this.latencyKnown,
    required this.latencyHigh,
    required this.latencyColor,
    required this.qualityMain,
    required this.qualityFps,
    required this.qualityAuto,
    required this.qualityFull,
    required this.channelText,
    required this.channelWarn,
    required this.channelColor,
    required this.chips,
    required this.details,
    required this.showBrand,
    required this.tools,
    required this.showGameTool,
    required this.ribbonScrollable,
  });

  /// 绿色「已连接」（connected && !noFrameWarning && !fallback）。
  final bool connected;
  final bool fallback;
  final bool narrow;

  final String statusText;
  final Color statusColor;
  final Color statusTextColor;

  /// 路由标签：直连 P2P / 中继 TURN / 局域网 LAN；未知为空。
  final String routeText;
  final bool routeRelay;
  final bool routeLan;
  final Color routeColor;

  final String latencyText;
  final bool latencyKnown;
  final bool latencyHigh;
  final Color latencyColor;

  final String qualityMain; // 1080P
  final String qualityFps; // · 60 fps
  final bool qualityAuto;
  final String qualityFull;

  final String channelText; // WebRTC
  final bool channelWarn;
  final Color channelColor;

  final List<SessionStatusChip> chips;
  final List<SessionDetailItem> details;

  final bool showBrand;

  /// 工具托盘可见工具（顺序固定：旋转 / 键盘/文本 / 区域 / [游戏] / 窗口）。
  final List<String> tools;
  final bool showGameTool;
  final bool ribbonScrollable;

  bool hasChip(String id) => chips.any((c) => c.id == id);
  SessionStatusChip? chipById(String id) {
    for (final c in chips) {
      if (c.id == id) return c;
    }
    return null;
  }
}

final RegExp _resRe = RegExp(r'(\d{3,4}\s*[pPkK])');
final RegExp _fpsRe = RegExp(r'(\d{2,3})');

/// 「自动 · 1080P 60」→ main=1080P / fps=· 60 fps / auto=true；无法解析时保留原文。
({String main, String fps, bool auto}) parseQualityPill(String raw) {
  var s = raw.trim();
  final auto = s.startsWith('自动');
  s = s.replaceAll('自动', '').replaceAll('·', ' ').replaceAll('•', ' ').trim();
  s = s.replaceAll(RegExp(r'\s+'), ' ');
  if (s.isEmpty) return (main: '--', fps: '', auto: auto);
  final rm = _resRe.firstMatch(s);
  String main;
  String rest;
  if (rm != null) {
    main = rm.group(1)!.replaceAll(RegExp(r'\s+'), '').toUpperCase();
    rest = s.replaceRange(rm.start, rm.end, ' ').trim();
  } else {
    final toks = s.split(' ').where((e) => e.isNotEmpty).toList();
    main = toks.isEmpty ? '--' : toks.first;
    rest = toks.length > 1 ? toks.sublist(1).join(' ') : '';
  }
  final fm = _fpsRe.firstMatch(rest);
  if (fm == null) return (main: main, fps: '', auto: auto);
  return (main: main, fps: '· ${fm.group(1)} fps', auto: auto);
}

/// 延迟文案 → '— ms'（未测 / 连接中 / 回退）或 '35 ms'。
String latencyPillValue({
  required bool connected,
  required bool fallback,
  required String latencyText,
}) {
  var raw = latencyText.trim();
  if (raw.startsWith('延迟')) raw = raw.substring(2).trim();
  final unmeasured = raw.isEmpty || raw == '--' || raw.startsWith('—') || raw.startsWith('-') || raw == 'ms';
  if (!connected || fallback || unmeasured) return '— ms';
  return raw;
}

/// 路由：现有 transport（直连 (P2P) / 中继 (TURN) / 局域网 (LAN)）→ 新路由标签。
String routePillLabel(String transport, {bool legacy = false}) {
  final raw = transport.trim();
  if (raw.isEmpty || raw == '-') return '';
  if (legacy) return raw;
  final up = raw.toUpperCase();
  if (raw.contains('中继') || up.contains('TURN')) return '中继 TURN';
  if (raw.contains('局域网') || up.contains('LAN')) return '局域网 LAN';
  return '直连 P2P';
}

/// 通道标签。
String channelPillLabel({required bool fallback, required String legacyChip}) {
  return 'WebRTC';
}

String _actualFpsValue(String raw) {
  final t = raw.trim();
  if (t.isEmpty || t == '--' || t.startsWith('—')) return SessionStatusTokens.unmeasured;
  final m = RegExp(r'(\d+(?:\.\d+)?)').firstMatch(t);
  if (m == null) return t;
  return '${m.group(1)} fps';
}

double? _parseActualFps(String raw) {
  final m = RegExp(r'(\d+(?:\.\d+)?)').firstMatch(raw);
  return m == null ? null : double.tryParse(m.group(1)!);
}

/// 核心纯函数：现有字段 → 新状态栏 view-model。
SessionStatusView buildSessionStatusView(SessionStatusInput input) {
  final t = input.telemetry;
  final legacy = t == null;
  final narrow = input.width < SessionStatusTokens.narrowBreakpoint;
  final green = input.connected && !input.noFrameWarning && !input.fallback;

  // 状态胶囊
  final statusText = (input.connected && !input.noFrameWarning) ? '已连接' : (input.status.trim().isEmpty ? '未连接' : input.status.trim());
  final statusColor = green ? SessionStatusTokens.connected : SessionStatusTokens.connecting;
  final statusTextColor = green ? SessionStatusTokens.connectedHi : SessionStatusTokens.fallbackHi;

  // 路由标签
  final routeText = routePillLabel(input.transport, legacy: legacy);
  final up = input.transport.toUpperCase();
  final routeRelay = routeText.contains('中继') || up.contains('TURN');
  final routeLan = routeText.contains('局域网') || up.contains('LAN');
  final routeColor = routeRelay
      ? SessionStatusTokens.blueHi
      : routeLan
          ? SessionStatusTokens.cyan
          : SessionStatusTokens.purpleHi;

  // 延迟
  final latText = latencyPillValue(connected: input.connected, fallback: input.fallback, latencyText: input.latencyText);
  final latKnown = latText != '— ms';
  final latColor = !latKnown
      ? SessionStatusTokens.disabled
      : input.latencyHigh
          ? SessionStatusTokens.connecting
          : SessionStatusTokens.text;

  // 画质
  final q = parseQualityPill(input.qualityLabel);
  final qualityFull = t?.qualityFull ?? t?.qualityChip ?? '';

  // 通道
  final channelText = channelPillLabel(fallback: input.fallback, legacyChip: input.videoChannelChip);
  final channelWarn = input.fallback;
  final channelColor = channelWarn
      ? SessionStatusTokens.connecting
      : SessionStatusTokens.blueHi;

  // 遥测
  final measured = input.connected && !input.fallback && !input.noFrameWarning;
  final chips = <SessionStatusChip>[];
  final details = <SessionDetailItem>[];

  if (legacy) {
    // 旧调用方：只给 spec 字符串 → 单 chip 展示全部规格（保持旧测试/旧信息不丢）。
    final spec = input.spec.trim();
    if (spec.isNotEmpty) {
      chips.add(SessionStatusChip(kind: SessionChipKind.single, value: spec, color: SessionStatusTokens.singleChipText, id: 'spec'));
    }
  } else {
    if (!green) {
      chips.add(const SessionStatusChip(
        kind: SessionChipKind.warn,
        value: SessionStatusTokens.fallbackNotice,
        color: SessionStatusTokens.fallbackHi,
        icon: 'warning',
        id: 'fallback',
      ));
    }
    final codec = t.codec.trim().isEmpty ? 'H.264' : t.codec.trim();
    chips.add(SessionStatusChip(kind: SessionChipKind.single, value: codec, color: SessionStatusTokens.singleChipText, id: 'h264'));

    final targetText = t.targetFps > 0 ? '${t.targetFps} fps' : SessionStatusTokens.unmeasured;
    chips.add(SessionStatusChip(kind: SessionChipKind.kv, label: '目标', value: targetText, color: SessionStatusTokens.chipText, id: 'target'));

    final actualText = measured ? _actualFpsValue(t.actualFpsText) : SessionStatusTokens.unmeasured;
    final actualVal = measured ? _parseActualFps(t.actualFpsText) : null;
    final actualGood = actualVal != null && t.targetFps > 0 && actualVal >= t.targetFps * 0.9;
    chips.add(SessionStatusChip(
      kind: SessionChipKind.kv,
      label: '实际',
      value: actualText,
      color: actualText == SessionStatusTokens.unmeasured
          ? SessionStatusTokens.disabled
          : (actualGood ? SessionStatusTokens.connectedHi : SessionStatusTokens.chipText),
      id: 'actual',
    ));

    final jitterText = (measured && t.jitterMs != null) ? '${t.jitterMs!.round()} ms' : SessionStatusTokens.unmeasured;
    chips.add(SessionStatusChip(
      kind: SessionChipKind.kv,
      label: '抖动',
      value: jitterText,
      color: jitterText == SessionStatusTokens.unmeasured ? SessionStatusTokens.disabled : SessionStatusTokens.chipText,
      id: 'jitter',
    ));

    final lossText = (measured && t.lossPct != null) ? '${(t.lossPct! <= 0 ? 0.0 : t.lossPct!).toStringAsFixed(1)}%' : SessionStatusTokens.unmeasured;
    chips.add(SessionStatusChip(
      kind: SessionChipKind.kv,
      label: '丢包',
      value: lossText,
      color: lossText == SessionStatusTokens.unmeasured
          ? SessionStatusTokens.disabled
          : ((t.lossPct ?? 1) <= 0 ? SessionStatusTokens.connectedHi : SessionStatusTokens.chipText),
      id: 'loss',
    ));

    final mbpsText = (measured && t.mbps != null) ? '${t.mbps!.toStringAsFixed(1)} Mbps' : SessionStatusTokens.unmeasured;
    chips.add(SessionStatusChip(
      kind: SessionChipKind.kv,
      label: '码率',
      value: mbpsText,
      color: mbpsText == SessionStatusTokens.unmeasured ? SessionStatusTokens.disabled : SessionStatusTokens.chipText,
      id: 'bitrate',
    ));

    // 详情（默认折叠）：分辨率 / 画质摘要 / 目标·实际 / 抖动 / 丢包 / 码率 / 低帧提示 / 旧规格行
    final res = t.resolution.trim().isEmpty ? '--' : t.resolution.trim();
    details.add(SessionDetailItem('分辨率', res));
    if (t.qualityChip.trim().isNotEmpty) details.add(SessionDetailItem('画质', t.qualityChip.trim()));
    if (t.qualityFull.trim().isNotEmpty) details.add(SessionDetailItem('完整画质', t.qualityFull.trim()));
    details.add(SessionDetailItem('帧率', '目标 ${t.targetFps > 0 ? t.targetFps : '--'} · 实际 $actualText'));
    details.add(SessionDetailItem('抖动', jitterText));
    details.add(SessionDetailItem('丢包', lossText));
    details.add(SessionDetailItem('码率', mbpsText));
    if (t.fpsLowHint) {
      details.add(SessionDetailItem('低帧', '实际仅 ${t.actualFpsText.isEmpty ? '--' : t.actualFpsText} · 受采集/编码/带宽限制'));
    }
    if (t.spec.trim().isNotEmpty) details.add(SessionDetailItem('规格', t.spec.trim()));

    chips.add(const SessionStatusChip(
      kind: SessionChipKind.detail,
      value: '详情',
      color: SessionStatusTokens.detailText,
      icon: 'chevron',
      id: 'detail',
    ));
  }

  // 工具托盘：正常模式不显示「游戏」（仅游戏模式内显示用于退出/切换）。
  final tools = <String>[
    '旋转',
    '键盘/文本',
    '区域',
    if (input.gameActive) '游戏',
    '窗口',
  ];

  return SessionStatusView(
    connected: green,
    fallback: input.fallback,
    narrow: narrow,
    statusText: statusText,
    statusColor: statusColor,
    statusTextColor: statusTextColor,
    routeText: routeText,
    routeRelay: routeRelay,
    routeLan: routeLan,
    routeColor: routeColor,
    latencyText: latText,
    latencyKnown: latKnown,
    latencyHigh: input.latencyHigh,
    latencyColor: latColor,
    qualityMain: q.main,
    qualityFps: q.fps,
    qualityAuto: q.auto,
    qualityFull: qualityFull,
    channelText: channelText,
    channelWarn: channelWarn,
    channelColor: channelColor,
    chips: chips,
    details: details,
    showBrand: !narrow,
    tools: tools,
    showGameTool: input.gameActive,
    ribbonScrollable: narrow,
  );
}

// ------------------------------------------------------------------ Widget

/// 1.5.50 新状态栏（设计稿）。无状态回调由调用方注入；详情折叠为内部状态（默认折叠）。
class SessionStatusBar extends StatefulWidget {
  const SessionStatusBar({
    super.key,
    required this.view,
    required this.onRotate,
    required this.onKeyboardTap,
    required this.onRegionTap,
    required this.onGameTap,
    required this.onWinTap,
    required this.onZoomReset,
    required this.onCollapse,
    required this.onDisconnect,
    required this.onQualityTap,
    required this.onLatencyTap,
    required this.onMoreAction,
    this.zoom = 1,
    this.isLandscape = false,
    this.panelOpen = false,
    this.regionActive = false,
    this.gameActive = false,
    this.winActive = false,
    this.showNetPanel = false,
  });

  final SessionStatusView view;
  final VoidCallback onRotate;
  final VoidCallback onKeyboardTap;
  final VoidCallback onRegionTap;
  final VoidCallback onGameTap;
  final VoidCallback onWinTap;
  final VoidCallback onZoomReset;
  final VoidCallback onCollapse;
  final VoidCallback onDisconnect;
  final VoidCallback onQualityTap;
  final VoidCallback onLatencyTap;

  /// 更多菜单动作：'collapse' 收起工具栏 / 'zoom' 缩放复位 / 'net' 网络详情。
  final ValueChanged<String> onMoreAction;

  final double zoom;
  final bool isLandscape;
  final bool panelOpen;
  final bool regionActive;
  final bool gameActive;
  final bool winActive;
  final bool showNetPanel;

  @override
  State<SessionStatusBar> createState() => _SessionStatusBarState();
}

class _SessionStatusBarState extends State<SessionStatusBar> {
  bool _moreOpen = false;

  @override
  Widget build(BuildContext context) {
    final v = widget.view;
    final zoomed = widget.zoom > 1.001;
    return Listener(
      behavior: HitTestBehavior.opaque,
      child: Container(
        key: const ValueKey('session-status-bar'),
        padding: const EdgeInsets.all(4),
        decoration: BoxDecoration(
          gradient: const LinearGradient(
            begin: Alignment.topCenter,
            end: Alignment.bottomCenter,
            colors: [SessionStatusTokens.bgTop, SessionStatusTokens.bgBottom],
          ),
          borderRadius: BorderRadius.circular(SessionStatusTokens.radiusBar),
          border: Border.all(color: SessionStatusTokens.glassBorder),
          boxShadow: const [BoxShadow(color: Color(0x5C05070F), blurRadius: 28, offset: Offset(0, 10))],
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            // ---------------- 主栏（玻璃）
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 3),
              decoration: BoxDecoration(
                color: SessionStatusTokens.glass,
                borderRadius: BorderRadius.circular(SessionStatusTokens.radiusPill),
                border: Border.all(color: SessionStatusTokens.glassBorder),
              ),
              child: v.narrow ? _buildNarrow(v, zoomed) : _buildWide(v, zoomed),
            ),
            // ---------------- 更多菜单（内联小行，不弹遮罩）
            if (_moreOpen) ...[
              const SizedBox(height: 3),
              _moreRow(),
            ],
            // 1.5.50：顶栏不再显示遥测 ribbon（目标/实际 fps、抖动、丢包、码率）与详情面板；
            // 帧率+延迟改为视频左上角「fps · ms」黑色小字悬浮（见 main.dart chrome()）。
          ],
        ),
      ),
    );
  }

  Widget _buildWide(SessionStatusView v, bool zoomed) {
    return Row(
      children: [
        if (v.showBrand) ...[
          _brandMark(),
          const SizedBox(width: 5),
        ],
        Flexible(
          child: SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: Row(mainAxisSize: MainAxisSize.min, children: _leftPills(v)),
          ),
        ),
        const SizedBox(width: 4),
        _rightTools(v, zoomed),
      ],
    );
  }

  Widget _buildNarrow(SessionStatusView v, bool zoomed) {
    // 窄屏：隐藏品牌标 → 第一行（状态/路由/延迟/画质/通道）横向滚动，第二行（工具托盘+更多+断开）横向滚动。
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        SizedBox(
          height: 24,
          child: SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: Row(mainAxisSize: MainAxisSize.min, children: _leftPills(v)),
          ),
        ),
        const SizedBox(height: 2),
        SizedBox(height: 40, child: _rightTools(v, zoomed, scrollable: true)),
      ],
    );
  }

  List<Widget> _leftPills(SessionStatusView v) {
    // 1.5.50：延迟/帧率不再放顶栏（改到视频画面左上角「fps · ms」黑色小字悬浮）
    return [
      _statusPill(v),
      if (v.routeText.isNotEmpty) ...[const SizedBox(width: 4), _routePill(v)],
      const SizedBox(width: 4),
      _qualityPill(v),
      const SizedBox(width: 4),
      _channelPill(v),
    ];
  }

  // ------------------------------------------------------------------ 主栏元素

  Widget _brandMark() {
    return Container(
      key: const ValueKey('status-brand-mark'),
      width: 20,
      height: 20,
      alignment: Alignment.center,
      decoration: BoxDecoration(
        gradient: const LinearGradient(colors: [SessionStatusTokens.purpleHi, SessionStatusTokens.blue]),
        borderRadius: BorderRadius.circular(7),
        border: Border.all(color: const Color(0x4DACA4FF)),
      ),
      child: const Text('Y', style: TextStyle(fontSize: 11, fontWeight: FontWeight.w900, color: Colors.white, height: 1.0)),
    );
  }

  Widget _statusPill(SessionStatusView v) {
    final accent = v.statusColor;
    return Container(
      key: const ValueKey('status-connection-pill'),
      height: 24,
      padding: const EdgeInsets.symmetric(horizontal: 8),
      decoration: BoxDecoration(
        gradient: LinearGradient(colors: [accent.withValues(alpha: 0.14), accent.withValues(alpha: 0.08)]),
        borderRadius: BorderRadius.circular(SessionStatusTokens.radiusPill),
        border: Border.all(color: accent.withValues(alpha: 0.38)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Container(
            width: 5,
            height: 5,
            decoration: BoxDecoration(
              shape: BoxShape.circle,
              color: accent,
              boxShadow: [BoxShadow(color: accent.withValues(alpha: 0.45), blurRadius: 5, spreadRadius: 1)],
            ),
          ),
          const SizedBox(width: 4),
          Text(
            v.statusText,
            maxLines: 1,
            style: TextStyle(fontSize: 10.5, fontWeight: FontWeight.w800, color: v.statusTextColor, height: 1.1),
          ),
        ],
      ),
    );
  }

  Widget _routePill(SessionStatusView v) {
    final c = v.routeColor;
    return Container(
      key: const ValueKey('status-route-pill'),
      height: 22,
      padding: const EdgeInsets.symmetric(horizontal: 7),
      decoration: BoxDecoration(
        gradient: LinearGradient(colors: [c.withValues(alpha: 0.14), SessionStatusTokens.blue.withValues(alpha: 0.10)]),
        borderRadius: BorderRadius.circular(SessionStatusTokens.radiusPill),
        border: Border.all(color: c.withValues(alpha: 0.38)),
      ),
      child: Center(
        widthFactor: 1,
        child: Text(
          v.routeText,
          maxLines: 1,
          style: const TextStyle(fontSize: 9.5, fontWeight: FontWeight.w800, color: SessionStatusTokens.routeText, height: 1.1),
        ),
      ),
    );
  }

  Widget _qualityPill(SessionStatusView v) {
    return Tooltip(
      message: '画质设置',
      child: GestureDetector(
        key: const ValueKey('status-quality-pill'),
        behavior: HitTestBehavior.opaque,
        onTap: widget.onQualityTap,
        child: Container(
          height: 24,
          padding: const EdgeInsets.symmetric(horizontal: 8),
          decoration: BoxDecoration(
            gradient: LinearGradient(colors: [
              SessionStatusTokens.purple.withValues(alpha: 0.86),
              SessionStatusTokens.purpleHi.withValues(alpha: 0.72),
              SessionStatusTokens.blue.withValues(alpha: 0.72),
            ]),
            borderRadius: BorderRadius.circular(SessionStatusTokens.radiusPill),
            border: Border.all(color: const Color(0x66ACA4FF)),
            boxShadow: const [BoxShadow(color: Color(0x4D2E22A0), blurRadius: 10, offset: Offset(0, 4))],
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              const Icon(Icons.monitor_rounded, size: 11, color: Color(0xFFF0ECFF)),
              const SizedBox(width: 4),
              if (v.qualityAuto) ...[
                const Text('自动', style: TextStyle(fontSize: 7.5, fontWeight: FontWeight.w700, color: Color(0xCCD9D4FF), height: 1.1)),
                const SizedBox(width: 3),
              ],
              Text(
                v.qualityMain,
                style: const TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.w900,
                  color: Color(0xFFFAFAFF),
                  height: 1.05,
                  fontFeatures: SessionStatusTokens.tabular,
                ),
              ),
              // 1.5.50：帧率不再放顶栏（画质胶囊只显示分辨率/自动）
            ],
          ),
        ),
      ),
    );
  }

  Widget _channelPill(SessionStatusView v) {
    final c = v.channelColor;
    return Container(
      key: const ValueKey('video-channel-chip'),
      height: 22,
      padding: const EdgeInsets.symmetric(horizontal: 7),
      decoration: BoxDecoration(
        gradient: LinearGradient(colors: [c.withValues(alpha: 0.13), (v.channelWarn ? SessionStatusTokens.connecting : SessionStatusTokens.blue).withValues(alpha: 0.09)]),
        borderRadius: BorderRadius.circular(SessionStatusTokens.radiusPill),
        border: Border.all(color: c.withValues(alpha: 0.36)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(
            v.channelWarn ? Icons.warning_amber_rounded : Icons.bolt_rounded,
            size: 10,
            color: c,
          ),
          const SizedBox(width: 3),
          Text(
            v.channelText,
            maxLines: 1,
            style: TextStyle(fontSize: 9.5, fontWeight: FontWeight.w800, color: v.channelWarn ? SessionStatusTokens.fallbackHi : const Color(0xFFCBF1FF), height: 1.1),
          ),
        ],
      ),
    );
  }

  // ------------------------------------------------------------------ 工具托盘 + 更多 + 断开

  IconData _toolIcon(String label) {
    switch (label) {
      case '旋转':
        return Icons.screen_rotation_rounded;
      case '键盘/文本':
        return Icons.keyboard_alt_outlined;
      case '区域':
        return Icons.crop_free_rounded;
      case '游戏':
        return Icons.sports_esports_outlined;
      case '窗口':
        return Icons.web_asset_outlined;
      case '缩放复位':
        return Icons.fit_screen_rounded;
      default:
        return Icons.tune_rounded;
    }
  }

  VoidCallback? _toolAction(String label) {
    switch (label) {
      case '旋转':
        return widget.onRotate;
      case '键盘/文本':
        return widget.onKeyboardTap;
      case '区域':
        return widget.onRegionTap;
      case '游戏':
        return widget.onGameTap;
      case '窗口':
        return widget.onWinTap;
      default:
        return null;
    }
  }

  bool _toolActive(String label) {
    switch (label) {
      case '旋转':
        return widget.isLandscape;
      case '键盘/文本':
        return widget.panelOpen;
      case '区域':
        return widget.regionActive;
      case '游戏':
        return widget.gameActive;
      case '窗口':
        return widget.winActive;
      default:
        return false;
    }
  }

  Widget _trayButton(String label, {bool zoomPill = false}) {
    final cb = _toolAction(label);
    final active = _toolActive(label);
    final enabled = cb != null;
    final fg = active ? const Color(0xFFF1EEFF) : const Color(0xFFE4EAFA);
    final child = Tooltip(
      message: label,
      child: GestureDetector(
        key: ValueKey('status-tool-$label'),
        behavior: HitTestBehavior.opaque,
        onTap: cb,
        child: Opacity(
          opacity: enabled ? 1.0 : 0.55,
          child: Container(
            height: 24,
            constraints: const BoxConstraints(minWidth: 24),
            padding: EdgeInsets.symmetric(horizontal: zoomPill ? 5 : 0),
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: active ? const Color(0x526C5CE7) : const Color(0x0FFFFFFF),
              borderRadius: BorderRadius.circular(9),
              border: Border.all(color: active ? const Color(0x70A099FF) : const Color(0x1AF4F7FF)),
            ),
            child: zoomPill
                ? Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      const Icon(Icons.fit_screen_rounded, size: 11, color: Color(0xFFE4EAFA)),
                      const SizedBox(width: 2),
                      Text('${(widget.zoom * 100).round()}%', style: const TextStyle(fontSize: 8.5, fontWeight: FontWeight.w700, color: Color(0xFFE4EAFA), height: 1.1)),
                    ],
                  )
                : Icon(_toolIcon(label), size: 13, color: fg),
          ),
        ),
      ),
    );
    return child;
  }

  /// 1.5.50：常显「收起工具栏」按钮（向上箭头，可点区域 40×40dp，语义/提示「收起工具栏」）。
  /// 之前收起只藏在「⋯」→「收起工具栏」里太隐蔽；现在作为主入口常驻在「⋯」与「断开」之间，宽窄屏都在工具行内。
  Widget _collapseButton() {
    return Tooltip(
      message: '收起工具栏',
      child: Semantics(
        button: true,
        label: '收起工具栏',
        child: GestureDetector(
          key: const ValueKey('status-collapse-button'),
          behavior: HitTestBehavior.opaque,
          onTap: widget.onCollapse,
          child: SizedBox(
            width: 40,
            height: 40,
            child: Center(
              child: Container(
                width: 26,
                height: 26,
                alignment: Alignment.center,
                decoration: BoxDecoration(
                  color: const Color(0x0FFFFFFF),
                  borderRadius: BorderRadius.circular(9),
                  border: Border.all(color: const Color(0x1AF4F7FF)),
                ),
                child: const Icon(Icons.keyboard_arrow_up_rounded, size: 17, color: Color(0xFFE4EAFA)),
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _rightTools(SessionStatusView v, bool zoomed, {bool scrollable = false}) {
    final row = Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        // 工具托盘
        Container(
          key: const ValueKey('status-tool-tray'),
          height: 26,
          padding: const EdgeInsets.symmetric(horizontal: 2),
          decoration: BoxDecoration(
            color: const Color(0x0FFFFFFF),
            borderRadius: BorderRadius.circular(SessionStatusTokens.radiusPill),
            border: Border.all(color: const Color(0x1AF4F7FF)),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              for (final label in v.tools) _trayButton(label),
              if (zoomed) _trayButton('缩放复位', zoomPill: true),
            ],
          ),
        ),
        const SizedBox(width: 4),
        // 更多 ⋯
        Tooltip(
          message: '更多',
          child: GestureDetector(
            key: const ValueKey('status-more-button'),
            behavior: HitTestBehavior.opaque,
            onTap: () => setState(() => _moreOpen = !_moreOpen),
            child: Container(
              width: 26,
              height: 26,
              alignment: Alignment.center,
              decoration: BoxDecoration(
                color: _moreOpen ? const Color(0x3D6C5CE7) : const Color(0x0FFFFFFF),
                borderRadius: BorderRadius.circular(9),
                border: Border.all(color: _moreOpen ? const Color(0x70A099FF) : const Color(0x1AF4F7FF)),
              ),
              child: Icon(_moreOpen ? Icons.keyboard_arrow_up_rounded : Icons.more_horiz_rounded, size: 15, color: const Color(0xFFE4EAFA)),
            ),
          ),
        ),
        const SizedBox(width: 4),
        // 1.5.50：常显「收起工具栏」按钮（向上箭头，主入口；「⋯」里的收起项保留兼容）
        _collapseButton(),
        const SizedBox(width: 4),
        // 独立红色断开
        GestureDetector(
          key: const ValueKey('status-disconnect'),
          behavior: HitTestBehavior.opaque,
          onTap: widget.onDisconnect,
          child: Container(
            height: 26,
            padding: const EdgeInsets.symmetric(horizontal: 8),
            decoration: BoxDecoration(
              gradient: LinearGradient(colors: [SessionStatusTokens.danger.withValues(alpha: 0.22), SessionStatusTokens.danger.withValues(alpha: 0.12)]),
              borderRadius: BorderRadius.circular(SessionStatusTokens.radiusPill),
              border: Border.all(color: SessionStatusTokens.danger.withValues(alpha: 0.36)),
            ),
            child: const Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Icon(Icons.power_settings_new_rounded, size: 11, color: Color(0xFFFFB2BA)),
                SizedBox(width: 3),
                Text('断开', style: TextStyle(fontSize: 9.5, fontWeight: FontWeight.w800, color: SessionStatusTokens.dangerHi, height: 1.1)),
              ],
            ),
          ),
        ),
      ],
    );
    if (!scrollable) return row;
    return SingleChildScrollView(scrollDirection: Axis.horizontal, child: row);
  }

  Widget _moreRow() {
    final zoomed = widget.zoom > 1.001;
    Widget item(String id, String label, bool active) {
      return GestureDetector(
        key: ValueKey('status-more-$id'),
        behavior: HitTestBehavior.opaque,
        onTap: () {
          setState(() => _moreOpen = false);
          widget.onMoreAction(id);
        },
        child: Container(
          height: 22,
          padding: const EdgeInsets.symmetric(horizontal: 8),
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: active ? const Color(0x3D6C5CE7) : const Color(0x0FFFFFFF),
            borderRadius: BorderRadius.circular(SessionStatusTokens.radiusPill),
            border: Border.all(color: active ? const Color(0x70A099FF) : const Color(0x1AF4F7FF)),
          ),
          child: Text(label, style: const TextStyle(fontSize: 9, fontWeight: FontWeight.w700, color: Color(0xFFE4EAFA), height: 1.1)),
        ),
      );
    }

    return SizedBox(
      height: 22,
      child: SingleChildScrollView(
        scrollDirection: Axis.horizontal,
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            // 1.5.50：原右下角浮动的「摇杆设置」「布局编辑」入口收进「更多」，游戏模式才显示，不再遮住 A/B/X 键
            if (widget.gameActive) ...[
              item('gameSettings', '摇杆设置', false),
              const SizedBox(width: 4),
              item('editLayout', '布局编辑', false),
              const SizedBox(width: 4),
            ],
            if (zoomed) ...[item('zoom', '1:1 缩放复位', false), const SizedBox(width: 4)],
            item('net', widget.showNetPanel ? '收起网络详情' : '网络详情', widget.showNetPanel),
            const SizedBox(width: 4),
            item('collapse', '收起工具栏', false),
          ],
        ),
      ),
    );
  }

}
