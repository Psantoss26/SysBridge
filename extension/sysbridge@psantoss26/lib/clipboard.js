// Portapapeles automático del PC al móvil: cuando cambia el portapapeles de GNOME, se manda el texto
// (si está activado en preferencias). No manda lo que los gestores de contraseñas marcan como secreto,
// ni devuelve al móvil lo que acaba de llegar de él.
import GLib from 'gi://GLib';
import Meta from 'gi://Meta';
import St from 'gi://St';

const SECRET_HINT = 'x-kde-passwordManagerHint';
const MAX_TEXT = 100_000;
const DELAY_MS = 300; // las apps cambian el portapapeles varias veces seguidas al copiar

export class ClipboardSync {
    constructor(settings, send) {
        this._settings = settings;
        this._send = send;
        this._fromPhone = null;
        this._lastSent = null;
        this._timer = 0;
        this._selection = global.display.get_selection();
        this._id = this._selection.connect('owner-changed', (sel, type) => {
            if (type === Meta.SelectionType.SELECTION_CLIPBOARD)
                this._queue();
        });
    }

    // Lo que acaba de copiar el móvil en el PC: no se le devuelve.
    noteFromPhone(text) {
        this._fromPhone = text;
    }

    _queue() {
        if (!this._settings.get_boolean('clipboard-sync'))
            return;
        if (this._timer)
            GLib.source_remove(this._timer);
        this._timer = GLib.timeout_add(GLib.PRIORITY_DEFAULT, DELAY_MS, () => {
            this._timer = 0;
            this._read();
            return GLib.SOURCE_REMOVE;
        });
    }

    _read() {
        const clip = St.Clipboard.get_default();
        const types = clip.get_mimetypes(St.ClipboardType.CLIPBOARD) ?? [];
        if (types.includes(SECRET_HINT))
            return;
        clip.get_text(St.ClipboardType.CLIPBOARD, (c, text) => {
            if (!text || text.length > MAX_TEXT || text === this._fromPhone || text === this._lastSent)
                return;
            this._lastSent = text;
            this._send({type: 'clipboard', text});
        });
    }

    destroy() {
        this._selection.disconnect(this._id);
        if (this._timer)
            GLib.source_remove(this._timer);
        this._timer = 0;
    }
}
