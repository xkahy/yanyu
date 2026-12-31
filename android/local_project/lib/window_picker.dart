// 1.5.3 渲染指定窗口（手机会话侧栏）：协议与 Windows 1.7.1 对端一致（经现有 xk DataChannel 文本 JSON，字段一字不差）：
//   手机→主机：{"t":"win_get"} 请求列表；{"t":"win_select","id":<hwnd>} 选窗口；{"t":"win_select","id":0} 回整屏
//   主机→手机：{"t":"win_list","wins":[{"id","title","app","x","y","w","h","min"}],"ts"}
//             {"t":"win_state","id","title","x","y","w","h","active","mode":"window"|"rect"|"full","min"}
// 主机只发送所选窗口的画面（WebRTC 一路），手机显示逻辑不变（contain/竖屏游戏顶部/按解码尺寸）；
// 窗口模式下触摸归一化坐标发 relTo:"region"（主机按窗口矩形映射）。
import 'package:flutter/material.dart';

/// 旧主机（不认识 win_get）超时时间：打开侧栏发 win_get 后 1.5s 没收到 win_list → 显示「当前电脑版不支持窗口渲染」。
const Duration kWinListTimeout = Duration(milliseconds: 1500);

/// 主机 win_list 里的一个窗口。
class WinInfo {
  const WinInfo({
    required this.id,
    required this.title,
    required this.app,
    required this.x,
    required this.y,
    required this.w,
    required this.h,
    required this.min,
  });

  final int id;
  final String title;
  final String app;
  final int x;
  final int y;
  final int w;
  final int h;
  final bool min;

  static int _i(Object? v, [int d = 0]) {
    if (v is num) return v.toInt();
    if (v is String) return int.tryParse(v.trim()) ?? d;
    return d;
  }

  static WinInfo? fromJson(dynamic j) {
    if (j is! Map) return null;
    final id = _i(j['id'], -1);
    if (id <= 0) return null;
    return WinInfo(
      id: id,
      title: (j['title'] ?? '').toString(),
      app: (j['app'] ?? '').toString(),
      x: _i(j['x']),
      y: _i(j['y']),
      w: _i(j['w']),
      h: _i(j['h']),
      min: j['min'] == true,
    );
  }
}

class WinListInfo {
  const WinListInfo({required this.wins, required this.ts});
  final List<WinInfo> wins;
  final int ts;
}

/// 解析主机 win_list；非 win_list / 非法返回 null。
WinListInfo? parseWinList(Map<String, dynamic> m) {
  if ((m['t'] ?? '').toString() != 'win_list') return null;
  final raw = m['wins'];
  if (raw is! List) return null;
  final wins = <WinInfo>[];
  for (final w in raw) {
    final info = WinInfo.fromJson(w);
    if (info != null) wins.add(info);
  }
  final rawTs = m['ts'];
  final ts = rawTs is num ? rawTs.toInt() : int.tryParse('${rawTs ?? ''}') ?? 0;
  return WinListInfo(wins: wins, ts: ts);
}

/// 主机 win_state：id/title/x/y/w/h/active/mode(window|rect|full)/min。
class WinState {
  const WinState({
    required this.id,
    required this.title,
    required this.x,
    required this.y,
    required this.w,
    required this.h,
    required this.active,
    required this.mode,
    required this.min,
  });

  final int id;
  final String title;
  final int x;
  final int y;
  final int w;
  final int h;
  final bool active;
  final String mode;
  final bool min;
}

/// 解析主机 win_state；非 win_state / 非法返回 null。mode 归一化为 window/rect/full（其它值按 full）。
WinState? parseWinState(Map<String, dynamic> m) {
  if ((m['t'] ?? '').toString() != 'win_state') return null;
  int i(Object? v) {
    if (v is num) return v.toInt();
    if (v is String) return int.tryParse(v.trim()) ?? 0;
    return 0;
  }

  final rawMode = (m['mode'] ?? '').toString().toLowerCase();
  final mode = (rawMode == 'window' || rawMode == 'rect' || rawMode == 'full') ? rawMode : 'full';
  return WinState(
    id: i(m['id']),
    title: (m['title'] ?? '').toString(),
    x: i(m['x']),
    y: i(m['y']),
    w: i(m['w']),
    h: i(m['h']),
    active: m['active'] == true,
    mode: mode,
    min: m['min'] == true,
  );
}

/// 当前是否处于「窗口模式」（主机只发该窗口画面）：active 且 id≠0 且 mode 为 window/rect。
bool winStateIsWindowMode(WinState? s) => s != null && s.active && s.id != 0 && (s.mode == 'window' || s.mode == 'rect');

/// 搜索过滤：按 应用名 或 窗口标题 包含匹配（不区分大小写）；空查询返回全部。
List<WinInfo> filterWinInfos(List<WinInfo> wins, String query) {
  final q = query.trim().toLowerCase();
  if (q.isEmpty) return wins;
  return wins.where((w) => w.title.toLowerCase().contains(q) || w.app.toLowerCase().contains(q)).toList();
}

