package com.psantoss26.sysbridge

/** Mensaje para el usuario a partir del código de error de una orden (en el idioma del móvil). */
fun errorText(code: String?): String {
    val res = SysBridgeApp.instance
    val id = when (code) {
        null -> R.string.err_generic
        "locked" -> R.string.err_locked
        "timeout" -> R.string.err_timeout
        "disconnected", "not_connected" -> R.string.err_disconnected
        "unpaired" -> R.string.err_unpaired
        "no_session" -> R.string.err_no_session
        "no_player" -> R.string.err_no_player
        "unknown_action" -> R.string.err_unknown_action
        "bad_args" -> R.string.err_bad_args
        "forbidden" -> R.string.err_forbidden
        "expired" -> R.string.err_expired
        "busy" -> R.string.err_busy
        "no_space" -> R.string.err_no_space
        "bad_hash", "incomplete" -> R.string.err_bad_hash
        "write_failed" -> R.string.err_write_failed
        "bad_token" -> R.string.err_bad_token
        "cancelled", "closed" -> R.string.err_cancelled
        "io" -> R.string.err_io
        "not_same_process" -> R.string.err_not_same_process
        "not_allowed" -> R.string.err_not_allowed
        "unknown_macro" -> R.string.err_unknown_macro
        else -> return res.getString(R.string.err_other, code)
    }
    return res.getString(id)
}
