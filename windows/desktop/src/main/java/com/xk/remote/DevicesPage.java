package com.xk.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;

/** Devices page: lists the devices bound to the signed-in account and binds/unbinds this PC. */
final class DevicesPage extends JPanel {
    private final UiApp app;
    final Ui.StatePill countPill = new Ui.StatePill("未登录", new Color(0xF1F3F9), new Color(0x7C869C), null, 10f);
    final JLabel msgLabel = Ui.label("", Theme.ui(10.5f), Theme.MUTED);
    final JPanel listPanel = new JPanel();
    final Ui.FlatButton bindBtn = Ui.soft("绑定本机", "link");
    final Ui.FlatButton refreshBtn = Ui.soft("刷新", "refresh");
    private int loadSeq = 0;
    private boolean loading = false;

    DevicesPage(UiApp app) {
        this.app = app;
        setOpaque(false);
        setLayout(new BorderLayout());

        JPanel headWrap = new JPanel(new BorderLayout());
        headWrap.setOpaque(false);
        headWrap.setBorder(new javax.swing.border.EmptyBorder(18, 24, 0, 24));
        headWrap.add(buildHead(), BorderLayout.CENTER);
        add(headWrap, BorderLayout.NORTH);

        JPanel content = new JPanel();
        content.setOpaque(false);
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
        content.setBorder(new javax.swing.border.EmptyBorder(12, 24, 16, 24));

        msgLabel.setName("devicesMsg");
        msgLabel.setAlignmentX(LEFT_ALIGNMENT);
        msgLabel.setPreferredSize(new Dimension(100, 18));
        msgLabel.setMaximumSize(new Dimension(Integer.MAX_VALUE, 18));
        content.add(msgLabel);
        content.add(Box.createVerticalStrut(6));

        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(16, 18, 14, 18);
        card.setAlignmentX(LEFT_ALIGNMENT);
        card.setMaximumSize(new Dimension(Integer.MAX_VALUE, Integer.MAX_VALUE));

        JPanel cardHead = new JPanel(new BorderLayout());
        cardHead.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.X_AXIS));
        left.add(new Ui.IconBadge("devices", 32, 18, new Color(0xEFEBFF), Theme.PURPLE, false));
        left.add(Box.createHorizontalStrut(8));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label("我的设备", Theme.bold(12.5f), Theme.INK);
        JLabel s = Ui.label("绑定到当前账号的设备：可直接发起远程控制或「文件」互传", Theme.ui(9.8f), Theme.MUTED);
        t.setAlignmentX(LEFT_ALIGNMENT); s.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(t); texts.add(Box.createVerticalStrut(1)); texts.add(s);
        left.add(texts);
        cardHead.add(left, BorderLayout.CENTER);
        JPanel actions = new JPanel();
        actions.setOpaque(false);
        actions.setLayout(new BoxLayout(actions, BoxLayout.X_AXIS));
        bindBtn.setName("btnBindLocal");
        refreshBtn.setName("btnRefreshDevices");
        bindBtn.addActionListener(e -> bindLocal());
        refreshBtn.addActionListener(e -> load());
        actions.add(bindBtn);
        actions.add(Box.createHorizontalStrut(8));
        actions.add(refreshBtn);
        cardHead.add(actions, BorderLayout.EAST);
        card.add(cardHead, BorderLayout.NORTH);

        listPanel.setOpaque(false);
        listPanel.setLayout(new BoxLayout(listPanel, BoxLayout.Y_AXIS));
        JPanel listWrap = new JPanel(new BorderLayout());
        listWrap.setOpaque(false);
        listWrap.setBorder(new javax.swing.border.EmptyBorder(12, 0, 0, 0));
        listWrap.add(listPanel, BorderLayout.CENTER);
        card.add(listWrap, BorderLayout.CENTER);

        content.add(card);
        JScrollPane sp = new JScrollPane(content, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.setOpaque(false);
        sp.getViewport().setOpaque(false);
        sp.getVerticalScrollBar().setPreferredSize(new Dimension(0, 0));
        sp.getVerticalScrollBar().setUnitIncrement(18);
        add(sp, BorderLayout.CENTER);
    }

    private JPanel buildHead() {
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.Y_AXIS));
        JLabel kicker = Ui.label("工作台 · 设备", Theme.bold(10.5f), new Color(0xA3ABBD));
        kicker.setAlignmentX(LEFT_ALIGNMENT);
        left.add(kicker);
        left.add(Box.createVerticalStrut(3));
        JPanel titleRow = new JPanel();
        titleRow.setOpaque(false);
        titleRow.setLayout(new BoxLayout(titleRow, BoxLayout.X_AXIS));
        titleRow.setAlignmentX(LEFT_ALIGNMENT);
        titleRow.add(Ui.label("设备", Theme.bold(25f), Theme.INK));
        titleRow.add(Box.createHorizontalStrut(10));
        titleRow.add(Ui.label("管理已绑定到当前账号的设备", Theme.ui(11.5f), Theme.MUTED));
        titleRow.add(Box.createHorizontalGlue());
        left.add(titleRow);
        head.add(left, BorderLayout.CENTER);
        countPill.setName("deviceCountPill");
        head.add(countPill, BorderLayout.EAST);
        return head;
    }

    void onShown() {
        load();
    }

    private void setMsg(String text, Color color) {
        msgLabel.setForeground(color);
        msgLabel.setText(text == null ? "" : text);
        msgLabel.setToolTipText(text);
    }

    private void load() {
        final int seq = ++loadSeq;
        loading = false;
        listPanel.removeAll();
        if (!app.isLoggedIn()) {
            countPill.set("未登录", new Color(0xF1F3F9), new Color(0x7C869C), null);
            bindBtn.setEnabled(false);
            refreshBtn.setEnabled(false);
            addEmpty("登录后可同步设备列表到账号", "去登录", e -> app.showLogin());
            setMsg("当前为本地模式，登录后可同步设备列表", Theme.MUTED);
            return;
        }
        bindBtn.setEnabled(true);
        refreshBtn.setEnabled(false);
        setMsg("正在加载设备列表…", Theme.MUTED);
        addEmpty("正在加载…", null, null);
        ApiClient.listDevices(app.cfg.apiBase, app.cfg.token, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                SwingUtilities.invokeLater(() -> {
                    if (seq != loadSeq) return;
                    refreshBtn.setEnabled(true);
                    JsonArray arr = body.has("devices") && body.get("devices").isJsonArray() ? body.getAsJsonArray("devices") : new JsonArray();
                    render(arr);
                    setMsg("", Theme.MUTED);
                });
            }
            @Override public void fail(String message) {
                SwingUtilities.invokeLater(() -> {
                    if (seq != loadSeq) return;
                    refreshBtn.setEnabled(true);
                    addEmpty("加载失败：" + message, "重试", e -> load());
                    setMsg("加载失败：" + message, Theme.RED);
                });
            }
        });
    }

    private void addEmpty(String text, String actionText, java.awt.event.ActionListener action) {
        listPanel.removeAll();
        JPanel wrap = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 22));
        wrap.setOpaque(false);
        wrap.setAlignmentX(LEFT_ALIGNMENT);
        JLabel l = Ui.label(text, Theme.ui(11f), new Color(0x9AA3B6));
        wrap.add(l);
        if (actionText != null) {
            Ui.FlatButton b = Ui.soft(actionText, null);
            b.addActionListener(action);
            wrap.add(b);
        }
        wrap.setMaximumSize(new Dimension(Integer.MAX_VALUE, 80));
        listPanel.add(wrap);
        listPanel.revalidate();
        listPanel.repaint();
    }

    private void render(JsonArray arr) {
        listPanel.removeAll();
        int n = arr.size();
        countPill.set("已绑定 " + n + " 台", n > 0 ? new Color(0xEFECFF) : new Color(0xF1F3F9),
            n > 0 ? new Color(0x5D5CE6) : new Color(0x7C869C), null);
        if (n == 0) {
            addEmpty("还没有绑定设备，点击「绑定本机」把当前电脑加入账号。", null, null);
            return;
        }
        boolean localCfgBound = false;
        for (JsonElement el : arr) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject d = el.getAsJsonObject();
            String id = str(d, "id", "");
            String name = str(d, "name", "设备 " + id);
            boolean online = d.has("online") && d.get("online").isJsonPrimitive() && d.get("online").getAsBoolean();
            String lastSeen = str(d, "lastSeen", "");
            int rdpPort = -1;
            try { if (d.has("rdpPort") && !d.get("rdpPort").isJsonNull()) rdpPort = d.get("rdpPort").getAsInt(); } catch (Exception ignore) { }
            if (app.cfg.id.equals(id)) localCfgBound = true;
            listPanel.add(deviceRow(id, name, online, lastSeen, rdpPort));
            listPanel.add(Box.createVerticalStrut(8));
        }
        final boolean bound = localCfgBound;
        bindBtn.setText(bound ? "重新绑定本机" : "绑定本机");
        listPanel.revalidate();
        listPanel.repaint();
    }

    private JPanel deviceRow(String id, String name, boolean online, String lastSeen, int rdpPort) {
        // Design: device card with 在线状态, 设备 ID / 最近在线, and actions 连接 (primary) / 文件 / ⋯ (更多 → 解绑).
        Ui.RoundedPanel row = new Ui.RoundedPanel(new BorderLayout(10, 0), Color.WHITE, 14);
        row.setBorderColor(Theme.LINE);
        row.setBorder(new javax.swing.border.EmptyBorder(10, 12, 10, 10));
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setPreferredSize(new Dimension(100, 66));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 66));
        row.add(new Ui.IconBadge("monitor", 34, 20, Theme.PRIMARY_SOFT, Theme.PURPLE, false), BorderLayout.WEST);
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel n = Ui.label(name, Theme.bold(12f), Theme.INK);
        JLabel m = Ui.label("设备 ID " + id
            + (lastSeen == null || lastSeen.isEmpty() ? "" : " · 最近在线 " + lastSeen), Theme.ui(9.5f), Theme.MUTED);
        n.setAlignmentX(LEFT_ALIGNMENT); m.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(n); texts.add(Box.createVerticalStrut(2)); texts.add(m);
        row.add(texts, BorderLayout.CENTER);

        JPanel side = new JPanel();
        side.setOpaque(false);
        side.setLayout(new BoxLayout(side, BoxLayout.X_AXIS));
        side.add(online ? Ui.Pill.online("在线") : Ui.Pill.gray("离线"));
        side.add(Box.createHorizontalStrut(8));
        // 连接：现有的远程控制流程（进入连接页并填入设备 ID，配对码仍需输入）。
        Ui.FlatButton connect = new Ui.FlatButton("连接", Ui.BtnStyle.PRIMARY, null, false).font(10f).padding(14, 6).radius(10).noFocus();
        connect.setName("connect-" + id);
        connect.setToolTipText(online ? "连接这台设备进行远程控制（需要配对码）" : "设备离线，暂时无法连接");
        connect.setEnabled(online);
        connect.addActionListener(e -> app.openDeviceConnect(id, name));
        side.add(connect);
        side.add(Box.createHorizontalStrut(6));
        // 文件：独立的仅文件连接（DataChannel + 文件协议，无远程画面）。
        Ui.FlatButton files = new Ui.FlatButton("文件", Ui.BtnStyle.SOFT, IconFactory.icon("folder", 13, Theme.PURPLE), false)
            .font(10f).padding(10, 6).radius(10).noFocus();
        files.setName("files-" + id);
        files.setToolTipText(online ? "只连接文件互传：直接浏览/下载/上传/预览该设备的文件（无远程画面）" : "设备离线，暂时无法传输文件");
        files.setEnabled(online);
        files.addActionListener(e -> app.openDeviceFiles(id, name));
        side.add(files);
        side.add(Box.createHorizontalStrut(4));
        // 更多：解绑放进菜单并二次确认（P0）。
        Ui.FlatButton more = new Ui.FlatButton("⋯", Ui.BtnStyle.SOFT, null, false).font(11f).padding(9, 6).radius(10).noFocus();
        more.setName("more-" + id);
        more.setToolTipText("更多操作");
        more.addActionListener(e -> showDeviceMenu(more, id, name));
        side.add(more);
        row.add(side, BorderLayout.EAST);
        return row;
    }

    private void showDeviceMenu(java.awt.Component invoker, String id, String name) {
        javax.swing.JPopupMenu popup = new javax.swing.JPopupMenu();
        javax.swing.JMenuItem copy = new javax.swing.JMenuItem("复制设备 ID");
        copy.addActionListener(e -> {
            try {
                java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new java.awt.datatransfer.StringSelection(id), null);
                setMsg("已复制设备 ID " + id, Theme.GREEN_DARK);
            } catch (Exception ignore) { }
        });
        javax.swing.JMenuItem ub = new javax.swing.JMenuItem("解绑设备…");
        ub.setName("unbind-" + id);
        ub.addActionListener(e -> confirmUnbind(id, name));
        popup.add(copy);
        popup.addSeparator();
        popup.add(ub);
        popup.show(invoker, Math.max(0, invoker.getWidth() - popup.getPreferredSize().width), invoker.getHeight());
    }

    /** Unbind is destructive: ask for confirmation with a clear consequence (design token unbindConfirm). */
    private void confirmUnbind(String id, String name) {
        int r = javax.swing.JOptionPane.showConfirmDialog(this,
            "解绑「" + name + "」？解绑后需要在本机重新绑定才能出现在设备列表里。",
            "解绑设备", javax.swing.JOptionPane.OK_CANCEL_OPTION, javax.swing.JOptionPane.WARNING_MESSAGE);
        if (r != javax.swing.JOptionPane.OK_OPTION) return;
        unbind(id);
    }

    /** ui-smoke seam: renders a device list without calling the API (button/入口 tests). */
    void renderForTest(JsonArray arr) { render(arr); }

    private static String str(JsonObject o, String key, String def) {
        return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }

    private void bindLocal() {
        if (!app.isLoggedIn()) { setMsg("请先登录账号", Theme.RED); return; }
        if (loading) return;
        loading = true;
        bindBtn.setEnabled(false);
        setMsg("正在绑定本机…", Theme.MUTED);
        ApiClient.bindDevice(app.cfg.apiBase, app.cfg.token, app.cfg.id, app.cfg.secret, app.cfg.name, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                SwingUtilities.invokeLater(() -> {
                    loading = false; bindBtn.setEnabled(true);
                    setMsg("本机已绑定到当前账号", Theme.GREEN_DARK);
                    app.log("本机已绑定到账号 " + app.cfg.username);
                    load();
                });
            }
            @Override public void fail(String message) {
                SwingUtilities.invokeLater(() -> {
                    loading = false; bindBtn.setEnabled(true);
                    setMsg("绑定失败：" + message, Theme.RED);
                });
            }
        });
    }

    private void unbind(String id) {
        if (!app.isLoggedIn()) return;
        setMsg("正在解绑设备…", Theme.MUTED);
        ApiClient.unbindDevice(app.cfg.apiBase, app.cfg.token, id, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                SwingUtilities.invokeLater(() -> { setMsg("已解绑设备 " + id, Theme.GREEN_DARK); load(); });
            }
            @Override public void fail(String message) {
                SwingUtilities.invokeLater(() -> setMsg("解绑失败：" + message, Theme.RED));
            }
        });
    }
}
