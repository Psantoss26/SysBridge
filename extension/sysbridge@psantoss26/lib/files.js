// Archivos con el móvil por files.sock. El servicio no puede abrir los archivos del usuario, así que se
// le pasa el descriptor (SCM_RIGHTS): una conexión por archivo, primero el descriptor (con un byte \0,
// lo que hace Gio.UnixConnection.send_fd) y después la petición en una línea JSON. Cualquier EOF antes
// de la respuesta cancela la transferencia, así que la conexión no se cierra hasta tenerla.
// Solo GLib/Gio/GioUnix, sin módulos de Shell.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import GioUnix from 'gi://GioUnix';

import {RUNTIME_DIR} from './client.js';
import {moveToFreeName} from './names.js';

const FREE_MARGIN = 64 * 1024 * 1024; // lo que se deja libre en el disco al recibir
const TRANSFER_ID_RE = /^[A-Za-z0-9_-]{1,64}$/;

// Los mismos textos que `sysbridge enviar-archivo` (ERRORES_ARCHIVO en cli/sysbridge).
const SEND_ERRORS = {
    ambiguous: 'Hay varios móviles conectados: indica cuál con --movil',
    unsupported: 'La app del móvil es antigua y no sabe recibir archivos: actualízala',
    no_space: 'El móvil no tiene espacio',
    forbidden: 'Este móvil no tiene permiso para archivos (sysbridge permisos files=si)',
    not_connected: 'El móvil no está conectado',
    busy: 'El móvil está ocupado con otra transferencia',
    timeout: 'El móvil no respondió a tiempo',
    read_failed: 'No se pudo leer el archivo (¿ha cambiado mientras se enviaba?)',
    bad_args: 'No se puede enviar: tiene que ser un archivo normal de hasta 64 GiB',
    cancelled: 'Envío cancelado',
    bad_hash: 'El archivo llegó dañado al móvil: inténtalo de nuevo',
    incomplete: 'El archivo llegó incompleto al móvil: inténtalo de nuevo',
    write_failed: 'El móvil no pudo guardar el archivo',
    no_session: 'El móvil ya no espera el archivo',
    unknown_type: 'sysbridged no entiende la petición: ¿versiones distintas?',
};

export function sendErrorText(code) {
    return SEND_ERRORS[code] ?? `No se pudo enviar (${code})`;
}

const pending = new Set(); // Gio.Cancellable de cada transferencia en marcha

// Al desactivar la extensión: corta las transferencias (el EOF las cancela en el servicio).
export function cancelTransfers() {
    for (const c of pending)
        c.cancel();
    pending.clear();
}

// Dónde se guardan los archivos recibidos: la carpeta elegida en las preferencias (ruta absoluta) o,
// si no hay, la de descargas del usuario (XDG; hoy ~/Descargas). La crea si no existe.
export function downloadsDir(chosen = '') {
    const path = (chosen && GLib.path_is_absolute(chosen) ? chosen : '') ||
        GLib.get_user_special_dir(GLib.UserDirectory.DIRECTORY_DOWNLOAD) ||
        GLib.build_filenamev([GLib.get_home_dir(), 'Descargas']);
    const dir = Gio.File.new_for_path(path);
    try {
        dir.make_directory_with_parents(null);
    } catch (e) {
        if (!e.matches?.(Gio.IOErrorEnum, Gio.IOErrorEnum.EXISTS))
            throw e;
    }
    return dir;
}

// --- envoltorios de las llamadas asíncronas ------------------------------------

function promise(start) {
    return new Promise((resolve, reject) => {
        start((obj, res, finish) => {
            try {
                resolve(finish(obj, res));
            } catch (e) {
                reject(e);
            }
        });
    });
}

function connectFilesSock(cancellable) {
    const address = Gio.UnixSocketAddress.new(GLib.build_filenamev([RUNTIME_DIR, 'files.sock']));
    return promise(done => new Gio.SocketClient().connect_async(address, cancellable,
        (c, res) => done(c, res, (o, r) => o.connect_finish(r))));
}

function writeAll(stream, bytes, cancellable) {
    return promise(done => stream.write_all_async(bytes, GLib.PRIORITY_DEFAULT, cancellable,
        (s, res) => done(s, res, (o, r) => o.write_all_finish(r))));
}

function readLine(input, cancellable) {
    return promise(done => input.read_line_async(GLib.PRIORITY_DEFAULT, cancellable,
        (s, res) => done(s, res, (o, r) => o.read_line_finish_utf8(r)[0])));
}

