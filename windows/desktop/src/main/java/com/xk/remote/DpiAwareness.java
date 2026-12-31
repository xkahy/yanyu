package com.xk.remote;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;

/**
 * Makes this process per-monitor DPI aware (v2) before any AWT/Swing class initializes, so
 * GetSystemMetrics / GDI BitBlt / Robot / cursor coordinates all use real physical pixels.
 * Without this, a 125% scaled console reports 1536x864 and GDI captures only the top-left of 1920x1080.
 * Also raises the Windows timer resolution to 1 ms for the capture pacing loop.
 * No AWT/Swing types are referenced here on purpose (call from Main.main before UI classes load).
 */
final class DpiAwareness {
    private DpiAwareness() {}

    interface User32 extends Library {
        User32 INSTANCE = Native.load("user32", User32.class);
        boolean SetProcessDpiAwarenessContext(Pointer value);
        boolean SetProcessDPIAware();
        int GetSystemMetrics(int nIndex);
        int GetDpiForSystem();
        Pointer GetThreadDpiAwarenessContext();
        int GetAwarenessFromDpiAwarenessContext(Pointer value);
    }

    interface Winmm extends Library {
        Winmm INSTANCE = Native.load("winmm", Winmm.class);
        int timeBeginPeriod(int uPeriod);
    }

    private static final User32 U;
    private static final Winmm MM;
    static {
        User32 u = null; Winmm m = null;
        try { u = User32.INSTANCE; } catch (Throwable ignore) { }
        try { m = Winmm.INSTANCE; } catch (Throwable ignore) { }
        U = u; MM = m;
    }

    private static boolean attempted = false;
    private static boolean enabled = false;
    private static boolean timerRaised = false;
    private static String method = "未调用";
    private static String timerMethod = "未调用";

    /** Idempotent; must run before any AWT/Swing class is loaded for the DPI part to take effect. */
    static synchronized boolean ensure() {
        // Belt and suspenders: keep the existing 1180x740 window size even when the system scale is 125%/150%.
        System.setProperty("sun.java2d.uiScale", "1.0");
        if (attempted) return enabled;
        attempted = true;
        if (U == null) {
            method = "JNA user32 不可用";
        } else {
            try {
                // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = (HANDLE)-4
                if (U.SetProcessDpiAwarenessContext(Pointer.createConstant(-4))) {
                    enabled = true;
                    method = "SetProcessDpiAwarenessContext(-4 PER_MONITOR_AWARE_V2)";
                }
            } catch (Throwable t) {
                method = "SetProcessDpiAwarenessContext 异常: " + t.getMessage();
            }
            if (!enabled) {
                try {
                    if (U.SetProcessDPIAware()) {
                        enabled = true;
                        method = "SetProcessDPIAware() (fallback)";
                    }
                } catch (Throwable t) {
                    method = method + "；SetProcessDPIAware 异常: " + t.getMessage();
                }
            }
        }
        if (MM != null) {
            try {
                int r = MM.timeBeginPeriod(1);
                timerRaised = r == 0;
                timerMethod = "timeBeginPeriod(1)=" + (timerRaised ? "OK" : "ret=" + r);
            } catch (Throwable t) {
                timerMethod = "timeBeginPeriod(1) 异常: " + t.getMessage();
            }
        } else {
            timerMethod = "winmm 不可用";
        }
        return enabled;
    }

    static boolean timerRaised() { return timerRaised; }

    /** 0=UNAWARE, 1=SYSTEM_AWARE, 2=PER_MONITOR_AWARE, -1=unknown. */
    static int threadAwareness() {
        if (U == null) return -1;
        try {
            Pointer ctx = U.GetThreadDpiAwarenessContext();
            return ctx == null ? -1 : U.GetAwarenessFromDpiAwarenessContext(ctx);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Physical primary-monitor metrics after DPI awareness (0x0 if unavailable). */
    static int[] systemMetrics() {
        int w = -1, h = -1;
        if (U != null) {
            try { w = U.GetSystemMetrics(0); h = U.GetSystemMetrics(1); } catch (Throwable ignore) { }
        }
        return new int[] { w, h };
    }

    /** Human-readable DPI + timer diagnostics printed by --ui-smoke and startup logs. */
    static String description() {
        int w = -1, h = -1, dpi = -1, awareness = -1;
        if (U != null) {
            try { w = U.GetSystemMetrics(0); h = U.GetSystemMetrics(1); } catch (Throwable ignore) { }
            try { dpi = U.GetDpiForSystem(); } catch (Throwable ignore) { }
            try {
                Pointer ctx = U.GetThreadDpiAwarenessContext();
                if (ctx != null) awareness = U.GetAwarenessFromDpiAwarenessContext(ctx);
            } catch (Throwable ignore) { }
        }
        String aw = awareness == 0 ? "UNAWARE" : awareness == 1 ? "SYSTEM_AWARE" : awareness == 2 ? "PER_MONITOR_AWARE" : ("?" + awareness);
        return "DPI: set=" + method + " (result=" + enabled + "), threadAwareness=" + aw
            + ", GetSystemMetrics=" + w + "x" + h + ", systemDpi=" + dpi
            + ", uiScale=" + System.getProperty("sun.java2d.uiScale") + ", " + timerMethod;
    }
}
