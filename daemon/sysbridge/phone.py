"""Conexión TLS del móvil: emparejado, reto de identidad y reparto de mensajes a las funciones."""

import asyncio
import logging
import time
from dataclasses import dataclass, field

from . import crypto
from .connection import Connection, set_keepalive
from .protocol import ProtocolError, read_message

log = logging.getLogger("sysbridged")

HANDSHAKE_TIMEOUT = 15
SESSION_IDLE_TIMEOUT = 75


@dataclass(eq=False)
class PhoneSession:
    conn: Connection
    address: str
    device_id: str | None = None
    authed: bool = False
    subscriptions: set = field(default_factory=set)
    phone_state: dict = field(default_factory=dict)
    capabilities: set = field(default_factory=set)
    connected_at: float = field(default_factory=time.time)


class PhoneLink:
    def __init__(self, daemon):
        self.daemon = daemon

    async def handle(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        d = self.daemon
        peer = writer.get_extra_info("peername") or ("?", 0)
        ip = peer[0]
        set_keepalive(writer)
        sess = PhoneSession(conn=Connection(writer), address=ip)
        if d.failures.blocked(ip):
            await sess.conn.send({"type": "error", "code": "rate_limited", "message": "Demasiados intentos"})
            sess.conn.close()
            return
        try:
            await self._loop(sess, reader)
        except ProtocolError as e:
            log.warning("protocolo inválido desde %s: %s", ip, e)
        except Exception:  # noqa: BLE001
            log.exception("error en la sesión de %s", ip)
        finally:
            sess.conn.close()
            if sess.device_id and d.sessions.get(sess.device_id) is sess:
                del d.sessions[sess.device_id]
                log.info("móvil desconectado: %s", sess.device_id)
                await d.emit("on_disconnected", sess)
                await d.broadcast_status()

    async def _loop(self, sess: PhoneSession, reader: asyncio.StreamReader) -> None:
        d = self.daemon
        challenge = None
        while True:
            timeout = SESSION_IDLE_TIMEOUT if sess.authed else HANDSHAKE_TIMEOUT
            try:
                msg = await read_message(reader, timeout)
            except asyncio.TimeoutError:
                log.info("sesión inactiva, se cierra: %s", sess.device_id or sess.address)
                return
            if msg is None:
                return
            t = msg["type"]

            if sess.authed:
                await self._dispatch(sess, msg)
            elif t == "pair":
                if not await d.pairing.pair(sess, msg):
                    return
            elif t == "hello":
                dev_id = msg.get("device_id")
                if not isinstance(dev_id, str) or dev_id not in d.store.devices:
                    d.failures.fail(sess.address)
                    await sess.conn.send({"type": "error", "code": "unknown_device",
                                          "message": "Este móvil no está emparejado"})
                    return
                sess.device_id = dev_id
                caps = msg.get("capabilities")
                if isinstance(caps, list):
                    sess.capabilities = {c for c in caps if c in d.phone_capabilities}
                challenge = crypto.nonce()
                await sess.conn.send({"type": "challenge", "nonce": challenge,
                                      "server_id": d.store.server_id})
            elif t == "auth" and challenge and sess.device_id:
                dev = d.store.devices.get(sess.device_id)
                message = crypto.auth_message(d.store.server_id, sess.device_id, challenge)
                if not dev or not crypto.verify(dev["identity_key"], message, msg.get("signature")):
                    d.failures.fail(sess.address)
                    await sess.conn.send({"type": "error", "code": "bad_signature",
                                          "message": "Firma no válida"})
                    return
                await self._established(sess)
            elif t == "ping":
                await sess.conn.send({"type": "pong", "t": msg.get("t")})
            elif t in ("channel_open", "file_data") and challenge is None:
                # Conexión de datos (archivo, y más adelante vídeo): vive lo que ella y no es una
                # sesión. `file_data` es el nombre antiguo de `channel_open {kind: "file"}`.
                kind = "file" if t == "file_data" else msg.get("kind")
                handler = d.channel_handlers.get(kind) if isinstance(kind, str) else None
                if handler is None:
                    await sess.conn.send({"type": "error", "code": "unknown_channel",
                                          "message": f"Canal desconocido: {kind}"})
                    return
                await handler(reader, sess.conn.writer, msg, sess.address)
                return
            else:
                await sess.conn.send({"type": "error", "code": "not_authenticated",
                                      "message": "Primero hello/auth"})
                return

    async def _established(self, sess: PhoneSession) -> None:
        d = self.daemon
        old = d.sessions.get(sess.device_id)
        if old is not None and old is not sess:
            old.conn.close()  # una sola sesión por móvil: gana la más reciente
        sess.authed = True
        d.sessions[sess.device_id] = sess
        d.store.touch(sess.device_id, sess.address)
        dev = d.store.devices[sess.device_id]
        log.info("móvil conectado: %s (%s) desde %s", dev.get("name"), sess.device_id, sess.address)
        static = await d.telemetry.static_info()
        await sess.conn.send({"type": "welcome", "server": {**d.server_info(), **static},
                              "unlock_enabled": bool(dev.get("unlock_key")),
                              "capabilities": list(d.capabilities),
                              "permissions": d.permissions(sess.device_id)})
        await d.emit("on_connected", sess)
        await d.broadcast_status()

    async def _dispatch(self, sess: PhoneSession, msg: dict) -> None:
        t = msg["type"]
        handler = self.daemon.phone_handlers.get(t)
        if handler is None:
            await sess.conn.send({"type": "error", "code": "unknown_type", "message": t})
        else:
            await handler(sess, msg)
