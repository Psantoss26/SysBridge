package com.psantoss26.sysbridge.mirror

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import android.util.Range
import android.util.Size
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.SysBridgeApp
import com.psantoss26.sysbridge.core.StreamChannel
import com.psantoss26.sysbridge.core.StreamCommand
import com.psantoss26.sysbridge.core.StreamRequest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * La cámara del móvil como webcam del PC: Camera2 → codificador H.264 → canal de stream (kind
 * `camera`). Android no deja abrir la cámara desde segundo plano: lo arranca [CameraConsentActivity]
 * después de que la persona acepte el aviso. Notificación fija con Detener mientras se usa.
 */
class CameraService : Service() {
    private lateinit var req: StreamRequest
    private lateinit var worker: HandlerThread
    private lateinit var handler: Handler
    private var channel: StreamChannel? = null
    private var encoder: H264Encoder? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(Mirror.NOTIF_LIVE, liveNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        if (current != null) return START_NOT_STICKY
        val r = intent?.getBundleExtra(EXTRA_REQUEST)?.let(MirrorService::requestFrom)
        if (r == null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            r?.let { Mirror.reject(this, it.id, "no_permission") }
            stopSelf()
            return START_NOT_STICKY
        }
        req = r
        current = this
        currentId = r.id
        worker = HandlerThread("sysbridge-camera").apply { start() }
        handler = Handler(worker.looper)
        handler.post(::begin)
        return START_NOT_STICKY
    }

    /** La cámara pedida (trasera o delantera) y el tamaño de salida más grande que quepa en `max_size`. */
    private fun pick(cm: CameraManager): Pair<String, Size>? {
        val wanted = if (req.facing == "front") CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted }
            ?: cm.cameraIdList.firstOrNull() ?: return null
        val map = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(MediaCodec::class.java).orEmpty()
        // Se prefiere 16:9 (lo que esperan las apps de vídeo), lo más grande que quepa.
        val fit = sizes.filter { maxOf(it.width, it.height) <= req.maxSize }
        val size = fit.filter { it.width * 9 == it.height * 16 }.maxByOrNull { it.width * it.height }
            ?: fit.maxByOrNull { it.width * it.height } ?: sizes.minByOrNull { it.width * it.height } ?: return null
        return id to size
    }

    @SuppressLint("MissingPermission") // comprobado en onStartCommand
    private fun begin() {
        try {
            val cm = getSystemService(CameraManager::class.java)
            val (id, size) = pick(cm) ?: error("sin cámara")
            val s = runBlocking { withTimeoutOrNull(5_000) { Link.currentSession() } } ?: error("sin sesión con el PC")
            channel = StreamChannel.open(s.server, s.host, req)
            val enc = H264Encoder(size.width, size.height, req.bitrate, req.fps,
                onPacket = { data, n, key, config, pts -> channel?.sendVideo(data, 0, n, key, config, pts) },
                onError = { finish("no se pudo enviar") })
            encoder = enc
            channel?.sendMeta(buildJsonObject {
                put("codec", "h264"); put("width", size.width); put("height", size.height)
                put("control", false); put("secure", false)
            })
            enc.start()
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    @Suppress("DEPRECATION") // la forma nueva (SessionConfiguration) no aporta nada aquí
                    device.createCaptureSession(listOf(enc.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(cs: CameraCaptureSession) {
                            session = cs
                            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(enc.surface)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(req.fps.coerceAtMost(30), req.fps.coerceAtMost(30)))
                            }.build()
                            runCatching { cs.setRepeatingRequest(request, null, handler) }.onFailure { finish("no se pudo grabar") }
                        }

                        override fun onConfigureFailed(cs: CameraCaptureSession) = finish("no se pudo configurar la cámara")
                    }, handler)
                }

                override fun onDisconnected(device: CameraDevice) = finish("otra app se quedó la cámara")
                override fun onError(device: CameraDevice, error: Int) = finish("error de cámara $error")
            }, handler)
            Thread(::readCommands, "sysbridge-camera-in").start()
            Log.i(TAG, "cámara ${req.facing} compartida: ${size.width}x${size.height}")
            com.psantoss26.sysbridge.History.add(com.psantoss26.sysbridge.History.Kind.CAMERA, R.string.hist_camera, s.server.name)
        } catch (e: Exception) {
            Log.w(TAG, "no se pudo compartir la cámara", e)
            if (channel == null) Mirror.reject(this, req.id, "failed")
            finish("error al empezar")
        }
    }

    private fun readCommands() {
        val ch = channel ?: return
        try {
            while (!stopping) {
                when (val cmd = ch.nextCommand()) {
                    null, StreamCommand.Stop -> break
                    StreamCommand.Keyframe -> encoder?.requestKeyframe()
                    is StreamCommand.Bitrate -> encoder?.setBitrate(cmd.bps)
                    else -> Unit // la cámara no se maneja desde el PC
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "canal de cámara: ${e.message}")
        }
        finish("el PC dejó de mirar")
    }

    private fun finish(why: String) {
        if (stopping) return
        stopping = true
        Log.i(TAG, "cámara: fin ($why)")
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        runCatching { channel?.close() }
        if (::handler.isInitialized) handler.post {
            runCatching { session?.close() }
            runCatching { camera?.close() }
            runCatching { encoder?.release() }
            worker.quitSafely()
        }
        if (current === this) {
            current = null
            currentId = null
        }
        super.onDestroy()
    }

    private fun liveNotification(): Notification {
        val stop = PendingIntent.getBroadcast(
            this, 33, Intent(this, MirrorReceiver::class.java).setAction(Mirror.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pc = Link.server?.name ?: getString(R.string.pc_default_name)
        return Notification.Builder(this, SysBridgeApp.CH_MIRROR_LIVE)
            .setSmallIcon(R.drawable.ic_screen)
            .setContentTitle(getString(R.string.camera_live_title, pc))
            .setContentText(getString(R.string.mirror_live_text))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, getString(R.string.mirror_stop), stop).build())
            .build()
    }

    companion object {
        private const val TAG = "SysBridge"
        private const val EXTRA_REQUEST = "request"

        @Volatile
        var current: CameraService? = null
            private set
        @Volatile
        var currentId: String? = null
            private set

        fun start(ctx: Context, req: StreamRequest) {
            ctx.startForegroundService(Intent(ctx, CameraService::class.java)
                .putExtra(EXTRA_REQUEST, MirrorService.requestBundle(req)))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, CameraService::class.java))
        }
    }
}

/** Sin interfaz: pide el permiso de cámara si falta y arranca [CameraService] (con la app delante). */
class CameraConsentActivity : androidx.activity.ComponentActivity() {
    private var request: StreamRequest? = null

    private val ask = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        val req = request
        if (req != null) {
            if (ok) CameraService.start(this, req) else Mirror.reject(this, req.id, "no_permission")
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            request = savedInstanceState.getBundle("request")?.let(MirrorService::requestFrom)
            return
        }
        val req = Mirror.take()
        Mirror.clearAsk(this)
        if (req == null) {
            finish()
            return
        }
        request = req
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            CameraService.start(this, req)
            setResult(Activity.RESULT_OK)
            finish()
        } else ask.launch(Manifest.permission.CAMERA)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        request?.let { outState.putBundle("request", MirrorService.requestBundle(it)) }
    }
}
