package com.metube.player.data.network

import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.Base64

enum class SearchSortBy(val label: String, val protoValue: Int?) {
    RELEVANCE("Relevance", null),
    UPLOAD_DATE("Upload date", 2),
    VIEW_COUNT("View count", 3),
    RATING("Rating", 1)
}

enum class SearchResultType(val label: String, val protoValue: Int?) {
    ALL("All", null),
    VIDEO("Video", 1),
    CHANNEL("Channel", 2),
    PLAYLIST("Playlist", 3)
}

enum class SearchUploadDate(val label: String, val protoValue: Int?) {
    ANYTIME("Anytime", null),
    LAST_HOUR("Last hour", 1),
    TODAY("Today", 2),
    THIS_WEEK("This week", 3),
    THIS_MONTH("This month", 4),
    THIS_YEAR("This year", 5)
}

enum class SearchDuration(val label: String, val protoValue: Int?) {
    ANY("Any", null),
    SHORT("Under 4 minutes", 1),
    MEDIUM("4–20 minutes", 3),
    LONG("Over 20 minutes", 2)
}

enum class SearchFeature(val label: String, val fieldNumber: Int) {
    LIVE("Live", 8),
    FOUR_K("4K", 14),
    HD("HD", 4),
    SUBTITLES("Subtitles/CC", 5),
    CREATIVE_COMMONS("Creative Commons", 6),
    HDR("HDR", 25)
}

data class SearchFiltersState(
    val sortBy: SearchSortBy = SearchSortBy.RELEVANCE,
    val type: SearchResultType = SearchResultType.ALL,
    val uploadDate: SearchUploadDate = SearchUploadDate.ANYTIME,
    val duration: SearchDuration = SearchDuration.ANY,
    val features: Set<SearchFeature> = emptySet()
) {
    val isDefault: Boolean
        get() = sortBy == SearchSortBy.RELEVANCE &&
            type == SearchResultType.ALL &&
            uploadDate == SearchUploadDate.ANYTIME &&
            duration == SearchDuration.ANY &&
            features.isEmpty()

    fun activeLabels(): List<String> = buildList {
        if (sortBy != SearchSortBy.RELEVANCE) add(sortBy.label)
        if (type != SearchResultType.ALL) add(type.label)
        if (uploadDate != SearchUploadDate.ANYTIME) add(uploadDate.label)
        if (duration != SearchDuration.ANY) add(duration.label)
        features.forEach { add(it.label) }
    }
}

/**
 * Pure-Kotlin protobuf encoder for YouTube InnerTube search `params`.
 */
object SearchFilterParamsEncoder {

    fun encode(filters: SearchFiltersState): String? {
        if (filters.isDefault) return null

        val inner = ByteArrayOutputStream()
        filters.uploadDate.protoValue?.let { writeVarintField(inner, 1, it) }
        filters.type.protoValue?.let { writeVarintField(inner, 2, it) }
        filters.duration.protoValue?.let { writeVarintField(inner, 3, it) }
        filters.features.sortedBy { it.fieldNumber }.forEach { f ->
            writeVarintField(inner, f.fieldNumber, 1)
        }

        val outer = ByteArrayOutputStream()
        filters.sortBy.protoValue?.let { writeVarintField(outer, 1, it) }
        val innerBytes = inner.toByteArray()
        if (innerBytes.isNotEmpty()) {
            writeTag(outer, 2, 2)
            writeVarint(outer, innerBytes.size)
            outer.write(innerBytes)
        }

        val bytes = outer.toByteArray()
        if (bytes.isEmpty()) return null
        val b64 = Base64.getEncoder().encodeToString(bytes)
        return URLEncoder.encode(b64, "UTF-8")
    }

    private fun writeVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Int) {
        writeTag(out, fieldNumber, 0)
        writeVarint(out, value)
    }

    private fun writeTag(out: ByteArrayOutputStream, fieldNumber: Int, wireType: Int) {
        writeVarint(out, (fieldNumber shl 3) or wireType)
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while ((v and 0x7F.inv()) != 0) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v and 0x7F)
    }
}
