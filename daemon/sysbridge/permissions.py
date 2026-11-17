"""Permisos por móvil: cada orden pertenece a uno, y el dueño los puede retirar por separado."""

PERMISSIONS = {
    "power": ("lock", "suspend"),
    "media": ("media", "volume"),
    "share": ("notify", "open_url", "clipboard_set"),
    "find": ("find_pc",),
    # No es una orden: si se retira, el PC no acepta ni envía archivos con ese móvil.
    "files": (),
    # No es una orden: si se retira, el PC deja de enseñar las notificaciones de ese móvil.
    "notifications": (),
}
ACTION_PERMISSION = {a: p for p, actions in PERMISSIONS.items() for a in actions}
COMMAND_ACTIONS = set(ACTION_PERMISSION)
