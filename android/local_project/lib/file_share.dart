// 文件互传 / 共享文件夹（手机端控制侧状态机；协议与桌面端 FileShareCodec.java / FileShareController.java 一致）。
//
// 文本 JSON（t 字段）与二进制帧走同一条 "xk" WebRTC DataChannel（顺序一致）：
//   {"t":"fs_info"} → {"t":"fs_info","root":..,"enabled":true}；未开启共享 → {"t":"fs_err","id":0,"msg":"未开启文件共享"}
//   {"t":"fs_list","id":N,"path":"子/路径"} → {"t":"fs_list","id":N,"path":..,"parent":..|null,"entries":[{"name","dir","size","mtime"}]}
//   {"t":"fs_dl","id":N,"path":"相对文件路径"} → {"t":"fs_dl_begin","id":N,"name":..,"size":..} → 二进制 [FSDL][id][≤16KB]… → {"t":"fs_dl_end","id":N,"ok":true}
//   {"t":"fs_ul_begin","id":N,"dir":"相对目录","name":..,"size":..} → {"t":"fs_ul_ready","id":N} → 二进制 [FSUL][id][≤16KB]… → {"t":"fs_ul_end","id":N} → {"t":"fs_ul_done","id":N,"ok":true,"bytes":..}
//   取消：{"t":"fs_dl_cancel","id":N} / {"t":"fs_ul_cancel","id":N}；错误统一 {"t":"fs_err","id":N,"msg":..}
//   二进制帧：[4B ASCII "FSDL"/"FSUL"][4B 大端 int32 id][payload ≤ 16KB]；发送时等 bufferedAmount ≤ 256KB。
import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter/foundation.dart';

import 'file_stream_server.dart';
import 'media_cache.dart';

const int kFsHeaderSize = 8;
const int kFsMaxChunk = 16 * 1024;
const int kFsMaxBuffered = 256 * 1024;
const int kFsMaxFile = 4 * 1024 * 1024 * 1024;

/// 二进制帧 tag：主机 → 控制端下载块 "FSDL"。
const int kFsTagDl = 0x4653444C;

/// 二进制帧 tag：控制端 → 主机上传块 "FSUL"。
const int kFsTagUl = 0x4653554C;

/// 组一帧二进制：[tag 4B 大端][id 4B 大端][payload]；len 必须 0..16KB。
Uint8List fsFrame(int tag, int id, List<int> data, [int offset = 0, int? length]) {
  final len = length ?? (data.length - offset);
  if (len < 0 || len > kFsMaxChunk) throw ArgumentError('chunk too large: $len');
  final out = Uint8List(kFsHeaderSize + len);
  out[0] = (tag >> 24) & 0xFF;
  out[1] = (tag >> 16) & 0xFF;
  out[2] = (tag >> 8) & 0xFF;
  out[3] = tag & 0xFF;
  out[4] = (id >> 24) & 0xFF;
  out[5] = (id >> 16) & 0xFF;
  out[6] = (id >> 8) & 0xFF;
  out[7] = id & 0xFF;
  if (len > 0) out.setRange(kFsHeaderSize, kFsHeaderSize + len, data, offset);
  return out;
}

int fsTagOf(Uint8List f) {
  if (f.length < kFsHeaderSize) return 0;
  return ((f[0] & 0xFF) << 24) | ((f[1] & 0xFF) << 16) | ((f[2] & 0xFF) << 8) | (f[3] & 0xFF);
}

int fsIdOf(Uint8List f) {
  if (f.length < kFsHeaderSize) return 0;
  return ((f[4] & 0xFF) << 24) | ((f[5] & 0xFF) << 16) | ((f[6] & 0xFF) << 8) | (f[7] & 0xFF);
}

bool _isReservedDeviceName(String name) {
  var base = name;
  final dot = base.indexOf('.');
  if (dot >= 0) base = base.substring(0, dot);
  base = base.trim().toUpperCase();
  if (base == 'CON' || base == 'PRN' || base == 'AUX' || base == 'NUL') return true;
  if (base.length == 4 && (base.startsWith('COM') || base.startsWith('LPT'))) {
    final c = base.codeUnitAt(3);
    return c >= 0x31 && c <= 0x39;
  }
  return false;
}

/// 把对端给的文件名规整成安全的单级文件名（不含分隔符 / 盘符冒号 / 控制字符；
/// 保留设备名与 "."/".." 回退为 fallback），与桌面 FileShareCodec.safeName 一致。
String fsSafeName(String? name, String fallback) {
  if (name == null) return fallback;
  var s = name.replaceAll('\\', '/');
  final slash = s.lastIndexOf('/');
  if (slash >= 0) s = s.substring(slash + 1);
  final sb = StringBuffer();
  for (final c in s.runes) {
    if (c < 0x20 || c == 0x7F) continue;
    final ch = String.fromCharCode(c);
    if ('<>:"|?*/\\'.contains(ch)) {
      sb.write('_');
    } else {
      sb.write(ch);
    }
  }
  s = sb.toString().trim();
  while (s.endsWith('.') || s.endsWith(' ')) {
    s = s.substring(0, s.length - 1).trim();
  }
  if (s.isEmpty || s == '.' || s == '..') return fallback;
  if (_isReservedDeviceName(s)) return fallback;
  return s;
}

/// 重命名加 " (n)"：n <= 0 原样返回；"a.txt",1 → "a (1).txt"；"readme",2 → "readme (2)"。
String fsNumbered(String name, int n) {
  if (n <= 0) return name;
  final dot = name.lastIndexOf('.');
  if (dot > 0) return '${name.substring(0, dot)} ($n)${name.substring(dot)}';
  return '$name ($n)';
}

/// 远端相对路径拼接（根为空串；整机模式盘符如 'C:' → 'C:/name'）。
String fsJoinPath(String dir, String name) => dir.isEmpty ? name : '$dir/$name';

/// 从条目名/路径解析盘符：`C:`、`C:\\`、`本地磁盘 (C:)`、`系统 (D:)` → `C:` / `D:`；不是盘符返回 null。
String? fsDriveOfName(String name) {
  final s = name.trim();
  var m = RegExp(r'^([A-Za-z]):[\\/]?$').firstMatch(s);
  if (m != null) return '${m.group(1)!.toUpperCase()}:';
  m = RegExp(r'\(([A-Za-z]):\)\s*$').firstMatch(s);
  if (m != null) return '${m.group(1)!.toUpperCase()}:';
  return null;
}

/// 当前路径展示文本：'' → `/`；`C:` → `C:/`；`C:/Users` → `C:/Users`；受限模式相对路径 → `/Docs`。
String fsDisplayPath(String path) {
  if (path.isEmpty) return '/';
  if (RegExp(r'^[A-Za-z]:$').hasMatch(path)) return '$path/';
  if (RegExp(r'^[A-Za-z]:/').hasMatch(path)) return path;
  return '/$path';
}

/// 条目显示名：整机模式 host 若只给 "C:" 这类盘符名，展示为「本地磁盘 (C:)」；其它原样（已有友好名）。
String fsEntryDisplayName(FsEntry e) {
  if (e.dir && RegExp(r'^[A-Za-z]:$').hasMatch(e.name)) return '本地磁盘 (${e.name})';
  return e.name;
}

/// 在线预览上限：整文件 ≤ 20MB；文本只预览前 256KB。
const int kFsPreviewMaxBytes = 20 * 1024 * 1024;
const int kFsPreviewMaxTextBytes = 256 * 1024;

/// 可在线预览的图片扩展名。
const Set<String> kFsImageExts = {'jpg', 'jpeg', 'png', 'gif', 'webp', 'bmp'};

/// 可在线预览的文本扩展名。
const Set<String> kFsTextExts = {
  'txt', 'log', 'json', 'xml', 'md', 'ini', 'csv', 'yml', 'yaml', 'sql',
  'conf', 'cfg', 'properties', 'bat', 'cmd', 'ps1', 'sh', 'js', 'ts', 'css',
  'html', 'htm', 'dart', 'py', 'java', 'kt', 'gradle', 'toml', 'env', 'srt', 'nfo',
};

/// 可用系统播放器打开的媒体扩展名（视频 / 音频）：下载到 cacheDir/preview 临时文件后 ACTION_VIEW 打开。
const Set<String> kFsMediaExts = {
  'mp4', 'mkv', 'mov', 'webm', 'avi', 'm4v', '3gp',
  'mp3', 'm4a', 'wav', 'flac', 'aac', 'ogg', 'opus', 'wma',
};

