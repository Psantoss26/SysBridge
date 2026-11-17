package com.psantoss26.sysbridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

private const val MAX_LINE = 8 * 1024 * 1024

/**
 * Acepta solo el certificado cuyo SHA-256 viene en el QR. No hay CA ni nombre de host:
 * el PC usa un certificado autofirmado y la confianza sale del emparejado en persona.
 */
class PinningTrustManager(private val fingerprint: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("sin certificado")
        if (sha256Hex(leaf.encoded) != fingerprint.lowercase())
            throw CertificateException("la huella del certificado del PC no coincide")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("no se aceptan clientes")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

fun sha256Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

/** Una conexión TLS con el PC: un objeto JSON por línea. Las lecturas son bloqueantes. */
class LineConnection private constructor(
    private val socket: SSLSocket,
    /** El TCP de debajo: cerrarlo despierta al momento una escritura bloqueada (ver [abort]). */
    private val raw: Socket,
    val host: String,
) {
    private val input = BufferedInputStream(socket.inputStream, 64 * 1024)
    private val output: OutputStream = socket.outputStream
    private val writeLock = Any()

    @Volatile
    var closed = false
        private set

    fun send(msg: JsonObject) {
        val bytes = (msg.toString() + "\n").toByteArray()
        synchronized(writeLock) {
            output.write(bytes)
            output.flush()
        }
    }

    /** Siguiente mensaje; `SysBridgeException("closed")` si el PC cierra. */
    fun read(): JsonObject {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw SysBridgeException("closed", "El PC cerró la conexión")
            if (b == '\n'.code) break
            if (buf.size() >= MAX_LINE) throw SysBridgeException("too_big", "Mensaje demasiado grande")
            buf.write(b)
        }
        return try {
            Json.parseToJsonElement(buf.toString(Charsets.UTF_8)).jsonObject
        } catch (e: Exception) {
            throw SysBridgeException("bad_message", "Mensaje no válido del PC")
        }
    }

    /**
     * Bytes en crudo (conexión de datos de un archivo). Van por el mismo flujo que las líneas, sin
     * vaciarlo: [flush] tras el último bloque.
     */
    fun writeBytes(buf: ByteArray, off: Int, len: Int) {
        synchronized(writeLock) { output.write(buf, off, len) }
    }

    fun flush() {
        synchronized(writeLock) { output.flush() }
    }

    /**
     * Lee hasta [len] bytes en crudo del mismo búfer que las líneas (los bytes de un archivo llegan
     * justo detrás de una). Devuelve cuántos leyó, o -1 si el PC cerró.
     */
    fun readBytes(buf: ByteArray, off: Int, len: Int): Int = input.read(buf, off, len)

    /** Tiempo máximo sin recibir nada antes de dar la conexión por muerta. */
    fun setReadTimeout(ms: Int) {
        socket.soTimeout = ms
    }

    fun close() {
        closed = true
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    /**
     * Corta la conexión aunque otro hilo esté bloqueado escribiendo. [close] sobre TLS intenta mandar
     * el aviso de cierre y espera a que acabe esa escritura, que con el PC dormido no acaba nunca;
     * cerrar antes el TCP la despierta con un error.
     */
    fun abort() {
        closed = true
        try {
            raw.close()
        } catch (_: IOException) {
        }
        close()
    }

    companion object {
        fun open(host: String, port: Int, fingerprint: String, timeoutMs: Int = 4000): LineConnection {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(PinningTrustManager(fingerprint)), SecureRandom())
            val raw = Socket()
            try {
                raw.keepAlive = true
                raw.tcpNoDelay = true
                raw.connect(InetSocketAddress(host, port), timeoutMs)
                val ssl = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
                ssl.soTimeout = timeoutMs
                ssl.startHandshake()
                return LineConnection(ssl, raw, host)
            } catch (e: Exception) {
                try {
                    raw.close()
                } catch (_: IOException) {
                }
                if (e is javax.net.ssl.SSLHandshakeException && e.findCause<CertificateException>() != null)
                    throw SysBridgeException("bad_fingerprint", "El certificado del PC no es el del emparejado")
                throw e
            }
        }
    }
}

private inline fun <reified T : Throwable> Throwable.findCause(): T? {
    var c: Throwable? = this
    while (c != null) {
        if (c is T) return c
        c = c.cause
    }
    return null
}
