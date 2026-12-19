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
        val root = selected ?: return false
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
                val queue = java.util.ArrayDeque<XFile>()
                val visited = HashSet<String>()
                queue.add(root)
                while (queue.isNotEmpty() && ready()) {
                    val dir = queue.removeFirst()
                    if (!visited.add(dir.toUri())) continue
                    val files = runCatching { FsRegistry.of(dir).list(dir) }.getOrNull() ?: continue
                    for (file in files) {
                        if (!ready()) break
                        if (file.isSymbolicLink) continue
                        if (file.isDir) queue.add(file)
                        else runCatching { Thumbs.prewarm(applicationContext, file) }
                    }
                }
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
        @Volatile private var selected: XFile? = null
        internal fun enable(ctx: Context, root: XFile): Boolean {
            require(root.isDir)
            selected = root
            val scheduler = ctx.getSystemService(JobScheduler::class.java)
            val result = scheduler.schedule(JobInfo.Builder(ID, ComponentName(ctx, ThumbnailAutoJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setRequiresCharging(true)
                .setPeriodic(24 * 60 * 60 * 1000L)
                .build())
            if (result != JobScheduler.RESULT_SUCCESS) selected = null
            return result == JobScheduler.RESULT_SUCCESS
        }
        internal fun disable(ctx: Context) {
            selected = null
            ctx.getSystemService(JobScheduler::class.java).cancel(ID)
        }
    }
}
