package com.xk.remote;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RadialGradientPaint;
import java.awt.geom.Ellipse2D;

/** Left-hand brand panel shared by the login and register pages. */
final class AuthHero extends JPanel {
    AuthHero() {
        super(new BorderLayout());
        setOpaque(false);
        setPreferredSize(new Dimension(510, 10));
        setMinimumSize(new Dimension(510, 10));
        setMaximumSize(new Dimension(510, Integer.MAX_VALUE));

        JPanel c = new JPanel();
        c.setOpaque(false);
        c.setLayout(new BoxLayout(c, BoxLayout.Y_AXIS));
        c.setBorder(new EmptyBorder(32, 40, 26, 36));

        JPanel brand = new JPanel();
        brand.setOpaque(false);
        brand.setLayout(new BoxLayout(brand, BoxLayout.X_AXIS));
        brand.setAlignmentX(LEFT_ALIGNMENT);
        JLabel logo = new JLabel(new javax.swing.ImageIcon(Brand.image(46)));
        brand.add(logo);
        brand.add(Box.createHorizontalStrut(12));
        JPanel names = new JPanel();
        names.setOpaque(false);
        names.setLayout(new BoxLayout(names, BoxLayout.Y_AXIS));
        JPanel wm = new JPanel();
        wm.setOpaque(false);
        wm.setLayout(new BoxLayout(wm, BoxLayout.X_AXIS));
        wm.add(Brand.wordmark(29f, 19f, Theme.INK, new Color(0x2A2E4A)));
        wm.setAlignmentX(LEFT_ALIGNMENT);
        names.add(wm);
        JLabel en = Ui.label("YanYu Remote", Theme.bold(9.5f), new Color(0x8A93A6));
        en.setAlignmentX(LEFT_ALIGNMENT);
        names.add(Box.createVerticalStrut(3));
        names.add(en);
        brand.add(names);
        brand.add(Box.createHorizontalGlue());
        Ui.Pill ver = Ui.Pill.white("v2.0 全新界面");
        brand.add(ver);
        brand.setMaximumSize(new Dimension(Integer.MAX_VALUE, 52));
        c.add(brand);

        c.add(Box.createVerticalStrut(26));
        JLabel l1 = Ui.label("远程，", Theme.bold(33f), Theme.INK);
        l1.setAlignmentX(LEFT_ALIGNMENT);
        c.add(l1);
        c.add(Box.createVerticalStrut(1));
        Ui.GradientText l2 = new Ui.GradientText("让距离消失。", Theme.bold(34f), Theme.PURPLE, new Color(0x3F7BFF));
        l2.setAlignmentX(LEFT_ALIGNMENT);
        l2.setPreferredSize(new Dimension(360, 48));
        l2.setMaximumSize(new Dimension(380, 48));
        c.add(l2);
        c.add(Box.createVerticalStrut(10));
        JLabel sub = Ui.label("轻松连接每一台设备", Theme.ui(12.5f), new Color(0x7C86A0));
        sub.setAlignmentX(LEFT_ALIGNMENT);
        c.add(sub);

        c.add(Box.createVerticalStrut(24));
        c.add(feature("users", "局域网优先 · P2P 直连 · 中继兜底"));
        c.add(Box.createVerticalStrut(9));
        c.add(feature("video", "H.264 硬件编码 · 最高 4K 120 帧"));
        c.add(Box.createVerticalStrut(9));
        c.add(feature("speaker", "被控端静音 · 控制端有声"));
        c.add(Box.createVerticalStrut(9));
        c.add(feature("shield", "设备绑定账号 · 配对码校验"));

        c.add(Box.createVerticalGlue());

        JPanel foot = new JPanel();
        foot.setOpaque(false);
        foot.setLayout(new BoxLayout(foot, BoxLayout.X_AXIS));
        foot.setAlignmentX(LEFT_ALIGNMENT);
        JPanel line = new JPanel() {
            @Override protected void paintComponent(Graphics g) { g.setColor(new Color(0xBFC6DA)); g.drawLine(0, getHeight() / 2, getWidth(), getHeight() / 2); }
        };
        line.setOpaque(false);
        line.setPreferredSize(new Dimension(22, 12));
        line.setMaximumSize(new Dimension(22, 12));
        foot.add(line);
        foot.add(Box.createHorizontalStrut(8));
        foot.add(Ui.label("安全 · 轻快 · 属于你的远程连接", Theme.ui(10.5f), new Color(0x8E97AC)));
        foot.setMaximumSize(new Dimension(Integer.MAX_VALUE, 18));
        c.add(foot);

        add(c, BorderLayout.CENTER);
    }

    private static JPanel feature(String icon, String text) {
        return new Ui.FeatureRow(icon, text);
    }

    @Override protected void paintComponent(Graphics g) {
        Graphics2D g2 = Theme.g2(g);
        int w = getWidth(), h = getHeight();
        g2.setPaint(Theme.grad(0, 0, w, h, new Color(0xF2EFFF), new Color(0xE7F2FF)));
        g2.fillRect(0, 0, w, h);
        // mid blue-ish wash
        g2.setPaint(new java.awt.LinearGradientPaint(0, 0, 0, h, new float[] { 0f, .45f, 1f },
            new Color[] { new Color(0xF2EFFF), new Color(0xECEDFF), new Color(0xE7F2FF) }));
        g2.fillRect(0, 0, w, h);
        // glows
        g2.setPaint(new RadialGradientPaint(w - 60, -30, 330f, new float[] { 0f, 1f },
            new Color[] { new Color(108, 92, 231, 52), new Color(108, 92, 231, 0) }));
        g2.fill(new Ellipse2D.Double(w - 390, -360, 660, 660));
        g2.setPaint(new RadialGradientPaint(-40, h + 40, 320f, new float[] { 0f, 1f },
            new Color[] { new Color(74, 125, 255, 50), new Color(74, 125, 255, 0) }));
        g2.fill(new Ellipse2D.Double(-360, h - 280, 640, 640));
        // concentric rings
        g2.setColor(new Color(108, 92, 231, 24));
        for (int d : new int[] { 320, 240, 160 }) {
            double cx = w - 105, cy = 170;
            g2.draw(new Ellipse2D.Double(cx - d / 2.0, cy - d / 2.0, d, d));
        }
        // dotted texture with a soft diagonal fade
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                int a = (int) (30 * (1f - (x + y) / 15f));
                if (a <= 2) continue;
                g2.setColor(new Color(108, 92, 231, a));
                g2.fillOval(w - 98 + x * 16, h - 186 + y * 16, 3, 3);
            }
        }
        g2.dispose();
    }
}
