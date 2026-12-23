package com.metube.player.data.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.metube.player.data.model.VideoItem
import com.metube.player.player.PlaybackPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Task C6: Stores user settings and client version numbers in private SharedPreferences,
 * with visitorData encrypted at rest via LocalCrypto (AES-256-GCM, AAD visitor_data).
 */
object ExtractorPrefs {
    private const val TAG = "ExtractorPrefs"
    private const val PREFS_NAME = "extractor_prefs"
    private const val AAD_VISITOR_DATA = "visitor_data"

    // Default constants - known working baselines
    const val DEFAULT_VISIONOS_VERSION = "1.02"
    const val DEFAULT_ANDROID_VR_VERSION = "1.71.26"
    const val DEFAULT_IOS_VERSION = "20.10.4"
    const val DEFAULT_REMIX_VERSION = "1.20260804.16.00"
    const val DEFAULT_WEB_VERSION = "2.20261112.01.00"

    private const val KEY_VISIONOS = "version_visionos"
    private const val KEY_ANDROID_VR = "version_android_vr"
    private const val KEY_IOS = "version_ios"
    private const val KEY_IOS_VISITOR_DATA = "visitor_data_ios"
    private const val KEY_REMIX = "version_remix"
    private const val KEY_VISITOR_DATA = "visitor_data"
    private const val KEY_ANDROID_VR_VISITOR_DATA = "visitor_data_android_vr"
    private const val KEY_MIGRATION_V717 = "migration_v717_applied"
    private const val KEY_MIGRATION_V724 = "migration_v724_applied"
    private const val KEY_LAST_CONFIG_TS = "last_config_ts"
    private const val KEY_LYRICS_LOOKUP_ENABLED = "lyrics_lookup_enabled"
    private const val KEY_WEB_VERSION = "version_web"
    private const val KEY_DEV_UNLOCKED = "dev_options_unlocked"
    private const val KEY_FORCE_FRESH = "dev_force_fresh_resolve"
    private const val KEY_LIVE_HUD = "dev_live_hud_enabled"
    private const val KEY_DASH_ADAPTIVE = "dev_dash_adaptive_enabled"
    private const val KEY_THEME_MODE = "app_theme_mode"
    private const val KEY_PAUSE_HISTORY = "pause_watch_history"
    private const val KEY_DEFAULT_AUTOPLAY = "default_autoplay"
    private const val KEY_DEFAULT_SPEED = "default_playback_speed"
        private const val KEY_SCREEN_PRIVACY = "screen_privacy"
    private const val KEY_SKIP_SILENCE = "skip_silence_enabled"
    private const val KEY_DATA_SAVER = "data_saver_enabled"
    private const val KEY_EXTREME_DATA_SAVER = "extreme_data_saver_enabled"
    private const val KEY_CHANNEL_SPEEDS = "channel_speeds_json"
    private const val KEY_SAVED_QUEUE = "saved_queue_json"
    private const val KEY_LAST_SESSION = "last_playback_session_json"
    private const val KEY_HIDE_WATCHED_HOME = "hide_watched_home"
    private const val KEY_SHORTS_MUTED = "shorts_muted"
    private const val KEY_SHORTS_AUTO_ADVANCE = "shorts_auto_advance"
    private const val KEY_SUB_CHECK_HOURS = "sub_check_interval_hours"
    private const val KEY_NOTIFIED_SUB_IDS = "sub_notified_video_ids"
    private const val KEY_INCOGNITO = "incognito_mode_enabled"
    private const val KEY_WIFI_ONLY_DL = "wifi_only_downloads"
    private const val KEY_DYNAMIC_COLOR = "material_you_dynamic_color"
    private const val KEY_CAPTION_SIZE_SP = "caption_size_sp"
    private const val KEY_CAPTION_BG_ALPHA = "caption_bg_alpha"
    private const val KEY_CAPTION_COLOR = "caption_text_color"
    private val _dynamicColorFlow = MutableStateFlow(false)
    val dynamicColorFlow = _dynamicColorFlow.asStateFlow()
    private val _incognitoFlow = MutableStateFlow(false)
    val incognitoFlow = _incognitoFlow.asStateFlow()
    private val _extremeDataSaverFlow = MutableStateFlow(false)
    val extremeDataSaverFlow = _extremeDataSaverFlow.asStateFlow()
    private val gson = Gson()
    private data class SavedSession(val video: VideoItem, val positionMs: Long, val durationMs: Long)
    private const val KEY_WIFI_QUALITY = "wifi_video_quality"
    private const val KEY_MOBILE_QUALITY = "mobile_video_quality"
    private const val KEY_CAPTIONS_DEFAULT = "captions_default_on"
    private const val KEY_CAPTION_LANG = "captions_default_lang"
    private const val KEY_BG_PLAY_DEFAULT = "bg_play_default"
    private const val KEY_SB_CATEGORIES = "sponsorblock_categories"
    private const val KEY_RYD_DEFAULT = "ryd_default"

