# SysBridge protocol (v2)

`welcome.server.protocol` is `2`. It only changes for something an older client could not handle;
everything added in a compatible way is announced as a capability (`welcome.capabilities` from the PC,
`hello.capabilities` from the phone), and each side hides what the other lacks.

Three channels, all newline-delimited JSON (one object per line, UTF-8, max 8 MiB per line).
Every message has a `type`. Requests that expect a reply carry an `id` (string) that the reply echoes.

```
 phone ──TLS :52525──▶ sysbridged (system service, user `sysbridge`)
                          ├── /run/sysbridge/agent.sock ◀── GNOME extension, `sysbridge` CLI (owner uid only)
                          ├── /run/sysbridge/files.sock ◀── same clients, to send or receive a file (owner uid only)
                          ├── /run/sysbridge/stream.sock ◀── desktop panel: the phone's live screen (owner uid only)
                          └── /run/sysbridge/pam.sock   ◀── sysbridge-pam-auth (uid 0 only, run by pam_exec)
```

## Phone ↔ PC (TLS)

**Transport.** TLS 1.2+ over TCP, port 52525 by default. The PC uses a self-signed EC P-256
certificate; the phone does not check the CA chain or hostname, it **pins the SHA-256 of the
certificate DER** received in the pairing QR. TCP keepalive on both ends; the phone also sends
`ping` every 20 s and the PC drops a session silent for 75 s.

**Discovery.** mDNS service `_sysbridge._tcp` (Avahi), TXT `id=<server_id>`. The phone also keeps
the addresses from the QR and the last one that worked.

### Pairing

The PC owner starts pairing (extension or `sysbridge emparejar`). The PC shows a QR with:

```
sysbridge://pair?v=1&id=<server_id>&n=<hostname>&u=<user>&p=<port>&fp=<sha256 hex>&t=<token>&h=<ip>,<ip>
```

The token is single use and expires after 5 minutes. The phone creates two Keystore EC P-256 keys:

- **identity key**: no user authentication; signs connection challenges.
- **unlock key**: `setUserAuthenticationRequired(true)`, strong biometrics, every use;
  signs unlock approvals. Optional: without it the phone cannot unlock the PC.

```
→ {"type":"pair","token":"…","device":{"id":"<uuid>","name":"Pixel 9","model":"…","os":"Android 16"},
   "identity_key":"<SPKI DER base64>","unlock_key":"<SPKI DER base64>|null","app_version":"0.1.0"}
← {"type":"pair_ok","server_id":"…","name":"<hostname>","user":"<user>"}
   or {"type":"error","code":"bad_token|expired|bad_key|rate_limited","message":"…"}
```

After `pair_ok` the phone continues on the same connection with `hello`.

### Session

```
→ {"type":"hello","device_id":"…","app_version":"0.1.0","capabilities":["ring","share","notifications","files"]}
← {"type":"challenge","nonce":"<base64 32 bytes>","server_id":"…"}
→ {"type":"auth","signature":"<base64 DER ECDSA-SHA256>"}
     signed bytes: "sysbridge-auth-v1\n<server_id>\n<device_id>\n<nonce>"
← {"type":"welcome","server":{…static info…},"unlock_enabled":true|false,
    "capabilities":["permissions","channels","metrics","commands","dedup","ring","share","notifications","unlock","files","streams"],
    "permissions":{"power":true,"media":true,"share":true,"find":true,"files":true,"notifications":true}}
   or {"type":"error","code":"unknown_device|bad_signature"} and close
```

`capabilities` in `hello` lists what the phone handles when the PC asks (`ring`, `share`, `files`); the PC
only sends `share` and `file_offer` to phones that declare them. A missing list means an older app. In `welcome` it
lists what the PC supports. An app talking to an older daemon gets no `capabilities` and no
`permissions`, and should treat everything as allowed.

