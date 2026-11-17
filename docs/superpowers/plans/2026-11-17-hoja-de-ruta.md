# SysBridge: hoja de ruta completa (espejo del móvil + funciones nuevas + rediseño)

> **Estado (2026-11-17):** fase 0 casi cerrada (puntos 2–6 hechos, falta probar en el móvil real).
> Fase 1 construida y probada en el PC con un móvil simulado; falta el móvil real. Ver
> [specs/2026-11-17-espejo-design.md](../specs/2026-11-17-espejo-design.md).
> Fase 2 construida y probada en el PC (daemon, extensión en un Shell anidado, capturas de la app);
> falta el móvil real. Ver [specs/2026-11-17-control-pc-design.md](../specs/2026-11-17-control-pc-design.md).
> Fase 3 construida y probada en el PC; falta el móvil real. Ver
> [specs/2026-11-17-comunicacion-design.md](../specs/2026-11-17-comunicacion-design.md).
> Fase 4 construida y probada en el PC; falta el móvil real. Ver
> [specs/2026-11-17-archivos-multimedia-design.md](../specs/2026-11-17-archivos-multimedia-design.md).
> Fase 5 construida y probada en el PC; falta el móvil real. Ver
> [specs/2026-11-17-automatizacion-design.md](../specs/2026-11-17-automatizacion-design.md).
> Detalle, decisiones y lo que queda en
> [specs/2026-11-17-fase0-cimientos.md](../specs/2026-11-17-fase0-cimientos.md).

## Contexto

SysBridge ya tiene: emparejado por QR con certificado fijado, sesión TLS con dedup de órdenes, métricas del PC,
órdenes básicas (bloquear, suspender, multimedia, volumen, enlaces, portapapeles a mano), notificaciones del
móvil en GNOME con acciones y respuesta, archivos en los dos sentidos por conexión de datos aparte, desbloqueo
con huella y permisos por móvil. La app Android es una sola pantalla (`ui/Dashboard.kt`, 503 líneas); la
extensión es un menú en la barra (`extension.js`) sin preferencias; el daemon concentra casi todo en
`daemon/sysbridge/server.py` (981 líneas). El README admite que la app **aún no se ha probado en un móvil real**.

El objetivo es dejar app y extensión completas y bien diseñadas, con muchas más funciones, y sobre todo
**ver el móvil en directo en un panel lateral del PC y controlarlo**.

Decisiones tomadas contigo:
- Espejo **propio, sin ADB**: MediaProjection + H.264 en el móvil, por el TLS ya emparejado; control con un
  servicio de accesibilidad.
- Panel: **app GTK4/libadwaita con GStreamer**, acoplada por la extensión al borde derecho.
- Entran los cuatro bloques: comunicación, control remoto del PC, archivos y multimedia, automatización y sistema.

Forma de trabajo (la que ya usas): cada fase tiene su spec en `docs/superpowers/specs/` y su plan en
`docs/superpowers/plans/`, se entrega en cortes verticales con pruebas, y `docs/protocolo.md` se actualiza
en el mismo commit que el código.

---

## Arquitectura final

```
 móvil ──TLS :52525 (sesión JSON)──────────▶ sysbridged ──agent.sock──▶ extensión GNOME (barra, Ajustes rápidos,
       ──TLS :52525 (datos de archivo)─────▶   (relé,     ──files.sock─▶   acoplado del panel, entrada virtual,
       ──TLS :52525 (flujo de vídeo/entrada)▶   permisos)  ──stream.sock▶   MPRIS, macros, energía)
                                                          ──app.sock───▶ sysbridge-panel (GTK4: Pantalla,
                                                                           Mensajes, Llamadas, Archivos, Fotos)
```

- **Daemon**: sigue sin decodificar ni abrir archivos del usuario; solo autentica, aplica permisos y hace de relé.
- **Panel GTK4** (`desktop/`, Python + PyGObject + libadwaita + GStreamer): la «app de escritorio». La extensión
  sigue siendo el acceso rápido.
