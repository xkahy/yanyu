// 媒体在线播放：本地回环 HTTP 流服务（边下边播 + Range 拖动）。
// 手机端只监听 127.0.0.1 随机端口，把被控端文件通过 fs_dl(offset) 边下边播给系统播放器/浏览器：
//   GET /v/<token>/<name>          → 200 全量（Accept-Ranges: bytes）
//   Range: bytes=start-            → 206 Partial Content（Content-Range / Content-Length）
//   Range: bytes=start-end         → 206
//   Range: bytes=-suffix           → 206（先探一次大小再定位）
//   HEAD / 无效 token / 越界范围    → 相应状态（200 头 / 404 / 416）
// 背压：缓冲超过 highWater 时取消当前 fs_dl；HTTP 消费到 lowWater 以下后用新的 offset 续传。
// 旧主机不支持 offset（begin 的 offset 缺失或为 0）时自动回退：从 0 收数据并丢弃前 offset 字节（慢但可用）。
import 'dart:async';
import 'dart:collection';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'file_share.dart';

/// 媒体扩展名 → MIME（视频 / 音频；与原生 openFile 的映射一致）。
String fsMediaMime(String name) {
  final dot = name.lastIndexOf('.');
  final ext = (dot >= 0 && dot < name.length - 1) ? name.substring(dot + 1).toLowerCase() : '';
  switch (ext) {
    case 'mp4':
      return 'video/mp4';
    case 'mkv':
      return 'video/x-matroska';
    case 'webm':
      return 'video/webm';
    case 'avi':
      return 'video/x-msvideo';
    case 'mov':
      return 'video/quicktime';
    case 'm4v':
      return 'video/x-m4v';
    case '3gp':
      return 'video/3gpp';
    case 'mp3':
      return 'audio/mpeg';
    case 'm4a':
      return 'audio/mp4';
    case 'wav':
      return 'audio/x-wav';
    case 'flac':
      return 'audio/flac';
    case 'aac':
      return 'audio/aac';
    case 'ogg':
      return 'audio/ogg';
    case 'opus':
      return 'audio/opus';
    case 'wma':
      return 'audio/x-ms-wma';
    default:
      return 'application/octet-stream';
  }
}

/// 一次 HTTP 请求的 Range 解析结果。
class _ByteRange {
  _ByteRange(this.start, this.end, this.suffix, {this.invalid = false});

  factory _ByteRange.invalid() => _ByteRange(null, null, null, invalid: true);

  final int? start;
  final int? end;
  final int? suffix;
  final bool invalid;
}

_ByteRange? _parseRange(String? header) {
  if (header == null) return null;
  final h = header.trim();
  if (!h.toLowerCase().startsWith('bytes=')) return _ByteRange.invalid();
  final spec = h.substring(6).split(',').first.trim(); // 多段只处理第一段
  final dash = spec.indexOf('-');
  if (dash < 0) return _ByteRange.invalid();
  final a = spec.substring(0, dash).trim();
  final b = spec.substring(dash + 1).trim();
  if (a.isEmpty) {
    final n = int.tryParse(b);
    if (n == null || n <= 0) return _ByteRange.invalid();
    return _ByteRange(null, null, n);
  }
  final s = int.tryParse(a);
  if (s == null || s < 0) return _ByteRange.invalid();
  if (b.isEmpty) return _ByteRange(s, null, null);
  final e = int.tryParse(b);
  if (e == null || e < s) return _ByteRange.invalid();
  return _ByteRange(s, e, null);
}

/// 一次 HTTP 请求对应的 fs_dl 读取器：管理 offset 请求、旧主机回退丢弃、缓冲队列与背压续传。
class _HttpRangeReader {
  _HttpRangeReader({
    required this.controller,
    required this.path,
    required this.name,
    required this.requestedStart,
    required this.highWater,
    required this.lowWater,
    required this.onActivity,
    this.localPrefixPath,
    this.localPrefixLen = 0,
  });

  final FsController controller;
  final String path;
  final String name;
  final int requestedStart;
  final int highWater;
  final int lowWater;
  final void Function() onActivity;

  /// 1.5.16：已缓存前缀（media_cache/.part 连续前缀，0..localPrefixLen-1 直接从本地读，不重下；之后从 localPrefixLen 起 fs_dl 续传）。
  final String? localPrefixPath;
  final int localPrefixLen;

