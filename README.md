# Enlace

Links an Android phone to an Ubuntu/GNOME PC over the local network (or Tailscale):

- **Live PC status on the phone**: CPU (per core), RAM, swap, disks, network, NVIDIA/AMD GPU,
  temperatures, top processes, the focused app and window title, and whether the session is locked.
- **Commands from the phone**: lock, suspend, notifications, open a link, send text to the
  clipboard, media keys (MPRIS), volume, "find my PC".
- **Phone notifications on the PC** (optional): they show up in GNOME's notification list, one
  entry per app, with their actions and quick replies; closing one on the PC closes it on the phone.
  An incoming call pauses whatever is playing on the PC.
- **Phone in the top bar**: battery and connection, ring the phone, send it the clipboard (link or
  text), per-phone permissions, QR pairing, unpair. Notices when the phone reaches 80 % and 100 %
  while charging, and when it drops to 15 %.
- **Unlock with the phone's fingerprint** (optional): the login/unlock screen asks the phone, which
  signs the request with a key that only works after a strong biometric check.

The Android app lives in `android/` (Android 11+). `tools/fake_phone.py` still works as a simulated
phone for testing the PC side.

## Architecture

```
 phone ──TLS :52525──▶ enlaced (system service, user `enlace`)
                          ├── /run/enlace/agent.sock ◀── GNOME extension, `enlace` CLI (owner only)
                          └── /run/enlace/pam.sock   ◀── enlace-pam-auth (root only, from pam_exec)
```

| Part | Path in repo | Installed to |
| --- | --- | --- |
| Service (Python 3, asyncio) | `daemon/` | `/usr/lib/enlace/`, unit `enlaced.service` |
| PAM helper | `pam/enlace-pam-auth` | `/usr/lib/enlace/enlace-pam-auth` |
| CLI | `cli/enlace` | `/usr/bin/enlace` |
| GNOME Shell extension (49–51) | `extension/enlace@psantoss26/` | `~/.local/share/gnome-shell/extensions/` |
| mDNS announcement | `system/enlace.avahi.service` | `/etc/avahi/services/enlace.service` |

The wire protocol is in [docs/protocolo.md](docs/protocolo.md).

## Install

```bash
./instalar.sh
```

It asks for sudo, installs `python3-psutil`, `python3-cryptography` and `qrencode` if missing,
creates the `enlace` system user, starts `enlaced`, opens port 52525/tcp in ufw (only if ufw is
active), publishes the mDNS service and installs the extension for your user. On Wayland, log out
and back in once so GNOME Shell sees the new extension.

To also enable fingerprint unlock (only useful once the app exists):

```bash
./instalar.sh --huella
```

This adds one line before `@include common-auth` in `/etc/pam.d/gdm-password` and keeps a copy in
`gdm-password.enlace-backup`.

Uninstall with `./desinstalar.sh`. Add `--purgar` to also delete the PC identity and pairings.

## Use

- Top bar → phone icon → **Emparejar un móvil…** shows the pairing QR. `enlace emparejar` does
  the same in the terminal.
- `enlace estado` lists the paired phones; `enlace buscar` rings them; `enlace olvidar <name|id>`
  unpairs one.
