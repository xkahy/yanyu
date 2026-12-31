package com.xk.remote;

import dev.onvoid.webrtc.client.RemoteVideo;
import dev.onvoid.webrtc.media.video.VideoFrame;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** CLI controller for testing a running host: args = peerId pairCode [seconds] */
public class CliConnect {
    public static void main(String[] args) throws Exception {
        String peer = args[0], code = args[1];
        int secs = args.length > 2 ? Integer.parseInt(args[2]) : 10;
        Config c = Config.loadOrCreate(new java.io.File(System.getProperty("java.io.tmpdir"), "xkremote-cli-" + System.currentTimeMillis()), null);
        SignalClient sig = new SignalClient(c);
        AtomicInteger frames = new AtomicInteger();
        CountDownLatch connected = new CountDownLatch(1);
        CountDownLatch firstFrame = new CountDownLatch(1);
        ControllerEngine ctrl = new ControllerEngine(c, sig, new ControllerEngine.Listener() {
            public void onStatus(String t) { System.out.println("[status] " + t); }
            public void onConnected() { System.out.println("[connected]"); connected.countDown(); }
            public void onDisconnected(String r) { System.out.println("[disconnected] " + r); }
            public void onVideo(RemoteVideo video) {
                System.out.println("[video] track received");
                video.onFrame((VideoFrame f) -> {
                    if (frames.incrementAndGet() == 1)
                        System.out.println("[frame] " + f.buffer.getWidth() + "x" + f.buffer.getHeight());
                    firstFrame.countDown();
                });
            }
            public void onTransport(String t) { System.out.println("[transport] " + t); }
            public void onLog(String l) { System.out.println("[log] " + l); }
        });
        sig.start();
        for (int i = 0; i < 100 && !sig.isOnline(); i++) Thread.sleep(100);
        if (!sig.isOnline()) { System.out.println("signal offline"); System.exit(2); }
        Thread.sleep(500);
        ctrl.connect(peer, code);
        connected.await(15, TimeUnit.SECONDS);
        firstFrame.await(10, TimeUnit.SECONDS);
        int f0 = frames.get();
        Thread.sleep(secs * 1000L);
        int got = frames.get() - f0;
        System.out.println("frames=" + got + " in " + secs + "s connected=" + ctrl.isConnected());
        ctrl.disconnect("cli done", true);
        Thread.sleep(500);
        sig.stop();
        RtcRuntime.shutdown();
        System.exit(0);
    }
}