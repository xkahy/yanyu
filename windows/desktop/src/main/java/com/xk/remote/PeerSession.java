package com.xk.remote;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.onvoid.webrtc.CreateSessionDescriptionObserver;
import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.PeerConnectionObserver;
import dev.onvoid.webrtc.RTCAnswerOptions;
import dev.onvoid.webrtc.RTCConfiguration;
import dev.onvoid.webrtc.RTCCandidatePairChangeEvent;
import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelInit;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import dev.onvoid.webrtc.RTCIceCandidate;
import dev.onvoid.webrtc.RTCIceServer;
import dev.onvoid.webrtc.RTCIceTransportPolicy;
import dev.onvoid.webrtc.RTCOfferOptions;
import dev.onvoid.webrtc.RTCPeerConnection;
import dev.onvoid.webrtc.RTCPeerConnectionState;
import dev.onvoid.webrtc.RTCSdpType;
import dev.onvoid.webrtc.RTCSessionDescription;
import dev.onvoid.webrtc.SetSessionDescriptionObserver;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One WebRTC peer connection carrying a single reliable ordered data channel "xk".
 * The host (controlled side) answers; the controller creates the offer/channel.
 * Signaling messages (offer/answer/ice) are emitted through the callback; the engine relays them.
 */
public class PeerSession {
    public interface Callback {
        void onOutgoingSignal(JsonObject data);
        void onOpen();
        void onText(String text);
        void onBinary(byte[] data);
        void onTransport(String text);
        void onState(String text);
        void onClosed(String reason);
    }

    private static PeerConnectionFactory factory;
    public static synchronized PeerConnectionFactory factory() {
        if (factory == null) factory = new PeerConnectionFactory();
        return factory;
    }

    private final boolean host;
    private final String peerId;
    private final List<Config.Ice> iceServers;
    private final Callback cb;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean openedNotified = new AtomicBoolean(false);
    private final Object sendLock = new Object();
    private final Object pendingLock = new Object();

    private volatile RTCPeerConnection pc;
    private volatile RTCDataChannel dc;
    private volatile boolean remoteDescSet = false;
    private final List<RTCIceCandidate> pending = new ArrayList<>();

    public PeerSession(boolean host, String peerId, List<Config.Ice> iceServers, Callback cb) {
        this.host = host; this.peerId = peerId; this.iceServers = iceServers; this.cb = cb;
    }

    public boolean isHost() { return host; }
    public String peerId() { return peerId; }
    public boolean isClosed() { return closed.get(); }

    private RTCConfiguration buildConfig() {
        RTCConfiguration cfg = new RTCConfiguration();
        if (Boolean.getBoolean("xk.forceRelay")) cfg.iceTransportPolicy = RTCIceTransportPolicy.RELAY;
        if (iceServers != null) {
            for (Config.Ice i : iceServers) {
                RTCIceServer s = new RTCIceServer();
                if (i.urls != null) s.urls.addAll(i.urls);
                if (i.username != null && !i.username.isEmpty()) { s.username = i.username; s.password = i.password; }
                cfg.iceServers.add(s);
            }
        }
        return cfg;
    }

    private void createPc() {
        if (closed.get()) return;
        if (pc != null) return;
        PeerConnectionObserver observer = new PeerConnectionObserver() {
            @Override public void onIceCandidate(RTCIceCandidate c) {
                if (closed.get()) return;
                try {
                    JsonObject cand = new JsonObject();
                    cand.addProperty("sdpMid", c.sdpMid == null ? "" : c.sdpMid);
                    cand.addProperty("sdpMLineIndex", c.sdpMLineIndex);
                    cand.addProperty("sdp", c.sdp == null ? "" : c.sdp);
                    JsonObject o = new JsonObject();
                    o.addProperty("kind", "ice");
                    o.add("candidate", cand);
                    cb.onOutgoingSignal(o);
                } catch (Exception e) {}
            }
            @Override public void onDataChannel(RTCDataChannel ch) {
                attachChannel(ch);
            }
            @Override public void onConnectionChange(RTCPeerConnectionState state) {
                cb.onState("连接: " + state);
                if (state == RTCPeerConnectionState.FAILED && !closed.get()) cb.onClosed("连接失败");
                if (state == RTCPeerConnectionState.CLOSED && !closed.get()) cb.onClosed("连接已关闭");
            }
            @Override public void onSelectedCandidatePairChanged(RTCCandidatePairChangeEvent event) {
                try {
                    RTCIceCandidate local = event.getLocal();
                    String sdp = local == null || local.sdp == null ? "" : local.sdp;
                    Matcher m = Pattern.compile(" typ (host|srflx|prflx|relay)").matcher(sdp);
                    String type = m.find() ? m.group(1) : "unknown";
                    String text = "relay".equals(type) ? "中继 (TURN)" : "直连 (P2P)";
                    cb.onTransport(text);
                } catch (Throwable t) {}
            }
        };
        pc = factory().createPeerConnection(buildConfig(), observer);
    }

    private void attachChannel(RTCDataChannel ch) {
        if (closed.get()) return;
        this.dc = ch;
        ch.registerObserver(new RTCDataChannelObserver() {
            @Override public void onBufferedAmountChange(long sentDataSize) {}
            @Override public void onStateChange() {
                RTCDataChannelState st = ch.getState();
                cb.onState("数据通道: " + st);
                if (st == RTCDataChannelState.OPEN) notifyOpen();
                else if (st == RTCDataChannelState.CLOSED && !closed.get()) cb.onClosed("数据通道已关闭");
            }
            @Override public void onMessage(RTCDataChannelBuffer buffer) {
                if (buffer == null || buffer.data == null) return;
                try {
                    ByteBuffer bb = buffer.data;
                    byte[] arr = new byte[bb.remaining()];
                    bb.get(arr);
                    if (buffer.binary) cb.onBinary(arr);
                    else cb.onText(new String(arr, StandardCharsets.UTF_8));
                } catch (Exception e) {}
            }
        });
        if (ch.getState() == RTCDataChannelState.OPEN) notifyOpen();
    }

