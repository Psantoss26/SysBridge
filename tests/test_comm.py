"""Fase 3: peticiones PC → móvil (SMS, contactos), eventos del móvil y portapapeles automático."""
import asyncio
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_control import ControlTest  # noqa: E402
from test_sysbridge import Agent  # noqa: E402

from sysbridge.rpc import clean_params  # noqa: E402


class CommTest(ControlTest):
    async def sms_phone(self, **kw):
        return await self.paired_phone(capabilities=("ring", "share", "files", "sms", "contacts", "clipboard"), **kw)

    async def request(self, agent, method, params=None, rid="r1", **extra):
        await agent.send({"type": "phone_request", "rid": rid, "method": method, "params": params or {}, **extra})
        return await agent.wait("phone_response")

    async def test_request_roundtrip(self):
        phone = await self.sms_phone()
        seen = []

        def handler(method, params):
            seen.append((method, params))
            if method == "sms_threads":
                return True, {"threads": [{"thread_id": 7, "address": "+34600000000", "snippet": "hola"}]}
            return False, "no_permission"
        phone.rpc_handler = handler
        cli = await Agent.open(self.runtime)
        r = await self.request(cli, "sms_threads", {"limit": 5, "raro": 1})
        self.assertEqual((r["rid"], r["ok"], r["data"]["threads"][0]["thread_id"]), ("r1", True, 7))
        self.assertEqual(seen[0], ("sms_threads", {"limit": 5}))
        r = await self.request(cli, "contacts_search", {"query": "ana"}, rid="r2")
        self.assertEqual((r["rid"], r["ok"], r["error"]), ("r2", False, "no_permission"))
        cli.writer.close()

    async def test_request_errors(self):
        cli = await Agent.open(self.runtime)
        self.assertEqual((await self.request(cli, "sms_threads"))["error"], "not_connected")
        old = await self.paired_phone()  # sin «sms»
        self.assertEqual((await self.request(cli, "sms_threads"))["error"], "unsupported")
        self.assertEqual((await self.request(cli, "borrar_todo"))["error"], "bad_args")
        phone = await self.sms_phone()
        self.assertEqual((await self.request(cli, "sms_send", {"address": "1", "body": ""}))["error"], "bad_args")
        self.assertEqual((await self.request(cli, "sms_messages", {}))["error"], "bad_args")
        await self.set_permission(phone, "sms", False)
        self.assertEqual((await self.request(cli, "sms_threads"))["error"], "forbidden")
        await self.set_permission(phone, "sms", True)
        # El móvil no contesta: se rinde a los 15 s (aquí, más corto).
        phone.rpc_handler = None
        import sysbridge.rpc as rpc
        old_timeout, rpc.TIMEOUT = rpc.TIMEOUT, 0.3
        try:
            self.assertEqual((await self.request(cli, "sms_threads"))["error"], "timeout")
        finally:
            rpc.TIMEOUT = old_timeout
        # Varios móviles con SMS: hay que decir cuál.
        await self.sms_phone()
        self.assertEqual((await self.request(cli, "sms_threads"))["error"], "ambiguous")
        r = await self.request(cli, "sms_threads", device_id=old.state["device_id"])
        self.assertEqual(r["error"], "unsupported")
        cli.writer.close()

    async def test_disconnect_answers_pending(self):
        phone = await self.sms_phone()
        phone.rpc_handler = None
        cli = await Agent.open(self.runtime)
        await cli.send({"type": "phone_request", "rid": "x", "method": "sms_threads"})
        await phone.wait_event("rpc")
        await phone.close()
        self.assertEqual((await cli.wait("phone_response"))["error"], "not_connected")
        cli.writer.close()

    async def test_sms_event_reaches_agents(self):
        phone = await self.sms_phone()
        cli = await Agent.open(self.runtime)
        await cli.send({"type": "status"})
        await cli.wait("status")
        await phone.send({"type": "phone_event", "event": "sms_received",
                          "data": {"thread_id": 7, "address": "+34600", "body": "¿Vienes?"}})
        ev = await cli.wait("phone_event")
        self.assertEqual((ev["event"], ev["data"]["body"], ev["device_id"]), ("sms_received", "¿Vienes?", phone.state["device_id"]))
        await phone.send({"type": "phone_event", "event": "borrar", "data": {}})
        await self.set_permission(phone, "sms", False)
        await phone.send({"type": "phone_event", "event": "sms_received", "data": {"body": "oculto"}})
        await self.no_message(cli, "phone_event")
        cli.writer.close()

    async def test_camera_stream_needs_capability_and_permission(self):
        import json
        phone = await self.paired_phone(capabilities=("ring", "screen", "camera"))

        async def open_(**msg):
            r, w = await asyncio.open_unix_connection(str(self.runtime / "stream.sock"))
            w.write((json.dumps({"type": "stream_open", **msg}) + "\n").encode())
            line = json.loads(await asyncio.wait_for(r.readline(), 5))
            w.close()
            return line
        self.assertEqual((await open_(kind="camera", facing="sideways"))["error"], "bad_args")
        phone.stream_reply = "denied"
        self.assertEqual((await open_(kind="camera", facing="front"))["type"], "stream_waiting")
        req = await phone.wait_event("stream_request")
        self.assertEqual((req["kind"], req["facing"]), ("camera", "front"))
        await self.set_permission(phone, "camera", False)
        self.assertEqual((await open_(kind="camera"))["error"], "forbidden")
        old = await self.paired_phone()  # sin cámara
        self.assertEqual((await open_(kind="camera", device_id=old.state["device_id"]))["error"], "unsupported")

    async def test_clipboard_to_phones(self):
        phone = await self.sms_phone()
        old = await self.paired_phone()  # sin «clipboard»
        ext = await self.extension()
        await ext.send({"type": "clipboard", "text": "copiado en el PC"})
        self.assertEqual((await phone.wait_event("clipboard"))["text"], "copiado en el PC")
        await self.set_permission(phone, "clipboard_sync", False)
        await ext.send({"type": "clipboard", "text": "otra cosa"})
        await asyncio.sleep(0.3)
        types = []
        while not phone.events.empty():
            types.append(phone.events.get_nowait()["type"])
        self.assertNotIn("clipboard", types)
        self.assertTrue(all(e["type"] != "clipboard" for e in list(old.events._queue)))
        # Solo la extensión puede mandarlo.
        cli = await Agent.open(self.runtime)
        await self.set_permission(phone, "clipboard_sync", True)
        await cli.send({"type": "clipboard", "text": "desde la CLI"})
        await asyncio.sleep(0.3)
        self.assertTrue(all(e["type"] != "clipboard" for e in list(phone.events._queue)))
        cli.writer.close()


