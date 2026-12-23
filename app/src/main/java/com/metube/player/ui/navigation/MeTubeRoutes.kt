package com.metube.player.ui.navigation

import android.net.Uri

object MeTubeRoutes {
    const val HOME = "home"
    const val SHORTS = "shorts"
    const val STUDIO = "studio"
    const val SUBSCRIPTIONS = "subscriptions"
    const val YOU = "you"
    const val SEARCH = "search"
    const val CHANNEL = "channel/{channelId}"
    const val PLAYLIST = "playlist/{playlistId}"
    const val SETTINGS = "settings"
    const val HISTORY = "history"
    const val DOWNLOADS = "downloads"
    const val WATCH_LATER = "watchLater"

    fun channel(channelId: String): String = "channel/${Uri.encode(channelId)}"
    fun playlist(playlistId: String): String = "playlist/${Uri.encode(playlistId)}"
}

enum class MeTubeTab(val route: String, val label: String) {
    HOME(MeTubeRoutes.HOME, "Home"),
    SHORTS(MeTubeRoutes.SHORTS, "Shorts"),
    STUDIO(MeTubeRoutes.STUDIO, "Studio"),
    SUBSCRIPTIONS(MeTubeRoutes.SUBSCRIPTIONS, "Subscriptions"),
    YOU(MeTubeRoutes.YOU, "You")
}
