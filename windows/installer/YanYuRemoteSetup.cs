// 妍宇远程 Windows 安装程序 / 卸载程序 (single-file exe, .NET Framework 4.x, C# 5 compatible).
// The application payload zip (top-level folder 妍宇远程-Windows\) is embedded as a managed resource
// named "YanYuRemote.payload.zip". Build with build_installer.ps1:
//   csc /target:winexe /codepage:65001 /resource:payload.zip,YanYuRemote.payload.zip ...
//
// Silent install:   YanYuRemote-Setup-<ver>.exe /S [/DIR=<path>] [/LOG=<file>] [/REMOVEOLD]
// Silent uninstall: <installDir>\卸载.exe --uninstall /S [/DELDATA] [/LOG=<file>]
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using System.Runtime.InteropServices;
using System.IO;
using System.IO.Compression;
using System.Management;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

namespace YanYuRemoteSetup
{
    internal static class Constants
    {
        public const string AppName = "妍宇远程";
        public const string ExeName = "妍宇远程.exe";
        public const string ShortcutName = "妍宇远程.lnk";
        public const string UninstallerName = "卸载.exe";
        public const string RegistryKeyName = "YanYuRemote";
        public const string Publisher = "妍宇远程";
        public const string PayloadTopDir = "妍宇远程-Windows";
        public const string UninstallKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Uninstall\" + RegistryKeyName;
        /** Test hook: set to 1 to simulate a machine without D: (default install dir becomes C:/Program Files or LocalAppData). */
        public const string TestNoDEnv = "YANYU_SETUP_TEST_NO_D";
    }

    internal static class Log
    {
        private static string path;
        private static readonly object gate = new object();

        public static void Init(string p)
        {
            path = string.IsNullOrEmpty(p) ? null : p;
            if (path != null)
            {
                try
                {
                    string dir = Path.GetDirectoryName(Path.GetFullPath(path));
                    if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                    File.AppendAllText(path, "", Encoding.UTF8);
                }
                catch { path = null; }
            }
        }

        public static void Write(string msg)
        {
            string line = DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss.fff") + " " + msg;
            Debug.WriteLine("[setup] " + line);
            if (path == null) return;
            try { lock (gate) { File.AppendAllText(path, line + Environment.NewLine, Encoding.UTF8); } }
            catch { }
        }
    }

    internal sealed class SetupArgs
    {
        public bool Silent, Uninstall, DeleteData, RemoveOld, FromTemp, NoLaunch;
        public string Dir, LogPath, DumpDefaultsPath, UiPreview;

        public static SetupArgs Parse(string[] args)
        {
            SetupArgs a = new SetupArgs();
            for (int i = 0; i < args.Length; i++)
            {
                string s = args[i] == null ? "" : args[i].Trim();
                string low = s.ToLowerInvariant();
                if (low == "/s" || low == "-s" || low == "/silent" || low == "--silent") a.Silent = true;
                else if (low == "--uninstall" || low == "/uninstall" || low == "-uninstall" || low == "/u") a.Uninstall = true;
                else if (low == "/deldata" || low == "--del-data" || low == "/deletedata") a.DeleteData = true;
                else if (low == "/removeold" || low == "--remove-old") a.RemoveOld = true;
                else if (low == "/fromtemp" || low == "--from-temp") a.FromTemp = true;
                else if (low == "/nolaunch" || low == "--no-launch") a.NoLaunch = true;
                else if (low.StartsWith("--uipreview=")) a.UiPreview = Unquote(s.Substring(12)).ToLowerInvariant();
                else if (low.StartsWith("/uipreview=")) a.UiPreview = Unquote(s.Substring(11)).ToLowerInvariant();
                else if (low.StartsWith("/dir=")) a.Dir = Unquote(s.Substring(5));
                else if (low.StartsWith("--dir=")) a.Dir = Unquote(s.Substring(6));
                else if ((low == "/dir" || low == "--dir") && i + 1 < args.Length) a.Dir = Unquote(args[++i]);
                else if (low.StartsWith("/dumpdefaults=")) a.DumpDefaultsPath = Unquote(s.Substring(14));
                else if (low.StartsWith("/log=")) a.LogPath = Unquote(s.Substring(5));
                else if (low.StartsWith("--log=")) a.LogPath = Unquote(s.Substring(6));
                else if ((low == "/log" || low == "--log") && i + 1 < args.Length) a.LogPath = Unquote(args[++i]);
            }
            return a;
        }

        private static string Unquote(string v)
        {
            if (v == null) return null;
            v = v.Trim();
            if (v.Length >= 2 && v[0] == '"' && v[v.Length - 1] == '"') v = v.Substring(1, v.Length - 2);
            return v.Trim();
        }
    }

    internal static class Fs
    {
        public static bool IsAdmin()
        {
            try
            {
                using (System.Security.Principal.WindowsIdentity id = System.Security.Principal.WindowsIdentity.GetCurrent())
                    return new System.Security.Principal.WindowsPrincipal(id).IsInRole(System.Security.Principal.WindowsBuiltInRole.Administrator);
            }
            catch { return false; }
        }

        public static string GetExePath()
        {
            return Application.ExecutablePath;
        }

        public static string TempDir()
        {
            return Path.GetTempPath();
        }

        public static bool SamePath(string a, string b)
        {
            if (string.IsNullOrEmpty(a) || string.IsNullOrEmpty(b)) return false;
            try
            {
                string pa = Path.GetFullPath(a).TrimEnd('\\');
                string pb = Path.GetFullPath(b).TrimEnd('\\');
                return string.Equals(pa, pb, StringComparison.OrdinalIgnoreCase);
            }
            catch { return false; }
        }

        public static bool IsUnder(string path, string dir)
        {
            if (string.IsNullOrEmpty(path) || string.IsNullOrEmpty(dir)) return false;
            try
            {
                string p = Path.GetFullPath(path);
                string d = Path.GetFullPath(dir).TrimEnd('\\');
                return p.Equals(d, StringComparison.OrdinalIgnoreCase)
                    || p.StartsWith(d + "\\", StringComparison.OrdinalIgnoreCase);
            }
            catch { return false; }
        }

        public static RegistryView RegView()
        {
            return Environment.Is64BitOperatingSystem ? RegistryView.Registry64 : RegistryView.Default;
        }

        public static RegistryView[] RegViews()
        {
            if (Environment.Is64BitOperatingSystem) return new RegistryView[] { RegistryView.Registry64, RegistryView.Registry32 };
            return new RegistryView[] { RegistryView.Default };
        }

        // ---------------------------------------------------------------- processes
        public static void KillProcessesUnder(string dir, Action<string> report)
        {
            if (string.IsNullOrEmpty(dir)) return;
            List<int> pids = new List<int>();
            try
            {
                string query = "SELECT ProcessId, ExecutablePath, Name FROM Win32_Process WHERE Name = '"
                    + Constants.ExeName.Replace("'", "''") + "'";
                using (ManagementObjectSearcher searcher = new ManagementObjectSearcher(query))
                using (ManagementObjectCollection results = searcher.Get())
                {
                    foreach (ManagementObject mo in results)
                    {
                        try
                        {
                            string p = mo["ExecutablePath"] as string;
                            object idObj = mo["ProcessId"];
                            int pid = idObj == null ? 0 : Convert.ToInt32(idObj);
                            if (pid > 0 && p != null && IsUnder(p, dir)) pids.Add(pid);
                        }
                        catch { }
                        finally { try { mo.Dispose(); } catch { } }
                    }
                }
            }
            catch (Exception ex) { Log.Write("WMI 枚举进程失败：" + ex.Message); }

            // Fallback for processes WMI could not report a path for.
            try
            {
                foreach (Process p in Process.GetProcessesByName(Constants.AppName))
                {
                    try
                    {
                        if (pids.Contains(p.Id)) continue;
                        string mp = null;
                        try { mp = p.MainModule.FileName; } catch { }
                        if (mp != null && IsUnder(mp, dir)) pids.Add(p.Id);
                    }
                    catch { }
                    finally { p.Dispose(); }
                }
            }
            catch { }

            foreach (int pid in pids)
            {
                try
                {
                    using (Process p = Process.GetProcessById(pid))
                    {
                        p.Kill();
                        p.WaitForExit(5000);
                        Log.Write("结束进程 " + pid + "（安装目录内）");
                        if (report != null) report("已结束进程 " + pid);
                    }
                }
                catch (Exception ex) { Log.Write("结束进程 " + pid + " 失败：" + ex.Message); }
            }
            if (pids.Count > 0) Thread.Sleep(400);
        }

