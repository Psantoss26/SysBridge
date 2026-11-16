package com.psantoss26.sysbridge.ui

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.NotifListener
import com.psantoss26.sysbridge.LinkState
import com.psantoss26.sysbridge.Prefs
import com.psantoss26.sysbridge.Ringer
import com.psantoss26.sysbridge.core.arr
import com.psantoss26.sysbridge.core.bool
import com.psantoss26.sysbridge.core.int
import com.psantoss26.sysbridge.core.num
import com.psantoss26.sysbridge.core.obj
import com.psantoss26.sysbridge.core.str
import com.psantoss26.sysbridge.errorText
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Dashboard(state: LinkState) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val metrics by Link.metrics.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    var menu by remember { mutableStateOf(false) }
    var confirmUnpair by remember { mutableStateOf(false) }
    var confirmSuspend by remember { mutableStateOf(false) }
    var muted by remember { mutableStateOf(false) }
    var batteryRestricted by remember { mutableStateOf(false) }
    var notifAccess by remember { mutableStateOf(true) }
    var notifHintDismissed by remember { mutableStateOf(Link.prefs.notifHintDismissed) }
    var ringSettings by remember { mutableStateOf(false) }
    // Sin conexión se enseña todo: los permisos se conocen al conectar.
    fun allowed(action: String) = (state as? LinkState.Connected)?.allows(action) ?: true

    LifecycleStartEffect(Unit) {
        Link.watchMetrics(true)
        onStopOrDispose { Link.watchMetrics(false) }
    }
    LifecycleResumeEffect(Unit) {
        batteryRestricted = !ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
        notifAccess = NotifListener.granted(ctx)
        onPauseOrDispose { }
    }

    fun act(action: String, ok: String, args: JsonObject = JsonObject(emptyMap())) {
        scope.launch {
            val r = Link.command(action, args)
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(if (r.ok) ok else errorText(r.error))
        }
    }

    val server = Link.prefs.server
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(server?.name ?: "PC", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            when (state) {
                                is LinkState.Connected -> "Conectado · ${state.host}"
                                is LinkState.Connecting -> if (state.reconnecting) "Reconectando…" else "Buscando el PC…"
                                else -> "En pausa"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                state is LinkState.Connected -> MaterialTheme.colorScheme.primary
                                state is LinkState.Connecting && state.reconnecting -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "Más") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Sonido al buscar el móvil") }, onClick = { menu = false; ringSettings = true })
                        DropdownMenuItem(text = { Text("Notificaciones en el PC") }, onClick = {
                            menu = false
                            runCatching { ctx.startActivity(NotifListener.settingsIntent(ctx)) }
                                .onFailure { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                        })
                        DropdownMenuItem(text = { Text("Olvidar este PC") }, onClick = { menu = false; confirmUnpair = true })
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 8.dp,
                bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state is LinkState.Connecting && state.error != null) item {
                if (state.reconnecting) Hint("Reconectando con el PC", "Se ha cortado la conexión (${state.error}). Se reintenta sola.")
                else Hint("No se encuentra el PC", "${state.error}. Comprueba que está encendido y en la misma red (o en Tailscale).")
            }
            if (batteryRestricted) item {
                Hint("Conexión en segundo plano", "Android puede cortar la conexión con la pantalla apagada.") {
                    TextButton(onClick = {
                        ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
                    }) { Text("Permitir") }
                }
            }
            if (!notifAccess && !notifHintDismissed && state is LinkState.Connected && "notifications" in state.capabilities) item {
                Hint("Notificaciones en el PC", "Ve los avisos del móvil en el PC y contesta desde allí.") {
                    Column(horizontalAlignment = Alignment.End) {
                        TextButton(onClick = {
                            runCatching { ctx.startActivity(NotifListener.settingsIntent(ctx)) }
                                .onFailure { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                        }) { Text("Activar") }
                        TextButton(onClick = { notifHintDismissed = true; Link.prefs.notifHintDismissed = true }) { Text("Ahora no") }
                    }
                }
            }
            item { SessionCard(metrics) }
            item {
                val power = allowed("lock")
                val find = allowed("find_pc")
                val share = allowed("clipboard_set")
                val media = allowed("media")
                Section("Acciones") {
                    if (!power && !find && !share && !media) Text(
                        "Este PC no permite acciones a este móvil. Se cambia en el PC: sysbridge permisos.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                    )
                    if (power || find || share) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        if (power) Action(Icons.Rounded.Lock, "Bloquear") { act("lock", "PC bloqueado") }
                        if (power) Action(Icons.Rounded.Bedtime, "Suspender") { confirmSuspend = true }
                        if (find) Action(Icons.Rounded.TravelExplore, "Buscar PC") { act("find_pc", "El PC está pitando") }
                        if (share) Action(Icons.Rounded.ContentPaste, "Portapapeles") {
                            val text = clipboard.getText()?.text
                            if (text.isNullOrEmpty()) scope.launch { snackbar.showSnackbar("El portapapeles del móvil está vacío") }
                            else act("clipboard_set", "Enviado al portapapeles del PC", buildJsonObject { put("text", text) })
                        }
                    }
                    if ((power || find || share) && media) Spacer(Modifier.height(12.dp))
                    if (media) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        SmallAction(Icons.Rounded.SkipPrevious, "Anterior") { act("media", "Anterior", buildJsonObject { put("key", "previous") }) }
                        SmallAction(Icons.Rounded.PlayArrow, "Reproducir o pausar") { act("media", "Reproducir/pausa", buildJsonObject { put("key", "play_pause") }) }
                        SmallAction(Icons.Rounded.SkipNext, "Siguiente") { act("media", "Siguiente", buildJsonObject { put("key", "next") }) }
                        SmallAction(Icons.AutoMirrored.Rounded.VolumeDown, "Bajar volumen") { act("volume", "Volumen −5", buildJsonObject { put("delta", -5) }) }
                        SmallAction(Icons.AutoMirrored.Rounded.VolumeOff, if (muted) "Quitar silencio" else "Silenciar") {
                            muted = !muted
                            act("volume", if (muted) "Silenciado" else "Sonido activado", buildJsonObject { put("mute", muted) })
                        }
                        SmallAction(Icons.AutoMirrored.Rounded.VolumeUp, "Subir volumen") { act("volume", "Volumen +5", buildJsonObject { put("delta", 5) }) }
                    }
                }
            }
            val m = metrics
            if (m == null) {
                if (state is LinkState.Connected) item { Text("Cargando datos del PC…", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            } else {
                item { CpuCard(m) }
                item { MemCard(m) }
                m.arr("gpu").filterIsInstance<JsonObject>().forEach { g -> item { GpuCard(g) } }
                item { NetCard(m) }
                item { DisksCard(m) }
                item { ProcsCard(m) }
            }
            if (state is LinkState.Connected) item { SystemCard(state.info, m) }
        }
    }

    if (ringSettings) RingSettingsDialog { ringSettings = false }
    if (confirmSuspend) AlertDialog(
        onDismissRequest = { confirmSuspend = false },
        title = { Text("¿Suspender el PC?") },
        text = { Text("Se perderá la conexión hasta que el PC despierte.") },
        confirmButton = { TextButton(onClick = { confirmSuspend = false; act("suspend", "Suspendiendo el PC") }) { Text("Suspender") } },
        dismissButton = { TextButton(onClick = { confirmSuspend = false }) { Text("Cancelar") } },
    )
    if (confirmUnpair) AlertDialog(
        onDismissRequest = { confirmUnpair = false },
        title = { Text("¿Olvidar ${server?.name ?: "este PC"}?") },
        text = { Text("El móvil borrará sus claves y el PC dejará de reconocerlo. Para volver a usarlo tendrás que emparejarlo otra vez.") },
        confirmButton = {
            TextButton(onClick = { confirmUnpair = false; scope.launch { Link.unpair() } }) {
                Text("Olvidar", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { confirmUnpair = false }) { Text("Cancelar") } },
    )
}

@Composable
private fun Section(title: String, trailing: String? = null, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                trailing?.let { Text(it, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary) }
            }
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun Hint(title: String, text: String, action: (@Composable () -> Unit)? = null) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(text, style = MaterialTheme.typography.bodySmall)
            }
            action?.invoke()
        }
    }
}

