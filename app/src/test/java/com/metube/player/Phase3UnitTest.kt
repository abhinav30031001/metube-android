package com.metube.player

import com.metube.player.data.network.CodecCapabilityChecker
import com.metube.player.data.network.DeviceCodecSupport
import com.metube.player.data.network.EffectiveQualityPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3UnitTest {

    @Test
    fun codecCapabilityChecker_skipsUnsupportedVp9Av1And60fps_andHonorsPreferH264() {
        val noVp9NoAv1 = DeviceCodecSupport(
            hasHwAvc = true,
            hasHwVp9 = false,
            hasHwAv1 = false,
            supports60Fps = false
        )
        assertTrue(CodecCapabilityChecker.isFormatSupported("video/mp4; codecs=\"avc1.640028\"", 1080, 30, false, noVp9NoAv1))
        assertFalse(CodecCapabilityChecker.isFormatSupported("video/webm; codecs=\"vp9\"", 1080, 30, false, noVp9NoAv1))
        assertFalse(CodecCapabilityChecker.isFormatSupported("video/mp4; codecs=\"av01.0.08M.08\"", 1080, 30, false, noVp9NoAv1))
        assertFalse(CodecCapabilityChecker.isFormatSupported("video/mp4; codecs=\"avc1.640028\"", 1080, 60, false, noVp9NoAv1))

        val allHw = DeviceCodecSupport(hasHwAvc = true, hasHwVp9 = true, hasHwAv1 = true, maxVp9Height = 2160, maxAv1Height = 1080, supports60Fps = true)
        assertTrue(CodecCapabilityChecker.isFormatSupported("video/webm; codecs=\"vp9\"", 1440, 60, false, allHw))
        assertFalse(CodecCapabilityChecker.isFormatSupported("video/webm; codecs=\"vp9\"", 1440, 60, true, allHw))
    }

    @Test
    fun effectiveQualityPlanner_capsByNetworkAndPlayerSize_unlessUserOverrode() {
        assertEquals(1080, EffectiveQualityPlanner.computeMaxHeight(isUnmeteredWifi = true, isExpanded = true, userOverrideHeight = null))
        assertEquals(720, EffectiveQualityPlanner.computeMaxHeight(isUnmeteredWifi = false, isExpanded = true, userOverrideHeight = null))
        assertEquals(480, EffectiveQualityPlanner.computeMaxHeight(isUnmeteredWifi = true, isExpanded = false, userOverrideHeight = null))
        assertEquals(1440, EffectiveQualityPlanner.computeMaxHeight(isUnmeteredWifi = false, isExpanded = false, userOverrideHeight = 1440))
    }
}
