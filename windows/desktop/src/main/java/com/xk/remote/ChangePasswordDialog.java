package com.xk.remote;

import com.google.gson.JsonObject;

import javax.swing.AbstractAction;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JRootPane;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;

/** Real change-password dialog: old password / new password / confirm, backed by /api/v1/auth/change-password. */
final class ChangePasswordDialog extends JDialog {
    private final UiApp app;
    final Ui.InputBox oldPw = Ui.InputBox.password("lock", "请输入原密码", 44);
    final Ui.InputBox newPw = Ui.InputBox.password("lock", "设置新密码（8-64 位）", 44);
    final Ui.InputBox confirmPw = Ui.InputBox.password("lock", "请再次输入新密码", 44);
    final JLabel error = new JLabel(" ");
    final Ui.FlatButton submit;
    private boolean busy = false;

    ChangePasswordDialog(Window owner, UiApp app) {
        super(owner, "修改密码", ModalityType.APPLICATION_MODAL);
        this.app = app;
        setIconImages(Brand.iconImages());
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setResizable(false);

        JPanel root = new JPanel();
        root.setBackground(Color.WHITE);
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));
        root.setBorder(new EmptyBorder(24, 28, 22, 28));

        JLabel kicker = Ui.label("账号安全", Theme.bold(10.5f), Theme.PURPLE);
        kicker.setAlignmentX(Component.LEFT_ALIGNMENT);
        root.add(kicker);
        root.add(Box.createVerticalStrut(6));
        JLabel title = Ui.label("修改密码", Theme.bold(24f), Theme.INK);
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        root.add(title);
        root.add(Box.createVerticalStrut(5));
        JLabel desc = Ui.label("修改成功后，其他已登录设备需要重新登录。", Theme.ui(11.5f), Theme.MUTED);
        desc.setAlignmentX(Component.LEFT_ALIGNMENT);
        root.add(desc);
        root.add(Box.createVerticalStrut(16));

        addField(root, "原密码", oldPw, "changePwOld");
        addField(root, "新密码", newPw, "changePwNew");
        addField(root, "确认新密码", confirmPw, "changePwConfirm");

        error.setName("changePwError");
        error.setFont(Theme.ui(11f));
        error.setForeground(Theme.RED);
        error.setAlignmentX(Component.LEFT_ALIGNMENT);
        error.setMaximumSize(new Dimension(Integer.MAX_VALUE, 20));
        error.setPreferredSize(new Dimension(380, 20));
        root.add(error);
        root.add(Box.createVerticalStrut(8));

        JPanel buttons = new JPanel();
        buttons.setOpaque(false);
        buttons.setLayout(new BoxLayout(buttons, BoxLayout.X_AXIS));
        buttons.setAlignmentX(Component.LEFT_ALIGNMENT);
        buttons.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
        Ui.FlatButton cancel = Ui.soft("取消", null).font(12f).padding(18, 10).radius(11);
        cancel.setName("changePwCancel");
        cancel.addActionListener(e -> { if (!busy) dispose(); });
        submit = Ui.primary("确认修改", null).font(12.5f).padding(20, 10).radius(12);
        submit.setName("changePwSubmit");
        submit.addActionListener(e -> submit());
        buttons.add(cancel);
        buttons.add(Box.createHorizontalGlue());
        buttons.add(submit);
        root.add(buttons);

        setContentPane(root);
        pack();
        setMinimumSize(new Dimension(436, getHeight()));
        setLocationRelativeTo(owner);
        getRootPane().setDefaultButton(submit);
        getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke("ESCAPE"), "closeDialog");
        getRootPane().getActionMap().put("closeDialog", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { if (!busy) dispose(); }
        });
        addWindowListener(new WindowAdapter() {
            @Override public void windowOpened(WindowEvent e) { oldPw.focusField(); }
        });
    }

    private static void addField(JPanel root, String label, Ui.InputBox box, String name) {
        JLabel l = Ui.label(label, Theme.semi(11.5f), Theme.INK2);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        l.setMaximumSize(new Dimension(Integer.MAX_VALUE, 18));
        root.add(l);
        root.add(Box.createVerticalStrut(5));
        box.setName(name);
        box.setAlignmentX(Component.LEFT_ALIGNMENT);
        box.setPreferredSize(new Dimension(380, 44));
        box.setMaximumSize(new Dimension(Integer.MAX_VALUE, 44));
        root.add(box);
        root.add(Box.createVerticalStrut(10));
    }

    private void submit() {
        if (busy) return;
        String oldPass = oldPw.value();
        String newPass = newPw.value();
        String confirm = confirmPw.value();
        if (oldPass.isEmpty()) { error.setText("请输入原密码"); oldPw.focusField(); return; }
        if (newPass.length() < 8 || newPass.length() > 64) { error.setText("新密码长度需为 8-64 位"); newPw.focusField(); return; }
        if (newPass.equals(oldPass)) { error.setText("新密码不能与原密码相同"); newPw.focusField(); return; }
        if (!newPass.equals(confirm)) { error.setText("两次输入的新密码不一致"); confirmPw.focusField(); return; }
        if (app.cfg.token == null || app.cfg.token.isEmpty()) { error.setText("请先登录账号后再修改密码"); return; }
        error.setText(" ");
        setBusy(true);
        final String base = app.cfg.apiBase, token = app.cfg.token;
        ApiClient.changePassword(base, token, oldPass, newPass, new ApiClient.Cb() {
            @Override public void ok(final JsonObject body) {
                final String msg = body != null && body.has("message") && !body.get("message").isJsonNull()
                    && !body.get("message").getAsString().trim().isEmpty()
                    ? body.get("message").getAsString() : "密码已修改，其他设备需重新登录";
                SwingUtilities.invokeLater(() -> {
                    setBusy(false);
                    app.log("密码已修改");
                    Window owner = getOwner();
                    dispose();
                    JLabel label = new JLabel("<html><body style='width:280px'>" + escape(msg) + "</body></html>");
                    label.setFont(Theme.ui(13f));
                    label.setForeground(Theme.INK);
                    Dialogs.message(owner instanceof Component ? (Component) owner : null, label, "修改密码", javax.swing.JOptionPane.INFORMATION_MESSAGE);
                });
            }
            @Override public void fail(final String message) {
                SwingUtilities.invokeLater(() -> {
                    setBusy(false);
                    error.setText(message == null || message.trim().isEmpty() ? "修改密码失败，请稍后重试" : message);
                });
            }
        });
    }

    private void setBusy(boolean b) {
        busy = b;
        submit.setEnabled(!b);
        submit.setText(b ? "提交中…" : "确认修改");
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
