package com.xk.remote;

import com.google.gson.JsonObject;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Locale;
import java.util.function.Consumer;

/** Software update client: manifest check, sha256/size verification, download and elevated PowerShell swap script. */
final class UpdateManager {
    private UpdateManager() {}

    static final class UpdateInfo {
        boolean hasUpdate, mandatory; String version = "", notes = "", downloadUrl = "", sha256 = ""; long size; String publishedAt = "";
    }

    static UpdateInfo parse(JsonObject b) {
        UpdateInfo u = new UpdateInfo();
        if (b == null) return u;
        u.hasUpdate = b.has("hasUpdate") && !b.get("hasUpdate").isJsonNull() && b.get("hasUpdate").getAsBoolean();
        u.mandatory = b.has("mandatory") && !b.get("mandatory").isJsonNull() && b.get("mandatory").isJsonPrimitive() && b.get("mandatory").getAsBoolean();
        u.version = str(b, "version"); u.notes = str(b, "notes"); u.downloadUrl = str(b, "downloadUrl");
        u.sha256 = str(b, "sha256"); u.publishedAt = str(b, "publishedAt");
        try { u.size = b.has("size") && !b.get("size").isJsonNull() ? b.get("size").getAsLong() : 0; } catch (Exception ignore) { }
        return u;
    }

    private static String str(JsonObject b, String k) {
        return b.has(k) && !b.get(k).isJsonNull() && b.get(k).isJsonPrimitive() ? b.get(k).getAsString() : "";
    }

