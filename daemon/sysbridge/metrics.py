"""Recursos del PC: CPU, memoria, discos, red, GPU, temperaturas y procesos."""

import os
import platform
import shutil
import socket
import subprocess
import time

import psutil

# Interfaces virtuales que no interesan en el total de red.
_IGNORED_NICS = ("lo", "docker", "veth", "br-", "virbr", "vnet", "tun", "wg")
_IGNORED_FS = {"squashfs", "tmpfs", "devtmpfs", "overlay", "efivarfs", "fuse.portal", "nsfs"}
_CPU_SENSORS = (("coretemp", "Package id 0"), ("k10temp", "Tctl"), ("k10temp", "Tdie"),
                ("zenpower", "Tdie"), ("cpu_thermal", None), ("acpitz", None))


def local_addresses() -> list[str]:
    """IPv4 útiles para el QR: primero la LAN, Tailscale al final."""
    lan, tail = [], []
    for nic, addrs in psutil.net_if_addrs().items():
        if nic.startswith(_IGNORED_NICS) and not nic.startswith("tailscale"):
            continue
        for a in addrs:
            if a.family != socket.AF_INET or a.address.startswith("127."):
                continue
            (tail if nic.startswith("tailscale") or a.address.startswith("100.") else lan).append(a.address)
    return lan + tail


def wol_targets() -> list[dict]:
    """Interfaces físicas con su MAC y la difusión de su red, para encender el PC desde el móvil."""
    out = []
    for nic, addrs in psutil.net_if_addrs().items():
        if nic.startswith(_IGNORED_NICS) or nic.startswith("tailscale"):
            continue
        mac = next((a.address for a in addrs if a.family == psutil.AF_LINK), None)
        if not mac or mac == "00:00:00:00:00:00" or len(mac) != 17:
            continue
        bcast = next((a.broadcast for a in addrs if a.family == socket.AF_INET and a.broadcast), None)
        out.append({"mac": mac.lower(), "broadcast": bcast})
    return out


def _read(path: str) -> str:
    with open(path, encoding="utf-8") as f:
        return f.read()


def _field(path: str, prefix: str, sep: str) -> str | None:
    try:
        for line in _read(path).splitlines():
            if line.startswith(prefix):
                return line.split(sep, 1)[1].strip().strip('"')
    except OSError:
        pass
    return None


def _os_name() -> str:
    return _field("/etc/os-release", "PRETTY_NAME=", "=") or platform.system()


def _cpu_model() -> str:
    return _field("/proc/cpuinfo", "model name", ":") or platform.processor() or "CPU"


