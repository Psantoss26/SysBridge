"""Punto de entrada: python3 -m sysbridge [opciones]."""

import argparse
import asyncio
import json
import logging
import os
import pwd
import signal
from pathlib import Path

from . import DEFAULT_PORT
from .server import Daemon


def main() -> None:
    ap = argparse.ArgumentParser(prog="sysbridged", description="Servicio de SysBridge (móvil ↔ PC)")
    ap.add_argument("--config", type=Path, default=Path("/etc/sysbridge/config.json"))
    ap.add_argument("--owner", help="usuario local dueño del móvil")
    ap.add_argument("--port", type=int)
    ap.add_argument("--bind", default="", help="dirección donde escuchar (por defecto, todas)")
    ap.add_argument("--state-dir", type=Path,
                    default=Path(os.environ.get("STATE_DIRECTORY", "/var/lib/sysbridge")))
    ap.add_argument("--runtime-dir", type=Path,
                    default=Path(os.environ.get("RUNTIME_DIRECTORY", "/run/sysbridge")))
    ap.add_argument("--dev", action="store_true",
                    help="pruebas: el socket de PAM acepta también al usuario actual")
    ap.add_argument("-v", "--verbose", action="store_true")
    args = ap.parse_args()

    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO,
                        format="%(levelname)s %(name)s: %(message)s")
    text = args.config.read_text() if args.config.exists() else ""
    cfg = json.loads(text) if text.strip() else {}  # /dev/null o vacío: sin configuración
    owner = args.owner or cfg.get("owner")
    if not owner:
        ap.error(f"falta el usuario dueño (--owner o \"owner\" en {args.config})")
    pwd.getpwnam(owner)  # falla pronto si no existe

    pam_uids = {0, os.getuid()} if args.dev else {0}
    daemon = Daemon(owner=owner, state_dir=args.state_dir, runtime_dir=args.runtime_dir,
                    port=args.port or int(cfg.get("port", DEFAULT_PORT)), bind=args.bind,
                    pam_uids=pam_uids,
                    battery_alerts=tuple(cfg.get("battery_alerts", (80, 100))),
                    battery_low=cfg.get("battery_low", 15))

    async def run():
        loop = asyncio.get_running_loop()
        stop = loop.create_future()
        for sig in (signal.SIGINT, signal.SIGTERM):
            loop.add_signal_handler(sig, lambda: stop.done() or stop.set_result(None))
        await daemon.start()
        await stop
        await daemon.close(await asyncio.to_thread(Daemon.shutdown_reason))

    asyncio.run(run())


if __name__ == "__main__":
    main()
