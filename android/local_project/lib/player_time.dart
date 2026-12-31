// 播放器时间格式（1.4.12 播放器重做，纯逻辑便于单测；与 PlayActivity.formatTime 保持一致）：
//  · 未 prepared（null / 负值）→ "--:--"
//  · mm:ss；≥1 小时 → h:mm:ss

/// 毫秒 → "mm:ss"（≥1 小时 "h:mm:ss"）；null/负值 → "--:--"。
String formatPlayTime(int? ms) {
  if (ms == null || ms < 0) return '--:--';
  final total = ms ~/ 1000;
  final h = total ~/ 3600;
  final m = (total % 3600) ~/ 60;
  final s = total % 60;
  String two(int v) => v.toString().padLeft(2, '0');
  return h > 0 ? '$h:${two(m)}:${two(s)}' : '${two(m)}:${two(s)}';
}

/// 时间标签："当前 / 总时长"；未 prepared 显示 "--:-- / --:--"（准备完成立刻显示真实时长）。
String playTimeLabel({required int? positionMs, required int? durationMs, bool prepared = true}) {
  if (!prepared || durationMs == null || durationMs < 0) return '--:-- / --:--';
  return '${formatPlayTime(positionMs ?? 0)} / ${formatPlayTime(durationMs)}';
}
