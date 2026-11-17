# Fase 3 · Comunicación: portapapeles, SMS, llamadas y contactos

Fecha: 2026-11-17. Pablo pidió «Sí, Fase 3». Lo marcado *(mi decisión)* salió al diseñarlo.

## Objetivos

- **Portapapeles sincronizado**: lo que copias en el PC aparece en el portapapeles del móvil sin hacer
  nada (opcional, apagado de serie). Del móvil al PC, un toque: mosaico de Ajustes rápidos **Enviar
  portapapeles** (Android no deja leer el portapapeles en segundo plano), además de Compartir.
- **SMS en el PC**: la pestaña **Mensajes** del panel lista las conversaciones, abre una y deja
  contestar o escribir un mensaje nuevo (buscando en los contactos). Los SMS nuevos aparecen al momento.
- **Llamadas**: ya llegan al PC como notificación (con Contestar/Rechazar, que vienen de la app de
  teléfono) y pausan la música; ahora, al acabar la llamada, se **reanuda solo lo que se pausó**.
- **Contactos**: solo lectura, para poner nombre a las conversaciones y buscar a quién escribir.

## Lo que no puede pasar

- Que el móvil enseñe SMS o contactos sin que la persona lo active **en el móvil** (dos interruptores
  propios, apagados de serie, más el permiso de Android). El PC tiene además sus permisos por móvil
  (`sms`, `contacts`, `clipboard_sync`).
- Que se sincronicen contraseñas: lo que un gestor de contraseñas marca como secreto
  (`x-kde-passwordManagerHint`) no se manda.
- Ecos: lo que llega del móvil no se vuelve a mandar al móvil.
- Que un SMS se mande dos veces por un reenvío tras reconectar: las peticiones llevan id y el móvil
  recuerda las últimas.

## Protocolo

### Petición y respuesta PC → móvil (genérico)

Lo usan el panel y, más adelante, el explorador de archivos y la galería (fase 4).

```
agente → daemon  {"type":"phone_request","rid":"<id del agente>","device_id":"…"?,"method":"sms_threads","params":{…}}
daemon → móvil   {"type":"rpc","id":"<16 hex>","method":"sms_threads","params":{…}}
móvil → daemon   {"type":"rpc_result","id":"…","ok":true,"data":{…}}  |  {"…","ok":false,"error":"…"}
daemon → agente  {"type":"phone_response","rid":"…","ok":…,"data"|"error"}
```

Métodos, su permiso en el PC y la capacidad que tiene que declarar el móvil:

| método | params | data | permiso / capacidad |
|---|---|---|---|
| `sms_threads` | `limit?` (≤ 100) | `threads: [{thread_id, address, name?, snippet, date, unread, sent}]` | `sms` / `sms` |
| `sms_messages` | `thread_id`, `before?` (ms), `limit?` (≤ 200) | `messages: [{id, address, body, date, out, read}]` (viejo → nuevo) | `sms` / `sms` |
| `sms_send` | `address`, `body` (≤ 2000) | `{}` | `sms` / `sms` |
| `contacts_search` | `query` (1–60) | `contacts: [{name, numbers: [..]}]` (≤ 20) | `contacts` / `contacts` |

Errores: `not_connected`, `ambiguous`, `unsupported` (el móvil no declara la capacidad), `forbidden`
(permiso del PC), `disabled` (apagado en el móvil), `no_permission` (falta el permiso de Android),
`timeout` (15 s), `bad_args`, `failed`.

### Eventos del móvil

```
móvil → PC  {"type":"phone_event","event":"sms_received","data":{thread_id, address, name?, body, date}}
```

El daemon lo reenvía a los agentes como `phone_event {device_id, device, event, data}` si el móvil
tiene el permiso del PC correspondiente (`sms`).

### Portapapeles

```
agente (extensión) → daemon  {"type":"clipboard","text":"…"}               (≤ 100 000 caracteres)
daemon → móviles             {"type":"clipboard","text":"…"}               con permiso clipboard_sync y capacidad clipboard
```

Del móvil al PC se usa la orden de siempre, `clipboard_set`. La extensión recuerda lo último que llegó
del móvil para no devolverlo.

## Dónde va cada cosa

- Daemon: `rpc.py` (peticiones, eventos), `clipboard.py`, `permissions.py` (`sms`, `contacts`,
  `clipboard_sync`).
- Extensión: `lib/clipboard.js` (vigila la selección de GNOME), reanudar tras llamada en
  `lib/notifications.js`, ajuste **Portapapeles automático** en preferencias.
- App: `comm/Sms.kt`, `comm/Contacts.kt`, `comm/Rpc.kt`, receptor de SMS, mosaico **Enviar
  portapapeles**, sección **Comunicación** en Ajustes.
- Panel: pestaña **Mensajes** (`desktop/sysbridge_panel/messages.py`).
