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
// el archivo final. El servicio ya limpia el nombre; esto solo evita salirse de `dir`.
export function moveToFreeName(part, dir, name) {
    if (!name || name.includes('/') || name === '.' || name === '..')
        name = 'archivo';
    for (let n = 0; n < MAX_TRIES; n++) {
        const target = dir.get_child(candidateName(name, n));
        try {
            part.move(target, Gio.FileCopyFlags.NOFOLLOW_SYMLINKS, null, null);
            return target;
        } catch (e) {
            if (!e.matches?.(Gio.IOErrorEnum, Gio.IOErrorEnum.EXISTS))
                throw e;
        }
    }
    throw new Error(`No hay un nombre libre para ${name}`);
}
