package com.metube.player.data.network

import com.metube.player.data.model.ResolvedVideoStream
import com.metube.player.data.model.StudioBundle
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin short-TTL in-memory cache of resolved streams (~20 minutes),
 * keyed by videoId + preferredMaxHeight + tierId, honoring the stream URL's `expire` param.
 */
object ResolvedStreamCache {
    const val DEFAULT_TTL_MS = 20L * 60L * 1000L // 20 minutes
    private const val MAX_ENTRIES = 128
    private const val MAX_BUNDLE_ENTRIES = 64
    private val EXPIRE_REGEX = Regex("""(?:[?&]|&amp;)expire=(\d+)""")

    private fun <K, V> pruneIfNeeded(map: ConcurrentHashMap<K, V>, maxSize: Int, isExpired: (V) -> Boolean) {
        if (map.size < maxSize) return
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            if (isExpired(iter.next().value)) iter.remove()
        }
        if (map.size >= maxSize) {
            val dropCount = map.size - maxSize + 1
            val it2 = map.keys.iterator()
            var removed = 0
            while (it2.hasNext() && removed < dropCount) {
                it2.next()
                it2.remove()
                removed++
            }
        }
    }

    data class CacheKey(
        val videoId: String,
        val preferredMaxHeight: Int,
        val tierKey: String
    )

    data class Entry(
        val stream: ResolvedVideoStream,
        val cachedAtMs: Long,
        val expiresAtMs: Long
    )

    private val entries = ConcurrentHashMap<CacheKey, Entry>()

    data class BundleEntry(
        val bundle: StudioBundle,
        val cachedAtMs: Long,
        val expiresAtMs: Long
    )

    private val bundleEntries = ConcurrentHashMap<String, BundleEntry>()

    fun getBundle(videoId: String, nowMs: Long = System.currentTimeMillis()): StudioBundle? {
        val entry = bundleEntries[videoId] ?: return null
        if (nowMs >= entry.expiresAtMs - 60_000L) {
            bundleEntries.remove(videoId)
            return null
        }
        return entry.bundle
    }

    fun putBundle(
        videoId: String,
        bundle: StudioBundle,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS
    ) {
        val urls = buildList {
            bundle.qualities.forEach { add(it.videoUrl) }
            bundle.audioFormats.forEach { add(it.url) }
            bundle.hlsUrl?.let { add(it) }
        }
        var minExp: Long? = null
        for (u in urls) {
            for (m in EXPIRE_REGEX.findAll(u)) {
                val exp = m.groupValues.getOrNull(1)?.toLongOrNull() ?: continue
                if (minExp == null || exp < minExp) minExp = exp
            }
        }
        val ttlExpiry = nowMs + ttlMs
        val effective = if (minExp != null) minOf(ttlExpiry, minExp * 1000L) else ttlExpiry
        pruneIfNeeded(bundleEntries, MAX_BUNDLE_ENTRIES) { nowMs >= it.expiresAtMs - 60_000L }
        bundleEntries[videoId] = BundleEntry(bundle, nowMs, effective)
    }


    fun extractMinExpireEpochSec(stream: ResolvedVideoStream): Long? {
        val urls = when (stream) {
            is ResolvedVideoStream.MergedProgressive -> listOf(stream.selectedQuality.videoUrl, stream.audioUrl)
            is ResolvedVideoStream.HlsAdaptive -> listOf(stream.hlsUrl)
            is ResolvedVideoStream.DashAdaptive -> listOf(stream.mpdXml)
        }
        var minExp: Long? = null
        for (u in urls) {
            for (m in EXPIRE_REGEX.findAll(u)) {
                val exp = m.groupValues.getOrNull(1)?.toLongOrNull() ?: continue
                if (minExp == null || exp < minExp) minExp = exp
            }
        }
        return minExp
    }

    fun get(
        videoId: String,
        preferredMaxHeight: Int,
        tierKey: String,
        nowMs: Long = System.currentTimeMillis()
    ): ResolvedVideoStream? {
        val key = CacheKey(videoId, preferredMaxHeight, tierKey)
        val entry = entries[key] ?: return null
        // Keep 60s safety margin before URL expiry
        if (nowMs >= entry.expiresAtMs - 60_000L) {
            entries.remove(key)
            return null
        }
        return entry.stream
    }

    fun put(
        videoId: String,
        preferredMaxHeight: Int,
        tierKey: String,
        stream: ResolvedVideoStream,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS
    ) {
        val ttlExpiry = nowMs + ttlMs
        val urlExpireSec = extractMinExpireEpochSec(stream)
        val effectiveExpiry = if (urlExpireSec != null) {
            minOf(ttlExpiry, urlExpireSec * 1000L)
        } else {
            ttlExpiry
        }
        pruneIfNeeded(entries, MAX_ENTRIES) { nowMs >= it.expiresAtMs - 60_000L }
        entries[CacheKey(videoId, preferredMaxHeight, tierKey)] = Entry(stream, nowMs, effectiveExpiry)
    }

    fun invalidateVideo(videoId: String) {
        val iter = entries.keys.iterator()
        while (iter.hasNext()) {
            if (iter.next().videoId == videoId) iter.remove()
        }
        bundleEntries.remove(videoId)
    }

    fun clear() {
        entries.clear()
        bundleEntries.clear()
    }
}
