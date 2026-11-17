// Apagar, reiniciar, hibernar o cerrar sesión por orden del móvil, con 10 s para cancelar en el PC.
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as MessageTray from 'resource:///org/gnome/shell/ui/messageTray.js';

export const POWER_DELAY = 10;
const LABELS = {poweroff: 'apagará', reboot: 'reiniciará', hibernate: 'hibernará', logout: 'cerrará la sesión de'};

function call(bus, name, path, iface, method, params) {
    return new Promise((resolve, reject) => {
        bus.call(name, path, iface, method, params, null, Gio.DBusCallFlags.NONE, 10000, null, (c, res) => {
            try {
                resolve(c.call_finish(res));
            } catch (e) {
                reject(e);
            }
        });
    });
}

function execute(action) {
    if (action === 'logout') // 1 = sin el diálogo de confirmación de GNOME
        return call(Gio.DBus.session, 'org.gnome.SessionManager', '/org/gnome/SessionManager',
            'org.gnome.SessionManager', 'Logout', new GLib.Variant('(u)', [1]));
    const method = {poweroff: 'PowerOff', reboot: 'Reboot', hibernate: 'Hibernate'}[action];
    return call(Gio.DBus.system, 'org.freedesktop.login1', '/org/freedesktop/login1',
        'org.freedesktop.login1.Manager', method, new GLib.Variant('(b)', [false]));
}

export class PowerScheduler {
    // `run` se puede cambiar en pruebas (un Shell anidado usa el bus del sistema de verdad).
    constructor(run = execute) {
        this._pending = null;
        this.run = run;
    }

    get pending() {
        return this._pending !== null;
    }

    // Programa la acción; devuelve false si ya había otra en cuenta atrás.
    schedule(action, device) {
        if (!LABELS[action])
            throw new Error('bad_args');
        if (this._pending)
            return false;
        const source = MessageTray.getSystemSource();
        const who = device ?? 'Tu móvil';
        const n = new MessageTray.Notification({
            source, title: `${who} ${LABELS[action]} este PC`,
            body: `En ${POWER_DELAY} segundos. Guarda lo que tengas abierto o cancélalo.`,
            urgency: MessageTray.Urgency.CRITICAL, resident: true,
        });
        const pending = {action, notification: n, timer: 0, left: POWER_DELAY};
        n.addAction('Cancelar', () => this.cancel());
        n.addAction('Ahora', () => this._fire());
        pending.timer = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, 1, () => {
            pending.left--;
            if (pending.left <= 0) {
                pending.timer = 0;
                this._fire();
                return GLib.SOURCE_REMOVE;
            }
            n.body = `En ${pending.left} segundos. Guarda lo que tengas abierto o cancélalo.`;
            return GLib.SOURCE_CONTINUE;
        });
        this._pending = pending;
        source.addNotification(n);
        return true;
    }

    cancel() {
        const p = this._pending;
        if (!p)
            return;
        this._pending = null;
        if (p.timer)
            GLib.source_remove(p.timer);
        p.notification.destroy();
        Main.notify('SysBridge', 'Cancelado');
    }

    _fire() {
        const p = this._pending;
        if (!p)
            return;
        this._pending = null;
        if (p.timer)
            GLib.source_remove(p.timer);
        p.notification.destroy();
        Promise.resolve(this.run(p.action)).catch(e => {
            logError(e, `SysBridge: no se pudo ${p.action}`);
            Main.notify('SysBridge', 'No se pudo hacer lo que pidió el móvil');
        });
    }

    destroy() {
        // Al desactivar la extensión no se apaga nada que estuviera en cuenta atrás.
        if (this._pending) {
            if (this._pending.timer)
                GLib.source_remove(this._pending.timer);
            this._pending.notification.destroy();
            this._pending = null;
        }
    }
}
