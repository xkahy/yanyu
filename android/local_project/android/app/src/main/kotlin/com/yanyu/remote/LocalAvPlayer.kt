package com.yanyu.remote

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 1.5.3 内置播放器底层（照系统播放器的路：MediaExtractor + MediaCodec 平台硬解 + SurfaceView；不用 MediaPlayer/VideoView、不引第三方）：
 *  · 数据源 HttpRangeDataSource（MediaDataSource）：对本地回环流 127.0.0.1 发 HTTP Range 请求（readAt(position)/getSize()），
 *    moov 在文件尾（非 faststart）也没问题：extractor 先 Range 读 moov，再读 mdat；
 *  · 轨道：video/（video/hevc=hvc1/hev1、video/avc=h264）与 audio/（audio/mp4a-latm=AAC）；
 *  · 视频：MediaCodecList(REGULAR_CODECS) 选 mime 匹配的解码器，硬解优先（isHardwareAccelerated），
 *    configure(format, surface, null, 0)（csd-0/csd-1 由 extractor 的 MediaFormat 带入，hvc1/hev1 都处理）→ 喂 sampleTime/flags →
 *    releaseOutputBuffer(idx, true) 渲染到 SurfaceView；HEVC 与 H.264 同一路径；
 *  · 音频：AAC 解码 → AudioTrack（PCM 16bit，按解码输出采样率/声道）；AudioTrack 阻塞写作为播放时钟（音画同步基准）；无音轨时按 PTS 实时节拍；
 *  · 暂停/恢复/seek（extractor.seekTo(CLOSEST_SYNC) + codec.flush + 重喂）/播完/错误 回调 PlayActivity。
 * 日志（YanYuRemote）：[play] tracks v=hevc a=aac、[play] hevc codec=名字 hw=true、[play] first frame、[play] error code=…
 */
class LocalAvPlayer(private val url: String, private val surface: Surface, private val listener: Listener) {
    interface Listener {
        fun onPrepared(durationMs: Int, videoW: Int, videoH: Int, videoCodec: String, audioCodec: String)
        fun onSizeChanged(w: Int, h: Int)
        fun onFirstFrame()
        fun onCompleted()
        fun onError(code: String, humanText: String)
    }

