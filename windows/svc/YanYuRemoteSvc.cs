// 1.7.22 依宇远程安全桌面服务 YanYuRemoteSvc.exe (LocalSystem Windows service)
// 1.7.22 fixes (REVIEW_1.7.21_service.md):
//  - P0-2: session 0 cannot OpenInputDesktop the console session -> use WTSQuerySessionInformation(WTSSessionInfoEx)
//    lock state of the active console session OR secure_begin/secure_end reported by the host app (user session, which
//    polls OpenInputDesktop == Winlogon). 300 ms poll.
//  - P0-3: lpDesktop = "WinSta0\\Winlogon" + explicit SeTcbPrivilege/SeAssignPrimaryTokenPrivilege/SeIncreaseQuotaPrivilege.
//  - P0-6: pipe ACL only SYSTEM/Administrators/current console user; single instance + FIRST_PIPE_INSTANCE; client
//    process validated (name/session); strict input JSON validation (whitelist, ranges, text<=4096, depth<=8).
//  - P1: helper stderr on its own pipe (never mixed into the AU stdout); bounded per-client send queue (producer never
//    blocks); helper launch retry with backoff; helper only encodes while a client is connected (stream on/off);
//    state reports the real AU w/h; session change (WTS session id change / 0xFFFFFFFF) handled.
using System;
using System.Collections;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using Microsoft.Win32.SafeHandles;
using System.Security.Principal;
using System.ServiceProcess;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

namespace YanYuRemoteSvc
{
    static class Log
    {
        static readonly object lk = new object();
        static string path;
        public static string PathFile()
        {
            if (path != null) return path;
            try { Directory.CreateDirectory(@"YOUR_DATA_DIR"); path = @"YOUR_DATA_DIR\svc.log"; }
            catch { try { path = Path.Combine(Path.GetDirectoryName(Process.GetCurrentProcess().MainModule.FileName), "svc.log"); } catch { path = "svc.log"; } }
            return path;
        }
        public static void W(string s)
        {
            try { lock (lk) File.AppendAllText(PathFile(), DateTime.Now.ToString("HH:mm:ss.fff") + " [" + Process.GetCurrentProcess().Id + "] " + s + "\r\n", Encoding.UTF8); } catch { }
        }
    }

    sealed class Client
    {
        // 1.7.28: two separate pipe connections per host (client->server "in", server->client "out"). Windows serializes
        // synchronous I/O on ONE pipe handle/file object, so a blocked ReadFile prevented every WriteFile on the same
        // handle (secure_begin never got out of the probe thread; the service state frame never got out). One direction
        // per handle removes that kernel serialization completely.
        public NamedPipeServerStream inStream;
        public NamedPipeServerStream outStream;
        public readonly BlockingCollection<byte[]> q = new BlockingCollection<byte[]>(64);
        public volatile bool dead;
    }

    sealed class Worker
    {
        public static string PipeName = "yanyu_secure_ipc";   // --pipe <name> overrides for isolated tests
        public volatile int OutW = 1280, OutH = 720;

        volatile bool running = true;
        volatile bool secure = false;          // OR(wtsLocked, clientSecure)
        volatile bool clientSecure = false;
        volatile bool wtsLocked = false;
        volatile bool helperRunning = false;
        long inputEvents = 0;
        volatile string helperDesk = "Default";   // 1.7.29: reported by helper stderr "[desk] Winlogon|Default"
        public static volatile bool simHelper = false;          // --sim-helper (test only): launch helper as current user without token, force desk via file
        volatile bool clientConnected = false;
        string desktopName = "?";
        readonly List<Client> clients = new List<Client>();
        readonly object clientsLock = new object();
        readonly object helperLock = new object();
        readonly object helperInLock = new object();
        int curSession = -1;

        Thread pollThread, pipeThread;
        IntPtr helperStdinWrite = IntPtr.Zero;
        IntPtr helperStdoutRead = IntPtr.Zero;
        IntPtr helperProcess = IntPtr.Zero;
        int helperRestarts = 0; long helperStartTick = 0;

