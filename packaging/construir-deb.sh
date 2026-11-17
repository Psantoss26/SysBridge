#!/usr/bin/env bash
# Construye dist/sysbridge_<versión>_all.deb: servicio, CLI, panel y extensión de GNOME (para todos los
# usuarios). Sin sudo: los dueños de los archivos los pone dpkg-deb (--root-owner-group).
set -euo pipefail
umask 022
SRC="$(cd "$(dirname "$0")/.." && pwd)"
VERSION=$(python3 -c "import sys; sys.path.insert(0, '$SRC/daemon'); import sysbridge; print(sysbridge.__version__)")
OUT="$SRC/dist"
R=$(mktemp -d); trap 'rm -rf "$R"' EXIT
EXT=sysbridge@psantoss26
inst() { install -D -m "$1" "$2" "$R$3"; }

for f in "$SRC"/daemon/sysbridge/*.py; do inst 0644 "$f" "/usr/lib/sysbridge/sysbridge/$(basename "$f")"; done
inst 0755 "$SRC/daemon/sysbridged" /usr/lib/sysbridge/sysbridged
inst 0755 "$SRC/pam/sysbridge-pam-auth" /usr/lib/sysbridge/sysbridge-pam-auth
inst 0755 "$SRC/cli/sysbridge" /usr/bin/sysbridge
for f in "$SRC"/desktop/sysbridge_panel/*.py; do inst 0644 "$f" "/usr/lib/sysbridge/panel/sysbridge_panel/$(basename "$f")"; done
inst 0755 "$SRC/desktop/sysbridge-panel" /usr/bin/sysbridge-panel
inst 0644 "$SRC/desktop/io.github.psantoss26.SysBridge.desktop" /usr/share/applications/io.github.psantoss26.SysBridge.desktop
inst 0644 "$SRC/desktop/io.github.psantoss26.SysBridge.svg" /usr/share/icons/hicolor/scalable/apps/io.github.psantoss26.SysBridge.svg
inst 0644 "$SRC/system/sysbridged.service" /usr/lib/systemd/system/sysbridged.service
inst 0644 "$SRC/system/sysbridge.avahi.service" /usr/share/sysbridge/sysbridge.avahi.service
inst 0755 "$SRC/tools/nautilus-enviar-al-movil" /usr/share/sysbridge/nautilus-enviar-al-movil
inst 0644 "$SRC/README.md" /usr/share/doc/sysbridge/README.md
inst 0644 "$SRC/docs/protocolo.md" /usr/share/doc/sysbridge/protocolo.md
inst 0644 "$SRC/packaging/debian/copyright" /usr/share/doc/sysbridge/copyright
[ -f "$SRC/CHANGELOG.md" ] && gzip -9n < "$SRC/CHANGELOG.md" > "$R/usr/share/doc/sysbridge/changelog.gz"

E="$R/usr/share/gnome-shell/extensions/$EXT"
mkdir -p "$E"
(cd "$SRC/extension/$EXT" && find . -type f ! -name gschemas.compiled ! -name '*~' -print0 | while IFS= read -r -d '' f; do
    install -D -m 0644 "$f" "$E/$f"; done)
glib-compile-schemas "$E/schemas"

find "$R" -name __pycache__ -prune -exec rm -rf {} +
mkdir -p "$R/DEBIAN"
SIZE=$(du -sk --exclude=DEBIAN "$R" | cut -f1)
sed -e "s/@VERSION@/$VERSION/" -e "s/@SIZE@/$SIZE/" "$SRC/packaging/debian/control.in" > "$R/DEBIAN/control"
for s in postinst prerm postrm; do install -m 0755 "$SRC/packaging/debian/$s" "$R/DEBIAN/$s"; done
(cd "$R" && find usr -type f -print0 | sort -z | xargs -0 md5sum > DEBIAN/md5sums)

mkdir -p "$OUT"
dpkg-deb --root-owner-group -Zxz --build "$R" "$OUT/sysbridge_${VERSION}_all.deb" >/dev/null
echo "$OUT/sysbridge_${VERSION}_all.deb"
