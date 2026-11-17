package com.psantoss26.sysbridge.ui.files

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

/** Un archivo que llegó del PC (está en Download/SysBridge). */
data class ReceivedFile(val uri: Uri, val name: String, val size: Long, val mime: String?, val addedSeconds: Long)

/**
 * Los archivos de Download/SysBridge que creó esta app, del más nuevo al más viejo. Sin permisos:
 * MediaStore enseña a cada app los que ella misma guardó.
 */
fun receivedFiles(ctx: Context, limit: Int = 100): List<ReceivedFile> {
    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val cols = arrayOf(
        MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DATE_ADDED,
    )
    val out = mutableListOf<ReceivedFile>()
    runCatching {
        ctx.contentResolver.query(
            collection, cols,
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0",
            arrayOf("Download/SysBridge/"),
            "${MediaStore.MediaColumns.DATE_ADDED} DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < limit) {
                val id = c.getLong(0)
                out += ReceivedFile(
                    uri = ContentUris.withAppendedId(collection, id),
                    name = c.getString(1) ?: "?",
                    size = c.getLong(2),
                    mime = c.getString(3),
                    addedSeconds = c.getLong(4),
                )
            }
        }
    }
    return out
}
