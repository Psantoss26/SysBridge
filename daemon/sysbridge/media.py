"""Qué suena en el PC (MPRIS), para los móviles suscritos a «media». Lo lee la extensión."""

from .feature import Feature

MAX_ART = 131_072  # base64 de una carátula JPEG de ~96 KiB
TEXT_FIELDS = {"player": 100, "title": 300, "artist": 300, "album": 300}
NUM_FIELDS = ("length", "position")
BOOL_FIELDS = ("playing", "can_seek", "can_next", "can_prev")


def clean_media_state(msg: dict) -> dict:
    players = []
    for p in msg.get("players") or []:
        if isinstance(p, dict) and isinstance(p.get("id"), str) and len(players) < 10:
            players.append({"id": p["id"][:100], "name": str(p.get("name") or p["id"])[:100]})
    active = None
    a = msg.get("active")
    if isinstance(a, dict):
        active = {k: a[k][:n] for k, n in TEXT_FIELDS.items() if isinstance(a.get(k), str)}
        for k in NUM_FIELDS:
            v = a.get(k)
            if isinstance(v, (int, float)) and not isinstance(v, bool) and v >= 0:
                active[k] = int(v)
        for k in BOOL_FIELDS:
            active[k] = a.get(k) is True
        art = a.get("art")
        if isinstance(art, str) and 0 < len(art) <= MAX_ART:
            active["art"] = art
    return {"type": "media_state", "players": players, "active": active}


class Media(Feature):
    agent_handlers = {"media_state": "agent_state"}
    capabilities = ("media_state",)

    def __init__(self, daemon):
        super().__init__(daemon)
        self.state: dict | None = None
        self.watching = False

    def _listeners(self):
        d = self.daemon
        return [s for s in d.sessions.values()
                if "media" in s.subscriptions and d.permissions(s.device_id).get("media")]

    async def _sync_watch(self) -> None:
        wanted = bool(self._listeners())
        if wanted != self.watching:
            self.watching = wanted
            ext = self.daemon.extension()
            if ext is not None:
                await ext.conn.send({"type": "media_watch", "on": wanted})
        if not wanted:
            self.state = None  # lo próximo que llegue será fresco

    async def on_subscriptions(self, sess) -> None:
        await self._sync_watch()
        if "media" in sess.subscriptions and self.state is not None \
                and self.daemon.permissions(sess.device_id).get("media"):
            await sess.conn.send(self.state)

    async def on_disconnected(self, sess) -> None:
        await self._sync_watch()

    async def on_permission(self, device_id: str, permission: str, allowed: bool) -> None:
        if permission == "media":
            await self._sync_watch()

    async def on_agent_hello(self, agent) -> None:
        if agent.role == "extension" and self.watching:
            await agent.conn.send({"type": "media_watch", "on": True})

    async def agent_state(self, agent, msg: dict) -> None:
        if agent.role != "extension":
            return
        self.state = clean_media_state(msg)
        for s in self._listeners():
            await s.conn.send(self.state)
