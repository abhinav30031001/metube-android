package com.metube.player.player

/**
 * Pure-Kotlin mapper turning raw player/network error strings into friendly messages
 * and scrubbed diagnostic summaries for Phase 4.
 */
object ErrorFormatter {

    data class FriendlyError(
        val title: String,
        val detail: String
    )

    fun format(rawError: String?): FriendlyError {
        val raw = rawError?.trim().orEmpty()
        val lower = raw.lowercase()
        return when {
            lower.contains("no network") || lower.contains("offline") -> FriendlyError(
                title = "You're offline",
                detail = "Check your Wi-Fi or mobile data connection, then tap Retry."
            )
            lower.contains("403") || lower.contains("rejected") -> FriendlyError(
                title = "Source temporarily blocked",
                detail = "This stream source returned HTTP 403. Tap 'Try another source' to switch tiers."
            )
            lower.contains("410") || lower.contains("expired") -> FriendlyError(
                title = "Stream link expired",
                detail = "The playback link timed out. Tap 'Try another source' to refresh it."
            )
            lower.contains("codec") || lower.contains("decoder") || lower.contains("format") -> FriendlyError(
                title = "Unsupported video format",
                detail = "Your device couldn't decode this stream. Try another source for a compatible format."
            )
            lower.contains("timeout") || lower.contains("timed out") -> FriendlyError(
                title = "Connection timed out",
                detail = "The server took too long to respond. Tap Retry or switch sources."
            )
            else -> FriendlyError(
                title = "Couldn't play this video",
                detail = if (raw.isBlank()) "Something went wrong loading the stream. Try another source."
                else "Playback ran into an issue ($raw). Try another source."
            )
        }
    }

    fun buildDiagnosticsText(
        videoId: String,
        rawError: String?,
        tierId: String?,
        qualityLabel: String
    ): String {
        val cleanErr = rawError?.take(180)?.replace(Regex("https?://\\S+"), "[redacted-url]") ?: "none"
        return buildString {
            appendLine("MeTube Playback Diagnostics")
            appendLine("Video ID: $videoId")
            appendLine("Tier: ${tierId ?: "unknown"}")
            appendLine("Quality: $qualityLabel")
            append("Error: $cleanErr")
        }
    }
}