  int total = 0;
  bool begun = false;
  bool ended = false;
  String? error;
  int httpStatus = 502;

  /// 需要发送的最后字节（含）；-1 = 未设置。setRange 设置。
  int _end = -1;

  int _activeId = 0;
  int _recvAbs = 0; // 主机下一条要处理的字节的绝对偏移（跳过/丢弃的也算在内）
  int _skip = 0; // 旧主机回退：还要丢弃的字节数
  int _nextDeliver = 0; // 下一个交给 HTTP 的绝对偏移
  int bufferedBytes = 0;
  final ListQueue<Uint8List> _chunks = ListQueue<Uint8List>();
  bool _disposed = false;

  bool get done => _disposed;

  void _fail(String msg, int status) {
    if (error != null) return;
    error = msg;
    httpStatus = status;
  }

  void _cancelActive() {
    final id = _activeId;
    _activeId = 0;
    if (id != 0) controller.fsStreamCancel(id);
  }

  Future<void> open() async {
    // 1.5.45：seek 到未缓存区（新 Range 起点 ≥ 已缓存前缀）→ 立刻暂停顺序预加载，给 seek 读取让路
    try {
      if (localPrefixPath != null && requestedStart >= localPrefixLen) controller.noteSeekDemand(requestedStart);
    } catch (_) {}
    // 1.5.16：请求起点落在已缓存前缀内 → 先不向主机要数据（前缀由 pumpTo 从本地 .part 直接发）；
    // total 用缓存配置的远端大小；之后网络段从 localPrefixLen 续传（不重下、不覆盖前缀）。
    if (localPrefixPath != null && localPrefixLen > 0 && requestedStart < localPrefixLen && controller.playCacheSize > 0) {
      total = controller.playCacheSize;
      begun = true;
      _recvAbs = localPrefixLen;
      onActivity();
      return;
    }
    _request(requestedStart);
    final deadline = DateTime.now().add(const Duration(seconds: 10));
    while (!begun && error == null && !_disposed) {
      if (DateTime.now().isAfter(deadline)) {
        _fail('被控端未响应（fs_dl_begin 超时）', 504);
        break;
      }
      await Future<void>.delayed(const Duration(milliseconds: 4));
    }
    if (error != null) _cancelActive();
  }

  void _request(int offset) {
    _recvAbs = offset;
    final id = controller.fsStreamRequest(
      path: path,
      offset: offset,
      callbacks: FsStreamCallbacks(
        onBegin: (sid, size, hostOffset) => _onBegin(sid, offset, size, hostOffset),
        onData: (sid, data) => _onData(sid, data),
        onEnd: (sid) => _onEnd(sid),
        onError: (sid, msg) => _onError(sid, msg),
      ),
    );
    _activeId = id;
  }

  void _onBegin(int id, int reqOffset, int size, int? hostOffset) {
    if (id != _activeId || _disposed) return;
    if (size < 0) {
      _fail('被控端返回的文件大小无效（$size）', 502);
      return;
    }
    final ho = hostOffset ?? 0;
    if (ho > reqOffset) {
      _fail('被控端返回的起始偏移不匹配（$ho > $reqOffset）', 502);
      return;
    }
    // 主机支持 offset：begin.offset == reqOffset；旧主机（缺 offset 或为 0）→ 从 0 收、丢弃前 reqOffset 字节
    _skip = reqOffset - ho;
    _recvAbs = ho;
    if (!begun) {
      total = size;
      begun = true;
    }
    onActivity();
  }

  void _onData(int id, Uint8List data) {
    if (id != _activeId || _disposed || ended) return;
    var off = 0;
    var len = data.length;
    if (_skip > 0) {
      final d = min(_skip, len);
      _skip -= d;
      off += d;
      len -= d;
      _recvAbs += d;
    }
    if (len <= 0) return;
    if (_end >= 0) {
      final need = _end - _recvAbs + 1;
      if (need <= 0) {
        ended = true;
        _cancelActive();
        return;
      }
      if (len > need) len = need;
    }
    if (total > 0 && _recvAbs + len > total) len = total - _recvAbs; // 防御：主机多发
    if (len <= 0) {
      ended = true;
      _cancelActive();
      return;
    }
    _chunks.add(Uint8List.fromList(data.sublist(off, off + len)));
    bufferedBytes += len;
    _recvAbs += len;
    if (_end >= 0 && _recvAbs > _end) {
      // 已收满本 HTTP 请求需要的区间：取消主机剩余的发送
      ended = true;
      _cancelActive();
    } else if (_activeId != 0 && bufferedBytes >= highWater) {
      // 背压：缓冲到高水位 → 取消当前 fs_dl，等 HTTP 消费到低水位后用新 offset 续传
      _cancelActive();
    }
    onActivity();
  }

