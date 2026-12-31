package com.xk.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.imageio.ImageIO;
import javax.swing.AbstractButton;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import java.awt.AWTException;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Local GUI smoke test + screenshots (dev-only; launched with --ui-smoke DIR).
 * Uses the real JFrame, drives controls through Swing, validates the offline login error path
 * and captures Robot screenshots into <dir>/../shots.
 */
final class UiSmoke {
    private UiSmoke() {}

    private static int passed = 0, failed = 0;
    private static Robot robot;
    private static boolean robotUsable = true;
    private static File outDir;
    private static UiApp app;

    static void run(String configDir) throws Exception {
        File cfgDir = new File(configDir);
        outDir = new File(cfgDir.getParentFile(), "shots");
        if (!outDir.exists()) outDir.mkdirs();
        File cfgFile = new File(cfgDir, "config.json");
        if (cfgFile.exists()) cfgFile.delete();

        print("start, config=" + cfgDir.getAbsolutePath() + ", shots=" + outDir.getAbsolutePath());
        try { robot = new Robot(); } catch (AWTException e) { print("Robot unavailable: " + e.getMessage()); }

        final Throwable[] err = new Throwable[1];
        SwingUtilities.invokeAndWait(() -> {
            try {
                Main.AUTO_PEER = null;
                Main.AUTO_CODE = null;
                Main m = new Main();
                m.start();
                app = Main.app;
            } catch (Throwable t) { err[0] = t; }
        });
        if (err[0] != null) { print("FAIL construction: " + err[0]); err[0].printStackTrace(); System.exit(2); }
        JFrame frame = app.frame();
        // Keep the smoke window off the user's desktop; screenshots use Swing painting, not screen capture.
        try { frame.setLocation(-4000, -4000); } catch (Throwable ignore) { }
        Thread.sleep(1500);

        // ---------- first-run user agreement gate (fresh temp config has no agreementVersion) ----------
        check("agreement".equals(app.currentView()) && app.agreementGateActive(), "首次启动首先显示「用户协议」门槛（登录/主界面之前）");
        check(!app.login.isShowing() && !app.shell.isShowing(), "协议未同意时登录页/主界面未显示");
        javax.swing.JTextPane agrText = (javax.swing.JTextPane) find(frame, "agreementText");
        String agrDoc = "";
        if (agrText != null) {
            try { agrDoc = agrText.getDocument().getText(0, agrText.getDocument().getLength()); } catch (Exception ignore) { }
        }
        check(agrText != null && agrText.isShowing() && agrDoc.equals(Agreement.text()),
            "协议全文可滚动显示且与嵌入的 AGREEMENT.txt 完全一致（原样/换行保持，len=" + agrDoc.length() + "）");
        check(Agreement.text().contains("依宇远程 用户协议") && Agreement.text().contains("版本：1.0 ｜ 生效日期：2026-12-28")
            && !Agreement.text().contains("**") && !Agreement.text().contains("##"), "协议使用纯文本版（无 Markdown 符号），版本 1.0 / 2026-12-28");
        check(!(find(frame, "agreementText") instanceof javax.swing.JTextArea) && agrText != null, "协议正文为可滚动只读文本区");
        AbstractButton agrCheck = (AbstractButton) find(frame, "agreementCheck");
        AbstractButton agrBtn = (AbstractButton) find(frame, "agreementAgree");
        AbstractButton agrDecline = (AbstractButton) find(frame, "agreementDecline");
        check(agrCheck != null && agrCheck.isShowing() && !agrCheck.isSelected(), "复选框「我已阅读并同意《依宇远程用户协议》」默认未勾选");
        check(agrBtn != null && agrBtn.isShowing() && !agrBtn.isEnabled(), "未勾选时「同意并继续」按钮禁用");
        check(agrDecline != null && agrDecline.isShowing() && "不同意并退出".equals(agrDecline.getText()), "协议页含「不同意并退出」按钮");
        check(Agreement.needsAcceptance(null) && Agreement.needsAcceptance("") && Agreement.needsAcceptance("0.9")
            && !Agreement.needsAcceptance("1.0") && !Agreement.needsAcceptance("1.1") && !Agreement.needsAcceptance("2.0"),
            "协议版本门槛：缺失/0.9 需重新同意，1.0+ 直接进入");
        // every line containing 依宇 must be fully renderable in the calligraphy subset
        StringBuilder missingAgr = new StringBuilder();
        for (String line : Agreement.text().split("\n")) {
            if (!line.contains("依宇")) continue;
            for (int i = 0; i < line.length(); i++) {
                char ch = line.charAt(i);
                if (!Character.isWhitespace(ch) && !Brand.scriptFont(20f).canDisplay(ch)) missingAgr.append(ch);
            }
        }
        check(missingAgr.length() == 0, "协议中所有含「依宇」的整行字形在书法字体子集内（缺: " + missingAgr + "）");
        shot(frame, "00_agreement.png");
        edt(agrBtn::doClick);
        Thread.sleep(250);
        check("agreement".equals(app.currentView()) && "".equals(app.cfg.agreementVersion == null ? "" : app.cfg.agreementVersion),
            "未勾选时点击禁用的「同意并继续」无效，不写入 agreementVersion");
        edt(agrCheck::doClick);
        Thread.sleep(150);
        check(agrBtn.isEnabled(), "勾选协议后「同意并继续」变为可点击");
        edt(agrBtn::doClick);
        Thread.sleep(450);
        check("1.0".equals(app.cfg.agreementVersion), "同意后 config.agreementVersion 写入 1.0");
        String cfgRaw = "";
        try { cfgRaw = new String(java.nio.file.Files.readAllBytes(new File(Config.dir(), "config.json").toPath()), StandardCharsets.UTF_8); } catch (Exception ignore) { }
        check(cfgRaw.contains("\"agreementVersion\": \"1.0\"") || cfgRaw.contains("\"agreementVersion\":\"1.0\""), "agreementVersion=1.0 已持久化到 config.json");
        check("login".equals(app.currentView()) && app.login.isShowing() && !agrBtn.isShowing(), "同意后进入正常登录界面");

        // ---------- brand resources ----------
        check(Brand.scriptFont(24f).canDisplay('妍') && Brand.scriptFont(24f).canDisplay('宇'), "书法字标字体可渲染「依宇」");
        check(((BufferedImage) Brand.logo()).getWidth() == 512, "品牌 logo 512 已打包");
        check("依宇远程".equals(frame.getTitle()), "窗口标题为「依宇远程」（got " + frame.getTitle() + "）");
        java.util.Set<Integer> iconDims = new java.util.HashSet<>();
        for (java.awt.Image im : frame.getIconImages()) iconDims.add(im.getWidth(null));
        boolean allIcons = true;
        for (int s : Brand.ICON_SIZES) if (!iconDims.contains(s)) allIcons = false;
        check(allIcons && frame.getIconImages().size() >= 8, "主窗口 setIconImages 含 16/20/24/32/48/64/128/256 多尺寸（got " + iconDims + "）");
        // Windows-style caption buttons: minimize / maximize / close at the top-right, logo+title on the left.
        final int[] tb = new int[8];
        edt(() -> {
            Component logo = find(frame, "titleLogo"), wmin = find(frame, "winMin"), wmax = find(frame, "winMax"), wclose = find(frame, "winClose");
            tb[0] = logo == null ? -1 : 1;
            tb[1] = wmin == null ? -1 : 1;
            tb[2] = wmax == null ? -1 : 1;
            tb[3] = wclose == null ? -1 : 1;
            if (logo != null) tb[4] = logo.getLocationOnScreen().x - frame.getLocationOnScreen().x;
            if (wmin != null) tb[5] = wmin.getLocationOnScreen().x - frame.getLocationOnScreen().x;
            if (wmax != null) tb[6] = wmax.getLocationOnScreen().x - frame.getLocationOnScreen().x;
            if (wclose != null) tb[7] = wclose.getLocationOnScreen().x - frame.getLocationOnScreen().x + wclose.getWidth();
        });
        check(tb[0] == 1 && tb[1] == 1 && tb[2] == 1 && tb[3] == 1, "标题栏含 logo 与 winMin/winMax/winClose 按钮");
        check(tb[4] >= 0 && tb[4] < 80 && tb[5] > frame.getWidth() / 2 && tb[5] < tb[6] && tb[6] < tb[7]
            && tb[7] >= frame.getWidth() - 12, "窗口按钮按 Windows 习惯位于右上角（最小化→最大化→关闭，关闭贴右边）");
        check(tb[5] >= tb[4], "标题栏左侧仅为 logo/标题/上下文，左侧无窗口按钮");

        // ---------- DPI awareness / physical pixels / uiScale / elevation / input SendInput ----------
        print("DPI 检测: " + DpiAwareness.description());
        int[] physical = DpiAwareness.systemMetrics();
        print("屏幕尺寸: physical(GetSystemMetrics)=" + physical[0] + "x" + physical[1]
            + ", AWT=" + ScreenCapture.screenBounds().width + "x" + ScreenCapture.screenBounds().height);
        print("权限检测: elevated=" + Elevation.isElevated() + " (" + Elevation.statusText() + ")"
            + ", SendInput 可用=" + InputInjector.nativeAvailable());
        check(DpiAwareness.threadAwareness() >= 1, "进程 DPI 感知已启用（threadAwareness=" + DpiAwareness.threadAwareness() + "，物理像素坐标）");
        check("1.0".equals(System.getProperty("sun.java2d.uiScale")), "sun.java2d.uiScale=1.0 已生效（保持现有窗口尺寸）");
        check(physical[0] > 0 && physical[1] > 0, "DPI 感知下 GetSystemMetrics 可读取物理分辨率：" + physical[0] + "x" + physical[1]);
        check(Elevation.isElevated() == "已以管理员身份运行".equals(Elevation.statusText())
            && (Elevation.isElevated() || "当前未以管理员身份运行".equals(Elevation.statusText())),
            "管理员权限检测与状态文案一致（当前 elevated=" + Elevation.isElevated() + "）");
        check("abc".equals(Elevation.quoteArg("abc")) && "\"a b\"".equals(Elevation.quoteArg("a b"))
            && "\"\"".equals(Elevation.quoteArg("")), "UAC 重启参数引用规则正确");

        // Full-frame comparison: detects a one-byte change at the very end of a 1920x1080 BGRA frame (the old
        // 32x18 sparse signature missed such changes). Also prints an in-memory compare/copy timing baseline.
        final int frameBytes = 1920 * 1080 * 4;
        java.nio.ByteBuffer fA = java.nio.ByteBuffer.allocateDirect(frameBytes);
        java.nio.ByteBuffer fB = java.nio.ByteBuffer.allocateDirect(frameBytes);
        fB.put(frameBytes - 3, (byte) 7);
        int diffIdx = GdiScreenCapturer.firstFrameDiff(fA, fB);
        check(diffIdx == frameBytes - 3, "全帧比较检测 1920x1080 帧末尾单字节变化（index=" + diffIdx + "）");
        fB.put(frameBytes - 3, (byte) 0);
        check(GdiScreenCapturer.firstFrameDiff(fA, fB) == -1, "全帧比较：内容相同返回 -1");
        long b0 = System.nanoTime();
        int benchN = 20;
        for (int i = 0; i < benchN; i++) GdiScreenCapturer.firstFrameDiff(fA, fB);
        long b1 = System.nanoTime();
        for (int i = 0; i < benchN; i++) { fB.clear(); fB.put(fA); fB.flip(); }
        long b2 = System.nanoTime();
        print(String.format(java.util.Locale.ROOT, "全帧比较基准 (1920x1080 BGRA, 8.3MB): 比较 %.2f ms/帧, 变化时复制 %.2f ms/帧 (内存基准，非真实抓屏耗时)",
            (b1 - b0) / 1e6 / benchN, (b2 - b1) / 1e6 / benchN));

        check(InputInjector.nativeAvailable(), "输入注入使用 SendInput（JNA user32 可用）");
        check(InputInjector.scanCodeForVk(0x57) == 0x11 && InputInjector.scanCodeForVk(0x0D) == 0x1C,
            "VK→扫描码：W=0x11、Enter=0x1C（got " + InputInjector.scanCodeForVk(0x57) + "/" + InputInjector.scanCodeForVk(0x0D) + "）");
        check(InputInjector.isExtendedKey(0x25) && InputInjector.isExtendedKey(0x2E) && !InputInjector.isExtendedKey(0x57)
            && !InputInjector.isExtendedKey(0x0D), "扩展键判定：方向键/Delete 带 E0，W/Enter 非扩展");
        InputInjector probeInj = new InputInjector(null, new Rectangle(0, 0, 1, 1));
        String injSummary = probeInj.summary();
        probeInj.close();
        check(injSummary.contains("收到 0 条") && injSummary.contains("SendInput"), "输入注入统计摘要含收到/执行/失败/异常：" + injSummary);

        // DXGI helper resource extraction (the actual DXGI duplication is exercised by --selftest; on this
        // dual-GPU box DuplicateOutput returns 0x887A0004 and HostEngine falls back to GDI with a log line).
        try {
            File dxgiExe = DxgiScreenCapturer.ensureHelper();
            byte[] mz = java.nio.file.Files.readAllBytes(dxgiExe.toPath());
            check(mz.length > 4096 && mz[0] == 'M' && mz[1] == 'Z',
                "DXGI 采集助手已从 jar 释放（" + dxgiExe.getName() + "，" + mz.length + " 字节 PE）");
            File wgcExe = DxgiScreenCapturer.ensureHelper(true);
            byte[] wmz = java.nio.file.Files.readAllBytes(wgcExe.toPath());
            check(wmz.length > 4096 && wmz[0] == 'M' && wmz[1] == 'Z',
                "WGC 采集助手已从 jar 释放（" + wgcExe.getName() + "，" + wmz.length + " 字节 PE）");
        } catch (Throwable t) {
            check(false, "DXGI 采集助手释放测试失败: " + t);
        }
        final javax.swing.JDialog[] probe = new javax.swing.JDialog[1];
        SwingUtilities.invokeAndWait(() -> probe[0] = Dialogs.createMessageDialog(frame, Brand.dialogLabel("图标测试", 14f), "图标测试", javax.swing.JOptionPane.INFORMATION_MESSAGE));
        javax.swing.JDialog probeDialog = probe[0];
        java.util.Set<Integer> dialogDims = new java.util.HashSet<>();
        for (java.awt.Image im : probeDialog.getIconImages()) dialogDims.add(im.getWidth(null));
        boolean dialogAll = true;
        for (int s : Brand.ICON_SIZES) if (!dialogDims.contains(s)) dialogAll = false;
        check(dialogAll, "对话框 setIconImages 含同一组官方图标（got " + dialogDims + "）");
        SwingUtilities.invokeAndWait(probeDialog::dispose);
        check("1.7.56".equals(Theme.VERSION), "版本号为 1.7.56");
        check("局域网 (LAN)".equals(RtcRuntime.candidateText("prflx", true))
            && "局域网 (LAN)".equals(RtcRuntime.candidateText("host", true))
            && "直连 (P2P)".equals(RtcRuntime.candidateText("prflx", false))
            && "中继 (TURN)".equals(RtcRuntime.candidateText("relay", true)),
            "传输文案：lan=true 且非 relay → 局域网 (LAN)（host/prflx/srflx 均可），否则 P2P，relay → TURN");
        check(app.cfg.staticGraceSeconds == 120, "Config 默认 staticGraceSeconds=120");
        check(app.cfg.staticKeepFpsCap == 0 && app.cfg.audioLoopback && app.cfg.wgcEnabled, "默认值：staticKeepFpsCap=0（=跟随当前目标fps：30→30/60→60/120→120；-1 才是旧1s保活）、audioLoopback/wgcEnabled=true");
        System.setProperty("xk.static.keep.fps", "120");
        check(StaticGrace.shouldPushStatic(119_000_000_000L, 8_400_000L, 120, 120)
            && !StaticGrace.shouldPushStatic(119_000_000_000L, 8_000_000L, 120, 120)
            && StaticGrace.shouldPushStatic(119_000_000_000L, 16_700_000L, 120, 60)
            && !StaticGrace.shouldPushStatic(119_000_000_000L, 16_000_000L, 120, 60),
            "静止宽限期内按当前目标帧率推送（120→8.33ms、60→16.67ms），不是固定30fps");
        System.setProperty("xk.static.keep.fps", "30");
        check(!StaticGrace.shouldPushStatic(119_000_000_000L, 8_400_000L, 120, 120)
            && StaticGrace.shouldPushStatic(119_000_000_000L, 34_000_000L, 120, 120), "staticKeepFpsCap=30：静止重复帧上限 30fps");
        System.setProperty("xk.static.keep.fps", "-1");
        check(!StaticGrace.shouldPushStatic(119_000_000_000L, 100_000_000L, 120, 120)
            && StaticGrace.shouldPushStatic(119_000_000_000L, 1_000_000_000L, 120, 120), "staticKeepFpsCap=-1：旧稳定行为 1s 保活");
        System.setProperty("xk.static.keep.fps", "0");
        check(StaticGrace.shouldPushStatic(119_000_000_000L, 8_400_000L, 120, 120)
            && !StaticGrace.shouldPushStatic(119_000_000_000L, 8_000_000L, 120, 120)
            && StaticGrace.shouldPushStatic(119_000_000_000L, 16_700_000L, 120, 60)
            && !StaticGrace.shouldPushStatic(119_000_000_000L, 16_000_000L, 120, 60),
            "staticKeepFpsCap=0：跟随当前目标fps（30→30/60→60/120→120，不固定120）");
        check(StaticGrace.withinGrace(119_000_000_000L, 120) && !StaticGrace.withinGrace(121_000_000_000L, 120)
            && StaticGrace.withinGrace(0, 120) && !StaticGrace.withinGrace(1_000_000_000L, 0),
            "静止宽限期状态：119s 仍在宽限，121s 超出，变化(0)复位，0 秒=旧行为");
        check(StaticGrace.shouldPushStatic(119_000_000_000L, 34_000_000L, 120)
            && !StaticGrace.shouldPushStatic(119_000_000_000L, 10_000_000L, 120)
            && !StaticGrace.shouldPushStatic(121_000_000_000L, 500_000_000L, 120)
            && StaticGrace.shouldPushStatic(121_000_000_000L, 1_000_000_000L, 120)
            && !StaticGrace.shouldPushStatic(500_000_000L, 500_000_000L, 0) && StaticGrace.shouldPushStatic(1_500_000_000L, 1_000_000_000L, 0),
            "静止推送策略：宽限内约30fps重复帧，超过120s后1s保活，0秒立即旧行为");
        check(UpdateManager.compareVersions("1.10", "1.9") > 0 && UpdateManager.compareVersions("1.4.6", "1.4.6") == 0
            && UpdateManager.compareVersions("2.0", "1.99.9") > 0 && UpdateManager.compareVersions("1.4.5", "1.4.6") < 0,
            "版本比较按数字段比较（1.10 > 1.9，2.0 > 1.99.9）");
        com.google.gson.JsonObject upTmp = new com.google.gson.JsonObject();
        upTmp.addProperty("hasUpdate", true); upTmp.addProperty("version", "1.6.0"); upTmp.addProperty("notes", "测试说明");
        upTmp.addProperty("downloadUrl", "http://127.0.0.1/update.zip"); upTmp.addProperty("sha256", "00"); upTmp.addProperty("size", 123);
        UpdateManager.UpdateInfo upi = UpdateManager.parse(upTmp);
        check(UpdateManager.isNewer(upi) && "1.6.0".equals(upi.version) && "测试说明".equals(upi.notes) && upi.size == 123,
            "更新清单解析：hasUpdate/version/notes/downloadUrl/sha256/size");
        File badZip = new File(java.nio.file.Files.createTempDirectory("xk-upd").toFile(), "bad.zip");
        java.nio.file.Files.write(badZip.toPath(), new byte[] { 1, 2, 3, 4 });
        String badMsg = "";
        try { UpdateManager.UpdateInfo v = new UpdateManager.UpdateInfo(); v.size = 4; v.sha256 = "deadbeef"; UpdateManager.verifyFile(badZip, v); }
        catch (Exception e) { badMsg = e.getMessage(); }
        check(badMsg.contains("SHA-256") && !badZip.exists(), "SHA-256 校验失败路径：报错并删除下载文件（" + badMsg + "）");
        File goodZip = new File(badZip.getParentFile(), "good.zip");
        java.nio.file.Files.write(goodZip.toPath(), new byte[] { 1, 2, 3, 4 });
        UpdateManager.UpdateInfo gv = new UpdateManager.UpdateInfo(); gv.size = 4; gv.sha256 = UpdateManager.sha256(goodZip);
        boolean goodOk; try { UpdateManager.verifyFile(goodZip, gv); goodOk = goodZip.exists(); } catch (Exception e) { goodOk = false; }
        check(goodOk, "SHA-256/大小校验成功路径保留文件");
        File upWork = new File(badZip.getParentFile(), "update");
        String psScript = UpdateManager.buildScript(1234, goodZip, "1.5.0", new File("C:\\Users\\x\\AppData\\Local\\Programs\\妍宇远程"), new File("C:\\Users\\x\\update.log"), upWork);
        check(psScript.contains("Wait-Process -Id 1234") && psScript.contains("Expand-Archive") && psScript.contains("Expand-Archive")
            && psScript.contains(".bak-") && psScript.contains("Copy-Item") && psScript.contains("Start-Process") && psScript.contains("update done")
            && psScript.contains("Join-Path $work ('extract-'") && !psScript.contains("LOCALAPPDATA"),
            "更新脚本生成：等待 PID→解压（数据目录 update 下）→备份旧目录→复制重试→启动新 exe→日志");
        String brandSentences = "依宇远程登录你的依宇远程账号，继续连接设备。加入依宇远程依宇远程 使用帮助"
            + "登录 Windows 后自动启动依宇远程";
        StringBuilder missingGlyphs = new StringBuilder();
        for (int i = 0; i < brandSentences.length(); i++) {
            char ch = brandSentences.charAt(i);
            if (!Character.isWhitespace(ch) && !Brand.scriptFont(20f).canDisplay(ch)) missingGlyphs.append(ch);
        }
        check(missingGlyphs.length() == 0, "含「依宇」整句所需书法字形齐全（缺: " + missingGlyphs + "）");

        // ---------- 01 login page ----------
        check(app.cfg.qualitySchema == 3 && app.cfg.defaultQuality == 1, "默认画质档位迁移为 1080P 30 帧（7 档 schema=3）");
        check("login".equals(app.currentView()), "启动进入登录页");
        check(app.login.account != null && app.login.password != null && app.login.submit != null, "登录页含账号/密码/登录按钮");
        check(app.login.account.value().isEmpty() || app.login.account.value().equals(app.cfg.savedAccount), "账号初始值来源于记住账号");
        check(find(frame, "skipLogin") != null && ((JComponent) find(frame, "skipLogin")).isShowing(), "登录页可跳过登录");
        checkTextsDoNotContain(frame, "服务器", "登录页不出现服务器地址");
        shot(frame, "01_login.png");
        pixelCheck(app.login.submit, "登录按钮渐变主色", c -> c.getBlue() > 170 && c.getBlue() > c.getRed() + 40);

        // ---------- login API failure path (offline server) ----------
        final String oldBase = app.cfg.apiBase;
        edt(() -> app.cfg.apiBase = "http://127.0.0.1:1");
        final boolean[] disabledAtClick = { false };
        edt(() -> {
            app.login.account.setValue("smoke_user");
            app.login.password.setValue("smoke-pass-123");
            app.login.submit.doClick();
            disabledAtClick[0] = !app.login.submit.isEnabled();
        });
        // The EDT must remain responsive while the request is in flight.
        final boolean[] responsive = { false };
        SwingUtilities.invokeAndWait(() -> responsive[0] = true);
        check(responsive[0], "登录请求期间 EDT 不卡死");
        check(disabledAtClick[0], "登录请求期间按钮置灰");
        boolean gotError = waitFor(() -> {
            JLabel e = (JLabel) find(frame, "authError");
            return e != null && e.isShowing() && e.getText() != null && !e.getText().isEmpty() && app.login.submit.isEnabled();
        }, 15000);
        JLabel errLabel = (JLabel) find(frame, "authError");
        String emsg = errLabel == null ? "" : errLabel.getText();
        check(gotError, "API 不可达时显示中文错误并恢复按钮（" + emsg + "）");
        check(gotError && emsg.matches(".*[\\u4e00-\\u9fa5].*"), "错误提示为中文");
        check(gotError && app.login.submit.isEnabled(), "失败后登录按钮可再次点击");
        edt(() -> { app.cfg.apiBase = oldBase; app.login.password.setValue(""); });
        screenshot(frame, "01b_login_error.png");

        // ---------- skip login -> shell ----------
        Ui.FlatButton skip = (Ui.FlatButton) app.login.skipLink;
        edt(skip::doClick);
        Thread.sleep(700);
        check("shell".equals(app.currentView()), "跳过登录进入主界面");
        check(app.shell.currentPage().equals("connect"), "主界面默认连接设备页");
        check(find(frame, "localId") != null && ((JLabel) find(frame, "localId")).getText().equals(app.cfg.id), "本机 ID 显示");
        check(find(frame, "localCode") != null, "配对码显示");
        shot(frame, "02_main_connect.png");

        // ---------- lock-screen fallback card: renamed, switch + remembered credentials only ----------
        Ui.Switch keep = app.shell.connectPage.keepSwitch;
        JLabel fbTitle = (JLabel) find(frame, "fallbackTitle");
        JLabel fbDesc = (JLabel) find(frame, "fallbackDesc");
        check(fbTitle != null && "锁屏后继续连接（RDP）".equals(fbTitle.getText()), "卡片标题改为「锁屏后继续连接（RDP）」");
        String fbDescPlain = fbDesc == null ? "" : fbDesc.getText().replace("<br>", "").replaceAll("<[^>]+>", "");
        check(fbDescPlain.contains("对方锁屏时") && fbDescPlain.contains("Windows 账号") && fbDescPlain.contains("继续连接"),
            "卡片说明文案正确（" + fbDescPlain + "）");
        check(!keep.isSelected(), "全新配置下锁屏降级进入开关默认关闭");
        check(find(frame, "keepPill") == null, "首页已去掉保活运行状态卡/状态胶囊");
        boolean hasManualKeepBtn = false;
        for (String t : texts(frame)) if (t.contains("启动保活") || t.contains("停止保活") || t.contains("会话保活")) hasManualKeepBtn = true;
        check(!hasManualKeepBtn, "首页没有手动「启动保活/停止保活」按钮与「会话保活」文案");
        check(!app.shell.connectPage.keepUser.isShowing() && !app.shell.connectPage.keepPass.isShowing(), "开关关闭时隐藏 Windows 用户名/密码输入");

        edt(keep::doClick);
        Thread.sleep(450);
        check(keep.isSelected(), "锁屏降级进入开关打开");
        check(app.shell.connectPage.keepUser.isShowing() && app.shell.connectPage.keepPass.isShowing(), "开关打开后展开 Windows 用户名/密码");
        check(!app.shell.connectPage.keepUser.field().getText().isEmpty(), "用户名为可见文本框");
        check(app.shell.connectPage.keepPass.field() instanceof javax.swing.JPasswordField
            && ((javax.swing.JPasswordField) app.shell.connectPage.keepPass.field()).getEchoChar() != 0, "密码为掩码框");
        edt(() -> { app.shell.connectPage.keepUser.setValue("xk"); app.shell.connectPage.keepPass.setValue("RdpPass!123"); });
        Thread.sleep(950);
        check(app.cfg.keepaliveEnabled, "开关状态写入配置 keepaliveEnabled");
        shot(frame, "03_main_fallback_on.png");
        edt(keep::doClick);
        Thread.sleep(350);
        check(!keep.isSelected() && !app.shell.connectPage.keepPass.isShowing(), "关闭开关后隐藏密码输入");
        check("RdpPass!123".equals(app.cfg.getKeepPassword()) && "xk".equals(app.cfg.keepUser), "开关关闭后账号密码仍保存在本地配置");
        check(!app.cfg.keepaliveEnabled, "关闭状态写入配置");

        // ---------- settings ----------
        AbstractButton navSettings = (AbstractButton) find(frame, "navSettings");
        edt(navSettings::doClick);
        Thread.sleep(600);
        check("settings".equals(app.shell.currentPage()), "进入设置页");
        check(find(frame, "defaultQuality") != null && find(frame, "autoStartSwitch") != null && find(frame, "traySwitch") != null, "设置页含默认画质/开机自启/托盘项");
        Component fsPath = find(frame, "fileSharePath");
        Component fsRestrict = find(frame, "fileShareChoose");
        Component fsWhole = find(frame, "fileShareClose");
        check(fsPath instanceof JLabel && ((JLabel) fsPath).isShowing()
            && "整台电脑（所有磁盘，不限制）".equals(((JLabel) fsPath).getText())
            && fsRestrict instanceof AbstractButton && "限制到文件夹…".equals(((AbstractButton) fsRestrict).getText())
            && fsRestrict.isEnabled()
            && fsWhole instanceof AbstractButton && "恢复整机访问".equals(((AbstractButton) fsWhole).getText())
            && !fsWhole.isEnabled()
            && app.cfg.effectiveFileShareRoot().isEmpty() && !app.cfg.fileShareRestricted(),
            "设置页文件访问行默认「整台电脑（所有磁盘，不限制）」+ 限制到文件夹… + 恢复整机访问（整机时禁用）");
        Component updBtn = find(frame, "btnCheckUpdate");
        check(updBtn != null && updBtn.isShowing() && updBtn instanceof AbstractButton, "设置页含「检查更新」按钮（当前版本 " + Theme.VERSION + "）");
        check(((AbstractButton) find(frame, "defaultQuality")).getText().equals("1080P 30 帧"), "设置页默认画质显示 1080P 30 帧");
        checkTextsDoNotContain(frame, "服务器", "设置页不出现服务器地址/修改入口");
        shot(frame, "04_settings.png");

        // ---------- devices ----------
        AbstractButton navDevices = (AbstractButton) find(frame, "navDevices");
        edt(navDevices::doClick);
        Thread.sleep(600);
        check("devices".equals(app.shell.currentPage()), "进入设备页");
        check(find(frame, "devicesMsg") != null && ((JLabel) find(frame, "devicesMsg")).getText().contains("登录"), "本地模式设备页提示登录");
        // device-list 「文件」 entry (offline): fake device row + prompt/connect seams (no signaling/WebRTC)
        JsonObject fakeDev = new JsonObject();
        fakeDev.addProperty("id", "392817540"); fakeDev.addProperty("name", "书房电脑"); fakeDev.addProperty("online", true); fakeDev.addProperty("rdpPort", 15000);
        JsonArray fakeDevs = new JsonArray();
        fakeDevs.add(fakeDev);
        edt(() -> app.shell.devicesPage.renderForTest(fakeDevs));
        Thread.sleep(200);
        Component filesBtn = find(frame, "files-392817540");
        check(filesBtn instanceof AbstractButton && filesBtn.isShowing() && "文件".equals(((AbstractButton) filesBtn).getText()),
            "设备列表每台设备带「文件」入口（设备卡片内直接发起仅文件连接，无需进入远程控制画面）");
        final String[][] fo = new String[2][];
        edt(() -> {
            app.setFileOnlyPromptForTest((devId, devName) -> { fo[0] = new String[] { devId, devName }; return "654321"; });
            app.setFileOnlyConnectHookForTest((peer, code) -> fo[1] = new String[] { peer, code });
        });
        edt(() -> ((AbstractButton) filesBtn).doClick());
        Thread.sleep(150);
        check(fo[0] != null && "392817540".equals(fo[0][0]) && "书房电脑".equals(fo[0][1]),
            "点击设备「文件」：请求输入配对码（设备 ID/名称=" + (fo[0] == null ? "null" : fo[0][0] + "/" + fo[0][1]) + "）");
        check(fo[1] != null && "392817540".equals(fo[1][0]) && "654321".equals(fo[1][1]),
            "输入 6 位配对码后触发仅文件连接（fileOnly 流程：peer=392817540, code=654321）");
        edt(() -> { app.setFileOnlyPromptForTest(null); app.setFileOnlyConnectHookForTest(null); });
        shot(frame, "05_devices.png");
        Component connBtn = find(frame, "connect-392817540");
        check(connBtn instanceof AbstractButton && connBtn.isShowing() && "连接".equals(((AbstractButton) connBtn).getText()),
            "设备列表每台设备带「连接」入口（设备卡片内直接远程控制）");
        check(find(frame, "more-392817540") instanceof AbstractButton && ((AbstractButton) find(frame, "more-392817540")).isShowing(),
            "解绑收进设备卡「⋯」更多菜单（带二次确认）");
        edt(() -> ((AbstractButton) connBtn).doClick());
        Thread.sleep(300);
        check("connect".equals(app.shell.currentPage()) && "392817540".equals(app.shell.connectPage.peerId.value()),
            "点击设备「连接」进入连接页并填入设备 ID（配对码仍由用户输入，原远程控制流程不变）");

        // ---------- register ----------
        edt(() -> app.showLogin());
        Thread.sleep(450);
        Ui.FlatButton goReg = (Ui.FlatButton) find(frame, "goRegister");
        edt(goReg::doClick);
        Thread.sleep(500);
        check("register".equals(app.currentView()), "进入注册页");
        check(app.register.username != null && app.register.email != null && app.register.password != null && app.register.confirm != null, "注册页含四字段");
        check(find(frame, "registerAgree") != null && find(frame, "registerSubmit") != null && find(frame, "goLogin") != null, "注册页含协议/提交/返回登录");
        final Component regLink = find(frame, "registerAgreementLink");
        check(regLink != null && regLink.isShowing(), "注册页含《用户协议》链接");
        if (regLink != null && regLink.isShowing()) {
            SwingUtilities.invokeLater(() -> regLink.dispatchEvent(new java.awt.event.MouseEvent(regLink,
                java.awt.event.MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(), 0, 5, 5, 1, false, java.awt.event.MouseEvent.BUTTON1)));
            Window regAgrDlg = waitForOwnedDialog(frame, "用户协议", 3000);
            check(regAgrDlg != null, "点击注册页协议链接打开同一份协议全文");
            if (regAgrDlg != null) {
                javax.swing.JTextPane rt = (javax.swing.JTextPane) find(regAgrDlg, "agreementDialogText");
                String rtText = "";
                if (rt != null) {
                    try { rtText = rt.getDocument().getText(0, rt.getDocument().getLength()); } catch (Exception ignore) { }
                }
                check(rtText.equals(Agreement.text()), "注册页协议弹窗与首次门槛文本完全一致");
                AbstractButton rc = (AbstractButton) find(regAgrDlg, "agreementDialogClose");
                if (rc != null) SwingUtilities.invokeLater(rc::doClick);
                Thread.sleep(350);
                check(waitForOwnedDialog(frame, "用户协议", 200) == null, "关闭注册页协议弹窗");
            }
        }
        checkTextsDoNotContain(frame, "服务器", "注册页不出现服务器地址");
        shot(frame, "06_register.png");

        // ---------- session UI preview ----------
        edt(() -> app.previewSessionForTest("392817540"));
        Thread.sleep(700);
        check("session".equals(app.currentView()), "会话界面可显示");
        check(find(frame, "sessionDisconnect") != null && ((JComponent) find(frame, "sessionDisconnect")).isShowing(), "会话工具条含断开");
        Component qMenu = find(frame, "qualityMenu");
        check(qMenu != null && qMenu.isShowing() && ((JComponent) qMenu).isEnabled(), "会话工具条含可用画质下拉菜单");
        check(find(frame, "sessionZoom") != null && find(frame, "sessionSound") != null && find(frame, "sessionKeyboard") != null, "会话工具条含缩放/声音/键盘");
        check(find(frame, "sessionFile") == null, "远程控制会话工具条不再有「文件」按钮（文件互传改由设备列表「文件」入口）");
        check(countTextFields(app.session) == 0, "会话界面没有底部文本输入条");
        JLabel codec = (JLabel) find(frame, "sessionCodec");
        check(codec != null && codec.getText().contains("1920×1080"), "会话信息显示编码与分辨率");
        check(!app.cfg.autoScreenOff, "Config autoScreenOff 默认 false");
        MonitorPower.testResult = true;
        check(MonitorPower.offForTest() && MonitorPower.onForTest(), "MonitorPower 测试钩子（不真关屏）可调用");
        Component scrBtn = find(frame, "sessionScreen");
        check(scrBtn == null, "1.7.3 会话工具条已移除「被控端息屏」按钮（取消被控端息屏功能）");
        edt(() -> app.session.setHostScreenState(true, true, ""));
        check(!app.session.hostScreenOffForTest(), "1.7.3 旧 screen_state 不再产生任何息屏状态（无入口，始终点亮）");
        edt(() -> app.session.setDisconnected("测试断开"));
        check(!app.session.hostScreenOffForTest(), "1.7.3 断开后仍为点亮状态");
        edt(() -> app.session.setConnected());
        Thread.sleep(150);
        MonitorPower.testResult = null;
        check(app.session.selectedQuality() == 1 && "1080P 30 帧".equals(app.session.qualityTierText()), "默认画质档位为 1080P 30 帧");
        check("自动".equals(((AbstractButton) qMenu).getText()), "自动模式下顶部画质按钮显示「自动」");
        java.util.List<String> preCapsLabels = app.session.availableTierLabelsForTest();
        check(preCapsLabels.size() == 3 && preCapsLabels.contains("720P 30 帧") && preCapsLabels.contains("1080P 30 帧")
            && preCapsLabels.contains("1080P 60 帧") && !preCapsLabels.contains("1080P 120 帧"),
            "未收到 caps 前画质列表保守显示 720P/1080P 30/60 三档：" + preCapsLabels);
        edt(() -> { app.session.setLatencyMs(23.4); app.session.setPacketLossPct(0.0); });
        Thread.sleep(160);
        JLabel latLabel = (JLabel) find(frame, "sessionLatency");
        check(latLabel != null && latLabel.getText().contains("延迟 23 ms") && latLabel.getText().contains("丢包 0.0%"),
            "顶部工具条显示延迟与丢包（" + (latLabel == null ? "null" : latLabel.getText()) + "）");
        check(app.session.handleText().startsWith("已连接 · 局域网 LAN · 23ms"), "小胶囊文案含精简延迟（" + app.session.handleText() + "）");

        // cursor channel: no cursor data yet → local cursor; a cursor message updates normalized position/visibility
        check(!app.session.cursorActiveForTest() && !app.session.cursorOverlayVisibleForTest(), "未收到 cursor 消息时不显示远端指针叠层（保持本机光标）");
        edt(() -> app.session.setRemoteCursor(640, 360, 1280, 720, true));
        check(app.session.cursorActiveForTest() && Math.abs(app.session.cursorXForTest() - 0.5) < 1e-6
            && Math.abs(app.session.cursorYForTest() - 0.5) < 1e-6 && app.session.remoteCursorVisibleForTest(), "cursor 消息归一化坐标正确（640/1280, 360/720 → 0.5, 0.5）");
        edt(() -> app.session.setRemoteCursor(1279, 719, 1280, 720, false));
        check(app.session.cursorXForTest() > 0.99 && app.session.cursorYForTest() > 0.99 && !app.session.remoteCursorVisibleForTest(), "cursor 可见性 v=false 被记录");

        // network status panel: toggle + values from RTT / frame delay / FPS / Mbps / loss / route
        edt(() -> { app.session.setNetVideoStats(59.8, 4.26); app.session.setFrameDelayMs(12.4); });
        Thread.sleep(150);
        AbstractButton netToggle = (AbstractButton) find(frame, "networkToggle");
        check(netToggle != null && netToggle.isShowing(), "工具条含「网络」网络状态开关");
        edt(netToggle::doClick);
        Thread.sleep(250);
        Component netPanel = find(frame, "networkPanel");
        check(netPanel != null && netPanel.isShowing(), "网络状态面板可展开");
        check("23 ms".equals(((JLabel) find(frame, "netRtt")).getText()), "面板 RTT 显示 23 ms（got " + ((JLabel) find(frame, "netRtt")).getText() + "）");
        check("12 ms".equals(((JLabel) find(frame, "netFrm")).getText()), "面板 frm 帧延迟显示 12 ms（got " + ((JLabel) find(frame, "netFrm")).getText() + "）");
        check("59.8".equals(((JLabel) find(frame, "netFps")).getText()), "面板 FPS 显示 59.8");
        check("4.26".equals(((JLabel) find(frame, "netMbps")).getText()), "面板 Mbps 显示 4.26");
        check("0.0%".equals(((JLabel) find(frame, "netLoss")).getText()), "面板 loss% 显示 0.0%");
        check("局域网 LAN".equals(((JLabel) find(frame, "netRoute")).getText()), "面板连接方式显示 局域网 LAN");
        shot(frame, "10_network_panel.png");
        edt(netToggle::doClick);
        Thread.sleep(200);
        check(!netPanel.isShowing(), "网络状态面板可收起");
        int toolbarPref = app.session.toolbarPreferredWidthForTest();
        check(toolbarPref <= 1156, "会话工具条完整宽度适配 1180 窗口（pref=" + toolbarPref + "）");
        shot(frame, "07_session.png");
        // ---------- 1.5.21 region mode: toolbar button, selection UI, region request, badge, full-screen, remember, reset
        edt(() -> { app.session.setHostScreenPixels(1920, 1080); app.session.regionPrepareForTest(); });
        Thread.sleep(250);
        Component regBtn = find(frame, "sessionRegion");
        check(regBtn instanceof AbstractButton && regBtn.isShowing() && "区域".equals(((AbstractButton) regBtn).getText()),
            "会话工具条含「区域」按钮（选区模式入口）");
        final com.google.gson.JsonArray regionSent = new com.google.gson.JsonArray();
        edt(() -> app.session.setRegionSendHookForTest(m -> regionSent.add(m.deepCopy())));
        edt(() -> ((AbstractButton) regBtn).doClick());
        Thread.sleep(150);
        check(app.session.regionSelectingForTest() && find(frame, "sessionRegion") != null, "点击「区域」进入选区模式（半透明遮罩 + 选区组件）");
        edt(() -> app.session.regionSelectForTest(0.10, 0.10, 0.11, 0.11));
        edt(() -> app.session.applyRegionSelectionForTest());
        Thread.sleep(120);
        check(regionSent.size() == 0 && app.session.regionSelectingForTest(), "选区过小（<64×64）→ 不发送 region、保持选区模式并提示");
        edt(() -> app.session.regionSelectForTest(0.25, 0.25, 0.5, 0.5));
        Thread.sleep(150);
        shot(frame, "15_region_select.png");
        edt(() -> app.session.applyRegionSelectionForTest());
        Thread.sleep(150);
        boolean regionMsgOk = regionSent.size() == 1 && "region".equals(regionSent.get(0).getAsJsonObject().get("t").getAsString())
            && regionSent.get(0).getAsJsonObject().get("x").getAsInt() == 480 && regionSent.get(0).getAsJsonObject().get("y").getAsInt() == 270
            && regionSent.get(0).getAsJsonObject().get("w").getAsInt() == 480 && regionSent.get(0).getAsJsonObject().get("h").getAsInt() == 270;
        check(regionMsgOk && !app.session.regionSelectingForTest(),
            "选区 (0.25..0.5, 0.25..0.5) @1920×1080 → 发送 {\"t\":\"region\",\"x\":480,\"y\":270,\"w\":480,\"h\":270}，退出选区模式（got " + (regionSent.size() == 0 ? "none" : regionSent.get(0)) + "）");
        check(app.session.regionBadgeShowingForTest() && app.session.regionBadgeTextForTest().contains("正在应用"), "请求发出后显示「正在应用区域…」徽标");
        edt(() -> app.session.onHostRegionState(480, 270, 480, 270, true, ""));
        Thread.sleep(150);
        check(app.session.regionActiveForTest() && "区域模式 · 480×270".equals(app.session.regionBadgeTextForTest())
            && app.session.regionFullShowingForTest() && find(frame, "regionFull") != null && find(frame, "regionBadge") != null,
            "收到 region_state active:true → 徽标「区域模式 · 480×270」+ 显示「全屏」按钮（got " + app.session.regionBadgeTextForTest() + "）");
        shot(frame, "15b_region_mode.png");
        edt(() -> ((AbstractButton) regBtn).doClick());
        Thread.sleep(120);
        double[] sel2 = app.session.regionSelectionForTest();
        check(app.session.regionSelectingForTest() && sel2 != null && Math.abs(sel2[0] - 0.25) < 1e-6 && Math.abs(sel2[2] - 0.5) < 1e-6,
            "再次进入选区模式：自动带入本次会话最后由主机确认的选区（" + (sel2 == null ? "null" : sel2[0] + ".." + sel2[2]) + "）");
        edt(() -> app.session.cancelRegionSelectionForTest());
        Thread.sleep(100);
        check(!app.session.regionSelectingForTest() && app.session.regionActiveForTest(), "Esc/取消选区：退出选区模式，保留已生效的区域");
        int sentBefore = regionSent.size();
        edt(() -> ((AbstractButton) find(frame, "regionFull")).doClick());
        Thread.sleep(150);
        com.google.gson.JsonObject fillMsg = regionSent.size() > sentBefore ? regionSent.get(regionSent.size() - 1).getAsJsonObject() : null;
        check(fillMsg != null && "region".equals(fillMsg.get("t").getAsString()) && fillMsg.get("x").getAsInt() == 0 && fillMsg.get("y").getAsInt() == 0
            && fillMsg.get("w").getAsInt() == 0 && fillMsg.get("h").getAsInt() == 0,
            "点击「全屏」→ 发送 {\"t\":\"region\",\"x\":0,\"y\":0,\"w\":0,\"h\":0}");
        edt(() -> app.session.onHostRegionState(0, 0, 0, 0, false, ""));
        Thread.sleep(120);
        check(!app.session.regionActiveForTest() && !app.session.regionBadgeShowingForTest() && !app.session.regionFullShowingForTest(),
            "收到 region_state active:false → 退出区域模式：隐藏徽标与「全屏」，输入恢复全屏语义");
        edt(() -> ((AbstractButton) regBtn).doClick());
        Thread.sleep(100);
        edt(() -> app.session.regionSelectForTest(0.2, 0.2, 0.4, 0.4));
        edt(() -> app.session.applyRegionSelectionForTest());
        Thread.sleep(120);
        edt(() -> app.session.onHostRegionState(0, 0, 0, 0, false, "当前画面模式不支持局部区域"));
        Thread.sleep(150);
        Component rn = find(frame, "regionNotice");
        check(!app.session.regionActiveForTest() && !app.session.regionBadgeShowingForTest() && rn instanceof JLabel && ((JLabel) rn).isShowing()
            && ((JLabel) rn).getText().contains("不支持局部区域"),
            "主机拒绝（injector/native 不支持裁剪，active:false + err）→ 保持全屏 + 提示「当前画面模式不支持局部区域」");
        // 断线恢复全屏
        edt(() -> app.session.setDisconnected("测试断开"));
        Thread.sleep(150);
        check(!app.session.regionActiveForTest() && !app.session.regionSelectingForTest() && !app.session.regionBadgeShowingForTest()
            && !app.session.regionFullShowingForTest(), "断线/退出：清除区域状态、徽标、选区（恢复全屏，下次连接从全屏开始）");
        edt(() -> { app.session.setRegionSendHookForTest(null); app.previewSessionForTest("392817540"); });
        Thread.sleep(500);


        // host-side clamp rules (pure function used by HostEngine.applyQuality)
        int[] hostClamp;
        hostClamp = HostEngine.clampQuality(false, 120, 1920, 1080);
        check(hostClamp[0] == 120 && hostClamp[1] == 1920 && hostClamp[2] == 1080, "HostEngine 正常模式接受 1080P 120（1920x1080@120）");
        hostClamp = HostEngine.clampQuality(true, 120, 3840, 2160);
        check(hostClamp[0] == 60 && hostClamp[1] == 1920 && hostClamp[2] == 1080, "HostEngine 保活/RDP 模式将 4K120 限制为 1080P 60");
        hostClamp = HostEngine.clampQuality(false, 30, 1280, 720);
        check(hostClamp[0] == 30 && hostClamp[1] == 1280 && hostClamp[2] == 720, "HostEngine 正常模式接受 720P 30（1280x720）");
        hostClamp = HostEngine.clampQuality(true, 60, 1280, 720);
        check(hostClamp[0] == 60 && hostClamp[1] == 1280 && hostClamp[2] == 720, "HostEngine 保活/RDP 模式接受 720P 60 上限");

        // adaptive (loss-driven) state machine — pure function tests
        HostEngine.AutoState as = new HostEngine.AutoState();
        check(HostEngine.autoTuneStep(as, 10.0, 1000L, 2) && as.fpsLimited && !as.lowBitrate && as.resStepsDown == 0, "自适应 8%%<loss：帧率限制 30");
        check(!HostEngine.autoTuneStep(as, 9.0, 2000L, 2), "自适应 loss 9%% 再次评估保持当前状态");
        check(HostEngine.autoTuneStep(as, 16.0, 3000L, 2) && as.fpsLimited && as.resStepsDown == 1, "自适应 15%%<loss：分辨率降一档（1080P→900P）");
        check(HostEngine.autoTuneStep(as, 17.0, 4000L, 2) && as.resStepsDown == 2, "自适应 15%%<loss 再次：降到 720P 下限");
        check(HostEngine.autoTuneStep(as, 30.0, 5000L, 2) && as.lowBitrate && as.fpsLimited && as.resStepsDown == 2, "自适应 loss>25%%：低码率 + 低帧率 + 低分辨率");
        check(!HostEngine.autoTuneStep(as, 2.0, 6000L, 2), "自适应恢复：首次 loss<4%% 只开始计时");
        check(!HostEngine.autoTuneStep(as, 2.0, 12000L, 2), "自适应恢复：不足 10s 不回升");
        check(HostEngine.autoTuneStep(as, 2.0, 16000L, 2) && !as.lowBitrate && as.resStepsDown == 2, "自适应恢复：10s 好网络先解除低码率");
        check(HostEngine.autoTuneStep(as, 2.0, 26000L, 2) && as.resStepsDown == 1, "自适应恢复：再 10s 回升一档分辨率");
        check(HostEngine.autoTuneStep(as, 2.0, 36000L, 2) && as.resStepsDown == 0, "自适应恢复：再 10s 回到基础分辨率");
        check(HostEngine.autoTuneStep(as, 2.0, 46000L, 2) && !as.fpsLimited, "自适应恢复：最后解除帧率限制");
        check(!HostEngine.autoTuneStep(as, 2.0, 56000L, 2) && !as.fpsLimited && !as.lowBitrate && as.resStepsDown == 0, "自适应恢复后不越界（不超过用户档位）");
        check(HostEngine.resolutionLadder(1920, 1080).size() == 3 && HostEngine.resolutionLadder(1280, 720).size() == 1
            && HostEngine.resolutionLadder(3840, 2160).size() == 4, "分辨率阶梯：1080P→900P→720P；720P 保持；4K→1080P→900P→720P");
        check("720P 30".equals(HostEngine.tierLabel(30, 1280, 720)) && "900P 30".equals(HostEngine.tierLabel(30, 1600, 900))
            && "1080P 60".equals(HostEngine.tierLabel(60, 1920, 1080)) && "4K 120".equals(HostEngine.tierLabel(120, 3840, 2160)), "自适应档位标签格式正确");

        // ---- reliable no_screen preflight (WTS state / input desktop name / BitBlt) ----
        check(CaptureAvailability.isActiveState(0) && !CaptureAvailability.isActiveState(1) && !CaptureAvailability.isActiveState(4)
            && !CaptureAvailability.isActiveState(5), "WTS 状态判定：仅 WTSActive(0) 允许采集，Disconnected(4) 等拒绝");
        check(CaptureAvailability.isLockedDesktopName("Winlogon") && CaptureAvailability.isLockedDesktopName("winlogon01")
            && CaptureAvailability.isLockedDesktopName(" Winlogon ") && !CaptureAvailability.isLockedDesktopName("Default")
            && !CaptureAvailability.isLockedDesktopName("WinSta0\\Default") && !CaptureAvailability.isLockedDesktopName(null),
            "输入桌面名判定：Winlogon 前缀=锁屏；Default/其它不误判");
        boolean gdiAvail = GdiScreenCapturer.isCaptureAvailable();
        String blockedNow = CaptureAvailability.unavailableReason();
        print("本机桌面预检: WTSConnectState=" + CaptureAvailability.queryConnectState()
            + ", inputDesktop=" + CaptureAvailability.inputDesktopName()
            + ", isCaptureAvailable=" + gdiAvail + ", unavailableReason=" + (blockedNow == null ? "可采集" : blockedNow));
        check(blockedNow == null ? gdiAvail : !blockedNow.isEmpty(), "CaptureAvailability 预检结果自洽（可采集时 BitBlt 必成功，否则给出原因）");
        com.google.gson.JsonObject nsPayload = com.google.gson.JsonParser.parseString(HostEngine.noScreenPayload("电脑已锁屏或会话已断开")).getAsJsonObject();
        check("no_screen".equals(nsPayload.get("t").getAsString()) && "电脑已锁屏或会话已断开".equals(nsPayload.get("msg").getAsString()),
            "HostEngine 首帧验证失败 payload 为 {\"t\":\"no_screen\",\"msg\":...}");

        // ControllerEngine's real data-channel no_screen parser/callback path (no peer / no network)
        try {
            Config tc = new Config();
            tc.signalUrl = "ws://127.0.0.1:1/signal/ws";
            tc.id = "111222333"; tc.secret = "smoke-secret"; tc.name = "smoke-ctrl";
            SignalClient tsig = new SignalClient(tc);
            final String[] rReason = { null }, rMsg = { null }, dMsg = { null };
            final AtomicInteger dCount = new AtomicInteger();
            ControllerEngine ce = new ControllerEngine(tc, tsig, new ControllerEngine.Listener() {
                @Override public void onStatus(String text) { }
                @Override public void onConnected() { }
                @Override public void onDisconnected(String reason) { dCount.incrementAndGet(); dMsg[0] = reason; }
                @Override public void onVideo(dev.onvoid.webrtc.client.RemoteVideo video) { }
                @Override public void onTransport(String text) { }
                @Override public void onLog(String line) { }
                @Override public void onRejected(String reason, String message) { rReason[0] = reason; rMsg[0] = message; }
            });
            boolean handled = ce.handleNoScreenTextForTest("{\"t\":\"no_screen\",\"msg\":\"电脑已锁屏或会话已断开\"}");
            check(handled && "no_screen".equals(rReason[0]) && "电脑已锁屏或会话已断开".equals(rMsg[0])
                && dCount.get() == 1 && "电脑已锁屏或会话已断开".equals(dMsg[0]),
                "控制器数据通道收到 no_screen → 触发同一 no_screen 回调并断开（onRejected → onDisconnected）");
            boolean ignored = ce.handleNoScreenTextForTest("{\"t\":\"pong\",\"ts\":1}");
            check(!ignored, "非 no_screen 数据消息不误触发 no_screen 处理");
        } catch (Throwable t) {
            check(false, "控制器 no_screen 数据通道解析测试异常: " + t);
        }

        // ---- dynamic quality capabilities, 1440P tier, caps + remote + route filtering ----
        int[] caps = HostEngine.qualityCaps(false, 1920, 1080);
        check(caps[0] == 1920 && caps[1] == 1080 && caps[2] == 1920 && caps[3] == 1080 && caps[4] == 144,
            "Host 能力：1080p 屏正常模式 max=1920x1080@144（1.6.2 上限含 144）");
        caps = HostEngine.qualityCaps(true, 3840, 2160);
        check(caps[0] == 3840 && caps[1] == 2160 && caps[2] == 1920 && caps[3] == 1080 && caps[4] == 60,
            "Host 能力：RDP 模式 max=1080p@60（屏幕信息仍 4K）");
        caps = HostEngine.qualityCaps(false, 2560, 1440);
        check(caps[2] == 2560 && caps[3] == 1440 && caps[4] == 144, "Host 能力：1440p 屏正常模式 max=2560x1440@144");
        hostClamp = HostEngine.clampQuality(false, 144, 1920, 1080);
        check(hostClamp[0] == 144 && hostClamp[1] == 1920 && hostClamp[2] == 1080, "HostEngine 正常模式接受 1080P 144（1920x1080@144）");
        hostClamp = HostEngine.clampQuality(false, 200, 1920, 1080);
        check(hostClamp[0] == 144, "HostEngine 正常模式 fps 上限 144（超过则 clamp 到 144）");
        // ---- 1.6.4 game mode pure logic (no window/process needed) ----
        check(HostEngine.isGameProcess("Game.exe") && HostEngine.isGameProcess("C:\\Games\\eldenring.exe") && HostEngine.isGameProcess("cs2.exe"),
            "游戏进程判定：游戏 exe 命中（大小写/全路径）");
        check(!HostEngine.isGameProcess("explorer.exe") && !HostEngine.isGameProcess("chrome.exe") && !HostEngine.isGameProcess("winword.exe")
            && !HostEngine.isGameProcess("javaw.exe") && !HostEngine.isGameProcess("妍宇远程.exe") && !HostEngine.isGameProcess(""), "游戏进程判定：外壳/浏览器/办公/本程序/空名排除");
        check(HostEngine.isFullscreenRect(0, 0, 1920, 1080, 1920, 1080) && HostEngine.isFullscreenRect(-8, -8, 1928, 1088, 1920, 1080)
            && !HostEngine.isFullscreenRect(100, 100, 1380, 820, 1920, 1080) && !HostEngine.isFullscreenRect(0, 0, 1280, 720, 1920, 1080),
            "全屏矩形判定：覆盖屏幕/无边框(-8)/窗口化/小窗口");
        check(HostEngine.isGameWindow("game.exe", 0, 0, 1920, 1080, 1920, 1080, 2) && HostEngine.isGameWindow("game.exe", 100, 100, 700, 500, 1920, 1080, 3)
            && !HostEngine.isGameWindow("chrome.exe", 0, 0, 1920, 1080, 1920, 1080, 3) && !HostEngine.isGameWindow("game.exe", 100, 100, 700, 500, 1920, 1080, 2),
            "游戏窗口判定：全屏矩形或 D3D 全屏状态(3) + 排除名单");
        // ---- 1.7.3 per-window rendering pure logic ----
        check(HostEngine.isCapturableWindow(true, false, false, false, false, "Notepad", 1234, 999),
            "窗口过滤：可见/非最小化/非cloaked/非工具窗/非owned/有标题/非本进程 → 可捕获");
        check(!HostEngine.isCapturableWindow(false, false, false, false, false, "t", 1234, 999)
            && !HostEngine.isCapturableWindow(true, true, false, false, false, "t", 1234, 999)
            && !HostEngine.isCapturableWindow(true, false, true, false, false, "t", 1234, 999)
            && !HostEngine.isCapturableWindow(true, false, false, true, false, "t", 1234, 999)
            && !HostEngine.isCapturableWindow(true, false, false, false, true, "t", 1234, 999)
            && !HostEngine.isCapturableWindow(true, false, false, false, false, "", 1234, 999)
            && !HostEngine.isCapturableWindow(true, false, false, false, false, "t", 999, 999)
            && !HostEngine.isCapturableWindow(true, false, false, false, false, "t", 0, 999),
            "窗口过滤：不可见/最小化/cloaked/工具窗/owned/空标题/本进程/非法PID 均排除");
        com.google.gson.JsonObject wm = new com.google.gson.JsonObject();
        wm.addProperty("x", 0.5); wm.addProperty("y", 0.5); wm.addProperty("relTo", "region");
        check(HostEngine.regionRelMoveToScreen(wm, 100, 200, 800, 600, 1920, 1080).get("x").getAsDouble() == (100 + 0.5 * 800) / 1920.0,
            "窗口输入映射：relTo=region 的 nx,ny 映射为整屏 0..1（winX + nx*winW）/ screenW");


        hostClamp = HostEngine.clampQuality(false, 60, 2560, 1440);
        check(hostClamp[0] == 60 && hostClamp[1] == 2560 && hostClamp[2] == 1440, "HostEngine 正常模式接受 1440P 60（2560x1440）");
        hostClamp = HostEngine.clampQuality(false, 120, 2560, 1440);
        check(hostClamp[0] == 120 && hostClamp[1] == 2560 && hostClamp[2] == 1440, "HostEngine 正常模式接受 1440P 120（2560x1440）");
        hostClamp = HostEngine.clampQuality(true, 120, 2560, 1440);
        check(hostClamp[0] == 60 && hostClamp[1] == 1920 && hostClamp[2] == 1080, "HostEngine RDP 模式将 1440P 120 限制为 1080P 60");
        check("1440P 60".equals(HostEngine.tierLabel(60, 2560, 1440)) && "1440P 120".equals(HostEngine.tierLabel(120, 2560, 1440))
            && "1080P 120".equals(HostEngine.tierLabel(120, 1920, 1080)) && "4K 120".equals(HostEngine.tierLabel(120, 3840, 2160)),
            "档位标签含 1440P 60/120");
        check(HostEngine.resolutionLadder(2560, 1440).size() == 4, "1440P 自适应分辨率阶梯：2560→1080→900→720");

        // 1080p screen, normal LAN: 4 tiers (720P30, 1080P30/60/120); no 1440P/4K
        edt(() -> app.session.setQualityState(1920, 1080, 30, false, "wgc", false, "1080P 30", 1920, 1080, 1920, 1080, 120));
        Thread.sleep(150);
        java.util.List<String> l1080 = app.session.availableTierLabelsForTest();
        check(l1080.size() == 4 && l1080.contains("1080P 120 帧") && !l1080.contains("1440P 60 帧") && !l1080.contains("4K 120 帧"),
            "1080P 屏+局域网：按 caps 过滤为 4 档（无 1440P/4K）：" + l1080);
        edt(() -> app.session.chooseQualityTierForTest(3));
        Thread.sleep(150);
        check(app.session.selectedQuality() == 3 && "1080P 120 帧".equals(app.session.qualityTierText()), "正常模式可切换 1080P 120 帧");
        check("1080P 120 帧".equals(((AbstractButton) find(frame, "qualityMenu")).getText()), "顶部显示 1080P 120 帧");

        // 1440p screen caps over LAN: 6 tiers (through 1440P 120), 4K filtered
        edt(() -> app.session.setQualityState(1920, 1080, 30, false, "wgc", false, "1080P 30", 2560, 1440, 2560, 1440, 120));
        Thread.sleep(150);
        java.util.List<String> l1440 = app.session.availableTierLabelsForTest();
        check(l1440.size() == 6 && l1440.contains("1440P 60 帧") && l1440.contains("1440P 120 帧") && !l1440.contains("4K 120 帧"),
            "1440P 屏+局域网：新增 1440P 60/120，4K 因屏不够被过滤：" + l1440);
        edt(() -> app.session.chooseQualityTierForTest(5));
        Thread.sleep(150);
        check(app.session.selectedQuality() == 5 && "1440P 120 帧".equals(app.session.qualityTierText()), "1440P 屏可选 1440P 120 帧");
        shot(frame, "07b_session_1440_tiers.png");

        // 4K screen caps over LAN: all 7 tiers
        edt(() -> app.session.setQualityState(1920, 1080, 30, false, "wgc", false, "1080P 30", 3840, 2160, 3840, 2160, 120));
        Thread.sleep(150);
        java.util.List<String> l4k = app.session.availableTierLabelsForTest();
        check(l4k.size() == 7 && l4k.contains("4K 120 帧"), "4K 屏+局域网：提供 7 档（含 4K 120）");
        edt(() -> app.session.chooseQualityTierForTest(6));
        Thread.sleep(150);
        check(app.session.selectedQuality() == 6 && "4K 120 帧".equals(app.session.qualityTierText()), "4K 屏可选 4K 120 帧");

        // TURN relay: capped at 1080P/60 even on 4K caps; fallback to highest allowed = 1080P60
        final int fbT = app.session.qualityFallbackCountForTest();
        edt(() -> app.session.setTransport("中继 (TURN)"));
        Thread.sleep(200);
        java.util.List<String> relayLabels = app.session.availableTierLabelsForTest();
        check(relayLabels.size() == 3 && relayLabels.contains("1080P 60 帧") && !relayLabels.contains("1080P 120 帧")
            && !relayLabels.contains("1440P 60 帧") && !relayLabels.contains("4K 120 帧"),
            "TURN 中继：画质上限 1080P/60，仅 3 档：" + relayLabels);
        check(app.session.selectedQuality() == 2 && "1080P 60 帧".equals(app.session.qualityTierText())
            && app.session.qualityFallbackCountForTest() > fbT, "TURN 中继：4K 档回退到允许的最高 1080P 60 帧");
        edt(() -> app.session.chooseQualityTierForTest(6));
        Thread.sleep(120);
        check(app.session.selectedQuality() == 2, "TURN 中继下选择 4K 档被忽略");
        check(app.session.preferredQualityForTest() == 6, "用户原选 4K 档被保留以便路由恢复");
        shot(frame, "07c_session_relay_tiers.png");

        // back to LAN: preferred 4K tier automatically restored
        edt(() -> app.session.setTransport("局域网 (LAN)"));
        Thread.sleep(200);
        check(app.session.availableTierLabelsForTest().size() == 7 && app.session.selectedQuality() == 6
            && "4K 120 帧".equals(app.session.qualityTierText()), "回到局域网后恢复 7 档并回到用户原选 4K");
        edt(() -> app.session.setTransport("直连 (P2P)"));
        Thread.sleep(150);
        check(app.session.availableTierLabelsForTest().size() == 7, "P2P 直连同样放开到主机 7 档能力");

        // RDP/keepalive mode: only <=1080P/60 even if caps claim larger
        edt(() -> app.session.setQualityState(1920, 1080, 60, true, "gdi", false, "1080P 60", 3840, 2160, 3840, 2160, 60));
        Thread.sleep(200);
        java.util.List<String> remoteLabels = app.session.availableTierLabelsForTest();
        check(remoteLabels.size() == 3 && remoteLabels.contains("1080P 60 帧") && !remoteLabels.contains("1080P 120 帧")
            && !remoteLabels.contains("1440P 60 帧") && !remoteLabels.contains("4K 120 帧"),
            "RDP 模式仅 720P30/1080P30/1080P60 三档：" + remoteLabels);
        edt(() -> app.session.chooseQualityTierForTest(3));
        Thread.sleep(100);
        check(app.session.selectedQuality() == 2, "RDP 模式下选择 1080P 120 帧被忽略");
        edt(() -> app.session.chooseQualityTierForTest(4));
        Thread.sleep(100);
        check(app.session.selectedQuality() == 2, "RDP 模式下选择 1440P 60 帧被忽略");
        edt(() -> app.session.chooseQualityTierForTest(0));
        Thread.sleep(100);
        check(app.session.selectedQuality() == 0 && "720P 30 帧".equals(app.session.qualityTierText()), "RDP 模式可选 720P 30 帧");
        edt(() -> app.session.setQualityState(1280, 720, 30, true, "gdi", false, "720P 30", 3840, 2160, 3840, 2160, 60));
        Thread.sleep(150);
        check("720P 30 帧".equals(((AbstractButton) find(frame, "qualityMenu")).getText()), "RDP 模式顶部显示 720P 30 帧");
        shot(frame, "07b_session_remote_tiers.png");

        // back to normal console + 1080p caps: 4 tiers
        edt(() -> app.session.setQualityState(1920, 1080, 120, false, "wgc", false, "1080P 120", 1920, 1080, 1920, 1080, 120));
        Thread.sleep(150);
        check(app.session.availableTierLabelsForTest().size() == 4, "回到 1080P 屏正常模式：恢复 4 档列表");
        edt(() -> app.session.chooseQualityTierForTest(3));
        Thread.sleep(120);
        edt(() -> app.session.setQualityState(1920, 1080, 120, false, "wgc", false, "1080P 120", 1920, 1080, 1920, 1080, 120));
        Thread.sleep(120);
        check(app.session.selectedQuality() == 3 && "1080P 120 帧".equals(app.session.qualityTierText()), "quality_state 1920x1080@120 回显 1080P 120 帧");

        // 4K screen caps normal: 7 tiers; host echoes 4K 120
        edt(() -> app.session.setQualityState(3840, 2160, 120, false, "wgc", false, "4K 120", 3840, 2160, 3840, 2160, 120));
        Thread.sleep(150);
        edt(() -> app.session.chooseQualityTierForTest(6));
        Thread.sleep(120);
        edt(() -> app.session.setQualityState(3840, 2160, 120, false, "wgc", false, "4K 120", 3840, 2160, 3840, 2160, 120));
        Thread.sleep(120);
        check(app.session.selectedQuality() == 6 && "4K 120 帧".equals(app.session.qualityTierText()), "quality_state 3840x2160@120 回显 4K 120 帧");

        // back to 1080p screen; preferred 4K (unavailable) falls back to highest allowed 1080P 120
        edt(() -> app.session.setQualityState(1920, 1080, 30, false, "wgc", false, "1080P 30", 1920, 1080, 1920, 1080, 120));
        Thread.sleep(150);
        check(app.session.preferredQualityForTest() == 6 && app.session.selectedQuality() == 3
            && "1080P 120 帧".equals(app.session.qualityTierText()), "4K 档在 1080P 屏不可用：回退到允许的最高 1080P 120，原选保留");
        edt(() -> app.session.chooseQualityTierForTest(1));
        Thread.sleep(120);
        edt(() -> app.session.setQualityState(1920, 1080, 30, false, "wgc", false, "1080P 30", 1920, 1080, 1920, 1080, 120));
        Thread.sleep(120);
        check(app.session.selectedQuality() == 1 && "1080P 30 帧".equals(app.session.qualityTierText()), "切回 1080P 30 帧并回显");

        // host adaptive downgrade report: auto=true keeps user's selected tier, menu shows "自动 · 实际档位"
        edt(() -> app.session.chooseQualityTierForTest(2)); // user tier 1080P 60
        Thread.sleep(120);
        edt(() -> app.session.setQualityState(1280, 720, 30, false, "gdi", true, "720P 30", 1920, 1080, 1920, 1080, 120));
        Thread.sleep(180);
        check(app.session.selectedQuality() == 2, "auto=true 不修改用户选择的档位（仍为 1080P 60 帧）");
        check("自动 · 720P 30".equals(app.session.qualityMenuDisplayLabel())
            && "自动 · 720P 30".equals(((AbstractButton) find(frame, "qualityMenu")).getText()), "控制端显示「自动 · 720P 30」（got " + app.session.qualityMenuDisplayLabel() + "）");
        edt(() -> app.session.setQualityState(1920, 1080, 60, false, "gdi", false, "1080P 60", 1920, 1080, 1920, 1080, 120));
        Thread.sleep(180);
        check(app.session.qualityMenuDisplayLabel().equals("1080P 60 帧")
            && app.session.selectedQuality() == 2, "host 恢复 auto=false 后显示用户档位 1080P 60 帧");
        edt(() -> { app.session.chooseQualityTierForTest(1); app.session.setQualityState(1920, 1080, 30, false, "wgc", false, "1080P 30", 1920, 1080, 1920, 1080, 120); });
        Thread.sleep(150);

        // ---- grouped non-modal quality popover (auto / resolution / fps / current line) ----
        edt(() -> app.session.setTransport("局域网 (LAN)"));
        Thread.sleep(120);
        edt(() -> app.session.setQualityState(1920, 1080, 30, false, "wgc", false, "1080P 30", 2560, 1440, 2560, 1440, 120));
        Thread.sleep(150);
        if (!app.session.autoModeForTest()) {
            edt(() -> ((AbstractButton) find(frame, "qualityAutoSwitch")).doClick());
            Thread.sleep(200);
        }
        edt(() -> app.session.toggleQualityPopover());
        Thread.sleep(220);
        check(app.session.qualityPopoverVisibleForTest() && find(frame, "qualityPopover") != null && find(frame, "qualityPopover").isShowing(),
            "点击画质按钮打开非模态分组浮层（锚在工具条旁）");
        SessionView.QualityOption po720 = (SessionView.QualityOption) find(frame, "qualityRes-720P");
        SessionView.QualityOption po1080 = (SessionView.QualityOption) find(frame, "qualityRes-1080P");
        SessionView.QualityOption po1440 = (SessionView.QualityOption) find(frame, "qualityRes-1440P");
        SessionView.QualityOption po4k = (SessionView.QualityOption) find(frame, "qualityRes-4K");
        SessionView.QualityOption pf30 = (SessionView.QualityOption) find(frame, "qualityFps-30");
        SessionView.QualityOption pf60 = (SessionView.QualityOption) find(frame, "qualityFps-60");
        SessionView.QualityOption pf120 = (SessionView.QualityOption) find(frame, "qualityFps-120");
        check(po720 != null && po1080 != null && po1440 != null && po4k != null && pf30 != null && pf60 != null && pf120 != null,
            "浮层包含分组分辨率 720P/1080P/2K(1440P)/4K 与帧率 30/60/120");
        check(po1440.title.contains("2K") && po720.isEnabled() && po1080.isEnabled() && po1440.isEnabled(),
            "1440P 屏+LAN：720P/1080P/2K 可选");
        check(!po4k.isEnabled() && po4k.reason().contains("主机屏幕仅") && po4k.reason().contains("2K"),
            "4K 不在主机能力内：置灰并附原因「" + po4k.reason() + "」");
        check(pf30.isEnabled() && pf60.isEnabled() && pf120.isEnabled(), "1440P 屏+LAN：30/60/120 帧率可选");
        AbstractButton autoSw = (AbstractButton) find(frame, "qualityAutoSwitch");
        check(autoSw != null && autoSw.isShowing() && autoSw.isSelected() && app.session.autoModeForTest(), "浮层第一行含「自动」开关，默认开启");
        JLabel modeLabel = (JLabel) find(frame, "qualityModeLabel");
        check(modeLabel != null && modeLabel.getText().contains("自动"), "默认模式标签显示自动（推荐）");
        String curText = plainText(((JLabel) find(frame, "qualityCurrent")).getText());
        check(curText.contains("当前：") && curText.contains("1920×1080") && curText.contains("30fps")
            && curText.contains("H.264") && curText.contains("局域网"), "浮层底部当前行显示分辨率/帧率/编码/线路：" + curText);
        // click 2K: immediate effect, popover stays open, nearest legal fps (60)
        edt(po1440::doClick);
        Thread.sleep(180);
        check(app.session.selectedQuality() == 4 && "1440P 60 帧".equals(app.session.qualityTierText()) && !app.session.autoModeForTest(),
            "点击 2K 立即生效为 1440P 60（按当前 30fps 选最近合法组合）并切到手动");
        check(find(frame, "qualityPopover").isShowing() && modeLabel.getText().contains("手动"), "选档后浮层保持打开且模式标签显示「手动」");
        edt(pf120::doClick);
        Thread.sleep(180);
        check(app.session.selectedQuality() == 5 && "1440P 120 帧".equals(app.session.qualityTierText()),
            "点击 120 帧保持 2K 分辨率：1440P 120（按当前分辨率+帧率组合发送）");
        // turn auto on: 1440p LAN normal -> recommended 1440P 60
        edt(autoSw::doClick);
        Thread.sleep(220);
        check(app.session.autoModeForTest() && app.session.selectedQuality() == 4 && "1440P 60 帧".equals(app.session.qualityTierText()),
            "打开自动：LAN/P2P 且屏幕≥1440p → 自动推荐 1440P 60");
        check("自动".equals(((AbstractButton) find(frame, "qualityMenu")).getText()), "自动模式顶部画质按钮显示「自动」");
        edt(po4k::doClick);
        Thread.sleep(100);
        check(app.session.selectedQuality() == 4, "置灰的 4K 选项点击无效");
        // TURN: 2K/4K and 120fps disabled with reasons; auto recommends 1080P 30 (relay)
        edt(() -> app.session.setTransport("中继 (TURN)"));
        Thread.sleep(220);
        check(!po1440.isEnabled() && po1440.reason().contains("中继模式最高 1080P"), "TURN 下 2K 置灰并附原因「" + po1440.reason() + "」");
        check(!pf120.isEnabled() && pf120.reason().contains("中继模式最高 60fps"), "TURN 下 120fps 置灰并附原因「" + pf120.reason() + "」");
        check(app.session.autoModeForTest() && app.session.selectedQuality() == 1, "TURN 自动推荐 1080P 30");
        shot(frame, "07d_quality_popover.png");
        // manual fps 60 under TURN -> 1080P 60
        edt(pf60::doClick);
        Thread.sleep(180);
        check(app.session.selectedQuality() == 2 && "1080P 60 帧".equals(app.session.qualityTierText()) && !app.session.autoModeForTest(),
            "TURN 下点击 60 帧立即生效为 1080P 60");
        // close by re-clicking quality button
        edt(() -> app.session.toggleQualityPopover());
        Thread.sleep(180);
        check(!app.session.qualityPopoverVisibleForTest(), "再次点击画质按钮（或点外面）关闭浮层");
        // host auto downgrade indicator in current line
        edt(() -> app.session.toggleQualityPopover());
        Thread.sleep(180);
        edt(() -> app.session.setQualityState(1280, 720, 30, false, "gdi", true, "720P 30", 2560, 1440, 2560, 1440, 120));
        Thread.sleep(200);
        String autoCur = plainText(((JLabel) find(frame, "qualityCurrent")).getText());
        check(autoCur.contains("自动 · 720P 30") && autoCur.contains("当前：1280×720") && autoCur.contains("30fps")
            && autoCur.contains("H.264") && autoCur.contains("中继"), "host 自动降档时当前行显示「自动 · 720P 30」及当前画面信息：" + autoCur);
        shot(frame, "07e_quality_popover_auto.png");
        edt(() -> app.session.toggleQualityPopover());
        Thread.sleep(150);
        // restore manual 1080P 30 on 1080p caps for remaining UI tests
        edt(() -> app.session.setQualityState(1920, 1080, 30, false, "wgc", false, "1080P 30", 1920, 1080, 1920, 1080, 120));
        Thread.sleep(150);
        edt(() -> app.session.chooseQualityTierForTest(1));
        Thread.sleep(150);
        edt(() -> app.session.setTransport("局域网 (LAN)"));
        Thread.sleep(150);

        // collapsible toolbar: collapse leaves only the compact handle, clicking it expands again
        edt(() -> { app.session.setLatencyMs(23.0); app.session.setPacketLossPct(0.0); });
        Thread.sleep(150);
        edt(() -> ((AbstractButton) find(frame, "toolbarCollapse")).doClick());
        Thread.sleep(400);
        check(app.session.isToolbarCollapsed(), "会话工具条收起按钮生效");
        check(!((JComponent) find(frame, "sessionToolbar")).isShowing(), "收起后完整工具条隐藏");
        Component handleComp = find(frame, "toolbarHandle");
        check(handleComp != null && handleComp.isShowing(), "收起后保留小胶囊拉手");
        check("已连接 · 局域网 LAN · 23ms".equals(app.session.handleText()), "小胶囊显示「已连接 · 局域网 LAN · 23ms」（got " + app.session.handleText() + "）");
        shot(frame, "08_session_collapsed.png");
        edt(() -> ((AbstractButton) handleComp).doClick());
        Thread.sleep(400);
        check(!app.session.isToolbarCollapsed(), "点击小胶囊重新展开工具条");
        check(((JComponent) find(frame, "sessionToolbar")).isShowing()
            && ((JComponent) find(frame, "qualityMenu")).isShowing()
            && ((JComponent) find(frame, "sessionDisconnect")).isShowing()
            && ((JComponent) find(frame, "sessionSound")).isShowing()
            && ((JComponent) find(frame, "sessionKeyboard")).isShowing(), "展开后画质/断开/声音/键盘全部可用");
        // controls still functional after expanding (local toggles, no live host)
        AbstractButton soundToggle = (AbstractButton) find(frame, "sessionSound");
        String soundBefore = soundToggle.getText();
        edt(soundToggle::doClick);
        Thread.sleep(150);
        check(!soundBefore.equals(soundToggle.getText()), "展开后声音按钮仍可切换（" + soundBefore + " → " + soundToggle.getText() + "）");
        edt(soundToggle::doClick);
        Thread.sleep(120);

        // ---------- lock-screen fallback state machine (mock I/O; no VPS calls) ----------
        final FakeFallbackOps fake = new FakeFallbackOps();
        fake.statusState = "starting";
        edt(() -> app.setFallbackOpsForTest(fake));
        edt(() -> {
            if (!app.shell.connectPage.keepSwitch.isSelected()) app.shell.connectPage.keepSwitch.doClick();
            app.shell.connectPage.keepUser.setValue("xk");
            app.shell.connectPage.keepPass.setValue("RdpPass!123");
        });
        Thread.sleep(900);
        edt(() -> app.prepareFallbackTest("392817540", "123456"));
        Thread.sleep(250);
        edt(() -> {
            app.onCtrlRejected("no_screen", "对方电脑已锁屏，没有可采集的屏幕");
            app.onCtrlDisconnected("对方电脑已锁屏，没有可采集的屏幕");
        });
        boolean started = waitFor(() -> fake.starts.get() >= 1, 2500);
        Thread.sleep(250);
        check(started, "no_screen + 开关开 + 凭据全 → 自动调用 keepalive start");
        check(app.cfg.id.equals(fake.lastOwner) && "xk".equals(fake.lastUser) && "RdpPass!123".equals(fake.lastPass),
            "keepalive start 使用 owner=本机 ID、保存的 Windows 用户名/密码");
        check(app.isFallbackActiveForTest() && !app.isFallbackReconnectingForTest(), "锁屏拒绝后进入降级流程且未退出会话");
        check(app.session.watermarkTitleForTest().contains("正在切换到锁屏后的桌面"),
            "等待/降级状态卡显示「正在切换到锁屏后的桌面」（got " + app.session.watermarkTitleForTest() + "）");
        check(((JLabel) find(frame, "sessionStatus")).getText().contains("正在切换"), "顶部状态显示「正在切换…」");
        boolean polled = waitFor(() -> fake.statusCalls.get() >= 1, 3000);
        check(polled, "开始轮询 keepalive 状态（mock status）");
        shot(frame, "09_fallback_progress.png");
        fake.statusState = "running";
        boolean reconnected = waitFor(() -> fake.reconnects.get() >= 1, 3500);
        check(reconnected, "状态 running 后自动重新发起 connect");
        check(reconnected && "392817540".equals(fake.lastPeer) && "123456".equals(fake.lastCode), "重连复用原对方 ID 与配对码");
        check(app.isFallbackReconnectingForTest(), "running 后进入自动重连阶段");
        Thread.sleep(200);
        edt(app::onCtrlConnected);
        Thread.sleep(350);
        check(!app.isFallbackActiveForTest() && !app.isFallbackReconnectingForTest(), "重连成功后结束降级状态");
        check(app.isFallbackKeepaliveStartedForTest(), "连接成功后 RDP 保持运行（owned=true）");
        check(fake.stops.get() == 0, "连接成功时尚未调用 keepalive stop");
        check(((JLabel) find(frame, "sessionStatus")).getText().contains("已连接"), "重连成功后会话状态为已连接");
        edt(() -> app.onCtrlDisconnected("已手动断开"));
        Thread.sleep(750);
        check(fake.stops.get() == 1 && app.cfg.id.equals(fake.lastStopOwner), "会话结束自动调用 keepalive stop（owner=本机 ID）");
        check(!app.isFallbackKeepaliveStartedForTest(), "stop 后清空 owned 标记");
        check("shell".equals(app.currentView()), "断开后回到连接页");
        String logText = readLog();
        check(logText.contains("降级进入: 检测到锁屏 -> 启动 keepalive -> 轮询 -> 重连"), "日志记录完整降级链路（检测到锁屏 -> 启动 keepalive -> 轮询 -> 重连）");
        check(logText.contains("降级进入: RDP 运行中") && logText.contains("降级进入: 停止 keepalive"), "日志记录轮询成功与停止");

        // switch ON but password empty → prompt, no start
        final FakeFallbackOps fakeMissing = new FakeFallbackOps();
        edt(() -> app.setFallbackOpsForTest(fakeMissing));
        edt(() -> {
            if (!app.shell.connectPage.keepSwitch.isSelected()) app.shell.connectPage.keepSwitch.doClick();
            app.shell.connectPage.keepPass.setValue("");
        });
        Thread.sleep(900);
        edt(() -> app.prepareFallbackTest("392817540", "123456"));
        Thread.sleep(200);
        edt(() -> {
            app.onCtrlRejected("no_screen", "对方电脑已锁屏，没有可采集的屏幕");
            app.onCtrlDisconnected("对方电脑已锁屏，没有可采集的屏幕");
        });
        Thread.sleep(500);
        check(fakeMissing.starts.get() == 0, "开关开但密码为空 → 不自动启动 keepalive");
        check("shell".equals(app.currentView()), "缺凭据时返回连接页");
        String m1 = plainConnectMsg();
        check(m1.contains("对方电脑已锁屏") && m1.contains("锁屏后继续连接（RDP）") && m1.contains("Windows 账号密码"), "缺凭据时显示规定中文提示：" + m1);

        // switch OFF → prompt, no start and no stop
        final FakeFallbackOps fakeOff = new FakeFallbackOps();
        edt(() -> app.setFallbackOpsForTest(fakeOff));
        edt(() -> {
            if (app.shell.connectPage.keepSwitch.isSelected()) app.shell.connectPage.keepSwitch.doClick();
            app.shell.connectPage.keepPass.setValue("RdpPass!123");
        });
        Thread.sleep(900);
        edt(() -> app.prepareFallbackTest("392817540", "123456"));
        Thread.sleep(200);
        edt(() -> {
            app.onCtrlRejected("no_screen", "对方电脑已锁屏，没有可采集的屏幕");
            app.onCtrlDisconnected("对方电脑已锁屏，没有可采集的屏幕");
        });
        Thread.sleep(500);
        check(fakeOff.starts.get() == 0 && fakeOff.stops.get() == 0, "开关关 → 不启动 keepalive、也不调用 stop");
        String m2 = plainConnectMsg();
        check(m2.contains("对方电脑已锁屏") && m2.contains("锁屏后继续连接（RDP）") && m2.contains("Windows 账号密码"), "开关关时显示规定中文提示：" + m2);
        check("shell".equals(app.currentView()), "开关关时返回连接页");

        // other rejection reasons (bad_code) never trigger the fallback even when switch ON + credentials present
        final FakeFallbackOps fakeBad = new FakeFallbackOps();
        edt(() -> app.setFallbackOpsForTest(fakeBad));
        edt(() -> { if (!app.shell.connectPage.keepSwitch.isSelected()) app.shell.connectPage.keepSwitch.doClick(); });
        Thread.sleep(250);
        edt(() -> app.prepareFallbackTest("392817540", "123456"));
        Thread.sleep(200);
        edt(() -> {
            app.onCtrlRejected("bad_code", "配对码错误");
            app.onCtrlDisconnected("配对码错误");
        });
        Thread.sleep(500);
        check(fakeBad.starts.get() == 0 && fakeBad.stops.get() == 0, "bad_code 等其他拒绝原因不触发降级");
        check(plainConnectMsg().contains("配对码错误"), "bad_code 保持原提示");
        check("shell".equals(app.currentView()), "bad_code 后返回连接页");

        // no-first-frame timeout path with switch OFF: prompt only, no fallback start
        final FakeFallbackOps fakeNfOff = new FakeFallbackOps();
        edt(() -> app.setFallbackOpsForTest(fakeNfOff));
        edt(() -> { if (app.shell.connectPage.keepSwitch.isSelected()) app.shell.connectPage.keepSwitch.doClick(); });
        Thread.sleep(300);
        edt(() -> app.prepareFallbackTest("392817540", "123456"));
        Thread.sleep(200);
        edt(() -> {
            app.onCtrlNoFirstFrame("对方已连接，但还没收到画面（可能已锁屏或会话断开）");
            app.onCtrlDisconnected("对方已连接，但还没收到画面（可能已锁屏或会话断开）");
        });
        Thread.sleep(500);
        check(fakeNfOff.starts.get() == 0, "连接后 2.5s 无首帧 + 开关关 → 不启动降级");
        check("shell".equals(app.currentView()) && plainConnectMsg().contains("对方已连接，但还没收到画面"),
            "连接后无首帧显示规定提示：" + plainConnectMsg());

        // no-first-frame with switch ON: fallback starts once; if the downgraded connection also has no frame,
        // no second fallback is attempted and the owned keepalive is stopped.
        final FakeFallbackOps fakeNf = new FakeFallbackOps();
        fakeNf.statusState = "running";
        edt(() -> app.setFallbackOpsForTest(fakeNf));
        edt(() -> { if (!app.shell.connectPage.keepSwitch.isSelected()) app.shell.connectPage.keepSwitch.doClick(); });
        Thread.sleep(250);
        edt(() -> app.prepareFallbackTest("392817540", "123456"));
        Thread.sleep(200);
        edt(() -> {
            app.onCtrlNoFirstFrame("对方已连接，但还没收到画面（可能已锁屏或会话断开）");
            app.onCtrlDisconnected("对方已连接，但还没收到画面（可能已锁屏或会话断开）");
        });
        check(waitFor(() -> fakeNf.starts.get() >= 1, 2500), "连接后无首帧 + 开关开 → 自动启动降级进入");
        check(waitFor(() -> fakeNf.reconnects.get() >= 1, 3500), "无首帧降级：RDP running 后自动重新 connect");
        edt(app::onCtrlConnected);
        Thread.sleep(350);
        check(app.isFallbackKeepaliveStartedForTest() && !app.isFallbackActiveForTest(), "无首帧降级重连成功，RDP 保持运行");
        edt(() -> {
            app.onCtrlNoFirstFrame("对方已连接，但还没收到画面（可能已锁屏或会话断开）");
            app.onCtrlDisconnected("对方已连接，但还没收到画面（可能已锁屏或会话断开）");
        });
        Thread.sleep(750);
        check(fakeNf.starts.get() == 1 && fakeNf.reconnects.get() == 1, "每次连接只尝试一次降级（降级重连后仍无首帧不二次启动）");
        check(fakeNf.stops.get() == 1 && "shell".equals(app.currentView()), "降级重连后无首帧：停止本次启动的 keepalive 并返回连接页");
        check(plainConnectMsg().contains("对方已连接，但还没收到画面"), "降级重连后无首帧显示规定提示");
        edt(() -> app.setFallbackOpsForTest(null));

        // ---------- auto-bind helper (device list contains/missing local id) ----------
        com.google.gson.JsonObject devBody = com.google.gson.JsonParser.parseString(
            "{\"devices\":[{\"id\":\"392817540\",\"name\":\"desk\"},{\"id\":\"123123123\"}]}").getAsJsonObject();
        check(UiApp.hasDevice(devBody, "392817540") && !UiApp.hasDevice(devBody, app.cfg.id), "自动绑定判断：设备列表已含/不含本机 ID 的识别正确");

        // ---------- port mappings page + admin links (local mock API, no VPS/network) ----------
        final String mapOldBase = app.cfg.apiBase, mapOldToken = app.cfg.token, mapOldUser = app.cfg.username;
        final String mapOldEmail = app.cfg.email, mapOldRole = app.cfg.role;
        MockApiServer mock = null;
        try {
            mock = new MockApiServer();
            final MockApiServer mref = mock;
            final String base = "http://127.0.0.1:" + mock.port();
            edt(() -> {
                app.cfg.apiBase = base; app.cfg.token = "smoke-token"; app.cfg.username = "smokeuser";
                app.cfg.email = ""; app.cfg.role = "user"; app.shell.refreshAccount();
            });
            // ---- update manifest mock + update dialog/buttons (no real download/install) ----
            final UpdateManager.UpdateInfo[] gotUp = { null };
            ApiClient.latestUpdate(base, Theme.VERSION, new ApiClient.Cb() {
                @Override public void ok(com.google.gson.JsonObject body) { gotUp[0] = UpdateManager.parse(body); }
                @Override public void fail(String message) { }
            });
            check(waitFor(() -> gotUp[0] != null, 4000), "GET /api/v1/update/latest?platform=windows&version=...（mock 返回）");
            check(gotUp[0] != null && gotUp[0].hasUpdate && "1.6.0".equals(gotUp[0].version) && UpdateManager.isNewer(gotUp[0]),
                "更新接口解析：hasUpdate=true，1.6.0 比当前 " + Theme.VERSION + " 新");
            if (gotUp[0] != null) {
                SwingUtilities.invokeLater(() -> UpdateManager.showUpdateDialog(app, gotUp[0]));
                Window upDlg = waitForOwnedDialog(frame, "发现新版本 1.6.0", 3000);
                check(upDlg != null, "发现新版本时弹出更新对话框（标题/版本号）");
                if (upDlg != null) {
                    check(find(upDlg, "updateTitle") != null && ((JLabel) find(upDlg, "updateTitle")).getText().contains("1.6.0")
                        && find(upDlg, "updateMeta") != null && ((JLabel) find(upDlg, "updateMeta")).getText().contains("当前版本 " + Theme.VERSION),
                        "更新弹窗标题显示新版本，meta 显示「当前版本 … · 更新包 … MB」");
                    check(find(upDlg, "updateNotes") != null && ((javax.swing.JTextArea) find(upDlg, "updateNotes")).getText().contains("测试更新说明"),
                        "更新弹窗显示更新说明（圆角浅灰卡）");
                    check(((AbstractButton) find(upDlg, "updateDownload")).isShowing() && "下载并更新".equals(((AbstractButton) find(upDlg, "updateDownload")).getText()),
                        "更新弹窗初始态含主按钮「下载并更新」");
                    check(((AbstractButton) find(upDlg, "updateLater")).isShowing() && "稍后".equals(((AbstractButton) find(upDlg, "updateLater")).getText()),
                        "更新弹窗初始态含「稍后」按钮");
                    check(find(upDlg, "updateProgress") != null && find(upDlg, "updatePhase") != null && find(upDlg, "updateHint") != null,
                        "更新弹窗含进度条 / 阶段 / 校验说明区");
                    check(find(upDlg, "updateOpenPage") == null, "更新弹窗不含「打开下载页」（按设计稿改为下载/后台继续）");
                    shot(upDlg, "13_ipdate_dialog.png");
                    AbstractButton later = (AbstractButton) find(upDlg, "updateLater");
                    if (later != null) SwingUtilities.invokeLater(later::doClick);
                    Thread.sleep(350);
                    check(waitForOwnedDialog(frame, "发现新版本 1.6.0", 200) == null, "点击「稍后」关闭更新弹窗（不下载/不替换）");
                }
                // ---- ready state (verified package): 稍后 / 立即重启并更新
                java.io.File fakeZip = new java.io.File(cfgDir.getParentFile(), "update-ready-test.zip");
                try { java.nio.file.Files.write(fakeZip.toPath(), new byte[] { 1, 2, 3, 4 }); } catch (Exception ignore) { }
                SwingUtilities.invokeLater(() -> UpdateManager.showUpdateDialog(app, gotUp[0], fakeZip));
                Window rdyDlg = waitForOwnedDialog(frame, "更新已准备好", 3000);
                check(rdyDlg != null, "校验通过后进入第二态「更新已准备好」（不自动退出）");
                if (rdyDlg != null) {
                    check(find(rdyDlg, "updateTitle") != null && "更新已准备好".equals(((JLabel) find(rdyDlg, "updateTitle")).getText())
                        && find(rdyDlg, "updateNow") != null && ((AbstractButton) find(rdyDlg, "updateNow")).isShowing()
                        && "立即重启并更新".equals(((AbstractButton) find(rdyDlg, "updateNow")).getText()),
                        "就绪态标题「更新已准备好」+ 主按钮「立即重启并更新」");
                    check(find(rdyDlg, "updateLater") != null && ((AbstractButton) find(rdyDlg, "updateLater")).isShowing()
                        && "稍后".equals(((AbstractButton) find(rdyDlg, "updateLater")).getText())
                        && find(rdyDlg, "updateDownload") != null && !((AbstractButton) find(rdyDlg, "updateDownload")).isShowing(),
                        "就绪态提供「稍后」，不再显示「下载并更新」");
                    check(find(rdyDlg, "updateProgress") != null && ((javax.swing.JProgressBar) find(rdyDlg, "updateProgress")).getValue() == 1000
                        && find(rdyDlg, "updateCancel") != null && !((AbstractButton) find(rdyDlg, "updateCancel")).isShowing(),
                        "就绪态进度条 100%，不显示取消下载");
                    shot(rdyDlg, "13b_ipdate_ready.png");
                    AbstractButton rLater = (AbstractButton) find(rdyDlg, "updateLater");
                    if (rLater != null) SwingUtilities.invokeLater(rLater::doClick);
                    Thread.sleep(350);
                    check(waitForOwnedDialog(frame, "更新已准备好", 200) == null, "就绪态点击「稍后」关闭弹窗");
                    check(UpdateManager.pendingFile().isFile(), "「稍后」写入待安装标记 ready.json（下次启动继续提示）");
                    UpdateManager.clearPendingUpdate();
                }
                try { fakeZip.delete(); } catch (Exception ignore) { }
            }
            // manual check result is a non-modal dialog (never a system modal JOptionPane)
            SwingUtilities.invokeLater(() -> UpdateManager.showManualResult(app, "当前已是最新版本（" + Theme.VERSION + "）。", true));
            Window chkDlg = waitForOwnedDialog(frame, "检查更新", 2500);
            check(chkDlg instanceof javax.swing.JDialog && !((javax.swing.JDialog) chkDlg).isModal()
                && find(chkDlg, "updateCheckRetry") != null && find(chkDlg, "updateCheckClose") != null,
                "手动检查结果用非模态「检查更新」对话框（消息 + 重试/关闭），不是 JOptionPane");
            if (chkDlg != null) { SwingUtilities.invokeLater(chkDlg::dispose); Thread.sleep(200); }
            // ---- mandatory update: necessary-update banner, no later, close/ESC exits, only download/exit offered
            mref.mandatoryUpdate = true;
            final UpdateManager.UpdateInfo[] gotMand = { null };
            ApiClient.latestUpdate(base, Theme.VERSION, new ApiClient.Cb() {
                @Override public void ok(com.google.gson.JsonObject body) { gotMand[0] = UpdateManager.parse(body); }
                @Override public void fail(String message) { }
            });
            check(waitFor(() -> gotMand[0] != null, 4000) && gotMand[0].mandatory && gotMand[0].hasUpdate, "更新清单解析 mandatory=true");
            check(UpdateManager.shouldPrompt(gotMand[0]), "mandatory=true 时即使版本号未变也会强制提示");
            if (gotMand[0] != null) {
                SwingUtilities.invokeLater(() -> UpdateManager.showUpdateDialog(app, gotMand[0]));
                Window mDlg = waitForOwnedDialog(frame, "发现新版本 1.6.0", 3000);
                check(mDlg != null, "必要更新弹窗标题为「发现新版本 1.6.0」");
                if (mDlg != null) {
                    check(((JLabel) find(mDlg, "updateTitle")).getText().contains("1.6.0"), "必要更新弹窗显示新版本号");
                    check(find(mDlg, "updateMandatoryWarn") != null
                        && ((JLabel) find(mDlg, "updateMandatoryWarn")).getText().contains("此版本为必要更新"),
                        "必要更新显示红色提示条「此版本为必要更新，完成后才能继续使用」");
                    check(find(mDlg, "updateDownload") != null && ((AbstractButton) find(mDlg, "updateDownload")).isShowing(),
                        "必要更新弹窗含「下载并更新」按钮");
                    check(find(mDlg, "updateLater") == null || !((JComponent) find(mDlg, "updateLater")).isShowing(),
                        "必要更新不提供「稍后」按钮（不能跳过）");
                    check(find(mDlg, "updateExit") != null && ((AbstractButton) find(mDlg, "updateExit")).isShowing(),
                        "必要更新提供「退出应用」按钮");
                    check(((javax.swing.JDialog) mDlg).getDefaultCloseOperation() == javax.swing.WindowConstants.DO_NOTHING_ON_CLOSE,
                        "必要更新窗口关闭走退出逻辑（DO_NOTHING_ON_CLOSE + WindowListener）");
                    shot(mDlg, "13c_ipdate_mandatory.png");
                    SwingUtilities.invokeLater(mDlg::dispose);
                    Thread.sleep(300);
                    check(waitForOwnedDialog(frame, "发现新版本 1.6.0", 200) == null, "必要更新弹窗测试关闭（真实关闭/ESC/退出均调用 closeApp）");
                }
            }
            mref.mandatoryUpdate = false;
            AbstractButton navMappingsBtn = (AbstractButton) find(frame, "navMappings");
            check(navMappingsBtn != null && navMappingsBtn.isShowing(), "侧边栏含「端口映射」导航项");
            edt(navMappingsBtn::doClick);
            check(waitFor(() -> find(frame, "mappingAlias-m1") != null, 5000), "端口映射页加载 GET /api/v1/mappings（mock）");
            check("mappings".equals(app.shell.currentPage()), "点击导航进入端口映射页");
            JLabel tunnelStateLbl = (JLabel) find(frame, "tunnelStatus");
            check(tunnelStateLbl != null && tunnelStateLbl.isShowing()
                && plainText(tunnelStateLbl.getText()).contains("本机隧道"), "端口映射页显示本机隧道状态行：" + (tunnelStateLbl == null ? "null" : plainText(tunnelStateLbl.getText())));
            String rowTexts = String.join(" | ", texts(find(frame, "mappingRow-m1")));
            check(rowTexts.contains("web") && "已启用".equals(pillText(frame, "mappingStatus-m1"))
                && "HTTP".equals(pillText(frame, "mappingProto-m1")), "映射行显示 alias/启用状态/协议");
            JLabel tunnelLbl = (JLabel) find(frame, "mappingTunnel-m1");
            JLabel urlLbl = (JLabel) find(frame, "mappingUrl-m1");
            JLabel sshLbl = (JLabel) find(frame, "mappingSsh-m1");
            check(tunnelLbl != null && "隧道端口 20000".equals(tunnelLbl.getText()), "映射行显示 tunnelPort 20000");
            check(urlLbl != null && (base + "/smokeuser/web/").equals(urlLbl.getText()), "映射行显示访问地址 <apiBase>/<username>/<alias>/（got " + (urlLbl == null ? "null" : urlLbl.getText()) + "）");
            check(sshLbl != null && ("ssh -R 20000:127.0.0.1:8080 <vps-user>@127.0.0.1:" + mref.port()).equals(sshLbl.getText()),
                "映射行显示可复制 ssh -R 命令（host 取自 apiBase）：" + (sshLbl == null ? "null" : sshLbl.getText()));
            JLabel rdpLbl = (JLabel) find(frame, "tunnelRdpPort-392817540");
            check(rdpLbl != null && "RDP 端口 15000".equals(rdpLbl.getText()), "我的隧道端口显示设备 rdpPort 15000");
            JLabel tssh = (JLabel) find(frame, "tunnelSsh-392817540");
            check(tssh != null && ("ssh -R 15000:127.0.0.1:3389 <vps-user>@127.0.0.1:" + mref.port()).equals(tssh.getText()),
                "我的隧道端口显示设备 ssh -R 3389 命令");
            AbstractButton whiteBtn = (AbstractButton) find(frame, "btnOpenWhiteAdmin");
            AbstractButton projBtn = (AbstractButton) find(frame, "btnOpenProjectAdmin");
            check(whiteBtn != null && whiteBtn.isShowing() && whiteBtn.isEnabled(), "端口映射页含「打开白名单后台」按钮");
            check(projBtn != null && !projBtn.isShowing(), "role=user 不显示「项目总后台」按钮");
            check((base + "/smokeuser/admin/").equals(app.whiteAdminUrl()) && (base + "/admin/").equals(app.projectAdminUrl()), "白名单/项目总后台 URL 构造正确");
            shot(frame, "11_mappings.png");

            // add mapping (POST) — ws protocol, 127.0.0.1 target host
            edt(() -> ((AbstractButton) find(frame, "btnAddMapping")).doClick());
            Thread.sleep(200);
            check(find(frame, "mappingAddForm").isShowing(), "点击「新增映射」展开表单");
            edt(() -> {
                ((Ui.InputBox) find(frame, "mappingAliasInput")).setValue("nas");
                ((Ui.InputBox) find(frame, "mappingPortInput")).setValue("5000");
                ((Ui.InputBox) find(frame, "mappingNoteInput")).setValue("测试NAS");
                ((Ui.DropdownButton) find(frame, "mappingProtoBtn")).setIndex(1, false);
            });
            Thread.sleep(200);
            shot(frame, "11b_mapping_add_form.png");
            edt(() -> ((AbstractButton) find(frame, "mappingCreate")).doClick());
            check(waitFor(() -> find(frame, "mappingAlias-m2") != null && mref.count() == 2, 5000), "新增映射 POST /api/v1/mappings（mock 返回 201 并刷新列表）");
            JLabel nUrl = (JLabel) find(frame, "mappingUrl-m2");
            JLabel nSsh = (JLabel) find(frame, "mappingSsh-m2");
            JLabel nTp = (JLabel) find(frame, "mappingTunnel-m2");
            check(nUrl != null && (base + "/smokeuser/nas/").equals(nUrl.getText()) && nTp != null && "隧道端口 20001".equals(nTp.getText())
                && nSsh != null && ("ssh -R 20001:127.0.0.1:5000 <vps-user>@127.0.0.1:" + mref.port()).equals(nSsh.getText()),
                "新增映射显示 alias/隧道端口/访问地址/SSH 命令");
            String reqLog = mref.requestLog();
            check(reqLog.contains("POST /api/v1/mappings ") && reqLog.contains("\"alias\":\"nas\"") && reqLog.contains("\"targetHost\":\"127.0.0.1\"")
                && reqLog.contains("\"targetPort\":5000") && reqLog.contains("\"protocol\":\"ws\"")
                && reqLog.contains("\"note\":\"测试NAS\""), "POST 请求体含 alias/targetHost=127.0.0.1/targetPort/protocol/note");

            // ---- tunnel manager: defaults, pure forward/args builder, old-port skip, dry-run against mock API ----
            check(app.cfg.tunnelEnabled && "root".equals(app.cfg.tunnelSshUser) && app.cfg.tunnelSshPort == 22
                && "YOUR_SSH_KEY_PATH".equals(app.cfg.tunnelSshKey),
                "隧道配置默认值：enabled=true root@apiBase:22 key=YOUR_SSH_KEY_PATH");
            com.google.gson.JsonObject tunBody = com.google.gson.JsonParser.parseString(
                "{\"devices\":[{\"id\":\"392817540\",\"rdpPort\":15000},{\"id\":\"other\",\"rdpPort\":15999}],"
                + "\"mappings\":[{\"tunnelPort\":20000,\"targetPort\":8080,\"enabled\":true},"
                + "{\"tunnelPort\":13489,\"targetPort\":3389,\"enabled\":true},"
                + "{\"tunnelPort\":20001,\"targetPort\":5000,\"enabled\":false}]}").getAsJsonObject();
            java.util.List<String> skippedOld = new ArrayList<>();
            java.util.List<TunnelManager.Forward> fw = TunnelManager.computeForwards(tunBody, "392817540", skippedOld);
            check(fw.size() == 2 && fw.get(0).port == 15000 && fw.get(0).targetPort == 3389
                && fw.get(1).port == 20000 && fw.get(1).targetPort == 8080 && skippedOld.contains("13489"),
                "隧道转发生成：本机设备 rdpPort 15000→3389 + 启用映射 20000→8080；旧端口 13489 跳过并记录");
            Config tcfg = new Config();
            tcfg.apiBase = "https://remote.example.com"; tcfg.tunnelSshHost = ""; tcfg.tunnelSshKey = "YOUR_SSH_KEY_PATH";
            tcfg.tunnelKnownHosts = "C:\\Temp\\xk_known_hosts";
            java.util.List<String> sargs = TunnelManager.buildSshArgs(tcfg, fw);
            String sjoin = String.join(" ", sargs);
            check(sargs.contains("-i") && sargs.contains("-N") && sargs.contains("-T") && sargs.contains("-p") && sargs.contains("22")
                && sjoin.contains("BatchMode=yes") && sjoin.contains("ExitOnForwardFailure=yes") && sjoin.contains("ServerAliveInterval=30")
                && sjoin.contains("ServerAliveCountMax=3") && sjoin.contains("StrictHostKeyChecking=accept-new")
                && sjoin.contains("UserKnownHostsFile=C:\\Temp\\xk_known_hosts")
                && sjoin.contains("-R 127.0.0.1:15000:127.0.0.1:3389") && sjoin.contains("-R 127.0.0.1:20000:127.0.0.1:8080")
                && sjoin.endsWith("root@remote.example.com"), "ssh 参数完整（-i/-N/-T/-p 22/保活/accept-new/known_hosts/-R rdp+映射/root@host）：" + sjoin);
            check(TunnelManager.isOldTunnelPort(13489) && TunnelManager.isOldTunnelPort(18899) && TunnelManager.isOldTunnelPort(18900)
                && TunnelManager.isOldTunnelPort(18080) && !TunnelManager.isOldTunnelPort(20000), "旧隧道端口集合 13489/18899/18900/18080 与 20000+ 新分配不冲突");

            // dry-run TunnelManager against mock /api/v1/account/tunnel (no real ssh spawn)
            mref.extraDeviceId = app.cfg.id;
            TunnelManager tm = new TunnelManager(app.cfg, line -> { }, true);
            tm.start();
            boolean tmOk = waitFor(() -> tm.statusSummary().contains("运行中") && tm.statusSummary().contains("15000→3389")
                && tm.statusSummary().contains("20000→8080") && tm.statusSummary().contains("20001→5000"), 6000);
            check(tmOk, "TunnelManager mock：GET /api/v1/account/tunnel → 运行中并转发 15000→3389、20000→8080、20001→5000（" + tm.statusSummary() + "）");
            tm.refreshNow();
            Thread.sleep(300);
            check(tm.statusSummary().contains("运行中") && tm.currentForwardsForTest().size() == 3, "TunnelManager 定时/手动刷新保持转发集合");
            tm.stop();
            check("stopped".equals(tm.stateForTest()), "TunnelManager stop 停止（不触发真实 ssh）");

            // backend Chinese error message on duplicate alias
            edt(() -> ((AbstractButton) find(frame, "btnAddMapping")).doClick());
            Thread.sleep(150);
            edt(() -> {
                ((Ui.InputBox) find(frame, "mappingAliasInput")).setValue("taken");
                ((Ui.InputBox) find(frame, "mappingPortInput")).setValue("9999");
            });
            edt(() -> ((AbstractButton) find(frame, "mappingCreate")).doClick());
            check(waitFor(() -> {
                Component c = find(frame, "mappingsMsg");
                return c instanceof JLabel && ((JLabel) c).getText().contains("该别名已被占用");
            }, 4000), "新增失败显示后端中文 message（创建失败：该别名已被占用）");
            edt(() -> ((AbstractButton) find(frame, "mappingCancel")).doClick());
            Thread.sleep(150);
            check(mref.count() == 2, "失败的新增不会改动列表");

            // enable/disable (PATCH)
            edt(() -> ((AbstractButton) find(frame, "mappingToggle-m1")).doClick());
            check(waitFor(() -> !mref.isEnabled("m1") && "已停用".equals(pillText(frame, "mappingStatus-m1")), 5000), "停用映射 PATCH {enabled:false} 并刷新");
            check(mref.requestLog().contains("PATCH /api/v1/mappings/m1 ")
                && mref.requestLog().contains("\"enabled\":false"), "停用请求 PATCH /api/v1/mappings/m1 {enabled:false}");
            edt(() -> ((AbstractButton) find(frame, "mappingToggle-m1")).doClick());
            check(waitFor(() -> mref.isEnabled("m1") && "已启用".equals(pillText(frame, "mappingStatus-m1")), 5000), "重新启用映射 PATCH {enabled:true} 并刷新");

            // delete (DELETE)
            edt(() -> ((AbstractButton) find(frame, "mappingDelete-m2")).doClick());
            check(waitFor(() -> find(frame, "mappingRow-m2") == null && mref.count() == 1, 5000), "删除映射 DELETE /api/v1/mappings/{id} 并刷新");
            check(mref.requestLog().contains("DELETE /api/v1/mappings/m2 "), "删除请求 DELETE /api/v1/mappings/m2");
            TunnelManager tm2 = new TunnelManager(app.cfg, line -> { }, true);
            tm2.start();
            check(waitFor(() -> tm2.statusSummary().contains("运行中") && tm2.currentForwardsForTest().size() == 2
                && !tm2.statusSummary().contains("20001"), 5000),
                "映射删除后 TunnelManager 刷新：20001→5000 已移除，仅余 15000→3389、20000→8080（" + tm2.statusSummary() + "）");
            tm2.stop();

            // admin role: project-admin button appears on mappings + settings pages
            edt(() -> { app.cfg.role = "admin"; app.shell.mappingsPage.onShown(); });
            check(waitFor(() -> find(frame, "btnOpenProjectAdmin") != null && find(frame, "btnOpenProjectAdmin").isShowing(), 5000), "role=admin 时端口映射页显示「项目总后台」按钮");
            // ---- local program/port scanner: parser, alias, real local listener detection, UI entry ----
            java.util.List<int[]> nsRows = LocalServiceScanner.parseNetstat(
                "  TCP    0.0.0.0:8080           0.0.0.0:0              LISTENING       1234\n"
                + "  TCP    127.0.0.1:5000         0.0.0.0:0              ESTABLISHED     4321\n"
                + "  TCP    [::]:9000              [::]:0                 LISTENING       5678\n");
            check(nsRows.size() == 2 && nsRows.get(0)[0] == 8080 && nsRows.get(0)[1] == 1234 && nsRows.get(1)[0] == 9000,
                "netstat 解析函数只保留 LISTENING 并取出端口/PID：" + nsRows.size());
            java.util.Set<String> exAliases = new java.util.HashSet<>(); exAliases.add("myapp");
            check("my-app".equals(LocalServiceScanner.aliasFor("My App.EXE", 7000, new java.util.HashSet<>()))
                && "myapp-8080".equals(LocalServiceScanner.aliasFor("MyApp.exe", 8080, exAliases))
                && "svc-9tool".equals(LocalServiceScanner.aliasFor("9Tool.exe", 7000, new java.util.HashSet<>())),
                "映射别名生成：小写/去 .exe/非法字符转 -/重名加端口/数字前缀加 svc-");
            java.net.ServerSocket probeSs = new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress());
            try {
                int probePort = probeSs.getLocalPort();
                java.util.List<LocalServiceScanner.Service> rawSv = LocalServiceScanner.scanRaw();
                boolean foundSelf = false;
                for (LocalServiceScanner.Service sv : rawSv) if (sv.port == probePort && sv.pid == (int) ProcessHandle.current().pid()) foundSelf = true;
                check(foundSelf, "本地临时 ServerSocket 端口 " + probePort + " 能被本机监听扫描发现（含自身 PID）");
            } finally { probeSs.close(); }
            check(find(frame, "btnScanServices") != null && find(frame, "servicesStatus") != null && find(frame, "btnChooseExe") != null,
                "端口映射页含「扫描本机程序端口」「选择 exe 文件启动」与状态标签");
            // ---- narrow-window responsive layout: buttons wrap and stay fully inside the viewport ----
            edt(() -> app.showShellPage("mappings"));
            Thread.sleep(350);
            edt(() -> frame.setSize(900, 600));
            Thread.sleep(300);
            check(frame.getWidth() >= 980 && frame.getHeight() >= 640, "窗口最小尺寸限制生效（980x640 起，实际 " + frame.getWidth() + "x" + frame.getHeight() + "）");
            edt(() -> frame.setSize(980, 640));
            Thread.sleep(500);
            shot(frame, "11c_mappings_narrow.png");
            String[] narrowBtns = { "btnOpenWhiteAdmin", "btnOpenProjectAdmin", "btnRefreshMappings", "btnAddMapping",
                "mappingToggle-m1", "mappingCopyUrl-m1", "mappingCopySsh-m1", "mappingDelete-m1" };
            boolean narrowOk = true; String narrowBad = "";
            for (String n : narrowBtns) {
                Component c = find(frame, n);
                if (c == null || !c.isShowing()) { narrowOk = false; narrowBad += n + "(missing) "; continue; }
                java.awt.Container p = c.getParent();
                java.awt.Point pt = SwingUtilities.convertPoint(c, 0, 0, p);
                if (pt.x < 0 || pt.x + c.getWidth() > p.getWidth() + 1 || !horizontallyInViewport(c, frame)) {
                    narrowOk = false; narrowBad += n + "(x=" + pt.x + ",w=" + c.getWidth() + ",p=" + p.getWidth() + ") ";
                }
                if (c instanceof javax.swing.AbstractButton && c.getWidth() + 2 < c.getPreferredSize().width) {
                    narrowOk = false; narrowBad += n + "(text clipped) ";
                }
            }
            check(narrowOk, "980x640 下端口映射页全部按钮完整可见且未被右边界裁切：" + narrowBad);
            JComponent nsp = (JComponent) find(frame, "mappingRow-m1");
            check(nsp != null && nsp.isShowing(), "窄窗口下映射行仍显示（可纵向滚动到）");
            edt(() -> frame.setSize(1000, 640));
            Thread.sleep(400);
            shot(frame, "11d_mappings_1000.png");
            check(true, "1000x640 中间宽度截图已生成");
            edt(() -> frame.setSize(1180, 740));
            Thread.sleep(400);
            edt(() -> app.showShellPage("settings"));
            Thread.sleep(450);
            check(find(frame, "settingsOpenWhiteAdmin") != null && find(frame, "settingsOpenWhiteAdmin").isShowing(), "设置页含「打开白名单后台」按钮");
            check(find(frame, "settingsOpenProjectAdmin") != null && find(frame, "settingsOpenProjectAdmin").isShowing(), "设置页在 role=admin 显示「项目总后台」按钮");
            shot(frame, "12_settings_admin.png");
            edt(() -> app.showShellPage("connect"));
            Thread.sleep(200);
        } catch (Throwable t) {
            check(false, "端口映射页测试异常: " + t);
        } finally {
            if (mock != null) mock.close();
            edt(() -> {
                app.cfg.apiBase = mapOldBase; app.cfg.token = mapOldToken; app.cfg.username = mapOldUser;
                app.cfg.email = mapOldEmail; app.cfg.role = mapOldRole;
                app.shell.refreshAccount();
                app.showShellPage("connect");
            });
            Thread.sleep(250);
        }

