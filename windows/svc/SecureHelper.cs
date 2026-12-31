// 1.7.21 依宇远程 Winlogon 安全桌面助手 yy_secure_helper.exe
// Started by YanYuRemoteSvc.exe with a SYSTEM token, SessionId = active console session and lpDesktop="Winlogon".
// Captures the current (secure) desktop with GDI BitBlt + StretchBlt (<=960x540 @ 30 fps target, 5 Mbps, GOP 1s, 1.7.41), encodes CPU NV12 ->
// H.264 with the Media Foundation software "Microsoft H264 Video Encoder MFT" (Annex-B), writes AU frames to stdout:
//   [ptsMs u64 LE][key u8][w u16 LE][h u16 LE][len u32 LE][au bytes]
// and reads JSON commands from stdin (length-prefixed u32 LE): {"t":"move","x":..,"y":..} / {"t":"down","up","b":..}
// / {"t":"wheel","d":..} / {"t":"key","vk":..,"down":..,"mods":..} / {"t":"text","s":".."} / {"t":"keyframe"}.
// Input is injected with SendInput on the Winlogon desktop (so it reaches the lock screen / UAC prompt).
// Log: YOUR_DATA_DIR\secure_helper.log (fallback: exe dir).
using System;
using System.Collections;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

static class SecureHelper
{
    // ---------------- logging (file only: stdout is the binary frame pipe) ----------------
    static readonly object logLock = new object();
    static string logPath;
    static long lastLogTick = 0;
    static string LogPath()
    {
        if (logPath != null) return logPath;
        try
        {
            string dir = @"YOUR_DATA_DIR";
            Directory.CreateDirectory(dir);
            logPath = Path.Combine(dir, "secure_helper.log");
        }
        catch { try { logPath = Path.Combine(Path.GetDirectoryName(Process.GetCurrentProcess().MainModule.FileName), "secure_helper.log"); } catch { logPath = "secure_helper.log"; } }
        return logPath;
    }
    /// <summary>1.7.29: poll the input desktop (SYSTEM in session 1 can see Winlogon). Report changes on stderr
    /// "[desk] X" for the service; switch our thread desktop to Winlogon while it is active.</summary>
    static void DesktopPollLoop()
    {
        while (running)
        {
            string nd;
            try
            {
                if (testMode)
                {
                    string fv = "";
                    try { if (File.Exists("YOUR_DATA_DIR\\desk_force")) fv = File.ReadAllText("YOUR_DATA_DIR\\desk_force").Trim(); } catch { }
                    nd = "Winlogon".Equals(fv, StringComparison.OrdinalIgnoreCase) ? "Winlogon" : "Default";
                }
                else
                {
                    IntPtr h = OpenInputDesktop(0, false, 0x0001);
                    string nm = null;
                    if (h != IntPtr.Zero)
                    {
                        try { StringBuilder sb = new StringBuilder(256); int need; if (GetUserObjectInformationW(h, 2, sb, 512, out need)) nm = sb.ToString(); } finally { CloseDesktop(h); }
                    }
                    nd = (nm != null && nm.IndexOf("winlogon", StringComparison.OrdinalIgnoreCase) >= 0) ? "Winlogon" : "Default";
                }
            }
            catch (Exception ex) { Log("desk poll ex " + ex.Message); nd = "Default"; }
            if (nd != desk)
            {
                desk = nd;
                try {
                    POINTAPI pt; if (GetCursorPos(out pt)) { deskCursorX = pt.x; deskCursorY = pt.y; }
                    Log("[desk] cursor=(" + deskCursorX + "," + deskCursorY + ") screen=" + GetSystemMetrics(0) + "x" + GetSystemMetrics(1));
                } catch { }
                pendingCursorSync = true;   // 1.7.36: first down/up/wheel/move after a desk switch re-syncs the cursor
                forceKey = true;
                Log("desk=" + nd);
                try { Console.Error.WriteLine("[desk] " + nd); Console.Error.Flush(); } catch { }
            }
            Thread.Sleep(40);   // 1.7.40: 300ms -> 40ms，Winlogon 激活后更快切采集（锁屏/密码界面秒切）
        }
    }

    static void Log(string s)
    {
        try
        {
            lock (logLock)
            {
                long now = Environment.TickCount;
                if (now - lastLogTick < 20) return;   // rate limit (20 ms)
                lastLogTick = now;
                File.AppendAllText(LogPath(), DateTime.Now.ToString("HH:mm:ss.fff") + " [" + Process.GetCurrentProcess().Id + "] " + s + "\r\n", Encoding.UTF8);
            }
        }
        catch { }
    }
    static string Hr(int hr) { return "0x" + ((uint)hr).ToString("X8"); }

    // ---------------- GDI capture ----------------
    [DllImport("user32.dll")] static extern IntPtr GetDC(IntPtr hWnd);
    [DllImport("user32.dll")] static extern int ReleaseDC(IntPtr hWnd, IntPtr hDC);
    [DllImport("user32.dll")] static extern int GetSystemMetrics(int nIndex);
    [DllImport("user32.dll")] static extern bool SetProcessDPIAware();
    [DllImport("gdi32.dll")] static extern IntPtr CreateCompatibleDC(IntPtr hdc);
    [DllImport("gdi32.dll")] static extern IntPtr CreateCompatibleBitmap(IntPtr hdc, int nWidth, int nHeight);
    [DllImport("gdi32.dll")] static extern IntPtr SelectObject(IntPtr hdc, IntPtr hgdiobj);
    [DllImport("gdi32.dll")] static extern bool DeleteObject(IntPtr hObject);
    [DllImport("gdi32.dll")] static extern bool DeleteDC(IntPtr hdc);
    [DllImport("gdi32.dll")] static extern int BitBlt(IntPtr hdcDest, int nXDest, int nYDest, int nWidth, int nHeight, IntPtr hdcSrc, int nXSrc, int nYSrc, int dwRop);
    [DllImport("gdi32.dll")] static extern bool StretchBlt(IntPtr hdcDest, int xDest, int yDest, int wDest, int hDest, IntPtr hdcSrc, int xSrc, int ySrc, int wSrc, int hSrc, int rop);
    [DllImport("gdi32.dll")] static extern int SetStretchBltMode(IntPtr hdc, int iStretchMode);
    [StructLayout(LayoutKind.Sequential)] struct POINTAPI { public int x, y; }
    [StructLayout(LayoutKind.Sequential)] struct CURSORINFO { public int cbSize; public int flags; public IntPtr hCursor; public POINTAPI ptScreenPos; }
    [DllImport("user32.dll")] static extern bool GetCursorInfo(ref CURSORINFO pci);
    [DllImport("user32.dll")] static extern bool DrawIconEx(IntPtr hdc, int xLeft, int yTop, IntPtr hIcon, int cx, int cy, int istepIfAniCur, IntPtr hbrFlickerFreeDraw, int diFlags);
    // 1.7.40: 1ms 定时器分辨率（否则 Thread.Sleep 粒度 ~15.6ms，15fps 的 66ms 节拍会被拖到 ~14.4fps 以下）
    [DllImport("winmm.dll")] static extern uint timeBeginPeriod(uint uMilliseconds);
    [DllImport("winmm.dll")] static extern uint timeEndPeriod(uint uMilliseconds);
    [DllImport("gdi32.dll")] static extern int GetDIBits(IntPtr hdc, IntPtr hbmp, uint uStartScan, uint cScanLines, byte[] lpvBits, ref BITMAPINFO lpbi, uint uUsage);
    [StructLayout(LayoutKind.Sequential)]
    struct BITMAPINFOHEADER
    {
        public uint biSize; public int biWidth, biHeight; public ushort biPlanes, biBitCount; public uint biCompression, biSizeImage;
        public int biXPelsPerMeter, biYPelsPerMeter; public uint biClrUsed, biClrImportant;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct BITMAPINFO { public BITMAPINFOHEADER bmiHeader; [MarshalAs(UnmanagedType.ByValArray, SizeConst = 3)] public uint[] bmiColors; }

    static IntPtr screenDC, srcDC, dstDC, srcBmp, dstBmp;
    static int srcW, srcH, outW, outH;
    static byte[] bgra, nv12;
    static BITMAPINFO bmi;

    static bool InitCapture()
    {
        try
        {
            screenDC = GetDC(IntPtr.Zero);
            srcW = GetSystemMetrics(0); srcH = GetSystemMetrics(1);
            if (srcW < 16 || srcH < 16) { Log("capture: bad screen size " + srcW + "x" + srcH); return false; }
            // 1.7.40: 流畅优先：960x540 保 30fps 档（GDI 抓 + 软编；文字仍清晰）
            double sc = Math.Min(960.0 / srcW, 540.0 / srcH);
            if (sc > 1.0) sc = 1.0;
            outW = Math.Max(16, ((int)(srcW * sc)) & ~1);
            outH = Math.Max(16, ((int)(srcH * sc)) & ~1);
            srcDC = CreateCompatibleDC(screenDC);
            srcBmp = CreateCompatibleBitmap(screenDC, srcW, srcH);
            SelectObject(srcDC, srcBmp);
            dstDC = CreateCompatibleDC(screenDC);
            dstBmp = CreateCompatibleBitmap(screenDC, outW, outH);
            SelectObject(dstDC, dstBmp);
            SetStretchBltMode(dstDC, 4 /* HALFTONE */);
            bgra = new byte[outW * outH * 4];
            nv12 = new byte[outW * outH * 3 / 2];
            bmi = new BITMAPINFO();
            bmi.bmiHeader.biSize = (uint)Marshal.SizeOf(typeof(BITMAPINFOHEADER));
            bmi.bmiHeader.biWidth = outW;
            bmi.bmiHeader.biHeight = -outH;      // top-down
            bmi.bmiHeader.biPlanes = 1;
            bmi.bmiHeader.biBitCount = 32;
            bmi.bmiHeader.biCompression = 0;     // BI_RGB
            return true;
        }
        catch (Exception ex) { Log("capture init failed: " + ex.Message); return false; }
    }

