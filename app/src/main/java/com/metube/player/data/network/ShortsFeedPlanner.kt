package com.metube.player.data.network

import com.metube.player.data.model.VideoItem
import kotlin.random.Random

/**
 * Pure (Android-free) helpers that make the Shorts feed feel fresh:
 *  - a randomized plan of search seeds mixing personal interests with exploration topics,
 *  - round-robin interleaving of several sources,
 *  - rank + jitter ordering (personalization without a frozen order),
 *  - channel spacing so the same creator never appears back to back.
 */
object ShortsFeedPlanner {

    val EXPLORE_TOPICS: List<String> = listOf(
        "funny", "satisfying", "cooking", "street food", "science facts", "gaming highlights",
        "travel", "music cover", "diy hacks", "cute animals", "tech tips", "workout",
        "comedy skit", "magic trick", "art", "football skills", "cricket", "basketball",
        "motivation", "life hacks", "cars", "bike stunts", "dance", "history facts",
        "space", "street interview", "podcast clips", "movie scenes", "anime", "fashion",
        "makeup", "home decor", "gardening", "photography", "drawing", "piano",
        "guitar", "standup comedy", "pranks", "optical illusion", "mind blowing",
        "nature", "wildlife", "ocean", "mobile tricks", "coding", "finance tips",
        "language learning", "fitness", "street food india"
    )

    private val SUFFIXES = listOf("#shorts", "shorts", "#shorts", "short video", "#shorts viral")

    data class SeedSpec(val query: String, val uploadWindow: UploadWindow)

    enum class UploadWindow { ANY, THIS_WEEK, THIS_MONTH }

    /**
     * @param interestSeeds ranked personal seeds (history / likes / subscriptions)
     * @param exploreRatio  fraction of the plan taken from random exploration topics
     */
    fun buildSeedPlan(
        interestSeeds: List<String>,
        random: Random,
        size: Int = 8,
        exploreRatio: Double = 0.4,
        avoid: Set<String> = emptySet()
    ): List<SeedSpec> {
        val interest = interestSeeds.map { it.trim() }.filter { it.isNotBlank() }
            .distinct().shuffled(random)
        val explore = EXPLORE_TOPICS.filterNot { t -> avoid.any { it.startsWith(t) } }.shuffled(random)
        val exploreCount = if (interest.isEmpty()) size else (size * exploreRatio).toInt().coerceAtLeast(1)
        val interestCount = (size - exploreCount).coerceAtLeast(0)

        val picked = ArrayList<String>(size)
        picked += interest.take(interestCount)
        picked += explore.take(size - picked.size)
        // top up with remaining interests if explore ran short
        if (picked.size < size) picked += interest.drop(interestCount).take(size - picked.size)

        return picked.distinct().shuffled(random).map { q ->
            val window = when (random.nextInt(10)) {
                0, 1, 2 -> UploadWindow.THIS_WEEK
                3, 4 -> UploadWindow.THIS_MONTH
                else -> UploadWindow.ANY
            }
            SeedSpec("$q ${SUFFIXES.random(random)}".trim(), window)
        }
    }

