package com.xk.remote;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import dev.onvoid.webrtc.client.CustomVideo;
import dev.onvoid.webrtc.media.FourCC;
import dev.onvoid.webrtc.media.video.NativeI420Buffer;
import dev.onvoid.webrtc.media.video.VideoBufferConverter;
import dev.onvoid.webrtc.media.video.VideoFrame;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * DXGI Desktop Duplication capture for normal console mode. A small C# helper (dxgi_capture.exe, extracted
 * from the jar) duplicates the primary output with D3D11 and publishes BGRA frames into a named shared memory
 * ring (3 slots + 64-byte header); this class maps it with JNA and converts directly BGRA -> I420 into WebRTC.
 *
 * Falls back to GDI by throwing from the constructor when DXGI/D3D11/DuplicateOutput is unavailable (RDP sessions,
 * hybrids where the output cannot be duplicated, VMs, helper startup failure). The HostEngine catches and uses
 * GdiScreenCapturer. The pointer is NOT in the DXGI image (host sends cursor separately).
 */
final class DxgiScreenCapturer implements AutoCloseable {
    private static final int FILE_MAP_READ = 0x0004;
    private static final int MAGIC = 0x584B4458;
    private static final int HEADER = 64;

    interface K32Shm extends Library {
        K32Shm INSTANCE = Native.load("kernel32", K32Shm.class);
        Pointer OpenFileMappingW(int dwDesiredAccess, boolean bInheritHandle, WString lpName);
        Pointer MapViewOfFile(Pointer hFileMappingObject, int dwDesiredAccess, int dwFileOffsetHigh, int dwFileOffsetLow, int dwNumberOfBytesToMap);
        boolean UnmapViewOfFile(Pointer lpBaseAddress);
        boolean CloseHandle(Pointer hObject);
        Pointer OpenEventW(int dwDesiredAccess, boolean bInheritHandle, WString lpName);
        int WaitForSingleObject(Pointer hHandle, int dwMilliseconds);
    }

    /** Where converted I420 frames go: the WebRTC CustomVideo track (native path) or an injector encoder. */
    private final java.util.function.Consumer<VideoFrame> out;
    private final Consumer<String> log;
    private final int targetFps;
    private final String backend; // "wgc" or "dxgi"
    // Registry of the current WGC shared-memory ring so BridgeVideoEncoder can tap the same capture without a
    // second WGC session (bridge encoder reads I420 slots and pipes them to NVENC).
    private static volatile String activeWgcMap;
    private static volatile int activeWgcW, activeWgcH;
    static String activeWgcMapName() { return activeWgcMap; }
    static int activeWgcWidth() { return activeWgcW; }
    static int activeWgcHeight() { return activeWgcH; }

    private Process proc;
    private final String mapName;
    private Thread readerThread, feederThread;
    private Pointer mapHandle, viewPtr, eventHandle;
    private ByteBuffer shm;
    private volatile boolean running = true;
    private volatile boolean ready = false;
    private volatile boolean eof = false;
    private volatile String readyLine = null;
    private volatile String lastErrorLine = null;
    private volatile int readyW, readyH, readySlots, readySlotSize, readyAdapter = -1, readyOutput = -1;
    private volatile long pushedFrames = 0;
    private volatile String helperExit = "";

    private int width, height, stride, frameBytes, slotSize, slotCount;
    private long mappingSize;
    private boolean nv12; // legacy NV12 shared memory (unused by v3 helper)
    private boolean i420; // WGC helper v3 publishes planar Y/U/V directly
    private byte[] nvTmpUv, nvTmpU, nvTmpV;
    private long lastSeq = 0;

    DxgiScreenCapturer(CustomVideo out, int targetFps, int maxW, int maxH, Consumer<String> log) {
        this(out, targetFps, maxW, maxH, log, false);
    }

    DxgiScreenCapturer(CustomVideo out, int targetFps, int maxW, int maxH, Consumer<String> log, boolean wgc) {
        this((java.util.function.Consumer<VideoFrame>) out::push, targetFps, maxW, maxH, log, wgc);
    }

