#!/usr/bin/env bash
# Crea la clave con la que se firma la APK de release y android/keystore.properties (los dos fuera de git).
# Guarda una copia de la clave: sin ella, las versiones nuevas no se pueden instalar encima de las viejas.
set -euo pipefail
cd "$(dirname "$0")/../android"
clave="${1:-$HOME/.android/sysbridge-release.jks}"
[ -e "$clave" ] && { echo "Ya existe $clave: no la piso." >&2; exit 1; }
[ -e keystore.properties ] && { echo "Ya existe android/keystore.properties: no lo piso." >&2; exit 1; }
read -rsp "Contraseña nueva para la clave (mín. 6 caracteres): " pass; echo
[ ${#pass} -ge 6 ] || { echo "Demasiado corta." >&2; exit 1; }
mkdir -p "$(dirname "$clave")"
keytool -genkeypair -keystore "$clave" -alias sysbridge -keyalg RSA -keysize 4096 -validity 10000 \
    -storepass "$pass" -keypass "$pass" -dname "CN=SysBridge"
umask 077
printf 'storeFile=%s\nstorePassword=%s\nkeyAlias=sysbridge\nkeyPassword=%s\n' "$clave" "$pass" "$pass" > keystore.properties
echo "Listo: $clave y android/keystore.properties. Compila con: cd android && ./gradlew :app:assembleRelease"
