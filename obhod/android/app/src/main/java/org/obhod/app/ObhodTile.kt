package org.obhod.app

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Плитка в шторке: включить или выключить VPN, не открывая приложение. */
class ObhodTile : TileService() {
    override fun onStartListening() = draw()

    override fun onClick() {
        when {
            Status.active -> ObhodVpnService.stop(this)
            VpnService.prepare(this) != null -> openApp() // разрешение на VPN можно спросить только с экрана
            else -> {
                Status.set(Status.State.CONNECTING)
                ObhodVpnService.start(this)
            }
        }
        draw()
    }

    @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 3, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            startActivityAndCollapse(i)
        }
    }

    private fun draw() {
        val tile = qsTile ?: return
        tile.state = if (Status.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = I18n.t("app_name")
        tile.subtitle = when (Status.state) {
            Status.State.CONNECTED -> Status.text
            Status.State.CONNECTING -> I18n.t("status_connecting")
            else -> I18n.t("off")
        }
        tile.updateTile()
    }

    companion object {
        fun refresh(context: Context) {
            runCatching { requestListeningState(context, ComponentName(context, ObhodTile::class.java)) }
        }
    }
}
