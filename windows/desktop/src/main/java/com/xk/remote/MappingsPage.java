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
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import javax.swing.Icon;

/**
 * 端口映射 page: lists/sets up reverse-tunnel HTTP/WS mappings for the signed-in account and shows the
 * per-device RDP tunnel ports. Backend: /api/v1/mappings (GET/POST/PATCH/DELETE), /api/v1/account/tunnel.
 */
final class MappingsPage extends JPanel {
    private final UiApp app;
    final Ui.StatePill countPill = new Ui.StatePill("未登录", new Color(0xF1F3F9), new Color(0x7C869C), null, 10f);
    final JLabel msgLabel = Ui.label("", Theme.ui(10.5f), Theme.MUTED);
    final JPanel listPanel = new JPanel();
    final JPanel tunnelPanel = new JPanel();

    final Ui.InputBox aliasBox = Ui.InputBox.text("link", "别名，如 nas", 36);
    final Ui.InputBox portBox = Ui.InputBox.text("server", "本机端口，如 8080", 36);
    final Ui.InputBox noteBox = Ui.InputBox.text("edit", "备注（可选）", 36);
    final Ui.DropdownButton protoBtn = new Ui.DropdownButton(new String[] { "HTTP", "WebSocket (WS)" }, 0, i -> { });

    final Ui.FlatButton refreshBtn = smallSoft("刷新", "refresh", "btnRefreshMappings");
    final Ui.FlatButton addToggleBtn = smallPrimary("新增映射", "plus", "btnAddMapping");
    final Ui.FlatButton whiteAdminBtn = smallSoft("打开白名单后台", "globe", "btnOpenWhiteAdmin");
    final Ui.FlatButton projectAdminBtn = smallSoft("项目总后台", "shield", "btnOpenProjectAdmin");
    final Ui.FlatButton createBtn = smallPrimary("创建映射", "plus", "mappingCreate");
    final Ui.FlatButton cancelBtn = smallSoft("取消", null, "mappingCancel");
    final JLabel tunnelStatusLabel = Ui.label("", Theme.ui(10.3f), Theme.MUTED);
    final JPanel servicesPanel = new JPanel();
    final JPanel knownPanel = new JPanel();
    final JLabel servicesStatus = Ui.label("点击「扫描本机程序端口」查看本机正在监听的 TCP 端口", Theme.ui(10.2f), Theme.MUTED);
    final Ui.FlatButton scanServicesBtn = smallSoft("扫描本机程序端口", "refresh", "btnScanServices");
    final Ui.FlatButton chooseExeBtn = smallSoft("选择 exe 文件启动…", "folder", "btnChooseExe");
    private volatile boolean scanning = false;
    private List<com.google.gson.JsonObject> serviceMaps = new ArrayList<>();
    private final javax.swing.Timer tunnelUiTimer = new javax.swing.Timer(1000, e -> refreshTunnelStatusUi());

    JPanel addForm;
    private int loadSeq = 0;
    private boolean busy = false;

