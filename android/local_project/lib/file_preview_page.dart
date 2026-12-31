// 文件阅读页（1.4.10 设计稿；1.4.12 起媒体不再经过本页——点视频/音频由文件页直接打开内置播放器 PlayActivity）：
// · 文本阅读器：等宽字体、前 256KB（截断提示）、查找（高亮）、换行开关、深浅色切换、可选中；UTF-8 失败用平台 GBK 兜底；
// · 关闭/断线：closePreview 释放内存并自动退出；图片请用 FileImageViewerPage（看图器），这里仅保留兜底显示。
import 'dart:async';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';

import 'app_theme.dart';
import 'file_share.dart';
import 'updater.dart';

class FilePreviewPage extends StatefulWidget {
  const FilePreviewPage({super.key, required this.controller});

  final FsController controller;

  @override
  State<FilePreviewPage> createState() => _FilePreviewPageState();
}

class _FilePreviewPageState extends State<FilePreviewPage> {
  bool _popping = false;
  bool _decoding = false;
  Uint8List? _decodedFor;
  String? _text;
  String? _decodeError;
  bool _truncated = false;

  // 阅读器选项
  bool _dark = false;
  bool _wrap = true;
  bool _searchOn = false;
  final TextEditingController _queryCtl = TextEditingController();
  String _query = '';

  FsController get _c => widget.controller;

  @override
  void initState() {
    super.initState();
    _c.addListener(_onPreviewChanged);
    final p = _c.preview;
    if (p != null && !p.loading && p.kind == FsPreviewKind.text && p.bytes != null) _decode(p);
  }

