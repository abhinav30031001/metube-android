package com.metube.player

import com.google.gson.JsonParser
import com.metube.player.data.model.ResolvedVideoStream
import com.metube.player.data.network.DashMpdBuilder
import com.metube.player.data.network.ResolvedStreamCache
import com.metube.player.player.MediaCacheKeyFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase6UnitTest {

    @Test
    fun dashMpdBuilder_returnsNullWhenDurationMissingOrZero() {
        val arr = JsonParser.parseString("[]").asJsonArray
        assertNull(DashMpdBuilder.buildMpd(arr, durationSeconds = 0L, cpn = "CPN"))
    }

    @Test
    fun dashMpdBuilder_handlesItagZeroWithoutCollision() {
        val json = """
        [
          {"itag": 0, "url": "https://rr1.googlevideo.com/v720", "mimeType": "video/mp4; codecs=\"avc1.4d401f\"", "bitrate": 1200000, "width": 1280, "height": 720, "fps": 30, "initRange": {"start": "0", "end": "100"}, "indexRange": {"start": "101", "end": "200"}},
          {"itag": 0, "url": "https://rr1.googlevideo.com/v480", "mimeType": "video/mp4; codecs=\"avc1.4d401e\"", "bitrate": 600000, "width": 854, "height": 480, "fps": 30, "initRange": {"start": "0", "end": "100"}, "indexRange": {"start": "101", "end": "200"}},
          {"itag": 140, "url": "https://rr1.googlevideo.com/a140", "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 128000, "initRange": {"start": "0", "end": "100"}, "indexRange": {"start": "101", "end": "200"}}
        ]
        """.trimIndent()
        val mpd = DashMpdBuilder.buildMpd(JsonParser.parseString(json).asJsonArray, durationSeconds = 120L, cpn = "CPN")
        assertNotNull(mpd)
        assertTrue(mpd!!.contains("height=\"720\""))
        assertTrue(mpd.contains("height=\"480\""))
    }

    @Test
    fun resolvedStreamCache_parsesXmlEscapedExpireInDashMpd() {
        val stream = ResolvedVideoStream.DashAdaptive(
            mpdXml = "<MPD><BaseURL>https://rr1.googlevideo.com/videoplayback?id=123&amp;expire=1700000500&amp;cpn=ABC</BaseURL></MPD>",
            availableQualities = emptyList(),
            tierId = "visionos_video_dash",
            userAgent = "UA"
        )
        assertEquals(1700000500L, ResolvedStreamCache.extractMinExpireEpochSec(stream))
    }

    @Test
    fun mediaCacheKeyFactory_returnsNullWhenIdMissing() {
        assertNull(MediaCacheKeyFactory.buildKeyOrNull("https://rr1.googlevideo.com/videoplayback?itag=137"))
        assertEquals("xyz999|140", MediaCacheKeyFactory.buildKeyOrNull("https://rr1.googlevideo.com/videoplayback?id=xyz999&itag=140"))
    }
}