class PhoneStateTest(CommTest):
    async def test_extended_state_and_dnd(self):
        phone = await self.paired_phone(capabilities=("ring", "dnd"))
        old = await self.paired_phone()
        cli = await Agent.open(self.runtime)
        await phone.send({"type": "phone_state", "battery": 50, "charging": True, "storage_free": 10_000,
                          "storage_total": 64_000, "battery_temp": 31.5, "signal": 3, "dnd": True,
                          "raro": "x", "network": "w" * 100, "signal_text": 4})
        # El primer status es el de al conectar: se espera al que ya trae el estado nuevo.
        while True:
            st = await cli.wait("status")
            dev = next(d for d in st["devices"] if d["id"] == phone.state["device_id"])
            if dev["phone"]:
                break
        self.assertEqual(dev["phone"], {"battery": 50, "charging": True, "network": "w" * 64, "storage_free": 10_000,
                                        "storage_total": 64_000, "battery_temp": 31.5, "signal": 3, "dnd": True})
        ext = await self.extension()
        await ext.send({"type": "dnd", "on": True})
        self.assertEqual(await phone.wait_event("dnd"), {"type": "dnd", "on": True})
        await asyncio.sleep(0.2)
        self.assertTrue(all(e["type"] != "dnd" for e in list(old.events._queue)))
        cli.writer.close()


