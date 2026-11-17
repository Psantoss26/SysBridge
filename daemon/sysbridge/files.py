"""Envío de archivos entre el móvil y el PC: nombres seguros y transferencias.

El servicio no puede abrir los archivos del usuario: un proceso del usuario le pasa el descriptor ya
abierto por files.sock (SCM_RIGHTS). Los bytes van por una conexión TLS aparte que abre el móvil con
un token de un solo uso, acordado en la sesión principal.
"""

import asyncio
import contextlib
import fcntl
import hashlib
import json
import logging
import mimetypes
import os
import re
import secrets
import socket
import stat
import struct
import unicodedata
from dataclasses import dataclass, field

from .feature import Feature
from .protocol import ProtocolError, encode, read_message

log = logging.getLogger("sysbridged")

NAME_MAX_BYTES = 200
FALLBACK_NAME = "archivo"
# Controles (Cc), formato (Cf, p. ej. U+202E que falsea extensiones), sustitutos sueltos (Cs) y separadores de línea/párrafo.
QUITAR = {"Cc", "Cf", "Cs", "Zl", "Zp"}
EXT_MAX = 16  # largo máximo (con el punto) de lo que se trata como extensión
CHUNK = 256 * 1024
FILE_MAX_SIZE = 64 * 1024**3
REQUEST_MAX = 64 * 1024  # una petición de files.sock es una línea corta
REQUEST_TIMEOUT = 10
PROGRESS_INTERVAL = 0.5  # como mucho un aviso de progreso cada 0,5 s o cada 1 %
# Lo que el móvil puede poner en `error` (no_space, bad_hash…); si no cuadra, queda en `cancelled`.
PHONE_ERROR = re.compile(r"[a-z_]{1,32}")
OFFER_ID = re.compile(r"[A-Za-z0-9_-]{1,64}")  # el id que pone el móvil a lo que ofrece
DRAIN_TIMEOUT = 5.0  # tras un file_result de error, lo que se espera a que el móvil deje de mandar


def clean_name(name: str) -> str:
    """Deja solo un nombre de archivo sin ruta, sin controles y que cabe en NAME_MAX_BYTES."""
    name = name.rsplit("/", 1)[-1]
    name = "".join(c for c in name if unicodedata.category(c) not in QUITAR)
    name = name.lstrip(". ")
    if len(name.encode()) > NAME_MAX_BYTES:
        root, dot, ext = name.rpartition(".")
        if not dot or not root or len(ext) + 1 > EXT_MAX:
            root, ext = name, ""
        else:
            ext = "." + ext
        # Se recorta la raíz por caracteres, así nunca se parte un carácter UTF-8.
        while root and len((root + ext).encode()) > NAME_MAX_BYTES:
            root = root[:-1]
        name = root + ext
    return name or FALLBACK_NAME


def phone_error(value) -> str:
    return value if isinstance(value, str) and PHONE_ERROR.fullmatch(value) else "cancelled"


def readable_file(fd: int) -> int | None:
    """Tamaño del archivo si el descriptor es un archivo normal abierto para leer; si no, None."""
    try:
        st = os.fstat(fd)
        mode = fcntl.fcntl(fd, fcntl.F_GETFL) & os.O_ACCMODE
    except OSError:
        return None
    if not stat.S_ISREG(st.st_mode) or mode not in (os.O_RDONLY, os.O_RDWR):
        return None
    return st.st_size


def writable_file(fd: int) -> bool:
    """Si el descriptor es un archivo normal abierto para escribir, sin O_APPEND (pwrite no
    respetaría el desplazamiento)."""
    try:
        st = os.fstat(fd)
        flags = fcntl.fcntl(fd, fcntl.F_GETFL)
    except OSError:
        return False
    return stat.S_ISREG(st.st_mode) and flags & os.O_ACCMODE in (os.O_WRONLY, os.O_RDWR) \
        and not flags & os.O_APPEND


def pwrite_all(fd: int, data: bytes, offset: int) -> None:
    view = memoryview(data)
    while view:
        n = os.pwrite(fd, view, offset)
        view, offset = view[n:], offset + n