    /** Semantic-ish compare of dot-separated numeric versions: 1.10 > 1.9 (not string compare). */
    static int compareVersions(String a, String b) {
        String[] pa = (a == null ? "" : a.trim().replaceFirst("^[vV]", "")).split("[.\\-+]");
        String[] pb = (b == null ? "" : b.trim().replaceFirst("^[vV]", "")).split("[.\\-+]");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            long va = num(i < pa.length ? pa[i] : "0"), vb = num(i < pb.length ? pb[i] : "0");
            if (va != vb) return va < vb ? -1 : 1;
        }
        return 0;
    }

    private static long num(String s) {
        try { return Long.parseLong(s.replaceAll("[^0-9].*$", "")); } catch (Exception e) { return 0; }
    }

    static boolean isNewer(UpdateInfo u) { return u != null && u.hasUpdate && compareVersions(u.version, Theme.VERSION) > 0; }

    static boolean shouldPrompt(UpdateInfo u) { return u != null && u.hasUpdate && (u.mandatory || isNewer(u)); }

    static String localAppData() {
        String a = System.getenv("LOCALAPPDATA");
        return (a == null || a.isEmpty()) ? System.getProperty("user.home", ".") + "\\AppData\\Local" : a;
    }

    /** Old update work dir (%LOCALAPPDATA%\\XKRemote\\update); only read once for the one-time migration to the data dir. */
    static File legacyUpdateDir() { return new File(localAppData(), "XKRemote\\update"); }

    /**
     * Update download/extract work dir under the unified data dir (YOUR_DATA_DIR\\update on Windows when D: exists).
     * On the first start with the new data dir the old %LOCALAPPDATA%\\XKRemote\\update content is copied over
     * (only when the new dir has no files yet; old dir kept).
     */
    static File updateDir() {
        File dir = new File(Config.dataDir(), "update");
        try {
            if (Config.isDriveDefaultDataDir()) migrateUpdateDir(legacyUpdateDir(), dir);
        } catch (Throwable ignore) { }
        return dir;
    }

    /** Copies legacy update content into the new update dir when the new one has no files yet. Package-private for tests. */
    static boolean migrateUpdateDir(File oldDir, File newDir) {
        try {
            if (oldDir == null || newDir == null || oldDir.equals(newDir) || !oldDir.isDirectory()) return false;
            String[] oldKids = oldDir.list();
            if (oldKids == null || oldKids.length == 0) return false;
            File[] newKids = newDir.listFiles();
            if (newKids != null && newKids.length > 0) return false;
            boolean ok = Config.migrateDirectory(oldDir, newDir, false);
            System.out.println("[update] " + (ok ? "已复制旧更新目录 " : "复制旧更新目录失败 ") + oldDir + " -> " + newDir);
            return ok;
        } catch (Throwable t) {
            System.out.println("[update] 迁移旧更新目录异常: " + t);
            return false;
        }
    }

    /** Install directory = directory of the currently running exe (jpackage launcher), legacy path when unresolvable. */
    static File installDir() {
        String command = null;
        try {
            java.util.Optional<String> c = ProcessHandle.current().info().command();
            if (c.isPresent()) command = c.get();
        } catch (Throwable ignore) { }
        File fallback = new File(localAppData(), "Programs\\妍宇远程");
        return resolveInstallDir(command, System.getProperty("jpackage.app-path"), fallback);
    }

    /** Package-private seam: command path (ProcessHandle.info().command()) > jpackage.app-path > fallback. */
    static File resolveInstallDir(String command, String appPath, File fallback) {
        File fromCmd = parentDirOf(command);
        if (fromCmd != null) return fromCmd;
        File fromAppPath = parentDirOf(appPath);
        if (fromAppPath != null) return fromAppPath;
        return fallback;
    }

    private static File parentDirOf(String exePath) {
        try {
            if (exePath != null && !exePath.trim().isEmpty()) {
                File parent = new File(exePath.trim()).getParentFile();
                if (parent != null && parent.isDirectory()) return parent.getAbsoluteFile();
            }
        } catch (Throwable ignore) { }
        return null;
    }

    static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }

    /** Verifies size and sha256; deletes the file and throws on mismatch. */
    static void verifyFile(File f, UpdateInfo u) throws Exception {
        if (!f.isFile()) throw new IOException("下载文件不存在");
        if (u.size > 0 && f.length() != u.size) {
            long got = f.length(); f.delete();
            throw new IOException("文件大小校验失败（期望 " + u.size + "，实际 " + got + "），已删除下载文件");
        }
        if (u.sha256 == null || u.sha256.isEmpty()) {
            f.delete(); throw new IOException("更新清单缺少 sha256，已删除下载文件");
        }
        String actual = sha256(f);
        if (!actual.equalsIgnoreCase(u.sha256)) {
            f.delete();
            throw new IOException("SHA-256 校验失败（期望 " + u.sha256 + "，实际 " + actual + "），已删除下载文件");
        }
    }

    static String fileNameFromUrl(String url, String version) {
        try {
            String path = URI.create(url).getPath();
            int slash = path.lastIndexOf('/');
            String n = slash >= 0 ? path.substring(slash + 1) : path;
            if (n != null && n.toLowerCase(Locale.ROOT).endsWith(".zip")) return n.replaceAll("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]", "_");
        } catch (Exception ignore) { }
        return "妍宇远程-Windows-" + version + ".zip";
    }

    /** Thrown when the user cancels an in-flight update download; the partial .part file is removed. */
    static final class CancelledException extends Exception {
        CancelledException() { super("已取消下载"); }
    }

    static void download(String url, File target, Consumer<long[]> progress) throws Exception {
        download(url, target, progress, null);
    }

    static void download(String url, File target, Consumer<long[]> progress, java.util.function.BooleanSupplier cancelled) throws Exception {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(30000); c.setInstanceFollowRedirects(true);
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) throw new IOException("下载失败 HTTP " + code);
        long total = c.getContentLengthLong();
        File parent = target.getParentFile(); if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(target.getAbsolutePath() + ".part");
        boolean ok = false;
        try {
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[65536]; int n; long done = 0, last = 0;
                while ((n = in.read(buf)) > 0) {
                    if (cancelled != null && cancelled.getAsBoolean()) throw new CancelledException();
                    out.write(buf, 0, n); done += n;
                    if (progress != null && done - last >= 262144) { last = done; progress.accept(new long[] { done, total }); }
                }
                if (progress != null) progress.accept(new long[] { done, total > 0 ? total : done });
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            ok = true;
        } finally {
            if (!ok) { try { tmp.delete(); } catch (Exception ignore) { } }
        }
    }

    /** Generates the elevated swap script: wait PID -> extract (under dataDir\\update) -> backup old dir -> replace -> start new exe. */
    static String buildScript(int pid, File zip, String version, File installDir, File log, File workDir) {
        String ps = "$ErrorActionPreference='Stop'\n" +
            "$log = '" + psq(log.getAbsolutePath()) + "'\n" +
            "function L($m){ Add-Content -Path $log -Value ((Get-Date).ToString('s') + ' ' + $m) -Encoding UTF8 }\n" +
            "try {\n" +
            "  L 'update " + version + " start, waiting pid " + pid + "'\n" +
            "  try { Wait-Process -Id " + pid + " -Timeout 30 -ErrorAction SilentlyContinue } catch {}\n" +
            "  Start-Sleep -Milliseconds 500\n" +
            "  $zip = '" + psq(zip.getAbsolutePath()) + "'\n" +
            "  $dir = '" + psq(installDir.getAbsolutePath()) + "'\n" +
            "  try { Get-Process -Name '妍宇远程' -ErrorAction SilentlyContinue | Where-Object { $_.Path -and $_.Path.StartsWith($dir, [System.StringComparison]::OrdinalIgnoreCase) } | Stop-Process -Force -ErrorAction SilentlyContinue } catch {}\n" +
            "  Start-Sleep -Milliseconds 400\n" +
            // 1.7.26: stop the LocalSystem service + helper BEFORE replacing files (they lock YanYuRemoteSvc.exe / yy_secure_helper.exe)
            "  $sc = Join-Path $env:SystemRoot 'System32\\sc.exe'\n" +
            "  try { L 'stopping YanYuRemoteSvc'; & $sc stop YanYuRemoteSvc | Out-Null } catch { L ('svc stop warn: ' + $_.Exception.Message) }\n" +
            "  for ($i = 0; $i -lt 24; $i++) { $q = (& $sc query YanYuRemoteSvc 2>&1 | Out-String); if ($q -match 'STOPPED' -or $q -match '1060' -or $q -match '1062') { break }; Start-Sleep -Milliseconds 500 }\n" +
            "  try { Get-Process -Name 'yy_secure_helper','YanYuRemoteSvc' -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue } catch {}\n" +
            "  Start-Sleep -Milliseconds 300\n" +
            "  $work = '" + psq(workDir.getAbsolutePath()) + "'\n" +
            "  try { Set-Location -LiteralPath $work } catch {}\n" +
            "  if (-not (Test-Path $work)) { New-Item -ItemType Directory -Force -Path $work | Out-Null }\n" +
            "  $tmp = Join-Path $work ('extract-' + (Get-Date).ToString('yyyyMMddHHmmss'))\n" +
            "  if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }\n" +
            "  Expand-Archive -Path $zip -DestinationPath $tmp -Force\n" +
            "  $src = $tmp\n" +
            "  $sub = Get-ChildItem $tmp -Directory | Select-Object -First 1\n" +
            "  if ($sub -and (Test-Path (Join-Path $sub.FullName '妍宇远程.exe'))) { $src = $sub.FullName }\n" +
            "  if (-not (Test-Path (Join-Path $src '妍宇远程.exe'))) { throw 'zip 中未找到 妍宇远程.exe' }\n" +
            "  if (Test-Path $dir) {\n" +
            "    $bak = $dir + '.bak-' + (Get-Date).ToString('yyyyMMddHHmmss')\n" +
            "    $moved = $false\n" +
            "    for ($i = 0; $i -lt 10 -and -not $moved; $i++) {\n" +
            "      try { Move-Item -LiteralPath $dir -Destination $bak -Force -ErrorAction Stop; $moved = $true } catch { Start-Sleep -Milliseconds 700 }\n" +
            "    }\n" +
            "    if ($moved) { L ('backup -> ' + $bak) } else { L 'WARN install dir busy, overwrite in place' }\n" +
            "  }\n" +
            "  if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }\n" +
            "  $tries = 0\n" +
            "  while ($tries -lt 5) {\n" +
            "    try { Copy-Item -Path (Join-Path $src '*') -Destination $dir -Recurse -Force; break }\n" +
            "    catch { $tries++; L ('copy retry ' + $tries + ': ' + $_.Exception.Message); Start-Sleep -Milliseconds 800 }\n" +
            "    if ($tries -ge 5) { throw }\n" +
            "  }\n" +
            "  $exe = Join-Path $dir '妍宇远程.exe'\n" +
            "  if (-not (Test-Path $exe)) { throw '替换后未找到 妍宇远程.exe' }\n" +
            "  L ('installed ' + '" + version + "' + ', starting ' + $exe)\n" +
            "  Start-Process -FilePath $exe -WorkingDirectory $dir\n" +
            "  try { L 'starting YanYuRemoteSvc'; & $sc start YanYuRemoteSvc | Out-Null; L ('svc start rc=' + $LASTEXITCODE) } catch { L ('svc start warn: ' + $_.Exception.Message) }\n" +
            "  L 'update done'\n" +
            "} catch { L ('UPDATE FAILED: ' + $_.Exception.Message); exit 1 }\n";
        return ps;
    }

    private static String psq(String s) { return s == null ? "" : s.replace("'", "''"); }

    static File writeScript(File zip, String version, int pid) throws Exception {
        File dir = updateDir(); if (!dir.exists()) dir.mkdirs();
        File script = new File(dir, "apply_update.ps1");
        File log = new File(dir, "update.log");
        // Install dir follows the running exe (e.g. YOUR_INSTALL_DIR), extraction temp lives under <dataDir>/update.
        // Windows PowerShell 5.1 reads a BOM-less .ps1 as ANSI: Chinese literals (妍宇远程.exe) get garbled and
        // the swap script fails. Always write UTF-8 WITH BOM so the script parses correctly.
        byte[] scriptBytes = buildScript(pid, zip, version, installDir(), log, dir)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] withBom = new byte[scriptBytes.length + 3];
        withBom[0] = (byte) 0xEF; withBom[1] = (byte) 0xBB; withBom[2] = (byte) 0xBF;
        System.arraycopy(scriptBytes, 0, withBom, 3, scriptBytes.length);
        Files.write(script.toPath(), withBom);
        return script;
    }

    static void launchScript(File script) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-File", script.getAbsolutePath());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.start();
    }

    // ------------------------------------------------------------------ UI
    /** Non-modal result for a manual check (never a system modal JOptionPane). */
    static void showManualResult(UiApp app, String message, boolean retry) {
        JDialog d = new JDialog(app.frame(), "检查更新", Dialog.ModalityType.MODELESS);
        d.setIconImages(Brand.iconImages());
        d.setName("updateCheckResult");
        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(Color.WHITE);
        root.setBorder(new EmptyBorder(16, 18, 14, 18));
        JLabel msg = new JLabel("<html><body style='width:280px'>" + message + "</body></html>");
        msg.setFont(Theme.ui(Theme.FS_BODY));
        msg.setForeground(Theme.INK2);
        msg.setName("updateCheckMsg");
        root.add(msg, BorderLayout.CENTER);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        actions.setOpaque(false);
        if (retry) {
            JButton again = Ui.primary("重试", "refresh");
            again.setName("updateCheckRetry");
            again.addActionListener(e -> { d.dispose(); checkAndShow(app, true); });
            actions.add(again);
        }
        JButton close = Ui.soft("关闭", "close");
        close.setName("updateCheckClose");
        close.addActionListener(e -> d.dispose());
        actions.add(close);
        root.add(actions, BorderLayout.SOUTH);
        d.setContentPane(root);
        d.setSize(360, retry ? 180 : 170);
        d.setLocationRelativeTo(app.frame());
        d.setVisible(true);
    }

    /** Writes the "ready to install, install on next start" marker (稍后). */
    static void savePendingUpdate(UpdateInfo u, File zip) {
        try {
            File dir = updateDir(); if (!dir.exists()) dir.mkdirs();
            JsonObject o = new JsonObject();
            o.addProperty("version", u.version); o.addProperty("notes", u.notes == null ? "" : u.notes);
            o.addProperty("downloadUrl", u.downloadUrl == null ? "" : u.downloadUrl);
            o.addProperty("sha256", u.sha256 == null ? "" : u.sha256);
            o.addProperty("size", u.size); o.addProperty("publishedAt", u.publishedAt == null ? "" : u.publishedAt);
            o.addProperty("mandatory", u.mandatory); o.addProperty("zip", zip.getAbsolutePath());
            Files.write(pendingFile().toPath(), o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ignore) { }
    }

    static void clearPendingUpdate() { try { Files.deleteIfExists(pendingFile().toPath()); } catch (Exception ignore) { } }

    static File pendingFile() { return new File(updateDir(), "ready.json"); }

    static final class PendingUpdate { UpdateInfo info; File zip; }

    /** Pending verified update from a previous "稍后"; verified again before use, otherwise discarded. */
    static PendingUpdate loadPendingUpdate() {
        try {
            File pf = pendingFile();
            if (!pf.isFile()) return null;
            JsonObject o = com.google.gson.JsonParser.parseString(new String(Files.readAllBytes(pf.toPath()), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            UpdateInfo u = new UpdateInfo();
            u.hasUpdate = true; u.mandatory = o.has("mandatory") && o.get("mandatory").getAsBoolean();
            u.version = o.has("version") ? o.get("version").getAsString() : "";
            u.notes = o.has("notes") ? o.get("notes").getAsString() : "";
            u.downloadUrl = o.has("downloadUrl") ? o.get("downloadUrl").getAsString() : "";
            u.sha256 = o.has("sha256") ? o.get("sha256").getAsString() : "";
            u.size = o.has("size") ? o.get("size").getAsLong() : 0;
            u.publishedAt = o.has("publishedAt") ? o.get("publishedAt").getAsString() : "";
            File zip = new File(o.has("zip") ? o.get("zip").getAsString() : "");
            if (!zip.isFile()) { clearPendingUpdate(); return null; }
            try { verifyFile(zip, u); } catch (Exception e) { clearPendingUpdate(); return null; }
            PendingUpdate p = new PendingUpdate(); p.info = u; p.zip = zip; return p;
        } catch (Exception e) { return null; }
    }

    static void checkAndShow(UiApp app, boolean manual) {
        // A verified package kept by "稍后" is offered again without hitting the network.
        final PendingUpdate pending = loadPendingUpdate();
        if (pending != null) {
            app.log("更新检查: 发现上次已准备好的更新 " + pending.info.version);
            SwingUtilities.invokeLater(() -> showUpdateDialog(app, pending.info, pending.zip));
            return;
        }
        ApiClient.latestUpdate(app.cfg.apiBase, Theme.VERSION, new ApiClient.Cb() {
            @Override public void ok(JsonObject body) {
                UpdateInfo u = parse(body);
                boolean must = u.hasUpdate && u.mandatory;
                if (!shouldPrompt(u)) {
                    app.log("更新检查: 当前 " + Theme.VERSION + "，服务器 " + u.version + "，已是最新");
                    if (manual) SwingUtilities.invokeLater(() -> showManualResult(app, "当前已是最新版本（" + Theme.VERSION + "）。", false));
                    return;
                }
                if (!manual && !must && System.currentTimeMillis() - app.cfg.lastUpdatePromptAt < 24L * 3600 * 1000) {
                    app.log("更新检查: 发现新版本 " + u.version + "（24 小时内已提示过非强制更新，本次自动检查不重复弹窗）");
                    return;
                }
                app.cfg.lastUpdatePromptAt = System.currentTimeMillis(); app.saveConfig();
                app.log("更新检查: " + (must ? "必要更新 " : "发现新版本 ") + u.version + "（当前 " + Theme.VERSION + "）");
                SwingUtilities.invokeLater(() -> showUpdateDialog(app, u));
            }
            @Override public void fail(String message) {
                app.log("更新检查失败: " + message);
                if (manual) SwingUtilities.invokeLater(() -> showManualResult(app, "暂时连不上更新服务，请检查网络后重试。", true));
            }
        });
    }

    /**
     * Update dialog, two states: (1) details + download with progress / cancel / background continue;
     * (2) verified "ready" with 稍后 / 立即重启并更新. {@code readyZip} non-null opens directly in the ready state.
     */
    static JDialog showUpdateDialog(UiApp app, UpdateInfo u) { return showUpdateDialog(app, u, null); }

    static JDialog showUpdateDialog(UiApp app, UpdateInfo u, File readyZip) {
        final boolean mandatory = u.hasUpdate && u.mandatory;
        JDialog d = new JDialog(app.frame(), "发现新版本 " + u.version, Dialog.ModalityType.APPLICATION_MODAL);
        d.setIconImages(Brand.iconImages());
        d.setSize(590, 560);
        d.setMinimumSize(new Dimension(540, 500));
        d.setLocationRelativeTo(app.frame());
        d.setName("updateDialog");

        final JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(Color.WHITE);
        root.setBorder(new EmptyBorder(20, 22, 16, 22));

        final JLabel title = Ui.label("发现新版本 " + u.version, Theme.bold(18f), Theme.INK);
        title.setName("updateTitle");
        final JLabel meta = Ui.label("当前版本 " + Theme.VERSION + " · 更新包 " + String.format(Locale.ROOT, "%.1f MB", u.size / 1048576.0)
            + (u.publishedAt == null || u.publishedAt.isEmpty() ? "" : " · 发布于 " + u.publishedAt), Theme.ui(Theme.FS_BODY_SM), Theme.MUTED);
        meta.setName("updateMeta");
        JPanel head = new JPanel(new BorderLayout(8, 0));
        head.setOpaque(false);
        JPanel titles = new JPanel(); titles.setOpaque(false); titles.setLayout(new BoxLayout(titles, BoxLayout.Y_AXIS));
        title.setAlignmentX(Component.LEFT_ALIGNMENT); meta.setAlignmentX(Component.LEFT_ALIGNMENT);
        titles.add(title); titles.add(Box.createVerticalStrut(4)); titles.add(meta);
        JButton x = new JButton(IconFactory.icon("close", 14, Theme.MUTED));
        x.setName("updateClose"); x.setFocusPainted(false); x.setBorderPainted(false); x.setContentAreaFilled(false);
        x.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        x.setPreferredSize(new Dimension(32, 32));
        x.setToolTipText("关闭");
        x.addActionListener(e -> { if (mandatory) app.closeApp(); else d.dispose(); });
        head.add(titles, BorderLayout.CENTER);
        head.add(x, BorderLayout.EAST);

        JTextArea notes = new JTextArea(u.notes == null ? "" : u.notes);
        notes.setEditable(false); notes.setLineWrap(true); notes.setWrapStyleWord(true);
        notes.setFont(Theme.ui(Theme.FS_BODY)); notes.setForeground(Theme.INK2); notes.setBackground(Theme.SURFACE2);
        notes.setBorder(new EmptyBorder(10, 12, 10, 12)); notes.setName("updateNotes");
        Ui.RoundedPanel notesCard = new Ui.RoundedPanel(new BorderLayout(), Theme.SURFACE2, 14);
        notesCard.setBorderColor(Theme.LINE2);
        notesCard.setBorder(new EmptyBorder(2, 2, 2, 2));
        notesCard.add(notes, BorderLayout.CENTER);

        JPanel top = new JPanel(); top.setOpaque(false); top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        head.setAlignmentX(Component.LEFT_ALIGNMENT); top.add(head);
        top.add(Box.createVerticalStrut(10));
        if (mandatory) {
            Ui.RoundedPanel warnBand = new Ui.RoundedPanel(new BorderLayout(), Theme.RED_SOFT, 12);
            warnBand.setBorderColor(new Color(0xF2C8C1));
            warnBand.setBorder(new EmptyBorder(9, 12, 9, 12));
            JLabel warn = Ui.label("此版本为必要更新，完成后才能继续使用", Theme.bold(Theme.FS_BODY), Theme.RED);
            warn.setName("updateMandatoryWarn");
            warnBand.add(warn, BorderLayout.CENTER);
            warnBand.setAlignmentX(Component.LEFT_ALIGNMENT);
            top.add(warnBand);
            top.add(Box.createVerticalStrut(10));
        }
        notesCard.setAlignmentX(Component.LEFT_ALIGNMENT);
        top.add(notesCard);
        top.add(Box.createVerticalStrut(12));

        final JProgressBar bar = new JProgressBar(0, 1000);
        bar.setName("updateProgress");
        bar.setForeground(Theme.PURPLE); bar.setBackground(Theme.LINE); bar.setBorderPainted(false);
        bar.setPreferredSize(new Dimension(100, 8));
        final JLabel phase = Ui.label("下载完成后会自动校验，再由你决定什么时候重启。", Theme.bold(Theme.FS_BODY), Theme.INK);
        phase.setName("updatePhase");
        final JLabel status = Ui.label("", Theme.mono(Theme.FS_CAPTION), Theme.MUTED);
        status.setName("updateStatus");
        JPanel phaseRow = new JPanel(new BorderLayout(8, 0)); phaseRow.setOpaque(false);
        phaseRow.add(phase, BorderLayout.WEST); phaseRow.add(status, BorderLayout.EAST);
        JPanel progressBlock = new JPanel(new BorderLayout(0, 8)); progressBlock.setOpaque(false);
        progressBlock.setAlignmentX(Component.LEFT_ALIGNMENT);
        progressBlock.add(phaseRow, BorderLayout.NORTH);
        progressBlock.add(bar, BorderLayout.CENTER);
        final JLabel hint = Ui.label("下载完成后会自动校验文件；通过后再由你决定什么时候重启。", Theme.ui(Theme.FS_CAPTION), Theme.MUTED);
        hint.setName("updateHint");
        hint.setAlignmentX(Component.LEFT_ALIGNMENT);
        top.add(progressBlock);
        top.add(Box.createVerticalStrut(6));
        top.add(hint);
        root.add(top, BorderLayout.NORTH);

        final JButton dl = Ui.primary("下载并更新", "download"); dl.setName("updateDownload");
        final JButton cancelBtn = new Ui.FlatButton("取消下载", Ui.BtnStyle.GHOST, null, false).font(Theme.FS_BODY).padding(10, 6).radius(10);
        cancelBtn.setName("updateCancel");
        final JButton bg = Ui.soft("后台继续", "clock"); bg.setName("updateBg");
        final JButton later = Ui.soft("稍后", "close"); later.setName("updateLater");
        final JButton now = Ui.primary("立即重启并更新", "refresh"); now.setName("updateNow");
        final JButton exit = Ui.soft("退出应用", "close"); exit.setName("updateExit");
        for (JButton b : new JButton[] { dl, cancelBtn, bg, later, now, exit }) { b.setVisible(false); b.setFocusable(true); }
        JPanel actions = new JPanel(new BorderLayout()); actions.setOpaque(false);
        JPanel leftActs = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0)); leftActs.setOpaque(false);
        JPanel rightActs = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0)); rightActs.setOpaque(false);
        leftActs.add(cancelBtn); leftActs.add(bg);
        rightActs.add(later); rightActs.add(dl); rightActs.add(now); rightActs.add(exit);
        actions.add(leftActs, BorderLayout.WEST); actions.add(rightActs, BorderLayout.EAST);
        root.add(actions, BorderLayout.SOUTH);

        final File[] zipRef = { readyZip };
        final boolean[] downloading = { false };
        final boolean[] cancelled = { false };
        final boolean[] ready = { readyZip != null && readyZip.isFile() };
        final long[] startedAt = { 0L };

        final Runnable[] show = new Runnable[1];
        show[0] = () -> {
            if (ready[0]) {
                title.setText("更新已准备好");
                meta.setText("新版本 " + u.version + " 已下载并校验通过 · 更新包 " + (zipRef[0] == null ? "" : String.format(Locale.ROOT, "%.1f MB", zipRef[0].length() / 1048576.0)));
                phase.setText("更新包已准备好。现在重启会安装新版本，未保存的远程会话会先断开。");
                status.setText("校验通过");
                bar.setForeground(Theme.GREEN); bar.setValue(1000);
                hint.setText("选择「稍后」会在下次启动时继续提示；选择「立即重启并更新」会马上安装。");
                dl.setVisible(false); cancelBtn.setVisible(false); bg.setVisible(false);
                now.setVisible(true);
                later.setVisible(!mandatory);
                exit.setVisible(mandatory);
                d.setTitle("更新已准备好");
            } else if (downloading[0]) {
                title.setText("发现新版本 " + u.version);
                phase.setText("正在下载更新包");
                status.setText("");
                hint.setText("下载完成后会自动校验文件；通过后再由你决定什么时候重启。");
                dl.setVisible(false); now.setVisible(false); later.setVisible(false); bg.setVisible(!mandatory);
                cancelBtn.setVisible(!mandatory); cancelBtn.setEnabled(true);
                exit.setVisible(mandatory);
                d.setTitle("发现新版本 " + u.version);
            } else if (cancelled[0]) {
                title.setText("发现新版本 " + u.version);
                phase.setText("已停止下载，临时文件已清理");
                status.setText("");
                bar.setValue(0);
                hint.setText("可以重新下载，或选择「稍后」。");
                dl.setText("重新下载"); dl.setVisible(true);
                later.setVisible(!mandatory); now.setVisible(false); cancelBtn.setVisible(false); bg.setVisible(false);
                exit.setVisible(mandatory);
                d.setTitle("发现新版本 " + u.version);
            } else {
                title.setText("发现新版本 " + u.version);
                phase.setText("有新的版本可以使用");
                status.setText("");
                bar.setValue(0);
                hint.setText("下载完成后会自动校验文件；通过后再由你决定什么时候重启。");
                dl.setText("下载并更新"); dl.setVisible(true);
                later.setVisible(!mandatory); now.setVisible(false); cancelBtn.setVisible(false); bg.setVisible(false);
                exit.setVisible(mandatory);
                d.setTitle("发现新版本 " + u.version);
            }
            d.getContentPane().revalidate();
            d.getContentPane().repaint();
        };

        final Runnable[] startDownload = new Runnable[1];
        startDownload[0] = () -> {
            if (downloading[0]) return;
            downloading[0] = true; cancelled[0] = false; ready[0] = false;
            bar.setForeground(Theme.PURPLE); bar.setValue(0);
            startedAt[0] = System.currentTimeMillis();
            show[0].run();
            new Thread(() -> {
                try {
                    File dir = updateDir(); if (!dir.exists()) dir.mkdirs();
                    File target = new File(dir, fileNameFromUrl(u.downloadUrl, u.version));
                    boolean reuse = false;
                    if (target.isFile()) { try { verifyFile(target, u); reuse = true; } catch (Exception ignore) { reuse = false; } }
                    if (reuse) {
                        app.log("更新: 复用已下载并校验通过的安装包 " + target.getAbsolutePath());
                        SwingUtilities.invokeLater(() -> { phase.setText("已找到上次下载的安装包，正在校验"); status.setText("校验文件完整性与版本信息…"); });
                    } else {
                        download(u.downloadUrl, target, pr -> SwingUtilities.invokeLater(() -> {
                            long done = pr[0], total = pr[1];
                            if (total > 0) bar.setValue((int) Math.max(0, Math.min(1000, done * 1000L / total)));
                            long secs = Math.max(1L, (System.currentTimeMillis() - startedAt[0]) / 1000L);
                            long eta = done > 0 && total > 0 ? Math.max(0L, (total - done) * secs / done) : -1L;
                            status.setText(String.format(Locale.ROOT, "%.1f / %.1f MB", done / 1048576.0, (total > 0 ? total : done) / 1048576.0)
                                + (eta >= 0 ? " · 约剩 " + eta + " 秒" : ""));
                        }), () -> cancelled[0]);
                        SwingUtilities.invokeLater(() -> { phase.setText("正在校验更新包"); status.setText("校验文件完整性与版本信息…"); });
                        verifyFile(target, u);
                    }
                    zipRef[0] = target;
                    downloading[0] = false; ready[0] = true;
                    app.log("更新: 下载并校验完成 " + target.getAbsolutePath());
                    SwingUtilities.invokeLater(() -> {
                        if (d.isDisplayable()) show[0].run();
                        else showUpdateDialog(app, u, target);
                    });
                } catch (CancelledException ce) {
                    downloading[0] = false; cancelled[0] = true; ready[0] = false;
                    app.log("更新: 用户取消下载，已清理临时文件");
                    SwingUtilities.invokeLater(() -> { if (d.isDisplayable()) show[0].run(); else d.dispose(); });
                } catch (Exception ex) {
                    downloading[0] = false; cancelled[0] = true; ready[0] = false;
                    app.log("更新失败: " + ex.getMessage());
                    SwingUtilities.invokeLater(() -> {
                        phase.setText("更新失败");
                        status.setText("");
                        hint.setText("下载或校验没有完成：" + ex.getMessage() + "（可重试）");
                        dl.setText("重试"); dl.setVisible(true);
                        now.setVisible(false); cancelBtn.setVisible(false); bg.setVisible(false); later.setVisible(!mandatory);
                        bar.setValue(0);
                        if (d.isDisplayable()) { d.getContentPane().revalidate(); d.getContentPane().repaint(); }
                    });
                }
            }, "update-download").start();
        };

        dl.addActionListener(e -> startDownload[0].run());
        cancelBtn.addActionListener(e -> {
            if (!downloading[0]) return;
            cancelled[0] = true;
            cancelBtn.setEnabled(false);
            phase.setText("正在取消下载…");
            status.setText("");
        });
        bg.addActionListener(e -> {
            // Hide the dialog; the download keeps running and a ready dialog appears when verification passes.
            d.dispose();
        });
        later.addActionListener(e -> {
            if (ready[0] && zipRef[0] != null && zipRef[0].isFile()) {
                savePendingUpdate(u, zipRef[0]);
                app.log("更新: 已准备好，稍后安装（下次启动提示） " + zipRef[0].getAbsolutePath());
            }
            d.dispose();
        });
        now.addActionListener(e -> {
            File zip = zipRef[0];
            if (zip == null || !zip.isFile()) return;
            now.setEnabled(false);
            new Thread(() -> {
                try {
                    clearPendingUpdate();
                    int pid = (int) ProcessHandle.current().pid();
                    File script = writeScript(zip, u.version, pid);
                    app.log("更新: 启动更新脚本（使用已校验安装包 " + zip.getAbsolutePath() + "）");
                    launchScript(script);
                    SwingUtilities.invokeLater(() -> { try { d.dispose(); } catch (Exception ignore) { } app.closeApp(); });
                } catch (Exception ex) {
                    app.log("更新失败: " + ex.getMessage());
                    SwingUtilities.invokeLater(() -> { now.setEnabled(true); phase.setText("更新失败"); hint.setText("无法启动更新：" + ex.getMessage()); });
                }
            }, "update-install").start();
        });
        exit.addActionListener(e -> app.closeApp());

        if (zipRef[0] != null && zipRef[0].isFile()) ready[0] = true;
        show[0].run();

        if (mandatory) {
            d.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            d.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override public void windowClosing(java.awt.event.WindowEvent e) { app.closeApp(); }
            });
            d.getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "mandatoryExit");
            d.getRootPane().getActionMap().put("mandatoryExit", new AbstractAction() {
                @Override public void actionPerformed(java.awt.event.ActionEvent e) { app.closeApp(); }
            });
        } else {
            d.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            d.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override public void windowClosing(java.awt.event.WindowEvent e) { d.dispose(); } // download continues in background
            });
            d.getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "closeUpdate");
            d.getRootPane().getActionMap().put("closeUpdate", new AbstractAction() {
                @Override public void actionPerformed(java.awt.event.ActionEvent e) { d.dispose(); }
            });
        }
        d.setContentPane(root);
        d.setVisible(true);
        return d;
    }

    /** Called after UI startup: delayed auto check, throttled to once per 24h (manual checks bypass). */
    static void scheduleAutoCheck(UiApp app) {
        if (!app.cfg.autoCheckUpdate) return;
        // Always run the delayed auto check: throttling for normal updates happens after the response, while a
        // mandatory update must be shown immediately regardless of lastUpdatePromptAt.
        javax.swing.Timer t = new javax.swing.Timer(4000, e -> { ((javax.swing.Timer) e.getSource()).stop(); checkAndShow(app, false); });
        t.setRepeats(false); t.start();
    }
}
