// 1.5.1 游戏模式 + 虚拟按键（WASD / 自定义按键）：
//  · 游戏按钮只发键盘消息 {"t":"key","vk":vk,"mods":0,"down":true/false}（keyMessage），不走触摸坐标，
//    与视频显示 / 区域 / 触摸映射互不影响；
//  · 每个按钮各自用 Listener 处理指针事件（天然支持 W+A 多指同时按），按钮之外的画面手势不受影响；
//  · 配置持久化：yy_game_mode(bool，默认关) / yy_game_buttons(JSON [{label,vk,size}]) / yy_game_wasd_size(double 40~96)。
import 'dart:convert';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'app_theme.dart';

const String kPrefGameMode = 'yy_game_mode';
const String kPrefGameButtons = 'yy_game_buttons';
const String kPrefGameWasdSize = 'yy_game_wasd_size';
// 1.5.50：默认摇杆布局（左摇杆 + 右侧三圆键）的持久化键（是否自定义以 yy_game_buttons key 是否存在为准）
const String kPrefGameJoystickSize = 'yy_game_joystick_size';
const String kPrefGameJoystickOpacity = 'yy_game_joystick_opacity';
const double kGameJoyDefaultSize = 150;
const double kGameJoyMinSize = 96;
const double kGameJoyMaxSize = 180;
const double kGameJoyDefaultOpacity = 0.55;
const double kGameJoyMinOpacity = 0.25;
const double kGameJoyMaxOpacity = 0.90;
const double kGameJoyDeadZone = 0.18; // 死区 0.18R
const double kGameJoyTravel = 0.55; // 帽心最大行程 0.55R（帽半径 0.45R，满偏内切外圈）
const double kGameBtnMinSize = 40;
const double kGameBtnMaxSize = 96;
const double kGameBtnDefaultSize = 64;
const double kGameBtnMinHit = 56;

const int vkBackspace = 0x08;
const int vkTab = 0x09;
const int vkEnter = 0x0D;
const int vkShift = 0x10;
const int vkCtrl = 0x11;
const int vkAlt = 0x12;
const int vkEsc = 0x1B;
const int vkSpace = 0x20;
const int vkW = 0x57;
const int vkA = 0x41;
const int vkS = 0x53;
const int vkD = 0x44;

/// 游戏按钮发出的键盘消息（与现有 `_sendKey` 完全一致；不经触摸坐标）。
Map<String, dynamic> keyMessage(int vk, bool down) => <String, dynamic>{'t': 'key', 'vk': vk, 'mods': 0, 'down': down};

class GameKeyPreset {
  const GameKeyPreset(this.label, this.vk);
  final String label;
  final int vk;
}

/// 预设按键：字母 A–Z、数字 0–9、空格、Enter、Esc、Tab、Shift、Ctrl、Alt。
List<GameKeyPreset> gameKeyPresets() => [
      for (var c = 0x41; c <= 0x5A; c++) GameKeyPreset(String.fromCharCode(c), c),
      for (var c = 0x30; c <= 0x39; c++) GameKeyPreset(String.fromCharCode(c), c),
      const GameKeyPreset('空格', vkSpace),
      const GameKeyPreset('Enter', vkEnter),
      const GameKeyPreset('Esc', vkEsc),
      const GameKeyPreset('Tab', vkTab),
      const GameKeyPreset('Shift', vkShift),
      const GameKeyPreset('Ctrl', vkCtrl),
      const GameKeyPreset('Alt', vkAlt),
    ];

/// 键码 → 默认显示标签（A–Z/0–9/空格/Enter/Esc/Tab/Shift/Ctrl/Alt；其它可见 ASCII 字符；再不行 VK n）。
String gameKeyLabel(int vk) {
  for (final p in gameKeyPresets()) {
    if (p.vk == vk) return p.label;
  }
  if (vk >= 0x20 && vk <= 0x7E) return String.fromCharCode(vk).toUpperCase();
  return 'VK $vk';
}

/// 直接输入单个字符（或名称 空格/Enter/Esc/Tab/Shift/Ctrl/Alt）→ vk；无法识别返回 null。
int? gameVkFromText(String text) {
  if (text == ' ' || text == '　') return vkSpace; // 纯空格输入（trim 前判断）
  final t = text.trim();
  if (t.isEmpty) return null;
  if (t.length != 1) {
    switch (t.toLowerCase()) {
      case '空格':
      case 'space':
        return vkSpace;
      case 'enter':
        return vkEnter;
      case 'esc':
      case 'escape':
        return vkEsc;
      case 'tab':
        return vkTab;
      case 'shift':
        return vkShift;
      case 'ctrl':
      case 'control':
        return vkCtrl;
      case 'alt':
        return vkAlt;
      case 'backspace':
        return vkBackspace;
    }
    return null;
  }
  final cu = t.codeUnitAt(0);
  if (cu == 0x20) return vkSpace;
  final up = t.toUpperCase().codeUnitAt(0);
  if ((up >= 0x41 && up <= 0x5A) || (up >= 0x30 && up <= 0x39)) return up;
  const punct = {'-': 0xBD, '=': 0xBB, ',': 0xBC, '.': 0xBE, '/': 0xBF, ';': 0xBA, "'": 0xDE, '[': 0xDB, ']': 0xDD, '\\': 0xDC, '`': 0xC0};
  if (punct.containsKey(t)) return punct[t];
  if (cu >= 0x20 && cu <= 0x7E) return cu; // 其它可见 ASCII 单字符直接用码值
  return null;
}

/// 一个虚拟按键配置：label（显示名）、vk（Windows 虚拟键码）、size（dp，40~96）、
/// nx/ny（可选归一化中心位置 0..1，相对会话画面区域；null = 用默认布局，1.5.4 自由布局编辑器）。
class GameButton {
  GameButton({required this.label, required this.vk, this.size = kGameBtnDefaultSize, this.nx, this.ny});

  String label;
  int vk;
  double size;
  double? nx;
  double? ny;

  double get clampedSize => size.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble();

  Map<String, dynamic> toJson() => {
        'label': label,
        'vk': vk,
        'size': clampedSize,
        if (nx != null && ny != null) 'x': nx!.clamp(0.0, 1.0),
        if (nx != null && ny != null) 'y': ny!.clamp(0.0, 1.0),
      };

  static GameButton? fromJson(dynamic j) {
    if (j is! Map) return null;
    final label = (j['label'] ?? '').toString();
    final rawVk = j['vk'];
    final vk = rawVk is num ? rawVk.toInt() : int.tryParse('${rawVk ?? ''}');
    final rawSize = j['size'];
    final size = rawSize is num ? rawSize.toDouble() : (double.tryParse('${rawSize ?? ''}') ?? kGameBtnDefaultSize);
    if (vk == null || vk <= 0) return null;
    double? norm(Object? v) {
      if (v is num) return v.toDouble().clamp(0.0, 1.0);
      if (v is String) return double.tryParse(v)?.clamp(0.0, 1.0);
      return null;
    }

    final x = norm(j['x']);
    final y = norm(j['y']);
    return GameButton(
      label: label.isEmpty ? gameKeyLabel(vk) : label,
      vk: vk,
      size: size.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble(),
      nx: (x != null && y != null) ? x : null,
      ny: (x != null && y != null) ? y : null,
    );
  }
}

/// 1.5.4：WASD 四个键的归一化中心位置（键 = 'W'/'A'/'S'/'D'；缺失用默认布局）。
Map<String, Offset> parseWasdPositions(String? raw) {
  final out = <String, Offset>{};
  if (raw == null || raw.trim().isEmpty) return out;
  try {
    final d = jsonDecode(raw);
    if (d is! Map) return out;
    for (final k in const ['W', 'A', 'S', 'D']) {
      final v = d[k];
      if (v is List && v.length >= 2) {
        final x = v[0] is num ? (v[0] as num).toDouble() : double.tryParse('${v[0]}');
        final y = v[1] is num ? (v[1] as num).toDouble() : double.tryParse('${v[1]}');
        if (x != null && y != null) out[k] = Offset(x.clamp(0.0, 1.0), y.clamp(0.0, 1.0));
      }
    }
  } catch (_) {}
  return out;
}

String encodeWasdPositions(Map<String, Offset> pos) {
  final m = <String, List<double>>{};
  for (final k in const ['W', 'A', 'S', 'D']) {
    final p = pos[k];
    if (p != null) m[k] = [p.dx.clamp(0.0, 1.0), p.dy.clamp(0.0, 1.0)];
  }
  return jsonEncode(m);
}

// ------------------------------------------------------------------ 1.5.4 布局预设（按键布局可保存/套用/重命名/删除）
const String kPrefGamePresets = 'yy_game_presets';
const String kPrefGamePresetCurrent = 'yy_game_preset_current';

/// 一套完整布局预设：按钮（位置/大小/标签/键值）+ WASD 大小/位置。名字空 → 由保存逻辑自动命名「预设 N」。
class GameLayoutPreset {
  GameLayoutPreset({required this.name, required this.buttons, required this.wasdSize, required this.wasdPos});

  String name;
  List<GameButton> buttons;
  double wasdSize;
  Map<String, Offset> wasdPos;

  Map<String, dynamic> toJson() => {
        'name': name,
        'buttons': buttons.map((b) => b.toJson()).toList(),
        'wasdSize': wasdSize,
        'wasdPos': jsonDecode(encodeWasdPositions(wasdPos)),
      };

