package com.xk.remote;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.GridLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionListener;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** The post-login "连接设备" workbench: local host card, connect card, RDP keepalive card, recent list. */
final class ConnectPage extends JPanel {
    private final UiApp app;

    final JLabel headKicker = Ui.label("工作台 · 已登录", Theme.bold(10.5f), new Color(0xA3ABBD));
    final Ui.StatePill pageChip = new Ui.StatePill("本机在线", new Color(0xE9F9F1), Theme.GREEN_DARK, Theme.GREEN, 10f);
    final JLabel idValue = Ui.label("", Theme.num(27f), Theme.INK);
    final JLabel codeValue = Ui.label("", Theme.bold(19f), Theme.PURPLE);
    final JLabel hostStatusLabel = Ui.label("被控状态 空闲", Theme.ui(9.8f), Theme.MUTED);
    /** Independent file-only connection state (device-list 「文件」): shown next to the control state, never as "被控中". */
    private volatile String hostFilePeer = "";
    private boolean hostControlled = false;
    private String hostControlDetail = "";
    final Ui.StatePill onlinePill = new Ui.StatePill("在线", new Color(0xE9F9F1), Theme.GREEN_DARK, Theme.GREEN, 10f);
    final Ui.Switch allowSwitch = new Ui.Switch();
    final Ui.InputBox peerId = Ui.InputBox.text("monitor", "输入对方本机 ID", 38);
    final Ui.InputBox peerCode = Ui.InputBox.text("lock", "6 位", 38);
    final Ui.FlatButton connectBtn = Ui.primary("连接", "arrowRight");
    final JLabel connectMsg = new JLabel("");
    final JPanel recentList = new JPanel();
    final JLabel recentMeta = Ui.label("最近记录", Theme.ui(10f), Theme.MUTED);

    final Ui.Switch keepSwitch = new Ui.Switch();
    final JPanel keepBody = new JPanel(new CardLayout());
    final Ui.InputBox keepUser = Ui.InputBox.text("user", "", 38);
    final Ui.InputBox keepPass = Ui.InputBox.password("lock", "", 38);

    private Timer keepSaveDebounce;
    private boolean keepLoaded = false;

    ConnectPage(UiApp app) {
        this.app = app;
        setOpaque(false);
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setBorder(new javax.swing.border.EmptyBorder(18, 24, 12, 24));

        JPanel head = buildHead();
        head.setAlignmentX(LEFT_ALIGNMENT);
        head.setPreferredSize(new Dimension(100, 60));
        head.setMaximumSize(new Dimension(Integer.MAX_VALUE, 60));
        add(head);
        add(Box.createVerticalStrut(12));

        JPanel grid = new JPanel(new GridLayout(1, 3, 14, 0));
        grid.setOpaque(false);
        grid.setAlignmentX(LEFT_ALIGNMENT);
        grid.setPreferredSize(new Dimension(100, 318));
        grid.setMaximumSize(new Dimension(Integer.MAX_VALUE, 318));
        grid.add(buildLocalCard());
        grid.add(buildConnectCard());
        grid.add(buildKeepaliveCard());
        add(grid);
        add(Box.createVerticalStrut(12));

        JPanel recent = buildRecentCard();
        recent.setAlignmentX(LEFT_ALIGNMENT);
        recent.setPreferredSize(new Dimension(100, 190));
        recent.setMaximumSize(new Dimension(Integer.MAX_VALUE, Integer.MAX_VALUE));
        add(recent);

        // ----- wiring -----
        allowSwitch.setName("allowSwitch");
        allowSwitch.setSelected(app.host == null || app.host.isEnabled());
        allowSwitch.addActionListener(e -> {
            boolean on = allowSwitch.isSelected();
            if (app.host != null) app.host.setEnabled(on);
            app.log(on ? "已允许其他设备控制本机" : "已关闭本机被控");
            if (app.shell != null) app.shell.refreshLocalState();
        });

        connectBtn.setName("btnConnect");
        connectBtn.addActionListener(e -> doConnect());
        peerCode.field().addActionListener(e -> doConnect());
        peerId.field().addActionListener(e -> { if (!peerCode.value().isEmpty()) doConnect(); else peerCode.focusField(); });

        keepSwitch.setName("keepSwitch");
        keepSwitch.setToolTipText("连接时若被控电脑锁屏，自动用 Windows 账号通过 RDP 进入");
        keepSwitch.addActionListener(e -> {
            boolean on = keepSwitch.isSelected();
            saveKeepPrefs();
            keepCardsShow(on ? "on" : "off");
            keepBody.revalidate();
            keepBody.repaint();
            app.log(on ? "锁屏降级进入: 已开启（连接时检测到锁屏自动执行）" : "锁屏降级进入: 已关闭");
        });
        keepUser.field().getDocument().addDocumentListener(keepDocListener());
        keepPass.field().getDocument().addDocumentListener(keepDocListener());
        keepSaveDebounce = new Timer(700, e -> saveKeepPrefs());
        keepSaveDebounce.setRepeats(false);

        // Prefill from config; credentials are remembered even while the switch is off.
        idValue.setText(app.cfg.id);
        codeValue.setText(app.cfg.pairCode);
        keepUser.setValue(app.cfg.keepUser == null || app.cfg.keepUser.isEmpty() ? "xk" : app.cfg.keepUser);
        keepPass.setValue(app.cfg.getKeepPassword());
        keepLoaded = true;
        keepSwitch.setSelected(app.cfg.keepaliveEnabled);
        keepCardsShow(app.cfg.keepaliveEnabled ? "on" : "off");
        refreshRecent();
    }

