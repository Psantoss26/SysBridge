"""Aplicación GTK: una sola ventana; abrirla otra vez la trae al frente."""

import subprocess
import sys

import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Adw", "1")
from gi.repository import Adw, Gio, Gtk  # noqa: E402

from . import APP_ID, __version__  # noqa: E402
from .window import PanelWindow  # noqa: E402

EXT_UUID = "sysbridge@psantoss26"


class PanelApp(Adw.Application):
    def __init__(self):
        super().__init__(application_id=APP_ID, flags=Gio.ApplicationFlags.HANDLES_OPEN)
        self._window: PanelWindow | None = None
        for name, callback in (("preferences", self._preferences), ("about", self._about),
                               ("quit", lambda *_: self.quit())):
            action = Gio.SimpleAction.new(name, None)
            action.connect("activate", callback)
            self.add_action(action)
        self.set_accels_for_action("app.quit", ["<Control>q"])
        self.set_accels_for_action("window.close", ["<Control>w"])

    def do_activate(self):
        if self._window is None:
            self._window = PanelWindow(self)
        self._window.present()

    def do_open(self, files, _n, _hint):
        # `sysbridge-panel foto.jpg` o «Abrir con»: se envían al móvil.
        self.do_activate()
        self._window.send_paths([f.get_path() for f in files if f.get_path()])

    def _preferences(self, *_):
        try:
            subprocess.Popen(["gnome-extensions", "prefs", EXT_UUID])
        except OSError:
            self._window.toast("No se pudieron abrir las preferencias de la extensión")

    def _about(self, *_):
        about = Adw.AboutDialog(
            application_name="SysBridge", application_icon=APP_ID, version=__version__,
            developer_name="Pablo Santos", license_type=Gtk.License.MIT_X11,
            website="https://github.com/Psantoss26/sysbridge",
            comments="El móvil Android en el escritorio: estado, archivos y, pronto, su pantalla en directo.",
        )
        about.present(self._window)


def main() -> int:
    return PanelApp().run(sys.argv)
