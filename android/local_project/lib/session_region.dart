// 1.4.11 手机端局部区域渲染（框选区域）：协议消息、主机状态、选区几何、选区遮罩与「区域模式」徽标。
// 协议：
//   手机 → 主机  {"t":"region","x":<int>,"y":<int>,"w":<int>,"h":<int>}   （主机屏幕像素；全屏 w:0,h:0）
//   主机 → 手机  {"t":"region_state","x","y","w","h","active":true|false}（active=false 隐藏徽标）
//   区域模式下的触摸：{"t":"move","x":<区域内 0..1>,"y":<区域内 0..1>,"relTo":"region"}（非区域模式不带 relTo）
// 选区显示尺寸 = 视频在手机上的 contain 显示矩形；主机像素 = 归一化 × 主机整屏像素（最小 64×64）。
import 'dart:math' as math;

import 'package:flutter/material.dart';

import 'app_theme.dart';

/// 主机屏幕像素区域（x,y,w,h）；全屏 = w/h 为 0 且 active=false。
class HostRegion {
  const HostRegion(this.x, this.y, this.w, this.h, {this.active = false});

  final int x;
  final int y;
  final int w;
  final int h;
  final bool active;

  bool get isFull => !active || w <= 0 || h <= 0;

  static const HostRegion full = HostRegion(0, 0, 0, 0);

  @override
  bool operator ==(Object other) =>
      other is HostRegion && other.x == x && other.y == y && other.w == w && other.h == h && other.active == active;

  @override
  int get hashCode => Object.hash(x, y, w, h, active);
}

/// 发主机的 region 消息（全屏传 w/h=0）。
Map<String, dynamic> regionMessage({int x = 0, int y = 0, int w = 0, int h = 0}) {
  return <String, dynamic>{'t': 'region', 'x': x, 'y': y, 'w': w, 'h': h};
}

/// 全屏 region 消息（w:0,h:0）。
Map<String, dynamic> fullRegionMessage() => regionMessage();

int _toInt(Object? v) {
  if (v is num) return v.toInt();
  if (v is String) return int.tryParse(v.trim()) ?? 0;
  return 0;
}

/// 解析主机回包 region_state；不是 region_state 返回 null。active=false / 尺寸无效 → HostRegion.full（inactive）。
HostRegion? parseRegionState(Map<String, dynamic> m) {
  if ((m['t'] ?? '').toString() != 'region_state') return null;
  final active = m['active'] == true;
  final w = _toInt(m['w']);
  final h = _toInt(m['h']);
  if (!active || w <= 0 || h <= 0) return HostRegion.full;
  return HostRegion(_toInt(m['x']), _toInt(m['y']), w, h, active: true);
}

/// 触摸/拖动消息：保持现有字段名 x/y（归一化）；区域模式下追加 relTo:"region"（坐标为区域内 0..1）。
Map<String, dynamic> moveMessage({required double x, required double y, required bool regionMode}) {
  return <String, dynamic>{
    't': 'move',
    'x': x,
    'y': y,
    if (regionMode) 'relTo': 'region',
  };
}

// ------------------------------------------------------------------ 选区几何（显示坐标 = 手机上视频画面显示矩形内的本地坐标）

/// 选区在显示坐标内的最小尺寸：按主机像素最小 64 折算到显示尺寸。
Size regionMinDisplaySize(Size displaySize, Size frameSize, {int minHostPx = 64}) {
  final dw = displaySize.width <= 0 ? 1.0 : displaySize.width;
  final dh = displaySize.height <= 0 ? 1.0 : displaySize.height;
  final fw = frameSize.width <= 0 ? 1.0 : frameSize.width;
  final fh = frameSize.height <= 0 ? 1.0 : frameSize.height;
  return Size(math.min(dw, minHostPx * dw / fw), math.min(dh, minHostPx * dh / fh));
}

