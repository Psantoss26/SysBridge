"""Pruebas de punta a punta de sysbridged con un móvil simulado.

  python3 -m unittest discover -s tests -v
"""

import asyncio
import getpass
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "daemon"))
sys.path.insert(0, str(ROOT / "tools"))

from sysbridge.server import Daemon  # noqa: E402
from fake_phone import FakePhone  # noqa: E402
from fake_extension import FakeExtension  # noqa: E402


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Agent:
    """Cliente del socket de agentes (hace de extensión o de CLI)."""

    def __init__(self, reader, writer):
        self.reader, self.writer = reader, writer

    @classmethod
    async def open(cls, runtime: Path, role="cli"):
        r, w = await asyncio.open_unix_connection(str(runtime / "agent.sock"))
        a = cls(r, w)
        await a.send({"type": "hello", "role": role})
        return a

    async def send(self, msg):
        self.writer.write((json.dumps(msg) + "\n").encode())
        await self.writer.drain()

    async def wait(self, type_, timeout=10):
        while True:
            line = await asyncio.wait_for(self.reader.readline(), timeout)
            if not line:
                raise ConnectionError("cerrado")
            msg = json.loads(line)
            if msg["type"] == type_:
                return msg

    def close(self):
        self.writer.close()


async def pam_unlock(runtime: Path, user: str, timeout=5):
    r, w = await asyncio.open_unix_connection(str(runtime / "pam.sock"))
    w.write((json.dumps({"type": "unlock", "user": user, "service": "test", "timeout": timeout}) + "\n").encode())
    await w.drain()
    msgs = []
    while True:
        line = await asyncio.wait_for(r.readline(), timeout + 5)
        if not line:
            break
        msg = json.loads(line)
        msgs.append(msg)
        if msg["type"] == "result":
            break
    w.close()
    return msgs


async def files_request(runtime: Path, msg: dict, fd: int, *, nul=True):
    """Pide algo por files.sock pasando el descriptor. Con `nul`, como la extensión (GJS): primero el
    descriptor con un byte \\0 y después la línea; sin él, como la CLI: todo en un solo envío."""
    loop = asyncio.get_running_loop()
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.setblocking(False)
    try:
        await loop.sock_connect(sock, str(runtime / "files.sock"))
        line = (json.dumps(msg) + "\n").encode()
        if nul:
            socket.send_fds(sock, [b"\0"], [fd])
            await loop.sock_sendall(sock, line)
        else:
            socket.send_fds(sock, [line], [fd])
    except BaseException:
        sock.close()
        raise
    return await asyncio.open_unix_connection(sock=sock)


async def files_raw(runtime: Path, data: bytes, *, shut=False):
    """Manda bytes tal cual por files.sock (sin descriptor); con `shut`, cierra después el lado de escritura."""
    loop = asyncio.get_running_loop()
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.setblocking(False)
    try:
        await loop.sock_connect(sock, str(runtime / "files.sock"))
        await loop.sock_sendall(sock, data)
        if shut:
            sock.shutdown(socket.SHUT_WR)
    except BaseException:
        sock.close()
        raise
    return await asyncio.open_unix_connection(sock=sock)


async def read_until(reader, type_, timeout=10) -> list[dict]:
    msgs = []
    while True:
        line = await asyncio.wait_for(reader.readline(), timeout)
        if not line:
            raise ConnectionError(f"cerrado antes de {type_}: {msgs}")
        msgs.append(json.loads(line))
        if msgs[-1]["type"] == type_:
            return msgs


class SysBridgeTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        base = Path(self.tmp.name)
        self.runtime = base / "run"
        self.user = getpass.getuser()
        self.daemon = Daemon(owner=self.user, state_dir=base / "state", runtime_dir=self.runtime,
                             port=free_port(), bind="127.0.0.1", pam_uids={os.getuid()})
        await self.daemon.start()
        self.phones = []
        self.fds = []
        self.extensions = []

    async def asyncTearDown(self):
        for e in self.extensions:
            e.close()
        for p in self.phones:
            await p.close()
        await self.daemon.close()
        for fd in self.fds:
            os.close(fd)
        self.tmp.cleanup()

    def tmpfile(self, data: bytes, flags=os.O_RDONLY) -> int:
        """Escribe un archivo temporal y lo abre; el descriptor se cierra al acabar la prueba."""
        fd, path = tempfile.mkstemp(dir=self.tmp.name)
        with os.fdopen(fd, "wb") as f:
            f.write(data)
        fd = os.open(path, flags)
        self.fds.append(fd)
        return fd

    def write_tmp(self, name: str, data: bytes) -> Path:
        """Escribe un archivo con ese nombre en una carpeta temporal y devuelve su ruta."""
        path = Path(self.tmp.name) / "origen" / name
        path.parent.mkdir(exist_ok=True)
        path.write_bytes(data)
        return path

    async def run_cli(self, *args) -> tuple[int, str, str]:
        proc = await asyncio.create_subprocess_exec(
            sys.executable, str(ROOT / "cli/sysbridge"), *map(str, args),
            env={**os.environ, "SYSBRIDGE_RUNTIME_DIR": str(self.runtime)},
            stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
        out, err = await asyncio.wait_for(proc.communicate(), 20)
        return proc.returncode, out.decode(), err.decode()

    async def send_file(self, data: bytes, **msg) -> list[dict]:
        r, w = await files_request(self.runtime, {"type": "send_file", "name": "x.bin", **msg},
                                   self.tmpfile(data))
        try:
            return await read_until(r, "send_file_result")
        finally:
            w.close()

    async def test_cli_send_files(self):
        phone = await self.paired_phone()
        a, b = self.write_tmp("a.txt", b"hola"), self.write_tmp("b.bin", os.urandom(50_000))
        code, out, err = await self.run_cli("enviar-archivo", a, b, "/no/existe")
        self.assertEqual(code, 1)
        self.assertIn("✓ a.txt", out)
        self.assertIn("✓ b.bin", out)
        self.assertNotIn("\r", out)  # sin terminal no hay progreso
        self.assertIn("/no/existe", err)
        names = {(await phone.wait_event("_file_received"))["name"] for _ in range(2)}
        self.assertEqual(names, {"a.txt", "b.bin"})

    async def test_cli_send_directory_and_errors(self):
        await self.paired_phone()
        d = self.write_tmp("x.txt", b"x").parent
        ok = self.write_tmp("ok.txt", b"ok")
        (d / "sub").mkdir()
        (d / "sub" / "y.txt").write_bytes(b"y")
        (d / ".oculto").write_bytes(b"no")
        # Una carpeta manda todos sus archivos (subcarpetas incluidas, sin ocultos).
        code, out, err = await self.run_cli("enviar-archivo", d)
        self.assertEqual(code, 0, err)
        for name in ("ok.txt", "x.txt", "y.txt"):
            self.assertIn(f"✓ {name}", out)
        self.assertNotIn("oculto", out)
        # Sin móvil conectado el error sale con su mensaje, y con 1.
        await self.phones[0].close()
        await asyncio.sleep(0.2)
        code, out, err = await self.run_cli("enviar-archivo", ok)
        self.assertEqual(code, 1)
        self.assertIn("ok.txt: El móvil no está conectado", err)

    async def test_cli_send_fifo_does_not_hang(self):
        phone = await self.paired_phone()
        fifo = self.write_tmp("x", b"").parent / "tuberia"
        os.mkfifo(fifo)
        ok = self.write_tmp("ok.txt", b"ok")
        code, out, err = await self.run_cli("enviar-archivo", fifo, ok)  # run_cli ya tiene tope de 20 s
        self.assertEqual(code, 1)
        self.assertIn(f"{fifo}: No es un archivo normal", err)
        self.assertIn("✓ ok.txt", out)
        self.assertEqual((await phone.wait_event("_file_received"))["name"], "ok.txt")

    async def test_cli_send_ok_exit_zero(self):
        await self.paired_phone()
        code, out, err = await self.run_cli("enviar-archivo", self.write_tmp("z.txt", b"z"))
        self.assertEqual((code, err), (0, ""))

    async def paired_phone(self, **kw) -> FakePhone:
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "pair_start"})
        pairing = await agent.wait("pairing")
        phone = FakePhone(quiet=True, **kw)
        self.phones.append(phone)
        await phone.pair(pairing["uri"])
        paired = await agent.wait("paired")
        self.assertEqual(paired["device"]["id"], phone.state["device_id"])
        agent.close()
        return phone

    async def fake_extension(self) -> FakeExtension:
        ext = FakeExtension(self.runtime, Path(self.tmp.name) / "descargas")
        self.extensions.append(ext)
        await ext.start()
        return ext

    async def set_files_permission(self, phone, allowed: bool) -> None:
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "set_permission", "device_id": phone.state["device_id"], "permission": "files",
                          "allowed": allowed})
        self.assertTrue((await agent.wait("permission_result"))["ok"])
        agent.close()

    # --- emparejado y sesión ---

    async def test_pair_and_status(self):
        phone = await self.paired_phone()
        self.assertTrue(phone.welcome["unlock_enabled"])
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "status"})
        st = await agent.wait("status")
        self.assertEqual(len(st["devices"]), 1)
        self.assertTrue(st["devices"][0]["connected"])
        self.assertIsNone(st["pairing"], "el token de emparejado es de un solo uso")
        agent.close()

    async def test_token_single_use_and_bad_token(self):
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "pair_start"})
        uri = (await agent.wait("pairing"))["uri"]
        p1 = FakePhone(quiet=True)
        self.phones.append(p1)
        await p1.pair(uri)
        p2 = FakePhone(quiet=True)
        self.phones.append(p2)
        with self.assertRaises(RuntimeError):
            await p2.pair(uri)
        agent.close()

    async def test_unknown_device_and_bad_signature(self):
        phone = await self.paired_phone()
        await phone.close()
        # Otro móvil con el mismo id pero otra clave: la firma no vale.
        intruder = FakePhone(FakePhone.new_state(phone.state["server"]), quiet=True)
        intruder.state["device_id"] = phone.state["device_id"]
        self.phones.append(intruder)
        with self.assertRaises(RuntimeError):
            await intruder.login("127.0.0.1")
        stranger = FakePhone(FakePhone.new_state(phone.state["server"]), quiet=True)
        self.phones.append(stranger)
        with self.assertRaises(RuntimeError):
            await stranger.login("127.0.0.1")

    async def test_reconnect_replaces_session(self):
        phone = await self.paired_phone()
        again = FakePhone(phone.state, quiet=True)
        self.phones.append(again)
        await again.login("127.0.0.1")
        await asyncio.sleep(0.2)
        self.assertEqual(len(self.daemon.sessions), 1)
        self.assertIs(next(iter(self.daemon.sessions.values())).conn.closed, False)

    async def test_metrics(self):
        phone = await self.paired_phone()
        await phone.send({"type": "subscribe", "topics": ["metrics"]})
        m = await phone.wait_event("metrics", timeout=10)
        for key in ("cpu", "mem", "disks", "net", "procs", "session", "gpu", "temps"):
            self.assertIn(key, m)
        self.assertGreater(m["mem"]["total"], 0)
        self.assertTrue(m["procs"]["top_cpu"])

    # --- órdenes ---

    async def test_command_without_extension(self):
        phone = await self.paired_phone()
        res = await phone.command("lock")
        self.assertEqual(res, {"type": "command_result", "id": res["id"], "ok": False, "error": "no_session"})
        res = await phone.command("rm_rf")
        self.assertEqual(res["error"], "unknown_action")

    async def test_command_through_extension(self):
        phone = await self.paired_phone()
        ext = await Agent.open(self.runtime, role="extension")
        await asyncio.sleep(0.1)

        async def answer():
            cmd = await ext.wait("command")
            self.assertEqual(cmd["action"], "notify")
            self.assertEqual(cmd["args"], {"title": "Hola"})
            await ext.send({"type": "command_result", "id": cmd["id"], "ok": True, "data": {"x": 1}})

        task = asyncio.create_task(answer())
        res = await phone.command("notify", {"title": "Hola"})
        await task
        self.assertTrue(res["ok"])
        self.assertEqual(res["data"], {"x": 1})
        ext.close()

    async def test_ring_and_phone_state(self):
        phone = await self.paired_phone()
        await phone.send({"type": "phone_state", "battery": 42, "charging": True})
        agent = await Agent.open(self.runtime)
        await asyncio.sleep(0.2)
        await agent.send({"type": "status"})
        st = await agent.wait("status")
        self.assertEqual(st["devices"][0]["phone"]["battery"], 42)
        await agent.send({"type": "ring"})
        self.assertTrue((await agent.wait("ring_result"))["ok"])
        await phone.wait_event("ring")
        agent.close()

    async def test_welcome_capabilities_and_permissions(self):
        phone = await self.paired_phone()
        self.assertIn("share", phone.welcome["capabilities"])
        self.assertIn("files", phone.welcome["capabilities"])
        self.assertTrue(phone.welcome["permissions"]["files"])
        self.assertEqual(phone.welcome["permissions"],
                         {"power": True, "power_off": True, "media": True, "share": True, "find": True,
                          "processes": True, "macros": True, "notifications": True, "files": True,
                          "pc_input": True, "sms": True, "contacts": True, "clipboard_sync": True,
                          "phone_files": True, "gallery": True, "camera": True})
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "status"})
        dev = (await agent.wait("status"))["devices"][0]
        self.assertEqual(dev["capabilities"], ["files", "ring", "share"])
        agent.close()

    async def test_permission_revoked_with_open_session(self):
        phone = await self.paired_phone()
        ext = await Agent.open(self.runtime, role="extension")
        agent = await Agent.open(self.runtime)
        dev_id = phone.state["device_id"]
        await agent.send({"type": "set_permission", "device_id": dev_id, "permission": "power", "allowed": False})
        self.assertTrue((await agent.wait("permission_result"))["ok"])
        update = await phone.wait_event("permissions")
        self.assertFalse(update["permissions"]["power"])
        res = await phone.command("lock")
        self.assertEqual(res["error"], "forbidden")
        # El resto de permisos sigue en pie.
        task = asyncio.create_task(ext.wait("command"))
        res_task = asyncio.create_task(phone.command("media", {"key": "next"}))
        cmd = await task
        self.assertEqual(cmd["action"], "media")
        self.assertGreater(cmd["expires_at"], 0)
        await ext.send({"type": "command_result", "id": cmd["id"], "ok": True})
        self.assertTrue((await res_task)["ok"])
        # Persiste en el estado guardado.
        self.assertEqual(self.daemon.store.devices[dev_id]["permissions"], {"power": False})
        await agent.send({"type": "set_permission", "device_id": dev_id, "permission": "nope", "allowed": True})
        self.assertFalse((await agent.wait("permission_result"))["ok"])
        agent.close()
        ext.close()

    async def test_rename_device(self):
        phone = await self.paired_phone()
        dev_id = phone.state["device_id"]
        agent = await Agent.open(self.runtime)
        for name, ok in (("  Móvil de Pablo  ", True), ("", False), ("x" * 65, False), ("a\nb", False)):
            await agent.send({"type": "rename_device", "device_id": dev_id, "name": name})
            self.assertEqual((await agent.wait("rename_result"))["ok"], ok, name)
        await agent.send({"type": "rename_device", "device_id": "nadie", "name": "X"})
        self.assertFalse((await agent.wait("rename_result"))["ok"])
        self.assertEqual(self.daemon.store.devices[dev_id]["name"], "Móvil de Pablo")
        agent.close()

    async def test_duplicate_command_runs_once(self):
        phone = await self.paired_phone()
        ext = await Agent.open(self.runtime, role="extension")
        await asyncio.sleep(0.1)
        runs = []

        async def answer():
            while True:
                cmd = await ext.wait("command")
                runs.append(cmd)
                await asyncio.sleep(0.2)
                await ext.send({"type": "command_result", "id": cmd["id"], "ok": True, "data": {"n": len(runs)}})

        task = asyncio.create_task(answer())
        first, second = await asyncio.gather(
            phone.command("notify", {"title": "a"}, cid="dup-1"),
            phone.send({"type": "command", "id": "dup-1", "action": "notify", "args": {"title": "a"}}))
        self.assertTrue(first["ok"])
        # Reenviada después de terminar: repite el resultado guardado sin ejecutar.
        again = await phone.command("notify", {"title": "a"}, cid="dup-1")
        self.assertEqual(again["data"], {"n": 1})
        self.assertEqual(len(runs), 1)
        task.cancel()
        ext.close()

    async def test_share_to_phone(self):
        phone = await self.paired_phone()
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "share", "kind": "url", "content": "https://example.com/a?b=1"})
        self.assertTrue((await agent.wait("share_result"))["ok"])
        msg = await phone.wait_event("share")
        self.assertEqual((msg["kind"], msg["content"]), ("url", "https://example.com/a?b=1"))
        await agent.send({"type": "share", "kind": "text", "content": "hola\nmundo"})
        self.assertTrue((await agent.wait("share_result"))["ok"])
        self.assertEqual((await phone.wait_event("share"))["content"], "hola\nmundo")
        for bad in ({"kind": "url", "content": "javascript:alert(1)"}, {"kind": "url", "content": "file:///etc/passwd"},
                    {"kind": "text", "content": ""}, {"kind": "file", "content": "x"}):
            await agent.send({"type": "share", **bad})
            self.assertEqual((await agent.wait("share_result"))["error"], "bad_args", bad)
        agent.close()

    async def test_share_needs_capability_and_connection(self):
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "share", "kind": "text", "content": "x"})
        self.assertEqual((await agent.wait("share_result"))["error"], "not_connected")
        await self.paired_phone(capabilities=())  # app antigua
        await agent.send({"type": "share", "kind": "text", "content": "x"})
        self.assertEqual((await agent.wait("share_result"))["error"], "unsupported")
        agent.close()

    # --- notificaciones del móvil ---

    NOTIF = {"type": "notification", "key": "0|com.whatsapp|1", "app": "com.whatsapp", "app_name": "WhatsApp",
             "title": "Ana", "text": "¿Vienes?", "time": 1, "category": "msg",
             "actions": [{"index": 0, "title": "Responder", "reply": True}, {"index": 1, "title": "Leído"}]}

    async def test_notification_forwarded_and_actions(self):
        phone = await self.paired_phone(capabilities=("ring", "share", "notifications"))
        ext = await Agent.open(self.runtime, role="extension")
        dev_id = phone.state["device_id"]
        await phone.send({**self.NOTIF, "extra": "x" * 10, "icon": "A" * (70 * 1024),
                          "actions": self.NOTIF["actions"] + [{"index": "x", "title": "mal"}]})
        n = await ext.wait("notification")
        self.assertEqual((n["device_id"], n["title"], n["text"]), (dev_id, "Ana", "¿Vienes?"))
        self.assertNotIn("extra", n)
        self.assertNotIn("icon", n)  # demasiado grande
        self.assertEqual(n["actions"], [{"index": 0, "title": "Responder", "reply": True},
                                        {"index": 1, "title": "Leído", "reply": False}])
        # Responder: la acción con respuesta exige texto.
        await ext.send({"type": "notification_action", "device_id": dev_id, "key": n["key"], "action": 0})
        self.assertEqual((await ext.wait("notification_result"))["error"], "bad_args")
        await ext.send({"type": "notification_action", "device_id": dev_id, "key": n["key"],
                        "action": 0, "reply": "Voy"})
        self.assertTrue((await ext.wait("notification_result"))["ok"])
        act = await phone.wait_event("notification_action")
        self.assertEqual((act["key"], act["action"], act["reply"]), (n["key"], 0, "Voy"))
        await ext.send({"type": "notification_action", "device_id": dev_id, "key": n["key"], "action": 7})
        self.assertEqual((await ext.wait("notification_result"))["error"], "bad_args")
        await ext.send({"type": "notification_dismiss", "device_id": dev_id, "key": "otra"})
        self.assertEqual((await ext.wait("notification_result"))["error"], "unknown_notification")
        await ext.send({"type": "notification_dismiss", "device_id": dev_id, "key": n["key"]})
        self.assertTrue((await ext.wait("notification_result"))["ok"])
        self.assertEqual((await phone.wait_event("notification_dismiss"))["key"], n["key"])
        # Una extensión que se reinicia recibe las activas sin sonido.
        ext2 = await Agent.open(self.runtime, role="extension")
        again = await ext2.wait("notification")
        self.assertTrue(again["silent"])
        # El móvil la quita.
        await phone.send({"type": "notification_removed", "key": n["key"]})
        self.assertEqual((await ext.wait("notification_removed"))["key"], n["key"])
        ext.close()
        ext2.close()

    async def test_notifications_permission_and_disconnect(self):
        phone = await self.paired_phone(capabilities=("notifications",))
        ext = await Agent.open(self.runtime, role="extension")
        agent = await Agent.open(self.runtime)
        dev_id = phone.state["device_id"]
        await phone.send(self.NOTIF)
        await ext.wait("notification")
        await agent.send({"type": "set_permission", "device_id": dev_id, "permission": "notifications",
                          "allowed": False})
        self.assertTrue((await agent.wait("permission_result"))["ok"])
        self.assertEqual((await ext.wait("notifications_clear"))["device_id"], dev_id)
        await phone.send({**self.NOTIF, "key": "otra"})
        await phone.send({"type": "ping", "t": 1})
        await phone.wait_event("pong")
        self.assertNotIn(dev_id, self.daemon.notifications.cache)
        await agent.send({"type": "set_permission", "device_id": dev_id, "permission": "notifications",
                          "allowed": True})
        await agent.wait("permission_result")
        await phone.send(self.NOTIF)
        await ext.wait("notification")
        await phone.close()
        self.assertEqual((await ext.wait("notifications_clear"))["device_id"], dev_id)
        agent.close()
        ext.close()

    async def test_battery_alerts_once_per_cycle(self):
        phone = await self.paired_phone()
        ext = await Agent.open(self.runtime, role="extension")
        await asyncio.sleep(0.1)

        async def state(b, charging):
            await phone.send({"type": "phone_state", "battery": b, "charging": charging})

        await state(75, True)
        await state(79, True)
        await state(80, True)
        alert = await ext.wait("phone_alert")
        self.assertEqual((alert["kind"], alert["threshold"]), ("battery_charged", 80))
        await state(81, True)
        await state(100, True)
        self.assertEqual((await ext.wait("phone_alert"))["threshold"], 100)
        await state(100, True)
        await state(99, True)
        await state(100, True)  # mismo ciclo: no se repite
        await state(16, False)
        await state(15, False)
        alert = await ext.wait("phone_alert")
        self.assertEqual(alert["kind"], "battery_low")  # el 100 % no se repitió antes que esto
        await state(14, False)
        await state(50, True)  # nuevo ciclo de carga: vuelve a avisar
        await state(85, True)
        self.assertEqual((await ext.wait("phone_alert"))["threshold"], 80)
        ext.close()

    async def test_battery_no_alert_when_already_above(self):
        phone = await self.paired_phone()
        ext = await Agent.open(self.runtime, role="extension")
        await asyncio.sleep(0.1)
        # Recién conectado y ya por encima del 80 %: no lo ha cruzado delante del PC.
        await phone.send({"type": "phone_state", "battery": 90, "charging": True})
        await phone.send({"type": "phone_state", "battery": 100, "charging": True})
        alert = await ext.wait("phone_alert")
        self.assertEqual(alert["threshold"], 100)
        ext.close()

    async def test_bye_on_close(self):
        phone = await self.paired_phone()
        await self.daemon.close("poweroff")
        self.assertEqual((await phone.wait_event("bye"))["reason"], "poweroff")
        await phone.wait_event("_closed")

    def test_shutdown_reason(self):
        jobs = lambda *units: "".join(f"{i} {u} start waiting\n" for i, u in enumerate(units))  # noqa: E731
        self.assertEqual(Daemon.shutdown_reason(jobs("sysbridged.service", "poweroff.target")), "poweroff")
        self.assertEqual(Daemon.shutdown_reason(jobs("halt.target")), "poweroff")
        self.assertEqual(Daemon.shutdown_reason(jobs("reboot.target", "final.target")), "reboot")
        self.assertEqual(Daemon.shutdown_reason(jobs("sysbridged.service")), "stop")
        self.assertEqual(Daemon.shutdown_reason("12 poweroff.target stop waiting\n"), "stop")
        self.assertEqual(Daemon.shutdown_reason(""), "stop")

    async def test_unpair(self):
        phone = await self.paired_phone()
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "unpair", "device_id": phone.state["device_id"]})
        self.assertTrue((await agent.wait("unpair_result"))["ok"])
        await phone.wait_event("unpaired")
        self.assertEqual(self.daemon.store.devices, {})
        agent.close()

    # --- archivos ---

    async def test_send_file_to_phone(self):
        phone = await self.paired_phone()
        data = os.urandom(600_000)
        r, w = await files_request(self.runtime, {"type": "send_file", "name": "../informe.pdf"}, self.tmpfile(data))
        msgs = await read_until(r, "send_file_result")
        w.close()
        self.assertTrue(msgs[-1]["ok"], msgs[-1])
        self.assertTrue(any(m["type"] == "send_file_progress" for m in msgs))
        self.assertTrue(all(m["size"] == len(data) for m in msgs[:-1]))
        offer = await phone.wait_event("file_offer")
        self.assertEqual((offer["name"], offer["size"], offer["mime"]), ("informe.pdf", len(data), "application/pdf"))
        got = await phone.wait_event("_file_received")
        self.assertEqual((got["name"], got["data"]), ("informe.pdf", data))
        self.assertEqual(self.daemon.files.tokens, {})

    async def test_send_empty_file(self):
        phone = await self.paired_phone()
        # Como la CLI: el descriptor va con la línea, sin el byte \0 delante.
        r, w = await files_request(self.runtime, {"type": "send_file", "name": "vacio.txt"}, self.tmpfile(b""),
                                   nul=False)
        msgs = await read_until(r, "send_file_result")
        w.close()
        self.assertEqual(msgs[-1], {"type": "send_file_result", "ok": True})
        got = await phone.wait_event("_file_received")
        self.assertEqual((got["name"], got["data"]), ("vacio.txt", b""))

    async def test_send_file_errors(self):
        self.assertEqual((await self.send_file(b"x"))[-1],
                         {"type": "send_file_result", "ok": False, "error": "not_connected"})
        await self.paired_phone(capabilities=("ring",))  # app antigua
        self.assertEqual((await self.send_file(b"x"))[-1]["error"], "unsupported")
        phone = await self.paired_phone()
        dev_id = phone.state["device_id"]
        self.assertEqual((await self.send_file(b"x"))[-1]["error"], "ambiguous")
        self.assertEqual((await self.send_file(b"x", device_id="otro"))[-1]["error"], "not_connected")
        # Un directorio, un descriptor solo de escritura, un nombre que no es texto.
        dir_fd = os.open(self.tmp.name, os.O_RDONLY)
        self.fds.append(dir_fd)
        for msg, fd in (({"name": "d"}, dir_fd), ({"name": "w"}, self.tmpfile(b"x", os.O_WRONLY)),
                        ({"name": 5}, self.tmpfile(b"x"))):
            r, w = await files_request(self.runtime, {"type": "send_file", "device_id": dev_id, **msg}, fd)
            self.assertEqual((await read_until(r, "send_file_result"))[-1]["error"], "bad_args", msg)
            w.close()
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "set_permission", "device_id": dev_id, "permission": "files", "allowed": False})
        self.assertTrue((await agent.wait("permission_result"))["ok"])
        agent.close()
        self.assertEqual((await self.send_file(b"x", device_id=dev_id))[-1]["error"], "forbidden")
        r, w = await files_request(self.runtime, {"type": "nope"}, self.tmpfile(b"x"))
        self.assertEqual((await read_until(r, "error"))[-1]["code"], "unknown_type")
        w.close()
        # Mismo control de acceso que agent.sock.
        self.daemon.agent_uids = set()
        r, w = await files_request(self.runtime, {"type": "send_file", "name": "x"}, self.tmpfile(b"x"), nul=False)
        self.assertEqual((await read_until(r, "error"))[-1]["code"], "forbidden")
        w.close()

    async def test_send_file_phone_rejects(self):
        phone = await self.paired_phone()
        phone.reject_files = "no_space"
        self.assertEqual((await self.send_file(b"x"))[-1], {"type": "send_file_result", "ok": False, "error": "no_space"})
        phone.reject_files = None  # el móvil queda libre para el siguiente
        self.assertTrue((await self.send_file(b"y"))[-1]["ok"])
        self.assertEqual((await phone.wait_event("_file_received"))["data"], b"y")

    async def test_send_file_token_expires(self):
        phone = await self.paired_phone()
        phone.stall_files = True
        self.daemon.files.token_ttl = 0.3
        self.assertEqual((await self.send_file(b"x"))[-1]["error"], "timeout")
        offer = await phone.wait_event("file_offer")
        self.assertEqual(self.daemon.files.tokens, {})
        r, w = await phone.open_data(offer["id"], offer["token"])
        self.assertEqual(json.loads(await asyncio.wait_for(r.readline(), 10))["code"], "bad_token")
        w.close()

    async def test_data_token_single_use(self):
        phone = await self.paired_phone()
        self.assertTrue((await self.send_file(b"hola"))[-1]["ok"])
        offer = await phone.wait_event("file_offer")
        await phone.wait_event("_file_received")
        for token in (offer["token"], "inventado"):
            r, w = await phone.open_data(offer["id"], token)
            self.assertEqual(json.loads(await asyncio.wait_for(r.readline(), 10))["code"], "bad_token")
            self.assertEqual(await asyncio.wait_for(r.read(), 10), b"")  # y la cierra
            w.close()
        self.assertEqual(len(self.daemon.failures.fails["127.0.0.1"]), 2)

    async def test_channel_open_file(self):
        phone = await self.paired_phone()
        self.assertIn("channels", phone.welcome["capabilities"])
        phone.use_channels = True
        self.assertTrue((await self.send_file(b"por el canal"))[-1]["ok"])
        self.assertEqual((await phone.wait_event("_file_received"))["data"], b"por el canal")

    async def test_channel_open_unknown_kind(self):
        phone = await self.paired_phone()
        r, w, _ = await phone._open([phone.host], 64 * 1024)
        w.write((json.dumps({"type": "channel_open", "kind": "nada", "id": "x", "token": "y"}) + "\n").encode())
        await w.drain()
        self.assertEqual(json.loads(await asyncio.wait_for(r.readline(), 10))["code"], "unknown_channel")
        self.assertEqual(await asyncio.wait_for(r.read(), 10), b"")
        w.close()

    async def phone_events_until(self, phone, type_) -> list[str]:
        seen = []
        while not seen or seen[-1] != type_:
            seen.append((await asyncio.wait_for(phone.events.get(), 10))["type"])
        return seen

    async def test_send_cancelled_by_client(self):
        phone = await self.paired_phone()
        phone.pause_download_at = 1_000_000
        r, w = await files_request(self.runtime, {"type": "send_file", "name": "grande.bin"},
                                   self.tmpfile(os.urandom(20 * 1024 * 1024)))
        progress = (await read_until(r, "send_file_progress"))[-1]
        self.assertLess(progress["sent"], progress["size"])
        w.close()  # Ctrl-C en la CLI
        seen = await self.phone_events_until(phone, "_file_failed")
        self.assertNotIn("_file_received", seen)
        phone.pause_download_at = None
        self.assertTrue((await self.send_file(b"0123456789", name="otro.txt"))[-1]["ok"])
        got = await phone.wait_event("_file_received")
        self.assertEqual((got["name"], got["data"]), ("otro.txt", b"0123456789"))

    async def test_permission_revoked_mid_download(self):
        phone = await self.paired_phone()
        phone.pause_download_at = 1_000_000
        r, w = await files_request(self.runtime, {"type": "send_file", "name": "grande.bin"},
                                   self.tmpfile(os.urandom(20 * 1024 * 1024)))
        await read_until(r, "send_file_progress")
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "set_permission", "device_id": phone.state["device_id"], "permission": "files",
                          "allowed": False})
        self.assertEqual((await read_until(r, "send_file_result"))[-1]["error"], "forbidden")
        w.close()
        agent.close()
        self.assertNotIn("_file_received", await self.phone_events_until(phone, "_file_failed"))

    async def test_files_socket_bad_request(self):
        for data, shut in ((b"esto no es JSON\n", False), (b'{"name": "x"}\n', False), (b'["send_file"]\n', False),
                           (b'{"type": "send_file"}', True)):  # el último, sin salto de línea
            r, w = await files_raw(self.runtime, data, shut=shut)
            self.assertEqual((await read_until(r, "error"))[-1]["code"], "bad_args", data)
            w.close()

    async def test_send_cancelled_twice_waits_for_read(self):
        # El cliente se va y después se retira el permiso: la segunda cancelación no debe cerrar el
        # descriptor mientras el hilo de pread sigue leyendo.
        phone = await self.paired_phone()
        real, errors = os.pread, []
        slow, finished = threading.Event(), threading.Event()

        def pread(fd, n, offset):
            try:
                if offset:
                    slow.set()
                    time.sleep(1)
                return real(fd, n, offset)
            except OSError as e:
                errors.append(e)
                raise
            finally:
                if offset:
                    finished.set()

        with mock.patch("os.pread", pread):
            r, w = await files_request(self.runtime, {"type": "send_file", "name": "grande.bin"},
                                       self.tmpfile(os.urandom(2 * 1024 * 1024)))
            self.assertTrue(await asyncio.to_thread(slow.wait, 10))
            w.close()
            # Que la primera cancelación llegue y el envío quede esperando al hilo en su finally.
            t = self.daemon.files.active[phone.state["device_id"]]
            while t.error is None:
                await asyncio.sleep(0.01)
            await asyncio.sleep(0.1)
            agent = await Agent.open(self.runtime)
            await agent.send({"type": "set_permission", "device_id": phone.state["device_id"],
                              "permission": "files", "allowed": False})
            await agent.wait("permission_result")
            self.assertTrue(await asyncio.to_thread(finished.wait, 10))
            await self.phone_events_until(phone, "_file_failed")
        self.assertEqual(errors, [])
        await agent.send({"type": "set_permission", "device_id": phone.state["device_id"],
                          "permission": "files", "allowed": True})
        await agent.wait("permission_result")
        agent.close()
        self.assertTrue((await self.send_file(b"sigue", name="otro.txt"))[-1]["ok"])
        self.assertEqual((await phone.wait_event("_file_received"))["data"], b"sigue")

    # --- archivos: móvil → PC ---

    async def test_receive_file_from_phone(self):
        phone = await self.paired_phone()
        ext = await self.fake_extension()
        data = os.urandom(700_000)
        real, sizes = os.pwrite, []

        def pwrite(fd, buf, offset):
            sizes.append((offset, len(buf)))
            return real(fd, buf, offset)

        with mock.patch("os.pwrite", pwrite):
            res = await phone.offer_file("../../foto.jpg", data)
        self.assertEqual(res, {"type": "file_result", "ok": True})
        # Bloques llenos de CHUNK, el último con lo que falte.
        self.assertEqual(sizes, [(0, 262144), (262144, 262144), (524288, 700_000 - 524288)])
        done = await asyncio.wait_for(ext.done.get(), 10)
        self.assertTrue(done["ok"], done)
        incoming = ext.incoming[-1]
        self.assertEqual((incoming["name"], incoming["size"], incoming["device_id"], incoming["device"]),
                         ("foto.jpg", len(data), phone.state["device_id"], "Móvil de prueba"))
        self.assertEqual((ext.dest / "foto.jpg").read_bytes(), data)
        self.assertEqual([p.name for p in ext.dest.iterdir()], ["foto.jpg"])
        self.assertEqual(self.daemon.files.tokens, {})

    async def test_receive_empty_file(self):
        phone = await self.paired_phone()
        ext = await self.fake_extension()
        self.assertEqual(await phone.offer_file("vacio.txt", b""), {"type": "file_result", "ok": True})
        self.assertTrue((await asyncio.wait_for(ext.done.get(), 10))["ok"])
        self.assertEqual((ext.dest / "vacio.txt").read_bytes(), b"")

    async def test_receive_bad_hash(self):
        phone = await self.paired_phone()
        ext = await self.fake_extension()
        res = await phone.offer_file("foto.jpg", os.urandom(300_000), bad_hash=True)
        self.assertEqual(res, {"type": "file_result", "ok": False, "error": "bad_hash"})
        done = await asyncio.wait_for(ext.done.get(), 10)
        self.assertEqual((done["ok"], done["error"]), (False, "bad_hash"))
        self.assertEqual(list(ext.dest.iterdir()), [])

    async def test_receive_phone_cuts_connection(self):
        phone = await self.paired_phone()
        ext = await self.fake_extension()
        self.assertIsNone(await phone.offer_file("foto.jpg", os.urandom(300_000), cut_at=100_000))
        done = await asyncio.wait_for(ext.done.get(), 10)
        self.assertEqual((done["ok"], done["error"]), (False, "incomplete"))
        self.assertEqual(list(ext.dest.iterdir()), [])
        # El móvil queda libre para la siguiente.
        self.assertEqual(await phone.offer_file("otra.jpg", b"hola"), {"type": "file_result", "ok": True})
        self.assertTrue((await asyncio.wait_for(ext.done.get(), 10))["ok"])
        self.assertEqual((ext.dest / "otra.jpg").read_bytes(), b"hola")

    async def test_receive_cancelled_twice_waits_for_write(self):
        # La extensión cierra files.sock y después se retira el permiso, con el hilo dentro de pwrite: la
        # segunda cancelación no debe cerrar el descriptor antes de que el hilo vuelva.
        phone = await self.paired_phone()
        ext = await self.fake_extension()
        real_pwrite, real_close = os.pwrite, os.close
        entered, release = threading.Event(), threading.Event()
        errors, early_closes, state = [], [], {"fd": None, "inside": False}

        def pwrite(fd, data, offset):
            if state["fd"] is None:
                state["fd"], state["inside"] = fd, True
                try:
                    entered.set()
                    release.wait(10)
                    return real_pwrite(fd, data, offset)
                except OSError as e:
                    errors.append(e)
                    raise
                finally:
                    state["inside"] = False
            return real_pwrite(fd, data, offset)

        def close(fd):
            if state["inside"] and fd == state["fd"]:
                early_closes.append(fd)
            return real_close(fd)

        with mock.patch("os.pwrite", pwrite), mock.patch("os.close", close), \
                self.assertNoLogs("sysbridged", level="ERROR"):
            upload = asyncio.create_task(phone.offer_file("grande.bin", os.urandom(4 * 1024 * 1024),
                                                          pause_at=1_000_000))
            self.assertTrue(await asyncio.to_thread(entered.wait, 10))
            t = self.daemon.files.active[phone.state["device_id"]]
            ext.close()  # primera cancelación: la extensión se va
            while t.error is None:
                await asyncio.sleep(0.01)
            await asyncio.sleep(0.1)
            agent = await Agent.open(self.runtime)
            await agent.send({"type": "set_permission", "device_id": phone.state["device_id"],
                              "permission": "files", "allowed": False})
            await agent.wait("permission_result")  # segunda cancelación
            await asyncio.sleep(0.1)
            self.assertFalse(upload.done())  # la subida sigue esperando al hilo
            release.set()
            self.assertEqual((await upload)["error"], "cancelled")
            while self.daemon.files.active:
                await asyncio.sleep(0.01)
        self.assertEqual(errors, [])
        self.assertEqual(early_closes, [])
        self.assertEqual(list(ext.dest.iterdir()), [])
        await agent.send({"type": "set_permission", "device_id": phone.state["device_id"],
                          "permission": "files", "allowed": True})
        await agent.wait("permission_result")
        agent.close()
        ext = await self.fake_extension()
        self.assertEqual(await phone.offer_file("otra.jpg", b"hola"), {"type": "file_result", "ok": True})
        self.assertTrue((await asyncio.wait_for(ext.done.get(), 10))["ok"])
        self.assertEqual((ext.dest / "otra.jpg").read_bytes(), b"hola")

    async def test_receive_rejections(self):
        phone = await self.paired_phone()
        self.daemon.files.incoming_timeout = 0.3
        self.assertEqual(await phone.offer_file("a.txt", b"x"), {"type": "file_reject", "id": phone.last_offer_id,
                                                                 "error": "no_session"})
        ext = await self.fake_extension()
        await self.set_files_permission(phone, False)
        self.assertEqual((await phone.offer_file("a.txt", b"x"))["error"], "forbidden")
        await self.set_files_permission(phone, True)
        ext.reject_with = "no_space"
        self.assertEqual((await phone.offer_file("a.txt", b"x"))["error"], "no_space")
        self.assertEqual(len(ext.incoming), 1)  # solo se avisó a la extensión una vez
        while not phone.events.empty():
            phone.events.get_nowait()
        for msg in ({"size": -1}, {"size": True}, {"size": 64 * 1024**3 + 1}, {"id": "a/b"}, {"id": ""},
                    {"name": 5}):
            await phone.send({"type": "file_offer", "id": "abc", "name": "a.txt", "size": 1, **msg})
            reply = await phone.wait_event("file_reject")
            self.assertEqual(reply["error"], "bad_args", msg)
        self.assertEqual(len(ext.incoming), 1)
        # La extensión no manda el descriptor a tiempo: no_session; el que llega tarde recibe cancelled.
        ext.reject_with = None
        with mock.patch.object(ext, "_receive", lambda msg: asyncio.sleep(0)):
            self.assertEqual((await phone.offer_file("a.txt", b"x"))["error"], "no_session")
        late = ext.incoming[-1]["transfer_id"]
        r, w = await files_request(self.runtime, {"type": "receive_file", "transfer_id": late},
                                   self.tmpfile(b"", os.O_WRONLY))
        self.assertEqual((await read_until(r, "file_done"))[-1],
                         {"type": "file_done", "transfer_id": late, "ok": False, "error": "cancelled"})
        w.close()
        self.assertEqual(await phone.offer_file("b.txt", b"y"), {"type": "file_result", "ok": True})
        self.assertTrue((await asyncio.wait_for(ext.done.get(), 10))["ok"])
        self.assertEqual((ext.dest / "b.txt").read_bytes(), b"y")

    async def test_receive_file_bad_descriptor(self):
        phone = await self.paired_phone()
        self.daemon.files.incoming_timeout = 0.5
        agent = await Agent.open(self.runtime, role="extension")
        await agent.send({"type": "sync"})
        await agent.wait("error")  # el hello ya está atendido
        offer = asyncio.create_task(phone.offer_file("a.txt", b"x"))
        incoming = await agent.wait("file_incoming")
        # Solo lectura: no vale. La transferencia sigue esperando un descriptor bueno.
        r, w = await files_request(self.runtime, {"type": "receive_file", "transfer_id": incoming["transfer_id"]},
                                   self.tmpfile(b""))
        self.assertEqual((await read_until(r, "file_done"))[-1],
                         {"type": "file_done", "transfer_id": incoming["transfer_id"], "ok": False,
                          "error": "bad_args"})
        w.close()
        agent.close()
        self.assertEqual((await offer)["error"], "no_session")

    async def test_offer_busy_while_sending(self):
        phone = await self.paired_phone()
        await self.fake_extension()
        phone.stall_files = True
        r, w = await files_request(self.runtime, {"type": "send_file", "name": "x.bin"}, self.tmpfile(b"x"))
        await phone.wait_event("file_offer")
        self.assertEqual((await phone.offer_file("a.txt", b"x"))["error"], "busy")
        w.close()  # cancela el envío y deja libre el móvil
        while self.daemon.files.active:
            await asyncio.sleep(0.01)
        self.assertEqual(await phone.offer_file("a.txt", b"x"), {"type": "file_result", "ok": True})

    async def test_send_waits_for_upload(self):
        # Lo que sale del PC espera a que acabe la subida en curso.
        phone = await self.paired_phone()
        ext = await self.fake_extension()
        upload = asyncio.create_task(phone.offer_file("grande.bin", os.urandom(4 * 1024 * 1024), pause_at=1_000_000))
        await phone.wait_event("file_accept")
        send = asyncio.create_task(self.send_file(b"hola", name="hola.txt"))
        await asyncio.sleep(0.2)
        self.assertFalse(send.done())
        self.assertEqual(self.phone_offer_count(phone), 0)
        self.daemon.files.cancel_device(phone.state["device_id"], "cancelled")
        self.assertEqual((await upload)["error"], "cancelled")
        self.assertTrue((await send)[-1]["ok"])
        self.assertEqual((await phone.wait_event("_file_received"))["data"], b"hola")
        self.assertEqual((await asyncio.wait_for(ext.done.get(), 10))["error"], "cancelled")

    @staticmethod
    def phone_offer_count(phone) -> int:
        return sum(1 for m in list(phone.events._queue) if m["type"] == "file_offer")

    async def test_permission_revoked_mid_upload(self):
        phone = await self.paired_phone()
        ext = await self.fake_extension()
        upload = asyncio.create_task(phone.offer_file("grande.bin", os.urandom(20 * 1024 * 1024), pause_at=1_000_000))
        accept = await phone.wait_event("file_accept")
        part = ext.dest / f".sysbridge-{ext.incoming[-1]['transfer_id']}.part"
        while not part.exists() or part.stat().st_size == 0:
            self.assertFalse(upload.done(), accept)
            await asyncio.sleep(0.01)
        await self.set_files_permission(phone, False)
        self.assertEqual(await asyncio.wait_for(upload, 10), {"type": "file_result", "ok": False, "error": "forbidden"})
        done = await asyncio.wait_for(ext.done.get(), 10)
        self.assertEqual((done["ok"], done["error"]), (False, "forbidden"))
        self.assertEqual(list(ext.dest.iterdir()), [])

    async def upload_connected(self, phone) -> None:
        """Espera a que la subida en curso tenga ya su conexión de datos."""
        await phone.wait_event("file_accept")
        while not self.daemon.files.active[phone.state["device_id"]].data.done():
            await asyncio.sleep(0.01)

    async def test_extension_hangs_up_mid_upload(self):
        phone = await self.paired_phone()
        ext = await self.fake_extension()
        upload = asyncio.create_task(phone.offer_file("grande.bin", os.urandom(4 * 1024 * 1024), pause_at=1_000_000))
        await self.upload_connected(phone)
        ext.close()  # p. ej. se reinicia GNOME Shell
        self.assertEqual(await asyncio.wait_for(upload, 10), {"type": "file_result", "ok": False, "error": "cancelled"})

    async def test_daemon_close_mid_upload(self):
        phone = await self.paired_phone()
        await self.fake_extension()
        upload = asyncio.create_task(phone.offer_file("grande.bin", os.urandom(4 * 1024 * 1024), pause_at=1_000_000))
        await self.upload_connected(phone)
        await asyncio.wait_for(self.daemon.close(), 10)
        self.assertEqual(self.daemon.files.tasks, set())
        self.assertIn((await asyncio.wait_for(upload, 10))["type"], ("file_result", "_closed"))

    # --- desbloqueo ---

    async def test_unlock_approved(self):
        await self.paired_phone()
        msgs = await pam_unlock(self.runtime, self.user)
        self.assertEqual(msgs[0]["type"], "pending")
        self.assertEqual(msgs[-1], {"type": "result", "ok": True, "reason": "approved"})

    async def test_unlock_denied(self):
        await self.paired_phone(deny=True)
        msgs = await pam_unlock(self.runtime, self.user)
        self.assertEqual(msgs[-1]["reason"], "denied")
        self.assertFalse(msgs[-1]["ok"])

    async def test_unlock_forged_signature(self):
        phone = await self.paired_phone()
        phone.state["unlock_pem"] = FakePhone.new_state(phone.state["server"])["unlock_pem"]
        msgs = await pam_unlock(self.runtime, self.user)
        self.assertEqual(msgs[-1]["reason"], "denied")

    async def test_unlock_no_phone_is_immediate(self):
        loop = asyncio.get_running_loop()
        t0 = loop.time()
        msgs = await pam_unlock(self.runtime, self.user)
        self.assertEqual(msgs, [{"type": "result", "ok": False, "reason": "unavailable"}])
        self.assertLess(loop.time() - t0, 1)

    @unittest.skipIf(os.geteuid() == 0, "como root el daemon te trata como al sistema (PAM)")
    async def test_unlock_wrong_user(self):
        await self.paired_phone()
        msgs = await pam_unlock(self.runtime, "root")
        self.assertEqual(msgs[-1]["reason"], "user_mismatch")

    async def test_unlock_timeout(self):
        phone = await self.paired_phone()
        phone._task.cancel()  # el móvil no contesta
        msgs = await pam_unlock(self.runtime, self.user, timeout=3)
        self.assertEqual(msgs[-1]["reason"], "timeout")

    async def test_pam_helper_script(self):
        await self.paired_phone()
        env = {**os.environ, "PAM_USER": self.user, "PAM_TYPE": "auth", "PAM_SERVICE": "gdm-password",
               "SYSBRIDGE_PAM_SOCKET": str(self.runtime / "pam.sock"), "SYSBRIDGE_PAM_TIMEOUT": "5"}
        proc = await asyncio.create_subprocess_exec(
            str(ROOT / "pam" / "sysbridge-pam-auth"), env=env, stdout=subprocess.PIPE)
        out, _ = await proc.communicate()
        self.assertEqual(proc.returncode, 0)
        self.assertIn("Confirma con la huella", out.decode())
        # Sin servicio: falla (y PAM seguiría con la contraseña).
        env["SYSBRIDGE_PAM_SOCKET"] = "/nonexistent"
        proc = await asyncio.create_subprocess_exec(str(ROOT / "pam" / "sysbridge-pam-auth"), env=env)
        self.assertEqual(await proc.wait(), 1)

    @unittest.skipIf(os.geteuid() == 0, "como root el daemon te trata como al sistema (PAM)")
    async def test_pam_socket_requires_root(self):
        self.daemon.pam_uids = {0}
        msgs = await pam_unlock(self.runtime, self.user)
        self.assertEqual(msgs[-1]["reason"], "forbidden")