class CliTest(CommTest):
    async def test_cli_sms_and_files(self):
        phone = await self.paired_phone(capabilities=("ring", "sms", "fs"))
        sent = []

        def handler(method, params):
            if method == "sms_threads":
                return True, {"threads": [{"thread_id": 7, "address": "+34600", "name": "Ana", "snippet": "hola",
                                           "date": 1794931200000, "unread": 2}]}
            if method == "sms_messages":
                return True, {"messages": [{"body": "¿Vienes?", "address": "+34600", "date": 1794931200000, "out": False}]}
            if method == "sms_send":
                sent.append(params)
                return True, {}
            if method == "fs_list":
                return True, {"entries": [{"name": "DCIM", "dir": True}, {"name": "a.pdf", "dir": False, "size": 4096}]}
            return False, "disabled"
        phone.rpc_handler = handler
        code, out, err = await self.run_cli("sms")
        self.assertEqual(code, 0, err)
        self.assertIn("[7]", out)
        self.assertIn("Ana (2 sin leer): hola", out)
        code, out, _ = await self.run_cli("sms", "leer", "7")
        self.assertIn("+34600: ¿Vienes?", out)
        code, out, _ = await self.run_cli("sms", "enviar", "+34600", "voy", "ahora")
        self.assertEqual((code, sent), (0, [{"address": "+34600", "body": "voy ahora"}]))
        code, out, _ = await self.run_cli("archivos")
        self.assertIn("DCIM/", out)
        self.assertIn("a.pdf  (4 KB)", out)
        code, out, err = await self.run_cli("traer", "a.pdf")
        self.assertEqual(code, 1)
        self.assertIn("apagado en el móvil", err)


class CleanParamsTest(unittest.TestCase):
    def test_clean_params(self):
        self.assertEqual(clean_params("sms_threads", None), {"limit": 50})
        self.assertEqual(clean_params("sms_messages", {"thread_id": 3, "before": 99}), {"thread_id": 3, "limit": 50, "before": 99})
        self.assertIsNone(clean_params("sms_messages", {"thread_id": "3"}))
        self.assertIsNone(clean_params("sms_threads", {"limit": 1000}))
        self.assertEqual(clean_params("sms_send", {"address": " +34 600 ", "body": "hola"}), {"address": "+34 600", "body": "hola"})
        self.assertIsNone(clean_params("sms_send", {"address": "x", "body": "y" * 2001}))
        self.assertIsNone(clean_params("contacts_search", {"query": "  "}))
        self.assertEqual(clean_params("fs_list", {}), {"path": ""})
        self.assertEqual(clean_params("fs_list", {"path": "/DCIM//Camera/./"}), {"path": "DCIM/Camera"})
        self.assertIsNone(clean_params("fs_list", {"path": "DCIM/../../data"}))
        self.assertIsNone(clean_params("fs_delete", {"path": ""}))  # nunca la raíz
        self.assertEqual(clean_params("fs_rename", {"path": "a.txt", "name": "b.txt"}), {"path": "a.txt", "name": "b.txt"})
        for bad in ("x/y", "..", "", "a\x00"):
            self.assertIsNone(clean_params("fs_rename", {"path": "a.txt", "name": bad}), bad)
        self.assertEqual(clean_params("gallery_recent", {"before": 5}), {"limit": 30, "before": 5})
        self.assertIsNone(clean_params("gallery_get", {"id": "7"}))


def load_tests(loader, tests, pattern):
    suite = unittest.TestSuite()
    suite.addTests(CommTest(n) for n in loader.getTestCaseNames(CommTest) if n in CommTest.__dict__)
    suite.addTests(PhoneStateTest(n) for n in loader.getTestCaseNames(PhoneStateTest) if n in PhoneStateTest.__dict__)
    suite.addTests(CliTest(n) for n in loader.getTestCaseNames(CliTest) if n in CliTest.__dict__)
    suite.addTests(loader.loadTestsFromTestCase(CleanParamsTest))
    return suite


if __name__ == "__main__":
    unittest.main()
