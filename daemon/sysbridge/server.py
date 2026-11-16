"""Servicio sysbridged: conexión con el móvil, socket de agentes (extensión, CLI) y socket de PAM."""

import asyncio
import base64
import logging
import os
import pwd
import secrets
import shutil
import socket
import ssl
import struct
import subprocess
import time
import urllib.parse
from collections import OrderedDict
from dataclasses import dataclass, field
from pathlib import Path

from . import DEFAULT_PORT, __version__, crypto
from .files import Transfers
from .metrics import MetricsCollector, local_addresses
from .protocol import MAX_LINE, ProtocolError, encode, read_message
from .store import Store

log = logging.getLogger("sysbridged")

PAIRING_TTL = 300
HANDSHAKE_TIMEOUT = 15
SESSION_IDLE_TIMEOUT = 75
COMMAND_TIMEOUT = 10
METRICS_INTERVAL = 2.0
UNLOCK_MAX_TIMEOUT = 60
# Cada orden del móvil pertenece a un permiso que se puede retirar por separado en cada móvil.
PERMISSIONS = {
    "power": ("lock", "suspend"),
    "media": ("media", "volume"),
    "share": ("notify", "open_url", "clipboard_set"),
    "find": ("find_pc",),
    # No es una orden: si se retira, el PC no acepta ni envía archivos con ese móvil.
    "files": (),
    # No es una orden: si se retira, el PC deja de enseñar las notificaciones de ese móvil.
    "notifications": (),
}
ACTION_PERMISSION = {a: p for p, actions in PERMISSIONS.items() for a in actions}
COMMAND_ACTIONS = set(ACTION_PERMISSION)
# Lo que este PC sabe hacer; se anuncia en el welcome para que la app se adapte.
CAPABILITIES = ("metrics", "commands", "unlock", "ring", "share", "permissions", "dedup", "notifications", "files")
# Lo que el PC entiende de la app (el móvil declara las suyas en el hello).
PHONE_CAPABILITIES = {"ring", "share", "notifications", "files"}
DEDUP_SIZE = 64  # órdenes recordadas por móvil para no repetir efectos
DEDUP_TTL = 300
SHARE_MAX_TEXT = 100_000
SHARE_MAX_URL = 4096
NOTIF_MAX = 50  # notificaciones recordadas por móvil (para la extensión que se reinicia)
NOTIF_MAX_ICON = 64 * 1024  # PNG en base64
NOTIF_MAX_ACTIONS = 5
NOTIF_FIELDS = {"key": 256, "app": 256, "app_name": 100, "title": 300, "text": 4000, "category": 32}


def clean_notification(msg: dict) -> dict | None:
    """Deja solo los campos conocidos y con tamaño razonable; None si no vale."""
    out = {}
    for k, limit in NOTIF_FIELDS.items():
        v = msg.get(k)
        if v is None:
            continue
        if not isinstance(v, str):
            return None
        out[k] = v[:limit]
    if not out.get("key") or not out.get("app"):
        return None
    t = msg.get("time")
    if isinstance(t, (int, float)) and not isinstance(t, bool):
        out["time"] = t
    icon = msg.get("icon")
    if isinstance(icon, str) and 0 < len(icon) <= NOTIF_MAX_ICON:
        out["icon"] = icon
    actions = []
    for a in msg.get("actions") or []:
        if not isinstance(a, dict) or len(actions) >= NOTIF_MAX_ACTIONS:
            continue
        idx, title = a.get("index"), a.get("title")
        if isinstance(idx, int) and not isinstance(idx, bool) and 0 <= idx < 32 \
                and isinstance(title, str) and title.strip():
            actions.append({"index": idx, "title": title[:60], "reply": a.get("reply") is True})
    out["actions"] = actions
    out["silent"] = msg.get("silent") is True
    out["ongoing"] = msg.get("ongoing") is True
    return out


def peer_uid(conn: asyncio.StreamWriter | socket.socket) -> int | None:
    sock = conn if isinstance(conn, socket.socket) else conn.get_extra_info("socket")
    if sock is None:
        return None
    try:
        creds = sock.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
    except OSError:
        return None
    _pid, uid, _gid = struct.unpack("3i", creds)
    return uid


def make_qr_png(text: str) -> bytes | None:
    exe = shutil.which("qrencode")
    if exe:
        try:
            return subprocess.run([exe, "-t", "PNG", "-o", "-", "-s", "8", "-m", "2", "-l", "M", text],
                                  capture_output=True, timeout=5, check=True).stdout
        except (OSError, subprocess.SubprocessError):
            pass
    try:
        import io

        import qrcode  # opcional
        buf = io.BytesIO()
        qrcode.make(text, box_size=8, border=2).save(buf, format="PNG")
        return buf.getvalue()
    except Exception:  # noqa: BLE001 - módulo opcional
        return None


def set_keepalive(writer: asyncio.StreamWriter) -> None:
    sock = writer.get_extra_info("socket")
    if sock is None:
        return
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPIDLE, 30)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPINTVL, 10)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPCNT, 3)
    except OSError:
        pass


