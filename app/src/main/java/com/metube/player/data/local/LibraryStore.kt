package com.metube.player.data.local

import android.content.Context
import com.google.gson.Gson
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.model.WatchProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest

data class VideoPlaylist(
    val id: String,
    val name: String,
    val videos: List<VideoItem> = emptyList()
)

data class SubscriptionGroup(
    val id: String,
    val name: String,
    val channelKeys: List<String> = emptyList()
)

data class LibraryData(
    val watchLater: List<VideoItem>? = null,
    val subscriptions: List<ChannelItem>? = null,
    val history: List<VideoItem>? = null,
    val playlists: List<VideoPlaylist>? = null,
    val searchHistory: List<String>? = null,
    val watchProgress: List<WatchProgress>? = null,
    val likedVideos: List<VideoItem>? = null,
    val notInterestedVideoIds: List<String>? = null,
    val blockedChannelIds: List<String>? = null,
    val dislikedVideoIds: List<String>? = null,
    val channelNotifPrefs: Map<String, String>? = null,
    val historyTimestamps: Map<String, Long>? = null,
    val subscriptionGroups: List<SubscriptionGroup>? = null
)

data class BackupEnvelope(
    val app: String = "MeTube",
    val backupVersion: Int = 2,
    val exportedAt: Long = System.currentTimeMillis(),
    val library: LibraryData? = null,
    val checksumSha256: String? = null
)

enum class ImportMode { MERGE, REPLACE }

data class ImportResult(
    val watchLaterCount: Int,
    val subscriptionsCount: Int,
    val historyCount: Int,
    val mode: ImportMode
)

/**
 * Hardware-backed Keystore AES-256-GCM encrypted store for Watch Later, Subscriptions,
 * Watch History, Watch Progress, and local Guest-mode likes/dislikes/notification prefs.
 */
object LibraryStore {
    private const val FILE_NAME = "metube_library.json"
    private const val AAD_NAME = "metube_library"
    private const val MAX_HISTORY = 500
    private const val MAX_SEARCH_HISTORY = 50
    private const val MAX_WATCH_PROGRESS = 500
    private const val MAX_WATCH_LATER = 5_000
    private const val MAX_SUBSCRIPTIONS = 2_000
    private const val MAX_LIKED = 2_000
    private const val MAX_HIDDEN = 500

    private val gson = Gson()
    private val lock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var file: File? = null
    @Volatile private var pendingRecoveryFile: File? = null

    private val _watchLater = MutableStateFlow<List<VideoItem>>(emptyList())
    val watchLater = _watchLater.asStateFlow()

    private val _subscriptions = MutableStateFlow<List<ChannelItem>>(emptyList())
    val subscriptions = _subscriptions.asStateFlow()

    private val _history = MutableStateFlow<List<VideoItem>>(emptyList())
    val history = _history.asStateFlow()

    private val _playlists = MutableStateFlow<List<VideoPlaylist>>(emptyList())
    val playlists = _playlists.asStateFlow()

    private val _searchHistory = MutableStateFlow<List<String>>(emptyList())
    val searchHistory = _searchHistory.asStateFlow()

    private val _watchProgress = MutableStateFlow<Map<String, WatchProgress>>(emptyMap())
    val watchProgress = _watchProgress.asStateFlow()

    private val _likedVideos = MutableStateFlow<List<VideoItem>>(emptyList())
    val likedVideos = _likedVideos.asStateFlow()

    private val _dislikedIds = MutableStateFlow<Set<String>>(emptySet())
    val dislikedIds = _dislikedIds.asStateFlow()

    private val _notInterestedIds = MutableStateFlow<Set<String>>(emptySet())
    val notInterestedIds = _notInterestedIds.asStateFlow()

    private val _blockedChannels = MutableStateFlow<Set<String>>(emptySet())
    val blockedChannels = _blockedChannels.asStateFlow()

    private val _channelNotifPrefs = MutableStateFlow<Map<String, String>>(emptyMap())
    val channelNotifPrefs = _channelNotifPrefs.asStateFlow()

    private val _historyTimestamps = MutableStateFlow<Map<String, Long>>(emptyMap())
    val historyTimestamps = _historyTimestamps.asStateFlow()

