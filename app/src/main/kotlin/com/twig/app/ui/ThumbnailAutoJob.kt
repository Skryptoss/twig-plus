package com.twig.app.ui

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.twig.core.XFile
import com.twig.core.FsRegistry
import java.util.concurrent.atomic.AtomicBoolean

/** Scheduled work is deliberately bounded and never starts a foreground service from the background. */
class ThumbnailAutoJob : JobService() {
    private var cancellation: AtomicBoolean? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val roots = runCatching { readRoots(this) }.getOrNull().orEmpty()
        if (roots.isEmpty()) return false
        val stop = AtomicBoolean(false)
        cancellation = stop
        Thread {
            try {
                val deadline = android.os.SystemClock.elapsedRealtime() + 8 * 60 * 1000L
                fun ready(): Boolean {
                    val cm = getSystemService(ConnectivityManager::class.java)
                    return !stop.get() && android.os.SystemClock.elapsedRealtime() < deadline &&
                        cm.getNetworkCapabilities(cm.activeNetwork)
                            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }
                // Persist the directory frontier and the last processed child, not credentials.
                val signature = roots.sortedWith(compareBy({ it.first }, { it.second }))
                val saved = runCatching { readState(this, "thumbnail_auto_queue") }.getOrDefault(emptyList())
                val queue = java.util.ArrayDeque<Triple<String, String, String>>()
                if (saved.firstOrNull()?.first == signature.toString()) {
                    saved.drop(1).forEach { (label, value) ->
                        val parts = org.json.JSONArray(value)
                        queue.add(Triple(label, parts.getString(0), parts.getString(1)))
                    }
                }
                if (queue.isEmpty()) roots.forEach { queue.add(Triple(it.first, it.second, "")) }
                fun checkpoint() {
                    val entries = listOf(signature.toString() to "") + queue.map {
                        it.first to org.json.JSONArray().put(it.second).put(it.third).toString()
                    }
                    synchronized(Companion) {
                        if (readRoots(this) == roots) saveState(this, "thumbnail_auto_queue", entries)
                    }
                }
                var total = 0
                var available = 0
                var added = 0
                var counted = false
                val seen = HashSet<String>()
                if (ThumbnailProgress.enabled(this)) {
                    val inventory = java.util.ArrayDeque<XFile>()
                    for (root in roots) {
                        val conn = com.twig.app.Connections.find(this, root.first) ?: continue
                        val scheme = runCatching { com.twig.app.Connections.ensure(this, conn) }.getOrNull() ?: continue
                        inventory.add(XFile(scheme, root.second, true))
                    }
                    var complete = inventory.size == roots.size
                    while (inventory.isNotEmpty() && ready()) {
                        val dir = inventory.removeFirst()
                        if (!seen.add(dir.toUri())) continue
                        val files = runCatching { FsRegistry.of(dir).list(dir) }.getOrNull()
                        if (files == null) { complete = false; continue }
                        for (file in files) {
                            if (!ready()) { complete = false; break }
                            if (file.isSymbolicLink) continue
                            if (file.isDir) inventory.add(file)
                            else if (Thumbs.canThumb(file) && seen.add(file.toUri())) {
                                total++
                                if (Thumbs.hasCachedThumbnail(this, file)) available++
                                if (total % 100 == 0) ThumbnailProgress.show(this, available, total, added, "Inventaire partiel", true)
                            }
                        }
                    }
                    counted = complete && inventory.isEmpty() && ready()
                    ThumbnailProgress.show(this, available, total, added, if (counted) "Synchronisation" else "Inventaire partiel", !counted)
                }
                var lastNotice = 0L
                while (queue.isNotEmpty() && ready()) {
                    val task = queue.first
                    val conn = com.twig.app.Connections.find(this, task.first) ?: break
                    val scheme = runCatching { com.twig.app.Connections.ensure(this, conn) }.getOrNull() ?: break
                    val dir = XFile(scheme, task.second, true)
                    val files = runCatching { FsRegistry.of(dir).list(dir) }.getOrNull() ?: break
                    for (file in files.sortedBy { it.path }) {
                        if (!ready()) break
                        if (file.path <= task.third) continue
                        if (!file.isSymbolicLink) {
                            if (file.isDir && file.path != dir.path) queue.add(Triple(task.first, file.path, ""))
                            else if (!file.isDir && Thumbs.canThumb(file)) {
                                val before = ThumbnailProgress.enabled(this) && Thumbs.hasCachedThumbnail(this, file)
                                val ok = runCatching { Thumbs.prewarm(applicationContext, file) }.getOrDefault(false)
                                if (ok && !before && ThumbnailProgress.enabled(this)) {
                                    added++
                                    if (counted && seen.contains(file.toUri())) available = (available + 1).coerceAtMost(total)
                                }
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastNotice >= 1000) {
                                    ThumbnailProgress.show(this, available, total, added, if (counted) "Synchronisation" else "Total non vérifié", !counted)
                                    lastNotice = now
                                }
                            }
                        }
                        queue.removeFirst()
                        queue.addFirst(Triple(task.first, task.second, file.path))
                        checkpoint()
                    }
                    if (!ready()) break
                    queue.removeFirst()
                    checkpoint()
                }
                checkpoint()
                ThumbnailProgress.show(this, available, total, added, if (!counted) "Inventaire incomplet" else if (queue.isEmpty()) "Cycle terminé" else "Reprise planifiée", !counted)
            } catch (_: Exception) {
                // The next periodic execution retries transient connection failures.
            } finally {
                if (!stop.get()) jobFinished(params, false)
            }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        cancellation?.set(true)
        return true
    }

    companion object {
        private const val ID = 4392
        private fun file(ctx: Context, name: String) = android.util.AtomicFile(java.io.File(ctx.noBackupFilesDir, name))
        @Synchronized private fun key(): javax.crypto.SecretKey {
            val alias = "twig_plus_auto_roots_v1"
            val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            return (ks.getKey(alias, null) as? javax.crypto.SecretKey)
                ?: javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
                    init(android.security.keystore.KeyGenParameterSpec.Builder(alias,
                        android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(256).setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
                }.generateKey()
        }
        private fun readRoots(ctx: Context) = readState(ctx, "thumbnail_auto_roots")
        private fun saveRoots(ctx: Context, roots: List<Pair<String, String>>) = saveState(ctx, "thumbnail_auto_roots", roots)
        @Synchronized private fun readState(ctx: Context, name: String): List<Pair<String, String>> {
            val f = file(ctx, name)
            if (!f.baseFile.exists()) return emptyList()
            val b = f.readFully()
            val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            c.init(javax.crypto.Cipher.DECRYPT_MODE, key(), javax.crypto.spec.GCMParameterSpec(128, b.copyOfRange(0, 12)))
            val a = org.json.JSONArray(String(c.doFinal(b.copyOfRange(12, b.size)), Charsets.UTF_8))
            return (0 until a.length()).map { a.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }
        }
        @Synchronized private fun saveState(ctx: Context, name: String, roots: List<Pair<String, String>>) {
            val a = org.json.JSONArray()
            roots.forEach { a.put(org.json.JSONArray().put(it.first).put(it.second)) }
            val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, key())
            require(c.iv.size == 12)
            val bytes = c.iv + c.doFinal(a.toString().toByteArray(Charsets.UTF_8))
            val f = file(ctx, name)
            val out = f.startWrite()
            try { out.write(bytes); f.finishWrite(out) } catch (e: Exception) { f.failWrite(out); throw e }
        }
        @Synchronized internal fun enable(ctx: Context, root: XFile): Boolean {
            require(root.isDir)
            val conn = com.twig.app.Connections.ofScheme(root.scheme)?.takeIf { it.type == "webdav" } ?: return false
            val old = readRoots(ctx)
            saveRoots(ctx, (old + (conn.label() to root.path)).distinct())
            val scheduler = ctx.getSystemService(JobScheduler::class.java)
            val result = scheduler.schedule(JobInfo.Builder(ID, ComponentName(ctx, ThumbnailAutoJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setRequiresCharging(false)
                .setPersisted(true)
                .setPeriodic(15 * 60 * 1000L)
                .build())
            if (result != JobScheduler.RESULT_SUCCESS) saveRoots(ctx, old)
            return result == JobScheduler.RESULT_SUCCESS
        }
        @Synchronized internal fun disable(ctx: Context, root: XFile) {
            val conn = com.twig.app.Connections.ofScheme(root.scheme) ?: return
            val remaining = readRoots(ctx).filterNot { it == (conn.label() to root.path) }
            saveRoots(ctx, remaining)
            if (remaining.isEmpty()) ctx.getSystemService(JobScheduler::class.java).cancel(ID)
        }
    }
}
