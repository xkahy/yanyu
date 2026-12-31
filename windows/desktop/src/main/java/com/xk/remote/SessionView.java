package com.xk.remote;

import dev.onvoid.webrtc.client.swing.VideoView;
import dev.onvoid.webrtc.media.video.VideoFrame;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JSeparator;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RadialGradientPaint;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Ellipse2D;

/**
 * Full-window remote session: WebRTC video stage with a floating dark toolbar at the top
 * (no bottom text bar — the physical keyboard is forwarded directly).
 */
final class SessionView extends JPanel {
    private final UiApp app;
    private final Stage stage = new Stage();
    private final VideoView videoView = new VideoView();
    private final Watermark watermark = new Watermark();
    private final Toolbar toolbar = new Toolbar();
    private final JLabel statusLabel = new JLabel("正在连接…");
    private final GradientTag transportTag = new GradientTag("选择线路…", "wifi");
    private final JLabel codecLabel = new JLabel("H.264 · 等待画面");
    private final JLabel qualityHint = new JLabel("画质");
    private volatile int targetFpsShown = 0;
    private volatile double actualFpsShown = 0;
    private long lowFpsStartMs = 0;
    private boolean lowFpsWarned = false;

    private void updateFpsHint() {
        if (targetFpsShown <= 0) { qualityHint.setText("画质"); qualityHint.setToolTipText(null); return; }
        int af = (int) Math.round(actualFpsShown);
        String full = "目标 " + targetFpsShown + " · 实际 " + (actualFpsShown > 0 ? af + " fps" : "--");
        String compact = "目标" + targetFpsShown + "/" + (actualFpsShown > 0 ? af + "fps" : "--");
        if (lowFpsWarned) {
            qualityHint.setText(compact + "⚠");
            qualityHint.setToolTipText("当前受采集/编码/带宽限制，实际 " + af + " fps（目标 " + targetFpsShown + "）");
        } else {
            qualityHint.setText(compact);
            qualityHint.setToolTipText(full);
        }
        qualityHint.revalidate();
    }

    int targetFpsForTest() { return targetFpsShown; }
    double actualFpsForTest() { return actualFpsShown; }
    boolean lowFpsWarnedForTest() { return lowFpsWarned; }
    private final JLabel latencyLabel = new JLabel("延迟 --");
    private volatile double latencyMs = -1, packetLossPct = -1;
    private volatile long latencyAt = 0;
    private volatile String autoQualityText = null; // non-null while the host reports adaptive degradation
    private Timer latencyTimer;
    private String lastHandleText = "";

    // ---- extended network panel (toggleable) ----
    private final NetToggle netToggle = new NetToggle();
    private JPanel netPanel;
    private JLabel netRtt, netFrm, netFps, netMbps, netLoss, netRoute;
    private volatile double netFpsVal = -1, netMbpsVal = -1, netFrameDelayMs = -1;
    private volatile long netStatsAt = 0, frameDelayAt = 0;

    // ---- remote cursor overlay (sent on the data channel by the host) ----
    private CursorOverlay cursorOverlay;
    private volatile boolean cursorActive = false, remoteCursorVisible = true;
    private volatile double cursorNx = 0, cursorNy = 0;
    private volatile boolean hostCurKnown = false;
    private volatile int hostCurX = 0, hostCurY = 0, hostCurSW = 1920, hostCurSH = 1080;

