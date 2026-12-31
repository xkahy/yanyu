package com.xk.remote;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.RoundRectangle2D;

/** Signed-in application shell: 224px sidebar + page cards. */
final class ShellView extends JPanel {
    private final UiApp app;
    final ConnectPage connectPage;
    final DevicesPage devicesPage;
    final MappingsPage mappingsPage;
    final SettingsPage settingsPage;
    private final CardLayout pagesLayout = new CardLayout();
    private final JPanel pages = new JPanel(pagesLayout);
    private NavItem navConnect, navDevices, navMappings, navSettings;
    private final JLabel userName = Ui.label("本地模式", Theme.bold(11.5f), Theme.INK);
    private final JLabel userStatus = Ui.label("在线", Theme.ui(9.5f), Theme.MUTED);
    private final Ui.Avatar avatar = new Ui.Avatar("妍", 36, Theme.PURPLE, Theme.BLUE);
    private final JLabel overviewOnline = Ui.label("● 在线", Theme.bold(9.8f), Theme.GREEN_DARK);
    private final JLabel overviewId = Ui.label("", Theme.num(20f), new Color(0x273043));
    private final JLabel overviewMeta = new JLabel();
    private String current = "connect";
    private boolean signalOnline = false;

    ShellView(UiApp app) {
        super(new BorderLayout());
        this.app = app;
        setOpaque(false);

        connectPage = new ConnectPage(app);
        devicesPage = new DevicesPage(app);
        mappingsPage = new MappingsPage(app);
        settingsPage = new SettingsPage(app);
        pages.setOpaque(false);
        pages.add(connectPage, "connect");
        pages.add(devicesPage, "devices");
        pages.add(mappingsPage, "mappings");
        pages.add(settingsPage, "settings");

        add(buildSidebar(), BorderLayout.WEST);
        add(pages, BorderLayout.CENTER);

        overviewId.setText(app.cfg.id);
        pagesLayout.show(pages, "connect");
        refreshLocalState();
        refreshAccount();
    }

