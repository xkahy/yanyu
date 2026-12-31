// WGC -> D3D11 VideoProcessor (BGRA -> NV12 scale) -> Media Foundation hardware H.264 MFT (D3D11 texture input, zero copy)
// -> Annex-B access units.  Built by csc with WinRT projection (WinMetadata + System.Runtime.WindowsRuntime), same as WgcCapture.cs.
//
// Modes:
//   --out file.h264 --seconds 3 --fps 60 --width 1280 --height 720     (standalone validation: raw Annex-B file)
//   --name Local\XKRemoteZero_123 --seconds 0 --parent-pid 123         (AU ring in shared memory for Java encoderMode=zero)
// Both can be combined.  Logs go to stdout.
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.MemoryMappedFiles;
using System.Runtime.InteropServices;
using System.Threading;
using Windows.Graphics;
using Windows.Graphics.Capture;
using Windows.Graphics.DirectX;
using Windows.Graphics.DirectX.Direct3D11;

class WgcMftCapture {
    // ---------------- Win32 / WinRT interop (same as WgcCapture.cs) ----------------
    [DllImport("user32.dll")] static extern bool SetProcessDpiAwarenessContext(IntPtr value);
    [DllImport("user32.dll")] static extern bool SetProcessDPIAware();
    // ---- 1.7.1 GDI BitBlt fallback (screen off: WGC/DWM stops presenting to the physical display; the GDI desktop surface still updates) ----
    [DllImport("user32.dll")] static extern IntPtr GetDC(IntPtr hwnd);
    [DllImport("user32.dll")] static extern int ReleaseDC(IntPtr hwnd, IntPtr hdc);
    [DllImport("user32.dll")] static extern int GetSystemMetrics(int nIndex);
    [DllImport("gdi32.dll")] static extern IntPtr CreateCompatibleDC(IntPtr hdc);
    [DllImport("gdi32.dll")] static extern IntPtr SelectObject(IntPtr hdc, IntPtr obj);
    [DllImport("gdi32.dll")] static extern bool BitBlt(IntPtr hdc, int x, int y, int w, int h, IntPtr src, int sx, int sy, uint rop);
    [DllImport("gdi32.dll")] static extern bool DeleteObject(IntPtr obj);
    [DllImport("gdi32.dll")] static extern bool DeleteDC(IntPtr hdc);
    [DllImport("gdi32.dll")] static extern IntPtr CreateDIBSection(IntPtr hdc, ref BitmapInfoHeader pbmi, uint usage, out IntPtr bits, IntPtr section, uint offset);
    [StructLayout(LayoutKind.Sequential)]
    struct BitmapInfoHeader {
        public uint biSize; public int biWidth; public int biHeight; public ushort biPlanes, biBitCount;
        public uint biCompression, biSizeImage; public int biXPelsPerMeter, biYPelsPerMeter; public uint biClrUsed, biClrImportant;
    }
    [DllImport("user32.dll")] static extern IntPtr MonitorFromPoint(POINT pt, uint flags);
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
    [DllImport("kernel32.dll", EntryPoint = "RtlMoveMemory", SetLastError = false)] static extern void CopyMemory(IntPtr dest, IntPtr src, UIntPtr count);

    // ---------------- Media Foundation ----------------
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFStartup(uint version, uint flags);
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFShutdown();
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFCreateDXGIDeviceManager(out uint resetToken, out IntPtr manager);
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFCreateMediaType(out IntPtr pType);
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFCreateSample(out IntPtr pSample);
    [DllImport("mfplat.dll", ExactSpelling = true)] static extern int MFCreateMemoryBuffer(uint cbMaxLength, out IntPtr ppBuffer);
    [DllImport("mfplat.dll", ExactSpelling = true)]
    static extern int MFCreateDXGISurfaceBuffer(ref Guid riid, IntPtr punkSurface, uint uSubresourceIndex, int fBottomUpWhenLinear, out IntPtr ppBuffer);
    [DllImport("mfplat.dll", ExactSpelling = true)]
    static extern int MFTEnumEx(ref Guid category, uint flags, IntPtr pInputType, IntPtr pOutputType, out IntPtr pppMFTActivate, out uint pcMFTActivate);

    [StructLayout(LayoutKind.Sequential)] struct POINT { public int X, Y; }
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int QueryInterfaceFn(IntPtr self, ref Guid iid, out IntPtr ppv);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateForMonitorFn(IntPtr self, IntPtr monitor, ref Guid iid, out IntPtr item);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateForWindowFn(IntPtr self, IntPtr hwnd, ref Guid iid, out IntPtr item);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int EnumAdapters1Fn(IntPtr self, uint index, out IntPtr adapter);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int AdapterGetDesc1Fn(IntPtr self, IntPtr pDesc);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetAdapterFn(IntPtr self, out IntPtr adapter);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetInterfaceFn(IntPtr self, ref Guid iid, out IntPtr ppv);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateTexture2DFn(IntPtr self, ref Texture2DDesc desc, IntPtr initialData, out IntPtr tex);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int MapFn(IntPtr self, IntPtr resource, uint subresource, int mapType, uint mapFlags, out MappedSubresource mapped);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate void UnmapFn(IntPtr self, IntPtr resource, uint subresource);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate void CopyResourceFn(IntPtr self, IntPtr dst, IntPtr src);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CopySubregionFn(IntPtr self, IntPtr dst, uint dstSubresource,
        uint dstX, uint dstY, uint dstZ, IntPtr src, uint srcSubresource, ref D3D11Box srcBox);

    [StructLayout(LayoutKind.Sequential)] struct D3D11Box { public uint left, top, front, right, bottom, back; }

    [StructLayout(LayoutKind.Sequential)]
    struct Texture2DDesc {
        public uint Width, Height, MipLevels, ArraySize, Format, SampleCount, SampleQuality;
        public uint Usage, BindFlags, CPUAccessFlags, MiscFlags;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct MappedSubresource { public IntPtr pData; public uint RowPitch, DepthPitch; }

    // ---- D3D11 VideoProcessor (same slots as WgcCapture.cs) ----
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

