package com.psantoss26.sysbridge.ui.control

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.LinkState
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.core.Macro
import com.psantoss26.sysbridge.core.MediaState
import com.psantoss26.sysbridge.errorText
import com.psantoss26.sysbridge.ui.components.ActionTile
import com.psantoss26.sysbridge.ui.components.EmptyState
import com.psantoss26.sysbridge.ui.components.LinkTitle
import com.psantoss26.sysbridge.ui.components.SectionCard
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private enum class Sub { TOUCHPAD, PRESENTER }

private data class PowerAction(val action: String, val label: Int, val icon: ImageVector)

private val POWER = listOf(
    PowerAction("poweroff", R.string.power_off, Icons.Rounded.PowerSettingsNew),
    PowerAction("reboot", R.string.reboot, Icons.Rounded.RestartAlt),
    PowerAction("hibernate", R.string.hibernate, Icons.Rounded.Snooze),
    PowerAction("logout", R.string.logout, Icons.AutoMirrored.Rounded.Logout),
)

/** Órdenes al PC. Solo se ve lo que el PC permite a este móvil; Touchpad y Presentación abren su pantalla. */
@Composable
fun ControlScreen(state: LinkState, open: String? = null, onOpened: () -> Unit = {}) {
    var sub by rememberSaveable { mutableStateOf<Sub?>(null) }
    androidx.compose.runtime.LaunchedEffect(open) {
        when (open) {
            "touchpad" -> sub = Sub.TOUCHPAD
            "presenter" -> sub = Sub.PRESENTER
        }
        if (open != null) onOpened()
    }
    val media by Link.media.collectAsStateWithLifecycle()
    val macros by Link.macros.collectAsStateWithLifecycle()
    // Lo que suena en el PC solo se pide con esta pantalla a la vista.
    LifecycleStartEffect(Unit) {
        Link.watchMedia(true)
        onStopOrDispose { Link.watchMedia(false) }
    }
    when (sub) {
        Sub.TOUCHPAD -> TouchpadScreen { sub = null }
        Sub.PRESENTER -> PresenterScreen { sub = null }
        null -> ControlHome(state, media, macros) { sub = it }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ControlHome(state: LinkState, media: MediaState?, macros: List<Macro>, open: (Sub) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    var confirmSuspend by remember { mutableStateOf(false) }
    var confirmPower by remember { mutableStateOf<PowerAction?>(null) }
    var confirmMacro by remember { mutableStateOf<Macro?>(null) }
    val connected = state is LinkState.Connected
    // Sin conexión se enseña todo (desactivado): los permisos se conocen al conectar.
    fun allowed(action: String) = (state as? LinkState.Connected)?.allows(action) ?: true
    val pcInput = (state as? LinkState.Connected)?.permissions?.get("pc_input") ?: true

    fun say(text: String) = scope.launch {
        snackbar.currentSnackbarData?.dismiss()
        snackbar.showSnackbar(text)
    }

    /** [ok] = 0: sin aviso si sale bien (p. ej. multimedia, que ya se ve en la tarjeta). */
    fun act(action: String, ok: Int, args: JsonObject = JsonObject(emptyMap()), okText: String? = null) {
        scope.launch {
            val r = Link.command(action, args)
            when {
                !r.ok -> say(errorText(r.error))
                okText != null -> say(okText)
                ok != 0 -> say(ctx.getString(ok))
            }
        }
    }

    Scaffold(topBar = { TopAppBar(title = { LinkTitle(state) }) }, snackbarHost = { SnackbarHost(snackbar) }) { pad ->
        val power = allowed("lock")
        val find = allowed("find_pc")
        val share = allowed("clipboard_set")
        val mediaOk = allowed("media")
        val powerOff = allowed("power")
        val macrosOk = allowed("macro_run") && macros.isNotEmpty()
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 8.dp,
                bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!connected) item {
                EmptyState(Icons.Rounded.CloudOff, stringResource(R.string.offline_title), stringResource(R.string.offline_text))
            }
            if (!power && !find && !share && !mediaOk && !powerOff && !pcInput) item {
                Text(stringResource(R.string.nothing_allowed), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
            }
            if (pcInput) item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionTile(Icons.Rounded.Mouse, stringResource(R.string.touchpad), Modifier.weight(1f), connected) { open(Sub.TOUCHPAD) }
                    ActionTile(Icons.Rounded.Slideshow, stringResource(R.string.presenter), Modifier.weight(1f), connected) { open(Sub.PRESENTER) }
                }
            }
            if (power || find) item {
                SectionCard(stringResource(R.string.session)) {
                    // En pantallas estrechas las teclas pasan a otra fila antes que partir las palabras.
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                        maxItemsInEachRow = 3) {
                        if (power) ActionTile(Icons.Rounded.Lock, stringResource(R.string.lock), Modifier.weight(1f).widthIn(min = 96.dp), connected) {
                            act("lock", R.string.done_locked)
                        }
                        if (power) ActionTile(Icons.Rounded.Bedtime, stringResource(R.string.suspend), Modifier.weight(1f).widthIn(min = 96.dp), connected) {
                            confirmSuspend = true
                        }
                        if (find) ActionTile(Icons.Rounded.TravelExplore, stringResource(R.string.find_pc), Modifier.weight(1f).widthIn(min = 96.dp), connected) {
                            act("find_pc", R.string.done_find)
                        }
                    }
                }
            }
            if (mediaOk) item { MediaCard(media, connected) { a, ok, args -> act(a, ok, args) } }
            if (share) item {
                SectionCard(stringResource(R.string.clipboard)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.send_clipboard_text), Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FilledTonalIconButton(enabled = connected, modifier = Modifier.size(56.dp), onClick = {
                            val text = clipboard.getText()?.text
                            if (text.isNullOrEmpty()) say(ctx.getString(R.string.clipboard_empty))
                            else act("clipboard_set", R.string.done_clipboard, buildJsonObject { put("text", text) })
                        }) { Icon(Icons.Rounded.ContentPaste, stringResource(R.string.send_clipboard)) }
                    }
                }
            }
            if (macrosOk) item {
                SectionCard(stringResource(R.string.macros_section)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                        maxItemsInEachRow = 3) {
                        macros.forEach { m ->
                            ActionTile(Icons.Rounded.PlayCircle, m.name, Modifier.weight(1f).widthIn(min = 96.dp), connected) {
                                if (m.confirm) confirmMacro = m
                                else act("macro_run", 0, buildJsonObject { put("id", m.id) }, ctx.getString(R.string.macro_done, m.name))
                            }
                        }
                    }
                }
            }
            if (powerOff) item {
                SectionCard(stringResource(R.string.power_section)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                        maxItemsInEachRow = 2) {
                        POWER.forEach { p ->
                            ActionTile(p.icon, stringResource(p.label), Modifier.weight(1f).widthIn(min = 120.dp), connected) { confirmPower = p }
                        }
                    }
                }
            }
        }
    }

    if (confirmSuspend) AlertDialog(
        onDismissRequest = { confirmSuspend = false },
        icon = { Icon(Icons.Rounded.Bedtime, null) },
        title = { Text(stringResource(R.string.suspend_title)) },
        text = { Text(stringResource(R.string.suspend_text)) },
        confirmButton = {
            TextButton(onClick = { confirmSuspend = false; act("suspend", R.string.done_suspending) }) { Text(stringResource(R.string.suspend)) }
        },
        dismissButton = { TextButton(onClick = { confirmSuspend = false }) { Text(stringResource(R.string.cancel)) } },
    )
    confirmPower?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmPower = null },
            icon = { Icon(p.icon, null) },
            title = { Text(stringResource(R.string.power_confirm_title, stringResource(p.label))) },
            text = { Text(stringResource(R.string.power_confirm_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmPower = null
                    act("power", R.string.power_done, buildJsonObject { put("action", p.action) })
                }) { Text(stringResource(p.label), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmPower = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    confirmMacro?.let { m ->
        AlertDialog(
            onDismissRequest = { confirmMacro = null },
            title = { Text(stringResource(R.string.macro_confirm_title, m.name)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmMacro = null
                    act("macro_run", 0, buildJsonObject { put("id", m.id) }, ctx.getString(R.string.macro_done, m.name))
                }) { Text(stringResource(R.string.run)) }
            },
            dismissButton = { TextButton(onClick = { confirmMacro = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
