package com.metube.player.data.model

data class VideoItem(
    val id: String,
    val title: String,
    val channelName: String,
    val channelId: String = "",
    val durationSeconds: Int = 0,
    val durationText: String = "",
    val viewCountText: String = "",
    val publishedText: String = "",
    val thumbnailUrl: String = "",
    val isLive: Boolean = false,
    val isDownloaded: Boolean = false,
    val localFilePath: String? = null,
    val qualityLabel: String = "Auto",
    val loudnessDb: Float? = null,
    val channelThumbnailUrl: String = "",
    val isShort: Boolean = false,
    val badges: List<String> = emptyList(),
    val descriptionSnippet: String = "",
    val isUpcoming: Boolean = false
)

data class FeedChip(
    val label: String,
    val continuationToken: String? = null,
    val params: String? = null
)

data class HomeFeedResult(
    val videos: List<VideoItem>,
    val shorts: List<VideoItem> = emptyList(),
    val chips: List<FeedChip> = emptyList(),
    val continuationToken: String? = null,
    val errorMessage: String? = null
)

data class ChannelItem(
    val id: String,
    val name: String,
    val thumbnailUrl: String = "",
    val handle: String = "",
    val subscriberCountText: String = "",
    val videoCountText: String = "",
    val bannerUrl: String = "",
    val description: String = "",
    val verified: Boolean = false
)

data class PlaylistItem(
    val id: String,
    val title: String,
    val channelName: String = "",
    val channelId: String = "",
    val videoCountText: String = "",
    val thumbnailUrl: String = ""
)

data class WatchProgress(
    val videoId: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long = System.currentTimeMillis()
)

data class VideoQualityOption(
    val height: Int,
    val fps: Int,
    val label: String,
    val videoUrl: String,
    val mimeType: String,
    val averageBitrate: Long,
    val codec: String,
    val width: Int = 0,
    val rawHeight: Int = 0,
    val itag: Int = 0
)

data class AudioStreamOption(
    val url: String,
    val mimeType: String,
    val bitrate: Long,
    val trackId: String?,
    val displayName: String,
    val isDefault: Boolean,
    val isDrc: Boolean
)


data class StudioBundle(
    val meta: StudioVideoMeta,
    val qualities: List<VideoQualityOption>,
    val audioFormats: List<AudioStreamOption>,
    val audioTracks: List<com.metube.player.data.network.AudioTrackOption>,
    val hlsUrl: String?,
    val userAgent: String,
    val cpn: String,
    val storyboardSpec: String?,
    val tierId: String
) {
    fun pickAudioStream(
        targetTrackId: String?,
        preferOpus: Boolean = false,
        preferAac: Boolean = false
    ): AudioStreamOption? {
        if (audioFormats.isEmpty()) return null
        val trackPool = if (!targetTrackId.isNullOrBlank()) {
            val wantedLang = targetTrackId.substringBefore('.').lowercase()
            val exact = audioFormats.filter { it.trackId == targetTrackId }
            exact.ifEmpty {
                audioFormats.filter { a ->
                    val tid = a.trackId ?: return@filter false
                    tid.substringBefore('.').lowercase() == wantedLang ||
                        a.displayName.equals(targetTrackId, ignoreCase = true)
                }
            }.ifEmpty { audioFormats }
        } else {
            audioFormats.filter { it.isDefault }.ifEmpty { audioFormats }
        }
        val nonDrc = trackPool.filter { !it.isDrc }.ifEmpty { trackPool }
        val codecFiltered = when {
            preferOpus -> nonDrc.filter { it.mimeType.contains("opus", true) || it.mimeType.contains("webm", true) }
            preferAac -> nonDrc.filter { it.mimeType.contains("mp4", true) || it.mimeType.contains("mp4a", true) }
            else -> nonDrc
        }.ifEmpty { nonDrc }
        return codecFiltered.maxByOrNull { it.bitrate }
    }
}

data class StudioVideoMeta(
    val videoId: String,
    val title: String,
    val channelName: String,
    val channelId: String,
    val durationSeconds: Int,
    val isLive: Boolean,
    val isPrivate: Boolean,
    val playabilityStatus: String,
    val playabilityReason: String?
)

data class CaptionTrack(
    val languageCode: String,
    val name: String,
    val baseUrl: String
)

sealed interface ResolvedVideoStream {
    val tierId: String
    val userAgent: String
    val loudnessDb: Float?
    val captions: List<CaptionTrack>
    val storyboardSpec: String?