function freeSpace(dir, cancellable) {
    return promise(done => dir.query_filesystem_info_async('filesystem::free', GLib.PRIORITY_DEFAULT,
        cancellable, (d, res) => done(d, res, (o, r) => o.query_filesystem_info_finish(r))))
        .then(info => info.has_attribute('filesystem::free')
            ? info.get_attribute_uint64('filesystem::free') : null);
}

function fileType(file, cancellable) {
    return promise(done => file.query_info_async('standard::type', Gio.FileQueryInfoFlags.NONE,
        GLib.PRIORITY_DEFAULT, cancellable, (f, res) => done(f, res, (o, r) => o.query_info_finish(r))))
        .then(info => info.get_file_type());
}

function openRead(file, cancellable) {
    return promise(done => file.read_async(GLib.PRIORITY_DEFAULT, cancellable,
        (f, res) => done(f, res, (o, r) => o.read_finish(r))));
}

// --- petición por files.sock ---------------------------------------------------

// Conecta, pasa el descriptor de `stream` y manda `msg`. `stream` se cierra en cuanto el servicio
// tiene su copia del descriptor (o si algo falla antes). Devuelve la conexión, que sigue abierta.
async function openRequest(stream, msg, cancellable) {
    let conn = null;
    try {
        conn = await connectFilesSock(cancellable);
        if (!(conn instanceof Gio.UnixConnection))
            throw new Error('files.sock no es un socket Unix');
        conn.send_fd(GioUnix.FileDescriptorBased.prototype.get_fd.call(stream), cancellable);
    } catch (e) {
        closeQuietly(conn);
        throw e;
    } finally {
        closeQuietly(stream);
    }
    try {
        await writeAll(conn.get_output_stream(), new TextEncoder().encode(`${JSON.stringify(msg)}\n`), cancellable);
    } catch (e) {
        closeQuietly(conn);
        throw e;
    }
    return conn;
}

// Lee líneas JSON hasta una que cumpla `isLast`; null si el servicio cierra antes. Con `cancellable`
// se deja de leer al cancelar; sin él se lee hasta que el servicio conteste o cierre.
async function readUntil(conn, cancellable, isLast) {
    const input = new Gio.DataInputStream({base_stream: conn.get_input_stream(), close_base_stream: false});
    for (;;) {
        const line = await readLine(input, cancellable);
        if (line === null)
            return null;
        const msg = JSON.parse(line);
        if (isLast(msg))
            return msg;
    }
}

function closeQuietly(obj) {
    try {
        obj?.close(null);
    } catch (e) {
        // ya cerrado
    }
}

function deleteQuietly(file) {
    try {
        file.delete(null);
    } catch (e) {
        if (!e.matches?.(Gio.IOErrorEnum, Gio.IOErrorEnum.NOT_FOUND))
            logError(e, 'SysBridge: no se pudo borrar el .part');
    }
}

// --- móvil → PC ----------------------------------------------------------------

