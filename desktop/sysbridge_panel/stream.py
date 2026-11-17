"""Cliente de stream.sock: pide la pantalla del móvil, recibe sus paquetes y le manda la entrada.

Lee en su propio hilo. El vídeo va directo a la tubería de GStreamer (es segura entre hilos); lo
demás (estados, `meta`, errores) llega al hilo de GTK con GLib.idle_add.
"""

import json
import os
import socket
import struct
import threading

from gi.repository import GLib

from .client import RUNTIME_DIR

HEADER = struct.Struct(">BBQI")
META, VIDEO = 0, 1
MAX_PACKET = 4 * 1024 * 1024

# Preajustes de calidad: lado mayor, fotogramas por segundo y bitrate.
PRESETS = {
    "fluido": (720, 30, 3_000_000),
    "equilibrado": (1080, 30, 6_000_000),
    "nitido": (1600, 60, 12_000_000),
}

ERRORS = {
    "denied": "Se rechazó en el móvil",
    "disabled": "En el móvil está desactivado «Permitir ver la pantalla desde el PC» (Ajustes de la app)",
    "busy": "El móvil ya está compartiendo su pantalla",
    "unsupported": "La app del móvil no sabe compartir la pantalla: actualízala",
    "failed": "El móvil no pudo empezar a grabar la pantalla",
    "not_connected": "El móvil no está conectado",
    "ambiguous": "Hay varios móviles: elige uno arriba",
    "timeout": "Nadie aceptó en el móvil a tiempo",
    "cancelled": "Se cortó",
    "no_service": "El servicio sysbridged no está activo",
    "bad_args": "Petición no válida",
    "forbidden": "Este PC no tiene permiso (actívalo en las preferencias de SysBridge)",
    "no_permission": "Android no ha dado el permiso en el móvil",
}


def error_text(code: str | None) -> str:
    return ERRORS.get(code or "", f"No se pudo ({code})")


def _read_exact(f, n: int) -> bytes | None:
    buf = f.read(n)
    return buf if buf is not None and len(buf) == n else None


class StreamClient:
    """Callbacks (en el hilo de GTK): `on_state(state)` con "waiting" o "live", `on_meta(dict)` y
    `on_end(error|None)`. `on_video(bytes)` se llama en el hilo lector."""

    def __init__(self, device_id, preset, on_state, on_meta, on_video, on_end, kind="screen", facing="back"):
        self._device_id = device_id
        self._kind, self._facing = kind, facing
        self._preset = PRESETS.get(preset, PRESETS["equilibrado"])
        self._on_state, self._on_meta, self._on_video, self._on_end = on_state, on_meta, on_video, on_end
        self._sock: socket.socket | None = None
        self._lock = threading.Lock()
        self._stopped = False
        self.live = False

    def start(self) -> None:
        threading.Thread(target=self._run, name="sysbridge-stream", daemon=True).start()

    def stop(self) -> None:
        with self._lock:  # con el mismo cerrojo que _run: o no llega a conectar, o se le corta
            self._stopped = True
            s = self._sock
            if s is not None:
                try:
                    s.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass

    def send(self, msg: dict) -> None:
        """Entrada para el móvil. Solo con el stream en directo; si no, se ignora."""
        if not self.live:
            return
        data = (json.dumps(msg, separators=(",", ":")) + "\n").encode()
        with self._lock:
            try:
                if self._sock is not None:
                    self._sock.sendall(data)
            except OSError:
                pass

    def _end(self, error):
        self.live = False
        GLib.idle_add(self._on_end, None if self._stopped else error)

    def _run(self) -> None:
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        with self._lock:
            if self._stopped:  # parado antes de empezar
                s.close()
                self._end(None)
                return
            self._sock = s
        try:
            try:
                s.connect(os.path.join(RUNTIME_DIR, "stream.sock"))
            except OSError:
                self._end("no_service")
                return
            max_size, fps, bitrate = self._preset
            msg = {"type": "stream_open", "kind": self._kind, "max_size": max_size, "fps": fps, "bitrate": bitrate}
            if self._kind == "camera":
                msg["facing"] = self._facing
            if self._device_id:
                msg["device_id"] = self._device_id
            s.sendall((json.dumps(msg) + "\n").encode())
            f = s.makefile("rb", buffering=256 * 1024)
            while True:  # líneas hasta que empieza
                line = f.readline()
                if not line:
                    self._end("cancelled")
                    return
                r = json.loads(line)
                if r.get("type") == "stream_waiting":
                    GLib.idle_add(self._on_state, "waiting")
                elif r.get("type") == "stream_started":
                    self.live = True
                    GLib.idle_add(self._on_state, "live")
                    break
                else:
                    self._end(r.get("error") or "cancelled")
                    return
            error = "cancelled"
            while True:  # paquetes
                head = _read_exact(f, HEADER.size)
                if head is None:
                    break
                kind, _flags, _pts, size = HEADER.unpack(head)
                if size > MAX_PACKET:
                    break
                data = _read_exact(f, size)
                if data is None:
                    break
                if kind == VIDEO:
                    self._on_video(data)
                elif kind == META:
                    try:
                        meta = json.loads(data)
                    except ValueError:
                        continue
                    if "error" in meta:
                        error = meta["error"]
                    else:
                        GLib.idle_add(self._on_meta, meta)
            self._end(error)
        except (OSError, ValueError):
            self._end("cancelled")
        finally:
            with self._lock:
                self._sock = None
            s.close()
