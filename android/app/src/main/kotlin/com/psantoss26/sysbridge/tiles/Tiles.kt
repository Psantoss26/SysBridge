package com.psantoss26.sysbridge.tiles

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.errorText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Icono de ajustes rápidos que manda una orden al PC y enseña el resultado en el subtítulo. */
abstract class ActionTile(
    private val action: String,
    private val done: Int,
    private val args: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
) : TileService() {
    override fun onStartListening() = refresh(null)

    override fun onClick() {
        if (!Link.paired) return
        refresh(getString(com.psantoss26.sysbridge.R.string.sending))
        Link.scope.launch {
            val r = Link.command(action, args)
            withContext(Dispatchers.Main) { refresh(if (r.ok) getString(done) else errorText(r.error)) }
        }
    }

    private fun refresh(subtitle: String?) {
        val t = qsTile ?: return
        t.state = if (Link.paired) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        t.subtitle = subtitle ?: Link.prefs.server?.name ?: getString(com.psantoss26.sysbridge.R.string.not_paired)
        t.updateTile()
    }
}

class LockTile : ActionTile("lock", com.psantoss26.sysbridge.R.string.tile_locked)

class FindPcTile : ActionTile("find_pc", com.psantoss26.sysbridge.R.string.tile_ringing)

/** «Enviar portapapeles»: abre un instante una actividad transparente (solo así se puede leer). */
class ClipboardTile : TileService() {
    override fun onStartListening() {
        val t = qsTile ?: return
        t.state = if (Link.paired) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        t.subtitle = Link.prefs.server?.name
        t.updateTile()
    }

    override fun onClick() {
        if (!Link.paired) return
        val intent = android.content.Intent(this, com.psantoss26.sysbridge.comm.ClipboardSendActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(android.app.PendingIntent.getActivity(this, 40, intent,
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}

class MediaTile : ActionTile("media", com.psantoss26.sysbridge.R.string.done_play_pause_tile, kotlinx.serialization.json.buildJsonObject {
    put("key", kotlinx.serialization.json.JsonPrimitive("play_pause"))
})

/** «Encender PC»: paquete Wake-on-LAN a la MAC del último PC conectado. */
class WakeTile : TileService() {
    override fun onStartListening() = refresh(null)

    override fun onClick() {
        if (!Link.paired) return
        refresh("…")
        Link.scope.launch {
            val ok = Link.wakePc()
            withContext(Dispatchers.Main) {
                refresh(getString(if (ok) com.psantoss26.sysbridge.R.string.wake_sent else com.psantoss26.sysbridge.R.string.wake_failed))
            }
            Link.kick()
        }
    }

    private fun refresh(subtitle: String?) {
        val t = qsTile ?: return
        t.state = if (Link.paired && Link.prefs.wol.isNotEmpty()) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        t.subtitle = subtitle ?: Link.prefs.server?.name
        t.updateTile()
    }
}
