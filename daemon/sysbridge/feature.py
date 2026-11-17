"""Base de las funciones del daemon.

Cada función (órdenes, notificaciones, archivos…) es un objeto con una referencia al daemon. Declara
qué mensajes atiende y reacciona a los momentos de la vida de un móvil. Así una función nueva es un
módulo nuevo y una línea en `Daemon.__init__`, sin tocar los bucles de las conexiones.
"""


class Feature:
    # type del mensaje → nombre del método. Los del móvil reciben (sess, msg); los de los agentes,
    # (agent, msg). Los del móvil solo llegan con la sesión autenticada.
    phone_handlers: dict[str, str] = {}
    agent_handlers: dict[str, str] = {}
    # Lo que se anuncia en el welcome, y lo que se acepta del hello del móvil.
    capabilities: tuple[str, ...] = ()
    phone_capabilities: tuple[str, ...] = ()
    # Canales de datos: `kind` de `channel_open` → método (reader, writer, msg, address). La conexión
    # es una TLS aparte, sin sesión; el método la atiende entera y la valida con su propio token.
    channels: dict[str, str] = {}

    def __init__(self, daemon):
        self.daemon = daemon

    async def on_connected(self, sess) -> None:
        """Sesión autenticada, después del welcome."""

    async def on_disconnected(self, sess) -> None:
        """La sesión vigente del móvil se ha cerrado (ya no está en `daemon.sessions`)."""

    async def on_permission(self, device_id: str, permission: str, allowed: bool) -> None:
        """El dueño ha cambiado un permiso de ese móvil."""

    async def on_forget(self, device_id: str) -> None:
        """El móvil se va a olvidar: soltar todo lo que se guarda de él."""

    async def on_subscriptions(self, sess) -> None:
        """El móvil cambió sus suscripciones (`subscribe`/`unsubscribe`)."""

    async def on_agent_hello(self, agent) -> None:
        """Un agente ha dicho quién es (`agent.role`)."""

    async def on_agent_gone(self, agent) -> None:
        """Un agente se ha desconectado."""

    async def close(self) -> None:
        """El daemon se para."""
