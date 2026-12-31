package com.yanyu.remote

import android.content.Context
import java.io.File
import java.nio.ByteBuffer

/**
 * 1.5.64/1.5.66：播放器 RIFE-lite 插帧（RIFE-v4.6 ncnn，Vulkan GPU，失败回退 CPU）JNI 封装。
 *  · 模型：assets/rife-v4.6/flownet.param|bin → 首次 init 复制到 filesDir/rife-v4.6/
 *    模型中 blob 名：输入 in0(prev)/in1(cur)/in2(timestep 1ch)，输出 out0（已在 param 中确认）
 *  · native：libplayerinterp.so（android/app/src/main/cpp/player_interp.cpp + ncnn-20261020 android-vulkan）
 *  · init 加固（1.5.66）：loadLibrary 失败记录异常；nativeInit(Vulkan) 失败 → 再用 CPU 重试一次；
 *    详细失败原因记在 [lastError]（调用方写进 play.log）。
 */
object PlayerInterp {
    private const val TAG = "YanYuRemote"

    @Volatile private var libLoaded = false
    @Volatile private var libError = ""
    /** 最近一次 init 的详细失败原因（空 = 成功/无错误），供 play.log。 */
    @Volatile var lastError: String = ""

    init {
        try {
            System.loadLibrary("playerinterp")
            libLoaded = true
            AppLog.d(TAG, "[player][interp] loadLibrary ok")
        } catch (t: Throwable) {
            libError = "${t.javaClass.simpleName}: ${t.message}"
            AppLog.w(TAG, "[player][interp] loadLibrary failed: $libError", t)
        }
    }

    private external fun nativeInit(paramPath: String, binPath: String, useVulkan: Boolean): Boolean
    private external fun nativeLastError(): String
    private external fun nativeInterpolate(
        prev: ByteBuffer, cur: ByteBuffer, out: ByteBuffer, w: Int, h: Int, timestep: Float
    ): Float
    private external fun nativeRelease()

    @Volatile
    private var loaded = false

    /** 1.5.72：默认先 CPU（useVulkan=false）—— 验证 Vulkan rife.Warp 是否导致 native 崩溃；置 false 才先试 Vulkan */
    /** 1.5.74：默认先试 Vulkan（preferCpu=false）；Vulkan 首次推理若 native 崩溃，下次启动按哨兵自动改 CPU */
    @Volatile var preferCpu: Boolean = false
    /** 当前初始化成功的模式："cpu" / "vulkan"（GL 侧按模式放宽推理耗时阈值） */
    @Volatile var currentMode: String = ""
    private var ctxPrefs: android.content.SharedPreferences? = null
    @Volatile private var sentinelCleared = false

