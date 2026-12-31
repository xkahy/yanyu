// 应用内更新：APK 下载、SHA-256 校验、平台通道调起系统安装器（FileProvider）。
import 'dart:async';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart';

import 'app_state.dart';

class UpdateException implements Exception {
  UpdateException(this.code, this.message);

  final String code;
  final String message;

  @override
  String toString() => message;
}

class _DigestSink implements Sink<Digest> {
  Digest? digest;

  @override
  void add(Digest data) {
    digest = data;
  }

  @override
  void close() {}
}

class Updater {
  Updater._();

  static const MethodChannel _channel = MethodChannel('com.yanyu.remote/updater');

  /// 1.5.2：写 Logcat（原生 Log.d，标签 YanYuRemote）——连接流程关键节点与未捕获异常（便于 adb logcat 定位回归）。
  /// 1.5.38：播放器缓冲统计 → 原生 PlayProgressBus（PlayActivity 缓冲层/进度条）。
  static const MethodChannel _playStatsChannel = MethodChannel('yanyu_play_stats');

  /// 1.5.40：读取播放器回传的时长/尺寸（onPrepared 后）。
  static Future<Map<String, dynamic>?> getPlayInfo() async {
    try {
      final r = await _playStatsChannel.invokeMethod<dynamic>('info');
      if (r is Map) return Map<String, dynamic>.from(r);
    } catch (_) {}
    return null;
  }

  /// 1.5.40：当前网络类型 wifi / cellular / other（other/未知 → 保守不预加载）。
  static Future<String> getPlayNetType() async {
    try {
      final r = await _playStatsChannel.invokeMethod<dynamic>('net');
      if (r is String) return r;
    } catch (_) {}
    return 'other';
  }

  static Future<void> pushPlayStats({
    required int bufferedBytes,
    required int totalBytes,
    required int speedBps,
    required int preloadBytes,
    required bool local,
    bool metaOnly = false,
  }) async {
    try {
      await _playStatsChannel.invokeMethod('stats', {
        'bufferedBytes': bufferedBytes,
        'totalBytes': totalBytes,
        'speedBps': speedBps,
        'preloadBytes': preloadBytes,
        'local': local,
        'metaOnly': metaOnly,
      });
    } catch (_) {}
  }

  /// 1.5.47：清理 ExoPlayer SimpleCache（Media3 稀疏块缓存）。
  static Future<bool> clearMedia3Cache() async {
    try {
      final r = await _playStatsChannel.invokeMethod<dynamic>('clearMedia3Cache');
      return r == true;
    } catch (_) {
      return false;
    }
  }

  static void nativeLog(String msg) {
    try {
      _channel.invokeMethod<bool>('log', {'msg': msg});
    } catch (_) {}
  }

  /// 1.5.2：未捕获异常追加写入应用外部私有目录 error.log（>256KB 时只保留后半段 128KB）。
  static Future<void> appendErrorLog(String text) async {
    try {
      final dir = await externalFilesDir();
      if (dir.isEmpty) return;
      final f = File('$dir/error.log');
      final ts = DateTime.now().toIso8601String();
      await f.writeAsString('[$ts] $text\n', mode: FileMode.append, flush: false);
      final len = await f.length();
      if (len > 256 * 1024) {
        final content = await f.readAsString();
        final keep = content.length > 128 * 1024 ? content.substring(content.length - 128 * 1024) : content;
        await f.writeAsString(keep, flush: false);
      }
    } catch (_) {}
  }

  /// 应用外部私有目录（Android getExternalFilesDir(null)，无需存储权限）。
  static Future<String> externalFilesDir() async {
    try {
      final dir = await _channel.invokeMethod<String>('getExternalFilesDir');
      if (dir == null || dir.isEmpty) throw UpdateException('NO_DIR', '无法获取应用外部存储目录');
      return dir;
    } on PlatformException catch (e) {
      throw UpdateException(e.code, e.message ?? '无法获取应用外部存储目录');
    } on MissingPluginException {
      throw UpdateException('NO_PLUGIN', '当前环境不支持应用内更新');
    }
  }

  /// 是否已允许安装未知来源应用（Android 8+ 需用户在系统设置里授权）。
  static Future<bool> canRequestInstallPermission() async {
    try {
      return (await _channel.invokeMethod<bool>('canInstall')) ?? true;
    } catch (_) {
      return true;
    }
  }

  /// 打开「安装未知应用」系统设置页。
  static Future<bool> openInstallSettings() async {
    try {
      return (await _channel.invokeMethod<bool>('openInstallSettings')) ?? false;
    } on PlatformException catch (e) {
      throw UpdateException(e.code, e.message ?? '无法打开系统设置');
    } on MissingPluginException {
      throw UpdateException('NO_PLUGIN', '当前环境不支持应用内更新');
    }
  }

