package com.metube.player.studio

import com.metube.player.data.model.VideoItem

enum class StudioMode(val label: String) {
    TRIM_CLIP("Trim & Clip"),
    SHORTS_9_16("9:16 Short"),
    BULK_PLAYLIST("Bulk & ZIP"),
    CREATOR_TOOLS("Creator Tools"),
    EXPORTS("Exports")
}

enum class ExportFormat(
    val label: String,
    val extension: String,
    val mimeType: String,
    val isAudioOnly: Boolean
) {
    MP4("MP4", "mp4", "video/mp4", false),
    WEBM("WebM", "webm", "video/webm", false),
    M4A("M4A", "m4a", "audio/mp4", true),
    OGG("OGG", "ogg", "audio/ogg", true),
    OPUS("Opus", "opus", "audio/ogg", true),
    WAV("WAV", "wav", "audio/wav", true),
    GIF("GIF", "gif", "image/gif", false)
}

enum class ExportQuality(val label: String, val maxHeight: Int) {
    Q_2160P("4K 2160p", 2160),
    Q_1440P("2K 1440p", 1440),
    Q_1080P("1080p", 1080),
    Q_720P("720p", 720),
    Q_480P("480p", 480),
    Q_360P("360p", 360)
}

enum class ShortsLayoutMode(val label: String) {
    CROP_FILL("Crop Fill (9:16)"),
    FIT_LETTERBOX("Fit Frame (9:16)")
}

enum class TextOverlayPosition(
    val label: String,
    val bgAnchorY: Float,
    val overlayAnchorY: Float
) {
    TOP("Top", 0.80f, 1.0f),
    CENTER("Center", 0.0f, 0.0f),
    BOTTOM("Bottom", -0.68f, -1.0f)
}

enum class TextOverlaySize(val label: String, val pxOn720p: Float, val previewSp: Int) {
    COMPACT("Compact", 24f, 11),
    MEDIUM("Medium", 32f, 14),
    LARGE("Large", 42f, 17)
}

enum class TextOverlayStyle(val label: String) {
    SHADOW("Shadow"),
    DARK_PILL("Dark Pill")
}

enum class CompressPreset(val label: String, val maxHeight: Int, val targetBitrateBps: Int) {
    LIGHT_720P("Light (720p)", 720, 2_200_000),
    BALANCED_480P("Balanced (480p)", 480, 1_100_000),
    COMPACT_360P("Compact (360p)", 360, 600_000)
}

enum class BulkItemStatus {
    PENDING,
    DOWNLOADING,
    DONE,
    FAILED
}

data class BulkQueueItem(
    val video: VideoItem,
    val selected: Boolean = true,
    val status: BulkItemStatus = BulkItemStatus.PENDING,
    val progress: Float = 0f,
    val localPath: String? = null,
    val error: String? = null
)

data class StudioExportItem(
    val id: String,
    val title: String,
    val filePath: String,
    val extension: String,
    val mimeType: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val createdAtMs: Long,
    val sourceVideoId: String? = null
)

data class SpectrumStats(
    val lowBandEnergy: Float,
    val midBandEnergy: Float,
    val highBandEnergy: Float,
    val peakDb: Float,
    val rmsDb: Float,
    val waveformBars: List<Float>
)

data class AiMusicAnalysisResult(
    val aiLikelihoodPercent: Int,
    val verdict: String,
    val spectralFlatness: Float,
    val rhythmRegularity: Float,
    val dynamicRangeDb: Float,
    val harmonicStability: Float,
    val summary: String
)

object StudioLimits {
    const val MAX_CLIP_DURATION_MS: Long = 60L * 60L * 1000L // 60 minutes per VideoLimit spec
}


enum class CutMode(val label: String) {
    EXACT("Exact Cut"),
    FAST("Fast (Keyframe)")
}

enum class ContainerType(val extension: String, val mimeType: String) {
    MP4("mp4", "video/mp4"),
    WEBM("webm", "video/webm"),
    OGG("ogg", "audio/ogg"),
    WAV("wav", "audio/wav"),
    GIF("gif", "image/gif"),
    UNKNOWN("bin", "application/octet-stream")
}

object StudioFormatMatrix {
    fun isWebmValidFor(
        quality: com.metube.player.data.model.VideoQualityOption?,
        audioFormats: List<com.metube.player.data.model.AudioStreamOption>
    ): Boolean {
        val vWebm = quality?.mimeType?.contains("webm", ignoreCase = true) == true
        val aWebm = audioFormats.any {
            it.mimeType.contains("webm", ignoreCase = true) || it.mimeType.contains("opus", ignoreCase = true)
        }
        return vWebm && aWebm
    }

    fun needsTranscodeForMp4(quality: com.metube.player.data.model.VideoQualityOption?): Boolean {
        if (quality == null) return false
        return !quality.codec.equals("H.264", ignoreCase = true) &&
            !quality.mimeType.contains("avc", ignoreCase = true)
    }

    fun pickGifSource(qualities: List<com.metube.player.data.model.VideoQualityOption>): com.metube.player.data.model.VideoQualityOption? {
        if (qualities.isEmpty()) return null
        val sortedAsc = qualities.sortedBy { it.height }
        return sortedAsc.firstOrNull { it.height >= 480 } ?: sortedAsc.last()
    }

    fun targetBitrateFor(height: Int, sourceBitrate: Long): Int {
        if (sourceBitrate > 250_000L) {
            return sourceBitrate.coerceIn(450_000L, 45_000_000L).toInt()
        }
        return when {
            height >= 2160 -> 22_000_000
            height >= 1440 -> 12_000_000
            height >= 1080 -> 6_500_000
            height >= 720 -> 3_200_000
            height >= 480 -> 1_400_000
            else -> 750_000
        }
    }
}
