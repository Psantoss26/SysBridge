package com.psantoss26.sysbridge.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.nio.ByteBuffer

/** `stream_request` del PC: quiere ver la pantalla (o, más adelante, la cámara). */
data class StreamRequest(
    val id: String,
    val kind: String,
    val token: String,
    /** Lado mayor de la imagen, en píxeles. */
    val maxSize: Int,
    val fps: Int,
    val bitrate: Int,
    /** Solo la cámara: `back` o `front`. */
    val facing: String = "back",
) {
    companion object {
        fun parse(msg: JsonObject): StreamRequest? {
            val id = msg.str("id") ?: return null
            val token = msg.str("token") ?: return null
            return StreamRequest(
                id = id,
                kind = msg.str("kind") ?: "screen",
                token = token,
                maxSize = (msg.int("max_size") ?: 1080).coerceIn(240, 2560),
                fps = (msg.int("fps") ?: 30).coerceIn(5, 60),
                bitrate = (msg.int("bitrate") ?: 6_000_000).coerceIn(500_000, 20_000_000),
                facing = if (msg.str("facing") == "front") "front" else "back",
            )
        }
    }
}

/** Lo que el PC manda por el canal de pantalla: entrada para el móvil y órdenes del stream. */
sealed interface StreamCommand {
    /** Un dedo: `down`, `move`, `up` o `cancel`; coordenadas de 0 a 1 sobre la imagen. */
    data class Pointer(val action: String, val x: Float, val y: Float) : StreamCommand
    /** Rueda: desplazamiento como fracción de la pantalla (de -1 a 1). */
    data class Scroll(val x: Float, val y: Float, val dx: Float, val dy: Float) : StreamCommand
    data class Key(val key: String) : StreamCommand
    data class Text(val text: String) : StreamCommand
    data object Keyframe : StreamCommand
    data class Bitrate(val bps: Int) : StreamCommand
    data object Stop : StreamCommand

    companion object {
        val POINTER = setOf("down", "move", "up", "cancel")
        val KEYS = setOf(
            "back", "home", "recents", "notifications", "quick_settings", "lock", "screenshot", "power_dialog",
            "enter", "backspace", "delete", "tab", "escape", "left", "right", "up", "down",
        )

        private fun JsonObject.unit(key: String, lo: Double = 0.0): Float? =
            num(key)?.takeIf { it.isFinite() && it in lo..1.0 }?.toFloat()

        /** `null` si no se entiende o se sale de rango (el daemon ya lo filtra; esto es por si acaso). */
        fun parse(msg: JsonObject): StreamCommand? = when (msg.type) {
            "keyframe" -> Keyframe
            "stop" -> Stop
            "bitrate" -> msg.int("bps")?.takeIf { it in 500_000..20_000_000 }?.let(::Bitrate)
            "input" -> when (val kind = msg.str("kind")) {
                in POINTER -> {
                    val x = msg.unit("x")
                    val y = msg.unit("y")
                    if (x != null && y != null) Pointer(kind!!, x, y) else null
                }
                "scroll" -> {
                    val x = msg.unit("x")
                    val y = msg.unit("y")
                    val dx = msg.unit("dx", -1.0) ?: if (msg["dx"] == null) 0f else null
                    val dy = msg.unit("dy", -1.0) ?: if (msg["dy"] == null) 0f else null
                    if (x != null && y != null && dx != null && dy != null) Scroll(x, y, dx, dy) else null
                }
                "key" -> msg.str("key")?.takeIf { it in KEYS }?.let(::Key)
                "text" -> msg.str("text")?.takeIf { it.isNotEmpty() && it.length <= 1000 }?.let(::Text)
                else -> null
            }
            else -> null
        }
    }
}

/**
 * El canal de datos de un stream (conexión TLS aparte, como la de un archivo). El móvil escribe
 * paquetes binarios (cabecera de 14 bytes) y lee órdenes del PC en líneas JSON.
 */
class StreamChannel private constructor(private val conn: LineConnection) : Closeable {
    private val header = ByteBuffer.allocate(HEADER_SIZE)
    private val lock = Any()

    /** Datos de la imagen: `{"codec":"h264","width","height","control","secure"}`. */
    fun sendMeta(meta: JsonObject) {
        val body = meta.toString().toByteArray()
        sendPacket(META, 0, 0, body, 0, body.size)
    }

    /** Un trozo de H.264 Annex-B tal cual sale del codificador. Seguro entre hilos. */
    fun sendVideo(data: ByteArray, off: Int, len: Int, key: Boolean, config: Boolean, ptsUs: Long) {
        val flags = (if (key) FLAG_KEY else 0) or (if (config) FLAG_CONFIG else 0)
        sendPacket(VIDEO, flags, ptsUs, data, off, len)
    }

    private fun sendPacket(type: Int, flags: Int, ptsUs: Long, data: ByteArray, off: Int, len: Int) {
        require(len in 0..MAX_PACKET) { "paquete demasiado grande: $len" }
        synchronized(lock) {
            header.clear()
            header.put(type.toByte()).put(flags.toByte()).putLong(ptsUs).putInt(len)
            conn.writeBytes(header.array(), 0, HEADER_SIZE)
            conn.writeBytes(data, off, len)
            conn.flush()
        }
    }

    /**
     * Bloquea hasta la siguiente orden del PC. `null` si el canal se cerró (el PC dejó de mirar o se
     * cortó la red). Lo que no se entiende se salta. Un `error` del PC (token no válido) se lanza.
     */
    fun nextCommand(): StreamCommand? {
        while (true) {
            val msg = try {
                conn.read()
            } catch (e: SysBridgeException) {
                if (e.code == "closed" || e.code == "io") return null
                throw e
            } catch (e: java.io.IOException) {
                return null
            }
            if (msg.type == "error") throw SysBridgeException(msg.str("code") ?: "error", msg.str("message") ?: "")
            StreamCommand.parse(msg)?.let { return it }
        }
    }

    /** Corta en el acto (aunque otro hilo esté escribiendo). */
    override fun close() = conn.abort()

    companion object {
        const val META = 0
        const val VIDEO = 1
        const val FLAG_KEY = 1
        const val FLAG_CONFIG = 2
        const val HEADER_SIZE = 14
        const val MAX_PACKET = 4 * 1024 * 1024

        /** Abre el canal de [req] con el PC de la sesión ([host] es el mismo que el de la sesión). */
        fun open(server: ServerConfig, host: String, req: StreamRequest, timeoutMs: Int = 4000): StreamChannel {
            val conn = LineConnection.open(host, server.port, server.fingerprint, timeoutMs)
            try {
                conn.send(buildJsonObject {
                    put("type", "channel_open"); put("kind", "stream"); put("id", req.id); put("token", req.token)
                })
                conn.setReadTimeout(0) // las órdenes llegan cuando el PC quiere
                return StreamChannel(conn)
            } catch (e: Throwable) {
                conn.close()
                throw e
            }
        }
    }
}

/** Respuestas del móvil en la sesión. */
fun streamReject(id: String, error: String) = buildJsonObject {
    put("type", "stream_reject"); put("id", id); put("error", error)
}
