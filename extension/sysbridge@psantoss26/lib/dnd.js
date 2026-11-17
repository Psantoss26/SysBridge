// «No molestar» a la vez en el PC y en el móvil (opcional). En GNOME, «No molestar» es apagar los
// avisos emergentes (org.gnome.desktop.notifications show-banners).
import Gio from 'gi://Gio';

export class DndSync {
    constructor(settings, send) {
        this._settings = settings;
        this._send = send;
        this._gnome = new Gio.Settings({schema_id: 'org.gnome.desktop.notifications'});
        this._phoneDnd = null;
        this._ours = false; // el último cambio de show-banners lo hicimos nosotros
        this._changedByUs = false; // para devolverlo como estaba al desactivar
        this._id = this._gnome.connect('changed::show-banners', () => this._pcChanged());
    }

    // Con cada `status`: si algún móvil conectado está en «No molestar», el PC también.
    update(devices) {
        if (!this._settings.get_boolean('sync-dnd'))
            return;
        const phoneDnd = devices.some(d => d.connected && d.phone?.dnd === true);
        if (phoneDnd === this._phoneDnd)
            return;
        this._phoneDnd = phoneDnd;
        if (this._gnome.get_boolean('show-banners') === !phoneDnd)
            return;
        this._ours = true;
        this._changedByUs = phoneDnd;
        this._gnome.set_boolean('show-banners', !phoneDnd);
    }

    _pcChanged() {
        if (this._ours) {
            this._ours = false;
            return;
        }
        if (this._settings.get_boolean('sync-dnd'))
            this._send({type: 'dnd', on: !this._gnome.get_boolean('show-banners')});
    }

    destroy() {
        this._gnome.disconnect(this._id);
        // Si lo apagamos por el móvil, se deja como estaba.
        if (this._changedByUs && !this._gnome.get_boolean('show-banners'))
            this._gnome.set_boolean('show-banners', true);
    }
}
