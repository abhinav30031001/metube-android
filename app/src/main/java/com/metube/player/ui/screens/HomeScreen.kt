package com.metube.player.ui.screens

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.PlayCircleFilled
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.metube.player.data.local.ExtractorPrefs
import coil.compose.AsyncImage
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.network.FeedFilterPolicy
import com.metube.player.data.network.RecommendationRanker
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.VideoItem
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.components.ChannelAvatarBadge
import com.metube.player.ui.components.MeTubeLogo
import com.metube.player.ui.components.ChannelSheetDialog
import com.metube.player.ui.components.DeveloperOptionsDialog
import com.metube.player.ui.components.ShimmerVideoCard
import com.metube.player.ui.components.ShortShelfCard
import com.metube.player.ui.components.VideoCard
import com.metube.player.ui.theme.YtPrimaryRed
import com.metube.player.ui.viewmodel.HomeViewModel
import com.metube.player.ui.viewmodel.UiState

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    modifier: Modifier = Modifier,
    forcedCategory: String? = null,
    reselectTick: Int = 0,
    onOpenSearch: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenChannel: (String) -> Unit = {},
    onOpenShorts: (List<VideoItem>, Int) -> Unit = { _, _ -> },
    onOpenDownloads: () -> Unit = {},
    homeViewModel: HomeViewModel = viewModel()
) {
    val context = LocalContext.current
    val isWideScreen = LocalConfiguration.current.screenWidthDp >= 600
    val subscriptions by LibraryStore.subscriptions.collectAsState()
    val isIncognito by ExtractorPrefs.incognitoFlow.collectAsState()
    val watchHistory by LibraryStore.history.collectAsState()
    val watchProgressMap by LibraryStore.watchProgress.collectAsState()
    val progressFracs = remember(watchProgressMap) {
        watchProgressMap.mapValues { (_, wp) ->
            if (wp.durationMs > 0L) (wp.positionMs.toFloat() / wp.durationMs.toFloat()).coerceIn(0f, 1f) else 0f
        }
    }
    var hideWatched by remember { mutableStateOf(ExtractorPrefs.isHideWatchedHome()) }
    val homeLifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(homeLifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                hideWatched = ExtractorPrefs.isHideWatchedHome()
            }
        }
        homeLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { homeLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val chips by homeViewModel.chips.collectAsState()
    val selectedCategory by homeViewModel.selectedCategory.collectAsState()
    val continueWatching = remember(selectedCategory, watchHistory, progressFracs) {
        if (selectedCategory == "All") RecommendationRanker.pickContinueWatching(watchHistory, watchProgressMap, limit = 8)
        else emptyList()
    }
    val uiState by homeViewModel.uiState.collectAsState()
    val shorts by homeViewModel.shorts.collectAsState()
    val isRefreshing by homeViewModel.isRefreshing.collectAsState()
    val nextContinuation by homeViewModel.nextContinuation.collectAsState()
    val isLoadingMore by homeViewModel.isLoadingMore.collectAsState()
    val loadMoreError by homeViewModel.loadMoreError.collectAsState()
    val lastEmptyToken by homeViewModel.lastEmptyToken.collectAsState()

    val listState = rememberSaveable(forcedCategory ?: selectedCategory, saver = LazyListState.Saver) {
        LazyListState()
    }
    val gridState = rememberSaveable(forcedCategory ?: selectedCategory, saver = LazyGridState.Saver) {
        LazyGridState()
    }
    var logoTapCount by remember { mutableStateOf(0) }
    LaunchedEffect(logoTapCount) {
        if (logoTapCount > 0) {
            kotlinx.coroutines.delay(2000L)
            logoTapCount = 0
        }
    }
    var showDevOptions by remember { mutableStateOf(false) }
    var openChannel by remember { mutableStateOf<ChannelItem?>(null) }
    var pullProgress by remember { mutableStateOf(0f) }
    var headerVisible by remember { mutableStateOf(true) }

    LaunchedEffect(forcedCategory) {
        if (forcedCategory != null && selectedCategory != forcedCategory) {
            homeViewModel.selectCategory(forcedCategory)
        }
    }

    LaunchedEffect(reselectTick) {
        if (reselectTick > 0) {
            if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
                listState.animateScrollToItem(0)
            } else {
                homeViewModel.loadFeed(selectedCategory, forceRefresh = true)
            }
        }
    }

    val videos = (uiState as? UiState.Content)?.data.orEmpty()
    val lastVisibleHome by remember(isWideScreen) {
        derivedStateOf {
            if (isWideScreen) gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            else listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        }
    }
    LaunchedEffect(lastVisibleHome, videos.size, nextContinuation, isLoadingMore, isRefreshing, lastEmptyToken, loadMoreError) {
        val tok = nextContinuation
        if (tok != null && tok != lastEmptyToken && loadMoreError == null &&
            !isLoadingMore && !isRefreshing && videos.isNotEmpty() && lastVisibleHome >= videos.size - 3
        ) {
            homeViewModel.loadMore()
        }
    }

    val pullRefreshConn = remember(selectedCategory) {
        var overscroll = 0f
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.Drag) {
                    if (available.y < -14f) headerVisible = false
                    else if (available.y > 14f) headerVisible = true
                }
                return Offset.Zero
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                val atTop = if (isWideScreen) {
                    gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset == 0
                } else {
                    listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
                }
                if (source == NestedScrollSource.Drag && available.y > 0f && atTop) {
                    overscroll += available.y
                    pullProgress = (overscroll / 220f).coerceIn(0f, 1f)
                    if (overscroll > 220f && !isRefreshing) {
                        overscroll = 0f
                        pullProgress = 0f
                        homeViewModel.loadFeed(selectedCategory, forceRefresh = true)
                    }
                } else {
                    overscroll = 0f
                    pullProgress = 0f
                }
                return Offset.Zero
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val isAtTop by remember(isWideScreen) {
            derivedStateOf {
                if (isWideScreen) gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset < 40
                else listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset < 40
            }
        }
        AnimatedVisibility(
            visible = headerVisible || isAtTop,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
        Column(modifier = Modifier.fillMaxWidth()) {
        // YouTube-style Top Header: Logo left, Search right
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 16.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .combinedClickable(
                        onClick = {
                            if (!ExtractorPrefs.isDevOptionsUnlocked()) {
                                logoTapCount++
                                val left = 7 - logoTapCount
                                if (left <= 0) {
                                    ExtractorPrefs.setDevOptionsUnlocked(true)
                                    logoTapCount = 0
                                    Toast.makeText(context, "Developer Options unlocked! Long-press logo to open.", Toast.LENGTH_LONG).show()
                                    showDevOptions = true
                                } else if (left <= 5) {
                                    Toast.makeText(context, "$left steps away from Developer Options", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        onLongClick = {
                            if (ExtractorPrefs.isDevOptionsUnlocked()) {
                                showDevOptions = true
                            }
                        }
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MeTubeLogo(title = "MeTube")
                if (isIncognito) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Incognito",
                        color = MaterialTheme.colorScheme.onBackground,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            IconButton(onClick = onOpenSearch) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = "Search",
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }

        }

        // Sticky Horizontal Chip Row (Explore icon + All + dynamic chips)
        if (selectedCategory != "Subscriptions") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Explore icon chip -> loads Trending
                val exploreSelected = selectedCategory == "Trending"
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (exploreSelected) MaterialTheme.colorScheme.onBackground
                            else MaterialTheme.colorScheme.surfaceVariant
                        )
                        .clickable { homeViewModel.selectCategory("Trending") }
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Explore,
                            contentDescription = "Explore",
                            tint = if (exploreSelected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Explore",
                            color = if (exploreSelected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onBackground,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // Hide-watched toggle chip
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (hideWatched) MaterialTheme.colorScheme.onBackground
                            else MaterialTheme.colorScheme.surfaceVariant
                        )
                        .clickable {
                            hideWatched = !hideWatched
                            ExtractorPrefs.setHideWatchedHome(hideWatched)
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = if (hideWatched) "Unwatched" else "Hide watched",
                        color = if (hideWatched) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onBackground,
                        fontSize = 13.sp,
                        fontWeight = if (hideWatched) FontWeight.SemiBold else FontWeight.Medium
                    )
                }

                chips.filterNot { it.label.equals("Trending", ignoreCase = true) }.forEach { chip ->
                    val selected = chip.label == selectedCategory
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (selected) MaterialTheme.colorScheme.onBackground
                                else MaterialTheme.colorScheme.surfaceVariant
                            )
                            .clickable { homeViewModel.selectCategory(chip.label) }
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = chip.label,
                            color = if (selected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onBackground,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                        )
                    }
                }
            }
        } else if (subscriptions.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                subscriptions.forEach { ch ->
                    Column(
                        modifier = Modifier
                            .width(62.dp)
                            .clickable { onOpenChannel(ch.id.ifBlank { ch.name }) },
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        ChannelAvatarBadge(
                            channelName = ch.name,
                            avatarUrl = ch.thumbnailUrl,
                            sizeDp = 46
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = ch.name,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        }
        }

        AnimatedVisibility(visible = isRefreshing || pullProgress > 0.15f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 3.dp
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(
                            color = YtPrimaryRed,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp)
                        )
                    } else {
                        CircularProgressIndicator(
                            progress = { pullProgress },
                            color = YtPrimaryRed,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp)
                        )
                    }
                }
            }
        }

        when (val st = uiState) {
            is UiState.Loading -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 120.dp)
                ) {
                    items(4) {
                        ShimmerVideoCard()
                    }
                }
            }
            is UiState.Empty -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                        Text(st.message, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                        if (!(selectedCategory == "Subscriptions" && subscriptions.isEmpty())) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Button(
                                onClick = { homeViewModel.loadFeed(selectedCategory, forceRefresh = true) },
                                colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Retry", color = Color.White, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
            is UiState.Error -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                        Text(st.message, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { homeViewModel.loadFeed(selectedCategory, forceRefresh = true) },
                                colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Retry", color = Color.White, fontWeight = FontWeight.Bold)
                            }
                            OutlinedButton(onClick = onOpenDownloads) {
                                Text("Go to Downloads", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
            is UiState.Content -> {
                val showShortsShelf = shorts.isNotEmpty() && selectedCategory != "Subscriptions"
                val (topVideos, remainingVideos) = remember(st.data, showShortsShelf, hideWatched, watchHistory, watchProgressMap) {
                    val watchedSet = watchHistory.map { it.id }.toSet()
                    val filtered = FeedFilterPolicy.filterUnwatchedHome(
                        st.data.distinctBy { it.id },
                        hideWatched = hideWatched,
                        watchedIds = watchedSet,
                        watchProgress = progressFracs
                    ).ifEmpty { st.data.distinctBy { it.id } }
                    val splitIndex = if (showShortsShelf) minOf(3, filtered.size) else filtered.size
                    filtered.take(splitIndex) to filtered.drop(splitIndex)
                }

                if (isWideScreen) {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Adaptive(minSize = 320.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(pullRefreshConn),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 120.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        gridItemsIndexed(topVideos, key = { idx, v -> "top_${idx}_${v.id}" }, contentType = { _, _ -> "video" }) { _, video ->
                            LaunchedEffect(video.id) { homeViewModel.recordViewportImpression(video.id) }
                            VideoCard(
                                video = video,
                                onClick = { homeViewModel.recordCardClick(video); VideoPlayerManager.playVideo(context, video) },
                                onChannelClick = { onOpenChannel(video.channelId.ifBlank { video.channelName }) },
                                onNotInterested = { homeViewModel.markNotInterested(video) },
                                onDontRecommendChannel = { homeViewModel.dontRecommendChannel(video) }
                            )
                        }
                        if (showShortsShelf) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "home_shorts_shelf_wide") {
                                ShortsShelfSection(
                                    shorts = shorts,
                                    onShortClick = { short ->
                                        val idx = shorts.indexOfFirst { it.id == short.id }.coerceAtLeast(0)
                                        onOpenShorts(shorts, idx)
                                    }
                                )
                            }
                        }
                        gridItemsIndexed(remainingVideos, key = { idx, v -> "rem_${idx}_${v.id}" }, contentType = { _, _ -> "video" }) { _, video ->
                            LaunchedEffect(video.id) { homeViewModel.recordViewportImpression(video.id) }
                            VideoCard(
                                video = video,
                                onClick = { homeViewModel.recordCardClick(video); VideoPlayerManager.playVideo(context, video) },
                                onChannelClick = { onOpenChannel(video.channelId.ifBlank { video.channelName }) },
                                onNotInterested = { homeViewModel.markNotInterested(video) },
                                onDontRecommendChannel = { homeViewModel.dontRecommendChannel(video) }
                            )
                        }
                        if (isLoadingMore) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "home_grid_loading_more") {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(color = YtPrimaryRed, strokeWidth = 2.5.dp, modifier = Modifier.size(24.dp))
                                }
                            }
                        } else if (loadMoreError != null) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "home_grid_load_more_error") {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(loadMoreError ?: "Could not load more", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                                    Spacer(modifier = Modifier.width(10.dp))
                                    TextButton(onClick = { homeViewModel.loadMore() }) {
                                        Text("Retry", color = YtPrimaryRed, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                } else LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(pullRefreshConn),
                    contentPadding = PaddingValues(bottom = 120.dp)
                ) {
                    if (continueWatching.isNotEmpty()) {
                        item(key = "home_continue_watching") {
                            Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 8.dp)) {
                                Text(
                                    text = "Continue watching",
                                    color = MaterialTheme.colorScheme.onBackground,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                                )
                                LazyRow(
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    items(continueWatching, key = { "hcw_${it.id}" }) { cw ->
                                        val prog = (progressFracs[cw.id] ?: 0f).coerceIn(0f, 1f)
                                        Column(
                                            modifier = Modifier
                                                .width(156.dp)
                                                .clickable { VideoPlayerManager.playVideo(context, cw) }
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .aspectRatio(16f / 9f)
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                            ) {
                                                AsyncImage(
                                                    model = cw.thumbnailUrl,
                                                    contentDescription = cw.title,
                                                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                                LinearProgressIndicator(
                                                    progress = { prog },
                                                    color = YtPrimaryRed,
                                                    trackColor = Color.Black.copy(alpha = 0.35f),
                                                    modifier = Modifier.fillMaxWidth().height(3.dp).align(Alignment.BottomCenter)
                                                )
                                            }
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Text(
                                                text = cw.title,
                                                color = MaterialTheme.colorScheme.onBackground,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    itemsIndexed(topVideos, key = { idx, v -> "top_${idx}_${v.id}" }, contentType = { _, _ -> "video" }) { _, video ->
                        LaunchedEffect(video.id) { homeViewModel.recordViewportImpression(video.id) }
                        VideoCard(
                            video = video,
                            onClick = { homeViewModel.recordCardClick(video); VideoPlayerManager.playVideo(context, video) },
                            onChannelClick = { onOpenChannel(video.channelId.ifBlank { video.channelName }) },
                            onNotInterested = { homeViewModel.markNotInterested(video) },
                            onDontRecommendChannel = { homeViewModel.dontRecommendChannel(video) }
                        )
                    }

                    if (showShortsShelf) {
                        item(key = "home_shorts_shelf") {
                            ShortsShelfSection(
                                shorts = shorts,
                                onShortClick = { short -> val idx = shorts.indexOfFirst { it.id == short.id }.coerceAtLeast(0); onOpenShorts(shorts, idx) }
                            )
                        }
                    }

                    itemsIndexed(remainingVideos, key = { idx, v -> "rem_${idx}_${v.id}" }, contentType = { _, _ -> "video" }) { _, video ->
                        LaunchedEffect(video.id) { homeViewModel.recordViewportImpression(video.id) }
                        VideoCard(
                            video = video,
                            onClick = { homeViewModel.recordCardClick(video); VideoPlayerManager.playVideo(context, video) },
                            onChannelClick = { onOpenChannel(video.channelId.ifBlank { video.channelName }) },
                            onNotInterested = { homeViewModel.markNotInterested(video) },
                            onDontRecommendChannel = { homeViewModel.dontRecommendChannel(video) }
                        )
                    }

                    if (nextContinuation != null && (isLoadingMore || loadMoreError != null)) {
                        item(key = "home_footer") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                when {
                                    isLoadingMore -> CircularProgressIndicator(
                                        color = YtPrimaryRed,
                                        strokeWidth = 2.5.dp,
                                        modifier = Modifier.size(24.dp)
                                    )
                                    loadMoreError != null -> TextButton(onClick = { homeViewModel.loadMore() }) {
                                        Text(
                                            text = "$loadMoreError · Tap to retry",
                                            color = YtPrimaryRed,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDevOptions) {
        DeveloperOptionsDialog(onDismiss = { showDevOptions = false })
    }

    openChannel?.let { ch ->
        ChannelSheetDialog(channel = ch, onDismiss = { openChannel = null })
    }
}

@Composable
private fun ShortsShelfSection(
    shorts: List<VideoItem>,
    onShortClick: (VideoItem) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 18.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(YtPrimaryRed),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.PlayCircleFilled,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(16.dp)
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Shorts",
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(shorts, key = { idx, s -> "sh_${idx}_${s.id}" }) { _, short ->
                ShortShelfCard(
                    video = short,
                    onClick = { onShortClick(short) }
                )
            }
        }
    }
}
