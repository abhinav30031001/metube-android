package com.metube.player.player

import androidx.media3.common.C

/**
 * Pure-Kotlin chunked Range planner for resilient googlevideo.com streaming.
 * Splits unbounded or large Media3 reads into bounded 4 MB chunks so mid-stream
 * server throttles/drops resume cleanly from the last received byte.
 */
object ChunkedRangePlanner {
    const val DEFAULT_CHUNK_SIZE_BYTES = 4L * 1024L * 1024L // 4 MB

    /**
     * Returns (chunkStart, chunkLength) for the next HTTP Range request.
     * Both values are >= 0; chunkLength is capped at [chunkSizeBytes].
     */
    fun nextChunkRange(
        currentPos: Long,
        requestedEndExclusive: Long,
        chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
    ): Pair<Long, Long> {
        val safePos = currentPos.coerceAtLeast(0L)
        val safeChunk = chunkSizeBytes.coerceAtLeast(1L)
        if (requestedEndExclusive == C.LENGTH_UNSET.toLong() || requestedEndExclusive < 0L) {
            return safePos to safeChunk
        }
        val remaining = (requestedEndExclusive - safePos).coerceAtLeast(0L)
        return safePos to minOf(safeChunk, remaining)
    }

    /**
     * If a server returns HTTP 200 (full body from byte 0) for a Range request starting
     * at [requestedStart] > 0, returns how many leading bytes must be discarded.
     */
    fun bytesToSkipFor200(responseCode: Int, requestedStart: Long): Long {
        return if (responseCode == 200 && requestedStart > 0L) requestedStart else 0L
    }
}
