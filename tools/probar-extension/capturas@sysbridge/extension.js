// Solo para pruebas: abre los menús de SysBridge y hace capturas.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import Shell from 'gi://Shell';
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
    async _run() {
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
