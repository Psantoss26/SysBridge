package com.psantoss26.sysbridge.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val PING_EVERY_MS = 20_000L
private const val READ_TIMEOUT_MS = 70_000

/** Sesión autenticada con un PC. Se crea con [SysBridge.pair] o [SysBridge.connect]. */
class Session internal constructor(
    private val conn: LineConnection,
    val server: ServerConfig,
    val deviceId: String,
    /** Mensaje `welcome`: `server` (datos fijos del PC), `unlock_enabled`, `capabilities` y `permissions`. */
    val welcome: JsonObject,
) {
    val host: String get() = conn.host
    val serverInfo: JsonObject get() = welcome.obj("server") ?: JsonObject(emptyMap())
    val unlockEnabled: Boolean get() = welcome.bool("unlock_enabled") == true

    /** Lo que sabe hacer el PC. Vacío si es un daemon anterior a las capacidades. */
    val capabilities: Set<String> = welcome.arr("capabilities").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()

    /** Permisos de este móvil en el PC (`power`, `media`, `share`, `find`, `files`); lo que no venga, permitido. */
    val permissions: Map<String, Boolean> = parsePermissions(welcome.obj("permissions"))

    private val pending = ConcurrentHashMap<String, CompletableDeferred<CommandResult>>()

    /** Ofertas de archivo del móvil que esperan `file_accept` o `file_reject`, por id. */
    private val offers = ConcurrentHashMap<String, CompletableDeferred<OfferReply>>()

    suspend fun send(msg: JsonObject) = withContext(Dispatchers.IO) { conn.send(msg) }

    /**
     * Lee mensajes hasta que se corte la conexión (lanza la excepción) o se cancele la corrutina
     * (cierra el socket). Responde a los `command_result` y manda `ping` cada 20 s.
     *
     * Un `file_accept`/`file_reject` con oferta pendiente contesta a [offerFile]; sin ella (ya
     * resuelta o desconocida) va a [onMessage]: el PC puede retirar con `file_reject` una oferta que
     * ya aceptó, si se acaba antes de abrir la conexión de datos, y la app debe cancelar la subida.
     */
    suspend fun run(onMessage: suspend (JsonObject) -> Unit) {
        try {
            coroutineScope {
                // La lectura bloqueante no atiende a la cancelación: cerrar el socket la despierta.
                launch {
                    try {
                        awaitCancellation()
                    } finally {
                        conn.close()
                    }
                }
                launch {
                    while (isActive) {
                        delay(PING_EVERY_MS)
                        send(buildJsonObject { put("type", "ping"); put("t", System.currentTimeMillis()) })
                    }
                }
                conn.setReadTimeout(READ_TIMEOUT_MS)
                while (true) {
                    val msg = withContext(Dispatchers.IO) { conn.read() }
                    currentCoroutineContext().ensureActive()
                    when (msg.type) {
                        "pong" -> Unit
                        "command_result" -> pending.remove(msg.str("id"))?.complete(
                            CommandResult(msg.bool("ok") == true, msg.str("error"), msg.obj("data"))
                        )
                        "file_accept", "file_reject" -> {
                            val offer = msg.str("id")?.let { offers.remove(it) }
                            if (offer == null) onMessage(msg)
                            else offer.complete(offerReply(msg))
                        }
                        else -> onMessage(msg)
                    }
                }
            }
        } finally {
            conn.close()
            pending.values.forEach { it.complete(CommandResult(false, "disconnected", null)) }
            pending.clear()
            offers.values.forEach { it.complete(OfferReply(null, "disconnected")) }
            offers.clear()
        }
    }

    private fun offerReply(msg: JsonObject): OfferReply {
        if (msg.type == "file_reject") return OfferReply(null, msg.str("error") ?: "cancelled")
        val token = msg.str("token") ?: return OfferReply(null, "protocol")
        return OfferReply(token, null)
    }

    /**
     * Ofrece un archivo al PC y espera su respuesta. Con `token`, subirlo con [FileTransfer.upload]
     * antes de 60 s; si no, `error` (`forbidden`, `busy`, `no_session`, `no_space`…, o `timeout` y
     * `disconnected` locales). Necesita que [run] esté leyendo. [id]: `[A-Za-z0-9_-]{1,64}`; si ya
     * hay una oferta pendiente con ese id, `busy` sin mandar nada.
     */
    suspend fun offerFile(id: String, name: String, size: Long, mime: String?, timeoutMs: Long = 30_000): OfferReply {
        val reply = CompletableDeferred<OfferReply>()
        if (offers.putIfAbsent(id, reply) != null) return OfferReply(null, "busy")
        return try {
            send(buildJsonObject {
                put("type", "file_offer"); put("id", id); put("name", name); put("size", size)
                mime?.let { put("mime", it) }
            })
            withTimeout(timeoutMs) { reply.await() }
        } catch (e: TimeoutCancellationException) {
            OfferReply(null, "timeout")
        } catch (e: IOException) {
            OfferReply(null, "disconnected")
        } finally {
            offers.remove(id, reply)
        }
    }

    /** Rechaza un `file_offer` del PC (`no_space`, `cancelled`…: `[a-z_]{1,32}`). */
    suspend fun rejectFile(id: String, error: String) = send(buildJsonObject {
        put("type", "file_reject"); put("id", id); put("error", error)
    })

    /**
     * Orden al PC (`lock`, `notify`, `media`…). Necesita que [run] esté leyendo. Reenviar con el
     * mismo [id] tras reconectar no repite el efecto: el PC recuerda las órdenes recientes.
     */
    suspend fun command(
        action: String,
        args: JsonObject = JsonObject(emptyMap()),
        timeoutMs: Long = 15_000,
        id: String = newCommandId(),
    ): CommandResult {
        val result = CompletableDeferred<CommandResult>()
        pending[id] = result
        return try {
            send(buildJsonObject {
                put("type", "command"); put("id", id); put("action", action); put("args", args)
            })
            withTimeout(timeoutMs) { result.await() }
        } catch (e: TimeoutCancellationException) {
            CommandResult(false, "timeout", null)
        } catch (e: IOException) {
            CommandResult(false, "disconnected", null)
        } finally {
            pending.remove(id)
        }
    }

    suspend fun subscribeMetrics(on: Boolean) = subscribe("metrics", on)

    /** `metrics` (cada 2 s) o `media` (lo que suena en el PC, cuando cambia). */
    suspend fun subscribe(topic: String, on: Boolean) = send(buildJsonObject {
        put("type", if (on) "subscribe" else "unsubscribe")
        putJsonArray("topics") { add(JsonPrimitive(topic)) }
    })

    suspend fun phoneState(battery: Int?, charging: Boolean?, network: String?, wifi: String?) = send(buildJsonObject {
        put("type", "phone_state")
        battery?.let { put("battery", it) }
        charging?.let { put("charging", it) }
        network?.let { put("network", it) }
        wifi?.let { put("wifi", it) }
    })

    suspend fun approveUnlock(requestId: String, signature: ByteArray) = send(buildJsonObject {
        put("type", "unlock_response"); put("id", requestId); put("signature", signature.b64())
    })

    suspend fun denyUnlock(requestId: String) = send(buildJsonObject {
        put("type", "unlock_response"); put("id", requestId); put("denied", true)
    })

    /** El PC olvida este móvil y cierra la conexión. */
    suspend fun unpair() = send(buildJsonObject { put("type", "unpair") })

    fun close() = conn.close()

    companion object {
        fun newCommandId(): String = UUID.randomUUID().toString().replace("-", "").take(12)

        fun parsePermissions(o: JsonObject?): Map<String, Boolean> =
            PERMISSIONS.associateWith { o?.bool(it) ?: true }
    }
}