/// 显示坐标选区 → 主机像素矩形（并保证 ≥minHostPx；超界向内收）。
Rect regionDisplayToHost(Rect sel, Size displaySize, Size frameSize, {int minHostPx = 64}) {
  final dw = displaySize.width <= 0 ? 1.0 : displaySize.width;
  final dh = displaySize.height <= 0 ? 1.0 : displaySize.height;
  final fw = math.max(1, frameSize.width.round());
  final fh = math.max(1, frameSize.height.round());
  var w = (sel.width / dw * fw).round();
  var h = (sel.height / dh * fh).round();
  w = w.clamp(math.min(minHostPx, fw), fw).toInt();
  h = h.clamp(math.min(minHostPx, fh), fh).toInt();
  var x = (sel.left / dw * fw).round();
  var y = (sel.top / dh * fh).round();
  x = x.clamp(0, fw - w).toInt();
  y = y.clamp(0, fh - h).toInt();
  return Rect.fromLTWH(x.toDouble(), y.toDouble(), w.toDouble(), h.toDouble());
}

/// 主机像素矩形 → 显示坐标选区。
Rect regionHostToDisplay(Rect host, Size displaySize, Size frameSize) {
  final dw = displaySize.width;
  final dh = displaySize.height;
  final fw = frameSize.width <= 0 ? 1.0 : frameSize.width;
  final fh = frameSize.height <= 0 ? 1.0 : frameSize.height;
  return Rect.fromLTWH(host.left / fw * dw, host.top / fh * dh, host.width / fw * dw, host.height / fh * dh);
}

/// 显示坐标选区 → 归一化（0..1，相对整屏）。
Rect regionDisplayToNormalized(Rect sel, Size displaySize) {
  final dw = displaySize.width <= 0 ? 1.0 : displaySize.width;
  final dh = displaySize.height <= 0 ? 1.0 : displaySize.height;
  return Rect.fromLTRB(
    (sel.left / dw).clamp(0.0, 1.0),
    (sel.top / dh).clamp(0.0, 1.0),
    (sel.right / dw).clamp(0.0, 1.0),
    (sel.bottom / dh).clamp(0.0, 1.0),
  );
}

/// 归一化选区（0..1）→ 显示坐标选区。
Rect regionNormalizedToDisplay(Rect norm, Size displaySize) {
  return Rect.fromLTRB(
    norm.left.clamp(0.0, 1.0) * displaySize.width,
    norm.top.clamp(0.0, 1.0) * displaySize.height,
    norm.right.clamp(0.0, 1.0) * displaySize.width,
    norm.bottom.clamp(0.0, 1.0) * displaySize.height,
  );
}

/// 选区在显示坐标内夹紧（0..displaySize）。
Rect regionClampSelection(Rect r, Size displaySize) {
  final l = r.left.clamp(0.0, displaySize.width).toDouble();
  final t = r.top.clamp(0.0, displaySize.height).toDouble();
  final rr = r.right.clamp(0.0, displaySize.width).toDouble();
  final b = r.bottom.clamp(0.0, displaySize.height).toDouble();
  return Rect.fromLTRB(math.min(l, rr), math.min(t, b), math.max(l, rr), math.max(t, b));
}

/// 当前选区的人读像素文本：`x=.., y=.., w=.., h=..`（主机像素）。
String regionLabel(Rect sel, Size displaySize, Size frameSize) {
  final h = regionDisplayToHost(sel, displaySize, frameSize);
  return 'x=${h.left.round()}, y=${h.top.round()}, w=${h.width.round()}, h=${h.height.round()}';
}

enum RegionHandle { topLeft, topRight, bottomLeft, bottomRight, move }

/// 手势落点判定：四角手柄（半径 [radius]）优先；选区内 → 整体拖动；否则 null（画新矩形）。
RegionHandle? regionHitTest(Rect? sel, Offset p, {double radius = 28}) {
  if (sel == null) return null;
  bool near(Offset c) => (p - c).distance <= radius;
  if (near(sel.topLeft)) return RegionHandle.topLeft;
  if (near(sel.topRight)) return RegionHandle.topRight;
  if (near(sel.bottomLeft)) return RegionHandle.bottomLeft;
  if (near(sel.bottomRight)) return RegionHandle.bottomRight;
  if (sel.contains(p)) return RegionHandle.move;
  return null;
}