  @override
  void dispose() {
    _c.removeListener(_onPreviewChanged);
    _queryCtl.dispose();
    final c = _c;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      try {
        if (c.preview != null) c.closePreview();
      } catch (_) {}
    });
    super.dispose();
  }

  void _safeSetState() {
    if (!mounted) return;
    if (WidgetsBinding.instance.schedulerPhase == SchedulerPhase.persistentCallbacks) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) setState(() {});
      });
      return;
    }
    setState(() {});
  }

  void _onPreviewChanged() {
    if (!mounted) return;
    final p = _c.preview;
    if (p == null) {
      // 会话断开 / 预览被取消 / 已关闭 → 自动退出预览页
      _schedulePop();
      return;
    }
    if (p.kind == FsPreviewKind.text && !p.loading && p.error == null && p.bytes != null) _decode(p);
    _safeSetState();
  }

  void _schedulePop() {
    if (_popping) return;
    _popping = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) Navigator.of(context).maybePop();
    });
  }

  Future<void> _decode(FsPreview p) async {
    final bytes = p.bytes;
    if (bytes == null || identical(_decodedFor, bytes) || _decoding) return;
    _decodedFor = bytes;
    setState(() {
      _decoding = true;
      _text = null;
      _decodeError = null;
      _truncated = p.truncated;
    });
    final text = await decodeTextBytes(bytes, gbkDecoder: Updater.decodeGbk, truncated: p.truncated);
    if (!mounted || !identical(_c.preview?.bytes, bytes)) return;
    setState(() {
      _text = text;
      _decoding = false;
    });
  }

  /// 阅读器「下载到手机」：重新走 fs_dl 下载到 shared/（文件页底部 dock 显示进度）。
  void _downloadToPhone(FsPreview p) {
    final path = p.path;
    if (path == null) {
      showYYToast(context, '暂时无法下载，请返回列表重试', error: true);
      return;
    }
    final ok = _c.download(p.name, path);
    if (!ok) {
      if (mounted && _c.lastError != null) showYYToast(context, _c.lastError!, error: true);
      return;
    }
    if (mounted) showYYToast(context, '已开始下载到手机');
  }

  void _retryText(FsPreview p) {
    final path = p.path;
    if (path == null) return;
    final ok = _c.startPreview(name: p.name, path: path, kind: FsPreviewKind.text, size: p.total);
    if (!ok && mounted && _c.lastError != null) showYYToast(context, _c.lastError!, error: true);
  }

  // ------------------------------------------------------------------ 构建

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: _c,
      builder: (context, _) {
        final p = _c.preview;
        if (p == null) return const ColoredBox(color: YYColors.bg1);
        final isText = p.kind == FsPreviewKind.text;
        // 媒体走内置播放器（PlayActivity），本页不承载媒体、也不再显示任何中间页
        if (p.kind == FsPreviewKind.media) return const ColoredBox(color: YYColors.bg1);
        final dark = isText && _dark;
        // 1.5.50：浅色阅读底改为 bg1（与首页/文件列表同一浅色 token）；深色阅读保持 darkBg
        final bg = dark ? YYColors.darkBg : YYColors.bg1;
        return Scaffold(
          backgroundColor: bg,
          body: SafeArea(
            child: Column(
              children: [
                _header(p, dark),
                Container(height: 1, color: dark ? const Color(0xFF232834) : YYColors.line),
                if (isText && _searchOn) _searchBar(dark),
                Expanded(child: _body(p, dark)),
              ],
            ),
          ),
        );
      },
    );
  }

  Color _fg(bool dark) => dark ? const Color(0xFFF4F6FB) : YYColors.ink;
  Color _sub(bool dark) => dark ? const Color(0xFF98A1B3) : YYColors.muted;

  Widget _header(FsPreview p, bool dark) {
    final fg = _fg(dark);
    final sub = _sub(dark);
    final isText = p.kind == FsPreviewKind.text;
    return SizedBox(
      height: 56,
      child: Padding(
        padding: const EdgeInsets.only(right: 2),
        child: Row(
          children: [
            YYHitBox(
              semanticLabel: '返回',
              onTap: () => Navigator.of(context).maybePop(),
              child: Icon(Icons.chevron_left_rounded, size: 28, color: fg),
            ),
            Expanded(
              child: Column(
                mainAxisAlignment: MainAxisAlignment.center,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    p.name,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: fg, height: 1.4),
                  ),
                  Text(
                    isText
                        ? '文本阅读${p.total > 0 ? ' · ${fsBytesText(p.total)}' : ''}'
                        : '图片',
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 11, color: sub, height: 1.4),
                  ),
                ],
              ),
            ),
            if (isText) ...[
              YYHitBox(
                semanticLabel: _searchOn ? '关闭查找' : '查找文本',
                onTap: () => setState(() {
                  _searchOn = !_searchOn;
                  if (!_searchOn) {
                    _query = '';
                    _queryCtl.clear();
                  }
                }),
                child: Icon(Icons.search_rounded, size: 20, color: _searchOn ? YYColors.primary : fg),
              ),
              YYHitBox(
                semanticLabel: _wrap ? '关闭自动换行' : '开启自动换行',
                onTap: () => setState(() => _wrap = !_wrap),
                child: Icon(Icons.wrap_text_rounded, size: 20, color: _wrap ? YYColors.primary : fg),
              ),
              YYHitBox(
                semanticLabel: _dark ? '浅色阅读' : '深色阅读',
                onTap: () => setState(() => _dark = !_dark),
                child: Icon(_dark ? Icons.light_mode_rounded : Icons.dark_mode_outlined, size: 20, color: fg),
              ),
            ],
            if (isText && !p.loading)
              YYHitBox(
                semanticLabel: '下载到手机',
                onTap: () => _downloadToPhone(p),
                child: Icon(Icons.download_rounded, size: 20, color: fg),
              ),
          ],
        ),
      ),
    );
  }

  int _countMatches(String text, String query) {
    if (query.isEmpty) return 0;
    final lower = text.toLowerCase();
    final q = query.toLowerCase();
    var n = 0;
    var start = 0;
    while (true) {
      final i = lower.indexOf(q, start);
      if (i < 0) break;
      n++;
      start = i + q.length;
    }
    return n;
  }

  Widget _searchBar(bool dark) {
    final fg = _fg(dark);
    final sub = _sub(dark);
    final count = _text == null || _query.isEmpty ? 0 : _countMatches(_text!, _query);
    return Padding(
      padding: const EdgeInsets.fromLTRB(12, 0, 4, 8),
      child: Container(
        height: 48,
        padding: const EdgeInsets.only(left: 12),
        decoration: BoxDecoration(
          color: dark ? const Color(0xFF171A22) : YYColors.surface2,
          borderRadius: BorderRadius.circular(12),
          border: Border.all(color: dark ? const Color(0xFF2A303D) : YYColors.line),
        ),
        child: Row(
          children: [
            Icon(Icons.search_rounded, size: 18, color: sub),
            const SizedBox(width: 8),
            Expanded(
              child: TextField(
                controller: _queryCtl,
                style: TextStyle(fontSize: 15, color: fg),
                decoration: InputDecoration(
                  isCollapsed: true,
                  border: InputBorder.none,
                  hintText: '在文档中查找',
                  hintStyle: TextStyle(fontSize: 14, color: sub),
                ),
                onChanged: (v) => setState(() => _query = v.trim()),
              ),
            ),
            if (_query.isNotEmpty)
              Padding(
                padding: const EdgeInsets.only(left: 8),
                child: Text('$count 处', style: TextStyle(fontSize: 12, color: sub)),
              ),
            YYHitBox(
              semanticLabel: '清空查找',
              onTap: () => setState(() {
                _query = '';
                _queryCtl.clear();
              }),
              child: Icon(Icons.close_rounded, size: 18, color: sub),
            ),
          ],
        ),
      ),
    );
  }

  List<InlineSpan> _buildSpans(String text, String query, bool dark, TextStyle highlight) {
    if (query.isEmpty) {
      return [TextSpan(text: text.isEmpty ? '（空文件）' : text)];
    }
    final spans = <InlineSpan>[];
    final lower = text.toLowerCase();
    final q = query.toLowerCase();
    var start = 0;
    while (true) {
      final i = lower.indexOf(q, start);
      if (i < 0) break;
      if (i > start) spans.add(TextSpan(text: text.substring(start, i)));
      spans.add(TextSpan(text: text.substring(i, i + q.length), style: highlight));
      start = i + q.length;
    }
    if (start < text.length) spans.add(TextSpan(text: text.substring(start)));
    if (spans.isEmpty) spans.add(TextSpan(text: text.isEmpty ? '（空文件）' : text));
    return spans;
  }

  Widget _body(FsPreview p, bool dark) {
    switch (p.kind) {
      case FsPreviewKind.media:
        // 1.4.12：媒体直达内置播放器，这里不再有中间页
        return const SizedBox.shrink();
      case FsPreviewKind.text:
        return _readerBody(p, dark);
      case FsPreviewKind.image:
        return _fallbackImageBody(p, dark);
    }
  }

  // ------------------------------------------------------------------ 文本阅读器

  Widget _readerBody(FsPreview p, bool dark) {
    if (p.loading) {
      final pct = p.total > 0 ? (p.fraction * 100).round() : null;
      return Center(
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 36),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              const CircularProgressIndicator(),
              const SizedBox(height: 14),
              Text('正在打开文档…', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: _fg(dark))),
              const SizedBox(height: 8),
              Text(p.total > 0 ? '$pct%' : '', style: TextStyle(fontSize: 12, color: _sub(dark))),
              const SizedBox(height: 10),
              TextButton(
                onPressed: () => _c.closePreview(),
                child: Text('取消', style: TextStyle(fontSize: 14, color: _sub(dark))),
              ),
            ],
          ),
        ),
      );
    }
    if (p.error != null || _decodeError != null) {
      return _failView(
        dark: dark,
        icon: Icons.description_outlined,
        title: '这个文件暂时打不开',
        desc: '可以重试，或返回列表下载到手机后用其它应用打开。',
        onRetry: () => _retryText(p),
      );
    }
    if (_decoding || _text == null) {
      return Center(child: CircularProgressIndicator(color: dark ? const Color(0xFFB3A7FF) : YYColors.primary));
    }
    // 1.5.50：按设计稿统一文本层级——首行标题 13.5/700、以「—」开头的分隔小标题 12/600 品牌紫、
    // 其余正文 12 / 行高 22dp；搜索高亮/换行/深浅色/下载逻辑不变。
    final bodyStyle = TextStyle(
      fontSize: 12,
      height: 22 / 12,
      color: dark ? const Color(0xFFE6E9F5) : YYColors.ink2,
    );
    final highlight = TextStyle(
      backgroundColor: dark ? const Color(0xFF6B5B1F) : const Color(0xFFFFE58F),
      color: dark ? Colors.white : YYColors.ink,
    );
    final lines = _text!.split('\n');
    final spans = <InlineSpan>[];
    if (_text!.isEmpty) spans.add(TextSpan(text: '（空文件）', style: bodyStyle));
    for (var i = 0; i < lines.length; i++) {
      final raw = lines[i];
      final t = raw.trim();
      TextStyle lineStyle;
      if (i == 0 && t.isNotEmpty) {
        lineStyle = bodyStyle.copyWith(fontSize: 13.5, fontWeight: FontWeight.w700, color: _fg(dark), height: 22 / 13.5);
      } else if (t.startsWith('—')) {
        lineStyle = bodyStyle.copyWith(fontWeight: FontWeight.w600, color: dark ? const Color(0xFFB3A7FF) : YYColors.primary);
      } else {
        lineStyle = bodyStyle;
      }
      if (raw.isEmpty) {
        spans.add(TextSpan(text: '', style: lineStyle));
      } else {
        spans.add(TextSpan(style: lineStyle, children: _buildSpans(raw, _query, dark, highlight)));
      }
      if (i < lines.length - 1) spans.add(TextSpan(text: '\n', style: bodyStyle));
    }
    final Widget content = _wrap
        ? Text.rich(TextSpan(style: bodyStyle, children: spans))
        : SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: Text.rich(TextSpan(style: bodyStyle, children: spans), softWrap: false),
          );
    return Column(
      children: [
        if (_truncated)
          Container(
            margin: const EdgeInsets.fromLTRB(12, 0, 12, 8),
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
            decoration: BoxDecoration(
              color: dark ? const Color(0xFF2A2618) : YYColors.warnSoft,
              borderRadius: BorderRadius.circular(12),
            ),
            child: Text(
              '仅显示前 256KB，完整内容请下载到手机查看',
              style: TextStyle(fontSize: 12, color: dark ? const Color(0xFFFFD8A1) : YYColors.warn, height: 1.45),
            ),
          ),
        Expanded(
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(20, 8, 20, 28),
            child: SelectionArea(child: content),
          ),
        ),
      ],
    );
  }

  // ------------------------------------------------------------------ 兜底图片显示（正常走看图器 FileImageViewerPage）

  Widget _fallbackImageBody(FsPreview p, bool dark) {
    if (p.loading) return Center(child: CircularProgressIndicator(color: dark ? const Color(0xFFB3A7FF) : YYColors.primary));
    final bytes = p.bytes;
    if (bytes == null) {
      return _failView(
        dark: dark,
        icon: Icons.broken_image_outlined,
        title: '这张图片暂时看不了',
        desc: '可以重试，或下载到手机查看。',
        onRetry: () => _c.startPreview(name: p.name, path: p.path ?? '', kind: FsPreviewKind.image, size: p.total),
      );
    }
    return InteractiveViewer(
      minScale: 1,
      maxScale: 6,
      child: Center(child: Image.memory(bytes, gaplessPlayback: true, fit: BoxFit.contain)),
    );
  }

  Widget _failView({
    required bool dark,
    required IconData icon,
    required String title,
    required String desc,
    required VoidCallback onRetry,
  }) {
    return Center(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 30),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(
              width: 72,
              height: 72,
              alignment: Alignment.center,
              decoration: BoxDecoration(color: dark ? const Color(0xFF1E222C) : YYColors.surface3, shape: BoxShape.circle),
              child: Icon(icon, size: 32, color: dark ? const Color(0xFF98A1B3) : YYColors.muted),
            ),
            const SizedBox(height: 16),
            Text(title, textAlign: TextAlign.center, style: TextStyle(fontSize: 17, fontWeight: FontWeight.w600, color: _fg(dark), height: 1.45)),
            const SizedBox(height: 8),
            Text(desc, textAlign: TextAlign.center, style: TextStyle(fontSize: 13, color: _sub(dark), height: 1.55)),
            const SizedBox(height: 20),
            YYPrimaryButton(label: '重试', onTap: onRetry, expand: false, height: 48),
            const SizedBox(height: 8),
            TextButton(
              onPressed: () => Navigator.of(context).maybePop(),
              child: Text('返回列表', style: TextStyle(fontSize: 14, color: _sub(dark))),
            ),
          ],
        ),
      ),
    );
  }
}