  void _onEnd(int id) {
    if (id != _activeId || _disposed) return;
    _activeId = 0;
    ended = true;
    if (begun && total > 0 && _recvAbs < total && (_end < 0 || _end >= total - 1)) {
      // 主机提前结束：数据不完整（已收到的仍会发给播放器，随后连接被关闭、状态含错误文本）
      _fail('媒体数据流不完整（收到 $_recvAbs / $total 字节）', 502);
    }
    onActivity();
  }

  void _onError(int id, String msg) {
    if (id != _activeId || _disposed) return;
    _activeId = 0;
    _fail(msg, msg.contains('不存在') ? 404 : 502);
    onActivity();
  }

  /// 设置本次 HTTP 请求要发送的区间（start 必须等于 requestedStart）。
  void setRange(int start, int end) {
    _nextDeliver = start;
    _end = end;
  }

  void _maybeResume() {
    if (_disposed || error != null || ended || _activeId != 0) return;
    final limit = _end >= 0 ? _end : (total > 0 ? total - 1 : -1);
    if (!begun || limit < 0) return;
    if (_recvAbs > limit) {
      ended = true;
      return;
    }
    // 缓冲已经覆盖剩余所需区间 → 不需要再拉
    if (_nextDeliver + bufferedBytes > limit) return;
    if (bufferedBytes > lowWater) return;
    _request(_recvAbs);
  }

  Uint8List _take(int n) {
    final out = Uint8List(n);
    var filled = 0;
    while (filled < n && _chunks.isNotEmpty) {
      final head = _chunks.first;
      final need = n - filled;
      if (head.length <= need) {
        out.setRange(filled, filled + head.length, head);
        filled += head.length;
        _chunks.removeFirst();
      } else {
        out.setRange(filled, filled + need, head, 0);
        _chunks.removeFirst();
        _chunks.addFirst(Uint8List.sublistView(head, need));
        filled += need;
      }
    }
    bufferedBytes -= filled;
    return filled == n ? out : Uint8List.sublistView(out, 0, filled);
  }

  /// 把需要的字节写到 HTTP 响应；写完/出错/客户端断开都终止并清理。
  Future<void> pumpTo(HttpResponse res) async {
    final targetEnd = _end;
    if (targetEnd < 0) return;
    // 1.5.16：先发本地缓存前缀（0..localPrefixLen-1）—— 直接从 .part 读，不重下、不覆盖已有缓存
    if (localPrefixPath != null && _nextDeliver < localPrefixLen && _nextDeliver <= targetEnd) {
      final pe = min(targetEnd, localPrefixLen - 1);
      RandomAccessFile? raf;
      try {
        raf = await File(localPrefixPath!).open();
        await raf.setPosition(_nextDeliver);
        final buf = Uint8List(256 * 1024);
        while (_nextDeliver <= pe && !_disposed) {
          final want = min(pe - _nextDeliver + 1, buf.length);
          final n = await raf.readInto(buf, 0, want);
          if (n <= 0) break;
          res.add(Uint8List.fromList(Uint8List.sublistView(buf, 0, n)));
          await res.flush();
          _nextDeliver += n;
          onActivity();
        }
      } catch (_) {
      } finally {
        try {
          await raf?.close();
        } catch (_) {}
      }
      if (_nextDeliver > targetEnd) {
        try {
          await res.close();
        } catch (_) {}
        dispose();
        return;
      }
      // 前缀发完 → 下面网络段 _maybeResume 从 _recvAbs（= localPrefixLen）发 fs_dl 续传／追加缓存
      // 1.5.45：前缀发完仍需网络数据（open-ended Range 的 seek）→ 暂停预加载让路
      try { controller.noteSeekDemand(localPrefixLen); } catch (_) {}
    }
    try {
      while (!_disposed) {
        if (error != null) throw StateError(error!);
        if (_nextDeliver > targetEnd) break;
        if (bufferedBytes == 0) {
          if (ended && _activeId == 0) break; // 主机流结束但仍缺数据：断开（播放器看到短读/错误）
          _maybeResume();
          await Future<void>.delayed(const Duration(milliseconds: 4));
          continue;
        }
        final remain = targetEnd - _nextDeliver + 1;
        final take = min(remain, bufferedBytes);
        final chunk = _take(take);
        if (chunk.isEmpty) continue;
        res.add(chunk);
        await res.flush();
        _nextDeliver += chunk.length;
        _maybeResume();
        onActivity();
      }
      await res.close();
    } catch (_) {
      // 客户端断开（拖动/切播放器）或流错误：关闭响应并取消当前 fs_dl（finally → dispose）
      try {
        await res.close();
      } catch (_) {}
    } finally {
      dispose();
    }
  }

  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _cancelActive();
    _chunks.clear();
    bufferedBytes = 0;
  }
}

