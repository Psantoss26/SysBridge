package com.psantoss26.sysbridge.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.LinkState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.ui.control.ControlScreen
import com.psantoss26.sysbridge.ui.files.FilesScreen
import com.psantoss26.sysbridge.ui.pc.PcScreen
import com.psantoss26.sysbridge.ui.settings.SettingsScreen

enum class Destination(val icon: ImageVector, val label: Int) {
    PC(Icons.Rounded.Computer, R.string.nav_pc),
    CONTROL(Icons.Rounded.TouchApp, R.string.nav_control),
    FILES(Icons.Rounded.Folder, R.string.nav_files),
    SETTINGS(Icons.Rounded.Settings, R.string.nav_settings),
}

/** La app emparejada: barra de navegación abajo en el móvil y lateral en tablet o plegable. */
@Composable
fun AppScaffold(
    state: LinkState,
    incoming: String? = null,
    onLinkUsed: () -> Unit = {},
    openTarget: String? = null,
    onTargetUsed: () -> Unit = {},
) {
    val metrics by Link.metrics.collectAsStateWithLifecycle()
    var dest by rememberSaveable { mutableStateOf(Destination.PC) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var controlSub by remember { mutableStateOf<String?>(null) }
    // Accesos directos: Ratón y teclado, Presentación, Archivos.
    LaunchedEffect(openTarget) {
        when (openTarget) {
            "touchpad", "presenter" -> { dest = Destination.CONTROL; controlSub = openTarget }
            "files" -> dest = Destination.FILES
        }
        if (openTarget != null) onTargetUsed()
    }
    // Emparejar otro PC (desde Ajustes, o un enlace sysbridge://pair abierto con la app ya emparejada).
    if (adding || incoming != null) {
        PairScreen(incoming, onLinkUsed = onLinkUsed, onCancel = { adding = false; onLinkUsed() },
            onPaired = { adding = false; dest = Destination.PC })
        return
    }
    NavigationSuiteScaffold(
        navigationSuiteItems = {
            Destination.entries.forEach { d ->
                item(
                    selected = d == dest,
                    onClick = { dest = d },
                    icon = { Icon(d.icon, null) },
                    label = { Text(stringResource(d.label)) },
                )
            }
        },
    ) {
        when (dest) {
            Destination.PC -> PcScreen(state, metrics, onReviewPermissions = { dest = Destination.SETTINGS })
            Destination.CONTROL -> ControlScreen(state, controlSub) { controlSub = null }
            Destination.FILES -> FilesScreen(state)
            Destination.SETTINGS -> SettingsScreen(state, onAddPc = { adding = true })
        }
    }
}
