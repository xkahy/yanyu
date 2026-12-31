package com.xk.remote;

import dev.onvoid.webrtc.client.RemoteVideo;
import dev.onvoid.webrtc.media.video.I420Buffer;
import dev.onvoid.webrtc.media.video.VideoFrame;

import javax.swing.SwingUtilities;

import java.nio.ByteBuffer;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Headless integration test: pair over real signaling, receive WebRTC video, verify wrong-code rejection.
 *
 * Injector mode (-Dxk.injector.test=1): skips the wrong-code test and the animation window, forces
 * encoderMode=injector and 640x360@30, then checks that the receiver actually decodes changing frames while the
 * host feeds ffmpeg libx264 access units through RTCEncodedVideoFrameInjector.
 */
public class SelfTest {
    public static void main(String[] args) throws Exception {
        final long tStart = System.currentTimeMillis();
        System.out.println("[selftest] starting");
        // "1" as well as "true": Boolean.getBoolean would only accept the latter.
        final boolean zeroTest = HostEngine.zeroMode();
        final boolean injectorTest = HostEngine.flag("xk.injector.test")
        || "injector".equalsIgnoreCase(System.getProperty("xk.encoder.mode", ""))
        || zeroTest;
        System.out.println("[selftest] injectorTest=" + injectorTest + " zeroTest=" + zeroTest
            + " encoderMode=" + System.getProperty("xk.encoder.mode"));
        final boolean fsTest = "1".equals(System.getProperty("xk.selftest.fileshare"))
            || "true".equalsIgnoreCase(System.getProperty("xk.selftest.fileshare"));
        if (fsTest) System.out.println("[selftest] fileshare E2E enabled (-Dxk.selftest.fileshare=1)");
        // -Dxk.selftest.fileonly=1: device-list 「文件」 independent file-only connection (connect {fileOnly:true}):
        // no video/audio/capture expected; only DataChannel + file protocol, then the same fs list/download/upload E2E.
        final boolean fileOnlyTest = HostEngine.flag("xk.selftest.fileonly");
        if (fileOnlyTest) System.out.println("[selftest] fileOnly E2E enabled (-Dxk.selftest.fileonly=1)");
        String base = System.getProperty("xk.selftest.dir", System.getProperty("java.io.tmpdir") + "/xkremote-selftest-" + System.currentTimeMillis());
        String hid = String.valueOf(920000000 + new java.security.SecureRandom().nextInt(70000000));
        String cid = String.valueOf(920000000 + new java.security.SecureRandom().nextInt(70000000));
        while (cid.equals(hid)) cid = String.valueOf(920000000 + new java.security.SecureRandom().nextInt(70000000));

        java.io.File hdir = new java.io.File(base, "host");
        java.io.File cdir = new java.io.File(base, "ctrl");
        Config hc = Config.loadOrCreate(hdir, hid); hc.pairCode = "123456";
        // ---- optional file-transfer E2E fixtures: a temp shared folder on the host + a local upload source ----
        java.io.File fsShare = new java.io.File(base, "share");
        java.io.File fsSub = new java.io.File(fsShare, "sub");
        java.io.File fsUpSrc = new java.io.File(base, "ctrl-upload.bin");
        if (fsTest || fileOnlyTest) {
            fsSub.mkdirs();
            java.nio.file.Files.write(new java.io.File(fsShare, "hello.bin").toPath(), testPattern(200_000, 3));
            java.nio.file.Files.write(new java.io.File(fsSub, "nested.bin").toPath(), testPattern(1024, 7));
            java.nio.file.Files.write(fsUpSrc.toPath(), testPattern(150_000, 5));
            hc.fileShareRoot = fsShare.getAbsolutePath();
            System.setProperty("xk.fileshare.root", fsShare.getAbsolutePath());
        }
        if (injectorTest) {
            hc.encoderMode = zeroTest ? "zero" : "injector";
            // zero mode keeps the REAL default first-frame watchdog (2500ms) on purpose: the host sends
            // quality_state {"encoder":"zero"} and the controller (ControllerEngine) relaxes its watchdog itself.
            // Only the legacy injector (ffmpeg) test keeps the wider 8000ms override.
            if (!zeroTest && System.getProperty("xk.noframe.timeout.ms") == null) System.setProperty("xk.noframe.timeout.ms", "8000");
        }
        hc.save(hdir);
        if (System.getProperty("xk.encoder.mode") == null) System.setProperty("xk.encoder.mode", hc.encoderMode);
        if ((fsTest || fileOnlyTest) && System.getProperty("xk.fileshare.downloads") == null) {
            System.setProperty("xk.fileshare.downloads", new java.io.File(base, "downloads").getAbsolutePath());
        }
        if (System.getProperty("xk.static.grace.seconds") == null) System.setProperty("xk.static.grace.seconds", String.valueOf(hc.staticGraceSeconds));
        if (System.getProperty("xk.static.keep.fps") == null) System.setProperty("xk.static.keep.fps", String.valueOf(hc.staticKeepFpsCap));
        Config cc = Config.loadOrCreate(cdir, cid);

        SignalClient hs = new SignalClient(hc);
        SignalClient cs = new SignalClient(cc);

        final CountDownLatch ctrlConnected = new CountDownLatch(1);
        final CountDownLatch ctrlDisconnected = new CountDownLatch(1);
        final CountDownLatch firstFrame = new CountDownLatch(1);
        final AtomicInteger frameCount = new AtomicInteger();
        final Set<Integer> frameHashes = ConcurrentHashMap.newKeySet();
        final AtomicInteger distinctFrames = new AtomicInteger();
        final AtomicBoolean wrongCodeRejected = new AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<FileShareController> fsLive = new java.util.concurrent.atomic.AtomicReference<>();
        final String[] transport = { "" };
        final String[] lastErr = { "" };
        final int[] frameSize = { 0, 0 };

        HostEngine host = new HostEngine(hc, hs, new HostEngine.Listener() {
            @Override public void onStatus(String text) { System.out.println("[host-status] " + text); }
            @Override public void onControlState(boolean controlled, String peerId, String detail) { System.out.println("[host-state] controlled=" + controlled + " peer=" + peerId + " " + detail); }
            @Override public void onFileState(boolean active, String peerId, String detail) { System.out.println("[host-file-state] active=" + active + " peer=" + peerId + " " + detail); }
            @Override public void onLog(String line) { System.out.println("[host] " + line); }
        });

        ControllerEngine ctrl = new ControllerEngine(cc, cs, new ControllerEngine.Listener() {
            @Override public void onStatus(String text) { System.out.println("[ctrl-status] " + text); }
            @Override public void onConnected() { System.out.println("[ctrl] connected"); ctrlConnected.countDown(); }
            @Override public void onDisconnected(String reason) {
                System.out.println("[ctrl-disconnected] " + reason); lastErr[0] = reason;
                if (reason != null && reason.contains("配对码错误")) { wrongCodeRejected.set(true); ctrlDisconnected.countDown(); }
                else ctrlDisconnected.countDown();
            }
            @Override public void onVideo(RemoteVideo video) {
                System.out.println("[ctrl] got remote video track");
                video.onFrame((VideoFrame f) -> {
                    int w = f.buffer.getWidth(), h = f.buffer.getHeight();
                    frameSize[0] = w; frameSize[1] = h;
                    int n = frameCount.incrementAndGet();
                    if (n == 1) System.out.println("[ctrl] first frame " + w + "x" + h + " at +" + (System.currentTimeMillis() - tStart) + "ms");
                    // Content hash of the luma plane: proves the picture actually changes, not just that frames arrive.
                    try {
                        I420Buffer i = f.buffer instanceof I420Buffer ? (I420Buffer) f.buffer : f.buffer.toI420();
                        try {
                            ByteBuffer y = i.getDataY();
                            int stride = i.getStrideY(), fw = i.getWidth(), rows = Math.min(i.getHeight(), 180);
                            int hsh = 1;
                            for (int r = 0; r < rows; r++) {
                                int off = r * stride;
                                for (int c = 0; c < fw; c += 4) hsh = 31 * hsh + (y.get(off + c) & 0xFF);
                            }
                            if (frameHashes.size() < 4096 && frameHashes.add(hsh)) distinctFrames.set(frameHashes.size());
                        } finally {
                            if (i != f.buffer) i.release();
                        }
                    } catch (Throwable ignore) { }
                    firstFrame.countDown();
                });
            }
            @Override public void onTransport(String text) { transport[0] = text; System.out.println("[ctrl-transport] " + text); }
            @Override public void onLog(String line) { System.out.println("[ctrl] " + line); }
            @Override public void onChannelText(String text) {
                // Same wiring as UiApp.onChannelText: fs_* JSON goes to the file-transfer controller.
                FileShareController f = fsLive.get();
                if (f != null && text != null && text.startsWith("{") && text.contains("\"fs_")) f.onText(text);
            }
            @Override public void onChannelBinary(byte[] data) {
                FileShareController f = fsLive.get();
                if (f != null) f.onBinary(data);
            }
        });

        hs.start(); cs.start();
        if (injectorTest) {
            // The first child process of this JVM took ~5s to create on this machine (observed 3x in the host's
            // event thread). Absorb it here, in parallel with signaling/ICE, so ffmpeg starts immediately at CONNECTED.
            Thread warm = new Thread(() -> {
                long t = System.nanoTime();
                try {
                    Process p = new ProcessBuilder("C:\\Windows\\System32\\cmd.exe", "/c", "exit", "0").redirectErrorStream(true).start();
                    p.getInputStream().readAllBytes(); p.waitFor();
                    System.out.println("[selftest] child-process warmup " + ((System.nanoTime() - t) / 1_000_000L) + "ms");
                } catch (Throwable e) { System.out.println("[selftest] child-process warmup failed: " + e); }
            }, "injector-warmup");
            warm.setDaemon(true);
            warm.start();
        }
        long deadline = System.currentTimeMillis() + 12000;
        while (System.currentTimeMillis() < deadline && (!hs.isOnline() || !cs.isOnline())) Thread.sleep(100);
        if (!hs.isOnline() || !cs.isOnline()) { System.out.println("[selftest] FAIL: signaling not connected"); System.exit(2); }
        if (fileOnlyTest) {
            // Independent file-only connection E2E: controller uses connectFileOnly (connect has fileOnly:true);
            // the host must accept without video/audio/capture and serve fs_* over the "xk" DataChannel.
            System.out.println("[selftest][fileonly] connectFileOnly -> " + hid + " (no video/audio expected)");
            ctrl.connectFileOnly(hid, "123456");
            boolean conn = ctrlConnected.await(20, TimeUnit.SECONDS);
            boolean chan = conn && waitUntil(ctrl::isConnected, 8000);
            boolean fsOk = chan && runFileShareE2E(ctrl, fsLive, fsShare, fsUpSrc, new java.io.File(base));
            System.out.println("[selftest][fileonly] connected=" + conn + " channel=" + chan + " fileshare=" + fsOk);
            ctrl.disconnect("selftest done", true);
            host.shutdown();
            Thread.sleep(300);
            hs.stop(); cs.stop();
            RtcRuntime.shutdown();
            boolean pass = conn && chan && fsOk;
            System.out.println("[selftest][fileonly] " + (pass ? "PASS" : "FAIL"));
            System.exit(pass ? 0 : 1);
            return;
        }
        if (!injectorTest) Thread.sleep(600);

        if (!injectorTest) {
            System.out.println("[selftest] wrong-code test");
            ctrl.connect(hid, "000000");
            if (!ctrlDisconnected.await(10, TimeUnit.SECONDS) || !wrongCodeRejected.get()) {
                System.out.println("[selftest] FAIL: wrong code was not rejected (" + lastErr[0] + ")");
                System.exit(3);
            }
        } else {
            System.out.println("[selftest] injector test: wrong-code check skipped, encoderMode="
            + (zeroTest ? "zero (WGC->VP NV12->MF hardware H.264 MFT->AU ring)" : "injector (ffmpeg libx264)") + ", target "
            + System.getProperty("xk.selftest.quality.w", HostEngine.flag("xk.injector.test") ? "640" : "1280") + "x"
            + System.getProperty("xk.selftest.quality.h", HostEngine.flag("xk.injector.test") ? "360" : "720") + "@"
            + System.getProperty("xk.selftest.quality.fps", HostEngine.flag("xk.injector.test") ? "30" : "60")
            + (zeroTest ? "" : " libx264"));
        }

        System.out.println("[selftest] correct-code test");
        int before = frameCount.get();
        ctrl.connect(hid, "123456");
        boolean ok = ctrlConnected.await(20, TimeUnit.SECONDS);
        final int injFps = Integer.parseInt(System.getProperty("xk.selftest.quality.fps", HostEngine.flag("xk.injector.test") ? "30" : "60"));
        final int injW = Integer.parseInt(System.getProperty("xk.selftest.quality.w", HostEngine.flag("xk.injector.test") ? "640" : "1280"));
        final int injH = Integer.parseInt(System.getProperty("xk.selftest.quality.h", HostEngine.flag("xk.injector.test") ? "360" : "720"));
        if (injectorTest) {
            // Request the real target geometry early (data channel may still be opening right at CONNECTED); testsrc2
            // defaults stay 640x360@30, real capture defaults to 1280x720@60 unless overridden by xk.selftest.quality.*.
            for (int i = 0; i < 8 && !firstFrame.await(i == 0 ? 400 : 100, TimeUnit.MILLISECONDS); i++) ctrl.sendQuality(injFps, injW, injH);
        }
        boolean frames = ok && firstFrame.await(injectorTest ? 25 : 15, TimeUnit.SECONDS);
        // ---- optional file-transfer E2E over the real "xk" DataChannel (list → download → upload with md5 checks) ----
        boolean fsOk = true;
        if (fsTest) {
            if (!frames) {
                System.out.println("[selftest][fileshare] FAIL: video/session did not come up");
                fsOk = false;
            } else {
                try {
                    fsOk = runFileShareE2E(ctrl, fsLive, fsShare, fsUpSrc, new java.io.File(base));
                } catch (Throwable t) {
                    fsOk = false;
                    System.out.println("[selftest][fileshare] exception: " + t);
                    t.printStackTrace(System.out);
                }
                System.out.println("[selftest][fileshare] " + (fsOk ? "PASS" : "FAIL"));
            }
        }
        final boolean fsPass = !fsTest || fsOk;
        String qf = System.getProperty("xk.selftest.quality.fps");
        if (qf != null) {
            int qw = Integer.parseInt(System.getProperty("xk.selftest.quality.w", "1920"));
            int qh = Integer.parseInt(System.getProperty("xk.selftest.quality.h", "1080"));
            System.out.println("[selftest] request quality fps=" + qf + " " + qw + "x" + qh);
            ctrl.sendQuality(Integer.parseInt(qf), qw, qh);
            Thread.sleep(1500);
        }
        String swSpec = System.getProperty("xk.selftest.switch", "").trim();
        boolean switchScenario = injectorTest && !swSpec.isEmpty();
        if (switchScenario) {
            int qw = Integer.parseInt(System.getProperty("xk.selftest.quality.w", "1920"));
            int qh = Integer.parseInt(System.getProperty("xk.selftest.quality.h", "1080"));
            System.out.println("[selftest] switch scenario: " + swSpec);
            for (String seg : swSpec.split(",")) {
                String[] sp = seg.trim().split(":");
                if (sp.length < 2) continue;
                int sf = Integer.parseInt(sp[0].trim());
                long hold = (long) (Double.parseDouble(sp[1].trim()) * 1000.0);
                long ts = System.currentTimeMillis();
                ctrl.sendQuality(sf, qw, qh);
                Thread.sleep(hold);
                System.out.println("[selftest] switch -> " + sf + "fps " + qw + "x" + qh + " held " + (System.currentTimeMillis() - ts) + "ms");
            }
        }
        if (injectorTest) {
            long observeMs = Math.max(400L, Long.getLong("xk.injector.test.observe", 1L) * 1000L);
            long t0 = System.currentTimeMillis();
            Thread.sleep(observeMs);
            int got = frameCount.get() - before;
            double secs = (System.currentTimeMillis() - t0) / 1000.0;
            String summary = host.injectorSummary();
            int hostFrames = 0, hostInjectErr = 0; long hostLost = 0, hostLate = 0;
            try {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("frames=(\\d+)").matcher(summary);
                if (m.find()) hostFrames = Integer.parseInt(m.group(1));
                m = java.util.regex.Pattern.compile("injectErr=(\\d+)").matcher(summary);
                if (m.find()) hostInjectErr = Integer.parseInt(m.group(1));
                m = java.util.regex.Pattern.compile("lost=(\\d+)").matcher(summary);
                if (m.find()) hostLost = Long.parseLong(m.group(1));
                m = java.util.regex.Pattern.compile("late=(\\d+)").matcher(summary);
                if (m.find()) hostLate = Long.parseLong(m.group(1));
            } catch (Exception ignore) { }
            System.out.println("[selftest] injector connected=" + ok + " frames=" + got + " distinct=" + distinctFrames.get()
                + " in " + String.format(java.util.Locale.ROOT, "%.1fs", secs) + " size=" + frameSize[0] + "x" + frameSize[1]
                + " at +" + (System.currentTimeMillis() - tStart) + "ms transport=" + transport[0]
                + " mode=" + (zeroTest ? "zero" : "injector")
                + " host[" + summary + "] keyReq=" + host.injectorKeyRequests());
            ctrl.disconnect("selftest done", true);
            host.shutdown();
            Thread.sleep(200);
            hs.stop(); cs.stop();
            RtcRuntime.shutdown();
            // zero (real hardware encode): additionally require changing decoded pictures (>5 distinct) and no inject errors
            boolean pass = ok && frames && got > 0 && distinctFrames.get() > (zeroTest ? 5 : 1) && hostFrames > 0
                && (!zeroTest || hostInjectErr == 0) && fsPass
                && (!switchScenario || (hostLost == 0 && hostLate == 0));
            System.out.println("[selftest] " + (pass ? "PASS" : "FAIL"));
            System.exit(pass ? 0 : 1);
            return;
        }
        // Show a small animated window so WebRTC has changing content (a static desktop legitimately drops to ~0 fps).
        final int[] tick = { 0 };
        final AtomicInteger animPaints = new AtomicInteger();
        String fastExe = System.getProperty("xk.selftest.fastanim.exe", "").trim();
        Process fastProc = null;
        if (!fastExe.isEmpty()) {
            try {
                fastProc = new ProcessBuilder(fastExe, "--sleep", System.getProperty("xk.selftest.fastanim.sleep", "5")).redirectErrorStream(true)
                    .redirectOutput(new java.io.File(base, "fastanim.log")).start();
            } catch (Exception e) {
                System.out.println("[selftest] fast animation source launch failed: " + e.getMessage());
                fastProc = null;
            }
        }
        javax.swing.JFrame anim = null;
        if (fastProc == null) {
            anim = new javax.swing.JFrame("xk-motion");
            anim.setUndecorated(true); anim.setSize(java.awt.Toolkit.getDefaultToolkit().getScreenSize()); anim.setLocation(0, 0); anim.setAlwaysOnTop(true);
        }
        javax.swing.JPanel ap = new javax.swing.JPanel() {
            @Override protected void paintComponent(java.awt.Graphics g) {
                super.paintComponent(g);
                // Bit-mask (not %255) so the 17-step tick has a full 256-color period instead of repeating every 15 paints.
                g.setColor(new java.awt.Color((tick[0] * 31) & 255, (tick[0] * 57) & 255, (tick[0] * 83) & 255));
                g.fillRect(0, 0, getWidth(), getHeight());
                g.setColor(java.awt.Color.WHITE);
                g.fillRect((tick[0] * 7) % Math.max(1, getWidth() - 40), (tick[0] * 5) % Math.max(1, getHeight() - 40), 40, 40);
                g.drawString("motion " + tick[0], 20, 30);
                animPaints.incrementAndGet();
            }
        };
        // Animation cadence: default 4ms (~250Hz) so 120fps capture paths (WGC/DXGI) are actually exercised.
        // Older runs used 25ms (40fps content), which caps any capture backend at ~40fps regardless of its speed.
        int animMs = Math.max(1, Integer.getInteger("xk.selftest.anim.ms", 4));
        javax.swing.Timer animTimer = null;
        if (fastProc == null) {
            final javax.swing.JFrame fanim = anim;
            animTimer = new javax.swing.Timer(animMs, e -> { tick[0] += 17; ap.repaint(); });
            SwingUtilities.invokeAndWait(() -> { fanim.setContentPane(ap); fanim.setVisible(true); });
            animTimer.start();
        }
        animPaints.set(0);
        long t0 = System.currentTimeMillis();
        long animSecs = Math.max(2L, Long.getLong("xk.selftest.anim.seconds", 2L));
        Thread.sleep(animSecs * 1000L);
        if (animTimer != null) animTimer.stop();
        if (anim != null) { final javax.swing.JFrame fanim = anim; SwingUtilities.invokeAndWait(fanim::dispose); }
        if (fastProc != null) {
            try { fastProc.destroy(); fastProc.waitFor(2, TimeUnit.SECONDS); } catch (Exception ignore) { }
        }
        int got = frameCount.get() - before;
        double secs = (System.currentTimeMillis() - t0) / 1000.0;
        if (fastProc != null) {
            System.out.println("[selftest] fast animation source=" + fastExe + " (external full-screen GDI, ~170-600 paints/s depending on --sleep)");
        } else {
            System.out.println("[selftest] animation paints=" + animPaints.get() + " rate="
                + String.format(java.util.Locale.ROOT, "%.1f", animPaints.get() / secs) + "fps (timer=" + animMs + "ms)");
        }
        System.out.println("[selftest] connected=" + ok + " frames=" + got + " in " + String.format(java.util.Locale.ROOT, "%.1fs", secs)
            + " size=" + frameSize[0] + "x" + frameSize[1] + " transport=" + transport[0]);

        ctrl.disconnect("selftest done", true);
        host.shutdown();
        Thread.sleep(300);
        hs.stop(); cs.stop();
        RtcRuntime.shutdown();
        boolean pass = ok && frames && got > 5 && fsPass;
        System.out.println("[selftest] " + (pass ? "PASS" : "FAIL"));
        System.exit(pass ? 0 : 1);
    }

