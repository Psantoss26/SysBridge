// El móvil en Ajustes rápidos: un botón con su estado y menú de acciones, y un icono en la barra
// (con la batería) solo mientras hay un móvil conectado.
import GObject from 'gi://GObject';
import St from 'gi://St';
import Clutter from 'gi://Clutter';

import * as PopupMenu from 'resource:///org/gnome/shell/ui/popupMenu.js';
import * as QuickSettings from 'resource:///org/gnome/shell/ui/quickSettings.js';

import {PHONE_ICON, batteryText, deviceSummary} from './util.js';

function connectedOf(devices) {
    return devices.filter(d => d.connected);
}

const PhoneToggle = GObject.registerClass(
class PhoneToggle extends QuickSettings.QuickMenuToggle {
    _init(ext) {
        super._init({title: 'SysBridge', gicon: PHONE_ICON, toggleMode: false});
        this._ext = ext;
        this._builtFor = null;
        // No hay nada que encender o apagar: pulsar el botón abre el menú.
        this.connect('clicked', () => this.menu.open());
        // Con el menú abierto no se reconstruye (cerraría el submenú que se está usando).
        this.menu.connect('open-state-changed', (m, open) => {
            if (open)
                this._rebuildIfChanged();
        });
    }

    update() {
        const {serviceUp} = this._ext;
        const devices = this._ext.status?.devices ?? [];
        const online = connectedOf(devices);

        let title = 'SysBridge';
        if (online.length === 1)
            title = online[0].name ?? 'Móvil';
        else if (devices.length === 1)
            title = devices[0].name ?? 'Móvil';
        else if (devices.length > 1)
            title = 'Móviles';

        let subtitle;
        if (!serviceUp)
            subtitle = 'Servicio detenido';
        else if (devices.length === 0)
            subtitle = 'Ningún móvil emparejado';
        else if (online.length === 0)
            subtitle = 'Desconectado';
        else if (online.length === 1)
            subtitle = batteryText(online[0].phone) || 'Conectado';
        else
            subtitle = `${online.length} conectados`;

        this.title = title;
        this.subtitle = subtitle;
        this.checked = online.length > 0;
        this.menu.setHeader(PHONE_ICON, title, subtitle);
        if (!this.menu.isOpen)
            this._rebuildIfChanged();
    }

    _rebuildIfChanged() {
        const {serviceUp} = this._ext;
        const devices = this._ext.status?.devices ?? [];
        const key = JSON.stringify([serviceUp, devices, this._ext.panelAvailable()]);
        if (this._builtFor === key)
            return;
        this._builtFor = key;
        this._rebuild(serviceUp, devices);
    }

    _note(menu, text) {
        const item = new PopupMenu.PopupMenuItem(text, {reactive: false});
        item.label.add_style_class_name('sysbridge-dim');
        item.label.clutter_text.line_wrap = true;
        menu.addMenuItem(item);
    }

    _rebuild(serviceUp, devices) {
        this.menu.removeAll();
        if (!serviceUp) {
            this._note(this.menu, 'El servicio sysbridged no está activo. Arráncalo con\nsudo systemctl start sysbridged');
        } else if (devices.length === 0) {
            this._note(this.menu, 'Empareja un móvil para verlo aquí.');
        } else if (devices.length === 1) {
            this._deviceItems(this.menu, devices[0]);
        } else {
            for (const d of devices) {
                const sub = new PopupMenu.PopupSubMenuMenuItem(`${d.name ?? 'Móvil'} · ${deviceSummary(d)}`, true);
                sub.icon.gicon = PHONE_ICON;
                if (!d.connected)
                    sub.add_style_class_name('sysbridge-offline');
                this._deviceItems(sub.menu, d);
                this.menu.addMenuItem(sub);
            }
        }

        this.menu.addMenuItem(new PopupMenu.PopupSeparatorMenuItem());
        if (serviceUp)
            this.menu.addAction('Emparejar un móvil…', () => this._ext.openPairDialog());
        this.menu.addAction('Ajustes de SysBridge', () => this._ext.openPreferences());
    }

    _deviceItems(menu, d) {
        if (!d.connected) {
            this._note(menu, deviceSummary(d));
            return;
        }
        const caps = d.capabilities ?? [];
        if (this._ext.panelAvailable()) {
            if (caps.includes('screen'))
                menu.addAction('Ver la pantalla del móvil', () => this._ext.openPanel(true));
            menu.addAction('Abrir el panel del móvil', () => this._ext.openPanel());
        }
        menu.addAction('Hacer sonar el móvil', () => this._ext.client.send({type: 'ring', device_id: d.id}));
        if (caps.includes('share'))
            menu.addAction('Enviar el portapapeles', () => this._ext.shareClipboard(d.id));
        if (caps.includes('files'))
            menu.addAction('Enviar archivos…', () => this._ext.chooseFiles(d.id));
    }
});

export const SysBridgeIndicator = GObject.registerClass(
class SysBridgeIndicator extends QuickSettings.SystemIndicator {
    _init(ext) {
        super._init();
        this._ext = ext;
        this._icon = this._addIndicator();
        this._icon.gicon = PHONE_ICON;
        this._label = new St.Label({y_align: Clutter.ActorAlign.CENTER, style_class: 'sysbridge-battery'});
        this.add_child(this._label);
        this._toggle = new PhoneToggle(ext);
        this.quickSettingsItems.push(this._toggle);
        this.update();
    }

    update() {
        const devices = this._ext.status?.devices ?? [];
        const online = connectedOf(devices);
        // El icono de la barra solo dice algo cuando hay un móvil conectado.
        const first = online[0];
        const battery = first?.phone?.battery;
        this._label.text = typeof battery === 'number' && this._ext.settings.get_boolean('show-battery')
            ? `${battery} %` : '';
        this._label.visible = this._label.text !== '';
        this._icon.visible = online.length > 0;
        this._toggle.update();
    }

    destroy() {
        this.quickSettingsItems.forEach(item => item.destroy());
        this.quickSettingsItems = [];
        super.destroy();
    }
});
