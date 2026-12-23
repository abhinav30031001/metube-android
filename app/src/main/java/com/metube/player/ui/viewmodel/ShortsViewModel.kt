package com.metube.player.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.RecommendationRanker
import com.metube.player.data.network.YouTubeVideoExtractor
import com.metube.player.data.local.ShortsSeenStore
import com.metube.player.data.network.SearchDuration
import com.metube.player.data.network.SearchFilterParamsEncoder
import com.metube.player.data.network.SearchFiltersState
import com.metube.player.data.network.SearchUploadDate
import com.metube.player.data.network.ShortsFeedPlanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/**
 * Shared seed holder so tapping a Short in Home, Search, or Channel shelves
 * opens ShortsScreen at that exact list and index, even with launchSingleTop.
 */
object ShortsNavigationSeed {
    @Volatile var videos: List<VideoItem> = emptyList()
    @Volatile var startIndex: Int = 0
    @Volatile var channelId: String? = null
    @Volatile var continuationToken: String? = null
    private val _seedVersion = MutableStateFlow(0L)
    val seedVersion = _seedVersion.asStateFlow()

    fun set(
        list: List<VideoItem>,
        index: Int,
        channelId: String? = null,
        continuationToken: String? = null
    ) {
        videos = list
        startIndex = index.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        this.channelId = channelId
        this.continuationToken = continuationToken
        _seedVersion.value = _seedVersion.value + 1L
    }

    fun hasPendingSeed(): Boolean = videos.isNotEmpty()

    fun consume(): SeedPayload {
        val payload = SeedPayload(videos, startIndex, channelId, continuationToken)
        videos = emptyList()
        startIndex = 0
        channelId = null
        continuationToken = null
        return payload
    }

    data class SeedPayload(
        val videos: List<VideoItem>,
        val startIndex: Int,
        val channelId: String?,
        val continuationToken: String?
    )
}

class ShortsViewModel : ViewModel() {

    private companion object {
        const val STALE_AFTER_MS = 15L * 60L * 1000L
        const val SOURCE_TIMEOUT_MS = 4_500L
        const val CHANNEL_SHORTS_TAB = "EgZzaG9ydHPyBgQKAjoA"
        const val PREFETCH_AHEAD = 5
    }

    private val _uiState = MutableStateFlow<UiState<List<VideoItem>>>(UiState.Loading)
    val uiState = _uiState.asStateFlow()

    private val _initialPage = MutableStateFlow(0)
    val initialPage = _initialPage.asStateFlow()

    private val random = Random(System.nanoTime())

    private var sourceChannelId: String? = null
    private var nextContinuation: String? = null
    private val seedQueue = ArrayDeque<ShortsFeedPlanner.SeedSpec>()
    private val searchContinuations = ArrayDeque<Pair<String, String>>() // query to token
    private val usedTopics = mutableSetOf<String>()
    /** Every ID that has ever been placed into this feed session, so trimming never lets repeats back in. */
    private val feedIds = HashSet<String>()
    private var isLoadingMore = false
    private var retryLoadMoreAfterMs = 0L
    private var lastLoadedAtMs = 0L
    private var viewedMaxIndex = -1
    private var refreshJob: Job? = null
    private var currentShortStartedAtMs = 0L
    private var lastViewedShort: VideoItem? = null
    private val sessionChannelSignals = HashMap<String, Double>()
    private val sessionTopicSignals = HashMap<String, Double>()

    // ------------------------------------------------------------------ public API