    data class MergedProgressive(
        val selectedQuality: VideoQualityOption,
        val availableQualities: List<VideoQualityOption>,
        val audioUrl: String,
        val audioMime: String,
        val audioLabel: String,
        override val tierId: String,
        override val userAgent: String,
        override val loudnessDb: Float? = null,
        override val captions: List<CaptionTrack> = emptyList(),
        override val storyboardSpec: String? = null,
        val downloadAudioUrl: String? = null,
        val downloadAudioMime: String? = null
    ) : ResolvedVideoStream

    data class DashAdaptive(
        val mpdXml: String,
        val availableQualities: List<VideoQualityOption>,
        override val tierId: String,
        override val userAgent: String,
        override val loudnessDb: Float? = null,
        override val captions: List<CaptionTrack> = emptyList(),
        override val storyboardSpec: String? = null
    ) : ResolvedVideoStream

    data class HlsAdaptive(
        val hlsUrl: String,
        val formatLabel: String,
        override val tierId: String,
        override val userAgent: String,
        override val loudnessDb: Float? = null,
        override val captions: List<CaptionTrack> = emptyList(),
        override val storyboardSpec: String? = null
    ) : ResolvedVideoStream
}

data class VideoChapter(
    val title: String,
    val startMs: Long
)

data class CommentItem(
    val id: String,
    val author: String,
    val text: String,
    val publishedText: String = "",
    val likeCountText: String = "",
    val replyCountText: String = "",
    val authorThumbnailUrl: String = "",
    val authorChannelId: String = "",
    val isPinned: Boolean = false,
    val isHearted: Boolean = false,
    val isCreator: Boolean = false,
    val replyToken: String? = null,
    val likeCount: Long = 0L,
    val memberBadge: String = ""
)

data class CommentSortOption(
    val label: String,
    val token: String
)

data class CommentsPage(
    val comments: List<CommentItem>,
    val continuationToken: String? = null,
    val sortOptions: List<CommentSortOption> = emptyList(),
    val commentsDisabled: Boolean = false,
    val errorMessage: String? = null
)

data class VideoDetails(
    val description: String = "",
    val chapters: List<VideoChapter> = emptyList(),
    val likeCountText: String = "",
    val commentCountText: String = "",
    val commentsToken: String? = null,
    val viewCountText: String = "",
    val publishedText: String = "",
    val channelName: String = "",
    val channelId: String = "",
    val channelThumbnailUrl: String = "",
    val subscriberCountText: String = "",
    val channelVerified: Boolean = false
)

data class SponsorSegment(
    val startMs: Long,
    val endMs: Long,
    val category: String
)


data class ChannelTab(
    val title: String,
    val browseId: String,
    val params: String = ""
)

data class CommunityPost(
    val id: String,
    val authorName: String,
    val authorThumbnailUrl: String = "",
    val publishedText: String = "",
    val contentText: String = "",
    val imageUrl: String = "",
    val likeCountText: String = "",
    val commentCountText: String = ""
)

data class ChannelAboutInfo(
    val description: String = "",
    val joinedDateText: String = "",
    val viewCountText: String = "",
    val country: String = "",
    val links: List<Pair<String, String>> = emptyList()
)

data class ChannelPageResult(
    val channel: ChannelItem,
    val tabs: List<ChannelTab> = emptyList(),
    val videos: List<VideoItem> = emptyList(),
    val shorts: List<VideoItem> = emptyList(),
    val playlists: List<PlaylistItem> = emptyList(),
    val communityPosts: List<CommunityPost> = emptyList(),
    val about: ChannelAboutInfo = ChannelAboutInfo(),
    val sortChips: List<FeedChip> = emptyList(),
    val continuationToken: String? = null,
    val errorMessage: String? = null
)


sealed interface SearchResultItem {
    val stableKey: String
    data class VideoResult(val video: VideoItem) : SearchResultItem {
        override val stableKey: String get() = "v_${video.id}"
    }
    data class ChannelResult(val channel: ChannelItem) : SearchResultItem {
        override val stableKey: String get() = "c_${channel.id}_${channel.name}"
    }
    data class PlaylistResult(val playlist: PlaylistItem) : SearchResultItem {
        override val stableKey: String get() = "p_${playlist.id}"
    }
    data class ShortsShelfResult(val shorts: List<VideoItem>) : SearchResultItem {
        override val stableKey: String get() = "s_${shorts.firstOrNull()?.id ?: "empty"}"
    }
}

data class SearchResultPage(
    val items: List<SearchResultItem>,
    val continuationToken: String? = null,
    val errorMessage: String? = null,
    val spellcheckCorrection: String? = null
)

data class TranscriptLine(
    val startMs: Long,
    val text: String
)
