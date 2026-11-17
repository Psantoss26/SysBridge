"""Socket de agentes (extensión y CLI), solo para el dueño del PC."""

import asyncio
import logging
from dataclasses import dataclass

from .connection import Connection, peer_uid
from .protocol import ProtocolError, read_message

log = logging.getLogger("sysbridged")


@dataclass(eq=False)
class Agent:
    conn: Connection
    uid: int
    role: str = "cli"


class AgentLink:
    def __init__(self, daemon):
        self.daemon = daemon

    async def handle(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        d = self.daemon
        conn = Connection(writer)
        uid = peer_uid(writer)
        if uid not in d.agent_uids:
            await conn.send({"type": "error", "code": "forbidden",
                             "message": f"Solo el usuario {d.owner} puede usar SysBridge"})
            conn.close()
            return
        agent = Agent(conn=conn, uid=uid)
        d.agents.add(agent)
        try:
            await conn.send(d.status())
            while True:
                msg = await read_message(reader)
                if msg is None:
                    return
                await self._dispatch(agent, msg)
        except ProtocolError as e:
            log.warning("agente: %s", e)
        finally:
            d.agents.discard(agent)
            conn.close()
            await d.emit("on_agent_gone", agent)

    async def _dispatch(self, agent: Agent, msg: dict) -> None:
        t = msg["type"]
        handler = self.daemon.agent_handlers.get(t)
        if handler is None:
            await agent.conn.send({"type": "error", "code": "unknown_type", "message": t})
        else:
            await handler(agent, msg)
