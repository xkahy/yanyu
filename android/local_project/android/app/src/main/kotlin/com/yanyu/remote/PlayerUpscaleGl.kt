package com.yanyu.remote

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * 1.5.58：播放器端 GL 管线（ExoPlayer 解码输出 → 输入 SurfaceTexture → GL 线程 → TextureView Surface）。
 *  · 超分模式（level 1 标准 CAS≈0.35 / 2 强 ≈0.55）：Lanczos-2 + CAS（shader 见 [UpscaleShaders]）；
 *  · 1.5.64 插帧模式（[interpEnabled] = true，与超分互斥）：
 *      输入 SurfaceTexture → FBO + readPixels 取相邻两帧（推理分辨率 ≤720p，16 对齐）→ [PlayerInterp.interpolate]（RIFE-v4.6 ncnn）
 *      → 中间帧纹理；按 2× 节奏输出：解码帧到达即画 cur，半个帧间隔后画中间帧（mid）。
 *      推理耗时连续 >45ms ×3 或连续失败 → 回调 [onInterpDisabled]（上层自动关插帧回直出并写日志）。
 *  · 档位 level=0 且未开插帧：调用方切 direct；本类返回失败。
 *  · 失败（EGL/编译/连续 swap 失败）→ [onGlFailed]。
 */
class PlayerUpscaleGl(private val outSurface: Surface, @Volatile var level: Int = 1) {
    companion object {
        private const val TAG = "YanYuRemote"
        private const val SWAP_FAIL_LIMIT = 30
        private const val INTERP_MAX_SIDE = 720
        // 1.5.85：RIFE 整帧推理手机 100–300ms/帧（开源实测 8Gen3 720p≈5.5fps）→ GPU 慢阈值放宽到 400ms，连续 6 次才 auto-off
        private const val INTERP_SLOW_MS = 400f
        private const val INTERP_SLOW_STREAK = 6
        private const val INTERP_FAIL_STREAK = 3
    }

    /** 1.5.70：GL 日志回调（PlayActivity 桥接到 play.log；null 时仅 AppLog/logcat） */
    @Volatile var logSink: ((String) -> Unit)? = null
    /** 1.5.72：插帧步骤同步落盘钩子（GL 线程直接调用；PlayActivity 用同步写 play.log，崩溃前必已落盘） */
    @Volatile var traceSink: ((String) -> Unit)? = null
    // 1.5.71：给播放器 HUD 的每秒统计（GL 线程写，主线程读）
    @Volatile var statOutFps: Int = 0
    @Volatile var statInferMs: Float = 0f
    @Volatile var statMode: String = ""
    @Volatile var onInputSurfaceReady: ((Surface) -> Unit)? = null
    @Volatile var onGlFailed: ((String) -> Unit)? = null
    /** 1.5.64：插帧已开启时本类走插帧管线；互斥由上层（PlayActivity）保证（开插帧时 upscale 档位=0）。 */
    @Volatile var interpEnabled: Boolean = false
    /** 1.5.64：插帧自动关闭回调（推理过慢/失败/不可用）→ 主线程；reason 写日志。 */
    @Volatile var onInterpDisabled: ((String) -> Unit)? = null

