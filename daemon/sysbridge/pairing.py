"""Emparejado: el código QR de un solo uso y el alta del móvil."""

import base64
import logging
import secrets
import shutil
import subprocess
import time
import urllib.parse

from . import crypto
from .feature import Feature
from .metrics import local_addresses

log = logging.getLogger("sysbridged")

PAIRING_TTL = 300


def make_qr_png(text: str) -> bytes | None:
    exe = shutil.which("qrencode")
    if exe:
        try:
            return subprocess.run([exe, "-t", "PNG", "-o", "-", "-s", "8", "-m", "2", "-l", "M", text],
                                  capture_output=True, timeout=5, check=True).stdout
        except (OSError, subprocess.SubprocessError):
            pass
    try:
        import io

        import qrcode  # opcional
        buf = io.BytesIO()
        qrcode.make(text, box_size=8, border=2).save(buf, format="PNG")
        return buf.getvalue()
    except Exception:  # noqa: BLE001 - módulo opcional
        return None


class Pairing(Feature):
    agent_handlers = {"pair_start": "agent_start", "pair_cancel": "agent_cancel"}

    def __init__(self, daemon):
        super().__init__(daemon)
        self.current: dict | None = None  # {token, expires_at, uri}

    def status(self) -> dict | None:
        if self.current and self.current["expires_at"] > time.time():
            return {"expires_at": self.current["expires_at"]}
        return None

    def start(self) -> dict:
        d = self.daemon
        token = secrets.token_urlsafe(18)
        expires = time.time() + PAIRING_TTL
        query = urllib.parse.urlencode({
            "v": 1, "id": d.store.server_id, "n": d.hostname, "u": d.owner,
            "p": d.port, "fp": d.fingerprint, "t": token,
            "h": ",".join(local_addresses()),
        }, safe=",")
        uri = f"sysbridge://pair?{query}"
        self.current = {"token": token, "expires_at": expires, "uri": uri}
        png = make_qr_png(uri)
        return {"type": "pairing", "uri": uri, "expires_at": expires,
                "qr_png": base64.b64encode(png).decode() if png else None}

    async def pair(self, sess, msg: dict) -> bool:
        """Mensaje `pair` en una conexión sin autenticar. False si hay que cerrarla."""
        d = self.daemon
        ip = sess.address
        p = self.current
        token = msg.get("token")
        if not p or not isinstance(token, str) or not secrets.compare_digest(token, p["token"]):
            d.failures.fail(ip)
            await sess.conn.send({"type": "error", "code": "bad_token", "message": "Código de emparejado no válido"})
            return False
        if p["expires_at"] < time.time():
            self.current = None
            await sess.conn.send({"type": "error", "code": "expired", "message": "El código ha caducado"})
            return False
        device = msg.get("device") or {}
        dev_id = device.get("id")
        identity_key, unlock_key = msg.get("identity_key"), msg.get("unlock_key")
        try:
            if not isinstance(dev_id, str) or not 8 <= len(dev_id) <= 64:
                raise ValueError("id de dispositivo no válido")
            crypto.load_public_key(identity_key)
            if unlock_key is not None:
                crypto.load_public_key(unlock_key)
        except (ValueError, TypeError) as e:
            await sess.conn.send({"type": "error", "code": "bad_key", "message": str(e)})
            return False
        self.current = None  # un solo uso
        info = {
            "name": str(device.get("name") or "Móvil")[:64],
            "model": str(device.get("model") or "")[:64],
            "os": str(device.get("os") or "")[:64],
            "identity_key": identity_key,
            "unlock_key": unlock_key,
            "last_address": ip,
        }
        d.store.add_device(dev_id, info)
        log.info("móvil emparejado: %s (%s) desde %s", info["name"], dev_id, ip)
        await sess.conn.send({"type": "pair_ok", "server_id": d.store.server_id,
                              "name": d.hostname, "user": d.owner})
        await d.broadcast_agents({"type": "paired", "device": {"id": dev_id, "name": info["name"]}})
        await d.broadcast_status()
        return True

    async def agent_start(self, agent, msg: dict) -> None:
        await agent.conn.send(self.start())
        await self.daemon.broadcast_status()

    async def agent_cancel(self, agent, msg: dict) -> None:
        self.current = None
        await self.daemon.broadcast_status()