Map<String, dynamic> winGetMessage() => <String, dynamic>{'t': 'win_get'};
Map<String, dynamic> winSelectMessage(int id) => <String, dynamic>{'t': 'win_select', 'id': id};

/// 会话内「窗口模式 · <title>」小徽标 +「整屏」按钮；窗口最小化时提示「窗口已最小化，显示整屏」。
class WindowModeBadge extends StatelessWidget {
  const WindowModeBadge({super.key, required this.title, required this.minimized, required this.onFullscreen});

  final String title;
  final bool minimized;
  final VoidCallback onFullscreen;

  @override
  Widget build(BuildContext context) {
    final label = minimized ? '窗口已最小化，显示整屏' : '窗口模式 · ${title.isEmpty ? '未命名窗口' : title}';
    return Container(
      constraints: const BoxConstraints(maxWidth: 280),
      padding: const EdgeInsets.fromLTRB(10, 4, 4, 4),
      decoration: BoxDecoration(
        color: const Color(0xE61B1F35),
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: Colors.white.withValues(alpha: 0.14)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(minimized ? Icons.warning_amber_rounded : Icons.web_asset_outlined, size: 14, color: minimized ? const Color(0xFFFFC46B) : const Color(0xFFB3A7FF)),
          const SizedBox(width: 6),
          Flexible(
            child: Text(
              label,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: Color(0xFFEFF1FB), height: 1.2),
            ),
          ),
          const SizedBox(width: 4),
          Semantics(
            button: true,
            label: '整屏',
            child: GestureDetector(
              behavior: HitTestBehavior.opaque,
              onTap: onFullscreen,
              child: Container(
                constraints: const BoxConstraints(minHeight: 36, minWidth: 48),
                padding: const EdgeInsets.symmetric(horizontal: 10),
                alignment: Alignment.center,
                decoration: BoxDecoration(
                  color: Colors.white.withValues(alpha: 0.12),
                  borderRadius: BorderRadius.circular(10),
                ),
                child: const Text('整屏', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Colors.white, height: 1.2)),
              ),
            ),
          ),
        ],
      ),
    );
  }
}

/// 会话右侧「对方打开的窗口」抽屉：标题 + 关闭 + 搜索框 + 顶部「整屏」选项 + 窗口列表。
/// 列表项 = 应用名 + 窗口标题 + 尺寸（w×h）；当前选中高亮；`min:true` 置灰标「已最小化」不可选；
/// 空列表「没有可预览的窗口」；无匹配「没有匹配的窗口」；旧主机（1.5s 无 win_list）「当前电脑版不支持窗口渲染」。
class WindowPanel extends StatelessWidget {
  const WindowPanel({
    super.key,
    required this.wins,
    required this.currentId,
    required this.windowActive,
    required this.query,
    required this.onQueryChanged,
    required this.onClose,
    required this.onSelect,
    required this.onFull,
    this.loading = false,
    this.gotList = false,
    this.unsupported = false,
  });

  final List<WinInfo> wins;
  final int currentId;
  final bool windowActive;
  final String query;
  final bool loading;
  final bool gotList;
  final bool unsupported;
  final ValueChanged<String> onQueryChanged;
  final VoidCallback onClose;
  final ValueChanged<WinInfo> onSelect;
  final VoidCallback onFull;

  /// 供测试断言：列表项底色（选中=品牌紫半透明；最小化=灰暗；普通=透明）。
  static Color itemBg({required bool selected, required bool minimized}) {
    if (selected) return const Color(0x33B3A7FF);
    if (minimized) return const Color(0x10FFFFFF);
    return const Color(0x00000000);
  }

