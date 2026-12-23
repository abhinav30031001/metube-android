package com.metube.player.ui.viewmodel

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.SearchResultItem
import com.metube.player.data.network.RecommendationRanker
import com.metube.player.data.network.SearchFilterParamsEncoder
import com.metube.player.data.network.SearchFiltersState
import com.metube.player.data.network.YouTubeVideoExtractor
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SearchViewModel : ViewModel() {

    private val _queryField = MutableStateFlow(TextFieldValue(""))
    val queryField = _queryField.asStateFlow()

    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions = _suggestions.asStateFlow()

    private val _uiState = MutableStateFlow<UiState<List<SearchResultItem>>>(
        UiState.Empty("Search videos, channels, playlists, or paste a YouTube link")
    )
    val uiState = _uiState.asStateFlow()

    private val _hasSearched = MutableStateFlow(false)
    val hasSearched = _hasSearched.asStateFlow()

    private val _showSuggestions = MutableStateFlow(false)
    val showSuggestions = _showSuggestions.asStateFlow()

    private val _filters = MutableStateFlow(SearchFiltersState())
    val filters = _filters.asStateFlow()

    private val _incognitoSearch = MutableStateFlow(false)
    val incognitoSearch = _incognitoSearch.asStateFlow()

    private val _nextContinuation = MutableStateFlow<String?>(null)
    val nextContinuation = _nextContinuation.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore = _isLoadingMore.asStateFlow()

    private val _loadMoreError = MutableStateFlow<String?>(null)
    val loadMoreError = _loadMoreError.asStateFlow()

    private val _lastEmptyToken = MutableStateFlow<String?>(null)
    val lastEmptyToken = _lastEmptyToken.asStateFlow()

    private val _spellcheckCorrection = MutableStateFlow<String?>(null)
    val spellcheckCorrection = _spellcheckCorrection.asStateFlow()

    private var searchGeneration = 0
    private var suggestionJob: Job? = null

    fun onQueryChange(newValue: TextFieldValue) {
        _queryField.value = newValue
        _showSuggestions.value = true
        val local = RecommendationRanker.localSuggestions(
            query = newValue.text,
            searchHistory = LibraryStore.searchHistory.value,
            subscriptions = LibraryStore.subscriptions.value,
            history = LibraryStore.history.value,
            liked = LibraryStore.likedVideos.value,
            playlists = LibraryStore.playlists.value,
            limit = 6
        )
        if (newValue.text.isBlank()) {
            _hasSearched.value = false
            _nextContinuation.value = null
            _uiState.value = UiState.Empty("Search videos, channels, playlists, or paste a YouTube link")
            _suggestions.value = local
            suggestionJob?.cancel()
            return
        }
        _suggestions.value = local
        suggestionJob?.cancel()
        val q = newValue.text
        suggestionJob = viewModelScope.launch {
            delay(300L)
            val remote = YouTubeVideoExtractor.fetchSuggestions(q)
            _suggestions.value = (local + remote).distinctBy { it.lowercase() }
        }
    }

    fun fillQuery(text: String) {
        _queryField.value = TextFieldValue(text, TextRange(text.length))
        _showSuggestions.value = true
        onQueryChange(_queryField.value)
    }

    fun clearQuery() {
        onQueryChange(TextFieldValue(""))
    }

    fun setShowSuggestions(show: Boolean) {
        _showSuggestions.value = show
    }

    fun toggleIncognito() {
        _incognitoSearch.value = !_incognitoSearch.value
    }

    fun applyFilters(newFilters: SearchFiltersState) {
        _filters.value = newFilters
        val q = _queryField.value.text.trim()
        if (q.isNotEmpty()) {
            runSearch(q, newFilters)
        }
    }

    fun runSearch(q: String = _queryField.value.text, activeFilters: SearchFiltersState = _filters.value) {
        val trimmed = q.trim()
        if (trimmed.isBlank()) return
        _queryField.value = TextFieldValue(trimmed, TextRange(trimmed.length))
        _showSuggestions.value = false
        suggestionJob?.cancel()
        if (!_incognitoSearch.value && YouTubeVideoExtractor.extractVideoIdFromUrl(trimmed) == null) {
            LibraryStore.addSearchQuery(trimmed)
        }
        val gen = ++searchGeneration
        _hasSearched.value = true
        _isLoadingMore.value = false
        _loadMoreError.value = null
        _nextContinuation.value = null
        _lastEmptyToken.value = null
        _spellcheckCorrection.value = null
        _uiState.value = UiState.Loading

        val params = SearchFilterParamsEncoder.encode(activeFilters)
        viewModelScope.launch {
            val page = YouTubeVideoExtractor.searchMixedPage(trimmed, params)
            if (gen != searchGeneration) return@launch
            val list = page.items.distinctBy { it.stableKey }
            _spellcheckCorrection.value = page.spellcheckCorrection
            _nextContinuation.value = page.continuationToken
            _uiState.value = when {
                list.isNotEmpty() -> UiState.Content(list)
                page.errorMessage != null -> UiState.Error(page.errorMessage)
                else -> UiState.Empty("No results found for \"$trimmed\"")
            }
        }
    }

    fun loadMore() {
        val tok = _nextContinuation.value ?: return
        if (_isLoadingMore.value || _uiState.value is UiState.Loading) return
        val current = (_uiState.value as? UiState.Content)?.data ?: return
        val gen = searchGeneration
        val qSnap = _queryField.value.text.trim()
        val paramsSnap = SearchFilterParamsEncoder.encode(_filters.value)
        _isLoadingMore.value = true
        _loadMoreError.value = null

        viewModelScope.launch {
            val p = try {
                YouTubeVideoExtractor.searchMixedPage(qSnap, paramsSnap, tok)
            } catch (_: Throwable) {
                null
            }
            if (gen != searchGeneration) return@launch
            _isLoadingMore.value = false
            if (p != null && p.items.isNotEmpty()) {
                _uiState.value = UiState.Content((current + p.items).distinctBy { it.stableKey })
                _nextContinuation.value = p.continuationToken
                _lastEmptyToken.value = null
            } else if (p != null && p.errorMessage != null) {
                _loadMoreError.value = p.errorMessage
            } else if (p != null) {
                _lastEmptyToken.value = tok
                _nextContinuation.value = if (p.continuationToken == tok) null else p.continuationToken
            } else {
                _loadMoreError.value = "Could not load more"
            }
        }
    }
}
