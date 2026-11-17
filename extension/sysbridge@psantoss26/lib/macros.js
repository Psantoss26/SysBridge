// Macros: órdenes fijas en ~/.config/sysbridge/macros.json que el móvil lanza por su id. Se ejecutan sin
// shell, con el argv tal cual; al daemon (y al móvil) solo va id, nombre, icono y si hay que confirmar.
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';

const ID_RE = /^[a-z0-9_-]{1,40}$/;

export function macrosFile() {
    return Gio.File.new_for_path(GLib.build_filenamev([GLib.get_user_config_dir(), 'sysbridge', 'macros.json']));
}

// Lee y valida el archivo; lo que no vale se salta (y un archivo roto es una lista vacía).
export function loadMacros(file = macrosFile()) {
    let data;
    try {
        const [, bytes] = file.load_contents(null);
        data = JSON.parse(new TextDecoder().decode(bytes));
    } catch (e) {
        return [];
    }
    const out = [];
    const seen = new Set();
    for (const m of Array.isArray(data) ? data : []) {
        if (!m || typeof m !== 'object' || !ID_RE.test(m.id ?? '') || seen.has(m.id))
            continue;
        if (typeof m.name !== 'string' || !m.name.trim())
            continue;
        if (!Array.isArray(m.argv) || !m.argv.length || !m.argv.every(a => typeof a === 'string'))
            continue;
        seen.add(m.id);
        out.push({id: m.id, name: m.name.trim(), icon: typeof m.icon === 'string' ? m.icon : '',
            argv: m.argv, confirm: m.confirm === true});
    }
    return out;
}

export function saveMacros(list, file = macrosFile()) {
    const dir = file.get_parent();
    try {
        dir.make_directory_with_parents(null);
    } catch (e) {
        if (!e.matches?.(Gio.IOErrorEnum, Gio.IOErrorEnum.EXISTS))
            throw e;
    }
    const text = JSON.stringify(list.map(({id, name, icon, argv, confirm}) => ({id, name, icon, argv, confirm})), null, 2);
    file.replace_contents(new TextEncoder().encode(`${text}\n`), null, false, Gio.FileCreateFlags.NONE, null);
}

export class MacroRunner {
    constructor(onChange) {
        this._onChange = onChange;
        this.list = loadMacros();
        this._monitor = macrosFile().monitor_file(Gio.FileMonitorFlags.NONE, null);
        this._monitorId = this._monitor.connect('changed', () => {
            this.list = loadMacros();
            this._onChange(this.publicList());
        });
    }

    // Lo que puede saber el móvil: sin los argv.
    publicList() {
        return this.list.map(({id, name, icon, confirm}) => ({id, name, icon, confirm}));
    }

    run(id) {
        const m = this.list.find(x => x.id === id);
        if (!m)
            return 'unknown_macro';
        try {
            Gio.Subprocess.new(m.argv, Gio.SubprocessFlags.STDOUT_SILENCE | Gio.SubprocessFlags.STDERR_SILENCE);
            return null;
        } catch (e) {
            return 'failed';
        }
    }

    destroy() {
        this._monitor.disconnect(this._monitorId);
        this._monitor.cancel();
    }
}