- **Capacidades nuevas** en `hello`/`welcome`: `mirror`, `input`, `clipboard`, `sms`, `calls`, `contacts`,
  `fs`, `gallery`, `camera`, `pc_input`, `mpris`, `macros`, `wol`. Todo se negocia: app nueva con daemon
  viejo (y al revés) oculta lo que el otro no tiene, como hoy.
- **Permisos nuevos por móvil en el PC**: `pc_input` (ratón/teclado), `macros`, `power_off` (apagar/reiniciar,
  separado de `power`), `clipboard_sync`. **Permisos en el móvil hacia el PC** (nuevo concepto, guardados en
  la app y apagados por defecto): `screen` (ver pantalla), `control` (tocar), `sms`, `calls`, `files_browse`,
  `gallery`, `camera`. El móvil es quien decide: el PC nunca puede activarlos.

---

## Fase 0 · Cimientos (antes de añadir nada)

1. **Probar lo existente en un móvil real** y arreglar lo que salga: reconexión con pantalla apagada, Doze,
   mDNS, archivos grandes, huella. Sin esto, todo lo demás se apoya en arena.
2. **Daemon por módulos**: sacar de `server.py` `pairing.py`, `session.py` (bucle del móvil, dedup),
   `agents.py`, `notifications.py`, `unlock.py`; un registro de manejadores por `type` para que cada función
   nueva sea un módulo. Reutilizar `Connection`, `FailureTracker`, `clean_name` y el patrón de tokens de un
   uso de `files.py` (`Transfers`) para los nuevos canales.
3. **Canal de datos genérico**: generalizar el `file_data {id, token}` a `channel_open {kind, id, token}` con
   `kind` = `file` | `stream`. Los archivos siguen igual por fuera (compatibilidad con `file_data`).
4. **Sistema de diseño Android**:
   - Navegación con `NavigationSuiteScaffold` (barra abajo en móvil, rail en tablet/plegable):
     **PC** (estado y métricas), **Control** (acciones, multimedia, touchpad), **Archivos**, **Ajustes**.
   - Partir `Dashboard.kt` en pantallas y componentes (`ui/pc/`, `ui/control/`, `ui/files/`, `ui/settings/`,
     `ui/components/`), un `ViewModel` por pantalla que lea `Link.state`.
   - Tema Material 3 con color dinámico y fallback propio, tipografía y formas coherentes, estados vacío /
     cargando / error / sin permiso uniformes, objetivos táctiles de 48 dp, `contentDescription` en todo,
     soporte de texto grande.
   - Todos los textos a `res/values/strings.xml` (español) + `values-en` (inglés); hoy hay textos en `Texts.kt`
     y en código.
   - **Pantalla de permisos/onboarding** única: notificaciones, batería sin restricciones, acceso a
     notificaciones, accesibilidad, SMS/llamadas… cada uno con por qué lo necesita y su estado.
   - Ajustes completos (sustituyen el menú ⋮): conexión, PCs emparejados, permisos hacia el PC, sonido al
     buscar, notificaciones por app, privacidad, acerca de.
5. **Extensión según la HIG de GNOME 49–51**:
   - Mover el menú a **Ajustes rápidos**: un `QuickMenuToggle` con el nombre del móvil y la batería de subtítulo,
     y el menú desplegable con acciones; el indicador de la barra solo con el icono y la batería.
   - **`prefs.js`** con `Adw.PreferencesWindow`: Dispositivos (emparejar, renombrar, olvidar), Permisos,
     Notificaciones (apps silenciadas, ocultar contenido en la pantalla de bloqueo), Archivos (carpeta de
     destino), Panel, Atajos, Macros.
   - `stylesheet.css` sin colores fijos (`#c0bfbc`): usar clases del tema (`dim-label`) para que funcione en claro.
   - Partir `extension.js` (566 líneas) en `lib/indicator.js`, `lib/pairDialog.js`, `lib/replyDialog.js`.
