package com.yanyu.remote

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.util.Locale

/** 侧边栏列表项：当前文件夹里的视频/音频（name / 相对路径 path / size 字节）。 */
data class PlayItem(val name: String, val path: String, val size: Long)

/**
 * App 内播放页（1.4.12 重做 UI，对齐设计稿 mobile-player.png / tokens）：
 *  · 全屏黑底 #0B0D13 沉浸、传感器横屏、屏幕常亮；同进程位于 FlutterActivity 之上（Dart 回环 HTTP / WebRTC 不被冻结）。
 *  · 顶部：返回箭头 + 文件名 +「在线播放 · 局域网直连 · 原始画质」小 chip。
 *  · 底部控制层（半透明深色渐变底）：自定义 [PlayerSeekBar]（4dp 圆角轨道 / 缓冲段 / 品牌紫已播放段 / 14dp thumb，44dp 触控高）
 *    + 品牌紫圆形播放/暂停按钮（48dp）+ 等宽时间 mm:ss / mm:ss（未 prepared 显示 --:--）+ 图标「下载到手机」。
 *  · 点击画面显示/隐藏控制，播放中 3 秒自动隐藏；双击暂停。
 *  · 缓冲：居中品牌色环形 spinner +「缓冲中…」；错误：图标 + 标题「这段视频暂时无法播放」+ 人话说明 +「重试」「关闭」；
 *    播完：「播放完成」+「重播」「关闭」。
 *  · 音频文件（无视频画面）：显示深色圆角封面占位卡（♪ + 文件名）。
 *  · 音频焦点（媒体音量为 0/静音时不申请）、失去焦点自动暂停、onDestroy 释放 MediaPlayer。
 */
class PlayActivity : Activity() {
    companion object {
        private const val TAG = "YanYuRemote"
        const val EXTRA_URL = "url"
        const val EXTRA_MIME = "mime"
        const val EXTRA_TITLE = "title"
        const val EXTRA_PATH = "path"

        /** 当前文件夹的媒体列表（JSON 数组：[{"name","path","size"}]）与当前项下标（侧边栏用）。 */
        const val EXTRA_PLAYLIST = "playlist"
        const val EXTRA_INDEX = "index"
        /** 1.5.14：本地缓存文件路径（命中缓存时直接用本地文件播放，不走回环 HTTP）。 */
        const val EXTRA_LOCAL_PATH = "localPath"

        /** 侧边栏点其它视频时 setResult 返回给 MainActivity（再经 channel playSelected 通知 Flutter 切流）。 */
        const val EXTRA_SELECTED_PATH = "selectedPath"
        const val EXTRA_SELECTED_NAME = "selectedName"

        @Volatile
        private var active: PlayActivity? = null

        /** Flutter 侧 stopPlayback：结束正在播放的 PlayActivity（断线 / 关闭会话 / 关闭文件页时调用）。 */
        @JvmStatic
        fun stopActive(): Boolean {
            val a = active ?: return false
            try {
                a.runOnUiThread {
                    try {
                        a.finish()
                    } catch (e: Exception) {
                        Log.w(TAG, "stopActive finish failed", e)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "stopActive failed", e)
            }
            return true
        }

        /** 时间格式：mm:ss（≥1 小时 h:mm:ss）；负值（未 prepared）显示 --:--。与 Dart 侧 formatPlayTime 一致。 */
        @JvmStatic
        fun formatTime(ms: Int): String {
            if (ms < 0) return "--:--"
            val s = ms / 1000
            val h = s / 3600
            return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, (s % 3600) / 60, s % 60)
            else String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
        }
    }

    private lateinit var root: View
    private lateinit var videoView: TextureView
    private var texSurface: Surface? = null // 1.5.10：TextureView 的 SurfaceTexture 包成 Surface 交给 MediaPlayer（setSurface）
    private var mp: ExoMpCompat? = null // 1.5.46：Media3 ExoPlayer 兼容层（SimpleCache + CacheDataSource）
    // 1.5.58：播放器超分 GL（Lanczos-2 + CAS）；null = 直出（关档/HDR/10bit/GL 失败回退）
    private var playerGl: PlayerUpscaleGl? = null
    // 1.5.61：播放器内「超分」档位（实时切换 关/标准/强，持久化 flutter.yy_player_upscale_level）
    private var upscaleLevel = 1 // 用户选择（0 关 / 1 标准 / 2 强）
    private var upscaleActiveLevel = 0 // 当前实际生效（0 = 直出；1/2 = GL 超分；GL 失败/HDR/音频时为 0）
    // 1.5.64：按设计稿 player_quality_* 重做的「画质」入口（顶栏胶囊）+ 自绘深色底部弹层
    private var qualityEntry: View? = null
    private var qualityChip: TextView? = null
    private var qualitySheet: android.app.Dialog? = null
    private var qualitySheetRoot: View? = null
    // 1.5.64：插帧能力位 —— RIFE-lite（ncnn）native 未接前为 false：弹层「开」置灰 + 「即将支持/未就绪」；
    // 互斥逻辑已预留：interpOn 时超分自动重置为关并禁用超分组。就绪后置 true 并接 interpolate。
    // 1.5.64：插帧能力位 —— PlayerInterp.init（RIFE-v4.6 ncnn）成功后才置 true（后台线程初始化，完成即刷新弹层）
    @Volatile private var interpAvailable: Boolean = true
    /** 1.5.79：插帧入口临时禁用（推理闪退根因修复中）；恢复时改 false */
    private val interpDisabledTemporarily: Boolean = false // 1.5.85：重新放开插帧（native Vulkan 初始化已修：create_gpu_instance/get_gpu_device/set_vulkan_device + pipeline 保护）
    private var interpOn = false // 用户选择（开插帧）
    @Volatile private var interpActive = false // 当前实际生效的插帧（GL 插帧管线在跑）
    private var pendingStartSurface = false
    private var sysBtn: Button? = null
    private var copyBtn: Button? = null
    private var lastErrorDetail: String = ""
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var titleView: TextView
    private lateinit var chipView: TextView
    private lateinit var playBtn: ImageButton
    private lateinit var seekBar: PlayerSeekBar
    private lateinit var timeView: TextView
    private lateinit var downloadBtn: View
    private lateinit var centerOverlay: LinearLayout
    private lateinit var centerProgress: LoadingView // 1.5.38：自绘旋转 Loading
    private lateinit var centerIcon: ImageView
    private lateinit var centerText: TextView
    private lateinit var centerSub: TextView
    private lateinit var retryBtn: Button
    private lateinit var replayBtn: Button
    private lateinit var closeBtn: Button
    private lateinit var audioCard: LinearLayout
    private lateinit var audioTitle: TextView

    // 侧边栏（当前文件夹的视频列表）
    private lateinit var sidebar: View
    private lateinit var sidebarBtn: View
    private lateinit var sideTitle: TextView
    private lateinit var sideClose: View
    private lateinit var sideSearch: EditText
    private lateinit var sideList: LinearLayout
    private lateinit var sideEmpty: TextView
    private lateinit var sideScroll: View
    private var sidebarOpen = false
    private var sideQuery = ""
    private var playlist: List<PlayItem> = emptyList()
    private var playlistIndex = -1

    private var url: String = ""
    private var mime: String = ""
    private var title: String = ""
    private var remotePath: String = ""
    private var localPath: String = "" // 1.5.14：本地缓存文件（非空 → MediaPlayer.setDataSource(path)）

    private var prepared = false
    private var completed = false
    private var errorShown = false
    private var durationMs = 0
    private var controlsVisible = true
    private var wasPlayingOnPause = false
    private var isAudio = false
    private var videoW = 0
    private var videoH = 0
    private var lastAspectLog = "" // 1.5.13：等比适配日志去重
    // 1.5.14：双指缩放（1.0x~4.0x，围绕两指中点）+ 放大后单指平移（限幅在画面边界内）；放大状态双击复位、1x 双击暂停（原行为）
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var baseSx = 1f
    private var baseSy = 1f
    private var baseDx = 0f
    private var baseDy = 0f
    private var showW = 0f
    private var showH = 0f
    private var baseViewW = 0
    private var baseViewH = 0
    private var renderingStarted = false
    private var scrubbingPosMs = -1
    private var lastScrubSeekAt = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var ticker: Runnable? = null
    private var hideRunnable: Runnable? = null
    private var preparedTimeout: Runnable? = null
    private var videoFrameTimeout: Runnable? = null