    static bool CaptureBgra()
    {
        try
        {
            if (BitBlt(srcDC, 0, 0, srcW, srcH, screenDC, 0, 0, 0x00CC0020 /* SRCCOPY */) == 0) { Log("BitBlt failed err=" + Marshal.GetLastWin32Error()); return false; }
            // 1.7.38: 安全桌面不再把光标 DrawIconEx 烤进视频帧。光标位置/可见性由 helper 通过 stderr
            // "[cursor] x=.. y=.. sw=.. sh=.. v=.." 上报 → service → host → 手机用 {"t":"cursor"} 画虚拟光标（与正常桌面同一套）。
            if (!StretchBlt(dstDC, 0, 0, outW, outH, srcDC, 0, 0, srcW, srcH, 0x00CC0020)) { Log("StretchBlt failed err=" + Marshal.GetLastWin32Error()); return false; }
            int rows = GetDIBits(dstDC, dstBmp, 0, (uint)outH, bgra, ref bmi, 0);
            if (rows != outH) { Log("GetDIBits rows=" + rows + " expected=" + outH); return false; }
            return true;
        }
        catch (Exception ex) { Log("capture exception: " + ex.Message); return false; }
    }

    // plan A 最小黑帧处理：整帧 BGRA 是否全黑（只看 R/G/B，阈值 8/255；用于切源后丢黑帧，不用于持续过滤）
    static bool IsFrameAllBlack(byte[] bgra, int w, int h)
    {
        try
        {
            int n = w * h * 4;
            if (bgra == null || n <= 0 || bgra.Length < n) return false;
            for (int i = 0; i < n; i += 4)
            {
                if (bgra[i] > 8 || bgra[i + 1] > 8 || bgra[i + 2] > 8) return false;
            }
            return true;
        }
        catch { return false; }
    }

    static void BgraToNv12()
    {
        int w = outW, h = outH;
        int ySize = w * h;
        // Y plane (BT.601 limited range)
        int dp = 0;
        for (int y = 0; y < h; y++)
        {
            for (int x = 0; x < w; x++)
            {
                byte b = bgra[dp], g = bgra[dp + 1], r = bgra[dp + 2]; dp += 4;
                int yy = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                if (yy < 0) yy = 0; else if (yy > 255) yy = 255;
                nv12[y * w + x] = (byte)yy;
            }
        }
        // UV plane (2x2 average)
        int up = ySize;
        for (int y = 0; y < h; y += 2)
        {
            for (int x = 0; x < w; x += 2)
            {
                int r = 0, g = 0, b = 0;
                for (int dy = 0; dy < 2; dy++)
                {
                    int row = (y + dy) * w * 4 + x * 4;
                    for (int dx = 0; dx < 2; dx++)
                    {
                        int q = row + dx * 4;
                        if (q + 2 < bgra.Length) { b += bgra[q]; g += bgra[q + 1]; r += bgra[q + 2]; }
                    }
                }
                r >>= 2; g >>= 2; b >>= 2;
                int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                if (u < 0) u = 0; else if (u > 255) u = 255;
                if (v < 0) v = 0; else if (v > 255) v = 255;
                nv12[up++] = (byte)u;
                nv12[up++] = (byte)v;
            }
        }
    }

