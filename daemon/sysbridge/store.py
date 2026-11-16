"""Estado persistente: identidad del PC y móviles emparejados."""

import json
import os
import secrets
import time
from pathlib import Path


class Store:
    def __init__(self, path: Path):
        self.path = path
        self.data = {"version": 1, "server_id": None, "devices": {}}
        if path.exists():
            self.data.update(json.loads(path.read_text()))
        if not self.data.get("server_id"):
            self.data["server_id"] = secrets.token_hex(8)
            self.save()

    @property
    def server_id(self) -> str:
        return self.data["server_id"]

    @property
    def devices(self) -> dict:
        return self.data["devices"]

    def add_device(self, device_id: str, info: dict) -> None:
        self.devices[device_id] = {**info, "paired_at": time.time(), "last_seen": time.time()}
        self.save()

    def remove_device(self, device_id: str) -> bool:
        if self.devices.pop(device_id, None) is None:
            return False
        self.save()
        return True

    def touch(self, device_id: str, address: str | None) -> None:
        dev = self.devices.get(device_id)
        if dev is not None:
            dev["last_seen"] = time.time()
            if address:
                dev["last_address"] = address
            self.save()

    def save(self) -> None:
        tmp = self.path.with_suffix(".tmp")
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(self.data, f, indent=2, ensure_ascii=False)
        os.replace(tmp, self.path)