6. **Esqueleto de `sysbridge-panel`**: app GTK4/libadwaita (`io.github.psantoss26.SysBridge`), `.desktop`, icono,
   cliente de `app.sock`, `Adw.NavigationSplitView` con las secciones, instalado por `instalar.sh`
   (dependencias: `python3-gi`, `gir1.2-adw-1`, `gir1.2-gst-plugins-base-1.0`, `gstreamer1.0-gtk4`,
   `gstreamer1.0-libav`, `gstreamer1.0-plugins-bad`).

**Cierre**: lo que ya existía funciona igual (los 53 tests de `tests/test_sysbridge.py` y `:core:test` pasan),
la app tiene la navegación nueva y la extensión sus preferencias.

---

## Fase 1 · Espejo del móvil en el panel lateral, con control

### Móvil (`android/app/.../mirror/`)
- `MirrorService`: servicio en primer plano con tipo `mediaProjection` (además del `connectedDevice` actual),
  `VirtualDisplay` → `Surface` de entrada de `MediaCodec` H.264 (baja latencia: `KEY_LATENCY`,
  `KEY_PRIORITY=0`, `KEY_REPEAT_PREVIOUS_FRAME_AFTER`, I-frame cada 2 s). Resolución máxima, fps y bitrate según
  lo que pida el PC (por defecto 1080 de alto máx., 30 fps, 6 Mbps; preajustes *Fluido* / *Equilibrado* / *Nítido*).
- Rotación y cambios de tamaño: recrear `VirtualDisplay` y códec, y mandar un paquete `config` nuevo.
- Bitrate adaptativo: si el envío se atasca (cola del socket), bajar bitrate con `PARAMETER_KEY_VIDEO_BITRATE`.
- `ControlService` (`AccessibilityService`, declarado con `canPerformGestures`): toques, pulsación larga,
  arrastres (`GestureDescription` con trazos continuados para arrastrar en tiempo real), rueda → desplazamiento,
  acciones globales (Atrás, Inicio, Recientes, Notificaciones, Ajustes rápidos, Bloquear, Captura) y texto:
  `AccessibilityService.InputMethod.commitText` en Android 13+, `ACTION_SET_TEXT` en el nodo con foco en 11–12.
- Flujo de consentimiento: el PC pide → notificación de alta prioridad «Compartir pantalla con *PC*» →
  diálogo del sistema de MediaProjection (Android lo exige en cada sesión) → arranca. Notificación persistente
  «El PC está viendo tu pantalla» con **Detener**, e indicador en la app. Sin permiso `control` el PC solo ve.
- Audio (segundo corte): `AudioPlaybackCaptureConfiguration` + Opus, mismo canal, opcional.

### Protocolo (`docs/protocolo.md`, sección *Streams*)
```
PC → móvil (sesión):  {"type":"stream_request","id","kind":"screen","max_size":1080,"fps":30,"bitrate":6000000,"audio":false,"token"}
móvil → PC (sesión):  {"type":"stream_reject","id","error":"denied|no_permission|busy|unsupported"}
móvil → PC (datos):   {"type":"channel_open","kind":"stream","id","token"}  y luego paquetes binarios
                      tipo:u8 (0 config,1 vídeo,2 vídeo clave,3 audio) | flags:u8 | pts_us:u64 | len:u32 | datos
PC → móvil (datos, sentido inverso, JSON por línea):
                      {"type":"input","kind":"down|move|up|scroll|key|text|global","x":0..1,"y":0..1,…}
                      {"type":"keyframe"} {"type":"bitrate","bps":…} {"type":"stop"}
```
Coordenadas normalizadas 0..1 para que la rotación y la escala no importen. Un stream por móvil; el móvil
corta si se retira el permiso.

### Daemon (`daemon/sysbridge/streams.py`)
- Nuevo `/run/sysbridge/stream.sock` (solo el dueño, `SO_PEERCRED` como los otros): el panel pide
  `stream_open {device_id, kind, preset}`, el daemon manda `stream_request` y empalma los dos sockets.
- Relé sin decodificar, con cola acotada: si el panel va lento, descarta hasta el siguiente fotograma clave y pide
  `keyframe`. Cierra todo al desconectarse cualquiera de los extremos, al olvidar el móvil o al bloquearse el PC.