    private var prefs: SharedPreferences? = null

    // In-memory fallbacks when hardware crypto is temporarily unavailable
    @Volatile private var inMemoryVisitorData: String? = null
    @Volatile private var inMemoryVrVisitorData: String? = null
    @Volatile private var inMemoryIosVisitorData: String? = null
    private val _themeModeFlow = MutableStateFlow("SYSTEM")
    val themeModeFlow = _themeModeFlow.asStateFlow()

    private val _screenPrivacyFlow = MutableStateFlow(false)
    val screenPrivacyFlow = _screenPrivacyFlow.asStateFlow()

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            migrateIfNeeded()
            _themeModeFlow.value = getThemeMode()
            _screenPrivacyFlow.value = prefs?.getBoolean(KEY_SCREEN_PRIVACY, false) ?: false
        _incognitoFlow.value = prefs?.getBoolean(KEY_INCOGNITO, false) ?: false
        _dynamicColorFlow.value = prefs?.getBoolean(KEY_DYNAMIC_COLOR, false) ?: false
        _extremeDataSaverFlow.value = prefs?.getBoolean(KEY_EXTREME_DATA_SAVER, false) ?: false
        }
    }

    private fun migrateIfNeeded() {
        val p = prefs ?: return
        val currentVisionOs = p.getString(KEY_VISIONOS, null)
        if (currentVisionOs == "1.04" || !p.getBoolean(KEY_MIGRATION_V717, false)) {
            p.edit()
                .putString(KEY_VISIONOS, DEFAULT_VISIONOS_VERSION)
                .putBoolean(KEY_MIGRATION_V717, true)
                .apply()
        }
        val currentVr = p.getString(KEY_ANDROID_VR, null)
        if (currentVr == "1.60.19" || !p.getBoolean(KEY_MIGRATION_V724, false)) {
            p.edit()
                .putString(KEY_ANDROID_VR, DEFAULT_ANDROID_VR_VERSION)
                .putBoolean(KEY_MIGRATION_V724, true)
                .apply()
        }
    }

    private fun decodeOrMigratePref(key: String, inMemoryFallback: String?): String? {
        val raw = prefs?.getString(key, null)?.takeIf { it.isNotBlank() } ?: return inMemoryFallback
        val bytes = try {
            java.util.Base64.getDecoder().decode(raw)
        } catch (_: Exception) {
            try {
                android.util.Base64.decode(raw, android.util.Base64.DEFAULT)
            } catch (_: Throwable) {
                raw.toByteArray(Charsets.UTF_8)
            }
        }
        val decrypted = LocalCrypto.decryptOrMigrate(bytes, AAD_VISITOR_DATA)
        if (decrypted != null) {
            // Upgrade plaintext to encrypted Base64 if needed
            // The stored value is Base64, so the ENC1/ENC2 magic header has to be checked on the
            // decoded bytes (checking the Base64 text never matched and re-encrypted on every read).
            val alreadyEncrypted = bytes.size >= 4 &&
                bytes[0] == 'E'.code.toByte() && bytes[1] == 'N'.code.toByte() &&
                bytes[2] == 'C'.code.toByte() &&
                (bytes[3] == '1'.code.toByte() || bytes[3] == '2'.code.toByte())
            if (!alreadyEncrypted) {
                try {
                    val enc = LocalCrypto.encrypt(decrypted, AAD_VISITOR_DATA)
                    val b64 = java.util.Base64.getEncoder().encodeToString(enc)
                    prefs?.edit()?.putString(key, b64)?.apply()
                } catch (_: Exception) {}
            }
            return decrypted
        }
        return inMemoryFallback
    }

    private fun saveEncryptedPref(key: String, token: String, setInMemory: (String) -> Unit) {
        val trimmed = token.trim()
        setInMemory(trimmed)
        try {
            val enc = LocalCrypto.encrypt(trimmed, AAD_VISITOR_DATA)
            val b64 = java.util.Base64.getEncoder().encodeToString(enc)
            prefs?.edit()?.putString(key, b64)?.apply()
        } catch (e: CryptoUnavailableException) {
            Log.w(TAG, e.javaClass.simpleName)
        } catch (e: Exception) {
            Log.w(TAG, e.javaClass.simpleName)
        }
    }

    fun getVisitorData(): String? =
        decodeOrMigratePref(KEY_VISITOR_DATA, inMemoryVisitorData)

    fun setVisitorData(token: String) {
        saveEncryptedPref(KEY_VISITOR_DATA, token) { inMemoryVisitorData = it }
    }

    fun clearVisitorData() {
        inMemoryVisitorData = null
        prefs?.edit()?.remove(KEY_VISITOR_DATA)?.apply()
    }

    fun getVisionOsVersion(): String =
        prefs?.getString(KEY_VISIONOS, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_VISIONOS_VERSION

    fun getAndroidVrVersion(): String =
        prefs?.getString(KEY_ANDROID_VR, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_ANDROID_VR_VERSION

    fun getRemixVersion(): String =
        prefs?.getString(KEY_REMIX, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_REMIX_VERSION

    fun getIosVersion(): String =
        prefs?.getString(KEY_IOS, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_IOS_VERSION

    fun setIosVersion(version: String) {
        prefs?.edit()?.putString(KEY_IOS, version.trim())?.apply()
    }

    fun setVisionOsVersion(version: String) {
        prefs?.edit()?.putString(KEY_VISIONOS, version.trim())?.apply()
    }

    fun getWebVersion(): String =
        prefs?.getString(KEY_WEB_VERSION, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_WEB_VERSION

    fun setWebVersion(version: String) {
        prefs?.edit()?.putString(KEY_WEB_VERSION, version.trim())?.apply()
    }

    fun isDevOptionsUnlocked(): Boolean = prefs?.getBoolean(KEY_DEV_UNLOCKED, false) ?: false

    fun setDevOptionsUnlocked(unlocked: Boolean) {
        prefs?.edit()?.putBoolean(KEY_DEV_UNLOCKED, unlocked)?.apply()
    }

    fun isForceFreshResolve(): Boolean = prefs?.getBoolean(KEY_FORCE_FRESH, false) ?: false

    fun setForceFreshResolve(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_FORCE_FRESH, enabled)?.apply()
    }

    fun isLiveHudEnabled(): Boolean = prefs?.getBoolean(KEY_LIVE_HUD, false) ?: false

    fun setLiveHudEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_LIVE_HUD, enabled)?.apply()
    }

    fun isDashAdaptiveEnabled(): Boolean = prefs?.getBoolean(KEY_DASH_ADAPTIVE, false) ?: false

    fun getThemeMode(): String = prefs?.getString(KEY_THEME_MODE, "SYSTEM") ?: "SYSTEM"

    fun setThemeMode(mode: String) {
        prefs?.edit()?.putString(KEY_THEME_MODE, mode)?.apply()
        _themeModeFlow.value = mode
    }

    fun isPauseHistoryEnabled(): Boolean = prefs?.getBoolean(KEY_PAUSE_HISTORY, false) ?: false
    fun setPauseHistoryEnabled(paused: Boolean) { prefs?.edit()?.putBoolean(KEY_PAUSE_HISTORY, paused)?.apply() }

    fun getDefaultAutoplay(): Boolean = prefs?.getBoolean(KEY_DEFAULT_AUTOPLAY, true) ?: true
    fun setDefaultAutoplay(enabled: Boolean) { prefs?.edit()?.putBoolean(KEY_DEFAULT_AUTOPLAY, enabled)?.apply() }

    fun getDefaultSpeed(): Float = prefs?.getFloat(KEY_DEFAULT_SPEED, 1.0f) ?: 1.0f
    fun setDefaultSpeed(speed: Float) { prefs?.edit()?.putFloat(KEY_DEFAULT_SPEED, speed.coerceIn(0.25f, 3.0f))?.apply() }

    fun getWifiQuality(): String = prefs?.getString(KEY_WIFI_QUALITY, "Auto") ?: "Auto"
    fun setWifiQuality(q: String) { prefs?.edit()?.putString(KEY_WIFI_QUALITY, q)?.apply() }

    fun getMobileQuality(): String = prefs?.getString(KEY_MOBILE_QUALITY, "720p") ?: "720p"
    fun setMobileQuality(q: String) { prefs?.edit()?.putString(KEY_MOBILE_QUALITY, q)?.apply() }

    fun isCaptionsDefaultEnabled(): Boolean = prefs?.getBoolean(KEY_CAPTIONS_DEFAULT, false) ?: false
    fun setCaptionsDefaultEnabled(enabled: Boolean) { prefs?.edit()?.putBoolean(KEY_CAPTIONS_DEFAULT, enabled)?.apply() }

    fun getDefaultCaptionLang(): String = prefs?.getString(KEY_CAPTION_LANG, "en") ?: "en"
    fun setDefaultCaptionLang(lang: String) { prefs?.edit()?.putString(KEY_CAPTION_LANG, lang.trim().ifBlank { "en" })?.apply() }

    fun isBackgroundPlayDefault(): Boolean = prefs?.getBoolean(KEY_BG_PLAY_DEFAULT, true) ?: true
    fun setBackgroundPlayDefault(enabled: Boolean) { prefs?.edit()?.putBoolean(KEY_BG_PLAY_DEFAULT, enabled)?.apply() }

    fun getSponsorBlockCategories(): Set<String> =
        prefs?.getStringSet(KEY_SB_CATEGORIES, setOf("sponsor", "selfpromo", "intro", "outro"))
            ?: setOf("sponsor", "selfpromo", "intro", "outro")

    fun setSponsorBlockCategories(cats: Set<String>) {
        prefs?.edit()?.putStringSet(KEY_SB_CATEGORIES, cats)?.apply()
    }

    fun isRydDefaultEnabled(): Boolean = prefs?.getBoolean(KEY_RYD_DEFAULT, true) ?: true
    fun setRydDefaultEnabled(enabled: Boolean) { prefs?.edit()?.putBoolean(KEY_RYD_DEFAULT, enabled)?.apply() }

    fun setDashAdaptiveEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_DASH_ADAPTIVE, enabled)?.apply()
    }

    fun getIosVisitorData(): String? =
        decodeOrMigratePref(KEY_IOS_VISITOR_DATA, inMemoryIosVisitorData)

    fun setIosVisitorData(token: String) {
        saveEncryptedPref(KEY_IOS_VISITOR_DATA, token) { inMemoryIosVisitorData = it }
    }

    fun clearIosVisitorData() {
        inMemoryIosVisitorData = null
        prefs?.edit()?.remove(KEY_IOS_VISITOR_DATA)?.apply()
    }

    fun getAndroidVrVisitorData(): String? =
        decodeOrMigratePref(KEY_ANDROID_VR_VISITOR_DATA, inMemoryVrVisitorData)

    fun setAndroidVrVisitorData(token: String) {
        saveEncryptedPref(KEY_ANDROID_VR_VISITOR_DATA, token) { inMemoryVrVisitorData = it }
    }

    fun clearAndroidVrVisitorData() {
        inMemoryVrVisitorData = null
        prefs?.edit()?.remove(KEY_ANDROID_VR_VISITOR_DATA)?.apply()
    }

    fun setVersions(
        visionOs: String,
        androidVr: String,
        remix: String
    ) {
        prefs?.edit()
            ?.putString(KEY_VISIONOS, visionOs.trim())
            ?.putString(KEY_ANDROID_VR, androidVr.trim())
            ?.putString(KEY_REMIX, remix.trim())
            ?.apply()
    }

    fun getLastConfigTs(): Long =
        prefs?.getLong(KEY_LAST_CONFIG_TS, 0L) ?: 0L

    fun setLastConfigTs(ts: Long) {
        prefs?.edit()?.putLong(KEY_LAST_CONFIG_TS, ts)?.apply()
    }

    fun resetVersionDefaults() {
        prefs?.edit()
            ?.putString(KEY_VISIONOS, DEFAULT_VISIONOS_VERSION)
            ?.putString(KEY_IOS, DEFAULT_IOS_VERSION)
            ?.putString(KEY_WEB_VERSION, DEFAULT_WEB_VERSION)
            ?.apply()
    }

    fun resetToDefaults() {
        val savedVisitor = getVisitorData()
        val savedVrVisitor = getAndroidVrVisitorData()
        val devUnlocked = isDevOptionsUnlocked()
        prefs?.edit()?.clear()?.apply()
        if (devUnlocked) setDevOptionsUnlocked(true)
        if (!savedVisitor.isNullOrBlank()) {
            setVisitorData(savedVisitor)
        }
        if (!savedVrVisitor.isNullOrBlank()) {
            setAndroidVrVisitorData(savedVrVisitor)
        }
        migrateIfNeeded()
    }

    fun resetDeviceIdentity() {
        clearVisitorData()
        clearAndroidVrVisitorData()
        clearIosVisitorData()
    }

    fun isLyricsLookupEnabled(): Boolean =
        prefs?.getBoolean(KEY_LYRICS_LOOKUP_ENABLED, true) ?: true

    fun setLyricsLookupEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_LYRICS_LOOKUP_ENABLED, enabled)?.apply()
    }

    fun isScreenPrivacyEnabled(): Boolean = _screenPrivacyFlow.value

    fun setScreenPrivacyEnabled(enabled: Boolean) {
        _screenPrivacyFlow.value = enabled
        prefs?.edit()?.putBoolean(KEY_SCREEN_PRIVACY, enabled)?.apply()
    }

    fun isSkipSilenceEnabled(): Boolean =
        prefs?.getBoolean(KEY_SKIP_SILENCE, false) ?: false

    fun setSkipSilenceEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_SKIP_SILENCE, enabled)?.apply()
    }

    fun isDataSaverEnabled(): Boolean =
        prefs?.getBoolean(KEY_DATA_SAVER, false) ?: false

    fun setDataSaverEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_DATA_SAVER, enabled)?.apply()
    }

    fun isExtremeDataSaverEnabled(): Boolean =
        prefs?.getBoolean(KEY_EXTREME_DATA_SAVER, false) ?: false

    fun setExtremeDataSaverEnabled(enabled: Boolean) {
        _extremeDataSaverFlow.value = enabled
        prefs?.edit()?.putBoolean(KEY_EXTREME_DATA_SAVER, enabled)?.apply()
    }

    fun getAllChannelSpeeds(): Map<String, Float> {
        val raw = prefs?.getString(KEY_CHANNEL_SPEEDS, null) ?: return emptyMap()
        return runCatching {
            val type = object : TypeToken<Map<String, Float>>() {}.type
            gson.fromJson<Map<String, Float>>(raw, type) ?: emptyMap()
        }.getOrDefault(emptyMap())
    }

    fun getChannelSpeed(channelKey: String): Float? {
        if (channelKey.isBlank()) return null
        return getAllChannelSpeeds()[channelKey]?.let { PlaybackPolicy.clampSpeed(it) }
    }

    fun setChannelSpeed(channelKey: String, speed: Float?) {
        if (channelKey.isBlank()) return
        val map = getAllChannelSpeeds().toMutableMap()
        if (speed == null) map.remove(channelKey) else map[channelKey] = PlaybackPolicy.clampSpeed(speed)
        prefs?.edit()?.putString(KEY_CHANNEL_SPEEDS, gson.toJson(map))?.apply()
    }

    fun saveQueue(items: List<VideoItem>) {
        val trimmed = PlaybackPolicy.trimQueueForPersistence(items)
        prefs?.edit()?.putString(KEY_SAVED_QUEUE, gson.toJson(trimmed))?.apply()
    }

    fun loadQueue(): List<VideoItem> {
        val raw = prefs?.getString(KEY_SAVED_QUEUE, null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<VideoItem>>() {}.type
            gson.fromJson<List<VideoItem>>(raw, type) ?: emptyList()
        }.getOrDefault(emptyList())
    }

    fun saveLastSession(video: VideoItem?, positionMs: Long, durationMs: Long) {
        if (video == null || !PlaybackPolicy.shouldRestoreSession(positionMs, durationMs)) return
        val json = gson.toJson(SavedSession(video, positionMs, durationMs))
        prefs?.edit()?.putString(KEY_LAST_SESSION, json)?.apply()
    }

    fun loadLastSession(): Pair<VideoItem, Long>? {
        val raw = prefs?.getString(KEY_LAST_SESSION, null) ?: return null
        return runCatching {
            val s = gson.fromJson(raw, SavedSession::class.java) ?: return null
            if (s.video.id.isBlank() || !PlaybackPolicy.shouldRestoreSession(s.positionMs, s.durationMs)) null
            else s.video to s.positionMs
        }.getOrNull()
    }

    fun clearLastSession() {
        prefs?.edit()?.remove(KEY_LAST_SESSION)?.apply()
    }

    fun isHideWatchedHome(): Boolean = prefs?.getBoolean(KEY_HIDE_WATCHED_HOME, false) ?: false
    fun setHideWatchedHome(hide: Boolean) { prefs?.edit()?.putBoolean(KEY_HIDE_WATCHED_HOME, hide)?.apply() }

    fun isShortsMuted(): Boolean = prefs?.getBoolean(KEY_SHORTS_MUTED, false) ?: false
    fun setShortsMuted(muted: Boolean) { prefs?.edit()?.putBoolean(KEY_SHORTS_MUTED, muted)?.apply() }

    fun isShortsAutoAdvance(): Boolean = prefs?.getBoolean(KEY_SHORTS_AUTO_ADVANCE, true) ?: true
    fun setShortsAutoAdvance(enabled: Boolean) { prefs?.edit()?.putBoolean(KEY_SHORTS_AUTO_ADVANCE, enabled)?.apply() }

    fun getSubCheckIntervalHours(): Int = prefs?.getInt(KEY_SUB_CHECK_HOURS, 0) ?: 0
    fun setSubCheckIntervalHours(hours: Int) { prefs?.edit()?.putInt(KEY_SUB_CHECK_HOURS, hours.coerceAtLeast(0))?.apply() }

    fun getNotifiedSubVideoIds(): Set<String> =
        prefs?.getStringSet(KEY_NOTIFIED_SUB_IDS, emptySet())?.toSet() ?: emptySet()

    fun markSubVideoIdsNotified(ids: Set<String>) {
        if (ids.isEmpty()) return
        val merged = (getNotifiedSubVideoIds() + ids).toList().takeLast(200).toSet()
        prefs?.edit()?.putStringSet(KEY_NOTIFIED_SUB_IDS, merged)?.apply()
    }

    fun isIncognitoEnabled(): Boolean = _incognitoFlow.value
    fun setIncognitoEnabled(enabled: Boolean) {
        _incognitoFlow.value = enabled
        prefs?.edit()?.putBoolean(KEY_INCOGNITO, enabled)?.apply()
    }

    fun isWifiOnlyDownloads(): Boolean = prefs?.getBoolean(KEY_WIFI_ONLY_DL, false) ?: false
    fun setWifiOnlyDownloads(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_WIFI_ONLY_DL, enabled)?.apply()
    }

    fun isDynamicColorEnabled(): Boolean = _dynamicColorFlow.value
    fun setDynamicColorEnabled(enabled: Boolean) {
        _dynamicColorFlow.value = enabled
        prefs?.edit()?.putBoolean(KEY_DYNAMIC_COLOR, enabled)?.apply()
    }

    fun getCaptionSizeSp(): Float =
        com.metube.player.player.CaptionStylePolicy.clampFontSizeSp(prefs?.getFloat(KEY_CAPTION_SIZE_SP, 16f) ?: 16f)
    fun setCaptionSizeSp(sp: Float) {
        prefs?.edit()?.putFloat(KEY_CAPTION_SIZE_SP, com.metube.player.player.CaptionStylePolicy.clampFontSizeSp(sp))?.apply()
    }

    fun getCaptionBgAlpha(): Float =
        com.metube.player.player.CaptionStylePolicy.clampBgAlpha(prefs?.getFloat(KEY_CAPTION_BG_ALPHA, 0.72f) ?: 0.72f)
    fun setCaptionBgAlpha(alpha: Float) {
        prefs?.edit()?.putFloat(KEY_CAPTION_BG_ALPHA, com.metube.player.player.CaptionStylePolicy.clampBgAlpha(alpha))?.apply()
    }

    fun getCaptionTextColorHex(): Int = prefs?.getInt(KEY_CAPTION_COLOR, android.graphics.Color.WHITE) ?: android.graphics.Color.WHITE
    fun setCaptionTextColorHex(argb: Int) {
        prefs?.edit()?.putInt(KEY_CAPTION_COLOR, argb)?.apply()
    }
}
