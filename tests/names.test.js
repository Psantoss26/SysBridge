// Prueba de lib/names.js sin GNOME Shell: gjs -m tests/names.test.js
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import System from 'system';

import {candidateName, moveToFreeName, splitExt} from '../extension/sysbridge@psantoss26/lib/names.js';

function igual(obtenido, esperado, que) {
    if (JSON.stringify(obtenido) !== JSON.stringify(esperado))
        throw new Error(`${que}: se esperaba ${JSON.stringify(esperado)} y salió ${JSON.stringify(obtenido)}`);
}

function escribir(file, texto) {
    file.replace_contents(new TextEncoder().encode(texto), null, false, Gio.FileCreateFlags.NONE, null);
}

// Un .part como el de la extensión: privado (0600) mientras se escribe.
function parteNueva(file, texto) {
    const stream = file.create(Gio.FileCreateFlags.PRIVATE, null);
    stream.write_all(new TextEncoder().encode(texto), null);
    stream.close(null);
}

function modo(file) {
    return file.query_info('unix::mode', Gio.FileQueryInfoFlags.NOFOLLOW_SYMLINKS, null)
        .get_attribute_uint32('unix::mode') & 0o777;
}

function nombresEn(dir) {
    const nombres = [];
    const it = dir.enumerate_children('standard::name', Gio.FileQueryInfoFlags.NONE, null);
    let info;
    while ((info = it.next_file(null)) !== null)
        nombres.push(info.get_name());
    it.close(null);
    return nombres.sort();
}

function leer(file) {
    const [, bytes] = file.load_contents(null);
    return new TextDecoder().decode(bytes);
}

function borrarTodo(dir) {
    const it = dir.enumerate_children('standard::name', Gio.FileQueryInfoFlags.NOFOLLOW_SYMLINKS, null);
    let info;
    while ((info = it.next_file(null)) !== null)
        dir.get_child(info.get_name()).delete(null);
    it.close(null);
    dir.delete(null);
}

try {
    igual(splitExt('foto.jpg'), ['foto', '.jpg'], 'splitExt foto.jpg');
    igual(splitExt('LEEME'), ['LEEME', ''], 'splitExt LEEME');
    igual(splitExt('.bashrc'), ['.bashrc', ''], 'splitExt .bashrc');
    igual(candidateName('foto.jpg', 0), 'foto.jpg', 'candidateName n = 0');
    igual(candidateName('foto.jpg', 2), 'foto (2).jpg', 'candidateName foto.jpg 2');
    igual(candidateName('LEEME', 1), 'LEEME (1)', 'candidateName LEEME 1');
    igual(candidateName('x.tar.gz', 1), 'x.tar (1).gz', 'candidateName x.tar.gz 1');

    const dir = Gio.File.new_for_path(GLib.dir_make_tmp('sysbridge-names-XXXXXX'));
    try {
        escribir(dir.get_child('foto.jpg'), 'viejo');
        const p1 = dir.get_child('.sysbridge-1.part');
        const p2 = dir.get_child('.sysbridge-2.part');
        parteNueva(p1, 'nuevo1');
        parteNueva(p2, 'nuevo2');

        const f1 = moveToFreeName(p1, dir, 'foto.jpg');
        const f2 = moveToFreeName(p2, dir, 'foto.jpg');
        igual(f1.get_basename(), 'foto (1).jpg', 'primer .part');
        igual(f2.get_basename(), 'foto (2).jpg', 'segundo .part');
        igual(leer(f1), 'nuevo1', 'contenido de foto (1).jpg');
        igual(leer(f2), 'nuevo2', 'contenido de foto (2).jpg');
        igual(leer(dir.get_child('foto.jpg')), 'viejo', 'foto.jpg no se pisa');
        igual(p1.query_exists(null) || p2.query_exists(null), false, 'no queda ningún .part');

        igual(nombresEn(dir), ['foto (1).jpg', 'foto (2).jpg', 'foto.jpg'], 'ni .part ni marcadores sueltos');

        // El recibido queda con el modo de un archivo nuevo (0666 menos la umask), no con el 0600 del .part.
        const nuevo = dir.get_child('nuevo-de-referencia');
        nuevo.create(Gio.FileCreateFlags.NONE, null).close(null);
        const esperado = modo(nuevo);
        nuevo.delete(null);
        igual(modo(f1).toString(8), esperado.toString(8), 'modo de foto (1).jpg');
        igual(modo(f2).toString(8), esperado.toString(8), 'modo de foto (2).jpg');

        // Con «doc.txt» y «doc (1).txt» ya ocupados, va a «doc (2).txt» sin tocar los otros.
        escribir(dir.get_child('doc.txt'), 'a');
        escribir(dir.get_child('doc (1).txt'), 'b');
        const p3 = dir.get_child('.sysbridge-3.part');
        parteNueva(p3, 'c');
        igual(moveToFreeName(p3, dir, 'doc.txt').get_basename(), 'doc (2).txt', 'doc.txt ocupado dos veces');
        igual([leer(dir.get_child('doc.txt')), leer(dir.get_child('doc (1).txt')), leer(dir.get_child('doc (2).txt'))],
            ['a', 'b', 'c'], 'contenidos de doc*.txt');

        // Un nombre que saldría de la carpeta, o vacío, pasa a «archivo».
        const raros = ['..', '/x', '', '.', 'a/b'];
        raros.forEach((raro, i) => {
            const p = dir.get_child(`.sysbridge-r${i}.part`);
            parteNueva(p, `raro${i}`);
            const f = moveToFreeName(p, dir, raro);
            igual(f.get_parent().equal(dir), true, `${JSON.stringify(raro)} se queda en la carpeta`);
            igual(f.get_basename(), candidateName('archivo', i), `${JSON.stringify(raro)} pasa a archivo`);
            igual(leer(f), `raro${i}`, `contenido de ${f.get_basename()}`);
        });
        igual(nombresEn(dir).filter(n => n.endsWith('.part')), [], 'ningún .part al final');
    } finally {
        borrarTodo(dir);
    }
    print('names.test.js: OK');
} catch (e) {
    printerr(`names.test.js: FALLO: ${e.message}`);
    System.exit(1);
}