    // ---------------- Media Foundation (raw vtable interop, same style as wgc/WgcMftCapture.cs) ----------------
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFStartup(uint version, uint flags);
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFShutdown();
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFCreateMediaType(out IntPtr pType);
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFCreateSample(out IntPtr pSample);
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFCreateMemoryBuffer(uint cbMaxLength, out IntPtr ppBuffer);
    [DllImport("mfplat.dll", ExactSpelling = true)]
    static extern int MFTEnumEx(ref Guid category, uint flags, IntPtr pInputType, IntPtr pOutputType, out IntPtr pppMFTActivate, out uint pcMFTActivate);

    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int QueryInterfaceFn(IntPtr self, ref Guid iid, out IntPtr ppv);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ActivateFn(IntPtr self, ref Guid iid, out IntPtr obj);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetAttrsFn(IntPtr self, out IntPtr attrs);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ProcessMessageFn(IntPtr self, uint msg, IntPtr param);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ProcessInputFn(IntPtr self, uint streamId, IntPtr sample, uint flags);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ProcessOutputFn(IntPtr self, uint flags, uint count, ref MftOutputDataBuffer buffers, out uint status);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetStreamInfoFn(IntPtr self, uint id, IntPtr info);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetAvailTypeFn(IntPtr self, uint streamId, uint index, out IntPtr type);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SetTypeFn(IntPtr self, uint streamId, IntPtr type, uint flags);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetCurrentTypeFn(IntPtr self, uint streamId, out IntPtr type);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetU32Fn(IntPtr self, ref Guid key, out uint v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetU64Fn(IntPtr self, ref Guid key, out ulong v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetGuidFn(IntPtr self, ref Guid key, out Guid v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetAllocStringFn(IntPtr self, ref Guid key, out IntPtr str, out uint len);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetBlobSizeFn(IntPtr self, ref Guid key, out uint size);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetBlobFn(IntPtr self, ref Guid key, IntPtr buf, uint size, out uint outSize);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SetU32Fn(IntPtr self, ref Guid key, uint v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SetU64Fn(IntPtr self, ref Guid key, ulong v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SetGuidFn(IntPtr self, ref Guid key, ref Guid v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CodecSetValueFn(IntPtr self, ref Guid api, ref Variant val);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SampleSetI64Fn(IntPtr self, long v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetTotalLengthFn(IntPtr self, out uint len);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ConvertToContigBufferFn(IntPtr self, out IntPtr buffer);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int AddBufferFn(IntPtr self, IntPtr buffer);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int LockFn(IntPtr self, out IntPtr data, out uint maxLen, out uint curLen);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int UnlockFn(IntPtr self);

    [StructLayout(LayoutKind.Sequential)] struct Variant { public ushort vt; public ushort r1, r2, r3; public IntPtr v1; public IntPtr v2; }
    [StructLayout(LayoutKind.Sequential)] struct MftOutputDataBuffer { public uint dwStreamID; public IntPtr pSample; public uint dwStatus; public IntPtr pEvents; }
    [StructLayout(LayoutKind.Sequential)] struct MftRegTypeInfo { public Guid major; public Guid sub; }

    static T GetFn<T>(IntPtr obj, int slot) where T : class
    {
        IntPtr vtbl = Marshal.ReadIntPtr(obj);
        IntPtr fn = Marshal.ReadIntPtr(vtbl, slot * IntPtr.Size);
        return (T)(object)Marshal.GetDelegateForFunctionPointer(fn, typeof(T));
    }
    static void Release(IntPtr p) { if (p != IntPtr.Zero) { try { Marshal.Release(p); } catch { } } }
    static int GetU32(IntPtr obj, Guid key, out uint v) { Guid k = key; return GetFn<GetU32Fn>(obj, 7)(obj, ref k, out v); }
    static int GetU64(IntPtr obj, Guid key, out ulong v) { Guid k = key; return GetFn<GetU64Fn>(obj, 8)(obj, ref k, out v); }
    static int GetGuidAttr(IntPtr obj, Guid key, out Guid v) { Guid k = key; return GetFn<GetGuidFn>(obj, 10)(obj, ref k, out v); }
    static int SetU32(IntPtr obj, Guid key, uint v) { Guid k = key; return GetFn<SetU32Fn>(obj, 21)(obj, ref k, v); }
    static int SetU64(IntPtr obj, Guid key, ulong v) { Guid k = key; return GetFn<SetU64Fn>(obj, 22)(obj, ref k, v); }
    static int SetGuidAttr(IntPtr obj, Guid key, Guid v) { Guid k = key; Guid vv = v; return GetFn<SetGuidFn>(obj, 24)(obj, ref k, ref vv); }
    static string GetAllocStringAttr(IntPtr obj, Guid key)
    {
        Guid k = key; IntPtr str; uint len;
        int hr = GetFn<GetAllocStringFn>(obj, 13)(obj, ref k, out str, out len);
        if (hr != 0 || str == IntPtr.Zero) return null;
        try { return Marshal.PtrToStringUni(str); } finally { Marshal.FreeCoTaskMem(str); }
    }
    static byte[] GetBlobAttr(IntPtr obj, Guid key)
    {
        Guid k = key; uint size = 0;
        int hr = GetFn<GetBlobSizeFn>(obj, 14)(obj, ref k, out size);
        if (hr != 0 || size == 0 || size > 16 * 1024 * 1024) return null;
        IntPtr buf = Marshal.AllocHGlobal((int)size);
        try
        {
            k = key; uint outLen = 0;
            hr = GetFn<GetBlobFn>(obj, 15)(obj, ref k, buf, size, out outLen);
            if (hr != 0) return null;
            byte[] data = new byte[outLen]; Marshal.Copy(buf, data, 0, (int)outLen); return data;
        }
        finally { Marshal.FreeHGlobal(buf); }
    }
    static ulong Pack2(uint hi, uint lo) { return ((ulong)hi << 32) | lo; }

    const int S_OK = 0;
    const int MF_E_TRANSFORM_NEED_MORE_INPUT = unchecked((int)0xC00D6D72);
    const int MF_E_NOTACCEPTING = unchecked((int)0xC00D36B5);
    static readonly Guid IID_IMFTransform = new Guid("bf94c121-5b05-4e6f-8000-ba598961414d");
    static readonly Guid IID_ICodecAPI = new Guid("901db4c7-31ce-41a2-85dc-8fa0bf41b8da");
    static readonly Guid MFT_CATEGORY_VIDEO_ENCODER = new Guid("f79eac7d-e545-4387-bdee-d647d7bde42a");
    static readonly Guid MFMediaType_Video = new Guid("73646976-0000-0010-8000-00aa00389b71");
    static readonly Guid MFVideoFormat_NV12 = new Guid("3231564e-0000-0010-8000-00aa00389b71");
    static readonly Guid MFVideoFormat_H264 = new Guid("34363248-0000-0010-8000-00aa00389b71");
    static readonly Guid MT_MAJOR_TYPE = new Guid("48eba18e-f8c9-4687-bf11-0a74c9f96a8f");
    static readonly Guid MT_SUBTYPE = new Guid("f7e34c9a-42e8-4714-b74b-cb29d72c35e5");
    static readonly Guid MT_AVG_BITRATE = new Guid("20332624-fb0d-4d9e-bd0d-cbf6786c102e");
    static readonly Guid MT_FRAME_SIZE = new Guid("1652c33d-d6b2-4012-b834-72030849a37d");
    static readonly Guid MT_FRAME_RATE = new Guid("c459a2e8-3d2c-4e44-b132-fee5156c7bb0");
    static readonly Guid MT_PIXEL_ASPECT_RATIO = new Guid("c6376a1e-8d0a-4027-be45-6d9a0ad39bb6");
    static readonly Guid MT_INTERLACE_MODE = new Guid("e2724bb8-e676-4806-b4b2-a8d6efb44ccd");
    static readonly Guid MT_MPEG2_PROFILE = new Guid("ad76a80b-2d5c-4e0b-b375-64e520137036");
    static readonly Guid MT_MPEG_SEQUENCE_HEADER = new Guid("3c036de7-3ad0-4c9e-9216-ee6d6ac21cb3");
    static readonly Guid MT_ALL_SAMPLES_INDEPENDENT = new Guid("c9173739-5e56-461c-b713-46fb995cb95f");
    static readonly Guid MFT_FRIENDLY_NAME = new Guid("314ffbae-5b41-4c95-9c19-4e7d586face3");
    static readonly Guid CODECAPI_AVEncCommonRateControlMode = new Guid("1c0608e9-370c-4710-8a58-cb6181c42423");
    static readonly Guid CODECAPI_AVEncCommonMeanBitRate = new Guid("f7222374-2144-4815-b550-a37f8e12ee52");
    static readonly Guid CODECAPI_AVEncCommonMaxBitRate = new Guid("9651eae4-39b9-4ebf-85ef-d7f444ec7465");
    static readonly Guid CODECAPI_AVEncVideoForceKeyFrame = new Guid("398c1b98-8353-475a-9ef2-8f265d260345");
    static readonly Guid CODECAPI_AVEncMPVDefaultBPictureCount = new Guid("8d390aac-dc5c-4200-b57f-814d04babab2");
    static readonly Guid CODECAPI_AVEncMPVGOPSize = new Guid("95f31b26-95a4-41aa-9303-246a7fc6eef1");
    static readonly Guid CODECAPI_AVLowLatencyMode = new Guid("9c27891a-ed7a-40e1-88e8-b22727a024ee");
    static readonly Guid CODECAPI_AVEncH264CABACEnable = new Guid("ee6cad62-d305-4248-a50e-e1b255f7caf8");
    static readonly Guid CODECAPI_AVEncCommonBufferSize = new Guid("0db96574-b6a4-4c8b-8106-3773de0310cd");

    static IntPtr mft = IntPtr.Zero, codecApi = IntPtr.Zero;
    static bool mftProvidesSamples = false;
    static uint outCbSize = 0;
    static int fps = 30, bitrate = 5000000;   // 1.7.41: 540p30 码率 1.5M -> 5Mbps（用户反馈卡/码率低）；MT_AVG_BITRATE / Mean/MaxBitRate 同步用 bitrate
    static string codecName = "?";            // 1.7.43: 实际选中的 H.264 MFT 名（[config] 日志用）
    // 1.7.41: GOP 2s(60 帧) -> 1s(30 帧)，丢了之后/手机 PLI 等 KEY 最多 ~1s（forceKey 仍可更早触发）
    // 1.7.40: 对标鹊桥 "first picture after desktop handoff" 计时（切到 Winlogon 时刻 → 首帧出图）
    static long deskChangeTick = 0;
    static bool handoffFirstLogged = false;
    static byte[] cachedSeqHeader = null;
    static long frameIdx = 0;
    static Stopwatch sw = Stopwatch.StartNew();
    static volatile bool running = true;
    static volatile bool forceKey = true;
    // plan A 最小黑帧处理：切到 Winlogon（切源）后先丢全黑帧直到首个非黑帧再编码（不带回 1.7.35 的整套黑帧过滤/切源逻辑）
    static bool validFrameSeen = false;
    static long blackSkipped = 0;
    static volatile bool streamOn = false;
    static volatile bool testMode = false;     // --test (--sim-helper): desk override via YOUR_DATA_DIR\desk_force, no SetThreadDesktop
    static volatile string desk = "Default";
    // 1.7.36: cursor sync across desktop switches (Winlogon has its own cursor position vs Default)
    [DllImport("user32.dll", SetLastError = true)] static extern bool GetCursorPos(out POINTAPI lpPoint);
    static volatile int deskCursorX = 0, deskCursorY = 0;
    static volatile bool pendingCursorSync = false;
    // 1.7.38: 输入桌面跟随 + 鼠标注入诊断（FreeRDP PR#14118 同思路）
    [DllImport("kernel32.dll")] static extern uint GetCurrentThreadId();
    [DllImport("user32.dll", SetLastError = true)] static extern IntPtr GetThreadDesktop(uint dwThreadId);
    [DllImport("user32.dll", SetLastError = true)] static extern bool SetCursorPos(int X, int Y);
    static IntPtr cmdInputDesktopHandle = IntPtr.Zero;   // 命令线程 SetThreadDesktop 成功后保留的输入桌面句柄（下次切换时关）
    static volatile string threadDeskName = "?";         // 命令线程当前桌面名（GetThreadDesktop → UOI_NAME）
    static volatile string inputDeskName = "?";          // 最近一次 OpenInputDesktop 的桌面名
    static long lastMoveDiagTick = 0, lastFollowDiagTick = 0;
    static volatile int lastSendMouseSent = -1, lastSendMouseErr = 0;   // 最近一次 SendMouse(SendInput) 的返回值/错误
    static volatile string captureThreadDeskName = "?";  // 采集线程当前桌面名（诊断用）
    // 1.7.38: 安全桌面光标上报（stderr "[cursor] x=.. y=.. sw=.. sh=.. v=.." → service → host → 手机虚拟光标）
    static int lastCurX = int.MinValue, lastCurY = int.MinValue, lastCurSw = -1, lastCurSh = -1, lastCurV = -1;
    static long lastCursorReportTick = 0, lastCursorForceTick = 0;
    // current input desktop: Winlogon = capture+encode, Default = idle
    [DllImport("user32.dll", SetLastError = true)] static extern IntPtr OpenInputDesktop(int dwFlags, bool fInherit, int dwDesiredAccess);
    [DllImport("user32.dll", SetLastError = true)] static extern bool CloseDesktop(IntPtr h);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)] static extern bool GetUserObjectInformationW(IntPtr hObj, int nIndex, StringBuilder pvInfo, int nLength, out int lpnLengthNeeded);
    [DllImport("user32.dll", SetLastError = true)] static extern bool SetThreadDesktop(IntPtr hDesktop);
    static volatile string captureDesk = null;
    static int inputCount = 0;
    /// <summary>1.7.30: switch the CALLING thread's desktop using the handle returned by OpenInputDesktop (the old
    /// OpenDesktop("Winlogon") failed err=183). Must be called by the thread that will do GDI capture / SendInput.</summary>
    static bool EnsureThreadDesktop(string want)
    {
        if (testMode) return true;
        try
        {
            IntPtr h = OpenInputDesktop(0, false, 0x01FF);
            if (h == IntPtr.Zero) { Log("OpenInputDesktop(" + want + ") failed err=" + Marshal.GetLastWin32Error()); return false; }
            if (!SetThreadDesktop(h)) { int e = Marshal.GetLastWin32Error(); Log("SetThreadDesktop(" + want + ") failed err=" + e); CloseDesktop(h); return false; }
            Log("SetThreadDesktop(" + want + ") ok");
            return true;
        }
        catch (Exception ex) { Log("EnsureThreadDesktop(" + want + ") ex " + ex.Message); return false; }
    }
    static void ReleaseCapture()
    {
        try
        {
            if (srcBmp != IntPtr.Zero) DeleteObject(srcBmp);
            if (dstBmp != IntPtr.Zero) DeleteObject(dstBmp);
            if (srcDC != IntPtr.Zero) DeleteDC(srcDC);
            if (dstDC != IntPtr.Zero) DeleteDC(dstDC);
            if (screenDC != IntPtr.Zero) ReleaseDC(IntPtr.Zero, screenDC);
        }
        catch { }
        srcBmp = IntPtr.Zero; dstBmp = IntPtr.Zero; srcDC = IntPtr.Zero; dstDC = IntPtr.Zero; screenDC = IntPtr.Zero;
    }   // 1.7.22: helper only captures/encodes while a host client is connected

    static int CodecSet(Guid api, uint value)
    {
        if (codecApi == IntPtr.Zero) return -1;
        Variant v = new Variant(); v.vt = 19; v.v1 = new IntPtr((long)value);
        Guid a = api;
        return GetFn<CodecSetValueFn>(codecApi, 9)(codecApi, ref a, ref v);
    }

    static IntPtr BuildInputType()
    {
        IntPtr t; Guid sub;
        for (uint i = 0; ; i++)
        {
            int hr = GetFn<GetAvailTypeFn>(mft, 13)(mft, 0, i, out t);
            if (hr != S_OK) break;
            if (GetGuidAttr(t, MT_SUBTYPE, out sub) == S_OK && sub == MFVideoFormat_NV12)
            {
                SetU64(t, MT_FRAME_SIZE, Pack2((uint)outW, (uint)outH));
                SetU64(t, MT_FRAME_RATE, Pack2((uint)fps, 1));
                SetU64(t, MT_PIXEL_ASPECT_RATIO, Pack2(1, 1));
                SetU32(t, MT_INTERLACE_MODE, 2);
                return t;
            }
            Release(t);
        }
        if (MFCreateMediaType(out t) != S_OK) return IntPtr.Zero;
        SetGuidAttr(t, MT_MAJOR_TYPE, MFMediaType_Video);
        SetGuidAttr(t, MT_SUBTYPE, MFVideoFormat_NV12);
        SetU64(t, MT_FRAME_SIZE, Pack2((uint)outW, (uint)outH));
        SetU64(t, MT_FRAME_RATE, Pack2((uint)fps, 1));
        SetU64(t, MT_PIXEL_ASPECT_RATIO, Pack2(1, 1));
        SetU32(t, MT_INTERLACE_MODE, 2);
        SetU32(t, MT_ALL_SAMPLES_INDEPENDENT, 1);
        return t;
    }
    static IntPtr BuildOutputType(int profile)
    {
        IntPtr t = IntPtr.Zero; Guid sub;
        for (uint i = 0; ; i++)
        {
            int hr = GetFn<GetAvailTypeFn>(mft, 14)(mft, 0, i, out t);
            if (hr != S_OK) { t = IntPtr.Zero; break; }
            if (GetGuidAttr(t, MT_SUBTYPE, out sub) == S_OK && sub == MFVideoFormat_H264) break;
            Release(t); t = IntPtr.Zero;
        }
        if (t == IntPtr.Zero)
        {
            if (MFCreateMediaType(out t) != S_OK) return IntPtr.Zero;
            SetGuidAttr(t, MT_MAJOR_TYPE, MFMediaType_Video);
            SetGuidAttr(t, MT_SUBTYPE, MFVideoFormat_H264);
        }
        SetU64(t, MT_FRAME_SIZE, Pack2((uint)outW, (uint)outH));
        SetU64(t, MT_FRAME_RATE, Pack2((uint)fps, 1));
        SetU64(t, MT_PIXEL_ASPECT_RATIO, Pack2(1, 1));
        SetU32(t, MT_INTERLACE_MODE, 2);
        SetU32(t, MT_AVG_BITRATE, (uint)bitrate);
        if (profile >= 0) SetU32(t, MT_MPEG2_PROFILE, (uint)profile);
        return t;
    }

    static bool CreateEncoder()
    {
        int hr = MFStartup(0x00020070, 0);
        Log("MFStartup hr=" + Hr(hr));
        Guid cat = MFT_CATEGORY_VIDEO_ENCODER;
        IntPtr regOut = Marshal.AllocHGlobal(Marshal.SizeOf(typeof(MftRegTypeInfo)));
        MftRegTypeInfo rti = new MftRegTypeInfo(); rti.major = MFMediaType_Video; rti.sub = MFVideoFormat_H264;
        Marshal.StructureToPtr(rti, regOut, false);
        IntPtr actives = IntPtr.Zero; uint count = 0;
        try
        {
            // 0x1 = MFT_ENUM_FLAG_SYNCMFT (software), 0x40 = SORTANDFILTER
            hr = MFTEnumEx(ref cat, 0x1 | 0x40, IntPtr.Zero, regOut, out actives, out count);
        }
        finally { Marshal.FreeHGlobal(regOut); }
        Log("MFTEnumEx(H264 software encoders) hr=" + Hr(hr) + " count=" + count);
        if (hr != S_OK || count == 0 || actives == IntPtr.Zero) return false;
        int pick = 0; string pickName = "";
        for (uint i = 0; i < count; i++)
        {
            IntPtr act = Marshal.ReadIntPtr(actives, (int)i * IntPtr.Size);
            string nm = GetAllocStringAttr(act, MFT_FRIENDLY_NAME);
            if (nm == null) nm = "(no name)";
            Log("MFT[" + i + "] \"" + nm + "\"");
            if (i == 0) { pick = 0; pickName = nm; }
        }
        IntPtr pickAct = Marshal.ReadIntPtr(actives, pick * IntPtr.Size);
        Guid iidT = IID_IMFTransform;
        hr = GetFn<ActivateFn>(pickAct, 33)(pickAct, ref iidT, out mft);
        for (uint i = 0; i < count; i++) Release(Marshal.ReadIntPtr(actives, (int)i * IntPtr.Size));
        Marshal.FreeCoTaskMem(actives);
        if (hr != S_OK || mft == IntPtr.Zero) { Log("ERROR mft_activate hr=" + Hr(hr)); return false; }
        Log("MFT selected \"" + pickName + "\"");
        codecName = pickName;
        IntPtr attrStore;
        if (GetFn<GetAttrsFn>(mft, 8)(mft, out attrStore) == S_OK && attrStore != IntPtr.Zero)
        {
            uint async = 0;
            GetU32(attrStore, new Guid("f81a699a-649a-497d-8c73-29f8fed6ad7a"), out async);   // MF_TRANSFORM_ASYNC
            Log("MFT async=" + async);
        }
        Guid iidC = IID_ICodecAPI;
        hr = GetFn<QueryInterfaceFn>(mft, 0)(mft, ref iidC, out codecApi);
        Log("MFT QI ICodecAPI hr=" + Hr(hr));
        if (hr != S_OK) codecApi = IntPtr.Zero;
        bool inSet = false, outSet = false;
        for (int iter = 0; iter < 6 && !(inSet && outSet); iter++)
        {
            if (!inSet)
            {
                IntPtr it = BuildInputType();
                if (it != IntPtr.Zero)
                {
                    hr = GetFn<SetTypeFn>(mft, 15)(mft, 0, it, 0);
                    Log("MFT SetInputType hr=" + Hr(hr));
                    Release(it);
                    if (hr == S_OK) inSet = true;
                }
            }
            if (!outSet)
            {
                int[] profiles = new int[] { 100, 77, 66, -1 };
                foreach (int prof in profiles)
                {
                    IntPtr ot = BuildOutputType(prof);
                    if (ot == IntPtr.Zero) continue;
                    hr = GetFn<SetTypeFn>(mft, 16)(mft, 0, ot, 0);
                    Release(ot);
                    Log("MFT SetOutputType(profile=" + prof + ") hr=" + Hr(hr));
                    if (hr == S_OK) { outSet = true; break; }
                    if (hr == unchecked((int)0xC00D6D60)) break;
                }
            }
        }
        Log("MFT type negotiation input=" + inSet + " output=" + outSet);
        if (!inSet || !outSet) return false;
        // 1.7.22 (P1): ICodecAPI parameters AFTER type negotiation (some encoders reset them during negotiation)
        // 1.7.43: 先把 RateControlMode 设成 CBR(0) 再设码率（部分 MFT 要求先定模式）；回读不一致会再按同序重设一次
        int hrRc = CodecSet(CODECAPI_AVEncCommonRateControlMode, 0);
        int hrMean = CodecSet(CODECAPI_AVEncCommonMeanBitRate, (uint)bitrate);
        int hrMax = CodecSet(CODECAPI_AVEncCommonMaxBitRate, (uint)bitrate);
        int hrBp = CodecSet(CODECAPI_AVEncMPVDefaultBPictureCount, 0);
        int hrGop = CodecSet(CODECAPI_AVEncMPVGOPSize, (uint)fps);   // 1.7.41: GOP = 1s（原 fps*2=2s）
        int hrLow = CodecSet(CODECAPI_AVLowLatencyMode, 1);
        int hrCabac = CodecSet(CODECAPI_AVEncH264CABACEnable, 1);
        int hrVbv = CodecSet(CODECAPI_AVEncCommonBufferSize, (uint)Math.Max(150000, bitrate * 300 / 1000));
        // 1.7.43: 回读 ICodecAPI 确认设置真的生效（MFT 可能忽略 CodecSet）；不一致则再设一次并复读；DiagLog 不受 20ms 限频
        try
        {
            uint vm, vx, vg, vrc, vbuf;
            int hrm = GetU32(codecApi, CODECAPI_AVEncCommonMeanBitRate, out vm);
            int hrx = GetU32(codecApi, CODECAPI_AVEncCommonMaxBitRate, out vx);
            int hrg = GetU32(codecApi, CODECAPI_AVEncMPVGOPSize, out vg);
            int hrr = GetU32(codecApi, CODECAPI_AVEncCommonRateControlMode, out vrc);
            int hrb = GetU32(codecApi, CODECAPI_AVEncCommonBufferSize, out vbuf);
            string retry = "";
            bool mismatch = vm != (uint)bitrate || vx != (uint)bitrate || vg != (uint)fps || vrc != 0;
            if (mismatch)
            {
                CodecSet(CODECAPI_AVEncCommonRateControlMode, 0);
                CodecSet(CODECAPI_AVEncCommonMeanBitRate, (uint)bitrate);
                CodecSet(CODECAPI_AVEncCommonMaxBitRate, (uint)bitrate);
                CodecSet(CODECAPI_AVEncMPVGOPSize, (uint)fps);
                CodecSet(CODECAPI_AVEncCommonBufferSize, (uint)Math.Max(150000, bitrate * 300 / 1000));
                uint vm2, vx2, vg2, vrc2, vbuf2;
                int hrm2 = GetU32(codecApi, CODECAPI_AVEncCommonMeanBitRate, out vm2);
                int hrx2 = GetU32(codecApi, CODECAPI_AVEncCommonMaxBitRate, out vx2);
                int hrg2 = GetU32(codecApi, CODECAPI_AVEncMPVGOPSize, out vg2);
                int hrr2 = GetU32(codecApi, CODECAPI_AVEncCommonRateControlMode, out vrc2);
                int hrb2 = GetU32(codecApi, CODECAPI_AVEncCommonBufferSize, out vbuf2);
                retry = " | retry readback mean=" + vm2 + "(hr=" + Hr(hrm2) + ") max=" + vx2 + "(hr=" + Hr(hrx2) + ")"
                    + " gop=" + vg2 + "(hr=" + Hr(hrg2) + ") rcMode=" + vrc2 + "(hr=" + Hr(hrr2) + ") vbv=" + vbuf2 + "(hr=" + Hr(hrb2) + ")";
            }
            DiagLog("[config] fps=" + fps + " bitrate=" + bitrate + " gop=" + fps + " res=" + outW + "x" + outH
                + " rateControl=0(CBR) vbv=" + Math.Max(150000, bitrate * 300 / 1000) + " codec=\"" + codecName + "\""
                + " | setHr mean=" + Hr(hrMean) + " max=" + Hr(hrMax) + " rc=" + Hr(hrRc) + " bp=" + Hr(hrBp)
                + " gop=" + Hr(hrGop) + " lowLat=" + Hr(hrLow) + " cabac=" + Hr(hrCabac) + " vbv=" + Hr(hrVbv)
                + " | readback mean=" + vm + "(hr=" + Hr(hrm) + ") max=" + vx + "(hr=" + Hr(hrx) + ")"
                + " gop=" + vg + "(hr=" + Hr(hrg) + ") rcMode=" + vrc + "(hr=" + Hr(hrr) + ") vbv=" + vbuf + "(hr=" + Hr(hrb) + ")"
                + retry);
        }
        catch { }

        IntPtr outType;
        hr = GetFn<GetCurrentTypeFn>(mft, 18)(mft, 0, out outType);
        if (hr == S_OK && outType != IntPtr.Zero)
        {
            byte[] seqh = GetBlobAttr(outType, MT_MPEG_SEQUENCE_HEADER);
            if (seqh != null && seqh.Length > 0) { cachedSeqHeader = seqh; Log("MFT sequence header len=" + seqh.Length); }
            Release(outType);
        }
        IntPtr info = Marshal.AllocHGlobal(64);
        for (int k = 0; k < 64; k++) Marshal.WriteByte(info, k, 0);
        hr = GetFn<GetStreamInfoFn>(mft, 7)(mft, 0, info);
        uint outFlags = (uint)Marshal.ReadInt32(info, 0), cbSize = (uint)Marshal.ReadInt32(info, 4);
        mftProvidesSamples = (outFlags & 0x300) != 0;
        outCbSize = cbSize > 0 ? cbSize : 1024 * 1024;
        Marshal.FreeHGlobal(info);
        Log("MFT output flags=0x" + outFlags.ToString("X") + " cbSize=" + outCbSize + " providesSamples=" + mftProvidesSamples);

        GetFn<ProcessMessageFn>(mft, 23)(mft, 0x10000000, IntPtr.Zero);   // NOTIFY_BEGIN_STREAMING
        GetFn<ProcessMessageFn>(mft, 23)(mft, 0x10000003, IntPtr.Zero);   // NOTIFY_START_OF_STREAM
        return true;
    }

    static byte[] cachedSeqHeader2 = null;
    static bool EncodeOne(byte[] nv, long ptsMs, out List<byte[]> outAus, out List<bool> outKeys)
    {
        outAus = new List<byte[]>(); outKeys = new List<bool>();
        byte[] outAu = null; bool outKey = false;
        try
        {
            if (forceKey)
            {
                CodecSet(CODECAPI_AVEncVideoForceKeyFrame, 1);
                forceKey = false;
                streamSpsSent = false;   // 1.7.46: forceKey 后的下一个 IDR 重新带 SPS/PPS（切桌/PLI/首帧，对齐零源）
            }
            IntPtr sample, buf;
            int hr = MFCreateSample(out sample);
            if (hr != S_OK || sample == IntPtr.Zero) return false;
            hr = MFCreateMemoryBuffer((uint)nv.Length, out buf);
            if (hr != S_OK || buf == IntPtr.Zero) { Release(sample); return false; }
            IntPtr data; uint maxLen = 0, curLen = 0;
            hr = GetFn<LockFn>(buf, 3)(buf, out data, out maxLen, out curLen);
            if (hr != S_OK || data == IntPtr.Zero) { Release(buf); Release(sample); return false; }
            Marshal.Copy(nv, 0, data, nv.Length);
            GetFn<UnlockFn>(buf, 4)(buf);
            GetFn<AddBufferFn>(sample, 42)(sample, buf);
            Release(buf);
            long dur = 10000000L / fps;
            GetFn<SampleSetI64Fn>(sample, 36)(sample, ptsMs * 10000L);
            GetFn<SampleSetI64Fn>(sample, 38)(sample, dur);
            hr = GetFn<ProcessInputFn>(mft, 24)(mft, 0, sample, 0);
            Release(sample);
            if (hr == MF_E_NOTACCEPTING)
            {
                // drain one output and retry once
                Drain(out outAu, out outKey);
                hr = GetFn<ProcessInputFn>(mft, 24)(mft, 0, CreateSampleOnly(nv, ptsMs), 0);
            }
            if (hr != S_OK) { Log("ProcessInput hr=" + Hr(hr)); }
            // 1.7.22 (P1): drain EVERY output in order and emit all of them (SPS/PPS + IDR + P frames are never dropped)
            if (outAu != null) { outAus.Add(outAu); outKeys.Add(outKey); }
            for (int i = 0; i < 16; i++)
            {
                byte[] a; bool k;
                if (!Drain(out a, out k)) break;
                outAus.Add(a); outKeys.Add(k);
            }
            return outAus.Count > 0;
        }
        catch (Exception ex) { Log("EncodeOne exception: " + ex.Message); return false; }
    }
    static IntPtr CreateSampleOnly(byte[] nv, long ptsMs)
    {
        IntPtr sample, buf;
        if (MFCreateSample(out sample) != S_OK) return IntPtr.Zero;
        if (MFCreateMemoryBuffer((uint)nv.Length, out buf) != S_OK) { Release(sample); return IntPtr.Zero; }
        IntPtr data; uint maxLen = 0, curLen = 0;
        if (GetFn<LockFn>(buf, 3)(buf, out data, out maxLen, out curLen) == S_OK && data != IntPtr.Zero)
        {
            Marshal.Copy(nv, 0, data, nv.Length);
            GetFn<UnlockFn>(buf, 4)(buf);
        }
        GetFn<AddBufferFn>(sample, 42)(sample, buf);
        Release(buf);
        GetFn<SampleSetI64Fn>(sample, 36)(sample, ptsMs * 10000L);
        GetFn<SampleSetI64Fn>(sample, 38)(sample, 10000000L / fps);
        return sample;
    }

    static bool Drain(out byte[] au, out bool key)
    {
        au = null; key = false;
        IntPtr sample = IntPtr.Zero;
        if (!mftProvidesSamples)
        {
            if (MFCreateSample(out sample) != S_OK || sample == IntPtr.Zero) return false;
            IntPtr buf;
            if (MFCreateMemoryBuffer(Math.Max(outCbSize, 1024 * 1024), out buf) != S_OK || buf == IntPtr.Zero) { Release(sample); return false; }
            GetFn<AddBufferFn>(sample, 42)(sample, buf);
            Release(buf);
        }
        MftOutputDataBuffer odb = new MftOutputDataBuffer();
        odb.dwStreamID = 0; odb.pSample = sample; odb.dwStatus = 0; odb.pEvents = IntPtr.Zero;
        uint status = 0;
        int hr = GetFn<ProcessOutputFn>(mft, 25)(mft, 0, 1, ref odb, out status);
        if (odb.pEvents != IntPtr.Zero) Release(odb.pEvents);
        if (hr == S_OK)
        {
            IntPtr smp = odb.pSample;
            if (smp != IntPtr.Zero)
            {
                ConsumeOutput(smp, out au, out key);
                Release(smp);
            }
            return au != null;
        }
        if (odb.pSample != IntPtr.Zero) Release(odb.pSample);
        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return false;
        if (hr == MF_E_NOTACCEPTING) return false;
        if (hr != S_OK) { Log("ProcessOutput hr=" + Hr(hr) + " status=0x" + status.ToString("X")); }
        return false;
    }

    static void ScanNals(byte[] d, int len, out bool hasSps, out bool hasPps, out bool hasIdr, List<byte[]> collect)
    {
        hasSps = hasPps = hasIdr = false;
        int pos = 0;
        while (pos + 3 < len)
        {
            int sc = -1;
            for (int i = pos; i + 2 < len; i++) { if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) { sc = i; break; } }
            if (sc < 0) break;
            int nalStart = sc + 3;
            if (nalStart >= len) break;
            int next = len;
            for (int i = nalStart; i + 2 < len; i++) { if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) { next = i; break; } }
            int sliceStart = sc;
            if (sliceStart > 0 && d[sliceStart - 1] == 0) sliceStart--;
            int type = d[nalStart] & 0x1F;
            if (type == 7) { hasSps = true; if (collect != null) { byte[] s = new byte[next - sliceStart]; Array.Copy(d, sliceStart, s, 0, s.Length); collect.Add(s); } }
            else if (type == 8) { hasPps = true; if (collect != null) { byte[] s = new byte[next - sliceStart]; Array.Copy(d, sliceStart, s, 0, s.Length); collect.Add(s); } }
            else if (type == 5) hasIdr = true;
            if (next >= len) break;
            pos = next;
        }
    }

    // 1.7.46: 剥离 AU 里的 SPS(7)/PPS(8) NAL，其余原样拼接（保留起始码）；只剩头则返回 null
    static byte[] StripSpsPps(byte[] d)
    {
        int len = d.Length;
        List<byte[]> keep = new List<byte[]>();
        int pos = 0;
        while (pos + 3 < len)
        {
            int sc = -1;
            for (int i = pos; i + 2 < len; i++) { if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) { sc = i; break; } }
            if (sc < 0) break;
            int nalStart = sc + 3;
            if (nalStart >= len) break;
            int next = len;
            for (int i = nalStart; i + 2 < len; i++) { if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) { next = i; break; } }
            int sliceStart = sc;
            if (sliceStart > 0 && d[sliceStart - 1] == 0) sliceStart--;
            int type = d[nalStart] & 0x1F;
            if (type != 7 && type != 8)
            {
                byte[] n = new byte[next - sliceStart];
                Array.Copy(d, sliceStart, n, 0, n.Length);
                keep.Add(n);
            }
            if (next >= len) break;
            pos = next;
        }
        int total = 0; for (int i = 0; i < keep.Count; i++) total += keep[i].Length;
        if (total == 0) return null;
        byte[] r = new byte[total]; int off = 0;
        for (int i = 0; i < keep.Count; i++) { Array.Copy(keep[i], 0, r, off, keep[i].Length); off += keep[i].Length; }
        return r;
    }

    // 1.7.46: SPS/PPS 每流只发一次（对齐零源 --sps-once）：安卓 MediaCodec 若在每个 IDR 都遇到 SPS/PPS 会重配，
    // 现象是 WebRTC 通道只出首帧、后续不刷新；这里首个 KEY 带 SPS/PPS（流开始/切桌/forceKey 后），其余 IDR 剥掉。
    static bool streamSpsSent = false;
    static void ConsumeOutput(IntPtr sample, out byte[] outAu, out bool outKey)
    {
        outAu = null; outKey = false;
        uint len = 0;
        if (GetFn<GetTotalLengthFn>(sample, 45)(sample, out len) != S_OK || len == 0) return;
        IntPtr cbuf;
        if (GetFn<ConvertToContigBufferFn>(sample, 41)(sample, out cbuf) != S_OK || cbuf == IntPtr.Zero) return;
        IntPtr data; uint maxLen = 0, curLen = 0;
        if (GetFn<LockFn>(cbuf, 3)(cbuf, out data, out maxLen, out curLen) != S_OK || data == IntPtr.Zero) { Release(cbuf); return; }
        byte[] au = new byte[len];
        Marshal.Copy(data, au, 0, (int)len);
        GetFn<UnlockFn>(cbuf, 4)(cbuf);
        Release(cbuf);
        bool hasSps, hasPps, hasIdr;
        List<byte[]> spsPps = new List<byte[]>();
        ScanNals(au, au.Length, out hasSps, out hasPps, out hasIdr, spsPps);
        bool key = hasIdr;
        if (hasSps && hasPps && spsPps.Count > 0)
        {
            int total = 0; for (int i = 0; i < spsPps.Count; i++) total += spsPps[i].Length;
            byte[] hdr = new byte[total]; int off = 0;
            for (int i = 0; i < spsPps.Count; i++) { Array.Copy(spsPps[i], 0, hdr, off, spsPps[i].Length); off += spsPps[i].Length; }
            cachedSeqHeader = hdr;
        }
        if (!key) { outAu = au; outKey = false; return; }
        if (!streamSpsSent)
        {
            if (!(hasSps && hasPps) && cachedSeqHeader != null && cachedSeqHeader.Length > 0)
            {
                byte[] merged = new byte[cachedSeqHeader.Length + au.Length];
                Array.Copy(cachedSeqHeader, 0, merged, 0, cachedSeqHeader.Length);
                Array.Copy(au, 0, merged, cachedSeqHeader.Length, au.Length);
                au = merged;
            }
            streamSpsSent = true;
            outAu = au; outKey = true; return;
        }
        // 已发过 SPS/PPS：后续 IDR 剥离 SPS/PPS（只留 IDR/SEI 等）
        byte[] stripped = StripSpsPps(au);
        if (stripped == null || stripped.Length == 0) { outAu = null; outKey = false; return; }
        outAu = stripped; outKey = true;
    }

    // ---------------- SendInput (Winlogon desktop injection) ----------------
    [StructLayout(LayoutKind.Sequential)] struct MOUSEINPUT { public int dx, dy, mouseData, dwFlags, time; public IntPtr dwExtraInfo; }
    [StructLayout(LayoutKind.Sequential)] struct KEYBDINPUT { public ushort wVk, wScan; public uint dwFlags, time; public IntPtr dwExtraInfo; }
    [StructLayout(LayoutKind.Explicit)] struct INPUTUNION { [FieldOffset(0)] public MOUSEINPUT mi; [FieldOffset(0)] public KEYBDINPUT ki; }
    [StructLayout(LayoutKind.Sequential)] struct INPUT { public uint type; public INPUTUNION u; }
    [DllImport("user32.dll", SetLastError = true)] static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);
    [DllImport("user32.dll")] static extern uint MapVirtualKeyW(uint uCode, uint uMapType);

