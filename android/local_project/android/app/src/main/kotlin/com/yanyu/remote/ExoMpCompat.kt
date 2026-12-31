package com.yanyu.remote

import android.content.Context
import androidx.media3.common.AudioAttributes as M3AudioAttributes
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.io.File

/**
 * 1.5.46：MediaPlayer → ExoPlayer（Media3）兼容层（最小改动接入 PlayActivity）。
 * - 播放由 ExoPlayer 负责（关键帧定位、缓冲策略、写 Media3 SimpleCache）。
 * - 网络 URL 走 CacheDataSource.Factory（上游 DefaultHttpDataSource → 现有本地 FsMediaHttpServer，由 fs_stream 供数）；
 *   SimpleCache = 官方稀疏磁盘缓存（LRU，2GB 上限，位于 cacheDir/media3_cache）。
 * - 本地缓存文件仍直接播放（file Uri）。
 * - 回调签名与 PlayActivity 原来 MediaPlayer 用法一致（视频尺寸/完成/错误/信息常量沿用 MediaPlayer 常量）。
 */
class ExoMpCompat(context: Context) {
    private val app = context.applicationContext
    private val player: ExoPlayer
    private var preparedDelivered = false
    private var released = false

    var onPrepared: ((ExoMpCompat) -> Unit)? = null
    var onVideoSize: ((ExoMpCompat, Int, Int) -> Unit)? = null
    var onInfo: ((ExoMpCompat, Int, Int) -> Boolean)? = null
    var onCompletion: ((ExoMpCompat) -> Unit)? = null
    var onError: ((ExoMpCompat, Int, Int) -> Boolean)? = null

