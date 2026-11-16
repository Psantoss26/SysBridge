package com.psantoss26.sysbridge.ui

import kotlin.math.abs

fun bytes(b: Double?): String {
    if (b == null) return "—"
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var v = b
    var i = 0
    while (abs(v) >= 1024 && i < units.lastIndex) {
        v /= 1024
        i++
    }
    return if (i == 0 || v >= 100) "%.0f %s".format(v, units[i]) else "%.1f %s".format(v, units[i])
}

fun rate(b: Double?) = bytes(b) + "/s"

fun duration(seconds: Double?): String {
    if (seconds == null) return "—"
    val m = (seconds / 60).toLong()
    val d = m / 1440
    val h = (m % 1440) / 60
    return when {
        d > 0 -> "$d d $h h"
        h > 0 -> "$h h ${m % 60} min"
        else -> "${m % 60} min"
    }
}

fun pct(p: Double?) = if (p == null) "—" else "%.0f %%".format(p)

fun temp(t: Double?) = if (t == null) null else "%.0f °C".format(t)
