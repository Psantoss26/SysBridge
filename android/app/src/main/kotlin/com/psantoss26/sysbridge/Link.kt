package com.psantoss26.sysbridge

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.psantoss26.sysbridge.core.CommandResult
import com.psantoss26.sysbridge.core.DeviceInfo
import com.psantoss26.sysbridge.core.SysBridge
import com.psantoss26.sysbridge.core.SysBridgeException
import com.psantoss26.sysbridge.core.obj
import com.psantoss26.sysbridge.core.PairInfo
import com.psantoss26.sysbridge.core.ServerConfig
import com.psantoss26.sysbridge.core.Session
import com.psantoss26.sysbridge.core.permissionFor
import com.psantoss26.sysbridge.core.int
import com.psantoss26.sysbridge.core.bool
import com.psantoss26.sysbridge.core.str
import com.psantoss26.sysbridge.core.type
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger

sealed interface LinkState {
    data object Unpaired : LinkState
    data object Stopped : LinkState
    /** [reconnecting]: ya hubo conexión y se ha cortado (no es el primer intento). */
    data class Connecting(val error: String?, val reconnecting: Boolean = false) : LinkState
    /**
     * Reposo: el PC está apagado ([shutdown], porque avisó al apagarse) o lleva un rato sin
     * aparecer. Se prueba de vez en cuando y al volver la red, abrir la app o desbloquear el móvil.
     */
    data class Offline(val shutdown: Boolean) : LinkState
    data class Connected(
        val host: String,
        val info: JsonObject,
        val unlockEnabled: Boolean,
        /** Lo que sabe hacer el PC; vacío si es un daemon anterior a las capacidades. */
        val capabilities: Set<String>,
        /** Permisos de este móvil en el PC: lo que no esté permitido no se enseña. */
        val permissions: Map<String, Boolean>,
    ) : LinkState {
        fun allows(action: String) = permissionFor(action)?.let { permissions[it] } ?: true
    }
}

/**
 * La conexión con el PC emparejado: reconecta sola con espera creciente (y al cambiar de red) y,
 * si el PC se apaga o no aparece en un rato, pasa a reposo ([RetryPolicy]);
 * reparte los mensajes y atiende las órdenes de la interfaz, los iconos rápidos y «Compartir».
 * La mantiene viva [SysBridgeService].
 */
@SuppressLint("StaticFieldLeak") // es el contexto de la aplicación
object Link {
    private const val TAG = "SysBridge"
    /** Lo que la app sabe hacer cuando el PC se lo pide; va en el hello. */
    private val CAPABILITIES = listOf("ring", "share", "notifications", "files", "screen", "sms", "contacts", "clipboard", "fs", "gallery", "camera", "dnd")
    private lateinit var ctx: Context
    lateinit var prefs: Prefs
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow<LinkState>(LinkState.Stopped)
    val state: StateFlow<LinkState> = _state
    private val _metrics = MutableStateFlow<JsonObject?>(null)
    val metrics: StateFlow<JsonObject?> = _metrics
    /** Lo que suena en el PC (solo mientras alguna pantalla lo mira con [watchMedia]). */
    private val _media = MutableStateFlow<com.psantoss26.sysbridge.core.MediaState?>(null)
    val media: StateFlow<com.psantoss26.sysbridge.core.MediaState?> = _media
    /** Macros que el PC deja lanzar a este móvil. */
    private val _macros = MutableStateFlow<List<com.psantoss26.sysbridge.core.Macro>>(emptyList())
    val macros: StateFlow<List<com.psantoss26.sysbridge.core.Macro>> = _macros
    private val mediaWatchers = AtomicInteger()
    /** Los PCs emparejados (para Ajustes). */
    private val _pcs = MutableStateFlow<List<ServerConfig>>(emptyList())
    val pcs: StateFlow<List<ServerConfig>> = _pcs

