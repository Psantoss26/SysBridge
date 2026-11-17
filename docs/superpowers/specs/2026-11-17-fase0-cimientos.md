# Fase 0 · Cimientos: lo hecho, cómo y lo que queda

Fecha: 2026-11-17. Parte de la [hoja de ruta](../plans/2026-11-17-hoja-de-ruta.md), aprobada por Pablo
(«Sí, dividir el daemon», «continúa si queda algo pendiente y documenta los cambios»). Lo marcado
*(mi decisión)* salió al trabajar y Pablo puede corregirlo.

## Para qué

Antes del espejo del móvil (fase 1) y del resto de funciones, cada parte tenía que poder crecer sin
volverse inmanejable, y la app y la extensión tenían que tener un diseño a la altura: navegación,
ajustes, permisos claros, tema claro y oscuro, idiomas.

## Resumen

| Punto de la hoja de ruta | Estado | Commit |
|---|---|---|
| 1. Probar en un móvil real | **Pendiente**: hace falta el móvil (no había ninguno por USB ni emulador) | — |
| 2. Daemon por módulos | Hecho | `fcd962e` |
| 3. Canal de datos común `channel_open` | Hecho | `25eda67` |
| 4. Sistema de diseño Android | Hecho (ver «Queda») | `77a3cfa` |
| 5. Extensión según la HIG | Hecho | `2a2f32a` |
| 6. Panel GTK 4 | Primera versión útil | `da1494c` |

Pruebas al acabar: 61 de Python (`tests/`), 15 de Kotlin en `:core` contra el daemon real, `names.test.js`
en gjs, `:app:assembleDebug` y `:app:lintDebug` sin errores, 11 capturas de la app con Roborazzi, y la
extensión, sus preferencias y el panel en un GNOME Shell 50 anidado con dos móviles simulados.

## 2. Daemon por módulos

`server.py` pasa de 981 a ~280 líneas y solo guarda lo común: estado de los móviles, permisos, olvidar
un móvil, sockets y el reparto de mensajes.

- `feature.py`: la base `Feature`. Cada función declara `phone_handlers` y `agent_handlers` (type →
  método), `capabilities` (van al `welcome`), `phone_capabilities` (las que se aceptan del `hello`) y
  `channels` (tipos de `channel_open`), y puede reaccionar a `on_connected`, `on_disconnected`,
  `on_permission`, `on_forget`, `on_agent_hello`, `on_agent_gone` y `close`.
- Un módulo por función: `pairing.py`, `commands.py` (dedup y órdenes a la extensión), `share.py`
  (enlaces, texto y «ring»), `notifications.py`, `battery.py` (estado del móvil y avisos de carga),
  `telemetry.py` (métricas y lo que cuenta la extensión de la sesión), `unlock.py` (huella y
  `pam.sock`) y `files.py` (ya existía; ahora también es una `Feature`).
- `phone.py` (conexión TLS y handshake), `agents.py` (socket de agentes), `connection.py`
  (`Connection`, `peer_uid`, `FailureTracker`), `permissions.py`.
- `Daemon.emit(hook, …)` llama a todas las funciones; un fallo en una se registra y no frena a las demás.
- Si dos funciones atienden el mismo mensaje o canal, el daemon no arranca *(mi decisión)*: mejor un
  fallo claro al desarrollar que un mensaje que se pierde.

Cambios de comportamiento, pequeños y a propósito:

- Al olvidar un móvil, todas las funciones sueltan lo suyo (transferencias, notificaciones, historial de
  órdenes, avisos de batería) **antes** de avisarle con `unpaired`. Antes parte iba después.
- Las órdenes en curso se cancelan al parar el daemon. Antes quedaban sueltas.
- Mensaje nuevo para agentes: `rename_device {device_id, name}` → `rename_result {ok}` (1–64 caracteres
  imprimibles). Lo usan las preferencias de la extensión.

Para añadir una función (p. ej. `streams.py` en la fase 1): escribir la clase y añadirla a
`Daemon.features` en `server.py`.

## 3. Canal de datos común

Las conexiones de datos empiezan con `channel_open {kind, id, token}`; hoy solo existe `kind: "file"`.
`file_data` sigue funcionando como nombre antiguo, y el PC anuncia `channels` en el `welcome`. Un `kind`
desconocido recibe `error unknown_channel`. La app sigue usando `file_data` *(mi decisión)*: vale con
cualquier daemon, y `channel_open` se estrena con el vídeo de la fase 1. Documentado en
`docs/protocolo.md` (*Data channels*).

## 4. App Android

