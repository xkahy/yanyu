package com.xk.remote;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;

import java.io.EOFException;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * 1.7.21: client side of the YanYuRemoteSvc secure-desktop IPC (named pipe \\.\pipe\yanyu_secure_ipc).
 *
 * Wire protocol (see svc/PROTOCOL.md):
 *   client -> service (host main app -> service):
 *     [u32 LE len][UTF-8 JSON]   {"t":"hello"} | {"t":"input","ev":{...existing controller input JSON...}} | {"t":"keyframe"}
 *   service -> client (service -> host main app):
 *     [u8 kind][u32 LE len][payload]
 *       kind=0: UTF-8 JSON  {"t":"state","secure":true|false,"w":W,"h":H,"helper":true|false} | {"t":"bye"}
 *       kind=1: AU frame    [ptsMs u64 LE][key u8][w u16 LE][h u16 LE][auLen u32 LE][au bytes]  (H.264 Annex-B)
 *
 * The bridge reconnects forever (2 s back-off); when the service is not installed the pipe cannot be opened and the
 * host keeps its previous behaviour (log once per 30 s: "[secure] service pipe unavailable ...").
 */
final class SecureDesktopBridge implements AutoCloseable {
    interface Callbacks {
        /** secure desktop state from the service; helper=true when yy_secure_helper.exe is running on Winlogon. */
        void onState(boolean secure, int w, int h, boolean helperRunning);
        /** one H.264 Annex-B AU captured on the secure desktop (winlogon/UAC). */
        void onAu(byte[] au, long ptsMs, boolean key, int w, int h);
        /** service pipe connected / disconnected. */
        default void onConnection(boolean connected) { }
        /** 1.7.38: Winlogon cursor reported by the helper (x,y in primary-screen px; sw,sh screen size; visible). */
        default void onCursor(int x, int y, int sw, int sh, boolean visible) { }
    }

    static final String PIPE = System.getProperty("xk.secure.pipe", "\\\\.\\pipe\\yanyu_secure_ipc");
    private static final int MAX_JSON = 1024 * 1024;

