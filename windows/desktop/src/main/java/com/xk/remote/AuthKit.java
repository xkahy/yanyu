package com.xk.remote;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.ScrollPaneConstants;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;

/** Layout helpers for the login/register form boxes. */
final class AuthKit {
    private AuthKit() {}

    static JPanel formBox() {
        JPanel box = new JPanel();
        box.setOpaque(false);
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
        return box;
    }

    /** Adds a fixed-height child that stretches to the form width. */
    static <T extends JComponent> T full(JPanel box, T c, int width, int height) {
        c.setAlignmentX(JComponent.LEFT_ALIGNMENT);
        c.setPreferredSize(new Dimension(width, height));
        c.setMinimumSize(new Dimension(Math.min(width, 80), height));
        c.setMaximumSize(new Dimension(Integer.MAX_VALUE, height));
        box.add(c);
        return c;
    }

    static void gap(JPanel box, int h) { box.add(Box.createVerticalStrut(h)); }

    static void labeledField(JPanel box, int width, String text, Ui.InputBox input, int labelH, int labelGap, int afterGap) {
        JLabel l = Ui.label(text, Theme.semi(11.5f), Theme.INK2);
        full(box, l, width, labelH);
        if (labelGap > 0) gap(box, labelGap);
        input.setAlignmentX(JComponent.LEFT_ALIGNMENT);
        input.setPreferredSize(new Dimension(width, input.getPreferredSize().height));
        input.setMaximumSize(new Dimension(Integer.MAX_VALUE, input.getPreferredSize().height));
        box.add(input);
        if (afterGap > 0) gap(box, afterGap);
    }

    /** White scroll host used on the right-hand auth panel; content stays centered and only scrolls if it outgrows the window. */
    static JScrollPane scrollHost(JPanel box) {
        Ui.FormScroll host = new Ui.FormScroll(new GridBagLayout());
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = 0; g.gridy = 0; g.weightx = 1; g.weighty = 1; g.anchor = GridBagConstraints.CENTER;
        g.insets = new Insets(10, 24, 12, 24);
        host.add(box, g);
        JScrollPane sp = new JScrollPane(host, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.setOpaque(false);
        sp.getViewport().setOpaque(true);
        sp.getViewport().setBackground(Color.WHITE);
        sp.getVerticalScrollBar().setPreferredSize(new Dimension(0, 0));
        sp.getVerticalScrollBar().setUnitIncrement(18);
        sp.setWheelScrollingEnabled(true);
        return sp;
    }

    static JPanel centeredRow(JComponent... comps) {
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.X_AXIS));
        p.setAlignmentX(JComponent.LEFT_ALIGNMENT);
        p.add(Box.createHorizontalGlue());
        for (JComponent c : comps) p.add(c);
        p.add(Box.createHorizontalGlue());
        return p;
    }
}