    // ---- Media Foundation raw vtable delegates ----
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetU32Fn(IntPtr self, ref Guid key, out uint v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetU64Fn(IntPtr self, ref Guid key, out ulong v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetGuidFn(IntPtr self, ref Guid key, out Guid v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetAllocStringFn(IntPtr self, ref Guid key, out IntPtr str, out uint len);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetBlobSizeFn(IntPtr self, ref Guid key, out uint size);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetBlobFn(IntPtr self, ref Guid key, IntPtr buf, uint size, out uint outSize);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SetU32Fn(IntPtr self, ref Guid key, uint v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SetU64Fn(IntPtr self, ref Guid key, ulong v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SetGuidFn(IntPtr self, ref Guid key, ref Guid v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ActivateFn(IntPtr self, ref Guid iid, out IntPtr obj);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetAttrsFn(IntPtr self, out IntPtr attrs);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ProcessMessageFn(IntPtr self, uint msg, IntPtr param);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ProcessInputFn(IntPtr self, uint streamId, IntPtr sample, uint flags);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ProcessOutputFn(IntPtr self, uint flags, uint count, ref MftOutputDataBuffer buffers, out uint status);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetStreamInfoFn(IntPtr self, uint id, IntPtr info);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetAvailTypeFn(IntPtr self, uint streamId, uint index, out IntPtr type);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SetTypeFn(IntPtr self, uint streamId, IntPtr type, uint flags);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetCurrentTypeFn(IntPtr self, uint streamId, out IntPtr type);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CodecSetValueFn(IntPtr self, ref Guid api, ref Variant val);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CodecIsSupportedFn(IntPtr self, ref Guid api);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CodecIsModifiableFn(IntPtr self, ref Guid api);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SampleSetI64Fn(IntPtr self, long v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SampleGetI64Fn(IntPtr self, out long v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int SampleGetU32Fn(IntPtr self, out uint v);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetTotalLengthFn(IntPtr self, out uint len);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetBufferByIndexFn(IntPtr self, uint idx, out IntPtr buffer);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ConvertToContigBufferFn(IntPtr self, out IntPtr buffer);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int AddBufferFn(IntPtr self, IntPtr buffer);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int LockFn(IntPtr self, out IntPtr data, out uint maxLen, out uint curLen);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int UnlockFn(IntPtr self);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetCurrentLengthFn(IntPtr self, out uint len);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int ResetDeviceFn(IntPtr self, IntPtr device, uint resetToken);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetEventFn(IntPtr self, uint flags, out IntPtr ev);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int GetEventTypeFn(IntPtr self, out uint type);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate int CreateRTVFn(IntPtr self, IntPtr resource, IntPtr desc, out IntPtr rtv);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate void ClearRTVFn(IntPtr self, IntPtr rtv, IntPtr color);

    [StructLayout(LayoutKind.Sequential)]
    struct Variant { public ushort vt; public ushort r1, r2, r3; public IntPtr v1; public IntPtr v2; }
    [StructLayout(LayoutKind.Sequential)]
    struct MftOutputDataBuffer { public uint dwStreamID; public IntPtr pSample; public uint dwStatus; public IntPtr pEvents; }
    [StructLayout(LayoutKind.Sequential)]
    struct MftRegTypeInfo { public Guid major; public Guid sub; }

    static T GetFn<T>(IntPtr obj, int slot) where T : class {
        IntPtr vtbl = Marshal.ReadIntPtr(obj);
        IntPtr fn = Marshal.ReadIntPtr(vtbl, slot * IntPtr.Size);
        return (T)(object)Marshal.GetDelegateForFunctionPointer(fn, typeof(T));
    }
    static void Release(IntPtr p) { if (p != IntPtr.Zero) { try { Marshal.Release(p); } catch { } } }
    static void Log(string s) { Console.WriteLine(s); Console.Out.Flush(); }
    static string Hr(int hr) { return "0x" + ((uint)hr).ToString("X8"); }

    // ---------------- constants ----------------
    const int S_OK = 0;
    const uint D3D11_CREATE_DEVICE_BGRA_SUPPORT = 0x20;
    const uint D3D11_CREATE_DEVICE_VIDEO_SUPPORT = 0x800;
    const uint D3D11_SDK_VERSION = 7;
    const uint DXGI_FORMAT_B8G8R8A8_UNORM = 87;
    const uint DXGI_FORMAT_NV12 = 103;
    const uint D3D11_BIND_RENDER_TARGET = 0x20;
    const uint D3D11_BIND_SHADER_RESOURCE = 0x8;
    static readonly Guid IID_IDXGIDevice = new Guid("54ec77fa-1377-44e6-8c32-88fd5f44c84c");
    static readonly Guid IID_IDXGIFactory1 = new Guid("770aae78-f26f-4dba-a829-253c83d1b387");
    static readonly Guid IID_ID3D11Texture2D = new Guid("6f15aaf2-d208-4e89-9ab4-489535d34f9c");
    static readonly Guid IID_IGraphicsCaptureItemInterop = new Guid("3628e81b-3cac-4c60-b7f4-23ce0e0c3356");
    static readonly Guid IID_IGraphicsCaptureItem = new Guid("79c3f95b-31f7-4ec2-a464-632ef5d30760");
    static readonly Guid IID_IDirect3DDxgiInterfaceAccess = new Guid("a9b3d012-3df2-4ee3-b8d1-8695f457d3c1");
    static readonly Guid IID_ID3D11VideoDevice = new Guid("10ec4d5b-975a-4689-b9e4-d0aac30fe333");
    static readonly Guid IID_ID3D11VideoContext = new Guid("61f21c45-3c0e-4a74-9cea-67100d9ad5e4");

    static readonly Guid IID_IMFTransform = new Guid("bf94c121-5b05-4e6f-8000-ba598961414d");
    static readonly Guid IID_ICodecAPI = new Guid("901db4c7-31ce-41a2-85dc-8fa0bf41b8da");
    static readonly Guid IID_IMFMediaEventGenerator = new Guid("2cd0bd52-bcd5-4b89-b62c-eadc0c031e7d");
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
    static readonly Guid MF_TRANSFORM_ASYNC = new Guid("f81a699a-649a-497d-8c73-29f8fed6ad7a");
    static readonly Guid MF_TRANSFORM_ASYNC_UNLOCK = new Guid("e5666d6b-3422-4eb6-a421-da7db1f8e207");
    static readonly Guid MFSampleExtension_CleanPoint = new Guid("9cdf01d8-a0f0-43ba-b077-eaa06cbd728a");
    static readonly Guid MFSampleExtension_Discontinuity = new Guid("9cdf01d9-a0f0-43ba-b077-eaa06cbd728a");

    static readonly Guid CODECAPI_AVEncCommonRateControlMode = new Guid("1c0608e9-370c-4710-8a58-cb6181c42423");
    static readonly Guid CODECAPI_AVEncCommonMeanBitRate = new Guid("f7222374-2144-4815-b550-a37f8e12ee52");
    static readonly Guid CODECAPI_AVEncCommonMaxBitRate = new Guid("9651eae4-39b9-4ebf-85ef-d7f444ec7465");
    static readonly Guid CODECAPI_AVEncVideoForceKeyFrame = new Guid("398c1b98-8353-475a-9ef2-8f265d260345");
    static readonly Guid CODECAPI_AVEncMPVDefaultBPictureCount = new Guid("8d390aac-dc5c-4200-b57f-814d04babab2");
    static readonly Guid CODECAPI_AVEncMPVGOPSize = new Guid("95f31b26-95a4-41aa-9303-246a7fc6eef1");
    static readonly Guid CODECAPI_AVLowLatencyMode = new Guid("9c27891a-ed7a-40e1-88e8-b22727a024ee");
    static readonly Guid CODECAPI_AVEncH264CABACEnable = new Guid("ee6cad62-d305-4248-a50e-e1b255f7caf8");
    static readonly Guid CODECAPI_AVEncCommonQuality = new Guid("fcbf57a3-7ea5-4b0c-9644-69b40c39c391");
    static readonly Guid CODECAPI_AVEncCommonQualityVsSpeed = new Guid("98332df8-03cd-476b-89fa-3f9e442dec9f");
    static readonly Guid CODECAPI_AVEncCommonBufferSize = new Guid("0db96574-b6a4-4c8b-8106-3773de0310cd");
    static readonly Guid CODECAPI_AVScenarioInfo = new Guid("b28a6e64-3ff9-446a-8a4b-0d7a53413236");

    const int MF_E_TRANSFORM_TYPE_NOT_SET = unchecked((int)0xC00D6D60);
    const int MF_E_TRANSFORM_STREAM_CHANGE = unchecked((int)0xC00D6D61);
    const int MF_E_TRANSFORM_NEED_MORE_INPUT = unchecked((int)0xC00D6D72);
    const int MF_E_NOTACCEPTING = unchecked((int)0xC00D36B5);
    const int MF_E_NO_MORE_TYPES = unchecked((int)0xC00D36B9);
    const int MF_E_ATTRIBUTENOTFOUND = unchecked((int)0xC00D36E6);

    // ---------------- encoded-AU ring (new format, documented in ZERO_COPY_MFT_SHM.md) ----------------
    const int RingHeaderSize = 256;
    const int RingSlotHeaderSize = 32;
    const int RingMagic = 0x31414B58; // "XKA1"
    const int RingVersion = 1;

    // ---------------- args ----------------
    static string outPath = null;
    static string mapName = null;
    static int seconds = 0;
    static int targetFps = 60;
    static int outWidthArg = 0, outHeightArg = 0;
    static int bitrateArg = 4000000;
    static int slotCountArg = 12;
    static int slotPayloadArg = 4 * 1024 * 1024;
    static int maxFramesArg = 0;
    static int gopArg = 0;
    static int rcModeArg = 0;
    static int parentPid = 0;
    static string adapterSpec = "auto";
    static string mftPref = "";
    static bool verbose = false;
    static int qualityArg = 0, qvsArg = 0, scenarioArg = 0;
    static int keepBusyArg = 0;   // 0 off (default), 1 always, 2 auto (>=90 fps target and repeat-heavy slots)
    static int reuseArg = 0;      // repeat-AU reuse: 0 off (default: re-encode repeats - safe for phone MediaCodec), 1 on, 2 only when target fps >= 90
    static int repeatFpsArg = 12; // 1.6.2: static-desktop keepalive repeat rate (8..15; default 12)
    static int schedArg = 1;      // 1.6.2: 1 = content-driven scheduler (default), 0 = legacy fixed grid (A/B fallback)
    static int diffArg = 1;       // 1.7.7: GPU pixel-diff scene sampler ON by default (--diff 0 disables; lazy init + 2s retry)
    static long windowArg = 0;    // 1.7.1: --window <hwnd> = WGC per-window capture (0 = primary monitor capture)
    static int vbvMsArg = 300;    // VBV buffer = this many ms of the current bitrate (100-500; bigger = fewer burst caps, higher quality at low bitrate)
    static int spsOnceArg = 1;    // 1 (default): SPS/PPS only with the first AU after stream start / rebuild / forceIDR; 0: legacy (every IDR carries SPS/PPS)
    static string regionSeqArg = "";   // test hook: "ms:x,y,w,h;ms:x,y,w,h;..." applied by the main loop (helper-only region tests)
    static int[] regSeqT = new int[16], regSeqX = new int[16], regSeqY = new int[16], regSeqW = new int[16], regSeqH = new int[16];
    static int regSeqN = 0;   // GPU keep-awake: prevents the driver from dropping to idle clocks when most frames are repeats

    // ---------------- shared state ----------------
    MemoryMappedFile mmf;
    MemoryMappedViewAccessor view;
    IntPtr mapBase = IntPtr.Zero;
    bool mapAcquired = false;
    IntPtr frameEvent = IntPtr.Zero;
    string eventName = "";
    int slotPayload; long slotStride; long ringTotal; int slotCount;
    int nextSlot = 0; long seq = 0; long auCount = 0; long bytesTotal = 0; long lastKeySeq = 0; long lastKeyPtsMs = 0;

    // ---------------- capture state ----------------
    IntPtr device = IntPtr.Zero, context = IntPtr.Zero, dxgiDevice = IntPtr.Zero;
    IntPtr videoDevice = IntPtr.Zero, videoContext = IntPtr.Zero, vpEnum = IntPtr.Zero, vp = IntPtr.Zero;
    const int Nv12Buffers = 8;   // pipelined input: captures rotate over 4 NV12 textures while earlier ones are in the MFT
    IntPtr[] nv12Tex = new IntPtr[Nv12Buffers];
    IntPtr[] nv12View = new IntPtr[Nv12Buffers];
    int nv12Cur = 0;
    // Pending input: the newest captured NV12 frame waiting for the MFT to accept it (MF_E_NOTACCEPTING never blocks
    // the capture loop; a newer capture replaces an older unsent pending frame - drop old, keep newest).
    bool pendingSet = false;
    int pendingIdx = 0;
    long pendingPts100 = 0, pendingPtsMs = 0;
    bool pendingRepeat = false;
    long statNa = 0, statPendDrop = 0, totNa = 0, totPendDrop = 0;
    IntPtr bgraTex = IntPtr.Zero, bgraInputView = IntPtr.Zero;
    CreateVPInputViewFn vpCreateInputView;
    VPBltFn vpBlt;
    CopyResourceFn vpCopyResource;
    IDirect3DDevice direct3DDevice;
    GraphicsCaptureItem item;
    Direct3D11CaptureFramePool pool;
    GraphicsCaptureSession session;
    bool borderOff = false, cursorOff = false;
    AutoResetEvent frameSignal = new AutoResetEvent(false);
    Direct3D11CaptureFrame pendingFrame;
    volatile int handlerErrors = 0;
    int srcW, srcH, width, height;
    bool hasLastNv12 = false;

    // ---------------- encoder state ----------------
    IntPtr mft = IntPtr.Zero, codecApi = IntPtr.Zero, dxgiManager = IntPtr.Zero, attrStore = IntPtr.Zero, eventGen = IntPtr.Zero;
    uint resetToken = 0;
    bool mftProvidesSamples = false;
    bool evNeedInput = false, evHaveOutput = false, evDrainComplete = false, draining = false;
    const uint METransformNeedInput = 601, METransformHaveOutput = 602, METransformDrainComplete = 603, METransformMarker = 604;
    uint outCbSize = 0;
    string mftName = "";
    byte[] cachedSeqHeader = null;   // SPS/PPS Annex-B
    bool fileHasSps = false;
    FileStream outFile = null;
    int gopFrames = 0;
    int inputIdx = 0, outFrames = 0, keyFrames = 0, inErrors = 0, outErrors = 0;
    int lastForcedInput = -1000000;
    bool forceIdrPending = true;
    int curBitrate = 0;
    int lastGeomGen = 0;
    long encEpoch100 = 0, lastPts100 = 0;         // pts = real elapsed time since first frame (capture time, 100ns)
    long srcTickOffset = long.MinValue;            // maps WGC frame.SystemRelativeTime to the local 100ns clock
    long gridEpoch100 = 0, gridSlot = 0;           // wall-clock cadence grid (slot k at gridEpoch100 + k*period)
    long gridPeriod100 = 0;                        // period the grid was built with (rebase when target fps changes)
    int geomW = 0, geomH = 0;                      // last requested full-frame output size (geometry request)
    int regionX = 0, regionY = 0, regionW = 0, regionH = 0; // source rect inside srcW x srcH; regionW==0 => full frame
    int lastRegionGen = 0;
    IntPtr keepAdapter = IntPtr.Zero;              // adapter of the main device (for the GPU keep-awake thread)
    volatile bool keepBusyRun = false;
    Thread keepBusyThread = null;
    double winLatMs = 0, totLatMs = 0;            // encode latency: ProcessInput pts -> output sample available
    long winLatN = 0, totLatN = 0;
    long gopForcedCount = 0;

    // ---------------- stats ----------------
    long statStart = 0, winIn = 0, winOut = 0, winKey = 0, winRepeat = 0, winSkip = 0, winBytes = 0;
    long winPeakAu = 0; double winMaxLatMs = 0;   // per-window peak single-AU bytes and worst encode latency
    byte[] lastAuBytes = null; bool lastAuKey = false, lastAuSps = false, lastAuIdr = false;   // repeat-AU reuse
    long totReused = 0, winReused = 0;
    bool streamSpsSent = false;     // SPS/PPS sent once per stream (after start / geometry / region rebuild)
    long totSpsSent = 0, totSpsStripped = 0;
    double winVpMs = 0, winInMs = 0, winOutMs = 0;
    long totInputs = 0, totOutputs = 0, totKeys = 0, totRepeats = 0, totSkips = 0, totBytes = 0;
    double totVpMs = 0, totInMs = 0, totOutMs = 0;
    long periodTicks = 0, lastFeedTicks = 0;
    Stopwatch sw = Stopwatch.StartNew();
    long dur100ns;

    // ---- 1.6.2 content-driven scheduler state ----
    int effFps = 60;                 // effective output fps = clamp(round(content fps), keepalive 12, cap=targetFps)
    long effPeriod100 = 166667;      // 1e7 / effFps
    long lastNewProc100 = 0, lastProduced100 = 0, lastFeed100 = 0;
    long lastFpsEval100 = 0, pendingFpsSince100 = 0;
    int pendingFps = 0;
    double contentFpsEst = 0;        // rolling 0.8 s content fps estimate (new WGC frames / time)
    int changePermille = 0;          // recent sampled-pixel change ratio (0..1000)
    long[] newFrameTimes = new long[256];
    int newFrameTimeIdx = 0;
    // 1.6.3: RAW WGC FrameArrived timestamps — content fps is estimated BEFORE the effFps/ min-interval throttle,
    // so skipped/throttled frames still count (1.6.2 estimated from processed frames → self-limiting 12→15→…→60 crawl).
    long[] rawArrivalTimes = new long[256];
    int rawArrivalIdx = 0;          // written only by the WGC FrameArrived callback
    long lastRawArrival100 = 0;     // last raw frame arrival (Now100)
    bool sawRawFrame = false;
    long lastAccept100 = 0;         // last time the FrameArrived callback ACCEPTED a frame for encoding (pacing)
    int resumeFromStatic = 0;       // set by FrameArrived when a raw frame arrives after >=500ms without raw frames
    double lastEstForJump = 0;
    double auEmaBytes = 0;          // EMA of non-key AU sizes (scene-change fallback: AU size spike)
    long lastAuSpikeLog100 = 0;
    int diffLogged = 0;
    // ---- 1.7.7 pixel-diff scene sampler: lazy init + retry, priming, every-2nd-frame sampling, active GOP time ----
    int diffW = 0;
    long lastDiffInitTry100 = 0;
    bool diffPrimed = false;
    long diffFrameCount = 0;
    const long GopActiveLimit100 = 25000000L; // active-content GOP ~2.5 s (repeat/keepalive frames never force a KEY)
    // ---- 1.7.8 scene-force coalescing + 4 s scene gate ----
    const long ForceKeyMinInterval100 = 40000000L; // 4 s between SCENE/FORCE IDRs (ring@44 value 1: diff/resume/size_spike/attach)
    long keyMergedCount = 0;
    long lastKeyMergeLog100 = 0;
    // ---- 1.7.10 PLI (receiver decoder / packet-loss key request) has its own pending + short 500 ms gate ----
    // ring@44 value 2 = PLI: NOT merged into the scene force pending, NOT subject to the 4 s gate; an IDR is sent on the
    // next frame as long as >= 500 ms passed since the last KEY (a PLI that arrives < 500 ms after a KEY waits the rest).
    const long PliKeyMinInterval100 = 5000000L; // 1.7.15: 500 ms PLI fast path (phone 1.5.20+ sends PLI once immediately per awaitKey, then every 1 s)
    bool pliPending = false;
    long pliDeferLog100 = 0;
    long pliMergedCount = 0;
    long lastPliMergeLog100 = 0;
    // ---- 1.7.1 window capture + GDI screen-off fallback ----
    bool winCaptureActive = false;
    bool gdiMode = false; int lastScreenOffFlag = 0;
    IntPtr gdiScreenDc = IntPtr.Zero, gdiMemDc = IntPtr.Zero, gdiDib = IntPtr.Zero, gdiBits = IntPtr.Zero, gdiTex = IntPtr.Zero;
    long gdiPeriod100 = 166667, lastGdiProd100 = 0; int gdiW = 0, gdiH = 0;
    long lastSceneLog100 = 0;
    // ---- 1.7.6 IDR de-storming ----
    long lastKeyFeed100 = 0;            // wall time of the last KEY fed to the encoder (global >=2s force-IDR interval)
    bool forceIdrImmediate = false;     // bypass the 2s gate: new-stream rebuild / geometry / region / first frame
    long lastSceneForce100 = 0;         // last pixel-diff scene-change IDR (>=2s gap)
    long lastKeyDeferLog100 = 0;
    long[] keyStamp100 = new long[64];  // output KEY timestamps (keys per 10s in STATS)
    int keyStampIdx = 0;
    // ---- 1.7.7 limited scene-switch IDR (global 2s KEY gate in TryFeedPending still applies) ----
    int prevEffForScene = -1;
    double prevEstForScene = 0;
    long lowEffSince100 = 0;
    bool sceneResumeArmed = false;
    long lastSpikeForce100 = 0;
    bool sceneIdrPending = false;
    // Diff sampler: 8 single-row copies of bgraTex -> staging texture -> Map/compare (cheap scene-change detection).
    const int DIFF_ROWS = 4;   // 1.7.11 light: 4 sampled rows (was 8), diff runs every 8th frame only
    IntPtr diffStaging = IntPtr.Zero;
    bool diffOk = false;
    byte[] diffCur = null, diffPrev = null;
    int diffRowBytes = 0;
    CopySubregionFn ctxCopySubregion = null;
    MapFn ctxMap = null;
    UnmapFn ctxUnmap = null;

    static readonly Stopwatch bootSw = Stopwatch.StartNew();
    static double BootMs() { return bootSw.ElapsedTicks * 1000.0 / Stopwatch.Frequency; }
    static long Now100() { return (long)(Stopwatch.GetTimestamp() * (10000000.0 / Stopwatch.Frequency)); }
    static void LogT(string label) {
        Log(string.Format(System.Globalization.CultureInfo.InvariantCulture, "TIMING {0} at={1:F1}ms", label, BootMs()));
    }

    static int Main(string[] args) {
        try {
            double sinceStart = (DateTime.Now - Process.GetCurrentProcess().StartTime).TotalMilliseconds;
            Log(string.Format(System.Globalization.CultureInfo.InvariantCulture, "TIMING process_start_to_main ms={0:F1}", sinceStart));
        } catch { }
        LogT("main_entry");
        for (int i = 0; i < args.Length; i++) {
            string a = args[i];
            if (a == "--out" && i + 1 < args.Length) outPath = args[++i];
            else if (a == "--name" && i + 1 < args.Length) mapName = args[++i];
            else if (a == "--seconds" && i + 1 < args.Length) { try { seconds = int.Parse(args[++i]); } catch { } }
            else if (a == "--fps" && i + 1 < args.Length) { try { targetFps = int.Parse(args[++i]); } catch { } }
            else if (a == "--width" && i + 1 < args.Length) { try { outWidthArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--height" && i + 1 < args.Length) { try { outHeightArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--bitrate" && i + 1 < args.Length) { try { bitrateArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--slots" && i + 1 < args.Length) { try { slotCountArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--slot-size" && i + 1 < args.Length) { try { slotPayloadArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--max-frames" && i + 1 < args.Length) { try { maxFramesArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--gop" && i + 1 < args.Length) { try { gopArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--rc" && i + 1 < args.Length) { try { rcModeArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--parent-pid" && i + 1 < args.Length) { try { parentPid = int.Parse(args[++i]); } catch { } }
            else if (a == "--adapter" && i + 1 < args.Length) adapterSpec = args[++i];
            else if (a == "--mft" && i + 1 < args.Length) mftPref = args[++i];
            else if (a == "--quality" && i + 1 < args.Length) { try { qualityArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--qvs" && i + 1 < args.Length) { try { qvsArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--scenario" && i + 1 < args.Length) { try { scenarioArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--keepbusy" && i + 1 < args.Length) { try { keepBusyArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--region-seq" && i + 1 < args.Length) regionSeqArg = args[++i];
            else if (a == "--reuse" && i + 1 < args.Length) { try { reuseArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--repeatfps" && i + 1 < args.Length) { try { repeatFpsArg = Math.Max(8, Math.Min(15, int.Parse(args[++i]))); } catch { } }
            else if (a == "--sched" && i + 1 < args.Length) { try { schedArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--diff" && i + 1 < args.Length) { try { diffArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--window" && i + 1 < args.Length) {
                string sv = args[++i];
                try { windowArg = sv.StartsWith("0x", StringComparison.OrdinalIgnoreCase) ? Convert.ToInt64(sv.Substring(2), 16) : long.Parse(sv); } catch { }
            }
            else if (a == "--vbv-ms" && i + 1 < args.Length) { try { vbvMsArg = Math.Max(50, Math.Min(2000, int.Parse(args[++i]))); } catch { } }
            else if (a == "--sps-once" && i + 1 < args.Length) { try { spsOnceArg = int.Parse(args[++i]); } catch { } }
            else if (a == "--debug") verbose = true;
        }
        if (!string.IsNullOrEmpty(regionSeqArg)) {
            foreach (string seg in regionSeqArg.Split(';')) {
                string s = seg.Trim(); if (s.Length == 0 || regSeqN >= 16) continue;
                string[] pr = s.Split(':'); if (pr.Length != 2) continue;
                string[] f = pr[1].Split(','); if (f.Length != 4) continue;
                try {
                    regSeqT[regSeqN] = int.Parse(pr[0]); regSeqX[regSeqN] = int.Parse(f[0]); regSeqY[regSeqN] = int.Parse(f[1]);
                    regSeqW[regSeqN] = int.Parse(f[2]); regSeqH[regSeqN] = int.Parse(f[3]); regSeqN++;
                } catch { }
            }
            Log("TEST region-seq parsed n=" + regSeqN);
        }
        try { if (!SetProcessDpiAwarenessContext(new IntPtr(-4))) SetProcessDPIAware(); } catch { try { SetProcessDPIAware(); } catch { } }
        try { TimeBeginPeriod(1); } catch { }
        WgcMftCapture c = new WgcMftCapture();
        try { return c.Run(); }
        catch (Exception ex) { Log("ERROR exception: " + ex); c.Cleanup(); return 3; }
    }

    // =====================================================================================
    //  Run
    // =====================================================================================
    int Run() {
        if (seconds <= 0 && maxFramesArg <= 0 && parentPid <= 0) seconds = 5;
        if (outPath == null && mapName == null) { Log("ERROR need --out <file> and/or --name <shm>"); return 2; }
        targetFps = Math.Max(1, Math.Min(240, targetFps));
        dur100ns = 10000000L / targetFps;
        periodTicks = Stopwatch.Frequency / targetFps;
        if (keepBusyArg == 2 && targetFps < 90) StopGpuKeepBusy();
        gridEpoch100 = Now100(); gridSlot = 0; gridPeriod100 = 10000000L / Math.Max(1, targetFps);

        // 1) WGC support check
        bool supported = false;
        try { supported = GraphicsCaptureSession.IsSupported(); } catch (Exception e) { Log("ERROR wgc_issupported_exception " + e.Message); }
        if (!supported) { Log("ERROR wgc_unsupported"); return 2; }

        int hr = MFStartup(0x00020070, 0); // MF_VERSION = MF_SDK_VERSION(2)<<16 | MF_API_VERSION(0x70)
        Log("MFStartup hr=" + Hr(hr));
        if (hr != S_OK) return 2;
        LogT("mf_startup");

        // 2) adapter + D3D11 device
        if (!CreateDevice()) return 2;
        LogT("d3d_device");

        // 3) WGC item (primary monitor)
        if (!CreateCaptureItem()) return 2;
        LogT("wgc_item");
        Log("WGC item=\"" + SafeDisplayName() + "\" src=" + srcW + "x" + srcH + " out=" + width + "x" + height + " fps=" + targetFps);

        // 4) VideoProcessor BGRA -> NV12
        if (!InitVideoProcessor(out hr)) { Log("ERROR vp_init hr=" + Hr(hr)); Cleanup(); return 2; }
        geomW = width; geomH = height;
        LogT("video_processor");

        // 5) MF hardware encoder
        if (!InitEncoder()) { Cleanup(); return 2; }
        LogT("mft_encoder");

        // 6) outputs: file and/or shm ring
        if (outPath != null) {
            outFile = new FileStream(outPath, FileMode.Create, FileAccess.Write, FileShare.Read);
            Log("OUT file=" + outPath);
        }
        if (mapName != null) {
            slotCount = Math.Max(2, slotCountArg);
            slotPayload = ((slotPayloadArg + 63) / 64) * 64;
            slotStride = RingSlotHeaderSize + (long)slotPayload;
            ringTotal = RingHeaderSize + (long)slotCount * slotStride;
            try {
                mmf = MemoryMappedFile.CreateOrOpen(mapName, ringTotal);
                view = mmf.CreateViewAccessor(0, ringTotal);
                mapBase = AcquireMappedBase(view);
                mapAcquired = true;
            } catch (Exception ex) { Log("ERROR shm_failed " + ex.Message); Cleanup(); return 2; }
            WriteRingHeader();
            eventName = mapName + "_evt";
            frameEvent = CreateEventW(IntPtr.Zero, false, false, eventName);
            if (frameEvent == IntPtr.Zero) Log("WARN create_event err=" + Marshal.GetLastWin32Error()); else Log("EVENT " + eventName);
            Log("RING name=" + mapName + " total=" + ringTotal + " slots=" + slotCount + " slotPayload=" + slotPayload + " header=" + RingHeaderSize + " slotHdr=" + RingSlotHeaderSize);
        }

        // 7) start capture
        if (!StartSession(out hr)) { Log("ERROR start_session hr=" + Hr(hr)); Cleanup(); return 2; }
        LogT("wgc_session_started");
        if (keepBusyArg == 1) StartGpuKeepBusy();   // 2 = auto: started on demand when a >=90 fps target is repeat-heavy
        Log("READY " + (mapName == null ? "-" : mapName) + " " + width + " " + height + " " + slotCount + " " + slotPayload);
        LogT("ready");
        effFps = Math.Max(1, Math.Min(240, targetFps));
        effPeriod100 = Math.Max(10000L, 10000000L / effFps);
        pendingFps = effFps;
        // 1.6.3: sentinel contentFps×10=1000 (active) until the first real estimate; prevents the Java side from
        // starting at contentFps=-1/0 → active=false → 1.5M for the first second.
        if (view != null) { try { view.Write(136, (uint)effFps); view.Write(140, 1000u); view.Write(144, 0u); view.Write(148, (uint)(winCaptureActive ? 1 : 0)); Thread.MemoryBarrier(); } catch { } }
        Log("SCHED mode=" + (schedArg != 0 ? "content" : "grid") + " capFps=" + targetFps + " effFps=" + effFps + " keepaliveFps=" + repeatFpsArg
            + " diff=" + (diffArg != 0 ? "light(1/8 frames,4 rows; lazy init)" : "off(--diff 0)") + " sched=1.7.11 idrGate=4s gopActive=2.5s win=" + (winCaptureActive ? "window" : (windowArg != 0 ? "fallback-rect" : "monitor")));

        long hardDeadline = seconds > 0 ? sw.ElapsedTicks + seconds * Stopwatch.Frequency : long.MaxValue;
        statStart = sw.ElapsedTicks;
        long regSeqStart = sw.ElapsedTicks; int regSeqIdx = 0;
        int exitCode = 0;
        while (sw.ElapsedTicks < hardDeadline) {
            if (maxFramesArg > 0 && outFrames >= maxFramesArg) break;
            if (regSeqIdx < regSeqN && (sw.ElapsedTicks - regSeqStart) * 1000.0 / Stopwatch.Frequency >= regSeqT[regSeqIdx]) {
                int rk = regSeqIdx++;
                Log("TEST region-seq #" + rk + " t=" + regSeqT[rk] + "ms " + regSeqX[rk] + "," + regSeqY[rk] + "," + regSeqW[rk] + "x" + regSeqH[rk]);
                try { ApplyRegion(regSeqX[rk], regSeqY[rk], regSeqW[rk], regSeqH[rk], 1000 + rk); } catch (Exception ex) { Log("WARN region_seq " + ex.Message); }
            }
            if (parentPid > 0) {
                bool gone = false;
                try { Process.GetProcessById(parentPid); } catch { gone = true; }
                if (gone) { Log("PARENT_GONE"); break; }
            }
            if (handlerErrors >= 3) {
                if (!ReinitSession()) { Log("ERROR wgc_reinit_failed"); exitCode = 3; break; }
                handlerErrors = 0;
            }

            // ---- 1.6.2 content-driven scheduler (schedArg != 0, default) / legacy fixed grid (schedArg == 0) ----
            if (schedArg == 0) {
                long period100L = 10000000L / Math.Max(1, targetFps);
                if (gridEpoch100 == 0 || gridPeriod100 != period100L) {
                    if (gridPeriod100 != 0) Log("GRID rebase fps " + (10000000L / Math.Max(1, gridPeriod100)) + " -> " + targetFps + " slot=" + gridSlot);
                    gridEpoch100 = Now100(); gridSlot = 0; gridPeriod100 = period100L;
                }
                long nowL = Now100();
                long slotTimeL = gridEpoch100 + gridSlot * period100L;
                if (nowL >= slotTimeL) {
                    gridSlot++;
                    if (gridEpoch100 + gridSlot * period100L < nowL - period100L) gridSlot = (nowL - gridEpoch100) / period100L + 1;
                    Direct3D11CaptureFrame fL = Interlocked.Exchange(ref pendingFrame, null);
                    if (fL != null) {
                        long ftL = 0; try { ftL = fL.SystemRelativeTime.Ticks; } catch { }
                        ProcessFrame(fL, ftL); try { fL.Dispose(); } catch { }
                        lastNewProc100 = Now100();
                    } else if (hasLastNv12) RepeatCapture();
                    if (mft != IntPtr.Zero) { PollOutput(); if (pendingSet) TryFeedPending(); PollOutput(); }
                } else {
                    long waitL = (slotTimeL - nowL) / 10000;
                    frameSignal.WaitOne(waitL > 2 ? 2 : (waitL < 1 ? 1 : (int)waitL));
                    if (mft != IntPtr.Zero) { PollOutput(); if (pendingSet) TryFeedPending(); }
                }
            } else {
                long now100 = Now100();
                int capNow = Math.Max(1, Math.Min(240, targetFps));
                // 1.7.9 fixed-tier scheduler: ACTIVE content outputs at the tier cap fps (effFps == cap, no content-fps
                // estimation / no 12..cap ramp); STATIC = no raw WGC frame for >= 1 s -> 12 fps keepalive. The first new
                // frame switches effFps straight back to cap (next frame; no 0.8 s ramp). Java gets a clean active/static
                // flag in ring@140 (1000 = active at cap, 0 = static keepalive) for its fixed-tier bitrate schedule.
                long idleRaw100 = sawRawFrame ? (now100 - lastRawArrival100) : long.MaxValue;
                bool staticMode = idleRaw100 >= 10000000L;
                int wantEff = staticMode ? Math.Max(1, Math.Min(12, capNow)) : capNow;
                if (effFps != wantEff) {
                    int prevEff9 = effFps;
                    effFps = wantEff;
                    effPeriod100 = Math.Max(10000L, 10000000L / Math.Max(1, effFps));
                    pendingFps = effFps;
                    Log("CTRL sched fps=" + effFps + (staticMode ? " (static keepalive)" : " (tier cap)") + " cap=" + capNow + " prev=" + prevEff9);
                }
                // (a) drain encoder outputs first so in-flight frames move on, then feed the newest pending frame
                if (mft != IntPtr.Zero) { PollOutput(); }
                if (mft != IntPtr.Zero && pendingSet) { if (TryFeedPending()) lastFeed100 = Now100(); }
                if (mft != IntPtr.Zero) { PollOutput(); }

                // (b) every 150 ms: content-fps ESTIMATE for logging/ring only (no longer drives effFps) + the 1.7.7
                //     scene-change IDR trigger (with the fixed-tier scheduler "from low effFps to >=24" fires when the
                //     stream returns from the 12 fps keepalive to the tier cap; est jump2x only when armed/from low).
                if (now100 - lastFpsEval100 >= 1500000L) {
                    lastFpsEval100 = now100;
                    int cnt = 0; long earliest = 0;
                    int sz = rawArrivalTimes.Length;
                    for (int k = 0; k < sz; k++) {
                        long tk = rawArrivalTimes[k];
                        if (tk > 0 && now100 - tk <= 8000000L) { cnt++; if (earliest == 0 || tk < earliest) earliest = tk; }
                    }
                    double spanSec = cnt > 0 ? Math.Max(0.15, Math.Min(0.8, (now100 - earliest) / 10000000.0)) : 0.0;
                    double est = cnt > 0 ? cnt / spanSec : 0.0;
                    if (est > 240.0) est = 240.0;
                    contentFpsEst = est;
                    if (effFps <= 16) {
                        if (lowEffSince100 == 0) lowEffSince100 = now100;
                        else if (now100 - lowEffSince100 >= 10000000L) sceneResumeArmed = true;
                    } else {
                        lowEffSince100 = 0;
                        bool fromLow = prevEffForScene >= 0 && prevEffForScene <= 16 && effFps >= 24;
                        bool jump2x = prevEstForScene > 0 && est >= 24.0 && est >= 2.0 * prevEstForScene
                            && (sceneResumeArmed || prevEffForScene <= 16);
                        if ((fromLow || jump2x) && !forceIdrPending && (lastSceneForce100 == 0 || now100 - lastSceneForce100 >= 20000000L)) {
                            sceneResumeArmed = false;
                            lastSceneForce100 = now100;
                            forceIdrPending = true;
                            streamSpsSent = false;
                            Log(string.Format(System.Globalization.CultureInfo.InvariantCulture,
                                "CTRL scene_change(resume eff {0}->{1} est {2:F1}->{3:F1} {4}) -> forceIDR (>=2s gate)",
                                prevEffForScene, effFps, prevEstForScene, est, fromLow ? "from_low" : "jump2x"));
                        }
                    }
                    prevEffForScene = effFps;
                    prevEstForScene = est;
                    lastEstForJump = est;
                    if (view != null) {
                        try {
                            view.Write(136, (uint)Math.Max(0, Math.Min(240, effFps)));
                            view.Write(140, (uint)(staticMode ? 0 : 1000));   // 1.7.9 clean active/static flag for Java
                            view.Write(144, (uint)Math.Max(0, Math.Min(1000, changePermille)));
                            Thread.MemoryBarrier();
                        } catch { }
                    }
                }

                // (c) new WGC frame: 1.7.55 输出节拍按 effFps 限帧（cap 60 → ~60fps，120 → ~120fps）。
                //     OnFrameArrived 的接受门只是保证 pending 至少 0.8/effFps 刷新一次（=> 最多 1.25×effFps，实测 cap=60 出 72~76fps），
                //     这里再加输出节拍：距上次产出 >= effPeriod 才取 pending 处理（newest wins）；没到点就留在 pendingFrame 里等下一轮。
                long origDue100 = Now100();
                bool outDue = lastProduced100 == 0
                    || (origDue100 - lastProduced100) >= effPeriod100;
                Direct3D11CaptureFrame frame = outDue ? Interlocked.Exchange(ref pendingFrame, null) : null;
                if (frame != null) {
                    // 1.6.4: no pacing hold here.
                    long fTicks = 0; try { fTicks = frame.SystemRelativeTime.Ticks; } catch { }
                    ProcessFrame(frame, fTicks);   // -> VP blt + scene-change flags + SetPending(false, Now100())
                    try { frame.Dispose(); } catch { }
                    long nowP = Now100();
                    lastNewProc100 = nowP;
                    newFrameTimes[newFrameTimeIdx] = nowP;
                    newFrameTimeIdx = (newFrameTimeIdx + 1) % newFrameTimes.Length;
                    if (mft != IntPtr.Zero) {
                        if (pendingSet && TryFeedPending()) lastFeed100 = Now100();
                        PollOutput();
                    }
                } else {
                    // (d) fixed-tier fill: repeat the last frame every 1/effFps while no new frame is waiting -> output
                    //     stays at the tier cap fps for content that updates slower (e.g. 60 Hz content at 120 cap), and
                    //     at 12 fps keepalive once static (effFps=12). Never while a new frame is pending.
                    long nowR = Now100();
                    long prodInterval = effPeriod100;   // 1e7 / effFps (tier cap or 12)
                    if (hasLastNv12 && mft != IntPtr.Zero && !pendingSet
                        && Interlocked.CompareExchange(ref pendingFrame, null, null) == null
                        && lastProduced100 != 0 && (nowR - lastProduced100) >= prodInterval) {
                        RepeatCapture();
                        if (pendingSet && TryFeedPending()) lastFeed100 = Now100();
                        PollOutput();
                    }
                }

                // (e) wait: short while frames are in flight / pending; otherwise sleep in ms steps leaving a 1.5 ms
                //     margin before the next repeat due, then spin the rest (a WGC frame arrival via frameSignal wakes
                //     us immediately, so new content is never delayed). Gives 60/120 fps repeat fill a ~0.1 ms cadence.
                // 1.7.47: 静态画面（repeat 补帧）掉到 ~33fps 的根因——原先 pending / 刚 feed 后 30ms 内走
                //   frameSignal.WaitOne(1)，而等 WGC 新帧时没有 Set() 唤醒，这个 1ms 实际睡 ~15.6ms（STATS
                //   fps_in=33.9 repeat=61 lat_ms=15.8，eff=60）。现在：pending 时 ≤1ms 短自旋；否则统一按 nextDue
                //   排程（>1.5ms 才 WaitOne 余量，≤1.5ms 自旋到 due），重复帧也能保持 60fps 节拍。
                long nowW = Now100();
                if (pendingSet) {
                    long spinEnd100 = nowW + 10000L;   // ≤1ms 短自旋，等 MFT 输出/喂入
                    while (Now100() < spinEnd100) {
                        if (Interlocked.CompareExchange(ref pendingFrame, null, null) != null) break;
                        Thread.SpinWait(20);
                    }
                } else {
                    long nextDue100 = (lastProduced100 != 0 ? lastProduced100 : nowW) + effPeriod100;
                    long w100 = nextDue100 - nowW;
                    // 1.7.56: 60/120 档的等待（w100 ≤ 20ms）全部自旋到点，不再用 WaitOne —— 该 helper 进程里
                    // WaitHandle.WaitOne(14~15ms) 偶发跨到 31ms tick，配合 1.7.55 的 outDue 门控会让 60 档隔帧产出（38~45fps）。
                    if (w100 > 200000L) {
                        // 低帧率档（如 30fps 周期 33ms）：WaitOne 分段 ≤8ms 睡，醒来再由下一轮走自旋补足余量，
                        // 避免一次 WaitOne(31) 跨到 46ms tick 把 30 档也带偏。
                        int waitMs9 = (int)Math.Max(1, Math.Min(8, (w100 - 15000L) / 10000L));
                        frameSignal.WaitOne(waitMs9);
                    } else {
                        long guard = nextDue100 + 30000L;
                        while (Now100() < nextDue100 && Now100() < guard) { // exits early when a WGC frame is pending
                            if (Interlocked.CompareExchange(ref pendingFrame, null, null) != null) break;
                            Thread.SpinWait(20);
                        }
                    }
                }
                if (mft != IntPtr.Zero) { PollOutput(); if (pendingSet && TryFeedPending()) lastFeed100 = Now100(); }
            }
            long nowTicks = sw.ElapsedTicks;
            if (nowTicks - statStart >= 2 * Stopwatch.Frequency) {
                double secs = (nowTicks - statStart) / (double)Stopwatch.Frequency;
                Log(string.Format(System.Globalization.CultureInfo.InvariantCulture,
                    "STATS fps_in={0:F1} fps_out={1:F1} in={2} out={3} key={4} repeat={5} skip={6} vp_ms={7:F2} in_ms={8:F2} out_ms={9:F2} bytes={10} bitrate={11} lat_ms={12:F1} na={13} pd={14} peak={15} maxlat={16:F1} reuse={17} wkey={18} gop={19} eff={20} cps={21:F1} chg={22} cap={23} keys10s={24}",
                    winIn / secs, winOut / secs, totInputs, totOutputs, totKeys, winRepeat, winSkip,
                    winIn > 0 ? winVpMs / winIn : 0, winIn > 0 ? winInMs / winIn : 0, winOut > 0 ? winOutMs / winOut : 0,
                    totBytes, curBitrate, winLatN > 0 ? winLatMs / winLatN : 0, statNa, statPendDrop, winPeakAu, winMaxLatMs, winReused, winKey, gopFrames, effFps, contentFpsEst, changePermille, targetFps, CountKeys10s()));
                // auto keep-awake: >=90 fps target + mostly repeat frames (60 Hz content at 120 fps) -> the GPU would drop
                // to idle clocks (450 MHz, MFT ~70-90 fps); a tiny extra D3D load keeps it boosted.
                if (keepBusyArg == 2 && winIn > 0) {
                    if (effFps >= 90 && winRepeat * 2 >= winIn && !keepBusyRun) { Log("CTRL gpu_keepbusy=1 (target=" + targetFps + " repeat=" + winRepeat + "/" + winIn + ")"); StartGpuKeepBusy(); }
                }
                statStart = nowTicks;
                winIn = winOut = winKey = winRepeat = winSkip = winBytes = 0; winPeakAu = 0; winMaxLatMs = 0; winReused = 0;
                winVpMs = winInMs = winOutMs = 0; winLatMs = 0; winLatN = 0; statNa = 0; statPendDrop = 0;
            }
        }

        // 8) drain encoder (flush delayed frames) then finish
        try {
            draining = true;
            int dhr = GetFn<ProcessMessageFn>(mft, 23)(mft, 1 /* MFT_MESSAGE_COMMAND_DRAIN */, IntPtr.Zero);
            Log("MFT drain message hr=" + Hr(dhr));
            DrainOutput(300);
        } catch (Exception ex) { Log("WARN drain " + ex.Message); }

        double totalSecs = sw.ElapsedTicks / (double)Stopwatch.Frequency;
        Log(string.Format(System.Globalization.CultureInfo.InvariantCulture,
            "DONE mft=\"{0}\" inputs={1} outputs={2} keyframes={3} repeats={4} skipped={5} bytes={6} seconds={7:F2} avg_fps_out={8:F1} avg_vp_ms={9:F2} avg_in_ms={10:F2} avg_out_ms={11:F2} in_errors={12} out_errors={13} avg_lat_ms={14:F2} na={15} pendDrop={16} reused={17} spsSent={18} spsStripped={19}",
            mftName, totInputs, totOutputs, totKeys, totRepeats, totSkips, totBytes, totalSecs,
            totOutputs / Math.Max(0.001, totalSecs),
            totInputs > 0 ? totVpMs / totInputs : 0, totInputs > 0 ? totInMs / totInputs : 0, totOutputs > 0 ? totOutMs / totOutputs : 0,
            inErrors, outErrors, totLatN > 0 ? totLatMs / totLatN : 0, totNa, totPendDrop, totReused, totSpsSent, totSpsStripped));
        if (outFile != null) { try { outFile.Flush(); outFile.Close(); } catch { } outFile = null; }
        Cleanup();
        if (exitCode != 0) return exitCode;
        if (totOutputs <= 0) return 2;
        if (totInputs > 0 && inErrors >= totInputs) return 2;
        return 0;
    }

    // GPU keep-awake: with 60 Hz content at a 120 fps target most frames are repeats of the same texture, the GPU load
    // stays low and the NVIDIA driver drops to idle clocks after ~2 s (observed: 1425 MHz -> 450 MHz, NVENC MFT
    // throughput fell from ~119 to ~70-95 fps with growing latency). A second tiny D3D11 device on the same adapter
    // clears a 1920x1080 render target in a loop (~every 2 ms) so the GPU stays out of the idle power state. The load
    // is ~1-2 % GPU utilization; --keepbusy 0 disables it.
    void StopGpuKeepBusy() {
        if (!keepBusyRun) return;
        keepBusyRun = false;
        try { if (keepBusyThread != null) keepBusyThread.Join(800); } catch { }
        keepBusyThread = null;
    }

    void StartGpuKeepBusy() {
        if (keepAdapter == IntPtr.Zero || keepBusyRun) return;
        keepBusyRun = true;
        keepBusyThread = new Thread(() => {
            IntPtr bd = IntPtr.Zero, bc = IntPtr.Zero; int fl = 0;
            try {
                int hr = D3D11CreateDevice(keepAdapter, 0, IntPtr.Zero, 0, IntPtr.Zero, 0, 7, out bd, out fl, out bc);
                if (hr != S_OK || bd == IntPtr.Zero || bc == IntPtr.Zero) { Log("WARN keepbusy_device hr=" + Hr(hr)); return; }
                Texture2DDesc d = new Texture2DDesc();
                d.Width = 7680; d.Height = 4320; d.MipLevels = 1; d.ArraySize = 1; d.Format = 28 /* R8G8B8A8_UNORM */;
                d.SampleCount = 1; d.Usage = 0; d.BindFlags = 0x20 /* RENDER_TARGET */;
                IntPtr tex = IntPtr.Zero;
                hr = GetFn<CreateTexture2DFn>(bd, 5)(bd, ref d, IntPtr.Zero, out tex);
                if (hr != S_OK || tex == IntPtr.Zero) { Log("WARN keepbusy_tex hr=" + Hr(hr)); return; }
                IntPtr rtv = IntPtr.Zero;
                hr = GetFn<CreateRTVFn>(bd, 9)(bd, tex, IntPtr.Zero, out rtv);
                if (hr != S_OK || rtv == IntPtr.Zero) { Log("WARN keepbusy_rtv hr=" + Hr(hr)); return; }
                IntPtr col = Marshal.AllocHGlobal(16);
                for (int i = 0; i < 4; i++) Marshal.WriteInt32(col, i * 4, 0);
                var clear = GetFn<ClearRTVFn>(bc, 50);
                LogT("gpu_keepbusy_started");
                int kb = 0;
                while (keepBusyRun) {
                    clear(bc, rtv, col);
                    if ((++kb & 7) == 0) Thread.Sleep(0);
                }
                Release(rtv); Release(tex);
            } catch (Exception ex) { Log("WARN keepbusy " + ex.Message); }
            finally { Release(bc); Release(bd); }
        });
        keepBusyThread.IsBackground = true;
        keepBusyThread.Name = "gpu-keepbusy";
        keepBusyThread.Start();
    }

    string SafeDisplayName() { try { return item.DisplayName; } catch { return "?"; } }

    // =====================================================================================
    //  D3D11 device + adapter selection
    // =====================================================================================
    bool CreateDevice() {
        IntPtr chosen = IntPtr.Zero; int pickIdx = -1;
        IntPtr fac = IntPtr.Zero;
        Guid iidFac = IID_IDXGIFactory1;
        int fhr = CreateDXGIFactory1(ref iidFac, out fac);
        if (fhr == S_OK && fac != IntPtr.Zero) {
            var ea = GetFn<EnumAdapters1Fn>(fac, 12);
            int n = 0;
            IntPtr[] ads = new IntPtr[16]; string[] names = new string[16]; int[] vendors = new int[16];
            for (uint idx = 0; idx < 16; idx++) {
                IntPtr ad = IntPtr.Zero;
                if (ea(fac, idx, out ad) != S_OK || ad == IntPtr.Zero) break;
                IntPtr db = Marshal.AllocHGlobal(512);
                for (int k = 0; k < 512; k++) Marshal.WriteByte(db, (int)k, 0);
                int dhr = GetFn<AdapterGetDesc1Fn>(ad, 10)(ad, db);
                string dn = dhr == S_OK ? Marshal.PtrToStringUni(db) : "?";
                int vendor = dhr == S_OK ? Marshal.ReadInt32(db, 256) : -1;
                Marshal.FreeHGlobal(db);
                ads[n] = ad; names[n] = dn; vendors[n] = vendor;
                Log("ADAPTER idx=" + idx + " vendor=0x" + vendor.ToString("X4") + " \"" + dn + "\"");
                n++;
            }
            int wantIdx = -1, wantVendor = 0;
            if (adapterSpec == "nvidia") wantVendor = 0x10DE;
            else if (adapterSpec == "intel") wantVendor = 0x8086;
            else if (adapterSpec == "amd") wantVendor = 0x1002;
            else if (adapterSpec != "auto" && adapterSpec.Length > 0) { int v; if (int.TryParse(adapterSpec, out v)) wantIdx = v; }
            if (wantIdx >= 0) { if (wantIdx < n) pickIdx = wantIdx; }
            else if (wantVendor != 0) { for (int i = 0; i < n; i++) if (vendors[i] == wantVendor) { pickIdx = i; break; } }
            else {
                for (int i = 0; i < n; i++) if (vendors[i] == 0x10DE) { pickIdx = i; break; }
                if (pickIdx < 0) for (int i = 0; i < n; i++) if (vendors[i] == 0x8086) { pickIdx = i; break; }
                if (pickIdx < 0 && n > 0) pickIdx = 0;
            }
            if (pickIdx >= 0) {
                chosen = ads[pickIdx];
                keepAdapter = chosen; Marshal.AddRef(keepAdapter);
                Log("ADAPTER selected idx=" + pickIdx + " vendor=0x" + vendors[pickIdx].ToString("X4") + " \"" + names[pickIdx] + "\" spec=" + adapterSpec);
            } else Log("WARN no_adapter_matched spec=" + adapterSpec);
            for (int i = 0; i < n; i++) if (i != pickIdx) Release(ads[i]);
            Release(fac);
        }
        int hr = 0, fl = 0;
        if (chosen != IntPtr.Zero) {
            hr = D3D11CreateDevice(chosen, 0, IntPtr.Zero, D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT,
                IntPtr.Zero, 0, D3D11_SDK_VERSION, out device, out fl, out context);
            if (hr != S_OK) {
                Log("WARN d3d11_video_device_failed hr=" + Hr(hr) + " retry BGRA-only");
                hr = D3D11CreateDevice(chosen, 0, IntPtr.Zero, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                    IntPtr.Zero, 0, D3D11_SDK_VERSION, out device, out fl, out context);
            }
            Release(chosen);
        } else {
            hr = D3D11CreateDevice(IntPtr.Zero, 1, IntPtr.Zero, D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT,
                IntPtr.Zero, 0, D3D11_SDK_VERSION, out device, out fl, out context);
            if (hr != S_OK) {
                Log("WARN d3d11_video_device_failed hr=" + Hr(hr) + " retry BGRA-only");
                hr = D3D11CreateDevice(IntPtr.Zero, 1, IntPtr.Zero, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                    IntPtr.Zero, 0, D3D11_SDK_VERSION, out device, out fl, out context);
            }
        }
        if (hr != S_OK || device == IntPtr.Zero || context == IntPtr.Zero) { Log("ERROR d3d11_create hr=" + Hr(hr)); return false; }
        Log("D3D11 device hr=" + Hr(hr) + " fl=0x" + fl.ToString("X"));

        Guid igd = IID_IDXGIDevice;
        int qhr = GetFn<QueryInterfaceFn>(device, 0)(device, ref igd, out dxgiDevice);
        if (qhr != S_OK || dxgiDevice == IntPtr.Zero) { Log("ERROR qi_idxgidevice hr=" + Hr(qhr)); return false; }
        try {
            IntPtr devAdapter = IntPtr.Zero;
            if (GetFn<GetAdapterFn>(dxgiDevice, 7)(dxgiDevice, out devAdapter) == S_OK && devAdapter != IntPtr.Zero) {
                IntPtr db = Marshal.AllocHGlobal(512);
                for (int k = 0; k < 512; k++) Marshal.WriteByte(db, k, 0);
                string dn = GetFn<AdapterGetDesc1Fn>(devAdapter, 10)(devAdapter, db) == S_OK ? Marshal.PtrToStringUni(db) : "?";
                Marshal.FreeHGlobal(db);
                Log("D3D11 device adapter=\"" + dn + "\"");
                Release(devAdapter);
            }
        } catch { }
        IntPtr winrtDev = IntPtr.Zero;
        int whr = CreateDirect3D11DeviceFromDXGIDevice(dxgiDevice, out winrtDev);
        if (whr != S_OK || winrtDev == IntPtr.Zero) { Log("ERROR create_winrt_device hr=" + Hr(whr)); return false; }
        object devObj = Marshal.GetObjectForIUnknown(winrtDev);
        Marshal.Release(winrtDev);
        direct3DDevice = devObj as IDirect3DDevice;
        if (direct3DDevice == null) { Log("ERROR cast_winrt_device"); return false; }
        return true;
    }

    // =====================================================================================
    //  WGC capture item + pool/session
    // =====================================================================================
    bool CreateCaptureItem() {
        IntPtr monitor = MonitorFromPoint(new POINT { X = 0, Y = 0 }, 1);
        IntPtr hstr = IntPtr.Zero;
        int hr = WindowsCreateString("Windows.Graphics.Capture.GraphicsCaptureItem", 44, out hstr);
        IntPtr factory = IntPtr.Zero;
        if (hr == S_OK) {
            Guid iidInterop = IID_IGraphicsCaptureItemInterop;
            hr = RoGetActivationFactory(hstr, ref iidInterop, out factory);
            WindowsDeleteString(hstr);
        }
        if (hr != S_OK || factory == IntPtr.Zero) { Log("ERROR wgc_activation_factory hr=" + Hr(hr)); return false; }
        // 1.7.1: per-window WGC capture (CreateForWindow) when --window <hwnd> is given; on failure fall back to
        // monitor capture (Java then drives region = window rect, "plan A") and logs the reason.
        if (windowArg != 0) {
            IntPtr hwnd = new IntPtr(windowArg);
            IntPtr witem = IntPtr.Zero;
            Guid iidW = IID_IGraphicsCaptureItem;
            int whr = GetFn<CreateForWindowFn>(factory, 3)(factory, hwnd, ref iidW, out witem);
            if (whr == S_OK && witem != IntPtr.Zero) {
                object wobj = Marshal.GetObjectForIUnknown(witem);
                Release(witem);
                item = wobj as GraphicsCaptureItem;
                if (item != null) {
                    SizeInt32 wsz;
                    try { wsz = item.Size; } catch (Exception ex) { Log("[win] capture window item size error " + ex.Message); wsz = new SizeInt32(); }
                    if (wsz.Width > 0 && wsz.Height > 0) {
                        winCaptureActive = true;
                        srcW = wsz.Width; srcH = wsz.Height;
                        width = Math.Max(2, srcW & ~1); height = Math.Max(2, srcH & ~1);
                        Release(factory);
                        Log("[win] capture window item ok hwnd=0x" + windowArg.ToString("X") + " " + srcW + "x" + srcH + " (mode=window)");
                        return true;
                    }
                    Log("[win] capture window item bad size " + wsz.Width + "x" + wsz.Height + " -> fallback rect");
                    item = null;
                } else {
                    Log("[win] capture window item cast failed -> fallback rect");
                }
            } else {
                Log("[win] capture window item failed hr=" + Hr(whr) + " hwnd=0x" + windowArg.ToString("X") + " -> fallback rect");
            }
        }
        IntPtr itemPtr = IntPtr.Zero;
        Guid iidItem = IID_IGraphicsCaptureItem;
        hr = GetFn<CreateForMonitorFn>(factory, 4)(factory, monitor, ref iidItem, out itemPtr);
        Release(factory);
        if (hr != S_OK || itemPtr == IntPtr.Zero) { Log("ERROR wgc_create_for_monitor hr=" + Hr(hr)); return false; }
        object itemObj = Marshal.GetObjectForIUnknown(itemPtr);
        Release(itemPtr);
        item = itemObj as GraphicsCaptureItem;
        if (item == null) { Log("ERROR wgc_item_cast_failed"); return false; }
        SizeInt32 sz;
        try { sz = item.Size; } catch (Exception e) { Log("ERROR wgc_item_size " + e.Message); return false; }
        srcW = sz.Width; srcH = sz.Height;
        if (srcW <= 0 || srcH <= 0) { Log("ERROR bad_item_size " + srcW + "x" + srcH); return false; }
        int ow = outWidthArg > 0 ? outWidthArg : srcW;
        int oh = outHeightArg > 0 ? outHeightArg : srcH;
        width = Math.Max(2, ow & ~1);
        height = Math.Max(2, oh & ~1);
        return true;
    }

    void OnFrameArrived(Direct3D11CaptureFramePool sender, object args) {
        try {

            // 1.6.4: this callback is the single source of truth for "content fps". It runs at the WGC event rate,
            // independent of the main loop, of effFps pacing and of whether frames get accepted or dropped:
            //  - record the event time exactly once per FrameArrived (raw, pre-throttle) for the fps estimate;
            //  - drain all queued frames, keep only the newest (older ones disposed immediately);
            //  - accept it into pendingFrame only if >= 0.8/effFps since the last accept; otherwise dispose it at once.
            //    Every WGC frame is therefore returned to the pool inside this callback — the pool can never
            //    back-pressure the event stream (the 1.6.3 self-limiting loop came from holding a pending frame for
            //    the pacing interval, which stalled FrameArrived until the main loop consumed it).
            long evNow = Now100();
            if (sawRawFrame && evNow - lastRawArrival100 >= 10000000L) Interlocked.Exchange(ref resumeFromStatic, 1); // 1.7.7: >=1s quiet -> next frame is a real resume
            rawArrivalTimes[rawArrivalIdx & 255] = evNow;
            rawArrivalIdx++;
            lastRawArrival100 = evNow;
            sawRawFrame = true;

            Direct3D11CaptureFrame newest = null;
            for (int n = 0; n < 64; n++) {
                Direct3D11CaptureFrame nf = sender.TryGetNextFrame();
                if (nf == null) break;
                if (newest != null) { try { newest.Dispose(); } catch { } Interlocked.Increment(ref winSkip); Interlocked.Increment(ref totSkips); }
                newest = nf;
            }
            if (newest != null) {
                long now2 = Now100();
                long lastAcc = Interlocked.Read(ref lastAccept100);
                long minGap = (effPeriod100 * 4) / 5;   // 1.6.4: effPeriod100 is updated by the main loop (effective fps)
                if (lastAcc != 0 && now2 - lastAcc < minGap) {
                    // content is arriving faster than the current effFps allows (e.g. 120 Hz content with cap 60):
                    // drop this frame immediately; it still counted as a raw arrival above.
                    try { newest.Dispose(); } catch { }
                    Interlocked.Increment(ref winSkip); Interlocked.Increment(ref totSkips);
                } else {
                    Interlocked.Exchange(ref lastAccept100, now2);
                    Direct3D11CaptureFrame old = Interlocked.Exchange(ref pendingFrame, newest);
                    if (old != null) { try { old.Dispose(); } catch { } Interlocked.Increment(ref winSkip); Interlocked.Increment(ref totSkips); }
                    frameSignal.Set();
                }
            }
        } catch (Exception ex) {
            handlerErrors++;
            Log("WARN wgc_frame_arrived " + ex.Message);
        }
    }

    bool StartSession(out int hr) {
        hr = 0;
        try {
            SizeInt32 sz = new SizeInt32();
            sz.Width = srcW; sz.Height = srcH;
            pool = Direct3D11CaptureFramePool.CreateFreeThreaded(direct3DDevice, DirectXPixelFormat.B8G8R8A8UIntNormalized, 4, sz);
            pool.FrameArrived += OnFrameArrived;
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
            Log("WARN start_session_exception " + e.Message);
            hr = -1;
            return false;
        }
    }

    bool ReinitSession() {
        try { if (pool != null) pool.FrameArrived -= OnFrameArrived; } catch { }
        try { if (session != null) session.Dispose(); } catch { }
        try { if (pool != null) pool.Dispose(); } catch { }
        Direct3D11CaptureFrame old = Interlocked.Exchange(ref pendingFrame, null);
        if (old != null) { try { old.Dispose(); } catch { } }
        session = null; pool = null;
        Thread.Sleep(150);
        int hr;
        if (!StartSession(out hr)) return false;
        Log("REINIT wgc_session ok cursor_off=" + cursorOff + " border_off=" + borderOff);
        return true;
    }

    // =====================================================================================
    //  D3D11 VideoProcessor: BGRA texture -> NV12 textures (Nv12Buffers ring for pipelined encode)
    // =====================================================================================
    bool InitVideoProcessor(out int err) { return InitVideoProcessor(out err, false); }

    // reuseBgra=true: runtime geometry change - keep bgraTex (it still holds the last captured BGRA frame) and only
    // rebuild the NV12 outputs / VP enumerator+processor / views for the new output size.
    bool InitVideoProcessor(out int err, bool reuseBgra) {
        err = 0;
        try {
            // release the previous VP interface pointers (safe on first call: all null)
            Release(vp); Release(vpEnum); Release(bgraInputView);
            for (int i = 0; i < Nv12Buffers; i++) { Release(nv12View[i]); Release(nv12Tex[i]); nv12View[i] = IntPtr.Zero; nv12Tex[i] = IntPtr.Zero; }
            Release(videoContext); Release(videoDevice);
            vp = vpEnum = bgraInputView = videoContext = videoDevice = IntPtr.Zero;
            if (!reuseBgra) { Release(bgraTex); bgraTex = IntPtr.Zero; }

            Guid iidvd = IID_ID3D11VideoDevice;
            int hr = GetFn<QueryInterfaceFn>(device, 0)(device, ref iidvd, out videoDevice);
            if (hr != S_OK || videoDevice == IntPtr.Zero) { err = hr; Log("WARN vp_qid_device hr=" + Hr(hr)); return false; }
            Guid iidvc = IID_ID3D11VideoContext;
            hr = GetFn<QueryInterfaceFn>(context, 0)(context, ref iidvc, out videoContext);
            if (hr != S_OK || videoContext == IntPtr.Zero) { err = hr; Log("WARN vp_qid_context hr=" + Hr(hr)); return false; }

            var createTex = GetFn<CreateTexture2DFn>(device, 5);
            Texture2DDesc od = new Texture2DDesc();
            od.Width = (uint)width; od.Height = (uint)height; od.MipLevels = 1; od.ArraySize = 1;
            od.Format = DXGI_FORMAT_NV12; od.SampleCount = 1; od.SampleQuality = 0;
            od.Usage = 0; od.BindFlags = D3D11_BIND_RENDER_TARGET; od.CPUAccessFlags = 0; od.MiscFlags = 0;
            for (int i = 0; i < Nv12Buffers; i++) {
                hr = createTex(device, ref od, IntPtr.Zero, out nv12Tex[i]);
                if (hr != S_OK || nv12Tex[i] == IntPtr.Zero) { err = hr; Log("WARN vp_output_tex[" + i + "] hr=" + Hr(hr)); return false; }
            }
            if (!reuseBgra || bgraTex == IntPtr.Zero) {
                Texture2DDesc bd = new Texture2DDesc();
                bd.Width = (uint)srcW; bd.Height = (uint)srcH; bd.MipLevels = 1; bd.ArraySize = 1;
                bd.Format = DXGI_FORMAT_B8G8R8A8_UNORM; bd.SampleCount = 1; bd.SampleQuality = 0;
                bd.Usage = 0; bd.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE; bd.CPUAccessFlags = 0; bd.MiscFlags = 0;
                hr = createTex(device, ref bd, IntPtr.Zero, out bgraTex);
                if (hr != S_OK || bgraTex == IntPtr.Zero) { err = hr; Log("WARN vp_bgra_tex hr=" + Hr(hr)); return false; }
            }
            // 1.6.2: scene-change diff sampler (8 single-row GPU copies into a small staging texture; guarded: if it
            // fails the helper still works, only scene-change IDR falls back to resume-after-idle detection).
            // 1.7.7: the diff sampler is created lazily in TryInitDiff() (called from SampleChange; retried every
            // 2 s on failure, WARN diff_* logs the failing step) so it always matches the current bgraTex/srcW.
            VPContentDesc cd = new VPContentDesc();
            cd.InputFrameFormat = 0; cd.InNum = (uint)targetFps; cd.InDen = 1;
            cd.InputWidth = (uint)srcW; cd.InputHeight = (uint)srcH;
            cd.OutNum = (uint)targetFps; cd.OutDen = 1; cd.OutputWidth = (uint)width; cd.OutputHeight = (uint)height; cd.Usage = 0;
            hr = GetFn<CreateVPEnumFn>(videoDevice, 10)(videoDevice, ref cd, out vpEnum);
            if (hr != S_OK || vpEnum == IntPtr.Zero) { err = hr; Log("WARN vp_enum hr=" + Hr(hr)); return false; }
            uint fin = 0, fout = 0;
            int hr1 = GetFn<CheckVPFormatFn>(vpEnum, 8)(vpEnum, DXGI_FORMAT_B8G8R8A8_UNORM, out fin);
            int hr2 = GetFn<CheckVPFormatFn>(vpEnum, 8)(vpEnum, DXGI_FORMAT_NV12, out fout);
            Log("VP formats bgra=" + Hr(hr1) + "/0x" + fin.ToString("X") + " nv12=" + Hr(hr2) + "/0x" + fout.ToString("X"));
            if ((fin & 1) == 0 || (fout & 2) == 0) { Log("ERROR vp_format_unsupported"); err = -1; return false; }

            vpCreateInputView = GetFn<CreateVPInputViewFn>(videoDevice, 8);
            VPInputViewDesc ivd0 = new VPInputViewDesc();
            ivd0.ViewDimension = 1; ivd0.MipSlice = 0; ivd0.ArraySlice = 0;
            hr = vpCreateInputView(videoDevice, bgraTex, vpEnum, ref ivd0, out bgraInputView);
            if (hr != S_OK || bgraInputView == IntPtr.Zero) { err = hr; Log("WARN vp_input_view_init hr=" + Hr(hr)); return false; }

            hr = GetFn<CreateVPFn>(videoDevice, 4)(videoDevice, vpEnum, 0, out vp);
            if (hr != S_OK || vp == IntPtr.Zero) { err = hr; Log("WARN vp_create hr=" + Hr(hr)); return false; }
            for (int i = 0; i < Nv12Buffers; i++) {
                VPOutputViewDesc ovd = new VPOutputViewDesc();
                ovd.ViewDimension = 1; ovd.MipSlice = 0;
                hr = GetFn<CreateVPOutputViewFn>(videoDevice, 9)(videoDevice, nv12Tex[i], vpEnum, ref ovd, out nv12View[i]);
                if (hr != S_OK || nv12View[i] == IntPtr.Zero) { err = hr; Log("WARN vp_output_view[" + i + "] hr=" + Hr(hr)); return false; }
            }

            GetFn<VPSetFrameFormatFn>(videoContext, 27)(videoContext, vp, 0, 0); // progressive
            VPColorSpace inCs = new VPColorSpace(); inCs.Value = 0; // RGB full range
            GetFn<VPSetColorSpaceFn>(videoContext, 28)(videoContext, vp, 0, ref inCs);
            VPColorSpace outCs = new VPColorSpace(); outCs.Value = 0x10; // BT.601 nominal range (nv12)
            GetFn<VPSetOutputColorSpaceFn>(videoContext, 15)(videoContext, vp, ref outCs);
            // Source rect: the whole captured frame (scaled to width x height) or, in region mode, only the selected
            // rectangle at 1:1 (regionW/H == output width/height, no scaling).
            VPRect sr = new VPRect();
            if (regionW > 0) { sr.Left = regionX; sr.Top = regionY; sr.Right = regionX + regionW; sr.Bottom = regionY + regionH; }
            else { sr.Left = 0; sr.Top = 0; sr.Right = srcW; sr.Bottom = srcH; }
            GetFn<VPSetRectFn>(videoContext, 30)(videoContext, vp, 0, 1, ref sr);
            VPRect dr = new VPRect(); dr.Left = 0; dr.Top = 0; dr.Right = width; dr.Bottom = height;
            GetFn<VPSetRectFn>(videoContext, 31)(videoContext, vp, 0, 1, ref dr);

            vpBlt = GetFn<VPBltFn>(videoContext, 53);
            vpCopyResource = GetFn<CopyResourceFn>(context, 47);
            Log("VP ready src=" + srcW + "x" + srcH + " out=" + width + "x" + height);
            return true;
        } catch (Exception ex) {
            Log("WARN vp_exception " + ex.Message);
            return false;
        }
    }

    // =====================================================================================
    //  MF hardware encoder
    // =====================================================================================
    int GetU32(IntPtr obj, Guid key, out uint v) { Guid k = key; return GetFn<GetU32Fn>(obj, 7)(obj, ref k, out v); }
    int GetU64(IntPtr obj, Guid key, out ulong v) { Guid k = key; return GetFn<GetU64Fn>(obj, 8)(obj, ref k, out v); }
    int GetGuidAttr(IntPtr obj, Guid key, out Guid v) { Guid k = key; return GetFn<GetGuidFn>(obj, 10)(obj, ref k, out v); }
    int SetU32(IntPtr obj, Guid key, uint v) { Guid k = key; return GetFn<SetU32Fn>(obj, 21)(obj, ref k, v); }
    int SetU64(IntPtr obj, Guid key, ulong v) { Guid k = key; return GetFn<SetU64Fn>(obj, 22)(obj, ref k, v); }
    int SetGuidAttr(IntPtr obj, Guid key, Guid v) { Guid k = key; Guid vv = v; return GetFn<SetGuidFn>(obj, 24)(obj, ref k, ref vv); }

    string GetAllocStringAttr(IntPtr obj, Guid key) {
        Guid k = key; IntPtr str; uint len;
        int hr = GetFn<GetAllocStringFn>(obj, 13)(obj, ref k, out str, out len);
        if (hr != S_OK || str == IntPtr.Zero) return null;
        try { return Marshal.PtrToStringUni(str); } finally { Marshal.FreeCoTaskMem(str); }
    }

    byte[] GetBlobAttr(IntPtr obj, Guid key) {
        Guid k = key; uint size = 0;
        int hr = GetFn<GetBlobSizeFn>(obj, 14)(obj, ref k, out size);
        if (hr != S_OK || size == 0 || size > 16 * 1024 * 1024) return null;
        IntPtr buf = Marshal.AllocHGlobal((int)size);
        try {
            k = key; uint outLen = 0;
            hr = GetFn<GetBlobFn>(obj, 15)(obj, ref k, buf, size, out outLen);
            if (hr != S_OK) return null;
            byte[] data = new byte[outLen];
            Marshal.Copy(buf, data, 0, (int)outLen);
            return data;
        } finally { Marshal.FreeHGlobal(buf); }
    }

    static ulong Pack2(uint hi, uint lo) { return ((ulong)hi << 32) | lo; }
    static string Hex(byte[] d, int max) {
        if (d == null) return "(null)";
        int n = Math.Min(d.Length, max);
        System.Text.StringBuilder sb = new System.Text.StringBuilder();
        for (int i = 0; i < n; i++) sb.Append(d[i].ToString("X2"));
        if (d.Length > max) sb.Append("...");
        return sb.ToString();
    }

    bool InitEncoder() {
        int hr;
        // DXGI device manager around the same D3D11 device (shared by WGC, VideoProcessor and the MFT)
        hr = MFCreateDXGIDeviceManager(out resetToken, out dxgiManager);
        Log("MFCreateDXGIDeviceManager hr=" + Hr(hr));
        if (hr != S_OK || dxgiManager == IntPtr.Zero) return false;
        // pUnkDevice is the ID3D11Device (IUnknown of the D3D11 device; the manager QIs it for IDXGIDevice internally)
        // vtable: CloseDeviceHandle(3) GetVideoService(4) LockDevice(5) OpenDeviceHandle(6) ResetDevice(7) TestDevice(8) UnlockDevice(9)
        hr = GetFn<ResetDeviceFn>(dxgiManager, 7)(dxgiManager, device, resetToken);
        Log("IMFDXGIDeviceManager.ResetDevice hr=" + Hr(hr));
        if (hr != S_OK) return false;
        curBitrate = bitrateArg;
        return CreateAndStartMft();
    }

    // Drops the current MFT instance + its stream state (used by runtime geometry changes). The DXGI device manager
    // stays alive on the same D3D11 device.
    void ReleaseMft() {
        Release(eventGen); Release(codecApi); Release(mft); Release(attrStore);
        eventGen = codecApi = mft = attrStore = IntPtr.Zero;
        evNeedInput = evHaveOutput = evDrainComplete = false;
        draining = false;
        mftProvidesSamples = false;
        outCbSize = 0;
        cachedSeqHeader = null;
        lastAuBytes = null;   // never republish an AU from the previous stream/geometry/region
        streamSpsSent = false; // next stream starts with SPS/PPS + IDR again
    }

    void ReleaseVideoProcessor() {
        Release(bgraInputView); Release(vp); Release(vpEnum);
        for (int i = 0; i < Nv12Buffers; i++) { Release(nv12View[i]); Release(nv12Tex[i]); nv12View[i] = IntPtr.Zero; nv12Tex[i] = IntPtr.Zero; }
        Release(bgraTex);
        Release(videoContext); Release(videoDevice);
        bgraInputView = vp = vpEnum = bgraTex = videoContext = videoDevice = IntPtr.Zero;
        pendingSet = false;
    }

    // Creates (or re-creates after a runtime geometry change) the hardware H.264 MFT with the current width/height/fps
    // and starts streaming.
    bool CreateAndStartMft() {
        int hr;
        // enumerate hardware H.264 encoder MFTs
        IntPtr actives = IntPtr.Zero; uint count = 0;
        Guid cat = MFT_CATEGORY_VIDEO_ENCODER;
        IntPtr regOut = Marshal.AllocHGlobal(Marshal.SizeOf(typeof(MftRegTypeInfo)));
        MftRegTypeInfo rti = new MftRegTypeInfo(); rti.major = MFMediaType_Video; rti.sub = MFVideoFormat_H264;
        Marshal.StructureToPtr(rti, regOut, false);
        try {
            hr = MFTEnumEx(ref cat, 4 /* HARDWARE */ | 0x40 /* SORTANDFILTER */, IntPtr.Zero, regOut, out actives, out count);
        } finally { Marshal.FreeHGlobal(regOut); }
        Log("MFTEnumEx(H264 encoders, HARDWARE) hr=" + Hr(hr) + " count=" + count);
        if (hr != S_OK || count == 0 || actives == IntPtr.Zero) { Log("ERROR no_h264_hw_mft"); return false; }

        // score: explicit --mft match > NVIDIA > Intel > first
        int pick = -1; int pickScore = -1;
        string[] names = new string[count];
        for (uint i = 0; i < count; i++) {
            IntPtr act = Marshal.ReadIntPtr(actives, (int)i * IntPtr.Size);
            string nm = GetAllocStringAttr(act, MFT_FRIENDLY_NAME);
            if (nm == null) nm = "(no name)";
            names[i] = nm;
            Log("MFT[" + i + "] \"" + nm + "\"");
            int score = 0;
            if (mftPref != null && mftPref.Length > 0) {
                if (nm.IndexOf(mftPref, StringComparison.OrdinalIgnoreCase) >= 0) score = 100;
            } else {
                if (nm.IndexOf("NVIDIA", StringComparison.OrdinalIgnoreCase) >= 0) score = 30;
                else if (nm.IndexOf("Intel", StringComparison.OrdinalIgnoreCase) >= 0) score = 20;
                else score = 10;
            }
            if (score > pickScore) { pickScore = score; pick = (int)i; }
        }
        if (pick < 0 || pickScore == 0) {
            for (uint i = 0; i < count; i++) Release(Marshal.ReadIntPtr(actives, (int)i * IntPtr.Size));
            Marshal.FreeCoTaskMem(actives);
            Log("ERROR no_matching_mft pref=" + mftPref);
            return false;
        }
        IntPtr pickAct = Marshal.ReadIntPtr(actives, pick * IntPtr.Size);
        string pickName = names[pick];
        Guid iidT = IID_IMFTransform;
        hr = GetFn<ActivateFn>(pickAct, 33)(pickAct, ref iidT, out mft);
        for (uint i = 0; i < count; i++) Release(Marshal.ReadIntPtr(actives, (int)i * IntPtr.Size));
        Marshal.FreeCoTaskMem(actives);
        if (hr != S_OK || mft == IntPtr.Zero) { Log("ERROR mft_activate hr=" + Hr(hr)); return false; }
        mftName = pickName;
        Log("MFT selected \"" + mftName + "\" ptr=0x" + mft.ToString("X"));

        // unlock async MFT (required before streaming a hardware MFT)
        hr = GetFn<GetAttrsFn>(mft, 8)(mft, out attrStore);
        if (hr == S_OK && attrStore != IntPtr.Zero) {
            uint async = 0;
            int ahr = GetU32(attrStore, MF_TRANSFORM_ASYNC, out async);
            Log("MFT MF_TRANSFORM_ASYNC hr=" + Hr(ahr) + " value=" + async);
            if (ahr == S_OK && async != 0) {
                int uhr = SetU32(attrStore, MF_TRANSFORM_ASYNC_UNLOCK, 1);
                Log("MFT unlock async hr=" + Hr(uhr));
                Guid iidEv = IID_IMFMediaEventGenerator;
                int ehr = GetFn<QueryInterfaceFn>(mft, 0)(mft, ref iidEv, out eventGen);
                Log("MFT QI IMFMediaEventGenerator hr=" + Hr(ehr));
                if (ehr != S_OK) eventGen = IntPtr.Zero;
                else Log("MFT async event mode enabled (METransformNeedInput/HaveOutput)");
            }
        } else Log("WARN mft_get_attributes hr=" + Hr(hr));

        // ICodecAPI (rate control, force keyframe)
        Guid iidC = IID_ICodecAPI;
        hr = GetFn<QueryInterfaceFn>(mft, 0)(mft, ref iidC, out codecApi);
        Log("MFT QI ICodecAPI hr=" + Hr(hr));
        if (hr != S_OK) codecApi = IntPtr.Zero;

        gopFrames = gopArg > 0 ? gopArg : Math.Max(10, targetFps * 10); // 1.6.2: GOP 10 s at every fps (120/144 included; scene-change IDR is extra)

        // rate control / low latency / GOP must be set before SetOutputType on several encoders
        ApplyCodecParams();
        // type negotiation
        if (!NegotiateTypes()) { Log("ERROR mft_type_negotiation"); return false; }

        // read current output type: log properties + SPS/PPS extradata
        IntPtr outType;
        hr = GetFn<GetCurrentTypeFn>(mft, 18)(mft, 0, out outType);
        if (hr == S_OK && outType != IntPtr.Zero) {
            Guid sub; string subStr = "?";
            if (GetGuidAttr(outType, MT_SUBTYPE, out sub) == S_OK) subStr = sub.ToString();
            ulong fs = 0, fr = 0; uint br = 0, prof = 0;
            GetU64(outType, MT_FRAME_SIZE, out fs); GetU64(outType, MT_FRAME_RATE, out fr); GetU32(outType, MT_AVG_BITRATE, out br);
            int phr = GetU32(outType, MT_MPEG2_PROFILE, out prof);
            Log("MFT output type: subtype=" + subStr + " frame=" + ((uint)(fs >> 32)) + "x" + ((uint)(fs & 0xFFFFFFFF)) + " fps=" + ((uint)(fr >> 32)) + "/" + ((uint)(fr & 0xFFFFFFFF))
                + " bitrate=" + br + " profile=" + (phr == S_OK ? prof.ToString() : "n/a"));
            byte[] seqh = GetBlobAttr(outType, MT_MPEG_SEQUENCE_HEADER);
            if (seqh != null && seqh.Length > 0) {
                cachedSeqHeader = seqh;
                Log("MFT sequence header len=" + seqh.Length + " hex=" + Hex(seqh, 48));
            } else Log("MFT output type has no MF_MT_MPEG_SEQUENCE_HEADER yet");
            Release(outType);
        } else Log("WARN get_output_current_type hr=" + Hr(hr));

        // stream info
        IntPtr info = Marshal.AllocHGlobal(64);
        for (int k = 0; k < 64; k++) Marshal.WriteByte(info, k, 0);
        hr = GetFn<GetStreamInfoFn>(mft, 7)(mft, 0, info);
        uint outFlags = (uint)Marshal.ReadInt32(info, 0), cbSize = (uint)Marshal.ReadInt32(info, 4), cbAlign = (uint)Marshal.ReadInt32(info, 8);
        Log("MFT output stream info hr=" + Hr(hr) + " flags=0x" + outFlags.ToString("X") + " cbSize=" + cbSize + " cbAlign=" + cbAlign);
        mftProvidesSamples = (outFlags & 0x300) != 0;
        outCbSize = cbSize > 0 ? cbSize : 4 * 1024 * 1024;
        for (int k = 0; k < 64; k++) Marshal.WriteByte(info, k, 0);
        hr = GetFn<GetStreamInfoFn>(mft, 6)(mft, 0, info);
        Log("MFT input stream info hr=" + Hr(hr) + " flags=0x" + ((uint)Marshal.ReadInt32(info, 4)).ToString("X") + " cbSize=" + Marshal.ReadInt32(info, 8));
        Marshal.FreeHGlobal(info);

        // hand the D3D device manager to the MFT
        hr = GetFn<ProcessMessageFn>(mft, 23)(mft, 2 /* MFT_MESSAGE_SET_D3D_MANAGER */, dxgiManager);
        Log("MFT ProcessMessage(SET_D3D_MANAGER) hr=" + Hr(hr));
        if (hr != S_OK) { Log("ERROR set_d3d_manager_failed"); return false; }

        // begin streaming
        hr = GetFn<ProcessMessageFn>(mft, 23)(mft, 0x10000000 /* NOTIFY_BEGIN_STREAMING */, IntPtr.Zero);
        Log("MFT ProcessMessage(BEGIN_STREAMING) hr=" + Hr(hr));
        hr = GetFn<ProcessMessageFn>(mft, 23)(mft, 0x10000003 /* NOTIFY_START_OF_STREAM */, IntPtr.Zero);
        Log("MFT ProcessMessage(START_OF_STREAM) hr=" + Hr(hr));
        PumpEvents();
        Log("MFT initial events: needInput=" + evNeedInput + " haveOutput=" + evHaveOutput);
        return true;
    }

    // Runtime geometry change (driven by the shared-memory control block: w@88, h@92, fps@96, gen@100; ack@104).
    // Re-creates the VideoProcessor output + the hardware MFT on the SAME D3D11 device/DXGI device manager, so the
    // helper process (and its ~5s spawn) is not restarted when the controller requests a different quality tier.
    // Rebuilds the output pipeline (VP NV12 textures + hardware MFT) for a new encoded size / fps. Region/geom state is
    // owned by the callers (ApplyGeometry / ApplyRegion); this only does the ~100-150 ms reinit on the same device.
    bool RebuildOutput(int nw, int nh, int nf) {
        Direct3D11CaptureFrame staleF = Interlocked.Exchange(ref pendingFrame, null);
        if (staleF != null) { try { staleF.Dispose(); } catch { } }
        ReleaseMft();
        width = nw; height = nh; targetFps = nf;
        if (effFps > targetFps) { effFps = Math.Max(1, targetFps); effPeriod100 = Math.Max(10000L, 10000000L / Math.Max(1, effFps)); }
        dur100ns = 10000000L / targetFps;
        periodTicks = Stopwatch.Frequency / targetFps;
        if (keepBusyArg == 2 && targetFps < 90) StopGpuKeepBusy();
        gridEpoch100 = Now100(); gridSlot = 0; gridPeriod100 = 10000000L / Math.Max(1, targetFps);
        gopFrames = gopArg > 0 ? gopArg : Math.Max(10, targetFps * 10); // 1.6.2: GOP 10 s at every fps (120/144 included; scene-change IDR is extra)
        pendingSet = false;
        int err;
        if (!InitVideoProcessor(out err, true)) { Log("ERROR geometry vp_init hr=" + Hr(err)); return false; }
        if (!CreateAndStartMft()) { Log("ERROR geometry mft_init"); return false; }
        // regenerate one NV12 frame from the retained BGRA texture so the new stream starts with real desktop content
        nv12Cur = 0;
        VPStream stream = new VPStream();
        stream.Enable = 1;
        stream.pInputSurface = bgraInputView;
        int bhr = vpBlt(videoContext, vp, nv12View[nv12Cur], 0, 1, ref stream);
        hasLastNv12 = (bhr == S_OK);
        forceIdrPending = true; forceIdrImmediate = true; // first frame of the new stream must be an IDR with the new SPS/PPS (bypass 2s gate)
        if (view != null) {
            view.Write(8, (uint)width);
            view.Write(12, (uint)height);
            view.Write(16, (uint)targetFps);
            Thread.MemoryBarrier();
        }
        return true;
    }

    bool ApplyGeometry(int nw, int nh, int nf, int gen) {
        long t0 = Stopwatch.GetTimestamp();
        nw = Math.Max(2, Math.Min(3840, nw & ~1));
        nh = Math.Max(2, Math.Min(2160, nh & ~1));
        nf = Math.Max(1, Math.Min(240, nf));
        // 1.7.1 window capture: output size follows the window item (srcW x srcH), not the requested tier size.
        if (winCaptureActive) { nw = Math.Max(2, srcW & ~1); nh = Math.Max(2, srcH & ~1); }
        geomW = nw; geomH = nh;
        // A sub-region survives a geometry (resolution/fps tier) change only while it still fits the requested size;
        // otherwise it falls back to full frame of the new geometry.
        bool regionKeep = regionW > 0 && regionW <= nw && regionH <= nh;
        if (regionW > 0 && !regionKeep) {
            Log("CTRL region cleared by geometry " + nw + "x" + nh + " (was " + regionX + "," + regionY + "," + regionW + "x" + regionH + ")");
            regionX = regionY = regionW = regionH = 0;
        }
        int outW = regionKeep ? regionW : nw, outH = regionKeep ? regionH : nh;
        if (outW == width && outH == height && nf == targetFps) {
            if (view != null) { view.Write(8, (uint)width); view.Write(12, (uint)height); view.Write(16, (uint)nf); Thread.MemoryBarrier(); view.Write(104, gen); }
            Log("CTRL geometry applied " + outW + "x" + outH + "@" + nf + " (unchanged) gen=" + gen);
            return true;
        }
        Log("CTRL geometry " + width + "x" + height + "@" + targetFps + " -> " + outW + "x" + outH + "@" + nf + " region=" + (regionW > 0 ? regionX + "," + regionY + "," + regionW + "x" + regionH : "full") + " gen=" + gen);
        bool ok = RebuildOutput(outW, outH, nf);
        if (view != null) { Thread.MemoryBarrier(); view.Write(104, gen); }
        double ms = (Stopwatch.GetTimestamp() - t0) * 1000.0 / Stopwatch.Frequency;
        Log(string.Format(System.Globalization.CultureInfo.InvariantCulture, "CTRL geometry applied {0}x{1}@{2} in {3:F1}ms ok={4}", outW, outH, nf, ms, ok));
        return ok;
    }

    // Region request: encode only the source rect (x,y,w,h) of the captured frame (srcW x srcH). Output size becomes
    // the region size (1:1 crop, no scaling). w/h <= 0 or the whole screen => full-frame mode (output = geometry size,
    // the previous full-screen scaling behaviour). Handshake: control block x@112 y@116 w@120 h@124 gen@128 -> ack@132.
    bool ApplyRegion(int x, int y, int w, int h, int gen) {
        long t0 = Stopwatch.GetTimestamp();
        x = Math.Max(0, Math.Min(Math.Max(0, srcW - 2), x & ~1));
        y = Math.Max(0, Math.Min(Math.Max(0, srcH - 2), y & ~1));
        if (w <= 0 || h <= 0) { w = 0; h = 0; x = 0; y = 0; }
        else {
            w = Math.Min(w, srcW - x) & ~1;
            h = Math.Min(h, srcH - y) & ~1;
            if (w < 2 || h < 2) { w = 0; h = 0; x = 0; y = 0; }
            if (x == 0 && y == 0 && w >= srcW && h >= srcH) { w = 0; h = 0; }   // whole screen => full-frame mode
        }
        if (winCaptureActive) {
            regionX = regionY = regionW = regionH = 0;
            if (view != null) { try { view.Write(132, gen); } catch { } }
            Log("CTRL region ignored (window capture mode) gen=" + gen);
            return true;
        }
        bool same = (x == regionX && y == regionY && w == regionW && h == regionH);
        int outW = w > 0 ? w : geomW, outH = h > 0 ? h : geomH;
        Log("CTRL region " + (w > 0 ? x + "," + y + "," + w + "x" + h : "full") + " -> out " + outW + "x" + outH + " gen=" + gen + (same ? " (unchanged)" : ""));
        if (same) {
            if (view != null) { view.Write(132, gen); }
            Log("CTRL region applied unchanged in 0.0ms");
            return true;
        }
        int px = regionX, py = regionY, pw = regionW, ph = regionH;
        regionX = x; regionY = y; regionW = w; regionH = h;
        bool ok = RebuildOutput(outW, outH, targetFps);
        if (!ok) { regionX = px; regionY = py; regionW = pw; regionH = ph; }
        if (view != null) { Thread.MemoryBarrier(); view.Write(132, gen); }
        double ms = (Stopwatch.GetTimestamp() - t0) * 1000.0 / Stopwatch.Frequency;
        Log(string.Format(System.Globalization.CultureInfo.InvariantCulture, "CTRL region applied x={0} y={1} w={2} h={3} out={4}x{5} in {6:F1}ms ok={7}", regionX, regionY, regionW, regionH, width, height, ms, ok));
        return ok;
    }
    int VbvBytes() { return Math.Max(300000, (int)((long)curBitrate * vbvMsArg / 1000)); }

    int CodecSet(Guid api, uint value) {
        if (codecApi == IntPtr.Zero) return -1;
        Variant v = new Variant(); v.vt = 19 /* VT_UI4 */; v.v1 = new IntPtr((long)value);
        Guid a = api;
        return GetFn<CodecSetValueFn>(codecApi, 9)(codecApi, ref a, ref v);
    }

    void CodecSupport(string name, Guid api) {
        if (codecApi == IntPtr.Zero) return;
        Guid a = api;
        int sup = GetFn<CodecIsSupportedFn>(codecApi, 3)(codecApi, ref a);
        Guid b = api;
        int mod = GetFn<CodecIsModifiableFn>(codecApi, 4)(codecApi, ref b);
        Log("CodecAPI support " + name + " supported=" + Hr(sup) + " modifiable=" + Hr(mod));
    }

    void ApplyCodecParams() {
        if (codecApi == IntPtr.Zero) return;
        Log("CodecAPI AVEncCommonMeanBitRate(" + curBitrate + ") hr=" + Hr(CodecSet(CODECAPI_AVEncCommonMeanBitRate, (uint)curBitrate)));
        Log("CodecAPI RateControlMode(" + rcModeArg + ") hr=" + Hr(CodecSet(CODECAPI_AVEncCommonRateControlMode, (uint)rcModeArg)));
        Log("CodecAPI MaxBitRate(" + curBitrate + ") hr=" + Hr(CodecSet(CODECAPI_AVEncCommonMaxBitRate, (uint)curBitrate)));
        Log("CodecAPI DefaultBPictureCount(0) hr=" + Hr(CodecSet(CODECAPI_AVEncMPVDefaultBPictureCount, 0)));
        Log("CodecAPI CABAC(1) hr=" + Hr(CodecSet(CODECAPI_AVEncH264CABACEnable, 1)));
        Log("CodecAPI LowLatencyMode(1) hr=" + Hr(CodecSet(CODECAPI_AVLowLatencyMode, 1)));
        Log("CodecAPI GOPSize(" + gopFrames + ") hr=" + Hr(CodecSet(CODECAPI_AVEncMPVGOPSize, (uint)gopFrames)));
        // 250 ms VBV: a 1 s buffer let a scene change burst a huge IDR/P frame through the VBV and spike the send queue
        int buf = VbvBytes();
        Log("CodecAPI CommonBufferSize(" + buf + ") hr=" + Hr(CodecSet(CODECAPI_AVEncCommonBufferSize, (uint)buf)));
        if (qualityArg > 0) Log("CodecAPI CommonQuality(" + qualityArg + ") hr=" + Hr(CodecSet(CODECAPI_AVEncCommonQuality, (uint)qualityArg)));
        if (qvsArg > 0) Log("CodecAPI CommonQualityVsSpeed(" + qvsArg + ") hr=" + Hr(CodecSet(CODECAPI_AVEncCommonQualityVsSpeed, (uint)qvsArg)));
        if (scenarioArg > 0) Log("CodecAPI ScenarioInfo(" + scenarioArg + ") hr=" + Hr(CodecSet(CODECAPI_AVScenarioInfo, (uint)scenarioArg)));
        CodecSupport("AVEncCommonRateControlMode", CODECAPI_AVEncCommonRateControlMode);
        CodecSupport("AVEncCommonMeanBitRate", CODECAPI_AVEncCommonMeanBitRate);
        CodecSupport("AVEncCommonMaxBitRate", CODECAPI_AVEncCommonMaxBitRate);
        CodecSupport("AVEncCommonBufferSize", CODECAPI_AVEncCommonBufferSize);
        CodecSupport("AVEncCommonQuality", CODECAPI_AVEncCommonQuality);
        CodecSupport("AVEncCommonQualityVsSpeed", CODECAPI_AVEncCommonQualityVsSpeed);
        CodecSupport("AVScenarioInfo", CODECAPI_AVScenarioInfo);
        CodecSupport("AVEncH264CABACEnable", CODECAPI_AVEncH264CABACEnable);
        CodecSupport("AVLowLatencyMode", CODECAPI_AVLowLatencyMode);
        CodecSupport("AVEncMPVGOPSize", CODECAPI_AVEncMPVGOPSize);
        CodecSupport("AVEncMPVDefaultBPictureCount", CODECAPI_AVEncMPVDefaultBPictureCount);
        CodecSupport("AVEncVideoForceKeyFrame", CODECAPI_AVEncVideoForceKeyFrame);
    }

    IntPtr BuildInputType() {
        IntPtr t; Guid sub;
        for (uint i = 0; ; i++) {
            int hr = GetFn<GetAvailTypeFn>(mft, 13)(mft, 0, i, out t);
            if (hr != S_OK) {
                Log("MFT input avail type end idx=" + i + " hr=" + Hr(hr));
                break;
            }
            if (GetGuidAttr(t, MT_SUBTYPE, out sub) == S_OK && sub == MFVideoFormat_NV12) {
                SetU64(t, MT_FRAME_SIZE, Pack2((uint)width, (uint)height));
                SetU64(t, MT_FRAME_RATE, Pack2((uint)targetFps, 1));
                SetU64(t, MT_PIXEL_ASPECT_RATIO, Pack2(1, 1));
                SetU32(t, MT_INTERLACE_MODE, 2 /* Progressive */);
                Log("MFT input type from enumeration idx=" + i + " NV12 adjusted");
                return t;
            }
            Release(t);
        }
        int mhr = MFCreateMediaType(out t);
        if (mhr != S_OK) { Log("ERROR MFCreateMediaType(in) hr=" + Hr(mhr)); return IntPtr.Zero; }
        SetGuidAttr(t, MT_MAJOR_TYPE, MFMediaType_Video);
        SetGuidAttr(t, MT_SUBTYPE, MFVideoFormat_NV12);
        SetU64(t, MT_FRAME_SIZE, Pack2((uint)width, (uint)height));
        SetU64(t, MT_FRAME_RATE, Pack2((uint)targetFps, 1));
        SetU64(t, MT_PIXEL_ASPECT_RATIO, Pack2(1, 1));
        SetU32(t, MT_INTERLACE_MODE, 2);
        SetU32(t, MT_ALL_SAMPLES_INDEPENDENT, 1);
        Log("MFT input type built manually NV12 " + width + "x" + height + "@" + targetFps);
        return t;
    }

    IntPtr BuildOutputType(int profile) {
        IntPtr t = IntPtr.Zero; Guid sub;
        for (uint i = 0; ; i++) {
            int hr = GetFn<GetAvailTypeFn>(mft, 14)(mft, 0, i, out t);
            if (hr != S_OK) { Log("MFT output avail type end idx=" + i + " hr=" + Hr(hr)); break; }
            if (GetGuidAttr(t, MT_SUBTYPE, out sub) == S_OK && sub == MFVideoFormat_H264) break;
            Release(t); t = IntPtr.Zero;
        }
        if (t == IntPtr.Zero) {
            int mhr = MFCreateMediaType(out t);
            if (mhr != S_OK) { Log("ERROR MFCreateMediaType(out) hr=" + Hr(mhr)); return IntPtr.Zero; }
            SetGuidAttr(t, MT_MAJOR_TYPE, MFMediaType_Video);
            SetGuidAttr(t, MT_SUBTYPE, MFVideoFormat_H264);
            Log("MFT output type built manually H264");
        }
        SetU64(t, MT_FRAME_SIZE, Pack2((uint)width, (uint)height));
        SetU64(t, MT_FRAME_RATE, Pack2((uint)targetFps, 1));
        SetU64(t, MT_PIXEL_ASPECT_RATIO, Pack2(1, 1));
        SetU32(t, MT_INTERLACE_MODE, 2);
        SetU32(t, MT_AVG_BITRATE, (uint)curBitrate);
        if (profile >= 0) SetU32(t, MT_MPEG2_PROFILE, (uint)profile);
        return t;
    }

    bool NegotiateTypes() {
        bool inSet = false, outSet = false;
        for (int iter = 0; iter < 6 && !(inSet && outSet); iter++) {
            if (!inSet) {
                IntPtr it = BuildInputType();
                if (it != IntPtr.Zero) {
                    int hr = GetFn<SetTypeFn>(mft, 15)(mft, 0, it, 0);
                    Log("MFT SetInputType hr=" + Hr(hr));
                    Release(it);
                    if (hr == S_OK) inSet = true;
                }
            }
            if (!outSet) {
                // candidate profiles: High, Main, Base, then keep whatever the enumerated type carries
                int[] profiles = new int[] { 100, 77, 66, -1 };
                foreach (int prof in profiles) {
                    IntPtr ot = BuildOutputType(prof);
                    if (ot == IntPtr.Zero) continue;
                    int hr = GetFn<SetTypeFn>(mft, 16)(mft, 0, ot, 0);
                    Release(ot);
                    Log("MFT SetOutputType(profile=" + prof + ") hr=" + Hr(hr));
                    if (hr == S_OK) { outSet = true; break; }
                    if (hr == MF_E_TRANSFORM_TYPE_NOT_SET) {
                        // needs input type first; stop trying profiles this round (will loop)
                        break;
                    }
                }
            }
        }
        Log("MFT type negotiation result input=" + inSet + " output=" + outSet);
        if (!inSet || !outSet) return false;
        return true;
    }

    // =====================================================================================
    //  Per frame: WGC -> BGRA copy -> VP blt NV12 -> pending input -> MF sample -> encode -> AU
    // =====================================================================================
    // Maps a WGC frame timestamp to the local 100ns clock (calibrated once; SystemRelativeTime and Stopwatch share QPC).
    long MapCapture100(long fTicks) {
        long now100 = Now100();
        if (fTicks > 0) {
            if (srcTickOffset == long.MinValue) srcTickOffset = now100 - fTicks;
            return fTicks + srcTickOffset;
        }
        return now100;
    }

    void ProcessFrame(Direct3D11CaptureFrame frame, long fTicks) {
        try {
            SizeInt32 fs = frame.ContentSize;
            if (fs.Width != srcW || fs.Height != srcH) {
                if (winCaptureActive && fs.Width > 0 && fs.Height > 0) { HandleWindowResize(fs.Width, fs.Height); return; }
                Log("ERROR resolution_changed src " + srcW + "x" + srcH + " -> " + fs.Width + "x" + fs.Height);
                handlerErrors++;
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
            int ghr = GetFn<GetInterfaceFn>(accessPtr, 3)(accessPtr, ref iidTex, out tex);
            Release(accessPtr);
            if (ghr != S_OK || tex == IntPtr.Zero) { Log("WARN wgc_get_texture hr=" + Hr(ghr)); return; }
            vpCopyResource(context, bgraTex, tex);
            Release(tex);
            long t1 = Stopwatch.GetTimestamp();
            // 1.6.2: sampled-pixel change ratio → big change / resume-after-idle forces an IDR for THIS frame
            // (SPS/PPS re-sent once via streamSpsSent=false), and feeds the content-bitrate / change hint.
            BgraFrameToPending();
        } catch (Exception ex) {
            handlerErrors++;
            Log("WARN process_frame " + ex.Message);
        }
    }

    // 1.7.1: shared tail: bgraTex already holds the new frame (WGC surface copy or GDI BitBlt) -> scene/IDR logic -> VP blt -> SetPending.
    void BgraFrameToPending() {
            long t1 = Stopwatch.GetTimestamp(); // 1.7.1: VP timing base (kept from ProcessFrame)
            long nowS = Now100();
            long idleS = lastNewProc100 == 0 ? 0 : (nowS - lastNewProc100);
            // 1.6.4: GPU diff sampler is opt-in (--diff 1); default off (it reported ok=False / chg=0 on the user's
            // 1.7.7: pixel-diff scene detection is the PRIMARY scene-change signal and is ON by default again (--diff 0
            // disables). The sampler is initialised lazily with a 2 s retry (WARN diff_* explains failures) and runs on
            // every 2nd processed new frame (halves the GPU Map/READ sync cost; a scene cut is still seen within ~33 ms).
            // The first successful sample only primes the baseline (diffPrev); diff >= 30% then requests a forceIDR,
            // spaced >= 2 s here and again by the global 2 s KEY gate in TryFeedPending.
            float chg = -1f;
            bool wasPrimed = diffPrimed;
            if (diffArg != 0) {
                diffFrameCount++;
                // 1.7.11 light mode (quiet/eco machines): sample every 8th processed frame, never back-to-back Map(READ)
                if ((diffFrameCount & 7L) == 1L) {
                    chg = SampleChange();
                    if (chg >= 0f) { changePermille = (int)Math.Round(Math.Min(1.0f, chg) * 1000f); diffPrimed = true; }
                }
            }
            if (diffArg != 0 && diffLogged < 6) {
                diffLogged++;
                Log("DIFF frame #" + diffLogged + " chg=" + (chg < 0 ? "n/a" : chg.ToString("F3", System.Globalization.CultureInfo.InvariantCulture))
                    + " ok=" + diffOk + " primed=" + diffPrimed + " permille=" + changePermille);
            }
            // 1.7.7 scene-change IDR sources (all spaced >= 2 s and additionally gated by the global 2 s KEY gate):
            //   a) pixel diff >= 30% (primary, diff sampler working);
            //   b) resume_after_static: a real idle gap >= 1 s (threshold raised from 500 ms; idleMs 513 no longer fires);
            //   c) fps resume/jump and AU size spike are set in the fps-eval / output handlers.
            bool resumeIdr = Interlocked.Exchange(ref resumeFromStatic, 0) != 0;
            if (resumeIdr && !forceIdrPending) {
                forceIdrPending = true;
                streamSpsSent = false;
                Log(string.Format(System.Globalization.CultureInfo.InvariantCulture,
                    "CTRL scene_change(resume_after_static idleMs={0:F0}) -> forceIDR (>=1s idle, >=2s gate)", idleS / 10000.0));
            }
            if (wasPrimed && diffArg != 0 && diffOk && chg >= 0.30f && !forceIdrPending
                && (lastSceneForce100 == 0 || nowS - lastSceneForce100 >= 20000000L)) {
                lastSceneForce100 = nowS;
                forceIdrPending = true;
                streamSpsSent = false;
                Log(string.Format(System.Globalization.CultureInfo.InvariantCulture,
                    "CTRL scene_change diff={0:F2} permille={1} -> forceIDR (pixel diff, >=2s gate)", chg, changePermille));
            }

            nv12Cur = (nv12Cur + 1) % Nv12Buffers;
            VPStream stream = new VPStream();
            stream.Enable = 1;
            stream.pInputSurface = bgraInputView;
            int bhr = vpBlt(videoContext, vp, nv12View[nv12Cur], 0, 1, ref stream);
            if (bhr != S_OK) { Log("WARN vp_blt hr=" + Hr(bhr)); return; }
            long t2 = Stopwatch.GetTimestamp();
            double vpMs = (t2 - t1) * 1000.0 / Stopwatch.Frequency;
            winVpMs += vpMs; totVpMs += vpMs;
            hasLastNv12 = true;
            // 1.6.1: stamp the slot (feed) time instead of frame.SystemRelativeTime. The WGC timestamp can be up to one
            // slot older than the grid slot that actually feeds it (capture phase vs. grid phase), which made the
            // helper pts cadence jitter by up to a full frame period; the reader paces injections by pts, so that
            // jitter turned directly into jitMs 12–13 / maxBurst 3–4 at the encoder output. Feed-slot pts is the real
            // wall-clock cadence of what is encoded (skipped slots still show up as larger gaps).
            SetPending(false, Now100());
    }

    IntPtr CreateDxgiSample(IntPtr tex, long pts100ns, long dur) {
        IntPtr sample;
        int hr = MFCreateSample(out sample);
        if (hr != S_OK || sample == IntPtr.Zero) { Log("WARN MFCreateSample hr=" + Hr(hr)); return IntPtr.Zero; }
        IntPtr buf; Guid iidTex = IID_ID3D11Texture2D;
        hr = MFCreateDXGISurfaceBuffer(ref iidTex, tex, 0, 0, out buf);
        if (hr != S_OK || buf == IntPtr.Zero) { Log("WARN MFCreateDXGISurfaceBuffer hr=" + Hr(hr)); Release(sample); return IntPtr.Zero; }
        hr = GetFn<AddBufferFn>(sample, 42)(sample, buf);
        Release(buf);
        if (hr != S_OK) { Log("WARN sample_AddBuffer hr=" + Hr(hr)); Release(sample); return IntPtr.Zero; }
        GetFn<SampleSetI64Fn>(sample, 36)(sample, pts100ns);
        GetFn<SampleSetI64Fn>(sample, 38)(sample, dur);
        return sample;
    }

    // 1.6.2: cheap scene-change metric. Copies DIFF_ROWS single rows spread over the frame from bgraTex into a
    // staging texture (GPU), maps it (CPU read of 8 rows) and returns the fraction of sampled pixels that changed
    // noticeably vs. the previous sample (0..1). Returns -1 when the sampler is unavailable (capture still works).
    // 1.7.7: create the diff staging texture (8 rows, BGRA, D3D11_USAGE_STAGING + CPU_ACCESS_READ) for the current srcW.
    // Called lazily from SampleChange and retried every 2 s on failure; every failing step logs "WARN diff_*" with hr.
    void TryInitDiff() {
        try {
            if (bgraTex == IntPtr.Zero || device == IntPtr.Zero || context == IntPtr.Zero) return;
            if (diffStaging != IntPtr.Zero && diffW == srcW && diffOk) return;
            if (diffStaging != IntPtr.Zero) { Release(diffStaging); diffStaging = IntPtr.Zero; }
            diffOk = false;
            ctxCopySubregion = GetFn<CopySubregionFn>(context, 46);
            ctxMap = GetFn<MapFn>(context, 14);
            ctxUnmap = GetFn<UnmapFn>(context, 15);
            Texture2DDesc sd = new Texture2DDesc();
            sd.Width = (uint)srcW; sd.Height = (uint)DIFF_ROWS; sd.MipLevels = 1; sd.ArraySize = 1;
            sd.Format = DXGI_FORMAT_B8G8R8A8_UNORM; sd.SampleCount = 1; sd.SampleQuality = 0;
            sd.Usage = 3 /* D3D11_USAGE_STAGING */; sd.BindFlags = 0; sd.CPUAccessFlags = 0x20000 /* CPU_ACCESS_READ */; sd.MiscFlags = 0;
            IntPtr stg = IntPtr.Zero;
            int dhr = GetFn<CreateTexture2DFn>(device, 5)(device, ref sd, IntPtr.Zero, out stg);
            if (dhr != S_OK || stg == IntPtr.Zero) {
                Log("WARN diff_staging hr=" + Hr(dhr) + " w=" + srcW + " (scene diff unavailable; retry in 2s)");
                return;
            }
            diffStaging = stg;
            diffW = srcW;
            diffRowBytes = srcW * 4;
            diffCur = new byte[diffRowBytes * DIFF_ROWS];
            diffPrev = new byte[diffRowBytes * DIFF_ROWS];
            diffOk = true;
            Log("DIFF sampler ready rows=" + DIFF_ROWS + " w=" + srcW + " (lazy init)");
        } catch (Exception dex) {
            diffOk = false;
            Log("WARN diff_init " + dex.Message + " (scene diff unavailable; retry in 2s)");
        }
    }

    float SampleChange() {
        if (!diffOk || diffStaging == IntPtr.Zero || diffW != srcW || bgraTex == IntPtr.Zero || ctxCopySubregion == null || ctxMap == null || ctxUnmap == null) {
            long nw = Now100();
            if (lastDiffInitTry100 == 0 || nw - lastDiffInitTry100 >= 20000000L || diffW != srcW) {
                lastDiffInitTry100 = nw;
                TryInitDiff();
            }
            if (!diffOk || diffStaging == IntPtr.Zero || diffW != srcW || bgraTex == IntPtr.Zero || ctxCopySubregion == null || ctxMap == null || ctxUnmap == null) return -1f;
        }
        try {
            int rowBytes = diffRowBytes;
            for (int r = 0; r < DIFF_ROWS; r++) {
                uint sy = (uint)((long)srcH * (2 * r + 1) / (2 * DIFF_ROWS));
                if (sy >= (uint)srcH) sy = (uint)srcH - 1;
                D3D11Box box = new D3D11Box();
                box.left = 0; box.top = sy; box.front = 0; box.right = (uint)srcW; box.bottom = sy + 1; box.back = 1;
                int chr = ctxCopySubregion(context, diffStaging, 0, 0, (uint)r, 0, bgraTex, 0, ref box);
                if (chr != S_OK) { diffOk = false; Log("WARN diff_copy hr=" + Hr(chr) + " (scene-change diff disabled)"); return -1f; }
            }
            MappedSubresource mapped;
            int mhr = ctxMap(context, diffStaging, 0, 1 /* D3D11_MAP_READ */, 0, out mapped);
            if (mhr != S_OK || mapped.pData == IntPtr.Zero) { diffOk = false; Log("WARN diff_map hr=" + Hr(mhr) + " (scene-change diff disabled)"); return -1f; }
            try {
                for (int r = 0; r < DIFF_ROWS; r++) {
                    IntPtr p = new IntPtr(mapped.pData.ToInt64() + (long)r * mapped.RowPitch);
                    Marshal.Copy(p, diffCur, r * rowBytes, rowBytes);
                }
            } finally { ctxUnmap(context, diffStaging, 0); }
            long changed = 0, total = 0;
            int stride = 16; // every 4th BGRA pixel: 480 px/row, 3840 px total at 1920 wide
            for (int r = 0; r < DIFF_ROWS; r++) {
                int baseOff = r * rowBytes;
                for (int x = 0; x + 3 < rowBytes; x += stride) {
                    int b0 = diffCur[baseOff + x], g0 = diffCur[baseOff + x + 1], r0 = diffCur[baseOff + x + 2];
                    int b1 = diffPrev[baseOff + x], g1 = diffPrev[baseOff + x + 1], r1 = diffPrev[baseOff + x + 2];
                    int d = Math.Abs(b0 - b1) + Math.Abs(g0 - g1) + Math.Abs(r0 - r1);
                    if (d > 36) changed++;
                    total++;
                }
            }
            byte[] tmp = diffPrev; diffPrev = diffCur; diffCur = tmp;
            return total > 0 ? (float)changed / (float)total : 0f;
        } catch (Exception ex) { diffOk = false; Log("WARN diff_sample " + ex.Message); return -1f; }
    }

    // 1.7.1: window capture resize (window item ContentSize changed): rebuild pool/session + VP/MFT at the new size.
    void HandleWindowResize(int nw, int nh) {
        Log("[win] resize " + srcW + "x" + srcH + " -> " + nw + "x" + nh);
        srcW = Math.Max(2, nw); srcH = Math.Max(2, nh);
        if (diffArg != 0) { Release(diffStaging); diffStaging = IntPtr.Zero; diffOk = false; diffW = 0; diffPrimed = false; lastDiffInitTry100 = 0; }
        Release(bgraTex); bgraTex = IntPtr.Zero;
        if (!ReinitSession()) { Log("ERROR [win] resize reinit_session_failed"); handlerErrors++; return; }
        bool ok = RebuildOutput(Math.Max(2, srcW & ~1), Math.Max(2, srcH & ~1), targetFps);
        Log("[win] resize applied " + nw + "x" + nh + " ok=" + ok + " (IDR requested)");
    }

    // ---- 1.7.1 screen-off GDI BitBlt fallback -----------------------------------------------------------------------
    // When the monitor is physically off (WM_SYSCOMMAND SC_MONITORPOWER 2), DWM stops presenting to it and WGC almost
    // stops delivering frames (FrameArrived sparse/0 -> content scheduler drops to 12 fps keepalive / 1.5M -> stutter).
    // The GDI desktop surface still exists and updates, so BitBlt from the screen DC at 30-60 fps feeds the same
    // VP -> MFT -> ring pipeline. Java sets ring control @152 = 1 on screen-off, 0 on screen-on.
    void EnterGdiMode() {
        if (gdiMode) return;
        if (winCaptureActive) { Log("[screen] off -> window capture keeps WGC (GDI fallback only for monitor capture)"); return; }
        try {
            int sw = GetSystemMetrics(0), sh = GetSystemMetrics(1);
            if (sw <= 0 || sh <= 0) throw new Exception("screen metrics " + sw + "x" + sh);
            gdiW = Math.Min(sw, srcW); gdiH = Math.Min(sh, srcH);
            if (gdiScreenDc == IntPtr.Zero) gdiScreenDc = GetDC(IntPtr.Zero);
            if (gdiScreenDc == IntPtr.Zero) throw new Exception("GetDC failed");
            gdiMemDc = CreateCompatibleDC(gdiScreenDc);
            if (gdiMemDc == IntPtr.Zero) throw new Exception("CreateCompatibleDC failed");
            BitmapInfoHeader bmi = new BitmapInfoHeader();
            bmi.biSize = 40; bmi.biWidth = gdiW; bmi.biHeight = -gdiH; bmi.biPlanes = 1; bmi.biBitCount = 32; bmi.biCompression = 0; bmi.biSizeImage = 0;
            gdiDib = CreateDIBSection(gdiMemDc, ref bmi, 0, out gdiBits, IntPtr.Zero, 0);
            if (gdiDib == IntPtr.Zero || gdiBits == IntPtr.Zero) throw new Exception("CreateDIBSection failed");
            SelectObject(gdiMemDc, gdiDib);
            if (ctxMap == null) ctxMap = GetFn<MapFn>(context, 14);
            if (ctxUnmap == null) ctxUnmap = GetFn<UnmapFn>(context, 15);
            Texture2DDesc gd = new Texture2DDesc();
            gd.Width = (uint)srcW; gd.Height = (uint)srcH; gd.MipLevels = 1; gd.ArraySize = 1;
            gd.Format = DXGI_FORMAT_B8G8R8A8_UNORM; gd.SampleCount = 1; gd.SampleQuality = 0;
            gd.Usage = 2 /* DYNAMIC */; gd.BindFlags = 0; gd.CPUAccessFlags = 0x10000 /* WRITE */; gd.MiscFlags = 0;
            int thr = GetFn<CreateTexture2DFn>(device, 5)(device, ref gd, IntPtr.Zero, out gdiTex);
            if (thr != S_OK || gdiTex == IntPtr.Zero) throw new Exception("gdiTex create hr=" + Hr(thr));
            gdiPeriod100 = 10000000L / Math.Max(15, Math.Min(60, Math.Max(1, targetFps)));
            lastGdiProd100 = 0;
            gdiMode = true;
            Direct3D11CaptureFrame stale = Interlocked.Exchange(ref pendingFrame, null);
            if (stale != null) { try { stale.Dispose(); } catch { } }
            Log("[screen] off -> capture fallback gdi w=" + gdiW + " h=" + gdiH + " fps=" + (10000000L / Math.Max(1, gdiPeriod100)));
        } catch (Exception ex) {
            Log("[screen] off -> gdi init failed: " + ex.Message + " (keep WGC)");
            CleanupGdi();
        }
    }

    void CleanupGdi() {
        if (gdiDib != IntPtr.Zero) { try { DeleteObject(gdiDib); } catch { } gdiDib = IntPtr.Zero; gdiBits = IntPtr.Zero; }
        if (gdiMemDc != IntPtr.Zero) { try { DeleteDC(gdiMemDc); } catch { } gdiMemDc = IntPtr.Zero; }
        if (gdiScreenDc != IntPtr.Zero) { try { ReleaseDC(IntPtr.Zero, gdiScreenDc); } catch { } gdiScreenDc = IntPtr.Zero; }
        if (gdiTex != IntPtr.Zero) { try { Release(gdiTex); } catch { } gdiTex = IntPtr.Zero; }
    }

    void LeaveGdiMode() {
        if (!gdiMode) return;
        gdiMode = false;
        CleanupGdi();
        forceIdrPending = true; streamSpsSent = false;
        Log("[screen] on -> wgc (IDR requested)");
    }

    bool ProduceGdiFrame() {
        if (!gdiMode || gdiMemDc == IntPtr.Zero || gdiTex == IntPtr.Zero || gdiBits == IntPtr.Zero) return false;
        try {
            bool ok = BitBlt(gdiMemDc, 0, 0, gdiW, gdiH, gdiScreenDc, 0, 0, 0x00CC0020 /* SRCCOPY */ | 0x40000000 /* CAPTUREBLT */);
            if (!ok) return false;
            MappedSubresource m;
            int hr = ctxMap(context, gdiTex, 0, 4 /* D3D11_MAP_WRITE_DISCARD */, 0, out m);
            if (hr != S_OK || m.pData == IntPtr.Zero) { Log("WARN [screen] gdi map hr=" + Hr(hr)); return false; }
            try {
                int rowBytes = gdiW * 4;
                for (int r = 0; r < gdiH; r++) {
                    IntPtr dst = new IntPtr(m.pData.ToInt64() + (long)r * m.RowPitch);
                    IntPtr src = new IntPtr(gdiBits.ToInt64() + (long)r * rowBytes);
                    CopyMemory(dst, src, (UIntPtr)rowBytes);
                }
            } finally { ctxUnmap(context, gdiTex, 0); }
            vpCopyResource(context, bgraTex, gdiTex);
            BgraFrameToPending();
            return true;
        } catch (Exception ex) { Log("WARN [screen] gdi frame " + ex.Message); return false; }
    }
    // Repeat the last captured BGRA texture into the next NV12 buffer (static desktop keepalive) and mark it pending.
    void RepeatCapture() {
        if (bgraInputView == IntPtr.Zero || vp == IntPtr.Zero) return;
        nv12Cur = (nv12Cur + 1) % Nv12Buffers;
        VPStream stream = new VPStream();
        stream.Enable = 1;
        stream.pInputSurface = bgraInputView;
        int bhr = vpBlt(videoContext, vp, nv12View[nv12Cur], 0, 1, ref stream);
        if (bhr != S_OK) { Log("WARN vp_blt_repeat hr=" + Hr(bhr)); return; }
        SetPending(true, Now100());
    }

    // Marks the NV12 buffer nv12Cur as the pending encoder input and stamps it with the real feed time (pts).
    // If an older capture was still waiting for the MFT, it is replaced here (drop old, keep newest).
    void SetPending(bool repeat, long capAbs100) {
        // 1.6.1: pts = wall-clock time this frame enters the pending slot (see ProcessFrame / RepeatCapture callers),
        // NOT the WGC capture timestamp and NOT idx * (1/targetFps). Because a WGC frame can wait up to one grid
        // period before its slot consumes it, capture timestamps made the pts interval jitter by up to a full period
        // (both the RTP timestamps and the reader's pts-based injection pacing inherited that jitter). Feed-slot time
        // is steady when the encoder keeps up and still shows larger gaps when slots are dropped/skipped — the same
        // "reflect the real wall-clock cadence" goal without the capture-phase noise.
        if (encEpoch100 == 0) encEpoch100 = capAbs100;
        long pts = capAbs100 - encEpoch100;
        if (pts <= lastPts100) pts = lastPts100 + 10000;
        lastPts100 = pts;
        if (pendingSet) { statPendDrop++; totPendDrop++; }
        pendingSet = true;
        pendingIdx = nv12Cur;
        pendingPts100 = pts;
        pendingPtsMs = pts / 10000;
        pendingRepeat = repeat;
        lastProduced100 = capAbs100;
    }

    // Pipelined feed: try to hand the pending frame to the MFT. Returns true when ProcessInput accepted it. On
    // MF_E_NOTACCEPTING the call returns immediately (no waiting): the main loop keeps polling outputs and retries on
    // its next iteration, so capture/VP work is never blocked by the encoder latency and the MFT can hold several
    // frames in flight (the next capture goes to the next NV12 buffer).
    bool TryFeedPending() {
        if (!pendingSet || mft == IntPtr.Zero) return false;
        // Event-driven feeding: only call ProcessInput when the MFT signalled METransformNeedInput. Calling it while
        // the MFT is busy would create/release a DXGI surface-buffer sample per attempt (thousands/s during spin) and
        // contend with the encoder on the D3D11 device - that is what dropped real 60 Hz content at 120 fps to ~83.
        // control block: bitrate + force-IDR + geometry requests from Java
        if (view != null) {
            int bc = view.ReadInt32(40);
            if (bc > 0 && bc != curBitrate) {
                curBitrate = bc;
                int bhr = CodecSet(CODECAPI_AVEncCommonMeanBitRate, (uint)curBitrate);
                CodecSet(CODECAPI_AVEncCommonMaxBitRate, (uint)curBitrate);
                int nbuf = VbvBytes();
                CodecSet(CODECAPI_AVEncCommonBufferSize, (uint)nbuf);
                if (qualityArg > 0) CodecSet(CODECAPI_AVEncCommonQuality, (uint)qualityArg);
                Log("CTRL bitrate=" + curBitrate + " vbv=" + nbuf + " hr=" + Hr(bhr));
            }
            int fr = view.ReadInt32(44);
            if (fr != 0) {
                view.Write(44, 0);
                if (fr == 2) {
                    // 1.7.10: PLI from the receiver decoder / packet loss — separate pending, short 500 ms gate (NOT the 4 s
                    // scene-forge gate, never merged into scene force). Extra PLIs while one is pending merge here.
                    if (pliPending) {
                        pliMergedCount++;
                        long nowM = Now100();
                        if (lastPliMergeLog100 == 0 || nowM - lastPliMergeLog100 >= 10000000L) {
                            lastPliMergeLog100 = nowM;
                            Log("CTRL pli_merged pending=1 (merged=" + pliMergedCount + ")");
                        }
                    } else {
                        pliPending = true;
                    }
                    streamSpsSent = false;   // PLI IDR carries SPS/PPS again (1.7.5 once-per-IDR rule)
                    Log("CTRL pliIDR request (ring@44=2)");
                } else {
                    if (forceIdrPending) {
                        // 1.7.8: coalesce — a deferred scene/force request stays ONE pending request
                        keyMergedCount++;
                        long nowM = Now100();
                        if (lastKeyMergeLog100 == 0 || nowM - lastKeyMergeLog100 >= 10000000L) {
                            lastKeyMergeLog100 = nowM;
                            Log("CTRL key_merged reason=force pending=1 (merged=" + keyMergedCount + ")");
                        }
                    } else {
                        forceIdrPending = true;
                    }
                    streamSpsSent = false;   // next IDR carries SPS/PPS again (attach / PLI / explicit key request)
                    Log("CTRL forceIDR request");
                }
            }
            int ggen = view.ReadInt32(100);
            if (ggen > 0 && ggen != lastGeomGen) {
                int nw = view.ReadInt32(88), nh = view.ReadInt32(92), nf = view.ReadInt32(96);
                lastGeomGen = ggen;
                if (nw > 0 && nh > 0 && nf > 0) {
                    try { ApplyGeometry(nw, nh, nf, ggen); }   // clears pending; the next capture uses the new geometry
                    catch (Exception ex) { Log("WARN geometry_exception " + ex.Message); }
                }
                return false;
            }
            int rgen = view.ReadInt32(128);
            if (rgen > 0 && rgen != lastRegionGen) {
                int rx = view.ReadInt32(112), ry = view.ReadInt32(116), rw = view.ReadInt32(120), rh = view.ReadInt32(124);
                lastRegionGen = rgen;
                try { ApplyRegion(rx, ry, rw, rh, rgen); }   // rebuilds output; clears pending
                catch (Exception ex) { Log("WARN region_exception " + ex.Message); }
                return false;
            }
        }
        // Repeat slot: republish the previous AU (same H.264 bytes, new seq/pts) instead of re-encoding the same
        // picture. No NVENC work and no bitrate cost, so a 120 fps stream over 60 Hz content only encodes ~60 AUs/s
        // (this is what lifts 120 fps on 60 Hz content above the old ~90-110 fps MFT ceiling).
        bool reuseOk = reuseArg == 1 || (reuseArg == 2 && targetFps >= 90);
        if (reuseOk && pendingRepeat && lastAuBytes != null && lastAuBytes.Length > 0 && lastAuBytes.Length <= slotPayload) {
            long rptsMs = pendingPtsMs;
            PublishAu(lastAuBytes, lastAuKey, lastAuSps, width, height, rptsMs, lastAuIdr);
            pendingSet = false;
            totOutputs++; winOut++; totRepeats++; winRepeat++; totReused++; winReused++;
            return true;
        }
        // Event-driven feeding: only call ProcessInput when the MFT signalled METransformNeedInput.
        if (eventGen != IntPtr.Zero && !evNeedInput) return false;
        int idx = inputIdx;
        bool forceReq = forceIdrPending;   // scene/force (diff/resume/size_spike/attach/switch) — 4 s gate
        bool pliReq = pliPending;          // 1.7.10: receiver PLI (ring@44=2) — short 500 ms gate, never the 4 s gate
        bool repeatFeed = pendingRepeat;
        bool gopCountDue = !repeatFeed && gopFrames > 0 && (idx - lastForcedInput) >= gopFrames;
        // 1.7.7: active-content GOP ~2.5 s (time-based on the real content frames). Repeat/keepalive frames never force a
        // KEY (static desktop stays on the 12 fps keepalive without IDRs). Ordinary GOP IDRs carry no SPS/PPS (1.7.5).
        bool gopTimeDue = !repeatFeed && lastKeyFeed100 != 0 && (Now100() - lastKeyFeed100) >= GopActiveLimit100;
        bool gopDue = gopCountDue || gopTimeDue;
        long nowK = Now100();
        // 1.7.8/1.7.10 gates:
        //  - PLI (pliReq):   next frame IDR, min spacing 500 ms since the last KEY (never the 4 s scene gate, not merged).
        //  - scene/force:    min spacing 4 s; deferred and merged; GOP expiry satisfies it.
        //  - first frame and stream rebuilds (forceIdrImmediate) bypass both gates; GOP expiry is never blocked.
        bool pliGated = pliReq && idx > 0 && !forceIdrImmediate && lastKeyFeed100 != 0
            && (nowK - lastKeyFeed100) < PliKeyMinInterval100;
        bool forceGated = forceReq && idx > 0 && !forceIdrImmediate && lastKeyFeed100 != 0
            && (nowK - lastKeyFeed100) < ForceKeyMinInterval100;
        bool doPliKey = pliReq && !pliGated;
        bool doForceKey = forceReq && !forceGated;
        bool wantKey = idx == 0 || gopDue || doPliKey || doForceKey;
        bool servedByGop = (pliReq || forceReq) && gopDue;
        if (pliGated && !gopDue) {
            long nowD = Now100();
            if (pliDeferLog100 == 0 || nowD - pliDeferLog100 >= 10000000L) {
                pliDeferLog100 = nowD;
                Log("CTRL pli_defer sinceLastKeyMs=" + ((nowD - lastKeyFeed100) / 10000L) + " (min 500ms)");
            }
        }
        if (forceGated && !doPliKey && !gopDue) {
            long nowD = Now100();
            if (lastKeyDeferLog100 == 0 || nowD - lastKeyDeferLog100 >= 10000000L) {
                lastKeyDeferLog100 = nowD;
                Log("CTRL key_defer reason=force sinceLastKeyMs=" + ((nowD - lastKeyFeed100) / 10000L) + " (min 4000ms, merged pending=1)");
            }
        }
        if (wantKey) {
            int khr = CodecSet(CODECAPI_AVEncVideoForceKeyFrame, 1);
            string why = idx == 0 ? "first"
                : (gopDue ? (gopTimeDue ? "gop_time" : "gop")
                : (doPliKey ? "pli" : "force"));
            Log("KEY input=" + idx + " reason=" + why
                + ((!gopDue && (pliReq || forceReq) && idx > 0)
                    ? " (sinceLastKeyMs=" + ((Now100() - lastKeyFeed100) / 10000L) + ")" : "")
                + (servedByGop ? " (serves pending " + (pliReq ? "pli" : "force") + "; no extra IDR)" : "") + " hr=" + Hr(khr));
            if (verbose || idx == 0) Log("MFT ForceKeyFrame input=" + idx + " hr=" + Hr(khr));
        }
        IntPtr sample = CreateDxgiSample(nv12Tex[pendingIdx], pendingPts100, dur100ns);
        if (sample == IntPtr.Zero) { pendingSet = false; inErrors++; inputIdx++; return false; }
        if (idx == 0) SetU32(sample, MFSampleExtension_Discontinuity, 1);
        long inStart = Stopwatch.GetTimestamp();
        int hr = GetFn<ProcessInputFn>(mft, 24)(mft, 0, sample, 0);
        long inEnd = Stopwatch.GetTimestamp();
        Release(sample);
        if (hr == S_OK) {
            double inMs = (inEnd - inStart) * 1000.0 / Stopwatch.Frequency;
            winInMs += inMs; totInMs += inMs;
            if (wantKey) {
                lastForcedInput = idx; forceIdrImmediate = false; gopForcedCount++;
                lastKeyFeed100 = Now100();
                if (pliReq) { pliPending = false; if (servedByGop) Log("CTRL key_served_by_gop input=" + idx + " (pending pli cleared, no extra IDR)"); }
                if (forceReq) { forceIdrPending = false; if (servedByGop && !pliReq) Log("CTRL key_served_by_gop input=" + idx + " (pending force cleared, no extra IDR)"); }
            }
            bool rep = pendingRepeat;
            long ptsMs = pendingPtsMs;
            pendingSet = false; evNeedInput = false;
            inputIdx++; totInputs++; winIn++;
            if (rep) { winRepeat++; totRepeats++; }
            if (verbose || (idx < 3)) {
                Log(string.Format(System.Globalization.CultureInfo.InvariantCulture, "FRAME in#{0} input_ms={1:F3} ptsMs={2} repeat={3} na={4} pd={5}", idx, inMs, ptsMs, rep, statNa, statPendDrop));
            }
            return true;
        }
        if (hr == MF_E_NOTACCEPTING) {
            statNa++; totNa++;   // MFT busy: keep pendingSet (and the buffer); main loop retries after PollOutput
            return false;
        }
        pendingSet = false; inErrors++; inputIdx++;
        Log("WARN mft_process_input hr=" + Hr(hr) + " input=" + idx);
        return false;
    }

    // ---- async MFT event pump ----
    void PumpEvents() {
        if (eventGen == IntPtr.Zero) return;
        for (int i = 0; i < 64; i++) {
            IntPtr ev;
            int hr = GetFn<GetEventFn>(eventGen, 3)(eventGen, 1 /* MF_EVENT_FLAG_NO_WAIT */, out ev);
            if (hr != S_OK || ev == IntPtr.Zero) break;
            uint type = 0;
            GetFn<GetEventTypeFn>(ev, 33)(ev, out type);
            Release(ev);
            if (type == METransformNeedInput) evNeedInput = true;
            else if (type == METransformHaveOutput) evHaveOutput = true;
            else if (type == METransformDrainComplete) evDrainComplete = true;
            else if (type == METransformMarker) { /* marker (unused) */ }
            else Log("MFT event type=" + type);
        }
    }

    // Process one output sample; returns true when a sample was produced
    bool ProcessOutputOnce() {
        IntPtr sample = IntPtr.Zero;
        if (!mftProvidesSamples) {
            int shr = MFCreateSample(out sample);
            if (shr != S_OK || sample == IntPtr.Zero) { Log("WARN MFCreateSample(out) hr=" + Hr(shr)); return false; }
            IntPtr buf;
            int bhr = MFCreateMemoryBuffer(outCbSize, out buf);
            if (bhr != S_OK || buf == IntPtr.Zero) { Log("WARN MFCreateMemoryBuffer hr=" + Hr(bhr)); Release(sample); return false; }
            GetFn<AddBufferFn>(sample, 42)(sample, buf);
            Release(buf);
        }
        MftOutputDataBuffer odb = new MftOutputDataBuffer();
        odb.dwStreamID = 0; odb.pSample = sample; odb.dwStatus = 0; odb.pEvents = IntPtr.Zero;
        uint status = 0;
        int hr = GetFn<ProcessOutputFn>(mft, 25)(mft, 0, 1, ref odb, out status);
        if (odb.pEvents != IntPtr.Zero) Release(odb.pEvents);
        if (hr == S_OK) {
            IntPtr smp = odb.pSample;
            if (smp != IntPtr.Zero) { ConsumeOutput(smp); Release(smp); }
            return true;
        }
        if (odb.pSample != IntPtr.Zero) Release(odb.pSample);
        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return false;
        if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
            Log("MFT ProcessOutput stream change -> renegotiate output type");
            RenegotiateOutputType();
            return true;
        }
        if (hr == MF_E_NOTACCEPTING) return false;
        outErrors++;
        Log("WARN mft_process_output hr=" + Hr(hr) + " status=0x" + status.ToString("X"));
        return false;
    }

    // Non-blocking: pump MFT events and consume every output sample that is already available. Called from the main
    // loop on every iteration so the encoder output drain is decoupled from the input feed cadence.
    void PollOutput() {
        if (eventGen == IntPtr.Zero) return;
        long t0 = Stopwatch.GetTimestamp();
        bool any = false;
        // Drain ALL available outputs: the METransformHaveOutput event is a boolean flag in this pump, so when the MFT
        // queued several outputs while we were busy (VP blt / feed) a single ProcessOutput would drop the remaining
        // ones and stall the MFT until it could signal again. ProcessOutput is called until it reports no sample.
        for (int i = 0; i < 16; i++) {
            PumpEvents();
            if (!evHaveOutput) break;
            evHaveOutput = false;
            ProcessOutputOnce();
            any = true;
        }
        if (any) {
            double ms = (Stopwatch.GetTimestamp() - t0) * 1000.0 / Stopwatch.Frequency;
            winOutMs += ms; totOutMs += ms;
        }
    }

    // Blocking drain used only for the final MFT_MESSAGE_COMMAND_DRAIN (flush delayed frames at shutdown).
    void DrainOutput(int waitMs) {
        long tStart = Stopwatch.GetTimestamp();
        if (eventGen == IntPtr.Zero) {
            for (int iter = 0; iter < 128; iter++) {
                if (!ProcessOutputOnce()) break;
            }
        } else {
            long waitStart = Stopwatch.GetTimestamp();
            for (int iter = 0; iter < 128; iter++) {
                PumpEvents();
                if (evHaveOutput) {
                    evHaveOutput = false;
                    ProcessOutputOnce();
                    waitStart = Stopwatch.GetTimestamp();
                    continue;
                }
                if (draining) {
                    if (evDrainComplete && !evHaveOutput) { evDrainComplete = false; draining = false; break; }
                } else if (evNeedInput) break;
                if ((Stopwatch.GetTimestamp() - waitStart) * 1000.0 / Stopwatch.Frequency > waitMs) break;
                if (iter < 8) Thread.Sleep(0); else Thread.Sleep(1);
            }
        }
        long tEnd = Stopwatch.GetTimestamp();
        double ms = (tEnd - tStart) * 1000.0 / Stopwatch.Frequency;
        winOutMs += ms; totOutMs += ms;
    }

    void RenegotiateOutputType() {
        int[] profiles = new int[] { 100, 77, 66, -1 };
        foreach (int prof in profiles) {
            IntPtr ot = BuildOutputType(prof);
            if (ot == IntPtr.Zero) continue;
            int hr = GetFn<SetTypeFn>(mft, 16)(mft, 0, ot, 0);
            Release(ot);
            Log("MFT renegotiate SetOutputType(profile=" + prof + ") hr=" + Hr(hr));
            if (hr == S_OK) break;
        }
        IntPtr outType;
        if (GetFn<GetCurrentTypeFn>(mft, 18)(mft, 0, out outType) == S_OK && outType != IntPtr.Zero) {
            byte[] seqh = GetBlobAttr(outType, MT_MPEG_SEQUENCE_HEADER);
            if (seqh != null && seqh.Length > 0) { cachedSeqHeader = seqh; Log("MFT sequence header updated len=" + seqh.Length); }
            Release(outType);
        }
    }

    // =====================================================================================
    //  Output samples -> Annex-B access units
    // =====================================================================================
    static void ScanNals(byte[] d, int len, out bool hasSps, out bool hasPps, out bool hasIdr, List<byte[]> collect) {
        hasSps = hasPps = hasIdr = false;
        int pos = 0;
        while (pos + 3 < len) {
            int sc = -1;
            for (int i = pos; i + 2 < len; i++) {
                if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) { sc = i; break; }
            }
            if (sc < 0) break;
            int nalStart = sc + 3;
            if (nalStart >= len) break;
            int next = len;
            for (int i = nalStart; i + 2 < len; i++) {
                if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) { next = i; break; }
            }
            // include preceding zero of a 4-byte start code in this NAL's slice
            int sliceStart = sc;
            if (sliceStart > 0 && d[sliceStart - 1] == 0) sliceStart--;
            int type = d[nalStart] & 0x1F;
            if (type == 7) {
                hasSps = true;
                if (collect != null) { byte[] s = new byte[next - sliceStart]; Array.Copy(d, sliceStart, s, 0, s.Length); collect.Add(s); }
            } else if (type == 8) {
                hasPps = true;
                if (collect != null) { byte[] s = new byte[next - sliceStart]; Array.Copy(d, sliceStart, s, 0, s.Length); collect.Add(s); }
            } else if (type == 5) hasIdr = true;
            if (next >= len) break;
            pos = next;
        }
    }

    static byte[] Concat(List<byte[]> parts) {
        if (parts == null || parts.Count == 0) return null;
        int total = 0;
        for (int i = 0; i < parts.Count; i++) total += parts[i].Length;
        byte[] r = new byte[total]; int off = 0;
        for (int i = 0; i < parts.Count; i++) { Array.Copy(parts[i], 0, r, off, parts[i].Length); off += parts[i].Length; }
        return r;
    }

    // Returns a copy of the Annex-B AU with SPS(7)/PPS(8) NAL units removed (start-code + payload), used for
    // mid-stream IDRs after the first AU already carried the parameter sets.
    static byte[] StripSpsPps(byte[] d) {
        int n = d.Length;
        var keep = new List<byte[]>();
        int i = 0;
        // find start codes and NAL boundaries
        var starts = new List<int>();
        for (int k = 0; k + 2 < n; k++) {
            if (d[k] == 0 && d[k + 1] == 0 && d[k + 2] == 1) {
                int st = (k > 0 && d[k - 1] == 0) ? k - 1 : k;
                if (starts.Count == 0 || st > starts[starts.Count - 1]) starts.Add(st);
                k += 2;
            }
        }
        if (starts.Count == 0) return d;
        for (int s = 0; s < starts.Count; s++) {
            int sc = starts[s];
            int nalHdr = sc + ((d[sc] == 0 && sc + 1 < n && d[sc + 1] == 0) ? 3 : 2);
            if (nalHdr >= n) break;
            int end = (s + 1 < starts.Count) ? starts[s + 1] : n;
            int type = d[nalHdr] & 0x1F;
            if (type == 7 || type == 8) continue;   // drop SPS/PPS
            byte[] part = new byte[end - sc];
            Array.Copy(d, sc, part, 0, part.Length);
            keep.Add(part);
        }
        if (keep.Count == 0) return d;
        int total = 0; foreach (var p in keep) total += p.Length;
        byte[] r = new byte[total]; int off = 0;
        foreach (var p in keep) { Array.Copy(p, 0, r, off, p.Length); off += p.Length; }
        return r;
    }
    void ConsumeOutput(IntPtr sample) {
        uint len = 0;
        int hr = GetFn<GetTotalLengthFn>(sample, 45)(sample, out len);
        if (hr != S_OK || len == 0) { Log("WARN output_empty hr=" + Hr(hr)); return; }
        IntPtr cbuf;
        hr = GetFn<ConvertToContigBufferFn>(sample, 41)(sample, out cbuf);
        if (hr != S_OK || cbuf == IntPtr.Zero) { Log("WARN convert_to_contig hr=" + Hr(hr)); return; }
        IntPtr data; uint maxLen = 0, curLen = 0;
        hr = GetFn<LockFn>(cbuf, 3)(cbuf, out data, out maxLen, out curLen);
        if (hr != S_OK || data == IntPtr.Zero) { Log("WARN output_lock hr=" + Hr(hr)); Release(cbuf); return; }
        byte[] au = new byte[len];
        Marshal.Copy(data, au, 0, (int)len);
        GetFn<UnlockFn>(cbuf, 4)(cbuf);
        Release(cbuf);

        // keyframe flag: sample attribute first, then NAL scan
        uint clean = 0;
        bool keyAttr = GetU32(sample, MFSampleExtension_CleanPoint, out clean) == S_OK && clean != 0;
        bool hasSps, hasPps, hasIdr;
        List<byte[]> spsPps = new List<byte[]>();
        ScanNals(au, au.Length, out hasSps, out hasPps, out hasIdr, spsPps);
        bool key = keyAttr || hasIdr;
        if ((hasSps || hasPps) && spsPps.Count > 0) {
            byte[] hdr = Concat(spsPps);
            if (hasSps && hasPps) cachedSeqHeader = hdr; // complete parameter sets
            else if (cachedSeqHeader == null) cachedSeqHeader = hdr;
        }

        // build the AU for the ring. SPS/PPS are sent ONCE per stream (the first AU after start / geometry / region
        // rebuild, which is forced to be an IDR). Later IDRs (GOP / PLI) go out WITHOUT parameter sets - Android
        // MediaCodec kept reconfiguring on every 2 s IDR+SPS/PPS and flashed the picture. The SPS/PPS NALs NVENC
        // repeats in-band are stripped from subsequent AUs (the file output below still gets the raw AU).
        byte[] ringAu = au;
        bool ringHasSps = false;
        if (spsOnceArg == 0) {
            // legacy: every key AU carries SPS/PPS
            ringHasSps = hasSps || (key && cachedSeqHeader != null);
            if (key && !hasSps && cachedSeqHeader != null && cachedSeqHeader.Length > 0) {
                ringAu = new byte[cachedSeqHeader.Length + au.Length];
                Array.Copy(cachedSeqHeader, 0, ringAu, 0, cachedSeqHeader.Length);
                Array.Copy(au, 0, ringAu, cachedSeqHeader.Length, au.Length);
            }
        } else if (!streamSpsSent) {
            // 1.7.5: only a KEY (IDR) AU may carry the one-time SPS/PPS and set streamSpsSent. A P frame still in the
            // encoder pipeline when a forceIDR was requested must NOT consume the one-time prepend: 1.7.4 prepended
            // SPS/PPS to that P frame and set streamSpsSent=true, so the forced IDR went out WITHOUT SPS/PPS (if the
            // MFT repeated them in-band they were stripped) -> decoder never configured -> black picture.
            if (!key) {
                ringAu = (hasSps || hasPps) ? StripSpsPps(au) : au;
                ringHasSps = false;
            } else if (hasSps && hasPps) {
                ringAu = au; ringHasSps = true; streamSpsSent = true; totSpsSent++;
            } else if (cachedSeqHeader != null && cachedSeqHeader.Length > 0) {
                ringAu = new byte[cachedSeqHeader.Length + au.Length];
                Array.Copy(cachedSeqHeader, 0, ringAu, 0, cachedSeqHeader.Length);
                Array.Copy(au, 0, ringAu, cachedSeqHeader.Length, au.Length);
                ringHasSps = true; streamSpsSent = true; totSpsSent++;
            } else {
                ringAu = au; ringHasSps = false;   // key without parameter sets and no cached header: don't mark sent
            }
        } else if (hasSps || hasPps) {
            ringAu = StripSpsPps(au);
            totSpsStripped++;
        }

        // 1.7.7: size_spike RESTORED with a much higher threshold (1.7.6 removed it because 44 KB P frames re-triggered
        // IDR loops): non-key AU > EMA*3 AND > 150 KB, own >= 2 s spacing; the global 2 s KEY gate in TryFeedPending
        // still applies to the resulting forceIDR request.
        try {
            if (!key) {
                if (auEmaBytes <= 0) auEmaBytes = au.Length;
                bool spike = au.Length > 120000 && au.Length > auEmaBytes * 3.0;
                long nowSp = Now100();
                if (spike && !forceIdrPending && (lastSpikeForce100 == 0 || nowSp - lastSpikeForce100 >= 20000000L)) {
                    lastSpikeForce100 = nowSp;
                    forceIdrPending = true;
                    streamSpsSent = false;
                    Log("CTRL scene_change(size_spike au=" + au.Length + " ema=" + ((int)auEmaBytes) + ") -> forceIDR (>=2s gate)");
                }
                auEmaBytes = auEmaBytes * 0.9 + au.Length * 0.1;
            }
        } catch { }
        if (key) { long kt = Now100(); keyStamp100[keyStampIdx & 63] = kt; keyStampIdx++; }
        lastAuBytes = ringAu; lastAuKey = key; lastAuSps = ringHasSps; lastAuIdr = hasIdr;
        long ptsMs = -1;
        long pts100 = 0;
        if (GetFn<SampleGetI64Fn>(sample, 35)(sample, out pts100) == S_OK) ptsMs = pts100 / 10000;
        if (ptsMs < 0) ptsMs = sw.ElapsedMilliseconds;
        // encode latency = now (since first frame pts epoch) - the pts of this output sample
        if (encEpoch100 != 0 && pts100 >= 0) {
            double latMs = (Now100() - encEpoch100) / 10000.0 - pts100 / 10000.0;
            if (latMs >= 0 && latMs < 5000) { winLatMs += latMs; winLatN++; totLatMs += latMs; totLatN++; if (latMs > winMaxLatMs) winMaxLatMs = latMs; }
        }

        long t0 = Stopwatch.GetTimestamp();
        if (outFile != null) {
            if (!fileHasSps) {
                fileHasSps = true;
                // make the raw Annex-B file self-contained: prepend SPS/PPS if the first sample has none
                if (!hasSps && cachedSeqHeader != null && cachedSeqHeader.Length > 0)
                    outFile.Write(cachedSeqHeader, 0, cachedSeqHeader.Length);
            }
            outFile.Write(au, 0, au.Length);
        }
        if (view != null) PublishAu(ringAu, key, ringHasSps, width, height, ptsMs, hasIdr);
        long t1 = Stopwatch.GetTimestamp();
        double pubMs = (t1 - t0) * 1000.0 / Stopwatch.Frequency;

        outFrames++; totOutputs++; winOut++;
        totBytes += au.Length; winBytes += au.Length;
        if (au.Length > winPeakAu) winPeakAu = au.Length;
        if (key) { keyFrames++; totKeys++; winKey++; }
        if (verbose || outFrames <= 5) {
            Log(string.Format(System.Globalization.CultureInfo.InvariantCulture,
                "AU #{0} len={1} key={2} idr={3} sps={4} ptsMs={5} pub_ms={6:F2} head={7}",
                outFrames, au.Length, key, hasIdr, hasSps, ptsMs, pubMs, Hex(au, 16)));
        }
    }

    void PublishAu(byte[] au, bool key, bool hasSps, int w, int h, long ptsMs, bool hasIdr) {
        if (au.Length > slotPayload) {
            Log("WARN au_too_large len=" + au.Length + " slotPayload=" + slotPayload + " -> dropped from ring");
            return;
        }
        int slot = nextSlot;
        nextSlot = (nextSlot + 1) % slotCount;
        long slotBase = RingHeaderSize + (long)slot * slotStride;
        long hdrOff = slotBase;
        long dataOff = slotBase + RingSlotHeaderSize;
        // publish payload first, then slot header, then control block (single-writer ordering)
        view.WriteArray(dataOff, au, 0, au.Length);
        view.Write(hdrOff + 0, (uint)au.Length);
        uint flags = (key ? 1u : 0u) | (hasSps ? 2u : 0u) | (hasIdr ? 4u : 0u);
        view.Write(hdrOff + 4, flags);
        view.Write(hdrOff + 8, (uint)w);
        view.Write(hdrOff + 12, (uint)h);
        view.Write(hdrOff + 16, ptsMs);
        seq++;
        view.Write(hdrOff + 24, seq);
        Thread.MemoryBarrier();
        view.Write(32, slot);
        view.Write(24, seq);
        auCount++;
        bytesTotal += au.Length;
        view.Write(36, (int)auCount);
        view.Write(48, bytesTotal);
        if (key) {
            lastKeySeq = seq; lastKeyPtsMs = ptsMs;
            view.Write(64, lastKeyPtsMs);
            view.Write(72, (int)(lastKeySeq & 0x7FFFFFFF));
            view.Write(60, 1u | 2u | 4u | 8u); // alive | lastWasKey | hasKey | spsInLastKey
        } else {
            view.Write(60, 1u | 8u);
        }
        Thread.MemoryBarrier();
        if (frameEvent != IntPtr.Zero) SetEvent(frameEvent);
    }

    void WriteRingHeader() {
        for (int i = 0; i < RingHeaderSize; i++) view.Write((long)i, (byte)0);
        view.Write(0, 0); // magic written last
        view.Write(4, RingVersion);
        view.Write(8, (uint)width);
        view.Write(12, (uint)height);
        view.Write(16, (uint)targetFps);
        view.Write(20, (uint)slotCount);
        view.Write(24, 0L);
        view.Write(32, -1);
        view.Write(36, 0);
        view.Write(40, curBitrate);
        view.Write(44, 0);
        view.Write(48, 0L);
        view.Write(56, 1u); // codec H264
        view.Write(60, 1u); // alive
        view.Write(64, 0L);
        view.Write(72, 0);
        view.Write(76, (uint)slotPayload);
        view.Write(80, Process.GetCurrentProcess().Id);
        view.Write(84, 0);
        Thread.MemoryBarrier();
        view.Write(0, RingMagic);
        Thread.MemoryBarrier();
    }

    // =====================================================================================
    //  Cleanup
    // =====================================================================================
    static unsafe IntPtr AcquireMappedBase(MemoryMappedViewAccessor v) {
        byte* p = null;
        v.SafeMemoryMappedViewHandle.AcquirePointer(ref p);
        return (IntPtr)(p + v.PointerOffset);
    }
    static unsafe void ReleaseMappedBase(MemoryMappedViewAccessor v) {
        try { if (v != null) v.SafeMemoryMappedViewHandle.ReleasePointer(); } catch { }
    }

    /** 1.7.6: number of KEY AUs published in the last 10 s (STATS keys10s=). */
    int CountKeys10s() {
        long now = Now100();
        int n = 0;
        for (int i = 0; i < keyStamp100.Length; i++) {
            long kt = keyStamp100[i];
            if (kt != 0 && now - kt <= 100000000L && now >= kt) n++;
        }
        return n;
    }

    void Cleanup() {
        try { keepBusyRun = false; if (keepBusyThread != null) keepBusyThread.Join(600); } catch { }
        try { if (pool != null) pool.FrameArrived -= OnFrameArrived; } catch { }
        try { if (session != null) session.Dispose(); } catch { }
        try { if (pool != null) pool.Dispose(); } catch { }
        Direct3D11CaptureFrame old = Interlocked.Exchange(ref pendingFrame, null);
        if (old != null) { try { old.Dispose(); } catch { } }
        try { item = null; } catch { }
        try {
            if (mft != IntPtr.Zero) {
                GetFn<ProcessMessageFn>(mft, 23)(mft, 0x10000001 /* NOTIFY_END_STREAMING */, IntPtr.Zero);
                GetFn<ProcessMessageFn>(mft, 23)(mft, 0x10000002 /* NOTIFY_END_OF_STREAM */, IntPtr.Zero);
            }
        } catch { }
        if (view != null) { try { view.Write(60, 0u); Thread.MemoryBarrier(); } catch { } }
        if (outFile != null) { try { outFile.Flush(); outFile.Close(); } catch { } outFile = null; }
        if (mapAcquired) { ReleaseMappedBase(view); mapAcquired = false; }
        try { if (view != null) view.Dispose(); } catch { }
        try { if (mmf != null) mmf.Dispose(); } catch { }
        if (frameEvent != IntPtr.Zero) { try { CloseHandle(frameEvent); } catch { } frameEvent = IntPtr.Zero; }
        Release(eventGen); Release(codecApi); Release(mft); Release(dxgiManager); Release(attrStore);
        eventGen = codecApi = mft = dxgiManager = attrStore = IntPtr.Zero;
        Release(bgraInputView); Release(vp); Release(vpEnum);
        for (int i = 0; i < Nv12Buffers; i++) { Release(nv12View[i]); Release(nv12Tex[i]); nv12View[i] = IntPtr.Zero; nv12Tex[i] = IntPtr.Zero; }
        Release(bgraTex);
        try { CleanupGdi(); } catch { }
        Release(diffStaging); diffStaging = IntPtr.Zero; diffOk = false;
        Release(videoContext); Release(videoDevice);
        bgraInputView = vp = vpEnum = bgraTex = videoContext = videoDevice = IntPtr.Zero;
        Release(context); Release(dxgiDevice); Release(device);
        context = dxgiDevice = device = IntPtr.Zero;
        view = null; mmf = null; mapBase = IntPtr.Zero;
        try { IDisposable d = direct3DDevice as IDisposable; if (d != null) d.Dispose(); } catch { }
        direct3DDevice = null;
        try { MFShutdown(); } catch { }
        try { Release(keepAdapter); keepAdapter = IntPtr.Zero; } catch { }
    }
}