    /** 1.5.69：TextureView 像素尺寸兜底（eglQuerySurface 在部分机型竖屏返回 0x0，不能因此跳过绘制） */
    @Volatile var viewW: Int = 0
    @Volatile var viewH: Int = 0
    fun setViewSize(w: Int, h: Int) { if (w > 0 && h > 0) { viewW = w; viewH = h } }
    @Volatile private var videoWidth = 0
    @Volatile private var videoHeight = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    // 1.5.70：日志同时走 AppLog(logcat) 与 logSink(play.log)
    private fun logD(msg: String) { AppLog.d(TAG, msg); try { logSink?.invoke(msg) } catch (_: Exception) {} }
    private fun logW(msg: String, tr: Throwable? = null) { if (tr != null) AppLog.w(TAG, msg, tr) else AppLog.w(TAG, msg); try { logSink?.invoke(msg) } catch (_: Exception) {} }
    private fun logE(msg: String) { AppLog.e(TAG, msg); try { logSink?.invoke(msg) } catch (_: Exception) {} }
    private fun trace(msg: String) { try { traceSink?.invoke(msg) } catch (_: Throwable) {} }
    private val lock = Object()
    @Volatile private var running = false
    @Volatile private var framePending = true
    private var thread: Thread? = null

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
        position(0)
    }
    private val stMatrix = FloatArray(16)
    private var inputSt: SurfaceTexture? = null
    private var inputSurface: Surface? = null

    fun setVideoSize(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            videoWidth = w
            videoHeight = h
            try {
                inputSt?.setDefaultBufferSize(w, h)
            } catch (_: Exception) {
            }
        }
    }

    fun start() {
        if (running) return
        running = true
        val t = Thread({ loop() }, "player-upscale-gl")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        running = false
        try {
            synchronized(lock) { lock.notifyAll() }
        } catch (_: Exception) {
        }
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            try { t.join(600) } catch (_: Exception) {}
        }
    }

    private fun compile(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val status = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val err = GLES20.glGetShaderInfoLog(sh)
            logE("[player] gl shader compile error: $err")
            GLES20.glDeleteShader(sh)
            return 0
        }
        return sh
    }

    private fun linkProgram(vsSrc: String, fsSrc: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vsSrc)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        if (v == 0 || f == 0) return 0
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            logE("[player] gl program link error: ${GLES20.glGetProgramInfoLog(p)}")
            GLES20.glDeleteProgram(p)
            return 0
        }
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        return p
    }

    private fun buildProgram(): Int = linkProgram(UpscaleShaders.VERT, UpscaleShaders.FRAG)

    private fun buildTex2dProgram(): Int = linkProgram(
        UpscaleShaders.VERT,
        """
            precision mediump float;
            varying vec2 vTex;
            uniform sampler2D uTex;
            void main() {
                gl_FragColor = texture2D(uTex, vTex);
            }
        """.trimIndent()
    )

    private fun loop() {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program = 0
        var program2d = 0
        var textureId = 0
        var st: SurfaceTexture? = null
        var inSurf: Surface? = null
        var capFbo = 0
        var capTex = 0
        var midTex = 0
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) throw IllegalStateException("eglInitialize failed")
            val cfgAttrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            EGL14.eglChooseConfig(display, cfgAttrs, 0, configs, 0, 1, num, 0)
            val config = configs[0] ?: throw IllegalStateException("no egl config")
            context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            ) ?: throw IllegalStateException("eglCreateContext failed")
            val es = EGL14.eglCreateWindowSurface(display, config, outSurface, intArrayOf(EGL14.EGL_NONE), 0)
            val cErr = EGL14.eglGetError()
            val cOk = es != null && es != EGL14.EGL_NO_SURFACE
            logD("[player] gl eglCreateWindowSurface ${if (cOk) "ok" else "FAIL"} err=0x${Integer.toHexString(cErr)} outValid=${outSurface.isValid}")
            eglSurface = if (cOk) es!! else throw IllegalStateException("eglCreateWindowSurface failed err=0x${Integer.toHexString(cErr)} outValid=${outSurface.isValid}")
            if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
                throw IllegalStateException("eglMakeCurrent failed")
            }
            program = buildProgram()
            if (program == 0) throw IllegalStateException("GL program compile/link failed")
            program2d = buildTex2dProgram()
            val aPos = GLES20.glGetAttribLocation(program, "aPos")
            val aTex = GLES20.glGetAttribLocation(program, "aTex")
            val uScale = GLES20.glGetUniformLocation(program, "uScale")
            val uTex = GLES20.glGetUniformLocation(program, "uTex")
            val uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
            val uTexel = GLES20.glGetUniformLocation(program, "uTexel")
            val uSharpen = GLES20.glGetUniformLocation(program, "uSharpen")
            val uUseLanczos = GLES20.glGetUniformLocation(program, "uUseLanczos")
            val aPos2 = if (program2d != 0) GLES20.glGetAttribLocation(program2d, "aPos") else -1
            val aTex2 = if (program2d != 0) GLES20.glGetAttribLocation(program2d, "aTex") else -1
            val uScale2 = if (program2d != 0) GLES20.glGetUniformLocation(program2d, "uScale") else -1
            val uTex2 = if (program2d != 0) GLES20.glGetUniformLocation(program2d, "uTex") else -1

            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            textureId = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val stv = SurfaceTexture(textureId)
            st = stv
            val vw0 = if (videoWidth > 0) videoWidth else 1920
            val vh0 = if (videoHeight > 0) videoHeight else 1080
            stv.setDefaultBufferSize(vw0, vh0)
            var framesAvail = 0L
            var framesIn = 0L
            stv.setOnFrameAvailableListener { synchronized(lock) { framePending = true; framesAvail++; lock.notifyAll() } }
            inSurf = Surface(stv)
            inputSt = st
            inputSurface = inSurf
            try {
                EGL14.eglSwapInterval(display, 1)
            } catch (_: Exception) {
            }
            logD("[player] upscale gl ready in=${vw0}x$vh0 level=$level interp=$interpEnabled")
            val ready = inSurf
            if (ready != null) mainHandler.post { onInputSurfaceReady?.invoke(ready) }

            Matrix.setIdentityM(stMatrix, 0)
            var frames = 0
            var t0 = System.nanoTime()
            var failed = 0
            val ow = IntArray(1)
            val oh = IntArray(1)

            // ---- 1.5.64 插帧状态 ----
            var iw = 0
            var ih = 0
            var prevBuf: ByteBuffer? = null
            var curBuf: ByteBuffer? = null
            var midBuf: ByteBuffer? = null
            var prevValid = false
            var hasMid = false
            var midShown = true
            var midShowAt = 0L
            var lastFrameNs = 0L
            var interpSlow = 0
            var interpFail = 0
            var interpOutFrames = 0
            var interpT0 = System.nanoTime()
            var interpLogT0 = System.nanoTime()
            var interpInferMsSum = 0f
            var interpInferCnt = 0
            var wasInterpOn = false
            var interpFrameIdx = 0L
            var lastEglErr = 0
            var lastStatusNs = System.nanoTime()
            var swapsTotal = 0

            var rebuildTries = 0
            fun rebuildWindowSurface(): Boolean {
                return try {
                    val old = eglSurface
                    if (old != EGL14.EGL_NO_SURFACE) {
                        try { EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) } catch (_: Exception) {}
                        try { EGL14.eglDestroySurface(display, old) } catch (_: Exception) {}
                    }
                    val ns = EGL14.eglCreateWindowSurface(display, config, outSurface, intArrayOf(EGL14.EGL_NONE), 0)
                    val rErr = EGL14.eglGetError()
                    logW("[player] gl rebuild createWindowSurface ${if (ns != null && ns != EGL14.EGL_NO_SURFACE) "ok" else "FAIL"} err=0x${Integer.toHexString(rErr)} outValid=${outSurface.isValid}")
                    if (ns == null || ns == EGL14.EGL_NO_SURFACE) {
                        false
                    } else if (!EGL14.eglMakeCurrent(display, ns, ns, context)) {
                        EGL14.eglDestroySurface(display, ns)
                        false
                    } else {
                        eglSurface = ns
                        true
                    }
                } catch (_: Exception) {
                    false
                }
            }
            fun handleSwapFail() {
                failed++
                val e = EGL14.eglGetError()
                lastEglErr = e
                if (failed == 1 || failed == SWAP_FAIL_LIMIT) {
                    logW("[player] gl swap fail x$failed egl=0x${Integer.toHexString(e)} view=${ow[0]}x${oh[0]}")
                }
                if ((e == EGL14.EGL_BAD_SURFACE || e == EGL14.EGL_BAD_ALLOC || e == EGL14.EGL_BAD_NATIVE_WINDOW) && rebuildTries < 2) {
                    rebuildTries++
                    logW("[player] gl swap fail egl=0x${Integer.toHexString(e)} view=${ow[0]}x${oh[0]} → rebuild EGL surface (#$rebuildTries)")
                    val ok = rebuildWindowSurface()
                    logD("[player] gl rebuild EGL surface ok=$ok")
                    failed = 0
                    return
                }
                if (failed >= SWAP_FAIL_LIMIT) {
                    throw IllegalStateException("eglSwapBuffers failed x$failed (egl=0x${Integer.toHexString(e)} view=${ow[0]}x${oh[0]} rebuild=$rebuildTries)")
                }
            }
            while (running) {
                var haveFrame = false
                synchronized(lock) {
                    if (!framePending) {
                        // 插帧待出中间帧时按剩余时间等待（≤20ms 粒度），否则 100ms
                        val waitMs = if (hasMid && !midShown && interpEnabled) {
                            val remain = (midShowAt - System.nanoTime()) / 1_000_000L
                            if (remain <= 1L) 1L else if (remain > 20L) 20L else remain
                        } else 100L
                        try { lock.wait(waitMs) } catch (_: InterruptedException) {}
                    }
                    if (framePending) {
                        framePending = false
                        haveFrame = true
                        framesIn++
                    }
                }
                if (!running) break

                // 1.5.71 修复：interpNow 声明提前（原 gl status 日志先用后声明 → Kotlin 编译失败 Unresolved reference）
                val interpNow = interpEnabled && program2d != 0
                val stTopNs = System.nanoTime()
                if (stTopNs - lastStatusNs >= 1_000_000_000L) {
                    logD("[player] gl status mode=${if (interpNow) "interp" else "upscale"} q=${ow[0]}x${oh[0]} viewFallback=${viewW}x${viewH} src=${videoWidth}x${videoHeight} avail=$framesAvail in=$framesIn swaps=$swapsTotal failed=$failed lastEgl=0x${Integer.toHexString(lastEglErr)} interpOn=${interpEnabled} loop=tick")
                    lastStatusNs = stTopNs
                }
                if (interpNow != wasInterpOn) {
                    // 模式切换：清插帧状态
                    prevValid = false
                    hasMid = false
                    midShown = true
                    interpSlow = 0
                    interpFail = 0
                    trace("interp ${if (interpNow) "start" else "stop"} mode=${PlayerInterp.currentMode}")
                    wasInterpOn = interpNow
                    logD("[player] gl mode → ${if (interpNow) "interp" else "upscale"} level=$level")
                }

                if (haveFrame) {
                    try {
                        stv.updateTexImage()
                        stv.getTransformMatrix(stMatrix)
                    } catch (_: Exception) {
                        continue
                    }
                    EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, ow, 0)
                    EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, oh, 0)
                    // 1.5.69：eglQuerySurface 可能返回 0x0（竖屏 TextureView）—— 不跳过整帧，用 View 像素尺寸兜底（再不行用视频尺寸）
                    val qw = ow[0]
                    val qh = oh[0]
                    val vw = if (qw > 0 && qh > 0) qw else if (viewW > 0) viewW else if (videoWidth > 0) videoWidth else 1
                    val vh = if (qw > 0 && qh > 0) qh else if (viewH > 0) viewH else if (videoHeight > 0) videoHeight else 1
                    val srcW = if (videoWidth > 0) videoWidth else vw0
                    val srcH = if (videoHeight > 0) videoHeight else vh0
                    val lvl = level
                    if (!interpNow && lvl <= 0) {
                        throw IllegalStateException("upscale level off")
                    }
                    var sx = 1f
                    var sy = 1f
                    val viewAspect = vw.toFloat() / vh.toFloat()
                    val vidAspect = srcW.toFloat() / srcH.toFloat()
                    if (vidAspect > viewAspect) sy = viewAspect / vidAspect else sx = vidAspect / viewAspect

                    if (interpNow) {
                        // ---- 1) 确保推理尺寸（长边 ≤720，16 对齐）与资源 ----
                        val scale = if (maxOf(srcW, srcH) > INTERP_MAX_SIDE) INTERP_MAX_SIDE.toFloat() / maxOf(srcW, srcH) else 1f
                        val nw = ((srcW * scale).toInt() / 16 * 16).coerceAtLeast(16)
                        val nh = ((srcH * scale).toInt() / 16 * 16).coerceAtLeast(16)
                        if (nw != iw || nh != ih || capFbo == 0 || midTex == 0) {
                            if (capFbo != 0) GD.glesDeleteFramebuffers(capFbo)
                            if (capTex != 0) GD.glesDeleteTextures(capTex)
                            if (midTex != 0) GD.glesDeleteTextures(midTex)
                            iw = nw
                            ih = nh
                            val tids = IntArray(1)
                            GLES20.glGenTextures(1, tids, 0)
                            capTex = tids[0]
                            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, capTex)
                            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, iw, ih, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                            GLES20.glGenTextures(1, tids, 0)
                            midTex = tids[0]
                            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, midTex)
                            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, iw, ih, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                            val fbs = IntArray(1)
                            GLES20.glGenFramebuffers(1, fbs, 0)
                            capFbo = fbs[0]
                            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, capFbo)
                            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, capTex, 0)
                            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                            prevBuf = ByteBuffer.allocateDirect(iw * ih * 4).order(ByteOrder.nativeOrder())
                            curBuf = ByteBuffer.allocateDirect(iw * ih * 4).order(ByteOrder.nativeOrder())
                            midBuf = ByteBuffer.allocateDirect(iw * ih * 4).order(ByteOrder.nativeOrder())
                            prevValid = false
                            hasMid = false
                            logD("[player] interp res ${iw}x${ih} (src ${srcW}x${srcH})")
                        }
                        // ---- 2) 取当前帧（画到 FBO 推理尺寸 → readPixels 到 curBuf）----
                        interpFrameIdx++
                        // 1.5.71 修复：仅首帧逐步骤同步落盘（之后不再每帧同步 I/O；每秒 gl status / interp infer 走异步日志）
                        val interpTrace = interpFrameIdx == 1L
                        if (interpTrace) trace("interp next frame #$interpFrameIdx ${iw}x${ih}")
                        if (interpTrace) trace("interp capture begin ${iw}x${ih}")
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, capFbo)
                        GLES20.glViewport(0, 0, iw, ih)
                        GLES20.glClearColor(0f, 0f, 0f, 1f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                        GLES20.glUseProgram(program)
                        GLES20.glUniform2f(uScale, 1f, 1f)
                        GLES20.glUniform2f(uTexel, 1f / srcW.toFloat(), 1f / srcH.toFloat())
                        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, stMatrix, 0)
                        GLES20.glUniform1f(uUseLanczos, 0f)
                        GLES20.glUniform1f(uSharpen, 0f)
                        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
                        GLES20.glUniform1i(uTex, 0)
                        quad.position(0)
                        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
                        GLES20.glEnableVertexAttribArray(aPos)
                        quad.position(2)
                        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
                        GLES20.glEnableVertexAttribArray(aTex)
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GLES20.glDisableVertexAttribArray(aPos)
                        GLES20.glDisableVertexAttribArray(aTex)
                        try {
                            (curBuf ?: throw IllegalStateException("no curBuf")).position(0)
                            GLES20.glReadPixels(0, 0, iw, ih, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, curBuf)
                        } catch (_: Exception) {
                        }
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                        if (interpTrace) trace("interp capture end")

                        // ---- 3) 输出当前帧（cur，OES 直接画到窗口，2× 节奏的另一半随后画 mid）----
                        GLES20.glViewport(0, 0, vw, vh)
                        GLES20.glClearColor(0f, 0f, 0f, 1f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                        GLES20.glUseProgram(program)
                        GLES20.glUniform2f(uScale, sx, sy)
                        GLES20.glUniform2f(uTexel, 1f / srcW.toFloat(), 1f / srcH.toFloat())
                        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, stMatrix, 0)
                        GLES20.glUniform1f(uUseLanczos, 0f)
                        GLES20.glUniform1f(uSharpen, 0f)
                        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
                        GLES20.glUniform1i(uTex, 0)
                        quad.position(0)
                        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
                        GLES20.glEnableVertexAttribArray(aPos)
                        quad.position(2)
                        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
                        GLES20.glEnableVertexAttribArray(aTex)
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GLES20.glDisableVertexAttribArray(aPos)
                        GLES20.glDisableVertexAttribArray(aTex)
                        if (EGL14.eglSwapBuffers(display, eglSurface)) {
                            failed = 0
                            frames++
                            swapsTotal++
                        if (swapsTotal == 1) logD("[player] gl first swap ok view=${vw}x${vh} err=0x${Integer.toHexString(EGL14.eglGetError())}")
                        } else {
                            handleSwapFail()
                        }

                        // ---- 4) 插帧推理（prev, cur → mid）；首帧只存 prev ----
                        val nowNs = System.nanoTime()
                        if (prevValid) {
                            val pb = prevBuf
                            val cb = curBuf
                            val mb = midBuf
                            if (pb != null && cb != null && mb != null) {
                                try {
                                    pb.position(0)
                                    cb.position(0)
                                    mb.position(0)
                                } catch (_: Exception) {
                                }
                                if (interpTrace) trace("interp infer begin ${iw}x${ih}")
                                val ms = try {
                                    PlayerInterp.interpolate(pb, cb, mb, iw, ih, 0.5f)
                                } catch (_: Throwable) {
                                    -1f
                                }
                                if (interpTrace) trace("interp infer end ${String.format("%.1f", ms)}ms")
                                if (ms < 0f) {
                                    interpFail++
                                    if (interpFail >= INTERP_FAIL_STREAK) {
                                        val cbk = onInterpDisabled
                                        val reason = "interp_failed x$interpFail (${iw}x${ih})"
                                        interpEnabled = false
                                        hasMid = false
                                        cbk?.let { mainHandler.post { it(reason) } }
                                    }
                                } else {
                                    interpFail = 0
                                    interpInferMsSum += ms
                                    interpInferCnt++
                                    val slowMs = if (PlayerInterp.currentMode == "cpu") 500f else INTERP_SLOW_MS // GPU 400ms / CPU 500ms（1.5.85 放宽）
                                    if (ms > slowMs) {
                                        interpSlow++
                                        if (interpSlow >= INTERP_SLOW_STREAK) {
                                            val cbk = onInterpDisabled
                                            val reason = "interp_slow ${String.format("%.1f", ms)}ms x$interpSlow (${iw}x${ih})"
                                            interpEnabled = false
                                            hasMid = false
                                            cbk?.let { mainHandler.post { it(reason) } }
                                        }
                                    } else {
                                        interpSlow = 0
                                    }
                                    // 上传 mid 纹理
                                    try {
                                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, midTex)
                                        mb.position(0)
                                        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, iw, ih, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, mb)
                                        if (interpTrace) trace("interp upload mid")
                                    } catch (_: Exception) {
                                    }
                                    val dtNs = if (lastFrameNs > 0L) (nowNs - lastFrameNs).coerceIn(8_000_000L, 66_000_000L) else 33_000_000L
                                    midShowAt = nowNs + dtNs / 2
                                    hasMid = true
                                    midShown = false
                                }
                            }
                        } else {
                            prevValid = true
                        }
                        lastFrameNs = nowNs
                        // 交换 prev/cur 缓冲（下次 prev=当前 cur）
                        val tmp = prevBuf
                        prevBuf = curBuf
                        curBuf = tmp
                        curBuf?.let { try { it.position(0) } catch (_: Exception) {} }
                        // 日志（每秒）：推理耗时 / 插入帧率
                        if (nowNs - interpT0 >= 1_000_000_000L) {
                            val fpsIn = frames
                            val outFps = frames + interpOutFrames
                            val avg = if (interpInferCnt > 0) interpInferMsSum / interpInferCnt else 0f
                            logD("[player] interp ${iw}x${ih} infer=${String.format("%.1f", avg)}ms fps=$outFps in=$fpsIn out=$interpOutFrames")
                            statOutFps = outFps
                            statInferMs = avg
                            statMode = "interp"
                            frames = 0
                            interpOutFrames = 0
                            interpT0 = nowNs
                            interpInferMsSum = 0f
                            interpInferCnt = 0
                        }
                    } else {
                        // ---- 原超分/透传路径（Lanczos-2 + CAS）----
                        GLES20.glViewport(0, 0, vw, vh)
                        GLES20.glClearColor(0f, 0f, 0f, 1f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                        GLES20.glUseProgram(program)
                        GLES20.glUniform2f(uScale, sx, sy)
                        GLES20.glUniform2f(uTexel, 1f / srcW.toFloat(), 1f / srcH.toFloat())
                        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, stMatrix, 0)
                        val lanczos = srcW < vw
                        GLES20.glUniform1f(uUseLanczos, if (lanczos) 1f else 0f)
                        GLES20.glUniform1f(uSharpen, if (lvl >= 2) 0.55f else 0.35f)
                        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
                        GLES20.glUniform1i(uTex, 0)
                        quad.position(0)
                        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
                        GLES20.glEnableVertexAttribArray(aPos)
                        quad.position(2)
                        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
                        GLES20.glEnableVertexAttribArray(aTex)
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GLES20.glDisableVertexAttribArray(aPos)
                        GLES20.glDisableVertexAttribArray(aTex)
                        if (EGL14.eglSwapBuffers(display, eglSurface)) {
                            failed = 0
                            frames++
                            swapsTotal++
                        if (swapsTotal == 1) logD("[player] gl first swap ok view=${vw}x${vh} err=0x${Integer.toHexString(EGL14.eglGetError())}")
                        } else {
                            handleSwapFail()
                        }
                        val nowNs = System.nanoTime()
                        if (nowNs - interpLogT0 >= 1_000_000_000L) {
                            logD("[player] upscale ${srcW}x${srcH} -> ${vw}x${vh} fps=$frames level=$lvl")
                            statOutFps = frames
                            statMode = "upscale"
                            frames = 0
                            interpLogT0 = nowNs
                        }
                    }
                } else if (interpNow && hasMid && !midShown && System.nanoTime() >= midShowAt) {
                    // ---- 2× 节奏的另一半：输出中间帧（2D 纹理，相同 letterbox）----
                    EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, ow, 0)
                    EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, oh, 0)
                    // 1.5.69：eglQuerySurface 可能返回 0x0（竖屏 TextureView）—— 不跳过整帧，用 View 像素尺寸兜底（再不行用视频尺寸）
                    val qw = ow[0]
                    val qh = oh[0]
                    val vw = if (qw > 0 && qh > 0) qw else if (viewW > 0) viewW else if (videoWidth > 0) videoWidth else 1
                    val vh = if (qw > 0 && qh > 0) qh else if (viewH > 0) viewH else if (videoHeight > 0) videoHeight else 1
                    val srcW = if (videoWidth > 0) videoWidth else vw0
                    val srcH = if (videoHeight > 0) videoHeight else vh0
                    var sx = 1f
                    var sy = 1f
                    val viewAspect = vw.toFloat() / vh.toFloat()
                    val vidAspect = srcW.toFloat() / srcH.toFloat()
                    if (vidAspect > viewAspect) sy = viewAspect / vidAspect else sx = vidAspect / viewAspect
                    if (interpFrameIdx == 1L) trace("interp swap mid")
                    GLES20.glViewport(0, 0, vw, vh)
                    GLES20.glClearColor(0f, 0f, 0f, 1f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    GLES20.glUseProgram(program2d)
                    GLES20.glUniform2f(uScale2, sx, sy)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, midTex)
                    GLES20.glUniform1i(uTex2, 0)
                    quad.position(0)
                    GLES20.glVertexAttribPointer(aPos2, 2, GLES20.GL_FLOAT, false, 16, quad)
                    GLES20.glEnableVertexAttribArray(aPos2)
                    quad.position(2)
                    GLES20.glVertexAttribPointer(aTex2, 2, GLES20.GL_FLOAT, false, 16, quad)
                    GLES20.glEnableVertexAttribArray(aTex2)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GLES20.glDisableVertexAttribArray(aPos2)
                    GLES20.glDisableVertexAttribArray(aTex2)
                    if (EGL14.eglSwapBuffers(display, eglSurface)) {
                        failed = 0
                        interpOutFrames++
                        swapsTotal++
                        if (swapsTotal == 1) logD("[player] gl first swap ok view=${vw}x${vh} err=0x${Integer.toHexString(EGL14.eglGetError())}")
                        frames++
                    } else {
                        handleSwapFail()
                    }
                    midShown = true
                    hasMid = false
                }
                val stNowNs = System.nanoTime()
                if (stNowNs - lastStatusNs >= 1_000_000_000L) {
                    logD("[player] gl status mode=${if (interpNow) "interp" else "upscale"} q=${ow[0]}x${oh[0]} viewFallback=${viewW}x${viewH} src=${videoWidth}x${videoHeight} avail=$framesAvail in=$framesIn swaps=$swapsTotal failed=$failed lastEgl=0x${Integer.toHexString(lastEglErr)} interpOn=${interpEnabled}")
                    lastStatusNs = stNowNs
                }            }
            // cleanup textures inside EGL context
            try {
                if (capFbo != 0) GD.glesDeleteFramebuffers(capFbo)
                if (capTex != 0) GD.glesDeleteTextures(capTex)
                if (midTex != 0) GD.glesDeleteTextures(midTex)
            } catch (_: Exception) {
            }
        } catch (e: Exception) {
            val msg = "${e.javaClass.simpleName}: ${e.message ?: ""}"
            logW("[player] gl failed: $msg", e)
            mainHandler.post { onGlFailed?.invoke(msg) }
        } finally {
            running = false
            try {
                if (textureId != 0) GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            } catch (_: Exception) {
            }
            if (program != 0) {
                try { GLES20.glDeleteProgram(program) } catch (_: Exception) {}
            }
            if (program2d != 0) {
                try { GLES20.glDeleteProgram(program2d) } catch (_: Exception) {}
            }
            try { inputSurface?.release() } catch (_: Exception) {}
            try { st?.release() } catch (_: Exception) {}
            inputSurface = null
            inputSt = null
            try {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            } catch (_: Exception) {
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                try { EGL14.eglDestroySurface(display, eglSurface) } catch (_: Exception) {}
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                try { EGL14.eglDestroyContext(display, context) } catch (_: Exception) {}
            }
            if (display != EGL14.EGL_NO_DISPLAY) {
                try { EGL14.eglTerminate(display) } catch (_: Exception) {}
            }
            logD("[player] upscale gl exited")
        }
    }
}

/** 小工具：GLES20 的 glDeleteFramebuffers/glDeleteTextures 需要 IntArray，用单元素数组封装。 */
private object GD {
    fun glesDeleteFramebuffers(id: Int) {
        try { GLES20.glDeleteFramebuffers(1, intArrayOf(id), 0) } catch (_: Exception) {}
    }
    fun glesDeleteTextures(id: Int) {
        try { GLES20.glDeleteTextures(1, intArrayOf(id), 0) } catch (_: Exception) {}
    }
}