  /// 调起系统安装器（FileProvider + ACTION_VIEW + FLAG_GRANT_READ_URI_PERMISSION）。
  static Future<bool> installApk(String path) async {
    try {
      final ok = await _channel.invokeMethod<bool>('installApk', {'path': path});
      return ok ?? false;
    } on PlatformException catch (e) {
      throw UpdateException(e.code, e.message ?? '拉起系统安装器失败');
    } on MissingPluginException {
      throw UpdateException('NO_PLUGIN', '当前环境不支持应用内更新');
    }
  }

  /// 调系统文件选择器（ACTION_OPEN_DOCUMENT）：选中的文件由原生复制到 app cacheDir，
  /// 返回 {path, name, size}；用户取消返回 null。
  static Future<Map<String, dynamic>?> pickFile() async {
    try {
      return await _channel.invokeMapMethod<String, dynamic>('pickFile');
    } on PlatformException catch (e) {
      throw UpdateException(e.code, e.message ?? '选择文件失败');
    } on MissingPluginException {
      throw UpdateException('NO_PLUGIN', '当前环境不支持文件选择');
    }
  }

  /// 应用内部缓存目录（Android context.getCacheDir()）：媒体预览临时文件放这里，不落 shared 下载目录。
  static Future<String> cacheDir() async {
    try {
      final dir = await _channel.invokeMethod<String>('getCacheDir');
      if (dir == null || dir.isEmpty) throw UpdateException('NO_DIR', '无法获取应用缓存目录');
      return dir;
    } on PlatformException catch (e) {
      throw UpdateException(e.code, e.message ?? '无法获取应用缓存目录');
    } on MissingPluginException {
      throw UpdateException('NO_PLUGIN', '当前环境不支持应用缓存目录');
    }
  }

  /// 用平台字符集（Android GBK/GB18030）解码文本预览字节；UTF-8 失败时的兜底。失败返回 null。
  static Future<String?> decodeGbk(Uint8List bytes) async {
    try {
      return await _channel.invokeMethod<String>('decodeGbk', {'bytes': bytes});
    } catch (_) {
      return null;
    }
  }

  /// 用系统应用打开已下载的文件（FileProvider + ACTION_VIEW + 按扩展名 MIME）。
  static Future<bool> openFile(String path) async {
    try {
      return (await _channel.invokeMethod<bool>('openFile', {'path': path})) ?? false;
    } on PlatformException catch (e) {
      throw UpdateException(e.code, e.message ?? '无法打开文件');
    } on MissingPluginException {
      throw UpdateException('NO_PLUGIN', '当前环境不支持打开文件');
    }
  }

  /// 内置播放器（PlayActivity）里点「下载到手机」时回调：参数为 (文件名, 被控端路径)。
  /// 由会话页注册（RemoteHomePage），收到后走 FsController.download 存 shared/。
  static void Function(String name, String path)? onDownloadRequested;

  /// 内置播放器侧边栏选了其它视频时回调：参数为 (被控端相对路径, 文件名)。
  /// 由文件页注册（FileSharePage），收到后重新 startMediaStream + playStream（无中间页）。
  static void Function(String path, String name)? onPlaySelected;

  static bool _methodHandlerInstalled = false;

  static void _ensureMethodHandler() {
    if (_methodHandlerInstalled) return;
    _methodHandlerInstalled = true;
    _channel.setMethodCallHandler((call) async {
      if (call.method == 'downloadRequested') {
        final args = call.arguments is Map ? Map<String, dynamic>.from(call.arguments as Map) : <String, dynamic>{};
        onDownloadRequested?.call((args['name'] ?? '').toString(), (args['path'] ?? '').toString());
        return true;
      }
      if (call.method == 'playSelected') {
        final args = call.arguments is Map ? Map<String, dynamic>.from(call.arguments as Map) : <String, dynamic>{};
        onPlaySelected?.call((args['path'] ?? '').toString(), (args['name'] ?? '').toString());
        return true;
      }
      return null;
    });
  }

