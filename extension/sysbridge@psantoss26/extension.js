// SysBridge: el móvil en la barra superior y las órdenes del móvil dentro de la sesión.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import GObject from 'gi://GObject';
import Shell from 'gi://Shell';
import St from 'gi://St';
import Clutter from 'gi://Clutter';

import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as MessageTray from 'resource:///org/gnome/shell/ui/messageTray.js';
import * as ModalDialog from 'resource:///org/gnome/shell/ui/modalDialog.js';
import * as PanelMenu from 'resource:///org/gnome/shell/ui/panelMenu.js';
import * as PopupMenu from 'resource:///org/gnome/shell/ui/popupMenu.js';

import {SysBridgeClient} from './lib/client.js';
import {runCommand, cancelPending} from './lib/commands.js';
import {cancelTransfers, receiveFile, sendFile} from './lib/files.js';
import {PhoneNotifications} from './lib/notifications.js';

const PHONE_ICON = new Gio.ThemedIcon({names: ['phone-symbolic', 'smartphone-symbolic']});
const ACTIVITY_DELAY_MS = 600;
const URL_RE = /^https?:\/\/\S+$/i;

// Permisos que el móvil tiene en este PC (se pueden retirar por separado).
const PERMISSIONS = [
    ['power', 'Bloquear y suspender'],
    ['media', 'Multimedia y volumen'],
    ['share', 'Enlaces, texto y avisos'],
    ['find', 'Hacer sonar el PC'],
    ['notifications', 'Mostrar sus notificaciones'],
    ['files', 'Enviar y recibir archivos'],
];

// Con estos errores, los demás archivos de la tanda fallarían igual: se para y se avisa una vez.
const SEND_STOP_ERRORS = new Set(['not_connected', 'unsupported', 'forbidden', 'no_service']);

const SHARE_ERRORS = {
    not_connected: 'El móvil no está conectado',
    unsupported: 'Actualiza la app del móvil para recibir enlaces y texto',
    bad_args: 'Solo se pueden enviar enlaces http(s) o texto de hasta 100 000 caracteres',
};

function batteryText(phone) {
    if (typeof phone?.battery !== 'number')
        return '';
    return `${phone.battery}%${phone.charging ? ' ⚡' : ''}`;
}

function ago(ts) {
    if (!ts)
        return 'nunca';
    const s = Math.max(0, Date.now() / 1000 - ts);
    if (s < 90)
        return 'hace un momento';
    if (s < 3600)
        return `hace ${Math.round(s / 60)} min`;
    if (s < 86400)
        return `hace ${Math.round(s / 3600)} h`;
    return `hace ${Math.round(s / 86400)} días`;
}

// Abre la carpeta con el archivo seleccionado (Archivos, o el gestor que implemente FileManager1);
// si no hay ninguno, al menos la carpeta.
function showInFolder(file) {
    Gio.DBus.session.call('org.freedesktop.FileManager1', '/org/freedesktop/FileManager1',
        'org.freedesktop.FileManager1', 'ShowItems', new GLib.Variant('(ass)', [[file.get_uri()], '']),
        null, Gio.DBusCallFlags.NONE, -1, null, (bus, res) => {
            try {
                bus.call_finish(res);
            } catch (e) {
                try {
                    Gio.AppInfo.launch_default_for_uri(file.get_parent().get_uri(),
                        global.create_app_launch_context(0, -1));
                } catch (e2) {
                    logError(e2, 'SysBridge: no se pudo abrir la carpeta');
                }
            }
        });
}

// --- diálogo del QR ------------------------------------------------------------

