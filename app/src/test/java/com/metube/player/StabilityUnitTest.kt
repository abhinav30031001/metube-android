package com.metube.player

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import com.metube.player.player.ChunkedRangePlanner
import com.metube.player.player.FailoverDecision
import com.metube.player.player.FailoverEngine
import com.metube.player.player.StallDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityUnitTest {

    // --- 1. FailoverEngine decisions ---

    @Test
    fun http403_triggersOneSameTierRetry_thenFailoverWithBreakerBlame() {
        val first = FailoverEngine.evaluatePlaybackError(
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            httpStatusCode = 403,
            isEofOrTimeout = false,
            hasRetriedSameClient = false,
            failoverCount = 0,
            maxFailovers = 2,
            playedLong = false
        )
        assertEquals(FailoverDecision.Action.RETRY_SAME_TIER_FRESH, first.action)
        assertFalse(first.blameCircuitBreaker)

        val second = FailoverEngine.evaluatePlaybackError(
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            httpStatusCode = 403,
            isEofOrTimeout = false,
            hasRetriedSameClient = true,
            failoverCount = 0,
            maxFailovers = 2,
            playedLong = false
        )
        assertEquals(FailoverDecision.Action.FAILOVER_NEXT_TIER, second.action)
        assertTrue(second.blameCircuitBreaker)
        assertTrue(second.markVideoTierFailed)
    }

    @Test
    fun eofOrTimeout_failsOverWithoutBlamingBreaker_andRespectsMaxFailovers() {
        val failover = FailoverEngine.evaluatePlaybackError(
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            httpStatusCode = null,
            isEofOrTimeout = true,
            hasRetriedSameClient = true,
            failoverCount = 1,
            maxFailovers = 2,
            playedLong = false
        )
        assertEquals(FailoverDecision.Action.FAILOVER_NEXT_TIER, failover.action)
        assertFalse(failover.blameCircuitBreaker)

        val capped = FailoverEngine.evaluatePlaybackError(
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            httpStatusCode = null,
            isEofOrTimeout = true,
            hasRetriedSameClient = true,
            failoverCount = 2,
            maxFailovers = 2,
            playedLong = false
        )
        assertEquals(FailoverDecision.Action.NONE, capped.action)
    }

    // --- 2. ChunkedRangePlanner ---

    @Test
    fun chunkedRangePlanner_splitsUnboundedAndBoundedRequests() {
        val chunkSize = ChunkedRangePlanner.DEFAULT_CHUNK_SIZE_BYTES
        val (s1, l1) = ChunkedRangePlanner.nextChunkRange(0L, C.LENGTH_UNSET.toLong())
        assertEquals(0L, s1)
        assertEquals(chunkSize, l1)

        val (s2, l2) = ChunkedRangePlanner.nextChunkRange(chunkSize, chunkSize + 500_000L)
        assertEquals(chunkSize, s2)
        assertEquals(500_000L, l2)
    }

    @Test
    fun chunkedRangePlanner_computesSkipFor200OnRangedRequest() {
        assertEquals(123_456L, ChunkedRangePlanner.bytesToSkipFor200(200, 123_456L))
        assertEquals(0L, ChunkedRangePlanner.bytesToSkipFor200(206, 123_456L))
        assertEquals(0L, ChunkedRangePlanner.bytesToSkipFor200(200, 0L))
    }

    // --- 3. StallDetector ---

    @Test
    fun stallDetector_slowProgressDoesNotStall_zeroProgressPastThresholdStalls() {
        val detector = StallDetector(stallThresholdMs = 15_000L)
        detector.reset(nowMs = 1_000L)
        detector.onBufferingChanged(true, nowMs = 1_000L)

        // Slow byte progress at 10s -> not stalled even at 20s
        detector.recordBytes(1024L, nowMs = 11_000L)
        assertFalse(detector.isStalled(nowMs = 20_000L))

        // 15s after last byte (11_000 + 15_000 = 26_000) -> stalled
        assertTrue(detector.isStalled(nowMs = 26_000L))
    }
}
