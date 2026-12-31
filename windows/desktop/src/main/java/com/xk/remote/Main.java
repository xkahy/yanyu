package com.xk.remote;

import com.google.gson.JsonObject;

import dev.onvoid.webrtc.client.RemoteAudio;
import dev.onvoid.webrtc.client.RemoteVideo;

import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;

/**
 * YanYu Remote desktop entry point (Windows, Java 17 Swing).
 * Runs the local host (被控端), the controller engine, WebRTC audio/video, the RDP keepalive helper
 * and the new light-theme UI. CLI switches: --selftest, --auto-connect ID CODE, --ui-smoke DIR.
 */
public class Main {
    static Config cfg;
    static SignalClient signal;
    static HostEngine host;
    static ControllerEngine ctrl;
    static UiApp app;

    static String AUTO_PEER = null, AUTO_CODE = null;
    static boolean autoDone = false;
    static int FRAMES = 0;
    static boolean SMOKE_MODE = false, ELEVATED_FLAG = false;

    public static void main(String[] args) throws Exception {
        // Safety net: whenever the process exits (normal close, update, crash path that runs hooks), turn the host
        // monitor back on in case a remote session had switched it off.
        try { Runtime.getRuntime().addShutdownHook(new Thread(() -> { try { MonitorPower.restoreIfOff(); } catch (Throwable ignore) { } }, "monitor-power-restore")); } catch (Throwable ignore) { }
        // FIRST statement: set per-monitor DPI awareness v2 + 1ms timer BEFORE any AWT/Swing class initializes.
        DpiAwareness.ensure();
        for (String a : args) {
            if ("--elevated".equals(a)) ELEVATED_FLAG = true;
            if ("--selftest".equals(a)) { SelfTest.main(args); return; }
        }
        for (int i = 0; i < args.length; i++) {
            if ("--auto-connect".equals(args[i]) && i + 2 < args.length) {
                AUTO_PEER = args[i + 1];
                AUTO_CODE = args[i + 2];
            }
            if ("--ui-smoke".equals(args[i]) && i + 1 < args.length) {
                String dir = args[i + 1];
                SMOKE_MODE = true;
                System.setProperty("xk.config.dir", dir);
                initLog(Config.dataDir());
                installAudioHelpers();
                System.out.println("[" + now() + "] " + DpiAwareness.description());
                System.out.println("[" + now() + "] 权限: " + Elevation.statusText());
                UiSmoke.run(dir);
                return;
            }
        }
        initLog(Config.dataDir());
        reportDataDir();
        installAudioHelpers();
        System.out.println("[" + now() + "] " + DpiAwareness.description());
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignore) { }
        SwingUtilities.invokeLater(() -> {
            try { new Main().start(); }
            catch (Throwable t) {
                appendLog("启动失败: " + t);
                t.printStackTrace();
                System.exit(1);
            }
        });
    }

    static String now() { return java.time.LocalDateTime.now().toString().replace('T', ' '); }

    /** Surfaces the data-dir migration / fallback message in app.log once logging is initialized. */
    static void reportDataDir() {
        String r = Config.dataDirReport();
        if (r != null && !r.isEmpty()) appendLog("[dataDir] " + r + "（当前数据目录: " + Config.dataDir().getAbsolutePath() + "）");
    }

    static synchronized void appendLog(String s) {
        System.out.println("[" + java.time.LocalTime.now().withNano(0) + "] " + s);
    }

    /**
     * Ensures the Python audio helpers exist in the app data directory (the audio classes look there
     * first), so a freshly extracted app-image works without manually copying scripts.
     */
    static void installAudioHelpers() {
        File dir = Config.dataDir();
        try { if (!dir.exists()) dir.mkdirs(); } catch (Exception ignore) { }
        for (String name : new String[] { "audio_loopback.py", "audio_play.py" }) {
            try (java.io.InputStream in = Main.class.getResourceAsStream("/audio/" + name)) {
                if (in == null) continue;
                byte[] data = in.readAllBytes();
                File f = new File(dir, name);
                if (f.isFile() && f.length() == data.length) continue;
                java.nio.file.Files.write(f.toPath(), data);
                appendLog("已释放音频助手: " + f.getAbsolutePath());
            } catch (Exception e) {
                appendLog("释放音频助手失败 " + name + ": " + e.getMessage());
            }
        }
    }

    static void initLog(File dir) {
        try {
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "app.log");
            if (f.exists() && f.length() > 3_000_000) {
                File old = new File(dir, "app.log.1");
                old.delete();
                f.renameTo(old);
            }
            PrintStream ps = new PrintStream(new FileOutputStream(f, true), true, "UTF-8");
            System.setOut(ps);
            System.setErr(ps);
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                System.err.println("[" + now() + "] UNCAUGHT on " + t.getName() + ": " + e);
                e.printStackTrace(System.err);
            });
            System.out.println("[" + now() + "] ===== 妍宇远程 desktop start (UI v2), java=" + System.getProperty("java.version") + " ===== ");
        } catch (Exception ignore) { }
    }

    Main() throws Exception {
        cfg = Config.loadOrCreate(Config.dataDir(), null);
        if (System.getProperty("xk.encoder.mode") == null) System.setProperty("xk.encoder.mode", cfg.encoderMode);
        if (System.getProperty("xk.static.grace.seconds") == null) System.setProperty("xk.static.grace.seconds", String.valueOf(cfg.staticGraceSeconds));
        if (System.getProperty("xk.static.keep.fps") == null) System.setProperty("xk.static.keep.fps", String.valueOf(cfg.staticKeepFpsCap));
        appendLog("权限: " + Elevation.statusText() + "（elevated=" + Elevation.isElevated() + "）");
        // 1.7.27 (user requirement): elevation prompt ONCE on the very first launch only. After the elevated instance
        // has started, an "elevated_once" marker is stored in the data dir; later launches / every connection never
        // request UAC again (normal integrity is enough for Default desktop capture + SendInput; lock screen / UAC
        // secure desktop is handled by YanYuRemoteSvc + the Session-1 Winlogon helper). Already-elevated instances
        // never re-spawn (also guarded inside Elevation.relaunchElevated).
        java.io.File elevateMarker = new java.io.File(Config.dataDir(), "elevated_once");
        if (Elevation.isElevated()) {
            if (!elevateMarker.exists()) {
                try { if (elevateMarker.createNewFile()) appendLog("已写入首次提权标记 elevated_once（后续启动/连接不再请求管理员）"); } catch (Throwable ignore) { }
            }
        } else if (cfg.autoElevate && !ELEVATED_FLAG && !SMOKE_MODE
            && !"1".equals(System.getenv("XK_NO_ELEVATE"))) {
            // 1.7.29 (user): the host MUST run elevated for its whole lifetime (elevated WGC zeroSource was the source
            // that actually captured the UAC screen at 16:38-16:39; a normal-integrity WGC may lose UAC capture).
            // Elevation is requested ONCE per launch (never on connect / session / lock / UAC): the elevated process
            // keeps running; --elevated children never re-spawn (Elevation.relaunchElevated guard) and connections
            // never call any elevation path.
            appendLog("启动提权：请求以管理员身份运行（每次启动仅一次，不会在连接时弹 UAC）…");
            if (Elevation.relaunchElevated()) {
                try { if (!elevateMarker.exists()) elevateMarker.createNewFile(); } catch (Throwable ignore) { }
                appendLog("已启动管理员权限实例（首次提权），退出当前实例");
                System.exit(0);
            } else {
                appendLog("首次提权未完成（可能取消了 UAC 或启动失败），继续以普通权限运行；下次启动仍会请求一次");
            }
        } else if (!Elevation.isElevated() && elevateMarker.exists()) {
            appendLog("已有首次提权标记 elevated_once：本次以普通权限运行，连接/锁屏不再弹 UAC");
        }
        app = new UiApp(this, cfg);
        signal = new SignalClient(cfg);
        signal.addListener(new SignalClient.Listener() {
            @Override public void onRelay(String from, JsonObject data) { }
            @Override public void onSignalStatus(boolean online, String text) { app.onSignalStatus(online, text); }
            @Override public void onSignalError(String text) { app.onSignalError(text); }
        });
        host = new HostEngine(cfg, signal, new HostEngine.Listener() {
            @Override public void onStatus(String text) { app.onHostStatus(text); }
            @Override public void onControlState(boolean controlled, String peerId, String detail) { app.onHostState(controlled, peerId, detail); }
            @Override public void onFileState(boolean active, String peerId, String detail) { app.onHostFileState(active, peerId, detail); }
            @Override public void onLog(String line) { appendLog("被控: " + line); }
        });
        ctrl = new ControllerEngine(cfg, signal, new ControllerEngine.Listener() {
            @Override public void onStatus(String text) { app.onCtrlStatus(text); }
            @Override public void onConnected() { app.onCtrlConnected(); }
            @Override public void onDisconnected(String reason) { app.onCtrlDisconnected(reason); }
            @Override public void onVideo(RemoteVideo video) { app.onVideo(video); }
            @Override public void onTransport(String text) { app.onTransport(text); }
            @Override public void onLog(String line) { appendLog("控制: " + line); }
            @Override public void onChannelText(String text) { app.onChannelText(text); }
            @Override public void onChannelBinary(byte[] data) { app.onChannelBinary(data); }
            @Override public void onChannelReady() { app.onChannelReady(); }
            @Override public void onAudio(RemoteAudio audio) { app.onAudio(audio); }
            @Override public void onVideoStats(String codec, int width, int height, double fps, long kbps) { app.onVideoStats(codec, width, height, fps, kbps); }
            @Override public void onRejected(String reason, String message) { app.onCtrlRejected(reason, message); }
            @Override public void onLatency(double rttMs) { app.onLatency(rttMs); }
            @Override public void onPacketLoss(double lossPct) { app.onPacketLoss(lossPct); }
            @Override public void onFrameDelay(double frameDelayMs) { app.onFrameDelay(frameDelayMs); }
            @Override public void onCursor(int x, int y, int sw, int sh, boolean visible) { app.onCursor(x, y, sw, sh, visible); }
            @Override public void onNoFirstFrame(String message) { app.onCtrlNoFirstFrame(message); }
        });
        app.bind(signal, host, ctrl);
    }

    void start() {
        app.showWindow();
        signal.start();
        new Thread(() -> {
            try { RtcRuntime.get(); }
            catch (Throwable t) { appendLog("WebRTC 初始化失败: " + t.getMessage()); }
        }, "webrtc-preload").start();
        appendLog("本机 ID " + cfg.id + "，配对码 " + cfg.pairCode);
    }
}
