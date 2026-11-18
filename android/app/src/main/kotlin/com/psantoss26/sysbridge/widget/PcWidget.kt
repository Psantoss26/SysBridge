package com.psantoss26.sysbridge.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.ImageProvider
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.components.CircleIconButton
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.LinkState
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.comm.ClipboardSendActivity
import com.psantoss26.sysbridge.ui.MainActivity
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Widget de inicio: el PC, si está conectado, y cuatro botones (bloquear, buscar, ⏯, portapapeles). */
class PcWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        // Se lee aquí (fuera de la composición); Link vuelve a pintar el widget cuando cambia.
        val state = Link.state.value
        provideContent { GlanceTheme { Content(context, state) } }
    }

    @Composable
    private fun Content(ctx: Context, state: LinkState) {
        val name = Link.server?.name ?: ctx.getString(R.string.pc_default_name)
        val status = when (state) {
            is LinkState.Connected -> ctx.getString(R.string.connected)
            is LinkState.Connecting -> ctx.getString(if (state.reconnecting) R.string.state_reconnecting else R.string.state_searching)
            is LinkState.Offline -> ctx.getString(if (state.shutdown) R.string.state_pc_off else R.string.state_pc_away)
            LinkState.Unpaired -> ctx.getString(R.string.err_unpaired)
            else -> ctx.getString(R.string.state_paused)
        }
        val enabled = state is LinkState.Connected
        Column(
            GlanceModifier.fillMaxSize().background(GlanceTheme.colors.widgetBackground).cornerRadius(24.dp).padding(12.dp)
                .clickable(actionStartActivity<MainActivity>()),
        ) {
            Text(name, style = TextStyle(fontWeight = FontWeight.Bold, fontSize = 16.sp, color = GlanceTheme.colors.onSurface), maxLines = 1)
            Text(status, style = TextStyle(fontSize = 12.sp, color = if (enabled) GlanceTheme.colors.primary else GlanceTheme.colors.onSurfaceVariant))
            Spacer(GlanceModifier.height(10.dp))
            Row(GlanceModifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Button(R.drawable.ic_lock, ctx.getString(R.string.lock), enabled, actionRunCallback<LockAction>())
                Button(R.drawable.ic_find, ctx.getString(R.string.find_pc), enabled, actionRunCallback<FindAction>())
                Button(R.drawable.ic_play, ctx.getString(R.string.play_pause), enabled, actionRunCallback<PlayPauseAction>())
                Button(R.drawable.ic_clipboard, ctx.getString(R.string.send_clipboard), enabled, actionStartActivity<ClipboardSendActivity>())
            }
        }
    }

    @Composable
    private fun Button(icon: Int, label: String, enabled: Boolean, action: androidx.glance.action.Action) {
        CircleIconButton(ImageProvider(icon), label, onClick = action, enabled = enabled,
            modifier = GlanceModifier.padding(horizontal = 4.dp))
        Spacer(GlanceModifier.width(2.dp))
    }

    companion object {
        /** Lo llama Link cuando cambia la conexión. */
        suspend fun refresh(ctx: Context) = runCatching { PcWidget().updateAll(ctx) }
    }
}

class PcWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = PcWidget()
}

class LockAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Link.command("lock")
    }
}

class FindAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Link.command("find_pc")
    }
}

class PlayPauseAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Link.command("media", buildJsonObject { put("key", "play_pause") })
    }
}