class Connection:
    """Envío serializado sobre un StreamWriter."""

    def __init__(self, writer: asyncio.StreamWriter):
        self.writer = writer
        self._lock = asyncio.Lock()
        self.closed = False

    async def send(self, msg: dict) -> bool:
        if self.closed:
            return False
        try:
            async with self._lock:
                self.writer.write(encode(msg))
                await asyncio.wait_for(self.writer.drain(), 10)
            return True
        except (ConnectionError, OSError, asyncio.TimeoutError, RuntimeError):
            self.close()
            return False

    def close(self) -> None:
        if not self.closed:
            self.closed = True
            try:
                self.writer.close()
            except Exception:  # noqa: BLE001
                pass


@dataclass(eq=False)
class PhoneSession:
    conn: Connection
    address: str
    device_id: str | None = None
    authed: bool = False
    subscriptions: set = field(default_factory=set)
    phone_state: dict = field(default_factory=dict)
    capabilities: set = field(default_factory=set)
    connected_at: float = field(default_factory=time.time)


@dataclass(eq=False)
class Agent:
    conn: Connection
    uid: int
    role: str = "cli"


@dataclass(eq=False)
class UnlockRequest:
    id: str
    nonce: str
    user: str
    service: str
    future: asyncio.Future
    deadline: float
    devices: set = field(default_factory=set)


class FailureTracker:
    """Limita intentos fallidos de emparejado o autenticación por IP."""

    def __init__(self, limit: int = 5, window: float = 60):
        self.limit, self.window = limit, window
        self.fails: dict[str, list[float]] = {}

    def blocked(self, ip: str) -> bool:
        now = time.monotonic()
        recent = [t for t in self.fails.get(ip, []) if now - t < self.window]
        self.fails[ip] = recent
        return len(recent) >= self.limit

    def fail(self, ip: str) -> None:
        self.fails.setdefault(ip, []).append(time.monotonic())


