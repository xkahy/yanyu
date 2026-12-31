package com.xk.remote;

import javax.imageio.ImageIO;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.ListSelectionModel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import javax.swing.border.EmptyBorder;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Window;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Non-modal file-transfer window opened from the session toolbar 「文件」 button.
 * Browses the host (whole machine by default: drive list / absolute "C:/..." paths; or the restricted shared
 * folder), downloads files into &lt;Downloads&gt;\依宇远程\, uploads a chosen local file into the current directory,
 * and previews images/text in-panel via the same fs_dl protocol (bytes stay in memory, no download copy).
 * UI callbacks arrive from the DataChannel thread and are marshalled to the EDT here.
 */
final class FileSharePanel extends JDialog {
    private static final String[] COLS = { "名称", "大小", "修改时间", "类型" };
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** Image previews are allowed up to 10 MB; larger files ask the user to download instead. */
    static final long IMAGE_PREVIEW_MAX = 10L * 1024 * 1024;
    /** Text previews keep the first 256 KB (the stream is cancelled on the host once enough bytes arrived). */
    static final long TEXT_PREVIEW_BYTES = 256L * 1024;
    /** Files without a known extension are sniffed as text only when they are reasonably small. */
    static final long TEXT_SNIFF_MAX = 2L * 1024 * 1024;
    static final String MSG_UNSUPPORTED = "不支持在线预览，请下载后用系统应用打开";
    static final String MSG_TOO_LARGE = "文件较大，请下载后查看";

    enum PreviewKind { IMAGE, TEXT, MEDIA, UNSUPPORTED }

    private static final Set<String> IMAGE_EXT = new HashSet<>(Arrays.asList(
        "jpg", "jpeg", "png", "gif", "webp", "bmp"));
    /** Video/audio: fetched into the temp preview cache and opened with the system default player. */
    private static final Set<String> MEDIA_EXT = new HashSet<>(Arrays.asList(
        "mp4", "mkv", "mov", "webm", "avi", "wmv", "flv", "m4v", "mpg", "mpeg", "ts", "3gp", "ogv",
        "mp3", "m4a", "wav", "flac", "aac", "ogg", "wma", "opus"));
    /** Text-like extensions: shown raw in a read-only monospace view (first 256 KB). */
    private static final Set<String> TEXT_EXT = new HashSet<>(Arrays.asList(
        "txt", "log", "json", "xml", "md", "ini", "csv", "yml", "yaml", "sql", "conf", "cfg", "properties",
        "bat", "cmd", "ps1", "sh", "js", "mjs", "cjs", "ts", "css", "html", "htm", "java", "kt", "c", "cpp", "cc",
        "h", "hpp", "cs", "go", "rs", "py", "rb", "php", "toml", "env", "reg", "srt", "vtt", "gitignore",
        "editorconfig", "gradle", "makefile", "dockerfile"));
    /** Known binary/container types that are never loaded for preview. */
    private static final Set<String> BINARY_EXT = new HashSet<>(Arrays.asList(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "zip", "rar", "7z", "gz", "tgz", "tar", "bz2", "xz",
        "zst", "exe", "dll", "msi", "cab", "iso", "img", "bin", "dat", "db", "sqlite", "sqlite3",
        "apk", "jar", "class", "war", "ttf", "otf", "woff", "woff2", "psd", "ai", "epub", "mobi", "dmg", "sys",
        "lnk", "ico", "cur"));

    private final UiApp app;
    private final FileShareController fc;

    private final JLabel pathLabel = new JLabel("共享根目录");
    private final JLabel statusLabel = new JLabel("正在连接共享文件夹…");
    private final JProgressBar progress = new JProgressBar(0, 1000);
    private final DefaultTableModel model = new DefaultTableModel(COLS, 0) {
        @Override public boolean isCellEditable(int row, int column) { return false; }
    };
    private final JTable table = new JTable(model);
    private final Ui.FlatButton upBtn, refreshBtn, downloadBtn, uploadBtn, previewBtn, cancelBtn;

    // ---- in-panel preview card (replaces the table while open)
    private final CardLayout centerCards = new CardLayout();
    private final JPanel centerCardsPanel = new JPanel(centerCards);
    private final JPanel previewPanel = new JPanel(new BorderLayout(0, 6));
    private final JPanel previewBody = new JPanel(new BorderLayout());
    private final JLabel previewTitle = new JLabel("");
    private final JLabel previewInfo = new JLabel("");
    private final JLabel previewMessage = new JLabel("", SwingConstants.CENTER);
    private final JTextArea previewText = new JTextArea();
    private final ImagePreview imagePreview = new ImagePreview();
    private JScrollPane previewScroll;
    private Ui.FlatButton pvZoomOut, pvZoomIn, pvFit, pvDownload, pvClose;
    private PreviewKind previewKind = null;
    private FileShareController.Entry previewEntry = null;
    private String previewName = "";
    private long previewFullSize = 0, previewImageBytes = 0;
    private boolean activePreview = false;
    private boolean previewOpen = false;
    private String previewMessageShown = "";
    /** Loopback streaming URL of the current media preview ("" for none); stopped on preview close / disconnect. */
    private String mediaStreamUrl = "";

    /**
     * Opens the localhost streaming URL (video/audio playback is streamed live from the host via fs_dl offset+Range;
     * nothing is pre-downloaded). Replaceable in ui-smoke so no browser/player is launched there.
     */
    interface MediaOpener { void open(String url) throws Exception; }

    private static volatile MediaOpener mediaOpener = FileSharePanel::openWithSystem;

    static void setMediaOpenerForTest(MediaOpener o) {
        mediaOpener = o == null ? FileSharePanel::openWithSystem : o;
    }

