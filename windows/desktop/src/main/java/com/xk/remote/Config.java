package com.xk.remote;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/** Local device configuration (persisted as config.json in the app data dir). */
public class Config {
    public String id;
    public String secret;
    public String pairCode;
    public String name;
    public String signalUrl = "wss://remote.example.com/signal/ws";
    public List<Ice> iceServers = defaultIce();

    // ---- YanYu account / desktop UI preferences (kept backward compatible with old configs) ----
    public String apiBase = "https://remote.example.com";
    public String token;
    public String username;
    public String email;
    /** "admin" gives extra project-admin links; ordinary accounts are "user". */
    public String role = "user";
    public boolean rememberAccount = true;
    public String savedAccount = "";
    /** 1 = legacy 3-tier indexing (30/60/4K120); 2 = 5-tier (720P30/1080P30/1080P60/1080P120/4K120). */
    public int qualitySchema = 1;
    public int defaultQuality = 0;
    public boolean autoStart = false;
    public boolean minimizeTray = false;
    /** At GUI startup, if not elevated and this is on, relaunch via ShellExecuteW("runas") after one UAC prompt. */
    public boolean autoElevate = true;
    /** Accepted user-agreement version (e.g. "1.0"); empty/missing/older triggers the first-run gate. */
    public String agreementVersion = "";
    /** Video encoder mode: auto (try bridge then fallback), bridge (NVENC bridge, fallback on failure), native (old H264Only path). */
    public String encoderMode = "auto";
    /** Update checker: auto check after startup (24h prompt throttle); manual checks are always allowed. */
    public boolean autoCheckUpdate = true;
    /** Automatically turn off the host monitor at session start (default false). */
    public boolean autoScreenOff = false;
    /** P0 isolation switches: physical audio loopback track, WGC capture, and static-grace repeat frame cap. */
    public boolean audioLoopback = true;
    public boolean wgcEnabled = true;
    /** 1.6.4: manual "game mode (force >=10M)" switch on the host settings page; HostEngine reads it every second. */
    public boolean gameModeForce = false;
    /** 0 default = repeat at the CURRENT target fps (30→30, 60→60, 120→120, dynamically following); >0 = cap at min(target, cap); <0 = old stable 1s keepalive. */
    public int staticKeepFpsCap = 0;
    public boolean audioLoopbackEnabled() {
        String p = System.getProperty("xk.audio.loopback");
        return p != null ? Boolean.parseBoolean(p) : audioLoopback;
    }
    public boolean wgcCaptureEnabled() {
        String p = System.getProperty("xk.wgc.enabled");
        return p != null ? Boolean.parseBoolean(p) : wgcEnabled;
    }
    /** Seconds to keep pushing duplicate frames at normal cadence on a static screen before 1fps keepalive (0=old). */
    public int staticGraceSeconds = 120;
    public long lastUpdatePromptAt = 0L;
    /** Programs observed by the local port scanner (exe path/name/last port/work dir) for later restart. */
    public java.util.List<KnownService> knownServices = new java.util.ArrayList<>();
    public static class KnownService {
        public String exePath = "", name = "", workDir = "";
        public int lastPort = 0;
    }

    // ---- reverse SSH tunnel manager (auto ssh -R for account tunnel ports) ----
    public boolean tunnelEnabled = true;
    public String tunnelSshUser = "root";
    /** Empty -> host part of apiBase (e.g. remote.example.com). */
    public String tunnelSshHost = "";
    public int tunnelSshPort = 22;
    /** Private key path; empty/missing falls back to <dataDir>\\tunnel_key (YOUR_DATA_DIR on Windows when D: exists). */
    public String tunnelSshKey = "YOUR_SSH_KEY_PATH";
    /** Empty -> <dataDir>\\known_hosts. */
    public String tunnelKnownHosts = "";
    public List<Recent> recent = new ArrayList<>();
    public String keepUser = "xk";
    /** Whether lock-screen fallback (auto RDP keepalive when the host reports no_screen) is allowed. */
    public boolean keepaliveEnabled = false;
    /**
     * Host-side file access offered to the controller in a remote session (file browse/download/upload over the
     * existing "xk" DataChannel). Empty (default) = whole machine: all local fixed/removable disks are browsable and
     * the controller does not need anything pre-configured on the host. Non-empty = restricted to that folder
     * (optional advanced setting; the host must have chosen it). -Dxk.fileshare.root overrides this when non-empty.
     */
    public String fileShareRoot = "";
    /** Obfuscated Windows password for the RDP keepalive (kept so the last value can be reused). */
    public String keepPass = "";

