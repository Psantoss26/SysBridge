"""Daemon de desarrollo con dos móviles simulados, para tools/probar-extension/probar.sh."""
import asyncio, os, sys
from pathlib import Path
repo = Path(sys.argv[1]); S = Path(sys.argv[2]); runtime = Path(sys.argv[3])
sys.path[:0] = [str(repo / "daemon"), str(repo / "tools")]
from sysbridge.server import Daemon
from fake_phone import FakePhone

async def main():
    d = Daemon(owner=os.environ["USER"], state_dir=S / "dstate", runtime_dir=runtime, port=52626, bind="127.0.0.1",
               pam_uids={os.getuid()})
    await d.start()
    phones = []
    for name, batt in (("Pixel 9", 77), ("Galaxy Tab", 31)):
        uri = d.pairing.start()["uri"]
        p = FakePhone(quiet=True)
        await p.pair(uri, name=name)
        await p.login("127.0.0.1")
        await p.send({"type": "phone_state", "battery": batt, "charging": batt > 50, "network": "wifi"})
        phones.append(p)
    # El segundo se rebautiza en el PC para que se vea el cambio de nombre.
    await phones[0].send({"type": "notification", "key": "k1", "app": "org.telegram.messenger", "app_name": "Telegram",
                          "title": "Ana", "text": "¿Vienes luego?", "actions": [{"index": 0, "title": "Responder", "reply": True}]})
    print("listo", flush=True)
    while True:
        await asyncio.sleep(15)
        for p in phones:
            await p.send({"type": "ping", "t": 0})

asyncio.run(main())
