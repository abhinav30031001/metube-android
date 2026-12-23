package com.metube.player.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.OverlaySettings
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.media3.effect.BitmapOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import android.os.Build
import android.provider.DocumentsContract
import com.metube.player.data.local.DownloadManager
import com.metube.player.data.local.LocalCrypto
import com.metube.player.data.local.SafeAtomicFile
import com.metube.player.data.model.ResolvedVideoStream
import com.metube.player.data.network.AudioFormatPicker
import com.metube.player.data.network.PolicyScope
import com.metube.player.data.network.UrlPolicy
import com.metube.player.data.network.VideoStreamResolver
import com.metube.player.data.network.SecureHttp
import com.metube.player.data.network.readBytesCapped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@UnstableApi
object VideoLimitEngine {

    private val gson = Gson()
    private const val EXPORTS_INDEX = "studio_exports.json"
    private const val EXPORTS_AAD = "metube_studio_exports"
    private val exportsLock = Any()
    private val inUseCachePaths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val transcodeSemaphore = Semaphore(1)

    private val thumbHttpClient = SecureHttp.newBuilder(PolicyScope.IMAGE)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun getStudioDir(context: Context): File =
        File(context.applicationContext.filesDir, "metube_studio").apply { if (!exists()) mkdirs() }

    fun getExportsDir(context: Context): File =
        File(getStudioDir(context), "exports").apply { if (!exists()) mkdirs() }

    fun getCacheDir(context: Context): File =
        File(getStudioDir(context), "cache").apply { if (!exists()) mkdirs() }


