package com.psantoss26.sysbridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

private const val NAME_MAX_BYTES = 200
private const val FALLBACK_NAME = "archivo"
private const val EXT_MAX = 16 // largo máximo (con el punto) de lo que se trata como extensión
private const val CHUNK = 256 * 1024
private const val DATA_TIMEOUT_MS = 30_000
/** Tras un error al escribir, lo que se espera el `file_result` que lo explica. */
private const val REPLY_AFTER_ERROR_MS = 5_000L

/**
 * Controles (Cc), formato (Cf, p. ej. U+202E que falsea extensiones), sustitutos sueltos (Cs) y
 * separadores de línea y párrafo (Zl, Zp): lo mismo que quita el PC.
 */
private val QUITAR = setOf(
    Character.CONTROL, Character.FORMAT, Character.SURROGATE,
    Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
).map { it.toInt() }.toSet()

private fun String.utf8Size() = toByteArray(Charsets.UTF_8).size

/**
 * Deja solo un nombre de archivo sin ruta, sin controles y que cabe en 200 bytes UTF-8 (conservando
 * la extensión); `archivo` si no queda nada. Mismas reglas que `clean_name` del PC.
 */
fun cleanName(name: String): String {
    var n = name.substringAfterLast('/')
    n = buildString {
        var i = 0
        while (i < n.length) {
            val cp = n.codePointAt(i)
            if (Character.getType(cp) !in QUITAR) appendCodePoint(cp)
            i += Character.charCount(cp)
        }
    }
    n = n.trimStart('.', ' ')
    if (n.utf8Size() > NAME_MAX_BYTES) {
        val dot = n.lastIndexOf('.')
        var root = n
        var ext = ""
        if (dot > 0) {
            val e = n.substring(dot + 1)
            if (e.codePointCount(0, e.length) + 1 <= EXT_MAX) {
                root = n.substring(0, dot)
                ext = "." + e
            }
        }
        // Se recorta la raíz por puntos de código: nunca se parte un carácter ni un par sustituto.
        while (root.isNotEmpty() && (root + ext).utf8Size() > NAME_MAX_BYTES)
            root = root.substring(0, root.offsetByCodePoints(root.length, -1))
        n = root + ext
    }
    return n.ifEmpty { FALLBACK_NAME }
}

/** Respuesta del PC a un `file_offer` del móvil: el token de la conexión de datos, o el error. */
data class OfferReply(val token: String?, val error: String?)

/**
 * Los bytes de un archivo, por una conexión TLS aparte con el token acordado en la sesión. Las dos
 * funciones bloquean (llamarlas en `Dispatchers.IO`) y cierran siempre la conexión.
 */
object FileTransfer {
    /**
     * Manda [size] bytes de [input] al PC tras su `file_accept`. Devuelve lo que contesta el PC
     * (`file_result`, o `error` como `bad_token`), aunque llegue antes de acabar de mandar.
     * Lanza `SysBridgeException("incomplete")` si [input] se acaba antes de [size] (el PC lo descarta),
     * `SysBridgeException("timeout")` si el PC no contesta o deja de recibir 30 s, o la `IOException`
     * de la red o de [input]. [onProgress] recibe los bytes enviados tras cada bloque.
     */
    fun upload(
        server: ServerConfig,
        host: String,
        id: String,
        token: String,
        size: Long,
        input: InputStream,
        onProgress: (Long) -> Unit,
    ): CommandResult = upload(server, host, id, token, size, input, DATA_TIMEOUT_MS, onProgress)

