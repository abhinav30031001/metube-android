package com.metube.player.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.metube.player.MainActivity
import com.metube.player.R
import com.metube.player.data.local.ExtractorPrefs
import com.metube.player.data.local.LibraryStore
import com.metube.player.player.CaptionStylePolicy

class ContinueWatchingWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        try { ExtractorPrefs.init(context) } catch (_: Throwable) {}
        try { LibraryStore.init(context) } catch (_: Throwable) {}
        val session = ExtractorPrefs.loadLastSession()
        val latest = session?.first ?: LibraryStore.history.value.firstOrNull()
        val progress = latest?.let { LibraryStore.getWatchProgress(it.id) }
        val frac = if (progress != null && progress.durationMs > 0L) {
            progress.positionMs.toFloat() / progress.durationMs.toFloat()
        } else 0f

        val title = latest?.title ?: "Continue watching on MeTube"
        val subtitle = if (latest != null) {
            CaptionStylePolicy.formatWidgetSubtitle(latest.channelName, frac)
        } else {
            "Tap to open your feed"
        }

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            3101,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        for (id in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.widget_continue_watching).apply {
                setTextViewText(R.id.widget_title, title)
                setTextViewText(R.id.widget_subtitle, subtitle)
                setOnClickPendingIntent(R.id.widget_root, pi)
            }
            appWidgetManager.updateAppWidget(id, views)
        }
    }
}
