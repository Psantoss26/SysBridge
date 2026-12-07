# SysBridge

Links an Android phone to an Ubuntu/GNOME PC over the local network (or Tailscale):

- **Live PC status on the phone**: CPU (per core), RAM, swap, disks, network, NVIDIA/AMD GPU,
  temperatures, top processes, the focused app and window title, and whether the session is locked.
- **Commands from the phone**: lock, suspend, notifications, open a link, send text to the
  clipboard, volume, "find my PC".
- **The phone as the PC's remote**: touchpad and keyboard (with shortcuts and F-keys), presenter
  remote (the volume buttons change slides), what is playing with cover, position and seek, power
  off/restart/hibernate/log out (10 s on the PC to cancel), **turn the PC on** with Wake-on-LAN,
  **macros** (fixed commands you define on the PC) and closing a process from the process list.
- **Phone notifications on the PC** (optional): they show up in GNOME's notification list, one
  entry per app, with their actions and quick replies; closing one on the PC closes it on the phone.
  An incoming call pauses whatever is playing on the PC, and when it ends only what was paused
  resumes.
- **SMS on the PC** (optional, off on the phone by default): the panel's **Mensajes** tab lists the
  phone's conversations, opens one, replies, and writes new messages (searching the phone's
  contacts). New SMS show up at once.
- **Clipboard sync** (optional): what you copy on the PC lands on the phone's clipboard
  (password-manager secrets are never sent). From the phone, the **Enviar portapapeles** tile or
  Share.
- **Automation** (optional, off by default): lock the PC when you walk away with the phone (after
  N seconds without it, a 10 s notice with **Cancelar**; it never unlocks), and Do Not Disturb at the
  same time on the PC and the phone.
- **Phone in Quick Settings**: a *Móviles* button with the battery and connection, and a menu to
  ring the phone, send it the clipboard (link or text) or files. The top bar shows the phone icon
  and battery only while a phone is connected. Notices when the phone reaches 80 % and 100 % while
  charging, and when it drops to 15 %.
- **Preferences** (Extensions → SysBridge, or *Ajustes de SysBridge* in the menu): QR pairing,
  rename or unpair each phone, its permissions, which phone apps may show notifications, banners
  on or off, automatic clipboard to the phone, the folder for received files, docking and the
  shortcut for the phone panel, and the **Macros** editor.
- **Files both ways**: share any files from the phone and they land in `~/Descargas`; send files from
  Quick Settings, the panel, the CLI or Nautilus (right click → Scripts → **Enviar al móvil**) and
  they land in the phone's `Download/SysBridge`. Whole folders work too. No cloud, no cable.
- **Browse the phone from the PC** (optional, off on the phone by default): the panel's **Archivos**
  tab walks the phone's storage with thumbnails, and fetches, renames or deletes files; **Fotos**
  shows the latest photos and videos and brings any of them to the PC.
- **The phone's camera as the PC's webcam** (optional): preview in the panel, and with
  `./instalar.sh --webcam` a virtual camera called **SysBridge** that Meet, Zoom or OBS can use.
- **The phone's screen on the PC, live, and control it** (no ADB, no cable): the desktop panel shows
  the phone's screen docked to the right edge of the desktop. Mouse and keyboard drive the phone:
  click to tap, drag to swipe, hold for a long press, wheel to scroll, right click = Back, middle
  click = Home, typing and Ctrl+V go to the focused field. The phone decides: two switches in the
  app, off by default, and Android asks every time sharing starts.
- **Desktop panel** (`sysbridge-panel`, *SysBridge* in the app grid, or Super+Alt+P to open/fold
  it): docked to the right edge, above other windows, on every workspace. Tab **Móvil**: battery
  and connection, ring it, send it the clipboard, send files by picking or dragging them onto the
  window (progress, cancel). Tab **Pantalla**: the live screen, with Back/Home/Recents, quality
  (720p, 1080p, 60 fps), screenshot to *Imágenes* and stop. Tab **Mensajes**: the phone's SMS. Tab
  **Archivos**: the phone's folders and photos. **Usar la cámara como webcam** (tab Móvil) opens the
  camera window. With several phones, a selector at the top. `sysbridge-panel --pantalla`,
  `--mensajes`, `--archivos` and `--webcam` open each part.
