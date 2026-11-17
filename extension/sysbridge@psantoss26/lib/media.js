// Qué suena en el PC (MPRIS), para el móvil. Solo se mira mientras el daemon lo pide (media_watch).
// Se manda cuando cambia algo, no cada segundo: el móvil avanza la posición él solo mientras suena,
// y si la real se separa más de 2 s (alguien saltó), se vuelve a mandar.
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import GdkPixbuf from 'gi://GdkPixbuf';

const PREFIX = 'org.mpris.MediaPlayer2.';
const PATH = '/org/mpris/MediaPlayer2';
const POLL_MS = 1000;
const ART_SIZE = 256;

function call(name, iface, method, params = null, type = null) {
    return new Promise((resolve, reject) => {
        Gio.DBus.session.call(name, PATH, iface, method, params, type, Gio.DBusCallFlags.NONE, 2000, null, (c, res) => {
            try {
                resolve(c.call_finish(res));
            } catch (e) {
                reject(e);
            }
        });
    });
}

async function getAll(name, iface) {
    const r = await call(name, 'org.freedesktop.DBus.Properties', 'GetAll', new GLib.Variant('(s)', [iface]),
        new GLib.VariantType('(a{sv})'));
    return r.recursiveUnpack()[0];
}

export async function listPlayers() {
    const r = await new Promise((resolve, reject) => {
        Gio.DBus.session.call('org.freedesktop.DBus', '/org/freedesktop/DBus', 'org.freedesktop.DBus', 'ListNames',
            null, new GLib.VariantType('(as)'), Gio.DBusCallFlags.NONE, 2000, null, (c, res) => {
                try {
                    resolve(c.call_finish(res));
                } catch (e) {
                    reject(e);
                }
            });
    });
    return r.deepUnpack()[0].filter(n => n.startsWith(PREFIX));
}

// Carátula local (file://) reducida a JPEG en base64; las de internet no se descargan.
const artCache = new Map();
function artFor(url) {
    if (!url || !url.startsWith('file://'))
        return null;
    if (artCache.has(url))
        return artCache.get(url);
    let out = null;
    try {
        const path = Gio.File.new_for_uri(url).get_path();
        const pix = GdkPixbuf.Pixbuf.new_from_file_at_scale(path, ART_SIZE, ART_SIZE, true);
        const [ok, buf] = pix.save_to_bufferv('jpeg', ['quality'], ['80']);
        if (ok && buf.length <= 96 * 1024)
            out = GLib.base64_encode(buf);
    } catch (e) {
        // sin carátula
    }
    if (artCache.size > 20)
        artCache.clear();
    artCache.set(url, out);
    return out;
}

// Estado del reproductor elegido (o el que suena, o el primero).
export async function readState(preferred = null) {
    const names = await listPlayers();
    const players = [];
    let active = null;
    let chosen = null;
    for (const name of names) {
        let ident = {};
        try {
            ident = await getAll(name, 'org.mpris.MediaPlayer2');
        } catch (e) {
            // reproductor que no contesta
        }
        let p;
        try {
            p = await getAll(name, 'org.mpris.MediaPlayer2.Player');
        } catch (e) {
            continue;
        }
        const id = name.slice(PREFIX.length);
        players.push({id, name: ident.Identity ?? id});
        const entry = {id, p};
        if (id === preferred)
            chosen = entry;
        else if (!chosen && p.PlaybackStatus === 'Playing')
            chosen = entry;
        if (!active)
            active = entry;
    }
    chosen ??= active;
    if (!chosen)
        return {players, active: null};
    const {id, p} = chosen;
    const meta = p.Metadata ?? {};
    const artist = meta['xesam:artist'];
    return {
        players,
        active: {
            player: id,
            title: meta['xesam:title'] ?? '',
            artist: Array.isArray(artist) ? artist.join(', ') : (artist ?? ''),
            album: meta['xesam:album'] ?? '',
            art: artFor(meta['mpris:artUrl']),
            length: Number(meta['mpris:length'] ?? 0),
            position: Number(p.Position ?? 0),
            playing: p.PlaybackStatus === 'Playing',
            can_seek: p.CanSeek === true,
            can_next: p.CanGoNext === true,
            can_prev: p.CanGoPrevious === true,
        },
    };
}

export class MediaWatcher {
    constructor(send) {
        this._send = send;
        this._timer = 0;
        this._last = null; // {key, position, at, playing}
        this.preferred = null;
    }

    setWatching(on) {
        if (on && !this._timer) {
            this._last = null;
            this._tick();
            this._timer = GLib.timeout_add(GLib.PRIORITY_DEFAULT, POLL_MS, () => {
                this._tick();
                return GLib.SOURCE_CONTINUE;
            });
        } else if (!on && this._timer) {
            GLib.source_remove(this._timer);
            this._timer = 0;
        }
    }

    // Tras una orden (siguiente, saltar…): mandar ya, sin esperar al próximo segundo.
    poke() {
        if (this._timer) {
            this._last = null;
            this._tick();
        }
    }

    async _tick() {
        let st;
        try {
            st = await readState(this.preferred);
        } catch (e) {
            return;
        }
        const a = st.active;
        const key = JSON.stringify([st.players, a && {...a, position: 0}]);
        const nowUs = GLib.get_monotonic_time();
        const last = this._last;
        let drift = false;
        if (last && a) {
            const expected = last.position + (last.playing ? nowUs - last.at : 0);
            drift = Math.abs(a.position - expected) > 2_000_000;
        }
        if (last && last.key === key && !drift)
            return;
        this._last = {key, position: a?.position ?? 0, at: nowUs, playing: a?.playing ?? false};
        this._send({type: 'media_state', ...st});
    }

    destroy() {
        this.setWatching(false);
    }
}
