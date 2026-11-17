// Notificaciones del móvil en la bandeja de GNOME: una fuente por app, con sus acciones y respuestas.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import GObject from 'gi://GObject';
import St from 'gi://St';
import Clutter from 'gi://Clutter';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as MessageTray from 'resource:///org/gnome/shell/ui/messageTray.js';
import * as ModalDialog from 'resource:///org/gnome/shell/ui/modalDialog.js';

import {pausePlayback, resumePlayback} from './commands.js';

const {DISMISSED, REPLACED, SOURCE_CLOSED} = MessageTray.NotificationDestroyedReason;
const PHONE_ICON = new Gio.ThemedIcon({names: ['phone-symbolic', 'smartphone-symbolic']});
const SOUND = new MessageTray.Sound(null, 'message-new-instant');
const MAX_REPLY = 4000;

const RESULT_ERRORS = {
    not_connected: 'El móvil no está conectado',
    unknown_notification: 'Esa notificación ya no está en el móvil',
    bad_args: 'El móvil no ha aceptado esa acción',
};

function iconFrom(b64) {
    if (!b64)
        return null;
    try {
        return Gio.BytesIcon.new(new GLib.Bytes(GLib.base64_decode(b64)));
    } catch (e) {
        return null;
    }
}

function datetimeFrom(ts) {
    return typeof ts === 'number' && ts > 0
        ? GLib.DateTime.new_from_unix_local(Math.floor(ts))
        : GLib.DateTime.new_now_local();
}

// --- diálogo para responder ----------------------------------------------------

const ReplyDialog = GObject.registerClass(
class ReplyDialog extends ModalDialog.ModalDialog {
    _init(item, onSend) {
        super._init({styleClass: 'sysbridge-reply-dialog', destroyOnClose: true});
        this._onSend = onSend;

        const box = new St.BoxLayout({orientation: Clutter.Orientation.VERTICAL, style_class: 'sysbridge-reply-box'});
        box.add_child(new St.Label({text: `Responder a ${item.title || item.appName}`,
            style_class: 'sysbridge-reply-title'}));
        if (item.text) {
            const text = item.text.length > 300 ? `${item.text.slice(0, 300)}…` : item.text;
            const quote = new St.Label({text, style_class: 'sysbridge-reply-quote'});
            quote.clutter_text.line_wrap = true;
            box.add_child(quote);
        }
        this._entry = new St.Entry({hint_text: 'Escribe la respuesta…', can_focus: true,
            style_class: 'sysbridge-reply-entry', x_expand: true});
        this._entry.clutter_text.max_length = MAX_REPLY;
        this._entry.clutter_text.connect('activate', () => this._send());
        this._entry.clutter_text.connect('text-changed', () => this._sync());
        box.add_child(this._entry);
        this.contentLayout.add_child(box);

        this.addButton({label: 'Cancelar', action: () => this.close(), key: Clutter.KEY_Escape});
        this._sendButton = this.addButton({label: 'Enviar', action: () => this._send(), default: true});
        this.setInitialKeyFocus(this._entry);
        this._sync();
    }

    _sync() {
        const ok = this._entry.text.trim() !== '';
        this._sendButton.reactive = ok;
        this._sendButton.can_focus = ok;
    }

    _send() {
        // Intro llega por el campo y por la tecla del botón por defecto: solo vale la primera.
        const text = this._entry.text;
        if (this._sent || !text.trim())
            return;
        this._sent = true;
        this._onSend(text);
        this.close();
    }
});

// --- gestor ----------------------------------------------------------------------

export class PhoneNotifications {
    constructor({client, settings, multiDevice}) {
        this._client = client;
        this._settings = settings;
        this._multiDevice = multiDevice;
        // Al silenciar una app en las preferencias, sus notificaciones se quitan de aquí (no del móvil).
        this._mutedId = settings.connect('changed::muted-apps', () => {
            const muted = new Set(settings.get_strv('muted-apps'));
            for (const item of [...this._items.values()]) {
                if (muted.has(item.app))
                    this._drop(item, SOURCE_CLOSED);
            }
        });
        this._sources = new Map(); // `${device_id}\n${app}` -> MessageTray.Source
        this._pausedForCall = new Map(); // id de la notificación de llamada -> reproductores que pausó
        this._items = new Map(); // `${device_id}\n${key}` -> item
        this._dialog = null;
    }

