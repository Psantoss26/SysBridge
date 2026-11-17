"""Conexión con sysbridged: agent.sock (estado y órdenes) y files.sock (envío de archivos).

Cada conexión lee en su propio hilo y entrega lo que llega en el hilo de GTK con GLib.idle_add.
"""

import json
import os
import socket
import stat
import threading

from gi.repository import GLib

RUNTIME_DIR = os.environ.get("SYSBRIDGE_RUNTIME_DIR", "/run/sysbridge")
RECONNECT_SECONDS = 3


class AgentClient:
    def __init__(self, on_message, on_connected, on_disconnected):
        self._on_message = on_message
        self._on_connected = on_connected
        self._on_disconnected = on_disconnected
        self._sock: socket.socket | None = None
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, name="sysbridge-agent", daemon=True)
        self._next_rid = 0
        self._waiting: dict[str, object] = {}  # rid → callback(respuesta), en el hilo de GTK

    @property
    def connected(self) -> bool:
        return self._sock is not None

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        with self._lock:
            if self._sock is not None:
                try:
                    self._sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass

    def send(self, msg: dict) -> bool:
        data = (json.dumps(msg) + "\n").encode()
        with self._lock:
            if self._sock is None:
                return False
            try:
                self._sock.sendall(data)
                return True
            except OSError:
                return False

    def request(self, method: str, params: dict | None, device_id: str | None, callback) -> None:
        """Petición al móvil (SMS, contactos…). `callback(resp)` llega en el hilo de GTK con
        `{ok, data}` o `{ok: False, error}`; si no se pudo ni mandar, con `error: "no_service"`."""
        self._next_rid += 1
        rid = f"p{self._next_rid}"
        msg = {"type": "phone_request", "rid": rid, "method": method, "params": params or {}}
        if device_id:
            msg["device_id"] = device_id
        self._waiting[rid] = callback
        if not self.send(msg):
            self._waiting.pop(rid, None)
            GLib.idle_add(callback, {"ok": False, "error": "no_service"})

    def _resolve(self, msg: dict) -> None:
        cb = self._waiting.pop(msg.get("rid"), None)
        if cb is not None:
            cb(msg)

    def _fail_waiting(self) -> None:
        waiting, self._waiting = self._waiting, {}
        for cb in waiting.values():
            cb({"ok": False, "error": "no_service"})

    def _run(self) -> None:
        path = os.path.join(RUNTIME_DIR, "agent.sock")
        while not self._stop.is_set():
            s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                s.connect(path)
            except OSError:
                s.close()
                self._stop.wait(RECONNECT_SECONDS)
                continue
            with self._lock:
                self._sock = s
            self.send({"type": "hello", "role": "cli"})
            GLib.idle_add(self._on_connected)
            try:
                with s.makefile("r", encoding="utf-8") as f:
                    for line in f:
                        try:
                            msg = json.loads(line)
                        except ValueError:
                            continue
                        if isinstance(msg, dict) and msg.get("type") == "phone_response":
                            GLib.idle_add(self._resolve, msg)
                        elif isinstance(msg, dict):
                            GLib.idle_add(self._on_message, msg)
            except (OSError, ValueError):
                pass
            with self._lock:
                self._sock = None
            s.close()
            GLib.idle_add(self._fail_waiting)
            GLib.idle_add(self._on_disconnected)
            if not self._stop.is_set():
                self._stop.wait(RECONNECT_SECONDS)


class FileSender:
    """Envía un archivo por files.sock en un hilo. `on_progress(sent, size)` y `on_done(error|None)`
    llegan en el hilo de GTK. `cancel()` corta la conexión, y el servicio cancela el envío."""

    def __init__(self, path: str, device_id: str | None, on_progress, on_done):
        self.path = path
        self.name = os.path.basename(path) or path
        self._device_id = device_id
        self._on_progress = on_progress
        self._on_done = on_done
        self._sock: socket.socket | None = None
        self._cancelled = False

    def start(self) -> None:
        threading.Thread(target=self._run, name="sysbridge-send", daemon=True).start()

    def cancel(self) -> None:
        self._cancelled = True
        s = self._sock
        if s is not None:
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def _finish(self, error: str | None) -> None:
        GLib.idle_add(self._on_done, "cancelled" if self._cancelled and error else error)

    def _run(self) -> None:
        try:
            fd = os.open(self.path, os.O_RDONLY | os.O_CLOEXEC | os.O_NONBLOCK)  # sin colgarse en una FIFO
        except OSError:
            self._finish("read_failed")
            return
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self._sock = s
        try:
            if not stat.S_ISREG(os.fstat(fd).st_mode):
                self._finish("bad_args")
                return
            os.set_blocking(fd, True)
            try:
                s.connect(os.path.join(RUNTIME_DIR, "files.sock"))
            except OSError:
                self._finish("no_service")
                return
            msg = {"type": "send_file", "name": self.name}
            if self._device_id:
                msg["device_id"] = self._device_id
            socket.send_fds(s, [(json.dumps(msg) + "\n").encode()], [fd])
            os.close(fd)
            fd = -1
            with s.makefile("r", encoding="utf-8") as f:
                for line in f:
                    r = json.loads(line)
                    if r.get("type") == "send_file_progress":
                        GLib.idle_add(self._on_progress, r.get("sent", 0), r.get("size", 0))
                    elif r.get("type") in ("send_file_result", "error"):
                        self._finish(None if r.get("ok") is True else (r.get("error") or r.get("code")))
                        return
            self._finish("cancelled")
        except (OSError, ValueError):
            self._finish("cancelled")
        finally:
            if fd >= 0:
                os.close(fd)
            s.close()
