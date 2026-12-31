package com.xk.remote;

import com.google.gson.JsonObject;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;

import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Executes remote input on the local desktop using Win32 SendInput (scancode keyboard + absolute mouse),
 * which is more compatible with raw-input apps/games than Java Robot. Robot is only kept as a fallback if
 * JNA/user32 is unavailable.
 *
 * Counters (received/executed/failures/exceptions) are logged by HostEngine's stats line so "can see but not
 * operate" can be triaged as either commands not arriving or SendInput being rejected (e.g. UIPI/anti-cheat).
 */
public class InputInjector implements AutoCloseable {
    private final Robot robot;
    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "input-inject");
        t.setDaemon(true);
        t.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 2));
        return t;
    });

    // ---- Win32 SendInput bindings (manual INPUT layout so it is correct on both x64 and x86) ----
    interface User32Input extends Library {
        User32Input INSTANCE = Native.load("user32", User32Input.class);
        int SendInput(int nInputs, Pointer pInputs, int cbSize);
        int MapVirtualKeyW(int uCode, int uMapType);
    }

    private static final User32Input U32;
    static {
        User32Input u = null;
        try { u = User32Input.INSTANCE; } catch (Throwable ignore) { }
        U32 = u;
    }

    private static final int PTR = Native.POINTER_SIZE;
    private static final int INPUT_SIZE = PTR == 8 ? 40 : 28;
    private static final int UNION_OFF = PTR == 8 ? 8 : 4;
    private final Memory inputBuf = U32 != null ? new Memory(INPUT_SIZE) : null;

    private static final int INPUT_MOUSE = 0, INPUT_KEYBOARD = 1;
    private static final int KEYEVENTF_EXTENDEDKEY = 0x0001, KEYEVENTF_KEYUP = 0x0002, KEYEVENTF_SCANCODE = 0x0008;
    private static final int MOUSEEVENTF_MOVE = 0x0001, MOUSEEVENTF_LEFTDOWN = 0x0002, MOUSEEVENTF_LEFTUP = 0x0004;
    private static final int MOUSEEVENTF_RIGHTDOWN = 0x0008, MOUSEEVENTF_RIGHTUP = 0x0010;
    private static final int MOUSEEVENTF_MIDDLEDOWN = 0x0020, MOUSEEVENTF_MIDDLEUP = 0x0040;
    private static final int MOUSEEVENTF_WHEEL = 0x0800, MOUSEEVENTF_ABSOLUTE = 0x8000;

    private static final int VK_SHIFT = 0x10, VK_CONTROL = 0x11, VK_MENU = 0x12, VK_V = 0x56;

    private final AtomicLong received = new AtomicLong();
    private final AtomicLong executed = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong exceptions = new AtomicLong();

    public InputInjector(Robot robot, Rectangle ignoredInitialScreen) {
        this.robot = robot;
    }

    /** Screen bounds change when the session switches to/from an RDP virtual display, so read them per event. */
    private static Rectangle currentScreen() {
        try {
            Rectangle b = GraphicsEnvironment.getLocalGraphicsEnvironment()
                .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
            if (b != null && b.width > 0 && b.height > 0) return b;
        } catch (Exception e) { }
        return new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
    }

    public void handle(JsonObject m) {
        if (m == null || !m.has("t")) return;
        received.incrementAndGet();
        try {
            exec.submit(() -> {
                try {
                    dispatch(m);
                    executed.incrementAndGet();
                } catch (Throwable t) {
                    exceptions.incrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {
            exceptions.incrementAndGet();
        }
    }

    private static double clamp01(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    private void dispatch(JsonObject m) {
        if (U32 == null || inputBuf == null) {
            dispatchRobot(m);
            return;
        }
        String t = m.has("t") && !m.get("t").isJsonNull() ? m.get("t").getAsString() : "";
        if ("move".equals(t)) {
            double nx = clamp01(m.get("x").getAsDouble());
            double ny = clamp01(m.get("y").getAsDouble());
            // MOUSEEVENTF_ABSOLUTE maps 0..65535 onto the primary monitor in physical pixels (DPI aware).
            int dx = (int) Math.round(nx * 65535.0);
            int dy = (int) Math.round(ny * 65535.0);
            mouseInput(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE, dx, dy, 0);
        } else if ("down".equals(t) || "up".equals(t)) {
            int b = m.has("b") ? m.get("b").getAsInt() : 1;
            boolean down = "down".equals(t);
            int flag;
            if (b == 3) flag = down ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP;       // MouseEvent.BUTTON3 = right
            else if (b == 2) flag = down ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_MIDDLEUP;
            else flag = down ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP;
            mouseInput(flag, 0, 0, 0);
        } else if ("wheel".equals(t)) {
            int d = m.has("d") ? m.get("d").getAsInt() : 0;
            mouseInput(MOUSEEVENTF_WHEEL, 0, 0, d * 120);
        } else if ("key".equals(t)) {
            int vk = m.get("vk").getAsInt();
            boolean down = m.get("down").getAsBoolean();
            int mods = m.has("mods") ? m.get("mods").getAsInt() : 0;
            applyMods(mods, down);
            sendKey(vk, down);
        } else if ("text".equals(t)) {
            typeTextNative(m.get("s").getAsString());
        }
    }

    private void applyMods(int mods, boolean down) {
        int[] keys = { VK_SHIFT, VK_CONTROL, VK_MENU };
        for (int i = 0; i < keys.length; i++) {
            if ((mods & (1 << i)) != 0) sendKey(keys[i], down);
        }
    }

    // ------------------------------------------------------------------ native SendInput helpers

    private boolean mouseInput(int flags, int dx, int dy, int mouseData) {
        try {
            inputBuf.clear();
            inputBuf.setInt(0, INPUT_MOUSE);
            inputBuf.setInt(UNION_OFF, dx);
            inputBuf.setInt(UNION_OFF + 4, dy);
            inputBuf.setInt(UNION_OFF + 8, mouseData);
            inputBuf.setInt(UNION_OFF + 12, flags);
            int sent = U32.SendInput(1, inputBuf, INPUT_SIZE);
            if (sent != 1) { failures.incrementAndGet(); return false; }
            return true;
        } catch (Throwable t) {
            failures.incrementAndGet();
            return false;
        }
    }

    private boolean keyInputRaw(int vk, int scan, int flags) {
        try {
            inputBuf.clear();
            inputBuf.setInt(0, INPUT_KEYBOARD);
            inputBuf.setShort(UNION_OFF, (short) vk);
            inputBuf.setShort(UNION_OFF + 2, (short) (scan & 0xFF));
            inputBuf.setInt(UNION_OFF + 4, flags);
            int sent = U32.SendInput(1, inputBuf, INPUT_SIZE);
            if (sent != 1) { failures.incrementAndGet(); return false; }
            return true;
        } catch (Throwable t) {
            failures.incrementAndGet();
            return false;
        }
    }

    /** Sends a key event with KEYEVENTF_SCANCODE (+EXTENDEDKEY for extended keys); falls back to VK mode if unmapped. */
    boolean sendKey(int vk, boolean down) {
        int scan = scanCodeForVk(vk);
        if (scan == 0) {
            return keyInputRaw(vk, 0, down ? 0 : KEYEVENTF_KEYUP);
        }
        int flags = KEYEVENTF_SCANCODE | (isExtendedKey(vk) ? KEYEVENTF_EXTENDEDKEY : 0) | (down ? 0 : KEYEVENTF_KEYUP);
        return keyInputRaw(0, scan, flags);
    }

    /** VK → PC/AT set-1 scan code (0 if the VK has no scan mapping). */
    static int scanCodeForVk(int vk) {
        if (U32 == null) return 0;
        try { return U32.MapVirtualKeyW(vk, 0) & 0xFF; } catch (Throwable t) { return 0; }
    }

    /** Keys that require the E0 prefix (KEYEVENTF_EXTENDEDKEY). */
    static boolean isExtendedKey(int vk) {
        switch (vk) {
            case 0xA3: // VK_RCONTROL
            case 0xA5: // VK_RMENU
            case 0x5B: // VK_LWIN
            case 0x5C: // VK_RWIN
            case 0x5D: // VK_APPS
            case 0x2C: // VK_SNAPSHOT
            case 0x90: // VK_NUMLOCK
            case 0x6F: // VK_DIVIDE (numpad /)
            case 0x21: // VK_PRIOR
            case 0x22: // VK_NEXT
            case 0x23: // VK_END
            case 0x24: // VK_HOME
            case 0x25: // VK_LEFT
            case 0x26: // VK_UP
            case 0x27: // VK_RIGHT
            case 0x28: // VK_DOWN
            case 0x2D: // VK_INSERT
            case 0x2E: // VK_DELETE
                return true;
            default:
                return false;
        }
    }

    private void typeTextNative(String text) {
        if (text == null || text.isEmpty()) return;
        Clipboard cb = Toolkit.getDefaultToolkit().getSystemClipboard();
        String old = null;
        boolean hadOld = false;
        try {
            if (cb.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
                old = (String) cb.getData(DataFlavor.stringFlavor);
                hadOld = true;
            }
        } catch (Exception e) { }
        try {
            cb.setContents(new StringSelection(text), null);
            Thread.sleep(60);
            sendKey(VK_CONTROL, true);
            sendKey(VK_V, true);
            sendKey(VK_V, false);
            sendKey(VK_CONTROL, false);
            Thread.sleep(280);
        } catch (Exception e) {
            exceptions.incrementAndGet();
        } finally {
            if (hadOld && old != null) {
                try { cb.setContents(new StringSelection(old), null); } catch (Exception e) { }
            }
        }
    }

    // ------------------------------------------------------------------ Robot fallback (only if user32/JNA unavailable)

    private void dispatchRobot(JsonObject m) {
        if (robot == null) throw new IllegalStateException("Robot 不可用");
        String t = m.get("t").getAsString();
        if ("move".equals(t)) {
            double nx = clamp01(m.get("x").getAsDouble());
            double ny = clamp01(m.get("y").getAsDouble());
            Rectangle r = currentScreen();
            int px = r.x + (int) Math.round(nx * Math.max(1, r.width - 1));
            int py = r.y + (int) Math.round(ny * Math.max(1, r.height - 1));
            robot.mouseMove(px, py);
        } else if ("down".equals(t) || "up".equals(t)) {
            int b = m.has("b") ? m.get("b").getAsInt() : 1;
            int mask = b == 3 ? InputEvent.BUTTON3_DOWN_MASK : (b == 2 ? InputEvent.BUTTON2_DOWN_MASK : InputEvent.BUTTON1_DOWN_MASK);
            if ("down".equals(t)) robot.mousePress(mask); else robot.mouseRelease(mask);
        } else if ("wheel".equals(t)) {
            int d = m.has("d") ? m.get("d").getAsInt() : 0;
            robot.mouseWheel(d);
        } else if ("key".equals(t)) {
            int vk = m.get("vk").getAsInt();
            boolean down = m.get("down").getAsBoolean();
            int mods = m.has("mods") ? m.get("mods").getAsInt() : 0;
            int[] keys = { KeyEvent.VK_SHIFT, KeyEvent.VK_CONTROL, KeyEvent.VK_ALT };
            for (int i = 0; i < keys.length; i++) {
                if ((mods & (1 << i)) != 0) {
                    if (down) robot.keyPress(keys[i]); else robot.keyRelease(keys[i]);
                }
            }
            if (down) robot.keyPress(vk); else robot.keyRelease(vk);
        } else if ("text".equals(t)) {
            typeTextRobot(m.get("s").getAsString());
        }
    }

    private void typeTextRobot(String text) {
        if (text == null || text.isEmpty()) return;
        Clipboard cb = Toolkit.getDefaultToolkit().getSystemClipboard();
        String old = null;
        boolean hadOld = false;
        try {
            if (cb.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
                old = (String) cb.getData(DataFlavor.stringFlavor);
                hadOld = true;
            }
        } catch (Exception e) { }
        try {
            cb.setContents(new StringSelection(text), null);
            Thread.sleep(60);
            robot.keyPress(KeyEvent.VK_CONTROL);
            robot.keyPress(KeyEvent.VK_V);
            robot.keyRelease(KeyEvent.VK_V);
            robot.keyRelease(KeyEvent.VK_CONTROL);
            Thread.sleep(280);
        } catch (Exception e) {
            exceptions.incrementAndGet();
        } finally {
            if (hadOld && old != null) {
                try { cb.setContents(new StringSelection(old), null); } catch (Exception e) { }
            }
        }
    }

    // ------------------------------------------------------------------ stats

    public long receivedCount() { return received.get(); }
    public long executedCount() { return executed.get(); }
    public long failureCount() { return failures.get(); }
    public long exceptionCount() { return exceptions.get(); }

    /** One-line counter summary logged by HostEngine when it changes. */
    public String summary() {
        return "输入统计: 收到 " + received.get() + " 条, 执行 " + executed.get() + " 条, 注入失败 " + failures.get()
            + " 次, 异常 " + exceptions.get() + " 条" + (U32 != null ? " (SendInput)" : " (Robot fallback)");
    }

    public static boolean nativeAvailable() { return U32 != null; }

    @Override public void close() { exec.shutdownNow(); }
}
