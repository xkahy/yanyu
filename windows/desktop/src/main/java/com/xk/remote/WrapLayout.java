package com.xk.remote;

import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Insets;

/** FlowLayout that wraps to a new row when the container width is too small (responsive action/info bars). */
final class WrapLayout extends FlowLayout {
    WrapLayout(int align, int hgap, int vgap) { super(align, hgap, vgap); }

    @Override public Dimension preferredLayoutSize(Container target) { return layoutSize(target, true); }

    @Override public Dimension minimumLayoutSize(Container target) {
        Dimension d = layoutSize(target, false);
        d.width -= getHgap() + 1;
        return d;
    }

    private Dimension layoutSize(Container target, boolean preferred) {
        synchronized (target.getTreeLock()) {
            int targetWidth = target.getSize().width;
            Container c = target;
            while (targetWidth <= 0 && c.getParent() != null) {
                c = c.getParent();
                if (c.getSize().width > 0) targetWidth = c.getSize().width;
            }
            if (targetWidth <= 0) targetWidth = Integer.MAX_VALUE;
            int hgap = getHgap(), vgap = getVgap();
            Insets insets = target.getInsets();
            int maxWidth = targetWidth - (insets.left + insets.right + hgap * 2);
            int rows = 1, rowWidth = 0, rowHeight = 0;
            for (int i = 0; i < target.getComponentCount(); i++) {
                Component m = target.getComponent(i);
                if (!m.isVisible()) continue;
                Dimension d = preferred ? m.getPreferredSize() : m.getMinimumSize();
                if (rowWidth + d.width > maxWidth && rowWidth > 0) { rows++; rowWidth = 0; rowHeight = 0; }
                rowWidth += d.width + hgap;
                rowHeight = Math.max(rowHeight, d.height + vgap);
            }
            return new Dimension(Math.min(maxWidth, rowWidth) + insets.left + insets.right + hgap * 2,
                rowHeight + rows * vgap + insets.top + insets.bottom);
        }
    }

    /** Forces the parent to re-run the wrap when the available width changes. */
    void rewrap(Container target) {
        target.revalidate();
        target.repaint();
    }
}
