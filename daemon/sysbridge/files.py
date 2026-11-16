"""Envío de archivos entre el móvil y el PC: nombres seguros y transferencias.

El servicio no puede abrir los archivos del usuario: un proceso del usuario le pasa el descriptor ya
abierto por files.sock (SCM_RIGHTS). Los bytes van por una conexión TLS aparte que abre el móvil con
un token de un solo uso, acordado en la sesión principal.
"""

import asyncio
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
    `finished` se completa al acabar, para que esa conexión sepa cuándo cerrar."""
    id: str
    device_id: str
    name: str
    size: int
    fd: int
    token: str = field(default_factory=lambda: secrets.token_urlsafe(32))
    data: asyncio.Future = field(default_factory=lambda: asyncio.get_running_loop().create_future())
    finished: asyncio.Future = field(default_factory=lambda: asyncio.get_running_loop().create_future())
    task: asyncio.Task | None = None
    error: str | None = None

    def cancel(self, error: str) -> None:
        # Solo la primera: otra cancelación interrumpiría la espera del hilo en el finally.
        if self.error is None:
            self.error = error
            if self.task is not None:
                self.task.cancel()


class Transfers:
    token_ttl = 60.0  # para abrir la conexión de datos
    incoming_timeout = 15.0
    idle_timeout = 30.0  # sin avanzar (el móvil no lee o no contesta)

    def __init__(self, daemon):
        self.daemon = daemon
        # Una transferencia a la vez por móvil: lo que sale del PC espera su turno.
        self.locks: dict[str, asyncio.Lock] = {}
        self.active: dict[str, Transfer] = {}  # device_id → la que tiene el bloqueo
        self.tokens: dict[str, Transfer] = {}  # token → transferencia que aún espera su conexión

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
        async with self.locks.setdefault(t.device_id, asyncio.Lock()):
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
        """Conexión TLS que empezó con `file_data {id, token}`: se engancha a su transferencia y
        vive lo que ella."""
        token, tid = msg.get("token"), msg.get("id")
        t = self.tokens.get(token) if isinstance(token, str) else None
        if t is None or not isinstance(tid, str) or not secrets.compare_digest(tid.encode(), t.id.encode()):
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
            if t is not None and msg.get("id") == t.id:
                t.cancel(phone_error(msg.get("error")))

    def cancel_device(self, device_id: str, error: str) -> None:
        t = self.active.get(device_id)
        if t is not None:
            t.cancel(error)
