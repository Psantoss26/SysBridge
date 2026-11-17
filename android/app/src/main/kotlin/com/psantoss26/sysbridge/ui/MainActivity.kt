package com.psantoss26.sysbridge.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.LinkState
import com.psantoss26.sysbridge.Ringer
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    /** Enlace `sysbridge://pair?…` abierto desde fuera, pendiente de confirmar. */
    private val incoming = MutableStateFlow<String?>(null)
    /** Acceso directo de la app (`sysbridge://open/touchpad`…), pendiente de abrir. */
    private val target = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handle(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        setContent {
            SysBridgeTheme {
                val state by Link.state.collectAsStateWithLifecycle()
                val link by incoming.collectAsStateWithLifecycle()
                val target by this.target.collectAsStateWithLifecycle()
                if (state is LinkState.Unpaired) PairScreen(link, onLinkUsed = { incoming.value = null })
                else AppScaffold(state, link, onLinkUsed = { incoming.value = null }, openTarget = target,
                    onTargetUsed = { this.target.value = null })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        Ringer.stop(this)
        Link.ensureRunning()
        Link.kick()
    }

    private fun handle(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "sysbridge") return
        if (data.host == "open") target.value = data.lastPathSegment
        else incoming.value = data.toString()
    }
}