  /// 用 App 内置播放器（PlayActivity，同进程 VideoView）播放本地回环 HTTP 流；不跳外部 App。
  /// [path] 为被控端文件路径（内置播放器的「下载到手机」/ 侧边栏高亮要用），不显示在界面。
  /// [playlist] 为当前文件夹的媒体列表 JSON 字符串（[{"name","path","size"}]），[index] 为当前项下标（侧边栏用）。
  static Future<bool> playStream({
    required String url,
    String mime = '',
    String title = '',
    String path = '',
    String playlist = '',
    int index = -1,
    String localPath = '',
  }) async {
    _ensureMethodHandler();
    try {
      final ok = await _channel.invokeMethod<bool>('playStream', {
        'url': url,
        'mime': mime,
        'title': title,
        'path': path,
        'playlist': playlist,
        'index': index,
        // 1.5.14：已命中本地缓存时直接给本地文件路径（PlayActivity 用本地文件 + 平台硬解码播放，不走回环 HTTP）
        'localPath': localPath,
      });
      return ok == true;
    } on PlatformException catch (e) {
      throw UpdateException(e.code, e.message ?? '无法打开内置播放器');
    } on MissingPluginException {
      throw UpdateException('NO_PLUGIN', '当前环境不支持内置播放器');
    }
  }

  /// 用系统分享面板分享已保存到手机的文件（FileProvider + ACTION_SEND）。
  static Future<bool> shareFile(String path) async {
    try {
      return (await _channel.invokeMethod<bool>('shareFile', {'path': path})) ?? false;
    } on PlatformException catch (e) {
      throw UpdateException(e.code, e.message ?? '分享失败');
    } on MissingPluginException {
      throw UpdateException('NO_PLUGIN', '当前环境不支持分享');
    }
  }

  /// 结束正在播放的内置播放器（关闭预览页 / 断线 / 关闭会话时调用）。失败不抛异常。
  /// 1.5.8：远程会话前台服务保活（切到微信/桌面等其它 App 不断开；通知「妍宇远程 · 正在远程控制 <设备>」）。
  static Future<void> startKeepAlive(String device) async {
    _ensureMethodHandler();
    try {
      await _channel.invokeMethod('fgStart', {'device': device});
    } catch (_) {}
  }

  /// 断开/失败/退出会话：停前台服务并释放 WiFi/CPU 锁。
  static Future<void> stopKeepAlive() async {
    _ensureMethodHandler();
    try {
      await _channel.invokeMethod('fgStop');
    } catch (_) {}
  }

  static Future<bool> stopPlayback() async {
    try {
      return (await _channel.invokeMethod<bool>('stopPlayback')) ?? false;
    } catch (_) {
      return false;
    }
  }

  /// 用系统浏览器打开链接（安装失败时打开下载页兜底）。
  static Future<bool> openUrl(String url) async {
    try {
      final ok = await _channel.invokeMethod<bool>('openUrl', {'url': url});
      return ok ?? false;
    } on PlatformException catch (e) {
      throw UpdateException(e.code, e.message ?? '无法打开浏览器');
    } on MissingPluginException {
      throw UpdateException('NO_PLUGIN', '当前环境不支持打开浏览器');
    }
  }

  /// 下载 APK 到 [savePath]，边下边回调进度；返回下载字节数。
  /// [isCancelled] 返回 true 时中止并抛 UpdateException('CANCELLED')；[client] 可注入（测试用）。
  static Future<int> downloadApk({
    required String url,
    required String savePath,
    required void Function(int received, int total) onProgress,
    required bool Function() isCancelled,
    HttpClient? client,
    Duration timeout = const Duration(seconds: 20),
  }) async {
    final c = client ?? (HttpClient()..connectionTimeout = const Duration(seconds: 15));
    IOSink? sink;
    try {
      final uri = Uri.parse(url);
      if (uri.scheme != 'http' && uri.scheme != 'https') {
        throw UpdateException('BAD_URL', '下载地址无效');
      }
      final req = await c.getUrl(uri).timeout(timeout);
      req.headers.set(HttpHeaders.acceptHeader, '*/*');
      final resp = await req.close().timeout(timeout);
      if (resp.statusCode != HttpStatus.ok) {
        throw UpdateException('HTTP_${resp.statusCode}', '下载失败（HTTP ${resp.statusCode}）');
      }
      final total = resp.contentLength > 0 ? resp.contentLength : 0;
      final file = File(savePath);
      await file.parent.create(recursive: true);
      sink = file.openWrite();
      var received = 0;
      await for (final chunk in resp.timeout(timeout)) {
        if (isCancelled()) {
          throw UpdateException('CANCELLED', '已取消下载');
        }
        sink.add(chunk);
        received += chunk.length;
        onProgress(received, total);
      }
      await sink.flush();
      await sink.close();
      sink = null;
      return received;
    } on UpdateException {
      rethrow;
    } on TimeoutException {
      throw UpdateException('TIMEOUT', '下载超时，请检查网络后重试');
    } on SocketException {
      throw UpdateException('NETWORK', '下载失败：无法连接下载服务器');
    } on HttpException catch (e) {
      throw UpdateException('HTTP', '下载失败：${e.message}');
    } on FormatException {
      throw UpdateException('BAD_URL', '下载地址无效');
    } finally {
      try {
        await sink?.close();
      } catch (_) {}
      if (client == null) c.close(force: true);
    }
  }