  static GameLayoutPreset? fromJson(dynamic j) {
    if (j is! Map) return null;
    final name = (j['name'] ?? '').toString().trim();
    if (name.isEmpty) return null;
    final rawB = j['buttons'];
    final buttons = <GameButton>[];
    if (rawB is List) {
      for (final b in rawB) {
        final gb = GameButton.fromJson(b);
        if (gb != null) buttons.add(gb);
      }
    }
    final rawS = j['wasdSize'];
    final ws = rawS is num ? rawS.toDouble() : (double.tryParse('${rawS ?? ''}') ?? kGameBtnDefaultSize);
    final wp = <String, Offset>{};
    final rawP = j['wasdPos'];
    if (rawP is Map) {
      for (final k in const ['W', 'A', 'S', 'D']) {
        final v = rawP[k];
        if (v is List && v.length >= 2) {
          final x = v[0] is num ? (v[0] as num).toDouble() : double.tryParse('${v[0]}');
          final y = v[1] is num ? (v[1] as num).toDouble() : double.tryParse('${v[1]}');
          if (x != null && y != null) wp[k] = Offset(x.clamp(0.0, 1.0), y.clamp(0.0, 1.0));
        }
      }
    }
    return GameLayoutPreset(name: name, buttons: buttons, wasdSize: ws.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble(), wasdPos: wp);
  }

  GameLayoutPreset copy() => GameLayoutPreset(
        name: name,
        buttons: buttons.map((b) => GameButton(label: b.label, vk: b.vk, size: b.size, nx: b.nx, ny: b.ny)).toList(),
        wasdSize: wasdSize,
        wasdPos: Map<String, Offset>.from(wasdPos),
      );
}

String encodeGamePresets(List<GameLayoutPreset> list) => jsonEncode(list.map((p) => p.toJson()).toList());

List<GameLayoutPreset> decodeGamePresets(String? raw) {
  if (raw == null || raw.trim().isEmpty) return [];
  try {
    final d = jsonDecode(raw);
    if (d is! List) return [];
    final out = <GameLayoutPreset>[];
    for (final j in d) {
      final p = GameLayoutPreset.fromJson(j);
      if (p != null) out.add(p);
    }
    return out;
  } catch (_) {
    return [];
  }
}

/// 保存预设名：空名字 → 自动「预设 N」（N 从 1 起避开已用名）；重名 → 覆盖已有预设；返回最终名字。
String saveGamePresetInto(List<GameLayoutPreset> presets, GameLayoutPreset layout, String rawName) {
  var name = rawName.trim();
  if (name.isEmpty) {
    var n = presets.length + 1;
    final used = presets.map((p) => p.name).toSet();
    while (used.contains('预设 $n')) {
      n++;
    }
    name = '预设 $n';
  }
  final p = layout.copy();
  p.name = name;
  final i = presets.indexWhere((x) => x.name == name);
  if (i >= 0) {
    presets[i] = p;
  } else {
    presets.add(p);
  }
  return name;
}

/// 重命名预设：新名字为空/与原名相同 → 返回原名不变；与其它预设重名 → 返回原名（不覆盖别的预设）；成功返回新名字。
String renameGamePreset(List<GameLayoutPreset> presets, String oldName, String rawNew) {
  final nn = rawNew.trim();
  final idx = presets.indexWhere((p) => p.name == oldName);
  if (idx < 0 || nn.isEmpty || nn == oldName) return oldName;
  if (presets.any((p) => p.name == nn)) return oldName;
  presets[idx].name = nn;
  return nn;
}

/// 默认 WASD 归一化中心：横屏 = 左下（左边距 14dp / 底边距 24dp+安全区）；竖屏 = 下方控制区水平居中（顶部视频之下）。
Map<String, Offset> defaultWasdPositions({
  required bool landscape,
  required Size area,
  required double size,
  double padTop = 0,
  double padBottom = 0,
}) {
  final out = <String, Offset>{};
  if (area.width <= 0 || area.height <= 0) return out;
  final hit = math.max(size.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble(), kGameBtnMinHit);
  const gap = 8.0;
  double left;
  double top;
  if (landscape) {
    left = 14;
    top = area.height - padBottom - 24 - (hit * 2 + gap);
  } else {
    // 竖屏：WASD 块（3*hit+2*gap 宽、2*hit+gap 高）在下方控制区居中
    final blockW = hit * 3 + gap * 2;
    left = (area.width - blockW) / 2;
    top = area.height - padBottom - 20 - (hit * 2 + gap);
    if (top < area.height * 0.45) top = area.height * 0.55;
  }
  // W 在 S 正上方；A S D 一行
  final cxS = left + hit + gap + hit / 2;
  final cyW = top + hit / 2;
  final cyA = top + hit + gap + hit / 2;
  out['W'] = Offset((cxS / area.width).clamp(0.0, 1.0), (cyW / area.height).clamp(0.0, 1.0));
  out['A'] = Offset(((left + hit / 2) / area.width).clamp(0.0, 1.0), (cyA / area.height).clamp(0.0, 1.0));
  out['S'] = Offset((cxS / area.width).clamp(0.0, 1.0), (cyA / area.height).clamp(0.0, 1.0));
  out['D'] = Offset(((left + hit * 2 + gap * 2 + hit / 2) / area.width).clamp(0.0, 1.0), (cyA / area.height).clamp(0.0, 1.0));
  return out;
}

/// 一个按钮在会话画面里的最终落位（中心像素 + 触控框大小）。
class GameButtonPlacement {
  const GameButtonPlacement({
    required this.id,
    required this.vk,
    required this.label,
    required this.size,
    required this.center,
    required this.nx,
    required this.ny,
    this.isWasd = false,
    this.index = -1,
  });

  /// 稳定 id：'W'/'A'/'S'/'D' 或 'c<index>'。
  final String id;
  final int vk;
  final String label;
  final double size;
  final Offset center;
  final double nx;
  final double ny;
  final bool isWasd;
  final int index;

  double get hit => math.max(size.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble(), kGameBtnMinHit);
}

/// 计算所有游戏按钮位置（WASD + 自定义）：归一化 → 像素（按当前画面区域），并把中心 clamp 在屏内（保证按钮不越界）；
/// 无自定义位置的按钮在下方/中部按索引自动排列；旋转后同一归一化位置换算到新区域。
List<GameButtonPlacement> resolveGameButtons({
  required Size area,
  required bool landscape,
  required double wasdSize,
  required List<GameButton> custom,
  Map<String, Offset> wasdPos = const {},
  double padTop = 0,
  double padBottom = 0,
}) {
  final out = <GameButtonPlacement>[];
  if (area.width <= 0 || area.height <= 0) return out;
  final defs = defaultWasdPositions(landscape: landscape, area: area, size: wasdSize, padTop: padTop, padBottom: padBottom);
  const wasdKeys = [
    ('W', vkW),
    ('A', vkA),
    ('S', vkS),
    ('D', vkD),
  ];
  for (final (id, vk) in wasdKeys) {
    final n = wasdPos[id] ?? defs[id] ?? const Offset(0.5, 0.8);
    out.add(_clampPlacement(area: area, id: id, vk: vk, label: id, size: wasdSize, nx: n.dx, ny: n.dy, isWasd: true));
  }
  out.addAll(resolveCustomGameButtons(area: area, landscape: landscape, custom: custom));
  return out;
}

/// 1.5.50：仅自定义按钮的落位（不含 WASD）。摇杆默认布局与旧「WASD + 自定义」布局共用同一套归一化/屏内 clamp 规则。
List<GameButtonPlacement> resolveCustomGameButtons({
  required Size area,
  required bool landscape,
  required List<GameButton> custom,
}) {
  final out = <GameButtonPlacement>[];
  if (area.width <= 0 || area.height <= 0) return out;
  for (var i = 0; i < custom.length; i++) {
    final b = custom[i];
    Offset n;
    if (b.nx != null && b.ny != null) {
      n = Offset(b.nx!.clamp(0.0, 1.0), b.ny!.clamp(0.0, 1.0));
    } else {
      // 默认：横屏在左侧 WASD 右边一列；竖屏在下方控制区（WASD 之下/旁边）自动排列
      final col = i % 3;
      final row = i ~/ 3;
      if (landscape) {
        n = Offset((0.24 + col * 0.09 + row * 0.01).clamp(0.0, 1.0), (0.78 - row * 0.12).clamp(0.0, 1.0));
      } else {
        n = Offset((0.5 + (col - 1) * 0.17).clamp(0.0, 1.0), (0.86 + row * 0.11).clamp(0.0, 1.0));
      }
    }
    out.add(_clampPlacement(
      area: area,
      id: 'c$i',
      vk: b.vk,
      label: b.label,
      size: b.clampedSize,
      nx: n.dx,
      ny: n.dy,
      isWasd: false,
      index: i,
    ));
  }
  return out;
}

GameButtonPlacement _clampPlacement({
  required Size area,
  required String id,
  required int vk,
  required String label,
  required double size,
  required double nx,
  required double ny,
  required bool isWasd,
  int index = -1,
}) {
  final hit = math.max(size.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble(), kGameBtnMinHit);
  final cx = (nx * area.width).clamp(hit / 2, math.max(hit / 2, area.width - hit / 2)).toDouble();
  final cy = (ny * area.height).clamp(hit / 2, math.max(hit / 2, area.height - hit / 2)).toDouble();
  return GameButtonPlacement(
    id: id,
    vk: vk,
    label: label,
    size: size.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble(),
    center: Offset(cx, cy),
    nx: area.width > 0 ? (cx / area.width) : nx,
    ny: area.height > 0 ? (cy / area.height) : ny,
    isWasd: isWasd,
    index: index,
  );
}

