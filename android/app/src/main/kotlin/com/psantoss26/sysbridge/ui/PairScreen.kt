package com.psantoss26.sysbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.R
import androidx.compose.ui.res.stringResource
import com.psantoss26.sysbridge.core.PairInfo
import kotlinx.coroutines.launch

@Composable
fun PairScreen(
    incoming: String?,
    onLinkUsed: () -> Unit,
    /** Con otro PC ya emparejado: volver sin emparejar. */
    onCancel: (() -> Unit)? = null,
    onPaired: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pasted by remember { mutableStateOf("") }

    fun pair(text: String) {
        val info = try {
            PairInfo.parse(text)
        } catch (e: Exception) {
            error = e.message
            return
        }
        busy = true
        error = null
        scope.launch {
            try {
                Link.pair(info)
                onPaired()
            } catch (e: Exception) {
                error = e.message ?: ctx.getString(R.string.pair_failed)
            } finally {
                busy = false
            }
        }
    }

    // Un enlace que llega de otra app se confirma: el QR del propio PC no hace falta confirmarlo.
    if (incoming != null) {
        val info = remember(incoming) { runCatching { PairInfo.parse(incoming) }.getOrNull() }
        AlertDialog(
            onDismissRequest = onLinkUsed,
            title = { Text(stringResource(R.string.pair_confirm_title)) },
            text = {
                Text(info?.let {
                    if (it.server.user.isNotEmpty()) stringResource(R.string.pair_confirm_user, it.server.name, it.server.user)
                    else it.server.name
                } ?: stringResource(R.string.pair_bad_link))
            },
            confirmButton = {
                TextButton(enabled = info != null, onClick = { onLinkUsed(); pair(incoming) }) { Text(stringResource(R.string.pair)) }
            },
            dismissButton = { TextButton(onClick = onLinkUsed) { Text(stringResource(R.string.cancel)) } },
        )
    }

    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (onCancel != null) {
                androidx.activity.compose.BackHandler(onBack = onCancel)
                Row(Modifier.fillMaxWidth()) {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.cancel))
                    }
                }
            }
            Spacer(Modifier.height(32.dp))
            Icon(Icons.Rounded.Devices, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.pair_title), style = MaterialTheme.typography.headlineMedium)
            Text(
                stringResource(R.string.pair_help),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            if (busy) {
                CircularProgressIndicator()
                Text(stringResource(R.string.pair_busy))
            } else {
                Button(
                    onClick = {
                        error = null
                        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
                        GmsBarcodeScanning.getClient(ctx, options).startScan()
                            .addOnSuccessListener { code -> code.rawValue?.let(::pair) }
                            .addOnFailureListener { e -> error = ctx.getString(R.string.pair_scanner_failed, e.message ?: "") }
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, null)
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.pair_scan))
                }
                Text(stringResource(R.string.pair_or_paste), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = pasted,
                    onValueChange = { pasted = it },
                    label = { Text("sysbridge://pair?…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(enabled = pasted.isNotBlank(), onClick = { pair(pasted) }) { Text(stringResource(R.string.pair_with_link)) }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
        }
    }
}
