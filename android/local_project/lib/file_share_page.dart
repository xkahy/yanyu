// 共享文件页（1.4.10 设计稿 mobile-files-drives / mobile-files / mobile-files-empty / mobile-files-error）：
// · 整机共享根：磁盘卡片（容量条来自 host 1.5.20 的 total/free，缺失则省略）+「整机共享」chip；
// · 文件列表：可点面包屑 + ≥64dp 行（类型图标 / 名称 / 大小·时间·类型 / 行尾下载 48）；
// · 点文件直接看：图片→全屏看图器、视频音频→内置播放器、文本→阅读器；点目录进入；
// · 空态/错误态（插画+文案+重试）、首次加载骨架、刷新保留旧内容 + 顶部 2px 进度；
// · 底部传输 dock：进行中（进度/速度/剩余/取消）、完成（打开/关闭）、失败（重试）；
// · 头部只保留：返回 / 设备名+状态 / 上传 + / 更多（刷新、清理播放缓存在「更多」里）。
import 'dart:async';
import 'dart:io';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'app_theme.dart';
import 'file_image_viewer_page.dart';
import 'file_preview_page.dart';
import 'file_share.dart';
import 'file_stream_server.dart';
import 'updater.dart';
import 'play_stats_util.dart';
import 'media_cache.dart';

class FileSharePage extends StatefulWidget {
  const FileSharePage({super.key, required this.controller, this.deviceName = ''});

  final FsController controller;

  /// 仅文件连接（设备列表「文件」）时的设备名：显示在标题（空 = 默认「共享文件」）。
  final String deviceName;

  @override
  State<FileSharePage> createState() => _FileSharePageState();
}

class _Crumb {
  const _Crumb(this.label, this.path);
  final String label;
  final String path;
}

class _FileMeta {
  const _FileMeta({required this.icon, required this.color, required this.bg, this.previewIcon, required this.typeLabel});
  final IconData icon;
  final Color color;
  final Color bg;
  final IconData? previewIcon;
  final String typeLabel;
}

class _FileSharePageState extends State<FileSharePage> {
  bool _picking = false;
  // 点媒体后「正在打开…」轻量底部条（≤几百 ms，起播后立即消失；失败则弹对话框）
  String? _openingMediaName;
  int _openSeq = 0;

  // 传输速度/剩余时间估算
  int _speedTransferId = -1;
  int _speedLastMs = 0;
  int _speedLastDone = 0;
  double _speedBytesPerSec = 0;

  // 失败重试用：最后一次发起的下载请求
  String? _lastReqName;
  String? _lastReqPath;

  FsController get _c => widget.controller;