/// 自定义按钮列表 → JSON 字符串（持久化）。
String encodeGameButtons(List<GameButton> buttons) => jsonEncode(buttons.map((b) => b.toJson()).toList());

/// JSON → 自定义按钮列表（容错：非法项跳过）。
List<GameButton> decodeGameButtons(String? raw) {
  if (raw == null || raw.trim().isEmpty) return [];
  try {
    final d = jsonDecode(raw);
    if (d is! List) return [];
    return d.map(GameButton.fromJson).whereType<GameButton>().toList();
  } catch (_) {
    return [];
  }
}

/// 1.5.50：自定义态判定（规范第 6 节）：
///  · yy_game_buttons 不存在 / 非字符串 / 非合法 JSON 数组 → custom=false（默认布局：摇杆 + A/B/X）；
///  · 存在且为合法 JSON 数组（含空数组）→ custom=true，只渲染解析出的按钮（不补默认三键，清空即保持清空）。
({bool custom, List<GameButton> buttons}) loadGameButtonsState(SharedPreferences? prefs) {
  final raw = prefs?.get(kPrefGameButtons);
  if (raw is! String || raw.trim().isEmpty) return (custom: false, buttons: <GameButton>[]);
  try {
    final d = jsonDecode(raw);
    if (d is! List) return (custom: false, buttons: <GameButton>[]);
    final btns = d.map(GameButton.fromJson).whereType<GameButton>().toList();
    return (custom: true, buttons: btns);
  } catch (_) {
    return (custom: false, buttons: <GameButton>[]);
  }
}

/// 1.5.50：清除自定义态（恢复默认布局用：移除 yy_game_buttons key）。
Future<void> clearGameButtons(SharedPreferences? prefs) async {
  try {
    await prefs?.remove(kPrefGameButtons);
  } catch (_) {}
}

Future<void> saveGameMode(SharedPreferences? prefs, bool v) async {
  try {
    await prefs?.setBool(kPrefGameMode, v);
  } catch (_) {}
}

Future<void> saveGameButtons(SharedPreferences? prefs, List<GameButton> buttons) async {
  try {
    await prefs?.setString(kPrefGameButtons, encodeGameButtons(buttons));
  } catch (_) {}
}

Future<void> saveGameWasdSize(SharedPreferences? prefs, double size) async {
  try {
    await prefs?.setDouble(kPrefGameWasdSize, size.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble());
  } catch (_) {}
}

bool loadGameMode(SharedPreferences? prefs) => prefs?.getBool(kPrefGameMode) ?? false;

double loadGameWasdSize(SharedPreferences? prefs) {
  final v = prefs?.get(kPrefGameWasdSize);
  final d = v is num ? v.toDouble() : (v is String ? double.tryParse(v) : null);
  return (d ?? kGameBtnDefaultSize).clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble();
}

/// 1.5.50：摇杆尺寸（直径 dp，默认 150，范围 96~180；数字字符串可解析、越界钳制、非法回退默认）。
double loadGameJoystickSize(SharedPreferences? prefs) {
  final v = prefs?.get(kPrefGameJoystickSize);
  final d = v is num ? v.toDouble() : (v is String ? double.tryParse(v.trim()) : null);
  if (d == null || !d.isFinite) return kGameJoyDefaultSize;
  return d.clamp(kGameJoyMinSize, kGameJoyMaxSize).toDouble();
}

/// 1.5.50：摇杆透明度（默认 0.55，范围 0.25~0.90；数字字符串可解析、越界钳制、非法回退默认）。
double loadGameJoystickOpacity(SharedPreferences? prefs) {
  final v = prefs?.get(kPrefGameJoystickOpacity);
  final d = v is num ? v.toDouble() : (v is String ? double.tryParse(v.trim()) : null);
  if (d == null || !d.isFinite) return kGameJoyDefaultOpacity;
  return d.clamp(kGameJoyMinOpacity, kGameJoyMaxOpacity).toDouble();
}

Future<void> saveGameJoystickSize(SharedPreferences? prefs, double size) async {
  try {
    await prefs?.setDouble(kPrefGameJoystickSize, size.clamp(kGameJoyMinSize, kGameJoyMaxSize).toDouble());
  } catch (_) {}
}

Future<void> saveGameJoystickOpacity(SharedPreferences? prefs, double opacity) async {
  try {
    await prefs?.setDouble(kPrefGameJoystickOpacity, opacity.clamp(kGameJoyMinOpacity, kGameJoyMaxOpacity).toDouble());
  } catch (_) {}
}

/// 布局判定（纯逻辑）：只有「游戏模式开 且 竖屏」才走「顶部视频 + 下方控制区」布局；
/// 正常模式（gameMode=false）无论横竖屏都保持 1.5.0 原布局（视频全屏 contain，无 WASD、无控制区）。
bool gamePortraitLayout(bool gameMode, bool isLandscape) => gameMode && !isLandscape;

/// 竖屏游戏模式：顶部视频区高度（状态栏下、宽度撑满、按视频宽高比，未知按 16:9；下方控制区至少留 [minControlHeight]）。
double portraitGameVideoHeight({
  required double screenWidth,
  required double screenHeight,
  required double padTop,
  double? aspect,
  double minControlHeight = 220,
}) {
  // 1.5.2：非法/非有限输入（负高度、NaN、0 宽）一律安全返回 0（调用方降级为不显示游戏布局），避免除零/负高度
  if (!screenWidth.isFinite || !screenHeight.isFinite || !padTop.isFinite || !minControlHeight.isFinite) return 0;
  if (screenWidth <= 0 || screenHeight <= 0) return 0;
  final a = (aspect != null && aspect.isFinite && aspect > 0.2 && aspect < 5) ? aspect : 16 / 9;
  if (!a.isFinite || a <= 0) return 0;
  var h = screenWidth / a;
  if (!h.isFinite || h <= 0) return 0;
  final maxH = math.max(120.0, screenHeight - padTop - minControlHeight);
  if (h > maxH) h = maxH;
  return h.isFinite && h > 0 ? h : 0;
}

// ------------------------------------------------------------------ 组件

/// 单个虚拟按键：半透明（idle 白 18% 底 + 细描边；按下品牌紫 50% 更亮）；自带 Listener（多指独立），
/// 按下发 onDown(vk)、松开/取消发 onUp(vk)。视觉大小 [size]（40~96dp），命中区至少 56dp。
class GameKeyButton extends StatefulWidget {
  const GameKeyButton({
    super.key,
    required this.vk,
    required this.label,
    this.size = kGameBtnDefaultSize,
    required this.onDown,
    required this.onUp,
    this.round = false,
  });

  final int vk;
  final String label;
  final double size;
  final void Function(int vk) onDown;
  final void Function(int vk) onUp;

  /// 1.5.50：默认三圆键用圆形（直径/2）；自定义按键保持既有圆角方形（14dp）。
  final bool round;

  /// 供测试断言：idle 底色不透明度 15~25%，按下更亮（[返回 [底色, 描边色]]）。
  static List<Color> colorsFor(bool pressed) => pressed
      ? [YYColors.primary.withValues(alpha: 0.50), Colors.white.withValues(alpha: 0.85)]
      : [Colors.white.withValues(alpha: 0.18), Colors.white.withValues(alpha: 0.42)];

  @override
  State<GameKeyButton> createState() => _GameKeyButtonState();
}

class _GameKeyButtonState extends State<GameKeyButton> {
  final Set<int> _pointers = {};
  bool _pressed = false;

  // 1.5.13：去掉“长按 550ms 进入编辑模式” —— 非编辑状态按钮只管发键（按下 down、松开 up），长按不触发任何编辑。
  void _down(int pointer) {
    final wasEmpty = _pointers.isEmpty;
    _pointers.add(pointer);
    if (!wasEmpty) return;
    setState(() => _pressed = true);
    widget.onDown(widget.vk);
  }

  void _up(int pointer) {
    if (!_pointers.remove(pointer)) return;
    if (_pointers.isNotEmpty) return;
    if (_pressed) setState(() => _pressed = false);
    widget.onUp(widget.vk);
  }

