package com.xk.remote;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.ScrollPaneConstants;
import javax.swing.JTextPane;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;

/**
 * First-run user agreement gate: scrollable full agreement, unchecked checkbox by default, 「同意并继续」 disabled
 * until checked, and 「不同意并退出」. It is shown before login/main UI on first launch and whenever the stored
 * agreementVersion is missing or older than Agreement.VERSION.
 */
final class AgreementView extends JPanel {
    private final UiApp app;
    final JTextPane textPane;
    final Ui.CheckBox agreeCheck;
    final Ui.FlatButton agreeBtn;
    final Ui.FlatButton declineBtn;

    AgreementView(UiApp app) {
        super(new BorderLayout());
        this.app = app;
        setOpaque(false);

        JPanel wrap = new JPanel(new BorderLayout(0, 10));
        wrap.setOpaque(false);
        wrap.setBorder(new EmptyBorder(20, 64, 18, 64));

        JPanel header = new JPanel(new BorderLayout());
        header.setOpaque(false);
        JPanel titles = new JPanel();
        titles.setOpaque(false);
        titles.setLayout(new BoxLayout(titles, BoxLayout.Y_AXIS));
        JLabel kicker = Ui.label("首次使用 · 请先阅读并同意", Theme.bold(10.5f), new Color(0xA3ABBD));
        kicker.setAlignmentX(LEFT_ALIGNMENT);
        JPanel row = new JPanel();
        row.setOpaque(false);
        row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.add(Ui.label("用户协议", Theme.bold(26f), Theme.INK));
        row.add(Box.createHorizontalStrut(10));
        row.add(Ui.label("请完整阅读以下条款，勾选同意后才能继续使用", Theme.ui(11.5f), Theme.MUTED));
        row.add(Box.createHorizontalGlue());
        titles.add(kicker);
        titles.add(Box.createVerticalStrut(3));
        titles.add(row);
        header.add(titles, BorderLayout.CENTER);
        header.add(Brand.wordmark(22f, 13f, Theme.INK, Theme.INK), BorderLayout.EAST);

        textPane = Agreement.textPane();
        JScrollPane scroll = new JScrollPane(textPane, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(null);
        scroll.getViewport().setBackground(Color.WHITE);
        scroll.getVerticalScrollBar().setUnitIncrement(18);
        scroll.setPreferredSize(new Dimension(900, 430));
        Ui.RoundedPanel card = new Ui.RoundedPanel(new BorderLayout(), Color.WHITE, 16);
        card.setBorderColor(Theme.LINE);
        card.setBorder(new EmptyBorder(8, 8, 8, 8));
        card.add(scroll, BorderLayout.CENTER);

        JPanel footer = new JPanel(new BorderLayout(12, 0));
        footer.setOpaque(false);
        agreeCheck = new Ui.CheckBox("我已阅读并同意《妍宇远程用户协议》", false, 13f, Theme.INK2);
        agreeCheck.setName("agreementCheck");
        // The sentence contains 妍宇 -> whole checkbox label uses the brand calligraphy font.
        agreeCheck.setFont(Brand.scriptFont(19f));
        footer.add(agreeCheck, BorderLayout.CENTER);

        JPanel actions = new JPanel();
        actions.setOpaque(false);
        actions.setLayout(new BoxLayout(actions, BoxLayout.X_AXIS));
        declineBtn = new Ui.FlatButton("不同意并退出", Ui.BtnStyle.DANGER, null, false).font(11.5f).padding(14, 9).radius(11);
        declineBtn.setName("agreementDecline");
        agreeBtn = Ui.primary("同意并继续", "check").font(12.5f).padding(18, 10).radius(12);
        agreeBtn.setName("agreementAgree");
        agreeBtn.setEnabled(false);
        actions.add(declineBtn);
        actions.add(Box.createHorizontalStrut(8));
        actions.add(agreeBtn);
        footer.add(actions, BorderLayout.EAST);

        wrap.add(header, BorderLayout.NORTH);
        wrap.add(card, BorderLayout.CENTER);
        wrap.add(footer, BorderLayout.SOUTH);
        add(wrap, BorderLayout.CENTER);

        agreeCheck.addActionListener(e -> agreeBtn.setEnabled(agreeCheck.isSelected()));
        agreeBtn.addActionListener(e -> { if (agreeCheck.isSelected()) app.acceptAgreement(); });
        declineBtn.addActionListener(e -> app.declineAgreement());
    }

    /** Called each time the gate is shown again (e.g. version bump): default unchecked. */
    void resetForDisplay() {
        agreeCheck.setSelected(false);
        agreeBtn.setEnabled(false);
        textPane.setCaretPosition(0);
    }

    @Override protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = Theme.g2(g);
        g2.setPaint(Theme.grad(0, 0, getWidth(), getHeight(), new Color(0xF5F6FB), new Color(0xEEF2FF)));
        g2.fillRect(0, 0, getWidth(), getHeight());
        g2.dispose();
    }
}