Signatures are standard base64 of the DER ECDSA signature (what `Signature("SHA256withECDSA")`
returns on Android). Keys are standard base64 of the X.509 SubjectPublicKeyInfo DER
(`PublicKey.getEncoded()`).

### Messages after `welcome`

Phone → PC

| type | fields | notes |
|---|---|---|
| `ping` | `t` | reply `pong` with the same `t` |
| `subscribe` / `unsubscribe` | `topics: ["metrics", "media"]` | metrics every 2 s while subscribed; `media_state` whenever what is playing changes |
| `pc_input` | `kind`, … | the phone as mouse and keyboard; no reply; see *Mouse and keyboard* |
| `phone_state` | `battery` (0-100), `charging`, `network`, `wifi`, and optionally `storage_free`/`storage_total` (bytes), `battery_temp` (°C), `signal` (0-4), `dnd` | shown in the top bar and the preferences; unknown fields or wrong types are dropped |
| `command` | `id`, `action`, `args` | reply `command_result` `{id, ok, error?, data?}`; see dedup below |
| `unlock_response` | `id`, `signature` or `denied: true` | see below |
| `unpair` | | the PC forgets the phone and closes |
| `notification` | `key`, `app`, `app_name`, `title`, `text`, `time`, `category?`, `icon?` (PNG base64, ≤ 64 KiB), `actions: [{index, title, reply}]`, `silent`, `ongoing` | a notification posted (or updated) on the phone; `silent` = show it without banner or sound |
| `notification_removed` | `key` | gone from the phone |
| `notifications_reset` | | the phone is about to send all its active notifications again (sent when the listener connects) |
| `file_reject` | `id`, `error` | the phone will not take the offered file (`no_space`, `cancelled`…; `[a-z_]{1,32}`, anything else counts as `cancelled`); see *File transfers* |
| `file_offer` | `id`, `name`, `size`, `mime?` | the phone wants to send a file; reply `file_accept` or `file_reject`; see *File transfers* |

Commands (run in the user session by the extension): `lock`, `suspend`, `notify {title, body}`,
`open_url {url}` (http/https only), `clipboard_set {text}`,
`media {key: play_pause|play|pause|next|previous|seek, position?: µs, player?: id}`,
`volume {delta: -100..100}` / `volume {mute: true|false}`, `find_pc` (plays a sound and shows a notice),
`power {action: poweroff|reboot|hibernate|logout}` (the PC shows a 10 s notice with **Cancelar**;
`data {delay: 10}`), `process_kill {pid, name, started}` (SIGTERM, only the user's own processes, and only
if name and start time still match), `macro_run {id}`.
Errors: `no_session` (nobody logged in / extension not running), `locked`, `bad_args`, `unknown_action`, `timeout`,
`busy` (a power action is already counting down), `not_same_process`, `not_allowed`, `unknown_macro`, `no_player`,
`forbidden` (this phone lacks the permission), `expired` (the order reached the desktop too late and
was not run).

**Permissions.** Each command belongs to one permission, and the owner can withdraw it per phone
(`sysbridge permisos power=no --movil Pixel`). All are allowed after pairing.

| permission | commands |
|---|---|
| `power` | `lock`, `suspend` |
| `power_off` | `power` (power off, restart, hibernate, log out) |
| `processes` | `process_kill` |
| `macros` | `macro_run`; without it the phone gets an empty `macros` list |
| `pc_input` | none: while withdrawn the PC drops that phone's `pc_input` and releases anything held |
| `sms` | the PC may ask for the phone's SMS (`sms_threads`, `sms_messages`, `sms_send`) and gets `sms_received` |
| `contacts` | the PC may search the phone's contacts (`contacts_search`) |
| `clipboard_sync` | the PC sends what is copied on it (`clipboard`), if the extension has it switched on |
| `phone_files` | the PC may browse the phone's storage (`fs_*`) |
| `gallery` | the PC may list and fetch the phone's recent photos and videos (`gallery_*`) |
| `camera` | the PC may ask for the phone's camera as a webcam (`stream_open {kind: "camera"}`) |
| `media` | `media`, `volume` |
| `share` | `notify`, `open_url`, `clipboard_set` |
| `find` | `find_pc` |
| `files` | none: while withdrawn the PC neither sends nor accepts files with that phone, and cuts a transfer in progress |
| `notifications` | none: while withdrawn the PC drops that phone's notifications and hides the ones shown |

