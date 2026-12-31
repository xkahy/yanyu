package com.xk.remote;

import dev.onvoid.webrtc.client.AudioMode;
import dev.onvoid.webrtc.client.WebRtc;

/** Shared WebRTC runtime (client API) for all peers in this process. */
public final class RtcRuntime {
    private static WebRtc instance;

    private RtcRuntime() {}

    public static synchronized WebRtc get() {
        if (instance == null) {
            String mode = System.getProperty("xk.encoder.mode", "auto");
            dev.onvoid.webrtc.media.video.codec.VideoEncoderFactory ef;
            // 1.4.4: the experimental Java VideoEncoder bridge (ffmpeg/NVENC tap of the WGC ring) did not deliver a
            // decodable stream in selftest, so "auto" keeps the proven native H264OnlyEncoderFactory until that path
            // is validated. "bridge" explicitly selects the experimental path; "native" is always the old path.
            if ("bridge".equalsIgnoreCase(mode)) ef = new BridgeEncoderFactory();
            else ef = new H264OnlyEncoderFactory();
            instance = WebRtc.builder().audio(AudioMode.HEADLESS).hardwareVideoCodecs(true)
                .configureFactory(f -> f.setVideoEncoderFactory(ef))
                .build();
        }
        return instance;
    }

    public static synchronized void shutdown() {
        if (instance != null) {
            try { instance.close(); } catch (Exception e) {}
            instance = null;
        }
    }

    public static String candidateText(String candidateType) { return candidateText(candidateType, false); }

    public static String candidateText(String candidateType, boolean lanHint) {
        if (candidateType == null) return "";
        if ("relay".equalsIgnoreCase(candidateType)) return "中继 (TURN)";
        // LAN is a property of the selected pair, not of the local candidate type: on the same LAN the chosen
        // local candidate can be host, prflx or srflx. Anything non-relay with lanHint is shown as LAN.
        if (lanHint && !"relay".equalsIgnoreCase(candidateType)) return "局域网 (LAN)";
        return "直连 (P2P)";
    }
}