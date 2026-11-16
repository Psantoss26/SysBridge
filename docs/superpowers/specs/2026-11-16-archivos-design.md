# Envío de archivos entre el móvil y el PC

Fecha: 2026-11-16. Aprobado por Pablo en la conversación («Sí, adelante»). Lo marcado *(mi decisión)*
salió después, al leer el código, y Pablo puede corregirlo.

## Para qué

Es lo último que falta de la fase 2. Pasar fotos, PDF o lo que sea entre el móvil y el PC sin cable,
ni nube, ni apps de terceros, por el mismo enlace cifrado y emparejado que ya existe.

## Objetivos

- **Móvil → PC**: desde *Compartir → Enviar al PC* de cualquier app, uno o varios archivos. Se guardan
  en la carpeta de descargas del usuario (XDG, hoy `~/Descargas`) y llega una notificación con
  **Abrir** y **Mostrar en la carpeta**.
- **PC → móvil**: menú de la barra superior **Enviar archivos…** o `sysbridge enviar-archivo <rutas…>`.
  Se guardan en `Download/SysBridge` (MediaStore), con notificación de progreso y, al acabar, **Abrir**.
- Sin confirmación al recibir: los dos lados son tuyos y están emparejados.
- Permiso nuevo `files` por móvil (activo por defecto), que se puede retirar como los demás.

## Fuera del alcance

- Carpetas enteras, reanudar una transferencia cortada y cola persistente entre reinicios.
- Envíos entre dos móviles, o a un PC no emparejado.
- Integración con Nautilus (*Enviar a SysBridge*). Se puede añadir luego con un script de Nautilus
  que llame a la CLI.

## Lo que no puede pasar

- Que un archivo a medias o corrupto aparezca con su nombre final.
- Que un archivo recibido sobrescriba otro.
- Que un nombre que llega del otro lado escriba fuera de la carpeta de destino (`../`, `/`, nombres
  ocultos o vacíos).
- Que el servicio pueda leer o escribir en la carpeta personal por su cuenta.

## Restricción que marca el cómo

`sysbridged` corre como el usuario `sysbridge`, con `ProtectHome=read-only`, y `/home/usuario` tiene
permisos 750. El servicio **no puede abrir** ni `~/Descargas` ni los archivos que el usuario quiere
enviar. Ese aislamiento es bueno y hay que conservarlo.

## Enfoques

1. **Pasar descriptores de archivo** *(mi decisión)*. Un proceso del usuario (la extensión o la CLI)
   abre el archivo y entrega el descriptor al servicio por un socket Unix nuevo,
   `/run/sysbridge/files.sock`, con `SCM_RIGHTS`. El servicio lee o escribe en ese archivo y en ningún
   otro. Los bytes no pasan por GNOME Shell y no hace falta cambiar permisos ni instalar nada.
   GJS lo permite: `GioUnix.FileDescriptorBased.get_fd()` sobre el flujo de `Gio.File.replace()`
   (comprobado en esta máquina) y `Gio.UnixConnection.send_fd()`. En Python, `socket.send_fds`.
2. **Reenviar los bytes por el socket de agentes**. Más simple de explicar, pero GNOME Shell tendría que
   escribir y leer archivos de varios GB en su bucle principal y el socket de agentes mezclaría JSON y
   binario.
3. **Carpeta intermedia compartida** (`/var/spool/sysbridge` con un grupo común). Hay que tocar grupos
   en el instalador, y cada archivo se copia dos veces porque `/var` y `/home` suelen estar en
   sistemas de archivos distintos.

## Diseño

### Conexión de datos (los dos sentidos)

Una conexión TLS nueva al puerto 52525 por transferencia, con el mismo certificado fijado. El móvil
siempre abre la conexión, porque el PC no puede conectar con el móvil.

```
móvil → PC   {"type":"file_data","id":"<transfer id>","token":"<token>"}\n
             después, según el sentido:
  subida     móvil → PC: <size bytes> {"sha256":"<hex>"}\n      PC → móvil: {"ok":true|false,"error"?}\n
  bajada     PC → móvil: <size bytes> {"sha256":"<hex>"}\n      móvil → PC: {"ok":true|false,"error"?}\n
```

- El token es aleatorio (32 bytes), de un solo uso, ligado al móvil que lo pidió y caduca a los 60 s si
  nadie abre la conexión. Lo acuerda la conexión principal, que ya está autenticada.
- El SHA-256 va **al final** para que quien envía lea el archivo una sola vez. Quien recibe lo calcula
  mientras escribe y compara tamaño y huella antes de publicar.
- Las transferencias van de una en una por móvil *(mi decisión)*: más simple, y con la Wi-Fi como
  límite no se gana nada en paralelo.

### Móvil → PC

```
móvil → PC (sesión)   file_offer {id, name, size, mime?}
PC → extensión        file_incoming {transfer_id, device_id, device, name, size}
extensión             crea ~/Descargas/.sysbridge-<id>.part, pasa su fd por files.sock
PC → móvil (sesión)   file_accept {id, token}   o   file_reject {id, error}
móvil                 abre la conexión de datos y envía los bytes
PC → extensión        file_done {transfer_id, ok, error?}
extensión             ok: renombra al nombre final libre («foto (1).jpg») y notifica
                      fallo: borra el .part
```

Errores de `file_reject`: `forbidden` (sin permiso `files`), `no_session` (no hay extensión),
`no_space` (lo comprueba la extensión con el espacio libre), `bad_args`, `busy`.

### PC → móvil

```
CLI o extensión → files.sock   fd del archivo + {"type":"send_file","name","device_id?"}
PC → móvil (sesión)            file_offer {id, name, size, mime, token}
móvil                          crea la entrada en MediaStore (IS_PENDING=1), abre la conexión de datos
PC → móvil                     bytes + sha256; el móvil contesta ok y publica (IS_PENDING=0)
PC → CLI/extensión             {"type":"send_file_result","ok","error?"} por files.sock
```

El móvil solo acepta ofertas de PC → móvil si declaró la capacidad `files` en `hello`. Si no,
`unsupported`, como pasa hoy con `share`.

### Nombres

Quien recibe sanea el nombre: se queda con el último componente, quita caracteres de control y `/`,
quita puntos iniciales, recorta a 200 bytes en UTF-8 respetando la extensión, y usa `archivo` si queda
vacío. Si el nombre existe, añade ` (1)`, ` (2)`… antes de la extensión. En el PC lo hace la extensión
justo al renombrar. En Android lo resuelve MediaStore, que ya añade el sufijo.

### Elegir archivos en el PC

**Enviar archivos…** abre `zenity --file-selection --multiple` *(mi decisión)*. Zenity viene con Ubuntu
y desde GNOME Shell no hay un selector de archivos propio. La extensión pasa las rutas elegidas al
mismo flujo que la CLI.

### Progreso

- PC → móvil: notificación de progreso en el móvil, y la CLI pinta un porcentaje con los eventos
  `send_file_progress` de `files.sock`.
- Móvil → PC: notificación de progreso en el móvil mientras envía. En el PC solo hay aviso al acabar.

### Permiso y capacidad

- Permiso `files` en `PERMISSIONS` del servicio, la CLI, la extensión y la app. Retirarlo rechaza las
  ofertas nuevas y corta las transferencias en curso de ese móvil.
- Capacidad `files` en el `welcome` del PC y en el `hello` del móvil.

## Lo que queda para quien lo construya

- Tamaño de los bloques y de los búferes, y cada cuánto se avisa del progreso.
- Si el móvil comprueba el espacio libre antes de aceptar (recomendable).
- Textos exactos de las notificaciones, en el estilo de las que ya existen.
