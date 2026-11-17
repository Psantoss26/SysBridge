package com.psantoss26.sysbridge.ui.settings

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Message
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.ScreenShare
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.psantoss26.sysbridge.History
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.ui.components.EmptyState
import com.psantoss26.sysbridge.ui.components.SectionCard

private fun icon(kind: History.Kind): ImageVector = when (kind) {
    History.Kind.FILE_IN -> Icons.Rounded.Download
    History.Kind.FILE_OUT -> Icons.Rounded.Upload
    History.Kind.LINK_IN -> Icons.Rounded.Link
    History.Kind.SMS_OUT -> Icons.AutoMirrored.Rounded.Message
    History.Kind.FS_CHANGE -> Icons.Rounded.EditNote
    History.Kind.SCREEN -> Icons.Rounded.ScreenShare
    History.Kind.CAMERA -> Icons.Rounded.CameraAlt
    History.Kind.UNLOCK -> Icons.Rounded.Fingerprint
}

@Composable
private fun EntryRow(e: History.Entry) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon(e.kind), null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(e.text, style = MaterialTheme.typography.bodyMedium)
            Text(DateUtils.getRelativeTimeSpanString(e.time).toString(), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Tarjeta de Ajustes: lo último que ha hecho el PC, y «Ver todo». */
@Composable
fun ActivityCard(onOpen: () -> Unit) {
    val entries by History.entries.collectAsStateWithLifecycle()
    SectionCard(stringResource(R.string.activity)) {
        Text(stringResource(R.string.activity_text), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (entries.isEmpty()) Text(stringResource(R.string.activity_empty), Modifier.padding(top = 8.dp))
        entries.take(3).forEach { EntryRow(it) }
        if (entries.size > 3) TextButton(onClick = onOpen) { Text("${stringResource(R.string.activity)} (${entries.size})") }
    }
}

/** Toda la actividad, con «Borrar». */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActivityScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val entries by History.entries.collectAsStateWithLifecycle()
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(stringResource(R.string.activity)) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.cancel)) } },
            actions = { if (entries.isNotEmpty()) TextButton(onClick = History::clear) { Text(stringResource(R.string.clear)) } },
        )
    }) { pad ->
        if (entries.isEmpty()) EmptyState(Icons.Rounded.History, stringResource(R.string.activity), stringResource(R.string.activity_empty),
            Modifier.padding(pad))
        else LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding(),
            bottom = pad.calculateBottomPadding() + 16.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
            items(entries) { EntryRow(it) }
        }
    }
}