    const uint INPUT_MOUSE = 0, INPUT_KEYBOARD = 1;
    const int MOUSEEVENTF_MOVE = 0x0001, MOUSEEVENTF_LEFTDOWN = 0x0002, MOUSEEVENTF_LEFTUP = 0x0004, MOUSEEVENTF_RIGHTDOWN = 0x0008,
        MOUSEEVENTF_RIGHTUP = 0x0010, MOUSEEVENTF_MIDDLEDOWN = 0x0020, MOUSEEVENTF_MIDDLEUP = 0x0040, MOUSEEVENTF_ABSOLUTE = 0x8000,
        MOUSEEVENTF_WHEEL = 0x0800;
    const uint KEYEVENTF_KEYUP = 0x0002, KEYEVENTF_SCANCODE = 0x0008, KEYEVENTF_EXTENDEDKEY = 0x0001, KEYEVENTF_UNICODE = 0x0004;

    static void SendMouse(int flags, int dx, int dy, int data)
    {
        INPUT[] a = new INPUT[1];
        a[0].type = INPUT_MOUSE;
        a[0].u.mi.dx = dx; a[0].u.mi.dy = dy; a[0].u.mi.mouseData = data; a[0].u.mi.dwFlags = flags;
        uint sent = SendInput(1, a, Marshal.SizeOf(typeof(INPUT)));
        lastSendMouseSent = (int)sent; lastSendMouseErr = Marshal.GetLastWin32Error();
    }
    // 1.7.38: 诊断日志（由调用方限频；直接写文件，不走 Log() 的 20ms 全局限频，避免诊断行被其它线程的日志吞掉）
    static void DiagLog(string s)
    {
        try
        {
            lock (logLock)
            {
                File.AppendAllText(LogPath(), DateTime.Now.ToString("HH:mm:ss.fff") + " [" + Process.GetCurrentProcess().Id + "] " + s + "\r\n", Encoding.UTF8);
            }
        }
        catch { }
    }

