package com.metube.player

import androidx.media3.common.PlaybackException
import com.metube.player.data.model.ResolvedVideoStream
import com.metube.player.data.network.ResolvedStreamCache
import com.metube.player.player.FailoverDecision
import com.metube.player.player.FailoverEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase1UnitTest {

    @Test
    fun failoverEngine_retries429_5xx_andConnectionFailed_withBackoff_thenFailsOver() {
        val d429 = FailoverEngine.evaluatePlaybackError(
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            httpStatusCode = 429,
            isEofOrTimeout = false,
            hasRetriedSameClient = false,
            failoverCount = 0,
            maxFailovers = 2,
            playedLong = false
        )
        assertEquals(FailoverDecision.Action.RETRY_SAME_TIER_FRESH, d429.action)
        assertTrue(d429.backoffMs >= 1000L)

        val d503 = FailoverEngine.evaluatePlaybackError(
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            httpStatusCode = 503,
            isEofOrTimeout = false,
            hasRetriedSameClient = true,
            failoverCount = 0,
            maxFailovers = 2,
            playedLong = false
        )
        assertEquals(FailoverDecision.Action.FAILOVER_NEXT_TIER, d503.action)
        assertFalse(d503.blameCircuitBreaker)

        val dConn = FailoverEngine.evaluatePlaybackError(
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            httpStatusCode = null,
            isEofOrTimeout = false,
            hasRetriedSameClient = false,
            failoverCount = 0,
            maxFailovers = 2,
            playedLong = false
        )
        assertEquals(FailoverDecision.Action.RETRY_SAME_TIER_FRESH, dConn.action)
        assertTrue(dConn.backoffMs > 0L)
    }

    @Test
    fun failoverEngine_decoderErrors_triggerDecoderFallback() {
        val initErr = FailoverEngine.evaluatePlaybackError(
            errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            httpStatusCode = null,
            isEofOrTimeout = false,
            hasRetriedSameClient = false,
            failoverCount = 0,
            maxFailovers = 2,
            playedLong = false
        )
        assertEquals(FailoverDecision.Action.DECODER_FALLBACK, initErr.action)
    }

    @Test
    fun resolvedStreamCache_honorsExpireParam_andInvalidation() {
        ResolvedStreamCache.clear()
        val nowMs = 1_700_000_000_000L
        val expSec = (nowMs / 1000L) + 300L // expires in 5 min
        val stream = ResolvedVideoStream.HlsAdaptive(
            hlsUrl = "https://manifest.googlevideo.com/api/manifest/hls_variant/expire/$expSec?expire=$expSec",
            formatLabel = "Auto (HLS)",
            tierId = "visionos_video_hls",
            userAgent = "UA",
            loudnessDb = null,
            captions = emptyList()
        )
        ResolvedStreamCache.put("dQw4w9WgXcQ", 1080, "prog", stream, nowMs = nowMs)

        // Valid 2 minutes later
        assertNotNull(ResolvedStreamCache.get("dQw4w9WgXcQ", 1080, "prog", nowMs + 120_000L))
        // Expired within 60s safety margin at +4.5 min
        assertNull(ResolvedStreamCache.get("dQw4w9WgXcQ", 1080, "prog", nowMs + 270_000L))

        ResolvedStreamCache.put("dQw4w9WgXcQ", 1080, "prog", stream, nowMs = nowMs)
        ResolvedStreamCache.invalidateVideo("dQw4w9WgXcQ")
        assertNull(ResolvedStreamCache.get("dQw4w9WgXcQ", 1080, "prog", nowMs + 10_000L))
    }
}
