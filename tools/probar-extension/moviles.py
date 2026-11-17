"""Daemon de desarrollo con dos móviles simulados, para tools/probar-extension/probar.sh."""
import asyncio
import json
import os, os, sys
from pathlib import Path
repo = Path(sys.argv[1]); S = Path(sys.argv[2]); runtime = Path(sys.argv[3])
sys.path[:0] = [str(repo / "daemon"), str(repo / "tools")]
from sysbridge.server import Daemon
from fake_phone import FakePhone

NOW = 1794931200000  # 17/11/2026 a las 13:20 (ms)
THREADS = [
    {"thread_id": 1, "address": "+34600111222", "name": "Ana García", "snippet": "¿Vienes a cenar el viernes?", "date": NOW - 300000, "unread": 2, "out": False},
    {"thread_id": 2, "address": "+34600333444", "name": "Luis", "snippet": "Te paso el PDF ahora", "date": NOW - 7200000, "unread": 0, "out": True},
    {"thread_id": 3, "address": "22333", "snippet": "Tu código de verificación es 482913", "date": NOW - 90000000, "unread": 0, "out": False},
]
MESSAGES = [
    {"id": 1, "address": "+34600111222", "body": "Hola! Qué tal el viaje?", "date": NOW - 4000000, "out": False, "read": True},
    {"id": 2, "address": "+34600111222", "body": "Genial, ya en casa. Mañana te cuento con calma", "date": NOW - 3900000, "out": True, "read": True},
    {"id": 3, "address": "+34600111222", "body": "Vale 😊", "date": NOW - 3800000, "out": False, "read": True},
    {"id": 4, "address": "+34600111222", "body": "¿Vienes a cenar el viernes?", "date": NOW - 300000, "out": False, "read": False},
]


def _thumb(color):
    """Miniatura JPEG en base64 de un color (para no depender de fotos reales)."""
    import base64
    import io
    from PIL import Image, ImageDraw
    im = Image.new("RGB", (256, 256), color)
    d = ImageDraw.Draw(im)
    d.ellipse((60, 60, 196, 196), fill=tuple(min(255, c + 60) for c in color))
    buf = io.BytesIO()
    im.save(buf, "JPEG", quality=70)
    return base64.b64encode(buf.getvalue()).decode()


DIRS = {
    "": [{"name": n, "dir": True, "size": 0, "mtime": NOW} for n in ("Alarms", "DCIM", "Documents", "Download", "Music", "Pictures")],
    "DCIM": [{"name": "Camera", "dir": True, "size": 0, "mtime": NOW}],
    "Download": [
        {"name": "SysBridge", "dir": True, "size": 0, "mtime": NOW},
        {"name": "billete-tren.pdf", "dir": False, "size": 182000, "mtime": NOW - 86400000, "mime": "application/pdf"},
        {"name": "captura.png", "dir": False, "size": 912000, "mtime": NOW - 3600000, "mime": "image/png"},
        {"name": "notas.txt", "dir": False, "size": 2300, "mtime": NOW - 600000, "mime": "text/plain"},
    ],
}
COLORS = [(52, 101, 164), (78, 154, 6), (196, 160, 0), (206, 92, 0), (117, 80, 123), (204, 0, 0), (32, 74, 135), (78, 154, 6), (143, 89, 2)]


def sms_demo(method, params):
    if method == "fs_list":
        return (True, {"entries": DIRS[params["path"]]}) if params["path"] in DIRS else (False, "not_found")
    if method == "fs_thumb":
        return True, {"jpeg": _thumb((206, 92, 0))}
    if method in ("fs_get", "gallery_get", "fs_rename", "fs_delete"):
        print("FASE4", method, params, flush=True)
        return True, {}
    if method == "gallery_recent":
        return True, {"items": [{"id": i, "name": f"IMG_{i}.jpg", "date": NOW - i * 3600000, "mime": "image/jpeg",
                                 "size": 2_000_000, "video": i == 2, "thumb": _thumb(c)} for i, c in enumerate(COLORS)]}
    if method == "sms_threads":
        return True, {"threads": THREADS}
    if method == "sms_messages":
        return True, {"messages": MESSAGES if params["thread_id"] == 1 else []}
    if method == "sms_send":
        print("FASE3 sms_send", params, flush=True)
        return True, {}
    if method == "contacts_search":
        return True, {"contacts": [{"name": "Ana García", "numbers": ["+34600111222"]}]}
    return False, "unsupported"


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


async def fase5(d, phones):
    """No molestar en los dos sentidos y, al irse los móviles, el bloqueo por proximidad."""
    while d.extension() is None:
        await asyncio.sleep(0.2)
    await asyncio.sleep(6)
    await phones[0].send({"type": "phone_state", "battery": 70, "charging": False, "dnd": True})
    print("FASE5 móvil en no molestar", flush=True)
    try:
        ev = await phones[0].wait_event("dnd", timeout=10)
        print("FASE5 dnd desde el PC", ev, flush=True)
    except asyncio.TimeoutError:
        print("FASE5 dnd desde el PC NO LLEGÓ", flush=True)
    for p in phones:
        await p.close()
    print("FASE5 móviles desconectados", flush=True)


async def main():
    d = Daemon(owner=os.environ["USER"], state_dir=S / "dstate", runtime_dir=runtime, port=52626, bind="127.0.0.1",
               pam_uids={os.getuid()})
    await d.start()
    phones = []
    clip = (repo / "tests/data/pantalla.h264").read_bytes()
    for name, batt in (("Pixel 9", 77), ("Galaxy Tab", 31)):
        uri = d.pairing.start()["uri"]
        # El Pixel comparte pantalla: manda el clip de prueba en bucle a 30 fps.
        p = FakePhone(quiet=True, capabilities=("ring", "share", "files", "screen", "clipboard", "sms", "contacts", "fs", "gallery", "camera", "dnd") if name == "Pixel 9"
                      else ("ring", "share", "files"))
        await p.pair(uri, name=name)
        await p.login("127.0.0.1")
        await p.send({"type": "phone_state", "battery": batt, "charging": batt > 50, "network": "wifi"})
        phones.append(p)
    # El segundo se rebautiza en el PC para que se vea el cambio de nombre.
    await phones[0].send({"type": "notification", "key": "k1", "app": "org.telegram.messenger", "app_name": "Telegram",
                          "title": "Ana", "text": "¿Vienes luego?", "actions": [{"index": 0, "title": "Responder", "reply": True}]})
    asyncio.create_task(loop_clip(phones[0], clip))
    phones[0].rpc_handler = sms_demo
    if os.environ.get("SB_FASE2"):
        asyncio.create_task(fase2(d, phones[0]))
    if os.environ.get("SB_FASE5"):
        asyncio.create_task(fase5(d, phones))
    if os.environ.get("SB_FASE3"):
        asyncio.create_task(fase3(d, phones[0]))
    print("listo", flush=True)
    while True:
        await asyncio.sleep(15)
        for p in phones:
            try:
                await p.send({"type": "ping", "t": 0})
            except (ConnectionError, OSError, AttributeError):
                pass  # un móvil que la prueba desconectó a propósito

asyncio.run(main())
