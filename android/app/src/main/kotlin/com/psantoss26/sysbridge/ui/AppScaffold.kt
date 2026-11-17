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
fun AppScaffold(state: LinkState) {
    val metrics by Link.metrics.collectAsStateWithLifecycle()
    var dest by rememberSaveable { mutableStateOf(Destination.PC) }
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
            Destination.CONTROL -> ControlScreen(state)
            Destination.FILES -> FilesScreen(state)
            Destination.SETTINGS -> SettingsScreen(state)
        }
    }
}