    static string DesktopObjectName(IntPtr h)
    {
        try
        {
            if (h == IntPtr.Zero) return "null";
            StringBuilder sb = new StringBuilder(256); int need;
            if (GetUserObjectInformationW(h, 2 /* UOI_NAME */, sb, 512, out need)) return sb.ToString();
            return "?err=" + Marshal.GetLastWin32Error();
        }
        catch { return "?"; }
    }

    // 1.7.38: 每次输入注入前调用：OpenInputDesktop → 取名字 → 与线程当前桌面名（GetThreadDesktop→UOI_NAME）比较 →
    // 不同就 SetThreadDesktop（FreeRDP PR#14118 / MS Q&A 的已验证做法）。不再只在 desk 变量变化时才切。
    // 成功切换的句柄保存到 cmdInputDesktopHandle（线程当前桌面句柄不由我们关），下次切换时再关旧的。
    static void EnsureInputDesktopForThread()
    {
        if (testMode) return;
        IntPtr ih = IntPtr.Zero;
        try
        {
            ih = OpenInputDesktop(0, false, 0x10000000 /* GENERIC_ALL，与 FreeRDP 相同 */);
            if (ih == IntPtr.Zero)
            {
                long nowT = Environment.TickCount;
                if (nowT - lastFollowDiagTick >= 1000) { lastFollowDiagTick = nowT; DiagLog("[diag] follow: OpenInputDesktop failed err=" + Marshal.GetLastWin32Error() + " thread=" + GetCurrentThreadId()); }
                return;
            }
            string want = DesktopObjectName(ih);
            string cur = DesktopObjectName(GetThreadDesktop(GetCurrentThreadId()));
            inputDeskName = want; threadDeskName = cur;
            if (!string.Equals(want, cur, StringComparison.OrdinalIgnoreCase))
            {
                bool ok = SetThreadDesktop(ih);
                int err = Marshal.GetLastWin32Error();
                string nowName = DesktopObjectName(GetThreadDesktop(GetCurrentThreadId()));
                threadDeskName = nowName;
                if (ok)
                {
                    DiagLog("[diag] follow switch thread=" + GetCurrentThreadId() + " from=" + cur + " to=" + want + " set=1 err=" + err + " now=" + nowName + " desk=" + desk);
                    if (cmdInputDesktopHandle != IntPtr.Zero && cmdInputDesktopHandle != ih) { try { CloseDesktop(cmdInputDesktopHandle); } catch { } }
                    cmdInputDesktopHandle = ih;
                    ih = IntPtr.Zero;   // 保留给线程用，不在 finally 关
                }
                else
                {
                    // 失败限频 1s（每条命令都失败时不刷日志）
                    long nowT = Environment.TickCount;
                    if (nowT - lastFollowDiagTick >= 1000) { lastFollowDiagTick = nowT; DiagLog("[diag] follow switch thread=" + GetCurrentThreadId() + " from=" + cur + " to=" + want + " set=0 err=" + err + " now=" + nowName + " desk=" + desk); }
                }
            }
        }
        catch (Exception ex) { DiagLog("[diag] follow ex " + ex.Message); }
        finally { if (ih != IntPtr.Zero) { try { CloseDesktop(ih); } catch { } } }
    }

