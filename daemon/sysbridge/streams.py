"""Pantalla del móvil en el PC: relé entre el canal de datos del móvil y el panel (stream.sock).

El daemon no decodifica nada. Pasa los paquetes del móvil al panel tal cual (con una cola acotada:
si el panel no da abasto, tira fotogramas no clave y pide uno clave), y la entrada del panel al
móvil, validada. Protocolo en docs/protocolo.md (*Streams*).
"""

import asyncio
import json
import logging
import math
import secrets
import struct
import time
from dataclasses import dataclass, field

from .feature import Feature
from .files import cut, send_line
from .protocol import ProtocolError, encode, read_message

log = logging.getLogger("sysbridged")

HEADER = struct.Struct(">BBQI")  # tipo, flags, pts en µs, longitud
META, VIDEO, AUDIO = 0, 1, 2
FLAG_KEY, FLAG_CONFIG = 1, 2
MAX_PACKET = 4 * 1024 * 1024

# tipo de stream → (capacidad que declara el móvil, permiso del PC o None)
KINDS = {"screen": ("screen", None), "camera": ("camera", "camera")}
FACINGS = ("back", "front")
POINTER = ("down", "move", "up", "cancel")
KEYS = ("back", "home", "recents", "notifications", "quick_settings", "lock", "screenshot", "power_dialog",
        "enter", "backspace", "delete", "tab", "escape", "left", "right", "up", "down")
MAX_TEXT = 1000
BITRATE = (500_000, 20_000_000)
SIZE = (240, 2560)
FPS = (5, 60)
REJECT_ERRORS = ("denied", "disabled", "busy", "unsupported", "failed", "no_permission")


def _num(v, lo: float, hi: float) -> float | None:
    if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v) or not lo <= v <= hi:
        return None
    return float(v)


def _int(v, lo: int, hi: int, default: int) -> int | None:
    if v is None:
        return default
    if isinstance(v, bool) or not isinstance(v, int) or not lo <= v <= hi:
        return None
    return v


def clean_input(msg: dict) -> dict | None:
    """Lo que el panel puede mandar al móvil, con solo los campos conocidos; None si no vale."""
    t = msg.get("type")
    if t in ("keyframe", "stop"):
        return {"type": t}
    if t == "bitrate":
        bps = _int(msg.get("bps"), *BITRATE, default=-1)
        return {"type": "bitrate", "bps": bps} if bps and bps > 0 else None
    if t != "input":
        return None
    kind = msg.get("kind")
    if kind in POINTER or kind == "scroll":
        x, y = _num(msg.get("x"), 0, 1), _num(msg.get("y"), 0, 1)
        if x is None or y is None:
            return None
        out = {"type": "input", "kind": kind, "x": x, "y": y}
        if kind == "scroll":
            dx, dy = _num(msg.get("dx", 0), -1, 1), _num(msg.get("dy", 0), -1, 1)
            if dx is None or dy is None:
                return None
            out.update(dx=dx, dy=dy)
        return out
    if kind == "key":
        return {"type": "input", "kind": "key", "key": msg["key"]} if msg.get("key") in KEYS else None
    if kind == "text":
        text = msg.get("text")
        if isinstance(text, str) and 0 < len(text) <= MAX_TEXT:
            return {"type": "input", "kind": "text", "text": text}
    return None


@dataclass(eq=False)
class Stream:
    id: str
    device_id: str
    kind: str
    token: str = field(default_factory=lambda: secrets.token_urlsafe(32))
    created: float = field(default_factory=time.monotonic)
    # (reader, writer) del canal del móvil, o None si lo rechazó (el motivo en `error`).
    data: asyncio.Future = field(default_factory=lambda: asyncio.get_running_loop().create_future())
    finished: asyncio.Future = field(default_factory=lambda: asyncio.get_running_loop().create_future())
    error: str | None = None
    rejected: bool = False  # el móvil dijo que no: no hace falta mandarle stream_stop
    started: bool = False  # el panel ya recibe paquetes binarios (los errores van en un `meta`)
    phone_writer: asyncio.StreamWriter | None = None
    task: asyncio.Task | None = None

    def end(self, error: str | None = None) -> None:
        if self.error is None:
            self.error = error
        if not self.data.done():
            self.data.set_result(None)
        if self.task is not None:
            self.task.cancel()


