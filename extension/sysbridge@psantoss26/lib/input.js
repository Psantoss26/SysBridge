// El móvil como ratón y teclado: dispositivos virtuales de Clutter (sin portal ni diálogo, en Wayland).
// Lleva la cuenta de lo pulsado para soltarlo todo si se corta la conexión.
import Clutter from 'gi://Clutter';
import GLib from 'gi://GLib';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';

const BUTTONS = {left: Clutter.BUTTON_PRIMARY, middle: Clutter.BUTTON_MIDDLE, right: Clutter.BUTTON_SECONDARY};
const MODS = {ctrl: Clutter.KEY_Control_L, alt: Clutter.KEY_Alt_L, shift: Clutter.KEY_Shift_L, super: Clutter.KEY_Super_L};

function now() {
    return GLib.get_monotonic_time();
}

export function keyvalFor(key) {
    if ([...key].length === 1)
        return Clutter.unicode_to_keysym(key.codePointAt(0));
    const kv = Clutter[`KEY_${key}`];
    return typeof kv === 'number' ? kv : 0;
}

export class VirtualInput {
    constructor() {
        const seat = Clutter.get_default_backend().get_default_seat();
        this._pointer = seat.create_virtual_device(Clutter.InputDeviceType.POINTER_DEVICE);
        this._keyboard = seat.create_virtual_device(Clutter.InputDeviceType.KEYBOARD_DEVICE);
        this._buttons = new Set();
        this._keys = new Set();
    }

    destroy() {
        this.release();
        this._pointer = null;
        this._keyboard = null;
    }

    handle(msg) {
        if (Main.sessionMode.isLocked) // nunca sobre la pantalla de bloqueo
            return;
        switch (msg.kind) {
        case 'move':
            this._pointer.notify_relative_motion(now(), msg.dx, msg.dy);
            break;
        case 'button': {
            const b = BUTTONS[msg.button];
            if (!b)
                break;
            if (msg.state !== 'up')
                this._button(b, true);
            if (msg.state !== 'down')
                this._button(b, false);
            break;
        }
        case 'scroll':
            this._pointer.notify_scroll_continuous(now(), msg.dx, msg.dy,
                Clutter.ScrollSource.FINGER, Clutter.ScrollFinishFlags.NONE);
            break;
        case 'key':
            this._combo(msg.key, msg.mods ?? []);
            break;
        case 'text':
            for (const ch of msg.text) {
                const kv = ch === '\n' ? Clutter.KEY_Return : Clutter.unicode_to_keysym(ch.codePointAt(0));
                this._tap(kv);
            }
            break;
        case 'release':
            this.release();
            break;
        }
    }

    _button(button, down) {
        this._pointer.notify_button(now(), button, down ? Clutter.ButtonState.PRESSED : Clutter.ButtonState.RELEASED);
        if (down)
            this._buttons.add(button);
        else
            this._buttons.delete(button);
    }

    _keyState(kv, down) {
        this._keyboard.notify_keyval(now(), kv, down ? Clutter.KeyState.PRESSED : Clutter.KeyState.RELEASED);
        if (down)
            this._keys.add(kv);
        else
            this._keys.delete(kv);
    }

    _tap(kv) {
        if (!kv)
            return;
        this._keyState(kv, true);
        this._keyState(kv, false);
    }

    _combo(key, mods) {
        const kv = keyvalFor(key);
        if (!kv)
            return;
        const held = mods.map(m => MODS[m]).filter(Boolean);
        for (const m of held)
            this._keyState(m, true);
        this._tap(kv);
        for (const m of held.reverse())
            this._keyState(m, false);
    }

    // Suelta todo lo que siga pulsado (el móvil se fue, o perdió el permiso).
    release() {
        if (!this._pointer)
            return;
        for (const b of [...this._buttons])
            this._button(b, false);
        for (const kv of [...this._keys])
            this._keyState(kv, false);
    }
}
