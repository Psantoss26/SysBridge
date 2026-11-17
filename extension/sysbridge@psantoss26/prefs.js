// Preferencias de SysBridge: móviles emparejados y sus permisos, notificaciones y ajustes generales.
// Corre en su propio proceso (no en GNOME Shell) y habla con el servicio por agent.sock, como la CLI.
import Adw from 'gi://Adw';
import Gdk from 'gi://Gdk';
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import GObject from 'gi://GObject';
import Gtk from 'gi://Gtk';

import {ExtensionPreferences} from 'resource:///org/gnome/Shell/Extensions/js/extensions/prefs.js';

import {SysBridgeClient} from './lib/client.js';
import {loadMacros, macrosFile, saveMacros} from './lib/macros.js';
import {PERMISSIONS, deviceSummary, phoneDetails} from './lib/util.js';

// --- un móvil emparejado ---------------------------------------------------------

class DeviceGroup {
    constructor(prefs, device) {
        this._prefs = prefs;
        this.id = device.id;
        this._syncing = false;

        this.group = new Adw.PreferencesGroup();

        this._name = new Adw.EntryRow({title: 'Nombre', show_apply_button: true});
        this._name.connect('apply', () => {
            const name = this._name.text.trim();
            if (name)
                prefs.send({type: 'rename_device', device_id: this.id, name});
        });
        this.group.add(this._name);

        this._state = new Adw.ActionRow({title: 'Estado'});
        this._state.add_css_class('property');
        this.group.add(this._state);

        this._model = new Adw.ActionRow({title: 'Modelo'});
        this._model.add_css_class('property');
        this.group.add(this._model);

        this._unlock = new Adw.ActionRow({
            title: 'Desbloqueo con huella',
            subtitle: 'Se activa con ./instalar.sh --huella',
        });
        this._unlockIcon = new Gtk.Image({valign: Gtk.Align.CENTER});
        this._unlock.add_suffix(this._unlockIcon);
        this.group.add(this._unlock);

        const perms = new Adw.ExpanderRow({
            title: 'Qué puede hacer en este PC',
            subtitle: 'Cada permiso se puede retirar por separado; surte efecto al momento',
        });
        this._switches = new Map();
        for (const [perm, title, subtitle] of PERMISSIONS) {
            const row = new Adw.SwitchRow({title, subtitle});
            row.connect('notify::active', () => {
                if (!this._syncing)
                    prefs.send({type: 'set_permission', device_id: this.id, permission: perm, allowed: row.active});
            });
            perms.add_row(row);
            this._switches.set(perm, row);
        }
        this.group.add(perms);

        const forget = new Adw.ButtonRow({title: 'Olvidar este móvil'});
        forget.add_css_class('destructive-action');
        forget.connect('activated', () => this._confirmForget());
        this.group.add(forget);

        this.update(device);
    }

    update(d) {
        this._device = d;
        this._syncing = true;
        try {
            const name = d.name ?? 'Móvil';
            this.group.title = name;
            this.group.description = d.connected ? `Conectado desde ${d.address ?? '?'}` : '';
            // No se pisa lo que el usuario está escribiendo.
            if (!this._name.has_focus || this._name.text === '')
                this._name.text = name;
            const extra = d.connected ? phoneDetails(d.phone) : '';
            this._state.subtitle = extra ? `${deviceSummary(d)} · ${extra}` : deviceSummary(d);
            this._model.subtitle = [d.model, d.os].filter(Boolean).join(' · ') || 'Desconocido';
            this._unlockIcon.icon_name = d.unlock_capable ? 'emblem-ok-symbolic' : 'window-close-symbolic';
            this._unlock.subtitle = d.unlock_capable
                ? 'El móvil puede aprobar el inicio de sesión'
                : 'Este móvil no creó la clave de huella al emparejarse';
            for (const [perm, row] of this._switches)
                row.active = d.permissions?.[perm] ?? true;
        } finally {
            this._syncing = false;
        }
    }

