package com.metube.player.data.network

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * In-memory ring-buffer diagnostics logger (last 500 entries).
 * All messages pass through DiagnosticSanitizer; never logs full URLs, tokens, or visitorData.
 */
data class DiagnosticEntry(
    val timestampMs: Long,
    val tierId: String,
    val status: String,
    val probeResult: String
) {
    val tag: String
        get() = when {
            tierId in setOf("network", "visionos_video_progressive", "visionos_video_hls", "ios_video_hls", "web_search") ||
                tierId.startsWith("visionos") || tierId.startsWith("ios") -> "network"
            tierId == "media" || status.startsWith("CHUNK") || status.startsWith("HTTP_") -> "media"
            else -> "player"
        }

    val formattedTime: String
        get() = DiagnosticLogger.formatTime(timestampMs)
}

object DiagnosticLogger {
    const val MAX_ENTRIES = 500
    private val entries = ConcurrentLinkedDeque<DiagnosticEntry>()
    private val entryCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    }

    internal fun formatTime(timestampMs: Long): String =
        timeFmt.get()?.format(Date(timestampMs)) ?: ""

    fun log(tierId: String, status: String, probeResult: String) {
        val sanitized = DiagnosticSanitizer.sanitize(probeResult)
        entries.addLast(DiagnosticEntry(System.currentTimeMillis(), tierId, status, sanitized))
        if (entryCount.incrementAndGet() > MAX_ENTRIES) {
            while (entryCount.get() > MAX_ENTRIES) {
                if (entries.pollFirst() != null) entryCount.decrementAndGet() else break
            }
        }
    }

    fun getRecentEntries(tagFilter: String? = null): List<DiagnosticEntry> {
        val list = entries.toList().reversed()
        return if (tagFilter.isNullOrBlank() || tagFilter == "all") list else list.filter { it.tag == tagFilter }
    }

    fun clear() {
        entries.clear()
        entryCount.set(0)
    }
}
