package com.psantoss26.sysbridge

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * «Compartir → Enviar al PC»: un enlace se abre en el navegador del PC; el resto del texto va al
 * portapapeles; los archivos se mandan con [Transfers].
 */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val streams = streams(intent)
        if (streams != null) {
            if (streams.isNotEmpty()) sendFiles(streams)
            else { // venían archivos, pero ninguno se puede leer: no se cae al camino del texto
                Toast.makeText(applicationContext, getString(R.string.read_failed_one), Toast.LENGTH_SHORT).show()
                finish()
            }
            return
        }
        val text = intent?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT)?.trim()
        if (text.isNullOrEmpty()) {
            finish()
            return
        }
        val isUrl = Regex("^https?://\\S+$").matches(text)
        lifecycleScope.launch {
            val r = if (isUrl) Link.command("open_url", buildJsonObject { put("url", text) })
            else Link.command("clipboard_set", buildJsonObject { put("text", text) })
            val msg = when {
                r.ok && isUrl -> getString(R.string.share_opened)
                r.ok -> getString(R.string.done_clipboard)
                else -> errorText(r.error)
            }
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    /**
     * Las URI de `EXTRA_STREAM`; solo `content:`, que un `file:` podría apuntar a los datos de esta
     * app. `null` si no venía ninguna (se comparte texto); vacía si venían, pero ninguna vale.
     */
    private fun streams(i: Intent?): List<Uri>? {
        val uris = when (i?.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java).orEmpty().filterNotNull()
            else -> emptyList()
        }
        if (uris.isEmpty()) return null
        return uris.filter { it.scheme == ContentResolver.SCHEME_CONTENT }
    }

    private fun sendFiles(uris: List<Uri>) {
        val problem = sendFilesProblem()
        if (problem != null) {
            Toast.makeText(applicationContext, errorText(problem), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        lifecycleScope.launch {
            val msg = sendUris(this@ShareActivity, uris)
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
