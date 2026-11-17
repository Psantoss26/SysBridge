package com.psantoss26.sysbridge.ui.pc

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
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
                item { ProcsCard(m) }
            }
            if (state is LinkState.Connected) item { SystemCard(state.info, m) }
        }
    }
}