    MappingsPage(UiApp app) {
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

        msgLabel.setName("mappingsMsg");
        msgLabel.setAlignmentX(LEFT_ALIGNMENT);
        msgLabel.setPreferredSize(new Dimension(100, 20));
        msgLabel.setMaximumSize(new Dimension(Integer.MAX_VALUE, 20));
        content.add(msgLabel);
        content.add(Box.createVerticalStrut(6));

        content.add(buildMappingsCard());
        content.add(Box.createVerticalStrut(12));
        content.add(buildTunnelCard());
        content.add(Box.createVerticalStrut(12));
        content.add(buildServicesCard());

        JScrollPane sp = new JScrollPane(content, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.setOpaque(false);
        sp.getViewport().setOpaque(false);
        sp.getVerticalScrollBar().setPreferredSize(new Dimension(0, 0));
        sp.getVerticalScrollBar().setUnitIncrement(18);
        add(sp, BorderLayout.CENTER);

        aliasBox.setName("mappingAliasInput");
        portBox.setName("mappingPortInput");
        noteBox.setName("mappingNoteInput");
        protoBtn.setName("mappingProtoBtn");
        tunnelStatusLabel.setName("tunnelStatus");
        tunnelUiTimer.setRepeats(true);
        tunnelUiTimer.start();
        refreshTunnelStatusUi();
        refreshBtn.addActionListener(e -> { load(); app.tunnelRefreshNow(); });
        addToggleBtn.addActionListener(e -> toggleAddForm());
        whiteAdminBtn.addActionListener(e -> app.openWhiteAdmin());
        projectAdminBtn.addActionListener(e -> app.openProjectAdmin());
        createBtn.addActionListener(e -> submitNewMapping());
        cancelBtn.addActionListener(e -> { hideAddForm(); setMsg("", Theme.MUTED); });
    }

    // ---- local programs & listening ports (client-side only) ----
    private JPanel buildServicesCard() {
        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(16, 18, 14, 18);
        card.setAlignmentX(LEFT_ALIGNMENT);
        card.setMaximumSize(new Dimension(Integer.MAX_VALUE, Integer.MAX_VALUE));
        JPanel north = new JPanel(); north.setOpaque(false); north.setLayout(new BoxLayout(north, BoxLayout.Y_AXIS));
        JPanel bar = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 6));
        bar.setOpaque(false); bar.setAlignmentX(LEFT_ALIGNMENT); bar.setMaximumSize(new Dimension(Integer.MAX_VALUE, 80));
        bar.add(Ui.label("本机程序与端口", Theme.bold(12.5f), Theme.INK));
        bar.add(scanServicesBtn); bar.add(chooseExeBtn);
        scanServicesBtn.addActionListener(e -> scanServices());
        chooseExeBtn.addActionListener(e -> chooseExe());
        servicesStatus.setName("servicesStatus"); servicesStatus.setAlignmentX(LEFT_ALIGNMENT);
        north.add(bar); north.add(Box.createVerticalStrut(4)); north.add(servicesStatus);
        card.add(north, BorderLayout.NORTH);
        servicesPanel.setOpaque(false); servicesPanel.setLayout(new BoxLayout(servicesPanel, BoxLayout.Y_AXIS));
        knownPanel.setOpaque(false); knownPanel.setLayout(new BoxLayout(knownPanel, BoxLayout.Y_AXIS));
        JPanel wrap = new JPanel(new BorderLayout(0, 6)); wrap.setOpaque(false);
        wrap.setBorder(new javax.swing.border.EmptyBorder(8, 0, 0, 0));
        wrap.add(servicesPanel, BorderLayout.CENTER); wrap.add(knownPanel, BorderLayout.SOUTH);
        card.add(wrap, BorderLayout.CENTER);
        return card;
    }

    void scanServices() {
        if (scanning) return;
        if (app.cfg.token == null || app.cfg.token.isEmpty()) { servicesStatus.setText("登录后才能扫描并添加映射"); return; }
        scanning = true; servicesStatus.setText("正在扫描本机监听端口…");
        final String base = app.cfg.apiBase, token = app.cfg.token;
        Thread th = new Thread(() -> {
            final List<LocalServiceScanner.Service> list = LocalServiceScanner.scan();
            ApiClient.accountTunnel(base, token, new ApiClient.Cb() {
                @Override public void ok(com.google.gson.JsonObject body) {
                    List<com.google.gson.JsonObject> maps = new ArrayList<>();
                    if (body.has("mappings") && body.get("mappings").isJsonArray())
                        for (com.google.gson.JsonElement el : body.getAsJsonArray("mappings")) if (el.isJsonObject()) maps.add(el.getAsJsonObject());
                    javax.swing.SwingUtilities.invokeLater(() -> { scanning = false; serviceMaps = maps; renderServices(list); });
                }
                @Override public void fail(String message) {
                    javax.swing.SwingUtilities.invokeLater(() -> { scanning = false; servicesStatus.setText("读取映射失败：" + message); renderServices(list); });
                }
            });
        }, "portal-scan"); th.setDaemon(true); th.start();
    }

    private com.google.gson.JsonObject mappedForPort(int port) {
        for (com.google.gson.JsonObject m : serviceMaps) try {
            if (m.has("targetPort") && m.get("targetPort").getAsInt() == port) return m;
        } catch (Exception ignore) { }
        return null;
    }

    private void renderServices(List<LocalServiceScanner.Service> list) {
        servicesPanel.removeAll(); knownPanel.removeAll();
        java.util.Set<String> existing = new java.util.HashSet<>();
        for (com.google.gson.JsonObject m : serviceMaps) try { existing.add(m.get("alias").getAsString()); } catch (Exception ignore) { }
        int shown = 0;
        for (LocalServiceScanner.Service sv : list) {
            if (sv.system || sv.pid == ProcessHandle.current().pid()) continue;
            if (shown++ >= 40) break;
            if (!sv.exe.isEmpty()) rememberService(sv);
            JPanel row = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 4));
            row.setOpaque(false); row.setAlignmentX(LEFT_ALIGNMENT); row.setName("serviceRow-" + sv.port);
            row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 60));
            row.add(Ui.label(sv.port + " · " + sv.name + " · PID " + sv.pid, Theme.bold(10.5f), Theme.INK));
            if (!sv.exe.isEmpty()) { JLabel ex = Ui.label(sv.exe, Theme.ui(9.5f), Theme.MUTED); ex.setToolTipText(sv.exe); row.add(ex); }
            com.google.gson.JsonObject mm = mappedForPort(sv.port);
            if (mm != null) {
                String alias = mm.has("alias") ? mm.get("alias").getAsString() : "";
                boolean en = !mm.has("enabled") || mm.get("enabled").getAsBoolean();
                String id = mm.has("id") ? mm.get("id").getAsString() : "";
                row.add(Ui.label("已映射: " + alias + (en ? "（启用）" : "（停用）"), Theme.bold(9.8f), en ? Theme.GREEN_DARK : Theme.MUTED));
                Ui.FlatButton tg = smallSoft(en ? "停用映射" : "启用映射", en ? "disconnect" : "play", "serviceToggle-" + sv.port);
                tg.addActionListener(e -> ApiClient.setMappingEnabled(app.cfg.apiBase, app.cfg.token, id, !en, new ApiClient.Cb() {
                    @Override public void ok(com.google.gson.JsonObject body) {
                        app.tunnelRefreshNow(); javax.swing.SwingUtilities.invokeLater(() -> { load(); scanServices(); });
                    }
                    @Override public void fail(String message) { app.log("切换映射失败: " + message); }
                }));
                row.add(tg);
            } else {
                Ui.FlatButton add = smallPrimary("添加映射", "plus", "serviceAdd-" + sv.port);
                add.addActionListener(e -> {
                    String alias = LocalServiceScanner.aliasFor(sv.name, sv.port, existing);
                    ApiClient.createMapping(app.cfg.apiBase, app.cfg.token, alias, sv.port, "http", "自动检测: " + sv.name, new ApiClient.Cb() {
                        @Override public void ok(com.google.gson.JsonObject body) {
                            app.log("本机服务映射: 已创建 " + alias + " -> " + sv.port);
                            app.tunnelRefreshNow(); javax.swing.SwingUtilities.invokeLater(() -> { load(); scanServices(); });
                        }
                        @Override public void fail(String message) { app.log("添加映射失败: " + message); }
                    });
                });
                row.add(add);
            }
            Ui.FlatButton close = smallSoft("关闭程序", "disconnect", "serviceClose-" + sv.port);
            close.addActionListener(e -> closeService(sv));
            row.add(close);
            servicesPanel.add(row); servicesPanel.add(Box.createVerticalStrut(4));
        }
        if (shown == 0) servicesPanel.add(Ui.label("没有发现可操作的本机监听端口", Theme.ui(10f), Theme.MUTED));
        servicesStatus.setText("本机监听端口 " + shown + " 个（已过滤系统/自身进程）；已记录 " + app.cfg.knownServices.size() + " 个曾见程序");
        renderKnown();
        servicesPanel.revalidate(); servicesPanel.repaint(); knownPanel.revalidate(); knownPanel.repaint();
    }

    private void rememberService(LocalServiceScanner.Service sv) {
        for (Config.KnownService k : app.cfg.knownServices) if (k.exePath.equalsIgnoreCase(sv.exe)) { k.name = sv.name; k.lastPort = sv.port; return; }
        Config.KnownService k = new Config.KnownService();
        k.exePath = sv.exe; k.name = sv.name; k.lastPort = sv.port;
        java.io.File f = new java.io.File(sv.exe);
        k.workDir = f.getParent() == null ? "" : f.getParent();
        app.cfg.knownServices.add(k); app.saveConfig();
    }

    private void renderKnown() {
        if (app.cfg.knownServices.isEmpty()) return;
        knownPanel.add(Ui.label("已知程序", Theme.bold(10.5f), Theme.INK2));
        int idx = 0;
        for (Config.KnownService k : app.cfg.knownServices) {
            final Config.KnownService kk = k; final int i = idx++;
            JPanel row = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 4));
            row.setOpaque(false); row.setAlignmentX(LEFT_ALIGNMENT); row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 50));
            row.add(Ui.label(k.name + " · 曾用端口 " + k.lastPort + " · " + k.exePath, Theme.ui(9.5f), Theme.MUTED));
            Ui.FlatButton st = smallSoft("启动程序", "play", "knownStart-" + i);
            st.setEnabled(new java.io.File(k.exePath).isFile());
            st.addActionListener(e -> startService(kk));
            row.add(st); knownPanel.add(row);
        }
    }

    private void startService(Config.KnownService k) {
        try {
            ProcessBuilder pb = new ProcessBuilder(k.exePath);
            if (k.workDir != null && !k.workDir.isEmpty() && new java.io.File(k.workDir).isDirectory()) pb.directory(new java.io.File(k.workDir));
            pb.start();
            app.log("本机服务: 已启动 " + k.name + " (" + k.exePath + ")");
            javax.swing.Timer t = new javax.swing.Timer(1200, e -> { scanServices(); ((javax.swing.Timer) e.getSource()).stop(); });
            t.setRepeats(false); t.start();
        } catch (Exception ex) { app.log("启动程序失败: " + ex.getMessage()); }
    }

    private void chooseExe() {
        javax.swing.JFileChooser fc = new javax.swing.JFileChooser();
        fc.setDialogTitle("选择要启动的程序");
        if (fc.showOpenDialog(this) != javax.swing.JFileChooser.APPROVE_OPTION) return;
        java.io.File f = fc.getSelectedFile();
        if (f == null || !f.isFile()) return;
        Config.KnownService k = new Config.KnownService();
        k.exePath = f.getAbsolutePath(); k.name = f.getName(); k.workDir = f.getParent() == null ? "" : f.getParent();
        boolean exists = false;
        for (Config.KnownService x : app.cfg.knownServices) if (x.exePath.equalsIgnoreCase(k.exePath)) exists = true;
        if (!exists) { app.cfg.knownServices.add(k); app.saveConfig(); }
        startService(k); renderKnown();
    }

    private void closeService(LocalServiceScanner.Service sv) {
        if (sv.system || sv.pid == ProcessHandle.current().pid()) return;
        int r = javax.swing.JOptionPane.showConfirmDialog(this, "确定关闭 " + sv.name + " (PID " + sv.pid + ")？未保存的数据可能丢失。", "关闭程序", javax.swing.JOptionPane.YES_NO_OPTION);
        if (r != javax.swing.JOptionPane.YES_OPTION) return;
        java.util.Optional<ProcessHandle> ph = ProcessHandle.of(sv.pid);
        if (!ph.isPresent()) { scanServices(); return; }
        ph.get().destroy();
        new Thread(() -> {
            try { ph.get().onExit().get(2, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception e) { try { ph.get().destroyForcibly(); } catch (Exception ignore) { } }
            javax.swing.SwingUtilities.invokeLater(this::scanServices);
        }, "portal-close").start();
    }

    private JPanel buildHead() {
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.Y_AXIS));
        JLabel kicker = Ui.label("工作台 · 端口映射", Theme.bold(10.5f), new Color(0xA3ABBD));
        kicker.setAlignmentX(LEFT_ALIGNMENT);
        left.add(kicker);
        left.add(Box.createVerticalStrut(3));
        JPanel titleRow = new JPanel();
        titleRow.setOpaque(false);
        titleRow.setLayout(new BoxLayout(titleRow, BoxLayout.X_AXIS));
        titleRow.setAlignmentX(LEFT_ALIGNMENT);
        titleRow.add(Ui.label("端口映射", Theme.bold(25f), Theme.INK));
        titleRow.add(Box.createHorizontalStrut(10));
        titleRow.add(Ui.label("把本机 HTTP/WS 服务通过反向隧道暴露为访问地址", Theme.ui(11.5f), Theme.MUTED));
        titleRow.add(Box.createHorizontalGlue());
        left.add(titleRow);
        head.add(left, BorderLayout.CENTER);
        countPill.setName("mappingCountPill");
        head.add(countPill, BorderLayout.EAST);
        return head;
    }

    private JPanel buildMappingsCard() {
        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(16, 18, 14, 18);
        card.setAlignmentX(LEFT_ALIGNMENT);
        card.setMaximumSize(new Dimension(Integer.MAX_VALUE, Integer.MAX_VALUE));

        JPanel top = new JPanel();
        top.setOpaque(false);
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));

        JPanel cardHead = new JPanel();
        cardHead.setOpaque(false);
        cardHead.setLayout(new BoxLayout(cardHead, BoxLayout.Y_AXIS));
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.X_AXIS));
        left.add(new Ui.IconBadge("link", 32, 18, new Color(0xEFEBFF), Theme.PURPLE, false));
        left.add(Box.createHorizontalStrut(8));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label("我的端口映射", Theme.bold(12.5f), Theme.INK);
        JLabel s = Ui.label("访问地址与 SSH 隧道命令可直接复制；别名、端口由后端分配", Theme.ui(9.8f), Theme.MUTED);
        t.setAlignmentX(LEFT_ALIGNMENT); s.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(t); texts.add(Box.createVerticalStrut(1)); texts.add(s);
        left.add(texts);
        left.setAlignmentX(LEFT_ALIGNMENT);
        left.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
        cardHead.add(left);
        cardHead.add(Box.createVerticalStrut(6));

        // Responsive action bar: wraps to a second row instead of being clipped at narrow widths.
        JPanel actions = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 6));
        actions.setOpaque(false);
        actions.setAlignmentX(LEFT_ALIGNMENT);
        actions.setMaximumSize(new Dimension(Integer.MAX_VALUE, 80));
        actions.add(whiteAdminBtn);
        actions.add(projectAdminBtn);
        actions.add(refreshBtn);
        actions.add(addToggleBtn);
        cardHead.add(actions);
        top.add(cardHead);

        addForm = buildAddForm();
        top.add(addForm);
        card.add(top, BorderLayout.NORTH);

        listPanel.setOpaque(false);
        listPanel.setLayout(new BoxLayout(listPanel, BoxLayout.Y_AXIS));
        JPanel listWrap = new JPanel(new BorderLayout());
        listWrap.setOpaque(false);
        listWrap.setBorder(new javax.swing.border.EmptyBorder(12, 0, 0, 0));
        listWrap.add(listPanel, BorderLayout.CENTER);
        card.add(listWrap, BorderLayout.CENTER);
        return card;
    }

    private JPanel buildAddForm() {
        Ui.RoundedPanel form = new Ui.RoundedPanel(new BorderLayout(0, 8), new Color(0xF7F8FD), 12);
        form.setBorderColor(new Color(0xE6E9F3));
        form.setBorder(new javax.swing.border.EmptyBorder(10, 12, 10, 12));
        form.setAlignmentX(LEFT_ALIGNMENT);
        form.setMaximumSize(new Dimension(Integer.MAX_VALUE, 98));
        form.setPreferredSize(new Dimension(100, 92));
        form.setName("mappingAddForm");

        JPanel row1 = new JPanel();
        row1.setOpaque(false);
        row1.setLayout(new BoxLayout(row1, BoxLayout.X_AXIS));
        setBox(aliasBox, 190, 36);
        setBox(portBox, 150, 36);
        setBox(noteBox, 250, 36);
        protoBtn.setPreferredSize(new Dimension(150, 36));
        protoBtn.setMinimumSize(new Dimension(150, 36));
        protoBtn.setMaximumSize(new Dimension(150, 36));
        protoBtn.setAlignmentY(JComponent_CENTER);
        aliasBox.setAlignmentY(JComponent_CENTER);
        portBox.setAlignmentY(JComponent_CENTER);
        noteBox.setAlignmentY(JComponent_CENTER);
        row1.add(aliasBox);
        row1.add(Box.createHorizontalStrut(8));
        row1.add(portBox);
        row1.add(Box.createHorizontalStrut(8));
        row1.add(protoBtn);
        row1.add(Box.createHorizontalStrut(8));
        row1.add(noteBox);
        row1.add(Box.createHorizontalGlue());

        JPanel row2 = new JPanel(new BorderLayout());
        row2.setOpaque(false);
        JLabel hint = Ui.label("仅映射本机 127.0.0.1；别名 2-32 位小写字母/数字/_/-；创建后按下方 SSH 命令建立隧道", Theme.ui(9.8f), Theme.MUTED);
        row2.add(hint, BorderLayout.CENTER);
        JPanel buttons = new JPanel();
        buttons.setOpaque(false);
        buttons.setLayout(new BoxLayout(buttons, BoxLayout.X_AXIS));
        buttons.add(createBtn);
        buttons.add(Box.createHorizontalStrut(6));
        buttons.add(cancelBtn);
        row2.add(buttons, BorderLayout.EAST);

        form.add(row1, BorderLayout.NORTH);
        form.add(row2, BorderLayout.SOUTH);
        form.setVisible(false);
        return form;
    }

    private static final float JComponent_CENTER = javax.swing.JComponent.CENTER_ALIGNMENT;

    private static void setBox(Ui.InputBox box, int w, int h) {
        box.setPreferredSize(new Dimension(w, h));
        box.setMinimumSize(new Dimension(80, h));
        box.setMaximumSize(new Dimension(w, h));
    }

    private JPanel buildTunnelCard() {
        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(16, 18, 14, 18);
        card.setAlignmentX(LEFT_ALIGNMENT);
        card.setMaximumSize(new Dimension(Integer.MAX_VALUE, Integer.MAX_VALUE));
        JPanel head = new JPanel();
        head.setOpaque(false);
        head.setLayout(new BoxLayout(head, BoxLayout.X_AXIS));
        head.add(new Ui.IconBadge("server", 32, 18, new Color(0xEAF7F2), new Color(0x1F9D74), false));
        head.add(Box.createHorizontalStrut(8));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label("我的隧道端口", Theme.bold(12.5f), Theme.INK);
        JLabel s = Ui.label("设备 RDP 端口与映射端口由服务端统一分配，ssh -R 命令可直接复制", Theme.ui(9.8f), Theme.MUTED);
        t.setAlignmentX(LEFT_ALIGNMENT); s.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(t); texts.add(Box.createVerticalStrut(1)); texts.add(s);
        head.add(texts);
        head.add(Box.createHorizontalGlue());

        JPanel north = new JPanel();
        north.setOpaque(false);
        north.setLayout(new BoxLayout(north, BoxLayout.Y_AXIS));
        head.setAlignmentX(LEFT_ALIGNMENT);
        north.add(head);
        north.add(Box.createVerticalStrut(8));
        tunnelStatusLabel.setAlignmentX(LEFT_ALIGNMENT);
        tunnelStatusLabel.setBorder(new javax.swing.border.EmptyBorder(0, 0, 0, 0));
        north.add(tunnelStatusLabel);
        card.add(north, BorderLayout.NORTH);

        tunnelPanel.setOpaque(false);
        tunnelPanel.setLayout(new BoxLayout(tunnelPanel, BoxLayout.Y_AXIS));
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setOpaque(false);
        wrap.setBorder(new javax.swing.border.EmptyBorder(12, 0, 0, 0));
        wrap.add(tunnelPanel, BorderLayout.CENTER);
        card.add(wrap, BorderLayout.CENTER);
        return card;
    }

    // ------------------------------------------------------------------ lifecycle

    void onShown() {
        load();
        refreshTunnelStatusUi();
        scanServices();
    }

    /** Updates the local reverse-SSH tunnel status line (running / error / forwarded ports). */
    void refreshTunnelStatusUi() {
        String s = app.tunnelStatusSummary();
        String html = "<html><body style='width:800px'>本机隧道：" + escapeHtml(s) + "</body></html>";
        if (!html.equals(tunnelStatusLabel.getText())) {
            tunnelStatusLabel.setText(html);
            tunnelStatusLabel.setToolTipText("本机隧道：" + s);
        }
        tunnelStatusLabel.setForeground(s.startsWith("运行中") ? Theme.GREEN_DARK
            : ((s.startsWith("错误") || s.contains("失败")) ? Theme.RED : Theme.MUTED));
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private void toggleAddForm() {
        if (addForm == null) return;
        if (!app.isLoggedIn()) {
            setMsg("请先登录后管理端口映射", Theme.RED);
            return;
        }
        addForm.setVisible(!addForm.isVisible());
        if (addForm.isVisible()) {
            aliasBox.focusField();
            setMsg("填写别名与本机端口后点击「创建映射」", Theme.MUTED);
        }
        revalidate();
        repaint();
    }

    private void hideAddForm() {
        if (addForm != null) addForm.setVisible(false);
        aliasBox.setValue(""); portBox.setValue(""); noteBox.setValue("");
        protoBtn.setIndex(0, false);
        revalidate();
        repaint();
    }

    private void setMsg(String text, Color color) {
        msgLabel.setForeground(color);
        msgLabel.setText(text == null ? "" : text);
        msgLabel.setToolTipText(text);
    }

    private void load() {
        final int seq = ++loadSeq;
        final boolean logged = app.isLoggedIn();
        projectAdminBtn.setVisible(logged && app.isAdminRole());
        projectAdminBtn.setEnabled(logged && app.isAdminRole());
        whiteAdminBtn.setEnabled(logged);
        refreshBtn.setEnabled(logged);
        addToggleBtn.setEnabled(logged);
        if (!logged) {
            countPill.set("未登录", new Color(0xF1F3F9), new Color(0x7C869C), null);
            hideAddForm();
            listPanel.removeAll();
            addEmpty("登录后可管理端口映射并查看隧道地址", "去登录", e -> app.showLogin());
            tunnelPanel.removeAll();
            addTunnelLine(Ui.label("登录后显示账号的设备 RDP 端口与 SSH 隧道命令。", Theme.ui(10.5f), Theme.MUTED));
            tunnelPanel.revalidate(); tunnelPanel.repaint();
            setMsg("请先登录账号后管理端口映射", Theme.MUTED);
            return;
        }
        refreshBtn.setEnabled(false);
        setMsg("正在加载端口映射…", Theme.MUTED);
        listPanel.removeAll();
        addEmpty("正在加载…", null, null);
        loadTunnel(seq);
        ApiClient.listMappings(app.cfg.apiBase, app.cfg.token, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                SwingUtilities.invokeLater(() -> {
                    if (seq != loadSeq) return;
                    refreshBtn.setEnabled(true);
                    JsonArray arr = body.has("items") && body.get("items").isJsonArray()
                        ? body.getAsJsonArray("items") : new JsonArray();
                    renderMappings(arr);
                    setMsg("", Theme.MUTED);
                });
            }
            @Override public void fail(String message) {
                SwingUtilities.invokeLater(() -> {
                    if (seq != loadSeq) return;
                    refreshBtn.setEnabled(true);
                    listPanel.removeAll();
                    addEmpty("加载失败：" + message, "重试", e -> load());
                    countPill.set("加载失败", new Color(0xFFEFEF), Theme.RED, null);
                    setMsg("加载失败：" + message, Theme.RED);
                });
            }
        });
    }

    private void loadTunnel(final int seq) {
        if (!app.isLoggedIn()) return;
        ApiClient.accountTunnel(app.cfg.apiBase, app.cfg.token, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                SwingUtilities.invokeLater(() -> { if (seq != loadSeq) return; renderTunnel(body); });
            }
            @Override public void fail(String message) {
                SwingUtilities.invokeLater(() -> {
                    if (seq != loadSeq) return;
                    tunnelPanel.removeAll();
                    JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
                    row.setOpaque(false);
                    row.add(Ui.label("隧道端口加载失败：" + message, Theme.ui(10.5f), Theme.RED));
                    Ui.FlatButton retry = smallSoft("重试", "refresh", "btnRetryTunnel");
                    retry.addActionListener(e -> loadTunnel(loadSeq));
                    row.add(retry);
                    row.setAlignmentX(LEFT_ALIGNMENT);
                    row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
                    tunnelPanel.add(row);
                    tunnelPanel.revalidate(); tunnelPanel.repaint();
                });
            }
        });
    }

    // ------------------------------------------------------------------ rendering

    private void renderMappings(JsonArray arr) {
        listPanel.removeAll();
        int n = arr.size();
        countPill.set("共 " + n + " 条", n > 0 ? new Color(0xEFECFF) : new Color(0xF1F3F9),
            n > 0 ? new Color(0x5D5CE6) : new Color(0x7C869C), null);
        if (n == 0) {
            addEmpty("还没有端口映射，点击「新增映射」把本机服务暴露出去。", null, null);
            return;
        }
        for (JsonElement el : arr) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject m = el.getAsJsonObject();
            listPanel.add(mappingRow(m));
            listPanel.add(Box.createVerticalStrut(8));
        }
        listPanel.revalidate();
        listPanel.repaint();
    }

    private JPanel mappingRow(JsonObject m) {
        final String id = str(m, "id", "");
        final String alias = str(m, "alias", "");
        final int tunnelPort = intVal(m, "tunnelPort", -1);
        final int targetPort = intVal(m, "targetPort", -1);
        final String protocol = str(m, "protocol", "http");
        final boolean enabled = bool(m, "enabled", true);
        final String note = str(m, "note", "");
        final String url = accessUrl(alias);
        final String ssh = mappingSsh(tunnelPort, targetPort);

        Ui.RoundedPanel row = new Ui.RoundedPanel(new BorderLayout(), new Color(0xFBFCFE), 12);
        row.setBorderColor(Theme.LINE);
        row.setBorder(new javax.swing.border.EmptyBorder(9, 12, 9, 12));
        row.setLayout(new BoxLayout(row, BoxLayout.Y_AXIS));
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setName("mappingRow-" + id);
        // No fixed height: the action bar wraps to a second row on narrow windows, so the row grows vertically.

        JPanel top = new JPanel(new BorderLayout(8, 0));
        top.setOpaque(false);
        JPanel info = new JPanel();
        info.setOpaque(false);
        info.setLayout(new BoxLayout(info, BoxLayout.X_AXIS));
        JLabel aliasLabel = Ui.label(alias, Theme.bold(12.5f), Theme.INK);
        aliasLabel.setName("mappingAlias-" + id);
        info.add(aliasLabel);
        info.add(Box.createHorizontalStrut(8));
        Ui.Pill statusPill = enabled ? Ui.Pill.online("已启用") : Ui.Pill.gray("已停用");
        statusPill.setName("mappingStatus-" + id);
        info.add(statusPill);
        info.add(Box.createHorizontalStrut(6));
        Ui.Pill protoPill = Ui.Pill.purple("ws".equalsIgnoreCase(protocol) ? "WS" : "HTTP");
        protoPill.setName("mappingProto-" + id);
        info.add(protoPill);
        info.add(Box.createHorizontalStrut(10));
        JLabel tpLabel = Ui.label("隧道端口 " + (tunnelPort > 0 ? String.valueOf(tunnelPort) : "未分配"), Theme.bold(10.2f), new Color(0x4F58E5));
        tpLabel.setName("mappingTunnel-" + id);
        info.add(tpLabel);
        info.add(Box.createHorizontalStrut(8));
        info.add(Ui.label("→ 127.0.0.1:" + (targetPort > 0 ? targetPort : "?"), Theme.ui(10f), Theme.MUTED));
        if (note != null && !note.isEmpty()) {
            info.add(Box.createHorizontalStrut(8));
            String nt = note.length() > 12 ? note.substring(0, 12) + "…" : note;
            JLabel nl = Ui.label("备注：" + nt, Theme.ui(9.8f), Theme.MUTED);
            nl.setToolTipText(note);
            info.add(nl);
        }
        top.add(info, BorderLayout.CENTER);

        top.setAlignmentX(LEFT_ALIGNMENT);
        JPanel actions = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 4));
        actions.setOpaque(false);
        actions.setAlignmentX(LEFT_ALIGNMENT);
        actions.setMaximumSize(new Dimension(Integer.MAX_VALUE, 80));
        Ui.FlatButton toggle = smallSoft(enabled ? "停用" : "启用", enabled ? "disconnect" : "play", "mappingToggle-" + id);
        toggle.setToolTipText(enabled ? "停用后访问地址暂时不可用" : "重新启用映射");
        toggle.addActionListener(e -> toggleMapping(id, alias, !enabled));
        Ui.FlatButton copyUrl = smallWhite("复制", "copy", "mappingCopyUrl-" + id);
        copyUrl.setToolTipText(url);
        copyUrl.addActionListener(e -> copyText(url, "访问地址"));
        Ui.FlatButton copySsh = smallWhite("复制 SSH", "copy", "mappingCopySsh-" + id);
        copySsh.setToolTipText(ssh);
        copySsh.addActionListener(e -> copyText(ssh, "SSH 命令"));
        Ui.FlatButton del = new Ui.FlatButton("删除", Ui.BtnStyle.DANGER, null, false).font(10.3f).padding(9, 5).radius(9);
        del.setName("mappingDelete-" + id);
        del.addActionListener(e -> deleteMapping(id, alias));
        actions.add(toggle);
        actions.add(copyUrl);
        actions.add(copySsh);
        actions.add(del);
        JPanel lines = new JPanel();
        lines.setOpaque(false);
        lines.setLayout(new BoxLayout(lines, BoxLayout.Y_AXIS));
        lines.setAlignmentX(LEFT_ALIGNMENT);
        lines.add(urlLine("访问地址", url, "mappingUrl-" + id, false));
        lines.add(Box.createVerticalStrut(2));
        lines.add(urlLine("SSH 隧道", ssh, "mappingSsh-" + id, true));
        row.add(top);
        row.add(Box.createVerticalStrut(4));
        row.add(actions);
        row.add(Box.createVerticalStrut(4));
        row.add(lines);
        return row;
    }

    private JPanel urlLine(String key, String value, String name, boolean mono) {
        JPanel line = new JPanel();
        line.setOpaque(false);
        line.setLayout(new BoxLayout(line, BoxLayout.X_AXIS));
        JLabel k = Ui.label(key, Theme.ui(9.6f), new Color(0x9AA3B6));
        k.setPreferredSize(new Dimension(64, 18));
        k.setMaximumSize(new Dimension(64, 18));
        line.add(k);
        JLabel v = Ui.label(value, mono ? Theme.mono(9.4f) : Theme.ui(10.2f), new Color(0x3D6BDB));
        v.setName(name);
        v.setToolTipText(value);
        line.add(v);
        line.add(Box.createHorizontalGlue());
        return line;
    }

    private void addEmpty(String text, String actionText, java.awt.event.ActionListener action) {
        JPanel wrap = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 22));
        wrap.setOpaque(false);
        wrap.setAlignmentX(LEFT_ALIGNMENT);
        JLabel l = Ui.label(text, Theme.ui(11f), new Color(0x9AA3B6));
        wrap.add(l);
        if (actionText != null) {
            Ui.FlatButton b = smallSoft(actionText, null, "mappingsEmptyAction");
            b.addActionListener(action);
            wrap.add(b);
        }
        wrap.setMaximumSize(new Dimension(Integer.MAX_VALUE, 80));
        listPanel.add(wrap);
        listPanel.revalidate();
        listPanel.repaint();
    }

    private void renderTunnel(JsonObject body) {
        tunnelPanel.removeAll();
        JsonObject ranges = body.has("ranges") && body.get("ranges").isJsonObject() ? body.getAsJsonObject("ranges") : null;
        if (ranges != null) {
            JsonObject rd = ranges.has("deviceRdpPort") && ranges.get("deviceRdpPort").isJsonObject() ? ranges.getAsJsonObject("deviceRdpPort") : null;
            JsonObject rm = ranges.has("mappingTunnelPort") && ranges.get("mappingTunnelPort").isJsonObject() ? ranges.getAsJsonObject("mappingTunnelPort") : null;
            String text = "端口段：设备 RDP " + rangeText(rd) + " · 端口映射 " + rangeText(rm)
                + "（由服务端分配，不需要手动配置防火墙）";
            JLabel range = Ui.label(text, Theme.ui(9.8f), Theme.MUTED);
            range.setAlignmentX(LEFT_ALIGNMENT);
            addTunnelLine(range);
        }
        JLabel hint = Ui.label("SSH 命令中的 <vps-user> 请替换为你的 VPS 登录用户名后执行；隧道建立后即可访问上方映射地址（设备命令用于远程桌面）。",
            Theme.ui(9.8f), new Color(0x9AA3B6));
        hint.setAlignmentX(LEFT_ALIGNMENT);
        addTunnelLine(hint);

        JsonArray devices = body.has("devices") && body.get("devices").isJsonArray() ? body.getAsJsonArray("devices") : new JsonArray();
        if (devices.size() == 0) {
            JLabel none = Ui.label("还没有绑定设备；绑定本机后后端会分配 rdpPort。", Theme.ui(10.5f), new Color(0x9AA3B6));
            none.setAlignmentX(LEFT_ALIGNMENT);
            addTunnelLine(none);
        } else {
            for (JsonElement el : devices) {
                if (el == null || !el.isJsonObject()) continue;
                tunnelPanel.add(tunnelDeviceRow(el.getAsJsonObject()));
                tunnelPanel.add(Box.createVerticalStrut(6));
            }
        }
        tunnelPanel.revalidate();
        tunnelPanel.repaint();
    }

    private static String rangeText(JsonObject range) {
        if (range == null) return "未提供";
        int min = intVal(range, "min", -1), max = intVal(range, "max", -1);
        if (min <= 0 || max <= 0) return "未提供";
        return min + "–" + max;
    }

    private void addTunnelLine(JLabel label) {
        label.setAlignmentX(LEFT_ALIGNMENT);
        label.setBorder(new javax.swing.border.EmptyBorder(0, 0, 4, 0));
        tunnelPanel.add(label);
        tunnelPanel.add(Box.createVerticalStrut(4));
    }

    private JPanel tunnelDeviceRow(JsonObject d) {
        String id = str(d, "id", "");
        String name = str(d, "name", "设备 " + id);
        int rdpPort = intVal(d, "rdpPort", -1);
        boolean online = bool(d, "online", false);
        String ssh = deviceSsh(rdpPort);
        Ui.RoundedPanel row = new Ui.RoundedPanel(new BorderLayout(8, 0), new Color(0xFBFCFE), 11);
        row.setBorderColor(Theme.LINE);
        row.setBorder(new javax.swing.border.EmptyBorder(7, 10, 7, 10));
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setName("tunnelRow-" + id);
        row.setPreferredSize(new Dimension(100, 58));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 62));

        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.Y_AXIS));
        JPanel line1 = new JPanel();
        line1.setOpaque(false);
        line1.setLayout(new BoxLayout(line1, BoxLayout.X_AXIS));
        line1.add(Ui.label(name, Theme.bold(11f), Theme.INK));
        line1.add(Box.createHorizontalStrut(8));
        line1.add(Ui.label("ID " + id, Theme.ui(9.4f), Theme.MUTED));
        line1.add(Box.createHorizontalStrut(8));
        line1.add(online ? Ui.Pill.online("在线") : Ui.Pill.gray("离线"));
        line1.add(Box.createHorizontalStrut(10));
        JLabel portLabel = Ui.label("RDP 端口 " + (rdpPort > 0 ? String.valueOf(rdpPort) : "未分配"), Theme.bold(10f), new Color(0x4F58E5));
        portLabel.setName("tunnelRdpPort-" + id);
        line1.add(portLabel);
        left.add(line1);
        left.add(Box.createVerticalStrut(2));
        JLabel sshLabel = Ui.label(ssh, Theme.mono(9.3f), new Color(0x3D6BDB));
        sshLabel.setName("tunnelSsh-" + id);
        sshLabel.setToolTipText(ssh);
        left.add(sshLabel);
        row.add(left, BorderLayout.CENTER);

        Ui.FlatButton copy = smallWhite("复制", "copy", "tunnelCopy-" + id);
        copy.setToolTipText(ssh);
        copy.addActionListener(e -> copyText(ssh, "SSH 命令"));
        row.add(copy, BorderLayout.EAST);
        return row;
    }

    // ------------------------------------------------------------------ actions

    private void submitNewMapping() {
        if (busy) return;
        if (!app.isLoggedIn()) { setMsg("请先登录账号后管理端口映射", Theme.RED); return; }
        String alias = aliasBox.value().trim();
        if (!alias.matches("[a-z0-9_-]{2,32}")) {
            setMsg("别名格式不正确（2-32 位小写字母、数字、- 或 _）", Theme.RED);
            aliasBox.focusField();
            return;
        }
        int port;
        try { port = Integer.parseInt(portBox.value().trim()); }
        catch (Exception e) { setMsg("本机端口需为 1-65535", Theme.RED); portBox.focusField(); return; }
        if (port < 1 || port > 65535) { setMsg("本机端口需为 1-65535", Theme.RED); portBox.focusField(); return; }
        String note = noteBox.value().trim();
        if (note.length() > 200) { setMsg("备注最多 200 字", Theme.RED); noteBox.focusField(); return; }
        final String protocol = protoBtn.index() == 1 ? "ws" : "http";
        busy = true;
        createBtn.setEnabled(false);
        createBtn.setText("创建中…");
        setMsg("正在创建映射…", Theme.MUTED);
        ApiClient.createMapping(app.cfg.apiBase, app.cfg.token, alias, port, protocol, note, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                SwingUtilities.invokeLater(() -> {
                    busy = false;
                    createBtn.setEnabled(true);
                    createBtn.setText("创建映射");
                    hideAddForm();
                    setMsg("已创建映射 " + alias, Theme.GREEN_DARK);
                    app.log("端口映射: 已创建 " + alias + " -> 127.0.0.1:" + port + " (" + protocol + ")");
                    app.tunnelRefreshNow();
                    load();
                });
            }
            @Override public void fail(String message) {
                SwingUtilities.invokeLater(() -> {
                    busy = false;
                    createBtn.setEnabled(true);
                    createBtn.setText("创建映射");
                    setMsg("创建失败：" + message, Theme.RED);
                });
            }
        });
    }

    private void toggleMapping(String id, String alias, boolean enabled) {
        if (busy || !app.isLoggedIn()) return;
        busy = true;
        setMsg((enabled ? "正在启用映射 " : "正在停用映射 ") + alias + "…", Theme.MUTED);
        ApiClient.setMappingEnabled(app.cfg.apiBase, app.cfg.token, id, enabled, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                SwingUtilities.invokeLater(() -> {
                    busy = false;
                    setMsg("已" + (enabled ? "启用" : "停用") + "映射 " + alias, Theme.GREEN_DARK);
                    app.log("端口映射: " + (enabled ? "启用 " : "停用 ") + alias);
                    app.tunnelRefreshNow();
                    load();
                });
            }
            @Override public void fail(String message) {
                SwingUtilities.invokeLater(() -> { busy = false; setMsg("操作失败：" + message, Theme.RED); });
            }
        });
    }

    private void deleteMapping(String id, String alias) {
        if (busy || !app.isLoggedIn()) return;
        busy = true;
        setMsg("正在删除映射 " + alias + "…", Theme.MUTED);
        ApiClient.deleteMapping(app.cfg.apiBase, app.cfg.token, id, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                SwingUtilities.invokeLater(() -> {
                    busy = false;
                    setMsg("已删除映射 " + alias, Theme.GREEN_DARK);
                    app.log("端口映射: 已删除 " + alias);
                    app.tunnelRefreshNow();
                    load();
                });
            }
            @Override public void fail(String message) {
                SwingUtilities.invokeLater(() -> { busy = false; setMsg("删除失败：" + message, Theme.RED); });
            }
        });
    }

    private void copyText(String text, String what) {
        try {
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new java.awt.datatransfer.StringSelection(text == null ? "" : text), null);
            setMsg("已复制" + what + "：" + (text == null ? "" : text), Theme.GREEN_DARK);
        } catch (Throwable t) {
            setMsg("复制失败：" + t.getMessage(), Theme.RED);
        }
    }

    // ------------------------------------------------------------------ url / command builders

    /** apiBase host[:port] used in the ssh -R commands. */
    String tunnelHost() {
        try {
            URI u = URI.create(app.cfg.apiBase);
            String h = u.getHost();
            if (h == null || h.isEmpty()) return app.cfg.apiBase.replaceFirst("^https?://", "").replaceAll("/.*$", "");
            int p = u.getPort();
            return p > 0 ? h + ":" + p : h;
        } catch (Exception e) {
            return app.cfg.apiBase == null ? "" : app.cfg.apiBase;
        }
    }

    String accessUrl(String alias) {
        return app.cfg.apiBase + "/" + app.cfg.username + "/" + alias + "/";
    }

    /** ssh -R command hint; host replaced with the current apiBase host, <vps-user> is a placeholder to replace. */
    String mappingSsh(int tunnelPort, int targetPort) {
        String tp = tunnelPort > 0 ? String.valueOf(tunnelPort) : "<tunnelPort>";
        String target = targetPort > 0 ? String.valueOf(targetPort) : "<targetPort>";
        return "ssh -R " + tp + ":127.0.0.1:" + target + " <vps-user>@" + tunnelHost();
    }

    String deviceSsh(int rdpPort) {
        String rp = rdpPort > 0 ? String.valueOf(rdpPort) : "<rdpPort>";
        return "ssh -R " + rp + ":127.0.0.1:3389 <vps-user>@" + tunnelHost();
    }

    // ------------------------------------------------------------------ helpers

    private static Ui.FlatButton smallSoft(String text, String icon, String name) {
        Icon ic = icon == null ? null : IconFactory.icon(icon, 13, new Color(0x5A63D9));
        Ui.FlatButton b = new Ui.FlatButton(text, Ui.BtnStyle.SOFT, ic, false).font(10.3f).padding(9, 6).radius(9).focusRing();
        b.setName(name);
        return b;
    }

    private static Ui.FlatButton smallPrimary(String text, String icon, String name) {
        Icon ic = icon == null ? null : IconFactory.icon(icon, 13, Color.WHITE);
        Ui.FlatButton b = new Ui.FlatButton(text, Ui.BtnStyle.PRIMARY, ic, false).font(10.3f).padding(10, 6).radius(9).focusRing();
        b.setName(name);
        return b;
    }

    private static Ui.FlatButton smallWhite(String text, String icon, String name) {
        Icon ic = icon == null ? null : IconFactory.icon(icon, 12, new Color(0x6F788D));
        Ui.FlatButton b = new Ui.FlatButton(text, Ui.BtnStyle.WHITE, ic, false).font(9.8f).padding(7, 5).radius(8);
        b.setName(name);
        return b;
    }

    private static String str(JsonObject o, String key, String def) {
        return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }

    private static int intVal(JsonObject o, String key, int def) {
        try {
            return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsInt() : def;
        } catch (Exception e) { return def; }
    }

    private static boolean bool(JsonObject o, String key, boolean def) {
        try {
            return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsBoolean() : def;
        } catch (Exception e) { return def; }
    }
}
