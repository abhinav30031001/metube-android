package com.metube.player.data.network

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.metube.player.data.model.CaptionTrack
import com.metube.player.data.model.VideoQualityOption

/**
 * Selects hardware-friendly progressive video streams (H.264 / VP9) across all resolutions
 * (360p, 480p, 720p60, 1080p60, 1440p60, 2160p60) and extracts WebVTT caption tracks.
 */
object VideoFormatPicker {

    @Volatile
    var preferH264: Boolean = false

    private fun codecPriority(mime: String): Int {
        val m = mime.lowercase()
        return when {
            m.contains("avc1") -> 3   // Universal hardware decode, best battery efficiency
            m.contains("vp9") || m.contains("vp09") -> 2 // Required for 1440p/4K hardware decode
            m.contains("av01") -> 1   // Avoid software AV1 fallback unless needed
            else -> 0
        }
    }

    private fun codecLabel(mime: String): String {
        val m = mime.lowercase()
        return when {
            m.contains("avc1") -> "H.264"
            m.contains("vp9") || m.contains("vp09") -> "VP9"
            m.contains("av01") -> "AV1"
            else -> "Video"
        }
    }

    fun extractQualityOptions(adaptiveFormats: JsonArray): List<VideoQualityOption> {
        val bestByHeight = linkedMapOf<Int, VideoQualityOption>()

        for (el in adaptiveFormats) {
            val f = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val mime = f.get("mimeType")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            if (!mime.startsWith("video/")) continue

            val url = f.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: continue
            if (!UrlPolicy.isAllowed(url, PolicyScope.STREAM)) continue

            val rawHeight = AudioFormatPicker.longOf(f, "height").toInt()
            val width = AudioFormatPicker.longOf(f, "width").toInt()
            val height = if (width > 0 && rawHeight > 0) minOf(width, rawHeight) else rawHeight
            if (height < 144) continue

            val fps = AudioFormatPicker.longOf(f, "fps").toInt().coerceAtLeast(30)
            if (!CodecCapabilityChecker.isFormatSupportedForDevice(mime, width, rawHeight, fps, preferH264Only = preferH264)) {
                continue
            }
            val avgBitrate = AudioFormatPicker.longOf(f, "averageBitrate")
                .takeIf { it > 0L } ?: AudioFormatPicker.longOf(f, "bitrate")
            val itag = AudioFormatPicker.longOf(f, "itag").toInt()

            val label = if (fps >= 48) "${height}p${fps}" else "${height}p"
            val candidate = VideoQualityOption(
                height = height,
                fps = fps,
                label = label,
                videoUrl = url,
                mimeType = mime.substringBefore(";"),
                averageBitrate = avgBitrate,
                codec = codecLabel(mime),
                width = width,
                rawHeight = rawHeight,
                itag = itag
            )

            val existing = bestByHeight[height]
            if (existing == null) {
                bestByHeight[height] = candidate
            } else {
                val newPref = codecPriority(mime)
                val oldPref = when (existing.codec) {
                    "H.264" -> 3
                    "VP9" -> 2
                    "AV1" -> 1
                    else -> 0
                }
                // Prefer higher fps, then hardware-friendly codec (H.264 > VP9 > AV1), then higher bitrate
                val newWins = when {
                    candidate.fps != existing.fps -> candidate.fps > existing.fps
                    newPref != oldPref -> newPref > oldPref
                    else -> candidate.averageBitrate > existing.averageBitrate
                }
                if (newWins) {
                    bestByHeight[height] = candidate
                }
            }
        }

        return bestByHeight.values.sortedByDescending { it.height }
    }


    /**
     * Studio helper: returns all device-supported quality/codec variants without collapsing
     * H.264 vs VP9 at the same resolution so Studio can offer both MP4-copy and WebM paths.
     */
    fun extractAllQualityOptions(adaptiveFormats: JsonArray): List<VideoQualityOption> {
        val byKey = linkedMapOf<String, VideoQualityOption>()
        for (el in adaptiveFormats) {
            val f = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val mime = f.get("mimeType")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            if (!mime.startsWith("video/")) continue
            val url = f.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: continue
            if (!UrlPolicy.isAllowed(url, PolicyScope.STREAM)) continue
            val rawHeight = AudioFormatPicker.longOf(f, "height").toInt()
            val width = AudioFormatPicker.longOf(f, "width").toInt()
            val height = if (width > 0 && rawHeight > 0) minOf(width, rawHeight) else rawHeight
            if (height < 144) continue
            val fps = AudioFormatPicker.longOf(f, "fps").toInt().coerceAtLeast(30)
            if (!CodecCapabilityChecker.isFormatSupportedForDevice(mime, width, rawHeight, fps, preferH264Only = false)) {
                continue
            }
            val avgBitrate = AudioFormatPicker.longOf(f, "averageBitrate")
                .takeIf { it > 0L } ?: AudioFormatPicker.longOf(f, "bitrate")
            val itag = AudioFormatPicker.longOf(f, "itag").toInt()
            val codec = codecLabel(mime)
            val label = if (fps >= 48) "${height}p${fps}" else "${height}p"
            val candidate = VideoQualityOption(
                height = height,
                fps = fps,
                label = label,
                videoUrl = url,
                mimeType = mime.substringBefore(";"),
                averageBitrate = avgBitrate,
                codec = codec,
                width = width,
                rawHeight = rawHeight,
                itag = itag
            )
            val key = "${height}_${fps}_${codec}"
            val prev = byKey[key]
            if (prev == null || candidate.averageBitrate > prev.averageBitrate) {
                byKey[key] = candidate
            }
        }
        return byKey.values.sortedWith(
            compareByDescending<VideoQualityOption> { it.height }
                .thenByDescending { it.fps }
                .thenByDescending { codecPriority(it.mimeType) }
        )
    }

    fun pickForTargetHeight(
        qualities: List<VideoQualityOption>,
        preferredMaxHeight: Int = 1080
    ): VideoQualityOption? {
        if (qualities.isEmpty()) return null
        val sortedDesc = qualities.sortedByDescending { it.height }
        return sortedDesc.firstOrNull { it.height <= preferredMaxHeight } ?: sortedDesc.last()
    }

    fun extractCaptions(root: JsonObject): List<CaptionTrack> {
        val list = mutableListOf<CaptionTrack>()
        try {
            val tracks = root.getAsJsonObject("captions")
                ?.getAsJsonObject("playerCaptionsTracklistRenderer")
                ?.getAsJsonArray("captionTracks") ?: return emptyList()

            for (el in tracks) {
                val t = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val baseUrl = t.get("baseUrl")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                if (!UrlPolicy.isAllowed(baseUrl, PolicyScope.STREAM) &&
                    !baseUrl.startsWith("https://www.youtube.com/api/timedtext")) {
                    continue
                }
                val lang = t.get("languageCode")?.takeIf { it.isJsonPrimitive }?.asString ?: "en"
                val nameObj = t.get("name")?.takeIf { it.isJsonObject }?.asJsonObject
                val name = nameObj?.get("simpleText")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: nameObj?.get("runs")?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()
                        ?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("text")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: lang.uppercase()
                val sep = if (baseUrl.contains("?")) "&" else "?"
                list.add(
                    CaptionTrack(
                        languageCode = lang,
                        name = name,
                        baseUrl = if (baseUrl.contains("fmt=")) baseUrl else "${baseUrl}${sep}fmt=vtt"
                    )
                )
            }
        } catch (_: Exception) {}
        return list.distinctBy { it.languageCode }
    }
}
