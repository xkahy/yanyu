package com.xk.remote;

import javax.swing.Box;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;

/** Shared scaffolding for the login and register pages: hero panel, error line, skip-login link. */
abstract class AuthViewBase extends JPanel {
    final UiApp app;
    final int formWidth;
    final JPanel formBox = AuthKit.formBox();
    final JLabel errorLabel = Ui.label("", Theme.ui(11f), Theme.RED);
    Ui.FlatButton skipLink;

    AuthViewBase(UiApp app, int formWidth) {
        super(new BorderLayout());
        this.app = app;
        this.formWidth = formWidth;
        errorLabel.setName("authError");
        setBackground(Color.WHITE);
        add(new AuthHero(), BorderLayout.WEST);
    }

    void setError(String msg) {
        errorLabel.setText(msg == null ? "" : msg);
        if (msg != null && !msg.isEmpty()) errorLabel.setToolTipText(msg);
    }

    /** Adds the error line and the skip-login link at the bottom of the form. */
    void addTail() {
        AuthKit.gap(formBox, 6);
        AuthKit.full(formBox, errorLabel, formWidth, 18);
        AuthKit.gap(formBox, 6);
        skipLink = Ui.linkMuted("跳过登录，直接使用本机");
        skipLink.setName("skipLogin");
        skipLink.setFont(Theme.ui(10.5f));
        skipLink.addActionListener(e -> app.skipLogin());
        JPanel skipRow = AuthKit.centeredRow(skipLink);
        AuthKit.full(formBox, skipRow, formWidth, 22);
    }

    void finishForm() {
        JScrollPane sp = AuthKit.scrollHost(formBox);
        add(sp, BorderLayout.CENTER);
    }

    /** Kept for callers; the account server is an internal config value and is not shown in the UI. */
    void refreshServer() { }
}
