package com.psantoss26.sysbridge.comm

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import com.psantoss26.sysbridge.Outgoing
import com.psantoss26.sysbridge.Transfers
import com.psantoss26.sysbridge.core.cleanName

/** Las últimas fotos y vídeos del móvil (MediaStore), con miniatura, para la pestaña de fotos del panel. */
object Gallery {
    val PERMISSIONS: Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun granted(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Con acceso total o, en Android 14+, solo a las fotos elegidas (MediaStore enseña solo esas). */
    fun allowed(ctx: Context) = when {
        Build.VERSION.SDK_INT >= 34 -> granted(ctx, Manifest.permission.READ_MEDIA_IMAGES) ||
            granted(ctx, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        else -> PERMISSIONS.all { granted(ctx, it) }
    }

    data class Item(val id: Long, val name: String, val date: Long, val mime: String, val size: Long, val video: Boolean, val thumb: String?)

    private val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

    /** Las [limit] más recientes; con [before] (ms), las anteriores a esa fecha. */
    fun recent(ctx: Context, limit: Int, before: Long?): List<Item> {
        val types = "(${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE} OR " +
            "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})"
        val sel = if (before != null) "$types AND ${MediaStore.MediaColumns.DATE_ADDED} < ?" else types
        val args = before?.let { arrayOf((it / 1000).toString()) }
        val out = mutableListOf<Item>()
        ctx.contentResolver.query(
            files,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE, MediaStore.Files.FileColumns.MEDIA_TYPE),
            sel, args, MediaStore.MediaColumns.DATE_ADDED + " DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < limit) {
                val id = c.getLong(0)
                val video = c.getInt(5) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val thumb = runCatching {
                    PhoneFiles.jpeg(ctx.contentResolver.loadThumbnail(uriFor(id, video), Size(256, 256), null))
                }.getOrNull()
                out += Item(id, c.getString(1) ?: "?", c.getLong(2) * 1000, c.getString(3) ?: "", c.getLong(4), video, thumb)
            }
        }
        return out
    }

    private fun uriFor(id: Long, video: Boolean) = ContentUris.withAppendedId(
        if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

    /** La manda al PC con la transferencia de siempre. */
    fun get(ctx: Context, id: Long) {
        var name = "foto"
        var mime: String? = null
        var video = false
        var size = -1L
        ctx.contentResolver.query(ContentUris.withAppendedId(files, id),
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE, MediaStore.Files.FileColumns.MEDIA_TYPE,
                MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
            if (!c.moveToFirst()) throw PhoneFiles.Failure("not_found")
            name = c.getString(0) ?: name
            mime = c.getString(1)
            video = c.getInt(2) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
            size = c.getLong(3)
        } ?: throw PhoneFiles.Failure("not_found")
        val pfd = ctx.contentResolver.openFileDescriptor(uriFor(id, video), "r") ?: throw PhoneFiles.Failure("not_found")
        val length = pfd.statSize.takeIf { it >= 0 } ?: size
        Transfers.send(ctx, listOf(Outgoing(cleanName(name), length, mime, pfd)))
    }
}
