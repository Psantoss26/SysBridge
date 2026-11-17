#!/usr/bin/env bash
# Prueba la extensión, sus preferencias y el panel en un GNOME Shell anidado SIN pantalla, con un
# daemon de desarrollo y dos móviles simulados. Deja capturas en <dir>/capturas/*.png.
#
#   tools/probar-extension/probar.sh [dir]        (por defecto, un directorio temporal nuevo)
#   SB_TEMA=prefer-light tools/probar-extension/probar.sh   (tema claro)
#
# No toca la sesión real: datos, dconf y runtime del Shell anidado van a <dir> y a
# $XDG_RUNTIME_DIR/sbn-rt. Ojo: el Shell anidado se engancha a la sesión de logind real, así que
# nunca hay que mandarle la orden «lock» (ver README).
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../.." && pwd)
D=${1:-$(mktemp -d)}
mkdir -p "$D"/{data/gnome-shell/extensions,config,cache,state,capturas,dstate,sys/applications,sys/icons/hicolor/scalable/apps}
ln -sfn "$REPO/extension/sysbridge@psantoss26" "$D/data/gnome-shell/extensions/sysbridge@psantoss26"
ln -sfn "$REPO/tools/probar-extension/capturas@sysbridge" "$D/data/gnome-shell/extensions/capturas@sysbridge"
glib-compile-schemas "$REPO/extension/sysbridge@psantoss26/schemas"
sed "s|^Exec=sysbridge-panel|Exec=$REPO/desktop/sysbridge-panel|" "$REPO/desktop/io.github.psantoss26.SysBridge.desktop" \
    > "$D/sys/applications/io.github.psantoss26.SysBridge.desktop"
cp "$REPO/desktop/io.github.psantoss26.SysBridge.svg" "$D/sys/icons/hicolor/scalable/apps/"

# Rutas cortas: los sockets Unix no pueden pasar de 108 bytes.
export SYSBRIDGE_RUNTIME_DIR="$XDG_RUNTIME_DIR/sbn"
python3 "$REPO/tools/probar-extension/moviles.py" "$REPO" "$D" "$SYSBRIDGE_RUNTIME_DIR" > "$D/moviles.log" 2>&1 &
MOVILES=$!
trap 'kill $MOVILES 2>/dev/null || true' EXIT
for _ in $(seq 40); do grep -q listo "$D/moviles.log" 2>/dev/null && break; sleep 0.25; done

# Una macro de prueba (deja un archivo al ejecutarse).
mkdir -p "$D/config/sysbridge"
printf '[{"id":"prueba","name":"Prueba","icon":"","argv":["touch","%s/macro-ok"],"confirm":false}]\n' "$D" \
    > "$D/config/sysbridge/macros.json"
export XDG_DATA_HOME="$D/data" XDG_CONFIG_HOME="$D/config" XDG_CACHE_HOME="$D/cache" XDG_STATE_HOME="$D/state"
export XDG_DATA_DIRS="$D/sys:${XDG_DATA_DIRS:-/usr/local/share:/usr/share}" SB_CAPTURAS="$D/capturas" SB_REPO="$REPO"
# Runtime propio: ahí deja GNOME el aviso de «extensiones desactivadas tras un cuelgue». En el
# runtime real, un Shell anidado cortado antes de 60 s desactivaría tus extensiones al volver a entrar.
mkdir -p "$XDG_RUNTIME_DIR/sbn-rt" && chmod 700 "$XDG_RUNTIME_DIR/sbn-rt"
export XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR/sbn-rt"
# El bus se arranca después de cambiar XDG_*: así dconf-service escribe en $D/config y no en el tuyo.
timeout ${SB_TIEMPO:-75} dbus-run-session -- bash -c '
gsettings set org.gnome.shell disable-user-extensions false
gsettings set org.gnome.shell enabled-extensions "[\"sysbridge@psantoss26\", \"capturas@sysbridge\"]"
gsettings set org.gnome.shell welcome-dialog-last-shown-version "999"
gsettings set org.gnome.desktop.interface color-scheme "${SB_TEMA:-prefer-dark}"
gsettings --schemadir "$SB_REPO/extension/sysbridge@psantoss26/schemas" set org.gnome.shell.extensions.sysbridge clipboard-sync true
if [ -n "$SB_FASE5" ]; then
    for kv in "proximity-lock true" "proximity-delay 10" "sync-dnd true"; do
        gsettings --schemadir "$SB_REPO/extension/sysbridge@psantoss26/schemas" set org.gnome.shell.extensions.sysbridge $kv
    done
fi
exec gnome-shell --headless --virtual-monitor 1366x900 --no-x11 --wayland-display sbn-wl' > "$D/shell.log" 2>&1 || true
grep -E "SBTEST|JS ERROR" "$D/shell.log" || true
echo "capturas en $D/capturas"