- **Unlock with the phone's fingerprint** (optional): the login/unlock screen asks the phone, which
  signs the request with a key that only works after a strong biometric check.

The Android app lives in `android/` (Android 11+). `tools/fake_phone.py` still works as a simulated
phone for testing the PC side.

## Architecture

```
 phone ──TLS :52525──▶ sysbridged (system service, user `sysbridge`)
                          ├── /run/sysbridge/agent.sock ◀── GNOME extension, `sysbridge` CLI (owner only)
                          ├── /run/sysbridge/files.sock ◀── same clients, passing open files (owner only)
                          └── /run/sysbridge/pam.sock   ◀── sysbridge-pam-auth (root only, from pam_exec)
```

| Part | Path in repo | Installed to |
| --- | --- | --- |
| Service (Python 3, asyncio) | `daemon/` | `/usr/lib/sysbridge/`, unit `sysbridged.service` |
| PAM helper | `pam/sysbridge-pam-auth` | `/usr/lib/sysbridge/sysbridge-pam-auth` |
| CLI | `cli/sysbridge` | `/usr/bin/sysbridge` |
| Desktop panel (Python, GTK 4, libadwaita) | `desktop/` | `/usr/lib/sysbridge/panel/`, `/usr/bin/sysbridge-panel` |
| GNOME Shell extension (49–51) | `extension/sysbridge@psantoss26/` | `~/.local/share/gnome-shell/extensions/` |
| mDNS announcement | `system/sysbridge.avahi.service` | `/etc/avahi/services/sysbridge.service` |

The wire protocol is in [docs/protocolo.md](docs/protocolo.md).

## Install

As a package (Ubuntu 25.10+ / GNOME 49+):

```bash
packaging/construir-deb.sh
```

```bash
sudo apt install ./dist/sysbridge_0.9.0_all.deb
```

The package sets you (the user running `sudo`) as the PC's owner, starts `sysbridged` and installs
the extension for everyone; turn it on with `gnome-extensions enable sysbridge@psantoss26` after
logging in again. Fingerprint unlock and the virtual webcam are not set up by the package: use the
two `instalar.sh` options below, or add the PAM line by hand. For *Enviar al móvil* in Nautilus,
link `/usr/share/sysbridge/nautilus-enviar-al-movil` into `~/.local/share/nautilus/scripts/`.
`sudo apt purge sysbridge` also deletes the PC identity and pairings.

From the source tree:

```bash
./instalar.sh
```

It asks for sudo, installs `python3-psutil`, `python3-cryptography` and `qrencode` if missing,
creates the `sysbridge` system user, starts `sysbridged`, opens port 52525/tcp in ufw (only if ufw is
active), publishes the mDNS service and installs the extension for your user. On Wayland, log out
and back in once so GNOME Shell sees the new extension.

To also enable fingerprint unlock (only useful once the app exists):

```bash
./instalar.sh --huella
```

This adds one line before `@include common-auth` in `/etc/pam.d/gdm-password` and keeps a copy in
`gdm-password.sysbridge-backup`.

To use the phone's camera as a webcam in other apps:

```bash
./instalar.sh --webcam
```

This installs `v4l2loopback-dkms` if needed and sets up `/dev/video42`, called **SysBridge**, loaded
at boot.

Uninstall with `./desinstalar.sh`. Add `--purgar` to also delete the PC identity and pairings.

## Use

- Quick Settings → **Móviles** → **Emparejar un móvil…** (or the preferences) shows the pairing QR. `sysbridge emparejar` does
  the same in the terminal.
