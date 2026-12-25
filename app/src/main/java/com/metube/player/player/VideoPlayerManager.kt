package com.metube.player.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import android.graphics.Rect
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.SeekParameters
import com.metube.player.data.network.StoryboardLevel
import com.metube.player.data.network.StoryboardParser
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import com.metube.player.data.local.DownloadManager
import com.metube.player.data.local.ExtractorPrefs
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.CaptionTrack
import com.metube.player.data.model.ResolvedVideoStream
import com.metube.player.data.model.VideoItem
import com.metube.player.data.model.SponsorSegment
import com.metube.player.data.model.VideoDetails
import com.metube.player.data.model.CommentItem
import com.metube.player.data.model.VideoQualityOption
import android.os.SystemClock
import androidx.media3.common.VideoSize
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.metube.player.data.network.ClientHealthRegistry
import com.metube.player.data.network.DiagnosticLogger
import com.metube.player.data.network.ResolvedStreamCache
import com.metube.player.data.network.TierCircuitBreaker
import com.metube.player.data.network.DiagnosticSanitizer
import com.metube.player.data.network.PolicyScope
import com.metube.player.data.network.SecureHttp
import com.metube.player.data.network.UrlPolicy
import com.metube.player.data.network.AudioFormatPicker
import com.metube.player.data.network.AudioTrackOption
import com.metube.player.data.network.CodecCapabilityChecker
import com.metube.player.data.network.EffectiveQualityPlanner
import com.metube.player.data.network.VideoFormatPicker
import com.metube.player.data.network.VideoStreamResolver
import com.metube.player.data.network.YouTubeVideoExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
data class PlaybackHudState(
    val tierId: String = "-",
    val resolution: String = "-",
    val bitrateKbps: Int = 0,
    val bufferedMs: Long = 0L,
    val bandwidthEstimateKbps: Long = 0L,
    val droppedFrames: Int = 0,
    val playerState: String = "IDLE",
    val lastErrorCodeName: String = "-",
    val failoverCount: Int = 0,
    val ttffMs: Long = 0L,
    val abrSwitches: Int = 0,
    val activeTrackLabel: String = "-"
)

@UnstableApi
private class MeTubeLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy(3) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        var cur: Throwable? = loadErrorInfo.exception
        while (cur != null) {
            val code = when (cur) {
                is YtHttpException -> cur.code
                is HttpDataSource.InvalidResponseCodeException -> cur.responseCode
                else -> null
            }
            if (code == 403 || code == 410) {
                return C.TIME_UNSET
            }
            cur = cur.cause
        }
        return super.getRetryDelayMsFor(loadErrorInfo)
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = 3
}

