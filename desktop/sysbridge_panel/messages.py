"""Los SMS del móvil en el panel: conversaciones, una conversación, contestar y escribir uno nuevo."""

import time

from gi.repository import Adw, GLib, Gtk, Pango

ERRORS = {
    "disabled": ("Mensajes apagados en el móvil",
                 "En la app del móvil: Ajustes → Comunicación → Mensajes en el PC."),
    "no_permission": ("Falta el permiso de Android",
                      "En el móvil, deja que SysBridge lea y mande SMS (Ajustes → Comunicación)."),
    "unsupported": ("La app del móvil no sabe hacerlo", "Actualiza la app SysBridge del móvil."),
    "forbidden": ("Este PC no tiene permiso", "Actívalo en las preferencias de SysBridge: permiso «Mensajes (SMS)»."),
    "not_connected": ("El móvil no está conectado", "Abre la app SysBridge en el móvil."),
    "no_service": ("El servicio sysbridged no está activo", "Arráncalo con sudo systemctl start sysbridged."),
    "timeout": ("El móvil no contesta", "Vuelve a intentarlo en un momento."),
    "ambiguous": ("Hay varios móviles", "Elige uno arriba."),
}


def when(ms: int) -> str:
    """Hora si es de hoy, día y mes si no."""
    t = time.localtime(ms / 1000)
    now = time.localtime()
    if t.tm_year == now.tm_year and t.tm_yday == now.tm_yday:
        return time.strftime("%H:%M", t)
    if t.tm_year == now.tm_year:
        return time.strftime("%d/%m", t)
    return time.strftime("%d/%m/%y", t)


def same_number(a: str, b: str) -> bool:
    da, db = "".join(c for c in a if c.isdigit()), "".join(c for c in b if c.isdigit())
    return bool(da) and (da[-9:] == db[-9:])


