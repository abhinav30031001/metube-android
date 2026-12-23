package com.metube.player.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.FeedFilterPolicy
import com.metube.player.data.network.YouTubeVideoExtractor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate

enum class SubscriptionFeedFilter(val label: String) {
    ALL("All"),
    NEW("New only"),
    TODAY("Today"),
    VIDEOS("Videos"),
    SHORTS("Shorts"),
    LIVE("Live")
}

class SubscriptionsViewModel : ViewModel() {

    val subscriptions: StateFlow<List<ChannelItem>> = LibraryStore.subscriptions

    private val _selectedFilter = MutableStateFlow(SubscriptionFeedFilter.ALL)
    private val _selectedGroupId = MutableStateFlow<String?>(null)
    val selectedGroupId = _selectedGroupId.asStateFlow()

    fun selectGroup(groupId: String?) {
        _selectedGroupId.value = if (_selectedGroupId.value == groupId) null else groupId
        applyFilter()
    }
    val selectedFilter = _selectedFilter.asStateFlow()

    private val _allVideos = MutableStateFlow<List<VideoItem>>(emptyList())
    private val _uiState = MutableStateFlow<UiState<List<VideoItem>>>(UiState.Loading)
    val uiState = _uiState.asStateFlow()

    private val _channelsWithNew = MutableStateFlow<Set<String>>(emptySet())
    val channelsWithNew = _channelsWithNew.asStateFlow()

    private var generation = 0

    init {
        loadFeed(forceRefresh = false)
    }

    fun selectFilter(filter: SubscriptionFeedFilter) {
        _selectedFilter.value = filter
        applyFilter()
    }

    fun loadFeed(forceRefresh: Boolean = false) {
        val subs = LibraryStore.subscriptions.value
        if (subs.isEmpty()) {
            _allVideos.value = emptyList()
            _channelsWithNew.value = emptySet()
            _uiState.value = UiState.Empty("No subscriptions yet — subscribe to any channel to see its latest uploads here")
            return
        }
        if (!forceRefresh && _uiState.value is UiState.Content) return
        val gen = ++generation
        _uiState.value = UiState.Loading

        viewModelScope.launch {
            val videos = try {
                YouTubeVideoExtractor.fetchSubscriptionsFeed(subs, forceRefresh = forceRefresh)
            } catch (_: Throwable) {
                if (gen == generation) _uiState.value = UiState.Error("Could not load subscriptions feed")
                return@launch
            }
            if (gen != generation) return@launch
            val distinct = videos.distinctBy { it.id }
            _allVideos.value = distinct
            val watchedIds = LibraryStore.history.value.map { it.id }.toSet()
            val newCh = mutableSetOf<String>()
            for (ch in subs) {
                val latest = distinct.firstOrNull {
                    (ch.id.startsWith("UC") && it.channelId == ch.id) ||
                        it.channelName.equals(ch.name, ignoreCase = true)
                }
                if (latest != null && !watchedIds.contains(latest.id)) {
                    newCh.add(ch.id.ifBlank { ch.name })
                }
            }
            _channelsWithNew.value = newCh
            applyFilter()
        }
    }

    private fun applyFilter() {
        val activeGroup = _selectedGroupId.value?.let { gid ->
            LibraryStore.subscriptionGroups.value.firstOrNull { it.id == gid }
        }
        val list = if (activeGroup != null) {
            val keys = activeGroup.channelKeys.map { it.lowercase() }.toSet()
            _allVideos.value.filter { v ->
                v.channelId.lowercase() in keys || v.channelName.lowercase() in keys
            }
        } else {
            _allVideos.value
        }
        if (list.isEmpty()) {
            _uiState.value = UiState.Empty("No recent uploads found")
            return
        }
        val todayPrefix = runCatching { LocalDate.now().toString() }.getOrNull() ?: ""
        val filtered = when (_selectedFilter.value) {
            SubscriptionFeedFilter.ALL -> list
            SubscriptionFeedFilter.NEW -> FeedFilterPolicy.filterNewUploads(
                list,
                watchedIds = LibraryStore.history.value.map { it.id }.toSet()
            )
            SubscriptionFeedFilter.TODAY -> list.filter { v ->
                (todayPrefix.isNotBlank() && v.publishedText.startsWith(todayPrefix)) ||
                    v.publishedText.contains("hour", ignoreCase = true) ||
                    v.publishedText.contains("minute", ignoreCase = true) ||
                    v.publishedText.contains("just now", ignoreCase = true)
            }
            SubscriptionFeedFilter.VIDEOS -> list.filterNot { it.isShort || it.isLive }
            SubscriptionFeedFilter.SHORTS -> list.filter { it.isShort || (it.durationSeconds in 1..60) }
            SubscriptionFeedFilter.LIVE -> list.filter { it.isLive }
        }
        _uiState.value = if (filtered.isNotEmpty()) {
            UiState.Content(filtered)
        } else {
            UiState.Empty("No ${_selectedFilter.value.label.lowercase()} uploads found")
        }
    }
}