    fun loadShorts(forceRefresh: Boolean = false) {
        if (ShortsNavigationSeed.hasPendingSeed()) {
            val seed = ShortsNavigationSeed.consume()
            sourceChannelId = seed.channelId
            nextContinuation = seed.continuationToken
            seedQueue.clear(); searchContinuations.clear(); usedTopics.clear()
            val list = seed.videos.distinctBy { it.id }
            feedIds.clear(); feedIds.addAll(list.map { it.id })
            viewedMaxIndex = -1
            lastLoadedAtMs = System.currentTimeMillis()
            _initialPage.value = seed.startIndex
            _uiState.value = UiState.Content(list)
            return
        }

        val current = (_uiState.value as? UiState.Content)?.data
        if (!forceRefresh && current != null) {
            val stale = System.currentTimeMillis() - lastLoadedAtMs > STALE_AFTER_MS
            if (!stale) {
                // Re-entering the tab: never start on something already watched.
                val remaining = current.drop(viewedMaxIndex + 1)
                if (remaining.size >= 3) {
                    viewedMaxIndex = -1
                    _initialPage.value = 0
                    if (remaining.size != current.size) _uiState.value = UiState.Content(remaining)
                    loadMoreIfNeeded(0)
                    return
                }
            }
        }
        refresh()
    }

    /** Called by the screen whenever a Short becomes the visible page. */
    fun dismissShort(videoId: String) {
        val current = (_uiState.value as? UiState.Content)?.data ?: return
        val updated = current.filterNot { it.id == videoId }
        if (updated.isNotEmpty()) _uiState.value = UiState.Content(updated)
    }

    fun dismissChannel(channelKey: String) {
        val current = (_uiState.value as? UiState.Content)?.data ?: return
        val updated = current.filterNot {
            it.channelId.equals(channelKey, ignoreCase = true) ||
                it.channelName.equals(channelKey, ignoreCase = true)
        }
        if (updated.isNotEmpty()) _uiState.value = UiState.Content(updated)
    }

    fun onShortViewed(index: Int, video: VideoItem) {
        val now = System.currentTimeMillis()
        val prev = lastViewedShort
        if (prev != null && prev.id != video.id && currentShortStartedAtMs > 0L) {
            val dwellMs = now - currentShortStartedAtMs
            val chKey = (prev.channelId.takeIf { it.isNotBlank() } ?: prev.channelName).trim().lowercase()
            val kws = ShortsFeedPlanner.extractTopicKeywords(prev.title)
            com.metube.player.data.local.LocalTasteProfileStore.recordShortsOutcome(prev, dwellMs, liked = false)
            if (dwellMs < 2_200L) {
                // Fast swipe-skip: penalize channel & topics for subsequent batches
                if (chKey.isNotBlank()) {
                    sessionChannelSignals[chKey] = ((sessionChannelSignals[chKey] ?: 0.0) - 3.5).coerceAtLeast(-12.0)
                }
                kws.forEach { kw ->
                    sessionTopicSignals[kw] = ((sessionTopicSignals[kw] ?: 0.0) - 1.5).coerceAtLeast(-8.0)
                }
            } else if (dwellMs >= 8_000L) {
                // Strong watch / completion: boost channel & topics and enqueue a related seed
                if (chKey.isNotBlank()) {
                    sessionChannelSignals[chKey] = ((sessionChannelSignals[chKey] ?: 0.0) + 4.0).coerceAtMost(15.0)
                }
                kws.forEach { kw ->
                    sessionTopicSignals[kw] = ((sessionTopicSignals[kw] ?: 0.0) + 2.0).coerceAtMost(10.0)
                }
                val topKw = kws.firstOrNull()
                if (topKw != null && seedQueue.size < 12) {
                    val q = "$topKw #shorts"
                    if (usedTopics.add(q)) {
                        seedQueue.addFirst(ShortsFeedPlanner.SeedSpec(q, ShortsFeedPlanner.UploadWindow.THIS_MONTH))
                    }
                }
            }
        }
        lastViewedShort = video
        currentShortStartedAtMs = now
        if (index > viewedMaxIndex) viewedMaxIndex = index
        ShortsSeenStore.markSeen(video.id)
    }

    fun onShortLiked(video: VideoItem) {
        com.metube.player.data.local.LocalTasteProfileStore.recordShortsOutcome(video, 10_000L, liked = true)
        val chKey = (video.channelId.takeIf { it.isNotBlank() } ?: video.channelName).trim().lowercase()
        if (chKey.isNotBlank()) {
            sessionChannelSignals[chKey] = ((sessionChannelSignals[chKey] ?: 0.0) + 5.0).coerceAtMost(15.0)
        }
        ShortsFeedPlanner.extractTopicKeywords(video.title).forEach { kw ->
            sessionTopicSignals[kw] = ((sessionTopicSignals[kw] ?: 0.0) + 2.5).coerceAtMost(10.0)
        }
    }

