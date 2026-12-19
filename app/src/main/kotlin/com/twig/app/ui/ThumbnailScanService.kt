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
    private val pauseLock = java.lang.Object()
    @Volatile private var paused = false
    private var worker: Thread? = null
    @Volatile private var finishing = false
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var scanned = 0
    @Volatile private var cached = 0
    private var errors = 0
    private var skipped = 0
    private var outcome = "Terminé"
    private val manager get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    private fun wifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        val active = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return active.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            (active.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                !active.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                active.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
                cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true })
    }

    private fun notification(message: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
            else Notification.Builder(this)
        val stop = PendingIntent.getService(this, 0,
            Intent(this, ThumbnailScanService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val toggle = PendingIntent.getService(this, 1,
            Intent(this, ThumbnailScanService::class.java).setAction(if (paused) RESUME else PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return builder.setSmallIcon(R.drawable.ic_refresh)
            .setContentTitle("Twig Plus – Miniatures")
            .setContentText(message).setVisibility(Notification.VISIBILITY_SECRET)
            .setOnlyAlertOnce(true).setOngoing(true)
            .addAction(Notification.Action.Builder(null, if (paused) "Reprendre" else "Pause", toggle).build())
            .addAction(Notification.Action.Builder(null, "Arrêter", stop).build())
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> {
                synchronized(pauseLock) {
                    cancelled.set(true)
                    pauseLock.notifyAll()
                }
                return START_NOT_STICKY
            }
            PAUSE, RESUME -> {
                synchronized(pauseLock) {
                    if (worker != null && !finishing && !cancelled.get()) {
                        paused = intent.action == PAUSE
                        pauseLock.notifyAll()
                        manager.notify(ID, notification(if (paused) "Pause demandée" else progress()))
                    }
                }
                return START_NOT_STICKY
            }
        }
        if (worker != null) { pending = null; return START_NOT_STICKY }
        val root = pending
        pending = null
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Miniatures", NotificationManager.IMPORTANCE_LOW))
        startForeground(ID, notification("Préparation"))
        if (root == null || !wifi()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            report(if (root == null) "Dossier indisponible" else "Wi-Fi non détecté")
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
                // Store only keyed digests, not remote paths or connection details.
                val prefs = getSharedPreferences("twig_plus_scan_progress", MODE_PRIVATE)
                val rootKey = progressKey(root.toUri())
                val completed = prefs.getStringSet(rootKey, emptySet()).orEmpty().toMutableSet()
                var incomplete = false
                dirs.add(root)
                while (dirs.isNotEmpty() && awaitReady()) {
                    val dir = dirs.removeLast()
                    if (!visited.add(dir.path)) continue
                    val dirKey = progressKey(dir.toUri())
                    val files = try { FsRegistry.of(dir).list(dir) }
                        catch (_: Exception) { errors++; incomplete = true; continue }
                    var directoryComplete = true
                    for (file in files) {
                        if (!awaitReady()) { directoryComplete = false; break }
                        if (file.isSymbolicLink) continue
                        if (file.isDir) dirs.add(file)
                        else {
                            scanned++
                            if (!runCatching { Thumbs.canThumb(file) }.getOrDefault(false)) skipped++
                            else if (runCatching { Thumbs.prewarm(applicationContext, file) }.getOrDefault(false)) cached++
                            else errors++
                            if (scanned % 5 == 0 && !paused) manager.notify(ID, notification(progress()))
                        }
                    }
                    if (directoryComplete && !cancelled.get() && wifi()) {
                        completed.add(dirKey)
                        prefs.edit().putStringSet(rootKey, HashSet(completed)).commit()
                    }
                }
                if (!incomplete && dirs.isEmpty() && !cancelled.get() && wifi()) {
                    prefs.edit().remove(rootKey).commit()
                }
                outcome = when {
                    cancelled.get() -> "Arrêt demandé"
                    !wifi() -> "Interrompu : Wi-Fi perdu"
                    else -> "Terminé"
                }
            } catch (_: Exception) {
                outcome = "Interrompu : erreur interne"
                errors++
            } finally {
                finishing = true
                Handler(Looper.getMainLooper()).post {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    report(outcome)
                    stopSelf()
                }
            }
        }.apply { start() }
        return START_NOT_STICKY
    }

    @Synchronized
    private fun progressKey(value: String): String {
        val alias = "twig_plus_scan_progress_hmac_v1"
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = (store.getKey(alias, null) as? javax.crypto.SecretKey)
            ?: javax.crypto.KeyGenerator.getInstance("HmacSHA256", "AndroidKeyStore").apply {
                init(android.security.keystore.KeyGenParameterSpec.Builder(
                    alias, android.security.keystore.KeyProperties.PURPOSE_SIGN
                ).setDigests(android.security.keystore.KeyProperties.DIGEST_SHA256).build())
            }.generateKey()
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(key)
        return android.util.Base64.encodeToString(mac.doFinal(value.toByteArray(Charsets.UTF_8)),
            android.util.Base64.NO_WRAP)
    }

    private fun progress() = "$cached miniatures / $scanned fichiers · $errors erreurs"

    private fun report(reason: String) {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        val summary = "$cached disponibles · $errors erreurs · $skipped ignorés · $scanned examinés"
        manager.notify(ID + 10, builder.setSmallIcon(R.drawable.ic_refresh)
            .setContentTitle("Twig Plus – $reason").setContentText(summary)
            .setStyle(Notification.BigTextStyle().bigText(summary))
            .setVisibility(Notification.VISIBILITY_SECRET).setAutoCancel(true).build())
    }

    private fun awaitReady(): Boolean = synchronized(pauseLock) {
        while (paused && !cancelled.get()) {
            wakeLock?.let { if (it.isHeld) it.release() }
            manager.notify(ID, notification("En pause · ${progress()}"))
            pauseLock.wait()
        }
        if (cancelled.get() || !wifi()) return@synchronized false
        wakeLock?.let { if (!it.isHeld) it.acquire(6 * 60 * 60 * 1000L) }
        true
    }

    override fun onDestroy() {
        synchronized(pauseLock) {
            cancelled.set(true)
            pauseLock.notifyAll()
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "twig_plus_thumbnails"
        private const val ID = 4391
        private const val PAUSE = "twig.plus.PAUSE_THUMBNAILS"
        private const val RESUME = "twig.plus.RESUME_THUMBNAILS"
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
