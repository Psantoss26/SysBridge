package com.psantoss26.sysbridge.ui.pc

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.PowerSettingsNew
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import com.psantoss26.sysbridge.core.int
import com.psantoss26.sysbridge.core.long
import com.psantoss26.sysbridge.core.str
import com.psantoss26.sysbridge.errorText
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import androidx.compose.material.icons.rounded.SyncProblem
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.LinkState
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.core.arr
import com.psantoss26.sysbridge.ui.components.EmptyState
import com.psantoss26.sysbridge.ui.components.HintCard
import com.psantoss26.sysbridge.ui.components.LinkTitle
import com.psantoss26.sysbridge.ui.settings.appPermissions
import kotlinx.serialization.json.JsonObject

/** Lo que pasa en el PC: sesión, métricas en directo y datos del equipo. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PcScreen(state: LinkState, metrics: JsonObject?, onReviewPermissions: () -> Unit) {
    val ctx = LocalContext.current
    var missing by remember { mutableIntStateOf(0) }
    var kill by remember { mutableStateOf<JsonObject?>(null) }
    val scope = rememberCoroutineScope()

    // Las métricas solo se piden mientras esta pantalla está a la vista.
    LifecycleStartEffect(Unit) {
        Link.watchMetrics(true)
        onStopOrDispose { Link.watchMetrics(false) }
    }
    LifecycleResumeEffect(Unit) {
        missing = appPermissions(ctx).count { it.required && !it.granted }
        onPauseOrDispose { }
    }

    Scaffold(topBar = { TopAppBar(title = { LinkTitle(state) }) }) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 8.dp,
                bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state is LinkState.Connecting && state.error != null) item {
                if (state.reconnecting) HintCard(stringResource(R.string.hint_reconnecting_title),
                    stringResource(R.string.hint_reconnecting_text, state.error), Icons.Rounded.SyncProblem)
                else HintCard(stringResource(R.string.hint_not_found_title),
                    stringResource(R.string.hint_not_found_text, state.error), Icons.Rounded.CloudOff)
            }
            // En reposo no se busca seguido: si lo acabas de encender, se busca a petición.
            if (state is LinkState.Offline) item {
                HintCard(stringResource(if (state.shutdown) R.string.hint_pc_off_title else R.string.hint_pc_away_title),
                    stringResource(R.string.hint_idle_text), Icons.Rounded.CloudOff) {
                    TextButton(onClick = { Link.retryNow() }) { Text(stringResource(R.string.search_now)) }
                }
            }
            if (missing > 0) item {
                HintCard(stringResource(R.string.hint_permissions_title), stringResource(R.string.hint_permissions_text),
                    Icons.Rounded.WarningAmber) {
                    TextButton(onClick = onReviewPermissions) { Text(stringResource(R.string.hint_permissions_action)) }
                }
            }
            val m = metrics
            if (state !is LinkState.Connected && m == null) item {
                EmptyState(Icons.Rounded.CloudOff, stringResource(R.string.offline_title), stringResource(R.string.offline_text))
            }
            // Sin conexión, si se conoce la MAC del PC: encenderlo por la red.
            if (state !is LinkState.Connected && Link.prefs.wol.isNotEmpty()) item {
                HintCard(stringResource(R.string.wake_pc), stringResource(R.string.wake_pc_text), Icons.Rounded.PowerSettingsNew) {
                    TextButton(onClick = {
                        scope.launch {
                            val ok = Link.wakePc()
                            Toast.makeText(ctx, if (ok) R.string.wake_sent else R.string.wake_failed, Toast.LENGTH_LONG).show()
                            Link.kick()
                        }
                    }) { Text(stringResource(R.string.wake_pc)) }
                }
            }
            item { SessionCard(m) }
            if (m == null) {
                if (state is LinkState.Connected) item {
                    Text(stringResource(R.string.loading_pc), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                item { CpuCard(m) }
                item { MemCard(m) }
                items(m.arr("gpu").filterIsInstance<JsonObject>()) { g -> GpuCard(g) }
                item { NetCard(m) }
                item { DisksCard(m) }
                item {
                    val canKill = (state as? LinkState.Connected)?.allows("process_kill") == true
                    ProcsCard(m, if (canKill) { p -> kill = p } else null)
                }
            }
            if (state is LinkState.Connected) item { SystemCard(state.info, m) }
        }
    }

    kill?.let { p ->
        val name = p.str("name") ?: "?"
        AlertDialog(
            onDismissRequest = { kill = null },
            title = { Text(stringResource(R.string.kill_title, name)) },
            text = { Text(stringResource(R.string.kill_text)) },
            confirmButton = {
                TextButton(onClick = {
                    kill = null
                    scope.launch {
                        val r = Link.command("process_kill", buildJsonObject {
                            put("pid", p.int("pid") ?: 0); put("name", name); put("started", p.long("started") ?: 0)
                        })
                        Toast.makeText(ctx, if (r.ok) ctx.getString(R.string.kill_done, name) else errorText(r.error), Toast.LENGTH_SHORT).show()
                    }
                }) { Text(stringResource(R.string.kill), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { kill = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