@UnstableApi
private class PlainOkHttpDataSourceFactory(
    private val client: okhttp3.OkHttpClient,
    private val userAgent: String
) : DataSource.Factory {
    override fun createDataSource(): DataSource = object : BaseDataSource(true) {
        private var currentUri: Uri? = null
        private var response: okhttp3.Response? = null
        private var stream: InputStream? = null
        private var opened = false

        private fun openEmptyVtt(dataSpec: DataSpec): Long {
            val emptyBytes = "WEBVTT\n\n".toByteArray(Charsets.UTF_8)
            stream = java.io.ByteArrayInputStream(emptyBytes)
            opened = true
            transferStarted(dataSpec)
            return emptyBytes.size.toLong()
        }

        override fun open(dataSpec: DataSpec): Long {
            currentUri = dataSpec.uri
            transferInitializing(dataSpec)
            val urlStr = dataSpec.uri.toString()
            UrlPolicy.verifyOrThrow(urlStr, PolicyScope.STREAM)
            return try {
                val req = okhttp3.Request.Builder()
                    .url(urlStr)
                    .header("User-Agent", userAgent)
                    .get()
                    .build()
                val resp = client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    resp.close()
                    return openEmptyVtt(dataSpec)
                }
                val body = resp.body
                val len = body?.contentLength() ?: 0L
                if (body == null || len == 0L) {
                    resp.close()
                    return openEmptyVtt(dataSpec)
                }
                response = resp
                stream = body.byteStream()
                opened = true
                transferStarted(dataSpec)
                if (len > 0L) len else C.LENGTH_UNSET.toLong()
            } catch (_: Exception) {
                openEmptyVtt(dataSpec)
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val n = stream?.read(buffer, offset, length) ?: -1
            if (n > 0) bytesTransferred(n)
            return n
        }

        override fun getUri(): Uri? = currentUri

        override fun close() {
            currentUri = null
            runCatching { stream?.close() }
            runCatching { response?.close() }
            stream = null
            response = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

object VideoPlayerManager {
    private const val TAG = "VideoPlayerManager"
    private const val STALL_THRESHOLD_MS = 15_000L
    private val stallDetector = StallDetector(STALL_THRESHOLD_MS)

    private var exoPlayer: ExoPlayer? = null
    private var mediaControllerBound = false

    private fun ensureMediaSessionBound(ctx: Context) {
        if (mediaControllerBound) return
        mediaControllerBound = true
        runCatching {
            val token = SessionToken(ctx.applicationContext, ComponentName(ctx.applicationContext, VideoPlaybackService::class.java))
            MediaController.Builder(ctx.applicationContext, token).buildAsync()
        }
    }
    private var mediaCache: SimpleCache? = null
    @Volatile var pipVideoBoundsRect: Rect? = null
    private val _pipVideoBounds = MutableStateFlow<Rect?>(null)
    val pipVideoBounds = _pipVideoBounds.asStateFlow()

    fun updatePipVideoBounds(rect: Rect) {
        val prev = pipVideoBoundsRect
        if (prev != null && prev == rect) return
        val copy = Rect(rect)
        pipVideoBoundsRect = copy
        _pipVideoBounds.value = copy
    }
    private var appContext: Context? = null
    // Safety net: any unexpected exception in a background fetch (malformed JSON, etc.) is logged
    // instead of killing the whole app through the default uncaught-exception handler.
    private val crashGuard = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Background task failed: ${t.javaClass.simpleName}: ${DiagnosticSanitizer.sanitize(t.message)}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + crashGuard)
    private var playJob: Job? = null
    private var retryJob: Job? = null
    private var progressJob: Job? = null
    private var watchdogJob: Job? = null
    private var countdownJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var sleepAtEndOfVideo: Boolean = false
    private var lastSavedWatchProgressAtMs: Long = 0L
    private val resumePositions = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 64
    }
    private val playedHistoryStack = ArrayDeque<VideoItem>()
    private var networkCallbackRegistered = false

    private val streamOkHttp = SecureHttp.newBuilder(PolicyScope.STREAM)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    private val _currentVideo = MutableStateFlow<VideoItem?>(null)
    val currentVideo = _currentVideo.asStateFlow()

    private val _upNext = MutableStateFlow<List<VideoItem>>(emptyList())
    val upNext = _upNext.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying = _isPlaying.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering = _isBuffering.asStateFlow()

    private val _currentPosition = MutableStateFlow(0L)
    val currentPosition = _currentPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration = _duration.asStateFlow()

    private val _bufferedPosition = MutableStateFlow(0L)
    val bufferedPosition = _bufferedPosition.asStateFlow()

    private val _storyboardLevels = MutableStateFlow<List<StoryboardLevel>>(emptyList())
    val storyboardLevels = _storyboardLevels.asStateFlow()

    private val _playbackError = MutableStateFlow<String?>(null)
    val playbackError = _playbackError.asStateFlow()

    private val _isPlayerExpanded = MutableStateFlow(false)
    val isPlayerExpanded = _isPlayerExpanded.asStateFlow()

    private val _isFullscreen = MutableStateFlow(false)
    val isFullscreen = _isFullscreen.asStateFlow()

    private val _isTransitioningToPip = MutableStateFlow(false)
    val isTransitioningToPip = _isTransitioningToPip.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed = _playbackSpeed.asStateFlow()

    private val _skipSilenceEnabled = MutableStateFlow(false)
    val skipSilenceEnabled = _skipSilenceEnabled.asStateFlow()

    private val _dataSaverEnabled = MutableStateFlow(false)
    val dataSaverEnabled = _dataSaverEnabled.asStateFlow()

    private val _extremeDataSaverEnabled = MutableStateFlow(false)
    val extremeDataSaverEnabled = _extremeDataSaverEnabled.asStateFlow()

    private val _channelSpeedLocked = MutableStateFlow(false)
    val channelSpeedLocked = _channelSpeedLocked.asStateFlow()

    private val _availableQualities = MutableStateFlow<List<VideoQualityOption>>(emptyList())
    val availableQualities = _availableQualities.asStateFlow()

    private val _selectedQualityLabel = MutableStateFlow("1080p")
    val selectedQualityLabel = _selectedQualityLabel.asStateFlow()

    private val _preferredMaxHeight = MutableStateFlow(1080)
    val preferredMaxHeight = _preferredMaxHeight.asStateFlow()

    private val _availableCaptions = MutableStateFlow<List<CaptionTrack>>(emptyList())
    val availableCaptions = _availableCaptions.asStateFlow()

    private val _selectedCaptionLang = MutableStateFlow<String?>(null)
    val selectedCaptionLang = _selectedCaptionLang.asStateFlow()

    private val _availableAudioTracks = MutableStateFlow<List<AudioTrackOption>>(emptyList())
    val availableAudioTracks = _availableAudioTracks.asStateFlow()

    private val _selectedAudioTrackId = MutableStateFlow<String?>(null)
    val selectedAudioTrackId = _selectedAudioTrackId.asStateFlow()

    private val _selectedAudioTrackLabel = MutableStateFlow("Original")
    val selectedAudioTrackLabel = _selectedAudioTrackLabel.asStateFlow()

    private val _backgroundPlayEnabled = MutableStateFlow(true)
    val backgroundPlayEnabled = _backgroundPlayEnabled.asStateFlow()

    private val _autoplayEnabled = MutableStateFlow(true)
    val autoplayEnabled = _autoplayEnabled.asStateFlow()

    private val _loopEnabled = MutableStateFlow(false)
    val loopEnabled = _loopEnabled.asStateFlow()

    private val _hasRenderedFirstFrame = MutableStateFlow(false)
    val hasRenderedFirstFrame = _hasRenderedFirstFrame.asStateFlow()

    private val _isEnded = MutableStateFlow(false)
    val isEnded = _isEnded.asStateFlow()

    private val _upNextCountdownSec = MutableStateFlow<Int?>(null)
    val upNextCountdownSec = _upNextCountdownSec.asStateFlow()

    private val _sleepTimerRemainingSec = MutableStateFlow<Int?>(null)
    val sleepTimerRemainingSec = _sleepTimerRemainingSec.asStateFlow()

    private val _videoDetails = MutableStateFlow(VideoDetails())
    val videoDetails = _videoDetails.asStateFlow()

    private val _comments = MutableStateFlow<List<CommentItem>>(emptyList())
    val comments = _comments.asStateFlow()

    private val _commentsNextToken = MutableStateFlow<String?>(null)
    val commentsNextToken = _commentsNextToken.asStateFlow()

    private val _isLoadingComments = MutableStateFlow(false)
    val isLoadingComments = _isLoadingComments.asStateFlow()

    private val _audioOnlyMode = MutableStateFlow(false)
    val audioOnlyMode = _audioOnlyMode.asStateFlow()

    private val _sponsorBlockEnabled = MutableStateFlow(false)
    val sponsorBlockEnabled = _sponsorBlockEnabled.asStateFlow()

    private val _rydEnabled = MutableStateFlow(false)
    val rydEnabled = _rydEnabled.asStateFlow()

    private val _sponsorSegments = MutableStateFlow<List<SponsorSegment>>(emptyList())
    val sponsorSegments = _sponsorSegments.asStateFlow()
    private val _dislikeCountText = MutableStateFlow<String?>(null)
    val dislikeCountText = _dislikeCountText.asStateFlow()

    private val _sponsorSkippedNotice = MutableStateFlow<String?>(null)
    val sponsorSkippedNotice = _sponsorSkippedNotice.asStateFlow()

    fun setAutoplayEnabled(enabled: Boolean) {
        _autoplayEnabled.value = enabled
        appContext?.getSharedPreferences("metube_prefs", Context.MODE_PRIVATE)?.edit()
            ?.putBoolean("autoplay_enabled", enabled)?.apply()
        if (!enabled) cancelUpNextCountdown()
    }

    fun setLoopEnabled(enabled: Boolean) {
        _loopEnabled.value = enabled
        exoPlayer?.repeatMode = if (enabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    fun setSleepTimerMinutes(minutes: Int?) {
        sleepTimerJob?.cancel()
        sleepAtEndOfVideo = false
        if (minutes == null) {
            exoPlayer?.let { it.volume = computeNormalizedVolume(currentStream?.loudnessDb) }
            _sleepTimerRemainingSec.value = null
            return
        }
        if (minutes == 0) {
            sleepAtEndOfVideo = true
            _sleepTimerRemainingSec.value = 0
            return
        }
        val deadlineMs = SystemClock.elapsedRealtime() + (minutes * 60_000L)
        _sleepTimerRemainingSec.value = minutes * 60
        sleepTimerJob = scope.launch {
            while (isActive) {
                val leftMs = deadlineMs - SystemClock.elapsedRealtime()
                if (leftMs <= 0L) break
                val leftSec = ((leftMs + 999L) / 1000L).toInt()
                _sleepTimerRemainingSec.value = leftSec
                if (leftMs <= 3_000L) {
                    val baseVol = computeNormalizedVolume(currentStream?.loudnessDb)
                    exoPlayer?.volume = (baseVol * (leftMs / 3_000f)).coerceIn(0f, baseVol)
                }
                delay(minOf(250L, leftMs))
            }
            if (isActive) {
                exoPlayer?.pause()
                exoPlayer?.volume = computeNormalizedVolume(currentStream?.loudnessDb)
                _sleepTimerRemainingSec.value = null
            }
        }
    }

    fun cancelUpNextCountdown() {
        countdownJob?.cancel()
        countdownJob = null
        _upNextCountdownSec.value = null
    }

    fun confirmUpNextNow() {
        cancelUpNextCountdown()
        playNextUpNext()
    }

    private fun persistQueue() {
        ExtractorPrefs.saveQueue(_upNext.value)
    }

    fun addToQueue(video: VideoItem) {
        if (_currentVideo.value?.id == video.id) return
        val cur = _upNext.value
        if (cur.none { it.id == video.id }) {
            _upNext.value = cur + video
            persistQueue()
        }
    }

    fun playNextInQueue(video: VideoItem) {
        if (_currentVideo.value?.id == video.id) return
        _upNext.value = listOf(video) + _upNext.value.filterNot { it.id == video.id }
        persistQueue()
    }

    fun removeFromQueue(videoId: String) {
        _upNext.value = _upNext.value.filterNot { it.id == videoId }
        persistQueue()
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        val updated = PlaybackPolicy.reorderQueue(_upNext.value, fromIndex, toIndex)
        if (updated !== _upNext.value) {
            _upNext.value = updated
            persistQueue()
        }
    }

    fun clearQueue() {
        _upNext.value = emptyList()
        persistQueue()
    }

    fun playPlaylist(context: Context?, videos: List<VideoItem>, shuffle: Boolean = false) {
        if (videos.isEmpty()) return
        val list = if (shuffle) videos.shuffled() else videos
        playVideo(context, list.first())
        _upNext.value = list.drop(1)
        persistQueue()
    }

    fun playPrevious() {
        val pos = exoPlayer?.currentPosition ?: _currentPosition.value
        if (pos > 3_000L) {
            seekTo(0L)
            return
        }
        val prev = if (playedHistoryStack.isNotEmpty()) playedHistoryStack.removeLast() else null
        if (prev != null) {
            _currentVideo.value?.let { cur ->
                if (cur.id != prev.id) {
                    _upNext.value = listOf(cur) + _upNext.value.filterNot { it.id == cur.id || it.id == prev.id }
                    persistQueue()
                }
            }
            playVideo(null, prev, 0L, expand = _isPlayerExpanded.value, pushToPrevStack = false)
        } else {
            seekTo(0L)
        }
    }

    fun setAudioOnlyMode(enabled: Boolean) {
        _audioOnlyMode.value = enabled
        appContext?.getSharedPreferences("metube_prefs", Context.MODE_PRIVATE)?.edit()
            ?.putBoolean("audio_only_mode", enabled)?.apply()
        exoPlayer?.let { p ->
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, enabled || videoSuspendedForBackground)
                .build()
        }
    }

    fun setSponsorBlockEnabled(enabled: Boolean) {
        _sponsorBlockEnabled.value = enabled
        appContext?.getSharedPreferences("metube_prefs", Context.MODE_PRIVATE)?.edit()
            ?.putBoolean("sponsorblock_enabled", enabled)?.apply()
        if (!enabled) _sponsorSegments.value = emptyList()
    }

    fun setRydEnabled(enabled: Boolean) {
        _rydEnabled.value = enabled
        appContext?.getSharedPreferences("metube_prefs", Context.MODE_PRIVATE)?.edit()
            ?.putBoolean("ryd_enabled", enabled)?.apply()
        if (!enabled) _dislikeCountText.value = null
    }

    fun clearSponsorNotice() {
        _sponsorSkippedNotice.value = null
    }

    private val _liveHudEnabled = MutableStateFlow(false)
    val liveHudEnabled = _liveHudEnabled.asStateFlow()

    fun setLiveHudEnabled(enabled: Boolean) {
        _liveHudEnabled.value = enabled
        ExtractorPrefs.setLiveHudEnabled(enabled)
    }

    private val _hudState = MutableStateFlow(PlaybackHudState())
    val hudState = _hudState.asStateFlow()

    private var currentStream: ResolvedVideoStream? = null
    private var resumePositionMs: Long = 0L
    private var isOfflinePaused: Boolean = false
    private var currentTierId: String? = null
    private var failoverCount: Int = 0
    private var hasRetriedSameTier: Boolean = false
    private var decoderFallbackUsed: Boolean = false
    private var userQualityOverrideHeight: Int? = null
    private var decoderFallbackMaxHeight: Int? = null
    private var hasRenderedFirstFrameForStream: Boolean = false
    private var dashFailedForVideo: Boolean = false
    private val failedPrefetchIds = mutableSetOf<String>()
    private val storyboardSpecCache = ConcurrentHashMap<String, String>()
    private val storyboardAttemptedIds = ConcurrentHashMap.newKeySet<String>()
    private var abrSwitchesCount: Int = 0
    private var activeTrackLabel: String = "-"
    private var streamStartedAtMs: Long = 0L
    private var lastErrorCodeName: String = "-"
    private var currentResolution: String = "-"
    private var totalDroppedFrames: Int = 0
    private var playTappedAtMs: Long = 0L
    private var ttffMs: Long = 0L
    private var secondaryFetchedForId: String? = null
    private var prefetchedNextForId: String? = null

    private fun getOrCreateCache(ctx: Context): SimpleCache {
        mediaCache?.let { return it }
        val dir = File(ctx.applicationContext.cacheDir, "metube_media_cache")
        return SimpleCache(
            dir,
            LeastRecentlyUsedCacheEvictor(150L * 1024L * 1024L),
            StandaloneDatabaseProvider(ctx.applicationContext)
        ).also { mediaCache = it }
    }

    private fun wrapWithCache(ctx: Context, upstream: DataSource.Factory): DataSource.Factory {
        return CacheDataSource.Factory()
            .setCache(getOrCreateCache(ctx))
            .setUpstreamDataSourceFactory(upstream)
            .setCacheKeyFactory { ds ->
                MediaCacheKeyFactory.buildKeyOrNull(ds.uri.toString()) ?: ds.uri.toString()
            }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    fun getOrCreatePlayer(context: Context): ExoPlayer {
        this.appContext = context.applicationContext
_liveHudEnabled.value = ExtractorPrefs.isLiveHudEnabled()
        val prefs = context.applicationContext.getSharedPreferences("metube_prefs", Context.MODE_PRIVATE)
        _autoplayEnabled.value = prefs.getBoolean("autoplay_enabled", true)
        _audioOnlyMode.value = prefs.getBoolean("audio_only_mode", false)
        _sponsorBlockEnabled.value = false
        _rydEnabled.value = false
        _backgroundPlayEnabled.value = ExtractorPrefs.isBackgroundPlayDefault()
        _skipSilenceEnabled.value = ExtractorPrefs.isSkipSilenceEnabled()
        _dataSaverEnabled.value = ExtractorPrefs.isDataSaverEnabled()
        _extremeDataSaverEnabled.value = ExtractorPrefs.isExtremeDataSaverEnabled()
        if (_upNext.value.isEmpty()) {
            val savedQ = ExtractorPrefs.loadQueue()
            if (savedQ.isNotEmpty()) _upNext.value = savedQ
        }
        setupNetworkMonitor(context.applicationContext)
        if (exoPlayer == null) {
            val audioAttrs = AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .setUsage(C.USAGE_MEDIA)
                .build()

            val renderers = DefaultRenderersFactory(context.applicationContext)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                .setEnableDecoderFallback(true)

            val isExtremeSaver = ExtractorPrefs.isExtremeDataSaverEnabled()
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    if (isExtremeSaver) 6_000 else 15_000,
                    if (isExtremeSaver) 12_000 else 35_000,
                    1_000,
                    2_000
                )
                .setBackBuffer(if (isExtremeSaver) 8_000 else 30_000, true)
                .setTargetBufferBytes(if (isExtremeSaver) 8 * 1024 * 1024 else 48 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(isExtremeSaver)
                .build()

            val trackSelector = DefaultTrackSelector(context.applicationContext).apply {
                if (isExtremeSaver) {
                    setParameters(
                        buildUponParameters()
                            .setMaxVideoBitrate(PlaybackPolicy.maxVideoBitrateBps(true))
                            .setMaxVideoSize(426, 240)
                    )
                }
            }
            exoPlayer = ExoPlayer.Builder(context.applicationContext)
                .setTrackSelector(trackSelector)
                .setRenderersFactory(renderers)
                .setLoadControl(loadControl)
                .setAudioAttributes(audioAttrs, true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .setSeekBackIncrementMs(10_000L)
                .setSeekForwardIncrementMs(10_000L)
                .build()
                .apply {
                    skipSilenceEnabled = _skipSilenceEnabled.value
                    addListener(playerListener)
                    addAnalyticsListener(object : AnalyticsListener {
                        override fun onDroppedVideoFrames(
                            eventTime: AnalyticsListener.EventTime,
                            droppedFrames: Int,
                            elapsedMs: Long
                        ) {
                            totalDroppedFrames += droppedFrames
                        }
                        override fun onDownstreamFormatChanged(
                            eventTime: AnalyticsListener.EventTime,
                            mediaLoadData: MediaLoadData
                        ) {
                            val fmt = mediaLoadData.trackFormat
                            if (fmt != null && fmt.height > 0) {
                                val nextLabel = "${fmt.height}p (${fmt.bitrate / 1000}kbps)"
                                if (activeTrackLabel != "-" && activeTrackLabel != nextLabel) {
                                    abrSwitchesCount++
                                }
                                activeTrackLabel = nextLabel
                                updateHudSnapshot(exoPlayer?.playbackState ?: Player.STATE_READY)
                            }
                        }
                        override fun onBandwidthEstimate(
                            eventTime: AnalyticsListener.EventTime,
                            totalLoadTimeMs: Int,
                            totalBytesLoaded: Long,
                            bitrateEstimate: Long
                        ) {
                            _hudState.value = _hudState.value.copy(
                                bandwidthEstimateKbps = bitrateEstimate / 1000L
                            )
                        }
                    })
                    if (_audioOnlyMode.value) {
                        trackSelectionParameters = trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                            .build()
                    }
                }
        }
        return exoPlayer!!
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            _isPlaying.value = playing
            if (playing) {
                isOfflinePaused = false
                _playbackError.value = null
                startProgressLoop()
            } else {
                progressJob?.cancel()
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            val buffering = (state == Player.STATE_BUFFERING)
            _isBuffering.value = buffering
            stallDetector.onBufferingChanged(buffering, SystemClock.elapsedRealtime())
            if (buffering) {
                startWatchdog()
            } else {
                watchdogJob?.cancel()
                if (state == Player.STATE_READY) {
                    _isEnded.value = false
                    if (streamStartedAtMs == 0L) streamStartedAtMs = SystemClock.elapsedRealtime()
                    _duration.value = (exoPlayer?.duration ?: 0L).coerceAtLeast(0L)
                    _playbackError.value = null
                    _currentVideo.value?.let { triggerSecondaryFetchesAndPrefetch(it) }
                } else if (state == Player.STATE_ENDED) {
                    _isEnded.value = true
                    _currentVideo.value?.id?.let { resumePositions.remove(it) }
                    if (sleepAtEndOfVideo) {
                        sleepAtEndOfVideo = false
                        _sleepTimerRemainingSec.value = null
                        _isPlaying.value = false
                    } else if (_autoplayEnabled.value && _upNext.value.isNotEmpty() && !_loopEnabled.value) {
                        cancelUpNextCountdown()
                        countdownJob = scope.launch {
                            for (sec in 5 downTo 1) {
                                _upNextCountdownSec.value = sec
                                delay(1_000L)
                            }
                            _upNextCountdownSec.value = null
                            playNextUpNext()
                        }
                    } else {
                        _isPlaying.value = false
                    }
                }
            }
            updateHudSnapshot(state)
        }

        override fun onRenderedFirstFrame() {
            hasRenderedFirstFrameForStream = true
            _hasRenderedFirstFrame.value = true
            if (playTappedAtMs > 0L && ttffMs == 0L) {
                ttffMs = (SystemClock.elapsedRealtime() - playTappedAtMs).coerceAtLeast(1L)
                DiagnosticLogger.log("player", "TTFF", "First frame rendered in ${ttffMs}ms")
                updateHudSnapshot(exoPlayer?.playbackState ?: Player.STATE_READY)
            }
            _currentVideo.value?.let { triggerSecondaryFetchesAndPrefetch(it) }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                val dispW = (videoSize.width * videoSize.pixelWidthHeightRatio).toInt().coerceAtLeast(1)
                _videoAspect.value = Pair(dispW, videoSize.height)
                currentResolution = "${videoSize.width}x${videoSize.height}"
                val effH = minOf(videoSize.width, videoSize.height)
                if (userQualityOverrideHeight == null) {
                    when (currentStream) {
                        is ResolvedVideoStream.DashAdaptive -> _selectedQualityLabel.value = "Auto (${effH}p)"
                        is ResolvedVideoStream.HlsAdaptive -> _selectedQualityLabel.value = "Auto (${effH}p HLS)"
                        else -> {}
                    }
                }
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            applyCaptionSelection(tracks)
            var activeEffHeight: Int? = null
            val hlsHeights = mutableSetOf<Int>()
            for (g in tracks.groups) {
                if (g.type == C.TRACK_TYPE_VIDEO) {
                    for (i in 0 until g.length) {
                        val fmt = g.getTrackFormat(i)
                        val effH = effectiveTrackHeight(fmt.width, fmt.height)
                        if (effH >= 144) {
                            if (g.isTrackSelected(i)) activeEffHeight = effH
                            if (currentStream is ResolvedVideoStream.HlsAdaptive) hlsHeights.add(effH)
                        }
                    }
                }
            }
            if (activeEffHeight != null) {
                when (currentStream) {
                    is ResolvedVideoStream.DashAdaptive ->
                        _selectedQualityLabel.value = if (userQualityOverrideHeight == null) "Auto (${activeEffHeight}p)" else "${activeEffHeight}p (DASH)"
                    is ResolvedVideoStream.HlsAdaptive ->
                        _selectedQualityLabel.value = if (userQualityOverrideHeight == null) "Auto (${activeEffHeight}p HLS)" else "${activeEffHeight}p (HLS)"
                    else -> {}
                }
            }
            if (currentStream is ResolvedVideoStream.HlsAdaptive && hlsHeights.isNotEmpty()) {
                _availableQualities.value = hlsHeights.sortedDescending().map { h ->
                    VideoQualityOption(
                        height = h,
                        fps = 30,
                        label = "${h}p (HLS)",
                        videoUrl = "",
                        mimeType = MimeTypes.APPLICATION_M3U8,
                        averageBitrate = 0L,
                        codec = "HLS"
                    )
                }
            }
            if (currentStream is ResolvedVideoStream.HlsAdaptive) {
                val hlsAudio = LinkedHashMap<String, Pair<AudioTrackOption, Boolean>>()
                for (g in tracks.groups) {
                    if (g.type == C.TRACK_TYPE_AUDIO) {
                        for (i in 0 until g.length) {
                            val fmt = g.getTrackFormat(i)
                            val lang = fmt.language?.takeIf { it.isNotBlank() && it != "und" }
                            val rawLabel = fmt.label?.takeIf { it.isNotBlank() } ?: lang?.uppercase() ?: "Track ${i + 1}"
                            val key = lang ?: rawLabel
                            val selected = g.isTrackSelected(i)
                            val prev = hlsAudio[key]
                            if (prev == null || selected) {
                                hlsAudio[key] = AudioTrackOption(id = key, displayName = rawLabel, isDefault = i == 0) to selected
                            }
                        }
                    }
                }
                if (hlsAudio.size > 1) {
                    _availableAudioTracks.value = hlsAudio.values.map { it.first }
                    val active = hlsAudio.values.firstOrNull { it.second }?.first
                    if (active != null) {
                        _selectedAudioTrackId.value = active.id
                        _selectedAudioTrackLabel.value = active.displayName
                    }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                DiagnosticLogger.log("player", "LIVE_EDGE", "Behind live window, seeking to live edge")
                exoPlayer?.let { p ->
                    p.seekToDefaultPosition()
                    p.prepare()
                    p.playWhenReady = true
                }
                return
            }
            lastErrorCodeName = error.errorCodeName
            Log.w(TAG, "Player error: ${error.errorCodeName}")
            DiagnosticLogger.log("player", "ERROR", "ExoPlayer ${error.errorCodeName} on ${currentTierId ?: "none"}")
            _isPlaying.value = false
            watchdogJob?.cancel()
            stallDetector.onBufferingChanged(false, SystemClock.elapsedRealtime())
            handlePlaybackFailure(error)
        }
    }

    fun playVideo(context: Context?, video: VideoItem, startPosMs: Long = 0L, expand: Boolean = true, pushToPrevStack: Boolean = true) {
        context?.let { appContext = it.applicationContext }
        val ctx = appContext ?: return
        getOrCreatePlayer(ctx)

        retryJob?.cancel()
        cancelUpNextCountdown()
        val prevVideo = _currentVideo.value
        if (prevVideo != null && prevVideo.id != video.id) {
            val prevPos = exoPlayer?.currentPosition ?: _currentPosition.value
            val prevDur = _duration.value
            if (prevPos > 3_000L && (prevDur <= 0L || prevPos < prevDur - 5_000L)) {
                resumePositions[prevVideo.id] = prevPos
                if (prevDur > 0L) LibraryStore.saveWatchProgress(prevVideo.id, prevPos, prevDur)
            }
            if (pushToPrevStack) {
                if (playedHistoryStack.size >= 20) playedHistoryStack.removeFirst()
                playedHistoryStack.addLast(prevVideo)
            }
        }
        val savedPersistedMs = LibraryStore.getWatchProgress(video.id)?.let { wp ->
            if (wp.positionMs > 3_000L && wp.durationMs > 0L && wp.positionMs < wp.durationMs - 5_000L) wp.positionMs else 0L
        } ?: 0L
        val effectiveStartMs = if (startPosMs > 0L) startPosMs else (resumePositions[video.id] ?: savedPersistedMs)

        _hasRenderedFirstFrame.value = false
        _isEnded.value = false
        _currentVideo.value = video
        if (expand) _isPlayerExpanded.value = true
        _playbackError.value = null
        _isBuffering.value = true
        _currentPosition.value = effectiveStartMs
        resumePositionMs = effectiveStartMs
        val chKey = video.channelId.ifBlank { video.channelName }
        val savedChSpeed = ExtractorPrefs.getChannelSpeed(chKey)
        _channelSpeedLocked.value = savedChSpeed != null
        val targetSpeed = savedChSpeed ?: ExtractorPrefs.getDefaultSpeed()
        _playbackSpeed.value = targetSpeed
        exoPlayer?.playbackParameters = PlaybackParameters(targetSpeed)
        if (_upNext.value.any { it.id == video.id }) {
            _upNext.value = _upNext.value.filterNot { it.id == video.id }
            persistQueue()
        }
        failoverCount = 0
        hasRetriedSameTier = false
        decoderFallbackUsed = false
        userQualityOverrideHeight = null
        decoderFallbackMaxHeight = null
        hasRenderedFirstFrameForStream = false
        dashFailedForVideo = false
        exoPlayer?.let { p ->
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
                .setMinVideoSize(0, 0)
                .build()
        }
        abrSwitchesCount = 0
        activeTrackLabel = "-"
        AudioFormatPicker.preferAac = false
        AudioFormatPicker.preferredTrackId = null
        AudioFormatPicker.lastAvailableTracks = emptyList()
        _availableAudioTracks.value = emptyList()
        _selectedAudioTrackId.value = null
        _selectedAudioTrackLabel.value = "Original"
        VideoFormatPicker.preferH264 = false
        streamStartedAtMs = 0L
        lastErrorCodeName = "-"
        totalDroppedFrames = 0
        currentResolution = "-"
        stallDetector.reset(SystemClock.elapsedRealtime())
        isOfflinePaused = false
        storyboardAttemptedIds.remove(video.id)
        VideoStreamResolver.clearVideoMemory(video.id)
        LibraryStore.addToHistory(video)

        loadVideoStream(video, effectiveStartMs, preferHls = video.isLive)

        playTappedAtMs = SystemClock.elapsedRealtime()
        ttffMs = 0L
        secondaryFetchedForId = null
        prefetchedNextForId = null
        _videoDetails.value = VideoDetails()
        _comments.value = emptyList()
        _commentsNextToken.value = null
        _sponsorSegments.value = emptyList()
        _dislikeCountText.value = null
        _sponsorSkippedNotice.value = null
    }

    private fun triggerSecondaryFetchesAndPrefetch(video: VideoItem) {
        if (secondaryFetchedForId == video.id) return
        secondaryFetchedForId = video.id
        if (_sponsorBlockEnabled.value) {
            scope.launch {
                val segs = YouTubeVideoExtractor.fetchSponsorSegments(video.id)
                if (_currentVideo.value?.id == video.id) _sponsorSegments.value = segs
            }
        }
        if (_rydEnabled.value) {
            scope.launch {
                val dislikes = YouTubeVideoExtractor.fetchDislikeCount(video.id)
                if (_currentVideo.value?.id == video.id) _dislikeCountText.value = dislikes
            }
        }
        scope.launch {
            val rawRelated = YouTubeVideoExtractor.fetchRelatedVideos(video.id)
            val related = com.metube.player.data.network.RecommendationRanker.rankForYou(
                videos = rawRelated,
                history = LibraryStore.history.value,
                liked = LibraryStore.likedVideos.value,
                subscriptions = LibraryStore.subscriptions.value,
                notInterestedIds = LibraryStore.notInterestedIds.value,
                blockedChannels = LibraryStore.blockedChannels.value,
                dislikedIds = LibraryStore.dislikedIds.value,
                searchHistory = LibraryStore.searchHistory.value,
                watchLater = LibraryStore.watchLater.value,
                historyTimestamps = LibraryStore.historyTimestamps.value,
                watchProgress = LibraryStore.watchProgress.value
            )
            if (_currentVideo.value?.id == video.id) {
                _upNext.value = related
                val next = related.firstOrNull()
                if (next != null && PlaybackPolicy.shouldPrefetchStreams(ExtractorPrefs.isExtremeDataSaverEnabled()) && prefetchedNextForId != next.id && !failedPrefetchIds.contains(next.id) && !YouTubeVideoExtractor.isUnderPressure()) {
                    prefetchedNextForId = next.id
                    val prefetchHeight = EffectiveQualityPlanner.computeMaxHeight(
                        isUnmeteredWifi = isUnmeteredWifi(appContext),
                        isExpanded = _isPlayerExpanded.value,
                        userOverrideHeight = null
                    )
                    val prefetched = VideoStreamResolver.resolve(
                        videoId = next.id,
                        preferredMaxHeight = prefetchHeight,
                        preferHls = false,
                        isPrefetch = true
                    )
                    if (prefetched == null) {
                        failedPrefetchIds.add(next.id)
                    }
                }
            }
        }
        scope.launch {
            val details = YouTubeVideoExtractor.fetchVideoDetails(video.id)
            if (_currentVideo.value?.id == video.id) {
                _videoDetails.value = details
                _commentsNextToken.value = details.commentsToken
            }
        }
    }

    private fun loadVideoStream(video: VideoItem, startPosMs: Long, preferHls: Boolean, forceFresh: Boolean = false, targetTierId: String? = null) {
        val ctx = appContext ?: return
        retryJob?.cancel()
        playJob?.cancel()
        playJob = scope.launch {
            try {
                // 1. Check offline sandbox copy first
                val localFile = withContext(Dispatchers.IO) {
                    DownloadManager.downloadedVideos.value.find { it.id == video.id }
                        ?.localFilePath?.let { File(it) }
                        ?.takeIf { it.exists() && DownloadManager.isPathInStorage(ctx, it) }
                }

                val player = getOrCreatePlayer(ctx)
                if (localFile != null) {
                    val item = MediaItem.Builder()
                        .setUri(Uri.fromFile(localFile))
                        .setMediaId(video.id)
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(video.title)
                                .setDisplayTitle(video.title)
                                .setArtist(video.channelName)
                                .setSubtitle(video.channelName)
                                .build()
                        )
                        .build()
                    val dsFactory = DefaultDataSource.Factory(ctx)
                    val src = ProgressiveMediaSource.Factory(dsFactory).createMediaSource(item)
                    player.setMediaSource(src, startPosMs)
                    player.volume = computeNormalizedVolume(video.loudnessDb)
                    player.playbackParameters = PlaybackParameters(_playbackSpeed.value)
                    player.prepare()
                    player.playWhenReady = true
                    _selectedQualityLabel.value = video.qualityLabel
                    ensureMediaSessionBound(ctx)
                    try { ctx.startService(Intent(ctx, VideoPlaybackService::class.java)) } catch (_: Exception) {}
                    return@launch
                }

                val baseTargetHeight = EffectiveQualityPlanner.computeMaxHeight(
                    isUnmeteredWifi = isUnmeteredWifi(ctx),
                    isExpanded = _isPlayerExpanded.value,
                    userOverrideHeight = userQualityOverrideHeight
                )
                val dataSaverCapped = PlaybackPolicy.effectiveMaxHeight(
                    requestedHeight = baseTargetHeight,
                    dataSaverEnabled = ExtractorPrefs.isDataSaverEnabled(),
                    isUnmeteredWifi = isUnmeteredWifi(ctx),
                    extremeDataSaverEnabled = ExtractorPrefs.isExtremeDataSaverEnabled()
                )
                val effectiveTargetHeight = minOf(dataSaverCapped, decoderFallbackMaxHeight ?: Int.MAX_VALUE)
                _preferredMaxHeight.value = effectiveTargetHeight

                // 2. Resolve online stream
                var resolved = VideoStreamResolver.resolve(
                    videoId = video.id,
                    preferredMaxHeight = effectiveTargetHeight,
                    preferHls = preferHls,
                    forceFresh = forceFresh,
                    targetTierId = targetTierId,
                    allowDash = !dashFailedForVideo && !video.isLive
                )
                if (resolved == null && isNetworkAvailable(ctx)) {
                    delay(1000L)
                    resolved = VideoStreamResolver.resolve(
                        videoId = video.id,
                        preferredMaxHeight = effectiveTargetHeight,
                        preferHls = preferHls,
                        skipFailed = false,
                        forceFresh = true,
                        targetTierId = null,
                        allowDash = !dashFailedForVideo && !video.isLive
                    )
                }

                if (resolved == null) {
                    val http = VideoStreamResolver.lastHttpCode
                    val reason = VideoStreamResolver.lastFailureReason
                    val msg = when {
                        !isNetworkAvailable(ctx) -> "No network connection"
                        !isNetworkValidated(ctx) -> "Connected, waiting for internet validation"
                        http == 403 -> "HTTP 403 — client rejected"
                        http == 410 -> "HTTP 410 — URL expired"
                        http != null -> "HTTP $http — ${reason ?: "stream error"}"
                        !reason.isNullOrBlank() -> "Stream unavailable ($reason)"
                        else -> "All stream tiers failed"
                    }
                    enterRetryPause(msg, isNetworkIssue = true)
                    return@launch
                }

                prepareResolvedStream(ctx, video, resolved, startPosMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Stream load error: ${DiagnosticSanitizer.sanitize(e.message)}")
                enterRetryPause("Connection interrupted", isNetworkIssue = true)
            }
        }
    }

    private fun prepareResolvedStream(
        ctx: Context,
        video: VideoItem,
        resolved: ResolvedVideoStream,
        startPosMs: Long,
        autoPlay: Boolean = true
    ) {
        hasRenderedFirstFrameForStream = false
        val effectiveSpec = resolved.storyboardSpec?.takeIf { it.isNotBlank() } ?: storyboardSpecCache[video.id]
        val allowStoryboard = PlaybackPolicy.shouldFetchStoryboard(ExtractorPrefs.isExtremeDataSaverEnabled())
        _storyboardLevels.value = if (allowStoryboard) StoryboardParser.parseSpec(effectiveSpec) else emptyList()
        if (allowStoryboard && effectiveSpec.isNullOrBlank() && storyboardAttemptedIds.add(video.id)) {
            scope.launch {
                val spec = YouTubeVideoExtractor.fetchStoryboardSpec(video.id)
                if (!spec.isNullOrBlank()) {
                    storyboardSpecCache[video.id] = spec
                    if (_currentVideo.value?.id == video.id) {
                        _storyboardLevels.value = StoryboardParser.parseSpec(spec)
                    }
                }
            }
        }
        val player = getOrCreatePlayer(ctx)
        currentStream = resolved
        currentTierId = resolved.tierId
        _availableCaptions.value = resolved.captions
        val extractedTracks = AudioFormatPicker.lastAvailableTracks
        if (extractedTracks.isNotEmpty()) {
            _availableAudioTracks.value = extractedTracks
            val pickedId = AudioFormatPicker.preferredTrackId
            val matched = extractedTracks.firstOrNull { it.id == pickedId }
                ?: extractedTracks.firstOrNull { it.isDefault }
                ?: extractedTracks.first()
            _selectedAudioTrackId.value = matched.id
            _selectedAudioTrackLabel.value = matched.displayName
        }

        val rawVideoDs = YoutubeDataSource.Factory(streamOkHttp, resolved.userAgent, "video") {
            stallDetector.recordBytes(it, SystemClock.elapsedRealtime())
        }
        val rawAudioDs = YoutubeDataSource.Factory(streamOkHttp, resolved.userAgent, "audio") {
            stallDetector.recordBytes(it, SystemClock.elapsedRealtime())
        }
        val rawHlsDs = YoutubeDataSource.Factory(streamOkHttp, resolved.userAgent, "hls") {
            stallDetector.recordBytes(it, SystemClock.elapsedRealtime())
        }
        val videoDsFactory = if (video.isLive) rawVideoDs else wrapWithCache(ctx, rawVideoDs)
        val audioDsFactory = if (video.isLive) rawAudioDs else wrapWithCache(ctx, rawAudioDs)
        val hlsDsFactory = rawHlsDs // Do NOT cache HLS or live
        val mediaMeta = MediaMetadata.Builder()
            .setTitle(video.title)
            .setDisplayTitle(video.title)
            .setArtist(video.channelName)
            .setSubtitle(video.channelName)
            .apply { if (video.thumbnailUrl.isNotBlank()) setArtworkUri(Uri.parse(video.thumbnailUrl)) }
            .build()
        val subtitleDsFactory = PlainOkHttpDataSourceFactory(streamOkHttp, resolved.userAgent)
        val subSources = buildSubtitleConfigs(resolved.captions).map { subCfg ->
            SingleSampleMediaSource.Factory(subtitleDsFactory).createMediaSource(subCfg, C.TIME_UNSET)
        }
        val mediaSource: MediaSource

        when (resolved) {
            is ResolvedVideoStream.MergedProgressive -> {
                _availableQualities.value = resolved.availableQualities
                _selectedQualityLabel.value = resolved.selectedQuality.label
                UrlPolicy.verifyOrThrow(resolved.selectedQuality.videoUrl, PolicyScope.STREAM)
                UrlPolicy.verifyOrThrow(resolved.audioUrl, PolicyScope.STREAM)

                val vItem = MediaItem.Builder()
                    .setUri(Uri.parse(resolved.selectedQuality.videoUrl))
                    .setMediaId(video.id)
                    .setMediaMetadata(mediaMeta)
                    .build()
                val aItem = MediaItem.Builder()
                    .setUri(Uri.parse(resolved.audioUrl))
                    .build()

                val policy = MeTubeLoadErrorHandlingPolicy()
                val vSrc = ProgressiveMediaSource.Factory(videoDsFactory).setLoadErrorHandlingPolicy(policy).createMediaSource(vItem)
                val aSrc = ProgressiveMediaSource.Factory(audioDsFactory).setLoadErrorHandlingPolicy(policy).createMediaSource(aItem)
                mediaSource = MergingMediaSource(true, true, vSrc, aSrc, *subSources.toTypedArray())
            }

            is ResolvedVideoStream.DashAdaptive -> {
                _availableQualities.value = resolved.availableQualities
                _selectedQualityLabel.value = userQualityOverrideHeight?.let { "${it}p (DASH)" } ?: "Auto (DASH)"
                val parsedManifest = try {
                    DashManifestParser().parse(
                        Uri.parse("https://www.youtube.com/watch?v=${video.id}"),
                        resolved.mpdXml.byteInputStream()
                    )
                } catch (e: Exception) {
                    DiagnosticLogger.log("player", "DASH_FALLBACK", "MPD parse failed (${e.javaClass.simpleName}), falling back to progressive")
                    ResolvedStreamCache.invalidateVideo(video.id)
                    if (!dashFailedForVideo) {
                        dashFailedForVideo = true
                        loadVideoStream(video, startPosMs, preferHls = false, forceFresh = false)
                    } else {
                        enterRetryPause("MPD parse error", isNetworkIssue = false)
                    }
                    return
                }
                val rawDashDs = YoutubeDataSource.Factory(streamOkHttp, resolved.userAgent, "dash") {
                    stallDetector.recordBytes(it, SystemClock.elapsedRealtime())
                }
                val dashDsFactory = if (video.isLive) rawDashDs else wrapWithCache(ctx, rawDashDs)
                val dashSource = DashMediaSource.Factory(dashDsFactory)
                    .setLoadErrorHandlingPolicy(MeTubeLoadErrorHandlingPolicy())
                    .createMediaSource(parsedManifest)
                mediaSource = if (subSources.isNotEmpty()) {
                    MergingMediaSource(dashSource, *subSources.toTypedArray())
                } else {
                    dashSource
                }
                val capH = _preferredMaxHeight.value
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .setMaxVideoSize(Int.MAX_VALUE, capH)
                    .setMinVideoSize(0, userQualityOverrideHeight ?: 0)
                    .build()
            }

            is ResolvedVideoStream.HlsAdaptive -> {
                _availableQualities.value = emptyList()
                _selectedQualityLabel.value = "Auto (${_preferredMaxHeight.value}p HLS)"
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setMaxVideoSize(Int.MAX_VALUE, _preferredMaxHeight.value)
                    .build()
                UrlPolicy.verifyOrThrow(resolved.hlsUrl, PolicyScope.STREAM)

                val item = MediaItem.Builder()
                    .setUri(Uri.parse(resolved.hlsUrl))
                    .setMediaId(video.id)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .setMediaMetadata(mediaMeta)
                    .build()
                val hlsSrc = HlsMediaSource.Factory(hlsDsFactory).setLoadErrorHandlingPolicy(MeTubeLoadErrorHandlingPolicy()).createMediaSource(item)
                mediaSource = if (subSources.isNotEmpty()) {
                    MergingMediaSource(hlsSrc, *subSources.toTypedArray())
                } else {
                    hlsSrc
                }
            }
        }

        player.setMediaSource(mediaSource, startPosMs)
        player.volume = computeNormalizedVolume(resolved.loudnessDb)
        player.playbackParameters = PlaybackParameters(_playbackSpeed.value)
        player.prepare()
        player.playWhenReady = autoPlay

        // Start the service as a plain started service. Media3 promotes it to the foreground
        // (and posts the notification) itself once playback actually begins. Calling
        // startForegroundService() here crashed the app with
        // ForegroundServiceDidNotStartInTimeException whenever playback failed or stalled,
        // because the service then never called startForeground() within the OS deadline.
        ensureMediaSessionBound(ctx)
        try {
            ctx.startService(Intent(ctx, VideoPlaybackService::class.java))
        } catch (_: Exception) {}
    }

    private fun buildSubtitleConfigs(captions: List<CaptionTrack>): List<MediaItem.SubtitleConfiguration> =
        captions.map { cap ->
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(cap.baseUrl))
                .setMimeType(MimeTypes.TEXT_VTT)
                .setLanguage(cap.languageCode)
                .setLabel(cap.name)
                .build()
        }

    private fun effectiveTrackHeight(width: Int, height: Int): Int {
        return if (width > 0 && height > 0) minOf(width, height) else height
    }

    fun selectQuality(quality: VideoQualityOption) {
        val video = _currentVideo.value ?: return
        val ctx = appContext ?: return
        val cappedHeight = minOf(quality.height, decoderFallbackMaxHeight ?: Int.MAX_VALUE)
        userQualityOverrideHeight = cappedHeight
        _preferredMaxHeight.value = cappedHeight
        val stream = currentStream
        if (stream is ResolvedVideoStream.DashAdaptive) {
            exoPlayer?.let { p ->
                var bestGroup: androidx.media3.common.TrackGroup? = null
                var bestIdx = -1
                var bestEffH = 0
                var bestDiff = Int.MAX_VALUE
                var bestSupported = false

                for (group in p.currentTracks.groups) {
                    if (group.type != C.TRACK_TYPE_VIDEO) continue
                    for (i in 0 until group.length) {
                        val fmt = group.getTrackFormat(i)
                        val effH = effectiveTrackHeight(fmt.width, fmt.height)
                        if (effH <= 0 || effH > (decoderFallbackMaxHeight ?: Int.MAX_VALUE)) continue
                        val mime = fmt.codecs ?: fmt.sampleMimeType ?: "video/avc"
                        val fps = fmt.frameRate.toInt().takeIf { it > 0 } ?: 30
                        val supported = CodecCapabilityChecker.isFormatSupportedForDevice(
                            mime = mime,
                            width = fmt.width,
                            height = fmt.height,
                            fps = fps,
                            preferH264Only = VideoFormatPicker.preferH264
                        )
                        val diff = kotlin.math.abs(effH - cappedHeight)
                        val better = when {
                            bestIdx < 0 -> true
                            supported && !bestSupported -> true
                            supported == bestSupported && effH <= cappedHeight && bestEffH > cappedHeight -> true
                            supported == bestSupported && (effH <= cappedHeight) == (bestEffH <= cappedHeight) && diff < bestDiff -> true
                            else -> false
                        }
                        if (better) {
                            bestGroup = group.mediaTrackGroup
                            bestIdx = i
                            bestEffH = effH
                            bestDiff = diff
                            bestSupported = supported
                        }
                    }
                }

                val builder = p.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
                    .setMinVideoSize(0, 0)
                if (bestGroup != null && bestIdx >= 0) {
                    builder.setOverrideForType(TrackSelectionOverride(bestGroup, bestIdx))
                    _selectedQualityLabel.value = "${bestEffH}p (DASH)"
                } else {
                    builder.setMaxVideoSize(Int.MAX_VALUE, cappedHeight)
                    _selectedQualityLabel.value = "${cappedHeight}p (DASH)"
                }
                p.trackSelectionParameters = builder.build()
            }
            return
        }
        if (stream is ResolvedVideoStream.HlsAdaptive) {
            _selectedQualityLabel.value = "${cappedHeight}p (HLS)"
            exoPlayer?.let { p ->
                val minH = (cappedHeight * 0.75f).toInt().coerceAtLeast(0)
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .setMaxVideoSize(Int.MAX_VALUE, cappedHeight)
                    .setMinVideoSize(0, minH)
                    .build()
            }
            return
        }
        val prog = stream as? ResolvedVideoStream.MergedProgressive ?: return
        val effectiveOpt = VideoFormatPicker.pickForTargetHeight(prog.availableQualities, cappedHeight) ?: quality
        val pos = (exoPlayer?.currentPosition ?: _currentPosition.value).coerceAtLeast(0L)
        val wasPlaying = exoPlayer?.playWhenReady == true
        val updated = prog.copy(selectedQuality = effectiveOpt)
        prepareResolvedStream(ctx, video, updated, pos, autoPlay = wasPlaying)
    }

    fun selectAutoQuality() {
        val video = _currentVideo.value ?: return
        val ctx = appContext ?: return
        userQualityOverrideHeight = null
        val capH = EffectiveQualityPlanner.computeMaxHeight(
            isUnmeteredWifi = isUnmeteredWifi(ctx),
            isExpanded = _isPlayerExpanded.value,
            userOverrideHeight = null
        ).let { minOf(it, decoderFallbackMaxHeight ?: Int.MAX_VALUE) }
        _preferredMaxHeight.value = capH
        val stream = currentStream
        when (stream) {
            is ResolvedVideoStream.DashAdaptive -> {
                _selectedQualityLabel.value = "Auto (DASH)"
                exoPlayer?.let { p ->
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                        .setMaxVideoSize(Int.MAX_VALUE, capH)
                        .setMinVideoSize(0, 0)
                        .build()
                }
            }
            is ResolvedVideoStream.HlsAdaptive -> {
                _selectedQualityLabel.value = "Auto (${capH}p HLS)"
                exoPlayer?.let { p ->
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                        .setMaxVideoSize(Int.MAX_VALUE, capH)
                        .setMinVideoSize(0, 0)
                        .build()
                }
            }
            is ResolvedVideoStream.MergedProgressive -> {
                val best = VideoFormatPicker.pickForTargetHeight(stream.availableQualities, capH) ?: return
                val pos = (exoPlayer?.currentPosition ?: _currentPosition.value).coerceAtLeast(0L)
                val wasPlaying = exoPlayer?.playWhenReady == true
                prepareResolvedStream(ctx, video, stream.copy(selectedQuality = best), pos, autoPlay = wasPlaying)
            }
            null -> {}
        }
    }

    fun prefetchVideo(video: VideoItem) {
        if (video.isLive || video.id.isBlank() || failedPrefetchIds.contains(video.id)) return
        scope.launch {
            runCatching {
                val h = EffectiveQualityPlanner.computeMaxHeight(
                    isUnmeteredWifi = isUnmeteredWifi(appContext),
                    isExpanded = true,
                    userOverrideHeight = null
                )
                val res = VideoStreamResolver.resolve(
                    videoId = video.id,
                    preferredMaxHeight = h,
                    preferHls = false,
                    isPrefetch = true
                )
                if (res == null) failedPrefetchIds.add(video.id)
            }
        }
    }

    fun switchToAutoHls() {
        val video = _currentVideo.value ?: return
        val pos = (exoPlayer?.currentPosition ?: _currentPosition.value).coerceAtLeast(0L)
        loadVideoStream(video, pos, preferHls = true)
    }

    fun selectAudioTrack(track: AudioTrackOption?) {
        val targetId = track?.id
        _selectedAudioTrackId.value = targetId
        _selectedAudioTrackLabel.value = track?.displayName ?: "Original"
        AudioFormatPicker.preferredTrackId = targetId

        if (currentStream is ResolvedVideoStream.HlsAdaptive) {
            val player = exoPlayer ?: return
            val tracks = player.currentTracks
            val builder = player.trackSelectionParameters.buildUpon()
            if (targetId == null) {
                builder.clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                player.trackSelectionParameters = builder.build()
                return
            }
            for (g in tracks.groups) {
                if (g.type == C.TRACK_TYPE_AUDIO) {
                    for (i in 0 until g.length) {
                        val fmt = g.getTrackFormat(i)
                        val lang = fmt.language?.takeIf { it.isNotBlank() && it != "und" }
                        val rawLabel = fmt.label?.takeIf { it.isNotBlank() } ?: lang?.uppercase() ?: "Track ${i + 1}"
                        val key = lang ?: rawLabel
                        if (key == targetId || fmt.language == targetId) {
                            builder.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                            player.trackSelectionParameters = builder.build()
                            return
                        }
                    }
                }
            }
            return
        }

        val video = _currentVideo.value ?: return
        val pos = (exoPlayer?.currentPosition ?: _currentPosition.value).coerceAtLeast(0L)
        loadVideoStream(video, pos, preferHls = false, forceFresh = true)
    }

    fun selectCaption(languageCode: String?) {
        _selectedCaptionLang.value = languageCode
        exoPlayer?.currentTracks?.let { applyCaptionSelection(it) }
    }

    private fun applyCaptionSelection(tracks: Tracks) {
        val player = exoPlayer ?: return
        val targetLang = _selectedCaptionLang.value
        val builder = player.trackSelectionParameters.buildUpon()
        if (targetLang == null) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            for (group in tracks.groups) {
                if (group.type == C.TRACK_TYPE_TEXT) {
                    for (i in 0 until group.length) {
                        val fmt = group.getTrackFormat(i)
                        if (fmt.language == targetLang) {
                            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                            player.trackSelectionParameters = builder.build()
                            return
                        }
                    }
                }
            }
        }
        player.trackSelectionParameters = builder.build()
    }

    private fun computeNormalizedVolume(loudnessDb: Float?): Float {
        return if (loudnessDb != null && loudnessDb > 0f) {
            Math.pow(10.0, (-loudnessDb / 20.0)).toFloat().coerceIn(0.25f, 1.0f)
        } else {
            1.0f
        }
    }

    fun togglePlayPause() {
        val p = exoPlayer ?: appContext?.let { getOrCreatePlayer(it) } ?: return
        if (_playbackError.value != null) {
            retryCurrentVideo()
            return
        }
        val curVid = _currentVideo.value
        if (p.mediaItemCount == 0 && curVid != null) {
            loadVideoStream(curVid, _currentPosition.value, preferHls = false)
            return
        }
        if (p.playbackState == Player.STATE_ENDED) {
            p.seekTo(0)
            p.play()
        } else if (p.isPlaying) {
            p.pause()
            saveSessionSnapshot()
        } else {
            p.play()
        }
    }

    fun restoreLastSessionIfIdle(context: Context) {
        if (_currentVideo.value != null) return
        val restored = ExtractorPrefs.loadLastSession() ?: return
        val (video, posMs) = restored
        appContext = context.applicationContext
        getOrCreatePlayer(context)
        _currentVideo.value = video
        _currentPosition.value = posMs
        resumePositionMs = posMs
        _isPlayerExpanded.value = false
        _isPlaying.value = false
    }

    private fun saveSessionSnapshot() {
        val v = _currentVideo.value ?: return
        val pos = exoPlayer?.currentPosition ?: _currentPosition.value
        val dur = _duration.value
        ExtractorPrefs.saveLastSession(v, pos, dur)
    }

    fun setScrubbing(scrubbing: Boolean) {
        exoPlayer?.setSeekParameters(if (scrubbing) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
    }

    fun seekTo(ms: Long) {
        val dur = _duration.value
        val clamped = if (dur > 0L) ms.coerceIn(0L, dur) else ms.coerceAtLeast(0L)
        exoPlayer?.seekTo(clamped)
        _currentPosition.value = clamped
    }

    fun seekToLiveEdge() {
        exoPlayer?.let { p ->
            p.seekToDefaultPosition()
            p.playWhenReady = true
        }
    }

    fun seekBy(deltaMs: Long) {
        val current = exoPlayer?.currentPosition ?: _currentPosition.value
        seekTo(current + deltaMs)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = PlaybackPolicy.clampSpeed(speed)
        _playbackSpeed.value = clamped
        exoPlayer?.playbackParameters = PlaybackParameters(clamped)
        if (_channelSpeedLocked.value) {
            val chKey = _currentVideo.value?.let { it.channelId.ifBlank { it.channelName } }.orEmpty()
            if (chKey.isNotBlank()) ExtractorPrefs.setChannelSpeed(chKey, clamped)
        }
    }

    fun cyclePlaybackSpeed(): Float {
        val next = PlaybackPolicy.nextSpeedPreset(_playbackSpeed.value)
        setPlaybackSpeed(next)
        return next
    }

    fun setSkipSilence(enabled: Boolean) {
        _skipSilenceEnabled.value = enabled
        ExtractorPrefs.setSkipSilenceEnabled(enabled)
        exoPlayer?.skipSilenceEnabled = enabled
    }

    fun setDataSaverEnabled(enabled: Boolean) {
        _dataSaverEnabled.value = enabled
        ExtractorPrefs.setDataSaverEnabled(enabled)
    }

    fun setExtremeDataSaverEnabled(enabled: Boolean) {
        _extremeDataSaverEnabled.value = enabled
        ExtractorPrefs.setExtremeDataSaverEnabled(enabled)
        if (enabled) {
            _dataSaverEnabled.value = true
            ExtractorPrefs.setDataSaverEnabled(true)
            _storyboardLevels.value = emptyList()
        }
        val ts = exoPlayer?.trackSelector as? DefaultTrackSelector
        if (ts != null) {
            val b = ts.buildUponParameters()
                .setMaxVideoBitrate(PlaybackPolicy.maxVideoBitrateBps(enabled))
            if (enabled) {
                b.setMaxVideoSize(426, 240)
            } else {
                b.clearVideoSizeConstraints()
            }
            ts.setParameters(b)
        }
    }

    fun setChannelSpeedLocked(locked: Boolean) {
        val chKey = _currentVideo.value?.let { it.channelId.ifBlank { it.channelName } }.orEmpty()
        if (chKey.isBlank()) return
        _channelSpeedLocked.value = locked
        ExtractorPrefs.setChannelSpeed(chKey, if (locked) _playbackSpeed.value else null)
    }

    fun setPlayerExpanded(expanded: Boolean) {
        if (expanded) skipPlayerExitAnim = false
        _isPlayerExpanded.value = expanded
    }

    fun setFullscreen(fullscreen: Boolean) {
        _isFullscreen.value = fullscreen
    }

    fun setPipTransitioning(transitioning: Boolean) {
        _isTransitioningToPip.value = transitioning
    }

    fun setBackgroundPlay(enabled: Boolean) {
        _backgroundPlayEnabled.value = enabled
    }

    /**
     * Set right before the player sheet is minimized by a gesture/button that has already
     * animated the sheet off-screen itself, so the host must not run a second exit animation.
     */
    @Volatile var skipPlayerExitAnim = false

    private var videoSuspendedForBackground = false

    /**
     * Called from Activity.onStop (screen locked, app backgrounded).
     * The video Surface is destroyed at this point. Leaving the video renderer enabled makes many
     * hardware decoders stall or error, which stops playback on the lock screen. We disable the
     * video track (audio keeps playing through the foreground media service) and restore it in
     * [onAppForegrounded].
     */
    fun onAppBackgrounded() {
        saveSessionSnapshot()
        val p = exoPlayer ?: return
        if (_currentVideo.value == null) return
        if (!_backgroundPlayEnabled.value) {
            if (p.playWhenReady) p.pause()
            watchdogJob?.cancel()
            progressJob?.cancel()
            return
        }
        if (!_audioOnlyMode.value && !videoSuspendedForBackground) {
            val wasPlaying = p.playWhenReady
            videoSuspendedForBackground = true
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .build()
            // Keep audio running smoothly if screen locked while in PiP or foreground
            if (wasPlaying && !p.playWhenReady) p.playWhenReady = true
        }
    }

    /** Called from Activity.onStart: bring the video track back (unless audio-only is on). */
    fun onAppForegrounded() {
        val p = exoPlayer ?: return
        if (videoSuspendedForBackground) {
            videoSuspendedForBackground = false
            if (!_audioOnlyMode.value) {
                p.trackSelectionParameters = p.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                    .build()
            }
        }
    }

    private val _videoAspect = MutableStateFlow(Pair(16, 9))
    /** Real display aspect of the current video (w to h), used for the system PiP window. */
    val videoAspect = _videoAspect.asStateFlow()

    fun playNextUpNext() {
        val next = _upNext.value.firstOrNull() ?: return
        playVideo(null, next, 0L, expand = _isPlayerExpanded.value)
    }

    fun tryNextSource() {
        val video = _currentVideo.value ?: return
        _playbackError.value = null
        isOfflinePaused = false
        failoverCount = 0
        hasRetriedSameTier = false
        VideoStreamResolver.clearVideoMemory(video.id)
        val pos = _currentPosition.value.coerceAtLeast(resumePositionMs)
        loadVideoStream(video, pos, preferHls = true, forceFresh = true)
    }

    fun getDiagnosticsSummary(): String {
        val v = _currentVideo.value
        return ErrorFormatter.buildDiagnosticsText(
            videoId = v?.id ?: "none",
            rawError = _playbackError.value,
            tierId = currentTierId,
            qualityLabel = _selectedQualityLabel.value
        )
    }

    fun retryCurrentVideo() {
        val video = _currentVideo.value ?: return
        _playbackError.value = null
        isOfflinePaused = false
        failoverCount = 0
        hasRetriedSameTier = false
        streamStartedAtMs = 0L
        stallDetector.reset(SystemClock.elapsedRealtime())
        storyboardAttemptedIds.remove(video.id)
        VideoStreamResolver.clearVideoMemory(video.id)
        val pos = _currentPosition.value.coerceAtLeast(resumePositionMs)
        loadVideoStream(video, pos, preferHls = false)
    }

    fun stopPlayback() {
        ExtractorPrefs.clearLastSession()
        _currentVideo.value?.let { v ->
            val pos = exoPlayer?.currentPosition ?: _currentPosition.value
            val dur = _duration.value
            if (pos > 3_000L && (dur <= 0L || pos < dur - 5_000L)) {
                resumePositions[v.id] = pos
                if (dur > 0L) LibraryStore.saveWatchProgress(v.id, pos, dur)
            }
        }
        cancelUpNextCountdown()
        setSleepTimerMinutes(null)
        retryJob?.cancel()
        playJob?.cancel()
        progressJob?.cancel()
        watchdogJob?.cancel()
        videoSuspendedForBackground = false
        resumePositionMs = 0L
        _currentVideo.value = null
        _currentPosition.value = 0L
        _bufferedPosition.value = 0L
        _duration.value = 0L
        _isEnded.value = false
        _isPlaying.value = false
        _isBuffering.value = false
        _playbackError.value = null
        _availableQualities.value = emptyList()
        _selectedQualityLabel.value = ""
        _availableAudioTracks.value = emptyList()
        _selectedAudioTrackId.value = null
        _selectedAudioTrackLabel.value = "Original"
        _isPlayerExpanded.value = false
        _isFullscreen.value = false
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
    }

    private fun extractHttpStatusCode(error: PlaybackException): Int? {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is YtHttpException) return cur.code
            if (cur is HttpDataSource.InvalidResponseCodeException) return cur.responseCode
            cur = cur.cause
        }
        return null
    }

    private fun isEofOrTimeoutError(error: PlaybackException): Boolean {
        if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
        ) return true
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is java.io.EOFException || cur is java.net.SocketTimeoutException) return true
            cur = cur.cause
        }
        return false
    }

    private fun handlePlaybackFailure(error: PlaybackException) {
        val video = _currentVideo.value ?: return
        val ctx = appContext ?: return
        val pos = (exoPlayer?.currentPosition ?: _currentPosition.value).coerceAtLeast(resumePositionMs)
        resumePositionMs = pos

        if (!isNetworkAvailable(ctx)) {
            enterRetryPause("No network connection", isNetworkIssue = true)
            return
        }

        val isDashParseOrUnsupported =
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
        if (currentStream is ResolvedVideoStream.DashAdaptive && !dashFailedForVideo &&
            (!hasRenderedFirstFrameForStream || isDashParseOrUnsupported)
        ) {
            dashFailedForVideo = true
            DiagnosticLogger.log("player", "DASH_FALLBACK", "DASH failed (${error.errorCodeName}, firstFrame=$hasRenderedFirstFrameForStream), falling back to progressive Tier 1")
            ResolvedStreamCache.invalidateVideo(video.id)
            loadVideoStream(video, pos, preferHls = false, forceFresh = false)
            return
        }

        val httpCode = extractHttpStatusCode(error)
        val eofOrTimeout = isEofOrTimeoutError(error)
        val playedLong = streamStartedAtMs > 0L && (SystemClock.elapsedRealtime() - streamStartedAtMs) > 60_000L
        if (playedLong) {
            failoverCount = 0
            hasRetriedSameTier = false
            streamStartedAtMs = 0L
        }

        val decision = FailoverEngine.evaluatePlaybackError(
            errorCode = error.errorCode,
            httpStatusCode = httpCode,
            isEofOrTimeout = eofOrTimeout,
            hasRetriedSameClient = hasRetriedSameTier,
            failoverCount = failoverCount,
            maxFailovers = 2,
            playedLong = playedLong
        )

        val tier = currentTierId ?: "unknown"
        when (decision.action) {
            FailoverDecision.Action.RETRY_SAME_TIER_FRESH -> {
                hasRetriedSameTier = true
                DiagnosticLogger.log("player", "RETRY_SAME", "HTTP ${httpCode ?: error.errorCodeName} on $tier, retrying fresh at ${pos}ms (backoff=${decision.backoffMs}ms)")
                _isBuffering.value = true
                retryJob?.cancel()
                retryJob = scope.launch {
                    if (decision.backoffMs > 0L) delay(decision.backoffMs)
                    retryJob = null
                    if (_currentVideo.value?.id == video.id) {
                        loadVideoStream(video, pos, preferHls = tier != ClientHealthRegistry.CLIENT_VISIONOS_PROG && tier != ClientHealthRegistry.CLIENT_VISIONOS_DASH, forceFresh = true, targetTierId = tier)
                    }
                }
            }
            FailoverDecision.Action.DECODER_FALLBACK -> {
                val exoErr = error as? ExoPlaybackException
                val isAudioErr = exoErr?.rendererFormat?.sampleMimeType?.let { MimeTypes.isAudio(it) }
                    ?: ((error.cause?.message ?: error.message ?: "").lowercase().let { it.contains("audio") || it.contains("opus") })
                DiagnosticLogger.log("player", "DECODER_ERR", "Decoder error ${error.errorCodeName} (audio=$isAudioErr) on $tier")
                if (!decoderFallbackUsed) {
                    decoderFallbackUsed = true
                    if (isAudioErr) {
                        AudioFormatPicker.preferAac = true
                    } else {
                        VideoFormatPicker.preferH264 = true
                        val steppedDown = if (_preferredMaxHeight.value > 720) 720 else 480
                        decoderFallbackMaxHeight = steppedDown
                        _preferredMaxHeight.value = steppedDown
                    }
                    storyboardAttemptedIds.remove(video.id)
        VideoStreamResolver.clearVideoMemory(video.id)
                    loadVideoStream(video, pos, preferHls = false, forceFresh = true, targetTierId = tier)
                } else {
                    enterRetryPause("Decoder error: ${error.errorCodeName}", isNetworkIssue = false)
                }
            }
            FailoverDecision.Action.FAILOVER_NEXT_TIER -> {
                failoverCount++
                if (decision.markVideoTierFailed && currentTierId != null) {
                    VideoStreamResolver.markTierFailedForVideo(video.id, currentTierId!!)
                }
                if (decision.blameCircuitBreaker && currentTierId != null) {
                    TierCircuitBreaker.recordFailure(VideoStreamResolver.canonicalTierId(currentTierId!!))
                }
                DiagnosticLogger.log("player", "FAILOVER", "Failing over from $tier (HTTP=${httpCode ?: "-"}, err=${error.errorCodeName}) at ${pos}ms")
                _isBuffering.value = true
                loadVideoStream(video, pos, preferHls = true, forceFresh = true, targetTierId = null)
            }
            FailoverDecision.Action.NONE -> {
                val msg = when (httpCode) {
                    403 -> "HTTP 403 — client rejected ($tier)"
                    410 -> "HTTP 410 — URL expired ($tier)"
                    null -> if (eofOrTimeout) "Stream stalled / timed out ($tier)" else "Playback error: ${error.errorCodeName} ($tier)"
                    else -> "HTTP $httpCode ($tier)"
                }
                enterRetryPause(msg, isNetworkIssue = true)
            }
        }
    }

    private fun enterRetryPause(reason: String, isNetworkIssue: Boolean) {
        _isBuffering.value = false
        _isPlaying.value = false
        watchdogJob?.cancel()
        val cur = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
        if (cur > 0L) {
            resumePositionMs = cur
            _currentPosition.value = cur
        }
        isOfflinePaused = isNetworkIssue
        _playbackError.value = reason
        _currentVideo.value?.let { VideoStreamResolver.clearVideoMemory(it.id) }
        updateHudSnapshot(exoPlayer?.playbackState ?: Player.STATE_IDLE)
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive && _isBuffering.value) {
                delay(2_000L)
                if (exoPlayer?.playWhenReady != true) continue
                val now = SystemClock.elapsedRealtime()
                if (stallDetector.isStalled(now)) {
                    val video = _currentVideo.value ?: break
                    val pos = (exoPlayer?.currentPosition ?: _currentPosition.value).coerceAtLeast(resumePositionMs)
                    val tier = currentTierId ?: "unknown"
                    DiagnosticLogger.log("player", "STALL", "Zero byte progress for ${STALL_THRESHOLD_MS / 1000}s on $tier")
                    if (!isNetworkAvailable(appContext)) {
                        enterRetryPause("No network connection", isNetworkIssue = true)
                    } else if (!hasRetriedSameTier) {
                        hasRetriedSameTier = true
                        loadVideoStream(video, pos, preferHls = tier != ClientHealthRegistry.CLIENT_VISIONOS_PROG && tier != ClientHealthRegistry.CLIENT_VISIONOS_DASH, forceFresh = true, targetTierId = tier)
                    } else if (failoverCount < 2) {
                        failoverCount++
                        currentTierId?.let { VideoStreamResolver.markTierFailedForVideo(video.id, it) }
                        loadVideoStream(video, pos, preferHls = true, forceFresh = true, targetTierId = null)
                    } else {
                        enterRetryPause("Stream stalled — no bytes received ($tier)", isNetworkIssue = true)
                    }
                    break
                }
            }
        }
    }

    private fun updateHudSnapshot(state: Int = exoPlayer?.playbackState ?: Player.STATE_IDLE) {
        val p = exoPlayer
        val stateName = when (state) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> if (p?.isPlaying == true) "PLAYING" else "PAUSED"
            Player.STATE_ENDED -> "ENDED"
            else -> "UNKNOWN"
        }
        val bitrate = ((currentStream as? ResolvedVideoStream.MergedProgressive)?.selectedQuality?.averageBitrate
            ?: p?.videoFormat?.bitrate?.toLong()?.takeIf { it > 0L } ?: 0L).div(1000L).toInt()
        _hudState.value = _hudState.value.copy(
            tierId = currentTierId ?: "-",
            resolution = currentResolution,
            bitrateKbps = bitrate,
            bufferedMs = (p?.bufferedPosition?.minus(p.currentPosition) ?: 0L).coerceAtLeast(0L),
            droppedFrames = totalDroppedFrames,
            playerState = stateName,
            lastErrorCodeName = lastErrorCodeName,
            failoverCount = failoverCount,
            ttffMs = ttffMs,
            abrSwitches = abrSwitchesCount,
            activeTrackLabel = activeTrackLabel
        )
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                exoPlayer?.let { p ->
                    val pos = p.currentPosition.coerceAtLeast(0L)
                    _currentPosition.value = pos
                    _bufferedPosition.value = p.bufferedPosition.coerceAtLeast(0L)
                    if (p.duration > 0L) _duration.value = p.duration
                    val nowMs = SystemClock.elapsedRealtime()
                    if (p.isPlaying && p.duration > 0L && pos > 3_000L && nowMs - lastSavedWatchProgressAtMs >= 10_000L) {
                        lastSavedWatchProgressAtMs = nowMs
                        _currentVideo.value?.id?.let { vid ->
                            LibraryStore.saveWatchProgress(vid, pos, p.duration)
                        }
                    }
                    updateHudSnapshot(p.playbackState)
                    if (_sponsorBlockEnabled.value && p.isPlaying) {
                        val hit = _sponsorSegments.value.firstOrNull { pos >= it.startMs && pos < it.endMs - 500L }
                        if (hit != null) {
                            p.seekTo(hit.endMs)
                            _sponsorSkippedNotice.value = "Skipped ${hit.category}"
                        }
                    }
                }
                delay(400L)
            }
        }
    }

    private fun setupNetworkMonitor(context: Context) {
        if (networkCallbackRegistered) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scope.launch {
                        delay(800L)
                        if (isOfflinePaused && _currentVideo.value != null && !_isPlaying.value) {
                            retryCurrentVideo()
                        }
                    }
                }
            })
            networkCallbackRegistered = true
        } catch (_: Exception) {}
    }

    private fun isUnmeteredWifi(context: Context?): Boolean {
        val ctx = context ?: return true
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } catch (_: Exception) {
            true
        }
    }

    private fun isNetworkAvailable(context: Context?): Boolean {
        val ctx = context ?: return true
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private fun isNetworkValidated(context: Context?): Boolean {
        val ctx = context ?: return true
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            true
        }
    }

    fun loadComments(reset: Boolean = false) {
        val token = _commentsNextToken.value ?: return
        if (_isLoadingComments.value) return
        val vid = _currentVideo.value?.id ?: return
        _isLoadingComments.value = true
        scope.launch {
            try {
                val (list, next) = YouTubeVideoExtractor.fetchComments(token)
                if (_currentVideo.value?.id == vid) {
                    _comments.value = if (reset) list else (_comments.value + list).distinctBy { it.id }
                    _commentsNextToken.value = next
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Comments load failed: ${DiagnosticSanitizer.sanitize(e.message)}")
            } finally {
                _isLoadingComments.value = false
            }
        }
    }

}
