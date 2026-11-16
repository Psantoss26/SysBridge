package com.psantoss26.sysbridge

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** «Compartir → Enviar al PC»: un enlace se abre en el navegador del PC; el resto va al portapapeles. */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT)?.trim()
        if (text.isNullOrEmpty()) {
            finish()
            return
        }
        val isUrl = Regex("^https?://\\S+$").matches(text)
        lifecycleScope.launch {
            val r = if (isUrl) Link.command("open_url", buildJsonObject { put("url", text) })
            else Link.command("clipboard_set", buildJsonObject { put("text", text) })
            val msg = when {
                r.ok && isUrl -> "Abierto en el PC"
                r.ok -> "Copiado en el portapapeles del PC"
                else -> errorText(r.error)
            }
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
