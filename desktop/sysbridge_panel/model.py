"""Lógica del panel sin GTK (se prueba en tests/test_panel.py)."""

import re

URL_RE = re.compile(r"^https?://\S+$", re.IGNORECASE)
SHARE_MAX_TEXT = 100_000

FILE_ERRORS = {
    "ambiguous": "Hay varios móviles conectados: elige uno arriba",
    "unsupported": "La app del móvil es antigua y no sabe recibir archivos",
    "no_space": "El móvil no tiene espacio",
    "forbidden": "Este móvil no tiene permiso para archivos (actívalo en las preferencias)",
    "not_connected": "El móvil no está conectado",
    "busy": "El móvil está ocupado con otra transferencia",
    "timeout": "El móvil no respondió a tiempo",
    "read_failed": "No se pudo leer el archivo",
    "bad_args": "Solo se envían archivos normales de hasta 64 GiB",
    "cancelled": "Envío cancelado",
    "bad_hash": "Llegó dañado: inténtalo de nuevo",
    "incomplete": "Llegó incompleto: inténtalo de nuevo",
    "write_failed": "El móvil no pudo guardarlo",
    "no_session": "El móvil ya no espera el archivo",
    "no_service": "El servicio sysbridged no está activo",
}

SHARE_ERRORS = {
    "not_connected": "El móvil no está conectado",
    "unsupported": "Actualiza la app del móvil para recibir enlaces y texto",
    "bad_args": "Solo se pueden enviar enlaces http(s) o texto de hasta 100 000 caracteres",
}

NETWORKS = {"wifi": "Wi-Fi", "cellular": "Datos móviles", "ethernet": "Ethernet", "vpn": "VPN"}


def expand_paths(paths: list[str], limit: int = 1000) -> list[str]:
    """Las carpetas se cambian por sus archivos (recorridas enteras, sin ocultos)."""
    import os
    out = []
    for p in paths:
        if os.path.isdir(p):
            for base, dirs, files in os.walk(p):
                dirs[:] = sorted(d for d in dirs if not d.startswith("."))
                out += [os.path.join(base, f) for f in sorted(files) if not f.startswith(".")]
        else:
            out.append(p)
        if len(out) > limit:
            break
    return out[:limit]


def file_error(code: str | None) -> str:
    return FILE_ERRORS.get(code or "", f"No se pudo enviar ({code})")


def pick_device(devices: list[dict], chosen: str | None) -> dict | None:
    """El móvil que enseña el panel: el elegido si sigue emparejado; si no, el primero conectado;
    si no, el primero."""
    by_id = {d.get("id"): d for d in devices}
    if chosen in by_id:
        return by_id[chosen]
    return next((d for d in devices if d.get("connected")), devices[0] if devices else None)


def battery_text(phone: dict) -> str:
    b = phone.get("battery")
    if not isinstance(b, int) or isinstance(b, bool):
        return ""
    return f"{b} %"


def phone_details(device: dict) -> str:
    """Una línea con lo que se sabe del móvil conectado: carga y red."""
    if not device.get("connected"):
        return "Desconectado"
    phone = device.get("phone") or {}
    parts = []
    if phone.get("charging") is True:
        parts.append("Cargando")
    net = phone.get("network")
    if isinstance(net, str) and net:
        wifi = phone.get("wifi")
        label = NETWORKS.get(net, net)
        parts.append(f"{label} ({wifi})" if net == "wifi" and isinstance(wifi, str) and wifi else label)
    return " · ".join(parts) or "Conectado"


def share_payload(text: str) -> dict | None:
    """Mensaje `share` para el texto del portapapeles, o None si no hay nada que mandar."""
    if not text or not text.strip():
        return None
    stripped = text.strip()
    if URL_RE.match(stripped):
        return {"type": "share", "kind": "url", "content": stripped}
    if len(text) > SHARE_MAX_TEXT:
        return None
    return {"type": "share", "kind": "text", "content": text}
