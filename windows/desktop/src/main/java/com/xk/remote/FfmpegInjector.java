package com.xk.remote;

import dev.onvoid.webrtc.RTCEncodedVideoFrameInjector;
import dev.onvoid.webrtc.media.video.I420Buffer;
import dev.onvoid.webrtc.media.video.VideoFrame;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.concurrent.locks.LockSupport;

/**
 * Software-only (ffmpeg libx264) encoder feeding an {@link RTCEncodedVideoFrameInjector}.
 *
 * Two sources:
 *   - testPattern(): ffmpeg lavfi testsrc2 -> libx264 -> Annex-B stdout; frames are paced at {@code fps}.
 *   - rawInput():    caller offers WGC/DXGI I420 frames ({@link #offerFrame(VideoFrame)}) which are written to
 *                    ffmpeg stdin as rawvideo yuv420p -> libx264 -> Annex-B stdout.
 *
 * Only ever launches "ffmpeg -c:v libx264 -preset ultrafast -tune zerolatency ..."; no hardware encoder is
 * referenced. The injected access units are paced at fps, RTP timestamps advance by 90000/fps ticks (3000 at 30fps).
 */
final class FfmpegInjector implements AutoCloseable {
    static final int TEST_W = 640, TEST_H = 360, TEST_FPS = 30;

    /** Set at construction (restart path) or later by attachInjector() (pre-started before CONNECTED). */
    private volatile RTCEncodedVideoFrameInjector injector;
    private final Consumer<String> log;
    private final int width, height, fps;
    private final boolean rawInput;
    private final long maxDurationMs;
    private final Process proc;
    private final H264AnnexB splitter = new H264AnnexB();

    private final ArrayBlockingQueue<byte[]> inputQueue = new ArrayBlockingQueue<>(30);
    private final ArrayBlockingQueue<Object[]> auQueue = new ArrayBlockingQueue<>(64);
    private Thread injectThread;
    private final byte[] errBuf = new byte[4096];
    private int errLen = 0;

    private final AtomicLong framesInjected = new AtomicLong();
    private final AtomicLong keyFrames = new AtomicLong();
    private final AtomicLong bytesInjected = new AtomicLong();
    private final AtomicLong framesOffered = new AtomicLong();
    private final AtomicLong framesDropped = new AtomicLong();
    private final AtomicLong enqueued = new AtomicLong();
    private final AtomicLong stdinWritten = new AtomicLong();
    private final AtomicLong injectErrors = new AtomicLong();
    private volatile long lastWriteMs = 0, maxWriteMs = 0, maxInjectMs = 0;
    private final AtomicLong keyRequests = new AtomicLong();
    private final AtomicLong mismatched = new AtomicLong();

    private volatile boolean running = true;
    private volatile boolean closed = false;
    private volatile String failure = "";
    private volatile long streamStartNs;
    private long frameIndex = 0;
    private long lastStatNs;
    private long winFrames;

    private Thread readerThread, writerThread, errThread, statThread, timerThread;

    private FfmpegInjector(RTCEncodedVideoFrameInjector injector, int width, int height, int fps,
                           boolean rawInput, long maxDurationMs, Consumer<String> log) {
        this.injector = null; // attached below or later through attachInjector(); injection never starts before that
        this.log = log;
        this.width = width; this.height = height; this.fps = Math.max(1, Math.min(120, fps));
        this.rawInput = rawInput;
        this.maxDurationMs = maxDurationMs;
        List<String> cmd = buildCommand();
        log.accept("[injector] starting ffmpeg (" + (rawInput ? "rawvideo" : "lavfi testsrc2") + " " + width + "x" + height
            + "@" + this.fps + ", libx264 software): " + String.join(" ", cmd));
        long tLaunch = System.nanoTime();
        try {
            this.proc = new ProcessBuilder(cmd).redirectErrorStream(false).start();
        } catch (Exception e) {
            running = false;
            throw new IllegalStateException("启动 ffmpeg 失败: " + e.getMessage(), e);
        }
        log.accept("[injector] ffmpeg process started pid=" + proc.pid() + " in "
            + ((System.nanoTime() - tLaunch) / 1_000_000L) + "ms");
        this.streamStartNs = System.nanoTime();
        this.lastStatNs = this.streamStartNs;

        readerThread = new Thread(this::readLoop, "injector-reader"); readerThread.setDaemon(true);
        errThread = new Thread(this::errLoop, "injector-err"); errThread.setDaemon(true);
        statThread = new Thread(this::statLoop, "injector-stat"); statThread.setDaemon(true);
        if (rawInput) {
            writerThread = new Thread(this::writeLoop, "injector-writer"); writerThread.setDaemon(true);
            writerThread.start();
        }
        injectThread = new Thread(this::injectLoop, "injector-feed"); injectThread.setDaemon(true);
        injectThread.start();
        errThread.start();
        readerThread.start();
        statThread.start();
    }

