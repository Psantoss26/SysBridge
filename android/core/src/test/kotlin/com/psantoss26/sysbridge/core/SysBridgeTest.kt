package com.psantoss26.sysbridge.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SoftSigner : Signer {
    private val kp: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    override val publicKey: ByteArray get() = kp.public.encoded
    override fun sign(data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(data); sign() }
}

class PairInfoTest {
    private val fp = "ab".repeat(32)

    @Test
    fun parsesQr() {
        val p = PairInfo.parse("sysbridge://pair?v=1&id=abc&n=pc-casa&u=usuario&p=52525&fp=$fp&t=tok%2B1&h=192.168.1.5,100.64.0.2")
        assertEquals("abc", p.server.serverId)
        assertEquals("pc-casa", p.server.name)
        assertEquals("tok+1", p.token)
        assertEquals(listOf("192.168.1.5", "100.64.0.2"), p.server.hosts)
        assertEquals(p.server, ServerConfig.fromJson(p.server.toJson()))
    }

    @Test
    fun rejectsBadQr() {
        for (bad in listOf("https://example.com", "sysbridge://pair?id=x&t=y&fp=zz", "sysbridge://pair?v=9&id=x&t=y&fp=$fp", "hola"))
            assertFailsWith<SysBridgeException>(bad) { PairInfo.parse(bad) }
    }
}

/** Arranca el sysbridged de desarrollo del repo y hace de extensión por el socket de agentes. */
class SysBridgeIntegrationTest {
    private lateinit var daemon: Process
    private lateinit var tmp: Path
    private lateinit var runtime: Path
    private var port = 0
    private lateinit var agent: Agent
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    class Agent(path: Path) {
        private val ch = SocketChannel.open(StandardProtocolFamily.UNIX).apply { connect(UnixDomainSocketAddress.of(path)) }
        private val reader = Channels.newInputStream(ch).bufferedReader()

        fun send(msg: JsonObject) {
            ch.write(ByteBuffer.wrap((msg.toString() + "\n").toByteArray()))
        }

        fun wait(type: String): JsonObject {
            while (true) {
                val line = reader.readLine() ?: error("agente cerrado")
                val m = Json.parseToJsonElement(line).jsonObject
                if (m.type == type) return m
            }
        }

        fun close() = ch.close()
    }

    @BeforeTest
    fun start() {
        val repo = Path.of(System.getProperty("sysbridge.repo") ?: "../..")
        tmp = Files.createTempDirectory("sysbridge-kt")
        // Las rutas de socket Unix tienen 108 bytes como mucho.
        runtime = Path.of(System.getenv("XDG_RUNTIME_DIR") ?: "/tmp", "ekt-" + UUID.randomUUID().toString().take(6))
        port = ServerSocket(0).use { it.localPort }
        daemon = ProcessBuilder(
            "python3", repo.resolve("daemon/sysbridged").toString(),
            "--owner", System.getProperty("user.name"), "--config", "/dev/null", "--dev",
            "--state-dir", tmp.resolve("state").toString(), "--runtime-dir", runtime.toString(),
            "--port", port.toString(), "--bind", "127.0.0.1",
        ).redirectErrorStream(true).redirectOutput(tmp.resolve("daemon.log").toFile()).start()
        val sock = runtime.resolve("agent.sock")
        repeat(100) { if (!sock.exists()) Thread.sleep(100) }
        check(sock.exists()) { "el daemon no arrancó:\n" + Files.readString(tmp.resolve("daemon.log")) }
        agent = Agent(sock)
        agent.send(buildJsonObject { put("type", "hello"); put("role", "extension") })
    }

    @AfterTest
    fun stop() {
        scope.cancel()
        if (::agent.isInitialized) agent.close()
        daemon.destroy()
        daemon.waitFor()
        runtime.toFile().deleteRecursively()
        tmp.toFile().deleteRecursively()
    }

    private fun pairUri(): String {
        agent.send(buildJsonObject { put("type", "pair_start") })
        return agent.wait("pairing").str("uri")!!
    }

    private val device = DeviceInfo(UUID.randomUUID().toString(), "Pixel de prueba", "Test", "JVM")

