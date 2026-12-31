package com.xk.remote;

import java.util.ArrayList;
import java.util.List;

/** Small SDP helper: keep only H.264 video payloads in an offer so the PeerConnection negotiates H.264. */
final class SdpUtil {
    private SdpUtil() {}

    static String preferH264(String sdp) {
        if (sdp == null) return null;
        String[] lines = sdp.split("\r\n");
        if (lines.length < 2) lines = sdp.split("\n");
        String eol = sdp.contains("\r\n") ? "\r\n" : "\n";
        int videoLine = -1;
        List<String> h264Pts = new ArrayList<>();
        List<String> rtxForH264 = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith("m=video ")) videoLine = i;
        }
        if (videoLine < 0) return sdp;
        for (String l : lines) {
            if (l.startsWith("a=rtpmap:")) {
                String rest = l.substring("a=rtpmap:".length());
                int sp = rest.indexOf(' ');
                if (sp > 0) {
                    String pt = rest.substring(0, sp);
                    String codec = rest.substring(sp + 1).trim();
                    String name = codec.contains("/") ? codec.substring(0, codec.indexOf('/')) : codec;
                    if ("H264".equalsIgnoreCase(name) && !h264Pts.contains(pt)) h264Pts.add(pt);
                }
            }
        }
        for (String l : lines) {
            if (l.startsWith("a=fmtp:")) {
                String rest = l.substring("a=fmtp:".length());
                int sp = rest.indexOf(' ');
                if (sp > 0) {
                    String pt = rest.substring(0, sp);
                    String fmtp = rest.substring(sp + 1);
                    for (String h : h264Pts) {
                        if (fmtp.matches("(?i).*\\bapt=" + h + "(\\b|;).*") && !rtxForH264.contains(pt)) rtxForH264.add(pt);
                    }
                }
            }
        }
        if (h264Pts.isEmpty()) return sdp;
        String[] m = lines[videoLine].split(" ");
        if (m.length < 4) return sdp;
        StringBuilder mline = new StringBuilder();
        mline.append(m[0]).append(' ').append(m[1]).append(' ').append(m[2]);
        // Put the H.264 payload types first, but keep every original payload: removing payloads
        // makes libwebrtc's SDP parser reject later lines such as a=ssrc ... msid ...
        java.util.LinkedHashSet<String> ordered = new java.util.LinkedHashSet<>();
        for (String pt : h264Pts) ordered.add(pt);
        for (int i = 3; i < m.length; i++) ordered.add(m[i]);
        for (String pt : ordered) mline.append(' ').append(pt);
        lines[videoLine] = mline.toString();
        return String.join(eol, lines);
    }
}