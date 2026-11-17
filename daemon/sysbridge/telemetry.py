"""Métricas del PC para el móvil, y lo que la extensión cuenta de la sesión (app activa, bloqueo)."""

import asyncio
import logging
import time

from .feature import Feature
from .metrics import MetricsCollector

log = logging.getLogger("sysbridged")

METRICS_INTERVAL = 2.0
TOPICS = ("metrics", "media")


class Telemetry(Feature):
    phone_handlers = {"subscribe": "phone_subscribe", "unsubscribe": "phone_unsubscribe"}
    agent_handlers = {"activity": "agent_activity", "session": "agent_session"}
    capabilities = ("metrics",)

    def __init__(self, daemon):
        super().__init__(daemon)
        self.collector: MetricsCollector | None = None
        self.activity: dict = {}
        self.locked: bool | None = None
        self._task: asyncio.Task | None = None

    async def static_info(self) -> dict:
        """Datos fijos del equipo (CPU, sistema…) para el welcome."""
        if self.collector is None:
            self.collector = await asyncio.to_thread(MetricsCollector)
        return self.collector.static

    async def on_disconnected(self, sess) -> None:
        self._update_task()

    async def on_agent_gone(self, agent) -> None:
        if agent.role == "extension":
            self.locked = None
            self.activity = {}

    async def close(self) -> None:
        if self._task:
            self._task.cancel()

    async def phone_subscribe(self, sess, msg: dict) -> None:
        sess.subscriptions |= {x for x in msg.get("topics", []) if x in TOPICS}
        self._update_task()
        await self.daemon.emit("on_subscriptions", sess)

    async def phone_unsubscribe(self, sess, msg: dict) -> None:
        sess.subscriptions -= set(msg.get("topics", []))
        self._update_task()
        await self.daemon.emit("on_subscriptions", sess)

    async def agent_activity(self, agent, msg: dict) -> None:
        self.activity = {k: str(msg.get(k) or "")[:200] for k in ("app", "app_id", "title")}
        self.activity["since"] = time.time()

    async def agent_session(self, agent, msg: dict) -> None:
        self.locked = bool(msg.get("locked"))

    def _update_task(self) -> None:
        wanted = any("metrics" in s.subscriptions for s in self.daemon.sessions.values())
        running = self._task is not None and not self._task.done()
        if wanted and not running:
            self._task = asyncio.create_task(self._loop())
        elif not wanted and running:
            self._task.cancel()

    async def _loop(self) -> None:
        await self.static_info()
        while True:
            started = time.monotonic()
            try:
                data = await asyncio.to_thread(self.collector.sample)
            except Exception:  # noqa: BLE001
                log.exception("no se pudieron leer las métricas")
                data = {}
            data["session"] = {"locked": self.locked, "activity": self.activity,
                               "extension": self.daemon.extension() is not None}
            msg = {"type": "metrics", **data}
            for s in list(self.daemon.sessions.values()):
                if "metrics" in s.subscriptions:
                    await s.conn.send(msg)
            await asyncio.sleep(max(0.2, METRICS_INTERVAL - (time.monotonic() - started)))