    public static class Recent {
        public String id;
        public String name;
        public long lastUsed;
        public boolean lan;

        public Recent() {}
        public Recent(String id, String name, long lastUsed, boolean lan) {
            this.id = id; this.name = name; this.lastUsed = lastUsed; this.lan = lan;
        }
    }

    /**
     * Effective host file-access root: -Dxk.fileshare.root overrides config when non-empty. Empty = whole machine
     * (all local fixed/removable disks); non-empty = restricted to that folder.
     */
    public String effectiveFileShareRoot() {
        String p = System.getProperty("xk.fileshare.root");
        if (p != null && !p.trim().isEmpty()) return p.trim();
        return fileShareRoot == null ? "" : fileShareRoot.trim();
    }

    /** True when the host restricts file access to a configured folder; false = the whole-machine default. */
    public boolean fileShareRestricted() { return !effectiveFileShareRoot().isEmpty(); }

    /** File access is always offered now: empty fileShareRoot means whole-machine mode. Kept for compatibility. */
    public boolean fileShareEnabled() { return true; }

    public static final String DEFAULT_API_BASE = "https://remote.example.com";
    private static final String KEEP_KEY = "yanyu-remote-keepalive-v1";

    public void setKeepPassword(String plain) {
        keepPass = obfuscate(plain == null ? "" : plain);
    }

    public String getKeepPassword() {
        return deobfuscate(keepPass);
    }