    /** [upload] con otro tiempo de espera, para probar el vigilante sin esperar 30 s. */
    internal fun upload(
        server: ServerConfig,
        host: String,
        id: String,
        token: String,
        size: Long,
        input: InputStream,
        timeoutMs: Int,
        onProgress: (Long) -> Unit,
    ): CommandResult {
        val conn = openData(server, host, id, token, timeoutMs)
        try {
            val sent = AtomicLong()
            // El vigilante cortó porque el PC dejó de recibir: la escritura fallida es por eso.
            val stalled = AtomicBoolean()
            // Un hilo lee la respuesta mientras se manda: el PC puede contestar con un error a mitad.
            // También vigila: mientras se manda el PC calla, pero si entre dos esperas del lector no
            // ha salido ni un byte, el PC ya no recibe (suspendido sin cerrar el TCP) y la escritura
            // se quedaría bloqueada hasta que el sistema diera la conexión por muerta (~15 min).
            val reply = CompletableFuture<JsonObject>()
            thread(isDaemon = true, name = "sysbridge-upload-$id") {
                try {
                    var seen = sent.get()
                    while (true) {
                        try {
                            reply.complete(conn.read())
                            break
                        } catch (_: SocketTimeoutException) {
                            val now = sent.get()
                            if (now == seen) {
                                stalled.set(true)
                                conn.abort()
                                throw SysBridgeException("timeout", "El PC dejó de recibir")
                            }
                            seen = now
                        }
                    }
                } catch (e: Throwable) {
                    reply.completeExceptionally(e)
                }
            }
            val sha = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(CHUNK)
            try {
                while (sent.get() < size && !reply.isDone) {
                    val want = minOf(CHUNK.toLong(), size - sent.get()).toInt()
                    val n = input.readFully(buf, want)
                    if (n < want) throw SysBridgeException("incomplete", "El archivo se acabó antes de tiempo")
                    sha.update(buf, 0, n)
                    conn.writeBytes(buf, 0, n)
                    onProgress(sent.addAndGet(n.toLong()))
                }
                if (!reply.isDone) conn.send(buildJsonObject {
                    put("type", "file_end"); put("sha256", sha.digest().toHex())
                })
            } catch (e: IOException) {
                if (e is SysBridgeException) throw e
                if (stalled.get()) throw SysBridgeException("timeout", "El PC dejó de recibir")
                // Si el PC cortó tras contestar (error, o bad_token), su respuesta dice por qué.
                val why = try {
                    reply.get(REPLY_AFTER_ERROR_MS, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    if (stalled.get()) throw SysBridgeException("timeout", "El PC dejó de recibir")
                    throw e
                }
                return result(why)
            }
            return try {
                result(reply.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS))
            } catch (_: TimeoutException) {
                throw SysBridgeException("timeout", "El PC no contestó")
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        } finally {
            conn.close()
        }
    }

    /**
     * Baja [size] bytes del PC a [output] tras su `file_offer`, comprueba la huella y contesta.
     * Devuelve `ok` si todo cuadra; antes de contestarlo hace `flush()` de [output], que debe dejar
     * el archivo a salvo. Lanza `SysBridgeException("bad_hash")` (tras intentar contestar
     * `file_result` con `bad_hash`) si la huella no cuadra; `SysBridgeException("write_failed")` si
     * [output] falla (al acabar, tras contestarlo al PC); `SysBridgeException` con `bad_token`,
     * `closed` (el PC cortó: descartar lo recibido) o `protocol`; o la `IOException` de la red.
     * [onProgress] recibe los bytes recibidos tras cada bloque.
     */
    fun download(
        server: ServerConfig,
        host: String,
        id: String,
        token: String,
        size: Long,
        output: OutputStream,
        onProgress: (Long) -> Unit,
    ): CommandResult {
        val conn = openData(server, host, id, token)
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(CHUNK)
            // Lo primero que llega, por si es el `error` del PC (token no válido) y no el archivo.
            val head = ByteArrayOutputStream()
            var got = 0L
            while (got < size) {
                val n = conn.readBytes(buf, 0, minOf(CHUNK.toLong(), size - got).toInt())
                if (n < 0) {
                    pcError(head.toByteArray())?.let { throw it }
                    throw SysBridgeException("closed", "El PC cortó la transferencia")
                }
                if (head.size() < 1024) head.write(buf, 0, minOf(n, 1024 - head.size()))
                sha.update(buf, 0, n)
                try {
                    output.write(buf, 0, n)
                } catch (e: IOException) {
                    // El PC aún está mandando y no espera respuesta: basta con cortar.
                    throw SysBridgeException("write_failed", "No se pudo guardar el archivo: ${e.message}")
                }
                got += n
                onProgress(got)
            }
            val end = conn.read()
            if (end.type == "error" && got == 0L)
                throw SysBridgeException(end.str("code") ?: "error", end.str("message") ?: "El PC rechazó la transferencia")
            if (end.type != "file_end") throw SysBridgeException("protocol", "Esperaba el final del archivo")
            if (end.str("sha256")?.lowercase() != sha.digest().toHex()) {
                // Si el PC ya cortó, el código sigue siendo el de la huella, no el del envío.
                runCatching { conn.send(fileResult("bad_hash")) }
                throw SysBridgeException("bad_hash", "El archivo llegó dañado")
            }
            try {
                output.flush()
            } catch (e: IOException) {
                runCatching { conn.send(fileResult("write_failed")) }
                throw SysBridgeException("write_failed", "No se pudo guardar el archivo: ${e.message}")
            }
            conn.send(fileResult(null))
            awaitPeerClose(conn)
            return CommandResult(true, null, null)
        } finally {
            conn.close()
        }
    }

    /**
     * Tras mandar el resultado, deja que cierre el PC primero. Si el móvil cierra con datos del PC
     * sin leer (p. ej. tickets de sesión de TLS 1.3), Linux corta con RST y el PC puede perder el
     * `file_result` que aún no había leído: el archivo llegaba bien y el PC decía «no conectado».
     */
    private fun awaitPeerClose(conn: LineConnection) {
        runCatching {
            conn.setReadTimeout(2_000)
            val sink = ByteArray(4096)
            var budget = 64 * 1024
            while (budget > 0) {
                val n = conn.readBytes(sink, 0, sink.size)
                if (n < 0) break
                budget -= n
            }
        }
    }

    private fun openData(
        server: ServerConfig,
        host: String,
        id: String,
        token: String,
        timeoutMs: Int = DATA_TIMEOUT_MS,
    ): LineConnection {
        val conn = LineConnection.open(host, server.port, server.fingerprint)
        try {
            conn.setReadTimeout(timeoutMs)
            conn.send(buildJsonObject { put("type", "file_data"); put("id", id); put("token", token) })
            return conn
        } catch (e: Throwable) {
            conn.close()
            throw e
        }
    }

    private fun fileResult(error: String?) = buildJsonObject {
        put("type", "file_result"); put("ok", error == null)
        error?.let { put("error", it) }
    }

    private fun result(msg: JsonObject): CommandResult = when (msg.type) {
        "file_result" -> {
            val ok = msg.bool("ok") == true
            CommandResult(ok, if (ok) null else msg.str("error") ?: "cancelled", null)
        }
        "error" -> CommandResult(false, msg.str("code") ?: "error", null)
        else -> throw SysBridgeException("protocol", "Respuesta inesperada: ${msg.type}")
    }

    /** Si los bytes recibidos antes del corte son una línea `error` del PC, esa excepción. */
    private fun pcError(head: ByteArray): SysBridgeException? {
        val text = head.toString(Charsets.UTF_8)
        if (!text.endsWith("\n")) return null
        val msg = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (msg?.type != "error") return null
        return SysBridgeException(msg.str("code") ?: "error", msg.str("message") ?: "El PC rechazó la transferencia")
    }

    private fun InputStream.readFully(buf: ByteArray, len: Int): Int {
        var n = 0
        while (n < len) {
            val r = read(buf, n, len - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}
