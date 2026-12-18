package com.octodeck.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the process alive while [DownloadEngine] has work to do.
 *
 * The transfer itself runs in the engine; this foreground service only supplies
 * process priority plus a partial wake lock and a Wi-Fi lock so Android does not
 * freeze the download when the activity goes to the background or the screen
 * turns off.
 *
 * The service is started while the app is still in the foreground (before any
 * system file picker opens), because Android 12+ rejects foreground-service
 * starts from the background. It stops itself as soon as the engine has no
 * active transfer, and a sticky restart without pending work exits immediately
 * instead of lingering with a notification and held locks.
 */
class DownloadService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        DownloadEngine.init(applicationContext)
        instance = this
        synchronized(lock) { serviceUp = true }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
            acquireWakeLock()
            acquireWifiLock()
            if (intent == null) {
                // Sticky restart after the process was killed: only resume when
                // there really is unfinished work, otherwise stop right away.
                if (DownloadEngine.hasResumable()) {
                    DownloadEngine.resumeAll(applicationContext)
                } else {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            START_STICKY
        } catch (_: Exception) {
            // If the system refuses the foreground promotion, do not leave a
            // half-started service behind. The transfer can still finish while
            // the app is in the foreground, and the next download retries.
            stopSelf()
            START_NOT_STICKY
        }
    }

    /**
     * Android 15 limits a dataSync foreground service to six hours. When the
     * budget is exhausted the transfers pause with their bytes on disk, so they
     * resume on the next launch instead of being killed mid-write.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        DownloadEngine.pauseAll()
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        releaseWifiLock()
        instance = null
        synchronized(lock) { serviceUp = false }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (!FeatureFlags.isEnabled(this, FeatureFlags.KEEPALIVE)) return
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GitHubMobile:download").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun acquireWifiLock() {
        if (!FeatureFlags.isEnabled(this, FeatureFlags.KEEPALIVE)) return
        if (wifiLock?.isHeld == true) return
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "GitHubMobile:download").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun buildNotification(text: String = "正在下载，离开应用也会继续"): Notification {
        val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(
            this,
            0,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("GitHub Mobile")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "下载", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "在后台继续下载 GitHub 文件"
                        setShowBadge(false)
                    },
                )
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "github_mobile_downloads"
        private const val NOTIFICATION_ID = 4102
        private const val ACTION_START = "com.octodeck.app.action.DOWNLOAD_START"
        private const val ACTION_STOP = "com.octodeck.app.action.DOWNLOAD_STOP"

        private val lock = Any()
        private var serviceUp = false
        @Volatile private var instance: DownloadService? = null
        @Volatile private var lastUpdate = 0L

        fun updateProgress(context: Context, received: Long, total: Long) {
            val service = instance ?: return
            val now = System.currentTimeMillis()
            if (now - lastUpdate < 500) return
            lastUpdate = now
            val text = if (total > 0) {
                val percent = (received * 100 / total).coerceIn(0, 100)
                "正在下载 $percent% · 离开应用也会继续"
            } else {
                "正在下载 ${received / 1024} KB · 离开应用也会继续"
            }
            try {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager.notify(NOTIFICATION_ID, service.buildNotification(text))
            } catch (_: Exception) {
            }
        }

        /** Starts the service while the app is in the foreground (before a picker opens). */
        fun start(context: Context) {
            val app = context.applicationContext
            val launch = synchronized(lock) {
                if (serviceUp) {
                    false
                } else {
                    serviceUp = true
                    true
                }
            }
            if (!launch) return
            try {
                ContextCompat.startForegroundService(
                    app,
                    Intent(app, DownloadService::class.java).setAction(ACTION_START),
                )
            } catch (_: Exception) {
                synchronized(lock) { serviceUp = false }
            }
        }

        /** Starts or stops the service so it matches the engine's active transfers. */
        fun sync(context: Context) {
            if (DownloadEngine.activeCount() > 0) {
                start(context)
                return
            }
            val stop = synchronized(lock) {
                if (serviceUp) {
                    serviceUp = false
                    true
                } else {
                    false
                }
            }
            if (!stop) return
            try {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, DownloadService::class.java).setAction(ACTION_STOP),
                )
            } catch (_: Exception) {
            }
        }
    }
}