    static bool IsExtended(uint vk)
    {
        // 1.7.22: aligned with InputInjector.isExtendedKey (Java)
        return (vk >= 0x21 && vk <= 0x28) || vk == 0x2D || vk == 0x2E || vk == 0x5B || vk == 0x5C || vk == 0x5D
            || vk == 0x90 || vk == 0xA3 || vk == 0xA5 || vk == 0x2C || vk == 0x6F;
    }
    static void SendKeyVk(int vk, bool down)
    {
        uint scan = MapVirtualKeyW((uint)vk, 0) & 0xFF;
        INPUT[] a = new INPUT[1];
        a[0].type = INPUT_KEYBOARD;
        uint flags = 0;
        if (scan != 0)
        {
            a[0].u.ki.wVk = 0; a[0].u.ki.wScan = (ushort)scan;
            flags = KEYEVENTF_SCANCODE | (IsExtended((uint)vk) ? KEYEVENTF_EXTENDEDKEY : 0);
        }
        else { a[0].u.ki.wVk = (ushort)vk; a[0].u.ki.wScan = 0; }
        if (!down) flags |= KEYEVENTF_KEYUP;
        a[0].u.ki.dwFlags = flags;
        SendInput(1, a, Marshal.SizeOf(typeof(INPUT)));
    }
    static void SendUnicode(char ch)
    {
        for (int pass = 0; pass < 2; pass++)
        {
            INPUT[] a = new INPUT[1];
            a[0].type = INPUT_KEYBOARD;
            a[0].u.ki.wVk = 0; a[0].u.ki.wScan = ch;
            a[0].u.ki.dwFlags = KEYEVENTF_UNICODE | (pass == 1 ? KEYEVENTF_KEYUP : 0);
            SendInput(1, a, Marshal.SizeOf(typeof(INPUT)));
        }
    }

    static double Num(IDictionary d, string k, double def)
    {
        if (d == null || !d.Contains(k) || d[k] == null) return def;
        try { return Convert.ToDouble(d[k], CultureInfo.InvariantCulture); } catch { return def; }
    }
    static int INum(IDictionary d, string k, int def)
    {
        if (d == null || !d.Contains(k) || d[k] == null) return def;
        try { return Convert.ToInt32(d[k], CultureInfo.InvariantCulture); } catch { return def; }
    }
    static bool BVal(IDictionary d, string k, bool def)
    {
        if (d == null || !d.Contains(k) || d[k] == null) return def;
        try { return Convert.ToBoolean(d[k]); } catch { return def; }
    }

    // 1.7.36: after a desk switch the first click/wheel without a preceding move would land on the old/default
    // cursor position; pin the cursor to the position read (GetCursorPos) on the new desktop first — absolute SendInput
    // (0..65535), same as the normal-desktop InputInjector path.
    static void SyncCursorIfPending()
    {
        if (!pendingCursorSync) return;
        pendingCursorSync = false;
        try
        {
            int sw = Math.Max(1, GetSystemMetrics(0)), sh = Math.Max(1, GetSystemMetrics(1));
            int ax = (int)Math.Round(Math.Max(0.0, Math.Min(1.0, (double)deskCursorX / sw)) * 65535.0);
            int ay = (int)Math.Round(Math.Max(0.0, Math.Min(1.0, (double)deskCursorY / sh)) * 65535.0);
            SendMouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE, ax, ay, 0);
            Log("cursor sync on desk switch -> (" + deskCursorX + "," + deskCursorY + ") abs=(" + ax + "," + ay + ") screen=" + sw + "x" + sh + " desk=" + desk);
        }
        catch { }
    }

