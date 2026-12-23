package com.metube.player.player

import com.metube.player.data.local.ExtractorPrefs

import android.content.Context
import android.os.SystemClock
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.metube.player.data.model.ResolvedVideoStream
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.PolicyScope
import com.metube.player.data.network.SecureHttp
import com.metube.player.data.network.UrlPolicy
import com.metube.player.data.network.VideoStreamResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Dedicated 2-player pre-buffered ExoPlayer pool for vertical Shorts playback.
 * Swaps activePlayer <-> preloadedPlayer on swipe for near-instant start,
 * exposes position/duration for the bottom scrubber, and pauses VideoPlayerManager.
 */
@OptIn(UnstableApi::class)
object ShortsPlayerManager {

    private var activePlayer: ExoPlayer? = null
    private var preloadedPlayer: ExoPlayer? = null
    private var preloadedVideoId: String? = null
    private var appContext: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var playJob: Job? = null
    private var prefetchJob: Job? = null
    private var progressJob: Job? = null
    private var watchdogJob: Job? = null
    private val stallDetector = StallDetector(StallDetector.DEFAULT_STALL_THRESHOLD_MS)
    private var currentVideoId: String? = null
    private var currentVideoItem: VideoItem? = null
    private var currentNextShorts: List<VideoItem> = emptyList()
    private val retriedHlsIds = HashSet<String>()

    private val streamOkHttp = SecureHttp.newBuilder(PolicyScope.STREAM)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    private val _activePlayerFlow = MutableStateFlow<ExoPlayer?>(null)
    val activePlayerFlow = _activePlayerFlow.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying = _isPlaying.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering = _isBuffering.asStateFlow()

    private val _currentPosition = MutableStateFlow(0L)
    val currentPosition = _currentPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration = _duration.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    private val _autoAdvance = MutableStateFlow(false)
    val autoAdvance = _autoAdvance.asStateFlow()

    private val _shortEndedTick = MutableStateFlow(0)
    val shortEndedTick = _shortEndedTick.asStateFlow()

    private val _isMuted = MutableStateFlow(ExtractorPrefs.isShortsMuted())
    val isMuted = _isMuted.asStateFlow()

    fun setMuted(muted: Boolean) {
        _isMuted.value = muted
        ExtractorPrefs.setShortsMuted(muted)
        val vol = if (muted) 0f else 1f
        activePlayer?.volume = vol
        preloadedPlayer?.volume = vol
    }

    private val _selectedQualityHeight = MutableStateFlow(0) // 0 = Auto (up to 1080p)
    val selectedQualityHeight = _selectedQualityHeight.asStateFlow()

    fun setQualityHeight(context: Context, height: Int) {
        _selectedQualityHeight.value = height
        val targetMax = if (height <= 0) 1080 else height
        val maxDim = if (targetMax >= 1080) 1920 else (targetMax * 16) / 9
        listOfNotNull(activePlayer, preloadedPlayer).forEach { p ->
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .setMaxVideoSize(maxDim, maxDim)
                .build()
        }
        // Discard preloaded Short buffered at the old quality
        preloadedVideoId = null
        preloadedPlayer?.stop()
        preloadedPlayer?.clearMediaItems()
        val cur = currentVideoItem
        if (cur != null && activePlayer != null) {
            val keepPos = (activePlayer?.currentPosition ?: _currentPosition.value).coerceAtLeast(0L)
            currentVideoId = null
            playShortInternal(context.applicationContext, cur, currentNextShorts, preferHls = false, startPosMs = keepPos)
        }
    }

    fun setAutoAdvance(enabled: Boolean) {
        _autoAdvance.value = enabled
        ExtractorPrefs.setShortsAutoAdvance(enabled)
        val mode = if (enabled) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
        activePlayer?.repeatMode = mode
        preloadedPlayer?.repeatMode = mode
    }

