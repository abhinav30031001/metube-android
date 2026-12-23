package com.metube.player.ui.viewmodel

import androidx.lifecycle.ViewModel
import com.metube.player.data.local.DownloadManager
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.local.VideoPlaylist
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.model.WatchProgress
import kotlinx.coroutines.flow.StateFlow

class LibraryViewModel : ViewModel() {
    val watchLater: StateFlow<List<VideoItem>> = LibraryStore.watchLater
    val playlists: StateFlow<List<VideoPlaylist>> = LibraryStore.playlists
    val history: StateFlow<List<VideoItem>> = LibraryStore.history
    val subscriptions: StateFlow<List<ChannelItem>> = LibraryStore.subscriptions
    val downloads: StateFlow<List<VideoItem>> = DownloadManager.downloadedVideos
    val watchProgress: StateFlow<Map<String, WatchProgress>> = LibraryStore.watchProgress
}
