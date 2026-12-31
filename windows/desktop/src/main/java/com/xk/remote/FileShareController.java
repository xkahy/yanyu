package com.xk.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Controller-side state machine for the file-transfer / shared-folder feature. It is UI-agnostic: the panel feeds
 * it text/binary DataChannel messages and it calls {@link Listener} for info, directory listings, progress,
 * completion, cancellation and errors. All outgoing traffic goes through {@link Outbound} (the Engine's channel).
 *
 * <p>Multiple transfer ids may be active at once (monotonic ids); the panel simply uses one at a time.</p>
 */
final class FileShareController {
    /** Sends over the DataChannel; throws when the session is not connected. */
    public interface Outbound {
        void sendText(String text) throws Exception;
        void sendBinary(byte[] frame) throws Exception;
        long bufferedAmount();
    }

    public interface Listener {
        /** Reply to fs_info; {@code error != null} means sharing is off / unreachable. */
        default void onInfo(String root, boolean enabled, String error) { }
        /** Reply to fs_list. {@code parent} is null at the shared root. */
        default void onList(int id, String path, String parent, List<Entry> entries) { }
        default void onProgress(int id, boolean upload, String name, long done, long total) { }
        default void onDownloadDone(int id, String name, long bytes, File savedTo) { }
        /**
         * Preview bytes arrived in memory (no download copy was written): full file, or the first bytes up to the
         * requested preview cap when {@code truncated} (the host stream was cancelled afterwards).
         */
        default void onPreviewReady(int id, String name, byte[] data, long fullSize, boolean truncated) { }
        /** Media preview finished: the file was received into the temp cache (not Downloads) and is ready to open. */
        default void onPreviewCacheReady(int id, String name, File cachedFile, long bytes) { }
        default void onUploadDone(int id, String name, long bytes) { }
        default void onCancelled(int id, String name) { }
        /** fs_err, local validation failure, or session teardown for the given transfer/list id. */
        default void onFailed(int id, String msg) { }
    }

    static final class Entry {
        public final String name;
        public final boolean dir;
        public final long size;
        public final long mtime;
        Entry(String name, boolean dir, long size, long mtime) {
            this.name = name; this.dir = dir; this.size = size; this.mtime = mtime;
        }
    }

    private static final int WAIT_BEGIN = 0, ACTIVE = 1;
    private static final int WAIT_READY = 0, SENDING = 1, WAIT_DONE = 2;
    /**
     * fs_dl uses: regular download to Downloads, in-memory preview, temporary media cache (legacy helper), or live
     * streaming to the loopback HTTP server (MODE_STREAM, used for video/audio playback; nothing is written to disk).
     */
    static final int MODE_DOWNLOAD = 0, MODE_PREVIEW_MEM = 1, MODE_PREVIEW_CACHE = 2, MODE_STREAM = 3;
    /** Streaming buffer between the DataChannel reader and the HTTP response writer (backpressure when full). */
    static final long STREAM_BUFFER_BYTES = 2L * 1024 * 1024;
    static final long STREAM_BEGIN_TIMEOUT_MS = 12000;

    private static final class Download {
        final int id;
        final String path;
        int state = WAIT_BEGIN;
        String name = "", baseName = "download.bin";
        long expectedSize = -1, received = 0, lastNotify = 0;
        File part, target;
        OutputStream os;
        String reservedKey;
        // ---- preview: in-memory (MODE_PREVIEW_MEM) or temp cache file for the system player (MODE_PREVIEW_CACHE)
        int mode = MODE_DOWNLOAD;
        long previewCap = 0;
        boolean allowTruncated = false;
        ByteArrayOutputStream mem;
        long fullSize = -1;
        // ---- live streaming (MODE_STREAM): HTTP handler waits for fs_dl_begin, then consumes the StreamBuffer
        long streamStart = 0;       // requested start offset (Range)
        long streamHostOffset = 0;  // offset the host actually began from (0 for older hosts without offset support)
        volatile boolean streamBeginReady = false;
        String streamBeginError;
        StreamBuffer stream;
        Download(int id, String path) { this.id = id; this.path = path; }
    }

    private static final class Upload {
        final int id;
        final File file;
        final String name, dir;
        final long size;
        int state = WAIT_READY;
        volatile boolean cancelled;
        long lastNotify = 0;
        Upload(int id, File file, String name, String dir, long size) {
            this.id = id; this.file = file; this.name = name; this.dir = dir; this.size = size;
        }
    }

    private final Outbound out;
    private volatile Listener listener;
    private final Object lock = new Object();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Map<Integer, Download> downloads = new HashMap<>();
    private final Map<Integer, Upload> uploads = new HashMap<>();
    private final Set<Integer> lists = new HashSet<>();
    private final Set<String> reservedDownloads = new HashSet<>();
    /** Finished media preview files in the temp cache (deleted on discard / session close / shutdown). */
    private final Set<File> previewCacheFiles = new HashSet<>();
    // ---- loopback HTTP server for live streaming playback (video/audio): 127.0.0.1:<random port>/v/<token>/<name> ----
    private HttpServer streamServer;
    private volatile int streamPort = 0;
    private final Map<String, StreamSource> streamSources = new ConcurrentHashMap<>();
    private final SecureRandom streamRng = new SecureRandom();
    private boolean infoPending = false;
    private final ExecutorService uploadPool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fs-upload");
        t.setDaemon(true);
        return t;
    });

    FileShareController(Outbound out) {
        this.out = out;
    }

    void setListener(Listener l) { listener = l; }

    void clearListener(Listener l) { if (listener == l) listener = null; }

    /** Folder downloads are saved to: -Dxk.fileshare.downloads, else &lt;user.home&gt;\Downloads\依宇远程. */
    static File downloadsDir() {
        String p = System.getProperty("xk.fileshare.downloads");
        if (p != null && !p.trim().isEmpty()) return new File(p.trim());
        return new File(new File(System.getProperty("user.home", "."), "Downloads"), "依宇远程");
    }

    /**
     * Temp cache for media opened with the system player: -Dxk.fileshare.previewdir, else
     * &lt;Config.dataDir()&gt;\preview (YOUR_DATA_DIR\preview on this machine; a per-test -Dxk.config.dir keeps
     * ui-smoke away from the real data directory). Never the Downloads folder.
     */
    static File previewCacheDir() {
        String p = System.getProperty("xk.fileshare.previewdir");
        if (p != null && !p.trim().isEmpty()) return new File(p.trim());
        return new File(Config.dataDir(), "preview");
    }

    int nextIdForTest() { return nextId.get(); }
    int activeTransfersForTest() { synchronized (lock) { return downloads.size() + uploads.size(); } }
    boolean infoPendingForTest() { synchronized (lock) { return infoPending; } }
    int cachedPreviewFilesForTest() { synchronized (lock) { return previewCacheFiles.size(); } }

    /** Deletes one finished media cache file (also forgets it so session teardown does not retry). */
    void deletePreviewCache(File f) {
        if (f == null) return;
        synchronized (lock) { previewCacheFiles.remove(f); }
        try {
            if (f.exists() && !f.delete()) f.deleteOnExit();
        } catch (Throwable ignore) { }
    }

    // ------------------------------------------------------------------ requests (UI thread)

    void requestInfo() {
        synchronized (lock) { infoPending = true; }
        try {
            out.sendText("{\"t\":\"fs_info\"}");
        } catch (Exception e) {
            synchronized (lock) { infoPending = false; }
            Listener l = listener;
            if (l != null) { try { l.onInfo("", false, "未连接"); } catch (Exception ignore) { } }
        }
    }

    int list(String path) {
        int id = nextId.getAndIncrement();
        synchronized (lock) { lists.add(id); }
        try {
            JsonObject o = new JsonObject();
            o.addProperty("t", "fs_list");
            o.addProperty("id", id);
            o.addProperty("path", path == null ? "" : path);
            out.sendText(o.toString());
        } catch (Exception e) {
            synchronized (lock) { lists.remove(id); }
            notifyFailed(id, "未连接");
        }
        return id;
    }

    int download(String path) {
        int id = nextId.getAndIncrement();
        Download d = new Download(id, path == null ? "" : path);
        synchronized (lock) { downloads.put(id, d); }
        try {
            JsonObject o = new JsonObject();
            o.addProperty("t", "fs_dl");
            o.addProperty("id", id);
            o.addProperty("path", d.path);
            out.sendText(o.toString());
        } catch (Exception e) {
            synchronized (lock) { downloads.remove(id); }
            notifyFailed(id, "未连接");
        }
        return id;
    }

    /**
     * Starts an in-memory preview over fs_dl (no file is created in Downloads). At most {@code maxBytes} are kept;
     * when the host file is larger and {@code allowTruncated} is true (text), the stream is cancelled on the host
     * once the cap is reached and the collected prefix is delivered via {@link Listener#onPreviewReady}. When
     * {@code allowTruncated} is false (images) an oversized file is rejected with "文件较大，请下载后查看".
     */
    int preview(String path, long maxBytes, boolean allowTruncated) {
        int id = nextId.getAndIncrement();
        Download d = new Download(id, path == null ? "" : path);
        d.mode = MODE_PREVIEW_MEM;
        d.previewCap = Math.max(1, maxBytes);
        d.allowTruncated = allowTruncated;
        d.mem = new ByteArrayOutputStream();
        synchronized (lock) { downloads.put(id, d); }
        try {
            JsonObject o = new JsonObject();
            o.addProperty("t", "fs_dl");
            o.addProperty("id", id);
            o.addProperty("path", d.path);
            out.sendText(o.toString());
        } catch (Exception e) {
            synchronized (lock) { downloads.remove(id); }
            notifyFailed(id, "未连接");
        }
        return id;
    }

    /**
     * Fetches a media file into the temp preview cache (a unique file with the original extension so the system
     * player can open it). Delivered via {@link Listener#onPreviewCacheReady}; callers delete it with
     * {@link #deletePreviewCache(File)} when the preview closes. Nothing is written to Downloads.
     */
    int previewToCache(String path) {
        int id = nextId.getAndIncrement();
        Download d = new Download(id, path == null ? "" : path);
        d.mode = MODE_PREVIEW_CACHE;
        synchronized (lock) { downloads.put(id, d); }
        try {
            JsonObject o = new JsonObject();
            o.addProperty("t", "fs_dl");
            o.addProperty("id", id);
            o.addProperty("path", d.path);
            out.sendText(o.toString());
        } catch (Exception e) {
            synchronized (lock) { downloads.remove(id); }
            notifyFailed(id, "未连接");
        }
        return id;
    }

    int upload(File file, String dir) {
        int id = nextId.getAndIncrement();
        if (file == null || !file.isFile()) { notifyFailed(id, "文件不存在"); return id; }
        long size = file.length();
        String name = file.getName();
        if (size > FileShareCodec.MAX_FILE) { notifyFailed(id, "文件过大（超过 4GB）"); return id; }
        String d = dir == null ? "" : dir;
        Upload u = new Upload(id, file, name, d, size);
        synchronized (lock) { uploads.put(id, u); }
        try {
            JsonObject o = new JsonObject();
            o.addProperty("t", "fs_ul_begin");
            o.addProperty("id", id);
            o.addProperty("dir", d);
            o.addProperty("name", name);
            o.addProperty("size", size);
            out.sendText(o.toString());
        } catch (Exception e) {
            synchronized (lock) { uploads.remove(id); }
            notifyFailed(id, "未连接");
        }
        return id;
    }

    /** Cancels a download or upload and tells the host to clean up its side (best effort). */
    void cancel(int id) {
        Download d;
        Upload u;
        synchronized (lock) {
            d = downloads.remove(id);
            if (d != null) cleanupDownloadLocked(d);
            u = uploads.remove(id);
            if (u != null) u.cancelled = true;
        }
        if (d == null && u == null) return;
        try {
            out.sendText("{\"t\":\"" + (d != null ? "fs_dl_cancel" : "fs_ul_cancel") + "\",\"id\":" + id + "}");
        } catch (Exception ignore) { }
        Listener l = listener;
        String name = d != null ? d.name : u.name;
        if (l != null) { try { l.onCancelled(id, name == null ? "" : name); } catch (Exception ignore) { } }
    }

    // ------------------------------------------------------------------ inbound (DataChannel thread)

    void onText(String text) {
        if (text == null || text.isEmpty()) return;
        JsonObject m;
        try { m = JsonParser.parseString(text).getAsJsonObject(); }
        catch (Exception e) { return; }
        onText(m);
    }

    void onText(JsonObject m) {
        if (m == null) return;
        String t = str(m, "t");
        if (t == null || !t.startsWith("fs_")) return;
        switch (t) {
            case "fs_info":
                handleInfo(m);
                break;
            case "fs_err":
                handleErr(m);
                break;
            case "fs_list":
                handleList(m);
                break;
            case "fs_dl_begin":
                handleDownloadBegin(m);
                break;
            case "fs_dl_end":
                handleDownloadEnd(m);
                break;
            case "fs_ul_ready":
                handleUploadReady(m);
                break;
            case "fs_ul_done":
                handleUploadDone(m);
                break;
            default:
                break;
        }
    }

    /** Handles one binary frame from the host (FSDL chunk) for downloads, in-memory previews and media cache fetches. */
    void onBinary(byte[] data) {
        if (data == null || data.length < FileShareCodec.HEADER_SIZE) return;
        if (FileShareCodec.tagOf(data) != FileShareCodec.TAG_DL) return;
        int id = FileShareCodec.idOf(data);
        int len = data.length - FileShareCodec.HEADER_SIZE;
        if (len > FileShareCodec.MAX_CHUNK) { fail(id, "下载数据帧过大"); return; }
        if (len == 0) return;
        // Live streaming (MODE_STREAM): hand payload to the per-stream buffer. This may briefly block when the HTTP
        // consumer is slower than the host (backpressure) — never do that while holding the global controller lock.
        Download streamDl = null;
        synchronized (lock) {
            Download chk = downloads.get(id);
            if (chk != null && chk.mode == MODE_STREAM && chk.state == ACTIVE) streamDl = chk;
        }
        if (streamDl != null) {
            StreamBuffer sb = streamDl.stream;
            if (sb != null) {
                try { sb.accept(data, FileShareCodec.HEADER_SIZE, len); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return;
        }
        String err = null;
        boolean progress = false;
        boolean previewReady = false, previewTruncated = false, cancelHost = false;
        byte[] previewData = null;
        long fullSize = 0;
        String name = "";
        long received = 0, total = 0;
        synchronized (lock) {
            Download d = downloads.get(id);
            if (d == null || d.state != ACTIVE) return;
            if (d.mode == MODE_PREVIEW_MEM) {
                // In-memory preview: keep at most previewCap bytes; text streams are cancelled on the host afterwards.
                long room = d.previewCap - d.received;
                int want = (int) Math.max(0, Math.min(len, room));
                if (want > 0 && d.mem != null) {
                    d.mem.write(data, FileShareCodec.HEADER_SIZE, want);
                    d.received += want;
                }
                if (d.received >= d.previewCap && d.fullSize > d.previewCap) {
                    downloads.remove(id);
                    previewReady = true;
                    previewTruncated = true;
                    previewData = d.mem == null ? new byte[0] : d.mem.toByteArray();
                    fullSize = d.fullSize;
                    name = d.name;
                    received = d.received;
                    cancelHost = true;
                } else {
                    long now = System.currentTimeMillis();
                    if (now - d.lastNotify >= 100 || d.received == d.expectedSize) {
                        d.lastNotify = now;
                        progress = true;
                        name = d.name; received = d.received; total = d.fullSize;
                    }
                }
            } else {
                // Regular download or media temp-cache fetch: both stream into a .part file (d.os).
                if (d.received + len > d.expectedSize) {
                    downloads.remove(id);
                    cleanupDownloadLocked(d);
                    err = "下载数据超出声明大小";
                } else {
                    try {
                        d.os.write(data, FileShareCodec.HEADER_SIZE, len);
                        d.received += len;
                        long now = System.currentTimeMillis();
                        if (now - d.lastNotify >= 100 || d.received == d.expectedSize) {
                            d.lastNotify = now;
                            progress = true;
                            name = d.name; received = d.received; total = d.expectedSize;
                        }
                    } catch (IOException e) {
                        downloads.remove(id);
                        cleanupDownloadLocked(d);
                        err = "写入下载文件失败: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                    }
                }
            }
        }
        if (err != null) { notifyFailed(id, err); return; }
        if (previewReady) {
            if (cancelHost) {
                try { out.sendText("{\"t\":\"fs_dl_cancel\",\"id\":" + id + "}"); } catch (Exception ignore) { }
            }
            Listener l = listener;
            if (l != null) { try { l.onPreviewReady(id, name, previewData, fullSize, previewTruncated); } catch (Exception ignore) { } }
            return;
        }
        if (progress) notifyProgress(id, false, name, received, total);
    }

    private void handleInfo(JsonObject m) {
        synchronized (lock) { infoPending = false; }
        notifyInfo(str(m, "root"), true, null);
    }

    private void handleErr(JsonObject m) {
        int id = (int) num(m, "id", 0);
        String msg = str(m, "msg");
        if (msg == null || msg.isEmpty()) msg = "操作失败";
        boolean info = false;
        synchronized (lock) {
            if (id == 0 && infoPending) { infoPending = false; info = true; }
        }
        if (info) { notifyInfo("", false, msg); return; }
        fail(id, msg);
    }

    private void handleList(JsonObject m) {
        int id = (int) num(m, "id", 0);
        synchronized (lock) { if (!lists.remove(id)) return; }
        String path = str(m, "path");
        String parent = m.has("parent") && !m.get("parent").isJsonNull() ? str(m, "parent") : null;
        List<Entry> entries = new ArrayList<>();
        JsonElement el = m.get("entries");
        if (el != null && el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            for (JsonElement e : arr) {
                if (e == null || !e.isJsonObject()) continue;
                JsonObject o = e.getAsJsonObject();
                String name = str(o, "name");
                if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name) || name.indexOf('/') >= 0) continue;
                boolean dir = o.has("dir") && o.get("dir").isJsonPrimitive() && o.get("dir").getAsBoolean();
                long size = num(o, "size", 0);
                long mtime = num(o, "mtime", 0);
                entries.add(new Entry(name, dir, size, mtime));
            }
        }
        Listener l = listener;
        if (l != null) { try { l.onList(id, path == null ? "" : path, parent, entries); } catch (Exception ignore) { } }
    }

    private void handleDownloadBegin(JsonObject m) {
        int id = (int) num(m, "id", 0);
        String name = str(m, "name");
        long size = num(m, "size", -1);
        String err = null;
        boolean cancelHost = false;
        String finalName = "";
        synchronized (lock) {
            Download d = downloads.get(id);
            if (d == null || d.state != WAIT_BEGIN) return;
            if (size < 0 || size > FileShareCodec.MAX_FILE) {
                downloads.remove(id);
                err = "文件大小无效或超过 4GB";
            } else if (d.mode == MODE_STREAM) {
                long hostOff = num(m, "offset", 0); // older hosts omit offset → 0 (stream starts at byte 0)
                if (hostOff < 0) hostOff = 0;
                if (hostOff > d.streamStart) {
                    downloads.remove(id);
                    err = "被控端返回的起始位置无效";
                    synchronized (d) { d.streamBeginError = err; d.notifyAll(); }
                } else {
                    d.name = FileShareCodec.safeName(name, "media.bin");
                    d.expectedSize = size;
                    d.fullSize = size;
                    d.streamHostOffset = hostOff;
                    // Old hosts without offset support always start at 0: skip the requested prefix locally so HTTP
                    // Range seeking still works (it re-fetches from the start, which is the documented fallback).
                    d.stream = new StreamBuffer(STREAM_BUFFER_BYTES, Math.max(0, d.streamStart - hostOff));
                    d.received = 0;
                    d.state = ACTIVE;
                    d.lastNotify = System.currentTimeMillis();
                    d.streamBeginReady = true;
                    synchronized (d) { d.notifyAll(); }
                    finalName = d.name;
                }
            } else if (d.mode == MODE_PREVIEW_MEM) {
                if (!d.allowTruncated && size > d.previewCap) {
                    // e.g. an image larger than 10MB: never stream it, tell the user to download instead.
                    downloads.remove(id);
                    cancelHost = true;
                    err = "文件较大，请下载后查看";
                } else {
                    d.name = FileShareCodec.safeName(name, "preview.bin");
                    d.expectedSize = size;
                    d.fullSize = size;
                    d.received = 0;
                    d.state = ACTIVE;
                    d.lastNotify = System.currentTimeMillis();
                    finalName = d.name;
                }
            } else if (d.mode == MODE_PREVIEW_CACHE) {
                err = initPreviewCacheLocked(d, name, size);
                if (err == null) {
                    d.state = ACTIVE;
                    d.lastNotify = System.currentTimeMillis();
                    finalName = d.name;
                }
            } else {
                err = initDownloadLocked(d, name, size);
                if (err == null) {
                    d.state = ACTIVE;
                    d.lastNotify = System.currentTimeMillis();
                    finalName = d.name;
                }
            }
        }
        if (cancelHost) {
            try { out.sendText("{\"t\":\"fs_dl_cancel\",\"id\":" + id + "}"); } catch (Exception ignore) { }
        }
        if (err != null) notifyFailed(id, err);
        else notifyProgress(id, false, finalName, 0, size);
    }

    /** Creates the local .part file (Downloads\依宇远程, unique "name (n)" when needed). Returns an error or null. */
    private String initDownloadLocked(Download d, String rawName, long size) {
        File dir = downloadsDir();
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) return "无法创建下载目录: " + dir;
        String base = FileShareCodec.safeName(rawName, "download.bin");
        d.baseName = base;
        File target = null;
        String key = null;
        for (int i = 0; i < 10000; i++) {
            String cand = FileShareCodec.numbered(base, i);
            File f = new File(dir, cand);
            String k = f.getAbsolutePath().toLowerCase(Locale.ROOT);
            if (f.exists() || reservedDownloads.contains(k)) continue;
            reservedDownloads.add(k);
            target = f; key = k;
            break;
        }
        if (target == null) return "无法生成不重名的下载文件名";
        File part = new File(dir, target.getName() + "." + d.id + ".part");
        try {
            if (part.exists()) part.delete();
            OutputStream os = new FileOutputStream(part);
            d.target = target;
            d.part = part;
            d.os = os;
            d.name = target.getName();
            d.expectedSize = size;
            d.received = 0;
            d.reservedKey = key;
            return null;
        } catch (Exception e) {
            reservedDownloads.remove(key);
            try { if (part.exists()) part.delete(); } catch (Exception ignore) { }
            return "无法创建下载临时文件: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    /** Creates the cache .part in previewCacheDir() with a unique "name (n).ext" target (same numbering as downloads). */
    private String initPreviewCacheLocked(Download d, String rawName, long size) {
        File dir = previewCacheDir();
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) return "无法创建预览缓存目录: " + dir;
        String base = FileShareCodec.safeName(rawName, "media.bin");
        d.baseName = base;
        File target = null;
        String key = null;
        for (int i = 0; i < 10000; i++) {
            String cand = FileShareCodec.numbered(base, i);
            File f = new File(dir, cand);
            String k = f.getAbsolutePath().toLowerCase(Locale.ROOT);
            if (f.exists() || reservedDownloads.contains(k)) continue;
            reservedDownloads.add(k);
            target = f; key = k;
            break;
        }
        if (target == null) return "无法生成不重名的预览缓存文件名";
        File part = new File(dir, target.getName() + "." + d.id + ".part");
        try {
            if (part.exists()) part.delete();
            OutputStream os = new FileOutputStream(part);
            d.target = target;
            d.part = part;
            d.os = os;
            d.name = target.getName();
            d.expectedSize = size;
            d.fullSize = size;
            d.received = 0;
            d.reservedKey = key;
            return null;
        } catch (Exception e) {
            reservedDownloads.remove(key);
            try { if (part.exists()) part.delete(); } catch (Exception ignore) { }
            return "无法创建预览缓存临时文件: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private void handleDownloadEnd(JsonObject m) {
        int id = (int) num(m, "id", 0);
        boolean ok = m.has("ok") && m.get("ok").isJsonPrimitive() && m.get("ok").getAsBoolean();
        Download sd;
        synchronized (lock) { sd = downloads.get(id); }
        if (sd != null && sd.mode == MODE_STREAM) { handleStreamEnd(id, ok); return; }
        boolean done = false;
        boolean previewDone = false, previewTruncated = false, cacheDone = false;
        String err = null, name = "";
        long bytes = 0, fullSize = 0;
        File saved = null, cached = null;
        byte[] previewData = null;
        synchronized (lock) {
            Download d = downloads.get(id);
            if (d == null) return;
            downloads.remove(id);
            name = d.name;
            fullSize = d.fullSize;
            if (d.mode == MODE_PREVIEW_MEM) {
                if (d.state != ACTIVE) err = "预览未开始";
                else if (!ok) err = "下载失败";
                else if (d.received != d.expectedSize) err = "下载不完整: 期望 " + d.expectedSize + " 字节，收到 " + d.received + " 字节";
                else { previewDone = true; previewData = d.mem == null ? new byte[0] : d.mem.toByteArray(); previewTruncated = false; bytes = d.received; }
                if (!previewDone) cleanupDownloadLocked(d);
            } else {
                try { if (d.os != null) d.os.close(); } catch (Exception ignore) { }
                d.os = null;
                if (d.state != ACTIVE) {
                    err = "下载未开始";
                } else if (!ok) {
                    err = "下载失败";
                } else if (d.received != d.expectedSize) {
                    err = "下载不完整: 期望 " + d.expectedSize + " 字节，收到 " + d.received + " 字节";
                } else {
                    File moved = moveIntoPlaceLocked(d);
                    if (moved == null) err = d.mode == MODE_PREVIEW_CACHE ? "保存预览缓存文件失败" : "保存下载文件失败";
                    else if (d.mode == MODE_PREVIEW_CACHE) { cacheDone = true; cached = moved; bytes = d.received; name = moved.getName(); }
                    else { done = true; saved = moved; bytes = d.received; name = moved.getName(); }
                }
                if (!done && !cacheDone) cleanupDownloadLocked(d);
                if (cacheDone) {
                    previewCacheFiles.add(cached);
                    if (d.mem != null) d.mem = null;
                }
            }
        }
        Listener l = listener;
        if (done) {
            if (l != null) { try { l.onDownloadDone(id, name, bytes, saved); } catch (Exception ignore) { } }
        } else if (previewDone) {
            if (l != null) { try { l.onPreviewReady(id, name, previewData, fullSize, previewTruncated); } catch (Exception ignore) { } }
        } else if (cacheDone) {
            if (l != null) { try { l.onPreviewCacheReady(id, name, cached, bytes); } catch (Exception ignore) { } }
        } else if (err != null) {
            notifyFailed(id, err);
        }
    }

    /** Stream download ended on the host: EOF (ok) or failure is signaled to the HTTP consumer; no listener callback. */
    private void handleStreamEnd(int id, boolean ok) {
        Download d;
        synchronized (lock) { d = downloads.remove(id); }
        if (d == null) return;
        String err = d.state != ACTIVE ? "下载未开始" : (!ok ? "下载失败" : null);
        if (err == null && d.stream != null) d.stream.endInput();
        if (err != null && d.stream != null) d.stream.fail(err);
        synchronized (d) {
            if (err != null && d.streamBeginError == null) d.streamBeginError = err;
            d.notifyAll();
        }
    }

    /** Atomically renames the .part to its target (picking a fresh " (n)" name if the target appeared meanwhile). */
    private File moveIntoPlaceLocked(Download d) {
        File target = d.target;
        for (int attempt = 0; attempt < 4 && target != null; attempt++) {
            try {
                try { Files.move(d.part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE); }
                catch (AtomicMoveNotSupportedException e) { Files.move(d.part.toPath(), target.toPath()); }
                d.target = target;
                d.part = null;
                releaseDownloadKeyLocked(d);
                return target;
            } catch (FileAlreadyExistsException e) {
                releaseDownloadKeyLocked(d);
                File dir = target.getParentFile();
                String base = d.baseName;
                target = null;
                for (int i = 1; i < 10000; i++) {
                    File f = new File(dir, FileShareCodec.numbered(base, i));
                    String k = f.getAbsolutePath().toLowerCase(Locale.ROOT);
                    if (f.exists() || reservedDownloads.contains(k)) continue;
                    reservedDownloads.add(k);
                    d.reservedKey = k;
                    target = f;
                    break;
                }
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private void handleUploadReady(JsonObject m) {
        int id = (int) num(m, "id", 0);
        Upload u;
        synchronized (lock) {
            u = uploads.get(id);
            if (u == null || u.state != WAIT_READY || u.cancelled) return;
            u.state = SENDING;
        }
        uploadPool.submit(() -> runUpload(u));
    }

    private void runUpload(Upload u) {
        long pos = 0;
        try (InputStream in = new FileInputStream(u.file)) {
            byte[] buf = new byte[FileShareCodec.MAX_CHUNK];
            while (pos < u.size) {
                if (!isActive(u)) return;
                waitForBuffer(u);
                if (!isActive(u)) return;
                int want = (int) Math.min(buf.length, u.size - pos);
                int n = in.read(buf, 0, want);
                if (n < 0) break;
                if (n == 0) continue;
                out.sendBinary(FileShareCodec.frame(FileShareCodec.TAG_UL, u.id, buf, 0, n));
                pos += n;
                long now = System.currentTimeMillis();
                if (now - u.lastNotify >= 100 || pos == u.size) {
                    u.lastNotify = now;
                    notifyProgress(u.id, true, u.name, pos, u.size);
                }
            }
            if (!isActive(u)) return;
            if (pos != u.size) throw new IOException("文件在发送过程中发生变化");
            synchronized (lock) {
                if (uploads.get(u.id) != u || u.cancelled) return;
                u.state = WAIT_DONE;
            }
            out.sendText("{\"t\":\"fs_ul_end\",\"id\":" + u.id + "}");
        } catch (Exception e) {
            boolean active;
            synchronized (lock) {
                active = uploads.remove(u.id, u);
                u.cancelled = true;
            }
            if (active) {
                try { out.sendText("{\"t\":\"fs_ul_cancel\",\"id\":" + u.id + "}"); } catch (Exception ignore) { }
                notifyFailed(u.id, "上传失败: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
    }

    private boolean isActive(Upload u) {
        synchronized (lock) { return !u.cancelled && uploads.get(u.id) == u; }
    }

    private void waitForBuffer(Upload u) {
        while (isActive(u)) {
            long buffered;
            try { buffered = out.bufferedAmount(); } catch (Throwable e) { u.cancelled = true; return; }
            if (buffered <= FileShareCodec.MAX_BUFFERED) return;
            try { Thread.sleep(5); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                u.cancelled = true;
                return;
            }
        }
    }

    private void handleUploadDone(JsonObject m) {
        int id = (int) num(m, "id", 0);
        boolean ok = m.has("ok") && m.get("ok").isJsonPrimitive() && m.get("ok").getAsBoolean();
        long bytes = num(m, "bytes", 0);
        Upload u;
        synchronized (lock) {
            u = uploads.remove(id);
            if (u != null) u.cancelled = true;
        }
        if (u == null) return;
        Listener l = listener;
        if (ok) {
            if (l != null) { try { l.onUploadDone(id, u.name, bytes); } catch (Exception ignore) { } }
        } else {
            notifyFailed(id, "上传失败");
        }
    }

    // ------------------------------------------------------------------ live streaming (loopback HTTP + fs_dl offset)

    /** Bounded byte queue between the DataChannel reader (producer) and an HTTP response writer (consumer). */
    static final class StreamBuffer {
        static final class Chunk {
            final byte[] data;
            final int len;
            Chunk(byte[] data, int len) { this.data = data; this.len = len; }
        }
        private final ArrayDeque<Chunk> queue = new ArrayDeque<>();
        private final long maxBuffered;
        private long buffered = 0;
        private long skip;
        private boolean inputDone = false, cancelled = false;
        private String error;

        StreamBuffer(long maxBuffered, long skip) {
            this.maxBuffered = Math.max(64 * 1024, maxBuffered);
            this.skip = Math.max(0, skip);
        }

        /**
         * Called on the DataChannel reader thread with one payload chunk. Bytes below the legacy-skip offset are
         * discarded; when the queue is full it waits until the HTTP consumer drains (backpressure) or cancels.
         */
        void accept(byte[] frame, int off, int len) throws InterruptedException {
            int p = off, n = len;
            synchronized (this) {
                if (cancelled || inputDone) return;
                if (skip > 0) {
                    long s = Math.min(skip, n);
                    skip -= s; p += (int) s; n -= (int) s;
                }
                if (n <= 0) return;
                while (buffered >= maxBuffered && !cancelled && !inputDone) wait(20);
                if (cancelled || inputDone) return;
                byte[] copy = new byte[n];
                System.arraycopy(frame, p, copy, 0, n);
                queue.addLast(new Chunk(copy, n));
                buffered += n;
                notifyAll();
            }
        }

        /** Next chunk, or null when the stream ended / failed / was cancelled. Blocks while no data is buffered. */
        Chunk take() throws InterruptedException {
            synchronized (this) {
                while (queue.isEmpty() && !inputDone && !cancelled && error == null) wait(50);
                if (cancelled) return null;
                Chunk c = queue.pollFirst();
                if (c != null) { buffered -= c.len; notifyAll(); return c; }
                return null;
            }
        }

        synchronized void endInput() { inputDone = true; notifyAll(); }
        synchronized void fail(String msg) { if (error == null) error = msg; notifyAll(); }
        synchronized void cancel() { cancelled = true; queue.clear(); buffered = 0; skip = 0; notifyAll(); }
        synchronized String error() { return error; }
    }

    /** One registered streaming URL: token → host path + display name + size hint from the directory listing. */
    private static final class StreamSource {
        final String hostPath, name;
        final long sizeHint;
        StreamSource(String hostPath, String name, long sizeHint) {
            this.hostPath = hostPath; this.name = name; this.sizeHint = sizeHint;
        }
    }

    /** Streaming failure: rangeNotSatisfiable → HTTP 416 with Content-Range bytes * / total; else 502. */
    static final class StreamFail extends IOException {
        final boolean rangeNotSatisfiable;
        final long total;
        StreamFail(String msg, boolean rangeNotSatisfiable, long total) {
            super(msg); this.rangeNotSatisfiable = rangeNotSatisfiable; this.total = total;
        }
    }

    /** Handle returned by {@link #openStream}: one fs_dl starting at {@code start} and its byte buffer. */
    static final class StreamHandle {
        final int id;
        final long total;
        final long hostOffset;
        final long start;
        final StreamBuffer buffer;
        StreamHandle(int id, long total, long hostOffset, long start, StreamBuffer buffer) {
            this.id = id; this.total = total; this.hostOffset = hostOffset; this.start = start; this.buffer = buffer;
        }
    }

    /**
     * Starts one fs_dl(offset=start) and waits (off the EDT / HTTP handler thread) for the host's fs_dl_begin.
     * Hosts that ignore "offset" answer without it (begin offset 0): the requested prefix is skipped locally, so HTTP
     * Range still works as a fallback (each seek re-fetches from byte 0; no new-host offset support required).
     */
    StreamHandle openStream(String path, long offset, long sizeHint) throws IOException {
        if (offset < 0) throw new StreamFail("offset 无效", false, -1);
        if (sizeHint > 0 && offset >= sizeHint) throw new StreamFail("范围超出文件大小", true, sizeHint);
        int id = nextId.getAndIncrement();
        Download d = new Download(id, path == null ? "" : path);
        d.mode = MODE_STREAM;
        d.streamStart = offset;
        synchronized (lock) { downloads.put(id, d); }
        try {
            JsonObject o = new JsonObject();
            o.addProperty("t", "fs_dl");
            o.addProperty("id", id);
            o.addProperty("path", d.path);
            o.addProperty("offset", offset);
            out.sendText(o.toString());
        } catch (Exception e) {
            synchronized (lock) { downloads.remove(id); }
            throw new IOException("未连接");
        }
        long deadline = System.currentTimeMillis() + STREAM_BEGIN_TIMEOUT_MS;
        synchronized (d) {
            while (d.state != ACTIVE && d.streamBeginError == null) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) break;
                try { d.wait(Math.min(rem, 200)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
        if (d.state != ACTIVE) {
            synchronized (lock) { downloads.remove(id, d); }
            String em = d.streamBeginError;
            try { out.sendText("{\"t\":\"fs_dl_cancel\",\"id\":" + id + "}"); } catch (Exception ignore) { }
            if (em == null || em.isEmpty()) throw new IOException("被控端未响应（可能版本较旧或文件共享不可用）");
            if (em.contains("越界") || em.contains("offset") || em.contains("范围")) {
                throw new StreamFail(em, true, sizeHint > 0 ? sizeHint : -1);
            }
            throw new IOException(em);
        }
        return new StreamHandle(id, d.fullSize, d.streamHostOffset, offset, d.stream);
    }

    /** Ends one streaming fs_dl (HTTP range satisfied / client aborted / preview closed): cancel host + wake consumers. */
    void closeStream(int id) {
        Download d;
        synchronized (lock) { d = downloads.remove(id); }
        if (d == null) return;
        if (d.mode == MODE_STREAM) {
            try { if (d.stream != null) d.stream.cancel(); } catch (Exception ignore) { }
            synchronized (d) {
                if (d.streamBeginError == null) d.streamBeginError = "已关闭";
                d.notifyAll();
            }
        }
        try { out.sendText("{\"t\":\"fs_dl_cancel\",\"id\":" + id + "}"); } catch (Exception ignore) { }
    }

    /** Cancels every live stream and stops the loopback HTTP server (preview closed / disconnect / exit). */
    void stopStreams() {
        List<Integer> ids = new ArrayList<>();
        synchronized (lock) {
            for (Download d : downloads.values()) if (d.mode == MODE_STREAM) ids.add(d.id);
        }
        for (int id : ids) closeStream(id);
        HttpServer s = streamServer;
        streamServer = null;
        streamPort = 0;
        streamSources.clear();
        if (s != null) { try { s.stop(0); } catch (Throwable ignore) { } }
    }

    int activeStreamsForTest() {
        synchronized (lock) {
            int n = 0;
            for (Download d : downloads.values()) if (d.mode == MODE_STREAM) n++;
            return n;
        }
    }
    int streamPortForTest() { return streamPort; }

    /** Starts (lazily) the 127.0.0.1 HTTP server and registers a streaming URL for one host file; returns the URL. */
    String openStreamUrl(String hostPath, String displayName, long sizeHint) throws IOException {
        int port = ensureStreamServer();
        byte[] tb = new byte[12];
        streamRng.nextBytes(tb);
        StringBuilder tok = new StringBuilder();
        for (byte b : tb) tok.append(String.format("%02x", b));
        String token = tok.toString();
        String name = FileShareCodec.safeName(displayName, "media.bin");
        streamSources.put(token, new StreamSource(hostPath == null ? "" : hostPath, name, sizeHint));
        String enc = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        return "http://127.0.0.1:" + port + "/v/" + token + "/" + enc;
    }

    private synchronized int ensureStreamServer() throws IOException {
        if (streamServer != null) return streamPort;
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        s.createContext("/v/", this::handleStreamHttp);
        s.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fs-stream-http");
            t.setDaemon(true);
            return t;
        }));
        s.start();
        streamServer = s;
        streamPort = s.getAddress().getPort();
        return streamPort;
    }

    private static void sendHttp(HttpExchange ex, int code, String text) {
        try {
            byte[] b = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
            if (b.length > 0) {
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
            }
        } catch (Throwable ignore) {
        } finally {
            try { ex.close(); } catch (Throwable ignore) { }
        }
    }

    private void handleStreamHttp(HttpExchange ex) {
        OutputStream os = null;
        StreamHandle h = null;
        try {
            String method = ex.getRequestMethod();
            String rawPath = ex.getRequestURI() == null ? null : ex.getRequestURI().getRawPath();
            if (rawPath == null || !rawPath.startsWith("/v/")) { sendHttp(ex, 404, "not found"); return; }
            String rest = rawPath.substring(3);
            int slash = rest.indexOf('/');
            String token = slash < 0 ? rest : rest.substring(0, slash);
            StreamSource src = token.isEmpty() ? null : streamSources.get(token);
            if (src == null) { sendHttp(ex, 404, "not found"); return; }
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                ex.getResponseHeaders().set("Allow", "GET, HEAD");
                sendHttp(ex, 405, "method not allowed");
                return;
            }
            String rangeHeader = ex.getRequestHeaders().getFirst("Range");
            long[] rr = parseRange(rangeHeader, src.sizeHint > 0 ? src.sizeHint : -1);
            if (rr != null && rr[0] < 0) {
                Headers rh = ex.getResponseHeaders();
                rh.set("Accept-Ranges", "bytes");
                rh.set("Content-Range", "bytes */" + Math.max(0, src.sizeHint));
                sendHttp(ex, 416, "range not satisfiable");
                return;
            }
            long start = rr == null ? 0 : rr[0];
            if ("HEAD".equals(method)) {
                long total = Math.max(0, src.sizeHint);
                Headers rh = ex.getResponseHeaders();
                rh.set("Content-Type", contentTypeFor(src.name));
                rh.set("Accept-Ranges", "bytes");
                rh.set("Content-Length", String.valueOf(total));
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            try {
                h = openStream(src.hostPath, start, src.sizeHint);
            } catch (StreamFail sf) {
                if (sf.rangeNotSatisfiable) {
                    Headers rh = ex.getResponseHeaders();
                    rh.set("Accept-Ranges", "bytes");
                    rh.set("Content-Range", "bytes */" + Math.max(0, sf.total));
                    sendHttp(ex, 416, "range not satisfiable");
                } else {
                    sendHttp(ex, 502, sf.getMessage() == null ? "stream error" : sf.getMessage());
                }
                return;
            } catch (IOException e) {
                sendHttp(ex, 502, e.getMessage() == null ? "stream error" : e.getMessage());
                return;
            }
            long total = h.total;
            if (rr != null && start >= total) {
                closeStream(h.id);
                h = null;
                Headers rh = ex.getResponseHeaders();
                rh.set("Accept-Ranges", "bytes");
                rh.set("Content-Range", "bytes */" + Math.max(0, total));
                sendHttp(ex, 416, "range not satisfiable");
                return;
            }
            if (total <= 0) {
                closeStream(h.id);
                h = null;
                Headers rh = ex.getResponseHeaders();
                rh.set("Content-Type", contentTypeFor(src.name));
                rh.set("Accept-Ranges", "bytes");
                rh.set("Content-Length", "0");
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            long end = rr == null || rr[1] < 0 ? total - 1 : Math.min(rr[1], total - 1);
            if (end < start) {
                closeStream(h.id);
                h = null;
                Headers rh = ex.getResponseHeaders();
                rh.set("Accept-Ranges", "bytes");
                rh.set("Content-Range", "bytes */" + total);
                sendHttp(ex, 416, "range not satisfiable");
                return;
            }
            long length = end - start + 1;
            boolean partial = rr != null;
            Headers rh = ex.getResponseHeaders();
            rh.set("Content-Type", contentTypeFor(src.name));
            rh.set("Accept-Ranges", "bytes");
            rh.set("Content-Length", String.valueOf(length));
            rh.set("Cache-Control", "no-store");
            if (partial) rh.set("Content-Range", "bytes " + start + "-" + end + "/" + total);
            ex.sendResponseHeaders(partial ? 206 : 200, length);
            os = ex.getResponseBody();
            long remaining = length;
            while (remaining > 0) {
                StreamBuffer.Chunk c = h.buffer.take();
                if (c == null) break; // host stream ended early / failed / cancelled: close (client sees truncated body)
                int n = (int) Math.min(c.len, remaining);
                os.write(c.data, 0, n);
                remaining -= n;
                if (remaining > 0) { try { os.flush(); } catch (Exception ignore) { } }
            }
            try { os.flush(); } catch (Exception ignore) { }
        } catch (Throwable ignore) {
            // client aborted (seek / player closed) or server stopped: handled in finally
        } finally {
            if (os != null) { try { os.close(); } catch (Throwable ignore) { } }
            if (h != null) closeStream(h.id);
            try { ex.close(); } catch (Throwable ignore) { }
        }
    }

    /**
     * Parses one HTTP Range header ("bytes=start-end", "bytes=start-", "bytes=-suffix") against the known total.
     * Returns null when absent/invalid (serve 200 full), {-1,-1} when unsatisfiable (416), else {start,end} inclusive.
     * Multiple ranges are not supported: the first range is used. Visible for unit tests.
     */
    static long[] parseRange(String header, long total) {
        if (header == null) return null;
        String h = header.trim();
        if (h.length() < 6 || !h.regionMatches(true, 0, "bytes=", 0, 6)) return null;
        String spec = h.substring(6).trim();
        int comma = spec.indexOf(',');
        if (comma >= 0) spec = spec.substring(0, comma).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) return null;
        String a = spec.substring(0, dash).trim(), b = spec.substring(dash + 1).trim();
        try {
            long start, end;
            if (a.isEmpty()) {
                if (b.isEmpty()) return null;
                long n = Long.parseLong(b);
                if (n <= 0 || total <= 0) return new long[] { -1, -1 };
                start = Math.max(0, total - n);
                end = total - 1;
            } else {
                start = Long.parseLong(a);
                if (start < 0) return null;
                if (b.isEmpty()) end = total > 0 ? total - 1 : -1;
                else {
                    end = Long.parseLong(b);
                    if (end < start) return null;
                }
                if (total > 0) {
                    if (start >= total) return new long[] { -1, -1 };
                    if (end >= total) end = total - 1;
                }
            }
            if (end >= 0 && end < start) return new long[] { -1, -1 };
            return new long[] { start, end };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Content-Type by file extension for streamed media (video/audio); unknown → application/octet-stream. */
    static String contentTypeFor(String name) {
        String ext = "";
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0) ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        }
        switch (ext) {
            case "mp4": case "m4v": return "video/mp4";
            case "webm": return "video/webm";
            case "mkv": return "video/x-matroska";
            case "mov": return "video/quicktime";
            case "avi": return "video/x-msvideo";
            case "wmv": return "video/x-ms-wmv";
            case "flv": return "video/x-flv";
            case "mpg": case "mpeg": return "video/mpeg";
            case "ts": return "video/mp2t";
            case "3gp": return "video/3gpp";
            case "ogv": return "video/ogg";
            case "mp3": return "audio/mpeg";
            case "m4a": return "audio/mp4";
            case "wav": return "audio/wav";
            case "flac": return "audio/flac";
            case "aac": return "audio/aac";
            case "ogg": case "opus": return "audio/ogg";
            case "wma": return "audio/x-ms-wma";
            default: return "application/octet-stream";
        }
    }

    // ------------------------------------------------------------------ teardown

    /**
     * Session ended: drop all state without sending, delete download .part files and every finished media preview
     * cache file, fail in-flight requests.
     */
    void onSessionClosed(String reason) {
        // Live streams (loopback HTTP playback): cancel host downloads, close the local HTTP server, drop sources.
        try { stopStreams(); } catch (Exception ignore) { }
        String msg = reason == null || reason.isEmpty() ? "会话已断开" : reason;
        List<int[]> failed = new ArrayList<>();
        List<File> cacheToDelete;
        synchronized (lock) {
            infoPending = false;
            lists.clear();
            for (Download d : downloads.values()) {
                failed.add(new int[] { d.id, 0 });
                cleanupDownloadLocked(d);
            }
            downloads.clear();
            for (Upload u : uploads.values()) {
                u.cancelled = true;
                failed.add(new int[] { u.id, 1 });
            }
            uploads.clear();
            cacheToDelete = new ArrayList<>(previewCacheFiles);
            previewCacheFiles.clear();
        }
        for (File f : cacheToDelete) {
            try { if (f != null && f.exists() && !f.delete()) f.deleteOnExit(); } catch (Throwable ignore) { }
        }
        Listener l = listener;
        if (l == null) return;
        for (int i = 0; i < failed.size(); i++) {
            try { l.onFailed(failed.get(i)[0], msg); } catch (Exception ignore) { }
        }
    }

    /** App exit: same cleanup as session close, and stop the upload executor. */
    void shutdown() {
        onSessionClosed("应用退出");
        try { uploadPool.shutdownNow(); } catch (Exception ignore) { }
    }

    private void cleanupDownloadLocked(Download d) {
        if (d.mode == MODE_STREAM) {
            // Wake the HTTP consumer (and any openStream() waiter) and release the host download.
            try { if (d.stream != null) d.stream.cancel(); } catch (Exception ignore) { }
            synchronized (d) {
                if (d.streamBeginError == null) d.streamBeginError = "已关闭";
                d.notifyAll();
            }
        }
        try { if (d.os != null) d.os.close(); } catch (Exception ignore) { }
        d.os = null;
        try { if (d.part != null) d.part.delete(); } catch (Exception ignore) { }
        releaseDownloadKeyLocked(d);
    }

    private void releaseDownloadKeyLocked(Download d) {
        if (d.reservedKey != null) reservedDownloads.remove(d.reservedKey);
        d.reservedKey = null;
    }

    /** fs_err routing: list ids get a listing failure, transfers are aborted, unknown ids are ignored. */
    private void fail(int id, String msg) {
        Download d;
        Upload u;
        boolean wasList;
        synchronized (lock) {
            wasList = lists.remove(id);
            d = downloads.remove(id);
            if (d != null) cleanupDownloadLocked(d);
            u = uploads.remove(id);
            if (u != null) u.cancelled = true;
        }
        if (d == null && u == null && !wasList) return;
        notifyFailed(id, msg);
    }

    // ------------------------------------------------------------------ listener helpers (never hold the lock)

    private void notifyInfo(String root, boolean enabled, String error) {
        Listener l = listener;
        if (l != null) { try { l.onInfo(root == null ? "" : root, enabled, error); } catch (Exception ignore) { } }
    }

    private void notifyProgress(int id, boolean upload, String name, long done, long total) {
        Listener l = listener;
        if (l != null) { try { l.onProgress(id, upload, name == null ? "" : name, done, total); } catch (Exception ignore) { } }
    }

    private void notifyFailed(int id, String msg) {
        Listener l = listener;
        if (l != null) { try { l.onFailed(id, msg == null ? "操作失败" : msg); } catch (Exception ignore) { } }
    }

    private static String str(JsonObject m, String key) {
        try {
            return m.has(key) && !m.get(key).isJsonNull() && m.get(key).isJsonPrimitive() ? m.get(key).getAsString() : null;
        } catch (Exception e) { return null; }
    }

    private static long num(JsonObject m, String key, long def) {
        try {
            return m.has(key) && !m.get(key).isJsonNull() && m.get(key).isJsonPrimitive() ? m.get(key).getAsLong() : def;
        } catch (Exception e) { return def; }
    }
}