        // unauthenticated mappings page: prompt to sign in instead of calling the API
        edt(() -> ((AbstractButton) find(frame, "navMappings")).doClick());
        Thread.sleep(400);
        check("mappings".equals(app.shell.currentPage()) && plainMappingsMsg().contains("请先登录"),
            "未登录进入端口映射页提示先登录（" + plainMappingsMsg() + "）");
        Component mappingsLogin = find(frame, "mappingsEmptyAction");
        check(mappingsLogin instanceof AbstractButton && mappingsLogin.isShowing()
            && "去登录".equals(((AbstractButton) mappingsLogin).getText()), "未登录空状态提供「去登录」入口");
        edt(() -> app.showShellPage("connect"));
        Thread.sleep(200);

        // ---------- change-password dialog validation (local mode, no token → no network) ----------
        edt(() -> app.showShellPage("settings"));
        Thread.sleep(450);
        AbstractButton agrEntry = (AbstractButton) find(frame, "btnAgreement");
        check(agrEntry != null && agrEntry.isShowing(), "设置页含「用户协议」入口");
        SwingUtilities.invokeLater(agrEntry::doClick);
        Window agrDlg = waitForOwnedDialog(frame, "用户协议", 3000);
        check(agrDlg != null, "点击设置页用户协议打开全文弹窗");
        if (agrDlg != null) {
            javax.swing.JTextPane dtPane = (javax.swing.JTextPane) find(agrDlg, "agreementDialogText");
            String dt = "";
            if (dtPane != null) {
                try { dt = dtPane.getDocument().getText(0, dtPane.getDocument().getLength()); } catch (Exception ignore) { }
            }
            check(dtPane != null && dt.equals(Agreement.text()), "协议弹窗显示同一份纯文本全文（原样/换行保持）");
            AbstractButton agrClose = (AbstractButton) find(agrDlg, "agreementDialogClose");
            check(agrClose != null && agrClose.isShowing(), "协议弹窗含「关闭」按钮");
            if (agrClose != null) SwingUtilities.invokeLater(agrClose::doClick);
            Thread.sleep(350);
            check(waitForOwnedDialog(frame, "用户协议", 200) == null, "关闭按钮关闭协议弹窗");
        }

