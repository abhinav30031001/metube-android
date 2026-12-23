package com.metube.player.player

/**
 * Pure-Kotlin byte-progress stall detector.
 * Slow-but-progressing downloads keep waiting; only true zero-progress stalls
 * exceeding [stallThresholdMs] while buffering are flagged as stalled.
 */
class StallDetector(
    private val stallThresholdMs: Long = DEFAULT_STALL_THRESHOLD_MS
) {
    companion object {
        const val DEFAULT_STALL_THRESHOLD_MS = 15_000L
    }

    @Volatile private var totalBytesReceived: Long = 0L
    @Volatile private var lastProgressAtMs: Long = 0L
    @Volatile private var bufferingStartedAtMs: Long = 0L
    @Volatile private var isBuffering: Boolean = false

    @Synchronized
    fun reset(nowMs: Long = System.currentTimeMillis()) {
        totalBytesReceived = 0L
        lastProgressAtMs = nowMs
        bufferingStartedAtMs = 0L
        isBuffering = false
    }

    @Synchronized
    fun onBufferingChanged(buffering: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (buffering && !isBuffering) {
            bufferingStartedAtMs = nowMs
            if (lastProgressAtMs == 0L) lastProgressAtMs = nowMs
        } else if (!buffering) {
            bufferingStartedAtMs = 0L
        }
        isBuffering = buffering
    }

    @Synchronized
    fun recordBytes(bytes: Long, nowMs: Long = System.currentTimeMillis()) {
        if (bytes > 0L) {
            totalBytesReceived += bytes
            lastProgressAtMs = nowMs
        }
    }

    @Synchronized
    fun isStalled(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isBuffering) return false
        val bufferingElapsed = nowMs - bufferingStartedAtMs
        val sinceLastByte = nowMs - lastProgressAtMs
        return bufferingElapsed >= stallThresholdMs && sinceLastByte >= stallThresholdMs
    }

    @Synchronized
    fun msSinceLastProgress(nowMs: Long = System.currentTimeMillis()): Long {
        if (lastProgressAtMs == 0L) return 0L
        return (nowMs - lastProgressAtMs).coerceAtLeast(0L)
    }

    fun getTotalBytes(): Long = totalBytesReceived
}