    /** Takes one item from each list in turn so no single source dominates the start of the feed. */
    fun <T> interleave(lists: List<List<T>>): List<T> {
        val out = ArrayList<T>()
        val max = lists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until max) for (l in lists) l.getOrNull(i)?.let { out.add(it) }
        return out
    }

    /**
     * Keeps the personalized order roughly intact but shuffles it: each item's sort key is its
     * normalized rank plus random noise. noise=0 => unchanged, noise=1 => heavy mixing.
     */
    fun jitter(ranked: List<VideoItem>, random: Random, noise: Double = 0.55): List<VideoItem> {
        if (ranked.size < 2) return ranked
        val n = ranked.size.toDouble()
        return ranked.withIndex()
            .sortedBy { (i, _) -> i / n + random.nextDouble() * noise }
            .map { it.value }
    }

    private fun channelKey(v: VideoItem): String =
        (v.channelId.takeIf { it.isNotBlank() } ?: v.channelName).trim().lowercase()

    /**
     * Greedy reorder so the same channel does not repeat within [window] items.
     * [tail] is the already-queued items directly before this batch.
     */
    fun spreadChannels(items: List<VideoItem>, tail: List<VideoItem> = emptyList(), window: Int = 4): List<VideoItem> {
        if (items.size < 2) return items
        val remaining = items.toMutableList()
        val out = ArrayList<VideoItem>(items.size)
        val recent = ArrayDeque<String>()
        tail.takeLast(window).forEach { recent.addLast(channelKey(it)) }
        while (remaining.isNotEmpty()) {
            val idx = remaining.indexOfFirst { channelKey(it) !in recent }.let { if (it < 0) 0 else it }
            val next = remaining.removeAt(idx)
            out.add(next)
            recent.addLast(channelKey(next))
            while (recent.size > window) recent.removeFirst()
        }
        return out
    }

    private val SHORTS_STOP_WORDS = setOf(
        "shorts", "short", "viral", "trending", "video", "youtube", "fyp", "foryou",
        "the", "and", "for", "with", "this", "that", "from", "your", "have", "what",
        "when", "where", "how", "why", "who", "you", "are", "was", "will", "part"
    )

    fun extractTopicKeywords(title: String): List<String> {
        return title.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 4 && it !in SHORTS_STOP_WORDS && !it.all { ch -> ch.isDigit() } }
            .distinct()
            .take(5)
    }

    /**
     * Dedicated Shorts ranker: uses subscriptions, historical likes/history, AND real-time
     * Shorts dwell/fast-skip signals without penalizing short-form duration.
     */
    fun rankShorts(
        candidates: List<VideoItem>,
        subChannelIds: Set<String> = emptySet(),
        subChannelNames: Set<String> = emptySet(),
        likedIds: Set<String> = emptySet(),
        dislikedIds: Set<String> = emptySet(),
        notInterestedIds: Set<String> = emptySet(),
        blockedChannels: Set<String> = emptySet(),
        channelSignals: Map<String, Double> = emptyMap(),
        topicSignals: Map<String, Double> = emptyMap(),
        historyChannelCounts: Map<String, Int> = emptyMap(),
        usePersistentBandit: Boolean = true
    ): List<VideoItem> {
        val visible = candidates.filterNot { v ->
            val cid = v.channelId.trim().lowercase()
            val cname = v.channelName.trim().lowercase()
            notInterestedIds.contains(v.id) ||
                dislikedIds.contains(v.id) ||
                (cid.isNotBlank() && blockedChannels.contains(cid)) ||
                (cname.isNotBlank() && blockedChannels.contains(cname))
        }.distinctBy { it.id }

        if (visible.size <= 1) return visible

        return visible.mapIndexed { idx, v ->
            var score = (visible.size - idx) * 0.25
            val cid = v.channelId.trim().lowercase()
            val cname = v.channelName.trim().lowercase()
            val key = cid.ifBlank { cname }

            if ((cid.isNotBlank() && subChannelIds.contains(cid)) || subChannelNames.contains(cname)) {
                score += 14.0
            }
            if (likedIds.contains(v.id)) {
                score += 6.0
            }
            if (key.isNotBlank()) {
                score += (channelSignals[key] ?: 0.0) * 3.0
                score += minOf(historyChannelCounts[key] ?: 0, 5) * 1.4
            }
            val kws = extractTopicKeywords(v.title)
            for (kw in kws) {
                score += (topicSignals[kw] ?: 0.0) * 1.8
            }
            if (usePersistentBandit) {
                score += com.metube.player.data.local.LocalTasteProfileStore.getShortsBanditScore(key, kws)
            }
            v to score
        }.sortedByDescending { it.second }.map { it.first }
    }
}
