package com.metube.player

import com.metube.player.data.local.LibraryStore
import com.metube.player.data.network.FeedPage
import com.metube.player.data.network.YouTubeVideoExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchUnitTest {

    @Test
    fun libraryStore_searchHistory_dedupsSanitizesAndClears() {
        LibraryStore.clearSearchHistory()
        LibraryStore.addSearchQuery("kotlin compose")
        LibraryStore.addSearchQuery("media3 dash\u202E")
        LibraryStore.addSearchQuery("Kotlin Compose") // case-insensitive dedup moves to top

        val hist = LibraryStore.searchHistory.value
        assertEquals(2, hist.size)
        assertEquals("Kotlin Compose", hist[0])
        assertEquals("media3 dash", hist[1])

        LibraryStore.removeSearchQuery("media3 dash")
        assertEquals(1, LibraryStore.searchHistory.value.size)

        LibraryStore.clearSearchHistory()
        assertTrue(LibraryStore.searchHistory.value.isEmpty())
    }

    @Test
    fun youtubeExtractor_extractsDirectVideoIdsFromAllUrlForms() {
        assertEquals("dQw4w9WgXcQ", YouTubeVideoExtractor.extractVideoIdFromUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeVideoExtractor.extractVideoIdFromUrl("https://youtu.be/dQw4w9WgXcQ?t=42"))
        assertEquals("dQw4w9WgXcQ", YouTubeVideoExtractor.extractVideoIdFromUrl("https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeVideoExtractor.extractVideoIdFromUrl("https://www.youtube.com/live/dQw4w9WgXcQ"))
        assertNull(YouTubeVideoExtractor.extractVideoIdFromUrl("kotlin tutorials"))
    }

    @Test
    fun feedPage_preservesOptionalErrorMessage() {
        val page = FeedPage(videos = emptyList(), continuationToken = null, errorMessage = "Rate-limited")
        assertEquals("Rate-limited", page.errorMessage)
    }
}
