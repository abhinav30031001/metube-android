package com.metube.player.data.network

import com.metube.player.data.model.VideoItem

/**
 * Pure-Kotlin filtering helpers for Phase 2 smarter feeds:
 * - Home "Hide watched" filtering
 * - Subscriptions "New only" upload filtering
 * - Background subscription notification deduplication
 */
object FeedFilterPolicy {

    fun filterUnwatchedHome(
        videos: List<VideoItem>,
        hideWatched: Boolean,
        watchedIds: Set<String>,
        watchProgress: Map<String, Float>
    ): List<VideoItem> {
        if (!hideWatched) return videos
        return videos.filter { v ->
            val prog = watchProgress[v.id] ?: 0f
            v.id !in watchedIds && prog < 0.90f
        }
    }

    fun isNewUpload(video: VideoItem, watchedIds: Set<String>): Boolean {
        if (video.id in watchedIds) return false
        val pub = video.publishedText.trim().lowercase()
        if (pub.isBlank()) return true
        if (pub.contains("minute") || pub.contains("hour") || pub.contains("today") || pub.contains("yesterday") || pub.contains("streamed")) {
            return true
        }
        val daysMatch = Regex("""(\d+)\s+day""").find(pub)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (daysMatch != null) return daysMatch <= 7
        return false
    }

    fun filterNewUploads(videos: List<VideoItem>, watchedIds: Set<String>): List<VideoItem> {
        return videos.filter { isNewUpload(it, watchedIds) }
    }

    fun findNewUploadCandidates(
        latestVideos: List<VideoItem>,
        alreadyNotifiedIds: Set<String>,
        watchedIds: Set<String>,
        maxCount: Int = 3
    ): List<VideoItem> {
        if (maxCount <= 0) return emptyList()
        return latestVideos
            .asSequence()
            .filter { it.id.isNotBlank() && it.id !in alreadyNotifiedIds && it.id !in watchedIds }
            .filter { isNewUpload(it, watchedIds) }
            .take(maxCount)
            .toList()
    }
}
