package com.psantoss26.sysbridge

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Log
import android.widget.Toast
import com.psantoss26.sysbridge.core.int
import com.psantoss26.sysbridge.core.str
import com.psantoss26.sysbridge.core.unlockPayload
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.security.Signature

/**
 * Desbloqueo del PC con la huella. El PC manda `unlock_request`; el móvil avisa con una
 * notificación urgente (pantalla completa si está bloqueado) que abre [UnlockActivity]. La clave de
 * desbloqueo solo firma después de la huella, así que sin ella no hay firma que valga.
 */
object Unlock {
    private const val TAG = "SysBridge"
    const val NOTIF_ID = 2
    const val ACTION_DENY = "com.psantoss26.sysbridge.UNLOCK_DENY"
    const val EXTRA_ID = "id"

    data class Request(
        val id: String,
        val nonce: String,
        val user: String,
        val service: String,
        val host: String,
        /** `SystemClock.elapsedRealtime()` a partir del cual el PC ya no la espera. */
        val deadline: Long,
    ) {
        val expired get() = SystemClock.elapsedRealtime() > deadline
    }

    private val _pending = MutableStateFlow<Request?>(null)
    val pending: StateFlow<Request?> = _pending

    fun onRequest(ctx: Context, msg: JsonObject) {
        val id = msg.str("id") ?: return
        val nonce = msg.str("nonce") ?: return
        val user = msg.str("user") ?: return
        val expires = (msg.int("expires_in") ?: 20).coerceIn(1, 60)
        if (!Link.prefs.unlockKey) {
            // Este móvil no tiene clave de desbloqueo: se rechaza para no hacer esperar al PC.
            Link.scope.launch { Link.answerUnlock(id, null) }
            return
        }
        val req = Request(id, nonce, user, msg.str("service") ?: "", msg.str("host") ?: (Link.prefs.server?.name ?: "PC"),
            SystemClock.elapsedRealtime() + expires * 1000L)
        _pending.value = req
        Log.i(TAG, "desbloqueo pedido por ${req.host} (${req.service})")
        notify(ctx, req, expires)
    }

    fun onCancel(ctx: Context, id: String?) {
        if (id == null || _pending.value?.id == id) clear(ctx)
    }

    fun clear(ctx: Context) {
        _pending.value = null
        ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
    }

    /** Responde al PC y olvida la petición. [signature] `null` = rechazada. */
    fun answer(ctx: Context, req: Request, signature: ByteArray?) {
        clear(ctx)
        History.add(History.Kind.UNLOCK, if (signature != null) R.string.hist_unlock_ok else R.string.hist_unlock_no, req.host)
        Link.scope.launch { Link.answerUnlock(req.id, signature) }
    }

    /** Firma ya inicializada con la clave de desbloqueo, para el `CryptoObject` del aviso de huella. */
    fun signature(): Signature = Keys.unlockSignature()

    fun payload(req: Request): ByteArray {
        val server = Link.prefs.server ?: error("sin PC emparejado")
        return unlockPayload(server.serverId, Link.prefs.deviceId, req.id, req.nonce, req.user)
    }

    private fun notify(ctx: Context, req: Request, expiresSec: Int) {
        val open = PendingIntent.getActivity(
            ctx, 20, Intent(ctx, UnlockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val deny = PendingIntent.getBroadcast(
            ctx, 21, Intent(ctx, UnlockReceiver::class.java).setAction(ACTION_DENY).putExtra(EXTRA_ID, req.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(ctx, SysBridgeApp.CH_UNLOCK)
            .setSmallIcon(R.drawable.ic_lock)
            .setContentTitle(ctx.getString(R.string.unlock_title, req.host))
            .setContentText(ctx.getString(R.string.unlock_text, req.user))
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .addAction(Notification.Action.Builder(null, ctx.getString(R.string.unlock_action), open).build())
            .addAction(Notification.Action.Builder(null, ctx.getString(R.string.mirror_deny), deny).build())
            .setTimeoutAfter(expiresSec * 1000L)
            .setAutoCancel(true)
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n) }
    }
}

class UnlockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Unlock.ACTION_DENY) return
        val req = Unlock.pending.value ?: return
        if (req.id == intent.getStringExtra(Unlock.EXTRA_ID)) Unlock.answer(context.applicationContext, req, null)
    }
}

