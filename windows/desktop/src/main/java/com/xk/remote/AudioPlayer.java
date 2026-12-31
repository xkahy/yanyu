package com.xk.remote;

import dev.onvoid.webrtc.client.AudioChunk;
import dev.onvoid.webrtc.client.RemoteAudio;

import java.io.File;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Plays the remote peer's audio track locally by piping 48 kHz stereo PCM into the Python playback helper. */
public class AudioPlayer implements AutoCloseable {
    private final RemoteAudio track;
    private final Consumer<String> log;
    private final File script;
    private Process proc;
    private Thread writer, errReader;
    private volatile boolean running = true;
    private volatile boolean muted = false;
    private long chunks = 0;

    /** Drops decoded chunks while muted (the helper process stays alive so unmuting is instant). */
    public void setMuted(boolean m) { this.muted = m; }
    public boolean isMuted() { return muted; }

    public AudioPlayer(RemoteAudio track, Consumer<String> log) {
        this.track = track;
        this.log = log;
        this.script = findScript();
        try { start(); } catch (Throwable t) { log("播放器启动失败: " + t); }
    }

    private void log(String s) { try { if (this.log != null) this.log.accept(s); } catch (Throwable t) { } }

    private static File findScript() {
        String p = System.getProperty("xk.audio.play.script");
        if (p != null) { File f = new File(p); if (f.isFile()) return f; }
        File f = new File(Config.dir(), "audio_play.py");
        if (f.isFile()) return f;
        f = new File("audio_play.py");
        if (f.isFile()) return f;
        return null;
    }

    private void start() throws Exception {
        if (script == null) { log("未找到 audio_play.py，无法播放远端声音"); return; }
        String override = System.getProperty("xk.python");
        String[] candidates = override != null
            ? new String[] { override }
            : new String[] { "python", "python.exe" };
        Process p = null;
        Throwable last = null;
        for (String py : candidates) {
            try { p = new ProcessBuilder(py, "-u", script.getAbsolutePath()).start(); break; }
            catch (Throwable t) { last = t; }
        }
        if (p == null) { log("无法启动 Python 播放器: " + (last == null ? "?" : last.getMessage())); return; }
        proc = p;
        OutputStream os = p.getOutputStream();
        writer = new Thread(() -> {
            try {
                track.onAudio((AudioChunk c) -> {
                    if (!running || muted) return;
                    try {
                        byte[] s = toStereo48k(c);
                        synchronized (os) { os.write(s); os.flush(); }
                        chunks++;
                    } catch (Throwable t) { }
                });
            } catch (Throwable t) {
                if (running) log("音频播放订阅失败: " + t.getMessage());
            }
        }, "audio-play-writer");
        writer.setDaemon(true);
        errReader = new Thread(() -> {
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(proc.getErrorStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty() || line.contains("UserWarning") || line.trim().startsWith("warnings.warn")) continue;
                    log("播放: " + line);
                }
            } catch (Throwable t) { }
        }, "audio-play-err");
        errReader.setDaemon(true);
        writer.start();
        errReader.start();
        Thread stat = new Thread(() -> {
            long lastCount = 0;
            while (running) {
                try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
                if (!running) break;
                long c = chunks;
                if (c != lastCount) { log("已播放音频块累计 " + c); lastCount = c; }
            }
        }, "audio-play-stat");
        stat.setDaemon(true);
        stat.start();
    }

    /** Converts a decoded chunk to 48 kHz stereo s16le (the helper's input format). */
    private static byte[] toStereo48k(AudioChunk c) throws Exception {
        byte[] data = c.samples();
        int ch = c.channels(), rate = c.sampleRate();
        if (ch == 1) {
            int frames = data.length / 2;
            byte[] st = new byte[frames * 4];
            for (int i = 0; i < frames; i++) {
                byte b0 = data[i * 2], b1 = data[i * 2 + 1];
                st[i * 4] = b0; st[i * 4 + 1] = b1; st[i * 4 + 2] = b0; st[i * 4 + 3] = b1;
            }
            data = st; ch = 2;
        } else if (ch > 2) {
            int frames = data.length / (2 * ch);
            byte[] st = new byte[frames * 4];
            for (int i = 0; i < frames; i++) {
                int src = i * 2 * ch;
                System.arraycopy(data, src, st, i * 4, 4);
            }
            data = st; ch = 2;
        }
        if (rate != 48000) {
            int inFrames = data.length / (2 * ch);
            int outFrames = (int) ((long) inFrames * 48000 / rate);
            byte[] out = new byte[outFrames * 2 * ch];
            for (int i = 0; i < outFrames; i++) {
                double pos = (double) i * rate / 48000.0;
                int i0 = (int) pos, i1 = Math.min(inFrames - 1, i0 + 1);
                double f = pos - i0;
                for (int cc = 0; cc < ch; cc++) {
                    short s0 = (short) ((data[(i0 * ch + cc) * 2] & 0xFF) | (data[(i0 * ch + cc) * 2 + 1] << 8));
                    short s1 = (short) ((data[(i1 * ch + cc) * 2] & 0xFF) | (data[(i1 * ch + cc) * 2 + 1] << 8));
                    short v = (short) Math.round(s0 + (s1 - s0) * f);
                    out[(i * ch + cc) * 2] = (byte) (v & 0xFF);
                    out[(i * ch + cc) * 2 + 1] = (byte) ((v >> 8) & 0xFF);
                }
            }
            data = out;
        }
        return data;
    }

    @Override public void close() {
        running = false;
        Process p = proc;
        proc = null;
        if (p != null) {
            try { p.getOutputStream().close(); } catch (Throwable t) { }
            try { if (!p.waitFor(1200, TimeUnit.MILLISECONDS)) p.destroy(); } catch (Throwable t) { try { p.destroy(); } catch (Throwable x) { } }
        }
        try { if (writer != null) writer.join(400); } catch (InterruptedException e) { }
    }
}