class Streams(Feature):
    phone_handlers = {"stream_reject": "phone_reject"}
    channels = {"stream": "data_connection"}
    capabilities = ("streams",)
    phone_capabilities = ("screen", "camera")
    token_ttl = 60.0  # para aceptar en el móvil y abrir el canal
    panel_buffer = 2 * 1024 * 1024  # por encima, se tiran fotogramas no clave
    panel_stuck = 16 * 1024 * 1024  # el panel no lee: se corta

    def __init__(self, daemon):
        super().__init__(daemon)
        self.active: dict[str, Stream] = {}  # device_id → stream
        self.tokens: dict[str, Stream] = {}

    # --- ciclo de vida ---

    async def on_disconnected(self, sess) -> None:
        self._end_device(sess.device_id, "not_connected")

    async def on_forget(self, device_id: str) -> None:
        self._end_device(device_id, "cancelled")

    async def close(self) -> None:
        for s in list(self.active.values()):
            s.end("cancelled")

    def _end_device(self, device_id: str, error: str) -> None:
        s = self.active.get(device_id)
        if s is not None:
            s.end(error)

    # --- móvil ---

    async def phone_reject(self, sess, msg: dict) -> None:
        s = self.active.get(sess.device_id)
        if s is None or msg.get("id") != s.id or s.data.done():
            return
        error = msg.get("error")
        s.rejected = True
        s.end(error if error in REJECT_ERRORS else "denied")

    async def data_connection(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter,
                              msg: dict, address: str) -> None:
        """Canal `channel_open {kind: "stream"}`: se engancha a su stream y vive lo que él."""
        token, sid = msg.get("token"), msg.get("id")
        s = self.tokens.get(token) if isinstance(token, str) else None
        if s is None or not isinstance(sid, str) or not secrets.compare_digest(sid.encode(), s.id.encode()) \
                or s.data.done() or time.monotonic() - s.created > self.token_ttl:
            self.daemon.failures.fail(address)
            log.warning("canal de pantalla con un token no válido desde %s", address)
            await send_line(writer, {"type": "error", "code": "bad_token", "message": "Token no válido"})
            return
        del self.tokens[token]
        s.phone_writer = writer
        s.data.set_result((reader, writer))
        try:
            await asyncio.shield(s.finished)
        except asyncio.CancelledError:
            s.end("cancelled")
            raise

    # --- panel (stream.sock) ---

    def _pick(self, device_id, capability: str = "screen") -> tuple[object | None, str | None]:
        sessions = self.daemon.sessions
        if device_id is not None:
            sess = sessions.get(device_id) if isinstance(device_id, str) else None
            if sess is None:
                return None, "not_connected"
        else:
            if not sessions:
                return None, "not_connected"
            capable = [s for s in sessions.values() if capability in s.capabilities]
            if len(capable) > 1:
                return None, "ambiguous"
            sess = capable[0] if capable else next(iter(sessions.values()))
        if capability not in sess.capabilities:
            return None, "unsupported"
        return sess, None

    async def handle_panel(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        """Una conexión de stream.sock: una petición, y luego el stream hasta que alguien cierre."""
        try:
            try:
                msg = await read_message(reader, 10)
            except (ProtocolError, asyncio.TimeoutError):
                msg = None
            error = None
            if msg is None or msg.get("type") != "stream_open":
                error = "bad_args"
            else:
                kind = msg.get("kind", "screen")
                opts = (_int(msg.get("max_size"), *SIZE, default=1080), _int(msg.get("fps"), *FPS, default=30),
                        _int(msg.get("bitrate"), *BITRATE, default=6_000_000))
                facing = msg.get("facing", "back")
                if kind not in KINDS or None in opts or facing not in FACINGS:
                    error = "bad_args"
            if error is None:
                capability, permission = KINDS[kind]
                sess, error = self._pick(msg.get("device_id"), capability)
            if error is None and permission and not self.daemon.permissions(sess.device_id).get(permission):
                error = "forbidden"
            if error is None and sess.device_id in self.active:
                error = "busy"
            if error is not None:
                await send_line(writer, {"type": "stream_error", "error": error})
                return
            await self._run(sess, kind, opts, reader, writer, facing)
        finally:
            writer.close()

    async def _run(self, sess, kind: str, opts: tuple, reader, writer, facing: str = "back") -> None:
        s = Stream(id=secrets.token_hex(8), device_id=sess.device_id, kind=kind)
        s.task = asyncio.current_task()
        self.active[s.device_id] = s
        self.tokens[s.token] = s
        max_size, fps, bitrate = opts
        try:
            req = {"type": "stream_request", "id": s.id, "kind": kind, "token": s.token,
                   "max_size": max_size, "fps": fps, "bitrate": bitrate}
            if kind == "camera":
                req["facing"] = facing
            ok = await sess.conn.send(req)
            if not ok:
                await send_line(writer, {"type": "stream_error", "error": "not_connected"})
                return
            await send_line(writer, {"type": "stream_waiting"})
            name = self.daemon.device_name(s.device_id)
            log.info("pantalla de %s pedida", name)
            # Mientras el móvil decide, si el panel se cierra se cancela.
            hangup = asyncio.ensure_future(reader.read(1))
            try:
                done, _ = await asyncio.wait({s.data, hangup}, timeout=self.token_ttl,
                                             return_when=asyncio.FIRST_COMPLETED)
            finally:
                if not hangup.done():
                    hangup.cancel()
            # Lo que leyó el vigilante: b"" o una excepción = el panel se fue; un byte = ya mandó algo.
            first = b""
            gone = False
            if hangup.done() and not hangup.cancelled():
                gone = hangup.exception() is not None or not (first := hangup.result())
            if s.data not in done:
                if gone:
                    s.end("cancelled")
                else:
                    await send_line(writer, {"type": "stream_error", "error": "timeout"})
                return
            channel = s.data.result()
            if channel is None:
                await send_line(writer, {"type": "stream_error", "error": s.error or "denied"})
                return
            if gone:
                return  # el panel se fue justo cuando el móvil aceptó
            await send_line(writer, {"type": "stream_started"})
            s.started = True
            log.info("pantalla de %s en directo", name)
            await self._relay(s, channel, reader, writer, first)
        except asyncio.CancelledError:
            # Cortado desde fuera (el móvil se desconectó, lo olvidaron, el daemon se para): el panel
            # se entera del motivo antes del cierre.
            if s.error and not writer.is_closing():
                if s.started:
                    body = json.dumps({"error": s.error}).encode()
                    writer.write(HEADER.pack(META, 0, 0, len(body)) + body)
                else:
                    writer.write(encode({"type": "stream_error", "error": s.error}))
            raise
        finally:
            self.tokens.pop(s.token, None)
            if self.active.get(s.device_id) is s:
                del self.active[s.device_id]
            if s.phone_writer is not None:
                cut(s.phone_writer)
            elif not s.rejected and self.daemon.sessions.get(s.device_id):
                await self.daemon.sessions[s.device_id].conn.send({"type": "stream_stop", "id": s.id})
            if not s.finished.done():
                s.finished.set_result(None)
            log.info("pantalla de %s cerrada%s", self.daemon.device_name(s.device_id),
                     f" ({s.error})" if s.error else "")

    async def _relay(self, s: Stream, channel, panel_reader, panel_writer, first: bytes) -> None:
        phone_reader, phone_writer = channel
        down = asyncio.ensure_future(self._phone_to_panel(phone_reader, phone_writer, panel_writer))
        up = asyncio.ensure_future(self._panel_to_phone(panel_reader, phone_writer, first))
        try:
            await asyncio.wait({down, up}, return_when=asyncio.FIRST_COMPLETED)
        finally:
            for t in (down, up):
                t.cancel()
            await asyncio.gather(down, up, return_exceptions=True)

    async def _phone_to_panel(self, phone_reader, phone_writer, panel_writer) -> None:
        waiting_key = False
        transport = panel_writer.transport
        transport.set_write_buffer_limits(high=self.panel_stuck)
        while True:
            try:
                head = await phone_reader.readexactly(HEADER.size)
                kind, flags, _pts, size = HEADER.unpack(head)
                if kind not in (META, VIDEO, AUDIO) or size > MAX_PACKET:
                    log.warning("paquete de pantalla no válido (tipo %d, %d bytes)", kind, size)
                    return
                data = await phone_reader.readexactly(size)
            except (asyncio.IncompleteReadError, ConnectionError, OSError):
                return
            if kind == AUDIO:
                continue  # todavía no
            if kind == VIDEO:
                key = bool(flags & (FLAG_KEY | FLAG_CONFIG))
                buffered = transport.get_write_buffer_size()
                if waiting_key and not key:
                    continue
                if not key and buffered > self.panel_buffer:
                    if not waiting_key:  # se pide una vez por atasco
                        phone_writer.write(encode({"type": "keyframe"}))
                    waiting_key = True
                    continue
                if key and not flags & FLAG_CONFIG:
                    waiting_key = False
            if transport.is_closing() or transport.get_write_buffer_size() > self.panel_stuck:
                return
            panel_writer.write(head + data)

    async def _panel_to_phone(self, panel_reader, phone_writer, first: bytes) -> None:
        buf = first
        while True:
            try:
                chunk = await panel_reader.readline()
            except (ValueError, ConnectionError, OSError):
                return
            line = buf + chunk
            buf = b""
            if not chunk or not line.endswith(b"\n"):
                return  # el panel cerró
            try:
                msg = json.loads(line)
            except ValueError:
                continue
            out = clean_input(msg) if isinstance(msg, dict) else None
            if out is None:
                continue
            phone_writer.write(encode(out))
            if out["type"] == "stop":
                try:
                    await asyncio.wait_for(phone_writer.drain(), 2)
                except (ConnectionError, OSError, asyncio.TimeoutError):
                    pass
                return
            if phone_writer.transport.get_write_buffer_size() > 1024 * 1024:
                return  # el móvil no lee su entrada: algo va mal
