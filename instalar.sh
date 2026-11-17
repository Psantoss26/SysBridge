#!/usr/bin/env bash
# Instala SysBridge: servicio sysbridged, CLI, extensión de GNOME y (con --huella) el desbloqueo por PAM.
#
#   ./instalar.sh            servicio + extensión
#   ./instalar.sh --huella   además, añade el desbloqueo con la huella del móvil a gdm-password
#   ./instalar.sh --webcam   además, la cámara virtual «SysBridge» para usar la del móvil como webcam
set -euo pipefail

[[ $EUID -eq 0 ]] || exec sudo "$0" "$@"

SRC="$(cd "$(dirname "$(readlink -f "$0")")" && pwd)"
USUARIO="${SUDO_USER:-}"
HUELLA=0
WEBCAM=0
for a in "$@"; do
    case "$a" in
        --huella) HUELLA=1 ;;
        --webcam) WEBCAM=1 ;;
        --usuario=*) USUARIO="${a#*=}" ;;
        *) echo "Opción desconocida: $a" >&2; exit 2 ;;
    esac
done
[[ -n "$USUARIO" && "$USUARIO" != root ]] || { echo "Ejecuta como tu usuario (con sudo) o pasa --usuario=NOMBRE" >&2; exit 1; }
id "$USUARIO" >/dev/null

PUERTO=52525
LIB=/usr/lib/sysbridge
EXT_UUID=sysbridge@psantoss26
PAM_FILE=/etc/pam.d/gdm-password
PAM_LINE="auth [success=done default=ignore] pam_exec.so quiet stdout $LIB/sysbridge-pam-auth"

paso() { printf '\n\033[1m→ %s\033[0m\n' "$*"; }

paso "Dependencias"
faltan=()
# Las demás son del panel de escritorio: GTK 4 + libadwaita, y GStreamer para la pantalla del móvil
# (la decodificación por hardware, VA-API, está en gstreamer1.0-plugins-extra y es opcional).
for p in python3 python3-psutil python3-cryptography qrencode \
         python3-gi gir1.2-gtk-4.0 gir1.2-adw-1 gir1.2-graphene-1.0 \
         gir1.2-gstreamer-1.0 gstreamer1.0-plugins-base gstreamer1.0-plugins-bad gstreamer1.0-libav gstreamer1.0-gtk4; do
    dpkg-query -W -f='${Status}' "$p" 2>/dev/null | grep -q "ok installed" || faltan+=("$p")
