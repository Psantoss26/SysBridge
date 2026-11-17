"""Aplicación GTK: una sola ventana; abrirla otra vez la trae al frente."""

import subprocess
import sys

import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Adw", "1")
from gi.repository import Adw, Gio, GLib, Gtk  # noqa: E402

from . import APP_ID, __version__  # noqa: E402
from .window import PanelWindow  # noqa: E402

EXT_UUID = "sysbridge@psantoss26"


class PanelApp(Adw.Application):
    def __init__(self):
        super().__init__(application_id=APP_ID, flags=Gio.ApplicationFlags.HANDLES_COMMAND_LINE)
        self._window: PanelWindow | None = None
        self.add_main_option("pantalla", ord("p"), GLib.OptionFlags.NONE, GLib.OptionArg.NONE,
                             "Abrir la pantalla del móvil", None)
        self.add_main_option("mensajes", ord("m"), GLib.OptionFlags.NONE, GLib.OptionArg.NONE,
                             "Abrir los mensajes del móvil", None)
        self.add_main_option("archivos", ord("a"), GLib.OptionFlags.NONE, GLib.OptionArg.NONE,
                             "Abrir los archivos del móvil", None)
        self.add_main_option("webcam", ord("w"), GLib.OptionFlags.NONE, GLib.OptionArg.NONE,
                             "Usar la cámara del móvil como webcam", None)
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

    def do_command_line(self, cmdline):
        """`sysbridge-panel [--pantalla] [archivos…]`, también si el panel ya estaba abierto."""
        self.do_activate()
        if cmdline.get_options_dict().contains("pantalla"):
            self._window.show_screen()
        elif cmdline.get_options_dict().contains("mensajes"):
            self._window.show_messages()
        elif cmdline.get_options_dict().contains("archivos"):
            self._window.show_files()
        elif cmdline.get_options_dict().contains("webcam"):
            self._window.show_webcam()
        files = [cmdline.create_file_for_arg(a).get_path() for a in cmdline.get_arguments()[1:]]
        if files := [f for f in files if f]:
            self._window.send_paths(files)  # «Abrir con» o la terminal: se envían al móvil
        return 0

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
