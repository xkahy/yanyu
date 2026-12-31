package com.xk.remote;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;

import dev.onvoid.webrtc.client.CustomVideo;
import dev.onvoid.webrtc.media.FourCC;
import dev.onvoid.webrtc.media.video.NativeI420Buffer;
import dev.onvoid.webrtc.media.video.VideoBufferConverter;
import dev.onvoid.webrtc.media.video.VideoFrame;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * True fixed-rate screen capture using GDI BitBlt through JNA.
 *
 * The WebRTC desktop capturer only delivered ~2.6 new frames/s in the RDP-driven session used by
 * XKRemote's keep-alive, while GDI BitBlt sees the desktop changing at full speed. This class
 * grabs the screen into a reusable DIB at a fixed cadence (default 30 fps) and pushes every frame
 * into a CustomVideo track, so the capture itself really runs at 30 fps.
 */
public class GdiScreenCapturer implements AutoCloseable {
    public interface User32 extends Library {
        User32 INSTANCE = Native.load("user32", User32.class);
        int GetSystemMetrics(int nIndex);
        Pointer GetDC(Pointer hWnd);
        int ReleaseDC(Pointer hWnd, Pointer hDC);
    }
    public interface Gdi32 extends Library {
        Gdi32 INSTANCE = Native.load("gdi32", Gdi32.class);
        Pointer CreateCompatibleDC(Pointer hdc);
        Pointer CreateDIBSection(Pointer hdc, Pointer bmi, int usage, PointerByReference bits, Pointer hSection, int offset);
        Pointer SelectObject(Pointer hdc, Pointer obj);
        int BitBlt(Pointer hdcDest, int x, int y, int w, int h, Pointer hdcSrc, int sx, int sy, int rop);
        int StretchBlt(Pointer hdcDest, int x, int y, int w, int h, Pointer hdcSrc, int sx, int sy, int sw, int sh, int rop);
        int SetStretchBltMode(Pointer hdc, int mode);
        int DeleteObject(Pointer obj);
        int DeleteDC(Pointer hdc);
    }

    private static final int SRCCOPY_CAPTUREBLT = 0x00CC0020; // plain SRCCOPY: CAPTUREBLT is 2-5x slower on many drivers

    /**
     * Cheap preflight: can this desktop session be read with BitBlt right now? Used by HostEngine so a
     * locked/disconnected session still rejects with no_screen (enabling controller fallback) instead of
     * accepting a connection that will never produce frames.
     */
    public static boolean isCaptureAvailable() {
        try {
            int w = User32.INSTANCE.GetSystemMetrics(0), h = User32.INSTANCE.GetSystemMetrics(1);
            if (w <= 0 || h <= 0) return false;
            Pointer sdc = User32.INSTANCE.GetDC(null);
            if (sdc == null) return false;
            Pointer mdc = null;
            try {
                mdc = Gdi32.INSTANCE.CreateCompatibleDC(sdc);
                if (mdc == null) return false;
                // Copy a meaningful 64x64 region from the middle of the desktop (8x8 was found to succeed on locked sessions).
                int bw = Math.min(64, w), bh = Math.min(64, h);
                int sx = Math.max(0, (w - bw) / 2), sy = Math.max(0, (h - bh) / 2);
                return Gdi32.INSTANCE.BitBlt(mdc, 0, 0, bw, bh, sdc, sx, sy, SRCCOPY_CAPTUREBLT) != 0;
            } finally {
                if (mdc != null) { try { Gdi32.INSTANCE.DeleteDC(mdc); } catch (Throwable ignore) { } }
                try { User32.INSTANCE.ReleaseDC(null, sdc); } catch (Throwable ignore) { }
            }
        } catch (Throwable t) {
            return false;
        }
    }
    private final CustomVideo out;
    private final int targetFps;
    private final Consumer<String> log;
    private final int width, height;
    private final int srcWidth, srcHeight;
    private final Thread thread;
    private final Pointer screenDC, memDC, dib, old;
    private final Pointer bits;
    private final ByteBuffer pixels;
    /** Previous captured BGRA frame for exact full-frame comparison (changed frames only are converted/pushed). */
    private final ByteBuffer prevFrame;
    private final int graceSeconds = Integer.getInteger("xk.static.grace.seconds", 120);
    private long staticStartNs = 0;
    private boolean graceLogged = false, slowLogged = false;
    private final int[][] cursorMask;
    private volatile boolean running = true;
    private volatile String lastError = "";
    private volatile long pushedFrames = 0, captureErrors = 0;

