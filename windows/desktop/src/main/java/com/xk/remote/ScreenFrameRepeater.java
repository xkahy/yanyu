package com.xk.remote;

import dev.onvoid.webrtc.client.CustomVideo;
import dev.onvoid.webrtc.client.LocalVideo;
import dev.onvoid.webrtc.client.Subscription;
import dev.onvoid.webrtc.media.video.VideoContentHint;
import dev.onvoid.webrtc.media.video.VideoFrame;

import java.util.Locale;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Turns the native screen capture (which only fires when the desktop changes) into a constant-rate
 * video stream. It taps the captured frames and pushes the newest frame into a CustomVideo track at
 * a fixed cadence, repeating the latest frame while the desktop is static.
 */
public class ScreenFrameRepeater implements AutoCloseable {
    private final LocalVideo source;
    private final CustomVideo out;
    private final int targetFps;
    private final Consumer<String> log;
    private final Subscription subscription;
    private final Thread thread;
    private final Object lock = new Object();
    private volatile boolean running = true;
    private VideoFrame latest; // owns one buffer reference
    private volatile int lastW = 0, lastH = 0;
    private volatile long intakeCount = 0;

    public ScreenFrameRepeater(LocalVideo source, CustomVideo out, int targetFps, Consumer<String> log) {
        this.source = source;
        this.out = out;
        // Normal console mode supports up to 4K/120 (ScreenOptions/Sender also allow 120); RDP keepalive uses GDI and caps at 60.
        this.targetFps = Math.max(1, Math.min(120, targetFps));
        this.log = log;
        try { source.setContentHint(VideoContentHint.TEXT); } catch (Throwable t) { }
        this.subscription = source.onFrame(frame -> {
            try {
                VideoFrame copy = frame.copy();
                int w = copy.buffer.getWidth(), h = copy.buffer.getHeight();
                synchronized (lock) {
                    if (latest != null) latest.release();
                    latest = copy;
                    lastW = w; lastH = h;
                }
                intakeCount++;
            } catch (Throwable t) { }
        });
        this.thread = new Thread(this::loop, "screen-repeater-" + this.targetFps);
        this.thread.setDaemon(true);
        this.thread.start();
    }

    private void loop() {
        final long periodNs = 1_000_000_000L / targetFps;
        long next = System.nanoTime();
        long statWindow = System.nanoTime();
        long statIntake = intakeCount;
        long lastPushedIntake = -1;
        long lastPushNanos = 0;
        int pushed = 0;
        final int graceSeconds = Integer.getInteger("xk.static.grace.seconds", 120);
        long staticStartNs = 0;
        while (running) {
            long now = System.nanoTime();
            while (running && now < next) {
                LockSupport.parkNanos(Math.min(next - now, 20_000_000L));
                now = System.nanoTime();
            }
            if (!running) break;
            if (now - next > periodNs) next = now + periodNs; else next += periodNs;

            VideoFrame lf = null;
            synchronized (lock) {
                if (latest != null) { latest.retain(); lf = latest; }
            }
            if (lf != null) {
                // Only push the latest frame when the native capture delivered something new, or once per second
                // as an encoder/decoder keepalive on a static desktop. The single `latest` slot is replaced by
                // newer frames, so there is no growing queue.
                long nowNs = System.nanoTime();
                long icNow = intakeCount;
                boolean newInput = icNow != lastPushedIntake;
                if (newInput) staticStartNs = 0;
                else if (staticStartNs == 0) staticStartNs = nowNs;
                long staticNs = newInput ? 0 : nowNs - staticStartNs;
                long sincePush = lastPushNanos == 0 ? Long.MAX_VALUE : nowNs - lastPushNanos;
                // Static grace: keep normal 30fps duplicate pushes for staticGraceSeconds, then 1s keepalive.
                boolean consumed = false;
                if (newInput || StaticGrace.shouldPushStatic(staticNs, sincePush, graceSeconds, targetFps)) {
                    VideoFrame f = null;
                    try {
                        f = new VideoFrame(lf.buffer, nowNs);
                        out.push(f);
                        pushed++;
                        lastPushedIntake = icNow;
                        lastPushNanos = nowNs;
                    } catch (Throwable t) {
                    } finally {
                        if (f != null) {
                            // The VideoFrame has no extra retain; releasing it balances the retained `lf` reference.
                            try { f.release(); } catch (Throwable x) { }
                            consumed = true;
                        }
                    }
                }
                if (!consumed) { try { lf.release(); } catch (Throwable x) { } }
            }

            long tnow = System.nanoTime();
            if (tnow - statWindow >= 2_000_000_000L) {
                double pf = pushed * 1_000_000_000.0 / (tnow - statWindow);
                long ic = intakeCount;
                double inf = (ic - statIntake) * 1_000_000_000.0 / (tnow - statWindow);
                String msg = String.format(Locale.ROOT, "画面推送 %.1ffps 源更新 %.1ffps %dx%d", pf, inf, lastW, lastH);
                try { log.accept(msg); } catch (Throwable t) { }
                pushed = 0;
                statIntake = ic;
                statWindow = tnow;
            }
        }
    }

    @Override public void close() {
        running = false;
        LockSupport.unpark(thread);
        try { subscription.close(); } catch (Throwable t) { }
        try { source.close(); } catch (Throwable t) { }
        try { thread.join(600); } catch (InterruptedException e) { }
        synchronized (lock) {
            if (latest != null) { try { latest.release(); } catch (Throwable t) { } latest = null; }
        }
    }
}