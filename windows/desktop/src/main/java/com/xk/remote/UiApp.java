package com.xk.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.onvoid.webrtc.client.RemoteAudio;
import dev.onvoid.webrtc.client.RemoteVideo;
import dev.onvoid.webrtc.media.video.VideoFrame;

import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/** Owns the main window, page switching and all engine callbacks for the desktop client. */
final class UiApp {
    static final int WIN_W = 1180, WIN_H = 740;

    final Config cfg;
    final Main main;
    SignalClient signal;
    HostEngine host;
    ControllerEngine ctrl;
    /** Controller-side file-transfer state machine (shares the "xk" DataChannel of the current session). */
    final FileShareController fileShare;

    JFrame frame;
    private JPanel root;
    private JPanel content;
    private CardLayout cards;
    TitleBar titleBar;
    StatusBar statusBar;
    LoginView login;
    RegisterView register;
    AgreementView agreement;
    ShellView shell;
    SessionView session;
    TunnelManager tunnel;
    TrayIcon trayIcon;

    private String current = "login";
    volatile AudioPlayer audioPlayer;
    final AtomicInteger frames = new AtomicInteger();
    private boolean closing = false;
    private boolean autoDone = false;
    private boolean trayErrorLogged = false;

    // ---- automatic lock-screen fallback (RDP) state ----
    /** Pluggable I/O for the fallback flow so --ui-smoke can verify the state machine without VPS calls. */
    interface FallbackOps {
        void start(String owner, String user, String password) throws Exception;
        KeepaliveClient.Status status(String owner) throws Exception;
        void stop(String owner) throws Exception;
        void reconnect(String peer, String code);
    }

    private FallbackOps fallbackOps = defaultFallbackOps();
    private boolean fallbackActive = false;          // trigger .. reconnect success/failure (including polling)
    private boolean fallbackReconnecting = false;    // RDP is running, automatic connect re-issued
    private boolean fallbackKeepaliveStarted = false; // this flow successfully started keepalive; we own stop()
    private boolean fallbackAttempted = false;       // one downgrade attempt per user connection attempt (prevents loops)
    private long fallbackToken = 0, fallbackStartAt = 0;
    private Timer fallbackPollTimer;
    private boolean fallbackPollInFlight = false;
    private String fallbackPeer = "", fallbackCode = "", pendingRejectMessage = null;
    private final long fallbackPollMs = Math.max(200L, Long.getLong("xk.fallback.poll.ms", 1500L));
    private final long fallbackTimeoutMs = Math.max(500L, Long.getLong("xk.fallback.timeout.ms", 40000L));

    // ---- independent file-only connection (device-list 「文件」 entry): no video, no control画面 ----
    interface FileOnlyPrompt { String ask(String deviceId, String deviceName); }
    private FileOnlyPrompt fileOnlyPrompt = defaultFileOnlyPrompt();
    /** ui-smoke seam: records (peer, code) instead of connecting (no signaling/WebRTC). */
    java.util.function.BiConsumer<String, String> fileOnlyConnectTestHook;
    private boolean fileOnlyActive = false, fileOnlyConnected = false;
    private String fileOnlyPeer = "", fileOnlyName = "", fileOnlyCode = "";
    private FileSharePanel fileOnlyPanel;
    /** {peer, name, code} waiting for an existing control connection to close; also session connect queued behind file-only. */
    private String[] pendingFileOnly, pendingSessionConnect;