    _confirmForget() {
        const name = this._device?.name ?? 'el móvil';
        const dialog = new Adw.AlertDialog({
            heading: `¿Olvidar ${name}?`,
            body: 'Dejará de estar emparejado con este PC y tendrás que volver a escanear el código para usarlo.',
        });
        dialog.add_response('cancel', 'Cancelar');
        dialog.add_response('forget', 'Olvidar');
        dialog.set_response_appearance('forget', Adw.ResponseAppearance.DESTRUCTIVE);
        dialog.set_default_response('cancel');
        dialog.connect('response', (_d, response) => {
            if (response === 'forget')
                this._prefs.send({type: 'unpair', device_id: this.id});
        });
        dialog.present(this.group.get_root());
    }
}

// --- emparejado con QR -------------------------------------------------------------

const PairDialog = GObject.registerClass(
class PairDialog extends Adw.Dialog {
    _init(prefs) {
        super._init({title: 'Emparejar un móvil', content_width: 380});
        this._prefs = prefs;
        this._expires = 0;
        this._uri = '';
        this._done = false;

        const view = new Adw.ToolbarView();
        view.add_top_bar(new Adw.HeaderBar());
        const box = new Gtk.Box({
            orientation: Gtk.Orientation.VERTICAL, spacing: 18,
            margin_top: 12, margin_bottom: 24, margin_start: 24, margin_end: 24,
        });
        const help = new Gtk.Label({
            label: 'Abre la app SysBridge en el móvil y escanea el código. El móvil y el PC tienen que estar en la misma red o en Tailscale.',
            wrap: true, justify: Gtk.Justification.CENTER,
        });
        box.append(help);
        this._qr = new Gtk.Picture({width_request: 260, height_request: 260, halign: Gtk.Align.CENTER,
            css_classes: ['card']});
        box.append(this._qr);
        this._status = new Gtk.Label({label: 'Generando código…', css_classes: ['dim-label', 'numeric']});
        box.append(this._status);
        const copy = new Gtk.Button({label: 'Copiar enlace', halign: Gtk.Align.CENTER, css_classes: ['pill']});
        copy.connect('clicked', () => this._copy());
        box.append(copy);
        view.set_content(box);
        this.set_child(view);

        this._tick = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, 1, () => {
            this._updateStatus();
            return GLib.SOURCE_CONTINUE;
        });
        this.connect('closed', () => {
            GLib.source_remove(this._tick);
            if (!this._done)
                prefs.send({type: 'pair_cancel'});
            prefs.pairDialog = null;
        });
        prefs.send({type: 'pair_start'});
    }

    showPairing(msg) {
        this._uri = msg.uri;
        this._expires = msg.expires_at;
        if (msg.qr_png) {
            const bytes = new GLib.Bytes(GLib.base64_decode(msg.qr_png));
            this._qr.paintable = Gdk.Texture.new_from_bytes(bytes);
        }
        this._updateStatus();
    }

    paired(device) {
        this._done = true;
        this._prefs.toast(`${device?.name ?? 'Móvil'} emparejado`);
        this.close();
    }

    _updateStatus() {
        if (!this._expires)
            return;
        const left = Math.round(this._expires - Date.now() / 1000);
        if (left <= 0) {
            this._expires = 0;
            this._status.label = 'El código ha caducado; generando otro…';
            this._prefs.send({type: 'pair_start'});
            return;
        }
        this._status.label = `Caduca en ${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}`;
    }

    _copy() {
        if (!this._uri)
            return;
        this.get_clipboard().set(this._uri);
        this._status.label = 'Enlace copiado al portapapeles';
    }
});

// --- atajo de teclado ---------------------------------------------------------------

const ShortcutDialog = GObject.registerClass(
class ShortcutDialog extends Adw.Dialog {
    _init(onPicked) {
        super._init({title: 'Atajo para el panel', content_width: 360});
        const view = new Adw.ToolbarView();
        view.add_top_bar(new Adw.HeaderBar());
        const page = new Adw.StatusPage({
            icon_name: 'preferences-desktop-keyboard-shortcuts-symbolic',
            title: 'Pulsa el atajo nuevo',
            description: 'Esc para cancelar, Retroceso para quitar el atajo',
        });
        view.set_content(page);
        this.set_child(view);

        const keys = new Gtk.EventControllerKey();
        keys.connect('key-pressed', (_c, keyval, keycode, state) => {
            const mods = state & Gtk.accelerator_get_default_mod_mask();
            if (keyval === Gdk.KEY_Escape && !mods) {
                this.close();
                return Gdk.EVENT_STOP;
            }
            if (keyval === Gdk.KEY_BackSpace && !mods) {
                onPicked([]);
                this.close();
                return Gdk.EVENT_STOP;
            }
            // Sin modificador (o solo Mayús) un atajo global quitaría esa tecla al resto de apps.
            if (!Gtk.accelerator_valid(keyval, mods) || (mods & ~Gdk.ModifierType.SHIFT_MASK) === 0)
                return Gdk.EVENT_STOP;
            onPicked([Gtk.accelerator_name_with_keycode(null, keyval, keycode, mods)]);
            this.close();
            return Gdk.EVENT_STOP;
        });
        this.add_controller(keys);
    }
});

