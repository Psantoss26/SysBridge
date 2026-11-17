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
            NotificationChannel(CH_LINK, getString(R.string.ch_link), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.ch_link_desc)
                setShowBadge(false)
            },
            NotificationChannel(CH_RING, getString(R.string.ch_ring), NotificationManager.IMPORTANCE_HIGH).apply {
                description = getString(R.string.ch_ring_desc)
                setSound(null, null) // suena el tono de alarma, no el de la notificación
                enableVibration(false)
            },
            NotificationChannel(CH_SHARE, getString(R.string.ch_share), NotificationManager.IMPORTANCE_HIGH).apply {
                description = getString(R.string.ch_share_desc)
            },
            NotificationChannel(CH_FILES, getString(R.string.ch_files), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.ch_files_desc)
                setShowBadge(false)
            },
            NotificationChannel(CH_MIRROR, getString(R.string.ch_mirror), NotificationManager.IMPORTANCE_HIGH).apply {
                description = getString(R.string.ch_mirror_desc)
            },
            NotificationChannel(CH_MIRROR_LIVE, getString(R.string.ch_mirror_live), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.ch_mirror_live_desc)
                setShowBadge(false)
            },
            NotificationChannel(CH_UNLOCK, getString(R.string.ch_unlock), NotificationManager.IMPORTANCE_HIGH).apply {
                description = getString(R.string.ch_unlock_desc)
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