    companion object {
        private const val TAG = "YanYuRemote"

        fun trackShort(mime: String): String {
            val m = mime.lowercase()
            return when {
                m.contains("hevc") -> "hevc"
                m.contains("avc") || m.contains("h264") -> "h264"
                m.contains("mp4a") || m.contains("aac") -> "aac"
                m.contains("mpeg") -> "mp3"
                m.isEmpty() -> "none"
                else -> m.substringAfter('/')
            }
        }

        /** 选解码器：REGULAR_CODECS 里 mime 匹配的解码器，硬解优先（API29+ isHardwareAccelerated）。返回 (名称, 是否硬解)。 */
        fun pickDecoder(mime: String): Pair<String, Boolean>? {
            var hw: Pair<String, Boolean>? = null
            var sw: Pair<String, Boolean>? = null
            try {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                for (info in list.codecInfos) {
                    if (info.isEncoder) continue
                    val ok = try {
                        info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
                    } catch (_: Exception) {
                        false
                    }
                    if (!ok) continue
                    val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try {
                            info.isHardwareAccelerated
                        } catch (_: Exception) {
                            true
                        }
                    } else true
                    if (isHw && hw == null) hw = Pair(info.name, true)
                    if (!isHw && sw == null) sw = Pair(info.name, false)
                }
            } catch (e: Exception) {
                Log.w(TAG, "[play] pickDecoder failed mime=$mime: $e")
            }
            return hw ?: sw
        }
    }

    /** HTTP Range 数据源（MediaDataSource）：readAt(position) → GET Range: bytes=position-(position+size-1) → 206。 */
    class HttpRangeDataSource(private val baseUrl: String) : MediaDataSource() {
        @Volatile
        private var closed = false
        private var totalSize = -1L

        private fun openRange(start: Long, end: Long): HttpURLConnection {
            val conn = URL(baseUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 12000
            conn.setRequestProperty("Range", "bytes=$start-$end")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.useCaches = false
            return conn
        }

        override fun getSize(): Long {
            if (totalSize >= 0) return totalSize
            var conn: HttpURLConnection? = null
            try {
                conn = openRange(0, 0)
                conn.connect()
                val code = conn.responseCode
                val cr = conn.getHeaderField("Content-Range")
                if (cr != null) {
                    val slash = cr.lastIndexOf('/')
                    if (slash >= 0) {
                        val t = cr.substring(slash + 1).trim().toLongOrNull() ?: -1L
                        if (t > 0) totalSize = t
                    }
                }
                if (totalSize < 0) {
                    val cl = conn.contentLengthLong
                    if (cl > 0) totalSize = cl
                }
                if (totalSize < 0) totalSize = 0
                Log.d(TAG, "[play] range size=$totalSize code=$code cr=$cr")
            } catch (e: Exception) {
                Log.w(TAG, "[play] range getSize failed: $e")
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
            return if (totalSize > 0) totalSize else -1L
        }

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (closed) throw IOException("closed")
            if (size <= 0) return 0
            if (position < 0) return -1
            val end = position + size - 1
            var conn: HttpURLConnection? = null
            try {
                conn = openRange(position, end)
                val code = conn.responseCode
                if (code == 416) return -1
                if (code != 206 && code != 200) throw IOException("http $code")
                val input = conn.inputStream
                if (code == 200 && position > 0) {
                    var skip = position
                    while (skip > 0) {
                        val sk = input.skip(skip)
                        if (sk <= 0) {
                            if (input.read() < 0) return -1
                            skip -= 1
                        } else {
                            skip -= sk
                        }
                    }
                }
                var total = 0
                while (total < size) {
                    val n = input.read(buffer, offset + total, size - total)
                    if (n < 0) break
                    total += n
                }
                return if (total == 0) -1 else total
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException(e)
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }

        override fun close() {
            closed = true
        }
    }

    private var extractor: MediaExtractor? = null
    private var dataSource: HttpRangeDataSource? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var videoMime = ""
    private var audioMime = ""
    private var videoW = 0
    private var videoH = 0
    private var videoCropW = 0
    private var videoCropH = 0
    private var durationMs = 0
    private var videoCodecName = ""
    private var videoHw = false

    @Volatile
    private var running = false
    @Volatile
    private var paused = false
    @Volatile
    private var released = false
    @Volatile
    private var seekUs = -1L
    @Volatile
    private var posMs = 0
    @Volatile
    private var positionUs = 0L
    @Volatile
    private var firstFrameSent = false
    @Volatile
    private var videoEos = false
    @Volatile
    private var audioEos = false
    private var thread: Thread? = null
    private var wallStartNs = 0L
    private var basePtsUs = 0L

    val positionMs: Int get() = posMs
    val duration: Int get() = durationMs

    /** 是否正在播放（未暂停、未结束、未释放）。 */
    fun isPlaying(): Boolean = running && !paused && !released

    fun start() {
        running = true
        val t = Thread({ runLoop() }, "play-av")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun setPaused(p: Boolean) {
        paused = p
    }

    fun seekTo(ms: Int) {
        seekUs = ms.toLong().coerceAtLeast(0L) * 1000L
    }

    fun stop() {
        running = false
        released = true
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(800)
            } catch (_: Exception) {
            }
        }
        try {
            videoCodec?.let {
                try {
                    it.stop()
                } catch (_: Exception) {
                }
                try {
                    it.release()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        videoCodec = null
        try {
            audioCodec?.let {
                try {
                    it.stop()
                } catch (_: Exception) {
                }
                try {
                    it.release()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        audioCodec = null
        try {
            audioTrack?.let {
                try {
                    it.pause()
                } catch (_: Exception) {
                }
                try {
                    it.flush()
                } catch (_: Exception) {
                }
                it.release()
            }
        } catch (_: Exception) {
        }
        audioTrack = null
        try {
            extractor?.release()
        } catch (_: Exception) {
        }
        extractor = null
        try {
            dataSource?.close()
        } catch (_: Exception) {
        }
        dataSource = null
    }

    private fun fail(code: String, human: String) {
        if (released) return
        Log.e(TAG, "[play] error code=$code human=$human url=$url")
        try {
            listener.onError(code, human)
        } catch (_: Exception) {
        }
        try {
            stopInternal()
        } catch (_: Exception) {
        }
    }

    private fun stopInternal() {
        running = false
        try {
            videoCodec?.let {
                try {
                    it.stop()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun runLoop() {
        try {
            val ds = HttpRangeDataSource(url)
            dataSource = ds
            val ex = MediaExtractor()
            extractor = ex
            ex.setDataSource(ds)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val m = (f.getString(MediaFormat.KEY_MIME) ?: "").lowercase()
                if (videoTrackIndex < 0 && m.startsWith("video/")) {
                    videoTrackIndex = i
                    videoMime = m
                    videoW = if (f.containsKey(MediaFormat.KEY_WIDTH)) f.getInteger(MediaFormat.KEY_WIDTH) else 0
                    videoH = if (f.containsKey(MediaFormat.KEY_HEIGHT)) f.getInteger(MediaFormat.KEY_HEIGHT) else 0
                    if (f.containsKey("crop-right") && f.containsKey("crop-left")) {
                        videoCropW = f.getInteger("crop-right") - f.getInteger("crop-left") + 1
                    }
                    if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) {
                        videoCropH = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1
                    }
                } else if (audioTrackIndex < 0 && m.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioMime = m
                }
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    val d = f.getLong(MediaFormat.KEY_DURATION) / 1000L
                    if (d > durationMs) durationMs = d.toInt()
                }
            }
            Log.d(TAG, "[play] tracks v=${trackShort(videoMime)}($videoW×$videoH) a=${trackShort(audioMime)} dur=$durationMs url=$url")
            if (videoTrackIndex < 0 && audioTrackIndex < 0) {
                fail("no_track", "文件里没有可播放的音视频轨道")
                return
            }
            if (videoTrackIndex >= 0) {
                val vf = ex.getTrackFormat(videoTrackIndex)
                val picked = pickDecoder(videoMime)
                if (picked == null) {
                    val name = trackShort(videoMime).uppercase()
                    fail("no_decoder", "这台手机没有可用的 $name 解码器，无法播放；可用系统播放器打开")
                    return
                }
                videoCodecName = picked.first
                videoHw = picked.second
                Log.d(TAG, "[play] ${trackShort(videoMime)} codec=$videoCodecName hw=$videoHw mime=$videoMime csd0=${vf.containsKey("csd-0")} csd1=${vf.containsKey("csd-1")}")
                val vc = MediaCodec.createByCodecName(videoCodecName)
                vc.configure(vf, surface, null, 0)
                vc.start()
                videoCodec = vc
                ex.selectTrack(videoTrackIndex)
            }
            if (audioTrackIndex >= 0) {
                val af = ex.getTrackFormat(audioTrackIndex)
                val ac = MediaCodec.createDecoderByType(audioMime.ifEmpty { "audio/mp4a-latm" })
                ac.configure(af, null, null, 0)
                ac.start()
                audioCodec = ac
                ex.selectTrack(audioTrackIndex)
            }
            val w = if (videoCropW > 0) videoCropW else videoW
            val h = if (videoCropH > 0) videoCropH else videoH
            listener.onPrepared(durationMs, w, h, trackShort(videoMime), trackShort(audioMime))
            readingLoop(ex)
        } catch (e: Exception) {
            fail("exception", "播放器异常：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun readingLoop(ex: MediaExtractor) {
        val vc = videoCodec
        val ac = audioCodec
        val vInfo = MediaCodec.BufferInfo()
        val aInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var eosQueuedVideo = false
        var eosQueuedAudio = false
        wallStartNs = System.nanoTime()
        basePtsUs = 0
        while (running && !released) {
            // ---- seek：extractor.seekTo(CLOSEST_SYNC) + codec.flush + 重喂
            val targetUs = seekUs
            if (targetUs >= 0) {
                seekUs = -1L
                try {
                    vc?.flush()
                } catch (e: Exception) {
                    Log.w(TAG, "[play] video flush failed: $e")
                }
                try {
                    ac?.flush()
                } catch (e: Exception) {
                    Log.w(TAG, "[play] audio flush failed: $e")
                }
                try {
                    audioTrack?.pause()
                } catch (_: Exception) {
                }
                try {
                    audioTrack?.flush()
                } catch (_: Exception) {
                }
                try {
                    ex.seekTo(targetUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                } catch (e: Exception) {
                    Log.w(TAG, "[play] seek failed: $e")
                }
                firstFrameSent = false
                videoEos = false
                audioEos = false
                inputDone = false
                eosQueuedVideo = false
                eosQueuedAudio = false
                posMs = (targetUs / 1000L).toInt()
                positionUs = targetUs
                wallStartNs = System.nanoTime()
                basePtsUs = targetUs
                Log.d(TAG, "[play] seek us=$targetUs")
            }
            if (paused) {
                try {
                    audioTrack?.pause()
                } catch (_: Exception) {
                }
                sleepQuiet(15)
                continue
            }
            // ---- 喂 sample（每轮最多一个，音频/视频共用同一个 extractor 顺序读）
            if (!inputDone) {
                val idx = ex.sampleTrackIndex
                if (idx < 0) {
                    inputDone = true
                } else {
                    val codec = if (idx == videoTrackIndex) vc else ac
                    if (codec != null) {
                        val inIdx = try {
                            codec.dequeueInputBuffer(2000)
                        } catch (_: Exception) {
                            -1
                        }
                        if (inIdx >= 0) {
                            val ib = codec.getInputBuffer(inIdx)
                            if (ib == null) {
                                try {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0, 0)
                                } catch (_: Exception) {
                                }
                            } else {
                                ib.clear()
                                val n = try {
                                    ex.readSampleData(ib, 0)
                                } catch (_: Exception) {
                                    -1
                                }
                                val pts = ex.sampleTime
                                val sync = (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                val flags = if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                if (n < 0) {
                                    try {
                                        codec.queueInputBuffer(inIdx, 0, 0, 0, 0)
                                    } catch (_: Exception) {
                                    }
                                    inputDone = true
                                } else {
                                    try {
                                        codec.queueInputBuffer(inIdx, 0, n, pts, flags)
                                    } catch (e: Exception) {
                                        Log.w(TAG, "[play] queueInputBuffer failed: $e")
                                    }
                                    if (idx == videoTrackIndex) {
                                        positionUs = pts
                                        posMs = (pts / 1000L).toInt().coerceAtLeast(0)
                                    }
                                    ex.advance()
                                }
                            }
                        }
                    } else {
                        ex.advance()
                    }
                }
                if (inputDone) {
                    if (vc != null && !eosQueuedVideo) {
                        queueEos(vc)
                        eosQueuedVideo = true
                    }
                    if (ac != null && !eosQueuedAudio) {
                        queueEos(ac)
                        eosQueuedAudio = true
                    }
                    if (ac != null) {
                        try {
                            audioTrack?.play()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            // ---- 取视频输出 → releaseOutputBuffer(idx, true) 渲染到 Surface（SurfaceView）
            if (vc != null && !videoEos) {
                try {
                    var guard = 0
                    while (guard++ < 8) {
                        val outIdx = vc.dequeueOutputBuffer(vInfo, 0)
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val f = vc.outputFormat
                            val w = if (f.containsKey(MediaFormat.KEY_WIDTH)) f.getInteger(MediaFormat.KEY_WIDTH) else 0
                            val h = if (f.containsKey(MediaFormat.KEY_HEIGHT)) f.getInteger(MediaFormat.KEY_HEIGHT) else 0
                            val cw = if (f.containsKey("crop-right") && f.containsKey("crop-left")) f.getInteger("crop-right") - f.getInteger("crop-left") + 1 else w
                            val ch = if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1 else h
                            if (cw > 0 && ch > 0 && (cw != videoW || ch != videoH)) {
                                videoW = cw
                                videoH = ch
                                listener.onSizeChanged(cw, ch)
                            }
                        } else if (outIdx >= 0) {
                            if ((vInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                try {
                                    vc.releaseOutputBuffer(outIdx, false)
                                } catch (_: Exception) {
                                }
                                videoEos = true
                                break
                            }
                            try {
                                vc.releaseOutputBuffer(outIdx, true)
                            } catch (_: Exception) {
                            }
                            if (!firstFrameSent) {
                                firstFrameSent = true
                                Log.d(TAG, "[play] first frame")
                                try {
                                    listener.onFirstFrame()
                                } catch (_: Exception) {
                                }
                            }
                        } else {
                            break
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "[play] video output error: $e")
                }
            }
            // ---- 取音频输出 → AudioTrack.write（阻塞写 = 播放时钟，音画同步基准）
            if (ac != null && !audioEos) {
                try {
                    var guard = 0
                    while (guard++ < 8) {
                        val outIdx = ac.dequeueOutputBuffer(aInfo, 0)
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val f = ac.outputFormat
                            val rate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
                            val ch = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                            val enc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                            Log.d(TAG, "[play] audio out rate=$rate ch=$ch enc=$enc")
                            createAudioTrack(rate, ch, enc)
                        } else if (outIdx >= 0) {
                            if ((aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                try {
                                    ac.releaseOutputBuffer(outIdx, false)
                                } catch (_: Exception) {
                                }
                                audioEos = true
                                break
                            }
                            val ob = ac.getOutputBuffer(outIdx)
                            val at = audioTrack
                            if (ob != null && at != null && aInfo.size > 0) {
                                val pcm = ByteArray(aInfo.size)
                                ob.position(aInfo.offset)
                                ob.get(pcm, 0, aInfo.size)
                                try {
                                    if (paused) {
                                        at.pause()
                                    } else {
                                        at.write(pcm, 0, pcm.size)
                                    }
                                } catch (e: Exception) {
                                    Log.w(TAG, "[play] audio write failed: $e")
                                }
                            }
                            try {
                                ac.releaseOutputBuffer(outIdx, false)
                            } catch (_: Exception) {
                            }
                        } else {
                            break
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "[play] audio output error: $e")
                }
            }
            // ---- 结束判定：输入耗尽且音视频输出 EOS，音频还需播放完缓冲
            val vDone = vc == null || videoEos
            val aDone = ac == null || audioEos
            if (inputDone && vDone && aDone) {
                if (ac != null) {
                    // 让音频缓冲播完
                    try {
                        audioTrack?.stop()
                    } catch (_: Exception) {
                    }
                }
                Log.d(TAG, "[play] eos")
                if (!released) {
                    try {
                        listener.onCompleted()
                    } catch (_: Exception) {
                    }
                }
                running = false
                break
            }
            // ---- 无音轨：按视频 PTS 与墙钟节拍（避免无时钟狂奔）
            if (ac == null && vc != null) {
                val targetNs = (positionUs - basePtsUs) * 1000L
                val elapsedNs = System.nanoTime() - wallStartNs
                val aheadNs = targetNs - elapsedNs
                if (aheadNs > 4_000_000L) {
                    sleepQuiet(((aheadNs - 2_000_000L) / 1_000_000L).coerceAtMost(20L).toInt())
                }
            }
        }
    }

    private fun createAudioTrack(rate: Int, channels: Int, encoding: Int) {
        if (audioTrack != null) return
        try {
            val chMask = if (channels <= 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(rate, chMask, encoding).coerceAtLeast(rate * 2 * channels)
            val at = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(rate)
                        .setChannelMask(chMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            at.play()
            audioTrack = at
            Log.d(TAG, "[play] audio track rate=$rate ch=$channels buf=$minBuf")
        } catch (e: Exception) {
            Log.w(TAG, "[play] createAudioTrack failed: $e")
        }
    }

    private fun queueEos(codec: MediaCodec) {
        try {
            val inIdx = codec.dequeueInputBuffer(20000)
            if (inIdx >= 0) codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        } catch (_: Exception) {
        }
    }

    private fun sleepQuiet(ms: Int) {
        try {
            Thread.sleep(ms.toLong().coerceAtLeast(1L))
        } catch (_: InterruptedException) {
        }
    }
}
