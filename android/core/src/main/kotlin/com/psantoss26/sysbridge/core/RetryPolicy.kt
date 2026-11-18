package com.psantoss26.sysbridge.core

/**
 * Cuándo volver a probar la conexión con el PC.
 *
 * Mientras se busca, la espera crece de 1 s a 1 min. Si el PC avisa de que se apaga (`bye` con
 * `poweroff`), o lleva [giveUpMs] sin aparecer, se pasa a reposo: un intento cada [idleMs], o antes
 * si algo lo despierta (vuelve la red, se abre la app…). Así el móvil no se pasa el día buscando un
 * PC apagado. Un `bye` de `reboot` o `stop` abre una ventana nueva de búsqueda: el PC vuelve pronto.
 *
 * Los tiempos son de un reloj monótono cualquiera (en la app, `elapsedRealtime`).
 */
class RetryPolicy(
    private val giveUpMs: Long = 5 * 60_000L,
    private val idleMs: Long = 15 * 60_000L,
) {
    /** En reposo: no se busca seguido. */
    var idle = false
        private set

    /** El PC dijo que se apagaba (para decirlo en la interfaz). */
    var shutdown = false
        private set

    private var backoff = MIN_BACKOFF_MS
    private var failingSince = -1L

    fun connected() {
        idle = false
        shutdown = false
        backoff = MIN_BACKOFF_MS
        failingSince = -1L
    }

    /**
     * Ha fallado el intento o se ha cortado la sesión; [bye] es el motivo con el que se despidió el
     * PC, si lo hizo. Devuelve cuánto esperar antes del siguiente intento.
     */
    fun failed(now: Long, bye: String? = null): Long {
        when (bye) {
            "poweroff" -> {
                idle = true
                shutdown = true
            }
            null -> Unit
            else -> wake(now) // reboot, stop o un motivo nuevo: vuelve pronto
        }
        if (!idle) {
            if (failingSince < 0) failingSince = now
            if (now - failingSince >= giveUpMs) idle = true
        }
        if (idle) return idleMs
        return backoff.also { backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS) }
    }

    /** Hay motivo para buscar seguido otra vez (se ha encendido el PC por la red, el usuario insiste…). */
    fun wake(now: Long) {
        idle = false
        shutdown = false
        backoff = MIN_BACKOFF_MS
        failingSince = now
    }

    companion object {
        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 60_000L
    }
}
