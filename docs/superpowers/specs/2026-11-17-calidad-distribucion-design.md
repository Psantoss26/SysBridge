# Fase 6 · Calidad y distribución

Fecha: 2026-11-17. Pablo pidió «Sí, Fase 6». Lo marcado *(mi decisión)* salió al diseñarlo.

## Objetivos

- **Versiones**: 0.9.0 en las cuatro piezas y número de protocolo (`protocol: 2`) en `welcome` y en
  `status`; solo sube con cambios incompatibles, las funciones nuevas se siguen negociando por capacidades.
- **App traducible del todo**: los avisos y notificaciones que quedaban en el código pasan a
  `strings.xml` (español e inglés).
- **APK de release** reducida con R8 y firmada con una clave que nunca entra en git.
- **Paquete `.deb`** con servicio, CLI, panel y extensión (para todos los usuarios).
- **Integración continua** en GitHub Actions.
- CHANGELOG, README al día, cerrar la hoja de ruta y borrar el plan antiguo.

## Decisiones

- La firma sale de `android/keystore.properties` o de variables de entorno; sin ellas la APK queda sin
  firmar en lugar de fallar *(mi decisión: así la CI y cualquiera pueden compilar release)*.
  `tools/crear-clave-apk.sh` crea la clave fuera del repo.
- El `.deb` se construye con `dpkg-deb` y un script, sin `debhelper` *(mi decisión: no hay nada que
  compilar y así no hace falta un entorno de empaquetado)*. Arquitectura `all`.
- Dueño del PC en el `.deb`: quien lanza `sudo`/`pkexec` y, si no se sabe, la única cuenta normal; si hay
  varias, no arranca el servicio y explica cómo escribir `/etc/sysbridge/config.json`.
- El `.deb` **no toca PAM ni carga módulos del núcleo**: la huella y la webcam siguen siendo opciones
  de `instalar.sh` o pasos a mano. Al desinstalar sí quita la línea de PAM si estaba, para no dejar una
  referencia a un archivo que ya no existe.
- Purgar borra la identidad del PC, los emparejados y el usuario `sysbridge`; quitar los conserva.
- La CI usa Ubuntu 24.04 (el más nuevo de GitHub); las capturas de Roborazzi se guardan como artefacto,
  sin comparar con unas de referencia (no hay ninguna en el repo).

## Estado al terminar (2026-11-17)

| Parte | Cómo se probó |
|---|---|
| APK de release | `assembleRelease` con R8: todas las clases del manifiesto siguen en el dex; firmada con una clave de prueba y verificada con `apksigner` |
| `.deb` | Instalado en un contenedor limpio de Ubuntu 26.04: dependencias resueltas, usuario del servicio, dueño detectado, daemon arrancado a mano (sin systemd), `sysbridge estado`, el panel importa y GStreamer tiene todos los elementos; purgado sin restos |
| CI | Los pasos del trabajo de PC, en un contenedor de Ubuntu 24.04 como usuario normal: 91 tests y gjs bien. **No se ha ejecutado en GitHub** (no se ha subido nada) |

Encontrado al probar: dos tests de PAM fallaban como root (el daemon trata a root como al sistema);
ahora se saltan en ese caso.

Sin probar: el `postinst` con systemd de verdad (el contenedor no lo tiene) y el trabajo de Android en
GitHub Actions.
