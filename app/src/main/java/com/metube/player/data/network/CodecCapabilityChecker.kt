package com.metube.player.data.network

import android.media.MediaCodecList
import android.os.Build
import java.util.concurrent.ConcurrentHashMap

data class DeviceCodecSupport(
    val hasHwAvc: Boolean = true,
    val hasHwVp9: Boolean = false,
    val hasHwAv1: Boolean = false,
    val maxVp9Height: Int = 1080,
    val maxAv1Height: Int = 1080,
    val supports60Fps: Boolean = true
)

/**
 * Checks device hardware decoder capabilities before choosing a video format,
 * using VideoCapabilities.areSizeAndRateSupported(w, h, fps) per format (cached per mime/size/fps),
 * plus a pure-Kotlin [isFormatSupported] helper for unit testing.
 */
object CodecCapabilityChecker {

    @Volatile
    private var cachedSupport: DeviceCodecSupport? = null

    private val formatSupportCache = ConcurrentHashMap<String, Boolean>()

    private val cachedCodecInfos: Array<android.media.MediaCodecInfo> by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
    }

    private fun resolveCodecMime(rawMime: String): String {
        val m = rawMime.lowercase()
        return when {
            m.contains("avc1") || m.contains("avc") -> "video/avc"
            m.contains("vp9") || m.contains("vp09") -> "video/x-vnd.on2.vp9"
            m.contains("av01") -> "video/av01"
            else -> m.substringBefore(";").trim()
        }
    }

    private fun isHardwareDecoder(info: android.media.MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated
        } else {
            val n = info.name.lowercase()
            !n.startsWith("omx.google.") && !n.startsWith("c2.android.")
        }
    }

    fun getDeviceSupport(): DeviceCodecSupport {
        cachedSupport?.let { return it }
        val computed = try {
            val list = cachedCodecInfos
            var hwAvc = false
            var hwVp9 = false
            var hwAv1 = false
            var maxVp9H = 0
            var maxAv1H = 0

            for (info in list) {
                if (info.isEncoder) continue
                if (!isHardwareDecoder(info)) continue
                for (type in info.supportedTypes) {
                    val caps = runCatching { info.getCapabilitiesForType(type)?.videoCapabilities }.getOrNull()
                    val maxH = caps?.supportedHeights?.upper ?: 0
                    when (type.lowercase()) {
                        "video/avc" -> hwAvc = true
                        "video/x-vnd.on2.vp9" -> {
                            hwVp9 = true
                            if (maxH > maxVp9H) maxVp9H = maxH
                        }
                        "video/av01" -> {
                            hwAv1 = true
                            if (maxH > maxAv1H) maxAv1H = maxH
                        }
                    }
                }
            }
            DeviceCodecSupport(
                hasHwAvc = hwAvc,
                hasHwVp9 = hwVp9,
                hasHwAv1 = hwAv1,
                maxVp9Height = maxVp9H,
                maxAv1Height = maxAv1H,
                supports60Fps = hwAvc || hwVp9
            )
        } catch (_: Throwable) {
            DeviceCodecSupport()
        }
        cachedSupport = computed
        return computed
    }

    fun isFormatSupportedForDevice(
        mime: String,
        width: Int,
        height: Int,
        fps: Int,
        preferH264Only: Boolean = false
    ): Boolean {
        val m = mime.lowercase()
        if (preferH264Only && !m.contains("avc1") && !m.contains("avc")) {
            return false
        }
        val codecMime = resolveCodecMime(mime)
        val w = if (width > 0) width else (height * 16) / 9
        val key = "$codecMime|${w}x${height}@$fps"
        formatSupportCache[key]?.let { return it }

        val supported = try {
            val list = cachedCodecInfos
            var matched = false
            for (info in list) {
                if (info.isEncoder || !isHardwareDecoder(info)) continue
                for (type in info.supportedTypes) {
                    if (!type.equals(codecMime, ignoreCase = true)) continue
                    val vCaps = runCatching { info.getCapabilitiesForType(type)?.videoCapabilities }.getOrNull()
                    if (vCaps != null && (vCaps.areSizeAndRateSupported(w, height, fps.toDouble()) ||
                            (height > w && vCaps.areSizeAndRateSupported(height, w, fps.toDouble())))) {
                        matched = true
                        break
                    }
                }
                if (matched) break
            }
            matched
        } catch (_: Throwable) {
            // In pure-JVM unit tests MediaCodecList is unavailable; allow all codecs unless H.264 is forced.
            !preferH264Only || m.contains("avc1") || m.contains("avc")
        }
        formatSupportCache[key] = supported
        return supported
    }

    fun isFormatSupported(
        mime: String,
        height: Int,
        fps: Int,
        preferH264Only: Boolean = false,
        support: DeviceCodecSupport = getDeviceSupport()
    ): Boolean {
        val m = mime.lowercase()
        if (preferH264Only && !m.contains("avc1") && !m.contains("avc")) {
            return false
        }
        if (fps >= 48 && !support.supports60Fps) {
            return false
        }
        return when {
            m.contains("av01") -> support.hasHwAv1 && height <= support.maxAv1Height
            m.contains("vp9") || m.contains("vp09") -> support.hasHwVp9 && height <= support.maxVp9Height
            else -> true
        }
    }
}