        // ---------------- Win32 ----------------
        [DllImport("kernel32.dll")] static extern uint WTSGetActiveConsoleSessionId();
        [DllImport("wtsapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        static extern bool WTSQuerySessionInformationW(IntPtr hServer, int sessionId, int wtsInfoClass, out IntPtr ppBuffer, out int pBytesReturned);
        [DllImport("wtsapi32.dll")] static extern void WTSFreeMemory(IntPtr p);
        [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        static extern bool LookupAccountNameW(string lpSystemName, string lpAccountName, byte[] sid, ref int cbSid, StringBuilder referencedDomainName, ref int cchReferencedDomainName, out int peUse);
        [DllImport("kernel32.dll")] static extern IntPtr GetCurrentProcess();
        [DllImport("advapi32.dll", SetLastError = true)] static extern bool OpenProcessToken(IntPtr ProcessHandle, uint DesiredAccess, out IntPtr TokenHandle);
        [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern bool LookupPrivilegeValueW(string lpSystemName, string lpName, out LUID lpLuid);
        [StructLayout(LayoutKind.Sequential)] struct LUID { public uint LowPart; public int HighPart; }
        [StructLayout(LayoutKind.Sequential)] struct LUID_AND_ATTRIBUTES { public LUID Luid; public uint Attributes; }
        [StructLayout(LayoutKind.Sequential)] struct TOKEN_PRIVILEGES { public uint PrivilegeCount; public LUID_AND_ATTRIBUTES Privilege; }
        [DllImport("advapi32.dll", SetLastError = true)]
        static extern bool AdjustTokenPrivileges(IntPtr TokenHandle, bool DisableAllPrivileges, ref TOKEN_PRIVILEGES NewState, int BufferLength, IntPtr PreviousState, IntPtr ReturnLength);
        [DllImport("advapi32.dll", SetLastError = true)] static extern bool DuplicateTokenEx(IntPtr hExistingToken, uint dwDesiredAccess, IntPtr lpTokenAttributes, int ImpersonationLevel, int TokenType, out IntPtr phNewToken);
        [DllImport("advapi32.dll", SetLastError = true)] static extern bool SetTokenInformation(IntPtr TokenHandle, int TokenInformationClass, ref int TokenInformation, int TokenInformationLength);
        [DllImport("userenv.dll", SetLastError = true)] static extern bool CreateEnvironmentBlock(out IntPtr lpEnvironment, IntPtr hToken, bool bInherit);
        [DllImport("userenv.dll", SetLastError = true)] static extern bool DestroyEnvironmentBlock(IntPtr lpEnvironment);
        [StructLayout(LayoutKind.Sequential)] struct SECURITY_ATTRIBUTES { public int nLength; public IntPtr lpSecurityDescriptor; public int bInheritHandle; }
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool CreatePipe(out IntPtr hReadPipe, out IntPtr hWritePipe, ref SECURITY_ATTRIBUTES lpPipeAttributes, uint nSize);
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool SetHandleInformation(IntPtr hObject, int dwMask, int dwFlags);
        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        struct STARTUPINFO
        {
            public int cb;
            public IntPtr lpReserved; public string lpDesktop; public IntPtr lpTitle;
            public int dwX, dwY, dwXSize, dwYSize, dwXCountChars, dwYCountChars, dwFillAttribute, dwFlags;
            public short wShowWindow, cbReserved2;
            public IntPtr lpReserved2, hStdInput, hStdOutput, hStdError;
        }
        [StructLayout(LayoutKind.Sequential)] struct PROCESS_INFORMATION { public IntPtr hProcess, hThread; public int dwProcessId, dwThreadId; }
        [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        static extern bool CreateProcessW(string lpApplicationName, StringBuilder lpCommandLine, IntPtr lpProcessAttributes, IntPtr lpThreadAttributes, bool bInheritHandles, uint dwCreationFlags, IntPtr lpEnvironment, string lpCurrentDirectory, ref STARTUPINFO lpStartupInfo, out PROCESS_INFORMATION lpProcessInformation);
        [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        static extern bool CreateProcessWithTokenW(IntPtr hToken, uint dwLogonFlags, string lpApplicationName, StringBuilder lpCommandLine, uint dwCreationFlags, IntPtr lpEnvironment, string lpCurrentDirectory, ref STARTUPINFO lpStartupInfo, out PROCESS_INFORMATION lpProcessInformation);
        [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        static extern bool CreateProcessAsUserW(IntPtr hToken, string lpApplicationName, StringBuilder lpCommandLine, IntPtr lpProcessAttributes, IntPtr lpThreadAttributes,
            bool bInheritHandles, uint dwCreationFlags, IntPtr lpEnvironment, string lpCurrentDirectory, ref STARTUPINFO lpStartupInfo, out PROCESS_INFORMATION lpProcessInformation);
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool CloseHandle(IntPtr hObject);
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool TerminateProcess(IntPtr hProcess, uint uExitCode);
        [DllImport("kernel32.dll", SetLastError = true)] static extern uint WaitForSingleObject(IntPtr hHandle, uint dwMilliseconds);
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool GetExitCodeProcess(IntPtr hProcess, out uint lpExitCode);
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool GetNamedPipeClientProcessId(IntPtr pipe, out uint pid);
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool DuplicateHandle(IntPtr hSourceProcessHandle, IntPtr hSourceHandle, IntPtr hTargetProcessHandle, out IntPtr lpTargetHandle, uint dwDesiredAccess, bool bInheritHandle, uint dwOptions);
        [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr OpenProcess(uint access, bool inherit, uint pid);
        [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern bool QueryFullProcessImageNameW(IntPtr hProcess, int flags, StringBuilder exeName, ref int size);
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool WriteFile(IntPtr hFile, byte[] lpBuffer, int nNumberOfBytesToWrite, out int lpNumberOfBytesWritten, IntPtr lpOverlapped);
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool ReadFile(IntPtr hFile, byte[] lpBuffer, int nNumberOfBytesToRead, out int lpNumberOfBytesRead, IntPtr lpOverlapped);

        // ---------------- lifecycle ----------------
        public void Start()
        {
            Log.W("[svc] worker start (pipe=" + PipeName + " session=" + WTSGetActiveConsoleSessionId() + ")");
            EnablePrivileges();
            pollThread = new Thread(PollLoop); pollThread.IsBackground = true; pollThread.Name = "secure-poll"; pollThread.Start();
            pipeThread = new Thread(PipeAcceptLoop); pipeThread.IsBackground = true; pipeThread.Name = "pipe-accept"; pipeThread.Start();
            // 1.7.29: Queqiao/RustDesk-style persistent Session-1 SYSTEM helper started with the service (Default
            // desktop). It polls the input desktop itself (Winlogon -> capture+encode, Default -> idle); no secure_begin
            // from the host is needed to start it.
            Thread ht = new Thread(() => { Sleep(300); if (running) EnsureHelper(); }); ht.IsBackground = true; ht.Name = "helper-start"; ht.Start();
        }
        public void Stop()
        {
            running = false;
            try { StopHelper("worker stop"); } catch { }
            lock (clientsLock) { foreach (Client c in clients) { c.dead = true; try { c.q.CompleteAdding(); } catch { } try { if (c.inStream != null) c.inStream.Dispose(); } catch { } try { if (c.outStream != null) c.outStream.Dispose(); } catch { } } clients.Clear(); }
            Log.W("[svc] worker stop");
        }

        // ---------------- privileges (P0-3) ----------------
        void EnablePrivileges()
        {
            IntPtr hTok = IntPtr.Zero;
            try
            {
                if (!OpenProcessToken(GetCurrentProcess(), 0x20 /* ADJUST_PRIVILEGES */ | 0x08 /* QUERY */, out hTok)) { Log.W("[svc] OpenProcessToken failed err=" + Marshal.GetLastWin32Error()); return; }
                string[] names = new string[] { "SeTcbPrivilege", "SeAssignPrimaryTokenPrivilege", "SeIncreaseQuotaPrivilege", "SeDebugPrivilege" };
                foreach (string nm in names)
                {
                    LUID luid;
                    if (!LookupPrivilegeValueW(null, nm, out luid)) { Log.W("[svc] LookupPrivilegeValue " + nm + " failed err=" + Marshal.GetLastWin32Error()); continue; }
                    TOKEN_PRIVILEGES tp = new TOKEN_PRIVILEGES();
                    tp.PrivilegeCount = 1; tp.Privilege.Luid = luid; tp.Privilege.Attributes = 2 /* ENABLED */;
                    if (!AdjustTokenPrivileges(hTok, false, ref tp, 0, IntPtr.Zero, IntPtr.Zero))
                        Log.W("[svc] AdjustTokenPrivileges " + nm + " failed err=" + Marshal.GetLastWin32Error());
                    else
                    {
                        int err = Marshal.GetLastWin32Error();
                        if (err == 1300 /* not all assigned */) Log.W("[svc] privilege " + nm + " not held (err=1300)");
                        else Log.W("[svc] privilege " + nm + " enabled");
                    }
                }
            }
            catch (Exception ex) { Log.W("[svc] EnablePrivileges exception: " + ex.Message); }
            finally { if (hTok != IntPtr.Zero) CloseHandle(hTok); }
        }

        // ---------------- secure state detection (P0-2) ----------------
        bool WtsSessionLocked(int sid, out string info)
        {
            info = "wts?";
            if (sid < 0) return false;
            IntPtr buf = IntPtr.Zero; int bytes = 0;
            try
            {
                if (!WTSQuerySessionInformationW(IntPtr.Zero, sid, 25 /* WTSSessionInfoEx */, out buf, out bytes) || buf == IntPtr.Zero || bytes < 16)
                { info = "wts query failed err=" + Marshal.GetLastWin32Error(); return false; }
                int level = Marshal.ReadInt32(buf, 0);
                if (level != 1) { info = "wts level=" + level; return false; }
                int state = Marshal.ReadInt32(buf, 8);
                int flags = Marshal.ReadInt32(buf, 12);
                // WTS_SESSIONSTATE_LOCK = 0, WTS_SESSIONSTATE_UNLOCK = 1 (documented quirk)
                bool locked = state == 0 && flags == 0;
                info = "wts state=" + state + " flags=" + flags + " locked=" + locked;
                return locked;
            }
            catch (Exception ex) { info = "wts ex " + ex.Message; return false; }
            finally { if (buf != IntPtr.Zero) { try { WTSFreeMemory(buf); } catch { } } }
        }

        void ApplySecure(string why)
        {
            // 1.7.23: secure = wait-lock (WTS) OR client-reported secure desktop (host app probe: Winlogon name OR
            // OpenInputDesktop ACCESS_DENIED == UAC secure desktop). secure_begin from the client ALWAYS starts the
            // Winlogon helper, regardless of the WTS lock flag.
            bool sec = clientSecure || wtsLocked;
            if (sec == secure) return;
            secure = sec;
            string src = clientSecure && wtsLocked ? "both" : (clientSecure ? "client" : (wtsLocked ? "wts" : "none"));
            Log.W("[svc] secure=" + (sec ? src : "normal") + " desktop=" + desktopName + " wtsLocked=" + wtsLocked
                + " clientSecure=" + clientSecure + " session=" + curSession + " (" + why + ")");
            // 1.7.29: helper is persistent and self-driven by the input desktop; secure_begin/end only updates state.
            if (sec) EnsureHelper();   // no-op if already running
            BroadcastState();
        }
        void PollLoop()
        {
            long lastFailLog = 0; long lastInfoLog = 0;
            while (running)
            {
                try
                {
                    int sid = (int)WTSGetActiveConsoleSessionId();
                    if (sid != curSession)
                    {
                        if (secure) { clientSecure = false; wtsLocked = false; ApplySecure("session change"); }
                        curSession = sid;
                        Log.W("[svc] active console session -> " + sid);
                    }
                    if (sid < 0)
                    {
                        if (wtsLocked) { wtsLocked = false; ApplySecure("no console session"); }
                    }
                    else
                    {
                        string info;
                        bool lk = WtsSessionLocked(sid, out info);
                        if (lk != wtsLocked) { wtsLocked = lk; ApplySecure("wts"); }
                        long now = Environment.TickCount;
                        if (now - lastInfoLog >= 30000) { lastInfoLog = now; }
                    }
                    // client-reported secure_begin/secure_end overrides/ORs with wtsLocked immediately in ClientReader
                }
                catch (Exception ex)
                {
                    long now = Environment.TickCount;
                    if (now - lastFailLog > 30000) { lastFailLog = now; Log.W("[svc] poll error: " + ex.Message); }
                }
                if (!Sleep(50)) break;   // 1.7.40: 300ms -> 50ms，锁屏/解锁的 WTS 状态更快上报（事件驱动前的轮询兜底加速）
            }
        }
        static bool Sleep(int ms) { try { Thread.Sleep(ms); return true; } catch { return false; } }

        // ---------------- state / AU broadcast (bounded queues, P1 backpressure) ----------------
        string StateJson()
        {
            JavaScriptSerializer js = new JavaScriptSerializer();
            Dictionary<string, object> d = new Dictionary<string, object>();
            d["t"] = "state";
            d["secure"] = secure;
            d["w"] = OutW; d["h"] = OutH;
            d["helper"] = helperRunning;
            d["desk"] = helperDesk;
            d["desktop"] = helperDesk;
            d["session"] = curSession;
            return js.Serialize(d);
        }
        void BroadcastState() { BroadcastJson(StateJson()); }
        void BroadcastJson(string json)
        {
            byte[] payload = Encoding.UTF8.GetBytes(json);
            BroadcastFrame(0, payload);
        }
        long auCount = 0;
        void BroadcastAu(byte[] block)
        {
            auCount++;
            if (auCount == 1 && block.Length >= 17) Log.W("[svc] first helper AU broadcast kind=1 len=" + BitConverter.ToUInt32(block, 13) + " key=" + block[8] + " " + BitConverter.ToUInt16(block, 9) + "x" + BitConverter.ToUInt16(block, 11));
            // real AU geometry from the helper frame header: [pts u64][key u8][w u16][h u16][len u32]
            if (block.Length >= 17)
            {
                int aw = BitConverter.ToUInt16(block, 9), ah = BitConverter.ToUInt16(block, 11);
                if (aw > 0 && ah > 0 && (aw != OutW || ah != OutH)) { OutW = aw; OutH = ah; BroadcastState(); }
            }
            BroadcastFrame(1, block);
        }
        void BroadcastFrame(byte kind, byte[] payload)
        {
            byte[] frame = new byte[5 + payload.Length];
            frame[0] = kind;
            BitConverter.GetBytes((uint)payload.Length).CopyTo(frame, 1);
            Buffer.BlockCopy(payload, 0, frame, 5, payload.Length);
            Client c; lock (clientsLock) c = clients.Count > 0 ? clients[0] : null;
            if (c == null || c.dead) return;
            if (!c.q.TryAdd(frame))
            {
                logSlow("client send queue full -> dropping slow client");
                c.dead = true;
                try { c.q.CompleteAdding(); } catch { }
            }
        }
        long lastSlowLog = 0;
        void logSlow(string s) { long now = Environment.TickCount; if (now - lastSlowLog > 5000) { lastSlowLog = now; Log.W("[svc] " + s); } }

        // ---------------- named pipe server (P0-6: single instance, FIRST_PIPE_INSTANCE, ACL + client validation) ----------------
        SecurityIdentifier ConsoleUserSid()
        {
            IntPtr buf = IntPtr.Zero; int bytes = 0;
            try
            {
                int sid = (int)WTSGetActiveConsoleSessionId();
                if (sid < 0) return null;
                if (!WTSQuerySessionInformationW(IntPtr.Zero, sid, 5 /* WTSUserName */, out buf, out bytes) || buf == IntPtr.Zero || bytes <= 2) return null;
                string user = Marshal.PtrToStringUni(buf);
                if (buf != IntPtr.Zero) { WTSFreeMemory(buf); buf = IntPtr.Zero; }
                if (string.IsNullOrEmpty(user)) return null;
                // 1.7.23: LookupAccountNameW needs real domain buffers (null buffers made it fail -> ACL fell back to
                // SYSTEM/Administrators only, so the normal-user host could not open the pipe)
                int cb = 0; int cch = 256; int peUse0 = 0;
                StringBuilder dom = new StringBuilder(256);
                LookupAccountNameW(null, user, null, ref cb, dom, ref cch, out peUse0);
                if (cb <= 0) { Log.W("[svc] LookupAccountName size failed user=" + user + " err=" + Marshal.GetLastWin32Error()); return null; }
                byte[] sidBytes = new byte[cb];
                int cb2 = cb; int cch2 = 256; int peUse1 = 0;
                StringBuilder dom2 = new StringBuilder(256);
                if (!LookupAccountNameW(null, user, sidBytes, ref cb2, dom2, ref cch2, out peUse1))
                { Log.W("[svc] LookupAccountName failed user=" + user + " err=" + Marshal.GetLastWin32Error()); return null; }
                // 1.7.28: the manual LookupAccountNameW byte-buffer SID came out WITHOUT the RID
                // (S-1-5-21-x-y-z instead of -1001), so the pipe ACL never matched the console user and non-elevated
                // hosts got ACCESS_DENIED. Resolve the SID through NTAccount(domain\\user).Translate (reliable, full RID).
                try
                {
                    NTAccount acct = new NTAccount(dom2.ToString(), user);
                    SecurityIdentifier userSid = (SecurityIdentifier)acct.Translate(typeof(SecurityIdentifier));
                    Log.W("[svc] console user SID resolved user=" + user + " domain=" + dom2.ToString() + " sid=" + userSid.Value);
                    return userSid;
                }
                catch (Exception ex)
                {
                    Log.W("[svc] NTAccount translate failed user=" + user + " domain=" + dom2.ToString() + " err=" + ex.Message);
                    return null;
                }
            }
            catch { return null; }
            finally { if (buf != IntPtr.Zero) { try { WTSFreeMemory(buf); } catch { } } }
        }
        NamedPipeServerStream CreatePipeInstance(string name)
        {
            PipeSecurity ps = new PipeSecurity();
            ps.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null), PipeAccessRights.FullControl, AccessControlType.Allow));
            ps.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null), PipeAccessRights.FullControl, AccessControlType.Allow));
            SecurityIdentifier user = ConsoleUserSid();
            if (user != null) { Log.W("[svc] pipe user SID=" + user.Value + " owner=" + (ps.GetOwner(typeof(SecurityIdentifier)) == null ? "none" : ps.GetOwner(typeof(SecurityIdentifier)).Value) + " acct=" + user.AccountDomainSid); ps.AddAccessRule(new PipeAccessRule(user, PipeAccessRights.FullControl, AccessControlType.Allow)); } else Log.W("[svc] pipe user SID = null (ACL SYSTEM/Administrators only)");   // 1.7.28: ReadWrite was rejected by Java RandomAccessFile(rw) for non-elevated hosts (ACCESS_DENIED); FullControl for the console user only
            // 1.7.28: synchronous pipe + separate duplicated handle for the writer thread. Mixing synchronous Read with a
            // concurrent Write on the SAME async NamedPipeServerStream deadlocked the server after 2 client messages
            // (thread dump: client probe thread stuck in FileOutputStream.writeBytes; server reader never read frame #3).
            return new NamedPipeServerStream(name, PipeDirection.InOut, 1, PipeTransmissionMode.Byte, PipeOptions.None, 65536, 65536, ps);
        }
        bool ValidateClient(NamedPipeServerStream srv)
        {
            try
            {
                uint pid;
                IntPtr h = srv.SafePipeHandle.DangerousGetHandle();
                if (!GetNamedPipeClientProcessId(h, out pid) || pid == 0) { Log.W("[svc] client pid query failed err=" + Marshal.GetLastWin32Error()); return false; }
                IntPtr hp = OpenProcess(0x1000 /* QUERY_LIMITED_INFORMATION */, false, pid);
                if (hp == IntPtr.Zero) { Log.W("[svc] OpenProcess client pid=" + pid + " failed err=" + Marshal.GetLastWin32Error()); return false; }
                try
                {
                    StringBuilder sb = new StringBuilder(1024);
                    int sz = 512;
                    string exe = "";
                    if (QueryFullProcessImageNameW(hp, 0, sb, ref sz)) exe = sb.ToString();
                    string name = "";
                    try { name = Path.GetFileName(exe); } catch { }
                    int sess = -1;
                    try { sess = Process.GetProcessById((int)pid).SessionId; } catch { }
                    bool allowedName = string.Equals(name, "java.exe", StringComparison.OrdinalIgnoreCase)
                        || string.Equals(name, "javaw.exe", StringComparison.OrdinalIgnoreCase)
                        || name == "依宇远程.exe" || string.Equals(name, "YanYuRemote.exe", StringComparison.OrdinalIgnoreCase);
                    if (!allowedName || sess != curSession || curSession < 0)
                    {
                        Log.W("[svc] rejected ipc client pid=" + pid + " exe=" + exe + " session=" + sess + " (allowed=host app in session " + curSession + ")");
                        return false;
                    }
                    Log.W("[svc] ipc client accepted pid=" + pid + " exe=" + exe + " session=" + sess);
                    return true;
                }
                finally { CloseHandle(hp); }
            }
            catch (Exception ex) { Log.W("[svc] ValidateClient exception: " + ex.Message); return false; }
        }
        // 1.7.28: dedicated pipe names, one direction each: <PipeName> = host->service, <PipeName>_out = service->host.
        // Both listeners exist before the first accept, so the two client connects map deterministically.
        void PipeAcceptLoop()
        {
            while (running)
            {
                NamedPipeServerStream inS = null, outS = null;
                Client c = null;
                try
                {
                    inS = CreatePipeInstance(PipeName);
                    outS = CreatePipeInstance(PipeName + "_out");
                    inS.WaitForConnection();
                    if (!ValidateClient(inS)) { try { inS.Dispose(); } catch { } try { outS.Dispose(); } catch { } continue; }
                    outS.WaitForConnection();
                    if (!ValidateClient(outS)) { try { inS.Dispose(); } catch { } try { outS.Dispose(); } catch { } continue; }
                    Log.W("[svc] ipc client accepted (in+out)");
                    c = new Client(); c.inStream = inS; c.outStream = outS;
                    lock (clientsLock) { clients.Clear(); clients.Add(c); }
                    clientConnected = true;
                    WriteHelperJson("{\"t\":\"stream\",\"on\":true}");
                    c.q.TryAdd(ServiceFrame(0, Encoding.UTF8.GetBytes(StateJson())));
                    Thread rt = new Thread(() => ClientReader(c)); rt.IsBackground = true; rt.Start();
                    ClientWriter(c);   // blocks on this thread until the reader marks dead / queue completes
                    clientConnected = false;
                    WriteHelperJson("{\"t\":\"stream\",\"on\":false}");
                    lock (clientsLock) clients.Remove(c);
                    try { c.inStream.Dispose(); } catch { }
                    try { c.outStream.Dispose(); } catch { }
                    Log.W("[svc] ipc client disconnected");
                }
                catch (Exception ex)
                {
                    if (running) Log.W("[svc] pipe error: " + ex.Message);
                    try { if (inS != null) inS.Dispose(); } catch { }
                    try { if (outS != null) outS.Dispose(); } catch { }
                    Sleep(300);
                }
            }
        }
        void ClientWriter(Client c)
        {
            try
            {
                foreach (byte[] frame in c.q.GetConsumingEnumerable())
                {
                    if (c.dead) break;
                    if (c.outStream == null) break;
                    c.outStream.Write(frame, 0, frame.Length);
                    c.outStream.Flush();
                }
            }
            catch (Exception ex) { Log.W("[svc] client writer: " + ex.Message); }
            c.dead = true;
            try { c.q.CompleteAdding(); } catch { }
        }
        void ClientReader(Client c)
        {
            try
            {
                Stream st = c.inStream;
                byte[] lb = new byte[4];
                JavaScriptSerializer js = new JavaScriptSerializer();
                js.RecursionLimit = 8; js.MaxJsonLength = 16384;
                while (running && !c.dead)
                {
                    if (!ReadExact(st, lb, 4)) { Log.W("[svc] client EOF/disconnect in reader"); break; }
                    int len = BitConverter.ToInt32(lb, 0);
                    if (len <= 0 || len > 16384) { Log.W("[svc] bad client frame len=" + len); break; }
                    byte[] b = new byte[len];
                    if (!ReadExact(st, b, len)) break;
                    string json = Encoding.UTF8.GetString(b);
                    IDictionary m;
                    try { m = js.DeserializeObject(json) as IDictionary; } catch { continue; }
                    if (m == null || m["t"] == null) continue;
                    string t = Convert.ToString(m["t"]);
                    if (t != "input") Log.W("[svc] client msg t=" + t + " len=" + len);   // 1.7.28: input events are high-rate, not logged
                    if (t == "hello")
                    {
                        // state was already queued when the pair was accepted; nothing more needed
                    }
                    else if (t == "secure_begin") { clientSecure = true; desktopName = "Winlogon"; ApplySecure("client secure_begin"); }
                    else if (t == "secure_end") { clientSecure = false; ApplySecure("client secure_end"); }
                    else if (t == "input")
                    {
                        string ev = SanitizeEv(js, m["ev"]);
                        if (ev != null) { inputEvents++; if (inputEvents == 1 || inputEvents % 100 == 0) Log.W("[svc] input events forwarded=" + inputEvents + " helper=" + helperRunning + " desk=" + helperDesk); WriteHelperJson(ev); }
                    }
                    else if (t == "keyframe") WriteHelperJson("{\"t\":\"keyframe\"}");
                    else if (t == "bye") break;
                }
            }
            catch { }
            c.dead = true;
            try { c.q.CompleteAdding(); } catch { }
        }
        static byte[] ServiceFrame(byte kind, byte[] payload)
        {
            byte[] frame = new byte[5 + payload.Length];
            frame[0] = kind; BitConverter.GetBytes((uint)payload.Length).CopyTo(frame, 1);
            Buffer.BlockCopy(payload, 0, frame, 5, payload.Length);
            return frame;
        }
        /// <summary>Strict validation of controller input events (P0-6): whitelist + ranges + text<=4096.</summary>
        string SanitizeEv(JavaScriptSerializer js, object evObj)
        {
            try
            {
                IDictionary ev = evObj as IDictionary;
                if (ev == null || ev["t"] == null) return null;
                string t = Convert.ToString(ev["t"]);
                Dictionary<string, object> o = new Dictionary<string, object>();
                o["t"] = t;
                if (t == "move")
                {
                    double x = Convert.ToDouble(ev["x"]), y = Convert.ToDouble(ev["y"]);
                    if (double.IsNaN(x) || double.IsNaN(y)) return null;
                    o["x"] = Math.Max(0.0, Math.Min(1.0, x)); o["y"] = Math.Max(0.0, Math.Min(1.0, y));
                }
                else if (t == "down" || t == "up")
                {
                    int b = Convert.ToInt32(ev["b"]); if (b < 1 || b > 3) return null; o["b"] = b;
                }
                else if (t == "wheel")
                {
                    int d = Convert.ToInt32(ev["d"]); o["d"] = Math.Max(-20, Math.Min(20, d));
                }
                else if (t == "key")
                {
                    int vk = Convert.ToInt32(ev["vk"]); if (vk < 1 || vk > 255) return null;
                    bool down = Convert.ToBoolean(ev["down"]);
                    int mods = ev.Contains("mods") && ev["mods"] != null ? Convert.ToInt32(ev["mods"]) & 7 : 0;
                    o["vk"] = vk; o["down"] = down; o["mods"] = mods;
                }
                else if (t == "text")
                {
                    string s = ev["s"] == null ? "" : Convert.ToString(ev["s"]);
                    if (s.Length > 4096) s = s.Substring(0, 4096);
                    o["s"] = s;
                }
                else return null;
                string outJson = js.Serialize(o);
                return outJson.Length > 16384 ? null : outJson;
            }
            catch { return null; }
        }
        static bool ReadExact(Stream s, byte[] buf, int len)
        {
            int off = 0;
            while (off < len)
            {
                int n = s.Read(buf, off, len - off);
                if (n <= 0) return false;
                off += n;
            }
            return true;
        }
        void WriteHelperJson(string json)
        {
            lock (helperInLock)
            {
                if (!helperRunning || helperStdinWrite == IntPtr.Zero) return;
                try
                {
                    byte[] b = Encoding.UTF8.GetBytes(json);
                    byte[] all = new byte[4 + b.Length];
                    BitConverter.GetBytes((uint)b.Length).CopyTo(all, 0);
                    Buffer.BlockCopy(b, 0, all, 4, b.Length);
                    int written;
                    WriteFile(helperStdinWrite, all, all.Length, out written, IntPtr.Zero);
                }
                catch (Exception ex) { Log.W("[svc] helper stdin write error: " + ex.Message); }
            }
        }

        // ---------------- helper launch on Winlogon (P0-3: WinSta0\Winlogon) ----------------
        string HelperExe()
        {
            try { return Path.Combine(Path.GetDirectoryName(Process.GetCurrentProcess().MainModule.FileName), "yy_secure_helper.exe"); }
            catch { return "yy_secure_helper.exe"; }
        }
        void EnsureHelper()
        {
            lock (helperLock)
            {
                if (helperRunning && helperProcess != IntPtr.Zero)
                {
                    uint ec; if (GetExitCodeProcess(helperProcess, out ec) && ec == 259) return;
                    helperRunning = false;
                }
                LaunchHelper();
            }
        }
        void LaunchHelper()
        {
            string exe = HelperExe();
            if (!File.Exists(exe)) { Log.W("[svc] helper missing: " + exe); return; }
            IntPtr hTok = IntPtr.Zero, hDup = IntPtr.Zero, env = IntPtr.Zero;
            IntPtr inR = IntPtr.Zero, inW = IntPtr.Zero, outR = IntPtr.Zero, outW = IntPtr.Zero, errR = IntPtr.Zero, errW = IntPtr.Zero;
            try
            {
                SECURITY_ATTRIBUTES sa = new SECURITY_ATTRIBUTES();
                sa.nLength = Marshal.SizeOf(typeof(SECURITY_ATTRIBUTES));
                sa.bInheritHandle = 1;
                if (!CreatePipe(out inR, out inW, ref sa, 0)) { Log.W("[svc] CreatePipe stdin failed err=" + Marshal.GetLastWin32Error()); return; }
                if (!CreatePipe(out outR, out outW, ref sa, 0)) { Log.W("[svc] CreatePipe stdout failed err=" + Marshal.GetLastWin32Error()); return; }
                if (!CreatePipe(out errR, out errW, ref sa, 0)) { Log.W("[svc] CreatePipe stderr failed err=" + Marshal.GetLastWin32Error()); return; }
                SetHandleInformation(inW, 1, 0);
                SetHandleInformation(outR, 1, 0);
                SetHandleInformation(errR, 1, 0);

                if (simHelper)
                {
                    // isolated e2e test only (--sim-helper): launch the helper in the current user session without any
                    // token manipulation, so stdout/stdin/AU plumbing can be exercised without admin rights.
                    STARTUPINFO sis = new STARTUPINFO();
                    sis.cb = Marshal.SizeOf(typeof(STARTUPINFO));
                    sis.dwFlags = 0x100 | 0x1; sis.wShowWindow = 0;
                    sis.hStdInput = inR; sis.hStdOutput = outW; sis.hStdError = errW;
                    StringBuilder cmds = new StringBuilder("\"" + exe + "\" --test");
                    PROCESS_INFORMATION pis;
                    bool okSim = CreateProcessW(null, cmds, IntPtr.Zero, IntPtr.Zero, true, 0x08000000 | 0x400, IntPtr.Zero, Path.GetDirectoryName(exe), ref sis, out pis);
                    if (!okSim) { Log.W("[svc] sim helper CreateProcessW failed err=" + Marshal.GetLastWin32Error()); return; }
                    FinishSpawn(pis, (int)WTSGetActiveConsoleSessionId(), inW, outR, errR);
                    inW = IntPtr.Zero; outR = IntPtr.Zero; errR = IntPtr.Zero;
                    return;
                }
                if (!OpenProcessToken(GetCurrentProcess(), 0xF01FF, out hTok)) { Log.W("[svc] OpenProcessToken failed err=" + Marshal.GetLastWin32Error()); return; }
                if (!DuplicateTokenEx(hTok, 0x02000000, IntPtr.Zero, 2, 1, out hDup)) { Log.W("[svc] DuplicateTokenEx failed err=" + Marshal.GetLastWin32Error()); return; }
                int sid = (int)WTSGetActiveConsoleSessionId();
                if (sid < 0) { Log.W("[svc] helper launch skipped: no active console session (0xFFFFFFFF)"); return; }
                if (!SetTokenInformation(hDup, 12 /* TokenSessionId */, ref sid, 4)) { Log.W("[svc] SetTokenInformation(TokenSessionId=" + sid + ") failed err=" + Marshal.GetLastWin32Error()); return; }
                if (!CreateEnvironmentBlock(out env, hDup, false))
                    Log.W("[svc] WARN CreateEnvironmentBlock failed err=" + Marshal.GetLastWin32Error() + " (continuing with null env)");

                STARTUPINFO si = new STARTUPINFO();
                si.cb = Marshal.SizeOf(typeof(STARTUPINFO));
                // 1.7.29: persistent helper runs on the Default desktop in the console session and switches (its own
                // thread desktop) to Winlogon when the input desktop becomes Winlogon (Queqiao/RustDesk approach).
                si.lpDesktop = "WinSta0\\Default";
                si.dwFlags = 0x100 | 0x1;
                si.wShowWindow = 0;
                si.hStdInput = inR; si.hStdOutput = outW; si.hStdError = errW;   // 1.7.22: stderr has its OWN pipe
                StringBuilder cmd = new StringBuilder("\"" + exe + "\"");
                if (simHelper) cmd.Append(" --test");
                PROCESS_INFORMATION pi;
                bool ok = CreateProcessAsUserW(hDup, null, cmd, IntPtr.Zero, IntPtr.Zero, true,
                    0x08000000 | 0x400, env, Path.GetDirectoryName(exe), ref si, out pi);
                if (!ok)
                {
                    int err1 = Marshal.GetLastWin32Error();
                    Log.W("[svc] CreateProcessAsUserW failed err=" + err1 + " session=" + sid + " desktop=WinSta0\\Winlogon exe=" + exe
                        + " (hDup=" + (hDup != IntPtr.Zero) + " env=" + (env != IntPtr.Zero) + ")");
                    // 1.7.23: RustDesk-style fallback — CreateProcessWithTokenW (needs SeImpersonatePrivilege only, session
                    // comes from the token). lpDesktop WinSta0\\Winlogon is honored via STARTUPINFO.
                    pi = new PROCESS_INFORMATION();
                    ok = CreateProcessWithTokenW(hDup, 1 /* LOGON_WITH_PROFILE */, null, cmd, 0x08000000 | 0x400, env, Path.GetDirectoryName(exe), ref si, out pi);
                    if (!ok) { Log.W("[svc] CreateProcessWithTokenW fallback failed err=" + Marshal.GetLastWin32Error()); return; }
                    Log.W("[svc] helper started via CreateProcessWithTokenW fallback (CreateProcessAsUser err=" + err1 + ")");
                }
                FinishSpawn(pi, sid, inW, outR, errR);
                // 1.7.29 FIX: FinishSpawn got copies (C# by-value) - the caller must also clear its locals or the finally
                // block below closes outR/inR/errR that the new stdout/stderr reader threads are using ("helper stdout ended" 1ms after start).
                inW = IntPtr.Zero; outR = IntPtr.Zero; errR = IntPtr.Zero;
            }
            catch (Exception ex) { Log.W("[svc] LaunchHelper exception: " + ex); }
            finally
            {
                if (inR != IntPtr.Zero) CloseHandle(inR);
                if (outW != IntPtr.Zero) CloseHandle(outW);
                if (errW != IntPtr.Zero) CloseHandle(errW);
                if (inW != IntPtr.Zero) CloseHandle(inW);
                if (outR != IntPtr.Zero) CloseHandle(outR);
                if (errR != IntPtr.Zero) CloseHandle(errR);
                if (hTok != IntPtr.Zero) CloseHandle(hTok);
                if (hDup != IntPtr.Zero) CloseHandle(hDup);
                if (env != IntPtr.Zero) { try { DestroyEnvironmentBlock(env); } catch { } }
            }
        }
        void FinishSpawn(PROCESS_INFORMATION pi, int sid, IntPtr inW, IntPtr outR, IntPtr errR)
        {
            CloseHandle(pi.hThread);
            helperProcess = pi.hProcess;
            helperStdinWrite = inW;
            helperStdoutRead = outR;
            // 1.7.29 FIX: capture the child stdout/stderr read handles BEFORE zeroing them.
            IntPtr outH = outR, errH = errR;
            inW = IntPtr.Zero; outR = IntPtr.Zero; errR = IntPtr.Zero;
            helperRunning = true;
            helperStartTick = Environment.TickCount;
            Log.W("[svc] helper started pid=" + pi.dwProcessId + " session=" + sid + " desktop=WinSta0\\Default sim=" + simHelper + " stdoutH=" + (outH != IntPtr.Zero));
            Thread ot = new Thread(() => HelperStdoutLoop(outH)); ot.IsBackground = true; ot.Start();
            Thread et = new Thread(() => HelperStderrLoop(errH)); et.IsBackground = true; et.Start();
            int pid = pi.dwProcessId;
            Thread wt = new Thread(() => HelperWatch(pi.hProcess, pid)); wt.IsBackground = true; wt.Start();
            if (clientConnected) WriteHelperJson("{\"t\":\"stream\",\"on\":true}");
        }
        void HelperStderrLoop(IntPtr hErr)
        {
            try
            {
                byte[] buf = new byte[1024];
                StringBuilder line = new StringBuilder();
                while (running)
                {
                    int n; if (!ReadFile(hErr, buf, buf.Length, out n, IntPtr.Zero) || n <= 0) break;
                    string s = Encoding.UTF8.GetString(buf, 0, n);
                    line.Append(s);
                    // 1.7.29: helper reports "[desk] Winlogon|Default" on stderr -> update state + broadcast
                    int nl;
                    while ((nl = line.ToString().IndexOf('\n')) >= 0)
                    {
                        string ln = line.ToString(0, nl).Trim();
                        line.Remove(0, nl + 1);
                        if (ln.StartsWith("[desk] "))
                        {
                            string dk = ln.Substring(7).Trim();
                            if (dk.Length > 0 && dk != helperDesk) { helperDesk = dk; Log.W("[svc] helper desk=" + dk); BroadcastState(); }
                        }
                        else if (ln.StartsWith("[cursor] "))
                        {
                            // 1.7.38: helper 上报安全桌面光标 "[cursor] x=.. y=.. sw=.. sh=.. v=.." → 广播给主机（host 再转发手机 {"t":"cursor"}）
                            int cx, cy, csw, csh, cv;
                            if (TryCursorLine(ln, out cx, out cy, out csw, out csh, out cv))
                            {
                                Dictionary<string, object> d = new Dictionary<string, object>();
                                d["t"] = "cursor";
                                d["x"] = cx; d["y"] = cy; d["sw"] = csw; d["sh"] = csh; d["v"] = cv != 0;
                                d["secure"] = true;
                                BroadcastJson(new JavaScriptSerializer().Serialize(d));
                            }
                        }
                    }
                    if (line.Length > 4096) { Log.W("[helper stderr] " + line.ToString(0, 1024)); line.Length = 0; }
                }
                if (line.Length > 0) Log.W("[helper stderr] " + line.ToString());
            }
            catch { }
            finally { if (hErr != IntPtr.Zero) { try { CloseHandle(hErr); } catch { } } }
        }
        // 1.7.38: 解析 helper 的 "[cursor] x=.. y=.. sw=.. sh=.. v=.." 行
        static bool TryCursorLine(string ln, out int x, out int y, out int sw, out int sh, out int v)
        {
            x = y = sw = sh = v = 0; bool hx = false, hy = false, hsw = false, hsh = false, hv = false;
            string[] parts = ln.Substring(9).Split(new char[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
            foreach (string p in parts)
            {
                int eq = p.IndexOf('=');
                if (eq <= 0) continue;
                int n;
                if (!int.TryParse(p.Substring(eq + 1), out n)) continue;
                string k = p.Substring(0, eq);
                if (k == "x") { x = n; hx = true; }
                else if (k == "y") { y = n; hy = true; }
                else if (k == "sw") { sw = n; hsw = true; }
                else if (k == "sh") { sh = n; hsh = true; }
                else if (k == "v") { v = n; hv = true; }
            }
            return hx && hy && hsw && hsh && hv;
        }
        void HelperStdoutLoop(IntPtr hRead)
        {
            try
            {
                byte[] hdr = new byte[17];
                while (running)
                {
                    int got = 0;
                    while (got < 17)
                    {
                        byte[] tmp = new byte[17 - got];
                        int n; if (!ReadFile(hRead, tmp, tmp.Length, out n, IntPtr.Zero) || n <= 0) return;
                        Buffer.BlockCopy(tmp, 0, hdr, got, n);
                        got += n;
                    }
                    uint len = BitConverter.ToUInt32(hdr, 13);
                    if (len == 0 || len > 1024 * 1024) { Log.W("[svc] helper frame bad len=" + len); return; }
                    byte[] block = new byte[17 + len];
                    Buffer.BlockCopy(hdr, 0, block, 0, 17);
                    got = 0;
                    while (got < (int)len)
                    {
                        byte[] tmp = new byte[(int)len - got];
                        int n; if (!ReadFile(hRead, tmp, tmp.Length, out n, IntPtr.Zero) || n <= 0) return;
                        Buffer.BlockCopy(tmp, 0, block, 17 + got, n);
                        got += n;
                    }
                    BroadcastAu(block);
                }
            }
            catch (Exception ex) { Log.W("[svc] helper stdout loop: " + ex.Message); }
            finally { Log.W("[svc] helper stdout ended"); if (hRead != IntPtr.Zero) { try { CloseHandle(hRead); } catch { } } }
        }
        void HelperWatch(IntPtr hProc, int pid)
        {
            try
            {
                WaitForSingleObject(hProc, 0xFFFFFFFF);
                uint ec; GetExitCodeProcess(hProc, out ec);
                bool quick = (Environment.TickCount - helperStartTick) < 10000;
                if (quick) helperRestarts = Math.Min(5, helperRestarts + 1); else helperRestarts = 0;
                lock (helperLock)
                {
                    if (helperProcess == hProc)
                    {
                        helperRunning = false;
                        if (helperStdinWrite != IntPtr.Zero) { try { CloseHandle(helperStdinWrite); } catch { } helperStdinWrite = IntPtr.Zero; }
                        try { CloseHandle(hProc); } catch { }
                        helperProcess = IntPtr.Zero;
                        Log.W("[svc] helper exited pid=" + pid + " code=" + ec + " quick=" + quick + " (secure=" + secure + ")");
                    }
                }
                BroadcastState();
                if (running)
                {
                    // 1.7.22: exponential backoff (1s, 2s, 4s, 8s) instead of a 1s restart storm
                    int delay = (int)Math.Min(8000, 1000 * (1 << Math.Min(3, helperRestarts)));
                    if (!Sleep(delay)) return;
                    if (secure && running) EnsureHelper();
                }
            }
            catch (Exception ex) { Log.W("[svc] helper watch: " + ex.Message); }
        }
        void StopHelper(string why)
        {
            lock (helperLock)
            {
                if (!helperRunning && helperProcess == IntPtr.Zero)
                {
                    if (helperStdinWrite != IntPtr.Zero) { try { CloseHandle(helperStdinWrite); } catch { } helperStdinWrite = IntPtr.Zero; }
                    if (helperStdoutRead != IntPtr.Zero) { try { CloseHandle(helperStdoutRead); } catch { } helperStdoutRead = IntPtr.Zero; }
                    return;
                }
                helperRunning = false;
                if (helperStdinWrite != IntPtr.Zero) { try { CloseHandle(helperStdinWrite); } catch { } helperStdinWrite = IntPtr.Zero; }
                if (helperProcess != IntPtr.Zero)
                {
                    uint w = WaitForSingleObject(helperProcess, 1000);
                    if (w != 0) { try { TerminateProcess(helperProcess, 0); } catch { } }
                }
                Log.W("[svc] helper stop: " + why);
            }
        }
    }

    public sealed class YanYuService : ServiceBase
    {
        Worker worker;
        public YanYuService()
        {
            this.ServiceName = "YanYuRemoteSvc";
            this.CanStop = true; this.CanShutdown = true; this.AutoLog = false;
        }
        protected override void OnStart(string[] args)
        {
            worker = new Worker();
            worker.Start();
            Log.W("[svc] service started");
        }
        protected override void OnStop()
        {
            try { if (worker != null) worker.Stop(); } catch { }
            Log.W("[svc] service stopped");
        }
    }

    static class Program
    {
        static int Main(string[] args)
        {
            if (args != null && args.Length > 0 && args[0] == "--console")
            {
                for (int i = 1; i + 1 < args.Length; i++) if (args[i] == "--pipe") { Worker.PipeName = args[i + 1]; Log.W("[svc] test pipe name -> " + Worker.PipeName); }
                for (int i = 1; i < args.Length; i++) if (args[i] == "--sim-helper") { Worker.simHelper = true; Log.W("[svc] sim-helper test mode"); }
                Worker w = new Worker();
                w.Start();
                Console.WriteLine("[svc] console mode running; press Enter to stop");
                try { string ln = Console.ReadLine(); if (ln == null || ln.Length == 0) { while (true) System.Threading.Thread.Sleep(60000); } } catch { }
                w.Stop();
                return 0;
            }
            ServiceBase.Run(new YanYuService());
            return 0;
        }
    }
}