// id de macro a partir del nombre: minúsculas, sin acentos, único.
function uniqueId(name, list) {
    const base = name.normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase()
        .replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 32) || 'macro';
    let id = base;
    for (let n = 2; list.some(m => m.id === id); n++)
        id = `${base}-${n}`;
    return id;
}

function accelLabel(accels) {
    if (!accels.length)
        return 'Desactivado';
    const [ok, key, mods] = Gtk.accelerator_parse(accels[0]);
    return ok ? Gtk.accelerator_get_label(key, mods) : accels[0];
}

// --- ventana -------------------------------------------------------------------------

export default class SysBridgePreferences extends ExtensionPreferences {
    fillPreferencesWindow(window) {
        this._window = window;
        this._settings = this.getSettings();
        this._groups = new Map();
        this.pairDialog = null;
        window.set_default_size(760, 760);
        window.search_enabled = true;

        window.add(this._devicesPage());
        window.add(this._notificationsPage());
        window.add(this._macrosPage());
        window.add(this._generalPage());

        this._client = new SysBridgeClient({
            onMessage: msg => this._onMessage(msg),
            onConnected: () => this._setServiceUp(true),
            onDisconnected: () => this._setServiceUp(false),
        });
        this._client.start();
        this._setServiceUp(false);
        window.connect('close-request', () => {
            this._macroMonitor?.cancel();
            this.pairDialog?.close();
            this._client.stop();
            return false;
        });
    }

    send(msg) {
        if (!this._client?.send(msg))
            this.toast('El servicio sysbridged no está activo');
    }

    toast(text) {
        this._window.add_toast(new Adw.Toast({title: text}));
    }

    // --- página: móviles ---

    _devicesPage() {
        const page = new Adw.PreferencesPage({title: 'Móviles', icon_name: 'phone-symbolic'});
        this._devicesPageWidget = page;

        this._serviceGroup = new Adw.PreferencesGroup();
        this._serviceBanner = new Adw.ActionRow({
            title: 'El servicio sysbridged no está activo',
            subtitle: 'Arráncalo con sudo systemctl start sysbridged',
            icon_name: 'dialog-warning-symbolic',
        });
        this._serviceGroup.add(this._serviceBanner);
        page.add(this._serviceGroup);

        const pairGroup = new Adw.PreferencesGroup();
        this._pairRow = new Adw.ButtonRow({title: 'Emparejar un móvil…', start_icon_name: 'list-add-symbolic'});
        this._pairRow.connect('activated', () => this._openPair());
        pairGroup.add(this._pairRow);
        page.add(pairGroup);

        this._emptyGroup = new Adw.PreferencesGroup();
        this._emptyGroup.add(new Adw.ActionRow({
            title: 'Ningún móvil emparejado',
            subtitle: 'Instala la app SysBridge en el móvil y empareja con el código QR',
        }));
        page.add(this._emptyGroup);
        return page;
    }

    _openPair() {
        if (this.pairDialog)
            return;
        this.pairDialog = new PairDialog(this);
        this.pairDialog.present(this._window);
    }

    _setServiceUp(up) {
        this._serviceGroup.visible = !up;
        this._pairRow.sensitive = up;
        if (!up)
            this._showDevices([]);
    }

    _showDevices(devices) {
        const page = this._devicesPageWidget;
        const seen = new Set();
        for (const d of devices) {
            seen.add(d.id);
            const g = this._groups.get(d.id);
            if (g) {
                g.update(d);
            } else {
                const group = new DeviceGroup(this, d);
                this._groups.set(d.id, group);
                page.add(group.group);
            }
        }
        for (const [id, g] of this._groups) {
            if (!seen.has(id)) {
                page.remove(g.group);
                this._groups.delete(id);
            }
        }
        this._emptyGroup.visible = this._client?.connected === true && devices.length === 0;
    }