### Panel GTK4 (`desktop/sysbridge_panel/mirror.py`)
- Tubería GStreamer `appsrc ! h264parse ! decodebin (vah264dec si hay VA-API, si no avdec_h264) ! gtk4paintablesink`
  en un `Gtk.Picture`, con `sync=false` para latencia mínima.
- Entrada: ratón → toques/arrastres; rueda → desplazamiento; clic derecho → Atrás; clic central → Inicio;
  teclado con el panel enfocado → texto y teclas (Intro, Retroceso, flechas); Ctrl+V pega el portapapeles del PC.
- Diseño del panel: cabecera con nombre, batería y estado; vídeo con el marco del móvil y relación de aspecto
  real; barra inferior Atrás / Inicio / Recientes; barra lateral fina con volumen ±, captura (guarda en
  `~/Imágenes`), girar, calidad, silenciar, pantalla completa, desacoplar; arrastrar archivos encima los envía
  (reutiliza `files.sock`). Estados claros: esperando permiso en el móvil, sin accesibilidad (solo ver),
  reconectando, pantalla protegida (las apps con `FLAG_SECURE` salen en negro y se dice).
### Acoplado (extensión, `lib/dock.js`)
- Detectar la ventana por `wm_class` en `display 'window-created'`; `make_above()`, `stick()` y
  `move_resize_frame` al borde derecho del área de trabajo del monitor elegido, alto completo y ancho por
  relación de aspecto. Plegar a una pestaña fina y desplegar con atajo (`Super+Alt+P` (Super+P ya es de GNOME), configurable en prefs) o desde
  Ajustes rápidos («Ver el móvil»). Recolocar al cambiar monitores.

**Cierre**: desde el PC se abre el panel, el móvil pide permiso, se ve la pantalla con <150 ms en LAN a
1080p/30, se navega con ratón y teclado, girar el móvil reajusta el panel, Detener en el móvil corta al instante,
y retirar `control` deja solo la vista.

---

## Fase 2 · Control remoto del PC desde el móvil
- **Touchpad y teclado** (`pc_input`): la extensión crea dispositivos virtuales de Clutter
  (`seat.create_virtual_device`) — sin portal ni diálogo, sirve en Wayland. Pantalla «Control» con touchpad
  (un dedo mueve, toque = clic, dos dedos = desplazar/clic derecho, mantener = arrastrar), teclado con teclas
  especiales (Esc, Tab, Super, flechas, F1–F12, combinaciones) y texto Unicode con `notify_keyval`. Al
  desconectar, se sueltan todas las teclas y botones. Mensajes de alta frecuencia sin `command_result`.
- **Multimedia MPRIS completo**: la extensión publica `media_state` (reproductor, título, artista, carátula
  pequeña, posición, `CanSeek`…) y el móvil lo muestra como `MediaSession` del sistema: controles del PC en la
  pantalla de bloqueo del móvil. Cambiar de reproductor, buscar posición, volumen por reproductor.
- **Mando de presentaciones**: pantalla dedicada; botones de volumen del móvil = siguiente/anterior,
  puntero láser (mueve el puntero del PC), temporizador.
- **Energía** (`power_off`): apagar, reiniciar, hibernar, cerrar sesión por logind desde la extensión, con
  confirmación en el móvil y aviso cancelable de 10 s en el PC.
- **Wake-on-LAN**: el daemon manda en `welcome` las MAC de sus interfaces; la app envía el paquete mágico por
  difusión UDP. Botón «Encender PC» cuando está desconectado.
- **Macros** (`macros`): `~/.config/sysbridge/macros.json` (nombre, icono, `argv` fijo, confirmar sí/no); la
  extensión las ejecuta sin shell con `Gio.Subprocess`. Se editan en prefs. En el móvil: rejilla, mosaico de
  Ajustes rápidos y accesos directos.
- **Procesos**: cerrar un proceso de la lista de métricas con `SIGTERM`, confirmando y comprobando PID + hora de
  inicio para no matar un PID reutilizado.

