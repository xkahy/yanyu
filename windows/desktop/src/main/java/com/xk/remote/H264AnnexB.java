package com.xk.remote;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * Splits an Annex-B H.264 byte stream into access units (one access unit == one encoded picture for the
 * single-slice-per-picture streams ffmpeg/libx264 produces here). NAL start codes (00 00 01 / 00 00 00 01)
 * are re-emitted in canonical 4-byte form; the returned access unit is safe to hand to
 * RTCEncodedVideoFrameInjector.injectFrame.
 *
 * Boundary rules:
 *   - AUD (type 9) always starts a new access unit.
 *   - A VCL NAL (type 1 or 5) starts a new access unit if the current one already has a VCL NAL.
 *   - Any non-VCL NAL (SPS 7 / PPS 8 / SEI 6 / ...) after a VCL NAL starts the next access unit (its headers).
 * keyFrame is true when the access unit contains an IDR slice (5) or an SPS (7).
 */
final class H264AnnexB {
    interface Sink {
        void onAccessUnit(byte[] accessUnit, boolean keyFrame);
    }

    private byte[] buf = new byte[64 * 1024];
    private int len = 0;

    private final ByteArrayOutputStream au = new ByteArrayOutputStream(32 * 1024);
    private boolean auHasVcl = false;
    private boolean auKey = false;
    private long nalUnits = 0;
    private long accessUnits = 0;

    void feed(byte[] data, int off, int count, Sink sink) {
        if (data == null || count <= 0) return;
        if (len + count > buf.length) buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + count));
        System.arraycopy(data, off, buf, len, count);
        len += count;
        parse(sink, false);
    }

    /** Ends the stream: processes the final NAL and emits the pending access unit (if any). */
    void flush(Sink sink) {
        parse(sink, true);
        flushAu(sink);
    }

    long nalUnits() { return nalUnits; }
    long accessUnits() { return accessUnits; }

    private void parse(Sink sink, boolean eof) {
        int pos = 0;
        while (true) {
            int start = findStartCode(buf, len, pos);
            if (start < 0) {
                // Keep the last 3 bytes: they may be the beginning of a start code split across chunks.
                pos = Math.max(pos, len - 3);
                break;
            }
            int payloadStart = start + (buf[start + 2] == 1 ? 3 : 4);
            int next = findStartCode(buf, len, payloadStart);
            if (next < 0) {
                if (!eof) {
                    pos = start;
                    break;
                }
                processNal(start, payloadStart, len, sink);
                pos = len;
                break;
            }
            processNal(start, payloadStart, next, sink);
            pos = next;
        }
        compact(pos);
    }

    private void processNal(int nalStart, int payloadStart, int nalEnd, Sink sink) {
        if (payloadStart >= nalEnd) return;
        nalUnits++;
        int type = buf[payloadStart] & 0x1F;
        boolean vcl = (type == 1 || type == 5);
        if (type == 9) {
            // Access unit delimiter: the next picture begins here; the AUD itself is not needed for injection.
            if (au.size() > 0) flushAu(sink);
            return;
        } else if (vcl) {
            // Sliced-threads / multi-slice pictures produce several VCL NALs per frame. Only a VCL NAL with
            // first_mb_in_slice == 0 (ue(v) starts with bit 1) starts a new picture/access unit; other slices of the
            // same picture stay in the current AU.
            boolean firstMbZero = payloadStart + 1 < nalEnd && (buf[payloadStart + 1] & 0x80) != 0;
            if (auHasVcl && firstMbZero) flushAu(sink);
        } else {
            // Parameter sets / SEI / filler: after a picture they belong to the next one.
            if (auHasVcl) flushAu(sink);
        }
        // Canonical 4-byte start code.
        au.write(0); au.write(0); au.write(0); au.write(1);
        au.write(buf, payloadStart, nalEnd - payloadStart);
        if (vcl) {
            auHasVcl = true;
            if (type == 5) auKey = true;
        }
        if (type == 7) auKey = true;
    }

    private void flushAu(Sink sink) {
        if (au.size() == 0) return;
        byte[] bytes = au.toByteArray();
        boolean key = auKey;
        au.reset();
        auHasVcl = false;
        auKey = false;
        accessUnits++;
        sink.onAccessUnit(bytes, key);
    }

    /** Index of the first byte of the next start code at or after {@code from}, or -1. */
    static int findStartCode(byte[] b, int len, int from) {
        for (int i = Math.max(0, from); i + 2 < len; i++) {
            if (b[i] == 0 && b[i + 1] == 0) {
                if (b[i + 2] == 1) return i;
                if (b[i + 2] == 0 && i + 3 < len && b[i + 3] == 1) return i;
            }
        }
        return -1;
    }

    private void compact(int consumed) {
        if (consumed <= 0) return;
        if (consumed >= len) { len = 0; return; }
        System.arraycopy(buf, consumed, buf, 0, len - consumed);
        len -= consumed;
    }
}