const PairDialog = GObject.registerClass(
class PairDialog extends ModalDialog.ModalDialog {
    _init(client) {
        super._init({styleClass: 'sysbridge-pair-dialog', destroyOnClose: true});
        this._client = client;
        this._expires = 0;
        this._uri = '';

        const box = new St.BoxLayout({orientation: Clutter.Orientation.VERTICAL, style_class: 'sysbridge-pair-box'});
        box.add_child(new St.Label({text: 'Emparejar un móvil', style_class: 'sysbridge-pair-title',
            x_align: Clutter.ActorAlign.CENTER}));
        box.add_child(new St.Label({
            text: 'Abre la app SysBridge en el móvil y escanea el código.\nEl móvil y el PC tienen que estar en la misma red o en Tailscale.',
            style_class: 'sysbridge-pair-help', x_align: Clutter.ActorAlign.CENTER,
        }));
        this._qr = new St.Icon({icon_size: 260, style_class: 'sysbridge-qr', x_align: Clutter.ActorAlign.CENTER});
        box.add_child(this._qr);
        this._status = new St.Label({text: 'Generando código…', style_class: 'sysbridge-pair-status',
            x_align: Clutter.ActorAlign.CENTER});
        box.add_child(this._status);
        this.contentLayout.add_child(box);

        this.setButtons([
            {label: 'Copiar enlace', action: () => this._copy()},
            {label: 'Cancelar', action: () => this.close(), key: Clutter.KEY_Escape, default: true},
        ]);

        this._tick = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, 1, () => {
            this._updateStatus();
            return GLib.SOURCE_CONTINUE;
        });
        this.connect('destroy', () => {
            GLib.source_remove(this._tick);
            if (!this._done)
                this._client.send({type: 'pair_cancel'});
        });
        this._client.send({type: 'pair_start'});
    }

    showPairing(msg) {
        this._uri = msg.uri;
        this._expires = msg.expires_at;
        if (msg.qr_png) {
            const png = GLib.base64_decode(msg.qr_png);
            this._qr.gicon = Gio.BytesIcon.new(new GLib.Bytes(png));
        } else {
            this._qr.gicon = PHONE_ICON;
            this._qr.icon_size = 96;
        }
        this._updateStatus();
    }

    paired(device) {
        this._done = true;
        Main.notify('SysBridge', `${device?.name ?? 'Móvil'} emparejado`);
        this.close();
    }

    _updateStatus() {
        if (!this._expires)
            return;
        const left = Math.round(this._expires - Date.now() / 1000);
        if (left <= 0) {
            this._expires = 0;
            this._status.text = 'El código ha caducado; generando otro…';
            this._client.send({type: 'pair_start'});
            return;
        }
        const qrless = this._qr.icon_size !== 260 ? ' (instala qrencode para ver el QR; usa «Copiar enlace»)' : '';
        this._status.text = `Caduca en ${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}${qrless}`;
    }

    _copy() {
        if (!this._uri)
            return;
        St.Clipboard.get_default().set_text(St.ClipboardType.CLIPBOARD, this._uri);
        this._status.text = 'Enlace copiado al portapapeles';
    }
});

// --- indicador -----------------------------------------------------------------

