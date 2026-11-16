#!/usr/bin/env python3
"""Extensión simulada que recibe archivos del móvil, para probar sysbridged sin GNOME Shell.

Hace lo mismo que la extensión de verdad: con cada `file_incoming` crea `<dir>/.sysbridge-<id>.part`,
le pasa el descriptor al servicio por files.sock y espera `file_done`. Si salió bien, lo renombra al
nombre final libre (`foto.jpg`, `foto (1).jpg`…); si no, borra el `.part`.

  fake_extension.py --runtime-dir /run/sysbridge --dir ~/Descargas

Escribe «listo» en la salida estándar cuando ya recibe avisos, y una línea JSON por cada `file_done`.
"""

import argparse
import asyncio
import json
import os
import socket
import sys
from pathlib import Path


def candidate(name: str, n: int) -> str:
    """`name` para n = 0; si no, `raíz (n).ext`."""
    if n == 0:
        return name
    root, dot, ext = name.rpartition(".")
    if not dot or not root:
        return f"{name} ({n})"
    return f"{root} ({n}).{ext}"


def move_to_free_name(part: Path, dest: Path, name: str) -> Path:
    """Mueve `part` a `dest/name` o al primer `name (n)` libre, sin sobrescribir nunca."""
    n = 0
    while True:
        target = dest / candidate(name, n)
        try:
            os.link(part, target)  # falla si existe: nunca pisa otro archivo
        except FileExistsError:
            n += 1
            continue
        part.unlink()
        return target


class FakeExtension:
    def __init__(self, runtime: Path, dest: Path):
        self.runtime, self.dest = Path(runtime), Path(dest)
        self.done: asyncio.Queue = asyncio.Queue()  # los file_done, ya renombrado o borrado el .part
        self.incoming: list[dict] = []  # los file_incoming recibidos
        self.reject_with: str | None = None  # contestar file_reject con este error
        self.reader = self.writer = None
        self._tasks: set[asyncio.Task] = set()

    async def start(self) -> None:
        self.dest.mkdir(parents=True, exist_ok=True)
        self.reader, self.writer = await asyncio.open_unix_connection(str(self.runtime / "agent.sock"))
        await self._send({"type": "hello", "role": "extension"})
        # El servicio contesta `error unknown_type` a esto; al llegar, el hello ya está atendido.
        await self._send({"type": "fake_extension_sync"})
        while True:
            msg = json.loads(await asyncio.wait_for(self.reader.readline(), 10))
            if msg["type"] == "error" and msg.get("message") == "fake_extension_sync":
                break
        self._spawn(self._loop())

    def close(self) -> None:
        for task in list(self._tasks):
            task.cancel()
        if self.writer is not None:
            self.writer.close()

    def _spawn(self, coro) -> None:
        task = asyncio.create_task(coro)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)

    async def _send(self, msg: dict) -> None:
        self.writer.write((json.dumps(msg) + "\n").encode())
        await self.writer.drain()

    async def _loop(self) -> None:
        while line := await self.reader.readline():
            msg = json.loads(line)
            if msg["type"] == "file_incoming":
                self.incoming.append(msg)
                if self.reject_with:
                    await self._send({"type": "file_reject", "transfer_id": msg["transfer_id"],
                                      "error": self.reject_with})
                else:
                    self._spawn(self._receive(msg))

    async def _receive(self, msg: dict) -> None:
        loop = asyncio.get_running_loop()
        part = self.dest / f".sysbridge-{msg['transfer_id']}.part"
        fd = os.open(part, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_CLOEXEC, 0o600)
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock.setblocking(False)
        writer, done = None, None
        try:
            try:
                await loop.sock_connect(sock, str(self.runtime / "files.sock"))
                # Como GJS: el descriptor con un byte \0 y después la línea.
                socket.send_fds(sock, [b"\0"], [fd])
                await loop.sock_sendall(sock, (json.dumps({"type": "receive_file",
                                                           "transfer_id": msg["transfer_id"]}) + "\n").encode())
            finally:
                os.close(fd)  # el servicio ya tiene el suyo
            reader, writer = await asyncio.open_unix_connection(sock=sock)
            # El lado de escritura sigue abierto hasta file_done: cerrarlo cancelaría la transferencia.
            while line := await reader.readline():
                if (m := json.loads(line))["type"] == "file_done":
                    done = m
                    break
        finally:
            if writer is not None:
                writer.close()
            else:
                sock.close()
            if done is None or not done.get("ok"):
                part.unlink(missing_ok=True)
        if done is None:
            done = {"type": "file_done", "transfer_id": msg["transfer_id"], "ok": False, "error": "closed"}
        else:
            done = dict(done)
            if done.get("ok"):
                done["path"] = str(move_to_free_name(part, self.dest, msg["name"]))
        await self.done.put(done)


async def amain() -> None:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--runtime-dir", required=True, type=Path)
    ap.add_argument("--dir", required=True, type=Path)
    a = ap.parse_args()
    ext = FakeExtension(a.runtime_dir, a.dir)
    await ext.start()
    print("listo", flush=True)
    try:
        while True:
            print(json.dumps(await ext.done.get()), flush=True)
    finally:
        ext.close()


if __name__ == "__main__":
    try:
        asyncio.run(amain())
    except KeyboardInterrupt:
        pass
    except (ConnectionError, OSError) as e:
        sys.exit(f"fake_extension: {e}")