  /// 计算文件 SHA-256（小写 hex）。
  static Future<String> sha256File(String path) async {
    final digestSink = _DigestSink();
    final input = sha256.startChunkedConversion(digestSink);
    await for (final chunk in File(path).openRead()) {
      input.add(chunk);
    }
    input.close();
    final d = digestSink.digest;
    if (d == null) throw UpdateException('SHA', '无法计算安装包校验值');
    return d.toString();
  }
}

/// 应用内更新的结果（下载 → 校验 → 调起系统安装器）。
class UpdateInstallResult {
  const UpdateInstallResult({this.path, this.launched = false, this.canceled = false, this.errorCode, this.error});

  final String? path;
  final bool launched;
  final bool canceled;
  final String? errorCode;
  final String? error;
}

/// 更新安装流程：下载到外部私有目录 updates/（已有且校验通过则复用）→ SHA-256 校验 → 调起系统安装器。
/// 普通更新（可稍后）与强制更新阻塞页共用同一套流程。
class UpdateInstaller {
  UpdateInstaller._();

  static String formatBytes(int bytes) {
    if (bytes >= 1024 * 1024) return '${(bytes / 1024 / 1024).toStringAsFixed(1)} MB';
    if (bytes >= 1024) return '${(bytes / 1024).toStringAsFixed(0)} KB';
    return '$bytes B';
  }

  /// [onProgress]：progress 0~1、状态文案、已下载字节文本。
  /// [isCancelled] 返回 true 时中止；[onClient] 用于取消时强制关闭 HttpClient。
  static Future<UpdateInstallResult> run({
    required UpdateInfo info,
    required void Function(double progress, String status, String bytesText) onProgress,
    required bool Function() isCancelled,
    void Function(HttpClient client)? onClient,
  }) async {
    String? apkPath;
    HttpClient? client;
    try {
      final extDir = await Updater.externalFilesDir();
      final safeVersion = info.version.replaceAll(RegExp(r'[^0-9A-Za-z._-]'), '_');
      apkPath = '$extDir/updates/XKRemote-$safeVersion.apk';
      final file = File(apkPath);
      await file.parent.create(recursive: true);
      // 已有安装包（例如上次下载完成但尚未授权安装 / 安装器被取消）先校验，可复用就不再重复下载。
      var needDownload = true;
      if (await file.exists()) {
        if (info.sha256.isNotEmpty) {
          needDownload = (await Updater.sha256File(apkPath)).toLowerCase() != info.sha256.toLowerCase();
        } else if (info.size > 0) {
          needDownload = (await file.length()) != info.size;
        } else {
          needDownload = false;
        }
      }
      if (needDownload) {
        onProgress(0, '正在下载新版本…', '');
        client = HttpClient()..connectionTimeout = const Duration(seconds: 15);
        onClient?.call(client);
        await Updater.downloadApk(
          url: info.downloadUrl,
          savePath: apkPath,
          client: client,
          isCancelled: isCancelled,
          onProgress: (received, total) {
            if (isCancelled()) return;
            final tot = total > 0 ? total : info.size;
            final p = tot > 0 ? (received / tot).clamp(0.0, 1.0).toDouble() : 0.0;
            onProgress(p, '正在下载新版本…', tot > 0 ? '${formatBytes(received)} / ${formatBytes(tot)}' : formatBytes(received));
          },
        );
        client = null;
      }
      if (isCancelled()) return const UpdateInstallResult(canceled: true);
      onProgress(1, '校验安装包…', '');
      if (info.sha256.isNotEmpty) {
        final got = await Updater.sha256File(apkPath);
        if (got.toLowerCase() != info.sha256.toLowerCase()) {
          try {
            await file.delete();
          } catch (_) {}
          throw UpdateException('SHA_MISMATCH', '安装包校验失败（SHA-256 不匹配），已删除，请重新下载');
        }
      }
      onProgress(1, '下载完成，正在打开系统安装器…', '');
      await Updater.installApk(apkPath);
      return UpdateInstallResult(path: apkPath, launched: true);
    } on UpdateException catch (e) {
      return UpdateInstallResult(path: apkPath, errorCode: e.code, error: e.message, canceled: e.code == 'CANCELLED');
    } catch (e) {
      return UpdateInstallResult(path: apkPath, errorCode: 'UNKNOWN', error: '更新失败：$e');
    } finally {
      client?.close(force: true);
    }
  }
}
