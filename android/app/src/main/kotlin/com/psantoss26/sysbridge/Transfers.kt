package com.psantoss26.sysbridge

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.text.format.Formatter
import android.util.Log
import com.psantoss26.sysbridge.core.CommandResult
import com.psantoss26.sysbridge.core.FileTransfer
import com.psantoss26.sysbridge.core.Session
import com.psantoss26.sysbridge.core.SysBridgeException
import com.psantoss26.sysbridge.core.cleanName
import com.psantoss26.sysbridge.core.long
import com.psantoss26.sysbridge.core.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/** Un archivo que se va a mandar al PC: el descriptor se abre en «Compartir», mientras hay permiso. */
data class Outgoing(val name: String, val size: Long, val mime: String?, val pfd: ParcelFileDescriptor)

/**
 * Archivos entre el móvil y el PC, de uno en uno (el PC tampoco lleva más de una transferencia a la
 * vez con cada móvil). Los envíos salen de «Compartir»; lo recibido va a `Download/SysBridge`. Cada
 * transferencia tiene una notificación de progreso que, al acabar, se cambia por la del resultado.
 */
object Transfers {
    private const val TAG = "SysBridge"
    private const val PROGRESS_EVERY_MS = 500L
    /** Margen libre que se deja en el móvil además de lo que ocupa el archivo. */
    private const val SPARE_BYTES = 64L * 1024 * 1024
    private const val FOLDER = "Download/SysBridge"
    /** Código de error local para los fallos de red o de lectura/escritura (ver [errorText]). */
    private const val IO_ERROR = "io"

    private val mutex = Mutex()

    /**
     * Último recurso para las corrutinas de [send] y [receive] en `Link.scope`: lo que se escape se
     * apunta en el registro en vez de tumbar la app. El aviso al usuario ya lo da cada transferencia.
     */
    private val guard = CoroutineExceptionHandler { _, e -> Log.e(TAG, "transferencia fallida", e) }

    /** El envío en curso, para que un `file_reject` tardío del PC lo pare. */
    private class Active(val id: String) {
        @Volatile var rejected: String? = null
    }

    @Volatile
    private var active: Active? = null

    /** Encola [files] para mandarlos al PC; cierra sus descriptores al acabar, salga bien o mal. */
    fun send(ctx: Context, files: List<Outgoing>) {
        val app = ctx.applicationContext
        Link.scope.launch(guard) {
            try {
                val s = Link.currentSession()
                val problem = when {
                    s == null -> "not_connected"
                    "files" !in s.capabilities -> "unknown_action"
                    (Link.state.value as? LinkState.Connected)?.permissions?.get("files") == false -> "forbidden"
                    else -> null
                }
                if (problem != null) {
                    val n = Notification.Builder(app, SysBridgeApp.CH_FILES)
                        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                        .setContentTitle(if (files.size == 1) app.getString(R.string.send_failed_one, files[0].name) else app.getString(R.string.send_failed_many))
                        .setContentText(errorText(problem))
                        .setAutoCancel(true)
                        .build()
                    notify(app, resultId(Session.newCommandId()), n)
                    return@launch
                }
                for (f in files) mutex.withLock { sendOne(app, f) }
            } finally {
                files.forEach { runCatching { it.pfd.close() } }
            }
        }
    }