    @Volatile
    private var session: Session? = null
    private var loop: Job? = null
    private val kick = Channel<Unit>(Channel.CONFLATED)
    /** Pide salir del reposo y buscar seguido otra vez (lo consume el bucle de conexión). */
    @Volatile
    private var wakeUp = false
    /** El motivo del último `bye` del PC (lo consume el bucle de conexión). */
    @Volatile
    private var byeReason: String? = null
    @Volatile
    private var lastAttempt = 0L
    private val watchers = AtomicInteger()
    @Volatile
    private var sentState: PhoneState? = null

    fun init(c: Context) {
        ctx = c.applicationContext
        prefs = Prefs(ctx)
        History.init(ctx)
        _pcs.value = prefs.servers
        if (prefs.server == null) _state.value = LinkState.Unpaired
        scope.launch { notifSender() }
        scope.launch { inputSender() }
        // El widget de inicio sigue la conexión (solo cuando cambia de tipo: conectado, buscando…).
        scope.launch {
            state.map { it::class }.distinctUntilChanged().collect { com.psantoss26.sysbridge.widget.PcWidget.refresh(ctx) }
        }
    }

    val paired get() = prefs.server != null

    /** El PC emparejado, o `null`. */
    val server: ServerConfig? get() = prefs.server

    /** Arranca el servicio que mantiene la conexión; si Android no deja, conecta sin él. */
    fun ensureRunning() {
        if (!paired) return
        try {
            ctx.startForegroundService(Intent(ctx, SysBridgeService::class.java))
        } catch (e: Exception) {
            Log.i(TAG, "sin servicio en primer plano: ${e.message}")
            start()
        }
    }

    @Synchronized
    fun start() {
        if (!paired) {
            _state.value = LinkState.Unpaired
            return
        }
        if (loop?.isActive == true) {
            kick.trySend(Unit)
            return
        }
        loop = scope.launch { connectLoop() }
    }

    @Synchronized
    fun stop() {
        loop?.cancel()
        loop = null
        if (paired) _state.value = LinkState.Stopped
    }

    /** Prueba una vez ya (ha vuelto la red, se ha abierto la app…); en reposo, sigue en reposo si falla. */
    fun kick() {
        kick.trySend(Unit)
    }

    /** Sale del reposo y busca seguido otra vez (p. ej. tras encender el PC por la red). */
    fun retryNow() {
        wakeUp = true
        kick()
    }

    /** Se ha desbloqueado el móvil: en reposo, un intento si hace rato del último. */
    fun nudge() {
        if (_state.value is LinkState.Offline && android.os.SystemClock.elapsedRealtime() - lastAttempt >= NUDGE_GAP_MS) kick()
    }

    private const val NUDGE_GAP_MS = 2 * 60_000L

