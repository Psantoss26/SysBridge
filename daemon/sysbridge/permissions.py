"""Permisos por móvil: cada orden pertenece a uno, y el dueño los puede retirar por separado."""

PERMISSIONS = {
    "power": ("lock", "suspend"),
    "power_off": ("power",),  # apagar, reiniciar, hibernar, cerrar sesión
    "media": ("media", "volume"),
    "share": ("notify", "open_url", "clipboard_set"),
    "find": ("find_pc",),
    "processes": ("process_kill",),
    "macros": ("macro_run",),
    # No son órdenes: sin «files» el PC no acepta ni envía archivos con ese móvil; sin
    # «notifications» deja de enseñar sus notificaciones; sin «pc_input» descarta su ratón y teclado.
    # Del PC al móvil: leer y mandar SMS, buscar contactos, recibir el portapapeles automático.
    "sms": (),
    "contacts": (),
    "clipboard_sync": (),
    # Archivos del móvil (explorador), sus fotos y su cámara como webcam.
    "phone_files": (),
    "gallery": (),
    "camera": (),
    "files": (),
    "notifications": (),
    "pc_input": (),
}
ACTION_PERMISSION = {a: p for p, actions in PERMISSIONS.items() for a in actions}
COMMAND_ACTIONS = set(ACTION_PERMISSION)