  @override
  void initState() {
    super.initState();
    Updater.onPlaySelected = _onPlaySelected;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) _c.openPage();
    });
  }

  @override
  void dispose() {
    _stopPlayStats(); // 1.5.39：销毁/离开页面停统计定时器并发 final 复位
    if (Updater.onPlaySelected == _onPlaySelected) Updater.onPlaySelected = null;
    // 关闭文件页（或文件连接结束）：结束可能仍在播放的内置播放器
    unawaited(Updater.stopPlayback());
    super.dispose();
  }

  /// 播放器侧边栏选了其它视频（MainActivity → channel playSelected）：重新起回环流 + playStream（无中间页）。
  void _onPlaySelected(String path, String name) {
    if (!mounted || path.isEmpty) return;
    final entries = _c.entries;
    FsEntry? target;
    for (final x in entries) {
      if (!x.dir && x.path == path) {
        target = x;
        break;
      }
    }
    target ??= FsEntry(
      name: name.isNotEmpty ? name : path.split('/').last,
      dir: false,
      size: 0,
      mtime: 0,
      path: path,
    );
    unawaited(_playMedia(target));
  }

  /// 当前文件夹的媒体列表（视频/音频）：传给内置播放器做侧边栏（name / 相对路径 path / size）。
  String _mediaPlaylistJson(FsEntry current) {
    final media = _c.entries.where((x) => !x.dir && fsPreviewKindFor(x.name) == FsPreviewKind.media).toList();
    if (!media.any((x) => x.path == current.path)) media.add(current);
    return jsonEncode(media.map((x) => {'name': x.name, 'path': x.path, 'size': x.size}).toList());
  }

  int _mediaPlaylistIndex(FsEntry current) {
    final media = _c.entries.where((x) => !x.dir && fsPreviewKindFor(x.name) == FsPreviewKind.media).toList();
    if (!media.any((x) => x.path == current.path)) media.add(current);
    return media.indexWhere((x) => x.path == current.path);
  }

  // ------------------------------------------------------------------ 类型/元信息

  static const Set<String> _kArchiveExts = {'zip', 'rar', '7z', 'tar', 'gz', 'bz2', 'xz', 'iso'};

  static const Set<String> _kDocExts = {
    'pdf', 'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx', 'csv', 'rtf', 'odt', 'ods',
  };

  static const Set<String> _kTextExts = {
    'txt', 'log', 'json', 'xml', 'md', 'ini', 'yml', 'yaml', 'sql', 'conf', 'cfg',
    'properties', 'bat', 'cmd', 'ps1', 'sh', 'js', 'ts', 'css', 'html', 'htm', 'dart',
    'py', 'java', 'kt', 'gradle', 'toml', 'env', 'srt', 'nfo',
  };

  static String _extOf(String name) {
    final dot = name.lastIndexOf('.');
    if (dot < 0 || dot == name.length - 1) return '';
    return name.substring(dot + 1).toLowerCase();
  }

  static _FileMeta _metaOf(FsEntry e) {
    if (e.dir) {
      return const _FileMeta(icon: Icons.folder_rounded, color: Color(0xFFB45309), bg: Color(0xFFFFF4DC), typeLabel: '文件夹');
    }
    final ext = _extOf(e.name);
    if (kFsImageExts.contains(ext)) {
      return const _FileMeta(icon: Icons.image_outlined, color: YYColors.primary, bg: YYColors.primarySoft, previewIcon: Icons.visibility_outlined, typeLabel: '图片');
    }
    if (kFsMediaExts.contains(ext)) {
      final isAudio = ['mp3', 'm4a', 'wav', 'flac', 'aac', 'ogg', 'opus', 'wma'].contains(ext);
      return _FileMeta(
        icon: isAudio ? Icons.headphones_rounded : Icons.videocam_outlined,
        color: YYColors.primary,
        bg: YYColors.primarySoft,
        previewIcon: Icons.play_arrow_rounded,
        typeLabel: isAudio ? '音频' : '视频',
      );
    }
    if (_kArchiveExts.contains(ext)) {
      return const _FileMeta(icon: Icons.folder_zip_outlined, color: Color(0xFFB45309), bg: Color(0xFFFFF4DC), typeLabel: '压缩包');
    }
    if (ext == 'apk') {
      return const _FileMeta(icon: Icons.android_rounded, color: YYColors.success, bg: YYColors.successSoft, typeLabel: '安装包');
    }
    if (_kDocExts.contains(ext)) {
      return const _FileMeta(icon: Icons.description_outlined, color: YYColors.info, bg: YYColors.infoSoft, typeLabel: '文档');
    }
    if (_kTextExts.contains(ext)) {
      return const _FileMeta(icon: Icons.article_outlined, color: YYColors.info, bg: YYColors.infoSoft, previewIcon: Icons.visibility_outlined, typeLabel: '文本');
    }
    return const _FileMeta(icon: Icons.insert_drive_file_outlined, color: YYColors.muted, bg: YYColors.surface3, typeLabel: '文件');
  }

  static String _subText(FsEntry e) {
    final meta = _metaOf(e);
    if (e.dir) return '文件夹';
    final parts = <String>[fsBytesText(e.size)];
    final t = fsTimeText(e.mtime);
    if (t.isNotEmpty) parts.add(t);
    parts.add(meta.typeLabel);
    return parts.join(' · ');
  }

  static String _driveName(FsEntry e) {
    if (RegExp(r'^[A-Za-z]:$').hasMatch(e.name)) {
      final letter = e.name.substring(0, 1).toUpperCase();
      return letter == 'C' ? '本地磁盘 (C:)' : '磁盘 ($letter:)';
    }
    return fsEntryDisplayName(e);
  }

  // ------------------------------------------------------------------ 构建

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: YYColors.bg1,
      body: SafeArea(
        child: ListenableBuilder(
          listenable: _c,
          builder: (context, _) {
            final c = _c;
            final driveHome = c.currentPath.isEmpty && c.atDriveListRoot;
            return Column(
              children: [
                _header(c, driveHome),
                Expanded(child: driveHome ? _drivesView(c) : _listView(c)),
                if (_openingMediaName != null) _openingBar(),
                _dock(c),
              ],
            );
          },
        ),
      ),
    );
  }

  Widget _header(FsController c, bool driveHome) {
    final title = widget.deviceName.isEmpty ? '共享文件' : widget.deviceName;
    final connected = c.connected;
    final statusText = connected ? '文件 · 已连接 · 局域网' : '文件 · 未连接';
    // 1.5.50 重新设计：返回保留；设备名 17/700 + 状态行；上传 / 更多改为 34dp 圆形按钮
    // （上传浅紫底，更多白底细描边），可点区域仍由 YYHitBox 保持 ≥44dp；上传只在非磁盘首页且已连接时显示。
    return SizedBox(
      height: 58,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 4),
        child: Row(
          children: [
            YYHitBox(
              semanticLabel: '返回',
              onTap: () => Navigator.of(context).maybePop(),
              child: const Icon(Icons.chevron_left_rounded, size: 28, color: YYColors.ink),
            ),
            const SizedBox(width: 2),
            Expanded(
              child: Column(
                mainAxisAlignment: MainAxisAlignment.center,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(fontSize: 17, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.3),
                  ),
                  const SizedBox(height: 1),
                  Row(
                    children: [
                      Container(
                        width: 6,
                        height: 6,
                        decoration: BoxDecoration(color: connected ? YYColors.online : YYColors.faint, shape: BoxShape.circle),
                      ),
                      const SizedBox(width: 5),
                      Flexible(
                        child: Text(
                          statusText,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(fontSize: 12, color: YYColors.muted, height: 1.4),
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
            if (!driveHome && connected)
              YYHitBox(
                minSize: 44,
                semanticLabel: '上传',
                onTap: _picking ? null : _pickAndUpload,
                child: Container(
                  width: 34,
                  height: 34,
                  alignment: Alignment.center,
                  decoration: BoxDecoration(
                    color: YYColors.primarySoft,
                    shape: BoxShape.circle,
                    border: Border.all(color: const Color(0xFFE2DEFF)),
                  ),
                  child: Icon(Icons.upload_rounded, size: 18, color: _picking ? YYColors.faint : YYColors.primary),
                ),
              ),
            const SizedBox(width: 2),
            YYHitBox(
              minSize: 44,
              semanticLabel: '更多',
              onTap: _showMore,
              child: Container(
                width: 34,
                height: 34,
                alignment: Alignment.center,
                decoration: BoxDecoration(
                  color: Colors.white,
                  shape: BoxShape.circle,
                  border: Border.all(color: YYColors.line),
                  boxShadow: YYColors.softShadow,
                ),
                child: const Icon(Icons.more_horiz_rounded, size: 18, color: YYColors.ink),
              ),
            ),
          ],
        ),
      ),
    );
  }

  // ------------------------------------------------------------------ 磁盘首页

  Widget _drivesView(FsController c) {
    final drives = c.entries.where((e) => e.dir).toList();
    final showScope = _looksWholeMachine(c);
    return RefreshIndicator(
      onRefresh: () async => c.refresh(),
      color: YYColors.primary,
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.fromLTRB(16, 0, 16, 24),
        children: [
          SizedBox(
            height: 48,
            child: Row(
              children: [
                Container(
                  height: 34,
                  padding: const EdgeInsets.symmetric(horizontal: 14),
                  alignment: Alignment.center,
                  decoration: BoxDecoration(
                    color: Colors.white,
                    borderRadius: BorderRadius.circular(12),
                    border: Border.all(color: YYColors.line),
                  ),
                  child: const Text('此电脑', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: YYColors.ink, height: 1.2)),
                ),
                const Spacer(),
                if (showScope)
                  Container(
                    height: 28,
                    padding: const EdgeInsets.symmetric(horizontal: 10),
                    decoration: BoxDecoration(color: YYColors.primarySoft, borderRadius: BorderRadius.circular(14)),
                    child: const Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Icon(Icons.verified_user_outlined, size: 14, color: YYColors.primary),
                        SizedBox(width: 4),
                        Text('整机共享', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: YYColors.primary, height: 1.2)),
                      ],
                    ),
                  ),
              ],
            ),
          ),
          const SizedBox(height: 6),
          Row(
            crossAxisAlignment: CrossAxisAlignment.baseline,
            textBaseline: TextBaseline.alphabetic,
            children: [
              const Text('磁盘', style: TextStyle(fontSize: 17, fontWeight: FontWeight.w600, color: YYColors.ink, height: 1.35)),
              const Spacer(),
              const Text('仅显示对方共享的位置', style: TextStyle(fontSize: 12, color: YYColors.muted, height: 1.45)),
            ],
          ),
          const SizedBox(height: 10),
          if ((c.listError != null || c.infoError != null) && c.entries.isEmpty)
            _errorState(c)
          else if (c.loadingList && c.entries.isEmpty)
            _skeleton()
          else if (drives.isEmpty)
            _emptyState(c, isDriveHome: true)
          else
            ...drives.map((e) => Padding(padding: const EdgeInsets.only(bottom: 12), child: _driveCard(c, e))),
          const SizedBox(height: 4),
          const Text(
            '点磁盘进入浏览；点文件可直接查看，行尾按钮可下载到手机。',
            style: TextStyle(fontSize: 12, color: YYColors.muted, height: 1.55),
          ),
          // 1.5.50：设计稿新增的「整机共享」说明卡（纯说明，无新功能）
          if (showScope) ...[
            const SizedBox(height: 14),
            Container(
              padding: const EdgeInsets.fromLTRB(14, 12, 14, 12),
              decoration: BoxDecoration(
                color: const Color(0xFFF1EEFF),
                borderRadius: BorderRadius.circular(18),
                border: Border.all(color: const Color(0xFFE4E0FF)),
              ),
              child: const Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Padding(
                    padding: EdgeInsets.only(top: 1),
                    child: Icon(Icons.verified_user_rounded, size: 18, color: YYColors.primary),
                  ),
                  SizedBox(width: 10),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text('整机共享', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: YYColors.primary, height: 1.4)),
                        SizedBox(height: 2),
                        Text('可浏览对方电脑上的所有磁盘与文件夹。', style: TextStyle(fontSize: 11.5, color: YYColors.ink2, height: 1.5)),
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ],
        ],
      ),
    );
  }

  Widget _driveCard(FsController c, FsEntry e) {
    final total = e.total;
    final free = e.free;
    final hasCap = total != null && total > 0 && free != null;
    final usedFrac = hasCap ? ((total - free) / total).clamp(0.0, 1.0).toDouble() : 0.0;
    final barColor = usedFrac > 0.8 ? YYColors.warn : YYColors.primary;
    // 1.5.50：磁盘卡——白卡 18、描边 #EEF1F6、轻阴影；图标块 46/13；色条 >80% 变琥珀（沿用）
    return Material(
      color: Colors.white,
      borderRadius: BorderRadius.circular(18),
      child: InkWell(
        borderRadius: BorderRadius.circular(18),
        onTap: () => c.openEntry(e),
        child: Container(
          padding: const EdgeInsets.fromLTRB(14, 14, 10, 14),
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(18),
            border: Border.all(color: YYColors.line2),
            boxShadow: YYColors.cardShadow,
          ),
          child: Row(
            children: [
              _typeTile(Icons.storage_rounded, YYColors.primary, YYColors.primarySoft, 46, radius: 13),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      _driveName(e),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.45),
                    ),
                    if (hasCap) ...[
                      const SizedBox(height: 8),
                      ClipRRect(
                        borderRadius: BorderRadius.circular(999),
                        child: LinearProgressIndicator(value: usedFrac, minHeight: 4, backgroundColor: YYColors.line2, color: barColor),
                      ),
                      const SizedBox(height: 6),
                      Text('磁盘 · ${fsBytesText(total)}', style: const TextStyle(fontSize: 12, color: YYColors.muted, height: 1.4)),
                    ] else ...[
                      const SizedBox(height: 2),
                      const Text('仅显示对方共享的位置', style: TextStyle(fontSize: 12, color: YYColors.muted, height: 1.4)),
                    ],
                  ],
                ),
              ),
              const SizedBox(width: 8),
              Column(
                crossAxisAlignment: CrossAxisAlignment.end,
                children: [
                  if (hasCap) Text('${fsBytesText(free)} 可用', style: const TextStyle(fontSize: 12, color: YYColors.muted, height: 1.4)),
                  const SizedBox(height: 8),
                  const Icon(Icons.chevron_right_rounded, size: 20, color: YYColors.faint),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }

  // ------------------------------------------------------------------ 文件列表

  bool _looksWholeMachine(FsController c) {
    if (c.rootName.contains('整台电脑')) return true;
    final segs = c.currentPath.split('/').where((s) => s.isNotEmpty).toList();
    if (segs.isNotEmpty && fsDriveOfName(segs.first) != null) return true;
    return c.atDriveListRoot;
  }

  List<_Crumb> _crumbs(FsController c) {
    final whole = _looksWholeMachine(c);
    final out = <_Crumb>[_Crumb(whole ? '此电脑' : '共享文件夹', '')];
    final segs = c.currentPath.split('/').where((s) => s.isNotEmpty).toList();
    if (segs.isEmpty) return out;
    final buf = <String>[];
    for (final s in segs) {
      buf.add(s);
      out.add(_Crumb(s, buf.join('/')));
    }
    return out;
  }

  Widget _listView(FsController c) {
    final crumbs = _crumbs(c);
    final entries = c.entries;
    final current = crumbs.last;
    return Column(
      children: [
        SizedBox(
          height: 48,
          child: SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            padding: const EdgeInsets.symmetric(horizontal: 8),
            child: Row(
              children: [
                for (var i = 0; i < crumbs.length; i++) ...[
                  if (i > 0) const Icon(Icons.chevron_right_rounded, size: 18, color: YYColors.faint),
                  _crumbView(c, crumbs[i], i == crumbs.length - 1),
                ],
              ],
            ),
          ),
        ),
        if (c.loadingList && entries.isNotEmpty)
          const SizedBox(
            height: 2,
            child: LinearProgressIndicator(minHeight: 2, backgroundColor: YYColors.line2, color: YYColors.primary),
          ),
        Expanded(
          child: RefreshIndicator(
            onRefresh: () async => c.refresh(),
            color: YYColors.primary,
            child: ListView(
              physics: const AlwaysScrollableScrollPhysics(),
              padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
              children: [
                Padding(
                  padding: const EdgeInsets.only(bottom: 10),
                  child: Row(
                    children: [
                      Expanded(
                        child: Text(
                          current.label,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(fontSize: 17, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.35),
                        ),
                      ),
                      Text(
                        '${entries.length} 项 · 按名称',
                        style: const TextStyle(fontSize: 12, color: YYColors.muted, height: 1.45),
                      ),
                    ],
                  ),
                ),
                if (c.loadingList && entries.isEmpty)
                  _skeleton()
                else if ((c.listError != null || c.infoError != null) && entries.isEmpty)
                  _errorState(c)
                else if (entries.isEmpty)
                  _emptyState(c)
                else
                  _fileCard(c, entries),
                const SizedBox(height: 10),
                const Text(
                  '点文件名可直接查看，行尾按钮下载到手机；上传的文件会放到当前文件夹。',
                  style: TextStyle(fontSize: 12, color: YYColors.muted, height: 1.55),
                ),
              ],
            ),
          ),
        ),
      ],
    );
  }

  Widget _crumbView(FsController c, _Crumb cr, bool current) {
    if (current) {
      // 1.5.50：面包屑当前项 = 白底胶囊（高 30、圆角 12 + 细描边）
      return Container(
        height: 30,
        padding: const EdgeInsets.symmetric(horizontal: 12),
        alignment: Alignment.center,
        decoration: BoxDecoration(
          color: Colors.white,
          borderRadius: BorderRadius.circular(12),
          border: Border.all(color: YYColors.line),
          boxShadow: YYColors.softShadow,
        ),
        child: Text(cr.label, style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: YYColors.ink, height: 1.2)),
      );
    }
    return YYHitBox(
      semanticLabel: '返回 ${cr.label}',
      onTap: () => c.list(cr.path),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 10),
        child: Text(cr.label, style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w500, color: YYColors.muted, height: 1.2)),
      ),
    );
  }

  Widget _typeTile(IconData icon, Color color, Color bg, double size, {double radius = 12}) {
    // 1.5.50：文件行/磁盘/传输图标块统一圆角（文件 40/12、磁盘 46/13、dock 36/12）
    return Container(
      width: size,
      height: size,
      alignment: Alignment.center,
      decoration: BoxDecoration(color: bg, borderRadius: BorderRadius.circular(radius)),
      child: Icon(icon, size: size * 0.5, color: color),
    );
  }

  Widget _fileCard(FsController c, List<FsEntry> entries) {
    final rows = <Widget>[];
    for (var i = 0; i < entries.length; i++) {
      if (i > 0) rows.add(const Divider(height: 1, thickness: 1, color: YYColors.line2, indent: 66));
      rows.add(_fileRow(c, entries[i]));
    }
    return Container(
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(18),
        // 1.5.50：文件卡统一——白卡圆角 18、描边 #EEF1F6、轻阴影
        border: Border.all(color: YYColors.line2),
        boxShadow: YYColors.cardShadow,
      ),
      clipBehavior: Clip.antiAlias,
      child: Column(children: rows),
    );
  }

  Widget _fileRow(FsController c, FsEntry e) {
    final meta = _metaOf(e);
    return ConstrainedBox(
      constraints: const BoxConstraints(minHeight: 64),
      child: InkWell(
        onTap: () => _onEntryTap(e),
        onLongPress: e.dir ? null : () => _downloadEntry(e),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(14, 8, 2, 8),
          child: Row(
            children: [
              _typeTile(meta.icon, meta.color, meta.bg, 40),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(
                      fsEntryDisplayName(e),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600, color: YYColors.ink, height: 1.45),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      _subText(e),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 10.5, color: YYColors.muted, height: 1.45),
                    ),
                  ],
                ),
              ),
              if (e.dir)
                const YYHitBox(minSize: 44, child: Icon(Icons.chevron_right_rounded, size: 20, color: YYColors.faint))
              else ...[
                if (meta.previewIcon != null)
                  SizedBox(
                    width: 30,
                    height: 44,
                    child: Semantics(
                      label: '预览 ${e.name}',
                      child: Center(child: Icon(meta.previewIcon, size: 18, color: meta.color)),
                    ),
                  ),
                YYHitBox(
                  minSize: 44,
                  semanticLabel: '下载 ${e.name}',
                  onTap: () => _downloadEntry(e),
                  child: const Icon(Icons.download_rounded, size: 18, color: YYColors.muted),
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }

  // ------------------------------------------------------------------ 空态 / 错误态 / 骨架

  Widget _skeleton() {
    Widget bar(double w, double h) => Container(
          width: w,
          height: h,
          decoration: BoxDecoration(color: YYColors.surface3, borderRadius: BorderRadius.circular(6)),
        );
    return Container(
      decoration: BoxDecoration(color: Colors.white, borderRadius: BorderRadius.circular(18), border: Border.all(color: YYColors.line2), boxShadow: YYColors.cardShadow),
      padding: const EdgeInsets.symmetric(horizontal: 14),
      child: Column(
        children: [
          for (var i = 0; i < 6; i++)
            SizedBox(
              height: 68,
              child: Row(
                children: [
                  Container(width: 40, height: 40, decoration: BoxDecoration(color: YYColors.surface3, borderRadius: BorderRadius.circular(13))),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      mainAxisAlignment: MainAxisAlignment.center,
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [bar(120, 12), const SizedBox(height: 8), bar(80, 10)],
                    ),
                  ),
                ],
              ),
            ),
        ],
      ),
    );
  }

  Widget _emptyState(FsController c, {bool isDriveHome = false}) {
    final canUpload = !_picking && c.connected && !isDriveHome && !c.atDriveListRoot;
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 36),
      child: Column(
        children: [
          Container(
            width: 72,
            height: 72,
            alignment: Alignment.center,
            decoration: const BoxDecoration(color: YYColors.primarySoft, shape: BoxShape.circle),
            child: Icon(isDriveHome ? Icons.storage_rounded : Icons.folder_open_rounded, size: 32, color: YYColors.primary),
          ),
          const SizedBox(height: 16),
          Text(
            isDriveHome ? '对方没有共享任何磁盘' : '这个文件夹是空的',
            textAlign: TextAlign.center,
            style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w600, color: YYColors.ink, height: 1.45),
          ),
          const SizedBox(height: 6),
          Text(
            isDriveHome ? '被控端可能只共享了某个文件夹，或共享已关闭。' : '还没有文件。可以上传文件到当前文件夹，或返回上一级看看。',
            textAlign: TextAlign.center,
            style: const TextStyle(fontSize: 12.5, color: YYColors.muted, height: 1.55),
          ),
          const SizedBox(height: 18),
          // 1.5.50：空态按钮统一 44 高 / 圆角 14
          if (canUpload)
            YYPrimaryButton(label: '上传文件', onTap: _pickAndUpload, expand: false, height: 44, radius: 14),
          if (!isDriveHome && c.currentParent != null) ...[
            const SizedBox(height: 10),
            YYSoftButton(label: '返回上一级', onTap: () => c.goUp(), height: 44, radius: 14, expand: false),
          ],
        ],
      ),
    );
  }

  Widget _errorState(FsController c) {
    final disconnected = c.infoError != null;
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 36),
      child: Column(
        children: [
          Container(
            width: 72,
            height: 72,
            alignment: Alignment.center,
            decoration: const BoxDecoration(color: YYColors.dangerSoft, shape: BoxShape.circle),
            child: Icon(disconnected ? Icons.link_off_rounded : Icons.folder_off_outlined, size: 32, color: YYColors.danger),
          ),
          const SizedBox(height: 16),
          Text(
            disconnected ? '文件连接已断开' : '没能打开这个文件夹',
            textAlign: TextAlign.center,
            style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w600, color: YYColors.ink, height: 1.45),
          ),
          const SizedBox(height: 6),
          Text(
            disconnected
                ? '和对方电脑的文件连接断开了。回到设备列表重新连接后即可继续查看。'
                : '连接还在，但对方暂时没有返回内容；可能文件夹被移动，或不在共享范围里。',
            textAlign: TextAlign.center,
            style: const TextStyle(fontSize: 12.5, color: YYColors.muted, height: 1.55),
          ),
          const SizedBox(height: 18),
          // 1.5.50：错误态按钮统一 44 高 / 圆角 14
          YYPrimaryButton(label: '重试', onTap: c.refresh, expand: false, height: 44, radius: 14),
          const SizedBox(height: 10),
          YYSoftButton(
            label: disconnected ? '返回设备' : '返回上一级',
            onTap: disconnected ? () => Navigator.of(context).maybePop() : () => c.goUp(),
            height: 44,
            radius: 14,
            expand: false,
          ),
        ],
      ),
    );
  }

  // ------------------------------------------------------------------ 点击/下载/上传

  Future<void> _onEntryTap(FsEntry e) async {
    final c = _c;
    if (!mounted) return;
    if (e.dir) {
      c.openEntry(e);
      return;
    }
    final kind = fsPreviewKindFor(e.name);
    if (kind == null) {
      showYYToast(context, '这个文件暂时不能直接查看，请下载到手机打开');
      return;
    }
    if (!c.connected) {
      showYYToast(context, '文件连接已断开', error: true);
      return;
    }
    if (kind != FsPreviewKind.media && e.size > kFsPreviewMaxBytes) {
      showYYToast(context, kind == FsPreviewKind.image ? '图片较大，请下载后查看' : '文件较大，请下载后查看');
      return;
    }
    if (kind == FsPreviewKind.media) {
      // 视频/音频：不经过任何中间页 —— 起回环流后直接打开 App 内置播放器（PlayActivity）起播。
      await _playMedia(e);
      return;
    }
    if (kind == FsPreviewKind.image) {
      final images = c.entries
          .where((x) => !x.dir && fsPreviewKindFor(x.name) == FsPreviewKind.image && x.size <= kFsPreviewMaxBytes)
          .toList();
      var idx = images.indexWhere((x) => x.path == e.path);
      if (idx < 0) {
        images.add(e);
        idx = images.length - 1;
      }
      await Navigator.of(context).push(
        MaterialPageRoute<void>(builder: (_) => FileImageViewerPage(controller: c, images: images, initialIndex: idx)),
      );
      return;
    }
    // 文本 → 阅读器
    final started = c.startPreview(name: e.name, path: e.path, kind: FsPreviewKind.text, size: e.size);
    if (!started) {
      if (mounted) showYYToast(context, c.lastError ?? '暂时无法打开', error: true);
      return;
    }
    if (!mounted) return;
    await Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => FilePreviewPage(controller: c)));
  }

  /// 点媒体：直接打开 App 内置播放器（PlayActivity）起播；失败才弹「无法播放」对话框（人话原因 + 重试）。
  /// 1.5.14：点媒体 —— 先查持久化播放缓存（<ext>/media_cache/<hash(path+size)>.<ext>，本地长度==远端 size 才算完整命中）：
  ///  · 命中：本地文件直接播（PlayActivity localPath，MediaPlayer 平台硬解本地文件，不走回环 HTTP）；
  ///  · 未命中：回环 URL 流式播放（现状）+ 后台静默缓存（fs_dl 全量 → media_cache 的 .part → rename 原子落地，复用传输进度显示，不挡播放）；
  ///  · 退出播放器/断开/切会话都不删缓存；只有「更多 → 清理播放缓存」才清 media_cache。
  /// 1.5.16：点媒体 —— 正常视频 App 的“边播边缓存、退出即停、复用已有缓存”（不再起后台全量下载）：
  ///  · 完整缓存（<ext>/media_cache/<hash>.<ext> 长度==size，或 .part 恰好写满）→ 本地文件播放（localPath，秒开，不走流）；
  ///  · 部分 .part → 流式播放：HTTP 层 0..cachedLen 直接读本地 .part（不重下），剩余从 cachedLen 起 fs_dl 续传并继续追加 .part；
  ///  · 无缓存 → 从头流式播放；播放读取到的字节按连续前缀写入 .part，写满 size → 原子 rename 最终文件；
  ///  · 退出/切视频/返回 → 关闭媒体服务即停缓存写入（保留 .part 供下次续用）；不出现传输 dock/“正在下载”提示。
  // 1.5.39：播放统计上报（350ms）与有界前向预加载
  Timer? _playStatsTimer;
  int _playStatsLastBytes = 0;
  DateTime _playStatsLastAt = DateTime.now();
  String? _playStatsName;
  // 1.5.40：自适应预加载状态（每 2s 评估一次；R_d 用 1s 增量平滑）
  int _playDurationMs = 0;
  bool _playPreloadStarted = false;
  int _playPreloadTargetBytes = 0;
  DateTime _playLastEvalAt = DateTime.now();
  String _playNetType = 'other';
  double _playSpeedEma = 0;
  final List<(DateTime, int)> _playSpeedSamples = []; // 1.5.43：网速 1s 滑动窗（seek/flat 不重置）
  DateTime? _playInfoFetchAt; // 1.5.41：时长重取节流（每秒）
  bool _playPreloadWifiOnly = true; // 1.5.41：仅 Wi-Fi 预加载（SharedPreferences 持久化，默认开）
  bool _preloadLegacyEnabled = false; // 1.5.47：旧 .part 顺序预加载停用（改由 ExoPlayer/CacheDataSource）

  void _stopPlayStats() {
    _playStatsTimer?.cancel();
    _playStatsTimer = null;
    final n = _playStatsName;
    _playStatsName = null;
    if (n != null) {
      // 停止/切视频/销毁：发 final 复位状态（buffered=0 local=false）让缓冲层复位
      unawaited(Updater.pushPlayStats(bufferedBytes: 0, totalBytes: 0, speedBps: 0, preloadBytes: 0, local: false, metaOnly: true));
    }
  }

  /// 1.5.40：自适应预加载目标（R_d 实测下载 vs Rv 码率）：
  ///  · R_d >= 2×Rv → 提前 15–30s（默认 20s；字节封顶 128MB，≤剩余文件）
  ///  · 1.2×Rv <= R_d < 2×Rv → 8–12s（默认 10s）
  ///  · R_d < 1.2×Rv → 0（停止预加载，只按需流式）
  ///  Rv = totalBytes*8/(durationMs/1000)（duration 未知回退 8Mbps）。
  static ({int aheadSec, int targetBytes}) adaptivePreloadGoal({
    required int totalBytes,
    required int durationMs,
    required double rdBps,
  }) {
    if (totalBytes <= 0) return (aheadSec: 0, targetBytes: 0);
    final rv = durationMs > 0 ? (totalBytes * 8.0 / (durationMs / 1000.0)) : 8.0 * 1000 * 1000;
    int ahead;
    if (rdBps >= 2.0 * rv) {
      ahead = 20;
      if (ahead < 15) ahead = 15;
      if (ahead > 30) ahead = 30;
    } else if (rdBps >= 1.2 * rv) {
      ahead = 10;
      if (ahead < 8) ahead = 8;
      if (ahead > 12) ahead = 12;
    } else {
      return (aheadSec: 0, targetBytes: 0);
    }
    var bytes = (rv / 8.0 * ahead).round();
    const cap = 128 * 1024 * 1024;
    if (bytes > cap) bytes = cap;
    if (bytes > totalBytes) bytes = totalBytes;
    return (aheadSec: ahead, targetBytes: bytes);
  }

  /// 1.5.39 公式（保留给测试/兼容）：60s×码率 clamp 32–256MB。
  // ignore: unused_element
  static int preloadTargetBytes({required int totalBytes, int durationMs = 0}) {
    if (totalBytes <= 0) return 0;
    final rate = durationMs > 0 ? totalBytes * 8.0 / (durationMs / 1000.0) : 8.0 * 1000 * 1000;
    var bytes = (rate / 8.0 * 60.0).round();
    if (bytes < 32 * 1024 * 1024) bytes = 32 * 1024 * 1024;
    if (bytes > 256 * 1024 * 1024) bytes = 256 * 1024 * 1024;
    if (bytes > totalBytes) bytes = totalBytes;
    return bytes;
  }

  /// 1.5.40：自适应预加载评估 —— 每 2s；仅 Wi-Fi（或用户允许流量）且非本地命中；开播后已缓冲 ≥2s 才启动；
  /// buffered ahead <3s 暂停；>=5s 恢复；R_d<1.2×Rv 停止；目标按 R_d/Rv 取 20s/10s（封顶 128MB，≤剩余文件）。
  void _maybeEvalPreload(FsEntry e, FsController c, DateTime now) {
    if (!_preloadLegacyEnabled) {
      return; // 1.5.47：旧 .part 预加载停用；startPlayPreload 不再触发
    }
    final total = e.size > 0 ? e.size : c.playCacheSize;
    if (total <= 0 || c.playCacheSize <= 0) return;
    final len = c.playCacheLen;
    final rv = _playDurationMs > 0 ? (total * 8.0 / (_playDurationMs / 1000.0)) : 8.0 * 1000 * 1000;
    final rd = _playSpeedEma * 8.0; // bps
    // 已缓冲时长（秒）：码率 Rv 推算
    final bufferedSec = rv > 0 ? (len * 8.0 / rv) : 0.0;
    // 网络策略：Wi-Fi 才启用（蜂窝默认不预加载；other/未知保守不预加载）
    // 1.5.41：仅 Wi-Fi 预加载开关 —— 开：蜂窝/unknown 不预加载；关：蜂窝也按自适应（仍受 R_d/Rv/暂停/限速约束）
    final netOk = _playPreloadWifiOnly ? (_playNetType == 'wifi') : (_playNetType == 'wifi' || _playNetType == 'cellular');
    // 开播后缓冲 ≥2s 才允许启动
    if (!_playPreloadStarted && bufferedSec < 2.0) return;
    if (!netOk) {
      if (_playPreloadStarted) {
        c.stopPlayPreload();
        _playPreloadStarted = false;
      }
      return;
    }
    if (now.difference(_playLastEvalAt).inMilliseconds < 2000) return;
    _playLastEvalAt = now;
    if (_playPreloadStarted && bufferedSec < 3.0) {
      c.pausePlayPreload();
      return;
    }
    if (_playPreloadStarted && bufferedSec >= 5.0 && _playPreloadTargetBytes > 0) {
      c.resumePlayPreload();
    }
    final goal = adaptivePreloadGoal(totalBytes: total, durationMs: _playDurationMs, rdBps: rd);
    // 1.5.41：预加载限速 —— 只能用超出当前播放所需带宽的 60%：headroom = max(0, R_d − Rv)，limit = 0.6×headroom（bps）
    final headroom = rd - rv;
    final limitBps = headroom > 0 ? (headroom * 0.6) : 0.0;
    if (goal.aheadSec <= 0 || limitBps <= 0) {
      if (_playPreloadStarted) {
        c.stopPlayPreload();
        _playPreloadStarted = false;
      }
      return;
    }
    final target = goal.targetBytes;
    if (target > len) {
      final targetChanged = !_playPreloadStarted || target != _playPreloadTargetBytes;
      c.startPlayPreload(target, rateBps: limitBps.round());
      _playPreloadStarted = true;
      _playPreloadTargetBytes = target;
      if (targetChanged) {
        Updater.nativeLog('[play] preload target=${(target / 1048576.0).toStringAsFixed(1)}MB ahead=${goal.aheadSec}s R_d=${(rd / 1e6).toStringAsFixed(1)}Mbps Rv=${(rv / 1e6).toStringAsFixed(1)}Mbps limit=${(limitBps / 8 / 1048576.0).toStringAsFixed(2)}MB/s');
      }
    }
  }

  void _startPlayStats(FsEntry e, FsController c, {required bool local}) {
    _playStatsTimer?.cancel();
    _playStatsName = e.name;
    _playStatsLastBytes = c.playCacheLen;
    _playStatsLastAt = DateTime.now();
    _playSpeedSamples.clear();
    _playSpeedSamples.add((_playStatsLastAt, _playStatsLastBytes));
    if (local) {
      // 本地缓存命中：推一次 {buffered=total, local:true, speed=0}
      unawaited(Updater.pushPlayStats(bufferedBytes: 0, totalBytes: e.size, speedBps: 0, preloadBytes: 0, local: true, metaOnly: true));
      _playStatsTimer = Timer.periodic(const Duration(milliseconds: 400), (_) {
        unawaited(Updater.pushPlayStats(bufferedBytes: 0, totalBytes: e.size, speedBps: 0, preloadBytes: 0, local: true, metaOnly: true));
      });
      return;
    }
    _playDurationMs = 0;
    _playPreloadStarted = false;
    _playPreloadTargetBytes = 0;
    _playSpeedEma = 0;
    // 1.5.41：仅 Wi-Fi 预加载开关（SharedPreferences yy_preload_wifi_only，默认开；读取失败保守为开）
    _playPreloadWifiOnly = true;
    unawaited(SharedPreferences.getInstance().then((sp) {
      _playPreloadWifiOnly = sp.getBool('yy_preload_wifi_only') ?? true;
    }).catchError((_) {
      _playPreloadWifiOnly = true;
    }));
    _playInfoFetchAt = null;
    unawaited(Updater.getPlayNetType().then((t) => _playNetType = t));
    unawaited(Updater.getPlayInfo().then((info) {
      final d = info?['durationMs'];
      if (d is num && d > 0) _playDurationMs = d.toInt();
    }));
    _playStatsTimer = Timer.periodic(const Duration(milliseconds: 400), (_) {
      final now = DateTime.now();
      final len = c.playCacheLen;
      // 1.5.43：seek/缓冲/flat 不重置统计基线与 timer —— 仅追加样本；len 回退（异常）按增量 0，不把基线改小
      _playSpeedSamples.add((now, len));
      if (len >= _playStatsLastBytes) _playStatsLastBytes = len;
      final speed = playSpeedBps(_playSpeedSamples, now); // 最近 1s 窗口增量/秒
      _playStatsLastAt = now;
      _playSpeedEma = _playSpeedEma == 0 ? speed.toDouble() : (_playSpeedEma * 0.7 + speed * 0.3); // 1s 增量平滑（供预加载 R_d）
      final total = e.size > 0 ? e.size : c.playCacheSize;
      // 1.5.41：每次评估前重取播放器时长/尺寸（durationMs==0 时每 1s 一次；成功后用真实时长算 Rv）
      if (_playDurationMs <= 0 && (_playInfoFetchAt == null || now.difference(_playInfoFetchAt!).inMilliseconds >= 1000)) {
        _playInfoFetchAt = now;
        unawaited(Updater.getPlayInfo().then((info) {
          final d = info?['durationMs'];
          if (d is num && d > 0) _playDurationMs = d.toInt();
        }));
      }
      // 1.5.40：时长/网速/自适应预加载评估（每 2s 一次；不阻塞开播/播放）
      _maybeEvalPreload(e, c, now);
      unawaited(Updater.pushPlayStats(bufferedBytes: 0, totalBytes: total, speedBps: 0, preloadBytes: 0, local: false, metaOnly: true)); // 1.5.47：Dart 只推 total/local，buffered/speed 由 ExoPlayer 提供
    });
  }

  Future<void> _playMedia(FsEntry e) async {
    final c = _c;
    _stopPlayStats();
    if (c.transfer != null) {
      showYYToast(context, '正在传输中，请稍候或先取消');
      return;
    }
    final seq = ++_openSeq;
    setState(() => _openingMediaName = e.name);
    var okPlay = false;
    var reason = '暂时无法播放，请重试';
    var localPlayed = false; // 1.5.39：本次是否本地缓存命中播放
    try {
      // 先结束可能仍在播放的旧 PlayActivity（同时会关闭旧媒体服务 → 停旧缓存写入，保留旧 .part）
      await Updater.stopPlayback();
      String? cachePath;
      String? finalPath;
      try {
        final ext = await Updater.externalFilesDir();
        if (ext.isNotEmpty) {
          finalPath = mediaCachePath(externalFilesDir: ext, path: e.path, size: e.size, name: e.name);
          final f = File(finalPath);
          if (await f.exists() && mediaCacheComplete(localLen: await f.length(), remoteSize: e.size)) {
            cachePath = finalPath;
          } else {
            // 上次刚好写满但还没 rename 的 .part → 直接原子改名命中，不重新缓存
            final part = File(mediaCachePartPath(finalPath));
            if (await part.exists() && mediaCacheComplete(localLen: await part.length(), remoteSize: e.size)) {
              try {
                if (await f.exists()) await f.delete();
                await part.rename(finalPath);
                cachePath = finalPath;
              } catch (_) {}
            }
          }
        }
      } catch (_) {}
      if (cachePath != null) {
        localPlayed = true;
        debugPrint('YY playMedia cache hit path=$cachePath');
        try {
          okPlay = await Updater.playStream(
            url: '',
            mime: fsMediaMime(e.name),
            title: e.name,
            path: e.path,
            playlist: _mediaPlaylistJson(e),
            index: _mediaPlaylistIndex(e),
            localPath: cachePath,
          );
        } on UpdateException catch (ex) {
          debugPrint('YY playStream(local) failed code=${ex.code} message=${ex.message}');
          okPlay = false;
        }
        if (!okPlay) reason = '暂时无法打开播放器，请重试';
      } else {
        // 未命中/部分缓存：流式播放（回环 URL）；HTTP 层会复用 .part 前缀并从其后 fs_dl 续传，同时把读到的字节继续追加 .part
        final url = await c.startMediaStream(name: e.name, path: e.path);
        if (url == null) {
          debugPrint('YY playMedia startMediaStream failed: ${c.lastError}');
          reason = _humanPlayReason(c.lastError);
        } else {
          // 先起流（内部会关闭旧服务并清旧缓存状态），再配置本次播放的落盘缓存（复用已有 .part 前缀）
          if (finalPath != null) {
            try {
              await c.setPlayCache(finalPath: finalPath, remoteSize: e.size);
            } catch (_) {}
          }
          try {
            okPlay = await Updater.playStream(
              url: url,
              mime: fsMediaMime(e.name),
              title: e.name,
              path: e.path,
              playlist: _mediaPlaylistJson(e),
              index: _mediaPlaylistIndex(e),
            );
          } on UpdateException catch (ex) {
            debugPrint('YY playStream failed code=${ex.code} message=${ex.message}');
            okPlay = false;
          }
          if (!okPlay) reason = '暂时无法打开播放器，请重试';
        }
      }
    } on UpdateException catch (ex) {
      debugPrint('YY playMedia failed code=${ex.code} message=${ex.message}');
      reason = _humanPlayReason(ex.message);
    } catch (ex) {
      debugPrint('YY playMedia failed $ex');
      reason = '暂时无法打开播放器，请重试';
    } finally {
      if (mounted && seq == _openSeq) setState(() => _openingMediaName = null);
    }
    if (okPlay) {
      // 1.5.40：开播不等待预加载；预加载由统计定时器在“已缓冲 ≥2s 且 Wi-Fi（或用户允许流量）+ R_d 足够”后自适应启动
      _startPlayStats(e, c, local: localPlayed);
    }
    if (!mounted || okPlay) return;
    _showPlayFailure(e, reason);
  }

  /// 技术原因 → 人话（细节进日志）。
  String _humanPlayReason(String? raw) {
    final m = (raw ?? '').trim();
    if (m.contains('未连接') || m.contains('断开')) return '文件连接已断开，请重新连接后再试';
    if (m.contains('正在传输')) return '正在传输中，请稍候或先取消';
    if (m.contains('NO_PLUGIN') || m.contains('不支持')) return '当前版本暂不支持内置播放器';
    return '暂时无法播放，请重试';
  }

  void _showPlayFailure(FsEntry e, String reason) {
    showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(24)),
        title: const Text('无法播放'),
        content: Text('无法播放：$reason', style: const TextStyle(fontSize: 15, color: YYColors.ink2, height: 1.55)),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(),
            child: const Text('关闭', style: TextStyle(fontSize: 15, color: YYColors.muted)),
          ),
          TextButton(
            onPressed: () {
              Navigator.of(ctx).pop();
              _playMedia(e);
            },
            child: const Text('重试', style: TextStyle(fontSize: 15, color: YYColors.primary, fontWeight: FontWeight.w600)),
          ),
        ],
      ),
    );
  }

  /// 「正在打开…」轻量底部条（起播只需很短时间，成功后立即消失）。
  Widget _openingBar() {
    return Container(
      margin: const EdgeInsets.fromLTRB(12, 0, 12, 10),
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(22),
        border: Border.all(color: YYColors.line),
        boxShadow: YYColors.popShadow,
      ),
      child: Row(
        children: [
          const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2, color: YYColors.primary)),
          const SizedBox(width: 10),
          Expanded(
            child: Text(
              '正在打开 ${_openingMediaName ?? ''}…',
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: YYColors.ink, height: 1.45),
            ),
          ),
        ],
      ),
    );
  }

  void _downloadEntry(FsEntry e) {
    final c = _c;
    _lastReqName = e.name;
    _lastReqPath = e.path;
    final started = c.download(e.name, e.path);
    if (!started && c.lastError != null && mounted) {
      showYYToast(context, c.lastError!, error: true);
    }
  }

  Future<void> _pickAndUpload() async {
    if (_picking) return;
    final c = _c;
    if (c.transfer != null) {
      showYYToast(context, '正在传输中，请稍候或先取消');
      return;
    }
    if (!c.connected) {
      showYYToast(context, '文件连接已断开', error: true);
      return;
    }
    setState(() => _picking = true);
    try {
      final picked = await Updater.pickFile();
      if (!mounted || picked == null) return;
      final filePath = (picked['path'] ?? '').toString();
      final name = (picked['name'] ?? '').toString();
      if (filePath.isEmpty || name.isEmpty) {
        showYYToast(context, '读取文件失败，请重试', error: true);
        return;
      }
      final ok = c.upload(filePath: filePath, name: name, dir: c.currentPath);
      if (!ok && c.lastError != null && mounted) showYYToast(context, c.lastError!, error: true);
    } catch (_) {
      if (mounted) showYYToast(context, '选择文件失败，请重试', error: true);
    } finally {
      if (mounted) setState(() => _picking = false);
    }
  }

  Future<void> _clearMediaCache() async {
    var simpleOk = true;
    try {
      simpleOk = await Updater.clearMedia3Cache(); // 1.5.47：同时清 ExoPlayer SimpleCache
    } catch (_) {
      simpleOk = false;
    }
    final n = await _c.clearMediaCache();
    if (!mounted) return;
    showYYToast(context, (!simpleOk) ? '清理播放缓存失败（播放器缓存未清掉）' : (n > 0 ? '已清理播放缓存（$n 个文件）' : '已清理播放缓存'));
  }

  Future<void> _showMore() async {
    final c = _c;
    // 1.5.50：「更多」底部菜单——圆角 22 白弹层 + 拖拽条；三项（刷新 / 清理播放缓存 / 关闭文件页）不变，
    // 行高 56、左侧 32 圆角图标底块 + 16 图标、组间分隔线。
    await showModalBottomSheet<void>(
      context: context,
      showDragHandle: true,
      backgroundColor: Colors.white,
      shape: const RoundedRectangleBorder(borderRadius: BorderRadius.vertical(top: Radius.circular(22))),
      builder: (ctx) {
        Widget row(IconData icon, String label, VoidCallback onTap) {
          return InkWell(
            onTap: onTap,
            child: SizedBox(
              height: 56,
              child: Padding(
                padding: const EdgeInsets.symmetric(horizontal: 18),
                child: Row(
                  children: [
                    Container(
                      width: 32,
                      height: 32,
                      alignment: Alignment.center,
                      decoration: BoxDecoration(color: const Color(0xFFF2EFFF), borderRadius: BorderRadius.circular(10)),
                      child: Icon(icon, size: 16, color: const Color(0xFF5F66E3)),
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: Text(label, style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600, color: YYColors.ink, height: 1.4)),
                    ),
                  ],
                ),
              ),
            ),
          );
        }

        return SafeArea(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              row(Icons.refresh_rounded, '刷新', () {
                Navigator.of(ctx).pop();
                c.refresh();
              }),
              Container(height: 1, margin: const EdgeInsets.symmetric(horizontal: 18), color: const Color(0xFFF0F2F8)),
              row(Icons.cleaning_services_outlined, '清理播放缓存', () {
                Navigator.of(ctx).pop();
                _clearMediaCache();
              }),
              Container(height: 1, margin: const EdgeInsets.symmetric(horizontal: 18), color: const Color(0xFFF0F2F8)),
              row(Icons.close_rounded, '关闭文件页', () {
                Navigator.of(ctx).pop();
                Navigator.of(context).maybePop();
              }),
              const SizedBox(height: 8),
            ],
          ),
        );
      },
    );
  }

  // ------------------------------------------------------------------ 底部传输 dock

  Widget _dock(FsController c) {
    final tr = c.transfer;
    if (tr != null) {
      final isUpload = tr.kind == FsTransferKind.upload;
      final now = DateTime.now().millisecondsSinceEpoch;
      if (_speedTransferId != tr.id) {
        _speedTransferId = tr.id;
        _speedLastMs = now;
        _speedLastDone = tr.done;
        _speedBytesPerSec = 0;
      } else if (now - _speedLastMs >= 400) {
        final dt = (now - _speedLastMs) / 1000.0;
        final db = tr.done - _speedLastDone;
        if (dt > 0 && db > 0) {
          final inst = db / dt;
          _speedBytesPerSec = _speedBytesPerSec <= 0 ? inst : (_speedBytesPerSec * 0.6 + inst * 0.4);
        }
        _speedLastMs = now;
        _speedLastDone = tr.done;
      }
      final pct = (tr.fraction * 100).round();
      final remainSec = tr.total > 0 && _speedBytesPerSec > 50 ? ((tr.total - tr.done) / _speedBytesPerSec).ceil() : null;
      final from = widget.deviceName.isEmpty ? '对方电脑' : widget.deviceName;
      return Container(
        margin: const EdgeInsets.fromLTRB(12, 0, 12, 10),
        padding: const EdgeInsets.fromLTRB(14, 12, 6, 12),
        decoration: BoxDecoration(
          color: Colors.white,
          borderRadius: BorderRadius.circular(22),
          border: Border.all(color: YYColors.line),
          boxShadow: YYColors.popShadow,
        ),
        child: Column(
          children: [
            Row(
              children: [
                _typeTile(isUpload ? Icons.upload_rounded : Icons.download_rounded, YYColors.primary, YYColors.primarySoft, 36),
                const SizedBox(width: 10),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        isUpload ? '正在上传 · 到 ${c.displayPath}' : '正在下载 · 来自 $from',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(fontSize: 12, color: YYColors.muted, height: 1.45),
                      ),
                      const SizedBox(height: 1),
                      Text(
                        tr.name,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.45),
                      ),
                    ],
                  ),
                ),
                YYHitBox(
                  semanticLabel: '取消传输',
                  onTap: () => c.cancelTransfer(),
                  child: const Padding(
                    padding: EdgeInsets.symmetric(horizontal: 6),
                    child: Text('取消', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.primary)),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Padding(
              padding: const EdgeInsets.only(right: 8),
              child: ClipRRect(
                borderRadius: BorderRadius.circular(999),
                child: LinearProgressIndicator(value: tr.fraction, minHeight: 6, backgroundColor: YYColors.line2, color: YYColors.primary),
              ),
            ),
            const SizedBox(height: 8),
            Padding(
              padding: const EdgeInsets.only(right: 8),
              child: Row(
                children: [
                  Expanded(
                    child: Text(
                      '$pct% · ${fsBytesText(tr.done)} / ${fsBytesText(tr.total)}',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 12, color: YYColors.muted, height: 1.45),
                    ),
                  ),
                  if (remainSec != null)
                    Text(
                      remainSec < 60 ? '剩余约 $remainSec 秒' : '剩余约 ${(remainSec / 60).ceil()} 分钟',
                      style: const TextStyle(fontSize: 12, color: YYColors.muted, height: 1.45),
                    ),
                ],
              ),
            ),
          ],
        ),
      );
    }
    if (c.lastDownloadedPath != null) {
      final path = c.lastDownloadedPath!;
      final name = c.lastDownloadedName ?? '文件';
      return _dockShell(
        icon: Icons.check_circle_rounded,
        color: YYColors.success,
        bg: YYColors.successSoft,
        title: '已保存：$name',
        sub: path,
        actions: [
          YYHitBox(
            semanticLabel: '打开已保存文件',
            onTap: () async {
              try {
                final ok = await Updater.openFile(path);
                if (!ok && mounted) showYYToast(context, '没有可打开这个文件的应用', error: true);
              } catch (_) {
                if (mounted) showYYToast(context, '没有可打开这个文件的应用', error: true);
              }
            },
            child: const Padding(
              padding: EdgeInsets.symmetric(horizontal: 6),
              child: Text('打开', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.primary)),
            ),
          ),
          YYHitBox(
            semanticLabel: '关闭下载提示',
            onTap: () => c.dismissDownloaded(),
            child: const Padding(
              padding: EdgeInsets.symmetric(horizontal: 6),
              child: Text('关闭', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.muted)),
            ),
          ),
        ],
      );
    }
    if (c.lastError != null) {
      final canRetry = _lastReqName != null && _lastReqPath != null;
      return _dockShell(
        icon: Icons.error_outline_rounded,
        color: YYColors.danger,
        bg: YYColors.dangerSoft,
        title: '下载失败了',
        sub: c.lastError!,
        actions: [
          if (canRetry)
            YYHitBox(
              semanticLabel: '重试下载',
              onTap: () {
                _speedTransferId = -1;
                final started = c.download(_lastReqName!, _lastReqPath!);
                if (!started && c.lastError != null && mounted) showYYToast(context, c.lastError!, error: true);
              },
              child: const Padding(
                padding: EdgeInsets.symmetric(horizontal: 6),
                child: Text('重试', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.primary)),
              ),
            ),
          YYHitBox(
            semanticLabel: '关闭提示',
            onTap: () => c.dismissBanners(),
            child: const Padding(
              padding: EdgeInsets.symmetric(horizontal: 6),
              child: Text('关闭', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.muted)),
            ),
          ),
        ],
      );
    }
    final notice = c.lastNotice;
    if (notice != null && notice.isNotEmpty) {
      return _dockShell(
        icon: Icons.info_outline_rounded,
        color: YYColors.info,
        bg: YYColors.infoSoft,
        title: notice,
        sub: '',
        actions: [
          YYHitBox(
            semanticLabel: '关闭提示',
            onTap: () => c.dismissBanners(),
            child: const Padding(
              padding: EdgeInsets.symmetric(horizontal: 6),
              child: Text('关闭', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: YYColors.muted)),
            ),
          ),
        ],
      );
    }
    return const SizedBox.shrink();
  }

  Widget _dockShell({
    required IconData icon,
    required Color color,
    required Color bg,
    required String title,
    required String sub,
    required List<Widget> actions,
  }) {
    return Container(
      margin: const EdgeInsets.fromLTRB(12, 0, 12, 10),
      padding: const EdgeInsets.fromLTRB(14, 12, 6, 12),
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(22),
        border: Border.all(color: YYColors.line),
        boxShadow: YYColors.popShadow,
      ),
      child: Row(
        children: [
          _typeTile(icon, color, bg, 36),
          const SizedBox(width: 10),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  title,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.45),
                ),
                if (sub.isNotEmpty) ...[
                  const SizedBox(height: 1),
                  Text(
                    sub,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(fontSize: 10.5, color: YYColors.muted, height: 1.45),
                  ),
                ],
              ],
            ),
          ),
          ...actions,
        ],
      ),
    );
  }
}
