package com.metube.player

import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.FeedFilterPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedFilterPolicyTest {

    private fun vid(id: String, pub: String = "") = VideoItem(id = id, title = "Title $id", channelName = "Channel", publishedText = pub)

    @Test
    fun `filterUnwatchedHome keeps all when toggle is off`() {
        val list = listOf(vid("a"), vid("b"))
        val out = FeedFilterPolicy.filterUnwatchedHome(list, hideWatched = false, watchedIds = setOf("a"), watchProgress = emptyMap())
        assertEquals(2, out.size)
    }

    @Test
    fun `filterUnwatchedHome drops watched and 90pct completed videos`() {
        val list = listOf(vid("a"), vid("b"), vid("c"))
        val out = FeedFilterPolicy.filterUnwatchedHome(
            list,
            hideWatched = true,
            watchedIds = setOf("a"),
            watchProgress = mapOf("b" to 0.95f, "c" to 0.40f)
        )
        assertEquals(listOf("c"), out.map { it.id })
    }

    @Test
    fun `isNewUpload matches recent unwatched uploads only`() {
        assertTrue(FeedFilterPolicy.isNewUpload(vid("a", "3 hours ago"), emptySet()))
        assertTrue(FeedFilterPolicy.isNewUpload(vid("b", "5 days ago"), emptySet()))
        assertFalse(FeedFilterPolicy.isNewUpload(vid("c", "2 weeks ago"), emptySet()))
        assertFalse(FeedFilterPolicy.isNewUpload(vid("d", "1 hour ago"), setOf("d")))
    }

    @Test
    fun `findNewUploadCandidates skips notified and caps maxCount`() {
        val list = listOf(
            vid("a", "1 hour ago"),
            vid("b", "2 hours ago"),
            vid("c", "3 hours ago"),
            vid("d", "4 hours ago")
        )
        val out = FeedFilterPolicy.findNewUploadCandidates(
            latestVideos = list,
            alreadyNotifiedIds = setOf("a"),
            watchedIds = setOf("b"),
            maxCount = 2
        )
        assertEquals(listOf("c", "d"), out.map { it.id })
    }
}