    // ------------------------------------------------------------------ file-transfer E2E helper

    /** Deterministic test bytes: pattern byte = (i * mul + 17) & 0xFF. */
    static byte[] testPattern(int len, int mul) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) b[i] = (byte) ((i * mul + 17) & 0xFF);
        return b;
    }

    static String md5Hex(byte[] data) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte x : d) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) return true;
            Thread.sleep(50);
        }
        return cond.getAsBoolean();
    }

    /**
     * Runs over the live session's real "xk" DataChannel through FileShareController:
     * fs_info → fs_list(root + sub) → download hello.bin (verify md5) → upload ctrl-upload.bin (verify md5 on host).
     */
    private static boolean runFileShareE2E(final ControllerEngine ctrl,
                                           final java.util.concurrent.atomic.AtomicReference<FileShareController> fsLive,
                                           final java.io.File shareRoot, final java.io.File upSrc, final java.io.File base) throws Exception {
        if (!waitUntil(ctrl::isConnected, 8000)) {
            System.out.println("[selftest][fileshare] FAIL: controller DataChannel not connected");
            return false;
        }
        final java.util.concurrent.atomic.AtomicReference<String> infoRoot = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<String> infoErr = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.CountDownLatch infoLatch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger listId = new java.util.concurrent.atomic.AtomicInteger(-1);
        final java.util.concurrent.atomic.AtomicReference<String> listParent = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<java.util.List<FileShareController.Entry>> listEntries = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.CountDownLatch listLatch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<java.io.File> dlFile = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicLong dlBytes = new java.util.concurrent.atomic.AtomicLong(-1);
        final java.util.concurrent.CountDownLatch dlLatch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicLong upBytes = new java.util.concurrent.atomic.AtomicLong(-1);
        final java.util.concurrent.CountDownLatch upLatch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<String> fail = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicLong dlProgress = new java.util.concurrent.atomic.AtomicLong(-1);
        final java.util.concurrent.atomic.AtomicLong ulProgress = new java.util.concurrent.atomic.AtomicLong(-1);

        FileShareController fc = new FileShareController(new FileShareController.Outbound() {
            @Override public void sendText(String text) throws Exception {
                if (!ctrl.sendChannelText(text)) throw new java.io.IOException("数据通道未就绪");
            }
            @Override public void sendBinary(byte[] frame) throws Exception {
                if (!ctrl.sendChannelBinary(frame)) throw new java.io.IOException("数据通道未就绪");
            }
            @Override public long bufferedAmount() { return ctrl.channelBufferedAmount(); }
        });
        fc.setListener(new FileShareController.Listener() {
            @Override public void onInfo(String root, boolean enabled, String error) {
                infoRoot.set(root == null ? "" : root);
                infoErr.set(error);
                infoLatch.countDown();
            }
            @Override public void onList(int id, String path, String parent, java.util.List<FileShareController.Entry> entries) {
                listId.set(id);
                listParent.set(parent);
                listEntries.set(entries);
                listLatch.countDown();
            }
            @Override public void onProgress(int id, boolean upload, String name, long done, long total) {
                if (upload) ulProgress.set(done); else dlProgress.set(done);
            }
            @Override public void onDownloadDone(int id, String name, long bytes, java.io.File savedTo) {
                dlFile.set(savedTo);
                dlBytes.set(bytes);
                dlLatch.countDown();
            }
            @Override public void onUploadDone(int id, String name, long bytes) {
                upBytes.set(bytes);
                upLatch.countDown();
            }
            @Override public void onFailed(int id, String msg) {
                fail.set(msg == null ? "failed" : msg);
                infoLatch.countDown();
                listLatch.countDown();
                dlLatch.countDown();
                upLatch.countDown();
            }
        });

        // Wire incoming fs_* text + binary frames (same as UiApp.onChannelText / onChannelBinary).
        fsLive.set(fc);

        // 1) fs_info
        fc.requestInfo();
        if (!infoLatch.await(8, TimeUnit.SECONDS) || infoErr.get() != null || infoRoot.get() == null || infoRoot.get().isEmpty()) {
            System.out.println("[selftest][fileshare] FAIL fs_info: error=" + infoErr.get());
            fc.shutdown();
            return false;
        }
        System.out.println("[selftest][fileshare] info root=" + infoRoot.get() + " enabled=true");

        // 2) fs_list root
        int lid = fc.list("");
        if (!listLatch.await(8, TimeUnit.SECONDS) || listId.get() != lid || listEntries.get() == null) {
            System.out.println("[selftest][fileshare] FAIL fs_list: " + fail.get());
            fc.shutdown();
            return false;
        }
        int nRoot = listEntries.get().size();
        boolean hasHello = false;
        for (FileShareController.Entry e : listEntries.get()) if ("hello.bin".equals(e.name) && !e.dir) hasHello = true;
        System.out.println("[selftest][fileshare] list / entries=" + nRoot + " parent=" + listParent.get() + " hello.bin=" + hasHello);
        if (!hasHello) { fc.shutdown(); return false; }

        // 3) download hello.bin (host -> controller), 200000 bytes / 13 FSDL frames
        byte[] expectedDl = testPattern(200_000, 3);
        String expectedDlMd5 = md5Hex(expectedDl);
        int did = fc.download("hello.bin");
        if (!dlLatch.await(20, TimeUnit.SECONDS) || dlFile.get() == null || fail.get() != null) {
            System.out.println("[selftest][fileshare] FAIL download: " + fail.get());
            fc.shutdown();
            return false;
        }
        byte[] gotDl = java.nio.file.Files.readAllBytes(dlFile.get().toPath());
        String gotDlMd5 = md5Hex(gotDl);
        boolean dlOk = gotDl.length == expectedDl.length && gotDlMd5.equals(expectedDlMd5);
        System.out.println("[selftest][fileshare] download hello.bin bytes=" + gotDl.length + " md5=" + gotDlMd5
            + " expectedMd5=" + expectedDlMd5 + " saved=" + dlFile.get().getAbsolutePath() + " progress=" + dlProgress.get()
            + " id=" + did + " -> " + (dlOk ? "OK" : "MISMATCH"));
        if (!dlOk) { fc.shutdown(); return false; }

        // 4) upload ctrl-upload.bin into sub/ (controller -> host), 150000 bytes / 10 FSUL frames
        byte[] expectedUl = java.nio.file.Files.readAllBytes(upSrc.toPath());
        String expectedUlMd5 = md5Hex(expectedUl);
        int uid = fc.upload(upSrc, "sub");
        if (!upLatch.await(20, TimeUnit.SECONDS) || fail.get() != null) {
            System.out.println("[selftest][fileshare] FAIL upload: " + fail.get());
            fc.shutdown();
            return false;
        }
        java.io.File hostCopy = new java.io.File(new java.io.File(shareRoot, "sub"), upSrc.getName());
        byte[] gotUl = hostCopy.isFile() ? java.nio.file.Files.readAllBytes(hostCopy.toPath()) : new byte[0];
        String gotUlMd5 = md5Hex(gotUl);
        boolean ulOk = gotUl.length == expectedUl.length && gotUlMd5.equals(expectedUlMd5) && upBytes.get() == expectedUl.length;
        System.out.println("[selftest][fileshare] upload sub/" + upSrc.getName() + " bytes=" + gotUl.length + " md5=" + gotUlMd5
            + " expectedMd5=" + expectedUlMd5 + " doneBytes=" + upBytes.get() + " progress=" + ulProgress.get()
            + " id=" + uid + " host=" + hostCopy.getAbsolutePath() + " -> " + (ulOk ? "OK" : "MISMATCH"));

        // 5) list sub/ again: host must show the uploaded file (poll listId/listEntries updated by onList)
        int beforeListId = listId.get();
        int lid2 = fc.list("sub");
        boolean listed = waitUntil(() -> listId.get() == lid2 && listEntries.get() != null, 8000);
        boolean hasUploaded = false;
        if (listed) for (FileShareController.Entry e : listEntries.get()) if (upSrc.getName().equals(e.name) && !e.dir) hasUploaded = true;
        System.out.println("[selftest][fileshare] list sub/ entries=" + (listed && listEntries.get() != null ? listEntries.get().size() : -1)
            + " uploaded=" + hasUploaded + " previousListId=" + beforeListId);
        fc.shutdown();
        return listed && hasUploaded;
    }
}