package com.xk.remote;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import dev.onvoid.webrtc.RTCEncodedVideoFrameInjector;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * encoderMode=zero: zero-copy hardware H.264 source for the RTCEncodedVideoFrameInjector.
 *
 * <p>wgc_mft_capture.exe (extracted from the jar, /dxgi/wgc_mft_capture.exe) captures the primary display with
 * WGC, converts BGRA-&gt;NV12 on the GPU (D3D11 VideoProcessor) and feeds a Media Foundation hardware H.264 MFT
 * directly with the D3D11 texture. The resulting Annex-B access units are published in a named shared-memory
 * ring (see ZERO_COPY_MFT_SHM.md); this class only maps the ring and hands each AU to injectFrame().</p>
 *
 * <p>Key-frame requests from WebRTC (observer.onKeyFrameRequest) and bitrate allocations
 * (observer.onBitrateChange) are written into the ring control block (forceIDR, bitrate); the helper applies
 * them with ICodecAPI. WebRTC then only packetizes the already encoded H.264.</p>
 */
final class ZeroMftSource implements AutoCloseable {
    private static final int FILE_MAP_READ = 0x0004;
    private static final int FILE_MAP_WRITE = 0x0002;
    private static final int FILE_MAP_RW = FILE_MAP_READ | FILE_MAP_WRITE; // control block writes (bitrate / forceIDR)
    private static final int RING_HEADER = 256;
    private static final int SLOT_HEADER = 32;
    private static final int MAGIC = 0x31414B58; // "XKA1"

    interface K32Shm2 extends Library {
        K32Shm2 INSTANCE = Native.load("kernel32", K32Shm2.class);
        Pointer OpenFileMappingW(int dwDesiredAccess, boolean bInheritHandle, WString lpName);
        Pointer MapViewOfFile(Pointer hFileMappingObject, int dwDesiredAccess, int dwFileOffsetHigh, int dwFileOffsetLow, int dwNumberOfBytesToMap);
        boolean UnmapViewOfFile(Pointer lpBaseAddress);
        boolean CloseHandle(Pointer hObject);
    }

    private final Consumer<String> log;
    private final int width, height, fps;
    private final String mapName;
    private final Process proc;
    private volatile int wantBitrate;
    private volatile RTCEncodedVideoFrameInjector injector;
    private volatile boolean running = true;
    private volatile boolean closed = false;
    private volatile boolean synced = false; // wait for a keyframe after (re)attach
    private volatile boolean pendingKeyReq = false; // forceIDR requested before the ring was mapped
    private volatile int pendingKeyReqVal = 1;      // 1 = scene/force, 2 = PLI (1.7.10: helper treats 2 as PLI, 500 ms gate)
    private Thread readerThread, logThread;
    private volatile Pointer mapHandle, viewPtr;
    private volatile int slots = 0, payloadCap = 0;
    private Memory auBuf;   // reusable direct buffer: ring -> native memory (no heap byte[] copy, injectFrame reads it directly)
    private volatile String failure = "";
    private final long startNs = System.nanoTime();

    private final AtomicLong framesInjected = new AtomicLong();
    private final AtomicLong keyFrames = new AtomicLong();
    private final AtomicLong bytesInjected = new AtomicLong();
    private final AtomicLong injectErrors = new AtomicLong();
    private final AtomicLong keyRequests = new AtomicLong();
    private final AtomicLong auSeen = new AtomicLong();
    private final AtomicLong auLost = new AtomicLong();   // overwritten/torn slots skipped by the reader
    private final AtomicLong auPreSync = new AtomicLong(); // AUs dropped while not attached / waiting for a keyframe
    private volatile long maxInjectMsStat = 0;
    private volatile long maxInjectMs = 0;
    private volatile long auIndex = 0;
    // Runtime geometry (shared-memory control block: w@88, h@92, fps@96, gen@100, ack@104). The helper rebuilds its
    // VideoProcessor output + hardware MFT in place (~0.1s) instead of being restarted (~5s spawn).
    private volatile int cfgW, cfgH, cfgFps;
    private final AtomicInteger geomGen = new AtomicInteger(0);
    // Injection pacing / diagnostics (reader thread only unless noted)
    private static final long LATE_REBASE_NS = 100_000_000L; // a frame later than this rebases the pts schedule
    private static final long PACE_FAR_NS = 150_000_000L;    // target further than this in the future = clock/stream discontinuity -> rebase
    // 1.5.23: constant playout delay (capture pts + PACE_DELAY_NS) so the schedule waits for the AU instead of always
    // running after it: encode latency variance (lat 5-25 ms) used to show up as 15-28 ms injection jitter.
    private static final long PACE_DELAY_NS = Math.max(0L, Math.min(120L, Long.getLong("xk.zero.pacedelayms", 30L))) * 1_000_000L;
    private final AtomicLong schedResyncs = new AtomicLong();
    private final AtomicLong lateFrames = new AtomicLong();      // total late (>100ms) frames
    private final AtomicLong lateFramesStat = new AtomicLong();  // late frames since the last TX log line
    private volatile long winMaxBurst = 0;        // max consecutive injectFrame calls within 2ms (per TX window)
    // 1.7.33: first-AU callback (HostEngine holds the old zeroSource = old-frame placeholder until the new source has
    // injected its first frame, so the WebRTC receiver never sees a gap/black switch).
    public volatile java.util.function.LongConsumer onFirstFrame;
    /** 1.7.34: while true this (NEW) source injects NOTHING into the WebRTC injector; the old source keeps injecting
     *  its last good frames. The gate opens on the first KEY (IDR) AU: onFirstFrame is called synchronously (host
     *  closes the old source), then the IDR itself is injected. Two sources never interleave in the injector. */
    public volatile boolean gateNew = false;
    // 1.7.40: pause = keep the WGC source/helper alive but stop injecting/submitting frames (secure desktop: helper AU
    // is the primary; on unlock the source is unpaused and the gate waits for its next KEY -> instant switch back).
    public volatile boolean paused = false;
    public void setPaused(boolean v) { paused = v; }
    public boolean isPaused() { return paused; }
    /** (re)arm the switch gate: inject nothing until the next KEY, then call cb once. */
    public void armGateForSwitch(java.util.function.LongConsumer cb) { onFirstFrame = cb; gateOpened = false; gateNew = true; }
    private volatile boolean gateOpened = false;
    private volatile boolean firstAuFired = false;
    private volatile long winJitterMaxNs = 0;     // max |actual inject interval - pts interval| (per TX window)
    private volatile long winPaceWaitMaxNs = 0;   // max pace wait (per TX window)

    ZeroMftSource(int width, int height, int fps, int bitrate, Consumer<String> log) { this(width, height, fps, bitrate, log, 0L); }