    private suspend fun connectLoop() {
        val retry = com.psantoss26.sysbridge.core.RetryPolicy()
        var failures = 0
        var everConnected = false
        wakeUp = false
        while (currentCoroutineContext().isActive) {
            val server = prefs.server ?: break
            if (!retry.idle && _state.value !is LinkState.Connecting) _state.value = LinkState.Connecting(null, everConnected)
            var error: String? = null
            var mine: Session? = null
            byeReason = null
            lastAttempt = android.os.SystemClock.elapsedRealtime()
            try {
                val found = if (failures > 0) Discovery.find(ctx, server.serverId) else emptyList()
                if (found.isNotEmpty() && !server.hosts.containsAll(found))
                    prefs.server = server.copy(hosts = (found + server.hosts).distinct().take(8))
                val hosts = (listOfNotNull(prefs.lastHost) + found + server.hosts).distinct()
                val s = SysBridge.connect(server, prefs.deviceId, Keys.identity(), BuildConfig.VERSION_NAME, hosts, CAPABILITIES)
                mine = s
                session = s
                failures = 0
                retry.connected()
                wakeUp = false
                everConnected = true
                prefs.lastHost = s.host
                _state.value = LinkState.Connected(s.host, s.serverInfo, s.unlockEnabled, s.capabilities, s.permissions)
                sentState = null
                sendPhoneState()
                notifQueue.tryReceiveAll()
                NotifListener.instance?.requestSync()
                if (watchers.get() > 0) s.subscribeMetrics(true)
                if (mediaWatchers.get() > 0) s.subscribe("media", true)
                com.psantoss26.sysbridge.core.WakeOnLan.parseTargets(s.serverInfo).takeIf { it.isNotEmpty() }?.let { prefs.wol = it }
                s.run(::onMessage)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SysBridgeException) {
                if (e.code == "unknown_device") {
                    forgetLocal()
                    return
                }
                error = e.message
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                // Al cambiar de PC, el bucle nuevo puede haber puesto ya su sesión: no se pisa.
                if (session === mine) {
                    session = null
                    _metrics.value = null
                    _media.value = null
                }
            }
            if (!paired) break
            failures++
            val bye = byeReason
            val wait = retry.failed(android.os.SystemClock.elapsedRealtime(), bye)
            Log.i(TAG, "desconectado: ${bye?.let { "el PC se despide ($it)" } ?: error}; siguiente intento en ${wait / 1000} s")
            _state.value = if (retry.idle) LinkState.Offline(retry.shutdown) else LinkState.Connecting(error, everConnected)
            withTimeoutOrNull(wait) { kick.receive() }
            if (wakeUp) {
                wakeUp = false
                retry.wake(android.os.SystemClock.elapsedRealtime())
            }
        }
        if (!paired) _state.value = LinkState.Unpaired
    }

    private suspend fun onMessage(msg: JsonObject) {
        when (msg.type) {
            "metrics" -> _metrics.value = msg
            "media_state" -> _media.value = com.psantoss26.sysbridge.core.MediaState.parse(msg, android.os.SystemClock.elapsedRealtime())
            "macros" -> _macros.value = com.psantoss26.sysbridge.core.Macro.parseList(msg)
            "ring" -> withContext(Dispatchers.Main) { Ringer.start(ctx, prefs.server?.name ?: ctx.getString(R.string.pc_default_name)) }
            "share" -> withContext(Dispatchers.IO) { Received.handle(ctx, msg, prefs.server?.name ?: ctx.getString(R.string.the_pc)) }
            "file_offer" -> Transfers.receive(ctx, msg)
            "file_reject" -> Transfers.onReject(msg.str("id"), msg.str("error"))
            "permissions" -> _state.update { st ->
                if (st is LinkState.Connected) st.copy(permissions = Session.parsePermissions(msg.obj("permissions"))) else st
            }
            "unpaired" -> forgetLocal()
            // El PC se apaga, se reinicia o para el servicio; cerrará él la conexión.
            "bye" -> byeReason = msg.str("reason") ?: "stop"
            "unlock_request" -> Unlock.onRequest(ctx, msg)
            "stream_request" -> com.psantoss26.sysbridge.mirror.Mirror.onRequest(ctx, msg)
            "dnd" -> msg.bool("on")?.let { on -> applyDnd(on) }
            "rpc" -> session?.let { s -> scope.launch { com.psantoss26.sysbridge.comm.Rpc.handle(ctx, s, msg) } }
            "clipboard" -> if (prefs.clipboardReceive) msg.str("text")?.let { text ->
                withContext(Dispatchers.Main) { com.psantoss26.sysbridge.comm.PhoneClipboard.set(ctx, text, prefs.server?.name) }
            }
            "stream_stop" -> com.psantoss26.sysbridge.mirror.Mirror.onStop(ctx, msg.str("id"))
            "unlock_cancel" -> Unlock.onCancel(ctx, msg.str("id"))
            "notification_action" -> {
                val key = msg.str("key") ?: return
                val index = msg.int("action") ?: return
                NotifListener.instance?.act(key, index, msg.str("reply"))
            }
            "notification_dismiss" -> msg.str("key")?.let { NotifListener.instance?.dismiss(it) }
        }
    }

