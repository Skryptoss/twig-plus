package com.twig.app.ui

import android.app.*
import android.content.*
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.*
import androidx.core.content.ContextCompat
import com.twig.app.R
import com.twig.core.FsRegistry
import com.twig.core.XFile
import java.util.concurrent.atomic.AtomicBoolean

class ThumbnailScanService : Service() {
    private val cancelled = AtomicBoolean(false)
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var scanned = 0
    private var cached = 0
    private var errors = 0
    private val manager get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    private fun wifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun notification(message: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
            else Notification.Builder(this)
        val stop = PendingIntent.getService(this, 0,
            Intent(this, ThumbnailScanService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return builder.setSmallIcon(R.drawable.ic_refresh)
            .setContentTitle("Twig Plus – Miniatures")
            .setContentText(message).setVisibility(Notification.VISIBILITY_SECRET)
            .setOnlyAlertOnce(true).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Arrêter", stop).build())
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            cancelled.set(true)
            return START_NOT_STICKY
        }
        if (worker != null) return START_NOT_STICKY
        val root = pending
        pending = null
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Miniatures", NotificationManager.IMPORTANCE_LOW))
        startForeground(ID, notification("Préparation"))
        if (root == null || !wifi()) {
            stopSelf()
            return START_NOT_STICKY
        }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TwigPlus:ThumbnailScan")
            .apply { acquire(6 * 60 * 60 * 1000L) }
        worker = Thread {
            try {
                val dirs = java.util.ArrayDeque<XFile>()
                val visited = HashSet<String>()
                dirs.add(root)
                while (dirs.isNotEmpty() && !cancelled.get() && wifi()) {
                    val dir = dirs.removeLast()
                    if (!visited.add(dir.path)) continue
                    val files = try { FsRegistry.of(dir).list(dir) }
                        catch (_: Exception) { errors++; continue }
                    for (file in files) {
                        if (cancelled.get() || !wifi()) break
                        if (file.isSymbolicLink) continue
                        if (file.isDir) dirs.add(file)
                        else {
                            scanned++
                            if (runCatching { Thumbs.prewarm(applicationContext, file) }.getOrDefault(false)) cached++
                            if (scanned % 5 == 0) manager.notify(ID,
                                notification("$cached miniatures / $scanned fichiers"))
                        }
                    }
                }
            } finally {
                Handler(Looper.getMainLooper()).post {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }.apply { start() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelled.set(true)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "twig_plus_thumbnails"
        private const val ID = 4391
        private const val STOP = "twig.plus.STOP_THUMBNAILS"
        private var pending: XFile? = null
        internal fun start(ctx: Context, root: XFile) {
            require(root.isDir)
            pending = root
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, ThumbnailScanService::class.java))
            } catch (e: Exception) {
                pending = null
                throw e
            }
        }
    }
}