    /** 1.7.1: windowHwnd != 0 -> helper captures that window (WGC CreateForWindow; on failure monitor + region rect). */
    ZeroMftSource(int width, int height, int fps, int bitrate, Consumer<String> log, long windowHwnd) {
        this.windowHwnd = windowHwnd;
        this.log = log;
        this.width = Math.max(2, width & ~1);
        this.height = Math.max(2, height & ~1);
        this.fps = Math.max(1, Math.min(240, fps));
        this.cfgW = this.width; this.cfgH = this.height; this.cfgFps = this.fps;
        this.wantBitrate = clampBitrate(bitrate);
        DpiAwareness.ensure();
        File helper = ensureHelper();
        this.mapName = "Local\\XKRemoteZero_" + ProcessHandle.current().pid() + "_" + Long.toHexString(System.nanoTime());
        List<String> cmd = new ArrayList<>();
        cmd.add(helper.getAbsolutePath());
        cmd.add("--name"); cmd.add(mapName);
        cmd.add("--seconds"); cmd.add("0");
        cmd.add("--fps"); cmd.add(String.valueOf(this.fps));
        cmd.add("--width"); cmd.add(String.valueOf(this.width));
        cmd.add("--height"); cmd.add(String.valueOf(this.height));
        cmd.add("--bitrate"); cmd.add(String.valueOf(this.wantBitrate));
        cmd.add("--parent-pid"); cmd.add(String.valueOf(ProcessHandle.current().pid()));
        if (windowHwnd != 0) { cmd.add("--window"); cmd.add(String.valueOf(windowHwnd)); }
        String adapter = System.getProperty("xk.zero.adapter");
        if (adapter != null && !adapter.trim().isEmpty()) { cmd.add("--adapter"); cmd.add(adapter.trim()); }
        String s1 = System.getProperty("xk.zero.spsonce");
        if (s1 != null && !s1.trim().isEmpty()) { cmd.add("--sps-once"); cmd.add(s1.trim()); }
        String vms = System.getProperty("xk.zero.vbvms");
        if (vms != null && !vms.trim().isEmpty()) { cmd.add("--vbv-ms"); cmd.add(vms.trim()); }
        String ruse = System.getProperty("xk.zero.reuse");
        if (ruse != null && !ruse.trim().isEmpty()) { cmd.add("--reuse"); cmd.add(ruse.trim()); }
        String kb = System.getProperty("xk.zero.keepbusy");
        if (kb != null && !kb.trim().isEmpty()) { cmd.add("--keepbusy"); cmd.add(kb.trim()); }
        String mft = System.getProperty("xk.zero.mft");
        if (mft != null && !mft.trim().isEmpty()) { cmd.add("--mft"); cmd.add(mft.trim()); }
        log.accept("[zero] starting wgc_mft_capture (" + this.width + "x" + this.height + "@" + this.fps + " "
            + this.wantBitrate + "bps): " + String.join(" ", cmd));
        long spawnStart = System.nanoTime();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            this.proc = pb.start();
        } catch (Exception e) {
            running = false;
            throw new IllegalStateException("启动 zero 编码助手失败: " + e.getMessage(), e);
        }
        log.accept("[zero] helper started pid=" + proc.pid() + " ring=" + mapName
            + " spawnMs=" + ((System.nanoTime() - spawnStart) / 1_000_000L));
        logThread = new Thread(this::logHelper, "zero-helper-log");
        logThread.setDaemon(true);
        logThread.start();
        readerThread = new Thread(this::readLoop, "zero-ring");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    private static int clampBitrate(int b) {
        return Math.max(200_000, Math.min(100_000_000, b));
    }

    /** Attaches the WebRTC injector; AUs are only injected after a keyframe (SPS/PPS included by the helper). */
    void attachInjector(RTCEncodedVideoFrameInjector inj) {
        if (closed || inj == null) return;
        this.injector = inj;
        this.synced = false;
        requestKeyFrame();
        log.accept("[zero] injector attached; waiting for keyframe");
    }


