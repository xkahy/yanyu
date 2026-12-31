package com.xk.remote;

/** Static-screen grace policy shared by capture paths: normal 30fps duplicate pushes for staticGraceSeconds,
 *  then 1fps keepalive; any change resets the timer and restores the target frame rate immediately. */
final class StaticGrace {
    private StaticGrace() {}

    static boolean withinGrace(long staticNs, int graceSeconds) {
        return graceSeconds > 0 && staticNs < graceSeconds * 1_000_000_000L;
    }

    static boolean shouldPushStatic(long staticNs, long sinceLastPushNs, int graceSeconds) {
        return shouldPushStatic(staticNs, sinceLastPushNs, graceSeconds, 30);
    }

    /** Static grace pushes at the CURRENT target fps (60 => 60, 120 => 120); after grace only 1s keepalive. */
    static boolean shouldPushStatic(long staticNs, long sinceLastPushNs, int graceSeconds, int targetFps) {
        if (withinGrace(staticNs, graceSeconds)) {
            // 0 = follow the current target fps (30→30, 60→60, 120→120); >0 = cap at min(target, cap);
            // -1 (or any negative) = old stable 1fps keepalive.
            int cap = Integer.getInteger("xk.static.keep.fps", 0);
            if (cap < 0) return sinceLastPushNs >= 1_000_000_000L;
            int tf = targetFps > 0 ? targetFps : 30;
            int fps = cap == 0 ? tf : Math.max(1, Math.min(tf, cap));
            long period = 1_000_000_000L / fps;
            return sinceLastPushNs >= period;
        }
        return sinceLastPushNs >= 1_000_000_000L;
    }
}
