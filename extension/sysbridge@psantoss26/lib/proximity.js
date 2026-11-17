// Bloqueo por proximidad: si el móvil se va (se desconecta) y no vuelve en N segundos, se avisa y,
// salvo que alguien cancele en 10 s, se bloquea la sesión. Nunca desbloquea (para eso, la huella).
import GLib from 'gi://GLib';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as MessageTray from 'resource:///org/gnome/shell/ui/messageTray.js';

const WARN_SECONDS = 10;

export class ProximityLock {
    constructor(settings) {
        this._settings = settings;
        this._wasOnline = false;
        this._wait = 0;
        this._countdown = 0;
        this._notification = null;
    }

    // Con cada `status`. `serviceUp` falso (el servicio se reinicia) no cuenta como «el móvil se fue».
    update(serviceUp, devices) {
        if (!serviceUp) {
            this.cancel();
            return;
        }
        const online = devices.some(d => d.connected);
        if (online)
            this.cancel();
        else if (this._wasOnline)
            this._start();
        this._wasOnline = online;
    }

    _start() {
        if (!this._settings.get_boolean('proximity-lock') || Main.sessionMode.isLocked || this._wait || this._countdown)
            return;
        const delay = Math.max(10, this._settings.get_int('proximity-delay'));
        this._wait = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, delay, () => {
            this._wait = 0;
            this._warn();
            return GLib.SOURCE_REMOVE;
        });
    }

    _warn() {
        if (Main.sessionMode.isLocked)
            return;
        const source = MessageTray.getSystemSource();
        const n = new MessageTray.Notification({
            source, title: 'El móvil se ha alejado',
            body: `El PC se bloqueará en ${WARN_SECONDS} segundos.`,
            urgency: MessageTray.Urgency.CRITICAL, resident: true,
        });
        n.addAction('Cancelar', () => this.cancel());
        this._notification = n;
        source.addNotification(n);
        this._countdown = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, WARN_SECONDS, () => {
            this._countdown = 0;
            this._dropNotification();
            if (!Main.sessionMode.isLocked)
                Main.screenShield.lock(true);
            return GLib.SOURCE_REMOVE;
        });
    }

    _dropNotification() {
        const n = this._notification;
        this._notification = null;
        n?.destroy();
    }

    cancel() {
        for (const key of ['_wait', '_countdown']) {
            if (this[key]) {
                GLib.source_remove(this[key]);
                this[key] = 0;
            }
        }
        this._dropNotification();
    }

    destroy() {
        this.cancel();
    }
}
