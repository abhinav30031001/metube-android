package com.metube.player

import com.metube.player.data.network.StoryboardParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase2UnitTest {

    @Test
    fun storyboardParser_parsesSpecAndComputesSheetAndCrop() {
        val spec = "https://i.ytimg.com/sb/dQw4w9WgXcQ/storyboard3_L\$L/\$N.jpg?sqp=abc#48#27#100#10#10#0#default#sig0|160#90#100#5#5#2000#M\$M#sig1"
        val levels = StoryboardParser.parseSpec(spec)
        assertEquals(2, levels.size)

        // At 12,000ms with 2,000ms interval -> frameIndex = 6 -> col = 1, row = 1 on sheet 0
        val tile = StoryboardParser.tileForPosition(levels, positionMs = 12_000L, durationMs = 200_000L)
        assertNotNull(tile)
        assertTrue(tile!!.sheetUrl.contains("/storyboard3_L1/M0.jpg"))
        assertTrue(tile.sheetUrl.contains("sigh=sig1"))
        assertEquals(160, tile.cropLeft)
        assertEquals(90, tile.cropTop)
        assertEquals(160, tile.cropWidth)
        assertEquals(90, tile.cropHeight)
    }
}
