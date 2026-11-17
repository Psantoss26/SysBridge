"""Pantalla del móvil en el PC: relé entre el móvil simulado y un panel simulado por stream.sock."""
import asyncio
import json
import os
import struct
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_sysbridge import SysBridgeTest  # noqa: E402

from sysbridge.streams import clean_input  # noqa: E402

HEADER = struct.Struct(">BBQI")
CLIP = (Path(__file__).resolve().parent / "data" / "pantalla.h264").read_bytes()


def nal_units(data: bytes) -> list[bytes]:
    """Parte un H.264 Annex-B en NAL (cada una con su start code)."""
    starts = []
    i = 0
    while (i := data.find(b"\x00\x00\x01", i)) != -1:
        starts.append(i - 1 if i > 0 and data[i - 1] == 0 else i)
        i += 3
    return [data[a:b] for a, b in zip(starts, starts[1:] + [len(data)])]


class Panel:
    def __init__(self, reader, writer):
        self.reader, self.writer = reader, writer

    @classmethod
    async def open(cls, runtime, **msg):
        r, w = await asyncio.open_unix_connection(str(runtime / "stream.sock"))
        p = cls(r, w)
        await p.send({"type": "stream_open", **msg})
        return p

    async def send(self, msg):
        self.writer.write((json.dumps(msg) + "\n").encode())
        await self.writer.drain()

    async def line(self, timeout=10):
        line = await asyncio.wait_for(self.reader.readline(), timeout)
        if not line:
            raise ConnectionError("panel: cerrado")
        return json.loads(line)

    async def packet(self, timeout=10):
        head = await asyncio.wait_for(self.reader.readexactly(HEADER.size), timeout)
        kind, flags, pts, size = HEADER.unpack(head)
        return kind, flags, pts, await asyncio.wait_for(self.reader.readexactly(size), timeout)

    def close(self):
        self.writer.close()


