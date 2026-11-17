package com.psantoss26.sysbridge.ui.control

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.NavigateBefore
import androidx.compose.material.icons.automirrored.rounded.NavigateNext
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.core.PcInput
import kotlinx.coroutines.delay

/** Mando de presentaciones: botones grandes, los de volumen pasan diapositivas, y un cronómetro. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PresenterScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    val focus = remember { FocusRequester() }
    var running by rememberSaveable { mutableStateOf(false) }
    var elapsed by rememberSaveable { mutableLongStateOf(0L) }

    fun key(k: String) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        Link.input(PcInput.key(k))
    }

    // La pantalla no se apaga mientras se presenta, y las teclas de volumen llegan aquí.
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    // El contenido del Scaffold se compone después: se espera un fotograma antes de pedir el foco.
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { focus.requestFocus() }
    }
    LaunchedEffect(running) {
        while (running) {
            delay(1000)
            elapsed++
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.presenter)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.cancel)) } },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).padding(16.dp).fillMaxSize()
                .focusRequester(focus).focusable()
                .onPreviewKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent e.key == Key.VolumeDown || e.key == Key.VolumeUp
                    when (e.key) {
                        Key.VolumeDown -> { key("Right"); true }
                        Key.VolumeUp -> { key("Left"); true }
                        else -> false
                    }
                },
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("%d:%02d".format(elapsed / 60, elapsed % 60), fontSize = 40.sp, fontWeight = FontWeight.Light,
                    modifier = Modifier.weight(1f))
                IconButton(onClick = { running = !running }) {
                    Icon(if (running) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        stringResource(if (running) R.string.timer_pause else R.string.timer_start))
                }
                IconButton(onClick = { running = false; elapsed = 0 }) { Icon(Icons.Rounded.RestartAlt, stringResource(R.string.timer_reset)) }
            }
            Button(onClick = { key("Right") }, modifier = Modifier.fillMaxWidth().weight(2f), shape = RoundedCornerShape(32.dp)) {
                Icon(Icons.AutoMirrored.Rounded.NavigateNext, null, Modifier.size(48.dp))
                Text(stringResource(R.string.presenter_next), style = MaterialTheme.typography.headlineSmall)
            }
            FilledTonalButton(onClick = { key("Left") }, modifier = Modifier.fillMaxWidth().weight(1f), shape = RoundedCornerShape(32.dp)) {
                Icon(Icons.AutoMirrored.Rounded.NavigateBefore, null, Modifier.size(36.dp))
                Text(stringResource(R.string.presenter_prev), style = MaterialTheme.typography.titleLarge)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((icon, label, k) in listOf(
                    Triple(Icons.Rounded.Slideshow, R.string.presenter_start, "F5"),
                    Triple(Icons.Rounded.DarkMode, R.string.presenter_black, "b"),
                    Triple(Icons.Rounded.Close, R.string.presenter_end, "Escape"),
                )) FilledTonalButton(onClick = { key(k) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(20.dp)) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(icon, null)
                        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
            }
            Text(stringResource(R.string.presenter_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
