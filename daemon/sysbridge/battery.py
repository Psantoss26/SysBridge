"""Estado del móvil (batería, red) y avisos al cruzar los umbrales de carga."""

import logging

from .feature import Feature

log = logging.getLogger("sysbridged")

# campo → tipos admitidos (lo demás se descarta)
PHONE_STATE_FIELDS = {
    "battery": int, "charging": bool, "network": str, "wifi": str,
    "storage_free": int, "storage_total": int, "battery_temp": (int, float), "signal": int, "dnd": bool,
}


def clean_phone_state(msg: dict) -> dict:
    out = {}
    for k, types in PHONE_STATE_FIELDS.items():
        v = msg.get(k)
        if v is None or (isinstance(v, bool) and types is not bool) or not isinstance(v, types):
            continue
        out[k] = v[:64] if isinstance(v, str) else v
    return out


class PhoneStatus(Feature):
    phone_handlers = {"phone_state": "phone_state"}

    def __init__(self, daemon, battery_alerts: tuple[int, ...] = (80, 100), battery_low: int | None = 15):
        super().__init__(daemon)
        self.battery_alerts = tuple(sorted({int(x) for x in battery_alerts if 1 <= int(x) <= 100}))
        self.battery_low = battery_low
        # Por móvil: última batería vista y umbrales ya avisados en este ciclo de carga.
        self.seen: dict[str, dict] = {}

    async def on_forget(self, device_id: str) -> None:
        self.seen.pop(device_id, None)

    async def phone_state(self, sess, msg: dict) -> None:
        sess.phone_state = clean_phone_state(msg)
        await self.daemon.broadcast_status()
        await self.alerts(sess)

    async def alerts(self, sess) -> None:
        """Avisa al cruzar los umbrales de carga (una vez por ciclo de carga) y de batería baja."""
        b, charging = sess.phone_state.get("battery"), sess.phone_state.get("charging")
        if not isinstance(b, int) or isinstance(b, bool) or not isinstance(charging, bool):
            return
        seen = self.seen.setdefault(sess.device_id, {"battery": None, "alerted": set()})
        prev, alerted = seen["battery"], seen["alerted"]
        seen["battery"] = b
        alerts = []
        if charging:
            alerted.discard("low")
            for th in self.battery_alerts:
                if b >= th and th not in alerted:
                    alerted.add(th)
                    # Solo al cruzarlo: si ya estaba por encima al conectar, no se avisa.
                    if prev is not None and prev < th:
                        alerts.append(("battery_charged", th))
        else:
            alerted.difference_update(self.battery_alerts)  # desenchufado: nuevo ciclo de carga
            low = self.battery_low
            if low and b <= low and "low" not in alerted:
                alerted.add("low")
                if prev is not None and prev > low:
                    alerts.append(("battery_low", low))
        if not alerts:
            return
        kind, th = alerts[-1]  # si cruza varios a la vez, basta el más alto
        name = self.daemon.device_name(sess.device_id)
        log.info("alerta de batería %s (%d%%) de %s", kind, b, name)
        await self.daemon.broadcast_agents({"type": "phone_alert", "kind": kind, "battery": b, "threshold": th,
                                            "device_id": sess.device_id, "device": name})