    UiApp(Main main, Config cfg) {
        this.main = main;
        this.cfg = cfg;
        try {
            frame = new JFrame("妍宇远程");
            frame.setUndecorated(true);
            frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            frame.setSize(WIN_W, WIN_H);
            frame.setResizable(true);
            frame.setMinimumSize(new Dimension(980, 640)); // responsive minimum (Mappings/Devices/Settings tested at 980x640)
            frame.setLocationRelativeTo(null);
            try { frame.setIconImages(Brand.iconImages()); } catch (Exception ignore) { }

            titleBar = new TitleBar(frame, this::requestClose, this::minimizeWindow, this::toggleMaximize, this::showHelp);
            titleBar.installDrag();
            statusBar = new StatusBar(new File(Config.dir(), "app.log").getAbsolutePath());
            statusBar.setVisible(false);

            root = new JPanel(new BorderLayout()) {
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = Theme.g2(g);
                    g2.setPaint(Theme.grad(0, 0, getWidth(), getHeight(), Theme.BG, Theme.BG2));
                    g2.fillRect(0, 0, getWidth(), getHeight());
                    g2.dispose();
                }
            };
            root.setOpaque(true);
            root.setBackground(Theme.BG);

            cards = new CardLayout();
            content = new JPanel(cards);
            content.setOpaque(false);

            fileShare = new FileShareController(new FileShareController.Outbound() {
                @Override public void sendText(String text) throws Exception {
                    ControllerEngine c = ctrl;
                    if (c == null || !c.isConnected() || !c.sendChannelText(text)) throw new java.io.IOException("未连接");
                }
                @Override public void sendBinary(byte[] frame) throws Exception {
                    ControllerEngine c = ctrl;
                    if (c == null || !c.isConnected() || !c.sendChannelBinary(frame)) throw new java.io.IOException("未连接");
                }
                @Override public long bufferedAmount() {
                    ControllerEngine c = ctrl;
                    return c == null ? 0 : c.channelBufferedAmount();
                }
            });

            login = new LoginView(this);
            register = new RegisterView(this);
            agreement = new AgreementView(this);
            shell = new ShellView(this);
            session = new SessionView(this);
            content.add(login, "login");
            content.add(register, "register");
            content.add(agreement, "agreement");
            content.add(shell, "shell");
            content.add(session, "session");

            root.add(titleBar, BorderLayout.NORTH);
            root.add(content, BorderLayout.CENTER);
            root.add(statusBar, BorderLayout.SOUTH);
            frame.setContentPane(root);
            frame.addWindowListener(new WindowAdapter() {
                @Override public void windowClosing(WindowEvent e) { requestClose(); }
            });

            tunnel = new TunnelManager(cfg, s -> log(s));
            if (Agreement.needsAcceptance(cfg.agreementVersion)) {
                // First-run gate: must be the first visible page before login/main UI.
                showAgreementGate();
            } else if (isLoggedIn()) {
                shell.refreshAccount();
                showShellPage("connect");
                refreshRoleQuietly(); // tokens saved by older versions have no role: fetch /auth/me to show admin entries
                tunnel.start();
                tunnel.refreshNow();
            } else {
                showLogin();
            }
            updateTitleStatus();
            try { UpdateManager.scheduleAutoCheck(this); } catch (Throwable ignore) { }
        } catch (Throwable t) {
            Main.appendLog("UI 初始化失败: " + t);
            t.printStackTrace();
            throw t;
        }
    }

    void bind(SignalClient s, HostEngine h, ControllerEngine c) {
        this.signal = s;
        this.host = h;
        this.ctrl = c;
        boolean online = s != null && s.isOnline();
        titleBar.setOnlineState(online);
        shell.setSignalOnline(online);
        statusBar.setOnline(online);
        shell.connectPage.allowSwitch.setSelected(h == null || h.isEnabled());
        shell.refreshLocalState();
        updateTitleStatus();
    }

    JFrame frame() { return frame; }
    String currentView() { return current; }

    void log(String s) { Main.appendLog(s); }
    void ui(Runnable r) { SwingUtilities.invokeLater(r); }

    // ------------------------------------------------------------------ window lifecycle

    void showWindow() {
        if (cfg.minimizeTray && traySupported()) {
            if (installTray()) {
                log("按设置启动后最小化到系统托盘");
                return;
            }
        }
        frame.setVisible(true);
        frame.toFront();
        frame.requestFocus();
    }

    private void minimizeWindow() {
        if (cfg.minimizeTray && (trayIcon != null || installTray())) {
            frame.setVisible(false);
            return;
        }
        frame.setExtendedState(JFrame.ICONIFIED);
    }

    private void toggleMaximize() {
        boolean max = (frame.getExtendedState() & JFrame.MAXIMIZED_BOTH) == JFrame.MAXIMIZED_BOTH;
        if (max) {
            frame.setExtendedState(JFrame.NORMAL);
            frame.setSize(WIN_W, WIN_H);
            frame.setLocationRelativeTo(null);
        } else {
            frame.setExtendedState(JFrame.MAXIMIZED_BOTH);
        }
    }

    private void showHelp() {
        String help = "妍宇远程 使用帮助\n\n"
            + "1. 本机（被控端）：把本机 ID 与配对码告诉对方，并保持「允许被控」开启。\n"
            + "2. 连接到设备：输入对方 ID 与配对码后点击连接。同一局域网内自动直连，否则优先直连，连不上时自动走中继。\n"
            + "3. 锁屏后继续连接（RDP）：在连接页高级选项里开启并填写被控电脑的 Windows 账号密码；连接时若对方电脑锁屏，会自动切换到锁屏后的桌面，无需手动操作。\n"
            + "4. 远程会话：鼠标与键盘直接作用于远端；顶部工具条可切换画质、缩放、声音与键盘注入。\n"
            + "5. 日志位于底部状态栏显示的路径，便于排查问题。";
        Dialogs.message(frame, Brand.dialogLabel(help, 13f), "帮助中心", JOptionPane.INFORMATION_MESSAGE);
    }

    void requestClose() {
        if (closing) return;
        if ("agreement".equals(current)) {
            // Window close on the first-run agreement gate always exits (no tray/minimize bypass, even if unchecked).
            log("用户协议: 未同意，关闭窗口退出");
            closeApp();
            return;
        }
        if (cfg.minimizeTray && (trayIcon != null || installTray())) {
            frame.setVisible(false);
            return;
        }
        closeApp();
    }

    void closeApp() {
        if (closing) return;
        closing = true;
        log("应用退出");
        try { shell.connectPage.savePrefsOnExit(); } catch (Exception ignore) { }
        try { stopFallbackOnExit(); } catch (Exception ignore) { }
        // File transfer: close the file-only window (cancels its transfer), remove local .part / preview cache files.
        try { closeFileOnlyPanelInternal(); } catch (Exception ignore) { }
        fileOnlyActive = false; fileOnlyConnected = false;
        try { fileShare.shutdown(); } catch (Exception ignore) { }
        try { if (ctrl != null) ctrl.disconnect("应用退出", true); } catch (Exception ignore) { }
        try { if (host != null) host.shutdown(); } catch (Exception ignore) { }
        try { if (signal != null) signal.stop(); } catch (Exception ignore) { }
        try { if (tunnel != null) tunnel.shutdown(); } catch (Exception ignore) { }
        AudioPlayer ap = audioPlayer;
        audioPlayer = null;
        if (ap != null) { try { ap.close(); } catch (Exception ignore) { } }
        removeTray();
        try { frame.dispose(); } catch (Exception ignore) { }
        System.exit(0);
    }

    // ------------------------------------------------------------------ tray

    boolean traySupported() {
        try {
            return SystemTray.isSupported() && !GraphicsEnvironment.isHeadless();
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean installTray() {
        if (trayIcon != null) return true;
        if (!traySupported()) return false;
        try {
            PopupMenu menu = new PopupMenu();
            MenuItem show = new MenuItem("显示妍宇远程");
            show.addActionListener(e -> SwingUtilities.invokeLater(this::showWindow));
            MenuItem exit = new MenuItem("退出");
            exit.addActionListener(e -> SwingUtilities.invokeLater(this::closeApp));
            menu.add(show);
            menu.addSeparator();
            menu.add(exit);
            Image image = Brand.image(32);
            TrayIcon ti = new TrayIcon(image, "妍宇远程", menu);
            ti.setImageAutoSize(true);
            ti.addActionListener(e -> SwingUtilities.invokeLater(this::showWindow));
            SystemTray.getSystemTray().add(ti);
            trayIcon = ti;
            log("已创建系统托盘图标");
            return true;
        } catch (Throwable t) {
            if (!trayErrorLogged) {
                trayErrorLogged = true;
                log("系统托盘初始化失败: " + t.getMessage());
            }
            return false;
        }
    }

    private void removeTray() {
        TrayIcon ti = trayIcon;
        trayIcon = null;
        if (ti != null) {
            try { SystemTray.getSystemTray().remove(ti); } catch (Exception ignore) { }
        }
    }

    boolean setTrayEnabled(boolean on) {
        if (on) return installTray();
        removeTray();
        return true;
    }

    // ------------------------------------------------------------------ navigation

    private String viewStatusText() {
        boolean online = titleBar != null && titleBar.isOnline();
        if ("session".equals(current)) return online ? "会话已加密" : "服务离线";
        return online ? "服务在线" : "服务离线";
    }

    private void updateTitleStatus() {
        if (titleBar != null) titleBar.setStatus(viewStatusText());
    }

    void showLogin() {
        current = "login";
        login.resetForDisplay();
        cards.show(content, "login");
        statusBar.setVisible(false);
        titleBar.setContext("登录");
        updateTitleStatus();
        root.revalidate(); root.repaint();
    }

    /** Shows the first-run agreement gate (before login/main). */
    void showAgreementGate() {
        current = "agreement";
        agreement.resetForDisplay();
        cards.show(content, "agreement");
        statusBar.setVisible(false);
        titleBar.setContext("用户协议");
        updateTitleStatus();
        root.revalidate();
        root.repaint();
    }

    /** Called by AgreementView only after the checkbox is checked; persists agreementVersion and enters the app. */
    void acceptAgreement() {
        if (closing) return;
        cfg.agreementVersion = Agreement.VERSION;
        saveConfig();
        log("用户协议: 已同意版本 " + Agreement.VERSION);
        if (isLoggedIn()) {
            shell.refreshAccount();
            showShellPage("connect");
            refreshRoleQuietly();
            if (tunnel != null) { tunnel.start(); tunnel.refreshNow(); }
        } else {
            showLogin();
        }
    }

    /** Immediately re-read account tunnel ports after mapping changes (create/toggle/delete). */
    void tunnelRefreshNow() {
        if (tunnel != null) tunnel.refreshNow();
    }

    String tunnelStatusSummary() {
        return tunnel == null ? "未启动" : tunnel.statusSummary();
    }

    /** 「不同意并退出」 and window close while on the gate both exit the application. */
    void declineAgreement() {
        log("用户协议: 未同意，退出应用");
        closeApp();
    }

    boolean agreementGateActive() { return "agreement".equals(current); }

    void showRegister() {
        current = "register";
        register.resetForDisplay();
        cards.show(content, "register");
        statusBar.setVisible(false);
        titleBar.setContext("注册");
        updateTitleStatus();
        root.revalidate(); root.repaint();
    }

    void showShellPage(String page) {
        current = "shell";
        cards.show(content, "shell");
        statusBar.setVisible(true);
        shell.showPage(page);
        titleBar.setContext("connect".equals(page) ? "连接设备" : ("devices".equals(page) ? "设备" : ("mappings".equals(page) ? "端口映射" : "设置")));
        updateTitleStatus();
        root.revalidate(); root.repaint();
    }

    void showSessionView(String peer) {
        current = "session";
        cards.show(content, "session");
        statusBar.setVisible(false);
        String safe = peer == null ? "" : peer.replace("<", "").replace(">", "");
        titleBar.setContextHtml("<html><font color='#2BCB86'>●</font> <font color='#8A93A6'>· 正在控制 </font><b><font color='#5058DA'>" + safe + "</font></b></html>");
        updateTitleStatus();
        root.revalidate(); root.repaint();
    }

    void skipLogin() {
        log("跳过登录，以本地模式进入工作台");
        shell.refreshAccount();
        showShellPage("connect");
    }

    void onLoginSuccess(String username, String email, String token) {
        onLoginSuccess(username, email, token, null);
    }

    void onLoginSuccess(String username, String email, String token, String role) {
        cfg.username = username;
        cfg.email = email;
        cfg.token = token;
        cfg.role = role == null || role.trim().isEmpty() ? "user" : role.trim();
        saveConfig();
        autoBindLocalDeviceAfterLogin();
        shell.refreshAccount();
        showShellPage("connect");
        if (tunnel != null) { tunnel.start(); tunnel.refreshNow(); }
        log("登录成功: " + username);
    }

    /** Refreshes user.role from GET /api/v1/auth/me (silent; failures keep the stored role). */
    private void refreshRoleQuietly() {
        final String token = cfg.token;
        if (token == null || token.isEmpty()) return;
        ApiClient.me(cfg.apiBase, token, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                JsonObject u = body.has("user") && body.get("user").isJsonObject() ? body.getAsJsonObject("user") : body;
                if (u == null || !u.has("role") || u.get("role").isJsonNull()) return;
                final String role = u.get("role").getAsString();
                SwingUtilities.invokeLater(() -> {
                    if (cfg.token == null || !token.equals(cfg.token)) return;
                    if (role != null && !role.trim().isEmpty() && !role.equalsIgnoreCase(cfg.role)) {
                        cfg.role = role.trim();
                        saveConfig();
                    }
                    shell.refreshAccount();
                    if ("mappings".equals(shell.currentPage())) shell.mappingsPage.onShown();
                });
            }
            @Override public void fail(String message) { /* silent: keep stored role */ }
        });
    }

    /** True when the signed-in account has the admin role (shows the extra project-admin entry). */
    boolean isAdminRole() {
        return cfg.role != null && "admin".equalsIgnoreCase(cfg.role.trim());
    }

    String whiteAdminUrl() {
        String u = cfg.username == null ? "" : cfg.username.trim();
        return u.isEmpty() ? "" : cfg.apiBase + "/" + u + "/admin/";
    }

    String projectAdminUrl() {
        return cfg.apiBase + "/admin/";
    }

    /** Opens an http(s) URL in the desktop browser; on unsupported/failure shows the address and logs it. */
    void openExternalUrl(String url) {
        if (url == null || url.trim().isEmpty()) { log("打开后台失败: 未登录账号或缺少地址"); return; }
        try {
            if (java.awt.Desktop.isDesktopSupported()
                && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)) {
                java.awt.Desktop.getDesktop().browse(java.net.URI.create(url));
                log("已在桌面浏览器打开: " + url);
                return;
            }
        } catch (Throwable t) {
            log("打开浏览器失败: " + t.getMessage());
        }
        log("当前系统无法直接打开浏览器，请手动访问: " + url);
        Dialogs.message(frame, "<html>请在浏览器中打开以下地址：<br><b>" + escapeHtml(url) + "</b></html>", "打开后台", javax.swing.JOptionPane.INFORMATION_MESSAGE);
    }

    void openWhiteAdmin() {
        if (!isLoggedIn()) { log("打开白名单后台: 请先登录账号"); shell.refreshAccount(); return; }
        openExternalUrl(whiteAdminUrl());
    }

    void openProjectAdmin() {
        if (!isLoggedIn() || !isAdminRole()) return;
        openExternalUrl(projectAdminUrl());
    }

    private static String escapeHtml(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** True when the /api/v1/devices response already contains a device with this id. */
    static boolean hasDevice(JsonObject body, String deviceId) {
        if (body == null || deviceId == null) return false;
        JsonArray arr = body.has("devices") && body.get("devices").isJsonArray() ? body.getAsJsonArray("devices") : new JsonArray();
        for (JsonElement el : arr) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject d = el.getAsJsonObject();
            if (d.has("id") && d.get("id").isJsonPrimitive() && deviceId.equals(d.get("id").getAsString())) return true;
        }
        return false;
    }

    /**
     * After a successful login, make sure this PC is bound to the account. If the device list does not
     * contain cfg.id, POST /api/v1/devices with {deviceId,deviceSecret,name}. Any failure is logged only
     * and never blocks the login flow; the Devices page keeps manual bind/unbind.
     */
    private void autoBindLocalDeviceAfterLogin() {
        final String base = cfg.apiBase, token = cfg.token, id = cfg.id, secret = cfg.secret, name = cfg.name;
        if (token == null || token.isEmpty()) return;
        ApiClient.listDevices(base, token, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                if (hasDevice(body, id)) {
                    log("自动绑定本机: 账号已绑定本机 " + id + "，跳过");
                    return;
                }
                ApiClient.bindDevice(base, token, id, secret, name, new ApiClient.Cb() {
                    @Override public void ok(JsonObject bound) { log("自动绑定本机: 已绑定本机 " + id); }
                    @Override public void fail(String message) { log("自动绑定本机失败（不影响登录）: " + message); }
                });
            }
            @Override public void fail(String message) {
                log("自动绑定本机: 查询设备列表失败（不影响登录）: " + message);
            }
        });
    }

    boolean isLoggedIn() {
        return cfg.token != null && !cfg.token.isEmpty() && cfg.username != null && !cfg.username.isEmpty();
    }

    void logoutFromUi() {
        if (closing) return;
        // End an independent file-only connection (if any) before leaving the session.
        if (fileOnlyActive || fileOnlyPanel != null) {
            closeFileOnlyPanelInternal();
            fileOnlyActive = false; fileOnlyConnected = false;
            try { if (ctrl != null) ctrl.disconnect("退出登录", true); } catch (Exception ignore) { }
            try { fileShare.onSessionClosed("退出登录"); } catch (Exception ignore) { }
        }
        // Cancel any in-flight fallback, stop keepalive only if this flow started it, then leave the session.
        cancelFallbackState();
        stopOwnedKeepaliveAsync();
        if ("session".equals(current)) { try { if (ctrl != null) ctrl.disconnect("退出登录", true); } catch (Exception ignore) { } }
        try { shell.connectPage.savePrefsOnExit(); } catch (Exception ignore) { }
        final String oldToken = cfg.token, base = cfg.apiBase;
        cfg.token = null;
        cfg.username = null;
        cfg.email = null;
        saveConfig();
        if (tunnel != null) tunnel.stop();
        shell.refreshAccount();
        showLogin();
        log("已退出登录");
        if (oldToken != null && !oldToken.isEmpty()) {
            ApiClient.logout(base, oldToken, new ApiClient.Cb() {
                @Override public void ok(JsonObject body) { }
                @Override public void fail(String message) { log("服务端注销请求未完成: " + message); }
            });
        }
    }

    void saveConfig() {
        try { cfg.save(Config.dir()); } catch (Exception e) { log("保存配置失败: " + e.getMessage()); }
    }

    // ------------------------------------------------------------------ connection

    void connectTo(String peer, String code) {
        // Switching from an active file-only session to a remote-control session: close the file window and end
        // the file connection first, then resume this connect from onCtrlDisconnected (avoids stale disconnect UI).
        if (fileOnlyActive) {
            pendingSessionConnect = new String[] { peer == null ? "" : peer, code == null ? "" : code };
            closeFileOnlyPanelInternal();
            fileOnlyActive = false; fileOnlyConnected = false;
            if (ctrl != null) { try { ctrl.disconnect("切换到远程控制", false); } catch (Exception ignore) { } }
            return;
        }
        // A fresh manual connection never inherits a previous fallback; if a previous automatic
        // keepalive somehow survived, stop it before starting a new attempt.
        if (fallbackKeepaliveStarted || fallbackActive) { cancelFallbackState(); stopOwnedKeepaliveAsync(); }
        fallbackPeer = peer == null ? "" : peer;
        fallbackCode = code == null ? "" : code;
        fallbackAttempted = false;
        pendingRejectMessage = null;
        try { fileShare.onSessionClosed("重新连接"); } catch (Exception ignore) { }
        String name = null;
        if (cfg.recent != null) {
            for (Config.Recent r : cfg.recent) {
                if (r != null && peer.equals(r.id) && r.name != null && !r.name.trim().isEmpty()) { name = r.name; break; }
            }
        }
        cfg.addRecent(peer, name, false);
        saveConfig();
        shell.connectPage.refreshRecent();
        frames.set(0);
        session.begin(peer, cfg.defaultQuality);
        showSessionView(peer);
        if (ctrl != null) ctrl.connect(peer, code == null ? "" : code);
    }

    void disconnectSession() {
        if (fallbackActive) {
            // Cancel the automatic downgrade (either during RDP startup/polling or during the re-connect).
            final boolean wasReconnecting = fallbackReconnecting;
            cancelFallbackState();
            stopOwnedKeepaliveAsync();
            closeAudio();
            session.setDisconnected("已取消降级进入");
            if ("session".equals(current)) {
                showShellPage("connect");
                shell.connectPage.setConnectMsg("已取消锁屏降级进入", Theme.MUTED);
            }
            if (wasReconnecting && ctrl != null) {
                try { ctrl.disconnect("已取消降级进入", false); } catch (Exception ignore) { }
            }
            return;
        }
        if (ctrl != null) ctrl.disconnect("已手动断开", true);
        else onCtrlDisconnected("已手动断开");
    }

    // ------------------------------------------------------------------ device-list file-only connection (no control画面)

    private FileOnlyPrompt defaultFileOnlyPrompt() {
        return (deviceId, deviceName) -> (String) javax.swing.JOptionPane.showInputDialog(frame,
            "输入设备「" + deviceName + "」的 6 位配对码：\n只建立文件通道，不显示远程画面。",
            "文件互传 · " + deviceName, javax.swing.JOptionPane.PLAIN_MESSAGE, null, null, "");
    }

    void setFileOnlyPromptForTest(FileOnlyPrompt p) { fileOnlyPrompt = p == null ? defaultFileOnlyPrompt() : p; }
    void setFileOnlyConnectHookForTest(java.util.function.BiConsumer<String, String> hook) { fileOnlyConnectTestHook = hook; }
    boolean isFileOnlyActiveForTest() { return fileOnlyActive; }
    boolean isFileOnlyConnectedForTest() { return fileOnlyConnected; }
    FileSharePanel fileOnlyPanelForTest() { return fileOnlyPanel; }

    /** DevicesPage 「连接」: go to the connect page with the device ID prefilled (pairing code still required). */
    void openDeviceConnect(String deviceId, String deviceName) {
        if (closing) return;
        if (deviceId == null || !deviceId.matches("\\d{6,12}")) { log("连接: 设备 ID 不正确: " + deviceId); return; }
        // Close an open file-only window/connection first — connecting is a separate, explicit action.
        if (fileOnlyActive || fileOnlyPanel != null) {
            closeFileOnlyPanelInternal();
            fileOnlyActive = false; fileOnlyConnected = false;
            if (ctrl != null && (ctrl.isConnected() || ctrl.isConnecting())) {
                try { ctrl.disconnect("切换到远程控制", false); } catch (Exception ignore) { }
            }
        }
        showShellPage("connect");
        try { shell.connectPage.prefillPeer(deviceId); } catch (Exception ignore) { }
        log("连接: 已选择设备 " + deviceId + (deviceName == null || deviceName.isEmpty() ? "" : "（" + deviceName + "）"));
    }

    /** DevicesPage 「文件」 button: ask for the pairing code, then open an independent file-only connection. */
    void openDeviceFiles(String deviceId, String deviceName) {
        if (closing) return;
        if (deviceId == null || !deviceId.matches("\\d{6,12}")) { log("文件互传: 设备 ID 不正确: " + deviceId); return; }
        String dn = deviceName == null || deviceName.trim().isEmpty() ? ("设备 " + deviceId) : deviceName.trim();
        String code;
        try { code = fileOnlyPrompt.ask(deviceId, dn); } catch (Exception e) { code = null; }
        if (code == null) { log("文件互传: 已取消"); return; }
        code = code.trim();
        if (!code.matches("\\d{6}")) {
            Dialogs.message(frame, "请输入 6 位数字配对码。", "文件互传", javax.swing.JOptionPane.WARNING_MESSAGE);
            return;
        }
        startFileOnlyConnect(deviceId, dn, code);
    }

    /** Starts (or queues behind an active control connection) the file-only connection and opens the file window. */
    void startFileOnlyConnect(String peer, String name, String code) {
        if (closing) return;
        if (fileOnlyConnectTestHook != null) {
            // ui-smoke seam: record (peer, code) without signaling/WebRTC.
            try { fileOnlyConnectTestHook.accept(peer, code); } catch (Exception ignore) { }
            return;
        }
        if (!SwingUtilities.isEventDispatchThread()) { SwingUtilities.invokeLater(() -> startFileOnlyConnect(peer, name, code)); return; }
        if (ctrl == null) { log("文件互传: 连接引擎未就绪"); return; }
        if (ctrl.isConnected() || ctrl.isConnecting()) {
            // End the current control connection first; the request resumes from onCtrlDisconnected.
            pendingFileOnly = new String[] { peer, name, code };
            try { ctrl.disconnect("切换到文件互传", false); }
            catch (Exception e) { pendingFileOnly = null; log("文件互传: 结束原连接失败: " + e.getMessage()); }
            return;
        }
        closeFileOnlyPanelInternal();
        try { fileShare.onSessionClosed("重新连接"); } catch (Exception ignore) { }
        try { cancelFallbackState(); stopOwnedKeepaliveAsync(); } catch (Exception ignore) { }
        pendingRejectMessage = null;
        closeAudio();
        fileOnlyActive = true;
        fileOnlyConnected = false;
        fileOnlyPeer = peer; fileOnlyName = name; fileOnlyCode = code;
        FileSharePanel p = new FileSharePanel(frame, this, fileShare, name, false);
        p.setOnClosed(this::onFileOnlyPanelClosed);
        fileOnlyPanel = p;
        p.setVisible(true);
        log("文件互传: 正在连接 " + peer + "（仅文件通道，无视频/控制画面）");
        try { ctrl.connectFileOnly(peer, code); } catch (Exception e) { log("文件互传: 发起连接失败: " + e.getMessage()); }
    }

    /** Disposes the file-only window without firing its close callback (switching connections / exit). */
    private void closeFileOnlyPanelInternal() {
        FileSharePanel p = fileOnlyPanel;
        fileOnlyPanel = null;
        if (p != null) { p.setOnClosed(null); try { p.closePanel(); } catch (Exception ignore) { } }
    }

    /** File window closed by the user: end the active file-only connection (EDT). */
    private void onFileOnlyPanelClosed() {
        fileOnlyPanel = null;
        boolean wasActive = fileOnlyActive;
        fileOnlyActive = false;
        fileOnlyConnected = false;
        try { fileShare.onSessionClosed("文件窗口已关闭"); } catch (Exception ignore) { }
        if (wasActive && ctrl != null) {
            log("文件互传: 文件窗口已关闭，断开仅文件连接 " + fileOnlyPeer);
            try { ctrl.disconnect("文件互传已关闭", true); } catch (Exception ignore) { }
        }
    }

    /** Host side: file-only session state — shows "正在与 X 传输文件", never "正在被控制". */
    void onHostFileState(boolean active, String peerId, String detail) {
        log("被控: " + (active ? "文件连接：正在与 " + peerId + " 传输文件（仅文件，非远程控制）" : "文件连接结束")
            + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")"));
        ui(() -> {
            try {
                shell.connectPage.setHostFileState(active, peerId == null ? "" : peerId);
                shell.refreshLocalState();
            } catch (Exception ignore) { }
        });
    }

    /** ControllerEngine: CONNECTED + "xk" DataChannel available; file-only connections start loading here. */
    void onChannelReady() {
        ui(() -> {
            if (closing || !fileOnlyActive) return;
            fileOnlyConnected = true;
            log("文件互传: 数据通道已就绪，开始读取 " + fileOnlyName + "（仅文件连接）");
            FileSharePanel p = fileOnlyPanel;
            if (p != null) p.fileConnectionReady();
        });
    }

    /** Test seam for the post-connect UI flow (no network). */
    void prepareFallbackTest(String peer, String code) {
        fallbackPeer = peer == null ? "" : peer;
        fallbackCode = code == null ? "" : code;
        fallbackAttempted = false;
        pendingRejectMessage = null;
        frames.set(0);
        session.begin(peer, cfg.defaultQuality);
        showSessionView(peer);
    }

    void setFallbackOpsForTest(FallbackOps ops) {
        fallbackOps = ops == null ? defaultFallbackOps() : ops;
    }

    boolean isFallbackActiveForTest() { return fallbackActive; }
    boolean isFallbackReconnectingForTest() { return fallbackReconnecting; }
    boolean isFallbackKeepaliveStartedForTest() { return fallbackKeepaliveStarted; }
    String pendingRejectMessageForTest() { return pendingRejectMessage; }

    private FallbackOps defaultFallbackOps() {
        return new FallbackOps() {
            @Override public void start(String owner, String user, String password) throws Exception {
                KeepaliveClient.start(owner, user, password);
            }
            @Override public KeepaliveClient.Status status(String owner) throws Exception {
                return KeepaliveClient.status(owner);
            }
            @Override public void stop(String owner) throws Exception {
                KeepaliveClient.stop(owner);
            }
            @Override public void reconnect(String peer, String code) {
                if (ctrl != null) ctrl.connect(peer, code);
            }
        };
    }

    void previewSessionForTest(String peer) {
        frames.set(0);
        session.previewForTest(peer);
        showSessionView(peer);
    }

    private void closeAudio() {
        AudioPlayer ap = audioPlayer;
        audioPlayer = null;
        if (ap != null) { try { ap.close(); } catch (Exception ignore) { } }
        session.setAudioPlayer(null);
    }

    // ------------------------------------------------------------------ lock-screen fallback (automatic RDP)

    /**
     * Structured rejection callback from ControllerEngine (fires just before onDisconnected).
     * Only no_screen can trigger the automatic downgrade; every other reason keeps the normal error path.
     */
    void onCtrlRejected(String reason, String message) {
        ui(() -> {
            if (closing) return;
            if (fileOnlyActive) return; // file-only connections never use the lock-screen RDP fallback
            if (!"no_screen".equals(reason)) return;
            if (fallbackActive) return; // a fallback is already running, or this is the re-connect being rejected
            if (!"session".equals(current)) return;
            final String prompt = "对方电脑已锁屏。可在连接页的高级选项里开启「锁屏后继续连接（RDP）」并填写 Windows 账号密码，然后重新连接。";
            if (fallbackAttempted) {
                // Never start a second downgrade within the same user connection attempt (old host still reports no_screen).
                pendingRejectMessage = prompt;
                log("降级进入: 本次连接已尝试过降级，不再重复触发");
                return;
            }
            maybeStartFallbackOrPrompt(prompt, "降级进入: 检测到锁屏 -> 启动 keepalive -> 轮询 -> 重连");
        });
    }

    /** ControllerEngine: WebRTC connected but no video frame arrived within 2.5s. */
    void onCtrlNoFirstFrame(String message) {
        ui(() -> {
            if (closing) return;
            if (fileOnlyActive) return; // file-only connections have no video and no first-frame watchdog
            if (fallbackActive) return;
            if (!"session".equals(current)) return;
            final String prompt = "对方已连接，但还没收到画面（可能已锁屏或会话断开）";
            log("降级进入: " + prompt + (message == null || message.isEmpty() || prompt.equals(message) ? "" : " (" + message + ")"));
            if (fallbackAttempted) {
                pendingRejectMessage = prompt;
                log("降级进入: 本次连接已尝试过降级，不再重复触发");
                return;
            }
            maybeStartFallbackOrPrompt(prompt, "降级进入: 检测到锁屏 -> 启动 keepalive -> 轮询 -> 重连");
        });
    }

    private void maybeStartFallbackOrPrompt(String noFallbackPrompt, String logLine) {
        ConnectPage cp = shell.connectPage;
        boolean enabled = cp.keepSwitch.isSelected();
        String user = cp.keepUser.value().trim();
        String pass = cp.keepPass.value();
        if (!enabled || user.isEmpty() || pass.isEmpty()) {
            pendingRejectMessage = noFallbackPrompt;
            log("降级进入: 未开启或缺少 Windows 账号密码，不自动启动");
            return;
        }
        fallbackActive = true;
        fallbackReconnecting = false;
        fallbackKeepaliveStarted = false;
        fallbackAttempted = true;
        fallbackStartAt = System.currentTimeMillis();
        pendingRejectMessage = null;
        final long token = ++fallbackToken;
        log(logLine);
        session.showFallbackProgress("正在切换到锁屏后的桌面", "使用你保存的 Windows 账号继续连接，可能需要几秒", "正在切换…");
        startFallbackKeepalive(token, user, pass);
    }

    private void startFallbackKeepalive(final long token, final String user, final String pass) {
        final String owner = cfg.id;
        new Thread(() -> {
            String err = null;
            try { fallbackOps.start(owner, user, pass); }
            catch (Exception ex) { err = errorText(ex); }
            final String e = err;
            ui(() -> {
                if (token != fallbackToken || !fallbackActive) {
                    // Cancelled while the start request was in flight: if it actually started, stop it again.
                    if (e == null) stopKeepaliveQuietly(owner);
                    return;
                }
                if (e != null) { failFallback("降级进入失败：" + e); return; }
                fallbackKeepaliveStarted = true;
                fallbackStartAt = System.currentTimeMillis();
                log("降级进入: keepalive 启动请求成功，开始轮询状态");
                session.showFallbackProgress("正在切换到锁屏后的桌面", "正在准备锁屏后的连接，请稍候", "正在切换…");
                startFallbackPolling(token);
            });
        }, "fallback-start").start();
    }

    private void startFallbackPolling(final long token) {
        stopFallbackPollTimer();
        fallbackPollInFlight = false;
        final int interval = (int) Math.max(100L, Math.min(Integer.MAX_VALUE, fallbackPollMs));
        fallbackPollTimer = new Timer(interval, e -> {
            if (token != fallbackToken || !fallbackActive) { ((Timer) e.getSource()).stop(); return; }
            if (fallbackReconnecting) { stopFallbackPollTimer(); return; }
            if (System.currentTimeMillis() - fallbackStartAt > fallbackTimeoutMs) {
                stopFallbackPollTimer();
                failFallback("降级进入失败：等待 RDP 就绪超时（" + (fallbackTimeoutMs / 1000) + " 秒）");
                return;
            }
            if (fallbackPollInFlight) return;
            fallbackPollInFlight = true;
            final String owner = cfg.id;
            new Thread(() -> {
                KeepaliveClient.Status st = null;
                String err = null;
                try { st = fallbackOps.status(owner); }
                catch (Exception ex) { err = errorText(ex); }
                final KeepaliveClient.Status s = st;
                final String er = err;
                ui(() -> {
                    fallbackPollInFlight = false;
                    if (token != fallbackToken || !fallbackActive || fallbackReconnecting) return;
                    if (er != null) { log("降级进入: 轮询暂时失败 " + er); return; } // the overall timeout still applies
                    handleFallbackStatus(token, s);
                });
            }, "fallback-poll").start();
        });
        fallbackPollTimer.setInitialDelay(Math.min(interval, 500));
        fallbackPollTimer.start();
    }

    private void handleFallbackStatus(long token, KeepaliveClient.Status s) {
        if (s == null || s.state == null) return;
        switch (s.state) {
            case "running":
                stopFallbackPollTimer();
                fallbackReconnecting = true;
                log("降级进入: RDP 运行中（" + s.width + "x" + s.height + "），重新发起 connect 配对");
                session.showFallbackProgress("正在切换到锁屏后的桌面", "锁屏后的连接已就绪，正在重新连接…", "正在重新连接…");
                final String peer = fallbackPeer, code = fallbackCode;
                try { fallbackOps.reconnect(peer, code); }
                catch (Exception ex) { failFallback("降级进入失败：重新连接发起失败 " + errorText(ex)); }
                break;
            case "failed":
                failFallback("降级进入失败：" + (s.message == null || s.message.isEmpty() ? "RDP 启动失败" : s.message));
                break;
            case "stopped":
                // The status endpoint may briefly report the previous stopped state right after start.
                if (System.currentTimeMillis() - fallbackStartAt < 5000) break;
                failFallback("降级进入失败：RDP 会话未启动（stopped）");
                break;
            default:
                break; // starting/stopping → keep polling until running or timeout
        }
    }

    /** Terminal failure of the automatic downgrade: stop RDP (if we started it), show the Chinese reason, return to connect page. */
    private void failFallback(String userMessage) {
        fallbackActive = false;
        fallbackReconnecting = false;
        stopFallbackPollTimer();
        fallbackToken++;
        fallbackPollInFlight = false;
        log("降级进入: " + userMessage);
        stopOwnedKeepaliveAsync();
        pendingRejectMessage = null;
        closeAudio();
        session.setDisconnected(userMessage);
        if ("session".equals(current)) {
            showShellPage("connect");
            shell.connectPage.setConnectMsg(userMessage, Theme.RED);
        }
    }

    private void cancelFallbackState() {
        fallbackActive = false;
        fallbackReconnecting = false;
        stopFallbackPollTimer();
        fallbackToken++;
        fallbackPollInFlight = false;
    }

    private void stopFallbackPollTimer() {
        if (fallbackPollTimer != null) { fallbackPollTimer.stop(); fallbackPollTimer = null; }
    }

    /** Calls /signal/keepalive/stop only when this connection flow started the RDP session. */
    private void stopOwnedKeepaliveAsync() {
        if (!fallbackKeepaliveStarted) return;
        fallbackKeepaliveStarted = false;
        final String owner = cfg.id;
        final FallbackOps ops = fallbackOps;
        log("降级进入: 停止 keepalive（owner=" + owner + "）");
        Thread t = new Thread(() -> {
            try { ops.stop(owner); }
            catch (Exception e) { log("降级进入: 停止 keepalive 失败: " + errorText(e)); }
        }, "fallback-stop");
        t.setDaemon(true);
        t.start();
    }

    private void stopKeepaliveQuietly(String owner) {
        final FallbackOps ops = fallbackOps;
        try {
            Thread t = new Thread(() -> { try { ops.stop(owner); } catch (Exception ignore) { } }, "fallback-stop-quiet");
            t.setDaemon(true);
            t.start();
        } catch (Exception ignore) { }
    }

    /** Exit path: stop the RDP session if this flow owned it (best effort, short wait before System.exit). */
    private void stopFallbackOnExit() {
        cancelFallbackState();
        if (!fallbackKeepaliveStarted) return;
        fallbackKeepaliveStarted = false;
        final String owner = cfg.id;
        final FallbackOps ops = fallbackOps;
        log("降级进入: 应用退出，停止 keepalive（owner=" + owner + "）");
        Thread t = new Thread(() -> {
            try { ops.stop(owner); }
            catch (Exception e) { log("降级进入: 停止 keepalive 失败: " + errorText(e)); }
        }, "fallback-stop-exit");
        t.setDaemon(true);
        t.start();
        try { t.join(700); } catch (InterruptedException ignore) { }
    }

    private static String errorText(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        return m == null || m.trim().isEmpty() ? t.getClass().getSimpleName() : m.trim();
    }

    // ------------------------------------------------------------------ engine callbacks

    void onSignalStatus(boolean online, String text) {
        log("信令: " + (online ? "在线" : "离线") + (text == null || text.isEmpty() ? "" : " · " + text));
        ui(() -> {
            titleBar.setOnlineState(online);
            titleBar.setStatus(viewStatusText());
            shell.setSignalOnline(online);
            statusBar.setOnline(online);
            if (online && Main.AUTO_PEER != null && !autoDone) {
                autoDone = true;
                if (!"shell".equals(current) && !"session".equals(current)) {
                    shell.refreshAccount();
                    showShellPage("connect");
                }
                log("自动连接 " + Main.AUTO_PEER);
                connectTo(Main.AUTO_PEER, Main.AUTO_CODE);
            }
            updateTitleStatus();
        });
    }

    void onSignalError(String text) {
        log("信令: " + text);
    }

    void onHostStatus(String text) {
        log("被控状态: " + text);
    }

    void onHostState(boolean controlled, String peerId, String detail) {
        log("被控: " + (controlled ? "正在被 " + peerId + " 控制" : "空闲") + (detail == null ? "" : " (" + detail + ")"));
        ui(() -> {
            shell.connectPage.markHostState(controlled, peerId, detail);
            shell.refreshLocalState();
        });
    }

    void onCtrlStatus(String text) {
        log("状态: " + text);
    }

    void onCtrlConnected() {
        ui(() -> {
            if (fileOnlyActive) {
                // File-only: no session/control UI. onChannelReady() starts loading the file list.
                fileOnlyConnected = true;
                log("文件互传: WebRTC 已连接，等待数据通道就绪（仅文件）");
                return;
            }
            if (fallbackActive) {
                fallbackActive = false;
                fallbackReconnecting = false;
                stopFallbackPollTimer();
                fallbackToken++;
                fallbackPollInFlight = false;
                log("降级进入: RDP 就绪后重新连接成功，进入远程会话");
            }
            log("视频控制通道已连接");
            session.setConnected();
        });
    }

    void onCtrlDisconnected(final String reason) {
        ui(() -> {
            if (closing) return;
            // ---- independent file-only connection (device-list 「文件」): never enters the control session UI ----
            if (fileOnlyActive) {
                fileOnlyActive = false;
                fileOnlyConnected = false;
                String reasonText = reason == null || reason.isEmpty() ? "连接已断开" : reason;
                log("文件互传: 仅文件连接结束: " + reasonText);
                try { fileShare.onSessionClosed("会话已断开"); } catch (Exception ignore) { }
                FileSharePanel p = fileOnlyPanel;
                if (p != null) p.fileConnectionFailed(reasonText);
                if (pendingFileOnly != null) {
                    String[] pf = pendingFileOnly; pendingFileOnly = null;
                    startFileOnlyConnect(pf[0], pf[1], pf[2]);
                } else if (pendingSessionConnect != null) {
                    String[] pc = pendingSessionConnect; pendingSessionConnect = null;
                    connectTo(pc[0], pc[1]);
                }
                return;
            }
            // File transfers belong to the session: drop state, delete unfinished download .part files.
            try { fileShare.onSessionClosed("会话已断开"); } catch (Exception ignore) { }
            if (fallbackActive) {
                if (!fallbackReconnecting) {
                    // Initial normal connect was rejected with no_screen; RDP downgrade is in progress.
                    log("降级进入: 初始连接因锁屏被拒绝，等待 RDP 就绪后自动重连");
                    return;
                }
                // The automatic re-connect after RDP became ready failed / was cancelled.
                fallbackActive = false;
                fallbackReconnecting = false;
                stopFallbackPollTimer();
                fallbackToken++;
                fallbackPollInFlight = false;
                stopOwnedKeepaliveAsync();
                pendingRejectMessage = null;
                closeAudio();
                session.setDisconnected(reason);
                String msg = "降级进入失败：" + (reason == null ? "" : reason);
                log("降级进入: " + msg);
                if ("session".equals(current)) {
                    showShellPage("connect");
                    shell.connectPage.setConnectMsg(msg, Theme.RED);
                }
                return;
            }
            closeAudio();
            session.setDisconnected(reason);
            // Normal session end: stop RDP only if this connection flow started the downgrade.
            stopOwnedKeepaliveAsync();
            if ("session".equals(current)) {
                showShellPage("connect");
                boolean manual = reason != null && (reason.contains("已手动断开") || reason.contains("退出登录"));
                String msg = pendingRejectMessage != null ? pendingRejectMessage
                    : ((manual ? "已断开：" : "连接失败：") + (reason == null ? "" : reason));
                java.awt.Color col = pendingRejectMessage != null ? new Color(0xB77A1E) : (manual ? Theme.MUTED : Theme.RED);
                pendingRejectMessage = null;
                shell.connectPage.setConnectMsg(msg, col);
            } else {
                pendingRejectMessage = null;
                log("连接结束: " + reason);
            }
            if (pendingSessionConnect != null) {
                String[] pc = pendingSessionConnect; pendingSessionConnect = null;
                connectTo(pc[0], pc[1]);
            } else if (pendingFileOnly != null) {
                String[] pf = pendingFileOnly; pendingFileOnly = null;
                startFileOnlyConnect(pf[0], pf[1], pf[2]);
            }
        });
    }

    void onVideo(final RemoteVideo video) {
        log("收到远端视频轨");
        video.onFrame((VideoFrame frame) -> {
            try {
                int w = frame.buffer.getWidth(), h = frame.buffer.getHeight();
                int n = frames.incrementAndGet();
                if (n == 1) log("收到首帧画面 " + w + "x" + h);
                session.showFrame(frame);
            } catch (Exception ignore) { }
        });
    }

    void onAudio(final RemoteAudio audio) {
        log("收到远端音频轨，开始播放");
        try {
            AudioPlayer old = audioPlayer;
            if (old != null) { try { old.close(); } catch (Exception ignore) { } }
            final AudioPlayer ap = new AudioPlayer(audio, line -> log("音频: " + line));
            audioPlayer = ap;
            ui(() -> session.setAudioPlayer(ap));
        } catch (Exception e) {
            log("音频播放启动失败: " + e.getMessage());
        }
    }

    void onTransport(final String text) {
        log("传输方式: " + text);
        ui(() -> {
            session.setTransport(text);
            if (ctrl != null && ctrl.targetId() != null) shell.connectPage.markRecentLan(ctrl.targetId(), text != null && text.contains("LAN"));
        });
    }

    void onVideoStats(final String codec, final int width, final int height, final double fps, final long kbps) {
        ui(() -> {
            session.setStats(codec, width, height, fps, kbps);
            session.setNetVideoStats(fps, kbps / 1000.0);
        });
    }

    void onLatency(final double rttMs) {
        ui(() -> session.setLatencyMs(rttMs));
    }

    void onPacketLoss(final double lossPct) {
        ui(() -> session.setPacketLossPct(lossPct));
    }

    void onFrameDelay(final double frameDelayMs) {
        ui(() -> session.setFrameDelayMs(frameDelayMs));
    }

    void onCursor(final int x, final int y, final int sw, final int sh, final boolean visible) {
        ui(() -> session.setRemoteCursor(x, y, sw, sh, visible));
    }

    private static int intField(JsonObject m, String key, int def) {
        try {
            return m.has(key) && !m.get(key).isJsonNull() && m.get(key).isJsonPrimitive() ? m.get(key).getAsInt() : def;
        } catch (Exception e) { return def; }
    }

    void onChannelBinary(final byte[] data) {
        // Binary DataChannel frames: FSDL chunks for FileShareController (runs on the WebRTC callback thread).
        try { fileShare.onBinary(data); } catch (Exception ignore) { }
    }

    void onChannelText(final String text) {
        try {
            JsonObject m = JsonParser.parseString(text).getAsJsonObject();
            String fsType = m.has("t") && m.get("t").isJsonPrimitive() ? m.get("t").getAsString() : "";
            if (fsType.startsWith("fs_")) {
                fileShare.onText(m);
                return;
            }
            if (fileOnlyActive) return; // file-only: only fs_* messages are relevant (no screen/quality handling)
            if (m.has("t") && "screen_state".equals(m.get("t").getAsString())) {
                final boolean off = m.has("off") && m.get("off").isJsonPrimitive() && m.get("off").getAsBoolean();
                final boolean ok = m.has("ok") && m.get("ok").isJsonPrimitive() && m.get("ok").getAsBoolean();
                final String err = m.has("err") && m.get("err").isJsonPrimitive() ? m.get("err").getAsString() : "";
                ui(() -> session.setHostScreenState(off, ok, err));
                return;
            }
            if (m.has("t") && "region_state".equals(m.get("t").getAsString())) {
                final int rx = intField(m, "x", 0), ry = intField(m, "y", 0), rw = intField(m, "w", 0), rh = intField(m, "h", 0);
                final boolean ra = m.has("active") && m.get("active").isJsonPrimitive() && m.get("active").getAsBoolean();
                final String rerr = m.has("err") && m.get("err").isJsonPrimitive() ? m.get("err").getAsString() : "";
                log("局部区域: 主机回复 " + rx + "," + ry + " " + rw + "x" + rh + " active=" + ra + (rerr.isEmpty() ? "" : " err=" + rerr));
                ui(() -> session.onHostRegionState(rx, ry, rw, rh, ra, rerr));
                return;
            }
            if (m.has("t") && "quality_state".equals(m.get("t").getAsString())) {
                final int w = m.get("width").getAsInt(), h = m.get("height").getAsInt(), f = m.get("fps").getAsInt();
                final boolean remote = m.has("remote") && m.get("remote").getAsBoolean();
                final String backend = m.has("backend") ? m.get("backend").getAsString() : "";
                final boolean auto = m.has("auto") && m.get("auto").isJsonPrimitive() && m.get("auto").getAsBoolean();
                final String tier = m.has("tier") && m.get("tier").isJsonPrimitive() ? m.get("tier").getAsString() : "";
                String bl = "gdi".equals(backend) ? "GDI" : ("wgc".equals(backend) ? "WGC/GPU" : ("dxgi".equals(backend) ? "DXGI/GPU" : "原生/GPU"));
                final int screenW = intField(m, "screenW", 0), screenH = intField(m, "screenH", 0);
                final int pxW = intField(m, "screenPxW", 0), pxH = intField(m, "screenPxH", 0);
                final int maxW = intField(m, "maxW", 0), maxH = intField(m, "maxH", 0), maxFps = intField(m, "maxFps", 0);
                ui(() -> session.setHostScreenPixels(pxW, pxH));
                final int effFps = intField(m, "effFps", 0);
                final double contentFps = m.has("contentFps") && m.get("contentFps").isJsonPrimitive() ? m.get("contentFps").getAsDouble() : -1;
                String q = w + "x" + h + " @ " + f + "fps · " + bl + " · " + (remote ? "保活/RDP" : "正常模式")
                    + (auto ? " · 自动降档(" + tier + ")" : "")
                    + (effFps > 0 ? " · 实际 " + effFps + "fps" : "")
                    + (contentFps >= 0 ? "（内容 " + String.format(java.util.Locale.ROOT, "%.1f", contentFps) + "fps）" : "")
                    + (screenW > 0 ? " · caps screen=" + screenW + "x" + screenH + " max=" + maxW + "x" + maxH + "@" + maxFps : "");
                log("画质生效: " + q);
                ui(() -> session.setQualityState(w, h, f, remote, backend, auto, tier, screenW, screenH, maxW, maxH, maxFps));
            }
        } catch (Exception ignore) { }
    }

    // ------------------------------------------------------------------ test helpers

    void shutdownForTest() {
        closeApp();
    }
}
