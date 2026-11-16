#!/usr/bin/env bash
# Instala Enlace: servicio enlaced, CLI, extensión de GNOME y (con --huella) el desbloqueo por PAM.
#
#   ./instalar.sh            servicio + extensión
#   ./instalar.sh --huella   además, añade el desbloqueo con la huella del móvil a gdm-password
set -euo pipefail

[[ $EUID -eq 0 ]] || exec sudo "$0" "$@"

SRC="$(cd "$(dirname "$(readlink -f "$0")")" && pwd)"
USUARIO="${SUDO_USER:-}"
HUELLA=0
for a in "$@"; do
    case "$a" in
        --huella) HUELLA=1 ;;
        --usuario=*) USUARIO="${a#*=}" ;;
        *) echo "Opción desconocida: $a" >&2; exit 2 ;;
    esac
done
[[ -n "$USUARIO" && "$USUARIO" != root ]] || { echo "Ejecuta como tu usuario (con sudo) o pasa --usuario=NOMBRE" >&2; exit 1; }
id "$USUARIO" >/dev/null

PUERTO=52525
LIB=/usr/lib/enlace
EXT_UUID=enlace@psantoss26
PAM_FILE=/etc/pam.d/gdm-password
PAM_LINE="auth [success=done default=ignore] pam_exec.so quiet stdout $LIB/enlace-pam-auth"

paso() { printf '\n\033[1m→ %s\033[0m\n' "$*"; }

paso "Dependencias"
faltan=()
for p in python3 python3-psutil python3-cryptography qrencode; do
    dpkg-query -W -f='${Status}' "$p" 2>/dev/null | grep -q "ok installed" || faltan+=("$p")
done
if ((${#faltan[@]})); then
    apt-get install -y "${faltan[@]}"
else
    echo "todo instalado"
fi

paso "Usuario del sistema «enlace»"
if ! id enlace >/dev/null 2>&1; then
    useradd --system --home-dir /var/lib/enlace --no-create-home --shell /usr/sbin/nologin enlace
    echo "creado"
else
    echo "ya existe"
fi

paso "Archivos en $LIB"
rm -rf "$LIB"
install -d -m 0755 "$LIB" "$LIB/enlace"
install -m 0644 "$SRC"/daemon/enlace/*.py "$LIB/enlace/"
install -m 0755 "$SRC/daemon/enlaced" "$LIB/enlaced"
install -m 0755 "$SRC/pam/enlace-pam-auth" "$LIB/enlace-pam-auth"
install -m 0755 "$SRC/cli/enlace" /usr/bin/enlace
install -d -m 0755 /usr/share/doc/enlace
install -m 0644 "$SRC/README.md" "$SRC/docs/protocolo.md" /usr/share/doc/enlace/

paso "Configuración (/etc/enlace/config.json)"
install -d -m 0755 /etc/enlace
if [[ ! -f /etc/enlace/config.json ]]; then
    printf '{\n  "owner": "%s",\n  "port": %d\n}\n' "$USUARIO" "$PUERTO" > /etc/enlace/config.json
    chmod 0644 /etc/enlace/config.json
    echo "dueño: $USUARIO"
else
    echo "se conserva la existente"
fi

paso "Servicio enlaced"
install -m 0644 "$SRC/system/enlaced.service" /etc/systemd/system/enlaced.service
systemctl daemon-reload
systemctl enable enlaced >/dev/null 2>&1
systemctl restart enlaced
for _ in $(seq 20); do
    [[ -S /run/enlace/agent.sock ]] && break
    sleep 0.5
done
if systemctl is-active --quiet enlaced; then
    echo "activo"
else
    echo "¡enlaced no arrancó! Mira: journalctl -u enlaced -n 50" >&2
    exit 1
fi

paso "Anuncio en la red local (Avahi)"
if [[ -d /etc/avahi/services ]]; then
    ID=$(python3 -c 'import json;print(json.load(open("/var/lib/enlace/state.json"))["server_id"])' 2>/dev/null || echo "")
    sed -e "s/@SERVER_ID@/$ID/" -e "s/<port>52525</<port>$PUERTO</" \
        "$SRC/system/enlace.avahi.service" > /etc/avahi/services/enlace.service
    chmod 0644 /etc/avahi/services/enlace.service
    echo "anunciado como _enlace._tcp"
else
    echo "Avahi no está instalado: la app tendrá que usar la IP del QR"
fi

paso "Cortafuegos"
if command -v ufw >/dev/null && ufw status | grep -q "Status: active\|Estado: activo"; then
    ufw allow "$PUERTO/tcp" comment "Enlace" >/dev/null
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
UID_U=$(id -u "$USUARIO")
if sudo -u "$USUARIO" DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$UID_U/bus" \
        gnome-extensions enable "$EXT_UUID" 2>/dev/null; then
    echo "activada"
else
    echo "copiada; GNOME la verá tras cerrar e iniciar sesión (luego: gnome-extensions enable $EXT_UUID)"
fi

if ((HUELLA)); then
    paso "Desbloqueo con la huella del móvil ($PAM_FILE)"
    if grep -qF "$LIB/enlace-pam-auth" "$PAM_FILE"; then
        echo "ya estaba"
    else
        cp -a "$PAM_FILE" "$PAM_FILE.enlace-backup"
        # Antes de common-auth: si el móvil aprueba, listo; si no, se pide la contraseña.
        sed -i "0,/^@include common-auth/s||$PAM_LINE\n@include common-auth|" "$PAM_FILE"
        grep -qF "$LIB/enlace-pam-auth" "$PAM_FILE" || { printf 'no encontré «@include common-auth»; añade a mano:\n  %s\n' "$PAM_LINE" >&2; exit 1; }
        echo "añadido (copia en $PAM_FILE.enlace-backup)"
    fi
fi

paso "Listo"
cat <<EOF
  enlace estado        estado del servicio y del móvil
  enlace emparejar     muestra el QR en la terminal (o usa el menú del icono del móvil)
  journalctl -u enlaced -f
EOF
((HUELLA)) || echo "  Para entrar con la huella del móvil: ./instalar.sh --huella"
