package com.xk.remote;

import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.codec.EncodedImage;
import dev.onvoid.webrtc.media.video.codec.VideoCodecInfo;
import dev.onvoid.webrtc.media.video.codec.VideoCodecStatus;
import dev.onvoid.webrtc.media.video.codec.VideoEncoder;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Synchronous 1:1 Java VideoEncoder bridge (ffmpeg h264_nvenc). Each encode(frame) writes that frame's real I420
 * pixels to ffmpeg stdin, reads encoded Annex-B output, splits access units on AUD start codes, and delivers
 * EncodedImage callbacks with the exact input frame timestamp. One AU is delayed until the next frame provides the
 * next AUD delimiter (no async threads, no frame overwrite); a dropped/unavailable frame is answered with EMPTY.
 * Falls back to the native webrtc-java H264 encoder if ffmpeg cannot start.
 */
final class BridgeVideoEncoder implements VideoEncoder {
    private final VideoEncoder fallback;
    private final VideoCodecInfo info;
    private volatile Settings settings;
    private volatile Callback callback;
    private volatile boolean bridgeOk, running, fallbackInit;
    private Process ffmpeg;
    private Thread errThread;
    private volatile int w, h, targetFps = 120;
    private final ArrayDeque<Long> tsQueue = new ArrayDeque<>();
    private final ByteArrayOutputStream rxBuf = new ByteArrayOutputStream(1 << 20);
    private byte[] frameBuf = new byte[0];
    private volatile long latestTs;
    private volatile String lastErr = "";
    private volatile int outFrames, encodeCalls;
    private volatile long statStart = System.currentTimeMillis();

    BridgeVideoEncoder(VideoEncoder fallback, VideoCodecInfo info) { this.fallback = fallback; this.info = info; }

    private static void Log(String s) { Main.appendLog("[bridge] " + s); }

    @Override public VideoCodecStatus initEncode(Settings s, Callback cb) {
        this.settings = s; this.callback = cb;
        try { if (startBridge(s)) return VideoCodecStatus.OK; } catch (Throwable t) { lastErr = t.toString(); }
        return initFallback("bridge init failed: " + lastErr);
    }

    private VideoCodecStatus initFallback(String why) {
        stopBridge(); bridgeOk = false;
        if (!fallbackInit) { fallbackInit = true; Log("fallback -> " + why); return fallback.initEncode(settings, callback); }
        return VideoCodecStatus.OK;
    }

    private boolean startBridge(Settings s) throws Exception {
        this.w = Math.max(2, s.width & ~1); this.h = Math.max(2, s.height & ~1);
        this.targetFps = Integer.getInteger("xk.bridge.fps", 120);
        int bitrateK = Integer.getInteger("xk.bridge.bitrate.kbps", 30000);
        Log("init settings=" + s + " -> ffmpeg " + w + "x" + h + " @" + targetFps + " " + bitrateK + "kbps");
        String ff = System.getProperty("xk.bridge.ffmpeg", "ffmpeg");
        List<String> cmd = new ArrayList<>();
        cmd.add(ff); cmd.add("-hide_banner"); cmd.add("-loglevel"); cmd.add("error");
        cmd.add("-f"); cmd.add("rawvideo"); cmd.add("-pix_fmt"); cmd.add("yuv420p");
        cmd.add("-s"); cmd.add(w + "x" + h); cmd.add("-r"); cmd.add(String.valueOf(targetFps)); cmd.add("-i"); cmd.add("pipe:0");
        cmd.add("-an"); cmd.add("-c:v"); cmd.add("h264_nvenc"); cmd.add("-preset"); cmd.add("p1"); cmd.add("-tune"); cmd.add("ll");
        cmd.add("-zerolatency"); cmd.add("1"); cmd.add("-rc"); cmd.add("cbr");
        cmd.add("-b:v"); cmd.add(bitrateK + "k"); cmd.add("-maxrate"); cmd.add(bitrateK + "k"); cmd.add("-bufsize"); cmd.add(bitrateK + "k");
        cmd.add("-g"); cmd.add(String.valueOf(Math.max(30, targetFps / 2))); cmd.add("-bf"); cmd.add("0");
        cmd.add("-aud"); cmd.add("1"); cmd.add("-flush_packets"); cmd.add("1");
        cmd.add("-f"); cmd.add("h264"); cmd.add("pipe:1");
        ffmpeg = new ProcessBuilder(cmd).redirectErrorStream(false).start();
        final Process p = ffmpeg;
        errThread = new Thread(() -> {
            try (InputStream es = p.getErrorStream()) {
                byte[] b = new byte[4096]; int n;
                while ((n = es.read(b)) > 0) {
                    String s2 = new String(b, 0, n, StandardCharsets.UTF_8).trim();
                    if (!s2.isEmpty()) { lastErr = s2.length() > 300 ? s2.substring(0, 300) : s2; Log("ffmpeg: " + lastErr); }
                }
            } catch (Exception ignore) { }
        }, "bridge-err"); errThread.setDaemon(true); errThread.start();
        Thread.sleep(250);
        if (!p.isAlive()) { lastErr = "ffmpeg exited early: " + lastErr; return false; }
        frameBuf = new byte[w * h * 3 / 2];
        running = true; bridgeOk = true;
        Log("ffmpeg NVENC started " + w + "x" + h + " @" + targetFps);
        return true;
    }

