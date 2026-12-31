package com.xk.remote;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Reliable "can this desktop session be captured?" preflight used by HostEngine before it accepts a pairing.
 *
 * A simple small BitBlt can succeed on a disconnected/locked session (returning black frames), so this checks:
 *  1. WTSQuerySessionInformation(WTSConnectState) is WTSActive (0). Disconnected/other states are not capturable.
 *  2. The current input desktop (OpenInputDesktop + GetUserObjectInformation(UOI_NAME)) is not "Winlogon*" (lock screen).
 *  3. A real BitBlt of a larger screen region succeeds (GdiScreenCapturer.isCaptureAvailable()).
 * Any failure is treated as not capturable so the host rejects with no_screen and the controller can auto-downgrade.
 */
final class CaptureAvailability {
    private CaptureAvailability() {}

    static final int WTS_CURRENT_SESSION = -1;
    static final int WTS_CONNECT_STATE_CLASS = 8;
    static final int WTS_ACTIVE = 0;
    private static final int UOI_NAME = 2;
    private static final int DESKTOP_READOBJECTS = 0x0001;

    interface Wtsapi32 extends Library {
        Wtsapi32 INSTANCE = Native.load("wtsapi32", Wtsapi32.class);
        boolean WTSQuerySessionInformationW(Pointer hServer, int sessionId, int infoClass,
                                            PointerByReference ppBuffer, IntByReference pBytesReturned);
        void WTSFreeMemory(Pointer pMemory);
    }

    interface User32Desk extends Library {
        User32Desk INSTANCE = Native.load("user32", User32Desk.class);
        Pointer OpenInputDesktop(int dwFlags, boolean fInherit, int dwDesiredAccess);
        boolean CloseDesktop(Pointer hDesktop);
        boolean GetUserObjectInformationW(Pointer hObj, int nIndex, Pointer pvInfo, int nLength,
                                          IntByReference lpnLengthNeeded);
    }

    private static final Wtsapi32 WTS;
    private static final User32Desk U32;
    static {
        Wtsapi32 w = null; User32Desk u = null;
        try { w = Wtsapi32.INSTANCE; } catch (Throwable ignore) { }
        try { u = User32Desk.INSTANCE; } catch (Throwable ignore) { }
        WTS = w; U32 = u;
    }

    // ---- pure helpers (unit-testable without Windows APIs) ----

    /** WTSConnectState: only WTSActive (0) means an interactive, connected session. */
    static boolean isActiveState(int state) { return state == WTS_ACTIVE; }

    /** Input desktop name starting with "Winlogon" (case-insensitive) is the lock/logon desktop. */
    static boolean isLockedDesktopName(String name) {
        if (name == null) return false;
        String n = name.trim().toLowerCase(Locale.ROOT);
        return n.startsWith("winlogon");
    }

    // ---- native probes ----

    /** Returns the WTSConnectState of the current session, or null when the query is unavailable. */
    static Integer queryConnectState() {
        if (WTS == null) return null;
        Pointer p = null;
        try {
            PointerByReference pref = new PointerByReference();
            IntByReference bytes = new IntByReference();
            if (!WTS.WTSQuerySessionInformationW(null, WTS_CURRENT_SESSION, WTS_CONNECT_STATE_CLASS, pref, bytes)) return null;
            p = pref.getValue();
            if (p == null) return null;
            return p.getInt(0);
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) { try { WTS.WTSFreeMemory(p); } catch (Throwable ignore) { } }
        }
    }

    /** Name of the current input desktop ("Default", "Winlogon", ...) or null when it cannot be opened/queried. */
    static String inputDesktopName() {
        if (U32 == null) return null;
        Pointer h = null;
        try {
            h = U32.OpenInputDesktop(0, false, DESKTOP_READOBJECTS);
            if (h == null) return null;
            Memory buf = new Memory(1024);
            IntByReference needed = new IntByReference();
            if (!U32.GetUserObjectInformationW(h, UOI_NAME, buf, 1024, needed)) return null;
            return buf.getWideString(0);
        } catch (Throwable t) {
            return null;
        } finally {
            if (h != null) { try { U32.CloseDesktop(h); } catch (Throwable ignore) { } }
        }
    }

    /**
     * Null when the desktop looks capturable; otherwise a diagnostic reason. Called before sending accept.
     * Note: a failure to query WTS is treated as "unknown" and the remaining checks still decide.
     */
    static String unavailableReason() {
        Integer state = queryConnectState();
        if (state != null && !isActiveState(state)) {
            return "会话状态不是 WTSActive (state=" + state + ")";
        }
        String desk = inputDesktopName();
        if (desk == null) return "无法打开当前输入桌面 (OpenInputDesktop/GetUserObjectInformation 失败)";
        if (isLockedDesktopName(desk)) return "当前输入桌面为锁屏桌面 (" + desk + ")";
        if (!GdiScreenCapturer.isCaptureAvailable()) return "GDI BitBlt 64x64 预检失败";
        return null;
    }
}