class StreamsTest(SysBridgeTest):
    async def screen_phone(self, **kw):
        return await self.paired_phone(capabilities=("ring", "share", "files", "screen"), **kw)

    async def next_input(self, phone, timeout=10):
        return await asyncio.wait_for(phone.stream_input.get(), timeout)

    async def test_live_relay_and_input(self):
        phone = await self.screen_phone()
        self.assertIn("streams", phone.welcome["capabilities"])
        panel = await Panel.open(self.runtime, max_size=720, fps=30)
        self.assertEqual((await panel.line())["type"], "stream_waiting")
        req = next(e for e in await self.drain_events(phone) if e["type"] == "stream_request")
        self.assertEqual((req["kind"], req["max_size"], req["fps"], req["bitrate"]), ("screen", 720, 30, 6_000_000))
        self.assertEqual((await panel.line())["type"], "stream_started")
        kind, _, _, meta = await panel.packet()
        self.assertEqual((kind, json.loads(meta)["width"]), (0, 720))

        # Vídeo H.264 real, NAL a NAL: llega igual y en orden.
        nals = nal_units(CLIP)
        self.assertGreater(len(nals), 90)
        for i, nal in enumerate(nals):
            key = nal[nal.index(b"\x00\x01") + 2] & 0x1F in (5, 7, 8)
            phone.stream_packet(1, 1 if key else 0, nal, pts=i)
        got = b""
        for _ in nals:
            kind, _, _, data = await panel.packet()
            self.assertEqual(kind, 1)
            got += data
        self.assertEqual(got, CLIP)

        # La entrada se valida: lo que no vale no llega al móvil.
        await panel.send({"type": "input", "kind": "down", "x": 0.5, "y": 0.25, "extra": "fuera"})
        await panel.send({"type": "input", "kind": "down", "x": 2, "y": 0})
        await panel.send({"type": "input", "kind": "key", "key": "rm -rf"})
        await panel.send({"type": "comando", "x": 1})
        await panel.send({"type": "input", "kind": "key", "key": "back"})
        await panel.send({"type": "input", "kind": "text", "text": "hola ñ"})
        self.assertEqual(await self.next_input(phone), {"type": "input", "kind": "down", "x": 0.5, "y": 0.25})
        self.assertEqual(await self.next_input(phone), {"type": "input", "kind": "key", "key": "back"})
        self.assertEqual(await self.next_input(phone), {"type": "input", "kind": "text", "text": "hola ñ"})

        # Cerrar el panel cierra el canal del móvil.
        panel.close()
        self.assertEqual((await self.next_input(phone))["type"], "_stream_closed")
        await self.wait_for(lambda: not self.daemon.streams.active)

    async def test_rejected_on_phone(self):
        phone = await self.screen_phone()
        phone.stream_reply = "disabled"
        panel = await Panel.open(self.runtime)
        self.assertEqual((await panel.line())["type"], "stream_waiting")
        self.assertEqual(await panel.line(), {"type": "stream_error", "error": "disabled"})
        self.assertEqual(await asyncio.wait_for(panel.reader.read(), 5), b"")
        self.assertEqual(self.daemon.streams.active, {})

    async def test_open_errors(self):
        panel = await Panel.open(self.runtime)
        self.assertEqual(await panel.line(), {"type": "stream_error", "error": "not_connected"})
        await self.paired_phone()  # app sin «screen»
        panel = await Panel.open(self.runtime)
        self.assertEqual(await panel.line(), {"type": "stream_error", "error": "unsupported"})
        for bad in ({"kind": "camara"}, {"fps": 500}, {"bitrate": "mucho"}, {"max_size": True}):
            panel = await Panel.open(self.runtime, **bad)
            self.assertEqual(await panel.line(), {"type": "stream_error", "error": "bad_args"}, bad)
        r, w = await asyncio.open_unix_connection(str(self.runtime / "stream.sock"))
        w.write(b'{"type":"otra"}\n')
        self.assertEqual(json.loads(await r.readline()), {"type": "stream_error", "error": "bad_args"})
        w.close()

    async def test_busy_and_timeout(self):
        phone = await self.screen_phone()
        phone.stream_stall = True
        self.daemon.streams.token_ttl = 0.5
        first = await Panel.open(self.runtime)
        self.assertEqual((await first.line())["type"], "stream_waiting")
        second = await Panel.open(self.runtime)
        self.assertEqual(await second.line(), {"type": "stream_error", "error": "busy"})
        self.assertEqual(await first.line(), {"type": "stream_error", "error": "timeout"})
        # El móvil se entera de que ya no hace falta.
        stop = await phone.wait_event("stream_stop")
        self.assertTrue(stop["id"])
        self.assertEqual(self.daemon.streams.active, {})

    async def test_panel_leaves_while_waiting(self):
        phone = await self.screen_phone()
        phone.stream_stall = True
        panel = await Panel.open(self.runtime)
        self.assertEqual((await panel.line())["type"], "stream_waiting")
        panel.close()
        await phone.wait_event("stream_stop")
        await self.wait_for(lambda: not self.daemon.streams.active)

    async def test_phone_disconnects_while_live(self):
        phone = await self.screen_phone()
        panel = await Panel.open(self.runtime)
        await panel.line()
        await panel.line()
        await panel.packet()
        await phone.close()
        kind, _, _, data = await panel.packet()
        self.assertEqual((kind, json.loads(data)), (0, {"error": "not_connected"}))
        self.assertEqual(await asyncio.wait_for(panel.reader.read(), 5), b"")

    async def test_slow_panel_drops_frames_and_asks_keyframe(self):
        phone = await self.screen_phone()
        self.daemon.streams.panel_buffer = 64 * 1024
        panel = await Panel.open(self.runtime)
        await panel.line()
        await panel.line()
        await panel.packet()
        # El panel no lee: el búfer crece, se tiran los no clave y se pide uno clave una sola vez.
        frame = os.urandom(64 * 1024)
        for _ in range(64):
            phone.stream_packet(1, 0, frame)
        await phone.stream_writer.drain()
        self.assertEqual(await self.next_input(phone), {"type": "keyframe"})
        self.assertTrue(phone.stream_input.empty())
        panel.close()

    async def test_bad_token(self):
        phone = await self.screen_phone()
        r, w, _ = await phone._open([phone.host], 64 * 1024)
        w.write(b'{"type":"channel_open","kind":"stream","id":"x","token":"inventado"}\n')
        self.assertEqual(json.loads(await asyncio.wait_for(r.readline(), 10))["code"], "bad_token")
        w.close()
        self.assertEqual(len(self.daemon.failures.fails["127.0.0.1"]), 1)

    # --- ayudas ---

    async def drain_events(self, phone, timeout=10):
        """Espera a que llegue un stream_request y devuelve los eventos vistos hasta él."""
        seen = []
        while not seen or seen[-1]["type"] != "stream_request":
            seen.append(await asyncio.wait_for(phone.events.get(), timeout))
        return seen

    async def wait_for(self, cond, timeout=5):
        loop = asyncio.get_running_loop()
        end = loop.time() + timeout
        while not cond():
            if loop.time() > end:
                self.fail("no se cumplió a tiempo")
            await asyncio.sleep(0.02)


class CleanInputTest(unittest.TestCase):
    def test_clean_input(self):
        ok = [
            ({"type": "input", "kind": "move", "x": 0, "y": 1}, {"type": "input", "kind": "move", "x": 0.0, "y": 1.0}),
            ({"type": "input", "kind": "scroll", "x": 0.5, "y": 0.5, "dy": -0.2},
             {"type": "input", "kind": "scroll", "x": 0.5, "y": 0.5, "dx": 0.0, "dy": -0.2}),
            ({"type": "keyframe", "x": 1}, {"type": "keyframe"}),
            ({"type": "bitrate", "bps": 2_000_000}, {"type": "bitrate", "bps": 2_000_000}),
        ]
        for msg, want in ok:
            self.assertEqual(clean_input(msg), want)
        for bad in ({"type": "input", "kind": "move", "x": float("nan"), "y": 0},
                    {"type": "input", "kind": "move", "x": True, "y": 0},
                    {"type": "input", "kind": "scroll", "x": 0, "y": 0, "dy": 5},
                    {"type": "input", "kind": "text", "text": "x" * 1001},
                    {"type": "input", "kind": "text", "text": ""},
                    {"type": "bitrate", "bps": 10},
                    {"type": "input", "kind": "pinch"}):
            self.assertIsNone(clean_input(bad), bad)


def load_tests(loader, tests, pattern):
    """Solo las pruebas de este archivo: las de la clase base ya corren en test_sysbridge."""
    suite = unittest.TestSuite()
    suite.addTests(StreamsTest(n) for n in loader.getTestCaseNames(StreamsTest) if n in StreamsTest.__dict__)
    suite.addTests(loader.loadTestsFromTestCase(CleanInputTest))
    return suite

if __name__ == "__main__":
    unittest.main()
