package com.metube.player.data.local

import android.content.Context
import com.google.gson.Gson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Lightweight GZIP-compressed Stale-While-Revalidate (SWR) disk cache for feed metadata.
 * Enforces a strict 2 MB total directory cap with oldest-file eviction.
 */
object FeedDiskCache {

    private const val DIR_NAME = "feed_cache"
    private const val MAX_CACHE_BYTES = 2L * 1024L * 1024L
    const val DEFAULT_FRESH_MS = 15L * 60L * 1000L
    const val DEFAULT_MAX_STALE_MS = 6L * 60L * 60L * 1000L

    data class CacheEntry<T>(
        val data: T,
        val timestampMs: Long,
        val isFresh: Boolean,
        val isStaleValid: Boolean
    )

    private val gson = Gson()
    private val lock = Any()
    @Volatile private var cacheDir: File? = null

    fun init(context: Context) {
        initForDirectory(File(context.applicationContext.filesDir, DIR_NAME))
    }

    internal fun initForDirectory(dir: File) {
        synchronized(lock) {
            if (!dir.exists()) dir.mkdirs()
            cacheDir = dir
        }
    }

    fun <T> put(key: String, value: T) {
        val dir = cacheDir ?: return
        val safeKey = sanitizeKey(key)
        val jsonBytes = gson.toJson(value).toByteArray(Charsets.UTF_8)
        val compressed = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { gz -> gz.write(jsonBytes) }
            bos.toByteArray()
        }
        synchronized(lock) {
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, "$safeKey.json.gz")
            val tmp = File(dir, "$safeKey.json.gz.tmp")
            runCatching {
                tmp.writeBytes(compressed)
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    target.writeBytes(compressed)
                    tmp.delete()
                }
            }
            enforceCapLocked(dir)
        }
    }

    fun <T> get(
        key: String,
        clazz: Class<T>,
        freshTtlMs: Long = DEFAULT_FRESH_MS,
        maxStaleMs: Long = DEFAULT_MAX_STALE_MS,
        nowMs: Long = System.currentTimeMillis()
    ): CacheEntry<T>? {
        val dir = cacheDir ?: return null
        val file = File(dir, "${sanitizeKey(key)}.json.gz")
        val lastMod: Long
        val bytes = synchronized(lock) {
            if (!file.exists()) return null
            lastMod = file.lastModified()
            val ageCheck = (nowMs - lastMod).coerceAtLeast(0L)
            if (ageCheck > maxStaleMs) return null
            runCatching { file.readBytes() }.getOrNull()
        } ?: return null

        val ageMs = (nowMs - lastMod).coerceAtLeast(0L)

        val json = runCatching {
            GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull() ?: return null

        val parsed = runCatching { gson.fromJson(json, clazz) }.getOrNull() ?: return null
        return CacheEntry(
            data = parsed,
            timestampMs = lastMod,
            isFresh = ageMs <= freshTtlMs,
            isStaleValid = ageMs <= maxStaleMs
        )
    }

    fun totalBytes(): Long {
        val dir = cacheDir ?: return 0L
        return synchronized(lock) {
            dir.listFiles()?.sumOf { it.length() } ?: 0L
        }
    }

    fun clearAll() {
        val dir = cacheDir ?: return
        synchronized(lock) {
            dir.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    private fun enforceCapLocked(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        val sortedOldestFirst = files.sortedBy { it.lastModified() }
        for (f in sortedOldestFirst) {
            if (total <= MAX_CACHE_BYTES) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    private fun sanitizeKey(key: String): String =
        key.lowercase().replace(Regex("[^a-z0-9_-]"), "_").take(64).ifBlank { "default" }
}