        JLabel elevStatus = (JLabel) find(frame, "elevationStatus");
        boolean elNow = Elevation.isElevated();
        check(elevStatus != null && elevStatus.isShowing()
            && (elNow ? elevStatus.getText().contains("已以管理员身份运行") : elevStatus.getText().contains("当前未以管理员身份运行")),
            "设置页管理员权限状态与进程 elevated 一致：" + (elevStatus == null ? "null" : elevStatus.getText()));
        AbstractButton relaunchElev = (AbstractButton) find(frame, "btnRelaunchElevated");
        check(relaunchElev != null && relaunchElev.isShowing() && relaunchElev.isEnabled() == !elNow
            && (elNow ? "已以管理员身份运行".equals(relaunchElev.getText()) : "以管理员身份重启".equals(relaunchElev.getText())),
            "设置页含「以管理员身份重启」按钮（已提升时为禁用状态）");
        Component autoElevComp = find(frame, "autoElevateSwitch");
        check(autoElevComp instanceof Ui.Switch && ((Ui.Switch) autoElevComp).isSelected() == app.cfg.autoElevate,
            "设置页「启动时自动请求管理员权限」开关状态与配置一致");
        AbstractButton changePwBtn = (AbstractButton) find(frame, "btnChangePassword");
        check(changePwBtn != null && changePwBtn.isShowing(), "设置页含修改密码按钮");
        SwingUtilities.invokeLater(changePwBtn::doClick);
        Window cpDialog = waitForOwnedDialog(frame, "修改密码", 3000);
        check(cpDialog != null, "点击修改密码打开弹窗（原密码/新密码/确认）");
        if (cpDialog != null) {
            Ui.InputBox fOld = (Ui.InputBox) find(cpDialog, "changePwOld");
            Ui.InputBox fNew = (Ui.InputBox) find(cpDialog, "changePwNew");
            Ui.InputBox fConfirm = (Ui.InputBox) find(cpDialog, "changePwConfirm");
            JLabel fErr = (JLabel) find(cpDialog, "changePwError");
            AbstractButton fSubmit = (AbstractButton) find(cpDialog, "changePwSubmit");
            AbstractButton fCancel = (AbstractButton) find(cpDialog, "changePwCancel");
            check(fOld != null && fNew != null && fConfirm != null && fSubmit != null && fCancel != null, "修改密码弹窗含三个密码框与提交/取消");
            check(fOld.field() instanceof javax.swing.JPasswordField && fNew.field() instanceof javax.swing.JPasswordField
                && fConfirm.field() instanceof javax.swing.JPasswordField, "三个密码框均为掩码输入");
            edt(() -> { fOld.setValue(""); fNew.setValue("newpass1234"); fConfirm.setValue("newpass1234"); fSubmit.doClick(); });
            Thread.sleep(150);
            check(fErr.getText().contains("请输入原密码"), "校验：原密码为空 → " + fErr.getText());
            edt(() -> { fOld.setValue("oldpass123"); fNew.setValue("short"); fConfirm.setValue("short"); fSubmit.doClick(); });
            Thread.sleep(150);
            check(fErr.getText().contains("8-64"), "校验：新密码长度不足 → " + fErr.getText());
            edt(() -> { fOld.setValue("oldpass123"); fNew.setValue("oldpass123"); fConfirm.setValue("oldpass123"); fSubmit.doClick(); });
            Thread.sleep(150);
            check(fErr.getText().contains("不能与原密码相同"), "校验：新密码与原密码相同 → " + fErr.getText());
            edt(() -> { fOld.setValue("oldpass123"); fNew.setValue("newpass1234"); fConfirm.setValue("different123"); fSubmit.doClick(); });
            Thread.sleep(150);
            check(fErr.getText().contains("不一致"), "校验：两次新密码不一致 → " + fErr.getText());
            edt(() -> { fOld.setValue("oldpass123"); fNew.setValue("newpass1234"); fConfirm.setValue("newpass1234"); fSubmit.doClick(); });
            Thread.sleep(150);
            check(fErr.getText().contains("请先登录账号"), "校验通过但本地模式未登录 → 提示先登录（" + fErr.getText() + "）");
            edt(() -> { if (fCancel.isShowing()) fCancel.doClick(); });
            Thread.sleep(350);
            check(waitForOwnedDialog(frame, "修改密码", 200) == null, "取消按钮关闭修改密码弹窗");
        }

