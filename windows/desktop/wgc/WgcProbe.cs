using System;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Threading;
using Windows.Graphics;
using Windows.Graphics.Capture;
using Windows.Graphics.DirectX;
using Windows.Graphics.DirectX.Direct3D11;

class WgcProbe {
    [DllImport("user32.dll")] static extern bool SetProcessDpiAwarenessContext(IntPtr value);
    [DllImport("user32.dll")] static extern bool SetProcessDPIAware();
    [DllImport("user32.dll")] static extern IntPtr MonitorFromPoint(POINT pt, uint flags);
    [DllImport("user32.dll")] static extern int GetSystemMetrics(int idx);
    [DllImport("d3d11.dll")] static extern int D3D11CreateDevice(IntPtr adapter, int driverType, IntPtr software, uint flags, IntPtr levels, uint levelCount, uint sdkVersion, out IntPtr device, out int featureLevel, out IntPtr context);
    [DllImport("d3d11.dll")] static extern int CreateDirect3D11DeviceFromDXGIDevice(IntPtr dxgiDevice, out IntPtr graphicsDevice);
    [DllImport("combase.dll")] static extern int RoGetActivationFactory(IntPtr classId, ref Guid iid, out IntPtr factory);
    [DllImport("api-ms-win-core-winrt-string-l1-1-0.dll", CharSet = CharSet.Unicode)] static extern int WindowsCreateString(string src, uint len, out IntPtr hstr);
    [DllImport("api-ms-win-core-winrt-string-l1-1-0.dll")] static extern int WindowsDeleteString(IntPtr hstr);
    [StructLayout(LayoutKind.Sequential)] struct POINT { public int X, Y; }
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int QueryInterfaceFn(IntPtr self, ref Guid iid, out IntPtr ppv);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateForMonitorFn(IntPtr self, IntPtr monitor, ref Guid iid, out IntPtr item);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetInterfaceFn(IntPtr self, ref Guid iid, out IntPtr ppv);
    static T GetFn<T>(IntPtr obj, int slot) where T : class {
        IntPtr vtbl = Marshal.ReadIntPtr(obj);
        IntPtr fn = Marshal.ReadIntPtr(vtbl, slot * IntPtr.Size);
        return (T)(object)Marshal.GetDelegateForFunctionPointer(fn, typeof(T));
    }
    static int Main() {
        try { if (!SetProcessDpiAwarenessContext(new IntPtr(-4))) SetProcessDPIAware(); } catch { }
        Console.WriteLine("WGC supported=" + GraphicsCaptureSession.IsSupported() + " screen=" + GetSystemMetrics(0) + "x" + GetSystemMetrics(1));
        IntPtr dev = IntPtr.Zero, ctx = IntPtr.Zero; int fl = 0;
        int hr = D3D11CreateDevice(IntPtr.Zero, 1, IntPtr.Zero, 0x20, IntPtr.Zero, 0, 7, out dev, out fl, out ctx);
        Console.WriteLine("D3D11CreateDevice hr=0x" + hr.ToString("X8") + " fl=0x" + fl.ToString("X"));
        if (hr != 0) return 1;
        Guid igd = new Guid("54ec77fa-1377-44e6-8c32-88fd5f44c84c");
        IntPtr dxgiDev = IntPtr.Zero;
        var qidev = GetFn<QueryInterfaceFn>(dev, 0);
        hr = qidev(dev, ref igd, out dxgiDev);
        Console.WriteLine("QI IDXGIDevice hr=0x" + hr.ToString("X8") + " ptr=" + dxgiDev);
        IntPtr winrtDevPtr = IntPtr.Zero;
        hr = CreateDirect3D11DeviceFromDXGIDevice(dxgiDev, out winrtDevPtr);
        Console.WriteLine("CreateDirect3D11DeviceFromDXGIDevice hr=0x" + hr.ToString("X8") + " ptr=" + winrtDevPtr);
        object devObj = Marshal.GetObjectForIUnknown(winrtDevPtr);
        IDirect3DDevice direct3DDevice = devObj as IDirect3DDevice;
        Console.WriteLine("cast IDirect3DDevice=" + (direct3DDevice != null) + " obj=" + (devObj == null ? "null" : devObj.GetType().FullName));
        if (direct3DDevice == null) return 2;

        IntPtr hstr; hr = WindowsCreateString("Windows.Graphics.Capture.GraphicsCaptureItem", 44, out hstr);
        Guid iidInterop = new Guid("3628E81B-3CAC-4C60-B7F4-23CE0E0C3356");
        IntPtr factory = IntPtr.Zero;
        hr = RoGetActivationFactory(hstr, ref iidInterop, out factory);
        Console.WriteLine("RoGetActivationFactory hr=0x" + hr.ToString("X8") + " factory=" + factory);
        IntPtr monitor = MonitorFromPoint(new POINT { X = 0, Y = 0 }, 1);
        Guid iidItem = new Guid("79c3f95b-31f7-4ec2-a464-632ef5d30760");
        IntPtr itemPtr = IntPtr.Zero;
        var cfm = GetFn<CreateForMonitorFn>(factory, 4);
        hr = cfm(factory, monitor, ref iidItem, out itemPtr);
        Console.WriteLine("CreateForMonitor hr=0x" + hr.ToString("X8") + " item=" + itemPtr + " monitor=" + monitor);
        if (hr != 0) return 3;
        object itemObj = Marshal.GetObjectForIUnknown(itemPtr);
        GraphicsCaptureItem item = itemObj as GraphicsCaptureItem;
        Console.WriteLine("cast GraphicsCaptureItem=" + (item != null) + " obj=" + (itemObj == null ? "null" : itemObj.GetType().FullName));
        if (item == null) return 4;
        var size = item.Size;
        Console.WriteLine("item.Size=" + size.Width + "x" + size.Height + " display=" + item.DisplayName);
        var pool = Direct3D11CaptureFramePool.CreateFreeThreaded(direct3DDevice, DirectXPixelFormat.B8G8R8A8UIntNormalized, 2, size);
        var session = pool.CreateCaptureSession(item);
        Console.WriteLine("session created");
        try { session.IsCursorCaptureEnabled = false; Console.WriteLine("cursor off ok"); } catch (Exception e) { Console.WriteLine("cursor prop err " + e.Message); }
        try { session.IsBorderRequired = false; Console.WriteLine("border off ok"); } catch (Exception e) { Console.WriteLine("border prop err " + e.Message); }
        session.StartCapture();
        Console.WriteLine("StartCapture done; polling...");
        var sw = Stopwatch.StartNew();
        int frames = 0, nulls = 0;
        IntPtr firstTex = IntPtr.Zero; int texSuccess = 0, qiAccess = -999, getIfaceHr = -999;
        while (sw.ElapsedMilliseconds < 3000) {
            var frame = pool.TryGetNextFrame();
            if (frame == null) { nulls++; Thread.Sleep(1); continue; }
            frames++;
            if (frames == 1) {
                Console.WriteLine("frame1 ContentSize=" + frame.ContentSize.Width + "x" + frame.ContentSize.Height + " time=" + frame.SystemRelativeTime);
                var surface = frame.Surface;
                IntPtr unk = Marshal.GetIUnknownForObject(surface);
                Guid iidAccess = new Guid("a9b3d012-3df2-4ee3-b8d1-8695f457d3c1");
                IntPtr accessPtr = IntPtr.Zero;
                int qhr = Marshal.QueryInterface(unk, ref iidAccess, out accessPtr);
                qiAccess = qhr;
                Console.WriteLine("QI IDirect3DDxgiInterfaceAccess hr=0x" + qhr.ToString("X8"));
                if (qhr == 0) {
                    Guid iidTex = new Guid("6f15aaf2-d208-4e89-9ab4-489535d34f9c");
                    var gif = GetFn<GetInterfaceFn>(accessPtr, 3);
                    getIfaceHr = gif(accessPtr, ref iidTex, out firstTex);
                    Console.WriteLine("GetInterface ID3D11Texture2D hr=0x" + getIfaceHr.ToString("X8") + " tex=" + firstTex);
                    if (getIfaceHr == 0 && firstTex != IntPtr.Zero) texSuccess = 1;
                    Marshal.Release(accessPtr);
                }
            }
            frame.Dispose();
        }
        Console.WriteLine("frames=" + frames + " nulls=" + nulls + " fps=" + (frames / 3.0).ToString("F1") + " qiAccess=0x" + qiAccess.ToString("X8") + " getIface=0x" + getIfaceHr.ToString("X8"));
        session.Dispose(); pool.Dispose();
        return frames > 0 && texSuccess == 1 ? 0 : 5;
    }
}
