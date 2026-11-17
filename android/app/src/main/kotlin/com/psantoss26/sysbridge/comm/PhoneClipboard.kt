package com.psantoss26.sysbridge.comm

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.errorText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** El portapapeles del móvil: lo que llega del PC, y mandar el del móvil (solo con la app delante). */
object PhoneClipboard {
    /** Desde el PC: se copia sin más (Android enseña su propio aviso de «copiado»). */
    fun set(ctx: Context, text: String, from: String?) {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText(from ?: "SysBridge", text))
    }
}

/**
 * Sin interfaz: Android solo deja leer el portapapeles a la app que tiene el foco, así que el mosaico
 * «Enviar portapapeles» abre esta actividad transparente un instante, lee, manda y se cierra.
 */
class ClipboardSendActivity : Activity() {
    private var sent = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || sent) return
        sent = true
        val text = getSystemService(ClipboardManager::class.java).primaryClip
            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrEmpty()) {
            Toast.makeText(applicationContext, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val app = applicationContext
        Link.scope.launch {
            val r = Link.command("clipboard_set", buildJsonObject { put("text", text) })
            withContext(Dispatchers.Main) {
                Toast.makeText(app, if (r.ok) app.getString(R.string.done_clipboard) else errorText(r.error), Toast.LENGTH_SHORT).show()
            }
        }
        finish()
    }
}
