# Fase 4 · Archivos y multimedia

Fecha: 2026-11-17. Pablo pidió «Sí, Fase 4». Lo marcado *(mi decisión)* salió al diseñarlo.

## Objetivos

- **Explorador del móvil** en el panel: recorrer las carpetas del almacenamiento del móvil, ver
  miniaturas, **descargar** al PC, **renombrar** y **borrar** (con confirmación).
- **Fotos**: las últimas fotos y vídeos del móvil en una cuadrícula; tocar una la trae al PC y la abre.
- **La cámara del móvil como webcam** del PC: la imagen llega por el canal de stream de la fase 1
  (`kind: "camera"`) y el panel la pone en una cámara virtual (`v4l2loopback`) que ven Meet, Zoom,
  OBS, etc. El panel enseña también la vista previa.
- **Transferencias**: enviar **carpetas** enteras (CLI y panel), y **Enviar al móvil** desde el menú
  de Archivos (Nautilus).

## Fuera del alcance

- Reanudar transferencias cortadas y elegir carpeta de destino en el móvil (lo que llega del PC
  sigue yendo a `Download/SysBridge`).
- Arrastrar fotos del panel a otras apps (hay que traerlas primero; se abren en el PC).

## Lo que no puede pasar

- Que el PC vea archivos, fotos o la cámara sin que la persona lo active **en el móvil**: tres
  interruptores propios (apagados de serie) y los permisos de Android (acceso a todos los archivos,
  fotos y vídeos, cámara). Además, permisos por móvil en el PC: `phone_files`, `gallery`, `camera`.
- Salir del almacenamiento compartido: las rutas se resuelven (sin `..` ni enlaces) y tienen que
  quedar dentro de `/storage/emulated/0`. Nada de `Android/data` de otras apps.
- Borrar sin querer: el panel pide confirmación y dice que no hay papelera.
- Usar la cámara sin que se note: igual que la pantalla, aviso para aceptar (Android no deja abrirla
  desde segundo plano) y notificación fija con **Detener** mientras se usa.

## Protocolo

Peticiones nuevas por el canal `rpc` de la fase 3:

| método | params | data | permiso / capacidad |
|---|---|---|---|
| `fs_list` | `path` (relativa a la raíz; `""` = raíz) | `entries: [{name, dir, size, mtime, mime?}]`, carpetas primero | `phone_files` / `fs` |
| `fs_thumb` | `path` | `{jpeg: base64}` (≤ 64 KiB) | `phone_files` / `fs` |
| `fs_get` | `path` | `{}`: el móvil lo manda al PC con un `file_offer` normal | `phone_files` / `fs` |
| `fs_rename` | `path`, `name` (sin `/`) | `{path}` | `phone_files` / `fs` |
| `fs_delete` | `path` | `{}` (archivo o carpeta vacía) | `phone_files` / `fs` |
| `gallery_recent` | `limit?` (≤ 60), `before?` (ms) | `items: [{id, name, date, mime, size, video, thumb}]` | `gallery` / `gallery` |
| `gallery_get` | `id` | `{}` (llega con `file_offer`) | `gallery` / `gallery` |

`stream_open` admite `kind: "camera"` con `facing: "back"|"front"`; el móvil tiene que declarar
`camera`, y el PC el permiso `camera` para ese móvil. Mismos paquetes que la pantalla (`meta` con
`control: false`).

## Webcam en el PC

`./instalar.sh --webcam` instala `v4l2loopback-dkms` y deja configurado un dispositivo
`/dev/video42` llamado **SysBridge** (`exclusive_caps=1`, para que Chrome lo vea). El panel lo busca
por nombre; si no está, enseña solo la vista previa y explica cómo activarlo.
