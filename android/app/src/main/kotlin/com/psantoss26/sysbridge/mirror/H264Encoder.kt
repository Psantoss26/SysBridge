package com.psantoss26.sysbridge.mirror

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface

/**
 * Codificador H.264 de baja latencia con superficie de entrada (lo que se pinta en [surface] sale
 * codificado). Cada trozo de salida va a [onPacket] desde su propio hilo; si el envío falla, [onError].
 */
class H264Encoder(
    width: Int,
    height: Int,
    bitrate: Int,
    fps: Int,
    private val onPacket: (data: ByteArray, size: Int, key: Boolean, config: Boolean, ptsUs: Long) -> Unit,
    private val onError: () -> Unit,
) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val surface: Surface
    @Volatile
    private var running = false
    private var thread: Thread? = null

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Con la imagen quieta no salen fotogramas: se repite el último para que el PC no se quede a medias.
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
        thread = Thread(::drain, "sysbridge-h264").apply { start() }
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
                    onPacket(buf, info.size, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0,
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0, info.presentationTimeUs)
                }
                codec.releaseOutputBuffer(index, false)
            }
        } catch (e: IllegalStateException) {
            // el codificador se liberó (giro o fin)
        } catch (e: Exception) {
            Log.i("SysBridge", "envío del vídeo cortado: ${e.message}")
            if (running) onError()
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