  @override
  Widget build(BuildContext context) {
    final s = widget.size.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble();
    final hit = math.max(s, kGameBtnMinHit);
    final colors = GameKeyButton.colorsFor(_pressed);
    return Semantics(
      button: true,
      label: '按键 ${widget.label}',
      child: Listener(
        behavior: HitTestBehavior.opaque,
        onPointerDown: (e) => _down(e.pointer),
        onPointerUp: (e) => _up(e.pointer),
        onPointerCancel: (e) => _up(e.pointer),
        child: SizedBox(
          width: hit,
          height: hit,
          child: Center(
            child: Container(
              width: s,
              height: s,
              alignment: Alignment.center,
              decoration: BoxDecoration(
                color: colors[0],
                borderRadius: BorderRadius.circular(widget.round ? s / 2 : 14),
                border: Border.all(color: colors[1], width: 1.2),
              ),
              child: Text(
                widget.label,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(
                  fontSize: (s * 0.24).clamp(12.0, 18.0),
                  fontWeight: FontWeight.w700,
                  color: Colors.white.withValues(alpha: 0.94),
                  height: 1,
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// WASD 四键（游戏机/键盘布局：W 在上、A S D 在下，W 对准 S；64dp/间距 8dp/触控 ≥56dp）。
class WasdPad extends StatelessWidget {
  const WasdPad({super.key, required this.size, required this.onDown, required this.onUp});

  final double size;
  final void Function(int vk) onDown;
  final void Function(int vk) onUp;

  @override
  Widget build(BuildContext context) {
    final s = size.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble();
    final hit = math.max(s, kGameBtnMinHit);
    const gap = 8.0;
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Padding(
          padding: EdgeInsets.only(left: hit + gap),
          child: GameKeyButton(key: const ValueKey('wasd-W'), vk: vkW, label: 'W', size: s, onDown: onDown, onUp: onUp),
        ),
        const SizedBox(height: gap),
        Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            GameKeyButton(key: const ValueKey('wasd-A'), vk: vkA, label: 'A', size: s, onDown: onDown, onUp: onUp),
            const SizedBox(width: gap),
            GameKeyButton(key: const ValueKey('wasd-S'), vk: vkS, label: 'S', size: s, onDown: onDown, onUp: onUp),
            const SizedBox(width: gap),
            GameKeyButton(key: const ValueKey('wasd-D'), vk: vkD, label: 'D', size: s, onDown: onDown, onUp: onUp),
          ],
        ),
      ],
    );
  }
}

/// 控制区自定义滚动容器：**不用 Scrollable / SingleChildScrollView**（它们会在按住一个指针时给内容套 IgnorePointer，
/// 导致 W 按住期间 A 等后续指针点不到按键 → 破坏“多指同时按”）。这里用 Stack：内容在上层（按键自身 Listener 优先命中），
/// 空白背景层在下层只接收落在空白处的指针 → 空白处上下拖动滚动；按键指针各自独立，多指/长按不受影响。
class _GameControlScroll extends StatefulWidget {
  const _GameControlScroll({required this.child, this.padding = EdgeInsets.zero});

  final Widget child;
  final EdgeInsets padding;

  @override
  State<_GameControlScroll> createState() => _GameControlScrollState();
}

class _GameControlScrollState extends State<_GameControlScroll> {
  final GlobalKey _contentKey = GlobalKey();
  double _offset = 0;
  double _contentH = 0;
  int? _scrollPointer;
  double _startY = 0;
  double _startOffset = 0;

  void _measure() {
    try {
      final ctx = _contentKey.currentContext;
      if (ctx == null) return;
      final ro = ctx.findRenderObject();
      if (ro is! RenderBox || !ro.hasSize) return;
      final h = ro.size.height;
      if (!h.isFinite || h < 0) return;
      if ((h - _contentH).abs() > 0.5) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted) setState(() => _contentH = h);
        });
      }
    } catch (e) {
      debugPrint('[game] scroll measure error: $e');
    }
  }

  @override
  Widget build(BuildContext context) {
    return LayoutBuilder(builder: (context, c) {
      final viewH = c.maxHeight.isFinite ? c.maxHeight : 0.0;
      final maxScroll = math.max(0.0, _contentH - viewH);
      final off = _offset.clamp(0.0, maxScroll).toDouble();
      if ((off - _offset).abs() > 0.01) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted) setState(() => _offset = off);
        });
      }
      WidgetsBinding.instance.addPostFrameCallback((_) => _measure());
      return ClipRect(
        child: Stack(
          children: [
            // 空白区域拖动滚动（下层：按键自身 Listener 靠前命中时不会落到这里 → 多指按键互不影响）
            Positioned.fill(
              child: Listener(
                key: const ValueKey('game-scroll-bg'),
                behavior: HitTestBehavior.opaque,
                onPointerDown: (e) {
                  if (_scrollPointer == null) {
                    _scrollPointer = e.pointer;
                    _startY = e.position.dy;
                    _startOffset = off;
                  }
                },
                onPointerMove: (e) {
                  if (e.pointer != _scrollPointer) return;
                  final next = (_startOffset - (e.position.dy - _startY)).clamp(0.0, maxScroll).toDouble();
                  if ((next - _offset).abs() > 0.01) setState(() => _offset = next);
                },
                onPointerUp: (e) {
                  if (e.pointer == _scrollPointer) _scrollPointer = null;
                },
                onPointerCancel: (e) {
                  if (e.pointer == _scrollPointer) _scrollPointer = null;
                },
                child: const SizedBox.expand(),
              ),
            ),
            Positioned(
              left: 0,
              right: 0,
              top: 0,
              child: Transform.translate(
                offset: Offset(0, -off),
                child: Padding(
                  padding: widget.padding,
                  child: KeyedSubtree(key: _contentKey, child: widget.child),
                ),
              ),
            ),
          ],
        ),
      );
    });
  }
}

/// 竖屏游戏模式下方控制区（可滚动）：WASD（可缩放）+ 自定义按钮（各自大小）+「＋ 添加按钮」+「设置」。
class GameControlsPanel extends StatelessWidget {
  const GameControlsPanel({
    super.key,
    required this.buttons,
    required this.wasdSize,
    required this.onDown,
    required this.onUp,
    required this.onAdd,
    required this.onSettings,
  });

  final List<GameButton> buttons;
  final double wasdSize;
  final void Function(int vk) onDown;
  final void Function(int vk) onUp;
  final VoidCallback onAdd;
  final VoidCallback onSettings;

  @override
  Widget build(BuildContext context) {
    return ColoredBox(
      // 统一会话黑底（与视频 letterbox / 页面底同色）
      color: Colors.black,
      child: _GameControlScroll(
        padding: const EdgeInsets.fromLTRB(14, 12, 14, 20),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                const Text('虚拟按键', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: Color(0xFFE6E9F5), height: 1.3)),
                const Spacer(),
                _panelAction(label: '＋ 添加按钮', semantic: '添加游戏按键', onTap: onAdd),
                const SizedBox(width: 8),
                _panelAction(label: '设置', semantic: '游戏按键设置', onTap: onSettings),
              ],
            ),
            const SizedBox(height: 12),
            // 控制区内容在黑底上水平居中（WASD + 自定义按键整体居中；按钮多了自动换行、可上下滑）
            Wrap(
              alignment: WrapAlignment.center,
              spacing: 12,
              runSpacing: 12,
              crossAxisAlignment: WrapCrossAlignment.end,
              children: [
                WasdPad(size: wasdSize, onDown: onDown, onUp: onUp),
                for (final b in buttons)
                  GameKeyButton(vk: b.vk, label: b.label, size: b.clampedSize, onDown: onDown, onUp: onUp),
              ],
            ),
            const SizedBox(height: 10),
            const Text(
              '游戏按键直接发送键盘事件（按下/松开），支持多指同时按；在「设置」里可编辑/删除自定义按键、调整按钮大小。',
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 12, color: Color(0xFF98A1B3), height: 1.5),
            ),
          ],
        ),
      ),
    );
  }

  Widget _panelAction({required String label, required String semantic, required VoidCallback onTap}) {
    return Semantics(
      button: true,
      label: semantic,
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: onTap,
        child: Container(
          constraints: const BoxConstraints(minHeight: 48, minWidth: 48),
          padding: const EdgeInsets.symmetric(horizontal: 12),
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: Colors.white.withValues(alpha: 0.10),
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: Colors.white.withValues(alpha: 0.28)),
          ),
          child: Text(label, style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: Color(0xFFE6E9F5), height: 1.2)),
        ),
      ),
    );
  }
}

/// 添加/编辑自定义按键对话框结果。
class GameButtonEditResult {
  const GameButtonEditResult({this.button, this.deleted = false});
  final GameButton? button;
  final bool deleted;
}

/// 添加/编辑自定义按键对话框：标签（可留空自动用按键名）+ 按键（单字符 A–Z/0–9/空格 或 Enter/Esc/Tab/Shift/Ctrl/Alt）+ 大小滑杆 40~96dp。
class GameButtonEditorDialog extends StatefulWidget {
  const GameButtonEditorDialog({super.key, this.initial});
  final GameButton? initial;

  @override
  State<GameButtonEditorDialog> createState() => _GameButtonEditorDialogState();
}

class _GameButtonEditorDialogState extends State<GameButtonEditorDialog> {
  late final TextEditingController _labelCtl;
  late final TextEditingController _keyCtl;
  double _size = kGameBtnDefaultSize;
  String? _error;

  @override
  void initState() {
    super.initState();
    final init = widget.initial;
    _labelCtl = TextEditingController(text: init?.label ?? '');
    _keyCtl = TextEditingController(text: init == null ? '' : gameKeyLabel(init.vk));
    _size = (init?.size ?? kGameBtnDefaultSize).clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble();
  }

  @override
  void dispose() {
    _labelCtl.dispose();
    _keyCtl.dispose();
    super.dispose();
  }

  void _save() {
    final vk = gameVkFromText(_keyCtl.text);
    if (vk == null) {
      setState(() => _error = '按键无效：请输入单个字符（A–Z / 0–9 / 空格）或 Enter / Esc / Tab / Shift / Ctrl / Alt');
      return;
    }
    final label = _labelCtl.text.trim().isEmpty ? gameKeyLabel(vk) : _labelCtl.text.trim();
    Navigator.of(context).pop(GameButtonEditResult(button: GameButton(label: label, vk: vk, size: _size)));
  }

