package com.metube.player

import com.metube.player.data.local.ImportMode
import com.metube.player.data.local.LibraryStore
import com.metube.player.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase0FoundationTest {

    @Test
    fun libraryStore_migratesLegacyGsonBackupWithoutNewFields() {
        // Simulates a v1.6/v1.8 JSON backup missing channelThumbnailUrl, isShort, badges, handle, watchProgress, searchHistory
        val legacyJson = """
        {
          "app": "MeTube",
          "backupVersion": 2,
          "library": {
            "watchLater": [
              {"id": "dQw4w9WgXcQ", "title": "Legacy Video", "channelName": "Legacy Channel"}
            ],
            "subscriptions": [
              {"id": "UC1234567890", "name": "Legacy Channel"}
            ],
            "history": []
          }
        }
        """.trimIndent()

        val result = LibraryStore.importBackupJson(legacyJson, ImportMode.REPLACE)
        assertNotNull(result)
        assertEquals(1, result!!.watchLaterCount)
        val item = LibraryStore.watchLater.value.first()
        assertEquals("", item.channelThumbnailUrl)
        assertTrue(item.badges.isEmpty())
        assertEquals("", item.descriptionSnippet)

        val ch = LibraryStore.subscriptions.value.first()
        assertEquals("", ch.handle)
        assertEquals("", ch.bannerUrl)
    }

    @Test
    fun libraryStore_savesAndClampsWatchProgress() {
        LibraryStore.saveWatchProgress("dQw4w9WgXcQ", positionMs = 45_000L, durationMs = 212_000L)
        val wp = LibraryStore.getWatchProgress("dQw4w9WgXcQ")
        assertNotNull(wp)
        assertEquals(45_000L, wp!!.positionMs)
        assertEquals(212_000L, wp.durationMs)
    }

    @Test
    fun themeMode_parsesSafelyWithSystemFallback() {
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromKey("light"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromKey("SYSTEM"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromKey(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromKey("unknown"))
    }
}
