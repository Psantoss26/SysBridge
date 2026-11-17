"""Ventana del panel: el móvil elegido, sus acciones y los envíos de archivos."""

from gi.repository import Adw, Gdk, Gio, GLib, Gtk

from . import model
from .client import AgentClient, FileSender
from .files_view import FilesView
from .messages import MessagesView
from .webcam import WebcamWindow
from .screen import ScreenView

CSS = """
.sb-phone {
    border-radius: 36px;
    border: 2px solid alpha(currentColor, 0.15);
    background: alpha(currentColor, 0.04);
    padding: 28px 20px;
}
.sb-battery {
    font-size: 44px;
    font-weight: 800;
    font-feature-settings: "tnum";
}
.sb-screen {
    border-radius: 24px;
    background: black;
}
.sb-screen > picture {
    border-radius: 24px;
}
.sb-bubble {
    border-radius: 18px;
    padding: 8px 12px;
}
.sb-in {
    background: alpha(currentColor, 0.08);
}
.sb-out {
    background: @accent_bg_color;
    color: @accent_fg_color;
}
.sb-pending {
    opacity: 0.6;
}
.sb-time {
    opacity: 0.7;
}
.sb-badge {
    background: @accent_bg_color;
    color: @accent_fg_color;
    border-radius: 999px;
    padding: 0 7px;
    font-weight: bold;
    font-size: smaller;
}
.sb-photo {
    border-radius: 8px;
}
.sb-play {
    color: white;
    -gtk-icon-shadow: 0 1px 3px rgba(0,0,0,0.6);
}
.sb-drop {
    border-radius: 24px;
    border: 2px dashed @accent_color;
    background: alpha(@accent_bg_color, 0.12);
}
"""


class TransferRow(Adw.ActionRow):
    """Un archivo que se está enviando, con su progreso y un botón para cancelarlo."""

    def __init__(self, name: str, on_finished):
        super().__init__(title=GLib.markup_escape_text(name), subtitle="Esperando al móvil…")
        self.name = name
        self._sender: FileSender | None = None
        self._on_finished = on_finished
        self.add_prefix(Gtk.Image(icon_name="document-send-symbolic"))
        self._bar = Gtk.ProgressBar(valign=Gtk.Align.CENTER, hexpand=False, width_request=72)
        self.add_suffix(self._bar)
        self._cancel = Gtk.Button(icon_name="process-stop-symbolic", valign=Gtk.Align.CENTER,
                                  tooltip_text="Cancelar", css_classes=["flat", "circular"])
        self._cancel.connect("clicked", lambda *_: self._sender and self._sender.cancel())
        self.add_suffix(self._cancel)

    def attach(self, sender: FileSender) -> None:
        self._sender = sender

    def progress(self, sent: int, size: int) -> None:
        if size > 0:
            self._bar.set_fraction(min(1.0, sent / size))
            self.set_subtitle(f"{min(100, sent * 100 // size)} %")

    def done(self, error: str | None) -> None:
        self._on_finished(self, error)


