package com.psantoss26.sysbridge.ui.files

import android.content.ActivityNotFoundException
import android.content.Intent
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.psantoss26.sysbridge.LinkState
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.errorText
import com.psantoss26.sysbridge.sendFilesProblem
import com.psantoss26.sysbridge.sendUris
import com.psantoss26.sysbridge.ui.bytes
import com.psantoss26.sysbridge.ui.components.EmptyState
import com.psantoss26.sysbridge.ui.components.SectionCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun iconFor(mime: String?): ImageVector = when {
    mime == null -> Icons.AutoMirrored.Rounded.InsertDriveFile
    mime.startsWith("image/") -> Icons.Rounded.Image
    mime.startsWith("video/") -> Icons.Rounded.VideoFile
    mime.startsWith("audio/") -> Icons.Rounded.AudioFile
    mime.startsWith("text/") || mime == "application/pdf" -> Icons.AutoMirrored.Rounded.Article
    else -> Icons.AutoMirrored.Rounded.InsertDriveFile
}

/** Enviar archivos al PC y ver lo que ha llegado de él. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilesScreen(state: LinkState) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var files by remember { mutableStateOf<List<ReceivedFile>>(emptyList()) }

    fun refresh() {
        scope.launch { files = withContext(Dispatchers.IO) { receivedFiles(ctx) } }
    }
    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose { }
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val problem = sendFilesProblem()
            snackbar.showSnackbar(if (problem != null) errorText(problem) else sendUris(ctx, uris))
        }
    }
    // Sin conexión también se puede: Transfers espera a conectar. Lo que no se puede es sin permiso.
    val canSend = (state as? LinkState.Connected)?.let { "files" in it.capabilities && it.permissions["files"] != false } ?: true

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.nav_files)) },
                actions = { IconButton(onClick = ::refresh) { Icon(Icons.Rounded.Refresh, stringResource(R.string.refresh)) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 8.dp,
                bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SectionCard(stringResource(R.string.send_to_pc)) {
                    Text(stringResource(R.string.send_to_pc_text), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = { pick.launch(arrayOf("*/*")) }, enabled = canSend,
                        modifier = Modifier.fillMaxWidth().height(52.dp)) {
                        Icon(Icons.Rounded.Upload, null)
                        Spacer(Modifier.size(8.dp))
                        Text(stringResource(R.string.choose_files))
                    }
                }
            }
            item {
                Text(stringResource(R.string.received_from_pc), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth())
            }
            if (files.isEmpty()) item {
                EmptyState(Icons.Rounded.FolderOpen, stringResource(R.string.received_from_pc), stringResource(R.string.received_empty))
            } else item {
                Card {
                    files.forEach { f ->
                        ListItem(
                            headlineContent = { Text(f.name, maxLines = 1) },
                            supportingContent = {
                                Text(bytes(f.size.toDouble()) + " · " + DateUtils.getRelativeTimeSpanString(f.addedSeconds * 1000))
                            },
                            leadingContent = { Icon(iconFor(f.mime), null, tint = MaterialTheme.colorScheme.primary) },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier = Modifier.fillMaxWidth().clickableRow {
                                val view = Intent(Intent.ACTION_VIEW).setDataAndType(f.uri, f.mime ?: "*/*")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                try {
                                    ctx.startActivity(view)
                                } catch (e: ActivityNotFoundException) {
                                    scope.launch { snackbar.showSnackbar(ctx.getString(R.string.open_with_failed)) }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
