package com.metube.player.data.network

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.metube.player.data.local.ExtractorPrefs
import com.metube.player.data.model.ResolvedVideoStream
import com.metube.player.data.model.StudioBundle
import com.metube.player.data.model.StudioVideoMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Multi-tier video stream resolver for MeTube:
 *  - Tier 1: VISIONOS Progressive (Video + non-DRC Studio Audio merged via Media3 MergingMediaSource)
 *  - Tier 2: VISIONOS HLS (Adaptive .m3u8 master playlist)
 *  - Tier 3: IOS HLS (Independent backup tier; ANDROID_VR was removed due to HTTP 403)
 */
object VideoStreamResolver {

    private const val TAG = "VideoStreamResolver"
    private const val GAPIS_PLAYER_URL = "https://www.youtube.com/youtubei/v1/player"
    private const val YT_VISITOR_URL = "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false"
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val gson = Gson()

    private val httpClient: OkHttpClient = SecureHttp.newBuilder(PolicyScope.STREAM)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val videoFailedTiers = ConcurrentHashMap<String, MutableSet<String>>()

    @Volatile var lastFailureReason: String? = null
    @Volatile var lastHttpCode: Int? = null

    private data class PlayerFetchOutcome(
        val root: JsonObject?,
        val cpn: String,
        val httpStatus: Int?,
        val playabilityStatus: String,
        val latencyMs: Long,
        val error: String = "",
        val playabilityKind: PlayabilityClassifier.Kind? = null
    )

    fun canonicalTierId(tierId: String): String =
        if (tierId == ClientHealthRegistry.CLIENT_VISIONOS_DASH) ClientHealthRegistry.CLIENT_VISIONOS_PROG else tierId

    fun markTierFailedForVideo(videoId: String, tierId: String) {
        val canonical = canonicalTierId(tierId)
        videoFailedTiers.getOrPut(videoId) { ConcurrentHashMap.newKeySet() }.add(canonical)
    }


    /**
     * Single-call Studio bundle resolver: fetches player metadata (title, lengthSeconds,
     * isLive, isPrivate), HLS preview URL, all progressive quality/codec variants,
     * all audio tracks/streams, and storyboardSpec, cached for ~20 minutes.
     */
    suspend fun resolveStudioBundle(
        videoId: String,
        forceFresh: Boolean = false
    ): StudioBundle? = withContext(Dispatchers.IO) {
        if (!forceFresh) {
            ResolvedStreamCache.getBundle(videoId)?.let { return@withContext it }
        }
        val outcomes = listOf(
            fetchPlayer(videoId = videoId, isVisionOs = true, forceFresh = forceFresh),
            fetchPlayer(videoId = videoId, isVisionOs = false, forceFresh = forceFresh)
        )
        for ((idx, outcome) in outcomes.withIndex()) {
            val root = outcome.root ?: continue
            val ua = if (idx == 0) VisionOsProfile.USER_AGENT else IosProfile.USER_AGENT
            val tier = if (idx == 0) ClientHealthRegistry.CLIENT_VISIONOS_PROG else ClientHealthRegistry.CLIENT_IOS_HLS
            val vd = root.getAsJsonObject("videoDetails")
            val ps = root.getAsJsonObject("playabilityStatus")
            val statusStr = ps?.get("status")?.takeIf { it.isJsonPrimitive }?.asString ?: outcome.playabilityStatus
            val reasonStr = ps?.get("reason")?.takeIf { it.isJsonPrimitive }?.asString
            val title = vd?.get("title")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val channel = vd?.get("author")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val channelId = vd?.get("channelId")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val lenSec = vd?.get("lengthSeconds")?.takeIf { it.isJsonPrimitive }?.runCatching { asInt }?.getOrNull() ?: 0
            val isLive = vd?.get("isLive")?.takeIf { it.isJsonPrimitive }?.runCatching { asBoolean }?.getOrNull() == true ||
                vd?.get("isLiveContent")?.takeIf { it.isJsonPrimitive }?.runCatching { asBoolean }?.getOrNull() == true && lenSec == 0
            val isPrivate = vd?.get("isPrivate")?.takeIf { it.isJsonPrimitive }?.runCatching { asBoolean }?.getOrNull() == true

            val streamingData = root.getAsJsonObject("streamingData")
            val adaptive = streamingData?.getAsJsonArray("adaptiveFormats")
            val rawQualities = if (adaptive != null) {
                VideoFormatPicker.extractAllQualityOptions(adaptive).map { q ->
                    val sep = if (q.videoUrl.contains("?")) "&" else "?"
                    q.copy(videoUrl = "${q.videoUrl}${sep}cpn=${outcome.cpn}")
                }
            } else emptyList()
            val audioStreams = if (adaptive != null) {
                AudioFormatPicker.extractAudioStreamOptions(adaptive, outcome.cpn) { UrlPolicy.isAllowed(it, PolicyScope.STREAM) }
            } else emptyList()
            val tracks = if (adaptive != null) {
                AudioFormatPicker.extractAudioTracks(adaptive) { UrlPolicy.isAllowed(it, PolicyScope.STREAM) }
            } else emptyList()

            val rawHls = streamingData?.get("hlsManifestUrl")?.takeIf { it.isJsonPrimitive }?.asString
            val hlsUrl = rawHls?.takeIf { UrlPolicy.isAllowed(it, PolicyScope.STREAM) }?.let {
                val sep = if (it.contains("?")) "&" else "?"
                "${it}${sep}cpn=${outcome.cpn}"
            }
            val storyboardSpec = runCatching {
                root.getAsJsonObject("storyboards")
                    ?.getAsJsonObject("playerStoryboardSpecRenderer")
                    ?.get("spec")?.asString
            }.getOrNull()

            if (rawQualities.isNotEmpty() || hlsUrl != null || !statusStr.equals("OK", true)) {
                val bundle = StudioBundle(
                    meta = StudioVideoMeta(
                        videoId = videoId,
                        title = title,
                        channelName = channel,
                        channelId = channelId,
                        durationSeconds = lenSec,
                        isLive = isLive,
                        isPrivate = isPrivate,
                        playabilityStatus = statusStr,
                        playabilityReason = reasonStr
                    ),
                    qualities = rawQualities,
                    audioFormats = audioStreams,
                    audioTracks = tracks,
                    hlsUrl = hlsUrl,
                    userAgent = ua,
                    cpn = outcome.cpn,
                    storyboardSpec = storyboardSpec,
                    tierId = tier
                )
                if (rawQualities.isNotEmpty() || hlsUrl != null) {
                    ResolvedStreamCache.putBundle(videoId, bundle)
                }
                return@withContext bundle
            }
        }
        null
    }