The PC checks them before passing the command on, and pushes a `permissions` message when they
change, so the app can hide what is not allowed.

**Dedup.** The PC remembers the last 64 command ids per phone for 5 minutes. A command sent again
with the same `id` (for example after a reconnect) is not run twice: the phone gets the stored
`command_result`, or the result of the run still in progress. Ids are at most 64 characters; the app
uses 12 hex characters. The daemon gives each command it passes to the extension an `expires_at`
(Unix time, 10 s ahead). The extension drops a command that arrives after that and answers `expired`.

PC → phone

| type | fields |
|---|---|
| `pong` | `t` |
| `metrics` | see `daemon/sysbridge/metrics.py` (`cpu`, `mem`, `swap`, `disks`, `net`, `gpu`, `temps`, `procs`, `session`, …) |
| `ring` | | find my phone |
| `share` | `id`, `kind: "url"\|"text"`, `content`, `from` | a link (http/https, ≤ 4096 chars) or text (≤ 100 000 chars) sent from the PC; the app shows a notification with Open/Copy and never opens it by itself |
| `permissions` | `permissions` | this phone's permissions changed (same shape as in `welcome`) |
| `unlock_request` | `id`, `nonce`, `user`, `service`, `host`, `expires_in` |
| `unlock_cancel` | `id` |
| `unpaired` | | the PC forgot this phone |
| `bye` | `reason: "poweroff"\|"reboot"\|"stop"` | the daemon is stopping and will close the connection: `poweroff` when the system is shutting down (or hibernating), `reboot` when it is rebooting, `stop` otherwise (the service is stopped or restarted). After `poweroff` the app stops searching constantly and only retries now and then (every 15 min, when the network changes, the app opens or the phone is unlocked); after `reboot` or `stop` it searches as usual, and gives up the same way after 5 min without finding the PC. Older apps ignore it |
| `notification_action` | `key`, `action` (the `index`), `reply?` | run that action of the notification; `reply` (≤ 4000 chars) only for actions with `reply: true` |
| `notification_dismiss` | `key` | the user closed it on the PC: cancel it on the phone |
| `media_state` | `players: [{id, name}]`, `active: {player, title, artist, album, art?, length, position, playing, can_seek, can_next, can_prev} \| null` | to phones subscribed to `media` with the `media` permission; `art` is a JPEG in base64 (≤ 128 KiB of text); times in µs |
| `dnd` | `on` | the PC's Do Not Disturb changed (sent to phones that declared `dnd`, if the extension has it synced); the phone applies it only if its own switch is on |
| `macros` | `macros: [{id, name, icon, confirm}]` | after `welcome` and whenever the list changes; empty without the `macros` permission. The commands themselves never leave the PC |
| `file_offer` | `id`, `name`, `size`, `mime`, `token` | the PC wants to send a file; see *File transfers* |
| `file_accept` | `id`, `token` | the PC takes the file the phone offered; see *File transfers* |
| `file_reject` | `id`, `error` | the PC will not take it (or gave up before the data connection); see *File transfers* |

**Notifications.** The app sends them only after the user grants notification access in Android
settings, and skips its own, ongoing ones (except calls), group summaries, local-only, media and
progress notifications. The PC keeps the last 50 per phone, so an extension that restarts gets them
back (silently). When the phone disconnects, is forgotten or loses the permission, the PC forgets
its notifications.

### Requests to the phone (SMS, contacts)