    /** Number of frames successfully converted and pushed to WebRTC (first-frame verification on the host). */
    public long pushedFrames() { return pushedFrames; }
    /** Number of BitBlt/convert/push failures since start. */
    public long errorCount() { return captureErrors; }
    private volatile double fps = 0, changeFps = 0;
    private long lastSig = Long.MIN_VALUE;
    private long changeCount = 0;
    private long lastPushNanos = 0;

    public GdiScreenCapturer(CustomVideo out, int targetFps, int maxW, int maxH, Consumer<String> log) {
        DpiAwareness.ensure(); // idempotent; guarantees 1ms timer + physical-pixel GetSystemMetrics
        this.out = out;
        this.targetFps = Math.max(1, Math.min(120, targetFps));
        this.log = log;
        int w = User32.INSTANCE.GetSystemMetrics(0);
        int h = User32.INSTANCE.GetSystemMetrics(1);
        if (w <= 0 || h <= 0) throw new IllegalStateException("无法读取屏幕尺寸");
        this.srcWidth = w;
        this.srcHeight = h;
        double scale = 1.0;
        if (maxW > 0) scale = Math.min(scale, maxW / (double) w);
        if (maxH > 0) scale = Math.min(scale, maxH / (double) h);
        int tw = Math.max(2, ((int) Math.round(w * scale)) & ~1);
        int th = Math.max(2, ((int) Math.round(h * scale)) & ~1);
        this.width = tw;
        this.height = th;
        this.screenDC = User32.INSTANCE.GetDC(null);
        this.memDC = Gdi32.INSTANCE.CreateCompatibleDC(screenDC);
        Memory bmi = new Memory(64);
        bmi.clear();
        bmi.setInt(0, 40);              // biSize
        bmi.setInt(4, width);               // biWidth
        bmi.setInt(8, -height);              // biHeight (top-down DIB)
        bmi.setShort(12, (short) 1);    // biPlanes
        bmi.setShort(14, (short) 32);   // biBitCount
        bmi.setInt(16, 0);              // BI_RGB
        bmi.setInt(20, width * height * 4);      // biSizeImage
        PointerByReference pbr = new PointerByReference();
        this.dib = Gdi32.INSTANCE.CreateDIBSection(memDC, bmi, 0, pbr, null, 0);
        if (dib == null || Pointer.nativeValue(dib) == 0) throw new IllegalStateException("CreateDIBSection 失败");
        this.bits = pbr.getValue();
        this.old = Gdi32.INSTANCE.SelectObject(memDC, dib);
        this.pixels = bits.getByteBuffer(0, (long) width * height * 4);
        this.prevFrame = ByteBuffer.allocateDirect(width * height * 4);
        this.cursorMask = new int[0][]; // pointer is sent on the data channel, never drawn into the captured frame
        this.thread = new Thread(this::loop, "gdi-capture-" + this.targetFps);
        this.thread.setDaemon(true);
        this.thread.setPriority(Thread.MAX_PRIORITY); // keep the capture cadence ahead of encoder/UI threads
        this.thread.start();
    }

