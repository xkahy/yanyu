package com.xk.remote;

/** Host monitor power control: SC_MONITORPOWER broadcast 2=off, -1=on; SetThreadExecutionState fallback. */
final class MonitorPower {
    private MonitorPower() {}
    private static final int HWND_BROADCAST = 0xFFFF, WM_SYSCOMMAND = 0x0112, SC_MONITORPOWER = 0xF170;
    private static final int ES_DISPLAY_REQUIRED = 0x2, ES_CONTINUOUS = 0x80000000;
    interface User32 extends com.sun.jna.Library {
        User32 INSTANCE = com.sun.jna.Native.load("user32", User32.class);
        long SendMessageTimeoutW(com.sun.jna.Pointer hWnd, int msg, long wParam, long lParam,
                                 int flags, int timeoutMs, com.sun.jna.ptr.IntByReference result);
    }
    interface Kernel32 extends com.sun.jna.Library {
        Kernel32 INSTANCE = com.sun.jna.Native.load("kernel32", Kernel32.class);
        int SetThreadExecutionState(int flags);
    }

    private static volatile boolean monitorIsOff = false;

    static boolean off() { boolean r = send(2, true); if (r) monitorIsOff = true; return r; }

    static boolean on() {
        // -1 turns the display back on; ES_DISPLAY_REQUIRED resets the idle timer as a fallback.
        boolean ok = send(-1, false);
        monitorIsOff = false;
        try { Kernel32.INSTANCE.SetThreadExecutionState(ES_CONTINUOUS | ES_DISPLAY_REQUIRED); } catch (Throwable ignore) { }
        try { Kernel32.INSTANCE.SetThreadExecutionState(ES_CONTINUOUS); } catch (Throwable ignore) { }
        return ok;
    }

    private static boolean send(int lParam, boolean off) {
        try {
            // P0 hardening: never PostMessage a broadcast (flooded/hung top-level windows could take the desktop
            // down). SendMessageTimeoutW with SMTO_ABORTIFHUNG (0x2) and a 100ms timeout targets only responsive
            // top-level windows and returns even if one hangs.
            com.sun.jna.ptr.IntByReference res = new com.sun.jna.ptr.IntByReference(0);
            long r = User32.INSTANCE.SendMessageTimeoutW(new com.sun.jna.Pointer(HWND_BROADCAST), WM_SYSCOMMAND,
                SC_MONITORPOWER, lParam, 0x2, 100, res);
            Main.appendLog("屏幕电源: " + (off ? "关屏" : "点亮") + " SendMessageTimeout=" + r + " result=" + res.getValue());
            return r != 0;
        } catch (Throwable t) {
            Main.appendLog("屏幕电源失败: " + t);
            return false;
        }
    }

    /** Test hook used by smoke to exercise HostEngine logic without really turning off the display. */
    /** Shutdown safety net: only send the wake command if this process actually switched the monitor off. */
    static void restoreIfOff() { if (monitorIsOff) on(); }

    static volatile Boolean testResult = null;
    static boolean offForTest() { if (testResult != null) return testResult; return off(); }
    static boolean onForTest() { if (testResult != null) return true; return on(); }
}
