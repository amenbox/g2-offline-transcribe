package com.g2transcribe

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: pauses and resumes captions, or opens the app when it isn't running. */
class PauseTileService : TileService() {

    override fun onStartListening() {
        val tile = qsTile ?: return
        val active = TranscribeService.running && !TranscribeService.paused
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(
                when {
                    !TranscribeService.running -> R.string.tile_not_running
                    TranscribeService.paused   -> R.string.status_paused
                    else                       -> R.string.notif_running
                }
            )
        }
        tile.updateTile()
    }

    override fun onClick() {
        if (TranscribeService.running) startService(TranscribeService.togglePauseIntent(this))
        // The mic may only be started by an app that is on screen, so a stopped app is opened.
        else openApp()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            )
        } else {
            @Suppress("DEPRECATION") startActivityAndCollapse(intent)
        }
    }

    companion object {
        /** Asks the system to redraw the tile after the state changed elsewhere. */
        fun refresh(context: Context) =
            requestListeningState(context, ComponentName(context, PauseTileService::class.java))
    }
}