    // ------------------------------------------------------------------ header

    private JPanel buildHead() {
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.Y_AXIS));
        headKicker.setAlignmentX(LEFT_ALIGNMENT);
        left.add(headKicker);
        left.add(Box.createVerticalStrut(3));
        JPanel titleRow = new JPanel();
        titleRow.setOpaque(false);
        titleRow.setLayout(new BoxLayout(titleRow, BoxLayout.X_AXIS));
        titleRow.setAlignmentX(LEFT_ALIGNMENT);
        JLabel title = Ui.label("连接设备", Theme.bold(25f), Theme.INK);
        JLabel sub = Ui.label("输入对方的本机 ID 与配对码，开始远程协助", Theme.ui(11.5f), Theme.MUTED);
        titleRow.add(title);
        titleRow.add(Box.createHorizontalStrut(10));
        titleRow.add(sub);
        titleRow.add(Box.createHorizontalGlue());
        left.add(titleRow);
        head.add(left, BorderLayout.CENTER);
        pageChip.setName("pageChip");
        head.add(pageChip, BorderLayout.EAST);
        return head;
    }

    // ------------------------------------------------------------------ local card

    private JPanel cardHeader(String icon, Color badgeBg, Color badgeFg, String title, String sub, JComponentHolder right) {
        JPanel h = new JPanel(new BorderLayout(8, 0));
        h.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.X_AXIS));
        left.add(new Ui.IconBadge(icon, 32, 18, badgeBg, badgeFg, false));
        left.add(Box.createHorizontalStrut(8));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label(title, Theme.bold(12.5f), Theme.INK);
        JLabel s = Ui.label(sub, Theme.ui(9.8f), Theme.MUTED);
        t.setAlignmentX(LEFT_ALIGNMENT); s.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(t);
        texts.add(Box.createVerticalStrut(1));
        texts.add(s);
        left.add(texts);
        h.add(left, BorderLayout.CENTER);
        if (right != null && right.component != null) h.add(right.component, BorderLayout.EAST);
        return h;
    }
    /** Tiny holder so a nullable JComponent can be passed to cardHeader. */
    private static final class JComponentHolder {
        final javax.swing.JComponent component;
        JComponentHolder(javax.swing.JComponent c) { component = c; }
    }

    private JPanel buildLocalCard() {
        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(14, 16, 8, 16);
        card.add(cardHeader("monitor", new Color(0xEFEBFF), Theme.PURPLE, "本机（被控端）", "其他设备可连接这台电脑", new JComponentHolder(onlinePill)), BorderLayout.NORTH);

        JPanel body = new JPanel();
        body.setOpaque(false);
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.add(Box.createVerticalStrut(6));

        JPanel idLabelRow = new JPanel();
        idLabelRow.setOpaque(false);
        idLabelRow.setLayout(new BoxLayout(idLabelRow, BoxLayout.X_AXIS));
        idLabelRow.add(Ui.icon("hash", 12, new Color(0x8A93A6)));
        idLabelRow.add(Box.createHorizontalStrut(5));
        idLabelRow.add(Ui.label("本机 ID", Theme.bold(9.8f), new Color(0x7C86A0)));
        idLabelRow.add(Box.createHorizontalGlue());
        idLabelRow.setAlignmentX(LEFT_ALIGNMENT);
        idLabelRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 16));
        body.add(idLabelRow);
        body.add(Box.createVerticalStrut(2));

        JPanel idRow = new JPanel(new BorderLayout(8, 0));
        idRow.setOpaque(false);
        idRow.setAlignmentX(LEFT_ALIGNMENT);
        idRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        idValue.setName("localId");
        idRow.add(idValue, BorderLayout.CENTER);
        Ui.FlatButton copy = Ui.white("复制", "copy", 12);
        copy.setName("btnCopyId");
        copy.setFocusable(false);
        copy.addActionListener(e -> {
            try { Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(app.cfg.id), null); } catch (Exception ignore) { }
            copy.setText("已复制");
            app.log("已复制本机 ID " + app.cfg.id);
            Timer t = new Timer(1200, ev -> copy.setText("复制"));
            t.setRepeats(false); t.start();
        });
        idRow.add(copy, BorderLayout.EAST);
        body.add(idRow);
        body.add(Box.createVerticalStrut(8));

        Ui.RoundedPanel pair = new Ui.RoundedPanel(new BorderLayout(), new Color(0xF7F8FD), 11);
        pair.setBorder(new javax.swing.border.EmptyBorder(0, 10, 0, 8));
        pair.setAlignmentX(LEFT_ALIGNMENT);
        pair.setPreferredSize(new Dimension(100, 38));
        pair.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        JPanel pairLeft = new JPanel();
        pairLeft.setOpaque(false);
        pairLeft.setLayout(new BoxLayout(pairLeft, BoxLayout.X_AXIS));
        pairLeft.add(Ui.label("配对码", Theme.bold(9.5f), new Color(0x8A93A6)));
        pairLeft.add(Box.createHorizontalStrut(8));
        codeValue.setName("localCode");
        pairLeft.add(codeValue);
        pair.add(pairLeft, BorderLayout.CENTER);
        Ui.FlatButton regen = new Ui.FlatButton("换一个", Ui.BtnStyle.LINK, IconFactory.icon("refresh", 12, new Color(0x5660E9)), false).font(10f).padding(5, 2);
        regen.setName("btnRegenCode");
        regen.setFocusable(false);
        regen.addActionListener(e -> {
            app.cfg.pairCode = Config.randomCode();
            app.saveConfig();
            codeValue.setText(app.cfg.pairCode);
            app.log("配对码已更换为 " + app.cfg.pairCode);
        });
        pair.add(regen, BorderLayout.EAST);
        body.add(pair);
        body.add(Box.createVerticalStrut(10));

        JPanel allow = new JPanel(new BorderLayout(6, 0));
        allow.setOpaque(false);
        allow.setAlignmentX(LEFT_ALIGNMENT);
        allow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
        JPanel allowLeft = new JPanel();
        allowLeft.setOpaque(false);
        allowLeft.setLayout(new BoxLayout(allowLeft, BoxLayout.X_AXIS));
        allowLeft.add(new Ui.IconBadge("shield", 28, 15, new Color(0xEEF3FF), new Color(0x5A78E8), false));
        allowLeft.add(Box.createHorizontalStrut(8));
        JPanel allowTexts = new JPanel();
        allowTexts.setOpaque(false);
        allowTexts.setLayout(new BoxLayout(allowTexts, BoxLayout.Y_AXIS));
        JLabel at = Ui.label("允许被控", Theme.bold(10.5f), Theme.INK2);
        JLabel as = Ui.label("允许连接本机", Theme.ui(9f), Theme.MUTED);
        at.setAlignmentX(LEFT_ALIGNMENT); as.setAlignmentX(LEFT_ALIGNMENT);
        allowTexts.add(at); allowTexts.add(as);
        allowLeft.add(allowTexts);
        allow.add(allowLeft, BorderLayout.CENTER);
        JPanel allowRight = new JPanel();
        allowRight.setOpaque(false);
        allowRight.setLayout(new BoxLayout(allowRight, BoxLayout.X_AXIS));
        hostStatusLabel.setName("hostStatus");
        allowRight.add(hostStatusLabel);
        allowRight.add(Box.createHorizontalStrut(8));
        allowRight.add(allowSwitch);
        allow.add(allowRight, BorderLayout.EAST);
        body.add(allow);

        card.add(body, BorderLayout.CENTER);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setOpaque(false);
        wrap.add(card, BorderLayout.CENTER);
        return wrap;
    }

    // ------------------------------------------------------------------ connect card

    private JPanel buildConnectCard() {
        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(14, 16, 10, 16);
        card.add(cardHeader("link", new Color(0xEFEBFF), Theme.PURPLE, "连接到设备", "输入对方的本机 ID 和配对码", new JComponentHolder(Ui.Pill.purple("加密传输"))), BorderLayout.NORTH);

        JPanel body = new JPanel();
        body.setOpaque(false);
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.add(Box.createVerticalGlue());

        JPanel fields = new JPanel();
        fields.setOpaque(false);
        fields.setLayout(new BoxLayout(fields, BoxLayout.X_AXIS));
        fields.setAlignmentX(LEFT_ALIGNMENT);
        fields.setPreferredSize(new Dimension(100, 60));
        fields.setMaximumSize(new Dimension(Integer.MAX_VALUE, 60));

        JPanel idCol = new JPanel();
        idCol.setOpaque(false);
        idCol.setLayout(new BoxLayout(idCol, BoxLayout.Y_AXIS));
        JLabel idLab = Ui.label("对方 ID", Theme.bold(9.8f), new Color(0x7C86A0));
        idLab.setAlignmentX(LEFT_ALIGNMENT);
        idCol.add(idLab);
        idCol.add(Box.createVerticalStrut(4));
        peerId.setName("peerId");
        peerId.setPreferredSize(new Dimension(150, 38));
        peerId.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        idCol.add(peerId);
        idCol.setPreferredSize(new Dimension(150, 58));
        idCol.setMaximumSize(new Dimension(Integer.MAX_VALUE, 58));
        fields.add(idCol);
        fields.add(Box.createHorizontalStrut(8));

        JPanel codeCol = new JPanel();
        codeCol.setOpaque(false);
        codeCol.setLayout(new BoxLayout(codeCol, BoxLayout.Y_AXIS));
        JLabel codeLab = Ui.label("配对码", Theme.bold(9.8f), new Color(0x7C86A0));
        codeLab.setAlignmentX(LEFT_ALIGNMENT);
        codeCol.add(codeLab);
        codeCol.add(Box.createVerticalStrut(4));
        peerCode.setName("peerCode");
        peerCode.setPreferredSize(new Dimension(88, 38));
        peerCode.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        codeCol.add(peerCode);
        codeCol.setPreferredSize(new Dimension(88, 58));
        codeCol.setMinimumSize(new Dimension(80, 58));
        codeCol.setMaximumSize(new Dimension(96, 58));
        fields.add(codeCol);
        body.add(fields);
        body.add(Box.createVerticalStrut(10));

        connectBtn.setName("btnConnect");
        connectBtn.setPreferredSize(new Dimension(100, 42));
        connectBtn.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
        connectBtn.setAlignmentX(LEFT_ALIGNMENT);
        body.add(connectBtn);
        body.add(Box.createVerticalStrut(10));

        Ui.RoundedPanel route = new Ui.RoundedPanel(new BorderLayout(7, 0), new Color(0xFAFBFE), 12);
        route.setBorderColor(new Color(0xE8EBF5));
        route.setBorder(new javax.swing.border.EmptyBorder(3, 10, 3, 9));
        route.setAlignmentX(LEFT_ALIGNMENT);
        route.setPreferredSize(new Dimension(100, 46));
        route.setMaximumSize(new Dimension(Integer.MAX_VALUE, 46));
        route.add(Ui.icon("info", 13, new Color(0x8D96AC)), BorderLayout.WEST);
        JLabel routeText = new JLabel("<html><body style='color:#7C86A0'>同一局域网内自动直连；否则优先直连，连不上时自动走<b>中继</b>。</body></html>");
        routeText.setFont(Theme.ui(9.5f));
        route.add(routeText, BorderLayout.CENTER);
        body.add(route);
        body.add(Box.createVerticalStrut(4));

        connectMsg.setName("connectMsg");
        connectMsg.setFont(Theme.ui(10f));
        connectMsg.setForeground(Theme.MUTED);
        connectMsg.setVerticalAlignment(javax.swing.SwingConstants.TOP);
        connectMsg.setAlignmentX(LEFT_ALIGNMENT);
        connectMsg.setMaximumSize(new Dimension(Integer.MAX_VALUE, 44));
        connectMsg.setPreferredSize(new Dimension(100, 44));
        body.add(connectMsg);
        body.add(Box.createVerticalGlue());
        card.add(body, BorderLayout.CENTER);

        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setOpaque(false);
        wrap.add(card, BorderLayout.CENTER);
        return wrap;
    }

    // ------------------------------------------------------------------ lock-screen fallback card

    static final String FALLBACK_TITLE = "锁屏后继续连接（RDP）";
    static final String FALLBACK_DESC = "对方锁屏时，用保存的 Windows 账号继续连接";

    /**
     * "锁屏降级进入" configuration card: only a switch plus the remembered Windows credentials.
     * There is deliberately no manual start/stop button and no status polling here — the downgrade
     * is started automatically by UiApp only when a connection is rejected with no_screen.
     */
    private JPanel buildKeepaliveCard() {
        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(14, 16, 12, 16);

        JPanel header = new JPanel(new BorderLayout(8, 0));
        header.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.X_AXIS));
        left.add(new Ui.IconBadge("pulse", 32, 18, new Color(0xEFEBFF), Theme.PURPLE, false));
        left.add(Box.createHorizontalStrut(8));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label(FALLBACK_TITLE, Theme.bold(12.5f), Theme.INK);
        JLabel s = new JLabel("<html><body style='color:#8A93A6'>对方锁屏时，用保存的 Windows 账号<br>继续连接到锁屏后的桌面</body></html>");
        s.setFont(Theme.ui(9.5f));
        t.setAlignmentX(LEFT_ALIGNMENT); s.setAlignmentX(LEFT_ALIGNMENT);
        t.setName("fallbackTitle"); s.setName("fallbackDesc");
        texts.add(t); texts.add(Box.createVerticalStrut(2)); texts.add(s);
        left.add(texts);
        header.add(left, BorderLayout.CENTER);
        header.add(keepSwitch, BorderLayout.EAST);
        card.add(header, BorderLayout.NORTH);

        keepBody.setOpaque(false);
        Ui.RoundedPanel offBox = new Ui.RoundedPanel(new java.awt.GridBagLayout(), new Color(0xFAFBFE), 12);
        offBox.setBorderColor(new Color(0xDCE3F1));
        offBox.setDashed(true);
        offBox.setBorder(new javax.swing.border.EmptyBorder(8, 8, 8, 8));
        JPanel offInner = new JPanel();
        offInner.setOpaque(false);
        offInner.setLayout(new BoxLayout(offInner, BoxLayout.Y_AXIS));
        Ui.IconBadge timerBadge = new Ui.IconBadge("timer", 44, 22, new Color(0xF0EEFF), new Color(0x6F78E8), false);
        timerBadge.setAlignmentX(CENTER_ALIGNMENT);
        offInner.add(timerBadge);
        offInner.add(Box.createVerticalStrut(6));
        JLabel offTitle = Ui.label("锁屏降级进入已关闭", Theme.bold(11.5f), new Color(0x4B546A));
        offTitle.setAlignmentX(CENTER_ALIGNMENT);
        offInner.add(offTitle);
        offInner.add(Box.createVerticalStrut(3));
        JLabel offText = Ui.label("开启后才会显示 Windows 用户名与密码", Theme.ui(9.5f), Theme.MUTED);
        offText.setAlignmentX(CENTER_ALIGNMENT);
        offInner.add(offText);
        offBox.add(offInner);
        JPanel offWrap = new JPanel(new BorderLayout());
        offWrap.setOpaque(false);
        offWrap.setBorder(new javax.swing.border.EmptyBorder(10, 0, 0, 0));
        offWrap.add(offBox, BorderLayout.CENTER);
        keepBody.add(offWrap, "off");

        JPanel on = new JPanel();
        on.setOpaque(false);
        on.setLayout(new BoxLayout(on, BoxLayout.Y_AXIS));
        on.setBorder(new javax.swing.border.EmptyBorder(10, 0, 0, 0));

        JPanel cols = new JPanel();
        cols.setOpaque(false);
        cols.setLayout(new BoxLayout(cols, BoxLayout.X_AXIS));
        cols.setAlignmentX(LEFT_ALIGNMENT);
        cols.setPreferredSize(new Dimension(100, 58));
        cols.setMaximumSize(new Dimension(Integer.MAX_VALUE, 58));

        JPanel uc = new JPanel();
        uc.setOpaque(false);
        uc.setLayout(new BoxLayout(uc, BoxLayout.Y_AXIS));
        JLabel ul = Ui.label("Windows 用户名", Theme.bold(9.8f), new Color(0x7C86A0));
        ul.setAlignmentX(LEFT_ALIGNMENT);
        uc.add(ul);
        uc.add(Box.createVerticalStrut(4));
        keepUser.setName("keepUser");
        keepUser.setPreferredSize(new Dimension(118, 38));
        keepUser.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        uc.add(keepUser);
        uc.setPreferredSize(new Dimension(118, 57));
        uc.setMaximumSize(new Dimension(Integer.MAX_VALUE, 57));
        cols.add(uc);
        cols.add(Box.createHorizontalStrut(8));

        JPanel pc = new JPanel();
        pc.setOpaque(false);
        pc.setLayout(new BoxLayout(pc, BoxLayout.Y_AXIS));
        JLabel pl = Ui.label("密码", Theme.bold(9.8f), new Color(0x7C86A0));
        pl.setAlignmentX(LEFT_ALIGNMENT);
        pc.add(pl);
        pc.add(Box.createVerticalStrut(4));
        keepPass.setName("keepPass");
        keepPass.setPreferredSize(new Dimension(118, 38));
        keepPass.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        pc.add(keepPass);
        pc.setPreferredSize(new Dimension(118, 57));
        pc.setMaximumSize(new Dimension(Integer.MAX_VALUE, 57));
        cols.add(pc);
        on.add(cols);
        on.add(Box.createVerticalGlue());

        JLabel hint = new JLabel("<html><body style='color:#8A93A6'>仅检测到锁屏时自动启动 RDP，正常连接不会启动；<br>连接结束、失败或退出时自动停止。</body></html>");
        hint.setFont(Theme.ui(9.5f));
        hint.setAlignmentX(LEFT_ALIGNMENT);
        hint.setPreferredSize(new Dimension(100, 32));
        hint.setMaximumSize(new Dimension(Integer.MAX_VALUE, 32));
        on.add(hint);
        keepBody.add(on, "on");

        card.add(keepBody, BorderLayout.CENTER);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setOpaque(false);
        wrap.add(card, BorderLayout.CENTER);
        return wrap;
    }

    private void keepCardsShow(String name) {
        ((CardLayout) keepBody.getLayout()).show(keepBody, name);
    }

    private DocumentListener keepDocListener() {
        return new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { docChanged(); }
            @Override public void removeUpdate(DocumentEvent e) { docChanged(); }
            @Override public void changedUpdate(DocumentEvent e) { docChanged(); }
        };
    }

    private void docChanged() {
        if (!keepLoaded) return;
        if (keepSaveDebounce != null) keepSaveDebounce.restart();
    }

    private void saveKeepPrefs() {
        if (!keepLoaded) return;
        app.cfg.keepaliveEnabled = keepSwitch.isSelected();
        app.cfg.keepUser = keepUser.value().trim();
        app.cfg.setKeepPassword(keepPass.value());
        app.saveConfig();
    }

    /** Called by UiApp when the signaling socket changes state (status chips only). */
    void onSignalStatus(boolean online) {
        if (pageChip != null) {
            if (online) pageChip.set("本机在线", new Color(0xE9F9F1), Theme.GREEN_DARK, Theme.GREEN);
            else pageChip.set("本机离线", new Color(0xF1F3F9), new Color(0x7C869C), null);
        }
        if (online) onlinePill.set("在线", new Color(0xE9F9F1), Theme.GREEN_DARK, Theme.GREEN);
        else onlinePill.set("离线", new Color(0xF1F3F9), new Color(0x7C869C), null);
    }

    /** Persists the remembered credentials when the app exits. */
    void savePrefsOnExit() { saveKeepPrefs(); }

    // ------------------------------------------------------------------ recent connections

    private JPanel buildRecentCard() {
        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(14, 16, 10, 16);
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.X_AXIS));
        left.add(new Ui.IconBadge("clock", 32, 18, new Color(0xEFEBFF), Theme.PURPLE, false));
        left.add(Box.createHorizontalStrut(8));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label("最近连接", Theme.bold(12.5f), Theme.INK);
        JLabel s = Ui.label("快速回到最近协作过的设备", Theme.ui(9.8f), Theme.MUTED);
        t.setAlignmentX(LEFT_ALIGNMENT); s.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(t); texts.add(Box.createVerticalStrut(1)); texts.add(s);
        left.add(texts);
        head.add(left, BorderLayout.CENTER);
        recentMeta.setName("recentMeta");
        head.add(recentMeta, BorderLayout.EAST);
        card.add(head, BorderLayout.NORTH);

        recentList.setOpaque(false);
        recentList.setLayout(new BoxLayout(recentList, BoxLayout.Y_AXIS));
        JPanel listWrap = new JPanel(new BorderLayout());
        listWrap.setOpaque(false);
        listWrap.setBorder(new javax.swing.border.EmptyBorder(8, 0, 0, 0));
        listWrap.add(recentList, BorderLayout.CENTER);
        card.add(listWrap, BorderLayout.CENTER);
        return card;
    }

    void refreshRecent() {
        recentList.removeAll();
        List<Config.Recent> list = app.cfg.recent;
        int shown = 0;
        if (list != null) {
            for (final Config.Recent r : list) {
                if (r == null || r.id == null) continue;
                if (shown >= 3) break;
                recentList.add(buildRecentRow(r));
                shown++;
            }
        }
        if (shown == 0) {
            JLabel empty = Ui.label("还没有连接记录，输入对方 ID 和配对码开始第一次连接。", Theme.ui(10.5f), new Color(0x9AA3B6));
            empty.setAlignmentX(LEFT_ALIGNMENT);
            empty.setBorder(new javax.swing.border.EmptyBorder(16, 4, 0, 0));
            recentList.add(empty);
        }
        recentMeta.setText(list == null || list.isEmpty() ? "最近 7 天" : "最近记录");
        recentList.revalidate();
        recentList.repaint();
    }

    private JPanel buildRecentRow(final Config.Recent r) {
        JPanel row = new JPanel(new BorderLayout(10, 0));
        row.setOpaque(false);
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setBorder(new javax.swing.border.EmptyBorder(5, 0, 5, 0));
        row.setPreferredSize(new Dimension(100, 40));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
        row.add(new Ui.IconBadge("monitor", 28, 16, new Color(0xF2F4FB), new Color(0x6C7BD9), false), BorderLayout.WEST);
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        String name = r.name == null || r.name.trim().isEmpty() ? ("设备 " + r.id) : r.name;
        JLabel n = Ui.label(name, Theme.bold(11.3f), Theme.INK);
        JLabel m = Ui.label("ID " + r.id + " · " + timeText(r.lastUsed), Theme.ui(9.5f), Theme.MUTED);
        n.setAlignmentX(LEFT_ALIGNMENT); m.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(n); texts.add(Box.createVerticalStrut(1)); texts.add(m);
        row.add(texts, BorderLayout.CENTER);
        JPanel side = new JPanel();
        side.setOpaque(false);
        side.setLayout(new BoxLayout(side, BoxLayout.X_AXIS));
        side.add(r.lan ? Ui.Pill.purple("局域网") : Ui.Pill.gray("直连"));
        side.add(Box.createHorizontalStrut(8));
        Ui.FlatButton fill = new Ui.FlatButton("填入", Ui.BtnStyle.WHITE, IconFactory.icon("chevronRight", 11, new Color(0x8A93A6)), true).font(10f).padding(8, 4).radius(9);
        fill.setName("recentFill-" + r.id);
        fill.setToolTipText("填入对方 ID，输入配对码后连接");
        fill.setFocusable(false);
        fill.addActionListener(e -> {
            peerId.setValue(r.id);
            peerCode.setValue("");
            peerCode.focusField();
            setConnectMsg("已填入对方 ID，请输入配对码后连接", Theme.PURPLE);
        });
        side.add(fill);
        row.add(side, BorderLayout.EAST);
        return row;
    }

    private static String timeText(long t) {
        long now = System.currentTimeMillis();
        long d = Math.max(0, now - t);
        if (d < 60_000) return "刚刚";
        if (d < 3_600_000) return (d / 60_000) + " 分钟前";
        if (d < 86_400_000) return (d / 3_600_000) + " 小时前";
        return DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(t));
    }

    /** Marks the most recent entry for this peer as LAN when the transport resolves to LAN. */
    void markRecentLan(String peerId, boolean lan) {
        if (peerId == null || app.cfg.recent == null) return;
        for (Config.Recent r : app.cfg.recent) {
            if (r != null && peerId.equals(r.id)) {
                if (r.lan != lan) { r.lan = lan; app.saveConfig(); refreshRecent(); }
                break;
            }
        }
    }

    /** Updates a recent entry's display name once known from the signaling handshake. */
    void markHostState(boolean controlled, String peerId, String detail) {
        hostControlled = controlled;
        hostControlDetail = detail == null ? "" : detail;
        updateHostStatusLabel();
        if (app.shell != null) app.shell.refreshLocalState();
    }

    /**
     * Independent file-only connection (device-list 「文件」): the host shows "正在与 &lt;peer&gt; 传输文件" alongside the
     * control state (coexists with a normal control session) and never as "被控中".
     */
    void setHostFileState(boolean active, String peerId) {
        hostFilePeer = active && peerId != null ? peerId.trim() : "";
        updateHostStatusLabel();
        if (app.shell != null) app.shell.refreshLocalState();
    }

    private void updateHostStatusLabel() {
        String state = hostControlled ? "被控中" : (hostControlDetail.contains("已配对") ? "连接中" : "空闲");
        String color = hostControlled || "连接中".equals(state) ? "#5860E7" : "#8A93A6";
        String html = "被控状态 <b><font color='" + color + "'>" + state + "</font></b>";
        if (!hostFilePeer.isEmpty()) {
            html += " · <b><font color='#139D66'>正在与 " + hostFilePeer + " 传输文件</font></b>";
        }
        hostStatusLabel.setText("<html>" + html + "</html>");
        String tip = hostControlDetail;
        if (!hostFilePeer.isEmpty()) {
            tip = (tip.isEmpty() ? "" : tip + " · ") + "文件互传（仅文件通道）：正在与 " + hostFilePeer + " 传输文件";
        }
        hostStatusLabel.setToolTipText(tip);
    }

    /** Device-list 「连接」: prefill the device ID and focus the pairing-code field. */
    void prefillPeer(String deviceId) {
        String id = deviceId == null ? "" : deviceId.trim();
        peerId.field().setText(id);
        peerCode.field().setText("");
        setConnectMsg("已填入设备 ID，请输入 6 位配对码后连接", Theme.MUTED);
        javax.swing.SwingUtilities.invokeLater(peerCode::focusField);
    }

    // ------------------------------------------------------------------ connect action

    private void doConnect() {
        String peer = peerId.value().trim();
        String code = peerCode.value().trim();
        if (!peer.matches("\\d{6,12}")) {
            setConnectMsg("请输入正确的对方 ID（6-12 位数字）", Theme.RED);
            peerId.focusField();
            return;
        }
        if (code.isEmpty()) {
            setConnectMsg("请输入 6 位配对码", Theme.RED);
            peerCode.focusField();
            return;
        }
        setConnectMsg("", Theme.MUTED);
        app.connectTo(peer, code);
    }

    void setConnectMsg(String msg, Color color) {
        String plain = msg == null ? "" : msg;
        connectMsg.setForeground(color);
        String hex = String.format("#%06X", color == null ? 0x8A93A6 : (color.getRGB() & 0xFFFFFF));
        String esc = plain.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        connectMsg.setText(plain.isEmpty() ? "" : "<html><body style='color:" + hex + "'>" + esc + "</body></html>");
        connectMsg.setToolTipText(plain);
    }

    /** Called when the connect page is shown again. */
    void onShown() {
        if (app.host != null) allowSwitch.setSelected(app.host.isEnabled());
        refreshRecent();
        SwingUtilities.invokeLater(() -> {
            if (peerId.value().isEmpty()) peerId.focusField(); else if (peerCode.value().isEmpty()) peerCode.focusField();
        });
    }
}
