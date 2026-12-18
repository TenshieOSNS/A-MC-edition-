package com.clouddesk.android.files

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
import androidx.core.app.NotificationCompat
import com.clouddesk.android.MainActivity
import com.clouddesk.android.R

/**
 * Foreground service (dataSync) that keeps large uploads/downloads alive while the
 * app is backgrounded, with a progress notification and a Cancel action.
 *
 * The transfer itself runs in the app process (ViewModel scope); this service only
 * holds foreground priority + the notification. Cancel is delivered through a
 * process-local callback registered by the ViewModel - honest limitation: if the
 * process was killed, there is no transfer left to cancel anyway.
 */
class TransferService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                onCancelRequested?.invoke()
                stopSelf()
            }
            ACTION_STOP -> stopSelf()
            else -> {
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Transferring file"
                val done = intent?.getLongExtra(EXTRA_DONE, 0L) ?: 0L
                val total = intent?.getLongExtra(EXTRA_TOTAL, 0L) ?: 0L
                val notification = buildNotification(title, done, total)
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIF_ID, notification)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(title: String, done: Long, total: Long): Notification {
        ensureChannel(this)
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = PendingIntent.getService(
            this, 1,
            Intent(this, TransferService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(if (total > 0) "$percent%  (${formatBytes(done)} of ${formatBytes(total)})" else formatBytes(done))
            .setProgress(100, percent, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Cancel", cancelIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "transfers"
        private const val CHANNEL_FILES_ID = "files_available"
        private const val NOTIF_ID = 4201
        private const val NOTIF_FILES_ID = 4202
        private const val ACTION_CANCEL = "com.clouddesk.android.TRANSFER_CANCEL"
        private const val ACTION_STOP = "com.clouddesk.android.TRANSFER_STOP"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_DONE = "done"
        private const val EXTRA_TOTAL = "total"

        /** Set by the ViewModel while transfers run; invoked from the notification Cancel action. */
        @Volatile var onCancelRequested: (() -> Unit)? = null

        fun startOrUpdate(context: Context, title: String, done: Long, total: Long) {
            val intent = Intent(context, TransferService::class.java)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_DONE, done)
                .putExtra(EXTRA_TOTAL, total)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TransferService::class.java).setAction(ACTION_STOP))
        }

        /** "Your computer sent files" notification (files_available). Tapping opens the app. */
        fun notifyFilesAvailable(context: Context, count: Int, firstName: String?) {
            ensureChannel(context)
            val openIntent = PendingIntent.getActivity(
                context, 2,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val text = when {
                count <= 1 && firstName != null -> "$firstName is ready to download in CloudDesk."
                count > 1 -> "$count files are ready to download in CloudDesk."
                else -> "Files are ready to download in CloudDesk."
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_FILES_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Files from your computer")
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openIntent)
                .build()
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIF_FILES_ID, notification)
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.transfer_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { description = context.getString(R.string.transfer_channel_desc) },
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_FILES_ID,
                    context.getString(R.string.files_available_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = context.getString(R.string.files_available_channel_desc) },
            )
        }

        fun formatBytes(bytes: Long): String = when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
            bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
            else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
        }
    }
}