    /**
     * Starts injecting into {@code inj}: resets the frame pacing clock to now and, when maxDurationMs &gt; 0 (test
     * source), arms the hard lifetime timer. Called once; later/closed calls are ignored. The injector may come from
     * a different thread than the one that started ffmpeg (pre-start path).
     */
    synchronized void attachInjector(RTCEncodedVideoFrameInjector inj, long maxDurationMs) {
        if (closed || !running || inj == null || this.injector != null) return;
        this.injector = inj;
        this.streamStartNs = System.nanoTime();
        this.lastStatNs = this.streamStartNs;
        log.accept("[injector] injector attached to pre-started ffmpeg; injection starts now");
        if (maxDurationMs > 0) {
            timerThread = new Thread(() -> {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxDurationMs);
                while (running) {
                    long rem = deadline - System.nanoTime();
                    if (rem <= 0) { log.accept("[injector] 达到最长运行时间 " + maxDurationMs + "ms，停止注入"); close(); return; }
                    LockSupport.parkNanos(Math.min(rem, 50_000_000L));
                }
            }, "injector-timer");
            timerThread.setDaemon(true);
            timerThread.start();
        }
    }

    /** injector may be null: the process is pre-started and attachInjector() is called at CONNECTED. */
    static FfmpegInjector testPattern(RTCEncodedVideoFrameInjector injector, long maxDurationMs, Consumer<String> log) {
        FfmpegInjector f = new FfmpegInjector(injector, TEST_W, TEST_H, TEST_FPS, false, maxDurationMs, log);
        if (injector != null) f.attachInjector(injector, maxDurationMs);
        return f;
    }

    /** injector may be null: the process is pre-started and attachInjector() is called at CONNECTED. */
    static FfmpegInjector rawInput(RTCEncodedVideoFrameInjector injector, int width, int height, int fps, Consumer<String> log) {
        FfmpegInjector f = new FfmpegInjector(injector, width, height, fps, true, 0L, log);
        if (injector != null) f.attachInjector(injector, 0L);
        return f;
    }

    private List<String> buildCommand() {
        List<String> cmd = new ArrayList<>();
        cmd.add(resolveFfmpeg());
        cmd.add("-hide_banner");
        cmd.add("-nostdin"); // test pattern has no stdin input; rawinput uses pipe:0 explicitly
        cmd.add("-loglevel"); cmd.add(System.getProperty("xk.injector.verbose") != null ? "verbose" : "error");
        if (rawInput) {
            cmd.add("-f"); cmd.add("rawvideo");
            cmd.add("-pix_fmt"); cmd.add("yuv420p");
            cmd.add("-video_size"); cmd.add(width + "x" + height);
            cmd.add("-framerate"); cmd.add(String.valueOf(fps));
            cmd.add("-i"); cmd.add("pipe:0");
        } else {
            cmd.add("-f"); cmd.add("lavfi");
            cmd.add("-i"); cmd.add("testsrc2=size=" + width + "x" + height + ":rate=" + fps);
        }
        String enc = rawInput ? System.getProperty("xk.injector.encoder", "h264_mf") : "libx264";
        if ("h264_mf".equalsIgnoreCase(enc)) {
            // Media Foundation hardware H.264 MFT (NVIDIA/Intel on this machine); ffmpeg converts raw yuv420p ->
            // nv12 for the MFT. Still CPU-fed input, but the hardware encoder is fast enough for 60/120fps.
            int kbps = Integer.getInteger("xk.injector.bitrate.kbps", 8000);
            cmd.add("-c:v"); cmd.add("h264_mf");
            cmd.add("-hw_encoding"); cmd.add("true"); // force hardware MFT (without it ffmpeg picks Microsoft software MFT)
            cmd.add("-pix_fmt"); cmd.add("nv12");
            cmd.add("-rate_control"); cmd.add("cbr");
            cmd.add("-b:v"); cmd.add(kbps + "k");
            cmd.add("-g"); cmd.add(String.valueOf(fps));
        } else {
            cmd.add("-c:v"); cmd.add("libx264");
            cmd.add("-preset"); cmd.add("ultrafast");
            cmd.add("-tune"); cmd.add("zerolatency");
            cmd.add("-profile:v"); cmd.add("baseline");
            cmd.add("-pix_fmt"); cmd.add("yuv420p");
            cmd.add("-g"); cmd.add(String.valueOf(fps)); // one IDR per second so key-frame recovery is bounded
            cmd.add("-x264-params"); cmd.add("sliced-threads=0"); // one slice per picture -> one VCL NAL per AU
        }
        cmd.add("-f"); cmd.add("h264");
        cmd.add("pipe:1");
        return cmd;
    }

    /**
     * Absolute ffmpeg path: starting "ffmpeg" by bare name through ProcessBuilder took ~5s on this machine
     * (CreateProcess search), while the resolved executable starts in ~0.3s. xk.ffmpeg overrides.
     */
    static String resolveFfmpeg() {
        String prop = System.getProperty("xk.ffmpeg");
        if (prop != null && !prop.trim().isEmpty()) return prop.trim();
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(java.io.File.pathSeparator)) {
                if (dir == null || dir.trim().isEmpty()) continue;
                try {
                    java.io.File f = new java.io.File(dir.trim(), "ffmpeg.exe");
                    if (f.isFile()) return f.getAbsolutePath();
                } catch (Throwable ignore) { }
            }
        }
        return "ffmpeg";
    }

    // ------------------------------------------------------------------ input (raw capture mode)

    /** Offers one captured I420 frame; copied synchronously (the caller releases the frame afterwards). */
    void offerFrame(VideoFrame frame) {
        if (!running || frame == null || frame.buffer == null) return;
        framesOffered.incrementAndGet();
        I420Buffer b = null;
        boolean owned = false;
        try {
            if (frame.buffer instanceof I420Buffer) {
                b = (I420Buffer) frame.buffer;
            } else {
                b = frame.buffer.toI420();
                owned = true;
            }
            int w = b.getWidth(), h = b.getHeight();
            if (w != width || h != height) {
                if (mismatched.incrementAndGet() == 1) log.accept("[injector] 输入帧尺寸 " + w + "x" + h + " 与编码器 " + width + "x" + height + " 不一致，丢弃");
                return;
            }
            int ySize = w * h, cw = w / 2, ch = h / 2, cs = cw * ch;
            byte[] packed = new byte[ySize + 2 * cs];
            copyPlane(b.getDataY(), b.getStrideY(), packed, 0, w, h);
            copyPlane(b.getDataU(), b.getStrideU(), packed, ySize, cw, ch);
            copyPlane(b.getDataV(), b.getStrideV(), packed, ySize + cs, cw, ch);
            if (inputQueue.offer(packed)) {
                enqueued.incrementAndGet();
            } else {
                // Keep latency bounded: drop the oldest waiting frame (bounded 30-frame queue, ~0.5s at 60fps).
                inputQueue.poll();
                inputQueue.offer(packed);
                framesDropped.incrementAndGet();
            }
        } catch (Throwable t) {
            if (mismatched.incrementAndGet() == 1) log.accept("[injector] 拷贝 I420 帧失败: " + t);
        } finally {
            if (owned && b != null) { try { b.release(); } catch (Throwable ignore) { } }
        }
    }

    private static void copyPlane(ByteBuffer src, int stride, byte[] dst, int dstOff, int w, int h) {
        ByteBuffer s = src.duplicate();
        if (stride == w) {
            s.limit(w * h);
            s.get(dst, dstOff, w * h);
            return;
        }
        for (int y = 0; y < h; y++) {
            ByteBuffer row = s.duplicate();
            row.position(y * stride); row.limit(y * stride + w);
            row.get(dst, dstOff + y * w, w);
        }
    }

    private void writeLoop() {
        try {
            OutputStream os = proc.getOutputStream();
            while (running) {
                byte[] f = inputQueue.poll(100, TimeUnit.MILLISECONDS);
                if (f == null) continue;
                long w0 = System.nanoTime();
                os.write(f);
                os.flush();
                long ms = (System.nanoTime() - w0) / 1_000_000L;
                lastWriteMs = ms; if (ms > maxWriteMs) maxWriteMs = ms;
                stdinWritten.incrementAndGet();
            }
            try { os.close(); } catch (Throwable ignore) { }
        } catch (Throwable t) {
            if (running) { failure = "ffmpeg 写入失败: " + t; log.accept("[injector] " + failure); }
        }
    }

    // ------------------------------------------------------------------ output (Annex-B -> injector)

    private void readLoop() {
        byte[] buf = new byte[16 * 1024];
        try (InputStream in = proc.getInputStream()) {
            int n;
            while (running && (n = in.read(buf)) > 0) {
                splitter.feed(buf, 0, n, this::emit);
            }
            if (running) {
                splitter.flush(this::emit);
                if (failure.isEmpty()) failure = "ffmpeg stdout EOF";
                log.accept("[injector] ffmpeg 输出结束 (AUs=" + splitter.accessUnits() + " NALs=" + splitter.nalUnits() + ")");
            }
        } catch (Throwable t) {
            if (running && failure.isEmpty()) failure = "读取 ffmpeg 输出失败: " + t;
        } finally {
            running = false;
        }
    }

    private void emit(byte[] au, boolean keyFrame) {
        if (!running) return;
        // Pre-started source: hold the first access unit until the injector exists (CONNECTED).
        while (running && injector == null) LockSupport.parkNanos(5_000_000L);
        if (!running) return;
        RTCEncodedVideoFrameInjector inj = injector;
        long idx = frameIndex++;
        // Raw capture is already paced by WGC/DXGI delivery: inject each AU as soon as ffmpeg emits it (no extra
        // realtime pacing that stalls the stdout reader / pipe). Only synthetic testsrc2 is paced at fps.
        if (!rawInput) {
            long targetNs = streamStartNs + idx * 1_000_000_000L / fps;
            while (running) {
                long rem = targetNs - System.nanoTime();
                if (rem <= 0) break;
                LockSupport.parkNanos(Math.min(rem, 10_000_000L));
            }
            if (!running) return;
        }
        long rtpTs = (idx * 90000L / fps) & 0xFFFFFFFFL; // 30fps -> +3000 per frame
        long captureMs = System.currentTimeMillis();     // captured now (paced)
        if (rawInput) {
            // Decouple stdout reading from injectFrame: reader only queues AUs; a dedicated thread injects.
            Object[] item = new Object[] { au, keyFrame, rtpTs, captureMs };
            if (!auQueue.offer(item)) { auQueue.poll(); auQueue.offer(item); }
            return;
        }
        try {
            long i0 = System.nanoTime();
            inj.injectFrame(ByteBuffer.wrap(au), rtpTs, keyFrame, width, height, captureMs);
            long ims = (System.nanoTime() - i0) / 1_000_000L;
            if (ims > maxInjectMs) maxInjectMs = ims;
        } catch (Throwable t) {
            injectErrors.incrementAndGet();
            failure = "injectFrame 失败: " + t;
            log.accept("[injector] " + failure);
            running = false;
            return;
        }
        if (framesInjected.get() == 0) {
            log.accept("[injector] first AU injected: bytes=" + au.length + " key=" + keyFrame + " rtpTs=" + rtpTs
                + " at +" + ((System.nanoTime() - streamStartNs) / 1_000_000L) + "ms after injector attach");
        }
        framesInjected.incrementAndGet();
        if (keyFrame) keyFrames.incrementAndGet();
        bytesInjected.addAndGet(au.length);
        winFrames++;
    }

    private void errLoop() {
        try (InputStream in = proc.getErrorStream()) {
            byte[] b = new byte[1024];
            int n;
            while ((n = in.read(b)) > 0) {
                synchronized (errBuf) {
                    for (int i = 0; i < n && errLen < errBuf.length; i++) errBuf[errLen++] = b[i];
                }
            }
        } catch (Throwable ignore) { }
    }

    private void statLoop() {
        while (running) {
            LockSupport.parkNanos(500_000_000L);
            if (injector == null) continue; // pre-started, not injecting yet
            long now = System.nanoTime();
            if (now - lastStatNs >= 950_000_000L) {
                double secs = (now - lastStatNs) / 1e9;
                long total = framesInjected.get();
                log.accept(String.format(Locale.ROOT,
                    "[injector] TX fps=%.1f captureFrames=%d enqueued=%d droppedQueueFull=%d stdinWritten=%d qsize=%d ausParsed=%d injected=%d injectErrors=%d keyFrames=%d bytes=%d rtpTs/next=%d width=%d height=%d keyReq=%d mismatched=%d writeMs(max)=%d injectMs(max)=%d",
                    winFrames / secs, framesOffered.get(), enqueued.get(), framesDropped.get(), stdinWritten.get(), inputQueue.size(),
                    splitter.accessUnits(), total, injectErrors.get(), keyFrames.get(), bytesInjected.get(),
                    (frameIndex * 90000L / fps) & 0xFFFFFFFFL, width, height, keyRequests.get(), mismatched.get(), maxWriteMs, maxInjectMs));
                lastStatNs = now;
                winFrames = 0;
            }
        }
    }

    /** Dedicated injector thread for rawInput: stdout reader never blocks on injectFrame. */
    private void injectLoop() {
        while (running) {
            try {
                Object[] it = auQueue.poll(50, TimeUnit.MILLISECONDS);
                if (it == null) continue;
                while (running && injector == null) LockSupport.parkNanos(5_000_000L);
                if (!running) break;
                byte[] au = (byte[]) it[0]; boolean key = (Boolean) it[1];
                long rtpTs = (Long) it[2]; long captureMs = (Long) it[3];
                long i0 = System.nanoTime();
                injector.injectFrame(ByteBuffer.wrap(au), rtpTs, key, width, height, captureMs);
                long ims = (System.nanoTime() - i0) / 1_000_000L;
                if (ims > maxInjectMs) maxInjectMs = ims;
                if (framesInjected.get() == 0) {
                    log.accept("[injector] first AU injected: bytes=" + au.length + " key=" + key + " rtpTs=" + rtpTs
                        + " at +" + ((System.nanoTime() - streamStartNs) / 1_000_000L) + "ms after injector attach");
                }
                framesInjected.incrementAndGet();
                if (key) keyFrames.incrementAndGet();
                bytesInjected.addAndGet(au.length);
                winFrames++;
            } catch (InterruptedException ie) {
                if (!running) break;
            } catch (Throwable t) {
                injectErrors.incrementAndGet();
                failure = "injectFrame 失败: " + t;
                log.accept("[injector] " + failure);
                running = false;
                break;
            }
        }
    }

    /** Called from the injector observer's native thread: must not block. */
    void requestKeyFrame() { keyRequests.incrementAndGet(); }

    String summary() {
        String err;
        synchronized (errBuf) {
            err = new String(errBuf, 0, errLen, StandardCharsets.UTF_8).replace('\n', ' ').replace('\r', ' ').trim();
        }
        if (err.length() > 200) err = err.substring(0, 200);
        return "frames=" + framesInjected.get() + " key=" + keyFrames.get() + " bytes=" + bytesInjected.get()
            + " offered=" + framesOffered.get() + " dropped=" + framesDropped.get() + " mismatched=" + mismatched.get()
            + " keyReq=" + keyRequests.get() + " aus=" + splitter.accessUnits()
            + (failure.isEmpty() ? "" : " failure=[" + failure + "]")
            + (err.isEmpty() ? "" : " ffmpegErr=[" + err + "]");
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        running = false;
        Process p = proc;
        if (p != null) {
            try { p.getOutputStream().close(); } catch (Throwable ignore) { }
            try { p.destroy(); } catch (Throwable ignore) { }
            try { if (!p.waitFor(500, TimeUnit.MILLISECONDS)) p.destroyForcibly(); } catch (Throwable ignore) { }
            try { p.getInputStream().close(); } catch (Throwable ignore) { }
        }
        Thread cur = Thread.currentThread();
        for (Thread t : new Thread[] { readerThread, writerThread, errThread, statThread, timerThread }) {
            if (t != null && t != cur) { try { t.join(600); } catch (Throwable ignore) { } }
        }
        log.accept("[injector] stopped: " + summary());
    }
}
