package com.metube.player

import com.metube.player.data.model.VideoItem
import com.metube.player.player.PlaybackPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPolicyTest {

    private fun vid(id: String) = VideoItem(id = id, title = "Title $id", channelName = "Channel")

    @Test
    fun `clampSpeed bounds values between 0_25 and 3_0`() {
        assertEquals(0.25f, PlaybackPolicy.clampSpeed(0.1f), 0.001f)
        assertEquals(3.0f, PlaybackPolicy.clampSpeed(3.5f), 0.001f)
        assertEquals(1.25f, PlaybackPolicy.clampSpeed(1.25f), 0.001f)
    }

    @Test
    fun `nextSpeedPreset cycles cleanly`() {
        assertEquals(1.25f, PlaybackPolicy.nextSpeedPreset(1.0f), 0.001f)
        assertEquals(1.5f, PlaybackPolicy.nextSpeedPreset(1.25f), 0.001f)
        assertEquals(2.0f, PlaybackPolicy.nextSpeedPreset(1.5f), 0.001f)
        assertEquals(2.5f, PlaybackPolicy.nextSpeedPreset(2.0f), 0.001f)
        assertEquals(3.0f, PlaybackPolicy.nextSpeedPreset(2.5f), 0.001f)
        assertEquals(0.75f, PlaybackPolicy.nextSpeedPreset(3.0f), 0.001f)
        assertEquals(1.0f, PlaybackPolicy.nextSpeedPreset(0.75f), 0.001f)
        assertEquals(1.0f, PlaybackPolicy.nextSpeedPreset(1.15f), 0.001f)
    }

    @Test
    fun `shouldRestoreSession ignores too-early or completed positions`() {
        assertFalse(PlaybackPolicy.shouldRestoreSession(2_000L, 120_000L))
        assertFalse(PlaybackPolicy.shouldRestoreSession(118_000L, 120_000L))
        assertTrue(PlaybackPolicy.shouldRestoreSession(30_000L, 120_000L))
        assertTrue(PlaybackPolicy.shouldRestoreSession(10_000L, 0L))
    }

    @Test
    fun `effectiveMaxHeight caps mobile data when data saver is on`() {
        assertEquals(480, PlaybackPolicy.effectiveMaxHeight(1080, dataSaverEnabled = true, isUnmeteredWifi = false))
        assertEquals(360, PlaybackPolicy.effectiveMaxHeight(360, dataSaverEnabled = true, isUnmeteredWifi = false))
        assertEquals(1080, PlaybackPolicy.effectiveMaxHeight(1080, dataSaverEnabled = true, isUnmeteredWifi = true))
        assertEquals(1080, PlaybackPolicy.effectiveMaxHeight(1080, dataSaverEnabled = false, isUnmeteredWifi = false))
    }

    @Test
    fun `reorderQueue moves item safely and ignores out-of-bounds`() {
        val q = listOf(vid("a"), vid("b"), vid("c"))
        assertEquals(listOf("b", "a", "c"), PlaybackPolicy.reorderQueue(q, 0, 1).map { it.id })
        assertEquals(listOf("a", "b", "c"), PlaybackPolicy.reorderQueue(q, -1, 1).map { it.id })
        assertEquals(listOf("a", "b", "c"), PlaybackPolicy.reorderQueue(q, 0, 5).map { it.id })
    }

    @Test
    fun `trimQueueForPersistence deduplicates and caps count`() {
        val q = (1..60).map { vid("v$it") } + listOf(vid("v1"))
        val trimmed = PlaybackPolicy.trimQueueForPersistence(q, maxItems = 50)
        assertEquals(50, trimmed.size)
        assertEquals("v1", trimmed.first().id)
        assertEquals("v50", trimmed.last().id)
    }

    @Test
    fun `extreme data saver caps to 240p and disables prefetch and storyboard`() {
        assertEquals(240, PlaybackPolicy.effectiveMaxHeight(1080, dataSaverEnabled = false, isUnmeteredWifi = true, extremeDataSaverEnabled = true))
        assertEquals(144, PlaybackPolicy.effectiveMaxHeight(144, dataSaverEnabled = true, isUnmeteredWifi = false, extremeDataSaverEnabled = true))
        assertFalse(PlaybackPolicy.shouldPrefetchStreams(extremeDataSaverEnabled = true))
        assertTrue(PlaybackPolicy.shouldPrefetchStreams(extremeDataSaverEnabled = false))
        assertFalse(PlaybackPolicy.shouldFetchStoryboard(extremeDataSaverEnabled = true))
        assertEquals(350_000, PlaybackPolicy.maxVideoBitrateBps(extremeDataSaverEnabled = true))
        assertEquals(Int.MAX_VALUE, PlaybackPolicy.maxVideoBitrateBps(extremeDataSaverEnabled = false))
    }
}
