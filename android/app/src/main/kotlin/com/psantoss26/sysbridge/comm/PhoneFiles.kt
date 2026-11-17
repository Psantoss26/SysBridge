package com.psantoss26.sysbridge.comm

import android.content.Context
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.util.Size
import android.webkit.MimeTypeMap
import com.psantoss26.sysbridge.Outgoing
import com.psantoss26.sysbridge.Transfers
import com.psantoss26.sysbridge.core.cleanName
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Los archivos del móvil para el explorador del panel. Todo cuelga de la raíz del almacenamiento
 * compartido; una ruta que, ya resuelta (sin `..` ni enlaces), se salga de ahí, no existe.
 * Necesita «Acceso a todos los archivos», que la persona da en los ajustes de Android.
 */
object PhoneFiles {
    class Failure(val code: String) : Exception(code)

    val root: File get() = Environment.getExternalStorageDirectory()

    fun allowed() = Environment.isExternalStorageManager()

    /** [rel] relativa a la raíz → archivo real, comprobado. */
    fun resolve(rel: String): File {
        val base = root.canonicalFile
        val f = File(base, rel).canonicalFile
        if (f != base && !f.path.startsWith(base.path + File.separator)) throw Failure("not_found")
        // Los datos privados de otras apps no se enseñan aunque Android deje verlos.
        val inside = f.relativeTo(base).invariantSeparatorsPath
        if (inside == "Android/data" || inside.startsWith("Android/data/") ||
            inside == "Android/obb" || inside.startsWith("Android/obb/")) throw Failure("not_found")
        return f
    }

    fun mime(f: File): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase())

    data class Entry(val name: String, val dir: Boolean, val size: Long, val mtime: Long, val mime: String?)

    /** Contenido de una carpeta: carpetas primero, luego por nombre (sin ocultos). */
    fun list(rel: String): List<Entry> {
        val dir = resolve(rel)
        if (!dir.isDirectory) throw Failure("not_found")
        val all = dir.listFiles() ?: throw Failure("no_permission")
        return all.filter { !it.name.startsWith(".") }
            .map { Entry(it.name, it.isDirectory, if (it.isFile) it.length() else 0, it.lastModified(), if (it.isFile) mime(it) else null) }
            .sortedWith(compareBy<Entry>({ !it.dir }, { it.name.lowercase() }))
    }

    /** Miniatura JPEG en base64 (≤ 64 KiB) de una imagen o un vídeo. */
    fun thumb(rel: String): String {
        val f = resolve(rel)
        if (!f.isFile) throw Failure("not_found")
        val type = mime(f) ?: ""
        val bmp: Bitmap = when {
            type.startsWith("image/") -> ThumbnailUtils.createImageThumbnail(f, Size(256, 256), null)
            type.startsWith("video/") -> ThumbnailUtils.createVideoThumbnail(f, Size(256, 256), null)
            else -> throw Failure("unsupported")
        }
        return jpeg(bmp)
    }

    fun jpeg(bmp: Bitmap): String {
        var quality = 80
        while (true) {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= 64 * 1024 || quality <= 30) return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            quality -= 15
        }
    }

    /** Lo manda al PC (llega a su carpeta de descargas) con la transferencia de siempre. */
    fun get(ctx: Context, rel: String) {
        val f = resolve(rel)
        if (!f.isFile) throw Failure("not_found")
        val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        Transfers.send(ctx, listOf(Outgoing(cleanName(f.name), f.length(), mime(f), pfd)))
    }

    fun rename(rel: String, name: String): String {
        val f = resolve(rel)
        if (!f.exists()) throw Failure("not_found")
        val target = resolve(File(File(rel).parent ?: "", name).path)
        if (target.exists()) throw Failure("exists")
        if (!f.renameTo(target)) throw Failure("failed")
        return target.relativeTo(root.canonicalFile).invariantSeparatorsPath
    }

    /** Un archivo, o una carpeta vacía. Nunca la raíz. */
    fun delete(rel: String) {
        val f = resolve(rel)
        if (f == root.canonicalFile) throw Failure("bad_args")
        if (!f.exists()) throw Failure("not_found")
        if (f.isDirectory && !f.list().isNullOrEmpty()) throw Failure("not_empty")
        if (!f.delete()) throw Failure("failed")
    }
}