    _onMessage(msg) {
        switch (msg.type) {
        case 'status':
            this._showDevices(msg.devices ?? []);
            break;
        case 'pairing':
            this.pairDialog?.showPairing(msg);
            break;
        case 'paired':
            if (this.pairDialog)
                this.pairDialog.paired(msg.device);
            else
                this.toast(`${msg.device?.name ?? 'Móvil'} emparejado`);
            break;
        case 'rename_result':
            if (!msg.ok)
                this.toast('Ese nombre no vale: de 1 a 64 caracteres, sin saltos de línea');
            break;
        case 'unpair_result':
            if (msg.ok)
                this.toast('Móvil olvidado');
            break;
        }
    }

    // --- página: notificaciones ---

    _notificationsPage() {
        const page = new Adw.PreferencesPage({title: 'Notificaciones', icon_name: 'preferences-system-notifications-symbolic'});
        const general = new Adw.PreferencesGroup({
            description: 'Necesitan el permiso «Mostrar sus notificaciones» del móvil y que la app tenga acceso a las notificaciones en Android.',
        });
        const banners = new Adw.SwitchRow({
            title: 'Avisos emergentes',
            subtitle: 'Si lo desactivas, van a la lista sin banner ni sonido (las llamadas siempre avisan)',
        });
        this._settings.bind('notification-banners', banners, 'active', Gio.SettingsBindFlags.DEFAULT);
        general.add(banners);
        page.add(general);

        this._appsGroup = new Adw.PreferencesGroup({
            title: 'Apps del móvil',
            description: 'Apaga una app para no ver sus notificaciones en el PC. Aparecen aquí cuando mandan la primera.',
        });
        page.add(this._appsGroup);
        this._appRows = [];
        this._fillApps();
        this._settings.connect('changed::known-apps', () => this._fillApps());
        return page;
    }

    _fillApps() {
        for (const row of this._appRows)
            this._appsGroup.remove(row);
        this._appRows = [];
        const known = this._settings.get_value('known-apps').deepUnpack();
        const entries = Object.entries(known).sort((a, b) => a[1].localeCompare(b[1]));
        if (entries.length === 0) {
            const row = new Adw.ActionRow({title: 'Todavía no ha llegado ninguna', css_classes: ['dim-label']});
            this._appsGroup.add(row);
            this._appRows.push(row);
            return;
        }
        for (const [app, name] of entries) {
            const row = new Adw.SwitchRow({title: name, subtitle: app});
            row.active = !this._settings.get_strv('muted-apps').includes(app);
            row.connect('notify::active', () => {
                const muted = new Set(this._settings.get_strv('muted-apps'));
                if (row.active)
                    muted.delete(app);
                else
                    muted.add(app);
                this._settings.set_strv('muted-apps', [...muted].sort());
            });
            this._appsGroup.add(row);
            this._appRows.push(row);
        }
    }

    // --- página: macros ---

    _macrosPage() {
        const page = new Adw.PreferencesPage({title: 'Macros', icon_name: 'utilities-terminal-symbolic'});
        this._macroGroup = new Adw.PreferencesGroup({
            title: 'Macros',
            description: 'Órdenes que el móvil puede lanzar con un botón (permiso «Macros»). Se ejecutan tal cual, sin ' +
                'shell; el móvil solo ve el nombre. Se guardan en ~/.config/sysbridge/macros.json.',
        });
        const add = new Gtk.Button({icon_name: 'list-add-symbolic', valign: Gtk.Align.CENTER,
            tooltip_text: 'Añadir macro', css_classes: ['flat']});
        add.connect('clicked', () => this._editMacro(null));
        this._macroGroup.set_header_suffix(add);
        page.add(this._macroGroup);
        this._macroRows = [];
        this._fillMacros();
        this._macroMonitor = macrosFile().monitor_file(Gio.FileMonitorFlags.NONE, null);
        this._macroMonitor.connect('changed', () => this._fillMacros());
        return page;
    }

