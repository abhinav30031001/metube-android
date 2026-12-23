package com.metube.player.data.network

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.metube.player.data.model.AudioStreamOption

data class AudioTrackOption(
    val id: String,
    val displayName: String,
    val isDefault: Boolean = false
)

/**
 * Shared audio format selection for every progressive tier.
 *
 * Goals (match what the official YouTube app plays):
 *  - never pick a DRC (dynamic-range-compressed / "stable volume" baked-in) variant when a non-DRC
 *    studio master exists for that track;
 *  - default to the original / default-language audio track, while allowing the user to switch
 *    dubbed / alternate-language audio tracks on demand via [preferredTrackId];
 *  - rank by codec preference, then AVERAGE bitrate (peak bitrate is misleading for VBR Opus).
 */
object AudioFormatPicker {

    /** Set after a decoder failure so the next resolve prefers AAC over Opus. */
    @Volatile
    var preferAac: Boolean = false

    /** Optional user-selected audio track ID (e.g. "hi.3", "en.4"); null = default/original track. */
    @Volatile
    var preferredTrackId: String? = null

    /** Distinct audio tracks extracted from the most recent adaptiveFormats list. */
    @Volatile
    var lastAvailableTracks: List<AudioTrackOption> = emptyList()

    fun longOf(f: JsonObject, key: String): Long {
        val el: JsonElement = f.get(key) ?: return 0L
        if (!el.isJsonPrimitive) return 0L
        return runCatching { el.asLong }.getOrNull() ?: el.asString.toLongOrNull() ?: 0L
    }

    private fun mimeOf(f: JsonObject): String? =
        f.get("mimeType")?.takeIf { it.isJsonPrimitive }?.asString

    private fun urlOf(f: JsonObject): String? =
        f.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

    private fun isNonDrc(f: JsonObject): Boolean {
        val isDrc = f.get("isDrc")?.takeIf { it.isJsonPrimitive }?.runCatching { asBoolean }?.getOrNull() == true
        if (isDrc) return false
        val xtags = f.get("xtags")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        return !xtags.contains("drc=1")
    }

    private fun trackIdOf(f: JsonObject): String? =
        f.get("audioTrack")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

    /** Extract all distinct dubbed / original audio tracks from InnerTube adaptiveFormats. */
    fun extractAudioTracks(
        formats: JsonArray,
        urlAllowed: (String) -> Boolean = { true }
    ): List<AudioTrackOption> {
        val seen = LinkedHashMap<String, AudioTrackOption>()
        for (el in formats) {
            val f = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val mime = mimeOf(f) ?: continue
            if (!mime.startsWith("audio/")) continue
            val url = urlOf(f) ?: continue
            if (!urlAllowed(url)) continue
            val track = f.get("audioTrack")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val id = track.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: continue
            val rawName = track.get("displayName")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val isDefault = track.get("audioIsDefault")?.takeIf { it.isJsonPrimitive }
                ?.runCatching { asBoolean }?.getOrNull() == true
            val label = rawName.ifBlank { if (isDefault) "Original" else id }
            val existing = seen[id]
            if (existing == null || (isDefault && !existing.isDefault)) {
                seen[id] = AudioTrackOption(id = id, displayName = label, isDefault = isDefault)
            }
        }
        return seen.values.sortedWith(
            compareByDescending<AudioTrackOption> { it.isDefault }
                .thenByDescending { it.displayName.contains("original", ignoreCase = true) }
                .thenBy { it.displayName.lowercase() }
        )
    }

    /** True when the format is the plain, original, uncompressed audio. */
    fun isPreferredVariant(f: JsonObject): Boolean {
        if (!isNonDrc(f)) return false
        val track = f.get("audioTrack")?.takeIf { it.isJsonObject }?.asJsonObject
        if (track != null) {
            val isDefault = track.get("audioIsDefault")?.takeIf { it.isJsonPrimitive }
                ?.runCatching { asBoolean }?.getOrNull()
            if (isDefault == false) return false
        }
        return true
    }