A desktop client asks on `agent.sock`; the daemon checks the PC permission and the phone's capability
and relays it:

```
agent → {"type":"phone_request","rid":"<agent's id>","device_id":"…"?,"method":"…","params":{…}}
← phone {"type":"rpc","id":"<16 hex>","method":"…","params":{…}}
→ phone {"type":"rpc_result","id":"…","ok":true,"data":{…}}   or   {"type":"rpc_result","id":"…","ok":false,"error":"…"}
agent ← {"type":"phone_response","rid":"…","ok":…,"data"|"error"}
```

| method | params | data | PC permission / phone capability |
|---|---|---|---|
| `sms_threads` | `limit?` (1–100, 50) | `threads: [{thread_id, address, name?, snippet, date, unread, out}]`, newest first | `sms` / `sms` |
| `sms_messages` | `thread_id`, `before?` (ms), `limit?` (1–200, 50) | `messages: [{id, address, body, date, out, read}]`, oldest first | `sms` / `sms` |
| `sms_send` | `address` (1–64), `body` (1–2000) | `{}` | `sms` / `sms` |
| `contacts_search` | `query` (1–60) | `contacts: [{name, numbers: [...]}]` (≤ 20) | `contacts` / `contacts` |
| `fs_list` | `path` (relative to the shared storage root; `""` = root) | `entries: [{name, dir, size, mtime, mime?}]`, folders first | `phone_files` / `fs` |
| `fs_thumb` | `path` | `{jpeg: base64}` (≤ 64 KiB) | `phone_files` / `fs` |
| `fs_get` | `path` | `{}`; the phone then sends the file with a normal `file_offer` | `phone_files` / `fs` |
| `fs_rename` | `path`, `name` (no `/`) | `{path}` | `phone_files` / `fs` |
| `fs_delete` | `path` (a file or an empty folder; never the root) | `{}` | `phone_files` / `fs` |
| `gallery_recent` | `limit?` (1–60, 30), `before?` (ms) | `items: [{id, name, date, mime, size, video, thumb}]`, newest first | `gallery` / `gallery` |
| `gallery_get` | `id` | `{}`; arrives with `file_offer` | `gallery` / `gallery` |

Dates are Unix time in ms. Errors: `not_connected`, `ambiguous` (several phones with that capability
and no `device_id`), `unsupported`, `forbidden` (PC permission), `bad_args`, `timeout` (15 s), and
from the phone `disabled` (switched off in the app), `no_permission` (Android permission missing),
`not_found`, `exists`, `not_empty`, `busy`, `failed`. Paths are relative and may not contain `..`;
the phone resolves them again and refuses anything outside its shared storage. The phone's own
switches for SMS, contacts, files, photos and camera are off by default.

Events from the phone: `{"type":"phone_event","event":"sms_received","data":{thread_id, address, name?, body, date}}`.
The daemon passes it to agents as `phone_event {device_id, device, event, data}` when the phone has the
matching PC permission.

### Clipboard

The extension sends `{"type":"clipboard","text":"…"}` (≤ 100 000 characters) when the user copies
something on the PC and has automatic clipboard switched on; the daemon passes it to phones that
declared `clipboard` and have `clipboard_sync`. From the phone to the PC it is still the
`clipboard_set` command.

### Mouse and keyboard

```
→ {"type":"pc_input","kind":"move","dx":-2000..2000,"dy":…}              relative pixels
→ {"type":"pc_input","kind":"button","button":"left|right|middle","state":"down|up|click"}
→ {"type":"pc_input","kind":"scroll","dx":-50..50,"dy":-50..50}           smooth scroll units
→ {"type":"pc_input","kind":"key","key":"…","mods":["ctrl","alt","shift","super"]}
→ {"type":"pc_input","kind":"text","text":"…"}                            1–1000 characters
```

