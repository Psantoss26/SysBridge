package com.psantoss26.sysbridge.tiles

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.errorText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Icono de ajustes rápidos que manda una orden al PC y enseña el resultado en el subtítulo. */
abstract class ActionTile(private val action: String, private val done: String) : TileService() {
    override fun onStartListening() = refresh(null)

    override fun onClick() {
        if (!Link.paired) return
        refresh("Enviando…")
        Link.scope.launch {
            val r = Link.command(action)
            withContext(Dispatchers.Main) { refresh(if (r.ok) done else errorText(r.error)) }
        }
    }

    private fun refresh(subtitle: String?) {
        val t = qsTile ?: return
        t.state = if (Link.paired) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        t.subtitle = subtitle ?: Link.prefs.server?.name ?: "Sin emparejar"
        t.updateTile()
    }
}

class LockTile : ActionTile("lock", "Bloqueado")

class FindPcTile : ActionTile("find_pc", "Sonando")