    show(msg) {
        if (!msg.device_id || !msg.key || !msg.app)
            return;
        this._remember(msg.app, msg.app_name);
        if (this._settings.get_strv('muted-apps').includes(msg.app))
            return;
        const id = `${msg.device_id}\n${msg.key}`;
        const old = this._items.get(id);
        // Sin avisos emergentes (preferencias), todo va a la lista sin banner ni sonido; las llamadas no.
        const silent = msg.silent === true ||
            (msg.category !== 'call' && !this._settings.get_boolean('notification-banners'));

        // Una actualización silenciosa (progreso, el mismo mensaje otra vez…) se cambia en su sitio.
        if (old && silent) {
            this._fill(old, msg);
            return;
        }
        if (old)
            this._drop(old, REPLACED);

        const source = this._source(msg);
        const n = new MessageTray.Notification({
            source,
            urgency: msg.category === 'call' ? MessageTray.Urgency.CRITICAL : MessageTray.Urgency.NORMAL,
            // Ya vista (o sin aviso en el móvil): va a la lista sin banner ni sonido.
            acknowledged: silent,
            sound: silent ? null : SOUND,
        });
        const item = {id, deviceId: msg.device_id, key: msg.key, app: msg.app, notification: n, handled: false};
        this._fill(item, msg);
        this._items.set(id, item);

        // Pulsar la notificación solo la quita de aquí; la X (o «Borrar todo») la descarta en el móvil.
        n.connect('activated', () => {
            item.handled = true;
        });
        n.connect('destroy', (_n, reason) => this._onDestroy(item, reason));
        source.addNotification(n);

        if (!silent && !old && msg.category === 'call') {
            pausePlayback().then(paused => {
                if (paused.length)
                    this._pausedForCall.set(id, paused);
            }).catch(e => logError(e, 'SysBridge: no se pudo pausar la música'));
        }
    }

    remove(deviceId, key) {
        const item = this._items.get(`${deviceId}\n${key}`);
        if (item)
            this._drop(item, SOURCE_CLOSED);
    }

    // Sin deviceId, las de todos los móviles.
    clear(deviceId) {
        for (const item of [...this._items.values()]) {
            if (!deviceId || item.deviceId === deviceId)
                this._drop(item, SOURCE_CLOSED);
        }
        if (!deviceId || this._dialog?.deviceId === deviceId)
            this._dialog?.close();
    }

    result(msg) {
        if (!msg.ok)
            Main.notify('SysBridge', RESULT_ERRORS[msg.error] ?? 'No se pudo hacer en el móvil');
    }

    destroy() {
        this._settings.disconnect(this._mutedId);
        this.clear();
        this._client = null;
        this._settings = null;
    }

    // Apunta la app para poder silenciarla desde las preferencias (solo cuando es nueva o cambia el nombre).
    _remember(app, appName) {
        const name = appName || app;
        const known = this._settings.get_value('known-apps').deepUnpack();
        if (known[app] === name)
            return;
        known[app] = name;
        this._settings.set_value('known-apps', new GLib.Variant('a{ss}', known));
    }

    _source(msg) {
        const sid = `${msg.device_id}\n${msg.app}`;
        let source = this._sources.get(sid);
        const name = msg.app_name || msg.app;
        const title = this._multiDevice() && msg.device ? `${name} · ${msg.device}` : name;
        if (source) {
            if (source.title !== title)
                source.title = title;
            return source;
        }
        source = new MessageTray.Source({title, icon: PHONE_ICON});
        // La fuente se destruye sola al quedarse sin notificaciones.
        source.connect('destroy', () => {
            if (this._sources.get(sid) === source)
                this._sources.delete(sid);
        });
        this._sources.set(sid, source);
        Main.messageTray.add(source);
        return source;
    }

    _fill(item, msg) {
        const n = item.notification;
        item.title = msg.title ?? '';
        item.text = msg.text ?? '';
        item.appName = msg.app_name || msg.app;
        n.title = item.title || item.appName;
        n.body = item.text;
        n.gicon = iconFrom(msg.icon) ?? PHONE_ICON;
        n.clearActions();
        for (const a of msg.actions ?? []) {
            n.addAction(a.title, () => {
                item.handled = true;
                if (a.reply)
                    this._askReply(item, a.index);
                else
                    this._send({type: 'notification_action', device_id: item.deviceId, key: item.key, action: a.index});
            });
        }
        // Al final: cambiar lo demás pondría la hora de ahora.
        n.datetime = datetimeFrom(msg.time);
    }

    _askReply(item, index) {
        if (Main.sessionMode.isLocked)
            return;
        this._dialog?.close();
        const dialog = new ReplyDialog(item, text =>
            this._send({type: 'notification_action', device_id: item.deviceId, key: item.key, action: index, reply: text}));
        dialog.deviceId = item.deviceId;
        dialog.connect('destroy', () => {
            if (this._dialog === dialog)
                this._dialog = null;
        });
        this._dialog = dialog;
        dialog.open();
    }

    _send(msg) {
        if (!this._client?.send(msg))
            Main.notify('SysBridge', RESULT_ERRORS.not_connected);
    }

    // Quitar desde aquí sin avisar al móvil (ya lo sabe, o es una versión nueva).
    _drop(item, reason) {
        item.handled = true;
        item.notification.destroy(reason);
    }

    _onDestroy(item, reason) {
        if (this._items.get(item.id) === item)
            this._items.delete(item.id);
        // La llamada acabó (o se quitó su aviso): vuelve la música que se pausó por ella. Si es una
        // actualización de la misma llamada (REPLACED), todavía no.
        const paused = this._pausedForCall.get(item.id);
        if (paused && reason !== REPLACED) {
            this._pausedForCall.delete(item.id);
            resumePlayback(paused).catch(e => logError(e, 'SysBridge: no se pudo reanudar la música'));
        }
        if (!item.handled && reason === DISMISSED && this._client)
            this._client.send({type: 'notification_dismiss', device_id: item.deviceId, key: item.key});
    }
}
