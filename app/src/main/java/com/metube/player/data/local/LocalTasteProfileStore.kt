package com.metube.player.data.local

import android.content.Context
import com.google.gson.Gson
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.RecommendationRanker
import com.metube.player.data.network.ShortsFeedPlanner
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

data class ShortsArmSignal(
    val wins: Double = 0.0,
    val losses: Double = 0.0,
    val lastUpdatedMs: Long = 0L
)

data class TasteProfileSnapshot(
    val version: Int = 1,
    val shortsChannels: Map<String, ShortsArmSignal> = emptyMap(),
    val shortsTopics: Map<String, ShortsArmSignal> = emptyMap(),
    val channelTransitions: Map<String, Map<String, Int>> = emptyMap(),
    val topicTransitions: Map<String, Map<String, Int>> = emptyMap(),
    val contextScores: Map<String, Double> = emptyMap(),
    val lastChannel: String? = null,
    val lastTopics: List<String> = emptyList()
)

/**
 * Persistent on-device AI/ML taste profile for MeTube (100% local, SafeAtomicFile-backed).
 * Powers:
 *  1. Cross-session Shorts Beta(1,1) + UCB1 bandit (dwell/like wins vs fast-swipe losses)
 *  2. Co-watch Markov transition graph (channel -> nextChannel, topic -> nextTopic)
 *  3. Contextual time-of-day x format/channel affinity
 */
object LocalTasteProfileStore {
    private const val FILE_NAME = "metube_taste_profile_v1.json"
    private const val AAD_NAME = "metube_taste_profile_v1"
    private const val MAX_SHORTS_CHANNELS = 200
    private const val MAX_SHORTS_TOPICS = 300
    private const val MAX_TRANSITION_SOURCES = 80
    private const val MAX_TRANSITION_TARGETS = 12
    private const val MAX_CONTEXT_ENTRIES = 300
    private const val HALF_LIFE_WIN_MS = 14.0 * 86_400_000.0
    private const val HALF_LIFE_LOSS_MS = 7.0 * 86_400_000.0

    private val lock = Any()
    private val gson = Gson()
    private var file: File? = null
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var flushJob: Job? = null
    private var clearGen: Long = 0L

    private var shortsChannels = LinkedHashMap<String, ShortsArmSignal>()
    private var shortsTopics = LinkedHashMap<String, ShortsArmSignal>()
    private var channelTransitions = LinkedHashMap<String, LinkedHashMap<String, Int>>()
    private var topicTransitions = LinkedHashMap<String, LinkedHashMap<String, Int>>()
    private var contextScores = LinkedHashMap<String, Double>()
    private var lastChannel: String? = null
    private var lastTopics: List<String> = emptyList()
    private var lastTransitionVideoId: String? = null

    fun init(context: Context) {
        val target = File(context.applicationContext.filesDir, FILE_NAME)
        synchronized(lock) {
            file = target
            loadLocked(target)
        }
    }

    fun resetForTest() {
        synchronized(lock) {
            flushJob?.cancel()
            flushJob = null
            clearGen++
            file = null
            shortsChannels.clear()
            shortsTopics.clear()
            channelTransitions.clear()
            topicTransitions.clear()
            contextScores.clear()
            lastChannel = null
            lastTopics = emptyList()
            lastTransitionVideoId = null
        }
    }

    fun clearAll() {
        val f = synchronized(lock) {
            flushJob?.cancel()
            flushJob = null
            clearGen++
            shortsChannels.clear()
            shortsTopics.clear()
            channelTransitions.clear()
            topicTransitions.clear()
            contextScores.clear()
            lastChannel = null
            lastTopics = emptyList()
            lastTransitionVideoId = null
            file
        }
        if (f != null) {
            runCatching { f.delete() }
        }
    }

    private fun isIncognito(): Boolean = try {
        ExtractorPrefs.isIncognitoEnabled() || ExtractorPrefs.isPauseHistoryEnabled()
    } catch (_: Throwable) {
        false
    }

    private fun decay(value: Double, lastMs: Long, nowMs: Long, halfLifeMs: Double): Double {
        if (value <= 0.0 || lastMs <= 0L) return value.coerceAtLeast(0.0)
        val elapsed = (nowMs - lastMs).coerceAtLeast(0L).toDouble()
        return value * 0.5.pow(elapsed / halfLifeMs)
    }

    private fun channelKey(video: VideoItem): String =
        (video.channelId.takeIf { it.isNotBlank() } ?: video.channelName).trim().lowercase()

    // ---- 1. Persistent Shorts Beta + UCB1 Bandit ----

    fun recordShortsOutcome(
        video: VideoItem,
        dwellMs: Long,
        liked: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (isIncognito()) return
        val isWin = liked || dwellMs >= 8_000L
        val isFastSkip = !liked && dwellMs in 1L..2_199L
        if (!isWin && !isFastSkip) return

        val chKey = channelKey(video)
        val topics = ShortsFeedPlanner.extractTopicKeywords(video.title)
        val winDelta = when {
            liked -> 1.5
            dwellMs >= 15_000L -> 1.2
            else -> 0.8
        }
        val lossDelta = if (dwellMs < 1_200L) 1.2 else 0.8

        synchronized(lock) {
            if (chKey.isNotBlank()) {
                updateArmLocked(shortsChannels, chKey, isWin, winDelta, lossDelta, nowMs, MAX_SHORTS_CHANNELS)
            }
            topics.forEach { kw ->
                updateArmLocked(shortsTopics, kw, isWin, winDelta * 0.7, lossDelta * 0.6, nowMs, MAX_SHORTS_TOPICS)
            }
        }
        scheduleFlush()
    }

