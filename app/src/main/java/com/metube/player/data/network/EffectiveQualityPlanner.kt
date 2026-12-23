package com.metube.player.data.network

/**
 * Pure-Kotlin starting quality cap planner based on network metering and player size.
 */
object EffectiveQualityPlanner {
    fun computeMaxHeight(
        isUnmeteredWifi: Boolean,
        isExpanded: Boolean,
        userOverrideHeight: Int?
    ): Int {
        if (userOverrideHeight != null) return userOverrideHeight
        val networkCap = if (isUnmeteredWifi) 1080 else 720
        val sizeCap = if (isExpanded) 2160 else 480
        return minOf(networkCap, sizeCap)
    }
}
