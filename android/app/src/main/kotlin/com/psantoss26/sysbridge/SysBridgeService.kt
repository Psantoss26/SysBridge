package com.psantoss26.sysbridge

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.psantoss26.sysbridge.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Servicio en primer plano que mantiene la conexión con el PC con la pantalla apagada. */
class SysBridgeService : Service() {
    private var watcher: Job? = null
    private var registered = false

    private val battery = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = Link.sendPhoneState()
    }

    /** Al desbloquear el móvil, con el PC en reposo, se prueba una vez (por si lo han encendido). */
    private val unlocked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = Link.nudge()
    }

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) = Link.kick()
        override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) = Link.sendPhoneState()
    }

    override fun onCreate() {
        super.onCreate()
        try {
            startForeground(NOTIF_ID, notification(Link.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            Log.w("SysBridge", "no se pudo pasar a primer plano", e)
            Link.start()
            stopSelf()
            return
        }
        // Batería, y también «No molestar» (para el PC, y sincronizarlo si se pidió).
        registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
            addAction(android.app.NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        })
        registerReceiver(unlocked, IntentFilter(Intent.ACTION_USER_PRESENT))
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        registered = true
        watcher = Link.scope.launch {
            Link.state.collect { st ->
                if (st is LinkState.Unpaired) stopSelf()
                else getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(st))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Link.start()
        return START_STICKY
    }

    override fun onDestroy() {
        watcher?.cancel()
        if (registered) {
            unregisterReceiver(battery)
            unregisterReceiver(unlocked)
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        }
        Link.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(st: LinkState): Notification {
        val name = Link.prefs.server?.name ?: getString(R.string.the_pc)
        val (title, text) = when (st) {
            is LinkState.Connected -> getString(R.string.svc_connected, name) to getString(R.string.svc_via, st.host)
            is LinkState.Connecting ->
                getString(if (st.reconnecting) R.string.svc_reconnecting else R.string.svc_searching, name) to (st.error ?: getString(R.string.svc_retrying))
            is LinkState.Offline ->
                getString(if (st.shutdown) R.string.svc_pc_off else R.string.svc_pc_away, name) to getString(R.string.svc_waiting)
            else -> "SysBridge" to getString(R.string.state_paused)
        }
        return Notification.Builder(this, SysBridgeApp.CH_LINK)
            .setSmallIcon(R.drawable.ic_link)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    companion object {
        private const val NOTIF_ID = 1
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED)
            Link.ensureRunning()
    }
}
