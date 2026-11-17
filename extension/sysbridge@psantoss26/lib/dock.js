// Acopla la ventana del panel (sysbridge-panel) al borde derecho: por encima de las demás, en todos
// los escritorios, alto completo y un ancho de móvil. El atajo la pliega (minimiza) y la despliega.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import Meta from 'gi://Meta';
import Shell from 'gi://Shell';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';

import {PANEL_APP_ID} from './util.js';

const WM_ID = PANEL_APP_ID.replace(/\.desktop$/, '');

// Ancho del panel según el alto de la pantalla: el de un móvil (≈ 9:19,5) con un margen.
export function dockWidth(workHeight) {
    return Math.max(360, Math.min(560, Math.round(workHeight * 0.46)));
}

// La ventana principal del panel; sus diálogos y la ventana de la webcam (transitorias) no se acoplan.
function isPanel(win) {
    return win?.get_window_type() === Meta.WindowType.NORMAL && !win.get_transient_for() &&
        (win.get_gtk_application_id() === WM_ID || win.get_wm_class() === WM_ID);
}

export class PanelDock {
    constructor(settings) {
        this._settings = settings;
        this._ids = [
            [global.display, global.display.connect('window-created', (d, win) => this._created(win))],
            [global.display, global.display.connect('workareas-changed', () => this._redockAll())],
            [settings, settings.connect('changed::dock-panel', () => this._redockAll())],
        ];
        this._sources = new Set();
        this._redockAll();
    }

    destroy() {
        for (const [obj, id] of this._ids)
            obj.disconnect(id);
        for (const id of this._sources)
            GLib.source_remove(id);
        this._sources.clear();
        // Al desactivar, la ventana vuelve a ser normal.
        for (const win of this._windows()) {
            win.unmake_above();
            win.unstick();
        }
    }

    _windows() {
        return global.display.list_all_windows().filter(isPanel);
    }

    _created(win) {
        if (win.get_window_type() !== Meta.WindowType.NORMAL)
            return;
        // En Wayland el id de la app puede llegar después de crear la ventana: se mira en el primer
        // fotograma, que es también cuando mover y redimensionar ya surte efecto.
        const actor = win.get_compositor_private();
        if (!actor) {
            this._later(() => isPanel(win) && this._dock(win));
            return;
        }
        const id = actor.connect('first-frame', () => {
            actor.disconnect(id);
            if (isPanel(win))
                this._dock(win);
            else if (isPanel(win.get_transient_for()))
                this._besidePanel(win, win.get_transient_for());
        });
    }

    _later(fn) {
        const id = GLib.idle_add(GLib.PRIORITY_DEFAULT, () => {
            this._sources.delete(id);
            fn();
            return GLib.SOURCE_REMOVE;
        });
        this._sources.add(id);
    }

    _redockAll() {
        for (const win of this._windows())
            this._dock(win);
    }

    _dock(win) {
        if (!this._settings.get_boolean('dock-panel')) {
            win.unmake_above();
            win.unstick();
            return;
        }
        const wa = Main.layoutManager.getWorkAreaForMonitor(win.get_monitor());
        const width = dockWidth(wa.height);
        // GNOME 50 tiene is_maximized()/unmaximize(); el 49, get_maximized()/unmaximize(flags).
        if (win.is_maximized?.() ?? win.get_maximized?.()) {
            try {
                win.unmaximize();
            } catch (e) {
                win.unmaximize(Meta.MaximizeFlags.BOTH);
            }
        }
        win.make_above();
        win.stick();
        win.move_resize_frame(true, wa.x + wa.width - width, wa.y, width, wa.height);
    }

    // Las ventanas del panel (webcam, diálogos grandes) van a su izquierda, no encima ni fuera de pantalla.
    _besidePanel(win, panel) {
        if (!this._settings.get_boolean('dock-panel'))
            return;
        const p = panel.get_frame_rect();
        const r = win.get_frame_rect();
        const wa = Main.layoutManager.getWorkAreaForMonitor(panel.get_monitor());
        const x = Math.max(wa.x, p.x - r.width - 12);
        const y = Math.max(wa.y, Math.min(p.y + 60, wa.y + wa.height - r.height));
        win.move_frame(true, x, y);
    }

    // El atajo: plegar si está delante, desplegar (o abrir) si no.
    toggle(extraArgs = []) {
        const win = this._windows()[0];
        if (win && !extraArgs.length) {
            if (win.has_focus() && !win.minimized) {
                win.minimize();
                return;
            }
            win.unminimize();
            Main.activateWindow(win);
            return;
        }
        launchPanel(extraArgs);
    }
}

// Abre el panel; con argumentos (p. ej. --pantalla) los pasa aunque ya esté abierto.
export function launchPanel(args = []) {
    const app = Shell.AppSystem.get_default().lookup_app(PANEL_APP_ID);
    if (!args.length) {
        Main.overview.hide();
        app?.activate();
        return app !== null;
    }
    const exe = app?.get_app_info()?.get_commandline()?.split(' ')[0] ?? 'sysbridge-panel';
    try {
        Gio.Subprocess.new([exe, ...args], Gio.SubprocessFlags.NONE);
        Main.overview.hide();
        return true;
    } catch (e) {
        logError(e, 'SysBridge: no se pudo abrir el panel');
        return false;
    }
}