## Fase 3 · Comunicación
- **Portapapeles sincronizado** (`clipboard_sync`, opcional): PC → móvil automático con
  `global.display.get_selection()` `owner-changed`; móvil → PC con mosaico/acción de notificación que abre una
  actividad transparente un instante (Android no deja leer en segundo plano). Anti-eco por id de evento,
  `EXTRA_IS_SENSITIVE` y no sincronizar lo que los gestores de contraseñas marcan como secreto.
- **SMS**: conversaciones (proveedor `Telephony`), enviar con `SmsManager`, aviso de SMS nuevo con respuesta en
  el PC. En el panel, sección «Mensajes» con lista de hilos y conversación (estilo Adwaita); MMS con imagen en un
  segundo corte. Permisos `READ_SMS`/`SEND_SMS`/`RECEIVE_SMS` (app instalada a mano: sin problema de Play).
- **Llamadas**: entrante con nombre y foto del contacto en GNOME; **Silenciar** (`silenceRinger`), **Colgar**
  (`endCall`, `ANSWER_PHONE_CALLS`), responder con SMS; pausa y **reanuda** solo lo que pausó (ya pausa hoy).
  Historial reciente y «Llamar» desde el PC (abre el marcador en el móvil).
- **Contactos**: solo lectura, para nombres y fotos en notificaciones, SMS y llamadas; caché en el panel.

## Fase 4 · Archivos y multimedia
- **Explorador del móvil en el panel** (`fs`): listar, miniaturas, descargar, subir, renombrar, borrar (a la
  papelera de MediaStore cuando se pueda), sobre la carpeta que el usuario elija con SAF o todo el
  almacenamiento con `MANAGE_EXTERNAL_STORAGE` si lo activa. Descarga = transferencia actual.
- **Fotos recientes** (`gallery`): rejilla de las últimas fotos/capturas con miniaturas; arrastrar desde el
  panel a cualquier app del PC.
- **Mejoras de transferencias**: carpetas (se envían como lista), varias en cola visibles, cancelar desde los dos
  lados, reanudar por desplazamiento, script de Nautilus «Enviar al móvil», arrastrar al indicador de la barra,
  carpeta de destino configurable en los dos lados, historial.
- **Cámara del móvil como webcam** (`camera`): CameraX → H.264 por el mismo canal de stream (`kind:"camera"`);
  el panel decodifica y escribe en `v4l2loopback` con `v4l2sink`. Opcional: `instalar.sh --webcam` instala
  `v4l2loopback-dkms` y su `modprobe`. Elegir cámara, resolución, linterna.

## Fase 5 · Automatización y sistema
- **Bloqueo por proximidad** (opcional): bloquear el PC si el móvil se desconecta más de N s, con gracia y
  aviso; nunca desbloquear por proximidad (eso sigue siendo la huella).
- **Varios PCs en el móvil**: `Prefs` pasa de un servidor a una lista; selector en la barra superior de la app;
  cada `Link` por PC. El daemon ya admite varios móviles: el panel y la extensión eligen cuál.
- **No molestar sincronizado** (opcional, en las dos direcciones) y silenciar notificaciones del móvil por app.
- **Widgets de Android** (Glance): estado del PC y acciones; accesos directos de la app; más mosaicos
  (Enviar portapapeles, Multimedia, Encender PC).
- **Historial** en los dos lados: transferencias, enlaces, órdenes.
- **Buscar el móvil** mejorado: linterna parpadeante y última posición conocida si el usuario lo permite.
- **Estado del móvil ampliado** en el panel/extensión: almacenamiento libre, señal, red, temperatura de batería.
- **CLI**: subórdenes para todo lo nuevo (`sysbridge sms`, `sysbridge espejo`, `sysbridge macro`…).

## Fase 6 · Calidad y distribución
- Pruebas: ampliar `tests/test_sysbridge.py` y `tools/fake_phone.py` (stream sintético con un `.h264` de
  prueba, entrada, SMS…); tests de `:core` para el framing; tests Python del panel (protocolo y geometría del
  acoplado); `tests/names.test.js` para lógica pura de la extensión.