`key` is one of `Escape Tab Return BackSpace Delete Insert Home End Page_Up Page_Down Left Right Up Down
space Print F1…F12`, or a single printable character (for shortcuts such as Ctrl+C). The PC drops these
messages without the `pc_input` permission or while the session is locked. When the phone disconnects or
loses the permission, the extension gets `{"type":"pc_input","kind":"release"}` and releases every key and
button that phone left pressed.

### Wake-on-LAN

`welcome.server.wol` lists the PC's physical network interfaces: `[{"mac":"aa:bb:cc:dd:ee:ff","broadcast":"192.168.1.255"|null}]`.
The app keeps them and, when it cannot reach the PC, can send the magic packet (UDP port 9) to each
broadcast address and to 255.255.255.255. `procs.top_cpu`/`top_mem` entries in `metrics` carry `started`
(Unix time), which `process_kill` sends back.

### Unlock

```
← {"type":"unlock_request","id":"…","nonce":"<base64>","user":"usuario","service":"gdm-password","host":"…","expires_in":20}
→ {"type":"unlock_response","id":"…","signature":"<base64>"}     (after BiometricPrompt)
   signed bytes: "sysbridge-unlock-v1\n<server_id>\n<device_id>\n<id>\n<nonce>\n<user>"
→ {"type":"unlock_response","id":"…","denied":true}
```

### Data channels

Bulk data never goes through the session. The phone opens a second TLS connection to the same port
and sends, as its first line,

```
→ {"type":"channel_open","kind":"file","id":"…","token":"…"}
```

`kind` says what the connection carries: `file` (see *File transfers*) or `stream` (see *Streams*).
The `id` and the single-use `token` were agreed on the session, and each kind checks its own. A kind
the PC does not know gets `{"type":"error","code":"unknown_channel"}` and the connection is closed.
A data connection is never a session: it cannot send `hello`, and it ends with its transfer.

`channels` in `welcome` says the PC understands `channel_open`. `{"type":"file_data","id","token"}` is
the older name for `channel_open` with `kind: "file"`, and it keeps working, so apps that do not
check `channels` can always use it.

### File transfers

The bytes never go through the session: each transfer uses a second TLS connection to the same port,
opened by the phone with a single-use token agreed on the session. One transfer at a time per phone;
the others wait their turn. Files of up to 64 GiB.

**PC → phone.**

```
← {"type":"file_offer","id":"<16 hex>","name":"informe.pdf","size":600000,"mime":"application/pdf","token":"<43 chars>"}
→ {"type":"file_reject","id":"…","error":"no_space"}     (on the session, instead of downloading)
```

`name` is already clean: no path, no control or format characters, no leading dots or spaces,
at most 200 UTF-8 bytes (the extension is kept when the name is cut), `archivo` if nothing is left.
`mime` comes from the extension (`application/octet-stream` when unknown). To accept, the phone opens
the data connection within 60 s and sends, as its first and only line (see *Data channels*):

```
→ {"type":"channel_open","kind":"file","id":"…","token":"…"}    (or the older {"type":"file_data","id":"…","token":"…"})
← <size raw bytes>
← {"type":"file_end","sha256":"<hex>"}
→ {"type":"file_result","ok":true}   or   {"type":"file_result","ok":false,"error":"bad_hash|no_space|…"}
```

then the PC closes. A token that is unknown, already used or expired gets
`{"type":"error","code":"bad_token"}` and the connection is closed; it counts as a failed attempt
for the rate limit, like a bad signature. If the transfer is cancelled (the sender gives up, the
permission is withdrawn, the phone is forgotten) or the phone stops reading for 30 s, the PC resets
the data connection (TCP RST) without `file_end`: the phone must discard what it got.

**Phone → PC.**

```
→ {"type":"file_offer","id":"<[A-Za-z0-9_-]{1,64}>","name":"foto.jpg","size":700000,"mime":"image/jpeg"}
← {"type":"file_accept","id":"…","token":"<43 chars>"}   or   {"type":"file_reject","id":"…","error":"…"}
```