    // ---- 1.7.5: Annex-B NAL scan of the direct AU buffer (SPS=7 / PPS=8 / IDR=5), used for stream start-up checks ----
    private static final class NalScan { int[] types = new int[8]; int n; boolean sps, pps, idr; }
    private static NalScan scanNals(java.nio.ByteBuffer bb, int len) {
        NalScan s = new NalScan();
        try {
            java.nio.ByteBuffer d = bb.duplicate();
            int zeros = 0;
            for (int i = 0; i < len; i++) {
                int b = d.get(i) & 0xFF;
                if (b == 0) { zeros++; continue; }
                if (b == 1 && zeros >= 2) {
                    if (i + 1 < len) {
                        int t = d.get(i + 1) & 0x1F;
                        if (s.n < s.types.length) s.types[s.n++] = t;
                        if (t == 7) s.sps = true; else if (t == 8) s.pps = true; else if (t == 5) s.idr = true;
                    }
                    zeros = 0; continue;
                }
                zeros = 0;
            }
        } catch (Throwable ignore) { }
        return s;
    }
    private static String nalList(NalScan s) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < s.n; i++) { if (i > 0) b.append(','); b.append(s.types[i]); }
        return b.append(']').toString();
    }


    /** Scene/force key request -&gt; ring control block offset 44 = 1 (helper: 4 s scene gate). The helper resets it to 0. */
    void requestKeyFrame() { requestKeyFrame0(1); }

    /** Receiver PLI / decoder key request -> ask the helper for a fresh IDR (ring@44=2). */
    void requestKeyFramePli() {
        requestKeyFrame0(2);
    }


    private void requestKeyFrame0(int val) {
        keyRequests.incrementAndGet();
        if (val == 2 || !pendingKeyReq) pendingKeyReqVal = val;   // PLI wins if both are pending
        pendingKeyReq = true;
        Pointer p = viewPtr;
        if (p != null) {
            try { p.setInt(44, pendingKeyReqVal); pendingKeyReq = false; pendingKeyReqVal = 1; } catch (Throwable ignore) { }
        }
    }

    private final Object bitrateLock = new Object();
    private volatile long targetBitrate = -1;     // current encoder bitrate target written to the helper (bps)
    private long brLastAdjustNs = 0;     // last time targetBitrate was changed (fall rate limit: 8% per 250 ms)
    private long brLastLogTarget = -1;
    private long hostCapBps = 0;         // host effective-bitrate cap (HostEngine.applyEffectiveQuality / attach)
    private long allocatedBps = -1;      // last WebRTC allocated bitrate (observer.onBitrateChange)

    /**
     * Quality floor: 1080p must not be encoded at ~1 Mbps (blurry); 1080p120 gets 3 Mbps, 1080p60 2.5 Mbps, 900p 2 Mbps,
     * 720p 1.5 Mbps. The floor acts as the safety net when WebRTC's allocated bitrate dips; the ceiling follows allocated
     * (capped by the host's effective-bitrate cap).
     */
    private volatile boolean directRoute = "1".equals(System.getProperty("xk.zero.direct", "0").trim());   // LAN/P2P direct (HostEngine setDirectRoute / -Dxk.zero.direct=1)
    private volatile boolean capableRoute = false;  // allocated >= 6M seen at least once = the path can carry more

    // ---- 1.6.4 game mode (HostEngine setGameMode): bitrate floor 10M even when static; WebRTC min >= 10M ----
    static final long GAME_MIN_BITRATE = 10_000_000L;
    private volatile boolean gameMode = false;
    void setGameMode(boolean on) {
        if (gameMode == on) return;
        gameMode = on;
        log.accept("[zero] game mode -> " + on + (on ? "（码率下限 10M，静止也 10M）" : "（恢复按内容调度）"));
        recomputeBitrate("game");
    }
    boolean isGameMode() { return gameMode; }

    /** HostEngine hook: true when the selected candidate pair is a direct LAN/P2P path (not relay / cellular). */
    void setDirectRoute(boolean direct) { directRoute = direct; }
    boolean isDirectRoute() { return directRoute || capableRoute; }

    private long bitrateFloor() {
        boolean lan = directRoute || capableRoute;
        // 1.5.23: on a direct LAN path GCC may still park its estimate at 4-5 M while the link is 100s of Mbit/s;
        // do not let that starve the encoder: 1080p60 floor 8M, 1080p120 floor 12M. Relay/cellular keep 4/4.5M.
        // 1.6.1: 30 fps tiers are scaled down (1080p30 direct 4M / relay 2.5M; 720p60 direct 3.5M / relay 1.5M) so a
        // low-fps tier is not forced to carry a 60fps-sized floor.
        if (cfgH >= 1080) {
            // 1.7.53: 1080p120 直连 12→16M / relay 4.5→8M；1080p60 直连 8→10M / relay 4→6M（中继下别压太低）
            if (cfgFps >= 90) return lan ? 16_000_000L : 8_000_000L;
            if (cfgFps >= 50) return lan ? 10_000_000L : 6_000_000L;
            return lan ? 4_000_000L : 2_500_000L;
        }
        if (cfgH >= 900) return lan ? (cfgFps >= 50 ? 4_500_000L : 3_000_000L) : (cfgFps >= 50 ? 2_500_000L : 1_800_000L);
        if (cfgH >= 720) return lan ? (cfgFps >= 50 ? 3_500_000L : 2_500_000L) : (cfgFps >= 50 ? 1_500_000L : 1_200_000L);
        return lan ? 2_000_000L : 900_000L;
    }

    // ---- 1.6.2: content-driven bitrate (content fps + change ratio + effective fps) ----
    // The helper reports (ring control block): effFps@136, contentFpsX10@140, changePermille@144. Bitrate target is
    // derived from what is on screen and the *actual* effective fps (no fixed 8M/12M floor, no following GCC allocated):
    //   static (content fps < 8)  -> 1..2 Mbps keepalive (by resolution)
    //   active                    -> perFrameBits(resolution, fps class, change) * effFps; 1080p baseline ≈ 100 kbit/frame
    //                                (60fps video ~6-12M, 120/144 games ~16-25M), clamped to the host cap (16M@60 / 30M@100+)
    // Changes are slew limited: rise <= 12 Mbps/s, fall <= 4 Mbps/s.
    private volatile boolean helperFbSeen = false;
    private final long windowHwnd;
    private volatile boolean helperWinCapture = false;   // ring @148: 1 = helper window-item capture active, 0 = monitor/fallback
    private volatile boolean screenOffRequested = false;  // ring @152: 1 = screen off -> helper GDI BitBlt fallback
    private volatile int helperEffFps = 0;
    private volatile int helperContentFpsX10 = -1;
    private volatile int helperChangePermille = 0;
    private long lastFeedbackPollNs = 0;
    private long lastSchedLogNs = 0;   // 1.7.9: 2 s [zero] sched log

    /**
     * True when recent content is moving: raw content fps >= 8, or the helper's effective fps is above the static
     * keepalive (>=16). Before the helper reports anything assume active (1.6.3: never start at 1.5M before the first
     * frame arrives; the helper's initial ring write is the active sentinel 1000).
     */
    // 1.7.54: 内容活跃滞回 —— 60/120fps 档 ↔ 12fps 静态保活（2.8M）不要瞬间来回切：helper 报静态后再保持 3s「活跃」
    // 才允许跌到 staticFloorBps；活跃样本一到立即回到活跃。
    static final long CONTENT_STATIC_HOLD_NS = 3_000_000_000L;
    private volatile long lastContentActiveNs = 0;
    boolean contentActive() {
        if (!helperFbSeen) return true;
        if (helperContentFpsX10 >= 80 || helperEffFps >= 16) return true;
        long last = lastContentActiveNs;
        return last != 0 && (System.nanoTime() - last) < CONTENT_STATIC_HOLD_NS;
    }

    /** Actual effective output fps chosen by the helper (content fps clamped to keepalive..cap); cfgFps = cap. */
    int effectiveFps() { return helperFbSeen && helperEffFps > 0 ? helperEffFps : cfgFps; }
    int contentFpsEstX10() { return helperFbSeen ? helperContentFpsX10 : -1; }
    int contentChangePermille() { return helperChangePermille; }
    int capFps() { return cfgFps; }
    /** 1.7.1: true when the helper is capturing the selected window as a WGC window item (false = monitor fallback). */
    boolean helperWinCapture() { return helperWinCapture; }
    /** 1.7.1: screen off -> helper switches to GDI BitBlt capture (WGC/DWM stops producing frames with the monitor off). */
    void setScreenOff(boolean off) {
        screenOffRequested = off;
        Pointer p = viewPtr;
        if (p != null) { try { p.setInt(152, off ? 1 : 0); } catch (Throwable ignore) { } }
        log.accept("[screen] " + (off ? "off" : "on") + " -> helper capture " + (off ? "fallback gdi" : "back to wgc"));
    }

    private void pollHelperFeedback() {
        Pointer p = viewPtr;
        if (p == null) return;
        try {
            int ef = p.getInt(136), cf = p.getInt(140), ch = p.getInt(144);
            if (ef >= 1 && ef <= 240) {
                boolean wasActive = contentActive();
                helperEffFps = ef;
                helperContentFpsX10 = Math.max(0, Math.min(2400, cf));
                helperChangePermille = Math.max(0, Math.min(1000, ch));
                try { helperWinCapture = p.getInt(148) != 0; } catch (Throwable ignore) { }
                helperFbSeen = true;
                // 1.7.54: 活跃样本时间戳（contentActive 的 3s 滞回基准；首次样本给 3s 余量）
                long nowA = System.nanoTime();
                if (helperContentFpsX10 >= 80 || helperEffFps >= 16) lastContentActiveNs = nowA;
                else if (lastContentActiveNs == 0) lastContentActiveNs = nowA;
                boolean nowActive = contentActive();
                if (nowActive != wasActive) {
                    log.accept("[zero] content active -> " + nowActive + " contentFps=" + (helperContentFpsX10 / 10.0)
                        + " effFps=" + helperEffFps + " chg=" + helperChangePermille);
                }
            }
        } catch (Throwable ignore) { }
    }

    /** 1.7.6: static-screen bitrate floor for the current encoded size (1080p 4M / 720p 2.5M / 1440p~7.1M / 4K~12.8M). */
    private long staticFloorBps() {
        int w = regW > 0 ? regW : cfgW, h = regH > 0 ? regH : cfgH;
        if (w <= 0) w = cfgW > 0 ? cfgW : 1920;
        if (h <= 0) h = cfgH > 0 ? cfgH : 1080;
        double pxRatio = Math.max(0.35, Math.min(3.2, (w * (double) h) / (1920.0 * 1080.0)));
        long floorRes = h >= 720 ? 2_500_000L : 1_500_000L;
        long stat = Math.round(Math.max(floorRes, 4_000_000.0 * pxRatio));
        return Math.min(25_000_000L, Math.max(1_500_000L, stat));
    }

    /**
     * 1.7.9 fixed-tier bitrate schedule (no content-fps / chg weighting — the target no longer moves every 100 ms):
     *   active  -> tier target: 1080p 60fps 8M, 120fps 15M, 144fps 18M, 30fps 5M, scaled by pixel ratio (clamped by the
     *              host cap in recomputeBitrate; 1440p/4K scale up, 720p down but never below the static floor);
     *   static  -> static floor (1080p 4M, 720p 2.5M, 1440p ~7.1M, 4K ~12.8M).
     * Game mode still forces >= 10M in recomputeBitrate.
     */
    private long desiredContentBitrate() {
        if (!contentActive()) return staticFloorBps();
        return fixedTierTargetBps();
    }

    /** 1.7.9 fixed tier target for the current encoded size + tier cap fps. */
    private long fixedTierTargetBps() {
        int w = regW > 0 ? regW : cfgW, h = regH > 0 ? regH : cfgH;
        if (w <= 0) w = cfgW > 0 ? cfgW : 1920;
        if (h <= 0) h = cfgH > 0 ? cfgH : 1080;
        double pxRatio = Math.max(0.5, Math.min(3.2, (w * (double) h) / (1920.0 * 1080.0)));
        int cap = cfgFps > 0 ? cfgFps : 60;
        double base;
        // 1.7.53: 用户反馈 60fps 拖影卡顿——档位提码率：144fps 18→24M、120fps 15→20M、60fps 8→12M、30fps 5→6M
        if (cap >= 140) base = 24_000_000.0;
        else if (cap >= 100) base = 20_000_000.0;
        else if (cap >= 50) base = 12_000_000.0;
        else base = 6_000_000.0;
        long t = Math.round(base * pxRatio);
        t = Math.max(staticFloorBps(), t);
        return Math.min(30_000_000L, t);   // 1.7.53: cap 25M -> 30M（120/144 档 24M 不被削）
    }

    /** WebRTC connection-level min floor: only raised while content is active (static keeps ~1M, never 8M/12M). */
    int webrtcMinBps() {
        if (gameMode) {
            // 1.6.4: game mode keeps WebRTC min >= 10M (0.8×target, capped 25M) regardless of content activity.
            long t = currentTargetBps();
            long m = Math.max(GAME_MIN_BITRATE, Math.round(t * 0.8));
            return (int) Math.min(25_000_000L, m);
        }
        if (!contentActive()) return 1_000_000;
        long t = currentTargetBps();
        return (int) Math.max(2_000_000L, Math.min(25_000_000L, Math.round(t * 0.8)));
    }
    /** Backward-compatible alias (HostEngine 1.6.1 called floorBps()). */
    int floorBps() { return webrtcMinBps(); }

    /** 1.6.1: current encoder target written to the helper (bps); 0 before the first computation. */
    int currentTargetBps() {
        synchronized (bitrateLock) { return (int) Math.max(0L, targetBitrate > 0 ? targetBitrate : wantBitrate); }
    }

    /**
     * Recomputes the encoder bitrate target from content feedback & host cap, with slew limits, and writes it to the
     * helper ring (offset 40) when it changed. Called on a 100 ms tick from readLoop and from setBitrate().
     */
    private void recomputeBitrate(String why) {
        long target; long desired; long cap; boolean first; boolean changed; long prevTarget;
        long nowNs = System.nanoTime();
        synchronized (bitrateLock) {
            cap = hostCapBps;
            desired = desiredContentBitrate();
            // 1.6.4 game mode: never below 10M — even when static (static normally drops to 1-2M).
            if (gameMode) desired = Math.max(desired, GAME_MIN_BITRATE);
            if (cap > 0) desired = Math.min(desired, cap);
            desired = Math.max(200_000L, Math.min(25_000_000L, desired));
            first = targetBitrate < 0;
            prevTarget = targetBitrate;
            if (first) { targetBitrate = desired; brLastAdjustNs = nowNs; }
            else {
                long dtMs = Math.max(0L, (nowNs - brLastAdjustNs) / 1_000_000L);
                // 1.6.3: rise is immediate (content/switch should get the full target in the first second);
                // only falling is smoothed (8 Mbps per second, static 6M→1.5M ≈ 0.6 s).
                long downStep = Math.max(1L, 8_000L * dtMs);
                long nt;
                if (desired > targetBitrate) nt = desired;
                else nt = Math.max(desired, targetBitrate - downStep);
                if (cap > 0) nt = Math.min(nt, cap);
                nt = Math.max(200_000L, Math.min(25_000_000L, nt));
                if (nt != targetBitrate) { targetBitrate = nt; brLastAdjustNs = nowNs; }
            }
            target = targetBitrate;
            changed = first || target != prevTarget;
        }
        int b = clampBitrate((int) target);
        int prev = wantBitrate;
        wantBitrate = b;
        Pointer p = viewPtr;
        if (p != null) { try { p.setInt(40, b); } catch (Throwable ignore) { } }
        boolean logThis = first || brLastLogTarget < 0 || Math.abs((long) b - brLastLogTarget) * 100L / Math.max(1L, brLastLogTarget) >= 6;
        if (logThis) brLastLogTarget = b;
        if (changed && logThis) {
            log.accept("[zero] bitrate target=" + String.format(Locale.ROOT, "%.1f", b / 1_000_000.0) + "M (" + b + ") effFps=" + effectiveFps()
                + " contentFps=" + (helperFbSeen ? (helperContentFpsX10 / 10.0) : -1) + " chg=" + helperChangePermille
                + " active=" + contentActive() + " game=" + gameMode + " cap=" + (cap / 1_000_000.0) + "M why=" + why
                + (contentActive()
                    ? " floor=" + String.format(Locale.ROOT, "%.1f", staticFloorBps() / 1_000_000.0) + "M"
                    : " 静止下限=" + String.format(Locale.ROOT, "%.1f", staticFloorBps() / 1_000_000.0) + "M")
                + (first ? " [init]" : ""));
        }
    }

    /**
     * Inputs: HostEngine.applyEffectiveQuality / attach pass the host effective-bitrate cap (1.2M / 10M / 16M / 30M);
     * the WebRTC observer passes allocated bps (recorded for diagnostics only — 1.6.2 target no longer follows GCC).
     */
    void setBitrate(int bps) {
        if (bps <= 0) return;
        boolean isCap = (bps == 1_200_000 || bps == 10_000_000 || bps == 20_000_000 || bps == 16_000_000 || bps == 30_000_000);   // 1.7.53: host 60fps cap 改 20M
        synchronized (bitrateLock) {
            if (isCap) hostCapBps = bps;
            else { allocatedBps = bps; if (bps >= 6_000_000L) capableRoute = true; }
        }
        recomputeBitrate(isCap ? "cap=" + (bps / 1_000_000) + "M" : "alloc");
    }

    // Automatic bitrate-starved degrade: when the WebRTC allocated bitrate stays below what the tier needs (e.g.
    // 1080p60 needs >= 6 Mbps), keep 60 fps of mosaic at 3-4 Mbps or halve the frame rate (each frame gets twice the
    // bits). This only lowers fps via setGeometry (resolution unchanged); it never raises the fps above the host
    // request. Thresholds are 2.4x the quality floor (1080p60: 6 Mbps, 1080p120: 7.2 Mbps, 720p60: 3.6 Mbps); degrade
    // after 6 s below, restore after 10 s above 1.25x. Logs "[zero] auto-degrade ..." / "[zero] auto-restore ...".
    // 1.6.1: default OFF. 1.5.22–1.6.0 flipped 60<->30 fps when the WebRTC allocated bitrate hovered around the tier
    // need (60→30 after 8 s, then 30→60 after 12 s above 1.25×) — users saw this as "fps 抖动非常严重" while watching
    // video. Bandwidth pressure now only lowers the bitrate target; the user's selected fps/resolution stay put.
    // (-Dxk.zero.autodegrade=1 re-enables the old bandwidth-driven fps degrade for experiments.)
    private static final boolean AUTO_DEGRADE = "1".equals(System.getProperty("xk.zero.autodegrade", "0").trim());
    private volatile long lowBwSinceNs = 0, highBwSinceNs = 0;
    private volatile int degSavedFps = 0;

    private void autoDegradeByBandwidth(long allocBps) {
        // what the tier needs for a clear picture: 1080p60 >= 6M, 1080p120 >= 10M, 720p60 >= 4M
        long need = cfgH >= 1080 ? (cfgFps >= 90 ? 10_000_000L : 6_000_000L) : (cfgH >= 720 ? (cfgFps >= 90 ? 6_000_000L : 4_000_000L) : 3_000_000L);
        long now = System.nanoTime();
        if (degSavedFps == 0) {
            if (allocBps < need) {
                highBwSinceNs = 0;
                if (lowBwSinceNs == 0) lowBwSinceNs = now;
                else if (now - lowBwSinceNs >= 8_000_000_000L && cfgFps > 40) {
                    int nf = cfgFps >= 100 ? cfgFps / 2 : Math.max(30, cfgFps / 2);
                    degSavedFps = cfgFps;
                    log.accept("[zero] auto-degrade fps " + cfgFps + " -> " + nf + " (allocated " + allocBps + " < need " + need + ", " + cfgW + "x" + cfgH + ")");
                    lowBwSinceNs = 0; highBwSinceNs = 0;
                    setGeometry(cfgW, cfgH, nf);
                }
            } else {
                lowBwSinceNs = 0;
            }
        } else {
            if (allocBps >= need * 5 / 4) {
                lowBwSinceNs = 0;
                if (highBwSinceNs == 0) highBwSinceNs = now;
                else if (now - highBwSinceNs >= 12_000_000_000L) {
                    int rf = degSavedFps; degSavedFps = 0;
                    log.accept("[zero] auto-restore fps " + cfgFps + " -> " + rf + " (allocated " + allocBps + " >= " + (need * 5 / 4) + ")");
                    lowBwSinceNs = 0; highBwSinceNs = 0;
                    setGeometry(cfgW, cfgH, rf);
                }
            } else {
                highBwSinceNs = 0;
            }
        }
    }
    /** Width currently requested from the helper (after the last setGeometry). */
    int requestedWidth() { return cfgW; }
    int requestedHeight() { return cfgH; }
    int requestedFps() { return cfgFps; }

    /**
     * Runtime geometry change: width/height/fps are written to the ring control block and the helper re-creates its
     * VideoProcessor output + hardware MFT on the same device (no process restart). Safe to call before the ring is
     * mapped: the request is pushed once the header is available.
     */
    void setGeometry(int w, int h, int fps) { setGeometryInternal(w, h, fps); }

    private void setGeometryInternal(int w, int h, int fps) {
        int nw = Math.max(2, Math.min(3840, w & ~1));
        int nh = Math.max(2, Math.min(2160, h & ~1));
        int nf = Math.max(1, Math.min(240, fps));
        if (nw == cfgW && nh == cfgH && nf == cfgFps) return;
        degSavedFps = 0; lowBwSinceNs = 0; highBwSinceNs = 0;   // host request wins: reset auto-degrade state
        cfgW = nw; cfgH = nh; cfgFps = nf;
        pushGeometryToRing();
        recomputeBitrate("geom");
    }

    private void pushGeometryToRing() {
        Pointer p = viewPtr;
        if (p == null) {
            log.accept("[zero] geometry pending " + cfgW + "x" + cfgH + "@" + cfgFps + " (ring not mapped yet)");
            return;
        }
        int gen = geomGen.incrementAndGet();
        try {
            p.setInt(88, cfgW);
            p.setInt(92, cfgH);
            p.setInt(96, cfgFps);
            p.setInt(100, gen); // generation written last: the helper picks up w/h/fps before seeing a new gen
            log.accept("[zero] geometry requested " + cfgW + "x" + cfgH + "@" + cfgFps + " gen=" + gen);
        } catch (Throwable ignore) { }
    }

    // ---- source region (partial-area encoding: encode/stream only a rectangle of the captured frame) -------------
    private volatile int regX = 0, regY = 0, regW = 0, regH = 0;   // regW/regH == 0 => full frame
    private final AtomicInteger regionGen = new AtomicInteger();

    /**
     * Encode only the source rectangle (x, y, w, h) of the captured frame (pixels inside the captured monitor frame);
     * the encoded / streamed size becomes exactly w x h (1:1 crop, no scaling) and the injector's RTP width/height
     * follow the AU (slot header w/h written by the helper). Full frame = setRegion(0, 0, 0, 0) or the whole screen.
     * Control block: x@112, y@116, w@120, h@124, gen@128 -> helper ack@132.
     * Returns true when the request was written to the ring (false = ring not mapped yet; it is pushed on ring-ready).
     * Interaction with {@link #setGeometry(int,int,int)}: fps always comes from geometry; a sub-region survives a
     * geometry change only while it still fits the requested w x h, otherwise the helper falls back to full frame.
     */
    boolean setRegion(int x, int y, int w, int h) {
        int nx = Math.max(0, x & ~1), ny = Math.max(0, y & ~1);
        int nw = w <= 0 ? 0 : (w & ~1), nh = h <= 0 ? 0 : (h & ~1);
        if (nw < 2 || nh < 2) { nw = 0; nh = 0; nx = 0; ny = 0; }
        if (nx == regX && ny == regY && nw == regW && nh == regH) return viewPtr != null;
        regX = nx; regY = ny; regW = nw; regH = nh;
        return pushRegionToRing();
    }

    private boolean pushRegionToRing() {
        Pointer p = viewPtr;
        if (p == null) {
            log.accept("[zero] region pending " + regionText() + " (ring not mapped yet)");
            return false;
        }
        int gen = regionGen.incrementAndGet();
        try {
            p.setInt(112, regX);
            p.setInt(116, regY);
            p.setInt(120, regW);
            p.setInt(124, regH);
            p.setInt(128, gen); // generation written last: the helper reads x/y/w/h before seeing the new gen
            log.accept("[zero] region requested " + regionText() + " gen=" + gen);
            return true;
        } catch (Throwable t) { return false; }
    }

    /** "full" or "x,y,w x h" (for logs). */
    String regionText() { return regW > 0 ? regX + "," + regY + "," + regW + "x" + regH : "full"; }
    int regionX() { return regX; }
    int regionY() { return regY; }
    int regionW() { return regW; }
    int regionH() { return regH; }
    boolean isAlive() {
        return running && !closed && proc.isAlive();
    }

    String summary() {
        long fr = framesInjected.get();
        long ms = Math.max(1, (System.nanoTime() - startNs) / 1_000_000L);
        // "frames=" is what SelfTest parses; "injectErr=" is checked in zero mode.
        return String.format(Locale.ROOT, "zero[frames=%d injected=%d aus=%d key=%d bytes=%d %.1ffps %.0fkbps injectErr=%d maxInjectMs=%d keyReq=%d late=%d%s]",
            fr, fr, auSeen.get(), keyFrames.get(), bytesInjected.get(), fr * 1000.0 / ms,
            fr > 0 ? bytesInjected.get() * 8.0 / ms : 0, injectErrors.get(), maxInjectMs, keyRequests.get(), lateFrames.get(),
            failure.isEmpty() ? "" : " FAIL=" + failure);
    }

    /** Periodic "TX" line (same shape as FfmpegInjector's [injector] TX fps=... line) + reader/ring/pacing counters. */
    private void logTxStats(long nowNs, long winStartNs, long winFrames, long winBytes, long winKeys) {
        double secs = Math.max(1e-3, (nowNs - winStartNs) / 1e9);
        long lateStat = lateFramesStat.getAndSet(0);
        log.accept(String.format(Locale.ROOT,
            "[injector] TX fps=%.1f kbps=%.0f mode=zero injected=%d aus=%d lost=%d preSync=%d key=%d bytes=%d injectErr=%d maxInjectMs=%d keyReq=%d late=%d maxBurst=%d jitMs=%.1f paceWaitMs=%.1f resync=%d",
            winFrames / secs, winBytes * 8.0 / secs / 1000.0, framesInjected.get(), auSeen.get(), auLost.get(), auPreSync.get(),
            winKeys, bytesInjected.get(), injectErrors.get(), maxInjectMsStat, keyRequests.get(),
            lateStat, winMaxBurst, winJitterMaxNs / 1e6, winPaceWaitMaxNs / 1e6, schedResyncs.get()));
        maxInjectMsStat = 0; winMaxBurst = 0; winJitterMaxNs = 0; winPaceWaitMaxNs = 0;
    }

    private void logHelper() {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("AU ") || line.startsWith("FRAME ") || line.startsWith("ADAPTER idx") || line.startsWith("MFT[")) continue;
                log.accept("[zero-helper] " + line); // includes STATS (helper fps / ProcessInput / ProcessOutput ms) and CTRL
            }
        } catch (Throwable ignore) { }
        if (running) log.accept("[zero] helper output closed (exit=" + (proc.isAlive() ? "alive" : String.valueOf(proc.exitValue())) + ")");
    }

    private void readLoop() {
        long t0 = System.nanoTime();
        while (running && mapHandle == null) {
            // writable: the reader also writes the control block (bitrate @40, forceIDR @44)
            mapHandle = K32Shm2.INSTANCE.OpenFileMappingW(FILE_MAP_RW, false, new WString(mapName));
            if (mapHandle != null) break;
            if (!proc.isAlive() || System.nanoTime() - t0 > 15_000_000_000L) {
                failure = "shared memory not found (helper alive=" + proc.isAlive() + ")";
                log.accept("[zero] " + failure);
                running = false;
                return;
            }
            LockSupport.parkNanos(20_000_000L);
        }
        if (!running) return;
        viewPtr = K32Shm2.INSTANCE.MapViewOfFile(mapHandle, FILE_MAP_RW, 0, 0, 0);
        if (viewPtr == null) {
            failure = "MapViewOfFile failed";
            log.accept("[zero] " + failure);
            running = false;
            return;
        }
        long tw = System.nanoTime();
        while (running && viewPtr.getInt(0) != MAGIC) {
            if (!proc.isAlive() || System.nanoTime() - tw > 12_000_000_000L) {
                failure = "ring magic timeout";
                log.accept("[zero] " + failure);
                running = false;
                return;
            }
            LockSupport.parkNanos(2_000_000L);
        }
        if (!running) return;
        slots = viewPtr.getInt(20);
        payloadCap = viewPtr.getInt(76);
        int rw = viewPtr.getInt(8), rh = viewPtr.getInt(12), rfps = viewPtr.getInt(16);
        log.accept("[zero] ring ready " + rw + "x" + rh + "@" + rfps + " slots=" + slots + " slotPayload=" + payloadCap
            + " helperPid=" + viewPtr.getInt(80));
        if (payloadCap <= 0 || slots <= 0) { failure = "bad ring header"; log.accept("[zero] " + failure); running = false; return; }
        auBuf = new Memory(payloadCap);
        // push our desired bitrate into the control block once the header is valid
        try { viewPtr.setInt(40, wantBitrate); } catch (Throwable ignore) { }
        try { viewPtr.setInt(152, screenOffRequested ? 1 : 0); } catch (Throwable ignore) { }
        // the helper may have been pre-started at another geometry: push the geometry requested by the host
        if (rw != cfgW || rh != cfgH || rfps != cfgFps) {
            log.accept("[zero] prestarted helper is " + rw + "x" + rh + "@" + rfps + " -> requesting " + cfgW + "x" + cfgH + "@" + cfgFps);
            pushGeometryToRing();
        }
        // a region requested before the ring was mapped is pushed as soon as the header is valid
        if (regW > 0) pushRegionToRing();
        // a keyframe was requested before the ring existed (attachInjector): apply it now so injection starts on an IDR
        if (pendingKeyReq || (injector != null && !synced)) {
            try { viewPtr.setInt(44, pendingKeyReq ? pendingKeyReqVal : 1); pendingKeyReq = false; pendingKeyReqVal = 1; } catch (Throwable ignore) { }
        }

        try { pollHelperFeedback(); recomputeBitrate("init"); } catch (Throwable ignore) { }
        long lastSeq = viewPtr.getLong(24);   // latest published seq at start; older AUs are ignored
        long lastStat = System.nanoTime();
        long winStart = lastStat, winFrames = 0, winBytes = 0, winKeys = 0;
        long basePtsMs = -1, lastInjPtsMs = -1, lastRtpTs = -1, lastInjectNs = 0;
        long paceBaseNs = 0;   // wall-clock ns that corresponds to basePtsMs
        int curBurst = 0;
        while (running) {
            long pollNs = System.nanoTime();
            if (pollNs - lastFeedbackPollNs >= 100_000_000L) {
                lastFeedbackPollNs = pollNs;
                pollHelperFeedback();
                recomputeBitrate("tick");
                if (pollNs - lastSchedLogNs >= 2_000_000_000L) {
                    lastSchedLogNs = pollNs;
                    log.accept("[zero] sched fps=" + effectiveFps() + " bitrate="
                        + String.format(Locale.ROOT, "%.1f", currentTargetBps() / 1_000_000.0)
                        + "M active=" + contentActive() + " tier=" + capFps() + " staticFloor="
                        + String.format(Locale.ROOT, "%.1f", staticFloorBps() / 1_000_000.0) + "M");
                }
            }
            if (!proc.isAlive()) {
                if (failure.isEmpty()) failure = "helper exited";
                break;
            }
            long latest = viewPtr.getLong(24);
            if (latest <= lastSeq) {
                LockSupport.parkNanos(700_000L);
                long nowNs = System.nanoTime();
                if (nowNs - lastStat >= 5_000_000_000L) {
                    logTxStats(nowNs, winStart, winFrames, winBytes, winKeys);
                    lastStat = nowNs; winStart = nowNs; winFrames = 0; winBytes = 0; winKeys = 0;
                }
                continue;
            }
            // Sequential consumption (slot = (seq-1) % slotCount) so the pts-based pacing below does not skip frames
            // that are already in the ring. If the reader fell further behind than the ring depth, jump to latest.
            long nextSeq = lastSeq + 1;
            if (latest - nextSeq >= slots) {
                auLost.addAndGet(latest - lastSeq);
                lastSeq = latest;
                continue;
            }
            int slot = (int) ((nextSeq - 1) % slots);
            if (slot < 0 || slot >= slots) { lastSeq = nextSeq; auLost.incrementAndGet(); continue; }
            long off = RING_HEADER + (long) slot * (SLOT_HEADER + payloadCap);
            long sseq = viewPtr.getLong(off + 24);
            if (sseq != nextSeq) { // overwritten / torn while reading: skip to latest
                auLost.addAndGet(Math.max(1, latest - lastSeq));
                lastSeq = latest;
                continue;
            }
            int len = viewPtr.getInt(off);
            int flags = viewPtr.getInt(off + 4);
            if (len <= 0 || len > payloadCap) { auLost.incrementAndGet(); lastSeq = nextSeq; continue; }
            int aw = viewPtr.getInt(off + 8), ah = viewPtr.getInt(off + 12);
            long ptsMs = viewPtr.getLong(off + 16); // helper capture time (ms since the helper's first frame, wall clock)
            // zero-copy: the AU bytes are read straight from the mapped ring (a direct ByteBuffer over the mapped
            // memory); injectFrame copies them into the native WebRTC frame synchronously. 12 slots x 4 MB give the
            // helper >100 ms before it could reuse this slot, so no torn read in practice (verified below).
            java.nio.ByteBuffer auBb = viewPtr.getByteBuffer(off + SLOT_HEADER, len);
            auBb.position(0);   // 1.7.17 (B13): submitAu now reads from position()
            lastSeq = nextSeq;
            auSeen.incrementAndGet();
            // 1.7.40: secure 期间保持 WGC 源存活但暂停注入（不重复旧帧、不与 helper 主源抢通道）；恢复时 gateNew 等首个 KEY
            if (paused) { continue; }
            boolean key = (flags & 1) != 0;
            RTCEncodedVideoFrameInjector inj = injector;
            if (inj == null) { auPreSync.incrementAndGet(); continue; } // not attached yet: wait (attach forces a fresh IDR)
            if (!synced) {
                if (!key) { auPreSync.incrementAndGet(); continue; } // drop inter frames until the first IDR after attach
                synced = true;
                basePtsMs = ptsMs;
                paceBaseNs = System.nanoTime() + PACE_DELAY_NS;   // wait for the AU at capture+30 ms: steady cadence, small jitter
                lastInjPtsMs = -1; lastRtpTs = -1; lastInjectNs = 0; curBurst = 0;
                log.accept("[zero] inject sync: basePtsMs=" + basePtsMs + " size=" + aw + "x" + ah + " rtpBase=0");
            }
            // ---- pts-based pacing: inject at the capture-time position; a late frame is injected immediately and the
            // schedule is rebased (no batch accumulation), never by fixed fps steps ----
            long targetNs = paceBaseNs + (ptsMs - basePtsMs) * 1_000_000L;
            long nowNs = System.nanoTime();
            if (targetNs - nowNs > PACE_FAR_NS) {
                // Discontinuity (helper stall/recovery, pts jump, skip catch-up): never park for the far future - that
                // would leave the reader "on time" for a 30s-old frame while the ring overflows (the 1.5.15 "lost
                // avalanche + 3 fps after the helper recovered" state). Rebase the schedule to now and inject.
                long rc = schedResyncs.incrementAndGet();
                paceBaseNs = nowNs + PACE_DELAY_NS - (ptsMs - basePtsMs) * 1_000_000L;
                targetNs = nowNs + PACE_DELAY_NS;
                if (rc <= 5 || rc % 50 == 0) log.accept("[zero] pace resync #" + rc + " (target was " + ((targetNs - nowNs) / 1_000_000L) + "ms ahead): ptsMs=" + ptsMs + " basePtsMs=" + basePtsMs);
            }
            if (nowNs < targetNs) {
                long waitNs = targetNs - nowNs;
                if (waitNs > winPaceWaitMaxNs) winPaceWaitMaxNs = waitNs;
                long guard = nowNs + 2_000_000_000L;
                // park in chunks leaving a 2 ms margin, then spin the last 2 ms: parkNanos has ms granularity on Windows,
                // which alone put 1-2 ms noise on every interval; the spin gets injection timing to ~50 us.
                while (running) {
                    long rem = targetNs - System.nanoTime();
                    if (rem <= 2_000_000L || System.nanoTime() > guard) break;
                    LockSupport.parkNanos(Math.min(rem - 2_000_000L, 50_000_000L));
                }
                while (running && System.nanoTime() < targetNs) Thread.onSpinWait();
                nowNs = System.nanoTime();
            }
            long lateNs = nowNs - targetNs;
            if (lateNs > LATE_REBASE_NS) { // helper stall / GC / overload: resync the schedule to now (+delay) (no catch-up burst)
                lateFrames.incrementAndGet();
                lateFramesStat.incrementAndGet();
                paceBaseNs = nowNs + PACE_DELAY_NS - (ptsMs - basePtsMs) * 1_000_000L;
            }
            // ---- RTP timestamp from the helper capture pts (90 kHz): matches the real frame cadence, also when the
            // helper runs below the target fps or the fps changes at runtime. Never goes backwards. ----
            long rtpTs = ((ptsMs - basePtsMs) * 90L) & 0xFFFFFFFFL;
            if (lastRtpTs >= 0 && rtpTs <= lastRtpTs) rtpTs = (lastRtpTs + 90L) & 0xFFFFFFFFL;
            lastRtpTs = rtpTs;
            // injectFrame wants an absolute capture time: pts is relative to the helper start, so align it to the
            // wall clock using how late this frame is right now (capture happened lateNs before now).
            long captureMs = System.currentTimeMillis() - Math.max(0L, lateNs / 1_000_000L);
            // interval / burst accounting (max consecutive injects within 2 ms, and |actual interval - pts interval|)
            if (lastInjectNs != 0) {
                if (nowNs - lastInjectNs < 2_000_000L) curBurst++; else curBurst = 1;
                if (curBurst > winMaxBurst) winMaxBurst = curBurst;
                long expectNs = lastInjPtsMs >= 0 ? (ptsMs - lastInjPtsMs) * 1_000_000L : 0;
                long jitNs = Math.abs((nowNs - lastInjectNs) - expectNs);
                if (jitNs > winJitterMaxNs) winJitterMaxNs = jitNs;
            } else curBurst = 1;
            lastInjectNs = nowNs; lastInjPtsMs = ptsMs;
            auIndex++;
            try {
                long i0 = System.nanoTime();
                    if (gateNew && !gateOpened) {
                        if (!key) { /* 1.7.34 gate: drop non-IDR while waiting for the new source's first valid IDR */ }
                        else {
                            gateOpened = true;
                            java.util.function.LongConsumer cb = onFirstFrame;
                            if (cb != null) { try { cb.accept(System.nanoTime()); } catch (Throwable ignore) { } }
                inj.injectFrame(auBb, rtpTs, key, aw > 0 ? aw : width, ah > 0 ? ah : height, captureMs);
                        }
                    } else {
                inj.injectFrame(auBb, rtpTs, key, aw > 0 ? aw : width, ah > 0 ? ah : height, captureMs);
                    }
                if (viewPtr.getLong(off + 24) != nextSeq) auLost.incrementAndGet(); // ring wrapped during the inject call
                long ims = (System.nanoTime() - i0) / 1_000_000L;
                if (ims > maxInjectMs) maxInjectMs = ims;
                if (ims > maxInjectMsStat) maxInjectMsStat = ims;
            } catch (Throwable t) {
                injectErrors.incrementAndGet();
                failure = "injectFrame 失败: " + t;
                log.accept("[zero] " + failure);
                running = false;
                break;
            }
            if (framesInjected.get() == 0) {
                log.accept("[zero] first AU injected len=" + len + " key=" + key + " " + aw + "x" + ah + " ptsMs=" + ptsMs
                    + " rtpTs=" + rtpTs + " captureMs=" + captureMs
                    + " at +" + ((System.nanoTime() - startNs) / 1_000_000L) + "ms after helper start");
            }
            framesInjected.incrementAndGet();
            if (key) keyFrames.incrementAndGet();
            bytesInjected.addAndGet(len);
            winFrames++; winBytes += len; if (key) winKeys++;
            long nowNs2 = System.nanoTime();
            if (nowNs2 - lastStat >= 5_000_000_000L) {
                logTxStats(nowNs2, winStart, winFrames, winBytes, winKeys);
                lastStat = nowNs2; winStart = nowNs2; winFrames = 0; winBytes = 0; winKeys = 0;
            }
        }
        log.accept("[zero] reader stopped: " + summary());
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        running = false;
        try { if (proc.isAlive()) { proc.destroy(); if (!proc.waitFor(800, TimeUnit.MILLISECONDS)) proc.destroyForcibly(); } } catch (Throwable ignore) { }
        try { if (readerThread != null) readerThread.join(400); } catch (Throwable ignore) { }
        Pointer v = viewPtr; viewPtr = null;
        if (v != null) { try { K32Shm2.INSTANCE.UnmapViewOfFile(v); } catch (Throwable ignore) { } }
        Pointer h = mapHandle; mapHandle = null;
        if (h != null) { try { K32Shm2.INSTANCE.CloseHandle(h); } catch (Throwable ignore) { } }
        log.accept("[zero] closed " + summary());
    }

    // ------------------------------------------------------------------ helper extraction (same scheme as DxgiScreenCapturer)

    private static final Object EXTRACT_LOCK = new Object();

    static File ensureHelper() {
        String override = System.getProperty("xk.zero.helper");
        if (override != null && !override.trim().isEmpty()) {
            File f = new File(override);
            if (f.isFile()) return f;
        }
        String exeName = "wgc_mft_capture.exe";
        String resName = "/dxgi/" + exeName;
        File dir = new File(System.getProperty("java.io.tmpdir", "."), "xkremote-dxgi");
        File target = new File(dir, exeName);
        synchronized (EXTRACT_LOCK) {
            try {
                if (!dir.exists()) dir.mkdirs();
                try (InputStream in = ZeroMftSource.class.getResourceAsStream(resName)) {
                    if (in == null) {
                        if (target.isFile() && target.length() > 4096) return target;
                        throw new IllegalStateException("jar 内缺少 " + resName);
                    }
                    byte[] data = in.readAllBytes();
                    if (target.isFile() && target.length() == data.length) {
                        try {
                            if (Arrays.equals(data, java.nio.file.Files.readAllBytes(target.toPath()))) return target;
                        } catch (Exception ignore) { }
                    }
                    try {
                        try (FileOutputStream fos = new FileOutputStream(target)) { fos.write(data); }
                        return target;
                    } catch (Exception locked) {
                        File alt = new File(dir, exeName.replace(".exe", "") + "_" + System.nanoTime() + ".exe");
                        try (FileOutputStream fos = new FileOutputStream(alt)) { fos.write(data); }
                        return alt;
                    }
                }
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("释放 " + exeName + " 失败: " + e.getMessage(), e);
            }
        }
    }
}