package com.xk.remote;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.ScrollPaneConstants;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.io.File;

/** Settings page: account/server card + general card (auto-start, default quality, tray, log path). */
final class SettingsPage extends JPanel {
    private final UiApp app;
    final Ui.StatePill accountPill = new Ui.StatePill("已登录", new Color(0xE9F9F1), Theme.GREEN_DARK, null, 10f);
    final Ui.Avatar avatar = new Ui.Avatar("妍", 38, Theme.PURPLE, Theme.BLUE);
    final JLabel accountValue = Ui.label("", Theme.bold(12.5f), Theme.INK);
    final JLabel msgLabel = Ui.label("", Theme.ui(10.5f), Theme.MUTED);
    final Ui.Switch autoSwitch = new Ui.Switch();
    final Ui.Switch traySwitch = new Ui.Switch();
    final Ui.DropdownButton qualityBtn;
    final JLabel logPathLabel = Ui.label("", Theme.mono(9.5f), new Color(0x7C869C));
    final Ui.FlatButton adminBtn = Ui.soft("打开白名单后台", "globe");
    final Ui.FlatButton projectAdminBtn = Ui.soft("项目总后台", "shield");
    final Ui.FlatButton agreementBtn = Ui.soft("用户协议", "folder");
    final Ui.FlatButton updateBtn = Ui.soft("检查更新", "refresh");
    // ---- shared folder for file transfer (host side) ----
    final JLabel fileSharePath = Ui.label("整台电脑（所有磁盘，不限制）", Theme.mono(9.5f), new Color(0x7C869C));
    final Ui.FlatButton fileShareChoose = Ui.soft("限制到文件夹…", "folder");
    final Ui.FlatButton fileShareClose = Ui.soft("恢复整机访问", "refresh");
    final JLabel elevationStatus = Ui.label("", Theme.ui(10.5f), Theme.MUTED);
    final Ui.FlatButton elevateBtn = Ui.soft("以管理员身份重启", "shield");
    final Ui.Switch autoElevateSwitch = new Ui.Switch();
    final Ui.Switch gameModeSwitch = new Ui.Switch();