/// 整体拖动（保持尺寸，夹紧在显示区内）。
Rect regionMoveSelection(Rect sel, Offset delta, Size displaySize) {
  final w = math.min(sel.width, displaySize.width);
  final h = math.min(sel.height, displaySize.height);
  final left = (sel.left + delta.dx).clamp(0.0, math.max(0.0, displaySize.width - w)).toDouble();
  final top = (sel.top + delta.dy).clamp(0.0, math.max(0.0, displaySize.height - h)).toDouble();
  return Rect.fromLTWH(left, top, w, h);
}

/// 角手柄缩放（保持对角不动；最小尺寸 [minSize]；夹紧在显示区内）。
Rect regionResizeSelection(Rect sel, RegionHandle handle, Offset delta, Size displaySize, Size minSize) {
  final minW = math.min(minSize.width, displaySize.width);
  final minH = math.min(minSize.height, displaySize.height);
  var l = sel.left, t = sel.top, r = sel.right, b = sel.bottom;
  switch (handle) {
    case RegionHandle.topLeft:
      l = (sel.left + delta.dx).clamp(0.0, sel.right - minW).toDouble();
      t = (sel.top + delta.dy).clamp(0.0, sel.bottom - minH).toDouble();
      break;
    case RegionHandle.topRight:
      r = (sel.right + delta.dx).clamp(sel.left + minW, displaySize.width).toDouble();
      t = (sel.top + delta.dy).clamp(0.0, sel.bottom - minH).toDouble();
      break;
    case RegionHandle.bottomLeft:
      l = (sel.left + delta.dx).clamp(0.0, sel.right - minW).toDouble();
      b = (sel.bottom + delta.dy).clamp(sel.top + minH, displaySize.height).toDouble();
      break;
    case RegionHandle.bottomRight:
      r = (sel.right + delta.dx).clamp(sel.left + minW, displaySize.width).toDouble();
      b = (sel.bottom + delta.dy).clamp(sel.top + minH, displaySize.height).toDouble();
      break;
    case RegionHandle.move:
      return regionMoveSelection(sel, delta, displaySize);
  }
  return Rect.fromLTRB(l, t, r, b);
}

/// 新画矩形（两点 → 夹紧后的正矩形）。
Rect regionDrawSelection(Offset a, Offset b, Size displaySize) {
  return regionClampSelection(Rect.fromPoints(a, b), displaySize);
}

// ------------------------------------------------------------------ 选区遮罩 UI

/// 覆盖在视频画面显示矩形上的选区遮罩：
/// · 手指拖拽画矩形（超出画面自动夹紧）；四角手柄（28px 命中）缩放；选区内部整体拖动；点选区外重新画；
/// · 显示主机像素 `x=.., y=.., w=.., h=..`；最小 64×64 主机像素；
/// · 底部「取消」「确定区域」按钮（48 高命中）。
class RegionSelectOverlay extends StatefulWidget {
  const RegionSelectOverlay({
    super.key,
    required this.displaySize,
    required this.frameSize,
    this.initial,
    required this.onConfirm,
    required this.onCancel,
    this.minHostPx = 64,
  });

  /// 视频画面在手机上的显示尺寸（contain 矩形）。
  final Size displaySize;

  /// 主机整屏像素（如 1920×1080）。
  final Size frameSize;

  /// 初始选区（归一化 0..1，相对整屏）；null 表示未选。
  final Rect? initial;

  /// 确定：回传主机像素 (x, y, w, h)。
  final void Function(int x, int y, int w, int h) onConfirm;
  final VoidCallback onCancel;
  final int minHostPx;

  @override
  State<RegionSelectOverlay> createState() => _RegionSelectOverlayState();
}

class _RegionSelectOverlayState extends State<RegionSelectOverlay> {
  Rect? _sel;
  RegionHandle? _handle;
  bool _drawing = false;
  Offset _start = Offset.zero;

  Size get _disp => widget.displaySize;
  Size get _minSize => regionMinDisplaySize(_disp, widget.frameSize, minHostPx: widget.minHostPx);