/// 本地回环媒体流 HTTP 服务（127.0.0.1 随机端口；每个媒体预览一个实例，关闭时取消所有流并关服务）。
class FsMediaHttpServer {
  FsMediaHttpServer(
    this.controller, {
    this.highWater = 4 * 1024 * 1024, // 1.5.45：加大高水位减少 fs_dl 取消/续传往返次数
    this.lowWater = 1024 * 1024,
    this.onActivity,
  });

  final FsController controller;
  final int highWater;
  final int lowWater;
  final void Function()? onActivity;

  HttpServer? _server;
  String _token = '';
  String _path = '';
  String _name = '';
  final Set<_HttpRangeReader> _readers = {};
  int lastStatus = 0;
  String lastMessage = '';

  bool get running => _server != null;
  int get port => _server?.port ?? 0;
  String get statusText => lastMessage;
  int get lastHttpStatus => lastStatus;
  int get activeReaders => _readers.length;

  /// 所有并发 HTTP 流已缓冲字节合计（UI「已缓冲 xx MB」）。
  int get bufferedBytes {
    var n = 0;
    for (final r in _readers) {
      n += r.bufferedBytes;
    }
    return n;
  }

  /// 启动回环服务并暴露一个媒体文件；返回给系统播放器/浏览器的 localhost URL。
  Future<String> serve({required String path, required String name}) async {
    await close();
    _path = path;
    _name = name;
    final rnd = Random.secure();
    _token = List<int>.generate(16, (_) => rnd.nextInt(256)).map((b) => b.toRadixString(16).padLeft(2, '0')).join();
    lastStatus = 0;
    lastMessage = '';
    final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    _server = server;
    server.listen((req) {
      unawaited(_handle(req));
    });
    return 'http://127.0.0.1:${server.port}/v/$_token/${Uri.encodeComponent(name)}';
  }

  /// 关闭服务：取消所有活动的 fs_dl 流并关闭 HttpServer（关闭后 URL 失效）。
  Future<void> close() async {
    final server = _server;
    _server = null;
    for (final r in List<_HttpRangeReader>.from(_readers)) {
      r.dispose();
    }
    _readers.clear();
    if (server != null) {
      try {
        await server.close(force: true);
      } catch (_) {}
    }
  }

  _HttpRangeReader _newReader(int requestedStart) {
    final c = controller;
    return _HttpRangeReader(
      controller: controller,
      path: _path,
      name: _name,
      requestedStart: requestedStart,
      highWater: highWater,
      lowWater: lowWater,
      onActivity: () => onActivity?.call(),
      // 1.5.16：已缓存前缀（.part）与长度；0..len 本地读，之后 fs_dl 从 len 续传
      localPrefixPath: c.playCachePartPath,
      localPrefixLen: c.playCacheLen,
    );
  }

