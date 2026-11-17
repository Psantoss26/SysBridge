package com.psantoss26.sysbridge.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.psantoss26.sysbridge.BuildConfig
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.LinkState
import com.psantoss26.sysbridge.Prefs
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.Ringer
import com.psantoss26.sysbridge.ui.components.SectionCard
import com.psantoss26.sysbridge.ui.files.clickableRow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Ajustes: el PC emparejado, los permisos que necesita la app, buscar el móvil y acerca de. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: LinkState) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var perms by remember { mutableStateOf(appPermissions(ctx)) }
    var confirmUnpair by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        perms = appPermissions(ctx)
        onPauseOrDispose { }
    }
    val server = Link.server
    val pcName = server?.name ?: stringResource(R.string.pc_default_name)

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.nav_settings)) }) }) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 8.dp,
                bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SectionCard(stringResource(R.string.paired_pc)) {
                    InfoRow(stringResource(R.string.host_name), pcName)
                    server?.user?.takeIf { it.isNotEmpty() }?.let { InfoRow(stringResource(R.string.pc_user), it) }
                    if (state is LinkState.Connected) InfoRow(stringResource(R.string.pc_address), state.host)
                    InfoRow(stringResource(R.string.pc_status), when (state) {
                        is LinkState.Connected -> stringResource(R.string.connected)
                        is LinkState.Connecting -> stringResource(if (state.reconnecting) R.string.state_reconnecting else R.string.state_searching)
                        else -> stringResource(R.string.state_paused)
                    })
                    Spacer(Modifier.height(8.dp))
                    val unlock = when {
                        !Link.prefs.unlockKey -> R.string.unlock_no_key
                        state is LinkState.Connected && !state.unlockEnabled -> R.string.unlock_off_pc
                        else -> R.string.unlock_on
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Fingerprint, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(stringResource(R.string.unlock), style = MaterialTheme.typography.bodyLarge)
                            Text(stringResource(unlock), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(onClick = { confirmUnpair = true }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.LinkOff, null, tint = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.forget_pc), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            item {
                Text(stringResource(R.string.app_permissions), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 8.dp))
                Text(stringResource(R.string.app_permissions_text), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                Card {
                    perms.forEachIndexed { i, p ->
                        if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        ListItem(
                            headlineContent = { Text(stringResource(p.title)) },
                            supportingContent = { Text(stringResource(p.why)) },
                            leadingContent = {
                                Icon(
                                    when {
                                        p.granted -> Icons.Rounded.CheckCircle
                                        p.required -> Icons.Rounded.ErrorOutline
                                        else -> Icons.Rounded.RadioButtonUnchecked
                                    },
                                    null,
                                    tint = when {
                                        p.granted -> MaterialTheme.colorScheme.primary
                                        p.required -> MaterialTheme.colorScheme.error
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            },
                            trailingContent = {
                                Text(stringResource(when {
                                    p.granted -> R.string.granted
                                    p.required -> R.string.missing
                                    else -> R.string.optional
                                }), style = MaterialTheme.typography.labelMedium)
                            },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier = Modifier.clickableRow { p.open(ctx) },
                        )
                    }
                }
            }
            item { RingSettings() }
            item {
                SectionCard(stringResource(R.string.about)) {
                    InfoRow(stringResource(R.string.version), BuildConfig.VERSION_NAME)
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.about_text), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    if (confirmUnpair) AlertDialog(
        onDismissRequest = { confirmUnpair = false },
        icon = { Icon(Icons.Rounded.LinkOff, null) },
        title = { Text(stringResource(R.string.forget_title, pcName)) },
        text = { Text(stringResource(R.string.forget_text)) },
        confirmButton = {
            TextButton(onClick = { confirmUnpair = false; scope.launch { Link.unpair() } }) {
                Text(stringResource(R.string.forget), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { confirmUnpair = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.padding(vertical = 3.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(96.dp))
        Text(value)
    }
}

/** Cuánto tiempo y a qué volumen suena el móvil cuando lo busca el PC; se guarda al soltar. */
@Composable
private fun RingSettings() {
    val ctx = LocalContext.current
    var seconds by remember { mutableFloatStateOf(Link.prefs.ringSeconds.toFloat()) }
    var volume by remember { mutableFloatStateOf(Link.prefs.ringVolume.toFloat()) }
    var testing by remember { mutableStateOf(false) }
    fun save() {
        Link.prefs.ringSeconds = seconds.roundToInt()
        Link.prefs.ringVolume = volume.roundToInt()
    }
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose { if (testing) { Ringer.stop(ctx); testing = false } }
    }
    SectionCard(stringResource(R.string.ring_title)) {
        Text(stringResource(R.string.ring_text), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.ring_duration, seconds.roundToInt()))
        Slider(
            value = seconds, onValueChange = { seconds = it }, onValueChangeFinished = ::save,
            valueRange = Prefs.RING_SECONDS.first.toFloat()..Prefs.RING_SECONDS.last.toFloat(),
        )
        Text(stringResource(R.string.ring_volume, volume.roundToInt()))
        Slider(
            value = volume, onValueChange = { volume = it }, onValueChangeFinished = ::save,
            valueRange = Prefs.RING_VOLUME.first.toFloat()..Prefs.RING_VOLUME.last.toFloat(),
        )
        TextButton(onClick = {
            if (testing) Ringer.stop(ctx) else {
                save()
                Ringer.start(ctx, ctx.getString(R.string.ring_test_source))
            }
            testing = !testing
        }) { Text(stringResource(if (testing) R.string.ring_stop else R.string.ring_test)) }
    }
}
