package com.metube.player

import com.metube.player.data.model.VideoItem
import com.metube.player.ui.viewmodel.ShortsNavigationSeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase7ShortsTest {

    @Test
    fun `ShortsNavigationSeed stores, clamps index, and consumes once`() {
        val list = listOf(
            VideoItem("sh111111111", "Short 1", "Ch1", isShort = true),
            VideoItem("sh222222222", "Short 2", "Ch2", isShort = true)
        )
        ShortsNavigationSeed.set(list, 5)
        val (consumed, idx) = ShortsNavigationSeed.consume()
        assertEquals(2, consumed.size)
        assertEquals(1, idx)

        // Second consume is empty
        val (second, secondIdx) = ShortsNavigationSeed.consume()
        assertTrue(second.isEmpty())
        assertEquals(0, secondIdx)
    }
}