class CleanNameTest(unittest.TestCase):
    def test_clean_name(self):
        from sysbridge.files import clean_name
        self.assertEqual(clean_name("foto.jpg"), "foto.jpg")
        self.assertEqual(clean_name("../../etc/passwd"), "passwd")
        self.assertEqual(clean_name("/abs/ruta/x.pdf"), "x.pdf")
        self.assertEqual(clean_name(".bashrc"), "bashrc")
        self.assertEqual(clean_name("..."), "archivo")
        self.assertEqual(clean_name(""), "archivo")
        self.assertEqual(clean_name("dir/"), "archivo")
        self.assertEqual(clean_name("a\x00b\nc\x7f.txt"), "abc.txt")
        self.assertEqual(clean_name("\ud800a.txt"), "a.txt")  # sustituto suelto: no debe lanzar
        self.assertEqual(clean_name("foto\u202egpj.exe"), "fotogpj.exe")  # RLO
        self.assertEqual(clean_name("a\u2028b"), "ab")
        largo = clean_name("x" * 300 + ".jpg")
        self.assertLessEqual(len(largo.encode()), 200)
        self.assertTrue(largo.endswith(".jpg"))
        enye = clean_name("ñ" * 150 + ".pdf")
        self.assertLessEqual(len(enye.encode()), 200)
        self.assertTrue(enye.endswith(".pdf"))
        enye.encode().decode()  # UTF-8 entero, sin cortar un carácter


if __name__ == "__main__":
    unittest.main()
