package com.xk.remote;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.LinearGradientPaint;
import java.awt.Paint;
import java.awt.RenderingHints;
import java.awt.geom.Point2D;
import java.awt.geom.RoundRectangle2D;
import java.net.URI;
import java.util.Locale;

/** Shared visual tokens for the YanYu Remote desktop UI (light theme, purple/blue accent). */
public final class Theme {
    private Theme() {}

    public static final String VERSION = "1.7.56";

    // ---- design tokens (design/tokens.json · light) ----
    public static final Color BG = new Color(0xF6F7FB);
    public static final Color BG2 = new Color(0xEEF1F8);
    public static final Color WHITE = Color.WHITE;
    public static final Color INK = new Color(0x171B26);
    public static final Color INK2 = new Color(0x3E4759);
    public static final Color MUTED = new Color(0x667085);
    /** Decorative only (never for information text); token name FAINT. */
    public static final Color MUTED2 = new Color(0x8A94A6);
    public static final Color FAINT = new Color(0x8A94A6);
    public static final Color LINE = new Color(0xE4E8F0);
    public static final Color LINE2 = new Color(0xEEF1F6);
    public static final Color LINE_STRONG = new Color(0xD3D9E5);
    public static final Color PURPLE = new Color(0x5B4BD7);
    public static final Color PRIMARY_HOVER = new Color(0x4D3FC4);
    public static final Color PRIMARY_PRESSED = new Color(0x4235AE);
    public static final Color PRIMARY_SOFT = new Color(0xEEECFF);
    public static final Color PRIMARY_SOFT2 = new Color(0xE2DEFF);
    public static final Color BLUE = new Color(0x2F66D9);
    public static final Color BLUE_SOFT = new Color(0xEAF1FF);
    public static final Color CORAL = new Color(0xFF7A6B);
    public static final Color GREEN = new Color(0x0B7F50);
    public static final Color GREEN_DARK = new Color(0x0B7F50);
    public static final Color GREEN_SOFT = new Color(0xE7F6EE);
    public static final Color RED = new Color(0xB42318);
    public static final Color RED_SOFT = new Color(0xFDEDEA);
    public static final Color AMBER = new Color(0xB45309);
    public static final Color AMBER_SOFT = new Color(0xFFF4DC);
    public static final Color INFO = new Color(0x2459C4);
    public static final Color INFO_SOFT = new Color(0xEAF1FF);
    public static final Color DARK = new Color(0x0E121C);
    public static final Color SIDEBAR = new Color(0xFBFBFF);
    public static final Color SURFACE2 = new Color(0xF8F9FC);
    public static final Color SURFACE3 = new Color(0xF1F3F8);

    // ---- semantic type scale (pt; min information size 9pt ≈ 12px @96dpi) ----
    public static final float FS_CAPTION = 9f;
    public static final float FS_BODY_SM = 9.75f;
    public static final float FS_BODY = 10.5f;
    public static final float FS_TITLE = 12f;
    public static final float FS_H3 = 13.5f;
    public static final float FS_H2 = 16.5f;
    public static final float FS_H1 = 21f;

    public static LinearGradientPaint grad(float x1, float y1, float x2, float y2, Color a, Color b) {
        return new LinearGradientPaint(new Point2D.Float(x1, y1), new Point2D.Float(x2, y2),
            new float[] { 0f, 1f }, new Color[] { a, b });
    }

    public static LinearGradientPaint mainGrad(float x1, float y1, float x2, float y2) {
        return grad(x1, y1, x2, y2, PURPLE, BLUE);
    }

    public static Color alpha(Color c, int a) {
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), Math.max(0, Math.min(255, a)));
    }

    public static Graphics2D g2(Graphics g) {
        Graphics2D x = (Graphics2D) g.create();
        x.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        x.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        x.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        x.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        x.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        return x;
    }

    public static void fillRound(Graphics2D g, double x, double y, double w, double h, double r, Paint p) {
        g.setPaint(p);
        g.fill(new RoundRectangle2D.Double(x, y, w, h, r * 2, r * 2));
    }

    public static void fillRound(Graphics2D g, double x, double y, double w, double h, double r, Color c) {
        g.setColor(c);
        g.fill(new RoundRectangle2D.Double(x, y, w, h, r * 2, r * 2));
    }

    public static void strokeRound(Graphics2D g, double x, double y, double w, double h, double r, Color c) {
        g.setColor(c);
        g.setStroke(new java.awt.BasicStroke(1f));
        g.draw(new RoundRectangle2D.Double(x + .5, y + .5, w - 1, h - 1, r * 2, r * 2));
    }

    public static Font ui(float size) { return new Font("Microsoft YaHei UI", Font.PLAIN, Math.round(size)); }
    public static Font bold(float size) { return new Font("Microsoft YaHei UI", Font.BOLD, Math.round(size)); }
    public static Font semi(float size) { return new Font("Microsoft YaHei UI", Font.BOLD, Math.round(size)); }
    public static Font num(float size) { return new Font("Segoe UI", Font.BOLD, Math.round(size)); }
    public static Font mono(float size) { return new Font("Consolas", Font.PLAIN, Math.round(size)); }

    /** Host part of a URL for the compact "服务器" rows. */
    public static String hostOf(String url) {
        if (url == null || url.trim().isEmpty()) return "";
        String u = url.trim();
        try {
            URI uri = URI.create(u.contains("://") ? u : "https://" + u);
            String host = uri.getHost();
            if (host == null) return u;
            int port = uri.getPort();
            return port > 0 && port != 443 && port != 80 ? host + ":" + port : host;
        } catch (Exception e) {
            return u.replaceFirst("^[a-zA-Z]+://", "").replaceAll("/+$", "");
        }
    }

    /** Normalizes a user supplied server base URL; returns null when it is not a valid http(s) URL. */
    public static String normalizeBase(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (s.isEmpty()) return null;
        if (!s.matches("(?i)^https?://.*")) s = "https://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        try {
            URI uri = URI.create(s);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return null;
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return null;
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) return null;
            return uri.toString();
        } catch (Exception e) {
            return null;
        }
    }

    public static String ellipsis(String s, FontMetrics fm, int maxWidth) {
        if (s == null) return "";
        if (maxWidth <= 0 || fm.stringWidth(s) <= maxWidth) return s;
        String dots = "…";
        int end = s.length();
        while (end > 0 && fm.stringWidth(s.substring(0, end) + dots) > maxWidth) end--;
        return s.substring(0, end) + dots;
    }

    public static String fmt(String pattern, Object... args) { return String.format(Locale.ROOT, pattern, args); }
}
