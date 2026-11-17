"""Macros: órdenes fijas que el dueño define en el PC y el móvil lanza por su id.

La extensión lee ~/.config/sysbridge/macros.json, las ejecuta (sin shell) y manda aquí la lista sin
los `argv`: lo que se ejecuta no sale del PC.
"""

import re

from .feature import Feature

ID_RE = re.compile(r"^[a-z0-9_-]{1,40}$")
MAX_MACROS = 50


def clean_macros(items) -> list[dict]:
    out, seen = [], set()
    for m in items if isinstance(items, list) else []:
        if not isinstance(m, dict) or len(out) >= MAX_MACROS:
            continue
        mid, name = m.get("id"), m.get("name")
        if not isinstance(mid, str) or not ID_RE.match(mid) or mid in seen:
            continue
        if not isinstance(name, str) or not name.strip():
            continue
        seen.add(mid)
        icon = m.get("icon")
        out.append({"id": mid, "name": name.strip()[:60], "icon": icon[:40] if isinstance(icon, str) else "",
                    "confirm": m.get("confirm") is True})
    return out


class Macros(Feature):
    agent_handlers = {"macros": "agent_macros"}
    capabilities = ("macros",)

    def __init__(self, daemon):
        super().__init__(daemon)
        self.items: list[dict] = []

    def _msg(self, device_id: str) -> dict:
        allowed = self.daemon.permissions(device_id).get("macros")
        return {"type": "macros", "macros": self.items if allowed else []}

    async def _push(self) -> None:
        for s in list(self.daemon.sessions.values()):
            await s.conn.send(self._msg(s.device_id))

    async def on_connected(self, sess) -> None:
        await sess.conn.send(self._msg(sess.device_id))

    async def on_permission(self, device_id: str, permission: str, allowed: bool) -> None:
        sess = self.daemon.sessions.get(device_id)
        if permission == "macros" and sess is not None:
            await sess.conn.send(self._msg(device_id))

    async def agent_macros(self, agent, msg: dict) -> None:
        if agent.role != "extension":
            return
        items = clean_macros(msg.get("macros"))
        if items != self.items:
            self.items = items
            await self._push()

    async def on_agent_gone(self, agent) -> None:
        if agent.role == "extension" and self.daemon.extension() is None and self.items:
            self.items = []
            await self._push()
