package com.xk.remote;

import com.google.gson.JsonObject;

import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Locale;

/** Desktop registration page (username, email, password + confirm, agreement, register & login). */
final class RegisterView extends AuthViewBase {
    final Ui.InputBox username = Ui.InputBox.text("user", "设置一个用户名", 42);
    final Ui.InputBox email = Ui.InputBox.text("mail", "用于找回密码", 42);
    final Ui.InputBox password = Ui.InputBox.password("lock", "设置登录密码（8-64 位）", 42);
    final Ui.InputBox confirm = Ui.InputBox.password("lock", "请再次输入密码", 42);
    final Ui.CheckBox agree;
    final Ui.FlatButton submit;
    final Ui.StrengthBars strengthBars = new Ui.StrengthBars();
    final JLabel strengthText = Ui.label("密码强度：—", Theme.ui(10f), Theme.MUTED);
    final JLabel agreeError = Ui.label("", Theme.ui(10f), Theme.RED);

    RegisterView(UiApp app) {
        super(app, 370);
        final int W = formWidth;

        Ui.Kicker kicker = new Ui.Kicker("创建账号");
        AuthKit.full(formBox, kicker, W, 18);
        AuthKit.gap(formBox, 4);
        JLabel title = Brand.brandLabel("加入妍宇远程", 30f, Theme.INK);
        AuthKit.full(formBox, title, W, 42);
        JLabel desc = Ui.label("只需几步，轻松连接你的每一台设备。", Theme.ui(11.5f), Theme.MUTED);
        AuthKit.full(formBox, desc, W, 20);
        AuthKit.gap(formBox, 10);

        AuthKit.labeledField(formBox, W, "用户名", username, 17, 4, 8);
        AuthKit.labeledField(formBox, W, "邮箱", email, 17, 4, 8);

        JLabel pwLabel = Ui.label("密码", Theme.semi(11.5f), Theme.INK2);
        AuthKit.full(formBox, pwLabel, W, 17);
        AuthKit.gap(formBox, 4);
        password.setAlignmentX(LEFT_ALIGNMENT);
        password.setPreferredSize(new Dimension(W, 42));
        password.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
        formBox.add(password);
        AuthKit.gap(formBox, 5);
        JPanel strengthRow = new JPanel(new BorderLayout(8, 0));
        strengthRow.setOpaque(false);
        strengthRow.setAlignmentX(LEFT_ALIGNMENT);
        strengthRow.setPreferredSize(new Dimension(W, 16));
        strengthRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 16));
        strengthRow.add(strengthBars, BorderLayout.WEST);
        strengthText.setHorizontalAlignment(JLabel.RIGHT);
        strengthRow.add(strengthText, BorderLayout.CENTER);
        formBox.add(strengthRow);
        AuthKit.gap(formBox, 8);

        AuthKit.labeledField(formBox, W, "确认密码", confirm, 17, 4, 6);

        agree = new Ui.CheckBox("", false, 11f, Theme.MUTED);
        agree.setName("registerAgree");
        JLabel agreeText = new JLabel("<html><body style='font-family:Microsoft YaHei UI;font-size:11px;color:#8A93A6'>"
            + "我已阅读并同意<a href='#' style='color:#5660E9'>《用户协议》</a>和<a href='#' style='color:#5660E9'>《隐私政策》</a></body></html>");
        agreeText.setName("registerAgreementLink");
        agreeText.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
        agreeText.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                java.awt.Window owner = SwingUtilities.getWindowAncestor(RegisterView.this);
                new AgreementDialog(owner, app).setVisible(true);
            }
        });
        JPanel agreeRow = new JPanel(new BorderLayout(6, 0));
        agreeRow.setOpaque(false);
        agreeRow.setAlignmentX(LEFT_ALIGNMENT);
        agreeRow.setPreferredSize(new Dimension(W, 24));
        agreeRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 24));
        agreeRow.add(agree, BorderLayout.WEST);
        agreeRow.add(agreeText, BorderLayout.CENTER);
        formBox.add(agreeRow);
        AuthKit.gap(formBox, 2);
        AuthKit.full(formBox, agreeError, W, 15);
        AuthKit.gap(formBox, 4);

        submit = Ui.primary("注册并登录", "arrowRight").font(13f);
        submit.setName("registerSubmit");
        AuthKit.full(formBox, submit, W, 44);
        AuthKit.gap(formBox, 8);

        JLabel switchText = Ui.label("已有账号？", Theme.ui(11.5f), Theme.MUTED);
        Ui.FlatButton back = Ui.link("返回登录").font(11.5f);
        back.setName("goLogin");
        back.addActionListener(e -> app.showLogin());
        JPanel switchRow = AuthKit.centeredRow(switchText, back);
        AuthKit.full(formBox, switchRow, W, 22);
        AuthKit.gap(formBox, 8);

        addTail();
        finishForm();

        submit.addActionListener(e -> submit());
        password.field().getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { updateStrength(); }
            @Override public void removeUpdate(DocumentEvent e) { updateStrength(); }
            @Override public void changedUpdate(DocumentEvent e) { updateStrength(); }
        });
        confirm.field().addActionListener(e -> submit());
        email.field().addActionListener(e -> password.focusField());
        username.field().addActionListener(e -> email.focusField());
    }

    private void updateStrength() {
        String p = password.value();
        int score = 0;
        if (p.length() >= 8) score++;
        if (p.length() >= 12) score++;
        boolean letter = p.matches(".*[A-Za-z].*"), digit = p.matches(".*\\d.*"), special = p.matches(".*[^A-Za-z0-9].*");
        if (letter && digit) score++;
        if (special) score++;
        if (p.isEmpty()) score = 0;
        score = Math.min(4, score);
        strengthBars.setScore(score);
        String label = score <= 1 ? "弱" : (score <= 3 ? "中" : "强");
        Color color = score <= 1 ? Theme.CORAL : (score <= 3 ? new Color(0xD9912B) : Theme.PURPLE);
        strengthText.setForeground(color);
        strengthText.setText("密码强度 " + (p.isEmpty() ? "—" : label));
    }

    void submit() {
        String user = username.value().trim().toLowerCase(Locale.ROOT);
        String mail = email.value().trim();
        String pass = password.value();
        String conf = confirm.value();
        if (!user.matches("[a-z0-9_]{3,20}")) { setError("用户名需为 3-20 位小写字母、数字或下划线"); username.focusField(); return; }
        if (mail.isEmpty() || !mail.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) { setError("请输入有效的邮箱地址"); email.focusField(); return; }
        if (pass.length() < 8 || pass.length() > 64) { setError("密码长度需为 8-64 位"); password.focusField(); return; }
        if (!pass.equals(conf)) { setError("两次输入的密码不一致"); confirm.focusField(); return; }
        if (!agree.isSelected()) { setError("请先阅读并同意用户协议和隐私政策"); return; }
        setError("");
        agreeError.setText("");
        setBusy(true);
        ApiClient.register(app.cfg.apiBase, user, mail, pass, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                String token = body.has("token") && !body.get("token").isJsonNull() ? body.get("token").getAsString() : "";
                JsonObject u = body.has("user") && body.get("user").isJsonObject() ? body.getAsJsonObject("user") : new JsonObject();
                String uname = u.has("username") && !u.get("username").isJsonNull() ? u.get("username").getAsString() : user;
                String mail2 = u.has("email") && !u.get("email").isJsonNull() ? u.get("email").getAsString() : mail;
                String role = u.has("role") && !u.get("role").isJsonNull() ? u.get("role").getAsString() : "user";
                if (token == null || token.isEmpty()) {
                    SwingUtilities.invokeLater(() -> { setBusy(false); setError("服务响应异常，请稍后重试"); });
                    return;
                }
                SwingUtilities.invokeLater(() -> {
                    setBusy(false);
                    app.cfg.rememberAccount = true;
                    app.cfg.savedAccount = uname;
                    app.saveConfig();
                    app.onLoginSuccess(uname, mail2, token, role);
                });
            }
            @Override public void fail(String message) {
                SwingUtilities.invokeLater(() -> { setBusy(false); setError(message); });
            }
        });
    }

    void setBusy(boolean busy) {
        submit.setEnabled(!busy);
        submit.setText(busy ? "注册中…" : "注册并登录");
    }

    void resetForDisplay() {
        setBusy(false);
        setError("");
        agreeError.setText("");
        password.setValue("");
        confirm.setValue("");
        updateStrength();
        SwingUtilities.invokeLater(() -> {
            if (username.value().isEmpty()) username.focusField(); else email.focusField();
        });
    }
}
