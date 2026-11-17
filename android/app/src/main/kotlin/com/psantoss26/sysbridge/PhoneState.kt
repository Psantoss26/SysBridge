package com.psantoss26.sysbridge

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.telephony.TelephonyManager
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Estado del móvil para el PC: batería, red, almacenamiento, temperatura, cobertura y «No molestar».
 * Se redondea (100 MB, 1 °C) para no mandarlo a cada pequeño cambio.
 */
data class PhoneState(
    val battery: Int?,
    val charging: Boolean?,
    val network: String?,
    val storageFree: Long? = null,
    val storageTotal: Long? = null,
    val batteryTemp: Int? = null,
    val signal: Int? = null,
    val dnd: Boolean? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("type", "phone_state")
        battery?.let { put("battery", it) }
        charging?.let { put("charging", it) }
        network?.let { put("network", it) }
        storageFree?.let { put("storage_free", it) }
        storageTotal?.let { put("storage_total", it) }
        batteryTemp?.let { put("battery_temp", it) }
        signal?.let { put("signal", it) }
        dnd?.let { put("dnd", it) }
    }

    companion object {
        private const val STEP = 100L * 1024 * 1024

        fun read(ctx: Context): PhoneState {
            val bm = ctx.getSystemService(BatteryManager::class.java)
            val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            val net = when {
                caps == null -> null
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                else -> null
            }
            val fs = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
            // La temperatura viene en décimas de grado en el último aviso de batería (pegajoso).
            val temp = runCatching {
                ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }?.let { (it + 5) / 10 }
            }.getOrNull()
            val signal = runCatching { ctx.getSystemService(TelephonyManager::class.java)?.signalStrength?.level }.getOrNull()
            val dnd = runCatching {
                ctx.getSystemService(NotificationManager::class.java).currentInterruptionFilter >
                    NotificationManager.INTERRUPTION_FILTER_ALL
            }.getOrNull()
            return PhoneState(
                level, bm?.isCharging, net,
                fs?.availableBytes?.let { it / STEP * STEP }, fs?.totalBytes?.let { it / STEP * STEP },
                temp, signal, dnd,
            )
        }
    }
}
