"""Fase 2: el móvil controla el PC (ratón y teclado, multimedia, macros, energía, WoL, procesos)."""
import asyncio
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_sysbridge import Agent, SysBridgeTest  # noqa: E402

from sysbridge.macros import clean_macros  # noqa: E402
from sysbridge.pc_input import clean_pc_input  # noqa: E402


class ControlTest(SysBridgeTest):
    async def extension(self):
        ext = await Agent.open(self.runtime, role="extension")
        self.extensions.append(ext.writer)
        # Cuando llega la respuesta, el daemon ya ha procesado el hello: ya es «la extensión».
        await ext.send({"type": "status"})
        await ext.wait("status")
        return ext

    async def no_message(self, agent, type_, timeout=0.4):
        with self.assertRaises(asyncio.TimeoutError):
            await agent.wait(type_, timeout)

    async def set_permission(self, phone, perm, allowed):
        cli = await Agent.open(self.runtime)
        await cli.send({"type": "set_permission", "device_id": phone.state["device_id"], "permission": perm,
                        "allowed": allowed})
        self.assertTrue((await cli.wait("permission_result"))["ok"])
        cli.writer.close()

    async def test_pc_input_is_validated_and_released(self):
        phone = await self.paired_phone()
        ext = await self.extension()
        await phone.send({"type": "pc_input", "kind": "move", "dx": 12, "dy": -3.5, "otro": 1})
        self.assertEqual(await ext.wait("pc_input"), {"type": "pc_input", "kind": "move", "dx": 12.0, "dy": -3.5})
        for bad in ({"kind": "move", "dx": 99999}, {"kind": "key", "key": "rm -rf"},
                    {"kind": "key", "key": "c", "mods": ["hyper"]}, {"kind": "button", "button": "left", "state": "x"},
                    {"kind": "teleport"}):
            await phone.send({"type": "pc_input", **bad})
        await phone.send({"type": "pc_input", "kind": "key", "key": "c", "mods": ["shift", "ctrl", "ctrl"]})
        self.assertEqual(await ext.wait("pc_input"),
                         {"type": "pc_input", "kind": "key", "key": "c", "mods": ["ctrl", "shift"]})

        # Con la sesión bloqueada no se escribe.
        await ext.send({"type": "session", "locked": True})
        await asyncio.sleep(0.1)
        await phone.send({"type": "pc_input", "kind": "text", "text": "contraseña"})
        await self.no_message(ext, "pc_input")
        await ext.send({"type": "session", "locked": False})
        await asyncio.sleep(0.1)

        # Sin permiso tampoco, y lo que estuviera pulsado se suelta.
        await phone.send({"type": "pc_input", "kind": "button", "button": "left", "state": "down"})
        self.assertEqual((await ext.wait("pc_input"))["state"], "down")
        await self.set_permission(phone, "pc_input", False)
        self.assertEqual((await ext.wait("pc_input"))["kind"], "release")
        await phone.send({"type": "pc_input", "kind": "move", "dx": 1, "dy": 1})
        await self.no_message(ext, "pc_input")
        await self.set_permission(phone, "pc_input", True)

        # Al desconectarse el móvil, también.
        await phone.send({"type": "pc_input", "kind": "move", "dx": 1, "dy": 0})
        await ext.wait("pc_input")
        await phone.close()
        self.assertEqual((await ext.wait("pc_input"))["kind"], "release")

    async def test_media_state_only_while_subscribed(self):
        phone = await self.paired_phone()
        ext = await self.extension()
        await phone.send({"type": "subscribe", "topics": ["media"]})
        self.assertEqual(await ext.wait("media_watch"), {"type": "media_watch", "on": True})
        await ext.send({"type": "media_state", "players": [{"id": "spotify", "name": "Spotify"}],
                        "active": {"player": "spotify", "title": "Canción", "position": 1500, "length": 9000,
                                   "playing": True, "art": "x" * 999_999, "raro": 1}})
        st = await phone.wait_event("media_state")
        self.assertEqual(st["active"]["title"], "Canción")
        self.assertTrue(st["active"]["playing"])
        self.assertNotIn("art", st["active"])  # demasiado grande
        self.assertNotIn("raro", st["active"])

        # Un móvil que se suscribe después recibe lo último que se sabe.
        other = await self.paired_phone()
        await other.send({"type": "subscribe", "topics": ["media"]})
        self.assertEqual((await other.wait_event("media_state"))["active"]["title"], "Canción")

        # Sin permiso de multimedia no le llega nada; sin nadie suscrito, la extensión deja de mirar.
        await self.set_permission(other, "media", False)
        await phone.send({"type": "unsubscribe", "topics": ["media"]})
        self.assertEqual(await ext.wait("media_watch"), {"type": "media_watch", "on": False})

    async def test_macros_list_without_argv(self):
        phone = await self.paired_phone()
        self.assertEqual((await phone.wait_event("macros"))["macros"], [])
        ext = await self.extension()
        await ext.send({"type": "macros", "macros": [
            {"id": "vscode", "name": "Abrir VS Code", "icon": "code", "argv": ["code"], "confirm": False},
            {"id": "Mal id", "name": "x"}, {"id": "vscode", "name": "repetida"}]})
        got = await phone.wait_event("macros")
        self.assertEqual(got["macros"], [{"id": "vscode", "name": "Abrir VS Code", "icon": "code", "confirm": False}])
        await self.set_permission(phone, "macros", False)
        self.assertEqual((await phone.wait_event("macros"))["macros"], [])

    async def test_new_commands_have_their_permissions(self):
        phone = await self.paired_phone()
        ext = await self.extension()
        for action, args in (("power", {"action": "reboot"}), ("process_kill", {"pid": 4242, "name": "x", "started": 1}),
                             ("macro_run", {"id": "vscode"})):
            task = asyncio.create_task(phone.command(action, args))
            cmd = await ext.wait("command")
            self.assertEqual((cmd["action"], cmd["args"]), (action, args))
            await ext.send({"type": "command_result", "id": cmd["id"], "ok": True})
            self.assertTrue((await task)["ok"])
        await self.set_permission(phone, "power_off", False)
        self.assertEqual((await phone.command("power", {"action": "poweroff"}))["error"], "forbidden")
        self.assertTrue((await asyncio.create_task(self._lock_still_allowed(phone, ext))))

    async def _lock_still_allowed(self, phone, ext):
        task = asyncio.create_task(phone.command("lock"))
        cmd = await ext.wait("command")
        await ext.send({"type": "command_result", "id": cmd["id"], "ok": True})
        return (await task)["ok"]

    async def test_welcome_has_wol_and_procs_have_start(self):
        phone = await self.paired_phone()
        self.assertIsInstance(phone.welcome["server"]["wol"], list)
        await phone.send({"type": "subscribe", "topics": ["metrics"]})
        m = await phone.wait_event("metrics", timeout=10)
        self.assertTrue(all(isinstance(p["started"], int) for p in m["procs"]["top_cpu"]))


