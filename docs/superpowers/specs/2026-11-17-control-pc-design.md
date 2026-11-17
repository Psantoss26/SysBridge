# Fase 2 · Controlar el PC desde el móvil

Fecha: 2026-11-17. Parte de la [hoja de ruta](../plans/2026-11-17-hoja-de-ruta.md); Pablo pidió «Sigue con
la Fase 2». Lo marcado *(mi decisión)* salió al diseñarlo.

## Objetivos

- **Touchpad y teclado**: el móvil como ratón (mover, clic, clic derecho, arrastrar, desplazar con dos
  dedos) y teclado (texto, teclas especiales y combinaciones con Ctrl/Alt/Mayús/Super).
- **Multimedia completo**: qué suena (título, artista, carátula, posición), reproducir/pausar,
  anterior/siguiente y saltar a un punto, eligiendo reproductor si hay varios.
- **Presentaciones**: siguiente/anterior grandes, con los botones de volumen del móvil, empezar (F5),
  pantalla en negro (B), salir (Esc) y un cronómetro.
- **Energía**: apagar, reiniciar, hibernar y cerrar sesión, con confirmación en el móvil y 10 s en el PC
  para cancelar.
- **Encender el PC (Wake-on-LAN)** desde el móvil cuando está apagado o suspendido.
- **Macros**: órdenes fijas definidas en el PC (`~/.config/sysbridge/macros.json`), que el móvil lanza
  con un botón.
- **Cerrar un proceso** de la lista de procesos (SIGTERM, comprobando que es el mismo).

## Lo que no puede pasar

- Escribir o mover el ratón con la **sesión bloqueada**: se descarta (en el daemon y en la extensión).
- Teclas o botones que se quedan pulsados si se corta la conexión: al desconectarse el móvil, o al
  retirarle el permiso, el daemon manda `release` y la extensión suelta todo.
- Apagar sin querer: confirmación en el móvil y aviso de 10 s en el PC con **Cancelar**.
- Ejecutar algo que el dueño no haya definido: las macros son `argv` fijos de un archivo del usuario,
  sin shell, y el móvil solo manda el `id`.
- Matar el proceso equivocado: el móvil manda `pid`, nombre y hora de inicio; si no coinciden (PID
  reutilizado), no se hace. Solo procesos del propio usuario, nunca GNOME Shell.

## Permisos nuevos (por móvil, como los demás)

| permiso | qué permite |
|---|---|
| `pc_input` | ratón y teclado (`pc_input`) |
| `power_off` | `power` (apagar, reiniciar, hibernar, cerrar sesión) |
| `processes` | `process_kill` |
| `macros` | `macro_run`, y recibir la lista |

Vienen permitidos tras emparejar, como los existentes *(mi decisión: la regla del proyecto es «todo
permitido y se retira por separado»)*.

## Protocolo

### Órdenes nuevas (con `command_result`, deduplicadas)

```
power         {action: "poweroff|reboot|hibernate|logout"}          → data {delay: 10}
media         {key: "play_pause|play|pause|next|previous|seek", position?: µs, player?: "…"}
process_kill  {pid, name, started}                                   (started: Unix time de inicio)
macro_run     {id}
```

Errores nuevos: `busy` (ya hay un apagado en cuenta atrás), `not_same_process`, `not_allowed`
(proceso de otro usuario o protegido), `unknown_macro`.

### Ratón y teclado (sin respuesta, muchos por segundo)

```
→ {"type":"pc_input","kind":"move","dx":-2000..2000,"dy":…}               píxeles relativos
→ {"type":"pc_input","kind":"button","button":"left|right|middle","state":"down|up|click"}
→ {"type":"pc_input","kind":"scroll","dx":-50..50,"dy":-50..50}            desplazamiento suave
→ {"type":"pc_input","kind":"key","key":"<nombre>","mods":["ctrl","alt","shift","super"]}
→ {"type":"pc_input","kind":"text","text":"…"}                             1–1000 caracteres
```

`key` admite: `Escape Tab Return BackSpace Delete Insert Home End Page_Up Page_Down Left Right Up Down
space Print F1…F12` o un solo carácter (para Ctrl+C, etc.). El daemon valida, descarta si falta el
permiso o la sesión está bloqueada, y lo pasa a la extensión tal cual. Al desconectarse el móvil (o
perder el permiso) manda `{"type":"pc_input","kind":"release"}`.