const Indicator = GObject.registerClass(
class Indicator extends PanelMenu.Button {
    _init(ext) {
        super._init(0.5, 'SysBridge');
        this._ext = ext;

        const box = new St.BoxLayout({style_class: 'panel-status-menu-box'});
        this._icon = new St.Icon({gicon: PHONE_ICON, style_class: 'system-status-icon'});
        this._label = new St.Label({y_align: Clutter.ActorAlign.CENTER, style_class: 'sysbridge-battery'});
        box.add_child(this._icon);
        box.add_child(this._label);
        this.add_child(box);

        // Con el menú abierto no se reconstruye (cerraría el submenú que se está usando).
        this.menu.connect('open-state-changed', (m, open) => {
            if (open)
                this._rebuildIfChanged();
        });
        this.update();
    }

    update() {
        const {status, serviceUp} = this._ext;
        const devices = status?.devices ?? [];
        const online = devices.find(d => d.connected);

        this._label.text = online ? batteryText(online.phone) : '';
        this._label.visible = this._label.text !== '';
        if (online)
            this.remove_style_class_name('sysbridge-offline');
        else
            this.add_style_class_name('sysbridge-offline');

        if (!this.menu.isOpen)
            this._rebuildIfChanged();
    }

    _rebuildIfChanged() {
        const {serviceUp} = this._ext;
        const devices = this._ext.status?.devices ?? [];
        const key = JSON.stringify([serviceUp, devices]);
        if (this._builtFor === key)
            return;
        this._builtFor = key;
        this._rebuild(serviceUp, devices);
    }

    _rebuild(serviceUp, devices) {
        this.menu.removeAll();
        if (!serviceUp) {
            const item = new PopupMenu.PopupMenuItem('El servicio sysbridged no está activo', {reactive: false});
            this.menu.addMenuItem(item);
            this.menu.addMenuItem(new PopupMenu.PopupMenuItem('sudo systemctl start sysbridged', {reactive: false}));
            return;
        }

        if (devices.length === 0) {
            this.menu.addMenuItem(new PopupMenu.PopupMenuItem('Ningún móvil emparejado', {reactive: false}));
        }

        for (const d of devices) {
            const extra = d.connected ? batteryText(d.phone) || 'conectado' : 'desconectado';
            const sub = new PopupMenu.PopupSubMenuMenuItem(`${d.name ?? 'Móvil'} · ${extra}`, true);
            sub.icon.gicon = PHONE_ICON;
            if (!d.connected)
                sub.add_style_class_name('sysbridge-offline');

            const info = d.connected
                ? `Conectado desde ${d.address ?? '?'}${d.phone?.network ? ` (${d.phone.network})` : ''}`
                : `Visto por última vez ${ago(d.last_seen)}`;
            sub.menu.addMenuItem(new PopupMenu.PopupMenuItem(info, {reactive: false}));
            if (d.unlock_capable)
                sub.menu.addMenuItem(new PopupMenu.PopupMenuItem('Desbloqueo con huella activo', {reactive: false}));

            if (d.connected) {
                sub.menu.addAction('Hacer sonar el móvil', () =>
                    this._ext.client.send({type: 'ring', device_id: d.id}));
                if (d.capabilities?.includes('share'))
                    sub.menu.addAction('Enviar el portapapeles al móvil', () => this._ext.shareClipboard(d.id));
                if (d.capabilities?.includes('files'))
                    sub.menu.addAction('Enviar archivos…', () => this._ext.chooseFiles(d.id));
            }

            sub.menu.addMenuItem(new PopupMenu.PopupSeparatorMenuItem('Qué puede hacer en este PC'));
            for (const [perm, label] of PERMISSIONS) {
                const sw = new PopupMenu.PopupSwitchMenuItem(label, d.permissions?.[perm] ?? true);
                sw.connect('toggled', (item, state) => this._ext.client.send({
                    type: 'set_permission', device_id: d.id, permission: perm, allowed: state,
                }));
                sub.menu.addMenuItem(sw);
            }
            sub.menu.addMenuItem(new PopupMenu.PopupSeparatorMenuItem());
            sub.menu.addAction('Olvidar este móvil', () =>
                this._ext.client.send({type: 'unpair', device_id: d.id}));
            this.menu.addMenuItem(sub);
        }

        this.menu.addMenuItem(new PopupMenu.PopupSeparatorMenuItem());
        this.menu.addAction('Emparejar un móvil…', () => this._ext.openPairDialog());
    }
});

// --- extensión -----------------------------------------------------------------

export default class SysBridgeExtension extends Extension {
    enable() {
        this.status = null;
        this.serviceUp = false;
        this._indicator = null;
        this._dialog = null;
        this._focusWindow = null;
        this._titleId = 0;
        this._activityId = 0;
        this._chooser = null;

        this.client = new SysBridgeClient({
            onMessage: msg => this._onMessage(msg),
            onConnected: () => {
                this.serviceUp = true;
                this._sendSession();
                this._queueActivity();
                this._indicator?.update();
            },
            onDisconnected: () => {
                this.serviceUp = false;
                this.status = null;
                // Al volver a conectar, el servicio manda otra vez las que sigan activas.
                this._notifications?.clear();
                this._dialog?.close();
                this._indicator?.update();
            },
        });
        this._notifications = new PhoneNotifications({
            client: this.client,
            multiDevice: () => (this.status?.devices?.length ?? 0) > 1,
        });

        this._sessionId = Main.sessionMode.connect('updated', () => this._onSessionMode());
        this._focusId = global.display.connect('notify::focus-window', () => this._onFocus());
        this._onSessionMode();
        this._onFocus();
        this.client.start();
    }

