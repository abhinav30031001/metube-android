package com.metube.player

import com.metube.player.player.CaptionStylePolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class CaptionStylePolicyTest {

    @Test
    fun `clamps caption font size and background alpha`() {
        assertEquals(12f, CaptionStylePolicy.clampFontSizeSp(6f), 0.01f)
        assertEquals(26f, CaptionStylePolicy.clampFontSizeSp(40f), 0.01f)
        assertEquals(0f, CaptionStylePolicy.clampBgAlpha(-0.2f), 0.01f)
        assertEquals(0.95f, CaptionStylePolicy.clampBgAlpha(1.5f), 0.01f)
    }

    @Test
    fun `formats continue watching widget subtitle`() {
        assertEquals("MKBHD • 42% watched", CaptionStylePolicy.formatWidgetSubtitle("MKBHD", 0.42f))
        assertEquals("MeTube", CaptionStylePolicy.formatWidgetSubtitle("", 0f))
    }
}
