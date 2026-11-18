package com.psantoss26.sysbridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.SyncFailedException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * La conexión de datos contra un PC de mentira por TLS, para los casos que el daemon real no provoca:
 * un PC que deja de leer sin cerrar, o una huella que no cuadra.
 */
class FileTransferTest {
    private lateinit var listener: SSLServerSocket
    private lateinit var config: ServerConfig
    private val sockets = mutableListOf<SSLSocket>()
    private val token = "t".repeat(43)

    @BeforeTest
    fun start() {
        listener = tls.serverSocketFactory.createServerSocket() as SSLServerSocket
        listener.bind(InetSocketAddress("127.0.0.1", 0))
        config = ServerConfig("pc", "PC", "usuario", listener.localPort, fingerprint, listOf("127.0.0.1"))
    }

    @AfterTest
    fun stop() {
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
        listener.close()
    }

    /** Atiende una conexión de datos: tras el `file_data`, [pc] hace de PC; luego cierra, como el PC. */
    private fun serve(pc: (SSLSocket) -> Unit) = thread(isDaemon = true, name = "pc-de-prueba") {
        val s = listener.accept() as SSLSocket
        synchronized(sockets) { sockets += s }
        runCatching {
            s.startHandshake()
            assertEquals("file_data", s.readLine().type)
            pc(s)
        }
        runCatching { s.close() }
    }

    @Test
    fun uploadGivesUpWhenThePcStopsReading() {
        val timeout = 500
        val release = CountDownLatch(1)
        // Acepta y deja de leer sin cerrar, como un PC suspendido: la escritura acaba bloqueada.
        serve { release.await(30, TimeUnit.SECONDS) }
        val start = System.nanoTime()
        val e = assertFailsWith<SysBridgeException> {
            bounded { FileTransfer.upload(config, "127.0.0.1", "p1", token, 1L shl 30, Zeros(), timeout) {} }
        }
        val ms = (System.nanoTime() - start) / 1_000_000
        release.countDown()
        assertEquals("timeout", e.code)
        assertTrue(ms < 10L * timeout, "tardó $ms ms")
    }

    @Test
    fun uploadKeepsWaitingWhileThePcReads() {
        // Holgado: entre dos esperas del lector el PC lee 1/3 del tiempo, y en CI la JVM aún está fría.
        val timeout = 1000
        val size = 24L shl 20
        // Lee a tirones (pausas más cortas que el tiempo de espera, pero que suman varios) y contesta.
        serve { s ->
            val input = s.inputStream
            val buf = ByteArray(64 * 1024)
            var got = 0L
            var burst = 0L
            while (got < size) {
                if (got < size / 2 && burst >= (2L shl 20)) {
                    Thread.sleep(timeout * 2L / 3)
                    burst = 0
                }
                val n = input.read(buf, 0, minOf(buf.size.toLong(), size - got).toInt())
                if (n < 0) return@serve
                got += n
                burst += n
            }
            assertEquals("file_end", s.readLine().type)
            s.send(buildJsonObject { put("type", "file_result"); put("ok", true) })
        }
        val start = System.nanoTime()
        val r = bounded { FileTransfer.upload(config, "127.0.0.1", "p1", token, size, Zeros(), timeout) {} }
        val ms = (System.nanoTime() - start) / 1_000_000
        assertEquals(CommandResult(true, null, null), r)
        assertTrue(ms > 2 * timeout, "acabó en $ms ms: la prueba no llegó a pasar por dos esperas del lector")
    }

    @Test
    fun downloadWithBadHashAnswersAndThrowsBadHash() {
        val reply = CompletableFuture<JsonObject>()
        serve { s ->
            s.outputStream.write(ByteArray(1000))
            s.send(buildJsonObject { put("type", "file_end"); put("sha256", "00".repeat(32)) })
            reply.complete(s.readLine())
        }
        val e = assertFailsWith<SysBridgeException> {
            bounded { FileTransfer.download(config, "127.0.0.1", "0123456789abcdef", token, 1000, ByteArrayOutputStream()) {} }
        }
        assertEquals("bad_hash", e.code)
        val sent = reply.get(5, TimeUnit.SECONDS)
        assertEquals("file_result", sent.type)
        assertEquals("bad_hash", sent.str("error"))
    }