    private val statsHandler = Handler(Looper.getMainLooper())
    private var lastStatMs = 0L
    private var lastBufferedBytes = 0L
    private var lastBufferedAt = 0L
    private val statsTick = object : Runnable {
        override fun run() {
            if (released) return
            try {
                val dur = player.duration
                val bp = player.bufferedPosition
                if (dur > 0 && bp >= 0) {
                    val total = PlayProgressBus.totalBytes
                    if (total > 0L) {
                        val ratio = (bp.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
                        val buffered = (total * ratio).toLong()
                        val now = System.currentTimeMillis()
                        val dt = now - lastBufferedAt
                        var speed = 0L
                        if (lastBufferedAt > 0 && dt > 0 && buffered >= lastBufferedBytes) {
                            speed = (buffered - lastBufferedBytes) * 1000 / dt
                        }
                        lastBufferedBytes = buffered
                        lastBufferedAt = now
                        PlayProgressBus.updatePlayer(buffered, speed) // 1.5.47：单一统计源（不覆盖 Dart 元信息）
                    } else {
                        // 还不知道总大小：先保留 bufferedPosition 毫秒里的“缓冲比例”驱动 UI（bufferedBytes 用 0 会被判无数据 → 正在定位）
                    }
                }
            } catch (_: Exception) {
            }
            statsHandler.postDelayed(this, 400)
        }
    }

    init {
        val cacheFactory = CacheDataSource.Factory()
            .setCache(media3Cache(app))
            .setUpstreamDataSourceFactory(androidx.media3.datasource.DefaultHttpDataSource.Factory())
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val mediaSourceFactory = DefaultMediaSourceFactory(cacheFactory)
        player = ExoPlayer.Builder(app).setMediaSourceFactory(mediaSourceFactory).build()
        player.setAudioAttributes(
            M3AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.CONTENT_TYPE_MOVIE)
                .build(),
            true
        )
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> onInfo?.invoke(this@ExoMpCompat, android.media.MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
                    Player.STATE_READY -> {
                        onInfo?.invoke(this@ExoMpCompat, android.media.MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
                        if (!preparedDelivered) {
                            preparedDelivered = true
                            onPrepared?.invoke(this@ExoMpCompat)
                        }
                    }
                    Player.STATE_ENDED -> onCompletion?.invoke(this@ExoMpCompat)
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                onVideoSize?.invoke(this@ExoMpCompat, videoSize.width, videoSize.height)
            }

            override fun onRenderedFirstFrame() {
                onInfo?.invoke(this@ExoMpCompat, android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START, 0)
            }

            override fun onPlayerError(error: PlaybackException) {
                val isIo = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
                val isTimeout = error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
                val what = when {
                    isTimeout -> android.media.MediaPlayer.MEDIA_ERROR_TIMED_OUT
                    isIo -> android.media.MediaPlayer.MEDIA_ERROR_IO
                    else -> android.media.MediaPlayer.MEDIA_ERROR_UNKNOWN
                }
                onError?.invoke(this@ExoMpCompat, what, 0)
            }
        })
        statsHandler.postDelayed(statsTick, 400)
    }

    val videoWidth: Int get() = player.videoSize.width
    val videoHeight: Int get() = player.videoSize.height

    /**
     * 1.5.58：HDR / 10bit 判定 → 播放器超分直出（不超分）。
     * GL 超分管线按 8bit SDR 的 external OES 采样处理（gl_FragColor clamp 0..1），HDR/10bit 走原来的直出路径。
     */
    fun isHdrOr10Bit(): Boolean {
        return try {
            val ci = player.videoFormat?.colorInfo ?: return false
            androidx.media3.common.ColorInfo.isTransferHdr(ci) ||
                ci.hdrStaticInfo != null ||
                ci.lumaBitdepth > 8 ||
                ci.chromaBitdepth > 8
        } catch (_: Exception) {
            false
        }
    }
    val duration: Int get() {
        val d = player.duration
        return if (d == C.TIME_UNSET || d < 0) 0 else d.toInt()
    }
    val isPlaying: Boolean get() = player.isPlaying
    val currentPosition: Int get() = player.currentPosition.coerceAtLeast(0).toInt()
    val bufferedPositionMs: Long get() = player.bufferedPosition

    fun setAudioAttributes(attrs: android.media.AudioAttributes) {
        try {
            val m3 = M3AudioAttributes.Builder()
                .setUsage(attrs.usage)
                .setContentType(attrs.contentType)
                .build()
            player.setAudioAttributes(m3, true)
        } catch (_: Exception) {
        }
    }

    fun stop() {
        try {
            player.stop()
        } catch (_: Exception) {
        }
    }

    fun setOnPreparedListener(l: ((ExoMpCompat) -> Unit)?) { onPrepared = l }
    fun setOnVideoSizeChangedListener(l: ((ExoMpCompat, Int, Int) -> Unit)?) { onVideoSize = l }
    fun setOnInfoListener(l: ((ExoMpCompat, Int, Int) -> Boolean)?) { onInfo = l }
    fun setOnCompletionListener(l: ((ExoMpCompat) -> Unit)?) { onCompletion = l }
    fun setOnErrorListener(l: ((ExoMpCompat, Int, Int) -> Boolean)?) { onError = l }

    private var pendingUri: Uri? = null
    private var pendingSurface: Surface? = null

    fun setDataSource(path: String) {
        pendingUri = if (path.startsWith("http://") || path.startsWith("https://")) Uri.parse(path) else Uri.fromFile(File(path))
    }

    fun setSurface(surface: Surface?) {
        pendingSurface = surface
        try {
            player.setVideoSurface(surface)
        } catch (_: Exception) {
        }
    }

    fun prepareAsync() {
        val uri = pendingUri ?: return
        // 本地文件不走 SimpleCache（无网络 Range 需求，直接本地文件读取）
        val isLocal = uri.scheme == "file"
        if (isLocal) {
            val mf = DefaultMediaSourceFactory(app)
            player.setMediaSource(mf.createMediaSource(MediaItem.fromUri(uri)))
        } else {
            // 默认用 cacheFactory 构造的 DefaultMediaSourceFactory（已在 Builder 设置）
            player.setMediaItem(MediaItem.fromUri(uri))
        }
        pendingSurface?.let { try { player.setVideoSurface(it) } catch (_: Exception) {} }
        player.prepare()
        statsHandler.removeCallbacks(statsTick)
        statsHandler.postDelayed(statsTick, 400)
    }

    fun start() {
        try {
            player.play()
        } catch (_: Exception) {
        }
    }

    fun pause() {
        try {
            player.pause()
        } catch (_: Exception) {
        }
    }

    fun seekTo(ms: Int) {
        try {
            player.seekTo(ms.toLong())
        } catch (_: Exception) {
        }
    }

    fun reset() {
        try {
            player.stop()
        } catch (_: Exception) {
        }
    }

    fun release() {
        if (released) return
        released = true
        statsHandler.removeCallbacks(statsTick)
        try {
            player.release()
        } catch (_: Exception) {
        }
    }

    companion object {
        @Volatile
        private var cache: SimpleCache? = null

        /** 1.5.46：Media3 SimpleCache（稀疏块缓存，任意 Range 命中/seek 复用；LRU 2GB 上限）。 */
        @Synchronized
        fun media3Cache(context: Context): SimpleCache {
            cache?.let { return it }
            val dir = File(context.cacheDir, "media3_cache")
            val maxBytes = 2L * 1024L * 1024L * 1024L
            val c = SimpleCache(dir, LeastRecentlyUsedCacheEvictor(maxBytes), StandaloneDatabaseProvider(context.applicationContext))
            cache = c
            return c
        }

        /** 1.5.46：清理 SimpleCache（播放缓存按钮调用；旧 media_cache 由 Dart 侧另行清理）。 */
        @Synchronized
        fun clearMedia3Cache(context: Context) {
            try {
                cache?.release()
            } catch (_: Exception) {
            }
            cache = null
            try {
                val dir = File(context.cacheDir, "media3_cache")
                if (dir.exists()) dir.deleteRecursively()
            } catch (_: Exception) {
            }
        }
    }
}
