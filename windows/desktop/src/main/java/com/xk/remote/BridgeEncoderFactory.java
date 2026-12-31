package com.xk.remote;

import dev.onvoid.webrtc.media.video.codec.VideoCodecInfo;
import dev.onvoid.webrtc.media.video.codec.VideoEncoder;
import dev.onvoid.webrtc.media.video.codec.VideoEncoderFactory;

import java.util.List;

/**
 * VideoEncoderFactory for the new bridge path. Codecs are exactly the H.264 codecs from the old hardware/software
 * factory (so SDP negotiation, decoders and peers are unchanged); each encoder is a Java VideoEncoder that taps the
 * WGC I420 ring + NVENC bridge and falls back to the old native encoder if the bridge is unavailable.
 */
public class BridgeEncoderFactory implements VideoEncoderFactory {
    private final H264OnlyEncoderFactory fallback = new H264OnlyEncoderFactory();

    @Override public List<VideoCodecInfo> getSupportedCodecs() { return fallback.getSupportedCodecs(); }

    @Override public VideoEncoder createEncoder(VideoCodecInfo info) {
        VideoEncoder fb = fallback.createEncoder(info);
        if (fb == null) return null;
        return new BridgeVideoEncoder(fb, info);
    }
}
