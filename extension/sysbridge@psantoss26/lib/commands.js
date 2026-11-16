// Órdenes que llegan del móvil y se ejecutan dentro de la sesión del usuario.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import St from 'gi://St';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';

const MPRIS_PREFIX = 'org.mpris.MediaPlayer2.';
const MEDIA_METHODS = {play_pause: 'PlayPause', next: 'Next', previous: 'Previous'};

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

async function mediaPlayer() {
    const players = await mediaPlayers();
    if (!players.length)
        throw new CommandError('no_player');
    // Prefiere el que está reproduciendo.
    for (const name of players) {
        if (await isPlaying(name))
            return name;
    }
    return players[0];
}

// Pausa lo que esté sonando (al entrar una llamada en el móvil).
export async function pausePlayback() {
    for (const name of await mediaPlayers()) {
        if (await isPlaying(name))
            await dbusCall(Gio.DBus.session, name, '/org/mpris/MediaPlayer2', 'org.mpris.MediaPlayer2.Player', 'Pause');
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
export async function runCommand(action, args, device) {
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
            St.Clipboard.get_default().set_text(St.ClipboardType.CLIPBOARD, args.text);
            Main.notify('SysBridge', `Portapapeles recibido de ${device ?? 'tu móvil'}`);
            return {ok: true};
        }

        case 'media': {
            const method = MEDIA_METHODS[args.key];
            if (!method)
                throw new CommandError('bad_args');
            const name = await mediaPlayer();
            await dbusCall(Gio.DBus.session, name, '/org/mpris/MediaPlayer2',
                'org.mpris.MediaPlayer2.Player', method);
            return {ok: true, data: {player: name.slice(MPRIS_PREFIX.length)}};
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
