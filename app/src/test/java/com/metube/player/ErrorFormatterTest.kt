package com.metube.player

import com.metube.player.player.ErrorFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorFormatterTest {

    @Test
    fun `maps 403 and offline errors to friendly messages`() {
        val f403 = ErrorFormatter.format("HTTP 403 — client rejected")
        assertEquals("Source temporarily blocked", f403.title)
        assertTrue(f403.detail.contains("Try another source"))

        val fOff = ErrorFormatter.format("No network connection")
        assertEquals("You're offline", fOff.title)
    }

    @Test
    fun `buildDiagnosticsText redacts URLs`() {
        val diag = ErrorFormatter.buildDiagnosticsText(
            videoId = "dQw4w9WgXcQ",
            rawError = "Failed fetching https://example.com/secret?token=123",
            tierId = "VISIONOS",
            qualityLabel = "1080p"
        )
        assertTrue(diag.contains("dQw4w9WgXcQ"))
        assertTrue(diag.contains("VISIONOS"))
        assertFalse(diag.contains("secret?token=123"))
        assertTrue(diag.contains("[redacted-url]"))
    }
}
