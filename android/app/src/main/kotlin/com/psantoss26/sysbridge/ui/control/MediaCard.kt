package com.psantoss26.sysbridge.ui.control

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.core.MediaState
import com.psantoss26.sysbridge.ui.components.SectionCard
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun time(us: Long): String {
    val s = us / 1_000_000
    return "%d:%02d".format(s / 60, s % 60)
}

/**
 * Lo que suena en el PC, con carátula, posición (que avanza sola mientras suena) y controles.
 * [act] manda la orden y enseña el resultado; el texto es el de la confirmación.
 */
@Composable
fun MediaCard(state: MediaState?, enabled: Boolean, act: (String, Int, JsonObject) -> Unit) {
    var muted by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var seeking by remember { mutableStateOf<Float?>(null) }
    var pick by remember { mutableStateOf(false) }
    LaunchedEffect(state?.playing) {
        while (state?.playing == true) {
            now = SystemClock.elapsedRealtime()
            delay(500)
        }
    }
    val art = remember(state?.art) {
        state?.art?.let { b64 ->
            runCatching { Base64.decode(b64, Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.asImageBitmap() }.getOrNull()
        }
    }
    fun media(key: String, extra: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = null) =
        act("media", 0, buildJsonObject { put("key", key); state?.player?.let { put("player", it) }; extra?.invoke(this) })

    SectionCard(stringResource(R.string.now_playing)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(72.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center) {
                if (art != null) Image(art, null, Modifier.size(72.dp), contentScale = ContentScale.Crop)
                else Icon(Icons.Rounded.MusicNote, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(state?.title?.ifEmpty { null } ?: stringResource(R.string.nothing_playing),
                    style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!state?.artist.isNullOrEmpty()) Text(state!!.artist, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if ((state?.players?.size ?: 0) > 1) Box {
                    TextButton(onClick = { pick = true }) {
                        Text(state!!.players.firstOrNull { it.first == state.player }?.second ?: stringResource(R.string.player))
                    }
                    DropdownMenu(expanded = pick, onDismissRequest = { pick = false }) {
                        state!!.players.forEach { (id, name) ->
                            DropdownMenuItem(text = { Text(name) }, onClick = {
                                pick = false
                                act("media", 0, buildJsonObject { put("key", "play"); put("player", id) })
                            })
                        }
                    }
                }
            }
        }
        if (state != null && state.length > 0) {
            val position = seeking ?: state.positionAt(now).toFloat()
            Slider(
                value = position.coerceIn(0f, state.length.toFloat()),
                onValueChange = { seeking = it },
                onValueChangeFinished = {
                    seeking?.let { p -> media("seek") { put("position", p.toLong()) } }
                    seeking = null
                },
                valueRange = 0f..state.length.toFloat(),
                enabled = enabled && state.canSeek,
            )
            Row {
                Text(time(position.toLong()), style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                Text(time(state.length), style = MaterialTheme.typography.labelSmall)
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally)) {
            FilledTonalIconButton(enabled = enabled && (state?.canPrev ?: true), modifier = Modifier.size(56.dp),
                onClick = { media("previous") }) { Icon(Icons.Rounded.SkipPrevious, stringResource(R.string.previous)) }
            FilledIconButton(enabled = enabled, modifier = Modifier.size(80.dp), onClick = { media("play_pause") }) {
                Icon(if (state?.playing == true) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    stringResource(R.string.play_pause), Modifier.size(40.dp))
            }
            FilledTonalIconButton(enabled = enabled && (state?.canNext ?: true), modifier = Modifier.size(56.dp),
                onClick = { media("next") }) { Icon(Icons.Rounded.SkipNext, stringResource(R.string.next)) }
        }
        Spacer(Modifier.size(8.dp))
        Text(stringResource(R.string.volume), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally)) {
            FilledTonalIconButton(enabled = enabled, modifier = Modifier.size(56.dp), onClick = {
                act("volume", R.string.done_volume_down, buildJsonObject { put("delta", -5) })
            }) { Icon(Icons.AutoMirrored.Rounded.VolumeDown, stringResource(R.string.volume_down)) }
            FilledTonalIconToggleButton(checked = muted, enabled = enabled, modifier = Modifier.size(56.dp), onCheckedChange = {
                muted = it
                act("volume", if (it) R.string.done_muted else R.string.done_unmuted, buildJsonObject { put("mute", it) })
            }) { Icon(Icons.AutoMirrored.Rounded.VolumeOff, stringResource(if (muted) R.string.unmute else R.string.mute)) }
            FilledTonalIconButton(enabled = enabled, modifier = Modifier.size(56.dp), onClick = {
                act("volume", R.string.done_volume_up, buildJsonObject { put("delta", 5) })
            }) { Icon(Icons.AutoMirrored.Rounded.VolumeUp, stringResource(R.string.volume_up)) }
        }
    }
}
