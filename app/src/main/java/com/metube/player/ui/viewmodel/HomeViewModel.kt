package com.metube.player.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metube.player.data.local.FeedDiskCache
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.FeedChip
import com.metube.player.data.model.HomeFeedResult
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.RecommendationRanker
import com.metube.player.data.network.YouTubeVideoExtractor
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class HomeViewModel : ViewModel() {

    private val fallbackChips = listOf(
        FeedChip("All"),
        FeedChip("Trending"),
        FeedChip("Technology"),
        FeedChip("Music"),
        FeedChip("Science"),
        FeedChip("Gaming"),
        FeedChip("Podcasts")
    )

    private val cache = LinkedHashMap<String, Pair<Long, HomeFeedResult>>()
    private val cacheTtlMs = 5L * 60L * 1000L

    private val _chips = MutableStateFlow(fallbackChips)
    val chips = _chips.asStateFlow()

    private val _selectedCategory = MutableStateFlow("All")
    val selectedCategory = _selectedCategory.asStateFlow()

    private val _uiState = MutableStateFlow<UiState<List<VideoItem>>>(UiState.Loading)
    val uiState = _uiState.asStateFlow()

    private val _shorts = MutableStateFlow<List<VideoItem>>(emptyList())
    val shorts = _shorts.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing = _isRefreshing.asStateFlow()

    private val _nextContinuation = MutableStateFlow<String?>(null)
    val nextContinuation = _nextContinuation.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore = _isLoadingMore.asStateFlow()

    private val _loadMoreError = MutableStateFlow<String?>(null)
    val loadMoreError = _loadMoreError.asStateFlow()

    private val _lastEmptyToken = MutableStateFlow<String?>(null)
    val lastEmptyToken = _lastEmptyToken.asStateFlow()

    private var feedGeneration = 0
    private var refreshSeedOffset = 0
    private var loadMorePageCount = 0
    private var lastLoadMoreAtMs = 0L
    private val notInterestedKeywords = HashMap<String, Int>()
    private val impressionCounts = HashMap<String, Int>()
    private val clickedTopicCounts = HashMap<String, Int>()
    private val seenViewportIds = HashSet<String>()

    fun recordViewportImpression(videoId: String) {
        if (videoId.isBlank() || _selectedCategory.value != "All") return
        if (seenViewportIds.size > 250) return
        if (seenViewportIds.add(videoId)) {
            impressionCounts[videoId] = ((impressionCounts[videoId] ?: 0) + 1).coerceAtMost(5)
        }
    }

    fun recordCardClick(video: VideoItem) {
        if (try { com.metube.player.data.local.ExtractorPrefs.isIncognitoEnabled() } catch (_: Throwable) { false }) return
        impressionCounts.remove(video.id)
        com.metube.player.data.local.LocalTasteProfileStore.recordWatchEvent(video)
        RecommendationRanker.extractNegativeKeywords(video).forEach { kw ->
            clickedTopicCounts[kw] = (clickedTopicCounts[kw] ?: 0) + 1
        }
    }

    init {
        loadFeed("All", forceRefresh = false)
    }

    fun selectCategory(category: String) {
        if (_selectedCategory.value == category && _uiState.value is UiState.Content) return
        _selectedCategory.value = category
        loadFeed(category, forceRefresh = false)
    }

    fun loadFeed(category: String = _selectedCategory.value, forceRefresh: Boolean = false) {
        val gen = ++feedGeneration
        seenViewportIds.clear()
        _isLoadingMore.value = false
        _loadMoreError.value = null
        _lastEmptyToken.value = null
        loadMorePageCount = 0

        if (forceRefresh && category == "All") {
            refreshSeedOffset++
            val currentTop = (_uiState.value as? UiState.Content)?.data?.take(12).orEmpty()
            currentTop.forEach { v ->
                impressionCounts[v.id] = ((impressionCounts[v.id] ?: 0) + 1).coerceAtMost(5)
            }
        }

        if (!forceRefresh && category != "Subscriptions") {
            val cached = synchronized(cache) {
                cache[category]?.takeIf { System.currentTimeMillis() - it.first <= cacheTtlMs }?.second
            }
            if (cached != null && cached.videos.isNotEmpty()) {
                val filtered = applyLocalRankingAndFilters(category, cached.videos)
                _uiState.value = UiState.Content(filtered)
                _shorts.value = filterShorts(cached.shorts)
                _nextContinuation.value = cached.continuationToken
                _isRefreshing.value = false
                return
            }
            val diskEntry = FeedDiskCache.get("home_${category.lowercase()}", HomeFeedResult::class.java)
            if (diskEntry != null && diskEntry.data.videos.isNotEmpty()) {
                val filtered = applyLocalRankingAndFilters(category, diskEntry.data.videos)
                _uiState.value = UiState.Content(filtered)
                _shorts.value = filterShorts(diskEntry.data.shorts)
                _nextContinuation.value = diskEntry.data.continuationToken ?: if (category == "All") "local_seed_1" else null
                if (diskEntry.isFresh || YouTubeVideoExtractor.isWebRateLimited()) {
                    _isRefreshing.value = false
                    return
                }
                // Stale-While-Revalidate: show cached content immediately & refresh silently below
            }
        }

        val hasExisting = _uiState.value is UiState.Content
        if (hasExisting) {
            _isRefreshing.value = true
        } else {
            _uiState.value = UiState.Loading
            _shorts.value = emptyList()
        }
        _nextContinuation.value = null

        val seedOffsetSnap = refreshSeedOffset
        viewModelScope.launch {
            val chipToken = _chips.value.firstOrNull { it.label == category }?.continuationToken
            val result = try {
                when {
                    category == "All" -> fetchPersonalizedAllFeed(seedOffsetSnap)
                    category == "Trending" -> {
                        val page = YouTubeVideoExtractor.fetchTrendingFeedPage()
                        HomeFeedResult(page.videos, continuationToken = page.continuationToken, errorMessage = page.errorMessage)
                    }
                    category == "Subscriptions" -> {
                        val list = YouTubeVideoExtractor.fetchSubscriptionsFeed(LibraryStore.subscriptions.value)
                        HomeFeedResult(list)
                    }
                    !chipToken.isNullOrBlank() -> YouTubeVideoExtractor.fetchHomeFeedPage(continuation = chipToken)
                    else -> {
                        val allCached = synchronized(cache) { cache["All"]?.second?.videos }.orEmpty()
                        val localMatches = if (allCached.isNotEmpty()) {
                            allCached.filter {
                                it.title.contains(category, ignoreCase = true) ||
                                    it.channelName.contains(category, ignoreCase = true)
                            }
                        } else emptyList()
                        if (localMatches.size >= 6) {
                            HomeFeedResult(localMatches)
                        } else {
                            val page = YouTubeVideoExtractor.searchVideosPage("$category latest")
                            val merged = (localMatches + page.videos).distinctBy { it.id }
                            HomeFeedResult(merged, continuationToken = page.continuationToken, errorMessage = if (merged.isEmpty()) page.errorMessage else null)
                        }
                    }
                }
            } catch (t: Throwable) {
                com.metube.player.data.network.DiagnosticLogger.log(
                    "home",
                    "LOAD_ERR",
                    "${t.javaClass.simpleName}: ${com.metube.player.data.network.DiagnosticSanitizer.sanitize(t.message)}"
                )
                HomeFeedResult(emptyList(), errorMessage = "Could not load feed (${t.javaClass.simpleName}) — check connection")
            }

            if (gen != feedGeneration) return@launch
            _isRefreshing.value = false

            if (category == "All") {
                val personalTopics = RecommendationRanker.extractTopicChips(
                    history = LibraryStore.history.value,
                    liked = LibraryStore.likedVideos.value,
                    searchHistory = LibraryStore.searchHistory.value,
                    watchLater = LibraryStore.watchLater.value,
                    historyTimestamps = LibraryStore.historyTimestamps.value,
                    watchProgress = LibraryStore.watchProgress.value,
                    limit = 3
                ).map { FeedChip(it) }
                val subChip = if (LibraryStore.subscriptions.value.isNotEmpty()) {
                    listOf(FeedChip("Subscriptions"))
                } else emptyList()
                val dynamic = result.chips.filterNot { it.label.equals("All", ignoreCase = true) }
                val combined = (listOf(FeedChip("All")) + subChip + personalTopics + dynamic)
                    .distinctBy { it.label.lowercase() }
                if (combined.size > 1) {
                    _chips.value = combined
                }
            }

            val list = applyLocalRankingAndFilters(category, result.videos.distinctBy { it.id })
            val filteredShorts = filterShorts(result.shorts)
            _shorts.value = filteredShorts
            val resolvedToken = result.continuationToken ?: if (category == "All" && list.isNotEmpty()) "local_seed_1" else null
            _nextContinuation.value = resolvedToken

            if (list.isNotEmpty()) {
                if (category != "Subscriptions") {
                    val snapshot = result.copy(videos = list, shorts = filteredShorts)
                    synchronized(cache) {
                        cache[category] = System.currentTimeMillis() to snapshot
                    }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { FeedDiskCache.put("home_${category.lowercase()}", snapshot) }
                }
                _uiState.value = UiState.Content(list)
            } else if (result.errorMessage != null) {
                _uiState.value = UiState.Error(result.errorMessage)
            } else if (category == "Subscriptions" && LibraryStore.subscriptions.value.isEmpty()) {
                _uiState.value = UiState.Empty("No subscriptions yet — subscribe to any channel to see its latest uploads here")
            } else {
                _uiState.value = UiState.Empty("No videos loaded")
            }
        }
    }

    private suspend fun fetchPersonalizedAllFeed(seedOffset: Int): HomeFeedResult = coroutineScope {
        val history = LibraryStore.history.value
        val liked = LibraryStore.likedVideos.value
        val subs = LibraryStore.subscriptions.value
        val searches = LibraryStore.searchHistory.value
        val watchLater = LibraryStore.watchLater.value
        val historyTs = LibraryStore.historyTimestamps.value
        val watchProgress = LibraryStore.watchProgress.value

        val hasPersonalSignals = history.isNotEmpty() || liked.isNotEmpty() ||
            subs.isNotEmpty() || searches.isNotEmpty() || watchLater.isNotEmpty()

        val baseHomeDeferred = async { YouTubeVideoExtractor.fetchHomeFeedPage() }

        if (!hasPersonalSignals) {
            return@coroutineScope baseHomeDeferred.await()
        }

        val anchorId = RecommendationRanker.pickAnchorVideoIds(
            history = history,
            liked = liked,
            watchProgress = watchProgress,
            maxAnchors = 1,
            offset = seedOffset
        ).firstOrNull()

        val seedQueries = RecommendationRanker.pickClusteredSeedQueries(
            history = history,
            liked = liked,
            subscriptions = subs,
            searchHistory = searches,
            watchLater = watchLater,
            historyTimestamps = historyTs,
            watchProgress = watchProgress,
            maxSeeds = 2,
            maxClusters = 3,
            seedOffset = seedOffset
        )

        val topSubs = RecommendationRanker.pickTopSubscribedChannels(subs, history, limit = 3)

        val anchorDeferred = async {
            if (anchorId != null) runCatching { YouTubeVideoExtractor.fetchRelatedVideos(anchorId) }.getOrDefault(emptyList())
            else emptyList()
        }
        val seedDeferred = async {
            if (seedQueries.isNotEmpty()) {
                seedQueries.map { sq ->
                    async { runCatching { YouTubeVideoExtractor.searchVideosPage(sq).videos.take(8) }.getOrDefault(emptyList()) }
                }.flatMap { it.await() }
            } else emptyList()
        }
        val rssDeferred = async {
            if (topSubs.isNotEmpty()) runCatching { YouTubeVideoExtractor.fetchSubscriptionsFeed(topSubs).take(6) }.getOrDefault(emptyList())
            else emptyList()
        }

        val baseHome = runCatching { baseHomeDeferred.await() }
            .getOrElse { HomeFeedResult(emptyList(), errorMessage = it.javaClass.simpleName) }
        val anchorVideos = anchorDeferred.await()
        val seedVideos = seedDeferred.await()
        val rssVideos = rssDeferred.await()

        var merged = (rssVideos + anchorVideos + seedVideos + baseHome.videos).distinctBy { it.id }
        if (merged.isEmpty()) {
            val fallback = runCatching { YouTubeVideoExtractor.searchVideosPage("trending") }.getOrNull()
            if (fallback != null && fallback.videos.isNotEmpty()) {
                merged = fallback.videos
            }
        }
        baseHome.copy(videos = merged)
    }

    fun loadMore() {
        val token = _nextContinuation.value ?: return
        if (_isLoadingMore.value || _isRefreshing.value) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastLoadMoreAtMs < 1_200L) return
        lastLoadMoreAtMs = nowMs
        val current = (_uiState.value as? UiState.Content)?.data ?: return
        val gen = feedGeneration
        val cat = _selectedCategory.value
        val pageIdx = ++loadMorePageCount
        _isLoadingMore.value = true
        _loadMoreError.value = null

        viewModelScope.launch {
            val chipToken = _chips.value.firstOrNull { it.label == cat }?.continuationToken
            val result = try {
                when {
                    token.startsWith("local_seed_") -> {
                        val seedQuery = RecommendationRanker.pickSeedQueries(
                            history = LibraryStore.history.value,
                            subscriptions = LibraryStore.subscriptions.value,
                            maxSeeds = 1,
                            liked = LibraryStore.likedVideos.value,
                            searchHistory = LibraryStore.searchHistory.value,
                            watchLater = LibraryStore.watchLater.value,
                            historyTimestamps = LibraryStore.historyTimestamps.value,
                            watchProgress = LibraryStore.watchProgress.value,
                            seedOffset = refreshSeedOffset + pageIdx
                        ).firstOrNull() ?: "trending"
                        val p = YouTubeVideoExtractor.searchVideosPage(seedQuery)
                        val nextTok = p.continuationToken ?: if (pageIdx < 10) "local_seed_${pageIdx + 1}" else null
                        HomeFeedResult(p.videos, continuationToken = nextTok, errorMessage = p.errorMessage)
                    }
                    cat == "All" || !chipToken.isNullOrBlank() -> YouTubeVideoExtractor.fetchHomeFeedPage(token)
                    cat == "Trending" -> {
                        val p = YouTubeVideoExtractor.fetchTrendingFeedPage(token)
                        HomeFeedResult(p.videos, continuationToken = p.continuationToken, errorMessage = p.errorMessage)
                    }
                    else -> {
                        val p = YouTubeVideoExtractor.searchVideosPage("$cat latest", continuation = token)
                        HomeFeedResult(p.videos, continuationToken = p.continuationToken, errorMessage = p.errorMessage)
                    }
                }
            } catch (_: Throwable) {
                null
            }
            if (gen != feedGeneration) return@launch
            if (result != null && result.videos.isNotEmpty()) {
                val extraClusterVideos = if (cat == "All" && pageIdx == 1) {
                    val secondAnchor = RecommendationRanker.pickAnchorVideoIds(
                        history = LibraryStore.history.value,
                        liked = LibraryStore.likedVideos.value,
                        watchProgress = LibraryStore.watchProgress.value,
                        maxAnchors = 1,
                        offset = refreshSeedOffset + 1
                    ).firstOrNull()
                    if (secondAnchor != null) {
                        runCatching { YouTubeVideoExtractor.fetchRelatedVideos(secondAnchor) }.getOrDefault(emptyList())
                    } else emptyList()
                } else emptyList()

                val filteredNew = applyLocalRankingAndFilters(cat, (extraClusterVideos + result.videos).distinctBy { it.id })
                val merged = (current + filteredNew).distinctBy { it.id }
                _uiState.value = UiState.Content(merged)
                _nextContinuation.value = result.continuationToken ?: if (cat == "All" && pageIdx < 10) "local_seed_${pageIdx + 1}" else null
                _lastEmptyToken.value = null
                if (cat != "Subscriptions") {
                    synchronized(cache) {
                        cache[cat] = System.currentTimeMillis() to result.copy(videos = merged, shorts = _shorts.value)
                    }
                }
            } else if (result != null && result.errorMessage != null) {
                _loadMoreError.value = result.errorMessage
            } else if (result != null) {
                _lastEmptyToken.value = token
                _nextContinuation.value = if (result.continuationToken == token) null else result.continuationToken
            } else {
                _loadMoreError.value = "Could not load more"
            }
            _isLoadingMore.value = false
        }
    }

    fun markNotInterested(video: VideoItem) {
        LibraryStore.markNotInterested(video.id)
        RecommendationRanker.extractNegativeKeywords(video).forEach { kw ->
            notInterestedKeywords[kw] = (notInterestedKeywords[kw] ?: 0) + 1
        }
        val current = (_uiState.value as? UiState.Content)?.data ?: return
        _uiState.value = UiState.Content(current.filterNot { it.id == video.id })
        _shorts.value = _shorts.value.filterNot { it.id == video.id }
    }

    fun dontRecommendChannel(video: VideoItem) {
        val key = video.channelId.takeIf { it.isNotBlank() } ?: video.channelName
        LibraryStore.blockChannel(key)
        if (video.channelName.isNotBlank() && video.channelId.isNotBlank()) {
            LibraryStore.blockChannel(video.channelName)
        }
        val current = (_uiState.value as? UiState.Content)?.data ?: return
        _uiState.value = UiState.Content(
            RecommendationRanker.filterHidden(
                current,
                LibraryStore.notInterestedIds.value,
                LibraryStore.blockedChannels.value,
                LibraryStore.dislikedIds.value
            )
        )
    }

    private fun applyLocalRankingAndFilters(category: String, videos: List<VideoItem>): List<VideoItem> {
        val notInterested = LibraryStore.notInterestedIds.value
        val blocked = LibraryStore.blockedChannels.value
        val disliked = LibraryStore.dislikedIds.value
        return if (category == "All") {
            RecommendationRanker.rankForYou(
                videos = videos,
                history = LibraryStore.history.value,
                liked = LibraryStore.likedVideos.value,
                subscriptions = LibraryStore.subscriptions.value,
                notInterestedIds = notInterested,
                blockedChannels = blocked,
                dislikedIds = disliked,
                searchHistory = LibraryStore.searchHistory.value,
                watchLater = LibraryStore.watchLater.value,
                historyTimestamps = LibraryStore.historyTimestamps.value,
                watchProgress = LibraryStore.watchProgress.value,
                notInterestedKeywords = notInterestedKeywords,
                impressionCounts = impressionCounts,
                clickedKeywords = clickedTopicCounts
            )
        } else {
            RecommendationRanker.filterHidden(videos, notInterested, blocked, disliked)
        }
    }

    private fun filterShorts(shorts: List<VideoItem>): List<VideoItem> =
        RecommendationRanker.filterHidden(
            shorts,
            LibraryStore.notInterestedIds.value,
            LibraryStore.blockedChannels.value,
            LibraryStore.dislikedIds.value
        ).distinctBy { it.id }
}
