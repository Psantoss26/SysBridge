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
import androidx.compose.material3.Switch
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.content.Intent
import android.provider.Settings
import com.psantoss26.sysbridge.mirror.ControlService
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.saveable.rememberSaveable
import com.psantoss26.sysbridge.comm.Contacts
import com.psantoss26.sysbridge.comm.Gallery
import com.psantoss26.sysbridge.comm.PhoneFiles
import com.psantoss26.sysbridge.comm.Sms
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.psantoss26.sysbridge.mirror.Mirror
import com.psantoss26.sysbridge.mirror.MirrorService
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
fun SettingsScreen(state: LinkState, onAddPc: () -> Unit = {}) {
    var showActivity by rememberSaveable { mutableStateOf(false) }
    if (showActivity) {
        ActivityScreen { showActivity = false }
        return
    }
    val ctx = LocalContext.current
    val pcsChanged by Link.pcs.collectAsStateWithLifecycle()
    // La lista sale de las preferencias: se vuelve a leer al emparejar, olvidar o cambiar de PC.
    val pcs = remember(pcsChanged, state) { Link.prefs.servers }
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
                        is LinkState.Offline -> stringResource(if (state.shutdown) R.string.state_pc_off else R.string.state_pc_away)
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
                    if (pcs.size > 1) {
                        Spacer(Modifier.height(12.dp))
                        Text(stringResource(R.string.pcs), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.pcs_text), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        pcs.forEach { pc ->
                            val active = pc.serverId == server?.serverId
                            Row(
                                Modifier.fillMaxWidth().selectable(selected = active, role = Role.RadioButton,
                                    onClick = { Link.switchTo(pc.serverId) }).padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = active, onClick = null)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(pc.name, style = MaterialTheme.typography.bodyLarge)
                                    Text(if (active) stringResource(R.string.active_pc) else pc.user,
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(onClick = onAddPc, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.Add, null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.add_pc))
                    }
                    Spacer(Modifier.height(8.dp))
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
            item { ScreenSettings() }
            item { CommSettings() }
            item { MediaSettings() }
            item { ActivityCard { showActivity = true } }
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

/** Pantalla en el PC: los dos interruptores (apagados de serie) y el servicio de accesibilidad. */
@Composable
private fun ScreenSettings() {
    val ctx = LocalContext.current
    var share by remember { mutableStateOf(Link.prefs.screenShare) }
    var control by remember { mutableStateOf(Link.prefs.screenControl) }
    var service by remember { mutableStateOf(ControlService.enabled(ctx)) }
    val live by Mirror.live.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        service = ControlService.enabled(ctx)
        onPauseOrDispose { }
    }
    SectionCard(stringResource(R.string.screen_section)) {
        Text(stringResource(R.string.screen_section_text), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (live) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Rounded.ScreenShare, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Text(stringResource(R.string.sharing_now), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                TextButton(onClick = { MirrorService.stop(ctx) }) { Text(stringResource(R.string.mirror_stop)) }
            }
        }
        SwitchRow(stringResource(R.string.screen_share), stringResource(R.string.screen_share_why), share) {
            share = it
            Link.prefs.screenShare = it
            if (!it) MirrorService.stop(ctx)
        }
        SwitchRow(stringResource(R.string.screen_control), stringResource(R.string.screen_control_why), control, enabled = share) {
            control = it
            Link.prefs.screenControl = it
            MirrorService.current?.sendMeta()
        }
        if (share && control) Row(
            Modifier.fillMaxWidth().clickableRow {
                runCatching { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }.padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (service) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline, null,
                tint = if (service) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.control_service), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(if (service) R.string.control_service_on else R.string.control_service_off),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Comunicación: SMS y contactos (apagados de serie, piden el permiso de Android al encenderlos) y portapapeles. */
@Composable
private fun CommSettings() {
    val ctx = LocalContext.current
    var sms by remember { mutableStateOf(Link.prefs.smsShare && Sms.allowed(ctx)) }
    var contacts by remember { mutableStateOf(Link.prefs.contactsShare && Contacts.allowed(ctx)) }
    var clip by remember { mutableStateOf(Link.prefs.clipboardReceive) }
    var dnd by remember { mutableStateOf(Link.prefs.dndSync) }
    var waitingDnd by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        if (waitingDnd) {
            waitingDnd = false
            dnd = ctx.getSystemService(android.app.NotificationManager::class.java).isNotificationPolicyAccessGranted
            Link.prefs.dndSync = dnd
        }
        onPauseOrDispose { }
    }
    val askSms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        sms = res.values.all { it }
        Link.prefs.smsShare = sms
        if (!sms) Toast.makeText(ctx, R.string.android_permission_missing, Toast.LENGTH_LONG).show()
    }
    val askContacts = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        contacts = ok
        Link.prefs.contactsShare = ok
        if (!ok) Toast.makeText(ctx, R.string.android_permission_missing, Toast.LENGTH_LONG).show()
    }
    SectionCard(stringResource(R.string.comm_section)) {
        Text(stringResource(R.string.comm_section_text), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        SwitchRow(stringResource(R.string.sms_share), stringResource(R.string.sms_share_why), sms) { on ->
            if (on && !Sms.allowed(ctx)) askSms.launch(Sms.PERMISSIONS)
            else { sms = on; Link.prefs.smsShare = on }
        }
        SwitchRow(stringResource(R.string.contacts_share), stringResource(R.string.contacts_share_why), contacts) { on ->
            if (on && !Contacts.allowed(ctx)) askContacts.launch(android.Manifest.permission.READ_CONTACTS)
            else { contacts = on; Link.prefs.contactsShare = on }
        }
        SwitchRow(stringResource(R.string.clipboard_receive), stringResource(R.string.clipboard_receive_why), clip) {
            clip = it
            Link.prefs.clipboardReceive = it
        }
        SwitchRow(stringResource(R.string.dnd_sync), stringResource(R.string.dnd_sync_why), dnd) { on ->
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
            if (on && !nm.isNotificationPolicyAccessGranted) {
                waitingDnd = true
                runCatching { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
            } else { dnd = on; Link.prefs.dndSync = on }
        }
    }
}

/** Archivos (acceso a todos los archivos, en los ajustes de Android), fotos y cámara; apagados de serie. */
@Composable
private fun MediaSettings() {
    val ctx = LocalContext.current
    var files by remember { mutableStateOf(Link.prefs.filesShare && PhoneFiles.allowed()) }
    var gallery by remember { mutableStateOf(Link.prefs.galleryShare && Gallery.allowed(ctx)) }
    var camera by remember { mutableStateOf(Link.prefs.cameraShare) }
    var waitingFiles by remember { mutableStateOf(false) }
    // Al volver de los ajustes de Android, se mira si dio el acceso a todos los archivos.
    LifecycleResumeEffect(Unit) {
        if (waitingFiles) {
            waitingFiles = false
            files = PhoneFiles.allowed()
            Link.prefs.filesShare = files
            if (!files) Toast.makeText(ctx, R.string.android_permission_missing, Toast.LENGTH_LONG).show()
        }
        onPauseOrDispose { }
    }
    val askGallery = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        gallery = Gallery.allowed(ctx)
        Link.prefs.galleryShare = gallery
        if (!gallery) Toast.makeText(ctx, R.string.android_permission_missing, Toast.LENGTH_LONG).show()
    }
    SectionCard(stringResource(R.string.media_section)) {
        Text(stringResource(R.string.media_section_text), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        SwitchRow(stringResource(R.string.files_share), stringResource(R.string.files_share_why), files) { on ->
            if (on && !PhoneFiles.allowed()) {
                waitingFiles = true
                runCatching {
                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:${ctx.packageName}")))
                }.onFailure { ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            } else { files = on; Link.prefs.filesShare = on }
        }
        SwitchRow(stringResource(R.string.gallery_share), stringResource(R.string.gallery_share_why), gallery) { on ->
            if (on && !Gallery.allowed(ctx)) askGallery.launch(Gallery.PERMISSIONS)
            else { gallery = on; Link.prefs.galleryShare = on }
        }
        SwitchRow(stringResource(R.string.camera_share), stringResource(R.string.camera_share_why), camera) {
            camera = it
            Link.prefs.cameraShare = it
            if (!it) com.psantoss26.sysbridge.mirror.CameraService.stop(ctx)
        }
    }
}

@Composable
private fun SwitchRow(title: String, text: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** Cuánto tiempo y a qué volumen suena el móvil cuando lo busca el PC; se guarda al soltar. */
@Composable
private fun RingSettings() {
    val ctx = LocalContext.current
    var seconds by remember { mutableFloatStateOf(Link.prefs.ringSeconds.toFloat()) }
    var volume by remember { mutableFloatStateOf(Link.prefs.ringVolume.toFloat()) }
    var testing by remember { mutableStateOf(false) }
    var flash by remember { mutableStateOf(Link.prefs.ringFlash) }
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
        SwitchRow(stringResource(R.string.ring_flash), stringResource(R.string.ring_flash_why), flash) {
            flash = it
            Link.prefs.ringFlash = it
        }
        TextButton(onClick = {
            if (testing) Ringer.stop(ctx) else {
                save()
                Ringer.start(ctx, ctx.getString(R.string.ring_test_source))
            }
            testing = !testing
        }) { Text(stringResource(if (testing) R.string.ring_stop else R.string.ring_test)) }
    }
}