  @override
  Widget build(BuildContext context) {
    final editing = widget.initial != null;
    return AlertDialog(
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(24)),
      title: Text(editing ? '编辑按键' : '添加按键', style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: YYColors.ink)),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text('标签（显示在按钮上，可留空自动用按键名）', style: TextStyle(fontSize: 12, color: YYColors.muted)),
            const SizedBox(height: 6),
            TextField(
              controller: _labelCtl,
              maxLength: 6,
              style: const TextStyle(fontSize: 15, color: YYColors.ink),
              decoration: const InputDecoration(hintText: '例如：技能 / 跳跃 / F', counterText: '', border: OutlineInputBorder()),
            ),
            const SizedBox(height: 12),
            const Text('按键（单个字符 A–Z / 0–9 / 空格，或 Enter / Esc / Tab / Shift / Ctrl / Alt）', style: TextStyle(fontSize: 12, color: YYColors.muted)),
            const SizedBox(height: 6),
            TextField(
              controller: _keyCtl,
              style: const TextStyle(fontSize: 15, color: YYColors.ink),
              decoration: const InputDecoration(hintText: '例如：F / 3 / 空格 / Enter', border: OutlineInputBorder()),
              onChanged: (_) {
                if (_error != null) setState(() => _error = null);
              },
            ),
            if (_error != null)
              Padding(
                padding: const EdgeInsets.only(top: 6),
                child: Text(_error!, style: const TextStyle(fontSize: 12, color: YYColors.danger, height: 1.4)),
              ),
            const SizedBox(height: 14),
            Row(
              children: [
                const Text('按钮大小', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.ink)),
                const Spacer(),
                Text('${_size.round()} dp', style: const TextStyle(fontSize: 12, color: YYColors.muted)),
              ],
            ),
            Slider(
              value: _size,
              min: kGameBtnMinSize,
              max: kGameBtnMaxSize,
              divisions: 14,
              label: '${_size.round()}',
              onChanged: (v) => setState(() => _size = v.roundToDouble()),
            ),
            const Text('可调 40~96dp；触控区域至少 56dp', style: TextStyle(fontSize: 12, color: YYColors.muted)),
          ],
        ),
      ),
      actions: [
        if (editing)
          TextButton(
            onPressed: () => Navigator.of(context).pop(const GameButtonEditResult(deleted: true)),
            child: const Text('删除', style: TextStyle(color: YYColors.danger)),
          ),
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('取消', style: TextStyle(color: YYColors.muted)),
        ),
        TextButton(
          onPressed: _save,
          child: const Text('保存', style: TextStyle(color: YYColors.primary, fontWeight: FontWeight.w600)),
        ),
      ],
    );
  }
}

/// 游戏按键设置：WASD 大小（40~96dp 滑杆）+ 自定义按键列表（编辑/删除/添加）；每次变化回调 onChanged。
class GameSettingsDialog extends StatefulWidget {
  const GameSettingsDialog({
    super.key,
    required this.buttons,
    required this.wasdSize,
    required this.onChanged,
    this.joystickSize = kGameJoyDefaultSize,
    this.joystickOpacity = kGameJoyDefaultOpacity,
    this.onJoystickChanged,
    this.onResetDefault,
    this.customState = true,
    this.onWasdSizeChanged,
  });

  final List<GameButton> buttons;
  final double wasdSize;
  final void Function(List<GameButton> buttons, double wasdSize) onChanged;

  /// 1.5.50：摇杆大小（96~180dp，默认 150）/ 透明度（0.25~0.90，默认 0.55）；滑杆即时回调宿主做预览+落盘。
  final double joystickSize;
  final double joystickOpacity;
  final void Function(double size, double opacity)? onJoystickChanged;

  /// 1.5.50：「恢复默认布局」——宿主清空 yy_game_buttons、摇杆重置 150/0.55（本弹层同步本地滑杆值）。
  final VoidCallback? onResetDefault;

  /// 当前列表是自定义态（true）还是默认 A/B/X（false）。
  final bool customState;

  /// 1.5.50：旧 WASD 大小滑杆单独回调（避免只调 WASD 大小时误把默认态判成按键被编辑）；未提供时仍走 onChanged。
  final ValueChanged<double>? onWasdSizeChanged;

  @override
  State<GameSettingsDialog> createState() => _GameSettingsDialogState();
}

class _GameSettingsDialogState extends State<GameSettingsDialog> {
  late List<GameButton> _buttons;
  late double _wasd;
  late double _joySize;
  late double _joyOpacity;
  late bool _custom;

  @override
  void initState() {
    super.initState();
    _buttons = List<GameButton>.from(widget.buttons);
    _wasd = widget.wasdSize.clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble();
    _joySize = widget.joystickSize.clamp(kGameJoyMinSize, kGameJoyMaxSize).toDouble();
    _joyOpacity = widget.joystickOpacity.clamp(kGameJoyMinOpacity, kGameJoyMaxOpacity).toDouble();
    _custom = widget.customState;
  }

  void _notify() {
    widget.onChanged(List<GameButton>.from(_buttons), _wasd);
  }

  void _notifyJoystick() {
    widget.onJoystickChanged?.call(_joySize, _joyOpacity);
  }

  void _resetDefault() {
    setState(() {
      _joySize = kGameJoyDefaultSize;
      _joyOpacity = kGameJoyDefaultOpacity;
      _buttons = [];
      _custom = false;
    });
    widget.onResetDefault?.call();
    _notifyJoystick();
  }

  Future<void> _openEditor(GameButton? initial, {int? replaceIndex}) async {
    final res = await showDialog<GameButtonEditResult>(
      context: context,
      builder: (_) => GameButtonEditorDialog(initial: initial),
    );
    if (!mounted || res == null) return;
    setState(() {
      if (res.deleted) {
        if (replaceIndex != null && replaceIndex >= 0 && replaceIndex < _buttons.length) {
          _buttons.removeAt(replaceIndex);
        }
      } else if (res.button != null) {
        if (replaceIndex != null && replaceIndex >= 0 && replaceIndex < _buttons.length) {
          _buttons[replaceIndex] = res.button!;
        } else {
          _buttons.add(res.button!);
        }
      }
      _custom = true;
    });
    _notify();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(24)),
      title: const Text('游戏按键设置', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: YYColors.ink)),
      content: SizedBox(
        width: 320,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              // 1.5.50：摇杆大小 / 透明度（即时预览；宿主 onJoystickChanged 中 setState + 写 prefs）
              Row(
                children: [
                  const Text('摇杆大小', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.ink)),
                  const Spacer(),
                  Text('${_joySize.round()} dp', style: const TextStyle(fontSize: 12, color: YYColors.muted)),
                ],
              ),
              Slider(
                key: const ValueKey('game-joy-size-slider'),
                value: _joySize,
                min: kGameJoyMinSize,
                max: kGameJoyMaxSize,
                divisions: 14,
                label: '${_joySize.round()}',
                onChanged: (v) {
                  setState(() => _joySize = v.roundToDouble());
                  _notifyJoystick();
                },
              ),
              Row(
                children: [
                  const Text('摇杆透明度', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.ink)),
                  const Spacer(),
                  Text('${(_joyOpacity * 100).round()}%', style: const TextStyle(fontSize: 12, color: YYColors.muted)),
                ],
              ),
              Slider(
                key: const ValueKey('game-joy-opacity-slider'),
                value: _joyOpacity,
                min: kGameJoyMinOpacity,
                max: kGameJoyMaxOpacity,
                divisions: 13,
                label: '${(_joyOpacity * 100).round()}%',
                onChanged: (v) {
                  setState(() => _joyOpacity = v);
                  _notifyJoystick();
                },
              ),
              Row(
                children: [
                  const Text('WASD 大小', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.ink)),
                  const Spacer(),
                  Text('${_wasd.round()} dp', style: const TextStyle(fontSize: 12, color: YYColors.muted)),
                ],
              ),
              Slider(
                value: _wasd,
                min: kGameBtnMinSize,
                max: kGameBtnMaxSize,
                divisions: 14,
                label: '${_wasd.round()}',
                onChanged: (v) {
                  setState(() => _wasd = v.roundToDouble());
                  final cb = widget.onWasdSizeChanged;
                  if (cb != null) {
                    cb(_wasd);
                  } else {
                    _notify();
                  }
                },
              ),
              const SizedBox(height: 6),
              Row(
                children: [
                  Text(_custom ? '自定义按键（${_buttons.length}）' : '默认按键（A/B/X）', style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.ink)),
                  const Spacer(),
                  TextButton(
                    onPressed: () => _openEditor(null),
                    child: const Text('＋ 添加', style: TextStyle(fontSize: 13)),
                  ),
                ],
              ),
              if (_buttons.isEmpty)
                const Padding(
                  padding: EdgeInsets.symmetric(vertical: 10),
                  child: Text('还没有自定义按键；点右上「＋ 添加」新建。', style: TextStyle(fontSize: 13, color: YYColors.muted, height: 1.5)),
                )
              else
                for (var i = 0; i < _buttons.length; i++)
                  Row(
                    children: [
                      Expanded(
                        child: Text(
                          '${_buttons[i].label} · ${gameKeyLabel(_buttons[i].vk)} · ${_buttons[i].clampedSize.round()}dp',
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(fontSize: 14, color: YYColors.ink, height: 1.4),
                        ),
                      ),
                      Semantics(
                        button: true,
                        label: '编辑 ${_buttons[i].label}',
                        child: IconButton(
                          icon: const Icon(Icons.edit_outlined, size: 20, color: YYColors.muted),
                          onPressed: () => _openEditor(_buttons[i], replaceIndex: i),
                        ),
                      ),
                      Semantics(
                        button: true,
                        label: '删除 ${_buttons[i].label}',
                        child: IconButton(
                          icon: const Icon(Icons.delete_outline_rounded, size: 20, color: YYColors.danger),
                          onPressed: () {
                            setState(() {
                              _buttons.removeAt(i);
                              _custom = true;
                            });
                            _notify();
                          },
                        ),
                      ),
                    ],
                  ),
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          key: const ValueKey('game-reset-default'),
          onPressed: _resetDefault,
          child: const Text('恢复默认布局', style: TextStyle(color: YYColors.muted)),
        ),
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('完成', style: TextStyle(color: YYColors.primary, fontWeight: FontWeight.w600)),
        ),
      ],
    );
  }
}