  @override
  void initState() {
    super.initState();
    final init = widget.initial;
    if (init != null && init.width > 0.001 && init.height > 0.001) {
      _sel = regionClampSelection(regionNormalizedToDisplay(init, _disp), _disp);
    }
  }

  void _onPanStart(DragStartDetails d) {
    _start = d.localPosition;
    final hit = regionHitTest(_sel, d.localPosition);
    if (hit == null) {
      _drawing = true;
      _handle = null;
      setState(() => _sel = Rect.fromPoints(_start, _start));
    } else {
      _drawing = false;
      _handle = hit;
    }
  }

  void _onPanUpdate(DragUpdateDetails d) {
    if (_drawing) {
      setState(() => _sel = regionDrawSelection(_start, d.localPosition, _disp));
      return;
    }
    final h = _handle;
    final base = _sel;
    if (h == null || base == null) return;
    setState(() {
      _sel = h == RegionHandle.move
          ? regionMoveSelection(base, d.localPosition - _start, _disp)
          : regionResizeSelection(base, h, d.localPosition - _start, _disp, _minSize);
    });
  }

  void _onPanEnd(DragEndDetails d) {
    _drawing = false;
    _handle = null;
    final sel = _sel;
    if (sel == null) return;
    if (sel.width < 2 && sel.height < 2) {
      // 只是点了一下（没拖出矩形）：清空选区，等待重画
      setState(() => _sel = null);
      return;
    }
    // 不足最小 64 主机像素 → 以左上角为锚点放大到最小（并夹紧）
    final minW = _minSize.width, minH = _minSize.height;
    if (sel.width < minW || sel.height < minH) {
      var l = sel.left, t = sel.top;
      var w = math.max(sel.width, minW);
      var h = math.max(sel.height, minH);
      if (l + w > _disp.width) l = math.max(0, _disp.width - w);
      if (t + h > _disp.height) t = math.max(0, _disp.height - h);
      setState(() => _sel = Rect.fromLTWH(l, t, w, h));
    }
  }

  void _confirm() {
    final sel = _sel;
    if (sel == null) return;
    final host = regionDisplayToHost(sel, _disp, widget.frameSize, minHostPx: widget.minHostPx);
    widget.onConfirm(host.left.round(), host.top.round(), host.width.round(), host.height.round());
  }

