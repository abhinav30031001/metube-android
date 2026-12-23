package com.metube.player

import com.metube.player.player.PlaybackErrorFormatter
import org.junit.Assert.assertEquals
import org.junit.Test

class Phase8PolishTest {

    @Test
    fun `PlaybackErrorFormatter maps YouTube edge cases to friendly messages`() {
        assertEquals(
            "This video is age-restricted and can't be played without signing in",
            PlaybackErrorFormatter.format("LOGIN_REQUIRED: Confirm your age")
        )
        assertEquals(
            "This video is available to channel members only",
            PlaybackErrorFormatter.format("Join this channel to get access to members-only content")
        )
        assertEquals(
            "The uploader has not made this video available in your country",
            PlaybackErrorFormatter.format("Blocked in your country (geo-restricted)")
        )
        assertEquals(
            "This video isn't available anymore",
            PlaybackErrorFormatter.format("Video unavailable: This video has been removed")
        )
        assertEquals(
            "This live stream or premiere hasn't started yet",
            PlaybackErrorFormatter.format("Premiere will begin in 30 minutes")
        )
        assertEquals(
            "You're offline — check your connection or watch Downloads",
            PlaybackErrorFormatter.format("Unable to resolve host www.youtube.com")
        )
    }
}
