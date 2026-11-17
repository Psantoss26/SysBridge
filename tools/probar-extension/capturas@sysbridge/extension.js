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
        log('SBTEST done');
    }
}
