package com.metube.player.data.network

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.metube.player.data.model.VideoQualityOption

/**
 * Pure-Kotlin synthetic MPEG-DASH MPD builder from YouTube InnerTube `adaptiveFormats`.
 * Uses SegmentBase + Initialization range so Media3 DashMediaSource can perform real ABR
 * using our existing chunked-Range YoutubeDataSource.
 */
object DashMpdBuilder {

    data class BuildResult(
        val mpdXml: String,
        val qualities: List<VideoQualityOption>
    )

    private data class Rep(
        val id: String,
        val baseUrl: String,
        val mime: String,
        val codecs: String,
        val codecLabel: String,
        val family: String,
        val bandwidth: Long,
        val avgBitrate: Long,
        val width: Int,
        val height: Int,
        val fps: Int,
        val initRange: String,
        val indexRange: String
    )

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun extractCodecs(mimeType: String): String {
        val m = Regex("""codecs="([^"]+)"""").find(mimeType)
        return m?.groupValues?.getOrNull(1) ?: ""
    }

    private fun codecFamily(mimeType: String): String {
        val m = mimeType.lowercase()
        return when {
            m.contains("avc1") || m.contains("avc") -> "h264"
            m.contains("vp9") || m.contains("vp09") -> "vp9"
            m.contains("av01") -> "av1"
            else -> m.substringBefore(";").trim()
        }
    }

    private fun codecLabel(mimeType: String): String {
        val m = mimeType.lowercase()
        return when {
            m.contains("avc1") || m.contains("avc") -> "H.264"
            m.contains("vp9") || m.contains("vp09") -> "VP9"
            m.contains("av01") -> "AV1"
            else -> "Video"
        }
    }

    private fun rangeStr(obj: JsonObject, key: String): String? {
        val r = obj.get(key)?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val start = r.get("start")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        val end = r.get("end")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        return "$start-$end"
    }

    fun buildMpd(
        adaptiveFormats: JsonArray,
        durationSeconds: Long,
        cpn: String,
        preferredMaxHeight: Int = Int.MAX_VALUE,
        preferredTrackId: String? = null,
        urlAllowed: (String) -> Boolean = { true }
    ): String? = buildMpdWithQualities(adaptiveFormats, durationSeconds, cpn, preferredMaxHeight, preferredTrackId, urlAllowed)?.mpdXml

    fun buildMpdWithQualities(
        adaptiveFormats: JsonArray,
        durationSeconds: Long,
        cpn: String,
        preferredMaxHeight: Int = Int.MAX_VALUE,
        preferredTrackId: String? = null,
        urlAllowed: (String) -> Boolean = { true }
    ): BuildResult? {
        if (durationSeconds <= 0L) return null

        val videos = mutableListOf<Rep>()
        val dashAudioCandidates = JsonArray()
        var seqIdx = 0

        for (el in adaptiveFormats) {
            val f = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val rawMime = f.get("mimeType")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            val url = f.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: continue
            if (!urlAllowed(url)) continue

            val initR = rangeStr(f, "initRange") ?: continue
            val indexR = rangeStr(f, "indexRange") ?: continue
            val rawItag = AudioFormatPicker.longOf(f, "itag")
            val repId = if (rawItag > 0L) rawItag.toString() else "rep_${seqIdx++}"
            val bw = AudioFormatPicker.longOf(f, "bitrate").coerceAtLeast(32_000L)
            val avgBw = AudioFormatPicker.longOf(f, "averageBitrate").takeIf { it > 0L } ?: bw
            val codecs = extractCodecs(rawMime)
            val cleanMime = rawMime.substringBefore(";").trim()
            val sep = if (url.contains("?")) "&" else "?"
            val finalUrl = "${url}${sep}cpn=$cpn"

            if (cleanMime.startsWith("video/")) {
                val h = AudioFormatPicker.longOf(f, "height").toInt()
                val w = AudioFormatPicker.longOf(f, "width").toInt()
                val fps = AudioFormatPicker.longOf(f, "fps").toInt().coerceAtLeast(30)
                if (h < 144 || w < 144 || h > preferredMaxHeight) continue
                if (!CodecCapabilityChecker.isFormatSupportedForDevice(rawMime, w, h, fps, VideoFormatPicker.preferH264)) continue
                videos.add(Rep(repId, finalUrl, cleanMime, codecs, codecLabel(rawMime), codecFamily(rawMime), bw, avgBw, w, h, fps, initR, indexR))
            } else if (cleanMime.startsWith("audio/")) {
                dashAudioCandidates.add(f)
            }
        }

        if (videos.isEmpty() || dashAudioCandidates.size() == 0) return null

        val pickedAudio = AudioFormatPicker.pick(dashAudioCandidates, targetTrackId = preferredTrackId, urlAllowed = urlAllowed) ?: return null
        val aRawMime = pickedAudio.get("mimeType")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        val aUrl = pickedAudio.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: return null
        val aInitR = rangeStr(pickedAudio, "initRange") ?: return null
        val aIndexR = rangeStr(pickedAudio, "indexRange") ?: return null
        val aItag = AudioFormatPicker.longOf(pickedAudio, "itag")
        val aId = if (aItag > 0L) aItag.toString() else "audio_0"
        val aBw = AudioFormatPicker.longOf(pickedAudio, "bitrate").coerceAtLeast(32_000L)
        val aSampleRate = AudioFormatPicker.longOf(pickedAudio, "audioSampleRate").takeIf { it > 0L } ?: 48000L
        val aChannels = AudioFormatPicker.longOf(pickedAudio, "audioChannels").takeIf { it > 0L } ?: 2L
        val aCodecs = extractCodecs(aRawMime)
        val aCleanMime = aRawMime.substringBefore(";").trim()
        val aSep = if (aUrl.contains("?")) "&" else "?"
        val aFinalUrl = "${aUrl}${aSep}cpn=$cpn"

        // Choose ONE video codec family per MPD: prefer VP9 if >1080p hardware VP9 is available (unless H.264 forced), else H.264 first
        val byFamily = videos.groupBy { it.family }
        val hasHighResVp9 = !VideoFormatPicker.preferH264 && (byFamily["vp9"]?.any { it.height > 1080 } == true)
        val chosenFamily = when {
            hasHighResVp9 -> "vp9"
            byFamily.containsKey("h264") -> "h264"
            byFamily.containsKey("vp9") -> "vp9"
            byFamily.containsKey("av1") -> "av1"
            else -> byFamily.keys.first()
        }
        val chosenVideos = byFamily[chosenFamily].orEmpty().distinctBy { it.id }
        if (chosenVideos.isEmpty()) return null

        val videoMime = chosenVideos.first().mime
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8"?>""")
        sb.append("\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\" mediaPresentationDuration=\"PT${durationSeconds}S\" minBufferTime=\"PT2S\" profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\">\n")
        sb.append("  <Period>\n")

        sb.append("    <AdaptationSet id=\"0\" mimeType=\"${escapeXml(videoMime)}\" contentType=\"video\" subsegmentAlignment=\"true\">\n")
        for (r in chosenVideos) {
            sb.append("      <Representation id=\"${escapeXml(r.id)}\" bandwidth=\"${r.bandwidth}\" codecs=\"${escapeXml(r.codecs)}\" width=\"${r.width}\" height=\"${r.height}\" frameRate=\"${r.fps}\">\n")
            sb.append("        <BaseURL>${escapeXml(r.baseUrl)}</BaseURL>\n")
            sb.append("        <SegmentBase indexRange=\"${r.indexRange}\"><Initialization range=\"${r.initRange}\"/></SegmentBase>\n")
            sb.append("      </Representation>\n")
        }
        sb.append("    </AdaptationSet>\n")

        sb.append("    <AdaptationSet id=\"1\" mimeType=\"${escapeXml(aCleanMime)}\" contentType=\"audio\" subsegmentAlignment=\"true\">\n")
        sb.append("      <AudioChannelConfiguration schemeIdUri=\"urn:mpeg:dash:23003:3:audio_channel_configuration:2011\" value=\"${aChannels}\"/>\n")
        sb.append("      <Representation id=\"${escapeXml(aId)}\" bandwidth=\"${aBw}\" codecs=\"${escapeXml(aCodecs)}\" audioSamplingRate=\"${aSampleRate}\">\n")
        sb.append("        <BaseURL>${escapeXml(aFinalUrl)}</BaseURL>\n")
        sb.append("        <SegmentBase indexRange=\"${aIndexR}\"><Initialization range=\"${aInitR}\"/></SegmentBase>\n")
        sb.append("      </Representation>\n")
        sb.append("    </AdaptationSet>\n")

        sb.append("  </Period>\n")
        sb.append("</MPD>\n")

        val qualities = chosenVideos
            .groupBy { it.height }
            .values
            .mapNotNull { sameH -> sameH.maxByOrNull { it.fps * 1000L + it.avgBitrate / 1000L } }
            .sortedByDescending { it.height }
            .map { r ->
                val label = if (r.fps >= 48) "${r.height}p${r.fps}" else "${r.height}p"
                VideoQualityOption(
                    height = r.height,
                    fps = r.fps,
                    label = label,
                    videoUrl = r.baseUrl,
                    mimeType = r.mime,
                    averageBitrate = r.avgBitrate,
                    codec = r.codecLabel
                )
            }

        return BuildResult(sb.toString(), qualities)
    }
}