  @override
  Widget build(BuildContext context) {
    final sel = _sel;
    final label = sel == null ? '' : regionLabel(sel, _disp, widget.frameSize);
    final valid = sel != null && sel.width >= _minSize.width - 0.01 && sel.height >= _minSize.height - 0.01;
    return SizedBox(
      width: _disp.width,
      height: _disp.height,
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onPanStart: _onPanStart,
        onPanUpdate: _onPanUpdate,
        onPanEnd: _onPanEnd,
        child: Stack(
          fit: StackFit.expand,
          children: [
            CustomPaint(painter: _RegionSelectionPainter(sel: sel)),
            // 像素尺寸提示（贴在选区上方或左上角）
            if (sel != null)
              Positioned(
                left: sel.left.clamp(0.0, math.max(0.0, _disp.width - 200)).toDouble() + 4,
                top: sel.top >= 30 ? sel.top - 30 : sel.top + 4,
                child: Container(
                  padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 5),
                  decoration: BoxDecoration(
                    color: const Color(0xCC0E121C),
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(color: Colors.white24),
                  ),
                  child: Text(
                    label,
                    style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: Color(0xFFF4F6FB), height: 1.2),
                  ),
                ),
              ),
            Positioned(
              left: 0,
              right: 0,
              bottom: 8,
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  const Text(
                    '手指拖拽画选区 · 四角手柄缩放 · 选区内拖动可整体移动 · 最小 64×64',
                    textAlign: TextAlign.center,
                    style: TextStyle(fontSize: 12, color: Color(0xCCE6E9F5), height: 1.4),
                  ),
                  const SizedBox(height: 8),
                  Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      YYSoftButton(
                        label: '取消',
                        height: 48,
                        expand: false,
                        color: Colors.white,
                        background: const Color(0xCC1B1F35),
                        borderColor: const Color(0x33FFFFFF),
                        onTap: widget.onCancel,
                      ),
                      const SizedBox(width: 12),
                      YYPrimaryButton(label: '确定区域', height: 48, expand: false, onTap: valid ? _confirm : null),
                    ],
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _RegionSelectionPainter extends CustomPainter {
  _RegionSelectionPainter({required this.sel});
  final Rect? sel;

  @override
  void paint(Canvas canvas, Size size) {
    final full = Path()..addRect(Offset.zero & size);
    final dim = Paint()..color = const Color(0x99000000);
    if (sel == null || sel!.width <= 0 || sel!.height <= 0) {
      canvas.drawPath(full, dim);
      return;
    }
    final hole = Path()..addRRect(RRect.fromRectAndRadius(sel!, const Radius.circular(2)));
    final cut = Path.combine(PathOperation.difference, full, hole);
    canvas.drawPath(cut, dim);
    // 选区边框（白色 2px）+ 角手柄
    final border = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 2
      ..color = Colors.white;
    canvas.drawRect(sel!, border);
    // 辅助线（三分线）
    final guide = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1
      ..color = const Color(0x55FFFFFF);
    for (var i = 1; i <= 2; i++) {
      final dx = sel!.left + sel!.width * i / 3;
      final dy = sel!.top + sel!.height * i / 3;
      canvas.drawLine(Offset(dx, sel!.top), Offset(dx, sel!.bottom), guide);
      canvas.drawLine(Offset(sel!.left, dy), Offset(sel!.right, dy), guide);
    }
    final handleFill = Paint()..color = Colors.white;
    final handleBorder = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 2
      ..color = YYColors.primary;
    for (final c in [sel!.topLeft, sel!.topRight, sel!.bottomLeft, sel!.bottomRight]) {
      final r = Rect.fromCenter(center: c, width: 16, height: 16);
      canvas.drawRRect(RRect.fromRectAndRadius(r, const Radius.circular(4)), handleFill);
      canvas.drawRRect(RRect.fromRectAndRadius(r, const Radius.circular(4)), handleBorder);
    }
  }

  @override
  bool shouldRepaint(covariant _RegionSelectionPainter oldDelegate) => oldDelegate.sel != sel;
}

/// 「区域模式 · 800×600」徽标 +「全屏」按钮（active=false 时隐藏）。
class RegionModeBadge extends StatelessWidget {
  const RegionModeBadge({super.key, required this.region, required this.onFullscreen});

  final HostRegion region;
  final VoidCallback onFullscreen;

  @override
  Widget build(BuildContext context) {
    if (!region.active) return const SizedBox.shrink();
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        Container(
          height: 36,
          padding: const EdgeInsets.symmetric(horizontal: 12),
          decoration: BoxDecoration(
            color: const Color(0xD90E121C),
            borderRadius: BorderRadius.circular(999),
            border: Border.all(color: const Color(0x33FFFFFF)),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              const Icon(Icons.crop_free_rounded, size: 16, color: Color(0xFF8FE3C0)),
              const SizedBox(width: 6),
              Text(
                '区域模式 · ${region.w}×${region.h}',
                style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: Color(0xFFF2F4FF), height: 1.2),
              ),
            ],
          ),
        ),
        const SizedBox(width: 8),
        Semantics(
          button: true,
          label: '全屏',
          child: GestureDetector(
            behavior: HitTestBehavior.opaque,
            onTap: onFullscreen,
            child: Container(
              constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
              alignment: Alignment.center,
              padding: const EdgeInsets.symmetric(horizontal: 12),
              decoration: BoxDecoration(
                color: const Color(0xD90E121C),
                borderRadius: BorderRadius.circular(12),
                border: Border.all(color: const Color(0x33FFFFFF)),
              ),
              child: const Text('全屏', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: Color(0xFFE6E9F5), height: 1.2)),
            ),
          ),
        ),
      ],
    );
  }
}
