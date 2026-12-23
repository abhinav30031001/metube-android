package com.metube.player.player

/**
 * Pure-Kotlin cache key builder for SimpleCache.
 * Key = "<videoId>|<itag>" — strips volatile auth/session params
 * (expire, cpn, rn, sig, lsig, s, n, pot) so chunk ranges share one cache entry.
 * Returns null from [buildKeyOrNull] when no video ID is present to avoid cross-video collisions.
 */
object MediaCacheKeyFactory {
    private val ID_REGEX = Regex("""(?:[?&]id=|/id/)([^&/]+)""")
    private val ITAG_REGEX = Regex("""(?:[?&]itag=|/itag/)(\d+)""")

    fun buildKeyOrNull(uriString: String): String? {
        val vid = ID_REGEX.find(uriString)?.groupValues?.getOrNull(1) ?: return null
        val itag = ITAG_REGEX.find(uriString)?.groupValues?.getOrNull(1) ?: "0"
        return "$vid|$itag"
    }

    fun buildKey(uriString: String, position: Long = 0L, length: Long = -1L): String {
        return buildKeyOrNull(uriString) ?: uriString
    }
}
