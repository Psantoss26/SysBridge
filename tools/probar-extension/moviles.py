"""Daemon de desarrollo con dos móviles simulados, para tools/probar-extension/probar.sh."""
import asyncio
import json
import os, os, sys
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


async def fase2(d, phone):
    """Comprobaciones de la fase 2 contra la extensión de verdad (resultados en este log)."""
    import psutil
    import subprocess
    while d.extension() is None:
        await asyncio.sleep(0.2)
    await asyncio.sleep(8)  # que el Shell y la extensión estén del todo
    print("FASE2 ratón", flush=True)
    for _ in range(5):
        await phone.send({"type": "pc_input", "kind": "move", "dx": 40, "dy": 30})
        await asyncio.sleep(0.05)
    await asyncio.sleep(1)
    print("FASE2 multimedia", flush=True)
    await phone.send({"type": "subscribe", "topics": ["media"]})
    try:
        st = await phone.wait_event("media_state", timeout=5)
        print("FASE2 media_state", json.dumps(st)[:200], flush=True)
    except asyncio.TimeoutError:
        print("FASE2 media_state NO LLEGÓ", flush=True)
    print("FASE2 macros", flush=True)
    for _ in range(25):
        if d.macros.items:
            break
        await asyncio.sleep(0.2)
    print("FASE2 lista", d.macros.items, flush=True)
    print("FASE2 macro_run", await phone.command("macro_run", {"id": "prueba"}), flush=True)
    print("FASE2 macro_run mala", await phone.command("macro_run", {"id": "nada"}), flush=True)
    sleeper = subprocess.Popen(["sleep", "300"])
    started = round(psutil.Process(sleeper.pid).create_time())
    print("FASE2 kill otro", await phone.command("process_kill", {"pid": sleeper.pid, "name": "sleep", "started": started - 100}), flush=True)
    print("FASE2 kill", await phone.command("process_kill", {"pid": sleeper.pid, "name": "sleep", "started": started}), flush=True)
    await asyncio.sleep(0.5)
    print("FASE2 sleep terminado", sleeper.poll(), flush=True)
    print("FASE2 power", await phone.command("power", {"action": "reboot"}), flush=True)
    print("FASE2 power otra", await phone.command("power", {"action": "poweroff"}), flush=True)
    print("FASE2 fin", flush=True)


async def fase3(d, phone):
    """Portapapeles: lo que copia el PC llega; lo que manda el móvil no vuelve."""
    while d.extension() is None:
        await asyncio.sleep(0.2)
    got = []
    t0 = asyncio.get_running_loop().time()
    while asyncio.get_running_loop().time() - t0 < 14:
        try:
            ev = await phone.wait_event("clipboard", timeout=1)
            got.append(ev["text"])
            print("FASE3 clipboard", ev["text"], flush=True)
            if ev["text"] == "copiado en el PC":
                print("FASE3 mando desde el móvil", await phone.command("clipboard_set", {"text": "desde el móvil"}), flush=True)
        except asyncio.TimeoutError:
            pass
    print("FASE3 eco", "desde el móvil" in got, flush=True)
    print("FASE3 fin", flush=True)


async def main():
    d = Daemon(owner=os.environ["USER"], state_dir=S / "dstate", runtime_dir=runtime, port=52626, bind="127.0.0.1",
               pam_uids={os.getuid()})
    await d.start()
    phones = []
    clip = (repo / "tests/data/pantalla.h264").read_bytes()
    for name, batt in (("Pixel 9", 77), ("Galaxy Tab", 31)):
        uri = d.pairing.start()["uri"]
        # El Pixel comparte pantalla: manda el clip de prueba en bucle a 30 fps.
        p = FakePhone(quiet=True, capabilities=("ring", "share", "files", "screen", "clipboard") if name == "Pixel 9"
                      else ("ring", "share", "files"))
        await p.pair(uri, name=name)
        await p.login("127.0.0.1")
        await p.send({"type": "phone_state", "battery": batt, "charging": batt > 50, "network": "wifi"})
        phones.append(p)
    # El segundo se rebautiza en el PC para que se vea el cambio de nombre.
    await phones[0].send({"type": "notification", "key": "k1", "app": "org.telegram.messenger", "app_name": "Telegram",
                          "title": "Ana", "text": "¿Vienes luego?", "actions": [{"index": 0, "title": "Responder", "reply": True}]})
    asyncio.create_task(loop_clip(phones[0], clip))
    if os.environ.get("SB_FASE2"):
        asyncio.create_task(fase2(d, phones[0]))
    if os.environ.get("SB_FASE3"):
        asyncio.create_task(fase3(d, phones[0]))
    print("listo", flush=True)
    while True:
        await asyncio.sleep(15)
        for p in phones:
            await p.send({"type": "ping", "t": 0})

asyncio.run(main())
