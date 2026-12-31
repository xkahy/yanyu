// 1.5.14：播放器本地缓存（持久化、不自动清理 —— 只有用户主动点「清理播放缓存」才删 media_cache）。
// 文件名 = hash(远程 path + size) + 原扩展名；写入用 .part 原子 rename；完整判定 = 本地长度 == 远端 size。
const String kMediaCacheDirName = 'media_cache';

/// FNV-1a 64-bit（确定性、跨进程稳定）：remote path + '|' + size → 16 位十六进制。
String mediaCacheHash(String path, int size) {
  // 63-bit FNV-1a（掩码保持非负；Dart int 为有符号 64 位）→ 固定 16 位小写 hex
  var h = 0xcbf29ce484222325 & 0x7FFFFFFFFFFFFFFF;
  final s = '$path|$size';
  for (final c in s.codeUnits) {
    h ^= c;
    h = (h * 0x100000001b3) & 0x7FFFFFFFFFFFFFFF;
  }
  return h.toRadixString(16).padLeft(16, '0');
}

/// 原扩展名（仅保留安全字符 1~8 位，小写；无扩展名返回 ''）。
String mediaCacheExtension(String name) {
  final dot = name.lastIndexOf('.');
  if (dot <= 0 || dot >= name.length - 1) return '';
  final ext = name.substring(dot + 1).toLowerCase();
  return RegExp(r'^[a-z0-9]{1,8}$').hasMatch(ext) ? '.$ext' : '';
}

/// 缓存文件名：hash(远程 path + size) + 原扩展名。
String mediaCacheFileName({required String path, required int size, required String name}) =>
    '${mediaCacheHash(path, size)}${mediaCacheExtension(name)}';

/// 缓存目录：<externalFilesDir>/media_cache（app 私有）。
String mediaCacheDirPath(String externalFilesDir) => '$externalFilesDir/$kMediaCacheDirName';

String mediaCachePath({required String externalFilesDir, required String path, required int size, required String name}) =>
    '${mediaCacheDirPath(externalFilesDir)}/${mediaCacheFileName(path: path, size: size, name: name)}';

/// 原子写入的临时文件路径（下载写入 .part，完整后 rename 到正式文件；只有正式文件且大小匹配才算命中）。
String mediaCachePartPath(String finalPath) => '$finalPath.part';

/// 完整判定：远端大小 > 0 且本地长度与远端 size 完全一致才命中（否则重新缓存）。
bool mediaCacheComplete({required int localLen, required int remoteSize}) => remoteSize > 0 && localLen == remoteSize;


/// 1.5.16：只有“正好接在已缓存前缀末尾”的数据才写入 .part（保持连续前缀；缺口/重复不写）。
bool mediaCacheShouldAppend({required int incomingAbs, required int cachedLen}) => incomingAbs == cachedLen;

/// 1.5.16：追加后的新前缀长度（不超过远端 size）。
int mediaCacheClampAppend({required int cachedLen, required int dataLen, required int remoteSize}) {
  if (remoteSize <= 0 || cachedLen < 0 || cachedLen >= remoteSize || dataLen <= 0) return cachedLen;
  final n = cachedLen + dataLen;
  return n > remoteSize ? remoteSize : n;
}
