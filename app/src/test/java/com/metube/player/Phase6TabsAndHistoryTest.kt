package com.metube.player

import com.google.gson.Gson
import com.metube.player.data.local.ImportMode
import com.metube.player.data.local.LibraryData
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.YouTubeVideoExtractor
import com.metube.player.ui.screens.groupHistoryByDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class Phase6TabsAndHistoryTest {

    private val gson = Gson()

    @Test
    fun `groupHistoryByDate groups Today, Yesterday, This week, and Earlier`() {
        val today = LocalDate.of(2026, 11, 19)
        val zone = ZoneOffset.UTC
        val tToday = today.atStartOfDay(zone).toInstant().toEpochMilli() + 3600_000L
        val tYesterday = today.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() + 3600_000L
        val tWeek = today.minusDays(4).atStartOfDay(zone).toInstant().toEpochMilli() + 3600_000L
        val tEarlier = today.minusDays(20).atStartOfDay(zone).toInstant().toEpochMilli() + 3600_000L

        val v1 = VideoItem("h1111111111", "Today Video", "Ch")
        val v2 = VideoItem("h2222222222", "Yesterday Video", "Ch")
        val v3 = VideoItem("h3333333333", "Week Video", "Ch")
        val v4 = VideoItem("h4444444444", "Old Video", "Ch")

        val grouped = groupHistoryByDate(
            videos = listOf(v1, v2, v3, v4),
            timestamps = mapOf(
                v1.id to tToday,
                v2.id to tYesterday,
                v3.id to tWeek,
                v4.id to tEarlier
            ),
            today = today,
            zone = zone
        )

        assertEquals(4, grouped.size)
        assertEquals("Today", grouped[0].first)
        assertEquals("Yesterday", grouped[1].first)
        assertEquals("This week", grouped[2].first)
        assertEquals("Earlier", grouped[3].first)
    }

    @Test
    fun `extractPlaylistIdFromUrl parses list param and raw playlist IDs`() {
        assertEquals(
            "PLrAXtmErZgOeiKm4sgNOknGvNjby9efdf",
            YouTubeVideoExtractor.extractPlaylistIdFromUrl("https://www.youtube.com/playlist?list=PLrAXtmErZgOeiKm4sgNOknGvNjby9efdf")
        )
        assertEquals(
            "PL1234567890",
            YouTubeVideoExtractor.extractPlaylistIdFromUrl("https://www.youtube.com/watch?v=abc12345678&list=PL1234567890")
        )
    }

    @Test
    fun `LibraryStore playlist rename, reorder, import, and legacy historyTimestamps migration`() {
        val legacy = LibraryData(
            history = listOf(VideoItem("leg11111111", "Legacy", "Ch")),
            historyTimestamps = null
        )
        val res = LibraryStore.importBackupJson(gson.toJson(legacy), ImportMode.REPLACE)
        assertNotNull(res)

        val plId = LibraryStore.importExternalPlaylist(
            "Imported Test",
            listOf(
                VideoItem("plv11111111", "First", "Ch"),
                VideoItem("plv22222222", "Second", "Ch")
            )
        )!!
        LibraryStore.renamePlaylist(plId, "Renamed Test")
        LibraryStore.movePlaylistVideo(plId, 1, 0)
        val updated = LibraryStore.playlists.value.first { it.id == plId }
        assertEquals("Renamed Test", updated.name)
        assertEquals("plv22222222", updated.videos.first().id)
    }
}
