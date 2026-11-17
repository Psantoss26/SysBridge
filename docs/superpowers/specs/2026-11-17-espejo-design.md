# Fase 1 · El móvil en el PC: pantalla en directo y control

Fecha: 2026-11-17. Pablo eligió en la hoja de ruta: espejo **propio, sin ADB** (MediaProjection + H.264 por
el TLS emparejado, control con un servicio de accesibilidad) y **panel GTK 4 acoplado** al borde.
Lo marcado *(mi decisión)* salió al diseñarlo y Pablo puede corregirlo.

## Objetivos

- Desde el PC (panel, Ajustes rápidos o Super+Alt+P) se pide ver el móvil. El móvil pregunta y, si se
  acepta, su pantalla aparece en el panel con poco retraso (objetivo: < 150 ms en LAN a 1080p/30).
- Con el ratón y el teclado se maneja el móvil: tocar, mantener, arrastrar, rueda, Atrás/Inicio/
  Recientes, escribir texto y teclas especiales.
- El panel se acopla al borde derecho, encima de las ventanas, y se pliega.

## Fuera del alcance (cortes siguientes)

- Audio del móvil (AudioPlaybackCapture + Opus): el protocolo ya reserva el tipo de paquete.
- Cámara como webcam (fase 4): usará el mismo canal con `kind: "camera"`.
- Varios streams a la vez por móvil.

## Lo que no puede pasar

- Que el PC vea o toque el móvil sin que la persona lo acepte **en el móvil**. Android ya pide permiso
  en cada sesión de MediaProjection; además, la app tiene dos interruptores propios, **apagados por
  defecto**: «Permitir ver la pantalla desde el PC» y «Permitir controlarlo». El PC no puede activarlos.
- Que el móvil siga compartiendo sin que se note: notificación fija «El PC está viendo tu pantalla» con
  **Detener** mientras dure.
- Que una entrada se quede «pulsada» si se corta la conexión: al cerrarse el canal, el móvil cancela el
  gesto en curso.
- Que un panel lento atasque al móvil o al daemon: colas acotadas, se tiran fotogramas no clave.

## Protocolo

### En la sesión

```
PC → móvil   {"type":"stream_request","id":"<16 hex>","kind":"screen","token":"<43>",
              "max_size":1080,"fps":30,"bitrate":6000000}
móvil → PC   {"type":"stream_reject","id":"…","error":"denied|disabled|busy|unsupported|failed"}
PC → móvil   {"type":"stream_stop","id":"…"}        (el panel cerró, o se olvidó el móvil)
```

El móvil declara `screen` en las `capabilities` del `hello` si sabe hacerlo; el PC anuncia `streams`
en el `welcome`. `disabled` = la persona tiene apagado «Permitir ver la pantalla» en la app; `denied`
= rechazó el aviso o el diálogo de Android.

### Canal de datos

Si acepta, el móvil abre una conexión de datos en 60 s como mucho:

```
móvil → PC   {"type":"channel_open","kind":"stream","id":"…","token":"…"}
móvil → PC   paquetes binarios, sin fin:  tipo u8 | flags u8 | pts_us u64 | len u32 | datos   (big-endian)
PC → móvil   líneas JSON (entrada y control), en el otro sentido de la misma conexión
```

Tipos de paquete:

| tipo | datos |
|---|---|
| 0 `meta` | JSON UTF-8: `{"codec":"h264","width":…,"height":…,"control":true\|false,"secure":false}`. Va el primero, y otra vez si cambia algo (rotación, tamaño, el servicio de control se enciende o apaga). |
| 1 `video` | H.264 Annex-B (con start codes). `flags` bit 0 = fotograma clave, bit 1 = configuración (SPS/PPS). |
| 2 `audio` | reservado (Opus). El PC lo ignora por ahora. |

`len` ≤ 4 MiB; un paquete mayor o un tipo desconocido cierra el canal.

Del PC al móvil, por la misma conexión:

```
{"type":"input","kind":"down|move|up|cancel","x":0..1,"y":0..1}      un dedo; coordenadas normalizadas
{"type":"input","kind":"scroll","x":…,"y":…,"dx":-1..1,"dy":-1..1}   rueda (fracción de pantalla)
{"type":"input","kind":"key","key":"back|home|recents|notifications|quick_settings|lock|screenshot|enter|backspace|delete|tab|escape|left|right|up|down|power_dialog"}
{"type":"input","kind":"text","text":"…"}                          ≤ 1000 caracteres
{"type":"keyframe"}                                                pide un fotograma clave
{"type":"bitrate","bps":500000..20000000}
{"type":"stop"}
```

Las coordenadas son de 0 a 1 sobre la imagen que manda el móvil: girarlo o escalar no cambia nada.

### Socket del panel: `/run/sysbridge/stream.sock`

Mismo control de acceso que los otros (`SO_PEERCRED`: dueño y root). Una conexión = un stream.

```
panel → daemon  {"type":"stream_open","device_id":"…"?,"kind":"screen","max_size":1080,"fps":30,"bitrate":6000000}
daemon → panel  {"type":"stream_waiting"}            (pedido al móvil; espera a que lo acepten)
daemon → panel  {"type":"stream_started"}            y desde aquí, los paquetes binarios tal cual
                o {"type":"stream_error","error":"…"} y cierra
panel → daemon  las mismas líneas JSON de entrada que van al móvil (el daemon las valida y reenvía)
```

Errores: `bad_args`, `not_connected`, `ambiguous` (varios móviles y sin `device_id`), `unsupported` (el
móvil no declaró `screen`), `busy` (ya hay un stream con ese móvil), `timeout` (no abrió el canal en
60 s), o el `error` del `stream_reject`. Cerrar el socket del panel para el stream (`stream_stop`).