/** Permisos que el PC puede retirar a cada móvil, y la orden de cada uno. */
val PERMISSIONS = listOf("power", "power_off", "media", "share", "find", "processes", "macros", "files", "pc_input")

fun permissionFor(action: String): String? = when (action) {
    "lock", "suspend" -> "power"
    "power" -> "power_off"
    "media", "volume" -> "media"
    "notify", "open_url", "clipboard_set" -> "share"
    "find_pc" -> "find"
    "process_kill" -> "processes"
    "macro_run" -> "macros"
    else -> null
}

object SysBridge {
    /**
     * Empareja con el PC del QR y deja la sesión abierta. [unlockKey] es la clave que solo firma
     * tras la huella; `null` si el móvil no tiene biometría fuerte.
     */
    suspend fun pair(
        info: PairInfo,
        device: DeviceInfo,
        identity: Signer,
        unlockKey: ByteArray?,
        appVersion: String,
        hosts: List<String> = info.server.hosts,
        capabilities: List<String> = emptyList(),
    ): Session = withContext(Dispatchers.IO) {
        val conn = open(info.server, hosts)
        try {
            conn.send(buildJsonObject {
                put("type", "pair")
                put("token", info.token)
                putJsonObject("device") {
                    put("id", device.id); put("name", device.name); put("model", device.model); put("os", device.os)
                }
                put("identity_key", identity.publicKey.b64())
                put("unlock_key", unlockKey?.b64()?.let(::JsonPrimitive) ?: JsonNull)
                put("app_version", appVersion)
            })
            val reply = conn.read()
            when (reply.type) {
                "pair_ok" -> Unit
                "error" -> throw SysBridgeException(reply.str("code") ?: "error", pairError(reply.str("code"), reply.str("message")))
                else -> throw SysBridgeException("protocol", "Respuesta inesperada: ${reply.type}")
            }
            val server = info.server.copy(
                name = reply.str("name") ?: info.server.name,
                user = reply.str("user") ?: info.server.user,
                hosts = (listOf(conn.host) + info.server.hosts).distinct(),
            )
            authenticate(conn, server, device.id, identity, appVersion, capabilities)
        } catch (e: Throwable) {
            conn.close()
            throw e
        }
    }

