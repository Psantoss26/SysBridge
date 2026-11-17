package com.psantoss26.sysbridge.mirror

import android.app.Activity
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.psantoss26.sysbridge.core.StreamRequest

/** Sin interfaz propia: enseña el diálogo de Android para grabar la pantalla y arranca el servicio. */
class MirrorConsentActivity : ComponentActivity() {
    private companion object {
        const val KEY = "request"
    }

    private var request: StreamRequest? = null

    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val req = request
        val data = res.data
        if (req != null) {
            if (res.resultCode == Activity.RESULT_OK && data != null) MirrorService.start(this, req, res.resultCode, data)
            else Mirror.reject(this, req.id, "denied")
        }
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        request?.let { outState.putBundle(KEY, MirrorService.requestBundle(it)) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) { // el diálogo sigue abierto (p. ej. al girar): la petición viene guardada
            request = savedInstanceState.getBundle(KEY)?.let(MirrorService::requestFrom)
            return
        }
        val req = Mirror.take()
        Mirror.clearAsk(this)
        if (req == null) { // caducó o ya se contestó
            finish()
            return
        }
        request = req
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // En Android 14+ se pide la pantalla entera: compartir una sola app no deja manejar el móvil.
        val intent = if (Build.VERSION.SDK_INT >= 34)
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        consent.launch(intent)
    }
}