    private fun updateArmLocked(
        map: LinkedHashMap<String, ShortsArmSignal>,
        key: String,
        isWin: Boolean,
        winDelta: Double,
        lossDelta: Double,
        nowMs: Long,
        cap: Int
    ) {
        val prev = map.remove(key)
        val w = if (prev != null) decay(prev.wins, prev.lastUpdatedMs, nowMs, HALF_LIFE_WIN_MS) else 0.0
        val l = if (prev != null) decay(prev.losses, prev.lastUpdatedMs, nowMs, HALF_LIFE_LOSS_MS) else 0.0
        map[key] = ShortsArmSignal(
            wins = (w + if (isWin) winDelta else 0.0).coerceAtMost(40.0),
            losses = (l + if (!isWin) lossDelta else 0.0).coerceAtMost(40.0),
            lastUpdatedMs = nowMs
        )
        while (map.size > cap) {
            val it = map.entries.iterator()
            if (it.hasNext()) { it.next(); it.remove() }
        }
    }

    fun getShortsBanditScore(
        channelKey: String,
        topics: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ): Double {
        synchronized(lock) {
            val totalN = shortsChannels.values.sumOf { it.wins + it.losses }.coerceAtLeast(1.0)
            var score = 0.0
            if (channelKey.isNotBlank()) {
                val sig = shortsChannels[channelKey]
                if (sig != null) {
                    val w = decay(sig.wins, sig.lastUpdatedMs, nowMs, HALF_LIFE_WIN_MS)
                    val l = decay(sig.losses, sig.lastUpdatedMs, nowMs, HALF_LIFE_LOSS_MS)
                    val n = w + l
                    val mean = (w + 1.0) / (n + 2.0) // Beta(1,1) posterior mean
                    val ucb = 0.35 * sqrt(2.0 * ln(totalN + 2.0) / (n + 1.0))
                    score += ((mean - 0.5) * 8.0) + ucb
                } else {
                    // Unseen creator exploration bonus
                    score += 0.45
                }
            }
            var topicSum = 0.0
            for (kw in topics) {
                val tSig = shortsTopics[kw] ?: continue
                val w = decay(tSig.wins, tSig.lastUpdatedMs, nowMs, HALF_LIFE_WIN_MS)
                val l = decay(tSig.losses, tSig.lastUpdatedMs, nowMs, HALF_LIFE_LOSS_MS)
                val mean = (w + 1.0) / (w + l + 2.0)
                topicSum += (mean - 0.5) * 4.0
            }
            return (score + topicSum.coerceIn(-4.0, 6.0)).coerceIn(-8.0, 10.0)
        }
    }

    // ---- 2. Co-Watch Markov Transition Graph + Contextual Time-of-Day/Format ----

    fun recordWatchEvent(video: VideoItem, nowMs: Long = System.currentTimeMillis()) {
        if (isIncognito()) return
        val chKey = channelKey(video)
        val topics = RecommendationRanker.tokenize(video.title).distinct().take(4)
        val tod = RecommendationRanker.timeOfDayBucket(nowMs)
        val durSec = RecommendationRanker.parseDurationSeconds(video.durationText).takeIf { it > 0 } ?: video.durationSeconds.coerceAtLeast(0)
        val durBucket = if (durSec > 0) RecommendationRanker.durationBucket(durSec) else null

        synchronized(lock) {
            if (lastTransitionVideoId != video.id) {
                lastTransitionVideoId = video.id
                val prevCh = lastChannel
                if (!prevCh.isNullOrBlank() && chKey.isNotBlank() && prevCh != chKey) {
                    incrementEdgeLocked(channelTransitions, prevCh, chKey)
                }
                for (pt in lastTopics) {
                    for (nt in topics) {
                        if (pt != nt) incrementEdgeLocked(topicTransitions, pt, nt)
                    }
                }
                if (chKey.isNotBlank()) lastChannel = chKey
                if (topics.isNotEmpty()) lastTopics = topics
            }

            if (chKey.isNotBlank()) {
                val ctxChKey = "$tod|$chKey"
                val prev = contextScores.remove(ctxChKey) ?: 0.0
                contextScores[ctxChKey] = (prev * 0.92 + 1.0).coerceAtMost(12.0)
            }
            if (durBucket != null) {
                val ctxDurKey = "$tod|dur:$durBucket"
                val prev = contextScores.remove(ctxDurKey) ?: 0.0
                contextScores[ctxDurKey] = (prev * 0.92 + 1.0).coerceAtMost(12.0)
            }
            while (contextScores.size > MAX_CONTEXT_ENTRIES) {
                val it = contextScores.entries.iterator()
                if (it.hasNext()) { it.next(); it.remove() }
            }
        }
        scheduleFlush()
    }

