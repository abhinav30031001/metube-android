package com.metube.player.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metube.player.data.model.CommentItem
import com.metube.player.data.model.CommentSortOption
import com.metube.player.data.network.YouTubeVideoExtractor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ReplyThreadState(
    val replies: List<CommentItem> = emptyList(),
    val nextToken: String? = null,
    val isLoading: Boolean = false,
    val expanded: Boolean = false,
    val errorMessage: String? = null
)

class CommentsViewModel : ViewModel() {

    private val _uiState = MutableStateFlow<UiState<List<CommentItem>>>(UiState.Loading)
    val uiState = _uiState.asStateFlow()

    private val _sortOptions = MutableStateFlow<List<CommentSortOption>>(emptyList())
    val sortOptions = _sortOptions.asStateFlow()

    private val _selectedSort = MutableStateFlow("Top")
    val selectedSort = _selectedSort.asStateFlow()

    private val _nextToken = MutableStateFlow<String?>(null)
    val nextToken = _nextToken.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore = _isLoadingMore.asStateFlow()

    private val _loadMoreError = MutableStateFlow<String?>(null)
    val loadMoreError = _loadMoreError.asStateFlow()

    private val _repliesMap = MutableStateFlow<Map<String, ReplyThreadState>>(emptyMap())
    val repliesMap = _repliesMap.asStateFlow()

    private val _likedIds = MutableStateFlow<Set<String>>(emptySet())
    val likedIds = _likedIds.asStateFlow()

    private val _dislikedIds = MutableStateFlow<Set<String>>(emptySet())
    val dislikedIds = _dislikedIds.asStateFlow()

    private var currentVideoId: String? = null
    private var initialToken: String? = null
    private var generation = 0

    fun loadForVideo(videoId: String, token: String?, forceReload: Boolean = false) {
        if (!forceReload && currentVideoId == videoId && _uiState.value is UiState.Content) return
        currentVideoId = videoId
        initialToken = token
        _selectedSort.value = "Top"
        _sortOptions.value = emptyList()
        _repliesMap.value = emptyMap()
        if (token.isNullOrBlank()) {
            val gen = ++generation
            _nextToken.value = null
            _uiState.value = UiState.Loading
            viewModelScope.launch {
                val resolvedToken = try {
                    YouTubeVideoExtractor.fetchVideoDetails(videoId).commentsToken
                } catch (_: Throwable) {
                    null
                }
                if (gen != generation) return@launch
                if (resolvedToken.isNullOrBlank()) {
                    _uiState.value = UiState.Empty("Comments are turned off or unavailable.")
                } else {
                    initialToken = resolvedToken
                    loadPage(resolvedToken, reset = true)
                }
            }
            return
        }
        loadPage(token, reset = true)
    }

    fun retry() {
        val tok = initialToken ?: return
        loadPage(tok, reset = true)
    }

    fun selectSort(option: CommentSortOption) {
        _selectedSort.value = option.label
        _repliesMap.value = emptyMap()
        loadPage(option.token, reset = true)
    }

    fun loadMore() {
        val tok = _nextToken.value ?: return
        if (_isLoadingMore.value) return
        loadPage(tok, reset = false)
    }

    private fun loadPage(token: String, reset: Boolean) {
        val gen = if (reset) ++generation else generation
        if (reset) {
            _uiState.value = UiState.Loading
            _nextToken.value = null
            _loadMoreError.value = null
            _isLoadingMore.value = false
        } else {
            _isLoadingMore.value = true
            _loadMoreError.value = null
        }

        viewModelScope.launch {
            val page = try {
                YouTubeVideoExtractor.fetchCommentsPage(token)
            } catch (_: Throwable) {
                null
            }
            if (gen != generation) return@launch

            if (reset) {
                if (page == null || page.errorMessage != null) {
                    _uiState.value = UiState.Error(page?.errorMessage ?: "Could not load comments")
                } else if (page.commentsDisabled) {
                    _uiState.value = UiState.Empty("Comments are turned off.")
                } else if (page.comments.isEmpty()) {
                    _uiState.value = UiState.Empty("No comments yet")
                } else {
                    if (page.sortOptions.isNotEmpty()) _sortOptions.value = page.sortOptions
                    _nextToken.value = page.continuationToken
                    _uiState.value = UiState.Content(page.comments.distinctBy { it.id })
                }
            } else {
                _isLoadingMore.value = false
                if (page != null && page.comments.isNotEmpty()) {
                    val existing = (_uiState.value as? UiState.Content)?.data.orEmpty()
                    _uiState.value = UiState.Content((existing + page.comments).distinctBy { it.id })
                    _nextToken.value = if (page.continuationToken == token) null else page.continuationToken
                } else if (page?.errorMessage != null) {
                    _loadMoreError.value = page.errorMessage
                } else {
                    _nextToken.value = null
                }
            }
        }
    }

    fun toggleReplies(comment: CommentItem) {
        val existing = _repliesMap.value[comment.id]
        if (existing != null) {
            val nextExpanded = !existing.expanded
            _repliesMap.value = _repliesMap.value + (comment.id to existing.copy(expanded = nextExpanded))
            if (nextExpanded && existing.replies.isEmpty() && !existing.isLoading) {
                val tok = existing.nextToken ?: comment.replyToken ?: return
                fetchReplies(comment.id, tok, reset = true)
            }
            return
        }
        val tok = comment.replyToken ?: return
        _repliesMap.value = _repliesMap.value + (comment.id to ReplyThreadState(expanded = true, isLoading = true))
        fetchReplies(comment.id, tok, reset = true)
    }

    fun loadMoreReplies(commentId: String) {
        val state = _repliesMap.value[commentId] ?: return
        val tok = state.nextToken ?: return
        if (state.isLoading) return
        fetchReplies(commentId, tok, reset = false)
    }

    private fun fetchReplies(commentId: String, token: String, reset: Boolean) {
        val gen = generation
        val current = _repliesMap.value[commentId] ?: ReplyThreadState(expanded = true)
        _repliesMap.value = _repliesMap.value + (commentId to current.copy(isLoading = true, errorMessage = null, expanded = true))

        viewModelScope.launch {
            val page = try {
                YouTubeVideoExtractor.fetchCommentsPage(token)
            } catch (_: Throwable) {
                null
            }
            if (gen != generation) return@launch
            val prev = _repliesMap.value[commentId] ?: ReplyThreadState(expanded = true)
            val updated = if (page != null && page.errorMessage == null) {
                val merged = if (reset) page.comments else (prev.replies + page.comments).distinctBy { it.id }
                prev.copy(
                    replies = merged,
                    nextToken = if (page.continuationToken == token) null else page.continuationToken,
                    isLoading = false,
                    errorMessage = null
                )
            } else {
                prev.copy(
                    isLoading = false,
                    errorMessage = page?.errorMessage ?: "Could not load replies"
                )
            }
            _repliesMap.value = _repliesMap.value + (commentId to updated)
        }
    }

    fun toggleCommentLike(commentId: String) {
        if (_likedIds.value.contains(commentId)) {
            _likedIds.value = _likedIds.value - commentId
        } else {
            _likedIds.value = _likedIds.value + commentId
            _dislikedIds.value = _dislikedIds.value - commentId
        }
    }

    fun toggleCommentDislike(commentId: String) {
        if (_dislikedIds.value.contains(commentId)) {
            _dislikedIds.value = _dislikedIds.value - commentId
        } else {
            _dislikedIds.value = _dislikedIds.value + commentId
            _likedIds.value = _likedIds.value - commentId
        }
    }
}
