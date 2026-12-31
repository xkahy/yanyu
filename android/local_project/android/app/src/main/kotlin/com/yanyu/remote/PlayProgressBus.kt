package com.yanyu.remote

/**
 * 1.5.38：Dart 播放进度/缓存/预加载统计总线（MethodChannel yanyu_play_stats → PlayActivity 轮询读取）。
 */
object PlayProgressBus {
    @Volatile var bufferedBytes: Long = 0L
    @Volatile var totalBytes: Long = 0L
    @Volatile var speedBps: Long = 0L
    @Volatile var preloadBytes: Long = 0L
    @Volatile var local: Boolean = false
    @Volatile var updatedAtMs: Long = 0L
    // 1.5.40：播放器 onPrepared 后回传的时长/尺寸（Dart 用于码率 Rv 计算自适应预加载）
    @Volatile var durationMs: Long = 0L
    @Volatile var videoW: Int = 0
    @Volatile var videoH: Int = 0
    // 1.5.47：单一统计源 —— ExoPlayer bufferedPosition 折算的已缓冲字节/速度（优先显示）
    @Volatile var playerBufferedBytes: Long = 0L
    @Volatile var playerSpeedBps: Long = 0L
    @Volatile var playerUpdatedAtMs: Long = 0L

    @JvmStatic
    fun update(buffered: Long, total: Long, speed: Long, preload: Long, local: Boolean) {
        bufferedBytes = buffered.coerceAtLeast(0L)
        totalBytes = total.coerceAtLeast(0L)
        speedBps = speed.coerceAtLeast(0L)
        preloadBytes = preload.coerceAtLeast(0L)
        this.local = local
        updatedAtMs = System.currentTimeMillis()
    }

    @JvmStatic
    fun setDuration(duration: Long, w: Int, h: Int) {
        if (duration > 0) durationMs = duration
        if (w > 0 && h > 0) {
            videoW = w
            videoH = h
        }
    }

    /** 1.5.47：播放器真实缓冲（ExoPlayer bufferedPosition / duration × total）与速度（每 400ms）。 */
    @JvmStatic
    fun updatePlayer(buffered: Long, speed: Long) {
        playerBufferedBytes = buffered.coerceAtLeast(0L)
        playerSpeedBps = speed.coerceAtLeast(0L)
        playerUpdatedAtMs = System.currentTimeMillis()
    }

    /** 1.5.47：Dart 只提供元信息（total/local），不再覆盖 buffered/speed（避免两源互跳）。 */
    @JvmStatic
    fun updateMeta(total: Long, local: Boolean) {
        totalBytes = total.coerceAtLeast(0L)
        this.local = local
        updatedAtMs = System.currentTimeMillis()
    }

    @JvmStatic
    fun reset() {
        bufferedBytes = 0L
        totalBytes = 0L
        speedBps = 0L
        preloadBytes = 0L
        local = false
        updatedAtMs = 0L
        durationMs = 0L
        videoW = 0
        videoH = 0
        playerBufferedBytes = 0L
        playerSpeedBps = 0L
        playerUpdatedAtMs = 0L
    }
}