    SettingsPage(UiApp app) {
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

        msgLabel.setName("settingsMsg");
        msgLabel.setAlignmentX(LEFT_ALIGNMENT);
        msgLabel.setMaximumSize(new Dimension(Integer.MAX_VALUE, 18));
        msgLabel.setPreferredSize(new Dimension(100, 18));
        content.add(msgLabel);
        content.add(Box.createVerticalStrut(6));

        JPanel accountCard = buildAccountCard();
        accountCard.setAlignmentX(LEFT_ALIGNMENT);
        questionSetMaxHeight(accountCard, Integer.MAX_VALUE);
        content.add(accountCard);
        content.add(Box.createVerticalStrut(16));

        JPanel elevationCard = buildElevationCard();
        elevationCard.setAlignmentX(LEFT_ALIGNMENT);
        questionSetMaxHeight(elevationCard, Integer.MAX_VALUE);
        content.add(elevationCard);
        content.add(Box.createVerticalStrut(16));

        final String[] qualityNames = { "720P 30 帧", "1080P 30 帧", "1080P 60 帧", "1080P 120 帧", "1440P 60 帧", "1440P 120 帧", "4K 120 帧" };
        qualityBtn = new Ui.DropdownButton(qualityNames, app.cfg.defaultQuality, idx -> {
            app.cfg.defaultQuality = idx;
            app.saveConfig();
            setMsg("默认画质已保存为 " + qualityNames[idx], Theme.GREEN_DARK);
            app.log("默认画质: " + qualityNames[idx]);
        });
        qualityBtn.setName("defaultQuality");

        JPanel generalCard = buildGeneralCard();
        generalCard.setAlignmentX(LEFT_ALIGNMENT);
        questionSetMaxHeight(generalCard, Integer.MAX_VALUE);
        content.add(generalCard);

        JScrollPane sp = new JScrollPane(content, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.setOpaque(false);
        sp.getViewport().setOpaque(false);
        sp.getVerticalScrollBar().setPreferredSize(new Dimension(0, 0));
        sp.getVerticalScrollBar().setUnitIncrement(20);
        add(sp, BorderLayout.CENTER);

        // ----- wiring -----
        autoSwitch.setName("autoStartSwitch");
        boolean registered = AutoStart.isRegistered();
        if (app.cfg.autoStart != registered) { app.cfg.autoStart = registered; app.saveConfig(); }
        autoSwitch.setSelected(registered);
        autoSwitch.addActionListener(e -> {
            boolean on = autoSwitch.isSelected();
            boolean ok = AutoStart.setEnabled(on, app.cfg, Config.dir());
            if (!ok) {
                autoSwitch.setSelected(!on);
                setMsg(AutoStart.lastError(), Theme.RED);
            } else {
                app.cfg.autoStart = on;
                app.saveConfig();
                setMsg(on ? "已开启开机自启" : "已关闭开机自启", Theme.GREEN_DARK);
                app.log("开机自启: " + (on ? "已开启" : "已关闭"));
            }
        });

        gameModeSwitch.setName("gameModeForceSwitch");
        gameModeSwitch.setSelected(app.cfg.gameModeForce);
        gameModeSwitch.addActionListener(e -> {
            boolean on = gameModeSwitch.isSelected();
            app.cfg.gameModeForce = on;
            app.saveConfig();
            setMsg(on ? "已开启游戏模式：码率不低于 10Mbit/s（静止也保持 10M）" : "已关闭游戏模式强制开关", Theme.GREEN_DARK);
            app.log("游戏模式（强制 ≥10M）: " + (on ? "开启" : "关闭"));
        });

        boolean trayOk = app.traySupported();
        traySwitch.setName("traySwitch");
        traySwitch.setEnabled(trayOk);
        traySwitch.setSelected(trayOk && app.cfg.minimizeTray);
        traySwitch.addActionListener(e -> {
            boolean on = traySwitch.isSelected();
            boolean ok = app.setTrayEnabled(on);
            if (!ok) {
                traySwitch.setSelected(!on);
                setMsg("系统托盘暂不可用", Theme.RED);
            } else {
                app.cfg.minimizeTray = on;
                app.saveConfig();
                setMsg(on ? "已开启：关闭窗口时驻留系统托盘，启动后最小化到托盘" : "已关闭最小化到托盘", Theme.GREEN_DARK);
                app.log("最小化到托盘: " + (on ? "已开启" : "已关闭"));
            }
        });

        elevateBtn.setName("btnRelaunchElevated");
        elevateBtn.addActionListener(e -> {
            if (Elevation.isElevated()) return;
            boolean ok = Elevation.relaunchElevated();
            if (ok) {
                app.log("正在以管理员身份重启（UAC 已确认）");
                app.closeApp();
            } else {
                setMsg("以管理员身份重启未完成（可能取消了 UAC 或启动失败）", Theme.RED);
            }
        });
        autoElevateSwitch.setName("autoElevateSwitch");
        autoElevateSwitch.setSelected(app.cfg.autoElevate);
        autoElevateSwitch.addActionListener(e -> {
            app.cfg.autoElevate = autoElevateSwitch.isSelected();
            app.saveConfig();
            setMsg(app.cfg.autoElevate ? "已开启启动时自动请求管理员权限（每次启动弹 UAC）" : "已关闭启动时自动请求管理员权限",
                Theme.GREEN_DARK);
            app.log("启动时自动请求管理员权限: " + (app.cfg.autoElevate ? "开启" : "关闭"));
        });

        // ---- file access settings: whole machine by default (no host setup needed); optional folder restriction
        fileSharePath.setName("fileSharePath");
        fileSharePath.setPreferredSize(new Dimension(230, 28));
        fileShareChoose.setName("fileShareChoose");
        fileShareClose.setName("fileShareClose");
        fileShareChoose.setToolTipText("可选：把控制端可访问的范围限制到某个文件夹（默认整台电脑）");
        fileShareClose.setToolTipText("清除限制，恢复整台电脑（所有磁盘）访问");
        fileShareChoose.addActionListener(e -> {
            if (fileShareOverrideActive()) return;
            javax.swing.JFileChooser chooser = new javax.swing.JFileChooser();
            chooser.setDialogTitle("限制文件共享到此文件夹");
            chooser.setFileSelectionMode(javax.swing.JFileChooser.DIRECTORIES_ONLY);
            File cur = new File(app.cfg.effectiveFileShareRoot());
            if (cur.isDirectory()) chooser.setCurrentDirectory(cur);
            else chooser.setCurrentDirectory(new File(System.getProperty("user.home", ".")));
            if (chooser.showOpenDialog(this) != javax.swing.JFileChooser.APPROVE_OPTION) return;
            File sel = chooser.getSelectedFile();
            if (sel == null || !sel.isDirectory()) { setMsg("请选择文件夹", Theme.RED); return; }
            app.cfg.fileShareRoot = sel.getAbsolutePath();
            app.saveConfig();
            refreshFileShareUi();
            setMsg("已限制文件共享到：" + sel.getAbsolutePath(), Theme.GREEN_DARK);
            app.log("文件共享已限制到文件夹: " + sel.getAbsolutePath());
        });
        fileShareClose.addActionListener(e -> {
            if (fileShareOverrideActive()) return;
            app.cfg.fileShareRoot = "";
            app.saveConfig();
            refreshFileShareUi();
            setMsg("已恢复整机访问（所有磁盘）", Theme.GREEN_DARK);
            app.log("文件共享已恢复整机访问（所有磁盘）");
        });
        refreshFileShareUi();

        refreshAccount();
        logPathLabel.setText(new File(Config.dir(), "app.log").getAbsolutePath());
        logPathLabel.setToolTipText(logPathLabel.getText());
    }

    private static boolean fileShareOverrideActive() {
        String p = System.getProperty("xk.fileshare.root");
        return p != null && !p.trim().isEmpty();
    }

    /** Updates the file-access row (whole machine / restricted path, button states) from config and -D override. */
    void refreshFileShareUi() {
        String root = app.cfg.effectiveFileShareRoot();
        boolean overridden = fileShareOverrideActive();
        String wholeText = "整台电脑（所有磁盘，不限制）";
        String shown;
        if (root.isEmpty()) shown = wholeText;
        else shown = overridden ? "启动参数指定" : root;
        if (!root.isEmpty() && !overridden) {
            java.awt.FontMetrics fm = fileSharePath.getFontMetrics(fileSharePath.getFont());
            int maxW = Math.max(120, fileSharePath.getPreferredSize().width - 4);
            shown = fm == null ? root : Theme.ellipsis(root, fm, maxW);
        }
        fileSharePath.setText(shown);
        fileSharePath.setToolTipText(root.isEmpty() ? wholeText : root);
        fileShareChoose.setEnabled(!overridden);
        fileShareClose.setEnabled(!overridden && !root.isEmpty());
    }

    // The dropdown change callback is created before the field is assigned; give it access to options by index safely.
    private void questionSetMaxHeight(JPanel p, int h) {
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, h));
    }

    private JPanel buildHead() {
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.Y_AXIS));
        JLabel kicker = Ui.label("偏好设置 · 本机", Theme.bold(10.5f), new Color(0xA3ABBD));
        kicker.setAlignmentX(LEFT_ALIGNMENT);
        left.add(kicker);
        left.add(Box.createVerticalStrut(3));
        JPanel titleRow = new JPanel();
        titleRow.setOpaque(false);
        titleRow.setLayout(new BoxLayout(titleRow, BoxLayout.X_AXIS));
        titleRow.setAlignmentX(LEFT_ALIGNMENT);
        titleRow.add(Ui.label("设置", Theme.bold(25f), Theme.INK));
        titleRow.add(Box.createHorizontalStrut(10));
        titleRow.add(Ui.label("管理账号与常规启动行为", Theme.ui(11.5f), Theme.MUTED));
        titleRow.add(Box.createHorizontalGlue());
        left.add(titleRow);
        head.add(left, BorderLayout.CENTER);
        JPanel chip = new JPanel();
        chip.setOpaque(false);
        chip.setLayout(new BoxLayout(chip, BoxLayout.X_AXIS));
        chip.add(Ui.icon("check", 13, new Color(0x8A93A6)));
        chip.add(Box.createHorizontalStrut(5));
        chip.add(Ui.label("更改自动保存", Theme.ui(10.5f), new Color(0x8A93A6)));
        head.add(chip, BorderLayout.EAST);
        return head;
    }

    private JPanel buildAccountCard() {
        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(18, 22, 16, 22);

        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.X_AXIS));
        left.add(new Ui.IconBadge("user", 32, 18, new Color(0xEFEBFF), Theme.PURPLE, false));
        left.add(Box.createHorizontalStrut(8));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label("账号", Theme.bold(12.5f), Theme.INK);
        JLabel s = Ui.label("当前登录身份与账号安全", Theme.ui(9.8f), Theme.MUTED);
        t.setAlignmentX(LEFT_ALIGNMENT); s.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(t); texts.add(Box.createVerticalStrut(1)); texts.add(s);
        left.add(texts);
        head.add(left, BorderLayout.CENTER);
        accountPill.setName("accountPill");
        head.add(accountPill, BorderLayout.EAST);
        card.add(head, BorderLayout.NORTH);

        JPanel body = new JPanel();
        body.setOpaque(false);
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.add(Box.createVerticalStrut(10));

        JPanel row1 = itemRow(avatar, "账号", accountValue, "当前账号");
        body.add(row1);
        body.add(Box.createVerticalStrut(6));

        JPanel note = new JPanel();
        note.setOpaque(false);
        note.setLayout(new BoxLayout(note, BoxLayout.X_AXIS));
        note.setAlignmentX(LEFT_ALIGNMENT);
        note.setMaximumSize(new Dimension(Integer.MAX_VALUE, 22));
        note.add(Ui.icon("shieldPlain", 13, new Color(0x8A93A6)));
        note.add(Box.createHorizontalStrut(6));
        note.add(Ui.label("账号已绑定本机，连接需配对码校验。", Theme.ui(10.5f), Theme.MUTED));
        body.add(note);
        body.add(Box.createVerticalStrut(8));

        JPanel buttons = new JPanel();
        buttons.setOpaque(false);
        buttons.setLayout(new BoxLayout(buttons, BoxLayout.X_AXIS));
        buttons.setAlignmentX(LEFT_ALIGNMENT);
        buttons.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        Ui.FlatButton changePw = Ui.soft("修改密码", "key");
        changePw.setName("btnChangePassword");
        changePw.addActionListener(e -> {
            java.awt.Window owner = javax.swing.SwingUtilities.getWindowAncestor(this);
            new ChangePasswordDialog(owner, app).setVisible(true);
        });
        Ui.FlatButton logout = new Ui.FlatButton("退出登录", Ui.BtnStyle.DANGER, IconFactory.icon("logout", 14, Theme.RED), false).font(11.5f).padding(12, 8).radius(11);
        logout.setName("btnLogout");
        logout.addActionListener(e -> app.logoutFromUi());
        updateBtn.setName("btnCheckUpdate");
        updateBtn.setToolTipText("当前版本 " + Theme.VERSION + "，点击检查更新");
        updateBtn.addActionListener(e -> UpdateManager.checkAndShow(app, true));
        agreementBtn.setName("btnAgreement");
        agreementBtn.addActionListener(e -> {
            java.awt.Window owner = javax.swing.SwingUtilities.getWindowAncestor(this);
            new AgreementDialog(owner, app).setVisible(true);
        });
        adminBtn.setName("settingsOpenWhiteAdmin");
        adminBtn.addActionListener(e -> app.openWhiteAdmin());
        projectAdminBtn.setName("settingsOpenProjectAdmin");
        projectAdminBtn.addActionListener(e -> app.openProjectAdmin());
        buttons.add(updateBtn);
        buttons.add(Box.createHorizontalStrut(8));
        buttons.add(agreementBtn);
        buttons.add(Box.createHorizontalStrut(8));
        buttons.add(adminBtn);
        buttons.add(Box.createHorizontalStrut(8));
        buttons.add(projectAdminBtn);
        buttons.add(Box.createHorizontalStrut(8));
        buttons.add(changePw);
        buttons.add(Box.createHorizontalStrut(8));
        buttons.add(logout);
        buttons.add(Box.createHorizontalGlue());
        body.add(buttons);

        card.add(body, BorderLayout.CENTER);
        return card;
    }

    private JPanel itemRow(javax.swing.JComponent leftComp, String label, JLabel value, String meta) {
        JPanel row = new JPanel(new BorderLayout(10, 0));
        row.setOpaque(false);
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 46));
        row.setPreferredSize(new Dimension(100, 46));
        row.add(leftComp, BorderLayout.WEST);
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel l = Ui.label(label, Theme.ui(9.8f), Theme.MUTED);
        l.setAlignmentX(LEFT_ALIGNMENT);
        value.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(l);
        texts.add(Box.createVerticalStrut(1));
        texts.add(value);
        row.add(texts, BorderLayout.CENTER);
        row.add(Ui.label(meta, Theme.ui(10f), new Color(0x9AA3B6)), BorderLayout.EAST);
        return row;
    }

    private JPanel buildElevationCard() {
        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(18, 22, 16, 22);

        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.X_AXIS));
        left.add(new Ui.IconBadge("shield", 32, 18, new Color(0xFFF4E5), new Color(0xA65D00), false));
        left.add(Box.createHorizontalStrut(8));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label("管理员权限", Theme.bold(12.5f), Theme.INK);
        JLabel s = Ui.label("操作管理员权限的窗口 / 游戏时，需要更高的完整性级别", Theme.ui(9.8f), Theme.MUTED);
        t.setAlignmentX(LEFT_ALIGNMENT); s.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(t); texts.add(Box.createVerticalStrut(1)); texts.add(s);
        left.add(texts);
        head.add(left, BorderLayout.CENTER);
        card.add(head, BorderLayout.NORTH);

        JPanel body = new JPanel();
        body.setOpaque(false);
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.add(Box.createVerticalStrut(10));

        JPanel row1 = new JPanel(new BorderLayout(10, 0));
        row1.setOpaque(false);
        row1.setAlignmentX(LEFT_ALIGNMENT);
        row1.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        elevationStatus.setName("elevationStatus");
        row1.add(elevationStatus, BorderLayout.CENTER);
        row1.add(elevateBtn, BorderLayout.EAST);
        body.add(row1);
        body.add(Box.createVerticalStrut(6));

        JPanel row2 = new JPanel(new BorderLayout(10, 0));
        row2.setOpaque(false);
        row2.setAlignmentX(LEFT_ALIGNMENT);
        row2.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        JLabel hint = Ui.label("开机自启使用当前用户启动项（普通权限）；需要操作管理员程序时可开启右侧开关。", Theme.ui(9.6f), Theme.MUTED);
        row2.add(hint, BorderLayout.CENTER);
        JPanel auto = new JPanel();
        auto.setOpaque(false);
        auto.setLayout(new BoxLayout(auto, BoxLayout.X_AXIS));
        auto.add(Ui.label("启动时自动请求管理员权限（UAC）", Theme.ui(10f), Theme.MUTED));
        auto.add(Box.createHorizontalStrut(6));
        auto.add(autoElevateSwitch);
        row2.add(auto, BorderLayout.EAST);
        body.add(row2);
        body.add(Box.createVerticalStrut(2));

        card.add(body, BorderLayout.CENTER);
        return card;
    }

    void refreshElevationUi() {
        boolean el = Elevation.isElevated();
        if (el) {
            elevationStatus.setText("已以管理员身份运行");
            elevationStatus.setForeground(Theme.GREEN_DARK);
            elevateBtn.setText("已以管理员身份运行");
            elevateBtn.setEnabled(false);
        } else {
            elevationStatus.setText("当前未以管理员身份运行，管理员权限的窗口/游戏可能无法操作");
            elevationStatus.setForeground(new Color(0xA15C00));
            elevateBtn.setText("以管理员身份重启");
            elevateBtn.setEnabled(true);
        }
        autoElevateSwitch.setSelected(app.cfg.autoElevate);
    }

    private JPanel buildGeneralCard() {
        Ui.Card card = new Ui.Card(new BorderLayout());
        card.padding(18, 22, 16, 22);
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.X_AXIS));
        left.add(new Ui.IconBadge("sliders", 32, 18, new Color(0xEFEBFF), Theme.PURPLE, false));
        left.add(Box.createHorizontalStrut(8));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label("常规", Theme.bold(12.5f), Theme.INK);
        JLabel s = Ui.label("启动行为、默认画质与日志位置", Theme.ui(9.8f), Theme.MUTED);
        t.setAlignmentX(LEFT_ALIGNMENT); s.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(t); texts.add(Box.createVerticalStrut(1)); texts.add(s);
        left.add(texts);
        head.add(left, BorderLayout.CENTER);
        JPanel auto = new JPanel();
        auto.setOpaque(false);
        auto.setLayout(new BoxLayout(auto, BoxLayout.X_AXIS));
        auto.add(Ui.icon("check", 13, new Color(0x8A93A6)));
        auto.add(Box.createHorizontalStrut(5));
        auto.add(Ui.label("更改自动保存", Theme.ui(10.5f), new Color(0x8A93A6)));
        head.add(auto, BorderLayout.EAST);
        card.add(head, BorderLayout.NORTH);

        JPanel body = new JPanel();
        body.setOpaque(false);
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.add(Box.createVerticalStrut(8));
        body.add(settingRow("开机自启", "登录 Windows 后自动启动依宇远程", autoSwitch));
        body.add(Ui.hline(Theme.LINE));
        body.add(settingRow("默认画质", "发起会话时使用，连接后仍可切换", qualityBtn));
        body.add(Ui.hline(Theme.LINE));
        body.add(Ui.hline(Theme.LINE));
        String trayDesc = app.traySupported() ? "启动时不显示主窗口，驻留系统托盘" : "当前系统不支持托盘，此项已保留";
        body.add(settingRow("启动后最小化到托盘", trayDesc, traySwitch));
        body.add(Ui.hline(Theme.LINE));
        body.add(settingRow("游戏模式（强制 ≥10M）", "开启后码率不低于 10Mbit/s（静止也是）；关闭时打游戏由前台全屏检测自动开启", gameModeSwitch));
        body.add(Ui.hline(Theme.LINE));
        body.add(buildFileShareRow());
        body.add(Ui.hline(Theme.LINE));

        JPanel logRow = new JPanel(new BorderLayout(12, 0));
        logRow.setOpaque(false);
        logRow.setAlignmentX(LEFT_ALIGNMENT);
        logRow.setPreferredSize(new Dimension(100, 56));
        logRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 56));
        JPanel ltexts = new JPanel();
        ltexts.setOpaque(false);
        ltexts.setLayout(new BoxLayout(ltexts, BoxLayout.Y_AXIS));
        JLabel lt = Ui.label("日志路径", Theme.bold(12f), Theme.INK);
        JLabel ld = Ui.label("用于问题排查", Theme.ui(10f), Theme.MUTED);
        lt.setAlignmentX(LEFT_ALIGNMENT); ld.setAlignmentX(LEFT_ALIGNMENT);
        ltexts.add(lt); ltexts.add(Box.createVerticalStrut(2)); ltexts.add(ld);
        logRow.add(ltexts, BorderLayout.WEST);
        Ui.RoundedPanel pathBox = new Ui.RoundedPanel(new BorderLayout(7, 0), Color.WHITE, 10);
        pathBox.setBorderColor(Theme.LINE2);
        pathBox.setBorder(new javax.swing.border.EmptyBorder(0, 10, 0, 10));
        pathBox.add(Ui.icon("folder", 14, new Color(0x8A93A6)), BorderLayout.WEST);
        pathBox.add(logPathLabel, BorderLayout.CENTER);
        pathBox.setPreferredSize(new Dimension(440, 34));
        JPanel pathWrap = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 0, 8));
        pathWrap.setOpaque(false);
        pathWrap.add(pathBox);
        logRow.add(pathWrap, BorderLayout.CENTER);
        body.add(logRow);

        card.add(body, BorderLayout.CENTER);
        return card;
    }

    /** 「共享文件夹」row: current path + 「选择文件夹…」 + 「关闭共享」. */
    private JPanel buildFileShareRow() {
        JPanel row = new JPanel(new BorderLayout(12, 0));
        row.setOpaque(false);
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setPreferredSize(new Dimension(100, 56));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 56));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label("共享文件夹", Theme.bold(12f), Theme.INK);
        JLabel d = Ui.label("默认整台电脑（所有磁盘）；可限制到某个文件夹", Theme.ui(10f), Theme.MUTED);
        t.setAlignmentX(LEFT_ALIGNMENT);
        d.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(t);
        texts.add(Box.createVerticalStrut(2));
        texts.add(d);
        row.add(texts, BorderLayout.CENTER);
        JPanel wrap = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 12));
        wrap.setOpaque(false);
        wrap.add(fileSharePath);
        wrap.add(fileShareChoose);
        wrap.add(fileShareClose);
        row.add(wrap, BorderLayout.EAST);
        return row;
    }

    private JPanel settingRow(String title, String desc, javax.swing.JComponent right) {
        JPanel row = new JPanel(new BorderLayout(12, 0));
        row.setOpaque(false);
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setPreferredSize(new Dimension(100, 56));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 56));
        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel t = Ui.label(title, Theme.bold(12f), Theme.INK);
        JLabel d = desc != null && desc.contains("依宇") ? Brand.brandLabel(desc, 11.5f, Theme.MUTED) : Ui.label(desc, Theme.ui(10f), Theme.MUTED);
        t.setAlignmentX(LEFT_ALIGNMENT); d.setAlignmentX(LEFT_ALIGNMENT);
        texts.add(t); texts.add(Box.createVerticalStrut(2)); texts.add(d);
        row.add(texts, BorderLayout.CENTER);
        JPanel wrap = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 0, 12));
        wrap.setOpaque(false);
        wrap.add(right);
        row.add(wrap, BorderLayout.EAST);
        return row;
    }

    void refreshAccount() {
        boolean logged = app.isLoggedIn();
        String name = logged ? app.cfg.username : "本地模式";
        accountValue.setText(name);
        avatar.setText(name);
        accountPill.set(logged ? "已登录" : "本地模式",
            logged ? new Color(0xE9F9F1) : new Color(0xF1F3F9),
            logged ? Theme.GREEN_DARK : new Color(0x7C869C), logged ? Theme.GREEN : null);
        adminBtn.setEnabled(logged);
        boolean admin = logged && app.isAdminRole();
        projectAdminBtn.setVisible(admin);
        projectAdminBtn.setEnabled(admin);
        refreshElevationUi();
        revalidate();
        repaint();
    }

    void onShown() {
        refreshAccount();
        refreshElevationUi();
        refreshFileShareUi();
        logPathLabel.setText(new File(Config.dir(), "app.log").getAbsolutePath());
    }

    private void setMsg(String text, Color color) {
        msgLabel.setForeground(color);
        msgLabel.setText(text == null ? "" : text);
        msgLabel.setToolTipText(text);
    }
}
