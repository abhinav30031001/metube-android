package com.metube.player.player

import androidx.media3.common.PlaybackException

data class FailoverDecision(
    val action: Action,
    val blameCircuitBreaker: Boolean,
    val markVideoTierFailed: Boolean,
    val backoffMs: Long = 0L
) {
    enum class Action {
        NONE,
        RETRY_SAME_TIER_FRESH,
        FAILOVER_NEXT_TIER,
        DECODER_FALLBACK
    }
}

/**
 * Pure failover decision engine.
 *
 * Rules:
 *  - Decoder errors (DECODER_INIT_FAILED / DECODING_FAILED) -> DECODER_FALLBACK.
 *  - HTTP 403 -> one forceFresh same-tier retry, then failover with breaker blame.
 *  - HTTP 410 -> immediate forceFresh same-tier re-resolve (or failover if already retried).
 *  - HTTP 429, 5xx, ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, or EOF/timeout ->
 *      retry same tier once with backoff, then fail over.
 *  - Bounded at maxFailovers per track per play.
 */
object FailoverEngine {

    fun evaluatePlaybackError(
        errorCode: Int,
        httpStatusCode: Int?,
        isEofOrTimeout: Boolean,
        hasRetriedSameClient: Boolean,
        failoverCount: Int = 0,
        maxFailovers: Int = 2,
        playedLong: Boolean
    ): FailoverDecision {
        if (errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
        ) {
            return FailoverDecision(
                action = FailoverDecision.Action.DECODER_FALLBACK,
                blameCircuitBreaker = false,
                markVideoTierFailed = false
            )
        }

        val isHttp403 = httpStatusCode == 403
        val isHttp410 = httpStatusCode == 410
        val isHttp429 = httpStatusCode == 429
        val isHttp5xx = httpStatusCode != null && httpStatusCode in 500..599
        val isConnFailed = errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        val isBadHttpStatus = (errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) &&
            (isHttp403 || isHttp410 || isHttp429 || isHttp5xx)

        val retryable = isHttp403 || isHttp410 || isHttp429 || isHttp5xx ||
            isConnFailed || isBadHttpStatus || isEofOrTimeout

        if (!retryable) {
            return FailoverDecision(
                action = FailoverDecision.Action.NONE,
                blameCircuitBreaker = false,
                markVideoTierFailed = false
            )
        }

        // Same-tier retry first for 403, 410, 429, 5xx, connection-failed, or EOF/timeout
        if (!hasRetriedSameClient) {
            val backoff = when {
                isHttp429 -> 1_500L
                isHttp5xx || isConnFailed || isEofOrTimeout -> 800L
                else -> 0L
            }
            return FailoverDecision(
                action = FailoverDecision.Action.RETRY_SAME_TIER_FRESH,
                blameCircuitBreaker = false,
                markVideoTierFailed = false,
                backoffMs = backoff
            )
        }

        if (failoverCount >= maxFailovers) {
            return FailoverDecision(
                action = FailoverDecision.Action.NONE,
                blameCircuitBreaker = false,
                markVideoTierFailed = false
            )
        }

        val shouldBlameCircuitBreaker = !playedLong && (isHttp403 || isHttp410 || isHttp429)

        return FailoverDecision(
            action = FailoverDecision.Action.FAILOVER_NEXT_TIER,
            blameCircuitBreaker = shouldBlameCircuitBreaker,
            markVideoTierFailed = true
        )
    }

    fun evaluatePlaybackError(
        errorCode: Int,
        httpStatusCode: Int?,
        isEofOrTimeout: Boolean,
        hasRetriedSameClient: Boolean,
        hasFailedOverCurrentTrack: Boolean,
        playedLong: Boolean
    ): FailoverDecision = evaluatePlaybackError(
        errorCode = errorCode,
        httpStatusCode = httpStatusCode,
        isEofOrTimeout = isEofOrTimeout,
        hasRetriedSameClient = hasRetriedSameClient,
        failoverCount = if (hasFailedOverCurrentTrack) 2 else 0,
        maxFailovers = 2,
        playedLong = playedLong
    )
}
