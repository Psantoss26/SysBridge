package com.psantoss26.sysbridge.ui.settings

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.psantoss26.sysbridge.NotifListener
import com.psantoss26.sysbridge.R

/** Un permiso o ajuste del sistema que la app necesita, con por qué y cómo ir a concederlo. */
data class AppPermission(
    val key: String,
    val title: Int,
    val why: Int,
    val granted: Boolean,
    /** Sin él algo básico falla (la conexión o los avisos); los demás son para funciones concretas. */
    val required: Boolean,
    val open: (Context) -> Unit,
)

private fun Context.startSafely(primary: Intent, fallback: Intent? = null) {
    runCatching { startActivity(primary) }.onFailure { fallback?.let { f -> runCatching { startActivity(f) } } }
}

private fun appDetails(ctx: Context) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))

/** Lo que se comprueba cada vez que la app vuelve a primer plano. */
fun appPermissions(ctx: Context): List<AppPermission> = buildList {
    add(AppPermission(
        "notifications", R.string.perm_notifications, R.string.perm_notifications_why,
        NotificationManagerCompat.from(ctx).areNotificationsEnabled(), required = true,
    ) { c ->
        c.startSafely(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName),
            appDetails(c),
        )
    })
    add(AppPermission(
        "battery", R.string.perm_battery, R.string.perm_battery_why,
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName), required = true,
    ) { c ->
        c.startSafely(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${c.packageName}")),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        )
    })
    add(AppPermission(
        "listener", R.string.perm_listener, R.string.perm_listener_why,
        NotifListener.granted(ctx), required = false,
    ) { c -> c.startSafely(NotifListener.settingsIntent(c), Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) })
    if (Build.VERSION.SDK_INT >= 34) add(AppPermission(
        "fullscreen", R.string.perm_fullscreen, R.string.perm_fullscreen_why,
        ctx.getSystemService(NotificationManager::class.java).canUseFullScreenIntent(), required = false,
    ) { c ->
        c.startSafely(
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${c.packageName}")),
            appDetails(c),
        )
    })
}
