package com.psantoss26.sysbridge

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class SysBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        Link.init(this)
        getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            NotificationChannel(CH_LINK, "Conexión con el PC", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Aviso fijo mientras el móvil está enlazado con el PC"
                setShowBadge(false)
            },
            NotificationChannel(CH_RING, "Buscar el móvil", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Cuando el PC hace sonar el móvil"
                setSound(null, null) // suena el tono de alarma, no el de la notificación
                enableVibration(false)
            },
            NotificationChannel(CH_SHARE, "Recibido del PC", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Enlaces, textos y archivos que envías desde el PC"
            },
            NotificationChannel(CH_FILES, "Archivos", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progreso de los archivos que van y vienen del PC, y archivos enviados"
                setShowBadge(false)
            },
            NotificationChannel(CH_MIRROR, getString(R.string.ch_mirror), NotificationManager.IMPORTANCE_HIGH).apply {
                description = getString(R.string.ch_mirror_desc)
            },
            NotificationChannel(CH_MIRROR_LIVE, getString(R.string.ch_mirror_live), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.ch_mirror_live_desc)
                setShowBadge(false)
            },
            NotificationChannel(CH_UNLOCK, "Desbloquear el PC", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Cuando el PC pide tu huella para iniciar sesión"
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            },
        ))
    }

    companion object {
        /** Para los textos traducidos fuera de una pantalla (errores, avisos). */
        lateinit var instance: SysBridgeApp
            private set

        const val CH_LINK = "link"
        const val CH_RING = "ring"
        const val CH_SHARE = "share"
        const val CH_UNLOCK = "unlock"
        const val CH_FILES = "files"
        const val CH_MIRROR = "mirror"
        const val CH_MIRROR_LIVE = "mirror_live"
    }
}
