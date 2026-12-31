package com.xk.remote;

import javax.imageio.ImageIO;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.util.List;

/** Official brand assets bundled in the jar: logo.png + MaShanZheng script font for 「妍宇」. */
public final class Brand {
    private Brand() {}

    private static BufferedImage logo;
    private static Font script;
    private static boolean loaded;

    private static synchronized void load() {
        if (loaded) return;
        loaded = true;
        try (InputStream in = Brand.class.getResourceAsStream("/brand/logo.png")) {
            if (in != null) logo = ImageIO.read(in);
        } catch (Exception e) { /* fall through to a drawn fallback */ }
        try (InputStream in = Brand.class.getResourceAsStream("/brand/MaShanZheng-Subset.ttf")) {
            if (in != null) script = Font.createFont(Font.TRUETYPE_FONT, in);
        } catch (Exception e) { /* fall back to a local calligraphy font */ }
        if (script == null) {
            script = new Font("KaiTi", Font.PLAIN, 24);
        } else {
            // Register with the graphics environment so StyledDocument/HTML text panes (agreement lines that
            // contain 妍宇) can resolve the "Ma Shan Zheng" font family too.
            try { java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().registerFont(script); } catch (Throwable ignore) { }
        }
    }

    public static Image logo() {
        load();
        if (logo != null) return logo;
        BufferedImage img = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        Theme.fillRound(g, 4, 4, 120, 120, 28, Theme.mainGrad(4, 4, 124, 124));
        g.setColor(Color.WHITE);
        g.setFont(bold(64));
        g.drawString("妍", 26, 90);
        g.dispose();
        return img;
    }

    /** Icon sizes used for windows, taskbar buttons, Alt-Tab and dialogs. */
    public static final int[] ICON_SIZES = { 16, 20, 24, 32, 48, 64, 128, 256 };
    private static List<BufferedImage> iconImages;

    /** Multi-resolution official logo list for JFrame/JDialog.setIconImages (16..256 px). */
    public static synchronized java.util.List<BufferedImage> iconImages() {
        if (iconImages == null) {
            java.util.List<BufferedImage> list = new java.util.ArrayList<>();
            for (int s : ICON_SIZES) list.add(image(s));
            iconImages = java.util.Collections.unmodifiableList(list);
        }
        return iconImages;
    }

    public static BufferedImage image(int size) {
        Image src = logo();
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(src, 0, 0, size, size, null);
        g.dispose();
        return out;
    }

    public static Font scriptFont(float size) {
        load();
        return script.deriveFont(Font.PLAIN, size);
    }

    public static Font bold(float size) { return new Font("Microsoft YaHei UI", Font.BOLD, Math.round(size)); }

    /** Brand wordmark: all four characters 「妍宇远程」 in the Ma Shan Zheng calligraphy font. */
    public static JComponent wordmark(float scriptSize, float ignoredSansSize, Color ink, Color ignoredSansColor) {
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.X_AXIS));
        JLabel a = new JLabel("妍宇远程");
        a.setFont(scriptFont(scriptSize));
        a.setForeground(ink);
        p.add(a);
        p.setAlignmentX(JComponent.LEFT_ALIGNMENT);
        return p;
    }

    /** Any sentence that contains the brand name is rendered entirely in the calligraphy font. */
    public static JLabel brandLabel(String text, float size, Color color) {
        JLabel l = new JLabel(text == null ? "" : text);
        l.setFont(scriptFont(size));
        l.setForeground(color);
        return l;
    }

    /** JOptionPane-friendly multiline text, fully in the calligraphy font, for dialogs mentioning 妍宇. */
    public static JLabel dialogLabel(String text, float size) {
        String html = (text == null ? "" : text)
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\n", "<br>");
        JLabel l = new JLabel("<html>" + html + "</html>");
        l.setFont(scriptFont(size));
        l.setForeground(new Color(0x1B1F2A));
        return l;
    }
}
