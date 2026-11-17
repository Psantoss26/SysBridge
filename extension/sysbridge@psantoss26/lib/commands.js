// Órdenes que llegan del móvil y se ejecutan dentro de la sesión del usuario.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import St from 'gi://St';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';

const MPRIS_PREFIX = 'org.mpris.MediaPlayer2.';
const MEDIA_METHODS = {play_pause: 'PlayPause', play: 'Play', pause: 'Pause', stop: 'Stop', next: 'Next', previous: 'Previous'};

class CommandError extends Error {}

const sources = new Set();

// Para los pitidos pendientes al desactivar la extensión.
export function cancelPending() {
    for (const id of sources)
        GLib.source_remove(id);
    sources.clear();
}

function dbusCall(bus, name, path, iface, method, params = null, type = null) {
    return new Promise((resolve, reject) => {
        bus.call(name, path, iface, method, params, type, Gio.DBusCallFlags.NONE, 5000, null,
            (conn, res) => {
                try {
                    resolve(conn.call_finish(res));
                } catch (e) {
                    reject(e);
                }
            });
    });
}

function run(argv) {
    return new Promise((resolve, reject) => {
        let proc;
        try {
            proc = Gio.Subprocess.new(argv, Gio.SubprocessFlags.STDOUT_SILENCE | Gio.SubprocessFlags.STDERR_SILENCE);
        } catch (e) {
            reject(new CommandError('not_available'));
            return;
        }
        proc.wait_check_async(null, (p, res) => {
            try {
                p.wait_check_finish(res);
                resolve();
            } catch (e) {
                reject(new CommandError('failed'));
            }
        });
    });
}

async function mediaPlayers() {
    const reply = await dbusCall(Gio.DBus.session, 'org.freedesktop.DBus', '/org/freedesktop/DBus',
        'org.freedesktop.DBus', 'ListNames', null, new GLib.VariantType('(as)'));
    return reply.deepUnpack()[0].filter(n => n.startsWith(MPRIS_PREFIX));
}

async function isPlaying(name) {
    try {
        const st = await dbusCall(Gio.DBus.session, name, '/org/mpris/MediaPlayer2',
            'org.freedesktop.DBus.Properties', 'Get',
            new GLib.Variant('(ss)', ['org.mpris.MediaPlayer2.Player', 'PlaybackStatus']),
            new GLib.VariantType('(v)'));
        return st.deepUnpack()[0].unpack() === 'Playing';
    } catch (e) {
        return false; // reproductor sin esa propiedad
    }
}

async function mediaPlayer(preferred = null) {
    const players = await mediaPlayers();
    if (!players.length)
        throw new CommandError('no_player');
    if (typeof preferred === 'string' && players.includes(MPRIS_PREFIX + preferred))
        return MPRIS_PREFIX + preferred;
    // Prefiere el que está reproduciendo.
    for (const name of players) {
        if (await isPlaying(name))
            return name;
    }
    return players[0];
}

// Salta a `position` (µs): SetPosition si el reproductor da el id de la pista, y si no, Seek relativo.
async function seek(name, position) {
    const props = await dbusCall(Gio.DBus.session, name, '/org/mpris/MediaPlayer2', 'org.freedesktop.DBus.Properties',
        'GetAll', new GLib.Variant('(s)', ['org.mpris.MediaPlayer2.Player']), new GLib.VariantType('(a{sv})'));
    const p = props.recursiveUnpack()[0];
    if (p.CanSeek === false)
        throw new CommandError('bad_args');
    const track = p.Metadata?.['mpris:trackid'];
    if (track)
        await dbusCall(Gio.DBus.session, name, '/org/mpris/MediaPlayer2', 'org.mpris.MediaPlayer2.Player',
            'SetPosition', new GLib.Variant('(ox)', [track, position]));
    else
        await dbusCall(Gio.DBus.session, name, '/org/mpris/MediaPlayer2', 'org.mpris.MediaPlayer2.Player',
            'Seek', new GLib.Variant('(x)', [position - Number(p.Position ?? 0)]));
}

function readText(path) {
    try {
        const [ok, bytes] = GLib.file_get_contents(path);
        return ok ? new TextDecoder().decode(bytes) : null;
    } catch (e) {
        return null;
    }
}

