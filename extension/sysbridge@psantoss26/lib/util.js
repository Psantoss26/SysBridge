// Utilidades de la extensión que no dependen de la barra ni de los diálogos.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';

export const PHONE_ICON = new Gio.ThemedIcon({names: ['phone-symbolic', 'smartphone-symbolic']});
export const URL_RE = /^https?:\/\/\S+$/i;
// La app de escritorio (panel con la pantalla del móvil, mensajes, archivos…).
export const PANEL_APP_ID = 'io.github.psantoss26.SysBridge.desktop';

// Permisos que el móvil tiene en este PC (se pueden retirar por separado).
export const PERMISSIONS = [
    ['power', 'Bloquear y suspender', 'Bloquear la sesión o suspender el PC'],
    ['media', 'Multimedia y volumen', 'Reproducir, pausar, cambiar de pista y el volumen'],
    ['share', 'Enlaces, texto y avisos', 'Abrir enlaces, copiar texto y mostrar avisos'],
    ['find', 'Hacer sonar el PC', 'Buscar el PC con un sonido'],
    ['notifications', 'Mostrar sus notificaciones', 'Las notificaciones del móvil aparecen en GNOME'],
    ['files', 'Enviar y recibir archivos', 'Archivos en los dos sentidos'],
    ['pc_input', 'Ratón y teclado', 'Usar el móvil como touchpad y teclado de este PC'],
    ['power_off', 'Apagar y reiniciar', 'Apagar, reiniciar, hibernar o cerrar sesión (con 10 s para cancelar)'],
    ['processes', 'Cerrar procesos', 'Cerrar programas de la lista de procesos'],
    ['macros', 'Macros', 'Lanzar las macros definidas en la pestaña Macros'],
    ['sms', 'Mensajes (SMS)', 'Ver y mandar SMS del móvil desde el panel'],
    ['contacts', 'Contactos', 'Buscar en los contactos del móvil'],
    ['clipboard_sync', 'Portapapeles automático', 'Recibir lo que copias en el PC'],
    ['phone_files', 'Archivos del móvil', 'Ver, traer, renombrar y borrar archivos del móvil desde el panel'],
    ['gallery', 'Fotos del móvil', 'Ver las últimas fotos y vídeos del móvil'],
    ['camera', 'Cámara como webcam', 'Usar la cámara del móvil como webcam de este PC'],
];

export function batteryText(phone) {
    if (typeof phone?.battery !== 'number')
        return '';
    return `${phone.battery} %${phone.charging ? ' · cargando' : ''}`;
}

// Lo que se dice de un móvil en una línea: batería si está conectado, cuándo se vio si no.
export function deviceSummary(d) {
    if (!d.connected)
        return `Desconectado · visto ${ago(d.last_seen)}`;
    return batteryText(d.phone) || 'Conectado';
}

// Detalles del móvil conectado para las preferencias: almacenamiento, temperatura, cobertura, No molestar.
export function phoneDetails(phone) {
    const parts = [];
    if (typeof phone?.storage_free === 'number' && typeof phone?.storage_total === 'number' && phone.storage_total > 0)
        parts.push(`${(phone.storage_free / 1e9).toFixed(1)} GB libres de ${(phone.storage_total / 1e9).toFixed(0)} GB`);
    if (typeof phone?.battery_temp === 'number')
        parts.push(`batería a ${phone.battery_temp.toFixed(0)} °C`);
    if (typeof phone?.signal === 'number')
        parts.push(`cobertura ${phone.signal}/4`);
    if (phone?.dnd === true)
        parts.push('en No molestar');
    return parts.join(' · ');
}

export function ago(ts) {
    if (!ts)
        return 'nunca';
    const s = Math.max(0, Date.now() / 1000 - ts);
    if (s < 90)
        return 'hace un momento';
    if (s < 3600)
        return `hace ${Math.round(s / 60)} min`;
    if (s < 86400)
        return `hace ${Math.round(s / 3600)} h`;
    return `hace ${Math.round(s / 86400)} días`;
}

// Abre la carpeta con el archivo seleccionado (Archivos, o el gestor que implemente FileManager1);
// si no hay ninguno, al menos la carpeta.
export function showInFolder(file, launchContext) {
    Gio.DBus.session.call('org.freedesktop.FileManager1', '/org/freedesktop/FileManager1',
        'org.freedesktop.FileManager1', 'ShowItems', new GLib.Variant('(ass)', [[file.get_uri()], '']),
        null, Gio.DBusCallFlags.NONE, -1, null, (bus, res) => {
            try {
                bus.call_finish(res);
            } catch (e) {
                try {
                    Gio.AppInfo.launch_default_for_uri(file.get_parent().get_uri(), launchContext);
                } catch (e2) {
                    logError(e2, 'SysBridge: no se pudo abrir la carpeta');
                }
            }
        });
}
