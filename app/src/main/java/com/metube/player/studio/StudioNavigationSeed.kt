package com.metube.player.studio

import com.metube.player.data.model.VideoItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Carries a video from the MeTube player ("Clip" action) into VideoLimit Studio.
 */
object StudioNavigationSeed {
    private val _pendingVideo = MutableStateFlow<VideoItem?>(null)
    val pendingVideo = _pendingVideo.asStateFlow()

    fun setPendingVideo(video: VideoItem) {
        _pendingVideo.value = video
    }

    fun consume(): VideoItem? = synchronized(this) {
        val v = _pendingVideo.value
        _pendingVideo.value = null
        v
    }
}