    fun clearVideoMemory(videoId: String) {
        videoFailedTiers.remove(videoId)
        ResolvedStreamCache.invalidateVideo(videoId)
    }

    suspend fun resolve(
        videoId: String,
        preferredMaxHeight: Int = 1080,
        preferHls: Boolean = false,
        skipFailed: Boolean = true,
        forceFresh: Boolean = false,
        targetTierId: String? = null,
        allowDash: Boolean = true,
        isPrefetch: Boolean = false,
        preferredTrackId: String? = AudioFormatPicker.preferredTrackId
    ): ResolvedVideoStream? = withContext(Dispatchers.IO) {
        if (!isPrefetch) {
            lastFailureReason = null
            lastHttpCode = null
        }
        val normalizedTarget = targetTierId?.let { canonicalTierId(it) }
        val useFresh = forceFresh || ExtractorPrefs.isForceFreshResolve()
        val modeKey = when {
            preferHls -> "hls"
            allowDash && ExtractorPrefs.isDashAdaptiveEnabled() -> "dash"
            else -> "prog"
        }
        val cacheHeight = if (modeKey == "dash") 0 else preferredMaxHeight
        val dashTrackSuffix = "_${preferredTrackId ?: "default"}"
        val cacheTierKey = if (modeKey == "dash") {
            "${normalizedTarget ?: "auto"}_dash$dashTrackSuffix"
        } else {
            "${normalizedTarget ?: "auto"}_$modeKey"
        }
        if (!useFresh) {
            ResolvedStreamCache.get(videoId, cacheHeight, cacheTierKey)?.let { cached ->
                DiagnosticLogger.log(cached.tierId, "CACHE_HIT", "Resolved from 20m cache (${cached.tierId})")
                return@withContext cached
            }
        }
        val failed = if (skipFailed) videoFailedTiers[videoId] ?: emptySet() else emptySet()

        val visionProgEligible = (normalizedTarget == null || normalizedTarget == ClientHealthRegistry.CLIENT_VISIONOS_PROG) &&
            !failed.contains(ClientHealthRegistry.CLIENT_VISIONOS_PROG)
        val visionHlsEligible = (normalizedTarget == null || normalizedTarget == ClientHealthRegistry.CLIENT_VISIONOS_HLS) &&
            !failed.contains(ClientHealthRegistry.CLIENT_VISIONOS_HLS)
        val iosHlsEligible = (normalizedTarget == null || normalizedTarget == ClientHealthRegistry.CLIENT_IOS_HLS) &&
            !failed.contains(ClientHealthRegistry.CLIENT_IOS_HLS)

        val tryVisionProg = visionProgEligible && TierCircuitBreaker.canExecute(ClientHealthRegistry.CLIENT_VISIONOS_PROG)
        val tryVisionHls = visionHlsEligible && TierCircuitBreaker.canExecute(ClientHealthRegistry.CLIENT_VISIONOS_HLS)

        if (tryVisionProg || tryVisionHls) {
            try {
            val outcome = fetchPlayer(videoId = videoId, isVisionOs = true, forceFresh = useFresh)
            val root = outcome.root
            if (root != null) {
                val streamingData = root.getAsJsonObject("streamingData")
                val adaptive = streamingData?.getAsJsonArray("adaptiveFormats")
                val vCount = adaptive?.count {
                    it.isJsonObject && it.asJsonObject.get("mimeType")?.asString?.startsWith("video/") == true
                } ?: 0
                val aCount = adaptive?.count {
                    it.isJsonObject && it.asJsonObject.get("mimeType")?.asString?.startsWith("audio/") == true
                } ?: 0
                val hasHls = !streamingData?.get("hlsManifestUrl")?.asString.isNullOrBlank()

                val order = if (preferHls) {
                    listOf(ClientHealthRegistry.CLIENT_VISIONOS_HLS, ClientHealthRegistry.CLIENT_VISIONOS_PROG)
                } else {
                    listOf(ClientHealthRegistry.CLIENT_VISIONOS_PROG, ClientHealthRegistry.CLIENT_VISIONOS_HLS)
                }

                for (tier in order) {
                    if (tier == ClientHealthRegistry.CLIENT_VISIONOS_PROG && tryVisionProg) {
                        if (allowDash && ExtractorPrefs.isDashAdaptiveEnabled()) {
                            val dash = parseDash(root, outcome.cpn, ClientHealthRegistry.CLIENT_VISIONOS_DASH, VisionOsProfile.USER_AGENT, preferredTrackId)
                            if (dash != null) {
                                ClientHealthRegistry.record(
                                    ClientHealthSnapshot(
                                        clientId = tier,
                                        displayName = "VISIONOS Progressive",
                                        configuredVersion = VisionOsProfile.clientVersion,
                                        lastResult = "OK",
                                        playabilityStatus = outcome.playabilityStatus,
                                        httpStatus = outcome.httpStatus,
                                        latencyMs = outcome.latencyMs,
                                        videoFormatCount = vCount,
                                        audioFormatCount = aCount,
                                        hasHlsManifest = hasHls,
                                        lastSuccessMs = System.currentTimeMillis()
                                    )
                                )
                                TierCircuitBreaker.recordSuccess(tier)
                                ResolvedStreamCache.put(videoId, 0, "${normalizedTarget ?: "auto"}_dash$dashTrackSuffix", dash)
                                DiagnosticLogger.log(dash.tierId, "DASH_OK", "Built synthetic DASH MPD (${dash.availableQualities.size} qualities)")
                                return@withContext dash
                            }
                        }
                        val prog = parseProgressive(root, outcome.cpn, tier, VisionOsProfile.USER_AGENT, preferredMaxHeight, preferredTrackId)
                        ClientHealthRegistry.record(
                            ClientHealthSnapshot(
                                clientId = tier,
                                displayName = "VISIONOS Progressive",
                                configuredVersion = VisionOsProfile.clientVersion,
                                lastResult = if (prog != null) "OK" else "FAIL",
                                playabilityStatus = outcome.playabilityStatus,
                                httpStatus = outcome.httpStatus,
                                latencyMs = outcome.latencyMs,
                                videoFormatCount = vCount,
                                audioFormatCount = aCount,
                                hasHlsManifest = hasHls,
                                lastSuccessMs = if (prog != null) System.currentTimeMillis() else 0L,
                                lastError = if (prog == null) "No progressive formats" else ""
                            )
                        )
                        if (prog != null) {
                            TierCircuitBreaker.recordSuccess(tier)
                            DiagnosticLogger.log(tier, "SUCCESS", "Resolved ${prog.selectedQuality.label} (${outcome.latencyMs}ms)")
                            ResolvedStreamCache.put(videoId, preferredMaxHeight, "${normalizedTarget ?: "auto"}_prog", prog)
                            return@withContext prog
                        }
                    } else if (tier == ClientHealthRegistry.CLIENT_VISIONOS_HLS && tryVisionHls) {
                        val hls = parseHls(root, outcome.cpn, tier, VisionOsProfile.USER_AGENT)
                        ClientHealthRegistry.record(
                            ClientHealthSnapshot(
                                clientId = tier,
                                displayName = "VISIONOS HLS",
                                configuredVersion = VisionOsProfile.clientVersion,
                                lastResult = if (hls != null) "OK" else "FAIL",
                                playabilityStatus = outcome.playabilityStatus,
                                httpStatus = outcome.httpStatus,
                                latencyMs = outcome.latencyMs,
                                videoFormatCount = vCount,
                                audioFormatCount = aCount,
                                hasHlsManifest = hasHls,
                                lastSuccessMs = if (hls != null) System.currentTimeMillis() else 0L,
                                lastError = if (hls == null) "No HLS manifest" else ""
                            )
                        )
                        if (hls != null) {
                            TierCircuitBreaker.recordSuccess(tier)
                            DiagnosticLogger.log(tier, "SUCCESS", "Resolved HLS (${outcome.latencyMs}ms)")
                            ResolvedStreamCache.put(videoId, preferredMaxHeight, "${normalizedTarget ?: "auto"}_hls", hls)
                            return@withContext hls
                        }
                    }
                }
            } else {
                if (!isPrefetch) {
                    lastHttpCode = outcome.httpStatus
                    lastFailureReason = outcome.error.ifBlank { outcome.playabilityStatus }
                }
                if (outcome.playabilityKind == PlayabilityClassifier.Kind.VIDEO_SPECIFIC) {
                    return@withContext null
                }
                if (tryVisionProg) {
                    ClientHealthRegistry.record(
                        ClientHealthSnapshot(
                            clientId = ClientHealthRegistry.CLIENT_VISIONOS_PROG,
                            displayName = "VISIONOS Progressive",
                            configuredVersion = VisionOsProfile.clientVersion,
                            lastResult = "FAIL",
                            playabilityStatus = outcome.playabilityStatus,
                            httpStatus = outcome.httpStatus,
                            latencyMs = outcome.latencyMs,
                            lastError = outcome.error
                        )
                    )
                    if (!isPrefetch) {
                        val isTierFault = outcome.httpStatus == 403 || outcome.httpStatus == 429 ||
                            outcome.playabilityKind == PlayabilityClassifier.Kind.BOT_CHECK ||
                            outcome.playabilityKind == PlayabilityClassifier.Kind.TIER_WIDE
                        if (isTierFault) {
                            TierCircuitBreaker.recordFailure(ClientHealthRegistry.CLIENT_VISIONOS_PROG)
                        } else {
                            TierCircuitBreaker.releaseTrial(ClientHealthRegistry.CLIENT_VISIONOS_PROG)
                        }
                    }
                }
                if (tryVisionHls) {
                    ClientHealthRegistry.record(
                        ClientHealthSnapshot(
                            clientId = ClientHealthRegistry.CLIENT_VISIONOS_HLS,
                            displayName = "VISIONOS HLS",
                            configuredVersion = VisionOsProfile.clientVersion,
                            lastResult = "FAIL",
                            playabilityStatus = outcome.playabilityStatus,
                            httpStatus = outcome.httpStatus,
                            latencyMs = outcome.latencyMs,
                            lastError = outcome.error
                        )
                    )
                    if (!isPrefetch) {
                        val isTierFault = outcome.httpStatus == 403 || outcome.httpStatus == 429 ||
                            outcome.playabilityKind == PlayabilityClassifier.Kind.BOT_CHECK ||
                            outcome.playabilityKind == PlayabilityClassifier.Kind.TIER_WIDE
                        if (isTierFault) {
                            TierCircuitBreaker.recordFailure(ClientHealthRegistry.CLIENT_VISIONOS_HLS)
                        } else {
                            TierCircuitBreaker.releaseTrial(ClientHealthRegistry.CLIENT_VISIONOS_HLS)
                        }
                    }
                }
            }
            } finally {
                if (tryVisionProg) TierCircuitBreaker.releaseTrial(ClientHealthRegistry.CLIENT_VISIONOS_PROG)
                if (tryVisionHls) TierCircuitBreaker.releaseTrial(ClientHealthRegistry.CLIENT_VISIONOS_HLS)
            }
        }

        val tryIosHls = iosHlsEligible && TierCircuitBreaker.canExecute(ClientHealthRegistry.CLIENT_IOS_HLS)
        if (tryIosHls) {
            try {
            val outcome = fetchPlayer(videoId = videoId, isVisionOs = false, forceFresh = useFresh)
            val root = outcome.root
            if (root != null) {
                val streamingData = root.getAsJsonObject("streamingData")
                val hasHls = !streamingData?.get("hlsManifestUrl")?.asString.isNullOrBlank()
                val hls = parseHls(root, outcome.cpn, ClientHealthRegistry.CLIENT_IOS_HLS, IosProfile.USER_AGENT)
                ClientHealthRegistry.record(
                    ClientHealthSnapshot(
                        clientId = ClientHealthRegistry.CLIENT_IOS_HLS,
                        displayName = "IOS HLS",
                        configuredVersion = IosProfile.clientVersion,
                        lastResult = if (hls != null) "OK" else "FAIL",
                        playabilityStatus = outcome.playabilityStatus,
                        httpStatus = outcome.httpStatus,
                        latencyMs = outcome.latencyMs,
                        hasHlsManifest = hasHls,
                        lastSuccessMs = if (hls != null) System.currentTimeMillis() else 0L,
                        lastError = if (hls == null) "No HLS manifest" else ""
                    )
                )
                if (hls != null) {
                    TierCircuitBreaker.recordSuccess(ClientHealthRegistry.CLIENT_IOS_HLS)
                    DiagnosticLogger.log(ClientHealthRegistry.CLIENT_IOS_HLS, "SUCCESS", "Resolved iOS HLS (${outcome.latencyMs}ms)")
                    ResolvedStreamCache.put(videoId, preferredMaxHeight, "${normalizedTarget ?: "auto"}_hls", hls)
                            return@withContext hls
                }
            } else {
                if (!isPrefetch) {
                    lastHttpCode = outcome.httpStatus
                    lastFailureReason = outcome.error.ifBlank { outcome.playabilityStatus }
                }
                ClientHealthRegistry.record(
                    ClientHealthSnapshot(
                        clientId = ClientHealthRegistry.CLIENT_IOS_HLS,
                        displayName = "IOS HLS",
                        configuredVersion = IosProfile.clientVersion,
                        lastResult = "FAIL",
                        playabilityStatus = outcome.playabilityStatus,
                        httpStatus = outcome.httpStatus,
                        latencyMs = outcome.latencyMs,
                        lastError = outcome.error
                    )
                )
                if (!isPrefetch) {
                    val isTierFault = outcome.httpStatus == 403 || outcome.httpStatus == 429 ||
                        outcome.playabilityKind == PlayabilityClassifier.Kind.BOT_CHECK ||
                        outcome.playabilityKind == PlayabilityClassifier.Kind.TIER_WIDE
                    if (isTierFault) {
                        TierCircuitBreaker.recordFailure(ClientHealthRegistry.CLIENT_IOS_HLS)
                    } else {
                        TierCircuitBreaker.releaseTrial(ClientHealthRegistry.CLIENT_IOS_HLS)
                    }
                }
            }
            } finally {
                TierCircuitBreaker.releaseTrial(ClientHealthRegistry.CLIENT_IOS_HLS)
            }
        }

        null
    }

