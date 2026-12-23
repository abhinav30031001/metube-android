package com.metube.player.player

/**
 * Pure-Kotlin caption styling and widget formatting rules for Phase 5.
 */
object CaptionStylePolicy {

    fun clampFontSizeSp(sizeSp: Float): Float = sizeSp.coerceIn(12f, 26f)

    fun clampBgAlpha(alpha: Float): Float = alpha.coerceIn(0f, 0.95f)

    fun formatWidgetSubtitle(channelName: String, progressFrac: Float): String {
        val ch = channelName.ifBlank { "MeTube" }
        val pct = (progressFrac.coerceIn(0f, 1f) * 100).toInt()
        return if (pct in 1..99) "$ch • $pct% watched" else ch
    }
}
