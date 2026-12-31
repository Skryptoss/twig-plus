package com.twig.app.ui

import android.app.*
import android.content.Context
import android.os.Build
import com.twig.app.R

internal object ThumbnailProgress {
    private const val ID = 4394
    private const val CHANNEL = "twig_plus_auto_progress"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("twig_plus_thumbnails", Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("show_auto_progress", false)
    fun setEnabled(ctx: Context, value: Boolean) {
        prefs(ctx).edit().putBoolean("show_auto_progress", value).apply()
        if (!value) ctx.getSystemService(NotificationManager::class.java).cancel(ID)
    }
    fun show(ctx: Context, available: Int, total: Int, added: Int, status: String, counting: Boolean = false) {
        if (!enabled(ctx)) return
        runCatching {
            val manager = ctx.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Progression des miniatures", NotificationManager.IMPORTANCE_LOW))
            val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CHANNEL) else Notification.Builder(ctx)
            val summary = "$available/$total disponibles · ${(total - available).coerceAtLeast(0)} manquantes · +$added nouvelles"
            manager.notify(ID, builder.setSmallIcon(R.drawable.ic_refresh)
                .setContentTitle("Twig Plus – $status").setContentText(summary)
                .setStyle(Notification.BigTextStyle().bigText(summary))
                .setProgress(total.coerceAtLeast(1), available.coerceIn(0, total.coerceAtLeast(1)), counting)
                .setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_SECRET).build())
        }
    }
}
