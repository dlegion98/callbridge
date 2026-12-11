package com.dlegion.tandem

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile: shows whether the iPhone is connected and turns direct mode on/off.
 * Add it from the Quick Settings edit screen ("iPhone").
 */
class TandemTile : TileService() {
    override fun onStartListening(): Unit = CrashReporter.guard { refresh() }

    override fun onClick(): Unit = CrashReporter.guard {
        val on = !Prefs.directMode(this)
        Prefs.setDirectMode(this, on)
        if (on) App.startBridge(this)
        Hub.direct.restart()
        refresh()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val direct = Hub.direct.status.value
        val server = Hub.client.state.value
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tandem)
        tile.label = "iPhone"
        tile.state = if (Prefs.directMode(this)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                direct == DirectLink.Status.CONNECTED -> Hub.direct.battery.value?.let { "Connected · $it%" } ?: "Connected"
                server.link == Link.CONNECTED && server.phone != null -> "Via home server"
                Prefs.directMode(this) -> when (direct) {
                    DirectLink.Status.BLUETOOTH_OFF -> "Bluetooth off"
                    DirectLink.Status.NEEDS_PERMISSION -> "Open Tandem"
                    else -> "Looking…"
                }
                else -> "Direct mode off"
            }
        }
        tile.updateTile()
    }
}
