package com.xk.remote;

import dev.onvoid.webrtc.client.CustomVideo;
import dev.onvoid.webrtc.media.FourCC;
import dev.onvoid.webrtc.media.video.NativeI420Buffer;
import dev.onvoid.webrtc.media.video.VideoBufferConverter;
import dev.onvoid.webrtc.media.video.VideoFrame;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Polygon;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Fixed-rate screen capture for XKRemote.
 *
 * The native WebRTC desktop capturer only delivers a frame when the desktop actually changes
 * (typically 2-3 fps on a static desktop). This class grabs the screen with GDI/AWT at a fixed
 * cadence (default 30 fps) and pushes every frame into a CustomVideo track, so the capture and
 * the encoded stream run at a constant frame rate even when the desktop is static.
 */
public class ScreenRobotCapturer implements AutoCloseable {
    private final CustomVideo out;
    private final int targetFps;
    private final Consumer<String> log;
    private final Robot robot;
    private final Thread thread;
    private volatile boolean running = true;
    private volatile int lastW = 0, lastH = 0;
    private volatile String lastError = "";
    private volatile double measuredFps = 0;

    public ScreenRobotCapturer(CustomVideo out, int targetFps, Consumer<String> log) throws Exception {
        this.out = out;
        this.targetFps = Math.max(1, Math.min(60, targetFps));
        this.log = log;
        this.robot = new Robot();
        this.thread = new Thread(this::runLoop, "screen-capture-" + this.targetFps);
        this.thread.setDaemon(true);
        this.thread.start();
    }

    public int width() { return lastW; }
    public int height() { return lastH; }
    public double fps() { return measuredFps; }
    public String lastError() { return lastError; }

    private void runLoop() {
        final long periodNs = 1_000_000_000L / targetFps;
        long next = System.nanoTime();
        long statWindow = System.nanoTime();
        int statFrames = 0;
        ByteBuffer direct = null;
        IntBuffer ints = null;
        int bufCapPixels = 0;
        while (running) {
            long now = System.nanoTime();
            while (running && now < next) {
                LockSupport.parkNanos(Math.min(next - now, 20_000_000L));
                now = System.nanoTime();
            }
            if (!running) break;
            if (now - next > periodNs) next = now + periodNs; else next += periodNs;
            try {
                Rectangle bounds = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
                BufferedImage img = robot.createScreenCapture(bounds);
                int w = img.getWidth(), h = img.getHeight();
                BufferedImage use = img;
                if (w > 1920 || h > 1920) {
                    double s = Math.min(1920.0 / w, 1920.0 / h);
                    int nw = Math.max(2, ((int) Math.round(w * s)) & ~1);
                    int nh = Math.max(2, ((int) Math.round(h * s)) & ~1);
                    BufferedImage sc = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
                    Graphics2D g = sc.createGraphics();
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.drawImage(img, 0, 0, nw, nh, null);
                    g.dispose();
                    use = sc;
                    w = nw; h = nh;
                }
                try { drawCursor(use, bounds, w, h); } catch (Throwable t) { }
                int[] px;
                if (use.getType() == BufferedImage.TYPE_INT_RGB && use.getRaster().getDataBuffer() instanceof DataBufferInt) {
                    px = ((DataBufferInt) use.getRaster().getDataBuffer()).getData();
                } else {
                    int[] tmp = new int[w * h];
                    use.getRGB(0, 0, w, h, tmp, 0, w);
                    px = tmp;
                }
                int pixels = w * h;
                if (direct == null || pixels > bufCapPixels) {
                    bufCapPixels = Math.max(pixels, 1920 * 1080);
                    direct = ByteBuffer.allocateDirect(bufCapPixels * 4).order(ByteOrder.LITTLE_ENDIAN);
                    ints = direct.asIntBuffer();
                }
                direct.clear();
                direct.limit(pixels * 4);
                ints.clear();
                ints.put(px, 0, pixels);
                NativeI420Buffer buf = NativeI420Buffer.allocate(w, h);
                VideoBufferConverter.convertToI420(direct, buf, FourCC.ARGB);
                VideoFrame frame = new VideoFrame(buf, System.nanoTime());
                out.push(frame);
                frame.release();
                lastW = w; lastH = h;
                statFrames++;
            } catch (Throwable t) {
                lastError = t.toString();
            }
            long tnow = System.nanoTime();
            if (tnow - statWindow >= 2_000_000_000L) {
                double f = statFrames * 1_000_000_000.0 / (tnow - statWindow);
                measuredFps = f;
                String msg = String.format(Locale.ROOT, "屏幕抓取 %.1ffps %dx%d%s", f, lastW, lastH,
                    lastError.isEmpty() ? "" : (" err=" + lastError));
                try { log.accept(msg); } catch (Throwable t) { }
                statFrames = 0;
                statWindow = tnow;
            }
        }
    }

    /** Draw a simple arrow at the current mouse position so the remote side can see the pointer. */
    private void drawCursor(BufferedImage img, Rectangle bounds, int w, int h) {
        PointerInfo pi = MouseInfo.getPointerInfo();
        if (pi == null) return;
        Point p = pi.getLocation();
        double sx = w / (double) Math.max(1, bounds.width);
        double sy = h / (double) Math.max(1, bounds.height);
        int cx = (int) Math.round((p.x - bounds.x) * sx);
        int cy = (int) Math.round((p.y - bounds.y) * sy);
        int[] ax = { 0, 0, 4, 7, 9, 6, 11 };
        int[] ay = { 0, 16, 12, 19, 18, 11, 11 };
        Polygon poly = new Polygon(ax, ay, 7);
        poly.translate(cx, cy);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(Color.BLACK);
            g.setStroke(new BasicStroke(2f));
            g.draw(poly);
            g.setColor(Color.WHITE);
            g.fill(poly);
        } finally {
            g.dispose();
        }
    }

    @Override public void close() {
        running = false;
        LockSupport.unpark(thread);
        try { thread.join(500); } catch (InterruptedException e) { }
    }
}