package com.metube.player.data.network

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.metube.player.data.local.ExtractorPrefs
import com.metube.player.data.local.FeedDiskCache
import com.metube.player.data.model.ChannelAboutInfo
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.ChannelPageResult
import com.metube.player.data.model.ChannelTab
import com.metube.player.data.model.CommentItem
import com.metube.player.data.model.CommunityPost
import com.metube.player.data.model.PlaylistItem
import com.metube.player.data.model.SearchResultItem
import com.metube.player.data.model.SearchResultPage
import com.metube.player.data.model.CommentSortOption
import com.metube.player.data.model.CommentsPage
import com.metube.player.data.model.FeedChip
import com.metube.player.data.model.HomeFeedResult
import com.metube.player.data.model.SponsorSegment
import com.metube.player.data.model.TranscriptLine
import com.metube.player.data.model.VideoChapter
import com.metube.player.data.model.VideoDetails
import com.metube.player.data.model.VideoItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Regular YouTube InnerTube extractor for MeTube:
 * - Home feed (FEwhat_to_watch with visitorData + feedFilterChipBarRenderer + Shorts shelf)
 * - Trending fallback
 * - Search (videos, shorts, music videos, tech, tutorials)
 * - Up-Next related videos
 * - Search suggestions
 */
data class FeedPage(val videos: List<VideoItem>, val continuationToken: String? = null, val errorMessage: String? = null)

object YouTubeVideoExtractor {

    private const val TAG = "YouTubeVideoExtractor"
    private const val SEARCH_URL = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false"
    private const val BROWSE_URL = "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false"
    private const val NEXT_URL = "https://www.youtube.com/youtubei/v1/next?prettyPrint=false"
    private const val RESOLVE_URL = "https://www.youtube.com/youtubei/v1/navigation/resolve_url?prettyPrint=false"
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val gson = Gson()
    @Volatile private var webRateLimitedUntilMs: Long = 0L
    @Volatile private var homeBrowseBlockedUntilMs: Long = 0L
    @Volatile private var consecutive429Count: Int = 0
    @Volatile private var webVisitorData: String? = null
    private val webPaceLock = Any()
    private var nextWebSlotMs: Long = 0L
    @Volatile private var adaptiveGapMs: Long = 350L
    private val inFlightWebCalls = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<JsonObject?>>()

    fun isWebRateLimited(): Boolean = System.currentTimeMillis() < webRateLimitedUntilMs
    fun isUnderPressure(): Boolean = isWebRateLimited() || adaptiveGapMs > 500L
    private val rssEtags = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val rssChannelCache = java.util.concurrent.ConcurrentHashMap<String, List<VideoItem>>()
    private val suggestionCache = LinkedHashMap<String, Pair<Long, List<String>>>(48, 0.75f, true)
    private val commentsCache = LinkedHashMap<String, Pair<Long, CommentsPage>>(24, 0.75f, true)
    private val channelCache = LinkedHashMap<String, Pair<Long, ChannelPageResult>>(24, 0.75f, true)
    @Volatile private var subscriptionsFeedCache: Pair<Long, List<VideoItem>>? = null
    @Volatile private var cachedShortsFallback: List<VideoItem> = emptyList()
    private val nextResponseCache = LinkedHashMap<String, Pair<Long, JsonObject>>(16, 0.75f, true)
    private val searchCache = LinkedHashMap<String, Pair<Long, SearchResultPage>>(24, 0.75f, true)
    @Volatile private var shortsFeedCache: Pair<Long, FeedPage>? = null

    private val apiClient: OkHttpClient = SecureHttp.newBuilder(PolicyScope.API)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val transcriptClient: OkHttpClient = SecureHttp.newBuilder(PolicyScope.STREAM)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private fun webContext(includeVisitorData: Boolean = true): JsonObject = JsonObject().apply {
        add("client", JsonObject().apply {
            addProperty("clientName", "WEB")
            addProperty("clientVersion", ExtractorPrefs.getWebVersion())
            addProperty("platform", "DESKTOP")
            addProperty("hl", "en")
            addProperty("gl", "IN")
            val vd = if (includeVisitorData) webVisitorData else null
            if (!vd.isNullOrBlank()) {
                addProperty("visitorData", vd)
            }
        })
    }

    fun extractVideoIdFromUrl(input: String): String? {
        val trimmed = input.trim()
        val patterns = listOf(
            Regex("""(?:youtube\.com/watch\?(?:.*&)?v=|youtu\.be/|youtube\.com/shorts/|youtube\.com/live/)([A-Za-z0-9_-]{11})"""),
            Regex("""^([A-Za-z0-9_-]{11})$""")
        )
        for (p in patterns) {
            val m = p.find(trimmed)
            if (m != null) return m.groupValues[1]
        }
        return null
    }