    private static int findAud(byte[] b, int from) {
        for (int i = Math.max(0, from); i + 3 < b.length; i++) {
            if (b[i] == 0 && b[i + 1] == 0) {
                if (b[i + 2] == 1 && (b[i + 3] & 0x1f) == 9) return i;
                if (b[i + 2] == 0 && i + 4 < b.length && b[i + 3] == 1 && (b[i + 4] & 0x1f) == 9) return i;
            }
        }
        return -1;
    }

    private static boolean hasIdr(byte[] b, int len) {
        for (int i = 0; i + 3 < len; i++) {
            if (b[i] == 0 && b[i + 1] == 0 && (b[i + 2] == 1 || (b[i + 2] == 0 && i + 3 < len && b[i + 3] == 1))) {
                int p = b[i + 2] == 1 ? i + 3 : i + 4;
                if (p < len && ((b[p] & 0x1f) == 5 || (b[p] & 0x1f) == 7)) return true;
            }
        }
        return false;
    }

    /** Drains ffmpeg stdout into rxBuf and emits every completed AU (delimited by the next AUD). */
    private int drainAUs(int timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        int emitted = 0;
        InputStream is = ffmpeg.getInputStream();
        byte[] tmp = new byte[65536];
        while (true) {
            while (is.available() > 0) {
                int n = is.read(tmp, 0, Math.min(tmp.length, is.available()));
                if (n <= 0) break;
                rxBuf.write(tmp, 0, n);
            }
            while (true) {
                byte[] data = rxBuf.toByteArray();
                int a1 = findAud(data, 0);
                if (a1 < 0) break;
                int a2 = findAud(data, a1 + 4);
                if (a2 < 0) break; // need the next AUD to terminate this access unit
                byte[] au = Arrays.copyOf(data, a2);
                Long ts = tsQueue.poll();
                long cts = ts != null ? ts : latestTs;
                if (cts != 0) {
                    EncodedImage img = EncodedImage.builder().setBuffer(ByteBuffer.wrap(au))
                        .setEncodedWidth(w).setEncodedHeight(h).setCaptureTimeNs(cts)
                        .setFrameType(hasIdr(au, au.length) ? EncodedImage.FrameType.KEY : EncodedImage.FrameType.DELTA)
                        .setRotation(0).build();
                    try { callback.onEncodedFrame(img); } catch (Throwable t) { lastErr = "callback: " + t; }
                    int c = ++outFrames; emitted++;
                    long now = System.currentTimeMillis();
                    if (now - statStart >= 2000) {
                        Log("ENC fps=" + String.format(java.util.Locale.ROOT, "%.1f", c * 1000.0 / (now - statStart))
                            + " frames=" + c + " encodeCalls=" + encodeCalls + " key=" + hasIdr(au, au.length) + " bytes=" + au.length);
                        statStart = now; outFrames = 0;
                    }
                }
                rxBuf.reset(); rxBuf.write(data, a2, data.length - a2);
            }
            if (emitted > 0 || System.currentTimeMillis() >= deadline) return emitted;
            Thread.sleep(1);
        }
    }

