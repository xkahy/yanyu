package com.xk.remote;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Standalone tests for the unified data dir (Config.dataDir), the first-run legacy migration and the
 * UpdateManager install/update/work directory resolution. No network, no UI, temp dirs only; the real
 * %APPDATA%\XKRemote and YOUR_DATA_DIR are never migrated by this test.
 *
 * Run through desktop\test_datadir.ps1.
 */
public class DataDirSelfTest {
    private static int passed, failed;

    public static void main(String[] args) throws Exception {
        File root = new File(System.getProperty("java.io.tmpdir"), "xk-datadir-selftest-" + System.currentTimeMillis());
        deleteTree(root);
        root.mkdirs();
        try {
            run(root);
        } finally {
            deleteTree(root);
        }
        System.out.println("[datadir-test] RESULT " + (failed == 0 ? "PASS" : "FAIL") + " passed=" + passed + " failed=" + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void run(File root) throws Exception {
        String prop = Config.CONFIG_DIR_PROPERTY;
        String savedProp = System.getProperty(prop);
        System.clearProperty(prop);
        try {
            // ---- 1. pure resolution -------------------------------------------------------------
            File legacy = new File(root, "legacy");
            File dRoot = new File(root, "D");
            dRoot.mkdirs();
            Config.ResolvedDir r = Config.resolveDataDir(true, null, null, legacy, dRoot);
            check("resolve: D exists -> YOUR_DATA_DIR", r.driveDefault && r.dir.equals(new File(dRoot, "XKRemote")), r.dir.toString());
            r = Config.resolveDataDir(true, null, null, legacy, new File(root, "no-such-drive"));
            check("resolve: no D -> legacy dir", !r.driveDefault && r.dir.equals(legacy), r.dir.toString());
            r = Config.resolveDataDir(true, null, "E:\\custom-env", legacy, dRoot);
            check("resolve: env override wins over D", !r.driveDefault && r.dir.equals(new File("E:\\custom-env")), r.dir.toString());
            r = Config.resolveDataDir(true, "F:\\custom-prop", "E:\\custom-env", legacy, dRoot);
            check("resolve: -Dxk.config.dir wins over env", !r.driveDefault && r.dir.equals(new File("F:\\custom-prop")), r.dir.toString());
            r = Config.resolveDataDir(false, null, null, legacy, dRoot);
            check("resolve: non-Windows -> legacy dir", !r.driveDefault && r.dir.equals(legacy), r.dir.toString());

            Config.ResolvedDir real = Config.resolveDataDir();
            if (Config.isWindows() && new File("D:\\").isDirectory()) {
                check("resolve: this machine D exists -> YOUR_DATA_DIR", real.dir.equals(new File("YOUR_DATA_DIR")), real.dir.toString());
            } else {
                System.out.println("[datadir-test] INFO no D:\\ on this machine, resolved=" + real.dir);
            }

            // ---- 2. dataDir()/appDataDir()/updateDir() honour the property override (no migration) --
            File override = new File(root, "override-data");
            System.setProperty(prop, override.getAbsolutePath());
            check("dataDir: property override", Config.dataDir().equals(override), Config.dataDir().toString());
            check("Config.dir(): compat alias", Config.dir().equals(override), Config.dir().toString());
            check("TunnelManager.appDataDir: property override", new File(TunnelManager.appDataDir()).equals(override), TunnelManager.appDataDir());
            check("UpdateManager.updateDir: <dataDir>\\update", UpdateManager.updateDir().equals(new File(override, "update")), UpdateManager.updateDir().toString());
            check("isDriveDefaultDataDir=false under override", !Config.isDriveDefaultDataDir(), "");
            System.clearProperty(prop);

            // ---- 3. legacy migration (temp dirs) -------------------------------------------------
            File oldDir = new File(root, "old-appdata");
            File newDir = new File(root, "new-data");
            write(oldDir, "config.json", "{\"id\":\"old-device\",\"knownServices\":[]}");
            write(oldDir, "agreement-1.0.json", "{\"version\":\"1.0\"}");
            write(oldDir, "tunnel_key", "OLD-KEY");
            write(oldDir, "known_hosts", "host key");
            write(new File(oldDir, "nested"), "knownServices.json", "[]");
            Config.resetDataDirStateForTest();
            File got = Config.prepareDriveDataDir(newDir, oldDir);
            check("migrate: returns new dir", newDir.equals(got), got.toString());
            check("migrate: config.json copied", read(new File(newDir, "config.json")).contains("old-device"), "");
            check("migrate: agreement copied", read(new File(newDir, "agreement-1.0.json")).contains("1.0"), "");
            check("migrate: tunnel_key copied", "OLD-KEY".equals(read(new File(newDir, "tunnel_key"))), "");
            check("migrate: known_hosts copied", read(new File(newDir, "known_hosts")).contains("host key"), "");
            check("migrate: nested file copied", Files.exists(new File(newDir, "nested/knownServices.json").toPath()), "");
            check("migrate: old dir kept", Files.exists(new File(oldDir, "config.json").toPath()), "");
            check("migrate: report set", Config.dataDirReport().contains("已复制"), Config.dataDirReport());

            // already migrated: a target config.json means no copy and no overwrite
            File target2 = new File(root, "existing-data");
            write(target2, "config.json", "{\"id\":\"new-device\"}");
            got = Config.prepareDriveDataDir(target2, oldDir);
            check("no re-migrate when target has config.json", target2.equals(got) && read(new File(target2, "config.json")).contains("new-device"), read(new File(target2, "config.json")));

            // other existing target files win over legacy files; config.json itself is still copied
            File target3 = new File(root, "partial-data");
            write(target3, "tunnel_key", "NEW-KEY");
            got = Config.prepareDriveDataDir(target3, oldDir);
            check("migrate: existing target file not overwritten", "NEW-KEY".equals(read(new File(target3, "tunnel_key"))), read(new File(target3, "tunnel_key")));
            check("migrate: config.json still copied", read(new File(target3, "config.json")).contains("old-device"), "");

            // failure: target path is a regular file -> fallback to legacy dir
            File blocked = new File(root, "blocked-target");
            write(root, blocked.getName(), "x");
            String before = Config.dataDirReport();
            File oldCopy = new File(root, "old-appdata-fallback");
            copyDir(oldDir, oldCopy);
            got = Config.prepareDriveDataDir(blocked, oldCopy);
            check("fallback: impossible target -> legacy dir", oldCopy.equals(got), got.toString());
            check("fallback: report updated", !before.equals(Config.dataDirReport()), Config.dataDirReport());
            check("fallback: written to legacy data-migration.log", Files.exists(new File(oldCopy, "data-migration.log").toPath()), "");

            // fresh install: no legacy config.json -> target used and nothing copied
            File freshLegacy = new File(root, "fresh-legacy");
            write(freshLegacy, "tunnel_key", "ONLY-KEY");
            File freshTarget = new File(root, "fresh-target");
            Config.resetDataDirStateForTest();
            got = Config.prepareDriveDataDir(freshTarget, freshLegacy);
            check("fresh: no legacy config -> target", freshTarget.equals(got) && !Files.exists(new File(freshTarget, "config.json").toPath()), got.toString());
            check("fresh: old files not copied without config.json", !Files.exists(new File(freshTarget, "tunnel_key").toPath()), "");

            // ---- 4. update dir migration helper --------------------------------------------------
            File oldUpdate = new File(root, "local-update");
            File newUpdate = new File(root, "data-update");
            write(oldUpdate, "apply_update.ps1", "old script");
            write(oldUpdate, "妍宇远程-Windows-1.5.10.zip", "zip-bytes");
            check("update migrate: copies when new dir missing/empty", UpdateManager.migrateUpdateDir(oldUpdate, newUpdate)
                && Files.exists(new File(newUpdate, "apply_update.ps1").toPath())
                && Files.exists(new File(newUpdate, "妍宇远程-Windows-1.5.10.zip").toPath()), "");
            check("update migrate: old dir kept", Files.exists(new File(oldUpdate, "apply_update.ps1").toPath()), "");
            write(newUpdate, "newer.txt", "newer");
            write(oldUpdate, "another.txt", "another");
            check("update migrate: skipped when new dir has files", !UpdateManager.migrateUpdateDir(oldUpdate, newUpdate)
                && !Files.exists(new File(newUpdate, "another.txt").toPath()), "");

            // ---- 5. install dir follows the running exe ------------------------------------------
            File installDir = new File(root, "D/Programs/妍宇远程");
            File exe = new File(installDir, "妍宇远程.exe");
            write(installDir, "妍宇远程.exe", "fake");
            File fallback = new File(root, "fallback-install");
            File fromCmd = UpdateManager.resolveInstallDir(exe.getAbsolutePath(), null, fallback);
            check("installDir: command exe parent", fromCmd.equals(installDir.getAbsoluteFile()), fromCmd.toString());
            File fromApp = UpdateManager.resolveInstallDir(null, exe.getAbsolutePath(), fallback);
            check("installDir: jpackage.app-path parent", fromApp.equals(installDir.getAbsoluteFile()), fromApp.toString());
            File fromFallback = UpdateManager.resolveInstallDir(null, null, fallback);
            check("installDir: fallback when unresolvable", fromFallback.equals(fallback), fromFallback.toString());
            File runtimeDir = UpdateManager.installDir();
            check("installDir: runtime resolution is an existing absolute dir", runtimeDir.isAbsolute() && runtimeDir.isDirectory(), runtimeDir.toString());
            System.out.println("[datadir-test] INFO runtime installDir=" + runtimeDir + " (parent of the running exe: java.exe when run from a JDK)");

            // ---- 6. update script uses exe install dir + data-dir update work dir ---------------
            File work = new File(root, "data-update-work");
            File log = new File(work, "update.log");
            String script = UpdateManager.buildScript(4242, new File(work, "pkg.zip"), "9.9.9", installDir, log, work);
            check("script: install dir = running exe dir", script.contains("$dir = '" + installDir.getAbsolutePath() + "'"), "");
            check("script: extract work dir under data dir", script.contains("$work = '" + work.getAbsolutePath() + "'")
                && script.contains("Join-Path $work ('extract-'"), "");
            check("script: no hardcoded LOCALAPPDATA update path", !script.contains("LOCALAPPDATA") && !script.contains("XKRemote\\update\\extract"), "");
            check("script: starts app from install dir", script.contains("Start-Process -FilePath $exe -WorkingDirectory $dir"), "");
        } finally {
            if (savedProp == null) System.clearProperty(prop); else System.setProperty(prop, savedProp);
        }
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) passed++; else failed++;
        System.out.println("[datadir-test] " + (ok ? "PASS" : "FAIL") + " " + name
            + (detail == null || detail.isEmpty() ? "" : " | " + detail));
    }

    private static void write(File dir, String name, String content) throws Exception {
        if (!dir.exists()) dir.mkdirs();
        Files.write(new File(dir, name).toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static void copyDir(File from, File to) throws Exception {
        if (!to.exists()) to.mkdirs();
        File[] kids = from.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) copyDir(k, new File(to, k.getName()));
            else Files.copy(k.toPath(), new File(to, k.getName()).toPath());
        }
    }

    private static void deleteTree(File f) {
        try {
            if (f == null || !f.exists()) return;
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) for (File k : kids) deleteTree(k);
            }
            f.delete();
        } catch (Throwable ignore) { }
    }
}
