"""Desbloqueo del PC con la huella del móvil, pedido por el ayudante de PAM."""

import asyncio
import logging
import secrets
import time
from dataclasses import dataclass, field

from . import crypto
from .connection import Connection, peer_uid
from .feature import Feature
from .protocol import ProtocolError, read_message

log = logging.getLogger("sysbridged")

UNLOCK_MAX_TIMEOUT = 60


@dataclass(eq=False)
class UnlockRequest:
    id: str
    nonce: str
    user: str
    service: str
    future: asyncio.Future
    deadline: float
    devices: set = field(default_factory=set)


class Unlock(Feature):
    phone_handlers = {"unlock_response": "phone_response"}
    capabilities = ("unlock",)

    def __init__(self, daemon):
        super().__init__(daemon)
        self.requests: dict[str, UnlockRequest] = {}

    def _msg(self, req: UnlockRequest) -> dict:
        return {"type": "unlock_request", "id": req.id, "nonce": req.nonce, "user": req.user,
                "service": req.service, "host": self.daemon.hostname,
                "expires_in": max(1, round(req.deadline - time.time()))}

    def _can_unlock(self, device_id: str) -> bool:
        return bool(self.daemon.store.devices.get(device_id, {}).get("unlock_key"))

    async def on_connected(self, sess) -> None:
        # Si hay un desbloqueo esperando (p. ej. el móvil acaba de reconectar), se le envía.
        if not self._can_unlock(sess.device_id):
            return
        for req in list(self.requests.values()):
            req.devices.add(sess.device_id)
            await sess.conn.send(self._msg(req))

    async def on_disconnected(self, sess) -> None:
        for req in self.requests.values():
            req.devices.discard(sess.device_id)

    async def request(self, user: str, service: str, timeout: float, on_pending=None) -> str:
        d = self.daemon
        if user != d.owner:
            return "user_mismatch"
        capable = [s for s in d.sessions.values() if s.authed and self._can_unlock(s.device_id)]
        if not capable:
            return "unavailable"
        req = UnlockRequest(id=secrets.token_hex(8), nonce=crypto.nonce(), user=user, service=service,
                            future=asyncio.get_running_loop().create_future(),
                            deadline=time.time() + timeout)
        self.requests[req.id] = req
        names = []
        try:
            msg = self._msg(req)
            for s in capable:
                if await s.conn.send(msg):
                    req.devices.add(s.device_id)
                    names.append(d.device_name(s.device_id))
            if not req.devices:
                return "unavailable"
            if on_pending:
                await on_pending(names)
            await d.broadcast_agents({"type": "unlock", "state": "pending"})
            log.info("desbloqueo pedido para %s (%s), esperando al móvil", user, service)
            try:
                ok, device = await asyncio.wait_for(asyncio.shield(req.future), timeout)
            except asyncio.TimeoutError:
                await d.broadcast_agents({"type": "unlock", "state": "timeout"})
                return "timeout"
            state = "approved" if ok else "denied"
            log.info("desbloqueo %s desde %s", "aprobado" if ok else "rechazado", device)
            await d.broadcast_agents({"type": "unlock", "state": state, "device": device})
            return state
        finally:
            self.requests.pop(req.id, None)
            for dev_id in req.devices:
                s = d.sessions.get(dev_id)
                if s:
                    await s.conn.send({"type": "unlock_cancel", "id": req.id})

    async def phone_response(self, sess, msg: dict) -> None:
        d = self.daemon
        req = self.requests.get(msg.get("id"))
        if req is None or req.future.done() or sess.device_id not in req.devices:
            return
        dev = d.store.devices.get(sess.device_id, {})
        name = dev.get("name")
        if msg.get("denied"):
            req.future.set_result((False, name))
            return
        unlock_key = dev.get("unlock_key")
        message = crypto.unlock_message(d.store.server_id, sess.device_id, req.id, req.nonce, req.user)
        if unlock_key and crypto.verify(unlock_key, message, msg.get("signature")):
            req.future.set_result((True, name))
        else:
            log.warning("firma de desbloqueo no válida desde %s", sess.device_id)
            req.future.set_result((False, name))

    async def handle_pam(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        """Una conexión de pam.sock: una petición, su respuesta, y se cierra."""
        conn = Connection(writer)
        try:
            if peer_uid(writer) not in self.daemon.pam_uids:
                await conn.send({"type": "result", "ok": False, "reason": "forbidden"})
                return
            msg = await read_message(reader, 5)
            if not msg or msg["type"] != "unlock" or not isinstance(msg.get("user"), str):
                await conn.send({"type": "result", "ok": False, "reason": "bad_request"})
                return
            timeout = min(max(float(msg.get("timeout") or 20), 3), UNLOCK_MAX_TIMEOUT)

            async def pending(names):
                await conn.send({"type": "pending", "devices": names})

            work = asyncio.create_task(self.request(
                msg["user"], str(msg.get("service") or "?")[:32], timeout, pending))
            # Si el ayudante de PAM se cierra (el usuario escribió la contraseña), se cancela.
            hangup = asyncio.create_task(reader.read(1))
            done, _ = await asyncio.wait({work, hangup}, return_when=asyncio.FIRST_COMPLETED)
            if work not in done:
                work.cancel()
                try:
                    await work
                except asyncio.CancelledError:
                    pass
                await self.daemon.broadcast_agents({"type": "unlock", "state": "cancelled"})
                return
            hangup.cancel()
            reason = work.result()
            await conn.send({"type": "result", "ok": reason == "approved", "reason": reason})
        except (ProtocolError, asyncio.TimeoutError, ValueError):
            await conn.send({"type": "result", "ok": False, "reason": "bad_request"})
        finally:
            conn.close()