    /** 首次调用：复制 assets 模型到 filesDir → nativeInit(Vulkan)，失败再试 CPU → 记录详细原因。返回是否可用。 */
    @Synchronized
    fun init(ctx: Context): Boolean {
        if (loaded) return true
        lastError = ""
        // 1.5.74：Vulkan 崩溃哨兵 —— 上次在 Vulkan init/首帧推理时崩溃（进程被杀，缓存标志仍 true）→ 本次强制 CPU
        try {
            val sp = ctx.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            ctxPrefs = sp
            if (sp.getBoolean("yy_interp_vulkan_crash", false)) {
                preferCpu = true
                lastError = "previous Vulkan run crashed → preferCpu forced"
                AppLog.w(TAG, "[player][interp] $lastError")
            }
        } catch (_: Throwable) {
        }
        if (!libLoaded) {
            try {
                System.loadLibrary("playerinterp")
                libLoaded = true
            } catch (t: Throwable) {
                libError = "${t.javaClass.simpleName}: ${t.message}"
            }
        }
        if (!libLoaded) {
            lastError = "loadLibrary failed: $libError"
            AppLog.w(TAG, "[player][interp] $lastError")
            return false
        }
        return try {
            val dir = File(ctx.filesDir, "rife-v4.6")
            if (!dir.exists()) dir.mkdirs()
            for (n in arrayOf("flownet.param", "flownet.bin")) {
                val f = File(dir, n)
                if (!f.exists() || f.length() == 0L) {
                    ctx.assets.open("rife-v4.6/$n").use { ins ->
                        f.outputStream().use { outs -> ins.copyTo(outs) }
                    }
                }
            }
            val pf = File(dir, "flownet.param")
            val bf = File(dir, "flownet.bin")
            val pLen = pf.length()
            val bLen = bf.length()
            if (pLen <= 0L || bLen <= 0L) {
                lastError = "model files missing/empty param=$pLen bin=$bLen dir=${dir.absolutePath}"
                AppLog.w(TAG, "[player][interp] $lastError")
                return false
            }
            // 模型尺寸校验（assets 已知：param 16532B / bin 10614320B）→ 拷贝不完整则从 assets 重拷一次
            if (pLen < 8192L || bLen < 1_000_000L) {
                AppLog.w(TAG, "[player][interp] model size suspicious param=$pLen bin=$bLen → re-copy from assets")
                try {
                    for (n in arrayOf("flownet.param", "flownet.bin")) {
                        ctx.assets.open("rife-v4.6/$n").use { ins ->
                            File(dir, n).outputStream().use { outs -> ins.copyTo(outs) }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            val pp = pf.absolutePath
            val bp = bf.absolutePath
            // 1.5.74：默认先试 Vulkan（preferCpu=false）；失败再 CPU。Vulkan 尝试期间写崩溃哨兵（同步 commit），返回后清除
            var useVulkan = !preferCpu
            var sp: android.content.SharedPreferences? = null
            try { sp = ctx.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE) } catch (_: Throwable) {}
            if (useVulkan) {
                try { sp?.edit()?.putBoolean("yy_interp_vulkan_crash", true)?.commit() } catch (_: Throwable) {}
            }
            var ok = try {
                nativeInit(pp, bp, useVulkan)
            } catch (t: Throwable) {
                lastError = "nativeInit(${if (useVulkan) "vulkan" else "cpu"}) threw: ${t.javaClass.simpleName}: ${t.message}"
                AppLog.w(TAG, "[player][interp] $lastError", t)
                false
            }
            var mode = if (useVulkan) "vulkan" else "cpu"
            // 1.5.74：哨兵不清 —— 需等首次 interpolate 成功返回（infer end）后才清；若首次推理崩在 ncnn Vulkan/Warp，
            // 下次启动 prefs 里 yy_interp_vulkan_crash 仍为 true → 自动改 CPU 并写日志
            var firstErr = ""
            if (!ok) {
                val e1 = try { nativeLastError() } catch (_: Throwable) { lastError }
                firstErr = e1
                AppLog.w(TAG, "[player][interp] $mode init failed ($e1) → retry ${if (useVulkan) "CPU" else "VULKAN"}")
                useVulkan = !useVulkan
                mode = if (useVulkan) "vulkan" else "cpu"
                ok = try {
                    nativeInit(pp, bp, useVulkan)
                } catch (t: Throwable) {
                    AppLog.w(TAG, "[player][interp] nativeInit($mode) threw: ${t.javaClass.simpleName}: ${t.message}", t)
                    false
                }
                if (!ok) {
                    val e2 = try { nativeLastError() } catch (_: Throwable) { "" }
                    lastError = "init failed both modes: first=$e1 | second=$e2 | param=$pLen bin=$bLen"
                }
            }
            loaded = ok
            if (ok) {
                // 1.5.75：CPU 回退成功时保留 Vulkan 失败原因，供 play.log 看 [player] interp init ok=true mode=cpu vulkan_err=<…>
                lastError = if (mode == "cpu" && firstErr.isNotEmpty()) "vulkan_err: $firstErr" else ""
                currentMode = mode
                AppLog.d(TAG, "[player][interp] init ok mode=$mode dir=${dir.absolutePath} param=$pLen bin=$bLen")
            } else {
                AppLog.w(TAG, "[player][interp] init failed: $lastError")
            }
            ok
        } catch (t: Throwable) {
            lastError = "init exception: ${t.javaClass.simpleName}: ${t.message}"
            AppLog.w(TAG, "[player][interp] $lastError", t)
            false
        }
    }

    /** prev/cur/out = 直接 ByteBuffer（RGBA8888，w*h*4）。返回推理耗时 ms，<0 失败。 */
    fun interpolate(prev: ByteBuffer, cur: ByteBuffer, out: ByteBuffer, w: Int, h: Int, timestep: Float = 0.5f): Float {
        if (!loaded) return -1f
        return try {
            val ms = nativeInterpolate(prev, cur, out, w, h, timestep)
            if (ms >= 0f && currentMode == "vulkan" && !sentinelCleared) {
                sentinelCleared = true
                try { ctxPrefs?.edit()?.putBoolean("yy_interp_vulkan_crash", false)?.commit() } catch (_: Throwable) {}
            }
            ms
        } catch (t: Throwable) {
            AppLog.w(TAG, "[player][interp] interpolate failed: ${t.javaClass.simpleName}: ${t.message}", t)
            -1f
        }
    }

    @Synchronized
    fun release() {
        if (!loaded) return
        try {
            nativeRelease()
        } catch (_: Throwable) {
        }
        loaded = false
    }
}