- Paquete `.deb` (daemon + CLI + panel + extensión) y APK firmada de release; versión de protocolo en `welcome`.
- `README.md` y `docs/protocolo.md` al día en cada fase; eliminar `Plan-implementacion-Ubuntu-Android.md`
  cuando esta hoja de ruta lo sustituya.

---

## Orden y criterio de entrega

Fase 0 → Fase 1 (lo pedido como estrella) → 2 → 3 → 4 → 5 → 6. Cada fase se entrega en cortes verticales
(daemon + app + extensión/panel + protocolo + tests juntos), cada corte en su commit, sin romper móviles ni
daemons de la versión anterior.

## Ficheros clave
- Daemon: `daemon/sysbridge/server.py` (partir), `files.py` (patrón de tokens/canal de datos), `metrics.py`
  (añadir MAC para WoL), nuevos `streams.py`, `pc_input.py`, `sms.py`…
- Android: `core/Session.kt`, `core/Connection.kt`, `core/Files.kt` (canal de datos), `app/Link.kt`,
  `app/ui/Dashboard.kt` (partir), `AndroidManifest.xml` (servicios de proyección y accesibilidad, permisos),
  nuevos paquetes `mirror/`, `control/`, `sms/`, `ui/*`.
- Extensión: `extension.js` (partir), `lib/commands.js` (energía, MPRIS, macros, entrada virtual),
  `lib/files.js`, nuevos `lib/dock.js`, `lib/quickSettings.js`, `prefs.js`, `schemas/` (GSettings).
- Escritorio: nuevo `desktop/` (panel GTK4) y su instalación en `instalar.sh` / `desinstalar.sh`.

## Verificación
- Cada fase: `python3 -m unittest discover -s tests -v`, `./gradlew :core:test :app:assembleDebug :app:lintDebug`,
  `node tests/names.test.js`.
- Espejo: `fake_phone.py stream` con un vídeo de prueba contra el daemon de desarrollo para medir el relé y el
  panel sin móvil; luego en el móvil real: latencia (cronómetro en pantalla grabado en los dos lados), rotación,
  `FLAG_SECURE`, Detener, retirar permisos a mitad, PC bloqueado, Wi-Fi cortada.
- Control del PC: probar en una sesión GNOME real (no anidada: ver la nota del README sobre `lock`), teclas
  soltadas al cortar la red.
- Diseño: revisar la app en claro/oscuro, texto grande, TalkBack y tablet; la extensión y el panel en tema claro
  y oscuro.

## Al aprobar
Guardar esta hoja de ruta en `docs/superpowers/plans/2026-11-17-hoja-de-ruta.md`, escribir la spec de la
Fase 0 y empezar por el punto 1 (prueba en móvil real) o, si ya lo has probado, por la división del daemon.

---

## Estado al cerrar la hoja de ruta (2026-11-17, versión 0.9.0)

Las seis fases están hechas; cada una tiene su spec en `docs/superpowers/specs/` con cómo se probó.
`Plan-implementacion-Ubuntu-Android.md` (el plan anterior) se ha borrado: esta hoja de ruta lo sustituye.

| Fase | Spec |
|---|---|
| 0 · Cimientos | `2026-11-17-fase0-cimientos.md` |
| 1 · Espejo | `2026-11-17-espejo-design.md` |
| 2 · Control del PC | `2026-11-17-control-pc-design.md` |
| 3 · Comunicación | `2026-11-17-comunicacion-design.md` |
| 4 · Archivos y multimedia | `2026-11-17-archivos-multimedia-design.md` |
| 5 · Automatización | `2026-11-17-automatizacion-design.md` |
| 6 · Calidad y distribución | `2026-11-17-calidad-distribucion-design.md` |

Queda fuera, a propósito o por falta de móvil:
- **Fase 0, punto 1: probar en un móvil real.** Es lo primero que hay que hacer; todo lo de Android
  está compilado, con lint y capturas, pero sin ejecutar en un dispositivo.
- Llamadas (colgar, silenciar, historial): solo se hizo reanudar la música tras una llamada.
- Audio del móvil con la pantalla, MMS, reanudar transferencias, elegir carpeta de destino en el móvil,
  última posición al buscar el móvil.