// ==================================================================== 1.5.4：画面内自由布局编辑（所见即所得，不弹对话框/不盖整屏遮罩）

/// 编辑模式下的按钮（不发送按键！）：可点选（描边）、手指拖动改位置、右下角手柄缩放大小。
class GameEditButton extends StatelessWidget {
  const GameEditButton({
    super.key,
    required this.placement,
    required this.selected,
    required this.onSelect,
    required this.onMoveBy,
    required this.onResizeBy,
    this.onDragEnd,
    this.round = false,
  });

  final GameButtonPlacement placement;
  final bool selected;
  final VoidCallback onSelect;
  final void Function(Offset deltaPx) onMoveBy;
  final void Function(double deltaPx) onResizeBy;

  /// 1.5.50：默认三圆键在编辑态也保持圆形；自定义按键保持圆角方形。
  final bool round;

  /// 1.5.9：拖动结束（抬手）回调 —— 宿主据此取消“拖拽中编辑条自动折叠成小胶囊”的状态。
  final VoidCallback? onDragEnd;

  @override
  Widget build(BuildContext context) {
    final s = placement.size;
    final hit = placement.hit;
    final handle = ConstrainedBox(
      constraints: const BoxConstraints(minWidth: 28, minHeight: 28),
      child: Listener(
        behavior: HitTestBehavior.opaque,
        onPointerMove: (e) => onResizeBy(e.delta.dx + e.delta.dy),
        child: Container(
          width: 22,
          height: 22,
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: const Color(0xFFB3A7FF),
            shape: BoxShape.circle,
            border: Border.all(color: Colors.white, width: 1.5),
          ),
          child: const Icon(Icons.open_in_full_rounded, size: 12, color: Color(0xFF171B26)),
        ),
      ),
    );
    return Positioned(
      left: placement.center.dx - hit / 2,
      top: placement.center.dy - hit / 2,
      width: hit,
      height: hit,
      child: Listener(
        key: ValueKey('game-edit-${placement.id}'),
        behavior: HitTestBehavior.opaque,
        // 1.5.4：用 Listener 直接跟手拖动（不经过手势竞技场，多指/与下层不冲突）；按下即选中，移动即改位置
        onPointerDown: (_) => onSelect(),
        onPointerMove: (e) => onMoveBy(e.delta),
        onPointerUp: (_) => onDragEnd?.call(),
        onPointerCancel: (_) => onDragEnd?.call(),
        child: Stack(
          clipBehavior: Clip.none,
          children: [
            Center(
              child: Container(
                width: s,
                height: s,
                alignment: Alignment.center,
                decoration: BoxDecoration(
                  color: selected ? const Color(0x66B3A7FF) : Colors.white.withValues(alpha: 0.22),
                  borderRadius: BorderRadius.circular(round ? s / 2 : 14),
                  border: Border.all(color: selected ? const Color(0xFFB3A7FF) : Colors.white.withValues(alpha: 0.5), width: selected ? 2.2 : 1.2),
                ),
                child: Text(
                  placement.label,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: Colors.white, height: 1),
                ),
              ),
            ),
            if (selected)
              Positioned(
                right: (hit - s) / 2 - 10,
                bottom: (hit - s) / 2 - 10,
                child: Semantics(label: '缩放手柄 ${placement.id}', child: handle),
              ),
          ],
        ),
      ),
    );
  }
}

/// 游戏按钮层：正常模式（editing=false）→ 按键发 down/up（多指 Listener）；编辑模式（editing=true）→ 只拖动/缩放/选中，绝不发键。
class GameButtonsLayer extends StatelessWidget {
  const GameButtonsLayer({
    super.key,
    required this.placements,
    required this.editing,
    required this.selectedId,
    required this.onKeyDown,
    required this.onKeyUp,
    required this.onSelect,
    required this.onMoveBy,
    required this.onResizeBy,
    this.onDragEnd,
    this.roundButtons = false,
  });

  final List<GameButtonPlacement> placements;
  final bool editing;
  final String? selectedId;
  final void Function(int vk) onKeyDown;
  final void Function(int vk) onKeyUp;
  final void Function(String id) onSelect;

  /// 1.5.50：true = 默认三圆键（圆形）；false = 自定义按键（既有圆角方形）。
  final bool roundButtons;
  final void Function(String id, Offset deltaPx) onMoveBy;
  final void Function(String id, double deltaPx) onResizeBy;

  /// 1.5.9：编辑模式下拖动抬手（可选）→ 宿主恢复编辑条（拖拽时自动折叠成小胶囊）。
  final void Function(String id)? onDragEnd;

  @override
  Widget build(BuildContext context) {
    return Stack(
      clipBehavior: Clip.none,
      children: [
        for (final p in placements)
          if (editing)
            GameEditButton(
              placement: p,
              selected: selectedId == p.id,
              round: roundButtons && !p.isWasd,
              onSelect: () => onSelect(p.id),
              onMoveBy: (d) => onMoveBy(p.id, d),
              onResizeBy: (d) => onResizeBy(p.id, d),
              onDragEnd: onDragEnd == null ? null : () => onDragEnd!(p.id),
            )
          else
            Positioned(
              left: p.center.dx - p.hit / 2,
              top: p.center.dy - p.hit / 2,
              width: p.hit,
              height: p.hit,
              child: GameKeyButton(
                key: ValueKey(p.isWasd ? 'wasd-${p.label}' : 'game-btn-${p.index}'),
                vk: p.vk,
                label: p.label,
                size: p.size,
                round: roundButtons && !p.isWasd,
                onDown: onKeyDown,
                onUp: onKeyUp,
              ),
            ),
      ],
    );
  }
}

/// 编辑模式浮条（不遮挡画面：底部紧凑一条，半透明；含「预设」小面板，不弹对话框/不盖整屏）：
/// 完成 / 重置 / 取消 / ＋ 添加 / 删除 / 选中项标签·按键·大小±；当前预设名；预设另存/覆盖/套用/重命名/删除。
class GameEditBar extends StatefulWidget {
  const GameEditBar({
    super.key,
    required this.selectedLabel,
    required this.selectedKey,
    required this.selectedSize,
    required this.hasSelection,
    required this.onDone,
    required this.onReset,
    required this.onCancel,
    required this.onAdd,
    required this.onDelete,
    required this.onLabelSubmitted,
    required this.onKeySubmitted,
    required this.onSizeDelta,
    required this.presets,
    required this.currentPresetName,
    required this.onSavePreset,
    required this.onOverwritePreset,
    required this.onApplyPreset,
    required this.onRenamePreset,
    required this.onDeletePreset,
    this.collapsed = false,
  });

  final String selectedLabel;
  final String selectedKey;
  final double selectedSize;
  final bool hasSelection;
  final VoidCallback onDone;
  final VoidCallback onReset;
  final VoidCallback onCancel;
  final VoidCallback onAdd;
  final VoidCallback onDelete;
  final ValueChanged<String> onLabelSubmitted;
  final ValueChanged<String> onKeySubmitted;
  final void Function(int delta) onSizeDelta;
  final List<GameLayoutPreset> presets;
  final String currentPresetName;
  final ValueChanged<String> onSavePreset;
  final VoidCallback onOverwritePreset;
  final ValueChanged<String> onApplyPreset;
  final void Function(String oldName, String newName) onRenamePreset;
  final ValueChanged<String> onDeletePreset;

  /// 1.5.9：拖拽按钮时自动折叠为半透明小胶囊（仅「完成」），松手恢复顶部紧凑条。
  final bool collapsed;

  @override
  State<GameEditBar> createState() => _GameEditBarState();
}

class _GameEditBarState extends State<GameEditBar> {
  bool _showPresets = false;
  bool _showAttrs = false; // 1.5.9：属性默认收起，点「属性」在顶部条下方展开一行（不再横跨整屏底部）
  String? _renaming;
  final TextEditingController _nameCtl = TextEditingController();
  final TextEditingController _renameCtl = TextEditingController();
  final TextEditingController _labelCtl = TextEditingController();
  final TextEditingController _keyCtl = TextEditingController();

  @override
  void didUpdateWidget(covariant GameEditBar old) {
    super.didUpdateWidget(old);
    if (_labelCtl.text != widget.selectedLabel) _labelCtl.text = widget.selectedLabel;
    if (_keyCtl.text != widget.selectedKey) _keyCtl.text = widget.selectedKey;
    if (!widget.hasSelection && _showAttrs) _showAttrs = false;
  }

  @override
  void dispose() {
    _nameCtl.dispose();
    _renameCtl.dispose();
    _labelCtl.dispose();
    _keyCtl.dispose();
    super.dispose();
  }

