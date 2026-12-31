package com.xk.remote;
import com.google.gson.JsonObject;
public class SecureBridgeTest {
    static volatile int auCount = 0; static volatile int keyCount = 0;
    static void put(String f, String v) throws Exception { java.nio.file.Files.write(java.nio.file.Paths.get("YOUR_DATA_DIR\\" + f), v.getBytes()); }
    static void input(SecureDesktopBridge b, double x, double y) { JsonObject o = new JsonObject(); o.addProperty("t","move"); o.addProperty("x",x); o.addProperty("y",y); b.sendInput(o); }
    public static void main(String[] args) throws Exception {
        SecureDesktopBridge b = new SecureDesktopBridge(new SecureDesktopBridge.Callbacks() {
            @Override public void onState(boolean sec, int w, int h, boolean helper) { System.out.println("TEST state secure=" + sec + " helper=" + helper + " " + w + "x" + h); }
            @Override public void onAu(byte[] au, long pts, boolean key, int w, int h) { auCount++; if (key) keyCount++; if (auCount <= 3 || auCount % 20 == 0) System.out.println("TEST AU n=" + auCount + " len=" + au.length + " key=" + key + " " + w + "x" + h); }
            @Override public void onConnection(boolean c) { System.out.println("TEST connection=" + c); }
        }, line -> System.out.println("BRIDGE " + line));
        b.start();
        long t0 = System.currentTimeMillis();
        while (!b.isConnected() && System.currentTimeMillis() - t0 < 8000) Thread.sleep(100);
        System.out.println("TEST connected=" + b.isConnected());
        Thread.sleep(1500);
        put("desk_force", "Winlogon"); System.out.println("TEST wrote desk_force=Winlogon");
        Thread.sleep(4000);
        for (int i = 0; i < 120; i++) { input(b, 0.1 + (i % 80) * 0.01, 0.2 + (i % 60) * 0.01); Thread.sleep(20); }
        System.out.println("TEST sent 120 input(move) events, AU so far=" + auCount);
        Thread.sleep(2000); int onWin = auCount;
        put("desk_force", "Default"); System.out.println("TEST wrote desk_force=Default; AU on Winlogon=" + onWin + " keys=" + keyCount);
        Thread.sleep(2500);
        System.out.println("TEST AU after Default=" + auCount);
        java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get("YOUR_DATA_DIR\\desk_force"));
        b.close(); System.out.println("TEST done totalAU=" + auCount + " keys=" + keyCount); System.exit(0);
    }
}