    /** Conecta con un PC ya emparejado probando [hosts] en orden. */
    suspend fun connect(
        server: ServerConfig,
        deviceId: String,
        identity: Signer,
        appVersion: String,
        hosts: List<String> = server.hosts,
        capabilities: List<String> = emptyList(),
    ): Session = withContext(Dispatchers.IO) {
        val conn = open(server, hosts)
        try {
            authenticate(conn, server, deviceId, identity, appVersion, capabilities)
        } catch (e: Throwable) {
            conn.close()
            throw e
        }
    }

    private fun open(server: ServerConfig, hosts: List<String>): LineConnection {
        if (hosts.isEmpty()) throw SysBridgeException("no_hosts", "No hay ninguna dirección del PC")
        var last: Exception? = null
        for (h in hosts.distinct()) {
            try {
                return LineConnection.open(h, server.port, server.fingerprint)
            } catch (e: SysBridgeException) {
                throw e // huella incorrecta: no se prueba en otras direcciones
            } catch (e: Exception) {
                last = e
            }
        }
        throw SysBridgeException("unreachable", "No se encuentra el PC (${last?.message ?: "sin respuesta"})")
    }

    private fun authenticate(
        conn: LineConnection,
        server: ServerConfig,
        deviceId: String,
        identity: Signer,
        appVersion: String,
        capabilities: List<String>,
    ): Session {
        conn.send(buildJsonObject {
            put("type", "hello"); put("device_id", deviceId); put("app_version", appVersion)
            putJsonArray("capabilities") { capabilities.forEach { add(JsonPrimitive(it)) } }
        })
        val ch = conn.read()
        if (ch.type == "error") throw SysBridgeException(ch.str("code") ?: "error", ch.str("message") ?: "Rechazado")
        val nonce = ch.str("nonce")
        if (ch.type != "challenge" || nonce == null) throw SysBridgeException("protocol", "Esperaba el reto del PC")
        if (ch.str("server_id") != server.serverId) throw SysBridgeException("wrong_server", "Este no es el PC emparejado")
        val sig = identity.sign(authPayload(server.serverId, deviceId, nonce))
        conn.send(buildJsonObject { put("type", "auth"); put("signature", sig.b64()) })
        val w = conn.read()
        when (w.type) {
            "welcome" -> return Session(conn, server, deviceId, w)
            "error" -> throw SysBridgeException(w.str("code") ?: "error", authError(w.str("code"), w.str("message")))
            else -> throw SysBridgeException("protocol", "Respuesta inesperada: ${w.type}")
        }
    }

    private fun pairError(code: String?, message: String?) = when (code) {
        "bad_token" -> "El QR no es válido o ya se usó"
        "expired" -> "El QR ha caducado: genera otro en el PC"
        "rate_limited" -> "Demasiados intentos: espera un poco"
        "bad_key" -> "El PC no aceptó las claves del móvil"
        else -> message ?: "El PC rechazó el emparejado"
    }

    private fun authError(code: String?, message: String?) = when (code) {
        "unknown_device" -> "El PC ya no reconoce este móvil: vuelve a emparejarlo"
        "bad_signature" -> "La firma del móvil no es válida"
        "rate_limited" -> "Demasiados intentos: espera un poco"
        else -> message ?: "El PC rechazó la conexión"
    }
}