    fun loadMoreIfNeeded(currentIndex: Int) {
        val current = (_uiState.value as? UiState.Content)?.data ?: return
        if (currentIndex < current.size - PREFETCH_AHEAD) return
        if (isLoadingMore) return
        if (System.currentTimeMillis() < retryLoadMoreAfterMs) return
        isLoadingMore = true
        viewModelScope.launch {
            try {
                val gathered = LinkedHashMap<String, VideoItem>()
                var attempts = 0
                while (gathered.size < 6 && attempts < 3) {
                    attempts++
                    nextSourceBatch().forEach { v ->
                        if (v.id.length == 11 && v.id !in feedIds && !ShortsSeenStore.isSeen(v.id)) {
                            gathered.putIfAbsent(v.id, v)
                        }
                    }
                }
                if (gathered.isEmpty()) {
                    retryLoadMoreAfterMs = System.currentTimeMillis() + 15_000L
                    return@launch
                }
                // Re-read the latest list: it may have changed while we were fetching.
                val latest = (_uiState.value as? UiState.Content)?.data ?: return@launch
                val batch = finalizeBatch(gathered.values.toList(), tail = latest)
                feedIds.addAll(batch.map { it.id })
                _uiState.value = UiState.Content((latest + batch).distinctBy { it.id })
            } finally {
                isLoadingMore = false
            }
        }
    }

    // ------------------------------------------------------------------ refresh

    private fun refresh() {
        sourceChannelId = null
        nextContinuation = null
        seedQueue.clear(); searchContinuations.clear(); usedTopics.clear()
        feedIds.clear()
        viewedMaxIndex = -1
        retryLoadMoreAfterMs = 0L
        isLoadingMore = false
        refreshJob?.cancel()

        // Fast-path: surface unseen Shorts already cached from Home immediately (< 50ms)
        val cachedHomeShorts = runCatching {
            com.metube.player.data.local.FeedDiskCache.get(
                "home_all",
                com.metube.player.data.model.HomeFeedResult::class.java
            )?.data?.shorts.orEmpty()
        }.getOrDefault(emptyList())
            .filter { it.id.length == 11 && !ShortsSeenStore.isSeen(it.id) }
            .distinctBy { it.id }

        if (cachedHomeShorts.size >= 3) {
            val quickList = finalizeBatch(cachedHomeShorts, tail = emptyList())
            feedIds.addAll(quickList.map { it.id })
            _initialPage.value = 0
            _uiState.value = UiState.Content(quickList)
        } else {
            _uiState.value = UiState.Loading
        }

        refreshJob = viewModelScope.launch {
            val subs = LibraryStore.subscriptions.value
            val plan = ShortsFeedPlanner.buildSeedPlan(interestSeeds(), random, size = 9)
            val firstWave = plan.take(2)
            seedQueue.addAll(plan.drop(2))
            firstWave.forEach { usedTopics.add(it.query) }
            val channelPicks = subs.filter { it.id.isNotBlank() }.shuffled(random).take(1)

            var firstError: String? = null
            val lists: List<List<VideoItem>> = coroutineScope {
                val homeJob = async { fetchHomeShorts() }
                val searchJobs = firstWave.map { spec -> async { fetchSeed(spec) } }
                val channelJobs = channelPicks.map { ch -> async { fetchChannelShorts(ch.id) } }

                // Emit home Shorts immediately if nothing is showing yet so first playback starts fast
                val homeList = homeJob.await()
                if (_uiState.value !is UiState.Content && homeList.isNotEmpty()) {
                    val quickUnseen = homeList.filter { it.id.length == 11 && !ShortsSeenStore.isSeen(it.id) }
                        .ifEmpty { homeList.filter { it.id.length == 11 } }
                    val quick = finalizeBatch(quickUnseen, tail = emptyList())
                    if (quick.isNotEmpty()) {
                        feedIds.addAll(quick.map { it.id })
                        _initialPage.value = 0
                        _uiState.value = UiState.Content(quick)
                    }
                }

                val pages = searchJobs.map { it.await() }
                pages.forEach { pg ->
                    if (firstError == null) firstError = pg?.errorMessage
                }
                pages.mapNotNull { it?.videos } +
                    channelJobs.map { it.await() } +
                    listOf(homeList)
            }

            val existing = (_uiState.value as? UiState.Content)?.data.orEmpty()
            val interleaved = ShortsFeedPlanner.interleave(lists.map { it.shuffled(random) })
            val candidates = interleaved.filter { it.id.length == 11 && it.id !in feedIds }.distinctBy { it.id }
            val unseen = candidates.filterNot { ShortsSeenStore.isSeen(it.id) }
            val pool = if (existing.isNotEmpty() || unseen.size >= 6) unseen else {
                unseen + candidates.filter { ShortsSeenStore.isSeen(it.id) }
                    .sortedBy { ShortsSeenStore.seenAt(it.id) ?: 0L }
                    .take(12 - unseen.size)
            }
            val freshBatch = finalizeBatch(pool, tail = existing)
            feedIds.addAll(freshBatch.map { it.id })
            lastLoadedAtMs = System.currentTimeMillis()
            val combined = (existing + freshBatch).distinctBy { it.id }
            if (combined.isNotEmpty()) {
                if (existing.isEmpty()) _initialPage.value = 0
                _uiState.value = UiState.Content(combined)
            } else {
                _uiState.value = UiState.Error(firstError ?: "Could not load Shorts — check connection")
            }
        }
    }