    suspend fun fetchHomeFeedPage(continuation: String? = null): HomeFeedResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (now < webRateLimitedUntilMs) {
            val waitSec = ((webRateLimitedUntilMs - now) / 1000L).coerceAtLeast(1L)
            return@withContext HomeFeedResult(emptyList(), errorMessage = "Rate-limited by YouTube — retry in ${waitSec}s")
        }
        if (continuation != null && continuation.startsWith("search_cont:")) {
            val rawTok = continuation.removePrefix("search_cont:")
            val page = searchVideosPage("trending", continuation = rawTok)
            return@withContext HomeFeedResult(
                videos = page.videos,
                continuationToken = page.continuationToken?.let { "search_cont:$it" },
                errorMessage = page.errorMessage
            )
        }
        try {
            val tryBrowse = continuation != null || now >= homeBrowseBlockedUntilMs
            val root = if (tryBrowse) {
                val payload = JsonObject().apply {
                    add("context", webContext())
                    if (!continuation.isNullOrBlank()) {
                        addProperty("continuation", continuation)
                    } else {
                        addProperty("browseId", "FEwhat_to_watch")
                    }
                }
                postJson(BROWSE_URL, payload).also { res ->
                    if (res == null && continuation == null) {
                        homeBrowseBlockedUntilMs = System.currentTimeMillis() + 15L * 60L * 1000L
                    }
                }
            } else null
            if (root != null) {
                val parsed = parseHomeFeedJson(root)
                if (parsed.videos.isNotEmpty() || continuation != null) {
                    return@withContext parsed
                }
            }
            if (continuation == null) {
                val trending = searchVideosPage("trending").let {
                    if (it.videos.isNotEmpty()) it else searchVideosPage("music gaming tech")
                }
                return@withContext HomeFeedResult(
                    videos = trending.videos,
                    continuationToken = trending.continuationToken?.let { "search_cont:$it" },
                    errorMessage = if (trending.videos.isEmpty()) trending.errorMessage else null
                )
            }
            HomeFeedResult(
                emptyList(),
                errorMessage = if (System.currentTimeMillis() < webRateLimitedUntilMs) {
                    "Rate-limited by YouTube (HTTP 429)"
                } else {
                    "Could not load feed — check connection"
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            DiagnosticLogger.log("home", "HOME_ERR", "${t.javaClass.simpleName}: ${DiagnosticSanitizer.sanitize(t.message)}")
            HomeFeedResult(emptyList(), errorMessage = "Could not load feed — check connection")
        }
    }

    fun parseHomeFeedJson(root: JsonObject): HomeFeedResult {
        val videos = mutableListOf<VideoItem>()
        val shorts = mutableListOf<VideoItem>()
        val chips = mutableListOf<FeedChip>()

        collectFeedFilterChips(root, chips)
        collectShortsRenderers(root, shorts)
        collectVideoRenderers(root, videos)

        val distinctShorts = shorts.distinctBy { it.id }.take(20)
        if (distinctShorts.isNotEmpty()) cachedShortsFallback = distinctShorts
        val shortIds = distinctShorts.map { it.id }.toSet()
        val distinctVideos = videos.filterNot { it.isShort || shortIds.contains(it.id) }
            .distinctBy { it.id }
            .take(40)
        val next = extractContinuationToken(root)

        return HomeFeedResult(
            videos = distinctVideos,
            shorts = distinctShorts,
            chips = chips.distinctBy { it.label },
            continuationToken = next
        )
    }

    suspend fun searchVideosPage(
        query: String,
        filterParams: String? = null,
        continuation: String? = null
    ): FeedPage = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank() && continuation.isNullOrBlank()) return@withContext FeedPage(emptyList())
        if (continuation == null) {
            val directId = extractVideoIdFromUrl(trimmed)
            if (directId != null) {
                return@withContext FeedPage(
                    listOf(
                        VideoItem(
                            id = directId,
                            title = "YouTube Video ($directId)",
                            channelName = "Direct Link",
                            thumbnailUrl = "https://i.ytimg.com/vi/$directId/hq720.jpg"
                        )
                    )
                )
            }
        }
        val now = System.currentTimeMillis()
        if (now < webRateLimitedUntilMs) {
            val waitSec = ((webRateLimitedUntilMs - now) / 1000L).coerceAtLeast(1L)
            return@withContext FeedPage(emptyList(), errorMessage = "Rate-limited by YouTube — retry in ${waitSec}s")
        }
        try {
            val payload = JsonObject().apply {
                add("context", webContext())
                if (!continuation.isNullOrBlank()) {
                    addProperty("continuation", continuation)
                } else {
                    addProperty("query", trimmed)
                    if (!filterParams.isNullOrBlank()) addProperty("params", filterParams)
                }
            }
            val root = postJson(SEARCH_URL, payload)
                ?: return@withContext FeedPage(
                    emptyList(),
                    errorMessage = if (System.currentTimeMillis() < webRateLimitedUntilMs) "Rate-limited by YouTube (HTTP 429)" else "Search request failed — check connection"
                )
            val results = mutableListOf<VideoItem>()
            collectVideoRenderers(root, results)
            if (results.isEmpty()) {
                val mixed = parseSearchPageJson(root)
                mixed.items.forEach { item ->
                    if (item is SearchResultItem.VideoResult) results.add(item.video)
                }
            }
            val next = extractContinuationToken(root)
            FeedPage(results.distinctBy { it.id }.take(40), next)
        } catch (_: Throwable) {
            FeedPage(emptyList(), errorMessage = "Search request failed — check connection")
        }
    }

    suspend fun fetchTrendingFeedPage(continuation: String? = null): FeedPage = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (now < webRateLimitedUntilMs) {
            val waitSec = ((webRateLimitedUntilMs - now) / 1000L).coerceAtLeast(1L)
            return@withContext FeedPage(emptyList(), errorMessage = "Rate-limited by YouTube — retry in ${waitSec}s")
        }
        searchVideosPage("trending", continuation = continuation)
    }

    suspend fun searchVideos(query: String, filterParams: String? = null): List<VideoItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return@withContext emptyList()

        val directId = extractVideoIdFromUrl(trimmed)
        if (directId != null) {
            return@withContext listOf(
                VideoItem(
                    id = directId,
                    title = "YouTube Video ($directId)",
                    channelName = "Direct Link",
                    thumbnailUrl = "https://i.ytimg.com/vi/$directId/hq720.jpg"
                )
            )
        }

        val payload = JsonObject().apply {
            add("context", webContext())
            addProperty("query", trimmed)
            if (!filterParams.isNullOrBlank()) {
                addProperty("params", filterParams)
            }
        }

        try {
            val root = postJson(SEARCH_URL, payload) ?: return@withContext emptyList()
            val results = mutableListOf<VideoItem>()
            collectVideoRenderers(root, results)
            results.distinctBy { it.id }.take(40)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun fetchTrendingFeed(): List<VideoItem> = withContext(Dispatchers.IO) {
        val payload = JsonObject().apply {
            add("context", webContext())
            addProperty("browseId", "FEwhat_to_watch")
        }
        try {
            val root = postJson(BROWSE_URL, payload)
            val results = mutableListOf<VideoItem>()
            if (root != null) {
                collectVideoRenderers(root, results)
            }
            if (results.isEmpty()) {
                return@withContext searchVideos("trending technology music gaming 4k")
            }
            results.distinctBy { it.id }.take(35)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun getOrFetchNextJson(videoId: String): JsonObject? {
        val now = System.currentTimeMillis()
        synchronized(nextResponseCache) {
            nextResponseCache[videoId]?.takeIf { now - it.first < 2L * 60L * 1000L }?.second?.let { return it }
        }
        if (now < webRateLimitedUntilMs) return null
        val payload = JsonObject().apply {
            add("context", webContext())
            addProperty("videoId", videoId)
        }
        val root = postJson(NEXT_URL, payload) ?: return null
        synchronized(nextResponseCache) {
            if (nextResponseCache.size >= 16) {
                nextResponseCache.keys.firstOrNull()?.let { nextResponseCache.remove(it) }
            }
            nextResponseCache[videoId] = System.currentTimeMillis() to root
        }
        return root
    }

    suspend fun fetchRelatedVideos(videoId: String): List<VideoItem> = withContext(Dispatchers.IO) {
        try {
            val root = getOrFetchNextJson(videoId) ?: return@withContext emptyList()
            val results = mutableListOf<VideoItem>()
            collectCompactVideoRenderers(root, results)
            results.filter { it.id != videoId }.distinctBy { it.id }.take(25)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun fetchSuggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        val key = query.trim().lowercase()
        if (key.isBlank()) return@withContext emptyList()
        val now = System.currentTimeMillis()
        synchronized(suggestionCache) {
            val cached = suggestionCache[key]
            if (cached != null && now - cached.first < 10L * 60L * 1000L) {
                return@withContext cached.second
            }
        }
        try {
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            val url = "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q=$encoded"
            val req = Request.Builder().url(url).get().build()
            apiClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val raw = runCatching { resp.readCapped(1024L * 1024L) }.getOrNull() ?: return@withContext emptyList()
                val arr = gson.fromJson(raw, JsonArray::class.java) ?: return@withContext emptyList()
                if (arr.size() < 2) return@withContext emptyList()
                val suggestions = arr.get(1).asJsonArray
                val list = suggestions.mapNotNull { it.takeIf { el -> el.isJsonPrimitive }?.asString }.take(8)
                synchronized(suggestionCache) {
                    if (suggestionCache.size >= 40) {
                        val oldest = suggestionCache.keys.firstOrNull()
                        if (oldest != null) suggestionCache.remove(oldest)
                    }
                    suggestionCache[key] = now to list
                }
                list
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun reservePaceSlot() {
        val waitMs = synchronized(webPaceLock) {
            val now = System.currentTimeMillis()
            val slot = maxOf(now, nextWebSlotMs)
            nextWebSlotMs = slot + adaptiveGapMs
            (slot - now).coerceAtMost(2_000L)
        }
        if (waitMs > 0L) {
            try { Thread.sleep(waitMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }

    private fun postJson(
        url: String,
        body: JsonObject,
        allow400Retry: Boolean = true,
        overrideWebVersion: String? = null
    ): JsonObject? {
        val coalesceKey = if (allow400Retry && overrideWebVersion == null) "$url|${gson.toJson(body)}" else null
        if (coalesceKey != null) {
            val newFuture = java.util.concurrent.CompletableFuture<JsonObject?>()
            val existing = inFlightWebCalls.putIfAbsent(coalesceKey, newFuture)
            if (existing != null) {
                return try { existing.get(25, TimeUnit.SECONDS) } catch (_: Exception) { null }
            }
            return try {
                val res = executePostJson(url, body, allow400Retry, overrideWebVersion)
                newFuture.complete(res)
                res
            } catch (ce: CancellationException) {
                newFuture.complete(null)
                throw ce
            } catch (t: Throwable) {
                newFuture.complete(null)
                null
            } finally {
                inFlightWebCalls.remove(coalesceKey, newFuture)
            }
        }
        return executePostJson(url, body, allow400Retry, overrideWebVersion)
    }

    private fun executePostJson(
        url: String,
        body: JsonObject,
        allow400Retry: Boolean = true,
        overrideWebVersion: String? = null
    ): JsonObject? {
        reservePaceSlot()
        val startMs = System.currentTimeMillis()
        val ver = overrideWebVersion ?: ExtractorPrefs.getWebVersion()
        val bodyToSend = if (overrideWebVersion != null) {
            body.deepCopy().apply {
                val ctx = getAsJsonObject("context")?.deepCopy() ?: webContext(includeVisitorData = false)
                ctx.getAsJsonObject("client")?.addProperty("clientVersion", overrideWebVersion)
                add("context", ctx)
            }
        } else {
            body
        }
        val bodyVd = bodyToSend.getAsJsonObject("context")
            ?.getAsJsonObject("client")
            ?.get("visitorData")?.takeIf { it.isJsonPrimitive }?.asString
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                .header("Content-Type", "application/json")
                .header("Origin", "https://www.youtube.com")
                .header("Referer", "https://www.youtube.com/")
                .header("X-YouTube-Client-Name", "1")
                .header("X-YouTube-Client-Version", ver)
            if (!bodyVd.isNullOrBlank()) {
                reqBuilder.header("X-Goog-Visitor-Id", bodyVd)
            }
            val req = reqBuilder
                .post(gson.toJson(bodyToSend).toRequestBody(jsonMediaType))
                .build()
            apiClient.newCall(req).execute().use { resp ->
                val latency = System.currentTimeMillis() - startMs
                if (!resp.isSuccessful) {
                    val errInfo = runCatching { resp.peekBody(600).string() }.getOrNull()
                        ?.let { b ->
                            Regex(""""(?:message|status)"\s*:\s*"([^"]{0,120})"""")
                                .findAll(b).joinToString(" | ") { it.groupValues[1] }
                        }.orEmpty()
                    val epName = url.substringBefore('?').substringAfter("/v1/")
                    val targetTag = bodyToSend.get("browseId")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: if (bodyToSend.has("continuation")) "cont" else ""
                    DiagnosticLogger.log("network", "WEB_HTTP_${resp.code}", "WEB $epName($targetTag) HTTP ${resp.code} v=$ver retry=$allow400Retry $errInfo")
                    if (resp.code == 400 && allow400Retry) {
                        webVisitorData = null
                        val cleanBody = bodyToSend.deepCopy().apply {
                            add("context", webContext(includeVisitorData = false))
                        }
                        val retried = postJson(url, cleanBody, allow400Retry = false, overrideWebVersion = overrideWebVersion)
                        if (retried != null) return retried
                        if (overrideWebVersion == null) {
                            return postJson(url, cleanBody, allow400Retry = false, overrideWebVersion = "2.20250501.00.00")
                        }
                        return null
                    }
                    if (resp.code == 429) {
                        synchronized(webPaceLock) {
                            consecutive429Count = (consecutive429Count + 1).coerceAtMost(4)
                            adaptiveGapMs = (adaptiveGapMs * 2L).coerceAtMost(1_500L)
                            val cooldownMs = (15_000L shl (consecutive429Count - 1)).coerceAtMost(60_000L)
                            webRateLimitedUntilMs = System.currentTimeMillis() + cooldownMs
                        }
                    }
                    ClientHealthRegistry.record(
                        ClientHealthSnapshot(
                            clientId = ClientHealthRegistry.CLIENT_WEB_SEARCH,
                            displayName = "WEB (Search / Home / Comments)",
                            configuredVersion = ver,
                            lastResult = "FAIL",
                            playabilityStatus = "HTTP ${resp.code}",
                            httpStatus = resp.code,
                            latencyMs = latency,
                            lastError = "HTTP ${resp.code} $epName $errInfo".trim()
                        )
                    )
                    return null
                }
                consecutive429Count = 0
                adaptiveGapMs = (adaptiveGapMs - 75L).coerceAtLeast(350L)
                val raw = runCatching { resp.readCapped(4L * 1024L * 1024L) }.getOrNull() ?: return null
                val json = gson.fromJson(raw, JsonObject::class.java)
                val newVisitorData = json?.getAsJsonObject("responseContext")
                    ?.get("visitorData")?.takeIf { it.isJsonPrimitive }?.asString
                if (!newVisitorData.isNullOrBlank()) {
                    webVisitorData = newVisitorData
                }
                ClientHealthRegistry.record(
                    ClientHealthSnapshot(
                        clientId = ClientHealthRegistry.CLIENT_WEB_SEARCH,
                        displayName = "WEB (Search / Home / Comments)",
                        configuredVersion = ver,
                        lastResult = "OK",
                        playabilityStatus = "OK",
                        httpStatus = resp.code,
                        latencyMs = latency,
                        lastSuccessMs = System.currentTimeMillis()
                    )
                )
                json
            }
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - startMs
            ClientHealthRegistry.record(
                ClientHealthSnapshot(
                    clientId = ClientHealthRegistry.CLIENT_WEB_SEARCH,
                    displayName = "WEB (Search / Home / Comments)",
                    configuredVersion = ver,
                    lastResult = "FAIL",
                    playabilityStatus = e.javaClass.simpleName,
                    latencyMs = latency,
                    lastError = e.javaClass.simpleName
                )
            )
            DiagnosticLogger.log("network", "WEB_ERR", "WEB API ${e.javaClass.simpleName} (${latency}ms)")
            Log.w(TAG, "InnerTube API call failed: ${DiagnosticSanitizer.sanitize(e.message)}")
            null
        }
    }

    private fun collectFeedFilterChips(el: JsonElement?, out: MutableList<FeedChip>) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.getAsJsonObject("feedFilterChipBarRenderer")?.let { bar ->
                    val contents = bar.getAsJsonArray("contents")
                    if (contents != null) {
                        for (item in contents) {
                            val chipObj = item.takeIf { it.isJsonObject }?.asJsonObject
                                ?.getAsJsonObject("chipCloudChipRenderer") ?: continue
                            val label = textOf(chipObj.get("text"))?.trim() ?: continue
                            if (label.isBlank()) continue
                            val token = chipObj.getAsJsonObject("navigationEndpoint")
                                ?.getAsJsonObject("continuationCommand")
                                ?.get("token")?.takeIf { it.isJsonPrimitive }?.asString
                            out.add(FeedChip(label = label, continuationToken = token))
                        }
                    }
                    return
                }
                for ((_, v) in obj.entrySet()) collectFeedFilterChips(v, out)
            }
            el.isJsonArray -> el.asJsonArray.forEach { collectFeedFilterChips(it, out) }
        }
    }

    private fun collectShortsRenderers(el: JsonElement?, out: MutableList<VideoItem>) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.getAsJsonObject("reelItemRenderer")?.let { r ->
                    parseReelItemRenderer(r)?.let { out.add(it) }
                    return
                }
                obj.getAsJsonObject("shortsLockupViewModel")?.let { s ->
                    parseShortsLockupViewModel(s)?.let { out.add(it) }
                    return
                }
                for ((_, v) in obj.entrySet()) collectShortsRenderers(v, out)
            }
            el.isJsonArray -> el.asJsonArray.forEach { collectShortsRenderers(it, out) }
        }
    }

    private fun parseReelItemRenderer(r: JsonObject): VideoItem? {
        return try {
            val id = r.get("videoId")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.length == 11 } ?: return null
            val title = textOf(r.get("headline"))?.takeIf { it.isNotBlank() } ?: "Short"
            val views = textOf(r.get("viewCountText")) ?: ""
            val thumb = r.getAsJsonObject("thumbnail")
                ?.getAsJsonArray("thumbnails")
                ?.lastOrNull()?.asJsonObject
                ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it }
                ?: "https://i.ytimg.com/vi/$id/hq720.jpg"
            val channelName = textOf(r.get("shortBylineText"))
                ?: textOf(r.get("longBylineText"))
                ?: "Shorts"
            val channelId = extractBrowseId(r.get("shortBylineText"))
                ?: extractBrowseId(r.get("longBylineText"))
                ?: ""
            VideoItem(
                id = id,
                title = title,
                channelName = channelName,
                channelId = channelId,
                viewCountText = views,
                thumbnailUrl = thumb,
                isShort = true
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseShortsLockupViewModel(s: JsonObject): VideoItem? {
        return try {
            val onTap = s.getAsJsonObject("onTap")?.getAsJsonObject("innertubeCommand")
            val urlFallback = onTap?.getAsJsonObject("commandMetadata")
                ?.getAsJsonObject("webCommandMetadata")
                ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { Regex("/shorts/([A-Za-z0-9_-]{11})").find(it)?.groupValues?.getOrNull(1) }
            val entityIdFallback = s.get("entityId")?.takeIf { it.isJsonPrimitive }?.asString
                ?.removePrefix("shorts-shelf-item-")
                ?.takeIf { it.length == 11 }
            val id = onTap?.getAsJsonObject("reelWatchEndpoint")?.get("videoId")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.length == 11 }
                ?: urlFallback
                ?: entityIdFallback
                ?: return null
            val meta = s.getAsJsonObject("overlayMetadata")
            val title = meta?.getAsJsonObject("primaryText")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() } ?: "Short"
            val views = meta?.getAsJsonObject("secondaryText")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val thumb = s.getAsJsonObject("thumbnail")
                ?.getAsJsonArray("sources")
                ?.lastOrNull()?.asJsonObject
                ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it }
                ?: "https://i.ytimg.com/vi/$id/hq720.jpg"
            VideoItem(
                id = id,
                title = title,
                channelName = "Shorts",
                viewCountText = views,
                thumbnailUrl = thumb,
                isShort = true
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun collectVideoRenderers(el: JsonElement?, out: MutableList<VideoItem>) {
        if (el == null) return
        if (el.isJsonObject) {
            val obj = el.asJsonObject
            if (obj.has("videoRenderer")) {
                parseVideoRenderer(obj.getAsJsonObject("videoRenderer"))?.let { out.add(it) }
                return
            }
            if (obj.has("lockupViewModel")) {
                parseLockupVideoViewModel(obj.getAsJsonObject("lockupViewModel"))?.let { out.add(it) }
                return
            }
            if (obj.has("channelVideoPlayerRenderer")) {
                parseVideoRenderer(obj.getAsJsonObject("channelVideoPlayerRenderer"))?.let { out.add(it) }
                return
            }
            for ((_, value) in obj.entrySet()) {
                collectVideoRenderers(value, out)
            }
        } else if (el.isJsonArray) {
            for (item in el.asJsonArray) {
                collectVideoRenderers(item, out)
            }
        }
    }

    private fun parseLockupVideoViewModel(lvm: JsonObject): VideoItem? {
        return try {
            val contentType = lvm.get("contentType")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            if (contentType.isNotBlank() && !contentType.contains("VIDEO", ignoreCase = true)) {
                return null
            }
            val id = lvm.get("contentId")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.length == 11 } ?: return null
            val meta = lvm.getAsJsonObject("metadata")?.getAsJsonObject("lockupMetadataViewModel")
            val title = meta?.getAsJsonObject("title")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() } ?: return null

            val metaParts = mutableListOf<String>()
            meta?.getAsJsonObject("metadata")?.getAsJsonObject("contentMetadataViewModel")
                ?.getAsJsonArray("metadataRows")?.forEach { row ->
                    row.takeIf { it.isJsonObject }?.asJsonObject?.getAsJsonArray("metadataParts")?.forEach { part ->
                        part.takeIf { it.isJsonObject }?.asJsonObject
                            ?.getAsJsonObject("text")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
                            ?.takeIf { it.isNotBlank() }?.let { metaParts.add(it) }
                    }
                }
            val channelName = metaParts.firstOrNull { !it.contains("view", true) && !it.contains("ago", true) } ?: "YouTube"
            val viewCount = metaParts.firstOrNull { it.contains("view", true) || it.contains("watching", true) } ?: ""
            val published = metaParts.firstOrNull { it.contains("ago", true) } ?: ""

            val channelId = meta?.getAsJsonObject("image")?.getAsJsonObject("decoratedAvatarViewModel")
                ?.getAsJsonObject("rendererContext")?.getAsJsonObject("commandContext")
                ?.getAsJsonObject("onTap")?.getAsJsonObject("innertubeCommand")
                ?.getAsJsonObject("browseEndpoint")?.get("browseId")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val channelAvatar = meta?.getAsJsonObject("image")?.getAsJsonObject("decoratedAvatarViewModel")
                ?.getAsJsonObject("avatar")?.getAsJsonObject("avatarViewModel")
                ?.getAsJsonObject("image")?.getAsJsonArray("sources")
                ?.lastOrNull()?.asJsonObject?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it } ?: ""

            val thumbObj = lvm.getAsJsonObject("contentImage")?.getAsJsonObject("thumbnailViewModel")
            val thumb = thumbObj?.getAsJsonObject("image")?.getAsJsonArray("sources")
                ?.lastOrNull()?.asJsonObject?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it }
                ?: "https://i.ytimg.com/vi/$id/hq720.jpg"

            var durationText = ""
            thumbObj?.getAsJsonArray("overlays")?.forEach { ov ->
                ov.takeIf { it.isJsonObject }?.asJsonObject
                    ?.getAsJsonObject("thumbnailOverlayBadgeViewModel")
                    ?.getAsJsonArray("thumbnailBadges")?.forEach { b ->
                        val t = b.takeIf { it.isJsonObject }?.asJsonObject
                            ?.getAsJsonObject("thumbnailBadgeViewModel")
                            ?.get("text")?.takeIf { it.isJsonPrimitive }?.asString
                        if (!t.isNullOrBlank() && durationText.isBlank()) durationText = t
                    }
            }
            val isLive = durationText.equals("LIVE", ignoreCase = true) || viewCount.contains("watching", true)
            VideoItem(
                id = id,
                title = title,
                channelName = channelName,
                channelId = channelId,
                durationSeconds = parseDurationSeconds(durationText),
                durationText = durationText,
                viewCountText = viewCount,
                publishedText = published,
                thumbnailUrl = thumb,
                isLive = isLive,
                channelThumbnailUrl = channelAvatar
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun collectCompactVideoRenderers(el: JsonElement?, out: MutableList<VideoItem>) {
        if (el == null) return
        if (el.isJsonObject) {
            val obj = el.asJsonObject
            if (obj.has("compactVideoRenderer")) {
                parseVideoRenderer(obj.getAsJsonObject("compactVideoRenderer"))?.let { out.add(it) }
                return
            }
            if (obj.has("lockupViewModel")) {
                parseLockupVideoViewModel(obj.getAsJsonObject("lockupViewModel"))?.let { out.add(it) }
                return
            }
            for ((_, value) in obj.entrySet()) {
                collectCompactVideoRenderers(value, out)
            }
        } else if (el.isJsonArray) {
            for (item in el.asJsonArray) {
                collectCompactVideoRenderers(item, out)
            }
        }
    }

    private fun parseVideoRenderer(r: JsonObject): VideoItem? {
        return try {
            val idEl = r.get("videoId")
            val id = if (idEl != null && idEl.isJsonPrimitive) idEl.asString.takeIf { it.length == 11 } else null
            if (id == null) return null
            val title = textOf(r.get("title"))?.takeIf { it.isNotBlank() } ?: return null
            val channelName = textOf(r.get("ownerText"))
                ?: textOf(r.get("longBylineText"))
                ?: textOf(r.get("shortBylineText"))
                ?: "YouTube"
            val channelId = extractBrowseId(r.get("ownerText"))
                ?: extractBrowseId(r.get("longBylineText"))
                ?: extractBrowseId(r.get("shortBylineText"))
                ?: r.getAsJsonObject("channelThumbnailSupportedRenderers")
                    ?.getAsJsonObject("channelThumbnailWithLinkRenderer")
                    ?.getAsJsonObject("navigationEndpoint")
                    ?.getAsJsonObject("browseEndpoint")
                    ?.get("browseId")?.takeIf { it.isJsonPrimitive }?.asString
                ?: ""

            val channelThumb = r.getAsJsonObject("channelThumbnailSupportedRenderers")
                ?.getAsJsonObject("channelThumbnailWithLinkRenderer")
                ?.getAsJsonObject("thumbnail")
                ?.getAsJsonArray("thumbnails")
                ?.lastOrNull()?.asJsonObject
                ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it }
                ?: r.getAsJsonObject("channelThumbnail")
                    ?.getAsJsonArray("thumbnails")
                    ?.lastOrNull()?.asJsonObject
                    ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                    ?.let { if (it.startsWith("//")) "https:$it" else it }
                ?: ""

            val durationText = textOf(r.get("lengthText")) ?: ""
            val viewCountText = textOf(r.get("shortViewCountText")) ?: textOf(r.get("viewCountText")) ?: ""
            val publishedText = textOf(r.get("publishedTimeText")) ?: ""
            val isUpcoming = r.has("upcomingEventData") || durationText.equals("UPCOMING", ignoreCase = true)
            val isLive = durationText.equals("LIVE", ignoreCase = true) ||
                viewCountText.contains("watching", ignoreCase = true)
            val navEp = r.getAsJsonObject("navigationEndpoint")
            val navUrl = navEp?.getAsJsonObject("commandMetadata")
                ?.getAsJsonObject("webCommandMetadata")
                ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val hasShortsOverlay = r.getAsJsonArray("thumbnailOverlays")?.any { ov ->
                ov.takeIf { it.isJsonObject }?.asJsonObject
                    ?.getAsJsonObject("thumbnailOverlayTimeStatusRenderer")
                    ?.get("style")?.takeIf { it.isJsonPrimitive }?.asString
                    ?.equals("SHORTS", ignoreCase = true) == true
            } == true
            val isShort = navEp?.has("reelWatchEndpoint") == true ||
                navUrl.contains("/shorts/", ignoreCase = true) ||
                hasShortsOverlay

            val badges = mutableListOf<String>()
            r.getAsJsonArray("badges")?.forEach { b ->
                val label = b.takeIf { it.isJsonObject }?.asJsonObject
                    ?.getAsJsonObject("metadataBadgeRenderer")
                    ?.get("label")?.takeIf { it.isJsonPrimitive }?.asString
                if (!label.isNullOrBlank()) badges.add(label)
            }
            if (isLive && badges.none { it.equals("LIVE", ignoreCase = true) }) badges.add("LIVE")
            if (isUpcoming && badges.none { it.equals("UPCOMING", ignoreCase = true) }) badges.add("UPCOMING")

            val snippet = textOf(
                r.getAsJsonArray("detailedMetadataSnippets")
                    ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("snippetText")
            ) ?: textOf(r.get("descriptionSnippet")) ?: ""

            val thumb = r.getAsJsonObject("thumbnail")
                ?.getAsJsonArray("thumbnails")
                ?.lastOrNull()?.asJsonObject
                ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it }
                ?: "https://i.ytimg.com/vi/$id/hq720.jpg"

            VideoItem(
                id = id,
                title = title,
                channelName = channelName,
                channelId = channelId,
                durationSeconds = parseDurationSeconds(durationText),
                durationText = when {
                    isLive -> "LIVE"
                    isUpcoming -> "UPCOMING"
                    else -> durationText
                },
                viewCountText = viewCountText,
                publishedText = publishedText,
                thumbnailUrl = thumb,
                isLive = isLive,
                channelThumbnailUrl = channelThumb,
                isShort = isShort,
                badges = badges.distinct(),
                descriptionSnippet = snippet,
                isUpcoming = isUpcoming
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractBrowseId(el: JsonElement?): String? {
        if (el == null || !el.isJsonObject) return null
        return el.asJsonObject
            .getAsJsonArray("runs")
            ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
            ?.getAsJsonObject("navigationEndpoint")
            ?.getAsJsonObject("browseEndpoint")
            ?.get("browseId")?.takeIf { it.isJsonPrimitive }?.asString
            ?.takeIf { it.isNotBlank() }
    }

    private fun textOf(el: JsonElement?): String? {
        if (el == null || !el.isJsonObject) return null
        val obj = el.asJsonObject
        obj.get("simpleText")?.takeIf { it.isJsonPrimitive }?.asString?.let { return it }
        val runs = obj.getAsJsonArray("runs") ?: return null
        return buildString {
            for (r in runs) {
                r.takeIf { it.isJsonObject }?.asJsonObject?.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.let { append(it) }
            }
        }.takeIf { it.isNotBlank() }
    }

    private fun parseDurationSeconds(text: String): Int {
        if (text.isBlank() || text.equals("LIVE", ignoreCase = true) || text.equals("UPCOMING", ignoreCase = true)) return 0
        val parts = text.split(":").mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0
        }
    }

    suspend fun fetchVideoDetails(videoId: String): VideoDetails = withContext(Dispatchers.IO) {
        try {
            val root = getOrFetchNextJson(videoId) ?: return@withContext VideoDetails()
            parseVideoDetailsJson(root)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            VideoDetails()
        }
    }

    fun parseVideoDetailsJson(root: JsonObject): VideoDetails {
        val description = extractDescription(root)
        val chapters = parseChaptersFromDescription(description)
        val commentsToken = findCommentsToken(root)
        val commentCount = findCommentCountText(root)
        val primary = findJsonObjectByKey(root, "videoPrimaryInfoRenderer")
        val secondary = findJsonObjectByKey(root, "videoSecondaryInfoRenderer")
        val owner = secondary?.getAsJsonObject("owner")?.getAsJsonObject("videoOwnerRenderer")

        val viewCountText = primary?.getAsJsonObject("viewCount")
            ?.getAsJsonObject("videoViewCountRenderer")
            ?.let { textOf(it.get("shortViewCount")) ?: textOf(it.get("viewCount")) }
            ?: ""
        val publishedText = textOf(primary?.get("relativeDateText"))
            ?: textOf(primary?.get("dateText"))
            ?: ""
        val likeCountText = extractLikeCountText(primary) ?: ""

        val channelName = textOf(owner?.get("title")) ?: ""
        val channelId = extractBrowseId(owner?.get("title"))
            ?: owner?.getAsJsonObject("navigationEndpoint")
                ?.getAsJsonObject("browseEndpoint")
                ?.get("browseId")?.takeIf { it.isJsonPrimitive }?.asString
            ?: ""
        val channelThumb = owner?.getAsJsonObject("thumbnail")
            ?.getAsJsonArray("thumbnails")
            ?.lastOrNull()?.asJsonObject
            ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
            ?.let { if (it.startsWith("//")) "https:$it" else it }
            ?: ""
        val subscriberCountText = textOf(owner?.get("subscriberCountText")) ?: ""
        val channelVerified = owner?.getAsJsonArray("badges")?.any { b ->
            val style = b.takeIf { it.isJsonObject }?.asJsonObject
                ?.getAsJsonObject("metadataBadgeRenderer")
                ?.get("style")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            style.contains("VERIFIED", ignoreCase = true)
        } == true

        return VideoDetails(
            description = description,
            chapters = chapters,
            likeCountText = likeCountText,
            commentCountText = commentCount,
            commentsToken = commentsToken,
            viewCountText = viewCountText,
            publishedText = publishedText,
            channelName = channelName,
            channelId = channelId,
            channelThumbnailUrl = channelThumb,
            subscriberCountText = subscriberCountText,
            channelVerified = channelVerified
        )
    }

    private fun findJsonObjectByKey(el: JsonElement?, targetKey: String): JsonObject? {
        if (el == null) return null
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.getAsJsonObject(targetKey)?.let { return it }
                for ((_, v) in obj.entrySet()) {
                    findJsonObjectByKey(v, targetKey)?.let { return it }
                }
            }
            el.isJsonArray -> {
                for (item in el.asJsonArray) {
                    findJsonObjectByKey(item, targetKey)?.let { return it }
                }
            }
        }
        return null
    }

    private fun extractLikeCountText(primary: JsonObject?): String? {
        if (primary == null) return null
        fun findLike(el: JsonElement?): String? {
            if (el == null) return null
            when {
                el.isJsonObject -> {
                    val obj = el.asJsonObject
                    obj.getAsJsonObject("likeButtonViewModel")
                        ?.getAsJsonObject("likeButtonViewModel")
                        ?.getAsJsonObject("toggleButtonViewModel")
                        ?.getAsJsonObject("toggleButtonViewModel")
                        ?.getAsJsonObject("defaultButtonViewModel")
                        ?.getAsJsonObject("buttonViewModel")
                        ?.get("title")?.takeIf { it.isJsonPrimitive }?.asString
                        ?.takeIf { it.isNotBlank() && !it.equals("Like", ignoreCase = true) }
                        ?.let { return it }
                    obj.getAsJsonObject("segmentedLikeDislikeButtonRenderer")
                        ?.getAsJsonObject("likeButton")
                        ?.getAsJsonObject("toggleButtonRenderer")
                        ?.let { tb ->
                            textOf(tb.get("defaultText"))?.takeIf { !it.equals("Like", ignoreCase = true) }?.let { return it }
                        }
                    for ((_, v) in obj.entrySet()) {
                        findLike(v)?.let { return it }
                    }
                }
                el.isJsonArray -> {
                    for (item in el.asJsonArray) {
                        findLike(item)?.let { return it }
                    }
                }
            }
            return null
        }
        return findLike(primary)
    }

    suspend fun fetchComments(continuationToken: String): Pair<List<CommentItem>, String?> {
        val page = fetchCommentsPage(continuationToken)
        return page.comments to page.continuationToken
    }

    suspend fun fetchCommentsPage(continuationToken: String): CommentsPage = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        synchronized(commentsCache) {
            val cached = commentsCache[continuationToken]
            if (cached != null && now - cached.first < 5L * 60L * 1000L) {
                return@withContext cached.second
            }
        }
        val body = JsonObject().apply {
            add("context", webContext())
            addProperty("continuation", continuationToken)
        }
        try {
            val root = postJson(NEXT_URL, body)
                ?: return@withContext CommentsPage(emptyList(), errorMessage = "Could not load comments — check connection")
            val page = parseCommentsJson(root)
            if (page.comments.isNotEmpty()) {
                synchronized(commentsCache) {
                    if (commentsCache.size >= 24) {
                        commentsCache.keys.firstOrNull()?.let { commentsCache.remove(it) }
                    }
                    commentsCache[continuationToken] = now to page
                }
            }
            page
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            CommentsPage(emptyList(), errorMessage = "Could not load comments")
        }
    }

    private fun JsonObject.objOrNull(key: String): JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.arrOrNull(key: String): JsonArray? =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray

    fun parseCommentsJson(root: JsonObject): CommentsPage {
        val sortOptions = mutableListOf<CommentSortOption>()
        collectCommentSortOptions(root, sortOptions)

        val replyTokensByCommentId = HashMap<String, String>()
        val pinnedIds = HashSet<String>()
        collectCommentThreadMetadata(root, replyTokensByCommentId, pinnedIds)

        val out = mutableListOf<CommentItem>()
        collectCommentEntityPayloads(root, out, replyTokensByCommentId, pinnedIds)
        if (out.isEmpty()) {
            collectLegacyCommentRenderers(root, out, replyTokensByCommentId, pinnedIds)
        }

        val disabled = containsDisabledCommentsMessage(root)
        val nextToken = extractCommentsNextToken(root)
        return CommentsPage(
            comments = out.distinctBy { it.id },
            continuationToken = nextToken,
            sortOptions = sortOptions.distinctBy { it.label },
            commentsDisabled = disabled
        )
    }

    private fun extractDescription(el: JsonElement?): String {
        if (el == null) return ""
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.objOrNull("videoSecondaryInfoRenderer")?.let { sec ->
                    sec.objOrNull("attributedDescription")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString?.let { return it }
                    sec.objOrNull("description")?.let { desc ->
                        textOf(desc)?.let { return it }
                    }
                }
                for ((_, v) in obj.entrySet()) {
                    val found = extractDescription(v)
                    if (found.isNotEmpty()) return found
                }
            }
            el.isJsonArray -> {
                for (item in el.asJsonArray) {
                    val found = extractDescription(item)
                    if (found.isNotEmpty()) return found
                }
            }
        }
        return ""
    }

    fun parseChaptersFromDescription(description: String): List<VideoChapter> {
        if (description.isBlank()) return emptyList()
        val lineRegex = Regex("""(?:^|\s)((?:\d{1,2}:)?\d{1,2}:\d{2})(?:\s*[-–—|:]?\s*)(.+)$""")
        val chapters = mutableListOf<VideoChapter>()
        for (line in description.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val m = lineRegex.find(trimmed) ?: continue
            val sec = parseDurationSeconds(m.groupValues[1])
            val title = m.groupValues[2].trim().trimStart('-', '–', '—', '|', ':').trim()
            if (title.isNotEmpty() && sec >= 0) {
                chapters.add(VideoChapter(title = title.take(80), startMs = sec * 1000L))
            }
        }
        val distinct = chapters.distinctBy { it.startMs }.sortedBy { it.startMs }
        return if (distinct.size >= 2) distinct else emptyList()
    }

    private fun findCommentsToken(el: JsonElement?): String? {
        if (el == null) return null
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                val sectionId = obj.get("sectionIdentifier")?.takeIf { it.isJsonPrimitive }?.asString
                val targetId = obj.get("targetId")?.takeIf { it.isJsonPrimitive }?.asString
                val panelId = obj.get("panelIdentifier")?.takeIf { it.isJsonPrimitive }?.asString
                if (sectionId == "comment-item-section" ||
                    targetId?.contains("comments-section", ignoreCase = true) == true ||
                    panelId?.contains("comments-section", ignoreCase = true) == true
                ) {
                    findContinuationToken(obj)?.let { return it }
                }
                for ((_, v) in obj.entrySet()) {
                    findCommentsToken(v)?.let { return it }
                }
                obj.objOrNull("commentsEntryPointHeaderRenderer")?.let { hdr ->
                    findContinuationToken(hdr)?.let { return it }
                }
            }
            el.isJsonArray -> {
                for (item in el.asJsonArray) {
                    findCommentsToken(item)?.let { return it }
                }
            }
        }
        return null
    }

    private fun findCommentCountText(el: JsonElement?): String {
        if (el == null) return ""
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.objOrNull("commentsEntryPointHeaderRenderer")?.let { hdr ->
                    textOf(hdr.get("commentCount"))?.let { return it }
                }
                for ((_, v) in obj.entrySet()) {
                    val found = findCommentCountText(v)
                    if (found.isNotEmpty()) return found
                }
            }
            el.isJsonArray -> {
                for (item in el.asJsonArray) {
                    val found = findCommentCountText(item)
                    if (found.isNotEmpty()) return found
                }
            }
        }
        return ""
    }

    private fun extractContinuationToken(el: JsonElement?): String? {
        val tokens = mutableListOf<String>()
        fun collect(node: JsonElement?) {
            if (node == null) return
            when {
                node.isJsonObject -> {
                    val obj = node.asJsonObject
                    obj.objOrNull("continuationItemRenderer")?.let { cir ->
                        findContinuationToken(cir)?.let { tokens.add(it) }
                    }
                    for ((_, v) in obj.entrySet()) collect(v)
                }
                node.isJsonArray -> node.asJsonArray.forEach { collect(it) }
            }
        }
        collect(el)
        return tokens.lastOrNull()
    }

    private fun findContinuationToken(el: JsonElement?): String? {
        if (el == null) return null
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.objOrNull("continuationCommand")?.get("token")?.takeIf { it.isJsonPrimitive }?.asString?.let { return it }
                obj.objOrNull("nextContinuationData")?.get("continuation")?.takeIf { it.isJsonPrimitive }?.asString?.let { return it }
                obj.objOrNull("reloadContinuationItemsCommand")?.get("continuation")?.takeIf { it.isJsonPrimitive }?.asString?.let { return it }
                for ((_, v) in obj.entrySet()) {
                    findContinuationToken(v)?.let { return it }
                }
            }
            el.isJsonArray -> {
                for (item in el.asJsonArray) {
                    findContinuationToken(item)?.let { return it }
                }
            }
        }
        return null
    }

    private fun collectCommentSortOptions(el: JsonElement?, out: MutableList<CommentSortOption>) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.objOrNull("sortFilterSubMenuRenderer")?.arrOrNull("subMenuItems")?.forEach { item ->
                    val m = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                    val title = m.get("title")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
                    val token = findContinuationToken(m) ?: return@forEach
                    out.add(CommentSortOption(label = title, token = token))
                }
                for ((_, v) in obj.entrySet()) collectCommentSortOptions(v, out)
            }
            el.isJsonArray -> el.asJsonArray.forEach { collectCommentSortOptions(it, out) }
        }
    }

    private fun collectCommentThreadMetadata(
        el: JsonElement?,
        replyTokens: MutableMap<String, String>,
        pinnedIds: MutableSet<String>
    ) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.objOrNull("commentThreadRenderer")?.let { tr ->
                    val cid = tr.objOrNull("commentViewModel")
                        ?.objOrNull("commentViewModel")
                        ?.get("commentId")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: tr.objOrNull("comment")
                            ?.objOrNull("commentRenderer")
                            ?.get("commentId")?.takeIf { it.isJsonPrimitive }?.asString
                    if (!cid.isNullOrBlank()) {
                        val hasPinned = tr.objOrNull("commentViewModel")
                            ?.objOrNull("commentViewModel")
                            ?.has("pinnedText") == true ||
                            tr.objOrNull("comment")?.objOrNull("commentRenderer")?.has("pinnedCommentBadge") == true
                        if (hasPinned) pinnedIds.add(cid)
                        val rTok = tr.objOrNull("replies")?.let { findContinuationToken(it) }
                        if (!rTok.isNullOrBlank()) replyTokens[cid] = rTok
                    }
                }
                for ((_, v) in obj.entrySet()) collectCommentThreadMetadata(v, replyTokens, pinnedIds)
            }
            el.isJsonArray -> el.asJsonArray.forEach { collectCommentThreadMetadata(it, replyTokens, pinnedIds) }
        }
    }

    private fun extractCommentsNextToken(el: JsonElement?): String? {
        if (el == null) return null
        val topTokens = mutableListOf<String>()
        fun scan(node: JsonElement?) {
            if (node == null) return
            when {
                node.isJsonObject -> {
                    val obj = node.asJsonObject
                    // Skip nested commentThreadRenderer replies so reply tokens aren't treated as main page continuation
                    if (obj.has("replies")) {
                        for ((k, v) in obj.entrySet()) {
                            if (k != "replies") scan(v)
                        }
                        return
                    }
                    obj.objOrNull("continuationItemRenderer")?.let { cir ->
                        findContinuationToken(cir)?.let { topTokens.add(it) }
                    }
                    for ((_, v) in obj.entrySet()) scan(v)
                }
                node.isJsonArray -> node.asJsonArray.forEach { scan(it) }
            }
        }
        scan(el)
        return topTokens.lastOrNull()
    }

    private fun containsDisabledCommentsMessage(el: JsonElement?): Boolean {
        if (el == null) return false
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                    if (it.contains("Comments are turned off", ignoreCase = true)) return true
                }
                obj.get("simpleText")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                    if (it.contains("Comments are turned off", ignoreCase = true)) return true
                }
                for ((_, v) in obj.entrySet()) {
                    if (containsDisabledCommentsMessage(v)) return true
                }
            }
            el.isJsonArray -> {
                for (item in el.asJsonArray) {
                    if (containsDisabledCommentsMessage(item)) return true
                }
            }
        }
        return false
    }

    private fun collectCommentEntityPayloads(
        el: JsonElement?,
        out: MutableList<CommentItem>,
        replyTokens: Map<String, String>,
        pinnedIds: Set<String>
    ) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.objOrNull("commentEntityPayload")?.let { p ->
                    val props = p.objOrNull("properties")
                    val authorObj = p.objOrNull("author")
                    val toolbar = p.objOrNull("toolbar")
                    val id = props?.get("commentId")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: p.get("key")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: ""
                    val content = props?.objOrNull("content")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: textOf(props?.get("content"))
                        ?: ""
                    val author = authorObj?.get("displayName")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: textOf(authorObj?.get("displayName"))
                        ?: authorObj?.get("handle")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: "User"
                    val avatar = authorObj?.get("avatarThumbnailUrl")?.takeIf { it.isJsonPrimitive }?.asString
                        ?.let { if (it.startsWith("//")) "https:$it" else it } ?: ""
                    val channelId = authorObj?.get("channelId")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    val isCreator = authorObj?.get("isCreator")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
                    val isHearted = !toolbar?.get("heartActiveTooltip")?.takeIf { it.isJsonPrimitive }?.asString.isNullOrBlank()
                    val isPinned = pinnedIds.contains(id)
                    val pub = props?.get("publishedTime")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    val likes = toolbar?.get("likeCountNotliked")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    val replies = toolbar?.get("replyCount")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    val replyToken = replyTokens[id]
                    val memberBadge = authorObj?.get("sponsorBadgeA11y")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    if (id.isNotEmpty() && content.isNotEmpty()) {
                        out.add(
                            CommentItem(
                                id = id,
                                author = author,
                                text = content,
                                publishedText = pub,
                                likeCountText = likes,
                                replyCountText = replies,
                                authorThumbnailUrl = avatar,
                                authorChannelId = channelId,
                                isPinned = isPinned,
                                isHearted = isHearted,
                                isCreator = isCreator,
                                replyToken = replyToken,
                                memberBadge = memberBadge
                            )
                        )
                    }
                }
                for ((_, v) in obj.entrySet()) collectCommentEntityPayloads(v, out, replyTokens, pinnedIds)
            }
            el.isJsonArray -> el.asJsonArray.forEach { collectCommentEntityPayloads(it, out, replyTokens, pinnedIds) }
        }
    }

    private fun collectLegacyCommentRenderers(
        el: JsonElement?,
        out: MutableList<CommentItem>,
        replyTokens: Map<String, String>,
        pinnedIds: Set<String>
    ) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.objOrNull("commentRenderer")?.let { c ->
                    val id = c.get("commentId")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    val author = textOf(c.get("authorText")) ?: "User"
                    val content = textOf(c.get("contentText")) ?: ""
                    val pub = textOf(c.get("publishedTimeText")) ?: ""
                    val likes = textOf(c.get("voteCount")) ?: ""
                    val avatar = c.objOrNull("authorThumbnail")
                        ?.arrOrNull("thumbnails")
                        ?.lastOrNull()?.asJsonObject
                        ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                        ?.let { if (it.startsWith("//")) "https:$it" else it } ?: ""
                    val channelId = c.objOrNull("authorEndpoint")
                        ?.objOrNull("browseEndpoint")
                        ?.get("browseId")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    val isCreator = c.get("authorIsChannelOwner")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
                    val isPinned = pinnedIds.contains(id) || c.has("pinnedCommentBadge")
                    val isHearted = c.objOrNull("actionButtons")
                        ?.objOrNull("commentActionButtonsRenderer")
                        ?.has("creatorHeart") == true
                    val memberBadge = c.objOrNull("sponsorCommentBadge")
                        ?.objOrNull("sponsorCommentBadgeRenderer")
                        ?.get("tooltip")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    if (id.isNotEmpty() && content.isNotEmpty()) {
                        out.add(
                            CommentItem(
                                id = id,
                                author = author,
                                text = content,
                                publishedText = pub,
                                likeCountText = likes,
                                authorThumbnailUrl = avatar,
                                authorChannelId = channelId,
                                isPinned = isPinned,
                                isHearted = isHearted,
                                isCreator = isCreator,
                                replyToken = replyTokens[id],
                                memberBadge = memberBadge
                            )
                        )
                    }
                }
                for ((_, v) in obj.entrySet()) collectLegacyCommentRenderers(v, out, replyTokens, pinnedIds)
            }
            el.isJsonArray -> el.asJsonArray.forEach { collectLegacyCommentRenderers(it, out, replyTokens, pinnedIds) }
        }
    }

    suspend fun fetchChannelVideos(channel: ChannelItem): List<VideoItem> = withContext(Dispatchers.IO) {
        try {
            if (channel.id.startsWith("UC")) {
                val body = JsonObject().apply {
                    add("context", webContext())
                    addProperty("browseId", channel.id)
                    addProperty("params", "EgZ2aWRlb3PyBgQKAjoA")
                }
                val root = postJson(BROWSE_URL, body)
                if (root != null) {
                    val list = mutableListOf<VideoItem>()
                    collectVideoRenderers(root, list)
                    collectGridVideoRenderers(root, list, channel.name, channel.id)
                    val distinct = list.distinctBy { it.id }.take(30)
                    if (distinct.isNotEmpty()) return@withContext distinct
                }
            }
            val searched = searchVideos(channel.name)
            searched.filter {
                it.channelId == channel.id || it.channelName.equals(channel.name, ignoreCase = true)
            }.ifEmpty { searched.take(15) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun fetchChannelRss(channel: ChannelItem): List<Pair<String, VideoItem>> {
        if (!channel.id.startsWith("UC")) return emptyList()
        return try {
            val url = "https://www.youtube.com/feeds/videos.xml?channel_id=${channel.id}"
            val req = Request.Builder().url(url).get().build()
            apiClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val xml = runCatching { resp.readCapped(1024L * 1024L) }.getOrNull() ?: return emptyList()
                val entryRegex = Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL)
                val vidRegex = Regex("<yt:videoId>([A-Za-z0-9_-]{11})</yt:videoId>")
                val titleRegex = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
                val pubRegex = Regex("<published>(.*?)</published>")
                val out = mutableListOf<Pair<String, VideoItem>>()
                for (m in entryRegex.findAll(xml).take(8)) {
                    val block = m.groupValues[1]
                    val id = vidRegex.find(block)?.groupValues?.getOrNull(1) ?: continue
                    val rawTitle = titleRegex.find(block)?.groupValues?.getOrNull(1)
                        ?.replace("&amp;", "&")?.replace("&lt;", "<")?.replace("&gt;", ">")
                        ?.replace("&quot;", "\"")?.replace("&#39;", "'")
                        ?.trim() ?: continue
                    val pub = pubRegex.find(block)?.groupValues?.getOrNull(1) ?: ""
                    val dateLabel = pub.substringBefore("T").takeIf { it.length == 10 } ?: ""
                    out.add(
                        pub to VideoItem(
                            id = id,
                            title = rawTitle,
                            channelName = channel.name,
                            channelId = channel.id,
                            publishedText = dateLabel,
                            thumbnailUrl = "https://i.ytimg.com/vi/$id/hq720.jpg"
                        )
                    )
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun fetchSubscriptionsFeed(
        channels: List<ChannelItem>,
        forceRefresh: Boolean = false
    ): List<VideoItem> = withContext(Dispatchers.IO) {
        if (channels.isEmpty()) return@withContext emptyList()
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            subscriptionsFeedCache?.takeIf { now - it.first < 5L * 60L * 1000L }?.second?.let {
                return@withContext it
            }
            val diskSubs = FeedDiskCache.get("subs_feed", HomeFeedResult::class.java, freshTtlMs = 20L * 60L * 1000L)
            if (diskSubs != null && diskSubs.data.videos.isNotEmpty() && (diskSubs.isFresh || isWebRateLimited())) {
                subscriptionsFeedCache = now to diskSubs.data.videos
                return@withContext diskSubs.data.videos
            }
        }
        val semaphore = Semaphore(3)
        coroutineScope {
            val lists = channels.map { ch ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val rss = fetchChannelRss(ch)
                        if (rss.isNotEmpty()) rss
                        else fetchChannelVideos(ch).take(6).map { "" to it }
                    }
                }
            }.awaitAll()
            val merged = lists.flatten()
                .sortedByDescending { it.first }
                .map { it.second }
                .distinctBy { it.id }
            if (merged.isNotEmpty()) {
                subscriptionsFeedCache = System.currentTimeMillis() to merged
                FeedDiskCache.put("subs_feed", HomeFeedResult(videos = merged))
            }
            merged
        }
    }

    fun extractPlaylistIdFromUrl(input: String): String? {
        val trimmed = input.trim()
        val match = Regex("[?&]list=([A-Za-z0-9_-]+)").find(trimmed)
        if (match != null) return match.groupValues[1]
        if (trimmed.matches(Regex("^(PL|UU|OLAK5uy_|RD)[A-Za-z0-9_-]{6,}$"))) return trimmed
        return null
    }

    suspend fun fetchPlaylistDetails(playlistIdOrUrl: String): Pair<String, List<VideoItem>> = withContext(Dispatchers.IO) {
        val pid = extractPlaylistIdFromUrl(playlistIdOrUrl) ?: playlistIdOrUrl.trim()
        val browseId = if (pid.startsWith("VL")) pid else "VL$pid"
        try {
            val body = JsonObject().apply {
                add("context", webContext())
                addProperty("browseId", browseId)
            }
            val root = postJson(BROWSE_URL, body) ?: return@withContext ("Imported Playlist" to emptyList())
            val title = findJsonObjectByKey(root, "playlistHeaderRenderer")
                ?.let { textOf(it.get("title")) }
                ?.takeIf { it.isNotBlank() }
                ?: findJsonObjectByKey(root, "pageHeaderRenderer")
                    ?.get("pageTitle")?.takeIf { it.isJsonPrimitive }?.asString
                ?: "Imported Playlist"
            val out = mutableListOf<VideoItem>()
            collectPlaylistVideoRenderers(root, out)
            title to out.distinctBy { it.id }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            "Imported Playlist" to emptyList()
        }
    }


    suspend fun fetchPlaylistDetailsAll(
        playlistIdOrUrl: String,
        maxVideos: Int = 5000,
        onPageLoaded: ((Int) -> Unit)? = null
    ): Pair<String, List<VideoItem>> = withContext(Dispatchers.IO) {
        val pid = extractPlaylistIdFromUrl(playlistIdOrUrl) ?: playlistIdOrUrl.trim()
        val browseId = if (pid.startsWith("VL")) pid else "VL$pid"
        try {
            val body = JsonObject().apply {
                add("context", webContext())
                addProperty("browseId", browseId)
            }
            val root = postJson(BROWSE_URL, body) ?: return@withContext ("Imported Playlist" to emptyList())
            val title = findJsonObjectByKey(root, "playlistHeaderRenderer")
                ?.let { textOf(it.get("title")) }
                ?.takeIf { it.isNotBlank() }
                ?: findJsonObjectByKey(root, "pageHeaderRenderer")
                    ?.get("pageTitle")?.takeIf { it.isJsonPrimitive }?.asString
                ?: "Imported Playlist"
            val out = mutableListOf<VideoItem>()
            collectPlaylistVideoRenderers(root, out)
            onPageLoaded?.invoke(out.size)
            var next = extractContinuationToken(root)
            var page = 0
            while (!next.isNullOrBlank() && out.size < maxVideos && page < 50) {
                page++
                val contBody = JsonObject().apply {
                    add("context", webContext())
                    addProperty("continuation", next)
                }
                val contRoot = postJson(BROWSE_URL, contBody) ?: break
                val before = out.size
                collectPlaylistVideoRenderers(contRoot, out)
                onPageLoaded?.invoke(out.size)
                if (out.size == before) break
                next = extractContinuationToken(contRoot)
            }
            title to out.distinctBy { it.id }.take(maxVideos)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            "Imported Playlist" to emptyList()
        }
    }

    fun clearCaches() {
        FeedDiskCache.clearAll()
        rssEtags.clear()
        rssChannelCache.clear()
        synchronized(suggestionCache) { suggestionCache.clear() }
        synchronized(commentsCache) { commentsCache.clear() }
        synchronized(channelCache) { channelCache.clear() }
        subscriptionsFeedCache = null
        shortsFeedCache = null
        synchronized(nextResponseCache) { nextResponseCache.clear() }
        synchronized(searchCache) { searchCache.clear() }
    }

    private fun collectGridVideoRenderers(
        el: JsonElement?,
        out: MutableList<VideoItem>,
        fallbackChannelName: String,
        fallbackChannelId: String
    ) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.getAsJsonObject("gridVideoRenderer")?.let { gv ->
                    parseVideoRenderer(gv)?.let { v ->
                        out.add(
                            if (v.channelName == "YouTube") v.copy(channelName = fallbackChannelName, channelId = fallbackChannelId)
                            else v
                        )
                    }
                }
                for ((_, v) in obj.entrySet()) {
                    collectGridVideoRenderers(v, out, fallbackChannelName, fallbackChannelId)
                }
            }
            el.isJsonArray -> {
                for (item in el.asJsonArray) {
                    collectGridVideoRenderers(item, out, fallbackChannelName, fallbackChannelId)
                }
            }
        }
    }

    suspend fun fetchSponsorSegments(videoId: String): List<SponsorSegment> = emptyList()

    suspend fun fetchDislikeCount(videoId: String): String? = null

    suspend fun fetchStoryboardSpec(videoId: String): String? = withContext(Dispatchers.IO) {
        if (!videoId.matches(Regex("^[a-zA-Z0-9_-]{11}$"))) return@withContext null
        try {
            val body = JsonObject().apply {
                add("context", webContext())
                addProperty("videoId", videoId)
            }
            val root = postJson("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", body)
                ?: return@withContext null
            root.getAsJsonObject("storyboards")
                ?.getAsJsonObject("playerStoryboardSpecRenderer")
                ?.get("spec")?.takeIf { it.isJsonPrimitive }?.asString
        } catch (_: Exception) {
            null
        }
    }

    suspend fun resolveChannelBrowseId(idOrHandle: String): String? = withContext(Dispatchers.IO) {
        val trimmed = idOrHandle.trim()
        if (trimmed.isBlank()) return@withContext null
        if (trimmed.startsWith("UC") && trimmed.length >= 16) return@withContext trimmed
        if (!trimmed.contains(" ")) {
            val pathPart = when {
                trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
                trimmed.startsWith("@") -> "https://www.youtube.com/$trimmed"
                else -> "https://www.youtube.com/@$trimmed"
            }
            try {
                val body = JsonObject().apply {
                    add("context", webContext())
                    addProperty("url", pathPart)
                }
                val root = postJson(RESOLVE_URL, body)
                val resolved = root?.getAsJsonObject("endpoint")
                    ?.getAsJsonObject("browseEndpoint")
                    ?.get("browseId")?.takeIf { it.isJsonPrimitive }?.asString
                    ?.takeIf { it.startsWith("UC") }
                if (resolved != null) return@withContext resolved
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {}
        }
        // Fallback when only a display name (no UC id / @handle) was available
        try {
            val page = searchMixedPage(trimmed, filterParams = "EgIQAg%3D%3D")
            val match = page.items.filterIsInstance<SearchResultItem.ChannelResult>()
                .firstOrNull { it.channel.id.startsWith("UC") }
            match?.channel?.id
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun fetchChannelPage(
        channelIdOrHandle: String,
        params: String? = null,
        continuation: String? = null
    ): ChannelPageResult = withContext(Dispatchers.IO) {
        val resolvedId = if (continuation == null) {
            resolveChannelBrowseId(channelIdOrHandle) ?: channelIdOrHandle
        } else {
            channelIdOrHandle
        }
        if (continuation == null && params.isNullOrBlank()) {
            val now = System.currentTimeMillis()
            synchronized(channelCache) {
                val cached = channelCache[resolvedId]
                if (cached != null && now - cached.first < 5L * 60L * 1000L) {
                    return@withContext cached.second
                }
            }
        }
        if (continuation == null && !resolvedId.startsWith("UC")) {
            return@withContext ChannelPageResult(
                channel = ChannelItem(id = resolvedId, name = channelIdOrHandle),
                errorMessage = "Could not resolve channel ID"
            )
        }
        try {
            val body = JsonObject().apply {
                add("context", webContext())
                if (!continuation.isNullOrBlank()) {
                    addProperty("continuation", continuation)
                } else {
                    addProperty("browseId", resolvedId)
                    if (!params.isNullOrBlank()) addProperty("params", params)
                }
            }
            val canBrowse = !continuation.isNullOrBlank() || resolvedId.matches(Regex("""^(UC|FE|VL)[A-Za-z0-9_-]+$"""))
            val root = (if (canBrowse) postJson(BROWSE_URL, body) else null)
                ?: return@withContext ChannelPageResult(
                    channel = ChannelItem(id = resolvedId, name = channelIdOrHandle),
                    errorMessage = "Could not load channel — check connection"
                )
            val parsed = parseChannelPageJson(root, resolvedId, channelIdOrHandle)
            if (continuation == null && params.isNullOrBlank() && parsed.errorMessage == null) {
                synchronized(channelCache) {
                    if (channelCache.size >= 24) {
                        channelCache.keys.firstOrNull()?.let { channelCache.remove(it) }
                    }
                    channelCache[resolvedId] = System.currentTimeMillis() to parsed
                }
            }
            parsed
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ChannelPageResult(
                channel = ChannelItem(id = resolvedId, name = channelIdOrHandle),
                errorMessage = "Could not load channel"
            )
        }
    }

    fun parseChannelPageJson(
        root: JsonObject,
        fallbackId: String = "",
        fallbackName: String = ""
    ): ChannelPageResult {
        val channel = parseChannelHeader(root, fallbackId, fallbackName)
        val tabs = collectChannelTabs(root)
        val sortChips = mutableListOf<FeedChip>()
        collectFeedFilterChips(root, sortChips)

        val videos = mutableListOf<VideoItem>()
        collectVideoRenderers(root, videos)
        collectGridVideoRenderers(root, videos, channel.name, channel.id)

        val shorts = mutableListOf<VideoItem>()
        collectShortsRenderers(root, shorts)

        val playlists = mutableListOf<PlaylistItem>()
        collectChannelPlaylists(root, playlists, channel.name, channel.id)

        val posts = mutableListOf<CommunityPost>()
        collectCommunityPosts(root, posts, channel.name, channel.thumbnailUrl)

        val about = parseChannelAbout(root)
        val next = extractContinuationToken(root)

        val normalizedVideos = videos.map { v ->
            if (v.channelId.isBlank() || v.channelName == "YouTube") {
                v.copy(
                    channelName = channel.name.ifBlank { v.channelName },
                    channelId = channel.id.ifBlank { v.channelId },
                    channelThumbnailUrl = v.channelThumbnailUrl.ifBlank { channel.thumbnailUrl }
                )
            } else v
        }.distinctBy { it.id }

        val normalizedShorts = shorts.map { sh ->
            if (sh.channelId.isBlank() || sh.channelName == "Shorts" || sh.channelName == "YouTube") {
                sh.copy(
                    channelName = channel.name.ifBlank { sh.channelName },
                    channelId = channel.id.ifBlank { sh.channelId },
                    channelThumbnailUrl = sh.channelThumbnailUrl.ifBlank { channel.thumbnailUrl }
                )
            } else sh
        }.distinctBy { it.id }

        return ChannelPageResult(
            channel = channel,
            tabs = tabs,
            videos = normalizedVideos,
            shorts = normalizedShorts,
            playlists = playlists.distinctBy { it.id },
            communityPosts = posts.distinctBy { it.id },
            about = about,
            sortChips = sortChips.distinctBy { it.label },
            continuationToken = next
        )
    }

    private fun parseChannelHeader(root: JsonObject, fallbackId: String, fallbackName: String): ChannelItem {
        val pageHdr = findJsonObjectByKey(root, "pageHeaderRenderer")
        val c4Hdr = findJsonObjectByKey(root, "c4TabbedHeaderRenderer")

        if (pageHdr != null) {
            val viewModel = pageHdr.getAsJsonObject("content")?.getAsJsonObject("pageHeaderViewModel")
            val name = pageHdr.get("pageTitle")?.takeIf { it.isJsonPrimitive }?.asString
                ?: viewModel?.getAsJsonObject("title")?.getAsJsonObject("dynamicTextViewModel")
                    ?.getAsJsonObject("text")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
                ?: fallbackName.ifBlank { "Channel" }
            val avatar = viewModel?.getAsJsonObject("image")
                ?.getAsJsonObject("decoratedAvatarViewModel")
                ?.getAsJsonObject("avatar")
                ?.getAsJsonObject("avatarViewModel")
                ?.getAsJsonObject("image")
                ?.getAsJsonArray("sources")
                ?.lastOrNull()?.asJsonObject
                ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it }
                ?: ""
            val banner = viewModel?.getAsJsonObject("banner")
                ?.getAsJsonObject("imageBannerViewModel")
                ?.getAsJsonObject("image")
                ?.getAsJsonArray("sources")
                ?.lastOrNull()?.asJsonObject
                ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it }
                ?: ""
            val metaTexts = mutableListOf<String>()
            viewModel?.getAsJsonObject("metadata")?.getAsJsonObject("contentMetadataViewModel")
                ?.getAsJsonArray("metadataRows")?.forEach { row ->
                    row.takeIf { it.isJsonObject }?.asJsonObject?.getAsJsonArray("metadataParts")?.forEach { part ->
                        part.takeIf { it.isJsonObject }?.asJsonObject
                            ?.getAsJsonObject("text")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
                            ?.takeIf { it.isNotBlank() }?.let { metaTexts.add(it) }
                    }
                }
            val handle = metaTexts.firstOrNull { it.startsWith("@") } ?: ""
            val subs = metaTexts.firstOrNull { it.contains("subscriber", ignoreCase = true) } ?: ""
            val vidCount = metaTexts.firstOrNull { it.contains("video", ignoreCase = true) } ?: ""
            val desc = viewModel?.getAsJsonObject("description")
                ?.getAsJsonObject("descriptionPreviewViewModel")
                ?.getAsJsonObject("description")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val verified = viewModel?.getAsJsonObject("title")?.getAsJsonObject("dynamicTextViewModel")
                ?.getAsJsonObject("text")?.getAsJsonArray("attachmentRuns")?.size()?.let { it > 0 } ?: false
            return ChannelItem(
                id = fallbackId,
                name = name,
                thumbnailUrl = avatar,
                handle = handle,
                subscriberCountText = subs,
                videoCountText = vidCount,
                bannerUrl = banner,
                description = desc,
                verified = verified
            )
        }

        if (c4Hdr != null) {
            val id = c4Hdr.get("channelId")?.takeIf { it.isJsonPrimitive }?.asString ?: fallbackId
            val name = c4Hdr.get("title")?.takeIf { it.isJsonPrimitive }?.asString ?: fallbackName.ifBlank { "Channel" }
            val avatar = c4Hdr.getAsJsonObject("avatar")?.getAsJsonArray("thumbnails")
                ?.lastOrNull()?.asJsonObject?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it } ?: ""
            val banner = c4Hdr.getAsJsonObject("banner")?.getAsJsonArray("thumbnails")
                ?.lastOrNull()?.asJsonObject?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it } ?: ""
            val subs = textOf(c4Hdr.get("subscriberCountText")) ?: ""
            val vids = textOf(c4Hdr.get("videosCountText")) ?: ""
            val handle = textOf(c4Hdr.get("channelHandleText")) ?: ""
            val verified = c4Hdr.getAsJsonArray("badges")?.any { b ->
                b.takeIf { it.isJsonObject }?.asJsonObject?.getAsJsonObject("metadataBadgeRenderer")
                    ?.get("style")?.takeIf { it.isJsonPrimitive }?.asString?.contains("VERIFIED", true) == true
            } == true
            return ChannelItem(
                id = id,
                name = name,
                thumbnailUrl = avatar,
                handle = handle,
                subscriberCountText = subs,
                videoCountText = vids,
                bannerUrl = banner,
                verified = verified
            )
        }

        return ChannelItem(id = fallbackId, name = fallbackName.ifBlank { "Channel" })
    }

    private fun collectChannelTabs(root: JsonObject): List<ChannelTab> {
        val out = mutableListOf<ChannelTab>()
        val tabsArr = root.getAsJsonObject("contents")
            ?.getAsJsonObject("twoColumnBrowseResultsRenderer")
            ?.getAsJsonArray("tabs") ?: return out
        for (t in tabsArr) {
            val tr = t.takeIf { it.isJsonObject }?.asJsonObject?.getAsJsonObject("tabRenderer") ?: continue
            val title = tr.get("title")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            val ep = tr.getAsJsonObject("endpoint")?.getAsJsonObject("browseEndpoint")
            val browseId = ep?.get("browseId")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val params = ep?.get("params")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            if (title.isNotBlank()) out.add(ChannelTab(title = title, browseId = browseId, params = params))
        }
        return out
    }

    private fun collectChannelPlaylists(
        el: JsonElement?,
        out: MutableList<PlaylistItem>,
        fallbackChannel: String,
        fallbackChannelId: String
    ) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                val plObj = obj.getAsJsonObject("playlistRenderer") ?: obj.getAsJsonObject("gridPlaylistRenderer")
                if (plObj != null) {
                    val id = plObj.get("playlistId")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    val title = textOf(plObj.get("title")) ?: ""
                    val count = textOf(plObj.get("videoCountText")) ?: textOf(plObj.get("videoCountShortText")) ?: ""
                    val thumb = plObj.getAsJsonArray("thumbnails")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.getAsJsonArray("thumbnails")?.lastOrNull()?.asJsonObject?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: plObj.getAsJsonObject("thumbnail")?.getAsJsonArray("thumbnails")?.lastOrNull()?.asJsonObject
                            ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    if (id.isNotBlank() && title.isNotBlank()) {
                        out.add(
                            PlaylistItem(
                                id = id,
                                title = title,
                                channelName = fallbackChannel,
                                channelId = fallbackChannelId,
                                videoCountText = count,
                                thumbnailUrl = if (thumb.startsWith("//")) "https:$thumb" else thumb
                            )
                        )
                    }
                    return
                }
                for ((_, v) in obj.entrySet()) collectChannelPlaylists(v, out, fallbackChannel, fallbackChannelId)
            }
            el.isJsonArray -> el.asJsonArray.forEach { collectChannelPlaylists(it, out, fallbackChannel, fallbackChannelId) }
        }
    }

    private fun collectCommunityPosts(
        el: JsonElement?,
        out: MutableList<CommunityPost>,
        fallbackAuthor: String,
        fallbackAvatar: String
    ) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                val postObj = obj.getAsJsonObject("backstagePostRenderer") ?: obj.getAsJsonObject("postRenderer")
                if (postObj != null) {
                    val id = postObj.get("postId")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    val author = textOf(postObj.get("authorText")) ?: fallbackAuthor
                    val pub = textOf(postObj.get("publishedTimeText")) ?: ""
                    val content = textOf(postObj.get("contentText")) ?: ""
                    val img = postObj.getAsJsonObject("backstageAttachment")
                        ?.getAsJsonObject("backstageImageRenderer")
                        ?.getAsJsonObject("image")
                        ?.getAsJsonArray("thumbnails")
                        ?.lastOrNull()?.asJsonObject
                        ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                        ?.let { if (it.startsWith("//")) "https:$it" else it } ?: ""
                    val likes = textOf(postObj.get("voteCount")) ?: ""
                    if (id.isNotBlank() && (content.isNotBlank() || img.isNotBlank())) {
                        out.add(
                            CommunityPost(
                                id = id,
                                authorName = author,
                                authorThumbnailUrl = fallbackAvatar,
                                publishedText = pub,
                                contentText = content,
                                imageUrl = img,
                                likeCountText = likes
                            )
                        )
                    }
                    return
                }
                for ((_, v) in obj.entrySet()) collectCommunityPosts(v, out, fallbackAuthor, fallbackAvatar)
            }
            el.isJsonArray -> el.asJsonArray.forEach { collectCommunityPosts(it, out, fallbackAuthor, fallbackAvatar) }
        }
    }

    private fun parseChannelAbout(root: JsonObject): ChannelAboutInfo {
        val legacy = findJsonObjectByKey(root, "channelAboutFullMetadataRenderer")
        if (legacy != null) {
            val desc = textOf(legacy.get("description")) ?: ""
            val joined = textOf(legacy.get("joinedDateText")) ?: ""
            val views = textOf(legacy.get("viewCountText")) ?: ""
            val country = textOf(legacy.get("country")) ?: ""
            val links = mutableListOf<Pair<String, String>>()
            legacy.getAsJsonArray("primaryLinks")?.forEach { l ->
                val o = l.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                val title = textOf(o.get("title")) ?: return@forEach
                val url = o.getAsJsonObject("navigationEndpoint")?.getAsJsonObject("urlEndpoint")
                    ?.get("url")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
                links.add(title to url)
            }
            return ChannelAboutInfo(desc, joined, views, country, links)
        }
        val modern = findJsonObjectByKey(root, "aboutChannelViewModel")
        if (modern != null) {
            val desc = modern.get("description")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val joined = modern.get("joinedDateText")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val views = modern.get("viewCountText")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val country = modern.get("country")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            return ChannelAboutInfo(desc, joined, views, country)
        }
        return ChannelAboutInfo()
    }

    suspend fun fetchPlaylistVideos(playlistId: String): List<VideoItem> = withContext(Dispatchers.IO) {
        val browseId = if (playlistId.startsWith("VL")) playlistId else "VL$playlistId"
        try {
            val body = JsonObject().apply {
                add("context", webContext())
                addProperty("browseId", browseId)
            }
            val root = postJson(BROWSE_URL, body) ?: return@withContext emptyList()
            val out = mutableListOf<VideoItem>()
            collectPlaylistVideoRenderers(root, out)
            out.distinctBy { it.id }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun collectPlaylistVideoRenderers(el: JsonElement?, out: MutableList<VideoItem>) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.getAsJsonObject("playlistVideoRenderer")?.let { pv ->
                    parseVideoRenderer(pv)?.let { out.add(it) }
                    return
                }
                for ((_, v) in obj.entrySet()) collectPlaylistVideoRenderers(v, out)
            }
            el.isJsonArray -> el.asJsonArray.forEach { collectPlaylistVideoRenderers(it, out) }
        }
    }


    suspend fun searchMixedPage(
        query: String,
        filterParams: String? = null,
        continuation: String? = null
    ): SearchResultPage = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank() && continuation.isNullOrBlank()) return@withContext SearchResultPage(emptyList())
        if (continuation == null) {
            val directId = extractVideoIdFromUrl(trimmed)
            if (directId != null) {
                val resolved = fetchDirectVideoItem(directId)
                return@withContext SearchResultPage(listOf(SearchResultItem.VideoResult(resolved)))
            }
        }
        val now = System.currentTimeMillis()
        val cacheKey = if (continuation == null) "${trimmed.lowercase()}|${filterParams ?: ""}" else null
        if (cacheKey != null) {
            synchronized(searchCache) {
                searchCache[cacheKey]?.takeIf { now - it.first < 3L * 60L * 1000L }?.second?.let {
                    return@withContext it
                }
            }
        }
        if (now < webRateLimitedUntilMs) {
            val waitSec = ((webRateLimitedUntilMs - now) / 1000L).coerceAtLeast(1L)
            return@withContext SearchResultPage(emptyList(), errorMessage = "Rate-limited by YouTube — retry in ${waitSec}s")
        }
        try {
            val payload = JsonObject().apply {
                add("context", webContext())
                if (!continuation.isNullOrBlank()) {
                    addProperty("continuation", continuation)
                } else {
                    addProperty("query", trimmed)
                    if (!filterParams.isNullOrBlank()) addProperty("params", filterParams)
                }
            }
            val root = postJson(SEARCH_URL, payload)
                ?: return@withContext SearchResultPage(
                    emptyList(),
                    errorMessage = if (System.currentTimeMillis() < webRateLimitedUntilMs) {
                        "Rate-limited by YouTube (HTTP 429)"
                    } else {
                        "Search request failed — check connection"
                    }
                )
            val parsed = parseSearchPageJson(root)
            if (cacheKey != null && parsed.items.isNotEmpty()) {
                synchronized(searchCache) {
                    if (searchCache.size >= 24) {
                        searchCache.keys.firstOrNull()?.let { searchCache.remove(it) }
                    }
                    searchCache[cacheKey] = System.currentTimeMillis() to parsed
                }
            }
            parsed
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            SearchResultPage(emptyList(), errorMessage = "Search request failed — check connection")
        }
    }

    private suspend fun fetchDirectVideoItem(videoId: String): VideoItem {
        val body = JsonObject().apply {
            add("context", webContext())
            addProperty("videoId", videoId)
        }
        val root = postJson(NEXT_URL, body)
        if (root != null) {
            val details = parseVideoDetailsJson(root)
            val primary = findJsonObjectByKey(root, "videoPrimaryInfoRenderer")
            val title = textOf(primary?.get("title"))?.takeIf { it.isNotBlank() }
                ?: "YouTube Video ($videoId)"
            return VideoItem(
                id = videoId,
                title = title,
                channelName = details.channelName.ifBlank { "YouTube" },
                channelId = details.channelId,
                viewCountText = details.viewCountText,
                publishedText = details.publishedText,
                thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hq720.jpg",
                channelThumbnailUrl = details.channelThumbnailUrl
            )
        }
        return VideoItem(
            id = videoId,
            title = "YouTube Video ($videoId)",
            channelName = "YouTube",
            thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hq720.jpg"
        )
    }

    fun parseSearchPageJson(root: JsonObject): SearchResultPage {
        val out = mutableListOf<SearchResultItem>()
        collectSearchResults(root, out)
        val next = extractContinuationToken(root)
        val spellcheck = parseSearchSpellcheck(root)
        return SearchResultPage(
            items = out.distinctBy { it.stableKey },
            continuationToken = next,
            spellcheckCorrection = spellcheck
        )
    }

    private fun parseSearchSpellcheck(root: JsonObject): String? {
        val srf = findJsonObjectByKey(root, "showingResultsForRenderer")
        if (srf != null) {
            textOf(srf.get("correctedQuery"))?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val dym = findJsonObjectByKey(root, "didYouMeanRenderer")
        if (dym != null) {
            textOf(dym.get("correctedQuery"))?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    private fun collectSearchResults(el: JsonElement?, out: MutableList<SearchResultItem>) {
        if (el == null) return
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                obj.getAsJsonObject("videoRenderer")?.let { vr ->
                    parseVideoRenderer(vr)?.let { out.add(SearchResultItem.VideoResult(it)) }
                    return
                }
                obj.getAsJsonObject("channelRenderer")?.let { cr ->
                    parseChannelRenderer(cr)?.let { out.add(SearchResultItem.ChannelResult(it)) }
                    return
                }
                obj.getAsJsonObject("playlistRenderer")?.let { pr ->
                    parseSearchPlaylistRenderer(pr)?.let { out.add(SearchResultItem.PlaylistResult(it)) }
                    return
                }
                obj.getAsJsonObject("lockupViewModel")?.let { lvm ->
                    parseLockupPlaylistViewModel(lvm)?.let {
                        out.add(SearchResultItem.PlaylistResult(it))
                        return
                    }
                    parseLockupVideoViewModel(lvm)?.let {
                        out.add(SearchResultItem.VideoResult(it))
                        return
                    }
                }
                obj.getAsJsonObject("reelShelfRenderer")?.let { rsr ->
                    val shorts = mutableListOf<VideoItem>()
                    collectShortsRenderers(rsr, shorts)
                    if (shorts.isNotEmpty()) {
                        out.add(SearchResultItem.ShortsShelfResult(shorts.distinctBy { it.id }))
                    }
                    return
                }
                obj.getAsJsonObject("gridShelfViewModel")?.let { gsv ->
                    val shorts = mutableListOf<VideoItem>()
                    collectShortsRenderers(gsv, shorts)
                    if (shorts.isNotEmpty()) {
                        out.add(SearchResultItem.ShortsShelfResult(shorts.distinctBy { it.id }))
                        return
                    }
                }
                obj.getAsJsonObject("shortsLockupViewModel")?.let { sl ->
                    parseShortsLockupViewModel(sl)?.let { out.add(SearchResultItem.VideoResult(it)) }
                    return
                }
                obj.getAsJsonObject("reelItemRenderer")?.let { ri ->
                    parseReelItemRenderer(ri)?.let { out.add(SearchResultItem.VideoResult(it)) }
                    return
                }
                obj.getAsJsonObject("shelfRenderer")?.let { sr ->
                    val title = textOf(sr.get("title")) ?: ""
                    val shorts = mutableListOf<VideoItem>()
                    collectShortsRenderers(sr, shorts)
                    if (shorts.isNotEmpty() && title.contains("Shorts", ignoreCase = true)) {
                        out.add(SearchResultItem.ShortsShelfResult(shorts.distinctBy { it.id }))
                        return
                    }
                }
                for ((_, v) in obj.entrySet()) collectSearchResults(v, out)
            }
            el.isJsonArray -> el.asJsonArray.forEach { collectSearchResults(it, out) }
        }
    }

    private fun parseChannelRenderer(cr: JsonObject): ChannelItem? {
        return try {
            val id = cr.get("channelId")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() } ?: return null
            val name = textOf(cr.get("title"))?.takeIf { it.isNotBlank() } ?: return null
            val thumb = cr.getAsJsonObject("thumbnail")?.getAsJsonArray("thumbnails")
                ?.lastOrNull()?.asJsonObject?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it } ?: ""
            val subs = textOf(cr.get("videoCountText")) ?: ""
            val subText = textOf(cr.get("subscriberCountText")) ?: ""
            val handle = if (subs.startsWith("@")) subs else ""
            val verified = cr.getAsJsonArray("ownerBadges")?.any { b ->
                b.takeIf { it.isJsonObject }?.asJsonObject?.getAsJsonObject("metadataBadgeRenderer")
                    ?.get("style")?.takeIf { it.isJsonPrimitive }?.asString?.contains("VERIFIED", true) == true
            } == true
            ChannelItem(
                id = id,
                name = name,
                thumbnailUrl = thumb,
                handle = handle,
                subscriberCountText = subText.ifBlank { if (!subs.startsWith("@")) subs else "" },
                verified = verified
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseSearchPlaylistRenderer(pr: JsonObject): PlaylistItem? {
        return try {
            val id = pr.get("playlistId")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() } ?: return null
            val title = textOf(pr.get("title"))?.takeIf { it.isNotBlank() } ?: return null
            val channel = textOf(pr.get("shortBylineText")) ?: textOf(pr.get("longBylineText")) ?: ""
            val channelId = extractBrowseId(pr.get("shortBylineText")) ?: extractBrowseId(pr.get("longBylineText")) ?: ""
            val count = pr.get("videoCount")?.takeIf { it.isJsonPrimitive }?.asString
                ?: textOf(pr.get("videoCountText")) ?: ""
            val thumb = pr.getAsJsonArray("thumbnails")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                ?.getAsJsonArray("thumbnails")?.lastOrNull()?.asJsonObject?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it } ?: ""
            PlaylistItem(
                id = id,
                title = title,
                channelName = channel,
                channelId = channelId,
                videoCountText = if (count.isNotBlank() && !count.contains("video", true)) "$count videos" else count,
                thumbnailUrl = thumb
            )
        } catch (_: Throwable) {
            null
        }
    }


    suspend fun fetchShortsFeed(): List<VideoItem> = fetchShortsFeedPage().videos

    suspend fun fetchShortsFeedPage(
        continuation: String? = null,
        seedQuery: String? = null,
        filterParams: String? = null,
        useHomeFallback: Boolean = true
    ): FeedPage = withContext(Dispatchers.IO) {
        val collected = LinkedHashMap<String, VideoItem>()
        fun add(list: List<VideoItem>) {
            list.forEach { v -> if (v.id.length == 11) collected.putIfAbsent(v.id, v.copy(isShort = true)) }
        }
        var nextTok: String? = null
        var lastErr: String? = null
        if (continuation != null) {
            val contQ = if (!seedQuery.isNullOrBlank()) seedQuery.trim() else "#shorts"
            val page = searchMixedPage(contQ, continuation = continuation)
            add(page.items.filterIsInstance<SearchResultItem.ShortsShelfResult>().flatMap { it.shorts })
            add(page.items.filterIsInstance<SearchResultItem.VideoResult>()
                .map { it.video }
                .filter { it.isShort || (it.durationSeconds in 1..60) })
            return@withContext FeedPage(collected.values.toList(), page.continuationToken, page.errorMessage)
        }
        if (seedQuery.isNullOrBlank()) {
            shortsFeedCache?.takeIf { System.currentTimeMillis() - it.first < 5L * 60L * 1000L }?.second?.let {
                return@withContext it
            }
        }
        val queries = if (!seedQuery.isNullOrBlank()) {
            // Seed already carries its own suffix from ShortsFeedPlanner; only append #shorts if missing.
            val q = seedQuery.trim()
            if (q.contains("short", ignoreCase = true)) listOf(q) else listOf("$q #shorts")
        } else {
            listOf("#shorts", "shorts", "youtube shorts")
        }
        for (q in queries) {
            try {
                val searched = searchMixedPage(q, filterParams = filterParams)
                if (searched.errorMessage != null) lastErr = searched.errorMessage
                add(searched.items.filterIsInstance<SearchResultItem.ShortsShelfResult>().flatMap { it.shorts })
                add(searched.items.filterIsInstance<SearchResultItem.VideoResult>()
                    .map { it.video }
                    .filter { it.isShort || (it.durationSeconds in 1..60) })
                if (nextTok == null && searched.continuationToken != null) {
                    nextTok = searched.continuationToken
                }
                if (collected.size >= 10) break
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {}
        }
        if (useHomeFallback && collected.size < 10) {
            try {
                val home = fetchHomeFeedPage()
                add(home.shorts)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {}
        }
        if (collected.isEmpty() && cachedShortsFallback.isNotEmpty()) {
            add(cachedShortsFallback)
        }
        val resultPage = FeedPage(
            videos = collected.values.toList(),
            continuationToken = nextTok,
            errorMessage = if (collected.isEmpty()) lastErr else null
        )
        if (resultPage.videos.isNotEmpty()) {
            shortsFeedCache = System.currentTimeMillis() to resultPage
        }
        resultPage
    }


    private fun parseLockupPlaylistViewModel(lvm: JsonObject): PlaylistItem? {
        return try {
            val contentType = lvm.get("contentType")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            if (!contentType.contains("PLAYLIST", ignoreCase = true) && !contentType.contains("PODCAST", ignoreCase = true)) {
                return null
            }
            val id = lvm.get("contentId")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: return null
            val meta = lvm.getAsJsonObject("metadata")?.getAsJsonObject("lockupMetadataViewModel")
            val title = meta?.getAsJsonObject("title")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() } ?: return null
            val thumb = lvm.getAsJsonObject("contentImage")
                ?.getAsJsonObject("collectionThumbnailViewModel")
                ?.getAsJsonObject("primaryThumbnail")
                ?.getAsJsonObject("thumbnailViewModel")
                ?.getAsJsonObject("image")
                ?.getAsJsonArray("sources")
                ?.lastOrNull()?.asJsonObject?.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { if (it.startsWith("//")) "https:$it" else it } ?: ""
            PlaylistItem(id = id, title = title, thumbnailUrl = thumb)
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun searchInChannel(
        channelId: String,
        channelName: String,
        query: String
    ): List<VideoItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return@withContext emptyList()
        if (channelId.startsWith("UC")) {
            try {
                val body = JsonObject().apply {
                    add("context", webContext())
                    addProperty("browseId", channelId)
                    addProperty("params", "EgZzZWFyY2jyBgQKAloA")
                    addProperty("query", trimmed)
                }
                val root = postJson(BROWSE_URL, body)
                if (root != null) {
                    val out = mutableListOf<VideoItem>()
                    collectVideoRenderers(root, out)
                    if (out.isNotEmpty()) return@withContext out.distinctBy { it.id }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {}
        }
        val searched = searchVideos("$channelName $trimmed")
        searched.filter {
            (channelId.startsWith("UC") && it.channelId == channelId) ||
                it.channelName.equals(channelName, ignoreCase = true)
        }.ifEmpty { searched.take(15) }
    }

    suspend fun fetchTranscript(captionBaseUrl: String): List<TranscriptLine> = withContext(Dispatchers.IO) {
        if (!UrlPolicy.isAllowed(captionBaseUrl, PolicyScope.STREAM)) return@withContext emptyList()
        try {
            val req = Request.Builder().url(captionBaseUrl).get().build()
            transcriptClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val raw = runCatching { resp.readCapped(1024L * 1024L) }.getOrNull() ?: return@withContext emptyList()
                val out = mutableListOf<TranscriptLine>()
                if (raw.contains("<text ")) {
                    val xmlRegex = Regex("""<text[^>]*start="([0-9.]+)"[^>]*>(.*?)</text>""", RegexOption.DOT_MATCHES_ALL)
                    for (m in xmlRegex.findAll(raw)) {
                        val sec = m.groupValues[1].toDoubleOrNull() ?: continue
                        val clean = m.groupValues[2]
                            .replace(Regex("<[^>]+>"), "")
                            .replace("&amp;", "&")
                            .replace("&lt;", "<")
                            .replace("&gt;", ">")
                            .replace("&quot;", "\"")
                            .replace("&#39;", "'")
                            .replace("\n", " ")
                            .trim()
                        if (clean.isNotBlank()) out.add(TranscriptLine((sec * 1000.0).toLong(), clean))
                    }
                } else {
                    val cueRegex = Regex("""((?:\d{2}:)?\d{2}:\d{2}\.\d{3})\s*-->\s*(?:\d{2}:)?\d{2}:\d{2}\.\d{3}[^\n]*\n((?:(?!\n\s*\n)[^\n]+\n?)+)""")
                    val tagRegex = Regex("<[^>]+>")
                    for (m in cueRegex.findAll(raw)) {
                        val ts = m.groupValues[1]
                        val msPart = ts.substringAfter(".", "0").padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                        val timeParts = ts.substringBefore(".").split(":").mapNotNull { it.toLongOrNull() }
                        val sec = when (timeParts.size) {
                            2 -> timeParts[0] * 60L + timeParts[1]
                            3 -> timeParts[0] * 3600L + timeParts[1] * 60L + timeParts[2]
                            else -> 0L
                        }
                        val clean = m.groupValues[2].replace(tagRegex, "").replace("\n", " ").trim()
                        if (clean.isNotBlank()) out.add(TranscriptLine(sec * 1000L + msPart, clean))
                    }
                }
                out
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    }

}