    fun cleanupStaleTempFiles(context: Context, maxAgeMs: Long = 24L * 60L * 60L * 1000L) {
        if (StudioExportCoordinator.isRunning.value) return
        runCatching {
            val now = System.currentTimeMillis()
            val prefixes = listOf("studio_", "medley_", "ogg_", "trim_", "dsp_", "short_", "vlt_")
            context.applicationContext.cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && prefixes.any { f.name.startsWith(it) } &&
                    f.absolutePath !in inUseCachePaths &&
                    (now - f.lastModified() > maxAgeMs)
                ) {
                    f.delete()
                }
            }
            pruneOldCache(context, maxAgeMs = maxAgeMs)
        }
    }

    fun pruneOldCache(context: Context, maxAgeMs: Long = 24L * 60L * 60L * 1000L, maxBytes: Long = 500L * 1024L * 1024L) {
        runCatching {
            val dir = getCacheDir(context)
            val now = System.currentTimeMillis()
            val files = dir.listFiles()?.toMutableList() ?: return
            val it = files.iterator()
            while (it.hasNext()) {
                val f = it.next()
                if (f.absolutePath in inUseCachePaths) continue
                if (now - f.lastModified() > maxAgeMs) {
                    f.delete()
                    it.remove()
                }
            }
            var total = files.sumOf { it.length() }
            if (total > maxBytes) {
                files.sortBy { it.lastModified() }
                for (f in files) {
                    if (total <= maxBytes) break
                    if (f.absolutePath in inUseCachePaths) continue
                    val len = f.length()
                    if (f.delete()) total -= len
                }
            }
        }
    }

    @Volatile private var exportsIndexUnavailable = false

    fun loadExports(context: Context): List<StudioExportItem> = synchronized(exportsLock) {
        val f = File(getStudioDir(context), EXPORTS_INDEX)
        if (!f.exists()) {
            exportsIndexUnavailable = false
            return emptyList()
        }
        return runCatching {
            val raw = SafeAtomicFile.readBytes(f)
            when (val dec = LocalCrypto.decryptOrMigrateResult(raw, EXPORTS_AAD)) {
                is LocalCrypto.DecryptResult.Ok -> {
                    val type = object : TypeToken<List<StudioExportItem>>() {}.type
                    val list: List<StudioExportItem>? = runCatching {
                        gson.fromJson<List<StudioExportItem>>(dec.text, type)
                    }.getOrNull()
                    if (list == null) {
                        runCatching { f.renameTo(File(f.parentFile, "${EXPORTS_INDEX}.corrupt.${System.currentTimeMillis()}")) }
                        exportsIndexUnavailable = true
                        emptyList()
                    } else {
                        exportsIndexUnavailable = false
                        list.filter {
                            val target = File(it.filePath)
                            target.exists() && StudioSecurity.isPathInStudioSandbox(context, target)
                        }.sortedByDescending { it.createdAtMs }
                    }
                }
                is LocalCrypto.DecryptResult.Unavailable -> {
                    exportsIndexUnavailable = true
                    emptyList()
                }
                is LocalCrypto.DecryptResult.Failed -> {
                    runCatching { f.renameTo(File(f.parentFile, "${EXPORTS_INDEX}.corrupt.${System.currentTimeMillis()}")) }
                    exportsIndexUnavailable = true
                    emptyList()
                }
                is LocalCrypto.DecryptResult.Missing -> {
                    exportsIndexUnavailable = false
                    emptyList()
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveExports(context: Context, items: List<StudioExportItem>) = synchronized(exportsLock) {
        runCatching {
            val f = File(getStudioDir(context), EXPORTS_INDEX)
            var toSave = items
            if (exportsIndexUnavailable) {
                if (f.exists()) {
                    val raw = SafeAtomicFile.readBytes(f)
                    when (val dec = LocalCrypto.decryptOrMigrateResult(raw, EXPORTS_AAD)) {
                        is LocalCrypto.DecryptResult.Unavailable -> return@synchronized
                        is LocalCrypto.DecryptResult.Failed -> {
                            runCatching { f.renameTo(File(f.parentFile, "${EXPORTS_INDEX}.corrupt.${System.currentTimeMillis()}")) }
                            exportsIndexUnavailable = false
                            if (items.isEmpty()) return@synchronized
                        }
                        is LocalCrypto.DecryptResult.Missing -> exportsIndexUnavailable = false
                        is LocalCrypto.DecryptResult.Ok -> {
                            val type = object : TypeToken<List<StudioExportItem>>() {}.type
                            val recovered = runCatching { gson.fromJson<List<StudioExportItem>>(dec.text, type) }.getOrNull()
                            if (recovered != null) {
                                val validRecovered = recovered.filter {
                                    val target = File(it.filePath)
                                    target.exists() && StudioSecurity.isPathInStudioSandbox(context, target)
                                }
                                toSave = (items + validRecovered).distinctBy { it.id }.sortedByDescending { it.createdAtMs }
                                exportsIndexUnavailable = false
                            } else {
                                runCatching { f.renameTo(File(f.parentFile, "${EXPORTS_INDEX}.corrupt.${System.currentTimeMillis()}")) }
                                exportsIndexUnavailable = false
                                if (items.isEmpty()) return@synchronized
                            }
                        }
                    }
                } else {
                    exportsIndexUnavailable = false
                }
            }
            val encrypted = LocalCrypto.encrypt(gson.toJson(toSave), EXPORTS_AAD)
            if (SafeAtomicFile.writeBytes(f, encrypted)) {
                exportsIndexUnavailable = false
            }
        }
    }

    fun deleteExport(context: Context, item: StudioExportItem): List<StudioExportItem> {
        runCatching {
            val target = File(item.filePath)
            if (StudioSecurity.isPathInStudioSandbox(context, target)) {
                target.delete()
            }
        }
        val updated = loadExports(context).filterNot { it.id == item.id }
        saveExports(context, updated)
        return updated
    }


    private fun hasEncoderForMime(mime: String): Boolean {
        return runCatching {
            val list = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
        }.getOrDefault(false)
    }


    private fun isWebmContainer(file: File): Boolean {
        return runCatching {
            file.inputStream().use { ins ->
                val h = ByteArray(4)
                ins.read(h) == 4 &&
                    (h[0].toInt() and 0xFF) == 0x1A &&
                    (h[1].toInt() and 0xFF) == 0x45 &&
                    (h[2].toInt() and 0xFF) == 0xDF &&
                    (h[3].toInt() and 0xFF) == 0xA3
            }
        }.getOrDefault(false)
    }

    private fun hasVideoTrack(file: File): Boolean {
        val ext = android.media.MediaExtractor()
        return try {
            ext.setDataSource(file.absolutePath)
            (0 until ext.trackCount).any {
                ext.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        } catch (_: Exception) {
            false
        } finally {
            runCatching { ext.release() }
        }
    }



    fun buildCaptionBitmap(
        text: String,
        textSize: TextOverlaySize,
        textStyle: TextOverlayStyle
    ): Bitmap {
        val maxContentW = 590
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            this.textSize = textSize.pxOn720p
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            if (textStyle == TextOverlayStyle.SHADOW) {
                setShadowLayer(6f, 0f, 2f, Color.argb(230, 0, 0, 0))
            }
        }
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, tp, maxContentW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(2f, 1.05f)
            .build()
        var actualTextW = 0f
        for (i in 0 until layout.lineCount) {
            actualTextW = maxOf(actualTextW, layout.getLineWidth(i))
        }
        val padX = if (textStyle == TextOverlayStyle.DARK_PILL) 24 else 12
        val padY = if (textStyle == TextOverlayStyle.DARK_PILL) 14 else 10
        val bmpW = (actualTextW.toInt() + padX * 2).coerceIn(64, 660)
        val bmpH = (layout.height + padY * 2).coerceIn(32, 600)
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        if (textStyle == TextOverlayStyle.DARK_PILL) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(165, 15, 15, 15)
            }
            canvas.drawRoundRect(RectF(0f, 0f, bmpW.toFloat(), bmpH.toFloat()), 18f, 18f, bgPaint)
        }
        canvas.save()
        canvas.translate((bmpW - maxContentW) / 2f, padY.toFloat())
        layout.draw(canvas)
        canvas.restore()
        return bmp
    }

    fun wrapOverlayText(input: String, maxLineChars: Int = 24): String {
        if (input.length <= maxLineChars || input.contains('\n')) return input
        val words = input.split(Regex("\\s+"))
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        for (w in words) {
            if (current.isEmpty()) {
                current.append(w)
            } else if (current.length + 1 + w.length <= maxLineChars) {
                current.append(' ').append(w)
            } else {
                lines.add(current.toString())
                current = StringBuilder(w)
            }
        }
        if (current.isNotEmpty()) lines.add(current.toString())
        return lines.joinToString("\n")
    }


    fun buildSourceCacheKey(
        videoId: String,
        maxHeight: Int,
        preferredTrackId: String?,
        ext: String
    ): String {
        val cleanId = videoId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        val trackTag = preferredTrackId
            ?.let { "_" + StudioSecurity.sanitizeFileName(it, "tr", 12) }
            .orEmpty()
        return "${cleanId}_${maxHeight}${trackTag}.$ext"
    }

    fun sanitizeName(raw: String, fallback: String = "clip"): String =
        StudioSecurity.sanitizeFileName(raw, fallback = fallback, maxLen = 48)

    suspend fun resolveAndCacheSource(
        context: Context,
        videoId: String,
        maxHeight: Int,
        audioOnly: Boolean = false,
        preferredTrackId: String? = AudioFormatPicker.preferredTrackId,
        directVideoUrl: String? = null,
        directAudioUrl: String? = null,
        directUserAgent: String? = null,
        isWebmContainer: Boolean = false,
        onProgress: (Float) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val ext = when {
            audioOnly && isWebmContainer -> "mka"
            audioOnly -> "m4a"
            isWebmContainer -> "webm"
            else -> "mp4"
        }
        val cached = File(getCacheDir(context), buildSourceCacheKey(videoId, maxHeight, preferredTrackId, ext))
        inUseCachePaths.add(cached.absolutePath)
        try {
            if (cached.exists() && cached.length() > 8192L && DownloadManager.isValidMediaHeader(cached)) {
                onProgress(1f)
                return@withContext cached
            }
            require(StudioSecurity.hasEnoughStorage(getStudioDir(context))) { "Insufficient free storage (need at least 128 MB)" }
            val err = DownloadManager.downloadToSandboxFile(
                context = context,
                videoId = videoId,
                maxHeight = maxHeight,
                audioOnly = audioOnly,
                destFile = cached,
                preferredTrackId = preferredTrackId,
                directVideoUrl = directVideoUrl,
                directAudioUrl = directAudioUrl,
                directUserAgent = directUserAgent,
                directIsWebm = isWebmContainer,
                onProgress = onProgress
            )
            if (err != null || !cached.exists()) {
                throw IllegalStateException(err ?: "Could not prepare source media")
            }
            cached
        } finally {
            inUseCachePaths.remove(cached.absolutePath)
        }
    }


    /**
     * Fast path: fetches ONLY the [startMs..endMs] byte range from YouTube's progressive URLs
     * via MediaExtractor HTTP range requests and remuxes directly (zero re-encoding, zero full-video download).
     * Returns null if the stream/device doesn't support direct HTTP seeking so caller can fall back.
     */
    data class PartialClipResult(val success: Boolean, val trimOffsetMs: Long = 0L)

    suspend fun tryFastPartialClipFromNetwork(
        context: Context,
        videoId: String,
        maxHeight: Int,
        audioOnly: Boolean,
        startMs: Long,
        endMs: Long,
        outFile: File,
        preferredTrackId: String? = AudioFormatPicker.preferredTrackId,
        directVideoUrl: String? = null,
        directVideoMime: String? = null,
        directAudioUrl: String? = null,
        directAudioMime: String? = null,
        directUserAgent: String? = null,
        onProgress: (Float) -> Unit
    ): PartialClipResult = withContext(Dispatchers.IO) {
        val resolved = if (directAudioUrl != null && (audioOnly || directVideoUrl != null)) {
            null
        } else {
            runCatching {
                VideoStreamResolver.resolve(
                    videoId = videoId,
                    preferredMaxHeight = maxHeight,
                    preferHls = false,
                    forceFresh = !preferredTrackId.isNullOrBlank(),
                    allowDash = false,
                    preferredTrackId = preferredTrackId
                )
            }.getOrNull() as? ResolvedVideoStream.MergedProgressive
        }
        if (resolved == null && directAudioUrl == null) {
            return@withContext PartialClipResult(false)
        }

        val vUrl = directVideoUrl ?: resolved?.selectedQuality?.videoUrl
        val vMime = directVideoMime ?: resolved?.selectedQuality?.mimeType ?: ""
        val aUrl = directAudioUrl ?: (if (audioOnly) resolved?.audioUrl else (resolved?.downloadAudioUrl ?: resolved?.audioUrl))
            ?: return@withContext PartialClipResult(false)
        val aMime = directAudioMime ?: (if (audioOnly) resolved?.audioMime else (resolved?.downloadAudioMime ?: resolved?.audioMime)) ?: ""
        val ua = directUserAgent ?: resolved?.userAgent ?: return@withContext PartialClipResult(false)

        val videoIsWebm = vMime.contains("webm", ignoreCase = true)
        val audioIsWebm = aMime.contains("webm", ignoreCase = true) || aMime.contains("opus", ignoreCase = true)
        if (!audioOnly && (vUrl == null || videoIsWebm != audioIsWebm)) {
            return@withContext PartialClipResult(false)
        }
        val useWebmMuxer = if (audioOnly) audioIsWebm else videoIsWebm

        runCatching {
            if (!audioOnly && vUrl != null) UrlPolicy.verifyOrThrow(vUrl, PolicyScope.STREAM)
            UrlPolicy.verifyOrThrow(aUrl, PolicyScope.STREAM)
        }.onFailure { return@withContext PartialClipResult(false) }

        if (!StudioSecurity.hasEnoughStorage(getCacheDir(context))) return@withContext PartialClipResult(false)

        val refreshBundle: (Boolean) -> String? = { isVideo ->
            kotlinx.coroutines.runBlocking {
                val fresh = VideoStreamResolver.resolveStudioBundle(videoId, forceFresh = true)
                if (isVideo) {
                    fresh?.qualities?.firstOrNull { it.height == maxHeight }?.videoUrl
                        ?: fresh?.qualities?.firstOrNull { it.height <= maxHeight }?.videoUrl
                } else {
                    fresh?.pickAudioStream(preferredTrackId, preferOpus = audioIsWebm, preferAac = !audioIsWebm)?.url
                }
            }
        }

        val vDs = if (audioOnly || vUrl == null) null else OkHttpMediaDataSource(vUrl, ua) { refreshBundle(true) }
        val aDs = OkHttpMediaDataSource(aUrl, ua) { refreshBundle(false) }
        val vExt = if (vDs != null) android.media.MediaExtractor() else null
        val aExt = android.media.MediaExtractor()

        try {
            onProgress(0.12f)
            val clipSpanMs = (endMs - startMs).coerceAtLeast(1000L)
            val timeoutMs = (45_000L + clipSpanMs * 2L).coerceAtMost(300_000L)
            val offsetMs = withTimeout(timeoutMs) {
                if (vExt != null && vDs != null) vExt.setDataSource(vDs)
                aExt.setDataSource(aDs)
                ensureActive()
                remuxRangeInternal(
                    vExt = vExt,
                    aExt = aExt,
                    outFile = outFile,
                    startMs = startMs,
                    endMs = endMs,
                    useWebm = useWebmMuxer,
                    onProgress = { p -> onProgress(0.15f + p * 0.85f) }
                )
            }
            if (offsetMs >= 0L && outFile.exists() && outFile.length() > 4096L) {
                PartialClipResult(true, offsetMs)
            } else {
                outFile.delete()
                PartialClipResult(false)
            }
        } catch (ce: CancellationException) {
            outFile.delete()
            throw ce
        } catch (_: Throwable) {
            outFile.delete()
            PartialClipResult(false)
        } finally {
            runCatching { vExt?.release() }
            runCatching { aExt.release() }
            runCatching { vDs?.close() }
            runCatching { aDs.close() }
        }
    }

    /**
     * Fast zero-reencode local remux of [startMs..endMs] for MP4 or M4A files.
     */
    suspend fun tryFastLocalRemux(
        sourceFile: File,
        outFile: File,
        startMs: Long,
        endMs: Long,
        audioOnly: Boolean,
        onProgress: (Float) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (!sourceFile.extension.equals("mp4", true) && !sourceFile.extension.equals("m4a", true)) {
            return@withContext false
        }
        val vExt = if (audioOnly) null else android.media.MediaExtractor()
        val aExt = android.media.MediaExtractor()
        try {
            if (vExt != null) vExt.setDataSource(sourceFile.absolutePath)
            aExt.setDataSource(sourceFile.absolutePath)
            val offsetMs = remuxRangeInternal(
                vExt = vExt,
                aExt = aExt,
                outFile = outFile,
                startMs = startMs,
                endMs = endMs,
                onProgress = onProgress
            )
            offsetMs >= 0L && outFile.exists() && outFile.length() > 4096L
        } catch (ce: CancellationException) {
            outFile.delete()
            throw ce
        } catch (_: Throwable) {
            outFile.delete()
            false
        } finally {
            runCatching { vExt?.release() }
            runCatching { aExt.release() }
        }
    }

    private suspend fun remuxRangeInternal(
        vExt: android.media.MediaExtractor?,
        aExt: android.media.MediaExtractor,
        outFile: File,
        startMs: Long,
        endMs: Long,
        useWebm: Boolean = false,
        onProgress: (Float) -> Unit
    ): Long {
        val vIdx = if (vExt != null) {
            (0 until vExt.trackCount).firstOrNull {
                vExt.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return -1L
        } else -1

        val aIdx = (0 until aExt.trackCount).firstOrNull {
            aExt.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: return -1L

        val startUs = startMs.coerceAtLeast(0L) * 1000L
        val endUs = (endMs.coerceAtLeast(startMs + 500L) + 500L) * 1000L

        if (vExt != null) {
            vExt.selectTrack(vIdx)
            vExt.seekTo(startUs, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }
        aExt.selectTrack(aIdx)
        val anchorUs = if (vExt != null && vExt.sampleTime >= 0L) min(startUs, vExt.sampleTime) else startUs
        aExt.seekTo(anchorUs, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

        val vFmt = if (vExt != null) vExt.getTrackFormat(vIdx) else null
        val aFmt = aExt.getTrackFormat(aIdx)
        val vMax = if (vFmt != null && vFmt.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) vFmt.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        val aMax = if (aFmt.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) aFmt.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        val buf = java.nio.ByteBuffer.allocate(maxOf(4 * 1024 * 1024, min(vMax, 16 * 1024 * 1024), min(aMax, 4 * 1024 * 1024)))
        val info = android.media.MediaCodec.BufferInfo()

        var hasV = vExt != null && vExt.sampleTime >= 0L && vExt.sampleTime <= endUs
        if (vExt != null && !hasV) return -1L
        var hasA = aExt.sampleTime >= 0L && aExt.sampleTime <= endUs
        if (!hasA && !hasV) return -1L

        var muxer: android.media.MediaMuxer? = null
        try {
            muxer = android.media.MediaMuxer(outFile.absolutePath, if (useWebm) android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outV = if (vFmt != null) muxer.addTrack(vFmt) else -1
            val outA = muxer.addTrack(aFmt)
            muxer.start()
            val baseUs = when {
                hasV && hasA && vExt != null -> min(vExt.sampleTime, aExt.sampleTime)
                hasV && vExt != null -> vExt.sampleTime
                hasA -> aExt.sampleTime
                else -> startUs
            }
            val spanUs = (endUs - baseUs).coerceAtLeast(1_000_000L)
            var lastReported = 0f

            while (hasV || hasA) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val writeV = hasV && vExt != null && (!hasA || vExt.sampleTime <= aExt.sampleTime)
                if (writeV && vExt != null) {
                    val sz = vExt.readSampleData(buf, 0)
                    val pts = vExt.sampleTime
                    if (sz < 0 || pts > endUs) {
                        hasV = false
                    } else {
                        info.offset = 0
                        info.size = sz
                        info.presentationTimeUs = (pts - baseUs).coerceAtLeast(0L)
                        info.flags = vExt.sampleFlags
                        muxer.writeSampleData(outV, buf, info)
                        val p = ((pts - baseUs).toFloat() / spanUs).coerceIn(0f, 0.99f)
                        if (p - lastReported >= 0.05f) {
                            lastReported = p
                            onProgress(p)
                        }
                        hasV = vExt.advance()
                    }
                } else {
                    val sz = aExt.readSampleData(buf, 0)
                    val pts = aExt.sampleTime
                    if (sz < 0 || pts > endUs) {
                        hasA = false
                    } else {
                        info.offset = 0
                        info.size = sz
                        info.presentationTimeUs = (pts - baseUs).coerceAtLeast(0L)
                        info.flags = aExt.sampleFlags
                        muxer.writeSampleData(outA, buf, info)
                        if (!hasV) {
                            val p = ((pts - baseUs).toFloat() / spanUs).coerceIn(0f, 0.99f)
                            if (p - lastReported >= 0.05f) {
                                lastReported = p
                                onProgress(p)
                            }
                        }
                        hasA = aExt.advance()
                    }
                }
            }
            muxer.stop()
            onProgress(1f)
            return ((startUs - baseUs).coerceAtLeast(0L)) / 1000L
        } finally {
            runCatching { muxer?.release() }
        }
    }

    suspend fun trimAndExport(
        context: Context,
        sourceFile: File,
        title: String,
        sourceVideoId: String?,
        startMs: Long,
        endMs: Long,
        format: ExportFormat,
        cutMode: CutMode = CutMode.EXACT,
        targetBitrateBps: Int? = null,
        onProgress: (Float) -> Unit
    ): StudioExportItem {
        val safeEnd = max(startMs + 500L, min(endMs, startMs + StudioLimits.MAX_CLIP_DURATION_MS))
        val base = sanitizeName(title)
        val outFile = File(getExportsDir(context), "${base}_${System.currentTimeMillis()}.${format.extension}")

        when (format) {
            ExportFormat.GIF -> {
                require(hasVideoTrack(sourceFile)) { "GIF export requires a video file" }
                renderGif(sourceFile, outFile, startMs, safeEnd, onProgress)
            }
            ExportFormat.WAV -> {
                val srcDur = probeDurationMs(sourceFile)
                val isFullSpan = startMs <= 40L && srcDur > 0L && kotlin.math.abs(safeEnd - srcDur) <= 250L
                if (isFullSpan) {
                    withContext(Dispatchers.IO) {
                        AudioStudioProcessor.streamToWav(sourceFile, outFile)
                        onProgress(1f)
                    }
                } else {
                    val tempM4a = File(getCacheDir(context), "tmp_trim_${System.currentTimeMillis()}.m4a")
                    try {
                        runMedia3Transform(
                            context = context,
                            sourceFile = sourceFile,
                            outFile = tempM4a,
                            startMs = startMs,
                            endMs = safeEnd,
                            removeVideo = true,
                            removeAudio = false,
                            videoEffects = emptyList(),
                            videoMime = null,
                            audioMime = MimeTypes.AUDIO_AAC,
                            targetBitrateBps = null,
                            onProgress = { onProgress(it * 0.7f) }
                        )
                        withContext(Dispatchers.IO) {
                            AudioStudioProcessor.streamToWav(tempM4a, outFile)
                            onProgress(1f)
                        }
                    } finally {
                        tempM4a.delete()
                    }
                }
            }
            ExportFormat.OGG, ExportFormat.OPUS -> {
                // 1. Lossless direct Opus packet remux if source already has Opus (zero AAC hop!)
                val directRemuxOk = withContext(Dispatchers.IO) {
                    AudioStudioProcessor.remuxOpusTrackToOgg(sourceFile, outFile, startMs, safeEnd)
                }
                if (directRemuxOk) {
                    onProgress(1f)
                } else {
                    // 2. Single-hop AAC -> PCM -> Opus/Ogg (API 26+ via OggOpusPageWriter / MediaMuxer)
                    require(AudioStudioProcessor.hasOpusEncoder()) { "Opus encoding is not supported on this device — use M4A Audio instead" }
                    val tempClip = File(getCacheDir(context), "tmp_ogg_${System.currentTimeMillis()}.m4a")
                    try {
                        val remuxed = tryFastLocalRemux(sourceFile, tempClip, startMs, safeEnd, audioOnly = true) { onProgress(it * 0.4f) }
                        val decodeInput = if (remuxed) tempClip else {
                            runMedia3Transform(
                                context = context,
                                sourceFile = sourceFile,
                                outFile = tempClip,
                                startMs = startMs,
                                endMs = safeEnd,
                                removeVideo = true,
                                removeAudio = false,
                                videoEffects = emptyList(),
                                videoMime = null,
                                audioMime = MimeTypes.AUDIO_AAC,
                                targetBitrateBps = null,
                                onProgress = { onProgress(it * 0.5f) }
                            )
                            tempClip
                        }
                        val ok = withContext(Dispatchers.IO) {
                            val res = AudioStudioProcessor.streamToOggOpus(decodeInput, outFile)
                            onProgress(1f)
                            res
                        }
                        if (!ok) throw IllegalStateException("Could not encode OGG/Opus audio")
                    } finally {
                        tempClip.delete()
                    }
                }
            }
            ExportFormat.M4A -> {
                val fastOk = tryFastLocalRemux(sourceFile, outFile, startMs, safeEnd, audioOnly = true, onProgress = onProgress)
                if (!fastOk) {
                    runMedia3Transform(
                        context = context,
                        sourceFile = sourceFile,
                        outFile = outFile,
                        startMs = startMs,
                        endMs = safeEnd,
                        removeVideo = true,
                        removeAudio = false,
                        videoEffects = emptyList(),
                        videoMime = null,
                        audioMime = MimeTypes.AUDIO_AAC,
                        targetBitrateBps = null,
                        onProgress = onProgress
                    )
                }
            }
            ExportFormat.WEBM -> {
                if (isWebmContainer(sourceFile)) {
                    val vExt = android.media.MediaExtractor()
                    val aExt = android.media.MediaExtractor()
                    val remuxOk = try {
                        vExt.setDataSource(sourceFile.absolutePath)
                        aExt.setDataSource(sourceFile.absolutePath)
                        remuxRangeInternal(
                            vExt = vExt,
                            aExt = aExt,
                            outFile = outFile,
                            startMs = startMs,
                            endMs = safeEnd,
                            useWebm = true,
                            onProgress = onProgress
                        ) >= 0L
                    } catch (_: Exception) {
                        false
                    } finally {
                        runCatching { vExt.release() }
                        runCatching { aExt.release() }
                    }
                    if (!remuxOk) {
                        outFile.delete()
                        throw IllegalStateException("WebM trim failed for this stream")
                    }
                } else {
                    // Android Media3 DefaultMuxer outputs MPEG-4; convert to MP4 container cleanly instead of failing muxer init
                    val mp4Out = File(outFile.parentFile, outFile.nameWithoutExtension + ".mp4")
                    runMedia3Transform(
                        context = context,
                        sourceFile = sourceFile,
                        outFile = mp4Out,
                        startMs = startMs,
                        endMs = safeEnd,
                        removeVideo = false,
                        removeAudio = false,
                        videoEffects = emptyList(),
                        videoMime = MimeTypes.VIDEO_H264,
                        audioMime = MimeTypes.AUDIO_AAC,
                        targetBitrateBps = null,
                        onProgress = onProgress
                    )
                    val item = StudioExportItem(
                        id = UUID.randomUUID().toString(),
                        title = "${title.ifBlank { "Clip" }} (MP4 fallback)",
                        filePath = mp4Out.absolutePath,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        sizeBytes = mp4Out.length(),
                        durationMs = safeEnd - startMs,
                        createdAtMs = System.currentTimeMillis(),
                        sourceVideoId = sourceVideoId
                    )
                    saveExports(context, listOf(item) + loadExports(context))
                    return item
                }
            }
            ExportFormat.MP4 -> {
                val fastOk = if (cutMode == CutMode.FAST && StudioSecurity.sniffContainer(sourceFile) == ContainerType.MP4) {
                    tryFastLocalRemux(sourceFile, outFile, startMs, safeEnd, audioOnly = false, onProgress = onProgress)
                } else false
                if (!fastOk) {
                    try {
                        runMedia3Transform(
                            context = context,
                            sourceFile = sourceFile,
                            outFile = outFile,
                            startMs = startMs,
                            endMs = safeEnd,
                            removeVideo = false,
                            removeAudio = false,
                            videoEffects = emptyList(),
                            videoMime = MimeTypes.VIDEO_H264,
                            audioMime = MimeTypes.AUDIO_AAC,
                            targetBitrateBps = targetBitrateBps,
                            trimOptimization = true,
                            onProgress = onProgress
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // Fallback to full transcode if trim optimization fails on this GOP/codec
                        outFile.delete()
                        runMedia3Transform(
                            context = context,
                            sourceFile = sourceFile,
                            outFile = outFile,
                            startMs = startMs,
                            endMs = safeEnd,
                            removeVideo = false,
                            removeAudio = false,
                            videoEffects = emptyList(),
                            videoMime = MimeTypes.VIDEO_H264,
                            audioMime = MimeTypes.AUDIO_AAC,
                            targetBitrateBps = targetBitrateBps,
                            trimOptimization = false,
                            onProgress = onProgress
                        )
                    }
                }
            }
        }

        val item = StudioExportItem(
            id = UUID.randomUUID().toString(),
            title = "${title.ifBlank { "Clip" }} (${format.label})",
            filePath = outFile.absolutePath,
            extension = format.extension,
            mimeType = format.mimeType,
            sizeBytes = outFile.length(),
            durationMs = probeDurationMs(outFile).takeIf { it > 0L } ?: (safeEnd - startMs),
            createdAtMs = System.currentTimeMillis(),
            sourceVideoId = sourceVideoId
        )
        val updated = listOf(item) + loadExports(context)
        saveExports(context, updated)
        return item
    }

    suspend fun createVerticalShort(
        context: Context,
        sourceFile: File,
        title: String,
        sourceVideoId: String?,
        startMs: Long,
        endMs: Long,
        layoutMode: ShortsLayoutMode,
        overlayText: String,
        textPosition: TextOverlayPosition,
        textSize: TextOverlaySize = TextOverlaySize.COMPACT,
        textStyle: TextOverlayStyle = TextOverlayStyle.SHADOW,
        onProgress: (Float) -> Unit
    ): StudioExportItem {
        val safeEnd = max(startMs + 500L, min(endMs, startMs + 180_000L))
        val base = sanitizeName(title, "short")
        val outFile = File(getExportsDir(context), "${base}_short9x16_${System.currentTimeMillis()}.mp4")

        val effects = mutableListOf<Effect>()
        val presentation = when (layoutMode) {
            ShortsLayoutMode.CROP_FILL -> Presentation.createForWidthAndHeight(720, 1280, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)
            ShortsLayoutMode.FIT_LETTERBOX -> Presentation.createForWidthAndHeight(720, 1280, Presentation.LAYOUT_SCALE_TO_FIT)
        }
        effects.add(presentation)

        val cleanText = StudioSecurity.sanitizeOverlayText(overlayText)
        if (cleanText.isNotEmpty()) {
            val bmp = buildCaptionBitmap(cleanText, textSize, textStyle)
            val overlaySettings = OverlaySettings.Builder()
                .setBackgroundFrameAnchor(0f, textPosition.bgAnchorY)
                .setOverlayFrameAnchor(0f, textPosition.overlayAnchorY)
                .build()
            val bmpOverlay = BitmapOverlay.createStaticBitmapOverlay(bmp, overlaySettings)
            effects.add(OverlayEffect(ImmutableList.of(bmpOverlay)))
        }

        runMedia3Transform(
            context = context,
            sourceFile = sourceFile,
            outFile = outFile,
            startMs = startMs,
            endMs = safeEnd,
            removeVideo = false,
            removeAudio = false,
            videoEffects = effects,
            videoMime = MimeTypes.VIDEO_H264,
            audioMime = MimeTypes.AUDIO_AAC,
            targetBitrateBps = null,
            onProgress = onProgress
        )

        val item = StudioExportItem(
            id = UUID.randomUUID().toString(),
            title = "${title.ifBlank { "Short" }} (9:16)",
            filePath = outFile.absolutePath,
            extension = "mp4",
            mimeType = "video/mp4",
            sizeBytes = outFile.length(),
            durationMs = probeDurationMs(outFile).takeIf { it > 0L } ?: (safeEnd - startMs),
            createdAtMs = System.currentTimeMillis(),
            sourceVideoId = sourceVideoId
        )
        saveExports(context, listOf(item) + loadExports(context))
        return item
    }

    suspend fun compressVideo(
        context: Context,
        sourceFile: File,
        title: String,
        preset: CompressPreset,
        onProgress: (Float) -> Unit
    ): StudioExportItem {
        require(hasVideoTrack(sourceFile)) { "Selected file is audio-only; use Convert Format or Master Audio instead" }
        val base = sanitizeName(title, "compressed")
        val outFile = File(getExportsDir(context), "${base}_${preset.maxHeight}p_${System.currentTimeMillis()}.mp4")
        val effects = listOf<Effect>(Presentation.createForHeight(preset.maxHeight))
        runMedia3Transform(
            context = context,
            sourceFile = sourceFile,
            outFile = outFile,
            startMs = 0L,
            endMs = Long.MAX_VALUE,
            removeVideo = false,
            removeAudio = false,
            videoEffects = effects,
            videoMime = MimeTypes.VIDEO_H264,
            audioMime = MimeTypes.AUDIO_AAC,
            targetBitrateBps = preset.targetBitrateBps,
            onProgress = onProgress
        )
        val item = StudioExportItem(
            id = UUID.randomUUID().toString(),
            title = "$title (${preset.label})",
            filePath = outFile.absolutePath,
            extension = "mp4",
            mimeType = "video/mp4",
            sizeBytes = outFile.length(),
            durationMs = probeDurationMs(outFile),
            createdAtMs = System.currentTimeMillis()
        )
        saveExports(context, listOf(item) + loadExports(context))
        return item
    }

    suspend fun convertFormat(
        context: Context,
        sourceFile: File,
        title: String,
        targetFormat: ExportFormat,
        onProgress: (Float) -> Unit
    ): StudioExportItem {
        val probed = probeDurationMs(sourceFile)
        val endMs = if (targetFormat == ExportFormat.GIF) {
            probed.coerceAtLeast(1000L)
        } else if (probed > 1000L) {
            probed
        } else {
            StudioLimits.MAX_CLIP_DURATION_MS
        }
        return trimAndExport(
            context = context,
            sourceFile = sourceFile,
            title = title,
            sourceVideoId = null,
            startMs = 0L,
            endMs = endMs,
            format = targetFormat,
            onProgress = onProgress
        )
    }

    suspend fun createMedley(
        context: Context,
        sourceFiles: List<File>,
        title: String,
        audioOnly: Boolean,
        onProgress: (Float) -> Unit
    ): StudioExportItem {
        require(sourceFiles.size >= 2) { "Select at least 2 clips or tracks for a medley" }
        val effectiveAudioOnly = audioOnly || sourceFiles.any { !hasVideoTrack(it) }
        val ext = if (effectiveAudioOnly) "m4a" else "mp4"
        val mime = if (effectiveAudioOnly) "audio/mp4" else "video/mp4"
        val base = sanitizeName(title, "medley")
        val outFile = File(getExportsDir(context), "${base}_medley_${System.currentTimeMillis()}.$ext")

        val editedItems = sourceFiles.map { f ->
            val mi = MediaItem.fromUri(Uri.fromFile(f))
            EditedMediaItem.Builder(mi)
                .setRemoveVideo(effectiveAudioOnly)
                .build()
        }
        val sequence = EditedMediaItemSequence(editedItems)
        val composition = Composition.Builder(listOf(sequence)).build()

        runCompositionTransform(
            context = context,
            composition = composition,
            outFile = outFile,
            videoMime = if (effectiveAudioOnly) null else MimeTypes.VIDEO_H264,
            audioMime = MimeTypes.AUDIO_AAC,
            targetBitrateBps = null,
            onProgress = onProgress
        )

        val item = StudioExportItem(
            id = UUID.randomUUID().toString(),
            title = "$title (Medley · ${sourceFiles.size} clips)",
            filePath = outFile.absolutePath,
            extension = ext,
            mimeType = mime,
            sizeBytes = outFile.length(),
            durationMs = probeDurationMs(outFile),
            createdAtMs = System.currentTimeMillis()
        )
        saveExports(context, listOf(item) + loadExports(context))
        return item
    }

    suspend fun downloadThumbnail(
        context: Context,
        videoId: String,
        title: String
    ): StudioExportItem = withContext(Dispatchers.IO) {
        val cleanId = videoId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        val candidates = listOf(
            "https://i.ytimg.com/vi/$cleanId/maxresdefault.jpg",
            "https://i.ytimg.com/vi/$cleanId/sddefault.jpg",
            "https://i.ytimg.com/vi/$cleanId/hqdefault.jpg"
        )
        var imageBytes: ByteArray? = null
        for (url in candidates) {
            val req = Request.Builder().url(url).get().build()
            val bytes = runCatching {
                thumbHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val len = resp.body?.contentLength() ?: -1L
                    if (len > StudioSecurity.MAX_THUMBNAIL_BYTES) return@use null
                    val raw = resp.readBytesCapped(StudioSecurity.MAX_THUMBNAIL_BYTES.toLong())
                    if (raw.size in 4097..StudioSecurity.MAX_THUMBNAIL_BYTES && StudioSecurity.isValidJpegBytes(raw)) raw else null
                }
            }.getOrNull()
            if (bytes != null) {
                imageBytes = bytes
                break
            }
        }
        require(imageBytes != null) { "Could not fetch thumbnail for this video" }
        val outFile = File(getExportsDir(context), "${sanitizeName(title, cleanId)}_thumb_${System.currentTimeMillis()}.jpg")
        outFile.writeBytes(imageBytes)

        val item = StudioExportItem(
            id = UUID.randomUUID().toString(),
            title = "${title.ifBlank { cleanId }} (Thumbnail)",
            filePath = outFile.absolutePath,
            extension = "jpg",
            mimeType = "image/jpeg",
            sizeBytes = outFile.length(),
            durationMs = 0L,
            createdAtMs = System.currentTimeMillis(),
            sourceVideoId = videoId
        )
        saveExports(context, listOf(item) + loadExports(context))
        item
    }

    suspend fun packageZip(
        context: Context,
        files: List<File>,
        zipTitle: String
    ): StudioExportItem = withContext(Dispatchers.IO) {
        require(files.isNotEmpty()) { "No completed files to zip" }
        val outFile = File(getExportsDir(context), "${sanitizeName(zipTitle, "bulk_bundle")}_${System.currentTimeMillis()}.zip")
        val usedNames = mutableSetOf<String>()
        try {
        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            val buf = ByteArray(32 * 1024)
            var totalWritten = 0L
            for (f in files) {
                if (!f.exists() || !StudioSecurity.isPathInStudioOrDownloads(context, f)) continue
                val baseSafe = StudioSecurity.sanitizeZipEntryName(f.nameWithoutExtension, "item")
                val extSafe = StudioSecurity.sanitizeFileName(f.extension.ifBlank { "bin" }, "bin", 10)
                var entryName = "$baseSafe.$extSafe"
                var n = 1
                while (!usedNames.add(entryName)) {
                    entryName = "${baseSafe}_$n.$extSafe"
                    n++
                }
                zos.putNextEntry(ZipEntry(entryName))
                FileInputStream(f).use { fis ->
                    var r: Int
                    while (fis.read(buf).also { r = it } != -1) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        totalWritten += r
                        if (totalWritten > StudioSecurity.MAX_EXPORT_BYTES) {
                            throw IllegalStateException("Archive exceeds 2 GB safety cap")
                        }
                        zos.write(buf, 0, r)
                    }
                }
                zos.closeEntry()
            }
        }
        } catch (e: Exception) {
            outFile.delete()
            throw e
        }
        val item = StudioExportItem(
            id = UUID.randomUUID().toString(),
            title = "$zipTitle (${files.size} files ZIP)",
            filePath = outFile.absolutePath,
            extension = "zip",
            mimeType = "application/zip",
            sizeBytes = outFile.length(),
            durationMs = 0L,
            createdAtMs = System.currentTimeMillis()
        )
        saveExports(context, listOf(item) + loadExports(context))
        item
    }


    suspend fun replaceVideoAudioTrack(
        videoFile: File,
        cleanAudioFile: File,
        outFile: File
    ): Boolean = withContext(Dispatchers.IO) {
        val vExt = android.media.MediaExtractor()
        val aExt = android.media.MediaExtractor()
        var muxer: android.media.MediaMuxer? = null
        try {
            vExt.setDataSource(videoFile.absolutePath)
            aExt.setDataSource(cleanAudioFile.absolutePath)
            val vIdx = (0 until vExt.trackCount).firstOrNull {
                vExt.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return@withContext false
            val aIdx = (0 until aExt.trackCount).firstOrNull {
                aExt.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return@withContext false
            vExt.selectTrack(vIdx)
            aExt.selectTrack(aIdx)

            val vFmt = vExt.getTrackFormat(vIdx)
            val aFmt = aExt.getTrackFormat(aIdx)
            val vMax = if (vFmt.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) vFmt.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val aMax = if (aFmt.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) aFmt.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val buf = java.nio.ByteBuffer.allocate(maxOf(4 * 1024 * 1024, min(vMax, 16 * 1024 * 1024), min(aMax, 4 * 1024 * 1024)))
            val info = android.media.MediaCodec.BufferInfo()

            muxer = android.media.MediaMuxer(outFile.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outV = muxer.addTrack(vFmt)
            val outA = muxer.addTrack(aFmt)
            muxer.start()

            var hasV = vExt.sampleTime >= 0L
            var hasA = aExt.sampleTime >= 0L
            while (hasV || hasA) {
                val writeV = !hasA || (hasV && vExt.sampleTime <= aExt.sampleTime)
                if (writeV) {
                    val sz = vExt.readSampleData(buf, 0)
                    if (sz < 0) hasV = false else {
                        info.offset = 0; info.size = sz
                        info.presentationTimeUs = vExt.sampleTime
                        info.flags = vExt.sampleFlags
                        muxer.writeSampleData(outV, buf, info)
                        hasV = vExt.advance()
                    }
                } else {
                    val sz = aExt.readSampleData(buf, 0)
                    if (sz < 0) hasA = false else {
                        info.offset = 0; info.size = sz
                        info.presentationTimeUs = aExt.sampleTime
                        info.flags = aExt.sampleFlags
                        muxer.writeSampleData(outA, buf, info)
                        hasA = aExt.advance()
                    }
                }
            }
            muxer.stop()
            true
        } catch (_: Exception) {
            outFile.delete()
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { vExt.release() }
            runCatching { aExt.release() }
        }
    }

    suspend fun registerProcessedAudioExport(
        context: Context,
        outFile: File,
        title: String,
        mimeType: String = "audio/mp4",
        extension: String = "m4a"
    ): StudioExportItem = withContext(Dispatchers.IO) {
        val item = StudioExportItem(
            id = UUID.randomUUID().toString(),
            title = title,
            filePath = outFile.absolutePath,
            extension = extension,
            mimeType = mimeType,
            sizeBytes = outFile.length(),
            durationMs = probeDurationMs(outFile),
            createdAtMs = System.currentTimeMillis()
        )
        saveExports(context, listOf(item) + loadExports(context))
        item
    }

    suspend fun exportToSafUri(context: Context, sourceFile: File, destinationUri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            if (!StudioSecurity.isTrustedSafDestination(destinationUri)) return@withContext false
            if (!sourceFile.exists() || !StudioSecurity.isPathInStudioSandbox(context, sourceFile)) return@withContext false
            if (!StudioSecurity.isValidStudioArtifactHeader(sourceFile, allowZip = true)) return@withContext false
            if (sourceFile.length() > StudioSecurity.MAX_EXPORT_BYTES) return@withContext false

            val pfd = context.contentResolver.openFileDescriptor(destinationUri, "wt") ?: return@withContext false
            try {
                pfd.use { fd ->
                    FileInputStream(sourceFile).use { input ->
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
                            if (written != sourceFile.length()) {
                                throw IllegalStateException("Export byte count mismatch")
                            }
                        }
                    }
                }
                true
            } catch (_: Exception) {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, destinationUri) }
                false
            }
        }

    fun probeDurationMs(file: File): Long {
        if (file.extension.equals("jpg", true) || file.extension.equals("zip", true) || file.extension.equals("gif", true)) {
            return 0L
        }
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { mmr.release() }
        }
    }

    private suspend fun renderGif(
        sourceFile: File,
        outFile: File,
        startMs: Long,
        endMs: Long,
        onProgress: (Float) -> Unit
    ) = withContext(Dispatchers.IO) {
        val clipMs = (endMs - startMs).coerceIn(500L, 20_000L) // cap GIF length at 20s
        val fps = 10
        val totalFrames = max(5, ((clipMs / 1000.0) * fps).roundToInt())
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(sourceFile.absolutePath)
            val first = mmr.getFrameAtTime(startMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: throw IllegalStateException("Could not decode video frames for GIF")
            if (first.width <= 0 || first.height <= 0) {
                first.recycle()
                throw IllegalStateException("Decoded GIF reference frame has invalid dimensions")
            }
            val targetW = 360
            val rawH = ((first.height.toFloat() / first.width.toFloat()) * targetW).roundToInt().coerceIn(120, 640)
            val targetH = (rawH / 2) * 2
            first.recycle()

            var addedFrames = 0
            FileOutputStream(outFile).use { fos ->
                val encoder = AnimatedGifEncoder(delayMs = 1000 / fps)
                if (!encoder.start(fos, targetW, targetH)) {
                    throw IllegalStateException("GIF encoder init failed")
                }
                val spanMs = (clipMs - 40L).coerceAtLeast(100L)
                for (i in 0 until totalFrames) {
                    ensureActive()
                    val tUs = (startMs + (i * spanMs / max(1, totalFrames - 1))) * 1000L
                    val rawFrame = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        mmr.getScaledFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST, targetW, targetH)
                    } else null)
                        ?: mmr.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: mmr.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    if (rawFrame != null) {
                        val swFrame = if (rawFrame.config != android.graphics.Bitmap.Config.ARGB_8888) {
                            rawFrame.copy(android.graphics.Bitmap.Config.ARGB_8888, false) ?: rawFrame
                        } else {
                            rawFrame
                        }
                        if (encoder.addFrame(swFrame)) {
                            addedFrames++
                        }
                        if (swFrame !== rawFrame) swFrame.recycle()
                        rawFrame.recycle()
                    }
                    onProgress((i + 1).toFloat() / totalFrames)
                }
                encoder.finish()
            }
            if (addedFrames < 2) {
                throw IllegalStateException("GIF decoding produced too few frames ($addedFrames)")
            }
        } catch (ce: CancellationException) {
            outFile.delete()
            throw ce
        } catch (e: Exception) {
            outFile.delete()
            throw e
        } finally {
            runCatching { mmr.release() }
        }
    }

    private suspend fun runMedia3Transform(
        context: Context,
        sourceFile: File,
        outFile: File,
        startMs: Long,
        endMs: Long,
        removeVideo: Boolean,
        removeAudio: Boolean,
        videoEffects: List<Effect>,
        videoMime: String?,
        audioMime: String?,
        targetBitrateBps: Int?,
        trimOptimization: Boolean = true,
        onProgress: (Float) -> Unit
    ) {
        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.fromFile(sourceFile))
        if (startMs > 0L || endMs < Long.MAX_VALUE) {
            val clipBuilder = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs)
            if (endMs < Long.MAX_VALUE) clipBuilder.setEndPositionMs(endMs)
            mediaItemBuilder.setClippingConfiguration(clipBuilder.build())
        }
        val edited = EditedMediaItem.Builder(mediaItemBuilder.build())
            .setRemoveVideo(removeVideo)
            .setRemoveAudio(removeAudio)
            .apply {
                if (videoEffects.isNotEmpty()) {
                    setEffects(Effects(emptyList(), videoEffects))
                }
            }
            .build()
        val composition = Composition.Builder(listOf(EditedMediaItemSequence(edited))).build()
        runCompositionTransform(
            context = context,
            composition = composition,
            outFile = outFile,
            videoMime = videoMime,
            audioMime = audioMime,
            targetBitrateBps = targetBitrateBps,
            trimOptimization = trimOptimization,
            onProgress = onProgress
        )
    }

    private suspend fun runCompositionTransform(
        context: Context,
        composition: Composition,
        outFile: File,
        videoMime: String?,
        audioMime: String?,
        targetBitrateBps: Int?,
        trimOptimization: Boolean = true,
        onProgress: (Float) -> Unit
    ) = transcodeSemaphore.withPermit {
        withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<Unit> { cont ->
            val builder = Transformer.Builder(context.applicationContext)
                .experimentalSetTrimOptimizationEnabled(trimOptimization)
            if (videoMime != null) builder.setVideoMimeType(videoMime)
            if (audioMime != null) builder.setAudioMimeType(audioMime)
            if (targetBitrateBps != null) {
                val enc = DefaultEncoderFactory.Builder(context.applicationContext)
                    .setEnableFallback(true)
                    .setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder().setBitrate(targetBitrateBps).build()
                    )
                    .build()
                builder.setEncoderFactory(enc)
            }
            val progressHolder = androidx.media3.transformer.ProgressHolder()
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            var pollRunnable: Runnable? = null

            builder.addListener(object : Transformer.Listener {
                override fun onCompleted(comp: Composition, exportResult: ExportResult) {
                    pollRunnable?.let { handler.removeCallbacks(it) }
                    onProgress(1f)
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onError(comp: Composition, exportResult: ExportResult, exportException: ExportException) {
                    pollRunnable?.let { handler.removeCallbacks(it) }
                    outFile.delete()
                    if (cont.isActive) cont.resumeWithException(exportException)
                }
            })

            val transformer = builder.build()
            pollRunnable = object : Runnable {
                override fun run() {
                    val state = transformer.getProgress(progressHolder)
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress((progressHolder.progress / 100f).coerceIn(0.02f, 0.99f))
                    }
                    if (cont.isActive) handler.postDelayed(this, 250L)
                }
            }

            try {
                transformer.start(composition, outFile.absolutePath)
                handler.postDelayed(pollRunnable, 200L)
            } catch (t: Throwable) {
                pollRunnable.let { handler.removeCallbacks(it) }
                outFile.delete()
                if (cont.isActive) cont.resumeWithException(t)
            }

            cont.invokeOnCancellation {
                handler.post {
                    pollRunnable.let { handler.removeCallbacks(it) }
                    runCatching { transformer.cancel() }
                    outFile.delete()
                }
            }
        }
        }
    }
}
