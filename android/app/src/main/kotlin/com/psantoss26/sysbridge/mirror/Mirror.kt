package com.psantoss26.sysbridge.mirror

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.SysBridgeApp
import com.psantoss26.sysbridge.core.StreamRequest
import com.psantoss26.sysbridge.core.str
import com.psantoss26.sysbridge.core.streamReject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * La pantalla del móvil en el PC. El PC pide (`stream_request`); si la persona lo tiene permitido en
 * Ajustes, sale un aviso; al tocarlo, Android pregunta (MediaProjection) y [MirrorService] graba y
 * manda la imagen. El PC nunca puede activar nada de esto: lo decide el móvil.
 */
object Mirror {
    private const val TAG = "SysBridge"
    const val NOTIF_ASK = 30
    const val NOTIF_LIVE = 31
    const val ACTION_DENY = "com.psantoss26.sysbridge.MIRROR_DENY"
    const val ACTION_STOP = "com.psantoss26.sysbridge.MIRROR_STOP"
    const val EXTRA_ID = "id"
    /** El PC espera 60 s a que se abra el canal: el aviso caduca antes. */
    private const val ASK_TIMEOUT_MS = 55_000L

    private data class Pending(val req: StreamRequest, val deadline: Long) {
        val expired get() = SystemClock.elapsedRealtime() > deadline
    }

    private val pending = MutableStateFlow<Pending?>(null)
    private val _live = MutableStateFlow(false)
    /** `true` mientras [MirrorService] está mandando la pantalla. */
    val live: StateFlow<Boolean> = _live

    internal fun setLive(on: Boolean) {
        _live.value = on
    }

    fun onRequest(ctx: Context, msg: JsonObject) {
        val req = StreamRequest.parse(msg) ?: return
        val busy = _live.value || CameraService.current != null || pending.value?.let { !it.expired } == true
        val error = when {
            req.kind != "screen" && req.kind != "camera" -> "unsupported"
            req.kind == "screen" && !Link.prefs.screenShare -> "disabled"
            req.kind == "camera" && !Link.prefs.cameraShare -> "disabled"
            busy -> "busy"
            else -> null
        }
        if (error != null) {
            Log.i(TAG, "pantalla pedida y rechazada: $error")
            send(req.id, error)
            return
        }
        pending.value = Pending(req, SystemClock.elapsedRealtime() + ASK_TIMEOUT_MS)
        notifyAsk(ctx, req)
    }

    /** `stream_stop`: el PC ya no la quiere (o cerró el panel antes de que se aceptara). */
    fun onStop(ctx: Context, id: String?) {
        if (id == null) return
        if (pending.value?.req?.id == id) clearAsk(ctx)
        if (MirrorService.currentId == id) MirrorService.stop(ctx)
        if (CameraService.currentId == id) CameraService.stop(ctx)
    }

    /** La petición que espera el diálogo de Android, si sigue en pie; se queda con ella. */
    fun take(): StreamRequest? = pending.getAndSet(null)?.takeUnless { it.expired }?.req

    private fun <T> MutableStateFlow<T>.getAndSet(v: T): T = value.also { value = v }

    fun reject(ctx: Context, id: String, error: String) {
        if (pending.value?.req?.id == id) clearAsk(ctx)
        send(id, error)
    }

    fun clearAsk(ctx: Context) {
        pending.value = null
        ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF_ASK)
    }

    private fun send(id: String, error: String) {
        Link.scope.launch {
            withTimeoutOrNull(5_000) { Link.currentSession() }?.let { s -> runCatching { s.send(streamReject(id, error)) } }
        }
    }

    private fun notifyAsk(ctx: Context, req: StreamRequest) {
        val pc = Link.server?.name ?: ctx.getString(R.string.pc_default_name)
        val camera = req.kind == "camera"
        val target = if (camera) CameraConsentActivity::class.java else MirrorConsentActivity::class.java
        val open = PendingIntent.getActivity(
            ctx, 30, Intent(ctx, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val deny = PendingIntent.getBroadcast(
            ctx, 31, Intent(ctx, MirrorReceiver::class.java).setAction(ACTION_DENY).putExtra(EXTRA_ID, req.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(ctx, SysBridgeApp.CH_MIRROR)
            .setSmallIcon(R.drawable.ic_screen)
            .setContentTitle(ctx.getString(if (camera) R.string.camera_ask_title else R.string.mirror_ask_title, pc))
            .setContentText(ctx.getString(if (camera) R.string.camera_ask_text else R.string.mirror_ask_text))
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, ctx.getString(R.string.mirror_share), open).build())
            .addAction(Notification.Action.Builder(null, ctx.getString(R.string.mirror_deny), deny).build())
            .setTimeoutAfter(ASK_TIMEOUT_MS)
            .setAutoCancel(true)
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_ASK, n) }
    }
}

/** «Rechazar» en el aviso y «Detener» en la notificación fija. */
class MirrorReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Mirror.ACTION_DENY -> intent.getStringExtra(Mirror.EXTRA_ID)?.let { Mirror.reject(context, it, "denied") }
            Mirror.ACTION_STOP -> {
                MirrorService.stop(context)
                CameraService.stop(context)
            }
        }
    }
}
