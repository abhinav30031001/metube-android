@file:kotlin.OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.metube.player.ui.components

import kotlin.math.roundToInt
import androidx.compose.ui.unit.IntOffset
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import android.media.AudioManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import com.metube.player.player.ErrorFormatter
import com.metube.player.player.PlaybackErrorFormatter
import android.os.Build
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import com.metube.player.R
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.text.ClickableText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import android.util.TypedValue
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.metube.player.data.network.StoryboardParser
import coil.compose.AsyncImage
import com.metube.player.data.local.DownloadManager
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.model.TranscriptLine
import com.metube.player.data.network.YouTubeVideoExtractor
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalMaterial3Api::class)
private const val USE_DRAGGABLE_PLAYER_SHEET = true

@Composable
fun VideoPlayerOverlay(
    isInPipMode: Boolean,
    modifier: Modifier = Modifier,
    forceMini: Boolean = false,
    onNavigateToChannel: ((String) -> Unit)? = null,
    onOpenStudioWithVideo: ((VideoItem) -> Unit)? = null
) {
    val context = LocalContext.current
    val activity = remember(context) {
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) break
            ctx = ctx.baseContext
        }
        ctx as? Activity
    }
    val currentVideo by VideoPlayerManager.currentVideo.collectAsState()
    val isExpanded by VideoPlayerManager.isPlayerExpanded.collectAsState()
    val isFullscreen by VideoPlayerManager.isFullscreen.collectAsState()
    val isPlaying by VideoPlayerManager.isPlaying.collectAsState()
    val isBuffering by VideoPlayerManager.isBuffering.collectAsState()
    val duration by VideoPlayerManager.duration.collectAsState()
    val storyboardLevels by VideoPlayerManager.storyboardLevels.collectAsState()
    val sponsorSegments by VideoPlayerManager.sponsorSegments.collectAsState()
    val playbackError by VideoPlayerManager.playbackError.collectAsState()
    val upNext by VideoPlayerManager.upNext.collectAsState()
    val qualities by VideoPlayerManager.availableQualities.collectAsState()
    val selectedQuality by VideoPlayerManager.selectedQualityLabel.collectAsState()
    val captions by VideoPlayerManager.availableCaptions.collectAsState()
    val selectedCaption by VideoPlayerManager.selectedCaptionLang.collectAsState()
    val audioTracks by VideoPlayerManager.availableAudioTracks.collectAsState()
    val selectedAudioTrackId by VideoPlayerManager.selectedAudioTrackId.collectAsState()
    val selectedAudioTrackLabel by VideoPlayerManager.selectedAudioTrackLabel.collectAsState()
    val speed by VideoPlayerManager.playbackSpeed.collectAsState()
    val skipSilence by VideoPlayerManager.skipSilenceEnabled.collectAsState()
    val dataSaver by VideoPlayerManager.dataSaverEnabled.collectAsState()
    val extremeDataSaver by VideoPlayerManager.extremeDataSaverEnabled.collectAsState()
    val channelSpeedLocked by VideoPlayerManager.channelSpeedLocked.collectAsState()
    val backgroundPlay by VideoPlayerManager.backgroundPlayEnabled.collectAsState()
    val autoplayEnabled by VideoPlayerManager.autoplayEnabled.collectAsState()
    val loopEnabled by VideoPlayerManager.loopEnabled.collectAsState()
    val hasRenderedFirstFrame by VideoPlayerManager.hasRenderedFirstFrame.collectAsState()
    val isEnded by VideoPlayerManager.isEnded.collectAsState()
    val upNextCountdownSec by VideoPlayerManager.upNextCountdownSec.collectAsState()
    val sleepTimerSec by VideoPlayerManager.sleepTimerRemainingSec.collectAsState()
    val audioOnlyMode by VideoPlayerManager.audioOnlyMode.collectAsState()
    val sponsorBlockEnabled by VideoPlayerManager.sponsorBlockEnabled.collectAsState()
    val rydEnabled by VideoPlayerManager.rydEnabled.collectAsState()
    val dislikeCountText by VideoPlayerManager.dislikeCountText.collectAsState()
    val sponsorSkippedNotice by VideoPlayerManager.sponsorSkippedNotice.collectAsState()
    val liveHudEnabled by VideoPlayerManager.liveHudEnabled.collectAsState()
    val videoDetails by VideoPlayerManager.videoDetails.collectAsState()
    val comments by VideoPlayerManager.comments.collectAsState()
    val commentsNextToken by VideoPlayerManager.commentsNextToken.collectAsState()
    val isLoadingComments by VideoPlayerManager.isLoadingComments.collectAsState()
    val watchLater by LibraryStore.watchLater.collectAsState()
    val subscriptions by LibraryStore.subscriptions.collectAsState()
    val likedVideos by LibraryStore.likedVideos.collectAsState()
    val dislikedIds by LibraryStore.dislikedIds.collectAsState()
    val channelNotifPrefs by LibraryStore.channelNotifPrefs.collectAsState()
    val config = LocalConfiguration.current
    val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isTablet = config.smallestScreenWidthDp >= 600
    val isPipTransitioning by VideoPlayerManager.isTransitioningToPip.collectAsState()
    var settledNonFullscreen by remember { mutableStateOf(!isFullscreen) }
    LaunchedEffect(isFullscreen, isLandscape, isTablet) {
        if (isFullscreen) {
            settledNonFullscreen = false
        } else if (!isLandscape || isTablet) {
            settledNonFullscreen = true
        } else {
            delay(120L)
            settledNonFullscreen = true
        }
    }
    val useLandscapeSplit = isLandscape && !isFullscreen && settledNonFullscreen
    val clipboardManager = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current

    val video = currentVideo ?: return

    var showControls by remember { mutableStateOf(true) }
    var fillScreen by remember { mutableStateOf(false) }
    var seekOverlayText by remember { mutableStateOf<String?>(null) }
    var seekSideRight by remember { mutableStateOf<Boolean?>(null) }
    var lastSeekLabel by remember { mutableStateOf("") }
    var lastSeekSideRight by remember { mutableStateOf(true) }
    var seekAccumSec by remember { mutableStateOf(0) }
    var lastDoubleTapMs by remember { mutableStateOf(0L) }
    var jumpAheadTargetMs by remember(video.id) { mutableStateOf<Long?>(null) }
    var jumpAheadLabel by remember(video.id) { mutableStateOf("Jump ahead") }
    var isLongPress2x by remember { mutableStateOf(false) }
    var speedBeforeHold by remember { mutableStateOf(1.0f) }
    var isDraggingSeek by remember { mutableStateOf(false) }
    var dragPositionMs by remember { mutableStateOf(0L) }
    val sheetCache = remember {
        object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
        }
    }
    var scrubPreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var gestureHudText by remember { mutableStateOf<String?>(null) }
    val audioManager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    var volumeAccum by remember { mutableStateOf(0f) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showQualityDialog by remember { mutableStateOf(false) }
    var showAudioTrackDialog by remember { mutableStateOf(false) }
    var showCaptionDialog by remember { mutableStateOf(false) }
    var showSpeedDialog by remember { mutableStateOf(false) }
    var showSleepDialog by remember { mutableStateOf(false) }
    var showShareDialog by remember { mutableStateOf(false) }
    var showDescription by remember { mutableStateOf(false) }
    var showCommentsPanel by remember { mutableStateOf(false) }
    var titleExpanded by remember { mutableStateOf(false) }
    var upNextFilter by remember { mutableStateOf("All") }
    var showBellMenu by remember { mutableStateOf(false) }
    var isScreenLocked by remember { mutableStateOf(false) }
    var showUnlockPill by remember { mutableStateOf(false) }

    LaunchedEffect(isFullscreen, video.id) {
        if (!isFullscreen) isScreenLocked = false
        showCommentsPanel = false
        showDescription = false
    }
    LaunchedEffect(showUnlockPill) {
        if (showUnlockPill) {
            delay(2500L)
            showUnlockPill = false
        }
    }
    var openChannel by remember { mutableStateOf<ChannelItem?>(null) }
    var showDownloadPicker by remember { mutableStateOf(false) }
    var showPlaylistPicker by remember { mutableStateOf(false) }
    var showQueueSheet by remember { mutableStateOf(false) }

    // Auto-hide video overlay controls after 3.5s while playing
    LaunchedEffect(showControls, isPlaying, playbackError, isDraggingSeek) {
        if (showControls && isPlaying && playbackError == null && !isDraggingSeek) {
            delay(3500L)
            showControls = false
        }
    }

    DisposableEffect(video.id) {
        onDispose {
            if (!isFullscreen) {
                activity?.window?.attributes = activity?.window?.attributes?.apply {
                    screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
            isDraggingSeek = false
            VideoPlayerManager.setScrubbing(false)
        }
    }

    LaunchedEffect(seekOverlayText, lastDoubleTapMs) {
        if (seekOverlayText != null) {
            delay(1100L)
            seekOverlayText = null
            seekSideRight = null
            seekAccumSec = 0
        }
    }

    LaunchedEffect(jumpAheadTargetMs) {
        if (jumpAheadTargetMs != null) {
            delay(4000L)
            jumpAheadTargetMs = null
        }
    }

    var ambientTargetColor by remember(video.id) { mutableStateOf(Color.Transparent) }
    val ambientGlowColor by animateColorAsState(
        targetValue = ambientTargetColor,
        animationSpec = tween(700),
        label = "ambient_glow"
    )
    LaunchedEffect(video.id, video.thumbnailUrl) {
        val url = video.thumbnailUrl.ifBlank {
            if (video.id.matches(Regex("""^[A-Za-z0-9_-]{11}$"""))) "https://i.ytimg.com/vi/${video.id}/hq720.jpg" else ""
        }
        if (url.isBlank()) {
            ambientTargetColor = Color.Transparent
            return@LaunchedEffect
        }
        val sampled = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val req = ImageRequest.Builder(context)
                    .data(url)
                    .size(16, 16)
                    .allowHardware(false)
                    .build()
                val res = context.imageLoader.execute(req)
                val bmp = ((res as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap ?: return@runCatching Color.Transparent
                var rSum = 0L
                var gSum = 0L
                var bSum = 0L
                var cnt = 0L
                for (y in 0 until bmp.height) {
                    for (x in 0 until bmp.width) {
                        val px = bmp.getPixel(x, y)
                        rSum += (px shr 16) and 0xFF
                        gSum += (px shr 8) and 0xFF
                        bSum += px and 0xFF
                        cnt++
                    }
                }
                if (cnt == 0L) Color.Transparent
                else Color(
                    red = (rSum / cnt).toInt().coerceIn(0, 255),
                    green = (gSum / cnt).toInt().coerceIn(0, 255),
                    blue = (bSum / cnt).toInt().coerceIn(0, 255)
                )
            }.getOrDefault(Color.Transparent)
        }
        ambientTargetColor = sampled
    }

    LaunchedEffect(isDraggingSeek, dragPositionMs, storyboardLevels) {
        if (!isDraggingSeek || storyboardLevels.isEmpty()) {
            if (!isDraggingSeek) scrubPreviewBitmap = null
            return@LaunchedEffect
        }
        val tile = StoryboardParser.tileForPosition(storyboardLevels, dragPositionMs, duration) ?: return@LaunchedEffect
        val fullSheet = sheetCache.get(tile.sheetUrl) ?: run {
            val req = ImageRequest.Builder(context).data(tile.sheetUrl).allowHardware(false).build()
            val res = context.imageLoader.execute(req)
            val bmp = ((res as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap
            if (bmp != null) sheetCache.put(tile.sheetUrl, bmp)
            bmp
        }
        if (fullSheet != null &&
            tile.cropLeft >= 0 && tile.cropTop >= 0 &&
            tile.cropLeft + tile.cropWidth <= fullSheet.width &&
            tile.cropTop + tile.cropHeight <= fullSheet.height
        ) {
            scrubPreviewBitmap = Bitmap.createBitmap(fullSheet, tile.cropLeft, tile.cropTop, tile.cropWidth, tile.cropHeight)
        }
    }

    LaunchedEffect(gestureHudText) {
        if (gestureHudText != null) {
            delay(900L)
            gestureHudText = null
        }
    }

    LaunchedEffect(sponsorSkippedNotice) {
        if (sponsorSkippedNotice != null) {
            delay(1800L)
            VideoPlayerManager.clearSponsorNotice()
        }
    }

    // Handle fullscreen orientation & system bars safely
    DisposableEffect(isFullscreen) {
        val act = activity
        val window = act?.window
        if (act != null && window != null) {
            try {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                if (isFullscreen) {
                    WindowCompat.setDecorFitsSystemWindows(window, false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        window.attributes = window.attributes.apply {
                            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                        }
                    }
                    act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                    controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                } else {
                    WindowCompat.setDecorFitsSystemWindows(window, false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        window.attributes = window.attributes.apply {
                            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                        }
                    }
                    act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    controller.show(WindowInsetsCompat.Type.systemBars())
                }
            } catch (_: Throwable) {}
        }
        onDispose {
            if (act != null && window != null) {
                try {
                    WindowCompat.setDecorFitsSystemWindows(window, false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        window.attributes = window.attributes.apply {
                            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                        }
                    }
                    act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    WindowCompat.getInsetsController(window, window.decorView)
                        .show(WindowInsetsCompat.Type.systemBars())
                } catch (_: Throwable) {}
            }
        }
    }

    BackHandler(enabled = isExpanded && !isInPipMode) {
        when {
            isFullscreen -> VideoPlayerManager.setFullscreen(false)
            showCommentsPanel -> showCommentsPanel = false
            else -> VideoPlayerManager.setPlayerExpanded(false)
        }
    }

    // Legacy PiP branch disabled: the single persistent SurfaceView below handles PiP directly.
    if (false && isInPipMode) {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            val pipPvRef = remember { mutableStateOf<PlayerView?>(null) }
            DisposableEffect(Unit) {
                onDispose { pipPvRef.value?.player = null }
            }
            AndroidView(
                factory = { ctx ->
                    (LayoutInflater.from(ctx).inflate(R.layout.video_player_view, null) as PlayerView).apply {
                        useController = false
                        resizeMode = if (fillScreen) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                        keepScreenOn = isPlaying
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        player = VideoPlayerManager.getOrCreatePlayer(ctx)
                        pipPvRef.value = this
                    }
                },
                update = { view ->
                    view.keepScreenOn = isPlaying
                    val targetResize = if (fillScreen) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                    if (view.resizeMode != targetResize) view.resizeMode = targetResize
                    val p = VideoPlayerManager.getOrCreatePlayer(context)
                    if (view.player !== p) view.player = p
                    view.subtitleView?.let { sv ->
                        val fg = com.metube.player.data.local.ExtractorPrefs.getCaptionTextColorHex()
                        val bgAlpha = (com.metube.player.data.local.ExtractorPrefs.getCaptionBgAlpha() * 255).toInt().coerceIn(0, 255)
                        val sizeSp = com.metube.player.data.local.ExtractorPrefs.getCaptionSizeSp()
                        val styleKey = Triple(fg, bgAlpha, sizeSp)
                        if (sv.tag != styleKey) {
                            sv.tag = styleKey
                            val bg = android.graphics.Color.argb(bgAlpha, 0, 0, 0)
                            sv.setStyle(
                                CaptionStyleCompat(
                                    fg, bg, android.graphics.Color.TRANSPARENT,
                                    CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                                    android.graphics.Color.BLACK, null
                                )
                            )
                            sv.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
            DisposableEffect(Unit) {
                onDispose {
                    pipPvRef.value?.player = null
                    pipPvRef.value = null
                }
            }
        }
        return
    }

    // Legacy mini-player branch disabled: the single persistent SurfaceView below morphs directly.
    if (false && forceMini) {
        // Floating In-App Picture-in-Picture (PiP) Window: official YT size, bouncy corner snap on throw, tap to expand
        val cfg = LocalConfiguration.current
        val density = LocalDensity.current
        val pipWidthDp = if (cfg.screenWidthDp >= 600) 264.dp else 232.dp
        val maxLeftPx = with(density) { -(cfg.screenWidthDp.dp - pipWidthDp - 24.dp).toPx().coerceAtLeast(0f) }
        val maxUpPx = with(density) { -(cfg.screenHeightDp.dp - (pipWidthDp * 9f / 16f) - 140.dp).toPx().coerceAtLeast(0f) }
        val pipScope = rememberCoroutineScope()
        val pipAnimX = remember { Animatable(0f) }
        val pipAnimY = remember { Animatable(0f) }
        val pipVelocityTracker = remember { VelocityTracker() }
        var isDraggingPip by remember { mutableStateOf(false) }
        var pipDragX by remember { mutableFloatStateOf(0f) }
        var pipDragY by remember { mutableFloatStateOf(0f) }
        val activePipX = if (isDraggingPip) pipDragX else pipAnimX.value
        val activePipY = if (isDraggingPip) pipDragY else pipAnimY.value
        val inDismissZone = isDraggingPip && activePipY > 38f
        LaunchedEffect(maxLeftPx, maxUpPx) {
            pipAnimX.snapTo(pipAnimX.value.coerceIn(maxLeftPx, 0f))
            pipAnimY.snapTo(pipAnimY.value.coerceIn(maxUpPx, 0f))
        }
        val snapPipToCorner = { vx: Float, vy: Float ->
            val startX = if (isDraggingPip) pipDragX else pipAnimX.value
            val startY = if (isDraggingPip) pipDragY else pipAnimY.value
            val clampedVx = vx.coerceIn(-2400f, 2400f)
            val clampedVy = vy.coerceIn(-2400f, 2400f)
            if (startY > 38f || (clampedVy > 1100f && startY > 10f)) {
                pipScope.launch {
                    pipAnimX.snapTo(startX)
                    pipAnimY.snapTo(startY)
                    isDraggingPip = false
                    pipAnimY.animateTo(startY + 220f, tween(160))
                    VideoPlayerManager.stopPlayback()
                }
            } else {
                val projectedX = startX + clampedVx * 0.18f
                val projectedY = startY + clampedVy * 0.18f
                val targetX = when {
                    clampedVx < -380f -> maxLeftPx
                    clampedVx > 380f -> 0f
                    projectedX < maxLeftPx / 2f -> maxLeftPx
                    else -> 0f
                }
                val targetY = when {
                    clampedVy < -380f -> maxUpPx
                    clampedVy > 380f -> 0f
                    projectedY < maxUpPx / 2f -> maxUpPx
                    else -> 0f
                }
                val bounceSpec = spring<Float>(
                    dampingRatio = 0.62f,
                    stiffness = 220f
                )
                pipScope.launch {
                    pipAnimX.snapTo(startX)
                    pipAnimY.snapTo(startY)
                    isDraggingPip = false
                    pipAnimX.animateTo(targetX, animationSpec = bounceSpec, initialVelocity = clampedVx)
                }
                pipScope.launch {
                    pipAnimY.animateTo(targetY, animationSpec = bounceSpec, initialVelocity = clampedVy)
                }
            }
        }
        Surface(
            modifier = modifier
                .width(pipWidthDp)
                .aspectRatio(16f / 9f)
                .graphicsLayer {
                    translationX = activePipX
                    translationY = activePipY
                    alpha = if (inDismissZone) 0.55f else 1f
                    val s = if (inDismissZone) 0.90f else 1f
                    scaleX = s
                    scaleY = s
                }
                .pointerInput(maxLeftPx, maxUpPx) {
                    var dragTotalX = 0f
                    var dragTotalY = 0f
                    detectDragGestures(
                        onDragStart = {
                            pipDragX = pipAnimX.value
                            pipDragY = pipAnimY.value
                            dragTotalX = pipDragX
                            dragTotalY = pipDragY
                            isDraggingPip = true
                            pipVelocityTracker.resetTracking()
                            pipScope.launch {
                                pipAnimX.stop()
                                pipAnimY.stop()
                            }
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            dragTotalX += dragAmount.x
                            dragTotalY += dragAmount.y
                            pipVelocityTracker.addPosition(change.uptimeMillis, Offset(dragTotalX, dragTotalY))
                            pipDragX = (pipDragX + dragAmount.x).coerceIn(maxLeftPx - 36f, 36f)
                            pipDragY = (pipDragY + dragAmount.y).coerceIn(maxUpPx - 36f, 110f)
                        },
                        onDragEnd = {
                            val vel = pipVelocityTracker.calculateVelocity()
                            snapPipToCorner(vel.x, vel.y)
                        },
                        onDragCancel = {
                            val vel = pipVelocityTracker.calculateVelocity()
                            snapPipToCorner(vel.x, vel.y)
                        }
                    )
                }
                .clickable { VideoPlayerManager.setPlayerExpanded(true) },
            shape = RoundedCornerShape(14.dp),
            shadowElevation = 14.dp,
            tonalElevation = 6.dp,
            color = Color.Black
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                val miniPvRef = remember { mutableStateOf<PlayerView?>(null) }
                DisposableEffect(Unit) {
                    onDispose {
                        miniPvRef.value?.player = null
                        miniPvRef.value = null
                    }
                }
                if (!audioOnlyMode) {
                    AndroidView(
                        factory = { ctx ->
                            (LayoutInflater.from(ctx).inflate(R.layout.video_player_view_texture, null) as PlayerView).apply {
                                useController = false
                                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                player = VideoPlayerManager.getOrCreatePlayer(ctx)
                                miniPvRef.value = this
                            }
                        },
                        update = { pv ->
                            miniPvRef.value = pv
                            pv.keepScreenOn = isPlaying
                            val shared = VideoPlayerManager.getOrCreatePlayer(pv.context)
                            if (pv.player !== shared) pv.player = shared
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
                if (!hasRenderedFirstFrame || audioOnlyMode) {
                    AsyncImage(
                        model = video.thumbnailUrl,
                        contentDescription = video.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // Subtle scrim for control legibility
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.16f))
                )

                // Top-right Close button
                IconButton(
                    onClick = { VideoPlayerManager.stopPlayback() },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close PiP",
                        tint = Color.White,
                        modifier = Modifier.size(15.dp)
                    )
                }

                // Top-left Expand button
                IconButton(
                    onClick = { VideoPlayerManager.setPlayerExpanded(true) },
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(4.dp)
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                ) {
                    Icon(
                        imageVector = Icons.Default.OpenInFull,
                        contentDescription = "Expand",
                        tint = Color.White,
                        modifier = Modifier.size(14.dp)
                    )
                }

                // Swipe-down dismiss hint while dragging PiP
                if (isDraggingPip) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 8.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (inDismissZone) YtPrimaryRed else Color.Black.copy(alpha = 0.72f))
                            .padding(horizontal = 10.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = if (inDismissZone) "Release to close" else "Swipe down to close",
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                // Next button on PiP when queue has items
                if (upNext.isNotEmpty() && !isDraggingPip) {
                    IconButton(
                        onClick = { VideoPlayerManager.confirmUpNextNow() },
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 10.dp)
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.55f))
                    ) {
                        Icon(
                            imageVector = Icons.Default.SkipNext,
                            contentDescription = "Next video",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }

                // Center Play/Pause or Buffering indicator
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable { VideoPlayerManager.togglePlayPause() },
                    contentAlignment = Alignment.Center
                ) {
                    if (isBuffering) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp)
                        )
                    } else {
                        Icon(
                            imageVector = when {
                                playbackError != null -> Icons.Default.Refresh
                                isPlaying -> Icons.Default.Pause
                                else -> Icons.Default.PlayArrow
                            },
                            contentDescription = if (playbackError != null) "Retry" else "Play/Pause",
                            tint = if (playbackError != null) YtPrimaryRed else Color.White,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                // Progress bar along bottom edge
                Box(modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                    MiniPlayerProgressBar(duration = duration)
                }
            }
        }
        return
    }

    // Single persistent SurfaceView morphing smoothly between mini-player (0f) and expanded (1f).
    // Details/comments sit in a sibling layer and fade independently (never shrink into a screenshot).
    var expandDragY by remember(video.id) { mutableFloatStateOf(0f) }
    var isDraggingSheet by remember(video.id) { mutableStateOf(false) }
    var isDraggingMini by remember(video.id) { mutableStateOf(false) }
    var miniDragProgress by remember(video.id) { mutableFloatStateOf(0f) }
    var miniDismissY by remember(video.id) { mutableFloatStateOf(0f) }
    // Free 2D corner-snapping offsets for the docked mini-player (0,0 = bottom-right)
    var miniDragOffsetX by remember { mutableFloatStateOf(0f) }
    var miniDragOffsetY by remember { mutableFloatStateOf(0f) }
    val miniAnimOffsetX = remember { Animatable(0f) }
    val miniAnimOffsetY = remember { Animatable(0f) }
    val sheetScope = rememberCoroutineScope()
    val expandAnim = remember { Animatable(if (isExpanded) 1f else 0f) }
    val expandOffsetAnim = remember(video.id) { Animatable(0f) }
    // Live drag-to-exit state for fullscreen center vertical swipe
    var fullscreenDragY by remember(video.id) { mutableFloatStateOf(0f) }
    var isDraggingFullscreen by remember(video.id) { mutableStateOf(false) }
    val fullscreenOffsetAnim = remember(video.id) { Animatable(0f) }

    LaunchedEffect(isExpanded) {
        isDraggingSheet = false
        isDraggingMini = false
        expandDragY = 0f
        miniDismissY = 0f
        expandOffsetAnim.snapTo(0f)
        val target = if (isExpanded) 1f else 0f
        val dist = kotlin.math.abs(expandAnim.value - target)
        if (dist > 0.005f) {
            val animSpec: androidx.compose.animation.core.AnimationSpec<Float> = if (isExpanded) {
                spring<Float>(dampingRatio = 0.92f, stiffness = 175f)
            } else {
                tween<Float>(
                    durationMillis = (460f * dist.coerceIn(0f, 1f)).toInt().coerceIn(220, 460),
                    easing = FastOutSlowInEasing
                )
            }
            expandAnim.animateTo(
                targetValue = target,
                animationSpec = animSpec
            )
        } else {
            expandAnim.snapTo(target)
        }
    }
    LaunchedEffect(isFullscreen) {
        isDraggingFullscreen = false
        fullscreenDragY = 0f
        fullscreenOffsetAnim.snapTo(0f)
    }

    val density = LocalDensity.current
    val sheetScreenHeightPx = with(density) { LocalConfiguration.current.screenHeightDp.dp.toPx() }
    val morphTravelPx = (sheetScreenHeightPx * 0.58f).coerceAtLeast(320f)
    val fsDragOffset = if (isDraggingFullscreen) fullscreenDragY else fullscreenOffsetAnim.value

    val expandProgress = when {
        isInPipMode || isFullscreen -> 1f
        isDraggingMini -> miniDragProgress.coerceIn(0f, 1f)
        isDraggingSheet -> (1f - (expandDragY / morphTravelPx)).coerceIn(0f, 1f)
        else -> (expandAnim.value - (expandOffsetAnim.value / morphTravelPx)).coerceIn(0f, 1f)
    }
    val isMiniSettled = !isInPipMode && !isFullscreen && !isExpanded && expandProgress <= 0.05f
    val showMiniControls = !isInPipMode && !isFullscreen && expandProgress <= 0.32f
    val showFullChrome = !isInPipMode && expandProgress > 0.55f

    val minimizeAnimated: (Float) -> Unit = { _ ->
        sheetScope.launch {
            val curP = expandProgress.coerceIn(0f, 1f)
            expandAnim.snapTo(curP)
            expandOffsetAnim.snapTo(0f)
            isDraggingSheet = false
            isDraggingMini = false
            expandDragY = 0f
            VideoPlayerManager.setPlayerExpanded(false)
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val fullWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val fullHeightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val statusTopPx = if (isFullscreen || isInPipMode) 0f else WindowInsets.statusBars.getTop(density).toFloat()
        val navBottomPx = if (isFullscreen || isInPipMode) 0f else WindowInsets.navigationBars.getBottom(density).toFloat()
        val expandedVideoH = fullWidthPx * 9f / 16f
        val miniW = minOf(with(density) { 228.dp.toPx() }, fullWidthPx * 0.58f)
        val miniH = miniW * 9f / 16f
        val miniPadEnd = with(density) { 12.dp.toPx() }
        val miniPadBottom = with(density) { 64.dp.toPx() } + navBottomPx
        val miniBaseX = (fullWidthPx - miniW - miniPadEnd).coerceAtLeast(0f)
        val miniBaseY = (fullHeightPx - miniH - miniPadBottom).coerceAtLeast(0f)
        val minMiniOffsetX = -(fullWidthPx - miniW - miniPadEnd * 2f).coerceAtLeast(0f)
        val minMiniOffsetY = -(fullHeightPx - miniH - miniPadBottom - statusTopPx - with(density) { 12.dp.toPx() }).coerceAtLeast(0f)
        val curMiniOffX = (if (isDraggingMini) miniDragOffsetX else miniAnimOffsetX.value).coerceIn(minMiniOffsetX, 0f)
        val curMiniOffY = (if (isDraggingMini) miniDragOffsetY else miniAnimOffsetY.value).coerceIn(minMiniOffsetY, 40f)
        val miniX = miniBaseX + curMiniOffX
        val miniY = miniBaseY + curMiniOffY

        val videoBoxW = if (isInPipMode || isFullscreen) fullWidthPx else miniW + (fullWidthPx - miniW) * expandProgress
        val videoBoxH = if (isInPipMode || isFullscreen) fullHeightPx else miniH + (expandedVideoH - miniH) * expandProgress
        val videoBoxX = if (isInPipMode || isFullscreen) 0f else miniX * (1f - expandProgress)
        val videoBoxY = if (isInPipMode || isFullscreen) 0f else miniY + (statusTopPx - miniY) * expandProgress + (if (isMiniSettled || isDraggingMini) miniDismissY else 0f)
        val videoCornerDp = if (isInPipMode || isFullscreen) 0.dp else (12f * (1f - expandProgress)).dp

        // Full-screen solid backdrop behind status bar & details (fades smoothly so Home feed shows behind)
        if (!isInPipMode && (isFullscreen || expandProgress > 0.02f)) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = if (isFullscreen) 1f else expandProgress.coerceIn(0f, 1f) }
                    .background(if (isFullscreen) Color.Black else MaterialTheme.colorScheme.background)
                    .let { m ->
                        if (!isFullscreen && expandProgress > 0.1f) {
                            m.clickable(
                                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                indication = null,
                                onClick = {}
                            )
                        } else m
                    }
            )
        }

        // Single Video Surface + Controls (morphs smoothly between mini, expanded, fullscreen, PiP)
        Box(
            modifier = Modifier
                .offset { IntOffset(videoBoxX.roundToInt(), videoBoxY.roundToInt()) }
                .size(
                    width = with(density) { videoBoxW.toDp() },
                    height = with(density) { videoBoxH.toDp() }
                )
                .graphicsLayer {
                    if (isFullscreen && fsDragOffset > 0f) {
                        val p = (fsDragOffset / (fullHeightPx * 0.65f)).coerceIn(0f, 1f)
                        translationY = fsDragOffset * 0.55f
                        val s = 1f - 0.16f * p
                        scaleX = s
                        scaleY = s
                        transformOrigin = TransformOrigin(0.5f, 0.5f)
                    }
                }
                .clip(RoundedCornerShape(videoCornerDp))
                .onGloballyPositioned { coords ->
                    if (!isInPipMode && isExpanded && !isDraggingSheet && !isDraggingMini && expandProgress >= 0.99f) {
                        val b = coords.boundsInWindow()
                        val rect = android.graphics.Rect(
                            b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt()
                        )
                        if (!rect.isEmpty) {
                            VideoPlayerManager.updatePipVideoBounds(rect)
                        }
                    }
                }
                .background(Color.Black)
                .pointerInput(video.id, isScreenLocked, showMiniControls, isInPipMode) {
                    if (isInPipMode) return@pointerInput
                    detectTapGestures(
                        onTap = { offset ->
                            if (showMiniControls) {
                                VideoPlayerManager.setPlayerExpanded(true)
                                return@detectTapGestures
                            }
                            if (isScreenLocked) {
                                showUnlockPill = !showUnlockPill
                                return@detectTapGestures
                            }
                            val now = System.currentTimeMillis()
                            val isRight = offset.x > size.width / 2f
                            if (now - lastDoubleTapMs < 1100L && seekSideRight == isRight) {
                                seekAccumSec += if (isRight) 10 else -10
                                lastDoubleTapMs = now
                                VideoPlayerManager.seekBy(if (isRight) 10_000L else -10_000L)
                                val label = if (seekAccumSec > 0) "+$seekAccumSec" else "$seekAccumSec"
                                seekOverlayText = label
                                lastSeekLabel = label
                                lastSeekSideRight = isRight
                            } else {
                                showControls = !showControls
                            }
                        },
                        onDoubleTap = { offset ->
                            if (isScreenLocked) return@detectTapGestures
                            val isRight = offset.x > size.width / 2f
                            val now = System.currentTimeMillis()
                            if (now - lastDoubleTapMs < 1100L && seekSideRight == isRight) {
                                seekAccumSec += if (isRight) 10 else -10
                            } else {
                                seekAccumSec = if (isRight) 10 else -10
                            }
                            lastDoubleTapMs = now
                            seekSideRight = isRight
                            VideoPlayerManager.seekBy(if (isRight) 10_000L else -10_000L)
                            val label = if (seekAccumSec > 0) "+$seekAccumSec" else "$seekAccumSec"
                            seekOverlayText = label
                            lastSeekLabel = label
                            lastSeekSideRight = isRight
                            if (isRight) {
                                val curPos = VideoPlayerManager.currentPosition.value + 10_000L
                                val seg = sponsorSegments.firstOrNull { it.startMs <= curPos + 15_000L && it.endMs > curPos + 5_000L }
                                val nextChap = videoDetails.chapters.firstOrNull { it.startMs > curPos + 8_000L && it.startMs <= curPos + 180_000L }
                                if (seg != null) {
                                    jumpAheadTargetMs = seg.endMs
                                    jumpAheadLabel = "Jump ahead · Skip ${seg.category}"
                                } else if (nextChap != null) {
                                    jumpAheadTargetMs = nextChap.startMs
                                    jumpAheadLabel = "Jump ahead · ${nextChap.title.take(18)}"
                                }
                            } else {
                                jumpAheadTargetMs = null
                            }
                        },
                        onLongPress = {
                            if (isScreenLocked) return@detectTapGestures
                            speedBeforeHold = speed
                            isLongPress2x = true
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            VideoPlayerManager.setPlaybackSpeed(2.0f)
                        },
                        onPress = {
                            tryAwaitRelease()
                            if (isLongPress2x) {
                                VideoPlayerManager.setPlaybackSpeed(speedBeforeHold)
                                isLongPress2x = false
                            }
                        }
                    )
                }
                .pointerInput(isFullscreen, isScreenLocked, video.id, isExpanded, isInPipMode, minMiniOffsetX, minMiniOffsetY) {
                    if (isScreenLocked || isInPipMode) return@pointerInput
                    if (!isFullscreen && !isExpanded) {
                        val miniVel = VelocityTracker()
                        var trackX = 0f
                        var trackY = 0f
                        detectDragGestures(
                            onDragStart = {
                                miniDragOffsetX = miniAnimOffsetX.value
                                miniDragOffsetY = miniAnimOffsetY.value
                                trackX = miniDragOffsetX
                                trackY = miniDragOffsetY
                                miniDismissY = 0f
                                miniDragProgress = 0f
                                isDraggingMini = true
                                miniVel.resetTracking()
                                sheetScope.launch {
                                    miniAnimOffsetX.stop()
                                    miniAnimOffsetY.stop()
                                }
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                trackX += dragAmount.x
                                trackY += dragAmount.y
                                miniVel.addPosition(change.uptimeMillis, Offset(trackX, trackY))
                                miniDragOffsetX = (miniDragOffsetX + dragAmount.x).coerceIn(minMiniOffsetX, 0f)
                                val nextY = miniDragOffsetY + dragAmount.y
                                if (nextY > 0f) {
                                    miniDragOffsetY = 0f
                                    miniDismissY = nextY.coerceAtMost(220f)
                                } else {
                                    miniDismissY = 0f
                                    miniDragOffsetY = nextY.coerceIn(minMiniOffsetY, 0f)
                                }
                            },
                            onDragEnd = {
                                val vel = miniVel.calculateVelocity()
                                val vx = vel.x.coerceIn(-2800f, 2800f)
                                val vy = vel.y.coerceIn(-2800f, 2800f)
                                val startX = miniDragOffsetX
                                val startY = miniDragOffsetY
                                if (miniDismissY > 68f || (vy > 1100f && miniDismissY > 18f)) {
                                    isDraggingMini = false
                                    miniDismissY = 0f
                                    VideoPlayerManager.stopPlayback()
                                } else {
                                    val projX = startX + vx * 0.16f
                                    val projY = startY + vy * 0.16f
                                    val targetX = when {
                                        vx < -400f -> minMiniOffsetX
                                        vx > 400f -> 0f
                                        projX < minMiniOffsetX / 2f -> minMiniOffsetX
                                        else -> 0f
                                    }
                                    val targetY = when {
                                        vy < -400f -> minMiniOffsetY
                                        vy > 400f -> 0f
                                        projY < minMiniOffsetY / 2f -> minMiniOffsetY
                                        else -> 0f
                                    }
                                    val cornerSpring = spring<Float>(dampingRatio = 0.88f, stiffness = 135f)
                                    val flingVx = (vx * 0.55f).coerceIn(-1400f, 1400f)
                                    val flingVy = (vy * 0.55f).coerceIn(-1400f, 1400f)
                                    miniDismissY = 0f
                                    sheetScope.launch {
                                        miniAnimOffsetX.snapTo(startX)
                                        miniAnimOffsetY.snapTo(startY)
                                        isDraggingMini = false
                                        launch { miniAnimOffsetX.animateTo(targetX, cornerSpring, initialVelocity = flingVx) }
                                        launch { miniAnimOffsetY.animateTo(targetY, cornerSpring, initialVelocity = flingVy) }
                                    }
                                }
                            },
                            onDragCancel = {
                                val startX = miniDragOffsetX
                                val startY = miniDragOffsetY
                                miniDismissY = 0f
                                val cornerSpring = spring<Float>(dampingRatio = 0.88f, stiffness = 150f)
                                sheetScope.launch {
                                    miniAnimOffsetX.snapTo(startX)
                                    miniAnimOffsetY.snapTo(startY)
                                    isDraggingMini = false
                                    launch { miniAnimOffsetX.animateTo(if (startX < minMiniOffsetX / 2f) minMiniOffsetX else 0f, cornerSpring) }
                                    launch { miniAnimOffsetY.animateTo(if (startY < minMiniOffsetY / 2f) minMiniOffsetY else 0f, cornerSpring) }
                                }
                            }
                        )
                    } else if (!isFullscreen) {
                        var totalDragY = 0f
                        val velTracker = VelocityTracker()
                        detectVerticalDragGestures(
                            onDragStart = {
                                val currentY = expandOffsetAnim.value.coerceAtLeast(0f)
                                totalDragY = currentY
                                expandDragY = currentY
                                isDraggingSheet = true
                                sheetScope.launch { expandOffsetAnim.stop() }
                                velTracker.resetTracking()
                            },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                totalDragY += dragAmount
                                velTracker.addPosition(change.uptimeMillis, change.position)
                                expandDragY = if (totalDragY > 0f) totalDragY else 0f
                            },
                            onDragEnd = {
                                val velY = velTracker.calculateVelocity().y
                                if (totalDragY > morphTravelPx * 0.16f || (totalDragY > morphTravelPx * 0.08f && velY > 1400f)) {
                                    minimizeAnimated(velY)
                                } else {
                                    if (totalDragY < -140f || (totalDragY < -40f && velY < -850f)) {
                                        VideoPlayerManager.setFullscreen(true)
                                    }
                                    val startY = expandDragY
                                    expandDragY = 0f
                                    sheetScope.launch {
                                        expandOffsetAnim.snapTo(startY)
                                        isDraggingSheet = false
                                        expandOffsetAnim.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 200f))
                                    }
                                }
                            },
                            onDragCancel = {
                                val startY = expandDragY
                                expandDragY = 0f
                                sheetScope.launch {
                                    expandOffsetAnim.snapTo(startY)
                                    isDraggingSheet = false
                                    expandOffsetAnim.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 200f))
                                }
                            }
                        )
                    } else {
                        var centerSwipeY = 0f
                        var startedInCenter = false
                        var isRightEdge = false
                        var brightFloat = 0.5f
                        var volFloat = 0.5f
                        val fsVelTracker = VelocityTracker()
                        detectVerticalDragGestures(
                            onDragStart = { startOffset ->
                                volumeAccum = 0f
                                fsVelTracker.resetTracking()
                                isRightEdge = startOffset.x > size.width * 0.5f
                                startedInCenter = startOffset.x in (size.width * 0.34f)..(size.width * 0.66f)
                                if (startedInCenter) {
                                    val currentFsY = fullscreenOffsetAnim.value.coerceAtLeast(0f)
                                    centerSwipeY = currentFsY
                                    fullscreenDragY = currentFsY
                                    isDraggingFullscreen = true
                                    sheetScope.launch { fullscreenOffsetAnim.stop() }
                                } else {
                                    centerSwipeY = 0f
                                }
                                val winBright = activity?.window?.attributes?.screenBrightness ?: -1f
                                brightFloat = if (winBright >= 0f) {
                                    winBright.coerceIn(0.02f, 1.0f)
                                } else {
                                    runCatching {
                                        Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
                                    }.getOrDefault(0.5f).coerceIn(0.02f, 1.0f)
                                }
                                if (audioManager != null) {
                                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                    val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                                    volFloat = (curVol.toFloat() / maxVol).coerceIn(0f, 1f)
                                }
                            },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                if (startedInCenter) {
                                    centerSwipeY += dragAmount
                                    fsVelTracker.addPosition(change.uptimeMillis, change.position)
                                    fullscreenDragY = centerSwipeY.coerceAtLeast(0f)
                                    return@detectVerticalDragGestures
                                }
                                val deltaFrac = -dragAmount / size.height.coerceAtLeast(1).toFloat()
                                if (!isRightEdge) {
                                    brightFloat = (brightFloat + deltaFrac * 1.4f).coerceIn(0.02f, 1.0f)
                                    val win = activity?.window
                                    if (win != null) {
                                        val lp = win.attributes
                                        lp.screenBrightness = brightFloat
                                        win.attributes = lp
                                    }
                                    gestureHudText = "Brightness: ${(brightFloat * 100).toInt()}%"
                                } else if (audioManager != null) {
                                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                    volFloat = (volFloat + deltaFrac * 1.4f).coerceIn(0f, 1f)
                                    val nextVol = kotlin.math.round(volFloat * maxVol).toInt().coerceIn(0, maxVol)
                                    if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) != nextVol) {
                                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                                    }
                                    gestureHudText = "Volume: ${(volFloat * 100).toInt()}%"
                                }
                            },
                            onDragEnd = {
                                if (startedInCenter) {
                                    val velY = fsVelTracker.calculateVelocity().y
                                    if (centerSwipeY > 120f || (centerSwipeY > 45f && velY > 850f)) {
                                        isDraggingFullscreen = false
                                        fullscreenDragY = 0f
                                        VideoPlayerManager.setFullscreen(false)
                                    } else {
                                        val startY = fullscreenDragY
                                        fullscreenDragY = 0f
                                        sheetScope.launch {
                                            fullscreenOffsetAnim.snapTo(startY)
                                            isDraggingFullscreen = false
                                            fullscreenOffsetAnim.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 380f))
                                        }
                                    }
                                }
                            },
                            onDragCancel = {
                                if (startedInCenter) {
                                    val startY = fullscreenDragY
                                    fullscreenDragY = 0f
                                    sheetScope.launch {
                                        fullscreenOffsetAnim.snapTo(startY)
                                        isDraggingFullscreen = false
                                        fullscreenOffsetAnim.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 380f))
                                    }
                                }
                            }
                        )
                    }
                }
        ) {
            val mainPvRef = remember { mutableStateOf<PlayerView?>(null) }
            DisposableEffect(Unit) {
                onDispose {
                    mainPvRef.value?.player = null
                    mainPvRef.value = null
                }
            }
            AndroidView(
                factory = { ctx ->
                    (LayoutInflater.from(ctx).inflate(R.layout.video_player_view, null) as PlayerView).apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        keepScreenOn = isPlaying
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        player = VideoPlayerManager.getOrCreatePlayer(ctx)
                        mainPvRef.value = this
                    }
                },
                update = { view ->
                    view.keepScreenOn = isPlaying
                    val targetResize = if (fillScreen || showMiniControls) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                    if (view.resizeMode != targetResize) view.resizeMode = targetResize
                    val p = VideoPlayerManager.getOrCreatePlayer(context)
                    if (view.player !== p) view.player = p
                },
                modifier = Modifier
                    .fillMaxSize()
                    .let { m ->
                        if (isFullscreen && !isScreenLocked) {
                            m.pointerInput(video.id) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    var cumulativeZoom = 1f
                                    do {
                                        val event = awaitPointerEvent()
                                        if (event.changes.count { it.pressed } >= 2) {
                                            val zoom = event.calculateZoom()
                                            if (zoom != 1f) {
                                                cumulativeZoom *= zoom
                                                event.changes.forEach { it.consume() }
                                                if (cumulativeZoom > 1.08f && !fillScreen) {
                                                    fillScreen = true
                                                    gestureHudText = "Zoomed to fill"
                                                } else if (cumulativeZoom < 0.92f && fillScreen) {
                                                    fillScreen = false
                                                    gestureHudText = "Original"
                                                }
                                            }
                                        }
                                    } while (event.changes.any { it.pressed })
                                }
                            }
                        } else m
                    }
            )

            // Show thumbnail immediately until first frame renders (no black flash)
            if (!hasRenderedFirstFrame && !audioOnlyMode && video.thumbnailUrl.isNotBlank()) {
                AsyncImage(
                    model = video.thumbnailUrl,
                    contentDescription = video.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }

            if (audioOnlyMode) {
                val hdArtUrl = if (video.id.matches(Regex("""^[A-Za-z0-9_-]{11}$""")) &&
                    (video.thumbnailUrl.isBlank() || video.thumbnailUrl.contains("default.jpg") || video.thumbnailUrl.contains("hqdefault"))
                ) "https://i.ytimg.com/vi/${video.id}/hq720.jpg" else video.thumbnailUrl
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    if (hdArtUrl.isNotBlank()) {
                        AsyncImage(
                            model = hdArtUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .blur(22.dp)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.56f))
                    )
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        AsyncImage(
                            model = hdArtUrl,
                            contentDescription = video.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(108.dp)
                                .clip(RoundedCornerShape(12.dp))
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Audio-Only Mode", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        if (video.channelName.isNotBlank()) {
                            Text(
                                text = video.channelName,
                                color = Color.White.copy(alpha = 0.78f),
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            if (liveHudEnabled) {
                LiveHudOverlay(modifier = Modifier.align(Alignment.TopStart))
            }

            if (gestureHudText != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.78f))
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    gestureHudText?.let { Text(it, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) }
                }
            }

            if (sponsorSkippedNotice != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 12.dp, bottom = 46.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(YtPrimaryRed.copy(alpha = 0.9f))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    sponsorSkippedNotice?.let { Text(it, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                }
            }

            if (isLongPress2x) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 14.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.78f))
                        .padding(horizontal = 14.dp, vertical = 5.dp)
                ) {
                    Text("2.0x >>", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }

            // Compact double-tap seek indicator (clean +10 / -10 pill, no half-screen flash)
            androidx.compose.animation.AnimatedVisibility(
                visible = seekOverlayText != null,
                enter = fadeIn(tween(100)) + scaleIn(initialScale = 0.85f, animationSpec = tween(120)),
                exit = fadeOut(tween(160)) + scaleOut(targetScale = 0.9f, animationSpec = tween(140)),
                modifier = Modifier
                    .align(if (lastSeekSideRight) Alignment.CenterEnd else Alignment.CenterStart)
                    .padding(horizontal = 36.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Color.Black.copy(alpha = 0.62f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (!lastSeekSideRight) {
                            Icon(
                                imageVector = Icons.Default.FastRewind,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Text(
                            text = lastSeekLabel,
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                        if (lastSeekSideRight) {
                            Icon(
                                imageVector = Icons.Default.FastForward,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            val jumpTarget = jumpAheadTargetMs
            if (jumpTarget != null && !isScreenLocked) {
                Surface(
                    onClick = {
                        VideoPlayerManager.seekTo(jumpTarget)
                        jumpAheadTargetMs = null
                    },
                    shape = RoundedCornerShape(20.dp),
                    color = Color.Black.copy(alpha = 0.82f),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 14.dp, bottom = if (showControls) 56.dp else 16.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = jumpAheadLabel,
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.Default.FastForward,
                            contentDescription = "Jump ahead",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            if (isBuffering && !showControls) {
                CircularProgressIndicator(
                    color = YtPrimaryRed,
                    modifier = Modifier.align(Alignment.Center)
                )
            }

            // Screen Lock Unlock Pill
            if (isScreenLocked && showUnlockPill) {
                Button(
                    onClick = {
                        isScreenLocked = false
                        showUnlockPill = false
                        showControls = true
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.Black.copy(alpha = 0.78f)),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp)
                ) {
                    Icon(Icons.Default.LockOpen, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Screen locked · Tap to unlock", color = Color.White, fontSize = 12.sp)
                }
            }

            // 5-second Autoplay Countdown Overlay or End-of-Video Replay + Suggested Grid
            if (upNextCountdownSec != null && upNext.isNotEmpty() && !isScreenLocked) {
                val nextItem = upNext.first()
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.84f))
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text("Up next in ${upNextCountdownSec}s", color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(0.92f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AsyncImage(
                            model = nextItem.thumbnailUrl,
                            contentDescription = nextItem.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.width(104.dp).height(58.dp).clip(RoundedCornerShape(6.dp))
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = nextItem.title,
                                color = Color.White,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = nextItem.channelName,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { VideoPlayerManager.cancelUpNextCountdown() }) {
                            Text("Cancel", color = Color.White, fontSize = 12.sp)
                        }
                        Button(
                            onClick = { VideoPlayerManager.confirmUpNextNow() },
                            colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                        ) {
                            Text("Play now", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            } else if (isEnded && !isScreenLocked && playbackError == null && !isBuffering) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.82f))
                        .padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Button(
                        onClick = {
                            VideoPlayerManager.seekTo(0L)
                            VideoPlayerManager.togglePlayPause()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.16f)),
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Icon(Icons.Default.Replay, contentDescription = "Replay", tint = Color.White, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Replay", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (upNext.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            upNext.take(4).forEach { sug ->
                                Column(
                                    modifier = Modifier
                                        .width(128.dp)
                                        .clickable { VideoPlayerManager.playVideo(context, sug) }
                                ) {
                                    AsyncImage(
                                        model = sug.thumbnailUrl,
                                        contentDescription = sug.title,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxWidth().height(72.dp).clip(RoundedCornerShape(6.dp))
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = sug.title,
                                        color = Color.White,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            } else if (playbackError != null && !isBuffering) {
                val friendly = remember(playbackError) { ErrorFormatter.format(playbackError) }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.78f))
                        .padding(horizontal = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(friendly.title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        friendly.detail,
                        color = Color.White.copy(alpha = 0.8f),
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { VideoPlayerManager.tryNextSource() },
                            colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Try another source", color = Color.White, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = {
                                val diag = com.metube.player.data.network.DiagnosticSanitizer.sanitize(VideoPlayerManager.getDiagnosticsSummary())
                                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                if (cm != null) {
                                    val clip = android.content.ClipData.newPlainText("MeTube Diagnostics", diag)
                                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                                        clip.description.extras = android.os.PersistableBundle().apply {
                                            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                                        }
                                    }
                                    cm.setPrimaryClip(clip)
                                } else {
                                    clipboardManager.setText(AnnotatedString(diag))
                                }
                                Toast.makeText(context, "Diagnostics copied", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Text("Copy diagnostics", color = Color.White, fontSize = 12.sp)
                        }
                    }
                }
            } else {
                androidx.compose.animation.AnimatedVisibility(
                    visible = showControls && showFullChrome && !isScreenLocked && !isPipTransitioning,
                    enter = fadeIn(tween(180, easing = FastOutSlowInEasing)),
                    exit = fadeOut(tween(160, easing = FastOutSlowInEasing)),
                    modifier = Modifier.fillMaxSize()
                ) {
                Box(
                    modifier = Modifier.fillMaxSize()
                ) {
                // Top bar with subtle feather scrim (no heavy black panel covering video)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                                colors = listOf(Color.Black.copy(alpha = 0.30f), Color.Transparent)
                            )
                        )
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                        .align(Alignment.TopCenter),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = {
                        if (isFullscreen) VideoPlayerManager.setFullscreen(false)
                        else minimizeAnimated(0f)
                    }) {
                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Minimize", tint = Color.White)
                    }
                    if (isFullscreen) {
                        Text(
                            text = video.title,
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 8.dp)
                        )
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    Switch(
                        checked = autoplayEnabled,
                        onCheckedChange = { VideoPlayerManager.setAutoplayEnabled(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = Color.White.copy(alpha = 0.45f),
                            uncheckedThumbColor = Color.LightGray,
                            uncheckedTrackColor = Color.White.copy(alpha = 0.22f)
                        ),
                        modifier = Modifier.scale(0.75f).padding(end = 2.dp)
                    )
                    IconButton(onClick = { showCaptionDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.ClosedCaption,
                            contentDescription = "Captions",
                            tint = if (selectedCaption != null) YtPrimaryRed else Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    if (isFullscreen) {
                        IconButton(onClick = {
                            isScreenLocked = true
                            showControls = false
                            showUnlockPill = true
                        }) {
                            Icon(Icons.Default.Lock, contentDescription = "Lock screen", tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                    }
                    IconButton(onClick = { showSettingsDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Video Settings",
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                // Center <|  ▶/↻  |>
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { VideoPlayerManager.playPrevious() },
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.45f))
                    ) {
                        Icon(
                            imageVector = Icons.Default.SkipPrevious,
                            contentDescription = "Previous",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    if (isBuffering) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.45f)),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = Color.White, strokeWidth = 2.5.dp, modifier = Modifier.size(28.dp))
                        }
                    } else IconButton(
                        onClick = { VideoPlayerManager.togglePlayPause() },
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.45f))
                    ) {
                        Icon(
                            imageVector = when {
                                isEnded -> Icons.Default.Replay
                                isPlaying -> Icons.Default.Pause
                                else -> Icons.Default.PlayArrow
                            },
                            contentDescription = "Play/Pause",
                            tint = Color.White,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                    if (upNext.isNotEmpty()) {
                        IconButton(
                            onClick = { VideoPlayerManager.playNextUpNext() },
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.45f))
                        ) {
                            Icon(
                                imageVector = Icons.Default.SkipNext,
                                contentDescription = "Next video",
                                tint = Color.White,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }
                }

                PlayerSeekBarSection(
                    duration = duration,
                    isLive = video.isLive,
                    isFullscreen = isFullscreen,
                    isDraggingSeek = isDraggingSeek,
                    dragPositionMs = dragPositionMs,
                    chapters = videoDetails.chapters,
                    scrubPreviewBitmap = scrubPreviewBitmap,
                    onScrubChange = { posMs ->
                        if (!isDraggingSeek) VideoPlayerManager.setScrubbing(true)
                        isDraggingSeek = true
                        dragPositionMs = posMs
                    },
                    onScrubFinish = {
                        VideoPlayerManager.setScrubbing(false)
                        VideoPlayerManager.seekTo(dragPositionMs)
                        isDraggingSeek = false
                    },
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
                }
                }
            }

            // Compact mini-player overlay rendered inside the SAME SurfaceView Box when docked
            if (showMiniControls) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.14f))
                ) {
                    IconButton(
                        onClick = { VideoPlayerManager.stopPlayback() },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(2.dp)
                            .size(28.dp)
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Close mini player",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    IconButton(
                        onClick = { VideoPlayerManager.togglePlayPause() },
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(36.dp)
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = Color.White,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Box(modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                        MiniPlayerProgressBar(duration = duration)
                    }
                }
            }
        }

        // Details / Comments / Up Next sibling layer: fades independently BELOW the video box
        // (zero miniature screenshot scaling!). Not composed when minimized.
        if (!isInPipMode && !isFullscreen && expandProgress > 0.02f) Box(
            modifier = Modifier
                .offset { IntOffset(0, (statusTopPx + expandedVideoH).roundToInt()) }
                .size(
                    width = with(density) { fullWidthPx.toDp() },
                    height = with(density) { (fullHeightPx - statusTopPx - expandedVideoH - navBottomPx).coerceAtLeast(0f).toDp() }
                )
                .graphicsLayer {
                    alpha = ((expandProgress - 0.35f) / 0.65f).coerceIn(0f, 1f)
                    translationY = (1f - expandProgress) * 160f
                }
        ) {
        if (showCommentsPanel) {
            CommentsSheet(
                videoId = video.id,
                commentsToken = videoDetails.commentsToken ?: commentsNextToken,
                commentCountText = videoDetails.commentCountText,
                onDismiss = { showCommentsPanel = false },
                onSeekMs = { ms -> VideoPlayerManager.seekTo(ms) },
                onOpenChannel = { ch ->
                    val target = ch.id.ifBlank { ch.handle.ifBlank { ch.name } }
                    if (onNavigateToChannel != null) onNavigateToChannel(target) else openChannel = ch
                }
            )
        } else if (!isFullscreen) {
            val resolvedChannelName = videoDetails.channelName.ifBlank { video.channelName }
            val resolvedChannelId = videoDetails.channelId.ifBlank { video.channelId }.ifBlank { resolvedChannelName }
            val resolvedChannelAvatar = videoDetails.channelThumbnailUrl.ifBlank { video.channelThumbnailUrl }
            val resolvedViews = videoDetails.viewCountText.ifBlank { video.viewCountText }
            val resolvedDate = videoDetails.publishedText.ifBlank { video.publishedText }
            val isSub = subscriptions.any {
                (resolvedChannelId.isNotBlank() && it.id == resolvedChannelId) ||
                    it.name.equals(resolvedChannelName, true)
            }
            val isSaved = watchLater.any { it.id == video.id }
            val isLiked = likedVideos.any { it.id == video.id }
            val isDisliked = dislikedIds.contains(video.id)
            val notifPref = channelNotifPrefs[resolvedChannelId.lowercase()] ?: "PERSONALIZED"
            val filteredUpNext = remember(upNext, upNextFilter, resolvedChannelName, resolvedChannelId) {
                when (upNextFilter) {
                    "From this channel" -> upNext.filter {
                        it.channelName.equals(resolvedChannelName, ignoreCase = true) ||
                            (resolvedChannelId.isNotBlank() && it.channelId == resolvedChannelId)
                    }
                    "Related" -> upNext.filterNot {
                        it.channelName.equals(resolvedChannelName, ignoreCase = true)
                    }
                    else -> upNext
                }.distinctBy { it.id }
            }

            val detailsAndChannelHeader: @Composable () -> Unit = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .let { m ->
                            if (ambientGlowColor != Color.Transparent) {
                                m.background(
                                    brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                                        colors = listOf(ambientGlowColor.copy(alpha = 0.24f), Color.Transparent)
                                    )
                                )
                            } else m
                        }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    // 1. Title block (max 2 lines, tap to expand)
                    Text(
                        text = video.title,
                        color = MaterialTheme.colorScheme.onBackground,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = if (titleExpanded) Int.MAX_VALUE else 2,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 23.sp,
                        modifier = Modifier.clickable { titleExpanded = !titleExpanded }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    val summaryLine = listOfNotNull(
                        resolvedViews.takeIf { it.isNotBlank() },
                        resolvedDate.takeIf { it.isNotBlank() }
                    ).joinToString(" · ")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showDescription = true },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = summaryLine.ifBlank { "Tap for video details" },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "...more",
                            color = MaterialTheme.colorScheme.onBackground,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    // 2. Collapsed Description Card
                    if (videoDetails.description.isNotBlank()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f))
                                .clickable { showDescription = true }
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = videoDetails.description.trim(),
                                color = MaterialTheme.colorScheme.onBackground,
                                fontSize = 12.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                lineHeight = 17.sp
                            )
                        }
                    }

                    // 3. Channel row: avatar · name (+ verified) · subscribers · Subscribe/Bell pill
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    if (onNavigateToChannel != null) {
                                        onNavigateToChannel(resolvedChannelId)
                                    } else {
                                        openChannel = ChannelItem(
                                            id = resolvedChannelId,
                                            name = resolvedChannelName,
                                            thumbnailUrl = resolvedChannelAvatar,
                                            subscriberCountText = videoDetails.subscriberCountText,
                                            verified = videoDetails.channelVerified
                                        )
                                    }
                                },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ChannelAvatarBadge(
                                channelName = resolvedChannelName,
                                avatarUrl = resolvedChannelAvatar,
                                sizeDp = 36
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = resolvedChannelName,
                                        color = MaterialTheme.colorScheme.onBackground,
                                        fontSize = 14.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (videoDetails.channelVerified) {
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Icon(
                                            imageVector = Icons.Default.CheckCircle,
                                            contentDescription = "Verified",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                                if (videoDetails.subscriberCountText.isNotBlank()) {
                                    Text(
                                        text = videoDetails.subscriberCountText,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        Box {
                            val subBg by animateColorAsState(
                                targetValue = if (isSub) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.onBackground,
                                animationSpec = tween(220),
                                label = "sub_bg"
                            )
                            val subFg by animateColorAsState(
                                targetValue = if (isSub) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.background,
                                animationSpec = tween(220),
                                label = "sub_fg"
                            )
                            Button(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    if (isSub) {
                                        showBellMenu = true
                                    } else {
                                        LibraryStore.toggleSubscription(
                                            ChannelItem(
                                                id = resolvedChannelId,
                                                name = resolvedChannelName,
                                                thumbnailUrl = resolvedChannelAvatar,
                                                subscriberCountText = videoDetails.subscriberCountText,
                                                verified = videoDetails.channelVerified
                                            )
                                        )
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = subBg, contentColor = subFg),
                                shape = RoundedCornerShape(18.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                modifier = Modifier.animateContentSize()
                            ) {
                                if (isSub) {
                                    Icon(
                                        imageVector = when (notifPref) {
                                            "ALL" -> Icons.Default.NotificationsActive
                                            "NONE" -> Icons.Default.NotificationsOff
                                            else -> Icons.Default.Notifications
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                }
                                Text(
                                    text = if (isSub) "Subscribed" else "Subscribe",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                if (isSub) {
                                    Spacer(modifier = Modifier.width(2.dp))
                                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                            }
                            DropdownMenu(
                                expanded = showBellMenu,
                                onDismissRequest = { showBellMenu = false },
                                modifier = Modifier.background(MaterialTheme.colorScheme.surface)
                            ) {
                                listOf("ALL" to "All", "PERSONALIZED" to "Personalised", "NONE" to "None").forEach { (key, label) ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                label,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                fontWeight = if (notifPref == key) FontWeight.Bold else FontWeight.Normal
                                            )
                                        },
                                        onClick = {
                                            showBellMenu = false
                                            LibraryStore.setNotifPref(resolvedChannelId, key)
                                        }
                                    )
                                }
                            }
                        }
                    }

                    // 4. Action row: [Like count | Dislike] pill, Share, Download, Save
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Combined [👍 count | 👎] pill
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier
                                    .clickable { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); LibraryStore.toggleLike(video) }
                                    .padding(start = 12.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ThumbUp,
                                    contentDescription = "Like",
                                    tint = if (isLiked) YtPrimaryRed else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(16.dp)
                                )
                                val likeLabel = videoDetails.likeCountText.ifBlank { if (isLiked) "Liked" else "Like" }
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = likeLabel,
                                    color = if (isLiked) YtPrimaryRed else MaterialTheme.colorScheme.onSurface,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .height(18.dp)
                                    .background(MaterialTheme.colorScheme.outline)
                            )
                            Row(
                                modifier = Modifier
                                    .clickable { LibraryStore.toggleDislike(video.id) }
                                    .padding(start = 10.dp, end = 12.dp, top = 7.dp, bottom = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ThumbDown,
                                    contentDescription = "Dislike",
                                    tint = if (isDisliked) YtPrimaryRed else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(16.dp)
                                )
                                val dCount = dislikeCountText
                                if (rydEnabled && !dCount.isNullOrBlank()) {
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = dCount,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }

                        ActionChip(
                            icon = Icons.Default.Share,
                            label = "Share",
                            active = false,
                            onClick = { showShareDialog = true }
                        )
                        ActionChip(
                            icon = Icons.Default.Download,
                            label = if (DownloadManager.isVideoDownloaded(video.id)) "Downloaded" else "Download",
                            active = DownloadManager.isVideoDownloaded(video.id),
                            onClick = { showDownloadPicker = true }
                        )
                        if (onOpenStudioWithVideo != null) {
                            ActionChip(
                                icon = Icons.Default.ContentCut,
                                label = "Clip",
                                active = false,
                                onClick = { onOpenStudioWithVideo(video) }
                            )
                        }
                        ActionChip(
                            icon = if (isSaved) Icons.Default.PlaylistAddCheck else Icons.Default.PlaylistAdd,
                            label = if (isSaved) "Saved" else "Save",
                            active = isSaved,
                            onClick = { showPlaylistPicker = true }
                        )
                        ActionChip(
                            icon = Icons.Default.QueueMusic,
                            label = if (upNext.isNotEmpty()) "Queue (${upNext.size})" else "Queue",
                            active = false,
                            onClick = { showQueueSheet = true }
                        )
                    }
                }
            }

            val commentsAndUpNextColumn: @Composable (Modifier) -> Unit = { colMod ->
                LazyColumn(
                    modifier = colMod,
                    contentPadding = PaddingValues(bottom = 24.dp)
                ) {
                    if (!useLandscapeSplit) {
                        item(key = "watch_header") {
                            detailsAndChannelHeader()
                        }
                    }

                    if (videoDetails.chapters.isNotEmpty()) {
                        item(key = "watch_chapters") {
                            Box(modifier = Modifier.padding(horizontal = 14.dp)) {
                                ChaptersStrip(chapters = videoDetails.chapters)
                            }
                        }
                    }

                    // 5. Comments teaser card
                    item(key = "watch_comments_teaser") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f))
                                .clickable {
                                    showCommentsPanel = true
                                    if (comments.isEmpty()) VideoPlayerManager.loadComments(reset = true)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = if (videoDetails.commentCountText.isNotBlank()) {
                                        "Comments · ${videoDetails.commentCountText}"
                                    } else {
                                        "Comments"
                                    },
                                    color = MaterialTheme.colorScheme.onBackground,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Icon(
                                    imageVector = Icons.Default.UnfoldMore,
                                    contentDescription = "Open comments",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val topComment = comments.firstOrNull()
                                ChannelAvatarBadge(
                                    channelName = topComment?.author ?: "C",
                                    avatarUrl = topComment?.authorThumbnailUrl.orEmpty(),
                                    sizeDp = 24
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = topComment?.text ?: "Tap to view comments",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 12.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    // 6. Up Next filter chips
                    item(key = "up_next_chips") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf("All", "From this channel", "Related").forEach { label ->
                                val selected = upNextFilter == label
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(
                                            if (selected) MaterialTheme.colorScheme.onBackground
                                            else MaterialTheme.colorScheme.surfaceVariant
                                        )
                                        .clickable { upNextFilter = label }
                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = label,
                                        color = if (selected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onBackground,
                                        fontSize = 12.5.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }

                    itemsIndexed(filteredUpNext, key = { idx, v -> "un_${idx}_${v.id}" }) { _, nextVideo ->
                        CompactVideoCard(
                            video = nextVideo,
                            onClick = { VideoPlayerManager.playVideo(context, nextVideo) },
                            onChannelClick = {
                                val target = nextVideo.channelId.ifBlank { nextVideo.channelName }
                                if (onNavigateToChannel != null) {
                                    onNavigateToChannel(target)
                                } else {
                                    openChannel = ChannelItem(
                                        id = target,
                                        name = nextVideo.channelName,
                                        thumbnailUrl = nextVideo.channelThumbnailUrl
                                    )
                                }
                            }
                        )
                    }
                }
            }

            if (useLandscapeSplit) {
                Row(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .weight(0.54f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                    ) {
                        detailsAndChannelHeader()
                    }
                    commentsAndUpNextColumn(Modifier.weight(0.46f).fillMaxHeight())
                }
            } else {
                commentsAndUpNextColumn(Modifier.fillMaxSize())
            }
        }
        }
    }

    // Description ModalBottomSheet with clickable URLs, #hashtags, timestamps, chapters, and channel summary
    if (showDescription) {
        ModalBottomSheet(
            onDismissRequest = { showDescription = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                contentPadding = PaddingValues(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Description",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        IconButton(onClick = { showDescription = false }) {
                            Icon(Icons.Default.Close, contentDescription = "Close")
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                }
                item {
                    Text(
                        text = video.title,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    val stats = listOfNotNull(
                        videoDetails.viewCountText.ifBlank { video.viewCountText }.takeIf { it.isNotBlank() },
                        videoDetails.publishedText.ifBlank { video.publishedText }.takeIf { it.isNotBlank() },
                        videoDetails.likeCountText.takeIf { it.isNotBlank() }?.let { "$it likes" }
                    ).joinToString(" · ")
                    if (stats.isNotBlank()) {
                        Text(stats, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                item {
                    RichDescriptionText(
                        text = videoDetails.description.ifBlank { "No description available." },
                        onSeekMs = { ms ->
                            VideoPlayerManager.seekTo(ms)
                            showDescription = false
                        },
                        onOpenUrl = { url ->
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            }
                        }
                    )
                }
                if (captions.isNotEmpty()) {
                    item {
                        var showTranscript by remember(video.id) { mutableStateOf(false) }
                        var transcriptLines by remember(video.id) { mutableStateOf<List<TranscriptLine>>(emptyList()) }
                        var loadingTranscript by remember(video.id) { mutableStateOf(false) }
                        LaunchedEffect(showTranscript, video.id) {
                            if (showTranscript && transcriptLines.isEmpty() && !loadingTranscript) {
                                loadingTranscript = true
                                transcriptLines = YouTubeVideoExtractor.fetchTranscript(captions.first().baseUrl)
                                loadingTranscript = false
                            }
                        }
                        Column(modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { showTranscript = !showTranscript },
                                shape = RoundedCornerShape(18.dp)
                            ) {
                                Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (showTranscript) "Hide transcript" else "Show transcript", fontSize = 13.sp)
                            }
                            if (showTranscript) {
                                Spacer(modifier = Modifier.height(8.dp))
                                if (loadingTranscript) {
                                    CircularProgressIndicator(color = YtPrimaryRed, modifier = Modifier.size(22.dp))
                                } else if (transcriptLines.isEmpty()) {
                                    Text("Transcript unavailable for this video.", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else {
                                    transcriptLines.take(120).forEach { line ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    VideoPlayerManager.seekTo(line.startMs)
                                                    showDescription = false
                                                }
                                                .padding(vertical = 5.dp),
                                            verticalAlignment = Alignment.Top
                                        ) {
                                            Text(
                                                text = formatMs(line.startMs),
                                                color = Color(0xFF3EA6FF),
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.width(52.dp)
                                            )
                                            Text(
                                                text = line.text,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                fontSize = 12.5.sp,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (videoDetails.chapters.isNotEmpty()) {
                    item {
                        Text(
                            text = "Chapters",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        videoDetails.chapters.forEach { ch ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        VideoPlayerManager.seekTo(ch.startMs)
                                        showDescription = false
                                    }
                                    .padding(vertical = 8.dp, horizontal = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = formatMs(ch.startMs),
                                    color = Color(0xFF3EA6FF),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = ch.title,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    if (showQueueSheet) {
        ModalBottomSheet(
            onDismissRequest = { showQueueSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Queue (${upNext.size})", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    if (upNext.isNotEmpty()) {
                        TextButton(onClick = { VideoPlayerManager.clearQueue() }) {
                            Text("Clear", color = YtPrimaryRed)
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                Spacer(modifier = Modifier.height(6.dp))
                if (upNext.isEmpty()) {
                    Text(
                        "Queue is empty — use 'Add to queue' on any video.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.5.sp,
                        modifier = Modifier.padding(vertical = 20.dp)
                    )
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 380.dp)) {
                        items(upNext.distinctBy { it.id }, key = { "q_${it.id}" }) { qv ->
                            val qIdx = upNext.indexOfFirst { it.id == qv.id }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        VideoPlayerManager.playVideo(context, qv)
                                        showQueueSheet = false
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AsyncImage(
                                    model = qv.thumbnailUrl,
                                    contentDescription = qv.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.width(88.dp).height(50.dp).clip(RoundedCornerShape(6.dp))
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(qv.title, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(qv.channelName, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                                if (qIdx > 0) {
                                    IconButton(onClick = { VideoPlayerManager.moveQueueItem(qIdx, qIdx - 1) }, modifier = Modifier.size(40.dp)) {
                                        Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Move up", modifier = Modifier.size(18.dp))
                                    }
                                }
                                if (qIdx < upNext.lastIndex) {
                                    IconButton(onClick = { VideoPlayerManager.moveQueueItem(qIdx, qIdx + 1) }, modifier = Modifier.size(40.dp)) {
                                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Move down", modifier = Modifier.size(18.dp))
                                    }
                                }
                                IconButton(onClick = { VideoPlayerManager.removeFromQueue(qv.id) }, modifier = Modifier.size(44.dp)) {
                                    Icon(Icons.Default.Close, contentDescription = "Remove", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    openChannel?.let { ch ->
        ChannelSheetDialog(channel = ch, onDismiss = { openChannel = null })
    }

    if (showDownloadPicker) {
        AlertDialog(
            onDismissRequest = { showDownloadPicker = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Download Quality", color = MaterialTheme.colorScheme.onBackground, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(
                        Triple("2160p (4K)", 2160, false),
                        Triple("1440p (2K)", 1440, false),
                        Triple("1080p HD", 1080, false),
                        Triple("720p HD", 720, false),
                        Triple("480p SD", 480, false),
                        Triple("Audio Only (Opus/M4A)", 720, true)
                    ).forEach { (label, h, audioOnly) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showDownloadPicker = false
                                    Toast.makeText(context, "Downloading $label...", Toast.LENGTH_SHORT).show()
                                    DownloadManager.downloadVideo(context, video, maxHeight = h, audioOnly = audioOnly) { ok, err ->
                                        Toast.makeText(
                                            context,
                                            if (ok) "Downloaded ($label)" else "Download failed: ${err ?: "error"}",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                if (audioOnly) Icons.Default.Headphones else Icons.Default.Download,
                                contentDescription = null,
                                tint = YtPrimaryRed,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(label, color = MaterialTheme.colorScheme.onBackground, fontSize = 14.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDownloadPicker = false }) { Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        )
    }

    if (showPlaylistPicker) {
        val playlists by LibraryStore.playlists.collectAsState()
        var newPlName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPlaylistPicker = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Save to Playlist", color = MaterialTheme.colorScheme.onBackground, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newPlName,
                            onValueChange = { newPlName = it },
                            placeholder = { Text("New playlist...", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        TextButton(onClick = {
                            val id = LibraryStore.createPlaylist(newPlName)
                            if (id != null) {
                                LibraryStore.addToPlaylist(id, video)
                                Toast.makeText(context, "Saved to $newPlName", Toast.LENGTH_SHORT).show()
                                showPlaylistPicker = false
                            }
                        }) { Text("Create", color = YtPrimaryRed, fontWeight = FontWeight.Bold) }
                    }
                    playlists.forEach { pl ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    LibraryStore.addToPlaylist(pl.id, video)
                                    Toast.makeText(context, "Added to ${pl.name}", Toast.LENGTH_SHORT).show()
                                    showPlaylistPicker = false
                                }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(pl.name, color = MaterialTheme.colorScheme.onBackground, fontSize = 14.sp)
                            Text("${pl.videos.size}", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPlaylistPicker = false }) { Text("Close", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        )
    }

    if (showSettingsDialog) {
        ModalBottomSheet(
            onDismissRequest = { showSettingsDialog = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 8.dp)
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("Playback Settings", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                SettingsOptionRow("Quality", selectedQuality) {
                    showSettingsDialog = false
                    showQualityDialog = true
                }
                SettingsOptionRow("Playback speed", "${speed}x") {
                    showSettingsDialog = false
                    showSpeedDialog = true
                }
                SettingsOptionRow("Captions", selectedCaption?.uppercase() ?: "Off") {
                    showSettingsDialog = false
                    showCaptionDialog = true
                }
                SettingsOptionRow("Audio track", selectedAudioTrackLabel) {
                    showSettingsDialog = false
                    showAudioTrackDialog = true
                }
                SettingsOptionRow("Screen fit", if (fillScreen) "Zoom to fill" else "Fit to screen") {
                    fillScreen = !fillScreen
                }
                val sleepSnap = sleepTimerSec
                val sleepStr = when {
                    sleepSnap == null -> "Off"
                    sleepSnap == 0 -> "End of video"
                    else -> "${(sleepSnap + 59) / 60}m"
                }
                SettingsOptionRow("Sleep timer", sleepStr) {
                    showSettingsDialog = false
                    showSleepDialog = true
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outline)
                Text(
                    "Playback options",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SettingsOptionRow("Loop video", if (loopEnabled) "On" else "Off") {
                    VideoPlayerManager.setLoopEnabled(!loopEnabled)
                }
                SettingsOptionRow("Background play", if (backgroundPlay) "On" else "Off") {
                    VideoPlayerManager.setBackgroundPlay(!backgroundPlay)
                }
                SettingsOptionRow("Audio-only mode", if (audioOnlyMode) "On" else "Off") {
                    VideoPlayerManager.setAudioOnlyMode(!audioOnlyMode)
                }
                SettingsOptionRow("Skip silence", if (skipSilence) "On" else "Off") {
                    VideoPlayerManager.setSkipSilence(!skipSilence)
                }
                SettingsOptionRow("Data saver (480p mobile)", if (dataSaver) "On" else "Off") {
                    VideoPlayerManager.setDataSaverEnabled(!dataSaver)
                }
                SettingsOptionRow("Extreme data saver (240p)", if (extremeDataSaver) "On" else "Off") {
                    VideoPlayerManager.setExtremeDataSaverEnabled(!extremeDataSaver)
                }
                SettingsOptionRow("Play queue", "${upNext.size} queued") {
                    showSettingsDialog = false
                    showQueueSheet = true
                }

            }
        }
    }

    if (showQualityDialog) {
        AlertDialog(
            onDismissRequest = { showQualityDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Video Quality", color = MaterialTheme.colorScheme.onBackground, fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showQualityDialog = false
                                VideoPlayerManager.selectAutoQuality()
                            }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Auto (Recommended)", color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f))
                        if (selectedQuality.startsWith("Auto") && !selectedQuality.contains("HLS")) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = YtPrimaryRed)
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showQualityDialog = false
                                VideoPlayerManager.switchToAutoHls()
                            }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Auto (Adaptive HLS)", color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f))
                        if (selectedQuality.contains("HLS")) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = YtPrimaryRed)
                        }
                    }
                    qualities.forEach { q ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showQualityDialog = false
                                    VideoPlayerManager.selectQuality(q)
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("${q.label} (${q.codec})", color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f))
                            if (selectedQuality == q.label) {
                                Icon(Icons.Default.Check, contentDescription = null, tint = YtPrimaryRed)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showQualityDialog = false }) {
                    Text("Close", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        )
    }

    if (showCaptionDialog) {
        AlertDialog(
            onDismissRequest = { showCaptionDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Captions", color = MaterialTheme.colorScheme.onBackground, fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showCaptionDialog = false
                                VideoPlayerManager.selectCaption(null)
                            }
                            .padding(vertical = 10.dp)
                    ) {
                        Text("Off", color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f))
                        if (selectedCaption == null) Icon(Icons.Default.Check, contentDescription = null, tint = YtPrimaryRed)
                    }
                    captions.forEach { cap ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showCaptionDialog = false
                                    VideoPlayerManager.selectCaption(cap.languageCode)
                                }
                                .padding(vertical = 10.dp)
                        ) {
                            Text(cap.name, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f))
                            if (selectedCaption == cap.languageCode) Icon(Icons.Default.Check, contentDescription = null, tint = YtPrimaryRed)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCaptionDialog = false }) {
                    Text("Close", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        )
    }

    if (showAudioTrackDialog) {
        AlertDialog(
            onDismissRequest = { showAudioTrackDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Audio Track", color = MaterialTheme.colorScheme.onBackground, fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    if (audioTracks.size <= 1) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showAudioTrackDialog = false }
                                .padding(vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(selectedAudioTrackLabel, color = YtPrimaryRed, fontWeight = FontWeight.Bold)
                                Text(
                                    "Only one audio track is available for this video",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 12.sp
                                )
                            }
                            Icon(Icons.Default.Check, null, tint = YtPrimaryRed)
                        }
                    } else {
                        audioTracks.forEach { track ->
                            val isSel = selectedAudioTrackId == track.id ||
                                (selectedAudioTrackId == null && track.isDefault)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showAudioTrackDialog = false
                                        VideoPlayerManager.selectAudioTrack(track)
                                    }
                                    .padding(vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = track.displayName,
                                    color = if (isSel) YtPrimaryRed else MaterialTheme.colorScheme.onBackground,
                                    fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal
                                )
                                if (isSel) Icon(Icons.Default.Check, null, tint = YtPrimaryRed)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAudioTrackDialog = false }) {
                    Text("Close", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        )
    }

    if (showSpeedDialog) {
        val speeds = listOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.5f, 3.0f)
        AlertDialog(
            onDismissRequest = { showSpeedDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Playback Speed (${String.format("%.2f", speed)}x)", color = MaterialTheme.colorScheme.onBackground, fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Slider(
                        value = speed,
                        onValueChange = { raw ->
                            val snapped = (kotlin.math.round(raw * 20f) / 20f).coerceIn(0.25f, 3.0f)
                            VideoPlayerManager.setPlaybackSpeed(snapped)
                        },
                        valueRange = 0.25f..3.0f,
                        colors = SliderDefaults.colors(thumbColor = YtPrimaryRed, activeTrackColor = YtPrimaryRed)
                    )
                    speeds.forEach { sp ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showSpeedDialog = false
                                    VideoPlayerManager.setPlaybackSpeed(sp)
                                }
                                .padding(vertical = 8.dp)
                        ) {
                            Text("${sp}x", color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f))
                            if (kotlin.math.abs(speed - sp) < 0.01f) Icon(Icons.Default.Check, contentDescription = null, tint = YtPrimaryRed)
                        }
                    }
                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outline)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { VideoPlayerManager.setChannelSpeedLocked(!channelSpeedLocked) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Remember for ${video.channelName.ifBlank { "channel" }}",
                            color = MaterialTheme.colorScheme.onBackground,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = channelSpeedLocked,
                            onCheckedChange = { VideoPlayerManager.setChannelSpeedLocked(it) }
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSpeedDialog = false }) {
                    Text("Close", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        )
    }

    if (showSleepDialog) {
        val opts = listOf(null to "Off", 10 to "10 minutes", 15 to "15 minutes", 30 to "30 minutes", 45 to "45 minutes", 60 to "60 minutes", 0 to "End of video")
        AlertDialog(
            onDismissRequest = { showSleepDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Sleep Timer", color = MaterialTheme.colorScheme.onBackground, fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    opts.forEach { (mins, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showSleepDialog = false
                                    VideoPlayerManager.setSleepTimerMinutes(mins)
                                }
                                .padding(vertical = 10.dp)
                        ) {
                            Text(label, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSleepDialog = false }) {
                    Text("Close", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        )
    }

    if (showShareDialog) {
        val curPosMs = VideoPlayerManager.currentPosition.value
        val curSec = (curPosMs / 1000L).coerceAtLeast(0L)
        AlertDialog(
            onDismissRequest = { showShareDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Share Video", color = MaterialTheme.colorScheme.onBackground, fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showShareDialog = false
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, video.title)
                                    putExtra(Intent.EXTRA_TEXT, "${video.title}\nhttps://youtu.be/${video.id}")
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "Share video"))
                            }
                            .padding(vertical = 12.dp)
                    ) {
                        Text("Share clean link", color = MaterialTheme.colorScheme.onBackground, fontSize = 14.sp)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showShareDialog = false
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, video.title)
                                    putExtra(Intent.EXTRA_TEXT, "${video.title}\nhttps://youtu.be/${video.id}?t=$curSec")
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "Share video"))
                            }
                            .padding(vertical = 12.dp)
                    ) {
                        Text("Share starting at ${formatMs(curPosMs)}", color = YtPrimaryRed, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showShareDialog = false
                                clipboardManager.setText(AnnotatedString("https://youtu.be/${video.id}"))
                                Toast.makeText(context, "Link copied", Toast.LENGTH_SHORT).show()
                            }
                            .padding(vertical = 12.dp)
                    ) {
                        Text("Copy link", color = MaterialTheme.colorScheme.onBackground, fontSize = 14.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showShareDialog = false }) {
                    Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        )
    }
}

@Composable
private fun ActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(if (active) YtPrimaryRed.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = if (active) YtPrimaryRed else MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.width(6.dp))
        Text(label, color = if (active) YtPrimaryRed else MaterialTheme.colorScheme.onBackground, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

private fun formatMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
}

@Composable
private fun LiveHudOverlay(modifier: Modifier = Modifier) {
    val hudState by VideoPlayerManager.hudState.collectAsState()
    Column(
        modifier = modifier
            .padding(start = 10.dp, top = 46.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.78f))
            .padding(horizontal = 8.dp, vertical = 5.dp)
    ) {
        Text(
            text = "${hudState.tierId} | ${hudState.resolution} | ${hudState.bitrateKbps}kbps",
            color = Color(0xFF80CBC4),
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = "buf=${hudState.bufferedMs}ms | bw=${hudState.bandwidthEstimateKbps}kbps | drop=${hudState.droppedFrames}",
            color = Color.White,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = "state=${hudState.playerState} | ttff=${hudState.ttffMs}ms | abr=${hudState.abrSwitches} | track=${hudState.activeTrackLabel} | err=${hudState.lastErrorCodeName}",
            color = Color(0xFFFFCC80),
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun PlayerSeekBarSection(
    duration: Long,
    isLive: Boolean,
    isFullscreen: Boolean,
    isDraggingSeek: Boolean,
    dragPositionMs: Long,
    chapters: List<com.metube.player.data.model.VideoChapter>,
    scrubPreviewBitmap: Bitmap?,
    onScrubChange: (Long) -> Unit,
    onScrubFinish: () -> Unit,
    modifier: Modifier = Modifier
) {
    val position by VideoPlayerManager.currentPosition.collectAsState()
    val bufferedPosition by VideoPlayerManager.bufferedPosition.collectAsState()
    val displayPos = if (isDraggingSeek) dragPositionMs else position
    var isFineScrubbing by remember { mutableStateOf(false) }
    var fineAnchorMs by remember { mutableStateOf(0L) }
    LaunchedEffect(isDraggingSeek) {
        if (!isDraggingSeek) isFineScrubbing = false
    }

    Column(modifier = modifier.fillMaxWidth()) {
        if (isDraggingSeek) {
            val activeChap = chapters.lastOrNull { it.startMs <= dragPositionMs }?.title
            Column(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(bottom = 6.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.85f))
                    .padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                scrubPreviewBitmap?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Scrub preview",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .width(128.dp)
                            .height(72.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                }
                Text(
                    text = if (!activeChap.isNullOrBlank()) "${formatMs(dragPositionMs)} · $activeChap" else formatMs(dragPositionMs),
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (isFineScrubbing) "Fine scrubbing (4× precision)" else "Slide up for precise seeking",
                    color = if (isFineScrubbing) Color(0xFFFFD54F) else Color.White.copy(alpha = 0.72f),
                    fontSize = 9.5.sp,
                    fontWeight = if (isFineScrubbing) FontWeight.SemiBold else FontWeight.Normal
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.36f))
                    )
                )
                .padding(horizontal = 10.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(formatMs(displayPos), color = Color.White, fontSize = 11.sp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                ) {
                    val insetPx = 10.dp.toPx()
                    val trackWidth = (size.width - insetPx * 2f).coerceAtLeast(1f)
                    val bufFrac = if (duration > 0L) (bufferedPosition.toFloat() / duration).coerceIn(0f, 1f) else 0f
                    drawRect(
                        color = Color.White.copy(alpha = 0.38f),
                        topLeft = Offset(insetPx, 0f),
                        size = Size(trackWidth * bufFrac, size.height)
                    )
                    if (duration > 0L) {
                        chapters.forEach { ch ->
                            val x = insetPx + (ch.startMs.toFloat() / duration).coerceIn(0f, 1f) * trackWidth
                            drawRect(
                                color = Color(0xFFFFD54F),
                                topLeft = Offset(x - 1.dp.toPx(), -1.dp.toPx()),
                                size = Size(2.dp.toPx(), size.height + 2.dp.toPx())
                            )
                        }
                    }
                }
                Slider(
                    value = if (duration > 0L) (displayPos.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                    onValueChange = { frac ->
                        if (duration <= 0L) return@Slider
                        val rawMs = (frac * duration).toLong()
                        if (isFineScrubbing) {
                            val delta = rawMs - fineAnchorMs
                            onScrubChange((fineAnchorMs + delta / 4L).coerceIn(0L, duration))
                        } else {
                            fineAnchorMs = rawMs
                            onScrubChange(rawMs)
                        }
                    },
                    onValueChangeFinished = {
                        isFineScrubbing = false
                        onScrubFinish()
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = YtPrimaryRed,
                        activeTrackColor = YtPrimaryRed,
                        inactiveTrackColor = Color.Transparent
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(duration) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                var pullY = 0f
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull() ?: break
                                    if (!ch.pressed) {
                                        isFineScrubbing = false
                                        break
                                    }
                                    pullY += ch.position.y - ch.previousPosition.y
                                    val fine = pullY < -42f
                                    if (fine != isFineScrubbing) {
                                        isFineScrubbing = fine
                                        fineAnchorMs = dragPositionMs
                                    }
                                }
                            }
                        }
                )
            }
            if (isLive) {
                TextButton(
                    onClick = { VideoPlayerManager.seekToLiveEdge() },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) {
                    Text("● GO LIVE", color = YtPrimaryRed, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                val activeChapter = chapters.lastOrNull { it.startMs <= displayPos }?.title
                val durLabel = if (!activeChapter.isNullOrBlank()) "${formatMs(duration)} · ${activeChapter.take(18)}" else formatMs(duration)
                Text(durLabel, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { VideoPlayerManager.setFullscreen(!isFullscreen) }) {
                Icon(
                    imageVector = if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                    contentDescription = "Fullscreen",
                    tint = Color.White
                )
            }
        }
    }
}

@Composable
private fun ChaptersStrip(chapters: List<com.metube.player.data.model.VideoChapter>) {
    val chapterPos by VideoPlayerManager.currentPosition.collectAsState()
    Spacer(modifier = Modifier.height(12.dp))
    Text("Chapters", color = MaterialTheme.colorScheme.onBackground, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    Spacer(modifier = Modifier.height(6.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        chapters.forEachIndexed { idx, ch ->
            val nextStart = chapters.getOrNull(idx + 1)?.startMs ?: Long.MAX_VALUE
            val isCurrent = chapterPos in ch.startMs until nextStart
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (isCurrent) YtPrimaryRed.copy(alpha = 0.22f) else MaterialTheme.colorScheme.surface)
                    .clickable { VideoPlayerManager.seekTo(ch.startMs) }
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            ) {
                Text(
                    text = "${formatMs(ch.startMs)}  ${ch.title}",
                    color = if (isCurrent) YtPrimaryRed else MaterialTheme.colorScheme.onBackground,
                    fontSize = 11.5.sp,
                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun MiniPlayerProgressBar(duration: Long) {
    val pos by VideoPlayerManager.currentPosition.collectAsState()
    val frac = if (duration > 0L) (pos.toFloat() / duration).coerceIn(0f, 1f) else 0f
    LinearProgressIndicator(
        progress = { frac },
        color = YtPrimaryRed,
        trackColor = Color.White.copy(alpha = 0.15f),
        modifier = Modifier
            .fillMaxWidth()
            .height(2.dp)
    )
}

@Composable
private fun SettingsOptionRow(label: String, value: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = MaterialTheme.colorScheme.onBackground, fontSize = 14.sp)
        Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Suppress("DEPRECATION")
@Composable
private fun ClickableTimestampText(
    text: String,
    color: Color,
    fontSize: androidx.compose.ui.unit.TextUnit,
    lineHeight: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified,
    onSeekMs: (Long) -> Unit
) {
    val tsRegex = remember { Regex("\\b(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})\\b") }
    val annotated = remember(text) {
        buildAnnotatedString {
            var lastIdx = 0
            for (m in tsRegex.findAll(text)) {
                if (m.range.first > lastIdx) {
                    append(text.substring(lastIdx, m.range.first))
                }
                val h = m.groupValues[1].toLongOrNull() ?: 0L
                val min = m.groupValues[2].toLongOrNull() ?: 0L
                val sec = m.groupValues[3].toLongOrNull() ?: 0L
                val totalMs = ((h * 3600L) + (min * 60L) + sec) * 1000L
                pushStringAnnotation(tag = "TS", annotation = totalMs.toString())
                withStyle(SpanStyle(color = Color(0xFF3EA6FF), fontWeight = FontWeight.SemiBold)) {
                    append(m.value)
                }
                pop()
                lastIdx = m.range.last + 1
            }
            if (lastIdx < text.length) {
                append(text.substring(lastIdx))
            }
        }
    }
    ClickableText(
        text = annotated,
        style = TextStyle(color = color, fontSize = fontSize, lineHeight = lineHeight),
        onClick = { offset ->
            annotated.getStringAnnotations(tag = "TS", start = offset, end = offset)
                .firstOrNull()?.item?.toLongOrNull()?.let(onSeekMs)
        }
    )
}


@Suppress("DEPRECATION")
@Composable
private fun RichDescriptionText(
    text: String,
    onSeekMs: (Long) -> Unit,
    onOpenUrl: (String) -> Unit
) {
    val tokenRegex = remember {
        Regex("(https?://\\S+|#\\w+|\\b(?:\\d{1,2}:)?\\d{1,2}:\\d{2}\\b)")
    }
    val linkColor = Color(0xFF3EA6FF)
    val baseColor = MaterialTheme.colorScheme.onSurface
    val annotated = remember(text) {
        buildAnnotatedString {
            var last = 0
            for (m in tokenRegex.findAll(text)) {
                if (m.range.first > last) append(text.substring(last, m.range.first))
                val tok = m.value
                when {
                    tok.startsWith("http://") || tok.startsWith("https://") -> {
                        pushStringAnnotation("URL", tok)
                        withStyle(SpanStyle(color = linkColor)) { append(tok) }
                        pop()
                    }
                    tok.startsWith("#") -> {
                        withStyle(SpanStyle(color = linkColor, fontWeight = FontWeight.Medium)) { append(tok) }
                    }
                    else -> {
                        val parts = tok.split(":").mapNotNull { it.toIntOrNull() }
                        val sec = when (parts.size) {
                            2 -> parts[0] * 60L + parts[1]
                            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
                            else -> -1L
                        }
                        if (sec >= 0L) {
                            pushStringAnnotation("SEEK_MS", (sec * 1000L).toString())
                            withStyle(SpanStyle(color = linkColor, fontWeight = FontWeight.SemiBold)) { append(tok) }
                            pop()
                        } else {
                            append(tok)
                        }
                    }
                }
                last = m.range.last + 1
            }
            if (last < text.length) append(text.substring(last))
        }
    }
    ClickableText(
        text = annotated,
        style = TextStyle(color = baseColor, fontSize = 13.sp, lineHeight = 19.sp),
        onClick = { offset ->
            annotated.getStringAnnotations("SEEK_MS", offset, offset).firstOrNull()?.item?.toLongOrNull()?.let {
                onSeekMs(it)
                return@ClickableText
            }
            annotated.getStringAnnotations("URL", offset, offset).firstOrNull()?.item?.let {
                onOpenUrl(it)
            }
        }
    )
}