  @override
  Widget build(BuildContext context) {
    final filtered = filterWinInfos(wins, query);
    Widget item({required Key key, required bool selected, required bool dimmed, required VoidCallback? onTap, required Widget child}) {
      return Padding(
        padding: const EdgeInsets.only(bottom: 6),
        child: Material(
          color: itemBg(selected: selected, minimized: dimmed),
          borderRadius: BorderRadius.circular(12),
          child: InkWell(
            key: key,
            borderRadius: BorderRadius.circular(12),
            onTap: onTap,
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 9),
              child: child,
            ),
          ),
        ),
      );
    }

    Widget content;
    if (unsupported) {
      content = const Padding(
        padding: EdgeInsets.symmetric(horizontal: 8, vertical: 18),
        child: Text('当前电脑版不支持窗口渲染', textAlign: TextAlign.center, style: TextStyle(fontSize: 13, color: Color(0xFFB9C1D6), height: 1.5)),
      );
    } else if (loading && !gotList) {
      content = const Padding(
        padding: EdgeInsets.symmetric(horizontal: 8, vertical: 18),
        child: Text('正在获取窗口列表…', textAlign: TextAlign.center, style: TextStyle(fontSize: 13, color: Color(0xFFB9C1D6), height: 1.5)),
      );
    } else {
      content = Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          // 顶部「整屏」选项
          item(
            key: const ValueKey('win-item-full'),
            selected: !windowActive,
            dimmed: false,
            onTap: onFull,
            child: Row(
              children: [
                Icon(Icons.fullscreen_rounded, size: 18, color: windowActive ? const Color(0xFFEFF1FB) : const Color(0xFFB3A7FF)),
                const SizedBox(width: 8),
                const Expanded(child: Text('整屏', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: Color(0xFFEFF1FB), height: 1.3))),
                if (!windowActive) const Text('当前', style: TextStyle(fontSize: 12, color: Color(0xFFB3A7FF), fontWeight: FontWeight.w600)),
              ],
            ),
          ),
          if (wins.isEmpty)
            const Padding(
              padding: EdgeInsets.symmetric(horizontal: 8, vertical: 18),
              child: Text('没有可预览的窗口', textAlign: TextAlign.center, style: TextStyle(fontSize: 13, color: Color(0xFFB9C1D6), height: 1.5)),
            )
          else if (filtered.isEmpty)
            const Padding(
              padding: EdgeInsets.symmetric(horizontal: 8, vertical: 18),
              child: Text('没有匹配的窗口', textAlign: TextAlign.center, style: TextStyle(fontSize: 13, color: Color(0xFFB9C1D6), height: 1.5)),
            )
          else
            for (final w in filtered)
              item(
                key: ValueKey('win-item-${w.id}'),
                selected: windowActive && w.id == currentId,
                dimmed: w.min,
                onTap: w.min ? null : () => onSelect(w),
                child: Row(
                  children: [
                    Icon(Icons.web_asset_outlined, size: 18, color: w.min ? const Color(0xFF7C8598) : const Color(0xFFB3A7FF)),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            w.app.isEmpty ? '应用' : w.app,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(fontSize: 12, color: w.min ? const Color(0xFF7C8598) : const Color(0xFFB3A7FF), height: 1.3),
                          ),
                          Text(
                            w.title.isEmpty ? '未命名窗口' : w.title,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: w.min ? const Color(0xFF8A93A6) : const Color(0xFFEFF1FB), height: 1.35),
                          ),
                          const SizedBox(height: 2),
                          Text(
                            '${w.w}×${w.h}',
                            style: TextStyle(fontSize: 12, color: w.min ? const Color(0xFF7C8598) : const Color(0xFF98A1B3), height: 1.3),
                          ),
                        ],
                      ),
                    ),
                    if (w.min) ...[
                      const SizedBox(width: 6),
                      const Text('已最小化', style: TextStyle(fontSize: 12, color: Color(0xFF8A93A6), height: 1.3)),
                    ] else if (windowActive && w.id == currentId) ...[
                      const SizedBox(width: 6),
                      const Text('当前', style: TextStyle(fontSize: 12, color: Color(0xFFB3A7FF), fontWeight: FontWeight.w600, height: 1.3)),
                    ],
                  ],
                ),
              ),
        ],
      );
    }

    return Container(
      decoration: const BoxDecoration(
        color: Color(0xEE171A22),
        borderRadius: BorderRadius.only(topLeft: Radius.circular(20), bottomLeft: Radius.circular(20)),
        border: Border(left: BorderSide(color: Color(0x33FFFFFF), width: 1)),
      ),
      child: SafeArea(
        top: false,
        left: false,
        bottom: false,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(14, 10, 8, 4),
              child: Row(
                children: [
                  const Expanded(
                    child: Text('对方打开的窗口', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: Color(0xFFEFF1FB), height: 1.3)),
                  ),
                  Semantics(
                    button: true,
                    label: '关闭窗口列表',
                    child: GestureDetector(
                      behavior: HitTestBehavior.opaque,
                      onTap: onClose,
                      child: const SizedBox(
                        width: 48,
                        height: 48,
                        child: Icon(Icons.close_rounded, size: 22, color: Color(0xFFB9C1D6)),
                      ),
                    ),
                  ),
                ],
              ),
            ),
            Padding(
              padding: const EdgeInsets.fromLTRB(12, 0, 12, 8),
              child: TextField(
                key: const ValueKey('win-search'),
                onChanged: onQueryChanged,
                style: const TextStyle(fontSize: 13, color: Color(0xFFEFF1FB)),
                decoration: InputDecoration(
                  isDense: true,
                  hintText: '搜索窗口或应用',
                  hintStyle: const TextStyle(fontSize: 13, color: Color(0xFF7C879B)),
                  prefixIcon: const Icon(Icons.search_rounded, size: 18, color: Color(0xFF7C879B)),
                  prefixIconConstraints: const BoxConstraints(minWidth: 36, minHeight: 36),
                  filled: true,
                  fillColor: const Color(0xFF1E222C),
                  contentPadding: const EdgeInsets.symmetric(horizontal: 10, vertical: 10),
                  enabledBorder: OutlineInputBorder(borderRadius: BorderRadius.circular(12), borderSide: const BorderSide(color: Color(0xFF2A303D))),
                  focusedBorder: OutlineInputBorder(borderRadius: BorderRadius.circular(12), borderSide: const BorderSide(color: Color(0xFFB3A7FF))),
                ),
              ),
            ),
            Expanded(
              child: SingleChildScrollView(
                padding: const EdgeInsets.fromLTRB(10, 2, 10, 14),
                child: content,
              ),
            ),
          ],
        ),
      ),
    );
  }
}
