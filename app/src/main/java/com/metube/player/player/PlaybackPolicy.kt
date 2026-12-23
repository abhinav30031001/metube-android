package com.metube.player.player

import com.metube.player.data.model.VideoItem

/**
 * Pure-Kotlin playback rules for Phase 1 features:
 * speed clamping/cycling, session restore eligibility, data-saver quality capping,
 * and queue reordering/persistence trimming.
 */
object PlaybackPolicy {

    private val SPEED_PRESETS = listOf(1.0f, 1.25f, 1.5f, 2.0f, 2.5f, 3.0f, 0.75f)

    fun clampSpeed(speed: Float): Float = speed.coerceIn(0.25f, 3.0f)

    fun nextSpeedPreset(current: Float): Float {
        val idx = SPEED_PRESETS.indexOfFirst { kotlin.math.abs(it - current) < 0.05f }
        return if (idx < 0) SPEED_PRESETS.first() else SPEED_PRESETS[(idx + 1) % SPEED_PRESETS.size]
    }

    fun shouldRestoreSession(positionMs: Long, durationMs: Long): Boolean {
        if (positionMs < 5_000L) return false
        if (durationMs > 0L && positionMs >= (durationMs * 0.97).toLong()) return false
        return true
    }

    fun effectiveMaxHeight(
        requestedHeight: Int,
        dataSaverEnabled: Boolean,
        isUnmeteredWifi: Boolean,
        extremeDataSaverEnabled: Boolean = false
    ): Int {
        if (extremeDataSaverEnabled) {
            return minOf(requestedHeight, 240)
        }
        if (dataSaverEnabled && !isUnmeteredWifi) {
            return minOf(requestedHeight, 480)
        }
        return requestedHeight
    }

    fun shouldPrefetchStreams(extremeDataSaverEnabled: Boolean): Boolean = !extremeDataSaverEnabled

    fun shouldFetchStoryboard(extremeDataSaverEnabled: Boolean): Boolean = !extremeDataSaverEnabled

    fun maxVideoBitrateBps(extremeDataSaverEnabled: Boolean): Int =
        if (extremeDataSaverEnabled) 350_000 else Int.MAX_VALUE

    fun reorderQueue(queue: List<VideoItem>, fromIndex: Int, toIndex: Int): List<VideoItem> {
        if (fromIndex !in queue.indices || toIndex !in queue.indices || fromIndex == toIndex) {
            return queue
        }
        val copy = queue.toMutableList()
        val item = copy.removeAt(fromIndex)
        copy.add(toIndex, item)
        return copy
    }

    fun trimQueueForPersistence(queue: List<VideoItem>, maxItems: Int = 50): List<VideoItem> {
        if (maxItems <= 0) return emptyList()
        return queue.distinctBy { it.id }.take(maxItems)
    }
}