    /**
     * Developer Options: probes VISIONOS (progressive + HLS) and IOS (HLS) against [videoId],
     * then verifies CDN byte delivery with ranged GETs (probing up to 2 MB on video & audio).
     */
    suspend fun probeAllClients(videoId: String): List<ClientProbeReport> = withContext(Dispatchers.IO) {
        val reports = mutableListOf<ClientProbeReport>()

        // 1. VISIONOS
        val vOut = fetchPlayer(videoId, isVisionOs = true, forceFresh = true)
        val vRoot = vOut.root
        if (vRoot != null) {
            val sd = vRoot.getAsJsonObject("streamingData")
            val af = sd?.getAsJsonArray("adaptiveFormats")
            val vCount = af?.count { it.isJsonObject && it.asJsonObject.get("mimeType")?.asString?.startsWith("video/") == true } ?: 0
            val aCount = af?.count { it.isJsonObject && it.asJsonObject.get("mimeType")?.asString?.startsWith("audio/") == true } ?: 0
            val hasHls = !sd?.get("hlsManifestUrl")?.asString.isNullOrBlank()
            val prog = parseProgressive(vRoot, vOut.cpn, ClientHealthRegistry.CLIENT_VISIONOS_PROG, VisionOsProfile.USER_AGENT, 1080)
            if (prog != null) {
                val (vBytes, vNote) = probeUrlBytes(prog.selectedQuality.videoUrl, VisionOsProfile.USER_AGENT, targetBytes = 2L * 1024L * 1024L)
                val (aBytes, aNote) = probeUrlBytes(prog.audioUrl, VisionOsProfile.USER_AGENT, targetBytes = 2L * 1024L * 1024L)
                reports.add(
                    ClientProbeReport(
                        clientId = ClientHealthRegistry.CLIENT_VISIONOS_PROG,
                        displayName = "VISIONOS Progressive",
                        playabilityStatus = vOut.playabilityStatus,
                        httpStatus = vOut.httpStatus,
                        latencyMs = vOut.latencyMs,
                        videoFormats = vCount,
                        audioFormats = aCount,
                        hasHls = hasHls,
                        videoBytesServed = vBytes,
                        audioBytesServed = aBytes,
                        stoppedAtNote = "V: $vNote | A: $aNote"
                    )
                )
            } else {
                reports.add(
                    ClientProbeReport(
                        ClientHealthRegistry.CLIENT_VISIONOS_PROG, "VISIONOS Progressive",
                        vOut.playabilityStatus, vOut.httpStatus, vOut.latencyMs, vCount, aCount, hasHls, 0L, 0L, "No progressive formats"
                    )
                )
            }
            val vHls = parseHls(vRoot, vOut.cpn, ClientHealthRegistry.CLIENT_VISIONOS_HLS, VisionOsProfile.USER_AGENT)
            val hlsNote = if (vHls != null) probeHlsManifest(vHls.hlsUrl, VisionOsProfile.USER_AGENT) else "No HLS manifest"
            reports.add(
                ClientProbeReport(
                    ClientHealthRegistry.CLIENT_VISIONOS_HLS, "VISIONOS HLS",
                    vOut.playabilityStatus, vOut.httpStatus, vOut.latencyMs, vCount, aCount, hasHls, 0L, 0L, hlsNote
                )
            )
        } else {
            reports.add(
                ClientProbeReport(
                    ClientHealthRegistry.CLIENT_VISIONOS_PROG, "VISIONOS Progressive",
                    vOut.playabilityStatus, vOut.httpStatus, vOut.latencyMs, 0, 0, false, 0L, 0L, vOut.error
                )
            )
        }

        // 2. IOS HLS
        val iOut = fetchPlayer(videoId, isVisionOs = false, forceFresh = true)
        val iRoot = iOut.root
        if (iRoot != null) {
            val sd = iRoot.getAsJsonObject("streamingData")
            val hasHls = !sd?.get("hlsManifestUrl")?.asString.isNullOrBlank()
            val iHls = parseHls(iRoot, iOut.cpn, ClientHealthRegistry.CLIENT_IOS_HLS, IosProfile.USER_AGENT)
            val hlsNote = if (iHls != null) probeHlsManifest(iHls.hlsUrl, IosProfile.USER_AGENT) else "No HLS manifest"
            reports.add(
                ClientProbeReport(
                    ClientHealthRegistry.CLIENT_IOS_HLS, "IOS HLS",
                    iOut.playabilityStatus, iOut.httpStatus, iOut.latencyMs, 0, 0, hasHls, 0L, 0L, hlsNote
                )
            )
        } else {
            reports.add(
                ClientProbeReport(
                    ClientHealthRegistry.CLIENT_IOS_HLS, "IOS HLS",
                    iOut.playabilityStatus, iOut.httpStatus, iOut.latencyMs, 0, 0, false, 0L, 0L, iOut.error
                )
            )
        }

        reports
    }

