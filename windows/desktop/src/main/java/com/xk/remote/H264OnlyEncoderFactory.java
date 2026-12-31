package com.xk.remote;

import dev.onvoid.webrtc.media.video.codec.HardwareVideoEncoderFactory;
import dev.onvoid.webrtc.media.video.codec.VideoCodecInfo;
import dev.onvoid.webrtc.media.video.codec.VideoEncoder;
import dev.onvoid.webrtc.media.video.codec.VideoEncoderFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Exposes only the H.264 encoders (hardware NVENC/Media Foundation first, software fallback), so SDP negotiation picks H.264. */
public class H264OnlyEncoderFactory implements VideoEncoderFactory {
    private final HardwareVideoEncoderFactory delegate = new HardwareVideoEncoderFactory();

    @Override
    public List<VideoCodecInfo> getSupportedCodecs() {
        List<VideoCodecInfo> out = new ArrayList<>();
        for (VideoCodecInfo info : delegate.getSupportedCodecs()) {
            if ("H264".equalsIgnoreCase(info.getName())) out.add(info);
        }
        return out;
    }

    @Override
    public VideoEncoder createEncoder(VideoCodecInfo info) {
        VideoEncoder e = delegate.createEncoder(info);
        if (e != null && ("1".equals(System.getProperty("xk.encoder.diag")) || "true".equalsIgnoreCase(System.getProperty("xk.encoder.diag")))) {
            return new DiagnosticEncoder(e);
        }
        return e;
    }

    public String describe() {
        StringBuilder sb = new StringBuilder();
        for (VideoCodecInfo info : delegate.getSupportedCodecs()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(info.getName());
        }
        return sb.toString();
    }
}