    @Test
    fun downloadWithBadHashKeepsItsCodeIfThePcAlreadyLeft() {
        val gone = CountDownLatch(1)
        val all = CountDownLatch(1)
        serve { s ->
            s.outputStream.write(ByteArray(1000))
            s.send(buildJsonObject { put("type", "file_end"); put("sha256", "00".repeat(32)) })
            all.await(5, TimeUnit.SECONDS)
            s.setSoLinger(true, 0) // corta con RST: la respuesta del móvil ya no tiene adónde ir
            s.close()
            gone.countDown()
        }
        val e = assertFailsWith<SysBridgeException> {
            bounded {
                FileTransfer.download(config, "127.0.0.1", "0123456789abcdef", token, 1000, ByteArrayOutputStream()) {
                    if (it == 1000L) {
                        all.countDown()
                        gone.await(5, TimeUnit.SECONDS)
                        Thread.sleep(100)
                    }
                }
            }
        }
        assertEquals("bad_hash", e.code)
    }

    @Test
    fun downloadTurnsAWriteFailureIntoWriteFailed() {
        val reply = CompletableFuture<JsonObject>()
        val data = ByteArray(1000)
        serve { s ->
            s.outputStream.write(data)
            s.send(buildJsonObject { put("type", "file_end"); put("sha256", sha256Hex(data)) })
            reply.complete(s.readLine())
        }
        // Como el flujo de MediaStore cuando el `sync()` del disco falla.
        val broken = object : ByteArrayOutputStream() {
            override fun flush() {
                throw SyncFailedException("sync")
            }
        }
        val e = assertFailsWith<SysBridgeException> {
            bounded { FileTransfer.download(config, "127.0.0.1", "0123456789abcdef", token, 1000, broken) {} }
        }
        assertEquals("write_failed", e.code)
        assertEquals("write_failed", reply.get(5, TimeUnit.SECONDS).str("error"))
    }

    /** Ceros sin fin, sin reservar memoria. */
    private class Zeros : InputStream() {
        override fun read() = 0
        override fun read(b: ByteArray, off: Int, len: Int) = len
    }

    /** Que una transferencia colgada haga fallar la prueba en vez de dejarla esperando. */
    private fun <T> bounded(block: () -> T): T = try {
        CompletableFuture.supplyAsync(block).get(20, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    private fun SSLSocket.readLine(): JsonObject {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = inputStream.read()
            check(b >= 0) { "el móvil cerró" }
            if (b == '\n'.code) break
            buf.write(b)
        }
        return Json.parseToJsonElement(buf.toString(Charsets.UTF_8)).jsonObject
    }

    private fun SSLSocket.send(msg: JsonObject) {
        outputStream.write((msg.toString() + "\n").toByteArray())
        outputStream.flush()
    }

    companion object {
        private const val PASS = "sysbridge"
        private lateinit var fingerprint: String

        /** Certificado autofirmado de usar y tirar, hecho con el `keytool` del JDK de las pruebas. */
        private val tls: SSLContext by lazy {
            val dir = Files.createTempDirectory("sysbridge-tls")
            val ks = dir.resolve("pc.p12")
            val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
            val p = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "pc", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=sysbridge-test", "-validity", "1", "-storetype", "PKCS12",
                "-keystore", ks.toString(), "-storepass", PASS, "-keypass", PASS,
            ).redirectErrorStream(true).start()
            val out = p.inputStream.readAllBytes().toString(Charsets.UTF_8)
            check(p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0) { "keytool falló: $out" }
            val store = KeyStore.getInstance("PKCS12")
            Files.newInputStream(ks).use { store.load(it, PASS.toCharArray()) }
            dir.toFile().deleteRecursively()
            fingerprint = sha256Hex(store.getCertificate("pc").encoded)
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(store, PASS.toCharArray())
            SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        }
    }
}