done
if ((${#faltan[@]})); then
    apt-get install -y "${faltan[@]}"
else
    echo "todo instalado"
fi

paso "Usuario del sistema «sysbridge»"
if ! id sysbridge >/dev/null 2>&1; then
    useradd --system --home-dir /var/lib/sysbridge --no-create-home --shell /usr/sbin/nologin sysbridge
    echo "creado"
else
    echo "ya existe"
fi

paso "Archivos en $LIB"
rm -rf "$LIB"
install -d -m 0755 "$LIB" "$LIB/sysbridge"
install -m 0644 "$SRC"/daemon/sysbridge/*.py "$LIB/sysbridge/"
install -m 0755 "$SRC/daemon/sysbridged" "$LIB/sysbridged"
install -m 0755 "$SRC/pam/sysbridge-pam-auth" "$LIB/sysbridge-pam-auth"
install -m 0755 "$SRC/cli/sysbridge" /usr/bin/sysbridge
install -d -m 0755 "$LIB/panel/sysbridge_panel"
install -m 0644 "$SRC"/desktop/sysbridge_panel/*.py "$LIB/panel/sysbridge_panel/"
install -m 0755 "$SRC/desktop/sysbridge-panel" /usr/bin/sysbridge-panel
install -D -m 0644 "$SRC/desktop/io.github.psantoss26.SysBridge.desktop" \
    /usr/share/applications/io.github.psantoss26.SysBridge.desktop
install -D -m 0644 "$SRC/desktop/io.github.psantoss26.SysBridge.svg" \
    /usr/share/icons/hicolor/scalable/apps/io.github.psantoss26.SysBridge.svg
gtk-update-icon-cache -q -t /usr/share/icons/hicolor 2>/dev/null || true
install -d -m 0755 /usr/share/doc/sysbridge
install -m 0644 "$SRC/README.md" "$SRC/docs/protocolo.md" /usr/share/doc/sysbridge/

paso "Configuración (/etc/sysbridge/config.json)"
install -d -m 0755 /etc/sysbridge
if [[ ! -f /etc/sysbridge/config.json ]]; then
    printf '{\n  "owner": "%s",\n  "port": %d\n}\n' "$USUARIO" "$PUERTO" > /etc/sysbridge/config.json
    chmod 0644 /etc/sysbridge/config.json
    echo "dueño: $USUARIO"
else
    echo "se conserva la existente"
fi

paso "Servicio sysbridged"
install -m 0644 "$SRC/system/sysbridged.service" /etc/systemd/system/sysbridged.service
systemctl daemon-reload
systemctl enable sysbridged >/dev/null 2>&1
systemctl restart sysbridged
for _ in $(seq 20); do
    [[ -S /run/sysbridge/agent.sock ]] && break
    sleep 0.5
done
if systemctl is-active --quiet sysbridged; then
    echo "activo"
else
    echo "¡sysbridged no arrancó! Mira: journalctl -u sysbridged -n 50" >&2
    exit 1
fi

paso "Anuncio en la red local (Avahi)"
if [[ -d /etc/avahi/services ]]; then
    ID=$(python3 -c 'import json;print(json.load(open("/var/lib/sysbridge/state.json"))["server_id"])' 2>/dev/null || echo "")
    sed -e "s/@SERVER_ID@/$ID/" -e "s/<port>52525</<port>$PUERTO</" \
        "$SRC/system/sysbridge.avahi.service" > /etc/avahi/services/sysbridge.service
    chmod 0644 /etc/avahi/services/sysbridge.service
    echo "anunciado como _sysbridge._tcp"
else
    echo "Avahi no está instalado: la app tendrá que usar la IP del QR"
fi

paso "Cortafuegos"
if command -v ufw >/dev/null && ufw status | grep -q "Status: active\|Estado: activo"; then
    ufw allow "$PUERTO/tcp" comment "SysBridge" >/dev/null
    echo "ufw: abierto $PUERTO/tcp"
else
    echo "ufw no está activo; nada que hacer"
fi

paso "Extensión de GNOME para $USUARIO"
HOME_U=$(getent passwd "$USUARIO" | cut -d: -f6)
DEST="$HOME_U/.local/share/gnome-shell/extensions/$EXT_UUID"
sudo -u "$USUARIO" mkdir -p "$(dirname "$DEST")"
rm -rf "$DEST"
sudo -u "$USUARIO" cp -r "$SRC/extension/$EXT_UUID" "$DEST"
sudo -u "$USUARIO" glib-compile-schemas "$DEST/schemas"
# Nautilus: clic derecho → Scripts → «Enviar al móvil».
NAUT="$HOME_U/.local/share/nautilus/scripts"
sudo -u "$USUARIO" mkdir -p "$NAUT"
sudo -u "$USUARIO" install -m 0755 "$SRC/tools/nautilus-enviar-al-movil" "$NAUT/Enviar al móvil"
UID_U=$(id -u "$USUARIO")
if sudo -u "$USUARIO" DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$UID_U/bus" \
        gnome-extensions enable "$EXT_UUID" 2>/dev/null; then
    echo "activada"
else
    echo "copiada; GNOME la verá tras cerrar e iniciar sesión (luego: gnome-extensions enable $EXT_UUID)"
fi

if ((HUELLA)); then
    paso "Desbloqueo con la huella del móvil ($PAM_FILE)"
    if grep -qF "$LIB/sysbridge-pam-auth" "$PAM_FILE"; then
        echo "ya estaba"
    else
        cp -a "$PAM_FILE" "$PAM_FILE.sysbridge-backup"
        # Antes de common-auth: si el móvil aprueba, listo; si no, se pide la contraseña.
        sed -i "0,/^@include common-auth/s||$PAM_LINE\n@include common-auth|" "$PAM_FILE"
        grep -qF "$LIB/sysbridge-pam-auth" "$PAM_FILE" || { printf 'no encontré «@include common-auth»; añade a mano:\n  %s\n' "$PAM_LINE" >&2; exit 1; }
        echo "añadido (copia en $PAM_FILE.sysbridge-backup)"
    fi
fi

if ((WEBCAM)); then
    paso "Cámara virtual «SysBridge» (v4l2loopback)"
    modinfo v4l2loopback >/dev/null 2>&1 || apt-get install -y v4l2loopback-dkms
    # exclusive_caps=1: Chrome y Meet solo enseñan cámaras que se anuncian como de captura.
    printf 'options v4l2loopback devices=1 video_nr=42 card_label=SysBridge exclusive_caps=1\n' \
        > /etc/modprobe.d/sysbridge-webcam.conf
    echo v4l2loopback > /etc/modules-load.d/sysbridge-webcam.conf
    if grep -qx SysBridge /sys/class/video4linux/video*/name 2>/dev/null; then
        echo "ya estaba"
    elif lsmod | grep -q '^v4l2loopback'; then
        echo "v4l2loopback ya está cargado con otra configuración: se usará al reiniciar"
    else
        modprobe v4l2loopback && echo "lista: /dev/video42"
    fi
fi

paso "Listo"
cat <<EOF
  sysbridge estado        estado del servicio y del móvil
  sysbridge emparejar     muestra el QR en la terminal (o usa el menú del icono del móvil)
  journalctl -u sysbridged -f
EOF
((HUELLA)) || echo "  Para entrar con la huella del móvil: ./instalar.sh --huella"
((WEBCAM)) || echo "  Para usar la cámara del móvil como webcam: ./instalar.sh --webcam"
