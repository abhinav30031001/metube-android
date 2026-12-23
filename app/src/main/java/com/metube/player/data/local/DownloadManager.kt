package com.metube.player.data.local

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.nio.ByteBuffer
import android.net.Uri
import android.provider.DocumentsContract
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.metube.player.MainActivity
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.metube.player.data.model.ResolvedVideoStream
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.PolicyScope
import com.metube.player.data.network.SecureHttp
import com.metube.player.data.network.UrlPolicy
import com.metube.player.data.network.AudioFormatPicker
import com.metube.player.data.network.VideoStreamResolver
import com.metube.player.data.network.YoutubeRequests
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Private-sandbox offline video/audio downloader & 6-Layer Secure SAF Exporter.
 * Zero broad storage permissions required.
 */
object DownloadManager {
    private const val TAG = "MeTubeDownloads"
    private const val NOTIF_CHANNEL_ID = "metube_downloads"

    private fun canPostNotifications(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
        }
        return true
    }

    private fun ensureDownloadChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(NOTIF_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(NOTIF_CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Offline video download progress"
                    }
                )
            }
        }
    }

    private fun postDownloadNotification(ctx: Context, videoId: String, title: String, pct: Int, done: Boolean, error: String?) {
        if (!canPostNotifications(ctx)) return
        ensureDownloadChannel(ctx)
        val notifId = 41000 + (videoId.hashCode() and 0x0FFF)
        val tapIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            ctx, notifId, tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(ctx, NOTIF_CHANNEL_ID)
            .setContentTitle(title)
            .setContentIntent(pi)
            .setOnlyAlertOnce(true)
            .setSilent(true)
        when {
            done -> {
                builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentText("Download complete")
                    .setProgress(0, 0, false)
                    .setOngoing(false)
                    .setAutoCancel(true)
            }
            error != null -> {
                builder.setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentText(error)
                    .setProgress(0, 0, false)
                    .setOngoing(false)
                    .setAutoCancel(true)
            }
            else -> {
                builder.setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentText("Downloading… $pct%")
                    .setProgress(100, pct.coerceIn(0, 100), pct <= 2)
                    .setOngoing(true)
            }
        }
        runCatching { NotificationManagerCompat.from(ctx).notify(notifId, builder.build()) }
    }

    private fun cancelDownloadNotification(ctx: Context, videoId: String) {
        val notifId = 41000 + (videoId.hashCode() and 0x0FFF)
        runCatching { NotificationManagerCompat.from(ctx).cancel(notifId) }
    }
    private const val INDEX_FILE = "metube_downloads.json"
    private const val AAD_NAME = "metube_downloads"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()
    private val lock = Any()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    @Volatile private var initialized = false

    private val httpClient: OkHttpClient = SecureHttp.newBuilder(PolicyScope.STREAM)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private val _downloadedVideos = MutableStateFlow<List<VideoItem>>(emptyList())
    val downloadedVideos = _downloadedVideos.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress = _downloadProgress.asStateFlow()

    private val _activeDownloads = MutableStateFlow<List<VideoItem>>(emptyList())
    private val _pausedDownloads = MutableStateFlow<List<VideoItem>>(emptyList())
    val pausedDownloads: StateFlow<List<VideoItem>> = _pausedDownloads.asStateFlow()
    private val pausedMeta = ConcurrentHashMap<String, Pair<Int, Boolean>>()
    private val pausedIds = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var appCtxRef: Context? = null
    val activeDownloads = _activeDownloads.asStateFlow()

    @Volatile private var indexVerified = false

    fun init(context: Context) {
        appCtxRef = context.applicationContext
        synchronized(lock) {
            if (initialized) return
            val dir = getStorageDir(context)
            val indexFile = File(dir, INDEX_FILE)
            var indexLoadedOk = !indexFile.exists()
            if (indexFile.exists()) {
                try {
                    val raw = SafeAtomicFile.readBytes(indexFile)
                    when (val dec = LocalCrypto.decryptOrMigrateResult(raw, AAD_NAME)) {
                        is LocalCrypto.DecryptResult.Ok -> {
                            val type = object : TypeToken<List<VideoItem>>() {}.type
                            val list: List<VideoItem>? = runCatching {
                                gson.fromJson<List<VideoItem>>(dec.text, type)
                            }.getOrNull()
                            if (list != null) {
                                val merged = (list + _downloadedVideos.value).distinctBy { it.id }
                                _downloadedVideos.value = merged.filter { item ->
                                    val p = item.localFilePath ?: return@filter false
                                    val f = File(p)
                                    f.exists() && isPathInStorage(context, f)
                                }
                                indexLoadedOk = true
                            } else {
                                runCatching { indexFile.renameTo(File(dir, "${INDEX_FILE}.corrupt.${System.currentTimeMillis()}")) }
                            }
                        }
                        is LocalCrypto.DecryptResult.Failed -> {
                            runCatching { indexFile.renameTo(File(dir, "${INDEX_FILE}.corrupt.${System.currentTimeMillis()}")) }
                        }
                        is LocalCrypto.DecryptResult.Unavailable -> {
                            // Transient Keystore failure: leave indexFile untouched and do not wipe downloads
                            indexLoadedOk = false
                        }
                        is LocalCrypto.DecryptResult.Missing -> {
                            indexLoadedOk = true
                        }
                    }
                } catch (_: Throwable) {}
            }
            indexVerified = indexLoadedOk
            val activeIds = _downloadProgress.value.keys
            val trackedPaths = _downloadedVideos.value.mapNotNull { it.localFilePath }.toSet()
            dir.listFiles()?.forEach { f ->
                if (f.name == INDEX_FILE || f.name == "$INDEX_FILE.tmp" || f.name == "$INDEX_FILE.bak") return@forEach
                val isActivePart = activeIds.any { id -> f.name.startsWith(id.filter { ch -> ch.isLetterOrDigit() || ch == '-' || ch == '_' }) }
                if (f.name.endsWith(".part")) {
                    if (!isActivePart) runCatching { f.delete() }
                } else if (indexLoadedOk && f.absolutePath !in trackedPaths) {
                    runCatching { f.delete() }
                }
            }
            initialized = true
        }
    }

    fun getStorageDir(context: Context): File =
        File(context.applicationContext.filesDir, "metube_downloads").apply { if (!exists()) mkdirs() }

    fun isPathInStorage(context: Context, target: File): Boolean {
        return try {
            val base = getStorageDir(context).canonicalPath + File.separator
            target.canonicalPath.startsWith(base)
        } catch (_: Exception) {
            false
        }
    }

    fun isVideoDownloaded(videoId: String): Boolean = _downloadedVideos.value.any { it.id == videoId }

    fun isValidMediaHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 12) return false
        return try {
            file.inputStream().use { stream ->
                val header = ByteArray(64)
                val read = stream.read(header)
                if (read < 12) return false

                // Blacklist executables, APKs, scripts, HTML
                if (header[0] == 0x7F.toByte() && header[1] == 0x45.toByte() && header[2] == 0x4C.toByte() && header[3] == 0x46.toByte()) return false
                if (header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() && header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) return false
                if (header[0] == 0x23.toByte() && header[1] == 0x21.toByte()) return false
                if (header[0] == 0x4D.toByte() && header[1] == 0x5A.toByte()) return false
                val prefix4 = String(header, 0, 4, Charsets.US_ASCII).lowercase()
                if (prefix4 == "<?xm" || prefix4 == "<!do" || prefix4.startsWith("<ht")) return false

                // 1. MP4 / M4A (ftyp)
                if (String(header, 4, 4, Charsets.US_ASCII) == "ftyp") return true
                // 2. WebM / Matroska (EBML)
                if ((header[0].toInt() and 0xFF) == 0x1A && (header[1].toInt() and 0xFF) == 0x45 &&
                    (header[2].toInt() and 0xFF) == 0xDF && (header[3].toInt() and 0xFF) == 0xA3) return true
                // 3. Ogg / Opus
                if (header[0] == 0x4F.toByte() && header[1] == 0x67.toByte() &&
                    header[2] == 0x67.toByte() && header[3] == 0x53.toByte()) return true

                false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Downloads high-quality audio/video stream (prefers audio-only Opus/M4A if audioOnly,
     * or best progressive MP4/WebM stream when available).
     */
    private fun isOnUnmeteredWifi(ctx: Context): Boolean {
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }.getOrDefault(false)
    }

    fun getFileSizeBytes(video: VideoItem): Long {
        val p = video.localFilePath ?: return 0L
        return runCatching { File(p).takeIf { it.exists() }?.length() ?: 0L }.getOrDefault(0L)
    }

    fun downloadVideo(
        context: Context,
        video: VideoItem,
        maxHeight: Int = 1080,
        audioOnly: Boolean = false,
        onComplete: (Boolean, String?) -> Unit
    ) {
        val appCtx = context.applicationContext
        appCtxRef = appCtx
        if (ExtractorPrefs.isWifiOnlyDownloads() && !isOnUnmeteredWifi(appCtx)) {
            onComplete(false, "Wi-Fi only downloads enabled")
            return
        }
        synchronized(lock) {
            if (isVideoDownloaded(video.id) || activeJobs.containsKey(video.id) || _downloadProgress.value.containsKey(video.id)) {
                onComplete(isVideoDownloaded(video.id), null)
                return
            }
            pausedIds.remove(video.id)
            _pausedDownloads.update { list -> list.filterNot { it.id == video.id } }
            pausedMeta[video.id] = maxHeight to audioOnly
            _downloadProgress.update { it + (video.id to 0.02f) }
            _activeDownloads.update { list -> list.filterNot { it.id == video.id } + video }
        }
        var lastReportedProgress = 0.02f
        var lastNotifPct = -1
        var lastNotifMs = 0L
        postDownloadNotification(appCtx, video.id, video.title, 0, done = false, error = null)
        fun reportProgress(frac: Float) {
            val clamped = frac.coerceIn(0.02f, 0.99f)
            if (clamped - lastReportedProgress >= 0.01f || clamped >= 0.99f) {
                lastReportedProgress = clamped
                _downloadProgress.update { it + (video.id to clamped) }
                val pct = (clamped * 100).toInt()
                val nowMs = System.currentTimeMillis()
                if (pct - lastNotifPct >= 5 || nowMs - lastNotifMs >= 600L) {
                    lastNotifPct = pct
                    lastNotifMs = nowMs
                    postDownloadNotification(appCtx, video.id, video.title, pct, done = false, error = null)
                }
            }
        }
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            if (!initialized) init(appCtx)
            var ok = false
            var err: String? = null
            if (getStorageDir(appCtx).usableSpace < 128L * 1024L * 1024L) {
                _downloadProgress.update { it - video.id }
                _activeDownloads.update { list -> list.filterNot { it.id == video.id } }
                launch(Dispatchers.Main) { onComplete(false, "Insufficient free storage (need at least 128 MB)") }
                return@launch
            }
            try {
                val resolved = VideoStreamResolver.resolve(
                    videoId = video.id,
                    preferredMaxHeight = maxHeight,
                    preferHls = false,
                    allowDash = false
                )
                if (resolved is ResolvedVideoStream.DashAdaptive) {
                    err = "DASH streams cannot be downloaded directly"
                } else if (resolved is ResolvedVideoStream.MergedProgressive) {
                    val cleanId = video.id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                    if (audioOnly) {
                        UrlPolicy.verifyOrThrow(resolved.audioUrl, PolicyScope.STREAM)
                        val ext = if (resolved.audioMime.contains("webm") || resolved.audioMime.contains("opus")) "webm" else "m4a"
                        val targetFile = File(getStorageDir(appCtx), "$cleanId.$ext")
                        val partFile = File(getStorageDir(appCtx), "$cleanId.$ext.part")
                        err = downloadUrlToFile(resolved.audioUrl, resolved.userAgent, partFile) { frac ->
                            reportProgress(frac)
                        }
                        if (err == null && partFile.exists() && isValidMediaHeader(partFile)) {
                            if (targetFile.exists()) targetFile.delete()
                            if (partFile.renameTo(targetFile)) {
                                val saved = video.copy(
                                    isDownloaded = true,
                                    localFilePath = targetFile.absolutePath,
                                    qualityLabel = resolved.audioLabel,
                                    loudnessDb = resolved.loudnessDb
                                )
                                synchronized(lock) {
                                    _downloadedVideos.update { list -> list.filterNot { it.id == video.id } + saved }
                                    saveIndex(appCtx)
                                }
                                ok = true
                            } else {
                                partFile.delete()
                                err = "Failed to finalize downloaded file"
                            }
                        } else if (err == null) {
                            partFile.delete()
                            err = "Invalid media header"
                        }
                    } else {
                        val effectiveAudioUrl = resolved.downloadAudioUrl ?: resolved.audioUrl
                        val effectiveAudioMime = resolved.downloadAudioMime ?: resolved.audioMime
                        val videoIsWebm = resolved.selectedQuality.mimeType.contains("webm", ignoreCase = true)
                        val audioIsWebm = effectiveAudioMime.contains("webm", ignoreCase = true) ||
                            effectiveAudioMime.contains("opus", ignoreCase = true)
                        if (videoIsWebm != audioIsWebm) {
                            err = "Incompatible audio/video containers for offline merge"
                        } else {
                            UrlPolicy.verifyOrThrow(resolved.selectedQuality.videoUrl, PolicyScope.STREAM)
                            UrlPolicy.verifyOrThrow(effectiveAudioUrl, PolicyScope.STREAM)
                            val ext = if (videoIsWebm) "webm" else "mp4"
                            val targetFile = File(getStorageDir(appCtx), "$cleanId.$ext")
                            val partFile = File(getStorageDir(appCtx), "$cleanId.$ext.part")
                            val vPart = File(getStorageDir(appCtx), "$cleanId.v.$ext.part")
                            val aPart = File(getStorageDir(appCtx), "$cleanId.a.$ext.part")
                            try {
                                err = downloadUrlToFile(resolved.selectedQuality.videoUrl, resolved.userAgent, vPart) { frac ->
                                    reportProgress(0.02f + frac * 0.70f)
                                }
                                if (err == null) {
                                    err = downloadUrlToFile(effectiveAudioUrl, resolved.userAgent, aPart) { frac ->
                                        reportProgress(0.72f + frac * 0.22f)
                                    }
                                }
                                if (err == null && isValidMediaHeader(vPart) && isValidMediaHeader(aPart)) {
                                    reportProgress(0.96f)
                                    val muxJob = currentCoroutineContext()[Job]
                                    val muxOk = muxVideoAndAudio(vPart, aPart, partFile, useWebm = videoIsWebm) { muxJob?.isActive == false }
                                    if (muxOk && isValidMediaHeader(partFile)) {
                                        if (targetFile.exists()) targetFile.delete()
                                        if (partFile.renameTo(targetFile)) {
                                            val saved = video.copy(
                                                isDownloaded = true,
                                                localFilePath = targetFile.absolutePath,
                                                qualityLabel = resolved.selectedQuality.label,
                                                loudnessDb = resolved.loudnessDb
                                            )
                                            synchronized(lock) {
                                                _downloadedVideos.update { list -> list.filterNot { it.id == video.id } + saved }
                                                saveIndex(appCtx)
                                            }
                                            ok = true
                                        } else {
                                            partFile.delete()
                                            err = "Failed to finalize downloaded file"
                                        }
                                    } else {
                                        partFile.delete()
                                        err = "Failed to merge audio and video"
                                    }
                                } else {
                                    if (err == null) err = "Invalid media header"
                                }
                            } finally {
                                vPart.delete()
                                aPart.delete()
                            }
                        }
                    }
                } else {
                    err = "Progressive download unavailable for this video"
                }
            } catch (_: CancellationException) {
                err = if (pausedIds.contains(video.id)) "Download paused" else "Download cancelled"
            } catch (e: Exception) {
                Log.w(TAG, "Download error: ${e.javaClass.simpleName}")
                err = "Download interrupted"
            } finally {
                val thisJob = currentCoroutineContext()[Job]
                val isCurrent = if (thisJob != null) activeJobs.remove(video.id, thisJob) else (activeJobs.remove(video.id) != null)
                val wasPaused = pausedIds.contains(video.id)
                if (isCurrent) {
                    if (!wasPaused) {
                        _downloadProgress.update { it - video.id }
                    }
                    _activeDownloads.update { list -> list.filterNot { it.id == video.id } }
                    if (ok) {
                        pausedIds.remove(video.id)
                        pausedMeta.remove(video.id)
                        postDownloadNotification(appCtx, video.id, video.title, 100, done = true, error = null)
                    } else if (wasPaused || err == "Download cancelled") {
                        cancelDownloadNotification(appCtx, video.id)
                    } else {
                        postDownloadNotification(appCtx, video.id, video.title, 0, done = false, error = err ?: "Download failed")
                    }
                }
            }
            launch(Dispatchers.Main) { onComplete(ok, err) }
        }
        activeJobs[video.id] = job
        job.start()
    }

    fun pauseDownload(videoId: String) {
        val item = _activeDownloads.value.firstOrNull { it.id == videoId }
        pausedIds.add(videoId)
        activeJobs.remove(videoId)?.cancel()
        _activeDownloads.update { list -> list.filterNot { it.id == videoId } }
        if (item != null) {
            _pausedDownloads.update { list -> list.filterNot { it.id == videoId } + item }
        }
    }

    fun resumeDownload(context: Context, videoId: String, onComplete: (Boolean, String?) -> Unit = { _, _ -> }) {
        val item = _pausedDownloads.value.firstOrNull { it.id == videoId } ?: return
        val (h, audioOnly) = pausedMeta[videoId] ?: (1080 to false)
        val wasInProgress = _downloadProgress.value[videoId]
        pausedIds.remove(videoId)
        _downloadProgress.update { it - videoId }
        downloadVideo(context, item, maxHeight = h, audioOnly = audioOnly) { ok, err ->
            if (!ok && err == "Wi-Fi only downloads enabled" && wasInProgress != null) {
                pausedIds.add(videoId)
                _downloadProgress.update { it + (videoId to wasInProgress) }
            }
            onComplete(ok, err)
        }
    }

    fun cancelDownload(videoId: String) {
        pausedIds.remove(videoId)
        activeJobs.remove(videoId)?.cancel()
        pausedMeta.remove(videoId)
        _downloadProgress.update { it - videoId }
        _activeDownloads.update { list -> list.filterNot { it.id == videoId } }
        _pausedDownloads.update { list -> list.filterNot { it.id == videoId } }
        appCtxRef?.let { ctx ->
            cancelDownloadNotification(ctx, videoId)
            val cleanId = videoId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            if (cleanId.isNotEmpty()) {
                scope.launch {
                    if (activeJobs.containsKey(videoId) || _activeDownloads.value.any { it.id == videoId }) return@launch
                    val dir = getStorageDir(ctx)
                    dir.listFiles()?.forEach { f ->
                        if (f.name.startsWith("$cleanId.") && f.name.endsWith(".part")) {
                            runCatching { f.delete() }
                        }
                    }
                }
            }
        }
    }


    internal suspend fun downloadToSandboxFile(
        context: Context,
        videoId: String,
        maxHeight: Int = 1080,
        audioOnly: Boolean = false,
        destFile: File,
        preferredTrackId: String? = AudioFormatPicker.preferredTrackId,
        directVideoUrl: String? = null,
        directAudioUrl: String? = null,
        directUserAgent: String? = null,
        directIsWebm: Boolean? = null,
        onProgress: (Float) -> Unit
    ): String? {
        val resolved = if (directAudioUrl != null && (audioOnly || directVideoUrl != null)) {
            null
        } else {
            VideoStreamResolver.resolve(
                videoId = videoId,
                preferredMaxHeight = maxHeight,
                preferHls = false,
                forceFresh = !preferredTrackId.isNullOrBlank(),
                allowDash = false,
                preferredTrackId = preferredTrackId
            ) as? ResolvedVideoStream.MergedProgressive
                ?: return "Progressive stream unavailable for this video"
        }

        val ua = directUserAgent ?: resolved?.userAgent ?: return "Missing user agent"
        val aUrl = directAudioUrl ?: (if (audioOnly) resolved?.audioUrl else (resolved?.downloadAudioUrl ?: resolved?.audioUrl))
            ?: return "Missing audio stream"
        destFile.parentFile?.mkdirs()
        if ((destFile.parentFile?.usableSpace ?: 0L) < 128L * 1024L * 1024L) {
            return "Insufficient free storage (need at least 128 MB)"
        }
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        return if (audioOnly) {
            UrlPolicy.verifyOrThrow(aUrl, PolicyScope.STREAM)
            val err = downloadUrlToFile(aUrl, ua, partFile, onProgress)
            if (err == null && partFile.exists() && isValidMediaHeader(partFile)) {
                if (destFile.exists()) destFile.delete()
                if (partFile.renameTo(destFile)) null else "Failed to finalize audio file"
            } else {
                partFile.delete()
                err ?: "Invalid media header"
            }
        } else {
            val vUrl = directVideoUrl ?: resolved?.selectedQuality?.videoUrl ?: return "Missing video stream"
            val effectiveAudioMime = resolved?.downloadAudioMime ?: resolved?.audioMime ?: ""
            val videoIsWebm = directIsWebm ?: (resolved?.selectedQuality?.mimeType?.contains("webm", ignoreCase = true) == true)
            val audioIsWebm = directIsWebm ?: (effectiveAudioMime.contains("webm", ignoreCase = true) ||
                effectiveAudioMime.contains("opus", ignoreCase = true))
            if (videoIsWebm != audioIsWebm) {
                return "Incompatible audio/video containers for merge"
            }
            UrlPolicy.verifyOrThrow(vUrl, PolicyScope.STREAM)
            UrlPolicy.verifyOrThrow(aUrl, PolicyScope.STREAM)
            val vPart = File(destFile.parentFile, "${destFile.name}.v.part")
            val aPart = File(destFile.parentFile, "${destFile.name}.a.part")
            try {
                val vFrac = java.util.concurrent.atomic.AtomicReference(0f)
                val aFrac = java.util.concurrent.atomic.AtomicReference(0f)
                val (vErr, aErr) = coroutineScope {
                    val vJob = async(Dispatchers.IO) {
                        downloadUrlToFile(vUrl, ua, vPart) { frac ->
                            vFrac.set(frac)
                            onProgress((vFrac.get() * 0.72f + aFrac.get() * 0.22f).coerceIn(0.02f, 0.94f))
                        }
                    }
                    val aJob = async(Dispatchers.IO) {
                        downloadUrlToFile(aUrl, ua, aPart) { frac ->
                            aFrac.set(frac)
                            onProgress((vFrac.get() * 0.72f + aFrac.get() * 0.22f).coerceIn(0.02f, 0.94f))
                        }
                    }
                    vJob.await() to aJob.await()
                }
                val err = vErr ?: aErr
                if (err == null && isValidMediaHeader(vPart) && isValidMediaHeader(aPart)) {
                    onProgress(0.96f)
                    val muxJob = currentCoroutineContext()[Job]
                    val muxOk = muxVideoAndAudio(vPart, aPart, partFile, useWebm = videoIsWebm) { muxJob?.isActive == false }
                    if (muxOk && isValidMediaHeader(partFile)) {
                        if (destFile.exists()) destFile.delete()
                        if (partFile.renameTo(destFile)) null else "Failed to finalize video file"
                    } else {
                        partFile.delete()
                        "Failed to merge audio and video"
                    }
                } else {
                    partFile.delete()
                    err ?: "Invalid media header"
                }
            } finally {
                vPart.delete()
                aPart.delete()
            }
        }
    }

    private suspend fun downloadUrlToFile(
        url: String,
        userAgent: String,
        dest: File,
        onProgress: (Float) -> Unit
    ): String? {
        val chunkSize = 4L * 1024L * 1024L
        var offset = if (dest.exists() && dest.length() > 0L) dest.length() else 0L
        var totalSize = -1L
        var chunkRetries = 0
        var totalRetries = 0
        val maxTotalRetries = 8
        java.io.FileOutputStream(dest, offset > 0L).use { output ->
            val buf = ByteArray(64 * 1024)
            while (totalSize < 0L || offset < totalSize) {
                currentCoroutineContext().ensureActive()
                val req = YoutubeRequests.build(url = url, position = offset, length = chunkSize, userAgent = userAgent)
                val statusErr: String? = try {
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.code == 416 && offset > 0L) {
                            val crTotal = resp.header("Content-Range")
                                ?.substringAfterLast('/')
                                ?.trim()
                                ?.toLongOrNull()
                            if (crTotal != null && crTotal != offset) {
                                runCatching { output.channel.truncate(0L) }
                                offset = 0L
                                totalSize = crTotal
                                return@use null
                            }
                            totalSize = offset
                            return@use null
                        }
                        if (!resp.isSuccessful) return@use "HTTP ${resp.code}"
                        val contentRange = resp.header("Content-Range")
                        if (contentRange != null) {
                            val slashIdx = contentRange.lastIndexOf('/')
                            if (slashIdx >= 0) {
                                contentRange.substring(slashIdx + 1).trim().toLongOrNull()?.let { totalSize = it }
                            }
                        } else if (resp.code == 200) {
                            if (offset > 0L) {
                                runCatching { output.channel.truncate(0L) }
                                offset = 0L
                            }
                            val len = resp.body?.contentLength() ?: -1L
                            if (len > 0L) totalSize = len
                        }
                        if (totalSize > 16L * 1024L * 1024L * 1024L) {
                            return@use "File exceeds 16 GB safety cap"
                        }
                        val body = resp.body ?: return@use "Empty response body"
                        var chunkWritten = 0L
                        body.byteStream().use { input ->
                            var n: Int
                            while (input.read(buf).also { n = it } != -1) {
                                currentCoroutineContext().ensureActive()
                                output.write(buf, 0, n)
                                offset += n
                                chunkWritten += n
                                if (totalSize > 0L) onProgress(offset.toFloat() / totalSize)
                            }
                        }
                        chunkRetries = 0
                        if (resp.code == 200 || chunkWritten == 0L) {
                            totalSize = offset
                        }
                        null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (chunkRetries < 2 && totalRetries < maxTotalRetries) {
                        chunkRetries++
                        totalRetries++
                        kotlinx.coroutines.delay(500L * chunkRetries)
                        continue
                    }
                    e.javaClass.simpleName
                }
                if (statusErr != null) return statusErr
                val mul = if (dest.name.endsWith(".v.mp4.part") || dest.name.endsWith(".v.webm.part") || dest.name.endsWith(".v.part")) {
                    totalSize.coerceAtMost(Long.MAX_VALUE / 4L) * 3L
                } else {
                    totalSize
                }
                val needed = (mul - offset).coerceAtLeast(0L)
                if (totalSize > 0L && dest.parentFile != null && dest.parentFile!!.usableSpace < needed) {
                    return "Insufficient free storage"
                }
            }
        }
        return null
    }

    private fun muxVideoAndAudio(
        videoFile: File,
        audioFile: File,
        outFile: File,
        useWebm: Boolean,
        shouldAbort: () -> Boolean = { false }
    ): Boolean {
        val neededBytes = videoFile.length() + audioFile.length()
        val freeBytes = outFile.parentFile?.usableSpace ?: Long.MAX_VALUE
        if (neededBytes > 0L && freeBytes < neededBytes) {
            Log.w(TAG, "Insufficient free space for mux")
            return false
        }
        val vExt = MediaExtractor()
        val aExt = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            vExt.setDataSource(videoFile.absolutePath)
            aExt.setDataSource(audioFile.absolutePath)
            val vTrackIdx = (0 until vExt.trackCount).firstOrNull {
                vExt.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return false
            val aTrackIdx = (0 until aExt.trackCount).firstOrNull {
                aExt.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return false
            vExt.selectTrack(vTrackIdx)
            aExt.selectTrack(aTrackIdx)

            val vFmt = vExt.getTrackFormat(vTrackIdx)
            val aFmt = aExt.getTrackFormat(aTrackIdx)
            val vMax = if (vFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) vFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val aMax = if (aFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) aFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val bufSize = maxOf(4 * 1024 * 1024, vMax, aMax)

            val fmt = if (useWebm) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            muxer = MediaMuxer(outFile.absolutePath, fmt)
            val outV = muxer.addTrack(vFmt)
            val outA = muxer.addTrack(aFmt)
            muxer.start()

            val buf = ByteBuffer.allocate(bufSize)
            val info = MediaCodec.BufferInfo()
            var hasV = vExt.sampleTime >= 0L
            var hasA = aExt.sampleTime >= 0L
            while (hasV || hasA) {
                if (shouldAbort()) return false
                val writeVideo = !hasA || (hasV && vExt.sampleTime <= aExt.sampleTime)
                if (writeVideo) {
                    val sz = vExt.readSampleData(buf, 0)
                    if (sz < 0) {
                        hasV = false
                    } else {
                        info.offset = 0
                        info.size = sz
                        info.presentationTimeUs = vExt.sampleTime
                        info.flags = vExt.sampleFlags
                        muxer.writeSampleData(outV, buf, info)
                        hasV = vExt.advance()
                    }
                } else {
                    val sz = aExt.readSampleData(buf, 0)
                    if (sz < 0) {
                        hasA = false
                    } else {
                        info.offset = 0
                        info.size = sz
                        info.presentationTimeUs = aExt.sampleTime
                        info.flags = aExt.sampleFlags
                        muxer.writeSampleData(outA, buf, info)
                        hasA = aExt.advance()
                    }
                }
            }
            muxer.stop()
            true
        } catch (e: Exception) {
            Log.w(TAG, "Mux error: ${e.javaClass.simpleName}")
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { vExt.release() }
            runCatching { aExt.release() }
        }
    }

    fun deleteDownload(context: Context, videoId: String) {
        val appCtx = context.applicationContext
        val item = _downloadedVideos.value.find { it.id == videoId } ?: return
        _downloadedVideos.update { it.filterNot { v -> v.id == videoId } }
        scope.launch {
            item.localFilePath?.let { File(it).takeIf { f -> f.exists() }?.delete() }
            synchronized(lock) {
                saveIndex(appCtx)
            }
        }
    }

    fun sanitizeExportFileName(video: VideoItem): String {
        val bidiRegex = Regex("[\\u202A-\\u202E\\u2066-\\u2069\\u0000-\\u001F\\u007F]")
        val illegalChars = Regex("[\\\\/:*?\"<>|]")
        val cleanTitle = illegalChars.replace(bidiRegex.replace(video.title.ifBlank { "Video" }, "").trim(), "_").take(64)
        val p = video.localFilePath
        val ext = when {
            p?.endsWith(".webm", true) == true -> "webm"
            p?.endsWith(".m4a", true) == true -> "m4a"
            p?.endsWith(".ogg", true) == true -> "ogg"
            else -> "mp4"
        }
        return "$cleanTitle.$ext"
    }

    fun exportVideoToUri(
        context: Context,
        video: VideoItem,
        destinationUri: Uri,
        onResult: (Boolean, String?) -> Unit
    ) {
        scope.launch {
            var success = false
            var err: String? = null
            try {
                if (!com.metube.player.studio.StudioSecurity.isTrustedSafDestination(destinationUri)) {
                    err = "Untrusted destination provider"
                    return@launch
                }

                val path = video.localFilePath ?: run { err = "Missing local file"; return@launch }
                val source = File(path)
                if (!source.exists() || !isPathInStorage(context, source)) {
                    err = "Source file outside app sandbox"
                    return@launch
                }
                if (!isValidMediaHeader(source)) {
                    err = "Media header verification failed"
                    return@launch
                }
                if (source.length() > 16L * 1024L * 1024L * 1024L) {
                    err = "Exceeds 16 GB export cap"
                    return@launch
                }

                val pfd = context.contentResolver.openFileDescriptor(destinationUri, "wt")
                    ?: run { err = "Could not open target"; return@launch }

                pfd.use { fd ->
                    source.inputStream().use { input ->
                        FileOutputStream(fd.fileDescriptor).use { output ->
                            val buf = ByteArray(32 * 1024)
                            var written = 0L
                            var n: Int
                            while (input.read(buf).also { n = it } != -1) {
                                output.write(buf, 0, n)
                                written += n
                            }
                            output.flush()
                            fd.fileDescriptor.sync()
                            if (written != source.length()) {
                                throw IllegalStateException("Byte count mismatch")
                            }
                        }
                    }
                }
                success = true
            } catch (e: Exception) {
                err = e.message ?: "Export failed"
                try { DocumentsContract.deleteDocument(context.contentResolver, destinationUri) } catch (_: Exception) {}
            } finally {
                launch(Dispatchers.Main) { onResult(success, err) }
            }
        }
    }

    private fun saveIndex(context: Context) {
        try {
            val dir = getStorageDir(context)
            val indexFile = File(dir, INDEX_FILE)
            if (!indexVerified) {
                if (indexFile.exists()) {
                    val raw = SafeAtomicFile.readBytes(indexFile)
                    when (val dec = LocalCrypto.decryptOrMigrateResult(raw, AAD_NAME)) {
                        is LocalCrypto.DecryptResult.Unavailable -> return
                        is LocalCrypto.DecryptResult.Failed -> {
                            runCatching { indexFile.renameTo(File(dir, "${INDEX_FILE}.corrupt.${System.currentTimeMillis()}")) }
                            indexVerified = true
                            if (_downloadedVideos.value.isEmpty()) return
                        }
                        is LocalCrypto.DecryptResult.Missing -> indexVerified = true
                        is LocalCrypto.DecryptResult.Ok -> {
                            val type = object : TypeToken<List<VideoItem>>() {}.type
                            val recovered = runCatching { gson.fromJson<List<VideoItem>>(dec.text, type) }.getOrNull()
                            if (recovered != null) {
                                val merged = (_downloadedVideos.value + recovered).distinctBy { it.id }.filter { item ->
                                    val p = item.localFilePath ?: return@filter false
                                    val f = File(p)
                                    f.exists() && isPathInStorage(context, f)
                                }
                                _downloadedVideos.value = merged
                                indexVerified = true
                            } else {
                                runCatching { indexFile.renameTo(File(dir, "${INDEX_FILE}.corrupt.${System.currentTimeMillis()}")) }
                                indexVerified = true
                                if (_downloadedVideos.value.isEmpty()) return
                            }
                        }
                    }
                } else {
                    indexVerified = true
                }
            }
            val encrypted = LocalCrypto.encrypt(gson.toJson(_downloadedVideos.value), AAD_NAME)
            SafeAtomicFile.writeBytes(indexFile, encrypted)
        } catch (_: Throwable) {}
    }
}
