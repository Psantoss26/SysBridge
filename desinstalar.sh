#!/usr/bin/env bash
# Quita Enlace. Conserva la identidad del PC y los móviles emparejados salvo con --purgar.
set -euo pipefail

[[ $EUID -eq 0 ]] || exec sudo "$0" "$@"

PURGAR=0
[[ "${1:-}" == "--purgar" ]] && PURGAR=1
USUARIO="${SUDO_USER:-}"
EXT_UUID=enlace@psantoss26
PAM_FILE=/etc/pam.d/gdm-password

if grep -qF /usr/lib/enlace/enlace-pam-auth "$PAM_FILE" 2>/dev/null; then
    sed -i '\|/usr/lib/enlace/enlace-pam-auth|d' "$PAM_FILE"
    echo "quitado de $PAM_FILE"
fi

systemctl disable --now enlaced 2>/dev/null || true
rm -f /etc/systemd/system/enlaced.service
systemctl daemon-reload
rm -f /etc/avahi/services/enlace.service
rm -rf /usr/lib/enlace /usr/share/doc/enlace /usr/bin/enlace
if command -v ufw >/dev/null; then
    ufw delete allow 52525/tcp >/dev/null 2>&1 || true
fi

if [[ -n "$USUARIO" && "$USUARIO" != root ]]; then
    UID_U=$(id -u "$USUARIO")
    sudo -u "$USUARIO" DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$UID_U/bus" \
        gnome-extensions disable "$EXT_UUID" 2>/dev/null || true
    rm -rf "$(getent passwd "$USUARIO" | cut -d: -f6)/.local/share/gnome-shell/extensions/$EXT_UUID"
fi

if ((PURGAR)); then
    rm -rf /var/lib/enlace /etc/enlace
    userdel enlace 2>/dev/null || true
    echo "borrados la identidad del PC, los emparejados y el usuario «enlace»"
else
    echo "se conservan /var/lib/enlace y /etc/enlace (borra con --purgar)"
fi
echo "Enlace desinstalado"
