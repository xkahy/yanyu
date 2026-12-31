package com.xk.remote;

import dev.onvoid.webrtc.client.CustomAudio;
import dev.onvoid.webrtc.client.PcmFormat;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Streams Windows system audio (WASAPI loopback via the Python helper) into a WebRTC CustomAudio track.
 * The helper mutes the host output while capturing and restores the previous mute state when it exits
 * (loopback keeps receiving the mix while the endpoint is muted, verified on this machine).
 * If no audio endpoint is available yet (e.g. the RDP keep-alive has not negotiated audio redirection),
 * it retries every few seconds until one appears or the session ends.
 */
public class AudioKeeper implements AutoCloseable {
    private static final PcmFormat FMT = PcmFormat.of(48000, 2);
    private final CustomAudio out;
    private final Consumer<String> log;
    private final File script;
    private volatile Process proc;
    private volatile Thread mainThread;
    private volatile boolean running = true;
    private volatile String lastError = "";

    public AudioKeeper(CustomAudio out, Consumer<String> log) {
        this.out = out;
        this.log = log;
        this.script = findScript();
        mainThread = new Thread(this::supervise, "audio-keeper");
        mainThread.setDaemon(true);
        mainThread.start();
    }

    private void log(String s) { try { if (this.log != null) this.log.accept(s); } catch (Throwable t) { } }

    private static File findScript() {
        String p = System.getProperty("xk.audio.script");
        if (p != null) { File f = new File(p); if (f.isFile()) return f; }
        File f = new File(Config.dir(), "audio_loopback.py");
        if (f.isFile()) return f;
        f = new File("audio_loopback.py");
        if (f.isFile()) return f;
        return null;
    }

    private static String[] pythonCandidates() {
        String override = System.getProperty("xk.python");
        return override != null
            ? new String[] { override }
            : new String[] { "python", "python.exe" };
    }

    private void supervise() {
        if (script == null) { log("未找到 audio_loopback.py，音频未启用"); return; }
        int attempts = 0;
        while (running) {
            try {
                Process p = null;
                Throwable last = null;
                for (String py : pythonCandidates()) {
                    try { p = new ProcessBuilder(py, "-u", script.getAbsolutePath()).start(); break; }
                    catch (Throwable t) { last = t; }
                }
                if (p == null) {
                    log("无法启动 Python 音频助手: " + (last == null ? "?" : last.getMessage()));
                    sleep(5000);
                    continue;
                }
                proc = p;
                attempts++;
                long apid = -1; try { apid = p.pid(); } catch (Throwable ignore) { }
                log("音频回环助手已启动 PID=" + apid + " attempt=" + attempts + " script=" + script.getName());
                errReader(p);
                boolean anyData = false;
                try (DataInputStream din = new DataInputStream(new BufferedInputStream(p.getInputStream(), 1920 * 16))) {
                    byte[] chunk = new byte[1920];
                    while (running) {
                        din.readFully(chunk);
                        anyData = true;
                        out.push(chunk, FMT);
                    }
                } catch (EOFException e) {
                    // helper exited (endpoint missing, python error, ...)
                } catch (Throwable t) {
                    if (running) log("音频读取失败: " + t.getMessage());
                }
                if (proc == p) proc = null;
                try { p.waitFor(1, TimeUnit.SECONDS); } catch (Throwable t) { }
                String exit = "?"; try { exit = p.isAlive() ? "still-alive" : String.valueOf(p.exitValue()); } catch (Throwable ignore) { }
                log("音频回环助手已退出 PID=" + apid + " exit=" + exit + " anyData=" + anyData + " running=" + running);
                if (!running) break;
                if (!anyData) sleep(4000);
                else sleep(1500);
            } catch (Throwable t) {
                log("音频监督异常: " + t.getMessage());
                sleep(3000);
            }
        }
    }

    private void errReader(Process p) {
        Thread t = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.contains("UserWarning") || line.trim().startsWith("warnings.warn") || line.startsWith("python")) continue;
                    if (line.startsWith("AUDIO_ERROR") || line.startsWith("IMPORT_ERROR")) {
                        if (!line.equals(lastError)) { lastError = line; log("音频: " + line); }
                    } else if (!line.isEmpty() && !line.equals("AUDIO_EXIT")) {
                        log("音频: " + line);
                    }
                }
            } catch (Throwable x) { }
        }, "audio-loopback-err");
        t.setDaemon(true);
        t.start();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { }
    }

    @Override public void close() {
        running = false;
        Process p = proc;
        proc = null;
        if (p != null) {
            try {
                p.getOutputStream().write("quit\n".getBytes(StandardCharsets.UTF_8));
                p.getOutputStream().flush();
                p.getOutputStream().close();
            } catch (Throwable t) { }
            try { if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroy(); } catch (Throwable t) { try { p.destroy(); } catch (Throwable x) { } }
            if (p.isAlive()) { try { p.destroyForcibly(); } catch (Throwable t) { } }
        }
        try { if (mainThread != null) mainThread.join(800); } catch (InterruptedException e) { }
        try { out.clear(); } catch (Throwable t) { }
    }
}