    fun score(f: JsonObject, preferAacNow: Boolean = preferAac): Long {
        val mime = mimeOf(f).orEmpty()
        val isOpus = mime.contains("opus", ignoreCase = true)
        val codecBonus = if (isOpus != preferAacNow) 1_000_000_000L else 0L
        val avg = longOf(f, "averageBitrate")
        val rate = if (avg > 0L) avg else longOf(f, "bitrate")
        return codecBonus + rate
    }

    /**
     * Picks the best audio format object, respecting [preferredTrackId] if set (still preferring
     * non-DRC within that track), and falling back to the default non-DRC track otherwise.
     */
    fun extractAudioStreamOptions(
        formats: JsonArray,
        cpn: String = "",
        urlAllowed: (String) -> Boolean = { true }
    ): List<AudioStreamOption> {
        val out = mutableListOf<AudioStreamOption>()
        for (el in formats) {
            val f = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val mime = mimeOf(f)?.substringBefore(";") ?: continue
            if (!mime.startsWith("audio/")) continue
            val rawUrl = urlOf(f) ?: continue
            if (!urlAllowed(rawUrl)) continue
            val track = f.get("audioTrack")?.takeIf { it.isJsonObject }?.asJsonObject
            val tid = track?.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
            val name = track?.get("displayName")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val isDef = track?.get("audioIsDefault")?.takeIf { it.isJsonPrimitive }
                ?.runCatching { asBoolean }?.getOrNull() == true
            val avg = longOf(f, "averageBitrate").takeIf { it > 0L } ?: longOf(f, "bitrate")
            val sep = if (rawUrl.contains("?")) "&" else "?"
            val finalUrl = if (cpn.isNotBlank()) "${rawUrl}${sep}cpn=$cpn" else rawUrl
            out.add(
                AudioStreamOption(
                    url = finalUrl,
                    mimeType = mime,
                    bitrate = avg,
                    trackId = tid,
                    displayName = name.ifBlank { if (isDef) "Original" else tid ?: "Default" },
                    isDefault = isDef,
                    isDrc = !isNonDrc(f)
                )
            )
        }
        return out
    }

    fun pick(
        formats: JsonArray,
        preferAacNow: Boolean = preferAac,
        targetTrackId: String? = preferredTrackId,
        updateGlobals: Boolean = true,
        urlAllowed: (String) -> Boolean = { true }
    ): JsonObject? {
        val audio = formats.mapNotNull { el ->
            val f = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val mime = mimeOf(f) ?: return@mapNotNull null
            if (!mime.startsWith("audio/")) return@mapNotNull null
            val url = urlOf(f) ?: return@mapNotNull null
            if (!urlAllowed(url)) return@mapNotNull null
            f
        }
        if (updateGlobals) {
            val tracks = extractAudioTracks(formats, urlAllowed)
            if (tracks.isNotEmpty()) lastAvailableTracks = tracks
        }
        val targetTrack = targetTrackId
        if (!targetTrack.isNullOrBlank()) {
            val targetLang = targetTrack.substringBefore('.').lowercase()
            val exactMatch = audio.filter { trackIdOf(it) == targetTrack }
            val matchingTrack = exactMatch.ifEmpty {
                audio.filter { f ->
                    val tid = trackIdOf(f) ?: return@filter false
                    val tLang = tid.substringBefore('.').lowercase()
                    val tName = f.get("audioTrack")?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("displayName")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                    tLang == targetLang || tName.equals(targetTrack, ignoreCase = true)
                }
            }
            if (matchingTrack.isNotEmpty()) {
                val nonDrc = matchingTrack.filter { isNonDrc(it) }
                val pool = if (nonDrc.isNotEmpty()) nonDrc else matchingTrack
                return pool.maxByOrNull { score(it, preferAacNow) }
            }
        }
        val preferred = audio.filter { isPreferredVariant(it) }
        val pool = if (preferred.isNotEmpty()) preferred else audio
        return pool.maxByOrNull { score(it, preferAacNow) }
    }
}
