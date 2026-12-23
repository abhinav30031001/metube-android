package com.metube.player

import com.metube.player.data.model.VideoItem
import com.metube.player.data.local.LocalTasteProfileStore
import com.metube.player.data.network.RecommendationRanker
import com.metube.player.data.network.ShortsFeedPlanner
import org.junit.Before
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortsFeedPlannerTest {
    @Before
    fun resetTaste() {
        LocalTasteProfileStore.resetForTest()
    }
    private fun v(id: String, ch: String) = VideoItem(id = id, title = id, channelName = ch, channelId = ch)

    @Test fun `interleave round-robins sources`() {
        val out = ShortsFeedPlanner.interleave(listOf(listOf(1, 2, 3), listOf(10, 20), listOf(100)))
        assertEquals(listOf(1, 10, 100, 2, 20, 3), out)
    }

    @Test fun `spreadChannels avoids back to back same channel when possible`() {
        val items = listOf(v("a1", "A"), v("a2", "A"), v("a3", "A"), v("b1", "B"), v("c1", "C"), v("d1", "D"))
        val out = ShortsFeedPlanner.spreadChannels(items, window = 2)
        assertEquals(items.size, out.size)
        out.windowed(2).forEach { (x, y) -> assertTrue(x.channelId != y.channelId) }
    }

    @Test fun `spreadChannels respects the tail already queued`() {
        val tail = listOf(v("t", "A"))
        val out = ShortsFeedPlanner.spreadChannels(listOf(v("a1", "A"), v("b1", "B")), tail, window = 2)
        assertEquals("B", out.first().channelId)
    }

    @Test fun `jitter keeps all items and varies order across seeds`() {
        val ranked = (1..30).map { v("id$it".padEnd(11, 'x'), "c$it") }
        val a = ShortsFeedPlanner.jitter(ranked, Random(1))
        val b = ShortsFeedPlanner.jitter(ranked, Random(2))
        assertEquals(ranked.map { it.id }.toSet(), a.map { it.id }.toSet())
        assertTrue(a.map { it.id } != b.map { it.id })
    }

    @Test fun `seed plan mixes interests with exploration and differs per seed`() {
        val interests = listOf("kotlin", "chess", "guitar", "football", "cooking")
        val p1 = ShortsFeedPlanner.buildSeedPlan(interests, Random(1), size = 8)
        val p2 = ShortsFeedPlanner.buildSeedPlan(interests, Random(99), size = 8)
        assertEquals(8, p1.size)
        assertTrue(p1.any { s -> interests.any { s.query.startsWith(it) } })
        assertTrue(p1.map { it.query } != p2.map { it.query })
    }

    @Test fun `seed plan works with no history at all`() {
        val p = ShortsFeedPlanner.buildSeedPlan(emptyList(), Random(5), size = 6)
        assertEquals(6, p.size)
    }

    @Test fun `rankShorts boosts watched and subscribed channels over fast-skipped ones`() {
        val skipped = VideoItem(id = "s1xxxxxxxxx", title = "Random clip", channelName = "SkipCh", channelId = "skipch")
        val boosted = VideoItem(id = "b1xxxxxxxxx", title = "Kotlin Compose Tips", channelName = "GoodCh", channelId = "goodch")
        val subbed = VideoItem(id = "u1xxxxxxxxx", title = "Daily Vlog", channelName = "SubCh", channelId = "subch")

        val ranked = ShortsFeedPlanner.rankShorts(
            candidates = listOf(skipped, boosted, subbed),
            subChannelIds = setOf("subch"),
            channelSignals = mapOf("skipch" to -6.0, "goodch" to 2.0),
            topicSignals = mapOf("kotlin" to 1.0, "compose" to 1.0),
            usePersistentBandit = false
        )
        assertEquals("u1xxxxxxxxx", ranked[0].id)
        assertEquals("b1xxxxxxxxx", ranked[1].id)
        assertEquals("s1xxxxxxxxx", ranked[2].id)
    }

    @Test fun `LocalTasteProfileStore persists Shorts bandit wins vs fast skips and co-watch transitions`() {
        val t0 = 1_700_000_000_000L
        val goodShort = VideoItem(id = "g1xxxxxxxxx", title = "System Design Shorts", channelName = "TechCh", channelId = "techch")
        val skipShort = VideoItem(id = "k1xxxxxxxxx", title = "Prank Video", channelName = "PrankCh", channelId = "prankch")

        LocalTasteProfileStore.recordShortsOutcome(goodShort, dwellMs = 12_000L, liked = true, nowMs = t0)
        LocalTasteProfileStore.recordShortsOutcome(skipShort, dwellMs = 900L, liked = false, nowMs = t0 + 1000L)

        val goodScore = LocalTasteProfileStore.getShortsBanditScore("techch", listOf("system", "design"), nowMs = t0 + 2000L)
        val skipScore = LocalTasteProfileStore.getShortsBanditScore("prankch", listOf("prank"), nowMs = t0 + 2000L)
        assertTrue("Watched/liked short should outscore fast-skipped short", goodScore > skipScore)

        val v1 = VideoItem(id = "v1xxxxxxxxx", title = "Rust Ownership", channelName = "ChA", channelId = "cha", durationText = "12:00")
        val v2 = VideoItem(id = "v2xxxxxxxxx", title = "Async Tokio", channelName = "ChB", channelId = "chb", durationText = "14:00")
        LocalTasteProfileStore.recordWatchEvent(v1, nowMs = t0)
        LocalTasteProfileStore.recordWatchEvent(v2, nowMs = t0 + 5000L)
        LocalTasteProfileStore.recordWatchEvent(v1, nowMs = t0 + 10_000L)
        assertTrue(LocalTasteProfileStore.getTransitionBoost("chb", "Async Tokio") > 0.0)
        assertTrue(LocalTasteProfileStore.getContextBoost("cha", 720, nowMs = t0 + 15_000L) > 0.0)
    }

    @Test fun `RecommendationRanker stemWord and pickClusteredSeedQueries cover multiple interests`() {
        assertEquals(RecommendationRanker.stemWord("coding"), RecommendationRanker.stemWord("coder"))
        assertEquals(RecommendationRanker.stemWord("tutorials"), RecommendationRanker.stemWord("tutorial"))

        val history = listOf(
            VideoItem(id = "h1xxxxxxxxx", title = "Kotlin Coroutines Guide", channelName = "TechA", channelId = "ta"),
            VideoItem(id = "h2xxxxxxxxx", title = "Kotlin Flow Deep Dive", channelName = "TechA", channelId = "ta"),
            VideoItem(id = "h3xxxxxxxxx", title = "Cricket World Cup Highlights", channelName = "SportsB", channelId = "sb"),
            VideoItem(id = "h4xxxxxxxxx", title = "Cricket Bowling Masterclass", channelName = "SportsB", channelId = "sb")
        )
        val seeds = RecommendationRanker.pickClusteredSeedQueries(history, emptyList(), emptyList(), maxSeeds = 3, maxClusters = 3)
        assertTrue(seeds.any { it.contains("kotlin", ignoreCase = true) })
        assertTrue(seeds.any { it.contains("cricket", ignoreCase = true) })
    }
}