enum FsPreviewKind { image, text, media }

/// 根据文件名扩展名判断能否在线预览/播放：图片 / 文本 / 媒体（视频音频）；其它返回 null。
FsPreviewKind? fsPreviewKindFor(String name) {
  final dot = name.lastIndexOf('.');
  if (dot < 0 || dot == name.length - 1) return null;
  final ext = name.substring(dot + 1).toLowerCase();
  if (kFsImageExts.contains(ext)) return FsPreviewKind.image;
  if (kFsTextExts.contains(ext)) return FsPreviewKind.text;
  if (kFsMediaExts.contains(ext)) return FsPreviewKind.media;
  return null;
}

/// 去掉被截断的 UTF-8 文本末尾不完整的多字节序列（0~3 字节），避免文本预览截断处被误判为 GBK。
Uint8List trimIncompleteUtf8Tail(Uint8List bytes) {
  if (bytes.isEmpty) return bytes;
  var i = bytes.length - 1;
  var continuation = 0;
  while (i >= 0 && continuation < 3 && (bytes[i] & 0xC0) == 0x80) {
    i--;
    continuation++;
  }
  if (i < 0) return bytes;
  final lead = bytes[i];
  int expected;
  if (lead < 0x80) {
    expected = 1;
  } else if (lead >= 0xC2 && lead <= 0xDF) {
    expected = 2;
  } else if (lead >= 0xE0 && lead <= 0xEF) {
    expected = 3;
  } else if (lead >= 0xF0 && lead <= 0xF4) {
    expected = 4;
  } else {
    return bytes;
  }
  final have = bytes.length - i;
  if (have < expected) return Uint8List.sublistView(bytes, 0, i);
  return bytes;
}

/// 解码文本预览字节：UTF-8 严格解码失败时用 [gbkDecoder]（平台 GBK/GB18030）兜底；
/// 仍失败则 UTF-8 容错（替换字符）。[truncated] 为 true 时先去掉截断处不完整的多字节序列。
Future<String> decodeTextBytes(Uint8List bytes, {Future<String?> Function(Uint8List)? gbkDecoder, bool truncated = false}) async {
  final data = truncated ? trimIncompleteUtf8Tail(bytes) : bytes;
  try {
    return utf8.decode(data, allowMalformed: false);
  } on FormatException {
    if (gbkDecoder != null) {
      try {
        final s = await gbkDecoder(data);
        if (s != null) return s;
      } catch (_) {}
    }
    return utf8.decode(data, allowMalformed: true);
  }
}

/// 字节数文本：123 B / 12.3 KB / 1.2 MB / 1.1 GB。
String fsBytesText(int bytes) {
  if (bytes < 0) return '--';
  if (bytes >= 1024 * 1024 * 1024) return '${(bytes / 1024 / 1024 / 1024).toStringAsFixed(1)} GB';
  if (bytes >= 1024 * 1024) return '${(bytes / 1024 / 1024).toStringAsFixed(1)} MB';
  if (bytes >= 1024) return '${(bytes / 1024).toStringAsFixed(1)} KB';
  return '$bytes B';
}

/// 修改时间文本（本地时区 yyyy-MM-dd HH:mm）；无效时间返回空串。
String fsTimeText(int mtimeMs) {
  if (mtimeMs <= 0) return '';
  final d = DateTime.fromMillisecondsSinceEpoch(mtimeMs);
  String two(int v) => v.toString().padLeft(2, '0');
  return '${d.year}-${two(d.month)}-${two(d.day)} ${two(d.hour)}:${two(d.minute)}';
}

class FsEntry {
  const FsEntry({
    required this.name,
    required this.dir,
    required this.size,
    required this.mtime,
    required this.path,
    this.total,
    this.free,
  });

  final String name;
  final bool dir;
  final int size;
  final int mtime;

  /// 请求时使用的路径：优先 host 给的 entry.path；整机模式根列表用盘符（"C:"）；否则 currentPath/name。
  final String path;

  /// 磁盘容量（host 1.5.20 在 fs_list 根条目附 `total`/`free` 字节数）；旧 host 没有 → null（UI 省略容量条）。
  final int? total;
  final int? free;
}

enum FsTransferKind { download, upload }

class FsTransfer {
  FsTransfer({required this.id, required this.kind, required this.name, required this.total});

  final int id;
  final FsTransferKind kind;
  String name;
  int total;
  int done = 0;

  double get fraction => total > 0 ? (done / total).clamp(0.0, 1.0).toDouble() : 0.0;
}

/// 在线预览状态（fs_dl 收进内存，不写下载目录、不留副本）。
class FsPreview {
  FsPreview({required this.id, required this.kind, required this.name, required this.total});

  final int id;
  final FsPreviewKind kind;
  final String name;
  int total;
  int done = 0;
  bool loading = true;
  bool truncated = false;
  Uint8List? bytes;
  String? error;

  /// 预览的远端路径（「下载到手机」/ 分享时重新发起 fs_dl 用）。
  String? path;

  /// 媒体在线播放（视频/音频）：本地回环 HTTP 播放地址（边下边播 + Range 拖动，不落盘）。
  String? streamUrl;

  /// 媒体预览页是否已用系统播放器/浏览器打开该地址。
  bool streamLaunched = false;

  double get fraction => total > 0 ? (done / total).clamp(0.0, 1.0).toDouble() : 0.0;
}

/// DataChannel 发送接口（由会话页实现：文本 / 二进制帧 / bufferedAmount）。
abstract class FsOutbound {
  bool get isConnected;
  Future<void> sendText(String text);
  Future<void> sendBinary(Uint8List frame);
  int get bufferedAmount;
}

/// fs_dl 流式请求的回调（媒体在线播放：多路并发、按 id 区分）。
class FsStreamCallbacks {
  FsStreamCallbacks({required this.onBegin, required this.onData, required this.onEnd, required this.onError});

  final void Function(int id, int size, int? offset) onBegin;
  final void Function(int id, Uint8List data) onData;
  final void Function(int id) onEnd;
  final void Function(int id, String msg) onError;
}

/// 文件互传控制侧状态机（UI 无关，可单测）：
/// · 共享信息 fs_info / 目录列表 fs_list / 下载 / 上传；
/// · 同一时刻只允许一个传输；下载先写 `.part`，完成后改名并自动去重（" (n)"）；
/// · 会话断开时关闭句柄、删除未完成的 `.part`、清空传输状态。
class FsController extends ChangeNotifier {
  FsController({
    required this.outbound,
    required this.ensureDownloadDir,
    this.ensureMediaDir,
    this.bufferPoll = const Duration(milliseconds: 5),
  });

  final FsOutbound outbound;

  /// 下载保存目录（手机端为 getExternalFilesDir/shared/），首次需要时才创建。
  final Future<Directory> Function() ensureDownloadDir;

  /// 旧媒体缓存目录（app cacheDir/preview/）：仅用于清理 1.4.7 及以前整份下载留下的临时文件；
  /// 1.4.8 起视频/音频改为本地回环 HTTP 边下边播，不再写这些文件。
  final Future<Directory> Function()? ensureMediaDir;

  /// 上传等待发送缓冲回落时的轮询间隔（测试可缩短）。
  final Duration bufferPoll;

  int _nextId = 1;
  int? _pendingListId;
  bool _infoPending = false;

  // ---- 共享信息 ----
  bool infoLoaded = false;
  bool enabled = false;
  String rootName = '';
  String? infoError;

  // ---- 目录列表 ----
  String currentPath = '';
  String? currentParent;
  List<FsEntry> entries = const [];
  bool loadingList = false;
  String? listError;

  // ---- 传输（同一时刻只允许一个） ----
  FsTransfer? transfer;
  String? lastError;
  String? lastNotice;
  String? lastDownloadedPath;
  String? lastDownloadedName;

  // 下载内部状态
  RandomAccessFile? _dlRaf;
  File? _dlPart;
  File? _dlTarget;
  String _dlBaseName = 'download.bin';
  String? _dlCustomTarget; // 1.5.14：自定义目标路径（播放缓存：<hash>.<ext>.part → rename）
  String? _dlReservedKey;
  int _dlExpected = 0;
  int _dlReceived = 0;
  int _dlLastNotifyMs = 0;
  bool _dlStarted = false;

  // 上传内部状态
  String? _ulFilePath;
  bool _ulCanceled = false;
  bool _ulSending = false;
  int _ulLastNotifyMs = 0;

  final Set<String> _reservedNames = {};
  Future<void> _queue = Future<void>.value();
  Timer? _infoTimer;
  Timer? _listTimer;
  Timer? _transferTimer;