/**
 * Pantalla transparente que solo enseña el aviso de huella del sistema. Se abre encima de la
 * pantalla de bloqueo y la enciende: no hace falta desbloquear el móvil para desbloquear el PC.
 */
class UnlockActivity : Activity() {
    private var cancel: CancellationSignal? = null
    private var answered = false
    private var shownId: String? = null
    private var watch: kotlinx.coroutines.Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        // Si el PC retira la petición (contraseña escrita, caducada…), se cierra el aviso.
        watch = Link.scope.launch {
            Unlock.pending.collect { p ->
                if (shownId != null && p?.id != shownId) runOnUiThread { closePrompt() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (cancel == null) prompt()
    }

    private fun prompt() {
        val req = Unlock.pending.value
        if (req == null || req.expired) {
            Toast.makeText(this, getString(R.string.unlock_gone), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val sig = try {
            Unlock.signature()
        } catch (e: KeyPermanentlyInvalidatedException) {
            Toast.makeText(this, getString(R.string.unlock_changed), Toast.LENGTH_LONG).show()
            Unlock.answer(this, req, null)
            finish()
            return
        } catch (e: Exception) {
            Log.w("SysBridge", "sin clave de desbloqueo", e)
            Toast.makeText(this, getString(R.string.unlock_no_key_toast), Toast.LENGTH_LONG).show()
            Unlock.answer(this, req, null)
            finish()
            return
        }
        shownId = req.id
        val signal = CancellationSignal().also { cancel = it }
        val bp = BiometricPrompt.Builder(this)
            .setTitle(getString(R.string.unlock_title, req.host))
            .setSubtitle(getString(R.string.unlock_session, req.user))
            .setDescription(serviceLabel(req.service))
            .setConfirmationRequired(false)
            .setNegativeButton(getString(R.string.mirror_deny), mainExecutor) { _, _ -> deny(req) }
            .build()
        bp.authenticate(BiometricPrompt.CryptoObject(sig), signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val s = result.cryptoObject?.signature
                val signed = runCatching { s!!.run { update(Unlock.payload(req)); sign() } }.getOrNull()
                answered = true
                if (signed == null || req.expired) {
                    Toast.makeText(this@UnlockActivity, getString(R.string.unlock_late), Toast.LENGTH_SHORT).show()
                    Unlock.answer(this@UnlockActivity, req, null)
                } else {
                    Unlock.answer(this@UnlockActivity, req, signed)
                }
                finish()
            }

            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                if (code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED) deny(req)
                else if (!answered && code != BiometricPrompt.BIOMETRIC_ERROR_CANCELED)
                    Toast.makeText(this@UnlockActivity, msg, Toast.LENGTH_SHORT).show()
                finish()
            }
        })
    }

    private fun deny(req: Unlock.Request) {
        if (answered) return
        answered = true
        Unlock.answer(this, req, null)
        finish()
    }

    private fun closePrompt() {
        answered = true
        cancel?.cancel()
        finish()
    }

    override fun onDestroy() {
        watch?.cancel()
        cancel?.cancel()
        super.onDestroy()
    }

    private fun serviceLabel(service: String) = when {
        service.startsWith("gdm") -> "Inicio de sesión"
        service.contains("sudo") -> "Permiso de administrador (sudo)"
        service.contains("polkit") -> "Permiso de administrador"
        service.contains("screensaver") || service.contains("gnome-shell") -> "Pantalla bloqueada"
        else -> "Petición: $service"
    }
}