    private static String obfuscate(String s) {
        if (s == null || s.isEmpty()) return "";
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        byte[] k = KEEP_KEY.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < b.length; i++) b[i] ^= k[i % k.length];
        return "b64:" + java.util.Base64.getEncoder().encodeToString(b);
    }

    private static String deobfuscate(String s) {
        if (s == null || s.isEmpty()) return "";
        try {
            if (!s.startsWith("b64:")) return s;
            byte[] b = java.util.Base64.getDecoder().decode(s.substring(4));
            byte[] k = KEEP_KEY.getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < b.length; i++) b[i] ^= k[i % k.length];
            return new String(b, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** Records a recent connection (newest first, at most 8 entries). */
    public void addRecent(String peerId, String peerName, boolean lan) {
        if (peerId == null || peerId.isEmpty()) return;
        if (recent == null) recent = new ArrayList<>();
        recent.removeIf(r -> r == null || peerId.equals(r.id));
        Recent r = new Recent(peerId, peerName, System.currentTimeMillis(), lan);
        recent.add(0, r);
        while (recent.size() > 8) recent.remove(recent.size() - 1);
    }

    public static class Ice {
        public List<String> urls = new ArrayList<>();
        public String username;
        public String password;
        public Ice(String url, String user, String pass) {
            urls.add(url); this.username = user; this.password = pass;
        }
        public Ice() {}
    }

    public static final String TURN_HOST = "203.0.113.10";
    public static final String TURN_USER = "CHANGE_ME_TURN_USER";
    public static final String TURN_PASS = "CHANGE_ME_TURN_PASS";

    public static List<Ice> defaultIce() {
        List<Ice> l = new ArrayList<>();
        l.add(new Ice("stun:" + TURN_HOST + ":3478", null, null));
        l.add(new Ice("turn:" + TURN_HOST + ":3478?transport=udp", TURN_USER, TURN_PASS));
        l.add(new Ice("turn:" + TURN_HOST + ":3478?transport=tcp", TURN_USER, TURN_PASS));
        return l;
    }

    private static final SecureRandom RND = new SecureRandom();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    // ------------------------------------------------------------------ data directory
    /** Explicit override (highest priority), e.g. -Dxk.config.dir=D:\some\dir. */
    public static final String CONFIG_DIR_PROPERTY = "xk.config.dir";
    /** Environment override, second priority. */
    public static final String DATA_DIR_ENV = "XKREMOTE_DATA_DIR";

    /** Resolution result: dir plus whether the D-drive default rule picked it (only that default migrates old data). */
    static final class ResolvedDir {
        final File dir;
        final boolean driveDefault;
        ResolvedDir(File dir, boolean driveDefault) { this.dir = dir; this.driveDefault = driveDefault; }
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    /** Old per-user data location: %APPDATA%\\XKRemote on Windows (falls back to ~/.xkremote), ~/.xkremote elsewhere. */
    public static File legacyDir() {
        if (isWindows()) {
            String appdata = System.getenv("APPDATA");
            if (appdata != null && !appdata.trim().isEmpty()) return new File(appdata.trim(), "XKRemote");
        }
        return new File(System.getProperty("user.home", "."), ".xkremote");
    }

    /**
     * Pure resolution (no filesystem mutation): -Dxk.config.dir > XKREMOTE_DATA_DIR > YOUR_DATA_DIR
     * (Windows and the D: drive exists as a directory) > legacy dir.
     */
    static ResolvedDir resolveDataDir(boolean windows, String prop, String env, File legacy, File dDrive) {
        if (prop != null && !prop.trim().isEmpty()) return new ResolvedDir(new File(prop.trim()), false);
        if (env != null && !env.trim().isEmpty()) return new ResolvedDir(new File(env.trim()), false);
        if (!windows) return new ResolvedDir(legacy, false);
        if (dDrive != null && dDrive.exists() && dDrive.isDirectory()) return new ResolvedDir(new File(dDrive, "XKRemote"), true);
        return new ResolvedDir(legacy, false);
    }

    static ResolvedDir resolveDataDir() {
        return resolveDataDir(isWindows(), System.getProperty(CONFIG_DIR_PROPERTY), System.getenv(DATA_DIR_ENV),
            legacyDir(), new File("D:\\"));
    }

    /**
     * Unified data directory for config.json, app.log, agreement files, tunnel keys, audio helpers and updates:
     * -Dxk.config.dir > XKREMOTE_DATA_DIR > YOUR_DATA_DIR (Windows, D: exists) > %APPDATA%\\XKRemote (non-Windows: ~/.xkremote).
     *
     * <p>First start on the D-drive default: when the new directory has no config.json yet but the legacy
     * %APPDATA%\\XKRemote\\config.json exists, the legacy directory content (config.json, agreement*.json,
     * knownServices inside config.json, tunnel_key, known_hosts, audio helpers, ...) is copied into the new
     * directory. The old directory is kept. On any failure the legacy directory is used instead (and logged to
     * data-migration.log there).</p>
     */
    public static File dataDir() {
        File legacy = legacyDir();
        ResolvedDir r = resolveDataDir(isWindows(), System.getProperty(CONFIG_DIR_PROPERTY), System.getenv(DATA_DIR_ENV),
            legacy, new File("D:\\"));
        if (!r.driveDefault) return r.dir;
        return prepareDriveDataDir(r.dir, legacy);
    }

    /** Backward-compatible name for {@link #dataDir()}. */
    public static File dir() { return dataDir(); }

    /** True when the data dir currently in use is the D-drive default (not overridden and not fallen back). */
    public static boolean isDriveDefaultDataDir() {
        File legacy = legacyDir();
        ResolvedDir r = resolveDataDir(isWindows(), System.getProperty(CONFIG_DIR_PROPERTY), System.getenv(DATA_DIR_ENV),
            legacy, new File("D:\\"));
        return r.driveDefault && dataDir().equals(r.dir);
    }

    /** Performs the D-drive first-run migration with fallback; package-private so tests can drive it with temp dirs. */
    static File prepareDriveDataDir(File target, File legacy) {
        if (target == null) return legacy;
        if (target.equals(legacy)) return target;
        String key = target.getAbsolutePath();
        try {
            if (!target.exists() && !target.mkdirs() && !target.isDirectory()) {
                reportDataDir("无法创建数据目录 " + target + "，回退使用 " + legacy, legacy);
                return legacy;
            }
            if (!target.isDirectory() || !target.canWrite()) {
                reportDataDir("数据目录不可写 " + target + "，回退使用 " + legacy, legacy);
                return legacy;
            }
            File newCfg = new File(target, "config.json");
            File oldCfg = new File(legacy, "config.json");
            if (newCfg.isFile() || !oldCfg.isFile()) return target; // already migrated, or fresh install
            if (MIGRATION_FAILED.contains(key)) return legacy;
            if (migrateDirectory(legacy, target, false) && newCfg.isFile()) {
                reportDataDir("首次启动：已复制旧数据目录 " + legacy + " -> " + target + "（旧目录保留）", legacy);
                return target;
            }
            MIGRATION_FAILED.add(key);
            reportDataDir("复制旧数据目录失败，回退使用 " + legacy, legacy);
            return legacy;
        } catch (Throwable t) {
            MIGRATION_FAILED.add(key);
            reportDataDir("数据目录迁移异常，回退使用 " + legacy + ": " + t, legacy);
            return legacy;
        }
    }

    /** Recursively copies files/dirs from src to dst; existing dst files are overwritten only when overwrite=true. */
    static boolean migrateDirectory(File src, File dst, boolean overwrite) {
        try {
            if (src == null || dst == null || !src.isDirectory()) return false;
            if (!dst.exists() && !dst.mkdirs() && !dst.isDirectory()) return false;
            copyTree(src, dst, overwrite);
            return true;
        } catch (Exception e) {
            reportDataDir("复制目录失败 " + src + " -> " + dst + ": " + e, src);
            return false;
        }
    }

    private static void copyTree(File src, File dst, boolean overwrite) throws java.io.IOException {
        File[] kids = src.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            File d = new File(dst, k.getName());
            if (k.isDirectory()) {
                if (!d.exists() && !d.mkdirs() && !d.isDirectory()) throw new java.io.IOException("无法创建目录 " + d);
                copyTree(k, d, overwrite);
            } else if (k.isFile()) {
                if (!overwrite && d.exists()) continue;
                Files.copy(k.toPath(), d.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static final java.util.Set<String> MIGRATION_FAILED = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static volatile String dataDirReport = "";

    /** Last data-dir migration/fallback message ("" when nothing happened), for logging after the log file is ready. */
    public static String dataDirReport() { return dataDirReport; }

    /** Test hook: forget a previous migration failure and the last report. */
    static void resetDataDirStateForTest() {
        MIGRATION_FAILED.clear();
        dataDirReport = "";
    }

    private static void reportDataDir(String msg, File legacy) {
        dataDirReport = msg;
        try { System.err.println("[dataDir] " + msg); } catch (Throwable ignore) { }
        try {
            if (legacy != null && (legacy.isDirectory() || legacy.mkdirs())) {
                Files.write(new File(legacy, "data-migration.log").toPath(),
                    (java.time.LocalDateTime.now().toString().replace('T', ' ') + " " + msg + "\n").getBytes(StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            }
        } catch (Throwable ignore) { }
    }

    public static Config loadOrCreate(File dir, String idOverride) throws Exception {
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, "config.json");
        Config c = null;
        if (f.exists()) {
            try {
                c = GSON.fromJson(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8), Config.class);
            } catch (Exception e) {
                // Keep a copy of a damaged config and start from fresh defaults.
                File bad = new File(dir, "config.json.bad-" + System.currentTimeMillis());
                try { Files.copy(f.toPath(), bad.toPath()); } catch (Exception ignore) { }
                c = null;
            }
        }
        if (c == null) c = new Config();
        boolean changed = !f.exists();
        if (idOverride != null && !idOverride.trim().isEmpty()) {
            if (c.secret == null || c.secret.isEmpty()) { c.secret = randomHex(32); changed = true; }
            c.id = idOverride.trim();
            if (c.pairCode == null || c.pairCode.isEmpty()) { c.pairCode = randomCode(); changed = true; }
            if (c.name == null || c.name.isEmpty()) { c.name = "XK-" + c.id.substring(Math.max(0, c.id.length() - 4)); changed = true; }
        } else {
            if (c.id == null || c.id.isEmpty()) { c.id = randomId(); changed = true; }
            if (c.secret == null || c.secret.isEmpty()) { c.secret = randomHex(32); changed = true; }
            if (c.pairCode == null || !c.pairCode.matches("\\d{6}")) { c.pairCode = randomCode(); changed = true; }
            if (c.name == null || c.name.isEmpty()) { c.name = "Windows-" + c.id.substring(c.id.length() - 4); changed = true; }
        }
        if (c.signalUrl == null || c.signalUrl.isEmpty()) { c.signalUrl = "wss://remote.example.com/signal/ws"; changed = true; }
        if (c.iceServers == null || c.iceServers.isEmpty()) { c.iceServers = defaultIce(); changed = true; }
        if (c.apiBase == null || c.apiBase.trim().isEmpty()) { c.apiBase = DEFAULT_API_BASE; changed = true; }
        // Migrate superseded defaults (yanyu.* domain and the short-lived /yanyu prefix) to the final root base.
        if ("https://legacy.example.com".equals(c.apiBase) || "https://remote.example.com/yanyu".equals(c.apiBase)) {
            c.apiBase = DEFAULT_API_BASE; changed = true;
        }
        String norm = com.xk.remote.Theme.normalizeBase(c.apiBase);
        if (norm != null && !norm.equals(c.apiBase)) { c.apiBase = norm; changed = true; }
        if (c.recent == null) { c.recent = new ArrayList<>(); changed = true; }
        if (c.savedAccount == null) { c.savedAccount = ""; changed = true; }
        if (c.keepUser == null || c.keepUser.isEmpty()) { c.keepUser = "xk"; changed = true; }
        if (c.keepPass == null) { c.keepPass = ""; changed = true; }
        if (c.fileShareRoot == null) { c.fileShareRoot = ""; changed = true; }
        // Quality tiers changed from 3 to 5 in the new session toolbar: migrate old settings
        // (old 0=1080p30, 1=1080p60, 2=4K120) so an existing choice keeps its meaning.
        if (c.qualitySchema < 2) {
            int old = c.defaultQuality;
            c.defaultQuality = old <= 0 ? 1 : (old == 1 ? 2 : 4);
            c.qualitySchema = 2;
            changed = true;
        }
        if (c.qualitySchema < 3) {
            // schema 3 adds 1440P 60/120 between 1080P 120 and 4K 120: old index 4 (4K 120) becomes index 6.
            if (c.defaultQuality >= 4) c.defaultQuality += 2;
            c.qualitySchema = 3;
            changed = true;
        }
        int q = Math.max(0, Math.min(6, c.defaultQuality));
        if (q != c.defaultQuality) { c.defaultQuality = q; changed = true; }
        if (changed) c.save(dir);
        return c;
    }

    public void save(File dir) throws Exception {
        if (!dir.exists()) dir.mkdirs();
        Files.write(new File(dir, "config.json").toPath(), GSON.toJson(this).getBytes(StandardCharsets.UTF_8));
    }

    public static String randomId() {
        return String.valueOf(100000000 + RND.nextInt(899999999));
    }
    public static String randomCode() {
        return String.format("%06d", RND.nextInt(1000000));
    }
    public static String randomHex(int bytes) {
        byte[] b = new byte[bytes]; RND.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}