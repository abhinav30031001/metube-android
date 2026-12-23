package com.metube.player.data.network

import java.util.concurrent.ConcurrentHashMap

data class ClientHealthSnapshot(
    val clientId: String,
    val displayName: String,
    val configuredVersion: String,
    val lastResult: String = "IDLE", // IDLE, OK, FAIL
    val playabilityStatus: String = "-",
    val httpStatus: Int? = null,
    val latencyMs: Long = 0L,
    val videoFormatCount: Int = 0,
    val audioFormatCount: Int = 0,
    val hasHlsManifest: Boolean = false,
    val lastSuccessMs: Long = 0L,
    val lastError: String = ""
)

data class ClientProbeReport(
    val clientId: String,
    val displayName: String,
    val playabilityStatus: String,
    val httpStatus: Int?,
    val latencyMs: Long,
    val videoFormats: Int,
    val audioFormats: Int,
    val hasHls: Boolean,
    val videoBytesServed: Long,
    val audioBytesServed: Long,
    val stoppedAtNote: String
)

object ClientHealthRegistry {
    const val CLIENT_VISIONOS_PROG = "visionos_video_progressive"
    const val CLIENT_VISIONOS_DASH = "visionos_video_dash"
    const val CLIENT_VISIONOS_HLS = "visionos_video_hls"
    const val CLIENT_IOS_HLS = "ios_video_hls"
    const val CLIENT_WEB_SEARCH = "web_search"

    private val map = ConcurrentHashMap<String, ClientHealthSnapshot>()

    fun record(snapshot: ClientHealthSnapshot) {
        val prev = map[snapshot.clientId]
        val mergedSuccess = if (snapshot.lastResult == "OK") snapshot.lastSuccessMs else (prev?.lastSuccessMs ?: 0L)
        map[snapshot.clientId] = snapshot.copy(lastSuccessMs = mergedSuccess)
    }

    fun get(clientId: String, displayName: String, configuredVersion: String): ClientHealthSnapshot {
        return map[clientId]?.copy(configuredVersion = configuredVersion)
            ?: ClientHealthSnapshot(clientId, displayName, configuredVersion)
    }

    fun clearAll() {
        map.clear()
    }
}