    private val activeListener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            _isPlaying.value = playing
            if (playing) startProgressLoop() else progressJob?.cancel()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val buffering = (playbackState == Player.STATE_BUFFERING)
            _isBuffering.value = buffering
            stallDetector.onBufferingChanged(buffering, SystemClock.elapsedRealtime())
            if (buffering) {
                startWatchdog()
            } else {
                watchdogJob?.cancel()
            }
            if (playbackState == Player.STATE_READY) {
                _duration.value = (activePlayer?.duration ?: 0L).coerceAtLeast(0L)
            } else if (playbackState == Player.STATE_ENDED && _autoAdvance.value) {
                _shortEndedTick.value = _shortEndedTick.value + 1
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val failedVid = currentVideoItem
            if (failedVid != null && retriedHlsIds.add(failedVid.id)) {
                currentVideoId = null
                playShortInternal(appContext ?: return, failedVid, currentNextShorts, preferHls = true)
            } else {
                currentVideoId = null
                _isBuffering.value = false
                _error.value = "Could not play Short — tap to retry"
            }
        }
    }

    private fun createPlayer(ctx: Context): ExoPlayer {
        val extremeSaver = ExtractorPrefs.isExtremeDataSaverEnabled()
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (extremeSaver) 5_000 else 10_000,
                if (extremeSaver) 10_000 else 22_000,
                500,
                1_000
            )
            .setPrioritizeTimeOverSizeThresholds(extremeSaver)
            .build()
        val targetCap = if (extremeSaver) 240 else _selectedQualityHeight.value
        val trackSelector = DefaultTrackSelector(ctx).apply {
            setParameters(
                buildUponParameters()
                    .setViewportSizeToPhysicalDisplaySize(ctx, true)
                    .setMaxVideoBitrate(PlaybackPolicy.maxVideoBitrateBps(extremeSaver))
                    .setMaxVideoSize(
                        if (targetCap <= 0 || targetCap >= 1080) 1920 else (targetCap * 16) / 9,
                        if (targetCap <= 0 || targetCap >= 1080) 1920 else (targetCap * 16) / 9
                    )
                    .setAllowVideoMixedMimeTypeAdaptiveness(true)
            )
        }
        val bandwidthMeter = DefaultBandwidthMeter.Builder(ctx)
            .setInitialBitrateEstimate(6_000_000L)
            .build()
        return ExoPlayer.Builder(ctx)
            .setBandwidthMeter(bandwidthMeter)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .build().apply {
                repeatMode = if (_autoAdvance.value) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
                volume = if (_isMuted.value) 0f else 1f
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .setUsage(C.USAGE_MEDIA)
                        .build(),
                    true
                )
            }
    }

    fun getOrCreatePlayer(context: Context): ExoPlayer {
        appContext = context.applicationContext
        val existing = activePlayer
        if (existing != null) return existing
        val created = createPlayer(appContext!!).apply { addListener(activeListener) }
        activePlayer = created
        _activePlayerFlow.value = created
        return created
    }

    fun playShort(context: Context, video: VideoItem, nextShort: VideoItem? = null) {
        playShort(context, video, listOfNotNull(nextShort))
    }

    fun playShort(context: Context, video: VideoItem, nextShorts: List<VideoItem>) {
        playShortInternal(context, video, nextShorts, preferHls = false)
    }

    private fun playShortInternal(
        context: Context,
        video: VideoItem,
        nextShorts: List<VideoItem>,
        preferHls: Boolean,
        startPosMs: Long = 0L
    ) {
        val ctx = context.applicationContext
        appContext = ctx
        if (VideoPlayerManager.isPlaying.value) {
            VideoPlayerManager.togglePlayPause()
        }

        val curPlayer = getOrCreatePlayer(ctx)
        if (!preferHls && currentVideoId == video.id && _error.value == null && curPlayer.mediaItemCount > 0) {
            curPlayer.playWhenReady = true
            return
        }
        if (!preferHls) retriedHlsIds.remove(video.id)

        playJob?.cancel()
        prefetchJob?.cancel()
        progressJob?.cancel()
        watchdogJob?.cancel()
        stallDetector.reset(SystemClock.elapsedRealtime())
        _currentPosition.value = startPosMs
        _duration.value = 0L

        // Instant swap if next Short was already pre-buffered AND healthy on preloadedPlayer!
        val pre = preloadedPlayer
        if (!preferHls && startPosMs == 0L && pre != null && preloadedVideoId == video.id) {
            if (pre.playerError != null || pre.playbackState == Player.STATE_IDLE) {
                pre.stop()
                pre.clearMediaItems()
                preloadedVideoId = null
            } else {
                curPlayer.removeListener(activeListener)
                curPlayer.stop()
                curPlayer.clearMediaItems()
                pre.addListener(activeListener)
                activePlayer = pre
                preloadedPlayer = curPlayer
                preloadedVideoId = null
                _activePlayerFlow.value = pre

                currentVideoId = video.id
                currentVideoItem = video
                currentNextShorts = nextShorts
                _error.value = null
                val buf = pre.playbackState == Player.STATE_BUFFERING
                _isBuffering.value = buf
                stallDetector.onBufferingChanged(buf, SystemClock.elapsedRealtime())
                if (buf) startWatchdog()
                _duration.value = pre.duration.coerceAtLeast(0L)
                pre.playWhenReady = true
                schedulePreloadNext(ctx, nextShorts)
                return
            }
        }

        curPlayer.stop()
        curPlayer.clearMediaItems()
        currentVideoId = video.id
        currentVideoItem = video
        currentNextShorts = nextShorts
        _error.value = null
        _isBuffering.value = true

        playJob = scope.launch {
            try {
                val capHeight = if (ExtractorPrefs.isExtremeDataSaverEnabled()) 240
                    else if (_selectedQualityHeight.value <= 0) 720 else _selectedQualityHeight.value
                var resolved = VideoStreamResolver.resolve(
                    videoId = video.id,
                    preferredMaxHeight = capHeight,
                    preferHls = preferHls,
                    isPrefetch = false
                )
                if (resolved == null && currentVideoId == video.id) {
                    resolved = VideoStreamResolver.resolve(
                        videoId = video.id,
                        preferredMaxHeight = capHeight,
                        preferHls = !preferHls,
                        skipFailed = false,
                        isPrefetch = false
                    )
                }
                if (resolved == null && currentVideoId == video.id) {
                    resolved = VideoStreamResolver.resolve(
                        videoId = video.id,
                        preferredMaxHeight = capHeight,
                        preferHls = false,
                        skipFailed = false,
                        forceFresh = true,
                        allowDash = false,
                        isPrefetch = false
                    )
                }
                if (currentVideoId != video.id) return@launch
                if (resolved == null) {
                    val why = VideoStreamResolver.lastFailureReason
                        ?: VideoStreamResolver.lastHttpCode?.let { "HTTP $it" }
                    currentVideoId = null
                    _isBuffering.value = false
                    _error.value = "Could not load Short" + (why?.let { " ($it)" } ?: "") + " — tap to retry"
                    return@launch
                }
                val source = buildMediaSource(resolved, video.id)
                curPlayer.setMediaSource(source, startPosMs)
                curPlayer.prepare()
                curPlayer.playWhenReady = true
                schedulePreloadNext(ctx, nextShorts)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (currentVideoId == video.id && !preferHls && retriedHlsIds.add(video.id)) {
                    currentVideoId = null
                    playShortInternal(ctx, video, nextShorts, preferHls = true, startPosMs = startPosMs)
                } else if (currentVideoId == video.id) {
                    currentVideoId = null
                    _isBuffering.value = false
                    _error.value = "Playback error (${t.javaClass.simpleName}) — tap to retry"
                }
            }
        }
    }

    private fun schedulePreloadNext(ctx: Context, nextShorts: List<VideoItem>) {
        if (!PlaybackPolicy.shouldPrefetchStreams(ExtractorPrefs.isExtremeDataSaverEnabled())) return
        val next = nextShorts.firstOrNull() ?: return
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            delay(250L)
            if (com.metube.player.data.network.YouTubeVideoExtractor.isUnderPressure()) return@launch
            val resolved = runCatching {
                VideoStreamResolver.resolve(
                    videoId = next.id,
                    preferredMaxHeight = if (_selectedQualityHeight.value <= 0) 720 else _selectedQualityHeight.value,
                    preferHls = false,
                    isPrefetch = true
                )
            }.getOrNull() ?: return@launch
            if (currentVideoId == next.id) return@launch
            runCatching {
                val pre = preloadedPlayer ?: createPlayer(ctx).also { preloadedPlayer = it }
                pre.stop()
                pre.clearMediaItems()
                pre.setMediaSource(buildMediaSource(resolved, next.id))
                pre.volume = if (_isMuted.value) 0f else 1f
                pre.playWhenReady = false
                pre.prepare()
                preloadedVideoId = next.id
            }
            // Also warm-resolve the 2nd Short ahead so rapid swipes hit memory cache immediately
            val secondNext = currentNextShorts.getOrNull(1)
            if (secondNext != null && !com.metube.player.data.network.YouTubeVideoExtractor.isUnderPressure()) {
                runCatching {
                    VideoStreamResolver.resolve(
                        videoId = secondNext.id,
                        preferredMaxHeight = if (_selectedQualityHeight.value <= 0) 720 else _selectedQualityHeight.value,
                        preferHls = false,
                        isPrefetch = true
                    )
                }
            }
        }
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                activePlayer?.let { p ->
                    _currentPosition.value = p.currentPosition.coerceAtLeast(0L)
                    if (p.duration > 0L) _duration.value = p.duration
                }
                delay(200L)
            }
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive && _isBuffering.value) {
                delay(2_000L)
                if (activePlayer?.playWhenReady != true) continue
                if (stallDetector.isStalled(SystemClock.elapsedRealtime())) {
                    val vid = currentVideoItem ?: break
                    val ctx = appContext ?: break
                    if (retriedHlsIds.add(vid.id)) {
                        val pos = (activePlayer?.currentPosition ?: _currentPosition.value).coerceAtLeast(0L)
                        currentVideoId = null
                        playShortInternal(ctx, vid, currentNextShorts, preferHls = true, startPosMs = pos)
                    } else {
                        _isBuffering.value = false
                        _error.value = "Short stalled — tap to retry"
                    }
                    break
                }
            }
        }
    }

    fun seekTo(ms: Long) {
        val p = activePlayer ?: return
        val dur = p.duration.coerceAtLeast(0L)
        val clamped = if (dur > 0L) ms.coerceIn(0L, dur) else ms.coerceAtLeast(0L)
        p.seekTo(clamped)
        _currentPosition.value = clamped
    }

    private fun buildMediaSource(stream: ResolvedVideoStream, videoId: String): MediaSource {
        val dsFactory = YoutubeDataSource.Factory(streamOkHttp, stream.userAgent, "shorts") { bytes ->
            stallDetector.recordBytes(bytes, SystemClock.elapsedRealtime())
        }
        return when (stream) {
            is ResolvedVideoStream.MergedProgressive -> {
                UrlPolicy.verifyOrThrow(stream.selectedQuality.videoUrl, PolicyScope.STREAM)
                val vSrc = ProgressiveMediaSource.Factory(dsFactory)
                    .createMediaSource(MediaItem.fromUri(Uri.parse(stream.selectedQuality.videoUrl)))
                if (stream.audioUrl.isNotBlank()) {
                    UrlPolicy.verifyOrThrow(stream.audioUrl, PolicyScope.STREAM)
                    val aSrc = ProgressiveMediaSource.Factory(dsFactory)
                        .createMediaSource(MediaItem.fromUri(Uri.parse(stream.audioUrl)))
                    MergingMediaSource(true, true, vSrc, aSrc)
                } else {
                    vSrc
                }
            }
            is ResolvedVideoStream.DashAdaptive -> {
                val manifest = DashManifestParser().parse(
                    Uri.parse("https://www.youtube.com/shorts/$videoId"),
                    stream.mpdXml.byteInputStream()
                )
                DashMediaSource.Factory(dsFactory).createMediaSource(manifest)
            }
            is ResolvedVideoStream.HlsAdaptive -> {
                UrlPolicy.verifyOrThrow(stream.hlsUrl, PolicyScope.STREAM)
                HlsMediaSource.Factory(dsFactory)
                    .createMediaSource(MediaItem.fromUri(Uri.parse(stream.hlsUrl)))
            }
        }
    }

    fun togglePlayPause() {
        val ctx = appContext
        val vid = currentVideoItem
        if (_error.value != null && ctx != null && vid != null) {
            playShort(ctx, vid, currentNextShorts)
            return
        }
        val p = activePlayer ?: return
        p.playWhenReady = !p.playWhenReady
    }

    fun pause() {
        activePlayer?.playWhenReady = false
    }

    fun release() {
        playJob?.cancel()
        prefetchJob?.cancel()
        progressJob?.cancel()
        watchdogJob?.cancel()
        currentVideoId = null
        currentVideoItem = null
        currentNextShorts = emptyList()
        preloadedVideoId = null
        retriedHlsIds.clear()
        _isPlaying.value = false
        _isBuffering.value = false
        _currentPosition.value = 0L
        _duration.value = 0L
        _error.value = null
        activePlayer?.removeListener(activeListener)
        activePlayer?.release()
        activePlayer = null
        preloadedPlayer?.release()
        preloadedPlayer = null
        _activePlayerFlow.value = null
    }
}
