package com.xk.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;
import com.sun.jna.WString;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Host side of the file-transfer / shared-folder feature. Lives for one controlled session and talks over the
 * existing "xk" DataChannel (text JSON control messages + FSDL/FSUL binary frames).
 *
 * <p>Two modes, selected by {@code -Dxk.fileshare.root} / {@code config.fileShareRoot}:</p>
 * <ul>
 *   <li><b>whole machine</b> (empty, the default): fs_info.root = {@link FileShareCodec#WHOLE_MACHINE_ROOT};
 *       the root listing is the local fixed/removable drives as entries named {@code "C:"} / {@code "D:"} (plus an
 *       extra, optional {@code "path":"C:"} field that old clients ignore). The phone 1.4.5 client joins
 *       {@code currentPath + entry.name}, so {@code "C:"} works there without an update; a first segment like
 *       {@code 本地磁盘 (C:)} is still accepted as a defensive alias. Paths look like {@code C:} / {@code C:/Users/...}.
 *       The host itself needs no pre-configuration.</li>
 *   <li><b>restricted</b> (non-empty): the old behavior — all paths are relative to the shared folder.</li>
 * </ul>
 *
 * <p>Every request is checked: {@code ..}, UNC/network paths, devices, absolute paths in restricted mode,
 * invalid characters, reserved device names; the final target is verified with {@code toRealPath()} to stay inside
 * the restricted root / the selected drive. Only local fixed and removable drives are exposed in whole-machine mode;
 * mapped network drives, UNC paths and junctions leading to the network are rejected or hidden.</p>
 */
final class FileShareHost {
    private static final int DRIVE_REMOVABLE = 2;
    private static final int DRIVE_FIXED = 3;

    /**
     * Kernel32 entry points used only to enumerate local drives. Called through NativeLibrary with explicit
     * Function names + WString arguments so the wide (Unicode) exports are guaranteed (a plain JNA interface method
     * named GetDriveTypeW would be resolved with JNA's A/W suffix handling and can end up calling the ANSI entry).
     */
    private static final NativeLibrary K32 = loadKernel32();

    private static NativeLibrary loadKernel32() {
        try { return NativeLibrary.getInstance("kernel32"); } catch (Throwable ignore) { return null; }
    }

    /** A parsed whole-machine path: drive letter + lexical path + protocol form ("C:" / "C:/Users/x"). */
    private static final class WholePath {
        final char drive;
        final Path driveRoot;
        final Path lex;
        final String outPath;
        final String parent;
        WholePath(char drive, Path driveRoot, Path lex, String outPath, String parent) {
            this.drive = drive; this.driveRoot = driveRoot; this.lex = lex; this.outPath = outPath; this.parent = parent;
        }
    }

    private static final class DriveEntry {
        final String name;
        final char letter;
        DriveEntry(String name, char letter) { this.name = name; this.letter = letter; }
    }
    /** Sends over the DataChannel (implemented by HostEngine around the real channel, faked in unit tests). */
    public interface Outbound {
        void sendText(String text) throws Exception;
        void sendBinary(byte[] frame) throws Exception;
        long bufferedAmount();
    }

    private static final int MAX_ENTRIES = 5000;
    private static final int MAX_SCAN_ENTRIES = 20000;
    private static final int MAX_DEPTH = 64;
    private static final long BUFFER_POLL_MS = 5;

    private static final class FsError extends Exception {
        FsError(String msg) { super(msg); }
    }

    private static final class Download {
        final int id;
        final Path file;
        final String rel;
        final String name;
        final long size;
        /** Start byte for this download (fs_dl "offset"; 0 = whole file, old behavior). */
        final long offset;
        final long startMs = System.currentTimeMillis();
        volatile boolean cancelled;
        Download(int id, Path file, String rel, String name, long size, long offset) {
            this.id = id; this.file = file; this.rel = rel; this.name = name; this.size = size; this.offset = offset;
        }
    }

    private static final class Upload {
        final int id;
        final Path part;
        final Path dir;
        final String safeName;
        final String relDir;
        final long size;
        Path finalPath;
        OutputStream os;
        long written;
        boolean finished;
        final long startMs = System.currentTimeMillis();
        Upload(int id, Path part, Path dir, Path finalPath, String safeName, String relDir, long size) {
            this.id = id; this.part = part; this.dir = dir; this.finalPath = finalPath;
            this.safeName = safeName; this.relDir = relDir; this.size = size;
        }
    }

    private final Supplier<String> rootSupplier;
    private final Outbound out;
    private final Consumer<String> log;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Map<Integer, Download> downloads = new ConcurrentHashMap<>();
    private final Map<Integer, Upload> uploads = new ConcurrentHashMap<>();
    /** Lower-cased absolute paths reserved by in-flight uploads so concurrent uploads never pick the same name. */
    private final Set<String> reservedUploads = ConcurrentHashMap.newKeySet();
    private final ExecutorService dlPool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fs-download");
        t.setDaemon(true);
        return t;
    });
    /** Root that was active when this session started (used for the close log line). */
    private volatile boolean enabledAtStart = false;

    FileShareHost(Supplier<String> rootSupplier, Outbound out, Consumer<String> log) {
        this.rootSupplier = rootSupplier;
        this.out = out;
        this.log = log == null ? s -> { } : log;
        if (wholeMachine()) {
            enabledAtStart = true;
            this.log.accept("共享开启 root=" + FileShareCodec.WHOLE_MACHINE_ROOT + "（整机模式：本机固定/可移动磁盘）");
        } else {
            try {
                Path r = rootReal();
                enabledAtStart = true;
                this.log.accept("共享开启 root=" + r);
            } catch (FsError e) {
                // Restricted folder is unusable: fs_info answers fs_err and requests are rejected.
                this.log.accept("共享不可用: " + e.getMessage());
            }
        }
    }

    /** The configured root: empty = whole-machine mode, non-empty = restricted to that folder. */
    private String configuredRoot() {
        String s = rootSupplier == null ? null : rootSupplier.get();
        return s == null ? "" : s.trim();
    }

    /** True when the host is not restricted to a folder: every local fixed/removable drive is browsable. */
    private boolean wholeMachine() { return configuredRoot().isEmpty(); }

    // ------------------------------------------------------------------ outbound helpers

    private void logl(String s) { try { log.accept(s); } catch (Throwable ignore) { } }

    private void sendText(String json) throws Exception {
        if (closed.get()) throw new IOException("会话已结束");
        out.sendText(json);
    }

    private void sendErr(int id, String msg) {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("t", "fs_err");
            o.addProperty("id", id);
            o.addProperty("msg", msg == null || msg.isEmpty() ? "操作失败" : msg);
            out.sendText(o.toString());
        } catch (Throwable ignore) { }
    }

    // ------------------------------------------------------------------ inbound

    /** Handles one text control message ({@code t} starts with "fs_"); other types are ignored. */
    void onText(JsonObject m) {
        if (m == null || closed.get()) return;
        String t = str(m, "t");
        if (t == null || !t.startsWith("fs_")) return;
        int id = (int) num(m, "id", 0);
        try {
            switch (t) {
                case "fs_info":
                    handleInfo();
                    break;
                case "fs_list":
                    handleList(id, str(m, "path"));
                    break;
                case "fs_dl":
                    // offset is optional (default 0 = whole file, same as older clients); used for Range/streaming.
                    handleDownloadBegin(id, str(m, "path"), num(m, "offset", 0));
                    break;
                case "fs_dl_cancel":
                    cancelDownload(id);
                    break;
                case "fs_ul_begin":
                    handleUploadBegin(id, str(m, "dir"), str(m, "name"), num(m, "size", -1));
                    break;
                case "fs_ul_end":
                    handleUploadEnd(id);
                    break;
                case "fs_ul_cancel":
                    cancelUpload(id);
                    break;
                default:
                    // unknown fs_* extension: ignore (forward compatible)
                    break;
            }
        } catch (FsError e) {
            sendErr(id, e.getMessage());
            logl("错误 id=" + id + " " + t + ": " + e.getMessage());
        } catch (Throwable e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            sendErr(id, "操作失败: " + msg);
            logl("错误 id=" + id + " " + t + ": " + msg);
        }
    }

    /** Handles one binary frame from the controller (only FSUL upload chunks are accepted on the host). */
    void onBinary(byte[] data) {
        if (closed.get() || data == null || data.length < FileShareCodec.HEADER_SIZE) return;
        int tag = FileShareCodec.tagOf(data);
        if (tag != FileShareCodec.TAG_UL) return;
        int id = FileShareCodec.idOf(data);
        int len = data.length - FileShareCodec.HEADER_SIZE;
        Upload u = uploads.get(id);
        if (u == null) return;
        if (len > FileShareCodec.MAX_CHUNK) {
            failUpload(u, "数据帧过大");
            return;
        }
        if (len == 0) return;
        synchronized (u) {
            if (u.finished) return;
            if (u.written + len > u.size) {
                // declared size would be exceeded: abort outside the lock
            } else {
                try {
                    u.os.write(data, FileShareCodec.HEADER_SIZE, len);
                    u.written += len;
                    return;
                } catch (IOException e) {
                    // handled below
                }
            }
        }
        Upload cur = uploads.get(id);
        if (cur != null) {
            long written;
            synchronized (cur) { written = cur.written; }
            failUpload(cur, cur.written + len > cur.size ? "上传数据超出声明大小" : "写入临时文件失败");
        }
    }

    // ------------------------------------------------------------------ fs_info / fs_list

    private void handleInfo() throws Exception {
        if (wholeMachine()) {
            JsonObject r = new JsonObject();
            r.addProperty("t", "fs_info");
            r.addProperty("root", FileShareCodec.WHOLE_MACHINE_ROOT);
            r.addProperty("enabled", true);
            sendText(r.toString());
            logl("info root=" + FileShareCodec.WHOLE_MACHINE_ROOT + " enabled=true（整机模式）");
            return;
        }
        Path root = rootReal();
        JsonObject r = new JsonObject();
        r.addProperty("t", "fs_info");
        r.addProperty("root", displayName(root));
        r.addProperty("enabled", true);
        sendText(r.toString());
        logl("info root=" + root + " enabled=true（受限目录）");
    }

    private void handleList(int id, String rel) throws Exception {
        if (wholeMachine()) {
            handleWholeList(id, rel);
            return;
        }
        Path root = rootReal();
        String relOut = normalizeRel(rel);
        Path lex = resolveInside(root, relOut);
        if (!Files.exists(lex, LinkOption.NOFOLLOW_LINKS)) throw new FsError("目录不存在");
        Path real = realInside(root, lex);
        if (isDevicePath(real)) throw new FsError("不允许访问特殊设备");
        if (!Files.isDirectory(real)) throw new FsError("路径不是目录");
        boolean[] truncated = new boolean[1];
        // Follow links only when they stay inside the shared root; never expose outside content.
        List<Entry> entries = readEntries(real, rp -> rp.startsWith(root), truncated);
        sendListResponse(id, relOut, relOut.isEmpty() ? null : parentOf(relOut), entries, truncated[0]);
        logl("列表 path=" + displayRel(relOut) + " entries=" + entries.size() + (truncated[0] ? "（已截断）" : ""));
    }

    /**
     * Whole-machine listing. Empty path = local drive list ("本地磁盘 (C:)" entries, path="", parent=null).
     * "C:" / "C:/Users/..." = drive-qualified absolute path; the echoed path is normalized to "C:" / "C:/Users/...",
     * parent of "C:" is "" (the drive list), parent of "C:/Users" is "C:".
     */
    private void handleWholeList(int id, String rel) throws Exception {
        String raw = rel == null ? "" : rel;
        if (raw.trim().isEmpty()) {
            List<DriveEntry> drives = listDrives();
            JsonArray arr = new JsonArray();
            for (DriveEntry d : drives) {
                JsonObject o = new JsonObject();
                // name must be the navigable path segment ("C:"): phone 1.4.5 does list(join(currentPath, entry.name)).
                o.addProperty("name", d.name);
                o.addProperty("dir", true);
                o.addProperty("size", 0);
                o.addProperty("mtime", 0);
                // Optional convenience for newer desktop clients; older clients simply ignore unknown fields.
                o.addProperty("path", d.name);
                // Drive capacity for the phone/desktop drive bars (omitted when the OS cannot report it).
                try {
                    File drive = new File(d.letter + ":\\");
                    long total = drive.getTotalSpace(), free = drive.getUsableSpace();
                    if (total > 0) {
                        o.addProperty("total", total);
                        if (free >= 0) o.addProperty("free", free);
                    }
                } catch (Throwable ignore) { }
                arr.add(o);
            }
            JsonObject r = new JsonObject();
            r.addProperty("t", "fs_list");
            r.addProperty("id", id);
            r.addProperty("path", "");
            r.add("parent", JsonNull.INSTANCE);
            r.add("entries", arr);
            sendText(r.toString());
            logl("列表 path=/ entries=" + drives.size() + "（整机：本机磁盘列表）");
            return;
        }
        WholePath wp = parseWhole(raw);
        if (!Files.exists(wp.lex, LinkOption.NOFOLLOW_LINKS)) throw new FsError("目录不存在");
        Path real = wholeReal(wp, wp.lex);
        if (!Files.isDirectory(real)) throw new FsError("路径不是目录");
        boolean[] truncated = new boolean[1];
        List<Entry> entries = readEntries(real, rp -> rp.startsWith(wp.driveRoot), truncated);
        sendListResponse(id, wp.outPath, wp.parent, entries, truncated[0]);
        logl("列表 path=" + wp.outPath + " entries=" + entries.size() + (truncated[0] ? "（已截断）" : ""));
    }

    /** Reads one directory (sorted: directories first, then name; capped at MAX_ENTRIES) keeping only entries that pass realOk. */
    private List<Entry> readEntries(Path realDir, java.util.function.Predicate<Path> realOk, boolean[] truncatedOut) throws IOException {
        List<Entry> entries = new ArrayList<>();
        boolean truncated = false;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(realDir)) {
            for (Path p : ds) {
                if (entries.size() >= MAX_SCAN_ENTRIES) { truncated = true; break; }
                try {
                    // Follow links only when the resolved target stays inside the allowed root/drive.
                    Path rp = p.toRealPath();
                    if (!realOk.test(rp) || isDevicePath(rp)) continue;
                    BasicFileAttributes a = Files.readAttributes(rp, BasicFileAttributes.class);
                    if (!a.isRegularFile() && !a.isDirectory()) continue; // skip devices, pipes, ...
                    Entry e = new Entry();
                    e.name = p.getFileName().toString();
                    e.dir = a.isDirectory();
                    e.size = e.dir ? 0 : a.size();
                    e.mtime = a.lastModifiedTime().toMillis();
                    entries.add(e);
                } catch (Exception ignore) {
                    // unreadable / vanished / escaping entry: skip it
                }
            }
        }
        entries.sort(Comparator
            .comparing((Entry e) -> !e.dir)
            .thenComparing(e -> e.name, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(e -> e.name));
        if (entries.size() > MAX_ENTRIES) { entries = new ArrayList<>(entries.subList(0, MAX_ENTRIES)); truncated = true; }
        if (truncatedOut != null) truncatedOut[0] = truncated;
        return entries;
    }

    /** Sends the fs_list reply; parent == null is serialized as JSON null (restricted root and whole-machine drive list). */
    private void sendListResponse(int id, String path, String parent, List<Entry> entries, boolean truncated) throws Exception {
        JsonArray arr = new JsonArray();
        for (Entry e : entries) {
            JsonObject o = new JsonObject();
            o.addProperty("name", e.name);
            o.addProperty("dir", e.dir);
            o.addProperty("size", e.size);
            o.addProperty("mtime", e.mtime);
            arr.add(o);
        }
        JsonObject r = new JsonObject();
        r.addProperty("t", "fs_list");
        r.addProperty("id", id);
        r.addProperty("path", path == null ? "" : path);
        if (parent == null) r.add("parent", JsonNull.INSTANCE);
        else r.addProperty("parent", parent);
        r.add("entries", arr);
        sendText(r.toString());
    }

    private static final class Entry {
        String name; boolean dir; long size; long mtime;
    }

    // ------------------------------------------------------------------ download (host -> controller)

    private void handleDownloadBegin(int id, String rel, long offset) throws Exception {
        if (id == 0) throw new FsError("无效的传输 ID");
        if (downloads.containsKey(id) || uploads.containsKey(id)) throw new FsError("传输 ID 正在使用");
        Path real;
        String relOut;
        if (wholeMachine()) {
            if (rel == null || rel.trim().isEmpty()) throw new FsError("请指定要下载的文件");
            WholePath wp = parseWhole(rel);
            if (!Files.exists(wp.lex, LinkOption.NOFOLLOW_LINKS)) throw new FsError("文件不存在");
            real = wholeReal(wp, wp.lex);
            relOut = wp.outPath;
        } else {
            Path root = rootReal();
            relOut = normalizeRel(rel);
            Path lex = resolveInside(root, relOut);
            if (!Files.exists(lex, LinkOption.NOFOLLOW_LINKS)) throw new FsError("文件不存在");
            real = realInside(root, lex);
        }
        if (isDevicePath(real)) throw new FsError("不允许访问特殊设备");
        if (Files.isDirectory(real)) throw new FsError("不能下载目录");
        if (!Files.isRegularFile(real)) throw new FsError("不是普通文件");
        long size = Files.size(real);
        if (size > FileShareCodec.MAX_FILE) throw new FsError("文件过大（超过 4GB）");
        // offset validation: negative or beyond EOF rejected; offset == size is a valid empty tail (0 frames).
        if (offset < 0) throw new FsError("offset 无效：不能为负数");
        if (offset > size) throw new FsError("offset 越界：超过文件大小");
        String name = real.getFileName() == null ? "file" : real.getFileName().toString();
        Download d = new Download(id, real, relOut, name, size, offset);
        downloads.put(id, d);
        try {
            JsonObject b = new JsonObject();
            b.addProperty("t", "fs_dl_begin");
            b.addProperty("id", id);
            b.addProperty("name", name);
            b.addProperty("size", size);
            b.addProperty("offset", offset);
            sendText(b.toString());
        } catch (Exception e) {
            downloads.remove(id, d);
            throw e;
        }
        dlPool.submit(() -> runDownload(d));
    }

    private void runDownload(Download d) {
        long sent = 0;
        // offset: start at d.offset and send through EOF (offset 0 = whole file, identical to the old behavior).
        final long total = d.size - d.offset;
        String fail = null;
        try (InputStream in = Files.newInputStream(d.file)) {
            if (d.offset > 0) in.skipNBytes(d.offset);
            byte[] buf = new byte[FileShareCodec.MAX_CHUNK];
            while (sent < total) {
                if (closed.get() || d.cancelled) break;
                waitForBuffer(d);
                if (closed.get() || d.cancelled) break;
                int want = (int) Math.min(buf.length, total - sent);
                int n = in.read(buf, 0, want);
                if (n < 0) break;
                if (n == 0) continue;
                sendTextIfOpen(FileShareCodec.frame(FileShareCodec.TAG_DL, d.id, buf, 0, n));
                sent += n;
            }
            if (!closed.get() && !d.cancelled) {
                if (sent != total) {
                    fail = "文件在传输过程中发生变化";
                } else {
                    JsonObject e = new JsonObject();
                    e.addProperty("t", "fs_dl_end");
                    e.addProperty("id", d.id);
                    e.addProperty("ok", true);
                    sendText(e.toString());
                }
            }
        } catch (Throwable e) {
            if (!closed.get() && !d.cancelled) fail = "读取失败: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            downloads.remove(d.id, d);
            if (fail != null) {
                sendErr(d.id, "下载失败: " + fail);
                logl("下载失败 path=" + displayRel(d.rel) + " offset=" + d.offset + " bytes=" + sent + "/" + total + ": " + fail);
            } else if (d.cancelled) {
                logl("下载取消 path=" + displayRel(d.rel) + " offset=" + d.offset + " bytes=" + sent + "/" + total);
            } else if (closed.get()) {
                logl("下载中止（会话结束）path=" + displayRel(d.rel) + " offset=" + d.offset + " bytes=" + sent + "/" + total);
            } else {
                logl("下载完成 path=" + displayRel(d.rel) + " offset=" + d.offset + " bytes=" + sent + "/" + total + " name=" + d.name);
            }
        }
    }

    private void sendTextIfOpen(byte[] frame) throws Exception {
        if (closed.get()) return;
        out.sendBinary(frame);
    }

    private void waitForBuffer(Download d) {
        while (!closed.get() && !d.cancelled) {
            long buffered;
            try { buffered = out.bufferedAmount(); } catch (Throwable e) { d.cancelled = true; return; }
            if (buffered <= FileShareCodec.MAX_BUFFERED) return;
            try { Thread.sleep(BUFFER_POLL_MS); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                d.cancelled = true;
                return;
            }
        }
    }

    private void cancelDownload(int id) {
        Download d = downloads.remove(id);
        if (d == null) return;
        d.cancelled = true;
        logl("收到下载取消 id=" + id + " path=" + displayRel(d.rel));
    }

    // ------------------------------------------------------------------ upload (controller -> host)

    private void handleUploadBegin(int id, String dir, String name, long size) throws Exception {
        if (id == 0) throw new FsError("无效的传输 ID");
        if (downloads.containsKey(id) || uploads.containsKey(id)) throw new FsError("传输 ID 正在使用");
        if (name == null || name.isEmpty()) throw new FsError("缺少文件名");
        String safe = validateUploadName(name);
        if (size < 0) throw new FsError("缺少文件大小");
        if (size > FileShareCodec.MAX_FILE) throw new FsError("文件过大（超过 4GB）");
        Path realDir;
        String relDir;
        if (wholeMachine()) {
            // The drive-list root ("") is not a directory: the controller must enter a drive/folder first.
            if (dir == null || dir.trim().isEmpty()) throw new FsError("请先进入磁盘内的目录再上传");
            WholePath wp = parseWhole(dir);
            if (!Files.exists(wp.lex, LinkOption.NOFOLLOW_LINKS)) throw new FsError("目标目录不存在");
            realDir = wholeReal(wp, wp.lex);
            relDir = wp.outPath;
        } else {
            Path root = rootReal();
            relDir = normalizeRel(dir);
            Path lex = resolveInside(root, relDir);
            if (!Files.exists(lex, LinkOption.NOFOLLOW_LINKS)) throw new FsError("目标目录不存在");
            realDir = realInside(root, lex);
        }
        if (isDevicePath(realDir)) throw new FsError("不允许访问特殊设备");
        if (!Files.isDirectory(realDir)) throw new FsError("目标不是目录");
        Path finalPath = reserveUnique(realDir, safe);
        Path part = realDir.resolve(finalPath.getFileName().toString() + "." + id + ".part");
        OutputStream os = null;
        try {
            os = new BufferedOutputStream(Files.newOutputStream(part,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), 64 * 1024);
            Upload u = new Upload(id, part, realDir, finalPath, safe, relDir, size);
            u.os = os;
            uploads.put(id, u);
        } catch (Exception e) {
            releaseReservation(finalPath);
            try { if (os != null) os.close(); } catch (Exception ignore) { }
            try { Files.deleteIfExists(part); } catch (Exception ignore) { }
            throw new FsError("无法创建临时文件: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        try {
            JsonObject r = new JsonObject();
            r.addProperty("t", "fs_ul_ready");
            r.addProperty("id", id);
            sendText(r.toString());
        } catch (Exception e) {
            Upload u = uploads.remove(id);
            if (u != null) cleanupUpload(u, false);
            throw e;
        }
        logl("上传开始 id=" + id + " dir=" + displayRel(relDir) + " name=" + finalPath.getFileName() + " size=" + size);
    }

    private void handleUploadEnd(int id) throws Exception {
        Upload u = uploads.get(id);
        if (u == null) throw new FsError("上传不存在或已取消");
        long written;
        synchronized (u) {
            u.finished = true;
            written = u.written;
            try { if (u.os != null) u.os.close(); } catch (Exception ignore) { }
        }
        uploads.remove(id, u);
        if (written != u.size) {
            cleanupUpload(u, true);
            String msg = "上传不完整: 期望 " + u.size + " 字节，收到 " + written + " 字节";
            sendErr(id, msg);
            logl("上传失败 id=" + id + " dir=" + displayRel(u.relDir) + " name=" + u.finalPath.getFileName()
                + " bytes=" + written + "/" + u.size + ": 不完整（已清理 .part）");
            return;
        }
        Path done = promote(u);
        if (done == null) {
            cleanupUpload(u, true);
            sendErr(id, "保存上传文件失败");
            logl("上传失败 id=" + id + " name=" + u.finalPath.getFileName() + ": 改名失败（已清理 .part）");
            return;
        }
        JsonObject r = new JsonObject();
        r.addProperty("t", "fs_ul_done");
        r.addProperty("id", id);
        r.addProperty("ok", true);
        r.addProperty("bytes", written);
        if (!closed.get()) {
            try { out.sendText(r.toString()); } catch (Exception ignore) { }
        }
        logl("上传完成 dir=" + displayRel(u.relDir) + " name=" + done.getFileName() + " bytes=" + written);
    }

    /**
     * Moves the .part file to its final name atomically. If the previously reserved target appeared in the
     * meantime (external creation), a new " (n)" name is reserved and tried. Returns the final path or null.
     */
    private Path promote(Upload u) {
        Path target = u.finalPath;
        for (int attempt = 0; attempt < 4; attempt++) {
            try {
                try {
                    Files.move(u.part, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(u.part, target);
                }
                u.finalPath = target;
                return target;
            } catch (FileAlreadyExistsException e) {
                releaseReservation(target);
                try { target = reserveUnique(u.dir, u.safeName); }
                catch (FsError f) { return null; }
                u.finalPath = target;
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private void cancelUpload(int id) {
        Upload u = uploads.remove(id);
        if (u == null) return;
        cleanupUpload(u, false);
        logl("收到上传取消 id=" + id + " dir=" + displayRel(u.relDir) + " name=" + (u.finalPath == null ? "?" : u.finalPath.getFileName())
            + " bytes=" + u.written + "/" + u.size + "（已清理 .part）");
    }

    private void failUpload(Upload u, String msg) {
        uploads.remove(u.id, u);
        cleanupUpload(u, false);
        sendErr(u.id, "上传失败: " + msg);
        logl("上传失败 id=" + u.id + " dir=" + displayRel(u.relDir) + " name=" + (u.finalPath == null ? "?" : u.finalPath.getFileName())
            + " bytes=" + u.written + "/" + u.size + ": " + msg + "（已清理 .part）");
    }

    private void cleanupUpload(Upload u, boolean keepLog) {
        synchronized (u) {
            u.finished = true;
            try { if (u.os != null) u.os.close(); } catch (Exception ignore) { }
        }
        try { Files.deleteIfExists(u.part); } catch (Exception ignore) { }
        if (u.finalPath != null) releaseReservation(u.finalPath);
    }

    private String key(Path p) { return p.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT); }

    private void releaseReservation(Path p) {
        if (p != null) reservedUploads.remove(key(p));
    }

    /** Picks the first "name", "name (1)", ... that neither exists on disk nor is reserved by another upload. */
    private Path reserveUnique(Path dir, String safeName) throws FsError {
        for (int i = 0; i < 10000; i++) {
            String cand = FileShareCodec.numbered(safeName, i);
            Path p = dir.resolve(cand).normalize();
            if (!p.getParent().equals(dir)) throw new FsError("文件名无效");
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) continue;
            if (reservedUploads.add(key(p))) {
                if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return p;
                reservedUploads.remove(key(p));
            }
        }
        throw new FsError("无法生成唯一文件名");
    }

    private String validateUploadName(String name) throws FsError {
        if (name.length() > 200) throw new FsError("文件名过长");
        if (name.indexOf('\0') >= 0) throw new FsError("文件名无效");
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) throw new FsError("文件名不能包含路径");
        if (".".equals(name) || "..".equals(name)) throw new FsError("文件名无效");
        if (name.endsWith(".") || name.endsWith(" ")) throw new FsError("文件名不能以点或空格结尾");
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f) throw new FsError("文件名包含控制字符");
            if ("<>:\"|?*".indexOf(c) >= 0) throw new FsError("文件名包含非法字符");
        }
        if (FileShareCodec.isReservedDeviceName(name)) throw new FsError("文件名是系统保留设备名");
        return name;
    }

    // ------------------------------------------------------------------ path safety

    /** Normalizes a relative path to forward slashes without leading/trailing separators ("", "a", "a/b"). */
    static String normalizeRel(String rel) throws FsError {
        if (rel == null) return "";
        if (rel.indexOf('\0') >= 0) throw new FsError("路径无效");
        String s = rel.replace('\\', '/');
        if (s.startsWith("/")) throw new FsError("路径无效：不支持绝对路径");
        if (s.length() >= 2 && s.charAt(1) == ':' && Character.isLetter(s.charAt(0))) throw new FsError("路径无效：不支持盘符路径");
        if (s.startsWith("//")) throw new FsError("路径无效：不支持网络路径");
        StringBuilder out = new StringBuilder();
        for (String part : s.split("/")) {
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) throw new FsError("路径无效：不允许上级目录");
            checkComponent(part);
            if (out.length() > 0) out.append('/');
            out.append(part);
            if (out.length() > 4096) throw new FsError("路径过长");
        }
        String norm = out.toString();
        int depth = norm.isEmpty() ? 0 : norm.split("/").length;
        if (depth > MAX_DEPTH) throw new FsError("路径层级过深");
        return norm;
    }

    /** Validates one path component (name) for both modes: length, illegal characters, trailing dot/space, device names. */
    private static void checkComponent(String part) throws FsError {
        if (part.length() > 255) throw new FsError("路径层级无效：名称过长");
        if (part.endsWith(".") || part.endsWith(" ")) throw new FsError("路径层级无效");
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c < 0x20 || c == 0x7f || c == ':' || c == '<' || c == '>' || c == '"' || c == '|' || c == '?' || c == '*')
                throw new FsError("路径包含非法字符");
        }
        if (FileShareCodec.isReservedDeviceName(part)) throw new FsError("路径包含系统保留设备名");
    }

    /** Resolves an already-normalized relative path lexically under the real root (no symlink resolution yet). */
    private Path resolveInside(Path rootReal, String relNorm) throws FsError {
        Path cur = rootReal;
        if (relNorm != null && !relNorm.isEmpty()) {
            for (String part : relNorm.split("/")) {
                cur = cur.resolve(part);
            }
        }
        cur = cur.normalize();
        if (!cur.startsWith(rootReal)) throw new FsError("路径越出共享目录");
        return cur;
    }

    /** Resolves symlinks/junctions for an existing target and verifies it stays inside the shared root. */
    private Path realInside(Path rootReal, Path lex) throws IOException, FsError {
        Path real = lex.toRealPath();
        if (!real.startsWith(rootReal)) throw new FsError("路径越出共享目录");
        if (isDevicePath(real)) throw new FsError("不允许访问特殊设备");
        return real;
    }

    // ---- whole-machine mode paths (drive-qualified, e.g. "C:" / "C:/Users/xk/Desktop"; empty = drive list) ----

    /**
     * Parses a whole-machine path. The first segment must be a drive letter ("C:") or a drive-list entry name such as
     * "本地磁盘 (C:)" (the 1.4.5 phone client joins the entry name, so the alias keeps it working without an update).
     * The remaining segments are validated like restricted-mode components; "..", UNC ("//server/share") and
     * non-drive absolute paths are rejected. Only local fixed/removable drives are accepted.
     */
    private WholePath parseWhole(String raw) throws FsError {
        if (raw == null) throw new FsError("路径无效");
        if (raw.indexOf('\0') >= 0) throw new FsError("路径无效");
        String s = raw.replace('\\', '/');
        if (s.isEmpty()) throw new FsError("路径无效");
        if (s.startsWith("//")) throw new FsError("路径无效：不支持网络/UNC 路径");
        if (s.startsWith("/")) throw new FsError("路径无效：请使用盘符路径（如 C:/）");
        String[] parts = s.split("/");
        char drive = driveLetterOf(parts[0]);
        if (drive == 0) throw new FsError("路径无效：需要盘符路径（如 C:/）");
        Path driveRoot = allowedDriveRoot(drive);
        Path cur = driveRoot;
        StringBuilder out = new StringBuilder();
        out.append(drive).append(':');
        int depth = 1;
        for (int i = 1; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) throw new FsError("路径无效：不允许上级目录");
            checkComponent(part);
            depth++;
            if (depth > MAX_DEPTH) throw new FsError("路径层级过深");
            cur = cur.resolve(part);
            out.append('/').append(part);
            if (out.length() > 4096) throw new FsError("路径过长");
        }
        Path lex = cur.normalize();
        if (!lex.startsWith(driveRoot)) throw new FsError("路径越出磁盘根目录");
        String outPath = out.toString();
        return new WholePath(drive, driveRoot, lex, outPath, parentOfWhole(outPath));
    }

    /** Drive letter of "C:" (2 chars) or of a drive-list entry name like "本地磁盘 (C:)"/"系统 (C:)"; 0 if none. */
    private static char driveLetterOf(String seg) {
        if (seg == null) return 0;
        int n = seg.length();
        if (n == 2 && seg.charAt(1) == ':' && isAsciiLetter(seg.charAt(0))) {
            return Character.toUpperCase(seg.charAt(0));
        }
        if (n >= 6 && seg.charAt(n - 1) == ')' && seg.charAt(n - 2) == ':' && isAsciiLetter(seg.charAt(n - 3))
            && seg.charAt(n - 4) == '(' && seg.charAt(n - 5) == ' ') {
            return Character.toUpperCase(seg.charAt(n - 3));
        }
        return 0;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    /** Returns the real root of an allowed local drive; rejects missing, network, CD-ROM and RAM disks. */
    private static Path allowedDriveRoot(char drive) throws FsError {
        char d = Character.toUpperCase(drive);
        String letter = String.valueOf(d);
        String root = letter + ":\\";
        int type = driveType(root);
        if (type == 0 || type == 1) throw new FsError("磁盘不存在: " + letter + ":");
        if (type != DRIVE_FIXED && type != DRIVE_REMOVABLE) {
            throw new FsError("仅支持本机固定磁盘/可移动磁盘，已拒绝: " + letter + ":");
        }
        Path p = Paths.get(root);
        if (!Files.isDirectory(p)) throw new FsError("磁盘不可用: " + letter + ":");
        try { return p.toRealPath(); } catch (Exception e) { throw new FsError("磁盘不可用: " + letter + ":"); }
    }

    /** Windows drive type for "X:\\" (2 = removable, 3 = fixed, 4 = remote, 5 = CD-ROM, ...); -1 when unavailable. */
    static int driveType(String rootPath) {
        if (K32 == null) return -1;
        try {
            Function f = K32.getFunction("GetDriveTypeW");
            return f.invokeInt(new Object[] { new WString(rootPath) });
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Local fixed/removable drives as drive-list entries. {@code name} is the navigable protocol path segment
     * ("C:", "D:", ...): the phone 1.4.5 client joins currentPath + entry.name, so it can enter the drive as-is.
     */
    private List<DriveEntry> listDrives() {
        List<DriveEntry> out = new ArrayList<>();
        File[] roots = File.listRoots();
        if (roots == null) return out;
        for (File r : roots) {
            String p = r.getPath();
            if (p == null || p.length() < 2 || p.charAt(1) != ':' || !isAsciiLetter(p.charAt(0))) continue;
            char letter = Character.toUpperCase(p.charAt(0));
            String root = letter + ":\\";
            int type = driveType(root);
            if (type != DRIVE_FIXED && type != DRIVE_REMOVABLE) continue; // skip network/CD-ROM/RAM disks
            boolean ready;
            try { ready = r.isDirectory(); } catch (Throwable t) { ready = false; }
            if (!ready) continue;
            out.add(new DriveEntry(letter + ":", letter));
        }
        out.sort((a, b) -> Character.compare(a.letter, b.letter));
        return out;
    }

    /** Resolves symlinks/junctions and verifies the result still lies on the selected local drive (no UNC/network). */
    private Path wholeReal(WholePath wp, Path lex) throws IOException, FsError {
        Path real = lex.toRealPath();
        if (isDevicePath(real)) throw new FsError("不允许访问特殊设备");
        if (real.toString().startsWith("\\\\")) throw new FsError("不支持网络/UNC 路径");
        if (!real.startsWith(wp.driveRoot)) throw new FsError("路径越出所选磁盘或指向不支持的位置");
        return real;
    }

    /** Parent of a whole-machine protocol path: "C:" -> "" (drive list), "C:/Users" -> "C:". */
    private static String parentOfWhole(String outPath) {
        int idx = outPath.lastIndexOf('/');
        return idx < 0 ? "" : outPath.substring(0, idx);
    }

    private static boolean isDevicePath(Path p) {
        String s = p.toString();
        return s.startsWith("\\\\.\\") || s.startsWith("\\\\?\\GLOBALROOT") || s.startsWith("\\Device\\");
    }

    /** Real path of the restricted folder. Only called in restricted mode; empty root means whole-machine mode. */
    private Path rootReal() throws FsError {
        String s = configuredRoot();
        if (s.isEmpty()) throw new FsError("未设置受限共享文件夹");
        Path raw;
        try { raw = Paths.get(s.trim()).toAbsolutePath().normalize(); }
        catch (Exception e) { throw new FsError("共享文件夹路径无效"); }
        try {
            if (isDevicePath(raw) || !Files.isDirectory(raw)) throw new FsError("共享文件夹不存在或不可用");
            Path real = raw.toRealPath();
            if (!Files.isDirectory(real) || isDevicePath(real)) throw new FsError("共享文件夹不存在或不可用");
            return real;
        } catch (FsError e) {
            throw e;
        } catch (Exception e) {
            throw new FsError("共享文件夹不存在或不可用");
        }
    }

    private static String displayName(Path root) {
        Path name = root.getFileName();
        return name == null || name.toString().isEmpty() ? root.toString() : name.toString();
    }

    private static String displayRel(String rel) { return rel == null || rel.isEmpty() ? "/" : rel; }

    static String parentOf(String relNorm) {
        int idx = relNorm.lastIndexOf('/');
        return idx < 0 ? "" : relNorm.substring(0, idx);
    }

    private static String str(JsonObject m, String key) {
        try {
            return m.has(key) && !m.get(key).isJsonNull() && m.get(key).isJsonPrimitive() ? m.get(key).getAsString() : "";
        } catch (Exception e) { return ""; }
    }

    private static long num(JsonObject m, String key, long def) {
        try {
            return m.has(key) && !m.get(key).isJsonNull() && m.get(key).isJsonPrimitive() ? m.get(key).getAsLong() : def;
        } catch (Exception e) { return def; }
    }

    // ------------------------------------------------------------------ test hooks / lifecycle

    int activeDownloadsForTest() { return downloads.size(); }
    int activeUploadsForTest() { return uploads.size(); }
    boolean isClosedForTest() { return closed.get(); }

    /** Ends the session: stops download senders and removes every unfinished .part file. */
    void close() {
        if (!closed.compareAndSet(false, true)) return;
        int cleaned = 0;
        int dlCount = downloads.size();
        for (Download d : new ArrayList<>(downloads.values())) {
            d.cancelled = true;
            downloads.remove(d.id, d);
            logl("下载中止（会话结束）path=" + displayRel(d.rel));
        }
        for (Upload u : new ArrayList<>(uploads.values())) {
            uploads.remove(u.id, u);
            synchronized (u) {
                u.finished = true;
                try { if (u.os != null) u.os.close(); } catch (Exception ignore) { }
            }
            try { if (Files.deleteIfExists(u.part)) cleaned++; } catch (Exception ignore) { }
            releaseReservation(u.finalPath);
        }
        reservedUploads.clear();
        int dl = dlCount;
        try { dlPool.shutdownNow(); } catch (Exception ignore) { }
        if (enabledAtStart || cleaned > 0 || dl > 0) {
            logl("共享关闭（清理未完成上传 " + cleaned + " 个 .part，取消下载 " + dl + " 个）");
        }
    }
}