class CleanTest(unittest.TestCase):
    def test_clean_pc_input(self):
        self.assertEqual(clean_pc_input({"kind": "button", "button": "right"}),
                         {"type": "pc_input", "kind": "button", "button": "right", "state": "click"})
        self.assertEqual(clean_pc_input({"kind": "key", "key": "F12"})["key"], "F12")
        self.assertEqual(clean_pc_input({"kind": "key", "key": "ñ"})["key"], "ñ")
        for bad in ({"kind": "move", "dx": 0, "dy": 0}, {"kind": "move", "dx": float("inf"), "dy": 0},
                    {"kind": "key", "key": "\n"}, {"kind": "key", "key": "ab"}, {"kind": "text", "text": ""},
                    {"kind": "scroll", "dx": 0, "dy": 51}, {"kind": "move", "dx": True, "dy": 1}):
            self.assertIsNone(clean_pc_input(bad), bad)

    def test_clean_macros(self):
        self.assertEqual(clean_macros("nada"), [])
        self.assertEqual(clean_macros([{"id": "a", "name": "  A  ", "confirm": "si"}]),
                         [{"id": "a", "name": "A", "icon": "", "confirm": False}])
        self.assertEqual(len(clean_macros([{"id": f"m{i}", "name": "x"} for i in range(80)])), 50)


def load_tests(loader, tests, pattern):
    suite = unittest.TestSuite()
    suite.addTests(ControlTest(n) for n in loader.getTestCaseNames(ControlTest) if n in ControlTest.__dict__)
    suite.addTests(loader.loadTestsFromTestCase(CleanTest))
    return suite


if __name__ == "__main__":
    unittest.main()