- `sysbridge estado` lists the paired phones; `sysbridge buscar` rings them; `sysbridge olvidar <name|id>`
  unpairs one.
- `sysbridge enviar https://…` (or `sysbridge enviar some text`, or `echo … | sysbridge enviar`) sends a
  link or text to the phone. It arrives as a notification with **Abrir**/**Copiar**; nothing opens
  by itself. `--movil <name|id>` picks one phone when several are connected.
- `sysbridge enviar-archivo foto.jpg informe.pdf ~/Fotos/viaje` (or Quick Settings → **Móviles** →
  **Enviar archivos…**) sends files to the phone, one at a time, with progress; a folder sends all
  its files (no hidden ones, at most 1000). `--movil` works here too.
- Files shared from the phone are saved in your downloads folder (`~/Descargas`), or in the folder
  chosen in the preferences. A file never
  overwrites another (`foto (1).jpg`), and a half-received one stays hidden as `.sysbridge-*.part`
  until it is complete and checked. The notice has **Abrir** and **Mostrar en la carpeta**.
- `sysbridge permisos` shows what each phone may do; `sysbridge permisos power=no media=si --movil Pixel`
  changes it. Permissions: `power` (lock, suspend), `media` (media keys, volume), `share`
  (notifications, links, clipboard), `find` (find my PC), `notifications` (show the phone's
  notifications on the PC), `files` (send and receive files), `pc_input` (mouse and keyboard),
  `power_off` (power off, restart, hibernate, log out), `processes` (close a process), `macros`
  (run macros). All are on after pairing. The extension preferences have the same switches.
- Battery notices are set in `/etc/sysbridge/config.json`: `"battery_alerts": [80, 100]` (charging
  thresholds, `[]` to turn them off) and `"battery_low": 15` (`null` to turn it off). Restart
  `sysbridged` after changing them. Each notice fires once per charge cycle.
- `sysbridge sms` lists the phone's conversations, `sysbridge sms leer ID` shows one and
  `sysbridge sms enviar NÚMERO texto…` sends an SMS; `sysbridge archivos [RUTA]` lists a folder of the
  phone and `sysbridge traer RUTA` brings a file to your downloads; `sysbridge pantalla [mensajes|
  archivos|webcam]` opens the panel there.
- Logs: `journalctl -u sysbridged -f`.

### Phone

Build and install the app (needs USB or wireless debugging on the phone):

```bash
cd android && JAVA_HOME=/opt/android-studio/jbr ./gradlew installDebug
```

Open **SysBridge**, tap **Escanear el código** and scan the QR from Quick Settings (or tap **Copiar
enlace** on the PC and paste it). After that the app keeps the connection in a foreground service,
reconnects on its own (saved addresses first, then mDNS `_sysbridge._tcp`), and starts at boot.

The app has four sections (bottom bar on a phone, side rail on a tablet). It follows the phone's
language: Spanish by default, English when the phone is in English.

- **PC**: what the PC is doing right now (focused app and window title, or locked), and live CPU,
  RAM, GPU, network, disk and process figures, plus the computer's details. Metrics are only
  requested while this section is on screen.
- **Control**: **Ratón y teclado** (touchpad: one finger moves and taps to click, two fingers
  scroll or tap for a right click, hold and drag to drag; text, special keys, F1–F12 and shortcuts
  with Ctrl/Alt/Shift/Super) and **Presentación** (big next/previous, volume buttons change slides,
  start, blank, exit, a timer; the screen stays on). Lock, suspend (asks first), find PC; what is
  playing on the PC with cover, position, seek and player choice, plus volume; the phone's
  clipboard; the PC's **macros**; **Energía**: power off, restart, hibernate, log out (asks first;
  the PC waits 10 s so someone there can cancel). Actions the PC does not allow for this phone are
  hidden, and change as soon as the PC changes them.
- **PC**: when the PC cannot be reached and its MAC is known, **Encender el PC** sends a
  Wake-on-LAN packet. Tap a process in the list to close it (SIGTERM, only if it is still the same
  process).
- **Archivos**: **Elegir archivos** sends files to the PC's downloads folder; below, the files
  received from the PC (in `Download/SysBridge`), newest first, tap to open.
- **Ajustes → Pantalla en el PC**: *Permitir ver la pantalla desde el PC* and *Permitir
  controlarlo*, both off by default. Control also needs the **SysBridge: control desde el PC**
  accessibility service (the row opens Android's accessibility settings). When the PC asks, a
  notice says so; **Compartir** opens Android's screen-recording prompt. While sharing, an ongoing
  notification has **Detener**. Typing on the PC needs Android 13 or later for keys like Enter and
  arrows; on 11–12, text and Enter/Backspace work in most fields.
- **Ajustes**: the paired PC (name, user, address, status, fingerprint unlock). **Añadir otro PC**
  pairs more than one (opening another pairing link works too); with several, tap one to switch (the
  phone talks to one at a time). **Olvidar este PC** unpairs it on both sides; the phone's keys are
  only deleted with the last PC. Also: the permissions the app needs, each with why and whether it
  is granted (tap to change it); **Actividad**, everything the PC has done with the phone (files,
  links, SMS sent, renames and deletions, screen, camera, unlocks); how long and how loud the phone
  rings when the PC looks for it (5–120 s, 30 by default), with the flashlight blinking (optional)
  and a test button.
- If a permission the connection needs is missing (notifications, running in the background), the
  PC section says so and **Revisar** opens the list.
- **Ajustes → Archivos, fotos y cámara**: *Archivos del móvil en el PC* (Android asks for "All files
  access"; the PC never sees other apps' private `Android/data`), *Fotos en el PC* (photos and
  videos; on Android 14 you may allow only some) and *Cámara como webcam del PC* (a notice to accept
  each time, and an ongoing notification with **Detener**). All off by default.
- **Ajustes → Comunicación**: *Mensajes en el PC* and *Contactos en el PC* (off by default; switching
  them on asks for Android's SMS or contacts permission), *Recibir el portapapeles del PC* and *No
  molestar a la vez con el PC* (Android asks for "Do Not Disturb access").
- Home screen **widget**: the PC, whether it is connected, and buttons to lock, find it, play/pause
  and send the clipboard. Long-press the app icon for **Ratón y teclado**, **Presentación** and
  **Archivos**.
- Quick Settings tiles: **Bloquear PC**, **Buscar PC**, **Reproducir/pausar en el PC**, **Encender el
  PC** (Wake-on-LAN) and **Enviar portapapeles** (Android only lets
  an app read the clipboard while it is in front, so the tile opens an invisible screen for an
  instant).
- Share sheet → **Enviar al PC**: a link opens in the PC's browser; other text goes to its clipboard.
  Files (one or several, from any app) go to the PC's downloads folder, with a progress notification.
- Files sent from the PC are saved in `Download/SysBridge`, with progress while they arrive and
  **Abrir** when they are done.
- Links and text sent from the PC arrive as a notification: **Abrir**/**Copiar** for a link,
  **Copiar**/**Compartir** for text.
- When the PC rings the phone, it plays the alarm tone even in silent mode.
- If the connection drops, the top of the screen and the persistent notification say
  **Reconectando…**. A command cut off by a reconnect is resent once with the same id, and the PC
  does not run it twice.
- Phone notifications on the PC: in **Ajustes**, tap *Notificaciones del móvil en el PC* and allow
  **SysBridge** in Android's notification access settings. Ongoing notifications (music,
  downloads, navigation) are not sent; calls are. On the PC, a click hides a notification there
  only; closing it (×, or *Clear all*) also clears it on the phone. Actions run on the phone, and
  actions with a reply open a text box on the PC.

Allow the app to run unrestricted in the background (**Ajustes** → *Funcionar en segundo plano*), or
Android may drop the connection while the screen is off.

## Security model

- **Pairing** needs physical access to the PC: a single-use token in the QR that lasts 5 minutes.
  The QR also carries the SHA-256 of the PC's TLS certificate, and the phone pins it, so there is
  no trust-on-first-use.
- **Phone identity**: every connection answers a fresh challenge signed by a hardware-backed key
  (Android Keystore). Repeated failures from one address are rate limited.
- **Unlock** uses a second key that the Keystore only unlocks after a strong biometric, for every
  use. The PC sends a nonce bound to the request id, user and server id. A stolen identity key
  cannot unlock, and a replayed approval is rejected.
- PAM falls back to the password whenever the phone is not connected (instantly), denies the
  request, or does not answer within 20 s. The service runs as an unprivileged user with systemd
  sandboxing, and the PAM socket accepts only root.
- **Commands** that act on the desktop (opening links, clipboard) are refused while the session is
  locked. Only `http`/`https` links are opened.
- **Screen**: the phone shares only after the person allows it in the app *and* accepts Android's
  prompt for that session; an ongoing notification says it is being shared, with **Detener**.
  Control needs a second switch and the accessibility service, which acts only while a stream is
  live. The PC service relays the video without decoding it and validates every input message;
  when the stream ends, any finger still "down" is lifted. Apps that block screenshots
  (`FLAG_SECURE`, e.g. banking) show up black.
- **Phone files, photos and camera**: each needs its switch on the phone, Android's permission and
  the PC permission (`phone_files`, `gallery`, `camera`). Paths are relative to the shared storage and
  checked again on the phone after resolving links. Deleting asks first on the PC; there is no trash.
- **SMS and contacts**: the PC only gets them if the phone has *Mensajes en el PC* / *Contactos en el
  PC* on, Android's permission is granted, and the PC has the `sms` / `contacts` permission for that
  phone. The clipboard sent from the PC skips anything marked as a password-manager secret.
- **Mouse, keyboard and power**: nothing is typed or clicked while the session is locked; when the
  phone disconnects or loses the permission, every key and button it held is released. Power
  actions show a 10 s notice on the PC with **Cancelar**. Macros are fixed `argv` lists in
  `~/.config/sysbridge/macros.json` (edit them in the preferences), run without a shell; the phone
  only knows their names. Closing a process needs its PID, name and start time to match, and only
  applies to your own processes.
- **Files**: the service still cannot open anything in your home folder. The extension or the CLI
  opens each file and hands the open descriptor to the service over `files.sock`. Names coming from
  the other side are stripped of paths, control characters and leading dots. Every file is checked
  with SHA-256 before it gets its final name.

Things to know:

- With fingerprint login at boot (not unlock), GNOME Keyring stays locked because it never gets a
  password. Unlocking an already open session is not affected.
- While a phone is connected, the password box appears only after the phone answers or the 20 s
  run out. Tap "deny" on the phone to go to the password at once.
- The focused window title goes to the paired phone. Titles can include document names or
  e-mail subjects.

## Development

```bash
python3 -m unittest discover -s tests -v           # 91 tests: end-to-end with a simulated phone, streams, control, messages, files, CLI, and the panel
python3 daemon/sysbridged --owner "$USER" --config /dev/null --dev \
    --state-dir /tmp/sysbridge-state --runtime-dir "$XDG_RUNTIME_DIR/sysbridge-dev" --port 52626
SYSBRIDGE_RUNTIME_DIR="$XDG_RUNTIME_DIR/sysbridge-dev" cli/sysbridge emparejar
tools/fake_phone.py pair 'sysbridge://pair?…'          # then: fake_phone.py run | command notify '{"title":"Hi"}'
```

The daemon is split by feature. `server.py` only holds what is shared: phone state, permissions,
unpairing and the sockets. Each feature (`commands.py`, `notifications.py`, `files.py`, `unlock.py`,
`telemetry.py`…) is a `Feature` (`feature.py`) that lists the message types it handles and reacts to
phones connecting, disconnecting, being forgotten or changing permissions. To add one, write the
module and add it to `Daemon.features`.

Android (`android/`): `:core` is the protocol in plain Kotlin, tested on the PC against the real
dev daemon; `:app` is the Compose app.

```bash
cd android
JAVA_HOME=/opt/android-studio/jbr ./gradlew :core:test            # pairs and talks to a dev sysbridged
JAVA_HOME=/opt/android-studio/jbr ./gradlew :app:assembleDebug :app:lintDebug
JAVA_HOME=/opt/android-studio/jbr ./gradlew :app:recordRoborazziDebug  # screenshots of every screen
```

`JAVA_HOME` is any JDK 17+ (Android Studio's `jbr`, or the one IntelliJ keeps in `~/.jdks`). The
screenshot tests render the screens on the PC with Robolectric (light and dark, Spanish and English,
a small phone) into `app/build/outputs/roborazzi/`; `verifyRoborazziDebug` fails if one changes.

The extension and the panel read `SYSBRIDGE_RUNTIME_DIR` too. Run the panel from the repo with
`SYSBRIDGE_RUNTIME_DIR="$XDG_RUNTIME_DIR/sysbridge-dev" desktop/sysbridge-panel`. Keep the runtime dir path short, because Unix socket
paths are limited to 108 bytes.

Release builds:

```bash
tools/crear-clave-apk.sh                     # once: signing key + android/keystore.properties (never committed)
cd android && ./gradlew :app:assembleRelease # app/build/outputs/apk/release/app-release.apk, shrunk with R8
packaging/construir-deb.sh                   # dist/sysbridge_<version>_all.deb, no sudo needed
```

Keep a copy of the signing key: without it, a new APK can't be installed over the old one. In CI the
key can come from `SYSBRIDGE_KEYSTORE`, `SYSBRIDGE_KEYSTORE_PASSWORD`, `SYSBRIDGE_KEY_ALIAS` and
`SYSBRIDGE_KEY_PASSWORD`; without a key the release APK is left unsigned.

GitHub Actions (`.github/workflows/ci.yml`) runs the Python tests, the gjs test, the Android build,
lint, unit and screenshot tests, and builds the `.deb`, on every push to `main` and every pull
request. The APK, screenshots and `.deb` are kept as artifacts.

`tools/probar-extension/probar.sh` runs the extension, its preferences and the panel in a headless
nested GNOME Shell with a dev daemon and two simulated phones, and leaves screenshots. It keeps its
own dconf, data and runtime dir, so it does not touch your session's settings or extensions.

Don't test the `lock` command in a headless or nested GNOME Shell. Shell sessions started that
way attach to your real logind session, so locking one sets `LockedHint` on your real session.
Undo it with
`busctl call org.freedesktop.login1 /org/freedesktop/login1/session/auto org.freedesktop.login1.Session SetLockedHint b false`.

## Roadmap

The full plan is in [docs/superpowers/plans/2026-11-17-hoja-de-ruta.md](docs/superpowers/plans/2026-11-17-hoja-de-ruta.md)
(in Spanish). In short:

All six phases are built (see [CHANGELOG.md](CHANGELOG.md)). What is left:

- **Test the app on a real phone.** Nothing on the Android side has run on a device yet: screen and
  camera sharing, accessibility control, SMS, files, widget, tiles, Do Not Disturb, reconnection
  with the screen off and Doze. Expect fixes from this.
- **Next features**: the phone's audio with its screen, MMS (pictures), resuming cut transfers,
  choosing the destination folder on the phone.

The Jarvis integration (metrics and approvals for the Jarvis agent) is still a later idea.

## License

[MIT](LICENSE)
