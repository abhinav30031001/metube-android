package com.metube.player.data.local

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.metube.player.MainActivity
import com.metube.player.R
import com.metube.player.data.network.FeedFilterPolicy
import com.metube.player.data.network.YouTubeVideoExtractor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Battery-friendly periodic background check for new uploads from subscribed channels
 * using Android's built-in JobScheduler (requires battery not low + network connected).
 */
class SubscriptionCheckJobService : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    @Volatile private var jobStopped = false

    override fun onStartJob(params: JobParameters?): Boolean {
        if (ExtractorPrefs.getSubCheckIntervalHours() <= 0) {
            return false
        }
        jobStopped = false
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                LibraryStore.init(applicationContext)
                val subs = LibraryStore.subscriptions.value
                if (subs.isNotEmpty()) {
                    val latest = YouTubeVideoExtractor.fetchSubscriptionsFeed(subs, forceRefresh = true)
                    val allowedLatest = latest.filter { v ->
                        val byId = v.channelId.isNotBlank() && LibraryStore.getNotifPref(v.channelId) == "NONE"
                        val byName = v.channelName.isNotBlank() && LibraryStore.getNotifPref(v.channelName) == "NONE"
                        !byId && !byName
                    }
                    val watchedIds = LibraryStore.history.value.map { it.id }.toSet()
                    val notifiedIds = ExtractorPrefs.getNotifiedSubVideoIds()
                    val candidates = FeedFilterPolicy.findNewUploadCandidates(
                        latestVideos = allowedLatest,
                        alreadyNotifiedIds = notifiedIds,
                        watchedIds = watchedIds,
                        maxCount = 3
                    )
                    if (candidates.isNotEmpty()) {
                        postNotification(candidates.size, candidates.first().channelName, candidates.first().title)
                        ExtractorPrefs.markSubVideoIdsNotified(candidates.map { it.id }.toSet())
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (!jobStopped) {
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        jobStopped = true
        activeJob?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun postNotification(count: Int, channel: String, firstTitle: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "New Uploads", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            2001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (count == 1) "New upload from $channel" else "$count new uploads in Subscriptions"
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(firstTitle)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(NOTIF_ID, notif)
    }

    companion object {
        private const val JOB_ID = 7101
        private const val NOTIF_ID = 7102
        private const val CHANNEL_ID = "metube_sub_uploads"

        fun scheduleOrCancel(context: Context, intervalHours: Int) {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (intervalHours <= 0) {
                js.cancel(JOB_ID)
                return
            }
            val intervalMs = intervalHours.coerceIn(1, 72) * 60L * 60L * 1000L
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, SubscriptionCheckJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setRequiresBatteryNotLow(true)
                .setPersisted(false)
                .setPeriodic(intervalMs)
                .build()
            js.schedule(info)
        }
    }
}
