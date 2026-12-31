package com.xk.remote;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Line2D;
import java.awt.geom.Rectangle2D;

/** Custom 44px Windows-style title bar: brand + context on the left, status/help and min/max/close on the right. */
final class TitleBar extends JPanel {
    private final JLabel context = Ui.label("", Theme.ui(11f), Theme.MUTED);
    private final JLabel status = new JLabel();
    private final JFrame frame;
    private boolean online = false;

    TitleBar(JFrame frame, Runnable onClose, Runnable onMin, Runnable onMax, Runnable onHelp) {
        super(new BorderLayout());
        this.frame = frame;
        setOpaque(true);
        setBackground(new Color(0xFCFCFE));
        setPreferredSize(new Dimension(10, 44));
        setBorder(new EmptyBorder(0, 18, 0, 0)); // right edge is flush so window buttons sit in the corner

        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.X_AXIS));
        JLabel logo = new JLabel(new javax.swing.ImageIcon(Brand.image(22)));
        logo.setName("titleLogo");
        left.add(logo);
        left.add(Box.createHorizontalStrut(8));
        left.add(Brand.wordmark(17f, 11.5f, Theme.INK, Theme.INK));
        left.add(Box.createHorizontalStrut(10));
        left.add(vline(14));
        left.add(Box.createHorizontalStrut(10));
        context.setName("titleContext");
        left.add(context);
        add(left, BorderLayout.WEST);

        JPanel right = new JPanel();
        right.setOpaque(false);
        right.setLayout(new BoxLayout(right, BoxLayout.X_AXIS));
        status.setFont(Theme.bold(10.5f));
        status.setForeground(new Color(0x9AA2B5));
        status.setText(htmlStatus("服务在线", true));
        right.add(status);
        right.add(Box.createHorizontalStrut(16));
        Ui.FlatButton help = new Ui.FlatButton("帮助中心", Ui.BtnStyle.LINK_MUTED, null, false).font(10.5f).padding(2, 1);
        help.setName("titleHelp");
        help.setFocusable(false);
        help.addActionListener(e -> { if (onHelp != null) onHelp.run(); });
        right.add(help);
        right.add(Box.createHorizontalStrut(10));
        right.add(vline(18));
        right.add(Box.createHorizontalStrut(2));
        // Windows convention, left to right at the top-right corner: minimize, maximize/restore, close.
        right.add(winButton("winMin", 0, onMin, "最小化"));
        right.add(winButton("winMax", 1, onMax, "最大化 / 还原"));
        right.add(winButton("winClose", 2, onClose, "关闭"));
        add(right, BorderLayout.EAST);
    }

    private static String htmlStatus(String text, boolean green) {
        return "<html><font color='" + (green ? "#2BCB86" : "#C0C6D6") + "'>●</font> <font color='#8A93A6'>" + text + "</font></html>";
    }

    /**
     * @param kind 0 = minimize, 1 = maximize/restore, 2 = close. Standard 46x44 Windows caption button with
     *             hover highlight (close turns red) and a thin line glyph.
     */
    private JButton winButton(String name, final int kind, Runnable action, String tip) {
        JButton b = new JButton() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = Theme.g2(g);
                boolean hover = getModel().isRollover();
                if (hover) {
                    g2.setColor(kind == 2 ? new Color(0xE81123) : new Color(0xEDEFF6));
                    g2.fillRect(0, 0, getWidth(), getHeight());
                }
                g2.setColor(hover && kind == 2 ? Color.WHITE : new Color(0x3A4256));
                g2.setStroke(new java.awt.BasicStroke(1.25f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
                double cx = getWidth() / 2.0, cy = getHeight() / 2.0, s = 5.0;
                if (kind == 0) {
                    g2.draw(new Line2D.Double(cx - s, cy, cx + s, cy));
                } else if (kind == 1) {
                    boolean maximized = (frame.getExtendedState() & JFrame.MAXIMIZED_BOTH) == JFrame.MAXIMIZED_BOTH;
                    if (maximized) {
                        g2.draw(new Rectangle2D.Double(cx - s + 2, cy - s, s + 2, s + 2));
                        g2.draw(new Rectangle2D.Double(cx - s, cy - s + 2, s + 2, s + 2));
                    } else {
                        g2.draw(new Rectangle2D.Double(cx - s, cy - s, s * 2, s * 2));
                    }
                } else {
                    g2.draw(new Line2D.Double(cx - s, cy - s, cx + s, cy + s));
                    g2.draw(new Line2D.Double(cx + s, cy - s, cx - s, cy + s));
                }
                g2.dispose();
            }
        };
        b.setName(name);
        b.setToolTipText(tip);
        b.setPreferredSize(new Dimension(46, 44));
        b.setMinimumSize(new Dimension(46, 44));
        b.setMaximumSize(new Dimension(46, 44));
        b.setOpaque(false);
        b.setContentAreaFilled(false);
        b.setBorderPainted(false);
        b.setFocusPainted(false);
        b.setFocusable(false);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setAlignmentY(CENTER_ALIGNMENT);
        b.addActionListener(e -> { if (action != null) action.run(); });
        return b;
    }

    private static JComponent vline(int h) {
        JComponent c = new JComponent() {
            @Override protected void paintComponent(Graphics g) {
                g.setColor(new Color(0xE7EAF3));
                g.drawLine(0, 0, 0, getHeight());
            }
        };
        Dimension d = new Dimension(1, h);
        c.setPreferredSize(d); c.setMinimumSize(d); c.setMaximumSize(d);
        c.setAlignmentY(CENTER_ALIGNMENT);
        return c;
    }

    void setContext(String text) {
        context.setText(text == null ? "" : text);
        context.setToolTipText(text);
    }

    void setContextHtml(String html) {
        context.setText(html == null ? "" : html);
        context.setToolTipText(null);
    }

    void setOnlineState(boolean online) {
        this.online = online;
    }

    boolean isOnline() { return online; }

    /** Applies the status text (e.g. 服务在线 / 信令离线 / 会话已加密). */
    void setStatus(String text) {
        status.setText(htmlStatus(text, online));
    }

    @Override protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        g.setColor(new Color(0xEEF1F8));
        g.drawLine(0, getHeight() - 1, getWidth(), getHeight() - 1);
    }

    /** Enables drag-to-move and double-click maximize on the title bar and its labels. */
    void installDrag() {
        MouseAdapter drag = new MouseAdapter() {
            private Point pressScreen;
            private Point pressLoc;
            private boolean moved;

            @Override public void mousePressed(MouseEvent e) {
                pressScreen = e.getLocationOnScreen();
                pressLoc = frame.getLocation();
                moved = false;
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (pressScreen == null || pressLoc == null) return;
                if ((frame.getExtendedState() & JFrame.MAXIMIZED_BOTH) == JFrame.MAXIMIZED_BOTH) return;
                Point now = e.getLocationOnScreen();
                int dx = now.x - pressScreen.x, dy = now.y - pressScreen.y;
                if (Math.abs(dx) + Math.abs(dy) > 2) moved = true;
                if (moved) frame.setLocation(pressLoc.x + dx, pressLoc.y + dy);
            }
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && javax.swing.SwingUtilities.isLeftMouseButton(e)) {
                    frame.setExtendedState((frame.getExtendedState() & JFrame.MAXIMIZED_BOTH) == JFrame.MAXIMIZED_BOTH
                        ? JFrame.NORMAL : JFrame.MAXIMIZED_BOTH);
                }
            }
        };
        attach(this, drag);
    }

    private void attach(Component c, MouseAdapter drag) {
        if (c == null || c instanceof JButton) return;
        c.addMouseListener(drag);
        c.addMouseMotionListener(drag);
        if (c instanceof java.awt.Container) {
            for (Component child : ((java.awt.Container) c).getComponents()) attach(child, drag);
        }
    }
}
