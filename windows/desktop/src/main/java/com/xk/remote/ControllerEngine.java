package com.xk.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.onvoid.webrtc.client.DataChannel;
import dev.onvoid.webrtc.client.Message;
import dev.onvoid.webrtc.client.Peer;
import dev.onvoid.webrtc.client.PeerOptions;
import dev.onvoid.webrtc.client.PeerState;
import dev.onvoid.webrtc.client.RemoteAudio;
import dev.onvoid.webrtc.client.RemoteVideo;
import dev.onvoid.webrtc.client.SignalMessage;
import dev.onvoid.webrtc.client.VideoStats;
import dev.onvoid.webrtc.RTCStats;
import dev.onvoid.webrtc.RTCStatsReport;
import dev.onvoid.webrtc.RTCStatsType;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Controller side: receives the host's WebRTC video track (H.264/VP8) and sends input over a data channel. */
public class ControllerEngine {
    public interface Listener {
        void onStatus(String text);
        void onConnected();
        void onDisconnected(String reason);
        void onVideo(RemoteVideo video);
        void onTransport(String text);
        void onLog(String line);
        default void onChannelText(String text) { }
        /** Binary DataChannel message (file-transfer frames: [4-byte tag][4-byte BE id][payload]). */
        default void onChannelBinary(byte[] data) { }
        /** WebRTC is CONNECTED and the "xk" DataChannel exists — ready for file-only operation (no video needed). */
        default void onChannelReady() { }
        default void onAudio(RemoteAudio audio) { }
        /** Live inbound video stats (codec, picture size, fps, bitrate). Default keeps older listeners source/binary compatible. */
        default void onVideoStats(String codec, int width, int height, double fps, long kbps) { }
        /**
         * Structured pairing rejection (bad_code / busy / disabled / no_screen / start_failed / rate_limited ...).
         * Called just before onDisconnected for the same rejection. Default keeps older listeners compatible.
         */
        default void onRejected(String reason, String message) { }
        /** Smoothed data-channel round-trip latency in milliseconds (updated on each pong with ts). */
        default void onLatency(double rttMs) { }
        /** WebRTC inbound packet loss percentage (0..100); omitted when stats are unavailable. */
        default void onPacketLoss(double lossPct) { }
        /** Estimated receiver frame delay (jitter-buffer delay + decode time) in ms; -1/omitted when unavailable. */
        default void onFrameDelay(double frameDelayMs) { }
        /** Remote pointer position in host screen pixels + host screen size + visibility (cursor data channel). */
        default void onCursor(int x, int y, int screenW, int screenH, boolean visible) { }
        /** WebRTC connected but no video frame arrived within the timeout (possible lock screen / disconnected session). */
        default void onNoFirstFrame(String message) { }
    }

