package com.xk.remote;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Frame chunking on the data channel: 8-byte header [frameId:int][index:short][count:short] + JPEG payload. */
public class Frames {
    public static final int CHUNK = 12000;

    public interface Sink { void onFrame(byte[] jpeg); }

    public static boolean send(PeerSession session, int frameId, byte[] jpeg) {
        int count = (jpeg.length + CHUNK - 1) / CHUNK;
        if (count > 60000 || jpeg.length == 0) return false;
        for (int i = 0; i < count; i++) {
            if (!session.isOpen()) return false;
            if (session.bufferedAmount() > 600_000) return false;
            int off = i * CHUNK;
            int len = Math.min(CHUNK, jpeg.length - off);
            byte[] pkt = new byte[8 + len];
            ByteBuffer bb = ByteBuffer.wrap(pkt);
            bb.putInt(frameId); bb.putShort((short) i); bb.putShort((short) count);
            bb.put(jpeg, off, len);
            if (!session.sendBinary(pkt)) return false;
        }
        return true;
    }

    private static class Part {
        final int count;
        final byte[][] parts;
        int got = 0;
        long created = System.currentTimeMillis();
        Part(int count) { this.count = count; this.parts = new byte[count][]; }
        boolean complete() { return got == count; }
    }

    private final Sink sink;
    private final Map<Integer, Part> map = new LinkedHashMap<>();

    public Frames(Sink sink) { this.sink = sink; }

    public void accept(byte[] pkt) {
        if (pkt == null || pkt.length < 8) return;
        try {
            ByteBuffer bb = ByteBuffer.wrap(pkt);
            int frameId = bb.getInt();
            int index = bb.getShort() & 0xffff;
            int count = bb.getShort() & 0xffff;
            if (count <= 0 || count > 60000 || index >= count) return;
            byte[] payload = new byte[pkt.length - 8];
            bb.get(payload);
            // drop stale/incomplete frames
            long now = System.currentTimeMillis();
            Iterator<Map.Entry<Integer, Part>> it = map.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Integer, Part> e = it.next();
                if (now - e.getValue().created > 4000 || map.size() > 5) it.remove(); else break;
            }
            Part p = map.get(frameId);
            if (p == null || p.count != count) {
                p = new Part(count);
                map.put(frameId, p);
            }
            if (p.parts[index] == null) { p.parts[index] = payload; p.got++; }
            if (p.complete()) {
                map.remove(frameId);
                int total = 0;
                for (byte[] b : p.parts) { if (b == null) return; total += b.length; }
                byte[] jpeg = new byte[total];
                int off = 0;
                for (byte[] b : p.parts) { System.arraycopy(b, 0, jpeg, off, b.length); off += b.length; }
                sink.onFrame(jpeg);
            }
        } catch (Exception e) {
            // ignore malformed packets
        }
    }

    public void reset() { map.clear(); }
}