    disable() {
        Main.sessionMode.disconnect(this._sessionId);
        global.display.disconnect(this._focusId);
        this._watchTitle(null);
        if (this._activityId) {
            GLib.source_remove(this._activityId);
            this._activityId = 0;
        }
        cancelPending();
        this._chooser?.force_exit();
        this._chooser = null;
        cancelTransfers();
        this._notifications.destroy();
        this._notifications = null;
        this._dialog?.close();
        this._dialog = null;
        this._indicator?.destroy();
        this._indicator = null;
        this.client.stop();
        this.client = null;
        this.status = null;
    }

    openPairDialog() {
        if (this._dialog || !this.serviceUp)
            return;
        this._dialog = new PairDialog(this.client);
        this._dialog.connect('destroy', () => {
            this._dialog = null;
        });
        this._dialog.open();
    }

    shareClipboard(deviceId) {
        St.Clipboard.get_default().get_text(St.ClipboardType.CLIPBOARD, (clip, text) => {
            if (!text?.trim()) {
                Main.notify('SysBridge', 'El portapapeles está vacío');
                return;
            }
            const url = URL_RE.test(text.trim());
            this.client?.send({
                type: 'share', device_id: deviceId,
                kind: url ? 'url' : 'text', content: url ? text.trim() : text,
            });
        });
    }

    // --- archivos ---

    // «Enviar archivos…»: zenity elige (desde Shell no hay selector propio) y se mandan uno tras otro.
    chooseFiles(deviceId) {
        if (this._chooser)
            return;
        let proc;
        try {
            proc = Gio.Subprocess.new(
                ['zenity', '--file-selection', '--multiple', '--separator=\n', '--title=Enviar al móvil'],
                Gio.SubprocessFlags.STDOUT_PIPE | Gio.SubprocessFlags.STDERR_SILENCE);
        } catch (e) {
            Main.notify('SysBridge', 'Para elegir archivos hace falta zenity (sudo apt install zenity)');
            return;
        }
        this._chooser = proc;
        proc.communicate_utf8_async(null, null, (p, res) => {
            if (this._chooser === p)
                this._chooser = null;
            let out;
            try {
                [, out] = p.communicate_utf8_finish(res);
            } catch (e) {
                logError(e, 'SysBridge: zenity');
                return;
            }
            // Cancelado (o la extensión ya no está).
            if (!this.client || !p.get_successful())
                return;
            const paths = (out ?? '').split('\n').filter(path => path !== '');
            this._sendFiles(paths, deviceId).catch(e => logError(e, 'SysBridge: envío de archivos'));
        });
    }

    async _sendFiles(paths, deviceId) {
        let sent = 0;
        for (const path of paths) {
            const result = await sendFile(path, deviceId);
            if (!this.client)
                return; // desactivada a mitad
            if (result.ok) {
                sent++;
                continue;
            }
            Main.notify('SysBridge', `${GLib.path_get_basename(path)}: ${result.message}`);
            if (SEND_STOP_ERRORS.has(result.error))
                break;
        }
        if (sent > 0)
            Main.notify('SysBridge', `Enviado al móvil: ${sent} ${sent === 1 ? 'archivo' : 'archivos'}`);
    }

    async _receiveFile(msg) {
        const result = await receiveFile(msg, this.client);
        if (!this.client)
            return;
        if (result.ok)
            this._notifyReceived(msg.device, result.file);
        else if (result.error === 'save_failed')
            Main.notify('SysBridge', `No se pudo guardar ${msg.name} con su nombre: ha quedado en ${result.part.get_path()}`);
        else
            log(`SysBridge: no se recibió ${msg.name}: ${result.error}`);
    }

    _notifyReceived(device, file) {
        const source = MessageTray.getSystemSource();
        const n = new MessageTray.Notification({
            source, title: device ? `Recibido de ${device}` : 'Recibido del móvil', body: file.get_basename(),
        });
        n.addAction('Abrir', () => {
            try {
                Gio.AppInfo.launch_default_for_uri(file.get_uri(), global.create_app_launch_context(0, -1));
            } catch (e) {
                Main.notify('SysBridge', `No hay ninguna aplicación para abrir ${file.get_basename()}`);
            }
        });
        n.addAction('Mostrar en la carpeta', () => showInFolder(file));
        source.addNotification(n);
    }

