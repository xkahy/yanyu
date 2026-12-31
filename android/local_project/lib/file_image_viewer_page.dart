// 图片看图器（1.4.10 设计稿）：全屏黑底、双指缩放 / 双击放大、左右滑同目录上一张/下一张（预取下一张）、
// 顶栏 文件名 + 序号 + 下载 / 分享；加载转圈；退出释放内存；不显示任何地址/技术文案。
import 'dart:async';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';

import 'app_theme.dart';
import 'file_share.dart';
import 'updater.dart';

class FileImageViewerPage extends StatefulWidget {
  const FileImageViewerPage({
    super.key,
    required this.controller,
    required this.images,
    required this.initialIndex,
  });

  final FsController controller;
  final List<FsEntry> images;
  final int initialIndex;

  @override
  State<FileImageViewerPage> createState() => _FileImageViewerPageState();
}

class _FileImageViewerPageState extends State<FileImageViewerPage> {
  late final PageController _pc;
  late int _index;
  final Map<String, Uint8List> _cache = {};
  final Map<String, String> _err = {};
  String? _requesting;

  bool _shareWaiting = false;
  String? _shareEntryName;

  FsController get _c => widget.controller;
  List<FsEntry> get _imgs => widget.images;

  @override
  void initState() {
    super.initState();
    _index = widget.initialIndex.clamp(0, _imgs.length - 1);
    _pc = PageController(initialPage: _index);
    _c.addListener(_onChanged);
    WidgetsBinding.instance.addPostFrameCallback((_) => _ensureCurrent());
  }

  @override
  void dispose() {
    _c.removeListener(_onChanged);
    _pc.dispose();
    // 释放还在进行中的图片预览读取（不落盘；预览页/看图器共用单槽 preview）
    final c = _c;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      try {
        if (c.preview?.kind == FsPreviewKind.image) c.closePreview();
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

  void _onChanged() {
    if (!mounted) return;
    final p = _c.preview;
    if (p != null && p.kind == FsPreviewKind.image) {
      final path = p.path;
      if (path != null) {
        if (!p.loading && p.error == null && p.bytes != null) {
          _cache[path] = p.bytes!;
          _err.remove(path);
          if (_requesting == path) _requesting = null;
          // 当前张就绪后预取下一张（单槽 preview 已被缓存，安全替换）
          _prefetchNext();
        } else if (!p.loading && p.error != null) {
          _err[path] = p.error!;
          if (_requesting == path) _requesting = null;
        }
      }
    }
    if (_shareWaiting) {
      final tr = _c.transfer;
      if (tr == null) {
        final saved = _c.lastDownloadedPath;
        if (saved != null && _c.lastDownloadedName == _shareEntryName) {
          _shareWaiting = false;
          _shareEntryName = null;
          unawaited(_doShare(saved));
        } else if (_c.lastError != null) {
          _shareWaiting = false;
          _shareEntryName = null;
          if (mounted) showYYToast(context, '保存失败，请稍后重试', error: true);
        }
      }
    }
    _safeSetState();
  }

  void _ensureCurrent() {
    final e = _imgs[_index];
    if (_cache.containsKey(e.path) || _requesting == e.path) return;
    _load(e);
  }

  /// 加载指定图片（当前单槽预览在忙则取消旧的加载）。
  void _load(FsEntry e) {
    if (_cache.containsKey(e.path)) return;
    if (_requesting != null && _requesting != e.path) {
      final p = _c.preview;
      if (p != null && p.kind == FsPreviewKind.image && p.loading) _c.closePreview();
    }
    _requesting = e.path;
    _err.remove(e.path);
    final ok = _c.startPreview(name: e.name, path: e.path, kind: FsPreviewKind.image, size: e.size);
    if (!ok) {
      _requesting = null;
      _err[e.path] = _c.lastError ?? '暂时无法打开';
    }
    _safeSetState();
  }

  void _prefetchNext() {
    if (_index + 1 >= _imgs.length) return;
    final nx = _imgs[_index + 1];
    if (_cache.containsKey(nx.path) || _requesting == nx.path) return;
    _load(nx);
  }

  void _downloadCurrent() {
    final c = _c;
    final e = _imgs[_index];
    if (c.preview?.kind == FsPreviewKind.image && (c.preview?.loading ?? false)) c.closePreview();
    final ok = c.download(e.name, e.path);
    if (!ok) {
      if (mounted && c.lastError != null) showYYToast(context, c.lastError!, error: true);
      return;
    }
    if (mounted) showYYToast(context, '已开始下载到手机');
  }

  void _shareCurrent() {
    final c = _c;
    final e = _imgs[_index];
    if (c.transfer != null) {
      showYYToast(context, '正在传输中，请稍候或先取消');
      return;
    }
    _shareWaiting = true;
    _shareEntryName = e.name;
    if (c.preview?.kind == FsPreviewKind.image && (c.preview?.loading ?? false)) c.closePreview();
    final ok = c.download(e.name, e.path);
    if (!ok) {
      _shareWaiting = false;
      _shareEntryName = null;
      if (mounted && c.lastError != null) showYYToast(context, c.lastError!, error: true);
      return;
    }
    if (mounted) showYYToast(context, '保存后打开分享');
  }

  Future<void> _doShare(String path) async {
    try {
      final ok = await Updater.shareFile(path);
      if (!ok && mounted) showYYToast(context, '分享失败，文件已保存到手机', error: true);
    } catch (_) {
      if (mounted) showYYToast(context, '分享失败，文件已保存到手机', error: true);
    }
  }

  @override
  Widget build(BuildContext context) {
    final e = _imgs[_index];
    return Scaffold(
      backgroundColor: YYColors.darkBg,
      body: SafeArea(
        child: Column(
          children: [
            SizedBox(
              height: 56,
              child: Padding(
                padding: const EdgeInsets.only(right: 2),
                child: Row(
                  children: [
                    YYHitBox(
                      semanticLabel: '返回',
                      onTap: () => Navigator.of(context).maybePop(),
                      child: const Icon(Icons.chevron_left_rounded, size: 28, color: Colors.white),
                    ),
                    Expanded(
                      child: Column(
                        mainAxisAlignment: MainAxisAlignment.center,
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            e.name,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: Colors.white, height: 1.4),
                          ),
                          Text(
                            '${_index + 1} / ${_imgs.length} · ${fsBytesText(e.size)}',
                            style: const TextStyle(fontSize: 11, color: Color(0xFF98A1B3), height: 1.4),
                          ),
                        ],
                      ),
                    ),
                    YYHitBox(
                      semanticLabel: '下载到手机',
                      onTap: _downloadCurrent,
                      child: const Icon(Icons.download_rounded, size: 20, color: Colors.white),
                    ),
                    YYHitBox(
                      semanticLabel: '分享',
                      onTap: _shareCurrent,
                      child: const Icon(Icons.ios_share_rounded, size: 20, color: Colors.white),
                    ),
                  ],
                ),
              ),
            ),
            Expanded(
              child: PageView.builder(
                controller: _pc,
                itemCount: _imgs.length,
                onPageChanged: (i) {
                  setState(() => _index = i);
                  _ensureCurrent();
                  _prefetchNext();
                },
                itemBuilder: (context, i) => _page(_imgs[i]),
              ),
            ),
            // 1.5.50：底部提示 + 页码圆点（按设计稿：黑底全屏，双指缩放/左右切换）
            const Padding(
              padding: EdgeInsets.only(top: 10, bottom: 8),
              child: Text('双指缩放 · 左右滑动切换', style: TextStyle(fontSize: 12, color: Color(0xFF8A94A6), height: 1.4)),
            ),
            Padding(
              padding: const EdgeInsets.only(bottom: 12),
              child: Wrap(
                alignment: WrapAlignment.center,
                spacing: 6,
                runSpacing: 6,
                children: [
                  for (var i = 0; i < _imgs.length; i++)
                    Container(
                      width: i == _index ? 8 : 6,
                      height: i == _index ? 8 : 6,
                      decoration: BoxDecoration(
                        shape: BoxShape.circle,
                        color: i == _index ? Colors.white : const Color(0x66FFFFFF),
                      ),
                    ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _page(FsEntry e) {
    final bytes = _cache[e.path];
    if (bytes != null) {
      return _ZoomableImage(key: ValueKey('img-${e.path}'), bytes: bytes);
    }
    final err = _err[e.path];
    if (err != null) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 32),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              const Icon(Icons.broken_image_outlined, size: 38, color: Color(0xFF98A1B3)),
              const SizedBox(height: 12),
              const Text('这张图片暂时看不了', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: Colors.white)),
              const SizedBox(height: 6),
              const Text(
                '可以重试，或下载到手机查看',
                textAlign: TextAlign.center,
                style: TextStyle(fontSize: 12, color: Color(0xFF98A1B3), height: 1.5),
              ),
              const SizedBox(height: 12),
              YYHitBox(
                semanticLabel: '重试加载图片',
                onTap: () => _load(e),
                child: const Padding(
                  padding: EdgeInsets.symmetric(horizontal: 16),
                  child: Text('重试', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: Color(0xFFC9C3FF))),
                ),
              ),
            ],
          ),
        ),
      );
    }
    return const Center(child: CircularProgressIndicator(color: Color(0xFFB3A7FF)));
  }
}

