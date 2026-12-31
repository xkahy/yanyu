package com.yanyu.remote

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.util.Log
import android.os.PowerManager
import android.net.wifi.WifiManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.view.View
import android.graphics.drawable.ColorDrawable
import android.graphics.Color
import android.provider.OpenableColumns
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.Locale

class MainActivity : FlutterActivity() {
    private val channelName = "com.yanyu.remote/updater"
    private var pendingPickResult: MethodChannel.Result? = null
    private var channel: MethodChannel? = null
    // 1.5.58 修复：Flutter 引擎的 textureId 可以从 0 开始（第一个纹理就是 0），不能再用 0 当“未创建”的哨兵 —— 未创建用 -1
    companion object {
        private const val REQ_PICK_FILE = 4017
        /** 播放器（PlayActivity）：侧边栏选中其它视频时通过 onActivityResult 返回 selectedPath/selectedName。 */
        private const val REQ_PLAY = 4018

        @Volatile
        var instance: MainActivity? = null

        @Volatile
        private var crashHandlerInstalled = false

        /** 1.5.11：全局未捕获异常 → getExternalFilesDir("logs")/crash.log（同步 append+flush，崩溃时线程可能被杀；保留原 handler 链）。 */
        fun installCrashHandler(ctx: Context) {
            if (crashHandlerInstalled) return
            crashHandlerInstalled = true
            val app = ctx.applicationContext
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                try {
                    val dir = app.getExternalFilesDir("logs") ?: File(app.filesDir, "logs")
                    if (!dir.exists()) dir.mkdirs()
                    val ts = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(java.util.Date())
                    val text = "[$ts] [crash] thread=${t.name} ${e.javaClass.name}: ${e.message}\n${e.stackTraceToString()}\n"
                    java.io.FileOutputStream(File(dir, "crash.log"), true).use { out ->
                        out.write(text.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                } catch (_: Throwable) {
                }
                if (prev != null) {
                    prev.uncaughtException(t, e)
                } else {
                    android.os.Process.killProcess(android.os.Process.myPid())
                    kotlin.system.exitProcess(1)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        // 1.5.11：uv 日志落盘（getExternalFilesDir("logs")/session.log，含 Dart 经 log 方法发来的 [uv] 行）
        AppLog.init(applicationContext)
        // 1.5.11：全局崩溃日志（crash.log）+ uv/rotate/keep 日志（session.log）
        installCrashHandler(applicationContext)
        setupEdgeToEdgeWindow()
        // 1.5.8：Android 13+ 通知权限（前台服务通知显示需要；被拒绝时服务仍在跑，只是通知栏不显示）
        try {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 6018)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 1.5.1 沉浸全屏 / 挖孔铺满（消除横屏挖孔侧白边）：
     *  · 窗口背景黑色（Flutter UI 之下、挖孔/系统栏区域不透白）；
     *  · status/nav bar 透明/黑 + FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS；
     *  · API 28+ 挖孔模式 SHORT_EDGES（内容延伸到挖孔/刘海两侧），API 30+ setDecorFitsSystemWindows(false)。
     * 会话沉浸由 Flutter SystemChrome 控制（进入会话 immersiveSticky，退出 edgeToEdge）。
     */
    private fun setupEdgeToEdgeWindow() {
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.BLACK
            window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
            }
            AppLog.d("YanYuRemote", "[ui] edge-to-edge window: cutout=shortEdges decorFits=false bg=black")
        } catch (e: Exception) {
            AppLog.w("YanYuRemote", "[ui] edge-to-edge setup failed", e)
        }
    }

    override fun onDestroy() {
        // 1.5.8：配置变化/进后台不要清会话（连接/peer/保活都不动）；只有真正退出（finishing 且非配置变化）才停保活
        if (isFinishing && !isChangingConfigurations) {
            try {
                stopKeepAlive()
            } catch (_: Exception) {
            }
            // 1.5.62：真正退出时关掉 Pion ICE 桥进程
            try {
            } catch (_: Exception) {
            }
        }
        if (instance === this) instance = null
        super.onDestroy()
    }

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** 1.5.8：会话保活 —— 前台服务（通知「正在远程控制 <设备>」）+ 会话期间 WiFi/CPU 锁（切后台不断流；断开/退出释放）。 */
    fun startKeepAlive(device: String) {
        try {
            val i = Intent(this, ForegroundService::class.java).setAction(ForegroundService.ACTION_START).putExtra(ForegroundService.EXTRA_DEVICE, device)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
            AppLog.d("YanYuRemote", "[keep] startForegroundService device=$device")
        } catch (e: Exception) {
            AppLog.w("YanYuRemote", "[keep] startForegroundService failed", e)
        }
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "yanyu:remote").also {
                    it.setReferenceCounted(false)
                    it.acquire()
                }
            }
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "yanyu:remote").also {
                    it.setReferenceCounted(false)
                    it.acquire(6 * 60 * 60 * 1000L)
                }
            }
        } catch (e: Exception) {
            AppLog.w("YanYuRemote", "[keep] lock failed", e)
        }
    }

    fun stopKeepAlive() {
        try {
            ForegroundService.stop(this)
        } catch (_: Exception) {
        }
        try {
            wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
        try {
            wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        AppLog.d("YanYuRemote", "[keep] stopKeepAlive")
    }

    /** PlayActivity 的「下载到手机」→ 通知 Flutter 侧发起下载（fs_dl 存到 shared/）。 */
    fun requestDownload(name: String, path: String): Boolean {
        val ch = channel ?: return false
        if (path.isEmpty()) return false
        return try {
            ch.invokeMethod("downloadRequested", mapOf("name" to name, "path" to path))
            true
        } catch (e: Exception) {
            AppLog.w("YanYuRemote", "requestDownload failed", e)
            false
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        // 1.5.38：播放器缓冲统计通道（Dart → PlayProgressBus → PlayActivity 缓冲层/进度条）
        try {
            MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "yanyu_play_stats").setMethodCallHandler { call, res ->
                try {
                    if (call.method == "info") {
                        // 1.5.40：播放器时长/尺寸（onPrepared 后由 PlayActivity ticker 写入）
                        res.success(mapOf(
                            "durationMs" to PlayProgressBus.durationMs,
                            "videoW" to PlayProgressBus.videoW,
                            "videoH" to PlayProgressBus.videoH
                        ))
                    } else if (call.method == "net") {
                        // 1.5.40：当前网络类型 wifi / cellular / other（检测不到 → other，Dart 保守不预加载）
                        var kind = "other"
                        try {
                            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                            val net = cm?.activeNetwork
                            val caps = if (net != null) cm?.getNetworkCapabilities(net) else null
                            if (caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                                kind = when {
                                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                                    else -> "other"
                                }
                            }
                        } catch (_: Exception) {
                        }
                        res.success(kind)
                    } else if (call.method == "clearMedia3Cache") {
                        // 1.5.47：清理 SimpleCache（ExoPlayer 稀疏缓存）
                        try {
                            ExoMpCompat.clearMedia3Cache(this@MainActivity)
                            res.success(true)
                        } catch (e: Exception) {
                            res.error("CLEAR_ERR", e.message, null)
                        }
                    } else if (call.method == "stats") {
                        val buffered = (call.argument<Number>("bufferedBytes") ?: 0L).toLong()
                        val total = (call.argument<Number>("totalBytes") ?: 0L).toLong()
                        val speed = (call.argument<Number>("speedBps") ?: 0L).toLong()
                        val preload = (call.argument<Number>("preloadBytes") ?: 0L).toLong()
                        val local = call.argument<Boolean>("local") ?: false
                        val metaOnly = call.argument<Boolean>("metaOnly") ?: false
                        if (metaOnly) {
                            // 1.5.47：Dart 只提供 total/local 元信息；buffered/speed 由 ExoPlayer 单一来源提供
                            PlayProgressBus.updateMeta(total, local)
                        } else {
                            PlayProgressBus.update(buffered, total, speed, preload, local)
                        }
                        res.success(true)
                    } else {
                        res.notImplemented()
                    }
                } catch (e: Exception) {
                    res.error("STATS_ERR", e.message, null)
                }
            }
        } catch (_: Exception) {
        }
        val ch = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, channelName)
        channel = ch
        ch.setMethodCallHandler { call, result ->
            when (call.method) {
                "getExternalFilesDir" -> {
                    try {
                        val dir = getExternalFilesDir(null)
                        result.success(dir?.absolutePath)
                    } catch (e: Exception) {
                        result.error("NO_DIR", e.message ?: "无法获取应用外部存储目录", null)
                    }
                }
                "installApk" -> {
                    val path = call.argument<String>("path")
                    if (path.isNullOrEmpty()) {
                        result.error("BAD_ARGS", "缺少 APK 路径", null)
                    } else {
                        installApk(path, result)
                    }
                }
                // App 内播放（1.4.9）：同进程 PlayActivity 用 VideoView 播本地回环 HTTP 流；不跳外部 App。
                "playStream" -> {
                    val url = call.argument<String>("url")
                    val mime = call.argument<String>("mime") ?: ""
                    val title = call.argument<String>("title") ?: ""
                    if (url.isNullOrEmpty() || !url.startsWith("http")) {
                        result.error("BAD_ARGS", "缺少播放地址或地址格式不对", null)
                    } else {
                        try {
                            val intent = Intent(this, PlayActivity::class.java).apply {
                                putExtra(PlayActivity.EXTRA_URL, url)
                                putExtra(PlayActivity.EXTRA_MIME, mime)
                                putExtra(PlayActivity.EXTRA_TITLE, title)
                                putExtra(PlayActivity.EXTRA_PATH, call.argument<String>("path") ?: "")
                                // 侧边栏：当前文件夹媒体列表（JSON 字符串）+ 当前项下标
                                putExtra(PlayActivity.EXTRA_PLAYLIST, call.argument<String>("playlist") ?: "")
                                putExtra(PlayActivity.EXTRA_INDEX, call.argument<Int>("index") ?: -1)
                                // 1.5.14：本地缓存命中 → 本地文件路径（PlayActivity 直接用本地文件 + MediaPlayer 平台硬解，不走回环 HTTP）
                                putExtra(PlayActivity.EXTRA_LOCAL_PATH, call.argument<String>("localPath") ?: "")
                            }
                            startActivityForResult(intent, REQ_PLAY)
                            result.success(true)
                        } catch (e: Exception) {
                            AppLog.e("YanYuRemote", "playStream failed: url=$url", e)
                            result.error("PLAY_FAILED", "无法启动内置播放器：${e.javaClass.simpleName}: ${e.message ?: ""}", null)
                        }
                    }
                }
                // 结束正在播放的 PlayActivity（关闭预览页 / 断线 / 关闭会话时调用）
                // 系统分享面板分享已下载到手机的文件（看图器顶栏分享）
                "shareFile" -> {
                    val path = call.argument<String>("path")
                    if (path.isNullOrEmpty()) {
                        result.error("BAD_ARGS", "缺少文件路径", null)
                    } else {
                        val file = File(path)
                        if (!file.exists()) {
                            result.error("NOT_FOUND", "文件不存在", null)
                        } else {
                            try {
                                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                                val ext = file.extension.lowercase(Locale.ROOT)
                                val mime = mimeForExt(ext) ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = mime
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                startActivity(Intent.createChooser(send, "分享文件"))
                                result.success(true)
                            } catch (e: Exception) {
                                AppLog.e("YanYuRemote", "shareFile failed: path=$path", e)
                                result.error("SHARE_FAILED", "分享失败：${e.javaClass.simpleName}: ${e.message ?: ""}", null)
                            }
                        }
                    }
                }
                "fgStart" -> {
                            try {
                                startKeepAlive(call.argument<String>("device") ?: "远程设备")
                                result.success(true)
                            } catch (e: Exception) {
                                AppLog.w("YanYuRemote", "[keep] fgStart failed", e)
                                result.success(false)
                            }
                        }
                        "fgStop" -> {
                            try {
                                stopKeepAlive()
                            } catch (_: Exception) {
                            }
                            result.success(true)
                        }
                        "stopPlayback" -> {
                    try {
                        result.success(PlayActivity.stopActive())
                    } catch (e: Exception) {
                        AppLog.w("YanYuRemote", "stopPlayback failed", e)
                        result.success(false)
                    }
                }
                "openUrl" -> {
                    val url = call.argument<String>("url")
                    if (url.isNullOrEmpty()) {
                        result.error("BAD_ARGS", "缺少链接", null)
                    } else {
                        try {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(intent)
                            result.success(true)
                        } catch (e: Exception) {
                            // 媒体在线播放用 ACTION_VIEW 打开 http://127.0.0.1:<port>/v/...：无可用播放器/浏览器时把真实异常回传
                            AppLog.e("YanYuRemote", "openUrl failed: url=$url", e)
                            result.error("OPEN_URL_FAILED", "打开失败：${e.javaClass.simpleName}: ${e.message ?: "无法打开浏览器"}（$url）", null)
                        }
                    }
                }
                "canInstall" -> {
                    val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        packageManager.canRequestPackageInstalls()
                    } else {
                        true
                    }
                    result.success(ok)
                }
                "openInstallSettings" -> {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                            startActivity(intent)
                            result.success(true)
                        } else {
                            result.success(false)
                        }
                    } catch (e: Exception) {
                        result.error("OPEN_SETTINGS_FAILED", e.message ?: "无法打开系统设置", null)
                    }
                }
                "getCacheDir" -> {
                    try {
                        result.success(cacheDir?.absolutePath)
                    } catch (e: Exception) {
                        result.error("NO_DIR", e.message ?: "无法获取应用缓存目录", null)
                    }
                }
                // 1.5.2：Dart 诊断日志（连接流程/未捕获异常）→ Logcat YanYuRemote
                "log" -> {
                    try {
                        val msg = call.argument<String>("msg") ?: ""
                        for (line in msg.split('\n')) {
                            if (line.isNotEmpty()) AppLog.d("YanYuRemote", line)
                        }
                    } catch (_: Exception) {
                    }
                    result.success(true)
                }
                "decodeGbk" -> {
                    val data = call.argument<ByteArray>("bytes")
                    if (data == null) {
                        result.error("BAD_ARGS", "缺少文本数据", null)
                    } else {
                        try {
                            result.success(String(data, charset("GBK")))
                        } catch (e: Exception) {
                            result.success(null)
                        }
                    }
                }
                "pickFile" -> {
                    pickFile(result)
                }
                "openFile" -> {
                    val path = call.argument<String>("path")
                    if (path.isNullOrEmpty()) {
                        result.error("BAD_ARGS", "缺少文件路径", null)
                    } else {
                        openFile(path, result)
                    }
                }
                else -> result.notImplemented()
            }
        }
    }

    /**
     * 共享文件上传：系统文件选择器（ACTION_OPEN_DOCUMENT，任意 mime 类型）。
     * 选中后把 content Uri 的内容复制到 app cacheDir，返回 {path, name, size}；用户取消返回 null。
     */
    private fun pickFile(result: MethodChannel.Result) {
        if (pendingPickResult != null) {
            result.error("BUSY", "已有文件选择在进行中", null)
            return
        }
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            pendingPickResult = result
            startActivityForResult(intent, REQ_PICK_FILE)
        } catch (e: Exception) {
            pendingPickResult = null
            result.error("PICK_FAILED", e.message ?: "无法打开系统文件选择器", null)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PLAY) {
            // 播放器侧边栏选了其它视频 → 通过 channel playSelected 通知 Flutter 切流（重新起回环流 + playStream）
            if (resultCode == Activity.RESULT_OK) {
                val selPath = data?.getStringExtra(PlayActivity.EXTRA_SELECTED_PATH) ?: ""
                val selName = data?.getStringExtra(PlayActivity.EXTRA_SELECTED_NAME) ?: ""
                if (selPath.isNotEmpty()) {
                    try {
                        channel?.invokeMethod("playSelected", mapOf("path" to selPath, "name" to selName))
                    } catch (e: Exception) {
                        AppLog.w("YanYuRemote", "playSelected notify failed", e)
                    }
                }
            }
            return
        }
        if (requestCode != REQ_PICK_FILE) return
        val result = pendingPickResult ?: return
        pendingPickResult = null
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            result.success(null)
            return
        }
        try {
            var name = "file"
            var size = -1L
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0 && !c.isNull(ni)) {
                        val n = c.getString(ni)
                        if (!n.isNullOrEmpty()) name = n
                    }
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
            val safe = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").ifEmpty { "file" }
            val dest = File(cacheDir, "upload_" + System.currentTimeMillis() + "_" + safe)
            val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("无法读取所选文件")
            input.use { ins ->
                dest.outputStream().use { outs -> ins.copyTo(outs, 64 * 1024) }
            }
            val actualSize = dest.length()
            result.success(mapOf("path" to dest.absolutePath, "name" to name, "size" to actualSize, "declaredSize" to size))
        } catch (e: Exception) {
            result.error("PICK_COPY_FAILED", e.message ?: "读取所选文件失败", null)
        }
    }

    /**
     * 打开已下载到应用外部私有目录 shared/ 的文件：FileProvider uri + ACTION_VIEW + 按扩展名设置 MIME。
     * file_paths.xml 已含 external-files-path "."。
     */
    private fun openFile(path: String, result: MethodChannel.Result) {
        try {
            val file = File(path)
            if (!file.exists()) {
                result.error("NOT_FOUND", "文件不存在", null)
                return
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val ext = file.extension.lowercase(Locale.ROOT)
            // 视频/音频明确指定 MIME（mkv/webm/avi/mov 等系统 MimeTypeMap 可能不识别，播放器匹配不到视频）
            val mediaMime = when (ext) {
                "mp4" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "avi" -> "video/x-msvideo"
                "mov" -> "video/quicktime"
                "m4v" -> "video/x-m4v"
                "3gp" -> "video/3gpp"
                "mp3" -> "audio/mpeg"
                "m4a" -> "audio/mp4"
                "wav" -> "audio/x-wav"
                "flac" -> "audio/flac"
                "aac" -> "audio/aac"
                "ogg" -> "audio/ogg"
                "opus" -> "audio/opus"
                "wma" -> "audio/x-ms-wma"
                else -> null
            }
            val mime = mediaMime ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            // 部分目标应用不会自动获得 Uri 读权限：显式授权给所有能处理该 Intent 的应用。
            val resolved = packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            for (ri in resolved) {
                grantUriPermission(ri.activityInfo.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
            result.success(true)
        } catch (e: ActivityNotFoundException) {
            AppLog.w("YanYuRemote", "openFile: no viewer for path=$path", e)
            result.error("NO_VIEWER", "没有可打开该文件的应用（${e.message ?: e.javaClass.simpleName}）", null)
        } catch (e: Exception) {
            // FileProvider.getUriForFile 在 file_paths.xml 未覆盖该路径时会抛 IllegalArgumentException：
            // 这里把真实异常（类型 + 消息）写日志并原样回传给 Dart，便于定位（如 cacheDir/preview 未配置 cache-dir）。
            AppLog.e("YanYuRemote", "openFile failed: path=$path", e)
            result.error("OPEN_FILE_FAILED", "打开文件失败：${e.javaClass.simpleName}: ${e.message ?: "无详细信息"}", null)
        }
    }

    /**
     * 用 FileProvider 把应用外部私有目录里的 APK 暴露给系统安装器，
     * 通过 ACTION_VIEW + application/vnd.android.package-archive 拉起安装界面。
     */
    private fun installApk(path: String, result: MethodChannel.Result) {
        try {
            val file = File(path)
            if (!file.exists()) {
                result.error("NOT_FOUND", "安装包文件不存在，请重新下载", null)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                result.error("NEED_PERMISSION", "请先允许“妍宇远程”安装未知来源应用", null)
                return
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
            result.success(true)
        } catch (e: ActivityNotFoundException) {
            result.error("NO_INSTALLER", "没有可用的系统安装器，请用浏览器打开下载页", null)
        } catch (e: Exception) {
            result.error("INSTALL_FAILED", e.message ?: "拉起系统安装器失败", null)
        }
    }

    /** 常见媒体/图片扩展名 → MIME（分享用；MimeTypeMap 可能不识别 mkv/webm 等）。 */
    private fun mimeForExt(ext: String): String? = when (ext) {
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "m4v" -> "video/x-m4v"
        "3gp" -> "video/3gpp"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/x-wav"
        "flac" -> "audio/flac"
        "aac" -> "audio/aac"
        "ogg" -> "audio/ogg"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "txt", "log", "md" -> "text/plain"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        else -> null
    }
}