// Unix time de inicio de un proceso, como lo calcula psutil: btime + campo 22 de /proc/<pid>/stat.
function processStart(pid) {
    const stat = readText(`/proc/${pid}/stat`);
    const btime = readText('/proc/stat')?.match(/^btime (\d+)$/m)?.[1];
    if (!stat || !btime)
        return null;
    const fields = stat.slice(stat.lastIndexOf(')') + 2).split(' ');
    return Number(btime) + Number(fields[19]) / 100; // CLK_TCK = 100 en Linux
}

// Cierra (SIGTERM) un proceso del usuario si sigue siendo el que vio el móvil.
async function killProcess(args) {
    const pid = Number(args.pid);
    if (!Number.isInteger(pid) || pid <= 1 || typeof args.name !== 'string' || typeof args.started !== 'number')
        throw new CommandError('bad_args');
    const status = readText(`/proc/${pid}/status`);
    if (!status)
        throw new CommandError('not_same_process');
    const uid = Number(status.match(/^Uid:\s+(\d+)/m)?.[1]);
    const comm = (readText(`/proc/${pid}/comm`) ?? '').trim();
    const started = processStart(pid);
    // psutil corta el nombre a 15 caracteres (comm) salvo que lo complete con la línea de órdenes.
    const sameName = comm && (args.name === comm || args.name.startsWith(comm));
    if (!sameName || started === null || Math.abs(started - args.started) > 2)
        throw new CommandError('not_same_process');
    const me = Number(readText('/proc/self/status')?.match(/^Uid:\s+(\d+)/m)?.[1]);
    const shellPid = Number(GLib.file_read_link('/proc/self'));
    if (uid !== me || pid === shellPid)
        throw new CommandError('not_allowed');
    await run(['kill', '-s', 'TERM', String(pid)]);
}

// Pausa lo que esté sonando (al entrar una llamada en el móvil). Devuelve los que pausó.
export async function pausePlayback() {
    const paused = [];
    for (const name of await mediaPlayers()) {
        if (await isPlaying(name)) {
            await dbusCall(Gio.DBus.session, name, '/org/mpris/MediaPlayer2', 'org.mpris.MediaPlayer2.Player', 'Pause');
            paused.push(name);
        }
    }
    return paused;
}

// Al acabar la llamada: reanuda solo los que se pausaron y siguen en pausa (si alguien los paró o
// cambió de pista a mano, se dejan como están).
export async function resumePlayback(names) {
    for (const name of names) {
        try {
            const st = await dbusCall(Gio.DBus.session, name, '/org/mpris/MediaPlayer2',
                'org.freedesktop.DBus.Properties', 'Get',
                new GLib.Variant('(ss)', ['org.mpris.MediaPlayer2.Player', 'PlaybackStatus']), new GLib.VariantType('(v)'));
            if (st.deepUnpack()[0].unpack() === 'Paused')
                await dbusCall(Gio.DBus.session, name, '/org/mpris/MediaPlayer2', 'org.mpris.MediaPlayer2.Player', 'Play');
        } catch (e) {
            // el reproductor ya no está
        }
    }
}

function findPc(device) {
    const player = global.display.get_sound_player();
    let n = 0;
    const id = GLib.timeout_add(GLib.PRIORITY_DEFAULT, 700, () => {
        player.play_from_theme('complete', 'SysBridge: buscar PC', null);
        if (++n < 6)
            return GLib.SOURCE_CONTINUE;
        sources.delete(id);
        return GLib.SOURCE_REMOVE;
    });
    sources.add(id);
    Main.notify('SysBridge', `${device ?? 'Tu móvil'} está buscando este PC`);
}

