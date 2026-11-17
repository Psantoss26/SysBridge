"""Del PC al móvil: enlaces y texto («share») y hacer sonar el móvil («ring»)."""

import secrets
import urllib.parse

from .feature import Feature

SHARE_MAX_TEXT = 100_000
SHARE_MAX_URL = 4096


class Share(Feature):
    agent_handlers = {"share": "agent_share", "ring": "agent_ring"}
    capabilities = ("ring", "share")
    phone_capabilities = ("ring", "share")

    async def share(self, kind: str, content, device_id: str | None = None) -> str | None:
        """Envía un enlace o un texto al móvil. Devuelve None si llegó a alguno, o el error."""
        if kind == "url":
            if not isinstance(content, str) or len(content) > SHARE_MAX_URL \
                    or urllib.parse.urlparse(content).scheme not in ("http", "https"):
                return "bad_args"
        elif kind == "text":
            if not isinstance(content, str) or not content or len(content) > SHARE_MAX_TEXT:
                return "bad_args"
        else:
            return "bad_args"
        targets = [s for dev_id, s in self.daemon.sessions.items() if device_id in (None, dev_id)]
        if not targets:
            return "not_connected"
        capable = [s for s in targets if "share" in s.capabilities]
        if not capable:
            return "unsupported"
        msg = {"type": "share", "id": secrets.token_hex(6), "kind": kind, "content": content,
               "from": self.daemon.hostname}
        sent = [s for s in capable if await s.conn.send(msg)]
        return None if sent else "not_connected"

    async def agent_share(self, agent, msg: dict) -> None:
        device_id = msg.get("device_id")
        error = await self.share(msg.get("kind"), msg.get("content"),
                                 device_id if isinstance(device_id, str) else None)
        await agent.conn.send({"type": "share_result", "ok": error is None,
                               **({"error": error} if error else {})})

    async def agent_ring(self, agent, msg: dict) -> None:
        target = msg.get("device_id")
        sent = 0
        for dev_id, s in list(self.daemon.sessions.items()):
            if target in (None, dev_id) and await s.conn.send({"type": "ring"}):
                sent += 1
        await agent.conn.send({"type": "ring_result", "ok": sent > 0})
