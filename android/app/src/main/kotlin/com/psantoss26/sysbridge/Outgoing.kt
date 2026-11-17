package com.psantoss26.sysbridge

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.psantoss26.sysbridge.core.cleanName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Por qué no se pueden mandar archivos al PC ahora, o `null` si se puede (o se esperará a conectar). */
fun sendFilesProblem(): String? {
    val st = Link.state.value as? LinkState.Connected
    return when {
        !Link.paired -> "unpaired"
        st == null -> null // sin conexión ahora: Transfers la espera y lo vuelve a comprobar
        "files" !in st.capabilities -> "unknown_action"
        st.permissions["files"] == false -> "forbidden"
        else -> null
    }
}

/**
 * Abre las URI, las pone en cola hacia el PC y devuelve el texto para el usuario. Los descriptores se
 * abren aquí, mientras quien llama sigue vivo: el permiso de leer la URI puede caducar, un descriptor
 * abierto no.
 */
suspend fun sendUris(ctx: Context, uris: List<Uri>): String {
    val files = mutableListOf<Outgoing>()
    try {
        withContext(Dispatchers.IO) {
            for (uri in uris) openOutgoing(ctx.contentResolver, uri)?.let { synchronized(files) { files += it } }
        }
    } catch (e: CancellationException) {
        synchronized(files) { files.forEach { runCatching { it.pfd.close() } } }
        throw e
    }
    if (files.isNotEmpty()) Transfers.send(ctx.applicationContext, files)
    val res = ctx.resources
    val skipped = uris.size - files.size
    return when {
        files.isEmpty() -> res.getString(if (uris.size == 1) R.string.read_failed_one else R.string.read_failed_many)
        skipped > 0 -> res.getQuantityString(R.plurals.sending_files, files.size, files.size) + " " +
            res.getQuantityString(R.plurals.unreadable_files, skipped, skipped)
        else -> res.getQuantityString(R.plurals.sending_files, files.size, files.size)
    }
}

/** Abre [uri] y saca nombre, tamaño y tipo; `null` si no se puede leer o no se sabe cuánto ocupa. */
fun openOutgoing(resolver: ContentResolver, uri: Uri): Outgoing? {
    val pfd = try {
        resolver.openFileDescriptor(uri, "r")
    } catch (e: Exception) {
        null
    } ?: return null
    try {
        var name: String? = null
        var size: Long? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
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
        val mime = runCatching { resolver.getType(uri) }.getOrNull()
        return Outgoing(cleanName(name ?: uri.lastPathSegment ?: ""), length, mime, pfd)
    } catch (e: Exception) {
        runCatching { pfd.close() }
        return null
    }
}