class PanelWindow(Adw.ApplicationWindow):
    def __init__(self, app: Adw.Application):
        super().__init__(application=app, title="SysBridge", default_width=400, default_height=780,
                         width_request=340, height_request=480)
        provider = Gtk.CssProvider()
        provider.load_from_string(CSS)
        Gtk.StyleContext.add_provider_for_display(Gdk.Display.get_default(), provider,
                                                  Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
        self._status: dict | None = None
        self._device_id: str | None = None
        self._devices: list[dict] = []
        self._transfers = 0

        self._toasts = Adw.ToastOverlay()
        view = Adw.ToolbarView()
        header = Adw.HeaderBar()
        self._picker = Gtk.DropDown(visible=False, tooltip_text="Móvil")
        self._picker.connect("notify::selected", self._on_pick)
        self._header = header
        self._title = Adw.WindowTitle(title="SysBridge")
        header.set_title_widget(self._title)
        header.pack_start(self._picker)
        menu = Gio.Menu()
        menu.append("Preferencias de SysBridge", "app.preferences")
        menu.append("Acerca de SysBridge", "app.about")
        header.pack_end(Gtk.MenuButton(icon_name="open-menu-symbolic", menu_model=menu, tooltip_text="Menú"))
        view.add_top_bar(header)

        self._banner = Adw.Banner()
        view.add_top_bar(self._banner)

        self._stack = Gtk.Stack(transition_type=Gtk.StackTransitionType.CROSSFADE)
        self._stack.add_named(self._empty_page(), "empty")
        self._views = Adw.ViewStack()
        self._views.add_titled_with_icon(self._phone_page(), "movil", "Móvil", "phone-symbolic")
        self._screen_view = ScreenView(self.toast)
        self._views.add_titled_with_icon(self._screen_view, "pantalla", "Pantalla", "video-display-symbolic")
        self._messages = MessagesView(self._client_proxy(), self.toast)
        self._views.add_titled_with_icon(self._messages, "mensajes", "Mensajes", "mail-unread-symbolic")
        self._files_view = FilesView(self._client_proxy(), self.toast)
        self._views.add_titled_with_icon(self._files_view, "archivos", "Archivos", "folder-symbolic")
        self._views.connect("notify::visible-child-name", self._on_view)
        # Las pestañas, abajo (icono encima del nombre): en un panel estrecho caben las cuatro.
        self._switcher = Adw.ViewSwitcherBar(stack=self._views, reveal=False)
        view.add_bottom_bar(self._switcher)
        self._stack.add_named(self._views, "phone")
        self._drop_overlay = Gtk.Overlay(child=self._stack)
        self._drop_hint = Adw.StatusPage(icon_name="document-send-symbolic", title="Suelta para enviar al móvil",
                                         css_classes=["sb-drop"], visible=False, margin_start=12, margin_end=12,
                                         margin_top=12, margin_bottom=12)
        self._drop_hint.set_can_target(False)
        self._drop_overlay.add_overlay(self._drop_hint)
        view.set_content(self._drop_overlay)
        self._toasts.set_child(view)
        self.set_content(self._toasts)
        self._setup_drop()

        self._client = AgentClient(self._on_message, self._on_connected, self._on_disconnected)
        self._client.start()
        self.connect("close-request", self._on_close)
        self._render()

    # --- páginas ---

    def _empty_page(self) -> Gtk.Widget:
        self._empty = Adw.StatusPage(icon_name="phone-symbolic")
        return self._empty

    def _phone_page(self) -> Gtk.Widget:
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=24, margin_top=12, margin_bottom=24,
                      margin_start=12, margin_end=12)

        phone = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6, css_classes=["sb-phone"],
                        halign=Gtk.Align.CENTER, width_request=240)
        phone.append(Gtk.Image(icon_name="phone-symbolic", pixel_size=48, css_classes=["dim-label"],
                               margin_bottom=8))
        self._name = Gtk.Label(css_classes=["title-2"], wrap=True, justify=Gtk.Justification.CENTER)
        phone.append(self._name)
        self._battery = Gtk.Label(css_classes=["sb-battery"])
        phone.append(self._battery)
        self._details = Gtk.Label(css_classes=["dim-label"], wrap=True, justify=Gtk.Justification.CENTER)
        phone.append(self._details)
        box.append(phone)

        actions = Adw.PreferencesGroup(title="Acciones")
        self._ring = self._action_row(actions, "Hacer sonar el móvil", "Aunque esté en silencio",
                                      "audio-volume-high-symbolic", self._do_ring)
        self._clip = self._action_row(actions, "Enviar el portapapeles", "Un enlace se abre en el móvil; el texto se copia",
                                      "edit-paste-symbolic", self._do_clipboard)
        self._files = self._action_row(actions, "Enviar archivos…", "También puedes arrastrarlos a esta ventana",
                                       "document-send-symbolic", self._do_files)
        self._screen = self._action_row(actions, "Ver y controlar la pantalla", "El móvil te pedirá permiso",
                                        "video-display-symbolic", self.show_screen)
        self._webcam_row = self._action_row(actions, "Usar la cámara como webcam", "Para videollamadas desde el PC",
                                            "camera-web-symbolic", self.show_webcam)
        box.append(actions)

        self._transfer_group = Adw.PreferencesGroup(title="Enviando", visible=False)
        box.append(self._transfer_group)

        clamp = Adw.Clamp(maximum_size=520, child=box)
        return Gtk.ScrolledWindow(child=clamp, hscrollbar_policy=Gtk.PolicyType.NEVER, vexpand=True)

    def _action_row(self, group, title, subtitle, icon, callback) -> Adw.ActionRow:
        row = Adw.ActionRow(title=title, subtitle=subtitle, activatable=True)
        row.add_prefix(Gtk.Image(icon_name=icon))
        row.add_suffix(Gtk.Image(icon_name="go-next-symbolic", css_classes=["dim-label"]))
        row.connect("activated", lambda *_: callback())
        group.add(row)
        return row

    # --- estado ---

    def _on_connected(self):
        self._render()

    def _on_disconnected(self):
        self._status = None
        self._render()

    def _on_message(self, msg: dict):
        t = msg.get("type")
        if t == "status":
            self._status = msg
            self._render()
        elif t == "share_result" and not msg.get("ok"):
            self.toast(model.SHARE_ERRORS.get(msg.get("error"), "No se pudo enviar al móvil"))
        elif t == "phone_event" and msg.get("event") == "sms_received" and msg.get("device_id") == self._device_id:
            self._messages.on_sms(msg.get("data") or {})
        elif t == "ring_result" and not msg.get("ok"):
            self.toast("El móvil no está conectado")

    def _current(self) -> dict | None:
        return model.pick_device(self._devices, self._device_id)

    def _render(self):
        service = self._client.connected
        self._devices = (self._status or {}).get("devices", []) if service else []
        dev = self._current()
        self._device_id = dev.get("id") if dev else None

        self._banner.set_revealed(not service or (dev is not None and not dev.get("connected")))
        if not service:
            self._banner.set_title("El servicio sysbridged no está activo")
        elif dev is not None and not dev.get("connected"):
            self._banner.set_title("El móvil no está conectado: abre la app SysBridge en él")

        self._sync_picker()
        self._screen_view.set_device(dev if service else None)
        self._messages.set_device(dev if service else None)
        self._files_view.set_device(dev if service else None)
        self._switcher.set_reveal(bool(service and dev is not None))
        self._title.set_title(dev.get("name") or "Móvil" if service and dev and len(self._devices) == 1 else "SysBridge")
        if not service:
            self._empty.set_title("Sin servicio")
            self._empty.set_description("Arráncalo con <tt>sudo systemctl start sysbridged</tt>")
            self._stack.set_visible_child_name("empty")
            return
        if dev is None:
            self._empty.set_title("Ningún móvil emparejado")
            self._empty.set_description("Empareja uno desde Ajustes rápidos → Móviles → Emparejar un móvil")
            self._stack.set_visible_child_name("empty")
            return

        self._stack.set_visible_child_name("phone")
        connected = bool(dev.get("connected"))
        caps = set(dev.get("capabilities") or [])
        perms = dev.get("permissions") or {}
        self._name.set_label(dev.get("name") or "Móvil")
        self._battery.set_label(model.battery_text(dev.get("phone") or {}) if connected else "—")
        self._details.set_label(model.phone_details(dev))
        self._ring.set_sensitive(connected)
        self._clip.set_sensitive(connected and "share" in caps)
        self._files.set_sensitive(connected and "files" in caps and perms.get("files", True))
        self._screen.set_sensitive(connected and "screen" in caps)
        self._webcam_row.set_sensitive(connected and "camera" in caps and perms.get("camera", True))
        self._screen.set_subtitle("El móvil te pedirá permiso" if "screen" in caps or not connected
                                  else "Actualiza la app del móvil para verla")

    def _sync_picker(self):
        names = [d.get("name") or "Móvil" for d in self._devices]
        self._syncing = True
        try:
            current = [self._picker.get_model().get_string(i)
                       for i in range(self._picker.get_model().get_n_items())] if self._picker.get_model() else []
            if current != names:
                self._picker.set_model(Gtk.StringList.new(names))
            ids = [d.get("id") for d in self._devices]
            if self._device_id in ids:
                self._picker.set_selected(ids.index(self._device_id))
            self._picker.set_visible(len(self._devices) > 1)
        finally:
            self._syncing = False

    def _on_pick(self, *_):
        if getattr(self, "_syncing", False):
            return
        i = self._picker.get_selected()
        if 0 <= i < len(self._devices):
            self._device_id = self._devices[i].get("id")
            self._render()

    def show_screen(self):
        """Va a la pestaña Pantalla y pide la imagen al móvil (también desde `sysbridge-panel --pantalla`)."""
        self._views.set_visible_child_name("pantalla")
        self._screen_view.start()

    def _client_proxy(self):
        """El cliente se crea después de las páginas: se le pasa a Mensajes a través de la ventana."""
        win = self

        class Proxy:
            def request(self, *a):
                win._client.request(*a)
        return Proxy()

    def show_webcam(self):
        win = getattr(self, "_webcam", None)
        if win is None or not win.get_visible():
            win = self._webcam = WebcamWindow(self, self._device_id)
        win.present()

    def show_files(self):
        self._views.set_visible_child_name("archivos")

    def show_messages(self):
        self._views.set_visible_child_name("mensajes")

    def _on_view(self, *_):
        if self._views.get_visible_child_name() == "mensajes":
            self._messages.shown()
        if self._views.get_visible_child_name() == "archivos":
            self._files_view.shown()
        # Fuera de la pestaña no se gasta red ni batería del móvil.
        if self._views.get_visible_child_name() != "pantalla" and self._screen_view.running:
            self._screen_view.stop()

    def toast(self, text: str):
        self._toasts.add_toast(Adw.Toast(title=GLib.markup_escape_text(text)))

    # --- acciones ---

    def _do_ring(self):
        if self._client.send({"type": "ring", "device_id": self._device_id}):
            self.toast("Haciendo sonar el móvil")

    def _do_clipboard(self):
        self.get_clipboard().read_text_async(None, self._clipboard_read)

    def _clipboard_read(self, clipboard, result):
        try:
            text = clipboard.read_text_finish(result)
        except GLib.Error:
            text = None
        msg = model.share_payload(text or "")
        if msg is None:
            self.toast("El portapapeles está vacío o es demasiado largo")
            return
        msg["device_id"] = self._device_id
        if self._client.send(msg):
            self.toast("Enlace enviado al móvil" if msg["kind"] == "url" else "Texto enviado al móvil")

    def _do_files(self):
        dialog = Gtk.FileDialog(title="Enviar al móvil", modal=True)
        dialog.open_multiple(self, None, self._files_chosen)

    def _files_chosen(self, dialog, result):
        try:
            files = dialog.open_multiple_finish(result)
        except GLib.Error:
            return  # cancelado
        self.send_paths([f.get_path() for f in files if f.get_path()])

    def send_paths(self, paths: list[str]):
        """Envía los archivos de uno en uno, en orden (el servicio también los pone en cola)."""
        paths = model.expand_paths(paths)
        if not paths:
            return
        self._transfer_group.set_visible(True)
        for path in paths:
            name = GLib.path_get_basename(path)
            row = TransferRow(name, self._transfer_finished)
            sender = FileSender(path, self._device_id, row.progress, row.done)
            row.attach(sender)
            self._transfer_group.add(row)
            self._transfers += 1
            sender.start()

    def _transfer_finished(self, row: TransferRow, error: str | None):
        self._transfer_group.remove(row)
        self._transfers -= 1
        self._transfer_group.set_visible(self._transfers > 0)
        name = row.name
        self.toast(f"{name}: enviado" if error is None else f"{name}: {model.file_error(error)}")

    # --- arrastrar y soltar ---

    def _setup_drop(self):
        target = Gtk.DropTarget.new(Gdk.FileList, Gdk.DragAction.COPY)
        target.connect("enter", self._drop_enter)
        target.connect("leave", lambda *_: self._drop_hint.set_visible(False))
        target.connect("drop", self._on_drop)
        self._drop_overlay.add_controller(target)

    def _drop_enter(self, *_):
        dev = self._current()
        ok = bool(dev and dev.get("connected") and "files" in (dev.get("capabilities") or []))
        self._drop_hint.set_visible(ok)
        return Gdk.DragAction.COPY if ok else 0

    def _on_drop(self, _target, value, *_):
        self._drop_hint.set_visible(False)
        if not self._files.get_sensitive():
            return False
        self.send_paths([f.get_path() for f in value.get_files() if f.get_path()])
        return True

    def _on_close(self, *_):
        self._screen_view.stop()
        self._client.stop()
        return False
