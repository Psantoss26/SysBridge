"""Los archivos del móvil en el panel: carpetas (explorar, traer, renombrar, borrar) y fotos recientes."""

import time

from gi.repository import Adw, Gdk, GLib, Gtk, Pango

from .messages import ERRORS as MESSAGE_ERRORS

ERRORS = {
    **MESSAGE_ERRORS,
    "disabled": ("Apagado en el móvil", "En la app del móvil: Ajustes → Archivos, fotos y cámara."),
    "no_permission": ("Falta el permiso de Android", "En la app del móvil, activa el interruptor y concede el acceso que pide Android."),
    "forbidden": ("Este PC no tiene permiso", "Actívalo en las preferencias de SysBridge (Archivos del móvil / Fotos del móvil)."),
    "not_found": ("No existe", "Puede que se haya borrado o movido en el móvil."),
}
OPS_ERRORS = {"exists": "Ya hay uno con ese nombre", "not_empty": "La carpeta no está vacía", "not_found": "Ya no existe"}


def human_size(n: int) -> str:
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return f"{n:.0f} {unit}" if unit == "B" or n >= 100 else f"{n:.1f} {unit}"
        n /= 1024
    return ""


def texture(b64: str):
    try:
        return Gdk.Texture.new_from_bytes(GLib.Bytes(GLib.base64_decode(b64)))
    except GLib.Error:
        return None


def icon_for(entry: dict) -> str:
    if entry.get("dir"):
        return "folder-symbolic"
    mime = entry.get("mime") or ""
    for prefix, icon in (("image/", "image-x-generic-symbolic"), ("video/", "video-x-generic-symbolic"),
                         ("audio/", "audio-x-generic-symbolic"), ("text/", "text-x-generic-symbolic")):
        if mime.startswith(prefix):
            return icon
    return "application-pdf-symbolic" if mime == "application/pdf" else "text-x-generic-symbolic"


