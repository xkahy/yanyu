package com.xk.remote;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WebSocket client for the XKRemote signaling relay (wss://.../signal/ws).
 *
 * Connection hardening:
 *  - after connecting, a WebSocket Ping control frame is sent every 15s (configurable);
 *  - a Pong (or any inbound frame) proves liveness; with no Pong for 12s (configurable) the socket is
 *    treated as a half-open dead connection, aborted and reconnected instead of waiting for TCP reset;
 *  - reconnect uses an exponential backoff 1s -> 2s -> 5s (capped at 5s), reset after a successful open.
 * Ping/Pong are standard RFC6455 control frames handled by java.net.http.WebSocket itself (JDK auto-replies
 * to server Pings with Pongs), so they do not interfere with the relay's JSON protocol.
 */
public class SignalClient {
    public interface Listener {
        void onRelay(String from, JsonObject data);
        void onSignalStatus(boolean online, String text);
        default void onSignalError(String text) {}
    }

    private final Config cfg;
    private final URI uri;
    private final HttpClient http;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "signal-reconnect"); t.setDaemon(true); return t;
    });
    private final Deque<String> queue = new ArrayDeque<>();
    private final Object lock = new Object();
    private volatile WebSocket ws;
    private volatile boolean open = false;
    private volatile boolean stopped = false;
    private volatile boolean pumping = false;
    private volatile long awaitingPongSince = 0; // 0 = no outstanding Ping; otherwise its send time
    private volatile long nextReconnectDelayMs;
    private final AtomicBoolean reconnectQueued = new AtomicBoolean(false);
    private final AtomicBoolean heartbeatStarted = new AtomicBoolean(false);
    private final long pingIntervalMs;
    private final long pongTimeoutMs;
    private final long backoffFirstMs, backoffSecondMs, backoffMaxMs;

    public SignalClient(Config cfg) {
        this.cfg = cfg;
        this.uri = URI.create(cfg.signalUrl);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
        this.pingIntervalMs = Math.max(200L, Long.getLong("xk.signal.ping.ms", 15000L));
        this.pongTimeoutMs = Math.max(150L, Long.getLong("xk.signal.pong.timeout.ms", 12000L));
        this.backoffFirstMs = Math.max(50L, Long.getLong("xk.signal.reconnect.first.ms", 1000L));
        this.backoffSecondMs = Math.max(backoffFirstMs, Long.getLong("xk.signal.reconnect.second.ms", 2000L));
        this.backoffMaxMs = Math.max(backoffSecondMs, Long.getLong("xk.signal.reconnect.max.ms", 5000L));
        this.nextReconnectDelayMs = backoffFirstMs;
    }

    public void addListener(Listener l) { listeners.add(l); }
    public boolean isOnline() { return open; }
    public Config config() { return cfg; }

    public void start() {
        if (stopped) return;
        if (heartbeatStarted.compareAndSet(false, true)) {
            try {
                sched.scheduleWithFixedDelay(this::heartbeatTick, pingIntervalMs, pingIntervalMs, TimeUnit.MILLISECONDS);
            } catch (Exception ignore) { }
        }
        connectLoop();
    }

    public void stop() {
        stopped = true; open = false; awaitingPongSince = 0;
        WebSocket w = ws; ws = null;
        if (w != null) { try { w.sendClose(WebSocket.NORMAL_CLOSURE, "bye"); } catch (Exception e) {} try { w.abort(); } catch (Exception e) {} }
        sched.shutdownNow();
    }

    private void connectLoop() {
        if (stopped) return;
        reconnectQueued.set(false);
        status(false, "连接信令服务器…");
        try {
            http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                .buildAsync(uri, new WebSocket.Listener() {
                    final StringBuilder buf = new StringBuilder();
                    @Override public void onOpen(WebSocket webSocket) {
                        WebSocket old = ws;
                        if (old != null && old != webSocket) { try { old.abort(); } catch (Exception ignore) { } }
                        ws = webSocket;
                        open = true;
                        awaitingPongSince = 0;
                        pumping = false;
                        nextReconnectDelayMs = backoffFirstMs;
                        status(true, "信令已连接");
                        sendHello();
                        webSocket.request(1);
                    }
                    @Override public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        if (webSocket == ws) awaitingPongSince = 0; // any inbound frame proves the link is alive
                        buf.append(data);
                        if (last) { String s = buf.toString(); buf.setLength(0); handleText(s); }
                        webSocket.request(1);
                        return null;
                    }
                    @Override public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
                        if (webSocket == ws) awaitingPongSince = 0;
                        webSocket.request(1);
                        return null;
                    }
                    @Override public CompletionStage<?> onClose(WebSocket webSocket, int code, String reason) {
                        if (webSocket == ws) handleDisconnected("信令连接关闭(" + code + ")");
                        return null;
                    }
                    @Override public void onError(WebSocket webSocket, Throwable error) {
                        if (webSocket == ws) handleDisconnected("信令连接错误: " + (error == null ? "unknown" : error.getMessage()));
                    }
                }).whenComplete((w, err) -> {
                    if (err != null) {
                        status(false, "信令连接失败: " + (err.getCause() != null ? err.getCause().getMessage() : err.getMessage()));
                        scheduleReconnect();
                    }
                });
        } catch (Exception e) {
            status(false, "信令异常: " + e.getMessage());
            scheduleReconnect();
        }
    }

    /** Exponential backoff: 1s, 2s, then 5s for every following attempt (capped at 5s). */
    private void scheduleReconnect() {
        if (stopped) return;
        if (reconnectQueued.compareAndSet(false, true)) {
            final long delay = nextReconnectDelayMs;
            nextReconnectDelayMs = delay <= backoffFirstMs ? backoffSecondMs : backoffMaxMs;
            try {
                sched.schedule(this::connectLoop, delay, TimeUnit.MILLISECONDS);
            } catch (Exception ignore) { reconnectQueued.set(false); }
        }
    }

    private void handleDisconnected(String reason) {
        awaitingPongSince = 0;
        syncDisconnected();
        status(false, reason);
        scheduleReconnect();
    }

    /** Marks the current socket dead, reports offline and schedules the normal exponential reconnect. */
    private void dropConnection(WebSocket socket, String reason) {
        if (socket == null || socket != ws) return;
        handleDisconnected(reason);
        try { socket.abort(); } catch (Exception ignore) { }
    }

    private void syncDisconnected() {
        synchronized (lock) {
            open = false; ws = null; pumping = false; queue.clear();
        }
    }

    private void status(boolean online, String text) {
        for (Listener l : listeners) { try { l.onSignalStatus(online, text); } catch (Exception e) {} }
    }

    // ------------------------------------------------------------------ heartbeat

    /**
     * Runs on the scheduler every pingIntervalMs. Sends a Ping frame through the same single-send
     * coordinator as JSON text frames (java.net.http.WebSocket allows only one send in flight).
     * A watchdog checks for the matching Pong; no Pong within pongTimeoutMs -> abort + reconnect.
     */
    private void heartbeatTick() {
        if (stopped || !open) return;
        final WebSocket w = ws;
        if (w == null) return;
        if (awaitingPongSince != 0) return; // previous Ping still waiting for Pong or its watchdog
        final long sentAt = System.currentTimeMillis();
        synchronized (lock) {
            if (!open || ws != w || stopped) return;
            if (awaitingPongSince != 0) return;
            if (pumping) {
                // A data frame is in flight; never issue a concurrent send. Retry shortly.
                try { sched.schedule(this::heartbeatTick, Math.min(1500L, pingIntervalMs), TimeUnit.MILLISECONDS); } catch (Exception ignore) { }
                return;
            }
            pumping = true;
            awaitingPongSince = sentAt;
            try {
                ByteBuffer payload = ByteBuffer.wrap(("yyh-" + sentAt).getBytes(StandardCharsets.UTF_8));
                w.sendPing(payload).whenComplete((r, err) -> {
                    boolean failed = err != null;
                    synchronized (lock) {
                        if (w != ws) return; // stale socket (already dropped/replaced)
                        pumping = false;
                        if (!failed) pump();
                    }
                    if (failed) dropConnection(w, "心跳发送失败，主动断开并重连: " + rootMessage(err));
                });
            } catch (Exception e) {
                pumping = false;
                awaitingPongSince = 0;
                dropConnection(w, "心跳发送异常，主动断开并重连: " + e.getMessage());
            }
        }
        try {
            sched.schedule(() -> {
                if (stopped || !open) return;
                if (ws == w && awaitingPongSince == sentAt) {
                    dropConnection(w, "心跳超时（" + pongTimeoutMs + "ms 未收到 pong），主动断开并重连");
                }
            }, pongTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception ignore) { }
    }

    private static String rootMessage(Throwable t) {
        Throwable r = t;
        while (r != null && r.getCause() != null && r.getCause() != r) r = r.getCause();
        String m = r == null ? null : r.getMessage();
        return m == null || m.isEmpty() ? String.valueOf(r) : m;
    }

    // ------------------------------------------------------------------ application messages

    private void sendHello() {
        JsonObject o = new JsonObject();
        o.addProperty("type", "hello");
        o.addProperty("id", cfg.id);
        o.addProperty("secret", cfg.secret);
        o.addProperty("name", cfg.name == null ? "" : cfg.name);
        send(o);
    }

    public void relay(String to, JsonObject data) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "relay");
        o.addProperty("to", to);
        o.add("data", data == null ? new JsonObject() : data);
        send(o);
    }

    public void who(String id) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "who"); o.addProperty("id", id);
        send(o);
    }

    private void send(JsonObject o) {
        synchronized (lock) {
            if (!open || ws == null || stopped) return;
            queue.add(o.toString());
            pump();
        }
    }

    private void pump() {
        synchronized (lock) {
            if (pumping || queue.isEmpty()) return;
            WebSocket w = ws;
            if (w == null || !open) { queue.clear(); return; }
            String msg = queue.peek();
            pumping = true;
            try {
                w.sendText(msg, true).whenComplete((r, err) -> {
                    synchronized (lock) {
                        if (w != ws) return; // old socket completion must not disturb a newer connection
                        pumping = false;
                        queue.poll();
                        if (err == null) pump(); else { queue.clear(); }
                    }
                });
            } catch (Exception e) {
                pumping = false; queue.clear();
            }
        }
    }

    private void handleText(String s) {
        try {
            JsonObject m = JsonParser.parseString(s).getAsJsonObject();
            String type = m.has("type") ? m.get("type").getAsString() : "";
            switch (type) {
                case "welcome":
                    status(true, "信令已连接");
                    break;
                case "relay": {
                    String from = m.has("from") ? m.get("from").getAsString() : "";
                    JsonObject data = m.has("data") && m.get("data").isJsonObject() ? m.getAsJsonObject("data") : new JsonObject();
                    for (Listener l : listeners) { try { l.onRelay(from, data); } catch (Exception e) {} }
                    break;
                }
                case "relay_error": {
                    String code = m.has("code") ? m.get("code").getAsString() : "";
                    for (Listener l : listeners) { try { l.onSignalError("relay_error:" + code); } catch (Exception e) {} }
                    break;
                }
                case "error": {
                    String code = m.has("code") ? m.get("code").getAsString() : "unknown";
                    if ("replaced".equals(code)) {
                        WebSocket old = ws;
                        awaitingPongSince = 0;
                        syncDisconnected();
                        scheduleReconnect();
                        if (old != null) { try { old.abort(); } catch (Exception ignore) { } }
                    }
                    for (Listener l : listeners) { try { l.onSignalError(code); } catch (Exception e) {} }
                    if ("id_taken".equals(code)) status(false, "设备 ID 被占用，请更换本机 ID");
                    break;
                }
                default:
                    break;
            }
        } catch (Exception e) {
            // ignore malformed messages
        }
    }
}