    private var audioFocusGranted = false
    private var focusRequest: AudioFocusRequest? = null
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    private val gestureDetector by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                // 侧边栏打开时，点画面空白处先收起侧边栏
                if (sidebarOpen) {
                    closeSidebar()
                } else {
                    toggleControls()
                }
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                // 1.5.14：放大后单指拖动平移（限幅在画面边界内）；1x 不处理（不干扰正常操作）
                if (zoom > 1.001f && baseViewW > 0 && baseViewH > 0 && !scaleDetector.isInProgress) {
                    panX -= distanceX
                    panY -= distanceY
                    applyTransform()
                    return true
                }
                return false
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                // 1.5.14：放大状态双击 → 复位缩放（不暂停）；1x 双击 → 暂停/继续（保持原行为）
                if (zoom > 1.001f) {
                    resetZoom()
                    return true
                }
                togglePlayPause()
                return true
            }
        })
    }

    private fun isPlayingSafe(): Boolean {
        return try {
            prepared && !errorShown && isPlayerPlaying()
        } catch (_: Exception) {
            false
        }
    }

    // 1.5.10：底层 = 平台原生 MediaPlayer + TextureView（1.5.6 用 SurfaceView，部分机型 punch-hole 合成把画面遮住——解码/渲染已成功但屏幕看不到；
    // TextureView 由 GPU 合成、在 View 树中（与远程视频 TextureView 显示一致）。MediaPlayer 走的还是平台 HTTP 栈 + 平台硬解：
    // 平台 HTTP 栈读 127.0.0.1 回环流 + 平台硬解 HEVC/H264；不用自写解码器/缓存下载）
    private fun isPlayerPlaying(): Boolean = try {
        mp?.isPlaying == true
    } catch (_: Exception) {
        false
    }

    private fun positionMs(): Int = try {
        mp?.currentPosition ?: 0
    } catch (_: Exception) {
        0
    }

    private fun playerDurationMs(): Int = try {
        mp?.duration ?: 0
    } catch (_: Exception) {
        0
    }

    private fun pausePlayer() {
        try {
            mp?.pause()
        } catch (_: Exception) {
        }
    }

    private fun resumePlayer() {
        try {
            mp?.start()
        } catch (_: Exception) {
        }
    }

    private fun seekPlayerTo(ms: Int) {
        try {
            lastSeekTargetMs = ms.toLong() // 1.5.43（B）：只 seekTo，不重建播放器
            lastSeekAtMs = System.currentTimeMillis() // 1.5.44
            mp?.seekTo(ms)
        } catch (_: Exception) {
        }
    }

    private fun releaseAvPlayer() {
        // 1.5.58：先停播放器超分 GL（释放输入 SurfaceTexture/EGL）
        try {
            playerGl?.stop()
        } catch (_: Exception) {
        }
        playerGl = null
        upscaleActiveLevel = 0
        updateUpscaleBtn()
        val p = mp
        mp = null
        try {
            p?.setOnPreparedListener(null)
            p?.setOnCompletionListener(null)
            p?.setOnErrorListener(null)
            p?.setOnInfoListener(null)
            p?.setOnVideoSizeChangedListener(null)
        } catch (_: Exception) {
        }
        try {
            p?.stop()
        } catch (_: Exception) {
        }
        try {
            p?.reset()
        } catch (_: Exception) {
        }
        try {
            p?.release()
        } catch (_: Exception) {
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 1.5.11：播放器 onCreate/setContentView 全包 try/catch —— 任何异常写 play.log 并优雅退出（不再闪退）
        try {
            createInner(savedInstanceState)
        } catch (t: Throwable) {
            try {
                appendPlayLog("[play] crash in onCreate: ${t.stackTraceToString()}")
            } catch (_: Exception) {
            }
            try {
                android.widget.Toast.makeText(applicationContext, "播放器打开失败，请重试", android.widget.Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
            }
            try {
                finish()
            } catch (_: Exception) {
            }
        }
    }

    private fun createInner(savedInstanceState: Bundle?) {
        try {
            val prevH = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { th, ex ->
                try { appendPlayLogSync("[play] FATAL uncaught thread=${th?.name}: ${ex?.stackTraceToString()}") } catch (_: Throwable) {}
                try { prevH?.uncaughtException(th, ex) } catch (_: Throwable) { android.os.Process.killProcess(android.os.Process.myPid()) }
            }
        } catch (_: Throwable) {}
        super.onCreate(savedInstanceState)
        appendPlayLog("[play] onCreate stage=begin")
        active = this
        runCatching { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_play)
        appendPlayLog("[play] onCreate stage=content ok")
        applyImmersive()

        url = intent?.getStringExtra(EXTRA_URL) ?: ""
        mime = intent?.getStringExtra(EXTRA_MIME) ?: ""
        title = intent?.getStringExtra(EXTRA_TITLE) ?: ""
        remotePath = intent?.getStringExtra(EXTRA_PATH) ?: ""
        localPath = intent?.getStringExtra(EXTRA_LOCAL_PATH) ?: ""
        playlist = parsePlaylist(intent?.getStringExtra(EXTRA_PLAYLIST))
        playlistIndex = intent?.getIntExtra(EXTRA_INDEX, -1) ?: -1
        // 音频/视频判定只看 mime/扩展名（HTTP 流在 onPrepared 时 videoWidth/videoHeight 常常还是 0，不能据此判音频）
        isAudio = mime.startsWith("audio/") || (mime.isEmpty() && isAudioName(title.ifEmpty { url }))

        root = findViewById(R.id.play_root)
        setupHud() // 1.5.71：左上角 HUD（源→输出·fps·模式；isAudio 判定后）
        videoView = findViewById(R.id.play_video)
        appendPlayLog("[play] onCreate stage=videoView ok tex=\${videoView.javaClass.simpleName}")
        topBar = findViewById(R.id.play_top_bar)
        setupQualityEntry() // 1.5.64：播放器「画质」入口（顶栏胶囊 + 自绘底部弹层；超分/插帧互斥）
        bottomBar = findViewById(R.id.play_bottom_bar)
        titleView = findViewById(R.id.play_title)
        chipView = findViewById(R.id.play_chip)
        playBtn = findViewById(R.id.play_btn)
        seekBar = findViewById(R.id.play_seek)
        timeView = findViewById(R.id.play_time)
        downloadBtn = findViewById(R.id.play_download)
        centerOverlay = findViewById(R.id.play_center_overlay)
        centerProgress = findViewById(R.id.play_center_progress) // LoadingView
        centerIcon = findViewById(R.id.play_center_icon)
        centerText = findViewById(R.id.play_center_text)
        centerSub = findViewById(R.id.play_center_sub)
        retryBtn = findViewById(R.id.play_retry)
        replayBtn = findViewById(R.id.play_replay)
        closeBtn = findViewById(R.id.play_close)
        audioCard = findViewById(R.id.play_audio_placeholder)
        audioTitle = findViewById(R.id.play_audio_title)
        sidebar = findViewById(R.id.play_sidebar)
        sidebarBtn = findViewById(R.id.play_sidebar_btn)
        sideTitle = findViewById(R.id.play_side_title)
        sideClose = findViewById(R.id.play_side_close)
        sideSearch = findViewById(R.id.play_side_search)
        sideList = findViewById(R.id.play_side_list)
        sideEmpty = findViewById(R.id.play_side_empty)
        sideScroll = findViewById(R.id.play_side_scroll)

        titleView.text = if (title.isNotEmpty()) title else "正在播放"
        chipView.text = "● 在线播放 · 局域网直连 · 原始画质"
        audioTitle.text = if (title.isNotEmpty()) title else "音频播放"
        timeView.text = "--:-- / --:--"

        // 画面点击显示/隐藏控制；双击暂停
        val touch = View.OnTouchListener { _, ev ->
            // 1.5.14：双指缩放优先；非缩放中把手势给 gestureDetector（单击控制条/双击暂停或复位/放大后单指拖动）
            scaleDetector.onTouchEvent(ev)
            if (!scaleDetector.isInProgress) gestureDetector.onTouchEvent(ev)
            true
        }
        videoView.setOnTouchListener(touch)
        // 1.5.10：TextureView 的 SurfaceTexture → Surface 交给 MediaPlayer（setSurface）；
        // 日志 [play] tex avail 记录宽高/可见性/窗口格式，便于定位“解码成功但屏幕看不到”。
        videoView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                if (isFinishing || isDestroyed) return
                // 1.5.67：先停旧 GL —— 它的 EGL window surface 可能正建在即将被 release 的旧 texSurface 上（否则 EGL_BAD_SURFACE 0x300d / view=0x0）
                val oldGl = playerGl
                if (oldGl != null) {
                    playerGl = null
                    try { oldGl.stop() } catch (_: Exception) {}
                    appendPlayLog("[player] tex recreated → stop old GL before release old surface")
                }
                try {
                    texSurface?.release()
                } catch (_: Exception) {
                }
                val s = Surface(surfaceTexture)
                texSurface = s
                appendPlayLog("[play] tex avail ${width}x$height vis=${videoView.visibility} w=${videoView.width} h=${videoView.height} isShown=${videoView.isShown} surfaceValid=${s.isValid} winFmt=${winFmt()} attached=${videoView.isAttachedToWindow}")
                // 1.5.66/1.5.67：TextureView 的 SurfaceTexture 重建后 texSurface 已换新 → 基于新 Surface 重启 GL 超分/插帧管线
                try {
                    val p = mp
                    if (oldGl != null && p != null && s.isValid && !pendingStartSurface) {
                        appendPlayLog("[player] rebind GL on new surface ${width}x${height}")
                        startUpscaleGl(s, p, if (interpActive) 1 else upscaleLevel.coerceAtLeast(1))
                    }
                } catch (e: Exception) {
                    appendPlayLog("[player] rebind GL on new surface failed: ${e.message}")
                }
                // 1.5.11：只在 startVideo 明确请求（pendingStartSurface，标志位在 startAvPlayer 里一次消费）时由回调启动；
                // 不再用 !prepared 触发（prepare 期间恒 true → 同一 Surface 二次 startAvPlayer → release 掉正在 prepare 的 MediaPlayer → 闪退）
                if (pendingStartSurface && s.isValid) startAvPlayer(s)
            }

            override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                appendPlayLog("[play] tex size changed ${width}x$height vis=${videoView.visibility} isShown=${videoView.isShown} winFmt=${winFmt()}")
            }

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                pendingStartSurface = false
                releaseAvPlayer()
                try {
                    texSurface?.release()
                } catch (_: Exception) {
                }
                texSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {}
        }
        appendPlayLog("[play] onCreate stage=listener ok")
        // 1.5.13：TextureView 等比适配（contain）+ 居中；窗口/旋转/尺寸变化后重算
        videoView.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            applyVideoAspect()
            try { playerGl?.setViewSize(r - l, b - t) } catch (_: Exception) {} // 1.5.69：同步 View 像素尺寸给 GL 兜底
        }
        audioCard.setOnTouchListener(touch)
        root.setOnTouchListener { v, ev ->
            if (v === root) {
                gestureDetector.onTouchEvent(ev)
                true
            } else {
                false
            }
        }

        // 侧边栏宽度：屏宽 38%（≥220dp）；点击视频列表按钮展开/收起
        sidebar.post {
            val w = (resources.displayMetrics.widthPixels * 0.38f).toInt()
                .coerceAtLeast((220 * resources.displayMetrics.density).toInt())
            val lp = sidebar.layoutParams
            lp.width = w
            sidebar.layoutParams = lp
        }
        sidebarBtn.setOnClickListener { toggleSidebar() }
        sideClose.setOnClickListener { closeSidebar() }
        sideSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                sideQuery = (s?.toString() ?: "").trim()
                rebuildSideList()
            }
        })
        rebuildSideList()

        findViewById<View>(R.id.play_back).setOnClickListener { finish() }
        playBtn.setOnClickListener { togglePlayPause() }
        downloadBtn.setOnClickListener { onDownloadClick() }
        retryBtn.setOnClickListener { startVideo() }
        replayBtn.setOnClickListener { replay() }
        closeBtn.setOnClickListener { finish() }
        // 1.5.6：错误层追加「复制错误信息」「用系统播放器打开」（兜底按钮，不是主路径）
        (retryBtn.parent as? android.view.ViewGroup)?.let { actions ->
            copyBtn = Button(this).apply {
                text = "复制错误信息"
                setOnClickListener { copyErrorInfo() }
                visibility = View.GONE
            }
            sysBtn = Button(this).apply {
                text = "用系统播放器打开"
                setOnClickListener { openWithSystemPlayer() }
                visibility = View.GONE
            }
            actions.addView(copyBtn)
            actions.addView(sysBtn)
        }

        seekBar.listener = object : PlayerSeekBar.Listener {
            override fun onScrubStart() {
                showControls()
                cancelAutoHide()
                if (prepared && durationMs > 0) {
                    scrubbingPosMs = positionMs().coerceIn(0, durationMs)
                    updateTimeUI()
                }
            }

            override fun onScrub(fraction: Float) {
                if (!prepared || durationMs <= 0) return
                val pos = (fraction.coerceIn(0f, 1f) * durationMs).toInt()
                scrubbingPosMs = pos
                timeView.text = "${formatTime(pos)} / ${formatTime(durationMs)}"
                // 拖动中节流 seek（约 80ms 一次）：MediaPlayer 会对本地回环流发 Range → fs_dl offset
                val now = System.currentTimeMillis()
                if (now - lastScrubSeekAt >= 80) {
                    lastScrubSeekAt = now
                    seekPlayerTo(pos)
                }
            }

            override fun onScrubEnd(fraction: Float) {
                if (prepared && !errorShown && durationMs > 0) {
                    val pos = (fraction.coerceIn(0f, 1f) * durationMs).toInt().coerceIn(0, durationMs)
                    seekPlayerTo(pos)
                    if (completed && pos < durationMs - 500) {
                        completed = false
                        hideCompleted()
                        resumePlayer()
                    }
                }
                scrubbingPosMs = -1
                updateTimeUI()
                updatePlayButton()
                scheduleAutoHide()
            }
        }

        if (url.isEmpty()) {
            showError("这段视频暂时无法播放", "缺少播放地址")
            return
        }
        Log.d(TAG, "PlayActivity onCreate url=$url mime=$mime title=$title")
        // 1.5.6：诊断日志写 getExternalFilesDir("logs")/play.log（追加、带时间）
        appendPlayLog("[play] open title=$title mime=$mime url=$url isAudio=$isAudio")
        startVideo()
    }

    private fun applyImmersive() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                window.insetsController?.let {
                    it.hide(WindowInsets.Type.systemBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    )
            }
        } catch (e: Exception) {
            Log.w(TAG, "applyImmersive failed", e)
        }
    }

    // ------------------------------------------------------------------ 音频焦点（静音时不占焦点）

    private fun isMuted(): Boolean {
        return try {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun requestAudioFocusIfNeeded() {
        if (audioFocusGranted) return
        if (isMuted()) {
            Log.d(TAG, "PlayActivity: 媒体音量为 0（静音），不申请音频焦点")
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(if (isAudio) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setOnAudioFocusChangeListener { change -> runOnUiThread { onAudioFocusChange(change) } }
                    .build()
                focusRequest = req
                audioFocusGranted = audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                audioFocusGranted = audioManager.requestAudioFocus(
                    { change -> runOnUiThread { onAudioFocusChange(change) } },
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (e: Exception) {
            Log.w(TAG, "requestAudioFocus failed", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        if (!audioFocusGranted && focusRequest == null) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = focusRequest
                if (req != null) audioManager.abandonAudioFocusRequest(req) else audioManager.abandonAudioFocus(null)
            } else {
                audioManager.abandonAudioFocus(null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "abandonAudioFocus failed", e)
        }
        audioFocusGranted = false
        focusRequest = null
    }

    private fun onAudioFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                try {
                    if (isPlayingSafe()) {
                        pausePlayer()
                        updatePlayButton()
                        showControls()
                    }
                } catch (_: Exception) {
                }
            }
            else -> {}
        }
    }

    // ------------------------------------------------------------------ 播放

    /** 开始/重试播放：重建底层平台 MediaPlayer（原生 HTTP 栈 + 平台硬解 HEVC/H264）。 */
    private fun startVideo() {
        cancelPreparedTimeout()
        cancelVideoFrameTimeout()
        // 1.5.14：切换视频/重播 → 重置缩放与平移
        zoom = 1f
        panX = 0f
        panY = 0f
        errorShown = false
        hideError()
        hideCompleted()
        prepared = false
        completed = false
        videoW = 0
        videoH = 0
        renderingStarted = false
        durationMs = 0
        scrubbingPosMs = -1
        lastSeekTargetMs = -1L // 1.5.44：初始加载/切视频重置 seek 抑制目标
        lastSeekAtMs = 0L
        seekBar.setProgressImmediate(0f)
        seekBar.setBufferedFraction(0f)
        timeView.text = "--:-- / --:--"
        audioCard.visibility = View.GONE
        showBuffering("缓冲中…")
        releaseAvPlayer()
        // 首帧/准备超时（被控端未响应 / 流中断等）→ 错误层（人话 + 重试/关闭）
        val to = Runnable {
            if (!prepared && !errorShown) {
                appendPlayLog("[play] prepared timeout 15000ms (no onPrepared) url=$url mime=$mime title=$title")
                showError("这段视频暂时无法播放", "加载超时，请重试或下载到手机")
            }
        }
        preparedTimeout = to
        handler.postDelayed(to, 15_000)
        // 1.5.10：TextureView —— surfaceTexture 可用则包 Surface 直接启动；否则等 onSurfaceTextureAvailable 回调补上
        val st = videoView.surfaceTexture
        val surf: Surface? = texSurface ?: if (st != null && videoView.isAvailable) Surface(st).also { texSurface = it } else null
        if (surf != null && surf.isValid) {
            startAvPlayer(surf)
        } else {
            pendingStartSurface = true
        }
    }

    /**
     * 1.5.58：播放器超分档位 —— SharedPreferences(FlutterSharedPreferences) 的 flutter.yy_player_upscale_level：
     * 0 关 / 1 标准（CAS≈0.35）/ 2 强（CAS≈0.55）。未设置时默认「关」。
     */
    private fun playerUpscaleLevel(): Int {
        return try {
            val sp = getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE)
            val v = sp.all["flutter.yy_player_upscale_level"]
            val lvl = (v as? Number)?.toInt()
            if (lvl != null) lvl.coerceIn(0, 2) else {
                0
            }
        } catch (_: Exception) {
            1
        }
    }

        // ------------------------------------------------------------------ 1.5.64 播放器「画质」入口 + 底部弹层（按设计稿 player_quality_*）

    /** 顶栏最右「✦ 画质 ｜ 档位 chip」胶囊入口（与 48dp 圆形按钮同材质；isAudio 隐藏）。 */
    private fun setupQualityEntry() {
        upscaleLevel = playerUpscaleLevel()
        try {
            val parent = topBar as? android.view.ViewGroup ?: return
            val v = android.view.LayoutInflater.from(this).inflate(R.layout.view_player_quality_entry, parent, false)
            v.setOnClickListener { showQualitySheet() }
            val lp = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                (48 * resources.displayMetrics.density).toInt() + 0
            )
            lp.gravity = android.view.Gravity.CENTER_VERTICAL
            parent.addView(v, lp)
            qualityEntry = v
            qualityChip = v.findViewById(R.id.play_quality_chip)
            v.visibility = if (isAudio) View.GONE else View.VISIBLE
            updateUpscaleBtn()
            // 1.5.64：RIFE-lite native（libplayerinterp.so + assets/rife-v4.6 模型）后台初始化；成功才开放插帧
            appendPlayLog("[player] interp init start (lib=playerinterp, model=assets/rife-v4.6)")
            Thread {
                val ok = try { PlayerInterp.init(applicationContext) } catch (_: Throwable) { false }
                val err = try { PlayerInterp.lastError } catch (_: Throwable) { "" }
                runOnUiThread {
                    // 1.5.66：按用户要求「先启用开关」——interpAvailable 始终为 true（不再等 init 成功）；init 结果只记日志，
                    // 引擎不可用/失败/过慢时由 PlayerInterp.interpolate 返回 <0 → GL 连续失败 3 帧 → onInterpDisabled 自动关插帧回直出
                    interpAvailable = true
                    appendPlayLog("[player] interp init ok=$ok mode=${PlayerInterp.currentMode.ifEmpty { "none" }} (interpAvailable=true 始终可点) err=${if (err.isEmpty()) "-" else err}")
                    updateUpscaleBtn()
                }
            }.apply { isDaemon = true }.start()
        } catch (e: Exception) {
            appendPlayLog("[player] quality entry setup failed: ${e.message}")
        }
    }

    /** 入口 chip / 弹层「当前生效」= 当前**实际**档位（关/直出/标准/强/插帧）。 */
    private fun qualityChipLabel(): String {
        if (interpActive) return "插帧"
        val sel = upscaleLevel
        return when {
            sel <= 0 -> "关"
            upscaleActiveLevel == 0 -> "直出"
            upscaleActiveLevel >= 2 -> "强"
            else -> "标准"
        }
    }

    /** 刷新顶栏入口 chip（文字/紫灰底/无障碍）+ 弹层当前生效与选中态。 */
    private fun updateUpscaleBtn() {
        try {
            val txt = qualityChipLabel()
            val on = interpActive || (upscaleLevel > 0 && upscaleActiveLevel > 0)
            val chip = qualityChip
            if (chip != null) {
                chip.text = txt
                chip.setTextColor(android.graphics.Color.parseColor(if (on) "#E6E1FF" else "#C9D0DD"))
                chip.setBackgroundResource(if (on) R.drawable.bg_player_quality_chip_on else R.drawable.bg_player_quality_chip_off)
            }
            qualityEntry?.contentDescription = "画质，当前 $txt"
        } catch (_: Exception) {
        }
        refreshQualitySheet()
    }

    /** 自绘深色底部弹层（全宽、上圆角 24、#13161E、拖拽条；超分 3 选项 + 插帧 2 选项 + 互斥条 + 实时生效）。 */
    private fun showQualitySheet() {
        if (qualitySheet?.isShowing == true) return
        try {
            val content = android.view.LayoutInflater.from(this).inflate(R.layout.view_player_quality_sheet, null, false)
            val dlg = android.app.Dialog(this)
            dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            dlg.setContentView(content)
            dlg.setCanceledOnTouchOutside(true)
            dlg.window?.let { w ->
                w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                w.setLayout(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT
                )
                w.setGravity(android.view.Gravity.BOTTOM)
                w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                val lp = w.attributes
                lp.dimAmount = 0.45f
                w.attributes = lp
                // 1.5.64 P1：slide-up 动画（200ms 进 / 180ms 出，res/anim/player_sheet_in|out.xml）
                try {
                    w.setWindowAnimations(R.style.PlayerQualitySheetAnim)
                } catch (_: Exception) {
                }
            }
            qualitySheetRoot = content
            applyNarrowLayout(content) // 1.5.64 P1：竖屏/窄屏（<600dp）两面板纵向堆叠
            content.findViewById<View>(R.id.play_quality_close).setOnClickListener { dlg.dismiss() }
            // 超分 0/1/2：选中即实时生效（沿用 applyUpscaleLevel），弹层保持打开
            content.findViewById<View>(R.id.play_quality_sup_0).setOnClickListener {
                if (interpOn) return@setOnClickListener
                applyUpscaleLevel(0)
            }
            content.findViewById<View>(R.id.play_quality_sup_1).setOnClickListener {
                if (interpOn) return@setOnClickListener
                applyUpscaleLevel(1)
            }
            content.findViewById<View>(R.id.play_quality_sup_2).setOnClickListener {
                if (interpOn) return@setOnClickListener
                applyUpscaleLevel(2)
            }
            // 插帧 关
            content.findViewById<View>(R.id.play_quality_interp_0).setOnClickListener {
                if (interpOn) applyInterp(false)
            }
            // 1.5.66：插帧「开」始终可点（不再按 interpAvailable 拦截）→ 超分自动重置为关（互斥）
            content.findViewById<View>(R.id.play_quality_interp_1).setOnClickListener {
                if (!interpOn) applyInterp(true)
            }
            dlg.setOnDismissListener {
                qualitySheet = null
                qualitySheetRoot = null
                updateUpscaleBtn()
            }
            qualitySheet = dlg
            refreshQualitySheet()
            dlg.show()
        } catch (e: Exception) {
            appendPlayLog("[player] quality sheet failed: ${e.message}")
        }
    }

    /** 1.5.64 P1：窄屏/竖屏（屏宽 <600dp 或竖屏）→ 超分/插帧两面板纵向堆叠，宽不超屏。 */
    private fun applyNarrowLayout(content: View) {
        try {
            val dm = resources.displayMetrics
            val portrait = dm.widthPixels < dm.heightPixels
            val widthDp = dm.widthPixels / dm.density
            if (!(portrait || widthDp < 600f)) return
            val panels = content.findViewById<LinearLayout>(R.id.play_quality_panels) ?: return
            val sup = content.findViewById<View>(R.id.play_quality_sup_panel) ?: return
            val interp = content.findViewById<View>(R.id.play_quality_interp_panel) ?: return
            panels.orientation = LinearLayout.VERTICAL
            val lpSup = sup.layoutParams as LinearLayout.LayoutParams
            lpSup.width = LinearLayout.LayoutParams.MATCH_PARENT
            lpSup.weight = 0f
            lpSup.height = LinearLayout.LayoutParams.WRAP_CONTENT
            sup.layoutParams = lpSup
            val lpInt = interp.layoutParams as LinearLayout.LayoutParams
            lpInt.width = LinearLayout.LayoutParams.MATCH_PARENT
            lpInt.weight = 0f
            lpInt.height = LinearLayout.LayoutParams.WRAP_CONTENT
            lpInt.marginStart = 0
            lpInt.topMargin = (10 * dm.density).toInt()
            interp.layoutParams = lpInt
        } catch (_: Exception) {
        }
    }

    /** 弹层状态刷新：超分选项选中/禁用、插帧选项选中/禁用、当前生效 chip、互斥提示条。 */
    private fun refreshQualitySheet() {
        val root = qualitySheetRoot ?: return
        try {
            root.findViewById<TextView>(R.id.play_quality_current_chip)?.text = "当前生效 · ${qualityChipLabel()}"
            val supEnabled = !interpOn
            val supCardIds = intArrayOf(R.id.play_quality_sup_0, R.id.play_quality_sup_1, R.id.play_quality_sup_2)
            val supDotIds = intArrayOf(R.id.play_quality_sup_0_dot, R.id.play_quality_sup_1_dot, R.id.play_quality_sup_2_dot)
            val supTitleIds = intArrayOf(R.id.play_quality_sup_0_title, R.id.play_quality_sup_1_title, R.id.play_quality_sup_2_title)
            val supSubIds = intArrayOf(R.id.play_quality_sup_0_sub, R.id.play_quality_sup_1_sub, R.id.play_quality_sup_2_sub)
            for (i in 0..2) {
                val card = root.findViewById<View>(supCardIds[i]) ?: continue
                val selected = upscaleLevel == i
                card.background = getDrawable(
                    when {
                        !supEnabled -> R.drawable.bg_player_opt_disabled
                        selected -> R.drawable.bg_player_opt_selected
                        else -> R.drawable.bg_player_opt_normal
                    }
                )
                card.alpha = if (supEnabled) 1f else 0.55f
                root.findViewById<View>(supDotIds[i])?.background =
                    getDrawable(if (selected && supEnabled) R.drawable.bg_player_radio_on else R.drawable.bg_player_radio_off)
                root.findViewById<TextView>(supTitleIds[i])?.setTextColor(
                    android.graphics.Color.parseColor(if (supEnabled) "#F4F6FB" else "#6E7484")
                )
                root.findViewById<TextView>(supSubIds[i])?.setTextColor(
                    android.graphics.Color.parseColor(if (supEnabled) "#8B93A8" else "#565C6B")
                )
            }
            // 插帧：关 / 开
            val iOff = root.findViewById<View>(R.id.play_quality_interp_0)
            val iOn = root.findViewById<View>(R.id.play_quality_interp_1)
            val selOff = !interpOn
            if (iOff != null) {
                iOff.background = getDrawable(if (selOff) R.drawable.bg_player_opt_selected else R.drawable.bg_player_opt_normal)
                root.findViewById<View>(R.id.play_quality_interp_0_dot)?.background =
                    getDrawable(if (selOff) R.drawable.bg_player_radio_on else R.drawable.bg_player_radio_off)
            }
            val onEnabled = true // 1.5.85：重新放开插帧「开」可点
            if (iOn != null) {
                iOn.isClickable = true // 1.5.85：重新放开
                iOn.background = getDrawable(
                    when {
                        !onEnabled -> R.drawable.bg_player_opt_disabled
                        interpOn -> R.drawable.bg_player_opt_selected
                        else -> R.drawable.bg_player_opt_normal
                    }
                )
                iOn.alpha = if (onEnabled) 1f else 0.55f
                root.findViewById<View>(R.id.play_quality_interp_1_dot)?.background =
                    getDrawable(if (interpOn) R.drawable.bg_player_radio_on else R.drawable.bg_player_radio_off)
                root.findViewById<TextView>(R.id.play_quality_interp_1_title)?.setTextColor(
                    android.graphics.Color.parseColor(if (onEnabled) "#F4F6FB" else "#6E7484")
                )
            }
            root.findViewById<View>(R.id.play_quality_interp_not_ready)?.visibility = View.GONE // 1.5.67：始终隐藏「未就绪」
            // 1.5.79：插帧暂禁用 —— 标签显示「暂不可用」
            root.findViewById<View>(R.id.play_quality_interp_soon)?.visibility = View.GONE // 1.5.85：不再显示「暂不可用」
            // 面板小字
            val supNote = root.findViewById<TextView>(R.id.play_quality_sup_note)
            if (supNote != null) {
                if (interpOn) {
                    supNote.text = "已自动重置为「关」（与插帧互斥）"
                    supNote.setTextColor(android.graphics.Color.parseColor("#FFFFD49A"))
                    supNote.visibility = View.VISIBLE
                } else {
                    supNote.visibility = View.GONE
                }
            }
            root.findViewById<TextView>(R.id.play_quality_interp_note)?.text = "插帧（整帧 RIFE 推理，较慢会显示耗时）" // 1.5.85 诚实文案
            // 互斥提示条
            root.findViewById<TextView>(R.id.play_quality_mutex_text)?.text =
                if (interpOn) "已开启插帧：超分已自动关闭（只能开一个）· 关闭插帧后可重新选择超分"
                else "超分与插帧互斥，只能开启其中一个 · 开启插帧时超分会自动重置为「关」"
        } catch (_: Exception) {
        }
    }

    /** 1.5.64：插帧持久化（flutter.yy_player_interp，bool）。 */
    private fun savePlayerInterp(v: Boolean) {
        try {
            getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE).edit()
                .putBoolean("flutter.yy_player_interp", v).apply()
        } catch (_: Exception) {
        }
    }

    private fun playerInterpPref(): Boolean {
        return try {
            getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE).getBoolean("flutter.yy_player_interp", false)
        } catch (_: Exception) {
            false
        }
    }

    /** 1.5.64：实时开关插帧（与超分互斥；不 seek/不重起播；HDR/10bit、音频拒绝）。 */
    private fun applyInterp(on: Boolean) {
        if (on) {
            // 1.5.79：止血 —— 插帧入口暂禁用（推理闪退根因修复前不进入插帧 GL/推理路径）；修复后把 interpDisabledTemporarily 改 false
            if (interpDisabledTemporarily) {
                appendPlayLog("[player] interp disabled (temporarily): pending fix")
                try { Toast.makeText(this, "插帧暂不可用，正在修复", Toast.LENGTH_SHORT).show() } catch (_: Exception) {}
                return
            }
            // 1.5.71：init 成功（CPU/Vulkan 任一）都允许开插帧；只有 init 失败（mode 空）才拒绝并提示
            if (PlayerInterp.currentMode.isEmpty()) {
                appendPlayLog("[player] interp on rejected: mode=none (init failed/not ready)")
                try { Toast.makeText(this, "插帧暂不可用（引擎未初始化）", Toast.LENGTH_SHORT).show() } catch (_: Exception) {}
                return
            }
            val p = mp
            val out = texSurface
            if (p == null || out == null || !out.isValid) {
                interpOn = false
                interpActive = false
                appendPlayLog("[player] interp on saved only (no active player/surface)")
                savePlayerInterp(true)
                updateUpscaleBtn()
                return
            }
            val hdr = try { p.isHdrOr10Bit() } catch (_: Exception) { false }
            if (isAudio || hdr) {
                interpOn = false
                interpActive = false
                appendPlayLog("[player] interp on rejected: audio=$isAudio hdr=$hdr（直出）")
                updateUpscaleBtn()
                return
            }
            interpOn = true
            interpActive = true
            savePlayerInterp(true)
            savePlayerUpscaleLevel(0) // 互斥：超分自动重置为关
            upscaleLevel = 0
            upscaleActiveLevel = 0
            // 停当前 GL/超分 → 切直出 → 以插帧模式重新起 GL（输入 Surface 就绪后切播放器表面）
            val old = playerGl
            playerGl = null
            try { old?.stop() } catch (_: Exception) {}
            try { p.setSurface(out) } catch (_: Exception) {}
            startUpscaleGl(out, p, 1)
            appendPlayLog("[player] interp on (mode=${PlayerInterp.currentMode}) 互斥：超分自动重置为关")
            if (PlayerInterp.currentMode == "cpu") {
                // 1.5.74：Vulkan 不可用/上次崩溃 → CPU 兜底，明确告诉用户“GPU/Vulkan 不可用，CPU 模式较慢”
                try { Toast.makeText(this, "插帧：GPU/Vulkan 不可用，使用 CPU 模式（较慢，过慢会自动关闭）", Toast.LENGTH_LONG).show() } catch (_: Exception) {}
            }
        } else {
            if (!interpOn && !interpActive) return
            interpOn = false
            interpActive = false
            savePlayerInterp(false)
            val p = mp
            val out = texSurface
            val old = playerGl
            playerGl = null
            try { old?.stop() } catch (_: Exception) {}
            if (p != null && out != null && out.isValid) {
                try { p.setSurface(out) } catch (_: Exception) {}
            }
            upscaleActiveLevel = 0
            appendPlayLog("[player] interp off → direct")
        }
        updateUpscaleBtn()
    }
    private fun savePlayerUpscaleLevel(lvl: Int) {
        try {
            // Dart shared_preferences 的 int 在 Android 侧存为 Long（key 带 flutter. 前缀）；写 Long 以兼容 Dart getInt 读取
            getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE).edit()
                .putLong("flutter.yy_player_upscale_level", lvl.toLong()).apply()
        } catch (_: Exception) {
        }
    }

    /** 起播：按持久化档位决定直出/GL 超分（HDR/10bit、音频、关档 → 直出）。 */
    private fun applyUpscaleAtStart(player: ExoMpCompat, surface: android.view.Surface) {
        val lvl = playerUpscaleLevel()
        upscaleLevel = lvl
        val hdr = try {
            player.isHdrOr10Bit()
        } catch (_: Exception) {
            false
        }
        // 1.5.64：起播优先看插帧持久化（与超分互斥；HDR/10bit、音频不插帧）
        // 1.5.71：CPU 模式（RIFE 追不上 60fps）不自动开插帧；只有 Vulkan 模式才自动启用
        // 1.5.71：init 成功（CPU 或 Vulkan 任一模式）即可开插帧；只有 init 失败（mode 空）才不启用
        // 1.5.85：重新放开起播自动插帧（按 pref / 非音频 / 非 HDR；init 成功任一模式即可）
        val wantInterp = playerInterpPref() && !isAudio && !hdr && PlayerInterp.currentMode.isNotEmpty()
        if (wantInterp) {
            interpOn = true
            interpActive = true
            upscaleLevel = 0
        }
        if (isAudio || hdr) {
            interpOn = false
            interpActive = false
        }
        if (isAudio || (!interpActive && (lvl <= 0 || hdr))) {
            upscaleActiveLevel = 0
            appendPlayLog("[player] upscale off level=$lvl hdr=$hdr audio=$isAudio interp=$interpActive → direct")
            player.setSurface(surface)
        } else {
            startUpscaleGl(surface, player, if (interpActive) 1 else lvl)
        }
        updateUpscaleBtn()
    }

    /** 创建/启动 GL 超分管线（输出到 TextureView Surface；输入 Surface 就绪后把播放器输出切到 GL）。 */
    private fun startUpscaleGl(out: android.view.Surface, player: ExoMpCompat, lvl: Int) {
        try {
            playerGl?.stop()
        } catch (_: Exception) {
        }
        // 1.5.75：先释放 ExoPlayer 对 out（TextureView Surface）的占用，否则 GL 再对 out 建 EGL window surface 会两个 producer 抢同一 BufferQueue
        // → eglSwapBuffers EGL_BAD_SURFACE(0x300d)/query 0x0（1.5.74 日志）。之后由 onInputSurfaceReady → setSurface(inSurf) 接回。
        try {
            player.setSurface(null)
            appendPlayLog("[player] gl start: player.setSurface(null) detach out producer → free EGL window surface target")
        } catch (e: Exception) {
            appendPlayLog("[player] gl start: setSurface(null) failed: ${e.message}")
        }
        val gl = PlayerUpscaleGl(out, lvl)
        gl.setVideoSize(videoW, videoH)
        gl.setViewSize(videoView.width, videoView.height) // 1.5.69：eglQuerySurface 返回 0x0 时的 View 像素兜底
        // 1.5.70：GL 线程关键日志（每秒 gl status / upscale fps / interp infer / gl failed / swap fail / rebuild / mode）同时写进 play.log
        gl.logSink = { msg -> runOnUiThread { try { appendPlayLog(msg) } catch (_: Exception) {} } }
        // 1.5.72：插帧步骤同步落盘（GL 线程直接同步写 play.log，native 崩溃前必已落盘）
        gl.traceSink = { msg -> try { appendPlayLogSync(msg) } catch (_: Throwable) {} }
        // 1.5.64：插帧模式（与超分互斥：interpActive=true 时 level 无效、走插帧管线）
        gl.interpEnabled = interpActive
        gl.onInterpDisabled = { reason ->
            runOnUiThread {
                if (playerGl === gl) {
                    appendPlayLog("[player] interp auto-off: $reason")
                    interpOn = false
                    interpActive = false
                    savePlayerInterp(false)
                    playerGl = null
                    try { gl.stop() } catch (_: Exception) {}
                    try { player.setSurface(out) } catch (_: Exception) {}
                    updateUpscaleBtn()
                }
            }
        }
        playerGl = gl
        upscaleActiveLevel = if (interpActive) 0 else lvl
        gl.onInputSurfaceReady = { inSurf ->
            runOnUiThread {
                if (mp === player && playerGl === gl && inSurf.isValid) {
                    try {
                        player.setSurface(inSurf)
                        appendPlayLog("[player] upscale level=$lvl on (gl → ${videoView.width}x${videoView.height}) live setSurface(inSurf) valid=${inSurf.isValid} interp=$interpActive")
                    } catch (e: Exception) {
                        appendPlayLog("[player] setSurface(inSurf) failed: ${e.message}")
                    }
                }
            }
        }
        gl.onGlFailed = { msg ->
            runOnUiThread {
                if (playerGl === gl) {
                    playerGl = null
                    upscaleActiveLevel = 0
                    appendPlayLog("[player] upscale gl failed → direct (实际档位=直出): $msg")
                    try {
                        gl.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        player.setSurface(out)
                    } catch (_: Exception) {
                    }
                    updateUpscaleBtn()
                }
            }
        }
        gl.start()
        updateUpscaleBtn()
    }

    /** 播放中实时切换档位（不 seek、不重起播、不动音画同步；持久化到 flutter.yy_player_upscale_level）。 */
    private fun applyUpscaleLevel(lvl: Int) {
        val nv = lvl.coerceIn(0, 2)
        upscaleLevel = nv
        savePlayerUpscaleLevel(nv)
        // 1.5.64：互斥 —— 开超分（标准/强）自动关插帧
        if (interpActive && nv > 0) {
            interpOn = false
            interpActive = false
            savePlayerInterp(false)
            appendPlayLog("[player] interp off (mutex: 超分=$nv on)")
        }
        val p = mp
        val out = texSurface
        if (p == null || out == null || !out.isValid) {
            upscaleActiveLevel = 0
            appendPlayLog("[player] upscale level=$nv saved (no active player/surface yet)")
            updateUpscaleBtn()
            return
        }
        val hdr = try {
            p.isHdrOr10Bit()
        } catch (_: Exception) {
            false
        }
        if (isAudio || hdr) {
            upscaleActiveLevel = 0
            appendPlayLog("[player] upscale level=$nv ignored → direct (audio=$isAudio hdr=$hdr)")
            updateUpscaleBtn()
            return
        }
        if (nv == 0) {
            // 关：立即切回直出（ExoPlayer setSurface 切到 TextureView Surface，不 seek、不重起播）
            val gl = playerGl
            playerGl = null
            upscaleActiveLevel = 0
            try {
                gl?.stop()
            } catch (_: Exception) {
            }
            try {
                p.setSurface(out)
            } catch (_: Exception) {
            }
            appendPlayLog("[player] upscale level=0 → direct (live switch)")
        } else {
            val cur = playerGl
            if (cur != null) {
                // GL 已在跑：1↔2 只改档位 → glLoop 下一帧读 level → uSharpen 0.35/0.55 即时切换（不重建、不切表面）
                cur.interpEnabled = false // 1.5.64：若原来在插帧模式 → 切回超分路径
                cur.level = nv
                upscaleActiveLevel = nv
                appendPlayLog("[player] upscale level=$nv (live sharpen=${if (nv >= 2) "0.55" else "0.35"})")
            } else {
                // 直出 → 超分：新建 GL 管线（输入 Surface 就绪后把播放器输出切过去）
                startUpscaleGl(out, p, nv)
                appendPlayLog("[player] upscale level=$nv live switch → gl starting")
            }
        }
        updateUpscaleBtn()
    }

    /** 1.5.10：用平台原生 MediaPlayer 播放（setDataSource(url) 走平台 HTTP 栈；setSurface(TextureView 的 Surface)；prepareAsync）。 */
    private fun startAvPlayer(surface: android.view.Surface) {
        pendingStartSurface = false
        // 1.5.11：已有 MediaPlayer 在 starting/preparing/playing → 忽略重复启动（防止 release 掉正在 prepare 的 MediaPlayer → 闪退）
        if (mp != null) {
            appendPlayLog("[play] startAvPlayer skip: mp already exists (starting/preparing/playing)")
            return
        }
        if (!surface.isValid) {
            appendPlayLog("[play] startAvPlayer skip: surface invalid")
            return
        }
        releaseAvPlayer()
        try {
            val player = ExoMpCompat(this) // 1.5.46：ExoPlayer（Media3）+ SimpleCache + CacheDataSource
            try {
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(if (isAudio) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
            } catch (_: Exception) {
            }
            player.setOnPreparedListener { p ->
                if (mp !== p) return@setOnPreparedListener
                runOnUiThread {
                    if (mp !== p || errorShown) return@runOnUiThread
                    videoW = p.videoWidth
                    videoH = p.videoHeight
                    prepared = true
                    lastSeekTargetMs = -1L // 1.5.44：prepared 后清除 seek 抑制，后续网络缓冲必显示 LoadingView
                    lastSeekAtMs = 0L
                    cancelPreparedTimeout()
                    hideBuffering()
                    durationMs = p.duration.coerceAtLeast(0)
                    appendPlayLog("[play] mp prepared duration=$durationMs video=${p.videoWidth}x${p.videoHeight} mime=$mime isAudio=$isAudio")
                    updateTimeUI()
                    // 音频/视频只看 mime/扩展名（HTTP 流 onPrepared 时 videoWidth 可能仍为 0，不能据此判音频）
                    audioCard.visibility = if (isAudio) View.VISIBLE else View.GONE
                    // 1.5.13：按视频宽高比等比适配（不拉伸）+ 竖屏视频切竖屏方向
                    applyOrientationForVideo()
                    videoView.post { applyVideoAspect() }
                    requestAudioFocusIfNeeded()
                    try {
                        p.start()
                    } catch (e: Exception) {
                        appendPlayLog("[play] mp start failed: $e")
                        showError("这段视频暂时无法播放", "播放器启动失败，请重试或下载到手机")
                        return@runOnUiThread
                    }
                    updatePlayButton()
                    startTicker()
                    showControls()
                    scheduleAutoHide()
                    if (!isAudio) scheduleVideoFrameTimeout()
                }
            }
            player.setOnVideoSizeChangedListener { _, w, h ->
                appendPlayLog("[play] video size ${w}x${h}")
                runOnUiThread { if (mp === player) onVideoSizeChanged(w, h) }
            }
            player.setOnInfoListener { _, what, _ ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> if (!errorShown && !completed) runOnUiThread {
                        // 1.5.43（B）/1.5.44：只有“近期（≤1200ms）用户 seek 且目标落在已缓存前缀内”才抑制缓冲层（不转圈）；
                        // 首次加载/网络缓冲/seek 到未缓存区一律 showBuffering（LoadingView 可见 + 旋转），且不因统计 hasData/过期判断隐藏
                        val tgt = lastSeekTargetMs
                        val dur: Long = if (durationMs > 0) durationMs.toLong() else 0L
                        val total = PlayProgressBus.totalBytes
                        val cached = maxOf(PlayProgressBus.bufferedBytes, PlayProgressBus.preloadBytes)
                        val recent = System.currentTimeMillis() - lastSeekAtMs <= 1200L
                        val covered = recent && tgt >= 0 && dur > 0 && total > 0 && cached > 0 &&
                            tgt.toFloat() / dur.toFloat() <= (cached.toFloat() / total.toFloat()) + 0.005f
                        lastSeekTargetMs = -1L // 一次性消费：陈旧目标绝不抑制后续网络缓冲
                        seekBufferPending = true // 1.5.45
                        handler.removeCallbacks(pendingSeekBufferShow)
                        if (!covered) {
                            showBuffering("缓冲中…")
                        } else {
                            // 1.5.45：已缓存 seek 不立刻闪圈；1.2s 后仍在缓冲则显示（避免真卡住时完全无反馈）
                            handler.postDelayed(pendingSeekBufferShow, 1200)
                        }
                    }
                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> runOnUiThread {
                        lastSeekTargetMs = -1L // 1.5.43（B）
                        lastSeekAtMs = 0L // 1.5.44
                        seekBufferPending = false // 1.5.45
                        handler.removeCallbacks(pendingSeekBufferShow)
                        hideBuffering()
                    }
                    MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                        appendPlayLog("[play] VIDEO_RENDERING_START")
                        runOnUiThread { if (mp === player) onVideoRenderingStart() }
                    }
                }
                true
            }
            player.setOnCompletionListener { p ->
                runOnUiThread {
                    if (mp !== p) return@runOnUiThread
                    appendPlayLog("[play] mp completed")
                    completed = true
                    hideBuffering()
                    updatePlayButton()
                    stopTicker()
                    showCompleted()
                }
            }
            player.setOnErrorListener { _, what, extra ->
                appendPlayLog("[play] error what=$what extra=$extra url=$url")
                runOnUiThread { if (mp === player) onPlayerError(what, extra) }
                true
            }
            mp = player
            // 1.5.14：缓存命中 → 本地文件（MediaPlayer.setDataSource(path)，平台硬解；不走 HTTP 回环）；否则回环 URL 流式
            val src = localPath
            if (src.isNotEmpty() && java.io.File(src).exists()) {
                val f = java.io.File(src)
                appendPlayLog("[play] mp setDataSource localPath=$src size=${f.length()} mime=$mime title=$title isAudio=$isAudio")
                player.setDataSource(src)
            } else {
                player.setDataSource(url)
                appendPlayLog("[play] mp setDataSource/prepareAsync url=$url mime=$mime title=$title isAudio=$isAudio")
            }
            // 1.5.61：起播时按当前档位（播放器内「超分」按钮 / 持久化 yy_player_upscale_level）决定显示路径；
            // 播放中切换由 applyUpscaleLevel() 实时完成（不 seek、不重起播）。HDR/10bit、音频、关档 → 直出 TextureView Surface。
            applyUpscaleAtStart(player, surface)
            player.prepareAsync()
        } catch (e: Exception) {
            appendPlayLog("[play] mp start/prepareAsync exception: $e")
            Log.e(TAG, "[play] startAvPlayer(mp) failed url=$url", e)
            showError("这段视频暂时无法播放", "播放器启动失败（可能是格式不支持），请重试或用系统播放器打开")
        }
    }

    private fun replay() {
        if (errorShown) {
            startVideo()
            return
        }
        completed = false
        hideCompleted()
        if (mp == null) {
            startVideo()
            return
        }
        seekPlayerTo(0)
        resumePlayer()
        updatePlayButton()
        startTicker()
        showControls()
        scheduleAutoHide()
    }

    private fun togglePlayPause() {
        if (errorShown) {
            return
        }
        if (!prepared) return
        try {
            if (completed) {
                replay()
                return
            }
            if (isPlayerPlaying()) {
                pausePlayer()
            } else {
                resumePlayer()
                startTicker()
            }
        } catch (e: Exception) {
            Log.w(TAG, "togglePlayPause failed", e)
        }
        updatePlayButton()
        showControls()
        scheduleAutoHide()
    }

    /** 「下载到手机」：通知 Flutter 侧走 fs_dl 下载到 shared/（内置播放器不退出，继续播放）。 */
    private fun onDownloadClick() {
        if (remotePath.isEmpty()) {
            Toast.makeText(this, "请返回列表后下载", Toast.LENGTH_SHORT).show()
            return
        }
        val ok = MainActivity.instance?.requestDownload(title, remotePath) ?: false
        Toast.makeText(this, if (ok) "已开始下载到手机" else "暂时无法下载，请返回列表重试", Toast.LENGTH_SHORT).show()
        showControls()
        scheduleAutoHide()
    }

    // ------------------------------------------------------------------ 侧边栏：当前文件夹的视频列表（搜索 / 点击切换播放）

    private fun parsePlaylist(json: String?): List<PlayItem> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            val out = ArrayList<PlayItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "")
                val path = o.optString("path", "")
                val size = o.optLong("size", 0L)
                if (name.isEmpty() && path.isEmpty()) continue
                out.add(PlayItem(name.ifEmpty { path.substringAfterLast('/') }, path, size))
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "parsePlaylist failed", e)
            emptyList()
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return ""
        val kb = 1024.0
        val mb = kb * 1024
        val gb = mb * 1024
        return when {
            bytes >= gb -> String.format(Locale.US, "%.1f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    private fun isAudioName(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot < 0) return false
        return name.substring(dot + 1).lowercase(Locale.ROOT) in setOf("mp3", "m4a", "wav", "flac", "aac", "ogg", "opus", "wma")
    }

    private fun toggleSidebar() {
        if (sidebarOpen) closeSidebar() else openSidebar()
    }

    private fun openSidebar() {
        if (sidebarOpen) return
        sidebarOpen = true
        showControls()
        rebuildSideList()
        val w = if (sidebar.width > 0) sidebar.width else (resources.displayMetrics.widthPixels * 38 / 100)
        sidebar.translationX = w.toFloat()
        sidebar.visibility = View.VISIBLE
        sidebar.animate().translationX(0f).setDuration(200).start()
        cancelAutoHide()
    }

    private fun closeSidebar() {
        if (!sidebarOpen) return
        sidebarOpen = false
        val w = if (sidebar.width > 0) sidebar.width else (resources.displayMetrics.widthPixels * 38 / 100)
        sidebar.animate().translationX(w.toFloat()).setDuration(160).withEndAction {
            if (!sidebarOpen) sidebar.visibility = View.GONE
        }.start()
        scheduleAutoHide()
    }

    /** 点击侧边栏列表项：当前项只收起侧边栏；其它项把选中 path 作为结果返回 Flutter（Flutter 重新起流后再调 playStream）。 */
    private fun onSideItemClick(item: PlayItem) {
        if (item.path == remotePath) {
            closeSidebar()
            return
        }
        Log.d(TAG, "side select path=${item.path}")
        val res = Intent().apply {
            putExtra(EXTRA_SELECTED_PATH, item.path)
            putExtra(EXTRA_SELECTED_NAME, item.name)
        }
        setResult(RESULT_OK, res)
        finish()
    }

    /** 重新渲染列表：搜索（按文件名包含，不区分大小写）实时过滤；无结果/空列表给出提示；当前项高亮 +「正在播放」。 */
    private fun rebuildSideList() {
        sideTitle.text = "当前文件夹 · ${playlist.size} 个视频"
        val q = sideQuery.lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) playlist else playlist.filter { it.name.lowercase(Locale.ROOT).contains(q) }
        sideList.removeAllViews()
        val empty = filtered.isEmpty()
        sideEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        sideScroll.visibility = if (empty) View.GONE else View.VISIBLE
        if (empty) {
            sideEmpty.text = if (playlist.isEmpty()) "此文件夹没有其它视频" else "没有匹配的视频"
            return
        }
        for (item in filtered) {
            val row = layoutInflater.inflate(R.layout.item_play_side, sideList, false)
            val icon = row.findViewById<ImageView>(R.id.side_item_icon)
            val name = row.findViewById<TextView>(R.id.side_item_name)
            val sizeV = row.findViewById<TextView>(R.id.side_item_size)
            val mark = row.findViewById<TextView>(R.id.side_item_mark)
            val isCurrent = item.path == remotePath
            name.text = item.name
            val sizeText = formatSize(item.size)
            sizeV.text = sizeText
            sizeV.visibility = if (sizeText.isEmpty()) View.GONE else View.VISIBLE
            mark.visibility = if (isCurrent) View.VISIBLE else View.GONE
            icon.setImageResource(if (isAudioName(item.name)) R.drawable.ic_player_audio else R.drawable.ic_player_video)
            row.setBackgroundResource(if (isCurrent) R.drawable.bg_player_item_active else R.drawable.bg_player_item_normal)
            name.setTextColor(if (isCurrent) 0xFFB3A7FF.toInt() else 0xFFF4F6FB.toInt())
            row.setOnClickListener { onSideItemClick(item) }
            sideList.addView(row)
        }
    }

    // ------------------------------------------------------------------ 控制层显示/隐藏（3 秒自动隐藏）

    private fun showControls() {
        controlsVisible = true
        topBar.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        cancelAutoHide()
    }

    private fun hideControls() {
        controlsVisible = false
        topBar.visibility = View.INVISIBLE
        bottomBar.visibility = View.INVISIBLE
        cancelAutoHide()
    }

    private fun toggleControls() {
        if (controlsVisible) hideControls() else {
            showControls()
            scheduleAutoHide()
        }
    }

    private fun cancelAutoHide() {
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = null
    }

    private fun scheduleAutoHide() {
        cancelAutoHide()
        if (!prepared || errorShown || completed) return
        val r = Runnable {
            if (prepared && !errorShown && !completed && controlsVisible && !sidebarOpen && isPlayingSafe()) {
                hideControls()
            }
        }
        hideRunnable = r
        handler.postDelayed(r, 3_000)
    }

    private fun updatePlayButton() {
        try {
            val playing = isPlayingSafe()
            playBtn.setImageResource(if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play)
            playBtn.contentDescription = if (playing) "暂停" else "播放"
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ 覆盖层（缓冲 / 错误 / 完成）

    /** 视频尺寸回调（HTTP 流常见：onPrepared 时 videoWidth=0，尺寸稍后才到）：收起音频占位、取消无画面超时、记日志。 */
    private fun onVideoSizeChanged(w: Int, h: Int) {
        videoW = w
        videoH = h
        playerGl?.setVideoSize(w, h) // 1.5.58：超分 GL 的视频源尺寸（letterbox / Lanczos 判定）
        audioCard.visibility = View.GONE
        cancelVideoFrameTimeout()
        // 1.5.13：竖屏视频（h>w）→ 切竖屏；横屏视频保持横屏；拿到尺寸后重新等比适配（先在 post 里等 layout 完成）
        // 1.5.14：新视频/尺寸变化 → 重置缩放
        zoom = 1f
        panX = 0f
        panY = 0f
        applyOrientationForVideo()
        videoView.post { applyVideoAspect() }
        Log.d(TAG, "onVideoSizeChanged ${w}x${h}")
    }

    /**
     * 1.5.13：TextureView 等比适配（contain）—— 横屏/竖屏视频都不拉伸，scale=min(viewW/vw, viewH/vh) 居中留黑边。
     * TextureView 默认把视频缓冲拉伸铺满整个 view（viewW x viewH），所以 setTransform 需再做 sx=showW/viewW、sy=showH/viewH，
     * 并平移 (viewW-showW)/2,(viewH-showH)/2 居中；窗口/方向/尺寸变化（addOnLayoutChangeListener / onConfigurationChanged）重算。
     */
    private fun applyVideoAspect() {
        val vw = videoW
        val vh = videoH
        val viewW = videoView.width
        val viewH = videoView.height
        if (vw <= 0 || vh <= 0 || viewW <= 0 || viewH <= 0) return
        // 1.5.58：播放器超分开启时 GL 已按 view 尺寸做 letterbox 输出 → 基准矩阵取单位（不再叠加 contain 缩放），仅保留 zoom/pan
        if (playerGl != null) {
            showW = viewW.toFloat()
            showH = viewH.toFloat()
            baseSx = 1f
            baseSy = 1f
            baseDx = 0f
            baseDy = 0f
            baseViewW = viewW
            baseViewH = viewH
            applyTransform()
            return
        }
        val fit = minOf(viewW.toFloat() / vw, viewH.toFloat() / vh) // 每个视频像素占多少 view 像素
        showW = vw * fit
        showH = vh * fit
        baseSx = showW / viewW
        baseSy = showH / viewH
        baseDx = (viewW - showW) / 2f
        baseDy = (viewH - showH) / 2f
        baseViewW = viewW
        baseViewH = viewH
        applyTransform()
        val key = "${viewW}x$viewH|${vw}x$vh|z=$zoom"
        if (key != lastAspectLog) {
            lastAspectLog = key
            appendPlayLog("[play] aspect view=${viewW}x$viewH video=${vw}x$vh scale=${"%.3f".format(fit)} sx=${"%.3f".format(baseSx)} sy=${"%.3f".format(baseSy)} dx=${baseDx.toInt()} dy=${baseDy.toInt()} zoom=${"%.2f".format(zoom)}")
        }
    }

    /**
     * 1.5.14：把 1.5.13 的等比 contain 基准矩阵 + 缩放/平移 应用到 TextureView（不影响控制层 UI）。
     *  · 基准：m.setScale(baseSx, baseSy) → postTranslate(baseDx, baseDy)（contain 居中留黑边，任何方向不拉伸）；
     *  · 缩放：postScale(zoom, zoom, viewW/2, viewH/2)（1.0x~4.0x；焦点补偿在 onScale 里做）；
     *  · 平移：postTranslate(panX, panY)，限幅在画面边界内（放大后边缘不露空白；某方向仍小于视口则该方向居中不偏移）。
     */
    private fun applyTransform() {
        if (baseViewW <= 0 || baseViewH <= 0) return
        if (zoom <= 1.001f) {
            zoom = 1f
            panX = 0f
            panY = 0f
        }
        val maxDx = maxOf(0f, (showW * zoom - baseViewW) / 2f)
        val maxDy = maxOf(0f, (showH * zoom - baseViewH) / 2f)
        panX = panX.coerceIn(-maxDx, maxDx)
        panY = panY.coerceIn(-maxDy, maxDy)
        val m = Matrix()
        m.setScale(baseSx, baseSy)
        m.postTranslate(baseDx, baseDy)
        m.postScale(zoom, zoom, baseViewW / 2f, baseViewH / 2f)
        m.postTranslate(panX, panY)
        try {
            videoView.setTransform(m)
        } catch (_: Exception) {
        }
    }

    private fun resetZoom() {
        zoom = 1f
        panX = 0f
        panY = 0f
        applyTransform()
        appendPlayLog("[play] zoom reset → 1.0x")
    }

    /** 1.5.14：双指缩放（ScaleGestureDetector）—— 1.0x~4.0x，围绕两指中点缩放（焦点下的画面点保持不动）。 */
    private val scaleDetector: ScaleGestureDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (baseViewW <= 0 || baseViewH <= 0) return false
                val old = zoom
                val nz = (old * detector.scaleFactor).coerceIn(1f, 4f)
                if (nz == old) return true
                val k = nz / old
                panX = panX * k + (detector.focusX - baseViewW / 2f) * (1f - k)
                panY = panY * k + (detector.focusY - baseViewH / 2f) * (1f - k)
                zoom = nz
                applyTransform()
                return true
            }
        })
    }

    /** 1.5.13：竖屏视频（h>w）→ 播放器切竖屏（SENSOR_PORTRAIT）；横屏视频保持默认横屏（SENSOR_LANDSCAPE）。 */
    private fun applyOrientationForVideo() {
        val w = videoW
        val h = videoH
        if (w <= 0 || h <= 0) return
        try {
            val target = if (h > w) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            if (requestedOrientation != target) {
                requestedOrientation = target
                appendPlayLog("[play] orientation → ${if (h > w) "portrait" else "landscape"} (video=${w}x$h)")
            }
        } catch (_: Exception) {
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 1.5.13：旋转/配置变化后重新等比适配；1.5.14：旋转重置缩放
        zoom = 1f
        panX = 0f
        panY = 0f
        videoView.post { applyVideoAspect() }
    }

    private fun onVideoRenderingStart() {
        renderingStarted = true
        audioCard.visibility = View.GONE
        cancelVideoFrameTimeout()
        hideBuffering()
        Log.d(TAG, "MEDIA_INFO_VIDEO_RENDERING_START")
    }

    /** 视频文件 onPrepared 后 4s 仍没有 videoWidth/渲染首帧（如 HEVC/10bit 有声音无画面）→ 人话错误，不装死。 */
    private fun scheduleVideoFrameTimeout() {
        cancelVideoFrameTimeout()
        val r = Runnable {
            if (!isAudio && !errorShown && !renderingStarted) {
                Log.w(TAG, "video first-frame timeout duration=${durationMs}ms video=${videoW}x${videoH} renderingStarted=$renderingStarted mime=$mime")
                showError("这段视频暂时无法播放", "可能是不支持的视频编码（HEVC 硬解不可用），可下载到手机后用系统播放器打开")
            }
        }
        videoFrameTimeout = r
        handler.postDelayed(r, 4_000)
    }

    private fun cancelVideoFrameTimeout() {
        videoFrameTimeout?.let { handler.removeCallbacks(it) }
        videoFrameTimeout = null
    }

    private fun showBuffering(text: String) {
        if (errorShown || completed) return
        centerProgress.visibility = View.VISIBLE
        try {
            centerProgress.setRunning(true) // 1.5.38：自绘旋转开始（不依赖系统 animator/ProgressBar）
        } catch (_: Exception) {
        }
        centerIcon.visibility = View.GONE
        centerText.text = text
        centerSub.visibility = View.VISIBLE // 1.5.38：缓冲副标题（网速/已缓存）
        retryBtn.visibility = View.GONE
        replayBtn.visibility = View.GONE
        closeBtn.visibility = View.GONE
        centerOverlay.visibility = View.VISIBLE
        updateBufferingStats()
        // 1.5.44：确保缓冲圈可见且旋转（updateBufferingStats 只改文字/缓冲段，不改 visibility；此处双保险）
        centerProgress.visibility = View.VISIBLE
        try {
            centerProgress.setRunning(true)
        } catch (_: Exception) {
        }
        handler.removeCallbacks(bufferingStatsTick)
        handler.post(bufferingStatsTick)
    }

    // 1.5.38：缓冲统计刷新（~350ms；网速/已缓存/预加载/本地缓存）
    private var lastStatsLogMs = 0L
    private var lastBufferedFrac = -1f // 1.5.43（A）：播放全程缓冲段刷新去重
    @Volatile
    private var lastSeekTargetMs = -1L // 1.5.43（B）：最近 seek 目标（落在已缓存前缀内不弹缓冲层）
    private var lastSeekAtMs = 0L // 1.5.44：仅“近期用户 seek”才抑制缓冲层（防陈旧目标把正常加载/网络缓冲的圈压掉）
    @Volatile
    private var seekBufferPending = false // 1.5.45：covered seek 的缓冲未结束
    private val pendingSeekBufferShow = Runnable {
        // 1.5.45：seek 已缓存区本不闪圈；若 1.2s 后仍在缓冲（真卡住/需等关键帧），显示圈+真实统计，不用隐藏 spinner 假装不卡
        if (seekBufferPending && !errorShown && !completed) showBuffering("缓冲中…")
    }
    private val bufferingStatsTick = object : Runnable {
        override fun run() {
            if (centerOverlay.visibility != View.VISIBLE || errorShown || completed || centerProgress.visibility != View.VISIBLE) return
            updateBufferingStats()
            handler.postDelayed(this, 350)
        }
    }

    private fun fmtBytes(b: Long): String {
        if (b >= 1024L * 1024L) return String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0)
        if (b >= 1024L) return String.format(java.util.Locale.US, "%.0f KB", b / 1024.0)
        return "$b B"
    }

    /** 1.5.43（A）：播放全程按 PlayProgressBus 刷新缓冲段 max(buffered,preload)/total（有变化才 invalidate；日志限频）。 */
    private fun preferredBufferedBytes(): Long {
        val now = System.currentTimeMillis()
        val pFresh = PlayProgressBus.playerUpdatedAtMs > 0L && now - PlayProgressBus.playerUpdatedAtMs in 0..3000
        // 1.5.47：单一统计源优先 ExoPlayer；过期仍保留最后已知真实值（不归零）
        return if (pFresh) PlayProgressBus.playerBufferedBytes else PlayProgressBus.bufferedBytes
    }

    private fun preferredSpeedBps(): Long {
        val now = System.currentTimeMillis()
        val pFresh = PlayProgressBus.playerUpdatedAtMs > 0L && now - PlayProgressBus.playerUpdatedAtMs in 0..3000
        return if (pFresh) PlayProgressBus.playerSpeedBps else PlayProgressBus.speedBps
    }

    private fun refreshBufferedFraction() {
        val total = PlayProgressBus.totalBytes
        val b = maxOf(preferredBufferedBytes(), PlayProgressBus.preloadBytes)
        val frac = if (total > 0L) (b.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
        if (frac != lastBufferedFrac) {
            lastBufferedFrac = frac
            try {
                seekBar.setBufferedFraction(frac)
            } catch (_: Exception) {
            }
            if (System.currentTimeMillis() - lastStatsLogMs >= 1000L) {
                lastStatsLogMs = System.currentTimeMillis()
                appendPlayLog("[play] buffered fraction=${"%.3f".format(frac)} buffered=$b total=$total")
            }
        }
    }

    private fun updateBufferingStats() {
        val now = System.currentTimeMillis()
        // 1.5.43：seek 后加载期间不把已缓存归零 —— 过期只表示数据陈旧（不显示网速），仍展示最后一次已知的真实 buffered/total。
        val hasData = PlayProgressBus.updatedAtMs > 0L
        val fresh = hasData && now - PlayProgressBus.updatedAtMs in 0..3000
        val local = PlayProgressBus.local
        val total = PlayProgressBus.totalBytes
        val buffered = preferredBufferedBytes() // 1.5.47：ExoPlayer 单一统计源优先
        val preload = PlayProgressBus.preloadBytes
        val speed = if (local || !fresh) 0L else preferredSpeedBps()
        val shownBuffered = maxOf(buffered, preload)
        // 副标题：与 lib/play_stats_util.dart playBufferingSubtitle 同规则
        centerSub.text = when {
            local -> "本地缓存"
            !hasData || total <= 0L || shownBuffered <= 0L -> "缓冲中…（正在定位）"
            !fresh || speed <= 0L -> "缓冲中 · 已缓存 ${fmtBytes(shownBuffered)} / ${fmtBytes(total)}"
            else -> "缓冲中 · ${fmtBytes(speed)}/s · 已缓存 ${fmtBytes(shownBuffered)} / ${fmtBytes(total)}"
        }
        // 进度条缓冲段：max(buffered,preload)/total 真实显示（无 total 用 0）
        val frac = if (total > 0L) (shownBuffered.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
        lastBufferedFrac = frac
        try {
            seekBar.setBufferedFraction(frac)
        } catch (_: Exception) {
        }
        if (now - lastStatsLogMs >= 1000L) {
            lastStatsLogMs = now
            appendPlayLog("[play] buffering stats buffered=$buffered total=$total speed=$speed preload=$preload local=$local fresh=$fresh")
        }
    }

    private fun hideBuffering() {
        if (errorShown || completed) return
        seekBufferPending = false // 1.5.45
        handler.removeCallbacks(pendingSeekBufferShow)
        try {
            centerProgress.setRunning(false) // 1.5.38：隐藏时停转
        } catch (_: Exception) {
        }
        handler.removeCallbacks(bufferingStatsTick)
        sysBtn?.visibility = View.GONE
        copyBtn?.visibility = View.GONE
        centerOverlay.visibility = View.GONE
    }

    private fun hideError() {
        errorShown = false
        sysBtn?.visibility = View.GONE
        copyBtn?.visibility = View.GONE
        centerOverlay.visibility = View.GONE
    }

    /** 1.5.6：诊断日志追加写入 getExternalFilesDir("logs")/play.log（带时间戳；后台线程写，不阻塞 UI）。 */
    /** 1.5.11：window format 读取兜底（空 window/异常不崩）。 */
    private fun winFmt(): String = try {
        val f = window?.attributes?.format
        if (f == null) "?" else "0x" + Integer.toHexString(f)
    } catch (_: Exception) {
        "?"
    }

    /** 1.5.71：同步写 play.log（崩溃处理器用，不走异步线程）。 */
    private fun appendPlayLogSync(msg: String) {
        try {
            val ctx = applicationContext
            val dir = ctx.getExternalFilesDir("logs") ?: java.io.File(ctx.filesDir, "logs")
            if (!dir.exists()) dir.mkdirs()
            val line = "[" + java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(java.util.Date()) + "] " + msg + "\n"
            java.io.FileOutputStream(java.io.File(dir, "play.log"), true).use { it.write(line.toByteArray()); it.flush() }
        } catch (_: Throwable) {
        }
    }

    // 1.5.71：播放器左上角 HUD（源→输出分辨率 · fps · 当前模式：直出/超分 标准/超分 强/插帧）
    private var hudView: TextView? = null
    private val hudHandler = Handler(Looper.getMainLooper())
    private val hudTick = object : Runnable {
        override fun run() {
            try { updateHud() } catch (_: Throwable) {}
            if (!isFinishing && !isDestroyed) hudHandler.postDelayed(this, 1000L)
        }
    }

    private fun setupHud() {
        try {
            val rootV = findViewById<android.view.ViewGroup>(R.id.play_root) ?: return
            val tv = TextView(this)
            tv.textSize = 11f
            tv.setTextColor(android.graphics.Color.WHITE)
            tv.setBackgroundColor(android.graphics.Color.parseColor("#99000000"))
            val d = resources.displayMetrics
            tv.setPadding((d.density * 8).toInt(), (d.density * 4).toInt(), (d.density * 8).toInt(), (d.density * 4).toInt())
            val lp = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            )
            lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
            lp.leftMargin = (d.density * 12).toInt()
            lp.topMargin = (d.density * 72).toInt()
            rootV.addView(tv, lp)
            hudView = tv
            if (isAudio) tv.visibility = View.GONE
            hudHandler.removeCallbacks(hudTick)
            hudHandler.post(hudTick)
            updateHud()
        } catch (e: Exception) {
            appendPlayLog("[player] hud setup failed: ${e.message}")
        }
    }

    private fun updateHud() {
        val tv = hudView ?: return
        if (isAudio || isFinishing || isDestroyed) {
            tv.visibility = View.GONE
            return
        }
        try {
            val sw = videoW
            val sh = videoH
            val ow = videoView.width
            val oh = videoView.height
            val gl = playerGl
            val lvl = upscaleActiveLevel
            val fps = gl?.statOutFps ?: 0
            val mode: String = when {
                interpActive -> "插帧" + (if (PlayerInterp.currentMode == "cpu") " CPU" else " GPU") + (if (gl != null && gl.statInferMs > 0f) " ${String.format("%.1f", gl.statInferMs)}ms" else "")
                lvl > 0 && gl != null -> if (lvl >= 2) "超分 强(CAS 0.55)" else "超分 标准(CAS 0.35)"
                else -> "直出"
            }
            // 1.5.71：不写“源 → 显示”误导分辨率变化；超分只改锐化（CAS）不改分辨率
            tv.text = "源 ${sw}×${sh} · 显示 ${ow}×${oh} · $mode · ${if (fps > 0) fps else "--"}fps"
            tv.visibility = View.VISIBLE
        } catch (_: Throwable) {
        }
    }
    private fun appendPlayLog(msg: String) {
        try {
            val ctx = applicationContext
            val dir = ctx.getExternalFilesDir("logs") ?: java.io.File(ctx.filesDir, "logs")
            if (!dir.exists()) dir.mkdirs()
            val line = "[" + java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(java.util.Date()) + "] " + msg + "\n"
            Thread {
                try {
                    java.io.File(dir, "play.log").appendText(line)
                } catch (_: Exception) {
                }
            }.start()
        } catch (_: Exception) {
        }
    }

    private fun copyErrorInfo() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("play_error", lastErrorDetail))
            Toast.makeText(this, "错误信息已复制", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "复制失败", Toast.LENGTH_SHORT).show()
        }
    }

    /** 兜底按钮：把当前回环流地址交给系统播放器（ACTION_VIEW）。 */
    private fun openWithSystemPlayer() {
        try {
            val uri = Uri.parse(url)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, if (mime.isNotEmpty()) mime else "video/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(Intent.createChooser(intent, "用系统播放器打开"))
        } catch (e: Exception) {
            appendPlayLog("[play] openWithSystemPlayer failed: $e")
            Toast.makeText(this, "暂时无法用系统播放器打开", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showError(title: String, sub: String) {
        errorShown = true
        prepared = false
        cancelPreparedTimeout()
        cancelVideoFrameTimeout()
        stopTicker()
        cancelAutoHide()
        try {
            pausePlayer()
        } catch (_: Exception) {
        }
        lastErrorDetail = "PlayActivity 错误：$title — $sub\ntitle=$title mime=$mime url=$url"
        appendPlayLog("[play] error detail: title=$title sub=$sub mime=$mime url=$url")
        sysBtn?.visibility = View.VISIBLE
        copyBtn?.visibility = View.VISIBLE
        centerProgress.visibility = View.GONE
        centerIcon.visibility = View.VISIBLE
        centerText.text = title
        centerSub.text = sub
        centerSub.visibility = if (sub.isEmpty()) View.GONE else View.VISIBLE
        retryBtn.visibility = View.VISIBLE
        replayBtn.visibility = View.GONE
        closeBtn.visibility = View.VISIBLE
        centerOverlay.visibility = View.VISIBLE
        topBar.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        controlsVisible = true
        updatePlayButton()
    }

    private fun showCompleted() {
        cancelAutoHide()
        centerProgress.visibility = View.GONE
        centerIcon.visibility = View.GONE
        centerText.text = "播放完成"
        centerSub.visibility = View.GONE
        retryBtn.visibility = View.GONE
        replayBtn.visibility = View.VISIBLE
        closeBtn.visibility = View.VISIBLE
        centerOverlay.visibility = View.VISIBLE
        topBar.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        controlsVisible = true
    }

    private fun hideCompleted() {
        completed = false
        if (!errorShown) centerOverlay.visibility = View.GONE
    }

    private fun onPlayerError(what: Int, extra: Int) {
        appendPlayLog("[play] MediaPlayer error what=$what extra=$extra url=$url")
        showError("这段视频暂时无法播放", mapPlayerError(what, extra))
    }

    private fun fileExt(): String {
        val src = if (title.isNotEmpty()) title else url
        val clean = src.substringBefore('?')
        val dot = clean.lastIndexOf('.')
        return if (dot >= 0 && dot < clean.length - 1) clean.substring(dot + 1).lowercase(Locale.ROOT) else ""
    }

    /** 把 MediaPlayer 错误码转成用户能看懂的人话（详细错误码只写日志，不进界面）。 */
    private fun mapPlayerError(what: Int, extra: Int): String {
        val ext = fileExt()
        val common = setOf("mp4", "m4v", "3gp", "mp3", "m4a", "wav", "aac")
        val unsupported = "系统播放器内核不支持此格式，请下载到手机后用其它应用打开"
        return when (extra) {
            MediaPlayer.MEDIA_ERROR_UNSUPPORTED -> unsupported
            MediaPlayer.MEDIA_ERROR_IO -> "连接中断了，视频无法继续；请重试或下载到手机"
            MediaPlayer.MEDIA_ERROR_MALFORMED -> if (ext.isNotEmpty() && ext !in common) unsupported else "文件已损坏，无法播放"
            MediaPlayer.MEDIA_ERROR_TIMED_OUT -> "加载超时，请重试"
            else -> {
                if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED) {
                    "播放器异常退出，请重试"
                } else if (ext.isNotEmpty() && ext !in common) {
                    unsupported
                } else {
                    "可能是格式不支持，或文件已移动"
                }
            }
        }
    }

    // ------------------------------------------------------------------ 进度刷新

    private fun updateTimeUI() {
        if (!prepared) {
            timeView.text = "--:-- / --:--"
            return
        }
        val pos = if (scrubbingPosMs >= 0) scrubbingPosMs else positionMs()
        timeView.text = "${formatTime(pos)} / ${formatTime(durationMs)}"
    }

    private fun startTicker() {
        stopTicker()
        val r = object : Runnable {
            override fun run() {
                try {
                    if (prepared && !errorShown) {
                        val dur = if (durationMs > 0) durationMs else playerDurationMs()
                        // 1.5.40：onPrepared 后把 durationMs/视频 w/h 回传 Dart（码率 Rv 用于自适应预加载）
                        try {
                            if (dur > 0) PlayProgressBus.setDuration(dur.toLong(), videoW, videoH)
                        } catch (_: Exception) {
                        }
                        if (scrubbingPosMs < 0) {
                            val pos = positionMs().coerceAtLeast(0)
                            seekBar.setProgressFraction(if (dur > 0) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f)
                            updateTimeUI()
                        }
                        // 1.5.43（A）：播放全程每 ~400ms 刷新真实缓冲段（不只在 showBuffering 的 tick、不在缓冲中也涨）
                        refreshBufferedFraction()
                        updatePlayButton()
                    }
                } catch (_: Exception) {
                }
                handler.postDelayed(this, 400)
            }
        }
        ticker = r
        handler.postDelayed(r, 300)
    }

    private fun stopTicker() {
        ticker?.let { handler.removeCallbacks(it) }
        ticker = null
    }

    private fun cancelPreparedTimeout() {
        preparedTimeout?.let { handler.removeCallbacks(it) }
        preparedTimeout = null
    }

    // ------------------------------------------------------------------ 生命周期

    override fun onResume() {
        super.onResume()
        active = this
        applyImmersive()
        if (prepared && !errorShown && wasPlayingOnPause) {
            resumePlayer()
            updatePlayButton()
        }
        wasPlayingOnPause = false
        startTicker()
        if (controlsVisible) scheduleAutoHide()
    }

    override fun onPause() {
        super.onPause()
        try {
            wasPlayingOnPause = isPlayingSafe()
            if (wasPlayingOnPause) pausePlayer()
        } catch (_: Exception) {
        }
        stopTicker()
        cancelAutoHide()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (sidebarOpen) {
            closeSidebar()
            return
        }
        finish()
    }

    override fun onDestroy() {
        Log.d(TAG, "PlayActivity onDestroy url=$url")
        // 1.5.39（F 补）：onDestroy 清理 —— 停统计轮询/停 LoadingView/复位总线/重置缓冲状态
        try {
            handler.removeCallbacks(bufferingStatsTick)
        } catch (_: Exception) {
        }
        try {
            centerProgress.setRunning(false)
        } catch (_: Exception) {
        }
        PlayProgressBus.reset()
        if (active === this) active = null
        stopTicker()
        cancelAutoHide()
        cancelPreparedTimeout()
        cancelVideoFrameTimeout()
        // 1.5.11：先解绑 TextureView 回调（销毁后不再回调）再释放 Surface/MediaPlayer
        try {
            if (::videoView.isInitialized) videoView.surfaceTextureListener = null
        } catch (_: Exception) {
        }
        releaseAvPlayer()
        try {
            texSurface?.release()
        } catch (_: Exception) {
        }
        texSurface = null
        abandonAudioFocus()
        super.onDestroy()
    }
}
