// Nombres de los archivos recibidos: «foto.jpg», y si ya existe «foto (1).jpg», «foto (2).jpg»…
// Solo GLib/Gio, sin módulos de Shell, para poder probarlo con gjs (tests/names.test.js).
import Gio from 'gi://Gio';

const MAX_TRIES = 10000;

// «foto.jpg» → ['foto', '.jpg']; «x.tar.gz» → ['x.tar', '.gz']; sin punto o con el punto delante
// («LEEME», «.bashrc») no hay extensión.
export function splitExt(name) {
    const dot = name.lastIndexOf('.');
    if (dot <= 0)
        return [name, ''];
    return [name.slice(0, dot), name.slice(dot)];
}

// n = 0 → el nombre tal cual; si no, «raíz (n).ext».
export function candidateName(name, n) {
    if (n === 0)
        return name;
    const [stem, ext] = splitExt(name);
    return `${stem} (${n})${ext}`;
}

// Mueve `part` a `dir/name` o al primer «name (n)» libre, sin pisar nunca otro archivo, y devuelve
// el archivo final. El nombre se reserva creando el destino vacío (O_EXCL: falla si ya existe, aunque
// otro programa lo cree a la vez), y después `part` sustituye a ese marcador, que es nuestro. El
// archivo final se queda con los permisos del marcador, los de un archivo nuevo (0666 menos la umask),
// y no con los de `part`, que puede ser privado mientras se escribe. Si algo falla, `part` sigue donde
// estaba. El servicio ya limpia el nombre; esto solo evita salirse de `dir`.
export function moveToFreeName(part, dir, name) {
    if (!name || name.includes('/') || name === '.' || name === '..')
        name = 'archivo';
    for (let n = 0; n < MAX_TRIES; n++) {
        const target = dir.get_child(candidateName(name, n));
        try {
            target.create(Gio.FileCreateFlags.NONE, null).close(null);
        } catch (e) {
            if (e.matches?.(Gio.IOErrorEnum, Gio.IOErrorEnum.EXISTS))
                continue;
            throw e;
        }
        try {
            copyMode(target, part);
            part.move(target, Gio.FileCopyFlags.OVERWRITE | Gio.FileCopyFlags.NOFOLLOW_SYMLINKS, null, null);
            return target;
        } catch (e) {
            try {
                target.delete(null);
            } catch (e2) {
                // ya no está
            }
            throw e;
        }
    }
    throw new Error(`No hay un nombre libre para ${name}`);
}

function copyMode(from, to) {
    let mode = 0o644;
    try {
        mode = from.query_info('unix::mode', Gio.FileQueryInfoFlags.NOFOLLOW_SYMLINKS, null)
            .get_attribute_uint32('unix::mode') & 0o777;
    } catch (e) {
        // sin saberlo, 0644
    }
    to.set_attribute_uint32('unix::mode', mode, Gio.FileQueryInfoFlags.NOFOLLOW_SYMLINKS, null);
}
