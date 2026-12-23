package com.metube.player.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.ChannelAboutInfo
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.CommunityPost
import com.metube.player.data.model.PlaylistItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.YouTubeVideoExtractor
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.components.ChannelAvatarBadge
import com.metube.player.ui.components.CompactVideoCard
import com.metube.player.ui.components.ShimmerCompactVideoCard
import com.metube.player.ui.components.ShortShelfCard
import com.metube.player.ui.theme.YtPrimaryRed
import com.metube.player.ui.viewmodel.ChannelViewModel
import com.metube.player.ui.viewmodel.ShortsNavigationSeed
import com.metube.player.ui.viewmodel.UiState
import kotlinx.coroutines.launch

@kotlin.OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChannelScreen(
    channelId: String,
    onBack: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenShorts: (List<VideoItem>, Int) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    channelViewModel: ChannelViewModel = viewModel()
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val uiState by channelViewModel.uiState.collectAsState()
    val channel by channelViewModel.channel.collectAsState()
    val tabs by channelViewModel.tabs.collectAsState()
    val selectedTabIndex by channelViewModel.selectedTabIndex.collectAsState()
    val sortChips by channelViewModel.sortChips.collectAsState()
    val selectedSortLabel by channelViewModel.selectedSortLabel.collectAsState()
    val videos by channelViewModel.videos.collectAsState()
    val shorts by channelViewModel.shorts.collectAsState()
    val playlists by channelViewModel.playlists.collectAsState()
    val communityPosts by channelViewModel.communityPosts.collectAsState()
    val about by channelViewModel.about.collectAsState()
    val nextContinuation by channelViewModel.nextContinuation.collectAsState()
    val isLoadingMore by channelViewModel.isLoadingMore.collectAsState()
    val isTabLoading by channelViewModel.isTabLoading.collectAsState()
    val channelSearchResults by channelViewModel.channelSearchResults.collectAsState()
    val isChannelSearching by channelViewModel.isChannelSearching.collectAsState()
    var showChannelSearch by remember(channelId) { mutableStateOf(false) }
    var channelQuery by remember(channelId) { mutableStateOf("") }

    val subscriptions by LibraryStore.subscriptions.collectAsState()
    val channelNotifPrefs by LibraryStore.channelNotifPrefs.collectAsState()
    val listState = remember(channelId) { LazyListState() }
    var showBellMenu by remember { mutableStateOf(false) }

    var openPlaylist by remember { mutableStateOf<PlaylistItem?>(null) }
    var playlistVideos by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    var playlistLoading by remember { mutableStateOf(false) }

    LaunchedEffect(channelId) {
        channelViewModel.loadChannel(channelId)
    }

    val lastVisible by remember {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
    }
    LaunchedEffect(lastVisible, videos.size, nextContinuation, isLoadingMore, isTabLoading) {
        if (nextContinuation != null && !isLoadingMore && !isTabLoading && lastVisible >= videos.size - 2) {
            channelViewModel.loadMore()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Top App Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
            val showTopTitle by remember {
                derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 120 }
            }
            Box(modifier = Modifier.weight(1f)) {
                androidx.compose.animation.AnimatedVisibility(visible = showTopTitle, enter = fadeIn(), exit = fadeOut()) {
                    Text(
                        text = channel?.name ?: "",
                        color = MaterialTheme.colorScheme.onBackground,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            IconButton(onClick = {
                showChannelSearch = !showChannelSearch
                if (!showChannelSearch) {
                    channelQuery = ""
                    channelViewModel.clearChannelSearch()
                }
            }) {
                Icon(
                    imageVector = if (showChannelSearch) Icons.Default.Close else Icons.Default.Search,
                    contentDescription = "Search in channel",
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
        }

        if (showChannelSearch) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = channelQuery,
                    onValueChange = { channelQuery = it },
                    placeholder = { Text("Search in ${channel?.name ?: "channel"}") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                IconButton(onClick = { channelViewModel.searchInChannel(channelQuery) }) {
                    Icon(Icons.Default.Search, contentDescription = "Run channel search")
                }
            }
        }

        if (showChannelSearch && (isChannelSearching || channelSearchResults != null)) {
            if (isChannelSearching) {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(4) { ShimmerCompactVideoCard() }
                }
            } else {
                val found = channelSearchResults.orEmpty()
                if (found.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No matching videos in this channel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 100.dp)) {
                        items(found, key = { "cs_${it.id}" }) { v ->
                            CompactVideoCard(video = v, onClick = { VideoPlayerManager.playVideo(context, v) })
                        }
                    }
                }
            }
        } else when (val st = uiState) {
            is UiState.Loading -> {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(5) { ShimmerCompactVideoCard() }
                }
            }
            is UiState.Error -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                        Text(st.message, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = { channelViewModel.loadChannel(channelId, forceRefresh = true) },
                            colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                        ) {
                            Text("Retry", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            else -> {
                val ch = channel ?: ChannelItem(id = channelId, name = channelId)
                val isSub = subscriptions.any {
                    (ch.id.startsWith("UC") && it.id == ch.id) ||
                        it.id == ch.id ||
                        it.name.equals(ch.name, ignoreCase = true)
                }
                val notifPref = channelNotifPrefs[ch.id.lowercase()] ?: "PERSONALIZED"
                val currentTabTitle = tabs.getOrNull(selectedTabIndex)?.title ?: "Videos"
                val tabScrollPositions = remember { mutableStateMapOf<Int, Pair<Int, Int>>() }
                var prevTabIndex by remember { mutableStateOf(selectedTabIndex) }
                LaunchedEffect(selectedTabIndex) {
                    if (prevTabIndex != selectedTabIndex) {
                        tabScrollPositions[prevTabIndex] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                        prevTabIndex = selectedTabIndex
                        val saved = tabScrollPositions[selectedTabIndex]
                        if (saved != null) {
                            listState.scrollToItem(saved.first, saved.second)
                        } else if (listState.firstVisibleItemIndex > 1) {
                            listState.scrollToItem(1)
                        }
                    }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(tabs.size, selectedTabIndex) {
                            var dragX = 0f
                            detectHorizontalDragGestures(
                                onDragStart = { dragX = 0f },
                                onHorizontalDrag = { _, delta -> dragX += delta },
                                onDragEnd = {
                                    if (tabs.size > 1) {
                                        if (dragX < -140f && selectedTabIndex < tabs.lastIndex) {
                                            channelViewModel.selectTab(selectedTabIndex + 1)
                                        } else if (dragX > 140f && selectedTabIndex > 0) {
                                            channelViewModel.selectTab(selectedTabIndex - 1)
                                        }
                                    }
                                    dragX = 0f
                                }
                            )
                        },
                    contentPadding = PaddingValues(bottom = 100.dp)
                ) {
                    // Banner + Header
                    item(key = "channel_header") {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            if (ch.bannerUrl.isNotBlank()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp)
                                        .aspectRatio(6f / 1f)
                                        .clip(RoundedCornerShape(12.dp))
                                ) {
                                    AsyncImage(
                                        model = ch.bannerUrl,
                                        contentDescription = "${ch.name} banner",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(28.dp)
                                            .background(
                                                androidx.compose.ui.graphics.Brush.verticalGradient(
                                                    listOf(Color.Black.copy(alpha = 0.28f), Color.Transparent)
                                                )
                                            )
                                    )
                                }
                                Spacer(modifier = Modifier.height(12.dp))
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ChannelAvatarBadge(
                                    channelName = ch.name,
                                    avatarUrl = ch.thumbnailUrl,
                                    sizeDp = 72
                                )
                                Spacer(modifier = Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = ch.name,
                                            color = MaterialTheme.colorScheme.onBackground,
                                            fontSize = 21.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (ch.verified) {
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Icon(
                                                imageVector = Icons.Default.CheckCircle,
                                                contentDescription = "Verified",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                    val meta = listOfNotNull(
                                        ch.handle.takeIf { it.isNotBlank() },
                                        ch.subscriberCountText.takeIf { it.isNotBlank() },
                                        ch.videoCountText.takeIf { it.isNotBlank() }
                                    ).joinToString(" · ")
                                    if (meta.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(3.dp))
                                        Text(
                                            text = meta,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            fontSize = 12.5.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }

                            val descText = ch.description.ifBlank { about.description }
                            if (descText.isNotBlank()) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = descText,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 12.5.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            val aboutIdx = tabs.indexOfFirst { it.title.equals("About", ignoreCase = true) }
                                            if (aboutIdx >= 0) channelViewModel.selectTab(aboutIdx)
                                        }
                                        .padding(horizontal = 16.dp)
                                )
                            }

                            // Full-width Subscribe button + Bell menu
                            Spacer(modifier = Modifier.height(12.dp))
                            Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); LibraryStore.toggleSubscription(ch) },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = animateColorAsState(
                                                if (isSub) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.onBackground,
                                                tween(220), label = "ch_sub_bg"
                                            ).value,
                                            contentColor = animateColorAsState(
                                                if (isSub) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.background,
                                                tween(220), label = "ch_sub_fg"
                                            ).value
                                        ),
                                        shape = RoundedCornerShape(20.dp),
                                        modifier = Modifier.weight(1f).height(40.dp)
                                    ) {
                                        Text(
                                            text = if (isSub) "Subscribed" else "Subscribe",
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    if (isSub) {
                                        FilledTonalIconButton(onClick = { showBellMenu = true }) {
                                            Icon(
                                                imageVector = when (notifPref) {
                                                    "ALL" -> Icons.Default.NotificationsActive
                                                    "NONE" -> Icons.Default.NotificationsOff
                                                    else -> Icons.Default.Notifications
                                                },
                                                contentDescription = "Notification preference"
                                            )
                                        }
                                    }
                                }
                                DropdownMenu(
                                    expanded = showBellMenu,
                                    onDismissRequest = { showBellMenu = false },
                                    modifier = Modifier.background(MaterialTheme.colorScheme.surface)
                                ) {
                                    listOf("ALL" to "All", "PERSONALIZED" to "Personalised", "NONE" to "None").forEach { (k, label) ->
                                        DropdownMenuItem(
                                            text = { Text(label, color = MaterialTheme.colorScheme.onSurface) },
                                            onClick = {
                                                showBellMenu = false
                                                LibraryStore.setNotifPref(ch.id, k)
                                            }
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                        }
                    }

                    // Dynamic Tabs from browse response
                    if (tabs.isNotEmpty()) {
                        stickyHeader(key = "channel_tabs") {
                            ScrollableTabRow(
                                selectedTabIndex = selectedTabIndex.coerceIn(0, (tabs.size - 1).coerceAtLeast(0)),
                                containerColor = MaterialTheme.colorScheme.background,
                                contentColor = MaterialTheme.colorScheme.onBackground,
                                edgePadding = 12.dp
                            ) {
                                tabs.forEachIndexed { idx, tab ->
                                    Tab(
                                        selected = idx == selectedTabIndex,
                                        onClick = { channelViewModel.selectTab(idx) },
                                        text = {
                                            Text(
                                                text = tab.title,
                                                fontWeight = if (idx == selectedTabIndex) FontWeight.Bold else FontWeight.Medium,
                                                fontSize = 14.sp
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }

                    // Videos sort chips (Latest / Popular / Oldest)
                    if (sortChips.isNotEmpty()) {
                        item(key = "channel_sort_chips") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                sortChips.forEach { chip ->
                                    val selected = chip.label == selectedSortLabel
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(
                                                if (selected) MaterialTheme.colorScheme.onBackground
                                                else MaterialTheme.colorScheme.surfaceVariant
                                            )
                                            .clickable { channelViewModel.selectSortChip(chip) }
                                            .padding(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Text(
                                            text = chip.label,
                                            color = if (selected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onBackground,
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (isTabLoading) {
                        items(4) { ShimmerCompactVideoCard() }
                    } else if (currentTabTitle.equals("About", ignoreCase = true)) {
                        item(key = "channel_about") {
                            ChannelAboutSection(about = about)
                        }
                    } else if (currentTabTitle.equals("Shorts", ignoreCase = true)) {
                        if (shorts.isEmpty()) {
                            item(key = "channel_empty_shorts") {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(32.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "No Shorts yet",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontSize = 14.sp
                                    )
                                }
                            }
                        } else {
                            val rows = shorts.chunked(3)
                            itemsIndexed(rows, key = { idx, _ -> "csh_row_$idx" }) { _, rowItems ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 2.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    rowItems.forEach { short ->
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .aspectRatio(9f / 16f)
                                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                                .clickable {
                                                    val idx = shorts.indexOfFirst { it.id == short.id }.coerceAtLeast(0)
                                                    ShortsNavigationSeed.set(shorts, idx, channelId = ch.id, continuationToken = nextContinuation)
                                                    onOpenShorts(shorts, idx)
                                                }
                                        ) {
                                            AsyncImage(
                                                model = short.thumbnailUrl,
                                                contentDescription = short.title,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(52.dp)
                                                    .align(Alignment.BottomCenter)
                                                    .background(
                                                        androidx.compose.ui.graphics.Brush.verticalGradient(
                                                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f))
                                                        )
                                                    )
                                            )
                                            val metaText = short.viewCountText.ifBlank { short.title }
                                            if (metaText.isNotBlank()) {
                                                Text(
                                                    text = metaText,
                                                    color = Color.White,
                                                    fontSize = 11.5.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier
                                                        .align(Alignment.BottomStart)
                                                        .padding(horizontal = 6.dp, vertical = 6.dp)
                                                )
                                            }
                                        }
                                    }
                                    repeat(3 - rowItems.size) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    } else if (currentTabTitle.equals("Playlists", ignoreCase = true)) {
                        itemsIndexed(playlists, key = { idx, pl -> "cpl_${idx}_${pl.id}" }) { _, pl ->
                            ChannelPlaylistCard(
                                playlist = pl,
                                onClick = {
                                    openPlaylist = pl
                                    playlistLoading = true
                                    playlistVideos = emptyList()
                                    scope.launch {
                                        playlistVideos = YouTubeVideoExtractor.fetchPlaylistVideos(pl.id)
                                        playlistLoading = false
                                    }
                                }
                            )
                        }
                    } else if (currentTabTitle.equals("Community", ignoreCase = true) || currentTabTitle.equals("Posts", ignoreCase = true)) {
                        itemsIndexed(communityPosts, key = { idx, post -> "ccp_${idx}_${post.id}" }) { _, post ->
                            CommunityPostCard(post = post)
                        }
                    } else if (videos.isEmpty()) {
                        item(key = "channel_empty_tab") {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "No videos in $currentTabTitle yet",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    } else {
                        itemsIndexed(videos, key = { idx, v -> "cv_${idx}_${v.id}" }) { _, video ->
                            CompactVideoCard(
                                video = video,
                                onClick = { VideoPlayerManager.playVideo(context, video) }
                            )
                        }
                    }

                    if (isLoadingMore) {
                        item(key = "channel_footer") {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(color = YtPrimaryRed, strokeWidth = 2.5.dp, modifier = Modifier.size(22.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    openPlaylist?.let { pl ->
        ModalBottomSheet(
            onDismissRequest = { openPlaylist = null },
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 24.dp)
            ) {
                Text(pl.title, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                if (pl.videoCountText.isNotBlank()) {
                    Text(pl.videoCountText, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        enabled = playlistVideos.isNotEmpty(),
                        onClick = {
                            val first = playlistVideos.firstOrNull() ?: return@Button
                            VideoPlayerManager.playVideo(context, first)
                            playlistVideos.drop(1).forEach { VideoPlayerManager.addToQueue(it) }
                            openPlaylist = null
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onBackground),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, tint = MaterialTheme.colorScheme.background)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Play all", color = MaterialTheme.colorScheme.background, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        enabled = playlistVideos.isNotEmpty(),
                        onClick = {
                            val shuffled = playlistVideos.shuffled()
                            val first = shuffled.firstOrNull() ?: return@OutlinedButton
                            VideoPlayerManager.playVideo(context, first)
                            shuffled.drop(1).forEach { VideoPlayerManager.addToQueue(it) }
                            openPlaylist = null
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Shuffle, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Shuffle", fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                if (playlistLoading) {
                    Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = YtPrimaryRed)
                    }
                } else if (playlistVideos.isEmpty()) {
                    Text(
                        "No videos found in this playlist.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                        itemsIndexed(playlistVideos, key = { idx, v -> "cpv_${idx}_${v.id}" }) { _, v ->
                            CompactVideoCard(
                                video = v,
                                onClick = {
                                    VideoPlayerManager.playVideo(context, v)
                                    openPlaylist = null
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelPlaylistCard(playlist: PlaylistItem, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .width(148.dp)
                .height(84.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            if (playlist.thumbnailUrl.isNotBlank()) {
                AsyncImage(
                    model = playlist.thumbnailUrl,
                    contentDescription = playlist.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.Black.copy(alpha = 0.8f))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = playlist.videoCountText.ifBlank { "Playlist" },
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = playlist.title,
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (playlist.channelName.isNotBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = playlist.channelName,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun CommunityPostCard(post: CommunityPost) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChannelAvatarBadge(channelName = post.authorName, avatarUrl = post.authorThumbnailUrl, sizeDp = 32)
            Spacer(modifier = Modifier.width(10.dp))
            Column {
                Text(post.authorName, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                if (post.publishedText.isNotBlank()) {
                    Text(post.publishedText, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.5.sp)
                }
            }
        }
        if (post.contentText.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(post.contentText, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.5.sp, lineHeight = 19.sp)
        }
        if (post.imageUrl.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            AsyncImage(
                model = post.imageUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .clip(RoundedCornerShape(8.dp))
            )
        }
        if (post.likeCountText.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text("👍 ${post.likeCountText}", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
    }
}

@Composable
private fun ChannelAboutSection(about: ChannelAboutInfo) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (about.description.isNotBlank()) {
            Text("Description", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
            Text(about.description, fontSize = 13.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 19.sp)
        }
        if (about.links.isNotEmpty()) {
            Text("Links", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
            about.links.forEach { (title, url) ->
                Text(
                    text = "$title · $url",
                    color = Color(0xFF3EA6FF),
                    fontSize = 13.sp,
                    modifier = Modifier.clickable {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    }
                )
            }
        }
        if (about.joinedDateText.isNotBlank() || about.viewCountText.isNotBlank() || about.country.isNotBlank()) {
            Text("More info", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
            if (about.joinedDateText.isNotBlank()) {
                Text(about.joinedDateText, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (about.viewCountText.isNotBlank()) {
                Text(about.viewCountText, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (about.country.isNotBlank()) {
                Text(about.country, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
