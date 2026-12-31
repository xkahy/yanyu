package com.xk.remote;

import java.nio.ByteBuffer;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.codec.EncodedImage;
import dev.onvoid.webrtc.media.video.codec.VideoEncoder;
import dev.onvoid.webrtc.media.video.codec.VideoCodecStatus;

/** Diagnostic proxy around the native H264 encoder: logs input timestamps and callback EncodedImage fields. */
final class DiagnosticEncoder implements VideoEncoder {
    private final VideoEncoder d;
    private volatile Callback cb;
    private volatile boolean inEncode;
    private int n;
    DiagnosticEncoder(VideoEncoder d) { this.d = d; }
    private static void L(String s) { Main.appendLog("[encoder-diag] " + s); }
    private static String hex(byte[] b, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(n, b.length); i++) sb.append(String.format("%02x", b[i]));
        return sb.toString();
    }
    @Override public VideoCodecStatus initEncode(Settings s, Callback callback) {
        this.cb = callback; L("initEncode " + s);
        return d.initEncode(s, new Callback() {
            @Override public void onEncodedFrame(EncodedImage img) {
                if (n++ < 12) {
                    ByteBufferDump dmp = dump(img);
                    L("onEncodedFrame thread=" + Thread.currentThread().getName() + " inEncode=" + inEncode
                        + " bytes=" + dmp.len + " hex16=" + dmp.hex + " " + img.getEncodedWidth() + "x" + img.getEncodedHeight()
                        + " ts=" + img.getCaptureTimeNs() + " type=" + img.getFrameType() + " qp=" + img.getQp());
                }
                callback.onEncodedFrame(img);
            }
        });
    }
    private static final class ByteBufferDump { int len; String hex; }
    private static ByteBufferDump dump(EncodedImage img) {
        ByteBufferDump r = new ByteBufferDump();
        try {
            ByteBuffer b = img.getBuffer().duplicate();
            r.len = b.remaining();
            byte[] a = new byte[Math.min(16, b.remaining())]; b.get(a); r.hex = hex(a, a.length);
        } catch (Throwable t) { r.hex = "err"; }
        return r;
    }
    @Override public VideoCodecStatus encode(VideoFrame f, EncodeInfo info) {
        if (n < 6) L("encode#" + (n + 1) + " ts=" + f.timestampNs + " " + f.buffer.getWidth() + "x" + f.buffer.getHeight() + " keyReq=" + (info != null && info.isKeyFrameRequested()));
        inEncode = true;
        try { return d.encode(f, info); } finally { inEncode = false; }
    }
    @Override public VideoCodecStatus setRates(RateControlParameters p) { return d.setRates(p); }
    @Override public VideoCodecStatus release() { return d.release(); }
    @Override public ScalingSettings getScalingSettings() { return d.getScalingSettings(); }
    @Override public ResolutionBitrateLimits[] getResolutionBitrateLimits() { return d.getResolutionBitrateLimits(); }
    @Override public EncoderInfo getEncoderInfo() { return d.getEncoderInfo(); }
    @Override public String getImplementationName() { return "diag(" + d.getImplementationName() + ")"; }
    @Override public boolean isHardwareEncoder() { return d.isHardwareEncoder(); }
}
