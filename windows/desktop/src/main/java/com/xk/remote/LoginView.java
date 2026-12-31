package com.xk.remote;

import com.google.gson.JsonObject;

import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Color;

/** Desktop login page (account + password, remember account, server edit, skip login). */
final class LoginView extends AuthViewBase {
    final Ui.InputBox account = Ui.InputBox.text("user", "请输入账号", 48);
    final Ui.InputBox password = Ui.InputBox.password("lock", "请输入密码", 48);
    final Ui.CheckBox remember;
    final Ui.FlatButton submit;

    LoginView(UiApp app) {
        super(app, 366);
        final int W = formWidth;

        Ui.Kicker kicker = new Ui.Kicker("登录账号");
        AuthKit.full(formBox, kicker, W, 18);
        AuthKit.gap(formBox, 6);

        JLabel title = Ui.label("欢迎回来", Theme.bold(29f), Theme.INK);
        AuthKit.full(formBox, title, W, 42);
        JLabel desc = Brand.brandLabel("登录你的依宇远程账号，继续连接设备。", 13.5f, Theme.MUTED);
        AuthKit.full(formBox, desc, W, 24);
        AuthKit.gap(formBox, 16);

        AuthKit.labeledField(formBox, W, "账号", account, 17, 5, 11);
        AuthKit.labeledField(formBox, W, "密码", password, 17, 5, 8);

        remember = new Ui.CheckBox("记住账号", app.cfg.rememberAccount, 11.5f, new Color(0x4C566D));
        remember.setName("rememberAccount");
        Ui.FlatButton forgot = Ui.link("忘记密码？");
        forgot.setName("forgotPassword");
        forgot.addActionListener(e -> {
            JLabel msg = new JLabel("<html><body style='width:300px'>请联系管理员在项目管理后台（/admin/）重置密码（或使用已登录设备修改）。</body></html>");
            msg.setFont(Theme.ui(13f));
            msg.setForeground(Theme.INK);
            Dialogs.message(this, msg, "忘记密码", JOptionPane.INFORMATION_MESSAGE);
        });
        JPanel options = new JPanel(new BorderLayout());
        options.setOpaque(false);
        options.setAlignmentX(JComponent.LEFT_ALIGNMENT);
        options.setPreferredSize(new java.awt.Dimension(W, 26));
        options.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, 26));
        options.add(remember, BorderLayout.WEST);
        options.add(forgot, BorderLayout.EAST);
        formBox.add(options);
        AuthKit.gap(formBox, 6);

        submit = Ui.primary("登录", "arrowRight");
        submit.setName("loginSubmit");
        AuthKit.full(formBox, submit, W, 50);
        AuthKit.gap(formBox, 12);

        JLabel switchText = Ui.label("还没有账号？", Theme.ui(11.5f), Theme.MUTED);
        Ui.FlatButton goRegister = Ui.link("注册新账号").font(11.5f);
        goRegister.setName("goRegister");
        goRegister.addActionListener(e -> app.showRegister());
        JPanel switchRow = AuthKit.centeredRow(switchText, goRegister);
        AuthKit.full(formBox, switchRow, W, 22);
        AuthKit.gap(formBox, 10);

        addTail();
        finishForm();

        submit.addActionListener(e -> submit());
        if (app.cfg.savedAccount != null) account.setValue(app.cfg.savedAccount);
        account.field().addActionListener(e -> {
            if (password.value().isEmpty()) password.focusField(); else submit();
        });
        password.field().addActionListener(e -> submit());
        remember.addActionListener(e -> {
            app.cfg.rememberAccount = remember.isSelected();
            if (!remember.isSelected()) app.cfg.savedAccount = "";
            app.saveConfig();
        });
    }

    void submit() {
        String user = account.value().trim();
        String pass = password.value();
        if (user.isEmpty()) { setError("请输入账号"); account.focusField(); return; }
        if (pass.isEmpty()) { setError("请输入密码"); password.focusField(); return; }
        setError("");
        setBusy(true);
        app.cfg.rememberAccount = remember.isSelected();
        app.cfg.savedAccount = remember.isSelected() ? user : "";
        app.saveConfig();
        ApiClient.login(app.cfg.apiBase, user, pass, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                String token = body.has("token") && !body.get("token").isJsonNull() ? body.get("token").getAsString() : "";
                JsonObject u = body.has("user") && body.get("user").isJsonObject() ? body.getAsJsonObject("user") : new JsonObject();
                String uname = u.has("username") && !u.get("username").isJsonNull() ? u.get("username").getAsString() : user;
                String email = u.has("email") && !u.get("email").isJsonNull() ? u.get("email").getAsString() : "";
                String role = u.has("role") && !u.get("role").isJsonNull() ? u.get("role").getAsString() : "user";
                if (token == null || token.isEmpty()) {
                    SwingUtilities.invokeLater(() -> { setBusy(false); setError("服务响应异常，请稍后重试"); });
                    return;
                }
                SwingUtilities.invokeLater(() -> {
                    setBusy(false);
                    app.onLoginSuccess(uname, email, token, role);
                });
            }
            @Override public void fail(String message) {
                SwingUtilities.invokeLater(() -> { setBusy(false); setError(message); });
            }
        });
    }

    void setBusy(boolean busy) {
        submit.setEnabled(!busy);
        submit.setText(busy ? "登录中…" : "登录");
    }

    /** Refresh field state each time the login page is shown. */
    void resetForDisplay() {
        setBusy(false);
        setError("");
        if (app.cfg.savedAccount != null) account.setValue(app.cfg.savedAccount);
        remember.setSelected(app.cfg.rememberAccount);
        password.setValue("");
        SwingUtilities.invokeLater(() -> {
            if (account.value().isEmpty()) account.focusField(); else password.focusField();
        });
    }
}