    private final Callbacks cb;
    private final Consumer<String> log;
    private final Thread thread;
    private volatile boolean closed = false;
    private volatile boolean connected = false;
    private volatile boolean secure = false;
    private volatile boolean helperRunning = false;
    private volatile int outW = 1280, outH = 720;
    private volatile RandomAccessFile pipe;
    private volatile RandomAccessFile pipeConnR; // 1.7.28: second pipe connection used only for reading
    private volatile InputStream pipeIn;      // 1.7.27: two stream wrappers over the SAME pipe fd. RandomAccessFile's
    private volatile OutputStream pipeOut;    // read()/write() are synchronized on the RandomAccessFile object itself, so
                                              // the reader thread blocked in read() held that monitor and every write from
                                              // the probe thread blocked forever (secure_begin never reached the service).
    private volatile long lastUnavailableLogNs = 0;
    private volatile long lastSendFailLogNs = 0;
    private volatile boolean localDesktopSecure = false;   // 1.7.22: OpenInputDesktop in the user session (Winlogon == secure)
    private volatile long lastStateLogNs = 0;
    private final java.util.concurrent.locks.ReentrantLock writeLock = new java.util.concurrent.locks.ReentrantLock(); // 1.7.24: 带超时写锁，探测线程绝不卡死
    // 1.7.22: the service runs in session 0 where OpenInputDesktop cannot see the console session; the host app (user
    // session) polls its input desktop name and reports secure_begin/secure_end to the service.
    interface Win32U extends Library {
        Win32U INSTANCE = Native.load("user32", Win32U.class);
        Pointer OpenInputDesktop(int dwFlags, boolean fInherit, int dwDesiredAccess);
        boolean CloseDesktop(Pointer hDesktop);
        boolean GetUserObjectInformationW(Pointer hObj, int nIndex, Memory pvInfo, int nLength, Pointer lpnLengthNeeded);
    }
    private static final class ProbeResult { String name; int err; }
    private static ProbeResult probeInputDesktop() {
        ProbeResult r = new ProbeResult();
        try {
            Pointer h = Win32U.INSTANCE.OpenInputDesktop(0, false, 0x0001 | 0x0100);
            if (h == null) { r.err = Native.getLastError(); return r; }
            try {
                Memory buf = new Memory(512);
                Memory need = new Memory(8);
                if (Win32U.INSTANCE.GetUserObjectInformationW(h, 2, buf, 512, need)) r.name = buf.getWideString(0);
                else r.err = Native.getLastError();
            } finally { Win32U.INSTANCE.CloseDesktop(h); }
        } catch (Throwable t) { r.err = -1; r.name = null; }
        return r;
    }
    private void trace(String s) {
        if (!"1".equals(System.getProperty("xk.secure.trace", "0"))) return;
        try {
            java.io.File f = new java.io.File("YOUR_DATA_DIR\\probe_trace.log");
            byte[] tb = ((System.currentTimeMillis() % 100000000L) + " [" + ProcessHandle.current().pid() + "] " + s + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.nio.file.Files.write(f.toPath(), tb, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable ignore) { }
    }
    boolean localDesktopSecure() { return localDesktopSecure; }

    SecureDesktopBridge(Callbacks cb, Consumer<String> log) {
        this.cb = cb; this.log = log;
        this.thread = new Thread(this::loop, "secure-ipc");
        this.thread.setDaemon(true);
    }
    void start() {
        thread.start();
        Thread dp = new Thread(this::desktopPollLoop, "secure-desktop-poll");
        dp.setDaemon(true);
        dp.start();
    }
    /**
     * 1.7.23: 300 ms poll of the user-session input desktop with a 2-sample debounce:
     *   - OpenInputDesktop ok + name contains "Winlogon"        -> secure (lock screen or UAC secure desktop)
     *   - OpenInputDesktop FAILS (NULL / ACCESS_DENIED) x2      -> secure (UAC secure desktop: the user session cannot
     *                                                              open the Winlogon input desktop -> we are NOT on Default)
     *   - OpenInputDesktop ok + name "Default" (or other) x2    -> normal
     * On every state change the bridge sends {"t":"secure_begin"} / {"t":"secure_end"} to the service immediately.
     * Log (rate limited): "[secure] probe desktop=<name|FAIL> err=<n> -> secure|normal".
     */
    private void desktopPollLoop() {
        boolean reported = !localDesktopSecure;   // force a send after (re)connect: main loop also sends the current state
        int candSec = 0;                 // 1.7.40: normal->secure 仍用 2 样本去抖（50ms 采样 → ~100ms）
        long normalSinceNs = 0;          // 1.7.40: secure->normal 必须连续 Default >= 300ms（锁屏<->密码界面抖动不入 normal）
        final long NORMAL_HYSTERESIS_NS = 300_000_000L;
        long lastProbeLogNs = 0;
        while (!closed) {
          try {
            ProbeResult pr = probeInputDesktop();
            boolean failed = pr.name == null;
            boolean wl = !failed && pr.name != null && pr.name.toLowerCase().contains("winlogon");
            boolean def = !failed && pr.name != null && "default".equalsIgnoreCase(pr.name);
            boolean sampleSecure = wl || failed;   // failure => not on Default => secure desktop (UAC)
            // 1.7.27-diag: test hook (file YOUR_DATA_DIR\probe_force containing "secure"/"normal" overrides the probe;
            // absent file = disabled). Lets us exercise the secure_begin/secure_end send path without a real UAC prompt.
            try {
                java.io.File pf = new java.io.File("YOUR_DATA_DIR\\probe_force");
                if ("1".equals(System.getProperty("xk.secure.diag", "0")) && pf.exists()) {
                    String fv = new String(java.nio.file.Files.readAllBytes(pf.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim();
                    if ("secure".equalsIgnoreCase(fv)) { sampleSecure = true; def = false; }
                    else if ("normal".equalsIgnoreCase(fv)) { sampleSecure = false; def = true; }
                }
            } catch (Throwable ignore) { }
            boolean cur = localDesktopSecure;
            if (sampleSecure) {
                // -> secure: 快速（2 个样本）
                normalSinceNs = 0;
                if (!cur) {
                    candSec++;
                    if (candSec >= 2) {
                        candSec = 0;
                        cur = true; localDesktopSecure = true;
                        long now = System.nanoTime();
                        if (now - lastProbeLogNs >= 500_000_000L) {
                            lastProbeLogNs = now;
                            log.accept("[secure] probe desktop=" + (failed ? "FAIL" : pr.name) + " err=" + pr.err + " -> secure");
                        }
                    }
                } else candSec = 0;
            } else if (def) {
                // -> normal: 滞回（连续 Default 达到 1.5s 才退出 secure，避免锁屏<->密码界面抖动把状态打翻）
                candSec = 0;
                if (cur) {
                    long nowNs = System.nanoTime();
                    if (normalSinceNs == 0) normalSinceNs = nowNs;
                    if (nowNs - normalSinceNs >= NORMAL_HYSTERESIS_NS) {
                        normalSinceNs = 0; cur = false; localDesktopSecure = false;
                        if (nowNs - lastProbeLogNs >= 500_000_000L) {
                            lastProbeLogNs = nowNs;
                            log.accept("[secure] probe desktop=Default err=0 -> normal (after 300ms hysteresis)");
                        }
                    }
                }
            } else {
                // 其它桌面名（既非 Default 也非 Winlogon/FAIL）：两边计时都清零，保持当前状态
                candSec = 0; normalSinceNs = 0;
            }
            trace("iter fa=" + failed + " err=" + pr.err + " name=" + pr.name + " cur=" + cur + " reported=" + reported + " connected=" + connected + " candSec=" + candSec + " normalSinceNs=" + normalSinceNs);
            if (connected && cur != reported) {
                JsonObject o = new JsonObject();
                o.addProperty("t", cur ? "secure_begin" : "secure_end");
                boolean ok = sendJson(o);
                trace("send " + (cur ? "secure_begin" : "secure_end") + " ok=" + ok + " out=" + (pipeOut != null));
                if (ok) {
                    reported = cur;
                    log.accept("[secure] probe -> sent " + (cur ? "secure_begin" : "secure_end") + " (desktop=" + (failed ? "FAIL err=" + pr.err : pr.name) + ")");
                }
            }
            if (!connected) reported = !cur;   // reconnect: send again
          } catch (Throwable t) { trace("EX " + t); /* 1.7.24: 探测线程不能被异常打死，否则 secure 状态会永久卡住导致输入全被丢 */ }
            if (!sleep(50)) break;   // 1.7.40: 120ms -> 50ms 采样；secure->normal 300ms 滞回（快进快出、不翻同秒）
        }
    }
    boolean isConnected() { return connected && !closed; }
    boolean isSecure() { return secure; }
    boolean isHelperRunning() { return helperRunning; }
    int outputWidth() { return outW; }
    int outputHeight() { return outH; }

    /** Forward one controller input event (same JSON schema as InputInjector.handle) to the secure helper. */
    boolean sendInput(JsonObject ev) {
        if (ev == null) return false;
        JsonObject o = new JsonObject();
        o.addProperty("t", "input");
        o.add("ev", ev);
        return sendJson(o);
    }
    boolean requestKeyframe() {
        JsonObject o = new JsonObject();
        o.addProperty("t", "keyframe");
        return sendJson(o);
    }
    private boolean sendJson(JsonObject o) {
        OutputStream out = pipeOut;
        if (!connected || out == null) return false;
        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        if (b.length > MAX_JSON) return false;
        boolean locked = false;
        try {
            locked = writeLock.tryLock(50, java.util.concurrent.TimeUnit.MILLISECONDS); // 1.7.24: 写不出去就放弃本次（下个探测周期再试），绝不阻塞调用线程
            if (!locked) { logSendFail("writeLock busy", o); return false; }
            byte[] frame = new byte[4 + b.length];
            ByteBuffer.wrap(frame, 0, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(b.length);
            System.arraycopy(b, 0, frame, 4, b.length);
            out.write(frame);
            out.flush();
            return true;
        } catch (Throwable t) {
            logSendFail(t.toString(), o);
            return false;   // reader loop notices EOF and reconnects
        } finally {
            if (locked) writeLock.unlock();
        }
    }
    private void logSendFail(String why, JsonObject o) {
        long now = System.nanoTime();
        if (now - lastSendFailLogNs < 1_000_000_000L) return;
        lastSendFailLogNs = now;
        String t = o != null && o.has("t") && o.get("t").isJsonPrimitive() ? o.get("t").getAsString() : "?";
        log.accept("[secure] pipe send failed t=" + t + ": " + why);
    }

    private void loop() {
        byte[] lenBuf = new byte[4];
        while (!closed) {
            RandomAccessFile p = null, pr = null;
            try {
                // 1.7.28: two pipe connections: #1 host->service (we write), #2 service->host (we read). A single
                // synchronous pipe handle serializes ReadFile/WriteFile inside Windows, so a pending read blocked every
                // write (secure_begin stuck in FileOutputStream.writeBytes forever).
                p = new RandomAccessFile(PIPE, "rw");
                pipe = p;
                pipeOut = new FileOutputStream(p.getFD());
                pr = new RandomAccessFile(PIPE + "_out", "rw");   // second, dedicated server->host pipe
                pipeConnR = pr;
                FileInputStream fin = new FileInputStream(pr.getFD());
                pipeIn = fin;
                connected = true;
                secure = false; helperRunning = false;
                log.accept("[secure] service pipe connected");
                try { cb.onConnection(true); } catch (Throwable ignore) { }
                sendJson(hello());
                {
                    JsonObject o = new JsonObject();
                    o.addProperty("t", localDesktopSecure ? "secure_begin" : "secure_end");
                    sendJson(o);
                }
                boolean firstState = true;
                ByteBuffer hdr = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN);
                while (!closed) {
                    readFully(fin, hdr.array(), 5);
                    int kind = hdr.array()[0] & 0xFF;
                    int len = ByteBuffer.wrap(hdr.array(), 1, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    if (len < 0 || len > 16 * 1024 * 1024) throw new EOFException("bad frame len " + len);
                    byte[] payload = new byte[len];
                    readFully(fin, payload, len);
                    if (kind == 0) {
                        handleJson(new String(payload, StandardCharsets.UTF_8), firstState);
                        firstState = false;
                    } else if (kind == 1) {
                        handleAu(payload);
                    }
                }
            } catch (Throwable t) {
                boolean was = connected;
                connected = false;
                pipe = null;
                pipeIn = null; pipeOut = null;
                try { if (p != null) p.close(); } catch (Throwable ignore) { }
                try { if (pr != null) pr.close(); } catch (Throwable ignore) { }
                pipeConnR = null;
                // 1.7.22 (P1): on disconnect clear secure state IMMEDIATELY (never wait up to 30 s) and notify the host
                if (was) {
                    log.accept("[secure] service pipe disconnected: " + t.getMessage());
                    secure = false; helperRunning = false;
                    try { cb.onState(false, outW, outH, false); } catch (Throwable ignore) { }
                    try { cb.onConnection(false); } catch (Throwable ignore) { }
                }
                if (closed) break;
                long now = System.nanoTime();
                if (now - lastUnavailableLogNs >= 30_000_000_000L) {
                    lastUnavailableLogNs = now;
                    log.accept("[secure] service pipe unavailable (install YanYuRemoteSvc to capture lock screen/UAC): " + t.getMessage());
                }
                if (!sleep(2000)) break;
            }
        }
    }
    private static JsonObject hello() {
        JsonObject o = new JsonObject();
        o.addProperty("t", "hello");
        return o;
    }
    private static void readFully(InputStream in, byte[] b, int len) throws Exception {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) throw new EOFException("pipe closed");
            off += n;
        }
    }
    private boolean sleep(long ms) {
        try { Thread.sleep(ms); return true; } catch (InterruptedException ie) { return false; }
    }

    private void handleJson(String s, boolean forceState) {
        try {
            JsonElement e = JsonParser.parseString(s);
            if (e == null || !e.isJsonObject()) return;
            JsonObject o = e.getAsJsonObject();
            String t = o.has("t") && o.get("t").isJsonPrimitive() ? o.get("t").getAsString() : "";
            if ("state".equals(t)) {
                boolean sec = o.has("secure") && o.get("secure").getAsBoolean();
                int w = o.has("w") ? o.get("w").getAsInt() : outW;
                int h = o.has("h") ? o.get("h").getAsInt() : outH;
                boolean hr = o.has("helper") && o.get("helper").getAsBoolean();
                boolean changed = sec != secure || hr != helperRunning || w != outW || h != outH;
                secure = sec; helperRunning = hr; outW = w; outH = h;
                log.accept("[secure] state=" + (sec ? "secure" : "normal") + " helper=" + hr + " " + w + "x" + h
                    + " (desktop=" + (o.has("desktop") ? o.get("desktop").getAsString() : "?") + ")");
                if (changed || forceState) { try { cb.onState(sec, w, h, hr); } catch (Throwable ignore) { } }
            } else if ("cursor".equals(t)) {
                // 1.7.38: helper 上报的 Winlogon 光标（service 转发）→ host 在 secure 期间用它发 {"t":"cursor"}
                int x = o.has("x") ? o.get("x").getAsInt() : 0;
                int y = o.has("y") ? o.get("y").getAsInt() : 0;
                int sw = o.has("sw") ? o.get("sw").getAsInt() : 0;
                int sh = o.has("sh") ? o.get("sh").getAsInt() : 0;
                boolean v = o.has("v") && o.get("v").getAsBoolean();
                try { cb.onCursor(x, y, sw, sh, v); } catch (Throwable ignore) { }
            } else if ("bye".equals(t)) {
                connected = false;
                try { cb.onConnection(false); } catch (Throwable ignore) { }
            }
        } catch (Throwable ignore) { }
    }

    /** AU payload: [ptsMs u64 LE][key u8][w u16 LE][h u16 LE][auLen u32 LE][au]. */
    private void handleAu(byte[] payload) {
        if (payload == null || payload.length < 17) return;
        try {
            ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
            long ptsMs = b.getLong();
            boolean key = (b.get() & 0xFF) != 0;
            int w = b.getShort() & 0xFFFF;
            int h = b.getShort() & 0xFFFF;
            int auLen = b.getInt();
            if (auLen <= 0 || 17 + auLen > payload.length) return;
            byte[] au = new byte[auLen];
            System.arraycopy(payload, 17, au, 0, auLen);
            try { cb.onAu(au, ptsMs, key, w, h); } catch (Throwable ignore) { }
        } catch (Throwable ignore) { }
    }

    @Override public void close() {
        closed = true;
        try { thread.interrupt(); } catch (Throwable ignore) { }
        RandomAccessFile p = pipe, pr = pipeConnR;
        pipe = null; pipeIn = null; pipeOut = null; pipeConnR = null;
        if (p != null) { try { p.close(); } catch (Throwable ignore) { } }
        if (pr != null) { try { pr.close(); } catch (Throwable ignore) { } }
        connected = false;
    }
}