    private val _subscriptionGroups = MutableStateFlow<List<SubscriptionGroup>>(emptyList())
    val subscriptionGroups = _subscriptionGroups.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (file != null) return
            val f = File(context.applicationContext.filesDir, FILE_NAME)
            var keystoreUnavailable = false
            if (f.exists()) {
                try {
                    val raw = SafeAtomicFile.readBytes(f)
                    when (val dec = LocalCrypto.decryptOrMigrateResult(raw, AAD_NAME)) {
                        is LocalCrypto.DecryptResult.Unavailable -> {
                            keystoreUnavailable = true
                        }
                        is LocalCrypto.DecryptResult.Failed -> {
                            runCatching { f.renameTo(File(f.parentFile, "${FILE_NAME}.corrupt.${System.currentTimeMillis()}")) }
                        }
                        is LocalCrypto.DecryptResult.Missing -> Unit
                        is LocalCrypto.DecryptResult.Ok -> {
                            val data = runCatching { gson.fromJson(dec.text, LibraryData::class.java) }.getOrNull()
                            if (data == null && dec.text.isNotBlank()) {
                                runCatching { f.renameTo(File(f.parentFile, "${FILE_NAME}.corrupt.${System.currentTimeMillis()}")) }
                            } else if (data != null) {
                            val hadPending = _watchLater.value.isNotEmpty() || _subscriptions.value.isNotEmpty() ||
                                _history.value.isNotEmpty() || _playlists.value.isNotEmpty() ||
                                _searchHistory.value.isNotEmpty() || _watchProgress.value.isNotEmpty() ||
                                _likedVideos.value.isNotEmpty() || _dislikedIds.value.isNotEmpty() ||
                                _notInterestedIds.value.isNotEmpty() || _blockedChannels.value.isNotEmpty() ||
                                _channelNotifPrefs.value.isNotEmpty()
                            _watchLater.value = (_watchLater.value + (data.watchLater ?: emptyList()).filterNotNull().map { clean(it) }).distinctBy { it.id }
                            _subscriptions.value = (_subscriptions.value + (data.subscriptions ?: emptyList()).filterNotNull().map { cleanChannel(it) }).distinctBy { if (it.id.startsWith("UC")) it.id else it.name.lowercase() }
                            _history.value = (_history.value + (data.history ?: emptyList()).filterNotNull().map { clean(it) }).distinctBy { it.id }.take(MAX_HISTORY)
                            _playlists.value = (_playlists.value + (data.playlists ?: emptyList()).filterNotNull().map { pl ->
                                pl.copy(
                                    id = sanitizeId(pl.id),
                                    name = sanitizeText(pl.name, 80).ifEmpty { "Playlist" },
                                    videos = (pl.videos as List<VideoItem>?).orEmpty().filterNotNull().map { clean(it) }
                                )
                            }).distinctBy { it.id }
                            _searchHistory.value = (_searchHistory.value + (data.searchHistory ?: emptyList()).filterNotNull().map { sanitizeText(it, 120) }.filter { it.isNotBlank() }).distinctBy { it.lowercase() }.take(MAX_SEARCH_HISTORY)
                            val loadedProgress = (data.watchProgress ?: emptyList()).filterNotNull()
                                .mapNotNull { cleanWatchProgress(it) }
                                .associateBy { it.videoId }
                            _watchProgress.value = loadedProgress + _watchProgress.value
                            _likedVideos.value = (_likedVideos.value + (data.likedVideos ?: emptyList()).filterNotNull().map { clean(it) }).distinctBy { it.id }.take(MAX_LIKED)
                            _dislikedIds.value = (_dislikedIds.value + (data.dislikedVideoIds ?: emptyList()).filterNotNull().map { sanitizeId(it) }.filter { it.isNotBlank() }).take(MAX_LIKED).toSet()
                            _notInterestedIds.value = (_notInterestedIds.value + (data.notInterestedVideoIds ?: emptyList()).filterNotNull().map { sanitizeId(it) }.filter { it.isNotBlank() }).take(MAX_HIDDEN).toSet()
                            _blockedChannels.value = (_blockedChannels.value + (data.blockedChannelIds ?: emptyList()).filterNotNull().map { sanitizeText(it, 128).lowercase() }.filter { it.isNotBlank() }).take(MAX_HIDDEN).toSet()
                            val loadedPrefs = (data.channelNotifPrefs ?: emptyMap()).entries
                                .mapNotNull { (k, v) ->
                                    val ck = sanitizeText(k, 128).lowercase()
                                    val cv = sanitizeText(v, 24).uppercase()
                                    if (ck.isNotBlank() && cv in setOf("ALL", "PERSONALIZED", "NONE")) ck to cv else null
                                }.toMap()
                            _channelNotifPrefs.value = loadedPrefs + _channelNotifPrefs.value
                            val loadedHistTs = (data.historyTimestamps ?: emptyMap()).entries
                                .mapNotNull { (k, v) -> sanitizeId(k).takeIf { it.isNotBlank() }?.let { it to v.coerceAtLeast(0L) } }
                                .toMap()
                            _historyTimestamps.value = loadedHistTs + _historyTimestamps.value
                            val loadedGroups = (data.subscriptionGroups ?: emptyList()).filterNotNull().map { g ->
                                g.copy(
                                    id = sanitizeId(g.id),
                                    name = sanitizeText(g.name, 40).ifEmpty { "Group" },
                                    channelKeys = (g.channelKeys as List<String>?).orEmpty().filterNotNull().distinct()
                                )
                            }
                            _subscriptionGroups.value = (_subscriptionGroups.value + loadedGroups).distinctBy { it.id }
                            if (hadPending) {
                                val snapshot = currentSnapshot()
                                ioScope.launch {
                                    synchronized(lock) {
                                        try {
                                            val encrypted = LocalCrypto.encrypt(gson.toJson(snapshot), AAD_NAME)
                                            SafeAtomicFile.writeBytes(f, encrypted)
                                        } catch (_: Throwable) {}
                                    }
                                }
                            }
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }
            if (!keystoreUnavailable) file = f else pendingRecoveryFile = f
        }
    }

    private fun currentSnapshot(): LibraryData = LibraryData(
        watchLater = _watchLater.value,
        subscriptions = _subscriptions.value,
        history = _history.value,
        playlists = _playlists.value,
        searchHistory = _searchHistory.value,
        watchProgress = _watchProgress.value.values.toList(),
        likedVideos = _likedVideos.value,
        notInterestedVideoIds = _notInterestedIds.value.toList(),
        blockedChannelIds = _blockedChannels.value.toList(),
        dislikedVideoIds = _dislikedIds.value.toList(),
        channelNotifPrefs = _channelNotifPrefs.value,
        historyTimestamps = _historyTimestamps.value,
        subscriptionGroups = _subscriptionGroups.value
    )

    private fun persist() {
        val f = file
        val pf = pendingRecoveryFile
        if (f == null && pf == null) return
        ioScope.launch {
            synchronized(lock) {
                try {
                    val target = file ?: run {
                        val recFile = pf ?: return@synchronized
                        if (recFile.exists()) {
                            val raw = SafeAtomicFile.readBytes(recFile)
                            when (val dec = LocalCrypto.decryptOrMigrateResult(raw, AAD_NAME)) {
                                is LocalCrypto.DecryptResult.Unavailable -> return@synchronized
                                is LocalCrypto.DecryptResult.Failed -> {
                                    runCatching { recFile.renameTo(File(recFile.parentFile, "${FILE_NAME}.corrupt.${System.currentTimeMillis()}")) }
                                }
                                is LocalCrypto.DecryptResult.Missing -> Unit
                                is LocalCrypto.DecryptResult.Ok -> {
                                    val data = runCatching { gson.fromJson(dec.text, LibraryData::class.java) }.getOrNull()
                                    if (data != null) {
                                        _watchLater.value = (_watchLater.value + (data.watchLater ?: emptyList()).filterNotNull().map { clean(it) }).distinctBy { it.id }
                                        _subscriptions.value = (_subscriptions.value + (data.subscriptions ?: emptyList()).filterNotNull().map { cleanChannel(it) }).distinctBy { if (it.id.startsWith("UC")) it.id else it.name.lowercase() }.take(MAX_SUBSCRIPTIONS)
                                        _history.value = (_history.value + (data.history ?: emptyList()).filterNotNull().map { clean(it) }).distinctBy { it.id }.take(MAX_HISTORY)
                                        _playlists.value = (_playlists.value + (data.playlists ?: emptyList()).filterNotNull().map { pl ->
                                            pl.copy(
                                                id = sanitizeId(pl.id),
                                                name = sanitizeText(pl.name, 80).ifEmpty { "Playlist" },
                                                videos = (pl.videos as List<VideoItem>?).orEmpty().filterNotNull().map { clean(it) }
                                            )
                                        }).distinctBy { it.id }
                                        _searchHistory.value = (_searchHistory.value + (data.searchHistory ?: emptyList()).filterNotNull().map { sanitizeText(it, 120) }.filter { it.isNotBlank() }).distinctBy { it.lowercase() }.take(MAX_SEARCH_HISTORY)
                                        val loadedProgress = (data.watchProgress ?: emptyList()).filterNotNull()
                                            .mapNotNull { cleanWatchProgress(it) }
                                            .associateBy { it.videoId }
                                        _watchProgress.value = loadedProgress + _watchProgress.value
                                        _likedVideos.value = (_likedVideos.value + (data.likedVideos ?: emptyList()).filterNotNull().map { clean(it) }).distinctBy { it.id }.take(MAX_LIKED)
                                        _dislikedIds.value = (_dislikedIds.value + (data.dislikedVideoIds ?: emptyList()).filterNotNull().map { sanitizeId(it) }.filter { it.isNotBlank() }).take(MAX_LIKED).toSet()
                                        _notInterestedIds.value = (_notInterestedIds.value + (data.notInterestedVideoIds ?: emptyList()).filterNotNull().map { sanitizeId(it) }.filter { it.isNotBlank() }).take(MAX_HIDDEN).toSet()
                                        _blockedChannels.value = (_blockedChannels.value + (data.blockedChannelIds ?: emptyList()).filterNotNull().map { sanitizeText(it, 128).lowercase() }.filter { it.isNotBlank() }).take(MAX_HIDDEN).toSet()
                                        val loadedPrefs = (data.channelNotifPrefs ?: emptyMap()).entries
                                            .mapNotNull { (k, v) ->
                                                val ck = sanitizeText(k, 128).lowercase()
                                                val cv = sanitizeText(v, 24).uppercase()
                                                if (ck.isNotBlank() && cv in setOf("ALL", "PERSONALIZED", "NONE")) ck to cv else null
                                            }.toMap()
                                        _channelNotifPrefs.value = loadedPrefs + _channelNotifPrefs.value
                                        val loadedHistTs = (data.historyTimestamps ?: emptyMap()).entries
                                            .mapNotNull { (k, v) -> sanitizeId(k).takeIf { it.isNotBlank() }?.let { it to v.coerceAtLeast(0L) } }
                                            .toMap()
                                        _historyTimestamps.value = loadedHistTs + _historyTimestamps.value
                                        val loadedGroups = (data.subscriptionGroups ?: emptyList()).filterNotNull().map { g ->
                                            g.copy(
                                                id = sanitizeId(g.id),
                                                name = sanitizeText(g.name, 40).ifEmpty { "Group" },
                                                channelKeys = (g.channelKeys as List<String>?).orEmpty().filterNotNull().distinct()
                                            )
                                        }
                                        _subscriptionGroups.value = (_subscriptionGroups.value + loadedGroups).distinctBy { it.id }.take(24)
                                    } else if (dec.text.isNotBlank()) {
                                        runCatching { recFile.renameTo(File(recFile.parentFile, "${FILE_NAME}.corrupt.${System.currentTimeMillis()}")) }
                                    }
                                }
                            }
                        }
                        file = recFile
                        pendingRecoveryFile = null
                        recFile
                    }
                    val snapshot = currentSnapshot()
                    val encrypted = LocalCrypto.encrypt(gson.toJson(snapshot), AAD_NAME)
                    SafeAtomicFile.writeBytes(target, encrypted)
                } catch (_: Throwable) {}
            }
        }
    }

    fun isInWatchLater(videoId: String): Boolean = _watchLater.value.any { it.id == videoId }

    fun toggleWatchLater(video: VideoItem): Boolean {
        val added: Boolean
        synchronized(lock) {
            val list = _watchLater.value
            if (list.any { it.id == video.id }) {
                _watchLater.value = list.filter { it.id != video.id }
                added = false
            } else {
                _watchLater.value = (listOf(clean(video)) + list).take(MAX_WATCH_LATER)
                added = true
            }
        }
        persist()
        return added
    }

    fun isLiked(videoId: String): Boolean = _likedVideos.value.any { it.id == videoId }

    fun isDisliked(videoId: String): Boolean = _dislikedIds.value.contains(videoId)

    fun toggleLike(video: VideoItem): Boolean {
        val liked: Boolean
        synchronized(lock) {
            val list = _likedVideos.value
            if (list.any { it.id == video.id }) {
                _likedVideos.value = list.filter { it.id != video.id }
                liked = false
            } else {
                _likedVideos.value = (listOf(clean(video)) + list).take(MAX_LIKED)
                _dislikedIds.value = _dislikedIds.value - video.id
                liked = true
            }
        }
        persist()
        return liked
    }

    fun toggleDislike(videoId: String): Boolean {
        val id = sanitizeId(videoId)
        val disliked: Boolean
        synchronized(lock) {
            if (_dislikedIds.value.contains(id)) {
                _dislikedIds.value = _dislikedIds.value - id
                disliked = false
            } else {
                _dislikedIds.value = (_dislikedIds.value + id).toList().takeLast(MAX_LIKED).toSet()
                _likedVideos.value = _likedVideos.value.filterNot { it.id == id }
                disliked = true
            }
        }
        persist()
        return disliked
    }

    fun getNotifPref(channelKey: String): String =
        _channelNotifPrefs.value[channelKey.trim().lowercase()] ?: "PERSONALIZED"

    fun setNotifPref(channelKey: String, level: String) {
        val key = sanitizeText(channelKey, 128).lowercase()
        val norm = level.uppercase().takeIf { it in setOf("ALL", "PERSONALIZED", "NONE") } ?: "PERSONALIZED"
        if (key.isBlank()) return
        _channelNotifPrefs.value = _channelNotifPrefs.value + (key to norm)
        persist()
    }

    fun isSubscribed(channelIdOrName: String): Boolean {
        val key = channelIdOrName.trim()
        if (key.isBlank()) return false
        return _subscriptions.value.any {
            (key.startsWith("UC") && it.id == key) ||
                it.id == key ||
                it.name.equals(key, ignoreCase = true)
        }
    }

    fun isSubscribedChannel(channel: ChannelItem): Boolean {
        return _subscriptions.value.any {
            (channel.id.startsWith("UC") && it.id == channel.id) ||
                (channel.id.isNotBlank() && it.id == channel.id) ||
                (!channel.id.startsWith("UC") && it.name.equals(channel.name, ignoreCase = true))
        }
    }

    fun toggleSubscription(channel: ChannelItem): Boolean {
        val list = _subscriptions.value
        val matches: (ChannelItem) -> Boolean = { existing ->
            if (channel.id.startsWith("UC")) {
                existing.id == channel.id ||
                    (!existing.id.startsWith("UC") && existing.name.equals(channel.name, ignoreCase = true))
            } else {
                existing.id == channel.id || existing.name.equals(channel.name, ignoreCase = true)
            }
        }
        val sub: Boolean
        if (list.any(matches)) {
            _subscriptions.value = list.filterNot(matches)
            sub = false
        } else {
            _subscriptions.value = (listOf(cleanChannel(channel)) + list).take(MAX_SUBSCRIPTIONS)
            sub = true
        }
        persist()
        return sub
    }

    fun migrateSubscriptionChannel(resolved: ChannelItem) {
        if (!resolved.id.startsWith("UC")) return
        val list = _subscriptions.value
        val hasLegacy = list.any { !it.id.startsWith("UC") && it.name.equals(resolved.name, ignoreCase = true) }
        val hasExact = list.any { it.id == resolved.id }
        if (!hasLegacy && !hasExact) return
        val cleaned = cleanChannel(resolved)
        _subscriptions.value = list.map { existing ->
            if (existing.id == resolved.id || (!existing.id.startsWith("UC") && existing.name.equals(resolved.name, ignoreCase = true))) {
                cleaned
            } else {
                existing
            }
        }.distinctBy { if (it.id.startsWith("UC")) it.id else it.name.lowercase() }
        persist()
    }

    fun addToHistory(video: VideoItem) {
        if (try { ExtractorPrefs.isPauseHistoryEnabled() || ExtractorPrefs.isIncognitoEnabled() } catch (_: Throwable) { false }) return
        LocalTasteProfileStore.recordWatchEvent(video)
        val list = _history.value
        val cleaned = clean(video)
        _historyTimestamps.value = _historyTimestamps.value + (cleaned.id to System.currentTimeMillis())
        if (list.firstOrNull()?.id == cleaned.id) {
            persist()
            return
        }
        _history.value = (listOf(cleaned) + list.filter { it.id != cleaned.id }).take(MAX_HISTORY)
        persist()
    }

    fun removeFromHistory(videoId: String) {
        _history.value = _history.value.filterNot { it.id == videoId }
        _historyTimestamps.value = _historyTimestamps.value - videoId
        persist()
    }

    fun clearHistory() {
        LocalTasteProfileStore.clearAll()
        _history.value = emptyList()
        _historyTimestamps.value = emptyMap()
        persist()
    }

    fun addSearchQuery(query: String) {
        if (try { ExtractorPrefs.isIncognitoEnabled() } catch (_: Throwable) { false }) return
        val cleanQ = sanitizeText(query, 120)
        if (cleanQ.isBlank()) return
        val updated = (listOf(cleanQ) + _searchHistory.value.filterNot { it.equals(cleanQ, ignoreCase = true) })
            .take(MAX_SEARCH_HISTORY)
        _searchHistory.value = updated
        persist()
    }

    fun removeSearchQuery(query: String) {
        _searchHistory.value = _searchHistory.value.filterNot { it.equals(query, ignoreCase = true) }
        persist()
    }

    fun saveWatchProgress(videoId: String, positionMs: Long, durationMs: Long) {
        if (try { ExtractorPrefs.isIncognitoEnabled() } catch (_: Throwable) { false }) return
        val id = sanitizeId(videoId)
        if (durationMs <= 0L) return
        val wp = WatchProgress(id, positionMs.coerceIn(0L, durationMs), durationMs, System.currentTimeMillis())
        synchronized(lock) {
            val updated = (_watchProgress.value + (id to wp))
                .entries.sortedByDescending { it.value.updatedAt }
                .take(MAX_WATCH_PROGRESS)
                .associate { it.key to it.value }
            _watchProgress.value = updated
        }
        persist()
    }

    fun getWatchProgress(videoId: String): WatchProgress? = _watchProgress.value[sanitizeId(videoId)]

    fun markNotInterested(videoId: String) {
        val id = sanitizeId(videoId)
        if (id.isBlank()) return
        _notInterestedIds.value = (_notInterestedIds.value + id).toList().takeLast(MAX_HIDDEN).toSet()
        persist()
    }

    fun blockChannel(channelIdOrName: String) {
        val key = sanitizeText(channelIdOrName, 128).lowercase()
        if (key.isBlank()) return
        _blockedChannels.value = (_blockedChannels.value + key).toList().takeLast(MAX_HIDDEN).toSet()
        persist()
    }

    fun isVideoHidden(video: VideoItem): Boolean {
        if (_notInterestedIds.value.contains(video.id)) return true
        val cid = video.channelId.trim().lowercase()
        val cname = video.channelName.trim().lowercase()
        return (cid.isNotBlank() && _blockedChannels.value.contains(cid)) ||
            (cname.isNotBlank() && _blockedChannels.value.contains(cname))
    }

    fun clearSearchHistory() {
        _searchHistory.value = emptyList()
        persist()
    }

    fun exportBackupJson(): String {
        val snapshot = currentSnapshot()
        val rawJson = gson.toJson(snapshot)
        val envelope = BackupEnvelope(
            app = "MeTube",
            backupVersion = 2,
            exportedAt = System.currentTimeMillis(),
            library = snapshot,
            checksumSha256 = calculateSha256(rawJson)
        )
        return gson.toJson(envelope)
    }

    fun importBackupJson(jsonString: String, mode: ImportMode = ImportMode.MERGE): ImportResult? {
        if (jsonString.length > 15 * 1024 * 1024) return null
        return try {
            val envelope = gson.fromJson(jsonString, BackupEnvelope::class.java)
            val data = envelope?.library ?: gson.fromJson(jsonString, LibraryData::class.java) ?: return null
            if (!envelope?.checksumSha256.isNullOrBlank()) {
                val rawLibJson = runCatching {
                    com.google.gson.JsonParser.parseString(jsonString).asJsonObject.get("library")?.toString()
                }.getOrNull()
                val matchRaw = rawLibJson != null && calculateSha256(rawLibJson) == envelope?.checksumSha256
                val matchReserialized = calculateSha256(gson.toJson(data)) == envelope?.checksumSha256
                if (!matchRaw && !matchReserialized) {
                    android.util.Log.w("LibraryStore", "Backup SHA-256 digest mismatch — rejecting tampered backup")
                    return null
                }
            }

            val impLater = (data.watchLater ?: emptyList()).filterNotNull().map { clean(it) }.take(MAX_WATCH_LATER)
            val impSubs = (data.subscriptions ?: emptyList()).filterNotNull().map { cleanChannel(it) }.take(MAX_SUBSCRIPTIONS)
            val impHist = (data.history ?: emptyList()).filterNotNull().map { clean(it) }.take(MAX_HISTORY)
            val impPlaylists = (data.playlists ?: emptyList()).filterNotNull().map { pl ->
                pl.copy(
                    id = sanitizeId(pl.id),
                    name = sanitizeText(pl.name, 80).ifEmpty { "Playlist" },
                    videos = (pl.videos as List<VideoItem>?).orEmpty().filterNotNull().map { clean(it) }
                )
            }
            val impSearch = (data.searchHistory ?: emptyList()).filterNotNull()
                .map { sanitizeText(it, 120) }.filter { it.isNotBlank() }.take(MAX_SEARCH_HISTORY)
            val impProg = (data.watchProgress ?: emptyList()).filterNotNull()
                .mapNotNull { cleanWatchProgress(it) }.associateBy { it.videoId }
            val impLiked = (data.likedVideos ?: emptyList()).filterNotNull().map { clean(it) }.take(MAX_LIKED)
            val impDisliked = (data.dislikedVideoIds ?: emptyList()).filterNotNull().map { sanitizeId(it) }.filter { it.isNotBlank() }.take(MAX_LIKED).toSet()
            val impNotInterested = (data.notInterestedVideoIds ?: emptyList()).filterNotNull().map { sanitizeId(it) }.filter { it.isNotBlank() }.take(MAX_HIDDEN).toSet()
            val impBlocked = (data.blockedChannelIds ?: emptyList()).filterNotNull().map { sanitizeText(it, 128).lowercase() }.filter { it.isNotBlank() }.take(MAX_HIDDEN).toSet()
            val impHistTs = (data.historyTimestamps ?: emptyMap()).entries.mapNotNull { (k, v) -> sanitizeId(k).takeIf { it.isNotBlank() }?.let { it to v.coerceAtLeast(0L) } }.toMap()
            val impNotif = (data.channelNotifPrefs ?: emptyMap()).entries.mapNotNull { (k, v) ->
                val ck = sanitizeText(k, 128).lowercase()
                val cv = sanitizeText(v, 24).uppercase()
                if (ck.isNotBlank() && cv in setOf("ALL", "PERSONALIZED", "NONE")) ck to cv else null
            }.toMap()
            val impGroups = (data.subscriptionGroups ?: emptyList()).filterNotNull().map { g ->
                g.copy(
                    id = sanitizeId(g.id),
                    name = sanitizeText(g.name, 40).ifEmpty { "Group" },
                    channelKeys = (g.channelKeys as List<String>?).orEmpty().filterNotNull().distinct()
                )
            }.take(24)

            synchronized(lock) {
                if (mode == ImportMode.REPLACE) {
                    _watchLater.value = impLater
                    _subscriptions.value = impSubs
                    _history.value = impHist
                    _playlists.value = impPlaylists
                    _searchHistory.value = impSearch
                    _watchProgress.value = impProg
                    _likedVideos.value = impLiked
                    _dislikedIds.value = impDisliked
                    _notInterestedIds.value = impNotInterested
                    _blockedChannels.value = impBlocked
                    _channelNotifPrefs.value = impNotif
                    _historyTimestamps.value = impHistTs
                    _subscriptionGroups.value = impGroups
                } else {
                    _watchLater.value = (impLater + _watchLater.value).distinctBy { it.id }.take(MAX_WATCH_LATER)
                    _subscriptions.value = (impSubs + _subscriptions.value).distinctBy { if (it.id.startsWith("UC")) it.id else it.name.lowercase() }.take(MAX_SUBSCRIPTIONS)
                    _history.value = (impHist + _history.value).distinctBy { it.id }.take(MAX_HISTORY)
                    _playlists.value = (_playlists.value + impPlaylists).distinctBy { it.id }
                    _searchHistory.value = (impSearch + _searchHistory.value).distinctBy { it.lowercase() }.take(MAX_SEARCH_HISTORY)
                    _watchProgress.value = impProg + _watchProgress.value
                    _likedVideos.value = (impLiked + _likedVideos.value).distinctBy { it.id }.take(MAX_LIKED)
                    _dislikedIds.value = (_dislikedIds.value + impDisliked).take(MAX_LIKED).toSet()
                    _notInterestedIds.value = (_notInterestedIds.value + impNotInterested).take(MAX_HIDDEN).toSet()
                    _blockedChannels.value = (_blockedChannels.value + impBlocked).take(MAX_HIDDEN).toSet()
                    _channelNotifPrefs.value = impNotif + _channelNotifPrefs.value
                    _historyTimestamps.value = impHistTs + _historyTimestamps.value
                    _subscriptionGroups.value = (_subscriptionGroups.value + impGroups).distinctBy { it.id }.take(24)
                }
            }
            persist()
            ImportResult(_watchLater.value.size, _subscriptions.value.size, _history.value.size, mode)
        } catch (_: Throwable) {
            null
        }
    }

    fun calculateSha256(input: String): String {
        return try {
            val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            bytes.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }

    private fun sanitizeText(input: String?, maxLen: Int): String {
        if (input.isNullOrBlank()) return ""
        val stripped = input.replace(Regex("[\\u0000-\\u001F\\u007F\\u202A-\\u202E\\u2066-\\u2069]"), "").trim()
        return if (stripped.length > maxLen) stripped.substring(0, maxLen) else stripped
    }

    private fun sanitizeId(id: String?): String {
        if (id.isNullOrBlank()) return "id_" + System.currentTimeMillis()
        return id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64)
            .ifEmpty { "id_" + System.currentTimeMillis() }
    }

    private fun sanitizeThumb(url: String?): String {
        if (url.isNullOrBlank()) return ""
        val t = url.trim()
        if (!t.startsWith("https://", ignoreCase = true)) return ""
        if (t.contains(" ") || t.contains("<") || t.contains(">") || t.contains("\"")) return ""
        val host = t.substringAfter("https://").substringBefore('/').substringBefore(':').lowercase()
        if (host == "localhost" || host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.")) return ""
        return t
    }

    @Suppress("USELESS_ELVIS")
    fun clean(v: VideoItem) = VideoItem(
        id = sanitizeId(v.id),
        title = sanitizeText(v.title, 256).ifEmpty { "Untitled Video" },
        channelName = sanitizeText(v.channelName, 128).ifEmpty { "YouTube" },
        channelId = if (v.channelId.isNullOrBlank()) "" else sanitizeId(v.channelId),
        durationSeconds = v.durationSeconds.coerceIn(0, 86400),
        durationText = sanitizeText(v.durationText, 24),
        viewCountText = sanitizeText(v.viewCountText, 48),
        publishedText = sanitizeText(v.publishedText, 48),
        thumbnailUrl = sanitizeThumb(v.thumbnailUrl),
        isLive = v.isLive,
        isDownloaded = false,
        localFilePath = null,
        qualityLabel = sanitizeText(v.qualityLabel, 32).ifEmpty { "Auto" },
        loudnessDb = v.loudnessDb?.takeIf { it in -60f..15f },
        channelThumbnailUrl = sanitizeThumb((v.channelThumbnailUrl as String?)),
        isShort = v.isShort,
        badges = ((v.badges as List<String>?) ?: emptyList()).filterNotNull().map { sanitizeText(it, 24) }.filter { it.isNotBlank() }.take(4),
        descriptionSnippet = sanitizeText((v.descriptionSnippet as String?), 240),
        isUpcoming = v.isUpcoming
    )

    @Suppress("USELESS_ELVIS")
    fun cleanChannel(c: ChannelItem) = ChannelItem(
        id = sanitizeId(c.id),
        name = sanitizeText(c.name, 128).ifEmpty { "Channel" },
        thumbnailUrl = sanitizeThumb((c.thumbnailUrl as String?)),
        handle = sanitizeText((c.handle as String?), 64),
        subscriberCountText = sanitizeText((c.subscriberCountText as String?), 48),
        videoCountText = sanitizeText((c.videoCountText as String?), 48),
        bannerUrl = sanitizeThumb((c.bannerUrl as String?)),
        description = sanitizeText((c.description as String?), 1000),
        verified = c.verified
    )

    @Suppress("USELESS_ELVIS")
    private fun cleanWatchProgress(wp: WatchProgress): WatchProgress? {
        val vid = (wp.videoId as String?)?.takeIf { it.isNotBlank() } ?: return null
        if (wp.durationMs <= 0L) return null
        return WatchProgress(
            videoId = sanitizeId(vid),
            positionMs = wp.positionMs.coerceIn(0L, wp.durationMs),
            durationMs = wp.durationMs,
            updatedAt = wp.updatedAt.coerceAtLeast(0L)
        )
    }

    fun createPlaylist(name: String): String? {
        val trimmed = name.trim().take(80)
        if (trimmed.isEmpty()) return null
        val id = "pl_${System.currentTimeMillis()}"
        _playlists.value = _playlists.value + VideoPlaylist(id, trimmed, emptyList())
        persist()
        return id
    }

    fun addToPlaylist(playlistId: String, video: VideoItem): Boolean {
        val cleaned = clean(video)
        synchronized(lock) {
            val target = _playlists.value.find { it.id == playlistId } ?: return false
            if (target.videos.any { it.id == cleaned.id }) return false
            _playlists.value = _playlists.value.map {
                if (it.id == playlistId) it.copy(videos = it.videos + cleaned) else it
            }
        }
        persist()
        return true
    }

    fun removeFromPlaylist(playlistId: String, videoId: String) {
        _playlists.value = _playlists.value.map {
            if (it.id == playlistId) it.copy(videos = it.videos.filterNot { v -> v.id == videoId }) else it
        }
        persist()
    }

    fun deletePlaylist(playlistId: String) {
        _playlists.value = _playlists.value.filterNot { it.id == playlistId }
        persist()
    }

    fun renamePlaylist(playlistId: String, newName: String): Boolean {
        val trimmed = sanitizeText(newName, 80)
        if (trimmed.isBlank()) return false
        _playlists.value = _playlists.value.map {
            if (it.id == playlistId) it.copy(name = trimmed) else it
        }
        persist()
        return true
    }

    fun movePlaylistVideo(playlistId: String, fromIndex: Int, toIndex: Int) {
        _playlists.value = _playlists.value.map { pl ->
            if (pl.id != playlistId) return@map pl
            val list = pl.videos.toMutableList()
            if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) return@map pl
            val item = list.removeAt(fromIndex)
            list.add(toIndex, item)
            pl.copy(videos = list)
        }
        persist()
    }

    fun importSubscriptions(channels: List<ChannelItem>): Int {
        if (channels.isEmpty()) return 0
        val existingIds = _subscriptions.value.map { it.id.ifBlank { it.name.lowercase() } }.toSet()
        val toAdd = channels
            .filter { it.id.isNotBlank() || it.name.isNotBlank() }
            .map { ch ->
                ChannelItem(
                    id = sanitizeId(ch.id),
                    name = sanitizeText(ch.name, 80).ifBlank { ch.id },
                    thumbnailUrl = sanitizeThumb(ch.thumbnailUrl)
                )
            }
            .filter { (it.id.ifBlank { it.name.lowercase() }) !in existingIds }
        if (toAdd.isEmpty()) return 0
        _subscriptions.value = (_subscriptions.value + toAdd)
            .distinctBy { if (it.id.startsWith("UC")) it.id else it.name.lowercase() }
            .take(MAX_SUBSCRIPTIONS)
        persist()
        return toAdd.size
    }

    fun importExternalPlaylist(name: String, videos: List<VideoItem>): String? {
        val trimmed = sanitizeText(name, 80).ifBlank { "Imported Playlist" }
        val cleaned = videos.map { clean(it) }.distinctBy { it.id }
        val id = "pl_${System.currentTimeMillis()}"
        _playlists.value = _playlists.value + VideoPlaylist(id, trimmed, cleaned)
        persist()
        return id
    }

    private data class EncryptedBackupEnvelope(
        val v: Int = 1,
        val enc: String = "",
        val salt: String = "",
        val iv: String = "",
        val data: String = ""
    )

    fun isEncryptedBackup(raw: String): Boolean {
        return try {
            val env = gson.fromJson(raw.trim(), EncryptedBackupEnvelope::class.java)
            env != null && env.enc == "AES-GCM-PBKDF2" && env.data.isNotBlank() && env.salt.isNotBlank() && env.iv.isNotBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun exportEncryptedBackup(passphrase: String): String {
        val plain = exportBackupJson().toByteArray(Charsets.UTF_8)
        val rng = java.security.SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val keySpec = javax.crypto.spec.PBEKeySpec(passphrase.toCharArray(), salt, 600_000, 256)
        var keyBytes: ByteArray? = null
        try {
            val skf = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            keyBytes = skf.generateSecret(keySpec).encoded
            val secretKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, secretKey, javax.crypto.spec.GCMParameterSpec(128, iv))
            val ct = cipher.doFinal(plain)
            val b64 = java.util.Base64.getEncoder()
            return gson.toJson(
                EncryptedBackupEnvelope(
                    v = 2,
                    enc = "AES-GCM-PBKDF2",
                    salt = b64.encodeToString(salt),
                    iv = b64.encodeToString(iv),
                    data = b64.encodeToString(ct)
                )
            )
        } finally {
            keySpec.clearPassword()
            keyBytes?.fill(0)
        }
    }

    fun importEncryptedBackup(payload: String, passphrase: String, mode: ImportMode): ImportResult? {
        if (payload.length > 22 * 1024 * 1024) return null
        return try {
            val env = gson.fromJson(payload.trim(), EncryptedBackupEnvelope::class.java) ?: return null
            if (env.enc != "AES-GCM-PBKDF2") return null
            val b64 = java.util.Base64.getDecoder()
            val salt = b64.decode(env.salt)
            val iv = b64.decode(env.iv)
            if (salt.size != 16 || iv.size != 12) return null
            val ct = b64.decode(env.data)
            if (ct.isEmpty() || ct.size > 16 * 1024 * 1024) return null
            val iterations = if (env.v >= 2) 600_000 else 100_000
            val keySpec = javax.crypto.spec.PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
            var keyBytes: ByteArray? = null
            try {
                val skf = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                keyBytes = skf.generateSecret(keySpec).encoded
                val secretKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
                val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secretKey, javax.crypto.spec.GCMParameterSpec(128, iv))
                val plain = String(cipher.doFinal(ct), Charsets.UTF_8)
                importBackupJson(plain, mode)
            } finally {
                keySpec.clearPassword()
                keyBytes?.fill(0)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun createSubscriptionGroup(name: String): SubscriptionGroup {
        val cleanName = sanitizeText(name, 40).ifEmpty { "Group" }
        val group = SubscriptionGroup(
            id = "grp_${System.currentTimeMillis()}",
            name = cleanName,
            channelKeys = emptyList()
        )
        _subscriptionGroups.value = (_subscriptionGroups.value + group).take(24)
        persist()
        return group
    }

    fun deleteSubscriptionGroup(groupId: String) {
        _subscriptionGroups.value = _subscriptionGroups.value.filterNot { it.id == groupId }
        persist()
    }

    fun toggleChannelInGroup(groupId: String, channelKey: String) {
        val norm = channelKey.trim().lowercase()
        if (norm.isBlank()) return
        _subscriptionGroups.value = _subscriptionGroups.value.map { g ->
            if (g.id != groupId) g
            else {
                val exists = g.channelKeys.any { it.equals(norm, ignoreCase = true) }
                val nextKeys = if (exists) g.channelKeys.filterNot { it.equals(norm, ignoreCase = true) }
                else (g.channelKeys + norm).distinct()
                g.copy(channelKeys = nextKeys)
            }
        }
        persist()
    }
}
