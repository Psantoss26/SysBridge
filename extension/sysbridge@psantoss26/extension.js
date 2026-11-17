// SysBridge: el móvil en Ajustes rápidos y las órdenes del móvil dentro de la sesión.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import Meta from 'gi://Meta';
import Shell from 'gi://Shell';
import St from 'gi://St';

import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as MessageTray from 'resource:///org/gnome/shell/ui/messageTray.js';

import {SysBridgeClient} from './lib/client.js';
import {runCommand, cancelPending} from './lib/commands.js';
import {cancelTransfers, receiveFile, sendFile} from './lib/files.js';
import {PhoneNotifications} from './lib/notifications.js';
import {PairDialog} from './lib/pairDialog.js';
import {PanelDock} from './lib/dock.js';
import {VirtualInput} from './lib/input.js';
import {MacroRunner} from './lib/macros.js';
import {ClipboardSync} from './lib/clipboard.js';
import {DndSync} from './lib/dnd.js';
import {ProximityLock} from './lib/proximity.js';
import {MediaWatcher} from './lib/media.js';
import {PowerScheduler} from './lib/power.js';
import {SysBridgeIndicator} from './lib/quickSettings.js';
import {PANEL_APP_ID, URL_RE, showInFolder} from './lib/util.js';

const ACTIVITY_DELAY_MS = 600;

// Con estos errores, los demás archivos de la tanda fallarían igual: se para y se avisa una vez.
const SEND_STOP_ERRORS = new Set(['not_connected', 'unsupported', 'forbidden', 'no_service']);

const SHARE_ERRORS = {
    not_connected: 'El móvil no está conectado',
    unsupported: 'Actualiza la app del móvil para recibir enlaces y texto',
    bad_args: 'Solo se pueden enviar enlaces http(s) o texto de hasta 100 000 caracteres',
};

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
        this.settings = this.getSettings();
        this._settingsId = this.settings.connect('changed::show-battery', () => this._indicator?.update());

        this.client = new SysBridgeClient({
            onMessage: msg => this._onMessage(msg),
            onConnected: () => {
                this.serviceUp = true;
                this.client.send({type: 'macros', macros: this._macros?.publicList() ?? []});
                this._sendSession();
                this._queueActivity();
                this._indicator?.update();
            },
            onDisconnected: () => {
                this.serviceUp = false;
                this._proximity?.update(false, []);
                this._input?.release();
                this._media?.setWatching(false);
                this.status = null;
                // Al volver a conectar, el servicio manda otra vez las que sigan activas.
                this._notifications?.clear();
                this._dialog?.close();
                this._indicator?.update();
            },
        });
        this._notifications = new PhoneNotifications({
            client: this.client,
            settings: this.settings,
            multiDevice: () => (this.status?.devices?.length ?? 0) > 1,
        });

        this._dock = new PanelDock(this.settings);
        this._input = new VirtualInput();
        this._power = new PowerScheduler();
        this._media = new MediaWatcher(msg => this.client?.send(msg));
        this._macros = new MacroRunner(list => this.client?.send({type: 'macros', macros: list}));
        this._clipboard = new ClipboardSync(this.settings, msg => this.client?.send(msg));
        this._proximity = new ProximityLock(this.settings);
        this._dnd = new DndSync(this.settings, msg => this.client?.send(msg));
        Main.wm.addKeybinding('toggle-panel', this.settings, Meta.KeyBindingFlags.NONE,
            Shell.ActionMode.NORMAL | Shell.ActionMode.OVERVIEW, () => this.openPanel());

        this._sessionId = Main.sessionMode.connect('updated', () => this._onSessionMode());
        this._focusId = global.display.connect('notify::focus-window', () => this._onFocus());
        this._onSessionMode();
        this._onFocus();
        this.client.start();
    }

    disable() {
        Main.wm.removeKeybinding('toggle-panel');
        this._dock.destroy();
        this._dock = null;
        this._input.destroy();
        this._power.destroy();
        this._media.destroy();
        this._macros.destroy();
        this._clipboard.destroy();
        this._proximity.destroy();
        this._dnd.destroy();
        this._input = this._power = this._media = this._macros = this._clipboard = this._proximity = this._dnd = null;
        this.settings.disconnect(this._settingsId);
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
        this.settings = null;
    }

    // --- panel de escritorio (sysbridge-panel) ---

    _panelApp() {
        return Shell.AppSystem.get_default().lookup_app(PANEL_APP_ID);
    }

    panelAvailable() {
        return this._panelApp() !== null;
    }

    // Abre el panel, lo pliega o lo despliega. Con `screen`, abre directamente la pantalla del móvil.
    openPanel(screen = false) {
        if (!this.panelAvailable()) {
            Main.notify('SysBridge', 'El panel del móvil no está instalado (vuelve a ejecutar instalar.sh)');
            return;
        }
        this._dock.toggle(screen ? ['--pantalla'] : []);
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
        const result = await receiveFile(msg, this.client, this.settings.get_string('download-dir'));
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
        n.addAction('Mostrar en la carpeta', () => showInFolder(file, global.create_app_launch_context(0, -1)));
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
            this._indicator = new SysBridgeIndicator(this);
            Main.panel.statusArea.quickSettings.addExternalIndicator(this._indicator);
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
            this._proximity?.update(true, msg.devices ?? []);
            this._dnd?.update(msg.devices ?? []);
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
        case 'pc_input':
            this._input?.handle(msg);
            break;
        case 'media_watch':
            this._media?.setWatching(msg.on === true);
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
        const result = await runCommand(msg.action, msg.args ?? {}, msg.device,
            {power: this._power, macros: this._macros, media: this._media, clipboard: this._clipboard});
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
