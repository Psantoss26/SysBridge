package com.psantoss26.sysbridge

/** Mensaje para el usuario a partir del código de error de una orden. */
fun errorText(code: String?): String = when (code) {
    null -> "No se pudo"
    "locked" -> "El PC está bloqueado"
    "timeout" -> "El PC no responde"
    "disconnected", "not_connected" -> "Sin conexión con el PC"
    "unpaired" -> "Primero empareja un PC"
    "no_session" -> "No hay sesión abierta en el PC"
    "no_player" -> "No hay nada reproduciéndose"
    "unknown_action" -> "El PC no sabe hacer eso: actualízalo"
    "bad_args" -> "Datos no válidos"
    "forbidden" -> "El PC no permite eso a este móvil"
    "expired" -> "La orden llegó tarde al PC y no se hizo"
    "busy" -> "El PC está con otra transferencia"
    "no_space" -> "No hay espacio en el PC"
    "bad_hash", "incomplete" -> "El archivo llegó dañado; vuelve a enviarlo"
    "write_failed" -> "No se pudo guardar el archivo"
    "bad_token" -> "El PC rechazó la transferencia; vuelve a enviarla"
    "cancelled", "closed" -> "Se canceló la transferencia"
    "io" -> "Se cortó la transferencia"
    else -> "No se pudo ($code)"
}