// Tras `file_incoming`: crea Descargas/.sysbridge-<id>.part, pasa su descriptor al servicio y espera
// `file_done`. Si salió bien, lo mueve al nombre final libre y devuelve {ok: true, file}; si no, borra
// el .part y devuelve {ok: false, error}. Si llegó entero pero no se pudo renombrar, el .part se queda
// y devuelve {ok: false, error: 'save_failed', part}. Sin espacio (o sin poder crear el archivo)
// contesta `file_reject` por `client` (agent.sock) en vez de pasar el descriptor.
//
// Cancelar (cancelTransfers) mientras se espera `file_done` no deja de leer: cierra el lado de
// escritura de la conexión, el servicio ve el EOF y decide. Si ya había acabado manda `file_done` ok y
// el archivo se guarda; si no, cancela y cierra, y el .part se borra.
export async function receiveFile(msg, client, chosenDir = '') {
    const tid = msg.transfer_id;
    if (typeof tid !== 'string' || !TRANSFER_ID_RE.test(tid))
        return {ok: false, error: 'bad_args'};
    const reject = error => {
        client?.send({type: 'file_reject', transfer_id: tid, error});
        return {ok: false, error};
    };

    const cancellable = new Gio.Cancellable();
    pending.add(cancellable);
    let part = null;
    let conn = null;
    let done = null;
    try {
        let dir, stream;
        try {
            dir = downloadsDir(chosenDir);
            const size = Number.isSafeInteger(msg.size) && msg.size > 0 ? msg.size : 0;
            let free = null;
            try {
                free = await freeSpace(dir, cancellable);
            } catch (e) {
                if (cancellable.is_cancelled())
                    throw e;
                // sin saberlo, se intenta
            }
            if (free !== null && free < size + FREE_MARGIN)
                return reject('no_space');
            part = dir.get_child(`.sysbridge-${tid}.part`);
            stream = part.create(Gio.FileCreateFlags.PRIVATE, null);
        } catch (e) {
            part = null; // si existía, no es nuestro
            if (!cancellable.is_cancelled())
                logError(e, 'SysBridge: no se puede crear el archivo para recibir');
            return reject(cancellable.is_cancelled() ? 'cancelled' : 'write_failed');
        }

        let cancelId = 0;
        try {
            conn = await openRequest(stream, {type: 'receive_file', transfer_id: tid}, cancellable);
            const shutdownWrite = () => {
                try {
                    conn.get_socket().shutdown(false, true);
                } catch (e) {
                    // ya cerrada
                }
            };
            // g_cancellable_connect: si ya estaba cancelado, llama a shutdownWrite en el acto.
            cancelId = cancellable.connect(shutdownWrite);
            done = await readUntil(conn, null,
                m => (m.type === 'file_done' && m.transfer_id === tid) || m.type === 'error');
        } catch (e) {
            if (!cancellable.is_cancelled())
                logError(e, 'SysBridge: se perdió la conexión con files.sock');
        } finally {
            if (cancelId)
                cancellable.disconnect(cancelId);
        }
        if (done?.type !== 'file_done') {
            // Si el servicio aún espera el descriptor, que no espere en balde.
            return reject(cancellable.is_cancelled() ? 'cancelled' : 'write_failed');
        }
        if (!done.ok)
            return {ok: false, error: done.error ?? 'cancelled'};

        const received = part;
        part = null; // llegó entero: pase lo que pase, no se borra
        try {
            return {ok: true, file: moveToFreeName(received, dir, msg.name)};
        } catch (e) {
            logError(e, 'SysBridge: no se pudo dar nombre al archivo recibido');
            return {ok: false, error: 'save_failed', part: received};
        }
    } finally {
        pending.delete(cancellable);
        closeQuietly(conn);
        if (part)
            deleteQuietly(part);
    }
}

// --- PC → móvil ----------------------------------------------------------------

// Manda un archivo al móvil (sin deviceId, al único conectado). Devuelve {ok: true} o
// {ok: false, error, message} con el texto para el usuario.
export async function sendFile(path, deviceId) {
    const file = Gio.File.new_for_path(path);
    const name = file.get_basename() || path;
    const fail = (error, message = sendErrorText(error)) => ({ok: false, error, message});

    const cancellable = new Gio.Cancellable();
    pending.add(cancellable);
    let conn = null;
    try {
        let stream;
        try {
            // Antes de abrirlo: abrir una tubería se quedaría esperando.
            if (await fileType(file, cancellable) !== Gio.FileType.REGULAR)
                return fail('not_regular', 'No es un archivo normal (no se envían carpetas, tuberías ni dispositivos)');
            stream = await openRead(file, cancellable);
        } catch (e) {
            if (cancellable.is_cancelled())
                return fail('cancelled');
            return fail('open_failed', e.message || 'No se puede abrir');
        }

        const msg = {type: 'send_file', name};
        if (deviceId)
            msg.device_id = deviceId;
        try {
            conn = await openRequest(stream, msg, cancellable);
        } catch (e) {
            if (cancellable.is_cancelled())
                return fail('cancelled');
            return fail('no_service', 'No se puede hablar con sysbridged: ¿está activo?');
        }

        let result;
        try {
            result = await readUntil(conn, cancellable, m => m.type === 'send_file_result' || m.type === 'error');
        } catch (e) {
            if (cancellable.is_cancelled())
                return fail('cancelled');
            return fail('connection_lost', 'Se perdió la conexión con sysbridged: inténtalo de nuevo');
        }
        if (result === null)
            return fail('closed', 'sysbridged cerró la conexión');
        if (result.ok === true)
            return {ok: true};
        return fail(result.error ?? result.code);
    } finally {
        pending.delete(cancellable);
        closeQuietly(conn);
    }
}