    private final Config cfg;
    private final SignalClient signal;
    private final Listener listener;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "connect-timer"); t.setDaemon(true); return t;
    });

    private volatile String targetId;
    private volatile Peer peer;
    private volatile DataChannel channel;
    private volatile boolean connecting = false;
    private volatile boolean connected = false;
    private volatile boolean lanHint = false;
    /** This connection attempt is a file-only session (device-list 「文件」): no video/audio, no first-frame watchdog. */
    private volatile boolean fileOnly = false;
    private volatile boolean channelReadyNotified = false;
    /** Region mode (host-confirmed): pointer moves are tagged "relTo":"region" with nx,ny = 0..1 inside the region. */
    private volatile boolean regionMode = false;
    private volatile long connectSeq = 0;
    private volatile boolean firstFrameReceived = false;
    private final long noFrameTimeoutMs = Math.max(300L, Long.getLong("xk.noframe.timeout.ms", 2500L));
    // Host-side hardware encoder helper ("encoder":"zero" in quality_state) may need several seconds for its first
    // IDR (external helper start + MFT init). Such sessions get a relaxed first-frame watchdog.
    private final long zeroNoFrameTimeoutMs = Math.max(3000L, Long.getLong("xk.zeroframe.timeout.ms", 15000L));
    private volatile boolean zeroEncoder = false;
    private volatile long connectedAtMs = 0;
    private final List<String> pendingSignals = new ArrayList<>();

    // ---- low-latency helpers ----
    private volatile double rttEmaMs = -1; // exponential moving average of data-channel RTT
    private final Object moveLock = new Object();
    private double pendingMoveX, pendingMoveY;
    private boolean movePending = false, moveFlushScheduled = false;
    private long lastMoveSentNanos = 0;

    public ControllerEngine(Config cfg, SignalClient signal, Listener listener) {
        this.cfg = cfg; this.signal = signal; this.listener = listener;
        // Data-channel latency probe every 2 seconds while connected (pong echoes ts; old hosts may reply without ts).
        timer.scheduleAtFixedRate(() -> {
            try { if (connected && channel != null) sendPing(); } catch (Throwable ignore) { }
        }, 2000, 2000, TimeUnit.MILLISECONDS);
        signal.addListener(new SignalClient.Listener() {
            @Override public void onRelay(String from, JsonObject data) { handleRelay(from, data); }
            @Override public void onSignalStatus(boolean online, String text) { }
            @Override public void onSignalError(String text) {
                if (text != null && text.startsWith("relay_error:") && connecting && peer == null) fail("对方不在线");
            }
        });
    }

    private void log(String s) { try { listener.onLog(s); } catch (Exception e) {} }

    public boolean isConnected() { return connected && channel != null; }
    public boolean isConnecting() { return connecting; }
    public String targetId() { return targetId; }
    /** True while the current attempt/connection is a file-only session (no video/audio tracks, no frame watchdog). */
    public boolean isFileOnly() { return fileOnly; }

    public void connect(String peerId, String code) { connect(peerId, code, false); }

    /** Device-list 「文件」 entry: connect with {"kind":"connect","fileOnly":true} — DataChannel + file protocol only. */
    public void connectFileOnly(String peerId, String code) { connect(peerId, code, true); }

    private void connect(String peerId, String code, boolean fileOnlyArg) {
        if (peerId == null || !peerId.matches("\\d{6,12}")) { listener.onDisconnected("对方 ID 格式不正确"); return; }
        if (!signal.isOnline()) { listener.onDisconnected("暂时连不上服务，请稍后重试"); return; }
        if (peer != null) disconnect("重新连接", false);
        final long seq;
        synchronized (this) {
            targetId = peerId;
            connecting = true;
            fileOnly = fileOnlyArg;
            channelReadyNotified = false;
            regionMode = false;
            firstFrameReceived = false;
            zeroEncoder = false;
            pendingSignals.clear();
            lanHint = false;
            seq = ++connectSeq;
            listener.onStatus(fileOnlyArg ? ("正在向 " + peerId + " 发起文件连接配对…") : ("正在向 " + peerId + " 发起配对…"));
            // File-only connection (device-list 「文件」): host creates only Peer + DataChannel("xk") + FileShareHost.
            // Older hosts ignore the extra field and fall back to their normal session; newer hosts honor it.
            signal.relay(peerId, connectMessage(cfg, peerId, code, fileOnlyArg, LanUtil.toJson(LanUtil.localIPv4())));
        }
        timer.schedule(() -> {
            if (connecting && seq == connectSeq && peer == null) fail("请求超时（对方不在线或未接受）");
        }, 15, TimeUnit.SECONDS);
    }

    private void handleRelay(String from, JsonObject data) {
        String t = targetId;
        if (t == null || from == null || !from.equals(t)) return;
        String kind = data.has("kind") ? data.get("kind").getAsString() : "";
        if ("reject".equals(kind)) {
            String reason = data.has("reason") ? data.get("reason").getAsString() : "";
            String msg;
            switch (reason) {
                case "bad_code": msg = "配对码错误"; break;
                case "busy": msg = "对方正忙（已有控制端连接）"; break;
                case "disabled": msg = "对方已关闭被控"; break;
                case "no_screen": msg = "对方电脑已锁屏，没有可采集的屏幕"; break;
                case "start_failed": msg = "对方启动视频采集失败"; break;
                case "rate_limited": msg = "尝试次数过多，请稍后再试"; break;
                default: msg = "对方拒绝：" + reason;
            }
            try { listener.onRejected(reason, msg); } catch (Exception ignore) { }
            fail(msg);
        } else if ("accept".equals(kind)) {
            synchronized (this) {
                connecting = false;
                if (peer != null) return;
                lanHint = data.has("lan") && data.get("lan").getAsBoolean();
                listener.onStatus(fileOnly ? "配对成功，正在建立文件连接…" : "配对成功，正在建立视频连接…");
                try { startViewerPeer(t); } catch (Exception e) { fail("创建连接失败: " + e.getMessage()); }
                final Peer accepted = peer;
                final long acceptedSeq = connectSeq;
                timer.schedule(() -> {
                    if (accepted != null && peer == accepted && !connected && connectSeq == acceptedSeq) {
                        if (fileOnly) fail("建立文件连接超时（对方可能未响应，或版本过旧未启用 fileOnly）");
                        else fail("建立视频连接超时（对方可能锁屏或没有可采集的屏幕）");
                    }
                }, 20, TimeUnit.SECONDS);
            }
        } else if ("signal".equals(kind)) {
            try {
                JsonObject msg = data.getAsJsonObject("msg");
                if (msg == null) return;
                String json = msg.toString();
                synchronized (this) {
                    Peer p = peer;
                    if (p == null) { pendingSignals.add(json); return; }
                    p.signal(SignalMessage.fromJson(json));
                }
            } catch (Exception e) { log("处理信令失败: " + e.getMessage()); }
        } else if ("bye".equals(kind)) {
            fail("对方已断开");
        }
    }

    private void startViewerPeer(final String peerId) {
        PeerOptions.Builder ob = PeerOptions.builder()
            .name("XKController-" + cfg.id)
            .polite(true)
            .signaling(msg -> {
                try {
                    JsonObject out = new JsonObject();
                    out.addProperty("kind", "signal");
                    out.add("msg", JsonParser.parseString(msg.toJson()));
                    signal.relay(peerId, out);
                } catch (Exception e) { log("转发信令失败: " + e.getMessage()); }
            });
        if (cfg.iceServers != null) {
            for (Config.Ice i : cfg.iceServers) {
                if (i.urls == null) continue;
                for (String u : i.urls) {
                    if (u == null || u.isEmpty()) continue;
                    if (i.username != null && !i.username.isEmpty())
                        ob.iceServer(u, i.username, i.password == null ? "" : i.password);
                    else ob.iceServer(u);
                }
            }
        }
        if (Boolean.getBoolean("xk.forceRelay")) ob.relayOnly(true);
        Peer p = RtcRuntime.get().createPeer(ob.build());
        peer = p;
        p.onStateChange(state -> {
            log("连接: " + state);
            if (state == PeerState.CONNECTED) {
                connected = true;
                if (channel != null) {
                    try { sendPing(); log("数据通道就绪，已发送 ping"); } catch (Exception e) {}
                }
                listener.onConnected();
                final Peer connectedPeer = p;
                final long seqAtConnect = connectSeq;
                connectedAtMs = System.currentTimeMillis();
                if (!fileOnly) {
                    // If WebRTC connects but no decoded video frame arrives (host locked/disconnected session), notify the UI
                    // and end this attempt so the lock-screen downgrade flow can run. A host that announces
                    // {"encoder":"zero"} in quality_state gets the relaxed zeroNoFrameTimeoutMs instead of 2500ms.
                    // File-only connections have no video at all, so the watchdog is skipped for them.
                    scheduleNoFrameCheck(connectedPeer, seqAtConnect, noFrameTimeoutMs);
                }
                maybeNotifyChannelReady();
            } else if ((state == PeerState.FAILED || state == PeerState.CLOSED) && peer == p) {
                fail("连接结束: " + state);
            }
        });
        p.onError(e -> log("连接错误: " + (e == null ? "" : e.getMessage())));
        p.onTrack(track -> {
            try {
                if (fileOnly) {
                    // File-only connection: no video/audio is expected. An older host may still send tracks after
                    // ignoring fileOnly; ignore them so no control/session UI or frame sinks are created here.
                    log("文件连接忽略远端轨道: " + track.kind());
                    return;
                }
                log("收到远端轨道: " + track.kind());
                if (track.isVideo()) {
                    final RemoteVideo rv = track.asVideo();
                    try {
                        // Independent sink (RemoteVideo supports multiple sinks) just to mark the first decoded frame.
                        rv.onFrame(f -> { firstFrameReceived = true; });
                    } catch (Exception ignore) { }
                    listener.onVideo(rv);
                } else if (track.isAudio()) {
                    log("收到远端音频轨");
                    listener.onAudio(track.asAudio());
                }
            } catch (Exception e) { log("注册视频失败: " + e.getMessage()); }
        });
        p.onChannel(ch -> {
            channel = ch;
            log("数据通道已就绪 (" + ch + ")");
            ch.onMessage(m -> {
                if (m == null) return;
                if (m.isText()) {
                    String txt = m.text();
                    if (txt != null) {
                        if (!handlePong(txt) && !handleCursor(txt) && !handleEncoderHint(txt)) handleNoScreen(txt);
                    }
                    try { listener.onChannelText(txt); } catch (Exception e) { }
                } else {
                    // Binary frames (file download chunks) use the same ordered "xk" DataChannel.
                    byte[] bytes = m.bytes();
                    if (bytes != null) {
                        try { listener.onChannelBinary(bytes); } catch (Exception e) { }
                    }
                }
            });
            if (connected) { try { sendPing(); } catch (Exception e) {} }
            maybeNotifyChannelReady();
        });
        p.onStats(Duration.ofSeconds(1), stats -> {
            try {
                String ct = stats.candidateType();
                if (ct != null) listener.onTransport(RtcRuntime.candidateText(ct, lanHint));
                List<VideoStats> in = stats.inboundVideo();
                if (!in.isEmpty()) {
                    VideoStats v = in.get(0);
                    if (v.width() > 0) {
                        log("接收视频 " + v.codec() + " " + v.width() + "x" + v.height() + " "
                            + String.format(Locale.ROOT, "%.0f", v.framesPerSecond()) + "fps "
                            + (Math.max(0, stats.incomingBitrate()) / 1000) + "kbps");
                        try {
                            listener.onVideoStats(v.codec(), v.width(), v.height(), v.framesPerSecond(), Math.max(0, stats.incomingBitrate()) / 1000);
                        } catch (Exception ignore) { }
                        try {
                            double lossFrac = stats.recentPacketLoss();
                            if (lossFrac < 0) lossFrac = stats.packetLoss();
                            double lossPct = lossFrac * 100.0;
                            if (!Double.isNaN(lossPct) && !Double.isInfinite(lossPct)) {
                                listener.onPacketLoss(Math.max(0.0, Math.min(100.0, lossPct)));
                            }
                        } catch (Exception ignore) { }
                        try {
                            double frmMs = extractFrameDelayMs(stats);
                            if (frmMs >= 0) listener.onFrameDelay(frmMs);
                        } catch (Exception ignore) { }
                    }
                }
            } catch (Exception e) {}
        });
        List<String> queued;
        synchronized (this) { queued = new ArrayList<>(pendingSignals); pendingSignals.clear(); }
        for (String json : queued) {
            try { p.signal(SignalMessage.fromJson(json)); } catch (Exception e) { log("处理缓存信令失败: " + e.getMessage()); }
        }
    }

    /** Fires {@link Listener#onChannelReady()} exactly once per connection as soon as CONNECTED + "xk" channel exist. */
    /**
     * Builds the signaling connect message. File-only connections (device-list 「文件」) add {@code "fileOnly":true};
     * normal remote-control connects keep the original fields (older hosts and the relay ignore the extra field).
     */
    static JsonObject connectMessage(Config cfg, String peerId, String code, boolean fileOnly, JsonArray lan) {
        JsonObject d = new JsonObject();
        d.addProperty("kind", "connect");
        d.addProperty("code", code == null ? "" : code.trim());
        d.addProperty("from", cfg.id);
        d.addProperty("name", cfg.name == null ? "" : cfg.name);
        d.addProperty("proto", "xkrdp-video/1");
        if (fileOnly) d.addProperty("fileOnly", true);
        d.add("lan", lan == null ? new JsonArray() : lan);
        return d;
    }

    private void maybeNotifyChannelReady() {
        if (!connected || channel == null || channelReadyNotified) return;
        channelReadyNotified = true;
        try { listener.onChannelReady(); } catch (Exception ignore) { }
    }

    private void send(JsonObject o) {
        DataChannel ch = channel;
        if (ch != null) { try { ch.send(o.toString()); } catch (Exception e) { log("发送失败: " + e.getMessage()); } }
    }

    /**
     * Sends a raw JSON text over the connected "xk" DataChannel (used by the file-transfer controller).
     * Returns false when the session is not connected; send failures are logged and reported as false.
     */
    public boolean sendChannelText(String text) {
        DataChannel ch = channel;
        if (ch == null || !connected || text == null) return false;
        try { ch.send(text); return true; }
        catch (Exception e) { log("发送失败: " + e.getMessage()); return false; }
    }

    /** Sends a binary DataChannel frame (file-transfer chunk). Returns false when not connected. */
    public boolean sendChannelBinary(byte[] data) {
        DataChannel ch = channel;
        if (ch == null || !connected || data == null) return false;
        try { ch.send(data); return true; }
        catch (Exception e) { log("发送失败: " + e.getMessage()); return false; }
    }

    /** Bytes queued in the DataChannel but not yet sent (0 when no channel is open) — used for send flow control. */
    public long channelBufferedAmount() {
        DataChannel ch = channel;
        if (ch == null) return 0;
        try { return ch.bufferedAmount(); } catch (Exception e) { return 0; }
    }

    /**
     * Receiver-side frame delay estimate from WebRTC inbound-video stats:
     * jitterBufferDelay / jitterBufferEmittedCount + totalDecodeTime / framesDecoded.
     * Returns -1 when the native report does not expose those attributes.
     */
    private static double extractFrameDelayMs(dev.onvoid.webrtc.client.PeerStats stats) {
        try {
            RTCStatsReport rep = stats.report();
            if (rep == null) return -1;
            for (RTCStats rs : rep.getStats().values()) {
                if (rs == null || rs.getType() != RTCStatsType.INBOUND_RTP) continue;
                java.util.Map<String, Object> at = rs.getAttributes();
                if (at == null || !"video".equals(at.get("kind"))) continue;
                double jbDelay = 0, jbCount = 0, decTime = 0, decFrames = 0;
                Object o = at.get("jitterBufferDelay");
                if (o instanceof Number) jbDelay = ((Number) o).doubleValue();
                o = at.get("jitterBufferEmittedCount");
                if (o instanceof Number) jbCount = ((Number) o).doubleValue();
                o = at.get("totalDecodeTime");
                if (o instanceof Number) decTime = ((Number) o).doubleValue();
                o = at.get("framesDecoded");
                if (o instanceof Number) decFrames = ((Number) o).doubleValue();
                double ms = -1;
                if (jbCount > 0) ms = Math.max(0, jbDelay / jbCount * 1000.0);
                if (decFrames > 0) {
                    double d = Math.max(0, decTime / decFrames * 1000.0);
                    ms = ms < 0 ? d : ms + d;
                }
                if (ms >= 0) return Math.min(10000.0, ms);
            }
        } catch (Throwable ignore) { }
        return -1;
    }

    /** Sends {"t":"ping","ts":now}; the host echoes the same ts in {"t":"pong","ts":...}. */
    private void sendPing() {
        DataChannel ch = channel;
        if (ch == null || !connected) return;
        JsonObject o = new JsonObject();
        o.addProperty("t", "ping");
        o.addProperty("ts", System.currentTimeMillis());
        try { ch.send(o.toString()); } catch (Exception e) { log("发送 ping 失败: " + e.getMessage()); }
    }

    /** Handles pong replies; old hosts may answer without ts (kept compatible, no RTT sample). */
    private boolean handlePong(String txt) {
        if (txt == null || !txt.contains("pong")) return false;
        try {
            JsonObject m = JsonParser.parseString(txt).getAsJsonObject();
            String t = m.has("t") ? m.get("t").getAsString() : "";
            if (!"pong".equals(t)) return false;
            if (m.has("ts") && m.get("ts").isJsonPrimitive()) {
                long ts = m.get("ts").getAsLong();
                double sample = Math.max(0.0, Math.min(60000.0, System.currentTimeMillis() - ts));
                double prev = rttEmaMs;
                rttEmaMs = prev < 0 ? sample : (prev * 0.7 + sample * 0.3); // exponential moving average
                try { listener.onLatency(rttEmaMs); } catch (Exception ignore) { }
            } else {
                log("数据通道回包正常 (旧版 pong，无 ts)");
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Cursor channel message from the host: {"t":"cursor","x","y","sw","sh","v"}. */
    private boolean handleCursor(String txt) {
        if (txt == null || !txt.contains("cursor")) return false;
        try {
            JsonObject m = JsonParser.parseString(txt).getAsJsonObject();
            String t = m.has("t") ? m.get("t").getAsString() : "";
            if (!"cursor".equals(t)) return false;
            int x = m.has("x") ? m.get("x").getAsInt() : 0;
            int y = m.has("y") ? m.get("y").getAsInt() : 0;
            int sw = m.has("sw") ? m.get("sw").getAsInt() : 0;
            int sh = m.has("sh") ? m.get("sh").getAsInt() : 0;
            boolean v = !m.has("v") || m.get("v").getAsBoolean();
            if (sw <= 0 || sh <= 0) return true;
            try { listener.onCursor(x, y, sw, sh, v); } catch (Exception ignore) { }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Host-reported late no_screen on the data channel: {"t":"no_screen","msg":"电脑已锁屏或会话已断开"}.
     * Treated exactly like a pairing rejection with reason no_screen (same listener callback order).
     */
    /**
     * Schedules the first-frame watchdog. When the host announced {"encoder":"zero"} (quality_state), the deadline is
     * zeroNoFrameTimeoutMs (default 15s) instead of the 2.5s default; the same check re-arms itself when the hint
     * arrives after the first timer was already scheduled.
     */
    private void scheduleNoFrameCheck(final Peer connectedPeer, final long seqAtConnect, long firstDelayMs) {
        timer.schedule(() -> {
            if (!(peer == connectedPeer && connected && connectSeq == seqAtConnect && !firstFrameReceived)) return;
            long elapsed = System.currentTimeMillis() - connectedAtMs;
            long limit = zeroEncoder ? zeroNoFrameTimeoutMs : noFrameTimeoutMs;
            if (elapsed + 100 < limit) {
                // watchdog limit grew while waiting (encoder=zero hint arrived): re-arm for the remainder
                log("首帧看门狗重排: 已等 " + elapsed + "ms, 上限 " + limit + "ms" + (zeroEncoder ? " (zero 编码)" : ""));
                scheduleNoFrameCheck(connectedPeer, seqAtConnect, Math.max(50L, limit - elapsed));
                return;
            }
            String msg = "对方已连接，但还没收到画面（可能已锁屏或会话断开）";
            log("已连接但 " + limit + "ms 内未收到任何视频帧");
            try { listener.onNoFirstFrame(msg); } catch (Exception ignore) { }
            fail(msg);
        }, Math.max(50L, firstDelayMs), TimeUnit.MILLISECONDS);
    }

    /** Parses the host quality_state encoder hint; "zero" relaxes the first-frame watchdog. */
    private boolean handleEncoderHint(String txt) {
        if (txt == null || !txt.contains("quality_state") || !txt.contains("encoder")) return false;
        try {
            JsonObject m = JsonParser.parseString(txt).getAsJsonObject();
            String t = m.has("t") ? m.get("t").getAsString() : "";
            if (!"quality_state".equals(t)) return false;
            String enc = m.has("encoder") && !m.get("encoder").isJsonNull() ? m.get("encoder").getAsString() : "";
            boolean z = "zero".equalsIgnoreCase(enc);
            if (z != zeroEncoder) {
                zeroEncoder = z;
                log("对端编码方式: " + enc + (z ? "，首帧看门狗放宽到 " + zeroNoFrameTimeoutMs + "ms" : ""));
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean handleNoScreen(String txt) {
        if (txt == null || !txt.contains("no_screen")) return false;
        try {
            JsonObject m = JsonParser.parseString(txt).getAsJsonObject();
            String t = m.has("t") ? m.get("t").getAsString() : "";
            if (!"no_screen".equals(t)) return false;
            String msg = m.has("msg") && !m.get("msg").isJsonNull() ? m.get("msg").getAsString() : "";
            if (msg == null || msg.trim().isEmpty()) msg = "电脑已锁屏或会话已断开";
            log("收到被控端 no_screen 数据消息: " + msg);
            try { listener.onRejected("no_screen", msg); } catch (Exception ignore) { }
            fail(msg);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Test hook: feed a data-channel text message through the real no_screen parser/callback path (no peer needed). */
    boolean handleNoScreenTextForTest(String txt) { return handleNoScreen(txt); }

    // ---- mouse-move throttle: at most one "move" per 16ms, always keeping the latest position ----

    private static final long MOVE_INTERVAL_NANOS = 16_000_000L;

    public void move(double nx, double ny) {
        final double x = clamp01(nx), y = clamp01(ny);
        boolean sendNow = false;
        long waitNanos = 0;
        synchronized (moveLock) {
            pendingMoveX = x;
            pendingMoveY = y;
            movePending = true;
            if (!moveFlushScheduled) {
                long now = System.nanoTime();
                long due = lastMoveSentNanos + MOVE_INTERVAL_NANOS;
                if (now >= due) {
                    movePending = false;
                    lastMoveSentNanos = now;
                    sendNow = true;
                } else {
                    moveFlushScheduled = true;
                    waitNanos = due - now;
                }
            }
        }
        if (sendNow) {
            sendMove(x, y);
        } else if (waitNanos > 0) {
            try { timer.schedule(this::flushMove, waitNanos, TimeUnit.NANOSECONDS); } catch (Exception ignore) { }
        }
    }

    /** Sends the newest pending position once the 16ms frame budget has elapsed. */
    private void flushMove() {
        double x, y;
        synchronized (moveLock) {
            moveFlushScheduled = false;
            if (!movePending) return;
            x = pendingMoveX;
            y = pendingMoveY;
            movePending = false;
            lastMoveSentNanos = System.nanoTime();
        }
        sendMove(x, y);
    }

    /** Makes sure a click/wheel is applied at the latest pointer position before the button event. */
    private void flushMoveNow() {
        double x, y;
        boolean sendNow = false;
        synchronized (moveLock) {
            if (movePending) {
                x = pendingMoveX;
                y = pendingMoveY;
                movePending = false;
                lastMoveSentNanos = System.nanoTime();
                sendNow = true;
            } else {
                x = y = 0;
            }
        }
        if (sendNow) sendMove(x, y);
    }

    /**
     * Pointer message builder (1.5.21). Region mode: {"t":"move","x":nx,"y":ny,"relTo":"region"} where nx,ny are
     * 0..1 inside the host's encoded region; host maps hostX = region.x + nx*region.w, hostY = region.y + ny*region.h.
     * Full-screen: {"t":"move","x":nx,"y":ny} (existing full-screen 0..1 semantics, unchanged).
     */
    static JsonObject moveMessage(double x, double y, boolean regionRel) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "move");
        o.addProperty("x", clamp01(x));
        o.addProperty("y", clamp01(y));
        if (regionRel) o.addProperty("relTo", "region");
        return o;
    }

    /** {"t":"region","x":..,"y":..,"w":..,"h":..} in host screen pixels; w=0/h=0 (or 0,0,0,0) = full screen. */
    static JsonObject regionMessage(int x, int y, int w, int h) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "region");
        o.addProperty("x", x);
        o.addProperty("y", y);
        o.addProperty("w", w);
        o.addProperty("h", h);
        return o;
    }

    void setRegionMode(boolean on) { regionMode = on; }
    boolean isRegionMode() { return regionMode; }

    /** Requests partial-region encoding (zero host); x/y/w/h in host screen pixels; 0,0,0,0 = full screen. */
    void sendRegion(int x, int y, int w, int h) { send(regionMessage(x, y, w, h)); }
    void sendRegionFull() { sendRegion(0, 0, 0, 0); }

    private void sendMove(double x, double y) {
        DataChannel ch = channel;
        if (ch == null || !connected) return;
        JsonObject o = moveMessage(x, y, regionMode);
        try { ch.send(o.toString()); } catch (Exception e) { log("发送失败: " + e.getMessage()); }
    }

    public void button(int b, boolean down) {
        flushMoveNow();
        JsonObject o = new JsonObject(); o.addProperty("t", down ? "down" : "up"); o.addProperty("b", b); send(o);
    }
    public void wheel(int d) {
        flushMoveNow();
        JsonObject o = new JsonObject(); o.addProperty("t", "wheel"); o.addProperty("d", d); send(o);
    }
    public void key(int vk, int mods, boolean down) {
        JsonObject o = new JsonObject(); o.addProperty("t", "key"); o.addProperty("vk", vk);
        o.addProperty("mods", mods); o.addProperty("down", down); send(o);
    }
    public void text(String s) {
        if (s == null || s.isEmpty()) return;
        JsonObject o = new JsonObject(); o.addProperty("t", "text"); o.addProperty("s", s); send(o);
    }
    public void sendQuality(int fps, int width, int height) {
        JsonObject o = new JsonObject(); o.addProperty("t", "quality");
        o.addProperty("fps", fps); o.addProperty("width", width); o.addProperty("height", height);
        send(o);
    }

    /** Ask the host to switch its monitor off/on: {t:"screen", off}. */
    public void sendScreenOff(boolean off) {
        JsonObject o = new JsonObject(); o.addProperty("t", "screen"); o.addProperty("off", off);
        send(o);
    }
    private static double clamp01(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    private void cleanup() {
        Peer p = peer; DataChannel ch = channel;
        peer = null; channel = null; connected = false; connecting = false; targetId = null;
        fileOnly = false; channelReadyNotified = false; regionMode = false;
        synchronized (this) { pendingSignals.clear(); }
        synchronized (moveLock) { movePending = false; moveFlushScheduled = false; lastMoveSentNanos = 0; }
        rttEmaMs = -1;
        try { if (ch != null) ch.close(); } catch (Exception e) {}
        try { if (p != null) p.close(); } catch (Exception e) {}
    }

    private void fail(String reason) {
        cleanup();
        try { listener.onDisconnected(reason); } catch (Exception e) {}
    }

    public void disconnect(String reason, boolean sendBye) {
        String t = targetId; Peer p = peer;
        if (sendBye && t != null && p != null) {
            JsonObject o = new JsonObject(); o.addProperty("kind", "bye");
            signal.relay(t, o);
        }
        cleanup();
        try { listener.onDisconnected(reason == null ? "已断开" : reason); } catch (Exception e) {}
    }
}