        // ---------- logout / back to login ----------
        Component logout = find(frame, "btnLogout");
        check(logout != null && logout.isShowing(), "设置页含退出登录");
        edt(() -> ((AbstractButton) logout).doClick());
        Thread.sleep(400);
        check("login".equals(app.currentView()), "退出登录返回登录页");

        // ---------- forgot-password copy ----------
        AbstractButton forgot = (AbstractButton) find(frame, "forgotPassword");
        check(forgot != null && forgot.isShowing(), "登录页含忘记密码入口");
        if (forgot != null) {
            SwingUtilities.invokeLater(forgot::doClick);
            Window fpDialog = waitForOwnedDialog(frame, "忘记密码", 3000);
            check(fpDialog != null, "点击忘记密码打开说明弹窗");
            if (fpDialog != null) {
                String all = String.join(" ", texts(fpDialog));
                check(all.contains("请联系管理员在项目管理后台") && all.contains("/admin/") && all.contains("已登录设备修改"),
                    "忘记密码文案指向 /admin/ 管理后台或已登录设备修改");
                edt(fpDialog::dispose);
                Thread.sleep(250);
            }
        }

        // ---------- auto-start registry round-trip (restored) ----------
        try {
            boolean on = AutoStart.setEnabled(true, app.cfg, Config.dir());
            boolean registered = on && AutoStart.isRegistered();
            boolean off = AutoStart.setEnabled(false, app.cfg, Config.dir());
            check(on && registered, "开机自启写入 HKCU Run");
            check(off && !AutoStart.isRegistered(), "开机自启可关闭并清理");
        } catch (Throwable t) {
            check(false, "开机自启测试异常: " + t);
            try { AutoStart.setEnabled(false, app.cfg, Config.dir()); } catch (Throwable ignore) { }
        }