def sync_and_size(fd: int) -> int:
    os.fsync(fd)
    return os.fstat(fd).st_size


def cut(writer: asyncio.StreamWriter) -> None:
    """Corta la conexión de datos en el acto: RST, sin esperar a que el móvil lea lo que queda."""
    sock = writer.get_extra_info("socket")
    try:
        if sock is not None:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
    except OSError:
        pass
    writer.transport.abort()


async def send_line(writer: asyncio.StreamWriter, msg: dict) -> bool:
    try:
        writer.write(encode(msg))
        await asyncio.wait_for(writer.drain(), 10)
        return True
    except (ConnectionError, OSError, asyncio.TimeoutError, RuntimeError):
        return False


async def wait_quietly(aw: asyncio.Future) -> None:
    """Espera a que acabe `aw` aunque cancelen a quien espera (p. ej. una segunda cancelación). Hace
    falta antes de cerrar un descriptor que un hilo aún puede estar usando. Si hubo cancelación
    mientras, se relanza al final."""
    cancelled = False
    while not aw.done():
        try:
            await asyncio.wait({aw})
        except asyncio.CancelledError:
            cancelled = True
    if cancelled:
        raise asyncio.CancelledError


async def drain_until_eof(reader: asyncio.StreamReader) -> None:
    """Lee hasta que el otro extremo cierre, sin guardar nada."""
    try:
        while await reader.read(4096):
            pass
    except (ConnectionError, OSError):
        pass


@dataclass(eq=False)
class Transfer:
    """Una transferencia con un móvil. `data` recibe (reader, writer) de la conexión de datos, y
    `finished` se completa al acabar, para que esa conexión (y la de la extensión, en la subida)
    sepa cuándo cerrar. En la subida, `phone_id` es el id que puso el móvil y `claim` recibe el
    descriptor que manda la extensión."""
    id: str
    device_id: str
    name: str
    size: int
    fd: int | None = None
    phone_id: str | None = None
    token: str = field(default_factory=lambda: secrets.token_urlsafe(32))
    data: asyncio.Future = field(default_factory=lambda: asyncio.get_running_loop().create_future())
    finished: asyncio.Future = field(default_factory=lambda: asyncio.get_running_loop().create_future())
    claim: asyncio.Future = field(default_factory=lambda: asyncio.get_running_loop().create_future())
    task: asyncio.Task | None = None
    error: str | None = None
    result: str | None = "cancelled"  # al acabar la subida: None (bien) o el error

    def cancel(self, error: str) -> None:
        # Solo la primera: otra cancelación interrumpiría la espera del hilo en el finally.
        if self.error is None:
            self.error = error
            if self.task is not None:
                self.task.cancel()