    private fun incrementEdgeLocked(
        graph: LinkedHashMap<String, LinkedHashMap<String, Int>>,
        from: String,
        to: String
    ) {
        val row = graph.remove(from) ?: LinkedHashMap()
        row[to] = ((row[to] ?: 0) + 1).coerceAtMost(50)
        while (row.size > MAX_TRANSITION_TARGETS) {
            val minKey = row.minByOrNull { it.value }?.key ?: break
            row.remove(minKey)
        }
        graph[from] = row
        while (graph.size > MAX_TRANSITION_SOURCES) {
            val it = graph.entries.iterator()
            if (it.hasNext()) { it.next(); it.remove() }
        }
    }

    fun getTransitionBoost(candidateChannel: String, candidateTitle: String): Double {
        synchronized(lock) {
            var boost = 0.0
            val prevCh = lastChannel
            if (!prevCh.isNullOrBlank() && candidateChannel.isNotBlank()) {
                val count = channelTransitions[prevCh]?.get(candidateChannel) ?: 0
                if (count > 0) boost += (ln(count + 1.0) * 2.2).coerceAtMost(4.5)
            }
            if (lastTopics.isNotEmpty()) {
                val candTopics = RecommendationRanker.tokenize(candidateTitle).distinct()
                var topicMatches = 0
                for (pt in lastTopics) {
                    val row = topicTransitions[pt] ?: continue
                    for (ct in candTopics) {
                        val c = row[ct] ?: 0
                        if (c > 0) topicMatches += c
                    }
                }
                if (topicMatches > 0) boost += (ln(topicMatches + 1.0) * 1.1).coerceAtMost(2.5)
            }
            return boost
        }
    }

    fun getContextBoost(
        channelKey: String,
        durationSec: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Double {
        val tod = RecommendationRanker.timeOfDayBucket(nowMs)
        synchronized(lock) {
            var boost = 0.0
            if (channelKey.isNotBlank()) {
                val chScore = contextScores["$tod|$channelKey"] ?: 0.0
                if (chScore > 0.0) boost += (chScore * 0.45).coerceAtMost(3.5)
            }
            if (durationSec > 0) {
                val durBucket = RecommendationRanker.durationBucket(durationSec)
                val durScore = contextScores["$tod|dur:$durBucket"] ?: 0.0
                if (durScore > 0.0) boost += (durScore * 0.3).coerceAtMost(2.0)
            }
            return boost
        }
    }

    // ---- Persistence ----

    private fun scheduleFlush() {
        var newJob: Job? = null
        synchronized(lock) {
            val target = file ?: return
            if (flushJob?.isActive == true) return
            val expectedGen = clearGen
            newJob = ioScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    delay(1_500L)
                    synchronized(lock) {
                        if (clearGen != expectedGen || file != target) return@launch
                        val snap = TasteProfileSnapshot(
                            version = 1,
                            shortsChannels = HashMap(shortsChannels),
                            shortsTopics = HashMap(shortsTopics),
                            channelTransitions = channelTransitions.mapValues { HashMap(it.value) },
                            topicTransitions = topicTransitions.mapValues { HashMap(it.value) },
                            contextScores = HashMap(contextScores),
                            lastChannel = lastChannel,
                            lastTopics = lastTopics.toList()
                        )
                        val json = gson.toJson(snap)
                        val bytes = runCatching { LocalCrypto.encrypt(json, AAD_NAME) }
                            .getOrElse { json.toByteArray(Charsets.UTF_8) }
                        SafeAtomicFile.writeBytes(target, bytes)
                    }
                } catch (_: Throwable) {
                } finally {
                    synchronized(lock) {
                        if (flushJob === newJob) flushJob = null
                    }
                }
            }
            flushJob = newJob
        }
        newJob?.start()
    }

    private fun loadLocked(target: File) {
        try {
            if (!target.exists()) return
            val raw = SafeAtomicFile.readBytes(target)
            val json = when (val dec = LocalCrypto.decryptOrMigrateResult(raw, AAD_NAME)) {
                is LocalCrypto.DecryptResult.Ok -> dec.text
                else -> return
            }
            if (json.isBlank()) return
            val snap = gson.fromJson(json, TasteProfileSnapshot::class.java) ?: return
            shortsChannels.clear(); shortsChannels.putAll(snap.shortsChannels.orEmpty())
            shortsTopics.clear(); shortsTopics.putAll(snap.shortsTopics.orEmpty())
            channelTransitions.clear()
            snap.channelTransitions.orEmpty().forEach { (k, v) ->
                channelTransitions[k] = LinkedHashMap(v)
            }
            topicTransitions.clear()
            snap.topicTransitions.orEmpty().forEach { (k, v) ->
                topicTransitions[k] = LinkedHashMap(v)
            }
            contextScores.clear(); contextScores.putAll(snap.contextScores.orEmpty())
            lastChannel = snap.lastChannel
            lastTopics = snap.lastTopics.orEmpty()
        } catch (_: Throwable) {
        }
    }
}
