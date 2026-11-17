package com.psantoss26.sysbridge

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import com.psantoss26.sysbridge.core.str
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * Enlaces y textos que manda el PC: no se abren solos, llegan como notificación con
 * «Abrir»/«Copiar» (sysbridge) o «Copiar»/«Compartir» (texto). El contenido se guarda en un
 * archivo privado y la notificación solo lleva su id: un texto largo no cabe en un Intent.
 */
object Received {
    private const val TAG = "SysBridge"
    private const val KEEP = 20
    private const val MAX_URL = 4096
    private const val MAX_TEXT = 100_000
    const val EXTRA_ID = "id"
    const val ACTION_OPEN = "com.psantoss26.sysbridge.OPEN"
    const val ACTION_SHARE = "com.psantoss26.sysbridge.SHARE_ON"
    const val ACTION_COPY = "com.psantoss26.sysbridge.COPY"
    const val ACTION_DISMISS = "com.psantoss26.sysbridge.DISMISS"

    data class Item(val id: String, val kind: String, val content: String)

    private fun dir(ctx: Context) = File(ctx.noBackupFilesDir, "received").apply { mkdirs() }

    fun handle(ctx: Context, msg: JsonObject, defaultFrom: String) {
        val kind = msg.str("kind")
        val content = msg.str("content")
        if (content.isNullOrEmpty()) return
        val ok = when (kind) {
            "url" -> content.length <= MAX_URL && Regex("^https?://\\S+$", RegexOption.IGNORE_CASE).matches(content)
            "text" -> content.length <= MAX_TEXT
            else -> false
        }
        if (!ok) {
            Log.i(TAG, "share descartado: $kind")
            return
        }
        History.add(History.Kind.LINK_IN, R.string.hist_link_in, content.take(80))
        // El id viene del PC: solo se usa como nombre de archivo si es hexadecimal corto.
        val id = msg.str("id")?.takeIf { it.matches(Regex("[0-9a-f]{1,32}")) }
            ?: System.currentTimeMillis().toString(16)
        val item = Item(id, kind!!, content)
        save(ctx, item)
        notify(ctx, item, msg.str("from") ?: defaultFrom)
    }

    private fun save(ctx: Context, item: Item) {
        val d = dir(ctx)
        File(d, item.id).writeText(item.kind + "\n" + item.content)
        d.listFiles()?.sortedByDescending { it.lastModified() }?.drop(KEEP)?.forEach { it.delete() }
    }

    fun load(ctx: Context, id: String?): Item? {
        if (id == null || !id.matches(Regex("[0-9a-f]{1,32}"))) return null
        val text = runCatching { File(dir(ctx), id).readText() }.getOrNull() ?: return null
        val nl = text.indexOf('\n')
        if (nl < 0) return null
        return Item(id, text.substring(0, nl), text.substring(nl + 1))
    }

    fun forget(ctx: Context, id: String) {
        ctx.getSystemService(NotificationManager::class.java).cancel(notifId(id))
        if (id.matches(Regex("[0-9a-f]{1,32}"))) File(dir(ctx), id).delete()
    }

    private fun notifId(id: String) = 1000 + (id.hashCode() and 0xffff)

    private fun notify(ctx: Context, item: Item, from: String) {
        val code = notifId(item.id)
        fun activity(action: String) = PendingIntent.getActivity(
            ctx, code * 4 + 1,
            Intent(ctx, ReceivedActivity::class.java).setAction(action).putExtra(EXTRA_ID, item.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        fun broadcast(action: String) = PendingIntent.getBroadcast(
            ctx, code * 4 + if (action == ACTION_COPY) 2 else 3,
            Intent(ctx, ReceivedReceiver::class.java).setAction(action).putExtra(EXTRA_ID, item.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val copy = Notification.Action.Builder(null, ctx.getString(R.string.copy), broadcast(ACTION_COPY)).build()
        val isUrl = item.kind == "url"
        val preview = if (item.content.length > 2_000) item.content.take(2_000) + "…" else item.content
        val n = Notification.Builder(ctx, SysBridgeApp.CH_SHARE)
            .setSmallIcon(R.drawable.ic_link)
            .setContentTitle(ctx.getString(if (isUrl) R.string.link_from else R.string.text_from, from))
            .setContentText(preview.lineSequence().first())
            .setStyle(Notification.BigTextStyle().bigText(preview))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(if (isUrl) activity(ACTION_OPEN) else broadcast(ACTION_COPY))
            .setDeleteIntent(broadcast(ACTION_DISMISS))
            .apply {
                if (isUrl) addAction(Notification.Action.Builder(null, ctx.getString(R.string.open), activity(ACTION_OPEN)).build()).addAction(copy)
                else addAction(copy).addAction(Notification.Action.Builder(null, ctx.getString(R.string.share), activity(ACTION_SHARE)).build())
            }
            .setAutoCancel(true)
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(code, n) }
    }

    fun copy(ctx: Context, item: Item) {
        ctx.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(if (item.kind == "url") "Enlace" else "Texto", item.content))
        // Desde Android 13 el sistema ya enseña su propio aviso al copiar.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, R.string.copied, Toast.LENGTH_SHORT).show()
    }
}

/** «Copiar» y descartar: no hace falta abrir nada. */
class ReceivedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val id = intent.getStringExtra(Received.EXTRA_ID) ?: return
        when (intent.action) {
            Received.ACTION_COPY -> Received.load(ctx, id)?.let { Received.copy(ctx, it) }
            Received.ACTION_DISMISS -> Unit
            else -> return
        }
        Received.forget(ctx, id)
    }
}

/**
 * «Abrir» y «Compartir» pasan por aquí para poder quitar la notificación: desde Android 12 un
 * receptor no puede abrir actividades al tocar una notificación.
 */
class ReceivedActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent?.getStringExtra(Received.EXTRA_ID)
        val item = Received.load(this, id)
        if (item != null) {
            val target = when (intent.action) {
                Received.ACTION_OPEN -> if (item.kind == "url") Intent(Intent.ACTION_VIEW, Uri.parse(item.content)) else null
                Received.ACTION_SHARE -> Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, item.content), null)
                else -> null
            }
            if (target != null) {
                try {
                    startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    Toast.makeText(this, R.string.open_with_failed, Toast.LENGTH_SHORT).show()
                }
            }
            Received.forget(this, item.id)
        }
        finish()
    }
}
