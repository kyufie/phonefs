package com.kyufie.phonefs.providers

import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.kyufie.phonefs.R

/** Renders one [TileHub] slot as a Quick Settings tile and reports its taps. */
abstract class PhoneFsTileService(private val slot: Int) : TileService() {

    private val hub = TileHub.shared
    private val handler = Handler(Looper.getMainLooper())
    private var unsubscribe: (() -> Unit)? = null

    override fun onStartListening() {
        super.onStartListening()
        unsubscribe?.invoke()
        unsubscribe = hub.watchConfig { handler.post(::render) }
        render()
    }

    override fun onStopListening() {
        stopWatching()
        super.onStopListening()
    }

    override fun onDestroy() {
        stopWatching()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        // A locked phone must not be able to trigger anything on the client side
        if (isLocked) unlockAndRun { hub.click(slot) } else hub.click(slot)
        render()
    }

    private fun stopWatching() {
        unsubscribe?.invoke()
        unsubscribe = null
        handler.removeCallbacksAndMessages(null)
    }

    private fun render() {
        val tile = qsTile ?: return
        val config = hub.config(slot)
        tile.label = config.label
        tile.contentDescription = config.label
        tile.icon = Icon.createWithResource(this, config.icon.drawable)
        tile.state = when {
            !hub.isOnline -> Tile.STATE_UNAVAILABLE
            config.state == TileState.ACTIVE -> Tile.STATE_ACTIVE
            config.state == TileState.INACTIVE -> Tile.STATE_INACTIVE
            else -> Tile.STATE_UNAVAILABLE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = config.subtitle.ifEmpty { null }
        }
        tile.updateTile()
    }

    private val TileIcon.drawable: Int
        get() = when (this) {
            TileIcon.DEFAULT -> R.drawable.ic_notification
            TileIcon.PLAY -> R.drawable.ic_tile_play
            TileIcon.PAUSE -> R.drawable.ic_tile_pause
            TileIcon.POWER -> R.drawable.ic_tile_power
            TileIcon.HOME -> R.drawable.ic_tile_home
            TileIcon.STAR -> R.drawable.ic_tile_star
            TileIcon.BELL -> R.drawable.ic_tile_bell
            TileIcon.LIGHTBULB -> R.drawable.ic_tile_lightbulb
        }
}

class PhoneFsTileService1 : PhoneFsTileService(1)

class PhoneFsTileService2 : PhoneFsTileService(2)

class PhoneFsTileService3 : PhoneFsTileService(3)

class PhoneFsTileService4 : PhoneFsTileService(4)
