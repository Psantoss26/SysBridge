"""Portapapeles automático del PC al móvil (lo que se copia en el PC aparece en el móvil).

Del móvil al PC sigue siendo la orden `clipboard_set`: Android no deja leer el portapapeles en
segundo plano, así que lo manda la persona (mosaico, Compartir).
"""

from .feature import Feature

MAX_TEXT = 100_000


class Clipboard(Feature):
    agent_handlers = {"clipboard": "agent_clipboard"}
    capabilities = ("clipboard_sync",)
    phone_capabilities = ("clipboard",)

    async def agent_clipboard(self, agent, msg: dict) -> None:
        if agent.role != "extension":
            return
        text = msg.get("text")
        if not isinstance(text, str) or not 0 < len(text) <= MAX_TEXT:
            return
        d = self.daemon
        for s in list(d.sessions.values()):
            if "clipboard" in s.capabilities and d.permissions(s.device_id).get("clipboard_sync"):
                await s.conn.send({"type": "clipboard", "text": text})
