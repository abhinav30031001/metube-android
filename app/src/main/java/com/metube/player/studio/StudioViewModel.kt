package com.metube.player.studio

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import com.metube.player.data.network.SecureHttp
import com.metube.player.player.YoutubeDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.metube.player.data.local.DownloadManager
import com.metube.player.data.model.ResolvedVideoStream
import com.metube.player.data.model.StudioBundle
import com.metube.player.data.model.VideoItem
import com.metube.player.data.model.VideoQualityOption
import com.metube.player.data.network.PlayabilityClassifier
import com.metube.player.data.network.AudioFormatPicker
import com.metube.player.data.network.AudioTrackOption
import com.metube.player.data.network.PolicyScope
import com.metube.player.data.network.UrlPolicy
import com.metube.player.data.network.VideoStreamResolver
import com.metube.player.player.VideoPlayerManager
import com.metube.player.data.network.YouTubeVideoExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

data class StudioUiState(
    val activeMode: StudioMode = StudioMode.TRIM_CLIP,
    val urlInput: String = "",
    val loadedVideo: VideoItem? = null,
    val previewStreamUrl: String? = null,
    val durationMs: Long = 0L,
    val startMs: Long = 0L,
    val endMs: Long = 30_000L,
    val zoomFactor: Float = 1f,
    val exportFormat: ExportFormat = ExportFormat.MP4,
    val exportQuality: ExportQuality = ExportQuality.Q_1080P,
    val availableQualities: List<ExportQuality> = listOf(ExportQuality.Q_1080P, ExportQuality.Q_720P, ExportQuality.Q_480P, ExportQuality.Q_360P),
    val availableVideoOptions: List<VideoQualityOption> = emptyList(),
    val selectedVideoOption: VideoQualityOption? = null,
    val availableFormats: List<ExportFormat> = listOf(ExportFormat.MP4, ExportFormat.M4A, ExportFormat.OGG, ExportFormat.OPUS, ExportFormat.WAV, ExportFormat.GIF),
    val cutMode: CutMode = CutMode.EXACT,
    val needsTranscodeForMp4: Boolean = false,
    val isLiveOrBlocked: Boolean = false,
    val storyboardSpec: String? = null,
    val availableAudioTracks: List<AudioTrackOption> = emptyList(),
    val selectedAudioTrackId: String? = null,

    // 9:16 Short
    val shortsLayout: ShortsLayoutMode = ShortsLayoutMode.CROP_FILL,
    val shortsText: String = "",
    val shortsTextPosition: TextOverlayPosition = TextOverlayPosition.BOTTOM,
    val shortsTextSize: TextOverlaySize = TextOverlaySize.COMPACT,
    val shortsTextStyle: TextOverlayStyle = TextOverlayStyle.SHADOW,

    // Bulk Playlist & CSV
    val bulkInput: String = "",
    val bulkFormat: ExportFormat = ExportFormat.MP4,
    val bulkQuality: ExportQuality = ExportQuality.Q_1080P,
    val bulkQueue: List<BulkQueueItem> = emptyList(),
    val isBulkRunning: Boolean = false,

    // Creator Tools
    val selectedToolFilePath: String? = null,
    val selectedToolFileName: String = "No file selected",
    val compressPreset: CompressPreset = CompressPreset.BALANCED_480P,
    val convertFormat: ExportFormat = ExportFormat.MP4,
    val medleyPaths: List<String> = emptyList(),
    val medleyAudioOnly: Boolean = false,
    val spectrumStats: SpectrumStats? = null,
    val eqLowDb: Float = 0f,
    val eqMidDb: Float = 0f,
    val eqHighDb: Float = 0f,
    val aiYoutubeUrl: String = "",
    val aiAnalysis: AiMusicAnalysisResult? = null,

    // Progress & Exports
    val isBusy: Boolean = false,
    val busyLabel: String = "",
    val busyProgress: Float = 0f,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val exports: List<StudioExportItem> = emptyList(),
    val vaultItems: List<StudioExportItem> = emptyList(),
    val isVaultUnlocked: Boolean = false
)

@UnstableApi
class StudioViewModel(application: Application) : AndroidViewModel(application) {

    private val appCtx = application.applicationContext
    private val _state = MutableStateFlow(StudioUiState())
    val state = _state.asStateFlow()

    private var _previewPlayer: ExoPlayer? = null
    private val previewHttpClient by lazy { SecureHttp.newBuilder(PolicyScope.STREAM).build() }
    private var activeJob: Job? = null
    private var bulkJob: Job? = null
    private var loadJob: Job? = null
    private var bulkLoadJob: Job? = null
    private var previewSeekJob: Job? = null
    private var activeBundle: StudioBundle? = null
    private var previewFallbackAttempted = false
    private val vaultOpInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val cancelCallback: () -> Unit = { cancelActiveTask() }

