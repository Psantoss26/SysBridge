"""La cámara del móvil como webcam: vista previa y, si existe, la cámara virtual «SysBridge»."""

from gi.repository import Adw, GLib, Gtk

from . import stream
from .stream import StreamClient
from .video import VideoPipeline, missing_text, webcam_device

HOWTO = "Para que la vean otras apps, instala la cámara virtual: sudo ./instalar.sh --webcam"


class WebcamWindow(Adw.Window):
    def __init__(self, parent, device_id):
        super().__init__(title="Cámara del móvil", transient_for=parent, application=parent.get_application(),
                         default_width=520, default_height=420, hide_on_close=False)
        self._device_id = device_id
        self._client = None
        self._video = None
        view = Adw.ToolbarView()
        header = Adw.HeaderBar()
        self._facing = Gtk.DropDown.new_from_strings(["Trasera", "Delantera"])
        self._facing.set_tooltip_text("Cámara")
        header.pack_start(self._facing)
        self._toggle = Gtk.Button(label="Empezar", css_classes=["suggested-action"])
        self._toggle.connect("clicked", lambda *_: self.stop() if self._client else self.start())
        header.pack_end(self._toggle)
        view.add_top_bar(header)
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_start=12, margin_end=12, margin_bottom=12)
        self._picture = Gtk.Picture(content_fit=Gtk.ContentFit.CONTAIN, vexpand=True, css_classes=["sb-screen"])
        box.append(self._picture)
        self._status = Gtk.Label(wrap=True, xalign=0, css_classes=["dim-label"])
        box.append(self._status)
        view.set_content(box)
        self.set_content(view)
        self.connect("close-request", lambda *_: (self.stop(), False)[1])
        self._idle_text()

    def _idle_text(self):
        dev = webcam_device()
        self._status.set_label(f"Saldrá también como la cámara «SysBridge» ({dev}) en Meet, Zoom, OBS…" if dev else HOWTO)

    def start(self):
        if problem := missing_text():
            self._status.set_label(problem)
            return
        dev = webcam_device()
        self._video = VideoPipeline(webcam=dev)
        self._picture.set_paintable(self._video.paintable)
        self._video.start()
        facing = "front" if self._facing.get_selected() == 1 else "back"
        self._client = StreamClient(self._device_id, "equilibrado", self._on_state, lambda m: None,
                                    self._video.push, self._on_end, kind="camera", facing=facing)
        self._client.start()
        self._toggle.set_label("Detener")
        self._toggle.remove_css_class("suggested-action")
        self._toggle.add_css_class("destructive-action")
        self._facing.set_sensitive(False)
        self._status.set_label("Acepta en el móvil…")

    def _on_state(self, state):
        if state == "live":
            dev = webcam_device()
            self._status.set_label(f"En directo · también como cámara «SysBridge» ({dev})" if dev else "En directo · " + HOWTO)

    def _on_end(self, error):
        if self._client is None:
            return
        self._client = None
        self._teardown()
        self._status.set_label(stream.error_text(error) if error not in (None, "cancelled") else "Se ha cortado.")

    def _teardown(self):
        if self._video:
            self._video.stop()
            self._video = None
        self._picture.set_paintable(None)
        self._toggle.set_label("Empezar")
        self._toggle.remove_css_class("destructive-action")
        self._toggle.add_css_class("suggested-action")
        self._facing.set_sensitive(True)

    def stop(self):
        client, self._client = self._client, None
        if client:
            client.stop()
        self._teardown()
        self._idle_text()
