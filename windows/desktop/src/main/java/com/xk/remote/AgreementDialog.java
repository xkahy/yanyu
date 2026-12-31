package com.xk.remote;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextPane;
import javax.swing.ScrollPaneConstants;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Window;

/** Read-only viewer for the embedded plain-text user agreement (settings page and register page link). */
final class AgreementDialog extends JDialog {
    AgreementDialog(Window owner, UiApp app) {
        super(owner, "用户协议", ModalityType.APPLICATION_MODAL);
        setIconImages(Brand.iconImages());
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setSize(840, 660);
        setMinimumSize(new Dimension(640, 480));
        setLocationRelativeTo(owner);

        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(new Color(0xF7F8FD));
        root.setBorder(new EmptyBorder(16, 18, 14, 18));

        JPanel head = new JPanel();
        head.setOpaque(false);
        head.setLayout(new BoxLayout(head, BoxLayout.Y_AXIS));
        JPanel row = new JPanel();
        row.setOpaque(false);
        row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
        row.add(Ui.label("用户协议", Theme.bold(20f), Theme.INK));
        row.add(Box.createHorizontalStrut(10));
        row.add(Ui.label("版本 " + Agreement.VERSION + " · 2026-12-28", Theme.ui(10.5f), Theme.MUTED));
        row.add(Box.createHorizontalGlue());
        row.setAlignmentX(LEFT_ALIGNMENT);
        head.add(row);
        root.add(head, BorderLayout.NORTH);

        JTextPane textPane = Agreement.textPane();
        textPane.setName("agreementDialogText");
        JScrollPane scroll = new JScrollPane(textPane, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(null);
        scroll.getViewport().setBackground(Color.WHITE);
        scroll.getVerticalScrollBar().setUnitIncrement(18);
        Ui.RoundedPanel card = new Ui.RoundedPanel(new BorderLayout(), Color.WHITE, 12);
        card.setBorderColor(Theme.LINE);
        card.setBorder(new EmptyBorder(6, 6, 6, 6));
        card.add(scroll, BorderLayout.CENTER);
        root.add(card, BorderLayout.CENTER);

        JPanel footer = new JPanel(new BorderLayout());
        footer.setOpaque(false);
        Ui.FlatButton close = Ui.primary("关闭", "check").font(11.5f).padding(16, 8).radius(11);
        close.setName("agreementDialogClose");
        close.addActionListener(e -> dispose());
        JPanel right = new JPanel();
        right.setOpaque(false);
        right.setLayout(new BoxLayout(right, BoxLayout.X_AXIS));
        right.add(close);
        footer.add(right, BorderLayout.EAST);
        root.add(footer, BorderLayout.SOUTH);

        setContentPane(root);
        getRootPane().setDefaultButton(close);
        javax.swing.KeyStroke esc = javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0);
        getRootPane().getInputMap(javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW).put(esc, "close");
        getRootPane().getActionMap().put("close", new javax.swing.AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent e) { dispose(); }
        });
    }
}