class Transfers(Feature):
    phone_handlers = {"file_offer": "phone_message", "file_reject": "phone_message"}
    agent_handlers = {"file_reject": "agent_reject"}
    capabilities = ("files",)
    phone_capabilities = ("files",)
    channels = {"file": "data_connection"}
    token_ttl = 60.0  # para abrir la conexión de datos
    incoming_timeout = 15.0
    idle_timeout = 30.0  # sin avanzar (el móvil no lee o no contesta)

    def __init__(self, daemon):
        super().__init__(daemon)
        # Una transferencia a la vez por móvil: lo que sale del PC espera su turno; lo que ofrece el
        # móvil, si el turno no está libre, se rechaza con `busy`.
        self.locks: dict[str, asyncio.Lock] = {}
        self.waiting: dict[str, int] = {}  # device_id → envíos esperando el bloqueo
        self.active: dict[str, Transfer] = {}  # device_id → la que tiene el bloqueo
        self.tokens: dict[str, Transfer] = {}  # token → transferencia que aún espera su conexión
        self.incoming: dict[str, Transfer] = {}  # transfer_id → subida que espera el descriptor
        self.tasks: set[asyncio.Task] = set()  # las subidas en marcha

    async def on_permission(self, device_id: str, permission: str, allowed: bool) -> None:
        if permission == "files" and not allowed:
            self.cancel_device(device_id, "forbidden")

    async def on_forget(self, device_id: str) -> None:
        self.cancel_device(device_id, "cancelled")

    async def agent_reject(self, agent, msg: dict) -> None:
        # La extensión no puede guardar una subida (p. ej. no_space); la CLI no tiene nada que decir.
        if agent.role == "extension":
            self.extension_reject(msg)

    async def close(self) -> None:
        for t in list(self.active.values()):
            t.cancel("cancelled")
        tasks = list(self.tasks)
        for task in tasks:
            task.cancel()
        if tasks:
            await asyncio.wait(tasks)

    @contextlib.asynccontextmanager
    async def _turn(self, device_id: str):
        lock = self.locks.setdefault(device_id, asyncio.Lock())
        self.waiting[device_id] = self.waiting.get(device_id, 0) + 1
        try:
            await lock.acquire()
        finally:
            self.waiting[device_id] -= 1
        try:
            yield
        finally:
            lock.release()

    # --- files.sock -----------------------------------------------------------

    async def handle_files_socket(self, sock: socket.socket) -> None:
        """Una conexión de files.sock: un descriptor y una línea JSON, una sola transferencia."""
        fd = writer = work = hangup = None
        try:
            try:
                msg, fd = await asyncio.wait_for(self._read_request(sock), REQUEST_TIMEOUT)
            except (asyncio.TimeoutError, ProtocolError) as e:  # TimeoutError es un OSError: va antes
                _r, writer = await asyncio.open_unix_connection(sock=sock)
                code = "timeout" if isinstance(e, asyncio.TimeoutError) else "bad_args"
                await send_line(writer, {"type": "error", "code": code, "message": "Petición no válida"})
                return
            except OSError:
                return
            reader, writer = await asyncio.open_unix_connection(sock=sock)
            if msg["type"] == "receive_file":
                fd, received = None, fd  # desde aquí es de _claim (o de la subida)
                await self._claim(msg, received, reader, writer)
                return
            if msg["type"] != "send_file":
                await send_line(writer, {"type": "error", "code": "unknown_type", "message": msg["type"]})
                return
            transfer, error = self._prepare_send(msg, fd)
            if transfer is not None:
                work = transfer.task = asyncio.create_task(self._send(transfer, writer))
                # Si quien pidió cierra (Ctrl-C en la CLI), se cancela.
                hangup = asyncio.create_task(drain_until_eof(reader))
                await asyncio.wait({work, hangup}, return_when=asyncio.FIRST_COMPLETED)
                if not work.done():
                    transfer.cancel("cancelled")
                await asyncio.wait({work})
                if work.cancelled():
                    error = transfer.error or "cancelled"
                elif work.exception() is not None:
                    log.error("error enviando %s", transfer.name, exc_info=work.exception())
                    error = "cancelled"
                else:
                    error = work.result()
                dev = self.daemon.store.devices.get(transfer.device_id, {}).get("name")
                if error is None:
                    log.info("archivo enviado a %s: %s (%d bytes)", dev, transfer.name, transfer.size)
                else:
                    log.info("envío de %s a %s sin terminar: %s", transfer.name, dev, error)
                if hangup.done():
                    return  # ya no hay a quién contestar
            await send_line(writer, {"type": "send_file_result", "ok": error is None,
                                     **({"error": error} if error else {})})
        finally:
            for task in (work, hangup):
                if task is not None and not task.done():
                    if task is work:
                        transfer.cancel("cancelled")
                    else:
                        task.cancel()
                    await wait_quietly(task)  # el envío lee del descriptor: que acabe antes de cerrarlo
            if fd is not None:
                os.close(fd)
            if writer is not None:
                writer.close()
            else:
                sock.close()

    async def _read_request(self, sock: socket.socket) -> tuple[dict, int | None]:
        """Lee la línea de la petición y el descriptor que la acompaña (con ella o antes, p. ej. con
        el byte \\0 que manda Gio.UnixConnection.send_fd). Devuelve el fd solo si llegó uno."""
        loop = asyncio.get_running_loop()
        buf, fds = b"", []
        try:
            while b"\n" not in buf:
                try:
                    data, new, _flags, _addr = socket.recv_fds(sock, REQUEST_MAX, 1, socket.MSG_CMSG_CLOEXEC)
                except BlockingIOError:
                    ready = loop.create_future()
                    loop.add_reader(sock.fileno(), lambda: ready.done() or ready.set_result(None))
                    try:
                        await ready
                    finally:
                        loop.remove_reader(sock.fileno())
                    continue
                fds += new
                if not data:
                    raise ProtocolError("cerrado antes de la petición")
                buf = (buf + data).lstrip(b"\0")
                if len(buf) > REQUEST_MAX:
                    raise ProtocolError("petición demasiado larga")
            try:
                msg = json.loads(buf.split(b"\n", 1)[0])
            except (json.JSONDecodeError, UnicodeDecodeError) as e:
                raise ProtocolError("JSON no válido") from e
            if not isinstance(msg, dict) or not isinstance(msg.get("type"), str):
                raise ProtocolError("mensaje sin tipo")
        except BaseException:
            for f in fds:
                os.close(f)
            raise
        if len(fds) != 1:
            for f in fds:
                os.close(f)
            return msg, None
        return msg, fds[0]

    async def _claim(self, msg: dict, fd: int | None, reader: asyncio.StreamReader,
                     writer: asyncio.StreamWriter) -> None:
        """`receive_file`: la extensión pasa el descriptor donde escribir una subida. El primero que
        llega gana; vive hasta que acaba la subida y entonces recibe `file_done`."""
        tid = msg.get("transfer_id")
        if not isinstance(tid, str):
            if fd is not None:
                os.close(fd)
            await send_line(writer, {"type": "error", "code": "bad_args", "message": "Petición no válida"})
            return
        t = self.incoming.get(tid)
        if fd is None or not writable_file(fd):
            error = "bad_args"  # no gana: la subida sigue esperando un receive_file bueno
        elif t is None or t.claim.done():
            error = "cancelled"
        else:
            error = None
        if error is not None:
            if fd is not None:
                os.close(fd)
            await send_line(writer, {"type": "file_done", "transfer_id": tid, "ok": False, "error": error})
            return
        t.claim.set_result(fd)  # la subida lo cierra
        hangup = asyncio.create_task(drain_until_eof(reader))
        try:
            await asyncio.wait({hangup, t.finished}, return_when=asyncio.FIRST_COMPLETED)
            if t.finished.done():
                await send_line(writer, {"type": "file_done", "transfer_id": tid, "ok": t.result is None,
                                         **({"error": t.result} if t.result else {})})
        finally:
            hangup.cancel()
            if not t.finished.done():
                t.cancel("cancelled")  # la extensión se fue: ya no hay dónde dejar el archivo

    def _prepare_send(self, msg: dict, fd: int | None) -> tuple[Transfer | None, str | None]:
        """Comprueba la petición y elige el móvil. Devuelve la transferencia o el error."""
        name, device_id = msg.get("name"), msg.get("device_id")
        size = readable_file(fd) if fd is not None else None
        if not isinstance(name, str) or size is None or size > FILE_MAX_SIZE \
                or not (device_id is None or isinstance(device_id, str)):
            return None, "bad_args"
        targets = [s for dev_id, s in self.daemon.sessions.items() if device_id in (None, dev_id)]
        if not targets:
            return None, "not_connected"
        if len(targets) > 1:
            return None, "ambiguous"
        sess = targets[0]
        if "files" not in sess.capabilities:
            return None, "unsupported"
        if not self.daemon.permissions(sess.device_id)["files"]:
            return None, "forbidden"
        return Transfer(id=secrets.token_hex(8), device_id=sess.device_id, name=clean_name(name),
                        size=size, fd=fd), None

    async def _send(self, t: Transfer, client: asyncio.StreamWriter) -> str | None:
        """Espera el turno del móvil, le ofrece el archivo y se lo manda. Devuelve None o el error."""
        async with self._turn(t.device_id):
            # Mientras esperaba pudo irse el móvil o perder el permiso.
            sess = self.daemon.sessions.get(t.device_id)
            if sess is None:
                return "not_connected"
            if not self.daemon.permissions(t.device_id)["files"]:
                return "forbidden"
            self.active[t.device_id] = t
            self.tokens[t.token] = t
            replied = False
            try:
                mime = mimetypes.guess_type(t.name)[0] or "application/octet-stream"
                if not await sess.conn.send({"type": "file_offer", "id": t.id, "name": t.name, "size": t.size,
                                             "mime": mime, "token": t.token}):
                    return "not_connected"
                try:
                    reader, writer = await asyncio.wait_for(asyncio.shield(t.data), self.token_ttl)
                except asyncio.TimeoutError:
                    return "timeout"
                error = await self._download(t, reader, writer, client)
                replied = error is None or error not in ("timeout", "not_connected", "read_failed")
                return error
            finally:
                self.tokens.pop(t.token, None)
                if self.active.get(t.device_id) is t:
                    del self.active[t.device_id]
                if t.data.done() and not replied:
                    cut(t.data.result()[1])
                if not t.finished.done():
                    t.finished.set_result(None)

    async def _download(self, t: Transfer, reader: asyncio.StreamReader, writer: asyncio.StreamWriter,
                        client: asyncio.StreamWriter) -> str | None:
        """Bajada: el PC manda `size` bytes y `file_end`, y el móvil contesta `file_result`."""
        loop = asyncio.get_running_loop()
        sha = hashlib.sha256()
        sent = last_sent = 0
        last_time = loop.time()
        step = max(1, t.size // 100)
        read = None
        try:
            while sent < t.size:
                # El hilo sigue leyendo aunque se cancele la espera: se le deja acabar (ver finally).
                read = asyncio.ensure_future(asyncio.to_thread(os.pread, t.fd, min(CHUNK, t.size - sent), sent))
                try:
                    chunk = await asyncio.shield(read)
                except OSError:
                    return "read_failed"
                if not chunk:
                    return "read_failed"  # el archivo encogió mientras se enviaba
                sha.update(chunk)
                writer.write(chunk)
                await asyncio.wait_for(writer.drain(), self.idle_timeout)
                sent += len(chunk)
                now = loop.time()
                if sent - last_sent >= step or now - last_time >= PROGRESS_INTERVAL:
                    last_sent, last_time = sent, now
                    await send_line(client, {"type": "send_file_progress", "sent": sent, "size": t.size})
            writer.write(encode({"type": "file_end", "sha256": sha.hexdigest()}))
            await asyncio.wait_for(writer.drain(), self.idle_timeout)
            reply = await read_message(reader, self.idle_timeout)
        except asyncio.TimeoutError:
            return "timeout"
        except (ConnectionError, OSError, ProtocolError):
            return "not_connected"
        finally:
            if read is not None and not read.done():
                await wait_quietly(read)
        if reply is None:
            return "not_connected"
        if reply["type"] == "file_result" and reply.get("ok") is True:
            return None
        return phone_error(reply.get("error"))

    # --- conexión de datos ------------------------------------------------------

    async def data_connection(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter,
                              msg: dict, address: str) -> None:
        """Conexión TLS que empezó con `channel_open {kind: "file", id, token}` (o el antiguo
        `file_data {id, token}`): se engancha a su transferencia y
        vive lo que ella."""
        token, tid = msg.get("token"), msg.get("id")
        t = self.tokens.get(token) if isinstance(token, str) else None
        # En la subida, el id es el que puso el móvil en su file_offer.
        if t is None or not isinstance(tid, str) \
                or not secrets.compare_digest(tid.encode(), (t.phone_id or t.id).encode()):
            self.daemon.failures.fail(address)
            log.warning("conexión de datos con un token no válido desde %s", address)
            await send_line(writer, {"type": "error", "code": "bad_token",
                                     "message": "Token de transferencia no válido"})
            return
        del self.tokens[token]  # un solo uso
        t.data.set_result((reader, writer))
        await t.finished

    # --- sesión del móvil ---------------------------------------------------------

    async def phone_message(self, sess, msg: dict) -> None:
        if msg["type"] == "file_reject":  # el móvil no quiere (o no puede) lo que le ofrece el PC
            t = self.active.get(sess.device_id)
            if t is not None and t.phone_id is None and msg.get("id") == t.id:
                t.cancel(phone_error(msg.get("error")))
        elif msg["type"] == "file_offer":
            await self._offer(sess, msg)

    def extension_reject(self, msg: dict) -> None:
        """`file_reject {transfer_id, error}` de la extensión (p. ej. `no_space`), antes de pasar el
        descriptor."""
        tid = msg.get("transfer_id")
        t = self.incoming.get(tid) if isinstance(tid, str) else None
        if t is not None and not t.claim.done():
            t.cancel(phone_error(msg.get("error")))

    # --- subida (móvil → PC) ----------------------------------------------------

    async def _offer(self, sess, msg: dict) -> None:
        """`file_offer` del móvil: lo comprueba, toma el turno del móvil y arranca la subida."""
        pid, name, size = msg.get("id"), msg.get("name"), msg.get("size")
        dev = sess.device_id
        lock = self.locks.setdefault(dev, asyncio.Lock())
        if not isinstance(pid, str) or not OFFER_ID.fullmatch(pid) or not isinstance(name, str) \
                or type(size) is not int or not 0 <= size <= FILE_MAX_SIZE:
            error = "bad_args"
        elif not self.daemon.permissions(dev)["files"]:
            error = "forbidden"
        elif lock.locked() or self.waiting.get(dev):
            error = "busy"
        elif self.daemon.extension() is None:
            error = "no_session"
        else:
            error = None
        if error is not None:
            reply_id = pid if isinstance(pid, str) and len(pid) <= 64 else ""
            await sess.conn.send({"type": "file_reject", "id": reply_id, "error": error})
            return
        # Libre y sin nadie esperando: se toma sin ceder el turno a otra tarea.
        await lock.acquire()
        t = Transfer(id=secrets.token_hex(8), device_id=dev, name=clean_name(name), size=size, phone_id=pid)
        self.active[dev] = t
        t.task = asyncio.create_task(self._upload(t, sess))
        runner = asyncio.create_task(self._run_upload(t, sess))
        for task in (t.task, runner):
            self.tasks.add(task)
            task.add_done_callback(self.tasks.discard)
        # En una llamada de vuelta: se libera aunque cancelen la tarea antes de que empiece.
        runner.add_done_callback(lambda _task: self._upload_finished(t, lock))

    def _upload_finished(self, t: Transfer, lock: asyncio.Lock) -> None:
        if self.active.get(t.device_id) is t:
            del self.active[t.device_id]
        lock.release()
        if not t.finished.done():
            t.finished.set_result(None)

    async def _upload(self, t: Transfer, sess) -> str | None:
        """Espera el descriptor de la extensión, acepta y escribe. Devuelve None o el error; el
        resultado lo cuenta _run_upload."""
        self.incoming[t.id] = t
        try:
            dev = self.daemon.store.devices.get(t.device_id, {}).get("name")
            await self.daemon.broadcast_agents({"type": "file_incoming", "transfer_id": t.id,
                                                "device_id": t.device_id, "device": dev, "name": t.name,
                                                "size": t.size}, role="extension")
            try:
                t.fd = await asyncio.wait_for(asyncio.shield(t.claim), self.incoming_timeout)
            except asyncio.TimeoutError:
                return "no_session"
            finally:
                self.incoming.pop(t.id, None)
            self.tokens[t.token] = t
            if not await sess.conn.send({"type": "file_accept", "id": t.phone_id, "token": t.token}):
                return "not_connected"
            try:
                reader, _writer = await asyncio.wait_for(asyncio.shield(t.data), self.token_ttl)
            except asyncio.TimeoutError:
                return "timeout"
            return await self._write(t, reader)
        finally:
            self.incoming.pop(t.id, None)
            self.tokens.pop(t.token, None)
            if not t.claim.done():
                t.claim.cancel()  # un receive_file que llegue tarde recibe cancelled
            elif not t.claim.cancelled():
                os.close(t.claim.result())  # ningún hilo lo usa ya: _write espera al suyo
                t.fd = None

    async def _write(self, t: Transfer, reader: asyncio.StreamReader) -> str | None:
        """Subida: el móvil manda `size` bytes y `file_end`. Se escriben con pwrite, se compara la
        huella y se hace fsync."""
        sha = hashlib.sha256()
        got = 0
        job = None
        try:
            while got < t.size:
                # Bloques de CHUNK (o lo que falte), sin leer nunca más allá de `size`.
                want = min(CHUNK, t.size - got)
                chunk = bytearray()
                while len(chunk) < want:
                    part = await asyncio.wait_for(reader.read(want - len(chunk)), self.idle_timeout)
                    if not part:
                        return "incomplete"
                    chunk += part
                sha.update(chunk)
                # Como en la bajada: el hilo acaba aunque se cancele la espera (ver finally).
                job = asyncio.ensure_future(asyncio.to_thread(pwrite_all, t.fd, chunk, got))
                try:
                    await asyncio.shield(job)
                except OSError:
                    return "write_failed"
                got += len(chunk)
            end = await asyncio.wait_for(read_message(reader), self.idle_timeout)
            if end is None or end["type"] != "file_end":
                return "incomplete"
            digest = end.get("sha256")
            if not isinstance(digest, str) or not digest.isascii() \
                    or not secrets.compare_digest(digest.lower(), sha.hexdigest()):
                return "bad_hash"
            job = asyncio.ensure_future(asyncio.to_thread(sync_and_size, t.fd))
            try:
                written = await asyncio.shield(job)
            except OSError:
                return "write_failed"
            return None if written == t.size else "write_failed"
        except asyncio.TimeoutError:  # TimeoutError es un OSError: va antes
            return "timeout"
        except (ConnectionError, OSError, ProtocolError):
            return "incomplete"
        finally:
            if job is not None and not job.done():
                await wait_quietly(job)

    async def _run_upload(self, t: Transfer, sess) -> None:
        """Espera a la subida y cuenta cómo acabó: al móvil (file_reject antes de aceptar, file_result
        después) y, al completar `finished`, a la extensión (file_done)."""
        closing = False
        while not t.task.done():
            try:
                await asyncio.wait({t.task})
            except asyncio.CancelledError:  # el servicio se cierra
                closing = True
                t.cancel("cancelled")
        if t.task.cancelled():
            error = t.error or "cancelled"
        elif t.task.exception() is not None:
            log.error("error recibiendo %s", t.name, exc_info=t.task.exception())
            error = "write_failed"
        else:
            error = t.task.result()
        t.result = error
        dev = self.daemon.store.devices.get(t.device_id, {}).get("name")
        if error is None:
            log.info("archivo recibido de %s: %s (%d bytes)", dev, t.name, t.size)
        else:
            log.info("recepción de %s desde %s sin terminar: %s", t.name, dev, error)
        if not t.data.done():
            # Sin conexión de datos (aún no se aceptó, o el móvil no llegó a abrirla).
            await sess.conn.send({"type": "file_reject", "id": t.phone_id, "error": error})
            return
        reader, writer = t.data.result()
        replied = await send_line(writer, {"type": "file_result", "ok": error is None,
                                           **({"error": error} if error else {})})
        if error is not None:
            # El móvil puede seguir mandando: se lee y se tira hasta que cierre, para que le llegue el
            # file_result antes de cerrar (si no, el cierre con datos sin leer es un RST).
            drained = False
            if replied and not closing:
                try:
                    await asyncio.wait_for(drain_until_eof(reader), DRAIN_TIMEOUT)
                    drained = True
                except asyncio.TimeoutError:
                    pass
            if not drained:
                cut(writer)

    def cancel_device(self, device_id: str, error: str) -> None:
        t = self.active.get(device_id)
        if t is not None:
            t.cancel(error)
