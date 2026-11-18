# Changelog

Versions follow the app, the extension and the daemon together. The protocol has its own number
(sent as `protocol` in `welcome`), which only goes up for incompatible changes.

## Unreleased

- The phone no longer searches for a PC that is off. The daemon says `bye` when it stops, with the
  reason (`poweroff`, `reboot`, `stop`); after `poweroff`, or 5 min without finding the PC, the app
  goes idle ("PC apagado"): one try every 15 min, and when the network changes, the app opens, the
  phone is unlocked or Wake-on-LAN is sent. The PC screen has a "Buscar ahora" button meanwhile.

## 0.9.0 — 2026-11-17 (protocol 2)

First version with the whole roadmap built. The PC side is tested end to end (91 tests, a nested
GNOME Shell with simulated phones, the `.deb` in a clean Ubuntu); the Android app builds, passes
lint, unit and screenshot tests, but **has not been tried on a real phone yet**.

### The phone on the PC
- The phone's live screen in a desktop panel docked to the right edge (MediaProjection + H.264 over
  the paired link, no ADB), controlled with mouse and keyboard through an accessibility service.
- The phone's camera as the PC's webcam (`./instalar.sh --webcam`, v4l2loopback).
- Panel tabs: Móvil, Pantalla, Mensajes (SMS), Archivos (phone storage and recent photos).

### Control the PC from the phone
- Touchpad and keyboard, presenter remote, media with cover and seek (MPRIS), power off / restart /
  hibernate / log out with 10 s to cancel, Wake-on-LAN, macros, closing processes.

### Communication
- Automatic clipboard PC → phone and a tile for phone → PC; SMS read and sent from the panel with
  contact search; music resumes after a call only if it was paused for it.

### Automation and system
- Proximity lock (never unlocks), Do Not Disturb in sync, several PCs on one phone, Android widget,
  tiles and shortcuts, activity log on the phone, flashlight when ringing, extended phone status,
  CLI `sms`, `archivos`, `traer`, `pantalla`.

### Design
- Android: navigation (PC, Control, Archivos, Ajustes), Material 3 with dynamic color, a permissions
  screen, every text in Spanish and English.
- GNOME: Quick Settings toggle, libadwaita preferences, theme-aware styles; GNOME 49–51.

### Quality and packaging
- `packaging/construir-deb.sh` builds one `.deb` with the service, CLI, panel and extension.
- Signed, R8-shrunk release APK (`tools/crear-clave-apk.sh` makes the key).
- GitHub Actions: Python, gjs, Android build, lint, tests and screenshots, and the `.deb`.
- The daemon is split into one module per feature; files and streams share one data channel
  (`channel_open`).

## Before 0.9.0

Pairing by QR with a pinned certificate, PC status on the phone, basic commands, phone
notifications in GNOME with actions and replies, files both ways and fingerprint unlock.