/// 可双指缩放 + 双击放大/还原的单张图片。
class _ZoomableImage extends StatefulWidget {
  const _ZoomableImage({super.key, required this.bytes});
  final Uint8List bytes;

  @override
  State<_ZoomableImage> createState() => _ZoomableImageState();
}

class _ZoomableImageState extends State<_ZoomableImage> {
  final TransformationController _tc = TransformationController();
  bool _zoomed = false;

  @override
  void dispose() {
    _tc.dispose();
    super.dispose();
  }

  void _toggleZoom() {
    _zoomed = !_zoomed;
    if (_zoomed) {
      _tc.value = Matrix4.identity()..scale(2.5);
    } else {
      _tc.value = Matrix4.identity();
    }
  }

  @override
  Widget build(BuildContext context) {
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onDoubleTap: _toggleZoom,
      child: InteractiveViewer(
        transformationController: _tc,
        minScale: 1,
        maxScale: 6,
        onInteractionEnd: (_) {
          final s = _tc.value.getMaxScaleOnAxis();
          if ((s <= 1.02 && _zoomed) || (s > 1.02 && !_zoomed)) {
            setState(() => _zoomed = s > 1.02);
          }
        },
        child: Center(
          child: Image.memory(
            widget.bytes,
            gaplessPlayback: true,
            fit: BoxFit.contain,
            errorBuilder: (_, _, _) => const Padding(
              padding: EdgeInsets.all(24),
              child: Text(
                '这张图片已损坏或格式不支持',
                textAlign: TextAlign.center,
                style: TextStyle(fontSize: 13, color: Color(0xFFE6E9F5)),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