- **Navegación** con `NavigationSuiteScaffold` (barra abajo, lateral en tablet): **PC**, **Control**,
  **Archivos**, **Ajustes**. `Dashboard.kt` y el menú ⋮ desaparecen.
  - *PC*: sesión, métricas en directo y datos del equipo. Las métricas solo se piden con la pantalla a la
    vista, como antes, y ahora llegan como parámetro (la pantalla no lee el estado global).
  - *Control*: bloquear, suspender (confirma), buscar el PC, portapapeles, multimedia y volumen. En
    pantallas estrechas las teclas pasan a otra fila antes que partir palabras.
  - *Archivos* (nueva): «Elegir archivos» para mandar al PC, y la lista de lo recibido en
    `Download/SysBridge` (MediaStore, sin permisos: cada app ve lo que guardó).
  - *Ajustes*: el PC (nombre, usuario, dirección, estado, huella) y olvidarlo; **centro de permisos**
    (notificaciones, segundo plano, acceso a notificaciones, aviso a pantalla completa en Android 14+),
    cada uno con su porqué y su estado; buscar el móvil; acerca de.
  - Si falta un permiso imprescindible, la pantalla PC lo dice y «Revisar» lleva a Ajustes.
- **Componentes** comunes en `ui/components/` (tarjetas, avisos, medidores, teclas de acción, estados
  vacíos, título con el estado de la conexión).
- **Textos** de la interfaz y de los errores en `res/values/strings.xml` (español, por defecto) y
  `values-en` (inglés). `errorText()` usa los recursos.
- **Tema**: color dinámico en Android 12+, y un esquema propio completo (claro y oscuro) en Android 11 o
  sin color dinámico. El fondo de la ventana ya no es oscuro fijo: claro, y oscuro en `values-night`.
- **Capturas** con Robolectric + Roborazzi (`:app:recordRoborazziDebug`): PC, Control, Archivos,
  Ajustes, Emparejar y PC sin conexión, en claro y oscuro, en español e inglés y en un móvil de 320 dp. La
  muestra de métricas (`src/test/resources/metrics-sample.json`) es real, con el nombre del equipo y de
  los procesos cambiados.
- `versionName` 0.2.0.

## 5. Extensión

- El móvil vive en **Ajustes rápidos**: botón «Móviles»/nombre del móvil con la batería o el estado de
  subtítulo; pulsarlo abre el menú (con un móvil, sus acciones; con varios, un submenú por móvil). El
  icono de la barra solo sale con un móvil conectado, con la batería si se quiere.
- **Preferencias** (`prefs.js`, libadwaita), en tres páginas:
  - *Móviles*: emparejar con QR dentro de la ventana, renombrar, estado, modelo, huella, permisos y
    olvidar (con confirmación).
  - *Notificaciones*: avisos emergentes sí/no (las llamadas siempre avisan) y la lista de apps del móvil
    que han mandado algo, cada una con su interruptor.
  - *General*: batería en la barra, carpeta para lo recibido y atajo del panel.
- **Esquema GSettings** propio (`schemas/`); `instalar.sh` lo compila.
- Atajo del panel **Super+Alt+P** *(mi decisión)*: Super+P ya es «cambiar de monitor» en GNOME.
- `extension.js` partido en `lib/quickSettings.js`, `lib/pairDialog.js` y `lib/util.js`.
- `stylesheet.css` sin colores fijos: hereda del tema (claro, oscuro, contraste alto). El QR sigue con
  fondo blanco para que la cámara lo lea.

## 6. Panel de escritorio

`desktop/` (Python, GTK 4, libadwaita), instalado como `sysbridge-panel` con su `.desktop` y su icono.
Ventana estrecha: tarjeta con el móvil (batería, carga, red), selector si hay varios, hacer sonar,
enviar el portapapeles, enviar archivos con selector o **arrastrándolos** a la ventana (progreso y
cancelar), y el sitio de «Ver y controlar la pantalla» para la fase 1. Habla con el daemon por
`agent.sock` y `files.sock`, como la CLI; `stream.sock` llegará con el vídeo. La lógica sin GTK está en
`model.py` y se prueba en `tests/test_panel.py`.

## Cómo probar

```bash
python3 -m unittest discover -s tests            # daemon, CLI y lógica del panel
gjs -m tests/names.test.js
cd android && JAVA_HOME=… ./gradlew :core:test :app:assembleDebug :app:lintDebug :app:recordRoborazziDebug
tools/probar-extension/probar.sh                 # extensión, prefs y panel en un Shell anidado; deja capturas
```

`tools/probar-extension/probar.sh` arranca GNOME Shell sin pantalla, con dconf, datos y runtime
propios. En la primera prueba de esta fase, el Shell anidado se cortó antes de 60 s y dejó
`/run/user/1000/gnome-shell-disable-extensions` en el runtime real. Ese archivo habría desactivado las
extensiones al volver a iniciar sesión. Se borró al momento y el script ya no puede tocarlo.

## Queda (para cerrar la fase 0 o arrastrar a la siguiente)

- **Probar en el móvil real** (punto 1): reconexión con la pantalla apagada, Doze, mDNS, archivos
  grandes, huella y las pantallas nuevas en un Android de verdad. Es lo único de la fase que solo se
  puede hacer con el móvil.
- **Textos de los avisos del sistema** en Android (notificaciones de archivos, de enlaces recibidos, de
  la huella, nombres de los canales): siguen solo en español, en el código. Las pantallas ya están en
  recursos.
- **Extensión y panel** solo en español (sin gettext). Si hace falta inglés, se añade con
  `gettext-domain` en `metadata.json` y un `po/`.
- El panel aún no se **acopla** al borde (es de la fase 1, con `lib/dock.js`).
