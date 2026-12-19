package app.revanced.extension.youtube.patches.noharam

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
import app.revanced.extension.shared.settings.BaseSettings
import app.revanced.extension.shared.utils.Logger

@Suppress("DEPRECATION")
class NoHaramBackgroundService : Service() {
    companion object {
        const val CHANNEL_ID = "noharam_bg_isolation"
        const val NOTIF_ID = 49102
        const val ACTION_STOP = "app.revanced.noharam.ACTION_STOP_BG"
        @Volatile var isRunning: Boolean = false
            private set

        @JvmStatic
        fun startIfEligible(ctx: Context) {
            if (!BaseSettings.NOHARAM_ENABLED.get() || !BaseSettings.NOHARAM_BG_ENABLED.get()) return
            if (BaseSettings.NOHARAM_MODE.get() == "fast") return
            if (!NoHaramEngine.hasQueuedWork() || NoHaramEngine.isBatteryTooLow(ctx)) return
            try {
                val intent = Intent(ctx, NoHaramBackgroundService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent)
                else ctx.startService(intent)
            } catch (ex: Throwable) {
                Logger.printException({ "NoHaram FG service fallback" }, ex)
                NoHaramEngine.runBackgroundBatchDirect(ctx)
            }
        }

        @JvmStatic
        fun stopService(ctx: Context) {
            if (!isRunning) return
            try { ctx.stopService(Intent(ctx, NoHaramBackgroundService::class.java)) } catch (_: Throwable) {}
        }
    }

    @Volatile private var cancelled = false
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            cancelled = true; isRunning = false; stopForeground(true); stopSelf(); return START_NOT_STICKY
        }
        createChannel()
        val limit = BaseSettings.NOHARAM_BG_LIMIT.get().toIntOrNull()?.coerceIn(1, 30) ?: 5
        val n = buildNotification("Preparing up to $limit videos with AI...", 0, limit)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(NOTIF_ID, n)
        } catch (_: Throwable) { stopSelf(); return START_NOT_STICKY }

        if (isRunning) return START_NOT_STICKY
        isRunning = true; cancelled = false
        Thread({
            try {
                var done = 0
                while (!cancelled && done < limit) {
                    if (!BaseSettings.NOHARAM_ENABLED.get() || !BaseSettings.NOHARAM_BG_ENABLED.get()) break
                    if (NoHaramEngine.isBatteryTooLow(applicationContext)) {
                        updateNotification("Paused: Battery below 15% ($done/$limit)", done, limit); break
                    }
                    val nextId = NoHaramEngine.pollNextBackgroundVideoId() ?: break
                    updateNotification("Isolating video ${done + 1}/$limit with AI...", done, limit)
                    if (NoHaramEngine.isolateSynchronously(nextId, isBackground = true)) done++
                    updateNotification("Isolated $done/$limit videos ready", done, limit)
                }
            } finally {
                isRunning = false; try { stopForeground(true) } catch (_: Throwable) {}; stopSelf()
            }
        }, "NoHaram-BG-Worker").start()
        return START_NOT_STICKY
    }

    override fun onDestroy() { cancelled = true; isRunning = false; super.onDestroy() }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "NoHaram AI Background Isolation", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        }
    }

    private fun updateNotification(text: String, done: Int, total: Int) {
        try { (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(NOTIF_ID, buildNotification(text, done, total)) } catch (_: Throwable) {}
    }

    private fun buildNotification(text: String, done: Int, total: Int): Notification {
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
        val stopPi = PendingIntent.getService(this, 1, Intent(this, NoHaramBackgroundService::class.java).apply { action = ACTION_STOP }, piFlags)
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return b.setContentTitle("NoHaramYT AI Engine").setContentText(text).setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true).setOnlyAlertOnce(true).setProgress(total, done, done == 0)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi).build()
    }
}
