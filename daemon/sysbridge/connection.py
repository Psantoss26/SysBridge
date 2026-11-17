"""Piezas comunes de las conexiones: envío serializado, credenciales del socket y límite de intentos."""

import asyncio
import socket
import struct
import time

from .protocol import encode


def peer_uid(conn: asyncio.StreamWriter | socket.socket) -> int | None:
    sock = conn if isinstance(conn, socket.socket) else conn.get_extra_info("socket")
    if sock is None:
        return None
    try:
        creds = sock.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
    except OSError:
        return None
    _pid, uid, _gid = struct.unpack("3i", creds)
    return uid


def set_keepalive(writer: asyncio.StreamWriter) -> None:
    sock = writer.get_extra_info("socket")
    if sock is None:
        return
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPIDLE, 30)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPINTVL, 10)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPCNT, 3)
    except OSError:
        pass


class Connection:
    """Envío serializado sobre un StreamWriter."""

    def __init__(self, writer: asyncio.StreamWriter):
        self.writer = writer
        self._lock = asyncio.Lock()
        self.closed = False

    async def send(self, msg: dict) -> bool:
        if self.closed:
            return False
        try:
            async with self._lock:
                self.writer.write(encode(msg))
                await asyncio.wait_for(self.writer.drain(), 10)
            return True
        except (ConnectionError, OSError, asyncio.TimeoutError, RuntimeError):
            self.close()
            return False

    def close(self) -> None:
        if not self.closed:
            self.closed = True
            try:
                self.writer.close()
            except Exception:  # noqa: BLE001
                pass


class FailureTracker:
    """Limita intentos fallidos de emparejado o autenticación por IP."""

    def __init__(self, limit: int = 5, window: float = 60):
        self.limit, self.window = limit, window
        self.fails: dict[str, list[float]] = {}

    def blocked(self, ip: str) -> bool:
        now = time.monotonic()
        recent = [t for t in self.fails.get(ip, []) if now - t < self.window]
        self.fails[ip] = recent
        return len(recent) >= self.limit

    def fail(self, ip: str) -> None:
        self.fails.setdefault(ip, []).append(time.monotonic())