    _fillMacros() {
        for (const row of this._macroRows)
            this._macroGroup.remove(row);
        this._macroRows = [];
        const list = loadMacros();
        if (!list.length) {
            const row = new Adw.ActionRow({title: 'Ninguna todavía', subtitle: 'Pulsa + para crear la primera'});
            this._macroGroup.add(row);
            this._macroRows.push(row);
            return;
        }
        for (const m of list) {
            const row = new Adw.ActionRow({
                title: GLib.markup_escape_text(m.name, -1),
                subtitle: GLib.markup_escape_text(m.argv.map(a => GLib.shell_quote(a)).join(' '), -1),
                activatable: true,
            });
            if (m.confirm)
                row.add_suffix(new Gtk.Label({label: 'Pide confirmar', css_classes: ['dim-label', 'caption']}));
            const del = new Gtk.Button({icon_name: 'user-trash-symbolic', valign: Gtk.Align.CENTER,
                tooltip_text: 'Borrar', css_classes: ['flat']});
            del.connect('clicked', () => saveMacros(loadMacros().filter(x => x.id !== m.id)));
            row.add_suffix(del);
            row.connect('activated', () => this._editMacro(m));
            this._macroGroup.add(row);
            this._macroRows.push(row);
        }
    }

    _editMacro(macro) {
        const dialog = new Adw.AlertDialog({heading: macro ? 'Editar macro' : 'Nueva macro'});
        const box = new Gtk.ListBox({css_classes: ['boxed-list'], selection_mode: Gtk.SelectionMode.NONE});
        const name = new Adw.EntryRow({title: 'Nombre (lo que ve el móvil)', text: macro?.name ?? ''});
        const cmd = new Adw.EntryRow({title: 'Orden (p. ej. code ~/proyecto)',
            text: macro ? macro.argv.map(a => GLib.shell_quote(a)).join(' ') : ''});
        const confirm = new Adw.SwitchRow({title: 'Pedir confirmación en el móvil', active: macro?.confirm ?? false});
        box.append(name);
        box.append(cmd);
        box.append(confirm);
        dialog.set_extra_child(box);
        dialog.add_response('cancel', 'Cancelar');
        dialog.add_response('save', 'Guardar');
        dialog.set_response_appearance('save', Adw.ResponseAppearance.SUGGESTED);
        dialog.connect('response', (_d, response) => {
            if (response !== 'save')
                return;
            let argv;
            try {
                [, argv] = GLib.shell_parse_argv(cmd.text.trim());
            } catch (e) {
                this.toast('La orden no se entiende (¿comillas sin cerrar?)');
                return;
            }
            // ~ no lo expande nadie (no hay shell): se hace aquí.
            argv = argv.map(a => a === '~' || a.startsWith('~/') ? GLib.get_home_dir() + a.slice(1) : a);
            if (!name.text.trim() || !argv.length) {
                this.toast('Hacen falta un nombre y una orden');
                return;
            }
            const list = loadMacros();
            const id = macro?.id ?? uniqueId(name.text, list);
            const item = {id, name: name.text.trim(), icon: macro?.icon ?? '', argv, confirm: confirm.active};
            const i = list.findIndex(x => x.id === id);
            if (i >= 0)
                list[i] = item;
            else
                list.push(item);
            saveMacros(list);
        });
        dialog.present(this._window);
    }

    // --- página: general ---

