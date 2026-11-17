#!/usr/bin/env bash
# Quita SysBridge. Conserva la identidad del PC y los móviles emparejados salvo con --purgar.
set -euo pipefail

[[ $EUID -eq 0 ]] || exec sudo "$0" "$@"

PURGAR=0
[[ "${1:-}" == "--purgar" ]] && PURGAR=1
USUARIO="${SUDO_USER:-}"
EXT_UUID=sysbridge@psantoss26
PAM_FILE=/etc/pam.d/gdm-password

if grep -qF /usr/lib/sysbridge/sysbridge-pam-auth "$PAM_FILE" 2>/dev/null; then
    sed -i '\|/usr/lib/sysbridge/sysbridge-pam-auth|d' "$PAM_FILE"
    echo "quitado de $PAM_FILE"
fi

systemctl disable --now sysbridged 2>/dev/null || true
rm -f /etc/systemd/system/sysbridged.service
systemctl daemon-reload
rm -f /etc/avahi/services/sysbridge.service
rm -f /etc/modprobe.d/sysbridge-webcam.conf /etc/modules-load.d/sysbridge-webcam.conf
rm -rf /usr/lib/sysbridge /usr/share/doc/sysbridge /usr/bin/sysbridge /usr/bin/sysbridge-panel
rm -f /usr/share/applications/io.github.psantoss26.SysBridge.desktop \
    /usr/share/icons/hicolor/scalable/apps/io.github.psantoss26.SysBridge.svg
if command -v ufw >/dev/null; then
    ufw delete allow 52525/tcp >/dev/null 2>&1 || true
fi

if [[ -n "$USUARIO" && "$USUARIO" != root ]]; then
    UID_U=$(id -u "$USUARIO")
    sudo -u "$USUARIO" DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$UID_U/bus" \
        gnome-extensions disable "$EXT_UUID" 2>/dev/null || true
    rm -rf "$(getent passwd "$USUARIO" | cut -d: -f6)/.local/share/gnome-shell/extensions/$EXT_UUID"
    rm -f "$(getent passwd "$USUARIO" | cut -d: -f6)/.local/share/nautilus/scripts/Enviar al móvil"
fi

if ((PURGAR)); then
    rm -rf /var/lib/sysbridge /etc/sysbridge
    userdel sysbridge 2>/dev/null || true
    echo "borrados la identidad del PC, los emparejados y el usuario «sysbridge»"
else
    echo "se conservan /var/lib/sysbridge y /etc/sysbridge (borra con --purgar)"
fi
echo "SysBridge desinstalado"
