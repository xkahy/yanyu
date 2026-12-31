package com.xk.remote;

import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * Wire format + limits shared by the host and the controller side of the file-transfer feature
 * (all traffic runs over the existing "xk" WebRTC DataChannel):
 *
 * <pre>
 *   text frame   : JSON UTF-8 string, {"t":"fs_...", "id":N, ...}
 *   binary frame : [4-byte ASCII tag "FSDL"/"FSUL"][4-byte big-endian signed int id][payload <= 16KB]
 * </pre>
 */
final class FileShareCodec {
    private FileShareCodec() {}

    /** Host -> controller: chunk of a file download. */
    static final int TAG_DL = tag('F', 'S', 'D', 'L');
    /** Controller -> host: chunk of a file upload. */
    static final int TAG_UL = tag('F', 'S', 'U', 'L');

    static final int HEADER_SIZE = 8;
    /** Maximum payload bytes in one binary frame (protocol limit). */
    static final int MAX_CHUNK = 16 * 1024;
    /** Suggested/kept cap for DataChannel.bufferedAmount() while sending (bytes not yet handed to the network). */
    static final long MAX_BUFFERED = 256 * 1024;
    /** Largest single file allowed through the feature (4 GiB). */
    static final long MAX_FILE = 4L * 1024 * 1024 * 1024;
    /**
     * fs_info.root value in whole-machine mode (config fileShareRoot empty, the default): the controller may browse
     * every local fixed/removable drive. Restricted mode keeps using the shared folder's name as root.
     */
    static final String WHOLE_MACHINE_ROOT = "整台电脑（所有磁盘）";

    static boolean isWholeMachineRootName(String root) {
        return WHOLE_MACHINE_ROOT.equals(root);
    }

    static int tag(char a, char b, char c, char d) {
        return ((a & 0xFF) << 24) | ((b & 0xFF) << 16) | ((c & 0xFF) << 8) | (d & 0xFF);
    }

    static int tagOf(byte[] frame) {
        if (frame == null || frame.length < HEADER_SIZE) return 0;
        return ((frame[0] & 0xFF) << 24) | ((frame[1] & 0xFF) << 16) | ((frame[2] & 0xFF) << 8) | (frame[3] & 0xFF);
    }

    /** Big-endian signed int id at offset 4. */
    static int idOf(byte[] frame) {
        if (frame == null || frame.length < HEADER_SIZE) return 0;
        return ((frame[4] & 0xFF) << 24) | ((frame[5] & 0xFF) << 16) | ((frame[6] & 0xFF) << 8) | (frame[7] & 0xFF);
    }

    static int payloadLength(byte[] frame) {
        return frame == null || frame.length < HEADER_SIZE ? 0 : frame.length - HEADER_SIZE;
    }

    static String tagName(int tag) {
        if (tag == TAG_DL) return "FSDL";
        if (tag == TAG_UL) return "FSUL";
        return String.format("0x%08X", tag);
    }

    /** Builds one binary frame. {@code len} must be 0..MAX_CHUNK. */
    static byte[] frame(int tag, int id, byte[] data, int off, int len) {
        if (len < 0 || len > MAX_CHUNK) throw new IllegalArgumentException("chunk too large: " + len);
        byte[] out = new byte[HEADER_SIZE + len];
        out[0] = (byte) (tag >>> 24); out[1] = (byte) (tag >>> 16); out[2] = (byte) (tag >>> 8); out[3] = (byte) tag;
        out[4] = (byte) (id >>> 24); out[5] = (byte) (id >>> 16); out[6] = (byte) (id >>> 8); out[7] = (byte) id;
        if (len > 0) System.arraycopy(data, off, out, HEADER_SIZE, len);
        return out;
    }

    /**
     * Adds the " (n)" suffix before the extension: {@code n <= 0} returns the name unchanged,
     * {@code "a.txt", 1 -> "a (1).txt"}, {@code "readme", 2 -> "readme (2)"}.
     */
    static String numbered(String name, int n) {
        if (name == null) name = "";
        if (n <= 0) return name;
        int dot = name.lastIndexOf('.');
        if (dot > 0) return name.substring(0, dot) + " (" + n + ")" + name.substring(dot);
        return name + " (" + n + ")";
    }

    /** First name in {@code dir} that does not exist yet, starting with the given base name. */
    static String uniqueName(File dir, String name) {
        String safe = name == null || name.isEmpty() ? "file" : name;
        if (!new File(dir, safe).exists()) return safe;
        for (int i = 1; i < 10000; i++) {
            String cand = numbered(safe, i);
            if (!new File(dir, cand).exists()) return cand;
        }
        return numbered(safe, (int) (System.currentTimeMillis() & 0x7FFFFFFF));
    }

    /**
     * Reduces a peer-supplied display name to a safe single path component (never contains a separator,
     * drive/ADS colon or control character). Reserved Windows device names and "."/".." fall back to
     * {@code fallback}.
     */
    static String safeName(String name, String fallback) {
        if (name == null) return fallback;
        String s = name.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) continue;
            if ("<>:\"|?*/\\".indexOf(c) >= 0) sb.append('_');
            else sb.append(c);
        }
        s = sb.toString().trim();
        while (s.endsWith(".") || s.endsWith(" ")) s = s.substring(0, s.length() - 1).trim();
        if (s.isEmpty() || ".".equals(s) || "..".equals(s)) return fallback;
        if (isReservedDeviceName(s)) return fallback;
        return s;
    }

    /** True for Windows device names (CON, PRN, AUX, NUL, COM1..9, LPT1..9), with or without an extension. */
    static boolean isReservedDeviceName(String name) {
        if (name == null) return false;
        String base = name;
        int dot = base.indexOf('.');
        if (dot >= 0) base = base.substring(0, dot);
        base = base.trim().toUpperCase(java.util.Locale.ROOT);
        if ("CON".equals(base) || "PRN".equals(base) || "AUX".equals(base) || "NUL".equals(base)) return true;
        if (base.length() == 4 && (base.startsWith("COM") || base.startsWith("LPT"))) {
            char c = base.charAt(3);
            return c >= '1' && c <= '9';
        }
        return false;
    }

    static String utf8(byte[] b) { return new String(b, StandardCharsets.UTF_8); }
}