    static void HandleCommand(IDictionary m)
    {
        if (m == null || !m.Contains("t") || m["t"] == null) return;
        string t = Convert.ToString(m["t"]);
        if (t == "move" || t == "down" || t == "up" || t == "wheel" || t == "key" || t == "text")
        {
            // 1.7.38: 每次输入注入前跟随当前输入桌面（OpenInputDesktop→名字比较→不同就 SetThreadDesktop）
            EnsureInputDesktopForThread();
            inputCount++;
            if (inputCount == 1 || inputCount % 100 == 0) Log("input cmds=" + inputCount + " last=" + t + " desk=" + desk + " threadDesk=" + threadDeskName + " inputDesk=" + inputDeskName);
        }
        if (t == "move")
        {
            double nx = Math.Max(0.0, Math.Min(1.0, Num(m, "x", 0)));
            double ny = Math.Max(0.0, Math.Min(1.0, Num(m, "y", 0)));
            int sw = Math.Max(1, GetSystemMetrics(0)), sh = Math.Max(1, GetSystemMetrics(1));
            int tx = (int)Math.Round(nx * sw), ty = (int)Math.Round(ny * sh);
            int ax = (int)Math.Round(nx * 65535.0), ay = (int)Math.Round(ny * 65535.0);
            // 1.7.38: 与正常桌面 InputInjector 相同的绝对定位 SendInput（MOUSEEVENTF_MOVE|MOUSEEVENTF_ABSOLUTE，0..65535）。
            // 注入线程（专用 worker）每次注入前已按 OpenInputDesktop 实测跟随输入桌面。
            POINTAPI p0;
            bool got0 = GetCursorPos(out p0);
            SendMouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE, ax, ay, 0);
            int sent = lastSendMouseSent, err = lastSendMouseErr;
            POINTAPI p1;
            bool got1 = GetCursorPos(out p1);
            long nowT = Environment.TickCount;
            if (nowT - lastMoveDiagTick >= 1000)   // 诊断限频 1s：p0/p1 前后对比，用于区分“被控端自己动”与“注入生效”
            {
                lastMoveDiagTick = nowT;
                DiagLog("[diag] move abs=(" + ax + "," + ay + ") target=(" + tx + "," + ty + ") sent=" + sent + " err=" + err
                    + (got0 ? (" p0=(" + p0.x + "," + p0.y + ")") : " p0=GetCursorPos-fail")
                    + (got1 ? (" p1=(" + p1.x + "," + p1.y + ")") : " p1=GetCursorPos-fail")
                    + " threadDesk=" + threadDeskName + " inputDesk=" + inputDeskName + " desk=" + desk);
            }
            pendingCursorSync = false;
        }
        else if (t == "down" || t == "up")
        {
            SyncCursorIfPending();
            int b = INum(m, "b", 1);
            bool down = t == "down";
            int flag;
            if (b == 3) flag = down ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP;
            else if (b == 2) flag = down ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_MIDDLEUP;
            else flag = down ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP;
            SendMouse(flag, 0, 0, 0);
        }
        else if (t == "wheel")
        {
            SyncCursorIfPending();
            int dd = INum(m, "d", 0);
            if (dd > 20) dd = 20; else if (dd < -20) dd = -20;   // 1.7.22: clamp
            SendMouse(MOUSEEVENTF_WHEEL, 0, 0, dd * 120);
        }
        else if (t == "key")
        {
            int vk = INum(m, "vk", 0);
            if (vk <= 0 || vk > 255) return;
            bool down = BVal(m, "down", false);
            int mods = INum(m, "mods", 0) & 7;
            int[] mk = new int[] { 0x10, 0x11, 0x12 };   // shift, ctrl, alt
            for (int i = 0; i < 3; i++) if ((mods & (1 << i)) != 0) SendKeyVk(mk[i], down);
            SendKeyVk(vk, down);
        }
        else if (t == "text")
        {
            string s = m.Contains("s") && m["s"] != null ? Convert.ToString(m["s"]) : "";
            if (s.Length > 4096) s = s.Substring(0, 4096);   // 1.7.22: length cap
            foreach (char c in s) SendUnicode(c);
        }
        else if (t == "keyframe")
        {
            forceKey = true;
        }
        else if (t == "stream")
        {
            streamOn = BVal(m, "on", true);
            Log("stream=" + (streamOn ? "on" : "off"));
            if (streamOn) forceKey = true;
        }
    }

    // ---- 1.7.38: 专用输入线程（每个输入桌面一段新线程；无窗口/无消息队列；换输入桌面后重建） ----
    static readonly object inJobLock = new object();
    static IDictionary inJob = null;
    static bool inJobDone = true;
    static long inWorkerGen = 0;                 // 每次新建 worker 递增；老 worker 看到 gen 变了就退出（不会双 worker 取同一 job）
    static Thread inWorkerThread = null;
    static volatile string inWorkerDesk = null;

    // 当前输入桌面名（轻量：OpenInputDesktop 0x0001 → UOI_NAME → close）
    static string CurrentInputDesktopName()
    {
        IntPtr h = IntPtr.Zero;
        try
        {
            h = OpenInputDesktop(0, false, 0x0001);
            if (h == IntPtr.Zero) return "?err=" + Marshal.GetLastWin32Error();
            return DesktopObjectName(h);
        }
        catch { return "?"; }
        finally { if (h != IntPtr.Zero) { try { CloseDesktop(h); } catch { } } }
    }

    static void StopInputWorker()
    {
        Thread t = inWorkerThread;
        inWorkerThread = null; inWorkerDesk = null;
        lock (inJobLock) { inWorkerGen++; inJob = null; inJobDone = true; Monitor.PulseAll(inJobLock); }
        if (t != null) { try { t.Join(150); } catch { } }
    }

    static void InputWorkerMain(long gen)
    {
        try
        {
            // 全新线程：先按 OpenInputDesktop 把本线程切到当前输入桌面（GetThreadDesktop 的句柄不由我们关）
            EnsureInputDesktopForThread();
            inWorkerDesk = CurrentInputDesktopName();
            DiagLog("[diag] input worker started thread=" + GetCurrentThreadId() + " gen=" + gen + " inputDesk=" + inWorkerDesk + " threadDesk=" + threadDeskName + " desk=" + desk);
            while (true)
            {
                IDictionary m = null;
                lock (inJobLock)
                {
                    while (inJob == null && gen == inWorkerGen) Monitor.Wait(inJobLock, 200);
                    if (gen != inWorkerGen) break;
                    m = inJob; inJob = null;
                }
                if (m != null)
                {
                    try { HandleCommand(m); } catch (Exception ex) { DiagLog("[diag] input worker cmd ex " + ex.Message); }
                }
                lock (inJobLock)
                {
                    inJobDone = true; Monitor.PulseAll(inJobLock);
                    if (gen != inWorkerGen) break;
                }
            }
        }
        catch (Exception ex) { DiagLog("[diag] input worker ex " + ex.Message); }
        finally { lock (inJobLock) { inJobDone = true; Monitor.PulseAll(inJobLock); } }
    }

    static void StartInputWorker()
    {
        StopInputWorker();   // 老 worker 的 gen 作废
        long gen;
        lock (inJobLock) { gen = ++inWorkerGen; inJobDone = true; }
        Thread t = new Thread(() => InputWorkerMain(gen));
        t.IsBackground = true;
        t.Name = "input-inject";
        inWorkerThread = t;
        t.Start();
    }

    // 把一条输入命令交给专用输入线程执行（同步等待完成，最多 500ms）；输入桌面变了就换一条新线程。
    static void DispatchInputCommand(IDictionary m)
    {
        try
        {
            if (testMode) { HandleCommand(m); return; }   // --test 模式：保持原样，不起输入线程
            string want = CurrentInputDesktopName();
            bool wantOk = want != null && want.Length > 0 && want[0] != '?';
            bool needNew = inWorkerThread == null || !inWorkerThread.IsAlive
                || (wantOk && inWorkerDesk != null && !string.Equals(inWorkerDesk, want, StringComparison.OrdinalIgnoreCase));
            if (needNew)
            {
                long nowT = Environment.TickCount;
                if (nowT - lastFollowDiagTick >= 1000) { lastFollowDiagTick = nowT; DiagLog("[diag] dispatch: (re)create input worker want=" + want + " have=" + (inWorkerDesk == null ? "-" : inWorkerDesk)); }
                StartInputWorker();
            }
            lock (inJobLock)
            {
                inJob = m; inJobDone = false;
                Monitor.PulseAll(inJobLock);
                long t0 = Environment.TickCount;
                while (!inJobDone && (Environment.TickCount - t0) < 500) Monitor.Wait(inJobLock, 100);
                if (!inJobDone) { DiagLog("[diag] input worker job timeout"); inJob = null; }
            }
        }
        catch (Exception ex) { DiagLog("[diag] dispatch ex " + ex.Message); }
    }

    static void CommandLoop()
    {
        try
        {
            Stream stdin = Console.OpenStandardInput();
            JavaScriptSerializer js = new JavaScriptSerializer();
            byte[] lb = new byte[4];
            while (running)
            {
                if (!ReadExact(stdin, lb, 4)) break;
                int len = BitConverter.ToInt32(lb, 0);
                if (len <= 0 || len > 1024 * 1024) { Log("bad command length " + len); break; }
                byte[] b = new byte[len];
                if (!ReadExact(stdin, b, len)) break;
                try
                {
                    string json = Encoding.UTF8.GetString(b);
                    IDictionary m = js.DeserializeObject(json) as IDictionary;
                    string tt = (m != null && m.Contains("t") && m["t"] != null) ? Convert.ToString(m["t"]) : "";
                    // 1.7.38: 输入命令交给专用输入线程（每个输入桌面一段新线程）；其它命令在本线程处理
                    if (tt == "move" || tt == "down" || tt == "up" || tt == "wheel" || tt == "key" || tt == "text")
                        DispatchInputCommand(m);
                    else
                        HandleCommand(m);
                }
                catch (Exception ex) { Log("command parse error: " + ex.Message); }
            }
        }
        catch (Exception ex) { Log("stdin loop ended: " + ex.Message); }
        running = false;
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

    static void Cleanup()
    {
        try { Release(codecApi); Release(mft); } catch { }
        try { MFShutdown(); } catch { }
        try
        {
            if (srcBmp != IntPtr.Zero) DeleteObject(srcBmp);
            if (dstBmp != IntPtr.Zero) DeleteObject(dstBmp);
            if (srcDC != IntPtr.Zero) DeleteDC(srcDC);
            if (dstDC != IntPtr.Zero) DeleteDC(dstDC);
            if (screenDC != IntPtr.Zero) ReleaseDC(IntPtr.Zero, screenDC);
        }
        catch { }
    }

    // 1.7.40: 帧节拍：按本帧已用时间补睡（timeBeginPeriod(1) 下 Sleep 约 1ms 精度）；抓帧+编码超过 frameMs 时不再睡
    static void SleepFrameRemainder(long t0Ms, int frameMs)
    {
        long used = sw.ElapsedMilliseconds - t0Ms;
        int wait = frameMs - (int)used;
        if (wait > 0) Thread.Sleep(wait);
    }

    static int Main(string[] args)
    {
        try
        {
            try { SetProcessDPIAware(); } catch { }
            foreach (string a in args) if (a == "--test") testMode = true;
            try { timeBeginPeriod(1); } catch { }   // 1.7.40: 帧节拍 1ms 精度
            Log("start args=" + string.Join(" ", args) + " session=" + Process.GetCurrentProcess().SessionId + " test=" + testMode);
            Thread dt = new Thread(DesktopPollLoop); dt.IsBackground = true; dt.Start();
            if (!InitCapture()) { Log("ERROR capture init"); return 2; }
            if (!CreateEncoder()) { Log("ERROR encoder init"); return 3; }
            // 1.7.40: 编码器预热：MFT 首次出帧有 ~2s 缓冲（实测 first non-black → frames=1 相隔 2.16s）。
            // 启动时先喂合成 NV12 帧把这 2s 挪出锁屏路径；预热输出丢弃，之后 forceKey 保证第一个真实帧是 IDR。
            try
            {
                int warm = 0;
                for (int i = 0; i < 120; i++)
                {
                    List<byte[]> wa; List<bool> wk;
                    if (EncodeOne(nv12, sw.ElapsedMilliseconds, out wa, out wk) && wa != null && wa.Count > 0) { warm++; if (i >= 3) break; }
                }
                forceKey = true;
                Log("encoder warmup frames=" + warm + " out=" + outW + "x" + outH + " fps=" + fps);
            }
            catch { }
            Log("ready out=" + outW + "x" + outH + " fps=" + fps + " bitrate=" + bitrate + " src=" + srcW + "x" + srcH);
            // 1.7.43: 启动配置明确打一次（DiagLog 不受 Log() 20ms 限频，不会被 warmup 行吞掉）；具体生效值见上面 ICodecAPI 回读行
            DiagLog("[config] fps=" + fps + " bitrate=" + bitrate + " gop=" + fps + " res=" + outW + "x" + outH
                + " rateControl=0(CBR) vbv=" + Math.Max(150000, bitrate * 300 / 1000) + " codec=\"" + codecName + "\"");
            Thread ct = new Thread(CommandLoop); ct.IsBackground = true; ct.Start();
            Stream stdout = Console.OpenStandardOutput();
            long ptsBase = 0;
            int frameMs = 1000 / fps;
            long lastFrame = 0;
            long rateT0ms = 0; int rateFrames = 0;   // 1.7.40: 实测采集/编码帧率（每 2s 一条 capture rate 日志）
            long rateBytes = 0;                       // 1.7.43: 本窗口实际编码输出字节数（kbps = bytes*8/ms）
            long errLog = 0;
            int resCheck = 0;
            while (running)
            {
                long t0 = sw.ElapsedMilliseconds;   // 1.7.40: 本帧起点（节拍补睡以它为准）
                // 1.7.30: switch THIS (capture) thread to the current input desktop (OpenInputDesktop handle);
                // release old DC/Bitmap and rebuild capture on change. Only encode on Winlogon.
                if (desk != captureDesk)
                {
                    ReleaseCapture();
                    if (!EnsureThreadDesktop(desk)) { Thread.Sleep(200); continue; }
                    if (!InitCapture()) { Thread.Sleep(200); continue; }
                    captureDesk = desk;
                    captureThreadDeskName = DesktopObjectName(GetThreadDesktop(GetCurrentThreadId()));   // 1.7.38: 采集线程实际桌面名
                    deskChangeTick = Environment.TickCount; handoffFirstLogged = false;   // 1.7.40: handoff 首图计时起点
                    rateT0ms = 0; rateFrames = 0; rateBytes = 0;
                    forceKey = true;
                    validFrameSeen = false;   // plan A: 切源后重新等待首个非黑帧
                    blackSkipped = 0;
                    lastCurV = -1;            // 1.7.38: 切桌后强制立即重报光标（不等 500ms 保底）
                }
                if (desk != "Winlogon") { Thread.Sleep(50); continue; }   // only encode on the Winlogon input desktop
                if (!streamOn) { Thread.Sleep(50); continue; }   // 1.7.22: no host client -> no 8 fps SYSTEM encoding
                // 1.7.38: 上报安全桌面（Winlogon）光标位置/可见性/屏幕尺寸；不再把光标烤进画面（手机用 {"t":"cursor"} 画虚拟光标）。
                // 路径：helper stderr "[cursor] x=.. y=.. sw=.. sh=.. v=.." → service 解析转发 → host pipe {"t":"cursor"} → 手机。
                {
                    long nowCr = Environment.TickCount;
                    if (nowCr - lastCursorReportTick >= 40)
                    {
                        lastCursorReportTick = nowCr;
                        CURSORINFO cci = new CURSORINFO(); cci.cbSize = Marshal.SizeOf(typeof(CURSORINFO));
                        POINTAPI cpt;
                        if (GetCursorInfo(ref cci) && GetCursorPos(out cpt))
                        {
                            int cv = ((cci.flags & 1) != 0 && cci.hCursor != IntPtr.Zero) ? 1 : 0;
                            int csw = Math.Max(1, GetSystemMetrics(0)), csh = Math.Max(1, GetSystemMetrics(1));
                            bool changed = cv != lastCurV || cpt.x != lastCurX || cpt.y != lastCurY || csw != lastCurSw || csh != lastCurSh;
                            if (changed || nowCr - lastCursorForceTick >= 500)   // 变化即报 + 500ms 保底重报
                            {
                                lastCurX = cpt.x; lastCurY = cpt.y; lastCurSw = csw; lastCurSh = csh; lastCurV = cv;
                                lastCursorForceTick = nowCr;
                                try { Console.Error.WriteLine("[cursor] x=" + cpt.x + " y=" + cpt.y + " sw=" + csw + " sh=" + csh + " v=" + cv); Console.Error.Flush(); } catch { }
                            }
                        }
                    }
                }
                if ((++resCheck % 40) == 0)
                {
                    // 1.7.22: resolution change while locked -> rebuild the capture surfaces
                    if (GetSystemMetrics(0) != srcW || GetSystemMetrics(1) != srcH)
                    {
                        Log("screen size changed " + srcW + "x" + srcH + " -> " + GetSystemMetrics(0) + "x" + GetSystemMetrics(1));
                        try {
                            if (srcBmp != IntPtr.Zero) DeleteObject(srcBmp);
                            if (dstBmp != IntPtr.Zero) DeleteObject(dstBmp);
                            if (srcDC != IntPtr.Zero) DeleteDC(srcDC);
                            if (dstDC != IntPtr.Zero) DeleteDC(dstDC);
                            if (screenDC != IntPtr.Zero) ReleaseDC(IntPtr.Zero, screenDC);
                        } catch { }
                        InitCapture();
                        forceKey = true;
                    }
                }
                if (lastFrame == 0) ptsBase = 0;
                if (!CaptureBgra()) { SleepFrameRemainder(t0, frameMs); continue; }   // 1.7.40: 失败也按本帧已用时补睡，不睡满
                // plan A 最小黑帧处理：切源后（desk 变化）丢弃全黑帧直到首个非黑帧；之后不再持续过滤
                if (!validFrameSeen)
                {
                    if (IsFrameAllBlack(bgra, outW, outH))
                    {
                        blackSkipped++;
                        if ((blackSkipped % 40) == 1) Log("black skip=" + blackSkipped + " desk=" + desk + " validFrameSeen=False");
                        SleepFrameRemainder(t0, frameMs);   // 1.7.40: 黑帧 skip 也只补睡剩余时间（不再睡满一帧）
                        continue;
                    }
                    validFrameSeen = true;
                    forceKey = true;
                    Log("first non-black frame desk=" + desk + " blackSkipped=" + blackSkipped + " (+" + (Environment.TickCount - deskChangeTick) + "ms after desk change)");
                }
                BgraToNv12();
                long ptsMs = sw.ElapsedMilliseconds;
                List<byte[]> aus; List<bool> keys;
                if (EncodeOne(nv12, ptsMs, out aus, out keys) && aus != null && aus.Count > 0)
                {
                    rateFrames++;   // 1.7.40: 实测采集/编码帧率（每 2s）
                    if (rateT0ms == 0) rateT0ms = Environment.TickCount;
                    long nowR = Environment.TickCount;
                    if (nowR - rateT0ms >= 2000)
                    {
                        Log("capture rate fps=" + (rateFrames * 1000.0 / (nowR - rateT0ms)).ToString("0.0", CultureInfo.InvariantCulture)
                            + " kbps=" + (rateBytes * 8.0 / (nowR - rateT0ms)).ToString("0", CultureInfo.InvariantCulture)
                            + " out=" + outW + "x" + outH + " target=" + fps + " capKbps=" + (bitrate / 1000));
                        rateFrames = 0; rateBytes = 0; rateT0ms = nowR;
                    }
                    for (int ai = 0; ai < aus.Count; ai++)
                    {
                        byte[] au = aus[ai]; bool key = keys[ai];
                        if (au == null || au.Length == 0) continue;
                        try
                        {
                            byte[] hdr = new byte[17];
                            BitConverter.GetBytes((ulong)ptsMs).CopyTo(hdr, 0);
                            hdr[8] = (byte)(key ? 1 : 0);
                            BitConverter.GetBytes((ushort)outW).CopyTo(hdr, 9);
                            BitConverter.GetBytes((ushort)outH).CopyTo(hdr, 11);
                            BitConverter.GetBytes((uint)au.Length).CopyTo(hdr, 13);
                            stdout.Write(hdr, 0, 17);
                            stdout.Write(au, 0, au.Length);
                            stdout.Flush();
                            frameIdx++;
                            rateBytes += au.Length;   // 1.7.43: 实际编码输出字节（capture rate kbps）
                            if (!handoffFirstLogged && key)
                            {
                                handoffFirstLogged = true;
                                Log("first picture after desktop handoff " + (Environment.TickCount - deskChangeTick) + "ms desk=" + desk + " len=" + au.Length + " " + outW + "x" + outH);   // 1.7.40: 对标鹊桥口径（切桌→首个 KEY）
                            }
                            if (frameIdx == 1 || (frameIdx % 80) == 0) Log("frames=" + frameIdx + " key=" + key + " len=" + au.Length + " " + outW + "x" + outH + " ptsMs=" + ptsMs);
                        }
                        catch (Exception ex) { Log("stdout write failed: " + ex.Message); running = false; break; }
                    }
                }
                lastFrame = ptsMs;
                SleepFrameRemainder(t0, frameMs);   // 1.7.40: wait = frameMs - 已用；抓帧+编码超过 frameMs 时不睡
            }
            Cleanup();
            return 0;
        }
        catch (Exception ex)
        {
            Log("FATAL " + ex);
            try { Cleanup(); } catch { }
            return 1;
        }
    }
}