    private void notifyOpen() {
        if (closed.get()) return;
        if (openedNotified.compareAndSet(false, true)) cb.onOpen();
    }

    /** Controller side: create the data channel, offer, then emit the offer via onOutgoingSignal. */
    public void startOffer() {
        createPc();
        RTCDataChannelInit init = new RTCDataChannelInit();
        init.ordered = true;
        RTCDataChannel ch = pc.createDataChannel("xk", init);
        attachChannel(ch);
        pc.createOffer(new RTCOfferOptions(), new CreateSessionDescriptionObserver() {
            @Override public void onSuccess(RTCSessionDescription d) { setLocalAndSend(d, "offer"); }
            @Override public void onFailure(String error) { cb.onClosed("创建 offer 失败: " + error); }
        });
    }

    private void setLocalAndSend(RTCSessionDescription desc, String kind) {
        pc.setLocalDescription(desc, new SetSessionDescriptionObserver() {
            @Override public void onSuccess() {
                try {
                    JsonObject o = new JsonObject();
                    o.addProperty("kind", kind);
                    o.addProperty("sdp", desc.sdp);
                    cb.onOutgoingSignal(o);
                } catch (Exception e) {}
            }
            @Override public void onFailure(String error) { cb.onClosed("设置本地描述失败: " + error); }
        });
    }

    /** Incoming relayed signal (offer/answer/ice). */
    public void handleSignal(JsonObject data) {
        if (closed.get() || data == null || !data.has("kind")) return;
        String kind = data.get("kind").getAsString();
        try {
            if ("offer".equals(kind)) {
                String sdp = data.get("sdp").getAsString();
                createPc();
                pc.setRemoteDescription(new RTCSessionDescription(RTCSdpType.OFFER, sdp), new SetSessionDescriptionObserver() {
                    @Override public void onSuccess() {
                        remoteDescSet = true;
                        drainPending();
                        pc.createAnswer(new RTCAnswerOptions(), new CreateSessionDescriptionObserver() {
                            @Override public void onSuccess(RTCSessionDescription d) { setLocalAndSend(d, "answer"); }
                            @Override public void onFailure(String error) { cb.onClosed("创建 answer 失败: " + error); }
                        });
                    }
                    @Override public void onFailure(String error) { cb.onClosed("设置远端描述失败: " + error); }
                });
            } else if ("answer".equals(kind)) {
                if (pc == null) return;
                String sdp = data.get("sdp").getAsString();
                pc.setRemoteDescription(new RTCSessionDescription(RTCSdpType.ANSWER, sdp), new SetSessionDescriptionObserver() {
                    @Override public void onSuccess() { remoteDescSet = true; drainPending(); }
                    @Override public void onFailure(String error) { cb.onClosed("设置 answer 失败: " + error); }
                });
            } else if ("ice".equals(kind)) {
                JsonObject c = data.getAsJsonObject("candidate");
                String mid = c.has("sdpMid") ? c.get("sdpMid").getAsString() : "";
                int idx = c.has("sdpMLineIndex") ? c.get("sdpMLineIndex").getAsInt() : 0;
                String sdp = c.has("sdp") ? c.get("sdp").getAsString() : "";
                if (sdp.isEmpty()) return;
                RTCIceCandidate cand = new RTCIceCandidate(mid, idx, sdp);
                if (pc != null && remoteDescSet) {
                    try { pc.addIceCandidate(cand); } catch (Exception e) {}
                } else {
                    synchronized (pendingLock) { pending.add(cand); }
                }
            }
        } catch (Exception e) {
            cb.onState("信令处理异常: " + e.getMessage());
        }
    }

    private void drainPending() {
        List<RTCIceCandidate> list;
        synchronized (pendingLock) { list = new ArrayList<>(pending); pending.clear(); }
        for (RTCIceCandidate c : list) {
            try { pc.addIceCandidate(c); } catch (Exception e) {}
        }
    }

    public boolean isOpen() {
        RTCDataChannel ch = dc;
        return !closed.get() && ch != null && ch.getState() == RTCDataChannelState.OPEN;
    }

    public long bufferedAmount() {
        RTCDataChannel ch = dc; return ch == null ? 0 : ch.getBufferedAmount();
    }

    public boolean sendText(String text) {
        RTCDataChannel ch = dc;
        if (closed.get() || ch == null || ch.getState() != RTCDataChannelState.OPEN) return false;
        synchronized (sendLock) {
            try {
                ch.sendAsync(new RTCDataChannelBuffer(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)), false));
                return true;
            } catch (Exception e) { return false; }
        }
    }

    public boolean sendBinary(byte[] data) {
        RTCDataChannel ch = dc;
        if (closed.get() || ch == null || ch.getState() != RTCDataChannelState.OPEN) return false;
        synchronized (sendLock) {
            try {
                ch.sendAsync(new RTCDataChannelBuffer(ByteBuffer.wrap(data), true));
                return true;
            } catch (Exception e) { return false; }
        }
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { RTCDataChannel ch = dc; if (ch != null) ch.close(); } catch (Exception e) {}
        try { RTCPeerConnection p = pc; if (p != null) p.close(); } catch (Exception e) {}
        synchronized (pendingLock) { pending.clear(); }
    }
}