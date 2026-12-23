package com.metube.player.data.network

import com.google.gson.JsonObject
import com.metube.player.data.local.ExtractorPrefs

/**
 * YouTube InnerTube client profile for the official iOS YouTube app.
 *
 * Replaces ANDROID_VR as the Tier 3 fallback: since 2026-08-17 YouTube answers every ANDROID_VR
 * format request with HTTP 403 unless a GVS PO token is supplied, and yt-dlp removed the client
 * from its defaults (yt-dlp#17461).
 *
 * The iOS client returns an HLS master playlist (`hlsManifestUrl`) that needs no JS player,
 * no n-parameter deciphering and no PO token, so it is used HLS-only here.
 *
 * Values follow yt-dlp's INNERTUBE_CLIENTS['ios']. The version string is read from
 * [ExtractorPrefs] so it can be bumped without touching the code if YouTube starts rejecting it.
 */
object IosProfile {
    const val CLIENT_NAME = "IOS"
    const val DEFAULT_CLIENT_VERSION = "20.10.4"
    const val CLIENT_ID = "5" // INNERTUBE_CONTEXT_CLIENT_NAME for IOS
    const val DEVICE_MAKE = "Apple"
    const val DEVICE_MODEL = "iPhone16,2"
    const val OS_NAME = "iPhone"
    const val OS_VERSION = "18.3.2.22D82"

    val clientVersion: String
        get() = ExtractorPrefs.getIosVersion()

    fun getUserAgent(version: String = clientVersion): String =
        "com.google.ios.youtube/$version ($DEVICE_MODEL; U; CPU iOS 18_3_2 like Mac OS X;)"

    val USER_AGENT: String
        get() = getUserAgent(clientVersion)

    fun buildClientContext(visitorData: String? = null): JsonObject = JsonObject().apply {
        addProperty("clientName", CLIENT_NAME)
        addProperty("clientVersion", clientVersion)
        if (!visitorData.isNullOrBlank()) {
            addProperty("visitorData", visitorData)
        }
        addProperty("deviceMake", DEVICE_MAKE)
        addProperty("deviceModel", DEVICE_MODEL)
        addProperty("osName", OS_NAME)
        addProperty("osVersion", OS_VERSION)
        addProperty("userAgent", USER_AGENT)
        addProperty("hl", VisionOsProfile.getDeviceHl())
        addProperty("gl", VisionOsProfile.getDeviceGl())
        addProperty("utcOffsetMinutes", VisionOsProfile.getDeviceUtcOffsetMinutes())
    }

    fun buildHeaders(visitorData: String? = null): Map<String, String> = buildMap {
        put("User-Agent", USER_AGENT)
        put("Accept", "*/*")
        put("Accept-Language", "${VisionOsProfile.getDeviceHl()}, ${VisionOsProfile.getDeviceLanguage()};q=0.9")
        put("X-YouTube-Client-Name", CLIENT_ID)
        put("X-YouTube-Client-Version", clientVersion)
        if (!visitorData.isNullOrBlank()) {
            put("X-Goog-Visitor-Id", visitorData)
        }
    }
}
