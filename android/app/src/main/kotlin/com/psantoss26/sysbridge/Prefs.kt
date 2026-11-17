package com.psantoss26.sysbridge

import android.content.Context
import com.psantoss26.sysbridge.core.ServerConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Lo poco que guarda la app: los PCs emparejados (y cuál es el activo) y el id de este móvil. Las
 * claves van en el Keystore y son las mismas para todos los PCs.
 */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("sysbridge", Context.MODE_PRIVATE)

    val deviceId: String
        get() = sp.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            sp.edit().putString("device_id", it).apply()
        }

    /** Todos los PCs emparejados, en el orden en que se emparejaron. */
    val servers: List<ServerConfig>
        get() {
            val raw = sp.getString("servers", null)
            if (raw == null) { // versión anterior: un solo PC en «server»
                val old = sp.getString("server", null)?.let(::parseServer) ?: return emptyList()
                sp.edit().putString("servers", kotlinx.serialization.json.JsonArray(listOf(old.toJson())).toString())
                    .putString("active", old.serverId).remove("server").apply()
                return listOf(old)
            }
            return runCatching { Json.parseToJsonElement(raw).jsonArray.mapNotNull { (it as? kotlinx.serialization.json.JsonObject)?.let { o -> runCatching { ServerConfig.fromJson(o) }.getOrNull() } } }
                .getOrDefault(emptyList())
        }

    private fun parseServer(s: String) = runCatching { ServerConfig.fromJson(Json.parseToJsonElement(s).jsonObject) }.getOrNull()

    private fun saveServers(list: List<ServerConfig>) =
        sp.edit().putString("servers", kotlinx.serialization.json.JsonArray(list.map { it.toJson() }).toString()).apply()

    /** Id del PC con el que se conecta (el último emparejado o el elegido en Ajustes). */
    var activeId: String?
        get() = servers.let { list -> sp.getString("active", null)?.takeIf { id -> list.any { it.serverId == id } } ?: list.firstOrNull()?.serverId }
        set(v) = sp.edit().putString("active", v).apply()

    /** El PC activo. Al guardar uno, se añade (o se actualiza el que tenga el mismo id) y pasa a ser el activo. */
    var server: ServerConfig?
        get() = activeId?.let { id -> servers.firstOrNull { it.serverId == id } }
        set(v) {
            if (v == null) return
            val list = servers
            saveServers(if (list.any { it.serverId == v.serverId }) list.map { if (it.serverId == v.serverId) v else it } else list + v)
            activeId = v.serverId
        }

    /** Última dirección que funcionó con el PC activo: se prueba primero. */
    var lastHost: String?
        get() = sp.getString("last_host_${activeId}", null)
        set(v) = sp.edit().putString("last_host_${activeId}", v).apply()

    var unlockKey: Boolean
        get() = sp.getBoolean("unlock_key", false)
        set(v) = sp.edit().putBoolean("unlock_key", v).apply()

    /** «Buscar el móvil»: cuánto suena (segundos) y a qué volumen (porcentaje del de alarma). */
    var ringSeconds: Int
        get() = sp.getInt("ring_seconds", 30).coerceIn(RING_SECONDS)
        set(v) = sp.edit().putInt("ring_seconds", v.coerceIn(RING_SECONDS)).apply()

    var ringVolume: Int
        get() = sp.getInt("ring_volume", 100).coerceIn(RING_VOLUME)
        set(v) = sp.edit().putInt("ring_volume", v.coerceIn(RING_VOLUME)).apply()

    /** Se ha dicho «Ahora no» a llevar las notificaciones al PC: no se vuelve a sugerir. */
    var notifHintDismissed: Boolean
        get() = sp.getBoolean("notif_hint_dismissed", false)
        set(v) = sp.edit().putBoolean("notif_hint_dismissed", v).apply()

    /** «Permitir ver la pantalla desde el PC» (apagado de serie: lo enciende la persona en Ajustes). */
    var screenShare: Boolean
        get() = sp.getBoolean("screen_share", false)
        set(v) = sp.edit().putBoolean("screen_share", v).apply()

    /** «Permitir controlarlo» con el ratón y el teclado del PC (además hace falta el servicio de accesibilidad). */
    var screenControl: Boolean
        get() = sp.getBoolean("screen_control", false)
        set(v) = sp.edit().putBoolean("screen_control", v).apply()

    /** «Mensajes en el PC»: el PC puede leer y mandar SMS (apagado de serie). */
    var smsShare: Boolean
        get() = sp.getBoolean("sms_share", false)
        set(v) = sp.edit().putBoolean("sms_share", v).apply()

    /** «Contactos en el PC»: el PC puede buscar en los contactos (apagado de serie). */
    var contactsShare: Boolean
        get() = sp.getBoolean("contacts_share", false)
        set(v) = sp.edit().putBoolean("contacts_share", v).apply()

    /** «Archivos del móvil en el PC» (explorador del panel; apagado de serie). */
    var filesShare: Boolean
        get() = sp.getBoolean("files_share", false)
        set(v) = sp.edit().putBoolean("files_share", v).apply()

    /** «Fotos en el PC» (apagado de serie). */
    var galleryShare: Boolean
        get() = sp.getBoolean("gallery_share", false)
        set(v) = sp.edit().putBoolean("gallery_share", v).apply()

    /** «Cámara como webcam del PC» (apagado de serie). */
    var cameraShare: Boolean
        get() = sp.getBoolean("camera_share", false)
        set(v) = sp.edit().putBoolean("camera_share", v).apply()

    /** «No molestar a la vez con el PC» (apagado de serie; necesita el acceso a No molestar). */
    var dndSync: Boolean
        get() = sp.getBoolean("dnd_sync", false)
        set(v) = sp.edit().putBoolean("dnd_sync", v).apply()

    /** Linterna parpadeando al buscar el móvil. */
    var ringFlash: Boolean
        get() = sp.getBoolean("ring_flash", true)
        set(v) = sp.edit().putBoolean("ring_flash", v).apply()

    /** Copiar en el móvil lo que se copia en el PC (si el PC lo manda). */
    var clipboardReceive: Boolean
        get() = sp.getBoolean("clipboard_receive", true)
        set(v) = sp.edit().putBoolean("clipboard_receive", v).apply()

    /** Interfaces del PC para encenderlo por la red (Wake-on-LAN), tal como llegan en el welcome. */
    var wol: List<com.psantoss26.sysbridge.core.WakeOnLan.Target>
        get() = sp.getString("wol_${activeId}", null)?.let {
            runCatching {
                com.psantoss26.sysbridge.core.WakeOnLan.parseTargets(
                    kotlinx.serialization.json.buildJsonObject { put("wol", Json.parseToJsonElement(it)) })
            }.getOrNull()
        }.orEmpty()
        set(v) = sp.edit().putString("wol_${activeId}", com.psantoss26.sysbridge.core.WakeOnLan.targetsToJson(v).toString()).apply()

    /** Sensibilidad del touchpad (multiplica el movimiento del dedo). */
    var touchpadSpeed: Float
        get() = sp.getFloat("touchpad_speed", 1.6f).coerceIn(0.5f, 4f)
        set(v) = sp.edit().putFloat("touchpad_speed", v.coerceIn(0.5f, 4f)).apply()

    /** Olvida el PC; el id del móvil se queda. */
    /** Olvida el PC activo (los demás se quedan) y pasa al siguiente. */
    fun forget() {
        val id = activeId ?: return
        val rest = servers.filter { it.serverId != id }
        saveServers(rest)
        sp.edit().remove("last_host_$id").remove("wol_$id").putString("active", rest.firstOrNull()?.serverId)
            .apply { if (rest.isEmpty()) remove("unlock_key") }.apply()
    }

    companion object {
        val RING_SECONDS = 5..120
        val RING_VOLUME = 10..100
    }
}
