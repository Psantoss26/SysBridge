"""Lógica del panel de escritorio (sin GTK)."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "desktop"))

from sysbridge_panel import model  # noqa: E402


class PanelModelTest(unittest.TestCase):
    def test_pick_device(self):
        a = {"id": "a", "connected": False}
        b = {"id": "b", "connected": True}
        self.assertIs(model.pick_device([a, b], None), b)  # el primero conectado
        self.assertIs(model.pick_device([a, b], "a"), a)  # el elegido, aunque esté desconectado
        self.assertIs(model.pick_device([a, b], "olvidado"), b)
        self.assertIs(model.pick_device([a], None), a)
        self.assertIsNone(model.pick_device([], "a"))

    def test_phone_details(self):
        self.assertEqual(model.phone_details({"connected": False}), "Desconectado")
        self.assertEqual(model.phone_details({"connected": True, "phone": {}}), "Conectado")
        self.assertEqual(model.phone_details({"connected": True, "phone": {"charging": True, "network": "wifi",
                                                                           "wifi": "Casa"}}),
                         "Cargando · Wi-Fi (Casa)")
        self.assertEqual(model.phone_details({"connected": True, "phone": {"network": "cellular"}}), "Datos móviles")

    def test_battery_text(self):
        self.assertEqual(model.battery_text({"battery": 7}), "7 %")
        self.assertEqual(model.battery_text({"battery": True}), "")
        self.assertEqual(model.battery_text({}), "")

    def test_share_payload(self):
        self.assertIsNone(model.share_payload("  \n"))
        self.assertEqual(model.share_payload(" https://a.b/c "), {"type": "share", "kind": "url", "content": "https://a.b/c"})
        self.assertEqual(model.share_payload("hola"), {"type": "share", "kind": "text", "content": "hola"})
        self.assertIsNone(model.share_payload("x" * (model.SHARE_MAX_TEXT + 1)))

    def test_expand_paths(self):
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            p = Path(d)
            (p / "a.txt").write_text("a")
            (p / "sub").mkdir()
            (p / "sub" / "b.txt").write_text("b")
            (p / ".git").mkdir()
            (p / ".git" / "c").write_text("c")
            got = [Path(x).name for x in model.expand_paths([str(p), str(p / "a.txt")])]
            self.assertEqual(got, ["a.txt", "b.txt", "a.txt"])
            self.assertEqual(len(model.expand_paths([str(p)], limit=1)), 1)

    def test_file_error(self):
        self.assertEqual(model.file_error("no_space"), "El móvil no tiene espacio")
        self.assertIn("raro", model.file_error("raro"))


if __name__ == "__main__":
    unittest.main()
