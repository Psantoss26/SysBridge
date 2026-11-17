#!/usr/bin/env python3
"""Móvil simulado para probar sysbridged sin la app: empareja, se autentica, recibe métricas
y aprueba (o rechaza) los desbloqueos firmando con una clave software.

  fake_phone.py pair 'sysbridge://pair?…'     # empareja y se queda conectado
  fake_phone.py run                         # vuelve a conectar con el emparejado guardado
  fake_phone.py run --deny                  # rechaza los desbloqueos
  fake_phone.py command lock                # envía una orden al PC
"""

import argparse
import asyncio
import base64
import hashlib
import json
import select
import ssl
import struct
import sys
import urllib.parse
import uuid
from pathlib import Path

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

STATE = Path(__file__).with_name(".fake_phone.json")


def b64(data: bytes) -> str:
    return base64.b64encode(data).decode()


def spki(key) -> str:
    return b64(key.public_key().public_bytes(serialization.Encoding.DER,
                                             serialization.PublicFormat.SubjectPublicKeyInfo))


def sign(key, message: bytes) -> str:
    return b64(key.sign(message, ec.ECDSA(hashes.SHA256())))


def parse_pair_uri(uri: str) -> dict:
    u = urllib.parse.urlparse(uri)
    if u.scheme != "sysbridge" or u.netloc != "pair":
        raise ValueError("no es un enlace de emparejado")
    q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items()}
    return {"server_id": q["id"], "name": q.get("n"), "user": q.get("u"), "port": int(q["p"]),
            "fingerprint": q["fp"], "token": q["t"], "hosts": [h for h in q.get("h", "").split(",") if h]}


