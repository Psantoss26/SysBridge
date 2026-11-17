package com.psantoss26.sysbridge.mirror

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.IntentCompat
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
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Graba la pantalla (MediaProjection → VirtualDisplay → codificador H.264) y la manda por el canal
 * de stream. Lee del mismo canal la entrada del PC y se la pasa a [ControlService]. Al girar el
 * móvil rehace el codificador y redimensiona la VirtualDisplay (Android 14 solo deja crear una por
 * MediaProjection). Vive lo que el canal: si el PC deja de mirar o se pulsa «Detener», se acaba.
 */
class MirrorService : Service() {
    private lateinit var req: StreamRequest
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var channel: StreamChannel? = null
    private var encoder: Encoder? = null
    private lateinit var worker: HandlerThread
    private lateinit var handler: Handler
    private var size = Size(0, 0)
    @Volatile
    private var stopping = false

    private data class Size(val width: Int, val height: Int)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14 exige estar en primer plano (tipo mediaProjection) antes de pedir la proyección, y
        // startForegroundService exige llamarlo siempre.
        startForeground(Mirror.NOTIF_LIVE, liveNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        if (current != null) return START_NOT_STICKY // ya hay uno: Mirror rechaza con «busy» antes
        val r = intent?.getBundleExtra(EXTRA_REQUEST)?.let(::requestFrom)
        val data = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_DATA, Intent::class.java) }
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        if (r == null || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        req = r
        current = this
        currentId = r.id
        Mirror.setLive(true)
        worker = HandlerThread("sysbridge-mirror").apply { start() }
        handler = Handler(worker.looper)
        handler.post { begin(code, data) }
        return START_NOT_STICKY
    }

    private fun begin(code: Int, data: Intent) {
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = mpm.getMediaProjection(code, data) ?: error("sin proyección")
            projection = p
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() = finish("la proyección terminó")
            }, handler)
            val session = runBlocking { withTimeoutOrNull(5_000) { Link.currentSession() } } ?: error("sin sesión con el PC")
            channel = StreamChannel.open(session.server, session.host, req)
            size = targetSize()
            val enc = Encoder(size)
            encoder = enc
            display = p.createVirtualDisplay(
                "SysBridge", size.width, size.height, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, enc.surface, null, handler,
            )
            sendMeta()
            enc.start()
            getSystemService(DisplayManager::class.java).registerDisplayListener(rotation, handler)
            Thread(::readCommands, "sysbridge-mirror-in").start()
            Log.i(TAG, "pantalla compartida: ${size.width}x${size.height} a ${req.fps} fps")
        } catch (e: Exception) {
            Log.w(TAG, "no se pudo compartir la pantalla", e)
            if (channel == null) Mirror.reject(this, req.id, "failed")
            finish("error al empezar")
        }
    }

    /** Tamaño de la imagen: la pantalla girada como está, con el lado mayor en `max_size` y múltiplo de 16. */
    private fun targetSize(): Size {
        val b = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val scale = minOf(1f, req.maxSize.toFloat() / max(b.width(), b.height()))
        fun even(v: Float) = max(16, (v.roundToInt() / 16) * 16)
        return Size(even(b.width() * scale), even(b.height() * scale))
    }

    private val rotation = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || stopping) return
            val next = targetSize()
            if (next != size) resize(next)
        }
    }

    private fun resize(next: Size) {
        val d = display ?: return
        try {
            encoder?.release()
            size = next
            val enc = Encoder(next)
            encoder = enc
            d.surface = null
            d.resize(next.width, next.height, resources.displayMetrics.densityDpi)
            d.surface = enc.surface
            sendMeta()
            enc.start()
            Log.i(TAG, "pantalla girada: ${next.width}x${next.height}")
        } catch (e: Exception) {
            Log.w(TAG, "no se pudo rehacer el codificador", e)
            finish("error al girar")
        }
    }

    /** Lo que el PC necesita saber de la imagen. Se repite si cambia algo (giro, control). */
    fun sendMeta() {
        val ch = channel ?: return
        val control = Link.prefs.screenControl && ControlService.instance != null
        runCatching {
            ch.sendMeta(buildJsonObject {
                put("codec", "h264"); put("width", size.width); put("height", size.height)
                put("control", control); put("secure", false)
            })
        }.onFailure { finish("canal cerrado") }
    }

    private fun readCommands() {
        val ch = channel ?: return
        try {
            while (!stopping) {
                when (val cmd = ch.nextCommand()) {
                    null, StreamCommand.Stop -> break
                    StreamCommand.Keyframe -> encoder?.requestKeyframe()
                    is StreamCommand.Bitrate -> encoder?.setBitrate(cmd.bps)
                    else -> if (Link.prefs.screenControl) ControlService.instance?.handle(cmd)
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "canal de pantalla: ${e.message}")
        }
        ControlService.instance?.handle(StreamCommand.Pointer("cancel", 0.5f, 0.5f)) // nada se queda pulsado
        finish("el PC dejó de mirar")
    }

    private fun finish(why: String) {
        if (stopping) return
        stopping = true
        Log.i(TAG, "pantalla: fin ($why)")
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        runCatching { getSystemService(DisplayManager::class.java).unregisterDisplayListener(rotation) }
        runCatching { channel?.close() }
        if (::handler.isInitialized) handler.post {
            runCatching { encoder?.release() }
            runCatching { display?.release() }
            runCatching { projection?.stop() }
            worker.quitSafely()
        }
        if (current === this) {
            current = null
            currentId = null
        }
        Mirror.setLive(false)
        super.onDestroy()
    }

    private fun liveNotification(): Notification {
        val stop = PendingIntent.getBroadcast(
            this, 32, Intent(this, MirrorReceiver::class.java).setAction(Mirror.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pc = Link.server?.name ?: getString(R.string.pc_default_name)
        return Notification.Builder(this, SysBridgeApp.CH_MIRROR_LIVE)
            .setSmallIcon(R.drawable.ic_screen)
            .setContentTitle(getString(R.string.mirror_live_title, pc))
            .setContentText(getString(R.string.mirror_live_text))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, getString(R.string.mirror_stop), stop).build())
            .build()
    }

    /** Un codificador H.264 con su superficie de entrada y su hilo de salida. */
    private inner class Encoder(private val s: Size) {
        private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val surface: Surface
        @Volatile
        private var running = false
        private var thread: Thread? = null

        init {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, s.width, s.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, req.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, req.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                // Con la pantalla quieta no salen fotogramas: se repite el último para que el PC no se quede a medias.
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
                setInteger(MediaFormat.KEY_LATENCY, 0)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // tiempo real
                // SPS/PPS delante de cada fotograma clave: el PC se recupera tras tirar fotogramas.
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
        }

        fun start() {
            codec.start()
            running = true
            thread = Thread(::drain, "sysbridge-mirror-out").apply { start() }
        }

        private fun drain() {
            val info = MediaCodec.BufferInfo()
            var buf = ByteArray(256 * 1024)
            try {
                while (running) {
                    val index = codec.dequeueOutputBuffer(info, 100_000)
                    if (index < 0) continue
                    val out = codec.getOutputBuffer(index)
                    if (out != null && info.size > 0) {
                        if (buf.size < info.size) buf = ByteArray(info.size * 2)
                        out.position(info.offset)
                        out.get(buf, 0, info.size)
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        channel?.sendVideo(buf, 0, info.size, key, config, info.presentationTimeUs)
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            } catch (e: IllegalStateException) {
                // el codificador se liberó (giro o fin)
            } catch (e: Exception) {
                Log.i(TAG, "envío de la pantalla cortado: ${e.message}")
                if (running) finish("no se pudo enviar")
            }
        }

        fun requestKeyframe() = runCatching {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }

        fun setBitrate(bps: Int) = runCatching {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
        }

        fun release() {
            running = false
            thread?.join(500)
            runCatching { codec.stop() }
            runCatching { codec.release() }
            surface.release()
        }
    }

    companion object {
        private const val TAG = "SysBridge"
        private const val EXTRA_REQUEST = "request"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"

        @Volatile
        var current: MirrorService? = null
            private set
        /** Id del stream en marcha (para `stream_stop`). */
        @Volatile
        var currentId: String? = null
            private set

        fun start(ctx: Context, req: StreamRequest, code: Int, data: Intent) {
            ctx.startForegroundService(Intent(ctx, MirrorService::class.java)
                .putExtra(EXTRA_REQUEST, requestBundle(req)).putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MirrorService::class.java))
        }

        fun requestBundle(r: StreamRequest) = Bundle().apply {
            putString("id", r.id); putString("kind", r.kind); putString("token", r.token)
            putInt("max_size", r.maxSize); putInt("fps", r.fps); putInt("bitrate", r.bitrate)
        }

        fun requestFrom(b: Bundle): StreamRequest? {
            val id = b.getString("id") ?: return null
            val token = b.getString("token") ?: return null
            return StreamRequest(id, b.getString("kind") ?: "screen", token,
                b.getInt("max_size", 1080), b.getInt("fps", 30), b.getInt("bitrate", 6_000_000))
        }
    }
}