`size` is an integer from 0 to 64 GiB; `mime` is optional and ignored for now. The PC cleans `name` as
above and asks the extension where to save it (see *Agent socket* and *Files socket*); it answers once
the extension has created the file. `file_reject` errors: `bad_args` (bad `id`, `name` or `size`),
`forbidden` (the `files` permission is withdrawn), `busy` (a transfer with this phone is in progress
or waiting), `no_session` (no extension running, or it did not answer within 15 s), or the error the
extension gave (`no_space`…). With `file_accept`, the phone opens the data connection within 60 s
with the same `id` it chose:

```
→ {"type":"channel_open","kind":"file","id":"…","token":"…"}    (or file_data)
→ <size raw bytes>
→ {"type":"file_end","sha256":"<hex>"}
← {"type":"file_result","ok":true}   or   {"type":"file_result","ok":false,"error":"…"}
```

The PC writes as it reads, and before `ok` it checks the hash and flushes the file to disk. Errors:
`bad_hash`, `incomplete` (the connection ended before `size` bytes and `file_end`), `write_failed`,
`timeout` (nothing for 30 s), `forbidden` (permission withdrawn mid-way), `cancelled` (the extension
went away, the phone was forgotten, the daemon stopped). A `file_result` with an error can arrive
before the phone has sent everything: the PC keeps reading and discarding for up to 5 s so the phone
gets it, then closes. If the transfer ends after `file_accept` but before the data connection is
open, the PC sends `file_reject` with the reason on the session instead.

### Streams (the phone's screen on the PC)

The phone declares `screen` in `hello` if it can share its screen, and `camera` if it can stream its
camera (`kind: "camera"`, with `facing: "back"|"front"` in `stream_open` and `stream_request`; needs the
`camera` permission). The PC announces `streams`. The phone
decides: the app has its own switches for viewing and for control (off by default), and Android asks
for consent on every MediaProjection session.

```
← {"type":"stream_request","id":"<16 hex>","kind":"screen","token":"<43 chars>","max_size":1080,"fps":30,"bitrate":6000000}
→ {"type":"stream_reject","id":"…","error":"denied|disabled|busy|unsupported|failed"}     (instead of opening the channel)
← {"type":"stream_stop","id":"…"}                    (the panel gave up before the channel was open)
```

`max_size` is the longer side in pixels (240–2560), `fps` 5–60, `bitrate` 0.5–20 Mbit/s. If accepted,
the phone opens a data channel within 60 s with `channel_open {kind: "stream", id, token}` and then
sends binary packets for as long as it lasts:

```
type u8 | flags u8 | pts_us u64 | len u32 | len bytes      (big-endian, 14-byte header, len ≤ 4 MiB)
```

| type | content |
|---|---|
| 0 `meta` | UTF-8 JSON: `{"codec":"h264","width","height","control":bool,"secure":bool}`. First, and again whenever something changes (rotation, size, the control service turns on or off). From the PC to the panel it can also be `{"error":"…"}` just before closing. |
| 1 `video` | H.264 Annex-B. `flags` bit 0 = keyframe, bit 1 = codec config (SPS/PPS). |
| 2 `audio` | reserved (Opus); ignored for now. |

An unknown type or a longer packet closes the channel. In the other direction of the same channel the
PC sends JSON lines:

```
{"type":"input","kind":"down|move|up|cancel","x":0..1,"y":0..1}            one finger; normalised to the picture
{"type":"input","kind":"scroll","x":0..1,"y":0..1,"dx":-1..1,"dy":-1..1}    wheel, as a fraction of the screen
{"type":"input","kind":"key","key":"back|home|recents|notifications|quick_settings|lock|screenshot|power_dialog|enter|backspace|delete|tab|escape|left|right|up|down"}
{"type":"input","kind":"text","text":"…"}                                 1–1000 characters
{"type":"keyframe"}   {"type":"bitrate","bps":500000..20000000}   {"type":"stop"}
```

