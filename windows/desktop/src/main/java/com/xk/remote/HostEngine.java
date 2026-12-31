package com.xk.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.sun.jna.Callback;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.IntByReference;

import dev.onvoid.webrtc.client.CustomAudio;
import dev.onvoid.webrtc.client.CustomVideo;
import dev.onvoid.webrtc.client.DataChannel;
import dev.onvoid.webrtc.client.Encoding;
import dev.onvoid.webrtc.client.LocalVideo;
import dev.onvoid.webrtc.client.Gathering;
import dev.onvoid.webrtc.client.Message;
import dev.onvoid.webrtc.client.Negotiation;
import dev.onvoid.webrtc.client.Negotiator;
import dev.onvoid.webrtc.client.Peer;
import dev.onvoid.webrtc.client.PeerOptions;
import dev.onvoid.webrtc.client.PeerState;
import dev.onvoid.webrtc.client.ScreenOptions;
import dev.onvoid.webrtc.client.Sender;
import dev.onvoid.webrtc.client.SignalMessage;
import dev.onvoid.webrtc.client.VideoStats;
import dev.onvoid.webrtc.RTCEncodedVideoFrameInjector;
import dev.onvoid.webrtc.RTCEncodedVideoFrameInjectorObserver;
import dev.onvoid.webrtc.RTCRtpSender;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.media.video.VideoContentHint;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.desktop.DesktopSource;

import java.awt.Rectangle;
import java.awt.Robot;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Controlled side ("被控端"): WebRTC video track (H.264/VP8, 30fps, hardware codecs preferred)
 * + reliable data channel for input JSON. Pairing stays on the signaling server relay.
 */
public class HostEngine {
    public interface Listener {
        void onStatus(String text);
        void onControlState(boolean controlled, String peerId, String detail);
        void onLog(String line);
        /**
         * Independent file-only connection (device-list 「文件」 entry, connect {fileOnly:true}) state. It is NOT a
         * control session: no video/audio/capture/input, the host UI shows "正在与 &lt;peer&gt; 传输文件" instead of
         * "正在被控制". Default keeps older listeners source/binary compatible.
         */
        default void onFileState(boolean active, String peerId, String detail) { }
    }

    private static class Fail { int count; long until; long resetAt; }

    // ---- native cursor position/visibility (cursor is sent separately from the video) ----
    public static class CursorPoint extends Structure {
        public int x;
        public int y;
        @Override protected java.util.List<String> getFieldOrder() { return java.util.Arrays.asList("x", "y"); }
    }

    public static class CursorInfo extends Structure {
        public int cbSize;
        public int flags;
        public Pointer hCursor;
        public CursorPoint ptScreenPos;
        @Override protected java.util.List<String> getFieldOrder() {
            return java.util.Arrays.asList("cbSize", "flags", "hCursor", "ptScreenPos");
        }
    }

    private interface User32Cursor extends Library {
        User32Cursor INSTANCE = Native.load("user32", User32Cursor.class);
        boolean GetCursorInfo(CursorInfo pci);
        int GetSystemMetrics(int nIndex);
    }

    private static final User32Cursor CURSOR32;
    static {
        User32Cursor u = null;
        try { u = User32Cursor.INSTANCE; } catch (Throwable ignore) { }
        CURSOR32 = u;
    }

    // ---- 1.6.4 game mode: foreground window / fullscreen detection ----
    public static class WinRect extends Structure {
        public int left, top, right, bottom;
        @Override protected java.util.List<String> getFieldOrder() { return java.util.Arrays.asList("left", "top", "right", "bottom"); }
    }
    private interface User32Game extends Library {
        Pointer GetForegroundWindow();
        int GetWindowThreadProcessId(Pointer hwnd, IntByReference pid);
        boolean GetWindowRect(Pointer hwnd, WinRect rect);
        int GetSystemMetrics(int nIndex);
    }
    private interface Shell32Game extends Library {
        int SHQueryUserNotificationState(IntByReference state);
    }
    private interface Kernel32Game extends Library {
        Pointer OpenProcess(int access, boolean inherit, int pid);
        boolean QueryFullProcessImageNameW(Pointer process, int flags, Pointer buffer, IntByReference size);
        boolean CloseHandle(Pointer h);
    }
    private static volatile User32Game U32GAME;
    private static volatile Shell32Game S32GAME;
    private static volatile Kernel32Game K32GAME;
    private static volatile boolean gameNativeLoaded = false;

    private static synchronized void loadGameNative() {
        if (gameNativeLoaded) return;
        gameNativeLoaded = true;
        try { U32GAME = Native.load("user32", User32Game.class); } catch (Throwable ignore) { }
        try { S32GAME = Native.load("shell32", Shell32Game.class); } catch (Throwable ignore) { }
        try { K32GAME = Native.load("kernel32", Kernel32Game.class); } catch (Throwable ignore) { }
    }

    private static final String[] GAME_EXCLUDED = {
        "explorer.exe", "shellhost.exe", "sihost.exe", "shellexperiencehost.exe", "startmenuexperiencehost.exe",
        "searchhost.exe", "searchapp.exe", "lockapp.exe", "applicationframehost.exe", "textinputhost.exe",
        "systemsettings.exe", "taskmgr.exe", "cmd.exe", "powershell.exe", "pwsh.exe", "windowsterminal.exe",
        "conhost.exe", "dwm.exe", "csrss.exe", "svchost.exe", "taskhostw.exe", "runtimebroker.exe", "registry.exe",
        "chrome.exe", "msedge.exe", "firefox.exe", "brave.exe", "opera.exe", "iexplore.exe", "vivaldi.exe",
        "360se.exe", "360chrome.exe", "qqbrowser.exe", "ucbrowser.exe",
        "winword.exe", "excel.exe", "powerpnt.exe", "outlook.exe", "onenote.exe", "wps.exe", "et.exe", "wpp.exe",
        "acrord32.exe", "acrobat.exe", "code.exe", "idea64.exe", "pycharm64.exe", "devenv.exe", "notepad.exe",
        "notepad++.exe", "sublime_text.exe", "wemeetapp.exe", "dingtalk.exe", "wechat.exe", "weixin.exe", "qq.exe",
        "tim.exe", "feishu.exe", "lark.exe", "teams.exe", "ms-teams.exe", "zoom.exe", "vlc.exe", "potplayermini64.exe",
        "mpv.exe", "wmplayer.exe", "cloudmusic.exe", "qqmusic.exe", "bilibili.exe", "java.exe", "javaw.exe",
        "妍宇远程.exe", "xkremote.exe", "yanyu.exe"
    };

    /**
     * Pure logic (ui-smoke): a foreground process image name is a game candidate when it is not the Windows shell,
     * our own app/runtime, a browser, an office app or other common desktop tools.
     */
    public static boolean isGameProcess(String exeName) {
        if (exeName == null) return false;
        String n = exeName.trim().toLowerCase(java.util.Locale.ROOT);
        int slash = Math.max(n.lastIndexOf('\\'), n.lastIndexOf('/'));
        if (slash >= 0) n = n.substring(slash + 1);
        if (n.isEmpty()) return false;
        for (String x : GAME_EXCLUDED) if (n.equals(x)) return false;
        return true;
    }

    /** Pure logic (ui-smoke): window rect covers the primary screen (2 px tolerance) -> fullscreen-like. */
    public static boolean isFullscreenRect(int left, int top, int right, int bottom, int screenW, int screenH) {
        if (screenW <= 0 || screenH <= 0) return false;
        if (right - left < screenW - 4 || bottom - top < screenH - 4) return false;
        return left <= 2 && top <= 2 && right >= screenW - 2 && bottom >= screenH - 2;
    }

    /**
     * Pure logic (ui-smoke): foreground window is a game window = process is a game candidate AND either its rect
     * covers the screen or Windows reports QUNS_RUNNING_D3D_FULL_SCREEN (3) via SHQueryUserNotificationState.
     */
    public static boolean isGameWindow(String exeName, int left, int top, int right, int bottom, int screenW, int screenH, int notificationState) {
        if (!isGameProcess(exeName)) return false;
        return isFullscreenRect(left, top, right, bottom, screenW, screenH) || notificationState == 3;
    }

    /** Adaptive (loss-driven) quality state. Never changes the user's requested tier, only the applied output. */
    static final class AutoState {
        boolean fpsLimited = false;
        boolean lowBitrate = false;
        int resStepsDown = 0;
        long goodSince = 0;
    }

    private static class Session {
        // 1.7.30: WGC stall detection during the secure desktop (zero-helper STATS in=/fps_in=)
        volatile long zeroIn = -1, zeroInChangeNs = 0;
        volatile long zeroStartNs = 0;          // 1.7.32: cooldown clock set at every zeroSource (re)start
        volatile long zeroSecureRestartNs = 0;  // 1.7.32: throttle for secure-enter restarts
        volatile boolean zeroContentInactive = false;
        String peerId;
        Peer peer;
        CustomVideo video;
        CustomAudio audioTrack;
        AudioKeeper audioKeeper;
        Sender sender;
        GdiScreenCapturer capturer;
        DxgiScreenCapturer dxgi; // active WGC or DXGI shared-memory capturer (backend field says which)
        volatile boolean dxgiDisabled = false;
        volatile boolean wgcDisabled = false;
        ScreenFrameRepeater repeater;
        LocalVideo source;
        String backend = "";
        volatile int cfgFps = 30, cfgW = 1920, cfgH = 1080; // effective output (shown in quality_state)
        volatile boolean screenOff = false;
        volatile int reqFps = 30, reqW = 1920, reqH = 1080; // raw user request
        volatile int baseFps = 30, baseW = 1920, baseH = 1080; // user request after mode clamp (ceiling)
        volatile int effFps = 0, effW = 0, effH = 0, effBitrate = 0;
        volatile boolean autoActive = false;
        volatile long lastAdaptiveEval = 0;
        volatile AutoState auto = new AutoState();
        volatile boolean remoteMode = false;
        volatile boolean lan = false;
        // ---- 1.5.24: selected-candidate route → zero encoder floor hint + actual quality reporting ----
        volatile boolean directRoute = false;      // host/srflx/prflx = direct (true); relay (TURN) = false
        volatile boolean directRouteKnown = false;
        volatile String lastQualitySent = "";
        // ---- 1.6.1: WebRTC connection-level bitrate floor (RTCPeerConnection.setBitrate) sync state ----
        volatile boolean webrtcBitrateSet = false;
        volatile String lastWebrtcBitrateKey = "";
        volatile boolean webrtcActive = false;
        volatile boolean webrtcGame = false;
        volatile boolean webrtcSecure = false;   // 1.7.44: WebRTC setBitrate 最近一次是否按 secure helper 配置下发
        volatile java.util.TimerTask cursorTask;
        volatile boolean cursorSentOnce = false;
        volatile int lastCursorX = Integer.MIN_VALUE, lastCursorY = Integer.MIN_VALUE;
        volatile int lastCursorSw = -1, lastCursorSh = -1;
        volatile boolean lastCursorVisible = true;
        DataChannel channel;
        /** File-transfer / shared-folder handler for this session (same "xk" DataChannel; closed with the session). */
        FileShareHost fileShare;
        volatile PeerState state = PeerState.NEW;
        volatile boolean connected = false;
        /** Independent file-only connection: only the "xk" DataChannel + FileShareHost (no tracks, no capture/input). */
        volatile boolean fileOnly = false;
        final AtomicBoolean closed = new AtomicBoolean(false);
        // ---- encoded H.264 injector path (xk.injector.test / xk.encoder.mode=injector) ----
        volatile boolean injectorMode = false;
        volatile boolean injectorAttaching = false;
        volatile boolean injectorAttached = false;
        volatile RTCEncodedVideoFrameInjector videoInjector;
        volatile FfmpegInjector injectorFeed;
        volatile ZeroMftSource zeroSource; // encoderMode=zero: WGC -> D3D11 VP -> MF hardware H.264 MFT -> AU ring
        // ---- 1.7.1 window rendering state (win_list / win_select / win_state) ----
        volatile long winHwnd = 0;
        volatile String winTitle = "";
        volatile int winX = 0, winY = 0, winW = 0, winH = 0;
        volatile boolean winActive = false, winMin = false;
        volatile String winMode = "full";
        volatile String lastWinListSig = "";
        volatile String lastWinStateSig = "";
    /** Partial-region encoding state (1.5.21): zero mode crops 1:1 to this rect; other modes stay full screen. */
    final RegionState region = new RegionState();
        final java.util.concurrent.atomic.AtomicInteger injectorKeyRequests = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicLong injectorGen = new java.util.concurrent.atomic.AtomicLong();
        volatile boolean injectorSourceStarting = false;
        volatile int injectorSrcW = 0, injectorSrcH = 0, injectorSrcFps = 0; // geometry of the current/pre-started source
    }

    /** Accepts "true" or "1" (Boolean.getBoolean only understands "true"). */
    static boolean flag(String name) {
        String v = System.getProperty(name);
        return v != null && (v.equalsIgnoreCase("true") || v.equals("1"));
    }

    /** Software test switch: ffmpeg lavfi testsrc2 -> libx264 -> injector (640x360@30, bounded duration). */
    static boolean injectorTestMode() { return flag("xk.injector.test"); }

    /** Zero-copy hardware encoder: encoderMode=zero (WGC -> VP NV12 -> MF hardware H.264 MFT -> shared-memory AU ring). */
    static boolean zeroMode() {
        return "zero".equalsIgnoreCase(System.getProperty("xk.encoder.mode", "auto"));
    }

    /** Explicit injector path: the test switch, encoderMode=injector (WGC I420 -> ffmpeg libx264 -> injector) or zero. */
    static boolean injectorModeRequested() {
        return injectorTestMode() || zeroMode() || "injector".equalsIgnoreCase(System.getProperty("xk.encoder.mode", "auto"));
    }

    private final Config cfg;
    private final SignalClient signal;
    private final Listener listener;
    private final InputInjector injector;
    // ---- 1.7.21 secure desktop bridge (Windows service YanYuRemoteSvc + Winlogon helper yy_secure_helper) ----
    private volatile SecureDesktopBridge secureBridge;
    private volatile boolean secureActive = false;
    private final java.util.concurrent.atomic.AtomicLong secureAuFrames = new java.util.concurrent.atomic.AtomicLong(),
        secureAuKeys = new java.util.concurrent.atomic.AtomicLong(), secureAuErrors = new java.util.concurrent.atomic.AtomicLong();
    private volatile long secureFirstAuLogNs = 0, secureLastAuLogNs = 0;
    private volatile long zeroWatchLastRestartNs = 0;
    private volatile long secureBasePtsMs = -1, secureLastRtp = -1, secureLastPtsMs = -1;
    private volatile boolean lastSecureHelperUp = false;
    // plan A: 安全桌面期间视频主源 = SecureHelper 的实时 AU（不启 WGC 抓安全桌面、不做旧帧占位）。
    private volatile boolean secureHelperPrimary = false;   // helper AU 是当前视频主源（secure 期间，及 zero 切回前的交接窗口）
    private volatile boolean secureHelperKeyReady = false;  // 进入 secure / 切源后已收到首个 helper KEY（此前丢 P 帧）
    private final Object secureAuSwitchLock = new Object();  // helper AU 注入 与 切回 zeroSource 互斥（避免双源同时注入）
    // 1.7.38: secure 桌面光标（helper 上报的 Winlogon 光标）；secure 期间 currentCursor() 优先用它（正常桌面不变）
    private volatile int secureCurX = 0, secureCurY = 0, secureCurSw = 0, secureCurSh = 0;
    private volatile boolean secureCurV = false, secureCurValid = false;
    private volatile long secureEnterNs = 0;   // 1.7.40: secure 进入时刻（首 helper AU 注入的耗时诊断）
    private volatile boolean secureResumePending = false;   // 解锁后等待被暂停的 zeroSource 恢复出首帧
    private volatile long secureResumeNs = 0;
    private volatile long secureFramesAtLastLog = 0;        // 1.7.41: secure AU 5s 日志的 fps 计算（上次日志时的帧计数）
    private volatile long secureAuBytes = 0;                // 1.7.43: secure AU 注入字节累计（kbps 计算）
    private volatile long secureBytesAtLastLog = 0;
    private volatile long secureInjMaxNs = 0;               // 1.7.43: WebRTC injectFrame 调用最长耗时
    private long secureStatsPrevNs = 0, secureStatsPrevFrames = 0, secureStatsPrevBytes = 0;   // 1.7.45: secure 遥测（每秒发手机）
    private volatile long secureKeysSps = 0, secureKeysNoSps = 0;   // 1.7.46: KEY 带/不带 SPS(7) 计数（验证 helper sps-once 生效）