    private fun probeUrlBytes(url: String, userAgent: String, targetBytes: Long): Pair<Long, String> {
        var total = 0L
        val step = 512L * 1024L // 512 KB ranged steps up to 2 MB
        while (total < targetBytes) {
            val len = minOf(step, targetBytes - total)
            try {
                val req = YoutubeRequests.build(url = url, position = total, length = len, userAgent = userAgent)
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 416 && total > 0L) {
                        return total to "EOF at ${total / 1024} KB (end of stream)"
                    }
                    if (!resp.isSuccessful) {
                        return total to "Stopped at ${total / 1024} KB (HTTP ${resp.code})"
                    }
                    val bytes = resp.readBytesCapped(512L * 1024L).size.toLong()
                    if (bytes <= 0L) return total to "Empty body at ${total / 1024} KB"
                    total += bytes
                    if (bytes < len) {
                        return total to "Served ${total / 1024} KB (stream end)"
                    }
                }
            } catch (e: Exception) {
                return total to "Stopped at ${total / 1024} KB (${e.javaClass.simpleName})"
            }
        }
        return total to "OK (${total / 1024} KB served)"
    }

    private fun probeHlsManifest(url: String, userAgent: String): String {
        return try {
            val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return "Manifest HTTP ${resp.code}"
                val body = runCatching { resp.readCapped(2L * 1024L * 1024L) }.getOrDefault("")
                if (body.contains("#EXTM3U")) "Manifest OK (#EXTM3U, ${body.length} chars)" else "Invalid manifest"
            }
        } catch (e: Exception) {
            "Manifest ${e.javaClass.simpleName}"
        }
    }

    private fun parseDash(
        root: JsonObject,
        cpn: String,
        tierId: String,
        userAgent: String,
        preferredTrackId: String? = AudioFormatPicker.preferredTrackId
    ): ResolvedVideoStream.DashAdaptive? {
        val streamingData = root.getAsJsonObject("streamingData") ?: return null
        val adaptiveFormats = streamingData.getAsJsonArray("adaptiveFormats") ?: return null
        val durSec = root.getAsJsonObject("videoDetails")?.get("lengthSeconds")?.asString?.toLongOrNull() ?: return null
        if (durSec <= 0L) return null
        val built = DashMpdBuilder.buildMpdWithQualities(
            adaptiveFormats = adaptiveFormats,
            durationSeconds = durSec,
            cpn = cpn,
            preferredMaxHeight = Int.MAX_VALUE,
            preferredTrackId = preferredTrackId
        ) { UrlPolicy.isAllowed(it, PolicyScope.STREAM) } ?: return null
        val mpd = built.mpdXml
        val qualities = built.qualities
        val loudnessDb = try {
            root.getAsJsonObject("playerConfig")?.getAsJsonObject("audioConfig")?.get("loudnessDb")?.asFloat
        } catch (_: Exception) { null }
        val captions = VideoFormatPicker.extractCaptions(root)
        val storyboardSpec = try {
            root.getAsJsonObject("storyboards")?.getAsJsonObject("playerStoryboardSpecRenderer")?.get("spec")?.asString
        } catch (_: Exception) { null }

        return ResolvedVideoStream.DashAdaptive(
            mpdXml = mpd,
            availableQualities = qualities,
            tierId = tierId,
            userAgent = userAgent,
            loudnessDb = loudnessDb,
            captions = captions,
            storyboardSpec = storyboardSpec
        )
    }

    private fun parseProgressive(
        root: JsonObject,
        cpn: String,
        tierId: String,
        userAgent: String,
        preferredMaxHeight: Int,
        preferredTrackId: String? = AudioFormatPicker.preferredTrackId
    ): ResolvedVideoStream.MergedProgressive? {
        val streamingData = root.getAsJsonObject("streamingData") ?: return null
        val adaptiveFormats = streamingData.getAsJsonArray("adaptiveFormats") ?: return null

        val qualities = VideoFormatPicker.extractQualityOptions(adaptiveFormats)
        val selected = VideoFormatPicker.pickForTargetHeight(qualities, preferredMaxHeight) ?: return null
        val audioObj = AudioFormatPicker.pick(adaptiveFormats, targetTrackId = preferredTrackId) { UrlPolicy.isAllowed(it, PolicyScope.STREAM) } ?: return null
        val audioUrl = audioObj.get("url")?.asString ?: return null
        val audioMime = audioObj.get("mimeType")?.asString?.substringBefore(";") ?: "audio/webm"
        val audioBitrate = AudioFormatPicker.longOf(audioObj, "averageBitrate").takeIf { it > 0L }
            ?: AudioFormatPicker.longOf(audioObj, "bitrate")
        val audioLabel = if (audioMime.contains("opus")) "Opus (${audioBitrate / 1000}kbps)" else "AAC (${audioBitrate / 1000}kbps)"

        val loudnessDb = try {
            root.getAsJsonObject("playerConfig")
                ?.getAsJsonObject("audioConfig")
                ?.get("loudnessDb")?.asFloat
        } catch (_: Exception) {
            null
        }
        val captions = VideoFormatPicker.extractCaptions(root)
        val storyboardSpec = try {
            root.getAsJsonObject("storyboards")
                ?.getAsJsonObject("playerStoryboardSpecRenderer")
                ?.get("spec")?.asString
        } catch (_: Exception) { null }


        val wantWebmAudio = selected.mimeType.contains("webm", ignoreCase = true)
        val sameContainerAudio = AudioFormatPicker.pick(
            adaptiveFormats,
            preferAacNow = !wantWebmAudio,
            targetTrackId = preferredTrackId
        ) { UrlPolicy.isAllowed(it, PolicyScope.STREAM) }
        val dlAudioRawUrl = sameContainerAudio?.get("url")?.asString
        val dlAudioMime = sameContainerAudio?.get("mimeType")?.asString?.substringBefore(";")

        val sepV = if (selected.videoUrl.contains("?")) "&" else "?"
        val sepA = if (audioUrl.contains("?")) "&" else "?"
        val sepDlA = if (dlAudioRawUrl?.contains("?") == true) "&" else "?"

        return ResolvedVideoStream.MergedProgressive(
            selectedQuality = selected.copy(videoUrl = "${selected.videoUrl}${sepV}cpn=$cpn"),
            availableQualities = qualities.map { q ->
                val sep = if (q.videoUrl.contains("?")) "&" else "?"
                q.copy(videoUrl = "${q.videoUrl}${sep}cpn=$cpn")
            },
            audioUrl = "${audioUrl}${sepA}cpn=$cpn",
            audioMime = audioMime,
            audioLabel = audioLabel,
            tierId = tierId,
            userAgent = userAgent,
            loudnessDb = loudnessDb,
            captions = captions,
            storyboardSpec = storyboardSpec,
            downloadAudioUrl = dlAudioRawUrl?.let { "${it}${sepDlA}cpn=$cpn" },
            downloadAudioMime = dlAudioMime
        )
    }

    private fun parseHls(
        root: JsonObject,
        cpn: String,
        tierId: String,
        userAgent: String
    ): ResolvedVideoStream.HlsAdaptive? {
        val streamingData = root.getAsJsonObject("streamingData") ?: return null
        val hlsUrl = streamingData.get("hlsManifestUrl")?.asString ?: return null
        if (!UrlPolicy.isAllowed(hlsUrl, PolicyScope.STREAM)) return null

        val loudnessDb = try {
            root.getAsJsonObject("playerConfig")
                ?.getAsJsonObject("audioConfig")
                ?.get("loudnessDb")?.asFloat
        } catch (_: Exception) {
            null
        }
        val captions = VideoFormatPicker.extractCaptions(root)
        val storyboardSpec = try {
            root.getAsJsonObject("storyboards")
                ?.getAsJsonObject("playerStoryboardSpecRenderer")
                ?.get("spec")?.asString
        } catch (_: Exception) { null }

        val sep = if (hlsUrl.contains("?")) "&" else "?"

        return ResolvedVideoStream.HlsAdaptive(
            hlsUrl = "${hlsUrl}${sep}cpn=$cpn",
            formatLabel = "Auto (HLS)",
            tierId = tierId,
            userAgent = userAgent,
            loudnessDb = loudnessDb,
            captions = captions,
            storyboardSpec = storyboardSpec
        )
    }

    @Volatile private var inMemoryVisitorData: String? = null
    @Volatile private var inMemoryIosVisitorData: String? = null

    private fun getOrFetchIosVisitorData(forceRefresh: Boolean = false): String? {
        if (!forceRefresh) {
            ExtractorPrefs.getIosVisitorData()?.takeIf { it.isNotBlank() }?.let {
                inMemoryIosVisitorData = it
                return it
            }
            inMemoryIosVisitorData?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return try {
            val headers = IosProfile.buildHeaders(null)
            val body = JsonObject().apply {
                add("context", JsonObject().apply { add("client", IosProfile.buildClientContext(null)) })
            }
            val req = Request.Builder()
                .url(YT_VISITOR_URL)
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .post(gson.toJson(body).toRequestBody(jsonMediaType))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = gson.fromJson(resp.readCapped(2L * 1024L * 1024L), JsonObject::class.java)
                val token = root?.getAsJsonObject("responseContext")?.get("visitorData")?.asString
                if (!token.isNullOrBlank()) {
                    inMemoryIosVisitorData = token
                    ExtractorPrefs.setIosVisitorData(token)
                    token
                } else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "iOS visitor data fetch failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun getOrFetchVisitorData(forceRefresh: Boolean = false): String? {
        if (!forceRefresh) {
            ExtractorPrefs.getVisitorData()?.takeIf { it.isNotBlank() }?.let {
                inMemoryVisitorData = it
                return it
            }
            inMemoryVisitorData?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return try {
            val headers = VisionOsProfile.buildHeaders(null)
            val body = JsonObject().apply {
                add("context", JsonObject().apply { add("client", VisionOsProfile.buildClientContext(null)) })
            }
            val req = Request.Builder()
                .url(YT_VISITOR_URL)
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .post(gson.toJson(body).toRequestBody(jsonMediaType))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = gson.fromJson(resp.readCapped(2L * 1024L * 1024L), JsonObject::class.java)
                val token = root?.getAsJsonObject("responseContext")?.get("visitorData")?.asString
                if (!token.isNullOrBlank()) {
                    inMemoryVisitorData = token
                    ExtractorPrefs.setVisitorData(token)
                    token
                } else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Visitor data fetch failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun fetchPlayer(
        videoId: String,
        isVisionOs: Boolean,
        forceFresh: Boolean,
        hasRefreshedVisitor: Boolean = false
    ): PlayerFetchOutcome {
        val startMs = System.currentTimeMillis()
        val cpn = randomCpn()
        val visitor = if (isVisionOs) getOrFetchVisitorData(forceRefresh = false) else getOrFetchIosVisitorData(forceRefresh = false)

        val clientObj = if (isVisionOs) {
            VisionOsProfile.buildClientContext(visitor)
        } else {
            IosProfile.buildClientContext(visitor)
        }

        val bodyJson = JsonObject().apply {
            add("context", JsonObject().apply { add("client", clientObj) })
            addProperty("videoId", videoId)
            addProperty("cpn", cpn)
            addProperty("contentCheckOk", true)
            addProperty("racyCheckOk", true)
        }

        val headers = if (isVisionOs) VisionOsProfile.buildHeaders(visitor) else IosProfile.buildHeaders(visitor)
        val reqBuilder = Request.Builder()
            .url(GAPIS_PLAYER_URL)
            .post(gson.toJson(bodyJson).toRequestBody(jsonMediaType))
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        return try {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val latency = System.currentTimeMillis() - startMs
                if (!resp.isSuccessful) {
                    if (resp.code == 403 && !hasRefreshedVisitor) {
                        if (isVisionOs) getOrFetchVisitorData(forceRefresh = true)
                        else getOrFetchIosVisitorData(forceRefresh = true)
                        return fetchPlayer(videoId, isVisionOs = isVisionOs, forceFresh = forceFresh, hasRefreshedVisitor = true)
                    }
                    val tag = if (isVisionOs) "visionos" else "ios_video_hls"
                    DiagnosticLogger.log(tag, "HTTP_${resp.code}", "Player API HTTP ${resp.code} (${latency}ms)")
                    return PlayerFetchOutcome(null, cpn, resp.code, "HTTP_${resp.code}", latency, "HTTP ${resp.code}")
                }
                val raw = runCatching { resp.readCapped(4L * 1024L * 1024L) }.getOrNull()
                    ?: return PlayerFetchOutcome(null, cpn, resp.code, "EMPTY", latency, "Empty body")
                val root = gson.fromJson(raw, JsonObject::class.java)
                    ?: return PlayerFetchOutcome(null, cpn, resp.code, "BAD_JSON", latency, "Invalid JSON")
                val playability = root.getAsJsonObject("playabilityStatus")
                val status = playability?.get("status")?.asString ?: "UNKNOWN"
                val reason = playability?.get("reason")?.asString ?: ""
                if (status != "OK") {
                    val kind = PlayabilityClassifier.classify(status, reason)
                    if (kind == PlayabilityClassifier.Kind.BOT_CHECK && !hasRefreshedVisitor) {
                        if (isVisionOs) getOrFetchVisitorData(forceRefresh = true)
                        else getOrFetchIosVisitorData(forceRefresh = true)
                        return fetchPlayer(videoId, isVisionOs = isVisionOs, forceFresh = forceFresh, hasRefreshedVisitor = true)
                    }
                    val tag = if (isVisionOs) "visionos" else "ios_video_hls"
                    DiagnosticLogger.log(tag, status, "Playability $status ($kind): $reason (${latency}ms)")
                    return PlayerFetchOutcome(null, cpn, resp.code, status, latency, "$status${if (reason.isNotBlank()) ": $reason" else ""}", playabilityKind = kind)
                }
                PlayerFetchOutcome(root, cpn, resp.code, status, latency)
            }
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - startMs
            Log.w(TAG, "Player fetch failed: ${e.javaClass.simpleName}")
            DiagnosticLogger.log("network", "ERROR", "Player fetch ${e.javaClass.simpleName} (${latency}ms)")
            PlayerFetchOutcome(null, cpn, null, "EXCEPTION", latency, e.javaClass.simpleName)
        }
    }

    private fun randomCpn(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        return buildString(16) { repeat(16) { append(chars[Random.nextInt(chars.length)]) } }
    }
}
