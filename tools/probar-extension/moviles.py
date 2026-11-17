"""Daemon de desarrollo con dos móviles simulados, para tools/probar-extension/probar.sh."""
import asyncio, os, sys
from pathlib import Path
repo = Path(sys.argv[1]); S = Path(sys.argv[2]); runtime = Path(sys.argv[3])
sys.path[:0] = [str(repo / "daemon"), str(repo / "tools")]
from sysbridge.server import Daemon
from fake_phone import FakePhone

def nal_units(data):
    starts, i = [], 0
    while (i := data.find(b"\x00\x00\x01", i)) != -1:
        starts.append(i - 1 if i > 0 and data[i - 1] == 0 else i)
        i += 3
    return [data[a:b] for a, b in zip(starts, starts[1:] + [len(data)])]


async def loop_clip(phone, clip):
    nals = nal_units(clip)
    while True:
        await asyncio.sleep(0.2)
        if phone.stream_writer is None or phone.stream_writer.is_closing():
            continue
        try:
            for nal in nals:
                t = nal[nal.index(b"\x00\x01") + 2] & 0x1F
                phone.stream_packet(1, 1 if t in (5, 7, 8) else 0, nal)
                if t in (1, 5):  # un fotograma
                    await phone.stream_writer.drain()
                    await asyncio.sleep(1 / 30)
        except (ConnectionError, OSError, AttributeError):
            pass


async def main():
    d = Daemon(owner=os.environ["USER"], state_dir=S / "dstate", runtime_dir=runtime, port=52626, bind="127.0.0.1",
               pam_uids={os.getuid()})
    await d.start()
    phones = []
    clip = (repo / "tests/data/pantalla.h264").read_bytes()
    for name, batt in (("Pixel 9", 77), ("Galaxy Tab", 31)):
        uri = d.pairing.start()["uri"]
        # El Pixel comparte pantalla: manda el clip de prueba en bucle a 30 fps.
        p = FakePhone(quiet=True, capabilities=("ring", "share", "files", "screen") if name == "Pixel 9"
                      else ("ring", "share", "files"))
        await p.pair(uri, name=name)
        await p.login("127.0.0.1")
        await p.send({"type": "phone_state", "battery": batt, "charging": batt > 50, "network": "wifi"})
        phones.append(p)
    # El segundo se rebautiza en el PC para que se vea el cambio de nombre.
    await phones[0].send({"type": "notification", "key": "k1", "app": "org.telegram.messenger", "app_name": "Telegram",
                          "title": "Ana", "text": "¿Vienes luego?", "actions": [{"index": 0, "title": "Responder", "reply": True}]})
    asyncio.create_task(loop_clip(phones[0], clip))
    print("listo", flush=True)
    while True:
        await asyncio.sleep(15)
        for p in phones:
            await p.send({"type": "ping", "t": 0})

asyncio.run(main())