  Widget _act(String label, VoidCallback onTap, {Color? color, Key? key, double height = 36}) => GestureDetector(
        key: key,
        behavior: HitTestBehavior.opaque,
        onTap: onTap,
        child: Container(
          height: height,
          constraints: const BoxConstraints(minWidth: 40),
          padding: const EdgeInsets.symmetric(horizontal: 9),
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: Colors.white.withValues(alpha: 0.12),
            borderRadius: BorderRadius.circular(9),
            border: Border.all(color: Colors.white.withValues(alpha: 0.25)),
          ),
          child: Text(label, style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: color ?? const Color(0xFFEFF1FB), height: 1.2)),
        ),
      );

  Widget _pill(String cur) {
    // 1.5.9：拖拽中折叠成小胶囊（半透明，宽 ~150、高 34，不占底部、不挡画布）
    return Align(
      alignment: Alignment.topCenter,
      child: Container(
        key: const ValueKey('game-edit-capsule'),
        height: 34,
        padding: const EdgeInsets.symmetric(horizontal: 10),
        decoration: BoxDecoration(
          color: const Color(0x99171A22),
          borderRadius: BorderRadius.circular(999),
          border: Border.all(color: const Color(0x33FFFFFF)),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(Icons.open_with_rounded, size: 12, color: Color(0xFFB9C1D6)),
            const SizedBox(width: 4),
            Text('拖动中 · 当前：$cur', style: const TextStyle(fontSize: 10, fontWeight: FontWeight.w600, color: Color(0xFFB9C1D6), height: 1)),
            const SizedBox(width: 8),
            GestureDetector(
              key: const ValueKey('game-edit-capsule-done'),
              behavior: HitTestBehavior.opaque,
              onTap: widget.onDone,
              child: const Padding(
                padding: EdgeInsets.symmetric(horizontal: 6, vertical: 6),
                child: Text('完成', style: TextStyle(fontSize: 11, fontWeight: FontWeight.w800, color: Color(0xFFB3A7FF), height: 1.1)),
              ),
            ),
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    if (widget.collapsed) {
      return _pill(widget.currentPresetName.isEmpty ? '默认' : widget.currentPresetName);
    }
    final cur = widget.currentPresetName.isEmpty ? '默认' : widget.currentPresetName;
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        // 1.5.9：紧凑单行浮条（放顶部、高 ~44dp、可横向滚动）：预设 / ＋添加 / 属性 / 重置 / 取消 / 完成 + 当前预设名
        Container(
          key: const ValueKey('game-edit-bar'),
          height: 44,
          padding: const EdgeInsets.symmetric(horizontal: 6),
          decoration: BoxDecoration(
            color: const Color(0xE6171A22),
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: const Color(0x33FFFFFF)),
          ),
          child: SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: Row(
              children: [
                const Icon(Icons.edit_rounded, size: 13, color: Color(0xFFB3A7FF)),
                const SizedBox(width: 4),
                _act('预设', () => setState(() => _showPresets = !_showPresets), key: const ValueKey('game-preset-toggle')),
                const SizedBox(width: 6),
                _act('＋ 添加', widget.onAdd, key: const ValueKey('game-edit-add')),
                const SizedBox(width: 6),
                if (widget.hasSelection) ...[
                  _act('属性', () => setState(() => _showAttrs = !_showAttrs), key: const ValueKey('game-edit-attr-toggle'), color: _showAttrs ? const Color(0xFFB3A7FF) : null),
                  const SizedBox(width: 6),
                ],
                _act('重置', widget.onReset, color: const Color(0xFFFFC46B), key: const ValueKey('game-edit-reset')),
                const SizedBox(width: 6),
                _act('取消', widget.onCancel, color: const Color(0xFFB9C1D6), key: const ValueKey('game-edit-cancel')),
                const SizedBox(width: 6),
                _act('完成', widget.onDone, color: const Color(0xFFB3A7FF), key: const ValueKey('game-edit-done')),
                const SizedBox(width: 8),
                Text('当前：$cur', style: const TextStyle(fontSize: 10, fontWeight: FontWeight.w600, color: Color(0xFF9BA4B8), height: 1.2)),
                const SizedBox(width: 4),
              ],
            ),
          ),
        ),
        if (widget.hasSelection && _showAttrs) ...[
          const SizedBox(height: 4),
          // 选中项属性（紧凑一行，在顶部条正下方；只占内容宽度，不横跨整屏、不在底部）
          Align(
            alignment: Alignment.topLeft,
            child: Container(
              key: const ValueKey('game-edit-attrs'),
              height: 44,
              padding: const EdgeInsets.symmetric(horizontal: 6),
              decoration: BoxDecoration(
                color: const Color(0xE6171A22),
                borderRadius: BorderRadius.circular(12),
                border: Border.all(color: const Color(0x33FFFFFF)),
              ),
              child: SingleChildScrollView(
                scrollDirection: Axis.horizontal,
                child: Row(
                  children: [
                    SizedBox(
                      width: 78,
                      height: 34,
                      child: TextFormField(
                        key: const ValueKey('game-edit-label'),
                        controller: _labelCtl,
                        maxLength: 6,
                        style: const TextStyle(fontSize: 12, color: Color(0xFFEFF1FB)),
                        decoration: const InputDecoration(
                          counterText: '',
                          isDense: true,
                          hintText: '标签',
                          hintStyle: TextStyle(fontSize: 11, color: Color(0xFF7C879B)),
                          contentPadding: EdgeInsets.symmetric(horizontal: 6, vertical: 6),
                          enabledBorder: OutlineInputBorder(borderSide: BorderSide(color: Color(0xFF2A303D))),
                          focusedBorder: OutlineInputBorder(borderSide: BorderSide(color: Color(0xFFB3A7FF))),
                        ),
                        onFieldSubmitted: widget.onLabelSubmitted,
                      ),
                    ),
                    const SizedBox(width: 5),
                    SizedBox(
                      width: 64,
                      height: 34,
                      child: TextFormField(
                        key: const ValueKey('game-edit-key'),
                        controller: _keyCtl,
                        style: const TextStyle(fontSize: 12, color: Color(0xFFEFF1FB)),
                        decoration: const InputDecoration(
                          isDense: true,
                          hintText: '按键',
                          hintStyle: TextStyle(fontSize: 11, color: Color(0xFF7C879B)),
                          contentPadding: EdgeInsets.symmetric(horizontal: 6, vertical: 6),
                          enabledBorder: OutlineInputBorder(borderSide: BorderSide(color: Color(0xFF2A303D))),
                          focusedBorder: OutlineInputBorder(borderSide: BorderSide(color: Color(0xFFB3A7FF))),
                        ),
                        onFieldSubmitted: widget.onKeySubmitted,
                      ),
                    ),
                    const SizedBox(width: 5),
                    _act('－', () => widget.onSizeDelta(-8), height: 34),
                    const SizedBox(width: 3),
                    Text('${widget.selectedSize.round()}dp', style: const TextStyle(fontSize: 10, color: Color(0xFFB9C1D6))),
                    const SizedBox(width: 3),
                    _act('＋', () => widget.onSizeDelta(8), height: 34),
                    const SizedBox(width: 6),
                    _act('删除', widget.onDelete, color: const Color(0xFFFF8A80), height: 34, key: const ValueKey('game-edit-delete')),
                  ],
                ),
              ),
            ),
          ),
        ],
        if (_showPresets) ...[
          const SizedBox(height: 4),
          // 预设小面板（顶部条下方，紧凑、可滚动；不横跨底部）
          Container(
            key: const ValueKey('game-preset-panel'),
            padding: const EdgeInsets.fromLTRB(8, 6, 8, 6),
            decoration: BoxDecoration(
              color: const Color(0xE6171A22),
              borderRadius: BorderRadius.circular(12),
              border: Border.all(color: const Color(0x33FFFFFF)),
            ),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Row(
                  children: [
                    Expanded(
                      child: SizedBox(
                        height: 36,
                        child: TextField(
                          key: const ValueKey('game-preset-name'),
                          controller: _nameCtl,
                          style: const TextStyle(fontSize: 12, color: Color(0xFFEFF1FB)),
                          decoration: const InputDecoration(
                            isDense: true,
                            hintText: '预设名称（留空自动命名）',
                            hintStyle: TextStyle(fontSize: 11, color: Color(0xFF7C879B)),
                            contentPadding: EdgeInsets.symmetric(horizontal: 8, vertical: 6),
                            enabledBorder: OutlineInputBorder(borderSide: BorderSide(color: Color(0xFF2A303D))),
                            focusedBorder: OutlineInputBorder(borderSide: BorderSide(color: Color(0xFFB3A7FF))),
                          ),
                          onSubmitted: (v) {
                            widget.onSavePreset(v);
                            _nameCtl.clear();
                          },
                        ),
                      ),
                    ),
                    const SizedBox(width: 4),
                    _act('保存预设', () {
                      widget.onSavePreset(_nameCtl.text);
                      _nameCtl.clear();
                    }, key: const ValueKey('game-preset-save'), height: 34),
                    if (widget.currentPresetName.isNotEmpty) ...[
                      const SizedBox(width: 4),
                      _act('覆盖当前', widget.onOverwritePreset, height: 34),
                    ],
                  ],
                ),
                const SizedBox(height: 3),
                if (widget.presets.isEmpty)
                  const Padding(
                    padding: EdgeInsets.symmetric(vertical: 4),
                    child: Text('还没有预设：输入名称点「保存预设」把当前布局另存为预设。', style: TextStyle(fontSize: 10, color: Color(0xFF98A1B3))),
                  )
                else
                  ConstrainedBox(
                    constraints: const BoxConstraints(maxHeight: 130),
                    child: SingleChildScrollView(
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          for (final p in widget.presets)
                            Row(
                              key: ValueKey('game-preset-row-${p.name}'),
                              children: [
                                Expanded(
                                  child: _renaming == p.name
                                      ? SizedBox(
                                          height: 34,
                                          child: TextField(
                                            key: const ValueKey('game-preset-rename-field'),
                                            controller: _renameCtl,
                                            autofocus: true,
                                            style: const TextStyle(fontSize: 12, color: Color(0xFFEFF1FB)),
                                            decoration: const InputDecoration(isDense: true, contentPadding: EdgeInsets.symmetric(horizontal: 6, vertical: 4)),
                                            onSubmitted: (v) {
                                              widget.onRenamePreset(p.name, v);
                                              setState(() => _renaming = null);
                                            },
                                          ),
                                        )
                                      : Text(
                                          '${p.name}${p.name == widget.currentPresetName ? '（当前）' : ''} · ${p.buttons.length} 个自定义键',
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: TextStyle(
                                            fontSize: 12,
                                            fontWeight: FontWeight.w600,
                                            color: p.name == widget.currentPresetName ? const Color(0xFFB3A7FF) : const Color(0xFFEFF1FB),
                                            height: 1.3,
                                          ),
                                        ),
                                ),
                                if (_renaming == p.name) ...[
                                  const SizedBox(width: 4),
                                  _act('确定', () {
                                    widget.onRenamePreset(p.name, _renameCtl.text);
                                    setState(() => _renaming = null);
                                  }, height: 32),
                                ] else ...[
                                  const SizedBox(width: 4),
                                  _act('套用', () => widget.onApplyPreset(p.name), key: ValueKey('game-preset-apply-${p.name}'), height: 32),
                                  const SizedBox(width: 4),
                                  _act('重命名', () {
                                    _renameCtl.text = p.name;
                                    setState(() => _renaming = p.name);
                                  }, key: ValueKey('game-preset-rename-${p.name}'), height: 32),
                                  const SizedBox(width: 4),
                                  _act('删除', () => widget.onDeletePreset(p.name), color: const Color(0xFFFF8A80), key: ValueKey('game-preset-delete-${p.name}'), height: 32),
                                ],
                              ],
                            ),
                        ],
                      ),
                    ),
                  ),
              ],
            ),
          ),
        ],
      ],
    );
  }
}


