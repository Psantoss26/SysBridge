package com.psantoss26.sysbridge.mirror

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.psantoss26.sysbridge.core.StreamCommand
import kotlin.math.hypot

/**
 * Manejar el móvil desde el PC: gestos, botones del sistema y texto. Es un servicio de
 * accesibilidad, que la persona tiene que activar a mano en los ajustes de Android; además, la app
 * solo lo usa con «Permitir controlarlo» encendido y mientras se comparte la pantalla.
 *
 * El dedo se sigue en directo: el primer movimiento abre un trazo que «sigue pulsado»
 * (`willContinue`) y cada tramo nuevo lo continúa (`continueStroke`) en cuanto acaba el anterior,
 * con los puntos que se hayan acumulado mientras. Un toque sin movimiento es un trazo de un punto que
 * dura lo que duró la pulsación (así, mantener es una pulsación larga).
 */
class ControlService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private var down: PointF? = null
    private var downAt = 0L
    private var last: PointF? = null
    private var lastAt = 0L
    private var stroke: GestureDescription.StrokeDescription? = null
    private val queue = ArrayDeque<PointF>()
    private var busy = false
    private var lifting = false

    override fun onServiceConnected() {
        instance = this
        MirrorService.current?.sendMeta()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        gone()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        gone()
        super.onDestroy()
    }

    private fun gone() {
        if (instance === this) instance = null
        MirrorService.current?.sendMeta()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    /** Desde cualquier hilo: se ejecuta en el principal. */
    fun handle(cmd: StreamCommand) {
        main.post {
            when (cmd) {
                is StreamCommand.Pointer -> pointer(cmd.action, toScreen(cmd.x, cmd.y))
                is StreamCommand.Scroll -> scroll(cmd)
                is StreamCommand.Key -> key(cmd.key)
                is StreamCommand.Text -> text(cmd.text)
                else -> Unit
            }
        }
    }

    private fun screen() = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds

    private fun toScreen(x: Float, y: Float): PointF {
        val b = screen()
        return PointF(x * (b.width() - 1), y * (b.height() - 1))
    }

    // --- dedo ---

    private fun pointer(action: String, p: PointF) {
        when (action) {
            "down" -> {
                reset()
                down = p
                last = p
                downAt = SystemClock.uptimeMillis()
                lastAt = downAt
            }
            "move" -> {
                val d = down ?: return
                // Hasta que no se mueve de verdad, sigue siendo un toque (o una pulsación larga).
                if (stroke == null && !busy && hypot(p.x - d.x, p.y - d.y) < SLOP) return
                queue.addLast(p)
                pump()
            }
            "up" -> {
                val d = down ?: return
                if (stroke == null && !busy && queue.isEmpty()) {
                    val held = (SystemClock.uptimeMillis() - downAt).coerceIn(1, 3_000)
                    dispatch(GestureDescription.StrokeDescription(Path().apply { moveTo(d.x, d.y) }, 0, held, false), null)
                    reset()
                } else {
                    queue.addLast(p)
                    lifting = true
                    pump()
                }
            }
            "cancel" -> {
                val l = last
                if (stroke != null && l != null) { // levantar el dedo donde estaba
                    queue.clear()
                    queue.addLast(l)
                    lifting = true
                    if (!busy) pump()
                } else reset()
            }
        }
    }

    private fun pump() {
        if (busy || queue.isEmpty()) return
        val from = last ?: return
        val points = queue.toList()
        queue.clear()
        val path = Path().apply {
            moveTo(from.x, from.y)
            points.forEach { lineTo(it.x, it.y) }
        }
        val now = SystemClock.uptimeMillis()
        val duration = (now - lastAt).coerceIn(1, 100)
        val keep = !lifting
        val next = stroke?.continueStroke(path, 0, duration, keep)
            ?: GestureDescription.StrokeDescription(path, 0, duration, keep)
        busy = true
        lastAt = now
        last = points.last()
        dispatch(next, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                busy = false
                if (keep) {
                    stroke = next
                    pump()
                } else reset()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) = reset()
        })
    }

    private fun dispatch(s: GestureDescription.StrokeDescription, cb: GestureResultCallback?) {
        if (!dispatchGesture(GestureDescription.Builder().addStroke(s).build(), cb, main)) reset()
    }

    private fun reset() {
        down = null
        last = null
        stroke = null
        queue.clear()
        busy = false
        lifting = false
    }

    private fun scroll(cmd: StreamCommand.Scroll) {
        val b = screen()
        val from = toScreen(cmd.x, cmd.y)
        val to = PointF(
            (from.x + cmd.dx * b.width()).coerceIn(0f, b.width() - 1f),
            (from.y + cmd.dy * b.height()).coerceIn(0f, b.height() - 1f),
        )
        if (from == to) return
        reset()
        val path = Path().apply { moveTo(from.x, from.y); lineTo(to.x, to.y) }
        dispatch(GestureDescription.StrokeDescription(path, 0, 120, false), null)
    }

    // --- teclas y texto ---

    private fun key(key: String) {
        val global = when (key) {
            "back", "escape" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock" -> GLOBAL_ACTION_LOCK_SCREEN
            "screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            else -> null
        }
        if (global != null) {
            performGlobalAction(global)
            return
        }
        val code = when (key) {
            "enter" -> KeyEvent.KEYCODE_ENTER
            "backspace" -> KeyEvent.KEYCODE_DEL
            "delete" -> KeyEvent.KEYCODE_FORWARD_DEL
            "tab" -> KeyEvent.KEYCODE_TAB
            "left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "up" -> KeyEvent.KEYCODE_DPAD_UP
            "down" -> KeyEvent.KEYCODE_DPAD_DOWN
            else -> return
        }
        // Android 13+: como un teclado, en el campo con el foco.
        if (Build.VERSION.SDK_INT >= 33) {
            val ic = inputMethod?.currentInputConnection
            if (ic != null) {
                val now = SystemClock.uptimeMillis()
                ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
                ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
                return
            }
        }
        // Android 11-12: lo que se puede hacer sobre el nodo con el foco.
        val node = focused() ?: return
        when (code) {
            KeyEvent.KEYCODE_ENTER -> node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            KeyEvent.KEYCODE_DEL -> {
                val current = currentText(node)
                if (current.isNotEmpty()) setText(node, current.dropLast(1))
            }
        }
    }

    private fun text(text: String) {
        if (Build.VERSION.SDK_INT >= 33) {
            val ic = inputMethod?.currentInputConnection
            if (ic != null) {
                ic.commitText(text, 1, null)
                return
            }
        }
        val node = focused() ?: return
        setText(node, currentText(node) + text)
    }

    private fun focused(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    private fun currentText(node: AccessibilityNodeInfo): String =
        if (node.isShowingHintText) "" else node.text?.toString().orEmpty()

    private fun setText(node: AccessibilityNodeInfo, value: String) {
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        })
    }

    companion object {
        private const val SLOP = 12f

        @Volatile
        var instance: ControlService? = null
            private set

        /** Si la persona lo ha activado en los ajustes de accesibilidad de Android. */
        fun enabled(ctx: Context): Boolean {
            val me = ComponentName(ctx, ControlService::class.java).flattenToString()
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }
}