    static void openWithSystem(String target) throws Exception {
        if (target == null || target.trim().isEmpty()) throw new java.io.IOException("没有可用的流地址");
        try {
            java.net.URI uri = java.net.URI.create(target);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop d = java.awt.Desktop.getDesktop();
                if (("http".equals(scheme) || "https".equals(scheme)) && d.isSupported(java.awt.Desktop.Action.BROWSE)) {
                    d.browse(uri);
                    return;
                }
                File f = new File(target);
                if (("file".equals(scheme) || scheme.isEmpty()) && f.isFile() && d.isSupported(java.awt.Desktop.Action.OPEN)) {
                    d.open(f);
                    return;
                }
            }
        } catch (Throwable ignore) { }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        ProcessBuilder pb;
        if (os.contains("win")) pb = new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", target);
        else if (os.contains("mac")) pb = new ProcessBuilder("open", target);
        else pb = new ProcessBuilder("xdg-open", target);
        pb.redirectErrorStream(true).start();
    }

    private List<FileShareController.Entry> entries = new ArrayList<>();
    private String rootName = "";
    /** True when fs_info.root is the whole-machine marker: root level = drive list, paths look like C:/Users/... */
    private boolean wholeMachine = false;
    private String currentPath = "";
    private String currentParent = null;
    private int listId = -1;
    private int activeId = -1;
    private boolean activeUpload = false;
    private boolean infoOk = false;
    private boolean closing = false;
    private String note = "";
    private Timer infoTimeout;
    /** Device-list fileOnly window: title "<device> · 文件", fs_info is only requested once the DataChannel is ready. */
    private boolean infoStarted = false;
    private String deviceName = "";
    /** Called on the EDT after the window has been closed (used by UiApp to disconnect the file-only connection). */
    private Runnable onClosed;

    private final FileShareController.Listener listener = new FileShareController.Listener() {
        @Override public void onInfo(String root, boolean enabled, String error) {
            ui(() -> handleInfo(root, enabled, error));
        }
        @Override public void onList(int id, String path, String parent, List<FileShareController.Entry> list) {
            ui(() -> handleList(id, path, parent, list));
        }
        @Override public void onProgress(int id, boolean upload, String name, long done, long total) {
            ui(() -> handleProgress(id, upload, name, done, total));
        }
        @Override public void onDownloadDone(int id, String name, long bytes, File savedTo) {
            ui(() -> handleDownloadDone(id, name, bytes, savedTo));
        }
        @Override public void onUploadDone(int id, String name, long bytes) {
            ui(() -> handleUploadDone(id, name, bytes));
        }
        @Override public void onPreviewReady(int id, String name, byte[] data, long fullSize, boolean truncated) {
            ui(() -> handlePreviewReady(id, name, data, fullSize, truncated));
        }
        @Override public void onCancelled(int id, String name) {
            ui(() -> handleCancelled(id, name));
        }
        @Override public void onFailed(int id, String msg) {
            ui(() -> handleFailed(id, msg));
        }
    };

    /** Session-embedded file window (legacy in-session use). */
    FileSharePanel(Window owner, UiApp app, FileShareController fc) {
        this(owner, app, fc, null, true);
    }

    /**
     * @param deviceName when non-null the title becomes "&lt;deviceName&gt; · 文件" (device-list file-only connection)
     * @param autoInfo   true = request fs_info immediately (in-session); false = wait for {@link #fileConnectionReady()}
     */
    FileSharePanel(Window owner, UiApp app, FileShareController fc, String deviceName, boolean autoInfo) {
        super(owner, "文件互传", ModalityType.MODELESS);
        this.app = app;
        this.fc = fc;
        this.deviceName = deviceName == null ? "" : deviceName.trim();
        if (!this.deviceName.isEmpty()) setTitle(this.deviceName + " · 文件");
        setName("fileSharePanel");
        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        setMinimumSize(new Dimension(540, 360));
        setSize(800, 520);
        setLocationRelativeTo(owner);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { closePanel(); }
        });

        JPanel content = new JPanel(new BorderLayout());
        content.setBackground(Theme.BG);
        content.setBorder(new EmptyBorder(10, 12, 10, 12));
        setContentPane(content);

        // ---- top: current path + actions (WrapLayout so the bar reflows when the dialog gets narrow)
        pathLabel.setName("fileSharePath");
        pathLabel.setFont(Theme.bold(12.5f));
        pathLabel.setForeground(Theme.INK);
        pathLabel.setPreferredSize(new Dimension(300, 28));
        upBtn = barButton("上一级", "fileShareUp", "home");
        refreshBtn = barButton("刷新", "fileShareRefresh", "refresh");
        downloadBtn = barButton("下载", "fileShareDownload", "arrowRight");
        previewBtn = barButton("预览", "fileSharePreview", "eye");
        uploadBtn = barButton("上传到此处", "fileShareUpload", "plus");
        upBtn.setToolTipText("返回上一级目录");
        refreshBtn.setToolTipText("重新读取当前目录");
        downloadBtn.setToolTipText("下载选中的文件到 下载\\依宇远程\\");
        previewBtn.setToolTipText("在线预览：图片 ≤10MB、文本前 256KB；音视频缓存到临时目录并用系统播放器打开；其它类型提示下载");
        uploadBtn.setToolTipText("选择本机文件并上传到当前目录");
        upBtn.addActionListener(e -> { if (currentParent != null) navigate(currentParent); });
        refreshBtn.addActionListener(e -> navigate(currentPath));
        downloadBtn.addActionListener(e -> downloadSelected());
        previewBtn.addActionListener(e -> previewSelected());
        uploadBtn.addActionListener(e -> chooseAndUpload());

        JPanel bar = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 4));
        bar.setOpaque(false);
        bar.add(pathLabel);
        bar.add(upBtn);
        bar.add(refreshBtn);
        bar.add(downloadBtn);
        bar.add(previewBtn);
        bar.add(uploadBtn);
        content.add(bar, BorderLayout.NORTH);

        // ---- center: directory listing card + in-panel preview card
        table.setName("fileShareTable");
        table.setFont(Theme.ui(12f));
        table.setRowHeight(26);
        table.setShowGrid(false);
        table.setIntercellSpacing(new Dimension(0, 0));
        table.setFillsViewportHeight(true);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN);
        table.getTableHeader().setReorderingAllowed(false);
        table.getTableHeader().setFont(Theme.bold(11.5f));
        table.getTableHeader().setBackground(new Color(0xF3F4FB));
        table.getTableHeader().setForeground(Theme.INK2);
        table.getColumnModel().getColumn(0).setPreferredWidth(230);
        table.getColumnModel().getColumn(1).setPreferredWidth(80);
        table.getColumnModel().getColumn(2).setPreferredWidth(130);
        table.getColumnModel().getColumn(3).setPreferredWidth(60);
        DefaultTableCellRenderer right = new DefaultTableCellRenderer();
        right.setHorizontalAlignment(SwingConstants.RIGHT);
        table.getColumnModel().getColumn(1).setCellRenderer(right);
        DefaultTableCellRenderer center = new DefaultTableCellRenderer();
        center.setHorizontalAlignment(SwingConstants.CENTER);
        table.getColumnModel().getColumn(3).setCellRenderer(center);
        table.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) updateActionButtons(); });
        table.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() != 2 || table.getSelectedRow() < 0) return;
                FileShareController.Entry en = entryAt(table.getSelectedRow());
                if (en == null) return;
                if (en.dir) navigate(join(currentPath, en.name));
                else startPreview(en); // double-click file = preview (unsupported types show the download hint)
            }
        });
        JScrollPane scroll = new JScrollPane(table);
        scroll.setBorder(BorderFactory.createLineBorder(Theme.LINE2));
        scroll.getViewport().setBackground(Color.WHITE);

        centerCardsPanel.setOpaque(false);
        centerCardsPanel.add(scroll, "list");
        centerCardsPanel.add(buildPreviewPanel(), "preview");
        content.add(centerCardsPanel, BorderLayout.CENTER);

        // ---- bottom: status + cancel + progress
        statusLabel.setName("fileShareStatus");
        statusLabel.setFont(Theme.ui(11.5f));
        statusLabel.setForeground(Theme.INK2);
        cancelBtn = new Ui.FlatButton("取消", Ui.BtnStyle.DANGER, IconFactory.icon("disconnect", 13, Theme.RED), false)
            .font(11f).padding(10, 6).radius(10).noFocus();
        cancelBtn.setName("fileShareCancel");
        cancelBtn.setEnabled(false);
        cancelBtn.addActionListener(e -> {
            int id = activeId;
            if (id >= 0) {
                cancelBtn.setEnabled(false);
                setStatus(activePreview ? "正在取消预览…" : "正在取消…");
                fc.cancel(id);
            }
        });
        JPanel statusRow = new JPanel(new BorderLayout(8, 0));
        statusRow.setOpaque(false);
        statusRow.add(statusLabel, BorderLayout.CENTER);
        statusRow.add(cancelBtn, BorderLayout.EAST);
        progress.setName("fileShareProgress");
        progress.setStringPainted(false);
        progress.setBorderPainted(false);
        progress.setForeground(Theme.PURPLE);
        progress.setBackground(Theme.LINE);
        progress.setPreferredSize(new Dimension(100, 8));
        JPanel bottom = new JPanel(new BorderLayout(0, 6));
        bottom.setOpaque(false);
        bottom.setBorder(new EmptyBorder(8, 0, 0, 0));
        bottom.add(statusRow, BorderLayout.NORTH);
        bottom.add(progress, BorderLayout.SOUTH);
        content.add(bottom, BorderLayout.SOUTH);

        updateActionButtons();
        applyPathText();

        fc.setListener(listener);
        // Old hosts silently ignore fs_info: tell the user instead of leaving "正在连接…" forever.
        infoTimeout = new Timer(5000, e -> {
            if (!closing && infoStarted && !infoOk && activeId < 0) {
                setStatus("对方未响应（可能未开启文件共享或版本较旧）");
            }
        });
        infoTimeout.setRepeats(false);
        if (autoInfo) beginInfoRequest();
        else showFileConnectingState();
    }

    /** Requests fs_info once (in-session immediately; file-only when the DataChannel is ready). */
    private void beginInfoRequest() {
        if (infoStarted || closing) return;
        infoStarted = true;
        if (!infoOk) {
            setStatus(deviceName.isEmpty() ? "正在读取共享信息…" : "正在连接 " + deviceName + "（仅文件传输，不传输远程画面）…");
        }
        fc.requestInfo();
        try { infoTimeout.restart(); } catch (Exception ignore) { }
    }

    private void showFileConnectingState() {
        infoOk = false;
        setStatus("正在连接 " + deviceName + "（仅文件传输，不传输远程画面）…");
        updateActionButtons();
    }

    /** EDT: the file-only DataChannel is ready — start loading the shared drives/folders. */
    void fileConnectionReady() {
        if (!SwingUtilities.isEventDispatchThread()) { SwingUtilities.invokeLater(this::fileConnectionReady); return; }
        if (closing || infoStarted) return;
        beginInfoRequest();
    }

    /** EDT: the file-only connection failed/ended before the user closed the window — show the reason, keep the window. */
    void fileConnectionFailed(String msg) {
        if (!SwingUtilities.isEventDispatchThread()) { SwingUtilities.invokeLater(() -> fileConnectionFailed(msg)); return; }
        if (closing) return;
        infoOk = false;
        try { if (infoTimeout != null) infoTimeout.stop(); } catch (Exception ignore) { }
        String reason = msg == null || msg.trim().isEmpty() ? "连接已断开" : msg.trim();
        String text = "文件连接失败：" + reason;
        setStatus(text);
        updateActionButtons();
        showPreviewMessage(deviceName.isEmpty() ? "文件连接" : deviceName, text, false);
    }

    /** Registers a callback invoked on the EDT after the window closes (file-only: UiApp disconnects the session). */
    void setOnClosed(Runnable r) { this.onClosed = r; }

    /** Device name shown in the title ("" for legacy in-session use). */
    String deviceNameForTest() { return deviceName; }

    private Ui.FlatButton barButton(String text, String name, String icon) {
        Ui.FlatButton b = new Ui.FlatButton(text, Ui.BtnStyle.SOFT, IconFactory.icon(icon, 13, new Color(0x4F58E5)), false)
            .font(11f).padding(10, 6).radius(10).noFocus();
        b.setName(name);
        return b;
    }

    private Ui.FlatButton plainButton(String text, String name) {
        Ui.FlatButton b = new Ui.FlatButton(text, Ui.BtnStyle.SOFT, null, false).font(11f).padding(9, 5).radius(9).noFocus();
        b.setName(name);
        return b;
    }

    /** Builds the preview card: header (title/info + zoom/download/close) and a swappable body. */
    private JPanel buildPreviewPanel() {
        previewPanel.setOpaque(false);
        previewPanel.setName("fileSharePreview");
        previewPanel.setBorder(BorderFactory.createLineBorder(Theme.LINE2));

        previewTitle.setName("previewTitle");
        previewTitle.setFont(Theme.bold(12.5f));
        previewTitle.setForeground(Theme.INK);
        previewInfo.setName("previewInfo");
        previewInfo.setFont(Theme.ui(10.5f));
        previewInfo.setForeground(Theme.MUTED);
        JPanel titles = new JPanel();
        titles.setOpaque(false);
        titles.setLayout(new BoxLayout(titles, BoxLayout.Y_AXIS));
        previewTitle.setAlignmentX(LEFT_ALIGNMENT);
        previewInfo.setAlignmentX(LEFT_ALIGNMENT);
        titles.add(previewTitle);
        titles.add(Box.createVerticalStrut(2));
        titles.add(previewInfo);

        pvZoomOut = plainButton("缩小", "previewZoomOut");
        pvZoomIn = plainButton("放大", "previewZoomIn");
        pvFit = plainButton("适应窗口", "previewFit");
        pvDownload = plainButton("下载", "previewDownload");
        pvClose = plainButton("关闭", "previewClose");
        pvZoomOut.addActionListener(e -> imagePreview.zoomBy(1 / 1.25));
        pvZoomIn.addActionListener(e -> imagePreview.zoomBy(1.25));
        pvFit.addActionListener(e -> imagePreview.fitToWindow());
        pvDownload.addActionListener(e -> {
            FileShareController.Entry en = previewEntry;
            if (en == null || activeId >= 0) return;
            closePreview();
            downloadEntry(en);
        });
        pvClose.addActionListener(e -> closePreview());
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        btns.setOpaque(false);
        btns.add(pvZoomOut);
        btns.add(pvZoomIn);
        btns.add(pvFit);
        btns.add(pvDownload);
        btns.add(pvClose);

        JPanel head = new JPanel(new BorderLayout(8, 0));
        head.setOpaque(false);
        head.setBorder(new EmptyBorder(6, 8, 4, 8));
        head.add(titles, BorderLayout.CENTER);
        head.add(btns, BorderLayout.EAST);

        previewText.setName("previewText");
        previewText.setEditable(false);
        previewText.setFont(Theme.mono(12f));
        previewText.setForeground(Theme.INK);
        previewText.setBackground(Color.WHITE);
        previewText.setLineWrap(false);
        previewText.setTabSize(4);
        previewText.setBorder(new EmptyBorder(8, 10, 8, 10));
        previewScroll = new JScrollPane(previewText);
        previewScroll.setBorder(null);
        previewScroll.getVerticalScrollBar().setUnitIncrement(18);

        imagePreview.setName("previewImage");

        previewMessage.setName("previewMessage");
        previewMessage.setFont(Theme.ui(12.5f));
        previewMessage.setForeground(Theme.INK2);
        previewMessage.setBorder(new EmptyBorder(16, 16, 16, 16));

        previewBody.setOpaque(false);
        previewPanel.add(head, BorderLayout.NORTH);
        previewPanel.add(previewBody, BorderLayout.CENTER);
        return previewPanel;
    }

    // ------------------------------------------------------------------ lifecycle

    /** Closes the window, cancels an active transfer and detaches from the controller. */
    void closePanel() {
        if (!SwingUtilities.isEventDispatchThread()) { SwingUtilities.invokeLater(this::closePanel); return; }
        if (closing) return;
        closing = true;
        try { if (infoTimeout != null) infoTimeout.stop(); } catch (Exception ignore) { }
        int id = activeId;
        activeId = -1;
        activePreview = false;
        if (id >= 0) { try { fc.cancel(id); } catch (Exception ignore) { } }
        fc.clearListener(listener);
        clearPreviewView();
        try { setVisible(false); } catch (Exception ignore) { }
        dispose();
        try { app.log("文件共享: 文件面板已关闭"); } catch (Exception ignore) { }
        Runnable cb = onClosed;
        onClosed = null;
        if (cb != null) { try { cb.run(); } catch (Exception ignore) { } }
    }

    /** Runs UI updates only while the dialog is still alive. */
    private void ui(Runnable r) {
        SwingUtilities.invokeLater(() -> {
            if (closing || !isDisplayable()) return;
            try { r.run(); } catch (Exception ignore) { }
        });
    }

    // ------------------------------------------------------------------ controller events (EDT)

    private void handleInfo(String root, boolean enabled, String error) {
        if (error != null) {
            infoOk = false;
            setStatus("共享文件夹不可用：" + error);
            updateActionButtons();
            return;
        }
        infoOk = true;
        rootName = root == null ? "" : root;
        wholeMachine = FileShareCodec.isWholeMachineRootName(rootName);
        currentPath = "";
        currentParent = null;
        if (previewOpen) clearPreviewView();
        applyPathText();
        setStatus(wholeMachine ? "已连接：可浏览整台电脑（所有磁盘）" : "已连接共享文件夹：" + rootName);
        navigate("");
    }

    private void handleList(int id, String path, String parent, List<FileShareController.Entry> list) {
        if (id != listId) return;
        listId = -1;
        // Navigating while a finished preview is open returns to the list (loading previews keep the overlay).
        if (previewOpen && !activePreview) clearPreviewView();
        currentPath = path == null ? "" : path;
        currentParent = parent;
        entries = list == null ? new ArrayList<>() : new ArrayList<>(list);
        final boolean atDriveList = wholeMachine && currentPath.isEmpty();
        model.setRowCount(0);
        for (FileShareController.Entry e : entries) {
            String type = e.dir ? (atDriveList ? "磁盘" : "文件夹") : "文件";
            model.addRow(new Object[] { e.name, e.dir ? "—" : fmtSize(e.size), fmtTime(e.mtime), type });
        }
        table.clearSelection();
        applyPathText();
        String s = "共 " + entries.size() + " 项 · " + (atDriveList ? "双击磁盘进入" : "双击文件夹进入") + "，双击文件预览";
        if (!note.isEmpty()) { s = note + " · " + s; note = ""; }
        setStatus(s);
        updateActionButtons();
    }

    private void handleProgress(int id, boolean upload, String name, long done, long total) {
        if (id != activeId) return;
        activeUpload = upload;
        if (total > 0) {
            progress.setIndeterminate(false);
            progress.setValue((int) Math.max(0, Math.min(1000, done * 1000L / total)));
        } else {
            progress.setIndeterminate(true);
        }
        int pct = total > 0 ? (int) Math.max(0, Math.min(100, done * 100L / total)) : 0;
        if (activePreview) {
            boolean media = previewKind == PreviewKind.MEDIA;
            String info = (media ? "正在缓存媒体到临时目录… " : "正在加载预览… ")
                + fmtBytes(done) + " / " + fmtBytes(total) + " 字节 (" + pct + "%)";
            previewInfo.setText(info);
            previewInfo.setToolTipText(info);
            setStatus((media ? "正在缓存媒体 " : "正在加载预览 ") + previewName + " · "
                + fmtBytes(done) + " / " + fmtBytes(total) + " 字节");
            return;
        }
        setStatus((upload ? "上传 " : "下载 ") + name + " · 已传 " + fmtBytes(done) + " / " + fmtBytes(total)
            + " 字节 (" + pct + "%)");
    }

    private void handleDownloadDone(int id, String name, long bytes, File savedTo) {
        if (id != activeId) return;
        finishActive();
        progress.setIndeterminate(false);
        progress.setValue(1000);
        String path = savedTo == null ? "" : savedTo.getAbsolutePath();
        setStatus("下载完成：已保存到 " + path + "（" + fmtBytes(bytes) + " 字节）");
        app.log("文件共享: 下载完成 " + name + " -> " + path + " (" + bytes + " 字节)");
    }

    private void handleUploadDone(int id, String name, long bytes) {
        if (id != activeId) return;
        finishActive();
        progress.setIndeterminate(false);
        progress.setValue(1000);
        note = "上传完成：" + name + "（" + fmtBytes(bytes) + " 字节）";
        app.log("文件共享: 上传完成 " + name + " (" + bytes + " 字节)");
        navigate(currentPath);
    }

    /** Preview bytes arrived in memory (no download copy): image -> image view, text -> monospace text view. */
    private void handlePreviewReady(int id, String name, byte[] data, long fullSize, boolean truncated) {
        if (id != activeId) return;
        final boolean wasText = previewKind == PreviewKind.TEXT;
        final String pname = previewName;
        activePreview = false;
        finishActive();
        progress.setIndeterminate(false);
        progress.setValue(1000);
        if (data == null) data = new byte[0];
        previewFullSize = fullSize > 0 ? fullSize : data.length;

        if (wasText) {
            boolean sniff = !TEXT_EXT.contains(extensionOf(pname));
            if (sniff && !looksLikeText(data)) {
                showPreviewMessage(pname, MSG_UNSUPPORTED, true);
                setStatus("不支持在线预览：" + pname);
                return;
            }
            DecodedText dt = decodeText(data);
            previewTitle.setText(pname);
            String kb = String.valueOf((data.length + 1023) / 1024);
            String info = (truncated ? "已显示前 " + kb + " KB" : "已显示全部（" + kb + " KB）")
                + " · " + dt.charset + (truncated ? " · 原文件 " + fmtSize(previewFullSize) : "");
            previewInfo.setText(info);
            previewInfo.setToolTipText(info);
            previewText.setText(dt.text);
            previewText.setCaretPosition(0);
            previewScroll.getVerticalScrollBar().setValue(0);
            previewScroll.getHorizontalScrollBar().setValue(0);
            pvZoomOut.setVisible(false);
            pvZoomIn.setVisible(false);
            pvFit.setVisible(false);
            pvDownload.setVisible(true);
            pvClose.setVisible(true);
            pvClose.setText("关闭");
            previewMessageShown = "";
            setPreviewBody(previewScroll);
            showPreviewCard();
            setStatus("预览：" + pname + " · " + info);
            return;
        }

        BufferedImage img = null;
        try { img = ImageIO.read(new ByteArrayInputStream(data)); } catch (Throwable ignore) { }
        if (img == null) {
            // e.g. WebP without an ImageIO plugin: fall back to the "download and open" hint.
            showPreviewMessage(pname, MSG_UNSUPPORTED, true);
            setStatus("图片无法解码，请下载后用系统应用打开：" + pname);
            return;
        }
        previewImageBytes = data.length;
        imagePreview.setImage(img);
        previewTitle.setText(pname);
        pvZoomOut.setVisible(true);
        pvZoomIn.setVisible(true);
        pvFit.setVisible(true);
        pvDownload.setVisible(true);
        pvClose.setVisible(true);
        pvClose.setText("关闭");
        previewMessageShown = "";
        updateImageInfo();
        setPreviewBody(imagePreview);
        showPreviewCard();
        setStatus("预览：" + pname + " · " + img.getWidth() + "×" + img.getHeight());
    }

    /**
     * Video/audio: get a loopback streaming URL from FileShareController (live fs_dl with offset + HTTP Range,
     * nothing pre-downloaded, no temp cache) and open it in the browser/player on a worker thread.
     * Closing the preview cancels the streams and stops the local HTTP server.
     */
    private void openMediaStream(String name, String url) {
        previewTitle.setText(name);
        previewInfo.setText("本地流式播放（仅本次连接内有效）");
        previewInfo.setToolTipText("边下边播，可拖动进度；关闭预览即停止");
        previewMessageShown = "正在用系统播放器打开本地流…";
        previewMessage.setText(previewMessageShown);
        previewMessage.setForeground(Theme.INK2);
        pvZoomOut.setVisible(false);
        pvZoomIn.setVisible(false);
        pvFit.setVisible(false);
        pvDownload.setVisible(false);
        pvClose.setVisible(true);
        pvClose.setText("关闭");
        setPreviewBody(previewMessage);
        showPreviewCard();
        setStatus("正在用系统播放器打开本地流：" + name + " …");
        final String pname = name;
        Thread t = new Thread(() -> {
            String err = null;
            try {
                MediaOpener op = mediaOpener;
                if (op == null) throw new java.io.IOException("没有可用的打开方式");
                op.open(url);
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
            final String e2 = err;
            SwingUtilities.invokeLater(() -> {
                if (closing || !isDisplayable()) return;
                handleMediaOpened(pname, url, e2);
            });
        }, "fs-media-open");
        t.setDaemon(true);
        t.start();
    }

    private void handleMediaOpened(String name, String url, String err) {
        // Ignore a late open result if this preview was closed / replaced in the meantime.
        if (closing || !previewOpen || previewKind != PreviewKind.MEDIA || !url.equals(mediaStreamUrl)) return;
        if (err == null) {
            showPreviewMessage(name, "正在播放：本地流式（边下边播，可拖动进度，关闭预览即停止）", true);
            previewInfo.setText("本地流式播放中（关闭预览即停止）");
            previewInfo.setToolTipText("边下边播，可拖动进度；关闭预览即停止");
            setStatus("正在播放：" + name);
            app.log("文件共享: 本地流式播放已打开 " + name + " -> " + url);
        } else {
            showPreviewMessage(name, "系统播放器打开失败：" + err, true);
            previewInfo.setText("暂时无法播放，可下载后用本机播放器打开");
            previewInfo.setToolTipText(previewInfo.getText());
            setStatus("系统播放器打开失败：" + err + "：" + name);
            app.log("文件共享: 系统播放器打开失败 " + err + " (" + name + ")");
        }
    }

    private void handleCancelled(int id, String name) {
        if (id != activeId) return;
        boolean wasPreview = activePreview;
        activePreview = false;
        finishActive();
        progress.setIndeterminate(false);
        progress.setValue(0);
        if (wasPreview) {
            clearPreviewView();
            setStatus("已取消预览：" + (name == null ? "" : name));
        } else {
            setStatus("已取消：" + (name == null ? "" : name));
        }
    }

    private void handleFailed(int id, String msg) {
        if (id == activeId) {
            boolean upload = activeUpload;
            boolean wasPreview = activePreview;
            String pname = previewName;
            activePreview = false;
            finishActive();
            progress.setIndeterminate(false);
            progress.setValue(0);
            if (wasPreview) {
                String m = msg == null || msg.isEmpty() ? "操作失败" : msg;
                String shown = (m.contains("较大") || m.contains("未连接")) ? m : "预览失败：" + m;
                setStatus(shown + "：" + pname);
                showPreviewMessage(pname, shown, true);
                app.log("文件共享: " + shown + " (" + pname + ")");
            } else {
                setStatus((upload ? "上传失败：" : "下载失败：") + (msg == null ? "" : msg));
                app.log("文件共享: " + (msg == null ? "" : msg));
            }
        } else if (id == listId) {
            listId = -1;
            setStatus("读取目录失败：" + (msg == null ? "" : msg));
        }
    }

    // ------------------------------------------------------------------ actions (EDT)

    private FileShareController.Entry entryAt(int row) {
        if (row < 0 || row >= entries.size()) return null;
        return entries.get(row);
    }

    private void downloadSelected() {
        int row = table.getSelectedRow();
        FileShareController.Entry e = entryAt(row);
        if (e == null || e.dir) return;
        downloadEntry(e);
    }

    private void downloadEntry(FileShareController.Entry e) {
        if (!infoOk || activeId >= 0) return;
        int id = fc.download(join(currentPath, e.name));
        beginActive(id, false);
        setStatus("准备下载 " + e.name + " …");
    }

    private void previewSelected() {
        int row = table.getSelectedRow();
        FileShareController.Entry e = entryAt(row);
        if (e == null || e.dir) return;
        startPreview(e);
    }

    /**
     * Starts an in-panel preview for a file entry. Unsupported types / oversized images never hit the network:
     * the preview card immediately shows the download hint. Images ≤10MB stream fully; text streams at most
     * 256KB and is cancelled on the host afterwards (bytes stay in memory; nothing is written to Downloads).
     */
    private void startPreview(FileShareController.Entry e) {
        if (!infoOk || activeId >= 0 || e == null || e.dir) return;
        PreviewKind kind = previewKindFor(e.name, e.size);
        previewEntry = e;
        previewKind = kind;
        previewName = e.name;
        previewFullSize = e.size;
        if (kind == PreviewKind.UNSUPPORTED) {
            setStatus("不支持在线预览：" + e.name);
            showPreviewMessage(e.name, MSG_UNSUPPORTED, true);
            return;
        }
        if (kind == PreviewKind.IMAGE && e.size > IMAGE_PREVIEW_MAX) {
            setStatus("文件较大，请下载后查看：" + e.name);
            showPreviewMessage(e.name, MSG_TOO_LARGE, true);
            return;
        }
        if (kind == PreviewKind.MEDIA) {
            // Video/audio: TRUE streaming playback — the local loopback HTTP server serves this file via fs_dl(offset)
            // with HTTP Range support; the player/browser opens the localhost URL and bytes flow live (nothing is
            // pre-downloaded or cached to disk). Closing the preview cancels streams and stops the server.
            try { fc.stopStreams(); } catch (Exception ignore) { } // drop any previous playback streams/server
            String url;
            try {
                url = fc.openStreamUrl(join(currentPath, e.name), e.name, e.size);
            } catch (Exception ex) {
                String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                setStatus("无法开始流式播放：" + msg);
                showPreviewMessage(e.name, "无法开始流式播放：" + msg, true);
                return;
            }
            mediaStreamUrl = url;
            openMediaStream(e.name, url);
            return;
        }
        final int id;
        if (kind == PreviewKind.IMAGE) {
            id = fc.preview(join(currentPath, e.name), IMAGE_PREVIEW_MAX, false);
        } else {
            id = fc.preview(join(currentPath, e.name), TEXT_PREVIEW_BYTES, true);
        }
        activePreview = true;
        beginActive(id, false);
        showPreviewLoading(e.name, e.size);
        setStatus("正在加载预览 " + e.name + " …");
    }

    private void chooseAndUpload() {
        if (!infoOk || activeId >= 0) return;
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("选择要上传的文件");
        chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
        chooser.setMultiSelectionEnabled(false);
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File f = chooser.getSelectedFile();
        if (f == null || !f.isFile()) { setStatus("所选文件不存在"); return; }
        int id = fc.upload(f, currentPath);
        beginActive(id, true);
        setStatus("准备上传 " + f.getName() + " …");
    }

    private void beginActive(int id, boolean upload) {
        activeId = id;
        activeUpload = upload;
        cancelBtn.setEnabled(true);
        progress.setIndeterminate(true);
        progress.setValue(0);
        updateActionButtons();
    }

    private void finishActive() {
        activeId = -1;
        activeUpload = false;
        cancelBtn.setEnabled(false);
        updateActionButtons();
    }

    private void navigate(String path) {
        if (!infoOk || activeId >= 0) return;
        String p = path == null ? "" : path;
        int id = fc.list(p);
        listId = id;
        setStatus("正在读取 " + (p.isEmpty() ? "共享根目录" : p) + " …");
    }

    private void updateActionButtons() {
        boolean on = infoOk && !closing;
        boolean idle = activeId < 0;
        refreshBtn.setEnabled(on && idle);
        upBtn.setEnabled(on && idle && currentParent != null);
        uploadBtn.setEnabled(on && idle);
        FileShareController.Entry sel = table.getSelectedRow() >= 0 ? entryAt(table.getSelectedRow()) : null;
        boolean fileSelected = sel != null && !sel.dir;
        downloadBtn.setEnabled(on && idle && fileSelected);
        previewBtn.setEnabled(on && idle && fileSelected);
    }

    private void setStatus(String text) {
        String s = text == null ? "" : text;
        statusLabel.setText(s);
        statusLabel.setToolTipText(s);
    }

    // ------------------------------------------------------------------ preview card state

    private void showPreviewCard() {
        previewOpen = true;
        centerCards.show(centerCardsPanel, "preview");
        previewPanel.revalidate();
        previewPanel.repaint();
    }

    private void showListCard() {
        previewOpen = false;
        centerCards.show(centerCardsPanel, "list");
        centerCardsPanel.revalidate();
        centerCardsPanel.repaint();
    }

    private void setPreviewBody(Component c) {
        previewBody.removeAll();
        if (c != null) previewBody.add(c, BorderLayout.CENTER);
        previewBody.revalidate();
        previewBody.repaint();
    }

    /** Frees preview memory, stops live media streams + the loopback HTTP server, returns to the file list card. */
    private void clearPreviewView() {
        imagePreview.clear();
        previewText.setText("");
        previewImageBytes = 0;
        previewMessageShown = "";
        previewEntry = null;
        previewKind = null;
        previewName = "";
        mediaStreamUrl = "";
        // No-op when nothing is streaming; otherwise cancels every fs_dl stream and closes the localhost server.
        try { fc.stopStreams(); } catch (Exception ignore) { }
        showListCard();
    }

    /** User pressed 关闭 on the preview card (or navigation needs the list): cancels a loading preview, returns to list. */
    private void closePreview() {
        boolean loading = activeId >= 0 && activePreview;
        int id = activeId;
        if (loading) {
            activePreview = false;
            finishActive();
            try { fc.cancel(id); } catch (Exception ignore) { }
        }
        clearPreviewView();
        if (loading) setStatus("已取消预览");
    }

    private void showPreviewLoading(String name, long total) {
        previewTitle.setText(name);
        String info = "正在加载预览…" + (total > 0 ? " " + fmtBytes(total) + " 字节" : "");
        previewInfo.setText(info);
        previewInfo.setToolTipText(info);
        previewMessageShown = "正在加载预览…";
        previewMessage.setText("正在加载预览…");
        previewMessage.setForeground(Theme.INK2);
        pvZoomOut.setVisible(false);
        pvZoomIn.setVisible(false);
        pvFit.setVisible(false);
        pvDownload.setVisible(false);
        pvClose.setVisible(true);
        pvClose.setText("取消");
        setPreviewBody(previewMessage);
        showPreviewCard();
    }

    /** Shows a message card (unsupported type / too large / preview failure). Keeps the 下载 button available. */
    private void showPreviewMessage(String name, String message, boolean offerDownload) {
        previewTitle.setText(name);
        previewInfo.setText("");
        previewInfo.setToolTipText(null);
        previewMessageShown = message == null ? "" : message;
        previewMessage.setText(previewMessageShown);
        previewMessage.setForeground(Theme.INK2);
        pvZoomOut.setVisible(false);
        pvZoomIn.setVisible(false);
        pvFit.setVisible(false);
        pvDownload.setVisible(offerDownload);
        pvClose.setVisible(true);
        pvClose.setText("关闭");
        setPreviewBody(previewMessage);
        showPreviewCard();
    }

    private void updateImageInfo() {
        BufferedImage img = imagePreview.image;
        if (img == null) return;
        String zoomText = imagePreview.fit ? "适应窗口" : Math.round(imagePreview.zoom * 100) + "%";
        String info = img.getWidth() + "×" + img.getHeight() + " · " + fmtSize(previewImageBytes)
            + (previewFullSize > previewImageBytes ? " / " + fmtSize(previewFullSize) : "") + " · " + zoomText;
        previewInfo.setText(info);
        previewInfo.setToolTipText(info);
    }

    /** Scrollable-free image canvas: fit-to-window (never upscales above 100%) or manual zoom (5%..1600%). */
    private final class ImagePreview extends JComponent {
        private BufferedImage image;
        private boolean fit = true;
        private double zoom = 1.0;

        ImagePreview() {
            setOpaque(true);
            setBackground(new Color(0xF4F6FB));
        }

        void setImage(BufferedImage img) { image = img; fit = true; zoom = 1.0; }
        void clear() { image = null; fit = true; zoom = 1.0; }

        void zoomBy(double factor) {
            if (image == null) return;
            fit = false;
            zoom = Math.max(0.05, Math.min(16.0, zoom * factor));
            updateImageInfo();
            repaint();
        }

        void fitToWindow() {
            if (image == null) return;
            fit = true;
            zoom = 1.0;
            updateImageInfo();
            repaint();
        }

        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            BufferedImage img = image;
            if (img == null) return;
            Graphics2D g2 = Theme.g2(g);
            int w = getWidth(), h = getHeight();
            double scale = fit
                ? Math.min(1.0, Math.min(w / (double) img.getWidth(), h / (double) img.getHeight()))
                : zoom;
            if (!(scale > 0)) scale = 0.01;
            int dw = Math.max(1, (int) Math.round(img.getWidth() * scale));
            int dh = Math.max(1, (int) Math.round(img.getHeight() * scale));
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, scale < 1.5
                ? RenderingHints.VALUE_INTERPOLATION_BILINEAR : RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            g2.drawImage(img, (w - dw) / 2, (h - dh) / 2, dw, dh, null);
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------ preview classification / decoding helpers

    /** Preview kind from the file name/size: image ext, text ext, known binary, or small unknown file = text sniff. */
    static PreviewKind previewKindFor(String name, long size) {
        String ext = extensionOf(name);
        if (IMAGE_EXT.contains(ext)) return PreviewKind.IMAGE;
        if (MEDIA_EXT.contains(ext)) return PreviewKind.MEDIA;
        if (TEXT_EXT.contains(ext)) return PreviewKind.TEXT;
        if (BINARY_EXT.contains(ext)) return PreviewKind.UNSUPPORTED;
        return size >= 0 && size <= TEXT_SNIFF_MAX ? PreviewKind.TEXT : PreviewKind.UNSUPPORTED;
    }

    static String extensionOf(String name) {
        if (name == null) return "";
        String s = name.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        int dot = s.lastIndexOf('.');
        if (dot < 0 || dot == s.length() - 1) return "";
        return s.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** Cheap "does it look like text" test for files without a known extension (NULs or >5% control bytes = binary). */
    static boolean looksLikeText(byte[] data) {
        if (data == null) return false;
        int n = Math.min(data.length, 4096);
        if (n == 0) return true;
        int bad = 0;
        for (int i = 0; i < n; i++) {
            int b = data[i] & 0xFF;
            if (b == 0) return false;
            if (b < 0x09 || (b > 0x0D && b < 0x20) || b == 0x7F) bad++;
        }
        return bad * 20 < n;
    }

    private static final class DecodedText {
        final String text, charset;
        DecodedText(String text, String charset) { this.text = text; this.charset = charset; }
    }

    /** UTF-8 first (tolerating up to 3 bytes cut off at the 256KB boundary); falls back to GBK when UTF-8 fails. */
    static DecodedText decodeText(byte[] data) {
        for (int cut = 0; cut <= 3 && cut < data.length; cut++) {
            try {
                CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
                CharBuffer cb = dec.decode(ByteBuffer.wrap(data, 0, data.length - cut));
                String s = cb.toString();
                if (s.startsWith("\uFEFF")) s = s.substring(1);
                return new DecodedText(s, "UTF-8");
            } catch (Exception ignore) { }
        }
        try {
            String s = new String(data, Charset.forName("GBK"));
            if (s.startsWith("\uFEFF")) s = s.substring(1);
            return new DecodedText(s, "GBK");
        } catch (Exception e) {
            return new DecodedText(new String(data, StandardCharsets.UTF_8), "UTF-8");
        }
    }

    // ------------------------------------------------------------------ text helpers

    private void applyPathText() {
        String rel = currentPath == null ? "" : currentPath;
        String root = rootName == null ? "" : rootName;
        String full;
        if (wholeMachine) {
            // Root = drive list ("整台电脑（所有磁盘）"); inside a drive show a breadcrumb like "C: / Users / xk".
            full = rel.isEmpty() ? (root.isEmpty() ? "整台电脑（所有磁盘）" : root) : rel.replace("/", " / ");
        } else {
            String base = "共享根目录" + (root.isEmpty() ? "" : " · " + root);
            full = rel.isEmpty() ? base : base + " / " + rel.replace("/", " / ");
        }
        java.awt.FontMetrics fm = pathLabel.getFontMetrics(pathLabel.getFont());
        String shown = fm == null ? full : Theme.ellipsis(full, fm, Math.max(120, pathLabel.getPreferredSize().width - 4));
        pathLabel.setText(shown);
        pathLabel.setToolTipText(wholeMachine && !rel.isEmpty() && !root.isEmpty() ? root + " / " + rel.replace("/", " / ") : full);
    }

    static String join(String dir, String name) {
        if (dir == null || dir.isEmpty()) return name == null ? "" : name;
        if (name == null || name.isEmpty()) return dir;
        return dir + "/" + name;
    }

    private static String fmtBytes(long n) { return String.format(Locale.ROOT, "%,d", n); }

    private static String fmtSize(long size) {
        if (size < 0) return "—";
        if (size < 1024) return size + " B";
        double v = size / 1024.0;
        if (v < 1024) return String.format(Locale.ROOT, "%.1f KB", v);
        v /= 1024.0;
        if (v < 1024) return String.format(Locale.ROOT, "%.1f MB", v);
        return String.format(Locale.ROOT, "%.2f GB", v / 1024.0);
    }

    private static String fmtTime(long ms) {
        if (ms <= 0) return "—";
        try { return TIME_FMT.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())); }
        catch (Exception e) { return "—"; }
    }

    // ------------------------------------------------------------------ test hooks (no network involved)

    int rowCountForTest() { return model.getRowCount(); }
    String statusForTest() { return statusLabel.getText(); }
    String currentPathForTest() { return currentPath; }
    void setStatusForTest(String s) { setStatus(s); }
    void selectRowForTest(int row) { table.setRowSelectionInterval(row, row); }
    int findRowForTest(String name) {
        for (int i = 0; i < model.getRowCount(); i++) if (name.equals(String.valueOf(model.getValueAt(i, 0)))) return i;
        return -1;
    }
    Ui.FlatButton previewButtonForTest() { return previewBtn; }
    Ui.FlatButton previewCloseButtonForTest() { return pvClose; }
    Ui.FlatButton previewDownloadButtonForTest() { return pvDownload; }
    boolean previewOpenForTest() { return previewOpen; }
    String previewTitleForTest() { return previewTitle.getText(); }
    String previewInfoForTest() { return previewInfo.getText(); }
    String previewTextForTest() { return previewText.getText(); }
    String previewMessageForTest() { return previewMessageShown; }
    int previewImageWidthForTest() { return imagePreview.image == null ? -1 : imagePreview.image.getWidth(); }
    int previewImageHeightForTest() { return imagePreview.image == null ? -1 : imagePreview.image.getHeight(); }
    String previewMediaUrlForTest() { return mediaStreamUrl; }
    void closePreviewForTest() { closePreview(); }
    void fitPreviewForTestIfImage() { imagePreview.fitToWindow(); }
    String previewZoomTextForTest() { return previewInfo.getText(); }
}
