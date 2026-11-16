package com.psantoss26.sysbridge

import android.app.ActivityOptions
import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.util.Log
import android.util.LruCache
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import java.io.ByteArrayOutputStream

/**
 * Lleva las notificaciones del móvil al PC y ejecuta allí lo que se pulse (acciones, respuestas,
 * descartar). Necesita el acceso a notificaciones que se concede en los ajustes de Android.
 */
class NotifListener : NotificationListenerService() {
    private val sentKeys = HashSet<String>()

    override fun onListenerConnected() {
        instance = this
        Log.i(TAG, "acceso a notificaciones activo")
        sync()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val msg = toJson(sbn) ?: return
        Link.sendNotification(msg)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sentKeys.remove(sbn.key))
            Link.sendNotification(buildJsonObject { put("type", "notification_removed"); put("key", sbn.key) })
    }

    /** Desde cualquier hilo: los avisos del sistema llegan por el principal y ahí se lleva la cuenta. */
    fun requestSync() {
        android.os.Handler(mainLooper).post { sync() }
    }

    /** Con la conexión recién abierta: el PC olvida lo anterior y recibe las activas, sin sonido. */
    private fun sync() {
        sentKeys.clear()
        Link.sendNotification(buildJsonObject { put("type", "notifications_reset") })
        val active = runCatching { activeNotifications }.getOrNull() ?: return
        active.sortedBy { it.postTime }.forEach { sbn -> toJson(sbn, silent = true)?.let(Link::sendNotification) }
    }

    fun act(key: String, index: Int, reply: String?) {
        val sbn = find(key) ?: return
        val action = sbn.notification.actions?.getOrNull(index) ?: return
        val fill = Intent()
        val inputs = action.remoteInputs?.filter { it.allowFreeFormInput }.orEmpty()
        if (reply != null && inputs.isNotEmpty()) {
            val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, reply) } }
            RemoteInput.addResultsToIntent(inputs.toTypedArray(), fill, results)
        }
        // Muchas acciones abren una pantalla (contestar una llamada): Android 14 lo exige explícito.
        val opts = if (Build.VERSION.SDK_INT >= 34) ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle()
        else null
        runCatching { action.actionIntent.send(this, 0, fill, null, null, null, opts) }
            .onFailure { Log.w(TAG, "no se pudo ejecutar la acción ${action.title}", it) }
    }

    fun dismiss(key: String) {
        runCatching { cancelNotification(key) }
    }

    private fun find(key: String) =
        runCatching { getActiveNotifications(arrayOf(key)) }.getOrNull()?.firstOrNull()

    private fun toJson(sbn: StatusBarNotification, silent: Boolean = false): JsonObject? {
        val n = sbn.notification
        if (sbn.packageName == packageName) return null
        val call = n.category == Notification.CATEGORY_CALL
        // Lo fijo (descargas, música, navegación) no se envía; las llamadas sí, aunque sean fijas.
        if (sbn.isOngoing && !call) return null
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        if (n.flags and Notification.FLAG_LOCAL_ONLY != 0) return null
        if (n.category == Notification.CATEGORY_TRANSPORT || n.category == Notification.CATEGORY_PROGRESS) return null
        val ex = n.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()
            ?: ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n")
        val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: lines ?: ex.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString() ?: ""
        if (title.isBlank() && text.isBlank()) return null

        val ranking = Ranking()
        val quiet = currentRanking?.getRanking(sbn.key, ranking) == true &&
            ranking.importance < android.app.NotificationManager.IMPORTANCE_DEFAULT
        val update = !sentKeys.add(sbn.key) && n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0
        val app = appInfo(sbn)
        return buildJsonObject {
            put("type", "notification")
            put("key", sbn.key)
            put("app", sbn.packageName)
            put("app_name", app?.let { packageManager.getApplicationLabel(it).toString() } ?: sbn.packageName)
            put("title", title.take(300))
            put("text", text.take(4000))
            put("time", sbn.postTime / 1000.0)
            n.category?.let { put("category", it) }
            put("silent", silent || quiet || update)
            put("ongoing", sbn.isOngoing)
            icon(sbn, app)?.let { put("icon", it) }
            putJsonArray("actions") {
                n.actions?.forEachIndexed { i, a ->
                    val label = a.title?.toString()?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
                    addJsonObject {
                        put("index", i)
                        put("title", label.take(60))
                        put("reply", a.remoteInputs?.any { it.allowFreeFormInput } == true)
                    }
                }
            }
        }
    }

    private fun appInfo(sbn: StatusBarNotification): ApplicationInfo? =
        runCatching { packageManager.getApplicationInfo(sbn.packageName, 0) }.getOrNull()
            ?: if (Build.VERSION.SDK_INT >= 33) sbn.notification.extras.getParcelable("android.appInfo", ApplicationInfo::class.java)
            else @Suppress("DEPRECATION") sbn.notification.extras.getParcelable("android.appInfo")

    /** La foto del remitente si la hay; si no, el icono de la app (este se guarda por app). */
    private fun icon(sbn: StatusBarNotification, app: ApplicationInfo?): String? = runCatching {
        sbn.notification.getLargeIcon()?.loadDrawable(this)?.let { return@runCatching png(it) }
        iconCache.get(sbn.packageName) ?: app?.let { png(packageManager.getApplicationIcon(it)) }
            ?.also { iconCache.put(sbn.packageName, it) }
    }.getOrNull()

    private fun png(d: Drawable): String {
        val bmp = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, ICON_PX, ICON_PX)
        d.draw(Canvas(bmp))
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    companion object {
        private const val TAG = "SysBridge"
        private const val ICON_PX = 64
        private val iconCache = LruCache<String, String>(48)

        @Volatile
        var instance: NotifListener? = null
            private set

        fun granted(ctx: Context): Boolean {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(ctx, NotifListener::class.java)
            return flat.split(':').any { ComponentName.unflattenFromString(it) == me }
        }

        /** Ajustes de Android donde se concede el acceso (directo a esta app si se puede). */
        fun settingsIntent(ctx: Context): Intent =
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    ComponentName(ctx, NotifListener::class.java).flattenToString())
    }
}