  // ---- 在线预览（fs_dl 收进内存） ----
  FsPreview? preview;
  int? _previewId;
  BytesBuilder? _previewBuf;
  bool _previewStarted = false;
  int _previewLastNotifyMs = 0;
  // 媒体在线播放：本地回环 HTTP 流服务 + 多路 fs_dl 流回调（按 id 区分，独立于 transfer/preview）
  FsMediaHttpServer? _mediaServer;
  final Map<int, FsStreamCallbacks> _fsStreams = {};
  // 1.5.16：边播边缓存（播放数据落盘，不再起后台全量下载）—— 每个媒体流的绝对偏移 + .part 连续前缀写入器
  final Map<int, int> _fsStreamOffsets = {};
  String? _playCacheFinal;
  String? _playCachePart;
  int _playCacheSize = 0;
  int _playCacheLen = 0;
  RandomAccessFile? _playCacheRaf;
  Future<void> _playCacheChain = Future<void>.value();
  bool _playCacheFinalizing = false;
  // 1.5.39：有界前向预加载（顺序续写到 .part 前缀；退出/切视频立即取消并保留已下载）
  String? _preloadPath;
  int _preloadTarget = 0;
  int _preloadStreamId = 0;
  bool _legacyPartWrite = false; // 1.5.47：旧 .part 流式写入停用（SimpleCache 为唯一写入方；旧 .part 仅本地命中只读兼容）
  int _preloadRateBps = 0; // 1.5.41：预加载限速（0.6×(R_d−Rv)）
  int _preloadWinStartMs = 0;
  int _preloadWinBytes = 0;
  Timer? _preloadResumeTimer;
  Timer? _preloadSeekResumeTimer; // 1.5.45：seek 优先让路后的预加载恢复
  bool _disposed = false;
  int _mediaNotifyMs = 0;

  static const Duration _replyTimeout = Duration(seconds: 6);
  static const Duration _transferReplyTimeout = Duration(seconds: 8);

  void _cancelTimers() {
    _infoTimer?.cancel();
    _infoTimer = null;
    _listTimer?.cancel();
    _listTimer = null;
    _transferTimer?.cancel();
    _transferTimer = null;
  }

  /// 入站消息处理队列（保证文本与二进制按到达顺序处理）；等待队列清空（测试用）。
  Future<void> get idle => _queue;

  bool get connected => outbound.isConnected;

  // ------------------------------------------------------------------ 页面入口 / 刷新

  /// 打开文件页：重置并请求共享信息 + 根目录列表。
  void openPage() {
    lastError = null;
    lastNotice = null;
    listError = null;
    infoError = null;
    infoLoaded = false;
    enabled = false;
    entries = const [];
    currentPath = '';
    currentParent = null;
    _pendingListId = null;
    loadingList = false;
    if (!outbound.isConnected) {
      infoError = '未连接';
      notifyListeners();
      return;
    }
    requestInfo();
    list('');
  }

  void requestInfo() {
    _infoPending = true;
    _infoTimer?.cancel();
    _infoTimer = Timer(_replyTimeout, () {
      if (!_infoPending) return;
      _infoPending = false;
      infoLoaded = false;
      enabled = false;
      infoError = '被控端未响应（请确认被控端已开启文件共享）';
      notifyListeners();
    });
    notifyListeners();
    unawaited(() async {
      final ok = await _sendText({'t': 'fs_info'});
      if (!ok && _infoPending) {
        _infoTimer?.cancel();
        _infoTimer = null;
        _infoPending = false;
        infoLoaded = false;
        enabled = false;
        infoError = outbound.isConnected ? '发送失败' : '未连接';
        notifyListeners();
      }
    }());
  }

  /// 列出目录（path 为相对共享根的路径，'' = 根）。
  void list(String path) {
    final id = _nextId++;
    _pendingListId = id;
    loadingList = true;
    listError = null;
    _listTimer?.cancel();
    _listTimer = Timer(_replyTimeout, () {
      if (_pendingListId != id) return;
      _pendingListId = null;
      loadingList = false;
      listError = '被控端未响应（请确认被控端已开启文件共享）';
      notifyListeners();
    });
    notifyListeners();
    unawaited(() async {
      final ok = await _sendText({'t': 'fs_list', 'id': id, 'path': path});
      if (!ok && _pendingListId == id) {
        _listTimer?.cancel();
        _listTimer = null;
        _pendingListId = null;
        loadingList = false;
        listError = outbound.isConnected ? '发送失败' : '未连接';
        notifyListeners();
      }
    }());
  }

  void refresh() => list(currentPath);

  /// 进入目录条目：用 host 给的条目路径（整机模式盘符/盘符路径，兼容旧 host 的 name 拼接）。
  void openEntry(FsEntry e) => list(e.path);

  void openDir(String name) => list(fsJoinPath(currentPath, name));

  void goUp() {
    final p = currentParent;
    if (p != null) list(p);
  }

  /// 当前路径展示文本（'/'、'C:/'、'C:/Users'、'/Docs'）。
  String get displayPath => fsDisplayPath(currentPath);

  /// 整机模式根（盘符列表）：host 不接受在磁盘列表根上传（需先进入磁盘内的目录）。
  bool get atDriveListRoot =>
      currentPath.isEmpty && entries.isNotEmpty && entries.every((e) => e.dir && fsDriveOfName(e.name) != null);

  void dismissBanners() {
    lastError = null;
    lastNotice = null;
    notifyListeners();
  }

  void dismissDownloaded() {
    lastDownloadedPath = null;
    lastDownloadedName = null;
    notifyListeners();
  }

  // ------------------------------------------------------------------ 下载 / 上传 / 取消

  /// 发起下载。返回 false 表示未发起（传输进行中 / 未连接 / 文件不存在等，原因写入 lastError）。
  bool download(String name, String path, {String? targetPath}) {
    if (transfer != null) {
      lastError = '正在传输中，请稍候或先取消';
      notifyListeners();
      return false;
    }
    if (preview != null && preview!.loading) {
      lastError = '正在加载预览，请稍候或先关闭预览';
      notifyListeners();
      return false;
    }
    if (!outbound.isConnected) {
      lastError = '未连接';
      notifyListeners();
      return false;
    }
    final id = _nextId++;
    lastError = null;
    lastNotice = null;
    lastDownloadedPath = null;
    lastDownloadedName = null;
    transfer = FsTransfer(id: id, kind: FsTransferKind.download, name: name, total: 0);
    _dlStarted = false;
    _dlReceived = 0;
    _dlExpected = 0;
    _dlRaf = null;
    _dlPart = null;
    _dlTarget = null;
    _dlReservedKey = null;
    _dlBaseName = fsSafeName(name, 'download.bin');
    _dlCustomTarget = targetPath; // 1.5.14：播放缓存目标（null = 旧行为：shared/ 下自动命名）
    notifyListeners();
    unawaited(() async {
      final ok = await _sendText({'t': 'fs_dl', 'id': id, 'path': path});
      if (!ok) {
        _failTransfer(id, outbound.isConnected ? '发送失败' : '未连接');
        return;
      }
      _transferTimer?.cancel();
      _transferTimer = Timer(_transferReplyTimeout, () {
        if (transfer?.id == id && !_dlStarted) _failTransfer(id, '被控端未响应');
      });
    }());
    return true;
  }

  /// 发起上传（dir 为共享根下的相对目录，'' = 根）。返回 false 表示未发起（原因写入 lastError）。
  bool upload({required String filePath, required String name, required String dir}) {
    if (transfer != null) {
      lastError = '正在传输中，请稍候或先取消';
      notifyListeners();
      return false;
    }
    if (preview != null && preview!.loading) {
      lastError = '正在加载预览，请稍候或先关闭预览';
      notifyListeners();
      return false;
    }
    if (!outbound.isConnected) {
      lastError = '未连接';
      notifyListeners();
      return false;
    }
    final file = File(filePath);
    if (!file.existsSync()) {
      lastError = '文件不存在';
      notifyListeners();
      return false;
    }
    final size = file.lengthSync();
    if (size > kFsMaxFile) {
      lastError = '文件过大（超过 4GB）';
      notifyListeners();
      return false;
    }
    final id = _nextId++;
    lastError = null;
    lastNotice = null;
    _ulFilePath = filePath;
    _ulCanceled = false;
    _ulSending = false;
    _ulLastNotifyMs = 0;
    transfer = FsTransfer(id: id, kind: FsTransferKind.upload, name: name, total: size);
    notifyListeners();
    unawaited(() async {
      final ok = await _sendText({'t': 'fs_ul_begin', 'id': id, 'dir': dir, 'name': name, 'size': size});
      if (!ok) {
        _failTransfer(id, outbound.isConnected ? '发送失败' : '未连接');
        return;
      }
      _transferTimer?.cancel();
      _transferTimer = Timer(_transferReplyTimeout, () {
        if (transfer?.id == id && !_ulSending) _failTransfer(id, '被控端未响应');
      });
    }());
    return true;
  }