    // ---- partial-region rendering / selection (1.5.21) ----
    private Ui.FlatButton regionBtn, regionFullBtn;
    private JLabel regionBadge, regionNotice;
    private RegionSelector regionSelector;
    private volatile boolean regionSelecting = false, regionActive = false;
    private volatile int regionPxX = 0, regionPxY = 0, regionPxW = 0, regionPxH = 0;
    private volatile double[] regionSelN = null; // remembered selection for this session (normalized in full-screen picture)
    private volatile int hostPxW = 0, hostPxH = 0; // true host screen px (quality_state screenPxW/H)
    private Timer regionReplyTimer, regionNoticeTimer;
    private java.util.function.Consumer<com.google.gson.JsonObject> regionSendHookForTest = null;
    private static final java.awt.Cursor BLANK_CURSOR = java.awt.Toolkit.getDefaultToolkit().createCustomCursor(
        new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB), new java.awt.Point(0, 0), "yanyu-blank");
    /**
     * Quality tiers sent over the data channel as {t:"quality", fps, width, height}.
     * 0..2 are available in every mode; 3 (1080P 120) and 4 (4K 120) only exist in normal console mode.
     */
    private static final String[] TIER_LABELS = { "720P 30 帧", "1080P 30 帧", "1080P 60 帧", "1080P 120 帧", "1440P 60 帧", "1440P 120 帧", "4K 120 帧" };
    private static final int[] TIER_FPS = { 30, 30, 60, 120, 60, 120, 120 };
    private static final int[] TIER_W = { 1280, 1920, 1920, 1920, 2560, 2560, 3840 };
    private static final int[] TIER_H = { 720, 1080, 1080, 1080, 1440, 1440, 2160 };
    private TierMenu qualityMenu;
    private Ui.FlatButton zoomBtn, soundBtn, keyboardBtn, disconnectBtn, collapseBtn;
    // 文件互传 is an independent file-only connection opened from the device list (not part of the remote-control
    // session). The control toolbar intentionally has no 「文件」 button anymore.
    /** True while low-priority toolbar labels are hidden to keep every button usable in a narrow window. */
    private boolean toolbarCompact = false;
    private volatile boolean hostScreenOff = false;
    private Ui.RoundedPanel muteTag;
    private JLabel muteLabel;
    private final MiniHandle handle = new MiniHandle();
    private boolean toolbarCollapsed = false;
    private String plainStatus = "正在连接…";
    private String transportRaw = "";
    private String transportShort = "";

    private volatile int videoW = 0, videoH = 0, frameCount = 0;
    private volatile boolean fit = true, inputEnabled = true, muted = false, connected = false, hasFrame = false;
    private int selectedQuality = 1;
    private int preferredQuality = 1; // user's selected/default tier; restored when caps/route allow it again
    private boolean autoMode = true;  // client auto: picks recommended tier from caps + remote + route
    private JPanel qualityPopover;
    private Ui.Switch qualityAutoSwitch;
    private JLabel qualityModeLabel, qualityCurrentLabel;
    private QualityOption res720, res1080, res1440, res4k, fps30, fps60, fps120;
    private java.awt.event.AWTEventListener qualityOutsideListener;
    private String currentCodec = "H.264";
    private int lastQualityW = 0, lastQualityH = 0, lastQualityFps = 0;
    private boolean hostRemoteKnown = false, hostRemote = false;
    private boolean hostCapsKnown = false;
    private int hostScreenW = 1920, hostScreenH = 1080, hostMaxW = 1920, hostMaxH = 1080, hostMaxFps = 60;
    private int qualityFallbacks = 0;
    private boolean gotStats = false;
    private AudioPlayer audioPlayer;
    private String peer = "";

    SessionView(UiApp app) {
        super(new BorderLayout());
        this.app = app;
        setOpaque(false);

        videoView.setVisible(false);
        videoView.setFocusable(true);
        videoView.setFocusTraversalKeysEnabled(false);
        attachInput();

        buildToolbar();
        buildMuteTag();
        buildNetworkPanel();
        buildQualityPopover();
        cursorOverlay = new CursorOverlay();
        cursorOverlay.setVisible(false);
        regionSelector = new RegionSelector();
        regionSelector.setVisible(false);
        regionNotice = new JLabel("");
        regionNotice.setName("regionNotice");
        regionNotice.setOpaque(true);
        regionNotice.setBackground(new Color(0x0E, 0x12, 0x1C, 236));
        regionNotice.setForeground(new Color(0xF4, 0xF6, 0xFB));
        regionNotice.setFont(Theme.ui(Theme.FS_CAPTION));
        regionNotice.setBorder(new EmptyBorder(5, 12, 5, 12));
        regionNotice.setVisible(false);

        stage.setLayout(null);
        stage.add(videoView);
        stage.add(cursorOverlay);
        stage.add(regionSelector);
        stage.add(watermark);
        stage.add(toolbar);
        stage.add(muteTag);
        stage.add(netPanel);
        stage.add(qualityPopover);
        handle.setName("toolbarHandle");
        handle.setToolTipText("点击展开会话工具条");
        handle.setVisible(false);
        handle.addActionListener(e -> setToolbarCollapsed(false));
        stage.add(handle);
        stage.add(regionNotice);
        add(stage, BorderLayout.CENTER);
        watermark.setVisible(true);
        watermark.set("远程画面 · 等待连接", "正在建立加密连接…");
        updateStatus("正在连接…", new Color(0xFFC857));
        latencyTimer = new Timer(1000, e -> refreshLatencyFreshness());
        latencyTimer.setRepeats(true);
        latencyTimer.start();
    }

    // ------------------------------------------------------------------ toolbar

    private void buildToolbar() {
        statusLabel.setFont(Theme.bold(11f));
        statusLabel.setForeground(new Color(0xF4F6FB));
        statusLabel.setName("sessionStatus");
        codecLabel.setFont(Theme.ui(10.5f));
        codecLabel.setForeground(new Color(0xB7C0D4));
        codecLabel.setName("sessionCodec");
        qualityHint.setFont(Theme.ui(10f));
        qualityHint.setForeground(new Color(0xB7C0D4));
        latencyLabel.setFont(Theme.ui(10.5f));
        latencyLabel.setForeground(new Color(0xB7C0D4));
        latencyLabel.setName("sessionLatency");
        latencyLabel.setToolTipText("连接往返延迟与丢包率");
        netToggle.setName("networkToggle");
        netToggle.setToolTipText("显示/隐藏网络状态面板（延迟、帧率、码率、丢包、线路）");
        netToggle.addActionListener(e -> setNetworkPanelVisible(!netPanel.isVisible()));

        zoomBtn = new Ui.FlatButton("适应窗口", Ui.BtnStyle.DARK, IconFactory.icon("zoom", 14, new Color(0xE9EDF7)), false)
            .font(10.5f).padding(7, 5).radius(9).noFocus();
        zoomBtn.setName("sessionZoom");
        zoomBtn.setToolTipText("点击切换：适应窗口 / 实际大小");
        zoomBtn.addActionListener(e -> {
            fit = !fit;
            zoomBtn.setText(fit ? "适应窗口" : "实际大小");
            stage.revalidate(); stage.repaint();
            focusVideo();
        });

        soundBtn = new Ui.FlatButton("控制端有声", Ui.BtnStyle.DARK_GREEN, IconFactory.icon("speaker", 14, new Color(0xD9F8EA)), false)
            .font(10.5f).padding(7, 5).radius(9).noFocus();
        soundBtn.setName("sessionSound");
        soundBtn.setToolTipText("切换控制端声音（不影响远端采集）");
        soundBtn.addActionListener(e -> setMuted(!muted));

        keyboardBtn = new Ui.FlatButton("键盘", Ui.BtnStyle.DARK, IconFactory.icon("keyboard", 14, new Color(0xE9EDF7)), false)
            .font(10.5f).padding(7, 5).radius(9).noFocus();
        keyboardBtn.setName("sessionKeyboard");
        keyboardBtn.setToolTipText("关闭后不再向远端发送键盘按键");
        keyboardBtn.addActionListener(e -> {
            inputEnabled = !inputEnabled;
            keyboardBtn.setText(inputEnabled ? "键盘" : "键盘已关");
            app.log(inputEnabled ? "已开启键盘注入" : "已关闭键盘注入");
            focusVideo();
        });


        // 区域 (1.5.21): select a rectangle on the picture; the host encodes only that region (zero mode).
        regionBtn = new Ui.FlatButton("区域", Ui.BtnStyle.DARK, IconFactory.icon("monitor", 14, new Color(0xE9EDF7)), false)
            .font(10.5f).padding(7, 5).radius(9).noFocus();
        regionBtn.setName("sessionRegion");
        regionBtn.setToolTipText("在画面上框选一块区域，只显示并传输这块画面");
        regionBtn.addActionListener(e -> toggleRegionSelection());
        regionFullBtn = new Ui.FlatButton("全屏", Ui.BtnStyle.DARK, null, false).font(10.5f).padding(7, 5).radius(9).noFocus();
        regionFullBtn.setName("regionFull");
        regionFullBtn.setToolTipText("退出区域模式，恢复整屏画面");
        regionFullBtn.setVisible(false);
        regionFullBtn.addActionListener(e -> exitRegionMode());
        regionBadge = new JLabel("");
        regionBadge.setName("regionBadge");
        regionBadge.setFont(Theme.bold(9.75f));
        regionBadge.setForeground(new Color(0xC6BDFF));
        regionBadge.setBorder(new EmptyBorder(0, 6, 0, 6));
        regionBadge.setVisible(false);

        disconnectBtn = new Ui.FlatButton("断开", Ui.BtnStyle.DARK_DANGER, IconFactory.icon("disconnect", 14, new Color(0xFF9E93)), false)
            .font(10.5f).padding(7, 5).radius(9).noFocus();
        disconnectBtn.setName("sessionDisconnect");
        disconnectBtn.addActionListener(e -> app.disconnectSession());

        collapseBtn = new Ui.FlatButton("收起", Ui.BtnStyle.DARK, IconFactory.icon("chevronUp", 13, new Color(0xE9EDF7)), false)
            .font(10.5f).padding(7, 5).radius(9).noFocus();
        collapseBtn.setName("toolbarCollapse");
        collapseBtn.setToolTipText("收起工具条，减少对远程画面的遮挡");
        collapseBtn.addActionListener(e -> setToolbarCollapsed(true));

        qualityMenu = new TierMenu();
        qualityMenu.setName("qualityMenu");
        qualityMenu.setEnabled(false);

        toolbar.setName("sessionToolbar");
        toolbar.setLayout(new BoxLayout(toolbar, BoxLayout.X_AXIS));
        toolbar.setBorder(new EmptyBorder(0, 14, 0, 10));
        toolbar.add(statusLabel);
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(vline());
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(transportTag);
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(codecLabel);
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(latencyLabel);
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(netToggle);
        toolbar.add(Box.createHorizontalStrut(8));
        toolbar.add(vline());
        toolbar.add(Box.createHorizontalStrut(2));
        qualityHint.setFont(Theme.ui(Theme.FS_CAPTION));
        toolbar.add(qualityHint);
        toolbar.add(Box.createHorizontalStrut(2));
        toolbar.add(qualityMenu);
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(zoomBtn);
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(soundBtn);
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(keyboardBtn);
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(regionBtn);
        toolbar.add(Box.createHorizontalStrut(3));
        toolbar.add(regionBadge);
        toolbar.add(Box.createHorizontalStrut(3));
        toolbar.add(regionFullBtn);
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(vline());
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(disconnectBtn);
        toolbar.add(Box.createHorizontalStrut(4));
        toolbar.add(collapseBtn);

        for (java.awt.Component c : toolbar.getComponents()) {
            if (c instanceof JComponent) cap((JComponent) c, c.getPreferredSize().height);
        }
        capHeight(statusLabel, 20);
        capHeight(codecLabel, 20);
        capHeight(latencyLabel, 20);
        capHeight(qualityHint, 20);
        capHeight(qualityMenu, 30);
        capHeight(netToggle, 30);
        capHeight(zoomBtn, 30); capHeight(soundBtn, 30); capHeight(keyboardBtn, 30);
        capHeight(regionBtn, 30); capHeight(regionFullBtn, 30); cap(regionBadge, 20);
        capHeight(disconnectBtn, 30); capHeight(collapseBtn, 30);
        setQualityButtonsEnabled(false);
        soundBtn.setEnabled(false);
        keyboardBtn.setEnabled(false);
    }

    /**
     * Keeps the floating toolbar usable in narrow windows: when the full toolbar would not fit, hide the
     * secondary labels (codec / latency / quality hint / network toggle) but keep every action button visible.
     * The full width is summed over all components so the decision does not oscillate after hiding them.
     */
    private int toolbarFullWidth() {
        java.awt.Insets in = toolbar.getInsets();
        int w = in.left + in.right;
        for (Component c : toolbar.getComponents()) {
            // Region-only extras (badge / 全屏) only count while visible; otherwise the inactive toolbar keeps fitting 1180.
            if ((c == regionBadge || c == regionFullBtn) && !c.isVisible()) continue;
            w += c.getPreferredSize().width;
        }
        return w;
    }

    private void applyToolbarCompact() {
        boolean compact = toolbarCompact;
        codecLabel.setVisible(!compact);
        latencyLabel.setVisible(!compact);
        qualityHint.setVisible(!compact);
        netToggle.setVisible(!compact);
        if (compact && netPanel != null && netPanel.isVisible()) setNetworkPanelVisible(false);
        toolbar.revalidate();
        toolbar.repaint();
        handle.revalidate();
        handle.repaint();
    }

    boolean toolbarCompactForTest() { return toolbarCompact; }

    // ------------------------------------------------------------------ collapsible toolbar

    void setToolbarCollapsed(boolean collapsed) {
        if (toolbarCollapsed == collapsed) return;
        toolbarCollapsed = collapsed;
        applyToolbarState();
    }

    boolean isToolbarCollapsed() { return toolbarCollapsed; }

    private void applyToolbarState() {
        toolbar.setVisible(!toolbarCollapsed);
        handle.setVisible(toolbarCollapsed);
        if (toolbarCollapsed && netPanel != null && netPanel.isVisible()) setNetworkPanelVisible(false);
        if (toolbarCollapsed) closeQualityPopover();
        handle.revalidate();
        handle.repaint();
        stage.revalidate();
        stage.repaint();
    }

    static String shortTransport(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty() || "-".equals(t) || "选择线路…".equals(t)) return "";
        t = t.replace("(", " ").replace(")", " ").replace("（", " ").replace("）", " ").replaceAll("\\s+", " ").trim();
        return t;
    }

    /** Text shown on the small handle while the toolbar is collapsed, e.g. 「已连接 · 局域网 LAN · 23ms」. */
    String handleText() {
        String t = plainStatus == null || plainStatus.isEmpty() ? "正在连接…" : plainStatus;
        if (connected) {
            if (transportShort != null && !transportShort.isEmpty()) t += " · " + transportShort;
            t += " · " + (latencyFresh() ? (Math.round(latencyMs) + "ms") : "--ms");
        }
        return t;
    }

    // ---- latency display (data-channel RTT + optional WebRTC packet loss) ----

    void setLatencyMs(double rttMs) {
        if (!Double.isFinite(rttMs) || rttMs < 0) return;
        latencyMs = rttMs;
        latencyAt = System.currentTimeMillis();
        updateLatencyDisplay();
    }

    void setPacketLossPct(double lossPct) {
        if (!Double.isFinite(lossPct) || lossPct < 0) return;
        packetLossPct = Math.min(100.0, lossPct);
        netStatsAt = System.currentTimeMillis();
        updateLatencyDisplay();
    }

    boolean latencyFresh() {
        return connected && latencyMs >= 0 && latencyAt > 0 && System.currentTimeMillis() - latencyAt <= 6000;
    }

    private void refreshLatencyFreshness() {
        long now = System.currentTimeMillis();
        boolean dirty = false;
        if (latencyAt > 0 && now - latencyAt > 6000) {
            latencyAt = 0;
            latencyMs = -1;
            dirty = true;
        }
        if (netStatsAt > 0 && now - netStatsAt > 6000) { netStatsAt = 0; dirty = true; }
        if (frameDelayAt > 0 && now - frameDelayAt > 6000) { frameDelayAt = 0; dirty = true; }
        if (dirty) {
            updateLatencyDisplay();
            refreshNetworkPanel();
        }
    }

    private void updateLatencyDisplay() {
        boolean fresh = latencyFresh();
        String text = fresh ? ("延迟 " + Math.round(latencyMs) + " ms") : "延迟 --";
        if (connected && packetLossPct >= 0) {
            text += " · 丢包 " + String.format(java.util.Locale.ROOT, "%.1f%%", packetLossPct);
        }
        if (!text.equals(latencyLabel.getText())) {
            latencyLabel.setText(text);
            stage.revalidate();
        }
        String hs = handleText();
        if (!hs.equals(lastHandleText)) {
            lastHandleText = hs;
            handle.revalidate();
            handle.repaint();
            if (toolbarCollapsed) stage.revalidate();
        }
        refreshNetworkPanel();
    }

    String latencyTextForTest() { return latencyLabel.getText(); }

    /** Small top-center capsule kept after collapsing; clicking it brings the full toolbar back. */
    private final class MiniHandle extends JButton {
        private boolean hover;

        MiniHandle() {
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setFocusable(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setAlignmentY(CENTER_ALIGNMENT);
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
        }

        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Theme.bold(10.5f));
            int w = 12 + 5 + fm.stringWidth(handleText()) + 7 + 12 + 10;
            return new Dimension(Math.min(300, w), 32);
        }

        @Override public Dimension getMinimumSize() { return getPreferredSize(); }
        @Override public Dimension getMaximumSize() { return getPreferredSize(); }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            Theme.fillRound(g2, 0, 0, w, h, h / 2.0, new Color(0x0E, 0x12, 0x1C, hover ? 246 : 228));
            Theme.strokeRound(g2, 0.5, 0.5, w - 1, h - 1, h / 2.0, new Color(255, 255, 255, hover ? 62 : 34));
            Color dot = connected ? new Color(0x35D69A) : new Color(0xFFC857);
            g2.setColor(Theme.alpha(dot, 46)); g2.fillOval(9, h / 2 - 6, 12, 12);
            g2.setColor(dot); g2.fillOval(12, h / 2 - 3, 6, 6);
            g2.setFont(Theme.bold(10.5f));
            g2.setColor(new Color(0xECF0FA));
            FontMetrics fm = g2.getFontMetrics();
            String text = Theme.ellipsis(handleText(), fm, w - 54);
            g2.drawString(text, 24, (h - fm.getHeight()) / 2 + fm.getAscent());
            IconFactory.icon("chevronDown", 12, new Color(0xD6DCEB)).paintIcon(this, g2, w - 21, (h - 12) / 2);
            g2.dispose();
        }
    }

    private static void cap(JComponent c, int height) {
        Dimension p = c.getPreferredSize();
        c.setMaximumSize(new Dimension(Math.max(p.width, Integer.MAX_VALUE), Math.max(height, 1)));
        if (p.width > 0) c.setMaximumSize(new Dimension(Integer.MAX_VALUE, Math.max(height, 1)));
        c.setAlignmentY(CENTER_ALIGNMENT);
    }

    private static void capHeight(JComponent c, int height) {
        c.setMaximumSize(new Dimension(Integer.MAX_VALUE, height));
        c.setAlignmentY(CENTER_ALIGNMENT);
    }

    private static JComponent vline() {
        JComponent c = new JComponent() {
            @Override protected void paintComponent(Graphics g) {
                g.setColor(new Color(255, 255, 255, 38));
                g.drawLine(0, 0, 0, getHeight());
            }
        };
        Dimension d = new Dimension(1, 20);
        c.setPreferredSize(d); c.setMinimumSize(d); c.setMaximumSize(d);
        c.setAlignmentY(CENTER_ALIGNMENT);
        return c;
    }

    private final class Toolbar extends JPanel {
        Toolbar() { setOpaque(false); }

        @Override protected void paintComponent(Graphics g) {
            // Design: dark floating bar #0E121C at ~93% opacity, text #F4F6FB. (P0 fix: super.paintComponent first —
            // it used to paint the light JPanel background OVER the dark rounded bar, making the toolbar look disabled.)
            super.paintComponent(g);
            if (isOpaque()) return;
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            Theme.fillRound(g2, 0, 0, w, h, 18, new Color(0x0E, 0x12, 0x1C, 237));
            Theme.strokeRound(g2, 0.5, 0.5, w - 1, h - 1, 18, new Color(255, 255, 255, 31));
            g2.dispose();
        }
    }

    /** Purple→blue transport pill with icon + live text. */
    private static final class GradientTag extends JComponent {
        private String text;
        private final String icon;
        GradientTag(String text, String icon) { this.text = text; this.icon = icon; setOpaque(false); setAlignmentY(CENTER_ALIGNMENT); }
        void setText(String t) { text = t == null ? "" : t; revalidate(); repaint(); }
        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Theme.bold(10.5f));
            return new Dimension(13 + 5 + fm.stringWidth(text) + 18, 27);
        }
        @Override public Dimension getMaximumSize() { return new Dimension(260, 27); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            Theme.fillRound(g2, 0, 0, w, h, 9, Theme.mainGrad(0, 0, w, h));
            IconFactory.icon(icon, 13, Color.WHITE).paintIcon(this, g2, 9, (h - 13) / 2);
            g2.setFont(Theme.bold(10.5f));
            g2.setColor(Color.WHITE);
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(text, 27, (h - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }
    }

    /**
     * Dark toolbar quality dropdown. Its button text is the currently effective tier; the popup only
     * lists tiers that are valid for the host's mode (RDP keepalive hides 1080P 120 / 4K 120 entirely).
     */
    private final class TierMenu extends JButton {
        private boolean hover;

        TierMenu() {
            super(TIER_LABELS[Math.max(0, Math.min(TIER_LABELS.length - 1, selectedQuality))]);
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setFocusable(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setFont(Theme.bold(10.5f));
            setBorder(new EmptyBorder(6, 10, 6, 9));
            setAlignmentY(CENTER_ALIGNMENT);
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
            addActionListener(e -> toggleQualityPopover());
        }

        void refresh() {
            setText(qualityMenuDisplayLabel());
            setToolTipText(hostRemoteKnown
                ? ("当前画质：" + getText() + "（" + (hostRemote ? "保活/RDP 模式" : "正常模式") + "，点击切换）")
                : ("当前画质：" + getText() + "（等待对端模式信息，点击切换）"));
            revalidate();
            repaint();
        }

        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Theme.bold(10.5f));
            return new Dimension(fm.stringWidth(getText() == null ? "" : getText()) + 12 + 7 + 18, 30);
        }

        @Override public Dimension getMinimumSize() { return getPreferredSize(); }
        @Override public Dimension getMaximumSize() { return new Dimension(getPreferredSize().width, 30); }

        private void showPopup() {
            if (!isEnabled()) return;
            javax.swing.JPopupMenu popup = new javax.swing.JPopupMenu();
            popup.setBorder(javax.swing.BorderFactory.createLineBorder(new Color(0xE6E9F3)));
            popup.setBackground(Color.WHITE);
            for (int i = 0; i < TIER_LABELS.length; i++) {
                if (!tierAllowed(i)) continue; // unavailable tiers are not even created as menu items
                final int idx = i;
                javax.swing.JMenuItem item = new javax.swing.JMenuItem(TIER_LABELS[i] + (i == selectedQuality ? "  ✓" : ""));
                item.setFont(Theme.ui(11.5f));
                item.setBackground(Color.WHITE);
                item.setForeground(Theme.INK2);
                item.setBorder(new EmptyBorder(7, 12, 7, 12));
                item.addActionListener(e -> pickQuality(idx));
                popup.add(item);
            }
            popup.show(this, 0, getHeight() + 4);
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            Theme.fillRound(g2, 0, 0, w, h, 9, new Color(255, 255, 255, !isEnabled() ? 7 : (hover ? 34 : 18)));
            g2.setColor(new Color(255, 255, 255, isEnabled() ? 40 : 18));
            g2.setStroke(new java.awt.BasicStroke(1f));
            g2.draw(new java.awt.geom.RoundRectangle2D.Double(0.5, 0.5, w - 1, h - 1, 18, 18));
            g2.setFont(Theme.bold(10.5f));
            g2.setColor(isEnabled() ? new Color(0xECF0FA) : new Color(0x8C95AD));
            FontMetrics fm = g2.getFontMetrics();
            String text = getText() == null ? "" : getText();
            g2.drawString(text, 10, (h - fm.getHeight()) / 2 + fm.getAscent());
            IconFactory.icon("chevronDown", 12, isEnabled() ? new Color(0xD6DCEB) : new Color(0x7C86A0))
                .paintIcon(this, g2, w - 21, (h - 12) / 2);
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------ network status panel

    private void buildNetworkPanel() {
        Ui.RoundedPanel outer = new Ui.RoundedPanel(new BorderLayout(), new Color(250, 251, 255, 238), 14);
        outer.setBorderColor(new Color(255, 255, 255, 240));
        outer.setBorder(new EmptyBorder(10, 12, 10, 12));
        JLabel title = Ui.label("网络状态", Theme.bold(11.5f), Theme.INK);
        outer.add(title, BorderLayout.NORTH);
        JPanel grid = new JPanel(new java.awt.GridLayout(6, 2, 10, 3));
        grid.setOpaque(false);
        grid.setBorder(new EmptyBorder(6, 0, 0, 0));
        netRtt = netValue("netRtt");
        netFrm = netValue("netFrm");
        netFps = netValue("netFps");
        netMbps = netValue("netMbps");
        netLoss = netValue("netLoss");
        netRoute = netValue("netRoute");
        addNetRow(grid, "ms（RTT）", netRtt);
        addNetRow(grid, "frm（帧延迟）", netFrm);
        addNetRow(grid, "FPS", netFps);
        addNetRow(grid, "Mbps", netMbps);
        addNetRow(grid, "loss%", netLoss);
        addNetRow(grid, "连接方式", netRoute);
        outer.add(grid, BorderLayout.CENTER);
        outer.setVisible(false);
        netPanel = outer;
        netPanel.setName("networkPanel");
    }

    private static JLabel netValue(String name) {
        JLabel l = new JLabel("--");
        l.setFont(Theme.bold(10.5f));
        l.setForeground(Theme.INK);
        l.setName(name);
        return l;
    }

    private static void addNetRow(JPanel grid, String key, JLabel value) {
        JLabel k = new JLabel(key);
        k.setFont(Theme.ui(10f));
        k.setForeground(Theme.MUTED);
        grid.add(k);
        grid.add(value);
    }

    private void setNetworkPanelVisible(boolean show) {
        if (netPanel == null) return;
        netPanel.setVisible(show);
        netToggle.setActive(show);
        refreshNetworkPanel();
        stage.revalidate();
        stage.repaint();
    }

    private void refreshNetworkPanel() {
        if (netRtt == null) return;
        long now = System.currentTimeMillis();
        boolean rttFresh = latencyFresh();
        importUpdate(netRtt, rttFresh ? (Math.round(latencyMs) + " ms") : "--");
        boolean statFresh = connected && netStatsAt > 0 && now - netStatsAt <= 6000;
        boolean frmFresh = connected && frameDelayAt > 0 && now - frameDelayAt <= 6000 && netFrameDelayMs >= 0;
        importUpdate(netFrm, frmFresh ? (Math.round(netFrameDelayMs) + " ms") : "--");
        importUpdate(netFps, statFresh && netFpsVal >= 0 ? String.format(java.util.Locale.ROOT, "%.1f", netFpsVal) : "--");
        importUpdate(netMbps, statFresh && netMbpsVal >= 0 ? String.format(java.util.Locale.ROOT, "%.2f", netMbpsVal) : "--");
        importUpdate(netLoss, statFresh && packetLossPct >= 0 ? String.format(java.util.Locale.ROOT, "%.1f%%", packetLossPct) : "--");
        importUpdate(netRoute, transportShort == null || transportShort.isEmpty() ? "--" : transportShort);
    }

    private static void importUpdate(JLabel label, String text) {
        if (label != null && !text.equals(label.getText())) label.setText(text);
    }

    /** WebRTC stats snapshot: frames per second and receive bitrate in Mbps. */
    void setNetVideoStats(double fps, double mbps) {
        if (Double.isFinite(fps) && fps >= 0) netFpsVal = fps;
        if (Double.isFinite(mbps) && mbps >= 0) netMbpsVal = mbps;
        netStatsAt = System.currentTimeMillis();
        refreshNetworkPanel();
    }

    void setFrameDelayMs(double ms) {
        if (!Double.isFinite(ms) || ms < 0) return;
        netFrameDelayMs = ms;
        frameDelayAt = System.currentTimeMillis();
        refreshNetworkPanel();
    }

    /** Toolbar toggle for the network status panel. */
    private final class NetToggle extends JButton {
        private boolean active, hover;
        NetToggle() {
            super("网络");
            setOpaque(false); setContentAreaFilled(false); setBorderPainted(false); setFocusPainted(false);
            setFocusable(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setFont(Theme.bold(10.5f));
            setBorder(new EmptyBorder(6, 10, 6, 10));
            setAlignmentY(CENTER_ALIGNMENT);
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
        }
        void setActive(boolean a) { active = a; repaint(); }
        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Theme.bold(10.5f));
            return new Dimension(fm.stringWidth("网络") + 20, 30);
        }
        @Override public Dimension getMaximumSize() { return new Dimension(getPreferredSize().width, 30); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            if (!isEnabled()) { g2.dispose(); return; }
            if (active) Theme.fillRound(g2, 0, 0, w, h, 9, Theme.mainGrad(0, 0, w, h));
            else Theme.fillRound(g2, 0, 0, w, h, 9, new Color(255, 255, 255, hover ? 32 : 16));
            if (!active) {
                g2.setColor(new Color(255, 255, 255, 34)); g2.setStroke(new java.awt.BasicStroke(1f));
                g2.draw(new java.awt.geom.RoundRectangle2D.Double(0.5, 0.5, w - 1, h - 1, 18, 18));
            }
            g2.setFont(Theme.bold(10.5f));
            g2.setColor(active ? Color.WHITE : new Color(0xE9EDF7));
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString("网络", (w - fm.stringWidth("网络")) / 2, (h - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------ remote cursor overlay

    /**
     * Draws the remote pointer as an arrow at normalized coordinates on top of the video picture.
     * It never consumes mouse events (contains() == false), so clicks still reach VideoView for injection.
     * The overlay bounds always equal VideoView's aspect/zoom rectangle, so the pointer follows scaling.
     */
    private final class CursorOverlay extends JComponent {
        private volatile double nx = 0, ny = 0;
        private volatile boolean visibleCursor = true;
        CursorOverlay() { setOpaque(false); setFocusable(false); }
        @Override public boolean contains(int x, int y) { return false; }
        void setPos(double nx, double ny, boolean visible) {
            this.nx = Math.max(0.0, Math.min(1.0, nx));
            this.ny = Math.max(0.0, Math.min(1.0, ny));
            this.visibleCursor = visible;
            repaint();
        }
        @Override protected void paintComponent(Graphics g) {
            if (!visibleCursor) return;
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            Graphics2D g2 = Theme.g2(g);
            double px = nx * w, py = ny * h;
            java.awt.geom.Path2D.Double arrow = new java.awt.geom.Path2D.Double();
            arrow.moveTo(0, 0); arrow.lineTo(0, 17); arrow.lineTo(4.6, 13.0); arrow.lineTo(7.6, 19.6);
            arrow.lineTo(10.4, 18.3); arrow.lineTo(7.5, 11.9); arrow.lineTo(13.2, 11.9); arrow.closePath();
            g2.translate(px, py);
            g2.setColor(new Color(0, 0, 0, 60)); g2.translate(1.2, 1.4); g2.fill(arrow); g2.translate(-1.2, -1.4);
            g2.setColor(Color.WHITE); g2.fill(arrow);
            g2.setColor(new Color(30, 34, 48)); g2.setStroke(new java.awt.BasicStroke(1.3f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
            g2.draw(arrow);
            g2.dispose();
        }
    }

    /** Called by UiApp when the host sends a {"t":"cursor",...} data-channel message. */
    void setRemoteCursor(int x, int y, int sw, int sh, boolean visible) {
        if (sw <= 0 || sh <= 0) return;
        hostCurX = x; hostCurY = y; hostCurSW = sw; hostCurSH = sh; hostCurKnown = true;
        remoteCursorVisible = visible;
        cursorActive = true;
        recomputeCursorNorms();
        updateCursorOverlay();
    }

    /** Host cursor is in full-screen px: full screen → x/sw; region mode → (x-region.x)/region.w on the cropped picture. */
    private void recomputeCursorNorms() {
        if (!hostCurKnown || hostCurSW <= 0 || hostCurSH <= 0) return;
        if (regionActive && regionPxW > 0 && regionPxH > 0) {
            cursorNx = clamp01d((hostCurX - regionPxX) / (double) regionPxW);
            cursorNy = clamp01d((hostCurY - regionPxY) / (double) regionPxH);
        } else {
            cursorNx = clamp01d(hostCurX / (double) hostCurSW);
            cursorNy = clamp01d(hostCurY / (double) hostCurSH);
        }
    }

    private static double clamp01d(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    /** Cursor overlay is used only after the host sent cursor data and a video frame exists. Old hosts keep the local cursor. */
    private void updateCursorOverlay() {
        if (cursorOverlay == null) return;
        boolean show = cursorActive && hasFrame;
        if (show) {
            videoView.setCursor(BLANK_CURSOR);
            cursorOverlay.setPos(cursorNx, cursorNy, remoteCursorVisible);
            cursorOverlay.setVisible(true);
            cursorOverlay.repaint();
        } else {
            videoView.setCursor(Cursor.getDefaultCursor());
            cursorOverlay.setVisible(false);
        }
    }

    boolean cursorActiveForTest() { return cursorActive; }
    boolean cursorOverlayVisibleForTest() { return cursorOverlay != null && cursorOverlay.isVisible(); }
    double cursorXForTest() { return cursorNx; }
    double cursorYForTest() { return cursorNy; }
    boolean remoteCursorVisibleForTest() { return remoteCursorVisible; }

    // ------------------------------------------------------------------ mute tag

    private void buildMuteTag() {
        muteTag = new Ui.RoundedPanel(new BorderLayout(6, 0), new Color(255, 255, 255, 200), 12);
        muteTag.setBorderColor(new Color(255, 255, 255));
        muteTag.setBorder(new EmptyBorder(0, 10, 0, 12));
        muteTag.add(Ui.icon("speakerOff", 14, new Color(0x6E778B)), BorderLayout.WEST);
        muteLabel = new JLabel("被控端已静音 · 控制端有声");
        muteLabel.setFont(Theme.ui(10f));
        muteLabel.setForeground(new Color(0x6E778B));
        muteTag.add(muteLabel, BorderLayout.CENTER);
        muteTag.setVisible(false);
    }

    private void updateMuteTag() {
        if (muteLabel != null) muteLabel.setText("被控端已静音 · " + (muted ? "控制端静音" : "控制端有声"));
    }

    // ------------------------------------------------------------------ partial-region selection & state (1.5.21)

    void setHostScreenPixels(int pxW, int pxH) {
        if (pxW > 0 && pxH > 0) { hostPxW = pxW; hostPxH = pxH; }
    }

    private int hostScreenPxW() { return hostPxW > 0 ? hostPxW : (hostScreenW > 0 ? hostScreenW : 1920); }
    private int hostScreenPxH() { return hostPxH > 0 ? hostPxH : (hostScreenH > 0 ? hostScreenH : 1080); }

    /** ui-smoke seam: capture region requests instead of (or in addition to) sending them over the DataChannel. */
    void setRegionSendHookForTest(java.util.function.Consumer<com.google.gson.JsonObject> hook) { regionSendHookForTest = hook; }

    private void sendRegionToHost(int x, int y, int w, int h) {
        com.google.gson.JsonObject msg = ControllerEngine.regionMessage(x, y, w, h);
        if (regionSendHookForTest != null) { try { regionSendHookForTest.accept(msg); } catch (Exception ignore) { } }
        if (app.ctrl != null) { try { app.ctrl.sendRegion(x, y, w, h); } catch (Exception ignore) { } }
    }

    private void toggleRegionSelection() {
        if (regionSelecting) { cancelRegionSelection(); return; }
        enterRegionSelection();
    }

    /** Enters selection mode on the displayed picture (dim mask + drag rectangle + 8 handles; Esc cancels, Enter applies). */
    void enterRegionSelection() {
        if (!connected && !hasFrame) { showRegionNotice("连接建立后才能框选区域"); return; }
        if (videoView.getWidth() <= 0 || videoView.getHeight() <= 0) { showRegionNotice("画面出来后才能框选区域"); return; }
        closeQualityPopover();
        double[] seed = null;
        if (regionActive && regionPxW > 0 && regionPxH > 0) {
            int sw = hostScreenPxW(), sh = hostScreenPxH();
            seed = new double[] { clamp01d(regionPxX / (double) sw), clamp01d(regionPxY / (double) sh),
                clamp01d((regionPxX + regionPxW) / (double) sw), clamp01d((regionPxY + regionPxH) / (double) sh) };
        } else if (regionSelN != null) {
            seed = regionSelN;
        }
        regionSelecting = true;
        regionSelector.start(seed);
        regionSelector.setBounds(videoView.getBounds());
        regionSelector.requestFocusInWindow();
        app.log("局部区域: 进入选区模式");
    }

    void cancelRegionSelection() {
        if (!regionSelecting) return;
        regionSelecting = false;
        regionSelector.stop();
        app.log("局部区域: 取消选区");
        focusVideo();
    }

    /** Applies the selection: normalized picture coords → host screen pixels → {"t":"region",x,y,w,h}. */
    void applyRegionSelection() {
        if (!regionSelecting) return;
        double[] sel = regionSelector.selection();
        if (sel == null) { showRegionNotice("请先在画面上拖拽框选要显示的区域"); return; }
        applyRegionSelectionNorm(sel);
    }

    private void applyRegionSelectionNorm(double[] sel) {
        if (sel == null || sel.length < 4) return;
        int sw = hostScreenPxW(), sh = hostScreenPxH();
        int x = (int) Math.round(sel[0] * sw), y = (int) Math.round(sel[1] * sh);
        int x2 = (int) Math.round(sel[2] * sw), y2 = (int) Math.round(sel[3] * sh);
        int w = x2 - x, h = y2 - y;
        if (w < 64 || h < 64) { showRegionNotice("选区太小，至少 64×64"); return; }
        x = Math.max(0, Math.min(sw - 2, x)); y = Math.max(0, Math.min(sh - 2, y));
        w = Math.min(w, sw - x); h = Math.min(h, sh - y);
        regionSelN = new double[] { sel[0], sel[1], sel[2], sel[3] };
        regionSelecting = false;
        regionSelector.stop();
        sendRegionToHost(x, y, w, h);
        app.log("局部区域: 请求 x=" + x + " y=" + y + " " + w + "×" + h + "（主机画面 " + sw + "×" + sh + "）");
        regionBadge.setText("正在应用区域…");
        regionBadge.setForeground(new Color(0xB7C0D4));
        regionBadge.setVisible(true);
        if (toolbar != null) { toolbar.revalidate(); toolbar.repaint(); }
        armRegionReplyTimeout(true);
    }

    private void exitRegionMode() {
        if (regionSelecting) { regionSelecting = false; regionSelector.stop(); }
        sendRegionToHost(0, 0, 0, 0);
        app.log("局部区域: 请求恢复全屏");
        if (!regionActive) { clearRegionLocal(); return; }
        armRegionReplyTimeout(false);
    }

    /** 1.8s safety net: old hosts ignore {"t":"region"} → stay full screen (never send relTo region without confirmation). */
    private void armRegionReplyTimeout(final boolean applying) {
        if (regionReplyTimer != null) regionReplyTimer.stop();
        regionReplyTimer = new Timer(1800, e -> {
            ((Timer) e.getSource()).stop();
            if (applying) {
                if (!regionActive) {
                    regionSelN = null;
                    regionBadge.setVisible(false);
                    if (toolbar != null) { toolbar.revalidate(); toolbar.repaint(); }
                    showRegionNotice("当前对方版本不支持局部区域，已保持全屏");
                }
            } else if (regionActive) {
                clearRegionLocal();
            }
        });
        regionReplyTimer.setRepeats(false);
        regionReplyTimer.start();
    }

    /** Host reply {"t":"region_state","x","y","w","h","active":true|false,"err"?:...}. */
    void onHostRegionState(int x, int y, int w, int h, boolean active, String err) {
        if (regionReplyTimer != null) { regionReplyTimer.stop(); regionReplyTimer = null; }
        if (active && w > 0 && h > 0) {
            regionActive = true; regionPxX = x; regionPxY = y; regionPxW = w; regionPxH = h;
            regionSelecting = false;
            if (regionSelector != null) regionSelector.stop();
            if (app.ctrl != null) { try { app.ctrl.setRegionMode(true); } catch (Exception ignore) { } }
            int sw = Math.max(1, hostScreenPxW()), sh = Math.max(1, hostScreenPxH());
            regionSelN = new double[] { clamp01d(x / (double) sw), clamp01d(y / (double) sh),
                clamp01d((x + w) / (double) sw), clamp01d((y + h) / (double) sh) };
            regionBadge.setText("区域模式 · " + w + "×" + h);
            regionBadge.setForeground(new Color(0xC6BDFF));
            regionBadge.setVisible(true);
            if (regionFullBtn != null) regionFullBtn.setVisible(true);
            if (toolbar != null) { toolbar.revalidate(); toolbar.repaint(); }
            recomputeCursorNorms(); updateCursorOverlay();
            app.log("局部区域: 已生效 x=" + x + " y=" + y + " " + w + "×" + h + (err == null || err.isEmpty() ? "" : "（" + err + "）"));
            if (err != null && !err.isEmpty()) showRegionNotice(err);
        } else {
            boolean was = regionActive;
            regionActive = false;
            regionSelecting = false;
            if (app.ctrl != null) { try { app.ctrl.setRegionMode(false); } catch (Exception ignore) { } }
            if (regionSelector != null) regionSelector.stop();
            if (was || err != null && !err.isEmpty()) regionSelN = null;
            regionBadge.setVisible(false);
            if (regionFullBtn != null) regionFullBtn.setVisible(false);
            if (toolbar != null) { toolbar.revalidate(); toolbar.repaint(); }
            recomputeCursorNorms(); updateCursorOverlay();
            if (err != null && !err.isEmpty()) showRegionNotice(err);
            app.log("局部区域: 保持全屏" + (err == null || err.isEmpty() ? "" : "（" + err + "）"));
        }
    }

    private void clearRegionLocal() {
        regionActive = false;
        regionPxX = regionPxY = regionPxW = regionPxH = 0;
        if (app.ctrl != null) { try { app.ctrl.setRegionMode(false); } catch (Exception ignore) { } }
        if (regionBadge != null) regionBadge.setVisible(false);
        if (regionFullBtn != null) regionFullBtn.setVisible(false);
        if (toolbar != null) { toolbar.revalidate(); toolbar.repaint(); }
        recomputeCursorNorms(); updateCursorOverlay();
    }

    /** Disconnect / exit / new session: restore full screen locally (host also resets on session close). */
    private void resetRegionStateForNewSession() {
        if (regionReplyTimer != null) { regionReplyTimer.stop(); regionReplyTimer = null; }
        if (regionNoticeTimer != null) { regionNoticeTimer.stop(); regionNoticeTimer = null; }
        regionSelecting = false; regionActive = false;
        regionPxX = regionPxY = regionPxW = regionPxH = 0;
        regionSelN = null;
        hostPxW = 0; hostPxH = 0;
        hostCurKnown = false;
        if (regionSelector != null) regionSelector.stop();
        if (regionBadge != null) regionBadge.setVisible(false);
        if (regionFullBtn != null) regionFullBtn.setVisible(false);
        if (regionNotice != null) regionNotice.setVisible(false);
        if (app.ctrl != null) { try { app.ctrl.setRegionMode(false); } catch (Exception ignore) { } }
    }

    private void showRegionNotice(String txt) {
        if (regionNotice == null) return;
        final String text = txt == null ? "" : txt;
        regionNotice.setText(text);
        regionNotice.setVisible(true);
        Dimension np = regionNotice.getPreferredSize();
        int w = stage.getWidth(), h = stage.getHeight();
        regionNotice.setBounds(Math.max(0, (w - np.width) / 2), 80, np.width, np.height);
        app.log("局部区域提示: " + text);
        if (regionNoticeTimer != null) regionNoticeTimer.stop();
        regionNoticeTimer = new Timer(3200, e -> {
            ((Timer) e.getSource()).stop();
            if (regionNotice != null) regionNotice.setVisible(false);
        });
        regionNoticeTimer.setRepeats(false);
        regionNoticeTimer.start();
    }

    // ---- selection test seams ----
    boolean regionSelectingForTest() { return regionSelecting; }
    boolean regionActiveForTest() { return regionActive; }
    String regionBadgeTextForTest() { return regionBadge == null ? "" : regionBadge.getText(); }
    boolean regionBadgeShowingForTest() { return regionBadge != null && regionBadge.isVisible(); }
    boolean regionFullShowingForTest() { return regionFullBtn != null && regionFullBtn.isVisible(); }
    double[] regionSelectionForTest() { return regionSelector == null ? null : regionSelector.selection(); }
    int[] regionPxForTest() { return new int[] { regionPxX, regionPxY, regionPxW, regionPxH }; }
    double[] regionRememberedSelectionForTest() { return regionSelN == null ? null : regionSelN.clone(); }
    void regionSelectForTest(double x0, double y0, double x1, double y1) {
        regionSelector.setSelectionForTest(new double[] { clamp01d(x0), clamp01d(y0), clamp01d(x1), clamp01d(y1) });
    }
    void applyRegionSelectionForTest() { applyRegionSelection(); }
    void cancelRegionSelectionForTest() { cancelRegionSelection(); }

    /** Selection overlay: dim mask outside the rectangle, 8 handles (corners + edges), drag inside to move. */
    private final class RegionSelector extends JComponent {
        private double[] sel = null; // normalized x0,y0,x1,y1 in 0..1 of the displayed picture
        private int dragMode = 0;     // 0 none, 1 new, 2 move, 3..10 handle 0..7 (TL,T,TR,R,BR,B,BL,L)
        private double pressNx, pressNy, baseX0, baseY0, baseX1, baseY1;

        RegionSelector() {
            setOpaque(false);
            setFocusable(true);
            setVisible(false);
            addMouseListener(new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) {
                    requestFocusInWindow();
                    if (!regionSelecting) return;
                    int w = getWidth(), h = getHeight();
                    if (w <= 0 || h <= 0) return;
                    double nx = clamp01d(e.getX() / (double) w), ny = clamp01d(e.getY() / (double) h);
                    pressNx = nx; pressNy = ny;
                    if (sel != null) {
                        baseX0 = sel[0]; baseY0 = sel[1]; baseX1 = sel[2]; baseY1 = sel[3];
                        int handle = hitHandle(e.getX(), e.getY());
                        if (handle >= 0) { dragMode = 3 + handle; return; }
                        if (nx >= sel[0] && nx <= sel[2] && ny >= sel[1] && ny <= sel[3]) { dragMode = 2; return; }
                    }
                    dragMode = 1;
                    sel = new double[] { nx, ny, nx, ny };
                    repaint();
                }
                @Override public void mouseReleased(MouseEvent e) {
                    if (dragMode == 1 && sel != null) {
                        double minW = 8.0 / Math.max(1, getWidth()), minH = 8.0 / Math.max(1, getHeight());
                        if (sel[2] - sel[0] < minW || sel[3] - sel[1] < minH) sel = null;
                    }
                    dragMode = 0;
                    repaint();
                }
            });
            addMouseMotionListener(new java.awt.event.MouseMotionAdapter() {
                @Override public void mouseDragged(MouseEvent e) {
                    if (!regionSelecting || dragMode == 0) return;
                    int w = getWidth(), h = getHeight();
                    if (w <= 0 || h <= 0) return;
                    double nx = clamp01d(e.getX() / (double) w), ny = clamp01d(e.getY() / (double) h);
                    if (dragMode == 1) {
                        sel = new double[] { Math.min(pressNx, nx), Math.min(pressNy, ny), Math.max(pressNx, nx), Math.max(pressNy, ny) };
                    } else if (dragMode == 2) {
                        double dx = nx - pressNx, dy = ny - pressNy;
                        double bw = baseX1 - baseX0, bh = baseY1 - baseY0;
                        double x0 = Math.max(0, Math.min(1 - bw, baseX0 + dx)), y0 = Math.max(0, Math.min(1 - bh, baseY0 + dy));
                        sel = new double[] { x0, y0, x0 + bw, y0 + bh };
                    } else {
                        int handle = dragMode - 3;
                        double x0 = baseX0, y0 = baseY0, x1 = baseX1, y1 = baseY1;
                        if (handle == 0 || handle == 6 || handle == 7) x0 = nx;
                        if (handle == 2 || handle == 3 || handle == 4) x1 = nx;
                        if (handle == 0 || handle == 1 || handle == 2) y0 = ny;
                        if (handle == 4 || handle == 5 || handle == 6) y1 = ny;
                        double minD = 8.0 / Math.max(1, Math.min(w, h));
                        if (x1 - x0 < minD) { if (handle == 0 || handle == 6 || handle == 7) x0 = x1 - minD; else x1 = x0 + minD; }
                        if (y1 - y0 < minD) { if (handle == 0 || handle == 1 || handle == 2) y0 = y1 - minD; else y1 = y0 + minD; }
                        sel = new double[] { Math.max(0, x0), Math.max(0, y0), Math.min(1, x1), Math.min(1, y1) };
                    }
                    repaint();
                }
                @Override public void mouseMoved(MouseEvent e) {
                    int hd = hitHandle(e.getX(), e.getY());
                    if (hd == 0 || hd == 4) setCursor(java.awt.Cursor.getPredefinedCursor(Cursor.NW_RESIZE_CURSOR));
                    else if (hd == 2 || hd == 6) setCursor(java.awt.Cursor.getPredefinedCursor(Cursor.NE_RESIZE_CURSOR));
                    else if (hd == 1 || hd == 5) setCursor(java.awt.Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR));
                    else if (hd == 3 || hd == 7) setCursor(java.awt.Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR));
                    else if (sel != null) {
                        int w = getWidth(), h = getHeight();
                        double nx = clamp01d(e.getX() / (double) Math.max(1, w)), ny = clamp01d(e.getY() / (double) Math.max(1, h));
                        setCursor((nx >= sel[0] && nx <= sel[2] && ny >= sel[1] && ny <= sel[3])
                            ? java.awt.Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                            : java.awt.Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));
                    } else setCursor(java.awt.Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));
                }
            });
            addKeyListener(new KeyAdapter() {
                @Override public void keyPressed(KeyEvent e) {
                    if (e.getKeyCode() == KeyEvent.VK_ESCAPE) { e.consume(); cancelRegionSelection(); }
                    else if (e.getKeyCode() == KeyEvent.VK_ENTER) { e.consume(); applyRegionSelection(); }
                }
            });
        }

        void start(double[] initial) {
            sel = initial == null ? null : initial.clone();
            dragMode = 0;
            setVisible(true);
            setCursor(java.awt.Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));
            repaint();
        }
        void stop() { setVisible(false); dragMode = 0; repaint(); }
        double[] selection() { return sel == null ? null : sel.clone(); }
        void setSelectionForTest(double[] s) { sel = s; repaint(); }

        private int[] handlePoint(int i, int w, int h) {
            int x0 = (int) Math.round(sel[0] * w), y0 = (int) Math.round(sel[1] * h);
            int x1 = (int) Math.round(sel[2] * w), y1 = (int) Math.round(sel[3] * h);
            int mx = (x0 + x1) / 2, my = (y0 + y1) / 2;
            switch (i) {
                case 0: return new int[] { x0, y0 };
                case 1: return new int[] { mx, y0 };
                case 2: return new int[] { x1, y0 };
                case 3: return new int[] { x1, my };
                case 4: return new int[] { x1, y1 };
                case 5: return new int[] { mx, y1 };
                case 6: return new int[] { x0, y1 };
                default: return new int[] { x0, my };
            }
        }
        private int hitHandle(int px, int py) {
            if (sel == null) return -1;
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return -1;
            for (int i = 0; i < 8; i++) {
                int[] p = handlePoint(i, w, h);
                if (Math.abs(px - p[0]) <= 9 && Math.abs(py - p[1]) <= 9) return i;
            }
            return -1;
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) { g2.dispose(); return; }
            Color mask = new Color(0x0B, 0x0F, 0x1A, 130);
            if (sel == null) {
                g2.setColor(mask); g2.fillRect(0, 0, w, h);
                String m1 = "在画面上拖拽，框选要显示的区域";
                String m2 = "Enter 应用 · Esc 取消";
                g2.setFont(Theme.bold(Theme.FS_BODY)); FontMetrics fm1 = g2.getFontMetrics();
                g2.setColor(Color.WHITE);
                g2.drawString(m1, (w - fm1.stringWidth(m1)) / 2, h / 2 - 6);
                g2.setFont(Theme.ui(Theme.FS_CAPTION)); FontMetrics fm2 = g2.getFontMetrics();
                g2.setColor(new Color(0xC9, 0xD0, 0xDD));
                g2.drawString(m2, (w - fm2.stringWidth(m2)) / 2, h / 2 + 14);
            } else {
                int x0 = (int) Math.round(sel[0] * w), y0 = (int) Math.round(sel[1] * h);
                int x1 = (int) Math.round(sel[2] * w), y1 = (int) Math.round(sel[3] * h);
                g2.setColor(mask);
                g2.fillRect(0, 0, w, y0);
                g2.fillRect(0, y1, w, h - y1);
                g2.fillRect(0, y0, x0, y1 - y0);
                g2.fillRect(x1, y0, w - x1, y1 - y0);
                g2.setColor(new Color(0xB3, 0xA7, 0xFF));
                g2.setStroke(new java.awt.BasicStroke(2f));
                g2.drawRect(x0, y0, Math.max(1, x1 - x0), Math.max(1, y1 - y0));
                g2.setColor(new Color(255, 255, 255, 90));
                g2.setStroke(new java.awt.BasicStroke(1f));
                g2.drawRect(x0 + 1, y0 + 1, Math.max(1, x1 - x0 - 2), Math.max(1, y1 - y0 - 2));
                for (int i = 0; i < 8; i++) {
                    int[] hp = handlePoint(i, w, h);
                    g2.setColor(new Color(0xB3, 0xA7, 0xFF));
                    g2.fillRoundRect(hp[0] - 6, hp[1] - 6, 12, 12, 4, 4);
                    g2.setColor(Color.WHITE);
                    g2.fillRoundRect(hp[0] - 4, hp[1] - 4, 8, 8, 3, 3);
                }
                String info = "拖拽调整 · Enter 应用 · Esc 取消";
                g2.setFont(Theme.ui(Theme.FS_CAPTION));
                FontMetrics fm = g2.getFontMetrics();
                int tw = fm.stringWidth(info) + 24;
                int bx = Math.max(8, (w - tw) / 2);
                int by = Math.min(h - 34, Math.max(8, y1 + 8));
                if (by < 8) by = 8;
                Theme.fillRound(g2, bx, by, tw, 24, 12, new Color(0x0E, 0x12, 0x1C, 232));
                g2.setColor(new Color(0xF4, 0xF6, 0xFB));
                g2.drawString(info, bx + 12, by + 16);
            }
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------ state transitions

    void begin(String peer, int qualityIdx) {
        this.peer = peer == null ? "" : peer;
        connected = false;
        hasFrame = false;
        videoW = 0; videoH = 0; frameCount = 0;
        gotStats = false;
        muted = false;
        inputEnabled = true;
        fit = true;
        audioPlayer = null;
        preferredQuality = Math.max(0, Math.min(TIER_LABELS.length - 1, qualityIdx));
        selectedQuality = preferredQuality;
        autoMode = true; // client auto by default; manual resolution/fps selection switches it off
        currentCodec = "H.264"; lastQualityW = 0; lastQualityH = 0; lastQualityFps = 0;
        closeQualityPopover();
        hostScreenOff = false;
        hostRemoteKnown = false;
        hostRemote = false;
        hostCapsKnown = false;
        hostScreenW = 1920; hostScreenH = 1080; hostMaxW = 1920; hostMaxH = 1080; hostMaxFps = 60;
        qualityFallbacks = 0;
        autoQualityText = null;
        transportRaw = "";
        transportShort = "";
        latencyMs = -1;
        packetLossPct = -1;
        latencyAt = 0;
        lastHandleText = "";
        netFpsVal = -1; netMbpsVal = -1; netFrameDelayMs = -1;
        netStatsAt = 0; frameDelayAt = 0;
        cursorActive = false; remoteCursorVisible = true;
        resetRegionStateForNewSession();
        if (netPanel != null && netPanel.isVisible()) setNetworkPanelVisible(false);
        if (cursorOverlay != null) cursorOverlay.setVisible(false);
        if (netRtt != null) refreshNetworkPanel();
        videoView.clear();
        videoView.setVisible(false);
        watermark.set("远程画面 · 等待连接", "正在建立加密连接…");
        watermark.setVisible(true);
        soundBtn.setText("控制端有声");
        soundBtn.swapIcon(IconFactory.icon("speaker", 14, new Color(0xD9F8EA)), false);
        keyboardBtn.setText("键盘");
        zoomBtn.setText("适应窗口");
        updateMuteTag();
        transportTag.setText("选择线路…");
        codecLabel.setText("H.264 · 等待画面");
        codecLabel.setToolTipText(null);
        setQualityButtonsEnabled(false);
        soundBtn.setEnabled(false);
        keyboardBtn.setEnabled(false);
        disconnectBtn.setEnabled(true);
        muteTag.setVisible(false);
        ensureSelectionAllowed(); // conservative before caps/route are known (720P/1080P 30/60)
        syncQualityMenu();
        updateStatus("正在连接…", new Color(0xFFC857));
        toolbarCollapsed = false;
        applyToolbarState();
        updateLatencyDisplay();
    }

    /** 1.7.1: host screen-off feature removed (button removed). Old peers may still send screen_state: log only. */
    void setHostScreenState(boolean off, boolean ok, String err) {
        hostScreenOff = false;
        if (!ok && err != null && !err.isEmpty()) app.log("被控端屏幕状态: " + err + "（息屏功能已移除）");
    }

    boolean hostScreenOffForTest() { return hostScreenOff; }

    void setConnected() {
        connected = true;
        updateStatus("已连接", new Color(0x35D69A));
        if (!hasFrame) watermark.set("远程画面 · 等待画面", "连接已建立，等待对方推送画面…");
        setQualityButtonsEnabled(true);
        soundBtn.setEnabled(true);
        keyboardBtn.setEnabled(true);
        disconnectBtn.setEnabled(true);
        muteTag.setVisible(true);
        if (audioPlayer != null) audioPlayer.setMuted(muted);
        updateLatencyDisplay();
        sendSelectedQuality();
        focusVideo();
    }

    void setDisconnected(String reason) {
        connected = false;
        hasFrame = false;
        videoView.clear();
        videoView.setVisible(false);
        watermark.set("远程会话已断开", reason == null || reason.isEmpty() ? "连接已关闭" : reason);
        watermark.setVisible(true);
        setQualityButtonsEnabled(false);
        soundBtn.setEnabled(false);
        keyboardBtn.setEnabled(false);
        muteTag.setVisible(false);
        closeQualityPopover();
        hostScreenOff = false;
        resetRegionStateForNewSession();
        updateStatus("已断开", new Color(0xFF9E93));
        cursorActive = false;
        updateCursorOverlay();
        updateLatencyDisplay();
        refreshNetworkPanel();
        stage.revalidate();
        stage.repaint();
    }

    String watermarkTitleForTest() { return watermark.title; }

    /** Progress overlay used while automatically downgrading a locked host into an RDP session. */
    void showFallbackProgress(String title, String meta, String statusText) {
        updateStatus(statusText == null || statusText.isEmpty() ? "正在切换…" : statusText, new Color(0xFFC857));
        if (!hasFrame) {
            watermark.set(title, meta);
            watermark.setVisible(true);
        }
        stage.revalidate();
        stage.repaint();
    }

    private void updateStatus(String text, Color dot) {
        plainStatus = text == null ? "" : text;
        if (toolbarCollapsed) { handle.revalidate(); handle.repaint(); }
        String hex = String.format("#%06X", dot.getRGB() & 0xFFFFFF);
        statusLabel.setText("<html><font color='" + hex + "'>●</font> " + escape(text) + "</html>");
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private void setQualityButtonsEnabled(boolean on) {
        if (qualityMenu != null) qualityMenu.setEnabled(on); // popover shows conservative caps until quality_state arrives
    }

    // ------------------------------------------------------------------ grouped quality popover (auto / resolution / fps)

    static final class QualityOption extends JButton {
        final String title;
        private String reason = "";
        private boolean selectedOption;
        private boolean hover;
        private final int prefH;

        QualityOption(String title, String name, int height) {
            super(title);
            this.title = title;
            this.prefH = height;
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setFocusable(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setName(name);
            setFont(Theme.bold(11f));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
        }

        String reason() { return reason; }

        void setReason(String r) {
            reason = r == null ? "" : r;
            setEnabled(reason.isEmpty());
            setToolTipText(reason.isEmpty() ? null : reason);
            repaint();
        }

        void setSelectedOption(boolean s) { selectedOption = s; repaint(); }

        @Override public Dimension getPreferredSize() {
            Dimension d = super.getPreferredSize();
            return new Dimension(Math.max(92, d.width), prefH);
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            boolean on = isEnabled(), sel = selectedOption && on;
            Color bg = !on ? new Color(0xF3F4F8) : sel ? new Color(0xEEEBFF) : (hover ? new Color(0xF7F8FF) : Color.WHITE);
            Color border = sel ? new Color(0xBDB5FF) : new Color(0xE5E8F1);
            Theme.fillRound(g2, 0, 0, w, h, 10, bg);
            Theme.strokeRound(g2, 0.5, 0.5, w - 1, h - 1, 10, border);
            boolean hasReason = !reason.isEmpty();
            int x = 10;
            g2.setFont(Theme.bold(11f));
            g2.setColor(!on ? new Color(0x9AA3B6) : (sel ? new Color(0x4F45D8) : Theme.INK2));
            FontMetrics fm = g2.getFontMetrics();
            int ty = hasReason ? 17 : (h - fm.getHeight()) / 2 + fm.getAscent();
            g2.drawString(title, x, ty);
            if (sel) {
                g2.setColor(new Color(0x5B52E0));
                g2.setStroke(new java.awt.BasicStroke(1.8f));
                g2.drawLine(w - 16, h / 2, w - 13, h / 2 + 3);
                g2.drawLine(w - 13, h / 2 + 3, w - 9, h / 2 - 3);
            }
            if (hasReason) {
                g2.setFont(Theme.ui(Theme.FS_CAPTION));
                g2.setColor(new Color(0xA1661A));
                FontMetrics rf = g2.getFontMetrics();
                String rr = reason;
                if (rf.stringWidth(rr) > w - 18) {
                    int n = rr.length();
                    while (n > 1 && rf.stringWidth(rr.substring(0, n) + "…") > w - 18) n--;
                    rr = rr.substring(0, Math.max(1, n)) + "…";
                }
                g2.drawString(rr, x, h - 8);
            }
            g2.dispose();
        }
    }

    private static JLabel qualityGroupLabel(String text) {
        JLabel l = Ui.label(text, Theme.bold(9.5f), new Color(0x8D96AA));
        l.setAlignmentX(LEFT_ALIGNMENT);
        l.setBorder(new EmptyBorder(2, 0, 0, 0));
        return l;
    }

    private void buildQualityPopover() {
        JPanel p = new JPanel();
        p.setName("qualityPopover");
        p.setOpaque(true);
        p.setBackground(Color.WHITE);
        p.setBorder(javax.swing.BorderFactory.createCompoundBorder(
            javax.swing.BorderFactory.createLineBorder(new Color(0xE2E6F1), 1, true),
            new EmptyBorder(12, 14, 12, 14)));
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));

        JPanel modeRow = new JPanel();
        modeRow.setOpaque(false);
        modeRow.setLayout(new BoxLayout(modeRow, BoxLayout.X_AXIS));
        modeRow.setAlignmentX(LEFT_ALIGNMENT);
        modeRow.add(Ui.label("模式", Theme.bold(10.5f), Theme.INK2));
        modeRow.add(Box.createHorizontalStrut(8));
        qualityAutoSwitch = new Ui.Switch();
        qualityAutoSwitch.setName("qualityAutoSwitch");
        qualityAutoSwitch.setToolTipText("自动：按主机能力 + 连接方式选择推荐档");
        qualityAutoSwitch.addActionListener(e -> setClientAutoMode(qualityAutoSwitch.isSelected()));
        modeRow.add(qualityAutoSwitch);
        modeRow.add(Box.createHorizontalStrut(8));
        qualityModeLabel = Ui.label("自动（推荐）", Theme.bold(10.3f), Theme.INK);
        qualityModeLabel.setName("qualityModeLabel");
        modeRow.add(qualityModeLabel);
        modeRow.add(Box.createHorizontalGlue());
        JLabel hint = Ui.label("手动选择分辨率/帧率", Theme.ui(9.2f), Theme.MUTED);
        modeRow.add(hint);
        p.add(modeRow);
        p.add(Box.createVerticalStrut(8));

        JSeparator sep1 = new JSeparator(); sep1.setForeground(new Color(0xECEFF5)); sep1.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1));
        p.add(sep1);
        p.add(Box.createVerticalStrut(6));

        JLabel resTitle = qualityGroupLabel("分辨率");
        p.add(resTitle);
        p.add(Box.createVerticalStrut(4));
        JPanel resGrid = new JPanel(new java.awt.GridLayout(2, 2, 6, 6));
        resGrid.setOpaque(false);
        resGrid.setAlignmentX(LEFT_ALIGNMENT);
        res720 = new QualityOption("720P", "qualityRes-720P", 44);
        res1080 = new QualityOption("1080P", "qualityRes-1080P", 44);
        res1440 = new QualityOption("2K (1440P)", "qualityRes-1440P", 44);
        res4k = new QualityOption("4K", "qualityRes-4K", 44);
        res720.addActionListener(e -> chooseResolution(1280, 720));
        res1080.addActionListener(e -> chooseResolution(1920, 1080));
        res1440.addActionListener(e -> chooseResolution(2560, 1440));
        res4k.addActionListener(e -> chooseResolution(3840, 2160));
        resGrid.add(res720); resGrid.add(res1080); resGrid.add(res1440); resGrid.add(res4k);
        p.add(resGrid);
        p.add(Box.createVerticalStrut(8));

        p.add(qualityGroupLabel("帧率"));
        p.add(Box.createVerticalStrut(4));
        JPanel fpsRow = new JPanel(new java.awt.GridLayout(1, 3, 6, 6));
        fpsRow.setOpaque(false);
        fpsRow.setAlignmentX(LEFT_ALIGNMENT);
        fps30 = new QualityOption("30 帧", "qualityFps-30", 40);
        fps60 = new QualityOption("60 帧", "qualityFps-60", 40);
        fps120 = new QualityOption("120 帧", "qualityFps-120", 40);
        fps30.addActionListener(e -> chooseFps(30));
        fps60.addActionListener(e -> chooseFps(60));
        fps120.addActionListener(e -> chooseFps(120));
        fpsRow.add(fps30); fpsRow.add(fps60); fpsRow.add(fps120);
        p.add(fpsRow);
        p.add(Box.createVerticalStrut(8));

        JSeparator sep2 = new JSeparator(); sep2.setForeground(new Color(0xECEFF5)); sep2.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1));
        p.add(sep2);
        p.add(Box.createVerticalStrut(6));
        qualityCurrentLabel = new JLabel(" ");
        qualityCurrentLabel.setName("qualityCurrent");
        qualityCurrentLabel.setFont(Theme.ui(9.8f));
        qualityCurrentLabel.setForeground(Theme.INK2);
        qualityCurrentLabel.setAlignmentX(LEFT_ALIGNMENT);
        p.add(qualityCurrentLabel);
        qualityPopover = p;
    }

    private void refreshQualityPopover() {
        if (qualityPopover == null) return;
        if (qualityAutoSwitch != null) qualityAutoSwitch.setSelected(autoMode);
        if (qualityModeLabel != null) qualityModeLabel.setText(autoMode ? "自动（推荐）" : "手动");
        int sel = Math.max(0, Math.min(TIER_LABELS.length - 1, selectedQuality));
        updateResOption(res720, 1280, 720, sel);
        updateResOption(res1080, 1920, 1080, sel);
        updateResOption(res1440, 2560, 1440, sel);
        updateResOption(res4k, 3840, 2160, sel);
        updateFpsOption(fps30, 30, sel);
        updateFpsOption(fps60, 60, sel);
        updateFpsOption(fps120, 120, sel);
        int w = lastQualityW > 0 ? lastQualityW : TIER_W[sel];
        int h = lastQualityH > 0 ? lastQualityH : TIER_H[sel];
        int f = lastQualityFps > 0 ? lastQualityFps : TIER_FPS[sel];
        String route = transportShort == null || transportShort.isEmpty() ? (routeKnown() ? transportRaw : "未选择线路") : transportShort;
        String mode = autoQualityText != null && !autoQualityText.isEmpty() ? "自动 · " + autoQualityText
            : (autoMode ? "自动（推荐）" : "手动");
        String cur = "当前：" + w + "×" + h + " · " + f + "fps · " + currentCodec + " · " + route;
        if (qualityCurrentLabel != null) {
            String html = "<html><body style='width:330px'>" + escapeHtml(mode) + "<br>" + escapeHtml(cur) + "</body></html>";
            if (!html.equals(qualityCurrentLabel.getText())) qualityCurrentLabel.setText(html);
            qualityCurrentLabel.setToolTipText(mode + " · " + cur);
        }
        if (qualityPopover.isVisible()) {
            qualityPopover.revalidate();
            qualityPopover.repaint();
        }
    }

    private void updateResOption(QualityOption o, int w, int h, int sel) {
        if (o == null) return;
        String r = resOptionReason(w, h);
        o.setReason(r);
        o.setSelectedOption(TIER_W[sel] == w && TIER_H[sel] == h);
    }

    private void updateFpsOption(QualityOption o, int fps, int sel) {
        if (o == null) return;
        String r = fpsOptionReason(fps);
        o.setReason(r);
        o.setSelectedOption(TIER_FPS[sel] == fps);
    }

    private String shortResLabel(int w, int h) {
        if (w >= 3840 || h >= 2160) return "4K";
        if (w >= 2560 || h >= 1440) return "2K";
        if (w >= 1920 || h >= 1080) return "1080P";
        if (w >= 1280 || h >= 720) return "720P";
        return w + "×" + h;
    }

    private String resOptionReason(int w, int h) {
        if (hostRemoteKnown && hostRemote && (w > 1920 || h > 1080)) return "保活模式最高 1080P";
        if (isRelayRoute() && (w > 1920 || h > 1080)) return "中继模式最高 1080P";
        if (!hostCapsKnown) {
            if (w > 1920 || h > 1080) return "等待主机能力信息";
            return "";
        }
        if (w > hostScreenW || h > hostScreenH) return "主机屏幕仅 " + shortResLabel(hostScreenW, hostScreenH);
        if (w > hostMaxW || h > hostMaxH) return "主机采集上限 " + shortResLabel(hostMaxW, hostMaxH);
        if (!routeKnown() && (w > 1920 || h > 1080)) return "等待线路信息";
        for (int i = 0; i < TIER_LABELS.length; i++) {
            if (TIER_W[i] == w && TIER_H[i] == h && tierAllowed(i)) return "";
        }
        return "当前模式不支持该分辨率";
    }

    private String fpsOptionReason(int fps) {
        if (hostRemoteKnown && hostRemote && fps > 60) return "保活模式最高 60fps";
        if (isRelayRoute() && fps > 60) return "中继模式最高 60fps";
        if (!hostCapsKnown && fps > 60) return "等待主机能力信息";
        if (!routeKnown() && fps > 60) return "等待线路信息";
        if (hostCapsKnown && fps > hostMaxFps) return "主机上限 " + hostMaxFps + "fps";
        for (int i = 0; i < TIER_LABELS.length; i++) {
            if (TIER_FPS[i] == fps && tierAllowed(i)) return "";
        }
        return "主机屏幕不支持该帧率";
    }

    private void chooseResolution(int w, int h) {
        String reason = resOptionReason(w, h);
        if (reason != null && !reason.isEmpty()) return;
        int curFps = TIER_FPS[Math.max(0, Math.min(TIER_LABELS.length - 1, selectedQuality))];
        int best = -1, bestDiff = Integer.MAX_VALUE;
        for (int i = 0; i < TIER_LABELS.length; i++) {
            if (TIER_W[i] == w && TIER_H[i] == h && tierAllowed(i)) {
                int d = Math.abs(TIER_FPS[i] - curFps);
                if (d < bestDiff) { bestDiff = d; best = i; }
            }
        }
        if (best >= 0) applyManualTier(best);
    }

    private void chooseFps(int fps) {
        String reason = fpsOptionReason(fps);
        if (reason != null && !reason.isEmpty()) return;
        int curW = TIER_W[Math.max(0, Math.min(TIER_LABELS.length - 1, selectedQuality))];
        int curH = TIER_H[Math.max(0, Math.min(TIER_LABELS.length - 1, selectedQuality))];
        int best = -1, bestDiff = Integer.MAX_VALUE;
        for (int i = 0; i < TIER_LABELS.length; i++) {
            if (TIER_FPS[i] == fps && tierAllowed(i)) {
                int d = Math.abs(TIER_W[i] - curW) + Math.abs(TIER_H[i] - curH);
                if (d < bestDiff) { bestDiff = d; best = i; }
            }
        }
        if (best >= 0) applyManualTier(best);
    }

    private void applyManualTier(int idx) {
        autoMode = false;
        preferredQuality = idx;
        selectedQuality = idx;
        autoQualityText = null;
        syncQualityMenu();
        sendSelectedQuality();
    }

    private void setClientAutoMode(boolean on) {
        if (autoMode == on) { refreshQualityPopover(); return; }
        autoMode = on;
        if (!on) preferredQuality = selectedQuality; // snapshot current recommendation as manual choice
        boolean changed = ensureSelectionAllowed();
        if (changed && connected) sendSelectedQuality();
        syncQualityMenu();
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    void toggleQualityPopover() {
        if (qualityPopover == null) return;
        if (qualityPopover.isVisible()) closeQualityPopover();
        else openQualityPopover();
    }

    private void openQualityPopover() {
        if (!qualityMenu.isEnabled()) return;
        refreshQualityPopover();
        qualityPopover.setVisible(true);
        stage.revalidate();
        stage.repaint();
        if (qualityOutsideListener == null) {
            qualityOutsideListener = event -> {
                if (!(event instanceof MouseEvent) || event.getID() != MouseEvent.MOUSE_PRESSED) return;
                Object src = ((MouseEvent) event).getSource();
                if (!(src instanceof Component)) return;
                Component c = (Component) src;
                if (SwingUtilities.isDescendingFrom(c, qualityPopover) || SwingUtilities.isDescendingFrom(c, qualityMenu)) return;
                SwingUtilities.invokeLater(this::closeQualityPopover);
            };
            try { java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(qualityOutsideListener, java.awt.AWTEvent.MOUSE_EVENT_MASK); } catch (Exception ignore) { }
        }
    }

    void closeQualityPopover() {
        if (qualityPopover != null && qualityPopover.isVisible()) {
            qualityPopover.setVisible(false);
            if (stage != null) { stage.revalidate(); stage.repaint(); }
        }
        if (qualityOutsideListener != null) {
            try { java.awt.Toolkit.getDefaultToolkit().removeAWTEventListener(qualityOutsideListener); } catch (Exception ignore) { }
            qualityOutsideListener = null;
        }
    }

    boolean qualityPopoverVisibleForTest() { return qualityPopover != null && qualityPopover.isVisible(); }

    /**
     * Dynamic quality filtering: host caps (screenW/H, maxW/H, maxFps), remote (RDP) mode, and transport.
     * TURN relay is capped to 1080P/60; LAN/P2P may use full host caps. Before caps or route are known the list is
     * conservative (720P/1080P 30/60). 1440P and 4K are offered only when the screen/encoder caps allow them.
     */
    private boolean tierAllowed(int idx) {
        if (idx < 0 || idx >= TIER_LABELS.length) return false;
        int sw = hostCapsKnown ? hostScreenW : 1920;
        int sh = hostCapsKnown ? hostScreenH : 1080;
        int mw = hostCapsKnown ? hostMaxW : 1920;
        int mh = hostCapsKnown ? hostMaxH : 1080;
        int mf = hostCapsKnown ? hostMaxFps : 60;
        boolean routeKnown = routeKnown();
        boolean relay = isRelayRoute();
        if (!hostCapsKnown || !routeKnown || relay) {
            mw = Math.min(mw, 1920);
            mh = Math.min(mh, 1080);
            mf = Math.min(mf, 60);
        }
        if (hostRemoteKnown && hostRemote) { // RDP/keepalive host: <=1080p60
            mw = Math.min(mw, 1920);
            mh = Math.min(mh, 1080);
            mf = Math.min(mf, 60);
        }
        int limW = Math.max(1, Math.min(sw, mw)), limH = Math.max(1, Math.min(sh, mh));
        return TIER_W[idx] <= limW && TIER_H[idx] <= limH && TIER_FPS[idx] <= mf;
    }

    private boolean routeKnown() {
        String tr = transportRaw == null ? "" : transportRaw;
        return !tr.trim().isEmpty() && !"选择线路…".equals(tr.trim()) && !"-".equals(tr.trim());
    }

    private boolean isRelayRoute() {
        String tr = transportRaw == null ? "" : transportRaw;
        return routeKnown() && (tr.contains("中继") || tr.toUpperCase(java.util.Locale.ROOT).contains("TURN"));
    }

    /** Highest allowed tier, or 1080P 30 as the safe default when nothing else fits. */
    private int bestAllowedTier() {
        for (int i = TIER_LABELS.length - 1; i >= 0; i--) if (tierAllowed(i)) return i;
        return 1;
    }

    /**
     * Client "auto" recommendation:
     *  - before caps/route are known: 1080P 30 (conservative);
     *  - TURN or RDP keepalive: 1080P 30 (fallback 1080P 60 / 720P 30);
     *  - LAN/P2P normal console: 1440P 60 when screen/encoder support it, else 1080P 60, else lower.
     */
    private int autoRecommendedTier() {
        if (!hostCapsKnown || !routeKnown()) {
            if (tierAllowed(1)) return 1;
            return bestAllowedTier();
        }
        if ((hostRemoteKnown && hostRemote) || isRelayRoute()) {
            int[] prefs = { 1, 2, 0 }; // 1080P30, 1080P60, 720P30
            for (int i : prefs) if (i < TIER_LABELS.length && tierAllowed(i)) return i;
            return bestAllowedTier();
        }
        int[] prefs = { 4, 2, 1, 0 }; // 1440P60, 1080P60, 1080P30, 720P30
        for (int i : prefs) if (i < TIER_LABELS.length && tierAllowed(i)) return i;
        return bestAllowedTier();
    }

    /**
     * Keeps selectedQuality on an allowed tier. preferredQuality (user/default choice) is retained so that when
     * caps/route allow it again the controller returns to it; otherwise it falls back to the highest allowed tier.
     */
    private boolean ensureSelectionAllowed() {
        boolean changed = false;
        if (preferredQuality < 0 || preferredQuality >= TIER_LABELS.length) preferredQuality = 1;
        int target;
        if (autoMode) {
            target = autoRecommendedTier();
        } else {
            // Manual: use the user's tier if allowed, else the highest allowed tier (preferred is retained so
            // widening caps/route can restore it).
            target = tierAllowed(preferredQuality) ? preferredQuality : bestAllowedTier();
        }
        if (selectedQuality != target) {
            selectedQuality = target;
            autoQualityText = null;
            if (!autoMode) qualityFallbacks++;
            changed = true;
        }
        if (changed) syncQualityMenu();
        return changed;
    }

    void setPreferredQualityForTest(int idx) {
        preferredQuality = idx;
        ensureSelectionAllowed();
        syncQualityMenu();
    }

    private void syncQualityMenu() {
        if (qualityMenu != null) qualityMenu.refresh();
        refreshQualityPopover();
    }

    private void pickQuality(int idx) {
        if (!tierAllowed(idx)) return;
        autoMode = false;
        selectedQuality = idx;
        preferredQuality = idx;
        autoQualityText = null;
        syncQualityMenu();
        sendSelectedQuality();
        focusVideo();
    }

    int selectedQuality() { return selectedQuality; }

    /** Current tier text shown on the toolbar menu button (e.g. 「1080P 60 帧」). */
    String qualityTierText() { return TIER_LABELS[Math.max(0, Math.min(TIER_LABELS.length - 1, selectedQuality))]; }

    /** Text currently shown on the toolbar quality menu: user tier, or "自动 · 720P 30" while the host is auto-degraded. */
    String qualityMenuDisplayLabel() {
        String auto = autoQualityText;
        if (auto != null && !auto.isEmpty()) return "自动 · " + auto;
        if (autoMode) return "自动";
        return TIER_LABELS[Math.max(0, Math.min(TIER_LABELS.length - 1, selectedQuality))];
    }

    boolean autoModeForTest() { return autoMode; }

    java.util.List<Integer> availableTierIndexesForTest() {
        java.util.List<Integer> out = new java.util.ArrayList<>();
        for (int i = 0; i < TIER_LABELS.length; i++) if (tierAllowed(i)) out.add(i);
        return out;
    }

    java.util.List<String> availableTierLabelsForTest() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (int i = 0; i < TIER_LABELS.length; i++) if (tierAllowed(i)) out.add(TIER_LABELS[i]);
        return out;
    }

    void chooseQualityTierForTest(int idx) { pickQuality(idx); }

    int qualityFallbackCountForTest() { return qualityFallbacks; }

    int preferredQualityForTest() { return preferredQuality; }

    boolean hostCapsKnownForTest() { return hostCapsKnown; }

    boolean hostRemoteKnownForTest() { return hostRemoteKnown; }

    boolean hostRemoteForTest() { return hostRemote; }

    boolean tierAllowedForTest(int idx) { return tierAllowed(idx); }

    int toolbarPreferredWidthForTest() { return toolbar.getPreferredSize().width; }

    /** Sends the selected tier to the host as {t:"quality", fps, width, height}; the host clamps to its mode. */
    void sendSelectedQuality() {
        int idx = Math.max(0, Math.min(TIER_LABELS.length - 1, selectedQuality));
        if (app.ctrl == null || !app.ctrl.isConnected()) return;
        app.ctrl.sendQuality(TIER_FPS[idx], TIER_W[idx], TIER_H[idx]);
        app.log("请求画质: " + TIER_LABELS[idx] + " (" + TIER_FPS[idx] + "fps " + TIER_W[idx] + "x" + TIER_H[idx] + ")");
    }

    /** Maps the host's effective quality_state back to one of the seven tiers. */
    static int tierIndexFor(int width, int height, int fps) {
        if (width >= 3840 || height >= 2160) return 6;
        if (width >= 2560 || height >= 1440) return fps >= 120 ? 5 : 4;
        if (fps >= 120) return 3;
        if (fps >= 60) return 2;
        if (width > 0 && width <= 1280) return 0;
        return 1;
    }

    void setTransport(String text) {
        transportRaw = text == null ? "" : text;
        transportShort = shortTransport(text);
        transportTag.setText(text == null || text.isEmpty() || text.equals("-") ? "选择线路…" : text);
        boolean changed = ensureSelectionAllowed();
        syncQualityMenu();
        setQualityButtonsEnabled(connected);
        if (changed && connected) sendSelectedQuality();
        handle.revalidate();
        handle.repaint();
        refreshNetworkPanel();
        stage.revalidate();
    }

    void setStats(String codec, int width, int height, double fps, long kbps) {
        gotStats = true;
        actualFpsShown = fps;
        if (targetFpsShown > 0) {
            long now = System.currentTimeMillis();
            if (fps < targetFpsShown * 0.7) {
                if (lowFpsStartMs == 0) lowFpsStartMs = now;
                if (!lowFpsWarned && now - lowFpsStartMs >= 5000) {
                    lowFpsWarned = true;
                    app.log("帧率受限: 目标 " + targetFpsShown + "fps，实际 " + Math.round(fps) + "fps 持续≥5s（受采集/编码/带宽限制）");
                }
            } else {
                lowFpsStartMs = 0;
                if (lowFpsWarned) { lowFpsWarned = false; app.log("帧率恢复: 目标 " + targetFpsShown + "fps，实际 " + Math.round(fps) + "fps"); }
            }
            updateFpsHint();
        }
        String c = prettyCodec(codec);
        currentCodec = c;
        String text = c + " · " + width + "×" + height + " · " + Math.round(fps) + "fps";
        codecLabel.setText(text);
        codecLabel.setToolTipText("画面编码 · 分辨率 · 帧率");
        refreshQualityPopover();
        stage.revalidate();
    }

    private static String prettyCodec(String codec) {
        if (codec == null || codec.isEmpty()) return "H.264";
        String u = codec.toUpperCase();
        if (u.contains("264")) return "H.264";
        if (u.contains("265") || u.contains("HEVC")) return "H.265";
        if (u.contains("VP8")) return "VP8";
        if (u.contains("VP9")) return "VP9";
        if (u.contains("AV1")) return "AV1";
        return u.replace("VIDEO/", "");
    }

    private static String backendLabel(String backend) {
        if ("gdi".equals(backend)) return "GDI";
        if ("wgc".equals(backend)) return "WGC/GPU";
        if ("dxgi".equals(backend)) return "DXGI/GPU";
        return "原生/GPU";
    }

    void setQualityState(int width, int height, int fps, boolean remote, String backend) {
        setQualityState(width, height, fps, remote, backend, false, null, 0, 0, 0, 0, 0);
    }

    void setQualityState(int width, int height, int fps, boolean remote, String backend, boolean auto, String tier) {
        setQualityState(width, height, fps, remote, backend, auto, tier, 0, 0, 0, 0, 0);
    }

    /**
     * quality_state handler. Caps (screenW/H, maxW/H, maxFps) drive dynamic tier filtering together with remote mode
     * and transport. When the host reports auto=true it keeps the user's selected tier untouched and displays
     * "自动 · <实际档位>" instead; when auto recovers the menu shows the user's tier again.
     */
    void setQualityState(int width, int height, int fps, boolean remote, String backend, boolean auto, String tier,
                         int screenW, int screenH, int maxW, int maxH, int maxFps) {
        hostRemoteKnown = true;
        hostRemote = remote;
        if (screenW > 0 && screenH > 0 && maxW > 0 && maxH > 0 && maxFps > 0) {
            hostCapsKnown = true;
            hostScreenW = screenW; hostScreenH = screenH;
            hostMaxW = maxW; hostMaxH = maxH; hostMaxFps = maxFps;
        }
        lastQualityW = width; lastQualityH = height; lastQualityFps = fps;
        if (targetFpsShown != fps) { targetFpsShown = fps; lowFpsStartMs = 0; lowFpsWarned = false; }
        updateFpsHint();
        boolean selectionChanged = ensureSelectionAllowed();
        if (auto) {
            String label = tier != null && !tier.trim().isEmpty() ? tier.trim() : HostEngine.tierLabel(fps, width, height);
            autoQualityText = label;
            syncQualityMenu();
            setQualityButtonsEnabled(connected);
        } else {
            autoQualityText = null;
            int actual = tierIndexFor(width, height, fps);
            // Do not let a stale quality_state overwrite a selection just restored from new caps / auto mode.
            if (!autoMode && !selectionChanged && selectedQuality == preferredQuality && tierAllowed(actual) && actual != selectedQuality) {
                selectedQuality = actual;
                preferredQuality = actual;
            }
            syncQualityMenu();
            setQualityButtonsEnabled(connected);
        }
        if (selectionChanged && connected) sendSelectedQuality();

        if (!gotStats) codecLabel.setText("H.264 · " + width + "×" + height + " · " + fps + "fps");
        codecLabel.setToolTipText("画质当前档位：" + qualityMenuDisplayLabel() + " · " + (remote ? "保活/RDP" : "正常模式")
            + " · " + backendLabel(backend));
        stage.revalidate();
    }

    /** ui-smoke helper: make the picture visible so the region selection overlay has a real rect (no real video). */
    void regionPrepareForTest() {
        hasFrame = true;
        connected = true;
        videoW = 1920; videoH = 1080;
        // Keep the heavyweight VideoView hidden (no real frame in smoke): the lightweight selector overlay still
        // paints over the stage grid, so the selection UI screenshot shows the mask/rect/handles instead of black.
        videoView.setVisible(false);
        watermark.setVisible(false);
        stage.doLayout();
        stage.revalidate(); stage.repaint();
    }
    void previewForTest(String peer) {
        begin(peer, app.cfg.defaultQuality);
        setConnected();
        setTransport("局域网 (LAN)");
        setStats("H264", 1920, 1080, 30, 0);
        setQualityState(1920, 1080, 30, false, "native");
    }

    // ------------------------------------------------------------------ frames

    /** Called from the WebRTC frame thread. Hands the frame to VideoView and updates layout on the first frame. */
    void showFrame(VideoFrame f) {
        try {
            int w = f.buffer.getWidth(), h = f.buffer.getHeight();
            if (w > 0 && h > 0 && (w != videoW || h != videoH)) {
                videoW = w; videoH = h;
                final int fw = w, fh = h;
                SwingUtilities.invokeLater(() -> {
                    watermark.set("远程画面 " + fw + "×" + fh, "实时画面");
                    stage.revalidate();
                });
            }
            videoView.accept(f);
            if (frameCount++ == 0) SwingUtilities.invokeLater(this::firstFrameShown);
        } catch (Exception ignore) { }
    }

    private void firstFrameShown() {
        hasFrame = true;
        videoView.setVisible(true);
        updateCursorOverlay();
        watermark.setVisible(false);
        if (connected) updateStatus("已连接", new Color(0x35D69A));
        stage.revalidate();
        stage.repaint();
    }

    void setAudioPlayer(AudioPlayer p) {
        audioPlayer = p;
        if (p != null) p.setMuted(muted);
    }

    void setMuted(boolean m) {
        muted = m;
        if (audioPlayer != null) audioPlayer.setMuted(m);
        soundBtn.setText(muted ? "控制端静音" : "控制端有声");
        soundBtn.swapIcon(IconFactory.icon(muted ? "speakerOff" : "speaker", 14, new Color(0xD9F8EA)), false);
        updateMuteTag();
        app.log(muted ? "控制端已静音" : "控制端已取消静音");
        focusVideo();
    }

    // ------------------------------------------------------------------ input injection

    private void attachInput() {
        videoView.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                videoView.requestFocusInWindow();
                if (app.ctrl != null && app.ctrl.isConnected()) {
                    double[] p = norm(e);
                    if (p != null) { app.ctrl.move(p[0], p[1]); app.ctrl.button(e.getButton(), true); }
                }
            }
            @Override public void mouseReleased(MouseEvent e) {
                if (app.ctrl != null && app.ctrl.isConnected()) app.ctrl.button(e.getButton(), false);
            }
        });
        videoView.addMouseMotionListener(new MouseAdapter() {
            @Override public void mouseMoved(MouseEvent e) { sendMove(e); }
            @Override public void mouseDragged(MouseEvent e) { sendMove(e); }
        });
        videoView.addMouseWheelListener(e -> {
            if (app.ctrl != null && app.ctrl.isConnected()) app.ctrl.wheel(e.getWheelRotation());
        });
        videoView.addKeyListener(new KeyAdapter() {
            @Override public void keyPressed(KeyEvent e) {
                if (!inputEnabled || isModifier(e.getKeyCode()) || app.ctrl == null || !app.ctrl.isConnected()) return;
                app.ctrl.key(e.getKeyCode(), mods(e), true);
            }
            @Override public void keyReleased(KeyEvent e) {
                if (!inputEnabled || isModifier(e.getKeyCode()) || app.ctrl == null || !app.ctrl.isConnected()) return;
                app.ctrl.key(e.getKeyCode(), mods(e), false);
            }
        });
    }

    private void sendMove(MouseEvent e) {
        if (app.ctrl == null || !app.ctrl.isConnected()) return;
        double[] p = norm(e);
        if (p != null) app.ctrl.move(p[0], p[1]);
    }

    /** VideoView is sized to exactly the aspect-fitted picture, so local coords map linearly to 0..1. */
    private double[] norm(MouseEvent e) {
        int w = videoView.getWidth(), h = videoView.getHeight();
        if (w <= 0 || h <= 0) return null;
        double x = e.getX() / (double) w, y = e.getY() / (double) h;
        if (x < 0 || x > 1 || y < 0 || y > 1) return null;
        return new double[] { x, y };
    }

    private static boolean isModifier(int code) {
        return code == KeyEvent.VK_SHIFT || code == KeyEvent.VK_CONTROL || code == KeyEvent.VK_ALT
            || code == KeyEvent.VK_ALT_GRAPH || code == KeyEvent.VK_META;
    }

    private static int mods(KeyEvent e) {
        int m = 0;
        if (e.isShiftDown()) m |= 1;
        if (e.isControlDown()) m |= 2;
        if (e.isAltDown()) m |= 4;
        return m;
    }

    private void focusVideo() {
        if (hasFrame) SwingUtilities.invokeLater(() -> videoView.requestFocusInWindow());
    }

    // ------------------------------------------------------------------ stage painting

    private final class Stage extends JPanel {
        @Override public void doLayout() {
            int w = getWidth(), h = getHeight();
            int avail = Math.max(420, w - 24);
            boolean wantCompact = toolbarFullWidth() > avail;
            if (wantCompact != toolbarCompact) {
                toolbarCompact = wantCompact;
                applyToolbarCompact();
            }
            Dimension tp = toolbar.getPreferredSize();
            int tw = Math.min(Math.max(420, tp.width), avail);
            toolbar.setBounds((w - tw) / 2, 16, tw, 54);
            Dimension hp = handle.getPreferredSize();
            handle.setBounds((w - hp.width) / 2, 8, hp.width, hp.height);

            int vw = videoW, vh = videoH;
            if (hasFrame && vw > 0 && vh > 0) {
                double dw, dh;
                if (fit) {
                    double s = Math.min(w / (double) vw, h / (double) vh);
                    dw = vw * s; dh = vh * s;
                } else {
                    dw = vw; dh = vh;
                }
                int x = (int) Math.round((w - dw) / 2.0), y = (int) Math.round((h - dh) / 2.0);
                videoView.setBounds(x, y, Math.max(1, (int) Math.round(dw)), Math.max(1, (int) Math.round(dh)));
            } else {
                videoView.setBounds(0, 0, w, h);
            }
            if (cursorOverlay != null) cursorOverlay.setBounds(videoView.getBounds());
            if (regionSelector != null) regionSelector.setBounds(videoView.getBounds());
            if (regionNotice != null && regionNotice.isVisible()) {
                Dimension np = regionNotice.getPreferredSize();
                regionNotice.setBounds((w - np.width) / 2, 80, np.width, np.height);
            }
            if (netPanel != null) {
                int pw = 232, ph = 176;
                netPanel.setBounds(Math.max(8, w - pw - 16), 82, pw, ph);
            }

        if (qualityPopover != null && qualityPopover.isVisible()) {
            Dimension pp = qualityPopover.getPreferredSize();
            int pw = Math.min(382, Math.max(320, w - 16));
            int ph = Math.min(Math.max(220, pp.height), Math.max(160, h - 92));
            int px = (w - tw) / 2 + tw - pw - 18;
            px = Math.max(8, Math.min(w - pw - 8, px));
            qualityPopover.setBounds(px, 76, pw, ph);
        }            watermark.setBounds((w - 420) / 2, (h - 170) / 2, 420, 170);
            Dimension mp = muteTag.getPreferredSize();
            muteTag.setBounds(16, Math.max(0, h - 46), mp.width, 30);
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            g2.setPaint(Theme.grad(0, 0, w, h, new Color(0xEEF1FA), new Color(0xE4E9F7)));
            g2.fillRect(0, 0, w, h);
            try {
                g2.setPaint(new RadialGradientPaint(w + 20, -20, 380f, new float[] { 0f, 1f },
                    new Color[] { new Color(108, 92, 231, 46), new Color(108, 92, 231, 0) }));
                g2.fill(new Ellipse2D.Double(w - 380, -400, 800, 800));
                g2.setPaint(new RadialGradientPaint(-30, h + 30, 380f, new float[] { 0f, 1f },
                    new Color[] { new Color(74, 125, 255, 44), new Color(74, 125, 255, 0) }));
                g2.fill(new Ellipse2D.Double(-420, h - 400, 820, 820));
            } catch (Exception ignore) { }
            g2.setColor(new Color(108, 92, 231, 11));
            for (int x = 0; x < w; x += 48) g2.drawLine(x, 0, x, h);
            for (int y = 0; y < h; y += 48) g2.drawLine(0, y, w, y);
            for (int yy = 0; yy < 7; yy++) {
                for (int xx = 0; xx < 8; xx++) {
                    int a = (int) (38 * (1f - (xx + yy) / 16f));
                    if (a <= 2) continue;
                    g2.setColor(new Color(108, 92, 231, a));
                    g2.fillOval(w - 150 + xx * 16, h - 126 + yy * 16, 3, 3);
                }
            }
            g2.dispose();
        }
    }

    /** Centered placeholder shown until the first remote video frame arrives. */
    /** Centered status card shown while connecting / waiting for the first frame / switching after lock. */
    private final class Watermark extends JComponent {
        volatile String title = "远程画面 · 等待连接";
        private volatile String meta = "正在建立加密连接…";
        Watermark() { setOpaque(false); }
        void set(String title, String meta) {
            this.title = title == null ? "" : title;
            this.meta = meta == null ? "" : meta;
            repaint();
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) { g2.dispose(); return; }
            java.awt.Font tf = Theme.bold(Theme.FS_H3);
            java.awt.Font mf = Theme.ui(Theme.FS_CAPTION);
            int cardW = Math.max(220, Math.min(380, w - 48));
            int padX = 22, padY = 18;
            java.util.List<String> tl = wrapLines(g2, title, tf, cardW - padX * 2, 2);
            java.util.List<String> ml = wrapLines(g2, meta, mf, cardW - padX * 2, 2);
            FontMetrics tfm = g2.getFontMetrics(tf), mfm = g2.getFontMetrics(mf);
            int cardH = padY * 2 + tl.size() * tfm.getHeight() + (ml.isEmpty() ? 0 : 5 + ml.size() * mfm.getHeight());
            int x = (w - cardW) / 2, y = (h - cardH) / 2;
            // soft shadow + white surface + 1px line (tokens: surface/line)
            Theme.fillRound(g2, x + 1, y + 3, cardW, cardH, 20, new Color(23, 27, 38, 16));
            Theme.fillRound(g2, x, y, cardW, cardH, 20, new Color(255, 255, 255, 245));
            Theme.strokeRound(g2, x + .5, y + .5, cardW - 1, cardH - 1, 20, Theme.LINE);
            int ty = y + padY + tfm.getAscent();
            g2.setFont(tf);
            g2.setColor(Theme.INK);
            for (String line : tl) { g2.drawString(line, x + padX, ty); ty += tfm.getHeight(); }
            ty += 3;
            g2.setFont(mf);
            g2.setColor(Theme.MUTED);
            for (String line : ml) { g2.drawString(line, x + padX, ty + mfm.getAscent()); ty += mfm.getHeight(); }
            g2.dispose();
        }
    }

    /** Wraps text into at most maxLines lines of maxW pixels (character-based; CJK-friendly); last line ellipsized. */
    private static java.util.List<String> wrapLines(Graphics2D g2, String text, java.awt.Font font, int maxW, int maxLines) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        g2.setFont(font);
        FontMetrics fm = g2.getFontMetrics(font);
        String rest = text;
        while (!rest.isEmpty() && out.size() < maxLines) {
            int n = 0;
            while (n < rest.length() && fm.stringWidth(rest.substring(0, n + 1)) <= maxW) n++;
            if (n <= 0) n = 1;
            if (out.size() == maxLines - 1 && n < rest.length()) {
                // last allowed line: leave room for the ellipsis
                while (n > 1 && fm.stringWidth(rest.substring(0, n) + "…") > maxW) n--;
                out.add(rest.substring(0, n) + "…");
                rest = "";
            } else {
                out.add(rest.substring(0, n));
                rest = rest.substring(n);
            }
        }
        return out;
    }
}
