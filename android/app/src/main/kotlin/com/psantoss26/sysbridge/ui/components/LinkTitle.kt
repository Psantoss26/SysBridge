package com.psantoss26.sysbridge.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.LinkState
import com.psantoss26.sysbridge.R

/** Título de las barras superiores: el nombre del PC y cómo está la conexión. */
@Composable
fun LinkTitle(state: LinkState) {
    Column {
        Text(Link.server?.name ?: stringResource(R.string.pc_default_name), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            when (state) {
                is LinkState.Connected -> stringResource(R.string.state_connected, state.host)
                is LinkState.Connecting -> stringResource(if (state.reconnecting) R.string.state_reconnecting else R.string.state_searching)
                is LinkState.Offline -> stringResource(if (state.shutdown) R.string.state_pc_off else R.string.state_pc_away)
                else -> stringResource(R.string.state_paused)
            },
            style = MaterialTheme.typography.bodySmall,
            color = when {
                state is LinkState.Connected -> MaterialTheme.colorScheme.primary
                state is LinkState.Connecting && state.reconnecting -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

/** Snackbar sencilla: el texto de una orden que acaba de terminar. */
fun interface Notice {
    fun show(text: String)
}