  /// 取消当前传输：通知对端清理（best effort），本端关闭句柄并删除未完成的 .part。
  void cancelTransfer() {
    final tr = transfer;
    if (tr == null) return;
    transfer = null;
    _transferTimer?.cancel();
    _transferTimer = null;
    if (tr.kind == FsTransferKind.download) {
      _dlCleanup();
      unawaited(_sendText({'t': 'fs_dl_cancel', 'id': tr.id}));
      lastNotice = '已取消下载：${tr.name}';
    } else {
      _ulCanceled = true;
      unawaited(_sendText({'t': 'fs_ul_cancel', 'id': tr.id}));
      lastNotice = '已取消上传：${tr.name}';
    }
    lastError = null;
    notifyListeners();
  }

  /// 会话断开 / 退出会话：取消并清空一切（不向对端发送消息），删除未完成的 .part。
  void onSessionClosed([String reason = '会话已断开']) {
    _cancelTimers();
    _infoPending = false;
    _pendingListId = null;
    loadingList = false;
    _ulCanceled = true;
    _dlCleanup();
    // 断线：取消所有在线播放流并关闭本地回环 HTTP 服务；关闭/清理在线预览（预览页监听 preview==null 后自动退出）。
    // 不再删除任何媒体缓存文件（流式播放不落盘；旧缓存只在下次媒体预览 / App 退出 / 手动清理时删除）。
    final streamIds = List<int>.from(_fsStreams.keys);
    _fsStreams.clear();
    _fsStreamOffsets.clear();
    for (final sid in streamIds) {
      unawaited(_sendText({'t': 'fs_dl_cancel', 'id': sid}));
    }
    unawaited(_closeMediaServer());
    _previewBuf = null;
    _previewId = null;
    _previewStarted = false;
    preview = null;
    final hadTransfer = transfer != null;
    transfer = null;
    infoLoaded = false;
    enabled = false;
    infoError = reason;
    if (hadTransfer) {
      lastError = reason;
      lastNotice = null;
    }
    notifyListeners();
  }

  // ------------------------------------------------------------------ 入站（DataChannel）

  /// 文本消息（仅处理 t 以 fs_ 开头的 JSON），按到达顺序排队处理。
  void onText(Map<String, dynamic> m) {
    final t = (m['t'] ?? '').toString();
    if (!t.startsWith('fs_')) return;
    _queue = _queue.then((_) => _handleText(m)).catchError((Object _) {});
  }

  /// 二进制帧（FSDL 下载块），按到达顺序排队处理。
  void onBinary(Uint8List data) {
    _queue = _queue.then((_) => _handleBinary(data)).catchError((Object _) {});
  }

  Future<bool> _sendText(Map<String, dynamic> m) async {
    try {
      await outbound.sendText(jsonEncode(m));
      return true;
    } catch (_) {
      return false;
    }
  }

  Future<bool> _sendBinary(Uint8List frame) async {
    try {
      await outbound.sendBinary(frame);
      return true;
    } catch (_) {
      return false;
    }
  }

  static int _intOf(dynamic v, [int def = 0]) {
    if (v is num) return v.toInt();
    if (v is String) return int.tryParse(v) ?? def;
    return def;
  }

  Future<void> _handleText(Map<String, dynamic> m) async {
    final t = (m['t'] ?? '').toString();
    switch (t) {
      case 'fs_info':
        _infoTimer?.cancel();
        _infoTimer = null;
        _infoPending = false;
        infoLoaded = true;
        enabled = m['enabled'] != false;
        rootName = (m['root'] ?? '').toString();
        infoError = null;
        notifyListeners();
        return;
      case 'fs_err':
        _handleErr(m);
        return;
      case 'fs_list':
        _handleList(m);
        return;
      case 'fs_dl_begin':
        await _handleDownloadBegin(m);
        return;
      case 'fs_dl_end':
        await _handleDownloadEnd(m);
        return;
      case 'fs_ul_ready':
        _handleUploadReady(m);
        return;
      case 'fs_ul_done':
        _handleUploadDone(m);
        return;
      default:
        return;
    }
  }

  void _handleErr(Map<String, dynamic> m) {
    final id = _intOf(m['id']);
    var msg = (m['msg'] ?? '').toString().trim();
    if (msg.isEmpty) msg = '操作失败';
    final streamL = _fsStreams.remove(id);
    if (streamL != null) {
      _fsStreamOffsets.remove(id);
      streamL.onError(id, msg);
      return;
    }
    if (id == 0) {
      _infoTimer?.cancel();
      _infoTimer = null;
      _infoPending = false;
      infoLoaded = false;
      enabled = false;
      infoError = msg;
      notifyListeners();
      return;
    }
    if (_pendingListId == id) {
      _listTimer?.cancel();
      _listTimer = null;
      _pendingListId = null;
      loadingList = false;
      listError = msg;
      notifyListeners();
      return;
    }
    if (_previewId == id && preview != null) {
      _failPreview(id, msg);
      return;
    }
    final tr = transfer;
    if (tr != null && tr.id == id) {
      _failTransfer(id, msg);
      return;
    }
    lastError = msg;
    notifyListeners();
  }

  void _handleList(Map<String, dynamic> m) {
    final id = _intOf(m['id']);
    if (_pendingListId != id) return; // 过期 / 非当前请求的列表
    _listTimer?.cancel();
    _listTimer = null;
    _pendingListId = null;
    final path = (m['path'] ?? '').toString();
    final rawParent = m['parent'];
    final parent = rawParent?.toString();
    final out = <FsEntry>[];
    final raw = m['entries'];
    if (raw is List) {
      for (final e in raw) {
        if (e is! Map) continue;
        final name = (e['name'] ?? '').toString();
        if (name.isEmpty || name == '.' || name == '..' || name.contains('/')) continue;
        final isDir = e['dir'] == true;
        // 请求路径：优先 host 给的 entry.path（整机模式可能给 "C:"），
        // 否则盘符条目名（"C:" / "本地磁盘 (C:)" → "C:"），否则用 currentPath/name 拼接（旧 host 兼容）。
        final rawEntryPath = e['path'];
        final provided = rawEntryPath is String ? rawEntryPath.trim() : '';
        String epath;
        if (provided.isNotEmpty) {
          epath = provided;
        } else if (isDir) {
          epath = fsDriveOfName(name) ?? fsJoinPath(path, name);
        } else {
          epath = fsJoinPath(path, name);
        }
        final rawTotal = e['total'];
        final rawFree = e['free'];
        final total = rawTotal is num ? rawTotal.toInt() : (rawTotal is String ? int.tryParse(rawTotal) : null);
        final free = rawFree is num ? rawFree.toInt() : (rawFree is String ? int.tryParse(rawFree) : null);
        out.add(FsEntry(
          name: name,
          dir: isDir,
          size: _intOf(e['size']),
          mtime: _intOf(e['mtime']),
          path: epath,
          total: total != null && total > 0 ? total : null,
          free: free != null && free >= 0 ? free : null,
        ));
      }
    }
    // 目录在前，其次按名称（忽略大小写）排序。
    out.sort((a, b) {
      if (a.dir != b.dir) return a.dir ? -1 : 1;
      final c = a.name.toLowerCase().compareTo(b.name.toLowerCase());
      return c != 0 ? c : a.name.compareTo(b.name);
    });
    currentPath = path;
    currentParent = parent;
    entries = out;
    loadingList = false;
    listError = null;
    notifyListeners();
  }

  // ------------------------------------------------------------------ 下载实现

