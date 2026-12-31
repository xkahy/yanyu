package com.xk.remote;

import dev.onvoid.webrtc.client.Devices;
import dev.onvoid.webrtc.client.LocalVideo;
import dev.onvoid.webrtc.client.ScreenOptions;
import dev.onvoid.webrtc.client.Subscription;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.desktop.DesktopSource;

import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.Color;
import java.awt.Graphics;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Diagnostic: compare what the native screen source delivers with what Robot actually sees. */
public class CaptureProbe {
    public static void main(String[] args) throws Exception {
        final int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 3;
        Devices dev = RtcRuntime.get().media().devices();
        List<DesktopSource> screens = dev.screens();
        System.out.println("screens=" + screens.size());
        for (DesktopSource s : screens) {
            System.out.println("  id=" + s.id + " title=" + s.title);
        }
        if (screens.isEmpty()) { System.out.println("NO SCREEN"); return; }

        LocalVideo source = RtcRuntime.get().media().screen(
            ScreenOptions.screen(screens.get(0)).frameRate(60).maxSize(1920, 1920).build());
        AtomicInteger srcFrames = new AtomicInteger();
        Subscription sub = source.onFrame(f -> srcFrames.incrementAndGet());
        Thread.sleep(700);
        int before = srcFrames.get();

        final int[] tick = {0};
        javax.swing.JFrame anim = new JFrame("xk-probe");
        anim.setUndecorated(true); anim.setSize(Toolkit.getDefaultToolkit().getScreenSize()); anim.setLocation(0, 0);
        anim.setAlwaysOnTop(true);
        JPanel pane = new JPanel() {
            @Override protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                int i = tick[0];
                g.setColor(new Color((i * 97) % 256, (i * 57 + 40) % 256, (i * 33 + 80) % 256));
                g.fillRect(0, 0, getWidth(), getHeight());
                g.setColor(Color.WHITE);
                g.drawString("tick " + i, 60, 60);
            }
        };
        Timer t = new Timer(20, e -> { tick[0]++; pane.repaint(); });
        SwingUtilities.invokeAndWait(() -> { anim.setContentPane(pane); anim.setVisible(true); });
        t.start();

        Robot robot = new Robot();
        Rectangle screen = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
        int robotShots = 0, robotChanges = 0;
        long lastSig = Long.MIN_VALUE;
        long t0 = System.nanoTime();
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        long next = System.nanoTime();
        while (System.nanoTime() < end) {
            long now = System.nanoTime();
            while (now < next) { Thread.sleep(2); now = System.nanoTime(); }
            next += 33_000_000L;
            BufferedImage img = robot.createScreenCapture(screen);
            robotShots++;
            int w = img.getWidth(), h = img.getHeight();
            long sig = 1469598103934665603L;
            int stepX = Math.max(1, w / 64), stepY = Math.max(1, h / 36);
            for (int y = 0; y < h; y += stepY) {
                for (int x = 0; x < w; x += stepX) {
                    int rgb = img.getRGB(x, y);
                    sig ^= (rgb & 0xFFFFFF);
                    sig *= 1099511628211L;
                }
            }
            if (sig != lastSig) { robotChanges++; lastSig = sig; }
        }
        t.stop();
        SwingUtilities.invokeAndWait(anim::dispose);
        int srcNew = srcFrames.get() - before;
        double secs = (System.nanoTime() - t0) / 1e9;
        System.out.printf("DURATION=%.1fs%n", secs);
        System.out.printf("SOURCE new frames=%d (%.1f fps) total=%d%n", srcNew, srcNew / secs, srcFrames.get());
        System.out.printf("ROBOT shots=%d (%.1f fps) unique-changed=%d (%.1f fps)%n", robotShots, robotShots / secs, robotChanges, robotChanges / secs);
        sub.close();
        source.close();
        RtcRuntime.shutdown();
        System.exit(0);
    }
}