- `enlace enviar https://…` (or `enlace enviar some text`, or `echo … | enlace enviar`) sends a
  link or text to the phone. It arrives as a notification with **Abrir**/**Copiar**; nothing opens
  by itself. `--movil <name|id>` picks one phone when several are connected.
- `enlace permisos` shows what each phone may do; `enlace permisos power=no media=si --movil Pixel`
  changes it. Permissions: `power` (lock, suspend), `media` (media keys, volume), `share`
  (notifications, links, clipboard), `find` (find my PC), `notifications` (show the phone's
  notifications on the PC). The extension menu has the same switches.
- Battery notices are set in `/etc/enlace/config.json`: `"battery_alerts": [80, 100]` (charging
  thresholds, `[]` to turn them off) and `"battery_low": 15` (`null` to turn it off). Restart
  `enlaced` after changing them. Each notice fires once per charge cycle.
- Logs: `journalctl -u enlaced -f`.

### Phone

Build and install the app (needs USB or wireless debugging on the phone):

```bash
cd android && JAVA_HOME=/opt/android-studio/jbr ./gradlew installDebug
```

Open **Enlace**, tap **Escanear el código** and scan the QR from the top bar (or tap **Copiar
enlace** on the PC and paste it). After that the app keeps the connection in a foreground service,
reconnects on its own (saved addresses first, then mDNS `_enlace._tcp`), and starts at boot.

- Dashboard: what the PC is doing right now, actions (lock, suspend, find PC, send the phone's
  clipboard, media and volume), and live CPU, RAM, GPU, network, disk and process figures. Metrics
  are only requested while the dashboard is on screen.
- Quick Settings tiles: **Bloquear PC** and **Buscar PC**.
- Actions the PC does not allow for this phone are hidden, and change as soon as the PC changes them.
- Share sheet → **Enviar al PC**: a link opens in the PC's browser; other text goes to its clipboard.
- Links and text sent from the PC arrive as a notification: **Abrir**/**Copiar** for a link,
  **Copiar**/**Compartir** for text.
- When the PC rings the phone, it plays the alarm tone even in silent mode. ⋮ → **Sonido al buscar
  el móvil** sets how long (5–120 s, 30 by default) and how loud, with a test button.
- If the connection drops, the dashboard and the persistent notification say **Reconectando…**.
  A command cut off by a reconnect is resent once with the same id, and the PC does not run it twice.
- Phone notifications on the PC: tap **Activar** on the dashboard hint (or ⋮ → **Notificaciones en
  el PC**) and allow **Enlace** in Android's notification access settings. Ongoing notifications
  (music, downloads, navigation) are not sent; calls are. On the PC, a click hides a notification
  there only; closing it (×, or *Clear all*) also clears it on the phone. Actions run on the
  phone, and actions with a reply open a text box on the PC.
- ⋮ → **Olvidar este PC** unpairs on both sides and deletes the phone's keys.

Allow the app to run unrestricted in the background (the dashboard offers it), or Android may drop
the connection while the screen is off.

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

Things to know:

- With fingerprint login at boot (not unlock), GNOME Keyring stays locked because it never gets a
  password. Unlocking an already open session is not affected.
- While a phone is connected, the password box appears only after the phone answers or the 20 s
  run out. Tap "deny" on the phone to go to the password at once.
- The focused window title goes to the paired phone. Titles can include document names or
  e-mail subjects.

## Development

```bash
python3 -m unittest discover -s tests -v           # 24 end-to-end tests with a simulated phone
python3 daemon/enlaced --owner "$USER" --config /dev/null --dev \
    --state-dir /tmp/enlace-state --runtime-dir "$XDG_RUNTIME_DIR/enlace-dev" --port 52626
ENLACE_RUNTIME_DIR="$XDG_RUNTIME_DIR/enlace-dev" cli/enlace emparejar
tools/fake_phone.py pair 'enlace://pair?…'          # then: fake_phone.py run | command notify '{"title":"Hi"}'
```

Android (`android/`): `:core` is the protocol in plain Kotlin, tested on the PC against the real
dev daemon; `:app` is the Compose app.

```bash
cd android
JAVA_HOME=/opt/android-studio/jbr ./gradlew :core:test            # pairs and talks to a dev enlaced
JAVA_HOME=/opt/android-studio/jbr ./gradlew :app:assembleDebug :app:lintDebug
```

The extension reads `ENLACE_RUNTIME_DIR` too. Keep the runtime dir path short, because Unix socket
paths are limited to 108 bytes.

Don't test the `lock` command in a headless or nested GNOME Shell. Shell sessions started that
way attach to your real logind session, so locking one sets `LockedHint` on your real session.
Undo it with
`busctl call org.freedesktop.login1 /org/freedesktop/login1/session/auto org.freedesktop.login1.Session SetLockedHint b false`.

## Roadmap

1. **PC side** (this repo, done): service, protocol, PAM helper, CLI, extension, tests.
2. **Android app** (done, not yet tested on a real phone): QR pairing, Keystore keys, foreground
   service with reconnection and mDNS discovery, live dashboard, command buttons, Quick Settings
   tiles, share sheet, "find my phone".
3. **Fingerprint unlock**: a `BiometricPrompt` that signs with the unlock key, as a high-priority
   notification that also works from the phone's lock screen. Then enable it with `--huella`.
4. **Remote screen**: Sunshine on the PC and Moonlight on the phone, with Enlace handling Wake-on-LAN
   and the "start streaming" command.
5. **Jarvis**: expose metrics and commands to the Jarvis agent, so it can ask the phone to
   approve actions.

## License

MIT
