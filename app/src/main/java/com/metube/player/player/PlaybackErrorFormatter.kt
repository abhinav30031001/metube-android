package com.metube.player.player

/**
 * Maps raw InnerTube / ExoPlayer error reasons into friendly YouTube-style messages.
 */
object PlaybackErrorFormatter {

    fun format(rawError: String?): String {
        val raw = rawError?.trim().orEmpty()
        if (raw.isBlank()) return "Something went wrong — tap to retry"
        val lower = raw.lowercase()
        return when {
            lower.contains("age") || lower.contains("confirm your age") ->
                "This video is age-restricted and can't be played without signing in"
            lower.contains("member") || lower.contains("join this channel") ->
                "This video is available to channel members only"
            lower.contains("country") || lower.contains("region") || lower.contains("geo") ->
                "The uploader has not made this video available in your country"
            lower.contains("private") || lower.contains("deleted") || lower.contains("removed") ||
                lower.contains("unavailable") || lower.contains("terminated") ->
                "This video isn't available anymore"
            lower.contains("premiere") || lower.contains("upcoming") || lower.contains("live event will begin") ->
                "This live stream or premiere hasn't started yet"
            lower.contains("offline") || lower.contains("unable to resolve host") || lower.contains("connection") ->
                "You're offline — check your connection or watch Downloads"
            else -> raw
        }
    }
}
