"""Peticiones al móvil desde el cliente del panel (hilos + GLib), contra el daemon real."""
import importlib
import os
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "desktop"))
from test_panel_stream import PanelStreamTest  # noqa: E402


class PanelRpcTest(PanelStreamTest):
    async def asyncSetUp(self):
        await super().asyncSetUp()
        from sysbridge_panel import client
        self.client_mod = importlib.reload(client)

    async def test_request_roundtrip_and_disconnect(self):
        phone = await self.paired_phone(capabilities=("ring", "sms"))
        phone.rpc_handler = lambda m, p: (True, {"threads": [{"thread_id": 1, "address": "+34", "snippet": p}]})
        c = self.client_mod.AgentClient(lambda m: None, lambda: None, lambda: None)
        c.start()
        await self.pump(lambda: c.connected)
        got = []
        c.request("sms_threads", {"limit": 3}, None, got.append)
        await self.pump(lambda: got)
        self.assertTrue(got[0]["ok"])
        self.assertEqual(got[0]["data"]["threads"][0]["snippet"], {"limit": 3})
        # Errores del daemon y del móvil llegan igual.
        c.request("borrar", {}, None, got.append)
        await self.pump(lambda: len(got) == 2)
        self.assertEqual(got[1]["error"], "bad_args")
        # Sin servicio: las pendientes se contestan con no_service.
        phone.rpc_handler = None
        c.request("sms_threads", {}, None, got.append)
        await self.daemon.close()
        await self.pump(lambda: len(got) == 3)
        self.assertEqual(got[2]["error"], "no_service")
        c.stop()


def load_tests(loader, tests, pattern):
    suite = unittest.TestSuite()
    suite.addTests(PanelRpcTest(n) for n in loader.getTestCaseNames(PanelRpcTest) if n in PanelRpcTest.__dict__)
    return suite


if __name__ == "__main__":
    unittest.main()
