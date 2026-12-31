package com.xk.remote;

import javax.swing.Icon;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.geom.Path2D;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Vector line icons matching the desktop visual mockups (24x24 viewBox, round caps). */
public final class IconFactory {
    private IconFactory() {}

    private static final Map<String, List<String>> ICONS = new HashMap<>();

    private static String circle(double cx, double cy, double r) {
        return "M" + (cx - r) + " " + cy + "a" + r + " " + r + " 0 1 0 " + (2 * r) + " 0a" + r + " " + r + " 0 1 0 " + (-2 * r) + " 0Z";
    }

    private static void put(String name, String... paths) {
        List<String> l = new ArrayList<>();
        for (String s : paths) l.add(s);
        ICONS.put(name, l);
    }

    static {
        put("user", circle(12, 8, 3.4), "M5 19.2c.9-3.3 3.4-5.2 7-5.2s6.1 1.9 7 5.2");
        put("lock", "M8 10.5h8a3 3 0 0 1 3 3v4a3 3 0 0 1-3 3H8a3 3 0 0 1-3-3v-4a3 3 0 0 1 3-3Z",
            "M8.5 10.5V8a3.5 3.5 0 0 1 7 0v2.5", circle(12, 15.5, 1.2));
        put("eye", "M2.5 12s3.5-6 9.5-6 9.5 6 9.5 6-3.5 6-9.5 6-9.5-6-9.5-6Z", circle(12, 12, 2.6));
        put("eyeOff", "M2.5 12s3.5-6 9.5-6 9.5 6 9.5 6-3.5 6-9.5 6-9.5-6-9.5-6Z", circle(12, 12, 2.6), "M4 4l16 16");
        put("mail", "M6 5.5h12a3 3 0 0 1 3 3v7a3 3 0 0 1-3 3H6a3 3 0 0 1-3-3v-7a3 3 0 0 1 3-3Z", "m4 8 8 5.2L20 8");
        put("link", "M10 13.6a4.2 4.2 0 0 0 6 0l2.5-2.5a4.2 4.2 0 0 0-6-6L11.2 6.5",
            "M14 10.4a4.2 4.2 0 0 0-6 0l-2.5 2.5a4.2 4.2 0 0 0 6 6l1.3-1.4");
        put("monitor", "M6.1 5h11.8a2.6 2.6 0 0 1 2.6 2.6v6.4a2.6 2.6 0 0 1-2.6 2.6H6.1a2.6 2.6 0 0 1-2.6-2.6V7.6A2.6 2.6 0 0 1 6.1 5Z", "M8.5 20h7M12 16.6V20");
        put("devices", "M6.1 4.8h11.8a2.6 2.6 0 0 1 2.6 2.6v6.8a2.6 2.6 0 0 1-2.6 2.6H6.1a2.6 2.6 0 0 1-2.6-2.6V7.4A2.6 2.6 0 0 1 6.1 4.8Z", "M8.5 20h7M12 16.8V20");
        put("sliders", "M4 7h6M16 7h4M4 12h10M20 12h0M4 17h3M13 17h7", circle(13, 7, 2.2), circle(17, 12, 2.2), circle(10, 17, 2.2));
        put("copy", "M11 8.5h6a2.5 2.5 0 0 1 2.5 2.5v6a2.5 2.5 0 0 1-2.5 2.5h-6A2.5 2.5 0 0 1 8.5 17v-6A2.5 2.5 0 0 1 11 8.5Z",
            "M15.5 8.5V6.5a2 2 0 0 0-2-2H6.5a2 2 0 0 0-2 2v7a2 2 0 0 0 2 2h2");
        put("refresh", "M20 11a8 8 0 1 0-2.2 6.1", "M20 5v6h-6");
        put("shield", "M12 3.2 19 6v5.3c0 4.4-2.8 7.5-7 9.5-4.2-2-7-5.1-7-9.5V6l7-2.8Z", "m9.2 12.1 2 2 3.7-4.1");
        put("shieldPlain", "M12 3.2 19 6v5.3c0 4.4-2.8 7.5-7 9.5-4.2-2-7-5.1-7-9.5V6l7-2.8Z");
        put("edit", "M4 20h4l10.5-10.5a2.1 2.1 0 0 0-3-3L5 17v3Z", "m14.5 5.5 3 3");
        put("server", "M6 4.5h12a2 2 0 0 1 2 2v2.5a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6.5a2 2 0 0 1 2-2Z",
            "M6 13h12a2 2 0 0 1 2 2v2.5a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V15a2 2 0 0 1 2-2Z",
            "M8 7.75h.01M8 16.25h.01M12 7.75h4M12 16.25h4");
        put("check", "m5 12.5 4.2 4.2L19 7");
        put("arrowRight", "M5 12h14M14 7l5 5-5 5");
        put("info", circle(12, 12, 9), "M12 11v5M12 7.6v.1");
        put("clock", "M4.5 12a7.5 7.5 0 1 0 2.2-5.3L4.5 8.8", "M4.5 4.8v4h4M12 8v4.4l2.8 1.7");
        put("folder", "M3.8 7.5a2 2 0 0 1 2-2h4l2 2h6.4a2 2 0 0 1 2 2v7.8a2 2 0 0 1-2 2H5.8a2 2 0 0 1-2-2V7.5Z");
        put("speaker", "M4 10v4h3.4l4.6 3.8V6.2L7.4 10H4Z", "M15.4 9.2a4 4 0 0 1 0 5.6M17.8 6.8a7.4 7.4 0 0 1 0 10.4");
        put("speakerOff", "M4 10v4h3.4l4.6 3.8V6.2L7.4 10H4Z", "m15.5 9.5 5 5M20.5 9.5l-5 5");
        put("keyboard", "M5.4 6h13.2a2.6 2.6 0 0 1 2.6 2.6v6.8a2.6 2.6 0 0 1-2.6 2.6H5.4a2.6 2.6 0 0 1-2.6-2.6V8.6A2.6 2.6 0 0 1 5.4 6Z",
            "M6.5 10h.01M10 10h.01M13.5 10h.01M17 10h.01M8 14h8");
        put("disconnect", "M5.2 14.6a10.5 10.5 0 0 1 13.6 0M3 11.8a14 14 0 0 1 18 0", "m4 4 16 16");
        put("wifi", "M4.2 9.4a11.2 11.2 0 0 1 15.6 0M7.2 12.7a7 7 0 0 1 9.6 0M10.2 15.9a2.8 2.8 0 0 1 3.6 0", circle(12, 19, 1));
        put("pulse", "M3.5 12h3.2l2.1-6 3.2 12 2.2-6h6.3");
        put("timer", "M12 3.5v8", "M7.2 6.6a7.5 7.5 0 1 0 9.6 0");
        put("zap", "M13 2 4 14h6l-1 8 9-12h-6l1-8Z");
        put("logout", "M10 4.5H6.5a2 2 0 0 0-2 2v11a2 2 0 0 0 2 2H10", "M14.5 8.2 18.3 12l-3.8 3.8M18 12H9.5");
        put("key", circle(8.2, 15.8, 3.6), "m10.8 13.2 8.4-8.4M16.2 7.8l2.4 2.4M13.6 10.4l2 2");
        put("chevronRight", "m9 6 6 6-6 6");
        put("chevronDown", "m7 9.5 5 5 5-5");
        put("chevronUp", "m7 14.5 5-5 5 5");
        put("zoom", "M8.5 4.5H4.5v4M15.5 4.5h4v4M19.5 15.5v4h-4M8.5 19.5h-4v-4");
        put("play", "M10.2 8.4 15 11.2l-4.8 2.8V8.4Z");
        put("video", "M5.2 6.5h9.3a2.6 2.6 0 0 1 2.6 2.6v5.8a2.6 2.6 0 0 1-2.6 2.6H5.2a2.6 2.6 0 0 1-2.6-2.6V9.1a2.6 2.6 0 0 1 2.6-2.6Z", "m17.5 10.3 4.5-2.4v8.2l-4.5-2.4");
        put("users", circle(6, 12, 2.4), circle(18, 6, 2.4), circle(18, 18, 2.4), "m8.1 11 7.8-3.7M8.1 13l7.8 3.7");
        put("home", "M4 11.2 12 4l8 7.2V19a1.5 1.5 0 0 1-1.5 1.5h-13A1.5 1.5 0 0 1 4 19v-7.8Z", "M9.5 20.5v-6h5v6");
        put("power", "M12 3.5v8", "M7.2 6.6a7.5 7.5 0 1 0 9.6 0");
        put("lockKeyhole", circle(12, 12, 9), "M12 8v4l2.6 2");
        put("sparkle", "M12 3l1.9 5.1L19 10l-5.1 1.9L12 17l-1.9-5.1L5 10l5.1-1.9L12 3Z");
        put("hash", "M9.5 4 8 20M16 4l-1.5 16M4.5 9h15M4 15h15");
        put("plus", "M12 5v14M5 12h14");
        put("trash", "M5 7h14M9 7V4.5h6V7M7 7l1 12.5h8L17 7M10 10.5v6M14 10.5v6");
        put("globe", circle(12, 12, 9), "M3.5 12h17M12 3c3 2.6 4.2 5.6 4.2 9s-1.2 6.4-4.2 9c-3-2.6-4.2-5.6-4.2-9S9 5.6 12 3Z");
    }

    public static Icon icon(String name, int size, Color color) {
        return new SvgIcon(name, size, color);
    }

    private static final class SvgIcon implements Icon {
        private final String name;
        private final int size;
        private final Color color;

        SvgIcon(String name, int size, Color color) {
            this.name = name;
            this.size = size;
            this.color = color;
        }

        @Override public int getIconWidth() { return size; }
        @Override public int getIconHeight() { return size; }

        @Override public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = Theme.g2(g);
            g2.translate(x, y);
            double s = size / 24.0;
            g2.scale(s, s);
            g2.setColor(color);
            g2.setStroke(new BasicStroke(1.85f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            List<String> list = ICONS.get(name);
            if (list != null) {
                for (String d : list) {
                    try {
                        Path2D.Double p = SvgPath.parse(d);
                        g2.draw(p);
                    } catch (Exception e) { /* ignore a broken icon path */ }
                }
            }
            g2.dispose();
        }
    }
}