    _generalPage() {
        const page = new Adw.PreferencesPage({title: 'General', icon_name: 'preferences-system-symbolic'});

        const bar = new Adw.PreferencesGroup({title: 'Barra superior'});
        const battery = new Adw.SwitchRow({
            title: 'Batería del móvil',
            subtitle: 'El porcentaje junto al icono mientras el móvil está conectado',
        });
        this._settings.bind('show-battery', battery, 'active', Gio.SettingsBindFlags.DEFAULT);
        bar.add(battery);
        page.add(bar);

        const auto = new Adw.PreferencesGroup({title: 'Automático'});
        const prox = new Adw.SwitchRow({
            title: 'Bloquear al alejarte con el móvil',
            subtitle: 'Si el móvil se desconecta y no vuelve, el PC avisa y se bloquea a los 10 s (salvo que lo canceles). Nunca desbloquea.',
        });
        this._settings.bind('proximity-lock', prox, 'active', Gio.SettingsBindFlags.DEFAULT);
        auto.add(prox);
        const delay = new Adw.SpinRow({
            title: 'Segundos sin el móvil antes de avisar',
            adjustment: new Gtk.Adjustment({lower: 10, upper: 600, step_increment: 10, page_increment: 60}),
        });
        this._settings.bind('proximity-delay', delay, 'value', Gio.SettingsBindFlags.DEFAULT);
        prox.bind_property('active', delay, 'sensitive', GObject.BindingFlags.SYNC_CREATE);
        auto.add(delay);
        const dnd = new Adw.SwitchRow({
            title: 'No molestar a la vez',
            subtitle: 'El No molestar del móvil apaga los avisos emergentes del PC, y al revés (si el móvil lo permite en Ajustes)',
        });
        this._settings.bind('sync-dnd', dnd, 'active', Gio.SettingsBindFlags.DEFAULT);
        auto.add(dnd);
        page.add(auto);

        const clip = new Adw.PreferencesGroup({title: 'Portapapeles'});
        const clipSync = new Adw.SwitchRow({
            title: 'Mandar al móvil lo que copies',
            subtitle: 'Aparece en el portapapeles del móvil al momento. Las contraseñas de los gestores no se mandan. ' +
                'Hace falta el permiso «Portapapeles automático» del móvil.',
        });
        this._settings.bind('clipboard-sync', clipSync, 'active', Gio.SettingsBindFlags.DEFAULT);
        clip.add(clipSync);
        page.add(clip);

        const files = new Adw.PreferencesGroup({title: 'Archivos'});
        const folder = new Adw.ActionRow({title: 'Carpeta para lo recibido'});
        const sync = () => {
            const dir = this._settings.get_string('download-dir');
            folder.subtitle = dir || 'Descargas (la carpeta del sistema)';
            reset.visible = dir !== '';
        };
        const choose = new Gtk.Button({icon_name: 'folder-open-symbolic', valign: Gtk.Align.CENTER,
            tooltip_text: 'Elegir carpeta', css_classes: ['flat']});
        choose.connect('clicked', () => this._chooseFolder());
        const reset = new Gtk.Button({icon_name: 'edit-undo-symbolic', valign: Gtk.Align.CENTER,
            tooltip_text: 'Volver a Descargas', css_classes: ['flat']});
        reset.connect('clicked', () => this._settings.reset('download-dir'));
        folder.add_suffix(reset);
        folder.add_suffix(choose);
        folder.activatable_widget = choose;
        this._settings.connect('changed::download-dir', sync);
        sync();
        files.add(folder);
        page.add(files);

        const panel = new Adw.PreferencesGroup({title: 'Panel del móvil'});
        const dock = new Adw.SwitchRow({
            title: 'Acoplar al borde derecho',
            subtitle: 'Encima de las demás ventanas, en todos los escritorios y con alto completo',
        });
        this._settings.bind('dock-panel', dock, 'active', Gio.SettingsBindFlags.DEFAULT);
        panel.add(dock);
        page.add(panel);

        const keys = new Adw.PreferencesGroup({title: 'Atajos'});
        const shortcut = new Adw.ActionRow({title: 'Abrir o plegar el panel del móvil', activatable: true});
        shortcut.add_suffix(new Gtk.Image({icon_name: 'go-next-symbolic'}));
        const syncKey = () => {
            shortcut.subtitle = accelLabel(this._settings.get_strv('toggle-panel'));
        };
        shortcut.connect('activated', () => new ShortcutDialog(accels =>
            this._settings.set_strv('toggle-panel', accels)).present(this._window));
        this._settings.connect('changed::toggle-panel', syncKey);
        syncKey();
        keys.add(shortcut);
        page.add(keys);
        return page;
    }

    _chooseFolder() {
        const dialog = new Gtk.FileDialog({title: 'Carpeta para los archivos del móvil', modal: true});
        const current = this._settings.get_string('download-dir');
        if (current)
            dialog.initial_folder = Gio.File.new_for_path(current);
        dialog.select_folder(this._window, null, (d, res) => {
            try {
                const file = d.select_folder_finish(res);
                if (file?.get_path())
                    this._settings.set_string('download-dir', file.get_path());
            } catch (e) {
                // cancelado
            }
        });
    }
}
