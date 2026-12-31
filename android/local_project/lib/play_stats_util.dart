// 1.5.43：播放器缓冲统计纯函数（网速 1s 滑动窗；seek 不重置；副标题绝不显示 0KB）。
/// 最近 1s 滑动窗网速（bps）：用窗口内最早样本到现在的字节增量/时间；样本不足 2 个或时间差 <=0 → 0。
/// 规则：seek/flat 期间不重置样本、不把基线清零（len 变小按 0 增量处理，不更新基线到更小值）。
int playSpeedBps(List<(DateTime, int)> samples, DateTime now) {
  while (samples.length > 2 && now.difference(samples.first.$1).inMilliseconds > 1200) {
    samples.removeAt(0);
  }
  if (samples.isEmpty) return 0;
  final len = samples.last.$2;
  // 取窗口内最早样本（≥ now-1000ms 中最早，或最老样本）
  var base = samples.first;
  for (final s in samples) {
    if (now.difference(s.$1).inMilliseconds <= 1000) {
      base = s;
      break;
    }
  }
  final dtMs = now.difference(base.$1).inMilliseconds;
  if (dtMs <= 0) return 0;
  var delta = len - base.$2;
  if (delta < 0) delta = 0;
  return (delta * 1000 / dtMs).round();
}

/// 缓冲副标题（与 PlayActivity.updateBufferingStats 同规则）：
///  · 本地缓存 → 本地缓存；
///  · 无数据/未知大小/无已缓存 → 缓冲中…（正在定位）（不显示 0KB/0MB）；
///  · 有已缓存、网速 0 或数据过期 → 缓冲中 · 已缓存 A / B MB（不显示 0 B/s）；
///  · 正常 → 缓冲中 · X/s · 已缓存 A / B MB。
String playBufferingSubtitle({
  required bool local,
  required bool hasData,
  required bool fresh,
  required int totalBytes,
  required int bufferedBytes,
  required int preloadBytes,
  required int speedBps,
}) {
  String fmt(int b) {
    if (b >= 1024 * 1024) return '${(b / 1048576.0).toStringAsFixed(1)} MB';
    if (b >= 1024) return '${(b / 1024.0).toStringAsFixed(0)} KB';
    return '$b B';
  }

  if (local) return '本地缓存';
  final buffered = bufferedBytes > preloadBytes ? bufferedBytes : preloadBytes;
  if (!hasData || totalBytes <= 0 || buffered <= 0) return '缓冲中…（正在定位）';
  if (!fresh || speedBps <= 0) return '缓冲中 · 已缓存 ${fmt(buffered)} / ${fmt(totalBytes)}';
  return '缓冲中 · ${fmt(speedBps)}/s · 已缓存 ${fmt(buffered)} / ${fmt(totalBytes)}';
}
