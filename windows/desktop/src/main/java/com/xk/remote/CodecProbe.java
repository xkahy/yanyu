package com.xk.remote;

import dev.onvoid.webrtc.media.video.codec.HardwareVideoEncoderFactory;
import dev.onvoid.webrtc.media.video.codec.VideoCodecInfo;
import dev.onvoid.webrtc.media.video.codec.VideoEncoder;

import java.util.List;

public class CodecProbe {
    public static void main(String[] a) {
        HardwareVideoEncoderFactory hw = new HardwareVideoEncoderFactory();
        System.out.println("hardware=" + fmt(hw.getHardwareCodecs()));
        System.out.println("supported=" + fmt(hw.getSupportedCodecs()));
        for (VideoCodecInfo i : hw.getSupportedCodecs()) {
            if (!"H264".equalsIgnoreCase(i.getName())) continue;
            try {
                VideoEncoder e = hw.createEncoder(i);
                System.out.println("H264 " + i + " -> " + e);
            } catch (Throwable t) {
                System.out.println("H264 " + i + " create err " + t);
            }
        }
    }

    static String fmt(List<VideoCodecInfo> l) {
        StringBuilder s = new StringBuilder();
        for (VideoCodecInfo i : l) {
            if (s.length() > 0) s.append(" | ");
            s.append(i);
        }
        return s.toString();
    }
}