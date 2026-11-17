package com.psantoss26.sysbridge.ui.control

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.LinkState
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.errorText
import com.psantoss26.sysbridge.ui.components.ActionTile
import com.psantoss26.sysbridge.ui.components.EmptyState
import com.psantoss26.sysbridge.ui.components.LinkTitle
import com.psantoss26.sysbridge.ui.components.SectionCard
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Órdenes al PC: sesión, portapapeles y multimedia. Solo se ve lo que el PC permite a este móvil. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ControlScreen(state: LinkState) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    var muted by remember { mutableStateOf(false) }
    var confirmSuspend by remember { mutableStateOf(false) }
    val connected = state is LinkState.Connected
    // Sin conexión se enseña todo (desactivado): los permisos se conocen al conectar.
    fun allowed(action: String) = (state as? LinkState.Connected)?.allows(action) ?: true

    fun act(action: String, ok: Int, args: JsonObject = JsonObject(emptyMap())) {
        scope.launch {
            val r = Link.command(action, args)
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(if (r.ok) ctx.getString(ok) else errorText(r.error))
        }
    }

    Scaffold(topBar = { TopAppBar(title = { LinkTitle(state) }) }, snackbarHost = { SnackbarHost(snackbar) }) { pad ->
        val power = allowed("lock")
        val find = allowed("find_pc")
        val share = allowed("clipboard_set")
        val media = allowed("media")
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 8.dp,
                bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!connected) item {
                EmptyState(Icons.Rounded.CloudOff, stringResource(R.string.offline_title), stringResource(R.string.offline_text))
            }
            if (!power && !find && !share && !media) item {
                Text(stringResource(R.string.nothing_allowed), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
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
            if (share) item {
                SectionCard(stringResource(R.string.clipboard)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.send_clipboard_text), Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FilledTonalIconButton(enabled = connected, modifier = Modifier.size(56.dp), onClick = {
                            val text = clipboard.getText()?.text
                            if (text.isNullOrEmpty()) scope.launch { snackbar.showSnackbar(ctx.getString(R.string.clipboard_empty)) }
                            else act("clipboard_set", R.string.done_clipboard, buildJsonObject { put("text", text) })
                        }) { Icon(Icons.Rounded.ContentPaste, stringResource(R.string.send_clipboard)) }
                    }
                }
            }
            if (media) item {
                SectionCard(stringResource(R.string.media)) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            FilledTonalIconButton(enabled = connected, modifier = Modifier.size(56.dp), onClick = {
                                act("media", R.string.done_previous, buildJsonObject { put("key", "previous") })
                            }) { Icon(Icons.Rounded.SkipPrevious, stringResource(R.string.previous)) }
                            FilledIconButton(enabled = connected, modifier = Modifier.size(80.dp), onClick = {
                                act("media", R.string.done_play_pause, buildJsonObject { put("key", "play_pause") })
                            }) { Icon(Icons.Rounded.PlayArrow, stringResource(R.string.play_pause), Modifier.size(40.dp)) }
                            FilledTonalIconButton(enabled = connected, modifier = Modifier.size(56.dp), onClick = {
                                act("media", R.string.done_next, buildJsonObject { put("key", "next") })
                            }) { Icon(Icons.Rounded.SkipNext, stringResource(R.string.next)) }
                        }
                        Text(stringResource(R.string.volume), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            FilledTonalIconButton(enabled = connected, modifier = Modifier.size(56.dp), onClick = {
                                act("volume", R.string.done_volume_down, buildJsonObject { put("delta", -5) })
                            }) { Icon(Icons.AutoMirrored.Rounded.VolumeDown, stringResource(R.string.volume_down)) }
                            FilledTonalIconToggleButton(checked = muted, enabled = connected, modifier = Modifier.size(56.dp),
                                onCheckedChange = {
                                    muted = it
                                    act("volume", if (it) R.string.done_muted else R.string.done_unmuted, buildJsonObject { put("mute", it) })
                                }) {
                                Icon(Icons.AutoMirrored.Rounded.VolumeOff, stringResource(if (muted) R.string.unmute else R.string.mute))
                            }
                            FilledTonalIconButton(enabled = connected, modifier = Modifier.size(56.dp), onClick = {
                                act("volume", R.string.done_volume_up, buildJsonObject { put("delta", 5) })
                            }) { Icon(Icons.AutoMirrored.Rounded.VolumeUp, stringResource(R.string.volume_up)) }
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
            TextButton(onClick = { confirmSuspend = false; act("suspend", R.string.done_suspending) }) {
                Text(stringResource(R.string.suspend))
            }
        },
        dismissButton = { TextButton(onClick = { confirmSuspend = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
