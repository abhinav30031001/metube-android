package com.metube.player.player

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.metube.player.data.local.ExtractorPrefs

class BackgroundPlayTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        try { ExtractorPrefs.init(applicationContext) } catch (_: Throwable) {}
        val next = !ExtractorPrefs.isBackgroundPlayDefault()
        ExtractorPrefs.setBackgroundPlayDefault(next)
        VideoPlayerManager.setBackgroundPlay(next)
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val enabled = try {
            ExtractorPrefs.init(applicationContext)
            ExtractorPrefs.isBackgroundPlayDefault()
        } catch (_: Throwable) {
            VideoPlayerManager.backgroundPlayEnabled.value
        }
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Background Play"
        tile.updateTile()
    }
}
