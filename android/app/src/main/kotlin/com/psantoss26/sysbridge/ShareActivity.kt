package com.psantoss26.sysbridge

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.psantoss26.sysbridge.core.cleanName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
                Toast.makeText(applicationContext, "No se pudo leer el archivo", Toast.LENGTH_SHORT).show()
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
                r.ok && isUrl -> "Abierto en el PC"
                r.ok -> "Copiado en el portapapeles del PC"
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
        val st = Link.state.value as? LinkState.Connected
        val problem = when {
            !Link.paired -> "unpaired"
            st == null -> null // sin conexión ahora: Transfers la espera y lo vuelve a comprobar
            "files" !in st.capabilities -> "unknown_action"
            st.permissions["files"] == false -> "forbidden"
            else -> null
        }
        if (problem != null) {
            Toast.makeText(applicationContext, errorText(problem), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        // Los descriptores se abren mientras la actividad vive: el permiso de leer la URI puede
        // caducar al cerrarla, un descriptor abierto no.
        lifecycleScope.launch {
            val files = mutableListOf<Outgoing>()
            try {
                withContext(Dispatchers.IO) {
                    for (uri in uris) open(uri)?.let { synchronized(files) { files += it } }
                }
            } catch (e: CancellationException) {
                synchronized(files) { files.forEach { runCatching { it.pfd.close() } } }
                throw e
            }
            val skipped = uris.size - files.size
            val msg = when {
                files.isEmpty() -> if (uris.size == 1) "No se pudo leer el archivo" else "No se pudieron leer los archivos"
                else -> buildString {
                    append(if (files.size == 1) "Enviando 1 archivo al PC" else "Enviando ${files.size} archivos al PC")
                    if (skipped == 1) append(" (1 no se pudo leer)")
                    else if (skipped > 1) append(" ($skipped no se pudieron leer)")
                }
            }
            if (files.isNotEmpty()) Transfers.send(applicationContext, files)
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    /** Abre [uri] y saca nombre, tamaño y tipo; `null` si no se puede leer o no se sabe cuánto ocupa. */
    private fun open(uri: Uri): Outgoing? {
        val pfd = try {
            contentResolver.openFileDescriptor(uri, "r")
        } catch (e: Exception) {
            null
        } ?: return null
        try {
            var name: String? = null
            var size: Long? = null
            runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (n >= 0 && !c.isNull(n)) name = c.getString(n)
                        val s = c.getColumnIndex(OpenableColumns.SIZE)
                        if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                    }
                }
            }
            // Si el descriptor es un archivo, su tamaño manda: es justo lo que se va a leer.
            val stat = pfd.statSize
            val length = (if (stat >= 0) stat else size)?.takeIf { it >= 0 }
            if (length == null) {
                pfd.close()
                return null
            }
            val mime = runCatching { contentResolver.getType(uri) }.getOrNull()
            return Outgoing(cleanName(name ?: uri.lastPathSegment ?: ""), length, mime, pfd)
        } catch (e: Exception) {
            runCatching { pfd.close() }
            return null
        }
    }
}
