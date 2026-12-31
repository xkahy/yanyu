package com.xk.remote;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;

/** 34px bottom status bar: signaling state, log path, version. */
final class StatusBar extends JPanel {
    private final JLabel dot = Ui.label("●", Theme.ui(9f), Theme.GREEN);
    private final JLabel value = Ui.label("在线", Theme.bold(10f), new Color(0x59627A));

    StatusBar(String logPath) {
        super(new BorderLayout());
        setOpaque(false);
        setPreferredSize(new Dimension(10, 34));
        setBorder(new EmptyBorder(0, 18, 0, 18));

        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.X_AXIS));
        dot.setAlignmentY(CENTER_ALIGNMENT);
        left.add(dot);
        left.add(Box.createHorizontalStrut(6));
        left.add(Ui.label("信令", Theme.ui(10f), Theme.MUTED));
        left.add(Box.createHorizontalStrut(5));
        value.setName("statusSignal");
        left.add(value);
        left.add(Box.createHorizontalStrut(10));
        left.add(Ui.label("·", Theme.ui(10f), new Color(0xC1C8D8)));
        left.add(Box.createHorizontalStrut(10));
        JLabel folder = Ui.icon("folder", 13, new Color(0x9AA3B6));
        left.add(folder);
        left.add(Box.createHorizontalStrut(5));
        left.add(Ui.label("日志路径", Theme.ui(10f), Theme.MUTED));
        left.add(Box.createHorizontalStrut(5));
        JLabel path = Ui.label(logPath == null ? "" : logPath, Theme.mono(9.5f), new Color(0x7C869C));
        left.add(path);

        JLabel version = new JLabel("<html><font color='#8A93A6'>版本 </font><b><font color='#59627A'>" + Theme.VERSION + "</font></b></html>");
        version.setFont(Theme.ui(10f));
        add(left, BorderLayout.WEST);
        add(version, BorderLayout.EAST);
    }

    void setOnline(boolean online) {
        dot.setForeground(online ? Theme.GREEN : new Color(0xC0C6D6));
        value.setText(online ? "在线" : "离线");
    }

    @Override protected void paintComponent(Graphics g) {
        g.setColor(new Color(0xFBFCFE));
        g.fillRect(0, 0, getWidth(), getHeight());
        g.setColor(new Color(0xECEFF7));
        g.drawLine(0, 0, getWidth(), 0);
    }
}