    @Test
    fun pairsAndTalks() = runBlocking {
        val info = PairInfo.parse(pairUri())
        val identity = SoftSigner()
        val unlock = SoftSigner()
        val session = withTimeout(10_000) {
            SysBridge.pair(info, device, identity, unlock.publicKey, "test", hosts = listOf("127.0.0.1"))
        }
        assertTrue(session.unlockEnabled)
        assertNotNull(session.serverInfo.str("cpu_model"))
        assertEquals(info.server.serverId, session.serverInfo.str("id"))
        assertEquals("127.0.0.1", session.server.hosts.first())
        agent.wait("paired")

        val inbox = Channel<JsonObject>(Channel.UNLIMITED)
        val reader = scope.launch { session.run { inbox.send(it) } }

        session.phoneState(81, true, "wifi", null)
        session.subscribeMetrics(true)
        val metrics = withTimeout(8_000) { inbox.receiveType("metrics") }
        assertNotNull(metrics.obj("cpu")?.num("percent"))
        assertNotNull(metrics.obj("session"))

        // La orden llega a la "extensión" y la respuesta vuelve al móvil.
        val result = scope.launch {
            val cmd = agent.wait("command")
            assertEquals("notify", cmd.str("action"))
            agent.send(buildJsonObject {
                put("type", "command_result"); put("id", cmd.str("id")); put("ok", true)
            })
        }
        val r = session.command("notify", buildJsonObject { put("title", "Hola") })
        result.join()
        assertTrue(r.ok, "error: ${r.error}")

        agent.send(buildJsonObject { put("type", "ring") })
        withTimeout(5_000) { inbox.receiveType("ring") }

        // Reconexión con la identidad guardada.
        reader.cancel()
        reader.join()
        val again = withTimeout(10_000) { SysBridge.connect(session.server, device.id, identity, "test") }
        assertEquals(info.server.serverId, again.serverInfo.str("id"))
        val inbox2 = Channel<JsonObject>(Channel.UNLIMITED)
        val reader2 = scope.launch { runCatching { again.run { inbox2.send(it) } } }

        // El token del QR no se puede reutilizar.
        val reuse = assertFailsWith<SysBridgeException> {
            SysBridge.pair(info, device.copy(id = UUID.randomUUID().toString()), SoftSigner(), null, "test", hosts = listOf("127.0.0.1"))
        }
        assertEquals("bad_token", reuse.code)

        // Otra clave con el mismo id no entra.
        val impostor = assertFailsWith<SysBridgeException> { SysBridge.connect(session.server, device.id, SoftSigner(), "test") }
        assertEquals("bad_signature", impostor.code)

        again.unpair()
        withTimeout(5_000) { reader2.join() }
        val gone = assertFailsWith<SysBridgeException> { SysBridge.connect(session.server, device.id, identity, "test") }
        assertEquals("unknown_device", gone.code)
    }

    /** El panel en la JVM: stream.sock, primero líneas y luego paquetes binarios. */
    class Panel(path: Path) {
        private val ch = SocketChannel.open(StandardProtocolFamily.UNIX).apply { connect(UnixDomainSocketAddress.of(path)) }
        private val input = java.io.DataInputStream(Channels.newInputStream(ch).buffered())

        fun send(msg: JsonObject) {
            ch.write(ByteBuffer.wrap((msg.toString() + "\n").toByteArray()))
        }

        fun line(): JsonObject {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                check(b >= 0) { "panel cerrado" }
                if (b == '\n'.code) break
                buf.write(b)
            }
            return Json.parseToJsonElement(buf.toString(Charsets.UTF_8)).jsonObject
        }

        fun packet(): Pair<Int, ByteArray> {
            val type = input.readUnsignedByte()
            input.readUnsignedByte()
            input.readLong()
            val data = ByteArray(input.readInt())
            input.readFully(data)
            return type to data
        }