### Multimedia

El móvil se suscribe con `subscribe {topics: ["media"]}` (como las métricas). Mientras haya alguien
suscrito, el daemon pide a la extensión `media_watch {on: true}`; la extensión manda `media_state`
cuando cambia algo y el daemon lo reenvía a los suscritos con permiso `media`:

```
← {"type":"media_state","players":[{"id":"spotify","name":"Spotify"}],
   "active":{"player":"spotify","title":"…","artist":"…","album":"…","art":"<JPEG base64 ≤ 96 KiB>"?,
             "length":µs,"position":µs,"playing":true,"can_seek":true,"can_next":true,"can_prev":true}|null}
```

### Macros

La extensión lee `~/.config/sysbridge/macros.json`:

```json
[{"id": "vscode", "name": "Abrir VS Code", "icon": "code", "argv": ["code"], "confirm": false}]
```

y manda al daemon `macros {macros: [{id, name, icon, confirm}]}` (sin `argv`: no sale del PC). El
daemon la reenvía a los móviles con permiso `macros` (tras el `welcome` y cuando cambia).

### Wake-on-LAN

El `welcome` lleva en `server.wol` las interfaces físicas: `[{"mac":"aa:bb:…","broadcast":"192.168.1.255"}]`.
La app las guarda y, sin conexión, ofrece **Encender el PC**: paquete mágico UDP al puerto 9, a la
difusión de cada red y a 255.255.255.255. Funciona si la tarjeta y la BIOS lo tienen activado.

## Dónde va cada cosa

- Daemon: `permissions.py` (permisos y acciones nuevas), `pc_input.py` (validación y reenvío, release),
  `media.py` (suscripción y reenvío), `macros.py` (lista), `metrics.py` (`wol`, `started` en procesos).
- Extensión: `lib/input.js` (dispositivos virtuales de Clutter), `lib/media.js` (MPRIS),
  `lib/power.js` (aviso de 10 s y logind/SessionManager), `lib/macros.js`, y `process_kill` en
  `commands.js`; prefs: editor de macros.
- App: Control → **Touchpad**, **Presentación**, **Energía**, **Macros** y la tarjeta de multimedia
  con carátula; PC → **Encender el PC** sin conexión y cerrar procesos.

## Estado al terminar (2026-11-17)

| Parte | Cómo se probó |
|---|---|
| Daemon (`pc_input.py`, `media.py`, `macros.py`, permisos, `wol`, `started`) | `tests/test_control.py` (7): validación y descarte con la sesión bloqueada o sin permiso, `release` al desconectarse y al retirar el permiso, multimedia solo con suscriptores y caché para el que llega tarde, macros sin `argv`, permisos de las órdenes nuevas, `wol` y `started` |
| Extensión | GNOME Shell 50 anidado contra la extensión de verdad (`SB_FASE2=1 tools/probar-extension/probar.sh`): el puntero se mueve con el móvil (+200,+150); llega `media_state`; la macro deja su archivo; un proceso con otra hora de inicio no se toca y el bueno se cierra; apagar se programa, responde `busy` si ya hay uno y se cancela. La ejecución de apagar está sustituida en la prueba: el Shell anidado usa el bus del sistema real |
| App | `:core:test` (MediaState, WakeOnLan, PcInput); compila, lint sin errores; capturas de Control, multimedia, touchpad, presentación y PC sin conexión con «Encender el PC» |

Fallos que salieron al probar y ya están corregidos: el éxito de una macro llegaba como
`unknown_macro` (`null ?? …`), `global.get_pid` no existe en GNOME 50, y el mando de presentaciones
pedía el foco antes de que existiera su contenido (habría cerrado la app).

Cambios respecto al diseño: `power` no espera a la cuenta atrás (las órdenes caducan a los 10 s):
responde en cuanto la programa, y si ya hay una, `busy`; cancelar se hace en el PC. Sin `cancelled`.

Falta en el móvil real: sensación del touchpad (velocidad, pulsación larga, desplazamiento con dos
dedos), teclas de volumen en el mando, Wake-on-LAN (depende de la BIOS y la tarjeta) y la carátula de
reproductores que la dan por `https://` (no se descarga: solo carátulas locales).
