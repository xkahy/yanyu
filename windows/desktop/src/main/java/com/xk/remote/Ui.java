package com.xk.remote;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonModel;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.SwingConstants;
import javax.swing.border.EmptyBorder;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.LinearGradientPaint;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;

/** Reusable Swing widgets painted in the light YanYu visual language. */
public final class Ui {
    private Ui() {}

    // ------------------------------------------------------------------ labels

    public static JLabel label(String text, Font font, Color color) {
        JLabel l = new JLabel(text == null ? "" : text);
        l.setFont(font);
        l.setForeground(color);
        return l;
    }

    public static JLabel icon(String name, int size, Color color) {
        JLabel l = new JLabel(IconFactory.icon(name, size, color));
        return l;
    }

    public static JPanel hbox(JComponent... items) {
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.X_AXIS));
        for (int i = 0; i < items.length; i++) {
            if (i > 0) p.add(Box.createHorizontalStrut(6));
            p.add(items[i]);
        }
        return p;
    }

    public static JPanel vbox(JComponent... items) {
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        for (int i = 0; i < items.length; i++) {
            if (i > 0) p.add(Box.createVerticalStrut(6));
            p.add(items[i]);
        }
        return p;
    }

    /** Small rounded icon tile used in card headers. */
    public static final class IconBadge extends JComponent {
        private final String icon;
        private final int size;
        private final int iconSize;
        private final Color bg;
        private final Color fg;
        private final boolean gradient;

        public IconBadge(String icon, int size, Color bg, Color fg) { this(icon, size, iconSizeFor(size), bg, fg, false); }
        public IconBadge(String icon, int size, int iconSize, Color bg, Color fg, boolean gradient) {
            this.icon = icon; this.size = size; this.iconSize = iconSize; this.bg = bg; this.fg = fg; this.gradient = gradient;
            setOpaque(false);
            Dimension d = new Dimension(size, size);
            setPreferredSize(d); setMinimumSize(d); setMaximumSize(d);
        }
        private static int iconSizeFor(int size) { return Math.max(14, Math.round(size * 0.56f)); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            if (gradient) Theme.fillRound(g2, 0, 0, getWidth(), getHeight(), getHeight() / 2.0, Theme.mainGrad(0, 0, getWidth(), getHeight()));
            else Theme.fillRound(g2, 0, 0, getWidth(), getHeight(), getHeight() * 0.30, bg);
            IconFactory.icon(icon, iconSize, fg).paintIcon(this, g2, (getWidth() - iconSize) / 2, (getHeight() - iconSize) / 2);
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------ card

    public static class Card extends JPanel {
        private int radius = 20;
        private Color bg = Color.WHITE;
        private boolean border = true;

        public Card() { this(new BorderLayout()); }
        public Card(java.awt.LayoutManager lm) {
            super(lm);
            setOpaque(false);
        }
        public Card padding(int top, int left, int bottom, int right) {
            setBorder(new EmptyBorder(top, left, bottom, right));
            return this;
        }
        public void setRadius(int r) { radius = r; }
        public void setCardBg(Color c) { bg = c; }
        public void setShowBorder(boolean b) { border = b; }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            // soft inner shadow strip + white rounded card
            Theme.fillRound(g2, 2, 3, w - 4, h - 5, radius, Theme.alpha(new Color(0x46508C), 7));
            Theme.fillRound(g2, 0, 0, w - 2, h - 4, radius, bg);
            if (border) Theme.strokeRound(g2, 0.5, 0.5, w - 3, h - 5, radius, Theme.alpha(new Color(0xE7EAF3), 200));
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------ buttons

    public enum BtnStyle { PRIMARY, SOFT, WHITE, GHOST, ICON, LINK, LINK_MUTED, DARK, DARK_ACTIVE, DARK_GREEN, DARK_DANGER, DANGER }

    public static class FlatButton extends JButton {
        private final BtnStyle style;
        private int radius = 13;
        private Color fg = Color.WHITE;
        private int padX = 18, padY = 12;
        private Icon rightIcon;
        private boolean focusRing = false;

        public FlatButton(String text, BtnStyle style, Icon icon, boolean iconRight) {
            super(text == null ? "" : text);
            this.style = style;
            this.fg = fgFor(style); // FIX: paintComponent resets foreground from this field; without this soft/white/link buttons drew white text on white
            this.rightIcon = iconRight ? icon : null;
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setForeground(fg);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setRolloverEnabled(true);
            setBorder(new EmptyBorder(padY, padX, padY, padX));
            setHorizontalAlignment(SwingConstants.CENTER);
            if (icon != null) {
                setIcon(icon);
                setIconTextGap(6);
                setHorizontalTextPosition(iconRight ? SwingConstants.RIGHT : SwingConstants.LEFT);
            }
        }

        private static Color fgFor(BtnStyle s) {
            switch (s) {
                case PRIMARY: case DARK_ACTIVE: return Color.WHITE;
                case SOFT: case WHITE: case LINK: return new Color(0x4F58E5);
                case DANGER: return Theme.RED;
                case LINK_MUTED: case GHOST: case ICON: return Theme.MUTED;
                case DARK: return new Color(0xE9EDF7);
                case DARK_GREEN: return new Color(0xD9F8EA);
                case DARK_DANGER: return new Color(0xFF9E93);
                default: return Theme.INK2;
            }
        }

        public FlatButton font(float size) { setFont(Theme.bold(size)); return this; }
        public FlatButton semibold(boolean b) { if (!b) setFont(getFont().deriveFont(Font.PLAIN)); return this; }
        public FlatButton padding(int px, int py) { padX = px; padY = py; setBorder(new EmptyBorder(padY, padX, padY, padX)); return this; }
        public FlatButton radius(int r) { this.radius = r; return this; }
        public FlatButton fg(Color c) { this.fg = c; return this; }
        public FlatButton gap(int g) { setIconTextGap(g); return this; }
        public FlatButton focusRing() { this.focusRing = true; return this; }
        public FlatButton swapIcon(Icon icon, boolean right) {
            setIcon(icon); setIconTextGap(icon == null ? 0 : 6);
            setHorizontalTextPosition(right ? SwingConstants.RIGHT : SwingConstants.LEFT);
            return this;
        }
        public FlatButton noFocus() { setFocusable(false); return this; }

        // ---- contrast self-report used by --ui-smoke (WCAG ratio of text color vs. effective button background) ----

        private static double lin(int v) {
            double c = v / 255.0;
            return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
        }
        private static double lum(Color c) {
            if (c == null) return 1.0;
            return 0.2126 * lin(c.getRed()) + 0.7152 * lin(c.getGreen()) + 0.0722 * lin(c.getBlue());
        }
        private static double ratio(Color a, Color b) {
            double la = lum(a), lb = lum(b);
            return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
        }
        private static Color composite(Color top, Color bottom) {
            double a = top.getAlpha() / 255.0;
            return new Color((int) Math.round(top.getRed() * a + bottom.getRed() * (1 - a)),
                (int) Math.round(top.getGreen() * a + bottom.getGreen() * (1 - a)),
                (int) Math.round(top.getBlue() * a + bottom.getBlue() * (1 - a)));
        }
        /** Minimum contrast ratio against the background(s) this style actually paints. */
        public double contrastRatioForTest() {
            Color ink = fg;
            switch (style) {
                case PRIMARY:
                    return Math.min(ratio(ink, Theme.PURPLE), ratio(ink, Theme.BLUE));
                case SOFT: case DANGER:
                    return ratio(ink, Color.WHITE);
                case WHITE: // WHITE style paints Theme.INK2 regardless of the fg field
                    return ratio(Theme.INK2, Color.WHITE);
                case LINK:
                    return ratio(ink, new Color(0xFAFBFF));
                case LINK_MUTED: case GHOST: case ICON:
                    return ratio(ink, new Color(0xFBFCFE));
                case DARK_ACTIVE:
                    return Math.min(ratio(ink, Theme.PURPLE), ratio(ink, Theme.BLUE));
                case DARK: {
                    Color bg = composite(new Color(255, 255, 255, 16), Theme.DARK);
                    return ratio(ink, bg);
                }
                case DARK_GREEN: {
                    Color bg = composite(new Color(53, 214, 154, 24), Theme.DARK);
                    return ratio(ink, bg);
                }
                case DARK_DANGER: {
                    Color bg = composite(new Color(255, 104, 92, 28), Theme.DARK);
                    return ratio(ink, bg);
                }
                default:
                    return ratio(ink, Color.WHITE);
            }
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            ButtonModel m = getModel();
            boolean pressed = m.isPressed(), hover = m.isRollover() && isEnabled();
            switch (style) {
                case PRIMARY: {
                    // Design system: in-app primary buttons are SOLID primary (gradient only for logo/login hero).
                    if (!isEnabled()) Theme.fillRound(g2, 0, 0, w, h, radius, new Color(0xC9CFEB));
                    else {
                        Color bg = pressed ? Theme.PRIMARY_PRESSED : (hover ? Theme.PRIMARY_HOVER : Theme.PURPLE);
                        Theme.fillRound(g2, 0, 0, w, h, radius, bg);
                    }
                    setForeground(isEnabled() ? Color.WHITE : new Color(0xF4F5FF));
                    break;
                }
                case SOFT: case DANGER: {
                    Color bg = style == BtnStyle.DANGER ? (hover ? new Color(0xFFF2F0) : Color.WHITE) : (pressed ? new Color(0xEEF0F8) : (hover ? new Color(0xF7F8FD) : Color.WHITE));
                    Theme.fillRound(g2, 0, 0, w, h, radius, bg);
                    Theme.strokeRound(g2, 0.5, 0.5, w - 1, h - 1, radius, style == BtnStyle.DANGER ? new Color(0xFFD9D4) : Theme.LINE2);
                    setForeground(fg);
                    break;
                }
                case WHITE: {
                    Theme.fillRound(g2, 0, 0, w, h, radius, hover ? new Color(0xF8F9FE) : Color.WHITE);
                    Theme.strokeRound(g2, 0.5, 0.5, w - 1, h - 1, radius, Theme.LINE2);
                    setForeground(Theme.INK2);
                    break;
                }
                case GHOST: {
                    if (hover) Theme.fillRound(g2, 0, 0, w, h, radius, new Color(0xF2F4FA));
                    setForeground(fg);
                    break;
                }
                case ICON: {
                    if (hover) Theme.fillRound(g2, 0, 0, w, h, radius, new Color(0xF1F3FA));
                    setForeground(fg);
                    break;
                }
                case LINK: case LINK_MUTED: {
                    setForeground(hover ? (style == BtnStyle.LINK ? new Color(0x3E46CC) : new Color(0x6A7386)) : fg);
                    break;
                }
                case DARK: case DARK_ACTIVE: case DARK_GREEN: case DARK_DANGER: {
                    if (style == BtnStyle.DARK_ACTIVE) {
                        Theme.fillRound(g2, 0, 0, w, h, radius, Theme.mainGrad(0, 0, w, h));
                    } else if (style == BtnStyle.DARK_GREEN) {
                        Theme.fillRound(g2, 0, 0, w, h, radius, new Color(53, 214, 154, hover ? 32 : 24));
                        g2.setColor(new Color(53, 214, 154, 46)); g2.setStroke(new BasicStroke(1f));
                        g2.draw(new RoundRectangle2D.Double(.5, .5, w - 1, h - 1, radius * 2, radius * 2));
                    } else if (style == BtnStyle.DARK_DANGER) {
                        Theme.fillRound(g2, 0, 0, w, h, radius, new Color(255, 104, 92, hover ? 42 : 28));
                        g2.setColor(new Color(255, 130, 118, 60)); g2.setStroke(new BasicStroke(1f));
                        g2.draw(new RoundRectangle2D.Double(.5, .5, w - 1, h - 1, radius * 2, radius * 2));
                    } else {
                        Theme.fillRound(g2, 0, 0, w, h, radius, new Color(255, 255, 255, hover ? 26 : 16));
                        g2.setColor(new Color(255, 255, 255, 34)); g2.setStroke(new BasicStroke(1f));
                        g2.draw(new RoundRectangle2D.Double(.5, .5, w - 1, h - 1, radius * 2, radius * 2));
                    }
                    setForeground(isEnabled() ? fgFor(style) : new Color(0x9AA3B6));
                    break;
                }
                default: break;
            }
            g2.dispose();
            super.paintComponent(g);
            if (focusRing && isFocusOwner()) {
                Graphics2D f = Theme.g2(g);
                f.setColor(Theme.alpha(Theme.PURPLE, 90));
                f.setStroke(new BasicStroke(1.5f));
                f.draw(new RoundRectangle2D.Double(1.5, 1.5, w - 3, h - 3, radius * 2, radius * 2));
                f.dispose();
            }
        }
    }

    public static FlatButton primary(String text, String iconName) {
        Icon ic = iconName == null ? null : IconFactory.icon(iconName, 16, Color.WHITE);
        return new FlatButton(text, BtnStyle.PRIMARY, ic, iconName != null).font(14f).padding(18, 13).radius(14).focusRing();
    }

    public static FlatButton soft(String text, String iconName) {
        Icon ic = iconName == null ? null : IconFactory.icon(iconName, 14, new Color(0x5A63D9));
        return new FlatButton(text, BtnStyle.SOFT, ic, false).font(11.5f).padding(12, 8).radius(11).focusRing();
    }

    public static FlatButton white(String text, String iconName, int iconSize) {
        Icon ic = iconName == null ? null : IconFactory.icon(iconName, iconSize, new Color(0x6F788D));
        return new FlatButton(text, BtnStyle.WHITE, ic, false).font(11f).padding(8, 6).radius(10);
    }

    public static FlatButton iconBtn(String iconName, int iconSize, Color color) {
        FlatButton b = new FlatButton("", BtnStyle.ICON, IconFactory.icon(iconName, iconSize, color), false);
        b.setBorder(new EmptyBorder(3, 3, 3, 3));
        b.setToolTipText(null);
        return b;
    }

    public static FlatButton link(String text) {
        return new FlatButton(text, BtnStyle.LINK, null, false).font(11.5f).padding(2, 1);
    }

    public static FlatButton linkMuted(String text) {
        return new FlatButton(text, BtnStyle.LINK_MUTED, null, false).font(11f).padding(2, 1);
    }

    // ------------------------------------------------------------------ toggle switch

    public static final class Switch extends JToggleButton {
        public Switch() {
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setFocusable(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setPreferredSize(new Dimension(42, 25));
            setMinimumSize(new Dimension(42, 25));
            setMaximumSize(new Dimension(42, 25));
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            int trackH = Math.min(24, h - 1), y = (h - trackH) / 2;
            double r = trackH / 2.0;
            if (isSelected() && isEnabled()) {
                Theme.fillRound(g2, 0, y, w, trackH, r, Theme.grad(0, y, w, y + trackH, Theme.PURPLE, Theme.BLUE));
            } else {
                Theme.fillRound(g2, 0, y, w, trackH, r, isEnabled() ? new Color(0xDCE1EE) : new Color(0xE8EBF3));
            }
            int knob = trackH - 6;
            int kx = isSelected() ? w - knob - 3 : 3;
            int ky = y + 3;
            g2.setColor(new Color(40, 50, 100, 28));
            g2.fillOval(kx, ky + 1, knob, knob);
            g2.setColor(Color.WHITE);
            g2.fillOval(kx, ky, knob, knob);
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------ checkbox

    public static final class CheckBox extends JToggleButton {
        private final Color textColor;
        private final float fontSize;

        public CheckBox(String text, boolean selected, float fontSize, Color textColor) {
            super(text, selected);
            this.textColor = textColor;
            this.fontSize = fontSize;
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setFont(Theme.ui(fontSize));
            setBorder(new EmptyBorder(2, 0, 2, 0));
        }

        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(getFont());
            return new Dimension(20 + 6 + fm.stringWidth(getText()), Math.max(22, fm.getHeight() + 4));
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int box = 17, y = (getHeight() - box) / 2 + 1;
            if (isSelected()) {
                Theme.fillRound(g2, 0, y, box, box, 5, Theme.mainGrad(0, y, box, y + box));
            } else {
                Theme.fillRound(g2, 0, y, box, box, 5, Color.WHITE);
                Theme.strokeRound(g2, 0.5, y + 0.5, box - 1, box - 1, 5, new Color(0xCDD4E3));
            }
            if (isSelected()) {
                g2.setColor(Color.WHITE);
                g2.setStroke(new BasicStroke(1.9f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                Path2D.Double p = new Path2D.Double();
                p.moveTo(4.0, y + 8.6); p.lineTo(7.2, y + 11.6); p.lineTo(12.8, y + 5.4);
                g2.draw(p);
            }
            g2.setFont(getFont()); // callers may set a brand/calligraphy font (e.g. agreement checkbox containing 妍宇)
            g2.setColor(textColor);
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(getText(), box + 6, (getHeight() - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------ pill tag

    public static final class Pill extends JComponent {
        private final String text;
        private final Color bg, fg, dot;
        private final boolean dotRing;
        private final float fontSize;

        public Pill(String text, Color bg, Color fg, Color dot, float fontSize) {
            this.text = text == null ? "" : text; this.bg = bg; this.fg = fg; this.dot = dot; this.fontSize = fontSize;
            this.dotRing = dot != null;
            setOpaque(false);
            setFont(Theme.bold(fontSize));
        }

        public static Pill online(String text) { return new Pill(text, new Color(0xE9F9F1), Theme.GREEN_DARK, Theme.GREEN, 10f); }
        public static Pill purple(String text) { return new Pill(text, new Color(0xEFECFF), new Color(0x5D5CE6), null, 10f); }
        public static Pill coral(String text) { return new Pill(text, new Color(0xFFF0ED), new Color(0xC95C4D), null, 10f); }
        public static Pill gray(String text) { return new Pill(text, new Color(0xF1F3F9), new Color(0x7C869C), null, 10f); }
        public static Pill amber(String text) { return new Pill(text, new Color(0xFFF6E6), new Color(0xB77A1E), null, 10f); }
        public static Pill white(String text) { return new Pill(text, new Color(255, 255, 255, 180), new Color(0x66708A), Theme.CORAL, 10f); }
        public static Pill green(String text) { return new Pill(text, new Color(0xE9F9F1), Theme.GREEN_DARK, null, 10f); }

        public void setText(String ignored) { /* immutable text; callers replace the component when the label changes */ }
        public String text() { return text; }
        public void setFontSize(float s) { }

        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Theme.bold(fontSize));
            int w = 18 + (dot != null ? 11 : 0) + fm.stringWidth(text);
            int h = Math.max(22, fm.getHeight() + 8);
            return new Dimension(w, h);
        }

        @Override public Dimension getMinimumSize() { return getPreferredSize(); }
        @Override public Dimension getMaximumSize() { return getPreferredSize(); }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            Theme.fillRound(g2, 0, 0, w, h, h / 2.0, bg);
            int tx = 9;
            if (dot != null) {
                if (dotRing) {
                    g2.setColor(Theme.alpha(dot, 34)); g2.fillOval(tx - 3, h / 2 - 5, 10, 10);
                }
                g2.setColor(dot); g2.fillOval(tx, h / 2 - 2, 5, 5);
                tx += 11;
            }
            g2.setFont(Theme.bold(fontSize));
            g2.setColor(fg);
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(text, tx, (h - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }
    }

    /** Mutable rich pill that supports cheap live text/color updates. */
    public static final class StatePill extends JComponent {
        private String text;
        private Color bg, fg, dot;
        private final float fontSize;

        public StatePill(String text, Color bg, Color fg, Color dot, float fontSize) {
            this.text = text; this.bg = bg; this.fg = fg; this.dot = dot; this.fontSize = fontSize;
            setOpaque(false);
        }
        public void set(String text, Color bg, Color fg, Color dot) {
            this.text = text == null ? "" : text; this.bg = bg; this.fg = fg; this.dot = dot;
            revalidate(); repaint();
        }
        public String text() { return text; }
        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Theme.bold(fontSize));
            return new Dimension(18 + (dot != null ? 11 : 0) + fm.stringWidth(text), Math.max(22, fm.getHeight() + 8));
        }
        @Override public Dimension getMaximumSize() { return getPreferredSize(); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            Theme.fillRound(g2, 0, 0, w, h, h / 2.0, bg);
            int tx = 9;
            if (dot != null) { g2.setColor(dot); g2.fillOval(tx, h / 2 - 2, 5, 5); tx += 11; }
            g2.setFont(Theme.bold(fontSize));
            g2.setColor(fg);
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(text, tx, (h - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------ inputs

    public static class PlaceholderTextField extends JTextField {
        private String placeholder = "";
        public PlaceholderTextField() { init(); }
        private void init() {
            setOpaque(false);
            setBorder(BorderFactory.createEmptyBorder());
            setFont(Theme.ui(12.5f));
            setForeground(Theme.INK);
            setCaretColor(Theme.PURPLE);
            setSelectionColor(new Color(0xDCD8FF));
            setSelectedTextColor(Theme.INK);
        }
        public void setPlaceholder(String p) { this.placeholder = p == null ? "" : p; repaint(); }
        public String getPlaceholder() { return placeholder; }
        protected boolean isEmptyForPlaceholder() { return getText() == null || getText().isEmpty(); }
        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if (isEmptyForPlaceholder() && !placeholder.isEmpty()) {
                Graphics2D g2 = Theme.g2(g);
                g2.setFont(getFont());
                g2.setColor(new Color(0xA9B0C2));
                FontMetrics fm = g2.getFontMetrics();
                int y = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
                g2.drawString(placeholder, 0, y);
                g2.dispose();
            }
        }
    }

    public static final class PlaceholderPasswordField extends JPasswordField {
        private String placeholder = "";
        public PlaceholderPasswordField() {
            setOpaque(false);
            setBorder(BorderFactory.createEmptyBorder());
            setFont(Theme.ui(12.5f));
            setForeground(Theme.INK);
            setCaretColor(Theme.PURPLE);
            setSelectionColor(new Color(0xDCD8FF));
            setSelectedTextColor(Theme.INK);
            setEchoChar('●');
        }
        public void setPlaceholder(String p) { this.placeholder = p == null ? "" : p; repaint(); }
        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if ((getPassword() == null || getPassword().length == 0) && !placeholder.isEmpty()) {
                Graphics2D g2 = Theme.g2(g);
                g2.setFont(getFont());
                g2.setColor(new Color(0xA9B0C2));
                FontMetrics fm = g2.getFontMetrics();
                int y = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
                g2.drawString(placeholder, 0, y);
                g2.dispose();
            }
        }
    }

    /** Rounded white input with a leading icon and optional password visibility toggle. */
    public static final class InputBox extends JPanel {
        private final JTextField field;
        private final boolean focused;
        private boolean isFocused;
        private FlatButton eye;

        private InputBox(JTextField field, String iconName, boolean passwordToggle) {
            super(new BorderLayout(8, 0));
            this.field = field;
            this.focused = false;
            setOpaque(false);
            setBorder(new EmptyBorder(0, 11, 0, 5));
            setAlignmentX(JComponent.LEFT_ALIGNMENT);
            if (iconName != null) add(icon(iconName, 17, Theme.MUTED), BorderLayout.WEST);
            add(field, BorderLayout.CENTER);
            field.addFocusListener(new FocusAdapter() {
                @Override public void focusGained(FocusEvent e) { isFocused = true; repaint(); }
                @Override public void focusLost(FocusEvent e) { isFocused = false; repaint(); }
            });
            if (passwordToggle && field instanceof JPasswordField) {
                JPasswordField pf = (JPasswordField) field;
                eye = iconBtn("eye", 17, Theme.MUTED);
                eye.setFocusable(false);
                eye.setToolTipText("显示或隐藏密码");
                eye.setName("passwordEye");
                eye.addActionListener(e -> {
                    boolean hidden = pf.getEchoChar() != 0;
                    pf.setEchoChar(hidden ? (char) 0 : '●');
                    eye.swapIcon(IconFactory.icon(hidden ? "eyeOff" : "eye", 17, Theme.MUTED), false);
                    pf.requestFocusInWindow();
                });
                add(eye, BorderLayout.EAST);
            }
        }

        public static InputBox text(String iconName, String placeholder, int height) {
            PlaceholderTextField f = new PlaceholderTextField();
            f.setPlaceholder(placeholder);
            return sized(new InputBox(f, iconName, false), height);
        }

        public static InputBox password(String iconName, String placeholder, int height) {
            PlaceholderPasswordField f = new PlaceholderPasswordField();
            f.setPlaceholder(placeholder);
            InputBox box = new InputBox(f, iconName, true);
            ((JPasswordField) box.field).setEchoChar('●');
            return sized(box, height);
        }

        private static InputBox sized(InputBox box, int height) {
            box.setPreferredSize(new Dimension(200, height));
            box.setMinimumSize(new Dimension(80, height));
            box.setMaximumSize(new Dimension(Integer.MAX_VALUE, height));
            return box;
        }

        public JTextField field() { return field; }
        public String value() { return field.getText() == null ? "" : field.getText(); }
        public void setValue(String s) { field.setText(s == null ? "" : s); }
        public void focusField() { field.requestFocusInWindow(); }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            Theme.fillRound(g2, 0, 0, w, h, 13, Color.WHITE);
            if (isFocused) {
                Theme.strokeRound(g2, 0.8, 0.8, w - 1.6, h - 1.6, 13, Theme.alpha(Theme.PURPLE, 150));
                g2.setColor(Theme.alpha(Theme.PURPLE, 22));
                g2.setStroke(new BasicStroke(3f));
                g2.draw(new RoundRectangle2D.Double(1.5, 1.5, w - 3, h - 3, 26, 26));
            } else {
                Theme.strokeRound(g2, 0.5, 0.5, w - 1, h - 1, 13, new Color(0xE2E6F0));
            }
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------ misc

    /** Gradient circular avatar with a single initial (account). */
    public static final class Avatar extends JComponent {
        private String text;
        private final int size;
        private final Color a, b;
        public Avatar(String text, int size, Color a, Color b) {
            this.text = initial(text);
            this.size = size; this.a = a; this.b = b;
            setOpaque(false);
            Dimension d = new Dimension(size, size);
            setPreferredSize(d); setMinimumSize(d); setMaximumSize(d);
        }
        private static String initial(String s) { return s == null || s.isEmpty() ? "妍" : s.substring(0, 1).toUpperCase(); }
        public void setText(String s) { text = initial(s); repaint(); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            Theme.fillRound(g2, 0, 0, size, size, size / 2.0, Theme.grad(0, 0, size, size, a, b));
            g2.setColor(Color.WHITE);
            g2.setFont(Theme.bold(size * 0.44f));
            FontMetrics fm = g2.getFontMetrics();
            int tw = fm.stringWidth(text);
            g2.drawString(text, (size - tw) / 2, (size - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }
    }

    /** White rounded dropdown button with a popup list of options (used for 默认画质). */
    public static final class DropdownButton extends JButton {
        private final String[] options;
        private int index;
        private final java.util.function.IntConsumer onChange;
        private boolean hover;

        public DropdownButton(String[] options, int initial, java.util.function.IntConsumer onChange) {
            super(options[Math.max(0, Math.min(options.length - 1, initial))]);
            this.options = options;
            this.index = Math.max(0, Math.min(options.length - 1, initial));
            this.onChange = onChange;
            setFont(Theme.bold(11f));
            setForeground(Theme.INK2);
            setFocusPainted(false);
            setBorderPainted(false);
            setContentAreaFilled(false);
            setOpaque(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setIcon(IconFactory.icon("chevronDown", 12, new Color(0x8A93A6)));
            setHorizontalTextPosition(SwingConstants.LEFT);
            setIconTextGap(7);
            setBorder(new EmptyBorder(7, 12, 7, 10));
            setPreferredSize(new Dimension(126, 32));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
            addActionListener(e -> showPopup());
        }

        public int index() { return index; }
        public void setIndex(int i, boolean fire) {
            i = Math.max(0, Math.min(options.length - 1, i));
            if (i == index) return;
            index = i;
            setText(options[index]);
            if (fire && onChange != null) onChange.accept(index);
        }

        private void showPopup() {
            javax.swing.JPopupMenu popup = new javax.swing.JPopupMenu();
            popup.setBorder(javax.swing.BorderFactory.createLineBorder(new Color(0xE6E9F3)));
            popup.setBackground(Color.WHITE);
            for (int i = 0; i < options.length; i++) {
                final int idx = i;
                javax.swing.JMenuItem item = new javax.swing.JMenuItem(options[i] + (i == index ? "  ✓" : ""));
                item.setFont(Theme.ui(11.5f));
                item.setBackground(Color.WHITE);
                item.setForeground(Theme.INK2);
                item.setBorder(new EmptyBorder(7, 12, 7, 12));
                item.addActionListener(e -> setIndex(idx, true));
                popup.add(item);
            }
            popup.show(this, 0, getHeight() + 4);
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            Theme.fillRound(g2, 0, 0, w, h, 10, hover ? new Color(0xF7F8FD) : Color.WHITE);
            Theme.strokeRound(g2, 0.5, 0.5, w - 1, h - 1, 10, Theme.LINE2);
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /** Light rounded container with a solid background and optional border. */
    public static class RoundedPanel extends JPanel {
        private Color bg;
        private Color borderColor;
        private int radius;
        private boolean dashed;

        public RoundedPanel(java.awt.LayoutManager lm, Color bg, int radius) {
            super(lm);
            this.bg = bg; this.radius = radius;
            setOpaque(false);
        }
        public void setBg(Color c) { bg = c; repaint(); }
        public void setBorderColor(Color c) { borderColor = c; repaint(); }
        public void setDashed(boolean d) { dashed = d; repaint(); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            if (bg != null) Theme.fillRound(g2, 0, 0, w, h, radius, bg);
            if (borderColor != null) {
                BasicStroke st = dashed
                    ? new BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f, new float[] { 4f, 4f }, 0f)
                    : new BasicStroke(1f);
                g2.setStroke(st);
                g2.setColor(borderColor);
                g2.draw(new RoundRectangle2D.Double(0.5, 0.5, w - 1, h - 1, radius * 2, radius * 2));
            }
            g2.dispose();
        }
    }

    /** 「● 登录账号」-style small kicker with a coral dot. */
    public static final class Kicker extends JComponent {
        private final String text;
        public Kicker(String text) { this.text = text; setOpaque(false); }
        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Theme.bold(10.5f));
            return new Dimension(16 + 9 + fm.stringWidth(text) + 8, 18);
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int cy = getHeight() / 2;
            g2.setColor(Theme.alpha(Theme.CORAL, 30)); g2.fillOval(0, cy - 5, 10, 10);
            g2.setColor(Theme.CORAL); g2.fillOval(3, cy - 2, 5, 5);
            g2.setFont(Theme.bold(10.5f));
            g2.setColor(Theme.PURPLE);
            FontMetrics fm = g2.getFontMetrics();
            int x = 17;
            for (int i = 0; i < text.length(); i++) {
                String ch = text.substring(i, i + 1);
                g2.drawString(ch, x, (getHeight() - fm.getHeight()) / 2 + fm.getAscent());
                x += fm.stringWidth(ch) + 1;
            }
            g2.dispose();
        }
    }

    /** Text painted with a purple→blue gradient. */
    public static final class GradientText extends JComponent {
        private final String text;
        private final Font font;
        private final Color a, b;

        public GradientText(String text, Font font, Color a, Color b) {
            this.text = text; this.font = font; this.a = a; this.b = b;
            setOpaque(false);
        }
        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(font);
            return new Dimension(fm.stringWidth(text) + 4, fm.getHeight() + 2);
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            FontMetrics fm = g2.getFontMetrics(font);
            int baseline = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
            g2.setFont(font);
            LinearGradientPaint p = Theme.grad(0, 0, Math.max(1, fm.stringWidth(text)), 0, a, b);
            g2.setPaint(p);
            g2.drawString(text, 0, baseline);
            g2.dispose();
        }
    }

    /** Simple 4-bar password strength meter. */
    public static final class StrengthBars extends JComponent {
        private int score;
        public StrengthBars() { setOpaque(false); }
        public void setScore(int score) { this.score = Math.max(0, Math.min(4, score)); repaint(); }
        @Override public Dimension getPreferredSize() { return new Dimension(4 * 34 + 3 * 5, 5); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            Color on = score <= 1 ? Theme.CORAL : (score <= 3 ? new Color(0xF0B44C) : Theme.PURPLE);
            g2.setStroke(new BasicStroke(3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            for (int i = 0; i < 4; i++) {
                int x = i * 39;
                g2.setColor(i < score ? on : new Color(0xE7EAF3));
                g2.drawLine(x + 2, 3, x + 34, 3);
            }
            g2.dispose();
        }
    }

    /** A soft info strip (rounded light background, optional icon). */
    public static final class SoftBox extends JComponent {
        private String text;
        private final String iconName;
        public SoftBox(String text, String iconName) { this.text = text; this.iconName = iconName; setOpaque(false); }
        public void setText(String t) { this.text = t; repaint(); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            Theme.fillRound(g2, 0, 0, w, h, 12, new Color(0xFAFBFE));
            Theme.strokeRound(g2, 0.5, 0.5, w - 1, h - 1, 12, new Color(0xE8EBF5));
            int tx = 10;
            if (iconName != null) { IconFactory.icon(iconName, 13, new Color(0x8D96AC)).paintIcon(this, g2, 10, (h - 13) / 2); tx = 29; }
            g2.setFont(Theme.ui(9.8f));
            g2.setColor(new Color(0x7C86A0));
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(Theme.ellipsis(text == null ? "" : text, fm, w - tx - 8), tx, (h - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }
    }

    /** One rounded icon + text "feature" row on the auth hero. */
    public static final class FeatureRow extends JPanel {
        public FeatureRow(String iconName, String text) {
            super(new BorderLayout(12, 0));
            setOpaque(false);
            setBorder(new EmptyBorder(6, 8, 6, 10));
            IconBadge badge = new IconBadge(iconName, 30, 16, Color.WHITE, Theme.PURPLE, false);
            add(badge, BorderLayout.WEST);
            JLabel l = label(text, Theme.semi(11.5f), new Color(0x4C566D));
            add(l, BorderLayout.CENTER);
            setPreferredSize(new Dimension(200, 44));
            setMaximumSize(new Dimension(Integer.MAX_VALUE, 44));
            setAlignmentX(JComponent.LEFT_ALIGNMENT);
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = Theme.g2(g);
            Theme.fillRound(g2, 0, 0, getWidth(), getHeight(), 13, new Color(255, 255, 255, 150));
            Theme.strokeRound(g2, 0.5, 0.5, getWidth() - 1, getHeight() - 1, 13, new Color(255, 255, 255, 210));
            g2.dispose();
        }
    }

    /** Viewport-filling panel used by the auth forms: centers content and only scrolls vertically when needed. */
    public static final class FormScroll extends JPanel implements javax.swing.Scrollable {
        public FormScroll(java.awt.LayoutManager lm) { super(lm); setOpaque(false); }
        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public int getScrollableUnitIncrement(java.awt.Rectangle visibleRect, int orientation, int direction) { return 18; }
        @Override public int getScrollableBlockIncrement(java.awt.Rectangle visibleRect, int orientation, int direction) { return Math.max(18, visibleRect.height - 18); }
        @Override public boolean getScrollableTracksViewportWidth() { return true; }
        @Override public boolean getScrollableTracksViewportHeight() {
            java.awt.Container p = getParent();
            return p instanceof javax.swing.JViewport && p.getHeight() >= getPreferredSize().height;
        }
    }

    /** Thin horizontal separator. */
    public static JComponent hline(Color c) {
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setPreferredSize(new Dimension(10, 1));
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1));
        p.setBorder(null);
        p.addNotify();
        return new JPanel() {
            @Override protected void paintComponent(Graphics g) { g.setColor(c); g.drawLine(0, 0, getWidth(), 0); }
            { setOpaque(false); setPreferredSize(new Dimension(10, 1)); setMaximumSize(new Dimension(Integer.MAX_VALUE, 1)); }
        };
    }
}