    private static int[][] buildCursor() {
        int cw = 16, ch = 22;
        BufferedImage img = new BufferedImage(cw, ch, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        Polygon p = new Polygon(new int[] { 1, 1, 5, 8, 10, 7, 12 }, new int[] { 1, 17, 13, 20, 19, 12, 12 }, 7);
        g.setColor(Color.WHITE);
        g.fill(p);
        g.setColor(Color.BLACK);
        g.setStroke(new BasicStroke(1.4f));
        g.draw(p);
        g.dispose();
        List<int[]> list = new ArrayList<>();
        for (int y = 0; y < ch; y++) {
            for (int x = 0; x < cw; x++) {
                int argb = img.getRGB(x, y);
                if (((argb >>> 24) & 0xFF) > 96) list.add(new int[] { x, y, argb & 0x00FFFFFF });
            }
        }
        return list.toArray(new int[0][]);
    }

    private void drawCursor(int w, int h) {
        try {
            PointerInfo pi = MouseInfo.getPointerInfo();
            if (pi == null) return;
            Point p = pi.getLocation();
            Dimension scr = Toolkit.getDefaultToolkit().getScreenSize();
            int cx = (int) Math.round(p.x * (w / (double) Math.max(1, scr.width)));
            int cy = (int) Math.round(p.y * (h / (double) Math.max(1, scr.height)));
            for (int[] m : cursorMask) {
                int x = cx + m[0], y = cy + m[1];
                if (x >= 0 && x < w && y >= 0 && y < h) bits.setInt(((long) (y * w + x)) * 4, m[2]);
            }
        } catch (Throwable t) { }
    }

    private long sampleSignature(int w, int h) {
        long sig = 1469598103934665603L;
        int cols = 32, rows = 18;
        for (int ry = 0; ry < rows; ry++) {
            int y = (int) ((long) ry * (h - 1) / (rows - 1));
            for (int rx = 0; rx < cols; rx++) {
                int x = (int) ((long) rx * (w - 1) / (cols - 1));
                int v = bits.getInt(((long) y * w + x) * 4) & 0xFFFFFF;
                sig ^= (v + 0x9E3779B9L + (rx << 16) + ry);
                sig *= 1099511628211L;
            }
        }
        return sig;
    }

    /**
     * Exact full-frame comparison used by the capture loop: returns -1 when identical, otherwise the index of the
     * first differing byte. Small changes anywhere in the frame (text caret, scrolling, a few pixels) are detected.
     */
    static int firstFrameDiff(ByteBuffer previous, ByteBuffer current) {
        if (previous == null || current == null) return 0;
        previous.clear();
        current.clear();
        return current.mismatch(previous);
    }

    private void loop() {
        final long periodNs = 1_000_000_000L / targetFps;
        long next = System.nanoTime();
        long statWindow = System.nanoTime();
        int frames = 0;
        int pushes = 0;
        long statChanges = 0;
        long aggCap = 0, aggConv = 0, aggPush = 0;
        long aggBlit = 0, aggCur = 0, aggSig = 0;
        int aggN = 0;
        while (running) {
            long now = System.nanoTime();
            while (running && now < next) {
                LockSupport.parkNanos(Math.min(next - now, 20_000_000L));
                now = System.nanoTime();
            }
            if (!running) break;
            // Catch up without sleeping when a capture took longer than the frame period: falling behind must not
            // add an extra period of sleep (that halved throughput at 120fps target). Reset only after a >1s stall.
            if (now - next > 1_000_000_000L) next = now;
            do { next += periodNs; } while (next <= now);
            long t0 = System.nanoTime();
            try {
                int copied;
                if (width == srcWidth && height == srcHeight) {
                    copied = Gdi32.INSTANCE.BitBlt(memDC, 0, 0, width, height, screenDC, 0, 0, SRCCOPY_CAPTUREBLT);
                } else {
                    Gdi32.INSTANCE.SetStretchBltMode(memDC, 4 /* HALFTONE */);
                    copied = Gdi32.INSTANCE.StretchBlt(memDC, 0, 0, width, height, screenDC, 0, 0, srcWidth, srcHeight, SRCCOPY_CAPTUREBLT);
                }
                if (copied == 0) throw new IllegalStateException("BitBlt/StretchBlt 失败");
                long tA = System.nanoTime();
                // The pointer is NOT composited into the frame anymore (it goes over the data channel).
                // Exact full-frame comparison (ByteBuffer.mismatch compares the whole BGRA DIB, ~8MB @1080p):
                // the old 32x18 sparse signature missed small changes/scrolling/text caret -> only 1fps keepalive.
                boolean changed = firstFrameDiff(prevFrame, pixels) >= 0;
                if (changed) {
                    changeCount++;
                    staticStartNs = 0;
                    if (slowLogged || graceLogged) { log.accept("静止结束，恢复目标帧率（宽限期 " + graceSeconds + "s）"); slowLogged = false; graceLogged = false; }
                    prevFrame.clear();
                    pixels.clear();
                    prevFrame.put(pixels); // keep a copy of this frame for the next exact comparison
                    prevFrame.flip();
                    pixels.clear();
                }
                long tNow = System.nanoTime();
                aggBlit += tA - t0;
                aggSig += tNow - tA; // full-frame compare (+ copy when changed)
                // Static grace: keep pushing duplicate frames at ~30fps for staticGraceSeconds before 1fps keepalive.
                if (!changed) {
                    if (staticStartNs == 0) staticStartNs = tNow;
                    long sn = tNow - staticStartNs;
                    if (!graceLogged && StaticGrace.withinGrace(sn, graceSeconds) && sn >= 1_000_000_000L) {
                        graceLogged = true;
                        log.accept("静止 " + (sn / 1_000_000_000L) + "s，保持 30fps（宽限期 " + graceSeconds + "s）");
                    }
                    if (!slowLogged && graceSeconds >= 0 && !StaticGrace.withinGrace(sn, graceSeconds) && sn >= 1_000_000_000L) {
                        slowLogged = true;
                        log.accept("静止超过 " + graceSeconds + "s，降为 1fps 保活");
                    }
                }
                long staticNs = changed ? 0 : tNow - staticStartNs;
                long sincePush = lastPushNanos == 0 ? Long.MAX_VALUE : tNow - lastPushNanos;
                if (changed || StaticGrace.shouldPushStatic(staticNs, sincePush, graceSeconds, targetFps)) {
                    long t1 = System.nanoTime();
                    NativeI420Buffer buf = NativeI420Buffer.allocate(width, height);
                    VideoBufferConverter.convertToI420(pixels, buf, FourCC.ARGB);
                    long t2 = System.nanoTime();
                    VideoFrame frame = new VideoFrame(buf, System.nanoTime());
                    out.push(frame);
                    frame.release();
                    lastPushNanos = System.nanoTime();
                    aggConv += t2 - t1;
                    aggPush += lastPushNanos - t2;
                    aggN++;
                    pushes++;
                    pushedFrames++;
                }
                frames++;
            } catch (Throwable t) {
                lastError = t.toString();
                captureErrors++;
            }
            long tnow = System.nanoTime();
            if (tnow - statWindow >= 2_000_000_000L) {
                double f = frames * 1_000_000_000.0 / (tnow - statWindow);
                long cc = changeCount;
                double cf = (cc - statChanges) * 1_000_000_000.0 / (tnow - statWindow);
                fps = f;
                changeFps = cf;
                int n = Math.max(1, aggN);
                double pf = pushes * 1_000_000_000.0 / (tnow - statWindow);
                String msg = String.format(Locale.ROOT, "屏幕抓取 %.1ffps 变化 %.1ffps 推帧 %.1ffps %dx%d blit=%.1fms cmp=%.1fms conv=%.1fms push=%.1fms%s",
                        f, cf, pf, width, height, aggBlit / 1e6 / n, aggSig / 1e6 / n, aggConv / 1e6 / n, aggPush / 1e6 / n,
                        lastError.isEmpty() ? "" : (" err=" + lastError));
                try { log.accept(msg); } catch (Throwable t) { }
                frames = 0;
                pushes = 0;
                statChanges = cc;
                statWindow = tnow;
                aggCap = aggConv = aggPush = 0;
                aggBlit = aggCur = aggSig = 0;
                aggN = 0;
            }
        }
    }

    public static boolean isRemoteSession() {
        try { return User32.INSTANCE.GetSystemMetrics(0x1000) != 0; } catch (Throwable t) { return false; }
    }

    public double fps() { return fps; }
    public double changeFps() { return changeFps; }

    @Override public void close() {
        running = false;
        LockSupport.unpark(thread);
        try { thread.join(700); } catch (InterruptedException e) { }
        try { if (old != null) Gdi32.INSTANCE.SelectObject(memDC, old); } catch (Throwable t) { }
        try { if (dib != null) Gdi32.INSTANCE.DeleteObject(dib); } catch (Throwable t) { }
        try { if (memDC != null) Gdi32.INSTANCE.DeleteDC(memDC); } catch (Throwable t) { }
        try { if (screenDC != null) User32.INSTANCE.ReleaseDC(null, screenDC); } catch (Throwable t) { }
    }
}