package com.psantoss26.sysbridge

import android.content.Context
import com.psantoss26.sysbridge.core.ServerConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Lo poco que guarda la app: el PC emparejado y el id de este móvil. Las claves van en el Keystore. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("sysbridge", Context.MODE_PRIVATE)

    val deviceId: String
        get() = sp.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            sp.edit().putString("device_id", it).apply()
        }

    var server: ServerConfig?
        get() = sp.getString("server", null)?.let {
            runCatching { ServerConfig.fromJson(Json.parseToJsonElement(it).jsonObject) }.getOrNull()
        }
        set(v) = sp.edit().putString("server", v?.toJson()?.toString()).apply()

    /** Última dirección que funcionó: se prueba primero. */
    var lastHost: String?
        get() = sp.getString("last_host", null)
        set(v) = sp.edit().putString("last_host", v).apply()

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

    /** Copiar en el móvil lo que se copia en el PC (si el PC lo manda). */
    var clipboardReceive: Boolean
        get() = sp.getBoolean("clipboard_receive", true)
        set(v) = sp.edit().putBoolean("clipboard_receive", v).apply()

    /** Interfaces del PC para encenderlo por la red (Wake-on-LAN), tal como llegan en el welcome. */
    var wol: List<com.psantoss26.sysbridge.core.WakeOnLan.Target>
        get() = sp.getString("wol", null)?.let {
            runCatching {
                com.psantoss26.sysbridge.core.WakeOnLan.parseTargets(
                    kotlinx.serialization.json.buildJsonObject { put("wol", Json.parseToJsonElement(it)) })
            }.getOrNull()
        }.orEmpty()
        set(v) = sp.edit().putString("wol", com.psantoss26.sysbridge.core.WakeOnLan.targetsToJson(v).toString()).apply()

    /** Sensibilidad del touchpad (multiplica el movimiento del dedo). */
    var touchpadSpeed: Float
        get() = sp.getFloat("touchpad_speed", 1.6f).coerceIn(0.5f, 4f)
        set(v) = sp.edit().putFloat("touchpad_speed", v.coerceIn(0.5f, 4f)).apply()

    /** Olvida el PC; el id del móvil se queda. */
    fun forget() = sp.edit().remove("server").remove("last_host").remove("unlock_key").remove("wol").apply()

    companion object {
        val RING_SECONDS = 5..120
        val RING_VOLUME = 10..100
    }
}
