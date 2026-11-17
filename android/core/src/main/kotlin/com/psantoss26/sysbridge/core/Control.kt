package com.psantoss26.sysbridge.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/** El móvil como ratón y teclado del PC: los mensajes `pc_input` (sin respuesta). */
object PcInput {
    val KEYS = setOf(
        "Escape", "Tab", "Return", "BackSpace", "Delete", "Insert", "Home", "End", "Page_Up", "Page_Down",
        "Left", "Right", "Up", "Down", "space", "Print",
    ) + (1..12).map { "F$it" }

    fun move(dx: Float, dy: Float) = msg("move") { put("dx", dx.coerceIn(-2000f, 2000f)); put("dy", dy.coerceIn(-2000f, 2000f)) }

    fun scroll(dx: Float, dy: Float) = msg("scroll") { put("dx", dx.coerceIn(-50f, 50f)); put("dy", dy.coerceIn(-50f, 50f)) }

    /** [button]: `left`, `right` o `middle`; [state]: `down`, `up` o `click`. */
    fun button(button: String, state: String = "click") = msg("button") { put("button", button); put("state", state) }

    /** Una tecla con nombre ([KEYS]) o un carácter, con modificadores (`ctrl`, `alt`, `shift`, `super`). */
    fun key(key: String, mods: Collection<String> = emptyList()) = msg("key") {
        put("key", key)
        putJsonArray("mods") { mods.forEach { add(JsonPrimitive(it)) } }
    }

    fun text(text: String) = msg("text") { put("text", text.take(1000)) }

    private inline fun msg(kind: String, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", "pc_input"); put("kind", kind); body()
    }
}

/** Una macro definida en el PC (lo que ve el móvil: sin la orden). */
data class Macro(val id: String, val name: String, val icon: String, val confirm: Boolean) {
    companion object {
        fun parseList(msg: JsonObject): List<Macro> = msg.arr("macros").mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = o.str("id") ?: return@mapNotNull null
            Macro(id, o.str("name") ?: id, o.str("icon") ?: "", o.bool("confirm") == true)
        }
    }
}

/** Lo que suena en el PC (`media_state`). Tiempos en microsegundos. */
data class MediaState(
    val players: List<Pair<String, String>>,
    val player: String?,
    val title: String,
    val artist: String,
    val album: String,
    /** JPEG en base64, o `null`. */
    val art: String?,
    val length: Long,
    val position: Long,
    val playing: Boolean,
    val canSeek: Boolean,
    val canNext: Boolean,
    val canPrev: Boolean,
    /** Reloj del móvil (ms) cuando llegó: con él se adelanta la posición mientras suena. */
    val receivedAtMs: Long,
) {
    /** Posición estimada ahora, sin pasarse de la duración. */
    fun positionAt(nowMs: Long): Long {
        val p = if (playing) position + (nowMs - receivedAtMs) * 1000 else position
        return if (length > 0) p.coerceIn(0, length) else p.coerceAtLeast(0)
    }

    companion object {
        /** `null` si no hay ningún reproductor. */
        fun parse(msg: JsonObject, nowMs: Long): MediaState? {
            val players = msg.arr("players").mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val id = o.str("id") ?: return@mapNotNull null
                id to (o.str("name") ?: id)
            }
            val a = msg.obj("active") ?: return null
            return MediaState(
                players = players,
                player = a.str("player"),
                title = a.str("title") ?: "",
                artist = a.str("artist") ?: "",
                album = a.str("album") ?: "",
                art = a.str("art"),
                length = a.long("length") ?: 0,
                position = a.long("position") ?: 0,
                playing = a.bool("playing") == true,
                canSeek = a.bool("can_seek") == true,
                canNext = a.bool("can_next") == true,
                canPrev = a.bool("can_prev") == true,
                receivedAtMs = nowMs,
            )
        }
    }
}

/** Encender el PC por la red (Wake-on-LAN). */
object WakeOnLan {
    data class Target(val mac: String, val broadcast: String?)

    fun parseTargets(server: JsonObject): List<Target> = server.arr("wol").mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val mac = o.str("mac")?.takeIf { MAC.matches(it) } ?: return@mapNotNull null
        Target(mac.lowercase(), o.str("broadcast"))
    }

    fun targetsToJson(targets: List<Target>) = JsonArray(targets.map { t ->
        buildJsonObject { put("mac", t.mac); t.broadcast?.let { put("broadcast", it) } }
    })

    private val MAC = Regex("^[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}$")

    /** El paquete mágico: seis 0xFF y la MAC dieciséis veces. */
    fun magicPacket(mac: String): ByteArray {
        require(MAC.matches(mac)) { "MAC no válida: $mac" }
        val m = mac.split(':').map { it.toInt(16).toByte() }
        return ByteArray(6) { 0xFF.toByte() } + List(16) { m }.flatten().toByteArray()
    }

    /** Manda el paquete a la difusión de cada red y a 255.255.255.255 (puertos 9 y 7). Bloquea: llamar en IO. */
    fun wake(targets: List<Target>): Int {
        var sent = 0
        DatagramSocket().use { sock ->
            sock.broadcast = true
            for (t in targets) {
                val data = magicPacket(t.mac)
                for (addr in listOfNotNull(t.broadcast, "255.255.255.255").distinct()) for (port in listOf(9, 7)) {
                    runCatching {
                        sock.send(DatagramPacket(data, data.size, InetAddress.getByName(addr), port))
                        sent++
                    }
                }
            }
        }
        return sent
    }
}