// Devuelve {ok, error?, data?} para el daemon.
// `ctx`: {power: PowerScheduler, macros: MacroRunner, media: MediaWatcher}.
export async function runCommand(action, args, device, ctx = {}) {
    const locked = Main.sessionMode.isLocked;
    try {
        switch (action) {
        case 'lock':
            // Se bloquea después de responder: el cambio de modo de sesión llega al instante.
            if (!locked) {
                const id = GLib.idle_add(GLib.PRIORITY_DEFAULT_IDLE, () => {
                    sources.delete(id);
                    Main.screenShield.lock(true);
                    return GLib.SOURCE_REMOVE;
                });
                sources.add(id);
            }
            return {ok: true};

        case 'suspend':
            await dbusCall(Gio.DBus.system, 'org.freedesktop.login1', '/org/freedesktop/login1',
                'org.freedesktop.login1.Manager', 'Suspend', new GLib.Variant('(b)', [false]));
            return {ok: true};

        case 'notify': {
            const title = String(args.title ?? device ?? 'SysBridge').slice(0, 120);
            const body = String(args.body ?? '').slice(0, 1000);
            Main.notify(title, body);
            return {ok: true};
        }

        case 'open_url': {
            if (locked)
                throw new CommandError('locked');
            const url = String(args.url ?? '');
            const scheme = GLib.Uri.peek_scheme(url);
            if (scheme !== 'http' && scheme !== 'https')
                throw new CommandError('bad_args');
            Gio.AppInfo.launch_default_for_uri(url, global.create_app_launch_context(0, -1));
            return {ok: true};
        }

        case 'clipboard_set': {
            if (locked)
                throw new CommandError('locked');
            if (typeof args.text !== 'string')
                throw new CommandError('bad_args');
            ctx.clipboard?.noteFromPhone(args.text); // que no vuelva al móvil
            St.Clipboard.get_default().set_text(St.ClipboardType.CLIPBOARD, args.text);
            Main.notify('SysBridge', `Portapapeles recibido de ${device ?? 'tu móvil'}`);
            return {ok: true};
        }

        case 'media': {
            const method = MEDIA_METHODS[args.key];
            if (!method && args.key !== 'seek')
                throw new CommandError('bad_args');
            const name = await mediaPlayer(args.player);
            if (ctx.media && typeof args.player === 'string')
                ctx.media.preferred = args.player;
            if (args.key === 'seek') {
                const position = Math.round(Number(args.position));
                if (!Number.isFinite(position) || position < 0)
                    throw new CommandError('bad_args');
                await seek(name, position);
            } else {
                await dbusCall(Gio.DBus.session, name, '/org/mpris/MediaPlayer2',
                    'org.mpris.MediaPlayer2.Player', method);
            }
            ctx.media?.poke();
            return {ok: true, data: {player: name.slice(MPRIS_PREFIX.length)}};
        }

        case 'power': {
            if (!ctx.power)
                throw new CommandError('unknown_action');
            let scheduled;
            try {
                scheduled = ctx.power.schedule(String(args.action), device);
            } catch (e) {
                throw new CommandError('bad_args');
            }
            if (!scheduled)
                throw new CommandError('busy');
            return {ok: true, data: {delay: 10}};
        }

        case 'process_kill':
            await killProcess(args);
            return {ok: true};

        case 'macro_run': {
            if (locked)
                throw new CommandError('locked');
            // run() devuelve null si fue bien: no vale `??` aquí.
            const error = ctx.macros ? ctx.macros.run(String(args.id)) : 'unknown_macro';
            if (error)
                throw new CommandError(error);
            return {ok: true};
        }

        case 'volume': {
            if (typeof args.mute === 'boolean') {
                await run(['wpctl', 'set-mute', '@DEFAULT_AUDIO_SINK@', args.mute ? '1' : '0']);
                return {ok: true};
            }
            const delta = Math.round(Number(args.delta));
            if (!Number.isFinite(delta) || delta === 0 || Math.abs(delta) > 100)
                throw new CommandError('bad_args');
            const step = `${Math.abs(delta)}%${delta > 0 ? '+' : '-'}`;
            await run(['wpctl', 'set-volume', '-l', '1.0', '@DEFAULT_AUDIO_SINK@', step]);
            return {ok: true};
        }

        case 'find_pc':
            findPc(device);
            return {ok: true};

        default:
            throw new CommandError('unknown_action');
        }
    } catch (e) {
        if (e instanceof CommandError)
            return {ok: false, error: e.message};
        logError(e, `SysBridge: fallo al ejecutar ${action}`);
        return {ok: false, error: 'failed'};
    }
}
