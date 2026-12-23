package com.metube.player.ui.screens

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.PlaylistItem
import com.metube.player.data.model.SearchResultItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.RecommendationRanker
import com.metube.player.data.network.SearchDuration
import com.metube.player.data.network.SearchFeature
import com.metube.player.data.network.SearchFiltersState
import com.metube.player.data.network.SearchResultType
import com.metube.player.data.network.SearchSortBy
import com.metube.player.data.network.SearchUploadDate
import com.metube.player.data.network.YouTubeVideoExtractor
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.components.ChannelAvatarBadge
import com.metube.player.ui.components.CompactVideoCard
import com.metube.player.ui.components.ShimmerVideoCard
import com.metube.player.ui.components.ShortShelfCard
import com.metube.player.ui.components.VideoCard
import com.metube.player.ui.theme.YtPrimaryRed
import com.metube.player.ui.viewmodel.SearchViewModel
import com.metube.player.ui.viewmodel.UiState
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SearchScreen(
    onBack: (() -> Unit)? = null,
    onOpenChannel: (String) -> Unit = {},
    onOpenShorts: (List<VideoItem>, Int) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    searchViewModel: SearchViewModel = viewModel()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val searchFocusRequester = remember { FocusRequester() }
    val searchHistory by LibraryStore.searchHistory.collectAsState()
    val watchHistory by LibraryStore.history.collectAsState()
    val watchProgressMap by LibraryStore.watchProgress.collectAsState()
    val subscriptions by LibraryStore.subscriptions.collectAsState()

    val queryField by searchViewModel.queryField.collectAsState()
    val query = queryField.text
    val suggestions by searchViewModel.suggestions.collectAsState()
    val uiState by searchViewModel.uiState.collectAsState()
    val hasSearched by searchViewModel.hasSearched.collectAsState()
    val showSuggestions by searchViewModel.showSuggestions.collectAsState()
    val filters by searchViewModel.filters.collectAsState()
    val incognitoSearch by searchViewModel.incognitoSearch.collectAsState()
    val nextContinuation by searchViewModel.nextContinuation.collectAsState()
    val isLoadingMore by searchViewModel.isLoadingMore.collectAsState()
    val loadMoreError by searchViewModel.loadMoreError.collectAsState()
    val lastEmptyToken by searchViewModel.lastEmptyToken.collectAsState()
    val spellcheckCorrection by searchViewModel.spellcheckCorrection.collectAsState()

    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    var showFilterSheet by remember { mutableStateOf(false) }

    var openPlaylist by remember { mutableStateOf<PlaylistItem?>(null) }
    var playlistVideos by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    var playlistLoading by remember { mutableStateOf(false) }

    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                searchViewModel.runSearch(spoken)
            }
        }
    }

    val results = (uiState as? UiState.Content)?.data.orEmpty()

    BackHandler(enabled = showSuggestions && results.isNotEmpty()) {
        searchViewModel.setShowSuggestions(false)
        keyboard?.hide()
        focusManager.clearFocus()
    }

    LaunchedEffect(Unit) {
        if (results.isEmpty()) {
            runCatching { searchFocusRequester.requestFocus() }
        }
    }

    val lastVisibleSearch by remember {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
    }
    LaunchedEffect(lastVisibleSearch, results.size, nextContinuation, isLoadingMore, uiState, lastEmptyToken, loadMoreError) {
        val tok = nextContinuation
        if (tok != null && tok != lastEmptyToken && loadMoreError == null &&
            !isLoadingMore && uiState !is UiState.Loading && results.isNotEmpty() && lastVisibleSearch >= results.size - 4
        ) {
            searchViewModel.loadMore()
        }
    }

    val matchingHistory = remember(query, searchHistory) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) searchHistory
        else searchHistory.filter { it.contains(trimmed, ignoreCase = true) }
    }
    val dedupedLiveSuggestions = remember(suggestions, matchingHistory) {
        val histSet = matchingHistory.map { it.lowercase() }.toSet()
        suggestions.filterNot { it.lowercase() in histSet }
    }

    fun submitSearch(q: String) {
        keyboard?.hide()
        focusManager.clearFocus()
        searchViewModel.runSearch(q)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Top Search Bar: Back, Field + Clear, Mic, Incognito, Filter
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = if (onBack != null) 2.dp else 10.dp, end = 4.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (onBack != null) {
                IconButton(onClick = {
                    keyboard?.hide()
                    focusManager.clearFocus()
                    onBack()
                }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(start = 14.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(
                            text = if (incognitoSearch) "Incognito search" else "Search YouTube",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = queryField,
                        onValueChange = { searchViewModel.onQueryChange(it) },
                        singleLine = true,
                        textStyle = TextStyle(color = MaterialTheme.colorScheme.onBackground, fontSize = 15.sp),
                        cursorBrush = SolidColor(YtPrimaryRed),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { submitSearch(query) }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(searchFocusRequester)
                            .onFocusChanged { if (it.isFocused) searchViewModel.setShowSuggestions(true) }
                    )
                }
                if (query.isNotEmpty()) {
                    IconButton(
                        onClick = { searchViewModel.clearQuery() },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Clear",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
            IconButton(
                onClick = {
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to search")
                    }
                    try {
                        voiceLauncher.launch(intent)
                    } catch (_: Throwable) {
                        Toast.makeText(context, "Voice search unavailable on this device", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.size(38.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Mic,
                    contentDescription = "Voice search",
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(20.dp)
                )
            }
            IconButton(
                onClick = { searchViewModel.toggleIncognito() },
                modifier = Modifier.size(38.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.VisibilityOff,
                    contentDescription = "Incognito search",
                    tint = if (incognitoSearch) YtPrimaryRed else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(19.dp)
                )
            }
            IconButton(
                onClick = { showFilterSheet = true },
                modifier = Modifier.size(38.dp)
            ) {
                Box {
                    Icon(
                        imageVector = Icons.Default.Tune,
                        contentDescription = "Search filters",
                        tint = if (!filters.isDefault) YtPrimaryRed else MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.size(20.dp)
                    )
                    if (!filters.isDefault) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(7.dp)
                                .clip(androidx.compose.foundation.shape.CircleShape)
                                .background(YtPrimaryRed)
                        )
                    }
                }
            }
        }

        // Active filters strip
        val activeLabels = filters.activeLabels()
        if (activeLabels.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                activeLabels.forEach { label ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.onBackground)
                            .clickable { showFilterSheet = true }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = label,
                            color = MaterialTheme.colorScheme.background,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { searchViewModel.applyFilters(SearchFiltersState()) }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = "Reset",
                        color = YtPrimaryRed,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        val continueWatching = remember(query, watchHistory, watchProgressMap) {
            if (query.isBlank()) RecommendationRanker.pickContinueWatching(watchHistory, watchProgressMap, limit = 6)
            else emptyList()
        }
        val showHistoryOrSuggestions = (showSuggestions && (matchingHistory.isNotEmpty() || dedupedLiveSuggestions.isNotEmpty() || continueWatching.isNotEmpty())) ||
            (!hasSearched && uiState !is UiState.Loading && query.isBlank() && (matchingHistory.isNotEmpty() || continueWatching.isNotEmpty()))

        if (showHistoryOrSuggestions) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 120.dp)
            ) {
                if (continueWatching.isNotEmpty() && query.isBlank()) {
                    item(key = "continue_watching_strip") {
                        Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 8.dp)) {
                            Text(
                                text = "Continue watching",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                            )
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(continueWatching, key = { "cw_${it.id}" }) { cwVideo ->
                                    Row(
                                        modifier = Modifier
                                            .widthIn(max = 220.dp)
                                            .clip(RoundedCornerShape(18.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant)
                                            .clickable {
                                                keyboard?.hide()
                                                focusManager.clearFocus()
                                                VideoPlayerManager.playVideo(context, cwVideo)
                                            }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.PlayArrow,
                                            contentDescription = null,
                                            tint = YtPrimaryRed,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            text = cwVideo.title,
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
                if (matchingHistory.isNotEmpty()) {
                    item(key = "history_header") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Recent searches",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Clear all",
                                color = YtPrimaryRed,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clickable { LibraryStore.clearSearchHistory() }
                            )
                        }
                    }
                    items(matchingHistory.distinctBy { it.lowercase() }, key = { "hist_${it.lowercase()}" }) { hist ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = { submitSearch(hist) },
                                    onLongClick = {
                                        LibraryStore.removeSearchQuery(hist)
                                        Toast.makeText(context, "Removed \"$hist\"", Toast.LENGTH_SHORT).show()
                                    }
                                )
                                .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.History,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(14.dp))
                            Text(
                                text = hist,
                                color = MaterialTheme.colorScheme.onBackground,
                                fontSize = 15.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = { searchViewModel.fillQuery(hist) },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.NorthWest,
                                    contentDescription = "Fill search",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(
                                onClick = { LibraryStore.removeSearchQuery(hist) },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Delete",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }

                items(dedupedLiveSuggestions.distinctBy { it.lowercase() }, key = { "sug_${it.lowercase()}" }) { sug ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { submitSearch(sug) }
                            .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Text(
                            text = sug,
                            color = MaterialTheme.colorScheme.onBackground,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = { searchViewModel.fillQuery(sug) },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.NorthWest,
                                contentDescription = "Fill search",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        } else {
            when (val st = uiState) {
                is UiState.Loading -> {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(4) { ShimmerVideoCard() }
                    }
                }
                is UiState.Empty -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = st.message,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(24.dp)
                        )
                    }
                }
                is UiState.Error -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                            Text(st.message, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                            Spacer(modifier = Modifier.height(10.dp))
                            Button(
                                onClick = { submitSearch(query) },
                                colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Retry", color = Color.White, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                is UiState.Content -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 120.dp)
                    ) {
                        spellcheckCorrection?.let { corrected ->
                            item(key = "spellcheck_banner") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { submitSearch(corrected) }
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Showing results for ",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontSize = 13.sp
                                    )
                                    Text(
                                        text = corrected,
                                        color = Color(0xFF3EA6FF),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                        items(st.data, key = { it.stableKey }) { item ->
                            when (item) {
                                is SearchResultItem.VideoResult -> {
                                    VideoCard(
                                        video = item.video,
                                        onClick = { VideoPlayerManager.playVideo(context, item.video) },
                                        onChannelClick = { onOpenChannel(item.video.channelId.ifBlank { item.video.channelName }) }
                                    )
                                }
                                is SearchResultItem.ChannelResult -> {
                                    val ch = item.channel
                                    val isSub = subscriptions.any { it.id == ch.id || it.name.equals(ch.name, true) }
                                    SearchChannelCard(
                                        channel = ch,
                                        isSubscribed = isSub,
                                        onClick = { onOpenChannel(ch.id) },
                                        onToggleSubscribe = { LibraryStore.toggleSubscription(ch) }
                                    )
                                }
                                is SearchResultItem.PlaylistResult -> {
                                    SearchPlaylistCard(
                                        playlist = item.playlist,
                                        onClick = {
                                            openPlaylist = item.playlist
                                            playlistLoading = true
                                            playlistVideos = emptyList()
                                            scope.launch {
                                                playlistVideos = YouTubeVideoExtractor.fetchPlaylistVideos(item.playlist.id)
                                                playlistLoading = false
                                            }
                                        }
                                    )
                                }
                                is SearchResultItem.ShortsShelfResult -> {
                                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                                        Text(
                                            text = "Shorts",
                                            color = MaterialTheme.colorScheme.onBackground,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                                        )
                                        LazyRow(
                                            contentPadding = PaddingValues(horizontal = 12.dp),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            itemsIndexed(item.shorts, key = { idx, s -> "ss_${idx}_${s.id}" }) { _, s ->
                                                ShortShelfCard(
                                                    video = s,
                                                    onClick = { val idx = item.shorts.indexOfFirst { it.id == s.id }.coerceAtLeast(0); onOpenShorts(item.shorts, idx) }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (nextContinuation != null && (isLoadingMore || loadMoreError != null)) {
                            item(key = "search_footer") {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (isLoadingMore) {
                                        CircularProgressIndicator(color = YtPrimaryRed, strokeWidth = 2.5.dp, modifier = Modifier.size(22.dp))
                                    } else {
                                        TextButton(onClick = { searchViewModel.loadMore() }) {
                                            Text("$loadMoreError · Tap to retry", color = YtPrimaryRed, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showFilterSheet) {
        SearchFilterBottomSheet(
            current = filters,
            onDismiss = { showFilterSheet = false },
            onApply = { updated ->
                showFilterSheet = false
                searchViewModel.applyFilters(updated)
            }
        )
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
                Text(pl.title, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                if (pl.videoCountText.isNotBlank()) {
                    Text(pl.videoCountText, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                        Text("Shuffle", fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                if (playlistLoading) {
                    Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = YtPrimaryRed)
                    }
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                        itemsIndexed(playlistVideos, key = { idx, v -> "spv_${idx}_${v.id}" }) { _, v ->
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
private fun SearchChannelCard(
    channel: ChannelItem,
    isSubscribed: Boolean,
    onClick: () -> Unit,
    onToggleSubscribe: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ChannelAvatarBadge(channelName = channel.name, avatarUrl = channel.thumbnailUrl, sizeDp = 56)
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = channel.name,
                    color = MaterialTheme.colorScheme.onBackground,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (channel.verified) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = "Verified",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
            val meta = listOfNotNull(
                channel.handle.takeIf { it.isNotBlank() },
                channel.subscriberCountText.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.5.sp,
                    maxLines = 1
                )
            }
        }
        Button(
            onClick = onToggleSubscribe,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isSubscribed) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.onBackground,
                contentColor = if (isSubscribed) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.background
            ),
            shape = RoundedCornerShape(18.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Text(if (isSubscribed) "Subscribed" else "Subscribe", fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun SearchPlaylistCard(playlist: PlaylistItem, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .width(168.dp)
                .height(94.dp)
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
                    .background(Color.Black.copy(alpha = 0.82f))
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
        Spacer(modifier = Modifier.width(10.dp))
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
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${playlist.channelName} · Playlist",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchFilterBottomSheet(
    current: SearchFiltersState,
    onDismiss: () -> Unit,
    onApply: (SearchFiltersState) -> Unit
) {
    var draft by remember(current) { mutableStateOf(current) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Search filters", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    TextButton(onClick = { draft = SearchFiltersState() }) {
                        Text("Reset", color = YtPrimaryRed)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            }
            item {
                FilterChipGroup("Sort by", SearchSortBy.entries, draft.sortBy, { it.label }) {
                    draft = draft.copy(sortBy = it)
                }
            }
            item {
                FilterChipGroup("Type", SearchResultType.entries, draft.type, { it.label }) {
                    draft = draft.copy(type = it)
                }
            }
            item {
                FilterChipGroup("Upload date", SearchUploadDate.entries, draft.uploadDate, { it.label }) {
                    draft = draft.copy(uploadDate = it)
                }
            }
            item {
                FilterChipGroup("Duration", SearchDuration.entries, draft.duration, { it.label }) {
                    draft = draft.copy(duration = it)
                }
            }
            item {
                Text("Features", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SearchFeature.entries.forEach { f ->
                        val selected = draft.features.contains(f)
                        FilterChip(
                            selected = selected,
                            onClick = {
                                val next = if (selected) draft.features - f else draft.features + f
                                draft = draft.copy(features = next)
                            },
                            label = { Text(f.label, fontSize = 12.5.sp) }
                        )
                    }
                }
            }
            item {
                Button(
                    onClick = { onApply(draft) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onBackground),
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(22.dp)
                ) {
                    Text("Apply", color = MaterialTheme.colorScheme.background, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun <T> FilterChipGroup(
    title: String,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit
) {
    Column {
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            options.forEach { opt ->
                FilterChip(
                    selected = opt == selected,
                    onClick = { onSelect(opt) },
                    label = { Text(labelOf(opt), fontSize = 12.5.sp) }
                )
            }
        }
    }
}