@Composable
private fun Action(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(76.dp)) {
        FilledTonalIconButton(onClick = onClick, modifier = Modifier.size(56.dp)) { Icon(icon, label) }
        Spacer(Modifier.height(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SmallAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, label) }
}

@Composable
private fun Meter(label: String, value: String, fraction: Float?, detail: String? = null) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Row {
            Text(label, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(value, fontWeight = FontWeight.Medium)
        }
        if (fraction != null) {
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(
                progress = { fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(6.dp),
                strokeCap = StrokeCap.Round,
                drawStopIndicator = {},
            )
        }
        detail?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SessionCard(m: JsonObject?) {
    val s = m?.obj("session") ?: return
    val locked = s.bool("locked") == true
    val app = s.obj("activity")?.str("app")?.takeIf { it.isNotEmpty() }
    val title = s.obj("activity")?.str("title")?.takeIf { it.isNotEmpty() && it != app }
    Section("Ahora en el PC") {
        Text(
            when {
                locked -> "Pantalla bloqueada"
                app != null -> app
                else -> "Escritorio"
            },
            style = MaterialTheme.typography.titleLarge,
        )
        if (!locked && title != null) Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (s.bool("extension") == false) Text("La extensión de GNOME no está activa: las órdenes no funcionarán.",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun CpuCard(m: JsonObject) {
    val cpu = m.obj("cpu") ?: return
    val p = cpu.num("percent")
    val parts = listOfNotNull(
        cpu.num("freq")?.let { "%.1f GHz".format(it / 1000) },
        temp(m.obj("temps")?.num("cpu")),
        cpu.arr("load").firstOrNull()?.let { "carga ${it}" },
    )
    Section("Procesador", pct(p)) {
        Meter("Uso", pct(p), p?.let { (it / 100).toFloat() }, parts.joinToString(" · ").ifEmpty { null })
    }
}

@Composable
private fun MemCard(m: JsonObject) {
    val mem = m.obj("mem") ?: return
    val swap = m.obj("swap")
    Section("Memoria", pct(mem.num("percent"))) {
        Meter("RAM", "${bytes(mem.num("used"))} de ${bytes(mem.num("total"))}", mem.num("percent")?.let { (it / 100).toFloat() })
        if ((swap?.num("total") ?: 0.0) > 0)
            Meter("Intercambio", "${bytes(swap?.num("used"))} de ${bytes(swap?.num("total"))}", swap?.num("percent")?.let { (it / 100).toFloat() })
    }
}

@Composable
private fun GpuCard(g: JsonObject) {
    val util = g.num("util")
    Section(g.str("name") ?: "GPU", pct(util)) {
        Meter("Uso", pct(util), util?.let { (it / 100).toFloat() },
            listOfNotNull(temp(g.num("temp")), g.num("power")?.let { "%.0f W".format(it) },
                g.num("fan")?.let { "ventilador %.0f %%".format(it) }).joinToString(" · ").ifEmpty { null })
        val used = g.num("mem_used")
        val total = g.num("mem_total")
        if (used != null && total != null && total > 0)
            Meter("Memoria", "${bytes(used)} de ${bytes(total)}", (used / total).toFloat())
    }
}

@Composable
private fun NetCard(m: JsonObject) {
    val net = m.obj("net") ?: return
    val io = m.obj("disk_io")
    Section("Red y disco") {
        Row {
            Stat("Bajada", rate(net.num("rx")), Modifier.weight(1f))
            Stat("Subida", rate(net.num("tx")), Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row {
            Stat("Lectura", rate(io?.num("read")), Modifier.weight(1f))
            Stat("Escritura", rate(io?.num("write")), Modifier.weight(1f))
        }
    }
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun DisksCard(m: JsonObject) {
    val disks = m.arr("disks").filterIsInstance<JsonObject>()
    if (disks.isEmpty()) return
    Section("Discos", temp(m.obj("temps")?.num("disk"))) {
        disks.forEach { d ->
            Meter(d.str("mount") ?: "?", "${bytes(d.num("used"))} de ${bytes(d.num("total"))}",
                d.num("percent")?.let { (it / 100).toFloat() })
        }
    }
}

@Composable
private fun ProcsCard(m: JsonObject) {
    val procs = m.obj("procs") ?: return
    val top = procs.arr("top_cpu").filterIsInstance<JsonObject>().take(6)
    if (top.isEmpty()) return
    Section("Procesos", procs.int("count")?.toString()) {
        top.forEach { p ->
            Row(Modifier.padding(vertical = 3.dp)) {
                Text(p.str("name") ?: "?", modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(bytes(p.num("mem")), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 12.dp))
                Text("%.1f %%".format(p.num("cpu") ?: 0.0), fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun SystemCard(info: JsonObject, m: JsonObject?) {
    Section("Equipo") {
        val rows = listOfNotNull(
            info.str("hostname")?.let { "Nombre" to it },
            info.str("os")?.let { "Sistema" to it },
            info.str("kernel")?.let { "Núcleo" to it },
            info.str("cpu_model")?.let { "Procesador" to "$it (${info.int("cores")} núcleos, ${info.int("threads")} hilos)" },
            info.num("mem_total")?.let { "Memoria" to bytes(it) },
            m?.num("uptime")?.let { "Encendido" to duration(it) },
            m?.obj("battery")?.let { b -> "Batería" to "${b.int("percent")} %${if (b.bool("charging") == true) " · cargando" else ""}" },
        )
        rows.forEach { (k, v) ->
            Row(Modifier.padding(vertical = 3.dp)) {
                Text(k, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(100.dp))
                Text(v)
            }
        }
    }
}

/** Cuánto tiempo y a qué volumen suena el móvil cuando lo busca el PC. */
@Composable
private fun RingSettingsDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var seconds by remember { mutableFloatStateOf(Link.prefs.ringSeconds.toFloat()) }
    var volume by remember { mutableFloatStateOf(Link.prefs.ringVolume.toFloat()) }
    var testing by remember { mutableStateOf(false) }
    fun save() {
        Link.prefs.ringSeconds = seconds.roundToInt()
        Link.prefs.ringVolume = volume.roundToInt()
    }
    fun close() {
        if (testing) Ringer.stop(ctx)
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = ::close,
        title = { Text("Buscar el móvil") },
        text = {
            Column {
                Text("Cuando el PC busca el móvil, suena el tono de alarma aunque esté en silencio.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                Text("Duración: ${seconds.roundToInt()} s")
                Slider(
                    value = seconds, onValueChange = { seconds = it },
                    valueRange = Prefs.RING_SECONDS.first.toFloat()..Prefs.RING_SECONDS.last.toFloat(),
                )
                Text("Volumen: ${volume.roundToInt()} %")
                Slider(
                    value = volume, onValueChange = { volume = it },
                    valueRange = Prefs.RING_VOLUME.first.toFloat()..Prefs.RING_VOLUME.last.toFloat(),
                )
                TextButton(onClick = {
                    if (testing) Ringer.stop(ctx) else {
                        save()
                        Ringer.start(ctx, "La prueba")
                    }
                    testing = !testing
                }) { Text(if (testing) "Parar" else "Probar") }
            }
        },
        confirmButton = { TextButton(onClick = { save(); close() }) { Text("Guardar") } },
        dismissButton = { TextButton(onClick = ::close) { Text("Cancelar") } },
    )
}
