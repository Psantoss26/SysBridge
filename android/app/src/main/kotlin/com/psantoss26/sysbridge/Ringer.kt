package com.psantoss26.sysbridge

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.psantoss26.sysbridge.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** «Buscar el móvil»: tono de alarma y vibración hasta que se pare o pase el tiempo elegido en la app. */
object Ringer {
    private const val NOTIF_ID = 2
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var savedVolume: Int? = null
    private var timeout: Job? = null
    private var flash: Job? = null

    fun start(ctx: Context, from: String) {
        stop(ctx)
        val am = ctx.getSystemService(AudioManager::class.java)
        savedVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val volume = (max * Link.prefs.ringVolume / 100).coerceIn(1, max)
        runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0) }
        val uri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        ringtone = RingtoneManager.getRingtone(ctx, uri)?.apply {
            audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            isLooping = true
            play()
        }
        vibrator = (if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") ctx.getSystemService(Vibrator::class.java))?.apply {
            vibrate(VibrationEffect.createWaveform(longArrayOf(0, 700, 500), 0))
        }

        val stopIntent = PendingIntent.getBroadcast(ctx, 0, Intent(ctx, RingStopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(ctx, SysBridgeApp.CH_RING)
            .setSmallIcon(R.drawable.ic_ring)
            .setContentTitle(ctx.getString(R.string.ring_title_here))
            .setContentText(ctx.getString(R.string.ring_text_from, from))
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(open)
            .setDeleteIntent(stopIntent)
            .addAction(Notification.Action.Builder(null, ctx.getString(R.string.found), stopIntent).build())
            .setAutoCancel(true)
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n) }
        if (Link.prefs.ringFlash) flash = Link.scope.launch(Dispatchers.Main) { blink(ctx) }
        timeout = Link.scope.launch(Dispatchers.Main) {
            delay(Link.prefs.ringSeconds * 1_000L)
            stop(ctx)
        }
    }

    /** La linterna parpadea mientras suena (sin permiso de cámara: setTorchMode no lo pide). */
    private suspend fun blink(ctx: Context) {
        val cm = ctx.getSystemService(android.hardware.camera2.CameraManager::class.java)
        val id = runCatching {
            cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull() ?: return
        var on = false
        try {
            while (true) {
                on = !on
                runCatching { cm.setTorchMode(id, on) }
                delay(400)
            }
        } finally {
            runCatching { cm.setTorchMode(id, false) }
        }
    }

    fun stop(ctx: Context) {
        flash?.cancel()
        flash = null
        timeout?.cancel()
        timeout = null
        ringtone?.stop()
        ringtone = null
        vibrator?.cancel()
        vibrator = null
        savedVolume?.let { v ->
            runCatching { ctx.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM, v, 0) }
        }
        savedVolume = null
        ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
    }
}

class RingStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Ringer.stop(context.applicationContext)
}
