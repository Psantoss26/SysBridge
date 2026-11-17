// Diálogo con el código QR para emparejar un móvil.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import GObject from 'gi://GObject';
import St from 'gi://St';
import Clutter from 'gi://Clutter';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as ModalDialog from 'resource:///org/gnome/shell/ui/modalDialog.js';

import {PHONE_ICON} from './util.js';

const QR_SIZE = 260;

export const PairDialog = GObject.registerClass(
class PairDialog extends ModalDialog.ModalDialog {
    _init(client) {
        super._init({styleClass: 'sysbridge-pair-dialog', destroyOnClose: true});
        this._client = client;
        this._expires = 0;
        this._uri = '';

        const box = new St.BoxLayout({orientation: Clutter.Orientation.VERTICAL, style_class: 'sysbridge-pair-box'});
        box.add_child(new St.Label({text: 'Emparejar un móvil', style_class: 'sysbridge-pair-title',
            x_align: Clutter.ActorAlign.CENTER}));
        box.add_child(new St.Label({
            text: 'Abre la app SysBridge en el móvil y escanea el código.\nEl móvil y el PC tienen que estar en la misma red o en Tailscale.',
            style_class: 'sysbridge-pair-help', x_align: Clutter.ActorAlign.CENTER,
        }));
        this._qr = new St.Icon({icon_size: QR_SIZE, style_class: 'sysbridge-qr', x_align: Clutter.ActorAlign.CENTER});
        box.add_child(this._qr);
        this._status = new St.Label({text: 'Generando código…', style_class: 'sysbridge-pair-status',
            x_align: Clutter.ActorAlign.CENTER});
        box.add_child(this._status);
        this.contentLayout.add_child(box);

        this.setButtons([
            {label: 'Copiar enlace', action: () => this._copy()},
            {label: 'Cancelar', action: () => this.close(), key: Clutter.KEY_Escape, default: true},
        ]);

        this._tick = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, 1, () => {
            this._updateStatus();
            return GLib.SOURCE_CONTINUE;
        });
        this.connect('destroy', () => {
            GLib.source_remove(this._tick);
            if (!this._done)
                this._client.send({type: 'pair_cancel'});
        });
        this._client.send({type: 'pair_start'});
    }

    showPairing(msg) {
        this._uri = msg.uri;
        this._expires = msg.expires_at;
        if (msg.qr_png) {
            const png = GLib.base64_decode(msg.qr_png);
            this._qr.gicon = Gio.BytesIcon.new(new GLib.Bytes(png));
        } else {
            this._qr.gicon = PHONE_ICON;
            this._qr.icon_size = 96;
        }
        this._updateStatus();
    }

    paired(device) {
        this._done = true;
        Main.notify('SysBridge', `${device?.name ?? 'Móvil'} emparejado`);
        this.close();
    }

    _updateStatus() {
        if (!this._expires)
            return;
        const left = Math.round(this._expires - Date.now() / 1000);
        if (left <= 0) {
            this._expires = 0;
            this._status.text = 'El código ha caducado; generando otro…';
            this._client.send({type: 'pair_start'});
            return;
        }
        const qrless = this._qr.icon_size !== QR_SIZE ? ' (instala qrencode para ver el QR; usa «Copiar enlace»)' : '';
        this._status.text = `Caduca en ${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}${qrless}`;
    }

    _copy() {
        if (!this._uri)
            return;
        St.Clipboard.get_default().set_text(St.ClipboardType.CLIPBOARD, this._uri);
        this._status.text = 'Enlace copiado al portapapeles';
    }
});
