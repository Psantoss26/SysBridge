"""Mensajes JSON por líneas, iguales en los tres canales (móvil, agentes y PAM)."""

import asyncio
import json

MAX_LINE = 8 * 1024 * 1024


class ProtocolError(Exception):
    pass


def encode(msg: dict) -> bytes:
    return (json.dumps(msg, ensure_ascii=False, separators=(",", ":")) + "\n").encode()


async def read_message(reader: asyncio.StreamReader, timeout: float | None = None) -> dict | None:
    """Lee un mensaje. Devuelve None si el otro extremo cerró la conexión."""
    try:
        if timeout is None:
            line = await reader.readline()
        else:
            line = await asyncio.wait_for(reader.readline(), timeout)
    except ValueError as e:  # línea más larga que el límite del StreamReader
        raise ProtocolError("línea demasiado larga") from e
    except (ConnectionError, OSError):
        return None
    if not line or not line.endswith(b"\n"):
        return None
    try:
        msg = json.loads(line)
    except (json.JSONDecodeError, UnicodeDecodeError) as e:
        raise ProtocolError("JSON no válido") from e
    if not isinstance(msg, dict) or not isinstance(msg.get("type"), str):
        raise ProtocolError("mensaje sin tipo")
    return msg


async def send(writer: asyncio.StreamWriter, msg: dict) -> None:
    writer.write(encode(msg))
    await writer.drain()