  Future<void> _handleDownloadBegin(Map<String, dynamic> m) async {
    final id = _intOf(m['id']);
    // 媒体在线播放（本地回环 HTTP）：多路 fs_dl 流优先路由（begin 带可选的 offset = 主机实际起始偏移）
    final streamL = _fsStreams[id];
    if (streamL != null) {
      final ssize = _intOf(m['size'], -1);
      final offRaw = m['offset'];
      final int? soff = offRaw is num ? offRaw.toInt() : (offRaw is String ? int.tryParse(offRaw) : null);
      streamL.onBegin(id, ssize, soff);
      return;
    }
    // 在线预览（图片/文本）：fs_dl_begin（收进内存，不写文件）
    if (_previewId == id && preview != null && preview!.loading && !_previewStarted) {
      final p = preview!;
      final psize = _intOf(m['size'], -1);
      if (psize < 0 || psize > kFsPreviewMaxBytes) {
        _failPreview(id, '文件较大，请下载后查看');
        return;
      }
      _previewStarted = true;
      _transferTimer?.cancel();
      _transferTimer = null;
      p.total = psize;
      notifyListeners();
      return;
    }
    final tr = transfer;
    if (tr == null || tr.id != id || tr.kind != FsTransferKind.download || _dlStarted) return;
    final size = _intOf(m['size'], -1);
    final rawName = m['name']?.toString();
    if (size < 0 || size > kFsMaxFile) {
      _failTransfer(id, '文件大小无效或超过 4GB');
      return;
    }
    _dlStarted = true;
    _transferTimer?.cancel();
    _transferTimer = null;
    try {
      final custom = _dlCustomTarget;
      if (custom != null && custom.isNotEmpty) {
        // 1.5.14：播放缓存自定义目标 —— 写入 <target>.part，完整后 rename 到 target（原子）；不占用 shared/ 名字
        final target = File(custom);
        final dir = target.parent;
        if (!await dir.exists()) await dir.create(recursive: true);
        final part = File('${target.path}.part');
        if (await part.exists()) await part.delete();
        _dlRaf = await part.open(mode: FileMode.writeOnly);
        _dlPart = part;
        _dlTarget = target;
        _dlExpected = size;
        _dlReceived = 0;
        _dlLastNotifyMs = DateTime.now().millisecondsSinceEpoch;
        final lastName = target.uri.pathSegments.isNotEmpty ? target.uri.pathSegments.last : fsSafeName(rawName, 'media.bin');
        _dlBaseName = lastName;
        tr.name = lastName;
        tr.total = size;
        tr.done = 0;
        notifyListeners();
      } else {
        final dir = await ensureDownloadDir();
        final base = fsSafeName(rawName, 'download.bin');
        _dlBaseName = base;
        final targetName = _reserveTargetName(dir, base);
        final target = File('${dir.path}/$targetName');
        final part = File('${dir.path}/$targetName.$id.part');
        if (await part.exists()) await part.delete();
        _dlRaf = await part.open(mode: FileMode.writeOnly);
        _dlPart = part;
        _dlTarget = target;
        _dlExpected = size;
        _dlReceived = 0;
        _dlLastNotifyMs = DateTime.now().millisecondsSinceEpoch;
        tr.name = targetName;
        tr.total = size;
        tr.done = 0;
        notifyListeners();
      }
    } catch (e) {
      _failTransfer(id, '无法创建下载临时文件：$e');
    }
  }

  String _reserveTargetName(Directory dir, String base) {
    for (var i = 0; i < 10000; i++) {
      final cand = fsNumbered(base, i);
      final key = cand.toLowerCase();
      if (_reservedNames.contains(key)) continue;
      if (File('${dir.path}/$cand').existsSync()) continue;
      _reservedNames.add(key);
      _dlReservedKey = key;
      return cand;
    }
    final cand = fsNumbered(base, DateTime.now().millisecondsSinceEpoch & 0x7FFFFFFF);
    _reservedNames.add(cand.toLowerCase());
    _dlReservedKey = cand.toLowerCase();
    return cand;
  }

  void _releaseReserved() {
    final k = _dlReservedKey;
    if (k != null) _reservedNames.remove(k);
    _dlReservedKey = null;
  }

  void _dlCleanup() {
    final raf = _dlRaf;
    final part = _dlPart;
    _dlRaf = null;
    _dlPart = null;
    _dlTarget = null;
    _dlStarted = false;
    _dlReceived = 0;
    _dlExpected = 0;
    _releaseReserved();
    if (raf != null || part != null) {
      unawaited(() async {
        try {
          await raf?.close();
        } catch (_) {}
        try {
          if (part != null && await part.exists()) await part.delete();
        } catch (_) {}
      }());
    }
  }

  void _failTransfer(int id, String msg) {
    final tr = transfer;
    if (tr != null && tr.id != id) return;
    _transferTimer?.cancel();
    _transferTimer = null;
    _dlCleanup();
    _ulCanceled = true;
    transfer = null;
    lastError = msg;
    lastNotice = null;
    notifyListeners();
  }

  Future<void> _handleBinary(Uint8List data) async {
    if (data.length < kFsHeaderSize) return;
    if (fsTagOf(data) != kFsTagDl) return; // 上传方向（FSUL）由主机处理，这里只收下载块
    final id = fsIdOf(data);
    final len = data.length - kFsHeaderSize;
    // 媒体在线播放流：把 payload 交给对应 HTTP Range 读取器（分块拷贝，避免消息缓冲复用）
    final streamL = _fsStreams[id];
    if (streamL != null) {
      if (len > kFsMaxChunk) {
        _fsStreams.remove(id);
        streamL.onError(id, '下载数据帧过大');
        return;
      }
      if (len > 0) {
        final payload = Uint8List.fromList(data.sublist(kFsHeaderSize));
        // 1.5.16：播放流读到的字节按连续前缀写入 media_cache/.part（不额外全量下载；不影响播放缓冲）
        if (_legacyPartWrite) _appendPlayCache(id, payload); // 1.5.47：停用流式 .part 双写
        streamL.onData(id, payload);
      }
      return;
    }
    if (len > kFsMaxChunk) {
      _failTransfer(id, '下载数据帧过大');
      return;
    }
    if (_previewId == id && preview != null) {
      await _handlePreviewChunk(id, data, len);
      return;
    }
    final tr = transfer;
    final raf = _dlRaf;
    if (tr == null || tr.id != id || tr.kind != FsTransferKind.download || raf == null) return;
    if (len == 0) return;
    if (_dlReceived + len > _dlExpected) {
      _failTransfer(id, '下载数据超出声明大小');
      return;
    }
    try {
      await raf.writeFrom(data, kFsHeaderSize, data.length);
    } catch (e) {
      _failTransfer(id, '写入下载文件失败：$e');
      return;
    }
    _dlReceived += len;
    tr.done = _dlReceived;
    final now = DateTime.now().millisecondsSinceEpoch;
    if (now - _dlLastNotifyMs >= 100 || _dlReceived == _dlExpected) {
      _dlLastNotifyMs = now;
      notifyListeners();
    }
  }

  Future<void> _handleDownloadEnd(Map<String, dynamic> m) async {
    final id = _intOf(m['id']);
    final ok = m['ok'] == true;
    final streamEnd = _fsStreams.remove(id);
    if (streamEnd != null) {
      _fsStreamOffsets.remove(id);
      streamEnd.onEnd(id);
      return;
    }
    if (_previewId == id && preview != null) {
      await _handlePreviewEnd(id, ok);
      return;
    }
    final tr = transfer;
    if (tr == null || tr.id != id || tr.kind != FsTransferKind.download) return;
    final raf = _dlRaf;
    _dlRaf = null;
    try {
      await raf?.flush();
      await raf?.close();
    } catch (_) {}
    if (!_dlStarted) {
      _failTransfer(id, '下载未开始');
      return;
    }
    if (!ok) {
      _failTransfer(id, '下载失败');
      return;
    }
    if (_dlReceived != _dlExpected) {
      _failTransfer(id, '下载不完整：期望 $_dlExpected 字节，收到 $_dlReceived 字节');
      return;
    }
    var part = _dlPart;
    var target = _dlTarget;
    if (part == null || target == null) {
      _failTransfer(id, '保存下载文件失败');
      return;
    }
    try {
      final custom = _dlCustomTarget;
      if (custom != null && custom.isNotEmpty) {
        // 1.5.14：播放缓存 —— 旧的不完整/过期目标先删，再 .part rename 到正式缓存文件（原子替换）
        if (await target.exists()) {
          try {
            await target.delete();
          } catch (_) {}
        }
        final moved = await part.rename(target.path);
        _dlPart = null;
        _dlTarget = null;
        _dlCustomTarget = null;
        _dlStarted = false;
        tr.done = _dlReceived;
        tr.total = _dlExpected;
        lastDownloadedPath = moved.path;
        lastDownloadedName = tr.name;
        lastNotice = '播放缓存完成：${tr.name}';
        lastError = null;
        transfer = null;
        _transferTimer?.cancel();
        _transferTimer = null;
        notifyListeners();
        return;
      }
      // 完成后若目标名已被占用（例如期间出现了同名文件），重新取不重名名称再改名。
      if (await target.exists()) {
        _releaseReserved();
        final fresh = _reserveTargetName(target.parent, _dlBaseName);
        target = File('${target.parent.path}/$fresh');
        tr.name = fresh;
      }
      final moved = await part.rename(target.path);
      _dlPart = null;
      _dlTarget = null;
      _releaseReserved();
      _dlStarted = false;
      tr.done = _dlReceived;
      tr.total = _dlExpected;
      lastDownloadedPath = moved.path;
      lastDownloadedName = tr.name;
      lastNotice = '下载完成：${tr.name}';
      lastError = null;
      transfer = null;
      _transferTimer?.cancel();
      _transferTimer = null;
      notifyListeners();
    } catch (e) {
      _failTransfer(id, '保存下载文件失败：$e');
    }
  }

