package com.xk.remote;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Local TCP listener scanner (netstat -ano + ProcessHandle exe/name). Purely local; never sends data anywhere. */
final class LocalServiceScanner {
    private LocalServiceScanner() {}

    static final class Service {
        final int port, pid; final String name, exe; final boolean system;
        Service(int port, int pid, String name, String exe, boolean system) {
            this.port = port; this.pid = pid; this.name = name; this.exe = exe; this.system = system;
        }
    }

    /** Parses netstat -ano output; returns LISTENING rows (port, pid). Pure function for tests. */
    static List<int[]> parseNetstat(String text) {
        List<int[]> out = new ArrayList<>();
        if (text == null) return out;
        for (String line : text.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.toUpperCase(Locale.ROOT).startsWith("TCP")) continue;
            String[] p = t.split("\\s+");
            if (p.length < 5) continue;
            if (!"LISTENING".equalsIgnoreCase(p[3])) continue;
            int colon = p[1].lastIndexOf(':');
            if (colon < 0) continue;
            try {
                int port = Integer.parseInt(p[1].substring(colon + 1));
                int pid = Integer.parseInt(p[4]);
                if (port > 0 && port <= 65535 && pid >= 0) out.add(new int[] { port, pid });
            } catch (Exception ignore) { }
        }
        return out;
    }

    /** Scans local TCP listeners (tcp + tcpv6) and resolves process name/exe; self/system rows flagged/filtered. */
    static List<Service> scan() { return scanWithSelf(false); }

    static List<Service> scanRaw() { return scanWithSelf(true); }

    private static List<Service> scanWithSelf(boolean includeSystemAndSelf) {
        List<int[]> raw = new ArrayList<>();
        for (String proto : new String[] { "tcp", "tcpv6" }) {
            try {
                Process p = new ProcessBuilder("netstat", "-ano", "-p", proto).redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes(), Charset.defaultCharset());
                p.waitFor();
                raw.addAll(parseNetstat(out));
            } catch (Exception ignore) { }
        }
        int self = (int) ProcessHandle.current().pid();
        Set<String> seen = new LinkedHashSet<>();
        List<Service> out = new ArrayList<>();
        for (int[] row : raw) {
            int port = row[0], pid = row[1];
            String key = pid + ":" + port;
            if (!seen.add(key)) continue;
            String name = "pid-" + pid, exe = "";
            Optional<ProcessHandle> ph = ProcessHandle.of(pid);
            if (ph.isPresent()) {
                try {
                    ProcessHandle.Info in = ph.get().info();
                    exe = in.command().orElse("");
                    String cmd = in.command().orElse("");
                    if (!cmd.isEmpty()) {
                        int s = Math.max(cmd.lastIndexOf('/'), cmd.lastIndexOf('\\'));
                        name = s >= 0 ? cmd.substring(s + 1) : cmd;
                    }
                } catch (Exception ignore) { }
            }
            boolean sys = pid <= 4 || pid == self || name.equalsIgnoreCase("System") || name.equalsIgnoreCase("Registry")
                || name.equalsIgnoreCase("smss.exe") || name.equalsIgnoreCase("csrss.exe")
                || name.equalsIgnoreCase("wininit.exe") || name.equalsIgnoreCase("services.exe")
                || name.equalsIgnoreCase("lsass.exe") || name.equalsIgnoreCase("winlogon.exe");
            if (!includeSystemAndSelf && sys) continue;
            out.add(new Service(port, pid, name, exe, sys));
        }
        out.sort((a, b) -> Integer.compare(a.port, b.port));
        return out;
    }

    /** Legal alias: lowercase [a-z0-9_-], .exe stripped; duplicate -> base-<port>. */
    static String aliasFor(String processName, int port, Set<String> existing) {
        String base = processName == null ? "" : processName.toLowerCase(Locale.ROOT).trim();
        if (base.endsWith(".exe")) base = base.substring(0, base.length() - 4);
        base = base.replaceAll("[^a-z0-9_-]", "-").replaceAll("-+", "-").replaceAll("^-+|-+$", "");
        if (base.isEmpty()) base = "svc";
        if (!Character.isLetter(base.charAt(0))) base = "svc-" + base;
        if (base.length() > 24) base = base.substring(0, 24);
        String alias = base;
        if (existing != null && existing.contains(alias)) alias = base + "-" + port;
        int n = 2;
        while (existing != null && existing.contains(alias)) alias = base + "-" + port + "-" + (n++);
        return alias;
    }
}
