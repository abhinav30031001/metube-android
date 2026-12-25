package com.metube.player.ui.screens

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import android.widget.Toast

import android.content.Intent
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.VideoDetails
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.YouTubeVideoExtractor
import com.metube.player.player.ShortsPlayerManager
import com.metube.player.ui.components.ChannelAvatarBadge
import com.metube.player.ui.components.CommentsSheet
import com.metube.player.ui.theme.YtPrimaryRed
import com.metube.player.ui.viewmodel.ShortsNavigationSeed
import com.metube.player.ui.viewmodel.ShortsViewModel
import com.metube.player.ui.viewmodel.UiState
import kotlinx.coroutines.delay

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ShortsScreen(
    reselectTick: Int = 0,
    onOpenChannel: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    shortsViewModel: ShortsViewModel = viewModel()
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val uiState by shortsViewModel.uiState.collectAsState()
    val initialPage by shortsViewModel.initialPage.collectAsState()
    val seedVersion by ShortsNavigationSeed.seedVersion.collectAsState()

    val isPlaying by ShortsPlayerManager.isPlaying.collectAsState()
    val isBuffering by ShortsPlayerManager.isBuffering.collectAsState()
    val error by ShortsPlayerManager.error.collectAsState()
    val activePlayer by ShortsPlayerManager.activePlayerFlow.collectAsState()
    val currentPos by ShortsPlayerManager.currentPosition.collectAsState()
    val duration by ShortsPlayerManager.duration.collectAsState()
    val autoAdvance by ShortsPlayerManager.autoAdvance.collectAsState()
    val isMuted by ShortsPlayerManager.isMuted.collectAsState()
    val watchLaterList by LibraryStore.watchLater.collectAsState()
    var moreForShort by remember { mutableStateOf<VideoItem?>(null) }
    val shortEndedTick by ShortsPlayerManager.shortEndedTick.collectAsState()
    val selectedQuality by ShortsPlayerManager.selectedQualityHeight.collectAsState()
    var showQualityDialog by remember { mutableStateOf(false) }

    val likedVideos by LibraryStore.likedVideos.collectAsState()
    val dislikedIds by LibraryStore.dislikedIds.collectAsState()
    val subscriptions by LibraryStore.subscriptions.collectAsState()

    var commentsForVideo by remember { mutableStateOf<VideoItem?>(null) }

    LaunchedEffect(seedVersion) {
        shortsViewModel.loadShorts()
    }

    DisposableEffect(Unit) {
        onDispose {
            ShortsPlayerManager.release()
        }
    }

    val isCommentsOpen = commentsForVideo != null
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .weight(if (isCommentsOpen) 0.34f else 1f)
            .background(Color.Black)
    ) {
        when (val st = uiState) {
            is UiState.Loading -> {
                CircularProgressIndicator(color = YtPrimaryRed, modifier = Modifier.align(Alignment.Center))
            }
            is UiState.Empty, is UiState.Error -> {
                val msg = (st as? UiState.Error)?.message ?: (st as? UiState.Empty)?.message ?: "No Shorts available"
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(msg, color = Color.White, fontSize = 14.sp)
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = { shortsViewModel.loadShorts(forceRefresh = true) },
                        colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                    ) {
                        Text("Retry", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
            is UiState.Content -> {
                val shorts = st.data
                val pagerState = rememberPagerState(
                    initialPage = initialPage.coerceIn(0, (shorts.size - 1).coerceAtLeast(0)),
                    pageCount = { shorts.size }
                )

                LaunchedEffect(reselectTick) {
                    if (reselectTick > 0) {
                        if (pagerState.currentPage > 0) pagerState.animateScrollToPage(0)
                        else shortsViewModel.loadShorts(forceRefresh = true)
                    }
                }

                LaunchedEffect(seedVersion, initialPage) {
                    if (initialPage in shorts.indices && pagerState.currentPage != initialPage) {
                        pagerState.scrollToPage(initialPage)
                    }
                }

                LaunchedEffect(shortEndedTick) {
                    if (shortEndedTick > 0 && autoAdvance && pagerState.currentPage + 1 < shorts.size) {
                        pagerState.animateScrollToPage(pagerState.currentPage + 1)
                    }
                }

                LaunchedEffect(pagerState.currentPage, shorts) {
                    val current = shorts.getOrNull(pagerState.currentPage) ?: return@LaunchedEffect
                    val nextTwo = listOfNotNull(
                        shorts.getOrNull(pagerState.currentPage + 1),
                        shorts.getOrNull(pagerState.currentPage + 2)
                    )
                    ShortsPlayerManager.playShort(context, current, nextTwo)
                    shortsViewModel.onShortViewed(pagerState.currentPage, current)
                    shortsViewModel.loadMoreIfNeeded(pagerState.currentPage)
                }

                VerticalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize()
                ) { pageIdx ->
                    val short = shorts.getOrNull(pageIdx) ?: return@VerticalPager
                    val isCurrent = pageIdx == pagerState.currentPage
                    val isLiked = likedVideos.any { it.id == short.id }
                    val isDisliked = dislikedIds.contains(short.id)
                    val isSub = subscriptions.any {
                        (short.channelId.isNotBlank() && it.id == short.channelId) ||
                            it.name.equals(short.channelName, ignoreCase = true)
                    }
                    var showDoubleTapHeart by remember { mutableStateOf(false) }
                    var heartOffset by remember { mutableStateOf<Offset?>(null) }
                    var isHoldingPause by remember { mutableStateOf(false) }

                    LaunchedEffect(showDoubleTapHeart) {
                        if (showDoubleTapHeart) {
                            delay(700L)
                            showDoubleTapHeart = false
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(short.id) {
                                detectTapGestures(
                                    onTap = { ShortsPlayerManager.togglePlayPause() },
                                    onDoubleTap = { pos ->
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        if (!isLiked) { LibraryStore.toggleLike(short); shortsViewModel.onShortLiked(short) }
                                        heartOffset = pos
                                        showDoubleTapHeart = true
                                    },
                                    onLongPress = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        isHoldingPause = true
                                        ShortsPlayerManager.pause()
                                    },
                                    onPress = {
                                        tryAwaitRelease()
                                        if (isHoldingPause) {
                                            isHoldingPause = false
                                            ShortsPlayerManager.togglePlayPause()
                                        }
                                    }
                                )
                            }
                            .pointerInput(short.id, "swipe_channel") {
                                var dragX = 0f
                                detectHorizontalDragGestures(
                                    onDragStart = { dragX = 0f },
                                    onHorizontalDrag = { _, delta -> dragX += delta },
                                    onDragEnd = {
                                        if (dragX < -160f) {
                                            onOpenChannel(short.channelId.ifBlank { short.channelName })
                                        }
                                        dragX = 0f
                                    }
                                )
                            }
                    ) {
                        if (short.thumbnailUrl.isNotBlank() && (!isCurrent || !isPlaying || error != null)) {
                            AsyncImage(
                                model = short.thumbnailUrl,
                                contentDescription = short.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        val player = activePlayer
                        if (isCurrent && player != null) {
                            val pvHolder = remember { mutableStateOf<PlayerView?>(null) }
                            DisposableEffect(short.id, player) {
                                onDispose {
                                    pvHolder.value?.player = null
                                }
                            }
                            AndroidView(
                                factory = { ctx ->
                                    PlayerView(ctx).apply {
                                        useController = false
                                        isClickable = false
                                        isFocusable = false
                                        setOnTouchListener { _, _ -> false }
                                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                        this.player = player
                                        pvHolder.value = this
                                    }
                                },
                                update = { pv ->
                                    pvHolder.value = pv
                                    pv.keepScreenOn = isCurrent && isPlaying
                                    if (pv.player !== player) pv.player = player
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }

                        if (isCurrent && isBuffering) {
                            CircularProgressIndicator(
                                color = YtPrimaryRed,
                                modifier = Modifier.align(Alignment.Center)
                            )
                        } else if (isCurrent && error != null) {
                            Column(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.Black.copy(alpha = 0.72f))
                                    .padding(horizontal = 20.dp, vertical = 14.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = error.orEmpty(),
                                    color = Color.White,
                                    fontSize = 13.5.sp
                                )
                                if (shorts.size > 1) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = "Swipe up for next Short",
                                        color = Color.LightGray,
                                        fontSize = 12.sp
                                    )
                                }
                                Spacer(modifier = Modifier.height(10.dp))
                                Button(
                                    onClick = { ShortsPlayerManager.togglePlayPause() },
                                    colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                                ) {
                                    Text("Retry", color = Color.White, fontWeight = FontWeight.Bold)
                                }
                            }
                        } else if (isCurrent && !isPlaying) {
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .align(Alignment.Center)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.55f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = "Paused",
                                    tint = Color.White,
                                    modifier = Modifier.size(38.dp)
                                )
                            }
                        }

                        androidx.compose.animation.AnimatedVisibility(
                            visible = showDoubleTapHeart,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = heartOffset?.let { pt ->
                                val halfPx = with(density) { 44.dp.roundToPx() }
                                Modifier.offset {
                                    IntOffset(
                                        (pt.x.roundToInt() - halfPx).coerceAtLeast(0),
                                        (pt.y.roundToInt() - halfPx).coerceAtLeast(0)
                                    )
                                }
                            } ?: Modifier.align(Alignment.Center)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Favorite,
                                contentDescription = null,
                                tint = YtPrimaryRed,
                                modifier = Modifier.size(88.dp)
                            )
                        }

                        if (!isHoldingPause) {
                        // Compact right-side action rail (leaves >85% of video unobstructed)
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 8.dp, bottom = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            ShortsRailAction(
                                icon = Icons.Default.ThumbUp,
                                label = if (isLiked) "Liked" else "Like",
                                tint = if (isLiked) YtPrimaryRed else Color.White,
                                onClick = { if (!isLiked) shortsViewModel.onShortLiked(short); LibraryStore.toggleLike(short) }
                            )
                            ShortsRailAction(
                                icon = Icons.Default.ThumbDown,
                                label = "Dislike",
                                tint = if (isDisliked) YtPrimaryRed else Color.White,
                                onClick = { LibraryStore.toggleDislike(short.id) }
                            )
                            ShortsRailAction(
                                icon = Icons.Default.Comment,
                                label = "Comments",
                                onClick = { commentsForVideo = short }
                            )
                            ShortsRailAction(
                                icon = Icons.Default.Share,
                                label = "Share",
                                onClick = {
                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, short.title)
                                        putExtra(Intent.EXTRA_TEXT, "${short.title}\nhttps://www.youtube.com/shorts/${short.id}")
                                    }
                                    context.startActivity(Intent.createChooser(sendIntent, "Share Short"))
                                }
                            )
                            ShortsRailAction(
                                icon = Icons.Default.MoreVert,
                                label = "More",
                                onClick = { moreForShort = short }
                            )
                            Box(contentAlignment = Alignment.BottomCenter) {
                                ChannelAvatarBadge(
                                    channelName = short.channelName,
                                    avatarUrl = short.channelThumbnailUrl,
                                    sizeDp = 32,
                                    onClick = { onOpenChannel(short.channelId.ifBlank { short.channelName }) }
                                )
                                if (!isSub) {
                                    Box(
                                        modifier = Modifier
                                            .size(14.dp)
                                            .clip(CircleShape)
                                            .background(YtPrimaryRed)
                                            .clickable {
                                                LibraryStore.toggleSubscription(
                                                    ChannelItem(short.channelId.ifBlank { short.channelName }, short.channelName)
                                                )
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Default.Add, contentDescription = "Subscribe", tint = Color.White, modifier = Modifier.size(10.dp))
                                    }
                                }
                            }
                        }

                        // Compact top-right Sound + Quality + Auto-advance pills
                        Row(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .statusBarsPadding()
                                .padding(top = 8.dp, end = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.38f))
                                    .clickable { ShortsPlayerManager.setMuted(!isMuted) }
                                    .padding(6.dp)
                            ) {
                                Icon(
                                    imageVector = if (isMuted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                                    contentDescription = if (isMuted) "Unmute" else "Mute",
                                    tint = Color.White,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color.Black.copy(alpha = 0.38f))
                                    .clickable { showQualityDialog = true }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Settings,
                                    contentDescription = "Shorts quality",
                                    tint = Color.White,
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = if (selectedQuality <= 0) "Auto" else "${selectedQuality}p",
                                    color = Color.White,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color.Black.copy(alpha = 0.38f))
                                    .clickable { ShortsPlayerManager.setAutoAdvance(!autoAdvance) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = if (autoAdvance) Icons.Default.SkipNext else Icons.Default.RepeatOne,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = if (autoAdvance) "Auto" else "Loop",
                                    color = Color.White,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        // Compact bottom-left metadata
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .fillMaxWidth(0.74f)
                                .padding(start = 12.dp, bottom = 16.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = if (short.channelName.startsWith("@")) short.channelName else "@${short.channelName}",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.clickable {
                                        onOpenChannel(short.channelId.ifBlank { short.channelName })
                                    }
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (isSub) Color.White.copy(alpha = 0.2f) else Color.White)
                                        .clickable {
                                            LibraryStore.toggleSubscription(
                                                ChannelItem(short.channelId.ifBlank { short.channelName }, short.channelName)
                                            )
                                        }
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        text = if (isSub) "Subscribed" else "Subscribe",
                                        color = if (isSub) Color.White else Color.Black,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = short.title,
                                color = Color.White,
                                fontSize = 12.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                lineHeight = 16.sp
                            )
                        }

                        }
                        if (!isHoldingPause && isCurrent && duration > 0L && !isCommentsOpen) {
                            Slider(
                                value = (currentPos.toFloat() / duration.toFloat()).coerceIn(0f, 1f),
                                onValueChange = { frac ->
                                    ShortsPlayerManager.seekTo((frac * duration).toLong())
                                },
                                colors = SliderDefaults.colors(
                                    thumbColor = YtPrimaryRed,
                                    activeTrackColor = YtPrimaryRed,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.28f)
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .align(Alignment.BottomCenter)
                                    .height(12.dp)
                                    .padding(horizontal = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    moreForShort?.let { targetShort ->
        ModalBottomSheet(
            onDismissRequest = { moreForShort = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            val isSavedLater = watchLaterList.any { it.id == targetShort.id }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 20.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            moreForShort = null
                            val added = LibraryStore.toggleWatchLater(targetShort)
                            Toast.makeText(
                                context,
                                if (added) "Saved to Watch Later" else "Removed from Watch Later",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        if (isSavedLater) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Text(if (isSavedLater) "Remove from Watch Later" else "Save to Watch Later", fontSize = 15.sp)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            moreForShort = null
                            LibraryStore.markNotInterested(targetShort.id)
                            shortsViewModel.dismissShort(targetShort.id)
                            Toast.makeText(context, "Hidden from Shorts feed", Toast.LENGTH_SHORT).show()
                        }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.NotInterested, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(modifier = Modifier.width(16.dp))
                    Text("Not interested", fontSize = 15.sp)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            moreForShort = null
                            val chKey = targetShort.channelId.ifBlank { targetShort.channelName }
                            LibraryStore.blockChannel(chKey)
                            shortsViewModel.dismissChannel(chKey)
                            Toast.makeText(context, "Won't recommend ${targetShort.channelName}", Toast.LENGTH_SHORT).show()
                        }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.DoNotDisturbOn, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(modifier = Modifier.width(16.dp))
                    Text("Don't recommend this channel", fontSize = 15.sp)
                }
            }
        }
    }

    if (showQualityDialog) {
        AlertDialog(
            onDismissRequest = { showQualityDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Shorts Quality", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(
                        0 to "Auto (up to 1080p)",
                        1080 to "1080p HD",
                        720 to "720p HD",
                        480 to "480p SD",
                        360 to "360p"
                    ).forEach { (h, label) ->
                        val active = selectedQuality == h
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showQualityDialog = false
                                    ShortsPlayerManager.setQualityHeight(context, h)
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = label,
                                color = if (active) YtPrimaryRed else MaterialTheme.colorScheme.onSurface,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                fontSize = 14.sp
                            )
                            if (active) {
                                Icon(Icons.Default.Check, contentDescription = null, tint = YtPrimaryRed, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showQualityDialog = false }) { Text("Close", color = YtPrimaryRed) }
            }
        )
    }

    commentsForVideo?.let { target ->
        // Reset per-Short so a stale token from the previous Short is never reused,
        // and keep a loading flag so the sheet doesn't flash "comments unavailable".
        var detailsLoaded by remember(target.id) { mutableStateOf(false) }
        var details by remember(target.id) { mutableStateOf(VideoDetails()) }
        LaunchedEffect(target.id) {
            var d = YouTubeVideoExtractor.fetchVideoDetails(target.id)
            if (d.commentsToken.isNullOrBlank()) {
                delay(600L)
                d = YouTubeVideoExtractor.fetchVideoDetails(target.id)
            }
            details = d
            detailsLoaded = true
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.66f)
        ) {
            if (!detailsLoaded) {
                Surface(
                    modifier = Modifier.fillMaxSize().clickable(enabled = false) {},
                    shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = YtPrimaryRed)
                    }
                }
            } else {
                CommentsSheet(
                    videoId = target.id,
                    commentsToken = details.commentsToken,
                    commentCountText = details.commentCountText,
                    onDismiss = { commentsForVideo = null },
                    onSeekMs = {},
                    onOpenChannel = { ch ->
                        commentsForVideo = null
                        onOpenChannel(ch.id.ifBlank { ch.handle.ifBlank { ch.name } })
                    }
                )
            }
        }
    }
    }
}

@Composable
private fun ShortsRailAction(
    icon: ImageVector,
    label: String,
    tint: Color = Color.White,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(modifier = Modifier.height(2.dp))
        Text(text = label, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Medium)
    }
}