  // ------------------------------------------------------------------ 上传实现

  void _handleUploadReady(Map<String, dynamic> m) {
    final id = _intOf(m['id']);
    final tr = transfer;
    if (tr == null || tr.id != id || tr.kind != FsTransferKind.upload || _ulSending || _ulCanceled) return;
    _ulSending = true;
    _transferTimer?.cancel();
    _transferTimer = null;
    unawaited(_runUpload(tr));
  }

  Future<void> _runUpload(FsTransfer tr) async {
    final path = _ulFilePath;
    if (path == null) {
      _failTransfer(tr.id, '上传失败：找不到本地文件');
      return;
    }
    RandomAccessFile? raf;
    try {
      raf = await File(path).open();
      final buf = Uint8List(kFsMaxChunk);
      final size = tr.total;
      var pos = 0;
      while (pos < size) {
        if (_ulCanceled || transfer?.id != tr.id) return;
        while (outbound.bufferedAmount > kFsMaxBuffered) {
          if (_ulCanceled || transfer?.id != tr.id) return;
          await Future<void>.delayed(bufferPoll);
        }
        final want = (size - pos) < kFsMaxChunk ? (size - pos) : kFsMaxChunk;
        final n = await raf.readInto(buf, 0, want);
        if (n <= 0) break;
        if (_ulCanceled || transfer?.id != tr.id) return;
        final frame = fsFrame(kFsTagUl, tr.id, buf, 0, n);
        final ok = await _sendBinary(frame);
        if (!ok) {
          _failTransfer(tr.id, outbound.isConnected ? '发送失败' : '未连接');
          return;
        }
        pos += n;
        tr.done = pos;
        final now = DateTime.now().millisecondsSinceEpoch;
        if (now - _ulLastNotifyMs >= 100 || pos == size) {
          _ulLastNotifyMs = now;
          notifyListeners();
        }
      }
      try {
        await raf.close();
      } catch (_) {}
      raf = null;
      if (_ulCanceled || transfer?.id != tr.id) return;
      if (pos != size) {
        _failTransfer(tr.id, '文件在发送过程中发生变化');
        return;
      }
      final ok = await _sendText({'t': 'fs_ul_end', 'id': tr.id});
      if (!ok) {
        _failTransfer(tr.id, outbound.isConnected ? '发送失败' : '未连接');
        return;
      }
      // 等待 fs_ul_done（无响应时提示）
      _transferTimer?.cancel();
      _transferTimer = Timer(_transferReplyTimeout, () {
        if (transfer?.id == tr.id) _failTransfer(tr.id, '被控端未响应');
      });
    } catch (e) {
      try {
        await raf?.close();
      } catch (_) {}
      if (transfer?.id == tr.id) {
        unawaited(_sendText({'t': 'fs_ul_cancel', 'id': tr.id}));
        _failTransfer(tr.id, '上传失败：$e');
      }
    }
  }

  void _handleUploadDone(Map<String, dynamic> m) {
    final id = _intOf(m['id']);
    final ok = m['ok'] == true;
    final bytes = _intOf(m['bytes']);
    final tr = transfer;
    if (tr == null || tr.id != id || tr.kind != FsTransferKind.upload) return;
    transfer = null;
    _transferTimer?.cancel();
    _transferTimer = null;
    _ulSending = false;
    if (ok) {
      lastError = null;
      lastNotice = '上传完成：${tr.name}（${fsBytesText(bytes > 0 ? bytes : tr.total)}）';
    } else {
      lastError = '上传失败';
      lastNotice = null;
    }
    notifyListeners();
  }

  // ------------------------------------------------------------------ 在线预览（图片/文本，内存，不落盘）

  /// 开始在线预览（图片/文本）：用 fs_dl 协议把文件收进内存（不写下载目录、不留副本）。
  /// 返回 false 表示未开始（传输中 / 未连接 / 超过 20MB 等，原因写入 lastError）。
  /// 视频/音频请用 [startMediaStream]（本地回环 HTTP 边下边播 + Range 拖动）。
  bool startPreview({required String name, required String path, required FsPreviewKind kind, required int size}) {
    if (kind == FsPreviewKind.media) {
      lastError = '媒体请使用在线播放（startMediaStream）';
      notifyListeners();
      return false;
    }
    if (transfer != null) {
      lastError = '正在传输中，请稍候或先取消';
      notifyListeners();
      return false;
    }
    if (!outbound.isConnected) {
      lastError = '未连接';
      notifyListeners();
      return false;
    }
    if (preview != null && preview!.loading) return false;
    if (size > kFsPreviewMaxBytes) {
      lastError = '文件较大，请下载后查看';
      notifyListeners();
      return false;
    }
    final id = _nextId++;
    _previewId = id;
    _previewBuf = BytesBuilder(copy: false);
    _previewStarted = false;
    _previewLastNotifyMs = 0;
    lastError = null;
    preview = FsPreview(id: id, kind: kind, name: name, total: size)..path = path;
    _transferTimer?.cancel();
    _transferTimer = Timer(_transferReplyTimeout, () {
      if (_previewId == id && preview != null && preview!.loading && !_previewStarted) {
        _failPreview(id, '被控端未响应');
      }
    });
    notifyListeners();
    unawaited(() async {
      final ok = await _sendText({'t': 'fs_dl', 'id': id, 'path': path});
      if (!ok) _failPreview(id, outbound.isConnected ? '发送失败' : '未连接');
    }());
    return true;
  }

  Future<void> _handlePreviewChunk(int id, Uint8List data, int len) async {
    final p = preview;
    final buf = _previewBuf;
    if (p == null || p.id != id || !p.loading || buf == null || len <= 0) return;
    final already = p.done;
    if (p.kind == FsPreviewKind.text) {
      final room = kFsPreviewMaxTextBytes - already;
      if (room > 0) {
        final keep = len < room ? len : room;
        buf.add(Uint8List.sublistView(data, kFsHeaderSize, kFsHeaderSize + keep));
      }
      p.done = already + len;
      if (p.done >= kFsPreviewMaxTextBytes) {
        // 文本只预览前 256KB：达到上限即取消后续传输并完成预览（truncated=true）
        p.truncated = true;
        p.done = kFsPreviewMaxTextBytes;
        unawaited(_sendText({'t': 'fs_dl_cancel', 'id': id}));
        _completePreview(id);
        return;
      }
    } else {
      if (p.total > 0 && already + len > p.total) {
        _failPreview(id, '预览数据超出声明大小');
        return;
      }
      buf.add(Uint8List.sublistView(data, kFsHeaderSize, kFsHeaderSize + len));
      p.done = already + len;
    }
    final now = DateTime.now().millisecondsSinceEpoch;
    if (now - _previewLastNotifyMs >= 100) {
      _previewLastNotifyMs = now;
      notifyListeners();
    }
  }

  Future<void> _handlePreviewEnd(int id, bool ok) async {
    final p = preview;
    if (p == null || p.id != id || !p.loading) return;
    if (!ok) {
      _failPreview(id, '预览失败');
      return;
    }
    if (p.kind == FsPreviewKind.image && p.total > 0 && p.done != p.total) {
      _failPreview(id, '预览不完整：期望 ${p.total} 字节，收到 ${p.done} 字节');
      return;
    }
    _completePreview(id);
  }

  void _completePreview(int id) {
    final p = preview;
    if (p == null || p.id != id) return;
    _transferTimer?.cancel();
    _transferTimer = null;
    final bytes = _previewBuf?.takeBytes() ?? Uint8List(0);
    _previewBuf = null;
    _previewId = null;
    _previewStarted = false;
    p.bytes = bytes;
    p.loading = false;
    notifyListeners();
  }