    private suspend fun sendOne(ctx: Context, f: Outgoing) {
        val id = Session.newCommandId()
        val me = Active(id)
        active = me
        var error: String? = IO_ERROR
        try {
            val progress = Progress(ctx, progressId(id), ctx.getString(R.string.sending_name, f.name), android.R.drawable.stat_sys_upload, f.size)
            progress.show(0)
            // Se pide en cada archivo: si la conexión se cortó con el anterior, sirve la nueva.
            val s = Link.currentSession()
            if (s == null) {
                error = "not_connected"
                return
            }
            val offer = s.offerFile(id, f.name, f.size, f.mime)
            error = if (offer.token == null) offer.error ?: "cancelled" else withContext(Dispatchers.IO) {
                val input = Stoppable(ParcelFileDescriptor.AutoCloseInputStream(f.pfd), me)
                try {
                    val r: CommandResult = FileTransfer.upload(s.server, s.host, id, offer.token!!, f.size, input, progress::show)
                    if (r.ok) null else r.error ?: "cancelled"
                } catch (e: SysBridgeException) {
                    e.code
                } catch (e: IOException) {
                    Log.i(TAG, "envío cortado: ${e.message}")
                    IO_ERROR
                } finally {
                    runCatching { input.close() }
                }
            }
            // Si el PC retiró la oferta ya aceptada, su motivo explica el fallo mejor que el corte.
            if (error != null) me.rejected?.let { error = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { // un fallo inesperado (de la oferta o de la subida) acaba en el aviso de abajo
            Log.w(TAG, "envío fallido", e)
            error = IO_ERROR
        } finally {
            if (active === me) active = null
            cancel(ctx, progressId(id))
            val n = Notification.Builder(ctx, SysBridgeApp.CH_FILES)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .apply {
                    val e = error
                    if (e == null) History.add(History.Kind.FILE_OUT, R.string.hist_file_out, f.name)
                    if (e == null) setContentTitle(ctx.getString(R.string.sent_to_pc)).setContentText(f.name)
                    else setContentTitle(ctx.getString(R.string.send_failed_one, f.name)).setContentText(errorText(e))
                }
                .setAutoCancel(true)
                .build()
            notify(ctx, resultId(id), n)
        }
    }

    /**
     * `file_reject` del PC para una oferta ya aceptada (se le acabó el tiempo o se retiró el permiso
     * antes de la conexión de datos): para el envío en curso, que acabará avisando con [error].
     */
    fun onReject(id: String?, error: String?) {
        val a = active
        if (id == null || a == null || a.id != id) {
            Log.i(TAG, "file_reject sin envío en curso: $id")
            return
        }
        a.rejected = error ?: "cancelled"
    }

    /**
     * `file_offer` del PC: se guarda en `Download/SysBridge` o se rechaza si no cabe. La descarga es
     * larga: va aparte para que la sesión siga atendiendo pings y mensajes.
     */
    fun receive(ctx: Context, offer: JsonObject) {
        val app = ctx.applicationContext
        Link.scope.launch(guard) {
            val id = offer.str("id") ?: return@launch
            val token = offer.str("token")
            val size = offer.long("size")
            if (token == null || size == null || size < 0) {
                Log.i(TAG, "file_offer no válido: $id")
                Link.currentSession()?.let { s -> runCatching { s.rejectFile(id, "bad_args") } }
                return@launch
            }
            val name = cleanName(offer.str("name") ?: "")
            val mime = offer.str("mime") ?: "application/octet-stream"
            mutex.withLock { receiveOne(app, id, token, size, name, mime) }
        }
    }

    private suspend fun receiveOne(ctx: Context, id: String, token: String, size: Long, name: String, mime: String) {
        val s = Link.currentSession()
        if (s == null) { // sin sesión no hay a quién contestar: el PC dará la oferta por perdida
            notify(ctx, resultId(id), failed(ctx, name, errorText("not_connected")))
            return
        }
        // Si no se puede medir, se intenta: mejor eso que rechazar por un fallo de la comprobación.
        val free = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }
            .getOrDefault(Long.MAX_VALUE)
        if (free < size + SPARE_BYTES) {
            runCatching { s.rejectFile(id, "no_space") }
            notify(ctx, resultId(id), failed(ctx, name, ctx.getString(R.string.no_space_phone)))
            return
        }
        val resolver = ctx.contentResolver
        val uri = withContext(Dispatchers.IO) {
            runCatching {
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                })
            }.onFailure { Log.w(TAG, "no se pudo crear el archivo", it) }.getOrNull()
        }
        if (uri == null) {
            runCatching { s.rejectFile(id, "write_failed") }
            notify(ctx, resultId(id), failed(ctx, name, ctx.getString(R.string.save_failed_phone)))
            return
        }
        var error: String? = IO_ERROR
        try {
            val progress = Progress(ctx, progressId(id), ctx.getString(R.string.receiving_name, name), android.R.drawable.stat_sys_download, size)
            progress.show(0)
            error = withContext(Dispatchers.IO) {
                try {
                    val pfd = resolver.openFileDescriptor(uri, "w") ?: throw IOException("sin descriptor")
                    Synced(pfd).use { FileTransfer.download(s.server, s.host, id, token, size, it, progress::show) }
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    if (resolver.update(uri, done, null, null) == 0) throw IOException("no se pudo publicar")
                    null
                } catch (e: SysBridgeException) {
                    e.code
                } catch (e: IOException) {
                    Log.i(TAG, "recepción cortada: ${e.message}")
                    IO_ERROR
                } catch (e: Exception) { // el proveedor de MediaStore lanza también IllegalState/Security
                    Log.w(TAG, "recepción fallida", e)
                    IO_ERROR
                }
            }
        } finally {
            cancel(ctx, progressId(id))
            val e = error
            if (e == null) {
                History.add(History.Kind.FILE_IN, R.string.hist_file_in, name)
                notify(ctx, resultId(id), received(ctx, uri, name, mime))
            }
            else {
                runCatching { resolver.delete(uri, null, null) }
                notify(ctx, resultId(id), failed(ctx, name, errorText(e)))
            }
        }
    }

    private fun received(ctx: Context, uri: Uri, name: String, mime: String): Notification {
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(
            ctx, resultId(uri.toString()), view,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val from = Link.server?.name ?: ctx.getString(R.string.the_pc)
        return Notification.Builder(ctx, SysBridgeApp.CH_SHARE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(ctx.getString(R.string.file_from, from))
            .setContentText(name)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, ctx.getString(R.string.open), open).build())
            .setAutoCancel(true)
            .build()
    }

    private fun failed(ctx: Context, name: String, why: String): Notification =
        Notification.Builder(ctx, SysBridgeApp.CH_FILES)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(ctx.getString(R.string.receive_failed, name))
            .setContentText(why)
            .setAutoCancel(true)
            .build()

    /** Notificación de progreso que se repinta como mucho cada [PROGRESS_EVERY_MS]. */
    private class Progress(
        private val ctx: Context,
        private val nid: Int,
        private val title: String,
        private val icon: Int,
        private val size: Long,
    ) {
        private var last = 0L

        fun show(done: Long) {
            val now = SystemClock.elapsedRealtime()
            if (last != 0L && now - last < PROGRESS_EVERY_MS) return
            last = now
            val pct = if (size <= 0) 0 else (done * 100 / size).toInt()
            val n = Notification.Builder(ctx, SysBridgeApp.CH_FILES)
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(ctx.getString(R.string.used_of, Formatter.formatShortFileSize(ctx, done), Formatter.formatShortFileSize(ctx, size)))
                .setProgress(100, pct, size <= 0)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
            notify(ctx, nid, n)
        }
    }

    /**
     * Escritura en el archivo de MediaStore cuyo `flush()` lo deja además en el disco: `download` lo
     * llama antes de contestar `ok`, así que un fallo al guardar le llega al PC como `write_failed`.
     */
    private class Synced(pfd: ParcelFileDescriptor) : ParcelFileDescriptor.AutoCloseOutputStream(pfd) {
        override fun flush() {
            super.flush()
            fd.sync()
        }
    }

    /** Lectura del archivo que se corta en cuanto el PC retira la oferta. */
    private class Stoppable(input: InputStream, private val active: Active) : FilterInputStream(input) {
        override fun read(): Int {
            check()
            return super.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            check()
            return super.read(b, off, len)
        }

        private fun check() {
            if (active.rejected != null) throw IOException("el PC retiró la oferta")
        }
    }

    /*
     * El progreso y el resultado van en notificaciones distintas: Android descarta las
     * actualizaciones de una notificación si llegan muy seguidas, y el resultado no puede perderse.
     */
    private fun progressId(key: String) = 70_000 + (key.hashCode() and 0xffff)
    private fun resultId(key: String) = 140_000 + (key.hashCode() and 0xffff)

    private fun notify(ctx: Context, id: Int, n: Notification) {
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(id, n) }
    }

    private fun cancel(ctx: Context, id: Int) {
        runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(id) }
    }
}