When the channel closes (either side), the phone stops capturing and cancels any gesture in progress.
The PC never decodes the video: it relays packets to the panel. If the panel falls behind (more than
2 MiB waiting), it drops non-key `video` packets until the next keyframe and asks for one with
`keyframe`; `meta` and keyframes are never dropped.

## Stream socket (`/run/sysbridge/stream.sock`)

Same access rule as `agent.sock`. One connection is one stream:

```
→ {"type":"stream_open","device_id":"…"?,"kind":"screen","max_size":1080,"fps":30,"bitrate":6000000}
← {"type":"stream_waiting"}                       (asked the phone; waiting for someone to accept there)
← {"type":"stream_started"}                       then the phone's packets, byte for byte, until the end
   or {"type":"stream_error","error":"…"} and close
→ input lines as above (the daemon validates them and drops what is not valid)
```

Errors: `bad_args`, `not_connected`, `ambiguous` (several phones that can share and no `device_id`),
`unsupported` (the phone did not declare `screen`), `busy` (a stream with that phone is already open),
`timeout` (the phone did not open the channel in 60 s), `cancelled`, or the phone's `stream_reject`
error. Closing the connection ends the stream; before `stream_started`, the phone gets `stream_stop`.

## Agent socket (`/run/sysbridge/agent.sock`)

Only the owner's uid (and root) may connect (checked with `SO_PEERCRED`).
On connect the daemon sends a `status`. It sends a new one on every change.

Agent → daemon: `status`, `pair_start` (reply `pairing {uri, qr_png (base64), expires_at}`),
`pair_cancel`, `unpair {device_id}`, `ring {device_id?}`, `activity {app, app_id, title}`,
`session {locked}`, `command_result {id, ok, error?, data?}`, `hello {role: "extension"|"cli"}`,
`share {kind, content, device_id?}` (reply `share_result {ok, error?}`; errors `bad_args`,
`not_connected`, `unsupported` when no connected phone declared `share`),
`set_permission {device_id, permission, allowed}` (reply `permission_result {ok}`),
`rename_device {device_id, name}` (reply `rename_result {ok}`; 1–64 printable characters, the name
the PC shows for that phone),
`dnd {on}` (extension only: the PC's Do Not Disturb changed), `phone_request {rid, device_id?, method, params}` (reply `phone_response`, see *Requests to the
phone*), `clipboard {text}` (extension only),
`media_state {players, active}` (extension only; sent while the daemon asked for it with
`media_watch {on: true}`), `macros {macros: [{id, name, icon, confirm}]}` (extension only),
`notification_action {device_id, key, action, reply?}` / `notification_dismiss {device_id, key}`
(reply `notification_result {ok, key, error?}`; errors `not_connected`, `unknown_notification`,
`bad_args`), `file_reject {transfer_id, error}` (extension only: it cannot save an incoming file,
e.g. `no_space`; the phone gets that error).

Daemon → agent: `status`, `pairing`, `paired {device}`, `command {id, action, args, device, expires_at}`,
`pc_input {kind, …}` and `media_watch {on}` (extensions only), `phone_event {device_id, device, event, data}`,
`unlock {state: "pending"|"approved"|"denied"|"timeout", device?}`,
`phone_alert {kind: "battery_charged"|"battery_low", battery, threshold, device_id, device}`,
`notification {device_id, device, …same fields as from the phone}`, `notification_removed {device_id, key}`,
`notifications_clear {device_id}`, `file_incoming {transfer_id, device_id, device, name, size}`,
`error {code, message}`.

`file_incoming` (extensions only) means a phone wants to send a file; `name` is already clean. The
extension creates `~/Descargas/.sysbridge-<transfer_id>.part` and passes it with `receive_file` on
`files.sock`, or answers `file_reject`.

