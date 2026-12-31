package com.xk.remote;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Per-user Windows auto-start via HKCU\...\Run (no admin rights needed, easy to remove). */
public final class AutoStart {
    private AutoStart() {}

    private static final String RUN_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    private static final String VALUE_NAME = "YanYuRemote";
    private static volatile String lastError = "";

    public static String lastError() { return lastError; }

    public static boolean isRegistered() {
        if (!isWindows()) return false;
        try {
            Process p = new ProcessBuilder("reg", "query", RUN_KEY, "/v", VALUE_NAME)
                .redirectErrorStream(true).start();
            boolean ok = p.waitFor() == 0;
            drain(p);
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** Adds or removes the Run entry. Returns true when the registry now matches the requested state. */
    public static synchronized boolean setEnabled(boolean on, Config cfg, File configDir) {
        lastError = "";
        if (!isWindows()) {
            lastError = "当前系统不支持开机自启";
            return false;
        }
        try {
            if (!on) {
                if (!isRegistered()) return true;
                Process p = new ProcessBuilder("reg", "delete", RUN_KEY, "/v", VALUE_NAME, "/f")
                    .redirectErrorStream(true).start();
                String out = drain(p);
                int code = p.waitFor();
                if (code == 0 || !isRegistered()) return true;
                lastError = "移除开机自启失败" + (out.isEmpty() ? "" : "：" + out);
                return false;
            }
            String command = buildCommand(cfg, configDir);
            ProcessBuilder pb = new ProcessBuilder("reg", "add", RUN_KEY, "/v", VALUE_NAME, "/t", "REG_SZ", "/d", command, "/f");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = drain(p);
            int code = p.waitFor();
            if (code == 0 && isRegistered()) return true;
            lastError = "设置开机自启失败" + (out.isEmpty() ? "" : "：" + out);
            return false;
        } catch (Exception e) {
            lastError = "设置开机自启失败：" + e.getMessage();
            return false;
        }
    }

    static String buildCommand(Config cfg, File configDir) {
        String exe = new File(System.getProperty("java.home"), "bin" + File.separator + "javaw.exe").getAbsolutePath();
        if (!new File(exe).isFile()) exe = new File(System.getProperty("java.home"), "bin" + File.separator + "java.exe").getAbsolutePath();
        StringBuilder cp = new StringBuilder();
        String raw = System.getProperty("java.class.path", "");
        for (String part : raw.split(File.pathSeparator)) {
            if (part.isEmpty()) continue;
            if (cp.length() > 0) cp.append(File.pathSeparator);
            if (part.endsWith("*")) {
                File dir = new File(part.substring(0, part.length() - 1));
                cp.append(dir.getAbsolutePath()).append(File.separator).append("*");
            } else {
                cp.append(new File(part).getAbsolutePath());
            }
        }
        return "\"" + exe + "\" -Dfile.encoding=UTF-8 -Dsun.java2d.uiScale=1.0 -Dxk.config.dir=\"" + configDir.getAbsolutePath()
            + "\" -cp \"" + cp + "\" com.xk.remote.Main";
    }

    private static String drain(Process p) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(line.trim());
            }
        } catch (Exception ignore) { }
        String s = sb.toString().trim();
        // reg.exe output on Chinese Windows may be GBK; the text is only used as a diagnostic suffix.
        return s.length() > 160 ? s.substring(0, 160) : s;
    }
}