class MessagesView(Gtk.Box):
    def __init__(self, client, toast):
        super().__init__(orientation=Gtk.Orientation.VERTICAL)
        self._client = client
        self._toast = toast
        self._device_id = None
        self._thread = None  # {thread_id?, address, name?} de la conversación abierta
        self._messages: list[dict] = []
        self._loaded = False
        self._refresh_id = 0

        self._stack = Gtk.Stack(transition_type=Gtk.StackTransitionType.SLIDE_LEFT_RIGHT, vexpand=True)
        self.append(self._stack)

        # --- lista ---
        lst = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        bar = Gtk.Box(spacing=6, margin_start=12, margin_end=12, margin_top=6, margin_bottom=6)
        title = Gtk.Label(label="Conversaciones", css_classes=["heading"], hexpand=True, xalign=0)
        bar.append(title)
        refresh = Gtk.Button(icon_name="view-refresh-symbolic", tooltip_text="Actualizar", css_classes=["flat"])
        refresh.connect("clicked", lambda *_: self.reload())
        bar.append(refresh)
        new = Gtk.Button(icon_name="list-add-symbolic", tooltip_text="Mensaje nuevo", css_classes=["flat"])
        new.connect("clicked", lambda *_: self._new_message())
        bar.append(new)
        lst.append(bar)
        self._list_stack = Gtk.Stack(vexpand=True)
        self._threads = Gtk.ListBox(css_classes=["boxed-list"], selection_mode=Gtk.SelectionMode.NONE,
                                    margin_start=12, margin_end=12, margin_bottom=12, valign=Gtk.Align.START)
        self._threads.connect("row-activated", lambda _l, row: self.open_thread(row.thread))
        self._list_stack.add_named(Gtk.ScrolledWindow(child=self._threads, hscrollbar_policy=Gtk.PolicyType.NEVER), "list")
        self._status = Adw.StatusPage(icon_name="mail-unread-symbolic")
        self._list_stack.add_named(self._status, "status")
        self._list_stack.add_named(Adw.Spinner(halign=Gtk.Align.CENTER, valign=Gtk.Align.CENTER,
                                               width_request=32, height_request=32), "loading")
        lst.append(self._list_stack)
        self._stack.add_named(lst, "threads")

        # --- conversación ---
        conv = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        cbar = Gtk.Box(spacing=6, margin_start=6, margin_end=12, margin_top=6, margin_bottom=6)
        back = Gtk.Button(icon_name="go-previous-symbolic", tooltip_text="Conversaciones", css_classes=["flat"])
        back.connect("clicked", lambda *_: self._back())
        cbar.append(back)
        titles = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, hexpand=True)
        self._conv_title = Gtk.Label(css_classes=["heading"], xalign=0, ellipsize=Pango.EllipsizeMode.END)
        self._conv_sub = Gtk.Label(css_classes=["caption", "dim-label"], xalign=0, ellipsize=Pango.EllipsizeMode.END)
        titles.append(self._conv_title)
        titles.append(self._conv_sub)
        cbar.append(titles)
        conv.append(cbar)
        self._bubbles = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6, margin_start=12, margin_end=12,
                                margin_top=6, margin_bottom=12, valign=Gtk.Align.END)
        self._older = Gtk.Button(label="Mensajes anteriores", halign=Gtk.Align.CENTER, css_classes=["pill", "small"],
                                 visible=False)
        self._older.connect("clicked", lambda *_: self._load_messages(older=True))
        self._scroll = Gtk.ScrolledWindow(hscrollbar_policy=Gtk.PolicyType.NEVER, vexpand=True)
        # Los mensajes se pegan abajo (junto al cuadro de escribir), como en cualquier app de mensajes.
        holder = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, vexpand=True)
        self._bubbles.set_vexpand(True)
        holder.append(self._older)
        holder.append(self._bubbles)
        self._scroll.set_child(holder)
        conv.append(self._scroll)
        composer = Gtk.Box(spacing=6, margin_start=12, margin_end=12, margin_bottom=12)
        self._entry = Gtk.Entry(placeholder_text="Escribe un SMS", hexpand=True, max_length=2000)
        self._entry.connect("activate", lambda *_: self._send())
        composer.append(self._entry)
        self._send_button = Gtk.Button(icon_name="mail-send-symbolic", tooltip_text="Enviar",
                                       css_classes=["suggested-action", "circular"])
        self._send_button.connect("clicked", lambda *_: self._send())
        composer.append(self._send_button)
        conv.append(composer)
        self._stack.add_named(conv, "conversation")

    # --- estado ---

    def set_device(self, device: dict | None) -> None:
        dev_id = device.get("id") if device else None
        if dev_id != self._device_id:
            self._device_id = dev_id
            self._loaded = False
            self._back()
            if self.get_mapped():
                self.reload()

    def shown(self) -> None:
        """La pestaña se ha hecho visible: se carga la primera vez."""
        if not self._loaded:
            self.reload()

    def _error(self, code):
        title, text = ERRORS.get(code, ("No se pudo", f"Error: {code}"))
        self._status.set_title(title)
        self._status.set_description(GLib.markup_escape_text(text))
        self._list_stack.set_visible_child_name("status")

    # --- conversaciones ---

    def reload(self) -> None:
        if not self._threads.get_first_child():
            self._list_stack.set_visible_child_name("loading")
        self._client.request("sms_threads", {"limit": 60}, self._device_id, self._got_threads)

    def _got_threads(self, resp):
        if not resp.get("ok"):
            self._error(resp.get("error"))
            return
        self._loaded = True
        self._threads.remove_all()
        threads = (resp.get("data") or {}).get("threads") or []
        if not threads:
            self._status.set_title("Sin mensajes")
            self._status.set_description("Pulsa + para escribir uno.")
            self._list_stack.set_visible_child_name("status")
            return
        for t in threads:
            name = t.get("name") or t.get("address") or "?"
            snippet = t.get("snippet") or ""
            row = Adw.ActionRow(title=GLib.markup_escape_text(name),
                                subtitle=GLib.markup_escape_text(("Tú: " if t.get("out") else "") + snippet),
                                subtitle_lines=1, activatable=True)
            row.thread = t
            row.add_suffix(Gtk.Label(label=when(t.get("date") or 0), css_classes=["caption", "dim-label"]))
            if t.get("unread"):
                row.add_suffix(Gtk.Label(label=str(t["unread"]), css_classes=["sb-badge"], valign=Gtk.Align.CENTER))
            self._threads.append(row)
        self._list_stack.set_visible_child_name("list")

    # --- una conversación ---

    def open_thread(self, thread: dict) -> None:
        self._thread = thread
        self._messages = []
        name = thread.get("name") or thread.get("address") or "?"
        self._conv_title.set_label(name)
        self._conv_sub.set_label(thread.get("address") if thread.get("name") else "")
        self._clear_bubbles()
        self._stack.set_visible_child_name("conversation")
        self._entry.grab_focus()
        if thread.get("thread_id"):
            self._load_messages()

    def _back(self):
        self._thread = None
        self._stack.set_visible_child_name("threads")

    def _clear_bubbles(self):
        while (child := self._bubbles.get_first_child()) is not None:
            self._bubbles.remove(child)

    def _load_messages(self, older=False):
        t = self._thread
        if not t or not t.get("thread_id"):
            return
        params = {"thread_id": t["thread_id"], "limit": 60}
        if older and self._messages:
            params["before"] = self._messages[0].get("date", 0)
        self._client.request("sms_messages", params, self._device_id,
                             lambda resp, tid=t["thread_id"]: self._got_messages(resp, tid, older))

    def _got_messages(self, resp, thread_id, older):
        if not self._thread or self._thread.get("thread_id") != thread_id:
            return  # ya se cambió de conversación
        if not resp.get("ok"):
            self._toast(ERRORS.get(resp.get("error"), ("No se pudieron leer los mensajes",))[0])
            return
        msgs = (resp.get("data") or {}).get("messages") or []
        self._messages = (msgs + self._messages) if older else msgs
        self._older.set_visible(len(msgs) >= 60)
        self._clear_bubbles()
        for m in self._messages:
            self._bubbles.append(self._bubble(m.get("body", ""), m.get("out"), m.get("date", 0)))
        if not older:
            GLib.idle_add(self._scroll_bottom)

    def _bubble(self, body, out, date, pending=False):
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, halign=Gtk.Align.END if out else Gtk.Align.START,
                      css_classes=["sb-bubble", "sb-out" if out else "sb-in"] + (["sb-pending"] if pending else []))
        label = Gtk.Label(label=body, wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR, xalign=0, selectable=True,
                          max_width_chars=28)
        box.append(label)
        box.append(Gtk.Label(label="Enviando…" if pending else when(date), xalign=1, css_classes=["caption", "sb-time"]))
        return box

    def _scroll_bottom(self):
        adj = self._scroll.get_vadjustment()
        adj.set_value(adj.get_upper())
        return False

    def _send(self):
        text = self._entry.get_text()
        t = self._thread
        if not text.strip() or not t:
            return
        self._entry.set_text("")
        bubble = self._bubble(text, True, 0, pending=True)
        self._bubbles.append(bubble)
        GLib.idle_add(self._scroll_bottom)
        self._client.request("sms_send", {"address": t["address"], "body": text}, self._device_id,
                             lambda resp: self._sent(resp, bubble, text))

    def _sent(self, resp, bubble, text):
        if not resp.get("ok"):
            self._bubbles.remove(bubble)
            self._entry.set_text(text)
            self._toast("No se pudo enviar: " + ERRORS.get(resp.get("error"), (resp.get("error"),))[0])
            return
        bubble.remove_css_class("sb-pending")
        bubble.get_last_child().set_label(when(int(time.time() * 1000)))
        # El sistema guarda el enviado al momento; se recarga para tener el id de conversación si era nueva.
        self._schedule_refresh()

    def _schedule_refresh(self):
        if self._refresh_id:
            GLib.source_remove(self._refresh_id)

        def run():
            self._refresh_id = 0
            self.reload()
            if self._thread and not self._thread.get("thread_id"):
                self._client.request("sms_threads", {"limit": 60}, self._device_id, self._adopt_thread)
            return False
        self._refresh_id = GLib.timeout_add(1500, run)

    def _adopt_thread(self, resp):
        """Mensaje nuevo a un número: al aparecer su conversación, se usa su id."""
        if not resp.get("ok") or not self._thread:
            return
        for t in (resp.get("data") or {}).get("threads") or []:
            if same_number(t.get("address", ""), self._thread.get("address", "")):
                self._thread = {**t, **({"name": self._thread["name"]} if self._thread.get("name") else {})}
                return

    # --- SMS que llega al momento ---

    def on_sms(self, data: dict) -> None:
        t = self._thread
        if t and (data.get("thread_id") == t.get("thread_id") or same_number(data.get("address", ""), t.get("address", ""))):
            self._bubbles.append(self._bubble(data.get("body", ""), False, data.get("date", 0)))
            GLib.idle_add(self._scroll_bottom)
        if self._loaded:
            self._schedule_refresh()

    # --- mensaje nuevo ---

    def _new_message(self):
        dialog = Adw.AlertDialog(heading="Mensaje nuevo", body="Escribe un número o busca en los contactos del móvil.")
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        entry = Adw.EntryRow(title="Número o nombre")
        rows = Gtk.ListBox(css_classes=["boxed-list"], selection_mode=Gtk.SelectionMode.NONE)
        rows.append(entry)
        box.append(rows)
        suggestions = Gtk.ListBox(css_classes=["boxed-list"], selection_mode=Gtk.SelectionMode.NONE, visible=False)
        box.append(suggestions)
        dialog.set_extra_child(box)
        dialog.add_response("cancel", "Cancelar")
        dialog.add_response("write", "Escribir")
        dialog.set_response_appearance("write", Adw.ResponseAppearance.SUGGESTED)
        state = {"timer": 0, "chosen": None}

        def pick(contact_name, number):
            state["chosen"] = {"address": number, "name": contact_name}
            dialog.close()
            self.open_thread(state["chosen"])

        def got(resp):
            suggestions.remove_all()
            contacts = (resp.get("data") or {}).get("contacts") or [] if resp.get("ok") else []
            for c in contacts[:6]:
                for n in c.get("numbers", [])[:2]:
                    row = Adw.ActionRow(title=GLib.markup_escape_text(c.get("name", "")),
                                        subtitle=GLib.markup_escape_text(n), activatable=True)
                    row.connect("activated", lambda _r, nm=c.get("name"), num=n: pick(nm, num))
                    suggestions.append(row)
            suggestions.set_visible(bool(contacts))

        def search():
            state["timer"] = 0
            q = entry.get_text().strip()
            if len(q) >= 2 and not q.replace("+", "").replace(" ", "").isdigit():
                self._client.request("contacts_search", {"query": q}, self._device_id, got)
            return False

        def changed(*_):
            if state["timer"]:
                GLib.source_remove(state["timer"])
            state["timer"] = GLib.timeout_add(300, search)
        entry.connect("changed", changed)

        def response(_d, r):
            if r == "write" and state["chosen"] is None:
                number = entry.get_text().strip()
                if number:
                    self.open_thread({"address": number})
        dialog.connect("response", response)
        dialog.present(self.get_root())