    private JPanel buildSidebar() {
        JPanel side = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = Theme.g2(g);
                g2.setPaint(Theme.grad(0, 0, 0, getHeight(), new Color(0xFCFCFF), new Color(0xF8F9FE)));
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setColor(Theme.LINE);
                g2.drawLine(getWidth() - 1, 0, getWidth() - 1, getHeight());
                g2.dispose();
            }
        };
        side.setOpaque(false);
        side.setPreferredSize(new Dimension(224, 10));

        JPanel top = new JPanel();
        top.setOpaque(false);
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.setBorder(new javax.swing.border.EmptyBorder(18, 14, 0, 14));

        JPanel brand = new JPanel();
        brand.setOpaque(false);
        brand.setLayout(new BoxLayout(brand, BoxLayout.X_AXIS));
        brand.setAlignmentX(LEFT_ALIGNMENT);
        brand.setBorder(new javax.swing.border.EmptyBorder(0, 6, 0, 0));
        JLabel logo = new JLabel(new javax.swing.ImageIcon(Brand.image(38)));
        brand.add(logo);
        brand.add(Box.createHorizontalStrut(10));
        JPanel names = new JPanel();
        names.setOpaque(false);
        names.setLayout(new BoxLayout(names, BoxLayout.Y_AXIS));
        JPanel wm = new JPanel();
        wm.setOpaque(false);
        wm.setLayout(new BoxLayout(wm, BoxLayout.X_AXIS));
        wm.add(Brand.wordmark(27f, 16f, Theme.INK, Theme.INK));
        wm.setAlignmentX(LEFT_ALIGNMENT);
        names.add(wm);
        JLabel en = Ui.label("YanYu Remote", Theme.bold(9f), Theme.FAINT);
        en.setAlignmentX(LEFT_ALIGNMENT);
        names.add(Box.createVerticalStrut(2));
        names.add(en);
        brand.add(names);
        brand.setPreferredSize(new Dimension(196, 42));
        brand.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
        top.add(brand);

        top.add(Box.createVerticalStrut(18));
        JLabel kicker = Ui.label("工作台", Theme.bold(9.5f), new Color(0xA3ABBD));
        kicker.setAlignmentX(LEFT_ALIGNMENT);
        kicker.setBorder(new javax.swing.border.EmptyBorder(0, 10, 0, 0));
        kicker.setMaximumSize(new Dimension(Integer.MAX_VALUE, 14));
        top.add(kicker);
        top.add(Box.createVerticalStrut(7));

        navConnect = new NavItem("连接", "link", () -> app.showShellPage("connect"));
        navConnect.setName("navConnect");
        navDevices = new NavItem("设备", "devices", () -> app.showShellPage("devices"));
        navDevices.setName("navDevices");
        navMappings = new NavItem("端口映射", "globe", () -> app.showShellPage("mappings"));
        navMappings.setName("navMappings");
        navSettings = new NavItem("设置", "sliders", () -> app.showShellPage("settings"));
        navSettings.setName("navSettings");
        JPanel nav = new JPanel();
        nav.setOpaque(false);
        nav.setLayout(new BoxLayout(nav, BoxLayout.Y_AXIS));
        nav.setAlignmentX(LEFT_ALIGNMENT);
        nav.add(navConnect);
        nav.add(Box.createVerticalStrut(6));
        nav.add(navDevices);
        nav.add(Box.createVerticalStrut(6));
        nav.add(navMappings);
        nav.add(Box.createVerticalStrut(6));
        nav.add(navSettings);
        nav.setPreferredSize(new Dimension(196, 186));
        nav.setMaximumSize(new Dimension(Integer.MAX_VALUE, 186));
        top.add(nav);

        JPanel lower = new JPanel();
        lower.setOpaque(false);
        lower.setLayout(new BoxLayout(lower, BoxLayout.Y_AXIS));
        lower.setBorder(new javax.swing.border.EmptyBorder(10, 14, 12, 14));
        lower.add(buildOverview());
        lower.add(Box.createVerticalStrut(10));
        lower.add(buildTip());
        lower.add(Box.createVerticalStrut(10));
        lower.add(buildAccount());

        side.add(top, BorderLayout.NORTH);
        side.add(lower, BorderLayout.SOUTH);
        return side;
    }

    private JPanel buildOverview() {
        Ui.RoundedPanel p = new Ui.RoundedPanel(new BorderLayout(), Color.WHITE, 14);
        p.setBorderColor(new Color(0xEEF1F8));
        p.setBorder(new javax.swing.border.EmptyBorder(9, 12, 9, 12));
        p.setAlignmentX(LEFT_ALIGNMENT);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 84));

        JPanel content = new JPanel();
        content.setOpaque(false);
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));

        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        head.setAlignmentX(LEFT_ALIGNMENT);
        head.add(Ui.label("本机状态", Theme.bold(9.5f), Theme.MUTED), BorderLayout.WEST);
        overviewOnline.setName("sidebarOnline");
        head.add(overviewOnline, BorderLayout.EAST);
        head.setMaximumSize(new Dimension(Integer.MAX_VALUE, 14));
        content.add(head);
        content.add(Box.createVerticalStrut(4));
        overviewId.setAlignmentX(LEFT_ALIGNMENT);
        overviewId.setName("sidebarId");
        overviewId.setMaximumSize(new Dimension(Integer.MAX_VALUE, 26));
        content.add(overviewId);
        content.add(Box.createVerticalStrut(3));
        overviewMeta.setFont(Theme.ui(9.5f));
        overviewMeta.setForeground(Theme.MUTED);
        overviewMeta.setAlignmentX(LEFT_ALIGNMENT);
        overviewMeta.setMaximumSize(new Dimension(Integer.MAX_VALUE, 14));
        content.add(overviewMeta);

        p.add(content, BorderLayout.CENTER);
        return p;
    }

    private JPanel buildTip() {
        JPanel tip = new JPanel() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = Theme.g2(g);
                Theme.fillRound(g2, 0, 0, getWidth(), getHeight(), 15, Theme.grad(0, 0, getWidth(), getHeight(), new Color(0xF3F0FF), new Color(0xEAF3FF)));
                Theme.strokeRound(g2, 0.5, 0.5, getWidth() - 1, getHeight() - 1, 15, new Color(0xE9EAFF));
                g2.dispose();
            }
        };
        tip.setOpaque(false);
        tip.setLayout(new BoxLayout(tip, BoxLayout.Y_AXIS));
        tip.setBorder(new javax.swing.border.EmptyBorder(10, 11, 10, 11));
        tip.setAlignmentX(LEFT_ALIGNMENT);
        tip.setMaximumSize(new Dimension(Integer.MAX_VALUE, 112));

        JPanel head = new JPanel();
        head.setOpaque(false);
        head.setLayout(new BoxLayout(head, BoxLayout.X_AXIS));
        head.setAlignmentX(LEFT_ALIGNMENT);
        head.add(Ui.icon("shield", 14, new Color(0x4E56C8)));
        head.add(Box.createHorizontalStrut(5));
        head.add(Ui.label("连接小贴士", Theme.bold(11f), new Color(0x4E56C8)));
        head.setMaximumSize(new Dimension(Integer.MAX_VALUE, 16));
        tip.add(head);
        tip.add(Box.createVerticalStrut(4));

        JLabel text = new JLabel("<html><body style='color:#6F7892'>同一局域网会自动优先走 LAN，连接更快、更稳。</body></html>");
        text.setFont(Theme.ui(9.3f));
        text.setAlignmentX(LEFT_ALIGNMENT);
        text.setPreferredSize(new Dimension(170, 28));
        text.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        tip.add(text);
        tip.add(Box.createVerticalStrut(6));

        JPanel route = new JPanel();
        route.setOpaque(false);
        route.setLayout(new BoxLayout(route, BoxLayout.X_AXIS));
        route.setAlignmentX(LEFT_ALIGNMENT);
        route.add(routeChip("LAN"));
        route.add(Box.createHorizontalStrut(4));
        route.add(Ui.icon("chevronRight", 10, new Color(0x9CA6BD)));
        route.add(Box.createHorizontalStrut(4));
        route.add(routeChip("直连"));
        route.add(Box.createHorizontalStrut(4));
        route.add(Ui.icon("chevronRight", 10, new Color(0x9CA6BD)));
        route.add(Box.createHorizontalStrut(4));
        route.add(routeChip("中继"));
        route.setMaximumSize(new Dimension(Integer.MAX_VALUE, 22));
        tip.add(route);
        return tip;
    }

    private static JPanel routeChip(String text) {
        Ui.RoundedPanel p = new Ui.RoundedPanel(new BorderLayout(), new Color(255, 255, 255, 215), 7);
        p.setBorderColor(new Color(255, 255, 255));
        p.setBorder(new javax.swing.border.EmptyBorder(3, 8, 3, 8));
        p.add(Ui.label(text, Theme.bold(9f), new Color(0x5D66D9)), BorderLayout.CENTER);
        return p;
    }

    private JPanel buildAccount() {
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setAlignmentX(LEFT_ALIGNMENT);

        p.add(Ui.hline(Theme.LINE));
        p.add(Box.createVerticalStrut(8));

        JPanel row = new JPanel();
        row.setOpaque(false);
        row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setBorder(new javax.swing.border.EmptyBorder(0, 4, 0, 0));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        row.add(avatar);
        row.add(Box.createHorizontalStrut(9));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        userName.setAlignmentX(LEFT_ALIGNMENT);
        userStatus.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(userName);
        texts.add(Box.createVerticalStrut(1));
        texts.add(userStatus);
        row.add(texts);
        row.add(Box.createHorizontalGlue());
        p.add(row);
        p.add(Box.createVerticalStrut(6));

        Ui.FlatButton logout = new Ui.FlatButton("退出登录", Ui.BtnStyle.GHOST, IconFactory.icon("logout", 14, Theme.MUTED), false).font(10.5f).padding(9, 6).radius(10);
        logout.setName("btnLogoutSide");
        logout.setHorizontalAlignment(SwingConstants.LEFT);
        logout.setAlignmentX(LEFT_ALIGNMENT);
        logout.setMaximumSize(new Dimension(Integer.MAX_VALUE, 32));
        logout.addActionListener(e -> app.logoutFromUi());
        p.add(logout);
        return p;
    }

    void showPage(String name) {
        if (!"connect".equals(name) && !"devices".equals(name) && !"mappings".equals(name) && !"settings".equals(name)) name = "connect";
        current = name;
        pagesLayout.show(pages, name);
        navConnect.setActive("connect".equals(name));
        navDevices.setActive("devices".equals(name));
        navMappings.setActive("mappings".equals(name));
        navSettings.setActive("settings".equals(name));
        if ("connect".equals(name)) connectPage.onShown();
        else if ("devices".equals(name)) devicesPage.onShown();
        else if ("mappings".equals(name)) mappingsPage.onShown();
        else settingsPage.onShown();
        revalidate();
        repaint();
    }

    String currentPage() { return current; }

    void setSignalOnline(boolean online) {
        signalOnline = online;
        overviewOnline.setText(online ? "● 在线" : "● 离线");
        overviewOnline.setForeground(online ? Theme.GREEN_DARK : new Color(0x9AA3B6));
        userStatus.setText(online ? "在线" : "离线");
        connectPage.onSignalStatus(online);
    }

    void refreshAccount() {
        boolean logged = app.isLoggedIn();
        String name = logged ? app.cfg.username : "本地模式";
        userName.setText(name);
        avatar.setText(name);
        userStatus.setText(signalOnline ? "在线" : "离线");
        if (settingsPage != null) settingsPage.refreshAccount();
    }

    void refreshLocalState() {
        overviewId.setText(app.cfg.id);
        boolean allowed = app.host == null || app.host.isEnabled();
        String meta = "<html>允许被控 <b><font color='" + (allowed ? "#5860E7" : "#8A93A6") + "'>"
            + (allowed ? "已开启" : "已关闭") + "</font></b>";
        // Independent file-only connection (device-list 「文件」) coexists with the control state.
        String filePeer = app.host == null ? null : app.host.currentFilePeer();
        if (filePeer != null && !filePeer.isEmpty()) {
            meta += " · <b><font color='#139D66'>正在与 " + filePeer + " 传输文件</font></b>";
        }
        overviewMeta.setText(meta + "</html>");
    }

    @Override protected void paintComponent(Graphics g) {
        Graphics2D g2 = Theme.g2(g);
        g2.setPaint(Theme.grad(0, 0, getWidth(), getHeight(), new Color(0xF5F6FB), new Color(0xEEF2FF)));
        g2.fillRect(0, 0, getWidth(), getHeight());
        g2.dispose();
    }

    /** Sidebar navigation item with the light-purple active pill and coral dot. */
    private static final class NavItem extends JButton {
        private final String label;
        private final String iconName;
        private boolean active, hover;

        NavItem(String label, String iconName, Runnable action) {
            super(label);
            this.label = label;
            this.iconName = iconName;
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setFocusable(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setAlignmentX(JComponent.LEFT_ALIGNMENT);
            setPreferredSize(new Dimension(196, 42));
            setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
            addActionListener(e -> action.run());
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
        }

        void setActive(boolean a) { active = a; repaint(); }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            if (active) {
                // Design tokens: solid primary-soft pill, no decorative coral dot (P0).
                Theme.fillRound(g2, 0, 0, w, h, 12, Theme.PRIMARY_SOFT);
                Theme.strokeRound(g2, 0.5, 0.5, w - 1, h - 1, 12, Theme.PRIMARY_SOFT2);
            } else if (hover) {
                Theme.fillRound(g2, 0, 0, w, h, 12, new Color(0xF5F6FC));
            }
            Color ic = active ? Theme.PURPLE : Theme.FAINT;
            IconFactory.icon(iconName, 18, ic).paintIcon(this, g2, 12, (h - 18) / 2);
            g2.setFont(Theme.bold(12.5f));
            g2.setColor(active ? Theme.PURPLE : new Color(0x6F788D));
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(label, 40, (h - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }
    }
}