    /**
     * Captures and hands each I420 frame to {@code out} synchronously (the frame stays valid only during the call;
     * the sink must copy what it needs).
     */
    DxgiScreenCapturer(java.util.function.Consumer<VideoFrame> out, int targetFps, int maxW, int maxH, Consumer<String> log, boolean wgc) {
        this.out = out;
        this.log = log;
        this.targetFps = Math.max(1, Math.min(240, targetFps));
        this.backend = wgc ? "wgc" : "dxgi";
        DpiAwareness.ensure();
        File helper = ensureHelper(wgc);
        this.mapName = "Local\\XKRemote" + (wgc ? "WGC_" : "DXGI_") + ProcessHandle.current().pid() + "_" + Long.toHexString(System.nanoTime());
        try {
            java.util.List<String> cmd = new java.util.ArrayList<>();
            cmd.add(helper.getAbsolutePath());
            cmd.add("--name"); cmd.add(mapName);
            cmd.add("--fps"); cmd.add(String.valueOf(this.targetFps));
            cmd.add("--static-grace-ms"); cmd.add(String.valueOf(Integer.getInteger("xk.static.grace.seconds", 120) * 1000));
            cmd.add("--static-keep-fps"); cmd.add(String.valueOf(Integer.getInteger("xk.static.keep.fps", 0)));
            cmd.add("--timeout"); cmd.add("16");
            cmd.add("--parent-pid"); cmd.add(String.valueOf(ProcessHandle.current().pid()));
            if (wgc) {
                String adapter = System.getProperty("xk.wgc.adapter");
                if (adapter != null && !adapter.trim().isEmpty()) { cmd.add("--adapter"); cmd.add(adapter.trim()); }
                // WGC helper v1.4.2 scales on GPU (VideoProcessor) and publishes NV12 at the requested target size.
                if (maxW > 0 && maxH > 0) {
                    cmd.add("--out-width"); cmd.add(String.valueOf(maxW));
                    cmd.add("--out-height"); cmd.add(String.valueOf(maxH));
                }
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            proc = pb.start();
        } catch (Exception e) {
            throw new IllegalStateException("启动 " + backend + " 采集助手失败: " + e.getMessage(), e);
        }
        readerThread = new Thread(this::readHelper, "dxgi-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        long deadline = System.currentTimeMillis() + Long.getLong("xk.dxgi.ready.ms", 2200L);
        synchronized (this) {
            while (!ready && !eof && System.currentTimeMillis() < deadline) {
                try { wait(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
        if (!ready) {
            String why = lastErrorLine != null ? lastErrorLine : (eof ? "采集助手提前退出（" + helperExit + "）" : "等待 READY 超时");
            close();
            throw new IllegalStateException(backend.toUpperCase(java.util.Locale.ROOT) + " 初始化失败: " + why);
        }
        // Java maps a fixed slot size; if native resolution is larger than the requested target we need scaling,
        // which the helper does not do -> fall back to GDI StretchBlt for this tier.
        if (!wgc && maxW > 0 && maxH > 0 && (readyW > maxW || readyH > maxH)) {
            int rw = readyW, rh = readyH;
            close();
            throw new IllegalStateException(backend.toUpperCase(java.util.Locale.ROOT) + " 原生分辨率 " + rw + "x" + rh + " 大于目标 " + maxW + "x" + maxH + "，回退 GDI 缩放");
        }
        this.width = readyW;
        this.height = readyH;
        this.i420 = wgc; // helper v3 (1.4.3) publishes planar I420
        this.nv12 = false;
        this.stride = i420 ? width : width * 4;
        this.frameBytes = i420 ? width * height * 3 / 2 : stride * height;
        this.slotCount = Math.max(1, readySlots);
        this.slotSize = Math.max(frameBytes, readySlotSize);
        this.mappingSize = HEADER + (long) slotSize * slotCount;
        if (mappingSize > Integer.MAX_VALUE) {
            close();
            throw new IllegalStateException("DXGI 共享内存过大: " + mappingSize);
        }
        try {
            K32Shm k = K32Shm.INSTANCE;
            mapHandle = k.OpenFileMappingW(FILE_MAP_READ, false, new WString(mapName));
            if (mapHandle == null) throw new IllegalStateException("OpenFileMapping 失败");
            viewPtr = k.MapViewOfFile(mapHandle, FILE_MAP_READ, 0, 0, (int) mappingSize);
            if (viewPtr == null) throw new IllegalStateException("MapViewOfFile 失败");
            shm = viewPtr.getByteBuffer(0, mappingSize);
            int magic = shm.getInt(0);
            int ver = shm.getInt(4);
            int hw = shm.getInt(8), hh = shm.getInt(12);
            if (magic != MAGIC || hw != width || hh != height || (wgc && ver < 3)) {
                throw new IllegalStateException("共享内存头无效 (magic=0x" + Integer.toHexString(magic) + ", ver=" + ver + ", " + hw + "x" + hh + ")");
            }
            if (wgc) {
                eventHandle = k.OpenEventW(0x00100000 /* SYNCHRONIZE */, false, new WString(mapName + "_evt"));
                log.accept("[wgc] frame event " + (eventHandle == null ? "NOT FOUND (fallback poll)" : "opened"));
            }
        } catch (Throwable t) {
            close();
            if (t instanceof IllegalStateException) throw (IllegalStateException) t;
            throw new IllegalStateException("映射 DXGI 共享内存失败: " + t.getMessage(), t);
        }
        if (wgc) { activeWgcMap = mapName; activeWgcW = width; activeWgcH = height; }
        feederThread = new Thread(this::feedLoop, "dxgi-feed");
        feederThread.setDaemon(true);
        feederThread.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 4));
        feederThread.start();
        log.accept("[" + backend + "] 采集已就绪 " + width + "x" + height + " @" + targetFps + "fps (adapter=" + readyAdapter + ", output=" + readyOutput + ")");
    }

    private void readHelper() {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                log.accept("[" + backend + "] " + line);
                if (line.startsWith("READY ")) {
                    String[] p = line.split(" ");
                    if (p.length >= 7) {
                        try {
                            readyW = Integer.parseInt(p[2]);
                            readyH = Integer.parseInt(p[3]);
                            readySlots = Integer.parseInt(p[4]);
                            readySlotSize = Integer.parseInt(p[5]);
                            readyAdapter = Integer.parseInt(p[6]);
                            readyOutput = p.length > 7 ? Integer.parseInt(p[7]) : -1;
                            readyLine = line;
                            ready = true;
                        } catch (Exception ignore) { }
                    }
                    synchronized (this) { notifyAll(); }
                } else if (line.startsWith("ERROR ")) {
                    lastErrorLine = line;
                }
            }
        } catch (Throwable ignore) {
        } finally {
            eof = true;
            int code = -1;
            try { if (proc != null && proc.waitFor(300, TimeUnit.MILLISECONDS)) code = proc.exitValue(); } catch (Throwable ignore) { }
            helperExit = "exit=" + code;
            synchronized (this) { notifyAll(); }
        }
    }

    private void feedLoop() {
        long localLastSeq = 0;
        long statStartNs = System.nanoTime(), winPushed = 0, winTorn = 0, winConvNs = 0, winPushNs = 0;
        while (running) {
            try {
                long seq = shm.getLong(24);
                if (seq == 0 || seq == localLastSeq) {
                    if (proc != null && !proc.isAlive()) break;
                    // Auto-reset frame event signaled by the helper after every publish. Check seq first, then wait;
                    // if the helper publishes in between, the event stays set and WaitForSingleObject returns at once.
                    if (eventHandle != null) K32Shm.INSTANCE.WaitForSingleObject(eventHandle, 30);
                    else LockSupport.parkNanos(500_000L);
                    continue;
                }
                int slot = shm.getInt(32);
                if (slot < 0 || slot >= slotCount) {
                    if (eventHandle != null) K32Shm.INSTANCE.WaitForSingleObject(eventHandle, 30);
                    else LockSupport.parkNanos(500_000L);
                    continue;
                }
                localLastSeq = seq;
                lastSeq = seq;
                int off = HEADER + slot * slotSize;
                ByteBuffer slice = shm.duplicate();
                slice.position(off);
                slice.limit(off + frameBytes);
                long c0 = System.nanoTime();
                NativeI420Buffer buf = NativeI420Buffer.allocate(width, height);
                if (i420) {
                    // Helper v3 already published planar I420 (Y, U, V): only three bulk copies.
                    int ySize = width * height;
                    int cw = width / 2, ch = height / 2, cs = cw * ch;
                    copyPlane(shm, off, ySize, buf.getDataY(), buf.getStrideY(), width, height);
                    copyPlane(shm, off + ySize, cs, buf.getDataU(), buf.getStrideU(), cw, ch);
                    copyPlane(shm, off + ySize + cs, cs, buf.getDataV(), buf.getStrideV(), cw, ch);
                } else if (nv12) {
                    // WGC helper already did BGRA->NV12 + scaling on the GPU. Only bulk-copy Y and deinterleave UV.
                    int ySize = width * height;
                    int cw = width / 2, ch = height / 2, cn = cw * ch, uvSize = cn * 2;
                    ByteBuffer yOut = buf.getDataY();
                    int sy = buf.getStrideY();
                    if (sy == width) {
                        ByteBuffer ys = shm.duplicate();
                        ys.position(off); ys.limit(off + ySize);
                        yOut.put(ys);
                    } else {
                        for (int y = 0; y < height; y++) {
                            ByteBuffer ys = shm.duplicate();
                            ys.position(off + y * width); ys.limit(off + (y + 1) * width);
                            yOut.position(y * sy);
                            yOut.put(ys);
                        }
                    }
                    if (nvTmpUv == null || nvTmpUv.length != uvSize) {
                        nvTmpUv = new byte[uvSize]; nvTmpU = new byte[cn]; nvTmpV = new byte[cn];
                    }
                    ByteBuffer uvs = shm.duplicate();
                    uvs.position(off + ySize); uvs.limit(off + ySize + uvSize);
                    uvs.get(nvTmpUv, 0, uvSize);
                    for (int i = 0, j = 0; i < cn; i++, j += 2) {
                        nvTmpU[i] = nvTmpUv[j];
                        nvTmpV[i] = nvTmpUv[j + 1];
                    }
                    ByteBuffer uOut = buf.getDataU(), vOut = buf.getDataV();
                    int su = buf.getStrideU(), sv = buf.getStrideV();
                    if (su == cw) uOut.put(nvTmpU, 0, cn);
                    else for (int y = 0; y < ch; y++) { uOut.position(y * su); uOut.put(nvTmpU, y * cw, cw); }
                    if (sv == cw) vOut.put(nvTmpV, 0, cn);
                    else for (int y = 0; y < ch; y++) { vOut.position(y * sv); vOut.put(nvTmpV, y * cw, cw); }
                } else {
                    VideoBufferConverter.convertToI420(slice, buf, FourCC.ARGB);
                }
                long c1 = System.nanoTime();
                // If the helper lapped all ring slots during conversion, drop this possibly-torn frame.
                long seqAfter = shm.getLong(24);
                if (seqAfter - seq >= slotCount) {
                    try { buf.release(); } catch (Throwable ignore) { }
                    winTorn++;
                    continue;
                }
                VideoFrame frame = new VideoFrame(buf, System.nanoTime());
                out.accept(frame);
                frame.release();
                long c2 = System.nanoTime();
                winConvNs += (c1 - c0); winPushNs += (c2 - c1); winPushed++;
                pushedFrames++;
                long nowNs = System.nanoTime();
                if (nowNs - statStartNs >= 2_000_000_000L && winPushed > 0) {
                    double secs = (nowNs - statStartNs) / 1e9;
                    log.accept("[" + backend + "] FEED fps=" + String.format(java.util.Locale.ROOT, "%.1f", winPushed / secs)
                        + " conv_ms=" + String.format(java.util.Locale.ROOT, "%.2f", winConvNs / 1e6 / winPushed)
                        + " push_ms=" + String.format(java.util.Locale.ROOT, "%.2f", winPushNs / 1e6 / winPushed)
                        + " torn=" + winTorn + " pushed=" + pushedFrames);
                    statStartNs = nowNs; winPushed = 0; winTorn = 0; winConvNs = 0; winPushNs = 0;
                }
            } catch (Throwable t) {
                log.accept("[" + backend + "] 推帧异常: " + t);
                LockSupport.parkNanos(2_000_000L);
            }
        }
    }

    /** Bulk-copies a tightly packed plane from the shared-memory ByteBuffer into a direct I420 plane. */
    private static void copyPlane(ByteBuffer src, int off, int size, ByteBuffer dst, int dstStride, int w, int h) {
        if (dstStride == w) {
            ByteBuffer s = src.duplicate();
            s.position(off);
            s.limit(off + size);
            dst.put(s);
        } else {
            for (int y = 0; y < h; y++) {
                ByteBuffer s = src.duplicate();
                s.position(off + y * w);
                s.limit(off + (y + 1) * w);
                dst.position(y * dstStride);
                dst.put(s);
            }
        }
    }

    public long pushedFrames() { return pushedFrames; }
    public int width() { return width; }
    public int height() { return height; }

    /** Alive until closed or the helper process exits; HostEngine uses this to fall back to GDI mid-session. */
    public boolean isAlive() {
        return running && proc != null && proc.isAlive();
    }

    @Override public void close() {
        running = false;
        if (mapName != null && mapName.equals(activeWgcMap)) { activeWgcMap = null; activeWgcW = 0; activeWgcH = 0; }
        Process p = proc;
        if (p != null) {
            try { p.destroy(); } catch (Throwable ignore) { }
        }
        if (feederThread != null) { try { feederThread.join(300); } catch (Throwable ignore) { } }
        if (eventHandle != null) { try { K32Shm.INSTANCE.CloseHandle(eventHandle); } catch (Throwable ignore) { } eventHandle = null; }
        if (viewPtr != null) { try { K32Shm.INSTANCE.UnmapViewOfFile(viewPtr); } catch (Throwable ignore) { } viewPtr = null; }
        if (mapHandle != null) { try { K32Shm.INSTANCE.CloseHandle(mapHandle); } catch (Throwable ignore) { } mapHandle = null; }
        shm = null;
        if (p != null) {
            try { if (!p.waitFor(500, TimeUnit.MILLISECONDS)) p.destroyForcibly(); } catch (Throwable ignore) { }
            try { p.getInputStream().close(); } catch (Throwable ignore) { }
        }
    }

    // ------------------------------------------------------------------ helper exe extraction

    private static final Object EXTRACT_LOCK = new Object();

    static File ensureHelper() { return ensureHelper(false); }

    /** Extracts /dxgi/dxgi_capture.exe or /dxgi/wgc_capture.exe from the jar into a temp folder. */
    static File ensureHelper(boolean wgc) {
        String override = System.getProperty(wgc ? "xk.wgc.helper" : "xk.dxgi.helper");
        if (override != null && !override.trim().isEmpty()) {
            File f = new File(override);
            if (f.isFile()) return f;
        }
        String exeName = wgc ? "wgc_capture.exe" : "dxgi_capture.exe";
        String resName = "/dxgi/" + exeName;
        File dir = new File(System.getProperty("java.io.tmpdir", "."), "xkremote-dxgi");
        File target = new File(dir, exeName);
        synchronized (EXTRACT_LOCK) {
            try {
                if (!dir.exists()) dir.mkdirs();
                try (InputStream in = DxgiScreenCapturer.class.getResourceAsStream(resName)) {
                    if (in == null) {
                        if (target.isFile() && target.length() > 4096) return target;
                        throw new IllegalStateException("jar 内缺少 " + resName);
                    }
                    byte[] data = in.readAllBytes();
                    // Compare content, not just length: an updated helper can have the same byte size as the cached
                    // copy from a previous version (this caused a stale wgc_capture.exe to be reused after rebuild).
                    if (target.isFile() && target.length() == data.length) {
                        try {
                            if (java.util.Arrays.equals(data, java.nio.file.Files.readAllBytes(target.toPath()))) return target;
                        } catch (Exception ignore) { }
                    }
                    try {
                        try (FileOutputStream fos = new FileOutputStream(target)) { fos.write(data); }
                        return target;
                    } catch (Exception locked) {
                        // A running helper may still lock the old exe. Fall back to a uniquely named copy so upgrades
                        // and smoke tests never depend on terminating an old capture process.
                        File alt = new File(dir, exeName.replace(".exe", "") + "_" + System.nanoTime() + ".exe");
                        try (FileOutputStream fos = new FileOutputStream(alt)) { fos.write(data); }
                        return alt;
                    }
                }
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("释放 " + exeName + " 失败: " + e.getMessage(), e);
            }
        }
    }
}