class MetricsCollector:
    def __init__(self):
        psutil.cpu_percent(percpu=True)
        for p in psutil.process_iter():
            try:
                p.cpu_percent(None)
            except psutil.Error:
                pass
        self._last_t = time.monotonic()
        self._last_net = self._net_totals()
        self._last_disk = psutil.disk_io_counters()
        self._nvidia = shutil.which("nvidia-smi")
        self._gpu_cache: list | None = None
        self._gpu_t = 0.0
        self.static = self._static_info()

    # --- información fija ---------------------------------------------------

    def _static_info(self) -> dict:
        gpus = [g["name"] for g in (self._gpus() or [])]
        return {
            "hostname": socket.gethostname(),
            "os": _os_name(),
            "kernel": platform.release(),
            "cpu_model": _cpu_model(),
            "cores": psutil.cpu_count(logical=False) or 0,
            "threads": psutil.cpu_count() or 0,
            "mem_total": psutil.virtual_memory().total,
            "gpus": gpus,
            "boot_time": psutil.boot_time(),
            "wol": wol_targets(),
        }

    # --- muestras -------------------------------------------------------------

    @staticmethod
    def _net_totals() -> tuple[int, int]:
        rx = tx = 0
        for nic, c in psutil.net_io_counters(pernic=True).items():
            if nic.startswith(_IGNORED_NICS) or nic.startswith("tailscale"):
                continue
            rx += c.bytes_recv
            tx += c.bytes_sent
        return rx, tx

    def _gpus(self) -> list | None:
        if not self._nvidia:
            return self._amd_gpus()
        now = time.monotonic()
        if self._gpu_cache is not None and now - self._gpu_t < 3:
            return self._gpu_cache
        fields = "name,utilization.gpu,memory.used,memory.total,temperature.gpu,power.draw,fan.speed"
        try:
            out = subprocess.run(
                [self._nvidia, f"--query-gpu={fields}", "--format=csv,noheader,nounits"],
                capture_output=True, text=True, timeout=3, check=True,
            ).stdout
        except (OSError, subprocess.SubprocessError):
            self._gpu_cache, self._gpu_t = [], now
            return []

        def num(v):
            try:
                return float(v)
            except ValueError:
                return None

        gpus = []
        for line in out.strip().splitlines():
            parts = [p.strip() for p in line.split(",")]
            if len(parts) != 7:
                continue
            gpus.append({
                "name": parts[0], "util": num(parts[1]),
                "mem_used": int(num(parts[2]) or 0) * 1024 * 1024,
                "mem_total": int(num(parts[3]) or 0) * 1024 * 1024,
                "temp": num(parts[4]), "power": num(parts[5]), "fan": num(parts[6]),
            })
        self._gpu_cache, self._gpu_t = gpus, now
        return gpus

    @staticmethod
    def _amd_gpus() -> list:
        gpus = []
        for card in sorted(os.listdir("/sys/class/drm")) if os.path.isdir("/sys/class/drm") else []:
            dev = f"/sys/class/drm/{card}/device"
            busy = f"{dev}/gpu_busy_percent"
            if "-" in card or not os.path.exists(busy):
                continue
            try:
                g = {"name": "GPU AMD", "util": float(_read(busy))}
                used, total = f"{dev}/mem_info_vram_used", f"{dev}/mem_info_vram_total"
                if os.path.exists(total):
                    g["mem_used"] = int(_read(used))
                    g["mem_total"] = int(_read(total))
                gpus.append(g)
            except (OSError, ValueError):
                continue
        return gpus

    @staticmethod
    def _temps() -> dict:
        try:
            sensors = psutil.sensors_temperatures()
        except (AttributeError, OSError):
            return {}
        temps = {}
        for chip, label in _CPU_SENSORS:
            for t in sensors.get(chip, []):
                if label is None or t.label == label:
                    temps["cpu"] = t.current
                    break
            if "cpu" in temps:
                break
        nvme = [t.current for t in sensors.get("nvme", []) if t.label in ("Composite", "")]
        if nvme:
            temps["disk"] = max(nvme)
        return temps

    @staticmethod
    def _disks() -> list:
        disks, seen = [], set()
        for part in psutil.disk_partitions(all=False):
            if part.fstype in _IGNORED_FS or part.device in seen:
                continue
            if part.mountpoint.startswith(("/snap", "/var/snap", "/boot", "/run")):
                continue
            seen.add(part.device)
            try:
                u = psutil.disk_usage(part.mountpoint)
            except OSError:
                continue
            disks.append({"mount": part.mountpoint, "fs": part.fstype,
                          "total": u.total, "used": u.used, "percent": u.percent})
        return disks

    @staticmethod
    def _procs(threads: int) -> dict:
        rows = []
        for p in psutil.process_iter(["name", "username", "memory_info", "create_time"]):
            try:
                cpu = p.cpu_percent(None)
            except psutil.Error:
                continue
            mem = p.info["memory_info"]
            rows.append({
                "pid": p.pid,
                "name": p.info["name"] or "?",
                "user": p.info["username"] or "",
                "cpu": round(cpu / max(threads, 1), 1),
                "mem": mem.rss if mem else 0,
                "started": round(p.info["create_time"] or 0),  # para no matar un PID reutilizado
            })
        by_cpu = sorted(rows, key=lambda r: r["cpu"], reverse=True)[:10]
        by_mem = sorted(rows, key=lambda r: r["mem"], reverse=True)[:10]
        return {"count": len(rows), "top_cpu": by_cpu, "top_mem": by_mem}

    def sample(self) -> dict:
        now = time.monotonic()
        dt = max(now - self._last_t, 0.001)
        self._last_t = now

        percpu = psutil.cpu_percent(percpu=True)
        freq = psutil.cpu_freq()
        vm = psutil.virtual_memory()
        sw = psutil.swap_memory()

        rx, tx = self._net_totals()
        lrx, ltx = self._last_net
        self._last_net = (rx, tx)

        dio = psutil.disk_io_counters()
        ldio = self._last_disk
        self._last_disk = dio
        disk_io = {"read": 0.0, "write": 0.0}
        if dio and ldio:
            disk_io = {"read": max(dio.read_bytes - ldio.read_bytes, 0) / dt,
                       "write": max(dio.write_bytes - ldio.write_bytes, 0) / dt}

        battery = None
        try:
            b = psutil.sensors_battery()
            if b:
                battery = {"percent": round(b.percent), "charging": bool(b.power_plugged)}
        except (AttributeError, OSError):
            pass

        return {
            "time": time.time(),
            "uptime": time.time() - self.static["boot_time"],
            "cpu": {
                "percent": round(sum(percpu) / max(len(percpu), 1), 1),
                "per_core": [round(c) for c in percpu],
                "freq": round(freq.current) if freq else None,
                "load": [round(x, 2) for x in os.getloadavg()],
            },
            "mem": {"total": vm.total, "used": vm.total - vm.available, "percent": vm.percent},
            "swap": {"total": sw.total, "used": sw.used, "percent": sw.percent},
            "disks": self._disks(),
            "disk_io": disk_io,
            "net": {"rx": max(rx - lrx, 0) / dt, "tx": max(tx - ltx, 0) / dt,
                    "addresses": local_addresses()},
            "gpu": self._gpus() or [],
            "temps": self._temps(),
            "battery": battery,
            "procs": self._procs(self.static["threads"]),
        }