    // 1.7.46: 扫 Annex-B 是否含指定 NAL 类型（host 侧校验 KEY 是否带 SPS=7）
    private static boolean auHasNal(byte[] d, int wantType) {
        int n = d == null ? 0 : d.length;
        int pos = 0;
        while (pos + 3 < n) {
            int sc = -1;
            for (int i = pos; i + 2 < n; i++) { if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) { sc = i; break; } }
            if (sc < 0) break;
            int ns = sc + 3;
            if (ns >= n) break;
            if ((d[ns] & 0x1F) == wantType) return true;
            pos = ns + 1;
        }
        return false;
    }

    /** 1.7.40: 新 zeroSource（恢复的或被重建的）首个 IDR 就绪：在锁内关闭 helper 主源标记再放行该 IDR，避免双源同时注入。 */
    private void switchBackToZeroSource(String why) {
        synchronized (secureAuSwitchLock) {
            if (secureHelperPrimary) {
                secureHelperPrimary = false;
                secureHelperKeyReady = false;
                secureResumePending = false;
                log("[secure] switch back to zeroSource (IDR ready) (" + why
                    + ") [SPS/geometry switch: secure helper -> zeroSource; receiver may reconfigure decoder and await this KEY]");
            }
        }
    }
    private volatile long lastSecureInputDropLogNs = 0, lastSecureNoInjectorLogNs = 0, lastSecureAuLogNs = 0;
    private final java.util.Timer watchdog = new java.util.Timer("host-watchdog", true);

    private volatile boolean enabled = true;
    private volatile Session session;
    /** Separate file-only session (device-list 「文件」 entry). May coexist with a normal control session. */
    private volatile Session fileSession;
    private volatile String controllingPeer;
    /** ui-smoke test seam: when set, signaling relays go here instead of the network SignalClient. */
    private volatile java.util.function.BiConsumer<String, JsonObject> relayForTest;
    private final Map<String, Fail> fails = new HashMap<>();
    private volatile long lastSourceFrames = -1;
    private volatile long lastSourceTime = 0;
    private volatile String lastInputStats = "";
    // 1.6.4 game mode: auto-detected (fullscreen foreground game, 45 s hold after losing focus) or cfg.gameModeForce
    private volatile boolean gameMode = false;
    private volatile long gameLastHitAt = 0;
    private volatile String gameProc = "";
    private volatile boolean gameFullscreen = false;
    static final long GAME_HOLD_MS = 45_000L;
    static final int GAME_MIN_BITRATE = 10_000_000;
    static final int GAME_CAP_BITRATE = 30_000_000;
    // 1.7.44: secure 期间 helper 主源的 WebRTC 码率 floor/target（与 SecureHelper bitrate=5M、960x540@30 对应）
    static final int SECURE_HELPER_BITRATE = 5_000_000;
    static final int SECURE_HELPER_MIN_BITRATE = 4_000_000;

    public HostEngine(Config cfg, SignalClient signal, Listener listener) {
        this.cfg = cfg; this.signal = signal; this.listener = listener;
        Robot r = null; Rectangle sc = ScreenCapture.screenBounds();
        try { r = new Robot(); } catch (Exception e) { if (InputInjector.nativeAvailable()) log("本机 Robot 不可用，输入注入继续使用 SendInput"); else log("本机图形会话不可用，无法注入远程输入: " + e.getMessage()); }
        this.injector = new InputInjector(r, sc);
        signal.addListener(new SignalClient.Listener() {
            @Override public void onRelay(String from, JsonObject data) { handleRelay(from, data); }
            @Override public void onSignalStatus(boolean online, String text) { }
            @Override public void onSignalError(String text) { }
        });
        startGameWatch();
        startWinWatch();
        startSecureBridge();   // 1.7.21: connect to YanYuRemoteSvc secure-desktop IPC (no-op when the service is absent)
    }

    private void startZeroWatch() {
        Thread t = new Thread(() -> {
            while (true) {
                try { Thread.sleep(120); } catch (Throwable e) { return; }
                try {
                    Session s = session;
                    // 1.7.40: 解锁后恢复被暂停的 zeroSource；若 1.5s 内没有出首帧（旧 WGC 会话无法恢复）→ 关闭它并新建 WGC 源
                    if (!secureActive && secureHelperPrimary && secureResumePending && s != null && !s.closed.get()
                        && (System.nanoTime() - secureResumeNs) >= 1_500_000_000L) {
                        secureResumePending = false;
                        log("[secure] kept zeroSource did not resume within 1.5s -> starting a fresh WGC source (secure-exit)");
                        try {
                            ZeroMftSource zz = s.zeroSource;
                            s.zeroSource = null;
                            s.injectorGen.incrementAndGet();
                            if (zz != null) { try { zz.close(); } catch (Throwable ignore) { } }
                            startZeroSource(s, "secure-exit");
                        } catch (Throwable ignore) { }
                        continue;
                    }
                    // plan A: 安全桌面期间 helper 主源且 secureHelperPrimary=true → 不做 stall 判定/重启
                    if (!secureActive || secureHelperPrimary || s == null || s.closed.get() || s.zeroSource == null) continue;
                    long chg = s.zeroInChangeNs;
                    if (chg == 0) continue;
                    long now = System.nanoTime();
                    long stalledMs = (now - chg) / 1_000_000L;
                    boolean inactive = false;   // 1.7.31: do NOT use contentFps=0/static as stall criterion (static lock screen false-restarts); in= growth only
                    // 1.7.31: STATS lines are emitted every 2s, so in= grows every 2s when WGC delivers frames; a stall
                    // is in= unchanged for > 2.2s during secure. Poll every 120ms; restart throttled to 1.2s.
                    // 1.7.32: cooldown - never judge a session stalled until it has run >= 4s (new session STATS/in
                    // counters start late); throttle 4s between stall restarts. Stops the every-2s restart storm.
                    // fix(lock): zeroIn=-1 means no STATS/in= parsed yet -> not a stall; and a new source needs >=6s
                    // to start + deliver its first STATS (3.5s false-fired on a healthy new source, see 18:38:42 log).
                    if (s.zeroIn < 0) continue;
                    if (now - s.zeroStartNs < 6_000_000_000L) continue;
                    if (stalledMs > 2500 && (now - zeroWatchLastRestartNs) > 1_200_000_000L) {
                        zeroWatchLastRestartNs = now;
                        log("[secure] wgc stalled during secure -> restarting zeroSource (in=" + s.zeroIn + " unchangedMs=" + stalledMs + " contentInactive=" + inactive + ")");
                        try {
                            // holdOld/旧帧占位已暂停（用户反馈旧帧方案不好）：恢复为启动前清空并关闭旧源。
                            // injectorGen 重复自增已去掉（startZeroSource 入口自增一次即可作废 in-flight 启动）。
                            ZeroMftSource z = s.zeroSource; s.zeroSource = null;
                            if (z != null) { try { z.close(); } catch (Throwable ignore) { } }
                            s.zeroIn = -1; s.zeroInChangeNs = now; s.zeroContentInactive = false;
                            log("[secure] hold last frame (zeroSource restarting) - stall restart");
                            startZeroSource(s, "secure-stall-restart");
                            log("[zero] restarting WGC for secure desktop (stall)");
                        } catch (Throwable ignore) { }
                        try { if (secureBridge != null) secureBridge.requestKeyframe(); } catch (Throwable ignore) { }
                    }
                } catch (Throwable ignore) { }
            }
        }, "zero-stall-watch");
        t.setDaemon(true);
        t.start();
    }
    /** 1.7.30: parse zero-helper STATS lines (in= counter grows when WGC delivers frames; content active -> false
     *  means the capture session is only repeating the old frame). */
    private void noteZeroStat(Session s, String line) {
        try {
            if (s == null || line == null) return;
            if (!line.contains("STATS")) return;   // 1.7.31: in= growth only
            int k = line.indexOf(" in=");
            if (k < 0) return;
            int j = k + 4, e = j;
            while (e < line.length() && Character.isDigit(line.charAt(e))) e++;
            if (e == j) return;
            long in = Long.parseLong(line.substring(j, e));
            long now = System.nanoTime();
            if (in != s.zeroIn) { s.zeroIn = in; s.zeroInChangeNs = now; }
        } catch (Throwable ignore) { }
    }
    private void startSecureBridge() {
        startZeroWatch();
        try {
            secureBridge = new SecureDesktopBridge(new SecureDesktopBridge.Callbacks() {
                @Override public void onState(boolean secure, int w, int h, boolean helperRunning) { handleSecureState(secure, w, h, helperRunning); }
                @Override public void onAu(byte[] au, long ptsMs, boolean key, int w, int h) { handleSecureAu(au, ptsMs, key, w, h); }
                @Override public void onCursor(int x, int y, int sw, int sh, boolean visible) {
                    // 1.7.38: service 转发的 helper Winlogon 光标 → sendCursorIfChanged 在 secure 期间发给手机 {"t":"cursor"}
                    secureCurX = x; secureCurY = y; secureCurSw = sw; secureCurSh = sh; secureCurV = visible;
                    secureCurValid = sw > 0 && sh > 0;
                }
                @Override public void onConnection(boolean connected) {
                    log("[secure] bridge " + (connected ? "connected" : "disconnected"));
                    if (connected && secureBridge != null) { try { secureBridge.requestKeyframe(); } catch (Throwable ignore) { } }
                }
            }, line -> log(line));
            secureBridge.start();
            log("[secure] bridge started (pipe " + SecureDesktopBridge.PIPE + ")");
        } catch (Throwable t) { log("[secure] bridge start failed: " + t); }
    }

    /** 1.7.21: true when the service reports a secure desktop (Winlogon/UAC) with the helper running. */
    private boolean secureVideoAvailable() {
        SecureDesktopBridge b = secureBridge;
        return b != null && b.isConnected() && b.isSecure() && b.isHelperRunning();
    }

    private void handleSecureState(boolean secure, int w, int h, boolean helperRunning) {
        // 1.7.22 (P1-19): secureActive follows the secure desktop state ONLY. A helper crash inside the secure desktop
        // must NOT be treated as unlock (no zeroSource restart / no secure=false to the phone while still locked).
        boolean was = secureActive;
        boolean now = secure;
        secureActive = now;
        boolean helperChanged = helperRunning != lastSecureHelperUp;
        lastSecureHelperUp = helperRunning;
        log("[secure] state=" + (now ? "secure" : "normal") + " helper=" + helperRunning + " " + w + "x" + h
            + (now == was && !helperChanged ? " (unchanged)" : ""));
        Session s = session;
        if (!now && was) {
            // secure desktop ended -> start the normal source in the background; plan A: the helper stream stays primary
            // until the new zeroSource has injected its first IDR (startZeroSource("secure-exit") gates the new source
            // via gateNew; the onFirstFrame callback switches secureHelperPrimary back to false just before it injects).
            // No old-frame placeholder in between, no double-source injection (callback and helper injection share
            // secureAuSwitchLock).
            if (s != null && !s.closed.get()) {
                try {
                    if (s.channel != null) {
                        JsonObject o = new JsonObject(); o.addProperty("t", "secure"); o.addProperty("active", false);
                        s.channel.send(o.toString());
                    }
                } catch (Throwable ignore) { }
                try { maybeSyncWebrtcBitrate(s); } catch (Throwable ignore) { }   // 1.7.44: 退出 secure 立即恢复 normal 的 floor/target
                if (zeroMode()) {
                    try {
                        ZeroMftSource z = s.zeroSource;
                        if (z != null) {
                            // 1.7.40: 优先恢复被暂停的 WGC 源（不新建）：清 gate 等首个 KEY 后切回；1.5s 没出帧则 watchdog 重建
                            final long tsw = System.nanoTime();
                            z.armGateForSwitch(ns -> {
                                log("[secure] resumed zeroSource first valid IDR after " + ((ns - tsw) / 1_000_000L) + "ms (secure-resume)");
                                switchBackToZeroSource("secure-resume");
                            });
                            z.setPaused(false);
                            try { z.requestKeyFramePli(); } catch (Throwable ignore) { }
                            secureResumePending = true; secureResumeNs = tsw;
                            log("[secure] secure desktop ended -> resuming kept zeroSource (unpause; helper stays primary until its first IDR)");
                        } else {
                            log("[secure] secure desktop ended -> starting WGC in background (no kept zeroSource)");
                            startZeroSource(s, "secure-exit");
                        }
                    } catch (Throwable ignore) { }
                } else {
                    // non-zero modes: no zeroSource hand-off; switch back here (helper only encodes on Winlogon anyway)
                    synchronized (secureAuSwitchLock) { secureHelperPrimary = false; secureHelperKeyReady = false; }
                    if (s.injectorMode) {
                        try { restartInjectorFeed(s); log("[secure] secure desktop ended -> injector feed restarted"); } catch (Throwable ignore) { }
                    } else if (s.injectorFeed != null) {
                        try { s.injectorFeed.requestKeyFrame(); } catch (Throwable ignore) { }
                    }
                }
            } else {
                synchronized (secureAuSwitchLock) { secureHelperPrimary = false; secureHelperKeyReady = false; }
            }
            log("[secure] secure desktop ended; secure AUs=" + secureAuFrames.get() + " keys=" + secureAuKeys.get() + " errors=" + secureAuErrors.get());
            return;
        }
        if (now && !was) {
            secureBasePtsMs = -1; secureLastRtp = -1; secureLastPtsMs = -1;
            secureAuFrames.set(0); secureAuKeys.set(0); secureAuErrors.set(0);
            secureEnterNs = System.nanoTime();   // 1.7.40: handoff 计时起点（secure entered → 首 helper AU 注入）
            secureLastAuLogNs = secureEnterNs; secureFramesAtLastLog = 0;   // 1.7.41: fps 统计窗口从进入 secure 起算
            secureAuBytes = 0; secureBytesAtLastLog = 0; secureInjMaxNs = 0;
            secureKeysSps = 0; secureKeysNoSps = 0;
            // plan A: 安全桌面期间视频主源 = SecureHelper 的实时 AU；进入 secure 即切 helper（关旧 zeroSource、不启 WGC、
            // 不做旧帧占位、不走 3s 重启节流）。secureHelperPrimary=true 后 handleSecureAu 把 helper AU 送进现有注入管线
            // （WebRTC 编码视频注入器）。
            synchronized (secureAuSwitchLock) { secureHelperPrimary = true; secureHelperKeyReady = false; }
            try { maybeSyncWebrtcBitrate(s); } catch (Throwable ignore) { }   // 1.7.44: 进入 secure 立即按 helper 配置下发 min4M/cur5M/max cap（不再用 paused 源的 1M floor）
            if (s != null && !s.closed.get()) {
                try {
                    s.injectorGen.incrementAndGet();   // 作废可能还在进行中的 zeroSource 启动（本分支不启动新的 WGC）
                    ZeroMftSource z = s.zeroSource;
                    if (z != null) {
                        // 1.7.40: 不关闭 WGC 源，只暂停注入（helper 常驻为存活、解锁后秒级恢复）；不再重复旧帧
                        z.setPaused(true);
                        log("[secure] secure desktop entered -> helper AU primary; zeroSource paused (kept alive, no frame injection)");
                    } else {
                        log("[secure] secure desktop entered -> helper AU primary (no zeroSource to pause)");
                    }
                    if (s.videoInjector == null) ensureSecureInjector(s); else log("[secure] injector ready (reuse)");
                } catch (Throwable ignore) { }
                try { if (secureBridge != null) secureBridge.requestKeyframe(); } catch (Throwable ignore) { }
                try {
                    if (s.channel != null) {
                        JsonObject o = new JsonObject(); o.addProperty("t", "secure"); o.addProperty("active", true);
                        o.addProperty("w", w); o.addProperty("h", h); s.channel.send(o.toString());
                    }
                } catch (Throwable ignore) { }
            } else {
                // no session yet: still ask the helper for a fresh IDR so a session created while locked starts on a KEY
                try { if (secureBridge != null) secureBridge.requestKeyframe(); } catch (Throwable ignore) { }
            }
        } else if (now && was) {
            if (helperChanged && helperRunning) {
                log("[secure] helper recovered during secure desktop -> request keyframe");
                // plan A: 新 helper 进程的流从头开始 → 重新等首个 KEY（之前丢 P 帧，避免参考链错乱）
                synchronized (secureAuSwitchLock) { if (secureHelperPrimary) secureHelperKeyReady = false; }
                try { if (secureBridge != null) secureBridge.requestKeyframe(); } catch (Throwable ignore) { }
                ensureSecureInjector(s);
            }
        }
    }

    /** 1.7.22 (P0-1): make sure an RTCEncodedVideoFrameInjector exists for the secure desktop (auto/native modes too). */
    private void ensureSecureInjector(final Session s) {
        if (s == null || s.closed.get()) return;
        if (s.videoInjector != null) {
            log("[secure] injector ready (reuse)");
            try { if (secureBridge != null) secureBridge.requestKeyframe(); } catch (Throwable ignore) { }
            return;
        }
        if (s.injectorAttaching) { log("[secure] injector creating (in progress)"); return; }
        if (!s.injectorMode) {
            s.injectorMode = true;   // 1.7.22: force the encoded-injector path while the secure desktop is shown
            log("[secure] injector mode enabled for secure desktop (was native/auto)");
        }
        log("[secure] injector creating ...");
        try { startInjectorIfNeeded(s); } catch (Throwable t) { log("[secure] injector create failed: " + t); }
    }

    /** plan A: H.264 Annex-B AU from the Winlogon helper -> primary video while secure (over the WebRTC encoded-video injector,
     * Outside the secure window helper frames are backup only. */
    private void handleSecureAu(byte[] au, long ptsMs, boolean key, int w, int h) {
        if (au == null || au.length == 0) return;
        if (!secureActive) {
            // 1.7.29 fallback: a helper AU while the host hasn't seen secure yet. plan A guard: only honor it while the
            // bridge's own input-desktop probe still says secure; a trailing helper AU right after unlock must NOT
            // re-enter the secure state (it would close the freshly started zeroSource).
            boolean probeSecure = false;
            try { probeSecure = secureBridge != null && secureBridge.localDesktopSecure(); } catch (Throwable ignore) { }
            if (probeSecure) {
                log("[secure] helper AU arrived while secureActive=false -> auto switch to helper video (1.7.29)");
                handleSecureState(true, w, h, true);
            }
            if (!secureActive) { try { if (secureBridge != null) secureBridge.requestKeyframe(); } catch (Throwable ignore) { } return; }
        }
        Session s = session;
        if (s == null || s.closed.get()) { secureAuErrors.incrementAndGet(); return; }
        if (!secureHelperPrimary) {
            // backup only (normal zeroSource primary / non-secure): never inject
            secureAuFrames.incrementAndGet(); if (key) secureAuKeys.incrementAndGet();
            long nowH = System.nanoTime();
            if (lastSecureAuLogNs == 0 || nowH - lastSecureAuLogNs >= 5_000_000_000L) { lastSecureAuLogNs = nowH; log("[secure] helper AU received (frames=" + secureAuFrames.get() + ") but helper not primary -> not injected"); }
            return;
        }
        // plan A: one source at a time — helper AU injection and the "switch back to zeroSource" callback share this
        // lock, so once the new zeroSource's first IDR is ready no helper frame can slip in after it.
        synchronized (secureAuSwitchLock) {
            if (!secureHelperPrimary) return;   // switched back to zeroSource while we were waiting for the lock
            // plan A: after entering secure the first helper frame must be a KEY (IDR, with SPS/PPS); drop leading P frames
            // so the decoder never receives a P that references the previous encoder's stream.
            if (!secureHelperKeyReady && !key) { secureAuErrors.incrementAndGet(); return; }
            try {
                if (s.videoInjector == null) {
                    // 1.7.22 (P0-1): injector may still be creating (auto/native mode) -> ensure it, count the drop
                    secureAuErrors.incrementAndGet();
                    long nowI = System.nanoTime();
                    if (lastSecureNoInjectorLogNs == 0 || nowI - lastSecureNoInjectorLogNs >= 2_000_000_000L) {
                        lastSecureNoInjectorLogNs = nowI;
                        log("[secure] no injector yet; dropping secure AU until ready (errors=" + secureAuErrors.get() + ")");
                    }
                    ensureSecureInjector(s);
                    return;
                }
                // 1.7.22: re-align the RTP/pts base when the helper restarted (pts went backwards) or on the first frame
                if (secureBasePtsMs < 0 || ptsMs < secureLastPtsMs) { secureBasePtsMs = ptsMs; secureLastRtp = -1; }
                secureLastPtsMs = ptsMs;
                long rtp = ((ptsMs - secureBasePtsMs) * 90L) & 0xFFFFFFFFL;
                if (secureLastRtp >= 0 && rtp <= secureLastRtp) rtp = (secureLastRtp + 90L) & 0xFFFFFFFFL;
                secureLastRtp = rtp;
                long tj0 = System.nanoTime();
                s.videoInjector.injectFrame(java.nio.ByteBuffer.wrap(au), rtp, key, w, h, System.currentTimeMillis());
                long tjN = System.nanoTime() - tj0; if (tjN > secureInjMaxNs) secureInjMaxNs = tjN;   // 1.7.43: injectFrame 调用耗时
                if (!secureHelperKeyReady) { secureHelperKeyReady = true; log("[secure] helper KEY -> WebRTC injector len=" + au.length + " " + w + "x" + h + " ptsMs=" + ptsMs); }
                secureAuFrames.incrementAndGet();
                if (key) { secureAuKeys.incrementAndGet(); if (auHasNal(au, 7)) secureKeysSps++; else secureKeysNoSps++; }   // 1.7.46: KEY 是否带 SPS
                secureAuBytes += au.length;
                long now = System.nanoTime();
                if (secureFirstAuLogNs == 0) { secureFirstAuLogNs = now; log("[secure] first secure AU injected len=" + au.length + " key=" + key + " " + w + "x" + h + " ptsMs=" + ptsMs + " (+" + ((now - secureEnterNs) / 1_000_000L) + "ms after secure entered)"); }
                if (now - secureLastAuLogNs >= 5_000_000_000L) {
                    long pvF = secureFramesAtLastLog, pvT = secureLastAuLogNs, pvB = secureBytesAtLastLog;
                    secureFramesAtLastLog = secureAuFrames.get(); secureLastAuLogNs = now; secureBytesAtLastLog = secureAuBytes;
                    double fpsW = (pvT > 0 && now > pvT) ? (secureFramesAtLastLog - pvF) * 1e9 / (now - pvT) : -1;
                    double kbpsW = (pvT > 0 && now > pvT) ? (secureBytesAtLastLog - pvB) * 8.0 * 1e6 / (now - pvT) : -1;   // 实际注入码率（kbps）
                    long maxInjMs = secureInjMaxNs / 1_000_000L; secureInjMaxNs = 0;
                    log("[secure] secure AU frames=" + secureAuFrames.get() + " keys=" + secureAuKeys.get() + " lastLen=" + au.length + " " + w + "x" + h
                        + " pli=" + s.injectorKeyRequests.get()   // 1.7.40: 手机 WebRTC 关键帧请求计数（判断解码是否在等 KEY）
                        + " keySps=" + secureKeysSps + "/" + (secureKeysSps + secureKeysNoSps)
                        + (fpsW >= 0 ? String.format(java.util.Locale.ROOT, " fps=%.1f kbps=%.0f injMaxMs=%d", fpsW, Math.max(0, kbpsW), maxInjMs) : ""));
                }
            } catch (Throwable t) {
                secureAuErrors.incrementAndGet();
                long now = System.nanoTime();
                if (secureLastAuLogNs == 0 || now - secureLastAuLogNs >= 5_000_000_000L) { secureLastAuLogNs = now; log("[secure] secure AU inject failed: " + t); }
            }
        }
    }

    // ---- 1.6.4 game mode ------------------------------------------------------------------------------------
    public boolean isGameMode() { return gameMode; }

    private void startGameWatch() {
        try {
            watchdog.schedule(new java.util.TimerTask() {
                @Override public void run() { try { pollGameMode(); } catch (Throwable ignore) { } }
            }, 1000L, 1000L);
        } catch (Throwable ignore) { }
    }

    private static String processNameOf(int pid) {
        if (pid <= 0) return "";
        try {
            loadGameNative();
            if (K32GAME != null) {
                Pointer h = K32GAME.OpenProcess(0x1000 /* PROCESS_QUERY_LIMITED_INFORMATION */, false, pid);
                if (h != null) {
                    try {
                        Memory buf = new Memory(2048);
                        IntByReference sz = new IntByReference(1024);
                        if (K32GAME.QueryFullProcessImageNameW(h, 0, buf, sz)) {
                            String p = buf.getWideString(0);
                            if (p != null && !p.isEmpty()) {
                                int i = Math.max(p.lastIndexOf('\\'), p.lastIndexOf('/'));
                                return i >= 0 ? p.substring(i + 1) : p;
                            }
                        }
                    } finally { try { K32GAME.CloseHandle(h); } catch (Throwable ignore) { } }
                }
            }
        } catch (Throwable ignore) { }
        try {
            java.util.Optional<ProcessHandle> ph = ProcessHandle.of(pid);
            if (ph.isPresent()) {
                java.util.Optional<String> c = ph.get().info().command();
                if (c.isPresent()) {
                    String p = c.get();
                    int i = Math.max(p.lastIndexOf('\\'), p.lastIndexOf('/'));
                    return i >= 0 ? p.substring(i + 1) : p;
                }
            }
        } catch (Throwable ignore) { }
        return "";
    }

    // ---- 1.7.1 per-window capture: window enumeration + tracking (JNA user32/dwmapi) ----
    public interface WndEnumProc extends Callback { boolean invoke(Pointer hwnd, Pointer lParam); }
    private interface User32Win extends Library {
        boolean EnumWindows(WndEnumProc cb, Pointer lParam);
        boolean IsWindow(Pointer hwnd);
        boolean IsWindowVisible(Pointer hwnd);
        boolean IsIconic(Pointer hwnd);
        int GetWindowTextLengthW(Pointer hwnd);
        int GetWindowTextW(Pointer hwnd, byte[] buf, int max);
        int GetWindowThreadProcessId(Pointer hwnd, IntByReference pid);
        boolean GetWindowRect(Pointer hwnd, WinRect rect);
        long GetWindowLongPtrW(Pointer hwnd, int index);
        Pointer GetWindow(Pointer hwnd, int cmd);
        Pointer GetForegroundWindow();
        boolean SetForegroundWindow(Pointer hwnd);
        boolean AllowSetForegroundWindow(int pid);
        int GetSystemMetrics(int nIndex);
    }
    private interface DwmApiWin extends Library {
        int DwmGetWindowAttribute(Pointer hwnd, int attr, Pointer value, int size);
    }
    private static volatile User32Win U32WIN;
    private static volatile DwmApiWin DWMAPI;
    private static volatile boolean winNativeLoaded = false;
    private static synchronized void loadWinNative() {
        if (winNativeLoaded) return;
        winNativeLoaded = true;
        try { U32WIN = Native.load("user32", User32Win.class); } catch (Throwable ignore) { }
        try { DWMAPI = Native.load("dwmapi", DwmApiWin.class); } catch (Throwable ignore) { }
    }

    /** Pure logic (ui-smoke): a top-level window is offered to the controller when it is a real capturable window. */
    public static boolean isCapturableWindow(boolean visible, boolean iconic, boolean cloaked, boolean toolWindow,
                                             boolean owned, String title, int pid, int ownPid) {
        if (!visible || iconic || cloaked || toolWindow || owned) return false;
        if (pid <= 0 || pid == ownPid) return false;
        if (title == null || title.trim().isEmpty()) return false;
        return true;
    }

    static final class WinInfo { long hwnd; String title = "", app = ""; int x, y, w, h; boolean min; }

    private static String winText(Pointer hwnd) {
        try {
            User32Win u = U32WIN;
            if (u == null || u.GetWindowTextLengthW(hwnd) <= 0) return "";
            byte[] buf = new byte[1024];
            int n = u.GetWindowTextW(hwnd, buf, 512);
            if (n <= 0) return "";
            return new String(buf, 0, Math.min(buf.length, n * 2), java.nio.charset.StandardCharsets.UTF_16LE).trim();
        } catch (Throwable ignore) { return ""; }
    }

    private java.util.List<WinInfo> enumWindows() {
        loadWinNative();
        final java.util.List<WinInfo> out = new java.util.ArrayList<>();
        final User32Win u = U32WIN;
        if (u == null) return out;
        final int ownPid = (int) ProcessHandle.current().pid();
        try {
            u.EnumWindows(new WndEnumProc() {
                @Override public boolean invoke(Pointer hwnd, Pointer lParam) {
                    try {
                        if (out.size() >= 80) return false;
                        boolean vis = u.IsWindowVisible(hwnd);
                        boolean ic = u.IsIconic(hwnd);
                        int cloaked = 0;
                        try {
                            if (DWMAPI != null) {
                                IntByReference cref = new IntByReference(0);
                                if (DWMAPI.DwmGetWindowAttribute(hwnd, 14 /* DWMWA_CLOAKED */, cref.getPointer(), 4) == 0) cloaked = cref.getValue();
                            }
                        } catch (Throwable ignore) { }
                        boolean tool = false;
                        try { tool = (u.GetWindowLongPtrW(hwnd, -20 /* GWL_EXSTYLE */) & 0x80L /* WS_EX_TOOLWINDOW */) != 0; } catch (Throwable ignore) { }
                        boolean owned = false;
                        try { owned = u.GetWindow(hwnd, 4 /* GW_OWNER */) != null; } catch (Throwable ignore) { }
                        String title = winText(hwnd);
                        IntByReference pidr = new IntByReference(0);
                        u.GetWindowThreadProcessId(hwnd, pidr);
                        int pid = pidr.getValue();
                        if (!isCapturableWindow(vis, ic, cloaked != 0, tool, owned, title, pid, ownPid)) return true;
                        WinRect r = new WinRect();
                        if (!u.GetWindowRect(hwnd, r)) return true;
                        int x = r.left, y = r.top, w = r.right - r.left, h = r.bottom - r.top;
                        try {
                            if (DWMAPI != null) {
                                WinRect er = new WinRect();
                                if (DWMAPI.DwmGetWindowAttribute(hwnd, 9 /* DWMWA_EXTENDED_FRAME_BOUNDS */, er.getPointer(), er.size()) == 0) {
                                    int ew = er.right - er.left, eh = er.bottom - er.top;
                                    if (ew >= 16 && eh >= 16) { x = er.left; y = er.top; w = ew; h = eh; }
                                }
                            }
                        } catch (Throwable ignore) { }
                        if (w < 16 || h < 16) return true;
                        WinInfo wi = new WinInfo();
                        wi.hwnd = Pointer.nativeValue(hwnd); wi.title = title; wi.app = processNameOf(pid);
                        wi.x = x; wi.y = y; wi.w = w; wi.h = h; wi.min = ic;
                        out.add(wi);
                    } catch (Throwable ignore) { }
                    return true;
                }
            }, null);
        } catch (Throwable ignore) { }
        return out;
    }

    private WinInfo findWindow(long hwnd) {
        if (hwnd == 0) return null;
        for (WinInfo wi : enumWindows()) if (wi.hwnd == hwnd) return wi;
        return null;
    }
    /** Runs every second: foreground process + fullscreen (rect / SHQueryUserNotificationState) → gameMode. */
    void pollGameMode() {
        loadGameNative();
        boolean force = cfg != null && cfg.gameModeForce;
        boolean hit = false; String proc = ""; boolean full = false;
        try {
            User32Game u = U32GAME;
            if (u != null) {
                Pointer hwnd = u.GetForegroundWindow();
                if (hwnd != null) {
                    IntByReference pid = new IntByReference(0);
                    u.GetWindowThreadProcessId(hwnd, pid);
                    WinRect r = new WinRect();
                    boolean gotRect = u.GetWindowRect(hwnd, r);
                    int sw = u.GetSystemMetrics(0), sh = u.GetSystemMetrics(1);
                    String exe = processNameOf(pid.getValue());
                    int ns = -1;
                    try {
                        Shell32Game s32 = S32GAME;
                        if (s32 != null) { IntByReference st = new IntByReference(-1); if (s32.SHQueryUserNotificationState(st) == 0) ns = st.getValue(); }
                    } catch (Throwable ignore) { }
                    int l = gotRect ? r.left : 0, t = gotRect ? r.top : 0, rr = gotRect ? r.right : 0, b = gotRect ? r.bottom : 0;
                    boolean covers = gotRect && isFullscreenRect(l, t, rr, b, sw, sh);
                    proc = exe == null ? "" : exe;
                    full = covers || ns == 3;
                    hit = isGameWindow(exe, l, t, rr, b, sw, sh, ns);
                }
            }
        } catch (Throwable ignore) { }
        long now = System.currentTimeMillis();
        if (hit) gameLastHitAt = now;
        boolean on = force || hit || (gameLastHitAt > 0 && now - gameLastHitAt < GAME_HOLD_MS);
        boolean prev = gameMode;
        gameMode = on;
        gameProc = proc; gameFullscreen = full;
        if (on != prev) {
            if (on) {
                log("[game] mode=true proc=" + (proc.isEmpty() ? "-" : proc) + " fullscreen=" + full
                    + (force ? " (强制开关)" : (hit ? "" : " (游戏退出后保持45s)")));
            } else {
                log("[game] mode=false");
            }
            applyGameMode(on);
        }
    }

    /** Applies a game-mode transition to the zero encoder (target floor / cap) and WebRTC (min/current/max). */
    private void applyGameMode(boolean on) {
        Session s = session;
        ZeroMftSource z = s == null ? null : s.zeroSource;
        if (z != null) { try { z.setGameMode(on); } catch (Throwable ignore) { } }
        if (s != null && !s.fileOnly) {
            try {
                int cap = on ? Math.max(GAME_CAP_BITRATE, s.effBitrate) : s.effBitrate;
                if (z != null) { try { z.setBitrate(cap); } catch (Throwable ignore) { } }
                if (s.sender != null && s.effFps > 0) {
                    try { s.sender.configure(Encoding.builder().maxBitrate(cap).maxFrameRate(s.effFps).build()); } catch (Throwable ignore) { }
                }
                maybeSyncWebrtcBitrate(s);
            } catch (Throwable ignore) { }
        }
    }

    public boolean isEnabled() { return enabled; }
    public String currentPeer() { return controllingPeer; }
    public boolean isControlled() { Session s = session; return s != null && s.connected; }
    /** Peer of the active independent file-only connection ("" / null when none). */
    public String currentFilePeer() { Session fs = fileSession; return fs == null || fs.closed.get() ? null : fs.peerId; }
    /** True while a separate file-only session exists (connecting or connected). */
    public boolean hasFileOnlySession() { Session fs = fileSession; return fs != null && !fs.closed.get(); }

    public void setEnabled(boolean e) {
        enabled = e;
        if (!e) { closeSession("本机已关闭被控"); closeFileSession("本机已关闭被控"); }
    }

    public void shutdown() {
        setEnabled(false);
        // P0: only restore the monitor if a session actually switched it off. Never broadcast blindly at shutdown.
        Session cur = session;
        if (cur != null && cur.screenOff) {
            try { MonitorPower.onForTest(); } catch (Throwable ignore) { }
            cur.screenOff = false;
        }
    }

    private void log(String s) { try { listener.onLog(s); } catch (Exception e) {} }

    private void handleRelay(String from, JsonObject data) {
        if (from == null || from.isEmpty() || data == null) return;
        String kind = data.has("kind") ? data.get("kind").getAsString() : "";
        if ("connect".equals(kind)) { handleConnect(from, data); return; }
        // Independent file-only session (device-list 「文件」): route its signaling to its own Peer first.
        Session fs = fileSession;
        if (fs != null && from.equals(fs.peerId)) {
            if ("signal".equals(kind)) applySignal(fs, data);
            else if ("bye".equals(kind)) closeFileSession("对方已断开");
            return;
        }
        String peer = controllingPeer;
        Session s = session;
        if (peer == null || s == null || !from.equals(peer)) return;
        if ("signal".equals(kind)) {
            applySignal(s, data);
        } else if ("bye".equals(kind)) {
            closeSession("对方已断开");
        }
    }

    /** Applies answer / ICE candidate messages from the controller to one peer (control session or file-only session). */
    private void applySignal(Session s, JsonObject data) {
        try {
            JsonObject msg = data.getAsJsonObject("msg");
            if (msg != null && s.peer != null) {
                SignalMessage sm = SignalMessage.fromJson(msg.toString());
                Negotiator neg = s.peer.negotiator();
                String tag = s.fileOnly ? "文件连接 手动协商: " : "手动协商: ";
                if (sm.type() == SignalMessage.Type.ANSWER) {
                    log(tag + "收到 answer，applyAnswer");
                    neg.applyAnswer(sm.description()).whenComplete((v, err) -> { if (err != null) log("applyAnswer 失败: " + err); });
                } else if (sm.type() == SignalMessage.Type.CANDIDATE) {
                    neg.addCandidate(sm.candidate());
                } else if (sm.type() == SignalMessage.Type.END_OF_CANDIDATES) {
                    log(tag + "收到 end-of-candidates");
                } else {
                    log("手动协商: 忽略信令类型 " + sm.type());
                }
            }
        } catch (Exception e) { log("处理信令失败: " + e.getMessage()); }
    }

    private boolean locked(String peer) {
        synchronized (fails) {
            Fail f = fails.get(peer);
            if (f == null) return false;
            if (f.until > System.currentTimeMillis()) return true;
            if (f.resetAt > 0 && System.currentTimeMillis() > f.resetAt) fails.remove(peer);
            return false;
        }
    }
    private void recordFail(String peer) {
        synchronized (fails) {
            long now = System.currentTimeMillis();
            Fail f = fails.get(peer);
            if (f == null || now > f.resetAt) { f = new Fail(); f.resetAt = now + 5 * 60_000; fails.put(peer, f); }
            f.count++;
            if (f.count >= 5) { f.count = 0; f.until = now + 5 * 60_000; }
        }
    }
    private void clearFail(String peer) { synchronized (fails) { fails.remove(peer); } }

    private void sendReject(String peer, String reason) { sendReject(peer, reason, null); }
    private void sendReject(String peer, String reason, String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("kind", "reject");
        o.addProperty("reason", reason);
        if (msg != null && !msg.isEmpty()) o.addProperty("msg", msg);
        relayTo(peer, o);
    }

    // ---- ui-smoke seams (no network): capture relayed messages and inject incoming relay messages ----
    void setRelayHookForTest(java.util.function.BiConsumer<String, JsonObject> hook) { relayForTest = hook; }
    void onRelayForTest(String from, JsonObject data) { handleRelay(from, data); }
    private void relayTo(String to, JsonObject data) {
        java.util.function.BiConsumer<String, JsonObject> hook = relayForTest;
        if (hook != null) { try { hook.accept(to, data); } catch (Exception ignore) { } return; }
        SignalClient s = signal;
        if (s != null) s.relay(to, data);
    }

    private void handleConnect(String from, JsonObject data) {
        if (!enabled) { sendReject(from, "disabled"); return; }
        if (locked(from)) { sendReject(from, "rate_limited"); return; }
        String code = data.has("code") ? data.get("code").getAsString() : "";
        // Device-list 「文件」 entry: independent file-only connection (DataChannel + FileShareHost only).
        boolean fileOnly = data.has("fileOnly") && data.get("fileOnly").isJsonPrimitive() && data.get("fileOnly").getAsBoolean();
        synchronized (this) {
            if (!code.equals(cfg.pairCode)) {
                recordFail(from);
                sendReject(from, "bad_code");
                log("拒绝了 " + from + " 的配对请求（配对码错误）");
                return;
            }
            boolean lanDetected = false;
            try { if (data.has("lan")) lanDetected = LanUtil.overlaps(LanUtil.fromJson(data.getAsJsonArray("lan")), LanUtil.localIPv4()); } catch (Exception ex) { }
            if (fileOnly) {
                // No capture preflight, no video/audio, no control state, no monitor/audio changes. Coexists with a
                // normal control session; only one file-only session at a time (same peer reconnecting replaces it).
                Session curFs = fileSession;
                if (curFs != null && !curFs.closed.get()) {
                    if (curFs.peerId != null && curFs.peerId.equals(from)) {
                        fileSession = null;
                        cleanupSession(curFs);
                        log("清理未建立完成的旧文件连接 " + from);
                    } else {
                        sendReject(from, "busy");
                        return;
                    }
                }
                clearFail(from);
                listener.onStatus("文件连接配对成功");
                listener.onFileState(true, from, lanDetected ? "正在与 " + from + " 传输文件（局域网，仅文件）" : "正在与 " + from + " 传输文件（仅文件）");
                JsonObject a = new JsonObject();
                a.addProperty("kind", "accept");
                a.addProperty("proto", "xkrdp-video/1");
                a.addProperty("lan", lanDetected);
                a.addProperty("fileOnly", true);
                relayTo(from, a);
                log("已接受 " + from + " 的文件连接配对（仅文件，不传视频/音频）" + (lanDetected ? "（局域网）" : ""));
                try {
                    startHostPeer(from, lanDetected, true);
                } catch (Exception e) {
                    log("启动文件连接失败: " + e.getMessage());
                    sendReject(from, "start_failed");
                    closeFileSession("启动文件连接失败");
                    return;
                }
                final Session fsRef = fileSession;
                watchdog.schedule(new java.util.TimerTask() {
                    @Override public void run() {
                        Session cur = fileSession;
                        if (cur != null && cur == fsRef && !cur.connected) closeFileSession("等待文件连接建立超时");
                    }
                }, 45000);
                return;
            }
            // Reliable capture preflight BEFORE accepting: WTS session must be active, the input desktop must not
            // be Winlogon (lock screen) and a real 64x64 BitBlt must succeed. Otherwise reject no_screen so the
            // controller can automatically downgrade into RDP instead of receiving a black video stream.
            String blocked = CaptureAvailability.unavailableReason();
            boolean secureNow = secureVideoAvailable();
            // 1.7.23: UAC secure desktop: OpenInputDesktop fails in CaptureAvailability yet the local probe reports
            // secure (Winlogon or ACCESS_DENIED). The service starts the helper on secure_begin (client reported).
            boolean localSecure = secureBridge != null && secureBridge.isConnected() && secureBridge.localDesktopSecure();
            if (blocked != null && !secureNow && localSecure) {
                log("[secure] 配对请求 " + from + " 在安全桌面下接受（本地探测判定 secure，等待 helper 就绪）: " + blocked);
            } else if (blocked != null && !secureNow) {
                boolean svcConnected = secureBridge != null && secureBridge.isConnected();
                String hint = svcConnected ? "" : "；电脑处于锁屏/UAC，需安装系统服务才能远程";
                log("拒绝了 " + from + " 的配对请求（不可采集: " + blocked + "）" + hint);
                sendReject(from, "no_screen", svcConnected ? null : "电脑处于锁屏/UAC，需安装系统服务才能远程");
                return;
            }
            if (blocked != null && (secureNow || localSecure)) {
                log("[secure] 配对请求 " + from + " 在锁屏/UAC 安全桌面下接受（secure bridge 提供画面）: " + blocked);
            }
            Session cur = session;
            if (cur != null && !cur.closed.get()) {
                if (cur.connected) { sendReject(from, "busy"); return; }
                String oldPeer = controllingPeer;
                session = null; controllingPeer = null;
                cleanupSession(cur);
                if (oldPeer != null) log("清理未建立完成的旧会话 " + oldPeer);
            }
            clearFail(from);
            controllingPeer = from;
            listener.onControlState(false, from, lanDetected ? "已配对（局域网），正在建立连接…" : "已配对，正在建立视频连接…");
            JsonObject a = new JsonObject();
            a.addProperty("kind", "accept");
            a.addProperty("proto", "xkrdp-video/1");
            a.addProperty("lan", lanDetected);
            relayTo(from, a);
            log("已接受 " + from + " 的配对" + (lanDetected ? "（局域网）" : ""));
            try {
                startHostPeer(from, lanDetected, false);
            } catch (Exception e) {
                log("启动会话失败: " + e.getMessage());
                String em = e.getMessage() == null ? "" : e.getMessage();
                sendReject(from, em.contains("没有可采集的屏幕") ? "no_screen" : "start_failed");
                closeSession("启动会话失败");
                return;
            }
            watchdog.schedule(new java.util.TimerTask() {
                @Override public void run() {
                    Session s = session;
                    if (s != null && from.equals(controllingPeer) && !s.connected) closeSession("等待控制端建立连接超时");
                }
            }, 45000);
        }
    }

    private void startHostPeer(final String peerId, boolean lanDetected, boolean fileOnly) {
        Session s = new Session();
        s.fileOnly = fileOnly;
        // P0: no unconditional monitor broadcast on every new pairing (1.5.2 broadcast "on" here and was followed
        // by hard hangs). Only autoScreenOff explicitly turns the display off; user button switches it back on.
        // File-only sessions never touch the monitor/audio and never start capture/encoders.
        // 1.7.1: host screen-off feature removed — no automatic screen-off at session start either.
        s.peerId = peerId;
        s.lan = lanDetected;
        // Initial route guess until the selected candidate pair is reported by stats (LAN overlap → direct);
        // the 1 s stats callback refines it (relay → false, host/srflx/prflx → true).
        s.directRoute = lanDetected;
        s.directRouteKnown = true;
        s.injectorMode = !fileOnly && injectorModeRequested();
        PeerOptions.Builder ob = PeerOptions.builder()
            .name("XKHost-" + cfg.id)
            .polite(false)
            // P0 1.5.5: single-shot offer. AUTOMATIC triggered an offer as soon as the first addTrack ran, so the
            // phone received a DC-only offer and ignored the later video offer (no renegotiation on mobile).
            .negotiation(Negotiation.MANUAL)
                        .signaling(msg -> {
                try {
                    String json = msg.toJson();
                    if (json.contains("m=video") || json.contains("m=application")) {
                        boolean hasDc = json.contains("m=application");
                        log("信令SDP: m=application=" + hasDc + " (m=video=" + json.contains("m=video") + ", len=" + json.length() + ")");
                        if (json.contains("m=video") && !hasDc) log("ERROR 信令SDP缺少DataChannel段 m=application");
                    }
                    JsonObject out = new JsonObject();
                    out.addProperty("kind", "signal");
                    out.add("msg", JsonParser.parseString(json));
                    relayTo(peerId, out);
                } catch (Exception e) { log("转发信令失败: " + e.getMessage()); }
            });
        addIceServers(ob);
        if (Boolean.getBoolean("xk.forceRelay")) ob.relayOnly(true);
        Peer peerObj = RtcRuntime.get().createPeer(ob.build());
        s.peer = peerObj;
        if (fileOnly) fileSession = s; else session = s;

        // P0 mobile fix: create the DataChannel BEFORE addTrack. With Negotiation.AUTOMATIC, addTrack starts
        // renegotiation immediately; in 1.5.3 the first offer could be generated before createChannel("xk") ran,
        // producing an SDP without m=application so the phone's DataChannel never opened.
        DataChannel ch = peerObj.createChannel("xk");
        s.channel = ch;
        ch.onMessage(msg -> handleChannelMessage(s, msg));
        // Shared-folder / file-transfer handler: shares the existing "xk" DataChannel (no extra port or channel).
        final Session fsSession = s;
        s.fileShare = new FileShareHost(() -> cfg.effectiveFileShareRoot(), new FileShareHost.Outbound() {
            @Override public void sendText(String text) throws Exception {
                DataChannel c = fsSession.channel;
                if (c == null) throw new java.io.IOException("数据通道已关闭");
                c.send(text);
            }
            @Override public void sendBinary(byte[] frame) throws Exception {
                DataChannel c = fsSession.channel;
                if (c == null) throw new java.io.IOException("数据通道已关闭");
                c.send(frame);
            }
            @Override public long bufferedAmount() {
                DataChannel c = fsSession.channel;
                return c == null ? 0 : c.bufferedAmount();
            }
        }, line -> log("文件共享: " + line));
        log("DataChannel 已创建 label=xk (before addTrack)");
        try {
            ch.whenOpen().thenRun(() -> {
                log("dc_open label=xk session=" + peerId + (s.fileOnly ? " (仅文件)" : ""));
                if (!s.fileOnly && session == s && !s.closed.get()) sendQualityState(s);
            });
        } catch (Throwable ignore) { }

        peerObj.onStateChange(state -> {
            s.state = state;
            log((s.fileOnly ? "文件连接: " : "连接: ") + state);
            if (state == PeerState.CONNECTED) {
                s.connected = true;
                if (s.fileOnly) {
                    // File-only: no audio, no quality_state, no cursor, no capture verify, no encoder/injector.
                    listener.onStatus("文件连接已建立");
                    listener.onFileState(true, peerId, "正在与 " + peerId + " 传输文件（仅文件）");
                    log("文件连接已建立（仅文件）：" + peerId + " DataChannel+FileShareHost，无视频/音频/采集");
                    return;
                }
                if (s.audioKeeper == null && s.audioTrack != null) {
                    try { s.audioKeeper = new AudioKeeper(s.audioTrack, line -> log(line)); } catch (Throwable t) { log("音频启动失败: " + t.getMessage()); }
                }
                listener.onStatus("对方已连接");
                listener.onControlState(true, peerId, "已被控制");
                // Tell the controller immediately which mode the host is in (RDP keepalive vs console)
                // and what quality is effective, so its quality menu can filter unavailable tiers.
                pushQualityStateAfterConnect(s);
                startCursorSender(s);
                scheduleCaptureVerify(s, 2000);
                // Encoded-frame injection: only after the peer is CONNECTED (SDP/codec negotiated), never before.
                if (s.injectorMode || secureActive) { if (secureActive) s.injectorMode = true; startInjectorIfNeeded(s); }
            } else if (state == PeerState.FAILED || state == PeerState.CLOSED) {
                if (s.fileOnly) {
                    if (fileSession == s) closeFileSession("连接结束: " + state);
                } else if (session == s) {
                    closeSession("连接结束: " + state);
                }
            }
        });
        peerObj.onError(e -> log((s.fileOnly ? "文件连接错误: " : "连接错误: ") + (e == null ? "" : e.getMessage())));
        if (!fileOnly) peerObj.onStats(Duration.ofSeconds(1), stats -> {
            // If the DXGI helper died mid-session, fall back to GDI so the picture keeps flowing.
            try {
                DxgiScreenCapturer d = s.dxgi;
                if (d != null && s.connected && session == s && !s.closed.get() && !d.isAlive()) {
                    String bk = s.backend == null ? "" : s.backend;
                    log((bk.startsWith("wgc") ? "WGC" : "DXGI") + " 采集进程已退出，尝试下一采集路径（WGC→DXGI→GDI）");
                    if (bk.startsWith("wgc")) s.wgcDisabled = true;
                    else if (bk.startsWith("dxgi")) s.dxgiDisabled = true;
                    try { d.close(); } catch (Throwable ignore) { }
                    s.dxgi = null;
                    applyEffectiveQuality(s, true);
                }
            } catch (Throwable t) {
                log("DXGI 故障回退异常: " + t.getMessage());
            }
            try {
                String ct = stats.candidateType();
                if (ct != null) listener.onControlState(s.connected, peerId, RtcRuntime.candidateText(ct, s.lan));
                // 1.5.24: route → zero encoder floor hint (same 1 s stats tick as the transport display update),
                // and push quality_state again when the zero encoder's actual fps/geometry changed (auto-degrade 60→30).
                try { applyDirectRoute(s, ct); } catch (Throwable ignore) { }
                try { maybePushActualQuality(s); } catch (Throwable ignore) { }
                try { maybeSyncWebrtcBitrate(s); } catch (Throwable ignore) { }
                try { maybeSendSecureStats(s); } catch (Throwable ignore) { }   // 1.7.45: secure 期间每秒把 helper 实际统计发手机
                List<VideoStats> out = stats.outboundVideo();
                if (!out.isEmpty()) {
                    VideoStats v = out.get(0);
                    if (v.width() > 0) {
                        log("发送视频 " + v.codec() + " " + v.width() + "x" + v.height() + " "
                            + String.format(Locale.ROOT, "%.0f", v.framesPerSecond()) + "fps"
                            + " 目标=" + s.cfgFps + " 实际=" + String.format(Locale.ROOT, "%.0f", v.framesPerSecond()) + "fps "
                            + (Math.max(0, stats.outgoingBitrate()) / 1000) + "kbps"
                            + " lim=" + v.qualityLimitation()
                            + " route=" + RtcRuntime.candidateText(ct, s.lan)
                            + " rtt=" + stats.roundTripTime().toMillis() + "ms"
                            + " loss=" + String.format(Locale.ROOT, "%.1f%%", stats.packetLoss() * 100));
                    }
                }
                // Capture-source stats: separates "what the capturer delivers" from "what the encoder sends".
                try {
                    dev.onvoid.webrtc.RTCStatsReport report = stats.report();
                    if (report != null) {
                        for (dev.onvoid.webrtc.RTCStats rs : report.getStats().values()) {
                            if (rs.getType() == null || !rs.getType().name().contains("MEDIA_SOURCE")) continue;
                            Map<String, Object> at = rs.getAttributes();
                            Object frames = at.get("frames");
                            Object fps = at.get("framesPerSecond");
                            Object wd = at.get("width"), ht = at.get("height");
                            long nowMs = System.currentTimeMillis();
                            double srcFps = -1;
                            if (frames instanceof Number) {
                                long n = ((Number) frames).longValue();
                                if (lastSourceFrames >= 0 && nowMs > lastSourceTime)
                                    srcFps = (n - lastSourceFrames) * 1000.0 / (nowMs - lastSourceTime);
                                lastSourceFrames = n; lastSourceTime = nowMs;
                            } else if (fps instanceof Number) {
                                srcFps = ((Number) fps).doubleValue();
                            }
                            log("采集源 " + (wd == null ? "?" : wd) + "x" + (ht == null ? "?" : ht) + " fps="
                                + String.format(Locale.ROOT, "%.1f", srcFps) + " frames=" + frames);
                            break;
                        }
                    }
                } catch (Exception e) {}
                // Encoder-side stats: confirms hardware vs software encoder and per-frame encode time.
                try {
                    dev.onvoid.webrtc.RTCStatsReport report2 = stats.report();
                    if (report2 != null) {
                        for (dev.onvoid.webrtc.RTCStats rs : report2.getStats().values()) {
                            if (rs.getType() == null || !rs.getType().name().contains("OUTBOUND_RTP")) continue;
                            Map<String, Object> at = rs.getAttributes();
                            Object mt = at.get("mediaType");
                            if (mt != null && !"video".equalsIgnoreCase(String.valueOf(mt))) continue;
                            Object fe = at.get("framesEncoded"), te = at.get("totalEncodeTime");
                            Object ei = at.get("encoderImplementation");
                            if (!(fe instanceof Number) && !(te instanceof Number) && ei == null) continue;
                            double msPerFrame = -1;
                            if (fe instanceof Number && te instanceof Number) {
                                double n = ((Number) fe).doubleValue();
                                if (n > 0) msPerFrame = ((Number) te).doubleValue() * 1000.0 / n;
                            }
                            log("编码统计 enc=" + ei + " framesEncoded=" + fe + " totalEncodeTime=" + te
                                + " ms/frame=" + String.format(Locale.ROOT, "%.2f", msPerFrame)
                                + " fps=" + at.get("framesPerSecond") + " targetBitrate=" + at.get("targetBitrate")
                                + " lim=" + at.get("qualityLimitationReason") + " limDur=" + at.get("qualityLimitationDurations"));
                        }
                    }
                } catch (Exception e) {}
            } catch (Exception e) {}
            // Adaptive loss-driven downgrade: evaluated every ~2 seconds from outbound stats.
            try {
                long nowEval = System.currentTimeMillis();
                if (s.connected && nowEval - s.lastAdaptiveEval >= 2000L) {
                    s.lastAdaptiveEval = nowEval;
                    autoTune(s, stats);
                }
            } catch (Throwable t) {
                log("自适应画质异常: " + t.getMessage());
            }
            // Input injection counters: log only when they change (received / executed / failed / exceptions).
            try {
                if (injector != null) {
                    String is = injector.summary();
                    if (!is.equals(lastInputStats)) {
                        lastInputStats = is;
                        log(is);
                    }
                }
            } catch (Throwable ignore) { }
        });

        if (fileOnly) {
            // File-only session: no video/audio tracks, no capture prestart, no zero/injector encoder. Send one
            // DC-only offer (m=application) and return; state handling above already knows this is a file session.
            try {
                peerObj.negotiator().createOffer(Gathering.COMPLETE).whenComplete((offer, err) -> {
                    if (err != null) { log("文件连接 手动协商: createOffer 失败: " + err); return; }
                    try {
                        String sdp = offer.sdp == null ? "" : offer.sdp;
                        boolean hasDc = sdp.contains("m=application"), hasVideo = sdp.contains("m=video");
                        log("文件连接 手动协商: 单一 offer 发送 len=" + sdp.length() + " m=application=" + hasDc + " m=video=" + hasVideo);
                        if (!hasDc) log("ERROR 文件连接 offer 缺少 m=application");
                        JsonObject out = new JsonObject();
                        out.addProperty("kind", "signal");
                        out.add("msg", JsonParser.parseString(SignalMessage.of(offer).toJson()));
                        relayTo(peerId, out);
                    } catch (Exception ex) { log("发送文件连接 offer 失败: " + ex); }
                });
            } catch (Throwable t) { log("文件连接 手动协商启动失败: " + t); }
            return;
        }

        // Output track: capture backend chosen at runtime (normal: DXGI -> GDI -> native; RDP: GDI -> native).
        int defaultFps = Math.max(15, Math.min(30, Integer.getInteger("xk.output.fps", 30)));
        CustomVideo video = RtcRuntime.get().media().customVideo("xk-screen-" + peerId);
        video.setContentHint(VideoContentHint.TEXT);
        s.video = video;
        Sender sender = peerObj.addTrack(video);
        s.sender = sender;
        // System-audio track (wasapi loopback -> Opus). Started when the peer connects so the host is muted only while controlled.
        // The software injector selftest is video-only: no audio track, no WASAPI loopback.
        if (!injectorTestMode() && cfg.audioLoopbackEnabled()) {
            try {
                log("音频回环: 创建 CustomAudio 轨 xk-audio-" + peerId + "（audioLoopback=true）");
                CustomAudio audio = RtcRuntime.get().media().customAudio("xk-audio-" + peerId);
                s.audioTrack = audio;
                peerObj.addTrack(audio);
            } catch (Throwable t) { log("添加音频轨失败: " + t.getMessage()); }
        }
        applyUserQuality(s, defaultFps, 1920, 1080);
        // zero mode: start the hardware encoder helper now (pairing accepted, before SDP/ICE/CONNECTED) so its
        // start-up overlaps connection setup. Quality requests later switch geometry at runtime (no restart).
        // 1.7.30: no deferral on the secure desktop - WGC restarted while secure is active captures UAC
        if (zeroMode()) prestartZeroSource(s);
        // Injector mode: warm up ffmpeg (and the capture helper) while signaling/ICE is still connecting.
        // testsrc2 can pre-start at its fixed 640x360; real capture waits for the controller's quality request so the
        // first feed has the requested geometry (pre-starting 1920x1080@30 used to emit a 1080p first frame before
        // the 1280x720 feed took over).
        if (s.injectorMode && injectorTestMode()) prestartInjectorSource(s);

        // MANUAL negotiation: now that DataChannel + video (+ audio) are all attached, create and send exactly ONE
        // offer with Gathering.COMPLETE (all local candidates embedded, no trickle needed from this side).
        try {
            peerObj.negotiator().createOffer(Gathering.COMPLETE).whenComplete((offer, err) -> {
                if (err != null) { log("手动协商: createOffer 失败: " + err); return; }
                try {
                    String sdp = offer.sdp == null ? "" : offer.sdp;
                    boolean hasDc = sdp.contains("m=application"), hasVideo = sdp.contains("m=video");
                    log("手动协商: 单一 offer 发送 len=" + sdp.length() + " m=application=" + hasDc + " m=video=" + hasVideo);
                    if (!hasDc || !hasVideo) log("ERROR 首个 offer 缺少必需媒体段: m=application=" + hasDc + " m=video=" + hasVideo);
                    JsonObject out = new JsonObject();
                    out.addProperty("kind", "signal");
                    out.add("msg", JsonParser.parseString(SignalMessage.of(offer).toJson()));
                    relayTo(peerId, out);
                } catch (Exception ex) { log("发送手动 offer 失败: " + ex); }
            });
        } catch (Throwable t) { log("手动协商启动失败: " + t); }
    }

    /**
     * Effective fps/width/height after mode clamping. RDP keepalive sessions are capped at 60fps / 1080p;
     * normal console mode accepts up to 4K / 120fps and, for example, 1080p120 (1920x1080 @ 120).
     */
    static int[] clampQuality(boolean remote, int reqFps, int reqW, int reqH) {
        // 1.6.2: normal-console cap raised to 144 fps (tier fps is now the MAX allowed fps; zero mode follows content fps).
        int fps = Math.max(15, Math.min(remote ? 60 : 144, reqFps));
        int capW = remote ? 1920 : 3840;
        int capH = remote ? 1080 : 2160;
        int w = reqW > 0 ? Math.min(reqW, capW) : capW;
        int h = reqH > 0 ? Math.min(reqH, capH) : capH;
        return new int[] { fps, w, h };
    }

    /**
     * Quality capability tuple: {screenW, screenH, maxW, maxH, maxFps}. Remote/RDP mode caps at 1080P/60;
     * normal console cap = physical screen size limited to 4K, 120fps (WGC/DXGI/GDI do not upscale).
     */
    static int[] qualityCaps(boolean remote, int screenW, int screenH) {
        int sw = screenW > 0 ? screenW : 1920;
        int sh = screenH > 0 ? screenH : 1080;
        int mw = Math.min(sw, remote ? 1920 : 3840);
        int mh = Math.min(sh, remote ? 1080 : 2160);
        return new int[] { sw, sh, mw, mh, remote ? 60 : 144 };
    }

    /** Sends the current effective quality + mode to the controller (quality_state). */
    /** 1.5.24: direct route = selected candidate pair is not relayed (host / srflx / prflx local+remote pair); relay only = TURN. */
    static boolean isDirectCandidate(String candidateType) {
        if (candidateType == null || candidateType.isEmpty()) return false;
        return !"relay".equalsIgnoreCase(candidateType);
    }

    /**
     * Keeps the zero encoder's route hint in sync with the selected candidate pair (called from the 1 s stats tick,
     * where the transport/route display is also updated). Direct LAN/P2P → 1080p60 floor 8M / 120 → 12M; relay → 4M/4.5M.
     */
    private void applyDirectRoute(Session s, String candidateType) {
        if (s == null || s.fileOnly) return;
        if (candidateType == null || candidateType.isEmpty()) return;
        boolean direct = isDirectCandidate(candidateType);
        if (s.directRouteKnown && direct == s.directRoute) return;
        s.directRoute = direct; s.directRouteKnown = true;
        ZeroMftSource z = s.zeroSource;
        if (z != null) { try { z.setDirectRoute(direct); } catch (Throwable ignore) { } }
        log("[zero] direct route -> " + direct + "（" + RtcRuntime.candidateText(candidateType, s.lan) + "）");
    }

    /** Re-pushes quality_state when the zero encoder's actual geometry/fps changed (e.g. auto-degrade 60→30). */
    private void maybePushActualQuality(Session s) {
        if (s == null || s.fileOnly || s.zeroSource == null || !s.connected) return;
        String sig;
        try {
            // Same signature format as sendQualityState's lastQualitySent (no contentFps suffix) so unchanged
            // reports are not re-pushed every second.
            sig = s.zeroSource.requestedWidth() + "x" + s.zeroSource.requestedHeight() + "@" + s.zeroSource.requestedFps()
                + "/e" + s.zeroSource.effectiveFps();
        } catch (Throwable t) { return; }
        if (!sig.equals(s.lastQualitySent)) {
            log("画质回报(实际变化): " + sig + "（档位 " + s.cfgW + "x" + s.cfgH + "@" + s.cfgFps + "）");
            sendQualityState(s);
        }
    }

    /**
     * 1.6.1: lift WebRTC's connection-level bandwidth floor to the zero encoder floor so the sender's bitrate
     * allocation target matches what the helper actually encodes. Before this, outbound-rtp "targetBitrate" sat at the
     * GCC estimate (2.9–5M) while the helper already encoded at 8M (direct 1080p60) — the queued backlog then showed up
     * as judder/loss. Uses webrtc-java's RTCPeerConnection.setBitrate(min, current, max) via Peer.withNative():
     *   - 1080p60 direct:  min 8M, current 8M, max 16M
     *   - 1080p120 direct: min 12M, current 12M, max 30M
     *   - 1080p30 direct:  min 4M, current 6M, max 10M (low-fps tiers get a small kick above the floor)
     * First call resets the bandwidth estimate to `current` (so GCC does not crawl up from 300k and stall at 4–5M);
     * later calls only pass min/max when the route or tier (floor/cap) changed. If the network is really poor, the
     * normal BWE can still move above the floor but never below it.
     */
    /**
     * 1.7.45: secure 期间每秒经 data channel 给手机发一条 helper 流的实际统计
     * {"t":"stats","secure":true,"src":"helper","fps":..,"kbps":..,"frames":..,"bytes":..}，
     * 供手机在 secure 期间覆盖本地（本地统计显示）；退出 secure 时发一次 secure:false 让手机恢复本地统计。
     */
    private void maybeSendSecureStats(Session s) {
        if (s == null || s.channel == null || s.closed.get()) return;
        long now = System.nanoTime();
        long f = secureAuFrames.get(), b = secureAuBytes;
        boolean secureNow = secureActive && secureHelperPrimary;
        try {
            if (!secureNow) {
                if (secureStatsPrevNs != 0) {
                    JsonObject q = new JsonObject();
                    q.addProperty("t", "stats"); q.addProperty("secure", false);
                    s.channel.send(q.toString());
                    secureStatsPrevNs = 0;
                }
                return;
            }
            if (secureStatsPrevNs == 0) { secureStatsPrevNs = now; secureStatsPrevFrames = f; secureStatsPrevBytes = b; return; }
            double dt = (now - secureStatsPrevNs) / 1e9;
            if (dt < 0.5) return;
            double fps = (f - secureStatsPrevFrames) / dt;
            double kbps = (b - secureStatsPrevBytes) * 8.0 / dt / 1000.0;
            secureStatsPrevNs = now; secureStatsPrevFrames = f; secureStatsPrevBytes = b;
            JsonObject q = new JsonObject();
            q.addProperty("t", "stats");
            q.addProperty("secure", true);
            q.addProperty("src", "helper");
            q.addProperty("fps", Math.round(fps * 10) / 10.0);
            q.addProperty("kbps", Math.round(kbps));
            q.addProperty("frames", f);
            q.addProperty("bytes", b);
            s.channel.send(q.toString());
        } catch (Throwable ignore) { }
    }

    private void maybeSyncWebrtcBitrate(Session s) {
        ZeroMftSource z = s == null ? null : s.zeroSource;
        if (z == null || s.fileOnly || s.peer == null) return;
        int floor, target, cap;
        boolean active;
        boolean secureMode = secureActive && secureHelperPrimary;   // 1.7.44: helper 主源（zeroSource 处于 paused）
        try {
            if (secureMode) {
                // 1.7.44: 不能用 paused zeroSource 的 floor/target（静止时 contentActive=false → floor 1M，BWE 把码率压到 1.5M）。
                // 按 helper 码率配置：target 5M、floor 4M（≈0.8×target，参考正常模式 active 的算法），max 取会话 cap（不小于 5M）
                active = true;
                target = SECURE_HELPER_BITRATE;
                floor = SECURE_HELPER_MIN_BITRATE;
                int sessCap = s.effBitrate > 0 ? s.effBitrate : baseBitrate(s.effFps > 0 ? s.effFps : s.cfgFps);
                cap = Math.max(SECURE_HELPER_BITRATE, sessCap);
            } else {
                active = z.contentActive();
                floor = z.webrtcMinBps();
                target = z.currentTargetBps();
                cap = s.effBitrate > 0 ? s.effBitrate : baseBitrate(s.effFps > 0 ? s.effFps : s.cfgFps);
            }
        } catch (Throwable t) { return; }
        if (cap <= 0) cap = baseBitrate(s.cfgFps > 0 ? s.cfgFps : 30);
        if (gameMode && cap < GAME_CAP_BITRATE) cap = GAME_CAP_BITRATE; // 1.6.4 game mode: max 30M
        if (floor > cap) floor = cap; // setBitrate requires min <= current <= max
        if (target > cap) target = cap;
        boolean first = !s.webrtcBitrateSet;
        boolean becameActive = !first && active && !s.webrtcActive;
        boolean becameGame = !first && gameMode && !s.webrtcGame;
        boolean becameSecure = !first && secureMode && !s.webrtcSecure;    // 进入 secure：min 4M / cur 5M / max cap
        boolean leftSecure = !first && !secureMode && s.webrtcSecure;      // 退出 secure：恢复 normal 的 floor/target 并重置 BWE
        String key = (secureMode ? "S" : "N") + floor + ":" + cap;
        if (!first && !becameActive && !becameGame && !becameSecure && !leftSecure && key.equals(s.lastWebrtcBitrateKey)) { s.webrtcActive = active; s.webrtcGame = gameMode; return; }
        s.lastWebrtcBitrateKey = key;
        int cur = -1;
        if (first || becameActive || becameGame || becameSecure || leftSecure) cur = Math.max(floor, Math.min(cap, target)); // reset BWE to the target
        s.webrtcActive = active;
        s.webrtcGame = gameMode;
        s.webrtcSecure = secureMode;
        final Integer minP = floor, curP = (cur < 0 ? null : cur), maxP = cap;
        final Peer p = s.peer;
        try {
            p.withNative(pc -> {
                try { pc.setBitrate(minP, curP, maxP); } catch (Throwable ignore) { }
                return null;
            });
            s.webrtcBitrateSet = true;
            log("[zero] webrtc setBitrate -> min=" + String.format(Locale.ROOT, "%.1f", floor / 1_000_000.0) + "M current="
                + (curP == null ? "keep" : String.format(Locale.ROOT, "%.1f", curP / 1_000_000.0) + "M") + " max="
                + String.format(Locale.ROOT, "%.1f", cap / 1_000_000.0) + "M contentActive=" + active + " game=" + gameMode
                + " secureMode=" + secureMode
                + (first ? "（首次：重置带宽估计）" : (becameSecure ? "（进入 secure：helper 主源 min4M/cur5M）" : (leftSecure ? "（退出 secure：恢复 normal floor/target）" : (becameGame ? "（游戏模式：min/current ≥10M）" : (becameActive ? "（静止→动起来：重置带宽估计）" : "（内容/档位变化：只更新 min/max）"))))));
        } catch (Throwable t) {
            s.lastWebrtcBitrateKey = ""; // retry on the next stats tick
        }
    }

    private void sendQualityState(Session s) {
        if (s == null || s.closed.get() || s.channel == null) return;
        try {
            JsonObject q = new JsonObject();
            // 1.5.24: report the actually effective zero-encoder geometry/fps (auto-degrade 60→30, region keeps the
            // tier size here — region dimensions are expressed by region_state, never as quality tier dimensions).
            int repFps = s.cfgFps, repW = s.cfgW, repH = s.cfgH;
            int effFpsRep = -1; double contentFpsRep = -1;
            ZeroMftSource zs = s.zeroSource;
            if (zs != null) {
                try {
                    int zw = zs.requestedWidth(), zh = zs.requestedHeight(), zf = zs.requestedFps();
                    if (zw > 0 && zh > 0 && zf > 0) { repW = zw; repH = zh; repFps = zf; }
                    effFpsRep = zs.effectiveFps();
                    int c10 = zs.contentFpsEstX10();
                    if (c10 >= 0) contentFpsRep = c10 / 10.0;
                } catch (Throwable ignore) { }
            }
            String repSig = repW + "x" + repH + "@" + repFps + (effFpsRep > 0 ? "/e" + effFpsRep : "");
            if (!repSig.equals(s.lastQualitySent)) {
                s.lastQualitySent = repSig;
                log("画质回报: " + repSig + (zs != null ? "（档位 " + s.cfgW + "x" + s.cfgH + "@" + s.cfgFps
                    + (contentFpsRep >= 0 ? "，内容 " + contentFpsRep + "fps，实际 " + effFpsRep + "fps" : "") + "）" : ""));
            }
            q.addProperty("t", "quality_state");
            q.addProperty("fps", repFps);
            q.addProperty("width", repW);
            q.addProperty("height", repH);
            if (zs != null && effFpsRep > 0) {
                // 1.6.2 additive fields: effective output fps = min(content fps, cap) and estimated content fps.
                // `fps/width/height` above stay the user's tier (cap) so existing controllers keep stable tier selection.
                q.addProperty("effFps", effFpsRep);
                if (contentFpsRep >= 0) q.addProperty("contentFps", contentFpsRep);
            }
            q.addProperty("remote", s.remoteMode);
            q.addProperty("backend", s.backend == null ? "" : s.backend);
            // Encoder hint: controllers relax their first-frame watchdog for "zero" (helper start + hardware MFT
            // init can exceed the 2.5s default before the first IDR arrives).
            q.addProperty("encoder", zeroMode() ? "zero" : (s.injectorMode ? "injector" : "native"));
            q.addProperty("auto", s.autoActive);
            q.addProperty("tier", tierLabel(s.cfgFps, s.cfgW, s.cfgH));
            // Quality capability fields for dynamic controller filtering.
            int[] sm = DpiAwareness.systemMetrics();
            int capsW = sm[0] > 0 ? sm[0] : s.cfgW, capsH = sm[1] > 0 ? sm[1] : s.cfgH;
            int[] caps = qualityCaps(s.remoteMode, capsW, capsH);
            q.addProperty("screenW", caps[0]);
            q.addProperty("screenH", caps[1]);
            // True primary-screen pixels (region protocol coordinates); additive field, ignored by older controllers.
            q.addProperty("screenPxW", capsW);
            q.addProperty("screenPxH", capsH);
            q.addProperty("maxW", caps[2]);
            q.addProperty("maxH", caps[3]);
            q.addProperty("maxFps", caps[4]);
            s.channel.send(q.toString());
        } catch (Throwable ignore) { }
    }

    /**
     * Once the peer is connected, push quality_state right away and retry a couple of times so a
     * controller that was still opening its data channel does not miss the host mode (remote flag).
     */
    private void pushQualityStateAfterConnect(final Session s) {
        sendQualityState(s);
        final long[] delays = { 250L, 900L, 2200L };
        for (long d : delays) {
            try {
                watchdog.schedule(new java.util.TimerTask() {
                    @Override public void run() {
                        if (session == s && !s.closed.get() && s.connected) sendQualityState(s);
                    }
                }, d);
            } catch (Throwable ignore) { }
        }
    }

    /** Sets the user's requested quality (resets adaptive degradation) and applies the effective output. */
    private void applyUserQuality(Session s, int reqFps, int reqW, int reqH) {
        if (s == null || s.closed.get()) return;
        s.reqFps = reqFps; s.reqW = reqW; s.reqH = reqH;
        s.auto = new AutoState();
        s.lastAdaptiveEval = 0;
        if (!applyEffectiveQuality(s, true)) {
            throw new RuntimeException("没有可采集的屏幕（GDI 与 native 采集均不可用）");
        }
    }

    private static int baseBitrate(int fps) {
        // 1.6.2: 100+ fps (120/144 gaming) host cap 30M; 50-99 fps 16M; lower fps 10M.
        // 1.7.53: 50-99 fps cap 16M -> 20M（60fps 码率表 12M，留足关键帧余量）
        return fps >= 100 ? 30_000_000 : (fps >= 50 ? 20_000_000 : 10_000_000);
    }

    /** Resolution ladder from the mode-clamped base down to 720p: e.g. 1080p -> 900p -> 720p. */
    static java.util.List<int[]> resolutionLadder(int baseW, int baseH) {
        int[][] all = { { 3840, 2160 }, { 1920, 1080 }, { 1600, 900 }, { 1280, 720 } };
        java.util.List<int[]> out = new java.util.ArrayList<>();
        out.add(new int[] { baseW, baseH });
        for (int[] r : all) {
            if (r[0] < baseW && r[1] < baseH) out.add(new int[] { r[0], r[1] });
        }
        return out;
    }

    /** Short tier label from effective fps/width/height, e.g. "1080P 60", "900P 30", "4K 120". */
    static String tierLabel(int fps, int w, int h) {
        String res;
        if (w >= 3840 || h >= 2160) res = "4K";
        else if (w >= 2560 || h >= 1440) res = "1440P";
        else if (w >= 1920 || h >= 1080) res = "1080P";
        else if (w >= 1600 || h >= 900) res = "900P";
        else if (w >= 1280 || h >= 720) res = "720P";
        else res = w + "x" + h;
        return res + " " + fps;
    }

    /**
     * Applies the current effective output: the user's requested tier clamped by mode, then capped by the
     * adaptive (loss-driven) state. Geometry changes recreate the capture; bitrate-only changes just reconfigure
     * the encoder. The user's selection (req*) is never modified here.
     */
    private boolean applyEffectiveQuality(Session s, boolean force) {
        if (s == null || s.closed.get()) return false;
        boolean remote = GdiScreenCapturer.isRemoteSession();
        int[] clamped = clampQuality(remote, s.reqFps, s.reqW, s.reqH);
        int baseFps = clamped[0], baseW = clamped[1], baseH = clamped[2];
        // Never report/encode above the physical primary screen: 1440P/4K requests on a smaller panel are capped.
        int[] scrMetrics = DpiAwareness.systemMetrics();
        if (scrMetrics[0] > 0 && scrMetrics[1] > 0) {
            baseW = Math.min(baseW, scrMetrics[0]);
            baseH = Math.min(baseH, scrMetrics[1]);
        }
        java.util.List<int[]> ladder = resolutionLadder(baseW, baseH);
        int maxStep = Math.max(0, ladder.size() - 1);
        AutoState a = s.auto == null ? new AutoState() : s.auto;
        if (a.resStepsDown > maxStep) a.resStepsDown = maxStep;
        int[] res = ladder.get(Math.max(0, Math.min(maxStep, a.resStepsDown)));
        int fps = a.fpsLimited ? Math.min(baseFps, 30) : baseFps;
        int w = Math.min(res[0], baseW), h = Math.min(res[1], baseH);
        int bitrate = a.lowBitrate ? 1_200_000 : baseBitrate(fps);
        boolean auto = a.lowBitrate || fps < baseFps || w < baseW || h < baseH;

        if (s.injectorMode) {
            // Encoded-frame injector path: ffmpeg/libx264 encodes and WebRTC only packetizes. No WebRTC capture
            // pipeline is created here; the injector video source is (re)started once the injector is attached.
            int prevFps = s.effFps, prevW = s.effW, prevH = s.effH, prevBr = s.effBitrate;
            int iFps = injectorTestMode() ? Math.min(fps, FfmpegInjector.TEST_FPS) : fps;
            int iW = injectorTestMode() ? FfmpegInjector.TEST_W : w;
            int iH = injectorTestMode() ? FfmpegInjector.TEST_H : h;
            int iBr = bitrate;
            // 1.6.4 game mode: WebRTC / zero encoder cap is 30M (target floor 10M) instead of the tier cap.
            int webrtcCap = gameMode ? Math.max(GAME_CAP_BITRATE, iBr) : iBr;
            s.baseFps = baseFps; s.baseW = baseW; s.baseH = baseH;
            s.remoteMode = remote; s.autoActive = auto;
            s.effFps = iFps; s.effW = iW; s.effH = iH; s.effBitrate = iBr;
            s.cfgFps = iFps; s.cfgW = iW; s.cfgH = iH;
            // "force" (a resent quality request) must not restart an already running injector source with the same
            // geometry: that would kill ffmpeg right after it started. Restart only on an actual geometry change,
            // or if the injector is attached but its source is missing and no start is already in flight.
            boolean geometryChanged = iFps != prevFps || iW != prevW || iH != prevH;
            boolean zero = zeroMode();
            boolean missingSource = zero
                ? (s.videoInjector != null && s.zeroSource == null && !s.injectorSourceStarting)
                : (s.videoInjector != null && s.injectorFeed == null && !s.injectorSourceStarting);
            if (geometryChanged || missingSource || iBr != prevBr) {
                try {
                    if (s.sender != null) s.sender.configure(Encoding.builder().maxBitrate(webrtcCap).maxFrameRate(iFps).build())
                        .whenComplete((v, err) -> { if (err != null) log("设置视频编码参数失败: " + err); });
                } catch (Exception e) { log("设置视频编码参数失败: " + e.getMessage()); }
            }
            if (zero) {
                // zero mode: the helper is (pre)started once per session; quality changes are applied at runtime
                // through the ring control block (bitrate / geometry) so the helper is never restarted for them.
                ZeroMftSource z = s.zeroSource;
                if (z != null) {
                    if (iBr != prevBr) z.setBitrate(webrtcCap);
                    if (geometryChanged) { z.setGeometry(iW, iH, iFps); reapplyRegionAfterGeometry(s, z); }
                } else if (!s.injectorSourceStarting) {
                    prestartZeroSource(s); // not started yet (or the previous helper failed): start at current geometry
                }
            }
            log("画质: 注入器模式 输出 " + iFps + "fps 上限 " + iW + "x" + iH + " 码率上限 " + (webrtcCap / 1_000_000.0)
                + "Mbps game=" + gameMode + " 源="
                + (injectorTestMode() ? "ffmpeg-testsrc2-libx264"
                    : zero ? "wgc->vp-nv12->mf-h264-mft (zero)" : "wgc/dxgi-i420->ffmpeg-libx264") + " (injector)");
            sendQualityState(s);
            if (!zero && s.videoInjector != null && (geometryChanged || missingSource)) restartInjectorFeed(s);
            return true;
        }

        boolean geometryChanged = force || fps != s.effFps || w != s.effW || h != s.effH || remote != s.remoteMode
            || (s.capturer == null && s.repeater == null && s.source == null);
        boolean bitrateChanged = bitrate != s.effBitrate;

        s.baseFps = baseFps; s.baseW = baseW; s.baseH = baseH;
        if (!geometryChanged) {
            s.autoActive = auto;
            if (bitrateChanged) {
                s.effBitrate = bitrate;
                try { if (s.sender != null) s.sender.configure(Encoding.builder().maxBitrate(bitrate).maxFrameRate(fps).build())
                .whenComplete((v, err) -> {
                    if (err != null) log("设置视频编码参数失败: " + err);
                    else log("视频编码参数已生效: maxFps=" + fps + " maxBitrate=" + String.format(Locale.ROOT, "%.1f", bitrate / 1e6) + "Mbps");
                }); }
                catch (Exception e) { log("设置视频编码参数失败: " + e.getMessage()); }
                log("自适应画质: 码率上限 " + (bitrate / 1_000_000.0) + "Mbps（输出 " + fps + "fps " + w + "x" + h + "）");
                sendQualityState(s);
            }
            return true;
        }

        try { if (s.dxgi != null) s.dxgi.close(); } catch (Throwable t) { }
        s.dxgi = null;
        try { if (s.capturer != null) s.capturer.close(); } catch (Throwable t) { }
        s.capturer = null;
        try { if (s.repeater != null) s.repeater.close(); } catch (Throwable t) { }
        s.repeater = null;
        try { if (s.source != null) s.source.close(); } catch (Throwable t) { }
        s.source = null;
        s.remoteMode = remote;
        try {
            // Normal console mode: WGC first, then DXGI Desktop Duplication, then GDI/native. RDP/keepalive
            // sessions always use GDI. Any failure falls through to the next backend transparently.
            DxgiScreenCapturer sm = null;
            if (!remote && !s.wgcDisabled && cfg.wgcCaptureEnabled()) {
                try {
                    sm = new DxgiScreenCapturer(s.video, fps, w, h, line -> log(line), true /* WGC */);
                    s.backend = "wgc";
                } catch (Throwable wgcErr) {
                    String wm = wgcErr.getMessage() == null ? "" : wgcErr.getMessage();
                    log("WGC 不可用，尝试 DXGI: " + wm);
                    sm = null;
                    if (!wm.contains("大于目标")) s.wgcDisabled = true;
                }
            }
            if (sm == null && !remote && !s.dxgiDisabled) {
                try {
                    sm = new DxgiScreenCapturer(s.video, fps, w, h, line -> log(line), false /* DXGI */);
                    s.backend = "dxgi";
                } catch (Throwable dxgiErr) {
                    String dm = dxgiErr.getMessage() == null ? "" : dxgiErr.getMessage();
                    log("DXGI 不可用，回退 GDI: " + dm);
                    sm = null;
                    // Resolution-too-large is tier-specific (e.g. 720p on a 1080p panel): retry on a later tier.
                    if (!dm.contains("大于目标")) s.dxgiDisabled = true;
                }
            }
            s.dxgi = sm;
            if (s.dxgi == null) {
                // GDI: scales with StretchBlt, skips unchanged frames and never embeds the mouse pointer.
                try {
                    if (!GdiScreenCapturer.isCaptureAvailable()) {
                        throw new IllegalStateException("BitBlt 预检失败（当前会话可能锁屏/无活动桌面）");
                    }
                    s.capturer = new GdiScreenCapturer(s.video, fps, w, h, line -> log(line));
                    s.backend = "gdi";
                } catch (Throwable gdiErr) {
                    log("GDI 抓屏不可用，回退 native 采集: " + gdiErr.getMessage());
                    List<DesktopSource> screens = RtcRuntime.get().media().devices().screens();
                    if (screens == null || screens.isEmpty()) throw new RuntimeException("没有可采集的屏幕");
                    LocalVideo src = RtcRuntime.get().media().screen(
                        ScreenOptions.screen(screens.get(0)).frameRate(Math.min(120, fps)).maxSize(w, h).build());
                    src.setContentHint(VideoContentHint.TEXT);
                    s.source = src;
                    s.repeater = new ScreenFrameRepeater(src, s.video, fps, line -> log(line));
                    s.backend = "native";
                }
            }
        } catch (Throwable t) {
            log("切换画质失败: " + t.getMessage());
            return false;
        }
        s.effFps = fps; s.effW = w; s.effH = h; s.effBitrate = bitrate;
        s.cfgFps = fps; s.cfgW = w; s.cfgH = h;
        try {
            if (s.sender != null) s.sender.configure(Encoding.builder().maxBitrate(bitrate).maxFrameRate(fps).build())
                .whenComplete((v, err) -> {
                    if (err != null) log("设置视频编码参数失败: " + err);
                    else log("视频编码参数已生效: maxFps=" + fps + " maxBitrate=" + String.format(Locale.ROOT, "%.1f", bitrate / 1e6) + "Mbps");
                });
        } catch (Exception e) { log("设置视频编码参数失败: " + e.getMessage()); }
        s.autoActive = auto;
        log("画质: " + (remote ? "保活/RDP" : "正常模式") + " 输出 " + fps + "fps 上限 " + w + "x" + h + " 码率上限 "
            + (bitrate / 1_000_000.0) + "Mbps 采集=" + s.backend + (auto ? " (自适应降档 " + tierLabel(fps, w, h) + ")" : ""));
        sendQualityState(s);
        if ("gdi".equals(s.backend) && s.connected) scheduleCaptureVerify(s, 2000);
        return true;
    }

    /**
     * One ~2s adaptive decision (pure state update, unit-testable):
     *  - loss > 25%: bitrate cap (~1.2Mbps) + fps <= 30 + 720p floor, held until recovery;
     *  - loss > 15%: fps <= 30 and step resolution down (1080P -> 900P -> 720P);
     *  - loss > 8%: fps <= 30 (if already 30, keep);
     *  - loss < 4% for 10s: undo one layer (bitrate -> resolution step -> fps), never above the user's tier.
     */
    static boolean autoTuneStep(AutoState st, double lossPct, long nowMs, int maxResStep) {
        if (st == null) return false;
        int max = Math.max(0, maxResStep);
        if (st.resStepsDown > max) st.resStepsDown = max;
        if (lossPct > 25.0) {
            st.goodSince = 0;
            boolean changed = !(st.fpsLimited && st.lowBitrate && st.resStepsDown == max);
            st.fpsLimited = true; st.lowBitrate = true; st.resStepsDown = max;
            return changed;
        }
        if (lossPct > 15.0) {
            st.goodSince = 0;
            boolean changed = false;
            if (!st.fpsLimited) { st.fpsLimited = true; changed = true; }
            if (st.resStepsDown < max) { st.resStepsDown++; changed = true; }
            return changed;
        }
        if (lossPct > 8.0) {
            st.goodSince = 0;
            if (!st.fpsLimited) { st.fpsLimited = true; return true; }
            return false;
        }
        if (lossPct < 4.0) {
            if (st.goodSince == 0) { st.goodSince = nowMs; return false; }
            if (nowMs - st.goodSince >= 10_000L) {
                boolean changed = false;
                if (st.lowBitrate) { st.lowBitrate = false; changed = true; }
                else if (st.resStepsDown > 0) { st.resStepsDown--; changed = true; }
                else if (st.fpsLimited) { st.fpsLimited = false; changed = true; }
                st.goodSince = nowMs;
                return changed;
            }
            return false;
        }
        st.goodSince = 0;
        return false;
    }

    /**
     * 1.6.1: default OFF. Loss-driven fps/resolution downgrade (loss > 8% → fps 30, loss > 15% → resolution step,
     * loss > 25% → also low bitrate; recover after 10 s < 4%) was flipping the user's 1080p60 between 60 and 30 fps
     * while watching video (loss spikes around 17% are common on a busy LAN). Bandwidth pressure must not change the
     * user's selected fps/resolution unless they pick another tier; the WebRTC bitrate floor + helper bitrate target
     * handle congestion. (-Dxk.host.autotune=1 re-enables the old loss-driven tuning for experiments; the pure
     * function autoTuneStep is unchanged and still unit-tested.)
     */
    static final boolean HOST_AUTO_TUNE = "1".equals(System.getProperty("xk.host.autotune", "0").trim());

    private void autoTune(Session s, dev.onvoid.webrtc.client.PeerStats stats) {
        if (!HOST_AUTO_TUNE) return;
        if (s == null || s.closed.get() || !s.connected || s.baseW <= 0) return;
        double lossFrac = stats.recentPacketLoss();
        if (lossFrac < 0) lossFrac = stats.packetLoss();
        double lossPct = Math.max(0.0, Math.min(100.0, lossFrac * 100.0));
        long rttMs = stats.roundTripTime() == null ? -1 : stats.roundTripTime().toMillis();
        int maxStep = Math.max(0, resolutionLadder(s.baseW, s.baseH).size() - 1);
        AutoState a = s.auto;
        if (a == null) return;
        boolean changed = autoTuneStep(a, lossPct, System.currentTimeMillis(), maxStep);
        if (!changed) return;
        int beforeF = s.effFps, beforeW = s.effW, beforeH = s.effH, beforeBr = s.effBitrate;
        applyEffectiveQuality(s, false);
        if (beforeF != s.effFps || beforeW != s.effW || beforeH != s.effH || beforeBr != s.effBitrate) {
            log("自适应画质: loss=" + String.format(Locale.ROOT, "%.1f", lossPct) + "% rtt=" + (rttMs >= 0 ? rttMs + "ms" : "--")
                + " -> " + s.effFps + "fps " + s.effW + "x" + s.effH + " " + (s.effBitrate / 1_000_000.0) + "Mbps"
                + (s.autoActive ? " (自动降档)" : " (恢复)"));
        }
    }

    private void handleChannelMessage(Session s, Message msg) {
        try {
            if (!msg.isText()) {
                // Binary DataChannel frames: file-transfer chunks (FSDL from host, FSUL from controller).
                FileShareHost fs = s.fileShare;
                if (fs != null) {
                    byte[] bytes = msg.bytes();
                    if (bytes != null) fs.onBinary(bytes);
                }
                return;
            }
            String text = msg.text();
            if (text == null || text.isEmpty()) return;
            JsonObject m = JsonParser.parseString(text).getAsJsonObject();
            if (m.has("t")) {
                String type = m.get("t").getAsString();
                if (type.startsWith("fs_")) {
                    FileShareHost fs = s.fileShare;
                    if (fs != null) fs.onText(m);
                    return;
                }
                if ("ping".equals(type)) {
                    // Echo the controller's timestamp so it can compute data-channel RTT; old pings without ts still get a plain pong.
                    try {
                        if (s.channel != null) {
                            JsonObject pong = new JsonObject();
                            pong.addProperty("t", "pong");
                            if (m.has("ts") && m.get("ts").isJsonPrimitive()) {
                                try { pong.addProperty("ts", m.get("ts").getAsLong()); }
                                catch (Exception ignore) { pong.addProperty("ts", m.get("ts").getAsString()); }
                            }
                            s.channel.send(pong.toString());
                        }
                    } catch (Exception e) { }
                    return;
                }
                // 1.7.1: per-window rendering — win_get (push now) / win_select (choose window; id 0 = full screen)
                if ("win_get".equals(type)) { pushWinList(s, true); return; }
                if ("win_select".equals(type)) { handleWinSelect(s, m); return; }
                if (type.startsWith("win_")) return; // other win_* are host->controller only
                // File-only sessions accept only ping + fs_* above: never quality/screen/input or injector messages.
                if (s.fileOnly) return;
                if ("hello".equals(type)) return;
                if ("quality".equals(type)) {
                    int fps = m.has("fps") ? m.get("fps").getAsInt() : 30;
                    int w = m.has("width") ? m.get("width").getAsInt() : 1920;
                    int h = m.has("height") ? m.get("height").getAsInt() : 1080;
                    applyUserQuality(s, fps, w, h);
                    return;
                }
                if ("screen".equals(type)) {
                    // 1.7.1: host screen-off feature removed. Answer old controllers with a no-op so they never get
                    // stuck in an "off" state; never touch the monitor.
                    s.screenOff = false;
                    JsonObject r = new JsonObject();
                    r.addProperty("t", "screen_state");
                    r.addProperty("off", false);
                    r.addProperty("ok", false);
                    r.addProperty("err", "该功能已移除");
                    try { if (s.channel != null) s.channel.send(r.toString()); } catch (Exception ignore) { }
                    log("屏幕电源: 请求已忽略（1.7.1 已取消息屏功能）");
                    return;
                }
                if ("region".equals(type)) {
                    handleRegionRequest(s, m);
                    return;
                }
                if (injector != null) {
                    // Region-mode pointer: nx,ny are 0..1 inside the encoded region → full-screen 0..1 for injection
                    // (hostX = region.x + nx*region.w, hostY = region.y + ny*region.h). No relTo/relTo=screen = old full-screen.
                    if ("move".equals(type) && m.has("relTo") && m.get("relTo").isJsonPrimitive()
                        && "region".equalsIgnoreCase(m.get("relTo").getAsString())) {
                        if (s.winHwnd != 0 && s.winActive && s.winW > 0 && s.winH > 0) {
                            // 1.7.1 window mode: nx,ny are 0..1 inside the selected window rect -> full-screen 0..1
                            int sw = primaryScreenSize()[0], sh = primaryScreenSize()[1];
                            m = regionRelMoveToScreen(m, s.winX, s.winY, s.winW, s.winH, sw, sh);
                        } else if (s.region.active) {
                            int[] r = s.region.snapshot();
                            int sw = s.region.screenW > 0 ? s.region.screenW : primaryScreenSize()[0];
                            int sh = s.region.screenH > 0 ? s.region.screenH : primaryScreenSize()[1];
                            m = regionRelMoveToScreen(m, r[0], r[1], r[2], r[3], sw, sh);
                        }
                    }
                    // 1.7.22 (P0-5): while the secure desktop is active (service state OR local session OpenInputDesktop
                    // == Winlogon) input NEVER falls back to the normal-desktop InputInjector. Drop + rate-limited log.
                    boolean secureNow = secureActive || (secureBridge != null && secureBridge.localDesktopSecure());
                    if (secureNow) {
                        SecureDesktopBridge sb = secureBridge;
                        boolean ok = sb != null && sb.isConnected() && sb.isHelperRunning() && sb.sendInput(m);
                        if (!ok) {
                            long nowD = System.nanoTime();
                            if (lastSecureInputDropLogNs == 0 || nowD - lastSecureInputDropLogNs >= 2_000_000_000L) {
                                lastSecureInputDropLogNs = nowD;
                                log("[secure] input dropped during secure desktop (helper/pipe unavailable; not injecting to normal desktop)");
                            }
                        }
                    } else {
                        injector.handle(m);
                    }
                }
            }
        } catch (Exception e) {}
    }

    private void sendChannelJson(Session s, JsonObject j) {
        try { if (s != null && s.channel != null && j != null) s.channel.send(j.toString()); } catch (Throwable ignore) { }
    }


    // ---- 1.7.1 per-window rendering: win_list / win_get / win_select / win_state + helper window capture --------
    private void startWinWatch() {
        try {
            watchdog.schedule(new java.util.TimerTask() {
                @Override public void run() { try { winListTick(); } catch (Throwable ignore) { } }
            }, 1500L, 1000L);
            watchdog.schedule(new java.util.TimerTask() {
                @Override public void run() { try { winTrackTick(); } catch (Throwable ignore) { } }
            }, 600L, 200L);
        } catch (Throwable ignore) { }
    }

    private void winListTick() {
        Session s = session;
        if (s == null || s.closed.get() || !s.connected || s.channel == null) return;
        pushWinList(s, false);
    }

    /** Sends win_list {wins:[{id,idHex,title,app,x,y,w,h,min}],ts} when the list changed (or always when force). */
    private void pushWinList(Session s, boolean force) {
        if (s == null || s.closed.get() || s.channel == null) return;
        try {
            java.util.List<WinInfo> list = enumWindows();
            StringBuilder sig = new StringBuilder();
            for (WinInfo w : list) {
                sig.append(w.hwnd).append(':').append(w.x).append(',').append(w.y).append(',').append(w.w).append(',').append(w.h)
                    .append(':').append(w.title.hashCode()).append(';');
            }
            String sg = sig.toString();
            if (!force && sg.equals(s.lastWinListSig)) return;
            s.lastWinListSig = sg;
            JsonObject j = new JsonObject();
            j.addProperty("t", "win_list");
            JsonArray arr = new JsonArray();
            for (WinInfo w : list) {
                JsonObject o = new JsonObject();
                o.addProperty("id", w.hwnd);
                o.addProperty("idHex", "0x" + Long.toHexString(w.hwnd));
                o.addProperty("title", w.title);
                o.addProperty("app", w.app);
                o.addProperty("x", w.x); o.addProperty("y", w.y); o.addProperty("w", w.w); o.addProperty("h", w.h);
                o.addProperty("min", false);
                arr.add(o);
            }
            j.add("wins", arr);
            j.addProperty("ts", System.currentTimeMillis());
            sendChannelJson(s, j);
            log("[win] list n=" + list.size());
        } catch (Throwable ignore) { }
    }

    /** Sends win_state when anything changed (or always when force). */
    private void sendWinState(Session s, boolean force) {
        if (s == null || s.closed.get() || s.channel == null) return;
        String sig = s.winHwnd + ":" + s.winActive + ":" + s.winMin + ":" + s.winMode + ":" + s.winX + "," + s.winY + "," + s.winW + "," + s.winH + ":" + s.winTitle.hashCode();
        if (!force && sig.equals(s.lastWinStateSig)) return;
        s.lastWinStateSig = sig;
        JsonObject j = new JsonObject();
        j.addProperty("t", "win_state");
        j.addProperty("id", s.winHwnd);
        j.addProperty("title", s.winTitle);
        j.addProperty("x", s.winX); j.addProperty("y", s.winY); j.addProperty("w", s.winW); j.addProperty("h", s.winH);
        j.addProperty("active", s.winHwnd != 0 && !s.winMin);
        j.addProperty("mode", s.winMode);
        j.addProperty("min", s.winMin);
        sendChannelJson(s, j);
        log("[win] state id=0x" + Long.toHexString(s.winHwnd) + " mode=" + s.winMode + " active=" + (s.winHwnd != 0 && !s.winMin)
            + " min=" + s.winMin + " \"" + s.winTitle + "\" " + s.winX + "," + s.winY + "," + s.winW + "x" + s.winH);
    }

    /** win_select {id}: 0 = back to full screen; otherwise select a window (clears region mode, brings it to foreground). */
    private void handleWinSelect(Session s, JsonObject m) {
        long id = 0;
        try { if (m.has("id")) id = m.get("id").getAsLong(); } catch (Throwable ignore) { }
        if (id == 0) {
            s.winHwnd = 0; s.winActive = false; s.winMin = false; s.winMode = "full"; s.winTitle = "";
            s.winX = s.winY = s.winW = s.winH = 0;
            try { if (s.zeroSource != null) s.zeroSource.setRegion(0, 0, 0, 0); } catch (Throwable ignore) { }
            try { s.region.clear(); } catch (Throwable ignore) { }
            sendWinState(s, true);
            restartZeroForWindow(s);
            log("[win] select 0 -> mode=full");
            return;
        }
        WinInfo wi = findWindow(id);
        if (wi == null) {
            log("[win] select 0x" + Long.toHexString(id) + " not found (ignored)");
            sendWinState(s, true);
            return;
        }
        // window mode and region mode are mutually exclusive: a win_select clears region mode
        try { if (s.zeroSource != null) s.zeroSource.setRegion(0, 0, 0, 0); } catch (Throwable ignore) { }
        try { s.region.clear(); } catch (Throwable ignore) { }
        s.winHwnd = id; s.winTitle = wi.title;
        s.winX = wi.x; s.winY = wi.y; s.winW = wi.w; s.winH = wi.h;
        s.winMin = wi.min; s.winActive = !wi.min; s.winMode = "window";
        s.lastWinStateSig = "";
        try {
            loadWinNative();
            if (U32WIN != null) {
                try { U32WIN.AllowSetForegroundWindow(-1); } catch (Throwable ignore) { }
                U32WIN.SetForegroundWindow(new Pointer(id));
            }
        } catch (Throwable ignore) { }
        sendWinState(s, true);
        restartZeroForWindow(s);
        log("[win] select 0x" + Long.toHexString(id) + " \"" + wi.title + "\" -> mode=window (helper window capture; fallback rect)");
    }

    /** Restarts the zero helper for the current window mode (winHwnd != 0 -> --window <hwnd>, 0 -> monitor capture). */
    private void restartZeroForWindow(Session s) {
        if (s == null || s.closed.get()) return;
        if (!zeroMode()) {
            log("[win] zero 编码未启用（encoderMode=" + System.getProperty("xk.encoder.mode", "") + "）→ 窗口抓取仅对 zero 管线生效");
            return;
        }
        // plan A: 安全桌面期间不启 WGC（helper AU 主源），窗口选择/切回延后到退出 secure
        if (secureActive && secureHelperPrimary) { log("[win] secure desktop active -> zero helper not started (helper AU primary)"); return; }
        try { startZeroSource(s, s.winHwnd != 0 ? ("win=0x" + Long.toHexString(s.winHwnd)) : "win=full"); } catch (Throwable ignore) { }
    }

    /** Every 200 ms while a window is selected: track rect/minimized/close, update win_state and the fallback region. */
    private void winTrackTick() {
        Session s = session;
        if (s == null || s.closed.get() || !s.connected) return;
        if (s.winHwnd == 0) return;
        WinInfo wi = findWindow(s.winHwnd);
        if (wi == null) {
            log("[win] window closed -> mode=full");
            s.winHwnd = 0; s.winActive = false; s.winMin = false; s.winMode = "full"; s.winTitle = "";
            s.winX = s.winY = s.winW = s.winH = 0;
            sendWinState(s, true);
            restartZeroForWindow(s);
            return;
        }
        boolean wasMin = s.winMin;
        s.winTitle = wi.title; s.winX = wi.x; s.winY = wi.y; s.winW = wi.w; s.winH = wi.h;
        s.winMin = wi.min; s.winActive = !wi.min;
        ZeroMftSource z = s.zeroSource;
        if (wi.min) {
            // minimized: keep the last picture (helper keepalive at 12 fps); win_state min:true tells the controller to grey out
            sendWinState(s, false);
            return;
        }
        if (wasMin && !wi.min) {
            s.winMode = "window";
            log("[win] window restored -> restart window capture");
            sendWinState(s, true);
            restartZeroForWindow(s);
            return;
        }
        boolean helperWin = z != null && z.helperWinCapture();
        if (z != null) {
            if (helperWin) {
                s.winMode = "window";
            } else {
                s.winMode = "rect";
                // fallback plan A: monitor capture + region = window rect (updated as the window moves/resizes)
                try { z.setRegion(wi.x, wi.y, wi.w, wi.h); } catch (Throwable ignore) { }
            }
        }
        sendWinState(s, false);
    }

    private void addIceServers(PeerOptions.Builder ob) {
        if (cfg.iceServers == null) return;
        for (Config.Ice i : cfg.iceServers) {
            if (i.urls == null) continue;
            for (String u : i.urls) {
                if (u == null || u.isEmpty()) continue;
                if (i.username != null && !i.username.isEmpty())
                    ob.iceServer(u, i.username, i.password == null ? "" : i.password);
                else ob.iceServer(u);
            }
        }
    }

    // ------------------------------------------------------------------ partial-region encoding (1.5.21)

    /**
     * Per-session region state + request validation/clamp (host primary-screen pixels). In zero mode the helper
     * encodes exactly this rectangle 1:1 (encoded output size == region size); the host screen resolution never
     * changes. Controller input carrying "relTo":"region" maps nx,ny in 0..1 inside this rect:
     * hostX = x + nx*w, hostY = y + ny*h (converted to full-screen 0..1 for SendInput/Robot).
     */
    static final class RegionState {
        static final int MIN_SIZE = 64;
        volatile int x, y, w, h; // w==0 && h==0 → full screen
        volatile boolean active;
        volatile int screenW, screenH;
        volatile String lastText = "full";

        interface Applier { void apply(int x, int y, int w, int h); }

        synchronized void clear() { x = y = w = h = 0; active = false; lastText = "full"; }
        synchronized int[] snapshot() { return new int[] { x, y, w, h, active ? 1 : 0 }; }

        /** Handles a {"t":"region","x","y","w","h"} request; returns the region_state JSON reply. */
        synchronized String handle(JsonObject m, int sw, int sh, int capsW, int capsH, boolean supported, Applier applier) {
            screenW = sw; screenH = sh;
            if (sw <= 0 || sh <= 0) return stateJson("还没有获取到屏幕尺寸");
            int rx = gi(m, "x", 0), ry = gi(m, "y", 0), rw = gi(m, "w", 0), rh = gi(m, "h", 0);
            boolean fullReq = rw <= 0 || rh <= 0 || (rx == 0 && ry == 0 && rw >= sw && rh >= sh);
            if (fullReq) return deactivate("", applier);
            if (!supported) {
                boolean was = active;
                x = y = w = h = 0; active = false; lastText = "full";
                if (was && applier != null) { try { applier.apply(0, 0, 0, 0); } catch (Throwable ignore) { } }
                return stateJson("当前画面模式不支持局部区域");
            }
            if (rx >= sw || ry >= sh || rx + rw <= 0 || ry + rh <= 0) return stateJson("区域超出屏幕范围");
            int nx = Math.max(0, Math.min(sw - 2, rx));
            int ny = Math.max(0, Math.min(sh - 2, ry));
            int nw = Math.min(rw - (nx - rx), sw - nx);
            int nh = Math.min(rh - (ny - ry), sh - ny);
            int cw = capsW > 0 ? Math.min(capsW, sw) : sw;
            int ch = capsH > 0 ? Math.min(capsH, sh) : sh;
            if (nw > cw) nw = cw;
            if (nh > ch) nh = ch;
            nx &= ~1; ny &= ~1; nw &= ~1; nh &= ~1; // helper crops 1:1 with even alignment → state == encoded size
            nx = Math.max(0, Math.min(nx, sw - 2)); ny = Math.max(0, Math.min(ny, sh - 2));
            nw = Math.min(nw, sw - nx); nh = Math.min(nh, sh - ny);
            if (nw < MIN_SIZE || nh < MIN_SIZE) return stateJson("区域太小（至少 " + MIN_SIZE + "×" + MIN_SIZE + "）");
            if (nx == 0 && ny == 0 && nw >= sw && nh >= sh) return deactivate("", applier);
            x = nx; y = ny; w = nw; h = nh; active = true;
            lastText = x + "," + y + "," + w + "x" + h;
            try { applier.apply(x, y, w, h); } catch (Throwable ignore) { }
            return stateJson("");
        }

        private String deactivate(String err, Applier applier) {
            boolean was = active;
            x = y = w = h = 0; active = false; lastText = "full";
            if (was && applier != null) { try { applier.apply(0, 0, 0, 0); } catch (Throwable ignore) { } }
            return stateJson(err);
        }

        /** Re-clamps the active region after a screen-size / quality-geometry change; returns whether still active. */
        synchronized boolean reclamp(int sw, int sh, int capsW, int capsH) {
            screenW = sw; screenH = sh;
            if (!active || sw <= 0 || sh <= 0) return false;
            int cw = capsW > 0 ? Math.min(capsW, sw) : sw, ch = capsH > 0 ? Math.min(capsH, sh) : sh;
            int nx = Math.max(0, Math.min(x, sw - 2)), ny = Math.max(0, Math.min(y, sh - 2));
            int nw = Math.min(w, Math.min(sw - nx, cw)), nh = Math.min(h, Math.min(sh - ny, ch));
            nx &= ~1; ny &= ~1; nw &= ~1; nh &= ~1;
            nx = Math.max(0, Math.min(nx, sw - 2)); ny = Math.max(0, Math.min(ny, sh - 2));
            nw = Math.min(nw, sw - nx); nh = Math.min(nh, sh - ny);
            if (nw < MIN_SIZE || nh < MIN_SIZE || (nx == 0 && ny == 0 && nw >= sw && nh >= sh)) {
                x = y = w = h = 0; active = false; lastText = "full";
                return false;
            }
            x = nx; y = ny; w = nw; h = nh; lastText = x + "," + y + "," + w + "x" + h;
            return true;
        }

        /** Maps a controller point (nx,ny in 0..1 relative to this region) to full-screen 0..1 coordinates. */
        double[] toScreenNorm(double nx, double ny) {
            int sw = screenW, sh = screenH;
            if (!active || sw <= 0 || sh <= 0) return new double[] { clamp01d(nx), clamp01d(ny) };
            double fx = (x + clamp01d(nx) * w) / (double) sw;
            double fy = (y + clamp01d(ny) * h) / (double) sh;
            return new double[] { clamp01d(fx), clamp01d(fy) };
        }

        synchronized String stateJson(String err) {
            JsonObject o = new JsonObject();
            o.addProperty("t", "region_state");
            o.addProperty("x", active ? x : 0); o.addProperty("y", active ? y : 0);
            o.addProperty("w", active ? w : 0); o.addProperty("h", active ? h : 0);
            o.addProperty("active", active);
            if (err != null && !err.isEmpty()) o.addProperty("err", err);
            return o.toString();
        }

        private static int gi(JsonObject m, String k, int def) {
            try { return m.has(k) && m.get(k).isJsonPrimitive() ? m.get(k).getAsInt() : def; } catch (Exception e) { return def; }
        }
    }

    static double clamp01d(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    private static volatile int[] screenOverrideForTest = null;
    /** ui-smoke seam: fake primary-screen size for region clamp/input-mapping tests (no real display needed). */
    static void setScreenSizeForTest(int w, int h) { screenOverrideForTest = (w > 0 && h > 0) ? new int[] { w, h } : null; }

    static int[] primaryScreenSize() {
        int[] ov = screenOverrideForTest;
        if (ov != null) return new int[] { ov[0], ov[1] };
        try {
            int[] sm = DpiAwareness.systemMetrics();
            if (sm != null && sm.length >= 2 && sm[0] > 0 && sm[1] > 0) return new int[] { sm[0], sm[1] };
        } catch (Throwable ignore) { }
        try {
            Rectangle b = ScreenCapture.screenBounds();
            if (b != null && b.width > 0 && b.height > 0) return new int[] { b.width, b.height };
        } catch (Throwable ignore) { }
        return new int[] { 1920, 1080 };
    }

    private void handleRegionRequest(Session s, JsonObject m) {
        if (s.winHwnd != 0) {
            // 1.7.1: window mode and region mode are mutually exclusive — a region request clears the window mode.
            s.winHwnd = 0; s.winActive = false; s.winMin = false; s.winTitle = "";
            s.winX = s.winY = s.winW = s.winH = 0; s.winMode = "full";
            sendWinState(s, true);
            restartZeroForWindow(s);
            log("[win] cleared by region request");
        }
        int[] sc = primaryScreenSize();
        int cw = s.effW > 0 ? s.effW : sc[0], ch = s.effH > 0 ? s.effH : sc[1];
        boolean zero = zeroMode();
        s.region.screenW = sc[0]; s.region.screenH = sc[1];
        String reply = s.region.handle(m, sc[0], sc[1], cw, ch, zero, (x, y, w, h) -> {
            ZeroMftSource z = s.zeroSource;
            if (z != null) { try { z.setRegion(x, y, w, h); } catch (Throwable t) { log("局部区域: setRegion 失败: " + t); } }
        });
        if (s.channel != null) { try { s.channel.send(reply); } catch (Exception ignore) { } }
        log("局部区域: " + (zero ? "" : "当前编码模式（" + (s.injectorMode ? "injector" : "native") + "）不支持裁剪，保持全屏；")
            + "state=" + reply);
    }

    /** Re-clamps and re-applies the region after quality geometry changed (zero helper drops region if it doesn't fit). */
    private void reapplyRegionAfterGeometry(Session s, ZeroMftSource z) {
        if (s == null || z == null || !s.region.active) return;
        int[] sc = primaryScreenSize();
        int cw = s.effW > 0 ? s.effW : sc[0], ch = s.effH > 0 ? s.effH : sc[1];
        s.region.screenW = sc[0]; s.region.screenH = sc[1];
        boolean still = s.region.reclamp(sc[0], sc[1], cw, ch);
        int[] r = s.region.snapshot();
        try { z.setRegion(r[4] == 1 ? r[0] : 0, r[4] == 1 ? r[1] : 0, r[4] == 1 ? r[2] : 0, r[4] == 1 ? r[3] : 0); } catch (Throwable ignore) { }
        sendRegionState(s, s.region.stateJson(still ? "" : "分辨率变化，区域已取消"));
        log("局部区域: 画质变化后重新下发 " + s.region.lastText + " (上限 " + cw + "x" + ch + ")");
    }

    private static void sendRegionState(Session s, String json) {
        if (s == null || s.channel == null || json == null) return;
        try { s.channel.send(json); } catch (Throwable ignore) { }
    }

    /** Detects primary-screen size changes (cursor timer already polls GetSystemMetrics) and re-clamps an active region. */
    private void checkRegionScreenChange(Session s, int sw, int sh) {
        if (s == null || sw <= 0 || sh <= 0) return;
        if (s.region.screenW == sw && s.region.screenH == sh) return;
        boolean was = s.region.active;
        s.region.screenW = sw; s.region.screenH = sh;
        if (!was) return;
        int cw = s.effW > 0 ? s.effW : sw, ch = s.effH > 0 ? s.effH : sh;
        boolean still = s.region.reclamp(sw, sh, cw, ch);
        int[] r = s.region.snapshot();
        ZeroMftSource z = s.zeroSource;
        if (z != null) { try { z.setRegion(r[4] == 1 ? r[0] : 0, r[4] == 1 ? r[1] : 0, r[4] == 1 ? r[2] : 0, r[4] == 1 ? r[3] : 0); } catch (Throwable ignore) { } }
        sendRegionState(s, s.region.stateJson(still ? "" : "屏幕变化，区域已取消"));
        log("局部区域: 屏幕变化为 " + sw + "x" + sh + "，已重新 clamp → " + s.region.lastText);
    }

    /** Converts a {"t":"move","x","y","relTo":"region"} controller message to full-screen 0..1 for InputInjector. */
    static JsonObject regionRelMoveToScreen(JsonObject m, int rx, int ry, int rw, int rh, int sw, int sh) {
        try {
            double nx = m.has("x") ? m.get("x").getAsDouble() : 0, ny = m.has("y") ? m.get("y").getAsDouble() : 0;
            nx = clamp01d(nx); ny = clamp01d(ny);
            double fx = (rw > 0 && sw > 0) ? (rx + nx * rw) / (double) sw : nx;
            double fy = (rh > 0 && sh > 0) ? (ry + ny * rh) / (double) sh : ny;
            JsonObject o = m.deepCopy();
            o.addProperty("x", clamp01d(fx)); o.addProperty("y", clamp01d(fy));
            o.remove("relTo");
            return o;
        } catch (Exception e) { return m; }
    }

    // ------------------------------------------------------------------ cursor channel

    /** Current cursor [x, y, screenW, screenH, visible] in primary-screen pixels; null if unavailable. */
    private int[] currentCursor() {
        // 1.7.38: secure 期间（helper 主源）用 helper 上报的 Winlogon 光标，而不是 Default 桌面的 GetCursorInfo
        if (secureActive && secureHelperPrimary && secureCurValid) {
            return new int[] { secureCurX, secureCurY, secureCurSw, secureCurSh, secureCurV ? 1 : 0 };
        }
        if (CURSOR32 != null) {
            try {
                CursorInfo ci = new CursorInfo();
                ci.cbSize = ci.size();
                ci.ptScreenPos = new CursorPoint();
                if (CURSOR32.GetCursorInfo(ci) && ci.ptScreenPos != null) {
                    int sw = CURSOR32.GetSystemMetrics(0), sh = CURSOR32.GetSystemMetrics(1);
                    if (sw > 0 && sh > 0) {
                        return new int[] { ci.ptScreenPos.x, ci.ptScreenPos.y, sw, sh, (ci.flags & 0x0001) != 0 ? 1 : 0 };
                    }
                }
            } catch (Throwable ignore) { }
        }
        try {
            java.awt.PointerInfo pi = java.awt.MouseInfo.getPointerInfo();
            if (pi == null) return null;
            java.awt.Point p = pi.getLocation();
            java.awt.Rectangle b = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
            if (b.width <= 0 || b.height <= 0) return null;
            return new int[] { p.x - b.x, p.y - b.y, b.width, b.height, 1 };
        } catch (Throwable t) {
            return null;
        }
    }

    private void startCursorSender(final Session s) {
        if (s == null || s.cursorTask != null || s.closed.get()) return;
        s.cursorTask = new java.util.TimerTask() {
            @Override public void run() {
                if (s.closed.get() || !s.connected) return;
                try { sendCursorIfChanged(s); } catch (Throwable ignore) { }
            }
        };
        try { watchdog.scheduleAtFixedRate(s.cursorTask, 0, 33); } catch (Throwable ignore) { }
    }

    /** Sends {"t":"cursor","x","y","sw","sh","v"} at ~30Hz, only when the position/visibility/screen changed. */
    private void sendCursorIfChanged(Session s) {
        DataChannel ch = s.channel;
        if (ch == null) return;
        int[] c = currentCursor();
        if (c == null) return;
        int x = c[0], y = c[1], sw = c[2], sh = c[3];
        boolean v = c[4] != 0;
        // Resolution change detection (same 33ms tick): re-clamp an active region and notify the controller.
        try { checkRegionScreenChange(s, sw, sh); } catch (Throwable ignore) { }
        if (s.cursorSentOnce && x == s.lastCursorX && y == s.lastCursorY && sw == s.lastCursorSw
            && sh == s.lastCursorSh && v == s.lastCursorVisible) return;
        JsonObject o = new JsonObject();
        o.addProperty("t", "cursor");
        o.addProperty("x", x);
        o.addProperty("y", y);
        o.addProperty("sw", sw);
        o.addProperty("sh", sh);
        o.addProperty("v", v);
        if (secureActive) { o.addProperty("secure", true); }   // 1.7.22 (P1-20): tell a newly connected phone we are on the secure desktop
        try {
            ch.send(o.toString());
            s.lastCursorX = x; s.lastCursorY = y; s.lastCursorSw = sw; s.lastCursorSh = sh;
            s.lastCursorVisible = v; s.cursorSentOnce = true;
        } catch (Throwable ignore) { }
    }

    /** JSON sent on the data channel when capture turns out to be impossible after the peer connected. */
    static String noScreenPayload(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "no_screen");
        o.addProperty("msg", msg == null || msg.isEmpty() ? "电脑已锁屏或会话已断开" : msg);
        return o.toString();
    }

    /**
     * First-frame verification: 2s after CONNECTED (or after a capture recreation) a GDI capturer that has not
     * pushed any frame (or keeps erroring) means the desktop is actually not capturable. Notify the controller
     * via the data channel and terminate this session so it can downgrade into RDP.
     */
    private void scheduleCaptureVerify(final Session s, long delayMs) {
        final GdiScreenCapturer cap = s == null ? null : s.capturer;
        if (cap == null || s.closed.get()) return;
        try {
            watchdog.schedule(new java.util.TimerTask() {
                @Override public void run() {
                    if (session != s || s.closed.get() || !s.connected || s.capturer != cap) return;
                    long pushed = cap.pushedFrames();
                    long errors = cap.errorCount();
                    if (pushed == 0 || (errors > 30 && pushed < 5)) {
                        if (secureActive) { log("[secure] capture verify skipped during secure desktop"); return; }
                        lateNoScreen(s, "电脑已锁屏或会话已断开");
                    }
                }
            }, Math.max(300L, delayMs));
        } catch (Throwable ignore) { }
    }

    private void lateNoScreen(final Session s, final String msg) {
        if (s == null || session != s || s.closed.get()) return;
        if (secureActive) { log("[secure] lateNoScreen skipped during secure desktop: " + msg); return; }
        try { if (s.channel != null) s.channel.send(noScreenPayload(msg)); } catch (Throwable ignore) { }
        log("不可采集: " + msg + "（首帧验证失败），已发送数据通道 no_screen 并结束会话");
        try {
            watchdog.schedule(new java.util.TimerTask() {
                @Override public void run() { if (session == s) closeSession(msg); }
            }, 250L);
        } catch (Throwable t) {
            closeSession(msg);
        }
    }

    // ------------------------------------------------------------------ encoded H.264 injector

    /**
     * Takes the video sender over from the (empty) CustomVideo track: on the peer's control executor replaceTrack(null)
     * and createEncodedVideoFrameInjector(), then keep the returned injector in the session. The injector accepts
     * injectFrame() from any thread, so the ffmpeg source runs on its own thread after this callback returned.
     */
    private void startInjectorIfNeeded(final Session s) {
        if (s == null || s.closed.get() || s.injectorAttaching || s.videoInjector != null) return;
        if (!s.injectorMode && !secureActive) return;
        final Peer peer = s.peer;
        if (peer == null) return;
        s.injectorAttaching = true;
        peer.withNative(pc -> {
            RTCRtpSender target = null;
            RTCRtpSender[] senders = pc.getSenders();
            StringBuilder diag = new StringBuilder("senders=").append(senders == null ? 0 : senders.length);
            if (senders != null) {
                for (RTCRtpSender snd : senders) {
                    if (snd == null) continue;
                    MediaStreamTrack tr = null;
                    String kind = "";
                    try { tr = snd.getTrack(); if (tr != null) kind = tr.getKind(); } catch (Throwable t) { diag.append(" trackErr=").append(t); }
                    if (target == null && tr != null && "video".equalsIgnoreCase(kind)) {
                        target = snd;
                        log("注入器: 选中视频 sender " + snd.getId() + " (track=" + (tr == null ? "null" : tr.getId()) + ")");
                    } else {
                        if (tr != null) { try { tr.dispose(); } catch (Throwable ignore) { } }
                        try { snd.dispose(); } catch (Throwable ignore) { }
                    }
                }
            }
            if (target == null) throw new IllegalStateException("未找到带视频轨的 sender (" + diag + ")");
            target.replaceTrack(null);
            RTCEncodedVideoFrameInjector inj = target.createEncodedVideoFrameInjector(new RTCEncodedVideoFrameInjectorObserver() {
                @Override public void onKeyFrameRequest() { // 1.7.10: WebRTC receiver PLI -> PLI-class key request

                    s.injectorKeyRequests.incrementAndGet();
                    // 1.7.22 (P1-18): during the secure desktop route PLI to the Winlogon helper (force keyframe)
                    if (secureActive && secureBridge != null) { try { secureBridge.requestKeyframe(); } catch (Throwable ignore) { } }
                    ZeroMftSource z = s.zeroSource;
                    if (z != null && !(secureActive && secureHelperPrimary)) z.requestKeyFramePli();
                    FfmpegInjector feed = s.injectorFeed;
                    if (feed != null) feed.requestKeyFrame();
                }
                @Override public void onBitrateChange(int allocatedBitrate, int availableOutgoingBitrate) {
                    log("注入器: 码率分配 allocated=" + allocatedBitrate + "bps available=" + availableOutgoingBitrate + "bps");
                    ZeroMftSource z = s.zeroSource;
                    if (z != null && allocatedBitrate > 0) z.setBitrate(allocatedBitrate);
                }
            });
            try { target.dispose(); } catch (Throwable ignore) { }
            return inj;
        }).whenComplete((inj, err) -> {
            s.injectorAttaching = false;
            if (err != null) {
                Throwable c = err.getCause() != null ? err.getCause() : err;
                log("注入器创建失败: " + c);
                return;
            }
            if (s.closed.get() || session != s) { try { inj.dispose(); } catch (Throwable ignore) { } return; }
            s.videoInjector = inj;
            s.injectorAttached = true;
            log("注入器已创建并接管视频发送 (mode=" + (injectorTestMode() ? "test" : zeroMode() ? "zero" : "capture") + ")");
            if (secureActive) {
                log("[secure] injector ready (created)");
                try { if (secureBridge != null) secureBridge.requestKeyframe(); } catch (Throwable ignore) { }
            }
            if (zeroMode()) {
                // encoderMode=zero: attach the already pre-started helper (started when the pairing was accepted, so
                // signaling/ICE overlapped its start-up). Geometry/bitrate changes are runtime control-block writes.
                ZeroMftSource z = s.zeroSource;
                if (z != null) {
                    if (s.effW > 0) { z.setGeometry(s.effW, s.effH, s.effFps); reapplyRegionAfterGeometry(s, z); }
                    if (s.effBitrate > 0) z.setBitrate(s.effBitrate);
                    z.attachInjector(inj);
                    log("注入器模式(zero): 复用预启动 helper " + z.requestedWidth() + "x" + z.requestedHeight() + "@" + z.requestedFps());
                } else if (!s.injectorSourceStarting && !secureActive) {
                    startZeroSource(s, "zero-start"); // pre-start never happened (or failed): start now, injector exists
                }
                return;
            }
            if (secureActive) {
                log("[secure] injector ready (created); normal feed deferred until unlock");
                return;
            }
            // The source is normally already pre-started before CONNECTED (its ffmpeg process may still be starting
            // on the injector-prestart thread, which attaches the injector itself once the process exists).
            FfmpegInjector pre = s.injectorFeed;
            if (pre != null) {
                if (injectorSourceMatches(s)) pre.attachInjector(inj, injectorTestMode() ? injectorTestMs() : 0L);
                else restartInjectorFeed(s); // geometry changed between pre-start and attach
            } else if (!s.injectorSourceStarting) {
                restartInjectorFeed(s);      // pre-start failed or was never requested: start now
            }
        });
    }

    private static long injectorTestMs() { return Math.max(500L, Long.getLong("xk.injector.test.seconds", 3L) * 1000L); }

    private static int injectorSrcW(Session s) { return injectorTestMode() ? FfmpegInjector.TEST_W : (s.effW > 0 ? s.effW : 1280); }
    private static int injectorSrcH(Session s) { return injectorTestMode() ? FfmpegInjector.TEST_H : (s.effH > 0 ? s.effH : 720); }
    private static int injectorSrcFps(Session s) { return injectorTestMode() ? FfmpegInjector.TEST_FPS : (s.effFps > 0 ? s.effFps : 30); }

    private static boolean injectorSourceMatches(Session s) {
        return s.injectorSrcW == injectorSrcW(s) && s.injectorSrcH == injectorSrcH(s) && s.injectorSrcFps == injectorSrcFps(s);
    }

    /**
     * Starts the ffmpeg source (and, in capture mode, the WGC/DXGI helper) right after the pairing was accepted,
     * before the peer is CONNECTED. On this machine the first CreateProcessW of ffmpeg takes ~4-5s; pre-starting
     * overlaps that with signaling/ICE. Nothing is injected until the injector exists and attachInjector() is called.
     */
    private void prestartInjectorSource(final Session s) {
        if (s == null || s.closed.get() || !s.injectorMode) return;
        if (s.injectorSourceStarting || s.injectorFeed != null) return;
        s.injectorSourceStarting = true;
        final long gen = s.injectorGen.incrementAndGet();
        final int w = injectorSrcW(s), h = injectorSrcH(s), fps = injectorSrcFps(s);
        Thread starter = new Thread(() -> {
            try {
                FfmpegInjector feed = injectorTestMode()
                    ? FfmpegInjector.testPattern(null, 0L, line -> log(line))
                    : FfmpegInjector.rawInput(null, w, h, fps, line -> log(line));
                if (gen != s.injectorGen.get() || s.closed.get()) { feed.close(); return; }
                s.injectorSrcW = w; s.injectorSrcH = h; s.injectorSrcFps = fps;
                s.injectorFeed = feed;
                if (!injectorTestMode()) startInjectorCapture(s, feed, w, h, fps);
                RTCEncodedVideoFrameInjector inj = s.videoInjector;
                if (inj != null && gen == s.injectorGen.get() && !s.closed.get()) {
                    feed.attachInjector(inj, injectorTestMode() ? injectorTestMs() : 0L);
                }
            } catch (Throwable t) {
                log("注入器视频源预启动失败: " + t.getMessage());
            } finally {
                s.injectorSourceStarting = false;
            }
        }, "injector-prestart");
        starter.setDaemon(true);
        starter.start();
    }

    /** (Re)starts the ffmpeg source for the current effective geometry (test pattern, or WGC I420 -> ffmpeg). */
    private void restartInjectorFeed(final Session s) {
        if (s == null || s.closed.get()) return;
        final RTCEncodedVideoFrameInjector inj = s.videoInjector;
        if (inj == null) return;
        // The ffmpeg/helper processes are created on a dedicated thread: CreateProcessW stalled for ~5s on the
        // WebRTC event thread on this machine, and a slow source start must not hold up peer events.
        final long gen = s.injectorGen.incrementAndGet();
        s.injectorSourceStarting = true;
        final FfmpegInjector old = s.injectorFeed;
        s.injectorFeed = null;
        final DxgiScreenCapturer oldCap = s.dxgi;
        s.dxgi = null;
        final int w = injectorSrcW(s), h = injectorSrcH(s), fps = injectorSrcFps(s);
        Thread starter = new Thread(() -> {
            if (old != null) { try { old.close(); } catch (Throwable ignore) { } }
            if (oldCap != null) { try { oldCap.close(); } catch (Throwable ignore) { } }
            try {
                if (gen != s.injectorGen.get() || s.closed.get()) return;
                if (injectorTestMode()) {
                    FfmpegInjector feed = FfmpegInjector.testPattern(inj, injectorTestMs(), line -> log(line));
                    if (gen != s.injectorGen.get() || s.closed.get()) { feed.close(); return; }
                    s.injectorSrcW = w; s.injectorSrcH = h; s.injectorSrcFps = fps;
                    s.backend = "injector-test";
                    s.injectorFeed = feed;
                } else {
                    FfmpegInjector feed = FfmpegInjector.rawInput(inj, w, h, fps, line -> log(line));
                    if (gen != s.injectorGen.get() || s.closed.get()) { feed.close(); return; }
                    s.injectorSrcW = w; s.injectorSrcH = h; s.injectorSrcFps = fps;
                    s.injectorFeed = feed;
                    startInjectorCapture(s, feed, w, h, fps);
                }
            } catch (Throwable t) {
                log("注入器视频源启动失败: " + t.getMessage());
            } finally {
                s.injectorSourceStarting = false;
            }
        }, "injector-start");
        starter.setDaemon(true);
        starter.start();
    }

    /**
     * encoderMode=zero: starts wgc_mft_capture.exe (WGC -> D3D11 VideoProcessor NV12 -> MF hardware H.264 MFT -> AU
     * ring) in the background. Called as soon as the pairing is accepted (before CONNECTED) so the helper start-up
     * overlaps signaling/ICE; quality changes are applied at runtime through the ring control block
     * (ZeroMftSource.setGeometry/setBitrate), never by restarting the helper. The injector is attached later
     * (startInjectorIfNeeded) or right away when it already exists.
     */
    private void prestartZeroSource(final Session s) {
        if (s == null || s.closed.get() || s.zeroSource != null || s.injectorSourceStarting) return;
        // plan A: 安全桌面期间不启 WGC 抓安全桌面（helper AU 主源）；退出 secure 后由 secure-exit 分支启动
        if (secureActive && secureHelperPrimary) return;
        startZeroSource(s, "zero-prestart");
    }

    private void startZeroSource(final Session s, final String why) {
        if (s == null || s.closed.get()) return;
        // 1.7.29: zeroSource is allowed (and primary) during the secure desktop when the host is elevated.
        final long gen = s.injectorGen.incrementAndGet();
        s.injectorSourceStarting = true;
        final ZeroMftSource old = s.zeroSource;
        s.zeroSource = null;
        // 1.7.33: during secure/stall/exit restarts keep the OLD zeroSource (it keeps repeating its last good frame)
        // attached as a placeholder until the NEW source has injected its first frame -> no gap/black switch.
        final boolean holdOld = why != null && (why.contains("secure-restart") || why.contains("stall") || why.contains("secure-exit"));
        Thread starter = new Thread(() -> {
            if (old != null && !holdOld) { try { old.close(); } catch (Throwable ignore) { } }
            try {
                if (gen != s.injectorGen.get() || s.closed.get()) return;
                final int w = injectorSrcW(s), h = injectorSrcH(s), fps = injectorSrcFps(s);
                final int br = s.effBitrate > 0 ? s.effBitrate : 4_000_000;
                final long winArg = s.winHwnd; // 1.7.1: window capture (--window <hwnd>) or 0 = monitor capture
                ZeroMftSource src = new ZeroMftSource(w, h, fps, br, line -> { log(line); noteZeroStat(s, line); }, winArg);
                if (gen != s.injectorGen.get() || s.closed.get()) { src.close(); return; }
                s.injectorSrcW = w; s.injectorSrcH = h; s.injectorSrcFps = fps;
                s.zeroSource = src;
                s.zeroIn = -1; s.zeroInChangeNs = System.nanoTime();   // 1.7.31: fresh stall clock for the new WGC session
                s.zeroStartNs = System.nanoTime();                     // 1.7.32: watchdog cooldown after every (re)start
                s.backend = "wgc-mft-zero";
                // 1.6.4: a new helper starts in normal mode; apply the current game mode immediately.
                try { src.setGameMode(gameMode); } catch (Throwable ignore) { }
                // keep the zero source configuration when it restarts mid-session.
                // 1.5.24: apply the current route hint immediately at session start / helper restart so a direct LAN
                // path gets the 8M/12M floor right away; the stats callback then keeps it in sync when the route changes.
                try { src.setDirectRoute(s.directRoute); } catch (Throwable ignore) { }
                log("[zero] direct route -> " + s.directRoute + "（zero 启动；按" + (s.lan ? "局域网直连" : "当前路由状态") + "预估，候选对确认后自动更新）");
                // geometry / bitrate may have changed while the helper was being spawned: request it at runtime
                int cw = s.effW > 0 ? s.effW : w, ch = s.effH > 0 ? s.effH : h, cf = s.effFps > 0 ? s.effFps : fps;
                if (cw != w || ch != h || cf != fps) {
                    src.setGeometry(cw, ch, cf);
                    log("注入器模式(zero): 启动期间画质变为 " + cw + "x" + ch + "@" + cf + "，运行时切换（不重启 helper）");
                }
                if (s.effBitrate > 0 && s.effBitrate != br) src.setBitrate(gameMode ? Math.max(GAME_CAP_BITRATE, s.effBitrate) : s.effBitrate);
                else if (gameMode) src.setBitrate(GAME_CAP_BITRATE);
                // Region requested before the helper finished starting: apply after geometry (helper keeps fps/geometry,
                // region wins for output size when it fits).
                if (s.region.active) {
                    int[] r = s.region.snapshot();
                    try { src.setRegion(r[0], r[1], r[2], r[3]); log("局部区域: helper 启动后应用 " + s.region.lastText); } catch (Throwable ignore) { }
                }
                RTCEncodedVideoFrameInjector inj = s.videoInjector;
                if (inj != null) {
                    src.attachInjector(inj);
                    if (holdOld) {
                        final ZeroMftSource holdRef = old; final long holdT0 = System.nanoTime();
                        src.gateNew = true;   // 1.7.34: new source injects nothing until its first IDR
                        src.onFirstFrame = ns -> {
                            log("[secure] new source first valid IDR after " + ((ns - holdT0) / 1_000_000L) + "ms (" + why + ")");
                            if (holdRef != null) { try { holdRef.close(); } catch (Throwable ignore) { } }
                            // plan A: 切回 zeroSource 的时机 = 新源首个 IDR 就绪（gateNew 通过）。与 helper AU 注入共用
                            // secureAuSwitchLock：先把 helper 主源标记关掉，再放行新源 IDR → 不会双源同时注入。
                            switchBackToZeroSource(why);
                            log("[secure] switch to new source (" + why + ")");
                        };
                        log("[secure] hold old frame (zeroSource restarting) until new source IDR (" + why + ")");
                    }
                    log("注入器模式(zero): 已就绪 wgc->vp-nv12->mf-h264-mft " + cw + "x" + ch + "@" + cf + " bitrate=" + br + " (" + why + ")");
                } else {
                    log("注入器模式(zero): helper 预启动 " + w + "x" + h + "@" + fps + " bitrate=" + br + " (" + why + ")，等待 CONNECTED 后挂接 injector");
                }
            } catch (Throwable t) {
                log("注入器(zero)视频源启动失败: " + t.getMessage());
            } finally {
                if (gen == s.injectorGen.get()) s.injectorSourceStarting = false; // a newer start owns the flag
            }
        }, "zero-start");
        starter.setDaemon(true);
        starter.start();
    }

    /** Real capture without a WebRTC track: the WGC (or DXGI) helper's I420 frames go straight into ffmpeg stdin. */
    private void startInjectorCapture(final Session s, final FfmpegInjector feed, int w, int h, int fps) {
        DxgiScreenCapturer sm = null;
        // Geometry may have changed (prestarted source at 1920x1080@30 -> requested 1280x720@60): close the old
        // capture before creating the new one so two WGC helpers with different output sizes never run together.
        try { if (s.dxgi != null) { s.dxgi.close(); s.dxgi = null; } } catch (Throwable ignore) { }
        if (!s.wgcDisabled) {
            try {
                sm = new DxgiScreenCapturer((VideoFrame f) -> feed.offerFrame(f), fps, w, h, line -> log(line), true);
                s.backend = "wgc-injector";
            } catch (Throwable wgcErr) {
                String wm = wgcErr.getMessage() == null ? "" : wgcErr.getMessage();
                log("注入器模式: WGC 不可用，尝试 DXGI: " + wm);
                sm = null;
                if (!wm.contains("大于目标")) s.wgcDisabled = true;
            }
        }
        if (sm == null && !s.dxgiDisabled) {
            try {
                sm = new DxgiScreenCapturer((VideoFrame f) -> feed.offerFrame(f), fps, w, h, line -> log(line), false);
                s.backend = "dxgi-injector";
            } catch (Throwable dxgiErr) {
                String dm = dxgiErr.getMessage() == null ? "" : dxgiErr.getMessage();
                log("注入器模式: DXGI 不可用: " + dm);
                sm = null;
                if (!dm.contains("大于目标")) s.dxgiDisabled = true;
            }
        }
        s.dxgi = sm;
        if (sm == null) log("注入器模式: WGC/DXGI 采集均不可用，实时画面无法注入");
        else log("注入器模式: 采集已就绪 " + s.backend + " " + sm.width() + "x" + sm.height() + " -> ffmpeg libx264 -> injector");
    }

    /** Stats of the active injector source (empty string when none), used by selftest/logging. */
    public String injectorSummary() {
        Session s = session;
        ZeroMftSource z = s == null ? null : s.zeroSource;
        if (z != null) return z.summary();
        FfmpegInjector f = s == null ? null : s.injectorFeed;
        return f == null ? "" : f.summary();
    }

    public int injectorKeyRequests() {
        Session s = session;
        return s == null ? 0 : s.injectorKeyRequests.get();
    }

    private void cleanupSession(Session s) {
        if (s == null || !s.closed.compareAndSet(false, true)) return;
        if (s.screenOff) {
            try { MonitorPower.onForTest(); } catch (Throwable ignore) { }
            s.screenOff = false;
            log("会话结束: 已点亮被控端屏幕");
        }
        try { if (s.cursorTask != null) s.cursorTask.cancel(); } catch (Exception e) { }
        s.cursorTask = null;
        // Stop the ffmpeg source first (no more injectFrame), then release the native injector, before close().
        s.injectorGen.incrementAndGet(); // abort a source start still in flight
        // Session end / disconnect: restore full-screen encoding and drop region state (reconnects start clean).
        s.winHwnd = 0; s.winActive = false; s.winMin = false; s.winMode = "full"; s.winTitle = "";
        s.winX = s.winY = s.winW = s.winH = 0; s.lastWinListSig = ""; s.lastWinStateSig = "";
        try { if (s.zeroSource != null) s.zeroSource.setRegion(0, 0, 0, 0); } catch (Throwable ignore) { }
        try { s.region.clear(); } catch (Throwable ignore) { }
        try { if (s.zeroSource != null) s.zeroSource.close(); } catch (Exception e) { }
        s.zeroSource = null;
        try { if (s.injectorFeed != null) s.injectorFeed.close(); } catch (Exception e) { }
        s.injectorFeed = null;
        try { if (s.videoInjector != null) s.videoInjector.dispose(); } catch (Exception e) { }
        s.videoInjector = null;
        s.injectorAttached = false;
        try { if (s.audioKeeper != null) s.audioKeeper.close(); } catch (Exception e) {}
        try { if (s.audioTrack != null) s.audioTrack.close(); } catch (Exception e) {}
        try { if (s.dxgi != null) s.dxgi.close(); } catch (Exception e) {}
        try { if (s.capturer != null) s.capturer.close(); } catch (Exception e) {}
        try { if (s.repeater != null) s.repeater.close(); } catch (Exception e) {}
        try { if (s.source != null) s.source.close(); } catch (Exception e) {}
        try { if (s.video != null) s.video.close(); } catch (Exception e) {}
        // Stop file transfers and remove unfinished .part files before the DataChannel goes away.
        try { if (s.fileShare != null) s.fileShare.close(); } catch (Exception e) { }
        s.fileShare = null;
        try { if (s.channel != null) s.channel.close(); } catch (Exception e) {}
        try { if (s.peer != null) s.peer.close(); } catch (Exception e) {}
    }

    public void closeSession(String reason) {
        String peer;
        Session s;
        synchronized (this) {
            peer = controllingPeer; s = session;
            controllingPeer = null; session = null;
        }
        if (s != null) cleanupSession(s);
        if (peer != null) {
            listener.onControlState(false, peer, reason == null ? "已断开" : reason);
            log("被控会话结束: " + (reason == null ? "已断开" : reason));
        }
    }

    // ---- file-only session test hooks (ui-smoke: no network, no capture) ----
    boolean fileSessionHasMediaForTest() {
        Session s = fileSession;
        if (s == null) return false;
        return s.video != null || s.sender != null || s.audioTrack != null || s.zeroSource != null || s.injectorFeed != null
            || s.capturer != null || s.dxgi != null || s.repeater != null || s.source != null || s.injectorMode || s.cursorTask != null;
    }
    boolean fileSessionHasFileShareForTest() {
        Session s = fileSession;
        return s != null && s.fileShare != null && s.channel != null;
    }
    boolean fileSessionConnectedForTest() { Session s = fileSession; return s != null && s.connected; }

    /** Ends the independent file-only session (never touches the normal control session). */
    private void closeFileSession(String reason) {
        Session s;
        synchronized (this) {
            s = fileSession;
            fileSession = null;
        }
        if (s == null) return;
        String peer = s.peerId;
        cleanupSession(s);
        listener.onFileState(false, peer, reason == null ? "已断开" : reason);
        log("文件连接结束: " + (reason == null ? "已断开" : reason));
    }
}
