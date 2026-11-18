"""Servicio sysbridged: reúne las funciones y abre los sockets (móvil, agentes, archivos, PAM).

Cada función vive en su módulo (`commands`, `notifications`, `files`, `unlock`…) como una `Feature`
que declara los mensajes que atiende. Aquí solo queda lo común: el estado de los móviles, sus
permisos, olvidar un móvil y el reparto de mensajes y avisos.
"""

import asyncio
import logging
import os
import pwd
import socket
import ssl
import subprocess
from pathlib import Path

from . import DEFAULT_PORT, PROTOCOL_VERSION, __version__, crypto
from .agents import Agent, AgentLink
from .battery import PhoneStatus
from .commands import Commands
from .connection import Connection, FailureTracker, peer_uid
from .feature import Feature
from .files import Transfers
from .notifications import Notifications
from .pairing import Pairing
from .permissions import PERMISSIONS
from .phone import PhoneLink, PhoneSession
from .protocol import MAX_LINE
from .share import Share
from .store import Store
from .streams import Streams
from .macros import Macros
from .media import Media
from .pc_input import PcInput
from .rpc import Rpc
from .clipboard import Clipboard
from .telemetry import Telemetry
from .unlock import Unlock

log = logging.getLogger("sysbridged")


class Daemon:
    def __init__(self, *, owner: str, state_dir: Path, runtime_dir: Path,
                 port: int = DEFAULT_PORT, bind: str = "", pam_uids: set[int] | None = None,
                 battery_alerts: tuple[int, ...] = (80, 100), battery_low: int | None = 15):
        self.owner = owner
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
        self.failures = FailureTracker()
        self._servers: list[asyncio.base_events.Server] = []
        self._files_listener: socket.socket | None = None
        self._files_tasks: set[asyncio.Task] = set()

        self.phone_link = PhoneLink(self)
        self.agent_link = AgentLink(self)
        self.pairing = Pairing(self)
        self.telemetry = Telemetry(self)
        self.commands = Commands(self)
        self.share = Share(self)
        self.notifications = Notifications(self)
        self.phone_status = PhoneStatus(self, battery_alerts, battery_low)
        self.unlock = Unlock(self)
        self.files = Transfers(self)
        self.streams = Streams(self)
        self.pc_input = PcInput(self)
        self.media = Media(self)
        self.macros = Macros(self)
        self.rpc = Rpc(self)
        self.clipboard = Clipboard(self)
        self.features: list[Feature] = [self.pairing, self.telemetry, self.commands, self.share,
                                        self.notifications, self.phone_status, self.unlock, self.files,
                                        self.streams, self.pc_input, self.media, self.macros, self.rpc,
                                        self.clipboard]

        # Lo que no es de ninguna función en concreto.
        self.phone_handlers = {"ping": self._phone_ping, "unpair": self._phone_unpair}
        self.agent_handlers = {"hello": self._agent_hello, "status": self._agent_status,
                               "unpair": self._agent_unpair, "set_permission": self._agent_set_permission,
                               "rename_device": self._agent_rename}
        # Lo que este PC sabe hacer (welcome) y lo que entiende de la app (hello).
        self.capabilities: list[str] = ["permissions", "channels"]
        self.phone_capabilities: set[str] = set()
        self.channel_handlers = {}
        for f in self.features:
            for table, own in ((self.phone_handlers, f.phone_handlers), (self.agent_handlers, f.agent_handlers)):
                for t, method in own.items():
                    if t in table:
                        raise RuntimeError(f"dos funciones atienden el mensaje {t!r}")
                    table[t] = getattr(f, method)
            for kind, method in f.channels.items():
                if kind in self.channel_handlers:
                    raise RuntimeError(f"dos funciones atienden el canal {kind!r}")
                self.channel_handlers[kind] = getattr(f, method)
            self.capabilities += [c for c in f.capabilities if c not in self.capabilities]
            self.phone_capabilities.update(f.phone_capabilities)

    # --- arranque -------------------------------------------------------------

    async def start(self) -> None:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(self.cert_path, self.key_path)
        phone = await asyncio.start_server(self.phone_link.handle, host=self.bind or None, port=self.port,
                                           ssl=ctx, limit=MAX_LINE, ssl_handshake_timeout=10,
                                           reuse_address=True)
        self._servers.append(phone)
        for name, handler, mode in (("agent.sock", self.agent_link.handle, 0o666),
                                    ("pam.sock", self.unlock.handle_pam, 0o666),
                                    ("stream.sock", self._handle_stream, 0o666)):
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

    async def _handle_stream(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        if peer_uid(writer) not in self.agent_uids:
            conn = Connection(writer)
            await conn.send({"type": "stream_error", "error": "forbidden"})
            conn.close()
            return
        try:
            await self.streams.handle_panel(reader, writer)
        except Exception:  # noqa: BLE001
            log.exception("error en stream.sock")

    async def close(self, reason: str = "stop") -> None:
        """Para el servicio. Antes se despide de los móviles con [reason] (`poweroff`, `reboot` o
        `stop`): con el PC apagado, la app deja de buscarlo seguido."""
        for s in self._servers:
            s.close()
        await self._say_bye(reason)
        tasks = list(self._files_tasks)
        for task in tasks:
            task.cancel()
        if tasks:
            await asyncio.wait(tasks)
        for f in self.features:
            await f.close()
        if self._files_listener is not None:
            self._files_listener.close()
        for sess in list(self.sessions.values()):
            sess.conn.close()
        for a in list(self.agents):
            a.conn.close()

    async def _say_bye(self, reason: str) -> None:
        conns = [s.conn for s in self.sessions.values() if not s.conn.closed]
        if not conns:
            return
        tasks = [asyncio.ensure_future(c.send({"type": "bye", "reason": reason})) for c in conns]
        _, pending = await asyncio.wait(tasks, timeout=2)
        for t in pending:
            t.cancel()

    @staticmethod
    def shutdown_reason(jobs: str | None = None) -> str:
        """Por qué se para el servicio, según los trabajos pendientes de systemd: `poweroff`
        (apagar, también suspender a disco), `reboot` o `stop` (parada o reinicio del servicio)."""
        if jobs is None:
            try:
                jobs = subprocess.run(["systemctl", "list-jobs", "--no-legend", "--plain"],
                                      capture_output=True, text=True, timeout=2).stdout
            except (OSError, subprocess.SubprocessError):
                return "stop"
        units = {parts[1] for parts in map(str.split, jobs.splitlines())
                 if len(parts) >= 3 and parts[2] == "start"}
        if units & {"poweroff.target", "halt.target", "hibernate.target"}:
            return "poweroff"
        if units & {"reboot.target", "kexec.target", "soft-reboot.target"}:
            return "reboot"
        return "stop"

    # --- avisos a las funciones -----------------------------------------------------

    async def emit(self, hook: str, *args) -> None:
        """Llama al mismo método de todas las funciones; un fallo en una no frena a las demás."""
        for f in self.features:
            try:
                await getattr(f, hook)(*args)
            except Exception:  # noqa: BLE001
                log.exception("error en %s.%s", type(f).__name__, hook)

    # --- estado común -------------------------------------------------------------

    def device_name(self, device_id: str) -> str | None:
        return self.store.devices.get(device_id, {}).get("name")

    def extension(self) -> Agent | None:
        """La extensión conectada (la que ejecuta las órdenes en la sesión), si hay alguna."""
        return next((a for a in self.agents if a.role == "extension"), None)

    def server_info(self) -> dict:
        return {"id": self.store.server_id, "name": self.hostname, "user": self.owner,
                "port": self.port, "fingerprint": self.fingerprint, "version": __version__,
                "protocol": PROTOCOL_VERSION}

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
        return {"type": "status", "server": self.server_info(), "devices": devices,
                "pairing": self.pairing.status(), "unlock_pending": bool(self.unlock.requests)}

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
        await self.emit("on_permission", device_id, permission, bool(allowed))
        sess = self.sessions.get(device_id)
        if sess:  # surte efecto con la sesión abierta
            await sess.conn.send({"type": "permissions", "permissions": self.permissions(device_id)})
        await self.broadcast_status()
        return True

    async def unpair(self, device_id: str) -> bool:
        await self.emit("on_forget", device_id)
        sess = self.sessions.get(device_id)
        if sess:
            await sess.conn.send({"type": "unpaired"})
            sess.conn.close()
        removed = self.store.remove_device(device_id)
        if removed:
            log.info("móvil olvidado: %s", device_id)
        await self.broadcast_status()
        return removed

    async def broadcast_agents(self, msg: dict, role: str | None = None) -> None:
        for a in list(self.agents):
            if role is None or a.role == role:
                await a.conn.send(msg)

    async def broadcast_status(self) -> None:
        await self.broadcast_agents(self.status())

    # --- mensajes comunes -----------------------------------------------------------

    async def _phone_ping(self, sess: PhoneSession, msg: dict) -> None:
        await sess.conn.send({"type": "pong", "t": msg.get("t")})

    async def _phone_unpair(self, sess: PhoneSession, msg: dict) -> None:
        await self.unpair(sess.device_id)

    async def _agent_hello(self, agent: Agent, msg: dict) -> None:
        agent.role = "extension" if msg.get("role") == "extension" else "cli"
        await self.emit("on_agent_hello", agent)

    async def _agent_status(self, agent: Agent, msg: dict) -> None:
        await agent.conn.send(self.status())

    async def _agent_unpair(self, agent: Agent, msg: dict) -> None:
        ok = await self.unpair(str(msg.get("device_id")))
        await agent.conn.send({"type": "unpair_result", "ok": ok})

    async def _agent_rename(self, agent: Agent, msg: dict) -> None:
        dev = self.store.devices.get(msg.get("device_id")) if isinstance(msg.get("device_id"), str) else None
        name = msg.get("name").strip() if isinstance(msg.get("name"), str) else ""
        ok = dev is not None and 0 < len(name) <= 64 and name.isprintable()
        if ok:
            dev["name"] = name
            self.store.save()
            await self.broadcast_status()
        await agent.conn.send({"type": "rename_result", "ok": ok})

    async def _agent_set_permission(self, agent: Agent, msg: dict) -> None:
        ok = await self.set_permission(str(msg.get("device_id")), str(msg.get("permission")),
                                       bool(msg.get("allowed")))
        await agent.conn.send({"type": "permission_result", "ok": ok})