Each device in `status` carries `capabilities` (from its `hello`, empty while disconnected) and
`permissions`.

`phone_alert` fires when a charging phone crosses a threshold of `battery_alerts` in
`/etc/sysbridge/config.json` (default `[80, 100]`), and when an unplugged phone drops to `battery_low`
(default `15`; `null` turns it off). Each fires once per charge cycle: unplugging re-arms the
charging thresholds, and plugging in re-arms the low one.

Only agents that said `hello {role:"extension"}` receive `command` and the notification messages; on
that `hello` the daemon sends every notification it holds, with `silent: true`.

## Files socket (`/run/sysbridge/files.sock`)

Same access rule as `agent.sock` (owner uid and root; anyone else gets `error forbidden`). The
daemon cannot open the user's files, so the client opens the file and passes the descriptor
(SCM_RIGHTS). One request per connection: the descriptor, either with the request line or just
before it with a single `\0` byte (what `Gio.UnixConnection.send_fd` does), and then

```
→ {"type":"send_file","name":"informe.pdf","device_id":"…"}       (device_id optional)
← {"type":"send_file_progress","sent":262144,"size":600000}         (at most every 0.5 s or 1 %)
← {"type":"send_file_result","ok":true}   or   {"type":"send_file_result","ok":false,"error":"…"}
```

The descriptor must be a regular file open for reading; the daemon reads it with `pread`, from
offset 0, and closes it when done. `name` is only what the phone sees (it is cleaned as above).
Errors: `bad_args` (no descriptor, not a regular readable file, larger than 64 GiB, `name` not a
string), `not_connected` (no such phone connected, or it went away), `ambiguous` (several phones
connected and no `device_id`), `unsupported` (the phone did not declare `files`), `forbidden` (the
`files` permission is withdrawn), `timeout` (the phone did not open the data connection in time, or
stopped reading), `read_failed` (the file shrank or could not be read), `cancelled`, or the `error`
the phone sent (`no_space`, `bad_hash`…). Another `type` gets `error unknown_type`; a request that
is not a JSON object with a `type` (or that ends without a newline) gets `error bad_args`, and one
that does not arrive within 10 s gets `error timeout`. The connection is closed after any `error`.

Closing the connection (or shutting down its write side) before the result cancels the transfer.

To receive a file the phone sends (after `file_incoming` on `agent.sock`), the extension passes a
descriptor open for writing (a regular file, without `O_APPEND`) the same way:

```
→ {"type":"receive_file","transfer_id":"…"}
← {"type":"file_done","transfer_id":"…","ok":true}   or   {"type":"file_done","transfer_id":"…","ok":false,"error":"…"}
```

The daemon writes from offset 0 with `pwrite`, and `fsync`s before `ok`. Keep the connection open
until `file_done`: closing it cancels the transfer. With `ok`, move the `.part` to its final name;
otherwise delete it. Errors are those of the phone's `file_result` (`bad_hash`, `incomplete`,
`write_failed`, `timeout`, `forbidden`, `cancelled`, `no_session`…). Only the first `receive_file` for a
transfer is used: a later one, or one for a transfer that is over, gets `file_done` with `cancelled`
at once. A descriptor that is not a writable regular file gets `file_done` with `bad_args` at once,
and does not count as the first: the transfer keeps waiting for a good one (until it times out, when
the phone gets `no_session`). A request without a string `transfer_id` gets `error bad_args`.

## PAM socket (`/run/sysbridge/pam.sock`)

Only uid 0. One request per connection.

```
→ {"type":"unlock","user":"usuario","service":"gdm-password","timeout":20}
← {"type":"pending","devices":["Pixel 9"]}            (only if a phone can answer)
← {"type":"result","ok":true|false,"reason":"approved|denied|timeout|unavailable|user_mismatch"}
```

Closing the socket cancels the request on the phone.
