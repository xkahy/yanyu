// Windows Graphics Capture (WGC) helper for 妍宇远程. Built by csc with WinRT projection (WinMetadata + System.Runtime.WindowsRuntime).
// Publishes BGRA frames into the same 64-byte-header + 3-slot named shared memory format as dxgi_capture.exe.
// Java (DxgiScreenCapturer in wgc mode) maps it and converts BGRA -> I420. Pointer is not captured (cursor sent separately).
using System;
using System.Diagnostics;
using System.IO.MemoryMappedFiles;
using System.Runtime.InteropServices;
using System.Threading;
using Windows.Graphics;
using Windows.Graphics.Capture;
using Windows.Graphics.DirectX;
using Windows.Graphics.DirectX.Direct3D11;

class WgcCapture {
    // ---------------- Win32 / WinRT interop ----------------
    [DllImport("user32.dll")] static extern bool SetProcessDpiAwarenessContext(IntPtr value);
    [DllImport("user32.dll")] static extern bool SetProcessDPIAware();
    [DllImport("user32.dll")] static extern IntPtr MonitorFromPoint(POINT pt, uint flags);
    [DllImport("user32.dll")] static extern int GetSystemMetrics(int index);
    [DllImport("d3d11.dll", ExactSpelling = true)]
    static extern int D3D11CreateDevice(IntPtr adapter, int driverType, IntPtr software, uint flags,
        IntPtr featureLevels, uint featureLevelsCount, uint sdkVersion, out IntPtr device, out int featureLevel, out IntPtr context);
    [DllImport("d3d11.dll", ExactSpelling = true)]
    static extern int CreateDirect3D11DeviceFromDXGIDevice(IntPtr dxgiDevice, out IntPtr graphicsDevice);
    [DllImport("dxgi.dll", ExactSpelling = true)]
    static extern int CreateDXGIFactory1(ref Guid riid, out IntPtr factory);
    [DllImport("combase.dll")] static extern int RoGetActivationFactory(IntPtr classId, ref Guid iid, out IntPtr factory);
    [DllImport("api-ms-win-core-winrt-string-l1-1-0.dll", CharSet = CharSet.Unicode)] static extern int WindowsCreateString(string src, uint len, out IntPtr hstr);
    [DllImport("api-ms-win-core-winrt-string-l1-1-0.dll")] static extern int WindowsDeleteString(IntPtr hstr);
    [DllImport("winmm.dll", EntryPoint = "timeBeginPeriod")] static extern int TimeBeginPeriod(int ms);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)] static extern IntPtr CreateEventW(IntPtr attrs, bool manualReset, bool initialState, string name);
    [DllImport("kernel32.dll")] static extern bool SetEvent(IntPtr handle);
    [DllImport("kernel32.dll")] static extern bool CloseHandle(IntPtr handle);
    [DllImport("msvcrt.dll", CallingConvention = CallingConvention.Cdecl)] static extern int memcmp(IntPtr a, IntPtr b, UIntPtr count);
    [DllImport("kernel32.dll", EntryPoint = "RtlMoveMemory", SetLastError = false)] static extern void CopyMemory(IntPtr dest, IntPtr src, UIntPtr count);

    [StructLayout(LayoutKind.Sequential)] struct POINT { public int X, Y; }
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int QueryInterfaceFn(IntPtr self, ref Guid iid, out IntPtr ppv);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateForMonitorFn(IntPtr self, IntPtr monitor, ref Guid iid, out IntPtr item);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int EnumAdapters1Fn(IntPtr self, uint index, out IntPtr adapter);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int AdapterGetDesc1Fn(IntPtr self, IntPtr pDesc);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetAdapterFn(IntPtr self, out IntPtr adapter);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetInterfaceFn(IntPtr self, ref Guid iid, out IntPtr ppv);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateTexture2DFn(IntPtr self, ref Texture2DDesc desc, IntPtr initialData, out IntPtr tex);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int MapFn(IntPtr self, IntPtr resource, uint subresource, int mapType, uint mapFlags, out MappedSubresource mapped);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate void UnmapFn(IntPtr self, IntPtr resource, uint subresource);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate void CopyResourceFn(IntPtr self, IntPtr dst, IntPtr src);

    [StructLayout(LayoutKind.Sequential)]
    struct Texture2DDesc {
        public uint Width, Height, MipLevels, ArraySize, Format, SampleCount, SampleQuality;
        public uint Usage, BindFlags, CPUAccessFlags, MiscFlags;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct MappedSubresource { public IntPtr pData; public uint RowPitch, DepthPitch; }

    // ---- D3D11 VideoProcessor (GPU BGRA -> NV12 + scale) ----
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateVPEnumFn(IntPtr self, ref VPContentDesc desc, out IntPtr enumerator);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateVPFn(IntPtr self, IntPtr enumerator, uint rateIndex, out IntPtr processor);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateVPInputViewFn(IntPtr self, IntPtr resource, IntPtr enumerator, ref VPInputViewDesc desc, out IntPtr view);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateVPOutputViewFn(IntPtr self, IntPtr resource, IntPtr enumerator, ref VPOutputViewDesc desc, out IntPtr view);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CheckVPFormatFn(IntPtr self, uint format, out uint flags);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate void VPSetFrameFormatFn(IntPtr self, IntPtr processor, uint stream, int frameFormat);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate void VPSetColorSpaceFn(IntPtr self, IntPtr processor, uint stream, ref VPColorSpace cs);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate void VPSetOutputColorSpaceFn(IntPtr self, IntPtr processor, ref VPColorSpace cs);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate void VPSetRectFn(IntPtr self, IntPtr processor, uint stream, int enable, ref VPRect rect);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate void VPSetOutputRectFn(IntPtr self, IntPtr processor, int enable, ref VPRect rect);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int VPBltFn(IntPtr self, IntPtr processor, IntPtr outputView, uint frameIndex, uint streamCount, ref VPStream stream);

    [StructLayout(LayoutKind.Sequential)] struct VPContentDesc {
        public uint InputFrameFormat;
        public uint InNum, InDen;
        public uint InputWidth, InputHeight;
        public uint OutNum, OutDen;
        public uint OutputWidth, OutputHeight;
        public uint Usage;
    }
    [StructLayout(LayoutKind.Sequential)] struct VPColorSpace { public uint Value; }
    [StructLayout(LayoutKind.Sequential)] struct VPRect { public int Left, Top, Right, Bottom; }
    [StructLayout(LayoutKind.Sequential)] struct VPInputViewDesc { public uint FourCC, ViewDimension, MipSlice, ArraySlice; }
    [StructLayout(LayoutKind.Sequential)] struct VPOutputViewDesc { public uint ViewDimension, MipSlice; }
    [StructLayout(LayoutKind.Sequential)] struct VPStream {
        public int Enable;
        public uint OutputIndex, InputFrameOrField, PastFrames, FutureFrames;
        public IntPtr ppPastSurfaces, pInputSurface, ppFutureSurfaces, ppPastSurfacesRight, pInputSurfaceRight, ppFutureSurfacesRight;
    }

    static T GetFn<T>(IntPtr obj, int slot) where T : class {
        IntPtr vtbl = Marshal.ReadIntPtr(obj);
        IntPtr fn = Marshal.ReadIntPtr(vtbl, slot * IntPtr.Size);
        return (T)(object)Marshal.GetDelegateForFunctionPointer(fn, typeof(T));
    }
    static void Release(IntPtr p) { if (p != IntPtr.Zero) { try { Marshal.Release(p); } catch { } } }
    static bool dbg = false;
    static void Log(string s) { Console.WriteLine(s); Console.Out.Flush(); }
    static string Hr(int hr) { return "0x" + ((uint)hr).ToString("X8"); }

    // ---------------- constants ----------------
    const int S_OK = 0;
    const uint D3D11_CREATE_DEVICE_BGRA_SUPPORT = 0x20;
    const uint D3D11_SDK_VERSION = 7;
    const uint DXGI_FORMAT_B8G8R8A8_UNORM = 87;
    const uint DXGI_FORMAT_NV12 = 103;
    const uint D3D11_BIND_RENDER_TARGET = 0x20;
    const uint D3D11_USAGE_STAGING = 3;
    const uint D3D11_CPU_ACCESS_READ = 0x20000;
    const int D3D11_MAP_READ = 1;
    static readonly Guid IID_IDXGIDevice = new Guid("54ec77fa-1377-44e6-8c32-88fd5f44c84c");
    static readonly Guid IID_IDXGIFactory1 = new Guid("770aae78-f26f-4dba-a829-253c83d1b387");
    static readonly Guid IID_ID3D11Texture2D = new Guid("6f15aaf2-d208-4e89-9ab4-489535d34f9c");
    static readonly Guid IID_IGraphicsCaptureItemInterop = new Guid("3628e81b-3cac-4c60-b7f4-23ce0e0c3356");
    static readonly Guid IID_IGraphicsCaptureItem = new Guid("79c3f95b-31f7-4ec2-a464-632ef5d30760");
    static readonly Guid IID_IDirect3DDxgiInterfaceAccess = new Guid("a9b3d012-3df2-4ee3-b8d1-8695f457d3c1");
    static readonly Guid IID_ID3D11VideoDevice = new Guid("10ec4d5b-975a-4689-b9e4-d0aac30fe333");
    static readonly Guid IID_ID3D11VideoContext = new Guid("61f21c45-3c0e-4a74-9cea-67100d9ad5e4");
    static readonly Guid IID_ID3D11VideoProcessorEnumerator = new Guid("31627037-53ab-4200-9061-05faa9ab45f9");
    static readonly Guid IID_ID3D11VideoProcessor = new Guid("1d7b0652-185f-41c6-85ce-0c5be3d4ae6c");

    // ---------------- shared memory (same layout as dxgi_capture.exe) ----------------
    const int HeaderSize = 64;
    const int SlotCount = 6;
    IntPtr frameEvent = IntPtr.Zero, bridgeEvent = IntPtr.Zero;
    string eventName = "";
    const int Magic = 0x584B4458;
    MemoryMappedFile mmf;
    MemoryMappedViewAccessor view;
    string mapName;
    int srcW, srcH;           // native capture size
    int width, height, stride, frameBytes, slotSize; // output (NV12) size
    long totalSize, seq = 0;
    uint framesWritten = 0;
    int nextSlot = 0;

    // ---------------- capture state ----------------
    IntPtr device = IntPtr.Zero, context = IntPtr.Zero, dxgiDevice = IntPtr.Zero;
    IntPtr stagingTex = IntPtr.Zero;
    IntPtr videoDevice = IntPtr.Zero, videoContext = IntPtr.Zero, vpEnum = IntPtr.Zero, vp = IntPtr.Zero;
    IntPtr nv12OutTex = IntPtr.Zero, nv12Staging = IntPtr.Zero, nv12OutView = IntPtr.Zero;
    IntPtr bgraTex = IntPtr.Zero, bgraInputView = IntPtr.Zero;
    CreateVPInputViewFn vpCreateInputView;
    VPBltFn vpBlt;
    MapFn vpMap;
    UnmapFn vpUnmap;
    CopyResourceFn vpCopyResource;
    bool nv12Mode = false;
    IDirect3DDevice direct3DDevice;
    GraphicsCaptureItem item;
    Direct3D11CaptureFramePool pool;
    GraphicsCaptureSession session;
    bool borderOff = false, cursorOff = false;
    IntPtr mapBase = IntPtr.Zero;
    bool mapAcquired = false;
    bool hasLastFrame = false;
    // Event-driven capture: FrameArrived drains the pool and keeps only the newest frame; a worker (main loop)
    // maps/publishes it. This decouples WGC delivery from processing so buffers are recycled immediately.
    AutoResetEvent frameSignal = new AutoResetEvent(false);
    Direct3D11CaptureFrame pendingFrame;
    uint prevSig = 0;
    bool hasSig = false;
    volatile int handlerErrors = 0;
    volatile int frameExitCode = 0;
    long statEvents = 0, statArrived = 0, lastStatEvents = 0, lastStatArrived = 0;

    int targetFps = 120;
    int staticGraceMs = 120000;
    int staticKeepFpsCap = 0;
    IntPtr repeatBuf = IntPtr.Zero;
    static int staticKeepFpsArg = -1;
    long staticStartTicks = 0, lastChangeTicks = 0;
    long winRepeats = 0, totalRepeats = 0;
    bool graceLogged = false, slowLogged = false;
    static int parentPid = 0;
    static int adapterChoice = -1;
    static int outWidthArg = 0, outHeightArg = 0, staticGraceArg = -1;
    long periodTicks = 0, nextAcceptTicks = 0, lastPublishTicks = 0;
    Stopwatch sw = Stopwatch.StartNew();
    string resolution = "";

    // ---------------- stats ----------------
    long statStart = 0;
    long winFrames = 0, winSkipped = 0, winDuplicates = 0, winNulls = 0, winReinit = 0;
    long totalFrames = 0, totalSkipped = 0, totalDuplicates = 0, totalNulls = 0, totalReinit = 0;
    double winCaptureMs = 0, winPublishMs = 0, totalCaptureMs = 0, totalPublishMs = 0;
    double winAcquireMs = 0, winBltMs = 0, totalAcquireMs = 0, totalBltMs = 0;

    static int Main(string[] args) {
        string name = "Local\\XKRemoteWGC_" + Process.GetCurrentProcess().Id + "_" + DateTime.UtcNow.Ticks;
        int fps = 120, timeout = 16, seconds = 0, parent = 0;
        for (int i = 0; i < args.Length; i++) {
            if (args[i] == "--name" && i + 1 < args.Length) name = args[++i];
            else if (args[i] == "--fps" && i + 1 < args.Length) { try { fps = int.Parse(args[++i]); } catch { } }
            else if (args[i] == "--timeout" && i + 1 < args.Length) { try { timeout = int.Parse(args[++i]); } catch { } }
            else if (args[i] == "--seconds" && i + 1 < args.Length) { try { seconds = int.Parse(args[++i]); } catch { } }
            else if (args[i] == "--parent-pid" && i + 1 < args.Length) { try { parent = int.Parse(args[++i]); } catch { } }
            else if (args[i] == "--adapter" && i + 1 < args.Length) { try { adapterChoice = int.Parse(args[++i]); } catch { } }
            else if (args[i] == "--out-width" && i + 1 < args.Length) { try { outWidthArg = int.Parse(args[++i]); } catch { } }
            else if (args[i] == "--out-height" && i + 1 < args.Length) { try { outHeightArg = int.Parse(args[++i]); } catch { } }
            else if (args[i] == "--static-grace-ms" && i + 1 < args.Length) { try { staticGraceArg = int.Parse(args[++i]); } catch { } }
            else if (args[i] == "--static-keep-fps" && i + 1 < args.Length) { try { staticKeepFpsArg = int.Parse(args[++i]); } catch { } }
            else if (args[i] == "--debug") dbg = true;
        }
        parentPid = parent;
        try { if (!SetProcessDpiAwarenessContext(new IntPtr(-4))) SetProcessDPIAware(); } catch { try { SetProcessDPIAware(); } catch { } }
        try { TimeBeginPeriod(1); } catch { }
        WgcCapture c = new WgcCapture();
        c.mapName = name;
        c.targetFps = fps <= 0 ? 0 : Math.Max(1, Math.Min(240, fps));
        if (staticGraceArg >= 0) c.staticGraceMs = staticGraceArg;
        if (staticKeepFpsArg >= 0) c.staticKeepFpsCap = staticKeepFpsArg;
        // At the top tier do not add a helper-side cap: WGC delivery itself is ~115-130fps on this box
        // and WebRTC Sender already caps at maxFrameRate=120. Lower tiers keep strict pacing.
        c.periodTicks = c.targetFps > 0 && c.targetFps < 120 ? Stopwatch.Frequency / c.targetFps : 0;
        try { return c.Run(seconds); }
        catch (Exception ex) { Log("ERROR exception: " + ex); c.Cleanup(); return 3; }
    }

    int Run(int seconds) {
        // 1) WGC support + D3D11 + WinRT device
        bool supported = false;
        try { supported = GraphicsCaptureSession.IsSupported(); } catch (Exception e) { Log("ERROR wgc_issupported_exception " + e.Message); }
        if (!supported) { Log("ERROR wgc_unsupported"); return 2; }
        int fl = 0;
        IntPtr chosenAdapter = IntPtr.Zero, fac = IntPtr.Zero;
        {
            Guid iidFac = IID_IDXGIFactory1;
            int fhr = CreateDXGIFactory1(ref iidFac, out fac);
            if (fhr == S_OK && fac != IntPtr.Zero) {
                var ea = GetFn<EnumAdapters1Fn>(fac, 12);
                if (adapterChoice >= 0) {
                    IntPtr ad = IntPtr.Zero;
                    int ehr = ea(fac, (uint)adapterChoice, out ad);
                    if (ehr == S_OK) {
                        chosenAdapter = ad;
                        IntPtr db = Marshal.AllocHGlobal(512);
                        for (int k = 0; k < 512; k++) Marshal.WriteByte(db, k, 0);
                        var gd = GetFn<AdapterGetDesc1Fn>(ad, 10);
                        string dn = gd(ad, db) == S_OK ? Marshal.PtrToStringUni(db) : "?";
                        Marshal.FreeHGlobal(db);
                        Log("WGC adapter choice=" + adapterChoice + " \"" + dn + "\"");
                    } else Log("WARN wgc_adapter_choice_" + adapterChoice + " hr=" + Hr(ehr));
                } else {
                    // Auto: on Optimus/hybrid laptops WGC on the Intel display adapter delivers far higher frame
                    // rates than on the discrete render-only adapter (event mode: ~128fps vs ~100fps on this box).
                    for (uint idx = 0; idx < 16; idx++) {
                        IntPtr ad = IntPtr.Zero;
                        if (ea(fac, idx, out ad) != S_OK || ad == IntPtr.Zero) break;
                        IntPtr db = Marshal.AllocHGlobal(512);
                        for (int k = 0; k < 512; k++) Marshal.WriteByte(db, k, 0);
                        var gd = GetFn<AdapterGetDesc1Fn>(ad, 10);
                        int dhr = gd(ad, db);
                        string dn = dhr == S_OK ? Marshal.PtrToStringUni(db) : "?";
                        int vendor = dhr == S_OK ? Marshal.ReadInt32(db, 256) : -1;
                        Marshal.FreeHGlobal(db);
                        if (vendor == 0x8086) {
                            chosenAdapter = ad;
                            Log("WGC adapter auto=Intel idx=" + idx + " \"" + dn + "\"");
                            break;
                        }
                        Release(ad);
                    }
                    if (chosenAdapter == IntPtr.Zero) Log("WGC adapter auto=default (no Intel adapter found)");
                }
            }
        }
        int hr;
        if (chosenAdapter != IntPtr.Zero) hr = D3D11CreateDevice(chosenAdapter, 0 /* UNKNOWN with adapter */, IntPtr.Zero, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            IntPtr.Zero, 0, D3D11_SDK_VERSION, out device, out fl, out context);
        else hr = D3D11CreateDevice(IntPtr.Zero, 1 /* HARDWARE */, IntPtr.Zero, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            IntPtr.Zero, 0, D3D11_SDK_VERSION, out device, out fl, out context);
        if ((hr != S_OK || device == IntPtr.Zero || context == IntPtr.Zero) && chosenAdapter != IntPtr.Zero) {
            Log("WARN wgc_adapter_device_failed retry default");
            fl = 0;
            hr = D3D11CreateDevice(IntPtr.Zero, 1, IntPtr.Zero, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                IntPtr.Zero, 0, D3D11_SDK_VERSION, out device, out fl, out context);
        }
        Release(chosenAdapter); Release(fac);
        Log("WGC D3D11CreateDevice hr=" + Hr(hr) + " fl=0x" + fl.ToString("X"));
        if (hr != S_OK || device == IntPtr.Zero || context == IntPtr.Zero) { Log("ERROR wgc_d3d11_failed hr=" + Hr(hr)); Cleanup(); return 2; }
        Guid igd = IID_IDXGIDevice;
        var qidev = GetFn<QueryInterfaceFn>(device, 0);
        hr = qidev(device, ref igd, out dxgiDevice);
        if (hr != S_OK || dxgiDevice == IntPtr.Zero) { Log("ERROR wgc_qid_xgidevice hr=" + Hr(hr)); Cleanup(); return 2; }
        try {
            IntPtr devAdapter = IntPtr.Zero;
            var ga = GetFn<GetAdapterFn>(dxgiDevice, 7);
            if (ga(dxgiDevice, out devAdapter) == S_OK && devAdapter != IntPtr.Zero) {
                IntPtr db = Marshal.AllocHGlobal(512);
                for (int k = 0; k < 512; k++) Marshal.WriteByte(db, k, 0);
                var gd = GetFn<AdapterGetDesc1Fn>(devAdapter, 10);
                string dn = gd(devAdapter, db) == S_OK ? Marshal.PtrToStringUni(db) : "?";
                Marshal.FreeHGlobal(db);
                Log("WGC device adapter=\"" + dn + "\"");
                Release(devAdapter);
            }
        } catch { }
        IntPtr winrtDev = IntPtr.Zero;
        hr = CreateDirect3D11DeviceFromDXGIDevice(dxgiDevice, out winrtDev);
        if (hr != S_OK || winrtDev == IntPtr.Zero) { Log("ERROR wgc_create_winrt_device hr=" + Hr(hr)); Cleanup(); return 2; }
        object devObj = Marshal.GetObjectForIUnknown(winrtDev);
        Marshal.Release(winrtDev);
        direct3DDevice = devObj as IDirect3DDevice;
        if (direct3DDevice == null) { Log("ERROR wgc_cast_device_failed"); Cleanup(); return 2; }

        // 2) monitor item
        IntPtr monitor = MonitorFromPoint(new POINT { X = 0, Y = 0 }, 1 /* MONITOR_DEFAULTTOPRIMARY */);
        IntPtr hstr = IntPtr.Zero;
        hr = WindowsCreateString("Windows.Graphics.Capture.GraphicsCaptureItem", 44, out hstr);
        IntPtr factory = IntPtr.Zero;
        if (hr == S_OK) {
            Guid iidInterop = IID_IGraphicsCaptureItemInterop;
            hr = RoGetActivationFactory(hstr, ref iidInterop, out factory);
            WindowsDeleteString(hstr);
        }
        if (hr != S_OK || factory == IntPtr.Zero) { Log("ERROR wgc_activation_factory hr=" + Hr(hr)); Cleanup(); return 2; }
        IntPtr itemPtr = IntPtr.Zero;
        Guid iidItem = IID_IGraphicsCaptureItem;
        var cfm = GetFn<CreateForMonitorFn>(factory, 4);
        hr = cfm(factory, monitor, ref iidItem, out itemPtr);
        Release(factory);
        if (hr != S_OK || itemPtr == IntPtr.Zero) { Log("ERROR wgc_create_for_monitor hr=" + Hr(hr) + " monitor=" + monitor); Cleanup(); return 2; }
        object itemObj = Marshal.GetObjectForIUnknown(itemPtr);
        Release(itemPtr);
        item = itemObj as GraphicsCaptureItem;
        if (item == null) { Log("ERROR wgc_item_cast_failed"); Cleanup(); return 2; }
        SizeInt32 sz;
        try { sz = item.Size; } catch (Exception e) { Log("ERROR wgc_item_size " + e.Message); Cleanup(); return 2; }
        srcW = sz.Width; srcH = sz.Height;
        if (srcW <= 0 || srcH <= 0) { Log("ERROR wgc_bad_item_size " + srcW + "x" + srcH); Cleanup(); return 2; }
        int outW = outWidthArg > 0 ? outWidthArg : srcW;
        int outH = outHeightArg > 0 ? outHeightArg : srcH;
        width = Math.Max(2, outW & ~1);
        height = Math.Max(2, outH & ~1);
        stride = width; // NV12 Y row stride in tightly packed shared memory
        frameBytes = width * height * 3 / 2;
        slotSize = ((frameBytes + 63) / 64) * 64;
        totalSize = HeaderSize + (long)slotSize * SlotCount;

        // 3) GPU VideoProcessor: BGRA capture texture -> scaled NV12 output texture + NV12 staging texture
        if (!InitVideoProcessor(out hr)) { Log("ERROR wgc_vp_init hr=" + Hr(hr)); Cleanup(); return 2; }

        // 4) shared memory: publish directly from the mapped staging row into the mapped ring (no intermediate 8MB copies)
        try {
            mmf = MemoryMappedFile.CreateOrOpen(mapName, totalSize);
            view = mmf.CreateViewAccessor(0, totalSize);
            mapBase = AcquireMappedBase(view);
            mapAcquired = true;
        } catch (Exception ex) { Log("ERROR shm_failed " + ex.Message); Cleanup(); return 2; }
        repeatBuf = Marshal.AllocHGlobal(frameBytes);
        WriteHeaderInit();

        // 5) auto-reset frame event: Java waits on this instead of polling with parkNanos (Windows timer granularity)
        eventName = mapName + "_evt";
        frameEvent = CreateEventW(IntPtr.Zero, false, false, eventName);
        bridgeEvent = CreateEventW(IntPtr.Zero, false, false, eventName + "_bridge");
        if (frameEvent == IntPtr.Zero) Log("WARN wgc_create_event err=" + Marshal.GetLastWin32Error()); else Log("EVENT " + eventName);

        if (!StartSession(out hr)) { Log("ERROR wgc_start_session hr=" + Hr(hr)); Cleanup(); return 2; }
        Log("READY " + mapName + " " + width + " " + height + " " + SlotCount + " " + slotSize + " 0 0");
        resolution = srcW + "x" + srcH + "->" + width + "x" + height + " nv12 wgc cursor_off=" + cursorOff + " border_off=" + borderOff;
        Log("WGC item=" + item.DisplayName + " size=" + width + "x" + height + " cursor_off=" + cursorOff + " border_off=" + borderOff);

        long hardDeadline = seconds > 0 ? sw.ElapsedTicks + seconds * Stopwatch.Frequency : long.MaxValue;
        statStart = sw.ElapsedTicks;
        int exitCode = 0;
        while (seconds <= 0 || sw.ElapsedTicks < hardDeadline) {
            Direct3D11CaptureFrame frame = Interlocked.Exchange(ref pendingFrame, null);
            if (frame == null) {
                frameSignal.WaitOne(2); // fine idle cadence so target 60/120 repeat beats are not quantized to 10ms
                frame = Interlocked.Exchange(ref pendingFrame, null);
            }
            if (handlerErrors >= 3) {
                if (!ReinitSession()) { Log("ERROR wgc_reinit_failed"); exitCode = 3; break; }
                handlerErrors = 0;
            }
            if (frame != null) {
                // Early pacing: skip whole capture/copy for frames that arrive inside the target period. With the
                // newest-frame queue this is cheap and leaves the worker CPU budget for 120 publish/s.
                long nowPace = Stopwatch.GetTimestamp();
                if (targetFps > 0 && nextAcceptTicks != 0 && nowPace < nextAcceptTicks) {
                    winSkipped++; totalSkipped++;
                } else {
                    ProcessFrame(frame);
                }
                try { frame.Dispose(); } catch { }
                if (frameExitCode != 0) { exitCode = frameExitCode; break; }
            } else {
                winNulls++; totalNulls++; // worker idle tick (not a WGC TryGetNextFrame miss)
                KeepaliveTick();
            }

            long nowTicks = sw.ElapsedTicks;
            if (nowTicks - statStart >= 2 * Stopwatch.Frequency) {
                if (parentPid > 0) {
                    try { Process.GetProcessById(parentPid); }
                    catch { Log("PARENT_GONE"); break; }
                }
                double secs = (nowTicks - statStart) / (double)Stopwatch.Frequency;
                double fps = winFrames / secs;
                double capAvg = winFrames > 0 ? winCaptureMs / winFrames : 0;
                double pubAvg = winFrames > 0 ? winPublishMs / winFrames : 0;
                double acqAvg = winFrames > 0 ? winAcquireMs / winFrames : 0;
                double bltAvg = winFrames > 0 ? winBltMs / winFrames : 0;
                long ev = Interlocked.Read(ref statEvents), ar = Interlocked.Read(ref statArrived);
                Log(string.Format(System.Globalization.CultureInfo.InvariantCulture,
                    "STATS fps={0:F1} frames={1} skipped={2} duplicates={3} nulls={4} reinit={5} capture_ms={6:F2} acquire_ms={12:F2} blt_ms={13:F2} publish_ms={7:F2} events={8} arrived={9} repeat={14} target={15} size={10} {11}",
                    fps, totalFrames, totalSkipped, totalDuplicates, totalNulls, totalReinit, capAvg, pubAvg,
                    ev - lastStatEvents, ar - lastStatArrived, width + "x" + height, resolution, acqAvg, bltAvg, winRepeats, targetFps));
                lastStatEvents = ev; lastStatArrived = ar;
                statStart = nowTicks;
                winFrames = 0; winSkipped = 0; winDuplicates = 0; winNulls = 0; winReinit = 0;
                winCaptureMs = 0; winPublishMs = 0; winAcquireMs = 0; winBltMs = 0; winRepeats = 0;
            }
        }
        double totalSecs = sw.ElapsedTicks / (double)Stopwatch.Frequency;
        Log(string.Format(System.Globalization.CultureInfo.InvariantCulture,
            "DONE frames={0} skipped={1} duplicates={2} nulls={3} reinit={4} events={11} arrived={12} seconds={5:F1} avg_fps={6:F1} avg_capture_ms={7:F2} avg_publish_ms={8:F2} size={9} {10}",
            totalFrames, totalSkipped, totalDuplicates, totalNulls, totalReinit, totalSecs, totalFrames / Math.Max(0.001, totalSecs),
            totalFrames > 0 ? totalCaptureMs / totalFrames : 0, totalFrames > 0 ? totalPublishMs / totalFrames : 0,
            width + "x" + height, resolution, Interlocked.Read(ref statEvents), Interlocked.Read(ref statArrived)));
        Cleanup();
        return exitCode != 0 ? exitCode : (totalFrames > 0 ? 0 : 2);
    }

    void OnFrameArrived(Direct3D11CaptureFramePool sender, object args) {
        Interlocked.Increment(ref statEvents);
        try {
            // Drain the pool promptly (recycle buffers) and keep only the newest frame; older pending frames are disposed.
            for (int n = 0; n < 64; n++) {
                Direct3D11CaptureFrame nf = sender.TryGetNextFrame();
                if (nf == null) break;
                Direct3D11CaptureFrame old = Interlocked.Exchange(ref pendingFrame, nf);
                if (old != null) { try { old.Dispose(); } catch { } }
                Interlocked.Increment(ref statArrived);
            }
        } catch (Exception ex) {
            handlerErrors++;
            Log("WARN wgc_frame_arrived " + ex.Message);
        }
        frameSignal.Set();
    }

    // Lightweight content-change signature on the NV12 staging image (192 Y samples + 64 UV samples), no full-frame memcmp.
    static uint FrameSignatureNV12(IntPtr pData, uint pitch, int w, int h) {
        uint hash = 2166136261u;
        IntPtr uv = IntPtr.Add(pData, (int)((long)pitch * h));
        for (int i = 0; i < 256; i++) {
            if (i < 192) {
                int y = (int)((long)i * h / 192);
                int x = (int)(((long)i * 9973 + (i & 7) * 131) % Math.Max(1, w - 4)) & ~3;
                int v = Marshal.ReadInt32(IntPtr.Add(pData, y * (int)pitch + x));
                hash ^= (uint)v; hash *= 16777619u; hash ^= (uint)(y * 131 + x);
            } else {
                int j = i - 192, uvH = Math.Max(1, h / 2);
                int y = j * uvH / 64;
                int x = (int)(((long)j * 7919 + 17) % Math.Max(1, w - 4)) & ~3;
                int v = Marshal.ReadInt32(IntPtr.Add(uv, y * (int)pitch + x));
                hash ^= (uint)v; hash *= 16777619u; hash ^= (uint)(0x5A5A0000 + y * 131 + x);
            }
        }
        return hash;
    }

    unsafe void PublishFromMappedNV12(MappedSubresource mapped) {
        int slot = nextSlot;
        nextSlot = (nextSlot + 1) % SlotCount;
        long off = HeaderSize + (long)slot * slotSize;
        IntPtr dst = IntPtr.Add(mapBase, (int)off);
        int ySize = width * height;
        int cw = width / 2, ch = height / 2, cs = cw * ch;
        // Y plane: bulk copy (rows if staging pitch has padding).
        if (mapped.RowPitch == (uint)width) {
            CopyMemory(dst, mapped.pData, new UIntPtr((uint)ySize));
        } else {
            for (int y = 0; y < height; y++)
                CopyMemory(IntPtr.Add(dst, y * width), IntPtr.Add(mapped.pData, (int)(y * (long)mapped.RowPitch)), new UIntPtr((uint)width));
        }
        // UV interleaved (NV12 staging) -> planar U and V in the shared-memory slot. Unsafe byte loop in C#:
        // 518k chroma pixels at 1080p, ~0.3-0.6ms (previously Java did this per-pixel split).
        byte* uvBase = (byte*)mapped.pData + (long)mapped.RowPitch * height;
        byte* uDst = (byte*)IntPtr.Add(dst, ySize);
        byte* vDst = (byte*)IntPtr.Add(dst, ySize + cs);
        int uvRow = (int)mapped.RowPitch;
        for (int y = 0; y < ch; y++) {
            byte* srow = uvBase + (long)y * uvRow;
            byte* urow = uDst + (long)y * cw;
            byte* vrow = vDst + (long)y * cw;
            for (int x = 0; x < cw; x++) {
                urow[x] = srow[x * 2];
                vrow[x] = srow[x * 2 + 1];
            }
        }
        Thread.MemoryBarrier();
        view.Write(32L, slot);
        seq++;
        view.Write(24L, seq);
        framesWritten++;
        Thread.MemoryBarrier();
        view.Write(36L, (int)framesWritten);
        if (frameEvent != IntPtr.Zero) SetEvent(frameEvent);
        if (bridgeEvent != IntPtr.Zero) SetEvent(bridgeEvent);
    }

    void KeepaliveTick() {
        if (!hasLastFrame) return;
        long now = Stopwatch.GetTimestamp();
        // Idle path (no new WGC frame): this is where a static screen actually lives. The old code hard-coded a
        // 1s keepalive here, so the 120s grace never applied when WGC stopped delivering frames. Use lastChangeTicks
        // and repeat the last staging frame at the CURRENT target fps during grace, then 1s keepalive.
        if (lastChangeTicks == 0) lastChangeTicks = now;
        long staticTicks = now - lastChangeTicks;
        bool within = staticGraceMs > 0 && staticTicks < (long)staticGraceMs * Stopwatch.Frequency / 1000L;
        int keepFps = staticKeepFpsCap < 0 ? 0 : (staticKeepFpsCap == 0 ? (targetFps > 0 ? targetFps : 30) : Math.Min(targetFps > 0 ? targetFps : 30, staticKeepFpsCap));
        long need = within ? (keepFps > 0 ? Stopwatch.Frequency / keepFps : Stopwatch.Frequency) : Stopwatch.Frequency;
        if (now - lastPublishTicks < need) return;
        if (staticGraceMs == 0) { /* explicit immediate 1fps keepalive */ }
        if (!graceLogged && within && staticTicks >= Stopwatch.Frequency / 2) {
            graceLogged = true;
            Log("STATIC " + String.Format(System.Globalization.CultureInfo.InvariantCulture, "{0:F1}", staticTicks / (double)Stopwatch.Frequency)
                + "s, keep " + keepFps + "fps (target=" + targetFps + ", grace " + (staticGraceMs / 1000) + "s)");
        }
        if (!slowLogged && !within && staticTicks >= Stopwatch.Frequency) {
            slowLogged = true;
            Log("STATIC > " + (staticGraceMs / 1000) + "s, drop to 1fps keepalive");
        }
        try {
            if (repeatBuf == IntPtr.Zero) return;
            // P0: static repeats come from a CPU copy of the last I420 frame. No vpMap/vpUnmap of the D3D staging
            // texture here (1.4.8-1.5.5 mapped/desmapped 3MB at up to 120Hz on idle, suspected of freezing DWM/GPU).
            long p0 = Stopwatch.GetTimestamp();
            int slot = nextSlot;
            nextSlot = (nextSlot + 1) % SlotCount;
            long off = HeaderSize + (long)slot * slotSize;
            CopyMemory(IntPtr.Add(mapBase, (int)off), repeatBuf, new UIntPtr((uint)frameBytes));
            Thread.MemoryBarrier();
            view.Write(32L, slot);
            seq++;
            view.Write(24L, seq);
            framesWritten++;
            Thread.MemoryBarrier();
            view.Write(36L, (int)framesWritten);
            if (frameEvent != IntPtr.Zero) SetEvent(frameEvent);
            if (bridgeEvent != IntPtr.Zero) SetEvent(bridgeEvent);
            long p1 = Stopwatch.GetTimestamp();
            double pubMs = (p1 - p0) * 1000.0 / Stopwatch.Frequency;
            winPublishMs += pubMs; totalPublishMs += pubMs;
            lastPublishTicks = p1;
            winRepeats++; totalRepeats++;
        } catch { }
    }

    void ProcessFrame(Direct3D11CaptureFrame frame) {
        try {
            SizeInt32 fs = frame.ContentSize;
            if (fs.Width != srcW || fs.Height != srcH) {
                Log("ERROR resolution_changed src " + srcW + "x" + srcH + " -> " + fs.Width + "x" + fs.Height);
                frameExitCode = 3;
                return;
            }
            long t0 = Stopwatch.GetTimestamp();
            IDirect3DSurface surface = frame.Surface;
            IntPtr unk = Marshal.GetIUnknownForObject(surface);
            IntPtr accessPtr = IntPtr.Zero;
            Guid iidAccess = IID_IDirect3DDxgiInterfaceAccess;
            int qhr = Marshal.QueryInterface(unk, ref iidAccess, out accessPtr);
            Marshal.Release(unk);
            if (qhr != S_OK || accessPtr == IntPtr.Zero) { Log("WARN wgc_qid_access hr=" + Hr(qhr)); return; }
            Guid iidTex = IID_ID3D11Texture2D;
            IntPtr tex = IntPtr.Zero;
            var gif = GetFn<GetInterfaceFn>(accessPtr, 3);
            int ghr = gif(accessPtr, ref iidTex, out tex);
            Release(accessPtr);
            if (ghr != S_OK || tex == IntPtr.Zero) { Log("WARN wgc_get_texture hr=" + Hr(ghr)); return; }
            vpCopyResource(context, bgraTex, tex);
            Release(tex);
            long t1 = Stopwatch.GetTimestamp();

            VPStream stream = new VPStream();
            stream.Enable = 1;
            stream.pInputSurface = bgraInputView;
            int bhr = vpBlt(videoContext, vp, nv12OutView, 0, 1, ref stream);
            if (bhr != S_OK) { Log("WARN wgc_vp_blt hr=" + Hr(bhr)); return; }
            vpCopyResource(context, nv12Staging, nv12OutTex);
            MappedSubresource mapped;
            int mhr = vpMap(context, nv12Staging, 0, D3D11_MAP_READ, 0, out mapped);
            if (mhr != S_OK) { Log("WARN wgc_vp_map hr=" + Hr(mhr)); return; }
            long t2 = Stopwatch.GetTimestamp();
            double acqMs = (t1 - t0) * 1000.0 / Stopwatch.Frequency;
            double bltMs = (t2 - t1) * 1000.0 / Stopwatch.Frequency;
            double capMs = (t2 - t0) * 1000.0 / Stopwatch.Frequency;
            try {
                uint sig = FrameSignatureNV12(mapped.pData, mapped.RowPitch, width, height);
                bool changed = !hasSig || sig != prevSig;
                if (changed) {
                    staticStartTicks = 0;
                    lastChangeTicks = Stopwatch.GetTimestamp();
                    if (slowLogged || graceLogged) {
                        Log("STATIC change -> restore target fps (grace " + (staticGraceMs / 1000) + "s)");
                        slowLogged = false; graceLogged = false;
                    }
                    long p0 = Stopwatch.GetTimestamp();
                    int pubSlot = nextSlot;
                    PublishFromMappedNV12(mapped);
                    // Keep a CPU copy of the last published I420 frame for static repeats (never map GPU textures again).
                    CopyMemory(repeatBuf, IntPtr.Add(mapBase, (int)(HeaderSize + (long)pubSlot * slotSize)), new UIntPtr((uint)frameBytes));
                    long p1 = Stopwatch.GetTimestamp();
                    double pubMs = (p1 - p0) * 1000.0 / Stopwatch.Frequency;
                    prevSig = sig; hasSig = true; hasLastFrame = true;
                    lastPublishTicks = p1;
                    nextAcceptTicks = t0 + periodTicks;
                    winFrames++; totalFrames++;
                    winCaptureMs += capMs; totalCaptureMs += capMs;
                    winAcquireMs += acqMs; totalAcquireMs += acqMs;
                    winBltMs += bltMs; totalBltMs += bltMs;
                    winPublishMs += pubMs; totalPublishMs += pubMs;
                } else {
                    winDuplicates++; totalDuplicates++;
                    if (staticStartTicks == 0) staticStartTicks = t2;
                    long staticTicks = t2 - staticStartTicks;
                    bool within = staticGraceMs > 0 && staticTicks < (long)staticGraceMs * Stopwatch.Frequency / 1000L;
                    int keepFps = staticKeepFpsCap < 0 ? 0 : (staticKeepFpsCap == 0 ? (targetFps > 0 ? targetFps : 30) : Math.Min(targetFps > 0 ? targetFps : 30, staticKeepFpsCap));
                    if (!changed) {
                        if (!graceLogged && within && staticTicks >= Stopwatch.Frequency) {
                            graceLogged = true;
                            Log("STATIC " + (staticTicks / Stopwatch.Frequency) + "s, keep " + keepFps + "fps (target=" + targetFps + ", grace " + (staticGraceMs / 1000) + "s)");
                        }
                        if (!slowLogged && !within && staticTicks >= Stopwatch.Frequency) {
                            slowLogged = true;
                            Log("STATIC > " + (staticGraceMs / 1000) + "s, drop to 1fps keepalive");
                        }
                    }
                    long since = t2 - lastPublishTicks;
                    // 0=follow target fps, >0=cap, <0=old 1fps keepalive
                    long need = within ? (keepFps > 0 ? Stopwatch.Frequency / keepFps : Stopwatch.Frequency) : Stopwatch.Frequency;
                    if (hasLastFrame && since >= need) {
                        long p0 = Stopwatch.GetTimestamp();
                        int dupSlot = nextSlot;
                        PublishFromMappedNV12(mapped);
                        CopyMemory(repeatBuf, IntPtr.Add(mapBase, (int)(HeaderSize + (long)dupSlot * slotSize)), new UIntPtr((uint)frameBytes));
                        long p1 = Stopwatch.GetTimestamp();
                        double pubMs = (p1 - p0) * 1000.0 / Stopwatch.Frequency;
                        winPublishMs += pubMs; totalPublishMs += pubMs;
                        lastPublishTicks = p1;
                        if (!changed) { winRepeats++; totalRepeats++; }
                    }
                }
            } finally {
                vpUnmap(context, nv12Staging, 0);
            }
        } catch (Exception ex) {
            handlerErrors++;
            Log("WARN wgc_process_frame " + ex.Message);
        }
    }

    bool InitVideoProcessor(out int err) {
        err = 0;
        try {
            var qidev = GetFn<QueryInterfaceFn>(device, 0);
            Guid iidvd = IID_ID3D11VideoDevice;
            int hr = qidev(device, ref iidvd, out videoDevice);
            if (hr != S_OK || videoDevice == IntPtr.Zero) { err = hr; Log("WARN vp_qid_device hr=" + Hr(hr)); return false; }
            var qictx = GetFn<QueryInterfaceFn>(context, 0);
            Guid iidvc = IID_ID3D11VideoContext;
            hr = qictx(context, ref iidvc, out videoContext);
            if (hr != S_OK || videoContext == IntPtr.Zero) { err = hr; Log("WARN vp_qid_context hr=" + Hr(hr)); return false; }

            var createTex = GetFn<CreateTexture2DFn>(device, 5);
            Texture2DDesc od = new Texture2DDesc();
            od.Width = (uint)width; od.Height = (uint)height; od.MipLevels = 1; od.ArraySize = 1;
            od.Format = DXGI_FORMAT_NV12; od.SampleCount = 1; od.SampleQuality = 0;
            od.Usage = 0; od.BindFlags = D3D11_BIND_RENDER_TARGET; od.CPUAccessFlags = 0; od.MiscFlags = 0;
            hr = createTex(device, ref od, IntPtr.Zero, out nv12OutTex);
            if (hr != S_OK || nv12OutTex == IntPtr.Zero) { err = hr; Log("WARN vp_output_tex hr=" + Hr(hr)); return false; }
            Texture2DDesc sd = od;
            sd.Usage = D3D11_USAGE_STAGING; sd.BindFlags = 0; sd.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
            hr = createTex(device, ref sd, IntPtr.Zero, out nv12Staging);
            if (hr != S_OK || nv12Staging == IntPtr.Zero) { err = hr; Log("WARN vp_staging_tex hr=" + Hr(hr)); return false; }
            // Regular intermediate BGRA texture: WGC frame textures are shared-texture backed and are not accepted
            // directly as VideoProcessor input views on this driver, so copy GPU->GPU into our own texture.
            Texture2DDesc bd = new Texture2DDesc();
            bd.Width = (uint)srcW; bd.Height = (uint)srcH; bd.MipLevels = 1; bd.ArraySize = 1;
            bd.Format = DXGI_FORMAT_B8G8R8A8_UNORM; bd.SampleCount = 1; bd.SampleQuality = 0;
            bd.Usage = 0; bd.BindFlags = D3D11_BIND_RENDER_TARGET | 0x8 /* SHADER_RESOURCE */; bd.CPUAccessFlags = 0; bd.MiscFlags = 0;
            hr = createTex(device, ref bd, IntPtr.Zero, out bgraTex);
            if (hr != S_OK || bgraTex == IntPtr.Zero) { err = hr; Log("WARN vp_bgra_tex hr=" + Hr(hr)); return false; }
            VPContentDesc cd = new VPContentDesc();
            cd.InputFrameFormat = 0; cd.InNum = 60; cd.InDen = 1;
            cd.InputWidth = (uint)srcW; cd.InputHeight = (uint)srcH;
            cd.OutNum = 60; cd.OutDen = 1; cd.OutputWidth = (uint)width; cd.OutputHeight = (uint)height; cd.Usage = 0;
            var createEnum = GetFn<CreateVPEnumFn>(videoDevice, 10);
            hr = createEnum(videoDevice, ref cd, out vpEnum);
            if (hr != S_OK || vpEnum == IntPtr.Zero) { err = hr; Log("WARN vp_enum hr=" + Hr(hr)); return false; }
            var chk = GetFn<CheckVPFormatFn>(vpEnum, 8);
            uint fin = 0, fout = 0;
            int hr1 = chk(vpEnum, DXGI_FORMAT_B8G8R8A8_UNORM, out fin);
            int hr2 = chk(vpEnum, DXGI_FORMAT_NV12, out fout);
            Log("WGC VP formats bgra=" + Hr(hr1) + "/0x" + fin.ToString("X") + " nv12=" + Hr(hr2) + "/0x" + fout.ToString("X"));
            if ((fin & 1) == 0 || (fout & 2) == 0) { Log("ERROR wgc_vp_format_unsupported"); err = -1; return false; }

            // One persistent input view on our own bgraTex (the WGC frame is copied into it each time).
            vpCreateInputView = GetFn<CreateVPInputViewFn>(videoDevice, 8);
            VPInputViewDesc ivd0 = new VPInputViewDesc();
            ivd0.ViewDimension = 1; ivd0.MipSlice = 0; ivd0.ArraySlice = 0;
            hr = vpCreateInputView(videoDevice, bgraTex, vpEnum, ref ivd0, out bgraInputView);
            if (hr != S_OK || bgraInputView == IntPtr.Zero) { err = hr; Log("WARN vp_input_view_init hr=" + Hr(hr)); return false; }

            var createVP = GetFn<CreateVPFn>(videoDevice, 4);
            hr = createVP(videoDevice, vpEnum, 0, out vp);
            if (hr != S_OK || vp == IntPtr.Zero) { err = hr; Log("WARN vp_create hr=" + Hr(hr)); return false; }
            VPOutputViewDesc ovd = new VPOutputViewDesc();
            ovd.ViewDimension = 1; // D3D11_VPOV_DIMENSION_TEXTURE2D
            ovd.MipSlice = 0;
            var createOut = GetFn<CreateVPOutputViewFn>(videoDevice, 9);
            hr = createOut(videoDevice, nv12OutTex, vpEnum, ref ovd, out nv12OutView);
            if (hr != S_OK || nv12OutView == IntPtr.Zero) { err = hr; Log("WARN vp_output_view hr=" + Hr(hr)); return false; }

            var setFmt = GetFn<VPSetFrameFormatFn>(videoContext, 27);
            setFmt(videoContext, vp, 0, 0); // progressive
            var setInCs = GetFn<VPSetColorSpaceFn>(videoContext, 28);
            VPColorSpace inCs = new VPColorSpace(); inCs.Value = 0; // RGB full range
            setInCs(videoContext, vp, 0, ref inCs);
            var setOutCs = GetFn<VPSetOutputColorSpaceFn>(videoContext, 15);
            VPColorSpace outCs = new VPColorSpace(); outCs.Value = 0x10; // BT.601, nominal range 16-235
            setOutCs(videoContext, vp, ref outCs);
            var setSrc = GetFn<VPSetRectFn>(videoContext, 30);
            VPRect sr = new VPRect(); sr.Left = 0; sr.Top = 0; sr.Right = srcW; sr.Bottom = srcH;
            setSrc(videoContext, vp, 0, 1, ref sr);
            var setDst = GetFn<VPSetRectFn>(videoContext, 31);
            VPRect dr = new VPRect(); dr.Left = 0; dr.Top = 0; dr.Right = width; dr.Bottom = height;
            setDst(videoContext, vp, 0, 1, ref dr);

            vpBlt = GetFn<VPBltFn>(videoContext, 53);
            vpMap = GetFn<MapFn>(context, 14);
            vpUnmap = GetFn<UnmapFn>(context, 15);
            vpCopyResource = GetFn<CopyResourceFn>(context, 47);
            nv12Mode = true;
            Log("WGC VP ready src=" + srcW + "x" + srcH + " out=" + width + "x" + height + " nv12_frameBytes=" + frameBytes);
            return true;
        } catch (Exception ex) {
            Log("WARN vp_exception " + ex.Message);
            return false;
        }
    }

    bool StartSession(out int hr) {
        hr = 0;
        try {
            SizeInt32 sz = new SizeInt32();
            sz.Width = srcW; sz.Height = srcH;
            pool = Direct3D11CaptureFramePool.CreateFreeThreaded(direct3DDevice, DirectXPixelFormat.B8G8R8A8UIntNormalized, 4, sz);
            pool.FrameArrived += OnFrameArrived; // free-threaded pool: event arrives on a WinRT worker thread
            session = pool.CreateCaptureSession(item);
            try { session.IsCursorCaptureEnabled = false; cursorOff = true; } catch (Exception e) { cursorOff = false; Log("WARN wgc_cursor_prop " + e.Message); }
            try { session.IsBorderRequired = false; borderOff = true; } catch (Exception e) { borderOff = false; Log("WARN wgc_border_prop " + e.Message); }
            try {
                TimeSpan oldMin = session.MinUpdateInterval;
                session.MinUpdateInterval = TimeSpan.Zero;
                Log("WGC MinUpdateInterval=" + oldMin.TotalMilliseconds + "ms -> " + session.MinUpdateInterval.TotalMilliseconds + "ms");
            } catch (Exception e) { Log("WARN wgc_min_update_interval " + e.Message); }
            session.StartCapture();
            return true;
        } catch (Exception e) {
            Log("WARN wgc_start_session_exception " + e.Message);
            hr = -1;
            return false;
        }
    }

    bool ReinitSession() {
        winReinit++; totalReinit++;
        try { if (pool != null) pool.FrameArrived -= OnFrameArrived; } catch { }
        try { if (session != null) session.Dispose(); } catch { }
        try { if (pool != null) pool.Dispose(); } catch { }
        Direct3D11CaptureFrame old = Interlocked.Exchange(ref pendingFrame, null);
        if (old != null) { try { old.Dispose(); } catch { } }
        hasSig = false; hasLastFrame = false; nextAcceptTicks = 0;
        session = null; pool = null;
        Thread.Sleep(150);
        int hr;
        if (!StartSession(out hr)) return false;
        nextAcceptTicks = 0;
        Log("REINIT wgc_session ok cursor_off=" + cursorOff + " border_off=" + borderOff);
        return true;
    }

    void WriteHeaderInit() {
        view.Write(0L, 0);
        view.Write(4L, 3); // version 3 = I420 shared memory (Y, U, V planes)
        view.Write(8L, width);
        view.Write(12L, height);
        view.Write(16L, stride);
        view.Write(20L, SlotCount);
        view.Write(24L, 0L);
        view.Write(32L, 0);
        view.Write(36L, 0);
        view.Write(40L, 1);
        view.Write(44L, 0);
        view.Write(48L, 0);
        view.Write(52L, 0);
        view.Write(56L, 2); // format: 2 = I420 planar (Y then U then V)
        view.Write(60L, 0);
        Thread.MemoryBarrier();
        view.Write(0L, Magic);
        Thread.MemoryBarrier();
    }

    static unsafe IntPtr AcquireMappedBase(MemoryMappedViewAccessor v) {
        byte* p = null;
        v.SafeMemoryMappedViewHandle.AcquirePointer(ref p);
        return (IntPtr)(p + v.PointerOffset);
    }
    static unsafe void ReleaseMappedBase(MemoryMappedViewAccessor v) {
        try { if (v != null) v.SafeMemoryMappedViewHandle.ReleasePointer(); } catch { }
    }

    void Publish(IntPtr src) {
        int slot = nextSlot;
        nextSlot = (nextSlot + 1) % SlotCount;
        long off = HeaderSize + (long)slot * slotSize;
        // direct memcpy from the unmanaged frame buffer into the mapped shared-memory slot
        CopyMemory(IntPtr.Add(mapBase, (int)off), src, new UIntPtr((uint)frameBytes));
        Thread.MemoryBarrier();
        view.Write(32L, slot);
        seq++;
        view.Write(24L, seq);
        framesWritten++;
        Thread.MemoryBarrier();
        view.Write(36L, (int)framesWritten);
    }

    void Cleanup() {
        try { if (pool != null) pool.FrameArrived -= OnFrameArrived; } catch { }
        try { if (session != null) session.Dispose(); } catch { }
        try { if (pool != null) pool.Dispose(); } catch { }
        Direct3D11CaptureFrame old = Interlocked.Exchange(ref pendingFrame, null);
        if (old != null) { try { old.Dispose(); } catch { } }
        try { item = null; } catch { }
        if (mapAcquired) { ReleaseMappedBase(view); mapAcquired = false; }
        try { if (view != null) view.Dispose(); } catch { }
        try { if (mmf != null) mmf.Dispose(); } catch { }
        if (frameEvent != IntPtr.Zero) { try { CloseHandle(frameEvent); } catch { } frameEvent = IntPtr.Zero; }
        if (bridgeEvent != IntPtr.Zero) { try { CloseHandle(bridgeEvent); } catch { } bridgeEvent = IntPtr.Zero; }
        Release(bgraInputView); Release(nv12OutView); Release(vp); Release(vpEnum); Release(nv12Staging); Release(nv12OutTex); Release(bgraTex);
        Release(videoContext); Release(videoDevice);
        bgraInputView = nv12OutView = vp = vpEnum = nv12Staging = nv12OutTex = bgraTex = videoContext = videoDevice = IntPtr.Zero;
        Release(stagingTex); Release(context); Release(dxgiDevice); Release(device);
        stagingTex = context = dxgiDevice = device = IntPtr.Zero;
        if (repeatBuf != IntPtr.Zero) { try { Marshal.FreeHGlobal(repeatBuf); } catch { } repeatBuf = IntPtr.Zero; }
        view = null; mmf = null; mapBase = IntPtr.Zero;
        try { IDisposable d = direct3DDevice as IDisposable; if (d != null) d.Dispose(); } catch { }
        direct3DDevice = null;
    }
}