## Daemon (`daemon/sysbridge/streams.py`)

Una `Feature` con `channels = {"stream": …}`, `capabilities = ("streams",)`,
`phone_capabilities = ("screen",)`. Hace de relé: no decodifica. Cola hacia el panel acotada *(mi
decisión: 2 MiB en el búfer de escritura)*; por encima, tira los `video` no clave hasta el siguiente
clave y pide `keyframe` al móvil. `meta` y los clave nunca se tiran. La entrada del panel se valida
(campos, rangos, tamaño) antes de reenviarla. Al desconectarse el móvil, olvidarlo o pararse el
daemon, se cierra todo.

## Móvil

- `mirror/MirrorService`: servicio en primer plano de tipo `mediaProjection`. Crea un
  `VirtualDisplay` sobre la `Surface` de entrada de un `MediaCodec` H.264 (perfil baseline/main, baja
  latencia, `REPEAT_PREVIOUS_FRAME_AFTER` 100 ms, I-frame cada 2 s), escala al lado mayor = `max_size`.
  Detecta rotación (callback de pantalla) y rehace códec y VirtualDisplay, mandando `meta` nuevo.
- `mirror/ControlService`: `AccessibilityService` con `canPerformGestures`. Los gestos se construyen
  con `GestureDescription.StrokeDescription.continueStroke` para seguir el dedo en directo. Teclas:
  `performGlobalAction`; Intro/Retroceso/flechas/texto: `AccessibilityService.InputMethod` en Android 13+
  y `ACTION_SET_TEXT` en 11–12.
- Flujo: `stream_request` → si los interruptores lo permiten, notificación de alta prioridad «*PC*
  quiere ver tu pantalla» → `MirrorConsentActivity` (diálogo de MediaProjection) → servicio. Rechazar o
  cerrar → `stream_reject denied`.
- Ajustes: sección «Pantalla en el PC» con los dos interruptores y el estado del servicio de accesibilidad.

## PC

- **Panel**: página «Pantalla» con el vídeo (`appsrc ! h264parse ! decodebin ! gtk4paintablesink`,
  sin sincronizar con reloj), marco con la forma del móvil, botones Atrás/Inicio/Recientes y una barra
  fina (captura a `~/Imágenes`, girar no hace falta, calidad, detener). Estados: pidiendo, esperando al
  móvil, en directo, solo ver (sin control), error.
- **Acoplar** (`lib/dock.js` en la extensión): ventana del panel → arriba de todo, en todos los
  escritorios, pegada al borde derecho del área de trabajo, alto completo y ancho según la relación de
  aspecto del móvil (el panel la anuncia en el título de la ventana *(mi decisión)*: no hay otro canal
  barato entre una app y la extensión).

## Pruebas

- Python: relé completo con un móvil simulado que manda H.264 real generado con x264 (o paquetes
  sintéticos), validación de la entrada, cola llena, errores y cierre por cada lado.
- Kotlin `:core`: el canal de stream de la app contra el daemon real y un panel simulado en la JVM.
- Panel: la tubería GStreamer decodifica el H.264 de prueba (sin pantalla); el panel en el Shell anidado.
- Móvil real: lo que no se puede simular (MediaProjection, accesibilidad, latencia).

## Estado al terminar el primer corte (2026-11-17)

Hecho y probado en el PC:

| Parte | Dónde | Cómo se probó |
|---|---|---|
| Relé y `stream.sock` | `daemon/sysbridge/streams.py` | `tests/test_streams.py` (9): H.264 real de punta a punta, entrada validada, rechazo, errores, ocupado, tiempo agotado, panel que se va, móvil que se va, panel lento (tira y pide clave), token falso |
| Cliente del panel | `desktop/sysbridge_panel/stream.py` | `tests/test_panel_stream.py` (3) contra el daemon real, incluido parar antes de conectar |
| Vídeo y vista | `desktop/sysbridge_panel/video.py`, `screen.py` | GStreamer decodifica el clip por `appsrc` (VA-API y software); en el Shell anidado se ve el vídeo del móvil simulado |
| Acoplado y atajo | `extension/…/lib/dock.js` | Shell anidado: borde derecho, alto completo, encima y en todos los escritorios; el atajo pliega y despliega |
| Canal en la app | `android/core/…/Streams.kt` | `:core:test`: la app contra el daemon real y un panel en la JVM; validación de órdenes |
| Captura y control | `android/app/…/mirror/` | Compila, lint sin errores, capturas de Ajustes. **Sin probar en un móvil**: MediaProjection, codificador, gestos y teclado solo existen en Android de verdad |

Cambios respecto al diseño:

- El ancho del panel acoplado no sale de la relación de aspecto del móvil, sino del alto de la
  pantalla (46 %, entre 360 y 560 px) *(mi decisión)*: no hace falta canal entre el panel y la
  extensión, y el vídeo se ajusta dentro.
- El atajo pasa a **Super+Alt+P** (Super+P es de GNOME) y además **pliega** el panel (lo minimiza).
- Girar no reabre la proyección: se redimensiona la misma VirtualDisplay, porque Android 14 solo deja
  crear una por MediaProjection.
- La app siempre declara `screen`: si la persona no lo ha permitido, contesta `disabled` y el panel
  explica dónde activarlo, en vez de ocultar la opción.

Lo que hay que mirar en el móvil real: latencia (objetivo < 150 ms), arrastres largos (que los
trazos continuados no se corten), teclado en Android 11–12, giro, `FLAG_SECURE`, Detener, y que nada
se quede pulsado al cortar la Wi-Fi.
