package com.videoloader.app.service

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
import androidx.core.content.ContextCompat
import com.videoloader.app.MainActivity
import com.videoloader.app.R

class DownloadForegroundService : Service() {

    private var isInForeground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel(this)

        when (intent?.action) {
            ACTION_START -> {
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "Загрузка видео"
                val statusText = intent.getStringExtra(EXTRA_STATUS) ?: "Подготовка к загрузке..."
                val notification = buildNotification(this, title, -1, statusText)
                safeStartForeground(notification)

                // If stop() was already requested while startForegroundService() was queued,
                // stop cleanly now AFTER startForeground() has satisfied Android's contract.
                if (stopRequested) {
                    stopRequested = false
                    safeStopSelf()
                }
            }

            ACTION_STOP -> {
                if (!isInForeground) {
                    // Android 12+ requires startForeground() before stopping if launched via startForegroundService()
                    val notification = buildNotification(this, "VideoLoader", 100, "Завершение...")
                    safeStartForeground(notification)
                }
                safeStopSelf()
            }

            else -> {
                if (!isInForeground) {
                    val notification = buildNotification(this, "VideoLoader", -1, "Подготовка...")
                    safeStartForeground(notification)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        safeStopSelf()
    }

    override fun onDestroy() {
        isInForeground = false
        super.onDestroy()
    }

    private fun safeStartForeground(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isInForeground = true
        } catch (_: Throwable) {
            // Never crash the app if Android denies FGS start (e.g. background restrictions / quota)
            isInForeground = false
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, notification)
            }
        }
    }

    private fun safeStopSelf() {
        runCatching {
            if (isInForeground) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                isInForeground = false
            }
        }
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIFICATION_ID)
        }
        stopSelf()
    }

    companion object {
        private const val CHANNEL_ID = "video_loader_downloads"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_START = "com.videoloader.app.action.START"
        private const val ACTION_STOP = "com.videoloader.app.action.STOP"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_STATUS = "extra_status"

        @Volatile
        private var stopRequested = false

        @Volatile
        private var serviceStarted = false

        private fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    val manager = context.getSystemService(NotificationManager::class.java)
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        "Загрузка видео",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Показывает прогресс скачивания видео на телефон"
                    }
                    manager?.createNotificationChannel(channel)
                }
            }
        }

        private fun buildNotification(
            context: Context,
            title: String,
            progress: Int,
            statusText: String
        ): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(statusText)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .apply {
                    if (progress in 0..100) {
                        setProgress(100, progress, false)
                    } else {
                        setProgress(0, 0, true)
                    }
                }
                .build()
        }

        fun start(context: Context, title: String) {
            stopRequested = false
            createChannel(context)
            val intent = Intent(context, DownloadForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_STATUS, "Подготовка к загрузке...")
            }
            val started = runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.getOrDefault(false)
            serviceStarted = started

            // Always show a normal notification as well if FGS launch wasn't accepted
            if (!started) {
                runCatching {
                    val nm = context.getSystemService(NotificationManager::class.java)
                    nm?.notify(NOTIFICATION_ID, buildNotification(context, title, -1, "Подготовка к загрузке..."))
                }
            }
        }

        /**
         * Updates the notification directly via NotificationManager (safe in foreground and background,
         * never throws IllegalStateException or ForegroundServiceDidNotStartInTimeException).
         */
        fun updateProgress(context: Context, title: String, progress: Int, statusText: String) {
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                nm.notify(NOTIFICATION_ID, buildNotification(context, title, progress, statusText))
            }
        }

        fun stop(context: Context) {
            stopRequested = true
            if (serviceStarted) {
                serviceStarted = false
                val intent = Intent(context, DownloadForegroundService::class.java).apply {
                    action = ACTION_STOP
                }
                // Use startService with ACTION_STOP so onStartCommand satisfies startForeground()
                // contract cleanly if startForegroundService() hadn't executed yet.
                val sent = runCatching {
                    context.startService(intent)
                    true
                }.getOrDefault(false)
                if (!sent) {
                    runCatching { context.stopService(intent) }
                }
            }
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm?.cancel(NOTIFICATION_ID)
            }
        }
    }
}
