package com.xk.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Automatic reverse SSH tunnels for account tunnel ports. After login it polls GET /api/v1/account/tunnel every
 * 15s (and on mapping changes), builds one OpenSSH command with -R forwards for this device's rdpPort (to 3389)
 * and every enabled mapping (tunnelPort -> targetPort), spawns ssh.exe as a long-running child, reconnects with
 * 2-5s backoff if it exits, and restarts only its own ssh process when the forward set changes.
 * Old run_tunnel.cmd forwards (13489/18899/18900/18080) are skipped (never killed) so the old tunnel keeps running.
 */
final class TunnelManager {
    static final int[] OLD_TUNNEL_PORTS = { 13489, 18899, 18900, 18080 };

    static final class Forward {
        final int port;
        final int targetPort;
        final String kind; // "device-rdp" | "mapping"
        Forward(int port, int targetPort, String kind) { this.port = port; this.targetPort = targetPort; this.kind = kind; }
        String arg() { return "127.0.0.1:" + port + ":127.0.0.1:" + targetPort; }
    }

    private final Config cfg;
    private final Consumer<String> log;
    private final boolean dryRun;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "tunnel-mgr");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean ticking = new AtomicBoolean(false);
    private final List<Forward> currentForwards = new CopyOnWriteArrayList<>();
    private final List<String> skippedOld = new CopyOnWriteArrayList<>();

    private volatile boolean started = false;
    private volatile ScheduledFuture<?> pollFuture;
    private volatile Process proc;
    private volatile long procGen = 0;
    private volatile long generation = 0;
    private volatile String currentKey = "";
    private volatile String state = "stopped";
    private volatile String lastError = "";
    private volatile long lastStartAt = 0;
    private volatile long nextRetryAt = 0;
    private volatile int consecutiveFailures = 0;
    private volatile String lastStatusLog = "";

    TunnelManager(Config cfg, Consumer<String> log) { this(cfg, log, false); }

    TunnelManager(Config cfg, Consumer<String> log, boolean dryRun) {
        this.cfg = cfg;
        this.log = log == null ? s -> { } : log;
        this.dryRun = dryRun;
    }

    // ------------------------------------------------------------------ pure builders (unit-testable)

    static boolean isOldTunnelPort(int port) {
        for (int p : OLD_TUNNEL_PORTS) if (p == port) return true;
        return false;
    }

    /** Parses account/tunnel: this device's rdpPort -> 3389 plus enabled mappings tunnelPort -> targetPort. */
    static List<Forward> computeForwards(JsonObject body, String localDeviceId, List<String> skippedOut) {
        TreeMap<Integer, Forward> out = new TreeMap<>();
        if (body != null) {
            JsonArray devices = body.has("devices") && body.get("devices").isJsonArray() ? body.getAsJsonArray("devices") : new JsonArray();
            for (JsonElement el : devices) {
                if (el == null || !el.isJsonObject()) continue;
                JsonObject d = el.getAsJsonObject();
                String id = str(d, "id", "");
                if (localDeviceId != null && !localDeviceId.isEmpty() && !localDeviceId.equals(id)) continue;
                int rdp = intVal(d, "rdpPort", -1);
                addForward(out, rdp, 3389, "device-rdp", skippedOut);
            }
            JsonArray mappings = body.has("mappings") && body.get("mappings").isJsonArray() ? body.getAsJsonArray("mappings") : new JsonArray();
            for (JsonElement el : mappings) {
                if (el == null || !el.isJsonObject()) continue;
                JsonObject m = el.getAsJsonObject();
                boolean enabled = !m.has("enabled") || m.get("enabled").isJsonNull() || m.get("enabled").getAsBoolean();
                if (!enabled) continue;
                addForward(out, intVal(m, "tunnelPort", -1), intVal(m, "targetPort", -1), "mapping", skippedOut);
            }
        }
        return new ArrayList<>(out.values());
    }

    private static void addForward(TreeMap<Integer, Forward> out, int port, int targetPort, String kind, List<String> skippedOut) {
        if (port <= 0 || targetPort <= 0) return;
        if (isOldTunnelPort(port)) {
            if (skippedOut != null && !skippedOut.contains(String.valueOf(port))) skippedOut.add(String.valueOf(port));
            return;
        }
        if (out.containsKey(port)) return; // duplicate remote bind port: keep first
        out.put(port, new Forward(port, targetPort, kind));
    }

    static String resolveHost(Config cfg) {
        String h = cfg.tunnelSshHost == null ? "" : cfg.tunnelSshHost.trim();
        if (!h.isEmpty()) return h;
        try {
            URI u = URI.create(Theme.normalizeBase(cfg.apiBase));
            if (u.getHost() != null && !u.getHost().isEmpty()) return u.getHost();
        } catch (Exception ignore) { }
        String b = cfg.apiBase == null ? "" : cfg.apiBase.replaceFirst("^[a-zA-Z]+://", "");
        int slash = b.indexOf('/');
        if (slash >= 0) b = b.substring(0, slash);
        return b;
    }

    /** Data directory shared with config.json/app.log (YOUR_DATA_DIR on Windows when D: exists, see Config.dataDir()). */
    static String appDataDir() {
        return Config.dataDir().getAbsolutePath();
    }

    static String resolveKey(Config cfg) {
        String configured = cfg.tunnelSshKey == null ? "" : cfg.tunnelSshKey.trim();
        String appKey = appDataDir() + File.separator + "tunnel_key";
        if (!configured.isEmpty() && new File(configured).isFile()) return configured;
        if (new File(appKey).isFile()) return appKey;
        return configured.isEmpty() ? appKey : configured;
    }

    static String resolveKnownHosts(Config cfg) {
        String k = cfg.tunnelKnownHosts == null ? "" : cfg.tunnelKnownHosts.trim();
        if (!k.isEmpty()) return k;
        return appDataDir() + File.separator + "known_hosts";
    }

    static String sshExe() {
        File f = new File("C:\\Windows\\System32\\OpenSSH\\ssh.exe");
        return f.isFile() ? f.getAbsolutePath() : "ssh";
    }

    /** Builds OpenSSH arguments (without the executable and without the final user@host). */
    static List<String> buildSshArgs(Config cfg, List<Forward> forwards) {
        List<String> a = new ArrayList<>();
        a.add("-i"); a.add(resolveKey(cfg));
        a.add("-N"); a.add("-T");
        a.add("-p"); a.add(String.valueOf(cfg.tunnelSshPort > 0 ? cfg.tunnelSshPort : 22));
        a.add("-o"); a.add("BatchMode=yes");
        a.add("-o"); a.add("ExitOnForwardFailure=yes");
        a.add("-o"); a.add("ServerAliveInterval=30");
        a.add("-o"); a.add("ServerAliveCountMax=3");
        a.add("-o"); a.add("StrictHostKeyChecking=accept-new");
        a.add("-o"); a.add("UserKnownHostsFile=" + resolveKnownHosts(cfg));
        for (Forward f : forwards) { a.add("-R"); a.add(f.arg()); }
        a.add(sshTarget(cfg));
        return a;
    }

    static String sshTarget(Config cfg) {
        String user = cfg.tunnelSshUser == null || cfg.tunnelSshUser.trim().isEmpty() ? "root" : cfg.tunnelSshUser.trim();
        return user + "@" + resolveHost(cfg);
    }

    static String forwardSummary(List<Forward> forwards) {
        if (forwards == null || forwards.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Forward f : forwards) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(f.port).append("→").append(f.targetPort);
        }
        return sb.toString();
    }

    private String keyFor(List<Forward> forwards) {
        StringBuilder sb = new StringBuilder();
        sb.append(sshTarget(cfg)).append('|').append(cfg.tunnelSshPort).append('|').append(resolveKey(cfg))
            .append('|').append(resolveKnownHosts(cfg));
        for (Forward f : forwards) sb.append('|').append(f.arg());
        return sb.toString();
    }

    // ------------------------------------------------------------------ lifecycle

    synchronized void start() {
        if (started) return;
        started = true;
        pollFuture = scheduler.scheduleWithFixedDelay(this::safeTick, 0, 15, TimeUnit.SECONDS);
        logMsg("隧道管理: 已启动（每 15 秒刷新账户隧道端口；tunnelEnabled=" + cfg.tunnelEnabled + "）");
    }

    synchronized void stop() {
        if (!started && proc == null) return;
        started = false;
        try { if (pollFuture != null) pollFuture.cancel(false); } catch (Exception ignore) { }
        pollFuture = null;
        generation++;
        killOwnSsh("停止隧道管理");
        state = "stopped";
        lastError = "";
        currentKey = "";
        currentForwards.clear();
        skippedOld.clear();
        logMsg("隧道管理: 已停止");
    }

    void shutdown() {
        stop();
        scheduler.shutdownNow();
    }

    /** Immediate refresh (used after login and after mapping create/toggle/delete). */
    void refreshNow() {
        if (!started) return;
        scheduler.execute(this::safeTick);
    }

    private void safeTick() {
        try { tick(); } catch (Throwable t) { state = "error"; lastError = "隧道刷新异常：" + t.getMessage(); logStatus("隧道管理: " + lastError); }
    }

    private void tick() {
        if (!started) return;
        if (!ticking.compareAndSet(false, true)) return;
        try {
            if (!cfg.tunnelEnabled) {
                killOwnSsh("配置关闭");
                state = "disabled"; lastError = ""; currentKey = ""; currentForwards.clear(); skippedOld.clear();
                logStatus("隧道管理: 已在配置中关闭（tunnelEnabled=false），不建立新隧道");
                return;
            }
            final String token = cfg.token;
            if (token == null || token.isEmpty()) {
                killOwnSsh("未登录");
                state = "no_token"; lastError = ""; currentKey = ""; currentForwards.clear();
                return;
            }
            final long gen = ++generation;
            final String base = cfg.apiBase;
            ApiClient.accountTunnel(base, token, new ApiClient.Cb() {
                @Override public void ok(final JsonObject body) {
                    scheduler.execute(() -> {
                        if (!started || gen != generation) return;
                        try { applyTunnelBody(body); } catch (Throwable t) { state = "error"; lastError = "解析隧道端口失败：" + t.getMessage(); logStatus("隧道管理: " + lastError); }
                    });
                }
                @Override public void fail(final String message) {
                    scheduler.execute(() -> {
                        if (!started || gen != generation) return;
                        lastError = "获取隧道端口失败：" + message;
                        if (!"running".equals(state) && !"starting".equals(state)) state = "error";
                        logStatus("隧道管理: " + lastError);
                    });
                }
            });
        } finally {
            ticking.set(false);
        }
    }

    private void applyTunnelBody(JsonObject body) {
        List<String> skipped = new ArrayList<>();
        List<Forward> forwards = computeForwards(body, cfg.id, skipped);
        currentForwards.clear();
        currentForwards.addAll(forwards);
        if (!skipped.equals(skippedOld)) {
            skippedOld.clear();
            skippedOld.addAll(skipped);
            if (!skipped.isEmpty()) {
                logMsg("隧道管理: 跳过旧隧道已占用端口 " + String.join(",", skipped) + "（保留旧 run_tunnel.cmd 进程，不杀）");
            }
        }
        if (forwards.isEmpty()) {
            killOwnSsh("没有可转发的端口");
            currentKey = ""; state = "no_forwards"; lastError = "";
            logStatus("隧道管理: 当前没有可转发的端口（未绑定本机设备或没有启用的映射）");
            return;
        }
        String key = keyFor(forwards);
        Process p = proc;
        long now = System.currentTimeMillis();
        if (key.equals(currentKey) && p != null && p.isAlive()) {
            if (!"running".equals(state)) { state = "running"; lastError = ""; }
            return;
        }
        if (key.equals(currentKey) && p == null && !dryRun && now < nextRetryAt) {
            scheduleRefresh(nextRetryAt - now);
            return;
        }
        if (p != null && p.isAlive()) {
            logMsg("隧道管理: 转发端口集合或参数变化，重启本工具的 ssh 进程（旧转发 " + forwardSummaryFromKey() + " → 新转发 " + forwardSummary(forwards) + "）");
            killOwnSsh("参数变化");
        } else if (!key.equals(currentKey)) {
            consecutiveFailures = 0;
            nextRetryAt = 0;
        }
        currentKey = key;
        startProcess(forwards, key);
    }

    private String forwardSummaryFromKey() {
        return forwardSummary(currentForwards);
    }

    private void startProcess(List<Forward> forwards, String key) {
        if (!started || !cfg.tunnelEnabled) return;
        if (dryRun) {
            state = "running"; lastError = ""; consecutiveFailures = 0; nextRetryAt = 0;
            logStatus("隧道管理(dry-run): 将运行 ssh 转发 " + forwardSummary(forwards));
            return;
        }
        String keyPath = resolveKey(cfg);
        if (keyPath == null || keyPath.isEmpty() || !new File(keyPath).isFile()) {
            state = "error";
            lastError = "SSH 私钥不存在：" + keyPath;
            logStatus("隧道管理: " + lastError);
            nextRetryAt = System.currentTimeMillis() + 5000;
            scheduleRefresh(5000);
            return;
        }
        try {
            File kh = new File(resolveKnownHosts(cfg));
            if (kh.getParentFile() != null && !kh.getParentFile().exists()) kh.getParentFile().mkdirs();
            List<String> cmd = new ArrayList<>();
            cmd.add(sshExe());
            cmd.addAll(buildSshArgs(cfg, forwards));
            if (cfg.tunnelSshPort != 22) {
                // extra explanation only in logs; -p already in args
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            final Process np = pb.start();
            final long myGen = ++procGen;
            proc = np;
            lastStartAt = System.currentTimeMillis();
            state = "starting";
            lastError = "";
            nextRetryAt = 0;
            logMsg("隧道管理: 启动 ssh（PID " + pidOf(np) + "）转发 " + forwardSummary(forwards)
                + " → " + sshTarget(cfg) + ":" + (cfg.tunnelSshPort > 0 ? cfg.tunnelSshPort : 22));

            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(np.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        String t = line.trim();
                        if (!t.isEmpty()) logMsg("隧道 ssh: " + t);
                    }
                } catch (Exception ignore) { }
            }, "tunnel-ssh-out");
            reader.setDaemon(true);
            reader.start();

            Thread watcher = new Thread(() -> {
                int code = -1;
                try { code = np.waitFor(); } catch (Exception ignore) { }
                if (!started || proc != np || myGen != procGen) return; // stale / stopped / replaced
                proc = null;
                long lived = System.currentTimeMillis() - lastStartAt;
                if (lived < 5000) consecutiveFailures++; else consecutiveFailures = 0;
                int delayMs = Math.min(5000, 2000 + 1000 * Math.max(0, Math.min(3, consecutiveFailures - 1)));
                nextRetryAt = System.currentTimeMillis() + delayMs;
                state = "error";
                lastError = "ssh 已退出（退出码 " + code + "），" + (delayMs / 1000) + "s 后重连";
                logMsg("隧道管理: " + lastError);
                scheduleRefresh(delayMs);
            }, "tunnel-ssh-watch");
            watcher.setDaemon(true);
            watcher.start();

            scheduler.schedule(() -> {
                if (started && proc == np && np.isAlive() && cfg.tunnelEnabled) {
                    state = "running"; lastError = ""; consecutiveFailures = 0;
                    logStatus("隧道管理: 运行中 · 转发 " + forwardSummary(currentForwards));
                }
            }, 1500, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            state = "error";
            lastError = "启动 ssh 失败：" + t.getMessage();
            logMsg("隧道管理: " + lastError);
            consecutiveFailures++;
            int delayMs = Math.min(5000, 2000 + 1000 * Math.max(0, Math.min(3, consecutiveFailures - 1)));
            nextRetryAt = System.currentTimeMillis() + delayMs;
            scheduleRefresh(delayMs);
        }
    }

    private static long pidOf(Process p) {
        try { return p.pid(); } catch (Throwable t) { return -1; }
    }

    private void scheduleRefresh(long delayMs) {
        if (!started) return;
        try {
            scheduler.schedule(() -> { if (started) safeTick(); }, Math.max(100, delayMs), TimeUnit.MILLISECONDS);
        } catch (Exception ignore) { }
    }

    /** Kills only the ssh process spawned by this manager; never touches the user's old run_tunnel.cmd ssh. */
    private void killOwnSsh(String reason) {
        Process p = proc;
        proc = null;
        ++procGen; // invalidate watcher
        if (p != null) {
            try { p.destroy(); } catch (Exception ignore) { }
            try { if (!p.waitFor(400, TimeUnit.MILLISECONDS)) p.destroyForcibly(); } catch (Exception ignore) { }
            logMsg("隧道管理: 结束本工具启动的 ssh 进程（" + reason + "）");
        }
    }

    // ------------------------------------------------------------------ status

    String statusSummary() {
        String st;
        switch (state) {
            case "running": st = "运行中"; break;
            case "starting": st = "启动中"; break;
            case "error": st = "错误"; break;
            case "disabled": st = "已禁用"; break;
            case "no_token": st = "未登录"; break;
            case "no_forwards": st = "无转发端口"; break;
            default: st = "未启动";
        }
        StringBuilder sb = new StringBuilder(st);
        String fw = forwardSummary(currentForwards);
        if (!fw.isEmpty() && ("running".equals(state) || "starting".equals(state) || "error".equals(state))) {
            sb.append(" · 转发 ").append(fw);
        }
        if (!skippedOld.isEmpty()) sb.append(" · 已跳过旧隧道端口 ").append(String.join(",", skippedOld));
        if (lastError != null && !lastError.isEmpty()) sb.append(" · ").append(lastError);
        return sb.toString();
    }

    String stateForTest() { return state; }
    List<Forward> currentForwardsForTest() { return new ArrayList<>(currentForwards); }

    private void logMsg(String s) { try { log.accept(s); } catch (Exception ignore) { } }

    private void logStatus(String s) {
        if (s == null || s.equals(lastStatusLog)) return;
        lastStatusLog = s;
        logMsg(s);
    }

    private static String str(JsonObject o, String key, String def) {
        return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }

    private static int intVal(JsonObject o, String key, int def) {
        try { return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsInt() : def; }
        catch (Exception e) { return def; }
    }
}
