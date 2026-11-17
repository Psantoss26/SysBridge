"""El móvil como ratón y teclado del PC: se valida aquí y lo ejecuta la extensión (Clutter)."""

import math
import re

from .feature import Feature

KEYS = {"Escape", "Tab", "Return", "BackSpace", "Delete", "Insert", "Home", "End", "Page_Up", "Page_Down",
        "Left", "Right", "Up", "Down", "space", "Print"} | {f"F{i}" for i in range(1, 13)}
MODS = ("ctrl", "alt", "shift", "super")
BUTTONS = ("left", "right", "middle")
STATES = ("down", "up", "click")
MAX_MOVE = 2000
MAX_SCROLL = 50
MAX_TEXT = 1000
_PRINTABLE = re.compile(r"^[^\x00-\x1f\x7f]$")


def _num(v, limit: float) -> float | None:
    if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v) or abs(v) > limit:
        return None
    return float(v)


def clean_pc_input(msg: dict) -> dict | None:
    """Solo lo que se sabe hacer, con campos y rangos conocidos; None si no vale."""
    kind = msg.get("kind")
    out = {"type": "pc_input", "kind": kind}
    if kind in ("move", "scroll"):
        limit = MAX_MOVE if kind == "move" else MAX_SCROLL
        dx, dy = _num(msg.get("dx", 0), limit), _num(msg.get("dy", 0), limit)
        if dx is None or dy is None or (dx == 0 and dy == 0):
            return None
        out.update(dx=dx, dy=dy)
    elif kind == "button":
        button, state = msg.get("button"), msg.get("state", "click")
        if button not in BUTTONS or state not in STATES:
            return None
        out.update(button=button, state=state)
    elif kind == "key":
        key = msg.get("key")
        mods = msg.get("mods") or []
        if not isinstance(key, str) or not (key in KEYS or _PRINTABLE.match(key)):
            return None
        if not isinstance(mods, list) or any(m not in MODS for m in mods):
            return None
        out.update(key=key, mods=sorted(set(mods), key=MODS.index))
    elif kind == "text":
        text = msg.get("text")
        if not isinstance(text, str) or not 0 < len(text) <= MAX_TEXT:
            return None
        out["text"] = text
    else:
        return None
    return out


class PcInput(Feature):
    phone_handlers = {"pc_input": "phone_input"}
    capabilities = ("pc_input",)

    def __init__(self, daemon):
        super().__init__(daemon)
        self.active: set[str] = set()  # móviles que han mandado algo desde el último release

    async def phone_input(self, sess, msg: dict) -> None:
        d = self.daemon
        if not d.permissions(sess.device_id).get("pc_input") or d.telemetry.locked:
            return  # sin permiso o con la sesión bloqueada no se escribe ni se mueve nada
        out = clean_pc_input(msg)
        ext = d.extension()
        if out is None or ext is None:
            return
        self.active.add(sess.device_id)
        await ext.conn.send(out)

    async def release(self, device_id: str) -> None:
        """Suelta teclas y botones que ese móvil pudiera tener pulsados."""
        if device_id in self.active:
            self.active.discard(device_id)
            ext = self.daemon.extension()
            if ext is not None:
                await ext.conn.send({"type": "pc_input", "kind": "release"})

    async def on_disconnected(self, sess) -> None:
        await self.release(sess.device_id)

    async def on_forget(self, device_id: str) -> None:
        await self.release(device_id)

    async def on_permission(self, device_id: str, permission: str, allowed: bool) -> None:
        if permission == "pc_input" and not allowed:
            await self.release(device_id)
