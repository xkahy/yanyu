package com.xk.remote;

import javax.swing.JDialog;
import javax.swing.JOptionPane;
import java.awt.Component;

/** Message dialogs that inherit the branded multi-size application icon (JOptionPane alone leaves the Java icon). */
final class Dialogs {
    private Dialogs() {}

    static JDialog createMessageDialog(Component parent, Object message, String title, int messageType) {
        JOptionPane pane = new JOptionPane(message, messageType, JOptionPane.DEFAULT_OPTION);
        JDialog dialog = pane.createDialog(parent, title);
        dialog.setIconImages(Brand.iconImages());
        dialog.setModal(true);
        return dialog;
    }

    static void message(Component parent, Object message, String title, int messageType) {
        JDialog dialog = createMessageDialog(parent, message, title, messageType);
        try {
            dialog.setVisible(true);
        } finally {
            dialog.dispose();
        }
    }
}