    // En la pantalla de bloqueo no se enseña nada; el cliente sigue vivo para las órdenes.
    _onSessionMode() {
        const locked = Main.sessionMode.isLocked;
        if (locked && this._indicator) {
            this._dialog?.close();
            this._indicator.destroy();
            this._indicator = null;
        } else if (!locked && !this._indicator) {
            this._indicator = new Indicator(this);
            Main.panel.addToStatusArea(this.uuid, this._indicator);
        }
        this._sendSession();
        this._queueActivity();
    }

    _sendSession() {
        this.client?.send({type: 'session', locked: Main.sessionMode.isLocked});
    }

    _onMessage(msg) {
        switch (msg.type) {
        case 'status':
            this.status = msg;
            this._indicator?.update();
            break;
        case 'pairing':
            this._dialog?.showPairing(msg);
            break;
        case 'paired':
            if (this._dialog)
                this._dialog.paired(msg.device);
            else
                Main.notify('SysBridge', `${msg.device?.name ?? 'Móvil'} emparejado`);
            break;
        case 'command':
            this._command(msg);
            break;
        case 'share_result':
            if (!msg.ok)
                Main.notify('SysBridge', SHARE_ERRORS[msg.error] ?? 'No se pudo enviar al móvil');
            break;
        case 'phone_alert':
            this._phoneAlert(msg);
            break;
        case 'notification':
            this._notifications?.show(msg);
            break;
        case 'notification_removed':
            this._notifications?.remove(msg.device_id, msg.key);
            break;
        case 'notifications_clear':
            this._notifications?.clear(msg.device_id ?? null);
            break;
        case 'notification_result':
            this._notifications?.result(msg);
            break;
        case 'file_incoming':
            this._receiveFile(msg).catch(e => logError(e, 'SysBridge: recepción de archivo'));
            break;
        case 'unlock':
            if (msg.state === 'denied' && !Main.sessionMode.isLocked)
                Main.notify('SysBridge', 'Desbloqueo rechazado desde el móvil');
            break;
        case 'error':
            log(`SysBridge: ${msg.code}: ${msg.message}`);
            break;
        }
    }

    _phoneAlert(msg) {
        const name = msg.device ?? 'El móvil';
        if (msg.kind === 'battery_charged')
            Main.notify('SysBridge', msg.threshold >= 100
                ? `${name} está cargado del todo`
                : `${name} ha llegado al ${msg.battery} % de batería`);
        else if (msg.kind === 'battery_low')
            Main.notify('SysBridge', `${name} tiene poca batería (${msg.battery} %)`);
    }

    async _command(msg) {
        // Una orden que llega tarde (p. ej. tras un atasco) ya no se ejecuta: el móvil la dio por fallida.
        if (msg.expires_at && Date.now() / 1000 > msg.expires_at) {
            this.client?.send({type: 'command_result', id: msg.id, ok: false, error: 'expired'});
            return;
        }
        const result = await runCommand(msg.action, msg.args ?? {}, msg.device);
        this.client?.send({type: 'command_result', id: msg.id, ...result});
    }

    // --- actividad: aplicación y título de la ventana con el foco ---

    _onFocus() {
        this._watchTitle(global.display.focus_window);
        this._queueActivity();
    }

    _watchTitle(win) {
        try {
            if (this._focusWindow && this._titleId)
                this._focusWindow.disconnect(this._titleId);
        } catch (e) {
            // la ventana ya no existe
        }
        this._focusWindow = win;
        this._titleId = win ? win.connect('notify::title', () => this._queueActivity()) : 0;
    }

    _queueActivity() {
        if (this._activityId)
            return;
        this._activityId = GLib.timeout_add(GLib.PRIORITY_DEFAULT, ACTIVITY_DELAY_MS, () => {
            this._activityId = 0;
            this._sendActivity();
            return GLib.SOURCE_REMOVE;
        });
    }

    _sendActivity() {
        if (!this.client?.connected)
            return;
        const win = Main.sessionMode.isLocked ? null : global.display.focus_window;
        const app = win ? Shell.WindowTracker.get_default().get_window_app(win) : null;
        this.client.send({
            type: 'activity',
            app: app?.get_name() ?? '',
            app_id: app?.get_id() ?? '',
            title: win?.get_title() ?? '',
        });
    }
}