        fun close() = ch.close()
    }

    @Test
    fun screenStreamEndToEnd() = runBlocking {
        val info = PairInfo.parse(pairUri())
        val session = withTimeout(10_000) {
            SysBridge.pair(info, device, SoftSigner(), null, "test", hosts = listOf("127.0.0.1"), capabilities = listOf("ring", "screen"))
        }
        assertTrue("streams" in session.capabilities && "channels" in session.capabilities, "${session.capabilities}")
        agent.wait("paired")
        val inbox = Channel<JsonObject>(Channel.UNLIMITED)
        scope.launch { runCatching { session.run { inbox.send(it) } } }

        val panel = withContext(Dispatchers.IO) { Panel(runtime.resolve("stream.sock")) }
        panel.send(buildJsonObject { put("type", "stream_open"); put("max_size", 720); put("fps", 24) })
        val req = StreamRequest.parse(withTimeout(5_000) { inbox.receiveType("stream_request") })!!
        assertEquals(Triple("screen", 720, 24), Triple(req.kind, req.maxSize, req.fps))
        assertEquals("stream_waiting", withContext(Dispatchers.IO) { panel.line() }.type)

        val channel = withContext(Dispatchers.IO) { StreamChannel.open(session.server, session.host, req) }
        assertEquals("stream_started", withContext(Dispatchers.IO) { panel.line() }.type)
        channel.sendMeta(buildJsonObject { put("codec", "h264"); put("width", 720); put("height", 1600); put("control", true) })
        val frame = Random.nextBytes(300_000)
        channel.sendVideo(frame, 0, frame.size, key = true, config = false, ptsUs = 1234)
        withContext(Dispatchers.IO) {
            val (t0, meta) = panel.packet()
            assertEquals(StreamChannel.META, t0)
            assertEquals(1600, Json.parseToJsonElement(meta.decodeToString()).jsonObject.int("height"))
            val (t1, video) = panel.packet()
            assertEquals(StreamChannel.VIDEO, t1)
            assertContentEquals(frame, video)
        }

        // La entrada del panel llega al móvil, validada por el daemon.
        panel.send(buildJsonObject { put("type", "input"); put("kind", "down"); put("x", 0.25); put("y", 0.5) })
        panel.send(buildJsonObject { put("type", "input"); put("kind", "key"); put("key", "rm") })
        panel.send(buildJsonObject { put("type", "input"); put("kind", "key"); put("key", "home") })
        withContext(Dispatchers.IO) {
            assertEquals(StreamCommand.Pointer("down", 0.25f, 0.5f), channel.nextCommand())
            assertEquals(StreamCommand.Key("home"), channel.nextCommand())
        }
        // El panel se va: el canal se cierra y el móvil deja de compartir.
        panel.close()
        assertEquals(null, withContext(Dispatchers.IO) { channel.nextCommand() })
        channel.close()
    }

    @Test
    fun capabilitiesPermissionsShareAndDedup() = runBlocking {
        val info = PairInfo.parse(pairUri())
        val session = withTimeout(10_000) {
            SysBridge.pair(info, device, SoftSigner(), null, "test", hosts = listOf("127.0.0.1"), capabilities = listOf("ring", "share"))
        }
        assertTrue("share" in session.capabilities && "dedup" in session.capabilities, "${session.capabilities}")
        assertEquals(PERMISSIONS.associateWith { true }, session.permissions)
        agent.wait("paired")

        val inbox = Channel<JsonObject>(Channel.UNLIMITED)
        scope.launch { runCatching { session.run { inbox.send(it) } } }

        // El PC retira un permiso: el móvil se entera al momento y la orden se rechaza sin llegar a la extensión.
        agent.send(buildJsonObject {
            put("type", "set_permission"); put("device_id", device.id); put("permission", "power"); put("allowed", false)
        })
        assertTrue(agent.wait("permission_result").bool("ok") == true)
        val perms = withTimeout(5_000) { inbox.receiveType("permissions") }
        assertEquals(false, Session.parsePermissions(perms.obj("permissions"))["power"])
        assertEquals("forbidden", session.command("lock").error)

        // SysBridge del PC al móvil.
        agent.send(buildJsonObject { put("type", "share"); put("kind", "url"); put("content", "https://example.com/a") })
        assertTrue(agent.wait("share_result").bool("ok") == true)
        val share = withTimeout(5_000) { inbox.receiveType("share") }
        assertEquals("url", share.str("kind"))
        assertEquals("https://example.com/a", share.str("content"))
        assertNotNull(share.str("id"))

        // La misma orden reenviada con el mismo id no se repite: devuelve el resultado guardado.
        val answer = scope.launch {
            val cmd = agent.wait("command")
            assertEquals("notify", cmd.str("action"))
            agent.send(buildJsonObject { put("type", "command_result"); put("id", cmd.str("id")); put("ok", true) })
        }
        val id = Session.newCommandId()
        assertTrue(session.command("notify", buildJsonObject { put("title", "Una") }, id = id).ok)
        answer.join()
        assertTrue(session.command("notify", buildJsonObject { put("title", "Una") }, id = id).ok)
        // Si el duplicado hubiera llegado a la extensión, la siguiente orden que viera sería «notify».
        val next = scope.launch {
            val cmd = agent.wait("command")
            assertEquals("media", cmd.str("action"))
            agent.send(buildJsonObject { put("type", "command_result"); put("id", cmd.str("id")); put("ok", true) })
        }
        assertTrue(session.command("media", buildJsonObject { put("key", "next") }).ok)
        next.join()
        session.close()
    }

    /** Lanza un proceso del repo con stdout legible por líneas; se mata al acabar la prueba. */
    private fun python(vararg args: String, env: Map<String, String> = emptyMap()): Process {
        val repo = Path.of(System.getProperty("sysbridge.repo") ?: "../..")
        val pb = ProcessBuilder(listOf("python3", repo.resolve(args[0]).toString()) + args.drop(1))
            .redirectError(tmp.resolve("${args[0].substringAfterLast('/')}-${children.size}.log").toFile())
        pb.environment().putAll(env)
        return pb.start().also { children += it }
    }

    private val children = mutableListOf<Process>()

    @AfterTest
    fun stopChildren() {
        children.forEach { it.destroy(); it.waitFor() }
    }

    @Test
    fun transfersFilesBothWays() = runBlocking {
        val info = PairInfo.parse(pairUri())
        val session = withTimeout(10_000) {
            SysBridge.pair(info, device, SoftSigner(), null, "test", hosts = listOf("127.0.0.1"), capabilities = listOf("files"))
        }
        assertTrue("files" in session.capabilities, "${session.capabilities}")
        assertEquals(true, session.permissions["files"])
        agent.wait("paired")

        val downloads = tmp.resolve("descargas")
        val ext = python("tools/fake_extension.py", "--runtime-dir", runtime.toString(), "--dir", downloads.toString())
        val extOut = ext.inputStream.bufferedReader()
        assertEquals("listo", withContext(Dispatchers.IO) { extOut.readLine() })
        // Tras cada file_done, la extensión ya ha renombrado (o borrado) el .part.
        suspend fun extDone(): JsonObject = withTimeout(10_000) {
            withContext(Dispatchers.IO) { Json.parseToJsonElement(extOut.readLine()!!).jsonObject }
        }

        val inbox = Channel<JsonObject>(Channel.UNLIMITED)
        scope.launch { runCatching { session.run { inbox.send(it) } } }

        // Subida: móvil → PC.
        val up = Random(1).nextBytes(300_000)
        val offer = session.offerFile("p1", "p.bin", up.size.toLong(), "application/octet-stream")
        val token = assertNotNull(offer.token, "error: ${offer.error}")
        val upProgress = mutableListOf<Long>()
        val upResult = withContext(Dispatchers.IO) {
            FileTransfer.upload(session.server, session.host, "p1", token, up.size.toLong(), up.inputStream()) { upProgress += it }
        }
        assertTrue(upResult.ok, "error: ${upResult.error}")
        assertEquals(up.size.toLong(), upProgress.last())
        assertEquals(true, extDone().bool("ok"))
        assertContentEquals(up, Files.readAllBytes(downloads.resolve("p.bin")))

        // Subida de un archivo vacío: no se queda esperando bytes.
        val empty = session.offerFile("p2", "vacio.txt", 0, null)
        val emptyResult = withContext(Dispatchers.IO) {
            FileTransfer.upload(session.server, session.host, "p2", assertNotNull(empty.token, "error: ${empty.error}"), 0,
                ByteArray(0).inputStream()) {}
        }
        assertTrue(emptyResult.ok, "error: ${emptyResult.error}")
        assertEquals(true, extDone().bool("ok"))
        assertEquals(0L, Files.size(downloads.resolve("vacio.txt")))

        // Bajada: PC → móvil, con la CLI.
        suspend fun download(name: String, data: ByteArray) {
            val src = tmp.resolve(name)
            Files.write(src, data)
            val cli = python("cli/sysbridge", "enviar-archivo", src.toString(), env = mapOf("SYSBRIDGE_RUNTIME_DIR" to runtime.toString()))
            val fo = withTimeout(10_000) { inbox.receiveType("file_offer") }
            assertEquals(name, fo.str("name"))
            assertEquals(data.size.toLong(), fo.long("size"))
            val out = ByteArrayOutputStream()
            val r = withContext(Dispatchers.IO) {
                FileTransfer.download(session.server, session.host, fo.str("id")!!, fo.str("token")!!, data.size.toLong(), out) {}
            }
            assertTrue(r.ok, "error: ${r.error}")
            assertContentEquals(data, out.toByteArray())
            assertTrue(withContext(Dispatchers.IO) { cli.waitFor(20, TimeUnit.SECONDS) }, "la CLI no acabó")
            assertEquals(0, cli.exitValue(), "la CLI falló:\n" + tmp.toFile().listFiles()!!.filter { it.name.startsWith("sysbridge-") }
                .joinToString("\n") { it.readText() } + "\n" + cli.inputStream.bufferedReader().readText())
        }
        download("q.bin", Random(2).nextBytes(300_000))
        download("vacio.bin", ByteArray(0))

        // R13: el PC acepta y luego retira el permiso antes de la conexión de datos. Ese file_reject
        // ya no tiene oferta pendiente y le llega a la app por onMessage.
        val late = session.offerFile("p3", "tarde.bin", 10, null)
        assertNotNull(late.token, "error: ${late.error}")
        agent.send(buildJsonObject {
            put("type", "set_permission"); put("device_id", device.id); put("permission", "files"); put("allowed", false)
        })
        val reject = withTimeout(5_000) { inbox.receiveType("file_reject") }
        assertEquals("p3", reject.str("id"))
        assertEquals("forbidden", reject.str("error"))

        // Sin permiso, la oferta se rechaza en la sesión.
        val denied = session.offerFile("p4", "no.bin", 1, null)
        assertEquals(OfferReply(null, "forbidden"), denied)
        session.close()
    }

    @Test
    fun fileTransfersWithBadToken() = runBlocking {
        val info = PairInfo.parse(pairUri())
        val session = withTimeout(10_000) {
            SysBridge.pair(info, device, SoftSigner(), null, "test", hosts = listOf("127.0.0.1"), capabilities = listOf("files"))
        }
        val bad = "x".repeat(43)
        // El PC contesta `error bad_token` y cierra: la subida lo devuelve aunque no haya acabado de mandar.
        val up = withContext(Dispatchers.IO) {
            FileTransfer.upload(session.server, session.host, "p1", bad, 3_000_000, ByteArray(3_000_000).inputStream()) {}
        }
        assertEquals(CommandResult(false, "bad_token", null), up)
        // En la bajada, la línea de error llega donde se esperaban bytes.
        for (size in listOf(300_000L, 0L)) {
            val e = assertFailsWith<SysBridgeException> {
                withContext(Dispatchers.IO) {
                    FileTransfer.download(session.server, session.host, "0123456789abcdef", bad, size, ByteArrayOutputStream()) {}
                }
            }
            assertEquals("bad_token", e.code, "size $size")
        }
        session.close()
    }

    @Test
    fun offerFileWithoutSessionIsDisconnected() = runBlocking {
        val info = PairInfo.parse(pairUri())
        val session = withTimeout(10_000) {
            SysBridge.pair(info, device, SoftSigner(), null, "test", hosts = listOf("127.0.0.1"), capabilities = listOf("files"))
        }
        val reader = scope.launch { runCatching { session.run { } } }
        // La extensión de la prueba no contesta al file_incoming: el PC espera y la sesión se corta antes.
        val first = scope.async { session.offerFile("x1", "a.bin", 1, null, timeoutMs = 10_000) }
        agent.wait("file_incoming")
        // Con la oferta x1 pendiente, otra con el mismo id no la pisa ni sale hacia el PC.
        assertEquals(OfferReply(null, "busy"), session.offerFile("x1", "b.bin", 2, null))
        session.close()
        assertEquals(OfferReply(null, "disconnected"), first.await())
        reader.join()
    }

    @Test
    fun rejectsWrongCertificate() = runBlocking {
        val info = PairInfo.parse(pairUri())
        val fake = info.copy(server = info.server.copy(fingerprint = "00".repeat(32)))
        val e = assertFailsWith<SysBridgeException> {
            SysBridge.pair(fake, device, SoftSigner(), null, "test", hosts = listOf("127.0.0.1"))
        }
        assertEquals("bad_fingerprint", e.code)
    }

    private suspend fun Channel<JsonObject>.receiveType(type: String): JsonObject {
        while (true) {
            val m = receive()
            if (m.type == type) return m
        }
    }
}