    @Override public VideoCodecStatus encode(VideoFrame frame, EncodeInfo info) {
        if (!bridgeOk) {
            if (!fallbackInit) initFallback("bridge stopped: " + lastErr);
            return fallbackInit ? fallback.encode(frame, info) : VideoCodecStatus.ERROR;
        }
        if (ffmpeg == null || !ffmpeg.isAlive()) { lastErr = "ffmpeg exited: " + lastErr; return initFallback(lastErr); }
        try {
            encodeCalls++;
            long ts = frame.timestampNs; latestTs = ts; tsQueue.offer(ts);
            while (tsQueue.size() > 4) tsQueue.poll();
            int fw = frame.buffer.getWidth(), fh = frame.buffer.getHeight();
            dev.onvoid.webrtc.media.video.I420Buffer i420 = (dev.onvoid.webrtc.media.video.I420Buffer) frame.buffer;
            ByteBuffer y = i420.getDataY(), u = i420.getDataU(), v = i420.getDataV();
            int sy = i420.getStrideY(), su = i420.getStrideU(), sv = i420.getStrideV();
            int cw = w / 2, ch = h / 2, pos = 0;
            for (int row = 0; row < Math.min(fh, h); row++) {
                y.position(row * sy); y.limit(row * sy + Math.min(fw, w)); y.get(frameBuf, pos, Math.min(fw, w)); pos += w;
            }
            for (int row = 0; row < Math.min(fh / 2, ch); row++) {
                u.position(row * su); u.limit(row * su + cw); u.get(frameBuf, pos, cw); pos += cw;
            }
            for (int row = 0; row < Math.min(fh / 2, ch); row++) {
                v.position(row * sv); v.limit(row * sv + cw); v.get(frameBuf, pos, cw); pos += cw;
            }
            OutputStream os = ffmpeg.getOutputStream();
            os.write(frameBuf); os.flush();
            // Emit the AU completed by the next AUD. First encode may only produce one AUD; its AU is emitted on
            // the next encode. Blocking here bounds the input rate to the encoder (bounded latency, ordered).
            int got = drainAUs(120);
            if (got == 0 && System.currentTimeMillis() - statStart > 0 && encodeCalls <= 3) {
                Log("diag encode ts=" + ts + " " + fw + "x" + fh + " keyReq=" + (info != null && info.isKeyFrameRequested()));
            }
            return VideoCodecStatus.OK;
        } catch (Throwable t) {
            lastErr = "encode: " + t; Log(lastErr);
            return initFallback(lastErr);
        }
    }

    @Override public VideoCodecStatus setRates(RateControlParameters p) {
        if (!bridgeOk && fallbackInit) return fallback.setRates(p);
        return VideoCodecStatus.OK;
    }

    @Override public VideoCodecStatus release() {
        stopBridge();
        if (fallbackInit) return fallback.release();
        return VideoCodecStatus.OK;
    }

    private void stopBridge() {
        running = false; bridgeOk = false;
        try { if (ffmpeg != null) ffmpeg.getOutputStream().close(); } catch (Throwable ignore) { }
        try { if (ffmpeg != null) ffmpeg.destroy(); } catch (Throwable ignore) { }
        ffmpeg = null;
        Log("bridge stopped; frames=" + outFrames);
    }

    @Override public EncoderInfo getEncoderInfo() { return new EncoderInfo(2, false); }
    @Override public boolean isHardwareEncoder() { return true; }
    @Override public String getImplementationName() { return bridgeOk ? "BridgeNVENC(Java VideoEncoder)" : "BridgeFallback"; }
}
