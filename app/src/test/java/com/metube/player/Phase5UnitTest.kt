package com.metube.player

import com.metube.player.player.MediaCacheKeyFactory
import org.junit.Assert.assertEquals
import org.junit.Test

class Phase5UnitTest {

    @Test
    fun mediaCacheKeyFactory_stripsVolatileParams_andPreservesRange() {
        val u1 = "https://rr1.googlevideo.com/videoplayback?id=abc123&itag=137&expire=1700000&cpn=AAA&rn=1&sig=XYZ"
        val u2 = "https://rr5.googlevideo.com/videoplayback?id=abc123&itag=137&expire=1800000&cpn=BBB&rn=99&sig=UVW"
        val k1 = MediaCacheKeyFactory.buildKey(u1, position = 0L, length = 4194304L)
        val k2 = MediaCacheKeyFactory.buildKey(u2, position = 0L, length = 4194304L)
        assertEquals("abc123|137", k1)
        assertEquals(k1, k2)
    }
}
