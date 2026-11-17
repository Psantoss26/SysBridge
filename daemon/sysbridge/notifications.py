"""Notificaciones del móvil en el PC, y sus acciones y descartes de vuelta al móvil."""

from collections import OrderedDict

from .feature import Feature

NOTIF_MAX = 50  # notificaciones recordadas por móvil (para la extensión que se reinicia)
NOTIF_MAX_ICON = 64 * 1024  # PNG en base64
NOTIF_MAX_ACTIONS = 5
NOTIF_FIELDS = {"key": 256, "app": 256, "app_name": 100, "title": 300, "text": 4000, "category": 32}


def clean_notification(msg: dict) -> dict | None:
    """Deja solo los campos conocidos y con tamaño razonable; None si no vale."""
    out = {}
    for k, limit in NOTIF_FIELDS.items():
        v = msg.get(k)
        if v is None:
            continue
        if not isinstance(v, str):
            return None
        out[k] = v[:limit]
    if not out.get("key") or not out.get("app"):
        return None
    t = msg.get("time")
    if isinstance(t, (int, float)) and not isinstance(t, bool):
        out["time"] = t
    icon = msg.get("icon")
    if isinstance(icon, str) and 0 < len(icon) <= NOTIF_MAX_ICON:
        out["icon"] = icon
    actions = []
    for a in msg.get("actions") or []:
        if not isinstance(a, dict) or len(actions) >= NOTIF_MAX_ACTIONS:
            continue
        idx, title = a.get("index"), a.get("title")
        if isinstance(idx, int) and not isinstance(idx, bool) and 0 <= idx < 32 \
                and isinstance(title, str) and title.strip():
            actions.append({"index": idx, "title": title[:60], "reply": a.get("reply") is True})
    out["actions"] = actions
    out["silent"] = msg.get("silent") is True
    out["ongoing"] = msg.get("ongoing") is True
    return out


class Notifications(Feature):
    phone_handlers = {
        "notification": "phone_notification",
        "notification_removed": "phone_removed",
        "notifications_reset": "phone_reset",
    }
    agent_handlers = {"notification_action": "agent_to_phone", "notification_dismiss": "agent_to_phone"}
    capabilities = ("notifications",)
    phone_capabilities = ("notifications",)

    def __init__(self, daemon):
        super().__init__(daemon)
        # Por móvil: notificaciones activas (key → mensaje), en orden de llegada.
        self.cache: dict[str, OrderedDict] = {}

    async def on_disconnected(self, sess) -> None:
        await self.clear(sess.device_id)

    async def on_permission(self, device_id: str, permission: str, allowed: bool) -> None:
        if permission == "notifications" and not allowed:
            await self.clear(device_id)

    async def on_forget(self, device_id: str) -> None:
        await self.clear(device_id)

    async def on_agent_hello(self, agent) -> None:
        """La extensión recién conectada recibe las notificaciones activas sin que vuelvan a sonar."""
        if agent.role != "extension":
            return
        for dev_id, cache in self.cache.items():
            name = self.daemon.device_name(dev_id)
            for n in cache.values():
                await agent.conn.send({"type": "notification", "device_id": dev_id, "device": name,
                                       **n, "silent": True})

    async def phone_notification(self, sess, msg: dict) -> None:
        d = self.daemon
        if not d.permissions(sess.device_id).get("notifications"):
            return
        n = clean_notification(msg)
        if n is None:
            return
        cache = self.cache.setdefault(sess.device_id, OrderedDict())
        cache.pop(n["key"], None)
        cache[n["key"]] = n
        while len(cache) > NOTIF_MAX:
            cache.popitem(last=False)
        await d.broadcast_agents({"type": "notification", "device_id": sess.device_id,
                                  "device": d.device_name(sess.device_id), **n}, role="extension")

    async def phone_removed(self, sess, msg: dict) -> None:
        key = msg.get("key")
        cache = self.cache.get(sess.device_id)
        if not isinstance(key, str) or not cache or cache.pop(key, None) is None:
            return
        await self.daemon.broadcast_agents({"type": "notification_removed", "device_id": sess.device_id,
                                            "key": key}, role="extension")

    async def phone_reset(self, sess, msg: dict) -> None:
        # El móvil vuelve a mandar todas (p. ej. al reconectar).
        await self.clear(sess.device_id)

    async def clear(self, device_id: str) -> None:
        if self.cache.pop(device_id, None):
            await self.daemon.broadcast_agents({"type": "notifications_clear", "device_id": device_id},
                                               role="extension")

    async def agent_to_phone(self, agent, msg: dict) -> None:
        """Acción, respuesta o descarte de una notificación desde el PC."""
        t, dev_id, key = msg["type"], msg.get("device_id"), msg.get("key")
        sess = self.daemon.sessions.get(dev_id) if isinstance(dev_id, str) else None
        cache = self.cache.get(dev_id) if isinstance(dev_id, str) else None
        error = None
        if sess is None:
            error = "not_connected"
        elif not isinstance(key, str) or not cache or key not in cache:
            error = "unknown_notification"
        out = {"type": t, "key": key}
        if error is None and t == "notification_action":
            idx, reply = msg.get("action"), msg.get("reply")
            action = next((a for a in cache[key]["actions"] if a["index"] == idx), None)
            if action is None:
                error = "bad_args"
            elif action["reply"]:
                if not isinstance(reply, str) or not reply.strip() or len(reply) > 4000:
                    error = "bad_args"
                else:
                    out["reply"] = reply
            out["action"] = idx
        if error is None and not await sess.conn.send(out):
            error = "not_connected"
        await agent.conn.send({"type": "notification_result", "ok": error is None, "key": key,
                               **({"error": error} if error else {})})
