# Fase 5 · Automatización y sistema

Fecha: 2026-11-17. Pablo pidió «Sí, Fase 5». Lo marcado *(mi decisión)* salió al diseñarlo.

## Objetivos

- **Bloqueo por proximidad** (opcional, apagado de serie): si el móvil se desconecta y no vuelve en N
  segundos (30 de serie), el PC avisa y se bloquea a los 10 s salvo que se cancele. Nunca desbloquea:
  para eso está la huella.
- **No molestar sincronizado** (opcional, en los dos sentidos): el «No molestar» del móvil apaga los
  avisos emergentes de GNOME, y al revés.
- **Estado del móvil ampliado**: almacenamiento libre, temperatura de la batería, cobertura y si está
  en «No molestar», en el panel y en las preferencias.
- **Varios PCs en el móvil**: emparejar más de uno, elegir con cuál conectar y olvidar uno sin perder
  los demás.
- **Actividad en el móvil**: lista de lo que ha hecho el PC con el móvil (archivos, SMS mandados,
  pantalla, cámara, borrados…), para saber siempre qué ha pasado.
- **Buscar el móvil** con la linterna parpadeando además del sonido (se puede apagar).
- **Widget** de Android con el estado del PC y botones (bloquear, buscar, reproducir/pausar,
  portapapeles), **mosaicos** nuevos (Multimedia, Encender PC) y **accesos directos** de la app
  (Ratón y teclado, Presentación, Archivos).
- **CLI**: `sysbridge sms`, `sysbridge archivos`, `sysbridge traer`, `sysbridge pantalla`.

## Lo que no puede pasar

- Bloquear el PC por un corte breve de Wi-Fi: espera N segundos y luego da 10 s con **Cancelar**.
- Que el PC cambie el «No molestar» del móvil sin permiso: interruptor propio en la app (apagado) y
  el permiso «Acceso a No molestar» de Android.
- Que olvidar un PC borre las claves que usan los otros.

## Protocolo

- `phone_state` admite además `storage_free`, `storage_total` (bytes), `battery_temp` (°C),
  `signal` (0–4, red móvil) y `dnd` (bool). El daemon los guarda y los pasa en `status`.
- Nuevo agente → daemon `dnd {on}` (solo la extensión): el daemon lo manda como `dnd {on}` a los móviles
  que declaran la capacidad `dnd`.