  void _failPreview(int id, String msg) {
    final p = preview;
    if (p == null || p.id != id) return;
    _transferTimer?.cancel();
    _transferTimer = null;
    unawaited(_sendText({'t': 'fs_dl_cancel', 'id': id}));
    _previewBuf = null;
    _previewId = null;
    _previewStarted = false;
    p.bytes = null;
    p.loading = false;
    p.error = msg;
    notifyListeners();
  }

  /// 取消/关闭预览：仍在加载（图片/文本）则通知对端取消（fs_dl_cancel）并释放内存；
  /// 媒体在线播放则关闭本地回环服务（取消所有 fs_dl 流）。预览页监听 preview==null 自动退出。
  void closePreview() {
    final p = preview;
    if (p == null) return;
    final id = p.id;
    final loading = p.loading;
    _transferTimer?.cancel();
    _transferTimer = null;
    if (p.kind == FsPreviewKind.media) {
      unawaited(_closeMediaServer());
    }
    _previewBuf = null;
    _previewId = null;
    _previewStarted = false;
    preview = null;
    if (loading) unawaited(_sendText({'t': 'fs_dl_cancel', 'id': id}));
    if (!_disposed) notifyListeners();
  }

  // ------------------------------------------------------------------ 在线播放（本地回环 HTTP，边下边播）

  /// 当前媒体流已缓冲字节数（各并发 HTTP Range 流合计）。
  int get streamBufferedBytes => _mediaServer?.bufferedBytes ?? 0;

  /// 媒体流服务状态文本（如 HTTP 206 · bytes 0-.../...；失败时含 HTTP 状态或异常）。
  String get streamStatusText => _mediaServer?.statusText ?? '';

  /// 本地回环媒体流服务是否在运行。
  bool get mediaStreaming => _mediaServer?.running ?? false;

  void _onMediaServerActivity() {
    if (_disposed) return;
    final now = DateTime.now().millisecondsSinceEpoch;
    if (now - _mediaNotifyMs >= 200) {
      _mediaNotifyMs = now;
      notifyListeners();
    }
  }

  int get playCacheLen => _playCacheLen;
  int get playCacheSize => _playCacheSize;
  String? get playCachePartPath => _playCachePart;

  /// 1.5.16：为本次流式播放配置落盘缓存（边播边缓存：FsMediaHttpServer 读到的字节按连续前缀写入 .part）。
  /// 已有 .part → 以其实长为前缀（续播 0..cachedLen 直接本地读、不重下不覆盖）；达到 size → 原子 rename 最终文件。
  Future<void> setPlayCache({required String finalPath, required int remoteSize}) async {
    await _closePlayCacheWriter(keepState: false);
    _playCacheFinal = finalPath;
    _playCachePart = mediaCachePartPath(finalPath);
    _playCacheSize = remoteSize;
    _playCacheLen = 0;
    _playCacheFinalizing = false;
    try {
      final part = File(_playCachePart!);
      if (await part.exists()) {
        final len = await part.length();
        if (remoteSize > 0 && len > remoteSize) {
          await part.delete();
        } else {
          _playCacheLen = len;
        }
      }
      if (remoteSize > 0 && _playCacheLen == remoteSize) {
        await _finalizePlayCache(); // 上次刚好写满没改名 → 直接完成
      }
    } catch (_) {}
  }

  Future<void> _closePlayCacheWriter({bool keepState = true}) async {
    final raf = _playCacheRaf;
    _playCacheRaf = null;
    try {
      await raf?.close();
    } catch (_) {}
    try {
      await _playCacheChain;
    } catch (_) {}
    if (!keepState) {
      _playCacheFinal = null;
      _playCachePart = null;
      _playCacheSize = 0;
      _playCacheLen = 0;
      _playCacheFinalizing = false;
    }
  }

  /// 退出播放器/切视频/关闭媒体服务：停缓存写入、保留 .part 供下次续播（不删、不做任何全量下载）。
  /// 1.5.39：停止预加载（取消后台 fs_dl 流；保留已写入 .part 的前缀）。
  void _stopPreload() {
    _preloadTarget = 0;
    _preloadSeekResumeTimer?.cancel();
    _preloadSeekResumeTimer = null;
    _preloadRateBps = 0;
    _preloadWinStartMs = 0;
    _preloadWinBytes = 0;
    _preloadResumeTimer?.cancel();
    _preloadResumeTimer = null;
    _preloadPath = null;
    final id = _preloadStreamId;
    _preloadStreamId = 0;
    if (id != 0) {
      try {
        fsStreamCancel(id);
      } catch (_) {}
    }
  }

  bool _preloadLenReached() => _preloadTarget > 0 && _playCacheLen >= _preloadTarget;

  /// 1.5.39：有界前向预加载（顺序前缀，经 _handleBinary→_appendPlayCache 写入 .part；不覆盖/不重复写）。
  void startPlayPreload(int targetBytes, {int rateBps = 0}) {
    _stopPreload();
    _preloadRateBps = rateBps > 0 ? rateBps : 0;
    if (_playCacheFinal == null || _playCachePart == null || _playCacheSize <= 0 || targetBytes <= 0) return;
    _preloadPath = _playCacheFinal;
    var target = targetBytes;
    if (target > _playCacheSize) target = _playCacheSize;
    if (target <= _playCacheLen) return;
    _preloadTarget = target;
    _pumpPreload();
  }

  /// 1.5.45：seek 优先 —— 新 Range 需求（未缓存 seek / seek 越过前缀）时立刻暂停顺序预加载，让 seek 读取独占带宽；2.5s 无新 seek 后恢复预加载（仍受自适应/限速/暂停条件约束）。
  void noteSeekDemand(int offset) {
    if (_preloadTarget <= 0) return;
    _preloadSeekResumeTimer?.cancel();
    pausePlayPreload();
    _preloadSeekResumeTimer = Timer(const Duration(milliseconds: 2500), () {
      _preloadSeekResumeTimer = null;
      if (_preloadTarget > 0 && _playCacheLen < _preloadTarget) resumePlayPreload();
    });
  }

  /// 1.5.40：暂停/恢复/停止预加载（暂停 = 取消预加载流，保留目标；恢复 = 从当前前缀末尾继续）。
  bool _preloadPaused = false;

  void pausePlayPreload() {
    if (_preloadTarget <= 0) return;
    _preloadPaused = true;
    final id = _preloadStreamId;
    _preloadStreamId = 0;
    if (id != 0) {
      try {
        fsStreamCancel(id);
      } catch (_) {}
    }
  }

  void resumePlayPreload() {
    if (_preloadTarget <= 0) return;
    _preloadPaused = false;
    if (_playCacheLen < _preloadTarget) _pumpPreload();
  }

  void stopPlayPreload() {
    _preloadPaused = false;
    _stopPreload();
  }

  void _pumpPreload() {
    if (_preloadPaused) return;
    if (_preloadTarget <= 0 || _playCacheLen >= _preloadTarget) return;
    if (_preloadPath == null || _preloadStreamId != 0) return;
    final id = fsStreamRequest(
      path: _preloadPath!,
      offset: _playCacheLen,
      callbacks: FsStreamCallbacks(
        onBegin: (sid, size, hostOffset) {},
        onData: (sid, data) {},
        onEnd: (sid) {
          if (_preloadStreamId == sid) _preloadStreamId = 0;
          if (_preloadTarget > 0 && _playCacheLen < _preloadTarget) _pumpPreload();
        },
        onError: (sid, msg) {
          if (_preloadStreamId == sid) _preloadStreamId = 0;
        },
      ),
    );
    _preloadStreamId = id;
  }

  Future<void> clearPlayCache() async {
    _stopPreload();
    await _closePlayCacheWriter(keepState: false);
  }

  Future<void> _finalizePlayCache() async {
    final partP = _playCachePart;
    final finalP = _playCacheFinal;
    if (partP == null || finalP == null || _playCacheFinalizing) return;
    _playCacheFinalizing = true;
    try {
      final raf = _playCacheRaf;
      _playCacheRaf = null;
      try {
        await raf?.close();
      } catch (_) {}
      final part = File(partP);
      final finalF = File(finalP);
      if (await part.exists()) {
        if (await finalF.exists()) {
          try {
            await finalF.delete();
          } catch (_) {}
        }
        await part.rename(finalP);
        _playCacheLen = _playCacheSize;
      }
    } catch (_) {
    } finally {
      _playCacheFinalizing = false;
    }
  }

