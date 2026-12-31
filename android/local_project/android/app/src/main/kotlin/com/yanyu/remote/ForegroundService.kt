package com.yanyu.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * 1.5.8：远程会话前台服务保活 —— 切到微信/桌面/其它 App 时保持进程与 WebRTC 连接，
 * 通知栏显示「依宇远程 · 正在远程控制 <设备>」，点通知回到会话（MainActivity singleTop）。
 * 会话断开/失败/退出时由 MainActivity.stopKeepAlive() → stopService/stopForeground 停掉。
 */
class ForegroundService : Service() {
    companion object {
        private const val TAG = "YanYuRemote"
        const val CHANNEL_ID = "yanyu_remote_session"
        const val CHANNEL_NAME = "远程控制会话"
        const val ACTION_START = "com.yanyu.remote.action.FG_START"
        const val ACTION_STOP = "com.yanyu.remote.action.FG_STOP"
        const val EXTRA_DEVICE = "device"
        private const val NOTIF_ID = 1001

        fun start(ctx: Context, device: String) {
            val i = Intent(ctx, ForegroundService::class.java).setAction(ACTION_START).putExtra(EXTRA_DEVICE, device)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, ForegroundService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE) else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            } catch (_: Exception) {
            }
            stopSelf()
            return START_NOT_STICKY
        }
        val device = intent?.getStringExtra(EXTRA_DEVICE)?.takeIf { it.isNotBlank() } ?: "远程设备"
        val n = buildNotification(device)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, n)
            }
            Log.d(TAG, "[keep] onStartCommand startForeground device=$device")
        } catch (e: Exception) {
            Log.w(TAG, "[keep] startForeground failed", e)
        }
        return START_STICKY
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val ch = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW)
                    ch.description = "远程控制会话进行中（保持连接，切到其它 App 不断开）"
                    ch.setShowBadge(false)
                    nm.createNotificationChannel(ch)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun buildNotification(device: String): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName) ?: Intent(this, MainActivity::class.java)
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(this, 0, open, piFlags)
        val b: Notification.Builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b.setContentTitle("依宇远程 · 正在远程控制 $device")
            .setContentText("点按返回远程控制会话")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(pi)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }
}
