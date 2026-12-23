package com.metube.player.studio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.metube.player.MainActivity

/**
 * Foreground service (dataSync) keeping Studio exports > 30s alive when backgrounded,
 * with live progress and a Cancel action.
 */
class StudioExportService : Service() {

    companion object {
        private const val CHANNEL_ID = "metube_studio_export"
        private const val NOTIF_ID = 42010
        const val ACTION_START = "com.metube.player.studio.ACTION_START_EXPORT"
        const val ACTION_PROGRESS = "com.metube.player.studio.ACTION_PROGRESS_EXPORT"
        const val ACTION_STOP = "com.metube.player.studio.ACTION_STOP_EXPORT"
        const val ACTION_CANCEL = "com.metube.player.studio.ACTION_CANCEL_EXPORT"
        private const val EXTRA_LABEL = "label"
        private const val EXTRA_PCT = "pct"

        @Volatile
        var onCancelRequested: (() -> Unit)? = null

        fun start(context: Context, label: String) {
            val intent = Intent(context, StudioExportService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_LABEL, label)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun updateProgress(context: Context, label: String, pct: Int) {
            if (!StudioExportCoordinator.isRunning.value) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            ensureChannel(context, nm)
            runCatching {
                nm.notify(NOTIF_ID, buildNotification(context, label, pct.coerceIn(0, 100)))
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, StudioExportService::class.java))
            }
        }

        private fun ensureChannel(context: Context, nm: NotificationManager) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Studio Exports", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Background progress for VideoLimit Studio exports"
                    }
                )
            }
        }

        private fun buildNotification(context: Context, label: String, pct: Int): android.app.Notification {
            val tapIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val tapPi = PendingIntent.getActivity(
                context, 4201, tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelIntent = Intent(context, StudioExportService::class.java).apply {
                action = ACTION_CANCEL
            }
            val cancelPi = PendingIntent.getService(
                context, 4202, cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("VideoLimit Studio")
                .setContentText("$label ($pct%)")
                .setProgress(100, pct, pct <= 2)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setContentIntent(tapPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
                .build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                StudioExportCoordinator.cancelAll(this)
                onCancelRequested?.invoke()
                stopSelfClean()
            }
            ACTION_STOP -> stopSelfClean()
            else -> {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                ensureChannel(this, nm)
                val label = intent?.getStringExtra(EXTRA_LABEL) ?: "Exporting clip…"
                val notif = buildNotification(this, label, 0)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    } else {
                        startForeground(NOTIF_ID, notif)
                    }
                } catch (_: SecurityException) {
                    stopSelf()
                } catch (_: Exception) {
                    // Android 12+/14+ ForegroundServiceStartNotAllowedException
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun stopSelfClean() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }
}