        public static void ScheduleDeleteSelf(string exePath)
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo("cmd.exe",
                    "/c ping -n 3 127.0.0.1 >nul & del /f /q \"" + exePath + "\"");
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                psi.WindowStyle = ProcessWindowStyle.Hidden;
                Process.Start(psi);
            }
            catch (Exception ex) { Log.Write("安排删除临时卸载器失败：" + ex.Message); }
        }

        // ---------------------------------------------------------------- shortcuts
        private static object NewShell()
        {
            Type t = Type.GetTypeFromProgID("WScript.Shell");
            if (t == null) throw new Exception("WScript.Shell 不可用");
            return Activator.CreateInstance(t);
        }

        private static object Invoke(object target, string name, object[] args, BindingFlags flags)
        {
            return target.GetType().InvokeMember(name, flags, null, target, args);
        }

        private static object CreateShortcutObj(object shell, string lnkPath)
        {
            return Invoke(shell, "CreateShortcut", new object[] { lnkPath }, BindingFlags.InvokeMethod);
        }

        private static void SetProp(object o, string name, object value)
        {
            Invoke(o, name, new object[] { value }, BindingFlags.SetProperty);
        }

        private static string GetProp(object o, string name)
        {
            object v = Invoke(o, name, null, BindingFlags.GetProperty);
            return v == null ? "" : v.ToString();
        }

        public static void CreateShortcut(string lnkPath, string targetPath, string workingDir, string iconPath, string description)
        {
            object shell = NewShell();
            object sc = CreateShortcutObj(shell, lnkPath);
            SetProp(sc, "TargetPath", targetPath);
            SetProp(sc, "WorkingDirectory", workingDir);
            SetProp(sc, "IconLocation", iconPath);
            SetProp(sc, "Description", description);
            Invoke(sc, "Save", null, BindingFlags.InvokeMethod);
        }

        public static void DeleteIfExists(string path)
        {
            try
            {
                if (File.Exists(path)) { File.SetAttributes(path, FileAttributes.Normal); File.Delete(path); Log.Write("已删除快捷方式 " + path); }
            }
            catch (Exception ex) { Log.Write("删除快捷方式失败 " + path + "：" + ex.Message); }
        }

        private static string[] ShortcutDirs()
        {
            return new string[]
            {
                Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory),
                Environment.GetFolderPath(Environment.SpecialFolder.Programs),
                Environment.GetFolderPath(Environment.SpecialFolder.Startup)
            };
        }

        public static void DeleteKnownShortcuts()
        {
            foreach (string d in ShortcutDirs())
            {
                if (string.IsNullOrEmpty(d)) continue;
                DeleteIfExists(Path.Combine(d, Constants.ShortcutName));
            }
        }

        /** Deletes all .lnk files in Desktop / Start Menu Programs / Startup whose target is exePath (or inside its folder). */
        public static void RemoveShortcutsPointingTo(string exePath)
        {
            if (string.IsNullOrEmpty(exePath)) return;
            string exeDir = Path.GetDirectoryName(exePath);
            foreach (string d in ShortcutDirs())
            {
                if (string.IsNullOrEmpty(d) || !Directory.Exists(d)) continue;
                string[] files;
                try { files = Directory.GetFiles(d, "*.lnk"); } catch { continue; }
                foreach (string lnk in files)
                {
                    try
                    {
                        object shell = NewShell();
                        object sc = CreateShortcutObj(shell, lnk);
                        string target = GetProp(sc, "TargetPath");
                        if (!string.IsNullOrEmpty(target) && (string.Equals(target, exePath, StringComparison.OrdinalIgnoreCase) || IsUnder(target, exeDir)))
                        {
                            DeleteIfExists(lnk);
                        }
                    }
                    catch { }
                }
            }
        }

        public static void DeleteShortcutsForInstall(string installDir)
        {
            DeleteKnownShortcuts();
            if (!string.IsNullOrEmpty(installDir))
                RemoveShortcutsPointingTo(Path.Combine(installDir, Constants.ExeName));
        }

        // ---------------------------------------------------------------- registry
        public static string ReadInstallLocation()
        {
            foreach (bool machine in new bool[] { false, true })
            {
                foreach (RegistryView view in RegViews())
                {
                    try
                    {
                        using (RegistryKey baseKey = RegistryKey.OpenBaseKey(machine ? RegistryHive.LocalMachine : RegistryHive.CurrentUser, view))
                        using (RegistryKey k = baseKey.OpenSubKey(Constants.UninstallKeyPath))
                        {
                            if (k != null)
                            {
                                string v = k.GetValue("InstallLocation") as string;
                                if (!string.IsNullOrEmpty(v)) return v;
                            }
                        }
                    }
                    catch { }
                }
            }
            return null;
        }

        public static bool IsMachineScope(string installDir)
        {
            if (!IsAdmin()) return false;
            try
            {
                string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
                string roaming = Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData);
                string profile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
                if (IsUnder(installDir, local) || IsUnder(installDir, roaming) || IsUnder(installDir, profile)) return false;
                return true;
            }
            catch { return true; }
        }

        public static void WriteUninstallRegistry(string installDir, string uninstallerPath)
        {
            bool machine = IsMachineScope(installDir);
            string exePath = Path.Combine(installDir, Constants.ExeName);
            string icoPath = Path.Combine(installDir, Constants.AppName + ".ico");
            string displayIcon = File.Exists(icoPath) ? icoPath : exePath;
            long bytes = 0;
            try
            {
                foreach (string f in Directory.GetFiles(installDir, "*", SearchOption.AllDirectories))
                {
                    try { bytes += new FileInfo(f).Length; } catch { }
                }
            }
            catch { }
            int sizeKb = (int)Math.Min(2000000000L, bytes / 1024L);
            string uninstall = "\"" + uninstallerPath + "\" --uninstall";

            using (RegistryKey baseKey = RegistryKey.OpenBaseKey(machine ? RegistryHive.LocalMachine : RegistryHive.CurrentUser, RegView()))
            using (RegistryKey k = baseKey.CreateSubKey(Constants.UninstallKeyPath))
            {
                if (k == null) throw new Exception("无法创建卸载注册表项");
                k.SetValue("DisplayName", Constants.AppName, RegistryValueKind.String);
                k.SetValue("DisplayVersion", BuildInfo.Version, RegistryValueKind.String);
                k.SetValue("Publisher", Constants.Publisher, RegistryValueKind.String);
                k.SetValue("InstallLocation", installDir, RegistryValueKind.String);
                k.SetValue("DisplayIcon", displayIcon, RegistryValueKind.String);
                k.SetValue("UninstallString", uninstall, RegistryValueKind.String);
                k.SetValue("QuietUninstallString", uninstall + " /S", RegistryValueKind.String);
                k.SetValue("InstallDate", DateTime.Now.ToString("yyyyMMdd"), RegistryValueKind.String);
                k.SetValue("NoModify", 1, RegistryValueKind.DWord);
                k.SetValue("NoRepair", 1, RegistryValueKind.DWord);
                k.SetValue("EstimatedSize", sizeKb, RegistryValueKind.DWord);
            }
            Log.Write("已写入卸载注册表 " + (machine ? "HKLM" : "HKCU") + "\\" + Constants.UninstallKeyPath
                + " InstallLocation=" + installDir + " DisplayVersion=" + BuildInfo.Version);
        }

        public static void DeleteUninstallRegistry()
        {
            bool any = false;
            bool admin = IsAdmin();
            foreach (bool machine in new bool[] { false, true })
            {
                if (machine && !admin) continue;
                foreach (RegistryView view in RegViews())
                {
                    try
                    {
                        using (RegistryKey baseKey = RegistryKey.OpenBaseKey(machine ? RegistryHive.LocalMachine : RegistryHive.CurrentUser, view))
                        using (RegistryKey k = baseKey.OpenSubKey(Constants.UninstallKeyPath, true))
                        {
                            if (k != null)
                            {
                                baseKey.DeleteSubKeyTree(Constants.UninstallKeyPath, false);
                                any = true;
                                Log.Write("已删除卸载注册表 " + (machine ? "HKLM" : "HKCU") + "\\" + Constants.UninstallKeyPath + " view=" + view);
                            }
                        }
                    }
                    catch (Exception ex) { Log.Write("删除注册表失败 " + view + "：" + ex.Message); }
                }
            }
            if (!any) Log.Write("未发现卸载注册表项（无需删除）");
        }

        // ---------------------------------------------------------------- files
        public static bool DeleteDirectoryWithRetry(string dir, int tries)
        {
            if (string.IsNullOrEmpty(dir)) return true;
            for (int i = 0; i < tries; i++)
            {
                try
                {
                    if (!Directory.Exists(dir)) return true;
                    Directory.Delete(dir, true);
                    return true;
                }
                catch (Exception ex)
                {
                    Log.Write("删除目录第 " + (i + 1) + " 次失败 " + dir + "：" + ex.Message);
                    Thread.Sleep(800);
                }
            }
            return !Directory.Exists(dir);
        }
    }

    /// <summary>1.7.22: YanYuRemoteSvc install/stop/upgrade/health + install-dir ACL tightening (failures never block setup).</summary>
    internal static class ServiceControl
    {
        public const string SvcName = "YanYuRemoteSvc";
        private static string SysExe(string name)
        {
            try { string p = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System), name); return File.Exists(p) ? p : name; }
            catch { return name; }
        }
        private static int Run(string exe, string args, int timeoutMs)
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo(exe, args);
                psi.UseShellExecute = false; psi.CreateNoWindow = true;
                psi.RedirectStandardOutput = true; psi.RedirectStandardError = true;
                using (Process p = Process.Start(psi))
                {
                    string o = p.StandardOutput.ReadToEnd() + p.StandardError.ReadToEnd();
                    p.WaitForExit(timeoutMs);
                    string one = (o == null ? "" : o).Replace("\r", " ").Replace("\n", " ");
                    if (one.Length > 200) one = one.Substring(0, 200);
                    Log.Write(Path.GetFileName(exe) + " " + args + " -> exit=" + (p.HasExited ? p.ExitCode : -1) + " " + one);
                    return p.HasExited ? p.ExitCode : -1;
                }
            }
            catch (Exception ex) { Log.Write(Path.GetFileName(exe) + " " + args + " exception: " + ex.Message); return -1; }
        }
        private static int Sc(string args) { return Run(SysExe("sc.exe"), args, 15000); }
        private static bool ServiceStoppedOrGone()
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo(SysExe("sc.exe"), "query " + SvcName);
                psi.UseShellExecute = false; psi.CreateNoWindow = true; psi.RedirectStandardOutput = true; psi.RedirectStandardError = true;
                using (Process p = Process.Start(psi))
                {
                    string o = p.StandardOutput.ReadToEnd() + p.StandardError.ReadToEnd();
                    p.WaitForExit(8000);
                    if (p.ExitCode != 0) return true;   // 1060 = not installed
                    return o.IndexOf("STOPPED", StringComparison.OrdinalIgnoreCase) >= 0;
                }
            }
            catch { return true; }
        }
        private static void KillHelperAndService()
        {
            foreach (string n in new string[] { "yy_secure_helper", "YanYuRemoteSvc" })
            {
                try
                {
                    foreach (Process p in Process.GetProcessesByName(n)) { try { p.Kill(); p.WaitForExit(2000); Log.Write("[svc] killed " + n + " pid=" + p.Id); } catch { } }
                }
                catch { }
            }
            Run(SysExe("taskkill.exe"), "/F /IM yy_secure_helper.exe", 5000);
        }
        private static void StopAndWait()
        {
            Sc("stop " + SvcName);
            for (int i = 0; i < 20; i++) { if (ServiceStoppedOrGone()) break; Thread.Sleep(500); }
            if (!ServiceStoppedOrGone()) { Log.Write("[svc] WARN service still not STOPPED after 10s -> kill helper/service process"); KillHelperAndService(); Thread.Sleep(300); }
        }
        private static void DeleteAndWait()
        {
            Sc("delete " + SvcName);
            for (int i = 0; i < 10; i++) { if (ServiceStoppedOrGone()) break; Thread.Sleep(500); }
        }
        /// <summary>1.7.22 P0-4: before extracting/overwriting files: stop service (wait STOPPED <= 10 s), kill helper.</summary>
        public static void PrepareUpgrade(string installDir)
        {
            try
            {
                Log.Write("[svc] prepare upgrade: stop service + kill helper");
                StopAndWait();
                KillHelperAndService();
                try { foreach (string f in Directory.GetFiles(installDir, "*.exe")) { try { Log.Write("[svc] exe ready: " + Path.GetFileName(f) + " " + new FileInfo(f).Length); } catch { } } } catch { }
            }
            catch (Exception ex) { Log.Write("[svc] PrepareUpgrade exception: " + ex.Message); }
        }
        /// <summary>1.7.22 P0-7: only SYSTEM/Administrators may write the install dir; Users get RX.</summary>
        public static void TightenInstallDirAcl(string installDir)
        {
            try
            {
                // 1.7.23 (ACL bug fix): step 1 sets the direct directory ACEs WITHOUT /T. The old single command with
                // "/inheritance:r ... /T" wiped every child file's ACEs (empty DACL -> Access denied for main app + SCM).
                int rc1 = Run(SysExe("icacls.exe"), "\"" + installDir + "\" /inheritance:r /grant:r *S-1-5-18:(OI)(CI)F *S-1-5-32-544:(OI)(CI)F *S-1-5-32-545:(OI)(CI)RX", 60000);
                // step 2: reset all children to inherit the (now controlled) directory ACL (inheritable ACEs propagate)
                int rc2 = Run(SysExe("icacls.exe"), "\"" + installDir + "\\*\" /reset /T /C /Q", 120000);
                Log.Write("[svc] install dir ACL tightened rc_dir=" + rc1 + " rc_reset_children=" + rc2 + " dir=" + installDir);
                VerifyInstallAcl(installDir);
            }
            catch (Exception ex) { Log.Write("[svc] TightenInstallDirAcl exception: " + ex.Message); }
        }
        /// <summary>1.7.23: verify key files are readable (SYSTEM/Administrators RW, Users RX) after ACL tightening.</summary>
        public static void VerifyInstallAcl(string installDir)
        {
            string[] rels = new string[] { "YanYuRemoteSvc.exe", @"app\YanYuRemoteSvc.exe", @"app\yy_secure_helper.exe", @"app\XKRemote.jar", "妍宇远程.exe" };
            foreach (string rel in rels)
            {
                string p = Path.Combine(installDir, rel);
                if (!File.Exists(p)) continue;
                try
                {
                    using (FileStream fs = new FileStream(p, FileMode.Open, FileAccess.Read, FileShare.ReadWrite)) { fs.ReadByte(); }
                    Log.Write("[svc] acl check OK (readable) " + rel);
                }
                catch (Exception ex) { Log.Write("[svc] ERROR acl check FAILED " + rel + ": " + ex.Message); }
            }
        }
        private static bool ServiceRunning()
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo(SysExe("sc.exe"), "query " + SvcName);
                psi.UseShellExecute = false; psi.CreateNoWindow = true; psi.RedirectStandardOutput = true; psi.RedirectStandardError = true;
                using (Process p = Process.Start(psi))
                {
                    string o = p.StandardOutput.ReadToEnd() + p.StandardError.ReadToEnd();
                    p.WaitForExit(8000);
                    return p.ExitCode == 0 && o.IndexOf("RUNNING", StringComparison.OrdinalIgnoreCase) >= 0;
                }
            }
            catch { return false; }
        }
        private static bool PipeExists()
        {
            try { foreach (string p in Directory.GetFiles(@"\\.\pipe\")) if (p.EndsWith("yanyu_secure_ipc", StringComparison.OrdinalIgnoreCase)) return true; } catch { }
            return false;
        }
        /// <summary>1.7.22: install + start with rc checks + wait RUNNING <= 10 s + pipe health check. Returns true on success.</summary>
        public static bool Install(string installDir)
        {
            try
            {
                string exe = Path.Combine(installDir, "app", "YanYuRemoteSvc.exe");
                if (!File.Exists(exe)) exe = Path.Combine(installDir, "YanYuRemoteSvc.exe");
                if (!File.Exists(exe)) { Log.Write("[svc] 安装目录中没有 YanYuRemoteSvc.exe，跳过服务安装"); return false; }
                if (!Fs.IsAdmin()) { Log.Write("[svc] 警告: 安装器未以管理员运行，无法安装系统服务（锁屏/UAC 远程需要管理员安装）"); }
                TightenInstallDirAcl(installDir);
                StopAndWait();
                DeleteAndWait();
                int rc = Sc("create " + SvcName + " binPath= \"\\\"" + exe + "\\\"\" start= auto DisplayName= \"妍宇远程安全桌面服务\"");
                if (rc != 0) { Log.Write("[svc] ERROR sc create failed rc=" + rc + "（服务未安装：锁屏/UAC 远程不可用）"); return false; }
                Sc("description " + SvcName + " \"妍宇远程 安全桌面/锁屏与 UAC 画面采集及输入服务\"");
                Sc("failure " + SvcName + " reset= 86400 actions= restart/5000/restart/10000/restart/30000");
                int st = Sc("start " + SvcName);
                bool running = false;
                for (int i = 0; i < 20; i++) { if (ServiceRunning()) { running = true; break; } Thread.Sleep(500); }
                bool pipe = PipeExists();
                Log.Write("[svc] 安装服务 " + SvcName + " create=" + rc + " start=" + st + " running=" + running + " pipe=" + pipe + " exe=" + exe);
                if (!running) Log.Write("[svc] ERROR 服务未进入 RUNNING（sc query 检查失败）——请检查杀软拦截/权限");
                else if (!pipe) Log.Write("[svc] WARN 服务 RUNNING 但管道暂不可达（稍后主程序会自动重连）");
                return running;
            }
            catch (Exception ex) { Log.Write("[svc] 安装服务失败（不阻塞主程序）: " + ex.Message); return false; }
        }
        public static void Uninstall()
        {
            try
            {
                Log.Write("[svc] 停止并删除服务 " + SvcName);
                StopAndWait();
                KillHelperAndService();
                DeleteAndWait();
            }
            catch (Exception ex) { Log.Write("[svc] 卸载服务失败（不阻塞卸载）: " + ex.Message); }
        }
    }

    internal static class Installer
    {
        public static string LastError = "";

        public static string AppDataDirName()
        {
            return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "XKRemote");
        }

        public static string DDataDirName()
        {
            return Path.Combine("D:\\", "XKRemote");
        }

        /** Test hook: YANYU_SETUP_TEST_NO_D=1 simulates a machine without a D: drive. */
        public static bool DriveDExists()
        {
            try
            {
                if ("1".Equals(Environment.GetEnvironmentVariable(Constants.TestNoDEnv))) return false;
                return Directory.Exists("D:\\");
            }
            catch { return false; }
        }

        /** Default install dir: YOUR_INSTALL_DIR when D: exists; else Program Files (admin) / LocalAppData (non-admin). */
        public static string DefaultInstallDir()
        {
            if (DriveDExists()) return Path.Combine("D:\\", @"Programs\妍宇远程");
            string pf = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), Constants.AppName);
            if (Fs.IsAdmin()) return pf;
            return LegacyInstallDir();
        }

        public static string LegacyInstallDir()
        {
            return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), @"Programs\妍宇远程");
        }

        public static string ResolveInstallDir(SetupArgs a)
        {
            if (a != null && !string.IsNullOrEmpty(a.Dir)) return Path.GetFullPath(a.Dir.Trim());
            return DefaultInstallDir();
        }

        public static string DataDirDescription()
        {
            if (DriveDExists()) return DDataDirName();
            return AppDataDirName();
        }

        /** Uncompressed size of the embedded payload, used only for the "解压后约 X MB" hint. */
        public static long PayloadUncompressedBytes()
        {
            try
            {
                Assembly asm = Assembly.GetExecutingAssembly();
                using (Stream s = asm.GetManifestResourceStream(BuildInfo.PayloadResource))
                {
                    if (s == null) return 0;
                    using (ZipArchive zip = new ZipArchive(s, ZipArchiveMode.Read))
                    {
                        long total = 0;
                        foreach (ZipArchiveEntry e in zip.Entries)
                        {
                            try { total += e.Length; } catch { }
                        }
                        return total;
                    }
                }
            }
            catch { return 0; }
        }

        public static string ReadOldInstallDir(string newDir)
        {
            try
            {
                string reg = Fs.ReadInstallLocation();
                if (!string.IsNullOrEmpty(reg) && Directory.Exists(reg) && File.Exists(Path.Combine(reg, Constants.ExeName))
                    && !Fs.SamePath(reg, newDir))
                    return Path.GetFullPath(reg);
            }
            catch { }
            string legacy = LegacyInstallDir();
            try
            {
                if (Directory.Exists(legacy) && File.Exists(Path.Combine(legacy, Constants.ExeName)) && !Fs.SamePath(legacy, newDir))
                    return Path.GetFullPath(legacy);
            }
            catch { }
            return null;
        }

        public static string[] ExistingDataDirs()
        {
            List<string> list = new List<string>();
            try { string d = DDataDirName(); if (Directory.Exists(d)) list.Add(d); } catch { }
            try { string a = AppDataDirName(); if (Directory.Exists(a)) list.Add(a); } catch { }
            return list.ToArray();
        }

        public static int Install(SetupArgs a, string installDir, string oldDir, bool removeOld, Action<int, string> progress)
        {
            LastError = "";
            if (progress == null) progress = delegate(int p, string s) { };
            string uninstaller = null;
            try
            {
                installDir = Path.GetFullPath(installDir);
                Log.Write("==== 安装开始 version=" + BuildInfo.Version + " dir=" + installDir + " silent=" + a.Silent
                    + " admin=" + Fs.IsAdmin() + " oldDir=" + (oldDir == null ? "(无)" : oldDir) + " removeOld=" + removeOld);

                string root = Path.GetPathRoot(installDir);
                if (Fs.SamePath(installDir, root)) throw new Exception("不能直接安装到磁盘根目录：" + installDir);
                if (File.Exists(installDir)) throw new Exception("安装路径是一个文件：" + installDir);

                Directory.CreateDirectory(installDir);
                string probe = Path.Combine(installDir, ".yanyu-write-test-" + Process.GetCurrentProcess().Id);
                File.WriteAllText(probe, "ok");
                File.Delete(probe);

                progress(2, "正在停止服务并关闭正在运行的 " + Constants.AppName + " ...");
                ServiceControl.PrepareUpgrade(installDir);   // 1.7.22 (P0-4): stop service (wait STOPPED <=10s) + kill helper BEFORE overwrite
                Fs.KillProcessesUnder(installDir, null);
                if (removeOld && oldDir != null) Fs.KillProcessesUnder(oldDir, null);

                progress(5, "正在解压安装文件 ...");
                int files = ExtractPayload(installDir, progress);

                progress(88, "正在写入卸载程序 ...");
                uninstaller = Path.Combine(installDir, Constants.UninstallerName);
                string self = Fs.GetExePath();
                if (!Fs.SamePath(self, uninstaller))
                {
                    if (File.Exists(uninstaller)) { try { File.SetAttributes(uninstaller, FileAttributes.Normal); } catch { } }
                    File.Copy(self, uninstaller, true);
                    Log.Write("已复制安装程序为卸载程序 " + uninstaller);
                }

                progress(90, "正在安装安全桌面系统服务 ...");
                bool svcOk = ServiceControl.Install(installDir);
                if (!svcOk) Log.Write("[svc] 提示: YanYuRemoteSvc 未安装/未运行成功（可能未以管理员运行或被安全软件拦截）");

                progress(91, "正在创建快捷方式 ...");
                string exePath = Path.Combine(installDir, Constants.ExeName);
                if (!File.Exists(exePath)) throw new Exception("解压后未找到 " + exePath);
                string icoPath = Path.Combine(installDir, Constants.AppName + ".ico");
                string icon = File.Exists(icoPath) ? icoPath : exePath;
                if (oldDir != null) Fs.RemoveShortcutsPointingTo(Path.Combine(oldDir, Constants.ExeName));

                string[] shortcutDirs = new string[]
                {
                    Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory),
                    Environment.GetFolderPath(Environment.SpecialFolder.Programs),
                    Environment.GetFolderPath(Environment.SpecialFolder.Startup)
                };
                foreach (string d in shortcutDirs)
                {
                    if (string.IsNullOrEmpty(d)) continue;
                    string lnk = Path.Combine(d, Constants.ShortcutName);
                    if (File.Exists(lnk)) { try { File.SetAttributes(lnk, FileAttributes.Normal); } catch { } }
                    Fs.CreateShortcut(lnk, exePath, installDir, icon, Constants.AppName + " - 远程桌面");
                    Log.Write("已创建快捷方式 " + lnk + " -> " + exePath);
                }

                progress(94, "正在写入卸载信息 ...");
                Fs.WriteUninstallRegistry(installDir, uninstaller);

                if (removeOld && oldDir != null && !Fs.SamePath(oldDir, installDir))
                {
                    progress(96, "正在清理旧版本目录 " + oldDir + " ...");
                    Fs.RemoveShortcutsPointingTo(Path.Combine(oldDir, Constants.ExeName));
                    bool gone = Fs.DeleteDirectoryWithRetry(oldDir, 3);
                    Log.Write((gone ? "已删除旧版本目录 " : "旧版本目录未能完全删除 ") + oldDir);
                }

                progress(100, "安装完成");
                Log.Write("==== 安装成功 files=" + files + " exe=" + exePath + " uninstaller=" + uninstaller);
                return 0;
            }
            catch (Exception ex)
            {
                LastError = ex.Message;
                Log.Write("==== 安装失败: " + ex);
                return 1;
            }
        }

        private static int ExtractPayload(string installDir, Action<int, string> progress)
        {
            Assembly asm = Assembly.GetExecutingAssembly();
            using (Stream s = asm.GetManifestResourceStream(BuildInfo.PayloadResource))
            {
                if (s == null) throw new Exception("安装包资源缺失：" + BuildInfo.PayloadResource);
                using (ZipArchive zip = new ZipArchive(s, ZipArchiveMode.Read))
                {
                    long total = 0;
                    int entries = 0;
                    foreach (ZipArchiveEntry e in zip.Entries) { total += e.Length; entries++; }
                    long done = 0;
                    int files = 0;
                    string rootFull = Path.GetFullPath(installDir);
                    if (!rootFull.EndsWith("\\")) rootFull += "\\";
                    string prefix = Constants.PayloadTopDir + "/";
                    foreach (ZipArchiveEntry e in zip.Entries)
                    {
                        string name = e.FullName.Replace('\\', '/');
                        string rel = name.StartsWith(prefix, StringComparison.Ordinal) ? name.Substring(prefix.Length) : name;
                        if (rel.Length == 0) continue;
                        string dest = Path.GetFullPath(Path.Combine(installDir, rel.Replace('/', Path.DirectorySeparatorChar)));
                        if (!dest.StartsWith(rootFull, StringComparison.OrdinalIgnoreCase))
                            throw new Exception("非法的压缩包路径：" + e.FullName);
                        bool isDir = rel.EndsWith("/") || e.Name.Length == 0;
                        if (isDir)
                        {
                            Directory.CreateDirectory(dest);
                            done += e.Length;
                            continue;
                        }
                        string parent = Path.GetDirectoryName(dest);
                        if (!string.IsNullOrEmpty(parent)) Directory.CreateDirectory(parent);
                        if (File.Exists(dest))
                        {
                            try { File.SetAttributes(dest, FileAttributes.Normal); } catch { }
                        }
                        using (Stream es = e.Open())
                        using (FileStream fs = new FileStream(dest, FileMode.Create, FileAccess.Write, FileShare.None))
                        {
                            byte[] buf = new byte[131072];
                            int n;
                            while ((n = es.Read(buf, 0, buf.Length)) > 0)
                            {
                                fs.Write(buf, 0, n);
                                done += n;
                                if (progress != null && total > 0)
                                {
                                    int pct = 5 + (int)(80.0 * done / total);
                                    if (pct > 85) pct = 85;
                                    progress(pct, String.Format("正在解压 {0}（{1} 个文件）...", Constants.AppName, files));
                                }
                            }
                        }
                        try { File.SetLastWriteTime(dest, e.LastWriteTime.DateTime); } catch { }
                        files++;
                    }
                    Log.Write("解压完成 files=" + files + " entries=" + entries + " bytes=" + done + " -> " + installDir);
                    return files;
                }
            }
        }
    }

    internal static class Uninstaller
    {
        public static string LastError = "";

        public static int UninstallCore(SetupArgs a, Action<int, string> progress)
        {
            if (progress == null) progress = delegate(int p, string s) { };
            LastError = "";
            string dir = a.Dir;
            Log.Write("==== 卸载开始 version=" + BuildInfo.Version + " dir=" + dir + " silent=" + a.Silent + " deleteData=" + a.DeleteData);
            bool ok = true;
            try
            {
                if (!string.IsNullOrEmpty(dir) && Directory.Exists(dir))
                {
                    progress(5, "正在关闭 " + Constants.AppName + " ...");
                    Fs.KillProcessesUnder(dir, null);
                }

                progress(10, "正在停止并删除安全桌面系统服务 ...");
                ServiceControl.Uninstall();

                progress(25, "正在删除快捷方式 ...");
                Fs.DeleteShortcutsForInstall(dir);

                progress(40, "正在删除卸载注册表信息 ...");
                Fs.DeleteUninstallRegistry();

                progress(55, "正在删除安装目录 ...");
                bool gone = Fs.DeleteDirectoryWithRetry(dir, 5);
                if (!gone)
                {
                    ok = false;
                    LastError = "安装目录未能完全删除（可能被占用）：" + dir;
                    Log.Write("安装目录未能完全删除（可能被占用）：" + dir);
                }

                progress(75, "正在清理数据 ...");
                if (a.DeleteData)
                {
                    foreach (string d in Installer.ExistingDataDirs())
                    {
                        try
                        {
                            Directory.Delete(d, true);
                            Log.Write("已删除用户数据目录 " + d);
                        }
                        catch (Exception ex)
                        {
                            ok = false;
                            LastError = (LastError.Length == 0 ? "" : LastError + "；") + "删除用户数据目录失败 " + d + "：" + ex.Message;
                            Log.Write("删除用户数据目录失败 " + d + "：" + ex.Message);
                        }
                    }
                    if (Installer.ExistingDataDirs().Length == 0) Log.Write("未发现用户数据目录（无需删除）");
                }
                else Log.Write("保留用户数据目录（默认行为）");

                progress(90, "正在收尾 ...");
                if (a.FromTemp)
                {
                    try { Log.Write("安排删除临时卸载器 " + Fs.GetExePath()); } catch { }
                    Fs.ScheduleDeleteSelf(Fs.GetExePath());
                }
                progress(100, "卸载完成");
                Log.Write("==== 卸载结束 ok=" + ok);
                return ok ? 0 : 1;
            }
            catch (Exception ex)
            {
                LastError = ex.Message;
                Log.Write("==== 卸载失败: " + ex);
                if (a.FromTemp) Fs.ScheduleDeleteSelf(Fs.GetExePath());
                return 1;
            }
        }
    }

    // =====================================================================================
    //  Brand UI (WinForms, .NET Framework 4.x / C# 5 compatible, GDI+ custom drawn)
    //  Window 860x590: left brand panel 296 + right content 564. All type sizes are px (min 12).
    //  Install / uninstall core logic lives above and is intentionally untouched by this section.
    // =====================================================================================

    internal enum UiButtonKind
    {
        Primary,
        Secondary,
        Ghost,
        Danger
    }

    internal static class Ui
    {
        // ---- brand + light palette (design tokens) ----
        public static readonly Color Primary = Color.FromArgb(0x5B, 0x4B, 0xD7);
        public static readonly Color PrimaryHover = Color.FromArgb(0x4D, 0x3F, 0xC4);
        public static readonly Color PrimaryPressed = Color.FromArgb(0x42, 0x35, 0xAE);
        public static readonly Color PrimarySoft = Color.FromArgb(0xEE, 0xEC, 0xFF);
        public static readonly Color PrimarySoft2 = Color.FromArgb(0xE2, 0xDE, 0xFF);
        public static readonly Color Blue = Color.FromArgb(0x2F, 0x66, 0xD9);
        public static readonly Color Surface = Color.FromArgb(0xFF, 0xFF, 0xFF);
        public static readonly Color Surface2 = Color.FromArgb(0xF8, 0xF9, 0xFC);
        public static readonly Color Surface3 = Color.FromArgb(0xF1, 0xF3, 0xF8);
        public static readonly Color Ink = Color.FromArgb(0x17, 0x1B, 0x26);
        public static readonly Color Ink2 = Color.FromArgb(0x3E, 0x47, 0x59);
        public static readonly Color Muted = Color.FromArgb(0x66, 0x70, 0x85);
        public static readonly Color Faint = Color.FromArgb(0x8A, 0x94, 0xA6);
        public static readonly Color Line = Color.FromArgb(0xE4, 0xE8, 0xF0);
        public static readonly Color Line2 = Color.FromArgb(0xEE, 0xF1, 0xF6);
        public static readonly Color LineStrong = Color.FromArgb(0xD3, 0xD9, 0xE5);
        public static readonly Color Success = Color.FromArgb(0x0B, 0x7F, 0x50);
        public static readonly Color SuccessSoft = Color.FromArgb(0xE7, 0xF6, 0xEE);
        public static readonly Color SuccessLine = Color.FromArgb(0xC4, 0xE8, 0xD6);
        public static readonly Color Danger = Color.FromArgb(0xB4, 0x23, 0x18);
        public static readonly Color DangerHover = Color.FromArgb(0x9A, 0x1D, 0x13);
        public static readonly Color DangerPressed = Color.FromArgb(0x7F, 0x16, 0x0F);
        public static readonly Color DangerSoft = Color.FromArgb(0xFD, 0xED, 0xEA);
        public static readonly Color DangerLine = Color.FromArgb(0xF2, 0xC8, 0xC1);
        public static readonly Color Warn = Color.FromArgb(0xB4, 0x53, 0x09);

        // opaque light text for the gradient brand panel (GDI text does not blend alpha)
        public static readonly Color BrandTextSoft = Color.FromArgb(0xEB, 0xF0, 0xEE, 0xFF);
        public static readonly Color BrandTextDim = Color.FromArgb(0xE3, 0xEB, 0xEA, 0xFF);

        private static readonly Dictionary<string, Font> FontCache = new Dictionary<string, Font>();
        private static readonly object FontGate = new object();

        private static bool logoLoaded;
        private static Image logoImage;
        private static bool wordmarkLoaded;
        private static FontFamily wordmarkFamily;
        private static IntPtr wordmarkMemory = IntPtr.Zero;
        private static PrivateFontCollection wordmarkCollection;

        public static Font Font(float px, FontStyle style)
        {
            string key = ((int)Math.Round(px * 100f)).ToString() + "|" + ((int)style).ToString();
            lock (FontGate)
            {
                Font cached;
                if (FontCache.TryGetValue(key, out cached)) return cached;
                Font f = null;
                try { f = new Font("Microsoft YaHei UI", px, style, GraphicsUnit.Pixel); } catch { }
                if (f == null) { try { f = new Font("Microsoft YaHei", px, style, GraphicsUnit.Pixel); } catch { } }
                if (f == null) f = new Font(SystemFonts.MessageBoxFont.FontFamily, px, style, GraphicsUnit.Pixel);
                FontCache[key] = f;
                return f;
            }
        }

        /** Kept for compatibility with the old call sites: size is in points. */
        public static Font FontOf(float size, FontStyle style)
        {
            return Font(size * 96f / 72f, style);
        }

        public static Font Mono(float px, FontStyle style)
        {
            string key = "m|" + ((int)Math.Round(px * 100f)).ToString() + "|" + ((int)style).ToString();
            lock (FontGate)
            {
                Font cached;
                if (FontCache.TryGetValue(key, out cached)) return cached;
                Font f = null;
                try { f = new Font("Cascadia Mono", px, style, GraphicsUnit.Pixel); } catch { }
                if (f == null) { try { f = new Font("Consolas", px, style, GraphicsUnit.Pixel); } catch { } }
                if (f == null) { try { f = new Font("Courier New", px, style, GraphicsUnit.Pixel); } catch { } }
                if (f == null) f = new Font(SystemFonts.MessageBoxFont.FontFamily, px, style, GraphicsUnit.Pixel);
                FontCache[key] = f;
                return f;
            }
        }

        public static Image Logo()
        {
            if (logoLoaded) return logoImage;
            logoLoaded = true;
            try
            {
                using (Stream s = Assembly.GetExecutingAssembly().GetManifestResourceStream("YanYuRemote.logo.png"))
                {
                    if (s != null)
                    {
                        using (MemoryStream ms = new MemoryStream())
                        {
                            s.CopyTo(ms);
                            using (Image tmp = Image.FromStream(ms)) { logoImage = new Bitmap(tmp); }
                        }
                    }
                }
            }
            catch { logoImage = null; }
            return logoImage;
        }

        public static FontFamily WordmarkFamily()
        {
            if (wordmarkLoaded) return wordmarkFamily;
            wordmarkLoaded = true;
            try
            {
                using (Stream s = Assembly.GetExecutingAssembly().GetManifestResourceStream("YanYuRemote.wordmark.ttf"))
                {
                    if (s != null)
                    {
                        byte[] data = new byte[s.Length];
                        int off = 0;
                        while (off < data.Length)
                        {
                            int n = s.Read(data, off, data.Length - off);
                            if (n <= 0) break;
                            off += n;
                        }
                        if (off > 0)
                        {
                            wordmarkMemory = Marshal.AllocHGlobal(off);
                            Marshal.Copy(data, 0, wordmarkMemory, off);
                            wordmarkCollection = new PrivateFontCollection();
                            wordmarkCollection.AddMemoryFont(wordmarkMemory, off);
                            if (wordmarkCollection.Families.Length > 0) wordmarkFamily = wordmarkCollection.Families[0];
                        }
                    }
                }
            }
            catch { wordmarkFamily = null; }
            if (wordmarkFamily == null)
            {
                string[] candidates = new string[] { "华文楷体", "STKaiti", "楷体", "KaiTi" };
                for (int i = 0; i < candidates.Length && wordmarkFamily == null; i++)
                {
                    try { wordmarkFamily = new FontFamily(candidates[i]); } catch { }
                }
            }
            return wordmarkFamily;
        }

        public static Font Wordmark(float px)
        {
            string key = "w|" + ((int)Math.Round(px * 100f)).ToString();
            lock (FontGate)
            {
                Font cached;
                if (FontCache.TryGetValue(key, out cached)) return cached;
                FontFamily fam = WordmarkFamily();
                Font f = fam == null ? Font(px, FontStyle.Regular) : new Font(fam, px, FontStyle.Regular, GraphicsUnit.Pixel);
                FontCache[key] = f;
                return f;
            }
        }

        // ---- drawing helpers ----
        public static GraphicsPath RoundPath(float x, float y, float w, float h, float radius)
        {
            GraphicsPath path = new GraphicsPath();
            if (w <= 0f || h <= 0f) return path;
            float d = radius * 2f;
            if (d > w) d = w;
            if (d > h) d = h;
            if (d <= 0.1f)
            {
                path.AddRectangle(new RectangleF(x, y, w, h));
                return path;
            }
            path.AddArc(x, y, d, d, 180f, 90f);
            path.AddArc(x + w - d, y, d, d, 270f, 90f);
            path.AddArc(x + w - d, y + h - d, d, d, 0f, 90f);
            path.AddArc(x, y + h - d, d, d, 90f, 90f);
            path.CloseFigure();
            return path;
        }

        public static void FillRound(Graphics g, RectangleF r, float radius, Color color)
        {
            using (GraphicsPath p = RoundPath(r.X, r.Y, r.Width, r.Height, radius))
            using (SolidBrush b = new SolidBrush(color))
            {
                g.FillPath(b, p);
            }
        }

        public static void StrokeRound(Graphics g, float x, float y, float w, float h, float radius, Color color, float width)
        {
            using (GraphicsPath p = RoundPath(x, y, w, h, radius))
            using (Pen pen = new Pen(color, width))
            {
                pen.Alignment = PenAlignment.Center;
                g.DrawPath(pen, p);
            }
        }

        public static void Text(Graphics g, string text, Font font, Color color, Rectangle rect, TextFormatFlags flags)
        {
            if (string.IsNullOrEmpty(text)) return;
            TextRenderer.DrawText(g, text, font, rect, color,
                flags | TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding);
        }

        public static int TextWidth(string text, Font font)
        {
            if (string.IsNullOrEmpty(text)) return 0;
            Size s = TextRenderer.MeasureText(text, font, new Size(4000, 200),
                TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding | TextFormatFlags.SingleLine);
            return s.Width;
        }

        public static string FitText(string text, Font font, int width, int height)
        {
            if (string.IsNullOrEmpty(text)) return "";
            if (width < 20) width = 20;
            TextFormatFlags flags = TextFormatFlags.WordBreak | TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding;
            Size need = TextRenderer.MeasureText(text, font, new Size(width, 10000), flags);
            if (need.Height <= height) return text;
            int lo = 0;
            int hi = text.Length;
            while (lo < hi)
            {
                int mid = (lo + hi + 1) / 2;
                string trial = text.Substring(0, mid) + "…";
                Size m = TextRenderer.MeasureText(trial, font, new Size(width, 10000), flags);
                if (m.Height <= height) lo = mid; else hi = mid - 1;
            }
            if (lo <= 0) return "…";
            // do not cut a surrogate pair in half
            if (lo < text.Length && char.IsHighSurrogate(text[lo - 1])) lo--;
            return lo <= 0 ? "…" : text.Substring(0, lo) + "…";
        }

        public static void Check(Graphics g, RectangleF r, Color color, float width)
        {
            using (Pen p = new Pen(color, width))
            {
                p.StartCap = LineCap.Round;
                p.EndCap = LineCap.Round;
                p.LineJoin = LineJoin.Round;
                PointF[] pts = new PointF[]
                {
                    new PointF(r.X + r.Width * 0.16f, r.Y + r.Height * 0.54f),
                    new PointF(r.X + r.Width * 0.41f, r.Y + r.Height * 0.78f),
                    new PointF(r.X + r.Width * 0.86f, r.Y + r.Height * 0.24f)
                };
                g.DrawLines(p, pts);
            }
        }

        public static void InfoIcon(Graphics g, float x, float y, float size, Color color)
        {
            using (Pen p = new Pen(color, 1.4f))
            {
                p.StartCap = LineCap.Round;
                p.EndCap = LineCap.Round;
                g.DrawEllipse(p, x, y, size, size);
                g.DrawLine(p, x + size * 0.5f, y + size * 0.44f, x + size * 0.5f, y + size * 0.70f);
            }
            using (SolidBrush b = new SolidBrush(color))
            {
                g.FillEllipse(b, x + size * 0.42f, y + size * 0.25f, size * 0.16f, size * 0.16f);
            }
        }

        public static void FolderIcon(Graphics g, float x, float y, float size, Color color)
        {
            using (Pen p = new Pen(color, 1.35f))
            {
                p.LineJoin = LineJoin.Round;
                p.StartCap = LineCap.Round;
                p.EndCap = LineCap.Round;
                float w = size;
                float h = size * 0.80f;
                float top = y + size - h;
                using (GraphicsPath path = new GraphicsPath())
                {
                    float r = 2.2f;
                    path.AddLine(x, top + r, x, top);
                    path.AddLine(x, top, x + w * 0.34f, top);
                    path.AddLine(x + w * 0.34f, top, x + w * 0.46f, top + h * 0.20f);
                    path.AddLine(x + w * 0.46f, top + h * 0.20f, x + w - r, top + h * 0.20f);
                    path.AddArc(x + w - 2f * r, top + h * 0.20f, 2f * r, 2f * r, -90f, 90f);
                    path.AddLine(x + w, top + h * 0.20f + r, x + w, top + h - r);
                    path.AddArc(x + w - 2f * r, top + h - 2f * r, 2f * r, 2f * r, 0f, 90f);
                    path.AddLine(x + w - r, top + h, x + r, top + h);
                    path.AddArc(x, top + h - 2f * r, 2f * r, 2f * r, 90f, 90f);
                    path.CloseFigure();
                    g.DrawPath(p, path);
                }
            }
        }

        public static void FileIcon(Graphics g, float x, float y, float size, Color color)
        {
            using (Pen p = new Pen(color, 1.35f))
            {
                p.LineJoin = LineJoin.Round;
                p.StartCap = LineCap.Round;
                p.EndCap = LineCap.Round;
                float w = size * 0.76f;
                float h = size;
                float fold = size * 0.30f;
                using (GraphicsPath path = new GraphicsPath())
                {
                    path.AddLine(x, y + 2f, x, y + h - 2f);
                    path.AddArc(x, y + h - 4f, 4f, 4f, 90f, 90f);
                    path.AddLine(x + 2f, y + h, x + w - 2f, y + h);
                    path.AddArc(x + w - 4f, y + h - 4f, 4f, 4f, 0f, 90f);
                    path.AddLine(x + w, y + h - 2f, x + w, y + fold);
                    path.AddLine(x + w, y + fold, x + w - fold, y);
                    path.AddLine(x + w - fold, y, x + 2f, y);
                    path.AddArc(x, y, 4f, 4f, 270f, 90f);
                    path.CloseFigure();
                    g.DrawPath(p, path);
                    g.DrawLine(p, x + w - fold, y, x + w - fold, y + fold);
                    g.DrawLine(p, x + w - fold, y + fold, x + w, y + fold);
                }
            }
        }

        public static string FormatMb(long bytes)
        {
            if (bytes <= 0) return "—";
            double mb = bytes / 1048576.0;
            if (mb >= 100.0) return Math.Round(mb).ToString("0") + " MB";
            return mb.ToString("0.#") + " MB";
        }

        public static void DrawStepper(Graphics g, int active, bool allDone, string[] labels)
        {
            int x = 34;
            int cy = 40; // circle centre y
            Font labelFontActive = Font(12f, FontStyle.Bold);
            Font labelFont = Font(12f, FontStyle.Regular);
            for (int i = 0; i < labels.Length; i++)
            {
                bool done = allDone || i < active;
                bool act = !allDone && i == active;
                RectangleF cr = new RectangleF(x, cy - 9, 18, 18);
                if (done)
                {
                    FillRound(g, cr, 9, SuccessSoft);
                    Check(g, new RectangleF(x + 5, cy - 4, 8, 8), Success, 1.8f);
                }
                else if (act)
                {
                    FillRound(g, cr, 9, Primary);
                    Text(g, (i + 1).ToString(), Font(11f, FontStyle.Bold), Color.White,
                        new Rectangle(x, cy - 9, 18, 18),
                        TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
                }
                else
                {
                    FillRound(g, cr, 9, Surface3);
                    Text(g, (i + 1).ToString(), Font(11f, FontStyle.Bold), Muted,
                        new Rectangle(x, cy - 9, 18, 18),
                        TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
                }
                Font lf = act ? labelFontActive : labelFont;
                Color lc = act ? Ink : (done ? Ink2 : Muted);
                int lw = TextWidth(labels[i], lf);
                Text(g, labels[i], lf, lc, new Rectangle(x + 24, cy - 11, lw + 4, 22),
                    TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
                x = x + 24 + lw;
                if (i < labels.Length - 1)
                {
                    x += 8;
                    using (Pen p = new Pen(LineStrong, 1f))
                    {
                        g.DrawLine(p, x, cy, x + 26, cy);
                    }
                    x += 26 + 8;
                }
            }
        }

        public static void DrawTitle(Graphics g, string title, string sub, Color titleColor)
        {
            Text(g, title, Font(24f, FontStyle.Bold), titleColor, new Rectangle(34, 82, 496, 32),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
            if (!string.IsNullOrEmpty(sub))
                Text(g, sub, Font(13f, FontStyle.Regular), Muted, new Rectangle(34, 119, 496, 21),
                    TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
        }

        public static void DrawCardLine(Graphics g, float x, float y, float w, float h, string left, string right, bool strongLeft)
        {
            FillRound(g, new RectangleF(x, y, w, h), 11f, Surface2);
            StrokeRound(g, x + 0.5f, y + 0.5f, w - 1f, h - 1f, 11f, Line, 1f);
            Font lf = strongLeft ? Font(12.5f, FontStyle.Bold) : Font(12f, FontStyle.Regular);
            Color lc = strongLeft ? Ink2 : Muted;
            int rw = string.IsNullOrEmpty(right) ? 0 : TextWidth(right, Mono(12f, FontStyle.Bold));
            int leftW = (int)w - 24 - rw - (rw > 0 ? 12 : 0);
            Text(g, left, lf, lc, new Rectangle((int)x + 12, (int)y, Math.Max(20, leftW), (int)h),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
            if (rw > 0)
                Text(g, right, Mono(12f, FontStyle.Bold), Ink2, new Rectangle((int)x + (int)w - 12 - rw - 2, (int)y, rw + 4, (int)h),
                    TextFormatFlags.Right | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
        }
    }

    internal sealed class UiPaintPanel : Panel
    {
        public Action<Graphics> Painter;

        public UiPaintPanel()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
            BackColor = Ui.Surface;
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;
            g.PixelOffsetMode = PixelOffsetMode.HighQuality;
            if (Painter != null) Painter(g);
        }
    }

    internal sealed class UiButton : Control
    {
        private UiButtonKind kind = UiButtonKind.Primary;
        private bool hover;
        private bool down;
        private bool showArrow;
        public float Radius = 12f;

        public UiButton()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                ControlStyles.ResizeRedraw | ControlStyles.SupportsTransparentBackColor | ControlStyles.Selectable, true);
            BackColor = Color.Transparent;
            TabStop = true;
            Cursor = Cursors.Hand;
            Font = Ui.Font(13.5f, FontStyle.Bold);
            AccessibleRole = AccessibleRole.PushButton;
        }

        public UiButtonKind Kind
        {
            get { return kind; }
            set { if (kind != value) { kind = value; Invalidate(); } }
        }

        public bool ShowArrow
        {
            get { return showArrow; }
            set { if (showArrow != value) { showArrow = value; Invalidate(); } }
        }

        protected override void OnTextChanged(EventArgs e)
        {
            base.OnTextChanged(e);
            AccessibleName = Text;
            Invalidate();
        }

        protected override void OnEnabledChanged(EventArgs e)
        {
            base.OnEnabledChanged(e);
            Cursor = Enabled ? Cursors.Hand : Cursors.Default;
            TabStop = Enabled;
            hover = false;
            down = false;
            Invalidate();
        }

        protected override void OnMouseEnter(EventArgs e) { base.OnMouseEnter(e); hover = true; Invalidate(); }
        protected override void OnMouseLeave(EventArgs e) { base.OnMouseLeave(e); hover = false; down = false; Invalidate(); }
        protected override void OnMouseDown(MouseEventArgs e)
        {
            base.OnMouseDown(e);
            if (Enabled && e.Button == MouseButtons.Left) { down = true; Focus(); Invalidate(); }
        }
        protected override void OnMouseUp(MouseEventArgs e)
        {
            base.OnMouseUp(e);
            if (e.Button == MouseButtons.Left)
            {
                bool click = down && Enabled && ClientRectangle.Contains(e.Location);
                down = false;
                Invalidate();
                if (click) OnClick(EventArgs.Empty);
            }
        }
        protected override void OnKeyDown(KeyEventArgs e)
        {
            base.OnKeyDown(e);
            if (Enabled && (e.KeyCode == Keys.Space || e.KeyCode == Keys.Enter))
            {
                e.Handled = true;
                e.SuppressKeyPress = true;
                OnClick(EventArgs.Empty);
            }
        }
        protected override void OnGotFocus(EventArgs e) { base.OnGotFocus(e); Invalidate(); }
        protected override void OnLostFocus(EventArgs e) { base.OnLostFocus(e); Invalidate(); }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;

            bool en = Enabled;
            bool focused = Focused && en && ShowFocusCues;
            float inset = focused ? 3f : 0f;
            RectangleF r = new RectangleF(inset, inset, Width - inset * 2f, Height - inset * 2f);
            float rad = Math.Min(Radius, Math.Min(r.Width, r.Height) / 2f);
            Color fill = Color.Transparent;
            Color border = Color.Transparent;
            Color text = Ui.Ink;

            if (!en)
            {
                if (kind == UiButtonKind.Ghost) text = Ui.Faint;
                else { fill = Ui.Surface3; text = Ui.Faint; border = kind == UiButtonKind.Secondary ? Ui.Line : Color.Transparent; }
            }
            else if (kind == UiButtonKind.Primary)
            {
                fill = down ? Ui.PrimaryPressed : (hover ? Ui.PrimaryHover : Ui.Primary);
                text = Color.White;
            }
            else if (kind == UiButtonKind.Danger)
            {
                fill = down ? Ui.DangerPressed : (hover ? Ui.DangerHover : Ui.Danger);
                text = Color.White;
            }
            else if (kind == UiButtonKind.Secondary)
            {
                fill = down ? Ui.Surface3 : (hover ? Ui.Surface2 : Ui.Surface);
                border = hover ? Ui.Primary : Ui.LineStrong;
                text = hover ? Ui.Primary : Ui.Ink;
            }
            else
            {
                fill = down ? Ui.PrimarySoft2 : (hover ? Ui.PrimarySoft : Color.Transparent);
                text = Ui.Primary;
            }

            if (fill != Color.Transparent) Ui.FillRound(g, r, rad, fill);
            if (border != Color.Transparent) Ui.StrokeRound(g, r.X + 0.5f, r.Y + 0.5f, r.Width - 1f, r.Height - 1f, rad, border, 1f);
            if (focused)
            {
                Color ring = (kind == UiButtonKind.Primary) ? Ui.Primary : (kind == UiButtonKind.Danger ? Ui.Danger : Ui.Primary);
                Ui.StrokeRound(g, 0.75f, 0.75f, Width - 1.5f, Height - 1.5f, rad + 2.5f, ring, 1.8f);
            }

            TextFormatFlags flags = TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding | TextFormatFlags.SingleLine |
                TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis;
            if (showArrow)
            {
                int tw = Ui.TextWidth(Text, Font);
                int aw = 11;
                int gap = 7;
                int total = tw + gap + aw;
                float sx = (Width - total) / 2f;
                if (sx < 4) sx = 4;
                Ui.Text(g, Text, Font, text, new Rectangle((int)Math.Round(sx), 0, tw + 4, Height),
                    flags | TextFormatFlags.Left);
                float ay = Height / 2f;
                float ax = sx + tw + gap;
                using (Pen p = new Pen(text, 1.6f))
                {
                    p.StartCap = LineCap.Round;
                    p.EndCap = LineCap.Round;
                    p.LineJoin = LineJoin.Round;
                    g.DrawLine(p, ax, ay, ax + aw, ay);
                    g.DrawLines(p, new PointF[]
                    {
                        new PointF(ax + aw - 4f, ay - 4f),
                        new PointF(ax + aw, ay),
                        new PointF(ax + aw - 4f, ay + 4f)
                    });
                }
            }
            else
            {
                Ui.Text(g, Text, Font, text, new Rectangle(0, 0, Width, Height),
                    flags | TextFormatFlags.HorizontalCenter);
            }
        }
    }

    internal sealed class UiCheckBox : Control
    {
        private bool isChecked;
        private bool hover;
        public string Title = "";
        public string Subtitle = "";
        public bool WrapSubtitle;

        public UiCheckBox()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                ControlStyles.ResizeRedraw | ControlStyles.SupportsTransparentBackColor | ControlStyles.Selectable, true);
            BackColor = Color.Transparent;
            TabStop = true;
            Cursor = Cursors.Hand;
            AccessibleRole = AccessibleRole.CheckButton;
        }

        public bool Checked
        {
            get { return isChecked; }
            set { if (isChecked != value) { isChecked = value; Invalidate(); } }
        }

        protected override void OnEnabledChanged(EventArgs e)
        {
            base.OnEnabledChanged(e);
            Cursor = Enabled ? Cursors.Hand : Cursors.Default;
            TabStop = Enabled;
            hover = false;
            Invalidate();
        }
        protected override void OnMouseEnter(EventArgs e) { base.OnMouseEnter(e); hover = true; Invalidate(); }
        protected override void OnMouseLeave(EventArgs e) { base.OnMouseLeave(e); hover = false; Invalidate(); }
        protected override void OnMouseUp(MouseEventArgs e)
        {
            base.OnMouseUp(e);
            if (Enabled && e.Button == MouseButtons.Left && ClientRectangle.Contains(e.Location)) Toggle();
        }
        protected override void OnKeyDown(KeyEventArgs e)
        {
            base.OnKeyDown(e);
            if (Enabled && (e.KeyCode == Keys.Space || e.KeyCode == Keys.Enter))
            {
                e.Handled = true;
                e.SuppressKeyPress = true;
                Toggle();
            }
        }
        protected override void OnGotFocus(EventArgs e) { base.OnGotFocus(e); Invalidate(); }
        protected override void OnLostFocus(EventArgs e) { base.OnLostFocus(e); Invalidate(); }

        private void Toggle()
        {
            if (!Enabled) return;
            isChecked = !isChecked;
            Invalidate();
            EventHandler h = CheckedChanged;
            if (h != null) h(this, EventArgs.Empty);
        }

        public event EventHandler CheckedChanged;

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;

            int boxTop = string.IsNullOrEmpty(Subtitle) ? (Height - 18) / 2 : 4;
            if (boxTop < 0) boxTop = 0;
            RectangleF box = new RectangleF(1, boxTop, 18, 18);
            if (isChecked)
            {
                if (Enabled)
                {
                    Ui.FillRound(g, box, 5f, Ui.Primary);
                    Ui.Check(g, new RectangleF(box.X + 4f, box.Y + 4f, 10f, 10f), Color.White, 1.8f);
                }
                else
                {
                    Ui.FillRound(g, box, 5f, Ui.Surface3);
                    Ui.StrokeRound(g, box.X + 0.5f, box.Y + 0.5f, 17f, 17f, 5f, Ui.LineStrong, 1f);
                    Ui.Check(g, new RectangleF(box.X + 4f, box.Y + 4f, 10f, 10f), Ui.Faint, 1.5f);
                }
            }
            else
            {
                Ui.FillRound(g, box, 5f, Enabled && hover ? Ui.Surface2 : Ui.Surface);
                Ui.StrokeRound(g, box.X + 0.5f, box.Y + 0.5f, 17f, 17f, 5f, Enabled && hover ? Ui.Primary : Ui.LineStrong, 1.2f);
            }
            if (Focused && ShowFocusCues)
            {
                Ui.StrokeRound(g, box.X - 2.5f, box.Y - 2.5f, 23f, 23f, 7f, Ui.Primary, 1.5f);
            }

            int textX = 30;
            int textW = Math.Max(20, Width - textX - 2);
            Ui.Text(g, Title, Ui.Font(13f, FontStyle.Bold), Enabled ? Ui.Ink : Ui.Ink2,
                new Rectangle(textX, 1, textW, 22),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
            if (!string.IsNullOrEmpty(Subtitle))
            {
                Rectangle sr = new Rectangle(textX, 22, textW, Math.Max(16, Height - 22));
                TextFormatFlags f = TextFormatFlags.Left | TextFormatFlags.Top;
                if (WrapSubtitle) f |= TextFormatFlags.WordBreak;
                else f |= TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis;
                Ui.Text(g, Subtitle, Ui.Font(12f, FontStyle.Regular), Ui.Muted, sr, f);
            }
        }
    }

    internal sealed class UiIconButton : Control
    {
        private bool hover;
        private bool down;

        public UiIconButton()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                ControlStyles.ResizeRedraw | ControlStyles.SupportsTransparentBackColor | ControlStyles.Selectable, true);
            BackColor = Color.Transparent;
            TabStop = true;
            Cursor = Cursors.Hand;
            AccessibleRole = AccessibleRole.PushButton;
            AccessibleName = "关闭";
        }

        protected override void OnMouseEnter(EventArgs e) { base.OnMouseEnter(e); hover = true; Invalidate(); }
        protected override void OnMouseLeave(EventArgs e) { base.OnMouseLeave(e); hover = false; down = false; Invalidate(); }
        protected override void OnMouseDown(MouseEventArgs e)
        {
            base.OnMouseDown(e);
            if (e.Button == MouseButtons.Left) { down = true; Focus(); Invalidate(); }
        }
        protected override void OnMouseUp(MouseEventArgs e)
        {
            base.OnMouseUp(e);
            if (e.Button == MouseButtons.Left)
            {
                bool click = down && ClientRectangle.Contains(e.Location);
                down = false;
                Invalidate();
                if (click) OnClick(EventArgs.Empty);
            }
        }
        protected override void OnKeyDown(KeyEventArgs e)
        {
            base.OnKeyDown(e);
            if (e.KeyCode == Keys.Space || e.KeyCode == Keys.Enter)
            {
                e.Handled = true;
                e.SuppressKeyPress = true;
                OnClick(EventArgs.Empty);
            }
        }
        protected override void OnGotFocus(EventArgs e) { base.OnGotFocus(e); Invalidate(); }
        protected override void OnLostFocus(EventArgs e) { base.OnLostFocus(e); Invalidate(); }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            if (hover) Ui.FillRound(g, new RectangleF(0, 0, Width, Height), 8f, Ui.Surface3);
            if (Focused && ShowFocusCues) Ui.StrokeRound(g, 0.75f, 0.75f, Width - 1.5f, Height - 1.5f, 8f, Ui.Primary, 1.5f);
            Color c = hover ? Ui.Ink : Ui.Muted;
            using (Pen p = new Pen(c, 1.5f))
            {
                p.StartCap = LineCap.Round;
                p.EndCap = LineCap.Round;
                float m = 9f;
                g.DrawLine(p, m, m, Width - m, Height - m);
                g.DrawLine(p, Width - m, m, m, Height - m);
            }
        }
    }

    internal sealed class UiProgressBar : Control
    {
        private int val;

        public UiProgressBar()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
            BackColor = Ui.Surface;
            AccessibleRole = AccessibleRole.ProgressBar;
            AccessibleName = "安装进度";
        }

        public int Value
        {
            get { return val; }
            set
            {
                int v = value;
                if (v < 0) v = 0;
                if (v > 100) v = 100;
                if (val != v) { val = v; Invalidate(); }
            }
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            float top = (Height - 8f) / 2f;
            Ui.FillRound(g, new RectangleF(0, top, Width, 8f), 4f, Ui.Line2);
            if (val <= 0) return;
            float w = Width * (val / 100f);
            if (w < 8f) w = 8f;
            if (w > Width) w = Width;
            RectangleF fr = new RectangleF(0, top, w, 8f);
            using (GraphicsPath path = Ui.RoundPath(fr.X, fr.Y, fr.Width, fr.Height, 4f))
            using (LinearGradientBrush br = new LinearGradientBrush(new RectangleF(0, top, Math.Max(1f, Width), 8f),
                Ui.Primary, Ui.Blue, 0f))
            {
                ColorBlend blend = new ColorBlend();
                blend.Colors = new Color[] { Ui.Primary, Color.FromArgb(0x4A, 0x5F, 0xE4), Ui.Blue };
                blend.Positions = new float[] { 0f, 0.48f, 1f };
                br.InterpolationColors = blend;
                g.FillPath(br, path);
            }
        }
    }

    internal sealed class BrandPanel : Panel
    {
        public string Heading1 = "远程桌面，";
        public string Heading2 = "快而稳。";
        public string Lead = "装好这台电脑，就能被你的手机或其他电脑安全地连接。";
        public string[] Points = new string[0];
        public string VersionText = "";

        public BrandPanel()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
            BackColor = Ui.Primary;
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.TextRenderingHint = TextRenderingHint.AntiAliasGridFit;
            g.InterpolationMode = InterpolationMode.HighQualityBicubic;

            Rectangle rect = ClientRectangle;
            using (LinearGradientBrush br = new LinearGradientBrush(rect, Ui.Primary, Ui.Blue, 45f))
            {
                ColorBlend blend = new ColorBlend();
                blend.Colors = new Color[] { Ui.Primary, Color.FromArgb(0x4A, 0x5F, 0xE4), Ui.Blue };
                blend.Positions = new float[] { 0f, 0.48f, 1f };
                br.InterpolationColors = blend;
                g.FillRectangle(br, rect);
            }

            // soft highlight in the upper-right corner
            using (GraphicsPath gp = new GraphicsPath())
            {
                gp.AddEllipse(110, -100, 340, 340);
                using (PathGradientBrush pgb = new PathGradientBrush(gp))
                {
                    pgb.CenterColor = Color.FromArgb(48, 255, 255, 255);
                    pgb.SurroundColors = new Color[] { Color.FromArgb(0, 255, 255, 255) };
                    g.FillPath(pgb, gp);
                }
            }
            // decorative rings
            using (Pen p = new Pen(Color.FromArgb(32, 255, 255, 255), 1f)) g.DrawEllipse(p, 66f, 8f, 460f, 460f);
            using (Pen p2 = new Pen(Color.FromArgb(24, 255, 255, 255), 1f)) g.DrawEllipse(p2, 116f, 70f, 340f, 340f);

            // logo
            Rectangle lr = new Rectangle(30, 34, 38, 38);
            Image logo = Ui.Logo();
            if (logo != null)
            {
                using (GraphicsPath clip = Ui.RoundPath(lr.X, lr.Y, lr.Width, lr.Height, 11f))
                {
                    g.SetClip(clip);
                    g.DrawImage(logo, lr);
                    g.ResetClip();
                }
            }
            else
            {
                Ui.FillRound(g, new RectangleF(lr.X, lr.Y, lr.Width, lr.Height), 11f, Color.FromArgb(240, 245, 243, 255));
                using (Pen p = new Pen(Ui.Primary, 2.4f))
                {
                    p.StartCap = LineCap.Round;
                    p.EndCap = LineCap.Round;
                    g.DrawArc(p, lr.X + 9f, lr.Y + 9f, 20f, 20f, 200f, 300f);
                }
            }

            Ui.Text(g, "妍宇远程", Ui.Wordmark(29f), Color.White, new Rectangle(78, 34, 200, 38),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);

            Ui.Text(g, Heading1, Ui.Font(24f, FontStyle.Bold), Color.White, new Rectangle(30, 114, 236, 34),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
            Ui.Text(g, Heading2, Ui.Font(24f, FontStyle.Bold), Color.White, new Rectangle(30, 148, 236, 34),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);

            Ui.Text(g, Lead, Ui.Font(13f, FontStyle.Regular), Ui.BrandTextSoft, new Rectangle(30, 194, 236, 64),
                TextFormatFlags.Left | TextFormatFlags.Top | TextFormatFlags.WordBreak);

            if (Points != null)
            {
                for (int i = 0; i < Points.Length && i < 4; i++)
                {
                    int y = 264 + i * 32;
                    Ui.FillRound(g, new RectangleF(30, y, 22, 22), 7f, Color.FromArgb(34, 255, 255, 255));
                    Ui.Check(g, new RectangleF(36.5f, y + 6.5f, 9f, 9f), Color.White, 1.6f);
                    Ui.Text(g, Points[i], Ui.Font(12.5f, FontStyle.Regular), Ui.BrandTextSoft,
                        new Rectangle(61, y - 1, 212, 24),
                        TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
                }
            }

            Ui.Text(g, VersionText, Ui.Font(12f, FontStyle.Regular), Ui.BrandTextDim, new Rectangle(30, 540, 240, 20),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
        }
    }

    internal sealed class SetupForm : Form
    {
        [DllImport("user32.dll")] private static extern bool ReleaseCapture();
        [DllImport("user32.dll")] private static extern IntPtr SendMessage(IntPtr hWnd, int msg, IntPtr wParam, IntPtr lParam);

        private enum Page { Location, Progress, Finish, Error }

        private const int WinW = 860;
        private const int WinH = 590;
        private const int ContentX = 34;
        private const int ContentW = 496;
        private static readonly string[] Steps = new string[] { "安装位置", "安装", "完成" };

        private readonly SetupArgs args;
        private readonly string initialDir;
        private readonly string oldDir;
        private readonly string payloadSizeText;
        private readonly bool previewMode;
        private readonly TextBox pathBox;
        private readonly UiButton browseBtn;
        private readonly UiButton primaryBtn;
        private readonly UiButton secondaryBtn;
        private readonly UiCheckBox shortcutInfo;
        private readonly UiCheckBox launchCheck;
        private readonly UiCheckBox removeOldCheck;
        private readonly UiCheckBox runCheck;
        private readonly UiProgressBar bar;
        private readonly UiPaintPanel body;
        private readonly BrandPanel brand;
        private readonly UiIconButton closeBtn;
        private Page page;
        private bool installing;
        private string installDir;
        private string fieldError = "";
        private string errorText = "";
        private string currentStatus = "";
        private string etaText = "正在准备";
        private int currentPct;
        private DateTime installStart;
        private bool hoverPath;
        public int ExitCode;

        public SetupForm(SetupArgs a)
        {
            args = a;
            previewMode = !string.IsNullOrEmpty(a.UiPreview);
            string d = null;
            try { d = Installer.DefaultInstallDir(); } catch { }
            initialDir = d == null ? Installer.LegacyInstallDir() : d;
            oldDir = Installer.ReadOldInstallDir(initialDir);
            installDir = initialDir;
            ExitCode = 0;
            long payloadBytes = 0;
            try { payloadBytes = Installer.PayloadUncompressedBytes(); } catch { }
            payloadSizeText = Ui.FormatMb(payloadBytes);

            Text = Constants.AppName + " 安装";
            ClientSize = new Size(WinW, WinH);
            FormBorderStyle = FormBorderStyle.None;
            MaximizeBox = false;
            MinimizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            TopMost = true; // keep the installer window visible above the browser / remote-control window
            ShowInTaskbar = true;
            KeyPreview = true;
            AutoScaleMode = AutoScaleMode.None;
            BackColor = Ui.Surface;
            Font = Ui.Font(12f, FontStyle.Regular);
            DoubleBuffered = true;

            brand = new BrandPanel();
            brand.Location = new Point(0, 0);
            brand.Size = new Size(296, WinH);
            brand.Heading1 = "远程桌面，";
            brand.Heading2 = "快而稳。";
            brand.Lead = "装好这台电脑，就能被你的手机或其他电脑安全地连接。";
            brand.Points = new string[] { "同一网络自动直连", "文件互传与在线播放", "画质随网络自动调整" };
            brand.VersionText = "版本 " + BuildInfo.Version + "  ·  Windows 10/11 64 位";
            brand.MouseDown += delegate(object s, MouseEventArgs e) { if (e.Button == MouseButtons.Left) BeginDrag(); };
            Controls.Add(brand);

            body = new UiPaintPanel();
            body.Location = new Point(296, 0);
            body.Size = new Size(564, WinH);
            body.Painter = delegate(Graphics g) { PaintBody(g); };
            body.MouseDown += delegate(object s, MouseEventArgs e) { if (e.Button == MouseButtons.Left) BeginDrag(); };
            Controls.Add(body);

            pathBox = new TextBox();
            pathBox.BorderStyle = BorderStyle.None;
            pathBox.BackColor = Color.White;
            pathBox.ForeColor = Ui.Ink;
            pathBox.Font = Ui.Font(13f, FontStyle.Regular);
            pathBox.Location = new Point(70, 190);
            pathBox.Size = new Size(352, 22);
            pathBox.Text = initialDir;
            pathBox.AccessibleName = "安装目录";
            pathBox.TabIndex = 0;
            pathBox.TextChanged += delegate
            {
                if (fieldError.Length > 0) fieldError = "";
                body.Invalidate();
            };
            pathBox.Enter += delegate { body.Invalidate(); };
            pathBox.Leave += delegate { body.Invalidate(); };
            pathBox.MouseEnter += delegate { hoverPath = true; body.Invalidate(); };
            pathBox.MouseLeave += delegate { hoverPath = false; body.Invalidate(); };
            body.Controls.Add(pathBox);

            browseBtn = new UiButton();
            browseBtn.Kind = UiButtonKind.Secondary;
            browseBtn.Text = "浏览…";
            browseBtn.Font = Ui.Font(13f, FontStyle.Regular);
            browseBtn.Radius = 11f;
            browseBtn.Location = new Point(442, 180);
            browseBtn.Size = new Size(88, 42);
            browseBtn.TabIndex = 1;
            browseBtn.Click += delegate { DoBrowse(); };
            body.Controls.Add(browseBtn);

            shortcutInfo = new UiCheckBox();
            shortcutInfo.Title = "创建桌面快捷方式";
            shortcutInfo.Subtitle = "桌面与开始菜单快捷方式会自动创建";
            shortcutInfo.Checked = true;
            shortcutInfo.Enabled = false;
            shortcutInfo.TabStop = false;
            shortcutInfo.Visible = false;
            shortcutInfo.AccessibleName = shortcutInfo.Title;
            shortcutInfo.AccessibleDescription = shortcutInfo.Subtitle;
            shortcutInfo.Bounds = new Rectangle(ContentX, 280, ContentW, 52);
            body.Controls.Add(shortcutInfo);

            launchCheck = new UiCheckBox();
            launchCheck.Title = "安装完成后启动妍宇远程";
            launchCheck.Subtitle = args.NoLaunch ? "已通过 /NoLaunch 关闭自动启动" : "安装结束后直接打开客户端";
            launchCheck.Checked = !args.NoLaunch;
            launchCheck.Enabled = !args.NoLaunch;
            launchCheck.Bounds = new Rectangle(ContentX, 332, ContentW, 52);
            launchCheck.TabIndex = 2;
            launchCheck.Visible = false;
            launchCheck.AccessibleName = launchCheck.Title;
            launchCheck.AccessibleDescription = launchCheck.Subtitle;
            body.Controls.Add(launchCheck);

            removeOldCheck = new UiCheckBox();
            removeOldCheck.Title = "安装完成后删除旧版本目录";
            removeOldCheck.Subtitle = oldDir == null ? "" : oldDir;
            removeOldCheck.Checked = oldDir != null;
            removeOldCheck.Bounds = new Rectangle(ContentX, 384, ContentW, 52);
            removeOldCheck.TabIndex = 3;
            removeOldCheck.Visible = false;
            removeOldCheck.AccessibleName = removeOldCheck.Title;
            removeOldCheck.AccessibleDescription = removeOldCheck.Subtitle;
            body.Controls.Add(removeOldCheck);

            bar = new UiProgressBar();
            bar.Location = new Point(ContentX, 182);
            bar.Size = new Size(ContentW, 12);
            bar.Value = 0;
            bar.Visible = false;
            body.Controls.Add(bar);

            runCheck = new UiCheckBox();
            runCheck.Title = "运行 妍宇远程";
            runCheck.Subtitle = "完成后自动打开客户端";
            runCheck.Checked = !args.NoLaunch;
            runCheck.Bounds = new Rectangle(ContentX, 256, ContentW, 50);
            runCheck.TabIndex = 4;
            runCheck.Visible = false;
            runCheck.AccessibleName = runCheck.Title;
            runCheck.AccessibleDescription = runCheck.Subtitle;
            body.Controls.Add(runCheck);

            secondaryBtn = new UiButton();
            secondaryBtn.Kind = UiButtonKind.Secondary;
            secondaryBtn.Radius = 12f;
            secondaryBtn.Font = Ui.Font(13.5f, FontStyle.Bold);
            secondaryBtn.Location = new Point(298, 522);
            secondaryBtn.Size = new Size(94, 42);
            secondaryBtn.TabIndex = 5;
            secondaryBtn.Visible = false;
            secondaryBtn.Click += delegate { OnSecondary(); };
            body.Controls.Add(secondaryBtn);

            primaryBtn = new UiButton();
            primaryBtn.Kind = UiButtonKind.Primary;
            primaryBtn.Radius = 12f;
            primaryBtn.Font = Ui.Font(13.5f, FontStyle.Bold);
            primaryBtn.Location = new Point(402, 522);
            primaryBtn.Size = new Size(128, 42);
            primaryBtn.TabIndex = 6;
            primaryBtn.Visible = false;
            primaryBtn.Click += delegate { OnPrimary(); };
            body.Controls.Add(primaryBtn);

            closeBtn = new UiIconButton();
            closeBtn.Location = new Point(518, 18);
            closeBtn.Size = new Size(28, 28);
            closeBtn.TabIndex = 7;
            closeBtn.Visible = false;
            closeBtn.Click += delegate { if (!installing) Close(); };
            body.Controls.Add(closeBtn);

            FormClosing += delegate(object s, FormClosingEventArgs e)
            {
                if (installing) e.Cancel = true;
            };
            KeyDown += delegate(object s, KeyEventArgs e)
            {
                if (e.KeyCode == Keys.Escape && !installing)
                {
                    e.Handled = true;
                    Close();
                }
            };

            // ---- optional visual preview states (never perform file operations): --uipreview=install|progress|finish|error
            if (previewMode)
            {
                if (args.UiPreview == "progress")
                {
                    currentPct = 64;
                    currentStatus = "正在解压 妍宇远程（38 个文件）...";
                    etaText = "预计还需约 8 秒";
                    bar.Value = currentPct;
                    SetPage(Page.Progress);
                }
                else if (args.UiPreview == "finish")
                {
                    runCheck.Checked = !args.NoLaunch;
                    runCheck.Enabled = !args.NoLaunch;
                    currentPct = 100;
                    currentStatus = "安装完成";
                    SetPage(Page.Finish);
                }
                else if (args.UiPreview == "error")
                {
                    errorText = "无法写入安装目录：YOUR_INSTALL_DIR。请检查该目录的写入权限，或选择其他位置后重试。";
                    SetPage(Page.Error);
                }
                else SetPage(Page.Location);
            }
            else SetPage(Page.Location);

            Shown += delegate
            {
                Activate();
                BringToFront();
                if (page == Page.Location) { try { pathBox.Focus(); pathBox.SelectionStart = pathBox.Text.Length; pathBox.SelectionLength = 0; } catch { } }
            };
        }

        protected override CreateParams CreateParams
        {
            get
            {
                CreateParams cp = base.CreateParams;
                cp.ClassStyle |= 0x20000; // CS_DROPSHADOW
                return cp;
            }
        }

        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            UpdateRegion();
        }

        protected override void OnResize(EventArgs e)
        {
            base.OnResize(e);
            UpdateRegion();
        }

        private void UpdateRegion()
        {
            try
            {
                using (GraphicsPath p = Ui.RoundPath(0, 0, Width, Height, 24f))
                {
                    Region = new Region(p);
                }
            }
            catch { }
        }

        private void BeginDrag()
        {
            try
            {
                if (WindowState != FormWindowState.Normal) return;
                ReleaseCapture();
                SendMessage(Handle, 0xA1, (IntPtr)0x2, IntPtr.Zero);
            }
            catch { }
        }

        private void DoBrowse()
        {
            using (FolderBrowserDialog dlg = new FolderBrowserDialog())
            {
                dlg.Description = "选择" + Constants.AppName + "的安装目录";
                dlg.ShowNewFolderButton = true;
                try { if (Directory.Exists(pathBox.Text.Trim())) dlg.SelectedPath = pathBox.Text.Trim(); } catch { }
                if (dlg.ShowDialog(this) == DialogResult.OK)
                {
                    pathBox.Text = dlg.SelectedPath;
                }
            }
        }

        private static string FreeSpaceText(string path)
        {
            try
            {
                if (string.IsNullOrEmpty(path)) return "空间信息不可用";
                string full = Path.GetFullPath(path);
                string root = Path.GetPathRoot(full);
                if (string.IsNullOrEmpty(root)) return "空间信息不可用";
                DriveInfo di = new DriveInfo(root);
                if (!di.IsReady) return "磁盘未就绪";
                double gb = di.AvailableFreeSpace / 1073741824.0;
                string drive = root.TrimEnd('\\');
                string num = gb >= 100.0 ? gb.ToString("0") : gb.ToString("0.0");
                return drive + " 还有 " + num + " GB 可用";
            }
            catch { return "空间信息不可用"; }
        }

        private void SetPage(Page p)
        {
            page = p;
            UpdateControls();
            body.Invalidate();
        }

        private void UpdateControls()
        {
            bool loc = page == Page.Location;
            bool prog = page == Page.Progress;
            bool fin = page == Page.Finish;
            bool err = page == Page.Error;

            pathBox.Visible = loc;
            pathBox.Enabled = loc;
            browseBtn.Visible = loc;
            browseBtn.Enabled = loc;
            shortcutInfo.Visible = loc;
            launchCheck.Visible = loc;
            launchCheck.Enabled = loc && !args.NoLaunch;
            removeOldCheck.Visible = loc && oldDir != null;
            removeOldCheck.Enabled = loc;
            bar.Visible = prog;
            runCheck.Visible = fin;
            runCheck.Enabled = fin && !args.NoLaunch;
            runCheck.Checked = !args.NoLaunch && launchCheck.Checked;
            closeBtn.Visible = loc || err;
            secondaryBtn.Visible = loc || err;
            primaryBtn.Visible = loc || fin || err;

            if (loc)
            {
                secondaryBtn.Text = "取消";
                secondaryBtn.Bounds = new Rectangle(298, 522, 94, 42);
                primaryBtn.Text = "开始安装";
                primaryBtn.ShowArrow = true;
                primaryBtn.Bounds = new Rectangle(402, 522, 128, 42);
                primaryBtn.Kind = UiButtonKind.Primary;
                primaryBtn.Enabled = true;
                TabOrderForLocation();
            }
            else if (err)
            {
                secondaryBtn.Text = "返回修改";
                secondaryBtn.Bounds = new Rectangle(284, 522, 108, 42);
                primaryBtn.Text = "重试";
                primaryBtn.ShowArrow = false;
                primaryBtn.Bounds = new Rectangle(402, 522, 128, 42);
                primaryBtn.Kind = UiButtonKind.Primary;
                primaryBtn.Enabled = true;
                secondaryBtn.Enabled = true;
                closeBtn.Visible = true;
            }
            else if (fin)
            {
                primaryBtn.Text = "完成";
                primaryBtn.ShowArrow = false;
                primaryBtn.Bounds = new Rectangle(422, 522, 108, 42);
                primaryBtn.Kind = UiButtonKind.Primary;
                primaryBtn.Enabled = true;
                secondaryBtn.Visible = false;
            }
            else
            {
                // progress: no actions, keep window open
                primaryBtn.Visible = false;
                secondaryBtn.Visible = false;
                closeBtn.Visible = false;
            }
        }

        private void TabOrderForLocation()
        {
            pathBox.TabIndex = 0;
            browseBtn.TabIndex = 1;
            launchCheck.TabIndex = 2;
            removeOldCheck.TabIndex = 3;
            secondaryBtn.TabIndex = 4;
            primaryBtn.TabIndex = 5;
            closeBtn.TabIndex = 6;
        }

        private void OnSecondary()
        {
            if (previewMode) { Close(); return; }
            if (page == Page.Location) { Close(); return; }
            if (page == Page.Error)
            {
                fieldError = "";
                SetPage(Page.Location);
                try { pathBox.Focus(); } catch { }
            }
        }

        private void OnPrimary()
        {
            if (previewMode)
            {
                if (page == Page.Error) { fieldError = ""; SetPage(Page.Location); }
                else Close();
                return;
            }
            if (page == Page.Location || page == Page.Error) BeginInstall();
            else if (page == Page.Finish) DoFinish();
        }

        private void SetProgress(int pct, string text)
        {
            try
            {
                if (InvokeRequired)
                {
                    BeginInvoke((MethodInvoker)delegate { SetProgress(pct, text); });
                    return;
                }
                if (pct < 0) pct = 0;
                if (pct > 100) pct = 100;
                currentPct = pct;
                if (text != null) currentStatus = text;
                bar.Value = pct;
                if (pct >= 100) etaText = "正在完成安装";
                else if (pct < 3) etaText = "正在准备";
                else
                {
                    double elapsed = (DateTime.Now - installStart).TotalSeconds;
                    double remain = elapsed * (100 - pct) / (double)pct;
                    if (double.IsNaN(remain) || double.IsInfinity(remain) || remain > 900) etaText = "预计还需一会儿";
                    else
                    {
                        int sec = (int)Math.Ceiling(remain);
                        if (sec < 1) sec = 1;
                        etaText = "预计还需约 " + sec + " 秒";
                    }
                }
                body.Invalidate();
            }
            catch { }
        }

        private void BeginInstall()
        {
            string dirText = pathBox.Text == null ? "" : pathBox.Text.Trim();
            if (dirText.Length == 0)
            {
                fieldError = "请填写安装目录。";
                body.Invalidate();
                try { pathBox.Focus(); } catch { }
                return;
            }
            try { installDir = Path.GetFullPath(dirText.Trim()); }
            catch (Exception ex)
            {
                fieldError = "安装目录无效：" + ex.Message;
                body.Invalidate();
                try { pathBox.Focus(); } catch { }
                return;
            }
            // light validation: do not wait until the worker thread fails on an existing file
            try
            {
                if (File.Exists(installDir))
                {
                    fieldError = "安装路径是一个文件，请选择文件夹。";
                    body.Invalidate();
                    return;
                }
            }
            catch { }

            fieldError = "";
            currentStatus = "正在准备安装 ...";
            currentPct = 0;
            etaText = "正在准备";
            installStart = DateTime.Now;
            bar.Value = 0;
            installing = true;
            SetPage(Page.Progress);
            string old = Installer.ReadOldInstallDir(installDir);
            bool removeOld = removeOldCheck.Checked && old != null;
            Thread t = new Thread(delegate()
            {
                int rc = Installer.Install(args, installDir, old, removeOld, SetProgress);
                try { BeginInvoke((MethodInvoker)delegate { OnInstallFinished(rc); }); } catch { }
            });
            t.IsBackground = true;
            t.Start();
        }

        private void OnInstallFinished(int rc)
        {
            installing = false;
            if (rc == 0)
            {
                ExitCode = 0;
                currentPct = 100;
                currentStatus = "安装完成";
                bar.Value = 100;
                runCheck.Checked = !args.NoLaunch && launchCheck.Checked;
                runCheck.Enabled = !args.NoLaunch;
                SetPage(Page.Finish);
                try { primaryBtn.Focus(); } catch { }
            }
            else
            {
                ExitCode = 1;
                errorText = Installer.LastError;
                if (string.IsNullOrEmpty(errorText)) errorText = "安装过程中出现未知错误，请重试。";
                SetPage(Page.Error);
                try { primaryBtn.Focus(); } catch { }
            }
        }

        private void DoFinish()
        {
            if (runCheck.Checked && !args.NoLaunch)
            {
                try
                {
                    string exe = Path.Combine(installDir, Constants.ExeName);
                    if (File.Exists(exe))
                    {
                        ProcessStartInfo psi = new ProcessStartInfo(exe);
                        psi.WorkingDirectory = installDir;
                        psi.UseShellExecute = true;
                        Process.Start(psi);
                        Log.Write("启动 " + exe);
                    }
                }
                catch (Exception ex)
                {
                    Log.Write("启动失败: " + ex.Message);
                    MessageBox.Show(this, "启动失败：" + ex.Message, Constants.AppName, MessageBoxButtons.OK, MessageBoxIcon.Warning);
                }
            }
            Close();
        }

        // ------------------------------------------------------------ painting
        private void PaintBody(Graphics g)
        {
            switch (page)
            {
                case Page.Location: PaintLocation(g); break;
                case Page.Progress: PaintProgress(g); break;
                case Page.Finish: PaintFinish(g); break;
                case Page.Error: PaintError(g); break;
            }
        }

        private void PaintLocation(Graphics g)
        {
            Ui.DrawStepper(g, 0, false, Steps);
            Ui.DrawTitle(g, "安装妍宇远程", "选一个合适的位置，几秒钟就能装好。", Ui.Ink);

            Ui.Text(g, "安装到", Ui.Font(12f, FontStyle.Bold), Ui.Ink2, new Rectangle(ContentX, 156, 300, 18),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);

            bool focus = pathBox.Focused;
            if (focus)
            {
                Ui.StrokeRound(g, ContentX - 4f, 176f, 408f, 50f, 14f, Color.FromArgb(64, 91, 75, 215), 3f);
            }
            Ui.FillRound(g, new RectangleF(ContentX, 180, 400, 42), 11f, Ui.Surface);
            Ui.StrokeRound(g, ContentX + 0.5f, 180.5f, 399f, 41f, 11f, focus ? Ui.Primary : (hoverPath ? Color.FromArgb(0xB8, 0xBE, 0xCE) : Ui.LineStrong), 1.2f);
            Ui.FolderIcon(g, ContentX + 12f, 193f, 18f, Ui.Muted);

            // two hint lines under the path
            if (fieldError.Length > 0)
            {
                Ui.Text(g, fieldError, Ui.Font(12f, FontStyle.Bold), Ui.Danger, new Rectangle(ContentX, 229, ContentW, 18),
                    TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
                Ui.Text(g, DataDirHint(), Ui.Font(12f, FontStyle.Regular), Ui.Muted, new Rectangle(ContentX, 247, ContentW, 18),
                    TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
            }
            else
            {
                Ui.Text(g, DataDirHint(), Ui.Font(12f, FontStyle.Regular), Ui.Muted, new Rectangle(ContentX, 229, ContentW, 18),
                    TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
                string space = "解压后约 " + payloadSizeText + " · " + FreeSpaceText(pathBox.Text);
                Ui.Text(g, space, Ui.Font(12f, FontStyle.Regular), Ui.Muted, new Rectangle(ContentX, 247, ContentW, 18),
                    TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
            }

            // options dividers
            using (Pen p = new Pen(Ui.Line2, 1f))
            {
                g.DrawLine(p, ContentX, 276, ContentX + ContentW, 276);
                g.DrawLine(p, ContentX, 332, ContentX + ContentW, 332);
                if (oldDir != null)
                {
                    g.DrawLine(p, ContentX, 384, ContentX + ContentW, 384);
                    g.DrawLine(p, ContentX, 436, ContentX + ContentW, 436);
                }
                else
                {
                    g.DrawLine(p, ContentX, 384, ContentX + ContentW, 384);
                }
            }

            // legal + buttons
            Ui.Text(g, "继续即表示你已阅读并同意\r\n《妍宇远程用户协议》", Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX, 526, 252, 38), TextFormatFlags.Left | TextFormatFlags.Top);
        }

        private string DataDirHint()
        {
            return "数据目录：" + Installer.DataDirDescription() + "（默认保留，卸载时可选择删除）";
        }

        private static string StageTitle(int pct)
        {
            if (pct >= 100) return "正在完成安装";
            if (pct >= 96) return "正在清理旧版本";
            if (pct >= 94) return "正在写入卸载信息";
            if (pct >= 91) return "正在创建快捷方式";
            if (pct >= 88) return "正在写入卸载程序";
            if (pct >= 5) return "正在解压安装文件";
            if (pct >= 2) return "正在关闭正在运行的程序";
            return "正在准备安装";
        }

        private static string NextTitle(int pct)
        {
            if (pct < 88) return "写入卸载程序与卸载信息";
            if (pct < 91) return "创建快捷方式";
            if (pct < 94) return "写入卸载信息";
            if (pct < 96) return "清理旧版本目录";
            if (pct < 100) return "完成安装";
            return "—";
        }

        private void PaintProgress(Graphics g)
        {
            Ui.DrawStepper(g, 1, false, Steps);
            Ui.DrawTitle(g, "正在安装", "很快就装好了，请保持程序打开。", Ui.Ink);

            string stage = StageTitle(currentPct);
            Ui.Text(g, stage, Ui.Font(14f, FontStyle.Bold), Ui.Ink, new Rectangle(ContentX, 158, 420, 22),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
            Ui.Text(g, currentPct + "%", Ui.Mono(13f, FontStyle.Bold), Ui.Ink2, new Rectangle(ContentX + ContentW - 64, 158, 64, 22),
                TextFormatFlags.Right | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);

            Ui.InfoIcon(g, ContentX, 210f, 14f, Ui.Primary);
            string hint = "已安装到 " + installDir + " · " + etaText;
            Ui.Text(g, hint, Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX + 22, 206, ContentW - 22, 22),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);

            // current step card
            Ui.DrawCardLine(g, ContentX, 236, ContentW, 38, currentStatus.Length == 0 ? "正在准备 ..." : currentStatus, currentPct + "%", true);
            Ui.DrawCardLine(g, ContentX, 282, ContentW, 38, "接下来：" + NextTitle(currentPct), "等待中", false);

            Ui.Text(g, "安装进行中，请勿关闭窗口。", Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX, 526, ContentW, 22), TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
        }

        private void PaintFinish(Graphics g)
        {
            Ui.DrawStepper(g, 2, false, Steps);
            Ui.DrawTitle(g, "安装完成", "妍宇远程已安装到以下位置，可以开始使用了。", Ui.Ink);

            Ui.FillRound(g, new RectangleF(ContentX, 160, ContentW, 72), 16f, Ui.Surface2);
            Ui.StrokeRound(g, ContentX + 0.5f, 160.5f, ContentW - 1f, 71f, 16f, Ui.Line, 1f);
            Ui.FillRound(g, new RectangleF(ContentX + 16, 176, 40, 40), 12f, Ui.SuccessSoft);
            Ui.Check(g, new RectangleF(ContentX + 26, 186, 20, 20), Ui.Success, 2.2f);
            Ui.Text(g, Constants.AppName + "  " + BuildInfo.Version, Ui.Font(15f, FontStyle.Bold), Ui.Ink,
                new Rectangle(ContentX + 68, 174, ContentW - 84, 22),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
            Ui.Text(g, installDir, Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX + 68, 198, ContentW - 84, 20),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.PathEllipsis);

            Ui.Text(g, "之后可以从桌面快捷方式或开始菜单再次打开。卸载可在 Windows「应用和功能」中完成。",
                Ui.Font(12f, FontStyle.Regular), Ui.Muted, new Rectangle(ContentX, 316, ContentW, 40),
                TextFormatFlags.Left | TextFormatFlags.Top | TextFormatFlags.WordBreak);
        }

        private void PaintError(Graphics g)
        {
            Ui.DrawStepper(g, 1, false, Steps);

            Ui.FillRound(g, new RectangleF(ContentX, 84, 30, 30), 15f, Ui.DangerSoft);
            using (Pen p = new Pen(Ui.Danger, 2f))
            {
                p.StartCap = LineCap.Round;
                p.EndCap = LineCap.Round;
                g.DrawLine(p, ContentX + 15, 91, ContentX + 15, 101);
            }
            using (SolidBrush b = new SolidBrush(Ui.Danger)) g.FillEllipse(b, ContentX + 13.5f, 104.5f, 3f, 3f);

            Ui.Text(g, "安装未完成", Ui.Font(24f, FontStyle.Bold), Ui.Ink, new Rectangle(ContentX + 40, 82, ContentW - 40, 32),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
            Ui.Text(g, "安装过程中遇到问题，你可以返回修改安装位置后重试。", Ui.Font(13f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX, 119, ContentW, 21), TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);

            Ui.FillRound(g, new RectangleF(ContentX, 160, ContentW, 160), 16f, Ui.DangerSoft);
            Ui.StrokeRound(g, ContentX + 0.5f, 160.5f, ContentW - 1f, 159f, 16f, Ui.DangerLine, 1f);
            Ui.InfoIcon(g, ContentX + 16, 176f, 16f, Ui.Danger);
            Ui.Text(g, "错误信息", Ui.Font(12f, FontStyle.Bold), Ui.Danger, new Rectangle(ContentX + 40, 174, ContentW - 56, 18),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
            bool hasLog = !string.IsNullOrEmpty(args.LogPath);
            Font msgFont = Ui.Font(13f, FontStyle.Regular);
            string msg = Ui.FitText(errorText, msgFont, ContentW - 32, hasLog ? 82 : 104);
            Ui.Text(g, msg, msgFont, Ui.Ink2, new Rectangle(ContentX + 16, 200, ContentW - 32, hasLog ? 84 : 104),
                TextFormatFlags.Left | TextFormatFlags.Top | TextFormatFlags.WordBreak);
            if (hasLog)
            {
                Ui.Text(g, "日志：" + args.LogPath, Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                    new Rectangle(ContentX + 16, 297, ContentW - 32, 16),
                    TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.PathEllipsis);
            }
        }
    }

    internal sealed class UninstallForm : Form
    {
        [DllImport("user32.dll")] private static extern bool ReleaseCapture();
        [DllImport("user32.dll")] private static extern IntPtr SendMessage(IntPtr hWnd, int msg, IntPtr wParam, IntPtr lParam);

        private enum UPage { Confirm, Progress, Done, Error }

        private const int WinW = 860;
        private const int WinH = 590;
        private const int ContentX = 34;
        private const int ContentW = 496;
        private static readonly string[] Steps = new string[] { "确认卸载", "卸载", "完成" };

        private readonly SetupArgs args;
        private readonly bool previewMode;
        private readonly BrandPanel brand;
        private readonly UiPaintPanel body;
        private readonly UiCheckBox deleteDataCheck;
        private readonly UiProgressBar bar;
        private readonly UiButton primaryBtn;
        private readonly UiButton secondaryBtn;
        private readonly UiIconButton closeBtn;
        private UPage page;
        private bool running;
        private string dataDirsText = "";
        private string errorText = "";
        private string statusText = "";
        private string etaText = "正在准备";
        private int pct;
        private DateTime started;
        public int ExitCode;

        public UninstallForm(SetupArgs a)
        {
            args = a;
            previewMode = !string.IsNullOrEmpty(a.UiPreview);
            ExitCode = 0;
            Text = "卸载 " + Constants.AppName;
            ClientSize = new Size(WinW, WinH);
            FormBorderStyle = FormBorderStyle.None;
            MaximizeBox = false;
            MinimizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            TopMost = true;
            KeyPreview = true;
            AutoScaleMode = AutoScaleMode.None;
            BackColor = Ui.Surface;
            Font = Ui.Font(12f, FontStyle.Regular);
            DoubleBuffered = true;

            string appData = Installer.AppDataDirName();
            string primary = Installer.DataDirDescription();
            dataDirsText = Fs.SamePath(appData, primary) ? primary : primary + " 与 " + appData;

            brand = new BrandPanel();
            brand.Location = new Point(0, 0);
            brand.Size = new Size(296, WinH);
            brand.Heading1 = "卸载之前，";
            brand.Heading2 = "请确认。";
            brand.Lead = "程序文件与快捷方式会被移除；你的个人数据默认保留。";
            brand.Points = new string[] { "个人保存的文件不受影响", "用户数据可选一并删除", "随时可以重新安装" };
            brand.VersionText = "版本 " + BuildInfo.Version + "  ·  Windows 10/11 64 位";
            brand.MouseDown += delegate(object s, MouseEventArgs e) { if (e.Button == MouseButtons.Left) BeginDrag(); };
            Controls.Add(brand);

            body = new UiPaintPanel();
            body.Location = new Point(296, 0);
            body.Size = new Size(564, WinH);
            body.Painter = delegate(Graphics g) { PaintBody(g); };
            body.MouseDown += delegate(object s, MouseEventArgs e) { if (e.Button == MouseButtons.Left) BeginDrag(); };
            Controls.Add(body);

            deleteDataCheck = new UiCheckBox();
            deleteDataCheck.Title = "同时删除用户数据";
            deleteDataCheck.Subtitle = "将删除 " + dataDirsText + "（默认保留）；个人保存的文件不受影响。";
            deleteDataCheck.WrapSubtitle = true;
            deleteDataCheck.Checked = false;
            deleteDataCheck.Bounds = new Rectangle(ContentX, 252, ContentW, 72);
            deleteDataCheck.TabIndex = 2;
            deleteDataCheck.Visible = false;
            deleteDataCheck.AccessibleName = deleteDataCheck.Title;
            deleteDataCheck.AccessibleDescription = deleteDataCheck.Subtitle;
            body.Controls.Add(deleteDataCheck);

            bar = new UiProgressBar();
            bar.Location = new Point(ContentX, 182);
            bar.Size = new Size(ContentW, 12);
            bar.Visible = false;
            body.Controls.Add(bar);

            secondaryBtn = new UiButton();
            secondaryBtn.Kind = UiButtonKind.Secondary;
            secondaryBtn.Radius = 12f;
            secondaryBtn.Font = Ui.Font(13.5f, FontStyle.Bold);
            secondaryBtn.Location = new Point(298, 522);
            secondaryBtn.Size = new Size(94, 42);
            secondaryBtn.TabIndex = 5;
            secondaryBtn.Visible = false;
            secondaryBtn.Click += delegate { OnSecondary(); };
            body.Controls.Add(secondaryBtn);

            primaryBtn = new UiButton();
            primaryBtn.Kind = UiButtonKind.Primary;
            primaryBtn.Radius = 12f;
            primaryBtn.Font = Ui.Font(13.5f, FontStyle.Bold);
            primaryBtn.Location = new Point(402, 522);
            primaryBtn.Size = new Size(128, 42);
            primaryBtn.TabIndex = 6;
            primaryBtn.Visible = false;
            primaryBtn.Click += delegate { OnPrimary(); };
            body.Controls.Add(primaryBtn);

            closeBtn = new UiIconButton();
            closeBtn.Location = new Point(518, 18);
            closeBtn.Size = new Size(28, 28);
            closeBtn.TabIndex = 7;
            closeBtn.Visible = false;
            closeBtn.Click += delegate { if (!running) Close(); };
            body.Controls.Add(closeBtn);

            FormClosing += delegate(object s, FormClosingEventArgs e) { if (running) e.Cancel = true; };
            KeyDown += delegate(object s, KeyEventArgs e)
            {
                if (e.KeyCode == Keys.Escape && !running) { e.Handled = true; Close(); }
            };

            if (previewMode)
            {
                if (args.UiPreview == "uninstallprogress")
                {
                    pct = 55;
                    statusText = "正在删除安装目录 ...";
                    etaText = "预计还需约 3 秒";
                    bar.Value = pct;
                    SetPage(UPage.Progress);
                }
                else if (args.UiPreview == "uninstalldone")
                {
                    args.DeleteData = false;
                    SetPage(UPage.Done);
                }
                else if (args.UiPreview == "uninstallerror")
                {
                    errorText = "部分文件未能删除（可能仍被占用）：" + (args.Dir == null ? "" : args.Dir);
                    SetPage(UPage.Error);
                }
                else SetPage(UPage.Confirm);
            }
            else SetPage(UPage.Confirm);

            Shown += delegate { Activate(); BringToFront(); };
        }

        protected override CreateParams CreateParams
        {
            get
            {
                CreateParams cp = base.CreateParams;
                cp.ClassStyle |= 0x20000;
                return cp;
            }
        }

        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            UpdateRegion();
        }

        protected override void OnResize(EventArgs e)
        {
            base.OnResize(e);
            UpdateRegion();
        }

        private void UpdateRegion()
        {
            try
            {
                using (GraphicsPath p = Ui.RoundPath(0, 0, Width, Height, 24f))
                {
                    Region = new Region(p);
                }
            }
            catch { }
        }

        private void BeginDrag()
        {
            try
            {
                if (WindowState != FormWindowState.Normal) return;
                ReleaseCapture();
                SendMessage(Handle, 0xA1, (IntPtr)0x2, IntPtr.Zero);
            }
            catch { }
        }

        private void SetPage(UPage p)
        {
            page = p;
            UpdateControls();
            body.Invalidate();
        }

        private void UpdateControls()
        {
            bool confirm = page == UPage.Confirm;
            bool prog = page == UPage.Progress;
            bool done = page == UPage.Done;
            bool err = page == UPage.Error;

            deleteDataCheck.Visible = confirm;
            deleteDataCheck.Enabled = confirm;
            bar.Visible = prog;
            closeBtn.Visible = confirm || err;
            secondaryBtn.Visible = confirm || err;
            primaryBtn.Visible = confirm || done || err;

            if (confirm)
            {
                primaryBtn.Kind = UiButtonKind.Danger;
                primaryBtn.Text = "卸载";
                primaryBtn.ShowArrow = false;
                primaryBtn.Bounds = new Rectangle(422, 522, 108, 42);
                secondaryBtn.Text = "取消";
                secondaryBtn.Bounds = new Rectangle(318, 522, 94, 42);
                secondaryBtn.Enabled = true;
            }
            else if (err)
            {
                primaryBtn.Kind = UiButtonKind.Danger;
                primaryBtn.Text = "重试";
                primaryBtn.ShowArrow = false;
                primaryBtn.Bounds = new Rectangle(402, 522, 128, 42);
                secondaryBtn.Text = "关闭";
                secondaryBtn.Bounds = new Rectangle(318, 522, 94, 42);
                secondaryBtn.Enabled = true;
            }
            else if (done)
            {
                primaryBtn.Kind = UiButtonKind.Primary;
                primaryBtn.Text = "完成";
                primaryBtn.ShowArrow = false;
                primaryBtn.Bounds = new Rectangle(422, 522, 108, 42);
            }
        }

        private void OnSecondary()
        {
            if (previewMode) { Close(); return; }
            if (page == UPage.Confirm || page == UPage.Error) Close();
        }

        private void OnPrimary()
        {
            if (previewMode) { Close(); return; }
            if (page == UPage.Confirm || page == UPage.Error) BeginUninstall();
            else if (page == UPage.Done) Close();
        }

        private void SetProgress(int p, string text)
        {
            try
            {
                if (InvokeRequired)
                {
                    BeginInvoke((MethodInvoker)delegate { SetProgress(p, text); });
                    return;
                }
                if (p < 0) p = 0;
                if (p > 100) p = 100;
                pct = p;
                if (text != null) statusText = text;
                bar.Value = pct;
                if (pct >= 100) etaText = "正在完成";
                else if (pct < 3) etaText = "正在准备";
                else
                {
                    double elapsed = (DateTime.Now - started).TotalSeconds;
                    double remain = elapsed * (100 - pct) / (double)pct;
                    if (double.IsNaN(remain) || double.IsInfinity(remain) || remain > 900) etaText = "预计还需一会儿";
                    else
                    {
                        int sec = (int)Math.Ceiling(remain);
                        if (sec < 1) sec = 1;
                        etaText = "预计还需约 " + sec + " 秒";
                    }
                }
                body.Invalidate();
            }
            catch { }
        }

        private void BeginUninstall()
        {
            args.DeleteData = deleteDataCheck.Checked;
            statusText = "正在准备卸载 ...";
            pct = 0;
            etaText = "正在准备";
            started = DateTime.Now;
            bar.Value = 0;
            running = true;
            SetPage(UPage.Progress);
            Thread t = new Thread(delegate()
            {
                int rc = Uninstaller.UninstallCore(args, SetProgress);
                try { BeginInvoke((MethodInvoker)delegate { OnDone(rc); }); } catch { }
            });
            t.IsBackground = true;
            t.Start();
        }

        private void OnDone(int rc)
        {
            running = false;
            ExitCode = rc;
            if (rc == 0)
            {
                pct = 100;
                bar.Value = 100;
                SetPage(UPage.Done);
                try { primaryBtn.Focus(); } catch { }
            }
            else
            {
                errorText = Uninstaller.LastError;
                if (string.IsNullOrEmpty(errorText)) errorText = "部分文件未能删除（可能仍被占用）。请关闭占用程序后重试。";
                SetPage(UPage.Error);
                try { primaryBtn.Focus(); } catch { }
            }
        }

        private void PaintBody(Graphics g)
        {
            switch (page)
            {
                case UPage.Confirm: PaintConfirm(g); break;
                case UPage.Progress: PaintProgress(g); break;
                case UPage.Done: PaintDone(g); break;
                case UPage.Error: PaintError(g); break;
            }
        }

        private static string StageTitle(int p)
        {
            if (p >= 100) return "正在完成卸载";
            if (p >= 90) return "正在收尾";
            if (p >= 75) return "正在清理用户数据";
            if (p >= 55) return "正在删除安装目录";
            if (p >= 40) return "正在清理卸载信息";
            if (p >= 25) return "正在删除快捷方式";
            if (p >= 5) return "正在关闭正在运行的程序";
            return "正在准备卸载";
        }

        private static string NextTitle(int p)
        {
            if (p < 25) return "删除快捷方式";
            if (p < 40) return "清理卸载注册表信息";
            if (p < 55) return "删除安装目录";
            if (p < 75) return "清理用户数据";
            if (p < 100) return "收尾并完成卸载";
            return "—";
        }

        private void PaintConfirm(Graphics g)
        {
            Ui.DrawStepper(g, 0, false, Steps);
            Ui.DrawTitle(g, "卸载妍宇远程", "卸载会移除程序文件、快捷方式和卸载信息。", Ui.Ink);

            Ui.FillRound(g, new RectangleF(ContentX, 158, ContentW, 72), 16f, Ui.Surface2);
            Ui.StrokeRound(g, ContentX + 0.5f, 158.5f, ContentW - 1f, 71f, 16f, Ui.Line, 1f);
            Ui.FolderIcon(g, ContentX + 16, 178, 20, Ui.Muted);
            Ui.Text(g, "安装目录", Ui.Font(12f, FontStyle.Regular), Ui.Muted, new Rectangle(ContentX + 48, 166, ContentW - 64, 18),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
            Ui.Text(g, args.Dir == null ? "" : args.Dir, Ui.Font(14f, FontStyle.Bold), Ui.Ink,
                new Rectangle(ContentX + 48, 184, ContentW - 64, 22),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.PathEllipsis);
            Ui.Text(g, Constants.AppName + " " + BuildInfo.Version, Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX + 48, 209, ContentW - 64, 15),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);

            // divider above the optional data deletion row
            using (Pen p = new Pen(Ui.Line2, 1f)) g.DrawLine(p, ContentX, 244, ContentX + ContentW, 244);

            Ui.Text(g, "用户数据默认保留。勾选上方选项后，将同时删除本机设置、日志与更新缓存。", Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX, 334, ContentW, 36), TextFormatFlags.Left | TextFormatFlags.Top | TextFormatFlags.WordBreak);

            Ui.Text(g, "此操作会移除程序文件与快捷方式，完成后可以重新安装。", Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX, 526, 252, 38), TextFormatFlags.Left | TextFormatFlags.Top | TextFormatFlags.WordBreak);
        }

        private void PaintProgress(Graphics g)
        {
            Ui.DrawStepper(g, 1, false, Steps);
            Ui.DrawTitle(g, "正在卸载", "正在移除程序文件，请稍候。", Ui.Ink);

            Ui.Text(g, StageTitle(pct), Ui.Font(14f, FontStyle.Bold), Ui.Ink, new Rectangle(ContentX, 158, 420, 22),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
            Ui.Text(g, pct + "%", Ui.Mono(13f, FontStyle.Bold), Ui.Ink2, new Rectangle(ContentX + ContentW - 64, 158, 64, 22),
                TextFormatFlags.Right | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);

            Ui.InfoIcon(g, ContentX, 210f, 14f, Ui.Primary);
            string hint = "安装目录：" + (args.Dir == null ? "" : args.Dir) + " · " + etaText;
            Ui.Text(g, hint, Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX + 22, 206, ContentW - 22, 22),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);

            Ui.DrawCardLine(g, ContentX, 236, ContentW, 38, statusText.Length == 0 ? "正在准备 ..." : statusText, pct + "%", false);
            Ui.DrawCardLine(g, ContentX, 282, ContentW, 38, "接下来：" + NextTitle(pct), "等待中", false);

            string footer = args.DeleteData ? "卸载进行中，请勿关闭窗口。完成后将删除本机设置、日志与更新缓存。" : "卸载进行中，请勿关闭窗口。";
            Ui.Text(g, footer, Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX, 526, ContentW, 22), TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
        }

        private void PaintDone(Graphics g)
        {
            Ui.DrawStepper(g, 2, false, Steps);
            string sub = args.DeleteData ? "已卸载并删除设置。" : "已卸载。已保留你的个人文件。";
            Ui.DrawTitle(g, "卸载完成", sub, Ui.Ink);

            Ui.FillRound(g, new RectangleF(ContentX, 160, ContentW, 72), 16f, Ui.Surface2);
            Ui.StrokeRound(g, ContentX + 0.5f, 160.5f, ContentW - 1f, 71f, 16f, Ui.Line, 1f);
            Ui.FillRound(g, new RectangleF(ContentX + 16, 176, 40, 40), 12f, Ui.SuccessSoft);
            Ui.Check(g, new RectangleF(ContentX + 26, 186, 20, 20), Ui.Success, 2.2f);
            Ui.Text(g, "程序文件、快捷方式与卸载信息已移除", Ui.Font(14f, FontStyle.Bold), Ui.Ink,
                new Rectangle(ContentX + 68, 176, ContentW - 84, 22),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
            Ui.Text(g, args.DeleteData ? "用户数据已按选择一并删除。" : "用户数据已保留，重新安装后可继续使用。", Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX + 68, 200, ContentW - 84, 20),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);

            Ui.Text(g, "感谢使用妍宇远程。", Ui.Font(12f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX, 260, ContentW, 20), TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
        }

        private void PaintError(Graphics g)
        {
            Ui.DrawStepper(g, 1, false, Steps);

            Ui.FillRound(g, new RectangleF(ContentX, 84, 30, 30), 15f, Ui.DangerSoft);
            using (Pen p = new Pen(Ui.Danger, 2f))
            {
                p.StartCap = LineCap.Round;
                p.EndCap = LineCap.Round;
                g.DrawLine(p, ContentX + 15, 91, ContentX + 15, 101);
            }
            using (SolidBrush b = new SolidBrush(Ui.Danger)) g.FillEllipse(b, ContentX + 13.5f, 104.5f, 3f, 3f);

            Ui.Text(g, "卸载未完成", Ui.Font(24f, FontStyle.Bold), Ui.Ink, new Rectangle(ContentX + 40, 82, ContentW - 40, 32),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
            Ui.Text(g, "部分内容未能移除。请关闭占用程序后重试，或稍后手动清理。", Ui.Font(13f, FontStyle.Regular), Ui.Muted,
                new Rectangle(ContentX, 119, ContentW, 21), TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);

            Ui.FillRound(g, new RectangleF(ContentX, 160, ContentW, 160), 16f, Ui.DangerSoft);
            Ui.StrokeRound(g, ContentX + 0.5f, 160.5f, ContentW - 1f, 159f, 16f, Ui.DangerLine, 1f);
            Ui.InfoIcon(g, ContentX + 16, 176f, 16f, Ui.Danger);
            Ui.Text(g, "错误信息", Ui.Font(12f, FontStyle.Bold), Ui.Danger, new Rectangle(ContentX + 40, 174, ContentW - 56, 18),
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
            Font msgFont = Ui.Font(13f, FontStyle.Regular);
            string msg = Ui.FitText(errorText, msgFont, ContentW - 32, 104);
            Ui.Text(g, msg, msgFont, Ui.Ink2, new Rectangle(ContentX + 16, 200, ContentW - 32, 104),
                TextFormatFlags.Left | TextFormatFlags.Top | TextFormatFlags.WordBreak);
        }
    }

    internal static class Program
    {
        [STAThread]
        private static int Main(string[] args)
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            SetupArgs a = SetupArgs.Parse(args);
            if (a.Silent && string.IsNullOrEmpty(a.LogPath))
                a.LogPath = Path.Combine(Path.GetTempPath(), "YanYuRemote-Setup.log");
            Log.Init(a.LogPath);

            if (!string.IsNullOrEmpty(a.DumpDefaultsPath))
            {
                try
                {
                    string dump = "version=" + BuildInfo.Version + Environment.NewLine
                        + "admin=" + Fs.IsAdmin() + Environment.NewLine
                        + "dExists=" + Installer.DriveDExists() + Environment.NewLine
                        + "defaultInstallDir=" + Installer.DefaultInstallDir() + Environment.NewLine
                        + "legacyInstallDir=" + Installer.LegacyInstallDir() + Environment.NewLine
                        + "dataDir=" + Installer.DataDirDescription() + Environment.NewLine
                        + "programFiles=" + Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles) + Environment.NewLine;
                    File.WriteAllText(a.DumpDefaultsPath, dump, new UTF8Encoding(false));
                    return 0;
                }
                catch (Exception ex)
                {
                    Log.Write("dumpdefaults failed: " + ex);
                    return 1;
                }
            }

            if (a.Uninstall) return RunUninstall(a);

            // 1.7.24: install dir ACL is tightened (SYSTEM/Admins write, Users RX) -> a non-elevated double-click
            // fails the write test before UAC. Probe first and self-elevate (runas) instead of showing an error.
            if (!Fs.IsAdmin())
            {
                bool writable = false;
                string idir = null;
                try
                {
                    idir = Installer.ResolveInstallDir(a);
                    Directory.CreateDirectory(idir);
                    string probe = Path.Combine(idir, ".yanyu-write-test-" + Process.GetCurrentProcess().Id);
                    File.WriteAllText(probe, "ok");
                    File.Delete(probe);
                    writable = true;
                }
                catch (Exception ex)
                {
                    Log.Write("write test failed (non-admin): " + ex.Message);
                }
                if (!writable)
                {
                    try
                    {
                        string exePath = Fs.GetExePath();
                        string[] raw = Environment.GetCommandLineArgs();
                        StringBuilder sb = new StringBuilder();
                        for (int i = 1; i < raw.Length; i++)
                        {
                            if (sb.Length > 0) sb.Append(' ');
                            string arg = raw[i];
                            if (arg.IndexOf(' ') >= 0 || arg.IndexOf('"') >= 0) sb.Append('"').Append(arg.Replace("\"", "\\\"")).Append('"');
                            else sb.Append(arg);
                        }
                        ProcessStartInfo psi = new ProcessStartInfo(exePath, sb.ToString());
                        psi.UseShellExecute = true;
                        psi.Verb = "runas";
                        Process p2 = Process.Start(psi);
                        if (p2 != null)
                        {
                            p2.WaitForExit();
                            Log.Write("relaunched elevated, exit=" + p2.ExitCode);
                            return p2.ExitCode;
                        }
                    }
                    catch (Exception ex)
                    {
                        Log.Write("self-elevation failed: " + ex.Message);
                        if (!a.Silent)
                        {
                            MessageBox.Show("写入安装目录需要管理员权限，请在 UAC 提示中点击“是”。\n\n" + ex.Message,
                                Constants.AppName + " 安装", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                        }
                        return 1;
                    }
                }
            }

            try
            {
                string dir = Installer.ResolveInstallDir(a);
                if (a.Silent)
                {
                    string old = Installer.ReadOldInstallDir(dir);
                    bool removeOld = a.RemoveOld && old != null;
                    return Installer.Install(a, dir, old, removeOld, null);
                }
                using (SetupForm f = new SetupForm(a))
                {
                    Application.Run(f);
                    return f.ExitCode;
                }
            }
            catch (Exception ex)
            {
                Log.Write("启动失败: " + ex);
                if (!a.Silent)
                    MessageBox.Show("启动失败：" + ex.Message, Constants.AppName + " 安装", MessageBoxButtons.OK, MessageBoxIcon.Error);
                return 1;
            }
        }

        private static int RunUninstall(SetupArgs a)
        {
            string exe = Fs.GetExePath();
            string dir = a.Dir;
            if (string.IsNullOrEmpty(dir)) dir = Fs.ReadInstallLocation();
            if (string.IsNullOrEmpty(dir))
            {
                string own = Path.GetDirectoryName(exe);
                if (own != null && File.Exists(Path.Combine(own, Constants.ExeName))) dir = own;
                else dir = Installer.DefaultInstallDir();
            }
            try { dir = Path.GetFullPath(dir); } catch { }
            a.Dir = dir;

            // When launched as <installDir>\卸载.exe the file cannot delete itself: copy to %TEMP% and re-run there.
            if (!a.FromTemp && Fs.IsUnder(exe, dir))
            {
                try
                {
                    string temp = Path.Combine(Path.GetTempPath(), "YanYuRemote-Uninstall-" + Process.GetCurrentProcess().Id + ".exe");
                    File.Copy(exe, temp, true);
                    string argLine = "--uninstall --from-temp /DIR=\"" + dir + "\"";
                    if (a.Silent) argLine += " /S";
                    if (a.DeleteData) argLine += " /DELDATA";
                    if (!string.IsNullOrEmpty(a.LogPath)) argLine += " /LOG=\"" + a.LogPath + "\"";
                    ProcessStartInfo psi = new ProcessStartInfo(temp, argLine);
                    psi.UseShellExecute = false;
                    psi.WorkingDirectory = Path.GetTempPath();
                    Log.Write("卸载器复制到临时目录并重新启动：" + temp + " " + argLine);
                    // Do NOT wait here: this process is <installDir>\卸载.exe and stays locked until it exits;
                    // the temp copy can only delete the install directory after this launcher has exited.
                    Process.Start(psi);
                    return 0;
                }
                catch (Exception ex)
                {
                    Log.Write("自复制卸载器失败，改为退出后删除目录：" + ex.Message);
                    Fs.DeleteKnownShortcuts();
                    Fs.RemoveShortcutsPointingTo(Path.Combine(dir, Constants.ExeName));
                    Fs.DeleteUninstallRegistry();
                    try
                    {
                        ProcessStartInfo psi = new ProcessStartInfo("cmd.exe",
                            "/c ping -n 3 127.0.0.1 >nul & rmdir /s /q \"" + dir + "\"");
                        psi.CreateNoWindow = true;
                        psi.UseShellExecute = false;
                        psi.WindowStyle = ProcessWindowStyle.Hidden;
                        Process.Start(psi);
                    }
                    catch { }
                    return 1;
                }
            }

            if (a.Silent) return Uninstaller.UninstallCore(a, null);
            using (UninstallForm f = new UninstallForm(a))
            {
                Application.Run(f);
                return f.ExitCode;
            }
        }

    }
}