    /**
     * Notificaciones hacia el PC, en orden y por una sola cola (el reset del principio tiene que
     * llegar antes que las demás). Sin conexión se descartan: al reconectar se reenvían las activas.
     */
    private val notifQueue = Channel<JsonObject>(256, kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)

    fun sendNotification(msg: JsonObject) {
        if (session != null) notifQueue.trySend(msg)
    }

    private fun Channel<JsonObject>.tryReceiveAll() {
        while (tryReceive().isSuccess) Unit
    }

    private suspend fun notifSender() {
        for (msg in notifQueue) {
            val s = session ?: continue
            runCatching { s.send(msg) }
        }
    }

    /** Igual que [watchMetrics], para lo que suena en el PC. */
    fun watchMedia(on: Boolean) {
        val n = if (on) mediaWatchers.incrementAndGet() else mediaWatchers.decrementAndGet().coerceAtLeast(0)
        val s = session ?: return
        if ((on && n == 1) || (!on && n == 0))
            scope.launch { runCatching { s.subscribe("media", on) } }
    }

    /**
     * Ratón y teclado hacia el PC, en orden y sin esperar respuesta. Sin conexión se descarta (no
     * tendría sentido mover el ratón un rato después).
     */
    private val inputQueue = Channel<JsonObject>(512, kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)

    fun input(msg: JsonObject) {
        if (session != null) inputQueue.trySend(msg)
    }

    private suspend fun inputSender() {
        for (msg in inputQueue) {
            val s = session ?: continue
            runCatching { s.send(msg) }
        }
    }

    /** La pantalla del panel avisa de cuándo está visible: solo entonces se piden métricas. */
    fun watchMetrics(on: Boolean) {
        val n = if (on) watchers.incrementAndGet() else watchers.decrementAndGet().coerceAtLeast(0)
        val s = session ?: return
        if ((on && n == 1) || (!on && n == 0))
            scope.launch { runCatching { s.subscribeMetrics(on) } }
    }

    fun sendPhoneState() {
        val s = session ?: return
        val now = PhoneState.read(ctx)
        if (now == sentState) return
        sentState = now
        scope.launch { runCatching { s.send(now.toJson()) } }
    }

    /**
     * Orden al PC. Si no hay conexión, la intenta durante unos segundos. Si se corta a medias, la
     * reenvía una vez con el mismo id tras reconectar: el PC no la repite si ya la hizo.
     */
    suspend fun command(action: String, args: JsonObject = JsonObject(emptyMap())): CommandResult {
        if (!paired) return CommandResult(false, "unpaired", null)
        (_state.value as? LinkState.Connected)?.let { if (!it.allows(action)) return CommandResult(false, "forbidden", null) }
        val id = Session.newCommandId()
        var last = CommandResult(false, "not_connected", null)
        var stale: Session? = null
        repeat(2) {
            val s = awaitSession(stale) ?: return last
            last = s.command(action, args, id = id)
            if (last.error != "disconnected") return last
            stale = s
            kick()
        }
        return last
    }

    /** La sesión abierta; si no hay, la intenta durante unos segundos como [command]. */
    suspend fun currentSession(): Session? = awaitSession(null)

    /** La sesión abierta, o la siguiente si no hay o es [stale] (la que se acaba de cortar). */
    private suspend fun awaitSession(stale: Session?): Session? {
        fun usable() = session?.takeIf { it !== stale }
        if (usable() == null) {
            ensureRunning()
            kick()
            withTimeoutOrNull(8_000) { while (usable() == null) delay(100) }
        }
        return usable()
    }