class Daemon:
    def __init__(self, *, owner: str, state_dir: Path, runtime_dir: Path,
                 port: int = DEFAULT_PORT, bind: str = "", pam_uids: set[int] | None = None,
                 battery_alerts: tuple[int, ...] = (80, 100), battery_low: int | None = 15):
        self.owner = owner
        self.battery_alerts = tuple(sorted({int(x) for x in battery_alerts if 1 <= int(x) <= 100}))
        self.battery_low = battery_low
        self.owner_uid = pwd.getpwnam(owner).pw_uid
        self.state_dir, self.runtime_dir = state_dir, runtime_dir
        self.port, self.bind = port, bind
        self.pam_uids = pam_uids if pam_uids is not None else {0}
        self.agent_uids = {self.owner_uid, 0}
        state_dir.mkdir(parents=True, exist_ok=True)
        runtime_dir.mkdir(parents=True, exist_ok=True)
        self.hostname = socket.gethostname()
        self.store = Store(state_dir / "state.json")
        self.cert_path, self.key_path, self.fingerprint = crypto.ensure_tls_identity(
            state_dir, f"sysbridge-{self.hostname}")
        self.sessions: dict[str, PhoneSession] = {}
        self.agents: set[Agent] = set()
        self.pairing: dict | None = None
        self.unlocks: dict[str, UnlockRequest] = {}
        self.pending_commands: dict[str, asyncio.Future] = {}
        # Por móvil: id de orden → (cuándo, resultado o None si está en curso).
        self.recent_commands: dict[str, OrderedDict] = {}
        # Por móvil: última batería vista y umbrales ya avisados en este ciclo de carga.
        self.battery_seen: dict[str, dict] = {}
        self.activity: dict = {}
        self.locked: bool | None = None
        # Por móvil: notificaciones activas (key → mensaje), en orden de llegada.
        self.notifications: dict[str, OrderedDict] = {}
        self.failures = FailureTracker()
        self.metrics: MetricsCollector | None = None
        self._metrics_task: asyncio.Task | None = None
        self._servers: list[asyncio.base_events.Server] = []
        self.files = Transfers(self)
        self._files_listener: socket.socket | None = None
        self._files_tasks: set[asyncio.Task] = set()

    # --- arranque -------------------------------------------------------------

    async def start(self) -> None:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(self.cert_path, self.key_path)
        phone = await asyncio.start_server(self._handle_phone, host=self.bind or None, port=self.port,
                                           ssl=ctx, limit=MAX_LINE, ssl_handshake_timeout=10,
                                           reuse_address=True)
        self._servers.append(phone)
        for name, handler, mode in (("agent.sock", self._handle_agent, 0o666),
                                    ("pam.sock", self._handle_pam, 0o666)):
            path = self.runtime_dir / name
            path.unlink(missing_ok=True)
            srv = await asyncio.start_unix_server(handler, path=str(path), limit=MAX_LINE)
            os.chmod(path, mode)  # el control de acceso real es SO_PEERCRED
            self._servers.append(srv)
        # files.sock no va con start_unix_server: el transporte leería por su cuenta y el descriptor
        # que manda el cliente (SCM_RIGHTS) se perdería.
        path = self.runtime_dir / "files.sock"
        path.unlink(missing_ok=True)
        listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        listener.bind(str(path))
        os.chmod(path, 0o666)  # el control de acceso real es SO_PEERCRED
        listener.listen(16)
        listener.setblocking(False)
        self._files_listener = listener
        self._files_tasks.add(asyncio.create_task(self._accept_files(listener)))
        log.info("sysbridged %s escuchando en :%d (servidor %s, huella %s…)",
                 __version__, self.port, self.store.server_id, self.fingerprint[:16])

    async def serve_forever(self) -> None:
        await self.start()
        await asyncio.gather(*(s.serve_forever() for s in self._servers))

    async def _accept_files(self, listener: socket.socket) -> None:
        loop = asyncio.get_running_loop()
        while True:
            try:
                sock, _ = await loop.sock_accept(listener)
            except OSError as e:
                if listener.fileno() == -1:
                    return
                log.warning("files.sock: %s", e)
                await asyncio.sleep(0.1)
                continue
            sock.setblocking(False)
            task = asyncio.create_task(self._handle_files(sock))
            self._files_tasks.add(task)
            task.add_done_callback(self._files_tasks.discard)

    async def _handle_files(self, sock: socket.socket) -> None:
        if peer_uid(sock) not in self.agent_uids:
            _r, writer = await asyncio.open_unix_connection(sock=sock)
            conn = Connection(writer)
            await conn.send({"type": "error", "code": "forbidden",
                             "message": f"Solo el usuario {self.owner} puede usar SysBridge"})
            conn.close()
            return
        try:
            await self.files.handle_files_socket(sock)
        except Exception:  # noqa: BLE001
            log.exception("error en files.sock")

    async def close(self) -> None:
        for s in self._servers:
            s.close()
        tasks = list(self._files_tasks)
        for task in tasks:
            task.cancel()
        if tasks:
            await asyncio.wait(tasks)
        await self.files.close()
        if self._files_listener is not None:
            self._files_listener.close()
        for sess in list(self.sessions.values()):
            sess.conn.close()
        for a in list(self.agents):
            a.conn.close()
        if self._metrics_task:
            self._metrics_task.cancel()

    # --- estado para agentes ----------------------------------------------------

    def server_info(self) -> dict:
        return {"id": self.store.server_id, "name": self.hostname, "user": self.owner,
                "port": self.port, "fingerprint": self.fingerprint, "version": __version__}

    def status(self) -> dict:
        devices = []
        for dev_id, dev in self.store.devices.items():
            sess = self.sessions.get(dev_id)
            devices.append({
                "id": dev_id, "name": dev.get("name"), "model": dev.get("model"), "os": dev.get("os"),
                "paired_at": dev.get("paired_at"), "last_seen": dev.get("last_seen"),
                "unlock_capable": bool(dev.get("unlock_key")),
                "connected": sess is not None,
                "address": sess.address if sess else dev.get("last_address"),
                "connected_at": sess.connected_at if sess else None,
                "phone": sess.phone_state if sess else {},
                "capabilities": sorted(sess.capabilities) if sess else [],
                "permissions": self.permissions(dev_id),
            })
        pairing = None
        if self.pairing and self.pairing["expires_at"] > time.time():
            pairing = {"expires_at": self.pairing["expires_at"]}
        return {"type": "status", "server": self.server_info(), "devices": devices,
                "pairing": pairing, "unlock_pending": bool(self.unlocks)}

    def permissions(self, device_id: str) -> dict:
        saved = self.store.devices.get(device_id, {}).get("permissions") or {}
        return {p: bool(saved.get(p, True)) for p in PERMISSIONS}

    async def set_permission(self, device_id: str, permission: str, allowed: bool) -> bool:
        dev = self.store.devices.get(device_id)
        if dev is None or permission not in PERMISSIONS:
            return False
        dev.setdefault("permissions", {})[permission] = bool(allowed)
        self.store.save()
        log.info("permiso %s %s para %s", permission, "concedido" if allowed else "retirado", device_id)
        if permission == "notifications" and not allowed:
            await self.clear_notifications(device_id)
        if permission == "files" and not allowed:
            self.files.cancel_device(device_id, "forbidden")
        sess = self.sessions.get(device_id)
        if sess:  # surte efecto con la sesión abierta
            await sess.conn.send({"type": "permissions", "permissions": self.permissions(device_id)})
        await self.broadcast_status()
        return True

    async def share(self, kind: str, content, device_id: str | None = None) -> str | None:
        """Envía un enlace o un texto al móvil. Devuelve None si llegó a alguno, o el error."""
        if kind == "url":
            if not isinstance(content, str) or len(content) > SHARE_MAX_URL \
                    or urllib.parse.urlparse(content).scheme not in ("http", "https"):
                return "bad_args"
        elif kind == "text":
            if not isinstance(content, str) or not content or len(content) > SHARE_MAX_TEXT:
                return "bad_args"
        else:
            return "bad_args"
        targets = [s for dev_id, s in self.sessions.items() if device_id in (None, dev_id)]
        if not targets:
            return "not_connected"
        capable = [s for s in targets if "share" in s.capabilities]
        if not capable:
            return "unsupported"
        msg = {"type": "share", "id": secrets.token_hex(6), "kind": kind, "content": content,
               "from": self.hostname}
        sent = [s for s in capable if await s.conn.send(msg)]
        return None if sent else "not_connected"

    async def broadcast_agents(self, msg: dict, role: str | None = None) -> None:
        for a in list(self.agents):
            if role is None or a.role == role:
                await a.conn.send(msg)

    async def broadcast_status(self) -> None:
        await self.broadcast_agents(self.status())

    # --- emparejado -------------------------------------------------------------

    def start_pairing(self) -> dict:
        token = secrets.token_urlsafe(18)
        expires = time.time() + PAIRING_TTL
        query = urllib.parse.urlencode({
            "v": 1, "id": self.store.server_id, "n": self.hostname, "u": self.owner,
            "p": self.port, "fp": self.fingerprint, "t": token,
            "h": ",".join(local_addresses()),
        }, safe=",")
        uri = f"sysbridge://pair?{query}"
        self.pairing = {"token": token, "expires_at": expires, "uri": uri}
        png = make_qr_png(uri)
        return {"type": "pairing", "uri": uri, "expires_at": expires,
                "qr_png": base64.b64encode(png).decode() if png else None}

    async def _do_pair(self, sess: PhoneSession, msg: dict) -> bool:
        ip = sess.address
        p = self.pairing
        token = msg.get("token")
        if not p or not isinstance(token, str) or not secrets.compare_digest(token, p["token"]):
            self.failures.fail(ip)
            await sess.conn.send({"type": "error", "code": "bad_token", "message": "Código de emparejado no válido"})
            return False
        if p["expires_at"] < time.time():
            self.pairing = None
            await sess.conn.send({"type": "error", "code": "expired", "message": "El código ha caducado"})
            return False
        device = msg.get("device") or {}
        dev_id = device.get("id")
        identity_key, unlock_key = msg.get("identity_key"), msg.get("unlock_key")
        try:
            if not isinstance(dev_id, str) or not 8 <= len(dev_id) <= 64:
                raise ValueError("id de dispositivo no válido")
            crypto.load_public_key(identity_key)
            if unlock_key is not None:
                crypto.load_public_key(unlock_key)
        except (ValueError, TypeError) as e:
            await sess.conn.send({"type": "error", "code": "bad_key", "message": str(e)})
            return False
        self.pairing = None  # un solo uso
        info = {
            "name": str(device.get("name") or "Móvil")[:64],
            "model": str(device.get("model") or "")[:64],
            "os": str(device.get("os") or "")[:64],
            "identity_key": identity_key,
            "unlock_key": unlock_key,
            "last_address": ip,
        }
        self.store.add_device(dev_id, info)
        log.info("móvil emparejado: %s (%s) desde %s", info["name"], dev_id, ip)
        await sess.conn.send({"type": "pair_ok", "server_id": self.store.server_id,
                              "name": self.hostname, "user": self.owner})
        await self.broadcast_agents({"type": "paired", "device": {"id": dev_id, "name": info["name"]}})
        await self.broadcast_status()
        return True

    async def unpair(self, device_id: str) -> bool:
        self.files.cancel_device(device_id, "cancelled")
        sess = self.sessions.get(device_id)
        if sess:
            await sess.conn.send({"type": "unpaired"})
            sess.conn.close()
        removed = self.store.remove_device(device_id)
        self.recent_commands.pop(device_id, None)
        self.battery_seen.pop(device_id, None)
        await self.clear_notifications(device_id)
        if removed:
            log.info("móvil olvidado: %s", device_id)
        await self.broadcast_status()
        return removed

    # --- conexión del móvil -----------------------------------------------------

    async def _handle_phone(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        peer = writer.get_extra_info("peername") or ("?", 0)
        ip = peer[0]
        set_keepalive(writer)
        sess = PhoneSession(conn=Connection(writer), address=ip)
        if self.failures.blocked(ip):
            await sess.conn.send({"type": "error", "code": "rate_limited", "message": "Demasiados intentos"})
            sess.conn.close()
            return
        try:
            await self._phone_loop(sess, reader)
        except ProtocolError as e:
            log.warning("protocolo inválido desde %s: %s", ip, e)
        except Exception:  # noqa: BLE001
            log.exception("error en la sesión de %s", ip)
        finally:
            sess.conn.close()
            if sess.device_id and self.sessions.get(sess.device_id) is sess:
                del self.sessions[sess.device_id]
                log.info("móvil desconectado: %s", sess.device_id)
                for req in self.unlocks.values():
                    req.devices.discard(sess.device_id)
                await self.clear_notifications(sess.device_id)
                await self.broadcast_status()
                self._update_metrics_task()

    async def _phone_loop(self, sess: PhoneSession, reader: asyncio.StreamReader) -> None:
        challenge = None
        while True:
            timeout = SESSION_IDLE_TIMEOUT if sess.authed else HANDSHAKE_TIMEOUT
            try:
                msg = await read_message(reader, timeout)
            except asyncio.TimeoutError:
                log.info("sesión inactiva, se cierra: %s", sess.device_id or sess.address)
                return
            if msg is None:
                return
            t = msg["type"]

            if not sess.authed:
                if t == "pair":
                    if not await self._do_pair(sess, msg):
                        return
                elif t == "hello":
                    dev_id = msg.get("device_id")
                    if not isinstance(dev_id, str) or dev_id not in self.store.devices:
                        self.failures.fail(sess.address)
                        await sess.conn.send({"type": "error", "code": "unknown_device",
                                              "message": "Este móvil no está emparejado"})
                        return
                    sess.device_id = dev_id
                    caps = msg.get("capabilities")
                    if isinstance(caps, list):
                        sess.capabilities = {c for c in caps if c in PHONE_CAPABILITIES}
                    challenge = crypto.nonce()
                    await sess.conn.send({"type": "challenge", "nonce": challenge,
                                          "server_id": self.store.server_id})
                elif t == "auth" and challenge and sess.device_id:
                    dev = self.store.devices.get(sess.device_id)
                    message = crypto.auth_message(self.store.server_id, sess.device_id, challenge)
                    if not dev or not crypto.verify(dev["identity_key"], message, msg.get("signature")):
                        self.failures.fail(sess.address)
                        await sess.conn.send({"type": "error", "code": "bad_signature",
                                              "message": "Firma no válida"})
                        return
                    await self._session_established(sess)
                elif t == "ping":
                    await sess.conn.send({"type": "pong", "t": msg.get("t")})
                elif t == "file_data" and challenge is None:
                    # Conexión de datos de una transferencia: vive lo que ella y no es una sesión.
                    await self.files.data_connection(reader, sess.conn.writer, msg, sess.address)
                    return
                else:
                    await sess.conn.send({"type": "error", "code": "not_authenticated",
                                          "message": "Primero hello/auth"})
                    return
                continue

            await self._phone_message(sess, msg)

    async def _session_established(self, sess: PhoneSession) -> None:
        old = self.sessions.get(sess.device_id)
        if old is not None and old is not sess:
            old.conn.close()  # una sola sesión por móvil: gana la más reciente
        sess.authed = True
        self.sessions[sess.device_id] = sess
        self.store.touch(sess.device_id, sess.address)
        dev = self.store.devices[sess.device_id]
        log.info("móvil conectado: %s (%s) desde %s", dev.get("name"), sess.device_id, sess.address)
        if self.metrics is None:
            self.metrics = await asyncio.to_thread(MetricsCollector)
        await sess.conn.send({"type": "welcome", "server": {**self.server_info(), **self.metrics.static},
                              "unlock_enabled": bool(dev.get("unlock_key")),
                              "capabilities": list(CAPABILITIES),
                              "permissions": self.permissions(sess.device_id)})
        # Si hay un desbloqueo esperando (p. ej. el móvil acaba de reconectar), se le envía.
        for req in self.unlocks.values():
            if dev.get("unlock_key"):
                req.devices.add(sess.device_id)
                await sess.conn.send(self._unlock_msg(req))
        await self.broadcast_status()

    async def _phone_message(self, sess: PhoneSession, msg: dict) -> None:
        t = msg["type"]
        if t == "ping":
            await sess.conn.send({"type": "pong", "t": msg.get("t")})
        elif t == "subscribe":
            sess.subscriptions |= {x for x in msg.get("topics", []) if x in ("metrics",)}
            self._update_metrics_task()
        elif t == "unsubscribe":
            sess.subscriptions -= set(msg.get("topics", []))
            self._update_metrics_task()
        elif t == "phone_state":
            keep = ("battery", "charging", "network", "wifi")
            sess.phone_state = {k: msg[k] for k in keep if k in msg}
            await self.broadcast_status()
            await self._battery_alerts(sess)
        elif t == "command":
            asyncio.create_task(self._run_command(sess, msg))
        elif t == "unlock_response":
            await self._unlock_response(sess, msg)
        elif t == "notification":
            await self._notification(sess, msg)
        elif t == "notification_removed":
            await self._notification_removed(sess.device_id, msg.get("key"))
        elif t == "notifications_reset":  # el móvil vuelve a mandar todas (p. ej. al reconectar)
            await self.clear_notifications(sess.device_id)
        elif t == "unpair":
            await self.unpair(sess.device_id)
        elif t in ("file_reject", "file_offer"):
            await self.files.phone_message(sess, msg)
        else:
            await sess.conn.send({"type": "error", "code": "unknown_type", "message": t})

    # --- órdenes del móvil ------------------------------------------------------

    def _recent(self, device_id: str) -> OrderedDict:
        recent = self.recent_commands.setdefault(device_id, OrderedDict())
        now = time.monotonic()
        while recent and (len(recent) > DEDUP_SIZE or now - next(iter(recent.values()))[0] > DEDUP_TTL):
            recent.popitem(last=False)
        return recent

    async def _run_command(self, sess: PhoneSession, msg: dict) -> None:
        dev_id = sess.device_id
        has_id = isinstance(msg.get("id"), str) and 0 < len(msg["id"]) <= 64
        cid = msg["id"] if has_id else secrets.token_hex(6)
        recent = self._recent(dev_id)
        if has_id and cid in recent:
            # Repetida (p. ej. reenviada tras reconectar): no se ejecuta otra vez.
            done = recent[cid][1]
            if done is not None:
                await sess.conn.send(done)
            return  # si sigue en curso, la respuesta llegará a la sesión vigente
        recent[cid] = (time.monotonic(), None)
        out = await self._execute(sess, cid, msg)
        if cid in recent:
            recent[cid] = (recent[cid][0], out)
        # Si el móvil reconectó mientras tanto, la respuesta va a la sesión nueva.
        target = self.sessions.get(dev_id) or sess
        await target.conn.send(out)

    async def _execute(self, sess: PhoneSession, cid: str, msg: dict) -> dict:
        action = msg.get("action")
        reply = {"type": "command_result", "id": cid}
        if action not in COMMAND_ACTIONS:
            return {**reply, "ok": False, "error": "unknown_action"}
        if not self.permissions(sess.device_id)[ACTION_PERMISSION[action]]:
            return {**reply, "ok": False, "error": "forbidden"}
        extensions = [a for a in self.agents if a.role == "extension"]
        if not extensions:
            return {**reply, "ok": False, "error": "no_session"}
        internal = secrets.token_hex(8)
        fut = asyncio.get_running_loop().create_future()
        self.pending_commands[internal] = fut
        dev = self.store.devices.get(sess.device_id, {})
        try:
            # La extensión descarta la orden si le llega pasada su vigencia (resultado incierto).
            await extensions[-1].conn.send({"type": "command", "id": internal, "action": action,
                                            "args": msg.get("args") or {}, "device": dev.get("name"),
                                            "expires_at": time.time() + COMMAND_TIMEOUT})
            result = await asyncio.wait_for(fut, COMMAND_TIMEOUT)
            out = {**reply, "ok": bool(result.get("ok"))}
            for k in ("error", "data"):
                if k in result:
                    out[k] = result[k]
            return out
        except asyncio.TimeoutError:
            return {**reply, "ok": False, "error": "timeout"}
        finally:
            self.pending_commands.pop(internal, None)

    # --- notificaciones del móvil ------------------------------------------------

    async def _notification(self, sess: PhoneSession, msg: dict) -> None:
        if not self.permissions(sess.device_id).get("notifications"):
            return
        n = clean_notification(msg)
        if n is None:
            return
        cache = self.notifications.setdefault(sess.device_id, OrderedDict())
        cache.pop(n["key"], None)
        cache[n["key"]] = n
        while len(cache) > NOTIF_MAX:
            cache.popitem(last=False)
        name = self.store.devices.get(sess.device_id, {}).get("name")
        await self.broadcast_agents({"type": "notification", "device_id": sess.device_id, "device": name, **n},
                                    role="extension")

    async def _notification_removed(self, device_id: str, key) -> None:
        cache = self.notifications.get(device_id)
        if not isinstance(key, str) or not cache or cache.pop(key, None) is None:
            return
        await self.broadcast_agents({"type": "notification_removed", "device_id": device_id, "key": key},
                                    role="extension")

    async def clear_notifications(self, device_id: str) -> None:
        if self.notifications.pop(device_id, None):
            await self.broadcast_agents({"type": "notifications_clear", "device_id": device_id},
                                        role="extension")

    async def _notifications_sync(self, agent: Agent) -> None:
        """La extensión recién conectada recibe las notificaciones activas sin que vuelvan a sonar."""
        for dev_id, cache in self.notifications.items():
            name = self.store.devices.get(dev_id, {}).get("name")
            for n in cache.values():
                await agent.conn.send({"type": "notification", "device_id": dev_id, "device": name,
                                       **n, "silent": True})

    async def _notification_to_phone(self, agent: Agent, msg: dict) -> None:
        """Acción, respuesta o descarte de una notificación desde el PC."""
        t, dev_id, key = msg["type"], msg.get("device_id"), msg.get("key")
        sess = self.sessions.get(dev_id) if isinstance(dev_id, str) else None
        cache = self.notifications.get(dev_id) if isinstance(dev_id, str) else None
        error = None
        if sess is None:
            error = "not_connected"
        elif not isinstance(key, str) or not cache or key not in cache:
            error = "unknown_notification"
        out = {"type": t, "key": key}
        if error is None and t == "notification_action":
            idx, reply = msg.get("action"), msg.get("reply")
            action = next((a for a in cache[key]["actions"] if a["index"] == idx), None)
            if action is None:
                error = "bad_args"
            elif action["reply"]:
                if not isinstance(reply, str) or not reply.strip() or len(reply) > 4000:
                    error = "bad_args"
                else:
                    out["reply"] = reply
            out["action"] = idx
        if error is None and not await sess.conn.send(out):
            error = "not_connected"
        await agent.conn.send({"type": "notification_result", "ok": error is None, "key": key,
                               **({"error": error} if error else {})})

    # --- alertas de batería -------------------------------------------------------

    async def _battery_alerts(self, sess: PhoneSession) -> None:
        """Avisa al cruzar los umbrales de carga (una vez por ciclo de carga) y de batería baja."""
        b, charging = sess.phone_state.get("battery"), sess.phone_state.get("charging")
        if not isinstance(b, int) or isinstance(b, bool) or not isinstance(charging, bool):
            return
        seen = self.battery_seen.setdefault(sess.device_id, {"battery": None, "alerted": set()})
        prev, alerted = seen["battery"], seen["alerted"]
        seen["battery"] = b
        alerts = []
        if charging:
            alerted.discard("low")
            for th in self.battery_alerts:
                if b >= th and th not in alerted:
                    alerted.add(th)
                    # Solo al cruzarlo: si ya estaba por encima al conectar, no se avisa.
                    if prev is not None and prev < th:
                        alerts.append(("battery_charged", th))
        else:
            alerted.difference_update(self.battery_alerts)  # desenchufado: nuevo ciclo de carga
            low = self.battery_low
            if low and b <= low and "low" not in alerted:
                alerted.add("low")
                if prev is not None and prev > low:
                    alerts.append(("battery_low", low))
        if not alerts:
            return
        kind, th = alerts[-1]  # si cruza varios a la vez, basta el más alto
        name = self.store.devices.get(sess.device_id, {}).get("name")
        log.info("alerta de batería %s (%d%%) de %s", kind, b, name)
        await self.broadcast_agents({"type": "phone_alert", "kind": kind, "battery": b, "threshold": th,
                                     "device_id": sess.device_id, "device": name})

    # --- métricas -----------------------------------------------------------------

    def _update_metrics_task(self) -> None:
        wanted = any("metrics" in s.subscriptions for s in self.sessions.values())
        running = self._metrics_task is not None and not self._metrics_task.done()
        if wanted and not running:
            self._metrics_task = asyncio.create_task(self._metrics_loop())
        elif not wanted and running:
            self._metrics_task.cancel()

    async def _metrics_loop(self) -> None:
        if self.metrics is None:
            self.metrics = await asyncio.to_thread(MetricsCollector)
        while True:
            started = time.monotonic()
            try:
                data = await asyncio.to_thread(self.metrics.sample)
            except Exception:  # noqa: BLE001
                log.exception("no se pudieron leer las métricas")
                data = {}
            data["session"] = {"locked": self.locked, "activity": self.activity,
                               "extension": any(a.role == "extension" for a in self.agents)}
            msg = {"type": "metrics", **data}
            for s in list(self.sessions.values()):
                if "metrics" in s.subscriptions:
                    await s.conn.send(msg)
            await asyncio.sleep(max(0.2, METRICS_INTERVAL - (time.monotonic() - started)))

    # --- desbloqueo ---------------------------------------------------------------

    def _unlock_msg(self, req: UnlockRequest) -> dict:
        return {"type": "unlock_request", "id": req.id, "nonce": req.nonce, "user": req.user,
                "service": req.service, "host": self.hostname,
                "expires_in": max(1, round(req.deadline - time.time()))}

    async def request_unlock(self, user: str, service: str, timeout: float, on_pending=None) -> str:
        if user != self.owner:
            return "user_mismatch"
        capable = [s for s in self.sessions.values()
                   if s.authed and self.store.devices.get(s.device_id, {}).get("unlock_key")]
        if not capable:
            return "unavailable"
        req = UnlockRequest(id=secrets.token_hex(8), nonce=crypto.nonce(), user=user, service=service,
                            future=asyncio.get_running_loop().create_future(),
                            deadline=time.time() + timeout)
        self.unlocks[req.id] = req
        names = []
        try:
            msg = self._unlock_msg(req)
            for s in capable:
                if await s.conn.send(msg):
                    req.devices.add(s.device_id)
                    names.append(self.store.devices[s.device_id].get("name"))
            if not req.devices:
                return "unavailable"
            if on_pending:
                await on_pending(names)
            await self.broadcast_agents({"type": "unlock", "state": "pending"})
            log.info("desbloqueo pedido para %s (%s), esperando al móvil", user, service)
            try:
                ok, device = await asyncio.wait_for(asyncio.shield(req.future), timeout)
            except asyncio.TimeoutError:
                await self.broadcast_agents({"type": "unlock", "state": "timeout"})
                return "timeout"
            state = "approved" if ok else "denied"
            log.info("desbloqueo %s desde %s", "aprobado" if ok else "rechazado", device)
            await self.broadcast_agents({"type": "unlock", "state": state, "device": device})
            return state
        finally:
            self.unlocks.pop(req.id, None)
            for dev_id in req.devices:
                s = self.sessions.get(dev_id)
                if s:
                    await s.conn.send({"type": "unlock_cancel", "id": req.id})

    async def _unlock_response(self, sess: PhoneSession, msg: dict) -> None:
        req = self.unlocks.get(msg.get("id"))
        if req is None or req.future.done() or sess.device_id not in req.devices:
            return
        dev = self.store.devices.get(sess.device_id, {})
        name = dev.get("name")
        if msg.get("denied"):
            req.future.set_result((False, name))
            return
        unlock_key = dev.get("unlock_key")
        message = crypto.unlock_message(self.store.server_id, sess.device_id, req.id, req.nonce, req.user)
        if unlock_key and crypto.verify(unlock_key, message, msg.get("signature")):
            req.future.set_result((True, name))
        else:
            log.warning("firma de desbloqueo no válida desde %s", sess.device_id)
            req.future.set_result((False, name))

    async def _handle_pam(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        conn = Connection(writer)
        try:
            if peer_uid(writer) not in self.pam_uids:
                await conn.send({"type": "result", "ok": False, "reason": "forbidden"})
                return
            msg = await read_message(reader, 5)
            if not msg or msg["type"] != "unlock" or not isinstance(msg.get("user"), str):
                await conn.send({"type": "result", "ok": False, "reason": "bad_request"})
                return
            timeout = min(max(float(msg.get("timeout") or 20), 3), UNLOCK_MAX_TIMEOUT)

            async def pending(names):
                await conn.send({"type": "pending", "devices": names})

            work = asyncio.create_task(self.request_unlock(
                msg["user"], str(msg.get("service") or "?")[:32], timeout, pending))
            # Si el ayudante de PAM se cierra (el usuario escribió la contraseña), se cancela.
            hangup = asyncio.create_task(reader.read(1))
            done, _ = await asyncio.wait({work, hangup}, return_when=asyncio.FIRST_COMPLETED)
            if work not in done:
                work.cancel()
                try:
                    await work
                except asyncio.CancelledError:
                    pass
                await self.broadcast_agents({"type": "unlock", "state": "cancelled"})
                return
            hangup.cancel()
            reason = work.result()
            await conn.send({"type": "result", "ok": reason == "approved", "reason": reason})
        except (ProtocolError, asyncio.TimeoutError, ValueError):
            await conn.send({"type": "result", "ok": False, "reason": "bad_request"})
        finally:
            conn.close()

    # --- agentes (extensión y CLI) ----------------------------------------------

    async def _handle_agent(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        conn = Connection(writer)
        uid = peer_uid(writer)
        if uid not in self.agent_uids:
            await conn.send({"type": "error", "code": "forbidden",
                             "message": f"Solo el usuario {self.owner} puede usar SysBridge"})
            conn.close()
            return
        agent = Agent(conn=conn, uid=uid)
        self.agents.add(agent)
        try:
            await conn.send(self.status())
            while True:
                msg = await read_message(reader)
                if msg is None:
                    return
                await self._agent_message(agent, msg)
        except ProtocolError as e:
            log.warning("agente: %s", e)
        finally:
            self.agents.discard(agent)
            conn.close()
            if agent.role == "extension":
                self.locked = None
                self.activity = {}

    async def _agent_message(self, agent: Agent, msg: dict) -> None:
        t = msg["type"]
        if t == "hello":
            agent.role = "extension" if msg.get("role") == "extension" else "cli"
            if agent.role == "extension":
                await self._notifications_sync(agent)
        elif t == "status":
            await agent.conn.send(self.status())
        elif t == "pair_start":
            await agent.conn.send(self.start_pairing())
            await self.broadcast_status()
        elif t == "pair_cancel":
            self.pairing = None
            await self.broadcast_status()
        elif t == "unpair":
            ok = await self.unpair(str(msg.get("device_id")))
            await agent.conn.send({"type": "unpair_result", "ok": ok})
        elif t == "ring":
            target = msg.get("device_id")
            sent = 0
            for dev_id, s in self.sessions.items():
                if target in (None, dev_id) and await s.conn.send({"type": "ring"}):
                    sent += 1
            await agent.conn.send({"type": "ring_result", "ok": sent > 0})
        elif t == "share":
            device_id = msg.get("device_id")
            error = await self.share(msg.get("kind"), msg.get("content"),
                                     device_id if isinstance(device_id, str) else None)
            await agent.conn.send({"type": "share_result", "ok": error is None,
                                   **({"error": error} if error else {})})
        elif t == "set_permission":
            ok = await self.set_permission(str(msg.get("device_id")), str(msg.get("permission")),
                                           bool(msg.get("allowed")))
            await agent.conn.send({"type": "permission_result", "ok": ok})
        elif t == "activity":
            self.activity = {k: str(msg.get(k) or "")[:200] for k in ("app", "app_id", "title")}
            self.activity["since"] = time.time()
        elif t == "session":
            self.locked = bool(msg.get("locked"))
        elif t in ("notification_action", "notification_dismiss"):
            await self._notification_to_phone(agent, msg)
        elif t == "file_reject":  # la extensión no puede guardar una subida (p. ej. no_space)
            if agent.role == "extension":
                self.files.extension_reject(msg)
        elif t == "command_result":
            fut = self.pending_commands.get(msg.get("id"))
            if fut and not fut.done():
                fut.set_result(msg)
        else:
            await agent.conn.send({"type": "error", "code": "unknown_type", "message": t})
