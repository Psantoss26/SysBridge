// Solo para pruebas: abre los menús de SysBridge y hace capturas.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import Shell from 'gi://Shell';
import St from 'gi://St';
import Clutter from 'gi://Clutter';
import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';

const OUT = GLib.getenv('SB_CAPTURAS');
const wait = ms => new Promise(r => GLib.timeout_add(GLib.PRIORITY_DEFAULT, ms, () => { r(); return GLib.SOURCE_REMOVE; }));

async function shot(name) {
    const file = Gio.File.new_for_path(`${OUT}/${name}.png`);
    const stream = file.replace(null, false, Gio.FileCreateFlags.NONE, null);
    await new Shell.Screenshot().screenshot(false, stream);
    stream.close(null);
    log(`SBTEST shot ${name}`);
}

function ourIndicator() {
    const qs = Main.panel.statusArea.quickSettings;
    return qs._indicators.get_children().find(c => c._toggle);
}

export default class Test extends Extension {
    enable() {
        this._run().catch(e => logError(e, 'SBTEST'));
    }
    disable() {}

    async _fase2(sb) {
        const [x0, y0] = global.get_pointer();
        log(`SBTEST puntero inicial ${x0},${y0}`);
        await wait(12000);
        const [x1, y1] = global.get_pointer();
        log(`SBTEST puntero tras el móvil ${x1},${y1}`);
        await wait(3000);
        await shot('8-apagar-aviso');
        sb?._power.cancel();
        await wait(1000);
        log(`SBTEST power pendiente tras cancelar=${sb?._power.pending}`);
        log('SBTEST done');
    }
    async _run() {
        // Nunca apagar de verdad: el Shell anidado usa el bus del sistema real.
        const sbEarly = Main.extensionManager.lookup('sysbridge@psantoss26')?.stateObj;
        if (sbEarly?._power)
            sbEarly._power.run = action => log(`SBTEST power ejecutaría ${action}`);
        if (GLib.getenv('SB_FASE5')) {
            // Nunca bloquear de verdad: el Shell anidado está enganchado a la sesión real de logind.
            Main.screenShield.lock = () => log('SBTEST bloquearía la sesión');
            const banners = new Gio.Settings({schema_id: 'org.gnome.desktop.notifications'});
            await wait(9000);
            log(`SBTEST avisos emergentes con el móvil en no molestar: ${banners.get_boolean('show-banners')}`);
            banners.set_boolean('show-banners', true);
            log('SBTEST avisos encendidos en el PC');
            const sb5 = Main.extensionManager.lookup('sysbridge@psantoss26')?.stateObj;
            for (let i = 0; i < 7; i++) {
                await wait(2000);
                const p = sb5?._proximity;
                log(`SBTEST prox wasOnline=${p?._wasOnline} wait=${p?._wait} countdown=${p?._countdown} devs=${JSON.stringify((sb5?.status?.devices ?? []).map(d => d.connected))} lock=${sb5?.settings.get_boolean('proximity-lock')}`);
            }
            await shot('14-proximidad');
            await wait(10000);
            log('SBTEST done');
            return;
        }
        if (GLib.getenv('SB_ARCHIVOS')) {
            await wait(6000);
            Main.overview.hide();
            const panel = `${GLib.getenv('SB_REPO')}/desktop/sysbridge-panel`;
            Gio.Subprocess.new([panel, '--archivos'], Gio.SubprocessFlags.NONE);
            await wait(5000);
            const findWin = title => global.display.list_all_windows().find(w =>
                w.get_gtk_application_id() === 'io.github.psantoss26.SysBridge' && (!title || w.get_title() === title));
            const seat = Clutter.get_default_backend().get_default_seat();
            const ptr = seat.create_virtual_device(Clutter.InputDeviceType.POINTER_DEVICE);
            const t = () => GLib.get_monotonic_time();
            const click = async (x, y) => {
                ptr.notify_absolute_motion(t(), x, y);
                await wait(150);
                ptr.notify_button(t(), Clutter.BUTTON_PRIMARY, Clutter.ButtonState.PRESSED);
                ptr.notify_button(t(), Clutter.BUTTON_PRIMARY, Clutter.ButtonState.RELEASED);
            };
            const r = findWin('SysBridge').get_frame_rect();
            log(`SBTEST ventanas ${global.display.list_all_windows().map(w => w.get_title()).join(' | ')}`);
            // Entra en Download (cuarta carpeta).
            await click(r.x + r.width / 2, r.y + 180 + 3 * 56);
            await wait(2500);
            await shot('11-carpetas');
            await click(r.x + r.width * 0.62, r.y + 72); // «Fotos»
            await wait(2500);
            await shot('12-fotos');
            Gio.Subprocess.new([panel, '--webcam'], Gio.SubprocessFlags.NONE);
            await wait(4000);
            const cam = findWin('Cámara del móvil');
            log(`SBTEST ventanas ${global.display.list_all_windows().map(w => w.get_title()).join(' | ')}`);
            const c = cam?.get_frame_rect();
            if (c)
                await click(c.x + c.width - 50, c.y + 24); // «Empezar»
            await wait(4000);
            await shot('13-webcam');
            log(`SBTEST webcam ventana=${!!cam}`);
            log('SBTEST done');
            return;
        }
        if (GLib.getenv('SB_MENSAJES')) {
            await wait(6000);
            Main.overview.hide();
            Gio.Subprocess.new([`${GLib.getenv('SB_REPO')}/desktop/sysbridge-panel`, '--mensajes'], Gio.SubprocessFlags.NONE);
            await wait(5000);
            await shot('9-mensajes');
            // Toca la primera conversación con un puntero virtual.
            const win = global.display.list_all_windows().find(w => w.get_gtk_application_id() === 'io.github.psantoss26.SysBridge');
            const r = win.get_frame_rect();
            const seat = Clutter.get_default_backend().get_default_seat();
            const ptr = seat.create_virtual_device(Clutter.InputDeviceType.POINTER_DEVICE);
            const t = () => GLib.get_monotonic_time();
            ptr.notify_absolute_motion(t(), r.x + r.width / 2, r.y + 175);
            await wait(200);
            ptr.notify_button(t(), Clutter.BUTTON_PRIMARY, Clutter.ButtonState.PRESSED);
            ptr.notify_button(t(), Clutter.BUTTON_PRIMARY, Clutter.ButtonState.RELEASED);
            await wait(2500);
            await shot('10-conversacion');
            log('SBTEST done');
            return;
        }
        if (GLib.getenv('SB_FASE3')) {
            await wait(8000);
            St.Clipboard.get_default().set_text(St.ClipboardType.CLIPBOARD, 'copiado en el PC');
            log('SBTEST portapapeles puesto');
            await wait(9000);
            log('SBTEST done');
            return;
        }
        if (GLib.getenv('SB_FASE2')) {
            await this._fase2(sbEarly);
            return;
        }
        await wait(6000);
        Main.overview.hide();
        await wait(1500);
        await shot('1-barra');
        const ind = ourIndicator();
        log(`SBTEST indicator ${!!ind} visible=${ind?.visible} label=${ind?._label?.text}`);
        Main.panel.statusArea.quickSettings.menu.open();
        await wait(1500);
        await shot('2-ajustes-rapidos');
        ind?._toggle.menu.open();
        await wait(1500);
        await shot('3-menu-movil');
        Main.panel.statusArea.quickSettings.menu.close();
        await wait(800);
        Main.extensionManager.openExtensionPrefs('sysbridge@psantoss26', '', {});
        await wait(5000);
        await shot('4-prefs');
        const app = Shell.AppSystem.get_default().lookup_app('io.github.psantoss26.SysBridge.desktop');
        log(`SBTEST panel app ${!!app}`);
        app?.activate();
        await wait(5000);
        await shot('5-panel');
        log(`SBTEST panel windows ${app?.get_windows().length}`);
        // La pantalla del móvil simulado (el clip de prueba en bucle), como la abre la extensión.
        const sb = Main.extensionManager.lookup('sysbridge@psantoss26')?.stateObj;
        sb?.openPanel(true);
        await wait(2500);
        await shot('6-pantalla-esperando');
        await wait(2500);
        await shot('7-pantalla');
        const win = global.display.list_all_windows().find(w => w.get_gtk_application_id() === 'io.github.psantoss26.SysBridge');
        const r = win?.get_frame_rect();
        log(`SBTEST panel rect ${r?.x},${r?.y} ${r?.width}x${r?.height} above=${win?.is_above()} sticky=${win?.is_on_all_workspaces()}`);
        sb?.openPanel();  // el atajo: plegar
        await wait(800);
        log(`SBTEST tras atajo minimizado=${win?.minimized}`);
        sb?.openPanel();  // y desplegar
        await wait(800);
        log(`SBTEST tras atajo otra vez minimizado=${win?.minimized}`);
        log('SBTEST done');
    }
}