    // ------------------------------------------------------------------ sources

    private fun interestSeeds(): List<String> = RecommendationRanker.pickClusteredSeedQueries(
        history = LibraryStore.history.value,
        liked = LibraryStore.likedVideos.value,
        subscriptions = LibraryStore.subscriptions.value,
        searchHistory = LibraryStore.searchHistory.value,
        watchLater = LibraryStore.watchLater.value,
        historyTimestamps = LibraryStore.historyTimestamps.value,
        watchProgress = LibraryStore.watchProgress.value,
        maxSeeds = 8,
        maxClusters = 3,
        seedOffset = random.nextInt(1000)
    )

    private fun filterFor(window: ShortsFeedPlanner.UploadWindow): String? = when (window) {
        ShortsFeedPlanner.UploadWindow.ANY -> null
        ShortsFeedPlanner.UploadWindow.THIS_WEEK -> SearchFilterParamsEncoder.encode(
            SearchFiltersState(uploadDate = SearchUploadDate.THIS_WEEK, duration = SearchDuration.SHORT)
        )
        ShortsFeedPlanner.UploadWindow.THIS_MONTH -> SearchFilterParamsEncoder.encode(
            SearchFiltersState(uploadDate = SearchUploadDate.THIS_MONTH, duration = SearchDuration.SHORT)
        )
    }

    /** One search seed -> a page of Shorts. Falls back to an unfiltered search if the filter finds nothing. */
    private suspend fun fetchSeed(spec: ShortsFeedPlanner.SeedSpec): com.metube.player.data.network.FeedPage? {
        val params = filterFor(spec.uploadWindow)
        var page = guarded {
            YouTubeVideoExtractor.fetchShortsFeedPage(
                seedQuery = spec.query, filterParams = params, useHomeFallback = false
            )
        }
        if (page?.videos.isNullOrEmpty() && params != null) {
            page = guarded {
                YouTubeVideoExtractor.fetchShortsFeedPage(seedQuery = spec.query, useHomeFallback = false)
            }
        }
        page?.continuationToken?.let { searchContinuations.addLast(spec.query to it) }
        return page
    }

    private suspend fun fetchChannelShorts(channelId: String): List<VideoItem> =
        guarded {
            YouTubeVideoExtractor.fetchChannelPage(channelId, params = CHANNEL_SHORTS_TAB).shorts
                .map { it.copy(isShort = true) }
        }.orEmpty()

