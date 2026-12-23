package com.metube.player.data.network

import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.local.VideoPlaylist
import com.metube.player.data.model.WatchProgress
import java.util.Calendar
import kotlin.math.min
import kotlin.math.pow

/**
 * Local guest-mode recommendation ranker.
 * Since MeTube has no Google account sign-in, this builds a time-decayed, engagement-weighted,
 * time-of-day & duration-aware local interest profile from watch history, watch progress,
 * liked/disliked videos, search history, watch later, and subscriptions—100% on-device.
 */
object RecommendationRanker {
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val REL_TIME_REGEX = Regex("""(\d+)\s*(second|minute|hour|day|week|month|year)""")
    private val VIEW_COUNT_REGEX = Regex("""([0-9]+(?:\.[0-9]+)?)\s*([kmb])?""")
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "from", "your", "have", "what",
        "when", "where", "how", "why", "who", "you", "are", "was", "were", "will",
        "official", "video", "audio", "full", "live", "new", "2024", "2025", "2026",
        "part", "episode", "best", "top", "watch", "more", "about", "into", "just"
    )

    private const val HALF_LIFE_DAYS = 7.0
    private const val MS_PER_DAY = 86_400_000.0

    fun filterHidden(
        videos: List<VideoItem>,
        notInterestedIds: Set<String>,
        blockedChannels: Set<String>,
        dislikedIds: Set<String> = emptySet()
    ): List<VideoItem> {
        if (notInterestedIds.isEmpty() && blockedChannels.isEmpty() && dislikedIds.isEmpty()) return videos
        return videos.filterNot { v ->
            if (notInterestedIds.contains(v.id) || dislikedIds.contains(v.id)) return@filterNot true
            val cid = v.channelId.trim().lowercase()
            val cname = v.channelName.trim().lowercase()
            (cid.isNotBlank() && blockedChannels.contains(cid)) ||
                (cname.isNotBlank() && blockedChannels.contains(cname))
        }
    }

    fun extractNegativeKeywords(video: VideoItem): List<String> =
        tokenize(video.title).distinct().filter { it.length >= 4 }

    fun pickTopSubscribedChannels(
        subscriptions: List<ChannelItem>,
        history: List<VideoItem>,
        limit: Int = 3
    ): List<ChannelItem> {
        if (subscriptions.isEmpty() || limit <= 0) return emptyList()
        val counts = HashMap<String, Int>()
        history.take(80).forEach { v ->
            val cid = v.channelId.trim().lowercase()
            val cname = v.channelName.trim().lowercase()
            if (cid.isNotBlank()) counts[cid] = (counts[cid] ?: 0) + 1
            if (cname.isNotBlank()) counts[cname] = (counts[cname] ?: 0) + 1
        }
        return subscriptions
            .sortedByDescending { ch ->
                val byId = counts[ch.id.trim().lowercase()] ?: 0
                val byName = counts[ch.name.trim().lowercase()] ?: 0
                maxOf(byId, byName)
            }
            .take(limit)
    }

    fun pickContinueWatching(
        history: List<VideoItem>,
        watchProgress: Map<String, WatchProgress>,
        limit: Int = 6
    ): List<VideoItem> {
        if (history.isEmpty() || watchProgress.isEmpty() || limit <= 0) return emptyList()
        return history.filter { v ->
            val wp = watchProgress[v.id] ?: return@filter false
            if (wp.durationMs <= 15_000L) return@filter false
            val ratio = wp.positionMs.toFloat() / wp.durationMs.toFloat()
            ratio in 0.08f..0.85f
        }.take(limit)
    }

    /**
     * Selects up to [maxAnchors] high-engagement recent video IDs to expand via YouTube's `next`
     * graph, preferring liked or >=55%-completed videos over quick bounces.
     */
    fun pickAnchorVideoIds(
        history: List<VideoItem>,
        liked: List<VideoItem>,
        watchProgress: Map<String, WatchProgress> = emptyMap(),
        maxAnchors: Int = 1,
        offset: Int = 0
    ): List<String> {
        if (maxAnchors <= 0) return emptyList()
        val likedIds = liked.map { it.id }.toSet()
        val highEngagement = history.take(30).filter { v ->
            if (v.id in likedIds) return@filter true
            val wp = watchProgress[v.id] ?: return@filter false
            wp.durationMs > 0 && (wp.positionMs.toFloat() / wp.durationMs.toFloat()) >= 0.55f
        }
        val pool = (highEngagement + liked.take(10) + history.take(10))
            .map { it.id }
            .filter { it.isNotBlank() }
            .distinct()
        if (pool.isEmpty()) return emptyList()
        val start = ((offset % pool.size) + pool.size) % pool.size
        val rotated = pool.drop(start) + pool.take(start)
        return rotated.take(maxAnchors)
    }

    fun pickSeedQueries(
        history: List<VideoItem>,
        subscriptions: List<ChannelItem>,
        maxSeeds: Int = 2,
        liked: List<VideoItem> = emptyList(),
        searchHistory: List<String> = emptyList(),
        watchLater: List<VideoItem> = emptyList(),
        historyTimestamps: Map<String, Long> = emptyMap(),
        watchProgress: Map<String, WatchProgress> = emptyMap(),
        seedOffset: Int = 0,
        nowMs: Long = System.currentTimeMillis()
    ): List<String> {
        val weightedBigrams = buildWeightedNgramMap(
            history = history.take(60),
            liked = liked.take(30),
            searchHistory = searchHistory.take(20),
            watchLater = watchLater.take(20),
            historyTimestamps = historyTimestamps,
            watchProgress = watchProgress,
            includeBigrams = true,
            nowMs = nowMs
        ).filterKeys { it.contains(' ') }

        val weightedUnigrams = buildWeightedNgramMap(
            history = history.take(60),
            liked = liked.take(30),
            searchHistory = searchHistory.take(20),
            watchLater = watchLater.take(20),
            historyTimestamps = historyTimestamps,
            watchProgress = watchProgress,
            includeBigrams = false,
            nowMs = nowMs
        )

        val topBigrams = weightedBigrams.entries.sortedByDescending { it.value }.take(4).map { it.key }
        val topWords = weightedUnigrams.entries.sortedByDescending { it.value }.take(8).map { it.key }

        val candidates = mutableListOf<String>()
        topBigrams.forEach { candidates.add(it) }
        if (topWords.size >= 2) candidates.add("${topWords[0]} ${topWords[1]}")
        if (topWords.size >= 4) candidates.add("${topWords[2]} ${topWords[3]}")
        searchHistory.firstOrNull { it.isNotBlank() }?.let { candidates.add(it.trim()) }
        if (topWords.isNotEmpty()) candidates.add(topWords[0])
        subscriptions.take(3).forEach { ch ->
            if (ch.name.isNotBlank()) candidates.add(ch.name.trim())
        }

        val distinct = candidates.distinct()
        if (distinct.isEmpty() || maxSeeds <= 0) return emptyList()
        val start = ((seedOffset % distinct.size) + distinct.size) % distinct.size
        val rotated = distinct.drop(start) + distinct.take(start)
        return rotated.take(maxSeeds)
    }

    fun extractTopicChips(
        history: List<VideoItem>,
        liked: List<VideoItem> = emptyList(),
        searchHistory: List<String> = emptyList(),
        watchLater: List<VideoItem> = emptyList(),
        historyTimestamps: Map<String, Long> = emptyMap(),
        watchProgress: Map<String, WatchProgress> = emptyMap(),
        limit: Int = 4,
        nowMs: Long = System.currentTimeMillis()
    ): List<String> {
        val weights = buildWeightedNgramMap(
            history = history.take(60),
            liked = liked.take(30),
            searchHistory = searchHistory.take(20),
            watchLater = watchLater.take(20),
            historyTimestamps = historyTimestamps,
            watchProgress = watchProgress,
            includeBigrams = false,
            nowMs = nowMs
        )
        return weights.entries
            .filter { it.key.length >= 4 && !it.key.all { ch -> ch.isDigit() } }
            .sortedByDescending { it.value }
            .take(limit)
            .map { entry ->
                entry.key.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }
    }

    fun localSuggestions(
        query: String,
        searchHistory: List<String>,
        subscriptions: List<ChannelItem>,
        history: List<VideoItem>,
        liked: List<VideoItem> = emptyList(),
        playlists: List<VideoPlaylist> = emptyList(),
        limit: Int = 6
    ): List<String> {
        val trimmed = query.trim()
        val qTokens = trimmed.lowercase().split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        val results = LinkedHashSet<String>()

        fun matches(candidate: String): Boolean {
            if (qTokens.isEmpty()) return true
            val low = candidate.lowercase()
            if (low.contains(trimmed.lowercase())) return true
            return qTokens.all { tok ->
                low.contains(tok) || isSubsequence(tok, low)
            }
        }

        searchHistory.forEach { sq ->
            val clean = sq.trim()
            if (clean.isNotBlank() && matches(clean)) results.add(clean)
        }
        subscriptions.forEach { ch ->
            val name = ch.name.trim()
            if (name.isNotBlank() && matches(name)) results.add(name)
        }
        playlists.forEach { pl ->
            val title = pl.name.trim()
            if (title.isNotBlank() && matches(title)) results.add(title)
        }
        (history.take(25) + liked.take(15)).forEach { v ->
            val ch = v.channelName.trim()
            if (ch.isNotBlank() && matches(ch)) results.add(ch)
            if (qTokens.isNotEmpty() && matches(v.title)) results.add(v.title.trim())
        }

        return results.take(limit)
    }

    fun rankForYou(
        videos: List<VideoItem>,
        history: List<VideoItem>,
        liked: List<VideoItem>,
        subscriptions: List<ChannelItem>,
        notInterestedIds: Set<String>,
        blockedChannels: Set<String>,
        dislikedIds: Set<String> = emptySet(),
        searchHistory: List<String> = emptyList(),
        watchLater: List<VideoItem> = emptyList(),
        historyTimestamps: Map<String, Long> = emptyMap(),
        watchProgress: Map<String, WatchProgress> = emptyMap(),
        notInterestedKeywords: Map<String, Int> = emptyMap(),
        impressionCounts: Map<String, Int> = emptyMap(),
        clickedKeywords: Map<String, Int> = emptyMap(),
        nowMs: Long = System.currentTimeMillis()
    ): List<VideoItem> {
        val subIdsPre = subscriptions.mapNotNull { it.id.takeIf { id -> id.isNotBlank() }?.lowercase() }.toSet()
        val subNamesPre = subscriptions.map { it.name.trim().lowercase() }.toSet()
        val visible = filterLowQualityAndDuplicates(
            videos = filterHidden(videos, notInterestedIds, blockedChannels, dislikedIds).distinctBy { it.id },
            subIds = subIdsPre,
            subNames = subNamesPre
        )
        if (visible.isEmpty()) return emptyList()
        if (history.isEmpty() && liked.isEmpty() && subscriptions.isEmpty() &&
            searchHistory.isEmpty() && watchLater.isEmpty() &&
            clickedKeywords.isEmpty() && notInterestedKeywords.isEmpty()
        ) {
            return visible
        }

        val subIds = subscriptions.mapNotNull { it.id.takeIf { id -> id.isNotBlank() }?.lowercase() }.toSet()
        val subNames = subscriptions.map { it.name.trim().lowercase() }.toSet()
        val likedIds = liked.map { it.id }.toSet()
        val historyIds = history.map { it.id }.toSet()

        val currentTodBucket = timeOfDayBucket(nowMs)
        val preferredDuration = inferPreferredDurationBucket(history.take(40), watchProgress)

        val channelAffinity = HashMap<String, Double>()
        history.take(100).forEachIndexed { idx, v ->
            val key = (v.channelId.takeIf { it.isNotBlank() } ?: v.channelName).trim().lowercase()
            if (key.isBlank()) return@forEachIndexed
            val decay = computeDecay(historyTimestamps[v.id], idx, nowMs)
            val engagement = computeEngagementMultiplier(v.id, likedIds, dislikedIds, watchProgress)
            val todBoost = if (historyTimestamps[v.id]?.let { timeOfDayBucket(it) == currentTodBucket } == true) 1.25 else 1.0
            channelAffinity[key] = (channelAffinity[key] ?: 0.0) + (decay * engagement * todBoost)
        }
        liked.take(50).forEach { v ->
            val key = (v.channelId.takeIf { it.isNotBlank() } ?: v.channelName).trim().lowercase()
            if (key.isNotBlank()) {
                channelAffinity[key] = (channelAffinity[key] ?: 0.0) + 1.5
            }
        }

        val keywordWeights = buildWeightedNgramMap(
            history = history.take(100),
            liked = liked.take(50),
            searchHistory = searchHistory.take(25),
            watchLater = watchLater.take(25),
            historyTimestamps = historyTimestamps,
            watchProgress = watchProgress,
            dislikedIds = dislikedIds,
            includeBigrams = true,
            nowMs = nowMs
        )

        val scored = visible.mapIndexed { originalIdx, video ->
            var score = (visible.size - originalIdx) * 0.45
            val cid = video.channelId.trim().lowercase()
            val cname = video.channelName.trim().lowercase()
            if ((cid.isNotBlank() && subIds.contains(cid)) || subNames.contains(cname)) {
                score += 18.0
            }
            val freqKey = cid.ifBlank { cname }
            score += (channelAffinity[freqKey] ?: 0.0) * 4.5

            val titleTokens = tokenize(video.title)
            val titleNgrams = (titleTokens + bigrams(titleTokens)).distinct()
            for (gram in titleNgrams) {
                val w = keywordWeights[gram] ?: 0.0
                val mult = if (gram.contains(' ')) 2.2 else 1.3
                score += w * mult
                val clkCount = clickedKeywords[gram] ?: 0
                if (clkCount > 0) {
                    score += min(clkCount, 4) * 3.5
                }
                val negCount = notInterestedKeywords[gram] ?: 0
                if (negCount > 0) {
                    score -= min(negCount, 3) * 6.0
                }
            }

            // Duration bucket match
            if (preferredDuration != null) {
                val vidDur = parseDurationSeconds(video.durationText)
                if (vidDur > 0 && durationBucket(vidDur) == preferredDuration) {
                    score += 3.5
                }
            }

            // Co-watch Markov transition boost + contextual time-of-day/format boost
            score += com.metube.player.data.local.LocalTasteProfileStore.getTransitionBoost(freqKey, video.title)
            score += com.metube.player.data.local.LocalTasteProfileStore.getContextBoost(
                channelKey = freqKey,
                durationSec = parseDurationSeconds(video.durationText),
                nowMs = nowMs
            )

            // Age-adjusted view velocity, log social proof & title quality
            val isSub = (cid.isNotBlank() && subIds.contains(cid)) || subNames.contains(cname)
            score += computeAuthenticityScore(video, isSub)

            // Impression fatigue decay for unclicked cards seen repeatedly
            val impressions = impressionCounts[video.id] ?: 0
            if (impressions > 0) {
                score -= min(impressions, 5) * 2.5
            }

            // Penalize videos already finished (>=85% watched)
            val wp = watchProgress[video.id]
            val completion = if (wp != null && wp.durationMs > 0) {
                wp.positionMs.toFloat() / wp.durationMs.toFloat()
            } else 0f
            if (completion >= 0.85f) {
                score -= 25.0
            } else if (historyIds.contains(video.id) && completion < 0.25f) {
                score -= 6.0
            }

            video to score
        }

        return rerankWithMmrDiversity(scored, topWindowSize = 24)
    }

    /**
     * Maximal Marginal Relevance (MMR) diversity re-ranking:
     * Greedily picks the highest-scoring video while penalizing both repeated channels
     * and high title-token overlap with already-chosen items in the top window.
     */
    private fun rerankWithMmrDiversity(
        scored: List<Pair<VideoItem, Double>>,
        topWindowSize: Int
    ): List<VideoItem> {
        if (scored.size <= 2) return scored.sortedByDescending { it.second }.map { it.first }
        val remaining = scored.sortedByDescending { it.second }.toMutableList()
        val selected = mutableListOf<VideoItem>()
        val selectedTokens = mutableListOf<Set<String>>()
        val channelCounts = HashMap<String, Int>()

        val limit = min(topWindowSize, remaining.size)
        while (selected.size < limit && remaining.isNotEmpty()) {
            var bestIdx = 0
            var bestMmr = Double.NEGATIVE_INFINITY
            for (i in remaining.indices) {
                val (cand, baseScore) = remaining[i]
                val chKey = (cand.channelId.takeIf { it.isNotBlank() } ?: cand.channelName).trim().lowercase()
                val chRep = if (chKey.isBlank()) 0 else (channelCounts[chKey] ?: 0)
                val candTokens = tokenize(cand.title).toSet()
                val maxSim = if (candTokens.isEmpty() || selectedTokens.isEmpty()) 0.0 else {
                    selectedTokens.maxOf { prev -> jaccardSimilarity(candTokens, prev) }
                }
                val avgSim = if (candTokens.isEmpty() || selectedTokens.isEmpty()) 0.0 else {
                    selectedTokens.takeLast(6).sumOf { prev -> jaccardSimilarity(candTokens, prev) } /
                        min(selectedTokens.size, 6).toDouble()
                }
                val mmr = baseScore - (chRep * 14.0) - (maxSim * 18.0) - (avgSim * 10.0)
                if (mmr > bestMmr) {
                    bestMmr = mmr
                    bestIdx = i
                }
            }
            val chosen = remaining.removeAt(bestIdx).first
            selected.add(chosen)
            selectedTokens.add(tokenize(chosen.title).toSet())
            val chKey = (chosen.channelId.takeIf { it.isNotBlank() } ?: chosen.channelName).trim().lowercase()
            if (chKey.isNotBlank()) channelCounts[chKey] = (channelCounts[chKey] ?: 0) + 1
        }
        return selected + remaining.map { it.first }
    }

    private fun buildWeightedNgramMap(
        history: List<VideoItem>,
        liked: List<VideoItem>,
        searchHistory: List<String>,
        watchLater: List<VideoItem>,
        historyTimestamps: Map<String, Long>,
        watchProgress: Map<String, WatchProgress>,
        dislikedIds: Set<String> = emptySet(),
        includeBigrams: Boolean,
        nowMs: Long
    ): Map<String, Double> {
        val weights = HashMap<String, Double>()
        val likedIds = liked.map { it.id }.toSet()
        val currentTod = timeOfDayBucket(nowMs)

        fun addGrams(text: String, delta: Double) {
            val tokens = tokenize(text)
            val grams = if (includeBigrams) (tokens + bigrams(tokens)).distinct() else tokens.distinct()
            for (g in grams) {
                weights[g] = (weights[g] ?: 0.0) + delta
            }
        }

        history.forEachIndexed { idx, v ->
            val decay = computeDecay(historyTimestamps[v.id], idx, nowMs)
            val engagement = computeEngagementMultiplier(v.id, likedIds, dislikedIds, watchProgress)
            val todBoost = if (historyTimestamps[v.id]?.let { timeOfDayBucket(it) == currentTod } == true) 1.25 else 1.0
            addGrams(v.title, decay * engagement * todBoost)
        }

        liked.forEachIndexed { idx, v ->
            addGrams(v.title, 1.5 * (1.0 / (1.0 + idx * 0.05)))
        }

        watchLater.forEachIndexed { idx, v ->
            addGrams(v.title, 1.2 * (1.0 / (1.0 + idx * 0.05)))
        }

        searchHistory.forEachIndexed { idx, q ->
            addGrams(q, 1.6 * (1.0 / (1.0 + idx * 0.08)))
        }

        return weights
    }

    private fun computeDecay(timestampMs: Long?, fallbackIdx: Int, nowMs: Long): Double {
        if (timestampMs != null && timestampMs > 0L && nowMs >= timestampMs) {
            val ageDays = (nowMs - timestampMs) / MS_PER_DAY
            return 0.5.pow(ageDays / HALF_LIFE_DAYS).coerceIn(0.15, 1.0)
        }
        return (1.0 / (1.0 + fallbackIdx * 0.08)).coerceIn(0.15, 1.0)
    }

    private fun computeEngagementMultiplier(
        videoId: String,
        likedIds: Set<String>,
        dislikedIds: Set<String>,
        watchProgress: Map<String, WatchProgress>
    ): Double {
        if (videoId in dislikedIds) return -0.5
        val wp = watchProgress[videoId]
        val ratio = if (wp != null && wp.durationMs > 0) {
            wp.positionMs.toFloat() / wp.durationMs.toFloat()
        } else null

        var mult = 1.0
        if (videoId in likedIds) mult += 0.6
        if (ratio != null) {
            when {
                ratio >= 0.70f -> mult += 0.5
                wp != null && wp.durationMs > 30_000L && ratio < 0.12f -> mult -= 0.6
            }
        }
        return mult
    }

    fun timeOfDayBucket(timeMs: Long): Int {
        val cal = Calendar.getInstance().apply { timeInMillis = timeMs }
        return when (cal.get(Calendar.HOUR_OF_DAY)) {
            in 5..11 -> 0
            in 12..17 -> 1
            in 18..23 -> 2
            else -> 3
        }
    }

    private fun inferPreferredDurationBucket(
        history: List<VideoItem>,
        watchProgress: Map<String, WatchProgress>
    ): Int? {
        if (history.isEmpty()) return null
        val counts = IntArray(3)
        history.forEach { v ->
            val secs = parseDurationSeconds(v.durationText)
            if (secs > 0) {
                val wp = watchProgress[v.id]
                val completed = wp != null && wp.durationMs > 0 && (wp.positionMs.toFloat() / wp.durationMs.toFloat()) >= 0.5f
                counts[durationBucket(secs)] += if (completed) 2 else 1
            }
        }
        val bestIdx = counts.indices.maxByOrNull { counts[it] } ?: return null
        return if (counts[bestIdx] > 0) bestIdx else null
    }

    fun durationBucket(seconds: Int): Int = when {
        seconds < 300 -> 0
        seconds <= 1200 -> 1
        else -> 2
    }

    fun parseDurationSeconds(durationText: String): Int {
        val parts = durationText.trim().split(":").mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0
        }
    }

    fun computeAuthenticityScore(video: VideoItem, isSubscribed: Boolean): Double {
        var score = 0.0
        val views = parseViewCount(video.viewCountText)
        val ageHours = parsePublishedAgeHours(video.publishedText)
        if (views != null) {
            // Logarithmic social proof: 1K -> ~3.0, 100K -> ~5.0, 1M -> ~6.0
            val logViews = kotlin.math.log10((views + 1L).toDouble())
            score += (logViews - 2.5).coerceAtLeast(-4.0) * 1.6
            if (ageHours != null && ageHours > 0.0) {
                val velocity = views.toDouble() / maxOf(ageHours, 1.0)
                if (velocity >= 200.0) score += 4.0
                else if (velocity >= 30.0) score += 2.0
                else if (!isSubscribed && ageHours >= 168.0 && views < 2_500L) score -= 12.0
            }
            if (!isSubscribed && views < 2_000L) {
                score -= 10.0
            }
        }
        if (video.badges.any { it.equals("4K", ignoreCase = true) || it.equals("HD", ignoreCase = true) }) {
            score += 1.5
        }
        if (video.channelThumbnailUrl.isNotBlank()) {
            score += 1.0
        }
        score -= computeTitleQualityPenalty(video.title)
        return score
    }

    fun filterLowQualityAndDuplicates(
        videos: List<VideoItem>,
        subIds: Set<String> = emptySet(),
        subNames: Set<String> = emptySet(),
        minNonSubViews: Long = 500L
    ): List<VideoItem> {
        if (videos.isEmpty()) return emptyList()
        val filtered = videos.filter { v ->
            val cid = v.channelId.trim().lowercase()
            val cname = v.channelName.trim().lowercase()
            val isSub = (cid.isNotBlank() && subIds.contains(cid)) || subNames.contains(cname)
            if (isSub) return@filter true

            val views = parseViewCount(v.viewCountText)
            val ageHours = parsePublishedAgeHours(v.publishedText)
            if (views != null) {
                val velocity = if (ageHours != null && ageHours > 0.0) views.toDouble() / maxOf(ageHours, 1.0) else null
                // Hard drop: old & stagnant low-view uploads, or < minNonSubViews without high fresh velocity
                if (ageHours != null && ageHours >= 168.0 && views < 2_500L) return@filter false
                if (views < minNonSubViews && !(velocity != null && velocity >= 100.0 && views >= 200L)) {
                    return@filter false
                }
                if (views < 5_000L && isSpamOrClickbaitTitle(v.title)) {
                    return@filter false
                }
            }
            true
        }

        // Fuzzy Jaccard near-duplicate clustering (>= 72% token overlap): keep highest-authenticity item
        val kept = mutableListOf<VideoItem>()
        val keptTokenSets = mutableListOf<Set<String>>()
        for (v in filtered) {
            val vSub = (v.channelId.lowercase() in subIds) || (v.channelName.lowercase() in subNames)
            val vTokens = tokenize(v.title).toSet()
            var dupIdx = -1
            if (vTokens.size >= 2) {
                for (i in keptTokenSets.indices) {
                    if (jaccardSimilarity(vTokens, keptTokenSets[i]) >= 0.72) {
                        dupIdx = i
                        break
                    }
                }
            }
            if (dupIdx == -1) {
                kept.add(v)
                keptTokenSets.add(vTokens)
            } else {
                val existing = kept[dupIdx]
                val exSub = (existing.channelId.lowercase() in subIds) || (existing.channelName.lowercase() in subNames)
                val exAuth = computeAuthenticityScore(existing, exSub) + (if (exSub) 20.0 else 0.0)
                val newAuth = computeAuthenticityScore(v, vSub) + (if (vSub) 20.0 else 0.0)
                if (newAuth > exAuth) {
                    kept[dupIdx] = v
                    keptTokenSets[dupIdx] = vTokens
                }
            }
        }
        return kept
    }

    private fun isSpamOrClickbaitTitle(title: String): Boolean {
        val low = title.lowercase()
        val spamTerms = listOf(
            "reupload", "free download", "full movie", "whatsapp status",
            "status video", "100% working", "leaked video"
        )
        if (spamTerms.any { low.contains(it) }) return true
        return computeTitleQualityPenalty(title) >= 8.0
    }

    private fun computeTitleQualityPenalty(title: String): Double {
        var penalty = 0.0
        val letters = title.filter { it.isLetter() }
        if (letters.length >= 12) {
            val upperRatio = letters.count { it.isUpperCase() }.toDouble() / letters.length
            if (upperRatio > 0.60) penalty += 6.0
        }
        if (title.contains("!!!") || title.contains("???")) penalty += 4.0
        if (title.count { it == '#' } >= 4) penalty += 3.0
        return penalty
    }

    fun parsePublishedAgeHours(publishedText: String): Double? {
        val low = publishedText.trim().lowercase()
        if (low.isEmpty()) return null
        val m = REL_TIME_REGEX.find(low) ?: return null
        val n = m.groupValues[1].toDoubleOrNull() ?: return null
        return when (m.groupValues[2]) {
            "second" -> (n / 3600.0).coerceAtLeast(0.05)
            "minute" -> (n / 60.0).coerceAtLeast(0.05)
            "hour" -> n
            "day" -> n * 24.0
            "week" -> n * 168.0
            "month" -> n * 720.0
            "year" -> n * 8760.0
            else -> null
        }
    }

    fun parseViewCount(viewsText: String): Long? {
        val clean = viewsText.trim().lowercase()
        if (clean.isEmpty()) return null
        if (clean.startsWith("no views")) return 0L
        val m = VIEW_COUNT_REGEX.find(clean.replace(",", "")) ?: return null
        val num = m.groupValues[1].toDoubleOrNull() ?: return null
        val mult = when (m.groupValues[2]) {
            "k" -> 1_000.0
            "m" -> 1_000_000.0
            "b" -> 1_000_000_000.0
            else -> 1.0
        }
        return (num * mult).toLong()
    }

    private fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }
        if (inter == 0) return 0.0
        val union = a.size + b.size - inter
        return inter.toDouble() / union.toDouble()
    }

    private fun isSubsequence(needle: String, haystack: String): Boolean {
        if (needle.length < 3 || needle.length > haystack.length) return false
        var ni = 0
        for (ch in haystack) {
            if (ch == needle[ni]) {
                ni++
                if (ni == needle.length) return true
            }
        }
        return false
    }

    private fun bigrams(tokens: List<String>): List<String> =
        if (tokens.size < 2) emptyList()
        else tokens.zipWithNext { a, b -> "$a $b" }

    private val STEM_KEEP_SUFFIX = setOf("news", "chess", "series", "business", "fitness", "physics", "politics")

    fun stemWord(raw: String): String {
        val w = raw.lowercase()
        if (w.length <= 4 || w in STEM_KEEP_SUFFIX) return w
        return when {
            w.endsWith("ings") && w.length >= 7 -> w.dropLast(4)
            w.endsWith("ing") && w.length >= 6 -> w.dropLast(3)
            w.endsWith("ies") && w.length >= 6 -> w.dropLast(3) + "y"
            w.endsWith("ied") && w.length >= 6 -> w.dropLast(3) + "y"
            w.endsWith("ers") && w.length >= 6 -> w.dropLast(3)
            w.endsWith("er") && w.length >= 5 -> w.dropLast(2)
            w.endsWith("ed") && w.length >= 5 -> w.dropLast(2)
            w.endsWith("ly") && w.length >= 5 -> w.dropLast(2)
            w.endsWith("es") && w.length >= 5 && !w.endsWith("sses") -> w.dropLast(2)
            w.endsWith("s") && w.length >= 4 && !w.endsWith("ss") -> w.dropLast(1)
            else -> w
        }
    }

    fun tokenize(text: String): List<String> =
        text.lowercase()
            .split(NON_ALNUM_REGEX)
            .filter { it.length >= 3 && !STOP_WORDS.contains(it) }
            .map { stemWord(it) }

    /**
     * Multi-interest user clustering: groups recent history + liked videos into up to [maxClusters]
     * distinct interest clusters (channel + Jaccard title overlap) so one binge never crowds out
     * the user's other interests, then returns 1 representative seed query per cluster.
     */
    fun pickClusteredSeedQueries(
        history: List<VideoItem>,
        liked: List<VideoItem>,
        subscriptions: List<ChannelItem>,
        searchHistory: List<String> = emptyList(),
        watchLater: List<VideoItem> = emptyList(),
        historyTimestamps: Map<String, Long> = emptyMap(),
        watchProgress: Map<String, WatchProgress> = emptyMap(),
        maxSeeds: Int = 3,
        maxClusters: Int = 3,
        seedOffset: Int = 0,
        nowMs: Long = System.currentTimeMillis()
    ): List<String> {
        val pool = (liked.take(15) + history.take(35)).distinctBy { it.id }
        if (pool.size < 3) {
            return pickSeedQueries(
                history = history,
                subscriptions = subscriptions,
                maxSeeds = maxSeeds,
                liked = liked,
                searchHistory = searchHistory,
                watchLater = watchLater,
                historyTimestamps = historyTimestamps,
                watchProgress = watchProgress,
                seedOffset = seedOffset,
                nowMs = nowMs
            )
        }
        val clusters = mutableListOf<MutableList<VideoItem>>()
        val clusterTokens = mutableListOf<MutableSet<String>>()
        val clusterChannels = mutableListOf<MutableSet<String>>()

        for (v in pool) {
            val vTok = tokenize(v.title).toSet()
            val vCh = (v.channelId.takeIf { it.isNotBlank() } ?: v.channelName).trim().lowercase()
            var matchedIdx = -1
            var bestSim = 0.0
            for (cIdx in clusters.indices) {
                val chMatch = vCh.isNotBlank() && clusterChannels[cIdx].contains(vCh)
                val sim = jaccardSimilarity(vTok, clusterTokens[cIdx])
                if (chMatch || sim >= 0.16) {
                    val score = sim + if (chMatch) 0.5 else 0.0
                    if (score > bestSim) {
                        bestSim = score
                        matchedIdx = cIdx
                    }
                }
            }
            if (matchedIdx >= 0) {
                clusters[matchedIdx].add(v)
                clusterTokens[matchedIdx].addAll(vTok)
                if (vCh.isNotBlank()) clusterChannels[matchedIdx].add(vCh)
            } else if (clusters.size < maxClusters) {
                clusters.add(mutableListOf(v))
                clusterTokens.add(vTok.toMutableSet())
                clusterChannels.add(if (vCh.isNotBlank()) mutableSetOf(vCh) else mutableSetOf())
            }
        }

        val clusterSeeds = clusters.mapNotNull { items ->
            val words = items.flatMap { tokenize(it.title) }
                .groupingBy { it }.eachCount()
                .entries.sortedByDescending { it.value }
                .take(2).map { it.key }
            if (words.size >= 2) "${words[0]} ${words[1]}"
            else words.firstOrNull() ?: items.firstOrNull()?.channelName?.takeIf { it.isNotBlank() }
        }

        val fallback = pickSeedQueries(
            history = history,
            subscriptions = subscriptions,
            maxSeeds = maxSeeds,
            liked = liked,
            searchHistory = searchHistory,
            watchLater = watchLater,
            historyTimestamps = historyTimestamps,
            watchProgress = watchProgress,
            seedOffset = seedOffset,
            nowMs = nowMs
        )

        val combined = (clusterSeeds + fallback).distinct()
        if (combined.isEmpty()) return emptyList()
        val start = ((seedOffset % combined.size) + combined.size) % combined.size
        val rotated = combined.drop(start) + combined.take(start)
        return rotated.take(maxSeeds)
    }
}
