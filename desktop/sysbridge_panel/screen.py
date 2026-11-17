"""La pantalla del móvil en directo, y el ratón y el teclado para manejarlo."""

import os
import time

from gi.repository import Adw, Gdk, GLib, Graphene, Gtk, Pango

from . import stream
from .stream import StreamClient
from .video import VideoPipeline, missing_text

# Teclas del PC que tienen equivalente en el móvil.
KEYS = {
    Gdk.KEY_Return: "enter", Gdk.KEY_KP_Enter: "enter", Gdk.KEY_BackSpace: "backspace",
    Gdk.KEY_Delete: "delete", Gdk.KEY_Tab: "tab", Gdk.KEY_Left: "left", Gdk.KEY_Right: "right",
    Gdk.KEY_Up: "up", Gdk.KEY_Down: "down", Gdk.KEY_Escape: "back",
}
SCROLL_STEP = 0.12  # fracción de pantalla por paso de rueda
QUALITY = [("fluido", "Fluido (720p)"), ("equilibrado", "Equilibrado (1080p)"), ("nitido", "Nítido (60 fps)")]


class ScreenView(Gtk.Box):
    def __init__(self, toast):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, focusable=True)
        self._toast = toast
        self._client: StreamClient | None = None
        self._video: VideoPipeline | None = None
        self._device_id: str | None = None
        self._preset = "equilibrado"
        self._control = False
        self._pressed = False
        self._origin = (0.0, 0.0)

        self._stack = Gtk.Stack(transition_type=Gtk.StackTransitionType.CROSSFADE, vexpand=True)
        self.append(self._stack)

        # Parado o con error.
        self._idle = Adw.StatusPage(icon_name="video-display-symbolic", title="Ver la pantalla del móvil",
                                    description="El móvil te pedirá permiso para compartirla.")
        self._start_button = Gtk.Button(label="Empezar", halign=Gtk.Align.CENTER, css_classes=["pill", "suggested-action"])
        self._start_button.connect("clicked", lambda *_: self.start())
        self._idle.set_child(self._start_button)
        self._stack.add_named(self._idle, "idle")

        # Esperando a que acepten en el móvil.
        waiting = Adw.StatusPage(title="Acepta en el móvil",
                                 description="Pulsa el aviso de SysBridge en el móvil y elige compartir la pantalla.")
        spin = Adw.Spinner(width_request=48, height_request=48, halign=Gtk.Align.CENTER)
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=18)
        box.append(spin)
        cancel = Gtk.Button(label="Cancelar", halign=Gtk.Align.CENTER, css_classes=["pill"])
        cancel.connect("clicked", lambda *_: self.stop())
        box.append(cancel)
        waiting.set_child(box)
        self._stack.add_named(waiting, "waiting")

        # En directo.
        live = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, margin_start=8, margin_end=8, margin_bottom=8)
        bar = Gtk.Box(spacing=4)
        self._badge = Gtk.Label(css_classes=["caption", "dim-label"], hexpand=True, xalign=0, ellipsize=Pango.EllipsizeMode.END)
        bar.append(self._badge)
        quality = Gtk.MenuButton(icon_name="preferences-system-symbolic", tooltip_text="Calidad", css_classes=["flat"])
        pop = Gtk.Popover()
        qbox = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        first = None
        for key, label in QUALITY:
            b = Gtk.CheckButton(label=label, group=first, active=key == self._preset)
            first = first or b
            b.connect("toggled", self._on_quality, key, pop)
            qbox.append(b)
        pop.set_child(qbox)
        quality.set_popover(pop)
        bar.append(quality)
        shot = Gtk.Button(icon_name="camera-photo-symbolic", tooltip_text="Captura (se guarda en Imágenes)",
                          css_classes=["flat"])
        shot.connect("clicked", lambda *_: self._screenshot())
        bar.append(shot)
        stop = Gtk.Button(icon_name="media-playback-stop-symbolic", tooltip_text="Dejar de ver", css_classes=["flat"])
        stop.connect("clicked", lambda *_: self.stop())
        bar.append(stop)
        live.append(bar)

        self._frame = Gtk.AspectFrame(ratio=9 / 19.5, obey_child=False, vexpand=True, css_classes=["sb-screen"])
        self._picture = Gtk.Picture(content_fit=Gtk.ContentFit.FILL, can_shrink=True, focusable=True,
                                    cursor=Gdk.Cursor.new_from_name("pointer"))
        self._frame.set_child(self._picture)
        live.append(self._frame)

        nav = Gtk.Box(spacing=24, halign=Gtk.Align.CENTER)
        for icon, key, tip in (("go-previous-symbolic", "back", "Atrás (clic derecho, Esc)"),
                               ("go-home-symbolic", "home", "Inicio (clic central)"),
                               ("view-app-grid-symbolic", "recents", "Recientes")):
            b = Gtk.Button(icon_name=icon, tooltip_text=tip, css_classes=["circular", "flat"])
            b.connect("clicked", lambda _b, k=key: self._key(k))
            nav.append(b)
        self._nav = nav
        live.append(nav)
        self._stack.add_named(live, "live")
        self._setup_input()

    # --- ciclo de vida ---

    def set_device(self, device: dict | None) -> None:
        dev_id = device.get("id") if device else None
        if dev_id != self._device_id and self._client is not None:
            self.stop()
        self._device_id = dev_id
        connected = bool(device and device.get("connected"))
        capable = bool(device and "screen" in (device.get("capabilities") or []))
        problem = missing_text()
        if self._client is None:
            if problem:
                self._show_idle("Falta un componente", problem, False)
            elif not connected:
                self._show_idle("Ver la pantalla del móvil", "El móvil no está conectado.", False)
            elif not capable:
                self._show_idle("Ver la pantalla del móvil",
                                "La app del móvil no sabe compartir la pantalla todavía: actualízala.", False)
            elif self._stack.get_visible_child_name() == "idle" and self._idle.get_title() != "No se pudo":
                self._show_idle("Ver la pantalla del móvil", "El móvil te pedirá permiso para compartirla.", True)

    def _show_idle(self, title, text, can_start):
        self._idle.set_title(title)
        self._idle.set_description(GLib.markup_escape_text(text))
        self._start_button.set_visible(can_start)
        self._stack.set_visible_child_name("idle")

    @property
    def running(self) -> bool:
        return self._client is not None

    def start(self) -> None:
        if self._client is not None or missing_text():
            return
        self._video = VideoPipeline()
        self._picture.set_paintable(self._video.paintable)
        self._video.start()
        self._client = StreamClient(self._device_id, self._preset, self._on_state, self._on_meta,
                                    self._video.push, self._on_end)
        self._client.start()
        self._stack.set_visible_child_name("waiting")

    def stop(self) -> None:
        client, self._client = self._client, None
        if client is not None:
            client.stop()
        self._release()
        self._teardown_video()
        self._show_idle("Ver la pantalla del móvil", "El móvil te pedirá permiso para compartirla.", True)

    def _teardown_video(self):
        if self._video is not None:
            self._video.stop()
            self._video = None
        self._picture.set_paintable(None)

    def _on_state(self, state):
        if state == "live":
            self._stack.set_visible_child_name("live")
            self._picture.grab_focus()

    def _on_meta(self, meta: dict):
        w, h = meta.get("width"), meta.get("height")
        if isinstance(w, int) and isinstance(h, int) and w > 0 and h > 0:
            self._frame.set_ratio(w / h)
        self._control = meta.get("control") is True
        self._nav.set_sensitive(self._control)
        if meta.get("secure"):
            self._badge.set_label("La app abierta en el móvil no deja verse")
        elif not self._control:
            self._badge.set_label("Solo ver: activa el control en el móvil")
        else:
            self._badge.set_label("En directo · clic derecho = Atrás")

    def _on_end(self, error):
        if self._client is None:
            return  # parado a propósito
        self._client = None
        self._release()
        self._teardown_video()
        if error in (None, "cancelled"):
            self._show_idle("Se ha cortado", "El móvil dejó de compartir la pantalla.", True)
        else:
            self._show_idle("No se pudo", stream.error_text(error), True)
        self._start_button.set_label("Volver a intentarlo")

    def _on_quality(self, button, key, popover):
        if not button.get_active() or key == self._preset:
            return
        self._preset = key
        popover.popdown()
        if self._client is not None:  # se vuelve a pedir con la calidad nueva
            self.stop()
            self.start()

    # --- entrada ---

    def _setup_input(self):
        drag = Gtk.GestureDrag(button=Gdk.BUTTON_PRIMARY)
        drag.connect("drag-begin", self._drag_begin)
        drag.connect("drag-update", self._drag_update)
        drag.connect("drag-end", self._drag_end)
        drag.connect("cancel", lambda *_: self._release())
        self._picture.add_controller(drag)

        click = Gtk.GestureClick(button=0)
        click.connect("pressed", self._other_click)
        self._picture.add_controller(click)

        scroll = Gtk.EventControllerScroll(flags=Gtk.EventControllerScrollFlags.BOTH_AXES |
                                           Gtk.EventControllerScrollFlags.DISCRETE)
        scroll.connect("scroll", self._scroll)
        self._picture.add_controller(scroll)
        self._pointer = (0.5, 0.5)
        motion = Gtk.EventControllerMotion()
        motion.connect("motion", lambda _c, x, y: setattr(self, "_pointer", self._norm(x, y)))
        self._picture.add_controller(motion)

        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", self._key_pressed)
        self._picture.add_controller(keys)

    def _norm(self, x, y):
        w, h = self._picture.get_width(), self._picture.get_height()
        if w <= 0 or h <= 0:
            return 0.5, 0.5
        return min(1.0, max(0.0, x / w)), min(1.0, max(0.0, y / h))

    def _send(self, msg):
        if self._client is not None and self._control:
            self._client.send(msg)

    def _drag_begin(self, _g, x, y):
        self._picture.grab_focus()
        self._origin = (x, y)
        self._pressed = True
        nx, ny = self._norm(x, y)
        self._send({"type": "input", "kind": "down", "x": nx, "y": ny})

    def _drag_update(self, _g, dx, dy):
        if self._pressed:
            nx, ny = self._norm(self._origin[0] + dx, self._origin[1] + dy)
            self._send({"type": "input", "kind": "move", "x": nx, "y": ny})

    def _drag_end(self, _g, dx, dy):
        if self._pressed:
            self._pressed = False
            nx, ny = self._norm(self._origin[0] + dx, self._origin[1] + dy)
            self._send({"type": "input", "kind": "up", "x": nx, "y": ny})

    def _release(self):
        """Si se corta a mitad de un gesto, el móvil lo cancela (no se queda «pulsado»)."""
        if self._pressed:
            self._pressed = False
            self._send({"type": "input", "kind": "cancel", "x": 0.5, "y": 0.5})

    def _other_click(self, gesture, _n, _x, _y):
        button = gesture.get_current_button()
        if button == Gdk.BUTTON_SECONDARY:
            self._key("back")
        elif button == Gdk.BUTTON_MIDDLE:
            self._key("home")

    def _scroll(self, _c, dx, dy):
        x, y = self._pointer
        self._send({"type": "input", "kind": "scroll", "x": x, "y": y,
                    "dx": max(-1.0, min(1.0, -dx * SCROLL_STEP)), "dy": max(-1.0, min(1.0, -dy * SCROLL_STEP))})
        return True

    def _key(self, key):
        self._send({"type": "input", "kind": "key", "key": key})

    def _key_pressed(self, _c, keyval, _code, state):
        ctrl = bool(state & Gdk.ModifierType.CONTROL_MASK)
        if ctrl and keyval in (Gdk.KEY_v, Gdk.KEY_V):
            self.get_clipboard().read_text_async(None, self._paste)
            return True
        if ctrl or state & Gdk.ModifierType.ALT_MASK:
            return False  # atajos del PC (Ctrl+W, Ctrl+Q…)
        if keyval in KEYS:
            self._key(KEYS[keyval])
            return True
        ch = Gdk.keyval_to_unicode(keyval)
        if ch and chr(ch).isprintable():
            self._send({"type": "input", "kind": "text", "text": chr(ch)})
            return True
        return False

    def _paste(self, clipboard, result):
        try:
            text = clipboard.read_text_finish(result)
        except GLib.Error:
            return
        if text:
            self._send({"type": "input", "kind": "text", "text": text[:1000]})

    # --- captura ---

    def _screenshot(self):
        paintable = self._picture.get_paintable()
        w, h = paintable.get_intrinsic_width() if paintable else 0, paintable.get_intrinsic_height() if paintable else 0
        if w <= 0 or h <= 0:
            self._toast("Todavía no hay imagen")
            return
        snap = Gtk.Snapshot()
        paintable.snapshot(snap, w, h)
        node = snap.to_node()
        texture = self.get_native().get_renderer().render_texture(node, Graphene.Rect().init(0, 0, w, h))
        folder = GLib.get_user_special_dir(GLib.UserDirectory.DIRECTORY_PICTURES) or GLib.get_home_dir()
        os.makedirs(folder, exist_ok=True)
        path = os.path.join(folder, time.strftime("SysBridge %Y-%m-%d %H-%M-%S.png"))
        if texture.save_to_png(path):
            self._toast(f"Captura guardada en {os.path.basename(folder)}")
        else:
            self._toast("No se pudo guardar la captura")
