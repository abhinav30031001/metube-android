package com.metube.player

import com.google.gson.JsonParser
import com.metube.player.data.network.DashMpdBuilder
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase4UnitTest {

    @Test
    fun dashMpdBuilder_generatesValidMpdWithSegmentBaseAndInitRange() {
        val sampleJson = """
        [
          {
            "itag": 137,
            "url": "https://rr1.googlevideo.com/videoplayback?id=123&itag=137",
            "mimeType": "video/mp4; codecs=\"avc1.640028\"",
            "bitrate": 2500000,
            "width": 1920,
            "height": 1080,
            "fps": 30,
            "initRange": {"start": "0", "end": "740"},
            "indexRange": {"start": "741", "end": "1200"}
          },
          {
            "itag": 136,
            "url": "https://rr1.googlevideo.com/videoplayback?id=123&itag=136",
            "mimeType": "video/mp4; codecs=\"avc1.4d401f\"",
            "bitrate": 1200000,
            "width": 1280,
            "height": 720,
            "fps": 30,
            "initRange": {"start": "0", "end": "700"},
            "indexRange": {"start": "701", "end": "1100"}
          },
          {
            "itag": 251,
            "url": "https://rr1.googlevideo.com/videoplayback?id=123&itag=251",
            "mimeType": "audio/webm; codecs=\"opus\"",
            "bitrate": 160000,
            "initRange": {"start": "0", "end": "250"},
            "indexRange": {"start": "251", "end": "600"}
          }
        ]
        """.trimIndent()
        val arr = JsonParser.parseString(sampleJson).asJsonArray
        val mpd = DashMpdBuilder.buildMpd(arr, durationSeconds = 212L, cpn = "TESTCPN123")
        assertNotNull(mpd)
        assertTrue(mpd!!.contains("mediaPresentationDuration=\"PT212S\""))
        assertTrue(mpd.contains("<SegmentBase indexRange=\"741-1200\"><Initialization range=\"0-740\"/></SegmentBase>"))
        assertTrue(mpd.contains("itag=137&amp;cpn=TESTCPN123"))
        assertTrue(mpd.contains("contentType=\"audio\""))
    }

    @Test
    fun dashMpdBuilder_returnsNullWhenRangesMissing() {
        val missingRanges = """
        [
          {"itag": 137, "url": "https://rr1.googlevideo.com/videoplayback?id=1", "mimeType": "video/mp4", "height": 1080, "width": 1920}
        ]
        """.trimIndent()
        val arr = JsonParser.parseString(missingRanges).asJsonArray
        assertNull(DashMpdBuilder.buildMpd(arr, 120L, "CPN"))
    }
}
