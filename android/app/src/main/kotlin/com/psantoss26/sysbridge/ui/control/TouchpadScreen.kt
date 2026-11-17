package com.psantoss26.sysbridge.ui.control

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.core.PcInput
import kotlin.math.abs

private const val TAP_MS = 250L
private const val LONG_PRESS_MS = 450L
private const val SCROLL_PER_DP = 0.3f

/**
 * El móvil como touchpad y teclado del PC. Un dedo mueve; tocar = clic; dos dedos desplazan, o tocar
 * con dos = clic derecho; mantener y arrastrar = arrastrar (botón izquierdo pulsado).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TouchpadScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    var keyboard by rememberSaveable { mutableStateOf(false) }
    var speed by remember { mutableFloatStateOf(Link.prefs.touchpadSpeed) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.touchpad)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.cancel)) } },
                actions = {
                    IconToggleButton(checked = keyboard, onCheckedChange = { keyboard = it }) {
                        Icon(Icons.Rounded.Keyboard, stringResource(R.string.keyboard))
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).padding(horizontal = 16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Touchpad(speed, Modifier.weight(1f).fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, button) in listOf(R.string.left_click to "left", R.string.middle_click to "middle", R.string.right_click to "right"))
                    OutlinedButton(onClick = { Link.input(PcInput.button(button)) }, modifier = Modifier.weight(if (button == "middle") 0.8f else 1f).height(52.dp)) {
                        Text(stringResource(label), maxLines = 1)
                    }
            }
            if (keyboard) KeyboardPanel()
            else Column {
                Text(stringResource(R.string.speed), style = MaterialTheme.typography.labelLarge)
                Slider(value = speed, onValueChange = { speed = it }, onValueChangeFinished = { Link.prefs.touchpadSpeed = speed },
                    valueRange = 0.5f..4f)
            }
        }
    }
}

@Composable
private fun Touchpad(speed: Float, modifier: Modifier) {
    val haptic = LocalHapticFeedback.current
    val hint = stringResource(R.string.touchpad_hint)
    Box(
        modifier
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(24.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(24.dp))
            .semantics { contentDescription = hint }
            .pointerInput(speed) {
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val first = awaitFirstDown(requireUnconsumed = false)
                    val start = first.uptimeMillis
                    var maxPointers = 1
                    var moved = 0f
                    var dragging = false
                    while (true) {
                        // Quieto y sin eventos: a los 450 ms de pulsar empieza a arrastrar.
                        val waiting = !dragging && maxPointers == 1 && moved < slop
                        val event = if (!waiting) awaitPointerEvent()
                        else withTimeoutOrNull(remainingLongPress(start)) { awaitPointerEvent() }
                        if (event == null) {
                            if (!dragging && maxPointers == 1 && moved < slop) {
                                dragging = true
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                Link.input(PcInput.button("left", "down"))
                            }
                            continue
                        }
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) {
                            val dur = event.changes.first().uptimeMillis - start
                            if (dragging) Link.input(PcInput.button("left", "up"))
                            else if (moved < slop && dur < TAP_MS + 150)
                                Link.input(PcInput.button(if (maxPointers >= 2) "right" else "left"))
                            break
                        }
                        maxPointers = maxOf(maxPointers, pressed.size)
                        val dx = pressed.map { it.position.x - it.previousPosition.x }.average().toFloat()
                        val dy = pressed.map { it.position.y - it.previousPosition.y }.average().toFloat()
                        moved += abs(dx) + abs(dy)
                        if (moved >= slop || dragging) {
                            val dxDp = dx / density
                            val dyDp = dy / density
                            if (pressed.size >= 2 && !dragging) Link.input(PcInput.scroll(-dxDp * SCROLL_PER_DP, -dyDp * SCROLL_PER_DP))
                            else if (dxDp != 0f || dyDp != 0f) Link.input(PcInput.move(dxDp * speed, dyDp * speed))
                        }
                        event.changes.forEach { it.consume() }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(hint, Modifier.padding(32.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun remainingLongPress(start: Long): Long {
    val elapsed = android.os.SystemClock.uptimeMillis() - start
    return (LONG_PRESS_MS - elapsed).coerceAtLeast(1)
}

/** Texto (se manda al pulsar Enviar), teclas especiales y atajos con modificadores. */
@Composable
private fun KeyboardPanel() {
    var text by remember { mutableStateOf("") }
    val mods = remember { mutableStateListOf<String>() }
    var fkeys by remember { mutableStateOf(false) }
    fun key(k: String) {
        Link.input(PcInput.key(k, mods.toList()))
        mods.clear()
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = { v ->
                // Con un modificador activo, la letra que se escribe es un atajo (Ctrl + C…).
                if (mods.isNotEmpty() && v.length == text.length + 1) {
                    key(v.last().toString())
                } else text = v
            },
            label = { Text(stringResource(R.string.type_here)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = {
                if (text.isNotEmpty()) Link.input(PcInput.text(text)) else key("Return")
                text = ""
            }),
            trailingIcon = {
                IconButton(onClick = {
                    if (text.isNotEmpty()) Link.input(PcInput.text(text))
                    text = ""
                }) { Icon(Icons.AutoMirrored.Rounded.Send, stringResource(R.string.send)) }
            },
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((m, label) in listOf("ctrl" to R.string.mod_ctrl, "alt" to R.string.mod_alt, "shift" to R.string.mod_shift, "super" to R.string.mod_super))
                FilterChip(selected = m in mods, onClick = { if (m in mods) mods.remove(m) else mods.add(m) },
                    label = { Text(stringResource(label)) })
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((k, label) in listOf("Escape" to R.string.key_esc, "Tab" to R.string.key_tab, "Return" to R.string.key_enter,
                "BackSpace" to R.string.key_backspace, "Delete" to R.string.key_delete, "Home" to R.string.key_home, "End" to R.string.key_end))
                FilledTonalButton(onClick = { key(k) }) { Text(stringResource(label)) }
            Box {
                FilledTonalButton(onClick = { fkeys = true }) { Text(stringResource(R.string.function_keys)) }
                DropdownMenu(expanded = fkeys, onDismissRequest = { fkeys = false }) {
                    (1..12).forEach { n -> DropdownMenuItem(text = { Text("F$n") }, onClick = { fkeys = false; key("F$n") }) }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((k, label) in listOf("Left" to "←", "Up" to "↑", "Down" to "↓", "Right" to "→"))
                FilledTonalButton(onClick = { key(k) }, modifier = Modifier.weight(1f)) { Text(label) }
        }
        if (mods.isNotEmpty()) Text(stringResource(R.string.shortcut_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
