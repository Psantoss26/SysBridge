package com.psantoss26.sysbridge.ui.pc

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.psantoss26.sysbridge.R
import com.psantoss26.sysbridge.core.arr
import com.psantoss26.sysbridge.core.bool
import com.psantoss26.sysbridge.core.int
import com.psantoss26.sysbridge.core.num
import com.psantoss26.sysbridge.core.obj
import com.psantoss26.sysbridge.core.str
import com.psantoss26.sysbridge.ui.bytes
import com.psantoss26.sysbridge.ui.components.MeterRow
import com.psantoss26.sysbridge.ui.components.SectionCard
import com.psantoss26.sysbridge.ui.components.StatItem
import com.psantoss26.sysbridge.ui.duration
import com.psantoss26.sysbridge.ui.files.clickableRow
import com.psantoss26.sysbridge.ui.pct
import com.psantoss26.sysbridge.ui.rate
import com.psantoss26.sysbridge.ui.temp
import kotlinx.serialization.json.JsonObject

private fun Double.frac() = (this / 100).toFloat()

@Composable
fun SessionCard(m: JsonObject?) {
    val s = m?.obj("session") ?: return
    val locked = s.bool("locked") == true
    val app = s.obj("activity")?.str("app")?.takeIf { it.isNotEmpty() }
    val title = s.obj("activity")?.str("title")?.takeIf { it.isNotEmpty() && it != app }
    SectionCard(stringResource(R.string.now_on_pc)) {
        Text(
            when {
                locked -> stringResource(R.string.screen_locked)
                app != null -> app
                else -> stringResource(R.string.desktop)
            },
            style = MaterialTheme.typography.titleLarge,
        )
        if (!locked && title != null) Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (s.bool("extension") == false) Text(stringResource(R.string.extension_inactive),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun CpuCard(m: JsonObject) {
    val cpu = m.obj("cpu") ?: return
    val p = cpu.num("percent")
    val load = cpu.arr("load").firstOrNull()?.let { stringResource(R.string.load, it.toString()) }
    val parts = listOfNotNull(cpu.num("freq")?.let { "%.1f GHz".format(it / 1000) }, temp(m.obj("temps")?.num("cpu")), load)
    SectionCard(stringResource(R.string.cpu), pct(p)) {
        MeterRow(stringResource(R.string.usage), pct(p), p?.frac(), parts.joinToString(" · ").ifEmpty { null })
    }
}

@Composable
fun MemCard(m: JsonObject) {
    val mem = m.obj("mem") ?: return
    val swap = m.obj("swap")
    SectionCard(stringResource(R.string.memory), pct(mem.num("percent"))) {
        MeterRow(stringResource(R.string.ram), stringResource(R.string.used_of, bytes(mem.num("used")), bytes(mem.num("total"))),
            mem.num("percent")?.frac())
        if ((swap?.num("total") ?: 0.0) > 0)
            MeterRow(stringResource(R.string.swap), stringResource(R.string.used_of, bytes(swap?.num("used")), bytes(swap?.num("total"))),
                swap?.num("percent")?.frac())
    }
}

@Composable
fun GpuCard(g: JsonObject) {
    val util = g.num("util")
    val fan = g.num("fan")?.let { stringResource(R.string.fan, "%.0f %%".format(it)) }
    SectionCard(g.str("name") ?: "GPU", pct(util)) {
        MeterRow(stringResource(R.string.usage), pct(util), util?.frac(),
            listOfNotNull(temp(g.num("temp")), g.num("power")?.let { "%.0f W".format(it) }, fan).joinToString(" · ").ifEmpty { null })
        val used = g.num("mem_used")
        val total = g.num("mem_total")
        if (used != null && total != null && total > 0)
            MeterRow(stringResource(R.string.memory), stringResource(R.string.used_of, bytes(used), bytes(total)), (used / total).toFloat())
    }
}

@Composable
fun NetCard(m: JsonObject) {
    val net = m.obj("net") ?: return
    val io = m.obj("disk_io")
    SectionCard(stringResource(R.string.net_disk)) {
        Row {
            StatItem(stringResource(R.string.download), rate(net.num("rx")), Modifier.weight(1f))
            StatItem(stringResource(R.string.upload), rate(net.num("tx")), Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row {
            StatItem(stringResource(R.string.read), rate(io?.num("read")), Modifier.weight(1f))
            StatItem(stringResource(R.string.write), rate(io?.num("write")), Modifier.weight(1f))
        }
    }
}

@Composable
fun DisksCard(m: JsonObject) {
    val disks = m.arr("disks").filterIsInstance<JsonObject>()
    if (disks.isEmpty()) return
    SectionCard(stringResource(R.string.disks), temp(m.obj("temps")?.num("disk"))) {
        disks.forEach { d ->
            MeterRow(d.str("mount") ?: "?", stringResource(R.string.used_of, bytes(d.num("used")), bytes(d.num("total"))),
                d.num("percent")?.frac())
        }
    }
}

/** [onKill] (si el PC deja cerrar procesos): tocar una fila pide cerrarlo. */
@Composable
fun ProcsCard(m: JsonObject, onKill: ((JsonObject) -> Unit)? = null) {
    val procs = m.obj("procs") ?: return
    val top = procs.arr("top_cpu").filterIsInstance<JsonObject>().take(6)
    if (top.isEmpty()) return
    SectionCard(stringResource(R.string.processes), procs.int("count")?.toString()) {
        top.forEach { p ->
            val row = if (onKill != null) Modifier.clickableRow { onKill(p) } else Modifier
            Row(row.padding(vertical = 6.dp)) {
                Text(p.str("name") ?: "?", modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(bytes(p.num("mem")), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 12.dp))
                Text("%.1f %%".format(p.num("cpu") ?: 0.0), fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
fun SystemCard(info: JsonObject, m: JsonObject?) {
    val battery = m?.obj("battery")?.let { b ->
        val p = b.int("percent") ?: 0
        if (b.bool("charging") == true) stringResource(R.string.charging_suffix, p) else stringResource(R.string.percent, p)
    }
    val cpuModel = info.str("cpu_model")?.let {
        stringResource(R.string.cpu_detail, it, info.int("cores") ?: 0, info.int("threads") ?: 0)
    }
    val rows = listOfNotNull(
        info.str("hostname")?.let { stringResource(R.string.host_name) to it },
        info.str("os")?.let { stringResource(R.string.system) to it },
        info.str("kernel")?.let { stringResource(R.string.kernel) to it },
        cpuModel?.let { stringResource(R.string.cpu) to it },
        info.num("mem_total")?.let { stringResource(R.string.memory) to bytes(it) },
        m?.num("uptime")?.let { stringResource(R.string.uptime) to duration(it) },
        battery?.let { stringResource(R.string.battery) to it },
    )
    SectionCard(stringResource(R.string.computer)) {
        rows.forEach { (k, v) ->
            Row(Modifier.padding(vertical = 3.dp)) {
                Text(k, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(110.dp))
                Text(v)
            }
        }
    }
}