    suspend fun pair(info: PairInfo) = withContext(Dispatchers.IO) {
        stop()
        // Con otro PC ya emparejado, las claves se reutilizan: regenerarlas lo dejaría fuera.
        val reuse = prefs.servers.any { it.serverId != info.server.serverId } && Keys.hasIdentity()
        if (!reuse) Keys.createIdentity()
        val unlockKey = if (reuse) Keys.unlockPublicKey() else Keys.createUnlockKey(ctx)
        val device = DeviceInfo(
            id = prefs.deviceId,
            name = Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL,
            model = "${Build.MANUFACTURER} ${Build.MODEL}",
            os = "Android ${Build.VERSION.RELEASE}",
        )
        val s = try {
            SysBridge.pair(info, device, Keys.identity(), unlockKey, BuildConfig.VERSION_NAME)
        } catch (e: Exception) {
            if (!reuse) Keys.deleteAll()
            if (reuse) start() // se sigue con el PC que había
            throw e
        }
        s.close() // el servicio abre la suya
        prefs.server = s.server
        prefs.lastHost = s.host
        prefs.unlockKey = unlockKey != null
        _metrics.value = null
        _media.value = null
        _pcs.value = prefs.servers
        _state.value = LinkState.Stopped
        ensureRunning()
    }

    /** Respuesta a un desbloqueo: la firma tras la huella, o `null` si se rechaza. */
    suspend fun answerUnlock(id: String, signature: ByteArray?) {
        val s = awaitSession(null) ?: return
        runCatching { if (signature != null) s.approveUnlock(id, signature) else s.denyUnlock(id) }
            .onFailure { Log.w(TAG, "no se pudo responder al desbloqueo", it) }
    }

    /** Pide al PC que olvide este móvil (si hay conexión) y borra el emparejado local. */
    suspend fun unpair() {
        session?.let { s -> runCatching { withTimeout(3_000) { s.unpair() } } }
        forgetLocal()
    }

    /**
     * «No molestar» que llega del PC: solo con el interruptor de la app y el permiso de Android
     * («Acceso a No molestar»). Encendido = solo prioritarios, como el botón de Ajustes rápidos.
     */
    private fun applyDnd(on: Boolean) {
        if (!prefs.dndSync) return
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        if (!nm.isNotificationPolicyAccessGranted) return
        runCatching {
            nm.setInterruptionFilter(if (on) android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY
            else android.app.NotificationManager.INTERRUPTION_FILTER_ALL)
        }
    }

    /** Un evento del móvil para el PC (p. ej. `sms_received`); sin conexión se pierde. */
    fun event(name: String, data: JsonObject) {
        val s = session ?: return
        scope.launch {
            runCatching {
                s.send(kotlinx.serialization.json.buildJsonObject {
                    put("type", "phone_event"); put("event", name); put("data", data)
                })
            }
        }
    }

    /** Enciende el PC por la red con las interfaces que dio en el último welcome. */
    suspend fun wakePc(): Boolean = withContext(Dispatchers.IO) {
        val targets = prefs.wol
        val sent = targets.isNotEmpty() && runCatching { com.psantoss26.sysbridge.core.WakeOnLan.wake(targets) > 0 }.getOrDefault(false)
        if (sent) retryNow() // el PC tarda en arrancar: se busca seguido un rato
        sent
    }

    /** Cambia de PC: se desconecta del actual y se conecta al elegido. */
    fun switchTo(serverId: String) {
        if (serverId == prefs.activeId || prefs.servers.none { it.serverId == serverId }) return
        stop()
        prefs.activeId = serverId
        _metrics.value = null
        _media.value = null
        _macros.value = emptyList()
        _state.value = LinkState.Connecting(null)
        ensureRunning()
    }

    /** Olvida el PC activo. Si quedan otros, se pasa al siguiente; si no, también se borran las claves. */
    private fun forgetLocal() {
        Log.i(TAG, "emparejado borrado")
        stop()
        prefs.forget()
        _metrics.value = null
        _media.value = null
        _macros.value = emptyList()
        _pcs.value = prefs.servers
        if (prefs.servers.isEmpty()) {
            Keys.deleteAll()
            _state.value = LinkState.Unpaired
            ctx.stopService(Intent(ctx, SysBridgeService::class.java))
        } else {
            _state.value = LinkState.Connecting(null)
            ensureRunning()
        }
    }
}
