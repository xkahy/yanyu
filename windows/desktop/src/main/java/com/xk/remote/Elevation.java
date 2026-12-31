package com.xk.remote;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;

/**
 * Admin-privilege helpers. Java Robot / SendInput from a Medium-integrity process is silently dropped by
 * UIPI when the foreground window is an elevated (administrator) app. Relaunching with ShellExecuteW("runas")
 * gives the whole process High integrity so keyboard/mouse injection reaches those windows.
 * (The UAC secure desktop itself still cannot be driven by SendInput, even elevated.)
 */
final class Elevation {
    private Elevation() {}

    interface Kernel32 extends Library {
        Kernel32 INSTANCE = Native.load("kernel32", Kernel32.class);
        Pointer GetCurrentProcess();
        boolean CloseHandle(Pointer hObject);
    }

    interface Advapi32 extends Library {
        Advapi32 INSTANCE = Native.load("advapi32", Advapi32.class);
        boolean OpenProcessToken(Pointer processHandle, int desiredAccess, PointerByReference tokenHandle);
        boolean GetTokenInformation(Pointer tokenHandle, int tokenInformationClass, Pointer info, int infoLength, IntByReference returnLength);
    }

    interface Shell32 extends Library {
        Shell32 INSTANCE = Native.load("shell32", Shell32.class);
        Pointer ShellExecuteW(Pointer hwnd, com.sun.jna.WString lpOperation, com.sun.jna.WString lpFile,
                              com.sun.jna.WString lpParameters, com.sun.jna.WString lpDirectory, int nShowCmd);
    }

    private static final Kernel32 K; private static final Advapi32 A; private static final Shell32 S;
    static {
        Kernel32 k = null; Advapi32 a = null; Shell32 s = null;
        try { k = Kernel32.INSTANCE; } catch (Throwable ignore) { }
        try { a = Advapi32.INSTANCE; } catch (Throwable ignore) { }
        try { s = Shell32.INSTANCE; } catch (Throwable ignore) { }
        K = k; A = a; S = s;
    }

    private static volatile Boolean cachedElevated = null;

    /** True when the current process token has TokenElevation == 1. */
    static boolean isElevated() {
        Boolean c = cachedElevated;
        if (c != null) return c;
        boolean result = false;
        Pointer token = null;
        try {
            if (K != null && A != null) {
                PointerByReference pref = new PointerByReference();
                if (A.OpenProcessToken(K.GetCurrentProcess(), 0x0008 /* TOKEN_QUERY */, pref)) {
                    token = pref.getValue();
                    if (token != null) {
                        Memory m = new Memory(4);
                        IntByReference len = new IntByReference();
                        if (A.GetTokenInformation(token, 20 /* TokenElevation */, m, 4, len)) {
                            result = m.getInt(0) != 0;
                        }
                    }
                }
            }
        } catch (Throwable ignore) { } finally {
            if (token != null && K != null) { try { K.CloseHandle(token); } catch (Throwable ignore) { } }
        }
        cachedElevated = result;
        return result;
    }

    static String statusText() {
        return isElevated() ? "已以管理员身份运行" : "当前未以管理员身份运行";
    }

    /** Test hook: forget the cached token result (elevation cannot change inside one process). */
    static void clearCacheForTest() { cachedElevated = null; }

    /**
     * Launches the current command/elevated copy via ShellExecuteW("runas") and appends --elevated.
     * Returns true when the elevated process was started (ShellExecute result > 32). The caller should exit.
     */
    static boolean relaunchElevated() {
        // 1.7.27: an already-elevated instance must never request UAC / re-spawn itself again
        if (isElevated()) return false;
        if (S == null) return false;
        try {
            ProcessHandle self = ProcessHandle.current();
            String cmd = self.info().command().orElse(null);
            if (cmd == null || cmd.trim().isEmpty()) return false;
            String[] oldArgs = self.info().arguments().orElse(new String[0]);
            StringBuilder params = new StringBuilder();
            for (String a : oldArgs) {
                if (a == null || "--elevated".equals(a)) continue;
                // smoke/selftest must never trigger a UAC relaunch
                if ("--ui-smoke".equals(a) || "--selftest".equals(a)) return false;
                if (params.length() > 0) params.append(' ');
                params.append(quoteArg(a));
            }
            if (params.length() > 0) params.append(' ');
            params.append("--elevated");
            String dir = System.getProperty("user.dir");
            Pointer r = S.ShellExecuteW(null, new com.sun.jna.WString("runas"), new com.sun.jna.WString(cmd),
                new com.sun.jna.WString(params.toString()), dir == null ? null : new com.sun.jna.WString(dir), 1 /* SW_SHOWNORMAL */);
            long code = r == null ? 0 : Pointer.nativeValue(r);
            return code > 32;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Quotes one Windows command-line argument (backslash/quote rules for CommandLineToArgvW). */
    static String quoteArg(String arg) {
        if (arg == null) return "\"\"";
        if (!arg.isEmpty() && !arg.matches(".*[\\s\"].*")) return arg;
        StringBuilder sb = new StringBuilder("\"");
        int backslashes = 0;
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c == '\\') { backslashes++; }
            else if (c == '"') {
                for (int k = 0; k < backslashes * 2 + 1; k++) sb.append('\\');
                sb.append('"');
                backslashes = 0;
            } else {
                for (int k = 0; k < backslashes; k++) sb.append('\\');
                backslashes = 0;
                sb.append(c);
            }
        }
        for (int k = 0; k < backslashes * 2; k++) sb.append('\\');
        sb.append('"');
        return sb.toString();
    }
}