    private suspend fun fetchHomeShorts(): List<VideoItem> =
        guarded { YouTubeVideoExtractor.fetchHomeFeedPage().shorts.map { it.copy(isShort = true) } }.orEmpty()

    private suspend fun <T> guarded(block: suspend () -> T): T? = try {
        withTimeoutOrNull(SOURCE_TIMEOUT_MS) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /**
     * Next batch of candidates for infinite scroll. Mixes new seeds (variety) with continuations
     * (depth) and refills the seed plan forever with new exploration topics.
     */
    private suspend fun nextSourceBatch(): List<VideoItem> {
        // Seeded flows (channel / shelf) first drain their own continuation.
        val tok = nextContinuation
        if (tok != null) {
            val chId = sourceChannelId
            if (chId != null) {
                val res = guarded { YouTubeVideoExtractor.fetchChannelPage(chId, continuation = tok) }
                nextContinuation = res?.continuationToken?.takeIf { it != tok }
                if (res != null && res.shorts.isNotEmpty()) return res.shorts.map { it.copy(isShort = true) }
            } else {
                val page = guarded { YouTubeVideoExtractor.fetchShortsFeedPage(continuation = tok) }
                nextContinuation = page?.continuationToken?.takeIf { it != tok }
                if (page != null && page.videos.isNotEmpty()) return page.videos
            }
        }
        val useContinuation = searchContinuations.isNotEmpty() && random.nextInt(100) < 40
        if (useContinuation) {
            val (q, t) = searchContinuations.removeFirst()
            val page = guarded { YouTubeVideoExtractor.fetchShortsFeedPage(continuation = t, seedQuery = q) }
            page?.continuationToken?.takeIf { it != t }?.let { searchContinuations.addLast(q to it) }
            if (page != null && page.videos.isNotEmpty()) return page.videos
        }
        if (seedQueue.isEmpty()) {
            val plan = ShortsFeedPlanner.buildSeedPlan(interestSeeds(), random, size = 8, avoid = usedTopics)
            seedQueue.addAll(plan)
            if (usedTopics.size > 40) usedTopics.clear()
        }
        val spec = seedQueue.removeFirstOrNull() ?: return emptyList()
        usedTopics.add(spec.query)
        return fetchSeed(spec)?.videos.orEmpty()
    }

    // ------------------------------------------------------------------ ranking

    /** Dedicated Shorts rank -> controlled jitter -> channel spacing. */
    private fun finalizeBatch(videos: List<VideoItem>, tail: List<VideoItem>): List<VideoItem> {
        if (videos.isEmpty()) return emptyList()
        val subs = LibraryStore.subscriptions.value
        val subIds = subs.mapNotNull { it.id.takeIf { id -> id.isNotBlank() }?.lowercase() }.toSet()
        val subNames = subs.map { it.name.trim().lowercase() }.toSet()
        val likedIds = LibraryStore.likedVideos.value.map { it.id }.toSet()
        val histCounts = HashMap<String, Int>()
        LibraryStore.history.value.take(60).forEach { hv ->
            val k = (hv.channelId.takeIf { it.isNotBlank() } ?: hv.channelName).trim().lowercase()
            if (k.isNotBlank()) histCounts[k] = (histCounts[k] ?: 0) + 1
        }
        val ranked = ShortsFeedPlanner.rankShorts(
            candidates = videos,
            subChannelIds = subIds,
            subChannelNames = subNames,
            likedIds = likedIds,
            dislikedIds = LibraryStore.dislikedIds.value,
            notInterestedIds = LibraryStore.notInterestedIds.value,
            blockedChannels = LibraryStore.blockedChannels.value,
            channelSignals = sessionChannelSignals,
            topicSignals = sessionTopicSignals,
            historyChannelCounts = histCounts
        ).ifEmpty { videos.shuffled(random) }
        val mixed = ShortsFeedPlanner.jitter(ranked, random, noise = 0.25)
        return ShortsFeedPlanner.spreadChannels(mixed, tail)
    }
}