class FilesView(Gtk.Box):
    def __init__(self, client, toast):
        super().__init__(orientation=Gtk.Orientation.VERTICAL)
        self._client = client
        self._toast = toast
        self._device_id = None
        self._path = ""
        self._loaded = {"carpetas": False, "fotos": False}
        self._oldest = None

        top = Gtk.Box(spacing=6, margin_start=12, margin_end=12, margin_top=6, margin_bottom=6)
        switch = Gtk.Box(css_classes=["linked"], hexpand=True, homogeneous=True)
        self._b_dirs = Gtk.ToggleButton(label="Carpetas", active=True)
        self._b_photos = Gtk.ToggleButton(label="Fotos", group=self._b_dirs)
        self._b_dirs.connect("toggled", self._on_mode)
        switch.append(self._b_dirs)
        switch.append(self._b_photos)
        top.append(switch)
        refresh = Gtk.Button(icon_name="view-refresh-symbolic", tooltip_text="Actualizar", css_classes=["flat"])
        refresh.connect("clicked", lambda *_: self.reload())
        top.append(refresh)
        self.append(top)

        self._stack = Gtk.Stack(vexpand=True, transition_type=Gtk.StackTransitionType.CROSSFADE)
        self.append(self._stack)

        # --- carpetas ---
        dirs = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        bar = Gtk.Box(spacing=6, margin_start=6, margin_end=12)
        self._up = Gtk.Button(icon_name="go-up-symbolic", tooltip_text="Carpeta de arriba", css_classes=["flat"])
        self._up.connect("clicked", lambda *_: self._go(self._path.rpartition("/")[0]))
        bar.append(self._up)
        self._where = Gtk.Label(xalign=0, hexpand=True, ellipsize=Pango.EllipsizeMode.START, css_classes=["dim-label"])
        bar.append(self._where)
        dirs.append(bar)
        self._list = Gtk.ListBox(css_classes=["boxed-list"], selection_mode=Gtk.SelectionMode.NONE,
                                 margin_start=12, margin_end=12, margin_top=6, margin_bottom=12, valign=Gtk.Align.START)
        self._list.connect("row-activated", lambda _l, row: self._activate(row.entry))
        self._dir_stack = Gtk.Stack(vexpand=True)
        self._dir_stack.add_named(Gtk.ScrolledWindow(child=self._list, hscrollbar_policy=Gtk.PolicyType.NEVER), "list")
        self._dir_status = Adw.StatusPage(icon_name="folder-symbolic")
        self._dir_stack.add_named(self._dir_status, "status")
        dirs.append(self._dir_stack)
        self._stack.add_named(dirs, "carpetas")

        # --- fotos ---
        photos = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        self._grid = Gtk.FlowBox(min_children_per_line=3, max_children_per_line=3, homogeneous=True,
                                 selection_mode=Gtk.SelectionMode.NONE, row_spacing=4, column_spacing=4,
                                 margin_start=12, margin_end=12, margin_top=6, valign=Gtk.Align.START)
        self._grid.connect("child-activated", lambda _g, child: self._fetch_photo(child.item))
        self._more = Gtk.Button(label="Más antiguas", halign=Gtk.Align.CENTER, css_classes=["pill"], margin_top=12,
                                margin_bottom=12, visible=False)
        self._more.connect("clicked", lambda *_: self._load_photos(older=True))
        holder = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        holder.append(self._grid)
        holder.append(self._more)
        self._photo_stack = Gtk.Stack(vexpand=True)
        self._photo_stack.add_named(Gtk.ScrolledWindow(child=holder, hscrollbar_policy=Gtk.PolicyType.NEVER), "grid")
        self._photo_status = Adw.StatusPage(icon_name="image-x-generic-symbolic")
        self._photo_stack.add_named(self._photo_status, "status")
        photos.append(self._photo_stack)
        self._stack.add_named(photos, "fotos")

    # --- estado ---

    def _mode(self):
        return "carpetas" if self._b_dirs.get_active() else "fotos"

    def _on_mode(self, *_):
        self._stack.set_visible_child_name(self._mode())
        if not self._loaded[self._mode()]:
            self.reload()

    def set_device(self, device):
        dev_id = device.get("id") if device else None
        if dev_id != self._device_id:
            self._device_id = dev_id
            self._path = ""
            self._loaded = {"carpetas": False, "fotos": False}
            if self.get_mapped():
                self.reload()

    def shown(self):
        if not self._loaded[self._mode()]:
            self.reload()

    def reload(self):
        if self._mode() == "carpetas":
            self._go(self._path)
        else:
            self._load_photos()

    def _status(self, page, stack, code):
        title, text = ERRORS.get(code, ("No se pudo", f"Error: {code}"))
        page.set_title(title)
        page.set_description(GLib.markup_escape_text(text))
        stack.set_visible_child_name("status")

    # --- carpetas ---

    def _go(self, path):
        self._client.request("fs_list", {"path": path}, self._device_id, lambda r, p=path: self._listed(r, p))

    def _listed(self, resp, path):
        if not resp.get("ok"):
            self._status(self._dir_status, self._dir_stack, resp.get("error"))
            return
        self._loaded["carpetas"] = True
        self._path = path
        self._where.set_label("/" + path if path else "Almacenamiento del móvil")
        self._up.set_sensitive(bool(path))
        self._list.remove_all()
        entries = (resp.get("data") or {}).get("entries") or []
        if not entries:
            self._dir_status.set_title("Carpeta vacía")
            self._dir_status.set_description("")
            self._dir_stack.set_visible_child_name("status")
            return
        for e in entries:
            self._list.append(self._row(e))
        self._dir_stack.set_visible_child_name("list")

    def _full(self, name):
        return f"{self._path}/{name}" if self._path else name

    def _row(self, e):
        sub = "Carpeta" if e.get("dir") else f"{human_size(e.get('size', 0))} · {time.strftime('%d/%m/%Y', time.localtime(e.get('mtime', 0) / 1000))}"
        row = Adw.ActionRow(title=GLib.markup_escape_text(e["name"]), subtitle=sub, activatable=True)
        row.entry = e
        pic = Gtk.Image(icon_name=icon_for(e), pixel_size=32)
        row.add_prefix(pic)
        mime = e.get("mime") or ""
        if mime.startswith(("image/", "video/")):
            self._client.request("fs_thumb", {"path": self._full(e["name"])}, self._device_id,
                                 lambda r, img=pic: self._thumb(r, img))
        if e.get("dir"):
            row.add_suffix(Gtk.Image(icon_name="go-next-symbolic", css_classes=["dim-label"]))
        else:
            menu = Gtk.MenuButton(icon_name="view-more-symbolic", valign=Gtk.Align.CENTER, css_classes=["flat"],
                                  tooltip_text="Más")
            pop = Gtk.Popover()
            box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
            for label, cb in (("Traer al PC", self._fetch), ("Renombrar…", self._rename), ("Borrar…", self._delete)):
                b = Gtk.Button(label=label, css_classes=["flat"])
                b.get_child().set_xalign(0)
                b.connect("clicked", lambda _b, f=cb, ent=e, p=pop: (p.popdown(), f(ent)))
                box.append(b)
            pop.set_child(box)
            menu.set_popover(pop)
            row.add_suffix(menu)
        return row

    def _thumb(self, resp, image):
        if resp.get("ok") and (tex := texture((resp.get("data") or {}).get("jpeg", ""))):
            image.set_from_paintable(tex)

    def _activate(self, e):
        if e.get("dir"):
            self._go(self._full(e["name"]))
        else:
            self._fetch(e)

    def _fetch(self, e):
        self._client.request("fs_get", {"path": self._full(e["name"])}, self._device_id,
                             lambda r: self._toast(f"{e['name']}: llegará a tu carpeta de descargas" if r.get("ok")
                                                   else ERRORS.get(r.get("error"), (r.get("error"),))[0]))

    def _rename(self, e):
        dialog = Adw.AlertDialog(heading=f"Renombrar «{e['name']}»")
        entry = Gtk.Entry(text=e["name"], activates_default=True)
        dialog.set_extra_child(entry)
        dialog.add_response("cancel", "Cancelar")
        dialog.add_response("ok", "Renombrar")
        dialog.set_default_response("ok")
        dialog.set_response_appearance("ok", Adw.ResponseAppearance.SUGGESTED)

        def done(_d, r):
            name = entry.get_text().strip()
            if r == "ok" and name and name != e["name"]:
                self._client.request("fs_rename", {"path": self._full(e["name"]), "name": name}, self._device_id,
                                     self._after_op)
        dialog.connect("response", done)
        dialog.present(self.get_root())

    def _delete(self, e):
        dialog = Adw.AlertDialog(heading=f"¿Borrar «{e['name']}»?",
                                 body="Se borra del móvil y no hay papelera: no se puede deshacer.")
        dialog.add_response("cancel", "Cancelar")
        dialog.add_response("delete", "Borrar")
        dialog.set_response_appearance("delete", Adw.ResponseAppearance.DESTRUCTIVE)
        dialog.set_default_response("cancel")
        dialog.connect("response", lambda _d, r: r == "delete" and self._client.request(
            "fs_delete", {"path": self._full(e["name"])}, self._device_id, self._after_op))
        dialog.present(self.get_root())

    def _after_op(self, resp):
        if not resp.get("ok"):
            err = resp.get("error")
            self._toast(OPS_ERRORS.get(err) or ERRORS.get(err, (f"No se pudo ({err})",))[0])
        self._go(self._path)

    # --- fotos ---

    def _load_photos(self, older=False):
        params = {"limit": 30}
        if older and self._oldest:
            params["before"] = self._oldest
        self._client.request("gallery_recent", params, self._device_id, lambda r: self._photos(r, older))

    def _photos(self, resp, older):
        if not resp.get("ok"):
            self._status(self._photo_status, self._photo_stack, resp.get("error"))
            return
        self._loaded["fotos"] = True
        items = (resp.get("data") or {}).get("items") or []
        if not older:
            self._grid.remove_all()
        if not items and not older:
            self._photo_status.set_title("Sin fotos")
            self._photo_status.set_description("")
            self._photo_stack.set_visible_child_name("status")
            return
        for it in items:
            tex = texture(it.get("thumb", "")) if it.get("thumb") else None
            pic = Gtk.Picture(paintable=tex, content_fit=Gtk.ContentFit.COVER, can_shrink=True,
                              height_request=104, css_classes=["sb-photo"])
            over = Gtk.Overlay(child=pic, tooltip_text=it.get("name", ""))
            if it.get("video"):
                over.add_overlay(Gtk.Image(icon_name="media-playback-start-symbolic", pixel_size=24,
                                           halign=Gtk.Align.CENTER, valign=Gtk.Align.CENTER, css_classes=["sb-play"]))
            child = Gtk.FlowBoxChild(child=over)
            child.item = it
            self._grid.append(child)
        if items:
            self._oldest = items[-1].get("date")
        self._more.set_visible(len(items) >= 30)
        self._photo_stack.set_visible_child_name("grid")

    def _fetch_photo(self, it):
        self._client.request("gallery_get", {"id": it["id"]}, self._device_id,
                             lambda r: self._toast(f"{it.get('name', 'Foto')}: llegará a tu carpeta de descargas" if r.get("ok")
                                                   else ERRORS.get(r.get("error"), (r.get("error"),))[0]))
