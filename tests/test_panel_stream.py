"""El cliente de stream del panel (hilos + GLib) contra el daemon real y el móvil simulado."""
import asyncio
import importlib
import json
import os
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "desktop"))
from test_streams import CLIP, StreamsTest, nal_units  # noqa: E402


class PanelStreamTest(StreamsTest):
    async def asyncSetUp(self):
        await super().asyncSetUp()
        os.environ["SYSBRIDGE_RUNTIME_DIR"] = str(self.runtime)
        from sysbridge_panel import client, stream
        importlib.reload(client)
        self.stream = importlib.reload(stream)
        from gi.repository import GLib
        self.ctx = GLib.MainContext.default()

    async def pump(self, cond, timeout=10):
        """Mueve el bucle de GLib (donde llegan los callbacks) hasta que se cumpla `cond`."""
        loop = asyncio.get_running_loop()
        end = loop.time() + timeout
        while not cond():
            while self.ctx.pending():
                self.ctx.iteration(False)
            if loop.time() > end:
                self.fail("no llegó a tiempo")
            await asyncio.sleep(0.01)

    async def test_client_receives_video_and_sends_input(self):
        phone = await self.screen_phone()
        states, metas, ends, video = [], [], [], []
        c = self.stream.StreamClient(None, "fluido", states.append, metas.append, video.append, ends.append)
        c.start()
        await self.pump(lambda: "live" in states)
        req = next(e for e in await self.drain_events(phone) if e["type"] == "stream_request")
        self.assertEqual((req["max_size"], req["bitrate"]), (720, 3_000_000))
        await self.pump(lambda: metas)
        self.assertTrue(metas[0]["control"])
        for nal in nal_units(CLIP):
            phone.stream_packet(1, 0, nal)
        await phone.stream_writer.drain()
        await self.pump(lambda: b"".join(video) == CLIP)

        c.send({"type": "input", "kind": "key", "key": "home"})
        self.assertEqual(await self.next_input(phone), {"type": "input", "kind": "key", "key": "home"})

        # El móvil deja de compartir: el panel se entera.
        phone.stream_writer.close()
        await self.pump(lambda: ends)
        self.assertEqual(ends, ["cancelled"])

    async def test_client_error_and_stop(self):
        phone = await self.screen_phone()
        phone.stream_reply = "denied"
        ends = []
        c = self.stream.StreamClient(None, "equilibrado", lambda s: None, lambda m: None, lambda d: None, ends.append)
        c.start()
        await self.pump(lambda: ends)
        self.assertEqual(ends, ["denied"])
        self.assertIn("rechazó", self.stream.error_text("denied"))
        await phone.wait_event("stream_request")

        # Parar a propósito no cuenta como error, y el móvil se entera.
        phone.stream_reply = None
        phone.stream_stall = True
        ends.clear()
        c = self.stream.StreamClient(None, "equilibrado", lambda s: None, lambda m: None, lambda d: None, ends.append)
        c.start()
        await phone.wait_event("stream_request")
        c.stop()
        await self.pump(lambda: ends)
        self.assertEqual(ends, [None])
        await phone.wait_event("stream_stop")

    async def test_stop_right_after_start(self):
        await self.screen_phone()
        ends = []
        c = self.stream.StreamClient(None, "equilibrado", lambda s: None, lambda m: None, lambda d: None, ends.append)
        c.stop()  # antes de que el hilo llegue a conectar
        c.start()
        await self.pump(lambda: ends)
        self.assertEqual(ends, [None])
        await self.wait_for(lambda: not self.daemon.streams.active)


def load_tests(loader, tests, pattern):
    suite = unittest.TestSuite()
    suite.addTests(PanelStreamTest(n) for n in loader.getTestCaseNames(PanelStreamTest)
                   if n in PanelStreamTest.__dict__)
    return suite


if __name__ == "__main__":
    unittest.main()