  /// 流式数据到达：按该路 fs_dl 的绝对偏移，只有正好接在 .part 已缓存前缀末尾的数据才追加（缺口/重复不写，保持连续前缀）。
  void _appendPlayCache(int id, Uint8List payload) {
    final partP = _playCachePart;
    if (partP == null || _playCacheSize <= 0 || _playCacheFinalizing) return;
    final abs = _fsStreamOffsets[id];
    if (abs == null) return;
    _fsStreamOffsets[id] = abs + payload.length;
    if (payload.isEmpty) return;
    var data = payload;
    var start = abs;
    if (start < _playCacheLen) {
      final skip = _playCacheLen - start;
      if (skip >= data.length) return;
      data = Uint8List.sublistView(data, skip);
      start = _playCacheLen;
    }
    if (!mediaCacheShouldAppend(incomingAbs: start, cachedLen: _playCacheLen)) return;
    final newLen = mediaCacheClampAppend(cachedLen: _playCacheLen, dataLen: data.length, remoteSize: _playCacheSize);
    final take = newLen - _playCacheLen;
    if (take <= 0) return;
    final chunk = take == data.length ? data : Uint8List.sublistView(data, 0, take);
    _playCacheLen = newLen;
    // 1.5.41：预加载限速 —— 仅统计预加载流（id == _preloadStreamId）自身字节；1s 窗口超过 rate/8 字节 → 暂停到窗口结束
    try {
      if (id == _preloadStreamId && _preloadRateBps > 0) {
        final nowMs = DateTime.now().millisecondsSinceEpoch;
        if (_preloadWinStartMs == 0 || nowMs - _preloadWinStartMs >= 1000) {
          _preloadWinStartMs = nowMs;
          _preloadWinBytes = 0;
        }
        _preloadWinBytes += chunk.length;
        final budget = _preloadRateBps ~/ 8;
        if (_preloadWinBytes >= budget && _preloadStreamId != 0) {
          final sid = _preloadStreamId;
          _preloadStreamId = 0;
          try {
            fsStreamCancel(sid);
          } catch (_) {}
          final waitMs = (1000 - (nowMs - _preloadWinStartMs)).clamp(50, 1000);
          _preloadResumeTimer?.cancel();
          _preloadResumeTimer = Timer(Duration(milliseconds: waitMs), () {
            _preloadResumeTimer = null;
            if (!_preloadPaused && _preloadTarget > 0 && _playCacheLen < _preloadTarget) _pumpPreload();
          });
        }
      }
    } catch (_) {}
    if (_preloadTarget > 0 && _preloadLenReached()) {
      _stopPreload();
    }
    final needFinal = _playCacheLen >= _playCacheSize;
    _playCacheChain = _playCacheChain.then((_) async {
      try {
        var raf = _playCacheRaf;
        if (raf == null) {
          final f = File(partP);
          if (!await f.parent.exists()) await f.parent.create(recursive: true);
          raf = await f.open(mode: FileMode.append);
          _playCacheRaf = raf;
        }
        await raf.writeFrom(chunk);
      } catch (_) {}
      if (needFinal && !_playCacheFinalizing) {
        await _finalizePlayCache();
      }
    });
  }

  Future<void> _closeMediaServer() async {
    final server = _mediaServer;
    _mediaServer = null;
    if (server != null) {
      try {
        await server.close();
      } catch (_) {}
    }
    // 1.5.16：媒体服务关闭（退出播放器/切视频/返回/断开）→ 立刻停缓存写入（保留 .part）
    await clearPlayCache();
  }

  /// 清理旧的媒体缓存文件（cacheDir/preview，1.4.7 及以前整份下载留下的文件；流式播放不再写这些文件）。
  /// 只在下次开始新的媒体预览 / App 退出 / 手动清理时调用（播放期间不删文件）。
  Future<int> _cleanupOldMediaCache() async {
    final dirFn = ensureMediaDir;
    if (dirFn == null) return 0;
    var removed = 0;
    try {
      final dir = await dirFn();
      if (!await dir.exists()) return 0;
      await for (final ent in dir.list()) {
        if (ent is File) {
          try {
            await ent.delete();
            removed++;
          } catch (_) {}
        }
      }
    } catch (_) {}
    return removed;
  }

  /// 手动清理播放缓存（「更多 → 清理播放缓存」）：清预览临时目录 + 1.5.14 持久化播放缓存 media_cache；
  /// 只有用户主动清理才删（任何退出/断开/启动都不会清 media_cache）。返回删除的文件数。
  Future<int> clearMediaCache() async {
    await clearPlayCache(); // 1.5.16：手动清理前先停缓存写入（清理会删 media_cache 最终文件与 .part）
    var n = await _cleanupOldMediaCache();
    try {
      // media_cache 与 shared/ 同级（$ext/media_cache）
      final dl = await ensureDownloadDir();
      final dir = Directory('${dl.parent.path}/$kMediaCacheDirName');
      if (await dl.parent.exists() && await dir.exists()) {
        await for (final ent in dir.list()) {
          if (ent is File) {
            try {
              await ent.delete();
              n++;
            } catch (_) {}
          }
        }
      }
    } catch (_) {}
    if (!_disposed) notifyListeners();
    return n;
  }

  /// 视频/音频在线播放：启动 App 内本地回环 HTTP 服务（边下边播 + 可拖动），返回给系统播放器/浏览器的 URL。
  /// 不下载整份文件、不落盘、不设整文件大小限制；每次 Range/跳转由 HTTP 层按起始偏移发 fs_dl（offset）。
  Future<String?> startMediaStream({required String name, required String path}) async {
    if (transfer != null) {
      lastError = '正在传输中，请稍候或先取消';
      notifyListeners();
      return null;
    }
    if (!outbound.isConnected) {
      lastError = '未连接';
      notifyListeners();
      return null;
    }
    lastError = null;
    await _closeMediaServer();
    await _cleanupOldMediaCache();
    final server = FsMediaHttpServer(this, onActivity: _onMediaServerActivity);
    try {
      final url = await server.serve(path: path, name: name);
      _mediaServer = server;
      preview = FsPreview(id: 0, kind: FsPreviewKind.media, name: name, total: 0)
        ..loading = false
        ..path = path
        ..streamUrl = url;
      notifyListeners();
      return url;
    } catch (e) {
      await server.close();
      lastError = '无法启动本地播放服务：$e';
      notifyListeners();
      return null;
    }
  }

  // ---- 底层多路 fs_dl 流（媒体在线播放用；每次请求独立 id，与 transfer/preview 状态互不影响） ----

  /// 发起一个从 [offset] 开始的 fs_dl 流请求（消息带 "offset"；旧主机不支持时由调用方按 begin.offset 回退）。
  int fsStreamRequest({required String path, required int offset, required FsStreamCallbacks callbacks}) {
    final id = _nextId++;
    _fsStreams[id] = callbacks;
    _fsStreamOffsets[id] = offset; // 1.5.16：该路流当前绝对偏移（供边播边缓存按连续前缀写 .part）
    unawaited(() async {
      final msg = <String, dynamic>{'t': 'fs_dl', 'id': id, 'path': path, 'offset': offset};
      final ok = await _sendText(msg);
      if (!ok) {
        final l = _fsStreams.remove(id);
        l?.onError(id, outbound.isConnected ? '发送失败' : '未连接');
      }
    }());
    return id;
  }

  /// 取消一个 fs_dl 流请求：发 fs_dl_cancel 并移除回调（之后到达的该 id 数据帧会被忽略）。
  void fsStreamCancel(int id) {
    if (_fsStreams.remove(id) == null) return;
    _fsStreamOffsets.remove(id);
    unawaited(_sendText({'t': 'fs_dl_cancel', 'id': id}));
  }

  @override
  void dispose() {
    _disposed = true;
    _ulCanceled = true;
    _cancelTimers();
    _dlCleanup();
    final streamIds = List<int>.from(_fsStreams.keys);
    _fsStreams.clear();
    _fsStreamOffsets.clear();
    unawaited(() async {
      for (final sid in streamIds) {
        try {
          await _sendText({'t': 'fs_dl_cancel', 'id': sid});
        } catch (_) {}
      }
    }());
    unawaited(_closeMediaServer());
    // App 退出：清理旧媒体缓存（1.4.7 及以前整份下载留下的文件）。
    unawaited(_cleanupOldMediaCache());
    _previewBuf = null;
    _previewId = null;
    _previewStarted = false;
    preview = null;
    super.dispose();
  }
}
