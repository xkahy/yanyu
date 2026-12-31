package com.xk.remote;

import javax.swing.JTextPane;
import javax.swing.text.BadLocationException;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;
import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Embedded user agreement. The text is loaded verbatim from /agreement/AGREEMENT.txt (byte-for-byte copy of
 * docs/AGREEMENT.txt, the plain-text version with Markdown markers removed, version 1.0, 2026-12-28);
 * line breaks are preserved in the document.
 */
final class Agreement {
    private Agreement() {}

    static final String VERSION = "1.0";
    private static volatile String cached;

    /** Raw agreement text (UTF-8), exactly as stored in the resource. */
    static String text() {
        String t = cached;
        if (t != null) return t;
        synchronized (Agreement.class) {
            if (cached != null) return cached;
            try (InputStream in = Agreement.class.getResourceAsStream("/agreement/AGREEMENT.txt")) {
                if (in == null) { cached = "（协议文本缺失：/agreement/AGREEMENT.txt）"; return cached; }
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
                cached = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                cached = "（协议文本读取失败：" + e.getMessage() + "）";
            }
            return cached;
        }
    }

    /** True when the stored agreementVersion is missing/invalid or lower than the required VERSION. */
    static boolean needsAcceptance(String acceptedVersion) {
        if (acceptedVersion == null || acceptedVersion.trim().isEmpty()) return true;
        return compareVersions(acceptedVersion.trim(), VERSION) < 0;
    }

    static int compareVersions(String a, String b) {
        try {
            String[] pa = a.split("\\.");
            String[] pb = b.split("\\.");
            int n = Math.max(pa.length, pb.length);
            for (int i = 0; i < n; i++) {
                int va = i < pa.length ? Integer.parseInt(pa[i].replaceAll("[^0-9].*$", "")) : 0;
                int vb = i < pb.length ? Integer.parseInt(pb[i].replaceAll("[^0-9].*$", "")) : 0;
                if (va != vb) return va < vb ? -1 : 1;
            }
            return 0;
        } catch (Exception e) {
            return -1; // unparseable stored value -> require re-acceptance
        }
    }

    /**
     * Read-only text pane showing the full agreement, preserving every line and newline. Lines containing 「依宇」
     * use the brand calligraphy font for the whole line (all agreement glyphs are included in the bundled subset);
     * other lines use the regular UI font for comfortable legal reading.
     */
    static JTextPane textPane() {
        JTextPane pane = new JTextPane();
        pane.setName("agreementText");
        pane.setEditable(false);
        pane.setBackground(Color.WHITE);
        pane.setCaretColor(Color.WHITE);
        pane.setBorder(new javax.swing.border.EmptyBorder(10, 12, 10, 12));
        StyledDocument doc = pane.getStyledDocument();
        String text = text();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            SimpleAttributeSet attr = new SimpleAttributeSet();
            boolean brand = line.contains("依宇");
            if (brand) {
                StyleConstants.setFontFamily(attr, Brand.scriptFont(14f).getFamily());
                StyleConstants.setFontSize(attr, 15);
            } else {
                boolean heading = line.matches("^[一二三四五六七八九十]+、.*");
                StyleConstants.setFontFamily(attr, Theme.ui(11.5f).getFamily());
                StyleConstants.setFontSize(attr, heading ? 12 : 11);
                StyleConstants.setBold(attr, heading);
            }
            boolean headingLine = line.matches("^[一二三四五六七八九十]+、.*");
            StyleConstants.setForeground(attr, brand || headingLine ? Theme.INK : new Color(0x3D4663));
            try {
                doc.insertString(doc.getLength(), line, attr);
                if (i < lines.length - 1) doc.insertString(doc.getLength(), "\n", attr);
            } catch (BadLocationException ignore) { }
        }
        return pane;
    }
}
