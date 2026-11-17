"""Órdenes del móvil que ejecuta la extensión en la sesión del usuario, sin repetir efectos."""

import asyncio
import secrets
import time
from collections import OrderedDict

from .feature import Feature
from .permissions import ACTION_PERMISSION, COMMAND_ACTIONS

COMMAND_TIMEOUT = 10
DEDUP_SIZE = 64  # órdenes recordadas por móvil para no repetir efectos
DEDUP_TTL = 300


class Commands(Feature):
    phone_handlers = {"command": "phone_command"}
    agent_handlers = {"command_result": "agent_result"}
    capabilities = ("commands", "dedup")

    def __init__(self, daemon):
        super().__init__(daemon)
        self.pending: dict[str, asyncio.Future] = {}
        # Por móvil: id de orden → (cuándo, resultado o None si está en curso).
        self.recent: dict[str, OrderedDict] = {}
        self.tasks: set[asyncio.Task] = set()

    async def on_forget(self, device_id: str) -> None:
        self.recent.pop(device_id, None)

    async def close(self) -> None:
        for task in list(self.tasks):
            task.cancel()

    async def phone_command(self, sess, msg: dict) -> None:
        # No se espera aquí: el bucle de la sesión sigue leyendo (pings, otras órdenes).
        task = asyncio.create_task(self.run(sess, msg))
        self.tasks.add(task)
        task.add_done_callback(self.tasks.discard)

    async def agent_result(self, agent, msg: dict) -> None:
        fut = self.pending.get(msg.get("id"))
        if fut and not fut.done():
            fut.set_result(msg)

    def _recent(self, device_id: str) -> OrderedDict:
        recent = self.recent.setdefault(device_id, OrderedDict())
        now = time.monotonic()
        while recent and (len(recent) > DEDUP_SIZE or now - next(iter(recent.values()))[0] > DEDUP_TTL):
            recent.popitem(last=False)
        return recent

    async def run(self, sess, msg: dict) -> None:
        dev_id = sess.device_id
        has_id = isinstance(msg.get("id"), str) and 0 < len(msg["id"]) <= 64
        cid = msg["id"] if has_id else secrets.token_hex(6)
        recent = self._recent(dev_id)
        if has_id and cid in recent:
            # Repetida (p. ej. reenviada tras reconectar): no se ejecuta otra vez.
            done = recent[cid][1]
            if done is not None:
                await sess.conn.send(done)
            return  # si sigue en curso, la respuesta llegará a la sesión vigente
        recent[cid] = (time.monotonic(), None)
        out = await self.execute(sess, cid, msg)
        if cid in recent:
            recent[cid] = (recent[cid][0], out)
        # Si el móvil reconectó mientras tanto, la respuesta va a la sesión nueva.
        target = self.daemon.sessions.get(dev_id) or sess
        await target.conn.send(out)

    async def execute(self, sess, cid: str, msg: dict) -> dict:
        d = self.daemon
        action = msg.get("action")
        reply = {"type": "command_result", "id": cid}
        if action not in COMMAND_ACTIONS:
            return {**reply, "ok": False, "error": "unknown_action"}
        if not d.permissions(sess.device_id)[ACTION_PERMISSION[action]]:
            return {**reply, "ok": False, "error": "forbidden"}
        extension = d.extension()
        if extension is None:
            return {**reply, "ok": False, "error": "no_session"}
        internal = secrets.token_hex(8)
        fut = asyncio.get_running_loop().create_future()
        self.pending[internal] = fut
        dev = d.store.devices.get(sess.device_id, {})
        try:
            # La extensión descarta la orden si le llega pasada su vigencia (resultado incierto).
            await extension.conn.send({"type": "command", "id": internal, "action": action,
                                       "args": msg.get("args") or {}, "device": dev.get("name"),
                                       "expires_at": time.time() + COMMAND_TIMEOUT})
            result = await asyncio.wait_for(fut, COMMAND_TIMEOUT)
            out = {**reply, "ok": bool(result.get("ok"))}
            for k in ("error", "data"):
                if k in result:
                    out[k] = result[k]
            return out
        except asyncio.TimeoutError:
            return {**reply, "ok": False, "error": "timeout"}
        finally:
            self.pending.pop(internal, None)