    init {
        StudioExportService.onCancelRequested = cancelCallback
        refreshExports()
        viewModelScope.launch {
            StudioVaultManager.isUnlocked.collect { unlocked ->
                _state.update { it.copy(isVaultUnlocked = unlocked) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            VideoLimitEngine.cleanupStaleTempFiles(appCtx)
        }
    }

    fun getOrCreatePreviewPlayer(): ExoPlayer {
        return _previewPlayer ?: ExoPlayer.Builder(appCtx).build().also { _previewPlayer = it }
    }

    override fun onCleared() {
        if (StudioExportService.onCancelRequested === cancelCallback) {
            StudioExportService.onCancelRequested = null
        }
        loadJob?.cancel()
        bulkLoadJob?.cancel()
        previewSeekJob?.cancel()
        // Intentionally do NOT cancel activeJob/bulkJob here: StudioExportCoordinator
        // owns them so foreground-service exports survive ViewModel clearing.
        runCatching { _previewPlayer?.release() }
        _previewPlayer = null
        super.onCleared()
    }

    fun refreshExports() {
        viewModelScope.launch(Dispatchers.IO) {
            val list = VideoLimitEngine.loadExports(appCtx)
            val vault = StudioVaultManager.loadVaultItems(appCtx)
            _state.update { s ->
                val defaultPath = s.selectedToolFilePath ?: list.firstOrNull()?.filePath
                val defaultName = if (s.selectedToolFilePath != null) s.selectedToolFileName else (list.firstOrNull()?.title ?: "No file selected")
                s.copy(
                    exports = list,
                    vaultItems = vault,
                    selectedToolFilePath = defaultPath,
                    selectedToolFileName = defaultName
                )
            }
        }
    }

    fun setMode(mode: StudioMode) {
        _state.update { it.copy(activeMode = mode, errorMessage = null) }
    }

    fun updateUrlInput(url: String) {
        _state.update { it.copy(urlInput = url, errorMessage = null) }
    }


    fun cancelActiveTask() {
        activeJob?.cancel()
        activeJob = null
        bulkJob?.cancel()
        bulkJob = null
        StudioExportCoordinator.cancelAll(appCtx)
        _state.update {
            it.copy(
                isBusy = false,
                isBulkRunning = false,
                busyLabel = "",
                busyProgress = 0f,
                statusMessage = "Stopped safely"
            )
        }
    }

    fun clearMessages() {
        _state.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    fun loadFromPlayerSeed(video: VideoItem) {
        val playerTrackId = VideoPlayerManager.selectedAudioTrackId.value
            ?: VideoPlayerManager.selectedAudioTrackLabel.value.takeIf { it.isNotBlank() && it != "Original" }
        _state.update {
            it.copy(
                activeMode = StudioMode.TRIM_CLIP,
                urlInput = "https://youtu.be/${video.id}",
                selectedAudioTrackId = playerTrackId,
                errorMessage = null
            )
        }
        loadVideoById(video.id, initialItem = video)
    }

    fun selectAudioTrack(trackId: String?) {
        _state.update { it.copy(selectedAudioTrackId = trackId) }
        val lang = trackId?.substringBefore('.')?.takeIf { it.isNotBlank() }
        runCatching {
            _previewPlayer?.let { p ->
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setPreferredAudioLanguage(lang)
                    .build()
            }
        }
    }

    fun loadVideoFromUrl() {
        val raw = _state.value.urlInput.trim()
        if (raw.isEmpty()) {
            _state.update { it.copy(errorMessage = "Paste a YouTube video, Shorts, or live link first") }
            return
        }
        val vid = YouTubeVideoExtractor.extractVideoIdFromUrl(raw)
            ?: if (raw.matches(Regex("^[A-Za-z0-9_-]{11}$"))) raw else null
        if (vid == null) {
            _state.update { it.copy(errorMessage = "Could not find a valid YouTube video ID in that URL") }
            return
        }
        _state.update { it.copy(selectedAudioTrackId = null) }
        loadVideoById(vid, initialItem = null)
    }

    private fun loadVideoById(videoId: String, initialItem: VideoItem?) {
        loadJob?.cancel()
        previewSeekJob?.cancel()
        previewFallbackAttempted = false
        loadJob = viewModelScope.launch {
            withContext(Dispatchers.Main) {
                _previewPlayer?.apply {
                    stop()
                    clearMediaItems()
                }
            }
            _state.update {
                it.copy(
                    isBusy = true,
                    busyLabel = "Resolving metadata & formats…",
                    busyProgress = 0.25f,
                    isLiveOrBlocked = false,
                    errorMessage = null,
                    statusMessage = null
                )
            }
            try {
                val (bundle, details) = coroutineScope {
                    val b = async { VideoStreamResolver.resolveStudioBundle(videoId) }
                    val d = async { runCatching { YouTubeVideoExtractor.fetchVideoDetails(videoId) }.getOrNull() }
                    b.await() to d.await()
                }
                if (bundle == null) {
                    _state.update {
                        it.copy(isBusy = false, busyProgress = 0f, errorMessage = "Could not resolve video streams")
                    }
                    return@launch
                }
                activeBundle = bundle
                val meta = bundle.meta
                if (meta.isLive || meta.isPrivate || bundle.qualities.isEmpty()) {
                    val reason = when {
                        meta.isLive -> "Live streams cannot be clipped in Studio until the broadcast ends."
                        meta.isPrivate -> "This video is private and cannot be clipped."
                        bundle.qualities.isEmpty() && bundle.hlsUrl != null -> "This video has no downloadable streams for clipping"
                        !meta.playabilityStatus.equals("OK", true) -> meta.playabilityReason?.takeIf { it.isNotBlank() } ?: when (PlayabilityClassifier.classify(meta.playabilityStatus, meta.playabilityReason.orEmpty())) {
                            PlayabilityClassifier.Kind.VIDEO_SPECIFIC -> "This video is age-restricted, members-only, or unavailable"
                            PlayabilityClassifier.Kind.BOT_CHECK -> "YouTube temporarily requested verification; try again shortly"
                            PlayabilityClassifier.Kind.TIER_WIDE -> "Video cannot be played (${meta.playabilityStatus})"
                        }
                        else -> "This video has no downloadable streams for clipping"
                    }
                    _state.update {
                        it.copy(
                            isBusy = false,
                            busyProgress = 0f,
                            isLiveOrBlocked = true,
                            errorMessage = reason
                        )
                    }
                    return@launch
                }

                val realTitle = meta.title.ifBlank {
                    initialItem?.title?.takeIf { it.isNotBlank() && !it.startsWith("YouTube Video (") }
                        ?: details?.channelName?.takeIf { it.isNotBlank() }?.let { "$it ($videoId)" }
                        ?: "YouTube Video ($videoId)"
                }
                val realDurSec = meta.durationSeconds.takeIf { it > 0 } ?: initialItem?.durationSeconds ?: 0
                val item = (initialItem ?: VideoItem(
                    id = videoId,
                    title = realTitle,
                    channelName = meta.channelName.ifBlank { details?.channelName ?: "YouTube" },
                    channelId = meta.channelId.ifBlank { details?.channelId ?: "" },
                    durationSeconds = realDurSec,
                    thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                )).copy(title = realTitle, durationSeconds = realDurSec)

                val durMs = if (realDurSec > 0) realDurSec * 1000L else 180_000L
                val initialEnd = min(durMs, 30_000L)

                val tracks = bundle.audioTracks
                val currentWanted = _state.value.selectedAudioTrackId
                val matchedTrackId = if (!currentWanted.isNullOrBlank() && tracks.isNotEmpty()) {
                    val wantedLang = currentWanted.substringBefore('.').lowercase()
                    tracks.firstOrNull { it.id == currentWanted }?.id
                        ?: tracks.firstOrNull { it.id.substringBefore('.').lowercase() == wantedLang }?.id
                        ?: tracks.firstOrNull { it.displayName.contains(currentWanted, ignoreCase = true) }?.id
                        ?: currentWanted
                } else {
                    tracks.firstOrNull { it.isDefault }?.id ?: currentWanted
                }

                // Prefer H.264 option per height by default so MP4 exports use fast copy when available
                val allOptions = bundle.qualities
                val distinctOptions = allOptions.distinctBy { "${it.height}_${it.fps}_${it.codec}" }
                // Prefer H.264 for MP4 export even over higher-fps VP9 at the same height
                val defaultOpt = distinctOptions.filter { it.height <= 1080 && it.codec == "H.264" }
                    .maxWithOrNull(compareBy<VideoQualityOption> { it.height }.thenBy { it.fps })
                    ?: distinctOptions.firstOrNull { it.height == 1080 }
                    ?: distinctOptions.firstOrNull()

                val detectedQualities = if (distinctOptions.isNotEmpty()) {
                    ExportQuality.entries.filter { q ->
                        distinctOptions.any { kotlin.math.abs(it.height - q.maxHeight) <= 40 }
                    }.ifEmpty { listOf(ExportQuality.Q_720P, ExportQuality.Q_480P, ExportQuality.Q_360P) }
                } else {
                    listOf(ExportQuality.Q_720P, ExportQuality.Q_480P, ExportQuality.Q_360P)
                }

                val detectedFormats = ExportFormat.entries.filter { fmt ->
                    fmt != ExportFormat.WEBM || StudioFormatMatrix.isWebmValidFor(defaultOpt, bundle.audioFormats)
                }
                val safeFmt = if (_state.value.exportFormat in detectedFormats) _state.value.exportFormat else ExportFormat.MP4

                // Prepare preview player with explicit User-Agent DefaultHttpDataSource
                val hlsPreview = bundle.hlsUrl?.takeIf { UrlPolicy.isAllowed(it, PolicyScope.STREAM) }
                val progPreviewQual = distinctOptions.firstOrNull { it.height <= 720 } ?: distinctOptions.lastOrNull()
                val progPreviewAudio = bundle.pickAudioStream(matchedTrackId, preferOpus = false, preferAac = true)

                withContext(Dispatchers.Main) {
                    val p = getOrCreatePreviewPlayer()
                    p.stop()
                    p.clearMediaItems()
                    val lang = matchedTrackId?.substringBefore('.')?.takeIf { it.isNotBlank() }
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setPreferredAudioLanguage(lang)
                        .build()
                    val dsFactory = YoutubeDataSource.Factory(previewHttpClient, bundle.userAgent, "studio_preview")
                    when {
                        hlsPreview != null -> {
                            val hlsSrc = androidx.media3.exoplayer.hls.HlsMediaSource.Factory(dsFactory)
                                .createMediaSource(MediaItem.fromUri(hlsPreview))
                            p.setMediaSource(hlsSrc, 0L)
                            p.prepare()
                        }
                        progPreviewQual != null && progPreviewAudio != null &&
                            UrlPolicy.isAllowed(progPreviewQual.videoUrl, PolicyScope.STREAM) &&
                            UrlPolicy.isAllowed(progPreviewAudio.url, PolicyScope.STREAM) -> {
                            val vSrc = ProgressiveMediaSource.Factory(dsFactory).createMediaSource(MediaItem.fromUri(progPreviewQual.videoUrl))
                            val aSrc = ProgressiveMediaSource.Factory(dsFactory).createMediaSource(MediaItem.fromUri(progPreviewAudio.url))
                            p.setMediaSource(MergingMediaSource(vSrc, aSrc), 0L)
                            p.prepare()
                        }
                    }
                    p.playWhenReady = false
                }

                _state.update {
                    it.copy(
                        loadedVideo = item,
                        previewStreamUrl = hlsPreview ?: progPreviewQual?.videoUrl,
                        availableQualities = detectedQualities,
                        availableVideoOptions = distinctOptions,
                        selectedVideoOption = defaultOpt,
                        availableFormats = detectedFormats,
                        exportFormat = safeFmt,
                        needsTranscodeForMp4 = StudioFormatMatrix.needsTranscodeForMp4(defaultOpt),
                        storyboardSpec = bundle.storyboardSpec,
                        availableAudioTracks = tracks,
                        selectedAudioTrackId = matchedTrackId,
                        durationMs = durMs,
                        startMs = 0L,
                        endMs = initialEnd,
                        zoomFactor = 1f,
                        isBusy = false,
                        busyProgress = 0f,
                        statusMessage = "Loaded: ${item.title}"
                    )
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                _state.update {
                    it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Failed to load video"))
                }
            }
        }
    }

    fun syncDurationFromPlayer(playerDurationMs: Long) {
        if (playerDurationMs <= 1000L) return
        _state.update { s ->
            if (s.durationMs == playerDurationMs) s
            else {
                val cappedEnd = min(s.endMs.coerceAtLeast(5000L), playerDurationMs)
                val cappedStart = min(s.startMs, max(0L, cappedEnd - 500L))
                s.copy(durationMs = playerDurationMs, startMs = cappedStart, endMs = cappedEnd)
            }
        }
    }

    fun updateTrimRange(newStartMs: Long, newEndMs: Long, immediate: Boolean = false) {
        val prev = _state.value
        val dur = prev.durationMs.coerceAtLeast(1000L)
        val s = newStartMs.coerceIn(0L, dur - 500L)
        val maxEnd = min(dur, s + StudioLimits.MAX_CLIP_DURATION_MS)
        val e = newEndMs.coerceIn(s + 500L, maxEnd)
        val startChanged = kotlin.math.abs(s - prev.startMs) > 50L
        val endChanged = kotlin.math.abs(e - prev.endMs) > 50L
        _state.update { it.copy(startMs = s, endMs = e) }
        val seekTarget = when {
            startChanged -> s
            endChanged && _previewPlayer?.isPlaying == false -> (e - 1500L).coerceAtLeast(s)
            else -> null
        }
        if (seekTarget != null) {
            previewSeekJob?.cancel()
            if (immediate) {
                runCatching { _previewPlayer?.seekTo(seekTarget) }
            } else {
                previewSeekJob = viewModelScope.launch {
                    kotlinx.coroutines.delay(180L)
                    runCatching { _previewPlayer?.seekTo(seekTarget) }
                }
            }
        }
    }

    fun seekPreviewToStart() {
        previewSeekJob?.cancel()
        val s = _state.value.startMs
        runCatching { _previewPlayer?.seekTo(s) }
    }


    fun selectFullVideoRange() {
        val dur = _state.value.durationMs.coerceAtLeast(1000L)
        val cappedEnd = min(dur, StudioLimits.MAX_CLIP_DURATION_MS)
        updateTrimRange(0L, cappedEnd, immediate = true)
    }

    fun setZoomFactor(zoom: Float) {
        _state.update { it.copy(zoomFactor = zoom) }
    }


    fun setCutMode(mode: CutMode) {
        _state.update { it.copy(cutMode = mode) }
    }

    fun selectVideoOption(option: VideoQualityOption) {
        val bundle = activeBundle
        val audioFormats = bundle?.audioFormats.orEmpty()
        val formats = ExportFormat.entries.filter { fmt ->
            fmt != ExportFormat.WEBM || StudioFormatMatrix.isWebmValidFor(option, audioFormats)
        }
        _state.update { s ->
            val safeFmt = if (s.exportFormat in formats) s.exportFormat else ExportFormat.MP4
            s.copy(
                selectedVideoOption = option,
                availableFormats = formats,
                exportFormat = safeFmt,
                needsTranscodeForMp4 = StudioFormatMatrix.needsTranscodeForMp4(option)
            )
        }
    }

    fun onPreviewPlayerError() {
        val bundle = activeBundle ?: return
        if (previewFallbackAttempted) {
            _state.update { it.copy(statusMessage = "Preview unavailable; timeline & export still work") }
            return
        }
        previewFallbackAttempted = true
        val progQual = bundle.qualities.firstOrNull { it.height <= 720 } ?: bundle.qualities.lastOrNull()
        val progAudio = bundle.pickAudioStream(_state.value.selectedAudioTrackId, preferOpus = false, preferAac = true)
        if (progQual != null && progAudio != null &&
            UrlPolicy.isAllowed(progQual.videoUrl, PolicyScope.STREAM) &&
            UrlPolicy.isAllowed(progAudio.url, PolicyScope.STREAM)
        ) {
            viewModelScope.launch(Dispatchers.Main) {
                runCatching {
                    val p = getOrCreatePreviewPlayer()
                    val dsFactory = YoutubeDataSource.Factory(previewHttpClient, bundle.userAgent, "studio_preview")
                    val vSrc = ProgressiveMediaSource.Factory(dsFactory).createMediaSource(MediaItem.fromUri(progQual.videoUrl))
                    val aSrc = ProgressiveMediaSource.Factory(dsFactory).createMediaSource(MediaItem.fromUri(progAudio.url))
                    p.stop()
                    p.clearMediaItems()
                    p.setMediaSource(MergingMediaSource(vSrc, aSrc), _state.value.startMs)
                    p.prepare()
                    p.playWhenReady = false
                }
            }
        }
    }

    fun setExportFormat(format: ExportFormat) {
        _state.update { s ->
            val opt = if (format == ExportFormat.WEBM) {
                s.availableVideoOptions.firstOrNull { it.mimeType.contains("webm", true) && it.height == s.selectedVideoOption?.height }
                    ?: s.availableVideoOptions.firstOrNull { it.mimeType.contains("webm", true) }
                    ?: s.selectedVideoOption
            } else if (format == ExportFormat.MP4) {
                val h = s.selectedVideoOption?.height ?: 1080
                s.availableVideoOptions.firstOrNull { it.height == h && it.codec == "H.264" } ?: s.selectedVideoOption
            } else s.selectedVideoOption
            s.copy(exportFormat = format, selectedVideoOption = opt, needsTranscodeForMp4 = StudioFormatMatrix.needsTranscodeForMp4(opt))
        }
    }

    fun setExportQuality(quality: ExportQuality) {
        _state.update { it.copy(exportQuality = quality) }
    }

    fun exportTrimmedClip() {
        val s = _state.value
        val video = s.loadedVideo ?: run {
            _state.update { it.copy(errorMessage = "Load a YouTube video first") }
            return
        }
        if (s.isLiveOrBlocked) {
            _state.update { it.copy(errorMessage = "Live or restricted videos cannot be clipped") }
            return
        }
        val clipDur = (s.endMs - s.startMs).coerceAtLeast(500L)
        val useFg = StudioExportCoordinator.shouldUseForegroundService(
            clipDurMs = clipDur,
            needsTranscode = s.needsTranscodeForMp4 || s.exportFormat == ExportFormat.GIF,
            maxHeight = s.selectedVideoOption?.height ?: s.exportQuality.maxHeight,
            isBulk = false
        )
        _state.update { it.copy(isBusy = true, busyLabel = "Resolving stream…", busyProgress = 0.05f, errorMessage = null, statusMessage = null) }
        activeJob = StudioExportCoordinator.launchExport(appCtx, useFg, "Exporting ${s.exportFormat.label}…") {
            try {
                val bundle = activeBundle ?: VideoStreamResolver.resolveStudioBundle(video.id)
                val chosenVideoOpt = when (s.exportFormat) {
                    ExportFormat.GIF -> StudioFormatMatrix.pickGifSource(s.availableVideoOptions) ?: s.selectedVideoOption
                    else -> s.selectedVideoOption
                }
                val targetHeight = chosenVideoOpt?.height ?: s.exportQuality.maxHeight
                val preferOpus = s.exportFormat == ExportFormat.OGG || s.exportFormat == ExportFormat.OPUS ||
                    (chosenVideoOpt?.mimeType?.contains("webm", true) == true && !s.exportFormat.isAudioOnly)
                val preferAac = s.exportFormat == ExportFormat.M4A ||
                    (chosenVideoOpt?.mimeType?.contains("mp4", true) == true && !s.exportFormat.isAudioOnly)
                val chosenAudio = bundle?.pickAudioStream(
                    targetTrackId = s.selectedAudioTrackId,
                    preferOpus = preferOpus,
                    preferAac = preferAac
                )
                val targetBitrate = chosenVideoOpt?.let { StudioFormatMatrix.targetBitrateFor(it.height, it.averageBitrate) }

                // Reuse offline download ONLY when no alternate track is chosen and format/quality matches
                val existingLocal = if (s.selectedAudioTrackId == null && s.exportFormat == ExportFormat.MP4 && targetHeight <= 1080) {
                    DownloadManager.downloadedVideos.value
                        .firstOrNull { it.id == video.id }
                        ?.localFilePath
                        ?.let { File(it) }
                        ?.takeIf { it.exists() && it.length() > 8192L }
                } else null
                if (existingLocal != null) {
                    _state.update { it.copy(busyLabel = "Cutting offline video…", busyProgress = 0.25f) }
                    val exported = VideoLimitEngine.trimAndExport(
                        context = appCtx,
                        sourceFile = existingLocal,
                        title = video.title,
                        sourceVideoId = video.id,
                        startMs = s.startMs,
                        endMs = s.endMs,
                        format = s.exportFormat,
                        cutMode = s.cutMode,
                        targetBitrateBps = targetBitrate
                    ) { p -> _state.update { it.copy(busyProgress = 0.25f + p * 0.75f) } }
                    refreshExports()
                    _state.update {
                        it.copy(
                            isBusy = false, busyProgress = 0f,
                            selectedToolFilePath = exported.filePath,
                            selectedToolFileName = exported.title,
                            statusMessage = "Saved ${exported.title} (${formatSize(exported.sizeBytes)})"
                        )
                    }
                    return@launchExport
                }

                val partialExt = if (s.exportFormat.isAudioOnly) {
                    if (chosenAudio?.mimeType?.contains("webm", true) == true) "mka" else "m4a"
                } else {
                    if (chosenVideoOpt?.mimeType?.contains("webm", true) == true) "webm" else "mp4"
                }
                val tempPartial = File(
                    VideoLimitEngine.getCacheDir(appCtx),
                    "partial_${video.id}_${s.startMs}_${s.endMs}.$partialExt"
                )
                val partialRes = VideoLimitEngine.tryFastPartialClipFromNetwork(
                    context = appCtx,
                    videoId = video.id,
                    maxHeight = targetHeight,
                    audioOnly = s.exportFormat.isAudioOnly,
                    startMs = s.startMs,
                    endMs = s.endMs,
                    outFile = tempPartial,
                    preferredTrackId = s.selectedAudioTrackId,
                    directVideoUrl = chosenVideoOpt?.videoUrl,
                    directVideoMime = chosenVideoOpt?.mimeType,
                    directAudioUrl = chosenAudio?.url,
                    directAudioMime = chosenAudio?.mimeType,
                    directUserAgent = bundle?.userAgent
                ) { p ->
                    _state.update { it.copy(busyLabel = "Fetching range ${(p * 100).toInt()}%…", busyProgress = p * 0.45f) }
                }

                val exported = if (partialRes.success) {
                    try {
                        val off = partialRes.trimOffsetMs
                        val container = StudioSecurity.sniffContainer(tempPartial)
                        val alreadyMatches = off <= 40L &&
                            kotlin.math.abs(VideoLimitEngine.probeDurationMs(tempPartial) - clipDur) <= 300L &&
                            ((s.exportFormat == ExportFormat.M4A && container == ContainerType.MP4) ||
                             (s.exportFormat == ExportFormat.WEBM && container == ContainerType.WEBM) ||
                             (s.exportFormat == ExportFormat.MP4 && container == ContainerType.MP4 && s.cutMode == CutMode.FAST))
                        if (alreadyMatches) {
                            _state.update { it.copy(busyLabel = "Saving…", busyProgress = 0.9f) }
                            val finalFile = File(
                                VideoLimitEngine.getExportsDir(appCtx),
                                "${VideoLimitEngine.sanitizeName(video.title)}_${System.currentTimeMillis()}.${s.exportFormat.extension}"
                            )
                            tempPartial.copyTo(finalFile, overwrite = true)
                            val item = StudioExportItem(
                                id = UUID.randomUUID().toString(),
                                title = "${video.title.ifBlank { "Clip" }} (${s.exportFormat.label})",
                                filePath = finalFile.absolutePath,
                                extension = s.exportFormat.extension,
                                mimeType = s.exportFormat.mimeType,
                                sizeBytes = finalFile.length(),
                                durationMs = VideoLimitEngine.probeDurationMs(finalFile).takeIf { it > 0L } ?: clipDur,
                                createdAtMs = System.currentTimeMillis(),
                                sourceVideoId = video.id
                            )
                            VideoLimitEngine.saveExports(appCtx, listOf(item) + VideoLimitEngine.loadExports(appCtx))
                            item
                        } else {
                            _state.update {
                                it.copy(
                                    busyLabel = if (s.cutMode == CutMode.FAST) "Cutting…" else "Encoding ${s.exportFormat.label}…",
                                    busyProgress = 0.50f
                                )
                            }
                            VideoLimitEngine.trimAndExport(
                                context = appCtx,
                                sourceFile = tempPartial,
                                title = video.title,
                                sourceVideoId = video.id,
                                startMs = off,
                                endMs = off + clipDur,
                                format = s.exportFormat,
                                cutMode = s.cutMode,
                                targetBitrateBps = targetBitrate
                            ) { p ->
                                _state.update { it.copy(busyProgress = 0.45f + p * 0.55f) }
                            }
                        }
                    } finally {
                        tempPartial.delete()
                    }
                } else {
                    val srcFile = VideoLimitEngine.resolveAndCacheSource(
                        context = appCtx,
                        videoId = video.id,
                        maxHeight = targetHeight,
                        audioOnly = s.exportFormat.isAudioOnly,
                        preferredTrackId = s.selectedAudioTrackId,
                        directVideoUrl = chosenVideoOpt?.videoUrl,
                        directAudioUrl = chosenAudio?.url,
                        directUserAgent = bundle?.userAgent,
                        isWebmContainer = preferOpus
                    ) { p ->
                        _state.update { it.copy(busyLabel = "Downloading source ${(p * 100).toInt()}%…", busyProgress = p * 0.5f) }
                    }
                    _state.update { it.copy(busyLabel = "Encoding ${s.exportFormat.label}…", busyProgress = 0.55f) }
                    VideoLimitEngine.trimAndExport(
                        context = appCtx,
                        sourceFile = srcFile,
                        title = video.title,
                        sourceVideoId = video.id,
                        startMs = s.startMs,
                        endMs = s.endMs,
                        format = s.exportFormat,
                        cutMode = s.cutMode,
                        targetBitrateBps = targetBitrate
                    ) { p ->
                        _state.update { it.copy(busyProgress = 0.5f + p * 0.5f) }
                    }
                }
                refreshExports()
                _state.update {
                    it.copy(
                        isBusy = false,
                        busyProgress = 0f,
                        selectedToolFilePath = exported.filePath,
                        selectedToolFileName = exported.title,
                        statusMessage = "Saved ${exported.title} (${formatSize(exported.sizeBytes)})"
                    )
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Export failed")) }
            }
        }
    }

    fun downloadThumbnail() {
        val video = _state.value.loadedVideo ?: run {
            _state.update { it.copy(errorMessage = "Load a YouTube video first") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, busyLabel = "Downloading HD thumbnail…", busyProgress = 0.5f, errorMessage = null) }
            try {
                val item = VideoLimitEngine.downloadThumbnail(appCtx, video.id, video.title)
                refreshExports()
                _state.update {
                    it.copy(
                        isBusy = false,
                        busyProgress = 0f,
                        statusMessage = "Thumbnail saved (${formatSize(item.sizeBytes)})"
                    )
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Thumbnail download failed")) }
            }
        }
    }

    // ---- 9:16 Vertical Short ----
    fun setShortsLayout(layout: ShortsLayoutMode) {
        _state.update { it.copy(shortsLayout = layout) }
    }

    fun setShortsText(text: String) {
        _state.update { it.copy(shortsText = text) }
    }

    fun setShortsTextPosition(pos: TextOverlayPosition) {
        _state.update { it.copy(shortsTextPosition = pos) }
    }

    fun setShortsTextSize(size: TextOverlaySize) {
        _state.update { it.copy(shortsTextSize = size) }
    }

    fun setShortsTextStyle(style: TextOverlayStyle) {
        _state.update { it.copy(shortsTextStyle = style) }
    }

    fun createVerticalShort() {
        val s = _state.value
        val video = s.loadedVideo ?: run {
            _state.update { it.copy(errorMessage = "Load a video in Trim & Clip first") }
            return
        }
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            AudioFormatPicker.preferredTrackId = s.selectedAudioTrackId
            if (!s.selectedAudioTrackId.isNullOrBlank()) VideoStreamResolver.clearVideoMemory(video.id)
            _state.update { it.copy(isBusy = true, busyLabel = "Preparing video for Short…", busyProgress = 0.05f, errorMessage = null) }
            try {
                val clipDur = (s.endMs - s.startMs).coerceIn(500L, 180_000L)
                val tempPartial = File(VideoLimitEngine.getCacheDir(appCtx), "partial_short_${video.id}_${s.startMs}.mp4")
                val partialRes = VideoLimitEngine.tryFastPartialClipFromNetwork(
                    context = appCtx,
                    videoId = video.id,
                    maxHeight = min(s.exportQuality.maxHeight, 1080),
                    audioOnly = false,
                    startMs = s.startMs,
                    endMs = s.startMs + clipDur,
                    outFile = tempPartial
                ) { p ->
                    _state.update { it.copy(busyLabel = "Fetching clip range… ${(p * 100).toInt()}%", busyProgress = p * 0.45f) }
                }
                val item = if (partialRes.success) {
                    try {
                        val off = partialRes.trimOffsetMs
                        _state.update { it.copy(busyLabel = "Rendering 9:16 Short…", busyProgress = 0.5f) }
                        VideoLimitEngine.createVerticalShort(
                            context = appCtx,
                            sourceFile = tempPartial,
                            title = video.title,
                            sourceVideoId = video.id,
                            startMs = off,
                            endMs = off + clipDur,
                            layoutMode = s.shortsLayout,
                            overlayText = s.shortsText,
                            textPosition = s.shortsTextPosition,
                            textSize = s.shortsTextSize,
                            textStyle = s.shortsTextStyle
                        ) { p ->
                            _state.update { it.copy(busyProgress = 0.45f + p * 0.55f) }
                        }
                    } finally {
                        tempPartial.delete()
                    }
                } else {
                    val srcFile = VideoLimitEngine.resolveAndCacheSource(
                        context = appCtx,
                        videoId = video.id,
                        maxHeight = min(s.exportQuality.maxHeight, 1080),
                        audioOnly = false
                    ) { p ->
                        _state.update { it.copy(busyProgress = p * 0.45f) }
                    }
                    _state.update { it.copy(busyLabel = "Rendering 9:16 Short…", busyProgress = 0.5f) }
                    VideoLimitEngine.createVerticalShort(
                        context = appCtx,
                        sourceFile = srcFile,
                        title = video.title,
                        sourceVideoId = video.id,
                        startMs = s.startMs,
                        endMs = s.endMs,
                        layoutMode = s.shortsLayout,
                        overlayText = s.shortsText,
                        textPosition = s.shortsTextPosition,
                        textSize = s.shortsTextSize,
                        textStyle = s.shortsTextStyle
                    ) { p ->
                        _state.update { it.copy(busyProgress = 0.45f + p * 0.55f) }
                    }
                }
                refreshExports()
                _state.update {
                    it.copy(
                        isBusy = false,
                        busyProgress = 0f,
                        selectedToolFilePath = item.filePath,
                        selectedToolFileName = item.title,
                        statusMessage = "9:16 Short created (${formatSize(item.sizeBytes)})"
                    )
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Short creation failed")) }
            }
        }
    }

    // ---- Bulk Playlist & CSV ----
    fun updateBulkInput(text: String) {
        _state.update { it.copy(bulkInput = text, errorMessage = null) }
    }

    fun setBulkFormat(format: ExportFormat) {
        _state.update { it.copy(bulkFormat = format) }
    }

    fun setBulkQuality(quality: ExportQuality) {
        _state.update { it.copy(bulkQuality = quality) }
    }

    fun loadBulkQueue() {
        val raw = _state.value.bulkInput.trim()
        if (raw.isEmpty()) {
            _state.update { it.copy(errorMessage = "Paste a playlist URL, video links, or import a CSV") }
            return
        }
        bulkLoadJob?.cancel()
        bulkLoadJob = viewModelScope.launch {
            _state.update { it.copy(isBusy = true, busyLabel = "Loading playlist / links…", busyProgress = 0.3f, errorMessage = null) }
            try {
                val playlistId = YouTubeVideoExtractor.extractPlaylistIdFromUrl(raw)
                val items: List<VideoItem> = if (playlistId != null) {
                    val (_, videos) = YouTubeVideoExtractor.fetchPlaylistDetailsAll(playlistId, maxVideos = 5000) { count ->
                        _state.update { it.copy(busyLabel = "Loading playlist… $count videos found") }
                    }
                    videos
                } else {
                    val tokens = raw.split(Regex("[\\s,;]+")).filter { it.isNotBlank() }.take(5000)
                    val ids = tokens.mapNotNull { tok ->
                        YouTubeVideoExtractor.extractVideoIdFromUrl(tok)
                            ?: tok.takeIf { it.matches(Regex("^[A-Za-z0-9_-]{11}$")) }
                    }.distinct()
                    val sem = Semaphore(4)
                    coroutineScope {
                        ids.mapIndexed { idx, id ->
                            async(Dispatchers.IO) {
                                sem.withPermit {
                                    val b = if (ids.size <= 50) runCatching { VideoStreamResolver.resolveStudioBundle(id) }.getOrNull() else null
                                    VideoItem(
                                        id = id,
                                        title = b?.meta?.title?.takeIf { it.isNotBlank() } ?: "Video $id",
                                        channelName = b?.meta?.channelName?.takeIf { it.isNotBlank() } ?: "YouTube",
                                        durationSeconds = b?.meta?.durationSeconds ?: 0,
                                        thumbnailUrl = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
                                    )
                                }
                            }
                        }.awaitAll()
                    }
                }
                if (items.isEmpty()) {
                    _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = "No YouTube videos found in input") }
                } else {
                    _state.update {
                        it.copy(
                            isBusy = false,
                            busyProgress = 0f,
                            bulkQueue = items.map { v -> BulkQueueItem(video = v, selected = true) },
                            statusMessage = "Loaded ${items.size} videos"
                        )
                    }
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Failed to load bulk list")) }
            }
        }
    }

    fun importCsvUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val text = StudioSecurity.readBoundedTextFromUri(appCtx, uri)
                if (text.isBlank()) {
                    _state.update { it.copy(errorMessage = "Selected CSV/TXT file is empty") }
                } else {
                    _state.update { it.copy(bulkInput = text) }
                    loadBulkQueue()
                }
            } catch (e: Exception) {
                _state.update { it.copy(errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Could not read selected CSV/TXT file")) }
            }
        }
    }

    fun toggleBulkSelection(videoId: String) {
        _state.update { s ->
            s.copy(bulkQueue = s.bulkQueue.map { if (it.video.id == videoId) it.copy(selected = !it.selected) else it })
        }
    }

    fun selectAllBulk(select: Boolean) {
        _state.update { s ->
            s.copy(bulkQueue = s.bulkQueue.map { it.copy(selected = select) })
        }
    }

    fun startBulkDownload() {
        val s = _state.value
        val selected = s.bulkQueue.filter { it.selected }
        if (selected.isEmpty()) {
            _state.update { it.copy(errorMessage = "Select at least one video to download") }
            return
        }
        val neededBytes = min(selected.size.toLong(), 4L) * StudioSecurity.MIN_FREE_STORAGE_BYTES
        if (!StudioSecurity.hasEnoughStorage(VideoLimitEngine.getExportsDir(appCtx), neededBytes)) {
            _state.update { it.copy(errorMessage = "Insufficient free storage for bulk download") }
            return
        }
        bulkJob = StudioExportCoordinator.launchBulk(appCtx, "Bulk downloading ${selected.size} videos…") {
            _state.update { it.copy(isBulkRunning = true, errorMessage = null, statusMessage = null) }
            val bulkDir = File(VideoLimitEngine.getExportsDir(appCtx), "bulk_${System.currentTimeMillis()}").apply { mkdirs() }
            val semaphore = Semaphore(3)
            try {
            coroutineScope {
                selected.map { item ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            _state.update { st ->
                                st.copy(bulkQueue = st.bulkQueue.map {
                                    if (it.video.id == item.video.id) it.copy(status = BulkItemStatus.DOWNLOADING, progress = 0.05f, error = null) else it
                                })
                            }
                            try {
                                var lastUiPct = -1
                                val src = VideoLimitEngine.resolveAndCacheSource(
                                    context = appCtx,
                                    videoId = item.video.id,
                                    maxHeight = s.bulkQuality.maxHeight,
                                    audioOnly = s.bulkFormat.isAudioOnly
                                ) { p ->
                                    val pct = (p * 100).toInt()
                                    if (pct - lastUiPct >= 5) {
                                        lastUiPct = pct
                                        _state.update { st ->
                                            st.copy(bulkQueue = st.bulkQueue.map {
                                                if (it.video.id == item.video.id) it.copy(progress = p * 0.7f) else it
                                            })
                                        }
                                    }
                                }
                                val target = File(bulkDir, "${VideoLimitEngine.sanitizeName(item.video.title, item.video.id)}_${item.video.id.takeLast(5)}.${s.bulkFormat.extension}")
                                if (s.bulkFormat == ExportFormat.MP4 && src.extension.equals("mp4", true)) {
                                    src.copyTo(target, overwrite = true)
                                } else if (s.bulkFormat == ExportFormat.M4A && src.extension.equals("m4a", true)) {
                                    src.copyTo(target, overwrite = true)
                                } else {
                                    val conv = VideoLimitEngine.convertFormat(appCtx, src, item.video.title, s.bulkFormat) { p ->
                                        _state.update { st ->
                                            st.copy(bulkQueue = st.bulkQueue.map {
                                                if (it.video.id == item.video.id) it.copy(progress = 0.7f + p * 0.3f) else it
                                            })
                                        }
                                    }
                                    val realExt = conv.extension.ifBlank { s.bulkFormat.extension }
                                    val realTarget = File(bulkDir, "${VideoLimitEngine.sanitizeName(item.video.title, item.video.id)}_${item.video.id.takeLast(5)}.$realExt")
                                    File(conv.filePath).copyTo(realTarget, overwrite = true)
                                }
                                _state.update { st ->
                                    st.copy(bulkQueue = st.bulkQueue.map {
                                        if (it.video.id == item.video.id) it.copy(status = BulkItemStatus.DONE, progress = 1f, localPath = target.absolutePath) else it
                                    })
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                _state.update { st ->
                                    st.copy(bulkQueue = st.bulkQueue.map {
                                        if (it.video.id == item.video.id) it.copy(status = BulkItemStatus.FAILED, error = StudioSecurity.sanitizeErrorMessage(e.message, "Failed")) else it
                                    })
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBulkRunning = false, statusMessage = "Stopped safely") }
                return@launchBulk
            }
            refreshExports()
            val doneCount = _state.value.bulkQueue.count { it.status == BulkItemStatus.DONE }
            _state.update { it.copy(isBulkRunning = false, statusMessage = "Bulk finished: $doneCount/${selected.size} ready") }
        }
    }

    fun packageCompletedZip() {
        val files = _state.value.bulkQueue
            .filter { it.status == BulkItemStatus.DONE && it.localPath != null }
            .mapNotNull { it.localPath?.let { p -> File(p) }?.takeIf { f -> f.exists() } }
        if (files.isEmpty()) {
            _state.update { it.copy(errorMessage = "Download at least one video in Bulk first") }
            return
        }
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _state.update { it.copy(isBusy = true, busyLabel = "Creating ZIP archive…", busyProgress = 0.6f) }
            try {
                val zipItem = VideoLimitEngine.packageZip(appCtx, files, "VideoLimit_Bulk")
                refreshExports()
                _state.update {
                    it.copy(
                        isBusy = false,
                        busyProgress = 0f,
                        statusMessage = "ZIP ready: ${formatSize(zipItem.sizeBytes)}"
                    )
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "ZIP failed")) }
            }
        }
    }

    // ---- Creator Tools ----
    fun selectToolFile(path: String, displayName: String) {
        _state.update {
            it.copy(
                selectedToolFilePath = path,
                selectedToolFileName = displayName,
                spectrumStats = null,
                aiAnalysis = null,
                errorMessage = null
            )
        }
    }

    fun importLocalToolFileUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            var dest: File? = null
            try {
                require(uri.scheme == "content") { "Only content:// URIs are supported" }
                var displayName = uri.lastPathSegment ?: "Picked Media"
                appCtx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getString(0)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    }
                }
                displayName = StudioSecurity.sanitizeFileName(displayName, "Picked Media", maxLen = 64)
                val ext = displayName.substringAfterLast('.', "").lowercase()
                    .takeIf { it in setOf("mp4", "m4a", "wav", "webm", "ogg", "opus", "mp3", "mkv", "mov") }
                    ?: when {
                        appCtx.contentResolver.getType(uri)?.contains("wav") == true -> "wav"
                        appCtx.contentResolver.getType(uri)?.startsWith("audio/") == true -> "m4a"
                        else -> "mp4"
                    }
                val target = File(VideoLimitEngine.getCacheDir(appCtx), "picked_${System.currentTimeMillis()}.$ext")
                dest = target
                appCtx.contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { output ->
                        val buf = ByteArray(32 * 1024)
                        var total = 0L
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            total += n
                            if (total > StudioSecurity.MAX_EXPORT_BYTES) {
                                throw IllegalArgumentException("Selected file exceeds 2 GB cap")
                            }
                            output.write(buf, 0, n)
                        }
                    }
                } ?: throw IllegalStateException("Cannot read selected file")
                if (!StudioSecurity.isValidStudioArtifactHeader(target, allowZip = false)) {
                    target.delete()
                    throw IllegalArgumentException("Unsupported or invalid media file header")
                }
                _state.update {
                    it.copy(
                        selectedToolFilePath = target.absolutePath,
                        selectedToolFileName = displayName,
                        spectrumStats = null,
                        aiAnalysis = null,
                        statusMessage = "Loaded $displayName for Creator Tools"
                    )
                }
            } catch (e: Exception) {
                dest?.delete()
                _state.update { it.copy(errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Failed to load file")) }
            }
        }
    }

    fun setCompressPreset(preset: CompressPreset) {
        _state.update { it.copy(compressPreset = preset) }
    }

    fun setConvertFormat(format: ExportFormat) {
        _state.update { it.copy(convertFormat = format) }
    }

    fun setMedleyAudioOnly(audioOnly: Boolean) {
        _state.update { it.copy(medleyAudioOnly = audioOnly) }
    }

    fun toggleMedleyPath(path: String) {
        _state.update { s ->
            val next = if (path in s.medleyPaths) s.medleyPaths - path else s.medleyPaths + path
            s.copy(medleyPaths = next)
        }
    }

    fun updateEq(low: Float, mid: Float, high: Float) {
        _state.update { it.copy(eqLowDb = low, eqMidDb = mid, eqHighDb = high) }
    }

    fun runCompressVideo() {
        val path = _state.value.selectedToolFilePath ?: run {
            _state.update { it.copy(errorMessage = "Select a media file first") }
            return
        }
        val file = File(path)
        val name = _state.value.selectedToolFileName
        val preset = _state.value.compressPreset
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _state.update { it.copy(isBusy = true, busyLabel = "Compressing (${preset.label})…", busyProgress = 0.1f, errorMessage = null) }
            try {
                val before = file.length()
                val out = VideoLimitEngine.compressVideo(appCtx, file, name, preset) { p ->
                    _state.update { it.copy(busyProgress = p) }
                }
                refreshExports()
                _state.update {
                    it.copy(
                        isBusy = false,
                        busyProgress = 0f,
                        statusMessage = "Compressed: ${formatSize(before)} → ${formatSize(out.sizeBytes)}"
                    )
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Compression failed")) }
            }
        }
    }

    fun runConvertFormat() {
        val path = _state.value.selectedToolFilePath ?: run {
            _state.update { it.copy(errorMessage = "Select a media file first") }
            return
        }
        val file = File(path)
        val name = _state.value.selectedToolFileName
        val fmt = _state.value.convertFormat
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _state.update { it.copy(isBusy = true, busyLabel = "Converting to ${fmt.label}…", busyProgress = 0.1f, errorMessage = null) }
            try {
                val out = VideoLimitEngine.convertFormat(appCtx, file, name, fmt) { p ->
                    _state.update { it.copy(busyProgress = p) }
                }
                refreshExports()
                _state.update {
                    it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Converted to ${fmt.label} (${formatSize(out.sizeBytes)})")
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Conversion failed")) }
            }
        }
    }

    fun runMedleyMaker() {
        val files = _state.value.medleyPaths.map { File(it) }.filter { it.exists() }
        if (files.size < 2) {
            _state.update { it.copy(errorMessage = "Pick at least 2 clips or tracks for Medley Maker") }
            return
        }
        val audioOnly = _state.value.medleyAudioOnly
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _state.update { it.copy(isBusy = true, busyLabel = "Stitching ${files.size} clips into Medley…", busyProgress = 0.1f, errorMessage = null) }
            try {
                val out = VideoLimitEngine.createMedley(appCtx, files, "Creator_Medley", audioOnly) { p ->
                    _state.update { it.copy(busyProgress = p) }
                }
                refreshExports()
                _state.update {
                    it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Medley ready (${formatSize(out.sizeBytes)})")
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Medley creation failed")) }
            }
        }
    }

    fun runRemoveBgNoise() {
        val path = _state.value.selectedToolFilePath ?: run {
            _state.update { it.copy(errorMessage = "Select a media file first") }
            return
        }
        val file = File(path)
        val name = _state.value.selectedToolFileName
        val isVideo = file.extension.lowercase() in setOf("mp4", "mkv", "mov")
        activeJob?.cancel()
        activeJob = viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isBusy = true, busyLabel = "Removing background noise…", busyProgress = 0.2f, errorMessage = null) }
            try {
                val memNote = ""
                val cleanAudio = File(VideoLimitEngine.getCacheDir(appCtx), "clean_audio_${System.currentTimeMillis()}.m4a")
                AudioStudioProcessor.streamDspToM4a(file, cleanAudio, AudioStudioProcessor.DspMode.NOISE_REMOVAL)
                _state.update { it.copy(busyProgress = 0.75f) }
                try {
                    if (isVideo) {
                        val outVideo = File(
                            VideoLimitEngine.getExportsDir(appCtx),
                            "${VideoLimitEngine.sanitizeName(name)}_Noise_Removed_${System.currentTimeMillis()}.mp4"
                        )
                        val muxOk = VideoLimitEngine.replaceVideoAudioTrack(file, cleanAudio, outVideo)
                        if (muxOk) {
                            val item = VideoLimitEngine.registerProcessedAudioExport(
                                appCtx, outVideo, "$name (Noise Removed)", mimeType = "video/mp4", extension = "mp4"
                            )
                            refreshExports()
                            _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Saved ${item.title} (${formatSize(item.sizeBytes)})$memNote") }
                            return@launch
                        }
                    }
                    val outAudio = File(
                        VideoLimitEngine.getExportsDir(appCtx),
                        "${VideoLimitEngine.sanitizeName(name)}_Noise_Removed_${System.currentTimeMillis()}.m4a"
                    )
                    cleanAudio.copyTo(outAudio, overwrite = true)
                    val item = VideoLimitEngine.registerProcessedAudioExport(appCtx, outAudio, "$name (Noise Removed)")
                    refreshExports()
                    _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Saved ${item.title} (${formatSize(item.sizeBytes)})$memNote") }
                } finally {
                    cleanAudio.delete()
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Noise removal failed")) }
            }
        }
    }

    fun runMasterAudio() = runStreamingAudioDsp(
        label = "Mastering audio (-14 dBFS 2-pass)…",
        tag = "Mastered",
        mode = AudioStudioProcessor.DspMode.MASTER
    )

    fun runSpectralEqExport() {
        val s = _state.value
        runStreamingAudioDsp(
            label = "Applying Spectral EQ…",
            tag = "Spectral EQ",
            mode = AudioStudioProcessor.DspMode.SPECTRAL_EQ,
            lowDb = s.eqLowDb,
            midDb = s.eqMidDb,
            highDb = s.eqHighDb
        )
    }

    private fun runStreamingAudioDsp(
        label: String,
        tag: String,
        mode: AudioStudioProcessor.DspMode,
        lowDb: Float = 0f,
        midDb: Float = 0f,
        highDb: Float = 0f
    ) {
        val path = _state.value.selectedToolFilePath ?: run {
            _state.update { it.copy(errorMessage = "Select a media file first") }
            return
        }
        val file = File(path)
        val name = _state.value.selectedToolFileName
        _state.update { it.copy(isBusy = true, busyLabel = label, busyProgress = 0.25f, errorMessage = null) }
        activeJob = StudioExportCoordinator.launchExport(appCtx, useForegroundService = true, initialLabel = label) {
            try {
                val outFile = File(
                    VideoLimitEngine.getExportsDir(appCtx),
                    "${VideoLimitEngine.sanitizeName(name)}_${tag.replace(" ", "_")}_${System.currentTimeMillis()}.m4a"
                )
                AudioStudioProcessor.streamDspToM4a(file, outFile, mode, lowDb, midDb, highDb)
                val item = VideoLimitEngine.registerProcessedAudioExport(appCtx, outFile, "$name ($tag)")
                refreshExports()
                _state.update {
                    it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Saved ${item.title} (${formatSize(item.sizeBytes)})")
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Audio processing failed")) }
            }
        }
    }

    fun runSpectrumAnalysis() {
        val path = _state.value.selectedToolFilePath ?: run {
            _state.update { it.copy(errorMessage = "Select a media file first") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isBusy = true, busyLabel = "Analyzing spectrum…", busyProgress = 0.4f, errorMessage = null) }
            try {
                val pcm = AudioStudioProcessor.decodeToPcm(File(path), maxSeconds = 60)
                val stats = AudioStudioProcessor.analyzeSpectrum(pcm)
                _state.update { it.copy(isBusy = false, busyProgress = 0f, spectrumStats = stats) }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Spectrum analysis failed")) }
            }
        }
    }


    fun updateAiYoutubeUrl(url: String) {
        _state.update { it.copy(aiYoutubeUrl = url, errorMessage = null) }
    }

    fun runAiMusicOnYoutubeUrl() {
        val raw = _state.value.aiYoutubeUrl.trim()
        val vid = YouTubeVideoExtractor.extractVideoIdFromUrl(raw)
            ?: raw.takeIf { it.matches(Regex("^[A-Za-z0-9_-]{11}$")) }
        if (vid == null) {
            _state.update { it.copy(errorMessage = "Enter a valid YouTube link to analyze") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isBusy = true, busyLabel = "Fetching YouTube audio…", busyProgress = 0.25f, errorMessage = null) }
            try {
                val audioFile = VideoLimitEngine.resolveAndCacheSource(
                    context = appCtx,
                    videoId = vid,
                    maxHeight = 360,
                    audioOnly = true
                ) { p ->
                    _state.update { it.copy(busyProgress = 0.2f + p * 0.45f) }
                }
                _state.update { it.copy(busyLabel = "Running AI music signal check…", busyProgress = 0.75f) }
                val pcm = AudioStudioProcessor.decodeToPcm(audioFile, maxSeconds = 60)
                val result = AudioStudioProcessor.analyzeAiMusic(pcm)
                _state.update {
                    it.copy(
                        isBusy = false,
                        busyProgress = 0f,
                        selectedToolFilePath = audioFile.absolutePath,
                        selectedToolFileName = "YouTube ($vid)",
                        aiAnalysis = result
                    )
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "YouTube AI check failed")) }
            }
        }
    }

    fun runAiMusicDetector() {
        val path = _state.value.selectedToolFilePath ?: run {
            _state.update { it.copy(errorMessage = "Select a media file first") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isBusy = true, busyLabel = "Running AI music signal check…", busyProgress = 0.5f, errorMessage = null) }
            try {
                val pcm = AudioStudioProcessor.decodeToPcm(File(path), maxSeconds = 60)
                val result = AudioStudioProcessor.analyzeAiMusic(pcm)
                _state.update { it.copy(isBusy = false, busyProgress = 0f, aiAnalysis = result) }
            } catch (_: CancellationException) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Stopped safely") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "AI analysis failed")) }
            }
        }
    }

    // ---- Exports actions ----

    fun setVaultUnlocked(unlocked: Boolean) {
        if (unlocked) StudioVaultManager.unlock() else StudioVaultManager.lock()
        _state.update { it.copy(isVaultUnlocked = unlocked) }
    }

    fun moveExportToVault(item: StudioExportItem) {
        if (!vaultOpInFlight.compareAndSet(false, true)) return
        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, busyLabel = "Encrypting into Vault…", busyProgress = 0.5f, errorMessage = null) }
            try {
                StudioVaultManager.moveExportToVault(appCtx, item)
                refreshExports()
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Locked ${item.title} in Encrypted Vault") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Vault encryption failed")) }
            } finally {
                vaultOpInFlight.set(false)
            }
        }
    }

    fun restoreFromVault(item: StudioExportItem) {
        if (!vaultOpInFlight.compareAndSet(false, true)) return
        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, busyLabel = "Decrypting from Vault…", busyProgress = 0.5f, errorMessage = null) }
            try {
                StudioVaultManager.restoreFromVault(appCtx, item)
                refreshExports()
                _state.update { it.copy(isBusy = false, busyProgress = 0f, statusMessage = "Restored ${item.title} to Exports") }
            } catch (e: Exception) {
                _state.update { it.copy(isBusy = false, busyProgress = 0f, errorMessage = StudioSecurity.sanitizeErrorMessage(e.message, "Vault decryption failed")) }
            } finally {
                vaultOpInFlight.set(false)
            }
        }
    }

    fun deleteFromVault(item: StudioExportItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = StudioVaultManager.deleteVaultItem(appCtx, item)
            _state.update { it.copy(vaultItems = updated) }
        }
    }

    fun deleteExport(item: StudioExportItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = VideoLimitEngine.deleteExport(appCtx, item)
            _state.update { s ->
                val clearTool = s.selectedToolFilePath == item.filePath
                s.copy(
                    exports = updated,
                    medleyPaths = s.medleyPaths.filterNot { it == item.filePath },
                    selectedToolFilePath = if (clearTool) updated.firstOrNull()?.filePath else s.selectedToolFilePath,
                    selectedToolFileName = if (clearTool) (updated.firstOrNull()?.title ?: "No file selected") else s.selectedToolFileName
                )
            }
        }
    }

    fun shareExport(item: StudioExportItem) {
        runCatching {
            val file = File(item.filePath)
            val safeMime = when (item.extension.lowercase()) {
                "mp4" -> "video/mp4"
                "webm" -> "video/webm"
                "m4a" -> "audio/mp4"
                "ogg" -> "audio/ogg"
                "wav" -> "audio/wav"
                "gif" -> "image/gif"
                "jpg", "jpeg" -> "image/jpeg"
                "zip" -> "application/zip"
                "csv" -> "text/csv"
                else -> null
            } ?: run {
                _state.update { s -> s.copy(errorMessage = "Unsupported file type for sharing") }
                return
            }
            if (!file.exists() || !StudioSecurity.isPathInStudioSandbox(appCtx, file)) {
                _state.update { s -> s.copy(errorMessage = "Export file is missing") }
                return
            }
            val headerOk = item.extension.lowercase() == "csv" ||
                StudioSecurity.isValidStudioArtifactHeader(file, allowZip = true)
            if (!headerOk) {
                _state.update { s -> s.copy(errorMessage = "Cannot share invalid or corrupted file") }
                return
            }
            val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = safeMime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appCtx.startActivity(Intent.createChooser(intent, "Share ${item.title}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            _state.update { s -> s.copy(errorMessage = "No app found to share this file") }
        }
    }

    fun saveExportToUri(item: StudioExportItem, destUri: Uri) {
        viewModelScope.launch {
            val ok = runCatching { VideoLimitEngine.exportToSafUri(appCtx, File(item.filePath), destUri) }.getOrDefault(false)
            _state.update {
                if (ok) it.copy(statusMessage = "Saved ${item.title} to device")
                else it.copy(errorMessage = "Failed to save file to device")
            }
        }
    }

    companion object {
        fun formatTimeMs(ms: Long): String {
            val totalSec = (ms / 1000L).coerceAtLeast(0L)
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
        }

        fun formatSize(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
                bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