  Future<void> _handle(HttpRequest req) async {
    final res = req.response;
    final segs = req.uri.pathSegments;
    if (segs.length < 3 || segs[0] != 'v' || segs[1] != _token) {
      lastStatus = 404;
      lastMessage = 'HTTP 404 播放地址无效';
      onActivity?.call();
      res.statusCode = HttpStatus.notFound;
      res.write('not found');
      await res.close();
      return;
    }
    if (req.method != 'GET' && req.method != 'HEAD') {
      lastStatus = 405;
      lastMessage = 'HTTP 405 不支持的请求方法：${req.method}';
      onActivity?.call();
      res.statusCode = HttpStatus.methodNotAllowed;
      await res.close();
      return;
    }
    final range = _parseRange(req.headers.value(HttpHeaders.rangeHeader));
    if (range != null && range.invalid) {
      lastStatus = 416;
      lastMessage = 'HTTP 416 Range 无效';
      onActivity?.call();
      res.statusCode = HttpStatus.requestedRangeNotSatisfiable;
      res.write('range not satisfiable');
      await res.close();
      return;
    }
    if (range != null && range.suffix != null) {
      // bytes=-N：先探测文件大小（从 0 请求一次，拿到 begin 即取消），再以 total-N 定位
      final probe = _newReader(0);
      _readers.add(probe);
      await probe.open();
      if (probe.error != null) {
        final code = probe.httpStatus;
        lastStatus = code;
        lastMessage = 'HTTP $code ${probe.error}';
        onActivity?.call();
        try {
          res.statusCode = code;
          res.headers.contentType = ContentType.text;
          res.write(probe.error);
          await res.close();
        } catch (_) {}
        probe.dispose();
        _readers.remove(probe);
        return;
      }
      final total = probe.total;
      probe.dispose();
      _readers.remove(probe);
      final start = max(0, total - range.suffix!);
      final reader2 = _newReader(start);
      _readers.add(reader2);
      await _serve(res, req, reader2, _ByteRange(start, total - 1, null), true);
      return;
    }
    final reader = _newReader(range?.start ?? 0);
    _readers.add(reader);
    await _serve(res, req, reader, range, false);
  }

  Future<void> _serve(HttpResponse res, HttpRequest req, _HttpRangeReader reader, _ByteRange? range, bool suffixResolved) async {
    try {
      if (!reader.begun && reader.error == null) await reader.open();
      if (reader.error != null) {
        final code = reader.httpStatus;
        lastStatus = code;
        lastMessage = 'HTTP $code ${reader.error}';
        onActivity?.call();
        try {
          res.statusCode = code;
          res.headers.contentType = ContentType.text;
          res.write(reader.error);
          await res.close();
        } catch (_) {}
        return;
      }
      final total = reader.total;
      int start;
      int end;
      if (suffixResolved) {
        start = range?.start ?? 0;
        end = range?.end ?? (total - 1);
      } else if (range != null) {
        start = range.start ?? 0;
        end = range.end ?? (total - 1);
      } else {
        start = 0;
        end = total - 1;
      }
      if (total <= 0) {
        start = 0;
        end = -1;
      }
      if (range != null && (total <= 0 || start >= total || start < 0 || start > end)) {
        lastStatus = 416;
        lastMessage = 'HTTP 416 范围无效（start=$start, total=$total）';
        onActivity?.call();
        res.statusCode = HttpStatus.requestedRangeNotSatisfiable;
        res.headers.set(HttpHeaders.contentRangeHeader, 'bytes */$total');
        await res.close();
        return;
      }
      res.headers.set(HttpHeaders.acceptRangesHeader, 'bytes');
      res.headers.set(HttpHeaders.contentTypeHeader, fsMediaMime(_name));
      final length = total <= 0 ? 0 : (end - start + 1);
      if (range != null && total > 0) {
        res.statusCode = HttpStatus.partialContent;
        res.headers.set(HttpHeaders.contentRangeHeader, 'bytes $start-$end/$total');
      } else {
        res.statusCode = HttpStatus.ok;
      }
      res.headers.contentLength = length;
      lastStatus = res.statusCode;
      lastMessage = 'HTTP ${res.statusCode} · bytes $start-$end/$total';
      onActivity?.call();
      if (req.method == 'HEAD' || total <= 0) {
        await res.close();
        return;
      }
      reader.setRange(start, end);
      await reader.pumpTo(res);
    } catch (e) {
      if (lastStatus == 0) lastStatus = 500;
      lastMessage = '流式播放失败：$e';
      onActivity?.call();
      try {
        await res.close();
      } catch (_) {}
    } finally {
      _readers.remove(reader);
      reader.dispose();
    }
  }
}
