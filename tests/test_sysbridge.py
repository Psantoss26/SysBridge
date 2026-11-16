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
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "daemon"))
sys.path.insert(0, str(ROOT / "tools"))

from sysbridge.server import Daemon  # noqa: E402
from fake_phone import FakePhone  # noqa: E402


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

    async def asyncTearDown(self):
        for p in self.phones:
            await p.close()
        await self.daemon.close()
        self.tmp.cleanup()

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
                         {"power": True, "media": True, "share": True, "find": True, "notifications": True,
                          "files": True})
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
        self.assertNotIn(dev_id, self.daemon.notifications)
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

    async def test_unpair(self):
        phone = await self.paired_phone()
        agent = await Agent.open(self.runtime)
        await agent.send({"type": "unpair", "device_id": phone.state["device_id"]})
        self.assertTrue((await agent.wait("unpair_result"))["ok"])
        await phone.wait_event("unpaired")
        self.assertEqual(self.daemon.store.devices, {})
        agent.close()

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
