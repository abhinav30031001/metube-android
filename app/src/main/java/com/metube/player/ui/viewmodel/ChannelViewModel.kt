package com.metube.player.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.ChannelAboutInfo
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.ChannelPageResult
import com.metube.player.data.model.ChannelTab
import com.metube.player.data.model.CommunityPost
import com.metube.player.data.model.FeedChip
import com.metube.player.data.model.PlaylistItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.YouTubeVideoExtractor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ChannelViewModel : ViewModel() {

    private val _channel = MutableStateFlow<ChannelItem?>(null)
    val channel = _channel.asStateFlow()

    private val _tabs = MutableStateFlow<List<ChannelTab>>(emptyList())
    val tabs = _tabs.asStateFlow()

    private val _selectedTabIndex = MutableStateFlow(0)
    val selectedTabIndex = _selectedTabIndex.asStateFlow()

    private val _sortChips = MutableStateFlow<List<FeedChip>>(emptyList())
    val sortChips = _sortChips.asStateFlow()

    private val _selectedSortLabel = MutableStateFlow("Latest")
    val selectedSortLabel = _selectedSortLabel.asStateFlow()

    private val _uiState = MutableStateFlow<UiState<ChannelPageResult>>(UiState.Loading)
    val uiState = _uiState.asStateFlow()

    private val _videos = MutableStateFlow<List<VideoItem>>(emptyList())
    val videos = _videos.asStateFlow()

    private val _shorts = MutableStateFlow<List<VideoItem>>(emptyList())
    val shorts = _shorts.asStateFlow()

    private val _playlists = MutableStateFlow<List<PlaylistItem>>(emptyList())
    val playlists = _playlists.asStateFlow()

    private val _communityPosts = MutableStateFlow<List<CommunityPost>>(emptyList())
    val communityPosts = _communityPosts.asStateFlow()

    private val _about = MutableStateFlow(ChannelAboutInfo())
    val about = _about.asStateFlow()

    private val _nextContinuation = MutableStateFlow<String?>(null)
    val nextContinuation = _nextContinuation.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore = _isLoadingMore.asStateFlow()

    private val _isTabLoading = MutableStateFlow(false)
    val isTabLoading = _isTabLoading.asStateFlow()

    private val _channelSearchResults = MutableStateFlow<List<VideoItem>?>(null)
    val channelSearchResults = _channelSearchResults.asStateFlow()

    private val _isChannelSearching = MutableStateFlow(false)
    val isChannelSearching = _isChannelSearching.asStateFlow()

    private var currentKey: String? = null
    private var generation = 0

    fun loadChannel(channelIdOrHandle: String, forceRefresh: Boolean = false) {
        if (!forceRefresh && currentKey == channelIdOrHandle && _uiState.value is UiState.Content) return
        currentKey = channelIdOrHandle
        val gen = ++generation
        _uiState.value = UiState.Loading
        _selectedTabIndex.value = 0
        _videos.value = emptyList()
        _shorts.value = emptyList()
        _playlists.value = emptyList()
        _communityPosts.value = emptyList()
        _sortChips.value = emptyList()
        _nextContinuation.value = null
        _channelSearchResults.value = null

        viewModelScope.launch {
            val res = try {
                YouTubeVideoExtractor.fetchChannelPage(channelIdOrHandle)
            } catch (_: Throwable) {
                ChannelPageResult(ChannelItem(id = channelIdOrHandle, name = channelIdOrHandle), errorMessage = "Could not load channel")
            }
            if (gen != generation) return@launch
            if (res.errorMessage != null && res.tabs.isEmpty() && res.videos.isEmpty()) {
                _uiState.value = UiState.Error(res.errorMessage)
                return@launch
            }
            _channel.value = res.channel
            LibraryStore.migrateSubscriptionChannel(res.channel)
            _tabs.value = res.tabs
            applyPageContent(res, append = false)
            _uiState.value = UiState.Content(res)

            // If the default Home tab returned no videos/shorts/playlists, auto-load the Videos tab
            if (res.videos.isEmpty() && res.shorts.isEmpty() && res.playlists.isEmpty()) {
                val videosIdx = res.tabs.indexOfFirst { it.title.equals("Videos", ignoreCase = true) }
                if (videosIdx >= 0 && videosIdx != _selectedTabIndex.value) {
                    selectTab(videosIdx)
                }
            }
        }
    }

    fun selectTab(index: Int) {
        val list = _tabs.value
        if (index !in list.indices) return
        if (_selectedTabIndex.value == index && !_isTabLoading.value) return
        _selectedTabIndex.value = index
        val tab = list[index]
        val chId = _channel.value?.id ?: currentKey ?: return
        val browseId = tab.browseId.ifBlank { chId }

        val gen = ++generation
        _isTabLoading.value = true
        _nextContinuation.value = null
        _sortChips.value = emptyList()

        viewModelScope.launch {
            val res = try {
                YouTubeVideoExtractor.fetchChannelPage(browseId, params = tab.params.takeIf { it.isNotBlank() })
            } catch (_: Throwable) {
                null
            }
            if (gen != generation) return@launch
            _isTabLoading.value = false
            if (res != null) {
                applyPageContent(res, append = false)
            }
        }
    }

    fun selectSortChip(chip: FeedChip) {
        val tok = chip.continuationToken ?: return
        _selectedSortLabel.value = chip.label
        val chId = _channel.value?.id ?: currentKey ?: return
        val gen = ++generation
        _isTabLoading.value = true
        _nextContinuation.value = null

        viewModelScope.launch {
            val res = try {
                YouTubeVideoExtractor.fetchChannelPage(chId, continuation = tok)
            } catch (_: Throwable) {
                null
            }
            if (gen != generation) return@launch
            _isTabLoading.value = false
            if (res != null) {
                applyPageContent(res, append = false)
            }
        }
    }

    fun loadMore() {
        val tok = _nextContinuation.value ?: return
        if (_isLoadingMore.value || _isTabLoading.value) return
        val chId = _channel.value?.id ?: currentKey ?: return
        val gen = generation
        _isLoadingMore.value = true

        viewModelScope.launch {
            val res = try {
                YouTubeVideoExtractor.fetchChannelPage(chId, continuation = tok)
            } catch (_: Throwable) {
                null
            }
            if (gen != generation) return@launch
            _isLoadingMore.value = false
            if (res != null) {
                applyPageContent(res, append = true)
            } else {
                _nextContinuation.value = null
            }
        }
    }

    private fun applyPageContent(res: ChannelPageResult, append: Boolean) {
        if (append) {
            _videos.value = (_videos.value + res.videos).distinctBy { it.id }
            _shorts.value = (_shorts.value + res.shorts).distinctBy { it.id }
            _playlists.value = (_playlists.value + res.playlists).distinctBy { it.id }
            _communityPosts.value = (_communityPosts.value + res.communityPosts).distinctBy { it.id }
        } else {
            _videos.value = res.videos
            _shorts.value = res.shorts
            _playlists.value = res.playlists
            _communityPosts.value = res.communityPosts
            if (res.sortChips.isNotEmpty()) {
                _sortChips.value = res.sortChips
                _selectedSortLabel.value = res.sortChips.first().label
            }
            if (res.about.description.isNotBlank() || res.about.joinedDateText.isNotBlank() || res.about.viewCountText.isNotBlank()) {
                _about.value = res.about
            }
        }
        _nextContinuation.value = res.continuationToken
    }

    fun searchInChannel(query: String) {
        val ch = _channel.value ?: return
        val q = query.trim()
        if (q.isBlank()) {
            _channelSearchResults.value = null
            return
        }
        val gen = ++generation
        _isChannelSearching.value = true
        viewModelScope.launch {
            val res = try {
                YouTubeVideoExtractor.searchInChannel(ch.id, ch.name, q)
            } catch (_: Throwable) {
                emptyList()
            }
            if (gen != generation) return@launch
            _isChannelSearching.value = false
            _channelSearchResults.value = res
        }
    }

    fun clearChannelSearch() {
        _isChannelSearching.value = false
        _channelSearchResults.value = null
    }

}