        // ---------- file transfer / shared folder (local init tests only; no network) ----------
        try {
            testFileShare(new File(cfgDir.getParentFile(), "fileshare-init"));
        } catch (Throwable t) {
            check(false, "文件互传单测异常: " + t);
            t.printStackTrace();
        }

        // ---------- file-only connection (device-list 「文件」): signaling fields, host accept, no video/audio/zero ----------
        try {
            testFileOnlyConnect();
        testRegionMode();
        } catch (Throwable t) {
            check(false, "fileOnly 连接单测异常: " + t);
            t.printStackTrace();
        }

        // ---------- summary ----------
        print("checks: passed=" + passed + " failed=" + failed);
        print(failed == 0 ? "RESULT PASS" : "RESULT FAIL");
        SwingUtilities.invokeAndWait(() -> {});
        Thread.sleep(300);
        System.exit(failed == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------ file transfer / shared folder init tests

    private static String fstr(JsonObject o, String key, String def) {
        try { return o != null && o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def; }
        catch (Exception e) { return def; }
    }

    /**
     * Offline file-only connection tests (no network): controller connect JSON, host accept via a fake relay,
     * independent file session without video/audio/zero/capture, DC-only SDP offer, host UI text, shutdown cleanup.
     */
    /** 1.5.21 partial-region: host clamp/state JSON, input relTo mapping, protocol builders (no real screen needed). */
    private static void testRegionMode() throws Exception {
        HostEngine.setScreenSizeForTest(1920, 1080);
        int[] ov = HostEngine.primaryScreenSize();
        check(ov[0] == 1920 && ov[1] == 1080, "primaryScreenSize 测试覆写 1920×1080（不依赖真实屏幕）");
        HostEngine.RegionState rs = new HostEngine.RegionState();
        final int[][] applied = { { -1, -1, -1, -1 } };
        HostEngine.RegionState.Applier ap = (x, y, w, h) -> { applied[0] = new int[] { x, y, w, h }; };
        String rep = rs.handle(json("{\"t\":\"region\",\"x\":100,\"y\":50,\"w\":800,\"h\":600}"), 1920, 1080, 1920, 1080, true, ap);
        JsonObject rm = json(rep);
        check("region_state".equals(rm.get("t").getAsString()) && rm.get("active").getAsBoolean()
            && rm.get("x").getAsInt() == 100 && rm.get("y").getAsInt() == 50 && rm.get("w").getAsInt() == 800 && rm.get("h").getAsInt() == 600
            && applied[0][0] == 100 && applied[0][1] == 50 && applied[0][2] == 800 && applied[0][3] == 600,
            "region 请求 → 主机校验/应用 → region_state {x:100,y:50,w:800,h:600,active:true} + setRegion(100,50,800,600)");
        rep = rs.handle(json("{\"t\":\"region\",\"x\":1500,\"y\":900,\"w\":800,\"h\":600}"), 1920, 1080, 1920, 1080, true, ap);
        rm = json(rep);
        check(rm.get("active").getAsBoolean() && rm.get("x").getAsInt() == 1500 && rm.get("y").getAsInt() == 900
            && rm.get("w").getAsInt() == 420 && rm.get("h").getAsInt() == 180 && applied[0][2] == 420 && applied[0][3] == 180,
            "region 越界 clamp 到屏幕：1500,900 + 800×600 → 420×180（偶数对齐）并下发 setRegion（got " + rm + "）");
        rep = rs.handle(json("{\"t\":\"region\",\"x\":101,\"y\":51,\"w\":401,\"h\":301}"), 1920, 1080, 1920, 1080, true, ap);
        rm = json(rep);
        check(rm.get("active").getAsBoolean() && rm.get("x").getAsInt() % 2 == 0 && rm.get("y").getAsInt() % 2 == 0
            && rm.get("w").getAsInt() % 2 == 0 && rm.get("h").getAsInt() % 2 == 0
            && rm.get("x").getAsInt() == 100 && rm.get("y").getAsInt() == 50 && rm.get("w").getAsInt() == 400 && rm.get("h").getAsInt() == 300,
            "region 奇数坐标/尺寸 → 偶数对齐（与 helper 1:1 裁剪输出尺寸一致）：101,51,401×301 → 100,50,400×300（got " + rm + "）");
        rep = rs.handle(json("{\"t\":\"region\",\"x\":0,\"y\":0,\"w\":1900,\"h\":1000}"), 1920, 1080, 1280, 720, true, ap);
        rm = json(rep);
        check(rm.get("active").getAsBoolean() && rm.get("w").getAsInt() == 1280 && rm.get("h").getAsInt() == 720,
            "region 超过当前画质输出上限（720P=1280×720）→ clamp 到 1280×720");
        int[] before = rs.snapshot();
        rep = rs.handle(json("{\"t\":\"region\",\"x\":10,\"y\":10,\"w\":40,\"h\":40}"), 1920, 1080, 1920, 1080, true, ap);
        rm = json(rep);
        check(rm.get("active").getAsBoolean() && rm.has("err") && rm.get("err").getAsString().contains("区域太小")
            && rs.snapshot()[2] == before[2] && rs.snapshot()[3] == before[3],
            "region 过小（40×40 < 64×64）→ 拒绝、保留原区域、region_state 带 err「区域太小…」");
        rep = rs.handle(json("{\"t\":\"region\",\"x\":5000,\"y\":5000,\"w\":300,\"h\":300}"), 1920, 1080, 1920, 1080, true, ap);
        rm = json(rep);
        check(rm.get("err").getAsString().contains("超出屏幕") && rs.snapshot()[2] == before[2] && rs.snapshot()[3] == before[3],
            "region 完全在屏幕外 → 拒绝（保留原区域）+ err「区域超出屏幕范围」");
        rep = rs.handle(json("{\"t\":\"region\",\"x\":-50,\"y\":-40,\"w\":400,\"h\":360}"), 1920, 1080, 1920, 1080, true, ap);
        rm = json(rep);
        check(rm.get("active").getAsBoolean() && rm.get("x").getAsInt() == 0 && rm.get("y").getAsInt() == 0
            && rm.get("w").getAsInt() == 350 && rm.get("h").getAsInt() == 320,
            "region 负坐标部分可见 → clamp 到 (0,0) 350×320（got " + rm + "）");
        rep = rs.handle(json("{\"t\":\"region\",\"x\":0,\"y\":0,\"w\":0,\"h\":0}"), 1920, 1080, 1920, 1080, true, ap);
        rm = json(rep);
        check(!rm.get("active").getAsBoolean() && rm.get("x").getAsInt() == 0 && rm.get("y").getAsInt() == 0
            && rm.get("w").getAsInt() == 0 && rm.get("h").getAsInt() == 0 && applied[0][0] == 0 && applied[0][2] == 0,
            "region w=0/h=0 → 全屏：region_state active:false、x/y/w/h=0、setRegion(0,0,0,0)");
        rep = rs.handle(json("{\"t\":\"region\",\"x\":0,\"y\":0,\"w\":1920,\"h\":1080}"), 1920, 1080, 1920, 1080, true, ap);
        check(!json(rep).get("active").getAsBoolean(), "region = 整屏 (0,0,1920×1080) → 全屏 active:false");
        rep = rs.handle(json("{\"t\":\"region\",\"x\":10,\"y\":10,\"w\":640,\"h\":480}"), 1920, 1080, 1920, 1080, false, ap);
        rm = json(rep);
        check(!rm.get("active").getAsBoolean() && rm.has("err") && rm.get("err").getAsString().contains("不支持") && applied[0][2] == 0,
            "非 zero 模式（injector/native）不支持裁剪 → region_state active:false + err「当前画面模式不支持局部区域」，保持全屏");
        rep = rs.handle(json("{\"t\":\"region\"}"), 1920, 1080, 1920, 1080, true, ap);
        check(!json(rep).get("active").getAsBoolean(), "region 缺字段（w/h=0）→ 按全屏处理，不会误裁剪");
        // re-clamp after resolution change
        rs.handle(json("{\"t\":\"region\",\"x\":900,\"y\":300,\"w\":600,\"h\":500}"), 1920, 1080, 1920, 1080, true, ap);
        boolean st1 = rs.reclamp(1280, 720, 1280, 720);
        int[] rc = rs.snapshot();
        check(st1 && rc[4] == 1 && rc[0] == 900 && rc[1] == 300 && rc[2] == 380 && rc[3] == 420,
            "屏幕变小 (1920×1080→1280×720)：区域 900,300,600×500 重新 clamp → 900,300,380×420");
        rs.handle(json("{\"t\":\"region\",\"x\":1200,\"y\":700,\"w\":640,\"h\":360}"), 1920, 1080, 1920, 1080, true, ap);
        boolean st2 = rs.reclamp(1280, 720, 1280, 720);
        int[] rc2 = rs.snapshot();
        check(!st2 && rc2[4] == 0 && rc2[2] == 0, "屏幕变小后剩余区域 <64×64 → 自动取消区域回全屏（active:false）");
        rs.clear();
        // ---- input mapping: relTo region nx,ny → full-screen 0..1 (hostX = x + nx*w, hostY = y + ny*h)
        rs.handle(json("{\"t\":\"region\",\"x\":100,\"y\":50,\"w\":800,\"h\":600}"), 1920, 1080, 1920, 1080, true, ap);
        double[] f = rs.toScreenNorm(0.5, 0.25);
        check(Math.abs(f[0] - (100 + 400) / 1920.0) < 1e-9 && Math.abs(f[1] - (50 + 150) / 1080.0) < 1e-9,
            "relTo region 归一化 (0.5,0.25) @ region(100,50,800×600)/1920×1080 → host 像素 (500,200) → 全屏归一化 (" + f[0] + "," + f[1] + ")");
        JsonObject mv = HostEngine.regionRelMoveToScreen(json("{\"t\":\"move\",\"x\":0.25,\"y\":0.5,\"relTo\":\"region\"}"), 100, 50, 800, 600, 1920, 1080);
        check("move".equals(mv.get("t").getAsString()) && !mv.has("relTo")
            && Math.abs(mv.get("x").getAsDouble() - (100 + 200) / 1920.0) < 1e-9
            && Math.abs(mv.get("y").getAsDouble() - (50 + 300) / 1080.0) < 1e-9,
            "主机 move relTo=region (0.25,0.5) → host 像素 (300,350) → 全屏归一化 x=" + mv.get("x").getAsDouble() + " y=" + mv.get("y").getAsDouble());
        JsonObject ctrlFill = ControllerEngine.moveMessage(0.5, 0.5, false);
        JsonObject ctrlReg = ControllerEngine.moveMessage(0.5, 0.25, true);
        check(!ctrlFill.has("relTo") && "move".equals(ctrlFill.get("t").getAsString())
            && "region".equals(ctrlReg.get("relTo").getAsString()) && ctrlReg.get("x").getAsDouble() == 0.5 && ctrlReg.get("y").getAsDouble() == 0.25,
            "输入协议：全屏 {\"t\":\"move\",\"x\":0.5,\"y\":0.5}（旧行为）；区域 {\"t\":\"move\",\"x\":0.5,\"y\":0.25,\"relTo\":\"region\"}（nx,ny 为区域内 0..1）");
        JsonObject rg = ControllerEngine.regionMessage(800, 450, 640, 360);
        check("region".equals(rg.get("t").getAsString()) && rg.get("x").getAsInt() == 800 && rg.get("y").getAsInt() == 450
            && rg.get("w").getAsInt() == 640 && rg.get("h").getAsInt() == 360,
            "区域协议：{\"t\":\"region\",\"x\":800,\"y\":450,\"w\":640,\"h\":360}（主机屏幕像素；w=0/h=0 或 0,0,0,0 表示全屏）");
        // all four screen qiadrants: corner (0,0) → region origin; (1,1) → region end
        double[] p00 = rs.toScreenNorm(0, 0), p11 = rs.toScreenNorm(1, 1);
        check(Math.abs(p00[0] - 100 / 1920.0) < 1e-9 && Math.abs(p00[1] - 50 / 1080.0) < 1e-9
            && Math.abs(p11[0] - 900 / 1920.0) < 1e-9 && Math.abs(p11[1] - 650 / 1080.0) < 1e-9,
            "区域四角映射：(0,0)→host(100,50)；(1,1)→host(900,650)");
        check(!HostEngine.isDirectCandidate("relay") && HostEngine.isDirectCandidate("host") && HostEngine.isDirectCandidate("srflx")
            && HostEngine.isDirectCandidate("prflx") && !HostEngine.isDirectCandidate(null) && !HostEngine.isDirectCandidate(""),
            "直连判定：仅 relay 算中继；host/srflx/prflx 均为直连（zero setDirectRoute 用）");
        HostEngine.setScreenSizeForTest(0, 0);
    }

    private static void testFileOnlyConnect() throws Exception {
        print("--- file-only connection tests (offline seams, no network) ---");
        // 1) controller signaling message
        Config cc = new Config();
        cc.id = "920000001"; cc.name = "ctrl";
        JsonObject mFile = ControllerEngine.connectMessage(cc, "920000002", "123456", true, new JsonArray());
        JsonObject mCtl = ControllerEngine.connectMessage(cc, "920000002", "123456", false, new JsonArray());
        check("connect".equals(fstr(mFile, "kind", "")) && mFile.has("fileOnly") && mFile.get("fileOnly").getAsBoolean()
            && "123456".equals(fstr(mFile, "code", "")) && "920000001".equals(fstr(mFile, "from", ""))
            && !mCtl.has("fileOnly"),
            "fileOnly connect 信令：{\"kind\":\"connect\",\"fileOnly\":true,…}；普通远程控制 connect 不带 fileOnly（兼容旧主机/服务器透传）");
        check(cc.fileShareRestricted() == false && new Config().effectiveFileShareRoot().isEmpty(),
            "Config 默认 fileShareRoot 为空 = 整机模式（fileOnly 连接无需被控端预先设置共享目录）");

        // 2) host: inject a fileOnly connect through the relay seam (SignalClient offline, ICE servers empty → no network)
        File base = new File(Config.dir().getParentFile(), "fileonly-init");
        deleteTree(base);
        base.mkdirs();
        File share = new File(base, "share");
        share.mkdirs();
        java.nio.file.Files.write(new File(share, "a.txt").toPath(), "hello-fileonly".getBytes(StandardCharsets.UTF_8));
        Config hc = new Config();
        hc.id = "920000002"; hc.pairCode = "123456"; hc.fileShareRoot = share.getAbsolutePath();
        hc.iceServers = new ArrayList<>();
        hc.audioLoopback = false; hc.autoScreenOff = false; hc.encoderMode = "native";
        SignalClient hs = new SignalClient(hc); // never started: relay goes through the test hook
        final java.util.List<JsonObject> relays = Collections.synchronizedList(new ArrayList<>());
        final java.util.List<String> logs = Collections.synchronizedList(new ArrayList<>());
        final boolean[] controlOn = { false };
        final String[] fileDetail = { "" };
        HostEngine h = new HostEngine(hc, hs, new HostEngine.Listener() {
            @Override public void onStatus(String text) { logs.add("status:" + text); }
            @Override public void onControlState(boolean controlled, String peerId, String detail) {
                if (controlled) controlOn[0] = true;
                logs.add("control:" + controlled + ":" + peerId);
            }
            @Override public void onFileState(boolean active, String peerId, String detail) {
                if (active) fileDetail[0] = detail == null ? "" : detail;
                logs.add("file:" + active + ":" + peerId + ":" + detail);
            }
            @Override public void onLog(String line) { logs.add(line); }
        });
        try {
            FileShareHost.class.getName(); // ensure classes loaded
            h.setRelayHookForTest((to, data) -> {
                JsonObject copy = data == null ? new JsonObject() : data.deepCopy();
                copy.addProperty("_to", to == null ? "" : to);
                relays.add(copy);
            });
            JsonObject conn = new JsonObject();
            conn.addProperty("kind", "connect");
            conn.addProperty("code", "123456");
            conn.addProperty("from", "920000001");
            conn.addProperty("name", "ctrl");
            conn.addProperty("proto", "xkrdp-video/1");
            conn.addProperty("fileOnly", true);
            conn.add("lan", new JsonArray());
            h.onRelayForTest("920000001", conn);
            long t0 = System.currentTimeMillis();
            while (System.currentTimeMillis() - t0 < 4000 && relays.stream().noneMatch(r -> "accept".equals(fstr(r, "kind", "")))) Thread.sleep(40);
            JsonObject acc = relays.stream().filter(r -> "accept".equals(fstr(r, "kind", ""))).findFirst().orElse(null);
            check(acc != null && "920000001".equals(fstr(acc, "_to", "")) && acc.has("fileOnly") && acc.get("fileOnly").getAsBoolean(),
                "主机收到 fileOnly connect：照常回 accept（带 fileOnly:true，发给 920000001）");
            check(h.hasFileOnlySession() && !h.isControlled() && "920000001".equals(h.currentFilePeer()),
                "主机为 fileOnly 建独立文件会话：hasFileOnlySession=true、isControlled=false、currentFilePeer=920000001（不算“正在被控制”）");
            check(fileDetail[0].contains("正在与 920000001 传输文件") && !controlOn[0],
                "主机回调 onFileState(\"" + fileDetail[0] + "\")，不触发 onControlState(true)");
            check(h.fileSessionHasFileShareForTest() && !h.fileSessionHasMediaForTest(),
                "fileOnly 主机只建 DataChannel+FileShareHost：无 video/sender/audio/zero/injector/capturer");
            // the manual offer must contain only m=application (DataChannel)
            long t1 = System.currentTimeMillis();
            JsonObject offer = null;
            String sdp = "";
            while (System.currentTimeMillis() - t1 < 8000 && sdp.isEmpty()) {
                for (JsonObject r : new ArrayList<>(relays)) {
                    if (!"signal".equals(fstr(r, "kind", "")) || !r.has("msg") || !r.get("msg").isJsonObject()) continue;
                    String s = fstr(r.getAsJsonObject("msg"), "sdp", "");
                    if (s.contains("m=application")) { offer = r; sdp = s; break; }
                }
                if (sdp.isEmpty()) Thread.sleep(80);
            }
            check(!sdp.isEmpty() && sdp.contains("m=application") && !sdp.contains("m=video") && !sdp.contains("m=audio"),
                "fileOnly 主机手动 offer：只有 m=application（DataChannel），没有 m=video / m=audio（len=" + sdp.length() + "）");
            String allLogs = String.join("\n", logs);
            check(!allLogs.contains("音频回环: 创建") && !allLogs.contains("[zero]") && !allLogs.contains("[injector]")
                && !allLogs.contains("采集已就绪") && !allLogs.contains("发送视频"),
                "fileOnly 主机未启动采集/编码/音频（日志无音频回环/zero/injector/采集已就绪/发送视频）");
            check(allLogs.contains("仅文件"), "主机日志明确标记仅文件连接（fileOnly）");
            h.shutdown();
            check(!h.hasFileOnlySession() && logs.stream().anyMatch(l -> l != null && l.startsWith("file:false:920000001")),
                "HostEngine.shutdown() 清理 fileOnly 会话、关闭 Peer/FileShare，并回调 onFileState(false)");
        } finally {
            try { h.setRelayHookForTest(null); } catch (Exception ignore) { }
            try { h.shutdown(); } catch (Exception ignore) { }
            try { hs.stop(); } catch (Exception ignore) { }
            try { deleteTree(base); } catch (Exception ignore) { }
        }

        // 3) host UI: file-only state text (coexists with control state; never "被控中")
        edt(() -> app.onHostFileState(true, "920000001", "正在与 920000001 传输文件（仅文件）"));
        Thread.sleep(250);
        JLabel hsLabel = (JLabel) find(app.frame(), "hostStatus");
        String ht = hsLabel == null ? "" : plainText(hsLabel.getText());
        check(ht.contains("正在与 920000001 传输文件") && !ht.contains("被控中"),
            "主机 UI：文件连接时显示「正在与 920000001 传输文件」，不显示「被控中」（" + ht + "）");
        edt(() -> app.onHostFileState(false, "920000001", "已断开"));
        Thread.sleep(250);
        String ht2 = hsLabel == null ? "" : plainText(hsLabel.getText());
        check(!ht2.contains("正在与 920000001 传输文件"), "主机 UI：文件连接结束后移除「正在与 … 传输文件」（" + ht2 + "）");
    }

    private static JsonObject json(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    /** Sends an upload payload as FSUL frames of at most 16KB. */
    private static void feedUpload(FileShareHost host, int id, byte[] data) {
        for (int off = 0; off < data.length; off += FileShareCodec.MAX_CHUNK) {
            int n = Math.min(FileShareCodec.MAX_CHUNK, data.length - off);
            host.onBinary(FileShareCodec.frame(FileShareCodec.TAG_UL, id, data, off, n));
        }
    }

    private static boolean hasPartFiles(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        File[] kids = dir.listFiles();
        if (kids == null) return false;
        for (File k : kids) {
            if (k.isDirectory()) { if (hasPartFiles(k)) return true; }
            else if (k.getName().endsWith(".part")) return true;
        }
        return false;
    }

    private static int partCount(File dir) {
        if (dir == null || !dir.isDirectory()) return 0;
        int n = 0;
        File[] kids = dir.listFiles();
        if (kids == null) return 0;
        for (File k : kids) {
            if (k.isDirectory()) n += partCount(k);
            else if (k.getName().endsWith(".part")) n++;
        }
        return n;
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    /**
     * Local init tests for FileShareHost / FileShareController / FileShareCodec. No sockets, no WebRTC,
     * no signaling: everything is driven through fake DataChannel outbounds and temp directories.
     */
    private static void testFileShare(File base) throws Exception {
        print("--- file share init tests (offline, fake DataChannel) ---");
        String oldDownloads = System.getProperty("xk.fileshare.downloads");
        FileShareHost host = null;
        FileShareHost wh = null;
        FileShareController fc = null, fcu = null;
        try {
            deleteTree(base);
            File share = new File(base, "share");
            share.mkdirs();
            File sub = new File(share, "a_dir");
            sub.mkdirs();
            java.nio.file.Files.write(new File(sub, "nested.bin").toPath(), new byte[] { 1, 2, 3, 4 });
            java.nio.file.Files.write(new File(share, "b.txt").toPath(), "hello-B".getBytes(StandardCharsets.UTF_8));
            byte[] big = new byte[50000];
            for (int i = 0; i < big.length; i++) big[i] = (byte) ((i * 31 + 7) & 0xFF);
            java.nio.file.Files.write(new File(share, "a.txt").toPath(), big);
            java.nio.file.Files.write(new File(base, "outside.txt").toPath(), "secret".getBytes(StandardCharsets.UTF_8));

            // ---------- FileShareHost ----------
            FakeFsOut out = new FakeFsOut();
            java.util.List<String> logs = Collections.synchronizedList(new ArrayList<>());
            host = new FileShareHost(share::getAbsolutePath, out, logs::add);
            final FileShareHost fHost = host;

            out.clear();
            host.onText(json("{\"t\":\"fs_info\"}"));
            JsonObject info = out.last("fs_info");
            check(info != null && info.get("enabled").getAsBoolean() && "share".equals(info.get("root").getAsString()),
                "FileShareHost fs_info → root=share enabled=true");
            check(logs.stream().anyMatch(l -> l != null && l.contains("共享开启")), "FileShareHost 日志记录「共享开启」");

            out.clear();
            host.onText(json("{\"t\":\"fs_list\",\"id\":11,\"path\":\"\"}"));
            JsonObject list = out.last("fs_list");
            JsonArray arr = list == null ? null : list.getAsJsonArray("entries");
            check(list != null && list.get("id").getAsInt() == 11 && "".equals(list.get("path").getAsString())
                && list.get("parent").isJsonNull() && arr != null && arr.size() == 3,
                "FileShareHost fs_list 根目录：3 项、path=\"\"、parent=null");
            check(arr != null && "a_dir".equals(arr.get(0).getAsJsonObject().get("name").getAsString())
                && arr.get(0).getAsJsonObject().get("dir").getAsBoolean()
                && "a.txt".equals(arr.get(1).getAsJsonObject().get("name").getAsString())
                && "b.txt".equals(arr.get(2).getAsJsonObject().get("name").getAsString()),
                "FileShareHost fs_list 目录在前、文件按名排序");
            check(arr != null && arr.get(1).getAsJsonObject().get("size").getAsLong() == big.length
                && arr.get(1).getAsJsonObject().get("mtime").getAsLong() > 0, "FileShareHost fs_list 每项含 size/mtime");

            out.clear();
            host.onText(json("{\"t\":\"fs_list\",\"id\":12,\"path\":\"a_dir\"}"));
            JsonObject list2 = out.last("fs_list");
            check(list2 != null && "".equals(list2.get("parent").getAsString())
                && list2.getAsJsonArray("entries").size() == 1
                && "nested.bin".equals(list2.getAsJsonArray("entries").get(0).getAsJsonObject().get("name").getAsString()),
                "FileShareHost fs_list 子目录 parent=\"\" 且列出 nested.bin");

            String[] badPaths = { "../", "..\\", "a_dir/../../", "a_dir/../..", "C:\\Windows", "/etc", "NUL", "a_dir/./.." };
            int rejected = 0, badId = 100;
            for (String bp : badPaths) {
                out.clear();
                JsonObject req = new JsonObject();
                req.addProperty("t", "fs_list");
                req.addProperty("id", ++badId);
                req.addProperty("path", bp);
                host.onText(req);
                JsonObject e = out.last("fs_err");
                if (e != null && e.get("id").getAsInt() == badId && !e.get("msg").getAsString().isEmpty()) rejected++;
            }
            check(rejected == badPaths.length,
                "FileShareHost fs_list 拒绝 ../、绝对路径、盘符、越界与保留设备名（" + rejected + "/" + badPaths.length + "）");

            // download: fs_dl_begin + FSDL frames + fs_dl_end
            out.clear();
            host.onText(json("{\"t\":\"fs_dl\",\"id\":21,\"path\":\"a.txt\"}"));
            check(waitFor(() -> out.last("fs_dl_end") != null, 6000), "FileShareHost fs_dl 完成：fs_dl_begin → FSDL 帧 → fs_dl_end");
            JsonObject begin = out.last("fs_dl_begin");
            JsonObject end = out.last("fs_dl_end");
            byte[] got = out.bytes(FileShareCodec.TAG_DL, 21);
            int dlFrames = out.count(FileShareCodec.TAG_DL, 21);
            int dlMax = out.maxPayload(FileShareCodec.TAG_DL, 21);
            check(begin != null && begin.get("id").getAsInt() == 21 && "a.txt".equals(begin.get("name").getAsString())
                && begin.get("size").getAsLong() == big.length, "fs_dl_begin 含 id/name/size");
            check(end != null && end.get("ok").getAsBoolean() && Arrays.equals(got, big) && got.length == big.length,
                "FSDL 帧拼接后与源文件 50000 字节完全一致（md5 待比对）");
            check(dlFrames >= 4 && dlMax > 0 && dlMax <= FileShareCodec.MAX_CHUNK,
                "FSDL 每帧数据 ≤16KB，50000 字节拆成 " + dlFrames + " 帧（max=" + dlMax + "）");

            out.clear();
            host.onText(json("{\"t\":\"fs_dl\",\"id\":22,\"path\":\"a_dir\"}"));
            JsonObject dirErr = out.last("fs_err");
            check(dirErr != null && dirErr.get("id").getAsInt() == 22 && dirErr.get("msg").getAsString().contains("目录"),
                "FileShareHost 拒绝把目录当文件下载");
            out.clear();
            host.onText(json("{\"t\":\"fs_dl\",\"id\":23,\"path\":\"../outside.txt\"}"));
            JsonObject travErr = out.last("fs_err");
            check(travErr != null && travErr.get("id").getAsInt() == 23 && out.bytes(FileShareCodec.TAG_DL, 23).length == 0,
                "FileShareHost fs_dl 拒绝 ../ 越界（outside.txt 未泄露）");

            // fs_dl "offset" (protocol extension for HTTP Range / streaming; optional, default 0 = old behavior)
            out.clear();
            JsonObject offReq = new JsonObject();
            offReq.addProperty("t", "fs_dl"); offReq.addProperty("id", 24); offReq.addProperty("path", "a.txt"); offReq.addProperty("offset", 20000);
            host.onText(offReq);
            check(waitFor(() -> out.last("fs_dl_end") != null, 6000), "fs_dl offset=20000 完成（fs_dl_begin → FSDL 帧 → fs_dl_end）");
            JsonObject offBegin = out.last("fs_dl_begin");
            byte[] offBytes = out.bytes(FileShareCodec.TAG_DL, 24);
            check(offBegin != null && offBegin.has("offset") && offBegin.get("offset").getAsLong() == 20000
                && offBegin.get("size").getAsLong() == big.length
                && offBytes.length == big.length - 20000 && Arrays.equals(offBytes, Arrays.copyOfRange(big, 20000, big.length)),
                "offset=20000：fs_dl_begin 回 offset=20000、只发 30000 字节且与源文件 [20000..] 完全一致");
            out.clear();
            JsonObject offBad = new JsonObject();
            offBad.addProperty("t", "fs_dl"); offBad.addProperty("id", 25); offBad.addProperty("path", "a.txt"); offBad.addProperty("offset", 60000);
            host.onText(offBad);
            JsonObject offErr = out.last("fs_err");
            check(offErr != null && offErr.get("id").getAsInt() == 25 && out.last("fs_dl_begin") == null
                && offErr.get("msg").getAsString().contains("offset"), "offset=60000 越界（>50000）→ fs_err，不发 fs_dl_begin");
            out.clear();
            JsonObject negReq = new JsonObject();
            negReq.addProperty("t", "fs_dl"); negReq.addProperty("id", 26); negReq.addProperty("path", "a.txt"); negReq.addProperty("offset", -1);
            host.onText(negReq);
            JsonObject negErr = out.last("fs_err");
            check(negErr != null && negErr.get("id").getAsInt() == 26 && negErr.get("msg").getAsString().contains("offset"),
                "offset=-1 负数 → fs_err");
            out.clear();
            host.onText(json("{\"t\":\"fs_dl\",\"id\":27,\"path\":\"a.txt\"}")); // no offset field = old client
            check(waitFor(() -> out.last("fs_dl_end") != null, 6000) && out.bytes(FileShareCodec.TAG_DL, 27).length == big.length
                && Arrays.equals(out.bytes(FileShareCodec.TAG_DL, 27), big),
                "不传 offset（旧客户端）→ 仍从 0 发完整 50000 字节，行为与旧版一致");
            out.clear();
            JsonObject tailReq = new JsonObject();
            tailReq.addProperty("t", "fs_dl"); tailReq.addProperty("id", 28); tailReq.addProperty("path", "a.txt"); tailReq.addProperty("offset", big.length);
            host.onText(tailReq);
            check(waitFor(() -> out.last("fs_dl_end") != null, 4000) && out.bytes(FileShareCodec.TAG_DL, 28).length == 0
                && out.last("fs_dl_begin").get("offset").getAsLong() == big.length,
                "offset=文件大小（50000）→ 空尾段：0 数据帧，fs_dl_end ok");

            // upload: fs_ul_begin → fs_ul_ready → FSUL frames → fs_ul_end → fs_dl_done
            byte[] up = new byte[40000];
            for (int i = 0; i < up.length; i++) up[i] = (byte) ((i * 17 + 3) & 0xFF);
            out.clear();
            host.onText(json("{\"t\":\"fs_ul_begin\",\"id\":31,\"dir\":\"\",\"name\":\"uploaded.bin\",\"size\":" + up.length + "}"));
            check(out.last("fs_ul_ready") != null && out.last("fs_ul_ready").get("id").getAsInt() == 31,
                "fs_ul_begin → fs_ul_ready");
            check(!new File(share, "uploaded.bin").exists() && hasPartFiles(share), "上传中只写 .part，未到 fs_ul_end 不出现最终文件");
            feedUpload(host, 31, up);
            check(!new File(share, "uploaded.bin").exists(), "FSUL 帧到达后仍为 .part，改名只发生在 fs_ul_end");
            host.onText(json("{\"t\":\"fs_ul_end\",\"id\":31}"));
            JsonObject done = out.last("fs_ul_done");
            File upFile = new File(share, "uploaded.bin");
            check(done != null && done.get("ok").getAsBoolean() && done.get("bytes").getAsLong() == up.length
                && done.get("id").getAsInt() == 31, "fs_ul_end → fs_ul_done ok bytes=" + up.length);
            check(upFile.exists() && Arrays.equals(java.nio.file.Files.readAllBytes(upFile.toPath()), up),
                "FSUL 帧写入文件的 40000 字节与上传源一致");
            check(!hasPartFiles(share), "上传完成后 .part 已清理");

            out.clear();
            host.onText(json("{\"t\":\"fs_ul_begin\",\"id\":32,\"dir\":\"\",\"name\":\"uploaded.bin\",\"size\":" + up.length + "}"));
            check(out.last("fs_ul_ready") != null, "重复文件名上传仍返回 fs_ul_ready");
            feedUpload(host, 32, up);
            host.onText(json("{\"t\":\"fs_ul_end\",\"id\":32}"));
            File dup = new File(share, "uploaded (1).bin");
            check(dup.exists() && Arrays.equals(java.nio.file.Files.readAllBytes(dup.toPath()), up)
                && new File(share, "uploaded.bin").exists(), "重名自动加后缀：uploaded.bin → uploaded (1).bin（扩展名前）");

            String[][] badUploads = { { "", "..\\evil.txt" }, { "", "CON" }, { "../", "evil.txt" }, { "C:\\", "evil.txt" } };
            int upRejected = 0, upBadId = 60;
            for (String[] bu : badUploads) {
                out.clear();
                JsonObject req = new JsonObject();
                req.addProperty("t", "fs_ul_begin");
                req.addProperty("id", ++upBadId);
                req.addProperty("dir", bu[0]);
                req.addProperty("name", bu[1]);
                req.addProperty("size", 10);
                host.onText(req);
                JsonObject e = out.last("fs_err");
                if (e != null && e.get("id").getAsInt() == upBadId) upRejected++;
            }
            check(upRejected == badUploads.length, "FileShareHost fs_ul_begin 拒绝路径穿越/盘符/设备名文件名（" + upRejected + "/" + badUploads.length + "）");
            out.clear();
            host.onText(json("{\"t\":\"fs_ul_begin\",\"id\":70,\"dir\":\"\",\"name\":\"huge.bin\",\"size\":" + (FileShareCodec.MAX_FILE + 1) + "}"));
            JsonObject hugeErr = out.last("fs_err");
            check(hugeErr != null && hugeErr.get("id").getAsInt() == 70 && hugeErr.get("msg").getAsString().contains("4GB"),
                "FileShareHost 拒绝 >4GB 的上传");

            // upload cancel cleans the .part
            out.clear();
            host.onText(json("{\"t\":\"fs_ul_begin\",\"id\":37,\"dir\":\"\",\"name\":\"cancel.bin\",\"size\":1000}"));
            check(out.last("fs_ul_ready") != null, "取消测试：上传已 ready");
            host.onBinary(FileShareCodec.frame(FileShareCodec.TAG_UL, 37, new byte[500], 0, 500));
            check(hasPartFiles(share), "取消前 .part 存在");
            host.onText(json("{\"t\":\"fs_ul_cancel\",\"id\":37}"));
            check(!hasPartFiles(share) && !new File(share, "cancel.bin").exists() && host.activeUploadsForTest() == 0,
                "fs_ul_cancel 清理 .part，不生成最终文件");
            out.clear();
            host.onText(json("{\"t\":\"fs_ul_end\",\"id\":37}"));
            check(out.last("fs_ul_done") == null, "取消后的 fs_ul_end 不会完成上传");

            // download cancel + flow control (bufferedAmount > 256KB blocks the sender)
            out.clear();
            out.buffered = Long.MAX_VALUE;
            host.onText(json("{\"t\":\"fs_dl\",\"id\":41,\"path\":\"a.txt\"}"));
            check(waitFor(() -> out.last("fs_dl_begin") != null, 2000), "流控测试：下载已开始（begin 已发）");
            Thread.sleep(150);
            int framesWhileBlocked = out.count(FileShareCodec.TAG_DL, 41);
            host.onText(json("{\"t\":\"fs_dl_cancel\",\"id\":41}"));
            out.buffered = 0;
            check(waitFor(() -> fHost.activeDownloadsForTest() == 0, 3000), "fs_dl_cancel 后发送线程退出");
            check(framesWhileBlocked == 0 && out.last("fs_dl_end") == null,
                "bufferedAmount>256KB 时不发送数据帧；取消后不再发送 fs_dl_end（帧数=" + framesWhileBlocked + "）");

            // session close removes unfinished .part
            out.clear();
            out.buffered = 0;
            host.onText(json("{\"t\":\"fs_ul_begin\",\"id\":51,\"dir\":\"\",\"name\":\"closing.bin\",\"size\":1000}"));
            check(out.last("fs_ul_ready") != null, "会话结束测试：上传已 ready");
            host.onBinary(FileShareCodec.frame(FileShareCodec.TAG_UL, 51, new byte[100], 0, 100));
            host.close();
            check(!hasPartFiles(share) && !new File(share, "closing.bin").exists() && host.activeUploadsForTest() == 0,
                "FileShareHost.close()（会话结束）清理未完成上传的 .part");
            out.clear();
            host.onText(json("{\"t\":\"fs_info\"}"));
            check(out.last("fs_info") == null, "关闭后的 FileShareHost 不再响应");

            // restricted folder missing → fs_err on fs_info/fs_list (restricted mode stays strict; no silent fallback)
            FakeFsOut out2 = new FakeFsOut();
            FileShareHost hMiss = new FileShareHost(() -> new File(base, "no-such-share").getAbsolutePath(), out2, s -> { });
            hMiss.onText(json("{\"t\":\"fs_info\"}"));
            JsonObject e2 = out2.last("fs_err");
            check(e2 != null && e2.get("id").getAsInt() == 0 && e2.get("msg").getAsString().contains("共享文件夹"),
                "受限目录不存在：fs_info → fs_err（不静默降级为整机）");
            out2.clear();
            hMiss.onText(json("{\"t\":\"fs_list\",\"id\":9,\"path\":\"\"}"));
            JsonObject e3 = out2.last("fs_err");
            check(e3 != null && e3.get("id").getAsInt() == 9, "受限目录不存在：fs_list → fs_err id=9");
            hMiss.close();

            // ---------- whole-machine mode (empty fileShareRoot = default): drive list -> C: -> sub dirs, download/upload ----------
            FakeFsOut wout = new FakeFsOut();
            java.util.List<String> wlogs = Collections.synchronizedList(new ArrayList<>());
            wh = new FileShareHost(() -> "", wout, wlogs::add);
            check(wlogs.stream().anyMatch(l -> l != null && l.contains("整机模式")), "整机模式日志记录「共享开启 …（整机模式）」");
            check(FileShareCodec.isWholeMachineRootName(FileShareCodec.WHOLE_MACHINE_ROOT)
                && !FileShareCodec.isWholeMachineRootName("share"), "整机模式 root 标记常量匹配（整台电脑（所有磁盘））");
            wout.clear();
            wh.onText(json("{\"t\":\"fs_info\"}"));
            JsonObject winfo = wout.last("fs_info");
            check(winfo != null && winfo.get("enabled").getAsBoolean()
                && FileShareCodec.WHOLE_MACHINE_ROOT.equals(winfo.get("root").getAsString()),
                "整机模式 fs_info → root=整台电脑（所有磁盘） enabled=true（无「未开启文件共享」）");

            wout.clear();
            wh.onText(json("{\"t\":\"fs_list\",\"id\":81,\"path\":\"\"}"));
            JsonObject wroot = wout.last("fs_list");
            String wrootRaw = wout.lastRaw("fs_list");
            if (wrootRaw != null) print("整机模式 fs_list 实际输出（根）：" + wrootRaw);
            JsonArray wd = wroot == null ? null : wroot.getAsJsonArray("entries");
            check(wroot != null && wroot.get("id").getAsInt() == 81 && "".equals(wroot.get("path").getAsString())
                && wroot.get("parent").isJsonNull() && wd != null && wd.size() > 0,
                "整机模式 fs_list 根：返回本机磁盘条目（" + (wd == null ? 0 : wd.size()) + " 个），path=\"\"、parent=null");
            int driveOk = 0; char prevLetter = 0; boolean sortedByLetter = true; String cEntryName = null;
            java.util.Set<Character> presentLetters = new java.util.HashSet<>();
            for (File r : File.listRoots()) {
                String p = r.getPath();
                if (p != null && p.length() >= 2 && p.charAt(1) == ':') presentLetters.add(Character.toUpperCase(p.charAt(0)));
            }
            if (wd != null) {
                for (int i = 0; i < wd.size(); i++) {
                    JsonObject en = wd.get(i).getAsJsonObject();
                    String nm = en.get("name").getAsString();
                    java.util.regex.Matcher mm = java.util.regex.Pattern.compile("^([A-Z]):$").matcher(nm);
                    boolean pathField = en.has("path") && nm.equals(en.get("path").getAsString());
                    if (mm.find() && en.get("dir").getAsBoolean() && pathField) {
                        driveOk++;
                        char L = mm.group(1).charAt(0);
                        if (L <= prevLetter) sortedByLetter = false;
                        prevLetter = L;
                        if (L == 'C') cEntryName = nm;
                    }
                }
            }
            check(wd != null && driveOk == wd.size() && driveOk > 0 && sortedByLetter,
                "整机模式盘符条目：" + driveOk + "/" + (wd == null ? 0 : wd.size())
                    + " 个 name=\"C:\"/\"D:\"…（手机 1.4.5 直接拼 entry.name 可进入）、dir=true、附带 path 字段、按盘符升序");
            int expectedDrives = 0;
            for (File r : File.listRoots()) {
                String p = r.getPath();
                if (p == null || p.length() < 2 || p.charAt(1) != ':') continue;
                char L = Character.toUpperCase(p.charAt(0));
                int type = FileShareHost.driveType(L + ":\\");
                boolean ready;
                try { ready = r.isDirectory(); } catch (Throwable t) { ready = false; }
                if (ready && (type == 2 || type == 3)) expectedDrives++;
            }
            check(driveOk == expectedDrives, "整机模式只列出本机固定/可移动磁盘（" + driveOk + "/" + expectedDrives + "，不含网络盘/CD-ROM）");
            int capOk = 0;
            if (wd != null) {
                for (int i = 0; i < wd.size(); i++) {
                    JsonObject en = wd.get(i).getAsJsonObject();
                    if (en.has("total") && en.has("free") && en.get("total").getAsLong() > 0 && en.get("free").getAsLong() >= 0
                        && en.get("free").getAsLong() <= en.get("total").getAsLong()) capOk++;
                }
            }
            check(capOk > 0 && capOk <= driveOk, "整机模式盘符条目带容量字段 total/free（手机驱动器容量条用；拿不到则省略）：" + capOk + "/" + driveOk);
            check(cEntryName != null, "整机模式盘符列表含 C:（" + cEntryName + "）");

            // mobile 1.4.5 navigation: list(join(currentPath, entry.name)) → list("Windows (C:)") must enter C:
            wout.clear();
            if (cEntryName != null) {
                JsonObject nav = new JsonObject();
                nav.addProperty("t", "fs_list"); nav.addProperty("id", 82); nav.addProperty("path", cEntryName);
                wh.onText(nav);
            }
            JsonObject cList = wout.last("fs_list");
            check(cList != null && cList.get("id").getAsInt() == 82 && "C:".equals(cList.get("path").getAsString())
                && "".equals(cList.get("parent").getAsString()) && cList.getAsJsonArray("entries").size() > 0,
                "整机模式用手机端拼法（entry.name=\"" + cEntryName + "\"）进入 C: → path=\"C:\"、parent=\"\"、列出 C 盘目录");
            wout.clear();
            wh.onText(json("{\"t\":\"fs_list\",\"id\":83,\"path\":\"C:/\"}"));
            JsonObject c2 = wout.last("fs_list");
            check(c2 != null && "C:".equals(c2.get("path").getAsString()) && "".equals(c2.get("parent").getAsString())
                && c2.getAsJsonArray("entries").size() > 0, "整机模式 fs_list path=\"C:/\" → path=\"C:\"、parent=\"\"");
            File usersDir = new File("C:\\Users");
            if (usersDir.isDirectory()) {
                wout.clear();
                wh.onText(json("{\"t\":\"fs_list\",\"id\":84,\"path\":\"C:/Users\"}"));
                JsonObject i = wout.last("fs_list");
                check(i != null && "C:/Users".equals(i.get("path").getAsString()) && "C:".equals(i.get("parent").getAsString())
                    && i.getAsJsonArray("entries").size() > 0, "整机模式 fs_list \"C:/Users\" → path=\"C:/Users\"、parent=\"C:\"");
                if (cEntryName != null) {
                    wout.clear();
                    JsonObject aliasSub = new JsonObject();
                    aliasSub.addProperty("t", "fs_list"); aliasSub.addProperty("id", 86); aliasSub.addProperty("path", cEntryName + "/Users");
                    wh.onText(aliasSub);
                    JsonObject as = wout.last("fs_list");
                    check(as != null && "C:/Users".equals(as.get("path").getAsString()),
                        "整机模式 盘符条目名+子路径（\"" + cEntryName + "/Users\"）→ path=\"C:/Users\"");
                }
            } else {
                check(false, "C:\\\\Users 不存在（无法测试 C:/Users 子目录导航）");
            }

            // absolute drive path of the temp test folder: list + download a.txt + upload whole-upload.bin
            String wholeShare = share.getAbsoluteFile().getPath().replace('\\', '/');
            wout.clear();
            {
                JsonObject req = new JsonObject();
                req.addProperty("t", "fs_list"); req.addProperty("id", 87); req.addProperty("path", wholeShare);
                wh.onText(req);
            }
            JsonObject wl = wout.last("fs_list");
            boolean wlHasCore = false;
            if (wl != null) {
                java.util.Set<String> wnames = new java.util.HashSet<>();
                for (int i = 0; i < wl.getAsJsonArray("entries").size(); i++) wnames.add(wl.getAsJsonArray("entries").get(i).getAsJsonObject().get("name").getAsString());
                wlHasCore = wnames.contains("a_dir") && wnames.contains("a.txt") && wnames.contains("b.txt");
            }
            check(wl != null && wholeShare.equals(wl.get("path").getAsString()) && wlHasCore,
                "整机模式 fs_list 任意盘符绝对目录（" + wholeShare + "）：路径回显，含 a_dir/a.txt/b.txt");
            wout.clear();
            {
                JsonObject req = new JsonObject();
                req.addProperty("t", "fs_dl"); req.addProperty("id", 88); req.addProperty("path", wholeShare + "/a.txt");
                wh.onText(req);
            }
            check(waitFor(() -> wout.last("fs_dl_end") != null, 6000), "整机模式 fs_dl（绝对盘符路径）完成：fs_dl_begin → FSDL 帧 → fs_dl_end");
            if (wout.last("fs_dl_end") != null) {
                byte[] wGot = wout.bytes(FileShareCodec.TAG_DL, 88);
                check(Arrays.equals(wGot, big) && wGot.length == big.length, "整机模式下载 " + wholeShare + "/a.txt：50000 字节一致");
            }
            wout.clear();
            {
                JsonObject req = new JsonObject();
                req.addProperty("t", "fs_dl"); req.addProperty("id", 89); req.addProperty("path", wholeShare + "/a_dir");
                wh.onText(req);
            }
            JsonObject wDirErr = wout.last("fs_err");
            check(wDirErr != null && wDirErr.get("id").getAsInt() == 89 && wDirErr.get("msg").getAsString().contains("目录"),
                "整机模式拒绝把目录当文件下载（" + wholeShare + "/a_dir）");

            // traversal / UNC / POSIX absolute / unknown drive rejected
            char missingLetter = 0;
            for (char c = 'Z'; c >= 'A'; c--) if (!presentLetters.contains(c)) { missingLetter = c; break; }
            java.util.List<String> wBad = new ArrayList<>();
            wBad.add("../outside.txt");
            wBad.add(wholeShare + "/../outside.txt");
            wBad.add("//server/share/x");
            wBad.add("\\\\server\\share\\x");
            wBad.add("/etc/passwd");
            wBad.add("NUL");
            if (missingLetter != 0) {
                wBad.add(missingLetter + ":/");
                wBad.add("不存在的磁盘 (" + missingLetter + ":)"); // drive-list-entry alias for a missing drive
            }
            int wRej = 0, wId = 200;
            for (String bp : wBad) {
                wout.clear();
                JsonObject req = new JsonObject();
                req.addProperty("t", "fs_list"); req.addProperty("id", ++wId); req.addProperty("path", bp);
                wh.onText(req);
                JsonObject e = wout.last("fs_err");
                if (e != null && e.get("id").getAsInt() == wId) wRej++;
            }
            check(wRej == wBad.size(), "整机模式拒绝 ../、越界、UNC/网络路径、POSIX 绝对路径、无效盘符（" + wRej + "/" + wBad.size() + "）");

            wout.clear();
            {
                JsonObject req = new JsonObject();
                req.addProperty("t", "fs_ul_begin"); req.addProperty("id", 300);
                req.addProperty("dir", wholeShare); req.addProperty("name", "whole-upload.bin"); req.addProperty("size", up.length);
                wh.onText(req);
            }
            check(wout.last("fs_ul_ready") != null, "整机模式 fs_ul_begin（绝对盘符 dir）→ fs_ul_ready");
            feedUpload(wh, 300, up);
            wh.onText(json("{\"t\":\"fs_ul_end\",\"id\":300}"));
            JsonObject wdone = wout.last("fs_ul_done");
            File wUp = new File(share, "whole-upload.bin");
            check(wdone != null && wdone.get("ok").getAsBoolean() && wdone.get("bytes").getAsLong() == up.length
                && wUp.exists() && Arrays.equals(java.nio.file.Files.readAllBytes(wUp.toPath()), up),
                "整机模式上传到 " + wholeShare + " → 40000 字节落盘一致，fs_ul_done ok");
            wout.clear();
            wh.onText(json("{\"t\":\"fs_ul_begin\",\"id\":301,\"dir\":\"\",\"name\":\"root.bin\",\"size\":10}"));
            JsonObject rootUpErr = wout.last("fs_err");
            check(rootUpErr != null && rootUpErr.get("id").getAsInt() == 301 && rootUpErr.get("msg").getAsString().contains("磁盘"),
                "整机模式 fs_ul_begin dir=\"\"（盘符列表根）被拒绝：请先进入磁盘内的目录再上传");
            wout.clear();
            {
                JsonObject req = new JsonObject();
                req.addProperty("t", "fs_ul_begin"); req.addProperty("id", 302);
                req.addProperty("dir", "../"); req.addProperty("name", "evil.bin"); req.addProperty("size", 10);
                wh.onText(req);
            }
            JsonObject upTravErr = wout.last("fs_err");
            check(upTravErr != null && upTravErr.get("id").getAsInt() == 302,
                "整机模式 fs_ul_begin 拒绝 dir=\"../\" 越界");
            check(!hasPartFiles(share), "整机模式上传完成后无残留 .part");
            wh.close();
            check(wh.activeUploadsForTest() == 0 && wh.activeDownloadsForTest() == 0, "整机模式 FileShareHost.close() 后无传输残留");
            wout.clear();
            wh.onText(json("{\"t\":\"fs_list\",\"id\":400,\"path\":\"\"}"));
            check(wout.last("fs_list") == null, "整机模式关闭后的 FileShareHost 不再响应");
            wh = null;

            // ---------- FileShareCodec / FileShareController ----------
            byte[] payload = { 9, 8, 7, 6, 5 };
            byte[] fr = FileShareCodec.frame(FileShareCodec.TAG_UL, 0x01020304, payload, 0, payload.length);
            check(fr.length == 13 && fr[0] == 'F' && fr[1] == 'S' && fr[2] == 'U' && fr[3] == 'L'
                && fr[4] == 1 && fr[5] == 2 && fr[6] == 3 && fr[7] == 4
                && FileShareCodec.tagOf(fr) == FileShareCodec.TAG_UL && FileShareCodec.idOf(fr) == 0x01020304
                && FileShareCodec.payloadLength(fr) == 5
                && FileShareCodec.tagOf(FileShareCodec.frame(FileShareCodec.TAG_DL, 7, payload, 1, 2)) == FileShareCodec.TAG_DL,
                "文件帧编码/解码：4 字节 ASCII 标识（FSUL/FSDL）+ 4 字节大端有符号 id + 数据");
            boolean tooBig = false;
            try { FileShareCodec.frame(FileShareCodec.TAG_DL, 1, new byte[FileShareCodec.MAX_CHUNK + 1], 0, FileShareCodec.MAX_CHUNK + 1); }
            catch (IllegalArgumentException e) { tooBig = true; }
            check(tooBig && FileShareCodec.MAX_CHUNK == 16 * 1024 && FileShareCodec.MAX_BUFFERED == 256 * 1024,
                "单帧上限 16KB、发送流控阈值 256KB");
            check("a (1).txt".equals(FileShareCodec.numbered("a.txt", 1)) && "readme (2)".equals(FileShareCodec.numbered("readme", 2))
                && "a.txt".equals(FileShareCodec.numbered("a.txt", 0)) && "arc.tar (1).gz".equals(FileShareCodec.numbered("arc.tar.gz", 1)),
                "重名编号在扩展名前：a.txt → a (1).txt");
            check("CON".equals(FileShareCodec.safeName("CON", "download.bin")) || "download.bin".equals(FileShareCodec.safeName("CON", "download.bin")),
                "safeName 处理保留设备名");
            check("x.txt".equals(FileShareCodec.safeName("..\\..\\x.txt", "f")), "safeName 去掉路径部分");

            if (oldDownloads == null) {
                check("依宇远程".equals(FileShareController.downloadsDir().getName()), "默认下载目录名为 依宇远程（<user.home>\\Downloads\\依宇远程）");
            }
            File dlDir = new File(base, "dl");
            System.setProperty("xk.fileshare.downloads", dlDir.getAbsolutePath());

            FakeFsOut cout = new FakeFsOut();
            fc = new FileShareController(cout);
            FsRec rec = new FsRec();
            fc.setListener(rec);

            cout.clear();
            fc.requestInfo();
            check(cout.countType("fs_info") == 1, "FileShareController.requestInfo → fs_info");
            fc.onText(json("{\"t\":\"fs_info\",\"root\":\"share\",\"enabled\":true}"));
            check(rec.infoCount == 1 && "share".equals(rec.infoRoot) && rec.infoEnabled && rec.infoErr == null,
                "FileShareController 解析 fs_info → onInfo(root, enabled)");
            cout.clear();
            fc.requestInfo();
            fc.onText(json("{\"t\":\"fs_err\",\"id\":0,\"msg\":\"未开启文件共享\"}"));
            check(rec.infoCount == 2 && !rec.infoEnabled && "未开启文件共享".equals(rec.infoErr),
                "FileShareController fs_err id=0 → onInfo(error)");

            cout.clear();
            int lid = fc.list("");
            JsonObject lreq = cout.last("fs_list");
            check(lreq != null && lreq.get("id").getAsInt() == lid && "".equals(lreq.get("path").getAsString()),
                "FileShareController.list → fs_list（递增 id、path=\"\"）");
            fc.onText(json("{\"t\":\"fs_list\",\"id\":" + lid + ",\"path\":\"\",\"parent\":null,\"entries\":["
                + "{\"name\":\"d\",\"dir\":true,\"size\":0,\"mtime\":1},{\"name\":\"f.txt\",\"dir\":false,\"size\":3,\"mtime\":2}]}"));
            check(rec.listId == lid && rec.listParent == null && rec.listEntries != null && rec.listEntries.size() == 2
                && rec.listEntries.get(0).dir && "f.txt".equals(rec.listEntries.get(1).name)
                && rec.listEntries.get(1).size == 3 && rec.listEntries.get(1).mtime == 2,
                "FileShareController 解析 fs_list（条目名/目录/大小/时间/parent=null）");
            cout.clear();
            int lid2 = fc.list("x");
            fc.onText(json("{\"t\":\"fs_err\",\"id\":" + lid2 + ",\"msg\":\"目录不存在\"}"));
            check(rec.failId == lid2 && "目录不存在".equals(rec.failMsg), "FileShareController 列表 fs_err → onFailed(id)");

            // download: decode FSDL frames, write .part, rename on fs_dl_end
            byte[] dlData = new byte[40000];
            for (int i = 0; i < dlData.length; i++) dlData[i] = (byte) ((i * 13 + 5) & 0xFF);
            cout.clear();
            rec.resetDownload();
            int did = fc.download("big.bin");
            JsonObject dreq = cout.last("fs_dl");
            check(dreq != null && dreq.get("id").getAsInt() == did && "big.bin".equals(dreq.get("path").getAsString()),
                "FileShareController.download → fs_dl");
            fc.onText(json("{\"t\":\"fs_dl_begin\",\"id\":" + did + ",\"name\":\"big.bin\",\"size\":" + dlData.length + "}"));
            for (int off = 0; off < dlData.length; off += 7000) {
                int n = Math.min(7000, dlData.length - off);
                fc.onBinary(FileShareCodec.frame(FileShareCodec.TAG_DL, did, dlData, off, n));
            }
            File dlTarget = new File(dlDir, "big.bin");
            check(!dlTarget.exists() && partCount(dlDir) == 1, "下载中写 .part（完成前无最终文件）");
            fc.onText(json("{\"t\":\"fs_dl_end\",\"id\":" + did + ",\"ok\":true}"));
            check(rec.doneId == did && rec.doneFile != null && rec.doneFile.getAbsoluteFile().equals(dlTarget.getAbsoluteFile())
                && Arrays.equals(java.nio.file.Files.readAllBytes(dlTarget.toPath()), dlData),
                "FileShareController 解码 FSDL → 写 .part → 完成改名；40000 字节与源一致");
            check(!hasPartFiles(dlDir) && rec.lastTotal == dlData.length && rec.lastDone == dlData.length && rec.lastUpload == false,
                "下载完成清理 .part，进度回调 done=total=" + dlData.length);
            try {
                fc.onBinary(new byte[] { 1, 2, 3 });
                fc.onBinary(FileShareCodec.frame(FileShareCodec.TAG_UL, 999, new byte[4], 0, 4));
                check(true, "FileShareController 忽略坏的/非 FSDL 二进制帧（不抛异常）");
            } catch (Throwable t) { check(false, "坏二进制帧处理异常: " + t); }

            // second download of the same name gets " (1)"
            rec.resetDownload();
            int didDup = fc.download("big.bin");
            fc.onText(json("{\"t\":\"fs_dl_begin\",\"id\":" + didDup + ",\"name\":\"big.bin\",\"size\":" + dlData.length + "}"));
            for (int off = 0; off < dlData.length; off += 7000) {
                int n = Math.min(7000, dlData.length - off);
                fc.onBinary(FileShareCodec.frame(FileShareCodec.TAG_DL, didDup, dlData, off, n));
            }
            fc.onText(json("{\"t\":\"fs_dl_end\",\"id\":" + didDup + ",\"ok\":true}"));
            check(new File(dlDir, "big (1).bin").exists() && Arrays.equals(java.nio.file.Files.readAllBytes(new File(dlDir, "big (1).bin").toPath()), dlData),
                "本地已有同名下载文件时自动保存为 big (1).bin");

            // cancel a download: .part removed, fs_dl_cancel sent
            int did3 = fc.download("x.bin");
            fc.onText(json("{\"t\":\"fs_dl_begin\",\"id\":" + did3 + ",\"name\":\"x.bin\",\"size\":100}"));
            fc.onBinary(FileShareCodec.frame(FileShareCodec.TAG_DL, did3, new byte[50], 0, 50));
            check(partCount(dlDir) == 1, "取消前 .part 存在（下载 x.bin）");
            fc.cancel(did3);
            check(!hasPartFiles(dlDir) && fc.activeTransfersForTest() == 0
                && cout.last("fs_dl_cancel") != null && cout.last("fs_dl_cancel").get("id").getAsInt() == did3,
                "FileShareController.cancel 下载：删除 .part 并发送 fs_dl_cancel");

            // session close removes a download .part
            int did4 = fc.download("y.bin");
            fc.onText(json("{\"t\":\"fs_dl_begin\",\"id\":" + did4 + ",\"name\":\"y.bin\",\"size\":100}"));
            fc.onBinary(FileShareCodec.frame(FileShareCodec.TAG_DL, did4, new byte[10], 0, 10));
            rec.failId = -1;
            fc.onSessionClosed("会话已断开");
            check(!hasPartFiles(dlDir) && fc.activeTransfersForTest() == 0 && rec.failId == did4 && "会话已断开".equals(rec.failMsg),
                "FileShareController.onSessionClosed 清理 .part 并回调 onFailed(会话已断开)");

            // upload: fs_ul_begin → fs_ul_ready → FSUL frames → fs_ul_end → fs_ul_done
            File upSrc = new File(base, "controller-up.bin");
            byte[] upData = new byte[50000];
            for (int i = 0; i < upData.length; i++) upData[i] = (byte) ((i * 29 + 11) & 0xFF);
            java.nio.file.Files.write(upSrc.toPath(), upData);
            FakeFsOut uout = new FakeFsOut();
            fcu = new FileShareController(uout);
            final FileShareController fcuFinal = fcu;
            FsRec urec = new FsRec();
            fcu.setListener(urec);
            int uid = fcu.upload(upSrc, "a_dir");
            JsonObject ureq = uout.last("fs_ul_begin");
            check(ureq != null && ureq.get("id").getAsInt() == uid && "a_dir".equals(ureq.get("dir").getAsString())
                && "controller-up.bin".equals(ureq.get("name").getAsString()) && ureq.get("size").getAsLong() == upData.length,
                "FileShareController.upload → fs_ul_begin（dir/name/size）");
            fcu.onText(json("{\"t\":\"fs_ul_ready\",\"id\":" + uid + "}"));
            check(waitFor(() -> uout.last("fs_ul_end") != null, 8000),
                "收到 fs_ul_ready → 上传线程发送 FSUL 帧 → fs_ul_end");
            byte[] sent = uout.bytes(FileShareCodec.TAG_UL, uid);
            int ulFrames = uout.count(FileShareCodec.TAG_UL, uid);
            check(Arrays.equals(sent, upData) && sent.length == upData.length && uout.maxPayload(FileShareCodec.TAG_UL, uid) <= FileShareCodec.MAX_CHUNK,
                "FSUL 帧拼接后与上传源 50000 字节完全一致");
            check(ulFrames == (upData.length + FileShareCodec.MAX_CHUNK - 1) / FileShareCodec.MAX_CHUNK,
                "上传按 16KB 分块（" + ulFrames + " 帧）");
            fcu.onText(json("{\"t\":\"fs_ul_done\",\"id\":" + uid + ",\"ok\":true,\"bytes\":" + upData.length + "}"));
            check(urec.upDoneId == uid && urec.upDoneBytes == upData.length && "controller-up.bin".equals(urec.upDoneName),
                "fs_ul_done → onUploadDone(name, bytes)");

            // upload cancel (sender blocked by bufferedAmount, then cancelled)
            int uid2 = fcu.upload(upSrc, "");
            uout.buffered = Long.MAX_VALUE;
            fcu.onText(json("{\"t\":\"fs_ul_ready\",\"id\":" + uid2 + "}"));
            Thread.sleep(80);
            fcu.cancel(uid2);
            check(uout.last("fs_ul_cancel") != null && uout.last("fs_ul_cancel").get("id").getAsInt() == uid2
                && fcuFinal.activeTransfersForTest() == 0 && waitFor(() -> fcuFinal.activeTransfersForTest() == 0, 1500),
                "FileShareController.cancel 上传：发送 fs_ul_cancel 并清理状态");
            uout.buffered = 0;

            // fs_err during upload → onFailed + state cleared
            int uid3 = fcu.upload(upSrc, "");
            fcu.onText(json("{\"t\":\"fs_err\",\"id\":" + uid3 + ",\"msg\":\"上传失败: 磁盘已满\"}"));
            check(urec.failId == uid3 && "上传失败: 磁盘已满".equals(urec.failMsg) && fcu.activeTransfersForTest() == 0,
                "FileShareController 上传 fs_err → onFailed(id) 且清空传输");

            // ---------- panel-level preview tests: text / image / unsupported / too large / truncated / media cache ----------
            testFileSharePreview(base);

            fc.shutdown();
            fcu.shutdown();
        } finally {
            // Always release file handles (Windows cannot delete an open .part) and delete the temp tree.
            try { if (host != null) host.close(); } catch (Exception ignore) { }
            try { if (wh != null) wh.close(); } catch (Exception ignore) { }
            try { if (fc != null) fc.shutdown(); } catch (Exception ignore) { }
            try { if (fcu != null) fcu.shutdown(); } catch (Exception ignore) { }
            if (oldDownloads == null) System.clearProperty("xk.fileshare.downloads");
            else System.setProperty("xk.fileshare.downloads", oldDownloads);
            try { deleteTree(base); } catch (Exception ignore) { }
        }
    }

    // ------------------------------------------------------------------ file share preview (in-panel) tests

    private static JsonObject fsEntry(String name, boolean dir, long size) {
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("dir", dir);
        o.addProperty("size", size);
        o.addProperty("mtime", 1700000000000L);
        return o;
    }

    /** Selects a row by file name and clicks the toolbar 「预览」 button on the EDT; returns the fs_dl request sent (or null). */
    private static JsonObject pvClickPreview(FileSharePanel p, FakeFsOut out, String name) throws Exception {
        final int row = p.findRowForTest(name);
        if (row < 0) return null;
        SwingUtilities.invokeAndWait(() -> p.selectRowForTest(row));
        Thread.sleep(150);
        int before = out.countType("fs_dl");
        SwingUtilities.invokeAndWait(() -> p.previewButtonForTest().doClick());
        Thread.sleep(150);
        return out.countType("fs_dl") > before ? out.last("fs_dl") : null;
    }

    /** Feeds fs_dl_begin + FSDL frames (chunked) + fs_dl_end (ok=true) for a preview request. */
    private static void pvFeed(FileShareController ctrl, int id, String name, byte[] data, int chunk) {
        JsonObject b = new JsonObject();
        b.addProperty("t", "fs_dl_begin"); b.addProperty("id", id); b.addProperty("name", name); b.addProperty("size", data.length);
        ctrl.onText(b);
        for (int off = 0; off < data.length; off += chunk) {
            int n = Math.min(chunk, data.length - off);
            ctrl.onBinary(FileShareCodec.frame(FileShareCodec.TAG_DL, id, data, off, n));
        }
        JsonObject e = new JsonObject();
        e.addProperty("t", "fs_dl_end"); e.addProperty("id", id); e.addProperty("ok", true);
        ctrl.onText(e);
    }

    private static void pvClose(FileSharePanel p) throws Exception {
        SwingUtilities.invokeAndWait(() -> p.closePreviewForTest());
        Thread.sleep(150);
    }

    /** Resilt of a loopback HTTP GET done by httpGet(...) on a background thread (smoke streaming tests). */
    static final class HttpResilt {
        volatile int status = -1;
        volatile String contentRange = "", acceptRanges = "", contentType = "", error = "";
        volatile byte[] body = new byte[0];
    }

    /** Local loopback HTTP GET (127.0.0.1 only) on a background thread; optional Range header. */
    private static Thread httpGet(String url, String range, HttpResilt out) {
        Thread t = new Thread(() -> {
            java.net.HttpURLConnection c = null;
            try {
                c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(15000);
                c.setUseCaches(false);
                if (range != null) c.setRequestProperty("Range", range);
                int st = c.getResponseCode();
                out.status = st;
                out.contentRange = String.valueOf(c.getHeaderField("Content-Range"));
                out.acceptRanges = String.valueOf(c.getHeaderField("Accept-Ranges"));
                out.contentType = String.valueOf(c.getContentType());
                java.io.InputStream in = st >= 400 ? c.getErrorStream() : c.getInputStream();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                if (in != null) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) { bos.write(buf, 0, n); out.body = bos.toByteArray(); }
                    try { in.close(); } catch (Exception ignore) { }
                }
                out.body = bos.toByteArray();
            } catch (Throwable e) {
                out.error = e.getClass().getSimpleName() + ":" + e.getMessage();
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Throwable ignore) { } }
            }
        }, "smoke-http-get");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Waits until a new fs_dl request was sent by the controller and returns it (or null on timeout). */
    private static JsonObject waitForFsDl(FakeFsOut out, long timeoutMs, int before) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (out.countType("fs_dl") > before) return out.last("fs_dl");
            Thread.sleep(30);
        }
        return out.countType("fs_dl") > before ? out.last("fs_dl") : null;
    }

    /**
     * Panel-level preview checks with a real (off-screen) FileSharePanel, a real FileShareController and a fake
     * DataChannel outbound: UTF-8 / GBK text, PNG decode + zoom/fit, unsupported type, oversized image, truncated
     * text (first 256KB + fs_dl_cancel), and media temp-cache preview (mocked system player) with cleanup.
     */
    private static void testFileSharePreview(File base) throws Exception {
        print("--- file share preview tests (in-panel, offline) ---");
        if (app == null) { check(false, "预览测试需要 UiApp"); return; }
        String oldDl = System.getProperty("xk.fileshare.downloads");
        String oldPv = System.getProperty("xk.fileshare.previewdir");
        File dlDir = new File(base, "pv-dl");
        File cacheDir = new File(base, "pv-cache");
        FileSharePanel panel = null;
        FileShareController pfc = null;
        try {
            File png = new File(base, "pic.png");
            BufferedImage img = new BufferedImage(37, 23, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < 23; y++) for (int x = 0; x < 37; x++)
                img.setRGB(x, y, new Color((x * 7) & 255, (y * 11) & 255, (x + y) & 255).getRGB());
            ImageIO.write(img, "png", png);
            byte[] pngBytes = java.nio.file.Files.readAllBytes(png.toPath());
            final String txtText = "第一行 hello preview\n第二行 text 预览\n";
            byte[] txtBytes = txtText.getBytes(StandardCharsets.UTF_8);
            byte[] gbkBytes = "GBK中文预览内容".getBytes("GBK");
            byte[] mp4Bytes = new byte[5000];
            for (int i = 0; i < mp4Bytes.length; i++) mp4Bytes[i] = (byte) ((i * 7 + 1) & 0xFF);

            System.setProperty("xk.fileshare.downloads", dlDir.getAbsolutePath());
            System.setProperty("xk.fileshare.previewdir", cacheDir.getAbsolutePath());
            FakeFsOut out = new FakeFsOut();
            pfc = new FileShareController(out);
            final FileShareController pfcFinal = pfc;
            final FileSharePanel[] ph = new FileSharePanel[1];
            SwingUtilities.invokeAndWait(() -> {
                FileSharePanel p = new FileSharePanel(app.frame(), app, pfcFinal);
                p.setLocation(-4000, -4000);
                p.setVisible(true);
                ph[0] = p;
            });
            panel = ph[0];
            final FileSharePanel fp = panel;

            // info → panel requests fs_list(""); answer with a pseudo directory C:/pv holding the test files
            pfc.onText(json("{\"t\":\"fs_info\",\"root\":\"" + FileShareCodec.WHOLE_MACHINE_ROOT + "\",\"enabled\":true}"));
            JsonObject lreq = null;
            long t0 = System.currentTimeMillis();
            while (System.currentTimeMillis() - t0 < 3000 && (lreq = out.last("fs_list")) == null) Thread.sleep(40);
            check(lreq != null, "预览测试：面板请求 fs_info 后自动请求根目录列表");
            int lid = lreq == null ? -1 : lreq.get("id").getAsInt();
            JsonArray es = new JsonArray();
            es.add(fsEntry("pic.png", false, pngBytes.length));
            es.add(fsEntry("note.txt", false, txtBytes.length));
            es.add(fsEntry("gbk.txt", false, gbkBytes.length));
            es.add(fsEntry("doc.pdf", false, 1234));
            es.add(fsEntry("huge.png", false, 11L * 1024 * 1024));
            es.add(fsEntry("clip.mp4", false, mp4Bytes.length));
            es.add(fsEntry("big.log", false, 3000000));
            es.add(fsEntry("clip2.mp4", false, 5000));
            JsonObject listResp = new JsonObject();
            listResp.addProperty("t", "fs_list"); listResp.addProperty("id", lid);
            listResp.addProperty("path", "C:/pv"); listResp.addProperty("parent", "C:");
            listResp.add("entries", es);
            pfc.onText(listResp);
            check(waitFor(() -> fp.rowCountForTest() == 8, 3000), "预览测试：面板表格显示 8 个文件（C:/pv）");
            shot(fp, "14_files_panel.png");

            // ---- text (UTF-8): fs_dl → in-memory → text area; no file in Downloads
            JsonObject req = pvClickPreview(fp, out, "note.txt");
            check(req != null && "C:/pv/note.txt".equals(req.get("path").getAsString()),
                "面板「预览」文本文件：发起 fs_dl（path=C:/pv/note.txt，同一协议）");
            if (req != null) pvFeed(pfc, req.get("id").getAsInt(), "note.txt", txtBytes, 7);
            check(waitFor(() -> fp.previewOpenForTest() && txtText.equals(fp.previewTextForTest()), 3000),
                "文本预览：面板只读区显示 UTF-8 全文（含中文两行）");
            check(fp.previewInfoForTest().contains("已显示全部") && fp.previewInfoForTest().contains("UTF-8"),
                "文本预览信息行：" + fp.previewInfoForTest());
            check(!new File(dlDir, "note.txt").exists(),
                "文本预览只在内存中：Downloads 目录没有 note.txt 副本");
            pvClose(fp);
            check(!fp.previewOpenForTest(), "关闭预览返回文件列表");

            // ---- image (PNG 37x23): decode in panel, dimensions + zoom/fit
            req = pvClickPreview(fp, out, "pic.png");
            check(req != null && "C:/pv/pic.png".equals(req.get("path").getAsString()), "面板「预览」图片：发起 fs_dl（path=C:/pv/pic.png）");
            if (req != null) pvFeed(pfc, req.get("id").getAsInt(), "pic.png", pngBytes, 5000);
            check(waitFor(() -> fp.previewImageWidthForTest() == 37 && fp.previewImageHeightForTest() == 23, 3000),
                "图片预览：ImageIO 解码 PNG，宽高 37×23 正确");
            check(fp.previewInfoForTest().contains("37×23") && fp.previewInfoForTest().contains("适应窗口"),
                "图片预览信息行含尺寸与「适应窗口」：" + fp.previewInfoForTest());
            SwingUtilities.invokeAndWait(() -> ((AbstractButton) find(fp, "previewZoomIn")).doClick());
            Thread.sleep(120);
            check(fp.previewInfoForTest().contains("%") && !fp.previewInfoForTest().contains("适应窗口"),
                "图片「放大」：显示缩放百分比（" + fp.previewInfoForTest() + "）");
            SwingUtilities.invokeAndWait(() -> ((AbstractButton) find(fp, "previewFit")).doClick());
            Thread.sleep(120);
            check(fp.previewInfoForTest().contains("适应窗口"), "图片「适应窗口」：恢复自适应缩放");
            check(!new File(dlDir, "pic.png").exists(), "图片预览只在内存中：Downloads 目录没有 pic.png 副本");
            shot(fp, "14b_files_preview_image.png");
            pvClose(fp);

            // ---- text (GBK fallback)
            req = pvClickPreview(fp, out, "gbk.txt");
            if (req != null) pvFeed(pfc, req.get("id").getAsInt(), "gbk.txt", gbkBytes, 100);
            check(waitFor(() -> fp.previewOpenForTest() && fp.previewTextForTest().contains("GBK中文预览内容"), 3000),
                "文本预览：UTF-8 解码失败时用 GBK 兜底（中文正常显示）");
            check(fp.previewInfoForTest().contains("GBK"), "GBK 兜底在信息行标注：" + fp.previewInfoForTest());
            pvClose(fp);

            // ---- unsupported type: message, no fs_dl, download button still offered
            int dlBefore = out.countType("fs_dl");
            pvClickPreview(fp, out, "doc.pdf");
            check(waitFor(() -> fp.previewOpenForTest() && fp.previewMessageForTest().contains("不支持在线预览"), 2000)
                && fp.previewMessageForTest().contains("请下载后用系统应用打开") && out.countType("fs_dl") == dlBefore,
                "不支持的类型（pdf）预览：提示「不支持在线预览，请下载后用系统应用打开」，不发起下载");
            Component pvDlBtn = find(fp, "previewDownload");
            check(pvDlBtn instanceof JComponent && ((JComponent) pvDlBtn).isShowing(), "不支持的预览仍保留「下载」按钮");
            pvClose(fp);

            // ---- oversized image (11MB > 10MB): immediate hint, no fs_dl
            dlBefore = out.countType("fs_dl");
            pvClickPreview(fp, out, "huge.png");
            check(waitFor(() -> fp.previewOpenForTest() && fp.previewMessageForTest().contains("文件较大，请下载后查看"), 2000)
                && out.countType("fs_dl") == dlBefore,
                "超过上限（图片 11MB > 10MB）预览：提示「文件较大，请下载后查看」，不发起下载");
            pvClose(fp);

            // ---- long text: keep first 256KB, cancel host stream, show "已显示前 256 KB"
            req = pvClickPreview(fp, out, "big.log");
            int bigId = req == null ? -1 : req.get("id").getAsInt();
            if (req != null) {
                JsonObject b = new JsonObject();
                b.addProperty("t", "fs_dl_begin"); b.addProperty("id", bigId); b.addProperty("name", "big.log"); b.addProperty("size", 3000000);
                pfc.onText(b);
                byte[] a = new byte[16384];
                Arrays.fill(a, (byte) 'A');
                for (int i = 0; i < 16; i++) pfc.onBinary(FileShareCodec.frame(FileShareCodec.TAG_DL, bigId, a, 0, a.length));
            }
            check(waitFor(() -> fp.previewOpenForTest() && fp.previewTextForTest().length() == 262144, 4000),
                "超长文本预览：只保留前 256KB（262144 字符）");
            check(fp.previewInfoForTest().contains("已显示前 256 KB"), "超长文本信息行显示「已显示前 256 KB」：" + fp.previewInfoForTest());
            shot(fp, "14c_files_preview_text.png");
            check(out.last("fs_dl_cancel") != null && out.last("fs_dl_cancel").get("id").getAsInt() == bigId,
                "收到 256KB 后向主机发送 fs_dl_cancel（3MB 日志不再继续传）");
            pvClose(fp);

            // ---- media (mp4): TRUE streaming playback: loopback HTTP (Range) + fs_dl(offset), nothing cached on disk
            final String[] opened = new String[1];
            FileSharePanel.setMediaOpenerForTest(i -> opened[0] = i);
            pvClickPreview(fp, out, "clip.mp4");
            check(waitFor(() -> opened[0] != null && fp.previewMessageForTest().contains("本地流式"), 4000),
                "音视频预览：打开本地回环流（mock 播放器收到 URL），提示「本地流式」（不再先缓存整文件）");
            String streamUrl = opened[0];
            check(streamUrl != null && streamUrl.startsWith("http://127.0.0.1:") && streamUrl.contains("/v/") && streamUrl.endsWith("clip.mp4"),
                "流式地址：http://127.0.0.1:<随机端口>/v/<token>/clip.mp4（" + streamUrl + "）");
            check(streamUrl != null && streamUrl.equals(fp.previewMediaUrlForTest()) && fp.previewInfoForTest().contains("本地流式"),
                "媒体预览卡显示本地流式播放提示（不把 localhost URL/HTTP 细节展示给用户）");

            // Range bytes=100-199 → fs_dl offset=100; host sends from offset; HTTP 206 + exact 100 bytes; cancel after range
            HttpResilt hr = new HttpResilt();
            int stBefore = out.countType("fs_dl");
            Thread ht = httpGet(streamUrl, "bytes=100-199", hr);
            JsonObject sreq = waitForFsDl(out, 4000, stBefore);
            check(sreq != null && "C:/pv/clip.mp4".equals(sreq.get("path").getAsString())
                && sreq.has("offset") && sreq.get("offset").getAsLong() == 100,
                "Range bytes=100-199 → 控制器发 fs_dl {path:\"C:/pv/clip.mp4\", offset:100}");
            int sid = sreq == null ? -1 : sreq.get("id").getAsInt();
            if (sreq != null) {
                JsonObject b = new JsonObject();
                b.addProperty("t", "fs_dl_begin"); b.addProperty("id", sid); b.addProperty("name", "clip.mp4");
                b.addProperty("size", mp4Bytes.length); b.addProperty("offset", 100);
                pfc.onText(b);
                for (int off = 0; off < 400; off += 100) {
                    int src = 100 + off;
                    pfc.onBinary(FileShareCodec.frame(FileShareCodec.TAG_DL, sid, mp4Bytes, src, 100));
                }
            }
            ht.join(6000);
            check(hr.status == 206 && "bytes 100-199/5000".equals(hr.contentRange) && "bytes".equals(hr.acceptRanges)
                && hr.body.length == 100 && Arrays.equals(hr.body, Arrays.copyOfRange(mp4Bytes, 100, 200)),
                "本地 HTTP：Range 请求返回 206 + Content-Range bytes 100-199/5000 + Accept-Ranges + 精确 100 字节（" + hr.status + " " + hr.contentRange + " len=" + hr.body.length + "）");
            check(out.last("fs_dl_cancel") != null && out.last("fs_dl_cancel").get("id").getAsInt() == sid,
                "Range 满足后控制器发 fs_dl_cancel 停止主机继续发送");

            // old host fallback: fs_dl_begin without offset + data from byte 0 → controller skips 200 bytes locally
            dlBefore = out.countType("fs_dl");
            HttpResilt hr2 = new HttpResilt();
            Thread ht2 = httpGet(streamUrl, "bytes=200-299", hr2);
            JsonObject sreq2 = waitForFsDl(out, 4000, dlBefore);
            check(sreq2 != null && sreq2.has("offset") && sreq2.get("offset").getAsLong() == 200,
                "旧主机回退：控制器仍请求 offset=200");
            if (sreq2 != null) {
                int sid2 = sreq2.get("id").getAsInt();
                JsonObject b = new JsonObject();
                b.addProperty("t", "fs_dl_begin"); b.addProperty("id", sid2); b.addProperty("name", "clip.mp4"); b.addProperty("size", mp4Bytes.length);
                pfc.onText(b); // no "offset" field (old host) → starts at 0
                for (int off = 0; off < mp4Bytes.length; off += 500) {
                    int n = Math.min(500, mp4Bytes.length - off);
                    pfc.onBinary(FileShareCodec.frame(FileShareCodec.TAG_DL, sid2, mp4Bytes, off, n));
                }
            }
            ht2.join(6000);
            check(hr2.status == 206 && "bytes 200-299/5000".equals(hr2.contentRange)
                && Arrays.equals(hr2.body, Arrays.copyOfRange(mp4Bytes, 200, 300)),
                "旧主机（不回 offset）回退：本地丢弃前 200 字节，仍返回 206 与正确 100 字节（每次 seek 从 0 重取）");

            // full GET (no Range) → 200 + Content-Length + Content-Type, host streams to fs_dl_end
            dlBefore = out.countType("fs_dl");
            HttpResilt hr3 = new HttpResilt();
            Thread ht3 = httpGet(streamUrl, null, hr3);
            JsonObject sreq3 = waitForFsDl(out, 4000, dlBefore);
            check(sreq3 != null && "C:/pv/clip.mp4".equals(sreq3.get("path").getAsString()) && sreq3.get("offset").getAsLong() == 0,
                "无 Range 的 GET → 控制器发 fs_dl {path:\"C:/pv/clip.mp4\", offset:0}");
            if (sreq3 != null) pvFeed(pfc, sreq3.get("id").getAsInt(), "clip.mp4", mp4Bytes, 1000);
            ht3.join(6000);
            check(hr3.status == 200 && "video/mp4".equals(hr3.contentType) && "bytes".equals(hr3.acceptRanges)
                && hr3.body.length == mp4Bytes.length && Arrays.equals(hr3.body, mp4Bytes),
                "本地 HTTP：完整 GET 返回 200 + Content-Type video/mp4 + Accept-Ranges + 5000 字节一致（" + hr3.status + " " + hr3.contentType + " len=" + hr3.body.length + "）");

            // Range beyond EOF → 416 + Content-Range bytes */total, no fs_dl
            dlBefore = out.countType("fs_dl");
            HttpResilt hr4 = new HttpResilt();
            Thread ht4 = httpGet(streamUrl, "bytes=9999-10000", hr4);
            ht4.join(4000);
            check(hr4.status == 416 && "bytes */5000".equals(hr4.contentRange) && out.countType("fs_dl") == dlBefore,
                "Range 越界（9999 > 5000）→ HTTP 416 + Content-Range bytes */5000，不发起 fs_dl（" + hr4.status + " " + hr4.contentRange + "）");

            // Range parsing init checks
            long[] r1 = FileShareController.parseRange("bytes=0-99", 1000);
            long[] r2 = FileShareController.parseRange("bytes=100-", 1000);
            long[] r3 = FileShareController.parseRange("bytes=-50", 1000);
            long[] r4 = FileShareController.parseRange("bytes=2000-", 1000);
            long[] r5 = FileShareController.parseRange("bytes=0-1,5-6", 1000);
            check(r1 != null && r1[0] == 0 && r1[1] == 99 && r2 != null && r2[0] == 100 && r2[1] == 999
                && r3 != null && r3[0] == 950 && r3[1] == 999 && r4 != null && r4[0] == -1 && r4[1] == -1
                && r5 != null && r5[0] == 0 && r5[1] == 1
                && FileShareController.parseRange("bytes=abc", 1000) == null
                && FileShareController.parseRange("items=0-1", 1000) == null
                && FileShareController.parseRange(null, 1000) == null,
                "Range 解析：bytes=0-99 / bytes=100- / bytes=-50（后缀）/ bytes=2000-（越界→416）/ 多段取首段 / 非法→忽略");

            // close preview while a stream is pending → host cancel + local HTTP server stopped + pending request ends
            dlBefore = out.countType("fs_dl");
            HttpResilt hr5 = new HttpResilt();
            Thread ht5 = httpGet(streamUrl, null, hr5);
            JsonObject sreq5 = waitForFsDl(out, 4000, dlBefore);
            int sid5 = sreq5 == null ? -1 : sreq5.get("id").getAsInt();
            if (sreq5 != null) {
                JsonObject b = new JsonObject();
                b.addProperty("t", "fs_dl_begin"); b.addProperty("id", sid5); b.addProperty("name", "clip.mp4");
                b.addProperty("size", mp4Bytes.length); b.addProperty("offset", 0);
                pfc.onText(b);
                pfc.onBinary(FileShareCodec.frame(FileShareCodec.TAG_DL, sid5, mp4Bytes, 0, 1000)); // only a prefix: HTTP waits for more
            }
            Thread.sleep(200);
            int streamPort = -1;
            try { streamPort = java.net.URI.create(streamUrl).getPort(); } catch (Exception ignore) { }
            SwingUtilities.invokeAndWait(() -> fp.previewCloseButtonForTest().doClick());
            Thread.sleep(400);
            check(!fp.previewOpenForTest() && out.last("fs_dl_cancel") != null && out.last("fs_dl_cancel").get("id").getAsInt() == sid5,
                "播放中关闭预览：发送 fs_dl_cancel 停止主机流、回到文件列表");
            boolean portClosed = false;
            if (streamPort > 0) {
                try (java.net.Socket sk = new java.net.Socket()) {
                    sk.connect(new java.net.InetSocketAddress("127.0.0.1", streamPort), 500);
                } catch (Exception ex) { portClosed = true; }
            }
            check(portClosed, "关闭预览后本地回环 HTTP 服务已关闭（端口 " + streamPort + " 连接被拒绝）");
            ht5.join(5000);
            check(!ht5.isAlive(), "挂起的 HTTP 流请求随预览关闭而结束（不残留线程）");
            File[] dlLeft = dlDir.listFiles();
            File[] cacheLeft = cacheDir.listFiles();
            check((dlLeft == null || dlLeft.length == 0) && (cacheLeft == null || cacheLeft.length == 0),
                "流式播放不写 Downloads 目录、不写 preview 临时缓存（无整文件副本）");
            check(pfc.activeStreamsForTest() == 0 && pfc.activeTransfersForTest() == 0, "关闭预览后无活动流/传输残留");

            // close panel on EDT and verify the listener is detached
            SwingUtilities.invokeAndWait(() -> fp.closePanel());
            Thread.sleep(150);
            check(!fp.isDisplayable(), "预览测试面板已关闭并释放");
            panel = null;
        } finally {
            FileSharePanel.setMediaOpenerForTest(null);
            try { if (panel != null) { final FileSharePanel p = panel; SwingUtilities.invokeAndWait(p::closePanel); } } catch (Exception ignore) { }
            try { if (pfc != null) pfc.shutdown(); } catch (Exception ignore) { }
            if (oldDl == null) System.clearProperty("xk.fileshare.downloads"); else System.setProperty("xk.fileshare.downloads", oldDl);
            if (oldPv == null) System.clearProperty("xk.fileshare.previewdir"); else System.setProperty("xk.fileshare.previewdir", oldPv);
            try { deleteTree(dlDir); } catch (Exception ignore) { }
            try { deleteTree(cacheDir); } catch (Exception ignore) { }
        }
    }

    /** Fake DataChannel outbound used by both host and controller init tests (records everything sent). */
    static final class FakeFsOut implements FileShareHost.Outbound, FileShareController.Outbound {
        final List<String> texts = Collections.synchronizedList(new ArrayList<>());
        final List<byte[]> frames = Collections.synchronizedList(new ArrayList<>());
        volatile long buffered = 0;

        @Override public void sendText(String t) { texts.add(t); }
        @Override public void sendBinary(byte[] f) { frames.add(f); }
        @Override public long bufferedAmount() { return buffered; }

        void clear() {
            synchronized (texts) { texts.clear(); }
            synchronized (frames) { frames.clear(); }
        }

        JsonObject last(String type) {
            List<String> copy;
            synchronized (texts) { copy = new ArrayList<>(texts); }
            for (int i = copy.size() - 1; i >= 0; i--) {
                try {
                    JsonObject o = JsonParser.parseString(copy.get(i)).getAsJsonObject();
                    if (o.has("t") && type.equals(o.get("t").getAsString())) return o;
                } catch (Exception ignore) { }
            }
            return null;
        }

        /** Raw JSON text of the newest message of the given type (for printing real protocol samples in tests). */
        String lastRaw(String type) {
            List<String> copy;
            synchronized (texts) { copy = new ArrayList<>(texts); }
            for (int i = copy.size() - 1; i >= 0; i--) {
                try {
                    JsonObject o = JsonParser.parseString(copy.get(i)).getAsJsonObject();
                    if (o.has("t") && type.equals(o.get("t").getAsString())) return copy.get(i);
                } catch (Exception ignore) { }
            }
            return null;
        }

        int countType(String type) {
            int n = 0;
            synchronized (texts) {
                for (String s : texts) {
                    try {
                        JsonObject o = JsonParser.parseString(s).getAsJsonObject();
                        if (o.has("t") && type.equals(o.get("t").getAsString())) n++;
                    } catch (Exception ignore) { }
                }
            }
            return n;
        }

        private List<byte[]> framesOf(int tag, int id) {
            List<byte[]> out = new ArrayList<>();
            synchronized (frames) {
                for (byte[] f : frames) {
                    if (FileShareCodec.tagOf(f) == tag && FileShareCodec.idOf(f) == id) out.add(f);
                }
            }
            return out;
        }

        byte[] bytes(int tag, int id) {
            List<byte[]> fs = framesOf(tag, id);
            int total = 0;
            for (byte[] f : fs) total += FileShareCodec.payloadLength(f);
            byte[] out = new byte[total];
            int off = 0;
            for (byte[] f : fs) {
                int n = FileShareCodec.payloadLength(f);
                System.arraycopy(f, FileShareCodec.HEADER_SIZE, out, off, n);
                off += n;
            }
            return out;
        }

        int count(int tag, int id) { return framesOf(tag, id).size(); }

        int maxPayload(int tag, int id) {
            int max = 0;
            for (byte[] f : framesOf(tag, id)) max = Math.max(max, FileShareCodec.payloadLength(f));
            return max;
        }
    }

    /** Recorder for FileShareController.Listener callbacks. */
    static final class FsRec implements FileShareController.Listener {
        volatile int infoCount = 0;
        volatile String infoRoot, infoErr;
        volatile boolean infoEnabled;
        volatile int listId = -1;
        volatile String listPath, listParent = "?";
        volatile List<FileShareController.Entry> listEntries;
        volatile int lastProgressId = -1;
        volatile long lastDone = -1, lastTotal = -1;
        volatile boolean lastUpload;
        volatile int doneId = -1;
        volatile File doneFile;
        volatile String doneName;
        volatile long doneBytes = -1;
        volatile int upDoneId = -1;
        volatile String upDoneName;
        volatile long upDoneBytes = -1;
        volatile int cancelledId = -1;
        volatile int failId = -1;
        volatile String failMsg;

        void resetDownload() {
            doneId = -1; doneFile = null; doneName = null; doneBytes = -1;
            lastDone = -1; lastTotal = -1; lastProgressId = -1;
        }

        @Override public void onInfo(String root, boolean enabled, String error) {
            infoCount++; infoRoot = root; infoEnabled = enabled; infoErr = error;
        }
        @Override public void onList(int id, String path, String parent, List<FileShareController.Entry> entries) {
            listId = id; listPath = path; listParent = parent; listEntries = entries;
        }
        @Override public void onProgress(int id, boolean upload, String name, long done, long total) {
            lastProgressId = id; lastUpload = upload; lastDone = done; lastTotal = total;
        }
        @Override public void onDownloadDone(int id, String name, long bytes, File savedTo) {
            doneId = id; doneName = name; doneBytes = bytes; doneFile = savedTo;
        }
        @Override public void onUploadDone(int id, String name, long bytes) {
            upDoneId = id; upDoneName = name; upDoneBytes = bytes;
        }
        @Override public void onCancelled(int id, String name) { cancelledId = id; }
        @Override public void onFailed(int id, String msg) { failId = id; failMsg = msg; }
    }

    // ------------------------------------------------------------------ helpers

    private static void print(String s) { System.out.println("[ui-smoke] " + s); }

    /** True when the component's rectangle lies horizontally inside the viewport of its enclosing JScrollPane. */
    private static boolean horizontallyInViewport(Component c, java.awt.Window frame) {
        java.awt.Container cur = (c instanceof java.awt.Container) ? (java.awt.Container) c : c.getParent();
        while (cur != null) {
            if (cur.getParent() instanceof javax.swing.JViewport) {
                java.awt.Point pt = SwingUtilities.convertPoint(c, 0, 0, cur.getParent());
                return pt.x >= 0 && pt.x + c.getWidth() <= cur.getParent().getWidth() + 1;
            }
            cur = cur.getParent();
        }
        return true;
    }

    private static String plainText(String s) {
        return s == null ? "" : s.replaceAll("<[^>]+>", "").replace("&nbsp;", " ").trim();
    }

    private static void check(boolean ok, String name) {
        if (ok) passed++; else failed++;
        print((ok ? "PASS " : "FAIL ") + name);
    }

    private static void edt(Runnable r) throws Exception { SwingUtilities.invokeAndWait(r); }

    private static boolean waitFor(BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) return true;
            Thread.sleep(120);
        }
        return cond.getAsBoolean();
    }

    private static Component find(Component root, String name) {
        if (root == null) return null;
        if (name.equals(root.getName())) return root;
        if (root instanceof Container) {
            for (Component c : ((Container) root).getComponents()) {
                Component r = find(c, name);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static List<String> texts(Component root) {
        List<String> out = new ArrayList<>();
        collectTexts(root, out);
        return out;
    }

    private static void collectTexts(Component c, List<String> out) {
        if (c instanceof JLabel && ((JLabel) c).getText() != null) out.add(((JLabel) c).getText());
        if (c instanceof AbstractButton && ((AbstractButton) c).getText() != null) out.add(((AbstractButton) c).getText());
        if (c instanceof Container) for (Component k : ((Container) c).getComponents()) collectTexts(k, out);
    }

    private static void checkTextsDoNotContain(Component root, String needle, String name) {
        boolean bad = false;
        for (String t : texts(root)) {
            if (t.contains(needle)) { bad = true; print("  found forbidden text: " + t); break; }
        }
        check(!bad, name);
    }

    private static int countTextFields(Component c) {
        int n = 0;
        if (c instanceof JTextField) n++;
        if (c instanceof Container) for (Component k : ((Container) c).getComponents()) n += countTextFields(k);
        return n;
    }

    private static void shot(Window w, String name) throws Exception {
        screenshot(w, name);
    }

    private static void screenshot(Window w, String name) throws Exception {
        final Rectangle[] bounds = new Rectangle[1];
        SwingUtilities.invokeAndWait(() -> {
            w.toFront();
            w.repaint();
            bounds[0] = new Rectangle(w.getLocationOnScreen(), w.getSize());
        });
        Thread.sleep(350);
        BufferedImage img = null;
        // Robot screen capture is unreliable in non-interactive/virtual desktops (black or stale frames),
        // so the deterministic Swing window render is the default; opt in with -Dxk.smoke.robot=true.
        if (robot != null && robotUsable && Boolean.getBoolean("xk.smoke.robot")) {
            try { img = robot.createScreenCapture(bounds[0]); } catch (Throwable t) { print("Robot capture failed: " + t.getMessage()); }
        }
        boolean robotUsed = img != null && sampleColors(img) > 8;
        if (!robotUsed) {
            // This session's virtual desktop returns a black Robot capture; render the live window
            // hierarchy instead (same pixels Swing paints, including all custom-painted widgets).
            robotUsable = false;
            final BufferedImage[] cap = new BufferedImage[1];
            SwingUtilities.invokeAndWait(() -> {
                BufferedImage b = new BufferedImage(w.getWidth(), w.getHeight(), BufferedImage.TYPE_INT_RGB);
                Graphics2D g = b.createGraphics();
                w.paint(g);
                g.dispose();
                cap[0] = b;
            });
            img = cap[0];
        }
        File f = new File(outDir, name);
        try { ImageIO.write(img, "png", f); } catch (IOException e) { print("write failed: " + e.getMessage()); }
        auditLayout(w, name);
        auditButtonContrast(w, name);
        int colors = sampleColors(img);
        final int expW = w.getWidth(), expH = w.getHeight();
        check(img.getWidth() == expW && img.getHeight() == expH, name + " 尺寸 " + expW + "x" + expH + " (" + (robotUsed ? "Robot 截屏" : "Swing 窗口渲染") + ")");
        check(colors > 40, name + " 画面包含 " + colors + " 种取样颜色");
        print("shot " + f.getAbsolutePath() + " (" + f.length() + " bytes)");
    }

    private static void auditLayout(Component root, String page) {
        List<String> issues = new ArrayList<>();
        collectClipped(root, issues);
        if (!issues.isEmpty()) {
            print("layout warnings on " + page + " (" + issues.size() + "):");
            for (int i = 0; i < issues.size() && i < 12; i++) print("  " + issues.get(i));
        } else {
            print("layout ok on " + page);
        }
    }

    private static void auditButtonContrast(Component root, String page) {
        List<String> issues = new ArrayList<>();
        collectContrastIssues(root, issues);
        if (issues.isEmpty()) {
            print("button contrast ok on " + page + " (>= 3.0:1)");
        } else {
            print("button contrast warnings on " + page + " (" + issues.size() + "):");
            for (int i = 0; i < issues.size() && i < 12; i++) print("  " + issues.get(i));
        }
        check(issues.isEmpty(), page + " 按钮文字/背景对比度 ≥ 3.0:1");
    }

    private static void collectContrastIssues(Component c, List<String> out) {
        if (c == null || !c.isShowing()) return;
        if (c instanceof Ui.FlatButton) {
            Ui.FlatButton b = (Ui.FlatButton) c;
            if (b.isEnabled() && b.getText() != null && !b.getText().trim().isEmpty()) {
                double r = b.contrastRatioForTest();
                if (r < 3.0) {
                    out.add("FlatButton '" + b.getText() + "' (" + b.getName() + ") contrast=" + String.format(java.util.Locale.ROOT, "%.2f", r)
                        + " fg=#" + Integer.toHexString(b.getForeground().getRGB() & 0xFFFFFF));
                }
            }
        }
        if (c instanceof Container) {
            for (Component k : ((Container) c).getComponents()) collectContrastIssues(k, out);
        }
    }

    private static void collectClipped(Component c, List<String> out) {
        if (c == null || !c.isShowing()) return;
        String t = null;
        if (c instanceof JLabel) t = ((JLabel) c).getText();
        else if (c instanceof AbstractButton) t = ((AbstractButton) c).getText();
        if (t != null && !t.isEmpty() && !t.startsWith("<html")) {
            java.awt.Dimension pref = c.getPreferredSize();
            if (pref.width > c.getWidth() + 2 || pref.height > c.getHeight() + 2) {
                out.add(c.getClass().getSimpleName() + " '" + t + "' pref=" + pref.width + "x" + pref.height
                    + " actual=" + c.getWidth() + "x" + c.getHeight());
            }
        }
        if (c instanceof Container) {
            for (Component k : ((Container) c).getComponents()) collectClipped(k, out);
        }
    }

    private static int sampleColors(BufferedImage img) {
        Set<Integer> colors = new HashSet<>();
        int stepX = Math.max(1, img.getWidth() / 120), stepY = Math.max(1, img.getHeight() / 90);
        for (int y = 0; y < img.getHeight(); y += stepY) for (int x = 0; x < img.getWidth(); x += stepX) colors.add(img.getRGB(x, y));
        return colors.size();
    }

    private static void pixelCheck(Component c, String name, java.util.function.Predicate<Color> pred) throws Exception {
        // Always sample the component's own painted pixels: deterministic regardless of screen-capture availability.
        final Color[] sample = new Color[1];
        SwingUtilities.invokeAndWait(() -> {
            BufferedImage b = new BufferedImage(Math.max(1, c.getWidth()), Math.max(1, c.getHeight()), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = b.createGraphics();
            c.paint(g);
            g.dispose();
            sample[0] = new Color(b.getRGB(Math.max(0, c.getWidth() / 4 - 1), Math.max(0, c.getHeight() / 2 - 1)));
        });
        Color col = sample[0];
        check(pred.test(col), name + " pixel=" + String.format("#%02X%02X%02X", col.getRed(), col.getGreen(), col.getBlue()));
    }

    private static Window waitForOwnedDialog(Window owner, String title, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            for (Window w : owner.getOwnedWindows()) {
                if (w.isVisible() && w instanceof java.awt.Dialog && title.equals(((java.awt.Dialog) w).getTitle())) return w;
            }
            Thread.sleep(30);
        }
        return null;
    }

    private static String readLog() {
        try {
            return new String(java.nio.file.Files.readAllBytes(new File(Config.dir(), "app.log").toPath()), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) { return ""; }
    }

    private static String pillText(Component root, String name) {
        Component c = find(root, name);
        return c instanceof Ui.Pill ? ((Ui.Pill) c).text() : null;
    }

    private static String plainMappingsMsg() {
        Component c = find(app.frame(), "mappingsMsg");
        if (c instanceof JLabel) {
            String t = ((JLabel) c).getText();
            return t == null ? "" : t.replaceAll("<[^>]+>", "");
        }
        return "";
    }

    private static String plainConnectMsg() {
        Component c = find(app.frame(), "connectMsg");
        if (c instanceof JLabel) {
            String t = ((JLabel) c).getText();
            return t == null ? "" : t.replaceAll("<[^>]+>", "");
        }
        return "";
    }

    /**
     * Tiny localhost HTTP/1.1 mock of /api/v1/mappings + /api/v1/account/tunnel for the smoke test.
     * Uses only java.net.ServerSocket so it also runs inside the trimmed jpackage runtime (no jdk.httpserver).
     */
    static final class MockApiServer {
        private final ServerSocket ss;
        private final Thread thread;
        private volatile boolean running = true;
        private final List<com.google.gson.JsonObject> mappings = new ArrayList<>();
        private final List<String> requests = new ArrayList<>();
        private int nextPort = 20001, nextId = 2;
        volatile String lastMethod = "", lastPath = "", lastBody = "";
        /** When set, /account/tunnel also returns this device id with rdpPort 15000 (for TunnelManager dry-run mock). */
        volatile String extraDeviceId = "";
        volatile boolean mandatoryUpdate = false;

        synchronized String requestLog() { return String.join("\n", requests); }

        MockApiServer() throws IOException {
            ss = new ServerSocket(0, 20, InetAddress.getLoopbackAddress());
            com.google.gson.JsonObject m1 = new com.google.gson.JsonObject();
            m1.addProperty("id", "m1"); m1.addProperty("alias", "web"); m1.addProperty("targetHost", "127.0.0.1");
            m1.addProperty("targetPort", 8080); m1.addProperty("protocol", "http"); m1.addProperty("note", "测试映射");
            m1.addProperty("enabled", true); m1.addProperty("tunnelPort", 20000);
            mappings.add(m1);
            thread = new Thread(this::loop, "smoke-mock-api");
            thread.setDaemon(true);
            thread.start();
        }

        int port() { return ss.getLocalPort(); }

        void close() {
            running = false;
            try { ss.close(); } catch (Exception ignore) { }
        }

        synchronized int count() { return mappings.size(); }

        synchronized boolean isEnabled(String id) {
            com.google.gson.JsonObject m = find(id);
            return m != null && m.has("enabled") && m.get("enabled").getAsBoolean();
        }

        private com.google.gson.JsonObject find(String id) {
            for (com.google.gson.JsonObject m : mappings) {
                if (m.has("id") && id.equals(m.get("id").getAsString())) return m;
            }
            return null;
        }

        private void loop() {
            while (running) {
                try (Socket s = ss.accept()) {
                    synchronized (this) {
                        handle(s);
                    }
                } catch (IOException e) {
                    if (!running) break;
                } catch (Throwable t) {
                    if (!running) break;
                }
            }
        }

        private void handle(Socket sock) throws IOException {
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();
            String req = readLine(in);
            if (req == null) return;
            String[] parts = req.split(" ");
            if (parts.length < 2) return;
            int contentLength = 0;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("Content-Length")) {
                    try { contentLength = Integer.parseInt(line.substring(c + 1).trim()); } catch (Exception ignore) { }
                }
            }
            byte[] body = new byte[Math.max(0, contentLength)];
            int off = 0;
            while (off < body.length) {
                int r = in.read(body, off, body.length - off);
                if (r < 0) break;
                off += r;
            }
            lastMethod = parts[0];
            lastPath = parts[1];
            lastBody = new String(body, 0, off, StandardCharsets.UTF_8);
            requests.add(lastMethod + " " + lastPath + " " + lastBody);

            int code = 200;
            com.google.gson.JsonObject resp = new com.google.gson.JsonObject();
            try {
                if ("GET".equals(lastMethod) && "/api/v1/mappings".equals(lastPath)) {
                    com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
                    for (com.google.gson.JsonObject m : mappings) arr.add(m.deepCopy());
                    resp.add("items", arr);
                } else if ("POST".equals(lastMethod) && "/api/v1/mappings".equals(lastPath)) {
                    com.google.gson.JsonObject b = com.google.gson.JsonParser.parseString(lastBody).getAsJsonObject();
                    String alias = b.has("alias") ? b.get("alias").getAsString() : "";
                    if ("taken".equals(alias)) {
                        code = 409;
                        resp.addProperty("error", "alias_taken");
                        resp.addProperty("message", "该别名已被占用");
                    } else {
                        com.google.gson.JsonObject m = new com.google.gson.JsonObject();
                        m.addProperty("id", "m" + (nextId++));
                        m.addProperty("alias", alias);
                        m.addProperty("targetHost", b.has("targetHost") ? b.get("targetHost").getAsString() : "127.0.0.1");
                        m.addProperty("targetPort", b.has("targetPort") ? b.get("targetPort").getAsInt() : 0);
                        m.addProperty("protocol", b.has("protocol") ? b.get("protocol").getAsString() : "http");
                        m.addProperty("note", b.has("note") ? b.get("note").getAsString() : "");
                        m.addProperty("enabled", true);
                        m.addProperty("tunnelPort", nextPort++);
                        mappings.add(m);
                        resp.add("item", m.deepCopy());
                        code = 201;
                    }
                } else if (lastPath.startsWith("/api/v1/mappings/") && ("PATCH".equals(lastMethod) || "DELETE".equals(lastMethod))) {
                    String id = lastPath.substring("/api/v1/mappings/".length());
                    com.google.gson.JsonObject m = find(id);
                    if (m == null) {
                        code = 404;
                        resp.addProperty("error", "not_found");
                        resp.addProperty("message", "映射不存在");
                    } else if ("PATCH".equals(lastMethod)) {
                        com.google.gson.JsonObject b = com.google.gson.JsonParser.parseString(lastBody).getAsJsonObject();
                        if (b.has("enabled")) m.addProperty("enabled", b.get("enabled").getAsBoolean());
                        if (b.has("note")) m.addProperty("note", b.get("note").getAsString());
                        resp.add("item", m.deepCopy());
                    } else {
                        mappings.remove(m);
                        resp.addProperty("ok", true);
                    }
                } else if ("GET".equals(lastMethod) && "/api/v1/account/tunnel".equals(lastPath)) {
                    com.google.gson.JsonObject ranges = new com.google.gson.JsonObject();
                    com.google.gson.JsonObject rd = new com.google.gson.JsonObject(); rd.addProperty("min", 15000); rd.addProperty("max", 15999);
                    com.google.gson.JsonObject rm = new com.google.gson.JsonObject(); rm.addProperty("min", 20000); rm.addProperty("max", 29999);
                    ranges.add("deviceRdpPort", rd); ranges.add("mappingTunnelPort", rm);
                    resp.add("ranges", ranges);
                    com.google.gson.JsonArray devices = new com.google.gson.JsonArray();
                    com.google.gson.JsonObject d = new com.google.gson.JsonObject();
                    d.addProperty("id", "392817540"); d.addProperty("name", "书房电脑"); d.addProperty("rdpPort", 15000); d.addProperty("online", true);
                    devices.add(d);
                    if (extraDeviceId != null && !extraDeviceId.isEmpty()) {
                        com.google.gson.JsonObject d2 = new com.google.gson.JsonObject();
                        d2.addProperty("id", extraDeviceId); d2.addProperty("name", "本机"); d2.addProperty("rdpPort", 15000); d2.addProperty("online", true);
                        devices.add(d2);
                    }
                    resp.add("devices", devices);
                    com.google.gson.JsonArray maps = new com.google.gson.JsonArray();
                    for (com.google.gson.JsonObject m : mappings) {
                        com.google.gson.JsonObject mm = new com.google.gson.JsonObject();
                        mm.addProperty("id", m.get("id").getAsString()); mm.addProperty("alias", m.get("alias").getAsString());
                        mm.addProperty("tunnelPort", m.get("tunnelPort").getAsInt()); mm.addProperty("targetPort", m.get("targetPort").getAsInt());
                        mm.addProperty("protocol", m.get("protocol").getAsString()); mm.addProperty("enabled", m.get("enabled").getAsBoolean());
                        maps.add(mm);
                    }
                    resp.add("mappings", maps);
                    com.google.gson.JsonObject ssh = new com.google.gson.JsonObject();
                    ssh.addProperty("device", "ssh -R <rdpPort>:127.0.0.1:3389 <vps-user>@<vps-host>");
                    ssh.addProperty("mapping", "ssh -R <tunnelPort>:127.0.0.1:<targetPort> <vps-user>@<vps-host>");
                    resp.add("ssh", ssh);
                } else if ("GET".equals(lastMethod) && lastPath.startsWith("/api/v1/update/latest")) {
                    code = 200;
                    resp.addProperty("hasUpdate", true); resp.addProperty("version", "1.6.0");
                    resp.addProperty("notes", "测试更新说明：\n- 修复若干问题\n- 性能优化");
                    resp.addProperty("downloadUrl", "http://127.0.0.1:" + port() + "/update/妍宇远程-Windows-1.5.0.zip");
                    resp.addProperty("sha256", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
                    resp.addProperty("size", 123456789L); resp.addProperty("publishedAt", "2026-12-28T12:00:00Z");
                    resp.addProperty("mandatory", mandatoryUpdate);
                } else {
                    code = 404;
                    resp.addProperty("error", "not_found");
                    resp.addProperty("message", "接口不存在");
                }
            } catch (Throwable t) {
                code = 500;
                resp = new com.google.gson.JsonObject();
                resp.addProperty("error", "mock_error");
                resp.addProperty("message", "mock 处理失败：" + t.getMessage());
            }
            byte[] bytes = resp.toString().getBytes(StandardCharsets.UTF_8);
            String status = code == 201 ? "Created" : code == 409 ? "Conflict" : code == 404 ? "Not Found" : code == 500 ? "Error" : "OK";
            String head = "HTTP/1.1 " + code + " " + status + "\r\nContent-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.write(bytes);
            out.flush();
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int c;
            boolean any = false;
            while ((c = in.read()) != -1) {
                any = true;
                if (c == '\n') break;
                if (c != '\r') b.write(c);
            }
            return any ? new String(b.toByteArray(), StandardCharsets.US_ASCII) : null;
        }
    }

    /** In-memory FallbackOps double for the UI smoke test (no VPS / keepalive HTTP calls). */
    static final class FakeFallbackOps implements UiApp.FallbackOps {
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger stops = new AtomicInteger();
        final AtomicInteger statusCalls = new AtomicInteger();
        final AtomicInteger reconnects = new AtomicInteger();
        volatile String statusState = "running";
        volatile String lastOwner, lastUser, lastPass, lastStopOwner, lastPeer, lastCode;

        @Override public void start(String owner, String user, String password) {
            lastOwner = owner; lastUser = user; lastPass = password;
            starts.incrementAndGet();
        }
        @Override public KeepaliveClient.Status status(String owner) {
            statusCalls.incrementAndGet();
            KeepaliveClient.Status s = new KeepaliveClient.Status();
            s.state = statusState;
            s.width = 1920; s.height = 1080;
            return s;
        }
        @Override public void stop(String owner) {
            lastStopOwner = owner;
            stops.incrementAndGet();
        }
        @Override public void reconnect(String peer, String code) {
            lastPeer = peer; lastCode = code;
            reconnects.incrementAndGet();
        }
    }
}
