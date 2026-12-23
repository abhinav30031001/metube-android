package com.metube.player.data.local

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper

/**
 * Remembers which Shorts the person has already been shown, across app launches, so the feed
 * never serves the same Short twice (until the entry expires).
 *
 * Only video IDs + timestamps are stored. Entries expire after [TTL_MS] and the store is capped
 * at [MAX_ENTRIES] (oldest evicted first).
 */
object ShortsSeenStore {
    private const val PREFS = "metube_shorts_seen"
    private const val KEY = "seen_v1"
    private const val MAX_ENTRIES = 4_000
    const val TTL_MS = 30L * 24L * 60L * 60L * 1000L

    private val lock = Any()
    private val seen = LinkedHashMap<String, Long>()
    private var prefs: SharedPreferences? = null
    private val handler = Handler(Looper.getMainLooper())
    private var flushPending = false

    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs = p
            val raw = p.getString(KEY, "").orEmpty()
            val now = System.currentTimeMillis()
            raw.split(',').forEach { entry ->
                val i = entry.indexOf(':')
                if (i == 11) {
                    val ts = entry.substring(i + 1).toLongOrNull() ?: return@forEach
                    if (now - ts < TTL_MS) seen[entry.substring(0, i)] = ts
                }
            }
        }
    }

    fun markSeen(id: String, nowMs: Long = System.currentTimeMillis()) {
        if (id.length != 11) return
        synchronized(lock) {
            seen.remove(id)          // re-insert so insertion order == recency order
            seen[id] = nowMs
            while (seen.size > MAX_ENTRIES) {
                val first = seen.entries.iterator()
                first.next(); first.remove()
            }
        }
        scheduleFlush()
    }

    fun isSeen(id: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val ts = synchronized(lock) { seen[id] } ?: return false
        return nowMs - ts < TTL_MS
    }

    /** Timestamp the Short was last seen, or null. Used to recycle the OLDEST seen ones if we run dry. */
    fun seenAt(id: String): Long? = synchronized(lock) { seen[id] }

    fun clear() {
        synchronized(lock) { seen.clear() }
        scheduleFlush()
    }

    private fun scheduleFlush() {
        synchronized(lock) {
            if (flushPending) return
            flushPending = true
        }
        handler.postDelayed({
            val p: SharedPreferences?
            val snapshot: String
            synchronized(lock) {
                flushPending = false
                p = prefs
                snapshot = seen.entries.joinToString(",") { "${it.key}:${it.value}" }
            }
            p?.edit()?.putString(KEY, snapshot)?.apply()
        }, 2_500L)
    }
}
