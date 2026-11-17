"""Peticiones del PC al móvil con respuesta (SMS, contactos…) y eventos del móvil para los agentes.

Un agente (el panel, la CLI) pide con `phone_request`; el daemon comprueba el permiso del PC y la
capacidad del móvil, se lo pasa como `rpc` con un id propio y devuelve el `rpc_result` como
`phone_response`. El móvil aplica además sus propios interruptores.
"""

import asyncio
import secrets

from .feature import Feature

TIMEOUT = 15.0
# método → (permiso del PC, capacidad que debe declarar el móvil)
METHODS = {
    "sms_threads": ("sms", "sms"),
    "sms_messages": ("sms", "sms"),
    "sms_send": ("sms", "sms"),
    "contacts_search": ("contacts", "contacts"),
    "fs_list": ("phone_files", "fs"),
    "fs_thumb": ("phone_files", "fs"),
    "fs_get": ("phone_files", "fs"),
    "fs_rename": ("phone_files", "fs"),
    "fs_delete": ("phone_files", "fs"),
    "gallery_recent": ("gallery", "gallery"),
    "gallery_get": ("gallery", "gallery"),
}
# evento → permiso del PC para reenviarlo a los agentes
EVENTS = {"sms_received": "sms"}
ERRORS = ("disabled", "no_permission", "bad_args", "failed", "not_found", "unsupported", "exists", "not_empty", "busy")


def clean_params(method: str, params) -> dict | None:
    p = params if isinstance(params, dict) else {}

    def num(key, lo, hi, default=None):
        v = p.get(key, default)
        if v is None:
            return None
        if isinstance(v, bool) or not isinstance(v, int) or not lo <= v <= hi:
            raise ValueError(key)
        return v

    try:
        if method == "sms_threads":
            return {"limit": num("limit", 1, 100, 50)}
        if method == "sms_messages":
            out = {"thread_id": num("thread_id", 0, 2**62), "limit": num("limit", 1, 200, 50)}
            if out["thread_id"] is None:
                return None
            before = num("before", 0, 2**62)
            if before is not None:
                out["before"] = before
            return out
        if method == "sms_send":
            address, body = p.get("address"), p.get("body")
            if not isinstance(address, str) or not 1 <= len(address.strip()) <= 64:
                return None
            if not isinstance(body, str) or not 1 <= len(body) <= 2000:
                return None
            return {"address": address.strip(), "body": body}
        if method in ("fs_list", "fs_thumb", "fs_get", "fs_rename", "fs_delete"):
            path = p.get("path", "")
            # Rutas relativas a la raíz del almacenamiento; el móvil las vuelve a comprobar.
            if not isinstance(path, str) or len(path) > 1024 or "\x00" in path:
                return None
            parts = [x for x in path.split("/") if x not in ("", ".")]
            if ".." in parts or (method != "fs_list" and not parts):
                return None
            out = {"path": "/".join(parts)}
            if method == "fs_rename":
                name = p.get("name")
                if not isinstance(name, str) or not 0 < len(name) <= 200 or "/" in name or name in (".", "..") \
                        or "\x00" in name:
                    return None
                out["name"] = name
            return out
        if method == "gallery_recent":
            out = {"limit": num("limit", 1, 60, 30)}
            before = num("before", 0, 2**62)
            if before is not None:
                out["before"] = before
            return out
        if method == "gallery_get":
            gid = num("id", 0, 2**62)
            return {"id": gid} if gid is not None else None
        if method == "contacts_search":
            q = p.get("query")
            if not isinstance(q, str) or not 1 <= len(q.strip()) <= 60:
                return None
            return {"query": q.strip()}
    except ValueError:
        return None
    return None


class Rpc(Feature):
    agent_handlers = {"phone_request": "agent_request"}
    phone_handlers = {"rpc_result": "phone_result", "phone_event": "phone_event"}
    capabilities = ("rpc",)
    phone_capabilities = ("sms", "contacts", "fs", "gallery")

    def __init__(self, daemon):
        super().__init__(daemon)
        self.pending: dict[str, tuple[str, asyncio.Future]] = {}  # id → (device_id, futuro)
        self.tasks: set[asyncio.Task] = set()

    async def on_disconnected(self, sess) -> None:
        for dev, fut in self.pending.values():
            if dev == sess.device_id and not fut.done():
                fut.set_result({"ok": False, "error": "not_connected"})

    async def close(self) -> None:
        for task in list(self.tasks):
            task.cancel()

    def _pick(self, device_id, capability):
        sessions = self.daemon.sessions
        if device_id is not None:
            sess = sessions.get(device_id) if isinstance(device_id, str) else None
            return (sess, None) if sess else (None, "not_connected")
        capable = [s for s in sessions.values() if capability in s.capabilities]
        if len(capable) > 1:
            return None, "ambiguous"
        if capable:
            return capable[0], None
        return (None, "unsupported") if sessions else (None, "not_connected")

    async def agent_request(self, agent, msg: dict) -> None:
        # Cada petición en su tarea: el socket del agente sigue atendiendo mientras el móvil contesta.
        task = asyncio.create_task(self._request(agent, msg))
        self.tasks.add(task)
        task.add_done_callback(self.tasks.discard)

    async def _request(self, agent, msg: dict) -> None:
        rid = msg.get("rid")
        reply = {"type": "phone_response", "rid": rid if isinstance(rid, str) else None}
        method = msg.get("method")
        out = await self._call(method, msg.get("params"), msg.get("device_id"))
        await agent.conn.send({**reply, **out})

    async def _call(self, method, params, device_id) -> dict:
        if method not in METHODS:
            return {"ok": False, "error": "bad_args"}
        permission, capability = METHODS[method]
        clean = clean_params(method, params)
        if clean is None:
            return {"ok": False, "error": "bad_args"}
        sess, error = self._pick(device_id, capability)
        if error:
            return {"ok": False, "error": error}
        if capability not in sess.capabilities:
            return {"ok": False, "error": "unsupported"}
        if not self.daemon.permissions(sess.device_id).get(permission):
            return {"ok": False, "error": "forbidden"}
        rid = secrets.token_hex(8)
        fut = asyncio.get_running_loop().create_future()
        self.pending[rid] = (sess.device_id, fut)
        try:
            if not await sess.conn.send({"type": "rpc", "id": rid, "method": method, "params": clean}):
                return {"ok": False, "error": "not_connected"}
            return await asyncio.wait_for(fut, TIMEOUT)
        except asyncio.TimeoutError:
            return {"ok": False, "error": "timeout"}
        finally:
            self.pending.pop(rid, None)

    async def phone_result(self, sess, msg: dict) -> None:
        entry = self.pending.get(msg.get("id"))
        if entry is None or entry[0] != sess.device_id or entry[1].done():
            return
        if msg.get("ok") is True:
            data = msg.get("data")
            entry[1].set_result({"ok": True, "data": data if isinstance(data, dict) else {}})
        else:
            error = msg.get("error")
            entry[1].set_result({"ok": False, "error": error if error in ERRORS else "failed"})

    async def phone_event(self, sess, msg: dict) -> None:
        event = msg.get("event")
        permission = EVENTS.get(event)
        data = msg.get("data")
        if permission is None or not isinstance(data, dict):
            return
        if not self.daemon.permissions(sess.device_id).get(permission):
            return
        await self.daemon.broadcast_agents({"type": "phone_event", "device_id": sess.device_id,
                                            "device": self.daemon.device_name(sess.device_id),
                                            "event": event, "data": data})