// ------------------------------------------------------------------ 1.5.50：虚拟摇杆 + 新默认布局（王者荣耀式）
/// 摇杆方向向量（归一化/8 方向由调用方量化）：local 为手指相对摇杆中心的偏移；死区默认 0.18×radius；|v|>1 归一化到 1。
Offset joystickVector(Offset local, double radius, {double deadZone = 0.18}) {
  if (radius <= 0) return Offset.zero;
  var v = local / radius;
  final len = v.distance;
  if (len <= deadZone) return Offset.zero;
  if (len > 1.0) v = v / len;
  return v;
}

/// 8 方向量化（用于映射现有 WASD/方向协议）：返回包含 'W'/'A'/'S'/'D' 的组合（如 Offset(1,-1) → W+D）。
Set<String> joystickDirections(Offset v, {double threshold = 0.35}) {
  final out = <String>{};
  if (v.dy < -threshold) out.add('W');
  if (v.dy > threshold) out.add('S');
  if (v.dx < -threshold) out.add('A');
  if (v.dx > threshold) out.add('D');
  return out;
}

/// 新默认游戏布局（第一次进入且无自定义按钮时）：左侧摇杆 + 右侧三圆键（B 右下，A 在 B 正上方，X 在 B 正左侧）。
/// 规范第 4 节：右侧 28 / 下 24 / A-B、X-B 间距 12；摇杆左下 24；A/B/X 横屏 64dp、竖屏 58dp；
/// 摇杆直径取 [joystickSize]（prefs yy_game_joystick_size，默认 150，竖屏同样使用）。
/// [padTop]/[padBottom]/[padLeft]/[padRight] 为安全区内边距（或竖屏控制区上边界），叠加在 24/28 边距之上。
/// 返回归一化坐标（以传入 area 宽高为坐标系）。
({Offset joystick, double joystickSize, List<GameButton> buttons}) defaultGameLayout({
  required Size area,
  bool landscape = true,
  double joystickSize = kGameJoyDefaultSize,
  double padTop = 0,
  double padBottom = 0,
  double padLeft = 0,
  double padRight = 0,
}) {
  final w = area.width <= 0 ? 800.0 : area.width;
  final h = area.height <= 0 ? 400.0 : area.height;
  final js = (joystickSize.isFinite ? joystickSize : kGameJoyDefaultSize).clamp(kGameJoyMinSize, kGameJoyMaxSize).toDouble();
  final jc = Offset((padLeft + 24 + js / 2) / w, (h - padBottom - 24 - js / 2) / h); // 左下角
  final bs = landscape ? 64.0 : 58.0;
  // 右侧：右下 B、B 正上方 A（边缘间距 12）、B 正左侧 X（边缘间距 12）
  final ax = 1 - (padRight + 28 + bs / 2) / w;
  final ayBot = 1 - (padBottom + 24 + bs / 2) / h;
  final ayTop = ayBot - (bs + 12) / h;
  final bx = ax;
  final xx = 1 - (padRight + 28 + bs / 2 + bs + 12) / w;
  final xy = 1 - (padBottom + 24 + bs / 2) / h;
  final pct = (double v) => v.clamp(0.02, 0.98).toDouble();
  final buttons = <GameButton>[
    GameButton(label: 'A', vk: 0x41, size: bs, nx: pct(ax), ny: pct(ayTop)),
    GameButton(label: 'B', vk: 0x42, size: bs, nx: pct(bx), ny: pct(ayBot)),
    GameButton(label: 'X', vk: 0x58, size: bs, nx: pct(xx), ny: pct(xy)),
  ];
  return (joystick: Offset(pct(jc.dx), pct(jc.dy)), joystickSize: js, buttons: buttons);
}

/// 游戏层虚拟摇杆（外圈 + 摇杆帽；按下拖动 → onVector(归一化向量)，松手/取消回中心并 onVector(Offset.zero)）。
/// 规范第 4.2/5.1 节：死区 0.18R；帽心最大行程 0.55R（帽半径 0.45R，满偏内切外圈）；单指针跟踪（多指不串扰）。
class JoystickPad extends StatefulWidget {
  const JoystickPad({
    super.key,
    required this.onVector,
    this.size = kGameJoyDefaultSize,
    this.opacity = kGameJoyDefaultOpacity,
    this.deadZone = kGameJoyDeadZone,
  });
  final ValueChanged<Offset> onVector;
  final double size;
  final double opacity;
  final double deadZone;
  @override
  State<JoystickPad> createState() => _JoystickPadState();
}

class _JoystickPadState extends State<JoystickPad> {
  Offset _knob = Offset.zero;
  int? _pointer; // 当前控制摇杆的指针 id：只认第一个按下的指针

  void _update(Offset local) {
    final radius = widget.size / 2;
    final v = joystickVector(local - Offset(radius, radius), radius, deadZone: widget.deadZone);
    // 帽心行程 = 0.55R：满偏时帽（0.45R）刚好内切外圈，不会越出
    setState(() => _knob = v * (radius * kGameJoyTravel));
    widget.onVector(v);
  }

  void _down(PointerDownEvent e) {
    if (_pointer != null) return; // 已有手指在控制，第二指不抢
    _pointer = e.pointer;
    _update(e.localPosition);
  }

  void _move(PointerMoveEvent e) {
    if (e.pointer != _pointer) return;
    _update(e.localPosition);
  }

  void _end(int pointer) {
    if (pointer != _pointer) return;
    _pointer = null;
    _reset();
  }

  void _reset() {
    setState(() => _knob = Offset.zero);
    widget.onVector(Offset.zero); // 松手/取消回中，宿主据此补发全部方向 up
  }

  @override
  Widget build(BuildContext context) {
    final r = widget.size;
    return SizedBox(
      width: r,
      height: r,
      child: Listener(
        behavior: HitTestBehavior.opaque,
        onPointerDown: _down,
        onPointerMove: _move,
        onPointerUp: (e) => _end(e.pointer),
        onPointerCancel: (e) => _end(e.pointer),
        child: Opacity(
          opacity: widget.opacity.clamp(kGameJoyMinOpacity, kGameJoyMaxOpacity).toDouble(),
          child: CustomPaint(
            painter: _JoystickPainter(knob: _knob),
            size: Size(r, r),
          ),
        ),
      ),
    );
  }
}

class _JoystickPainter extends CustomPainter {
  _JoystickPainter({required this.knob});
  final Offset knob;
  @override
  void paint(Canvas canvas, Size size) {
    final c = Offset(size.width / 2, size.height / 2);
    final r = size.width / 2;
    final ring = Paint()..style = PaintingStyle.stroke..strokeWidth = 2.5..color = const Color(0x88FFFFFF);
    final fill = Paint()..color = const Color(0x22FFFFFF);
    canvas.drawCircle(c, r - 2, fill);
    canvas.drawCircle(c, r - 2, ring);
    final capR = r * 0.45;
    final capPaint = Paint()..color = const Color(0xCC8B7CFF);
    canvas.drawCircle(c + knob, capR, capPaint);
    canvas.drawCircle(c + knob, capR, Paint()..style = PaintingStyle.stroke..strokeWidth = 1.5..color = const Color(0xCCFFFFFF));
  }
  @override
  bool shouldRepaint(covariant _JoystickPainter oldDelegate) => oldDelegate.knob != knob;
}
