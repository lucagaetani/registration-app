package com.quickrec.screenrecorder

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** The button in the swipe-down Quick Settings panel. */
class RecordTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        if (RecorderService.isRecording) {
            RecorderService.stop(this)
            return
        }
        if (isLocked) unlockAndRun { launchProjection() } else launchProjection()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchProjection() {
        val intent = Intent(this, ProjectionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val rec = RecorderService.isRecording
        tile.state = if (rec) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (rec) getString(R.string.tile_subtitle_stop) else null
        }
        tile.updateTile()
    }

    companion object {
        /** Ask the system to redraw the tile (call whenever recording state changes). */
        fun requestUpdate(ctx: Context) {
            try {
                requestListeningState(ctx, ComponentName(ctx, RecordTileService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