class FakePhone:
    def __init__(self, state: dict | None = None, *, deny: bool = False, quiet: bool = False,
                 capabilities=("ring", "share", "files")):
        self.state = state or {}
        self.capabilities = list(capabilities)
        self.deny = deny
        self.quiet = quiet
        self.reader = self.writer = None
        self.welcome = None
        self.use_channels = False  # abrir las conexiones de datos con channel_open (si el PC lo admite)
        self.metrics: list[dict] = []
        self.events: asyncio.Queue = asyncio.Queue()
        self._results: dict[str, asyncio.Future] = {}
        self._task = None
        self.host = None
        # Archivos que ofrece el PC: rechazarlos con este error, no abrir la conexión de datos, o dejar
        # de leer tras n bytes (hasta que el PC corte).
        self.reject_files: str | None = None
        self.stall_files = False
        self.pause_download_at: int | None = None
        self._downloads: set[asyncio.Task] = set()
        self._offers: dict[str, asyncio.Future] = {}  # id → file_accept o file_reject del PC
        self.last_offer_id: str | None = None
        # Pantalla: con `stream_reply` se rechaza con ese error; si no, se abre el canal y se mandan
        # `stream_packets` [(tipo, flags, bytes)]. Lo que el PC mande por el canal va a `stream_input`.
        self.stream_reply: str | None = None
        self.stream_stall = False
        self.stream_packets: list[tuple[int, int, bytes]] = [
            (0, 0, json.dumps({"codec": "h264", "width": 720, "height": 1600, "control": True}).encode())]
        self.stream_input: asyncio.Queue = asyncio.Queue()
        self.stream_writer = None
        self._stream_task = None
        # Peticiones del PC (`rpc`): función (method, params) → (ok, data_o_error). None = no contesta.
        self.rpc_handler = lambda method, params: (False, "unsupported")

    # claves
    @property
    def identity(self):
        return serialization.load_pem_private_key(self.state["identity_pem"].encode(), None)

    @property
    def unlock(self):
        return serialization.load_pem_private_key(self.state["unlock_pem"].encode(), None)

    @staticmethod
    def new_state(pair: dict) -> dict:
        def pem(k):
            return k.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                   serialization.NoEncryption()).decode()
        return {"device_id": str(uuid.uuid4()), "server": pair,
                "identity_pem": pem(ec.generate_private_key(ec.SECP256R1())),
                "unlock_pem": pem(ec.generate_private_key(ec.SECP256R1()))}

    def log(self, *a):
        if not self.quiet:
            print("[móvil]", *a, flush=True)

    async def _open(self, hosts, limit):
        srv = self.state["server"]
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE  # se fija la huella a mano, como hará la app
        last = None
        for h in hosts:
            try:
                reader, writer = await asyncio.wait_for(
                    asyncio.open_connection(h, srv["port"], ssl=ctx, limit=limit), 5)
                break
            except OSError as e:
                last = e
        else:
            raise ConnectionError(f"no se pudo conectar: {last}")
        der = writer.get_extra_info("ssl_object").getpeercert(binary_form=True)
        if hashlib.sha256(der).hexdigest() != srv["fingerprint"]:
            writer.close()
            raise ConnectionError("¡la huella del certificado no coincide!")
        return reader, writer, h

    async def connect(self, host: str | None = None):
        srv = self.state["server"]
        self.reader, self.writer, self.host = await self._open(
            [host] if host else srv["hosts"] + ["127.0.0.1"], 8 * 1024 * 1024)

    async def open_data(self, id_: str, token: str):
        """Abre una conexión de datos para la transferencia `id_` (al mismo PC que la sesión)."""
        reader, writer, _ = await self._open([self.host], 64 * 1024)
        if self.use_channels and "channels" in (self.welcome or {}).get("capabilities", []):
            first = {"type": "channel_open", "kind": "file", "id": id_, "token": token}
        else:
            first = {"type": "file_data", "id": id_, "token": token}
        writer.write((json.dumps(first) + "\n").encode())
        await writer.drain()
        return reader, writer

    async def _download(self, offer):
        """Baja lo que ofrece el PC, comprueba la huella y contesta; deja `_file_received` o `_file_failed`."""
        writer = None
        try:
            reader, writer = await self.open_data(offer["id"], offer["token"])
            data, size, pause = bytearray(), offer["size"], self.pause_download_at
            while len(data) < size:
                if pause is not None and len(data) >= pause:
                    await self._wait_cut(writer)
                    raise ConnectionError("el PC cortó la descarga")
                want = size - len(data) if pause is None else min(size, pause) - len(data)
                chunk = await reader.read(min(want, 256 * 1024))
                if not chunk:
                    raise ConnectionError("cerrada a mitad")
                data += chunk
            end = json.loads(await asyncio.wait_for(reader.readline(), 30))
            ok = end.get("type") == "file_end" and end.get("sha256") == hashlib.sha256(data).hexdigest()
            writer.write((json.dumps({"type": "file_result", "ok": ok, **({} if ok else {"error": "bad_hash"})})
                          + "\n").encode())
            await writer.drain()
            if not ok:
                raise ConnectionError(f"huella distinta: {end}")
            self.log(f"archivo recibido: {offer['name']} ({size} bytes)")
            await self.events.put({"type": "_file_received", "id": offer["id"], "name": offer["name"],
                                   "data": bytes(data)})
        except (ConnectionError, OSError, asyncio.TimeoutError, json.JSONDecodeError, ssl.SSLError) as e:
            self.log("descarga fallida:", e)
            await self.events.put({"type": "_file_failed", "id": offer["id"]})
        finally:
            if writer is not None:
                writer.close()

    async def _stream(self, req):
        """Abre el canal de pantalla, manda los paquetes preparados y apunta lo que llega del PC."""
        reader, writer, _ = await self._open([self.host], 64 * 1024)
        self.stream_writer = writer
        writer.write((json.dumps({"type": "channel_open", "kind": "stream", "id": req["id"],
                                  "token": req["token"]}) + "\n").encode())
        for kind, flags, data in self.stream_packets:
            self.stream_packet(kind, flags, data)
        try:
            await writer.drain()
            while True:
                line = await reader.readline()
                if not line:
                    break
                await self.stream_input.put(json.loads(line))
        except (ConnectionError, OSError, ssl.SSLError, ValueError):
            pass
        finally:
            await self.stream_input.put({"type": "_stream_closed"})
            writer.close()

    def stream_packet(self, kind: int, flags: int, data: bytes, pts: int = 0):
        """Manda un paquete por el canal de pantalla abierto."""
        self.stream_writer.write(struct.pack(">BBQI", kind, flags, pts, len(data)) + data)

    async def offer_file(self, name: str, data: bytes, *, bad_hash=False, cut_at: int | None = None,
                         pause_at: int | None = None) -> dict | None:
        """Manda un archivo al PC. Devuelve el `file_reject` o el `file_result` del PC (`_closed` si el
        PC cerró sin contestar). Con `cut_at`, cierra la conexión de datos tras esos bytes y devuelve
        None; con `pause_at`, deja de mandar tras esos bytes y espera a que el PC conteste o cierre."""
        id_ = self.last_offer_id = uuid.uuid4().hex[:12]
        fut = self._offers[id_] = asyncio.get_running_loop().create_future()
        try:
            await self.send({"type": "file_offer", "id": id_, "name": name, "size": len(data),
                             "mime": "application/octet-stream"})
            reply = await asyncio.wait_for(fut, 30)
        finally:
            self._offers.pop(id_, None)
        if reply["type"] != "file_accept":
            return reply
        reader, writer = await self.open_data(id_, reply["token"])
        try:
            stop = cut_at if cut_at is not None else pause_at
            body = data if stop is None else data[:stop]
            for i in range(0, len(body), 256 * 1024):
                writer.write(body[i:i + 256 * 1024])
                await writer.drain()
            if cut_at is not None:
                return None
            if pause_at is None:
                sha = hashlib.sha256(b"otra cosa" if bad_hash else data).hexdigest()
                writer.write((json.dumps({"type": "file_end", "sha256": sha}) + "\n").encode())
                await writer.drain()
            line = await asyncio.wait_for(reader.readline(), 60)
            return json.loads(line) if line else {"type": "_closed"}
        except (ConnectionError, OSError, ssl.SSLError):
            return {"type": "_closed"}
        finally:
            writer.close()

    @staticmethod
    async def _wait_cut(writer):
        """Sin leer (el transporte deja de recibir), espera a que el PC cierre o corte la conexión."""
        poll = select.poll()
        poll.register(writer.get_extra_info("socket").fileno(), select.POLLERR | select.POLLHUP | select.POLLRDHUP)
        while not poll.poll(0):
            await asyncio.sleep(0.05)

    async def send(self, msg):
        self.writer.write((json.dumps(msg) + "\n").encode())
        await self.writer.drain()

    async def recv(self, timeout=10):
        line = await asyncio.wait_for(self.reader.readline(), timeout)
        if not line:
            raise ConnectionError("conexión cerrada")
        return json.loads(line)

    async def pair(self, uri: str, name="Móvil de prueba"):
        pair = parse_pair_uri(uri)
        self.state = self.new_state(pair)
        await self.connect()
        await self.send({"type": "pair", "token": pair["token"],
                         "device": {"id": self.state["device_id"], "name": name, "model": "Simulado",
                                    "os": "Python"},
                         "identity_key": spki(self.identity), "unlock_key": spki(self.unlock),
                         "app_version": "fake"})
        msg = await self.recv()
        if msg["type"] != "pair_ok":
            raise RuntimeError(f"emparejado rechazado: {msg}")
        self.log("emparejado con", msg["name"])
        await self._authenticate()

    async def login(self, host=None):
        await self.connect(host)
        await self._authenticate()

    async def _authenticate(self):
        srv = self.state["server"]
        await self.send({"type": "hello", "device_id": self.state["device_id"], "app_version": "fake",
                         "capabilities": self.capabilities})
        ch = await self.recv()
        if ch["type"] != "challenge":
            raise RuntimeError(f"esperaba challenge: {ch}")
        msg = f"sysbridge-auth-v1\n{srv['server_id']}\n{self.state['device_id']}\n{ch['nonce']}".encode()
        await self.send({"type": "auth", "signature": sign(self.identity, msg)})
        w = await self.recv()
        if w["type"] != "welcome":
            raise RuntimeError(f"autenticación rechazada: {w}")
        self.welcome = w
        self.log("conectado:", w["server"]["hostname"], "·", w["server"]["cpu_model"])
        self._task = asyncio.create_task(self._loop())

    async def _loop(self):
        srv = self.state["server"]
        try:
            while True:
                msg = await self.recv(timeout=None)
                t = msg["type"]
                if t == "metrics":
                    self.metrics.append(msg)
                    self.log(f"CPU {msg['cpu']['percent']}% · RAM {msg['mem']['percent']}% · "
                             f"↓{msg['net']['rx'] / 1024:.0f} KB/s · app: {msg['session']['activity'].get('app')}")
                elif t == "unlock_request":
                    if self.deny:
                        self.log("desbloqueo pedido → RECHAZO")
                        await self.send({"type": "unlock_response", "id": msg["id"], "denied": True})
                    else:
                        self.log(f"desbloqueo pedido para {msg['user']} en {msg['host']} → apruebo con 'huella'")
                        m = (f"sysbridge-unlock-v1\n{srv['server_id']}\n{self.state['device_id']}\n"
                             f"{msg['id']}\n{msg['nonce']}\n{msg['user']}").encode()
                        await self.send({"type": "unlock_response", "id": msg["id"],
                                         "signature": sign(self.unlock, m)})
                elif t == "command_result":
                    fut = self._results.pop(msg["id"], None)
                    if fut and not fut.done():
                        fut.set_result(msg)
                elif t == "ring":
                    self.log("🔔 ¡el PC me está buscando!")
                elif t == "share":
                    self.log(f"recibido del PC ({msg['kind']}): {msg['content'][:80]}")
                elif t == "permissions":
                    self.log("permisos:", msg["permissions"])
                elif t == "rpc" and self.rpc_handler is not None:
                    ok, out = self.rpc_handler(msg["method"], msg["params"])
                    reply = {"type": "rpc_result", "id": msg["id"], "ok": ok}
                    reply["data" if ok else "error"] = out
                    await self.send(reply)
                elif t == "stream_request" and "screen" in self.capabilities:
                    if self.stream_reply:
                        await self.send({"type": "stream_reject", "id": msg["id"], "error": self.stream_reply})
                    elif not self.stream_stall:
                        self._stream_task = asyncio.create_task(self._stream(msg))
                if t in ("file_accept", "file_reject"):
                    fut = self._offers.get(msg.get("id"))
                    if fut is not None and not fut.done():
                        fut.set_result(msg)
                await self.events.put(msg)
                if t == "file_offer" and "files" in self.capabilities:
                    if self.reject_files:
                        await self.send({"type": "file_reject", "id": msg["id"], "error": self.reject_files})
                    elif not self.stall_files:
                        task = asyncio.create_task(self._download(msg))
                        self._downloads.add(task)
                        task.add_done_callback(self._downloads.discard)
        except (ConnectionError, asyncio.IncompleteReadError, OSError) as e:
            self.log("desconectado:", e)
            await self.events.put({"type": "_closed"})

    async def command(self, action, args=None, timeout=15, cid=None):
        cid = cid or uuid.uuid4().hex[:8]
        fut = asyncio.get_running_loop().create_future()
        self._results[cid] = fut
        await self.send({"type": "command", "id": cid, "action": action, "args": args or {}})
        return await asyncio.wait_for(fut, timeout)

    async def wait_event(self, type_, timeout=10):
        while True:
            msg = await asyncio.wait_for(self.events.get(), timeout)
            if msg["type"] == type_:
                return msg

    async def close(self):
        if self._task:
            self._task.cancel()
        for task in list(self._downloads):
            task.cancel()
        if self.writer:
            self.writer.close()


async def amain():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("pair")
    p.add_argument("uri")
    r = sub.add_parser("run")
    r.add_argument("--deny", action="store_true")
    r.add_argument("--host")
    c = sub.add_parser("command")
    c.add_argument("action")
    c.add_argument("args", nargs="?", default="{}")
    a = ap.parse_args()

    if a.cmd == "pair":
        phone = FakePhone()
        await phone.pair(a.uri)
        STATE.write_text(json.dumps(phone.state, indent=2))
        print(f"estado guardado en {STATE}")
    else:
        if not STATE.exists():
            sys.exit("primero: fake_phone.py pair '<uri>'")
        phone = FakePhone(json.loads(STATE.read_text()), deny=getattr(a, "deny", False))
        await phone.login(getattr(a, "host", None))
        if a.cmd == "command":
            print(await phone.command(a.action, json.loads(a.args)))
            await phone.close()
            return
    await phone.send({"type": "phone_state", "battery": 77, "charging": False, "network": "wifi"})
    await phone.send({"type": "subscribe", "topics": ["metrics"]})
    while True:
        await asyncio.sleep(20)
        await phone.send({"type": "ping", "t": 0})


if __name__ == "__main__":
    try:
        asyncio.run(amain())
    except KeyboardInterrupt:
        pass
